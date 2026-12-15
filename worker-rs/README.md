# worker-rs

Rust pilot of the NetisMaker worker daemon (analysis, deploy, undeploy and task-close tasks). Pure-Rust dependencies; no C compiler is needed on Windows (https uses SChannel). On Linux, native-tls builds `openssl-sys`, which needs the system OpenSSL headers (`libssl-dev`), `pkg-config` and a C toolchain.

## Build and test

```bash
export PATH="$HOME/.cargo/bin:$PATH"   # Git Bash
cd worker-rs
cargo fmt --check && cargo clippy --all-targets --features test-bins -- -D warnings && cargo test --locked --features test-bins
cargo build --release --locked         # target/release/netis-worker-rs(.exe)
```

`contract/` holds golden files shared with the Java side. A Java test owns and guards them; do not edit by hand. `tests/contract_texts.rs` checks that every wording fragment in `contract/deploy-texts.json` appears in `src/**/*.rs` (a short exclusion list covers Java-only code, each with a reason). After a deploy-code change in Java, regenerate with `-Dcontract.update=true` and rerun the Rust tests.

The close step has its own golden files (`claim-close*.json`, `close-*.json`, `result-close*.json`, `close-texts.json`, `cases/close-*`), written and guarded by `WorkerRsCloseContractTest`, `WorkerRsCloseCasesTest` and `WorkerRsCloseRequestCasesTest`. Refresh everything from the repository root, then rerun the Rust tests (`--features test-bins`, or some tests are silently skipped):

```bash
JAVA_HOME=<jdk 21> ./gradlew test --tests '*WorkerRsContractTest' --tests '*WorkerRsDeployCasesTest' --tests '*WorkerRsCloseContractTest' --tests '*WorkerRsCloseCasesTest' --tests '*WorkerRsCloseRequestCasesTest' -Dcontract.update=true --no-daemon
```

`tests/contract_texts.rs` also checks that every `close_text(...)` call in `src/**/*.rs` takes a literal that is in `contract/close-texts.json`, and that every text of that file is used by such a call or listed as Java-only (the interrupt texts) with the reason.

## Environment

| Name | Required | Default / meaning |
|---|---|---|
| `WORKER_ID` | yes | at most 50 characters; unique per process |
| `API_BASE_URL` | yes | must start with `http://` |
| `WORKER_API_KEY` | yes | sent as `X-Worker-API-Key` |
| `WORKER_KINDS` | no | comma list of `ANALYSIS`, `DEPLOY`, `UNDEPLOY`, `CLOSE`; empty = `ANALYSIS` only (deploying and closing must be configured explicitly) |
| `WORKER_VERSION` | no | `0.1.0`; at most 50 characters |
| `REPOS_DIR` | no | `~/netis-maker/repos` |
| `DEAD_LETTER_DIR` | no | `~/netis-maker/dead-letter` |
| `CLAUDE_CLI` | no | else `claude(.exe)` on `PATH`, then `~/.local/bin` |
| `GITHUB_PAT`, `GITLAB_TOKEN` | no | git credentials |

