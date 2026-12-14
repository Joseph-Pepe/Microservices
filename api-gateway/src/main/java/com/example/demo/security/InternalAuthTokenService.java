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
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Collections;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

@Component
public class InternalAuthTokenService {

    private static final Logger log = LoggerFactory.getLogger(InternalAuthTokenService.class);

    public static final String HEADER_NAME = "X-Internal-Auth";
    public static final String LEGACY_HEADER_NAME = "X-Gateway-Validated";
    private static final String DEFAULT_DEV_SECRET = "dev-only-internal-auth-hmac-secret-key-change-in-prod-32bytes!";
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final String ED25519_ALGORITHM = "Ed25519";
    private static final long FILE_RELOAD_INTERVAL_MS = 30_000L;
    private static final Base64.Encoder BASE64_URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder BASE64_URL_DECODER = Base64.getUrlDecoder();

    public enum SigningAlgorithm {
        HS256("HS256"),
        EDDSA("EdDSA");

        private final String jwtAlg;

        SigningAlgorithm(String jwtAlg) {
            this.jwtAlg = jwtAlg;
        }

        public String jwtAlg() {
            return jwtAlg;
        }

        public static SigningAlgorithm parse(String raw) {
            if (raw == null || raw.isBlank() || "HS256".equalsIgnoreCase(raw.trim())) {
                return HS256;
            }
            if ("EdDSA".equalsIgnoreCase(raw.trim()) || "Ed25519".equalsIgnoreCase(raw.trim())) {
                return EDDSA;
            }
            throw new IllegalStateException("Unsupported app.internal-auth.algorithm: " + raw + " (expected HS256 or EdDSA)");
        }
    }

    private record VerificationKey(
            String keyId,
            SigningAlgorithm algorithm,
            SecretKeySpec hmacKey,
            PublicKey edPublicKey
    ) {
    }

    private record SigningMaterial(
            String activeKeyId,
            SigningAlgorithm activeAlgorithm,
            SecretKeySpec activeHmacKey,
            PrivateKey activeEdPrivateKey,
            String precomputedHeaderPrefix,
            Map<String, VerificationKey> verificationKeyring,
            ConcurrentLinkedQueue<Mac> activeMacPool,
            AtomicInteger activeMacPoolSize,
            ConcurrentLinkedQueue<Signature> activeEdSignPool,
            AtomicInteger activeEdSignPoolSize
    ) {
    }

    private final SigningAlgorithm configuredAlgorithm;
    private final boolean isLocalOrTestOnly;
    private final Path secretOrPrivateKeyFile;
    private final Path publicKeyFile;
    private final String issuer;
    private final String defaultAudience;
    private final long ttlSeconds;
    private final long maxAcceptedTtlSeconds;
    private final long clockSkewSeconds;
    private final JsonMapper jsonMapper;
    private final int maxPoolSize;

    private final AtomicReference<SigningMaterial> signingMaterialRef;
    private final AtomicLong lastReloadCheckMillis = new AtomicLong(0L);
    private volatile long lastObservedFileMtimeMillis = -1L;

    private final ConcurrentLinkedQueue<SecureRandom> rngPool = new ConcurrentLinkedQueue<>();
    private final AtomicInteger rngPoolSize = new AtomicInteger(0);

    public InternalAuthTokenService(
            String secret,
            String issuer,
            long ttlSeconds,
            long clockSkewSeconds,
            Environment environment) {
        this("HS256", "v1", secret, "", "v0", "", "", "", "", "", "", issuer, "vector-service",
                ttlSeconds, clockSkewSeconds, environment, JsonMapper.builder().build());
    }

    public InternalAuthTokenService(
            String keyId,
            String secret,
            String previousKeyId,
            String previousSecret,
            String issuer,
            String defaultAudience,
            long ttlSeconds,
            long clockSkewSeconds,
            Environment environment) {
        this("HS256", keyId, secret, "", previousKeyId, previousSecret, "", "", "", "", "", issuer, defaultAudience,
                ttlSeconds, clockSkewSeconds, environment, JsonMapper.builder().build());
    }

