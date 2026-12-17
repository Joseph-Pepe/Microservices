package com.example.demo.resilience;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Lock-free Gradient2 Adaptive Concurrency Limiter (Little's Law).
 * - Lock-free CAS admission guarantees inFlight never overshoots currentLimit under Virtual Thread bursts.
 * - Lock-free LongAdder sample accumulation + single-winner CAS window roll eliminates global monitor contention.
 * - Asymmetric EWMA longRtt + cold-start overload guard prevents baseline poisoning during outages.
 */
public class AdaptiveConcurrencyLimiter {

    // Adds lock-free priority-threshold CAS admission (P2 sheds at 70%, P1 sheds at 85%, P0 protected up to 100% with at least 1 guaranteed slot) and lock-free per-priority shed counters, while preserving LongAdder window rolling, cold-start overload guard, and full constructor compatibility.
    public static final double DEFAULT_P2_SHED_THRESHOLD = 0.70;
    public static final double DEFAULT_P1_SHED_THRESHOLD = 0.85;

    private final String partitionName;
    private final int initialLimit;
    private final int minLimit;
    private final int maxLimit;
    private final double rttTolerance;
    private final long windowDurationNanos;
    private final int retryAfterSeconds;
    private final double p2ShedThreshold;
    private final double p1ShedThreshold;

    private final AtomicInteger currentLimit;
    private final AtomicInteger inFlight = new AtomicInteger(0);

    private final LongAdder windowRttSumNanos = new LongAdder();
    private final LongAdder windowSampleCount = new LongAdder();
    private final AtomicInteger windowMaxInFlight = new AtomicInteger(0);
    private final AtomicLong windowStartNanos;
    private final AtomicBoolean windowRolling = new AtomicBoolean(false);
    private volatile double longRttNanos = 0.0;

    private final AtomicLong totalAdmitted = new AtomicLong(0L);
    private final AtomicLong totalShed = new AtomicLong(0L);
    private final Map<RequestPriority, AtomicLong> shedByPriority;

    public AdaptiveConcurrencyLimiter(
            String partitionName,
            int initialLimit,
            int minLimit,
            int maxLimit,
            double rttTolerance,
            long windowMs,
            int retryAfterSeconds) {
        this(partitionName, initialLimit, minLimit, maxLimit, rttTolerance, windowMs,
                retryAfterSeconds, DEFAULT_P2_SHED_THRESHOLD, DEFAULT_P1_SHED_THRESHOLD);
    }

    public AdaptiveConcurrencyLimiter(
            String partitionName,
            int initialLimit,
            int minLimit,
            int maxLimit,
            double rttTolerance,
            long windowMs,
            int retryAfterSeconds,
            double p2ShedThreshold,
            double p1ShedThreshold) {
        if (minLimit < 1 || initialLimit < minLimit || maxLimit < initialLimit) {
            throw new IllegalArgumentException("Invalid concurrency limits: require 1 <= min <= initial <= max");
        }
        if (rttTolerance < 1.0) {
            throw new IllegalArgumentException("rttTolerance must be >= 1.0");
        }
        if (p2ShedThreshold <= 0.0 || p2ShedThreshold > p1ShedThreshold || p1ShedThreshold > 1.0) {
            throw new IllegalArgumentException("Priority thresholds must satisfy 0 < p2 <= p1 <= 1.0");
        }
        this.partitionName = partitionName;
        this.initialLimit = initialLimit;
        this.minLimit = minLimit;
        this.maxLimit = maxLimit;
        this.rttTolerance = rttTolerance;
        this.windowDurationNanos = Math.max(0L, windowMs) * 1_000_000L;
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
        this.p2ShedThreshold = p2ShedThreshold;
        this.p1ShedThreshold = p1ShedThreshold;
        this.currentLimit = new AtomicInteger(initialLimit);
        this.windowStartNanos = new AtomicLong(System.nanoTime());

        var priorityMap = new EnumMap<RequestPriority, AtomicLong>(RequestPriority.class);
        for (RequestPriority priority : RequestPriority.values()) {
            priorityMap.put(priority, new AtomicLong(0L));
        }
        this.shedByPriority = priorityMap;
    }

    public AdmissionResult tryAcquire() {
        return tryAcquire(RequestPriority.P0_CRITICAL);
    }

    public AdmissionResult tryAcquire(RequestPriority priority) {
        RequestPriority resolved = (priority == null) ? RequestPriority.P2_SHEDDABLE : priority;
        while (true) {
            int active = inFlight.get();
            int limit = currentLimit.get();
            int effectiveLimit = effectiveLimitFor(limit, resolved);
            if (active >= effectiveLimit) {
                totalShed.incrementAndGet();
                shedByPriority.get(resolved).incrementAndGet();
                return new AdmissionResult(false, effectiveLimit, active, resolved);
            }
            if (inFlight.compareAndSet(active, active + 1)) {
                totalAdmitted.incrementAndGet();
                return new AdmissionResult(true, effectiveLimit, active + 1, resolved);
            }
        }
    }

    public int effectiveLimitFor(int limit, RequestPriority priority) {
        return switch (priority) {
            case P0_CRITICAL -> Math.max(1, limit);
            case P1_STANDARD -> (int) Math.floor(limit * p1ShedThreshold);
            case P2_SHEDDABLE -> (int) Math.floor(limit * p2ShedThreshold);
        };
    }

    public void releaseSuccess(long rttNanos, int observedInFlight) {
        try {
            recordSample(Math.max(1L, rttNanos), observedInFlight, false);
        } finally {
            inFlight.decrementAndGet();
        }
    }

    public void releaseDropped(long rttNanos, int observedInFlight) {
        try {
            recordSample(Math.max(1L, rttNanos), observedInFlight, true);
        } finally {
            inFlight.decrementAndGet();
        }
    }

    public void releaseIgnored() {
        inFlight.decrementAndGet();
    }

    private void recordSample(long rttNanos, int observedInFlight, boolean overloaded) {
        double baseline = this.longRttNanos;
        if (overloaded && baseline <= 0.0) {
            currentLimit.updateAndGet(old -> Math.max(minLimit, (int) Math.floor(old * 0.75)));
            return;
        }

        long sample = (overloaded && baseline > 0.0)
                ? (long) Math.max(rttNanos, baseline * rttTolerance * 1.5)
                : rttNanos;

        windowRttSumNanos.add(sample);
        windowSampleCount.increment();
        windowMaxInFlight.accumulateAndGet(observedInFlight, Math::max);

        long nowNanos = System.nanoTime();
        long start = windowStartNanos.get();
        if ((windowDurationNanos > 0L && (nowNanos - start) < windowDurationNanos)
                || windowSampleCount.sum() < 4L) {
            return;
        }

        if (!windowRolling.compareAndSet(false, true)) {
            return;
        }

        try {
            long samples = windowSampleCount.sumThenReset();
            long sum = windowRttSumNanos.sumThenReset();
            int maxInFlight = windowMaxInFlight.getAndSet(0);
            windowStartNanos.set(nowNanos);

            if (samples < 4L) {
                return;
            }

            double shortRtt = (double) sum / (double) samples;
            double currentLongRtt = this.longRttNanos;
            double updatedLongRtt;
            if (currentLongRtt <= 0.0) {
                updatedLongRtt = shortRtt;
            } else if (shortRtt < currentLongRtt) {
                updatedLongRtt = (0.8 * currentLongRtt) + (0.2 * shortRtt);
            } else {
                updatedLongRtt = (0.98 * currentLongRtt) + (0.02 * shortRtt);
            }
            this.longRttNanos = updatedLongRtt;

            int oldLimit = currentLimit.get();
            double toleratedBaseline = updatedLongRtt * rttTolerance;
            int newLimit;

            if (shortRtt <= toleratedBaseline) {
                if (maxInFlight >= Math.max(1, oldLimit / 2)) {
                    int queueHeadroom = Math.max(1, (int) Math.sqrt(oldLimit));
                    newLimit = Math.min(maxLimit, oldLimit + queueHeadroom);
                } else {
                    newLimit = oldLimit;
                }
            } else {
                double gradient = Math.max(0.5, Math.min(1.0, toleratedBaseline / shortRtt));
                newLimit = Math.max(minLimit, (int) Math.floor(oldLimit * gradient));
            }

            currentLimit.set(newLimit);
        } finally {
            windowRolling.set(false);
        }
    }

    public int getCurrentLimit() {
        return currentLimit.get();
    }

    public int getInFlight() {
        return inFlight.get();
    }

    public int getRetryAfterSeconds() {
        return retryAfterSeconds;
    }

    public String getPartitionName() {
        return partitionName;
    }

    public long getTotalAdmitted() {
        return totalAdmitted.get();
    }

    public long getTotalShed() {
        return totalShed.get();
    }

    public long getTotalShed(RequestPriority priority) {
        return shedByPriority.get(priority).get();
    }

    public void overrideLimitForTesting(int limit) {
        currentLimit.set(limit);
    }

    public void reset() {
        currentLimit.set(initialLimit);
        inFlight.set(0);
        windowRttSumNanos.reset();
        windowSampleCount.reset();
        windowMaxInFlight.set(0);
        windowStartNanos.set(System.nanoTime());
        windowRolling.set(false);
        longRttNanos = 0.0;
        totalAdmitted.set(0L);
        totalShed.set(0L);
        for (AtomicLong counter : shedByPriority.values()) {
            counter.set(0L);
        }
    }

    public record AdmissionResult(boolean admitted, int limit, int inFlight, RequestPriority priority) {
        public AdmissionResult(boolean admitted, int limit, int inFlight) {
            this(admitted, limit, inFlight, RequestPriority.P0_CRITICAL);
        }
    }
}