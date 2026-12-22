# Rust 워커 주기 작업 이식 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Java 워커에 남은 주기 작업 다섯 개(배포 상태 대조, 도커·DNS 정리, 사용량 수집, worktree 정리, 레포 캐시 정리)를 `worker-rs`가 Java와 같은 판단으로 돌리고, 이 PC에서 작업별 담당을 `WORKER_RS_JOBS` 한 줄로 정하게 한다.

**Architecture:** 새 모듈 `worker-rs/src/jobs/`에 작업마다 파일 하나를 둔다. 판단(순수 함수)과 실행(잠금·삭제·전송)을 나눠, 읽기 전용 점검 도구가 판단만 다시 쓴다. Java 시험이 진짜 Java 작업을 돌려 사례 파일(`worker-rs/contract/`)을 쓰고 Rust 시험이 그것을 따른다. 시작 스크립트가 목록 하나로 두 워커의 환경을 만든다.

**Tech Stack:** Rust 2024(`x86_64-pc-windows-gnu`, 새 크레이트 없음 — 기존 `serde_json`(raw_value)·`time`·`ureq`·`regex`), Java 21 / JUnit 5 / AssertJ / Mockito(계약 시험), Windows PowerShell 5.1.

**Spec:** `docs/superpowers/specs/2026-12-22-rust-worker-periodic-jobs-design.md` (승인됨). 실행자는 둘 다 읽는다.

**권위 규칙:** 각 작업이 이름을 대는 Java 메서드가 동작의 기준이다. 계획의 설명과 Java 코드가 다르면 Java가 이긴다(보고서에 적는다). 예외는 스펙 §5.2·§5.3·§5.7이 정한 "Java와 다르게 하는 곳"뿐이다.

## Global Constraints

- 저장소는 **공개**다. 커밋하는 모든 파일에 실제 고객사·사이트 이름, 사내 IP, 사용자 이름이 든 경로, 토큰, 실제 대화 기록을 넣지 않는다. 지어낸 이름(`acme/widgets`, `C:/fake/home`)만 쓴다.
- **라이브 도커 서버에는 조회만 한다.** 시험은 `fake-docker`만 쓰고 `DOCKER_HOST`를 물려받지 않는다. 임시 API의 보호 목록은 비어 있어, 라이브에 붙이면 라이브 컨테이너를 지운다.
- 시험은 라이브 폴더(`%USERPROFILE%\netis-maker`, `%USERPROFILE%\.claude`), 라이브 API(8090·8095), 라이브 DNS를 건드리지 않는다. 예외는 Task 14의 복사(읽기)뿐이다.
- 판단할 수 없으면 지우지 않는다. "없음"은 `io::ErrorKind::NotFound`일 때만이고 그 밖의 오류는 "모름"이다.
- 사용량 요청과 로그에 대화 내용·도구 입력·작업 폴더 경로가 나가지 않는다. 읽기 실패 경고는 파일 이름만 적는다.
- `worker-rs/src/docker.rs`는 바꾸지 않는다(새 도커 호출은 `Docker::run_plain`으로). `worktree.rs`·`repo.rs`·`dns.rs`·`api.rs`는 함수를 더하거나 본문을 꺼내기만 한다. 동작이 바뀌는 곳은 `is_git_locked`(Task 7) 하나다.
- 기존 Rust 시험은 고치지 않는다. 허용되는 변경은 `Config { … }` 리터럴에 `jobs: JobsConfig::default(),` 한 줄을 더하는 것뿐이다.
- Java 제품 코드(`src/main/java`)는 바꾸지 않는다. package-private 멤버는 시험에서 `ReflectionTestUtils`로 부른다.
- 새 크레이트를 더하지 않는다(`Cargo.lock` 변경 없음).
- 명령: Rust `cd worker-rs && cargo fmt --check && cargo clippy --locked --all-targets --features test-bins -- -D warnings && cargo test --locked --features test-bins`. Java 계약 갱신 `./gradlew test --tests '<클래스>' -Dcontract.update=true --no-daemon`, 확인은 `-D…` 없이. `gradlew --stop` 금지. 라이브 체크아웃에서 빌드하지 않는다.
- 계약 파일은 Windows에서 만들고 CI Ubuntu의 Backend 잡이 같은 값을 내야 한다. 경로는 `/`로, 사례 폴더 기준 상대로 적는다.
- push·PR·병합·라이브 설정·재기동·원격 PC는 이 계획 밖이다(스펙 §8, 단계마다 사용자 승인).

## Review Focus

1. **02:30에 PC가 절전이었다가 아침에 깨어남:** 정리는 깨어난 뒤 한 번만 돌고 다음 날 02:30으로 넘어간다 → Task 10 `daily_job_runs_once_after_a_clock_jump`.
2. **수신 서비스가 몇 시간 내려가 있음:** 위치가 그대로라 같은 줄을 회차마다 다시 보내고, 살아나면 빠짐없이 한 번에 반영된다 → Task 6 `failed_rounds_keep_the_position_and_the_next_success_sends_everything`.
3. **삭제나 수집이 도는 중에 워커가 치명 오류로 멈춤:** 주기 작업을 기다리느라 종료가 늘어지지 않는다(최대 5초) → Task 10 `shutdown_does_not_wait_for_a_long_job`.
4. **`CLAUDE_CONFIG_DIR`이 `/`로 적혀 있음(Windows):** 이어 읽기 키가 Java와 달라져 4GB를 처음부터 다시 읽으면 안 된다 → Task 6 `state_keys_use_backslashes_on_windows`.
5. **`public.env`에 소문자·공백·중복으로 적은 목록(` reconcile, DOCKER_GC,,docker_gc`):** 사람이 뜻한 두 작업으로 읽힌다 → Task 12 시험.

---

## File Structure

| 파일 | 책임 | 작업 |
|---|---|---|
| `src/test/java/.../contract/WorkerRsJobsCasesTest.java` (새) | 순수 판단·사용량·요청 본문 사례 | 1 |
| `src/test/java/.../contract/WorkerRsCleanupCasesTest.java` (새) | 폴더 모양 사례: 진짜 Java 정리 작업을 돌린 결과 | 2 |
| `worker-rs/contract/runtime-status-*.json`·`usage-call.json`·`cases/job-*.json` (생성물) | 계약 | 1, 2 |
| `worker-rs/src/jobs/config.rs` (새) | `Job`, `JobsConfig`, 환경 변수 읽기 | 3 |
| `worker-rs/src/javatime.rs` (새) | Java `OffsetDateTime.parse`와 epoch 표기 | 4 |
| `worker-rs/src/jobs/usage/{line,paths,tail,state}.rs` (새) | 사용량 순수 규칙 | 4 |
| `worker-rs/src/api.rs`·`dns.rs`·`dto.rs` | 호출 세 개, DNS 목록, 본문 | 5 |
| `worker-rs/src/jobs/{docker_cli,docker_gc,reconcile}.rs` (새) | 도커 조회·정리·대조 | 5 |
| `worker-rs/src/jobs/usage/mod.rs` (새) | 수집 회차 | 6 |
| `worker-rs/src/{worktree,repo}.rs` | 비차단 잠금, 잠금 안 삭제, 해제 바이트 | 7 |
| `worker-rs/src/jobs/{fsview,worktrees}.rs` (새) | 링크를 가리는 폴더 보기, worktree 정리 | 8 |
| `worker-rs/src/jobs/repo_cache.rs` (새) | 레포 캐시 정리 | 9 |
| `worker-rs/src/jobs/{mod,schedule}.rs` (새)·`runner.rs` | 스레드·주기·시작 줄 | 10 |
| `worker-rs/src/bin/jobs_check.rs` (새) | 읽기 전용 점검 도구 | 11 |
| `scripts/public-proc.ps1`·`start-public.ps1`·`tests/public-proc.test.ps1` | 담당 목록, Java 워커 끄기 스위치 | 12 |
| `CLAUDE.md`·`docs/rust-pilot/README.md`·`worker-rs/README.md` | 문서 | 13 |
| `ClaudeUsageRealCheck.java`·`worker-rs/tests/usage_real_check.rs` (새) | 실제 기록 복사본 대조(env가 있을 때만) | 14 |

