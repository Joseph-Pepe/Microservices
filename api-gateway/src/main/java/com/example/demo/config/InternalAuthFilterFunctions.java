package com.example.demo.config;

import com.example.demo.security.InternalAuthTokenService;
import com.example.demo.security.OutboundServiceAuthProvider;
import jakarta.servlet.ServletContext;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.context.support.WebApplicationContextUtils;
import org.springframework.web.servlet.function.HandlerFilterFunction;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public abstract class InternalAuthFilterFunctions {

    private static final String GATEWAY_REQUEST_URL_ATTR =
            "org.springframework.cloud.gateway.server.mvc.common.MvcUtils.gatewayRequestUrl";

    private record CachedBeans(
            ServletContext servletContext,
            InternalAuthTokenService tokenService,
            OutboundServiceAuthProvider outboundAuthProvider
    ) {
    }

    private static volatile CachedBeans cachedBeans;

    private InternalAuthFilterFunctions() {
    }

    public static HandlerFilterFunction<ServerResponse, ServerResponse> signInternalAuth() {
        return HandlerFilterFunction.ofRequestProcessor(request -> {
            CachedBeans beans = resolveBeans(request);

            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            String subject = resolveSubject(authentication);
            List<String> roles = resolveRoles(authentication);
            String httpMethod = request.method().name();
            String requestPath = request.uri().getPath();
            String targetAudience = requestPath.startsWith("/api/v1/") ? "lyria-studio" : "vector-service";
            String signedToken = beans.tokenService().mintToken(subject, roles, targetAudience, httpMethod, requestPath);
            URI targetUri = resolveTargetUri(request);

            return ServerRequest.from(request)
                    .headers(headers -> {
                        headers.remove(HttpHeaders.AUTHORIZATION);
                        headers.remove(HttpHeaders.COOKIE);
                        headers.remove(InternalAuthTokenService.LEGACY_HEADER_NAME);
                        headers.remove(InternalAuthTokenService.HEADER_NAME);
                        headers.set(InternalAuthTokenService.HEADER_NAME, signedToken);
                        // FP-S4: Attach cloud platform outbound identity (e.g., Cloud Run X-Serverless-Authorization)
                        beans.outboundAuthProvider().apply(headers, targetUri);
                    })
                    .build();
        });
    }

    private static URI resolveTargetUri(ServerRequest request) {
        return request.attribute(GATEWAY_REQUEST_URL_ATTR)
                .filter(URI.class::isInstance)
                .map(URI.class::cast)
                .orElseGet(request::uri);
    }

    private static CachedBeans resolveBeans(ServerRequest request) {
        ServletContext servletContext = request.servletRequest().getServletContext();
        CachedBeans current = cachedBeans;
        if (current != null && current.servletContext() == servletContext) {
            return current;
        }
        var appContext = WebApplicationContextUtils.getRequiredWebApplicationContext(servletContext);
        var tokenService = appContext.getBean(InternalAuthTokenService.class);
        var outboundAuth = appContext.getBeanProvider(OutboundServiceAuthProvider.class)
                .getIfAvailable(() -> OutboundServiceAuthProvider.NO_OP);
        CachedBeans resolved = new CachedBeans(servletContext, tokenService, outboundAuth);
        cachedBeans = resolved;
        return resolved;
    }

    private static String resolveSubject(Authentication authentication) {
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return "anonymous";
        }
        if (authentication instanceof JwtAuthenticationToken jwtAuth) {
            String sub = jwtAuth.getToken().getSubject();
            if (sub != null && !sub.isBlank()) {
                return sub;
            }
        }
        String name = authentication.getName();
        return (name == null || name.isBlank()) ? "anonymous" : name;
    }

    private static List<String> resolveRoles(Authentication authentication) {
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return List.of();
        }
        Set<String> roles = new LinkedHashSet<>();
        if (authentication instanceof JwtAuthenticationToken jwtAuth) {
            List<String> jwtRoles = jwtAuth.getToken().getClaimAsStringList("roles");
            if (jwtRoles != null) {
                roles.addAll(jwtRoles);
            }
        }
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            if (authority.getAuthority() != null && !authority.getAuthority().isBlank()) {
                roles.add(authority.getAuthority());
            }
        }
        return new ArrayList<>(roles);
    }
}