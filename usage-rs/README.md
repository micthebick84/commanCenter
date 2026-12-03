# usage-rs

Async Rust service (package `netis-usage-rs`) that takes over the Claude usage ingest endpoint and the admin usage-report endpoints from the Java API, producing the same numbers down to the last digit. Design: `docs/superpowers/specs/2026-11-30-rust-usage-service-design.md`. Switches, cutover order, rollback and what breaks when it is down: `docs/rust-pilot/README.md` (section "3단계").

Routes: `POST /worker/usage/claude-code-events` (worker key), `GET /api/usage/summary`, `GET /api/usage/summary.csv`, `GET`/`POST /api/usage/subscription-fees` (JWT, admin), and `GET /health`; everything else is 404. The tables belong to the Java Flyway migrations (`V42__claude_usage.sql`); at start the service only checks that they exist. Modules: settings (`config`), values shared with Java (`contract`), exact decimals with Java `BigDecimal` semantics (`dec`), Seoul-time periods and windows (`period`), Java string rules (`jstr`), ingest clean-up (`sanitize`), cost and fee share (`cost`, `fee`), report assembly (`assemble`, `summary`), database (`db`), JWT and worker key checks (`auth`), HTTP (`http`), the accept loop with its connection limits (`serve`, used through `http::serve`), log lines (`log`).

## Build

The async stack needs GNU `as`/`dlltool` on this PC; see `docs/rust-pilot/build-tools.md`. Put the tool folder in front of `PATH` for the cargo call only:

```bash
export PATH="$HOME/.cargo/bin:$USERPROFILE/netis-maker/tools/binutils-2.47-winlibs-r2:$PATH"   # Git Bash
cd usage-rs
cargo build --release --locked      # target/release/netis-usage-rs.exe
```

The GitHub runners already have binutils. `scripts/start-public.ps1` does the same: with `USAGE_RS_ENABLED=true` it builds with that folder in front of `PATH` (a missing folder fails the service with a pointer to the build-tools doc), copies the result to `%USERPROFILE%\netis-maker\run\bin\netis-usage-rs-<sha7>.exe` and runs the copy, so a running exe is never overwritten.

## Run

On the live PC only through the start script (`USAGE_RS_ENABLED=true` in `public.env`, then `scripts\stop-public.ps1 -Only usage-rs` and the scheduled task). The script passes `WORKER_API_KEY` (the value the API sees), `USAGE_RS_JWKS_URL=http://localhost:9000/oauth2/jwks` and `USAGE_RS_ISSUER=<public auth origin>`; the `SPRING_DATASOURCE_*` values, `USAGE_RS_PORT` and `USAGE_COUNT_FROM` are inherited from `public.env` like the API's. It refuses to start the service when `SPRING_DATASOURCE_PASSWORD` is empty. Log: `.run\usage-rs.log`.

Start-up: settings → JWKS URL check → database pool (5) → schema check → listen on `0.0.0.0:<port>` (remote workers post to it) → the ready line `usage-rs started: port=<p>`. A start-up failure logs one `usage-rs fatal: <reason>` line and exits with 1. Both lines follow a time and level prefix. Ctrl-C / terminate lets running requests finish for at most 10 seconds.

Connection limits (constants, `http::ServeLimits::PRODUCTION`; the accept loop is `src/serve.rs`): a request head must arrive in full within 30 seconds of the connection opening or of the previous response, and bytes sent slowly do not extend that, so a keep-alive connection waiting for its next request is closed after about 30 seconds. A connection with no request running and no bytes moving for 60 seconds gets a graceful shutdown, and if it is still silent 60 seconds later it is dropped (socket closed): a client that stops reading its responses loses its connection after about 120 seconds at most. There is no per-client cap: a client that keeps reconnecting (each connection lasts up to 30 seconds), keeps sending requests less than 30 seconds apart, or keeps reading its responses, however slowly, holds its slots meanwhile, so one key-less host on the LAN can fill all 64 (other connections wait in the queue; worker usage ingest is only delayed, not lost — the next round resends from the same file position). Hence the enabling condition: before the firewall is opened, narrow the inbound rule's remote addresses to the remote worker PCs, or add a per-client cap (`docs/rust-pilot/README.md`, 3단계). At most 64 connections are served at once; further ones wait in the operating system's queue until one ends, and the first wait logs `connection limit reached (64) — new connections wait` (once, until a slot is found free again). A failed accept logs a warning and is retried after 100 ms. The 60-second per-request limit (answered with 503) only starts once the head has arrived.

For a hand run elsewhere, use a throwaway database and fake values (never the live database):

```bash
SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:<port>/<db> SPRING_DATASOURCE_USERNAME=postgres \
SPRING_DATASOURCE_PASSWORD=fake-password-123 WORKER_API_KEY=fake-worker-key \
USAGE_RS_JWKS_URL=http://127.0.0.1:9000/oauth2/jwks USAGE_RS_ISSUER=https://auth.example.test \
target/release/netis-usage-rs.exe
```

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

A non-empty `PGOPTIONS` refuses to connect; the other `PG*` variables are overridden by the settings above.

## Test

Without a database (the full check every change runs; `--features test-bins` builds the fake auth server, without it some tests are left out):

```bash
cd usage-rs
cargo fmt --check && cargo clippy --all-targets --features test-bins -- -D warnings && cargo clippy --all-targets -- -D warnings && cargo test --locked --features test-bins --no-fail-fast
```

