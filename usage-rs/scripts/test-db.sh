#!/usr/bin/env bash
# Throwaway PostgreSQL cluster for the usage-rs database tests (feature `db-tests`).
#
#   scripts/test-db.sh start        create a cluster in a new temp folder on a free local port,
#                                   bound to 127.0.0.1, trust auth; prints two lines:
#                                     USAGE_RS_TEST_DATABASE_URL=postgres://postgres@127.0.0.1:<port>/postgres
#                                     USAGE_RS_TEST_DATABASE_DIR=<folder>
#   scripts/test-db.sh stop <dir>   stop that cluster and delete its folder (only folders this
#                                   script created: they carry a marker file)
#
# Usage:
#   eval "$(scripts/test-db.sh start | grep '^USAGE_RS_TEST_DATABASE_URL=' | sed 's/^/export /')"
#   cargo test --features db-tests
#   scripts/test-db.sh stop "<the folder printed as USAGE_RS_TEST_DATABASE_DIR>"
#
# Environment:
#   PG_BIN        folder with initdb and pg_ctl (PostgreSQL 13 or newer). Unset: taken from PATH.
#                 On a Windows PC with a zip install: PG_BIN="$USERPROFILE/pgsql/bin".
#   TEST_DB_ROOT  parent folder for the cluster (default: the system temp folder).
#
# The cluster is never the real database: it has its own data folder and port, and the script
# refuses port 5432. Never point USAGE_RS_TEST_DATABASE_URL at a database you care about; the
# tests create and drop databases named usage_rs_t_*.
set -euo pipefail

MARKER=usage-rs-test-cluster

bin() {
  if [ -n "${PG_BIN:-}" ]; then
    printf '%s/%s' "$PG_BIN" "$1"
  else
    printf '%s' "$1"
  fi
}

native() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi
}

free_port() {
  local p tries=0
  while [ $tries -lt 200 ]; do
    p=$((20000 + RANDOM % 30000))
    # nothing listens when the connect fails
    if ! (exec 3<>"/dev/tcp/127.0.0.1/$p") 2>/dev/null; then
      printf '%s' "$p"
      return 0
    fi
    tries=$((tries + 1))
  done
  echo "no free port found" >&2
  return 1
}

start() {
  local root dir port
  root="${TEST_DB_ROOT:-${TMPDIR:-/tmp}}"
  dir="$(mktemp -d "$root/usage-rs-pg.XXXXXX")"
  dir="$(native "$dir")"
  : >"$dir/$MARKER"
  mkdir "$dir/data"
  "$(bin initdb)" -D "$dir/data" -U postgres -A trust -E UTF8 --no-sync >"$dir/initdb.log" 2>&1 || {
    echo "initdb failed, see $dir/initdb.log" >&2
    return 1
  }
  port="$(free_port)"
  if [ "$port" = 5432 ]; then
    echo "refusing port 5432" >&2
    return 1
  fi
  # fsync off: the data is thrown away. No unix socket: only 127.0.0.1.
  "$(bin pg_ctl)" -D "$dir/data" -l "$dir/server.log" -w -t 60 \
    -o "-p $port -c listen_addresses=127.0.0.1 -c unix_socket_directories= -c fsync=off -c synchronous_commit=off -c full_page_writes=off -c max_connections=200" \
    start >"$dir/pg_ctl.log" 2>&1 || {
    echo "pg_ctl start failed, see $dir/pg_ctl.log and $dir/server.log" >&2
    return 1
  }
  echo "USAGE_RS_TEST_DATABASE_URL=postgres://postgres@127.0.0.1:$port/postgres"
  echo "USAGE_RS_TEST_DATABASE_DIR=$dir"
}

stop() {
  local dir="${1:-}"
  if [ -z "$dir" ] || [ ! -f "$dir/$MARKER" ]; then
    echo "usage: test-db.sh stop <folder printed by start> (no marker file there)" >&2
    return 1
  fi
  if [ -f "$dir/data/postmaster.pid" ]; then
    "$(bin pg_ctl)" -D "$dir/data" -m immediate -w stop >"$dir/pg_stop.log" 2>&1 || true
  fi
  rm -rf "$dir"
  echo "stopped and removed $dir"
}

case "${1:-}" in
  start) start ;;
  stop) stop "${2:-}" ;;
  *)
    sed -n '2,24p' "$0"
    exit 2
    ;;
esac
