# syntax=docker/dockerfile:1

# ---- Build stage ----
FROM maven:3.9-eclipse-temurin-25-alpine AS build
WORKDIR /workspace

# Cache dependencies separately from source changes.
COPY pom.xml .
RUN mvn -B -q dependency:go-offline

COPY src ./src
# Database-backed tests run in CI/local `mvnw verify`; the image build only packages the jar.
RUN mvn -B -DskipTests package

# ---- Runtime stage ----
FROM eclipse-temurin:25-jre-alpine

RUN addgroup -S ledger && adduser -S ledger -G ledger
WORKDIR /app

COPY --from=build /workspace/target/payment-ledger.jar /app/app.jar

USER ledger
EXPOSE 8080

ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0"

# Alpine's busybox provides wget, which Compose also uses for the healthcheck.
HEALTHCHECK --interval=10s --timeout=3s --start-period=30s --retries=10 \
    CMD wget -q -O - http://localhost:8080/actuator/health || exit 1

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
