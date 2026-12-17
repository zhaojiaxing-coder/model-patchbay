#!/usr/bin/env bash
# No published ports or provider credentials. Only load and drill use a database.
set -euo pipefail
cd "$(dirname "$0")/.."
mode=${1:-}
image=${GO_IMAGE:-golang:1.26-bookworm}
args=(--rm -w /src -v "$PWD/services/gateway/online:/src:ro" -e "GOPROXY=${GOPROXY:-https://proxy.golang.org,direct}")
case "$mode" in
  bench)
    docker run "${args[@]}" "$image" go test -run '^$' -bench . -benchmem -count=1 ./...
    exit ;;
  profile)
    mkdir -p tmp
    out=$(mktemp -d "$PWD/tmp/gateway-profile.XXXXXX")
    echo "Profile directory: $out"
    docker run "${args[@]}" --network none -v "$out:/out" "$image" sh -ec '
      for pkg in routing provider; do
        go test -o "/tmp/$pkg.test" -run "^$" -bench . -benchmem \
          -cpuprofile="/out/$pkg.cpu" -memprofile="/out/$pkg.mem" "./internal/$pkg"
        go tool pprof -top -nodecount=10 "/tmp/$pkg.test" "/out/$pkg.cpu"
        go tool pprof -top -alloc_space -nodecount=10 "/tmp/$pkg.test" "/out/$pkg.mem"
      done'
    exit ;;
  load)
    export GATEWAY_LOAD_REQUESTS=${GATEWAY_LOAD_REQUESTS:-500}
    export GATEWAY_LOAD_CONCURRENCY=${GATEWAY_LOAD_CONCURRENCY:-16}
    args+=(-e GATEWAY_LOAD_REQUESTS -e GATEWAY_LOAD_CONCURRENCY)
    test_flags=(-run '^TestGatewayLoad$') ;;
  drill)
    test_flags=(-race -run '^Test(Drill|Stream|Cancel|Telemetry)') ;;
  *) echo 'usage: gateway-lab.sh bench|profile|load|drill' >&2; exit 2 ;;
esac

net="patchbay-lab-$$-$RANDOM"
docker network create "$net" >/dev/null
db=""
cleanup() {
  if [[ -n ${db:-} ]]; then docker rm -fv "$db" >/dev/null; fi
  docker network rm "$net" >/dev/null
}
trap cleanup EXIT
db=$(docker run -d --network "$net" --network-alias db --tmpfs /var/lib/postgresql/data \
  -e POSTGRES_HOST_AUTH_METHOD=trust "${POSTGRES_IMAGE:-postgres:16-alpine}")
for ((i=0; i<60; i++)); do
  if docker exec "$db" pg_isready -h 127.0.0.1 -U postgres >/dev/null; then break; fi
  if ((i==59)); then echo 'Test database unavailable' >&2; exit 1; fi
  sleep 0.5
done
docker run "${args[@]}" --network "$net" -e GATEWAY_TEST_DATABASE_URL=postgresql://postgres@db/postgres \
  "$image" go test -v -count=1 "${test_flags[@]}" .
