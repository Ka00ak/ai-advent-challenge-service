# syntax=docker/dockerfile:1

FROM eclipse-temurin:17-jdk AS build

RUN apt-get update \
    && apt-get install -y --no-install-recommends libatomic1 \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /src

COPY . .

RUN chmod +x gradlew \
    && ./gradlew :server:installDist :observer:installDist :composeApp:wasmJsBrowserDistribution --no-daemon

FROM eclipse-temurin:17-jre

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --create-home --uid 10001 appuser \
    && mkdir -p /data /observer-state \
    && chown appuser:appuser /data /observer-state

WORKDIR /app

COPY --from=build /src/server/build/install/server /app/server
COPY --from=build /src/observer/build/install/observer /app/observer
COPY --from=build /src/composeApp/build/dist/wasmJs/productionExecutable /app/web

ENV PORT=8081 \
    WEB_DIR=/app/web

EXPOSE 8081
USER appuser

CMD ["/app/server/bin/server"]
