package com.example.demo.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.cors.CorsUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

// ======================================================================================
// ENTERPRISE DISTRIBUTED SYSTEMS GCRA (WITH VIRTUAL THEADS)
// ======================================================================================
/**
 * Tier-1 Enterprise Distributed GCRA Rate Limiter:
 * - Primary: Atomic Valkey/Redis Lua EVALSHA using O(1) per-key GCRA, server TIME, and {identity} cluster hash-tags.
 * - Resilience: 3-state Circuit Breaker (CLOSED -> OPEN -> single-probe HALF_OPEN) prevents thundering herds.
 * - Degraded Mode: Atomic per-key ConcurrentHashMap.compute(...) GCRA fallback with TTL & bounded eviction.
 */
public class DistributedRateLimiterFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(DistributedRateLimiterFilter.class);

    static final int MAX_LOCAL_TRACKED_KEYS = 10_000;
    private static final int MAX_RAW_IDENTITY_LENGTH = 128;
    private static final Pattern SAFE_IDENTITY_PATTERN = Pattern.compile("^[A-Za-z0-9._:@\\-]+$");
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final long CIRCUIT_OPEN_COOLDOWN_MS = 15_000L;
    private static final long EXPIRED_SWEEP_INTERVAL_MS = 1_000L;

    public enum CircuitState {
        CLOSED, OPEN, HALF_OPEN
    }

    private static final class LocalGcraBucket {
        double tatMillis;
        long expiresAtMillis;
    }

    /**
     * FP-S5: Weighted microsecond-precision GCRA in Valkey/Redis Lua (O(1) RAM).
     * - ARGV[3] (cost) defaults to 1 for standard REST requests or >1 for weighted AI/LLM token/compute units.
     * - Stores integer microseconds via string.format('%.0f', newTat) to prevent Lua 5.1 %.14g truncation.
     * - Returns >= 0 (remaining burst units) if allowed, or < 0 (-retryAfterMs) if denied.
     */
    private static final String GCRA_RATE_LIMIT_LUA = """
            local key = KEYS[1]
            local windowUs = tonumber(ARGV[1]) * 1000
            local limit = tonumber(ARGV[2])
            local cost = tonumber(ARGV[3]) or 1

            if cost <= 0 then
                cost = 1
            end
            if cost > limit then
                return -math.max(1, math.ceil(windowUs / 1000))
            end

            local t = redis.call('TIME')
            local now = (tonumber(t[1]) * 1000000) + tonumber(t[2])

            local emission = windowUs / limit
            local increment = cost * emission
            local burstOffset = (limit - cost) * emission

            local stored = redis.call('GET', key)
            local tat = stored and tonumber(stored) or now

            local allowAt = tat - burstOffset
            if now < allowAt then
                local retryAfterMs = math.ceil((allowAt - now) / 1000)
                if retryAfterMs < 1 then
                    retryAfterMs = 1
                end
                return -retryAfterMs
            end

            local base = math.max(tat, now)
            local newTat = math.floor(base + increment + 0.5)
            local ttlMs = math.ceil((newTat - now) / 1000)
            if ttlMs < 1 then
                ttlMs = 1
            end

            redis.call('SET', key, string.format('%.0f', newTat), 'PX', ttlMs)

            local remaining = math.floor(((now + windowUs - newTat) / emission) + 1e-6)
            if remaining < 0 then
                remaining = 0
            elseif remaining > (limit - cost) then
                remaining = limit - cost
            end
            return remaining
            """;

    private final StringRedisTemplate redisTemplate;
    private final RedisScript<Long> rateLimitScript;

    private final long windowMs;
    private final long rateLimit;
    private final long streamRequestCost;
    private final double emissionIntervalMs;
    private final String rateLimitStr;
    private final long windowSeconds;
    private final String windowMsStr;

    private final AtomicReference<CircuitState> circuitState = new AtomicReference<>(CircuitState.CLOSED);
    private final AtomicInteger consecutiveRedisFailures = new AtomicInteger(0);
    private final AtomicLong circuitOpenUntilMillis = new AtomicLong(0L);
    private final AtomicBoolean halfOpenProbeInFlight = new AtomicBoolean(false);
    private final AtomicLong lastExpiredSweepMillis = new AtomicLong(0L);

    private final AtomicLong totalAllowed = new AtomicLong(0L);
    private final AtomicLong totalBlocked = new AtomicLong(0L);
    private final AtomicLong totalFallbackEvaluations = new AtomicLong(0L);

    private final Cache<String, LocalGcraBucket> localFallbackBuckets;

    public DistributedRateLimiterFilter(
            StringRedisTemplate redisTemplate,
            long windowMs,
            long rateLimit) {
        this(redisTemplate, windowMs, rateLimit, 1L);
    }

    public DistributedRateLimiterFilter(
            StringRedisTemplate redisTemplate,
            long windowMs,
            long rateLimit,
            long streamRequestCost) {
        if (windowMs <= 0 || rateLimit <= 0) {
            throw new IllegalArgumentException("windowMs and rateLimit must both be positive");
        }
        if (streamRequestCost <= 0 || streamRequestCost > rateLimit) {
            throw new IllegalArgumentException("streamRequestCost must be between 1 and rateLimit");
        }
        this.redisTemplate = redisTemplate;
        this.windowMs = windowMs;
        this.rateLimit = rateLimit;
        this.streamRequestCost = streamRequestCost;
        this.emissionIntervalMs = (double) windowMs / (double) rateLimit;
        this.rateLimitStr = String.valueOf(rateLimit);
        this.windowSeconds = Math.max(1L, (long) Math.ceil(windowMs / 1000.0));
        this.windowMsStr = String.valueOf(windowMs);

        var script = new DefaultRedisScript<Long>();
        script.setScriptText(GCRA_RATE_LIMIT_LUA);
        script.setResultType(Long.class);
        this.rateLimitScript = script;

        this.localFallbackBuckets = Caffeine.newBuilder()
                .maximumSize(MAX_LOCAL_TRACKED_KEYS)
                .expireAfterAccess(Duration.ofMillis(Math.max(1_000L, windowMs * 2L)))
                .build();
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

        String bucketIdentity = resolveBucketIdentity(request);
        long cost = resolveRequestCost(request);
        long nowMillis = System.currentTimeMillis();
        long gcraResult = evaluateRateLimit(bucketIdentity, nowMillis, cost);

        response.setHeader("X-RateLimit-Limit", rateLimitStr);

        if (gcraResult < 0) {
            totalBlocked.incrementAndGet();
            long retryAfterMs = -gcraResult;
            long retryAfterSeconds = Math.max(1L, (long) Math.ceil(retryAfterMs / 1000.0));

            log.warn("Rate limit exceeded for '{}' (cost={}, limit={} per {}ms, retryAfter={}s)",
                    bucketIdentity, cost, rateLimitStr, windowMsStr, retryAfterSeconds);

            response.setHeader("X-RateLimit-Remaining", "0");
            response.setHeader("Retry-After", String.valueOf(retryAfterSeconds));
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setContentType(MediaType.TEXT_PLAIN_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write(
                    "Rate limit exceeded! Quota of %d requests per %d seconds exhausted. Retry after %d seconds."
                            .formatted(rateLimit, windowSeconds, retryAfterSeconds)
            );
            return;
        }

        totalAllowed.incrementAndGet();
        response.setHeader("X-RateLimit-Remaining", String.valueOf(gcraResult));
        filterChain.doFilter(request, response);
    }

    /**
     * FP-S5: Post-stream token/cost reconciliation hook for AI endpoints reporting actual token usage.
     */
    public long reconcileCost(String bucketIdentity, long additionalCost) {
        if (bucketIdentity == null || bucketIdentity.isBlank() || additionalCost <= 0L) {
            return 0L;
        }
        return evaluateRateLimit(bucketIdentity, System.currentTimeMillis(), Math.min(additionalCost, rateLimit));
    }

    private long resolveRequestCost(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if ("/api/vectors/stream".equals(uri)
                || uri.startsWith("/api/vectors/stream/")
                || "/api/v1/lyria/generate-stream".equals(uri)) {
            return streamRequestCost;
        }
        return 1L;
    }

    private String resolveBucketIdentity(HttpServletRequest request) {
        var principal = request.getUserPrincipal();
        if (principal != null && principal.getName() != null && !principal.getName().isBlank()) {
            return "user:" + normalizeIdentityToken(principal.getName());
        }
        String remoteAddr = request.getRemoteAddr();
        String rawIp = (remoteAddr == null || remoteAddr.isBlank()) ? "unknown" : remoteAddr.trim();
        return "ip:" + normalizeIdentityToken(rawIp);
    }

    private static String normalizeIdentityToken(String raw) {
        String cleaned = raw.trim();
        if (cleaned.length() <= MAX_RAW_IDENTITY_LENGTH && SAFE_IDENTITY_PATTERN.matcher(cleaned).matches()) {
            return cleaned;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(cleaned.getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private long evaluateRateLimit(String bucketIdentity, long nowMillis, long cost) {
        CircuitState state = circuitState.get();

        if (state == CircuitState.OPEN) {
            if (nowMillis < circuitOpenUntilMillis.get()) {
                return evaluateLocalFallback(bucketIdentity, nowMillis, cost);
            }
            if (circuitState.compareAndSet(CircuitState.OPEN, CircuitState.HALF_OPEN)
                    && halfOpenProbeInFlight.compareAndSet(false, true)) {
                return probeValkeyFromHalfOpen(bucketIdentity, nowMillis, cost);
            }
            return evaluateLocalFallback(bucketIdentity, nowMillis, cost);
        }

        if (state == CircuitState.HALF_OPEN) {
            return evaluateLocalFallback(bucketIdentity, nowMillis, cost);
        }

        return evaluateValkeyClosed(bucketIdentity, nowMillis, cost);
    }

    private long evaluateValkeyClosed(String bucketIdentity, long nowMillis, long cost) {
        try {
            Long scriptResult = executeValkeyGcra(bucketIdentity, cost);
            if (scriptResult == null) {
                return evaluateLocalFallback(bucketIdentity, nowMillis, cost);
            }
            if (consecutiveRedisFailures.get() > 0) {
                consecutiveRedisFailures.set(0);
            }
            return scriptResult;
        } catch (Exception e) {
            int failures = consecutiveRedisFailures.incrementAndGet();
            if (failures >= CIRCUIT_FAILURE_THRESHOLD
                    && circuitState.compareAndSet(CircuitState.CLOSED, CircuitState.OPEN)) {
                circuitOpenUntilMillis.set(nowMillis + CIRCUIT_OPEN_COOLDOWN_MS);
                log.error("CRITICAL: Valkey/Redis failed {} consecutive times. Circuit OPEN for {}ms; serving local GCRA fallback.",
                        failures, CIRCUIT_OPEN_COOLDOWN_MS, e);
            } else {
                log.warn("Valkey/Redis call failed (attempt {}/{}). Routing '{}' to local GCRA fallback.",
                        failures, CIRCUIT_FAILURE_THRESHOLD, bucketIdentity);
            }
            return evaluateLocalFallback(bucketIdentity, nowMillis, cost);
        }
    }

    private long probeValkeyFromHalfOpen(String bucketIdentity, long nowMillis, long cost) {
        try {
            Long scriptResult = executeValkeyGcra(bucketIdentity, cost);
            if (scriptResult == null) {
                reopenCircuit(System.currentTimeMillis());
                return evaluateLocalFallback(bucketIdentity, nowMillis, cost);
            }
            consecutiveRedisFailures.set(0);
            circuitState.set(CircuitState.CLOSED);
            log.info("Valkey/Redis HALF_OPEN probe succeeded. Rate-limiter circuit restored to CLOSED.");
            return scriptResult;
        } catch (Exception e) {
            reopenCircuit(System.currentTimeMillis());
            log.warn("Valkey/Redis HALF_OPEN probe failed. Re-opening circuit for {}ms.", CIRCUIT_OPEN_COOLDOWN_MS, e);
            return evaluateLocalFallback(bucketIdentity, nowMillis, cost);
        } finally {
            halfOpenProbeInFlight.set(false);
        }
    }

    private void reopenCircuit(long nowMillis) {
        circuitOpenUntilMillis.set(nowMillis + CIRCUIT_OPEN_COOLDOWN_MS);
        circuitState.set(CircuitState.OPEN);
    }

    private Long executeValkeyGcra(String bucketIdentity, long cost) {
        String redisKey = "rate_limit:{" + bucketIdentity + "}";
        if (cost <= 1L) {
            // Preserve 2-arg invocation on standard cost=1 requests (Lua defaults ARGV[3] to 1)
            return redisTemplate.execute(
                    Objects.requireNonNull(rateLimitScript),
                    Collections.singletonList(redisKey),
                    windowMsStr,
                    rateLimitStr
            );
        }
        return redisTemplate.execute(
                Objects.requireNonNull(rateLimitScript),
                Collections.singletonList(redisKey),
                windowMsStr,
                rateLimitStr,
                String.valueOf(cost)
        );
    }

    private long evaluateLocalFallback(String bucketIdentity, long nowMillis, long cost) {
        totalFallbackEvaluations.incrementAndGet();
        long effectiveCost = Math.max(1L, cost);
        if (effectiveCost > rateLimit) {
            return -Math.max(1L, windowMs);
        }

        var backingMap = localFallbackBuckets.asMap();
        if (backingMap.size() >= MAX_LOCAL_TRACKED_KEYS && !backingMap.containsKey(bucketIdentity)) {
            long prevSweep = lastExpiredSweepMillis.get();
            if ((nowMillis - prevSweep) >= EXPIRED_SWEEP_INTERVAL_MS
                    && lastExpiredSweepMillis.compareAndSet(prevSweep, nowMillis)) {
                backingMap.entrySet().removeIf(entry -> nowMillis >= entry.getValue().expiresAtMillis);
                localFallbackBuckets.cleanUp();
            }
            if (backingMap.size() >= MAX_LOCAL_TRACKED_KEYS) {
                return -Math.max(1_000L, (long) Math.ceil(emissionIntervalMs));
            }
        }

        double incrementMs = effectiveCost * emissionIntervalMs;
        double burstOffsetMs = (rateLimit - effectiveCost) * emissionIntervalMs;
        final long[] resultHolder = new long[1];

        backingMap.compute(bucketIdentity, (key, existing) -> {
            LocalGcraBucket bucket = existing;
            double tat;

            if (bucket == null) {
                bucket = new LocalGcraBucket();
                tat = nowMillis;
            } else if (nowMillis >= bucket.expiresAtMillis) {
                tat = nowMillis;
            } else {
                tat = bucket.tatMillis;
            }

            double allowAt = tat - burstOffsetMs;
            if (nowMillis < allowAt) {
                long retryAfterMs = Math.max(1L, (long) Math.ceil(allowAt - nowMillis));
                resultHolder[0] = -retryAfterMs;
                return bucket;
            }

            double base = Math.max(tat, (double) nowMillis);
            double newTat = base + incrementMs;
            bucket.tatMillis = newTat;
            bucket.expiresAtMillis = (long) Math.ceil(newTat);

            long remaining = (long) Math.floor(((nowMillis + windowMs - newTat) / emissionIntervalMs) + 1e-6);
            if (remaining < 0L) {
                remaining = 0L;
            } else if (remaining > rateLimit - effectiveCost) {
                remaining = rateLimit - effectiveCost;
            }

            resultHolder[0] = remaining;
            return bucket;
        });

        return resultHolder[0];
    }

    public CircuitState getCircuitState() {
        return circuitState.get();
    }

    public long getTotalAllowed() {
        return totalAllowed.get();
    }

    public long getTotalBlocked() {
        return totalBlocked.get();
    }

    public long getTotalFallbackEvaluations() {
        return totalFallbackEvaluations.get();
    }

    public long getEstimatedLocalFallbackKeys() {
        return localFallbackBuckets.estimatedSize();
    }

    public void resetForTesting() {
        circuitState.set(CircuitState.CLOSED);
        consecutiveRedisFailures.set(0);
        circuitOpenUntilMillis.set(0L);
        halfOpenProbeInFlight.set(false);
        lastExpiredSweepMillis.set(0L);
        totalAllowed.set(0L);
        totalBlocked.set(0L);
        totalFallbackEvaluations.set(0L);
        localFallbackBuckets.invalidateAll();
        localFallbackBuckets.cleanUp();
    }
}