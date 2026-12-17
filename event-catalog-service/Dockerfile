# ---------------------------------------------------------------------------
# Event catalog service image. Same layered, non-root pattern as api-gateway
# (see the comments in api-gateway/Dockerfile).
#
# Build the jar first:  .\mvnw.cmd -pl event-catalog-service -am package -DskipTests
# ---------------------------------------------------------------------------
FROM eclipse-temurin:25-jre-alpine AS extract
WORKDIR /build
COPY target/event-catalog-service-*.jar app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

FROM eclipse-temurin:25-jre-alpine
RUN addgroup -S spring && adduser -S spring -G spring
USER spring:spring
WORKDIR /app

COPY --from=extract /build/extracted/dependencies/ ./
COPY --from=extract /build/extracted/spring-boot-loader/ ./
COPY --from=extract /build/extracted/snapshot-dependencies/ ./
COPY --from=extract /build/extracted/application/ ./

ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+UseG1GC"
EXPOSE 8081

HEALTHCHECK --interval=15s --timeout=3s --start-period=60s --retries=5 \
  CMD wget -qO- http://localhost:8081/actuator/health/readiness || exit 1

ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