---

### Task 1: Java 계약 — 요청 본문과 순수 판단 사례

**Files:**
- Create: `src/test/java/com/hamonsoft/netismaker/contract/WorkerRsJobsCasesTest.java`
- Generated: `worker-rs/contract/deployed-tasks.json`, `runtime-status-lost.json`, `runtime-status-recovered.json`, `usage-call.json`, `cases/job-docker-gc.json`, `cases/job-worktree-names.json`, `cases/job-usage-line.json`, `cases/job-usage-paths.json`, `cases/job-usage-tail.json`, `cases/job-usage-state.json`, `cases/job-usage-run.json`, `cases/job-summaries.json`, `cases/job-offset-datetime.json`

**Interfaces:**
- Consumes: `WorkerRsContractTest`의 `checkJson`·`requestBody`, `WorkerRsPatchContractTest.patchUploadAndLookupCallsMatchWorkerHttpClient`의 가짜 `HttpServer` 방식.
- Produces: 사례 파일은 `[{"name":…, "in":{…}, "out":…}]`. 실패는 `"out":{"error":"<Java 예외 메시지>"}`.
  - `deployed-tasks.json`: `DeployedTaskSummary` 세 건(`DEPLOYED`, `DEPLOY_LOST`, 배포 진행 중 하나)을 API ObjectMapper로 쓴 배열. Rust가 상태 이름을 잘못 알면 대조가 조용히 아무것도 안 하고 라이브 로그로도 드러나지 않는다.
  - `usage-call.json`: 진짜 `WorkerHttpClient.postClaudeCodeUsage`가 보낸 요청 `{method, path, headers(X-Worker-API-Key 이름만), bodyText}`. `bodyText`는 **보낸 글자 그대로**라 `occurredAt`의 `1796000523.456000000` 표기가 남는다. 이벤트 있음·빈 묶음 두 건.
  - `job-usage-run.json`: 임시 홈의 파일 목록 → `ClaudeCodeUsageCollector.runOnce()`가 보낸 묶음들, 결과 칸, 회차 뒤 상태 파일(키는 `{projects}/…`로 바꿔 적음).

