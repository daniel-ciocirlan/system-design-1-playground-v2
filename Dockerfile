# Build stage: uses the Gradle image so the host needs nothing but Docker.
FROM gradle:8.14-jdk21 AS build
WORKDIR /src
# why: copying build files first lets Docker cache the dependency download layer
# across source-only changes.
COPY settings.gradle.kts build.gradle.kts ./
COPY payment-sim/build.gradle.kts ./payment-sim/build.gradle.kts
RUN gradle --no-daemon --console=plain dependencies --configuration runtimeClasspath > /dev/null || true
COPY src ./src
COPY payment-sim ./payment-sim
RUN gradle --no-daemon --console=plain :installDist

# Runtime stage: plain JRE plus curl for the compose healthcheck.
FROM eclipse-temurin:21-jre-jammy
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /src/build/install/ticketing/ ./
EXPOSE 8080
ENTRYPOINT ["./bin/ticketing"]
