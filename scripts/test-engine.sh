#!/usr/bin/env bash
# A separate, rootless Docker engine for the tests that start containers themselves (Testcontainers) inside a Docker session.
# Sessions never get the host's Docker socket (root on the host); they get this engine instead, reachable only over a private
# network (nothing is published to the host). See docs/DEPLOY.md §8g.
#
#   scripts/test-engine.sh start|stop|status|clean|settings
#
# `settings` prints what to put into Settings -> Docker (network, env overrides, gradle cache mount).
set -euo pipefail
NAME="${ARTUS_TC_ENGINE_NAME:-artus-tc-engine}"
NET="${ARTUS_TC_NETWORK:-artus-tc}"
VOLUME="${ARTUS_TC_VOLUME:-artus-tc-engine-data}"   # keeps pulled images between restarts
IMAGE="${ARTUS_TC_ENGINE_IMAGE:-docker:29-dind-rootless}"
MEMORY="${ARTUS_TC_ENGINE_MEMORY:-}"                # e.g. 6g; empty = unlimited
engine() { docker exec "$NAME" docker -H tcp://127.0.0.1:2375 "$@"; }
case "${1:-status}" in
  start)
    docker network inspect "$NET" >/dev/null 2>&1 || docker network create "$NET" >/dev/null
    docker volume inspect "$VOLUME" >/dev/null 2>&1 || docker volume create "$VOLUME" >/dev/null
    if docker ps -a --format '{{.Names}}' | grep -qx "$NAME"; then docker start "$NAME" >/dev/null
    else
      # --privileged is what the rootless dind image needs; the daemon inside runs as an unprivileged user. No -p: not reachable from the host.
      docker run -d --name "$NAME" --hostname "$NAME" --privileged --network "$NET" --restart unless-stopped \
        ${MEMORY:+--memory "$MEMORY"} -e DOCKER_TLS_CERTDIR= -v "$VOLUME":/home/rootless/.local/share/docker "$IMAGE" >/dev/null
    fi
    for _ in $(seq 1 60); do engine info >/dev/null 2>&1 && break; sleep 2; done
    engine info >/dev/null 2>&1 || { echo "engine did not come up: docker logs $NAME" >&2; exit 1; }
    echo "test engine '$NAME' is up on network '$NET' ($(engine version --format '{{.Server.Version}}'))" ;;
  stop)   docker stop "$NAME" >/dev/null && echo "stopped $NAME" ;;
  status) if engine info >/dev/null 2>&1; then echo "up: $(engine version --format '{{.Server.Version}}'), containers running inside: $(engine ps -q | wc -l | tr -d ' ')"; else echo "not running"; fi ;;
  clean)  engine ps -aq | xargs -r docker exec "$NAME" docker -H tcp://127.0.0.1:2375 rm -f >/dev/null; engine system prune -af >/dev/null; echo "removed leftover test containers and unused images" ;;
  settings) cat <<TXT
Settings -> Docker:
  Network:            $NET
  Env overrides:      DOCKER_HOST=tcp://$NAME:2375
                      TESTCONTAINERS_HOST_OVERRIDE=$NAME
                      TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/run/user/1000/docker.sock
  (optional, a shared Gradle cache that is NOT your ~/.gradle:)
  Extra mounts:       \$HOME/agentic-gradle-cache:/gradle-cache:rw
  Env overrides:      GRADLE_USER_HOME=/gradle-cache
TXT
  ;;
  *) echo "usage: $0 start|stop|status|clean|settings" >&2; exit 2 ;;
esac
