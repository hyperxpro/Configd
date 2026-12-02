# The kubernetes-deploy gate's image: the runtime stage of docker/Dockerfile.runtime over jars built on the CI
# runner, so the gate does not download every dependency inside a cacheless docker build. Keep the runtime stage
# below in step with docker/Dockerfile.runtime.
FROM eclipse-temurin:25-jre-noble

RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*

RUN groupadd --system configd && useradd --system --gid configd --no-create-home configd

RUN mkdir -p /data && chown configd:configd /data

COPY libs /app/libs

WORKDIR /app

EXPOSE 8080 9090

USER configd

ENTRYPOINT ["java", "--enable-preview", \
    "-XX:+UseZGC", \
    "-XX:MaxRAMPercentage=50.0", \
    "-XX:+ExitOnOutOfMemoryError", \
    "-Djava.security.egd=file:/dev/urandom", \
    "-cp", "libs/*", \
    "io.configd.server.ConfigdServer"]
