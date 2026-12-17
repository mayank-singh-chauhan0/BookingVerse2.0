# ---------------------------------------------------------------------------
# API Gateway image
#
# Build the jar first on your machine:   .\mvnw.cmd -pl api-gateway -am package -DskipTests
# Then Docker Compose builds this image:  scripts\dev.ps1 app-up
#
# Two stages:
#  1. "extract": unpack the fat jar into layers (dependencies change rarely,
#     our own code changes often). Docker caches each layer separately, so a
#     code change only rebuilds the small top layer, not 80 MB of libraries.
#  2. "runtime": a small JRE-only image, running as a non-root user.
# ---------------------------------------------------------------------------
FROM eclipse-temurin:25-jre-alpine AS extract
WORKDIR /build
COPY target/api-gateway-*.jar app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

FROM eclipse-temurin:25-jre-alpine
RUN addgroup -S spring && adduser -S spring -G spring
USER spring:spring
WORKDIR /app

COPY --from=extract /build/extracted/dependencies/ ./
COPY --from=extract /build/extracted/spring-boot-loader/ ./
COPY --from=extract /build/extracted/snapshot-dependencies/ ./
COPY --from=extract /build/extracted/application/ ./

# MaxRAMPercentage: use up to 75% of the container's memory limit for the heap.
# UseG1GC: say it out loud. In a container with less than 1792 MB (or a single CPU)
# the JVM silently picks SerialGC, which collects garbage with ONE thread while every
# other thread waits. Under load the gateway stood still 17 s of every minute (Stage 8).
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+UseG1GC"
EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=3s --start-period=40s --retries=5 \
  CMD wget -qO- http://localhost:8080/actuator/health/readiness || exit 1

ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