- [ ] **Step 1: 시험을 쓴다.** 사례는 아래를 모두 담는다(이름은 자유).
  - `job-docker-gc`(`DockerGcPlanner.plan`): 도는 컨테이너·`restarting`(대소문자 섞음)·보호된 정지 컨테이너의 이미지 보존, 유예 안/밖/경계 정확히 60분, 기준 시각 null은 남김, 이름 접두사가 다른 것, 이미지 보존 개수 1과 2, 쓰는 이미지가 보존 개수에 포함됨, 태그 없는 이미지, 빈 목록.
  - `job-worktree-names`(`WorktreeKind.parse`): 다섯 종류, `task-0`·`task-007`·`task--1`·`Task-1`·`task-1-x`·18자리·19자리·빈 글자.
  - `job-usage-line`(`ClaudeCodeUsageLineParser.parse`): 빈 줄, 공백뿐, 깨진 JSON, 배열·숫자 최상위, JSON 뒤에 다른 글자, 앞의 UTF-8 BOM, 잘못된 UTF-8 바이트(`\xff`)가 `content` 안에 있음, `type`이 `user`·숫자, `usage` 없음·글자, `message.id` 없음·공백·숫자, `requestId` 있음·없음·공백, 키 길이 200·201(한글·이모지로 UTF-16 길이가 바이트·글자 수와 다름), `cache_creation` 있음·없음·합이 0·숫자, 토큰이 글자·음수·`1.9`·`1e3`·`9223372036854775808`·`1e30`, `isSidechain`이 `true`·`"true"`·`1`·`0`·`null`, 같은 칸 두 번(마지막이 이김), 깊이 200으로 겹친 도구 입력, `content` 안의 짝 없는 이스케이프 `\ud83d`(건너뛰는 값은 풀지 않아야 한다), `model` 없음·공백, `cwd` 숫자. 입력 바이트는 base64로 적는다.
  - `job-offset-datetime`(`OffsetDateTime.parse` → epoch 초·나노 또는 오류): `Z`, `+09:00`, 밀리·나노 9자리, 초 없음, 소문자 `t`·`z`, `+0900`, `+09`, 오프셋 없음, 공백 구분, 2월 30일, `24:00`, `0001-01-01T00:00:00Z`, `+18:00`·`+18:01`.
  - `job-usage-paths`(`normalize`·`roots`·`classify`): 역슬래시, `\\?\C:\`, `/c/…`, 겹 슬래시, 끝 슬래시, 대문자, 홈·드라이브 루트 설정 무시, `~`·`~/x` 펼침, 이름이 앞부분만 같은 폴더(`…/netis-maker2`), null·공백 cwd, reposDir 부모의 `close`.
  - `job-usage-tail`(`JsonlTail.read`): `\r\n`, 개행 없는 끝 조각, 중간 위치, 상한에 걸리는 줄 경계, 상한보다 큰 한 줄, 빈 파일, 끝을 넘는 위치.
  - `job-usage-state`: `unchanged`·`startOffset`의 네 갈래, 그리고 `load`에 준 글자 → 읽은 표시 또는 빈 상태(버전 2, `version` 소수, 음수 위치, `files` 배열, 깨진 JSON, 모르는 칸). 사례 `written-by-rust`는 `{"version":1,"files":{"C:\\fake\\a.jsonl":{"offset":10,"size":12,"mtimeMillis":1796000523456}}}`이고, Task 4가 이 글자와 같은 JSON을 저장하는지 본다(양쪽이 서로의 파일을 읽는다는 증거).
  - `job-usage-run`(파일 이름은 소문자만 — 경로 정렬이 OS마다 다르다): 두 파일에 같은 응답 키(칸별 최댓값, 나머지는 먼저 읽은 줄), 시작일 이전, 직접 사용 버림·포함, 못 읽은 줄, 1,001건(묶음 2개), 0건(빈 묶음 1개), 상한 도달, 응답 500(상태 파일 그대로), 지워진 파일의 표시 제거. 이어받기 세 건: Java가 쓴 상태 + 덧붙은 줄 → 덧붙은 줄만 보냄, 크기는 같고 수정 시각만 다름 → 처음부터, 아무것도 안 바뀜 → 빈 묶음. 파일 수정 시각은 밀리초 아래 자리가 있는 값(`…456.7891 ms`)으로 명시해 밀리초로 내리는 방법까지 묶는다.
  - PC 이름(`machineName`, `job-usage-run`에 함께): 설정값 앞뒤 공백 제거, 공백뿐이면 호스트 이름, 101자는 100자(UTF-16)로 자름.
  - `job-summaries`: 세 요약 줄(사용량 `summary`는 상한 표시 있음·없음, `humanBytes` 0·1023·1024·1.5GB, `abbreviate` 5개·6개). worktree·레포 요약의 형식 글자는 `WorktreeCleanupJob.cleanup`·`RepoCacheCleanupJob.cleanup`을 돌려 로그 appender로 잡고 소요 시간은 `{ms}`로 바꾼다.
- [ ] **Step 2:** `./gradlew test --tests '*WorkerRsJobsCasesTest' -Dcontract.update=true --no-daemon` → 파일 생성. 이어 `-D…` 없이 → PASS.
- [ ] **Step 3:** 보고서에 적는다: JSON 뒤 글자, BOM, 잘못된 UTF-8, `isSidechain` 글자·숫자, 소수 토큰을 Java가 각각 어떻게 했는지.
- [ ] **Step 4:** 생성 파일에 실제 이름·경로가 없는지 훑는다.
- [ ] **Step 5: Commit** — `test(contract): 주기 작업 요청 본문과 순수 판단 사례`

### Task 2: Java 계약 — 정리 작업의 폴더 모양 사례

**Files:**
- Create: `src/test/java/com/hamonsoft/netismaker/contract/WorkerRsCleanupCasesTest.java`
- Generated: `worker-rs/contract/cases/job-worktree-cleanup.json`, `cases/job-repo-cache-cleanup.json`

**Interfaces:**
- Consumes: `WorktreeCleanupJobTest`·`RepoCacheCleanupJobTest`의 준비 방식(가짜 `WorkerHttpClient` mock, 진짜 git 저장소).
- Produces: 사례 `{"name", "setup":[단계…], "config":{…}, "active":[id…]|"error", "out":{…}}`. 폴더는 사례마다 새 임시 폴더 아래 `repos/`·`worktrees/`·`outside/`.
  - `setup` 단계는 이 목록뿐이고 적힌 순서로 실행한다: `{"op":"dir","path"}`, `{"op":"file","path","text"}`(`text` 안 `{root}`는 사례 폴더의 `/` 구분 절대 경로), `{"op":"repo","path"}`(`git init -b main` + 파일 하나 커밋), `{"op":"branch","repo","name"}`, `{"op":"worktree","repo","path"}`(`git worktree add --detach`), `{"op":"gitlock","repo","path"}`(`git worktree lock`), `{"op":"link","path","target"}`(Windows는 정션, 그 밖은 심볼릭 링크), `{"op":"ageTree","path","days"}`(그 아래 전부, 깊은 것부터, 링크는 따라가지 않음), `{"op":"age","path","days"}`(하나만), `{"op":"hold","path"}`(회차 동안 그 파일을 배타 잠금).
  - worktree `out`: `{"skipReason":null|글자, "outcomes":{"<상대 경로>":"REMOVED"…}, "remaining":[…], "branches":{"<repo>":[…]}}`.
  - 레포 캐시 `out`: `{"skipped":bool, "outcomes":{"acme/widgets":"DELETED"…}, "holders":{"<key>":["{root}/…"…]}, "trashLeft":n, "remaining":[…]}`.
  - `remaining`은 회차 뒤 남은 모든 항목의 상대 경로(정렬, `.git` 안쪽은 뺌, 링크는 끝에 ` -> link`). 모든 경로는 사례 폴더의 실제 경로 기준이고 `\`는 `/`로 바꿔 적는다(`holders`의 사유 문장 안 경로도).

- [ ] **Step 1: worktree 사례를 쓴다.** 8일 지난 `task`(로컬 브랜치 `netismaker/task-5-x`는 지워지고 `netismaker/task-55-x`는 남음)·`deploy`·`design`·`patch-before`, 6일, 진행 중, 진행 중 조회 실패, 작업 잠금 점유, 레포 잠금 점유, `git worktree lock`, `.git`이 폴더인 worktree(읽을 수 없음 → 잠긴 것으로 봄), 캐시 없는 고아 폴더, 이름이 규칙과 다른 폴더, 점으로 시작하는 레포 이름, 루트의 점 폴더, 링크인 `a`·`b`·worktree, `worktrees/` 안에서 밖을 가리키는 링크(링크만 지워지고 `outside/`는 그대로), 참조 폴더: 원본 캐시 있음·없음·잠금 점유·진행 중·이름이 다른 것·비지 않은 `task-5`.
- [ ] **Step 2: 레포 캐시 사례를 쓴다.** 31일·29일, 표시(`.last-used`)만 최근, git 파일만 최근, `.lock` 형제 없음, `.git` 없음, 근거 시각이 하나도 없음, 살아 있는 worktree, `.git` 파일만 사라진 worktree 폴더, 사라진 worktree(루트 아래 → 삭제), 사라진 worktree(루트 밖 → 남김), `worktree-root`가 없음(→ 남김), `locked` 표시, 빈 `gitdir`, `gitdir`이 폴더, `.git/worktrees`가 파일, 상대 경로 `gitdir`, 레포 잠금 점유, 작업 잠금 점유, 지난 회차 `.trash` 잔여, `_gitlab/<a+b>` 모양. 링크인 owner와 링크인 `.trash`는 여기 넣지 않는다: Java `Files.isDirectory(…, NOFOLLOW_LINKS)`가 Windows 정션에는 참, 리눅스 심볼릭 링크에는 거짓이라 결과가 OS마다 다르다(Task 9의 Rust 시험이 맡는다).
- [ ] **Step 3:** 갱신 실행 → 파일 생성, 플래그 없이 다시 → PASS. 두 번 연속 갱신해도 `git diff`가 비는지 본다(시각·임시 경로가 새지 않는지).
- [ ] **Step 4: Commit** — `test(contract): worktree·레포 캐시 정리의 폴더 모양 사례`

### Task 3: 담당 목록과 설정 읽기

**Files:**
- Create: `worker-rs/src/jobs/mod.rs`(이 작업에서는 `pub mod config;`만), `worker-rs/src/jobs/config.rs`, `worker-rs/tests/jobs_config.rs`
- Modify: `worker-rs/src/lib.rs`, `worker-rs/src/config.rs`(`Config.jobs`, `from_env_with`, 기존 `get`·`int_or_default`·`bool_or_default`를 `pub(crate)`로), `Config { … }` 리터럴이 있는 시험 파일(한 줄)

**Interfaces:**
- Produces:
```rust
pub enum Job { Reconcile, DockerGc, Usage, WorktreeCleanup, RepoCacheCleanup }
impl Job { pub const ALL: [Job; 5]; pub fn name(self) -> &'static str; }   // RECONCILE DOCKER_GC USAGE WORKTREE_CLEANUP REPO_CACHE_CLEANUP
pub struct DailyAt { pub hour: u8, pub minute: u8, pub second: u8 }
pub struct ReconcileConfig { pub interval: Duration }
pub struct DockerGcConfig { pub interval: Duration, pub grace: Duration, pub keep_images: usize }
pub struct UsageConfig { pub first_delay: Duration, pub interval: Duration, pub include_direct: bool, pub symphony_roots: Vec<String>,
    pub count_from: Date, pub machine: Option<String>, pub max_bytes_per_run: u64, pub api_base_url: String, pub worktree_root: PathBuf }
pub struct WorktreeCleanupConfig { pub root: PathBuf, pub branch_prefix: String, pub at: DailyAt, pub retention_days: u32 }
pub struct RepoCacheConfig { pub at: DailyAt, pub unused_days: u32, pub worktree_root: PathBuf }
#[derive(Default)] pub struct JobsConfig { pub owned: Vec<Job>, pub off: Vec<(Job, String)>, pub reconcile: Option<ReconcileConfig>,
    pub docker_gc: Option<DockerGcConfig>, pub usage: Option<UsageConfig>, pub worktrees: Option<WorktreeCleanupConfig>, pub repo_cache: Option<RepoCacheConfig> }
impl JobsConfig { pub fn from_env(env: &HashMap<String, String>, home: &Path, api_base_url: &str) -> Result<JobsConfig, String>;
    pub fn load(env: …, home: …, api_base_url: …, jobs: &[Job]) -> Result<JobsConfig, String>; pub fn needs_docker(&self) -> bool; }
