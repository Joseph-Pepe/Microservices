# Microservice Ecosystem 🚀

A horizontally scalable microservice architecture engineered with **Oracle JDK 27 (`>= 27.0.1.1`) Virtual Threads (Project Loom)**, **Project Leyden AOT Cache (JEP 514/515/516)**, **Post-Quantum TLS 1.3 (`X25519MLKEM768`, JEP 527)**, **Spring Boot `4.1.3`**, **Spring Cloud `2025.1.5` (Oakwood) Gateway Server WebMVC**, **Tomcat `11.0.30`**, **Valkey 8 / Redis 8**, **Caffeine**, and **PostgreSQL**.

This system sits in front of a high-throughput AI streaming application and the `vector-service` microservice, protected by stateless **Zero-Trust OAuth2 (JWT)** perimeter authentication (`issuer` + `audiences` + `RS256`/`ES256` pinning), **15-second `kid`-versioned internal gateway tokens (`X-Internal-Auth` — HS256 dual-key rotation or asymmetric `Ed25519`/`EdDSA` with file hot-reload)**, a **weighted microsecond Valkey 8 Lua GCRA** rate limiter with a 3-state circuit-broken **Caffeine** local fallback, a **1 MB JSON/chunked body cap (`413`)**, a **lock-free TTFB-aware Gradient2 adaptive concurrency limiter**, **Virtual-Thread Resilience4j** circuit breakers with **RFC 9457 (`ProblemDetail`)** contracts, and **OpenTelemetry Collector (`0.166.0`)** traces + metrics pipelines. It is cloud-agnostic and production-ready across **AWS**, **Google Cloud Platform (GCP)**, and **Microsoft Azure**.

## 🏛️ System Architecture

The application follows an N-Tier distributed microservice architecture utilizing Java's Project Loom (Virtual Threads) across Tomcat, Resilience4j, and sharded outbound `HttpClient` connections:

```text
RAW HTTP REQUEST ──► [ Authorization: Bearer eyJhbGciOi... ]
                                         |
                                         v
+-------------------------------------------------------------------------------+
|               SPRING SECURITY MVC (Edge Perimeter • Order -100)               |
+-------------------------------------------------------------------------------+
|  Rule 1: Tomcat RemoteIpValve (native right-to-left X-Forwarded-For/Proto)    |
|          + HTTP/1.1 & HTTP/2 flood caps (8KB headers, 4KB trailers, 100 strm) |
|  Rule 2: Path Verification & Strict CORS (/api/** only)                       |
|          • Genuine CORS preflight ──► [Handled by CorsFilter before ACL]      |
|          • "/actuator/health/**"  ──► [PERMITTED PROBES (no CORS)]            |
|          • "/api/vectors/ping"    ──► [PUBLIC (STILL IP-RATE-LIMITED)]        |
|          • "/api/vectors/**"      ──► [REQUIRE VALID BEARER JWT]              |
|          • "/fallback"            ──► [INTERNAL FORWARD ONLY (401/403 direct)]|
|          • Everything else        ──► [DENY ALL (401/403, incl. raw OPTIONS)] |
|  Rule 3: Cryptographic Token Scan (.oauth2ResourceServer())                   |
|          • Validates issuer, audiences (aud), RS256/ES256, & exp ──► else 401 |
|          • Security Headers: HSTS, CSP (default-src 'none'), Referrer-Policy  |
|          • Fail-fast prod startup check (JWT, CORS, & secret guardrails)      |
+-------------------------------------------------------------------------------+
                                         |
                                         v
+-------------------------------------------------------------------------------+
|        WEIGHTED DISTRIBUTED GCRA RATE LIMITER FILTER (Order -99)              |
+-------------------------------------------------------------------------------+
|  • Authenticated routes: rate_limit:{user:<sub>} (SHA-256 hashed if >128 ch)  |
|  • Public "/api/vectors/ping": rate_limit:{ip:<RemoteIpValve remoteAddr>}     |
|  • Primary: Atomic microsecond Valkey 8 Lua GCRA (O(1) RAM, server TIME,      |
|             {tag} hash-tag, weighted ARGV[3] cost + reconcileCost hook)       |
|  • Lettuce: 250ms connect & command timeout + REJECT_COMMANDS on disconnect   |
|  • Fallback: CAS 3-state Breaker (CLOSED -> OPEN -> single-probe HALF_OPEN)   |
|              + bounded Caffeine cache (10k fail-closed 429, 1/sec CAS sweep)  |
+-------------------------------------------------------------------------------+
                                         |
                                         v
+-------------------------------------------------------------------------------+
|           MAX REQUEST BODY SIZE FILTER (Order -98 • Anti-JSON Bomb)           |
+-------------------------------------------------------------------------------+
|  • Fast-path skips wrapper on bodyless GET/HEAD (zero extra allocation)       |
|  • Hard 1 MB cap on Content-Length AND Transfer-Encoding: chunked streams     |
|  • Oversized payloads aborted immediately with RFC 9457 413 Payload Too Large |
+-------------------------------------------------------------------------------+
                                         |
                                         v
+-------------------------------------------------------------------------------+
|       ADAPTIVE CONCURRENCY LOAD SHEDDING FILTER (Order -97 • Gradient2)       |
+-------------------------------------------------------------------------------+
|  • Lock-free LongAdder + CAS window roll (eliminates global monitor lock)     |
|  • Isolated partitions: rest (init 64) vs. stream (/api/vectors/stream[/**])  |
|  • SSE streams timed by Time-To-First-Byte (TTFB), not full 120s duration     |
|  • Client aborts (ClientAbortException/Broken pipe) ignored (no false shrink) |
|  • Excess load shed with RFC 9457 503 + Retry-After (debug headers off prod)  |
+-------------------------------------------------------------------------------+
                                         |
                                         v
+-------------------------------------------------------------------------------+
|  ZERO-TRUST TOKEN EXCHANGE, OUTBOUND IAM & METHOD-SPLIT ROUTING               |
+-------------------------------------------------------------------------------+
|  • Strip inbound [Authorization], [Cookie], [X-Gateway-Validated],            |
|    and [X-Internal-Auth] (zero credential leakage downstream)                 |
|  • Mint 15s kid-versioned JWT [X-Internal-Auth] (HS256 dual-key OR Ed25519/   |
|    EdDSA asymmetric) bound to sub, roles, jti, iss, aud, htm, htu             |
|  • Apply OutboundServiceAuthProvider (e.g., Cloud Run X-Serverless-Auth)      |
|  • Resilience4j CircuitBreaker on ContextExecutorService Virtual Threads +    |
|    sharded HttpClient (N = clamp(vCPU, 2, 8), keepalive=15s, pool=512):       |
|      - /api/vectors/stream/** (GET/POST) ──► No Retry, 120s TimeLimiter (SSE) |
|      - GET/HEAD                          ──► Retry (2x 502/504), 15s Limit    |
|      - POST/PUT/PATCH/DELETE             ──► No Retry, 30s TimeLimiter        |
+-------------------------------------------------------------------------------+
```

