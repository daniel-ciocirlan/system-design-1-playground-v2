# Build context is the repo root (see docker-compose.yml) so settings.gradle.kts resolves.
FROM gradle:8.14-jdk21 AS build
WORKDIR /src
COPY settings.gradle.kts build.gradle.kts ./
COPY payment-sim ./payment-sim
COPY src ./src
RUN gradle --no-daemon --console=plain :payment-sim:installDist

FROM eclipse-temurin:21-jre-jammy
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /src/payment-sim/build/install/payment-sim/ ./
EXPOSE 9090
ENTRYPOINT ["./bin/payment-sim"]