```
  `off`의 글자는 이유(`DEPLOY_GC_ENABLED=false`, `WORKTREE_CLEANUP_CRON=-`). `Config.deploy`는 종류 **또는** `jobs.needs_docker()`이면 읽는다.

| 환경 변수 | 기본 | 틀린 값 |
|---|---|---|
| `WORKER_JOBS` | 빈 목록 | 모르는 이름 → `WORKER_JOBS has an unknown job: X` |
| `DEPLOY_RECONCILE_ENABLED`·`DEPLOY_GC_ENABLED`·`USAGE_COLLECT_ENABLED`·`WORKTREE_CLEANUP_ENABLED`·`REPO_CACHE_CLEANUP_ENABLED` | true | `bool_or_default` 오류 |
| `DEPLOY_RECONCILE_INTERVAL_SEC` 300, `DEPLOY_GC_INTERVAL_MIN` 60, `DEPLOY_GC_ORPHAN_GRACE_MIN` 60, `DEPLOY_GC_KEEP_IMAGES` 1, `REPO_CACHE_CLEANUP_UNUSED_DAYS` 30 | 왼쪽 값 | 0 이하 → 기본 |
| `USAGE_COLLECT_INTERVAL_SECONDS` 300 / `USAGE_COLLECT_MAX_MB_PER_RUN` 256 | 왼쪽 값 | 30 미만 / 1 미만 → 오류(Java 문구) |
| `USAGE_COLLECT_COUNT_FROM` | 2026-10-01 | `YYYY-MM-DD` 아님 → 오류(Java 문구) |
| `USAGE_COLLECT_INCLUDE_DIRECT` false, `USAGE_COLLECT_SYMPHONY_ROOTS`(쉼표), `USAGE_COLLECT_MACHINE` | 빈 값 | — |
| `USAGE_API_BASE_URL` | 비면 `API_BASE_URL` | `http://`로 시작하지 않음 → 오류 |
| `WORKTREE_CLEANUP_CRON` `0 30 2 * * *`, `REPO_CACHE_CLEANUP_CRON` `0 0 3 * * *` | 왼쪽 값 | 매일 형식·`-`가 아님 → `<이름>은 '초 분 시 * * *' 또는 '-'이어야 한다: '<값>'` |
| `WORKTREE_CLEANUP_RETENTION_DAYS` | 7 | 0 이하 → 오류(Java 문구) |
| `BRANCH_PREFIX`, `WORKTREE_ROOT` | 지금 `config.rs`와 같음 | — |

- [ ] **Step 1: 실패하는 시험** `tests/jobs_config.rs`: 표의 기본값 전부(다섯 이름을 준 뒤 필드 단언), `no_jobs_reads_no_job_setting`(목록이 비면 `WORKTREE_CLEANUP_CRON=garbage`여도 성공), `docker_settings_load_for_docker_jobs_without_deploy_kind`(`WORKER_KINDS=ANALYSIS`, `WORKER_JOBS=RECONCILE` → `config.deploy.is_some()`), `missing_docker_fails_startup_for_docker_jobs`, `usage_alone_does_not_need_docker`, `cron_accepts_daily_or_dash_only`(`0 30 2 * * *`·`00 05 23 * * *`·`-` 통과, `0 30 2 * * MON`·`*/5 * * * * *`·`60 0 0 * * *`·`0 30 2 * *` 오류), `disabled_flag_moves_the_job_to_off`, 표의 오류 줄마다 하나.
- [ ] **Step 2:** `cargo test --locked --features test-bins --test jobs_config` → FAIL(컴파일 오류).
- [ ] **Step 3:** 구현한다. **Step 4:** 같은 명령 → PASS, 전체 시험 → PASS.
- [ ] **Step 5: Commit** — `feat(worker-rs): 주기 작업 담당 목록과 설정`

### Task 4: 사용량 순수 규칙

**Files:**
- Create: `worker-rs/src/javatime.rs`, `worker-rs/src/jobs/usage/{mod,line,paths,tail,state}.rs`(`mod.rs`는 `pub mod` 선언만), `worker-rs/tests/usage_rules.rs`
- Modify: `worker-rs/src/lib.rs`, `src/jobs/mod.rs`

**Interfaces:**
- Consumes: `patch::javastr::{java_is_blank, java_trim, head_utf16}`, Task 1 사례 파일.
- Produces:
```rust
// javatime
pub fn parse_offset_date_time(s: &str) -> Option<OffsetDateTime>;           // java.time.OffsetDateTime.parse
pub fn epoch_decimal(at: OffsetDateTime) -> Box<RawValue>;                  // "<초>.<나노 9자리>" (Java RestClient 표기)
// usage::line
pub struct UsageLine { pub event_key: String, pub occurred_at: OffsetDateTime, pub cwd: Option<String>, pub model: String, pub speed: Option<String>,
    pub service_tier: Option<String>, pub entrypoint: Option<String>, pub session_id: Option<String>, pub sidechain: bool,
    pub input: i64, pub output: i64, pub cache_write_5m: i64, pub cache_write_1h: i64, pub cache_read: i64 }
impl UsageLine { pub fn max_with(&mut self, o: &UsageLine); }
pub enum ParsedLine { Skip, Unreadable, Event(UsageLine) }
pub fn parse(line: &[u8]) -> ParsedLine;
// usage::paths
pub enum Category { Symphony, Direct }                                       // 이름 SYMPHONY / DIRECT
pub struct Roots { pub accepted: Vec<String>, pub ignored: Vec<String> }
pub fn normalize(path: &str) -> String;
pub fn roots(worktree_root: Option<&str>, repos_dir: Option<&str>, home: &str, configured: &[String]) -> Roots;
pub fn classify(cwd: Option<&str>, accepted: &[String]) -> Category;
// usage::tail
pub fn read(file: &Path, offset: u64, budget: u64, on_line: &mut dyn FnMut(&[u8])) -> io::Result<u64>;   // 다음 위치
// usage::state
pub struct FileMark { pub offset: u64, pub size: u64, pub mtime_millis: i64 }
pub struct State { pub files: BTreeMap<String, FileMark> }
impl State { pub fn load(file: &Path) -> State; pub fn save_atomically(&self, file: &Path) -> io::Result<()>; }
pub fn unchanged(prev: Option<&FileMark>, size: u64, mtime_millis: i64) -> bool;
pub fn start_offset(prev: Option<&FileMark>, size: u64, mtime_millis: i64) -> u64;
```

- [ ] **Step 1: 실패하는 시험.** Task 1의 `job-usage-line`·`-paths`·`-tail`·`-state`·`job-offset-datetime` 사례를 모두 돌리는 시험 다섯 개(사례 수를 `assert_eq!`로 고정). 더해서:
  - `epoch_decimal_has_nine_digits`: `1796000523.456` → 글자 `1796000523.456000000`.
  - `tail_joins_a_line_across_read_buffers`: 읽기 버퍼(1MB)보다 긴 한 줄과 그 뒤 짧은 줄.
  - `state_written_here_equals_the_java_readable_case`: `written-by-rust` 사례의 표시를 저장한 파일이 그 사례의 글자와 같은 JSON.
  - `state_save_replaces_the_old_file_and_leaves_no_temp`.
- [ ] **Step 2:** FAIL 확인.
- [ ] **Step 3: 구현한다.** 줄 해석은 전체 트리를 만들지 않는다: 먼저 `str::from_utf8`(실패면 `Unreadable`), 그다음 필요한 이름만 `&RawValue`로 모으고 나머지는 `IgnoredAny`로 넘기는 방문자 하나를 최상위·`message`·`usage`·`cache_creation`에 차례로 쓴다. 같은 이름이 두 번이면 마지막을 남긴다. `serde_json::Deserializer`를 직접 쓰고 `end()`는 부르지 않는다(뒤의 글자를 Java도 보지 않는다). 숫자는 `RawValue` 글자로 판단한다: 정수는 `i64`로, 소수점·지수가 있으면 `f64`로 읽어 `i64` 범위 안에서 버림, 밖이면 0, 음수는 0.
- [ ] **Step 4:** PASS 확인. Java와 다른 것으로 남기는 두 가지를 `line.rs` 주석에 적는다: 깊이 1,000 초과와 2,000만 자 초과 글자는 Java가 못 읽는 줄로 세고 Rust는 읽는다.
- [ ] **Step 5: Commit** — `feat(worker-rs): 사용량 기록 해석·구분·이어 읽기 규칙`

### Task 5: 도커 대조와 정리

**Files:**
- Create: `worker-rs/src/jobs/docker_cli.rs`, `src/jobs/docker_gc.rs`, `src/jobs/reconcile.rs`, `worker-rs/tests/jobs_docker.rs`
- Modify: `worker-rs/src/api.rs`, `src/dto.rs`, `src/dns.rs`, `src/jobs/mod.rs`, `worker-rs/src/bin/fake_docker.rs`(필요하면 `inspect` 응답을 컨테이너 이름별로 고르는 `byArg` 키 추가 — 기존 키 동작은 그대로)

