package com.example.demo.config;

import com.example.demo.resilience.AdaptiveConcurrencyLimiter;
import com.example.demo.resilience.RequestPriority;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration
public class GatewayMetricsConfig {

    @Bean
    public MeterBinder gatewayResilienceAndSecurityMeters(
            AdaptiveConcurrencyFilter concurrencyFilter,
            DistributedRateLimiterFilter rateLimiterFilter,
            MaxRequestBodySizeFilter bodySizeFilter) {
        return registry -> {
            for (AdaptiveConcurrencyLimiter limiter : List.of(
                    concurrencyFilter.getRestLimiter(),
                    concurrencyFilter.getStreamLimiter())) {
                Tags tags = Tags.of("partition", limiter.getPartitionName());
                Gauge.builder("gateway.concurrency.limit", limiter, l -> (double) l.getCurrentLimit())
                        .description("Current Gradient2 adaptive concurrency limit")
                        .tags(tags)
                        .register(registry);
                Gauge.builder("gateway.concurrency.inflight", limiter, l -> (double) l.getInFlight())
                        .description("Current in-flight requests in partition")
                        .tags(tags)
                        .register(registry);
                FunctionCounter.builder("gateway.concurrency.admitted", limiter,
                                l -> (double) l.getTotalAdmitted())
                        .description("Total requests admitted by adaptive concurrency limiter")
                        .tags(tags)
                        .register(registry);
                FunctionCounter.builder("gateway.concurrency.shed", limiter,
                                l -> (double) l.getTotalShed())
                        .description("Total requests shed (503) by adaptive concurrency limiter")
                        .tags(tags)
                        .register(registry);

                for (RequestPriority priority : RequestPriority.values()) {
                    FunctionCounter.builder("gateway.concurrency.shed.priority", limiter,
                                    l -> (double) l.getTotalShed(priority))
                            .description("Total requests shed (503) per partition and priority tier")
                            .tags("partition", limiter.getPartitionName(), "priority", priority.metricTag())
                            .register(registry);
                }
            }

            FunctionCounter.builder("gateway.concurrency.client.aborts", concurrencyFilter,
                            f -> (double) f.getTotalClientAborts())
                    .description("Total client-initiated disconnects ignored by Gradient2")
                    .register(registry);

            FunctionCounter.builder("gateway.ratelimit.allowed", rateLimiterFilter,
                            f -> (double) f.getTotalAllowed())
                    .description("Total requests allowed by GCRA rate limiter")
                    .register(registry);
            FunctionCounter.builder("gateway.ratelimit.blocked", rateLimiterFilter,
                            f -> (double) f.getTotalBlocked())
                    .description("Total requests rejected (429) by GCRA rate limiter")
                    .register(registry);
            FunctionCounter.builder("gateway.ratelimit.fallback.evaluations", rateLimiterFilter,
                            f -> (double) f.getTotalFallbackEvaluations())
                    .description("Total rate-limit checks served by local Caffeine fallback")
                    .register(registry);
            Gauge.builder("gateway.ratelimit.fallback.keys", rateLimiterFilter,
                            f -> (double) f.getEstimatedLocalFallbackKeys())
                    .description("Estimated active keys in local Caffeine fallback cache")
                    .register(registry);
            Gauge.builder("gateway.ratelimit.valkey.circuit.state", rateLimiterFilter,
                            f -> switch (f.getCircuitState()) {
                                case CLOSED -> 0.0;
                                case HALF_OPEN -> 1.0;
                                case OPEN -> 2.0;
                            })
                    .description("Valkey GCRA circuit state: 0=CLOSED, 1=HALF_OPEN, 2=OPEN")
                    .register(registry);

            FunctionCounter.builder("gateway.security.payload.rejected", bodySizeFilter,
                            f -> (double) f.getTotalRejected())
                    .description("Total oversized request bodies rejected (413)")
                    .register(registry);
        };
    }
}