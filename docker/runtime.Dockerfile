# Runtime image for harness builds and agent sessions (Dockerization plan,
# sections 3.2-3.7).
#
#   docker build -f docker/runtime.Dockerfile -t lltas-runtime:0.3 docker
#
# Every JDK a build may need, at fixed paths, so toolchains never come from
# the host or from a download. The base images are pinned by multi-arch
# digest (arm64 and amd64); the tag in each comment is what the digest was
# taken from. The pipeline reads the labels below at startup instead of
# hard-coding this layout, and records the image ID with every run.
#
# Build containers run Gradle; agent containers run OpenCode, whose tools
# (shell, edit, ...) execute inside the container. Neither gets its own copy
# of the Checker Framework: builds mount the vendored one read-only at its
# host path and agents at /opt/checker-framework, so every backend and the
# agents' helpers use the same jars.

# eclipse-temurin:8-jdk-noble   (jdk8u512-b09)
FROM eclipse-temurin@sha256:b8a2bc97792c866eb8c96981fbc18eb4d141df8a27cfc28f825b2372fcea6359 AS jdk8
# eclipse-temurin:11-jdk-noble  (jdk-11.0.33+10)
FROM eclipse-temurin@sha256:72700e0ae26cbf3d60b6e4e34a7e14cc8fe006d1fc4a7019afc0623a5264a32d AS jdk11
# eclipse-temurin:17-jdk-noble  (jdk-17.0.21+9)
FROM eclipse-temurin@sha256:bdd7eeee8f2259194d39a9525f09abfddcb97a7bdc6fcd97de6f83652e80f772 AS jdk17
# eclipse-temurin:25-jdk-noble  (jdk-25.0.5.1+2)
FROM eclipse-temurin@sha256:4ddc1a8bdaf283421df5487411aff10b797ccf1e06a339041005114c8f489b5c AS jdk25

# eclipse-temurin:21-jdk-noble  (jdk-21.0.13+9): the default Gradle runtime.
FROM eclipse-temurin@sha256:a09e64f4976df9c4f2029c6abe64fc26f069a342ec9a7f147dce7b1933ebda16