**Interfaces:**
- Consumes: `Docker::run_plain(&[String], Duration)`, `docker::{ContainerStatus, classify_status, container_name, route::task_id_of}`, `javatime::parse_offset_date_time`.
- Produces:
```rust
// api.rs
pub fn deployed_tasks(&self) -> Result<Vec<ActiveTask>, ApiError>;          // GET /worker/deployed-tasks, 본문 없음·null = 오류
pub fn post_runtime_status(&self, task_id: i64, running: bool, detail: &str) -> Result<(), ApiError>;
pub fn post_usage_events(&self, batch: &UsageBatch) -> Result<UsageBatchReply, ApiError>;   // 본문 없음 = 오류
// dto.rs: UsageBatch { machine, unreadable_lines, events: Vec<UsageEvent> }, UsageEvent(ClaudeCodeUsageEvent의 칸 순서, occurred_at: Box<RawValue>),
//         UsageBatchReply { received, inserted, updated, skipped }
// dns.rs
pub fn list_owned(&self) -> Result<Vec<String>, String>;                    // ?type=CNAME&per_page=100&page=N&comment.exact=…, 표시를 다시 대조
// docker_cli.rs
pub struct ContainerRow { pub name: String, pub state: String, pub grace_ref: Option<OffsetDateTime>, pub image: String }
pub fn owned_containers(d: &Docker) -> Result<Vec<ContainerRow>, String>;
pub fn own_images(d: &Docker) -> Result<Vec<String>, String>;
pub fn status(d: &Docker, container: &str) -> ContainerStatus;              // 좁힌 판정
pub fn classify(exit_code: i32, output: &str) -> ContainerStatus;
// docker_gc.rs
pub struct GcPlan { pub containers: Vec<String>, pub images: Vec<String> }
pub fn plan(containers: &[ContainerRow], images: &[String], now: OffsetDateTime, cfg: &DockerGcConfig, protected: &HashSet<String>) -> GcPlan;
pub struct GcInputs<'a> { pub docker: &'a Docker, pub dns: Option<&'a Cloudflare>, pub base_domain: &'a str, pub slug_suffix: &'a str }
pub fn collect(i: &GcInputs, cfg: &DockerGcConfig, protected: &HashSet<String>, now: OffsetDateTime) -> Result<(GcPlan, Vec<String>), String>; // 지우지 않음: 계획 + 지울 DNS 이름
pub fn run_once(api: &ApiClient, i: &GcInputs, cfg: &DockerGcConfig, now: OffsetDateTime);
// reconcile.rs
pub struct Seen { pub checked: usize, pub reported: usize, pub unknown: usize }
pub fn run_once(api: &ApiClient, docker: &Docker) -> Option<Seen>;          // None = 목록 조회 실패
```
  도커 명령은 Java와 같은 인자를 쓴다: `ps -a --filter label=netis-maker.task --format {{.Names}}|{{.State}}|{{.Image}}`(30초), `images --format {{.Repository}}:{{.Tag}}|{{.ID}}`(30초), `inspect -f {{.State.FinishedAt}}|{{.Created}} <이름>`(30초, 종료 연도 2000 이하면 만든 시각), `inspect -f {{.State.Running}}|{{.State.Restarting}} <이름>`(30초), `rm -f`·`rmi`·`image prune -f --filter label=netis-maker.task`(각 60초).

- [ ] **Step 1: 실패하는 시험** `tests/jobs_docker.rs`(가짜 API + `fake-docker` + 가짜 Cloudflare):
  - 계약: `job-docker-gc.json` 전 사례, `deployed-tasks.json`을 가짜 API의 응답으로 쓴 대조(두 건만 조회), 상태 보고 본문 두 개, `usage-call.json` 두 건을 `bodyText`까지 글자 비교.
  - `classify_only_trusts_a_missing_container`: 종료 코드 1에 `Error: No such object: x`·`No such container: x` → `Stopped`; `no such host`·`No such file or directory`·`Cannot connect` → `Unknown`.
  - `reconcile_reports_lost_and_recovered_only`: 배포완료+정지 → `running=false`, 배포중단됨+실행 → `true`, `CLOSING`은 조회도 하지 않음, `Unknown`은 보고 0건.
  - `reconcile_continues_after_a_failed_report`.
  - `gc_skips_the_round_when_the_deployed_list_fails`: 500·빈 본문·`null` 각각 `rm`·`rmi`·`prune` 호출 0회. `[]`는 정상이라 진행.
  - `gc_skips_the_round_when_ps_or_images_fails`: 각각 삭제 호출 0회.
  - `gc_rechecks_before_removing`: 계획 뒤 상태가 `true|false`거나 모름이면 `rm` 없음.
  - `gc_counts_only_what_was_removed`: `rmi`가 종료 코드 1이면 경고 + 요약 `GC: 컨테이너 1개, 이미지 0개 제거`.
  - `gc_lists_containers_by_label`: 기록된 `ps` 인자에 `label=netis-maker.task`.
  - `dns_sweep_deletes_only_confirmed_stopped_unprotected_records`: 보호·실행·모름·다른 접미사·다른 표시의 레코드는 남음, 두 쪽(page 2)까지 읽음, 목록 실패면 컨테이너 정리는 그대로 끝나고 DNS만 건너뜀.
  - `collect_changes_nothing`: `collect` 뒤 가짜 도커 기록에 `rm`·`rmi`·`image`가 없고 Cloudflare에 `DELETE`가 없음.
- [ ] **Step 2:** FAIL 확인. **Step 3:** 구현한다. 로그 문구는 Java와 같게(`GC 보호 목록 조회 실패 — 이번 주기 스킵 (fail-closed): …`, `reconcile: task={} 컨테이너 소실 보고 ({})` 등), 도커 출력은 `mask::mask_note`를 지나 끝 300자만 싣는다.
- [ ] **Step 4:** 전체 PASS, `git diff --stat -- worker-rs/src/docker.rs`가 빈 것을 확인.
- [ ] **Step 5: Commit** — `feat(worker-rs): 배포 상태 대조와 도커·DNS 정리`

### Task 6: 사용량 수집 회차

**Files:**
- Modify: `worker-rs/src/jobs/usage/mod.rs`, `worker-rs/src/auth_probe.rs`(`claude_config_dir`을 `pub(crate)`로)
- Create: `worker-rs/tests/usage_run.rs`

**Interfaces:**
- Consumes: Task 4 전부, `ApiClient::post_usage_events`, `UsageConfig`.
- Produces:
```rust
pub struct Collector { pub cfg: UsageConfig, pub home: PathBuf, pub env: HashMap<String, String>, pub repos_dir: PathBuf, pub api: ApiClient, pub hostname: String }
pub struct RoundResult { pub files: usize, pub new_lines: u64, pub symphony: u32, pub direct: u32, pub direct_dropped: u32, pub before_count_from: u32,
    pub unreadable: u32, pub budget_hit: bool, pub sent: bool, pub inserted: i64, pub updated: i64, pub rejected: i64 }
impl Collector { pub fn run_once(&self) -> Result<Option<RoundResult>, String>; }   // None = 다른 워커가 수집 중
pub fn summary(r: &RoundResult, max_mb: u64) -> String;
```

- [ ] **Step 1: 실패하는 시험** `tests/usage_run.rs`(임시 홈, 가짜 수신기):
  - `job-usage-run.json` 전 사례(묶음 내용·순서·결과 칸·상태 파일)와 `job-summaries.json`의 사용량 줄.
  - `failed_rounds_keep_the_position_and_the_next_success_sends_everything`: 500 두 회차 뒤 200 → 세 번째 묶음이 첫 묶음 + 그사이 덧붙은 줄, 상태 파일은 세 번째에만 생김.
  - `state_keys_use_backslashes_on_windows`(`cfg(windows)`): `CLAUDE_CONFIG_DIR=C:/x/.claude`로 돌린 상태 키가 `C:\x\.claude\projects\…`.
  - `a_held_lock_skips_the_round`: 잠금 파일을 쥔 동안 요청 0건.
  - `links_are_not_followed`, `a_file_that_disappears_is_dropped_from_the_state`.
  - `machine_is_unknown_without_a_host_name`: 설정과 호스트 이름이 모두 비면 `unknown`.
  - `nothing_private_leaves`: 보낸 본문 어디에도 `cwd` 값·`content` 글자·파일 경로가 없음.
