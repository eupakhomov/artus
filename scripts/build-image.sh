#!/usr/bin/env bash
# Builds the Artus session image used by Docker sessions (docs/plan/phase-27-docker-and-aggregate-sessions.md).
#   scripts/build-image.sh [tag] [dockerfile]   default tag: artus-session:latest, default file: docker/Dockerfile
#   scripts/build-image.sh artus-session-jvm:latest docker/Dockerfile.jvm   # + JDK 25 and Maven (build the base image first)
set -euo pipefail
cd "$(dirname "$0")/.."
TAG="${1:-artus-session:latest}"
DOCKERFILE="${2:-docker/Dockerfile}"
VERSION="$(sed -n 's:.*<version>\(.*\)</version>.*:\1:p' pom.xml | sed -n 2p)"
exec docker build -f "$DOCKERFILE" --build-arg "ARTUS_VERSION=${VERSION:-dev}" -t "$TAG" .
