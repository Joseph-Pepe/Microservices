package com.example.demo.config;

import com.example.demo.resilience.AdaptiveConcurrencyLimiter;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.DispatcherType;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.apache.coyote.http2.Http2Protocol;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private static final int SECURITY_FILTER_ORDER = -100;

    private final Environment environment;
    private final String[] allowedOrigins;
    private final String jwtIssuerUri;
    private final List<String> jwtAudiences;
    private final boolean exposeConcurrencyDebugHeaders;

    public SecurityConfig(
            Environment environment,
            @Value("${app.cors.allowed-origins}") String[] allowedOrigins,
            @Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri:}") String jwtIssuerUri,
            @Value("${spring.security.oauth2.resourceserver.jwt.audiences:}") List<String> jwtAudiences,
            @Value("${app.adaptive-concurrency.expose-debug-headers:false}") boolean exposeConcurrencyDebugHeaders) {
        this.environment = environment;
        this.allowedOrigins = allowedOrigins;
        this.jwtIssuerUri = jwtIssuerUri;
        this.jwtAudiences = jwtAudiences;
        this.exposeConcurrencyDebugHeaders = exposeConcurrencyDebugHeaders;
    }

    @PostConstruct
    void validateProductionSecurityConfig() {
        if (!environment.acceptsProfiles(Profiles.of("prod"))) {
            return;
        }
        if (jwtIssuerUri == null || jwtIssuerUri.isBlank() || jwtIssuerUri.contains("your-tenant")) {
            throw new IllegalStateException("CRITICAL: JWT_ISSUER_URI must be explicitly configured in prod.");
        }
        if (jwtAudiences == null || jwtAudiences.isEmpty()
                || jwtAudiences.stream().anyMatch(aud -> aud == null || aud.isBlank())) {
            throw new IllegalStateException("CRITICAL: JWT_AUDIENCE must be explicitly configured in prod.");
        }
        for (String origin : allowedOrigins) {
            String trimmed = origin.trim().toLowerCase();
            if (trimmed.equals("*") || trimmed.startsWith("http://") || trimmed.contains("localhost") || trimmed.contains("127.0.0.1")) {
                throw new IllegalStateException("CRITICAL: Insecure CORS origin forbidden in prod: " + origin);
            }
        }
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        return http
                // Handles genuine CORS preflight requests in CorsFilter before authorization
                .cors(Customizer.withDefaults())
                .csrf(csrf -> csrf.disable())
                .formLogin(form -> form.disable())
                .httpBasic(basic -> basic.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(headers -> headers
                        .frameOptions(frame -> frame.deny())
                        .contentTypeOptions(Customizer.withDefaults())
                        .referrerPolicy(referrer -> referrer
                                .policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                        .contentSecurityPolicy(csp -> csp
                                .policyDirectives("default-src 'none'; frame-ancestors 'none'"))
                        .httpStrictTransportSecurity(hsts -> hsts
                                .includeSubDomains(true)
                                .maxAgeInSeconds(31536000)
                        )
                )
                .authorizeHttpRequests(auth -> auth
                        // Internal Resilience4j forward:/fallback and error dispatches only
                        .dispatcherTypeMatchers(DispatcherType.FORWARD, DispatcherType.ERROR).permitAll()
                        .requestMatchers("/actuator/health/**").permitAll()
                        .requestMatchers("/api/vectors/ping").permitAll()
                        .requestMatchers("/api/vectors/**", "/api/v1/**").authenticated()
                        .anyRequest().denyAll()
                )
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(Customizer.withDefaults()))
                .build();
    }

    @Bean
    public DistributedRateLimiterFilter distributedRateLimiterFilter(
            StringRedisTemplate redisTemplate,
            @Value("${app.rate-limit.window-ms:30000}") long windowMs,
            @Value("${app.rate-limit.limit:10}") long rateLimit,
            @Value("${app.rate-limit.stream-request-cost:1}") long streamRequestCost) {
        return new DistributedRateLimiterFilter(redisTemplate, windowMs, rateLimit, streamRequestCost);
    }

    @Bean
    public FilterRegistrationBean<DistributedRateLimiterFilter> distributedRateLimiterFilterRegistration(
            DistributedRateLimiterFilter filter) {
        var registration = new FilterRegistrationBean<>(filter);
        registration.setOrder(SECURITY_FILTER_ORDER + 1);
        registration.addUrlPatterns("/*");
        return registration;
    }

    @Bean
    public MaxRequestBodySizeFilter maxRequestBodySizeFilter(
            @Value("${app.security.max-request-body-bytes:1048576}") long maxRequestBodyBytes,
            JsonMapper jsonMapper) {
        return new MaxRequestBodySizeFilter(maxRequestBodyBytes, jsonMapper);
    }

    @Bean
    public FilterRegistrationBean<MaxRequestBodySizeFilter> maxRequestBodySizeFilterRegistration(
            MaxRequestBodySizeFilter filter) {
        var registration = new FilterRegistrationBean<>(filter);
        registration.setOrder(SECURITY_FILTER_ORDER + 2);
        registration.addUrlPatterns("/*");
        return registration;
    }

    @Bean
    public AdaptiveConcurrencyFilter adaptiveConcurrencyFilter(
            @Value("${app.adaptive-concurrency.enabled:true}") boolean enabled,
            @Value("${app.adaptive-concurrency.rest.initial-limit:64}") int restInitialLimit,
            @Value("${app.adaptive-concurrency.rest.min-limit:4}") int restMinLimit,
            @Value("${app.adaptive-concurrency.rest.max-limit:512}") int restMaxLimit,
            @Value("${app.adaptive-concurrency.rest.rtt-tolerance:1.5}") double restTolerance,
            @Value("${app.adaptive-concurrency.rest.window-ms:500}") long restWindowMs,
            @Value("${app.adaptive-concurrency.rest.retry-after-seconds:2}") int restRetryAfter,
            @Value("${app.adaptive-concurrency.rest.p2-shed-threshold:0.70}") double restP2Threshold,
            @Value("${app.adaptive-concurrency.rest.p1-shed-threshold:0.85}") double restP1Threshold,
            @Value("${app.adaptive-concurrency.stream.initial-limit:256}") int streamInitialLimit,
            @Value("${app.adaptive-concurrency.stream.min-limit:8}") int streamMinLimit,
            @Value("${app.adaptive-concurrency.stream.max-limit:2048}") int streamMaxLimit,
            @Value("${app.adaptive-concurrency.stream.rtt-tolerance:2.0}") double streamTolerance,
            @Value("${app.adaptive-concurrency.stream.window-ms:2000}") long streamWindowMs,
            @Value("${app.adaptive-concurrency.stream.retry-after-seconds:5}") int streamRetryAfter,
            @Value("${app.adaptive-concurrency.stream.p2-shed-threshold:0.70}") double streamP2Threshold,
            @Value("${app.adaptive-concurrency.stream.p1-shed-threshold:0.85}") double streamP1Threshold,
            JsonMapper jsonMapper) {

        var restLimiter = new AdaptiveConcurrencyLimiter(
                "rest", restInitialLimit, restMinLimit, restMaxLimit, restTolerance,
                restWindowMs, restRetryAfter, restP2Threshold, restP1Threshold);
        var streamLimiter = new AdaptiveConcurrencyLimiter(
                "stream", streamInitialLimit, streamMinLimit, streamMaxLimit, streamTolerance,
                streamWindowMs, streamRetryAfter, streamP2Threshold, streamP1Threshold);

        return new AdaptiveConcurrencyFilter(enabled, exposeConcurrencyDebugHeaders, restLimiter, streamLimiter, jsonMapper);
    }

    @Bean
    public FilterRegistrationBean<AdaptiveConcurrencyFilter> adaptiveConcurrencyFilterRegistration(
            AdaptiveConcurrencyFilter filter) {
        var registration = new FilterRegistrationBean<>(filter);
        registration.setOrder(SECURITY_FILTER_ORDER + 3);
        registration.addUrlPatterns("/*");
        return registration;
    }

    @Bean
    public WebServerFactoryCustomizer<TomcatServletWebServerFactory> tomcatHttp2HardeningCustomizer() {
        return factory -> factory.addConnectorCustomizers(connector -> {
            if (connector.getProtocolHandler() instanceof AbstractHttp11Protocol<?> http11) {
                http11.setMaxTrailerSize(4096);
            }
            for (var upgradeProtocol : connector.findUpgradeProtocols()) {
                if (upgradeProtocol instanceof Http2Protocol h2) {
                    // maxHeaderSize (8KB) & maxTrailerSize (4KB) are inherited from the HTTP/1.1 Connector in Tomcat 11
                    h2.setMaxConcurrentStreams(100);
                    h2.setMaxHeaderCount(100);
                    h2.setMaxTrailerCount(20);
                    h2.setOverheadCountFactor(10);
                    h2.setOverheadResetFactor(50);
                    h2.setOverheadContinuationThreshold(1024);
                }
            }
        });
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        var configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(List.of(allowedOrigins));
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS", "PATCH"));
        configuration.setAllowedHeaders(List.of("Authorization", "Content-Type", "Accept", "traceparent", "Idempotency-Key"));

        List<String> exposedHeaders = new ArrayList<>(List.of(
                "X-RateLimit-Limit",
                "X-RateLimit-Remaining",
                "Retry-After",
                "traceparent"
        ));
        if (exposeConcurrencyDebugHeaders) {
            exposedHeaders.add("X-Concurrency-Limit");
            exposedHeaders.add("X-Concurrency-InFlight");
        }
        configuration.setExposedHeaders(exposedHeaders);
        configuration.setMaxAge(3600L);

        var source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", configuration);
        return source;
    }
}