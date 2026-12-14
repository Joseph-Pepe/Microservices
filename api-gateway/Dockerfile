# Dockerfile: Recipe that tells docker how to build and deploy your shipping box.

# =========================================================
# STAGE 1: BUILD (Official Oracle JDK 27 on Oracle Linux 9)
# =========================================================
FROM container-registry.oracle.com/java/jdk-no-fee-term:27-oraclelinux9 AS builder
WORKDIR /build

# Copy Maven and POM first for dependencies
COPY mvnw .
COPY .mvn .mvn
COPY pom.xml .
RUN ./mvnw dependency:go-offline -B

# Copy source code and build the JAR
COPY src src
RUN ./mvnw clean package -DskipTests

# Extract Spring Boot layers (Dependencies, Spring Boot Loader, Application Code)
# This allows Docker to cache your heavy dependencies and only rebuild your actual code!
RUN java -Djarmode=tools -jar target/*.jar extract --layers --launcher --destination extracted

# =========================================================
# STAGE 2: HARDENED RUNTIME (Oracle JDK 27 + Leyden AOT)
# =========================================================
# Pin @sha256:<digest> in CI after verifying java -version >= 27.0.1.1
FROM container-registry.oracle.com/java/jdk-no-fee-term:27-oraclelinux9
WORKDIR /app

COPY --from=builder /build/extracted/dependencies/ ./
COPY --from=builder /build/extracted/spring-boot-loader/ ./
COPY --from=builder /build/extracted/snapshot-dependencies/ ./
COPY --from=builder /build/extracted/application/ ./
COPY --from=builder /build/src/main/resources/jfr-safe.jfc /app/jfr-safe.jfc

# PRE-WARM JVM ARCHIVE (AppCDS): Cuts Cloud Run / AWS cold-start time by ~50% for JDK 21
# RUN java -XX:ArchiveClassesAtExit=application.jsa \
#     -Dspring.profiles.active=local \
#     -Dspring.context.exit=onRefresh \
#     org.springframework.boot.loader.launch.JarLauncher || true

# PROJECT LEYDEN AOT CACHE (JDK 25+ JEP 514 / JDK 26 JEP 516):
# Single-step training + assembly run that pre-links classes & objects for 50%+ faster cold starts
# CRITICAL: Must include -XX:+UseCompactObjectHeaders here so the AOT cache matches the 64-bit runtime layout!

# Single-step Leyden AOT training + assembly with IDENTICAL GC & object header flags as ENTRYPOINT.
# Drives real HTTP traffic so JEP 515 profiles Tomcat, Security, GCRA Filter, Gateway MVC, Jackson, and ProblemDetail.

# Single-step Project Leyden AOT training + assembly with identical GC/header flags as runtime.
# Driving POST /api/vectors/calculateMagnitude with no live upstream triggers forward:/fallback
# so FallbackController, ProblemDetail, and Jackson 3 are profiled without exposing /fallback publicly.

# Single-step Project Leyden AOT training + assembly with IDENTICAL GC/memory/header flags as ENTRYPOINT
RUN sh -eu -c ' \
    java -XX:MaxRAMPercentage=60.0 \
         -XX:MaxDirectMemorySize=128m \
         -XX:+UseZGC \
         -XX:+UseCompactObjectHeaders \
         -XX:AOTCacheOutput=application.aot \
         -Dspring.profiles.active=local \
         -Dserver.port=18080 \
         -Dmanagement.tracing.sampling.probability=0.0 \
         -Dmanagement.otlp.metrics.export.enabled=false \
         org.springframework.boot.loader.launch.JarLauncher & \
    PID=$!; \
    READY=0; \
    for i in $(seq 1 60); do \
      if curl -fsS http://127.0.0.1:18080/actuator/health/readiness >/dev/null 2>&1; then \
        READY=1; \
        break; \
      fi; \
      if ! kill -0 "$PID" 2>/dev/null; then \
        echo "Gateway exited prematurely during Leyden AOT warmup!" >&2; \
        exit 1; \
      fi; \
      sleep 0.5; \
    done; \
    if [ "$READY" -ne 1 ]; then \
      echo "Gateway did not become ready within 30s during Leyden AOT warmup!" >&2; \
      kill -KILL "$PID" 2>/dev/null || true; \
      exit 1; \
    fi; \
    curl -fsS http://127.0.0.1:18080/actuator/health/readiness >/dev/null; \
    curl -sS -o /dev/null http://127.0.0.1:18080/api/vectors/ping; \
    curl -sS -o /dev/null -X POST \
         -H "Authorization: Bearer aot-warmup-token" \
         -H "Content-Type: application/json" \
         -d "{\"x\":1.0,\"y\":2.0,\"z\":3.0}" \
         http://127.0.0.1:18080/api/vectors/calculateMagnitude; \
    kill -TERM "$PID"; \
    STATUS=0; \
    wait "$PID" || STATUS=$?; \
    if [ "$STATUS" -ne 0 ] && [ "$STATUS" -ne 143 ]; then \
      echo "Gateway exited with unexpected status $STATUS during Leyden AOT training!" >&2; \
      exit "$STATUS"; \
    fi; \
    test -s application.aot \
' && \
    chown -R 0:10001 /app && \
    chmod -R a-w,g+rX /app

# Run as unprivileged numeric UID/GID with read-only access to /app
USER 10001:10001

# Expose the port the Gateway runs on
EXPOSE 8080

# Native container healthcheck
# HEALTHCHECK --interval=15s --timeout=3s --start-period=10s --retries=3 \
#   CMD curl -f http://localhost:${PORT:-8080}/actuator/health/readiness || exit 1

# Use Cloud Run / Kubernetes / ECS HTTP readiness probes (/actuator/health/readiness)
# and run the container with a read-only root filesystem (--read-only) + tmpfs /tmp.

# =========================================================
# STAGE 3: Production JVM Flags for Containers (JDK 26)
# =========================================================
# - SharedArchiveFile: Instant class loading via AppCDS
# - ExitOnOutOfMemoryError: Fail fast so Kubernetes/Cloud Run immediately restarts the pod
# - UseZGC: Natively Generational in JDK 24+ (sub-millisecond GC pauses)
# - AOTCache: Loads Project Leyden ahead-of-time class & object cache
# - UseCompactObjectHeaders: Shrink the JVM memory header of every single Java object in RAM from 96–128 bits down to 64 bits. Reduces your gateway's heap footprint by 10% to 20% and improves CPU L1/L2 cache locality by ~8% with zero code changes.

# 1. Use Container memory limits instead of host memory limits.
# 2. Use the modern Spring Boot JarLauncher instead of a fat JAR.
# 3. Generational ZGC reduces CPU overhead and memory footprint by splitting the heap into old/new generations (must manually enable it).
# Safe prod profiling: jcmd 1 JFR.start settings=/app/jfr-safe.jfc duration=60s filename=/tmp/gateway.jfr
ENTRYPOINT ["java", \
  "-XX:MaxRAMPercentage=60.0", \
  "-XX:MaxDirectMemorySize=128m", \
  "-XX:+UseZGC", \
  "-XX:+UseCompactObjectHeaders", \
  "-XX:AOTCache=application.aot", \
  "-XX:+ExitOnOutOfMemoryError", \
  "-Djdk.httpclient.keepalive.timeout=15", \
  "-Djdk.httpclient.connectionPoolSize=512", \
  "org.springframework.boot.loader.launch.JarLauncher"]