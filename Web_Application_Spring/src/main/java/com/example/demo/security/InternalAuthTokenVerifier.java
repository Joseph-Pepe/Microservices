package com.example.demo.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

// Synced 1-to-1 with api-gateway: kid dual-key rotation, native JDK 27 asymmetric Ed25519 (EdDSA) public-key verification pinned strictly per kid, 30s mounted-file hot-reload, aud/htm/htu enforcement, split("\\.", -1), fail-closed dev secret outside pure local|test, pooled Mac instances, shared JsonMapper, and zero untrusted-input reflection in error messages.
@Component
public class InternalAuthTokenVerifier {

    private static final Logger log = LoggerFactory.getLogger(InternalAuthTokenVerifier.class);

    public static final String HEADER_NAME = "X-Internal-Auth";
    public static final String PRINCIPAL_ATTRIBUTE = "X-Internal-Principal";
    private static final String DEFAULT_DEV_SECRET = "dev-only-internal-auth-hmac-secret-key-change-in-prod-32bytes!";
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final String ED25519_ALGORITHM = "Ed25519";
    private static final long FILE_RELOAD_INTERVAL_MS = 30_000L;
    private static final Base64.Decoder BASE64_URL_DECODER = Base64.getUrlDecoder();

    public enum KeyAlgorithm {
        HS256("HS256"),
        EDDSA("EdDSA");

        private final String jwtAlg;

        KeyAlgorithm(String jwtAlg) {
            this.jwtAlg = jwtAlg;
        }

        public String jwtAlg() {
            return jwtAlg;
        }
    }

    private record VerificationKey(
            String keyId,
            KeyAlgorithm algorithm,
            SecretKeySpec hmacKey,
            PublicKey edPublicKey,
            ConcurrentLinkedQueue<Mac> macPool,
            AtomicInteger macPoolSize
    ) {
        static VerificationKey hmac(String keyId, SecretKeySpec keySpec) {
            return new VerificationKey(keyId, KeyAlgorithm.HS256, keySpec, null,
                    new ConcurrentLinkedQueue<>(), new AtomicInteger(0));
        }

        static VerificationKey ed25519(String keyId, PublicKey publicKey) {
            return new VerificationKey(keyId, KeyAlgorithm.EDDSA, null, publicKey, null, null);
        }
    }

    private record KeyringSnapshot(
            String defaultKeyId,
            Map<String, VerificationKey> keysById
    ) {
    }

    private final boolean isLocalOrTestOnly;
    private final Path secretFile;
    private final Path edPublicKeyFile;
    private final String expectedIssuer;
    private final String expectedAudience;
    private final long maxTtlSeconds;
    private final long clockSkewSeconds;
    private final JsonMapper jsonMapper;
    private final int maxPoolSize;

    private final AtomicReference<KeyringSnapshot> keyringRef;
    private final AtomicLong lastReloadCheckMillis = new AtomicLong(0L);
    private volatile long lastSecretFileMtime = -1L;
    private volatile long lastEdPubFileMtime = -1L;

    public InternalAuthTokenVerifier(
            String secret,
            String expectedIssuer,
            long maxTtlSeconds,
            long clockSkewSeconds,
            Environment environment) {
        this("v1", secret, "", "v0", "", "", "", "", "", expectedIssuer, "vector-service",
                maxTtlSeconds, clockSkewSeconds, environment, JsonMapper.builder().build());
    }