```text
                                          +-------------------------------------------------+
                                          |              External Web Clients               |
                                          |  (cURL, React / Angular Frontend, Mobile Apps)  |
                                          +-------------------------------------------------+
                                                    |                            |
                               1. Authenticate &    |                            | 2. HTTP POST/GET (API Request)
                                  Obtain Bearer JWT |                            |    Header: Authorization: Bearer <JWT>
                                                    v                            v
+-----------------------------------+     +-------------------------------------------------+       +--------------------------------------+
|       Commercial IDaaS Cloud      |     | Spring Boot 4.1.3 Gateway Server WebMVC (Tomcat)|       |       Valkey 8 / Redis 8 Cluster     |
|  (Auth0 / Okta / AWS Cognito)     |     |     (Port 8080 • Oracle JDK 27 + Leyden AOT)    |       |  (Port 6379 • 250ms Connect/Cmd I/O) |
+-----------------------------------+     +-------------------------------------------------+ <---> +--------------------------------------+
| • Issues OIDC / OAuth2 Bearer JWT | <-- |  1. Edge OAuth2 JWT (iss+aud) + RemoteIpValve   |       | • Key: rate_limit:{user:sub | ip:ip} |
| • Hosts /.well-known/jwks.json    |     |  2. Weighted Valkey Lua GCRA + Caffeine 10k Cap |       | • Script: Cached EVALSHA (us + cost) |
+-----------------------------------+     |  3. 1MB Body Cap + Lock-Free TTFB Gradient2     |       | • Auth: --requirepass + maxmemory    |
                                          |  4. Strip Auth/Cookie -> 15s X-Internal-Auth    |       +--------------------------------------+
                                          |  5. VT Resilience4j + Sharded HttpClient (PQ)   |
                                          |  6. Gzipped OTLP Traces & Metrics -> Collector  |
                                          +-------------------------------------------------+
                                                                   |
                                             (Local lb:// or Cloud HTTPS + Optional OIDC)
                                                                   |
                                            +----------------------+----------------------+
                                            |                      |                      |
                                     lb://vector-service    lb://vector-service    lb://vector-service
                                            |                      |                      |
                                            v                      v                      v
                            +----------------------------------------------------------------------------------+
                            |                            Microservice Cluster                                  |
                            |                          (Ports 8081, 8082, 8083)                                |
                            |    +----------------------+ +----------------------+ +----------------------+    |   ┌──────────────────────────────────────────────────┐
                            |    |  Vector API Clone 1  | |  Vector API Clone 2  | |  Vector API Clone 3  |    |   │         Microservice Internal Layers             │
                            |    |     (Port 8081)      | |     (Port 8082)      | |     (Port 8083)      |    |   ├──────────────────────────────────────────────────┤
                            |    +----------------------+ +----------------------+ +----------------------+    |   │ [Filter Layer]                                   │
                            |    | GatewaySecurityFilter| | GatewaySecurityFilter| | GatewaySecurityFilter|    |   │ └── GatewaySecurityFilter +                      │
                            |    | + InternalAuthToken- | | + InternalAuthToken- | | + InternalAuthToken- |    |   │     InternalAuthTokenVerifier (X-Internal-Auth)  │
                            |    |   Verifier           | |   Verifier           | |   Verifier           |    |   │                                                  │
                            |    +----------------------+ +----------------------+ +----------------------+    |   │ [Application Layers]                             │
                            |    | [Layer 1] Controller | | [Layer 1] Controller | | [Layer 1] Controller |    |   │ ├── Controller Layer (Thin HTTP Handlers)        │
                            |    | [Layer 2] Service    | | [Layer 2] Service    | | [Layer 2] Service    |    |   │ ├── Service Layer (Math & Business Logic)        │
                            |    |   + Circuit Breaker  | |   + Circuit Breaker  | |   + Circuit Breaker  |    |   │ ├── Circuit Breaker (Resilience4j Fallbacks)     │
                            |    | [Layer 3] Repository | | [Layer 3] Repository | | [Layer 3] Repository |    |   │ └── Repository Layer (Hibernate ORM Bridge)      │
                            |    +----------------------+ +----------------------+ +----------------------+    |   └──────────────────────────────────────────────────┘
                            |                                                                                  |
                            +----------------------------------------------------------------------------------+
                                                                   |
                                                Hibernate ORM / JDBC (Repository Bridge)
                                                                   |
                                               +-------------------+-------------------+
                                               |                   |                   |
                                               v                   v                   v
                                           +-------------------------------------------------+
                                           |               PostgreSQL Database               |
                                           |           (Port 5432 / GCP Cloud SQL)           |
                                           +-------------------------------------------------+
                                           |  • Table: vector_calculations                   |
                                           |  • HikariCP Connection Pools                    |
                                           +-------------------------------------------------+
```

## 🛠️ Technology Stack

| Component | Technology | Description |
| :--- | :--- | :--- |
| **Runtime** | Oracle JDK 27 (`>= 27.0.1.1`) | Project Loom Virtual Threads, Generational ZGC, Compact Object Headers, Project Leyden AOT Cache (JEP 514/515/516), Post-Quantum TLS 1.3 (`X25519MLKEM768`, JEP 527) & secret-safe JFR (`/app/jfr-safe.jfc`) |
| **Framework** | Spring Boot `4.1.3` | Spring Framework 7, Spring Security 7, Jackson 3, RFC 9457 `ProblemDetail`, & Spring AOT `RuntimeHintsRegistrar` |
| **Gateway** | Spring Cloud `2025.1.5` (Oakwood) | `spring-cloud-starter-gateway-server-webmvc` (`5.0.5`) on **Tomcat `11.0.30`** + Virtual-Thread sharded `RestClient` |
| **Security** | Spring Security 7 + Internal JWTs | Stateless OAuth2 edge JWT (`iss` + `aud` + `RS256`/`ES256`), `Authorization`/`Cookie` stripping, `1MB` JSON/chunked body cap, and 15s bound `X-Internal-Auth` (`HS256` dual-key or asymmetric `Ed25519`/`EdDSA` + public OKP JWKS) |
| **Caching/Limits** | Valkey 8 / Redis 8 + Caffeine | Atomic microsecond weighted Lua GCRA (`EVALSHA`, Lettuce `REJECT_COMMANDS`, `250ms` connect/command timeouts) + strictly bounded 10k Caffeine local fallback |
| **Resilience** | Resilience4j + Gradient2 | Virtual-Thread `CircuitBreaker` (`ContextExecutorService`), method-split `TimeLimiter`, `GET`-only `Retry`, and lock-free TTFB-aware `AdaptiveConcurrencyLimiter` |
| **Database** | PostgreSQL 15+ | Relational persistence engine (`vector-service`) |
| **ORM** | Hibernate ORM 7 | Object-Relational Mapping & DDL generation (`vector-service`) |
| **Observability** | OpenTelemetry Collector `0.166.0` + Micrometer | Gzipped OTLP **traces** (`memory_limiter`, `attributes/scrub`, `redaction`, `batch`) & **metrics** (`micrometer-registry-otlp` + `GatewayMetricsConfig`) routing to Zipkin `3.6.1`, Tempo, Jaeger v2, or Prometheus/Mimir |
| **Container** | Docker (Multi-Stage) | Official Oracle Linux 9 JDK 27 (`USER 10001:10001`, read-only `/app`, `MaxRAMPercentage=60.0`, `MaxDirectMemorySize=128m`, warmed `-XX:AOTCache=application.aot`) |
| **Cloud** | AWS / GCP / Azure | Cloud-Agnostic (Cloud Run with `OUTBOUND_AUTH_PROVIDER=gcp-oidc`, AWS ECS/Fargate, Azure Container Apps) |