    @Autowired
    public InternalAuthTokenService(
            @Value("${app.internal-auth.algorithm:HS256}") String algorithm,
            @Value("${app.internal-auth.key-id:v1}") String keyId,
            @Value("${app.internal-auth.secret:" + DEFAULT_DEV_SECRET + "}") String secret,
            @Value("${app.internal-auth.secret-file:}") String secretFile,
            @Value("${app.internal-auth.previous-key-id:v0}") String previousKeyId,
            @Value("${app.internal-auth.previous-secret:}") String previousSecret,
            @Value("${app.internal-auth.ed25519.private-key-pem:}") String edPrivateKeyPem,
            @Value("${app.internal-auth.ed25519.private-key-file:}") String edPrivateKeyFile,
            @Value("${app.internal-auth.ed25519.public-key-pem:}") String edPublicKeyPem,
            @Value("${app.internal-auth.ed25519.public-key-file:}") String edPublicKeyFile,
            @Value("${app.internal-auth.ed25519.previous-public-key-pem:}") String edPreviousPublicKeyPem,
            @Value("${app.internal-auth.issuer:api-gateway}") String issuer,
            @Value("${app.internal-auth.audience:vector-service}") String defaultAudience,
            @Value("${app.internal-auth.ttl-seconds:15}") long ttlSeconds,
            @Value("${app.internal-auth.clock-skew-seconds:5}") long clockSkewSeconds,
            Environment environment,
            JsonMapper jsonMapper) {

        if (keyId == null || keyId.isBlank()) {
            throw new IllegalStateException("app.internal-auth.key-id must not be blank");
        }
        if (issuer == null || issuer.isBlank()) {
            throw new IllegalStateException("app.internal-auth.issuer must not be blank");
        }
        if (defaultAudience == null || defaultAudience.isBlank()) {
            throw new IllegalStateException("app.internal-auth.audience must not be blank");
        }
        if (ttlSeconds <= 0 || ttlSeconds > 60) {
            throw new IllegalStateException("app.internal-auth.ttl-seconds must be between 1 and 60 seconds");
        }

        this.configuredAlgorithm = SigningAlgorithm.parse(algorithm);
        this.isLocalOrTestOnly = environment != null
                && environment.acceptsProfiles(Profiles.of("local | test"))
                && !environment.acceptsProfiles(Profiles.of("prod"));
        this.issuer = issuer;
        this.defaultAudience = defaultAudience;
        this.ttlSeconds = ttlSeconds;
        this.maxAcceptedTtlSeconds = Math.max(60L, ttlSeconds);
        this.clockSkewSeconds = Math.max(0L, clockSkewSeconds);
        this.jsonMapper = (jsonMapper != null) ? jsonMapper : JsonMapper.builder().build();
        this.maxPoolSize = Math.max(4, Runtime.getRuntime().availableProcessors() * 2);

        String resolvedPrevKeyId = (previousKeyId == null || previousKeyId.isBlank()) ? "v0" : previousKeyId;
        Map<String, VerificationKey> keyring = new LinkedHashMap<>();

        if (this.configuredAlgorithm == SigningAlgorithm.EDDSA) {
            this.secretOrPrivateKeyFile = toOptionalPath(edPrivateKeyFile);
            this.publicKeyFile = toOptionalPath(edPublicKeyFile);

            String activePrivPem = readFileOrInline(this.secretOrPrivateKeyFile, edPrivateKeyPem, "Ed25519 private key");
            String activePubPem = readFileOrInline(this.publicKeyFile, edPublicKeyPem, "Ed25519 public key");
            PrivateKey activePriv = parseEd25519PrivateKey(activePrivPem);
            PublicKey activePub = parseEd25519PublicKey(activePubPem);
            keyring.put(keyId, new VerificationKey(keyId, SigningAlgorithm.EDDSA, null, activePub));

            if (edPreviousPublicKeyPem != null && !edPreviousPublicKeyPem.isBlank()) {
                keyring.put(resolvedPrevKeyId, new VerificationKey(
                        resolvedPrevKeyId, SigningAlgorithm.EDDSA, null, parseEd25519PublicKey(edPreviousPublicKeyPem)));
            }
            // Optional dual-algorithm bridge during HS256 -> EdDSA rollout
            if (previousSecret != null && !previousSecret.isBlank()) {
                SecretKeySpec prevHmac = validateAndBuildHmacSpec(previousSecret, "previous-secret", this.isLocalOrTestOnly);
                keyring.put("hs256-" + resolvedPrevKeyId, new VerificationKey(
                        "hs256-" + resolvedPrevKeyId, SigningAlgorithm.HS256, prevHmac, null));
            }

            this.signingMaterialRef = new AtomicReference<>(buildMaterial(
                    keyId, SigningAlgorithm.EDDSA, null, activePriv, keyring));
        } else {
            this.secretOrPrivateKeyFile = toOptionalPath(secretFile);
            this.publicKeyFile = null;

            String activeSecret = readFileOrInline(this.secretOrPrivateKeyFile, secret, "HMAC secret");
            SecretKeySpec activeSpec = validateAndBuildHmacSpec(activeSecret, "secret", this.isLocalOrTestOnly);
            keyring.put(keyId, new VerificationKey(keyId, SigningAlgorithm.HS256, activeSpec, null));

            if (previousSecret != null && !previousSecret.isBlank()) {
                SecretKeySpec prevSpec = validateAndBuildHmacSpec(previousSecret, "previous-secret", this.isLocalOrTestOnly);
                keyring.put(resolvedPrevKeyId, new VerificationKey(resolvedPrevKeyId, SigningAlgorithm.HS256, prevSpec, null));
            }

            this.signingMaterialRef = new AtomicReference<>(buildMaterial(
                    keyId, SigningAlgorithm.HS256, activeSpec, null, keyring));
        }

        if (this.secretOrPrivateKeyFile != null && Files.isRegularFile(this.secretOrPrivateKeyFile)) {
            this.lastObservedFileMtimeMillis = readFileMtime(this.secretOrPrivateKeyFile);
        }
    }

