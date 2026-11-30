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
# The cluster is never the real database: it has its own data folder, and its port is picked
# at random from 20000-49999 among ports nothing on 127.0.0.1 answers on (so never 5432 or any
# other running server's port). Never point USAGE_RS_TEST_DATABASE_URL at a database you care about; the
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

# Stops a postmaster that may be running in $1/data. Fails (non-zero) when it may still run.
stop_server() {
  local dir="$1"
  [ -f "$dir/data/postmaster.pid" ] || return 0
  if "$(bin pg_ctl)" -D "$dir/data" -m immediate -w stop >"$dir/pg_stop.log" 2>&1; then
    return 0
  fi
  # exit status 3 of `pg_ctl status` = not running (a stale pid file)
  local status=0
  "$(bin pg_ctl)" -D "$dir/data" status >/dev/null 2>&1 || status=$?
  [ "$status" = 3 ]
}

# Deletes a cluster folder: data first, the marker last, so an interrupted removal can be repeated.
remove_dir() {
  local dir="$1"
  rm -rf "$dir/data"
  if [ -e "$dir/data" ]; then
    echo "could not delete $dir/data; the server may still hold files" >&2
    return 1
  fi
  find "$dir" -mindepth 1 ! -name "$MARKER" -delete 2>/dev/null || true
  rm -f "$dir/$MARKER"
  rmdir "$dir" 2>/dev/null || true
  if [ -e "$dir" ]; then
    echo "could not delete $dir" >&2
    return 1
  fi
}

start() {
  local root dir port
  root="${TEST_DB_ROOT:-${TMPDIR:-/tmp}}"
  dir="$(mktemp -d "$root/usage-rs-pg.XXXXXX")"
  dir="$(native "$dir")"
  : >"$dir/$MARKER"
  # any failure below leaves neither a postmaster nor the folder
  STARTED_DIR="$dir"
  trap 'stop_server "$STARTED_DIR" && remove_dir "$STARTED_DIR"; trap - EXIT' EXIT
  mkdir "$dir/data"
  "$(bin initdb)" -D "$dir/data" -U postgres -A trust -E UTF8 --no-sync >"$dir/initdb.log" 2>&1 || {
    echo "initdb failed (is PG_BIN right?)" >&2
    return 1
  }
  # a port nothing listens on (never the live database's)
  port="$(free_port)"
  # fsync off: the data is thrown away. No unix socket: only 127.0.0.1.
  "$(bin pg_ctl)" -D "$dir/data" -l "$dir/server.log" -w -t 60 \
    -o "-p $port -c listen_addresses=127.0.0.1 -c unix_socket_directories= -c fsync=off -c synchronous_commit=off -c full_page_writes=off -c max_connections=200" \
    start >"$dir/pg_ctl.log" 2>&1 || {
    echo "pg_ctl start failed" >&2
    return 1
  }
  trap - EXIT
  echo "USAGE_RS_TEST_DATABASE_URL=postgres://postgres@127.0.0.1:$port/postgres"
  echo "USAGE_RS_TEST_DATABASE_DIR=$dir"
}

stop() {
  local dir="${1:-}"
  if [ -z "$dir" ] || [ ! -f "$dir/$MARKER" ]; then
    echo "usage: test-db.sh stop <folder printed by start> (no marker file there)" >&2
    return 1
  fi
  if ! stop_server "$dir"; then
    echo "pg_ctl stop failed; the server may still run. Nothing was deleted (see $dir/pg_stop.log)" >&2
    return 1
  fi
  remove_dir "$dir"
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
