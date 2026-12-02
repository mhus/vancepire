# syntax=docker/dockerfile:1.7
#
# The Vancepire runner: the process a tenant's commands and files live in, outside
# the brain. One per tenant, one volume, no brain secrets, no TLS of its own (the
# brain's age envelope and token authenticate the caller).
#
# Build from the repository root, after `mvn install`:
#
#   docker build -f server/vancepire-runner/Dockerfile -t vancepire-runner .
#
# What is in here is what a tenant's commands can use: git, python3 with pip,
# node/npm, bubblewrap (for an exec wrapper), tar/zip/unzip, and ffmpeg for the
# audio tools. The runner reports which of them run (info -> capabilities).
#
# Default: no exec wrapper, and VANCE_RUNNER_ALLOW_UNSANDBOXED_EXEC=true - docker's
# seccomp profile blocks the user namespaces bwrap needs, so for a local instance
# the container itself is the boundary. Without that variable the runner refuses
# commands when no wrapper (VANCE_RUNNER_EXEC_WRAPPER) is configured.
FROM node:20-bookworm-slim AS node

FROM eclipse-temurin:25-jdk-noble

RUN apt-get update \
 && apt-get install -y --no-install-recommends \
        bubblewrap \
        curl \
        ffmpeg \
        findutils \
        git \
        python3 \
        python3-pip \
        python3-venv \
        tar \
        unzip \
        zip \
 && rm -rf /var/lib/apt/lists/*

# Node 20: Ubuntu's own package is two majors behind.
COPY --from=node /usr/local/bin/node /usr/local/bin/node
COPY --from=node /usr/local/lib/node_modules /usr/local/lib/node_modules
RUN ln -s ../lib/node_modules/npm/bin/npm-cli.js /usr/local/bin/npm \
 && ln -s ../lib/node_modules/npm/bin/npx-cli.js /usr/local/bin/npx

RUN groupadd --system --gid 1600 runner \
 && useradd --system --uid 1600 --gid 1600 --home-dir /app --shell /bin/bash runner \
 && mkdir -p /app/data \
 && chown -R runner:runner /app

WORKDIR /app

COPY --chown=runner:runner server/vancepire-runner/target/vancepire-runner-*-exec.jar /app/vancepire-runner.jar

# VANCE_EXEC_ENV: the marker the agent's manuals read inside a command (container
# vs. workstation). Nothing else of this environment reaches a command.
ENV LANG=C.UTF-8 \
    VANCE_EXEC_ENV=container \
    VANCE_RUNNER_ALLOW_UNSANDBOXED_EXEC=true \
    VANCE_RUNNER_PORT=9840 \
    VANCE_RUNNER_DATA_DIR=/app/data \
    XDG_CACHE_HOME=/app/data/.cache

USER runner

EXPOSE 9840

VOLUME ["/app/data"]

# Reads /v1/health ("ok"); nothing about the runner leaves unencrypted.
HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --retries=5 \
  CMD curl --fail --silent http://localhost:9840/v1/health || exit 1

ENTRYPOINT ["/bin/sh", "-c", "exec java ${JAVA_OPTS:--XX:+UseG1GC -XX:MaxRAMPercentage=60.0} -Dstdout.encoding=UTF-8 -Dfile.encoding=UTF-8 -jar /app/vancepire-runner.jar"]
