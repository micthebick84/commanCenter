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
| `USAGE_RS_JWKS_URL` | yes | `http(s)://…` of the auth server's public keys |
| `USAGE_RS_ISSUER` | yes | the `iss` value tokens must carry |
| `USAGE_COUNT_FROM` | no | `countFromDefault` (`YYYY-MM-DD`, Seoul midnight); blank = default |
