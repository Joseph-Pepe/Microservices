package com.example.demo;

import com.example.demo.config.AdaptiveConcurrencyFilter;
import com.example.demo.config.DistributedRateLimiterFilter;
import com.example.demo.config.GatewayMetricsConfig;
import com.example.demo.config.MaxRequestBodySizeFilter;
import com.example.demo.resilience.AdaptiveConcurrencyLimiter;
import com.example.demo.security.InternalAuthTokenService;
import com.example.demo.security.InternalAuthTokenService.InternalAuthTokenException;
import com.example.demo.security.InternalAuthTokenService.InternalClaims;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GatewayFutureProofingTests {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @Test
    @SuppressWarnings("unchecked")
    void testEd25519SigningVerificationAlgorithmPinningAndPublicJwksExport() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("Ed25519");
        KeyPair activeKeyPair = kpg.generateKeyPair();
        KeyPair previousKeyPair = kpg.generateKeyPair();

        String activePrivPem = toPem("PRIVATE KEY", activeKeyPair.getPrivate().getEncoded());
        String activePubPem = toPem("PUBLIC KEY", activeKeyPair.getPublic().getEncoded());
        String prevPubPem = toPem("PUBLIC KEY", previousKeyPair.getPublic().getEncoded());

        var prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");

        // 1. Boots cleanly in prod under EdDSA with zero symmetric HMAC secret
        var edService = new InternalAuthTokenService(
                "EdDSA", "ed-v1", "", "", "ed-v0", "",
                activePrivPem, "", activePubPem, "", prevPubPem,
                "api-gateway", "vector-service", 15, 5, prodEnv, JSON_MAPPER
        );

        String token = edService.mintToken(
                "alice", List.of("ROLE_USER"), "vector-service", "POST", "/api/vectors/stream/chat");

        String[] parts = token.split("\\.", -1);
        assertThat(parts).hasSize(3);
        var headerJson = JSON_MAPPER.readTree(Base64.getUrlDecoder().decode(parts[0]));
        assertThat(headerJson.get("alg").stringValue()).isEqualTo("EdDSA");
        assertThat(headerJson.get("kid").stringValue()).isEqualTo("ed-v1");

        // 2. Round-trip verification enforces audience, HTTP method, and path binding
        InternalClaims claims = edService.verifyToken(
                token, "vector-service", "POST", "/api/vectors/stream/chat");
        assertThat(claims.subject()).isEqualTo("alice");
        assertThat(claims.roles()).containsExactly("ROLE_USER");
        assertThat(claims.audience()).isEqualTo("vector-service");
        assertThat(claims.httpMethod()).isEqualTo("POST");
        assertThat(claims.requestPath()).isEqualTo("/api/vectors/stream/chat");
        assertThat(claims.jti()).isNotBlank();
        assertThat(claims.expiresAt() - claims.issuedAt()).isEqualTo(15L);

        // 3. Tampered Ed25519 signature must fail
        char flipped = (parts[2].charAt(0) == 'A') ? 'B' : 'A';
        String tamperedToken = parts[0] + "." + parts[1] + "." + flipped + parts[2].substring(1);
        assertThatThrownBy(() -> edService.verifyToken(tamperedToken))
                .isInstanceOf(InternalAuthTokenException.class)
                .hasMessageContaining("signature");

        // 4. Algorithm-confusion attack (alg=HS256 targeting an EdDSA kid) must be rejected by per-kid pinning
        String confusedHeader = Base64.getUrlEncoder().withoutPadding().encodeToString(
                "{\"alg\":\"HS256\",\"typ\":\"JWT\",\"kid\":\"ed-v1\"}".getBytes(StandardCharsets.UTF_8));
        String confusedToken = confusedHeader + "." + parts[1] + "." + parts[2];
        assertThatThrownBy(() -> edService.verifyToken(confusedToken))
                .isInstanceOf(InternalAuthTokenException.class)
                .hasMessageContaining("pinned algorithm");

        // 5. Public JWKS export exposes ONLY Ed25519 OKP public keys (exact 32-byte x coordinate, never private d)
        Map<String, Object> jwks = edService.exportPublicJwks();
        List<Map<String, Object>> keys = (List<Map<String, Object>>) jwks.get("keys");
        assertThat(keys).hasSize(2);
        assertThat(keys).extracting(k -> k.get("kid")).containsExactly("ed-v1", "ed-v0");
        for (Map<String, Object> jwk : keys) {
            assertThat(jwk.get("kty")).isEqualTo("OKP");
            assertThat(jwk.get("crv")).isEqualTo("Ed25519");
            assertThat(jwk.get("alg")).isEqualTo("EdDSA");
            assertThat(jwk).doesNotContainKey("d");
            byte[] rawX = Base64.getUrlDecoder().decode((String) jwk.get("x"));
            assertThat(rawX).hasSize(32);
        }

        // 6. Symmetric HS256 service must NEVER export secrets in JWKS
        var hs256Service = new InternalAuthTokenService(
                "prod-symmetric-secret-key-at-least-32-bytes-long!", "api-gateway", 15, 5, prodEnv);
        List<Map<String, Object>> hsKeys = (List<Map<String, Object>>) hs256Service.exportPublicJwks().get("keys");
        assertThat(hsKeys).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void testWeightedGcraCost_shouldPassWeightToValkeyAndEnforceWeightedFallbackAndReconciliation() throws Exception {
        // Part A: Healthy Valkey path sends 3rd ARGV ("4") on stream route and preserves 2-arg call on REST route
        StringRedisTemplate healthyRedis = Mockito.mock(StringRedisTemplate.class);
        when(healthyRedis.execute(any(RedisScript.class), anyList(), eq("60000"), eq("10"), eq("4")))
                .thenReturn(6L);
        when(healthyRedis.execute(any(RedisScript.class), anyList(), eq("60000"), eq("10")))
                .thenReturn(9L);

        var healthyFilter = new DistributedRateLimiterFilter(healthyRedis, 60_000L, 10L, 4L);

        var streamReq = new MockHttpServletRequest("POST", "/api/vectors/stream/chat");
        streamReq.setUserPrincipal(() -> "alice");
        var streamRes = new MockHttpServletResponse();
        healthyFilter.doFilter(streamReq, streamRes, new MockFilterChain());

        assertThat(streamRes.getStatus()).isEqualTo(200);
        assertThat(streamRes.getHeader("X-RateLimit-Remaining")).isEqualTo("6");
        verify(healthyRedis).execute(any(RedisScript.class), anyList(), eq("60000"), eq("10"), eq("4"));

        var restReq = new MockHttpServletRequest("POST", "/api/vectors/calculateMagnitude");
        restReq.setUserPrincipal(() -> "alice");
        var restRes = new MockHttpServletResponse();
        healthyFilter.doFilter(restReq, restRes, new MockFilterChain());

        assertThat(restRes.getStatus()).isEqualTo(200);
        assertThat(restRes.getHeader("X-RateLimit-Remaining")).isEqualTo("9");
        verify(healthyRedis).execute(any(RedisScript.class), anyList(), eq("60000"), eq("10"));

        // Part B: Weighted GCRA math on local fallback (limit=10, streamCost=4, restCost=1) + reconcileCost
        StringRedisTemplate failingRedis = Mockito.mock(StringRedisTemplate.class);
        when(failingRedis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("Simulated outage"));

        var weightedFilter = new DistributedRateLimiterFilter(failingRedis, 60_000L, 10L, 4L);

        // Stream #1 (cost 4 -> 6 remaining) & Stream #2 (cost 4 -> 2 remaining) succeed
        for (String expectedRemaining : List.of("6", "2")) {
            var req = new MockHttpServletRequest("POST", "/api/vectors/stream/chat");
            req.setUserPrincipal(() -> "weighted-user");
            var res = new MockHttpServletResponse();
            weightedFilter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getStatus()).isEqualTo(200);
            assertThat(res.getHeader("X-RateLimit-Remaining")).isEqualTo(expectedRemaining);
        }

        // Stream #3 (cost 4 > 2 remaining) must be blocked with 429
        var blockedStreamReq = new MockHttpServletRequest("POST", "/api/vectors/stream/chat");
        blockedStreamReq.setUserPrincipal(() -> "weighted-user");
        var blockedStreamRes = new MockHttpServletResponse();
        weightedFilter.doFilter(blockedStreamReq, blockedStreamRes, new MockFilterChain());
        assertThat(blockedStreamRes.getStatus()).isEqualTo(429);
        assertThat(blockedStreamRes.getHeader("X-RateLimit-Remaining")).isEqualTo("0");
        assertThat(blockedStreamRes.getHeader("Retry-After")).isNotBlank();

        // Standard REST call (cost 1 <= 2 remaining) still fits cleanly (1 remaining)
        var allowedRestReq = new MockHttpServletRequest("POST", "/api/vectors/calculateMagnitude");
        allowedRestReq.setUserPrincipal(() -> "weighted-user");
        var allowedRestRes = new MockHttpServletResponse();
        weightedFilter.doFilter(allowedRestReq, allowedRestRes, new MockFilterChain());
        assertThat(allowedRestRes.getStatus()).isEqualTo(200);
        assertThat(allowedRestRes.getHeader("X-RateLimit-Remaining")).isEqualTo("1");

        // Post-stream reconciliation consumes the final 1 unit, and any further cost is denied (< 0)
        assertThat(weightedFilter.reconcileCost("user:weighted-user", 1L)).isEqualTo(0L);
        assertThat(weightedFilter.reconcileCost("user:weighted-user", 1L)).isNegative();
    }

    @Test
    @SuppressWarnings("unchecked")
    void testGatewayMetricsConfig_shouldRegisterAndTrackConcurrencyClientAbortsRateLimitAndPayloadMeters() throws Exception {
        var registry = new SimpleMeterRegistry();
        var restLimiter = new AdaptiveConcurrencyLimiter("rest", 16, 4, 64, 1.5, 500L, 2);
        var streamLimiter = new AdaptiveConcurrencyLimiter("stream", 32, 8, 128, 2.0, 2000L, 5);
        var concurrencyFilter = new AdaptiveConcurrencyFilter(true, false, restLimiter, streamLimiter, JSON_MAPPER);

        StringRedisTemplate failingRedis = Mockito.mock(StringRedisTemplate.class);
        when(failingRedis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("Simulated outage"));
        var rateLimiterFilter = new DistributedRateLimiterFilter(failingRedis, 60_000L, 10L, 1L);
        var bodySizeFilter = new MaxRequestBodySizeFilter(100L, JSON_MAPPER);

        new GatewayMetricsConfig()
                .gatewayResilienceAndSecurityMeters(concurrencyFilter, rateLimiterFilter, bodySizeFilter)
                .bindTo(registry);

        // 1. Initial gauge registration
        assertThat(registry.get("gateway.concurrency.limit").tag("partition", "rest").gauge().value()).isEqualTo(16.0);
        assertThat(registry.get("gateway.concurrency.limit").tag("partition", "stream").gauge().value()).isEqualTo(32.0);
        assertThat(registry.get("gateway.ratelimit.valkey.circuit.state").gauge().value()).isEqualTo(0.0); // CLOSED

        // 2. FP-S1 + FP-S2: Client disconnect increments client.aborts counter without shrinking streamLimiter
        var abortReq = new MockHttpServletRequest("GET", "/api/vectors/stream/chat");
        var abortRes = new MockHttpServletResponse();
        assertThatThrownBy(() -> concurrencyFilter.doFilter(abortReq, abortRes, (req, res) -> {
            throw new IOException("Broken pipe");
        })).isInstanceOf(IOException.class);

        assertThat(streamLimiter.getInFlight()).isZero();
        assertThat(streamLimiter.getCurrentLimit()).isEqualTo(32);
        assertThat(registry.get("gateway.concurrency.admitted").tag("partition", "stream").functionCounter().count())
                .isEqualTo(1.0);
        assertThat(registry.get("gateway.concurrency.client.aborts").functionCounter().count()).isEqualTo(1.0);

        // 3. Oversized payload (413) increments security rejection counter
        var oversizedReq = new MockHttpServletRequest("POST", "/api/vectors/calculateMagnitude");
        oversizedReq.setContent(new byte[500]);
        var oversizedRes = new MockHttpServletResponse();
        bodySizeFilter.doFilter(oversizedReq, oversizedRes, new MockFilterChain());

        assertThat(oversizedRes.getStatus()).isEqualTo(413);
        assertThat(registry.get("gateway.security.payload.rejected").functionCounter().count()).isEqualTo(1.0);

        // 4. 5 consecutive Valkey failures trip circuit to OPEN (2.0) and record fallback metrics
        for (int i = 0; i < 5; i++) {
            var req = new MockHttpServletRequest("POST", "/api/vectors/calculateMagnitude");
            req.setUserPrincipal(() -> "metrics-user");
            var res = new MockHttpServletResponse();
            rateLimiterFilter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getStatus()).isEqualTo(200);
        }

        assertThat(registry.get("gateway.ratelimit.valkey.circuit.state").gauge().value()).isEqualTo(2.0); // OPEN
        assertThat(registry.get("gateway.ratelimit.allowed").functionCounter().count()).isEqualTo(5.0);
        assertThat(registry.get("gateway.ratelimit.blocked").functionCounter().count()).isEqualTo(0.0);
        assertThat(registry.get("gateway.ratelimit.fallback.evaluations").functionCounter().count()).isEqualTo(5.0);
        assertThat(registry.get("gateway.ratelimit.fallback.keys").gauge().value()).isGreaterThanOrEqualTo(1.0);
    }

    private static String toPem(String type, byte[] derBytes) {
        return "-----BEGIN " + type + "-----\n"
                + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(derBytes)
                + "\n-----END " + type + "-----";
    }
}