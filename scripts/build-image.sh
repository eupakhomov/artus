#!/usr/bin/env bash
# Builds the Artus session image used by Docker sessions (docs/plan/phase-27-docker-and-aggregate-sessions.md).
#   scripts/build-image.sh [tag]        default tag: artus-session:latest
set -euo pipefail
cd "$(dirname "$0")/.."
TAG="${1:-artus-session:latest}"
VERSION="$(sed -n 's:.*<version>\(.*\)</version>.*:\1:p' pom.xml | sed -n 2p)"
exec docker build -f docker/Dockerfile --build-arg "ARTUS_VERSION=${VERSION:-dev}" -t "$TAG" .