- [ ] **Step 2:** FAIL. **Step 3: 구현한다.** 순서는 Java `collectUnderLock`과 같다. 줄은 읽는 즉시 합치고 버린다(파일 도중 읽기 오류면 이미 합친 줄은 두고 표시는 옮기지 않는다 — 다시 보내도 서버가 합친다). 파일 정렬은 경로 **글자 전체**로 비교하고 Windows에서는 글자마다 대문자로 바꿔 비교한다(Java `WindowsPath.compareTo`; Rust `Path`의 순서는 단계별이라 다르다).
- [ ] **Step 4:** PASS. **Step 5: Commit** — `feat(worker-rs): Claude 사용량 수집`

### Task 7: 삭제·잠금 함수 넓히기

**Files:**
- Modify: `worker-rs/src/worktree.rs`, `worker-rs/src/repo.rs`
- Create: `worker-rs/tests/worktree_discard.rs`

**Interfaces:**
- Produces:
```rust
// repo.rs — 기다리지 않음, .last-used를 만들거나 고치지 않음. None = 사용 중
pub fn try_with_repo_lock<T>(&self, key: &str, f: impl FnOnce() -> Result<T, String>) -> Result<Option<T>, String>;
// worktree.rs
pub enum WorktreeKind { Task, Deploy, Design, PatchBefore, PatchAfter }
pub fn parse_kind(dir_name: &str) -> Option<(WorktreeKind, i64)>;
pub enum Discard { Removed, Absent, GitLocked }
impl Worktrees { pub fn discard_under_lock(&self, cache: &GitCache, local_key: &str, kind: WorktreeKind, task_id: i64, branch_prefix: &str) -> Result<Discard, String>; }
pub fn discard_ref_under_lock(cache: &GitCache, ref_dir: &Path, cache_dir: Option<&Path>) -> Result<Discard, String>;
pub struct Deleted { pub freed_bytes: u64, pub failures: usize, pub first_error: Option<io::Error> }
pub fn delete_tree_counted(path: &Path) -> Deleted;                          // 일반 파일 크기만 셈
```
  `discard_kind`의 잠금 안 본문이 `discard_under_lock`으로, `delete_tree`가 `delete_tree_counted`를 부르는 얇은 함수로 바뀐다.

- [ ] **Step 1: 실패하는 시험:** `try_lock_returns_none_while_held_and_leaves_no_last_used_marker`, `try_lock_creates_the_lock_file_and_never_deletes_it`, `job-worktree-names.json` 전 사례, `counted_delete_sums_regular_files_and_skips_link_targets`, `ref_without_a_cache_is_deleted_without_git`, `ref_with_a_git_lock_stays`, `an_unreadable_git_entry_counts_as_locked`(`.git`이 폴더 → 잠김; `cfg(unix)`에서는 `.git`의 부모가 파일인 경로도 잠김).
- [ ] **Step 2:** FAIL. **Step 3:** 구현한다. `is_git_locked`는 `.git`과 `locked` 둘 다 `NotFound`일 때만 "없음"으로 본다.
- [ ] **Step 4:** 전체 PASS. `git diff --stat -- worker-rs/tests/worktree.rs worker-rs/tests/repo.rs worker-rs/tests/deploy.rs worker-rs/tests/close.rs worker-rs/tests/remote_tip.rs`에 Task 3의 한 줄 말고 변경이 없어야 한다.
- [ ] **Step 5: Commit** — `refactor(worker-rs): 잠금 안 삭제와 비차단 레포 잠금을 꺼냄`

### Task 8: worktree 정리

**Files:**
- Create: `worker-rs/src/jobs/fsview.rs`, `src/jobs/worktrees.rs`, `worker-rs/tests/common/tree.rs`(사례의 `setup` 실행기와 `remaining` 수집기), `worker-rs/tests/jobs_worktrees.rs`
- Modify: `src/jobs/mod.rs`, `tests/common/mod.rs`

**Interfaces:**
- Consumes: Task 2 사례, Task 7 함수, `WorktreeCleanupConfig`.
- Produces:
```rust
// fsview.rs
pub enum Presence { Exists, Absent, Unknown }
pub fn presence_no_follow(p: &Path) -> Presence;  pub fn presence_following(p: &Path) -> Presence;
pub fn is_plain_dir(p: &Path) -> bool;                                       // 링크·정션이면 false
pub fn plain_dirs(dir: &Path) -> io::Result<Vec<PathBuf>>;                   // 이름순
pub fn guarded_root(configured: &Path, home: &Path, what: &str) -> Result<Option<PathBuf>, String>; // None = 폴더 없음, Err = 홈·루트
pub fn try_job_lock(file: &Path) -> io::Result<Option<File>>;                // CREATE|WRITE, 비차단 배타
// worktrees.rs
pub enum Outcome { Removed, Active, TooNew, Busy, GitLocked, Unknown, Failed }
pub enum Round { Skipped(String), Done(Vec<(PathBuf, Outcome)>) }
pub type ActiveLookup<'a> = &'a dyn Fn() -> Result<HashSet<i64>, String>;
pub fn run_once(cfg: &WorktreeCleanupConfig, cache: &GitCache, home: &Path, active: ActiveLookup, now: SystemTime) -> Result<Round, String>;
pub fn judge_only(cfg: &WorktreeCleanupConfig, repos_dir: &Path, home: &Path, active: &HashSet<i64>, now: SystemTime) -> Result<Vec<(PathBuf, Outcome)>, String>; // 잠금·삭제 없음
pub fn summary(done: &[(PathBuf, Outcome)], retention_days: u32, elapsed_ms: u128) -> String;
```

- [ ] **Step 1: 실패하는 시험:** `job-worktree-cleanup.json` 전 사례(사례 수 고정), `summary` 줄, `judge_only_changes_nothing`(모든 사례에서 `judge_only` 앞뒤의 `remaining`과 수정 시각이 같고 `.worktree-cleanup.lock`이 생기지 않음), `rejudges_inside_the_repo_lock`(잠금을 쥔 스레드가 폴더를 새로 만든 뒤 놓으면 `TooNew`), `refuses_the_home_folder`.
- [ ] **Step 2:** FAIL. **Step 3: 구현한다.** 링크를 푼 경로(`canonicalize`)는 비교에만 쓴다. Windows에서 `\\?\`로 시작해 `git worktree remove`가 받지 못하므로 git과 삭제에는 설정에서 이은 경로를 쓴다. 참조 폴더의 원본 찾기는 Java `WorktreeCleanupPlanner.refSourceKey`의 조건을 모두 지킨다.
- [ ] **Step 4:** PASS. **Step 5: Commit** — `feat(worker-rs): worktree 보존 기간 정리`

### Task 9: 레포 캐시 정리

**Files:**
- Create: `worker-rs/src/jobs/repo_cache.rs`, `worker-rs/tests/jobs_repo_cache.rs`
- Modify: `src/jobs/mod.rs`

**Interfaces:**
- Consumes: `fsview`, `GitCache::try_with_repo_lock`, `worktree::delete_tree_counted`, `RepoCacheConfig`.
- Produces:
```rust
pub enum Outcome { Deleted, Recent, Busy, Worktree, Unknown, Failed }
pub struct Report { pub outcomes: Vec<(String, Outcome)>, pub holders: Vec<(String, Vec<String>)>, pub freed_bytes: u64, pub trash_left: usize }
pub fn run_once(cfg: &RepoCacheConfig, cache: &GitCache, home: &Path, now: SystemTime) -> Result<Option<Report>, String>;  // None = 다른 워커가 정리 중
pub fn judge_only(cfg: &RepoCacheConfig, repos_dir: &Path, home: &Path, now: SystemTime) -> Result<Report, String>;       // 지울 것은 Deleted로 표시만
pub fn summary(r: &Report, unused_days: u32, elapsed_ms: u128) -> String;
pub fn human_bytes(n: u64) -> String;  pub fn abbreviate(items: &[String]) -> String;
```

- [ ] **Step 1: 실패하는 시험:** `job-repo-cache-cleanup.json` 전 사례, `job-summaries.json`의 레포 줄·크기·줄임, `judge_only_changes_nothing`(`.trash`·`.repo-cache-cleanup.lock`이 생기지 않음), `a_cache_that_cannot_be_moved_stays_whole`(`cfg(windows)`: 캐시 안 파일을 공유 없이 연 채 회차 → `Failed`, 캐시 그대로), `a_linked_owner_is_skipped`·`a_linked_trash_folder_fails_the_round`(둘 다 링크 너머가 그대로), `the_lock_file_survives_and_the_marker_goes`, `an_undeletable_trash_entry_is_counted_and_retried`.
- [ ] **Step 2:** FAIL. **Step 3: 구현한다.** Java `judge`·`lastUsed`·`liveWorktrees`·`unconfirmedAbsence`·`requireCacheUnder`의 순서와 조건 그대로. 휴지통 이름은 `{a}+{b}-{epoch 밀리}`. 옮기기는 `std::fs::rename` 한 번이고 실패하면 복사로 대신하지 않는다.
- [ ] **Step 4:** PASS. **Step 5: Commit** — `feat(worker-rs): 안 쓰는 레포 캐시 정리`

### Task 10: 스케줄과 실행 연결

**Files:**
- Create: `worker-rs/src/jobs/schedule.rs`, `worker-rs/tests/jobs_run.rs`
- Modify: `worker-rs/src/jobs/mod.rs`, `worker-rs/src/runner.rs`

**Interfaces:**
- Consumes: Task 5·6·8·9의 `run_once`.
- Produces:
```rust
// schedule.rs
pub fn next_daily(now: OffsetDateTime, at: DailyAt) -> OffsetDateTime;       // now보다 뒤의 첫 시각, now의 오프셋 기준
pub trait Clock: Send + Sync { fn wall(&self) -> OffsetDateTime; fn mono(&self) -> Instant; }   // 제품 구현 SystemClock
// mod.rs
pub struct JobsContext { pub cfg: JobsConfig, pub worker_id: String, pub api_base_url: String, pub api_key: String, pub deploy: Option<DeployConfig>,
    pub docker_setup: Option<DockerSetup>, pub cache: GitCache, pub home: PathBuf, pub env: HashMap<String, String>, pub hostname: String, pub clock: Arc<dyn Clock> }
