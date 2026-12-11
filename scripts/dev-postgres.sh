#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PGBIN="${PGBIN:-/opt/homebrew/opt/postgresql@16/bin}"
DATA="${PGDATA:-$ROOT/.pgdata}"
PORT="${PGPORT:-55432}"
DB="${PGDATABASE:-model_patchbay}"
USER_NAME="${PGUSER:-$USER}"

start() {
  if [ ! -d "$DATA" ]; then
    "$PGBIN/initdb" -D "$DATA" -U "$USER_NAME" --auth=trust --encoding=UTF8 --locale=C
  fi
  "$PGBIN/pg_ctl" -D "$DATA" -o "-p $PORT -k /tmp" -l "$DATA/postgres.log" start || true
  "$PGBIN/createdb" -h 127.0.0.1 -p "$PORT" -U "$USER_NAME" "$DB" 2>/dev/null || true
  echo "PostgreSQL: postgresql://$USER_NAME@127.0.0.1:$PORT/$DB"
}

stop() {
  "$PGBIN/pg_ctl" -D "$DATA" stop || true
}

status() {
  "$PGBIN/pg_ctl" -D "$DATA" status || true
}

case "${1:-}" in
  start) start ;;
  stop) stop ;;
  status) status ;;
  *) echo "usage: $0 {start|stop|status}"; exit 1 ;;
esac
