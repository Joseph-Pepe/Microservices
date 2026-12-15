# Dockerfile: Recipe that tells docker how to build and your shipping box.
# =========================================================
# STAGE 1: BUILD (Official Oracle JDK 27 on Oracle Linux 9)
# =========================================================
FROM container-registry.oracle.com/java/jdk-no-fee-term:27-oraclelinux9 AS builder
WORKDIR /build

COPY mvnw .
COPY .mvn .mvn
COPY pom.xml .
RUN ./mvnw dependency:go-offline -B

COPY src src
RUN ./mvnw clean package -DskipTests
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

# Offline Project Leyden AOT training (lazy Hikari + explicit PostgreSQLDialect avoids needing live DB during docker build)
RUN sh -eu -c ' \
    java -XX:MaxRAMPercentage=60.0 \
         -XX:MaxDirectMemorySize=128m \
         -XX:+UseZGC \
         -XX:+UseCompactObjectHeaders \
         -XX:AOTCacheOutput=application.aot \
         -Dspring.profiles.active=local \
         -Dserver.port=18081 \
         -Dspring.flyway.enabled=false \
         -Dspring.jpa.hibernate.ddl-auto=none \
         -Dspring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect \
         -Dspring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false \
         -Dspring.datasource.hikari.initialization-fail-timeout=-1 \
         -Dmanagement.health.db.enabled=false \
         -Dmanagement.tracing.sampling.probability=0.0 \
         -Dmanagement.otlp.metrics.export.enabled=false \
         org.springframework.boot.loader.launch.JarLauncher & \
    PID=$!; \
    READY=0; \
    for i in $(seq 1 60); do \
      if curl -fsS http://127.0.0.1:18081/actuator/health/readiness >/dev/null 2>&1; then \
        READY=1; \
        break; \
      fi; \
      if ! kill -0 "$PID" 2>/dev/null; then \
        echo "vector-service exited prematurely during Leyden AOT warmup!" >&2; \
        exit 1; \
      fi; \
      sleep 0.5; \
    done; \
    if [ "$READY" -ne 1 ]; then \
      echo "vector-service did not become ready within 30s during Leyden AOT warmup!" >&2; \
      kill -KILL "$PID" 2>/dev/null || true; \
      exit 1; \
    fi; \
    curl -fsS http://127.0.0.1:18081/actuator/health/readiness >/dev/null; \
    curl -sS -o /dev/null http://127.0.0.1:18081/api/vectors/ping; \
    kill -TERM "$PID"; \
    STATUS=0; \
    wait "$PID" || STATUS=$?; \
    if [ "$STATUS" -ne 0 ] && [ "$STATUS" -ne 143 ]; then \
      echo "vector-service exited with unexpected status $STATUS during Leyden AOT training!" >&2; \
      exit "$STATUS"; \
    fi; \
    test -s application.aot \
' && \
    chown -R 0:10001 /app && \
    chmod -R a-w,g+rX /app

USER 10001:10001

EXPOSE 8081

# Safe prod profiling: jcmd 1 JFR.start settings=/app/jfr-safe.jfc duration=60s filename=/tmp/vector-service.jfr
ENTRYPOINT ["java", \
  "-XX:MaxRAMPercentage=60.0", \
  "-XX:MaxDirectMemorySize=128m", \
  "-XX:+UseZGC", \
  "-XX:+UseCompactObjectHeaders", \
  "-XX:AOTCache=application.aot", \
  "-XX:+ExitOnOutOfMemoryError", \
  "org.springframework.boot.loader.launch.JarLauncher"]