pub fn spawn(ctx: JobsContext, stop: Arc<AtomicBool>) -> JobThreads;
impl JobThreads { pub fn wait_up_to(self, max: Duration); }                   // 끝나지 않은 스레드는 두고 돌아온다
pub fn startup_lines(cfg: &JobsConfig) -> Vec<StartupLine>;
```

- [ ] **Step 1: 실패하는 시험** `tests/jobs_run.rs`(짧은 간격, 가짜 시계):
  - `next_daily` 표: 02:29:59 → 오늘 02:30, 02:30:00 → 내일, 23:59 → 내일.
  - `first_runs_wait_like_java`: 대조·정리는 한 주기 뒤, 사용량은 `first_delay` 뒤.
  - `daily_job_runs_once_after_a_clock_jump`: 시계를 02:00에서 09:00으로 옮기면 한 번 돌고 다음은 내일 02:30.
  - `cleanups_run_one_after_another`: worktree 정리가 03:00을 넘겨 끝나면 레포 캐시가 이어서 돈다.
  - `a_panicking_round_does_not_stop_the_worker`: 첫 회차에 panic을 일으키는 `DockerSetup` → 다음 회차가 돌고, 같은 시간 동안 하트비트와 claim 요청이 계속 온다.
  - `a_stuck_docker_does_not_delay_usage`: 가짜 도커 `sleepMs` 동안 사용량 묶음이 도착.
  - `shutdown_does_not_wait_for_a_long_job`: 도는 회차가 30초짜리일 때 `run_with`가 6초 안에 돌아온다.
  - `no_jobs_starts_no_thread_and_adds_no_request`: 목록이 비면 `/worker/deployed-tasks`·사용량 요청 0건, 시작 줄이 지금과 바이트까지 같다.
  - `reconcile_logs_first_success_then_hourly`: 문구 `reconcile: 확인 N · 보고 N · 모름 N`.
- [ ] **Step 2:** FAIL.
- [ ] **Step 3: 구현한다.** 묶음마다 스레드 하나(도커: 대조·정리 / 사용량 / 삭제: worktree·캐시), 맡은 작업이 없으면 만들지 않는다. 회차마다 `catch_unwind`로 감싸 `주기 작업 <이름> 회차가 중단됨(다음 주기에 다시)`를 경고한다. 스레드는 `thread::scope` 밖에서 자기 값을 들고 돌고, `run_with`는 세 스레드가 끝난 뒤 `wait_up_to(5초)`만 기다린다. `Docker`는 회차 안에서 `DeployRuntime::new`와 같은 방법으로 만든다(만들다 난 panic도 그 회차에서 막힌다). 시작 줄은 목록이 비지 않을 때만 `worker-rs started: id=… kinds=…` 끝에 ` jobs=A,B`를 붙이고, 꺼진 작업마다 `주기 작업 꺼짐: <이름>(<이유>)`, 사용량을 맡으면 `사용량 전송 주소: <주소>`를 적는다.
- [ ] **Step 4:** 전체 PASS. **Step 5: Commit** — `feat(worker-rs): 주기 작업 스레드 연결`

### Task 11: 읽기 전용 점검 도구

**Files:**
- Create: `worker-rs/src/bin/jobs_check.rs`, `worker-rs/tests/jobs_check_bin.rs`
- Modify: `worker-rs/Cargo.toml`(`[[bin]] name = "netis-jobs-check"`, 기능 플래그 없음)

**Interfaces:**
- Consumes: `JobsConfig::load`, `worktrees::judge_only`, `repo_cache::judge_only`, `docker_gc::collect`, `ApiClient::{active_worktree_tasks, deployed_tasks}`.
- Produces: `netis-jobs-check worktrees|repos|docker`. 환경 변수는 워커와 같다(`API_BASE_URL`·`WORKER_API_KEY`는 필수, `WORKER_ID` 기본 `jobs-check`, `DEPLOY_DNS_OWNER_ID`는 `docker`에서 DNS를 쓸 때 필수). 항목마다 `<판단>  <경로 또는 이름>` 한 줄, 마지막에 Java 요약과 같은 칸의 줄 앞에 `[점검 — 지우지 않음] `. 종료 코드 0 정상, 2 오류. `worktrees`는 진행 중 목록을, `docker`는 배포 목록을 못 받으면 2로 끝난다. 고른 작업이 `…_ENABLED=false`로 꺼져 있으면 이유를 적고 2로 끝난다.

- [ ] **Step 1: 실패하는 시험:** `worktrees_lists_verdicts_and_deletes_nothing`, `repos_creates_no_file`, `docker_only_reads`(가짜 도커 기록의 첫 인자가 `ps`·`images`·`inspect`뿐, Cloudflare는 `GET`만), `a_failed_protected_list_exits_2`, `the_api_key_is_never_printed`.
- [ ] **Step 2:** FAIL. **Step 3:** 구현한다. **Step 4:** PASS. **Step 5: Commit** — `feat(worker-rs): 주기 작업 점검 도구`

### Task 12: 시작 스크립트

**Files:**
- Modify: `scripts/public-proc.ps1`, `scripts/start-public.ps1`, `scripts/tests/public-proc.test.ps1`

**Interfaces:**
- Produces(모두 `public-proc.ps1`의 순수 함수, PowerShell 5.1):
```powershell
function Resolve-WorkerJobs([string]$List, [string]$RsEnabled)   # -> @{ Jobs = [string[]]; Unknown = [string[]] }  Jobs는 정해진 순서, RsEnabled가 'true'가 아니면 Jobs 빈 배열
function Get-JavaJobEnv([string[]]$Jobs)                          # -> hashtable: 맡긴 작업의 *_ENABLED = 'false'
function Get-UnownedJobs([string[]]$Jobs, [string]$JavaEnabled, [hashtable]$Flags)  # Java가 꺼졌을 때 아무도 안 맡는 작업. Flags의 false/off/no/0은 뺌
function Write-JobsRecord([string]$RunDir, [string]$Name, [string[]]$Jobs)          # .run\<Name>.jobs
function Test-JobsRecordStale([string]$RunDir, [string]$Name, [string[]]$Jobs)      # 기록이 없으면 빈 목록으로 비교
```

- [ ] **Step 1: 실패하는 시험**을 `public-proc.test.ps1`에 더한다:
  - ` reconcile, DOCKER_GC,,docker_gc` + `true` → `RECONCILE,DOCKER_GC`, 모르는 이름 없음.
  - `USAGE,WORKTREE_CLEANP` → Jobs `USAGE`, Unknown `WORKTREE_CLEANP`.
  - `USAGE` + 빈 값·`false` → Jobs 빈 배열. 빈 목록 → 둘 다 빈 배열.
  - `Get-JavaJobEnv 'RECONCILE','USAGE'` → 키가 정확히 `DEPLOY_RECONCILE_ENABLED`·`USAGE_COLLECT_ENABLED`, 다섯 이름 전부의 짝.
  - `Get-UnownedJobs`: Java `false` + 네 작업 → 남은 하나; 그 작업의 플래그가 `false` → 빈 배열; Java 빈 값 → 빈 배열.
  - `Test-JobsRecordStale`: 같음·다름·기록 없음+빈 목록·기록 없음+목록 있음.
- [ ] **Step 2:** `powershell -NoProfile -ExecutionPolicy Bypass -File scripts\tests\public-proc.test.ps1` → FAIL.
- [ ] **Step 3: 함수와 연결을 쓴다.** `start-public.ps1`에서:
  - `-WithWorkers` 블록 맨 앞에서 목록을 풀고, 모르는 이름은 `[warn] WORKER_RS_JOBS: unknown job ignored (the Java worker keeps it): X`.
  - Java 워커 환경에 `Get-JavaJobEnv` 결과를 더한다. `worker-rs`에는 `WORKER_JOBS`(쉼표로 이은 목록)를 넘긴다.
  - `WORKER_JAVA_ENABLED`가 `false`면 Java 워커를 띄우지 않고 `[off]  worker: WORKER_JAVA_ENABLED=false`. 이미 떠 있으면 `[warn] worker: still running although WORKER_JAVA_ENABLED=false - .\scripts\stop-public.ps1 -Only worker`. 인터뷰 서비스와 `worker-rs`는 그대로 띄운다.
  - 주인 없는 작업이 있으면 `[FAIL] jobs without an owner: X`와 `$failed += 'jobs'`(스크립트는 끝까지 돌고 종료 코드 1).
  - 띄운 뒤 `Write-JobsRecord`, `[skip]`일 때 `Test-JobsRecordStale`이면 `[warn] <이름>: started with other WORKER_RS_JOBS - restart worker and worker-rs together`.
  - 머리말의 설정 설명에 `WORKER_RS_JOBS`·`WORKER_JAVA_ENABLED`를 더한다.
- [ ] **Step 4:** 시험 → `ALL PASS`. `start-public.ps1`은 실행하지 않고 구문만 확인한다: `powershell -NoProfile -Command "[void][scriptblock]::Create((Get-Content scripts\start-public.ps1 -Raw))"` → 오류 없음. 파일의 줄끝과 인코딩(ASCII 문구)이 그대로인지 본다.
- [ ] **Step 5: Commit** — `feat(scripts): 주기 작업 담당 목록과 Java 워커 끄기 스위치`

### Task 13: 문서

**Files:** Modify `CLAUDE.md`, `docs/rust-pilot/README.md`, `worker-rs/README.md`

- [ ] **Step 1:** 스펙 §9의 항목을 쓴다. `docs/rust-pilot/README.md`의 "계속 Java가 하는 것: 상태 대조…"와 "Rust가 종료를 맡는 동안에도 … Java다" 두 문장을 "`WORKER_RS_JOBS`에 있으면 Rust, 없으면 Java"로 바꾸고, 스펙 §8의 단계 표·되돌리기·점검 도구 실행 명령(`public.env`를 읽는 PowerShell 블록)을 넣는다. `worker-rs/README.md`에는 Task 3의 환경 변수 표, Java와 다른 점(스펙 §5.2·§5.3과 Task 4의 두 가지), 잠금·상태 파일을 Java와 함께 쓴다는 점을 적는다. `CLAUDE.md`에는 이 PC의 담당과 스위치, "Java 주기 작업을 바꾸는 PR은 같은 PR에서 `worker-rs`도 맞춘다", 계약 갱신 명령에 `--tests '*WorkerRsJobsCasesTest' --tests '*WorkerRsCleanupCasesTest'`를 더한다.
- [ ] **Step 2:** `grep -rn "어느 설정에서도" CLAUDE.md docs/rust-pilot/README.md`로 낡은 문장이 남지 않았는지 본다.
- [ ] **Step 3: Commit** — `docs: 주기 작업 이식 — 스위치·켜는 순서·Java와 다른 점`

### Task 14: 실제 기록 대조와 전체 확인 (메인 세션)

**Files:**
- Create: `src/test/java/com/hamonsoft/netismaker/workerdaemon/ClaudeUsageRealCheck.java`, `worker-rs/tests/usage_real_check.rs`

**Interfaces:** 둘 다 환경 변수 `USAGE_CHECK_PROJECTS`(고정 복사본의 `projects` 부모, `CLAUDE_CONFIG_DIR`로 넘김)와 `USAGE_CHECK_OUT`이 있을 때만 돈다(없으면 건너뜀). 각자 새 임시 홈과 자기 프로세스 안의 수신기를 쓰고 `budgetHit`가 아닐 때까지 회차를 되풀이한 뒤, 키별 마지막 이벤트를 키 순서로 `USAGE_CHECK_OUT`에 한 줄씩, 회차별 결과 칸 합계를 끝줄에 쓴다. 설정은 `include-direct=true`, 시작일·PC 이름은 둘이 같은 값. `symphony-roots`에는 실제 `~/netis-maker` 경로를 **글자로만** 넣는다(폴더에는 손대지 않음) — 임시 홈만 쓰면 모든 줄이 직접 사용으로 나뉘어 구분 규칙이 대조되지 않는다.

`usage_real_check.rs`에는 읽기만 하는 시험이 하나 더 있다(`USAGE_CHECK_STATE`가 있을 때만): 라이브 상태 파일의 사본과 실제 기록 폴더의 크기·수정 시각을 비교해 `바뀌지 않음 N / 이어 읽기 N / 처음부터 N`을 찍는다.

- [ ] **Step 1:** 두 시험을 쓰고 작은 지어낸 폴더로 두 출력이 같은 것을 본다. 커밋 — `test: 실제 사용량 기록 대조 도구`.
- [ ] **Step 2:** 이 PC의 `~/.claude/projects`(약 4.3GB, 여유 87GB)를 스크래치 폴더로 복사하고 Java·Rust를 차례로 돌려 `diff`가 비는지 본다. 다르면 줄 단위 원인을 찾아 Task 1 사례에 지어낸 줄로 더하고 고친다. 실제 줄은 사례·커밋·보고에 옮기지 않는다. 두 구분(Symphony·직접)이 모두 0보다 큰지 본다. Rust의 최대 상주 메모리와 걸린 시간도 적는다. 이어 상태 파일 사본으로 읽기 전용 시험을 돌린다: 거의 모두 "바뀌지 않음"이고 "처음부터"가 0이어야 한다(아니면 2단계를 켤 때 4.3GB를 다시 읽는다).
- [ ] **Step 3:** 복사본과 출력 파일을 지운다.
- [ ] **Step 4:** 전체 확인: Global Constraints의 Rust 명령, `./gradlew test --no-daemon`, 스크립트 시험, `cd usage-rs && cargo test --locked --features test-bins`는 바꾸지 않았으므로 생략한다.
- [ ] **Step 5:** 새 검토자에게 브랜치 전체 검토를 맡기고, 지적을 반영한 뒤 PR은 사용자 승인을 받아 만든다.