    public String mintToken(String subject, List<String> roles) {
        return mintToken(subject, roles, defaultAudience, null, null);
    }

    public String mintToken(
            String subject,
            List<String> roles,
            String audience,
            String httpMethod,
            String requestPath) {
        maybeReloadMountedKeyFile();
        SigningMaterial material = signingMaterialRef.get();

        String resolvedSubject = (subject == null || subject.isBlank()) ? "anonymous" : subject;
        List<String> resolvedRoles = (roles == null) ? List.of() : roles;
        String resolvedAudience = (audience == null || audience.isBlank()) ? defaultAudience : audience;
        long nowSeconds = Instant.now().getEpochSecond();

        Map<String, Object> payload = new LinkedHashMap<>(12);
        payload.put("sub", resolvedSubject);
        payload.put("roles", resolvedRoles);
        payload.put("jti", nextJti());
        payload.put("iss", issuer);
        payload.put("aud", resolvedAudience);
        if (httpMethod != null && !httpMethod.isBlank()) {
            payload.put("htm", httpMethod);
        }
        if (requestPath != null && !requestPath.isBlank()) {
            payload.put("htu", requestPath);
        }
        payload.put("iat", nowSeconds);
        payload.put("exp", nowSeconds + ttlSeconds);

        String payloadB64 = BASE64_URL_ENCODER.encodeToString(jsonMapper.writeValueAsBytes(payload));
        String signingInput = material.precomputedHeaderPrefix() + payloadB64;
        byte[] sigBytes = signWithActiveMaterial(material, signingInput.getBytes(StandardCharsets.UTF_8));
        return signingInput + "." + BASE64_URL_ENCODER.encodeToString(sigBytes);
    }

    public InternalClaims verifyToken(String token) {
        return verifyToken(token, null, null, null);
    }

