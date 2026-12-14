package com.example.demo.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.cors.CorsUtils;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Enforces a hard byte cap (1MB) across both Content-Length and Transfer-Encoding: chunked JSON/binary bodies (including getReader()), returning RFC 9457 413 before the request consumes concurrency slots or downstream bandwidth.
 * Enforces a hard maximum request body size across JSON, binary, and Transfer-Encoding: chunked payloads.
 * Tomcat's max-http-form-post-size only covers application/x-www-form-urlencoded forms.
 */
public class MaxRequestBodySizeFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(MaxRequestBodySizeFilter.class);
    private static final int STATUS_PAYLOAD_TOO_LARGE = 413;

    private final long maxBodyBytes;
    private final JsonMapper jsonMapper;
    private final AtomicLong totalRejected = new AtomicLong(0L);

    public MaxRequestBodySizeFilter(long maxBodyBytes) {
        this(maxBodyBytes, JsonMapper.builder().build());
    }

    public MaxRequestBodySizeFilter(long maxBodyBytes, JsonMapper jsonMapper) {
        if (maxBodyBytes <= 0) {
            throw new IllegalArgumentException("maxBodyBytes must be positive");
        }
        this.maxBodyBytes = maxBodyBytes;
        this.jsonMapper = jsonMapper;
    }

    @Override
    protected boolean shouldNotFilter(@NonNull HttpServletRequest request) {
        return CorsUtils.isPreFlightRequest(request)
                || request.getRequestURI().startsWith("/actuator/");
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain) throws ServletException, IOException {

        long contentLength = request.getContentLengthLong();
        if (contentLength > maxBodyBytes) {
            writePayloadTooLarge(request, response, contentLength);
            return;
        }

        if (contentLength == 0L
                || (contentLength < 0L
                    && request.getHeader("Transfer-Encoding") == null
                    && ("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod())))) {
            filterChain.doFilter(request, response);
            return;
        }

        try {
            filterChain.doFilter(new BoundedBodyRequestWrapper(request, maxBodyBytes), response);
        } catch (Throwable ex) {
            if (isPayloadTooLarge(ex)) {
                if (!response.isCommitted()) {
                    response.resetBuffer();
                    writePayloadTooLarge(request, response, -1L);
                }
                return;
            }
            if (ex instanceof ServletException se) {
                throw se;
            }
            if (ex instanceof IOException ioe) {
                throw ioe;
            }
            if (ex instanceof RuntimeException re) {
                throw re;
            }
            throw new ServletException(ex);
        }
    }

    private void writePayloadTooLarge(
            HttpServletRequest request,
            HttpServletResponse response,
            long contentLength) throws IOException {
        totalRejected.incrementAndGet();
        log.warn("Rejected oversized request body on '{}' (contentLength={}, maxBytes={})",
                request.getRequestURI(), contentLength, maxBodyBytes);

        response.setStatus(STATUS_PAYLOAD_TOO_LARGE);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());

        Map<String, Object> problem = new LinkedHashMap<>();
        problem.put("type", "about:blank");
        problem.put("title", "Payload Too Large");
        problem.put("status", STATUS_PAYLOAD_TOO_LARGE);
        problem.put("detail", "Request body exceeds maximum allowed size of " + maxBodyBytes + " bytes.");
        problem.put("instance", request.getRequestURI());
        problem.put("timestamp", Instant.now().toString());
        response.getWriter().write(jsonMapper.writeValueAsString(problem));
    }

    public long getTotalRejected() {
        return totalRejected.get();
    }

    private static boolean isPayloadTooLarge(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            if (cursor instanceof PayloadTooLargeException) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static final class BoundedBodyRequestWrapper extends HttpServletRequestWrapper {
        private final long maxBytes;
        private ServletInputStream boundedStream;
        private BufferedReader boundedReader;

        BoundedBodyRequestWrapper(HttpServletRequest request, long maxBytes) {
            super(request);
            this.maxBytes = maxBytes;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (boundedStream == null) {
                boundedStream = new CountingServletInputStream(super.getInputStream(), maxBytes);
            }
            return boundedStream;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            if (boundedReader == null) {
                String encoding = getCharacterEncoding();
                Charset charset = (encoding != null && !encoding.isBlank())
                        ? Charset.forName(encoding)
                        : StandardCharsets.UTF_8;
                boundedReader = new BufferedReader(new InputStreamReader(getInputStream(), charset));
            }
            return boundedReader;
        }
    }

    private static final class CountingServletInputStream extends ServletInputStream {
        private final ServletInputStream delegate;
        private final long maxBytes;
        private long bytesRead = 0L;

        CountingServletInputStream(ServletInputStream delegate, long maxBytes) {
            this.delegate = delegate;
            this.maxBytes = maxBytes;
        }

        @Override
        public int read() throws IOException {
            int value = delegate.read();
            if (value != -1) {
                incrementAndCheck(1L);
            }
            return value;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int count = delegate.read(b, off, len);
            if (count > 0) {
                incrementAndCheck(count);
            }
            return count;
        }

        @Override
        public int read(byte[] b) throws IOException {
            return read(b, 0, b.length);
        }

        private void incrementAndCheck(long delta) throws IOException {
            bytesRead += delta;
            if (bytesRead > maxBytes) {
                throw new PayloadTooLargeException("Request body exceeded limit of " + maxBytes + " bytes");
            }
        }

        @Override
        public boolean isFinished() {
            return delegate.isFinished();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            delegate.setReadListener(readListener);
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }

    private static final class PayloadTooLargeException extends IOException {
        PayloadTooLargeException(String message) {
            super(message);
        }
    }
}