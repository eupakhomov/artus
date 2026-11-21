# syntax=docker/dockerfile:1
#
# Artus session image (docs/plan/phase-27-docker-and-aggregate-sessions.md, track A).
# Build from the repository root:   scripts/build-image.sh
#
# Holds the two sidecars at /opt/artus/{sidecar,sidecar-codex} (the launcher paths DockerCommandBuilder maps
# relative provider commands to), Node, git, the Codex CLI and the GitHub CLI. The Claude Code binary comes with
# the Agent SDK (platform package installed by `npm ci` for this image's architecture).
#
# Extend it for a project that needs a toolchain (JDK, Gradle, Python ...):
#     FROM artus-session:latest
#     USER root
#     RUN apt-get update && apt-get install -y --no-install-recommends openjdk-21-jdk-headless && rm -rf /var/lib/apt/lists/*
# and select the new image per session/template or in Settings -> Docker.
# Not baked in yet: Serena / graphify (code intelligence is refused for Docker sessions) and uv.

FROM node:22-bookworm-slim AS build
WORKDIR /build
COPY scripts/gen-provider-capabilities.mjs scripts/
COPY sidecar/package.json sidecar/package-lock.json sidecar/tsconfig.json sidecar/
RUN cd sidecar && npm ci
COPY sidecar/src sidecar/src
RUN cd sidecar && npm run build && npm prune --omit=dev
COPY sidecar-codex/package.json sidecar-codex/package-lock.json sidecar-codex/tsconfig.json sidecar-codex/
RUN cd sidecar-codex && npm ci
COPY sidecar-codex/src sidecar-codex/src
RUN cd sidecar-codex && npm run build && npm prune --omit=dev

FROM node:22-bookworm-slim
ARG ARTUS_VERSION=dev
LABEL org.opencontainers.image.title="artus-session" \
      org.opencontainers.image.version="${ARTUS_VERSION}" \
      artus.protocol="1"
RUN apt-get update \
 && apt-get install -y --no-install-recommends git ca-certificates curl gnupg openssh-client ripgrep jq procps \
 && install -d -m 0755 /etc/apt/keyrings \
 && curl -fsSL https://cli.github.com/packages/githubcli-archive-keyring.gpg -o /etc/apt/keyrings/githubcli.gpg \
 && chmod go+r /etc/apt/keyrings/githubcli.gpg \
 && echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/githubcli.gpg] https://cli.github.com/packages stable main" > /etc/apt/sources.list.d/github-cli.list \
 && apt-get update && apt-get install -y --no-install-recommends gh \
 && rm -rf /var/lib/apt/lists/* \
 && npm install -g @openai/codex \
 && npm cache clean --force
COPY --from=build /build/sidecar /opt/artus/sidecar
COPY --from=build /build/sidecar-codex /opt/artus/sidecar-codex
# The container runs as the host user's uid (docker run --user), which has no passwd entry: git and the CLIs find
# their config through HOME, which the launcher points at the per-session home. A global safe.directory keeps git
# from refusing a bind-mounted worktree.
RUN git config --system --add safe.directory '*'
ENV DISABLE_AUTOUPDATER=1 \
    CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1 \
    NODE_ENV=production
WORKDIR /opt/artus
