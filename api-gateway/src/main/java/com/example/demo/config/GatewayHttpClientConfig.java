package com.example.demo.config;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import io.micrometer.context.ContextExecutorService;
import io.micrometer.context.ContextSnapshotFactory;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.boot.restclient.RestClientCustomizer;
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JCircuitBreakerFactory;
import org.springframework.cloud.client.circuitbreaker.Customizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

@Configuration
public class GatewayHttpClientConfig {

    private final List<HttpClient> managedHttpClients = new CopyOnWriteArrayList<>();

    @Bean(destroyMethod = "close")
    public ExecutorService gatewayVirtualThreadExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    /**
     * P-C1: Offload Resilience4j CircuitBreaker executions onto Virtual Threads instead of the
     * default unbounded platform CachedThreadPool, while preserving Micrometer/OTel W3C trace context.
     */
    @Bean
    public Customizer<Resilience4JCircuitBreakerFactory> virtualThreadCircuitBreakerCustomizer(
            ExecutorService gatewayVirtualThreadExecutor) {
        var snapshotFactory = ContextSnapshotFactory.builder().build();
        ExecutorService contextAwareVirtualExecutor =
                ContextExecutorService.wrap(gatewayVirtualThreadExecutor, snapshotFactory::captureAll);
        return factory -> factory.configureExecutorService(contextAwareVirtualExecutor);
    }

    /**
     * P-H3: Prevent Lettuce from queueing unbounded commands in memory during a Valkey disconnect
     * and enforce explicit TCP connect/command fail-fast timeouts with TCP_NODELAY.
     */
    @Bean
    public LettuceClientOptionsBuilderCustomizer failFastValkeyClientOptionsCustomizer(
            @Value("${spring.data.redis.connect-timeout:250ms}") Duration connectTimeout,
            @Value("${spring.data.redis.timeout:250ms}") Duration commandTimeout) {
        return options -> options
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .timeoutOptions(TimeoutOptions.enabled(commandTimeout))
                .socketOptions(SocketOptions.builder()
                        .connectTimeout(connectTimeout)
                        .tcpNoDelay(true)
                        .keepAlive(true)
                        .build());
    }

    /**
     * P-C3: Shard HttpClient instances across N SelectorManager threads and N HTTP/2 TCP connections
     * to overcome the single-connection ~100 MAX_CONCURRENT_STREAMS cap on Cloud Run/Envoy upstreams.
     * Redirect policy stays at default HttpClient.Redirect.NEVER (Pass 1 SSRF protection preserved).
     */
    @Bean
    public RestClientCustomizer virtualThreadRestClientCustomizer(
            ExecutorService gatewayVirtualThreadExecutor,
            @Value("${app.proxy.connect-timeout:3s}") Duration connectTimeout,
            @Value("${app.proxy.read-timeout:120s}") Duration readTimeout,
            @Value("${app.proxy.client-shards:0}") int configuredShards) {

        int shards = configuredShards > 0
                ? configuredShards
                : Math.clamp(Runtime.getRuntime().availableProcessors(), 2, 8);

        var http11Factories = new JdkClientHttpRequestFactory[shards];
        var http2Factories = new JdkClientHttpRequestFactory[shards];

        for (int i = 0; i < shards; i++) {
            var http11Client = HttpClient.newBuilder()
                    .executor(gatewayVirtualThreadExecutor)
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(connectTimeout)
                    .build();
            managedHttpClients.add(http11Client);

            var http11Factory = new JdkClientHttpRequestFactory(http11Client, gatewayVirtualThreadExecutor);
            http11Factory.setReadTimeout(readTimeout);
            http11Factories[i] = http11Factory;

            var http2Client = HttpClient.newBuilder()
                    .executor(gatewayVirtualThreadExecutor)
                    .version(HttpClient.Version.HTTP_2)
                    .connectTimeout(connectTimeout)
                    .build();
            managedHttpClients.add(http2Client);

            var http2Factory = new JdkClientHttpRequestFactory(http2Client, gatewayVirtualThreadExecutor);
            http2Factory.setReadTimeout(readTimeout);
            http2Factories[i] = http2Factory;
        }

        var roundRobin = new AtomicInteger(0);

        ClientHttpRequestFactory protocolAwareShardedFactory = (uri, httpMethod) -> {
            int idx = Math.floorMod(roundRobin.getAndIncrement(), shards);
            return "https".equalsIgnoreCase(uri.getScheme())
                    ? http2Factories[idx].createRequest(uri, httpMethod)
                    : http11Factories[idx].createRequest(uri, httpMethod);
        };

        return restClientBuilder -> restClientBuilder.requestFactory(protocolAwareShardedFactory);
    }

    @Bean
    public RestClient loadBalancerHealthCheckRestClient(ExecutorService gatewayVirtualThreadExecutor) {
        var healthCheckHttpClient = HttpClient.newBuilder()
                .executor(gatewayVirtualThreadExecutor)
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(1))
                .build();
        managedHttpClients.add(healthCheckHttpClient);

        var healthCheckFactory = new JdkClientHttpRequestFactory(healthCheckHttpClient, gatewayVirtualThreadExecutor);
        healthCheckFactory.setReadTimeout(Duration.ofSeconds(2));

        return RestClient.builder()
                .requestFactory(healthCheckFactory)
                .build();
    }

    @PreDestroy
    void closeManagedHttpClients() {
        for (HttpClient client : managedHttpClients) {
            client.close();
        }
        managedHttpClients.clear();
    }
}