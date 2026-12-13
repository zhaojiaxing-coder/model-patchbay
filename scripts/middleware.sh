#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if docker compose version >/dev/null 2>&1; then compose=(docker compose)
else compose=(docker-compose); fi
compose+=(-f docker-compose.middleware.yml)
core=("${POSTGRES_IMAGE:-postgres:16-alpine}" "${RABBITMQ_IMAGE:-rabbitmq:4-management-alpine}")
future=(redis:7-alpine pgvector/pgvector:pg16 otel/opentelemetry-collector-contrib:0.120.0 prom/prometheus:v3.2.1 grafana/tempo:2.7.2 grafana/grafana:11.6.0)

pull_image() {
  local image="$1" registry path="$1"
  docker image inspect "$image" >/dev/null 2>&1 && return 0
  [[ "$image" == */* ]] || path="library/$image"
  if [[ "$path" == *.*/* || "$path" == *:*/* ]]; then docker pull "$image"; return; fi
  for registry in ${DOCKER_MIRRORS:-docker.m.daocloud.io mirror.gcr.io}; do
    if docker pull "${registry%/}/$path"; then
      docker tag "${registry%/}/$path" "$image"
      return
    fi
  done
  docker pull "$image"
}

pull_all() {
  local image pid failed=0
  local pids=()
  for image in "$@"; do
    pull_image "$image" &
    pids+=("$!")
  done
  for pid in "${pids[@]}"; do wait "$pid" || failed=1; done
  return "$failed"
}

case "${1:-up}" in
  pull) pull_all "${core[@]}" "${future[@]}" ;;
  up)
    : "${EVAL_PASSWORD:?set EVAL_PASSWORD}"
    pull_all "${core[@]}"
    "${compose[@]}" up -d --wait --pull never
    ;;
  up-full)
    : "${EVAL_PASSWORD:?set EVAL_PASSWORD}"
    pull_all "${core[@]}" "${future[@]}"
    "${compose[@]}" --profile full up -d --wait --pull never
    ;;
  down|status)
    export EVAL_PASSWORD="${EVAL_PASSWORD:-unused}"
    if [[ "$1" == down ]]; then "${compose[@]}" down; else "${compose[@]}" --profile full ps; fi ;;
  *) echo "usage: $0 [pull|up|up-full|down|status]" >&2; exit 2 ;;
esac