    public InternalClaims verifyToken(
            String token,
            String expectedAudience,
            String expectedMethod,
            String expectedPath) {
        maybeReloadMountedKeyFile();
        SigningMaterial material = signingMaterialRef.get();

        if (token == null || token.isBlank()) {
            throw new InternalAuthTokenException("Missing X-Internal-Auth token");
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
            throw new InternalAuthTokenException("Malformed X-Internal-Auth JWT structure");
        }

        byte[] headerBytes;
        byte[] payloadBytes;
        byte[] providedSig;
        try {
            headerBytes = BASE64_URL_DECODER.decode(parts[0]);
            payloadBytes = BASE64_URL_DECODER.decode(parts[1]);
            providedSig = BASE64_URL_DECODER.decode(parts[2]);
        } catch (IllegalArgumentException e) {
            throw new InternalAuthTokenException("Invalid Base64URL encoding in X-Internal-Auth token", e);
        }

        JsonNode headerNode;
        try {
            headerNode = jsonMapper.readTree(headerBytes);
        } catch (JacksonException e) {
            throw new InternalAuthTokenException("Invalid JWT header JSON", e);
        }

        JsonNode algNode = headerNode.get("alg");
        if (algNode == null || !algNode.isString()) {
            throw new InternalAuthTokenException("Missing JWT alg header");
        }
        String tokenAlg = algNode.stringValue();
        if (!"HS256".equals(tokenAlg) && !"EdDSA".equals(tokenAlg)) {
            throw new InternalAuthTokenException("Unsupported JWT alg (expected HS256 or EdDSA)");
        }

        VerificationKey verificationKey = resolveVerificationKey(material, headerNode.get("kid"));
        // Strict per-kid algorithm pinning blocks HS256-using-Ed25519-pubkey confusion attacks
        if (!verificationKey.algorithm().jwtAlg().equals(tokenAlg)) {
            throw new InternalAuthTokenException("JWT alg does not match pinned algorithm for key id");
        }

        byte[] signingInputBytes = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8);
        if (verificationKey.algorithm() == SigningAlgorithm.HS256) {
            byte[] expectedSig = (verificationKey.hmacKey() == material.activeHmacKey())
                    ? computePooledHmac(material, signingInputBytes)
                    : computeHmacWithKey(verificationKey.hmacKey(), signingInputBytes);
            if (!MessageDigest.isEqual(expectedSig, providedSig)) {
                throw new InternalAuthTokenException("Invalid X-Internal-Auth signature");
            }
        } else {
            if (!verifyEd25519(verificationKey.edPublicKey(), signingInputBytes, providedSig)) {
                throw new InternalAuthTokenException("Invalid X-Internal-Auth signature");
            }
        }

        JsonNode payloadNode;
        try {
            payloadNode = jsonMapper.readTree(payloadBytes);
        } catch (JacksonException e) {
            throw new InternalAuthTokenException("Invalid JWT payload JSON", e);
        }

        String tokenIss = readRequiredString(payloadNode, "iss");
        if (!issuer.equals(tokenIss)) {
            throw new InternalAuthTokenException("Untrusted X-Internal-Auth issuer");
        }

        String tokenSub = readRequiredString(payloadNode, "sub");
        String tokenJti = readRequiredString(payloadNode, "jti");
        String tokenAud = readOptionalString(payloadNode, "aud");
        String tokenHtm = readOptionalString(payloadNode, "htm");
        String tokenHtu = readOptionalString(payloadNode, "htu");
        long iat = readRequiredLong(payloadNode, "iat");
        long exp = readRequiredLong(payloadNode, "exp");

        if (expectedAudience != null && !expectedAudience.equals(tokenAud)) {
            throw new InternalAuthTokenException("X-Internal-Auth audience mismatch");
        }
        if (expectedMethod != null && !expectedMethod.equals(tokenHtm)) {
            throw new InternalAuthTokenException("X-Internal-Auth HTTP method mismatch");
        }
        if (expectedPath != null && !expectedPath.equals(tokenHtu)) {
            throw new InternalAuthTokenException("X-Internal-Auth request path mismatch");
        }

        if (exp <= iat || (exp - iat) > maxAcceptedTtlSeconds) {
            throw new InternalAuthTokenException("Invalid X-Internal-Auth token TTL");
        }

        long now = Instant.now().getEpochSecond();
        if (iat > now + clockSkewSeconds) {
            throw new InternalAuthTokenException("X-Internal-Auth token issued in the future");
        }
        if (now >= exp + clockSkewSeconds) {
            throw new InternalAuthTokenException("X-Internal-Auth token has expired");
        }

