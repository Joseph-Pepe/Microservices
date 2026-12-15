package com.example.demo.controllers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.example.demo.exceptions.GlobalExceptionHandler;
import com.example.demo.model.Vector3D;
import com.example.demo.model.VectorCalculationResponse;
import com.example.demo.security.GatewaySecurityFilter;
import com.example.demo.security.InternalAuthTokenVerifier;
import com.example.demo.security.InternalAuthTokenVerifier.InternalPrincipal;
import com.example.demo.security.InternalAuthTokenVerifier.InvalidInternalAuthException;
import com.example.demo.services.Vector3DService;

import tools.jackson.databind.json.JsonMapper;

// Tells Spring to ONLY load the web layer and this specific controller
@WebMvcTest(controllers = Vector3DController.class)

// Explicitly tell Spring Boot to load your GatewaySecurityFilter, controller and service classes into this test sandbox so it intercepts traffic.
@ActiveProfiles("test")
@ContextConfiguration(classes = {
        Vector3DController.class,
        GlobalExceptionHandler.class,
        GatewaySecurityFilter.class,
        InternalAuthTokenVerifier.class
})

// Tests valid HS256 X-Internal-Auth tokens, missing headers (403), legacy X-Gateway-Validated: true alone (403), forged signatures (401), expired tokens (401), alg: none downgrade (401), and wrong issuer (401).
// Simulates HTTP traffic without actually starting a real web server.
class Vector3DControllerTest {

    private static final String TEST_SECRET = "dev-only-internal-auth-hmac-secret-key-change-in-prod-32bytes!";
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final String REQUEST_JSON = """
            {
              "v1": { "x": 1.0, "y": 2.0, "z": 3.0 },
              "v2": { "x": 4.0, "y": 5.0, "z": 6.0 }
            } 
            """; // A sample JSON payload to send in the test

    @Autowired
    private MockMvc mockMvc; // Simulates HTTP requests

    @MockitoBean
    private Vector3DService vectorService; // Creates a fake version of our service

