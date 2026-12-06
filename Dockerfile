# WiseNquire backend: container image for the SaaS deployment (plan Phase 0, D10).
# The live Tomcat WAR (wiseNquire_saas_live) is NOT built from this file.
#
# Build (from wse_leads_saas_backend/):
#   mvn -B clean package -Psaas-jar -Dmaven.compiler.release=17   -> target/wisenquire-saas.jar
#   docker build -t wisenquire-backend:dev .
# Run, migrate and probes: see docker/README.md. CI builds and publishes it (backend-ci.yml, job "image").

# Stage 1: split the Spring Boot JAR into its layers (dependencies change rarely, the application on every release).
# Each layer becomes its own image layer, so a new release adds a few MB instead of the whole ~95 MB JAR.
FROM eclipse-temurin:17-jre-jammy AS layers
WORKDIR /layers
COPY target/wisenquire-saas.jar app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

FROM eclipse-temurin:17-jre-jammy

# R20 / D15: the code stores and compares Asia/Dubai wall-clock times (the internal storage clock; tenants see their
# own company timezone, India by default). The container default (UTC) would silently shift every LocalDateTime.now().
ENV TZ=Asia/Dubai

# Non-root user. /app is writable for the local WhatsApp media cache
# (relative dir "whatsapp-media-cache") until S13 moves media to object storage.
RUN groupadd --system app \
 && useradd --system --gid app --home-dir /app --shell /usr/sbin/nologin app \
 && mkdir -p /app/whatsapp-media-cache \
 && chown -R app:app /app

WORKDIR /app
# Least to most often changed: an unchanged dependency layer is reused by Docker, the registry and every pull.
COPY --from=layers --chown=app:app /layers/extracted/dependencies/ ./
COPY --from=layers --chown=app:app /layers/extracted/spring-boot-loader/ ./
COPY --from=layers --chown=app:app /layers/extracted/snapshot-dependencies/ ./
COPY --from=layers --chown=app:app /layers/extracted/application/ ./
# Flyway pre-deploy step: `docker run --rm --env-file prod.env --entrypoint migrate <image>`.
COPY --chmod=755 docker/migrate.sh /usr/local/bin/migrate
USER app

# - user.timezone: belt and braces with TZ above (R20).
# - DB_CONNECTION_TIME_ZONE / DB_FORCE_SESSION_TIME_ZONE: the MySQL session and the driver use the same server clock,
#   so NOW(), java.sql.Timestamp and LocalDateTime agree (docs/runbooks/database-clock.md).
# - Flyway is a separate pre-deploy step (migrate, com.leads.tools.MigrateMain), not run by app containers.
# - Management port 9090: health + Prometheus for the internal network only. Never publish it.
# - Log lines carry the tenant MDC (orgId, userId, traceId).
# - APP_SAFETY_STRICT=true: refuse to start with staging-only settings (Turnstile test key, MX check off, default
#   verify token, no platform key). Local staging and CI set it to false (they use test keys on purpose).
ENV JAVA_TOOL_OPTIONS="-Duser.timezone=Asia/Dubai -XX:MaxRAMPercentage=75" \
    SPRING_PROFILES_ACTIVE=prod \
    APP_SAFETY_STRICT=true \
    SPRING_FLYWAY_ENABLED=false \
    MANAGEMENT_SERVER_PORT=9090 \
    DB_CONNECTION_TIME_ZONE=+04:00 \
    DB_FORCE_SESSION_TIME_ZONE=true \
    MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=health,prometheus \
    LOGGING_PATTERN_LEVEL="%5p [org=%X{orgId:-} user=%X{userId:-} trace=%X{traceId:-}]"

# 8081 = API (context path /api/v1); 9090 = management (internal only).
EXPOSE 8081 9090

# For plain `docker run`; compose and orchestrators use their own probes (readiness on 9090).
HEALTHCHECK --interval=15s --timeout=5s --start-period=90s --retries=4 \
  CMD curl -fsS http://127.0.0.1:9090/actuator/health/liveness || exit 1

ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
