package com.example.demo;

import com.example.demo.config.AdaptiveConcurrencyFilter;
import com.example.demo.config.DistributedRateLimiterFilter;
import com.example.demo.security.InternalAuthTokenService;
import com.example.demo.security.InternalAuthTokenService.InternalAuthTokenException;
import com.example.demo.security.InternalAuthTokenService.InternalClaims;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.WebTestClient;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureWebTestClient
@ActiveProfiles("local") // Boots local profile to enable LocalSecurityMockConfig!
class GatewaySecurityAndRateLimitTests {

    private static final String TEST_SECRET = "dev-only-internal-auth-hmac-secret-key-change-in-prod-32bytes!";
    private static final InternalAuthTokenService DOWNSTREAM_VERIFIER =
            new InternalAuthTokenService(TEST_SECRET, "api-gateway", 15, 5, testEnv());

    private static HttpServer mockBackendServer;
    private static int mockBackendPort;
    private static final AtomicInteger postNoRetryHits = new AtomicInteger(0);
    private static final AtomicInteger getRetryHits = new AtomicInteger(0);
    private static final AtomicInteger slowAiHits = new AtomicInteger(0);
    private static final AtomicInteger streamBackendHits = new AtomicInteger(0);
    private static final AtomicInteger magnitudeBackendHits = new AtomicInteger(0);
    private static final AtomicReference<String> lastObservedLegacyHeader = new AtomicReference<>();
    private static final AtomicReference<String> lastObservedInternalAuthHeader = new AtomicReference<>();
    private static final AtomicReference<String> lastObservedAuthorizationHeader = new AtomicReference<>();
    private static final AtomicReference<String> lastObservedCookieHeader = new AtomicReference<>();
    private static final AtomicReference<InternalClaims> lastVerifiedClaims = new AtomicReference<>();

    private static boolean localRedisReachable = false;

    private static volatile CountDownLatch slowSlotsOccupiedLatch = new CountDownLatch(0);
    private static volatile CountDownLatch releaseSlowRequestsLatch = new CountDownLatch(0);

    private static MockEnvironment testEnv() {
        var env = new MockEnvironment();
        env.setActiveProfiles("test");
        return env;
    }