---

## ⚙️ Environment Variables

The API Gateway follows the **Twelve-Factor App** methodology and requires zero code changes across environments:

| Variable | Default Value | Description |
| :--- | :--- | :--- |
| `PORT` | `8080` | Dynamic port binding (Cloud Run / ECS / Container Apps). |
| `SPRING_PROFILES_ACTIVE` | `local` *(compose)* / **set `prod` live** | Enables `LocalSecurityMockConfig` & local `lb://` discovery only in pure `local`/`test` (`!prod`). |
| `BACKEND_SERVICE_URL` | `lb://vector-service` | Downstream routing target (`lb://vector-service` in `local`, or `https://...` in cloud). |
| `REDIS_HOST` | `localhost` | Valkey 8 / Redis 8 hostname or IP. |
| `REDIS_PORT` | `6379` | Valkey 8 / Redis 8 port. |
| `REDIS_PASSWORD` | `""` | Valkey / Redis authentication password (required when Valkey enforces `--requirepass`). |
| `JWT_ISSUER_URI` | `https://your-tenant.us.auth0.com/` | External OIDC/OAuth2 issuer URL (**startup fails in `prod` if placeholder/blank**). |
| `JWT_AUDIENCE` | `https://api.lyriastudio.ai` | Required `aud` claim on inbound edge OAuth2 JWTs (**startup fails in `prod` if blank**). |
| `INTERNAL_AUTH_ALGORITHM` | `HS256` | Internal token signing algorithm: `HS256` (symmetric) or `EdDSA` (asymmetric `Ed25519`). |
| `INTERNAL_AUTH_KEY_ID` | `v1` | Active JWT `kid` header for zero-downtime key rotation. |
| `INTERNAL_AUTH_SECRET` | `dev-only-...` *(32+ bytes)* | Active HMAC-SHA256 secret (**fail-closed outside pure `local`/`test` profiles**). |
| `INTERNAL_AUTH_SECRET_FILE` | `""` | Optional mounted Secret Manager file path for zero-downtime `HS256` hot-reload (checked every 30s). |
| `INTERNAL_AUTH_PREVIOUS_KEY_ID` | `v0` | Previous key's `kid` accepted during rolling secret rotation. |
| `INTERNAL_AUTH_PREVIOUS_SECRET` | `""` | Optional previous 32+ byte HMAC secret kept in keyring during rotation. |
| `INTERNAL_AUTH_ED25519_PRIVATE_KEY_PEM` / `_FILE` | `""` | PKCS#8 `Ed25519` private key (inline PEM or mounted Secret Manager file) when `INTERNAL_AUTH_ALGORITHM=EdDSA`. |
| `INTERNAL_AUTH_ED25519_PUBLIC_KEY_PEM` / `_FILE` | `""` | X.509 `Ed25519` active public key (inline PEM or mounted file) for `EdDSA` verification & OKP JWKS export. |
| `INTERNAL_AUTH_ED25519_PREVIOUS_PUBLIC_KEY_PEM` | `""` | Previous X.509 `Ed25519` public key retained in keyring & JWKS during rotation. |
| `INTERNAL_AUTH_ISSUER` | `api-gateway` | `iss` claim in minted `X-Internal-Auth` tokens. |
| `INTERNAL_AUTH_AUDIENCE` | `vector-service` | `aud` claim bound into `X-Internal-Auth` tokens alongside `htm` (method) and `htu` (path). |
| `INTERNAL_AUTH_TTL_SECONDS` | `15` | Lifetime (1–60s) of minted `X-Internal-Auth` tokens. |
| `INTERNAL_AUTH_CLOCK_SKEW_SECONDS` | `5` | Allowed verification clock skew in seconds. |
| `OUTBOUND_AUTH_PROVIDER` | `none` | Platform outbound identity provider: `none` (local/VPC) or `gcp-oidc` (Cloud Run IAM). |
| `OUTBOUND_AUTH_GCP_AUDIENCE` | `""` | Explicit Cloud Run target audience URL for `gcp-oidc` (defaults to HTTPS target origin). |
| `OUTBOUND_AUTH_GCP_HEADER` | `X-Serverless-Authorization` | Outbound header carrying the Caffeine-cached (45m TTL) GCP OIDC Bearer token. |
| `MAX_REQUEST_BODY_BYTES` | `1048576` *(1 MB)* | Hard request body cap enforced across JSON, binary, and chunked bodies (`413`). |
| `RATE_LIMIT_WINDOW_MS` | `30000` | GCRA burst window in milliseconds. |
| `RATE_LIMIT_LIMIT` | `10` | Maximum burst capacity (units) per window. |
| `RATE_LIMIT_STREAM_COST` | `1` | Weighted GCRA cost charged per `/api/vectors/stream/**` call (`1..RATE_LIMIT_LIMIT`). |
| `ADAPTIVE_CONCURRENCY_ENABLED` | `true` | Enables lock-free Gradient2 load shedding (`CONCURRENCY_REST_*` & `CONCURRENCY_STREAM_*` tune limits/windows). |
| `ADAPTIVE_CONCURRENCY_EXPOSE_DEBUG_HEADERS` | `false` | Emits `X-Concurrency-Limit`/`InFlight` telemetry headers when `true` (keep `false` in prod). |
| `PROXY_CONNECT_TIMEOUT` | `3s` | Upstream TCP connect timeout (`HttpClient`). |
| `PROXY_READ_TIMEOUT` | `120s` | Streaming-safe outbound read timeout (`RestClient`). |
| `PROXY_CLIENT_SHARDS` | `0` | Number of sharded `HttpClient` instances (`0` = auto `clamp(vCPU, 2, 8)`). |
| `SERVER_COMPRESSION_ENABLED` | `false` | Tomcat GZIP compression (`false` behind compressing Cloud LB/CDN; `true` for direct local traffic). |
| `SHUTDOWN_DRAIN_TIMEOUT` | `60s` | Graceful shutdown drain phase (`spring.lifecycle.timeout-per-shutdown-phase`). |
| `TRUSTED_INTERNAL_PROXIES` | RFC1918 + loopback regex | Trusted internal proxy CIDRs evaluated right-to-left by Tomcat `RemoteIpValve`. |
| `TRUSTED_EDGE_PROXIES` | GCP Global LB CIDRs | Trusted edge LB proxy ranges (`35.191.0.0/16`, `130.211.0.0/22`). |
| `APP_CORS_ALLOWED_ORIGINS` | `http://localhost:3000,...` | Allowed browser origins on `/api/**` (**`http://`, `*`, and `localhost` forbidden in `prod`**). |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://otel-collector:4318/v1/traces` | OpenTelemetry Collector OTLP/HTTP trace endpoint (gzip-compressed). |
| `OTEL_TRACING_SAMPLE_RATE` | `0.1` | Trace sampling probability (`1.0` in local compose, `0.1`/`0.01` in prod). |
| `OTEL_METRICS_ENABLED` | `true` *(`false` in `local`/`test`)* | Enables Micrometer OTLP metrics export (`GatewayMetricsConfig`). |
| `OTEL_EXPORTER_OTLP_METRICS_ENDPOINT` | `http://otel-collector:4318/v1/metrics` | OpenTelemetry Collector OTLP/HTTP metrics ingestion endpoint. |
| `OTEL_METRICS_STEP` | `15s` | Micrometer OTLP metrics push interval. |