    @Autowired
    public InternalAuthTokenVerifier(
            @Value("${app.internal-auth.key-id:v1}") String keyId,
            @Value("${app.internal-auth.secret:" + DEFAULT_DEV_SECRET + "}") String secret,
            @Value("${app.internal-auth.secret-file:}") String secretFile,
            @Value("${app.internal-auth.previous-key-id:v0}") String previousKeyId,
            @Value("${app.internal-auth.previous-secret:}") String previousSecret,
            @Value("${app.internal-auth.ed25519.key-id:}") String edKeyId,
            @Value("${app.internal-auth.ed25519.public-key-pem:}") String edPublicKeyPem,
            @Value("${app.internal-auth.ed25519.public-key-file:}") String edPublicKeyFile,
            @Value("${app.internal-auth.ed25519.previous-public-key-pem:}") String edPreviousPublicKeyPem,
            @Value("${app.internal-auth.expected-issuer:api-gateway}") String expectedIssuer,
            @Value("${app.internal-auth.expected-audience:vector-service}") String expectedAudience,
            @Value("${app.internal-auth.max-ttl-seconds:60}") long maxTtlSeconds,
            @Value("${app.internal-auth.clock-skew-seconds:5}") long clockSkewSeconds,
            Environment environment,
            JsonMapper jsonMapper) {

        if (expectedIssuer == null || expectedIssuer.isBlank()) {
            throw new IllegalStateException("app.internal-auth.expected-issuer must not be blank");
        }
        if (expectedAudience == null || expectedAudience.isBlank()) {
            throw new IllegalStateException("app.internal-auth.expected-audience must not be blank");
        }
        if (maxTtlSeconds <= 0) {
            throw new IllegalStateException("app.internal-auth.max-ttl-seconds must be positive");
        }

        // Fail-closed: only allow the committed dev secret in pure local/test profiles (never default, staging, or prod)
        this.isLocalOrTestOnly = environment != null
                && environment.acceptsProfiles(Profiles.of("local | test"))
                && !environment.acceptsProfiles(Profiles.of("prod"));
        this.secretFile = toOptionalPath(secretFile);
        this.edPublicKeyFile = toOptionalPath(edPublicKeyFile);
        this.expectedIssuer = expectedIssuer;
        this.expectedAudience = expectedAudience;
        this.maxTtlSeconds = maxTtlSeconds;
        this.clockSkewSeconds = Math.max(0L, clockSkewSeconds);
        this.jsonMapper = (jsonMapper != null) ? jsonMapper : JsonMapper.builder().build();
        this.maxPoolSize = Math.max(4, Runtime.getRuntime().availableProcessors() * 2);

        String resolvedKeyId = (keyId == null || keyId.isBlank()) ? "v1" : keyId.trim();
        String resolvedPrevKeyId = (previousKeyId == null || previousKeyId.isBlank()) ? "v0" : previousKeyId.trim();
        String resolvedEdKeyId = (edKeyId == null || edKeyId.isBlank()) ? resolvedKeyId : edKeyId.trim();

        Map<String, VerificationKey> keys = new LinkedHashMap<>();
        String defaultKid = null;

        // 1. Optional Ed25519 (EdDSA) public keys (zero lateral-movement blast radius)
        String activeEdPem = readOptionalFileOrInline(this.edPublicKeyFile, edPublicKeyPem);
        if (activeEdPem != null) {
            keys.put(resolvedEdKeyId, VerificationKey.ed25519(resolvedEdKeyId, parseEd25519PublicKey(activeEdPem)));
            defaultKid = resolvedEdKeyId;
        }
        if (edPreviousPublicKeyPem != null && !edPreviousPublicKeyPem.isBlank()) {
            keys.put(resolvedPrevKeyId, VerificationKey.ed25519(resolvedPrevKeyId, parseEd25519PublicKey(edPreviousPublicKeyPem)));
        }

        // 2. Active & previous HS256 keys (supported standalone or as dual-algorithm bridge during EdDSA rollout)
        String activeSecret = readOptionalFileOrInline(this.secretFile, secret);
        if (activeSecret != null && !(activeEdPem != null && DEFAULT_DEV_SECRET.equals(activeSecret))) {
            SecretKeySpec activeSpec = validateAndBuildHmacSpec(activeSecret, "secret", this.isLocalOrTestOnly);
            if (!keys.containsKey(resolvedKeyId)) {
                keys.put(resolvedKeyId, VerificationKey.hmac(resolvedKeyId, activeSpec));
                if (defaultKid == null) {
                    defaultKid = resolvedKeyId;
                }
            }
        }
        if (previousSecret != null && !previousSecret.isBlank()) {
            SecretKeySpec prevSpec = validateAndBuildHmacSpec(previousSecret, "previous-secret", this.isLocalOrTestOnly);
            if (!keys.containsKey(resolvedPrevKeyId)) {
                keys.put(resolvedPrevKeyId, VerificationKey.hmac(resolvedPrevKeyId, prevSpec));
            }
        }

        if (keys.isEmpty() || defaultKid == null) {
            throw new IllegalStateException("At least one valid HS256 secret or Ed25519 public key must be configured.");
        }

        this.keyringRef = new AtomicReference<>(new KeyringSnapshot(
                defaultKid, Collections.unmodifiableMap(new LinkedHashMap<>(keys))));

        if (this.secretFile != null && Files.isRegularFile(this.secretFile)) {
            this.lastSecretFileMtime = readFileMtime(this.secretFile);
        }
        if (this.edPublicKeyFile != null && Files.isRegularFile(this.edPublicKeyFile)) {
            this.lastEdPubFileMtime = readFileMtime(this.edPublicKeyFile);
        }
    }

