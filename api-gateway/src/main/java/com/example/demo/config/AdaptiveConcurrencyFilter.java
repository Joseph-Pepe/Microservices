package com.example.demo.config;

import com.example.demo.resilience.AdaptiveConcurrencyLimiter;
import com.example.demo.resilience.AdaptiveConcurrencyLimiter.AdmissionResult;
import com.example.demo.resilience.RequestPriority;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.cors.CorsUtils;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

public class AdaptiveConcurrencyFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AdaptiveConcurrencyFilter.class);

    private final boolean enabled;
    private final boolean exposeDebugHeaders;
    private final AdaptiveConcurrencyLimiter restLimiter;
    private final AdaptiveConcurrencyLimiter streamLimiter;
    private final JsonMapper jsonMapper;
    private final AtomicLong totalClientAborts = new AtomicLong(0L);

    public AdaptiveConcurrencyFilter(
            boolean enabled,
            AdaptiveConcurrencyLimiter restLimiter,
            AdaptiveConcurrencyLimiter streamLimiter) {
        this(enabled, false, restLimiter, streamLimiter, JsonMapper.builder().build());
    }

    public AdaptiveConcurrencyFilter(
            boolean enabled,
            boolean exposeDebugHeaders,
            AdaptiveConcurrencyLimiter restLimiter,
            AdaptiveConcurrencyLimiter streamLimiter) {
        this(enabled, exposeDebugHeaders, restLimiter, streamLimiter, JsonMapper.builder().build());
    }

    public AdaptiveConcurrencyFilter(
            boolean enabled,
            boolean exposeDebugHeaders,
            AdaptiveConcurrencyLimiter restLimiter,
            AdaptiveConcurrencyLimiter streamLimiter,
            JsonMapper jsonMapper) {
        this.enabled = enabled;
        this.exposeDebugHeaders = exposeDebugHeaders;
        this.restLimiter = restLimiter;
        this.streamLimiter = streamLimiter;
        this.jsonMapper = jsonMapper;
    }

    @Override
    protected boolean shouldNotFilter(@NonNull HttpServletRequest request) {
        if (!enabled) {
            return true;
        }
        return CorsUtils.isPreFlightRequest(request)
                || request.getRequestURI().startsWith("/actuator/");
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain) throws ServletException, IOException {

        boolean isStreamRoute = isStreamUri(request.getRequestURI());
        AdaptiveConcurrencyLimiter limiter = isStreamRoute ? streamLimiter : restLimiter;
        RequestPriority priority = resolvePriority(SecurityContextHolder.getContext().getAuthentication());
        AdmissionResult admission = limiter.tryAcquire(priority);

        if (!admission.admitted()) {
            int retryAfter = limiter.getRetryAfterSeconds();
            log.warn("Shedding {} load on partition '{}' for '{}' (inFlight={}, effectiveLimit={}, retryAfter={}s)",
                    priority, limiter.getPartitionName(), request.getRequestURI(),
                    admission.inFlight(), admission.limit(), retryAfter);

            response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setHeader("Retry-After", String.valueOf(retryAfter));
            if (exposeDebugHeaders) {
                response.setHeader("X-Concurrency-Limit", String.valueOf(admission.limit()));
                response.setHeader("X-Concurrency-InFlight", String.valueOf(admission.inFlight()));
            }

            Map<String, Object> problem = new LinkedHashMap<>();
            problem.put("type", "about:blank");
            problem.put("title", "Service Unavailable");
            problem.put("status", HttpStatus.SERVICE_UNAVAILABLE.value());
            problem.put("detail", "Gateway is shedding excess concurrency due to downstream latency inflation. Please retry shortly.");
            problem.put("instance", request.getRequestURI());
            problem.put("timestamp", Instant.now().toString());
            problem.put("retryAfterSeconds", retryAfter);
            if (exposeDebugHeaders) {
                problem.put("concurrencyLimit", admission.limit());
                problem.put("inFlight", admission.inFlight());
                problem.put("priority", priority.metricTag());
            }

            response.getWriter().write(jsonMapper.writeValueAsString(problem));
            return;
        }

        if (exposeDebugHeaders) {
            response.setHeader("X-Concurrency-Limit", String.valueOf(admission.limit()));
            response.setHeader("X-Concurrency-InFlight", String.valueOf(admission.inFlight()));
        }

        FirstByteTimingResponseWrapper streamTimingResponse =
                isStreamRoute ? new FirstByteTimingResponseWrapper(response) : null;
        HttpServletResponse downstreamResponse = (streamTimingResponse != null) ? streamTimingResponse : response;

        long startNanos = System.nanoTime();
        boolean completedNormally = false;
        boolean clientDisconnected = false;
        try {
            filterChain.doFilter(request, downstreamResponse);
            completedNormally = true;
        } catch (Throwable ex) {
            clientDisconnected = isClientDisconnect(ex);
            if (clientDisconnected) {
                totalClientAborts.incrementAndGet();
            }
            throw ex;
        } finally {
            long endNanos = System.nanoTime();
            long measuredRttNanos = (streamTimingResponse != null && streamTimingResponse.hasFirstByte())
                    ? (streamTimingResponse.getFirstByteNanos() - startNanos)
                    : (endNanos - startNanos);

            int status = response.getStatus();
            if (clientDisconnected) {
                // FP-S1: Browser tab close / client abort must release slot cleanly without shrinking Gradient2 limit
                limiter.releaseIgnored();
            } else if (!completedNormally
                    || status == HttpStatus.GATEWAY_TIMEOUT.value()
                    || status == HttpStatus.SERVICE_UNAVAILABLE.value()) {
                limiter.releaseDropped(measuredRttNanos, admission.inFlight());
            } else if (status >= 200 && status < 400) {
                limiter.releaseSuccess(measuredRttNanos, admission.inFlight());
            } else {
                limiter.releaseIgnored();
            }
        }
    }

    /**
     * Strictly server-derived priority from verified edge JWT Authentication (never reads client headers).
     */
    static RequestPriority resolvePriority(Authentication authentication) {
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return RequestPriority.P2_SHEDDABLE;
        }

        Set<String> roles = new LinkedHashSet<>();
        if (authentication instanceof JwtAuthenticationToken jwtAuth) {
            List<String> jwtRoles = jwtAuth.getToken().getClaimAsStringList("roles");
            if (jwtRoles != null) {
                roles.addAll(jwtRoles);
            }
            String plan = jwtAuth.getToken().getClaimAsString("plan");
            if (plan != null && !plan.isBlank()) {
                roles.add("PLAN_" + plan.trim().toUpperCase());
            }
        }
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            if (authority.getAuthority() != null && !authority.getAuthority().isBlank()) {
                roles.add(authority.getAuthority());
            }
        }

        if (roles.contains("ROLE_ADMIN")
                || roles.contains("ROLE_ENTERPRISE")
                || roles.contains("PLAN_ENTERPRISE")) {
            return RequestPriority.P0_CRITICAL;
        }
        if (roles.contains("ROLE_FREE")
                || roles.contains("ROLE_BULK")
                || roles.contains("ROLE_BATCH")
                || roles.contains("PLAN_FREE")) {
            return RequestPriority.P2_SHEDDABLE;
        }
        return RequestPriority.P1_STANDARD;
    }

    private static boolean isClientDisconnect(Throwable ex) {
        for (Throwable cursor = ex; cursor != null; cursor = cursor.getCause()) {
            String className = cursor.getClass().getName();
            if (className.endsWith("ClientAbortException")
                    || className.endsWith("AsyncRequestNotUsableException")) {
                return true;
            }
            if (cursor instanceof IOException && cursor.getMessage() != null) {
                String msg = cursor.getMessage().toLowerCase();
                if (msg.contains("broken pipe")
                        || msg.contains("connection reset")
                        || msg.contains("an established connection was aborted")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isStreamUri(String uri) {
        return "/api/vectors/stream".equals(uri)
                || uri.startsWith("/api/vectors/stream/")
                || "/api/v1/lyria/generate-stream".equals(uri);
    }

    public AdaptiveConcurrencyLimiter getRestLimiter() {
        return restLimiter;
    }

    public AdaptiveConcurrencyLimiter getStreamLimiter() {
        return streamLimiter;
    }

    public long getTotalClientAborts() {
        return totalClientAborts.get();
    }

    public void resetForTesting() {
        restLimiter.reset();
        streamLimiter.reset();
        totalClientAborts.set(0L);
    }

    private static final class FirstByteTimingResponseWrapper extends HttpServletResponseWrapper {
        private volatile long firstByteNanos = 0L;
        private ServletOutputStream wrappedStream;
        private PrintWriter wrappedWriter;

        FirstByteTimingResponseWrapper(HttpServletResponse response) {
            super(response);
        }

        boolean hasFirstByte() {
            return firstByteNanos != 0L;
        }

        long getFirstByteNanos() {
            return firstByteNanos;
        }

        void markFirstByte() {
            if (firstByteNanos == 0L) {
                firstByteNanos = System.nanoTime();
            }
        }

        @Override
        public ServletOutputStream getOutputStream() throws IOException {
            if (wrappedStream == null) {
                wrappedStream = new TimingServletOutputStream(super.getOutputStream(), this);
            }
            return wrappedStream;
        }

        @Override
        public PrintWriter getWriter() throws IOException {
            if (wrappedWriter == null) {
                wrappedWriter = new TimingPrintWriter(super.getWriter(), this);
            }
            return wrappedWriter;
        }

        @Override
        public void flushBuffer() throws IOException {
            markFirstByte();
            super.flushBuffer();
        }

        @Override
        public void sendError(int sc) throws IOException {
            markFirstByte();
            super.sendError(sc);
        }

        @Override
        public void sendError(int sc, String msg) throws IOException {
            markFirstByte();
            super.sendError(sc, msg);
        }
    }

    private static final class TimingServletOutputStream extends ServletOutputStream {
        private final ServletOutputStream delegate;
        private final FirstByteTimingResponseWrapper owner;

        TimingServletOutputStream(ServletOutputStream delegate, FirstByteTimingResponseWrapper owner) {
            this.delegate = delegate;
            this.owner = owner;
        }

        @Override
        public void write(int b) throws IOException {
            owner.markFirstByte();
            delegate.write(b);
        }

        @Override
        public void write(byte[] b) throws IOException {
            owner.markFirstByte();
            delegate.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            owner.markFirstByte();
            delegate.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            owner.markFirstByte();
            delegate.flush();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setWriteListener(WriteListener writeListener) {
            delegate.setWriteListener(writeListener);
        }
    }

    private static final class TimingPrintWriter extends PrintWriter {
        private final FirstByteTimingResponseWrapper owner;

        TimingPrintWriter(PrintWriter delegate, FirstByteTimingResponseWrapper owner) {
            super(delegate);
            this.owner = owner;
        }

        @Override
        public void write(int c) {
            owner.markFirstByte();
            super.write(c);
        }

        @Override
        public void write(char[] buf, int off, int len) {
            owner.markFirstByte();
            super.write(buf, off, len);
        }

        @Override
        public void write(String s, int off, int len) {
            owner.markFirstByte();
            super.write(s, off, len);
        }

        @Override
        public void flush() {
            owner.markFirstByte();
            super.flush();
        }
    }
}