    @BeforeAll
    static void startMockBackend() throws IOException {
        mockBackendServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockBackendPort = mockBackendServer.getAddress().getPort();

        try (var probe = new java.net.Socket()) {
            probe.connect(new InetSocketAddress("127.0.0.1", 6379), 100);
            localRedisReachable = true;
        } catch (IOException ignored) {
            localRedisReachable = false;
        }

        mockBackendServer.createContext("/actuator/health", exchange -> {
            byte[] body = "{\"status\":\"UP\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        mockBackendServer.createContext("/api/vectors/ping", exchange -> {
            if (!verifyDownstreamInternalAuth(exchange)) {
                return;
            }
            byte[] body = "pong".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        mockBackendServer.createContext("/api/vectors/stream", exchange -> {
            streamBackendHits.incrementAndGet();
            if (!verifyDownstreamInternalAuth(exchange)) {
                return;
            }
            byte[] body = "data: ok\n\n".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        mockBackendServer.createContext("/api/vectors/calculateMagnitude", exchange -> {
            magnitudeBackendHits.incrementAndGet();
            if (!verifyDownstreamInternalAuth(exchange)) {
                return;
            }
            byte[] body = "37.416573867739416".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        mockBackendServer.createContext("/api/vectors/slow-ai", exchange -> {
            if (!verifyDownstreamInternalAuth(exchange)) {
                return;
            }
            slowAiHits.incrementAndGet();
            slowSlotsOccupiedLatch.countDown();
            try {
                releaseSlowRequestsLatch.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "{\"status\":\"completed\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        mockBackendServer.createContext("/api/vectors/no-retry-post", exchange -> {
            if (!verifyDownstreamInternalAuth(exchange)) {
                return;
            }
            postNoRetryHits.incrementAndGet();
            exchange.sendResponseHeaders(504, -1);
            exchange.close();
        });

        mockBackendServer.createContext("/api/vectors/retry-get", exchange -> {
            if (!verifyDownstreamInternalAuth(exchange)) {
                return;
            }
            getRetryHits.incrementAndGet();
            exchange.sendResponseHeaders(504, -1);
            exchange.close();
        });

        mockBackendServer.createContext("/api/vectors/trigger-fallback", exchange -> exchange.close());
        mockBackendServer.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        mockBackendServer.start();
    }

    private static boolean verifyDownstreamInternalAuth(HttpExchange exchange) throws IOException {
        String legacy = exchange.getRequestHeaders().getFirst(InternalAuthTokenService.LEGACY_HEADER_NAME);
        String internalAuth = exchange.getRequestHeaders().getFirst(InternalAuthTokenService.HEADER_NAME);
        lastObservedLegacyHeader.set(legacy);
        lastObservedInternalAuthHeader.set(internalAuth);
        lastObservedAuthorizationHeader.set(exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION));
        lastObservedCookieHeader.set(exchange.getRequestHeaders().getFirst(HttpHeaders.COOKIE));

        if (internalAuth == null || internalAuth.isBlank()) {
            byte[] body = "{\"error\":\"Forbidden\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(403, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
            return false;
        }
        try {
            InternalClaims claims = DOWNSTREAM_VERIFIER.verifyToken(
                    internalAuth,
                    "vector-service",
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getPath()
            );
            lastVerifiedClaims.set(claims);
            return true;
        } catch (InternalAuthTokenException e) {
            byte[] body = "{\"error\":\"Unauthorized\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(401, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
            return false;
        }
    }

    @AfterAll
    static void stopMockBackend() {
        if (mockBackendServer != null) {
            mockBackendServer.stop(0);
        }
    }

    @DynamicPropertySource
    static void registerDynamicProperties(DynamicPropertyRegistry registry) {
        String mockUri = "http://127.0.0.1:" + mockBackendPort;
        registry.add("spring.cloud.discovery.client.simple.instances.vector-service[0].uri", () -> mockUri);
        registry.add("spring.data.redis.connect-timeout", () -> "100ms");
        registry.add("spring.cloud.loadbalancer.health-check.initial-delay", () -> "0s");
        registry.add("spring.cloud.loadbalancer.health-check.interval", () -> "5s");
    }

    @Autowired
    private WebTestClient webClient;

    @MockitoSpyBean
    private StringRedisTemplate redisTemplate;

    @Autowired
    private DistributedRateLimiterFilter rateLimiterFilter;

    @Autowired
    private AdaptiveConcurrencyFilter adaptiveConcurrencyFilter;

    @Autowired
    private InternalAuthTokenService internalAuthTokenService;

    @BeforeEach
    void resetState() {
        // Clear any Mockito outage stubs from previous tests
        Mockito.reset(redisTemplate);
        rateLimiterFilter.resetForTesting();
        adaptiveConcurrencyFilter.resetForTesting();
        postNoRetryHits.set(0);
        getRetryHits.set(0);
        slowAiHits.set(0);
        streamBackendHits.set(0);
        magnitudeBackendHits.set(0);
        lastObservedLegacyHeader.set(null);
        lastObservedInternalAuthHeader.set(null);
        lastObservedAuthorizationHeader.set(null);
        lastObservedCookieHeader.set(null);
        lastVerifiedClaims.set(null);
        slowSlotsOccupiedLatch = new CountDownLatch(0);
        releaseSlowRequestsLatch = new CountDownLatch(0);

        if (localRedisReachable) {
            try {
                // Ensure every test run starts with a clean slate
                redisTemplate.delete(List.of(
                        "rate_limit:{user:local-admin-tester}",
                        "rate_limit:{user:outage-tester}",
                        "rate_limit:{user:concurrent-burst-tester}",
                        "rate_limit:{user:half-open-tester}",
                        "rate_limit:{user:post-no-retry-tester}",
                        "rate_limit:{user:get-retry-tester}",
                        "rate_limit:{user:fallback-uri-tester}",
                        "rate_limit:{user:spoof-tester}",
                        "rate_limit:{user:oversized-payload-tester}",
                        "rate_limit:{user:concurrency-shed-1}",
                        "rate_limit:{user:concurrency-shed-2}",
                        "rate_limit:{user:concurrency-shed-3}",
                        "rate_limit:{ip:127.0.0.1}",
                        "rate_limit:{ip:0:0:0:0:0:0:0:1}",
                        "rate_limit:{ip:203.0.113.50}"
                ));
            } catch (Exception ignored) {
                // Safe when running test suite without a live Valkey/Redis instance
            }
        }
    }

    @Test
    void testHackerAttempt_shouldReturn401Unauthorized() {
        webClient.post().uri("/api/vectors/calculateMagnitude")
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    void testUnauthenticatedRequest_withForgedInternalAuthHeaders_shouldReturn401Unauthorized() {
        webClient.post().uri("/api/vectors/calculateMagnitude")
                .header(InternalAuthTokenService.LEGACY_HEADER_NAME, "true")
                .header(InternalAuthTokenService.HEADER_NAME, "forged.jwt.token")
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    void testNonPreflightOptionsOnStreamRoute_shouldBeBlockedBeforeProxy() {
        // C-1 regression: non-CORS OPTIONS /api/vectors/stream/** must never bypass auth/rate-limit or hit backend
        webClient.options().uri("/api/vectors/stream/chat")
                .exchange()
                .expectStatus().isUnauthorized();

        assertThat(streamBackendHits.get()).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void testSpoofedInternalHeadersAndEndUserCredentials_shouldBeStrippedAndReplacedWithBoundSignedJwt() {
        doReturn(9L).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(), any());

        String spoofedForgedToken = "spoofed.forged.jwt";
        webClient.post().uri("/api/vectors/calculateMagnitude")
                .headers(headers -> headers.setBearerAuth("user.spoof-tester"))
                .header(HttpHeaders.COOKIE, "session=sensitive-cookie")
                .header(InternalAuthTokenService.LEGACY_HEADER_NAME, "true")
                .header(InternalAuthTokenService.HEADER_NAME, spoofedForgedToken)
                .exchange()
                .expectStatus().isOk()
                // M-4 regression: internal saturation telemetry must NOT be exposed by default
                .expectHeader().doesNotExist("X-Concurrency-Limit")
                .expectHeader().doesNotExist("X-Concurrency-InFlight")
                .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
                .expectHeader().exists("Content-Security-Policy");

        // C-4 regression: end-user Authorization Bearer JWT and Cookie must NEVER leak downstream
        assertThat(lastObservedAuthorizationHeader.get()).isNull();
        assertThat(lastObservedCookieHeader.get()).isNull();
        assertThat(lastObservedLegacyHeader.get()).isNull();
        assertThat(lastObservedInternalAuthHeader.get())
                .isNotNull()
                .isNotEqualTo(spoofedForgedToken);

        InternalClaims claims = lastVerifiedClaims.get();
        assertThat(claims).isNotNull();
        assertThat(claims.subject()).isEqualTo("spoof-tester");
        assertThat(claims.issuer()).isEqualTo("api-gateway");
        assertThat(claims.audience()).isEqualTo("vector-service");
        assertThat(claims.httpMethod()).isEqualTo("POST");
        assertThat(claims.requestPath()).isEqualTo("/api/vectors/calculateMagnitude");
        assertThat(claims.jti()).isNotBlank();
        assertThat(claims.roles()).contains("ROLE_ADMIN", "ROLE_USER");
        assertThat(claims.expiresAt() - claims.issuedAt()).isEqualTo(15L);
    }

    @Test
    void testInternalAuthTokenVerification_shouldRejectForgedExpiredTrailingDotAndSupportKeyRotation() throws Exception {
        long now = Instant.now().getEpochSecond();

        // 1. Wrong signing secret
        String forgedSecretToken = mintCustomJwt(
                Map.of("alg", "HS256", "typ", "JWT", "kid", "v1"),
                Map.of("sub", "alice", "roles", List.of("ROLE_USER"), "jti", UUID.randomUUID().toString(),
                        "iss", "api-gateway", "iat", now, "exp", now + 15),
                "attacker-wrong-secret-key-at-least-32-bytes!"
        );
        assertThatThrownBy(() -> internalAuthTokenService.verifyToken(forgedSecretToken))
                .isInstanceOf(InternalAuthTokenException.class)
                .hasMessageContaining("signature");

        // 2. Expired token
        String expiredToken = mintCustomJwt(
                Map.of("alg", "HS256", "typ", "JWT", "kid", "v1"),
                Map.of("sub", "alice", "roles", List.of("ROLE_USER"), "jti", UUID.randomUUID().toString(),
                        "iss", "api-gateway", "iat", now - 60, "exp", now - 30),
                TEST_SECRET
        );
        assertThatThrownBy(() -> internalAuthTokenService.verifyToken(expiredToken))
                .isInstanceOf(InternalAuthTokenException.class)
                .hasMessageContaining("expired");

        // 3. alg=none downgrade attack
        String algNoneToken = mintCustomJwt(
                Map.of("alg", "none", "typ", "JWT"),
                Map.of("sub", "alice", "roles", List.of("ROLE_ADMIN"), "jti", UUID.randomUUID().toString(),
                        "iss", "api-gateway", "iat", now, "exp", now + 15),
                TEST_SECRET
        );
        assertThatThrownBy(() -> internalAuthTokenService.verifyToken(algNoneToken))
                .isInstanceOf(InternalAuthTokenException.class)
                .hasMessageContaining("alg");

        // 4. H-5 regression: trailing dot smuggling rejected + method/path/audience binding enforced
        String validBoundToken = internalAuthTokenService.mintToken(
                "alice", List.of("ROLE_USER"), "vector-service", "GET", "/api/vectors/history");
        assertThatThrownBy(() -> internalAuthTokenService.verifyToken(validBoundToken + "."))
                .isInstanceOf(InternalAuthTokenException.class)
                .hasMessageContaining("Malformed");
        assertThatThrownBy(() -> internalAuthTokenService.verifyToken(
                validBoundToken, "vector-service", "POST", "/api/vectors/history"))
                .isInstanceOf(InternalAuthTokenException.class)
                .hasMessageContaining("method");

        // 5. H-5 regression: dual-key zero-downtime rotation verifies previous key (kid=v0)
        String rotatedSecret = "new-rotated-production-secret-key-at-least-32-bytes!";
        String previousSecret = "old-previous-production-secret-key-at-least-32-bytes!";
        var prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");
        var rotatedService = new InternalAuthTokenService(
                "v2", rotatedSecret, "v1", previousSecret, "api-gateway", "vector-service", 15, 5, prodEnv);
        var oldService = new InternalAuthTokenService(
                "v1", previousSecret, "v0", "", "api-gateway", "vector-service", 15, 5, prodEnv);

        String oldKeyToken = oldService.mintToken("alice", List.of("ROLE_USER"));
        assertThat(rotatedService.verifyToken(oldKeyToken).subject()).isEqualTo("alice");
    }

    @Test
    void testDefaultDevSecret_shouldFailClosedOutsideLocalOrTestProfiles() {
        // H-2 regression: default (no profile) and staging profiles must refuse the committed dev secret
        var defaultEnv = new MockEnvironment();
        assertThatThrownBy(() -> new InternalAuthTokenService(TEST_SECRET, "api-gateway", 15, 5, defaultEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("forbidden");

        var prodAndLocalEnv = new MockEnvironment();
        prodAndLocalEnv.setActiveProfiles("prod", "local");
        assertThatThrownBy(() -> new InternalAuthTokenService(TEST_SECRET, "api-gateway", 15, 5, prodAndLocalEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("forbidden");
    }

    @Test
    @SuppressWarnings("unchecked")
    void testOversizedJsonPayload_shouldReturn413WithoutReachingBackend() {
        // H-3 regression: JSON bodies > 1MB must be rejected with RFC 9457 413 before reaching backend
        doReturn(9L).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(), any());

        String oversizedJson = "{\"pad\":\"" + "a".repeat(1_050_000) + "\"}";
        webClient.post().uri("/api/vectors/calculateMagnitude")
                .headers(headers -> headers.setBearerAuth("user.oversized-payload-tester"))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(oversizedJson)
                .exchange()
                .expectStatus().isEqualTo(413)
                .expectHeader().contentTypeCompatibleWith(Objects.requireNonNull(MediaType.APPLICATION_PROBLEM_JSON))
                .expectBody()
                .jsonPath("$.status").isEqualTo(413)
                .jsonPath("$.title").isEqualTo("Payload Too Large");

        assertThat(magnitudeBackendHits.get()).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void testAdaptiveConcurrencyShedding_shouldReturnRfc9457_503WhenConcurrencyExceeded() throws Exception {
        doReturn(9L).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(), any());

        adaptiveConcurrencyFilter.getRestLimiter().overrideLimitForTesting(2);
        slowSlotsOccupiedLatch = new CountDownLatch(2);
        releaseSlowRequestsLatch = new CountDownLatch(1);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var req1 = executor.submit(() ->
                    webClient.post().uri("/api/vectors/slow-ai")
                            .headers(headers -> headers.setBearerAuth("user.concurrency-shed-1"))
                            .exchange()
                            .expectStatus().isOk()
            );
            var req2 = executor.submit(() ->
                    webClient.post().uri("/api/vectors/slow-ai")
                            .headers(headers -> headers.setBearerAuth("user.concurrency-shed-2"))
                            .exchange()
                            .expectStatus().isOk()
            );

            assertThat(slowSlotsOccupiedLatch.await(5, TimeUnit.SECONDS)).isTrue();

            webClient.post().uri("/api/vectors/slow-ai")
                    .headers(headers -> headers.setBearerAuth("user.concurrency-shed-3"))
                    .exchange()
                    .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                    .expectHeader().valueEquals("Retry-After", "2")
                    .expectHeader().doesNotExist("X-Concurrency-Limit")
                    .expectHeader().doesNotExist("X-Concurrency-InFlight")
                    .expectHeader().contentTypeCompatibleWith(Objects.requireNonNull(MediaType.APPLICATION_PROBLEM_JSON))
                    .expectBody()
                    .jsonPath("$.title").isEqualTo("Service Unavailable")
                    .jsonPath("$.status").isEqualTo(503)
                    .jsonPath("$.instance").isEqualTo("/api/vectors/slow-ai")
                    .jsonPath("$.retryAfterSeconds").isEqualTo(2)
                    .jsonPath("$.concurrencyLimit").doesNotExist()
                    .jsonPath("$.inFlight").doesNotExist();

            assertThat(slowAiHits.get()).isEqualTo(2);

            releaseSlowRequestsLatch.countDown();
            req1.get(5, TimeUnit.SECONDS);
            req2.get(5, TimeUnit.SECONDS);
        } finally {
            releaseSlowRequestsLatch.countDown();
        }

        assertThat(adaptiveConcurrencyFilter.getRestLimiter().getInFlight()).isZero();
        webClient.post().uri("/api/vectors/slow-ai")
                .headers(headers -> headers.setBearerAuth("user.concurrency-shed-3"))
                .exchange()
                .expectStatus().isOk();
        assertThat(slowAiHits.get()).isEqualTo(3);
    }

    @Test
    void testSpammingServer_shouldTriggerRateLimiter429() {
        var patientClient = webClient.mutate()
                .responseTimeout(Objects.requireNonNull(Duration.ofSeconds(10)))
                .build();

        IntStream.range(0, 10).forEach(i ->
                patientClient.post().uri("/api/vectors/calculateMagnitude")
                        .headers(headers -> headers.setBearerAuth("mock-test-token-string"))
                        .exchange()
                        .expectStatus().isOk()
        );

        patientClient.post().uri("/api/vectors/calculateMagnitude")
                .headers(headers -> headers.setBearerAuth("mock-test-token-string"))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
                .expectHeader().valueEquals("X-RateLimit-Limit", "10")
                .expectHeader().valueEquals("X-RateLimit-Remaining", "0")
                .expectHeader().value("Retry-After", value -> {
                    int retrySeconds = Integer.parseInt(value);
                    assertThat(retrySeconds).isBetween(1, 30);
                })
                .expectBody(String.class)
                .value(body -> assertThat(body).contains("Rate limit exceeded!"));
    }

    @Test
    void testPing_shouldEnforceIpRateLimit429AndIgnoreSpoofedLeftmostXForwardedFor() {
        var patientClient = webClient.mutate()
                .responseTimeout(Objects.requireNonNull(Duration.ofSeconds(10)))
                .build();

        // C-3 regression: attacker rotates leftmost X-Forwarded-For while Cloud LB appends real client IP on the right.
        // Tomcat RemoteIpValve (right-to-left) must resolve 203.0.113.50 consistently and block the 11th request.
        IntStream.range(0, 10).forEach(i ->
                patientClient.get().uri("/api/vectors/ping")
                        .header("X-Forwarded-For", "198.51.100." + i + ", 203.0.113.50")
                        .exchange()
                        .expectStatus().isOk()
        );

        assertThat(lastVerifiedClaims.get()).isNotNull();
        assertThat(lastVerifiedClaims.get().subject()).isEqualTo("anonymous");
        assertThat(lastVerifiedClaims.get().roles()).isEmpty();

        patientClient.get().uri("/api/vectors/ping")
                .header("X-Forwarded-For", "198.51.100.99, 203.0.113.50")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
                .expectHeader().valueEquals("X-RateLimit-Limit", "10")
                .expectHeader().valueEquals("X-RateLimit-Remaining", "0")
                .expectHeader().exists("Retry-After");
    }

    @Test
    @SuppressWarnings("unchecked")
    void testValkeyOutage_shouldTripCircuitAndEnforceLocalFallback429() {
        var patientClient = webClient.mutate()
                .responseTimeout(Objects.requireNonNull(Duration.ofSeconds(10)))
                .build();

        doThrow(new RedisConnectionFailureException("Simulated Valkey cluster outage"))
                .when(redisTemplate)
                .execute(any(RedisScript.class), anyList(), any(), any());

        // Fire 10 requests as "user:outage-tester" (supported by LocalSecurityMockConfig:
        //    - Requests 1-5 fail on Redis, trip the Circuit Breaker OPEN, and fall back to local JVM memory.
        //    - Requests 6-10 short-circuit Redis completely (0 network calls) and use local JVM memory.
        IntStream.range(0, 10).forEach(i ->
                patientClient.post().uri("/api/vectors/calculateMagnitude")
                        .headers(headers -> headers.setBearerAuth("user.outage-tester"))
                        .exchange()
                        .expectStatus().isOk()
        );

        // 3. The 11th request must STILL be blocked (HTTP 429) by the Bounded Local Fallback!
        patientClient.post().uri("/api/vectors/calculateMagnitude")
                .headers(headers -> headers.setBearerAuth("user.outage-tester"))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
                .expectHeader().valueEquals("X-RateLimit-Limit", "10")
                .expectHeader().valueEquals("X-RateLimit-Remaining", "0")
                .expectHeader().exists("Retry-After");

        // 4. Out of 11 HTTP requests, Redis was only called 5 times!
        verify(redisTemplate, times(5))
                .execute(any(RedisScript.class), anyList(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testLocalFallback_shouldPreventConcurrentToctouBypass() throws Exception {
        doThrow(new RedisConnectionFailureException("Simulated Valkey cluster outage"))
                .when(redisTemplate)
                .execute(any(RedisScript.class), anyList(), any(), any());

        int totalThreads = 30;
        var readyLatch = new CountDownLatch(totalThreads);
        var startGate = new CountDownLatch(1);
        var doneLatch = new CountDownLatch(totalThreads);
        var allowedCount = new AtomicInteger(0);
        var blockedCount = new AtomicInteger(0);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < totalThreads; i++) {
                executor.submit(() -> {
                    readyLatch.countDown();
                    try {
                        startGate.await(5, TimeUnit.SECONDS);
                        var result = webClient.post().uri("/api/vectors/calculateMagnitude")
                                .headers(headers -> headers.setBearerAuth("user.concurrent-burst-tester"))
                                .exchange()
                                .returnResult(String.class);

                        if (result.getStatus().equals(HttpStatus.OK)) {
                            allowedCount.incrementAndGet();
                        } else if (result.getStatus().equals(HttpStatus.TOO_MANY_REQUESTS)) {
                            blockedCount.incrementAndGet();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }

            assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
            startGate.countDown();
            assertThat(doneLatch.await(15, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(allowedCount.get()).isEqualTo(10);
        assertThat(blockedCount.get()).isEqualTo(20);
    }

    @Test
    @SuppressWarnings("unchecked")
    void testHalfOpen_shouldProbeValkeyOnceAfterCooldownAndRecover() throws Exception {
        doThrow(new RedisConnectionFailureException("Simulated Valkey cluster outage"))
                .when(redisTemplate)
                .execute(any(RedisScript.class), anyList(), any(), any());

        IntStream.range(0, 5).forEach(i ->
                webClient.post().uri("/api/vectors/calculateMagnitude")
                        .headers(headers -> headers.setBearerAuth("user.half-open-tester"))
                        .exchange()
                        .expectStatus().isOk()
        );
        verify(redisTemplate, times(5)).execute(any(RedisScript.class), anyList(), any(), any());

        IntStream.range(0, 2).forEach(i ->
                webClient.post().uri("/api/vectors/calculateMagnitude")
                        .headers(headers -> headers.setBearerAuth("user.half-open-tester"))
                        .exchange()
                        .expectStatus().isOk()
        );
        verify(redisTemplate, times(5)).execute(any(RedisScript.class), anyList(), any(), any());

        ((AtomicLong) Objects.requireNonNull(
                ReflectionTestUtils.getField(rateLimiterFilter, "circuitOpenUntilMillis")))
                .set(System.currentTimeMillis() - 1L);

        var probeEntered = new CountDownLatch(1);
        var releaseProbe = new CountDownLatch(1);
        doAnswer(invocation -> {
            probeEntered.countDown();
            releaseProbe.await(5, TimeUnit.SECONDS);
            return 2L;
        }).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(), any());

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var firstCallFuture = executor.submit(() ->
                    webClient.post().uri("/api/vectors/calculateMagnitude")
                            .headers(headers -> headers.setBearerAuth("user.half-open-tester"))
                            .exchange()
                            .expectStatus().isOk()
            );

            assertThat(probeEntered.await(5, TimeUnit.SECONDS)).isTrue();

            webClient.post().uri("/api/vectors/calculateMagnitude")
                    .headers(headers -> headers.setBearerAuth("user.half-open-tester"))
                    .exchange()
                    .expectStatus().isOk();

            verify(redisTemplate, times(6)).execute(any(RedisScript.class), anyList(), any(), any());

            releaseProbe.countDown();
            firstCallFuture.get(5, TimeUnit.SECONDS);
        }

        doReturn(1L).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(), any());
        webClient.post().uri("/api/vectors/calculateMagnitude")
                .headers(headers -> headers.setBearerAuth("user.half-open-tester"))
                .exchange()
                .expectStatus().isOk();

        verify(redisTemplate, times(7)).execute(any(RedisScript.class), anyList(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testPostRequest_shouldNotRetryOn504() {
        doReturn(9L).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(), any());

        webClient.post().uri("/api/vectors/no-retry-post")
                .headers(headers -> headers.setBearerAuth("user.post-no-retry-tester"))
                .exchange();

        assertThat(postNoRetryHits.get()).isEqualTo(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void testGetRequest_shouldRetryOn504() {
        var patientClient = webClient.mutate()
                .responseTimeout(Objects.requireNonNull(Duration.ofSeconds(10)))
                .build();

        doReturn(9L).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(), any());

        patientClient.get().uri("/api/vectors/retry-get")
                .headers(headers -> headers.setBearerAuth("user.get-retry-tester"))
                .exchange();

        assertThat(getRetryHits.get()).isEqualTo(3);
    }

    @Test
    void testDirectExternalFallback_shouldBeDeniedOutsideForwardDispatch() {
        // H-6 regression: /fallback is internal FORWARD-only (never directly reachable by external callers)
        webClient.get().uri("/fallback")
                .exchange()
                .expectStatus().isUnauthorized();

        webClient.get().uri("/fallback")
                .headers(headers -> headers.setBearerAuth("user.spoof-tester"))
                .exchange()
                .expectStatus().isForbidden();
    }

    @Test
    @SuppressWarnings("unchecked")
    void testCircuitBreakerFallback_shouldReturnRfc9457AndPreserveOriginalForwardUri() {
        doReturn(9L).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(), any());

        webClient.post().uri("/api/vectors/trigger-fallback")
                .headers(headers -> headers.setBearerAuth("user.fallback-uri-tester"))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectHeader().valueEquals("Retry-After", "20")
                .expectHeader().contentTypeCompatibleWith(Objects.requireNonNull(MediaType.APPLICATION_PROBLEM_JSON))
                .expectBody()
                .jsonPath("$.title").isEqualTo("Service Unavailable")
                .jsonPath("$.status").isEqualTo(503)
                .jsonPath("$.detail").isEqualTo("The AI generation service is experiencing heavy traffic and is temporarily unavailable. Please retry shortly.")
                .jsonPath("$.instance").isEqualTo("/api/vectors/trigger-fallback")
                .jsonPath("$.retryAfterSeconds").isEqualTo(20)
                .jsonPath("$.timestamp").exists();
    }

    @Test
    @SuppressWarnings("unchecked")
    void testPriorityLoadShedding_shouldProtectP0OverP1AndP2AndIgnoreSpoofedXPriorityHeader() throws Exception {
        doReturn(9L).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(), any());

        // Set rest limit=10 -> P2 cap=7 (70%), P1 cap=8 (85%), P0 cap=10 (100%)
        adaptiveConcurrencyFilter.getRestLimiter().overrideLimitForTesting(10);
        slowSlotsOccupiedLatch = new CountDownLatch(7);
        releaseSlowRequestsLatch = new CountDownLatch(1);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var heldFutures = IntStream.range(0, 7)
                    .mapToObj(i -> executor.submit(() ->
                            webClient.post().uri("/api/vectors/slow-ai")
                                    .headers(h -> h.setBearerAuth("user.prio-holder-" + i))
                                    .exchange()
                                    .expectStatus().isOk()))
                    .toList();

            assertThat(slowSlotsOccupiedLatch.await(5, TimeUnit.SECONDS)).isTrue();

            // 1. P2 (free user) sending SPOOFED "X-Priority: P0_CRITICAL" must STILL be shed (503) at 70%!
            webClient.post().uri("/api/vectors/calculateMagnitude")
                    .headers(h -> h.setBearerAuth("free.spoof-attempt"))
                    .header("X-Priority", "P0_CRITICAL")
                    .exchange()
                    .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

            // 2. P1 (standard ROLE_USER) still passes at 7/10 (< 8)
            webClient.post().uri("/api/vectors/calculateMagnitude")
                    .headers(h -> h.setBearerAuth("std.paid-user"))
                    .exchange()
                    .expectStatus().isOk();

            // 3. Fill 8th slot -> now P1 sheds (even with spoofed X-Priority), while P0 (ROLE_ADMIN) STILL passes!
            slowSlotsOccupiedLatch = new CountDownLatch(1);
            var eighthFuture = executor.submit(() ->
                    webClient.post().uri("/api/vectors/slow-ai")
                            .headers(h -> h.setBearerAuth("user.prio-holder-7"))
                            .exchange()
                            .expectStatus().isOk());
            assertThat(slowSlotsOccupiedLatch.await(5, TimeUnit.SECONDS)).isTrue();

            webClient.post().uri("/api/vectors/calculateMagnitude")
                    .headers(h -> h.setBearerAuth("std.paid-shed"))
                    .header("X-Priority", "P0_CRITICAL")
                    .exchange()
                    .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

            webClient.post().uri("/api/vectors/calculateMagnitude")
                    .headers(h -> h.setBearerAuth("user.vip-enterprise"))
                    .exchange()
                    .expectStatus().isOk();

            releaseSlowRequestsLatch.countDown();
            for (var f : heldFutures) f.get(5, TimeUnit.SECONDS);
            eighthFuture.get(5, TimeUnit.SECONDS);
        } finally {
            releaseSlowRequestsLatch.countDown();
        }
    }

    private static String mintCustomJwt(Map<String, Object> header, Map<String, Object> payload, String secret) throws Exception {
        var mapper = JsonMapper.builder().build();
        var encoder = Base64.getUrlEncoder().withoutPadding();
        String h = encoder.encodeToString(mapper.writeValueAsString(header).getBytes(StandardCharsets.UTF_8));
        String p = encoder.encodeToString(mapper.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8));
        String signingInput = h + "." + p;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = encoder.encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8)));
        return signingInput + "." + sig;
    }
}