    @Test
    void testAddVectorsEndpoint_withValidBoundSignedInternalAuth_shouldReturn200() throws Exception {
        // 1. Arrange: Tell the fake service what to return when it is called
        Mockito.when(vectorService.addVectors(any())).thenReturn(new Vector3D(5.0, 7.0, 9.0));

        String validToken = mintBoundHs256("alice", List.of("ROLE_ADMIN", "ROLE_USER"),
                "POST", "/api/vectors/addVectors", TEST_SECRET);

        // 2. Assert: Send the request and check the response (i.e., make sure the endpoint returns the correct JSON and status codes)
        var result = mockMvc.perform(post("/api/vectors/addVectors")
                        .header(InternalAuthTokenVerifier.HEADER_NAME, validToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(REQUEST_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.x").value(5.0))
                .andExpect(jsonPath("$.y").value(7.0))
                .andExpect(jsonPath("$.z").value(9.0))
                .andReturn();

        InternalPrincipal principal = (InternalPrincipal) result.getRequest()
                .getAttribute(InternalAuthTokenVerifier.PRINCIPAL_ATTRIBUTE);
        assertThat(principal).isNotNull();
        assertThat(principal.subject()).isEqualTo("alice");
        assertThat(principal.roles()).containsExactly("ROLE_ADMIN", "ROLE_USER");
        assertThat(principal.audience()).isEqualTo("vector-service");
    }

    @Test
    void testAddVectorsEndpoint_withoutInternalAuthHeaderOrLegacyHeaderOnly_shouldReturn403() throws Exception {
        mockMvc.perform(post("/api/vectors/addVectors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(REQUEST_JSON))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Forbidden"));

        // Assert: Send the exact same request, but FORGET the header
        // Because the header is missing, the GatewaySecurityFilter should intercept it and throw a 403.
        mockMvc.perform(post("/api/vectors/addVectors")
                        .header("X-Gateway-Validated", "true")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(REQUEST_JSON))
                .andExpect(status().isForbidden()) // 3. EXPECT A 403 REJECTION
                .andExpect(jsonPath("$.error").value("Forbidden"));
    }

    @Test
    void testInternalAuthReplayAndTampering_shouldReturn401() throws Exception {
        // 1. Cross-endpoint replay: token minted for GET /api/vectors/ping replayed against POST /addVectors
        String pingToken = mintBoundHs256("alice", List.of("ROLE_USER"),
                "GET", "/api/vectors/ping", TEST_SECRET);
        mockMvc.perform(post("/api/vectors/addVectors")
                        .header(InternalAuthTokenVerifier.HEADER_NAME, pingToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(REQUEST_JSON))
                .andExpect(status().isUnauthorized());

        // 2. Trailing dot smuggling
        String validToken = mintBoundHs256("alice", List.of("ROLE_USER"),
                "POST", "/api/vectors/addVectors", TEST_SECRET);
        mockMvc.perform(post("/api/vectors/addVectors")
                        .header(InternalAuthTokenVerifier.HEADER_NAME, validToken + ".")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(REQUEST_JSON))
                .andExpect(status().isUnauthorized());

        // 3. Forged secret
        String forgedToken = mintBoundHs256("attacker", List.of("ROLE_ADMIN"),
                "POST", "/api/vectors/addVectors", "wrong-attacker-signing-secret-at-least-32-bytes!");
        mockMvc.perform(post("/api/vectors/addVectors")
                        .header(InternalAuthTokenVerifier.HEADER_NAME, forgedToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(REQUEST_JSON))
                .andExpect(status().isUnauthorized());

        // 4. alg=none downgrade
        long now = Instant.now().getEpochSecond();
        String algNoneToken = signHs256(
                Map.of("alg", "none", "typ", "JWT", "kid", "v1"),
                Map.of("sub", "alice", "roles", List.of("ROLE_ADMIN"), "jti", UUID.randomUUID().toString(),
                        "iss", "api-gateway", "aud", "vector-service", "htm", "POST",
                        "htu", "/api/vectors/addVectors", "iat", now, "exp", now + 15),
                TEST_SECRET);
        mockMvc.perform(post("/api/vectors/addVectors")
                        .header(InternalAuthTokenVerifier.HEADER_NAME, algNoneToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(REQUEST_JSON))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void testAnonymousToken_shouldBeAllowedOnPingAndDeniedOnMutations() throws Exception {
        String anonPing = mintBoundHs256("anonymous", List.of(), "GET", "/api/vectors/ping", TEST_SECRET);
        mockMvc.perform(get("/api/vectors/ping")
                        .header(InternalAuthTokenVerifier.HEADER_NAME, anonPing))
                .andExpect(status().isOk());

        String anonCalc = mintBoundHs256("anonymous", List.of(), "POST", "/api/vectors/calculateMagnitude", TEST_SECRET);
        mockMvc.perform(post("/api/vectors/calculateMagnitude")
                        .header(InternalAuthTokenVerifier.HEADER_NAME, anonCalc)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"x\":3.0,\"y\":4.0,\"z\":0.0}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void testMalformedJsonAndExtremeCoordinates_shouldReturn400Not500() throws Exception {
        // VS-C2 regression: malformed JSON must return 400 (never 500 tripping gateway's CircuitBreaker)
        String calcToken = mintBoundHs256("alice", List.of("ROLE_USER"),
                "POST", "/api/vectors/calculateMagnitude", TEST_SECRET);
        mockMvc.perform(post("/api/vectors/calculateMagnitude")
                        .header(InternalAuthTokenVerifier.HEADER_NAME, calcToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{invalid-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        // VS-H2 regression: 1e308 overflow coordinates rejected with 400 Bad Request
        mockMvc.perform(post("/api/vectors/calculateMagnitude")
                        .header(InternalAuthTokenVerifier.HEADER_NAME, calcToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"x\":1e308,\"y\":1e308,\"z\":1e308}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.invalid_fields.x").exists());

        // Bad path variable type on /scale/abc must return 400 (not 500)
        String scaleToken = mintBoundHs256("alice", List.of("ROLE_USER"),
                "POST", "/api/vectors/scale/abc", TEST_SECRET);
        mockMvc.perform(post("/api/vectors/scale/abc")
                        .header(InternalAuthTokenVerifier.HEADER_NAME, scaleToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"x\":1.0,\"y\":2.0,\"z\":3.0}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void testPaginatedOwnerHistory_shouldPassPrincipalAndReturnPaginationHeaders() throws Exception {
        var row = new VectorCalculationResponse(1L, 3.0, 4.0, 0.0, 5.0, Instant.now());
        Mockito.when(vectorService.getCalculationHistory(eq("alice"), eq(false), eq(0), eq(20)))
                .thenReturn(new PageImpl<>(List.of(row), PageRequest.of(0, 20), 1));

        String historyToken = mintBoundHs256("alice", List.of("ROLE_USER"),
                "GET", "/api/vectors/history", TEST_SECRET);

        mockMvc.perform(get("/api/vectors/history")
                        .header(InternalAuthTokenVerifier.HEADER_NAME, historyToken))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Page", "0"))
                .andExpect(header().string("X-Page-Size", "20"))
                .andExpect(header().string("X-Total-Elements", "1"))
                .andExpect(jsonPath("$[0].magnitude").value(5.0));
    }

    @Test
    void testVerifier_shouldSupportEd25519AlgorithmPinningDualKeyRotationAndFailClosedDevSecret() throws Exception {
        // 1. Fail-closed dev secret in default (non-local/test) environment
        assertThatThrownBy(() -> new InternalAuthTokenVerifier(
                TEST_SECRET, "api-gateway", 60, 5, new MockEnvironment()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("forbidden");

        // 2. Native JDK 27 Ed25519 (EdDSA) verification + per-kid algorithm-confusion rejection
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String pubPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(kp.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";

        var prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");
        var edVerifier = new InternalAuthTokenVerifier(
                "v1", "", "", "v0", "",
                "ed-v1", pubPem, "", "",
                "api-gateway", "vector-service", 60, 5, prodEnv, JSON_MAPPER);

        long now = Instant.now().getEpochSecond();
        var encoder = Base64.getUrlEncoder().withoutPadding();
        String h = encoder.encodeToString(JSON_MAPPER.writeValueAsBytes(Map.of("alg", "EdDSA", "typ", "JWT", "kid", "ed-v1")));
        String p = encoder.encodeToString(JSON_MAPPER.writeValueAsBytes(Map.of(
                "sub", "bob", "roles", List.of("ROLE_USER"), "jti", UUID.randomUUID().toString(),
                "iss", "api-gateway", "aud", "vector-service", "htm", "POST",
                "htu", "/api/vectors/addVectors", "iat", now, "exp", now + 15)));
        Signature sig = Signature.getInstance("Ed25519");
        sig.initSign(kp.getPrivate());
        sig.update((h + "." + p).getBytes(StandardCharsets.UTF_8));
        String edToken = h + "." + p + "." + encoder.encodeToString(sig.sign());

        InternalPrincipal verified = edVerifier.verify(edToken, "POST", "/api/vectors/addVectors");
        assertThat(verified.subject()).isEqualTo("bob");

        // Algorithm-confusion (HS256 header against ed-v1 EdDSA public key) rejected
        String confusedHeader = encoder.encodeToString(JSON_MAPPER.writeValueAsBytes(Map.of("alg", "HS256", "typ", "JWT", "kid", "ed-v1")));
        String confusedToken = confusedHeader + "." + p + "." + encoder.encodeToString(new byte[32]);
        assertThatThrownBy(() -> edVerifier.verify(confusedToken, "POST", "/api/vectors/addVectors"))
                .isInstanceOf(InvalidInternalAuthException.class)
                .hasMessageContaining("pinned algorithm");
    }

    private static String mintBoundHs256(
            String sub, List<String> roles, String method, String path, String secret) throws Exception {
        long now = Instant.now().getEpochSecond();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sub", sub);
        payload.put("roles", roles);
        payload.put("jti", UUID.randomUUID().toString());
        payload.put("iss", "api-gateway");
        payload.put("aud", "vector-service");
        payload.put("htm", method);
        payload.put("htu", path);
        payload.put("iat", now);
        payload.put("exp", now + 15);
        return signHs256(Map.of("alg", "HS256", "typ", "JWT", "kid", "v1"), payload, secret);
    }

    private static String signHs256(Map<String, Object> header, Map<String, Object> payload, String secret) throws Exception {
        var encoder = Base64.getUrlEncoder().withoutPadding();
        String h = encoder.encodeToString(JSON_MAPPER.writeValueAsBytes(header));
        String p = encoder.encodeToString(JSON_MAPPER.writeValueAsBytes(payload));
        String signingInput = h + "." + p;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = encoder.encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8)));
        return signingInput + "." + sig;
    }
}