    public InternalPrincipal verify(String token) {
        return verify(token, null, null);
    }

    public InternalPrincipal verify(String token, String expectedMethod, String expectedPath) {
        maybeReloadMountedKeyFiles();
        KeyringSnapshot keyring = keyringRef.get();

        if (token == null || token.isBlank()) {
            throw new InvalidInternalAuthException("Missing X-Internal-Auth token");
        }
        // Negative limit preserves trailing empty segments so "a.b.c." is rejected
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
            throw new InvalidInternalAuthException("Malformed X-Internal-Auth JWT structure");
        }

        byte[] headerBytes;
        byte[] payloadBytes;
        byte[] providedSig;
        try {
            headerBytes = BASE64_URL_DECODER.decode(parts[0]);
            payloadBytes = BASE64_URL_DECODER.decode(parts[1]);
            providedSig = BASE64_URL_DECODER.decode(parts[2]);
        } catch (IllegalArgumentException e) {
            throw new InvalidInternalAuthException("Invalid Base64URL encoding in X-Internal-Auth token", e);
        }

        JsonNode headerNode;
        try {
            headerNode = jsonMapper.readTree(headerBytes);
        } catch (JacksonException e) {
            throw new InvalidInternalAuthException("Invalid JWT header JSON", e);
        }

        JsonNode algNode = headerNode.get("alg");
        if (algNode == null || !algNode.isString()) {
            throw new InvalidInternalAuthException("Missing JWT alg header");
        }
        String tokenAlg = algNode.stringValue();
        if (!"HS256".equals(tokenAlg) && !"EdDSA".equals(tokenAlg)) {
            throw new InvalidInternalAuthException("Unsupported JWT alg (expected HS256 or EdDSA)");
        }

        VerificationKey verificationKey = resolveVerificationKey(keyring, headerNode.get("kid"));
        // Strict per-kid algorithm pinning blocks HS256-using-Ed25519-pubkey confusion attacks
        if (!verificationKey.algorithm().jwtAlg().equals(tokenAlg)) {
            throw new InvalidInternalAuthException("JWT alg does not match pinned algorithm for key id");
        }

