FROM maven:3.9.11-eclipse-temurin-21 AS build

WORKDIR /workspace

COPY pom.xml ./
COPY src src

RUN mvn -B -DskipTests package

FROM eclipse-temurin:21-jre-jammy

WORKDIR /app

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system spring && useradd --system --gid spring spring

COPY --from=build /workspace/target/*.jar /app/app.jar

USER spring

EXPOSE 8080

# Flyway migrations run on startup, so allow a generous start period before failures count.
HEALTHCHECK --interval=30s --timeout=5s --start-period=120s --retries=3 \
    CMD curl -fsS http://127.0.0.1:8080/api/v1/actuator/health || exit 1

# Exit (and let Docker restart the container) instead of limping on after running out of heap.
ENV JAVA_TOOL_OPTIONS="-XX:+ExitOnOutOfMemoryError"

ENTRYPOINT ["java", "-jar", "/app/app.jar"]