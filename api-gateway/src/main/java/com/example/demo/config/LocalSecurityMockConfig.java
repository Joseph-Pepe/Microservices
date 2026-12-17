package com.example.demo.config;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Configuration
@Profile("(local | test) & !prod")
public class LocalSecurityMockConfig {

    private static final Logger log = LoggerFactory.getLogger(LocalSecurityMockConfig.class);
    private static final String DEFAULT_TEST_SUBJECT = "local-admin-tester";
    private static final int MAX_MOCK_SUBJECT_LENGTH = 128;

    private final Environment environment;

    public LocalSecurityMockConfig(Environment environment) {
        this.environment = environment;
    }

    @PostConstruct
    void guardAgainstProdActivation() {
        if (environment.acceptsProfiles(Profiles.of("prod"))) {
            throw new IllegalStateException("CRITICAL: LocalSecurityMockConfig cannot run with the prod profile active.");
        }
        String liveIssuer = environment.getProperty("JWT_ISSUER_URI");
        if (liveIssuer != null && !liveIssuer.isBlank()
                && !liveIssuer.contains("your-tenant")
                && !environment.acceptsProfiles(Profiles.of("test"))) {
            throw new IllegalStateException(
                    "CRITICAL: LocalSecurityMockConfig refused to boot because a live JWT_ISSUER_URI is configured.");
        }
        log.warn("[LOCAL SECURITY MOCK ACTIVE] Cryptographic JWT signature verification is bypassed. DO NOT use in production.");
    }

    /**
     * This intercepts the JWT validation process. 
     * Instead of checking cryptographic signatures against Auth0, it blindly accepts 
     * whatever token you send and fabricates a logged-in user.
     */
    
    // Step #1: mvn spring-boot:run -Dspring-boot.run.profiles=local
    // Step #2: curl -X GET http://localhost:8080/api/vectors/math -H "Authorization: Bearer literally-anything-i-want"
    @Bean
    public JwtDecoder localJwtDecoder() {
        return token -> {
            var now = Instant.now();
            String subject = DEFAULT_TEST_SUBJECT;
            List<String> roles = List.of("ROLE_ADMIN", "ROLE_USER");

            if (token != null) {
                if (token.startsWith("user.") || token.startsWith("user:")) {
                    subject = clampSubject(token.substring(5), DEFAULT_TEST_SUBJECT);
                } else if (token.startsWith("std.") || token.startsWith("std:")) {
                    subject = clampSubject(token.substring(4), "local-standard-user");
                    roles = List.of("ROLE_USER");
                } else if (token.startsWith("free.") || token.startsWith("free:")) {
                    subject = clampSubject(token.substring(5), "local-free-user");
                    roles = List.of("ROLE_FREE");
                }
            }

            return new Jwt(
                    token,
                    now,
                    now.plusSeconds(3600),
                    Map.of("alg", "none", "typ", "JWT"),
                    Map.of(
                            "sub", subject,
                            "scope", "read write",
                            "roles", roles,
                            "iss", "https://local.lyriastudio.ai/",
                            "aud", List.of("https://api.lyriastudio.ai"),
                            "jti", UUID.randomUUID().toString()
                    )
            );
        };
    }

    private static String clampSubject(String raw, String fallback) {
        String candidate = raw.trim();
        if (candidate.isEmpty()) return fallback;
        return candidate.length() > MAX_MOCK_SUBJECT_LENGTH
                ? candidate.substring(0, MAX_MOCK_SUBJECT_LENGTH)
                : candidate;
    }
}