---

## 🚀 Local Development Setup

### Prerequisites
- **Oracle JDK 27 (`>= 27.0.1.1`)** installed and added to `JAVA_HOME` / `PATH` (patched for `CVE-2026-114938`; supports JEP 516 ZGC AOT Object Caching & JEP 527 Post-Quantum TLS 1.3).
- **Docker & Docker Compose** installed for container-bounded cluster orchestration.
- **Apache Maven** (or use the included `mvnw` / `mvnw.cmd` wrapper scripts).
- **PostgreSQL Server** running locally on port `5432` and **Valkey 8 / Redis 8** on port `6379` (only if running manually outside Docker).

### Docker (Recommended)

**Step #1: One-Click Container-Bounded Cluster**

`docker-compose.yml` binds all ports strictly to `127.0.0.1`, enforces realistic resource caps (`1g` / `2 vCPU` on `api-gateway`, `768m` + `512mb` maxmemory on authenticated `valkey`, `512m` on `otel-collector`), runs `api-gateway` with a read-only root filesystem (`read_only: true` + `tmpfs: [/tmp]`), and pins `otel-collector-contrib:0.166.0` and `zipkin:3.6.1`:

```bash
cd api-gateway && ./mvnw clean package -DskipTests
cd ../Web_Application_Spring && ./mvnw clean package -DskipTests
cd ../api-gateway && docker compose up -d --build
```

> **Note:** View real-time scrubbed distributed traces in the Zipkin UI at `http://127.0.0.1:9411`. To inspect live OTLP gateway metrics in `otel-collector` logs locally, pass `-e OTEL_METRICS_ENABLED=true` on `api-gateway`.

### Manual Local Boot (Alternative)

Ensure PostgreSQL (`5432`) and Valkey/Redis (`6379`) are running before proceeding.

**Step #1: Boot the Microservice Cluster (Ports `8081`, `8082`, `8083`)**

To simulate a horizontally scaled environment, open three separate terminals inside `Web_Application_Spring` and start three clones on ports `8081`, `8082`, and `8083`:

```bash
# Terminal 1 (Port 8081)
./mvnw clean spring-boot:run -Dspring-boot.run.arguments=--server.port=8081

# Terminal 2 (Port 8082)
./mvnw spring-boot:run -Dspring-boot.run.arguments=--server.port=8082

# Terminal 3 (Port 8083)
./mvnw spring-boot:run -Dspring-boot.run.arguments=--server.port=8083
```

> Watch the logs of Terminal 1 upon boot — Hibernate automatically creates the `vector_calculations` table.

**Step #2: Boot the API Gateway (`local` profile)**

Open a fourth terminal inside `api-gateway` and launch the gateway with the `local` profile (enables the mock edge `JwtDecoder`):

```bash
./mvnw clean spring-boot:run -Dspring-boot.run.profiles=local
```

**Step #3: Verify the Database Connection**

```bash
netstat -ano | findstr 5432
```

---

## ✨ Key Features

### 1. Full-Duplex Virtual Threads, Sharded `HttpClient` & Virtual-Thread Resilience4j (`GatewayHttpClientConfig.java`)
- Enables `spring.threads.virtual.enabled=true` on Tomcat (`max-connections: 20000`) and wraps Resilience4j's `Resilience4JCircuitBreakerFactory` with `ContextExecutorService.wrap(gatewayVirtualThreadExecutor, ...)`—eliminating the default unbounded platform `CachedThreadPool` OS thread explosion while preserving Micrometer/OTel W3C trace context.
- Shards protocol-aware `java.net.http.HttpClient` instances across `N = clamp(availableProcessors, 2, 8)` round-robin pools (`HTTP_1_1` for cleartext internal hops, `HTTP_2` with ALPN + Post-Quantum `X25519MLKEM768` for `https://`), overcoming the single-connection ~100 HTTP/2 stream cap on Cloud Run/Envoy and closing all clients cleanly on `@PreDestroy`.
- Pins `-Djdk.httpclient.keepalive.timeout=15` (strictly below upstream 60s timeouts to prevent half-closed `502` races) and `-Djdk.httpclient.connectionPoolSize=512`, keeping `Redirect.NEVER` to block redirect-based SSRF.