### With the database

The tests that need PostgreSQL are behind the Cargo feature `db-tests` and read `USAGE_RS_TEST_DATABASE_URL`. With the feature on and the variable missing they **fail** (they never skip). Each test creates its own database `usage_rs_t_*` (and drops it with `DROP DATABASE … WITH (FORCE)`, PostgreSQL 13 or newer), creates the schema `com` and applies the real `V42__claude_usage.sql` of the repository. The code under test connects with an empty password, so the server must use trust authentication for that user.

The throwaway database is started with `scripts/test-db.sh` from Git Bash (the supported route on Windows; there is no PowerShell twin). It creates a cluster with `initdb` in a new temp folder (parent: `TEST_DB_ROOT`, default the system temp folder) on a free local port, bound to 127.0.0.1 with trust authentication, and `stop` deletes it. `PG_BIN` is the folder with `initdb` and `pg_ctl` (PostgreSQL 13 or newer); unset, they are taken from `PATH`. It is never the live database: own data folder, own port.

```bash
export PG_BIN="$USERPROFILE/pgsql/bin"        # e.g. a zip install of PostgreSQL
scripts/test-db.sh start                       # prints USAGE_RS_TEST_DATABASE_URL=... and USAGE_RS_TEST_DATABASE_DIR=...
export USAGE_RS_TEST_DATABASE_URL="<the printed URL>"
cargo test --locked --features test-bins,db-tests --no-fail-fast
scripts/test-db.sh stop "<the printed DIR>"    # stops the server and deletes the folder
```

CI (`Usage RS (cargo test)`, Windows and Ubuntu) runs the same with the DB tests: Ubuntu against a `postgres:16` container with trust authentication, Windows through `scripts/test-db.sh` with the runner's PostgreSQL (`$PGBIN`).

## usage-compare

`usage-compare` (built with the crate, no feature needed; `target/release/usage-compare.exe`) is the gate before the report screens are switched to this service. It requests `GET /api/usage/summary` and `/api/usage/summary.csv` from the Java API and from this service for every day, ISO week and month between `--from` (default: the count-from date) and `--to` (default: today, +09:00) and compares them: finished periods byte for byte (body, status, `Content-Type`, and `Content-Disposition` for the csv); the period in progress without the fields that move with the clock (`feeShare`, `ratio`, `previous.until|cost|feeShare|ratio`). The token is read from an environment variable and never printed. Plain `http://` only (an `https://` base is refused: no TLS in this build).

```bash
export REPORT_ADMIN_TOKEN="<an admin bearer token>"
target/release/usage-compare.exe --java http://<java-host>:8090 --rust http://<rust-host>:8095 --token-env REPORT_ADMIN_TOKEN
```

Exit codes: 0 all equal, 1 differences (period, path, byte offset and an excerpt are printed), 2 usage or transport problem (unreachable, timeout, 5xx, 401/403). `--help` lists the options and the limits (usage events that arrive between the two requests can make recent periods differ).

## Contract files

`contract/` holds golden files written and guarded by the Java tests `UsageRsContractTest` (`values.json` — the price book bound from `application.yml`, the count-from default, length limits, category names, datasource defaults — and the body shapes) and `UsageRsCasesTest` (`contract/cases/*.json` — inputs with the output Java produced). Do not edit them by hand. `values.json` is compiled into the binary (`include_str!` in `src/contract.rs`), so a change only reaches the running service after a rebuild.

`contract/java-sql.json` is the SQL the Java usage classes really execute (`ClaudeCodeUsageEventStore`, `ClaudeUsageReportRepository`, the aggregate query for 0, 1 and 2 thresholds) plus the `UsageSubscriptionFee` table mapping and `UsageSubscriptionFeeRepository` method names. `tests/java_sql.rs` compares it byte for byte with `tests/data/java-sql.reviewed.json`, the copy somebody checked against `src/db.rs`. When Java SQL changes, the Java contract test asks for a regeneration (below); the regenerated file then fails `tests/java_sql.rs` until `src/db.rs` is confirmed (or fixed) to behave the same and `contract/java-sql.json` is copied over `tests/data/java-sql.reviewed.json` (`diff` of the two files is the changed SQL). Both files are LF; `db.rs` changes without Java SQL changes are covered by the Rust and DB tests. The fingerprint is only a backstop for the statements it captures, so a PR that changes Java usage SQL still changes `src/db.rs` in the same PR: SQL added outside these two classes, a newly used inherited method of the fee repository (e.g. `deleteById`) or a branch the capture calls do not reach goes unnoticed, so add such calls to `java_sql_matches_contract` too. The `Usage RS (cargo test)` and `Worker RS (cargo test)` jobs are required checks on `main` (from 2026-12-03).

Regenerate after a Java change (a price change in `application.yml` included) and rerun the Rust tests:

```bash
./gradlew test --tests '*UsageRsContractTest' --tests '*UsageRsCasesTest' -Dcontract.update=true --no-daemon   # repository root
cd usage-rs && cargo test --locked --features test-bins --no-fail-fast
```

After such a change is merged, restart both the API and usage-rs (`scripts\stop-public.ps1 -Only api,usage-rs`, then the scheduled task); the start script rebuilds usage-rs for the new commit.
