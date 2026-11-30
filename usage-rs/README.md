# usage-rs

Async Rust service (package `netis-usage-rs`) that takes over the Claude usage ingest endpoint and the admin usage-report endpoints from the Java API, producing the same numbers down to the last digit. Design: `docs/superpowers/specs/2026-11-30-rust-usage-service-design.md`.

So far the crate holds the pure foundations: settings (`config`), the values shared with Java (`contract`), exact decimals with Java `BigDecimal` semantics (`dec`), Seoul-time periods and windows (`period`), Java string rules (`jstr`) and log lines (`log`).

## Build and test

The async stack needs GNU `as`/`dlltool` on this PC; see `docs/rust-pilot/build-tools.md`.

```bash
export PATH="$HOME/.cargo/bin:$USERPROFILE/netis-maker/tools/binutils-2.47-winlibs-r2:$PATH"   # Git Bash
cd usage-rs
cargo fmt --check && cargo clippy --all-targets --features test-bins -- -D warnings && cargo clippy --all-targets -- -D warnings && cargo test --locked --features test-bins --no-fail-fast
```

`contract/` holds golden files written and guarded by the Java tests `UsageRsContractTest` and `UsageRsCasesTest`; do not edit them by hand. Regenerate with `./gradlew test --tests '*UsageRs*' -Dcontract.update=true --no-daemon` and rerun the Rust tests.

## Environment

Errors name the variable, never its value; any problem stops the start.

| Name | Required | Default / meaning |
|---|---|---|
| `USAGE_RS_PORT` | no | `8095` |
| `SPRING_DATASOURCE_URL` | no | `contract/values.json` `datasourceDefaults.url`; form `jdbc:postgresql://host[:port]/database[?params]`, one host |
| `SPRING_DATASOURCE_USERNAME` | no | `datasourceDefaults.username` |
| `SPRING_DATASOURCE_PASSWORD` | yes | no default (a password is never compiled in) |
| `WORKER_API_KEY` | yes | taken byte for byte; must equal what the workers send |
| `USAGE_RS_JWKS_URL` | yes | `http://…` of the auth server's public keys (plain HTTP only: `https://` refuses to start, this build has no TLS) |
| `USAGE_RS_ISSUER` | yes | the `iss` value tokens must carry |
| `USAGE_COUNT_FROM` | no | `countFromDefault` (`YYYY-MM-DD`, Seoul midnight); blank = default |

## Database tests

The tests that need PostgreSQL are behind the Cargo feature `db-tests` and read `USAGE_RS_TEST_DATABASE_URL`. With the feature on and the variable missing they **fail** (they never skip). Each test creates its own database `usage_rs_t_*` and applies the real `V42__claude_usage.sql` of the repository.

The throwaway database is started with `scripts/test-db.sh` from Git Bash (the supported route on Windows; there is no PowerShell twin). It creates a cluster with `initdb` in a new temp folder (parent: `TEST_DB_ROOT`, default the system temp folder) on a free local port, bound to 127.0.0.1 with trust authentication, and `stop` deletes it. `PG_BIN` is the folder with `initdb` and `pg_ctl` (PostgreSQL 13 or newer); unset, they are taken from `PATH`. It is never the live database: own data folder, own port.

```bash
export PG_BIN="$USERPROFILE/pgsql/bin"        # e.g. a zip install of PostgreSQL
scripts/test-db.sh start                       # prints USAGE_RS_TEST_DATABASE_URL=... and USAGE_RS_TEST_DATABASE_DIR=...
export USAGE_RS_TEST_DATABASE_URL="<the printed URL>"
cargo test --locked --features test-bins,db-tests --no-fail-fast
scripts/test-db.sh stop "<the printed DIR>"    # stops the server and deletes the folder
```