### 2. Hardened Stateless OAuth2 Perimeter Firewall (`SecurityConfig.java`, `LocalSecurityMockConfig.java`, `MaxRequestBodySizeFilter.java`)
- Enforces OAuth2 JWT verification (`issuer-uri`, `audiences`, and `RS256`/`ES256` algorithm allowlist) with `SessionCreationPolicy.STATELESS`.
- Uses `server.forward-headers-strategy: native` (Tomcat `RemoteIpValve` right-to-left trusted-proxy evaluation) instead of untrusted leftmost `ForwardedHeaderFilter` parsing.
- Hardens Tomcat `11.0.30` against HTTP/1.1 & HTTP/2 floods (`8KB` max request header, `4KB` max trailer, `100` max concurrent streams, `overheadCountFactor=10`, `overheadResetFactor=50`, `overheadContinuationThreshold=1024`).
- Registers `MaxRequestBodySizeFilter` (Order `-98`) enforcing a hard **1 MB** cap across JSON, binary, and `Transfer-Encoding: chunked` streams (returning RFC 9457 `413 Payload Too Large`) with a zero-allocation fast-path for bodyless `GET`/`HEAD` requests.
- Locks CORS strictly to `/api/**`, applies `HSTS`, `X-Frame-Options: DENY`, `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, and `Content-Security-Policy: default-src 'none'; frame-ancestors 'none'`.
- Removes blanket `OPTIONS /**` (genuine CORS preflights are handled by `CorsFilter`), restricts `/fallback` to internal `DispatcherType.FORWARD` only, and fails fast on `prod` boot if placeholder JWT values, `http://`/`localhost` CORS origins, `LocalSecurityMockConfig`, or the committed dev secret are present.

### 3. Weighted Atomic Valkey Lua GCRA + Bounded Caffeine Fallback (`DistributedRateLimiterFilter.java`)
- **Explicit Order `-99`:** Runs immediately after Spring Security (`-100`) and skips only genuine CORS preflights (`CorsUtils.isPreFlightRequest`) and `/actuator/**`.
- **Primary Tier (Weighted Microsecond Lua GCRA):** Executes a single-hop cached `EVALSHA` script storing a single integer-microsecond TAT timestamp (`string.format('%.0f', newTat)` avoiding Lua 5.1 `%.14g` drift), Valkey server `TIME`, `{identity}` cluster hash-tags (SHA-256 hashing oversized/non-standard keys), and weighted `ARGV[3]` compute/token costs (`stream-request-cost` + `reconcileCost` post-stream hook).
- **Fail-Fast Lettuce Driver:** Configured via `LettuceClientOptionsBuilderCustomizer` with `250ms` connect + command timeouts, `TCP_NODELAY`, and `ClientOptions.DisconnectedBehavior.REJECT_COMMANDS`.
- **Degraded Tier (CAS 3-State Breaker + Caffeine):** Trips `OPEN` via `compareAndSet` after 5 consecutive failures (`15s` cooldown, single-probe `HALF_OPEN`). Backed by a strictly bounded **10,000-key Caffeine cache** with a `1/sec` CAS-throttled expired sweep and fail-closed `429` at capacity (preventing OOM leaks and eviction bypasses).

### 4. Lock-Free TTFB-Aware Adaptive Concurrency Limiter (`AdaptiveConcurrencyFilter.java`, `AdaptiveConcurrencyLimiter.java`)
- **Explicit Order `-97`:** Replaces global `synchronized` locking with lock-free `LongAdder` accumulators + single-winner CAS window rolling and cold-start overload baseline protection.
- **SSE-Safe Timing & Disconnect Handling:** Isolates `/api/vectors/stream` (exact & prefix) from REST, times SSE routes by **Time-To-First-Byte (TTFB)** via a lightweight response wrapper (preventing variable 2s–120s generation lengths from falsely collapsing concurrency), and ignores normal client disconnects (`ClientAbortException` / broken pipe) via `releaseIgnored()`.
- Hides `X-Concurrency-Limit`/`X-Concurrency-InFlight` telemetry headers by default in production (`ADAPTIVE_CONCURRENCY_EXPOSE_DEBUG_HEADERS=false`).

### 5. Zero-Trust Token Exchange, Asymmetric `Ed25519` Readiness & Cloud Outbound Auth (`InternalAuthTokenService.java`, `InternalAuthFilterFunctions.java`, `OutboundServiceAuthConfig.java`)
- **Strict Credential Stripping:** Strips inbound `Authorization`, `Cookie`, `X-Gateway-Validated`, and `X-Internal-Auth` so end-user IdP tokens never leak downstream or collide with Cloud Run IAM.
- **Bound 15s Internal JWTs:** Mints `15s` `kid`-versioned JWTs bound to `sub`, `roles`, `jti`, `iss`, `aud`, `htm` (HTTP method), `htu` (path), `iat`, and `exp`, rejecting trailing-dot tokens (`split("\\.", -1)`) and enforcing strict per-`kid` algorithm pinning.
- **Zero-Downtime Key Rotation & `Ed25519` (`EdDSA`):** Supports dual-key `HS256` rotation, native JDK 27 asymmetric `Ed25519` (`EdDSA`) signing/verification, public-only RFC 8037 OKP JWKS export (`exportPublicJwks()`), and 30-second Secret Manager mounted-file hot-reload without restarting pods.
- **Virtual-Thread-Native Hot Path:** Pre-computes static JWT headers and `SecretKeySpec`, caches Spring beans per `ServletContext`, pools `Mac`/`Signature`/`SecureRandom` in bounded lock-free queues (no per-VT `ThreadLocal` bloat), and registers Spring AOT `RuntimeHintsRegistrar` (`InternalAuthFilterConfig.java`).
- **Cloud-Agnostic Outbound Identity:** Injects Caffeine-cached (45m TTL) GCP metadata OIDC tokens into `X-Serverless-Authorization` when `OUTBOUND_AUTH_PROVIDER=gcp-oidc`.

### 6. Method-Split Routing, Resilience4j & `FORWARD`-Only RFC 9457 Fallback (`application.yml` + `FallbackController.java`)
- **`vector_service_stream_route` (`/api/vectors/stream/**`, `GET`/`POST` only):** No retries; `120s` `TimeLimiter`.
- **`vector_service_read_route` (`GET`/`HEAD`):** `CircuitBreaker` (`15s` `TimeLimiter`) wrapping `Retry` (`retries: 2` on `502`/`504`).
- **`vector_service_mutation_route` (`POST`/`PUT`/`PATCH`/`DELETE`):** No automatic retries; `30s` `TimeLimiter`.
- `FallbackController` refuses direct external calls (`401`/`403` at Security, `404` without `FORWARD_REQUEST_URI`) and safely formats RFC 9457 `ProblemDetail` (`503`, `Retry-After: 20`) preserving the failed path in `instance`.
- Local `lb://vector-service` simple discovery & 10s health-check polling are isolated strictly under the `local | test` YAML profile document so production pods never poll dead `localhost:8081–8083`.

### 7. Full-Signal W3C Observability & Secret-Safe JFR (`GatewayMetricsConfig.java`, `otel-collector-config.yaml`, `jfr-safe.jfc`)
- Exports gzipped OTLP **traces** (`management.opentelemetry.tracing.export.otlp.*`) and **Micrometer metrics** (`gateway.concurrency.*`, `gateway.ratelimit.*`, `gateway.ratelimit.valkey.circuit.state`, `gateway.security.payload.rejected`) to OpenTelemetry Collector `0.166.0` hardened with `memory_limiter`, `attributes/scrub`, JWT/Bearer `redaction`, and bounded `batch` (`send_batch_max_size: 2048`).
- Ships `/app/jfr-safe.jfc` (disabling `InitialEnvironmentVariable` & `InitialSystemProperty` events) for safe production profiling:
  ```bash
  jcmd 1 JFR.start settings=/app/jfr-safe.jfc duration=60s filename=/tmp/gateway.jfr
  ```

### 8. Hardened Oracle JDK 27 Container & Warmed Project Leyden AOT Cache (`Dockerfile`)
- Runs as numeric non-root **`USER 10001:10001`** on **Oracle Linux 9 JDK 27 (`>= 27.0.1.1`)** with `/app` locked read-only (`chmod -R a-w,g+rX /app`).
- Trains & loads `application.aot` using identical ZGC + memory flags (`-XX:MaxRAMPercentage=60.0 -XX:MaxDirectMemorySize=128m -XX:+UseZGC -XX:+UseCompactObjectHeaders -XX:AOTCache=application.aot -XX:+ExitOnOutOfMemoryError`).

---

## 📡 API Reference & cURL Verification

All client interactions must target the API Gateway on `http://127.0.0.1:8080`. Direct calls to `vector-service` (`8081–8083`) without a valid `X-Internal-Auth` JWT are rejected (`403` if missing, `401` if forged/expired). In `local` profile, any RFC 6750–valid string works as your external Bearer token (or `Bearer user.<name>` for multi-user testing).

**1. Routing Verification (IP-Rate-Limited Public Endpoint)**
```bash
curl -v http://127.0.0.1:8080/api/vectors/ping
```
Expected Response (`200 OK`):
```text
Controller and Service are successfully connected!
```

**2. Calculate Magnitude & Save to Ledger**

Calculates $\sqrt{x^2 + y^2 + z^2}$ and logs the transaction in PostgreSQL:
```bash
curl -v -H "Authorization: Bearer mock-test-token" -X POST http://127.0.0.1:8080/api/vectors/calculateMagnitude \
  -H "Content-Type: application/json" \
  -d "{\"x\": 10.0, \"y\": 20.0, \"z\": 30.0}"
```
Expected Response (`200 OK`):
```json
37.416573867739416
```

Check your backend terminals: You will see the requests rotate cleanly between Port 8081, 8082, and 8083!

**3. Add Vectors (Circuit Breaker Protected)**

Adds two 3D vectors together. If the backend math service goes offline or throws an exception, Resilience4j intercepts the failure and returns a default zero-vector.

```bash
curl -v -H "Authorization: Bearer mock-test-token" -X POST http://127.0.0.1:8080/api/vectors/addVectors \
  -H "Content-Type: application/json" \
  -d "{\"v1\": {\"x\": 1.0, \"y\": 2.0, \"z\": 3.0}, \"v2\": {\"x\": 4.0, \"y\": 5.0, \"z\": 6.0}}"
```
Expected Response (`200 OK`):
```json
{
  "x": 5.0,
  "y": 7.0,
  "z": 9.0
}
```

**4. Scale Vector**

Multiplies a 3D vector's coordinates by a scalar path variable.

```bash
curl -v -H "Authorization: Bearer mock-test-token" -X POST http://127.0.0.1:8080/api/vectors/scale/3 \
  -H "Content-Type: application/json" \
  -d "{\"x\": 1.0, \"y\": 2.0, \"z\": 3.0}"
```
Expected Response (`200 OK`):
```json
{
  "x": 3.0,
  "y": 6.0,
  "z": 9.0
}
```

**5. Retrieve Database Ledger History**

Queries PostgreSQL via Spring Data JPA (SELECT * FROM vector_calculations) and returns the complete calculation ledger.

```bash
curl -v -H "Authorization: Bearer mock-test-token" http://127.0.0.1:8080/api/vectors/history
```
Expected Response (`200 OK`):
```json
[
  {
    "id": 1,
    "x": 10.0,
    "y": 20.0,
    "z": 30.0,
    "magnitude": 37.416573867739416,
    "calculatedAt": "2026-12-14T17:51:12.524652"
  }
]
```

**6. GCRA Rate Limiter Exhaustion Test (Dynamic `Retry-After`)**
Run rapidly 11 times within the burst window:

```bash
for i in $(seq 1 11); do
  curl -i -H "Authorization: Bearer mock-test-token" -X POST http://127.0.0.1:8080/api/vectors/calculateMagnitude \
    -H "Content-Type: application/json" -d "{\"x\": 1.0, \"y\": 2.0, \"z\": 3.0}"
done
```
Expected Response on the 11th request (`429 Too Many Requests`):
```text
HTTP/1.1 429 Too Many Requests
X-RateLimit-Limit: 10
X-RateLimit-Remaining: 0
Retry-After: 3
Content-Type: text/plain;charset=UTF-8

Rate limit exceeded! Quota of 10 requests per 30 seconds exhausted. Retry after 3 seconds.
```

**7. Circuit Breaker Fallback Test (`FORWARD`-Only Security + RFC 9457 `503`)**

Direct external requests to `/fallback` are rejected at the edge (`401` unauthenticated, `403` authenticated):
```bash
curl -i http://127.0.0.1:8080/fallback
# -> HTTP/1.1 401 Unauthorized
```
To observe the real Resilience4j `forward:/fallback` RFC 9457 `503` contract, stop `vector-service` and invoke a protected route:
```bash
docker compose stop vector-service
curl -i -H "Authorization: Bearer mock-test-token" -X POST http://127.0.0.1:8080/api/vectors/calculateMagnitude \
  -H "Content-Type: application/json" -d "{\"x\": 1.0, \"y\": 2.0, \"z\": 3.0}"
docker compose start vector-service
```
Expected Response (`503 Service Unavailable`):
```json
{
  "type": "about:blank",
  "title": "Service Unavailable",
  "status": 503,
  "detail": "The AI generation service is experiencing heavy traffic and is temporarily unavailable. Please retry shortly.",
  "instance": "/api/vectors/calculateMagnitude",
  "timestamp": "2026-12-14T18:00:00.000Z",
  "retryAfterSeconds": 20
}
```

---

## 🧪 Automated Testing Suite

Run both automated test suites:

```bash
cd api-gateway && ./mvnw clean test
cd ../Web_Application_Spring && ./mvnw clean test
```

### `api-gateway` (23 Tests Total)

#### `GatewaySecurityAndRateLimitTests.java` (17 Tests)
1. `testHackerAttempt_shouldReturn401Unauthorized`: Missing JWT Bearer token rejected at edge (`401`).
2. `testUnauthenticatedRequest_withForgedInternalAuthHeaders_shouldReturn401Unauthorized`: Forged internal headers without a valid edge JWT rejected (`401`).
3. `testNonPreflightOptionsOnStreamRoute_shouldBeBlockedBeforeProxy`: Non-CORS `OPTIONS /api/vectors/stream/chat` blocked (`401`) with `0` backend hits.
4. `testSpoofedInternalHeadersAndEndUserCredentials_shouldBeStrippedAndReplacedWithBoundSignedJwt`: Proves `Authorization`, `Cookie`, `X-Gateway-Validated`, and spoofed `X-Internal-Auth` are stripped, security headers are emitted, debug concurrency headers stay hidden by default, and a freshly signed 15s JWT bound to `aud`/`htm`/`htu` is injected.
5. `testInternalAuthTokenVerification_shouldRejectForgedExpiredTrailingDotAndSupportKeyRotation`: Verifies wrong-secret, expired, `alg=none`, trailing-dot (`token + "."`), and method-mismatch rejections plus zero-downtime dual-key `kid` rotation (`v1`/`v2`).
6. `testDefaultDevSecret_shouldFailClosedOutsideLocalOrTestProfiles`: Verifies default (unset) and `prod,local` profiles refuse the committed dev secret.
7. `testOversizedJsonPayload_shouldReturn413WithoutReachingBackend`: Proves `>1 MB` JSON payloads return RFC 9457 `413` with `0` backend hits.
8. `testAdaptiveConcurrencyShedding_shouldReturnRfc9457_503WhenConcurrencyExceeded`: Proves saturation triggers immediate RFC 9457 `503` + `Retry-After` (without leaking internal telemetry fields) and drains cleanly back to `0`.
9. `testSpammingServer_shouldTriggerRateLimiter429`: Proves GCRA allows a burst of 10 and blocks the 11th with `429` + dynamic `Retry-After`.
10. `testPing_shouldEnforceIpRateLimit429AndIgnoreSpoofedLeftmostXForwardedFor`: Proves rotating leftmost `X-Forwarded-For` cannot bypass Tomcat `RemoteIpValve` right-to-left IP resolution (`203.0.113.50`) on `/api/vectors/ping`.
11. `testValkeyOutage_shouldTripCircuitAndEnforceLocalFallback429`: Proves circuit trips `OPEN` after 5 Valkey failures (`times(5)`) and Caffeine fallback blocks the 11th request (`429`).
12. `testLocalFallback_shouldPreventConcurrentToctouBypass`: Fires 30 concurrent Virtual Threads simultaneously and proves atomic Caffeine GCRA allows exactly 10 and blocks 20.
13. `testHalfOpen_shouldProbeValkeyOnceAfterCooldownAndRecover`: Fires concurrent requests at cooldown expiration and proves only **1** `HALF_OPEN` probe hits Valkey before recovering to `CLOSED`.
14. `testPostRequest_shouldNotRetryOn504`: Proves `POST` hits downstream once on `504` (zero duplicate retries).
15. `testGetRequest_shouldRetryOn504`: Proves `GET` retries twice on `504` (`3` total attempts).
16. `testDirectExternalFallback_shouldBeDeniedOutsideForwardDispatch`: Proves direct external `GET /fallback` returns `401` (unauthenticated) / `403` (authenticated).
17. `testCircuitBreakerFallback_shouldReturnRfc9457AndPreserveOriginalForwardUri`: Proves internal Resilience4j `forward:/fallback` returns RFC 9457 `503` preserving `/api/vectors/trigger-fallback` in `instance`.

#### `AdaptiveConcurrencyLimiterTest.java` (3 Tests)
1. `testHealthyUtilizedTraffic_shouldGrowLimitAndIdleTrafficShouldNotInflate`: Verifies app-limited guard and additive increase under utilization.
2. `testLatencyInflation_shouldShrinkLimitAndRecoverWhenLatencyNormalizes`: Verifies multiplicative Gradient2 decrease under RTT inflation and recovery.
3. `testCasAdmission_shouldStrictlyBoundConcurrentSlots`: Proves 50 concurrent Virtual Threads never overshoot the 4-slot CAS ceiling.

#### `GatewayFutureProofingTests.java` (3 Tests)
1. `testEd25519SigningVerificationAlgorithmPinningAndPublicJwksExport`: Verifies native JDK 27 `Ed25519` (`EdDSA`) signing/verification, per-`kid` algorithm pinning (blocking HS256-confusion), 32-byte RFC 8037 OKP public-only JWKS export, and empty JWKS on HS256 services.
2. `testWeightedGcraCost_shouldPassWeightToValkeyAndEnforceWeightedFallbackAndReconciliation`: Verifies 3-arg Valkey Lua weighted calls on `/api/vectors/stream/**`, 2-arg calls on REST, exact weighted fallback math, and `reconcileCost`.
3. `testGatewayMetricsConfig_shouldRegisterAndTrackConcurrencyClientAbortsRateLimitAndPayloadMeters`: Verifies Micrometer meter registration, SSE client-abort protection (`client.aborts` increments without shrinking `streamLimiter`), `413` counters, and Valkey circuit-state gauge transitions (`0.0` → `2.0`).

### `Web_Application_Spring` (`Vector3DControllerTest.java` + `Vector3DServiceTest.java` — 7 Tests)
1. `testAddVectorsEndpoint_withValidSignedInternalAuth_shouldReturn200`: Verifies valid signed `X-Internal-Auth` JWT passes and hydrates `X-Internal-Principal`.
2. `testAddVectorsEndpoint_withoutInternalAuthHeader_shouldReturn403Forbidden`: Missing `X-Internal-Auth` rejected (`403`).
3. `testAddVectorsEndpoint_withOnlyLegacyGatewayValidatedHeader_shouldReturn403Forbidden`: Legacy `X-Gateway-Validated: true` alone rejected (`403`).
4. `testAddVectorsEndpoint_withForgedInternalAuthSignature_shouldReturn401Unauthorized`: Wrong-secret token rejected (`401`).
5. `testAddVectorsEndpoint_withExpiredInternalAuthToken_shouldReturn401Unauthorized`: Expired token rejected (`401`).
6. `testAddVectorsEndpoint_withAlgNoneOrWrongIssuer_shouldReturn401Unauthorized`: `alg=none` and untrusted issuer tokens rejected (`401`).
7. `testAddVectors`: Pure service-layer math unit verification.

---

## 🌩️ Load Testing (`hey` & `k6`)

**1. Quick Socket / Rate-Limit Smoke Tests (`hey`)**
```bash
hey -z 15s -c 5000 http://127.0.0.1:8080/actuator/health
```

**2. Test IP GCRA Rate Limiter on `/api/vectors/ping`**
```bash
hey -n 1000 -c 100 -m GET http://127.0.0.1:8080/api/vectors/ping
```
*(The first 10 requests succeed; the remaining 990 are immediately blocked with HTTP `429` by Valkey GCRA before reaching `vector-service`.)*


**2. End-to-End L7 Proxy, Concurrent Burst & SSE TTFB Benchmark (`k6`)**

`api-gateway/load-tests/gateway-benchmark.js` exercises the full L7 data path (edge JWT → Valkey GCRA `EVALSHA` → `MaxRequestBodySizeFilter` → lock-free `Gradient2` → `SignInternalAuth` → sharded `RestClient` → `vector-service` → PostgreSQL), runs a **true 20-VU concurrent burst** (`shared-iterations`, asserting exact `10 × 200` + `10 × 429`), bounds synthetic user cardinality to `<= 5,000`, tracks **SSE Time-To-First-Byte (`gateway_sse_ttfb_ms`)**, and enforces `p(95)`, `p(99)`, and `p(99.9)` thresholds:

```bash
# Local Docker Compose benchmark (debug concurrency headers enabled in docker-compose.yml):
k6 run -e EXPECT_DEBUG_HEADERS=true api-gateway/load-tests/gateway-benchmark.js

# Staging / Production with real Bearer JWT & SSE TTFB scenario (debug headers off):
k6 run \
  -e GATEWAY_URL=https://api.your-domain.com \
  -e BEARER_TOKEN="eyJhbGciOiJSUzI1NiIs..." \
  -e ENABLE_SSE_SCENARIO=true \
  -e SSE_VUS=50 \
  api-gateway/load-tests/gateway-benchmark.js
```

---

### Run Step 3 Verification Now

```bash
cd api-gateway && ./mvnw clean test
```

---

## ☁️ Google Cloud Platform (GCP) Deployment

> **☁️ Cloud Agnostic Design:** While the deployment guide below features Google Cloud, this ecosystem relies strictly on standard Docker containers and injected environment variables. It deploys identically to **AWS** (App Runner, ECS Fargate, ElastiCache) or **Microsoft Azure** (Container Apps, Azure Cache for Redis) without modifying Java code.

```text
TRAFFIC INBOUND (Global Users • HTTP/3 QUIC)
       │
       ▼
┌────────────────────────────────────────────────────────┐
│     Google Cloud Armor (Layer 3/4/7 DDoS Scrubbing)    │
└────────────────────────────────────────────────────────┘
       │
       ▼
┌────────────────────────────────────────────────────────┐
│    Google Global Cloud Load Balancer (Anycast IP)      │
│    (Terminates TLS / HTTP/3, appends X-Forwarded-For)  │
└────────────────────────────────────────────────────────┘
       │ (Cloud Run --ingress=internal-and-cloud-load-balancing)
       ▼
┌────────────────────────────────────────────────────────┐
│    Cloud Run (api-gateway • Oracle JDK 27 + Leyden AOT)│
│    • Read-Only /app • Non-Root 10001 • ZGC 60% RAM     │
└────────────────────────────────────────────────────────┘
       │                 │ (X-Internal-Auth + X-Serverless-Authorization)
       │ (GCRA Lua)      │ (Sharded HTTP/2 + Post-Quantum X25519MLKEM768)
       ▼                 ▼
┌──────────────┐   ┌─────────────────────────────────────┐
│ Memorystore  │   │        Microservice Cluster         │
│ (Valkey 8)   │   │  (vector-api • --ingress=internal)  │
└──────────────┘   └─────────────────────────────────────┘
```

### Step 1: Create Secrets & Dedicated Service Accounts

```bash
# 1. Store a 256-bit+ signing key (or Ed25519 PEM keys) and Valkey password in Secret Manager
openssl rand -base64 48 | gcloud secrets create internal-auth-secret --data-file=-
openssl rand -base64 32 | gcloud secrets create valkey-password --data-file=-

# 2. Create dedicated runtime service accounts (least privilege)
gcloud iam service-accounts create api-gateway-sa --display-name="API Gateway Runtime SA"
gcloud iam service-accounts create vector-api-sa --display-name="Vector API Runtime SA"

# 3. Grant Secret Manager access
for SA in api-gateway-sa vector-api-sa; do
  gcloud secrets add-iam-policy-binding internal-auth-secret \
    --member="serviceAccount:${SA}@YOUR_PROJECT_ID.iam.gserviceaccount.com" \
    --role="roles/secretmanager.secretAccessor"
done
gcloud secrets add-iam-policy-binding valkey-password \
  --member="serviceAccount:api-gateway-sa@YOUR_PROJECT_ID.iam.gserviceaccount.com" \
  --role="roles/secretmanager.secretAccessor"
```

### Step 2: Deploy `vector-api` Locked to Internal VPC + IAM (`--ingress=internal` + `--no-allow-unauthenticated`)

```bash
cd Web_Application_Spring

gcloud run deploy vector-api \
  --source . \
  --region us-central1 \
  --service-account="vector-api-sa@YOUR_PROJECT_ID.iam.gserviceaccount.com" \
  --ingress=internal \
  --no-allow-unauthenticated \
  --add-cloudsql-instances YOUR_PROJECT_ID:us-central1:vector-db-instance \
  --set-secrets="INTERNAL_AUTH_SECRET=internal-auth-secret:latest" \
  --set-env-vars SPRING_PROFILES_ACTIVE=prod \
  --set-env-vars INTERNAL_AUTH_ISSUER=api-gateway \
  --set-env-vars SPRING_DATASOURCE_URL="jdbc:postgresql://google/vector_db?cloudSqlInstance=YOUR_PROJECT_ID:us-central1:vector-db-instance&socketFactory=com.google.cloud.sql.postgres.SocketFactory" \
  --set-env-vars SPRING_DATASOURCE_USERNAME=postgres \
  --set-env-vars SPRING_DATASOURCE_PASSWORD=your_cloud_password

# Allow ONLY api-gateway-sa to invoke vector-api (defense-in-depth alongside X-Internal-Auth)
gcloud run services add-iam-policy-binding vector-api \
  --region us-central1 \
  --member="serviceAccount:api-gateway-sa@YOUR_PROJECT_ID.iam.gserviceaccount.com" \
  --role="roles/run.invoker"
```

### Step 3: Deploy `api-gateway` Behind Global Cloud LB (`--ingress=internal-and-cloud-load-balancing`)

```bash
cd api-gateway

gcloud run deploy api-gateway \
  --source . \
  --region us-central1 \
  --service-account="api-gateway-sa@YOUR_PROJECT_ID.iam.gserviceaccount.com" \
  --ingress=internal-and-cloud-load-balancing \
  --allow-unauthenticated \
  --network=default \
  --subnet=default \
  --vpc-egress=all-traffic \
  --set-secrets="INTERNAL_AUTH_SECRET=internal-auth-secret:latest,REDIS_PASSWORD=valkey-password:latest" \
  --set-env-vars SPRING_PROFILES_ACTIVE=prod \
  --set-env-vars REDIS_HOST=10.X.X.X \
  --set-env-vars REDIS_PORT=6379 \
  --set-env-vars BACKEND_SERVICE_URL=https://vector-api-xyz.a.run.app \
  --set-env-vars OUTBOUND_AUTH_PROVIDER=gcp-oidc \
  --set-env-vars OUTBOUND_AUTH_GCP_AUDIENCE=https://vector-api-xyz.a.run.app \
  --set-env-vars JWT_ISSUER_URI=https://your-tenant.us.auth0.com/ \
  --set-env-vars JWT_AUDIENCE=https://api.your-domain.com \
  --set-env-vars INTERNAL_AUTH_ISSUER=api-gateway \
  --set-env-vars INTERNAL_AUTH_AUDIENCE=vector-service \
  --set-env-vars INTERNAL_AUTH_TTL_SECONDS=15 \
  --set-env-vars APP_CORS_ALLOWED_ORIGINS="https://your-frontend-domain.com" \
  --set-env-vars ADAPTIVE_CONCURRENCY_EXPOSE_DEBUG_HEADERS=false \
  --set-env-vars SERVER_COMPRESSION_ENABLED=false \
  --set-env-vars OTEL_EXPORTER_OTLP_ENDPOINT=https://your-otel-collector:4318/v1/traces \
  --set-env-vars OTEL_EXPORTER_OTLP_METRICS_ENDPOINT=https://your-otel-collector:4318/v1/metrics \
  --set-env-vars OTEL_TRACING_SAMPLE_RATE=0.1 \
  --set-env-vars OTEL_METRICS_ENABLED=true
```

> **Cloud Run Zero-Trust Boundary:** `api-gateway` strips the end-user `Authorization` and `Cookie` headers once edge JWT validation passes, mints a 15-second bound `X-Internal-Auth` token, and—with `OUTBOUND_AUTH_PROVIDER=gcp-oidc`—attaches a Caffeine-cached GCP OIDC identity token in `X-Serverless-Authorization` so Cloud Run's `--no-allow-unauthenticated` IAM check and `vector-api`'s `GatewaySecurityFilter` both succeed seamlessly.

---

## 📋 Downstream Sync & Maintenance Roadmap

> **Downstream `Web_Application_Spring` (`vector-service`) Sync Checklist:**
> - Update `InternalAuthTokenVerifier` to inspect the JWT `kid` header (dual-key rotation), enforce `aud == "vector-service"`, `htm`, and `htu`, reject trailing dots (`split("\\.", -1)`), and support `EdDSA` (`Ed25519` public keys) before switching `api-gateway` to `INTERNAL_AUTH_ALGORITHM=EdDSA`.
> - Ensure no downstream handler relies on the stripped end-user `Authorization` or `Cookie` headers.
> - On AI SSE endpoints (`/api/vectors/stream/**`), emit `: keepalive\n\n` every 5 seconds during reasoning pauses (for prompt client-abort detection) and support `Last-Event-ID` resumption across Cloud Run's 10s `SIGTERM` window.
> - Keep `vector-service` aligned on patched **Oracle JDK 27 (`>= 27.0.1.1`)** (or **JDK 25 LTS `>= 25.0.5.1`**) and **Spring Boot `4.1.3`** (`Tomcat 11.0.30`).

> **Runtime & Framework Lifecycle Milestones:**
> - **March 2027:** Oracle JDK 27 free NFTC updates end → bump to **Oracle JDK 28**, then lock onto **JDK 29 LTS** in **September 2027** (preserving JEP 516 ZGC AOT object caching & JEP 527 Post-Quantum TLS 1.3).
> - **Q2 2027 (before July 31, 2027):** Spring Boot `4.1.x` reaches OSS EOL → upgrade to **Spring Boot `4.2.x` + Spring Cloud `2026.0.x` (Paddington)**.
> - Pin `Dockerfile` base images by immutable `@sha256:` digest in CI.

---

### Verify Both Services

```bash
cd api-gateway && ./mvnw clean test
cd ../Web_Application_Spring && ./mvnw clean test
cd ../api-gateway && docker build -t api-gateway:jdk27-aot .
```