        List<String> roles = readRoles(payloadNode.get("roles"));
        return new InternalClaims(tokenSub, roles, tokenJti, tokenIss, iat, exp, tokenAud, tokenHtm, tokenHtu);
    }

    /**
     * FP-S3: Exports RFC 8037 OKP JWKS containing ONLY Ed25519 public keys for downstream services.
     * Never exports symmetric HS256 secrets or private keys.
     */
    public Map<String, Object> exportPublicJwks() {
        SigningMaterial material = signingMaterialRef.get();
        List<Map<String, Object>> keys = new ArrayList<>();
        for (VerificationKey entry : material.verificationKeyring().values()) {
            if (entry.algorithm() == SigningAlgorithm.EDDSA && entry.edPublicKey() != null) {
                byte[] spki = entry.edPublicKey().getEncoded();
                byte[] raw32 = Arrays.copyOfRange(spki, spki.length - 32, spki.length);
                Map<String, Object> jwk = new LinkedHashMap<>();
                jwk.put("kty", "OKP");
                jwk.put("crv", "Ed25519");
                jwk.put("use", "sig");
                jwk.put("alg", "EdDSA");
                jwk.put("kid", entry.keyId());
                jwk.put("x", BASE64_URL_ENCODER.encodeToString(raw32));
                keys.add(jwk);
            }
        }
        return Map.of("keys", keys);
    }

    /**
     * FP-S3: Zero-downtime Secret Manager mounted-file rotation (preserves previous key in verification keyring).
     */
    private void maybeReloadMountedKeyFile() {
        if (secretOrPrivateKeyFile == null) {
            return;
        }
        long now = System.currentTimeMillis();
        long prevCheck = lastReloadCheckMillis.get();
        if ((now - prevCheck) < FILE_RELOAD_INTERVAL_MS || !lastReloadCheckMillis.compareAndSet(prevCheck, now)) {
            return;
        }
        try {
            long currentMtime = readFileMtime(secretOrPrivateKeyFile);
            if (currentMtime <= 0L || currentMtime == lastObservedFileMtimeMillis) {
                return;
            }
            SigningMaterial current = signingMaterialRef.get();
            Map<String, VerificationKey> nextKeyring = new LinkedHashMap<>(current.verificationKeyring());
            String rotatedKid = current.activeKeyId() + "-r" + (currentMtime / 1000L);

            if (configuredAlgorithm == SigningAlgorithm.EDDSA && publicKeyFile != null) {
                PrivateKey newPriv = parseEd25519PrivateKey(Files.readString(secretOrPrivateKeyFile, StandardCharsets.UTF_8));
                PublicKey newPub = parseEd25519PublicKey(Files.readString(publicKeyFile, StandardCharsets.UTF_8));
                nextKeyring.put(rotatedKid, new VerificationKey(rotatedKid, SigningAlgorithm.EDDSA, null, newPub));
                signingMaterialRef.set(buildMaterial(rotatedKid, SigningAlgorithm.EDDSA, null, newPriv, nextKeyring));
            } else if (configuredAlgorithm == SigningAlgorithm.HS256) {
                String newSecret = Files.readString(secretOrPrivateKeyFile, StandardCharsets.UTF_8).trim();
                SecretKeySpec newSpec = validateAndBuildHmacSpec(newSecret, "secret-file", isLocalOrTestOnly);
                nextKeyring.put(rotatedKid, new VerificationKey(rotatedKid, SigningAlgorithm.HS256, newSpec, null));
                signingMaterialRef.set(buildMaterial(rotatedKid, SigningAlgorithm.HS256, newSpec, null, nextKeyring));
            }
            lastObservedFileMtimeMillis = currentMtime;
            log.info("Hot-reloaded X-Internal-Auth signing key (alg={}, newKid={}) without pod restart.",
                    configuredAlgorithm.jwtAlg(), rotatedKid);
        } catch (Exception e) {
            log.error("Failed to hot-reload X-Internal-Auth key file; retaining previous active key.", e);
        }
    }

    private SigningMaterial buildMaterial(
            String activeKeyId,
            SigningAlgorithm algorithm,
            SecretKeySpec activeHmacKey,
            PrivateKey activeEdPrivateKey,
            Map<String, VerificationKey> keyring) {
        Map<String, Object> staticHeader = new LinkedHashMap<>();
        staticHeader.put("alg", algorithm.jwtAlg());
        staticHeader.put("typ", "JWT");
        staticHeader.put("kid", activeKeyId);
        String headerPrefix = BASE64_URL_ENCODER.encodeToString(jsonMapper.writeValueAsBytes(staticHeader)) + ".";

        return new SigningMaterial(
                activeKeyId,
                algorithm,
                activeHmacKey,
                activeEdPrivateKey,
                headerPrefix,
                Collections.unmodifiableMap(new LinkedHashMap<>(keyring)),
                new ConcurrentLinkedQueue<>(),
                new AtomicInteger(0),
                new ConcurrentLinkedQueue<>(),
                new AtomicInteger(0)
        );
    }

    private byte[] signWithActiveMaterial(SigningMaterial material, byte[] signingInputBytes) {
        if (material.activeAlgorithm() == SigningAlgorithm.EDDSA) {
            return computePooledEd25519Signature(material, signingInputBytes);
        }
        return computePooledHmac(material, signingInputBytes);
    }

    private byte[] computePooledHmac(SigningMaterial material, byte[] signingInputBytes) {
        Mac mac = material.activeMacPool().poll();
        if (mac != null) {
            material.activeMacPoolSize().decrementAndGet();
        } else {
            try {
                mac = Mac.getInstance(HMAC_ALGORITHM);
                mac.init(material.activeHmacKey());
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Failed to initialize HMAC-SHA256", e);
            }
        }
        try {
            return mac.doFinal(signingInputBytes);
        } finally {
            if (material.activeMacPoolSize().incrementAndGet() <= maxPoolSize) {
                material.activeMacPool().offer(mac);
            } else {
                material.activeMacPoolSize().decrementAndGet();
            }
        }
    }

    private byte[] computePooledEd25519Signature(SigningMaterial material, byte[] signingInputBytes) {
        Signature sig = material.activeEdSignPool().poll();
        if (sig != null) {
            material.activeEdSignPoolSize().decrementAndGet();
        } else {
            try {
                sig = Signature.getInstance(ED25519_ALGORITHM);
                sig.initSign(material.activeEdPrivateKey());
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Failed to initialize Ed25519 Signature", e);
            }
        }
        boolean reusable = false;
        try {
            sig.update(signingInputBytes);
            byte[] signed = sig.sign();
            reusable = true;
            return signed;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to sign Ed25519 JWT", e);
        } finally {
            if (reusable && material.activeEdSignPoolSize().incrementAndGet() <= maxPoolSize) {
                material.activeEdSignPool().offer(sig);
            } else if (reusable) {
                material.activeEdSignPoolSize().decrementAndGet();
            }
        }
    }

    private static byte[] computeHmacWithKey(SecretKeySpec keySpec, byte[] data) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(keySpec);
            return mac.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", e);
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

    private static VerificationKey resolveVerificationKey(SigningMaterial material, JsonNode kidNode) {
        if (kidNode == null || kidNode.isNull()) {
            VerificationKey active = material.verificationKeyring().get(material.activeKeyId());
            if (active == null) {
                throw new InternalAuthTokenException("Active X-Internal-Auth verification key unavailable");
            }
            return active;
        }
        if (!kidNode.isString() || kidNode.stringValue().isBlank()) {
            throw new InternalAuthTokenException("Invalid JWT kid header");
        }
        VerificationKey key = material.verificationKeyring().get(kidNode.stringValue());
        if (key == null) {
            throw new InternalAuthTokenException("Unknown X-Internal-Auth key id");
        }
        return key;
    }

    private static SecretKeySpec validateAndBuildHmacSpec(String secret, String name, boolean isLocalOrTestOnly) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("app.internal-auth." + name + " must not be blank");
        }
        byte[] keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < 32) {
            throw new IllegalStateException("app.internal-auth." + name + " must be at least 32 bytes (256 bits)");
        }
        if (!isLocalOrTestOnly && DEFAULT_DEV_SECRET.equals(secret)) {
            throw new IllegalStateException("CRITICAL: Default dev INTERNAL_AUTH_SECRET is forbidden outside local/test profiles.");
        }
        return new SecretKeySpec(keyBytes, HMAC_ALGORITHM);
    }

    private static PrivateKey parseEd25519PrivateKey(String pem) {
        try {
            byte[] der = decodePem(pem);
            return KeyFactory.getInstance(ED25519_ALGORITHM).generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("Invalid Ed25519 PKCS#8 private key PEM", e);
        }
    }

    private static PublicKey parseEd25519PublicKey(String pem) {
        try {
            byte[] der = decodePem(pem);
            return KeyFactory.getInstance(ED25519_ALGORITHM).generatePublic(new X509EncodedKeySpec(der));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("Invalid Ed25519 X.509 public key PEM", e);
        }
    }

    private static byte[] decodePem(String pem) {
        String body = pem.replaceAll("-----BEGIN [A-Z0-9 ]+-----", "")
                .replaceAll("-----END [A-Z0-9 ]+-----", "")
                .replaceAll("\\s+", "");
        return Base64.getDecoder().decode(body);
    }

    private static Path toOptionalPath(String rawPath) {
        return (rawPath == null || rawPath.isBlank()) ? null : Path.of(rawPath.trim());
    }

    private static String readFileOrInline(Path filePath, String inlineValue, String label) {
        if (filePath != null) {
            try {
                String content = Files.readString(filePath, StandardCharsets.UTF_8).trim();
                if (!content.isBlank()) {
                    return content;
                }
            } catch (IOException e) {
                throw new IllegalStateException("Failed to read " + label + " from file: " + filePath, e);
            }
        }
        if (inlineValue == null || inlineValue.isBlank()) {
            throw new IllegalStateException("Missing required " + label + " configuration");
        }
        return inlineValue.trim();
    }

    private static long readFileMtime(Path filePath) {
        try {
            return Files.getLastModifiedTime(filePath).toMillis();
        } catch (IOException e) {
            return -1L;
        }
    }

    private String nextJti() {
        SecureRandom rng = rngPool.poll();
        if (rng != null) {
            rngPoolSize.decrementAndGet();
        } else {
            rng = new SecureRandom();
        }
        byte[] randomBytes = new byte[16];
        try {
            rng.nextBytes(randomBytes);
        } finally {
            if (rngPoolSize.incrementAndGet() <= maxPoolSize) {
                rngPool.offer(rng);
            } else {
                rngPoolSize.decrementAndGet();
            }
        }
        return BASE64_URL_ENCODER.encodeToString(randomBytes);
    }

    private static String readRequiredString(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || !child.isString() || child.stringValue().isBlank()) {
            throw new InternalAuthTokenException("Missing or invalid claim: " + field);
        }
        return child.stringValue();
    }

    private static String readOptionalString(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull()) {
            return null;
        }
        if (!child.isString()) {
            throw new InternalAuthTokenException("Invalid string claim: " + field);
        }
        return child.stringValue();
    }

    private static long readRequiredLong(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || !child.isIntegralNumber()) {
            throw new InternalAuthTokenException("Missing or invalid numeric claim: " + field);
        }
        return child.asLong();
    }

    private static List<String> readRoles(JsonNode rolesNode) {
        if (rolesNode == null || rolesNode.isNull()) {
            return List.of();
        }
        if (!rolesNode.isArray()) {
            throw new InternalAuthTokenException("Invalid roles claim: expected array");
        }
        List<String> roles = new ArrayList<>();
        for (JsonNode entry : rolesNode) {
            if (!entry.isString()) {
                throw new InternalAuthTokenException("Invalid role entry: expected string");
            }
            roles.add(entry.stringValue());
        }
        return List.copyOf(roles);
    }

    public record InternalClaims(
            String subject,
            List<String> roles,
            String jti,
            String issuer,
            long issuedAt,
            long expiresAt,
            String audience,
            String httpMethod,
            String requestPath
    ) {
        public InternalClaims(
                String subject,
                List<String> roles,
                String jti,
                String issuer,
                long issuedAt,
                long expiresAt) {
            this(subject, roles, jti, issuer, issuedAt, expiresAt, null, null, null);
        }
    }

    public static class InternalAuthTokenException extends RuntimeException {
        public InternalAuthTokenException(String message) {
            super(message);
        }

        public InternalAuthTokenException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}