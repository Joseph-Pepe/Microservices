package com.example.demo.security;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

@Configuration
public class OutboundServiceAuthConfig {

    @Bean
    @ConditionalOnProperty(name = "app.outbound-auth.provider", havingValue = "none", matchIfMissing = true)
    public OutboundServiceAuthProvider noOpOutboundServiceAuthProvider() {
        return OutboundServiceAuthProvider.NO_OP;
    }

    @Bean
    @ConditionalOnProperty(name = "app.outbound-auth.provider", havingValue = "gcp-oidc")
    public CloudRunOidcAuthProvider cloudRunOidcAuthProvider(
            @Value("${app.outbound-auth.gcp-audience:}") String configuredAudience,
            @Value("${app.outbound-auth.gcp-header:X-Serverless-Authorization}") String headerName) {
        return new CloudRunOidcAuthProvider(configuredAudience, headerName);
    }

    /**
     * Fetches & caches 1-hour GCP metadata-server OIDC identity tokens (45-minute cache TTL)
     * and attaches them to X-Serverless-Authorization for Cloud Run --no-allow-unauthenticated upstreams.
     */
    public static final class CloudRunOidcAuthProvider implements OutboundServiceAuthProvider {

        private static final Logger log = LoggerFactory.getLogger(CloudRunOidcAuthProvider.class);
        private static final String GCP_METADATA_IDENTITY_URL =
                "http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/identity?audience=";

        private final String configuredAudience;
        private final String headerName;
        private final HttpClient metadataHttpClient;
        private final Cache<String, String> tokenCache;

        public CloudRunOidcAuthProvider(String configuredAudience, String headerName) {
            this.configuredAudience = (configuredAudience == null) ? "" : configuredAudience.trim();
            this.headerName = (headerName == null || headerName.isBlank())
                    ? "X-Serverless-Authorization"
                    : headerName.trim();
            this.metadataHttpClient = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(1))
                    .build();
            this.tokenCache = Caffeine.newBuilder()
                    .maximumSize(64)
                    .expireAfterWrite(Duration.ofMinutes(45))
                    .build();
        }

        @Override
        public void apply(HttpHeaders headers, URI targetUri) {
            String audience = resolveAudience(targetUri);
            if (audience == null || audience.isBlank()) {
                return;
            }
            String idToken = tokenCache.get(audience, this::fetchMetadataIdentityToken);
            if (idToken != null && !idToken.isBlank()) {
                headers.set(headerName, "Bearer " + idToken);
            }
        }

        private String resolveAudience(URI targetUri) {
            if (!configuredAudience.isEmpty()) {
                return configuredAudience;
            }
            if (targetUri == null || targetUri.getHost() == null || !"https".equalsIgnoreCase(targetUri.getScheme())) {
                return null;
            }
            int port = targetUri.getPort();
            return (port > 0 && port != 443)
                    ? "https://" + targetUri.getHost() + ":" + port
                    : "https://" + targetUri.getHost();
        }

        private String fetchMetadataIdentityToken(String audience) {
            try {
                String encodedAud = URLEncoder.encode(audience, StandardCharsets.UTF_8);
                HttpRequest request = HttpRequest.newBuilder(URI.create(GCP_METADATA_IDENTITY_URL + encodedAud))
                        .timeout(Duration.ofSeconds(2))
                        .header("Metadata-Flavor", "Google")
                        .GET()
                        .build();
                HttpResponse<String> response =
                        metadataHttpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (response.statusCode() != 200 || response.body() == null || response.body().isBlank()) {
                    throw new IllegalStateException(
                            "GCP metadata identity token fetch failed with HTTP " + response.statusCode());
                }
                return response.body().trim();
            } catch (Exception e) {
                log.error("Failed to fetch GCP Cloud Run OIDC identity token for audience '{}'", audience, e);
                throw new IllegalStateException("Failed to fetch GCP OIDC identity token", e);
            }
        }

        @PreDestroy
        void close() {
            metadataHttpClient.close();
        }
    }
}