# Tools build scripts shell out to, as they would on a developer machine:
# git during configuration (JSqlParser's `git describe`), and curl plus the
# common archive formats for scripts that fetch and unpack a toolchain
# (Agrona's native library bootstraps Zig from a .tar.xz).
# ripgrep backs OpenCode's search tools; tinyproxy is the agent egress proxy.
RUN apt-get update \
 && apt-get install -y --no-install-recommends \
      git curl ca-certificates xz-utils bzip2 zstd unzip zip \
      ripgrep tinyproxy \
 && rm -rf /var/lib/apt/lists/*

# OpenCode, pinned by version and per-architecture SHA-256 (release
# SHA256SUMS). It must match the host's OpenCode: each agent database is
# seeded from the host's global one (schema, migrations, credentials), and
# the pipeline refuses to start on a mismatch.
ARG OPENCODE_VERSION=2.3.2
ARG OPENCODE_SHA256_ARM64=9d10185acdb72336e086e699ca363a6065f410fd3c1caed0dc8046e95ac06ccb
ARG OPENCODE_SHA256_AMD64=563b5d663637226b6e3bb4bb6803281bc39b0d2cd88db06d674b6420aab009b0
ARG TARGETARCH
RUN set -eu; \
    case "$TARGETARCH" in \
      arm64) asset=opencode-linux-arm64.tar.gz; sha="$OPENCODE_SHA256_ARM64" ;; \
      amd64) asset=opencode-linux-x64.tar.gz;   sha="$OPENCODE_SHA256_AMD64" ;; \
      *) echo "unsupported architecture: $TARGETARCH" >&2; exit 1 ;; \
    esac; \
    curl -fsSL -o /tmp/opencode.tar.gz \
      "https://github.com/anomalyco/opencode/releases/download/v${OPENCODE_VERSION}/${asset}"; \
    echo "$sha  /tmp/opencode.tar.gz" | sha256sum -c -; \
    tar -xzf /tmp/opencode.tar.gz -C /usr/local/bin opencode; \
    chmod 755 /usr/local/bin/opencode; \
    rm /tmp/opencode.tar.gz; \
    opencode --version | grep -qx "opencode v${OPENCODE_VERSION}"

# The model catalog OpenCode otherwise downloads at every start. Fetched once
# here, so agents need no network beyond the LLM provider and every session
# of an image sees the same catalog; the image ID records which one.
ARG OPENCODE_MODELS_URL=https://models.opencode.ai/experimental/v2.0/api.json
RUN mkdir -p /opt/opencode \
 && curl -fsSL -o /opt/opencode/models.json "$OPENCODE_MODELS_URL" \
 && sha256sum /opt/opencode/models.json > /opt/opencode/models.json.sha256

# Agent configuration, root-owned so the agent cannot change it: web tools
# are denied (the second layer behind the egress proxy). OpenCode merges this
# file after any global config the agent could write, and the last matching
# permission rule wins.
COPY agent/opencode.json /etc/lltas/opencode.json
COPY agent/tinyproxy.conf /etc/lltas/tinyproxy.conf
COPY agent/lltas-egress-proxy /usr/local/bin/lltas-egress-proxy
RUN chmod 644 /etc/lltas/opencode.json /etc/lltas/tinyproxy.conf \
 && chmod 755 /usr/local/bin/lltas-egress-proxy

COPY --from=jdk8  /opt/java/openjdk /opt/java/8
COPY --from=jdk11 /opt/java/openjdk /opt/java/11
COPY --from=jdk17 /opt/java/openjdk /opt/java/17
COPY --from=jdk25 /opt/java/openjdk /opt/java/25
RUN mv /opt/java/openjdk /opt/java/21

# Worktrees and the Git mirror are bind-mounted and may be owned by another
# uid; git refuses such repositories without this.
RUN git config --system safe.directory '*'

# Non-root user. The base image's `ubuntu` user holds uid 1000. The Gradle
# home is created here, owned by the user, so the named volume mounted over
# it starts with that ownership.
RUN userdel --remove ubuntu 2>/dev/null || true \
 && useradd --create-home --uid 1000 --home-dir /home/lltas --shell /bin/bash lltas \
 && mkdir -p /gradle-home \
 && chown lltas:lltas /gradle-home

# On a native Linux engine, containers run as the host user, whose uid is not
# the one above. Both directories must be writable for any uid; the sticky bit
# keeps users from removing each other's files. A new Gradle home volume starts
# with this directory's mode.
RUN chmod 1777 /home/lltas /gradle-home

# Python runs the checker output filter in agent containers
# (redact-checker-output.py). A layer of its own, after the model catalog, so
# adding it did not fetch a newer catalog.
RUN apt-get update \
 && apt-get install -y --no-install-recommends python3-minimal \
 && rm -rf /var/lib/apt/lists/* \
 && python3 -I -c 'import argparse, re, sys'

ENV JAVA_HOME=/opt/java/21 \
    PATH=/opt/java/21/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    GRADLE_USER_HOME=/gradle-home \
    HOME=/home/lltas \
    LANG=C.UTF-8 \
    OPENCODE_CONFIG=/etc/lltas/opencode.json \
    OPENCODE_MODELS_PATH=/opt/opencode/models.json \
    OPENCODE_DISABLE_MODELS_FETCH=true \
    OPENCODE_DISABLE_AUTOUPDATE=true

LABEL lltas.jdks="8,11,17,21,25" \
      lltas.jdk_root="/opt/java" \
      lltas.gradle_home="/gradle-home" \
      lltas.home="/home/lltas" \
      lltas.opencode="${OPENCODE_VERSION}"

USER lltas
WORKDIR /home/lltas