        byte[] signingInputBytes = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8);
        if (verificationKey.algorithm() == KeyAlgorithm.HS256) {
            byte[] expectedSig = computePooledHmac(verificationKey, signingInputBytes);
            if (!MessageDigest.isEqual(expectedSig, providedSig)) {
                throw new InvalidInternalAuthException("Invalid X-Internal-Auth signature");
            }
        } else {
            if (!verifyEd25519(verificationKey.edPublicKey(), signingInputBytes, providedSig)) {
                throw new InvalidInternalAuthException("Invalid X-Internal-Auth signature");
            }
        }

        JsonNode payloadNode;
        try {
            payloadNode = jsonMapper.readTree(payloadBytes);
        } catch (JacksonException e) {
            throw new InvalidInternalAuthException("Invalid JWT payload JSON", e);
        }

        String issuer = readRequiredString(payloadNode, "iss");
        if (!expectedIssuer.equals(issuer)) {
            throw new InvalidInternalAuthException("Untrusted X-Internal-Auth issuer");
        }

        String audience = readRequiredString(payloadNode, "aud");
        if (!expectedAudience.equals(audience)) {
            throw new InvalidInternalAuthException("X-Internal-Auth audience mismatch");
        }

        String subject = readRequiredString(payloadNode, "sub");
        String jti = readRequiredString(payloadNode, "jti");
        String tokenMethod = readOptionalString(payloadNode, "htm");
        String tokenPath = readOptionalString(payloadNode, "htu");
        long iat = readRequiredLong(payloadNode, "iat");
        long exp = readRequiredLong(payloadNode, "exp");

        if (expectedMethod != null && !expectedMethod.equals(tokenMethod)) {
            throw new InvalidInternalAuthException("X-Internal-Auth HTTP method mismatch");
        }
        if (expectedPath != null && !expectedPath.equals(tokenPath)) {
            throw new InvalidInternalAuthException("X-Internal-Auth request path mismatch");
        }

        if (exp <= iat || (exp - iat) > maxTtlSeconds) {
            throw new InvalidInternalAuthException("Invalid X-Internal-Auth token lifetime");
        }

        long now = Instant.now().getEpochSecond();
        if (iat > now + clockSkewSeconds) {
            throw new InvalidInternalAuthException("X-Internal-Auth token issued in the future");
        }
        if (now >= exp + clockSkewSeconds) {
            throw new InvalidInternalAuthException("X-Internal-Auth token has expired");
        }

        List<String> roles = readRoles(payloadNode.get("roles"));
        return new InternalPrincipal(subject, roles, jti, issuer, audience, tokenMethod, tokenPath, iat, exp);
    }

    private void maybeReloadMountedKeyFiles() {
        if (secretFile == null && edPublicKeyFile == null) {
            return;
        }
        long now = System.currentTimeMillis();
        long prevCheck = lastReloadCheckMillis.get();
        if ((now - prevCheck) < FILE_RELOAD_INTERVAL_MS || !lastReloadCheckMillis.compareAndSet(prevCheck, now)) {
            return;
        }
        try {
            KeyringSnapshot current = keyringRef.get();
            Map<String, VerificationKey> updated = new LinkedHashMap<>(current.keysById());
            String nextDefault = current.defaultKeyId();
            boolean changed = false;

            if (secretFile != null) {
                long mtime = readFileMtime(secretFile);
                if (mtime > 0L && mtime != lastSecretFileMtime) {
                    String newSecret = Files.readString(secretFile, StandardCharsets.UTF_8).trim();
                    SecretKeySpec spec = validateAndBuildHmacSpec(newSecret, "secret-file", isLocalOrTestOnly);
                    String newKid = "hs-" + (mtime / 1000L);
                    updated.put(newKid, VerificationKey.hmac(newKid, spec));
                    nextDefault = newKid;
                    lastSecretFileMtime = mtime;
                    changed = true;
                }
            }
            if (edPublicKeyFile != null) {
                long mtime = readFileMtime(edPublicKeyFile);
                if (mtime > 0L && mtime != lastEdPubFileMtime) {
                    PublicKey pub = parseEd25519PublicKey(Files.readString(edPublicKeyFile, StandardCharsets.UTF_8));
                    String newKid = "ed-" + (mtime / 1000L);
                    updated.put(newKid, VerificationKey.ed25519(newKid, pub));
                    nextDefault = newKid;
                    lastEdPubFileMtime = mtime;
                    changed = true;
                }
            }
            if (changed) {
                keyringRef.set(new KeyringSnapshot(nextDefault, Collections.unmodifiableMap(updated)));
                log.info("Hot-reloaded X-Internal-Auth verification keyring (newDefaultKid={}).", nextDefault);
            }
        } catch (Exception e) {
            log.error("Failed to hot-reload X-Internal-Auth verification key file; keeping existing keyring.", e);
        }
    }

    private byte[] computePooledHmac(VerificationKey key, byte[] signingInputBytes) {
        Mac mac = key.macPool().poll();
        if (mac != null) {
            key.macPoolSize().decrementAndGet();
        } else {
            try {
                mac = Mac.getInstance(HMAC_ALGORITHM);
                mac.init(key.hmacKey());
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Failed to initialize HMAC-SHA256", e);
            }
        }
        try {
            return mac.doFinal(signingInputBytes);
        } finally {
            if (key.macPoolSize().incrementAndGet() <= maxPoolSize) {
                key.macPool().offer(mac);
            } else {
                key.macPoolSize().decrementAndGet();
            }
        }
    }

    private static boolean verifyEd25519(PublicKey publicKey, byte[] data, byte[] signatureBytes) {
        try {
            Signature verifier = Signature.getInstance(ED25519_ALGORITHM);
            verifier.initVerify(publicKey);
            verifier.update(data);
            return verifier.verify(signatureBytes);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    private static VerificationKey resolveVerificationKey(KeyringSnapshot keyring, JsonNode kidNode) {
        if (kidNode == null || kidNode.isNull()) {
            VerificationKey fallback = keyring.keysById().get(keyring.defaultKeyId());
            if (fallback == null) {
                throw new InvalidInternalAuthException("Default X-Internal-Auth verification key unavailable");
            }
            return fallback;
        }
        if (!kidNode.isString() || kidNode.stringValue().isBlank()) {
            throw new InvalidInternalAuthException("Invalid JWT kid header");
        }
        VerificationKey key = keyring.keysById().get(kidNode.stringValue());
        if (key == null) {
            throw new InvalidInternalAuthException("Unknown X-Internal-Auth key id");
        }
        return key;
    }

    private static SecretKeySpec validateAndBuildHmacSpec(String secret, String name, boolean isLocalOrTestOnly) {
        byte[] keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < 32) {
            throw new IllegalStateException("app.internal-auth." + name + " must be at least 32 bytes (256 bits)");
        }
        if (!isLocalOrTestOnly && DEFAULT_DEV_SECRET.equals(secret)) {
            throw new IllegalStateException("CRITICAL: Default dev INTERNAL_AUTH_SECRET is forbidden outside local/test profiles.");
        }
        return new SecretKeySpec(keyBytes, HMAC_ALGORITHM);
    }

    private static PublicKey parseEd25519PublicKey(String pem) {
        try {
            String body = pem.replaceAll("-----BEGIN [A-Z0-9 ]+-----", "")
                    .replaceAll("-----END [A-Z0-9 ]+-----", "")
                    .replaceAll("\\s+", "");
            byte[] der = Base64.getDecoder().decode(body);
            return KeyFactory.getInstance(ED25519_ALGORITHM).generatePublic(new X509EncodedKeySpec(der));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("Invalid Ed25519 X.509 public key PEM", e);
        }
    }

    private static Path toOptionalPath(String rawPath) {
        return (rawPath == null || rawPath.isBlank()) ? null : Path.of(rawPath.trim());
    }

    private static String readOptionalFileOrInline(Path filePath, String inlineValue) {
        if (filePath != null) {
            try {
                String content = Files.readString(filePath, StandardCharsets.UTF_8).trim();
                if (!content.isBlank()) {
                    return content;
                }
            } catch (IOException e) {
                throw new IllegalStateException("Failed to read key file: " + filePath, e);
            }
        }
        return (inlineValue == null || inlineValue.isBlank()) ? null : inlineValue.trim();
    }

    private static long readFileMtime(Path filePath) {
        try {
            return Files.getLastModifiedTime(filePath).toMillis();
        } catch (IOException e) {
            return -1L;
        }
    }

    private static String readRequiredString(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || !child.isString() || child.stringValue().isBlank()) {
            throw new InvalidInternalAuthException("Missing or invalid claim: " + field);
        }
        return child.stringValue();
    }

    private static String readOptionalString(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull()) {
            return null;
        }
        if (!child.isString()) {
            throw new InvalidInternalAuthException("Invalid string claim: " + field);
        }
        return child.stringValue();
    }

    private static long readRequiredLong(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || !child.isIntegralNumber()) {
            throw new InvalidInternalAuthException("Missing or invalid numeric claim: " + field);
        }
        return child.asLong();
    }

    private static List<String> readRoles(JsonNode rolesNode) {
        if (rolesNode == null || rolesNode.isNull()) {
            return List.of();
        }
        if (!rolesNode.isArray()) {
            throw new InvalidInternalAuthException("Invalid roles claim: expected array");
        }
        List<String> roles = new ArrayList<>();
        for (JsonNode entry : rolesNode) {
            if (!entry.isString()) {
                throw new InvalidInternalAuthException("Invalid role entry: expected string");
            }
            roles.add(entry.stringValue());
        }
        return List.copyOf(roles);
    }

    public record InternalPrincipal(
            String subject,
            List<String> roles,
            String jti,
            String issuer,
            String audience,
            String httpMethod,
            String requestPath,
            long issuedAt,
            long expiresAt
    ) {
        public boolean isAdmin() {
            return roles != null && roles.contains("ROLE_ADMIN");
        }
    }

    public static class InvalidInternalAuthException extends RuntimeException {
        public InvalidInternalAuthException(String message) {
            super(message);
        }

        public InvalidInternalAuthException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}