package com.example.demo.security;

import com.example.demo.security.InternalAuthTokenVerifier.InternalPrincipal;
import com.example.demo.security.InternalAuthTokenVerifier.InvalidInternalAuthException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * THE ZERO-TRUST PERIMETER FILTER
 * Intercepts HTTP requests before they touch any RestControllers.
 * This runs before any controller is triggered. It guarantees that NO traffic 
 * can access this microservice unless it carries the Gateway's stamp of approval.
 */

@Component
public class GatewaySecurityFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(GatewaySecurityFilter.class);

    private final InternalAuthTokenVerifier tokenVerifier;
    private final JsonMapper jsonMapper;
    private final boolean apiDocsEnabled;
    private final boolean swaggerUiEnabled;

    @Autowired
    public GatewaySecurityFilter(
            InternalAuthTokenVerifier tokenVerifier,
            JsonMapper jsonMapper,
            @Value("${springdoc.api-docs.enabled:false}") boolean apiDocsEnabled,
            @Value("${springdoc.swagger-ui.enabled:false}") boolean swaggerUiEnabled) {
        this.tokenVerifier = tokenVerifier;
        this.jsonMapper = (jsonMapper != null) ? jsonMapper : JsonMapper.builder().build();
        this.apiDocsEnabled = apiDocsEnabled;
        this.swaggerUiEnabled = swaggerUiEnabled;
    }

    @Override
    protected boolean shouldNotFilter(@NonNull HttpServletRequest request) {
        String path = request.getRequestURI();
        return (swaggerUiEnabled && path.startsWith("/swagger-ui"))
                || (apiDocsEnabled && path.startsWith("/v3/api-docs"))
                || "/actuator/health".equals(path)
                || path.startsWith("/actuator/health/");
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain) throws ServletException, IOException {

        String internalAuthToken = request.getHeader(InternalAuthTokenVerifier.HEADER_NAME);
        if (internalAuthToken == null || internalAuthToken.isBlank()) {
            writeProblem(
                    request,
                    response,
                    HttpServletResponse.SC_FORBIDDEN,
                    "Forbidden",
                    "Internal Perimeter Violation: Missing X-Internal-Auth gateway token."
            );
            return;
        }

        try {
            InternalPrincipal principal = tokenVerifier.verify(
                    internalAuthToken,
                    request.getMethod(),
                    request.getRequestURI()
            );

            // Defense-in-depth (VS-H1): anonymous gateway tokens are only permitted on GET /api/vectors/ping
            if ("anonymous".equals(principal.subject()) && !isPublicPing(request)) {
                writeProblem(
                        request,
                        response,
                        HttpServletResponse.SC_FORBIDDEN,
                        "Forbidden",
                        "Authenticated user principal is required for this endpoint."
                );
                return;
            }

            request.setAttribute(InternalAuthTokenVerifier.PRINCIPAL_ATTRIBUTE, principal);
            filterChain.doFilter(request, response);
        } catch (InvalidInternalAuthException e) {
            log.warn("Rejected invalid X-Internal-Auth token on '{}': {}", request.getRequestURI(), e.getMessage());
            writeProblem(
                    request,
                    response,
                    HttpServletResponse.SC_UNAUTHORIZED,
                    "Unauthorized",
                    "Internal Perimeter Violation: " + e.getMessage()
            );
        }
    }

    private static boolean isPublicPing(HttpServletRequest request) {
        return HttpMethod.GET.matches(request.getMethod())
                && "/api/vectors/ping".equals(request.getRequestURI());
    }

    private void writeProblem(
            HttpServletRequest request,
            HttpServletResponse response,
            int status,
            String title,
            String detail) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());

        Map<String, Object> problem = new LinkedHashMap<>();
        problem.put("type", "about:blank");
        problem.put("title", title);
        problem.put("error", title);
        problem.put("status", status);
        problem.put("detail", detail);
        problem.put("instance", request.getRequestURI());
        problem.put("timestamp", Instant.now().toString());
        response.getWriter().write(jsonMapper.writeValueAsString(problem));
    }
}