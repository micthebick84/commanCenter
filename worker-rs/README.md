# worker-rs

Rust pilot of the NetisMaker worker daemon (analysis, deploy and undeploy tasks). Pure-Rust dependencies; no C compiler is needed on Windows (https uses SChannel). On Linux, native-tls builds `openssl-sys`, which needs the system OpenSSL headers (`libssl-dev`), `pkg-config` and a C toolchain.

## Build and test

```bash
export PATH="$HOME/.cargo/bin:$PATH"   # Git Bash
cd worker-rs
cargo fmt --check && cargo clippy --all-targets --features test-bins -- -D warnings && cargo test --locked --features test-bins
cargo build --release --locked         # target/release/netis-worker-rs(.exe)
```

`contract/` holds golden files shared with the Java side. A Java test owns and guards them; do not edit by hand. `tests/contract_texts.rs` checks that every wording fragment in `contract/deploy-texts.json` appears in `src/**/*.rs` (a short exclusion list covers Java-only code, each with a reason). After a deploy-code change in Java, regenerate with `-Dcontract.update=true` and rerun the Rust tests.

## Environment

| Name | Required | Default / meaning |
|---|---|---|
| `WORKER_ID` | yes | at most 50 characters; unique per process |
| `API_BASE_URL` | yes | must start with `http://` |
| `WORKER_API_KEY` | yes | sent as `X-Worker-API-Key` |
| `WORKER_KINDS` | no | comma list of `ANALYSIS`, `DEPLOY`, `UNDEPLOY`; empty = `ANALYSIS` only (deploying must be configured explicitly) |
| `WORKER_VERSION` | no | `0.1.0`; at most 50 characters |
| `REPOS_DIR` | no | `~/netis-maker/repos` |
| `DEAD_LETTER_DIR` | no | `~/netis-maker/dead-letter` |
| `CLAUDE_CLI` | no | else `claude(.exe)` on `PATH`, then `~/.local/bin` |
| `GITHUB_PAT`, `GITLAB_TOKEN` | no | git credentials |

Deploy settings are read and checked only when `WORKER_KINDS` has `DEPLOY` or `UNDEPLOY` (same names and defaults as the Java worker):

| Name | Default / meaning |
|---|---|
| `DOCKER_BIN` | else `docker(.exe)` on `PATH`, then `~/.local/bin`; none found = fatal |
| `DOCKER_HOST` | inherited by every docker call; a remote daemon (`ssh://`, `tcp://`) skips the local port bind test |
| `WORKTREE_ROOT` | `~/netis-maker/worktrees` |
| `DEPLOY_PUBLIC_HOST` | `localhost` (set it to the remote PC with a remote `DOCKER_HOST`, or a warning is logged) |
| `DEPLOY_PORT_RANGE`, `DEPLOY_DEFAULT_PORT` | `19000-19099`, `8080` |
| `DEPLOY_BUILD_TIMEOUT`, `DEPLOY_DOCKERFILE_TIMEOUT`, `DEPLOY_PREBUILD_TIMEOUT` | `30m`, `10m`, `20m` |
| `DEPLOY_HEALTHCHECK_SECONDS`, `DEPLOY_READINESS_SECONDS`, `DEPLOY_READINESS_PATH` | `15`, `40`, `/` |
| `DEPLOY_PUBLIC_ACCESS_ENABLED`, `DEPLOY_PUBLIC_BASE_DOMAIN`, `DEPLOY_PUBLIC_SLUG_SUFFIX` | public `https://task-<id><suffix>.<domain>` address through Traefik |
| `DEPLOY_PUBLIC_DNS_PROVIDER` | `none`; `cloudflare` needs `CLOUDFLARE_API_TOKEN`, `CLOUDFLARE_ZONE_ID`, `CLOUDFLARE_TUNNEL_ID` and public access with a suffix |
| `DEPLOY_DNS_OWNER_ID` | the DNS records' owner tag; `WORKER_ID` when unset |
| `CLOUDFLARE_API_BASE` | test-only knob (default `https://api.cloudflare.com/client/v4`): the bearer token is sent to whatever it names, so only `https://` or `http://` to a loopback host (`127.0.0.1`, `localhost`, `[::1]`) is accepted; anything else fails startup. Do not set it in production |
| `PREBUILD_JDK8_JAVA_HOME`, `PREBUILD_JDK8_PATH` | the `jdk8-maven` prebuild toolchain |

Startup prints `worker-rs started: id=<id> kinds=<kinds>` (with a remote docker daemon also `배포 docker 데몬: 원격 DOCKER_HOST 사용, publicHost=<host>`, and a warning when that host is a loopback name); a bad setting prints `worker-rs fatal: <reason>` and exits 1.

## Run loop

- Claims carry `kinds=<WORKER_KINDS>`, plus `supports=deployOverrides` when `DEPLOY` is configured. A claim of a kind not configured stops the worker (`worker-rs fatal:`, exit 1); the server's dead-worker recovery requeues it.
- A deploy streams its build log to the API line by line (`seq` from 0) and reports `DEPLOYED` or `DEPLOY_FAILED`; an undeploy reports `PR_CREATED` or `DEPLOY_FAILED`. Heartbeats keep going meanwhile.
- After the startup notice, a worker that takes `DEPLOY` removes override copies (`deploy-override/task-<id>` next to `REPOS_DIR`) left by a process that died mid-deploy, keeping those of tasks the API lists as active; a failed sweep is retried on the next poll and never holds back a claim. A worker without `DEPLOY` never sweeps (it neither asks for the active list nor deletes anything there).
- While a claim is processed, panic lines also mask its secret env values.