Deploy settings are read and checked only when `WORKER_KINDS` has `DEPLOY`, `UNDEPLOY` or `CLOSE` (the close flow undeploys the task's stack; same names and defaults as the Java worker):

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

Close settings are read only when `WORKER_KINDS` has `CLOSE` (same names and defaults as the Java worker, `application-worker.yml`):

| Name | Default / meaning |
|---|---|
| `CLOSE_OBSIDIAN_VAULT_DIR` | unset; the note step needs it. Unset, or set to something that is not a folder, logs a startup warning and every close fails at the pre-check, before the merge |
| `CLOSE_NOTE_FOLDER` | `HamonSoft/netisMaker` (the fallback when the folder pick fails) |
| `CLOSE_MERGE_METHOD` | `merge`; `merge`, `squash` or `rebase` |
| `CLOSE_NOTE_MODEL`, `CLOSE_NOTE_TIMEOUT` | `sonnet`, `10m` |
| `CLOSE_ARTIFACT_SEARCH_DIRS` | `/usr/local/tomcat/webapps,/app` (comma list, inside the task's container) |
| `CLOSE_ARTIFACT_COPY_TIMEOUT`, `CLOSE_ARTIFACT_UPLOAD_TIMEOUT` | `10m`, `10m` |
| `BRANCH_PREFIX` | `netismaker/`; a blank value falls back to it, a set value is used as it is. The prefix of the local task branches the close deletes with the worktrees |
| `GITLAB_TOKEN`, `GITHUB_PAT` | the merge credentials (GitHub merges go through the `gh` CLI found on `PATH`, like Java) |
| `CLOSE_TEST_ONLY_PROJECT` | **Test only. Must stay empty in production.** When set, a claim whose repository path differs is failed before anything is done; it exists so an isolated end-to-end run cannot touch another project |

Startup prints `worker-rs started: id=<id> kinds=<kinds>` (with a remote docker daemon also `배포 docker 데몬: 원격 DOCKER_HOST 사용, publicHost=<host>`, and a warning when that host is a loopback name); a bad setting prints `worker-rs fatal: <reason>` and exits 1.

## Run loop

- Claims carry `kinds=<WORKER_KINDS>`, plus `supports=closeKeepBranch` when `CLOSE`, `deployOverrides` when `DEPLOY`, and `closePatch` when `CLOSE` is configured (that order, like Java's `WorkerHttpClient.SUPPORTS`): this worker builds partial patches, so the API may give it a close with `closePatch`. A claim of a kind not configured stops the worker (`worker-rs fatal:`, exit 1); the server's dead-worker recovery requeues it.
- A deploy streams its build log to the API line by line (`seq` from 0) and reports `DEPLOYED` or `DEPLOY_FAILED`; an undeploy reports `PR_CREATED` or `DEPLOY_FAILED`. Heartbeats keep going meanwhile.
- After the startup notice, a worker that takes `DEPLOY` removes override copies (`deploy-override/task-<id>` next to `REPOS_DIR`) left by a process that died mid-deploy, keeping those of tasks the API lists as active; a failed sweep is retried on the next poll and never holds back a claim. A worker without `DEPLOY` never sweeps (it neither asks for the active list nor deletes anything there).
- While a claim is processed, panic lines also mask its secret env values.

## Task close (`CLOSE`)

`close::process_close` follows Java `TaskCloser`, step for step and in the same order: pre-checks (vault, the partial patch's readiness while the patch is pending and the merge is still to come, task branch on the remote for a keep-branch close) that run before anything irreversible, MR/PR merge (GitLab REST with the shared HTTP client, GitHub through `gh`; with a pending partial patch the base branch tip is read first and goes with `MERGED` as `baseSha`), the partial patch (`patch::build`: both builds, entry hash comparison, zip upload, `PATCH_BUILT`), undeploy of the task's stack (`docker rm -f`, DNS record removal), delivery artifacts (listing and copy from the container, streamed upload), the note (a claude run for the folder and the body, written into the vault), branch deletion, then local worktree and branch cleanup. Each step is reported to the API (`closeProgress`) and a retry skips the steps already reported. A step whose report was lost (the step finished, the report never reached the API) runs again on the retry, and each step is idempotent: an MR that is already merged counts as merged, `docker rm -f` of a container that is gone succeeds, a delete answered `Branch Not Found` counts as done, the artifact is looked up before it is uploaded, and the note overwrites the same file. A keep-branch close does not merge: it keeps the branch and the PR (the pre-check needs the branch on the remote).

Intended deviations from Java (each is a decision recorded while porting; the golden files stay Java's):

- An unexpected error is reported as `<step> 실패: <cause>` without a Java exception class name.
- Failure reasons, log lines and the note body have the configured tokens, URL credentials and bare token-shaped strings (`glpat-...`, `ghp_...`) masked, and a reason is masked before it is cut to its length (Java cuts first, which can leave half a credential URL). The one golden case where that differs (credentials cut in half at 300) is skipped by name in the Rust replay, and a separate Rust test proves that no partial credential is left; the other cases are compared against the masked Java text. API error bodies are masked the same way for deploy too; this only changes error text.
- A blank head sha is refused even when the MR is already merged (Java would finish the close).
- The `빌드 명령:` line of the partial patch's `PATCH-INFO.txt` has the configured tokens, URL credentials and bare tokens masked (Java writes it raw).
- The close usage cost is kept as its JSON number text (the `raw_value` feature of `serde_json`), so the scale Java prints survives.
- A completion log line is written before the result report; `docker rm -f` exiting non-zero counts as success, as in Java.
- Note folder candidates on Windows: Rust std cannot tell a junction from a symbolic link, so a link at the candidate root is followed and links below it are skipped. Java treats a junction as a folder (followed at every level) and refuses a symbolic link at every level; elsewhere Rust refuses links at every level, like Java.

Same as Java, although it can look like a gap: an MR or PR that is already merged is a success without comparing its head sha with the claim's (`GitLabMrCloser`, `GitHubPrCloser`). The worker never merges a commit it has not checked; a merge done outside Symphony is only recorded as `MERGED`.
