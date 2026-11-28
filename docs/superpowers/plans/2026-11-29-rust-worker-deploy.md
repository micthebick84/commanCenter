# Rust 워커 2단계(배포·배포 중지) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** `worker-rs`가 DEPLOY·UNDEPLOY 작업을 Java 워커와 같은 결과(이름·태그·주소·로그·실패 사유)로 처리하고, 두 구현이 배포 범위까지 계약 파일로 묶인다.

**Architecture:** 1단계의 뼈대(폴링·보고·git 캐시·claude 실행·프로세스 실행) 위에 배포 모듈을 얹는다. 동작의 기준은 Java 코드이고, 순수 로직(Dockerfile 후처리·인자 조립·이스케이프·판정)은 Java가 만든 사례 파일로 고정한다. 외부 도구(docker·claude·Cloudflare)는 실행 파일 경로·API 주소를 주입할 수 있게 해 가짜로 시험한다.

**Tech Stack:** Rust 1.100.1(`x86_64-pc-windows-gnu`), 기존 의존성 + zip 읽기 크레이트(순수 Rust 압축 해제) + `native-tls`(Windows 바인딩 버전 고정). Java 21·JUnit(계약 시험), PowerShell 5.1, GitHub Actions.

**Spec:** `docs/superpowers/specs/2026-11-29-rust-worker-deploy-design.md` (1단계 스펙: `docs/superpowers/specs/2026-11-28-rust-worker-skeleton-design.md`)

## Global Constraints

- **Java 코드가 기준**: "Java와 같게"인 동작은 해당 Java 파일을 읽고 옮긴다. 스펙 요약과 Java가 다르면 Java를 따른다. 예외는 스펙이 "Java와 다르게"라고 적은 것뿐: 포트 충돌 재시도(스펙 §7), 비밀 표시 env 값 가리기(스펙 §2), 그리고 1단계의 두 가지.
- 기준 파일(`src/main/java/com/hamonsoft/netismaker/workerdaemon/`): `WorkerMainLoop.java`(`processDeploy`·`processUndeploy`·`safePostDeployFailure`·`cleanStaleDeployOverrides`), `DeployService.java`, `DeployPrebuilder.java`, `PrebuildProperties.java`, `ProcessRunner.java`, `WorktreeService.java`(`createForDeploy`·`discard`), `GitRepoCache.java`(`fetchOnly`), `ClaudeExecAdapter.java`(`buildCommand`), `deploy/*.java`. 설정 기본값은 `src/main/resources/application-worker.yml`과 `WorkerProperties.java`.
- 의존성은 C 컴파일러 없이 빌드되는 것만. TLS는 `ureq`의 `native-tls` 기능 + **`native-tls = "=0.2.14"`, `schannel = "=0.1.27"` 고정**(더 새 버전은 이 PC에서 빌드되지 않는다 — `Cargo.toml`에 이유를 주석으로). 워커↔API는 계속 `http://`만.
- 구현 종류 집합은 이 계획의 **마지막 Rust 작업(Task 12)에서만** `{ANALYSIS, DEPLOY, UNDEPLOY}`로 넓힌다. 그 전 작업은 `contract::IMPLEMENTED_KINDS`를 건드리지 않는다. claim 요청의 `supports=deployOverrides`는 설정된 종류에 `DEPLOY`가 있을 때만 붙인다.
- 비밀: claim의 env 값·덮어쓰기 항목 값·Cloudflare 토큰은 로그·오류 문구·디버그 출력·계약 파일·시험 실패 메시지 어디에도 나가지 않는다. 계약 파일과 시험에는 가짜 값만(`db.example.test`, `fake-password-123` 등). 실제 고객·현장 이름, 사내 IP, 사용자 이름이 든 경로 금지(공개 저장소).
- 로그 줄·실패 사유 문구는 Java와 글자까지 같게(예외 종류 접두어 포함). 문자열 길이·자르기는 UTF-16 단위, 정규식은 Java 의미(1단계 Global Constraints와 같다).
- 시험은 실제 docker·실제 claude·실제 Cloudflare·실제 홈·`%USERPROFILE%\netis-maker`·포트 8090을 건드리지 않는다. 가짜 실행 파일과 `127.0.0.1`의 임시 포트만 쓴다. 시험 뒤 남는 프로세스가 없어야 한다.
- 작업 폴더는 이 worktree뿐. `scripts\start-public.ps1`·`stop-public.ps1`은 실행 금지(라이브 스택) — 고치고, 문법 확인하고, `scripts\tests\public-proc.test.ps1`만 돌린다. 스크립트는 ASCII만.
- 명령 환경: Git Bash에서 `export PATH="$HOME/.cargo/bin:$PATH"` 뒤 `worker-rs/`에서 `cargo fmt --check && cargo clippy --all-targets --features test-bins -- -D warnings && cargo clippy --all-targets -- -D warnings && cargo test --locked --features test-bins`. Gradle은 worktree 루트에서 `./gradlew test --tests '<패턴>' --no-daemon`(`gradlew --stop` 금지). 계약 파일 갱신은 `-Dcontract.update=true`.
- 푸시·PR·라이브 설정 변경은 이 계획의 범위 밖(사용자에게 따로 묻는다).
- 커밋 메시지 끝: `Co-Authored-By: Claude Fable 5.2 <noreply@anthropic.com>`.

## Review Focus

- claim에 실린 평문 비밀번호가 실패 경로(claim 파싱 오류, 도커 실행 실패의 명령 되비침, 프로세스 오류 문구, 패닉 메시지)로 새는 것 — 각 경로에 가짜 비밀을 넣고 출력에 없음을 단언(Task 3·4·9·11).
- 포트 충돌 재시도가 다른 실패까지 다시 시도하거나, 재시도 사이에 남은 컨테이너를 지우지 않는 것(Task 9).
- 배포가 실패·시간 초과·패닉으로 끝날 때 덮어쓰기 사본 폴더가 남는 것, 성공인데 배포 worktree가 남는 것(Task 11).
- DNS 등록이 실패했는데 컨테이너가 떠 있는 채 실패 보고되는 것(Task 11).
- 줄 단위 출력 콜백이 긴 줄·CR만 있는 진행 표시·깨진 UTF-8에서 멈추거나 패닉하는 것, 자식이 끝난 뒤에도 콜백이 불리는 것(Task 4).
- 기동 때 남은 사본 정리가 진행 중 목록을 못 받았는데 지우는 것(Task 8).
- 설정된 종류에 `DEPLOY`가 없는데 `supports`를 보내거나, 배포 설정 검사 실패가 분석 전용 설정의 기동까지 막는 것(Task 3·12).

---

## 파일 구조 (worker-rs/src)

```
dto.rs config.rs api.rs contract.rs mask.rs proc.rs repo.rs claude.rs runner.rs   # 기존 — 확장
worktree.rs        # 배포 worktree 만들기·치우기, 정션을 따라가지 않는 삭제 (Task 5)
dockerfile.rs      # Dockerfile 해석·후처리, 프롬프트 조립 (Task 6)
prebuild.rs        # 미리 빌드 (Task 7)
overrides.rs       # WAR properties 덮어쓰기, 사본 폴더 (Task 8)
docker.rs          # 도커 명령·포트·헬스체크·공개 주소 이름 (Task 9)
dns.rs             # Cloudflare 등록·삭제 (Task 10)
deploy.rs          # 배포·배포 중지 흐름 (Task 11)
bin/fake_docker.rs # 시험용 가짜 docker (Task 9)
```

---

### Task 1: 계약 확장 — 통신 본문과 문구

**Files:**
- Modify: `src/test/java/com/hamonsoft/netismaker/contract/WorkerRsContractTest.java`
- Create: `worker-rs/contract/{claim-deploy.json, claim-deploy-overrides.json, claim-deploy-override-error.json, claim-undeploy.json, result-deployed.json, result-deploy-failed.json, result-undeployed.json, deploy-log-chunk.json, active-worktree-tasks.json, dockerfile-prompt.txt, deploy-texts.json}`
- Modify: `worker-rs/contract/constants.json`(추가 키)

**Interfaces:**
- Produces:
  - `claim-deploy.json`: `WorkerTaskResponse.forDeploy(task, new PrebuildSpec("mvn -o -q package", "target/*.war", "jdk8-maven"))` — id 9000001, repo `acme/widgets`, head 브랜치 `feature/x`, head sha 40자 가짜, `envVars` 둘(`{"key":"APP_MODE","value":"dev","secret":false}`, `{"key":"DB_PASSWORD","value":"fake-password-123","secret":true}`), `gitUrl` null. API 매퍼 모양(null 칸 포함).
  - `claim-deploy-overrides.json`: 위에 `deployOverrides` = env 둘(하나는 secret), files 하나(`WEB-INF/classes/app.properties`, 항목 둘 — 순서 보존), summary `"netis@db.example.test:3306/netis"`, error null.
  - `claim-deploy-override-error.json`: `DeployOverrides.failed("배포 덮어쓰기 준비 실패: IllegalStateException")`.
  - `claim-undeploy.json`: `forUndeploy`.
  - `result-deployed.json`·`result-deploy-failed.json`·`result-undeployed.json`: `WorkerResultRequest.deployed(...)`·`deployFailed(...)`·`undeployed(...)`를 1단계 `requestBody` 방식(null 없는 최소 모양, 양방향 확인)으로.
  - `deploy-log-chunk.json`: `{"seq":3,"content":"Step 1/5 : FROM tomcat:9\n"}`. `active-worktree-tasks.json`: `[{"id":5,"status":"DEPLOYING"},{"id":6,"status":"IMPLEMENTING"}]`(응답 모양).
  - `dockerfile-prompt.txt`: `application-worker.yml`의 `netis-maker.worker.deploy.dockerfile-prompt-template` 원문.
  - `deploy-texts.json`: `{"rules":{"noBuild":…,"configOverride":…,"regenerate":…(이미지 이름 자리표시자 포함 여부는 Java 그대로),"prebuildSection":…}, "blocks":{"javaLocale":…,"artifactCopy":…,"configOverrideTomcat7":…,"configOverrideTomcat8":…,"dockerignorePrebuild":…}, "startupFailureMarkers":[…], "fragments":[{"file":"<Java 소스 상대 경로>","text":"<소스에 그대로 있는 문구 조각>"}…]}` — `rules`·`blocks`·`startupFailureMarkers`는 Java 상수·정적 함수에서(필요하면 패키지 안 공개로), `fragments`는 `DeployService`·`LocalDockerTarget`·`DnsRegisteringDeployTarget`·`DeployPrebuilder`·`WorkerMainLoop`·`ProcessRunner`의 로그 줄·실패 사유 리터럴 전부(스펙 §2·§3·§4·§6·§7·§8에 나오는 것, 최소 45개).
  - `constants.json` 추가: `"deployDefaults":{"portRange":"19000-19099","defaultPort":8080,"buildTimeoutMinutes":30,"dockerfileTimeoutMinutes":10,"prebuildTimeoutMinutes":20,"healthcheckSeconds":15,"readinessSeconds":40,"readinessPath":"/","publicNetwork":"netis-deploy"}`(Java 설정 기본값에서 읽어서), `"deployOverrideContainerDir":"/opt/netis-override"`, `"imageDirArtifact":"/opt/netis-artifact"`.

- [ ] **Step 1: 시험 추가** — 기존 방식대로 "실제 클래스에서 만든 내용 == 파일". 새 시험: `deployClaimsMatchFactories`, `deployResultBodiesAreReadableAndStable`, `deployLogChunkAndActiveTasksShapes`, `dockerfilePromptMatchesWorkerYml`, `deployTextsMatchJavaConstants`, `deployTextFragmentsExistInJavaSources`(각 조각이 그 소스 파일 본문에 `contains` — 없으면 어떤 조각이 사라졌는지 메시지에), `deployDefaultsMatchWorkerProperties`.
- [ ] **Step 2: 실패 확인** — `./gradlew test --tests '*WorkerRsContractTest' --no-daemon` → 새 시험 FAIL(파일 없음).
- [ ] **Step 3: 파일 생성** — `-Dcontract.update=true`로 만들고 내용을 읽어 가짜 값만 있는지 확인. `fragments`는 소스를 읽어 직접 목록을 만든다(자동 추출 아님).
- [ ] **Step 4: 통과 확인** — 속성 없이 PASS. 기존 7개 시험과 기존 골든 파일은 `constants.json`의 키 추가 외에 그대로. `cd worker-rs && cargo test --locked --features test-bins`도 PASS(1단계 Rust 시험이 `constants.json` 추가 키에 깨지지 않음).
- [ ] **Step 5: Commit** — `test(contract): deploy wire bodies and texts for worker-rs`

---

### Task 2: 계약 확장 — 순수 함수 사례

**Files:**
- Modify: `WorkerRsContractTest.java`(또는 같은 패키지에 `WorkerRsDeployCasesTest.java` 신설), 필요한 Java 파일의 가시성·순수 함수 추출(스펙 §10의 허용 범위)
- Create: `worker-rs/contract/cases/{dockerfile.json, properties.json, docker-args.json, ports.json, readiness.json, public-route.json, prebuild.json, command-echo.json, process-errors.json}`

**Interfaces:**
- Produces(모두 `[{ "name", "input": {…}, "expected": … }]` 꼴, 입력은 가짜 값):
  - `dockerfile.json`: `parseBaseImages`(다단계·별칭·`scratch`·`$` 변수·`--platform`), `parseExposedPort`(없음·`8080/tcp`·주석·소문자 `expose`), `appendJavaLocale`(이미 있음/없음), `touchesTomcatContext`, `finalStageImage`+`tomcatMajor`(7·8·9·10, tomcat 아님), `appendConfigOverride`(tomcat 7·9, 마지막 `USER` 복원), 납품 복사 블록 붙이기, 프롬프트 조립(`buildDockerfilePrompt` + 미리 빌드 절·규칙·다시 생성 절의 조합 4가지).
  - `properties.json`: `WarPropertiesOverride`의 이스케이프(키·값 각각: 공백, `= : # !`, 역슬래시, 탭·개행, 한글·이모지 → `\uXXXX`)와 블록 조립(원본이 개행으로 끝남/안 끝남/빈 파일, 중복 키).
  - `docker-args.json`: `buildCommand`(라벨·빌드 인자 순서), `buildRunArgs`·`buildCreateArgs`(env·공개 모드 라벨 포함/미포함), `buildCopyArgs`(구분자는 `<SEP>` 자리표시자).
  - `ports.json`: `PortAllocator.allocateFor`(원격 데몬 = 바인드 시험 없음: 범위·게시된 포트 집합 → 고른 포트/범위 소진 오류 문구), `docker ps` 포트 줄 해석.
  - `readiness.json`: `judgeReadiness`(코드·로그 조합), `startupFailureMarker`, `classifyManifestInspect`, 컨테이너 상태 줄 해석.
  - `public-route.json`: 호스트 이름·주소·Traefik 라벨·`taskIdOf` 되읽기·접미어 검증.
  - `prebuild.json`: `toolchainEnv`(Windows 꼴·유닉스 꼴 둘 다), `shellCommand(cmd, true/false)`, 시간 초과 표기(`N분`/`N초`), 꼬리 자르기.
  - `command-echo.json`: 명령 되비침의 `-e`·`--env`·`--env=` 값 가림(`ProcessRunner.describe`와 배포 로그용 되비침 — 후자는 `LocalDockerTarget.deploy` 안의 줄을 정적 함수로 추출).
  - `process-errors.json`: `process failed (<코드>): <가린 명령>\n--- output ---\n<꼬리 2000자>`와 `process timeout (<N>s): <가린 명령>` 문구 조립.

- [ ] **Step 1: 시험 작성** — 사례마다 Java 함수를 불러 `expected`를 만들고 파일과 비교(갱신 모드 지원). OS에 따라 달라지는 출력은 인자로 두 경우를 모두 만들거나 `<SEP>`로 바꿔 저장.
- [ ] **Step 2: 추출** — 사례를 만들 수 없는 인라인 로직만 동작 불변으로 정적 함수로 뺀다. 뺀 곳마다 기존 Java 시험(`workerdaemon/**`, `workerdaemon/deploy/**`)을 돌려 통과 확인: `./gradlew test --tests 'com.hamonsoft.netismaker.workerdaemon.*' --no-daemon`.
- [ ] **Step 3: 파일 생성·확인** — `-Dcontract.update=true`, 내용 검토(가짜 값, CR 없음).
- [ ] **Step 4: 통과 확인** — 속성 없이 계약 시험 PASS, 위 worker 패키지 시험 PASS.
- [ ] **Step 5: Commit** — `test(contract): pure-function cases for deploy logic`

---

### Task 3: Rust 기반 — DTO·설정·API·문구

**Files:** Modify `worker-rs/src/{dto.rs, config.rs, api.rs, contract.rs, mask.rs}`

**Interfaces:**
- Consumes: Task 1 파일.
- Produces:
  - `dto::EnvVar { key: String, value: String, secret: bool }`(Debug는 값 가림), `dto::PrebuildSpec { command, artifact: String, toolchain: Option<String> }`, `dto::FileOverride { path: String, entries: Vec<(String, String)> }`(JSON 객체의 키 순서 보존, Debug는 키만), `dto::DeployOverrides { env: Vec<EnvVar>, files: Vec<FileOverride>, summary: Option<String>, error: Option<String> }`.
  - `TaskClaim`에 추가: `head_branch, head_sha: Option<String>`, `env_vars: Vec<EnvVar>`, `prebuild: Option<PrebuildSpec>`, `deploy_overrides: Option<DeployOverrides>`.
  - `ResultRequest`에 추가: `head_sha, deploy_url, deploy_container_id, deploy_image, deploy_log: Option<String>`, `deploy_host_port: Option<i32>`; `masked()`가 `deploy_log`도 가린다. 생성 함수 `ResultRequest::deployed(worker_id, url, container_id, host_port, image, duration_ms, log, built_sha)`, `deploy_failed(worker_id, reason, log)`, `undeployed(worker_id, log)`.
  - `dto::DeployLogChunk { seq: i32, content: String }`, `dto::ActiveTask { id: i64, status: String }`.
  - `mask::SecretMasker::from_claim(task: &TaskClaim) -> SecretMasker`, `SecretMasker::apply(&self, text: &str) -> String` — `secret`인 env 값(6 UTF-16 단위 이상, 긴 것부터)을 `•••`로, 그 뒤 1단계 `mask`.
  - `config::DeployConfig { docker_bin: PathBuf, worktree_root: PathBuf, public_host: String, port_from: u16, port_to: u16, default_port: u16, build_timeout, dockerfile_timeout, prebuild_timeout: Duration, healthcheck_seconds, readiness_seconds: u64, readiness_path: String, public_access: bool, base_domain: String, slug_suffix: String, network: String, dns: Option<DnsConfig>, toolchains: BTreeMap<String, Toolchain>, remote_daemon: bool }`, `config::DnsConfig { api_base: String, token: String, zone_id: String, tunnel_id: String, owner_id: String }`(Debug는 토큰 가림), `config::Toolchain { java_home: String, path: Vec<String> }`; `Config.deploy: Option<DeployConfig>` — 설정된 종류에 `DEPLOY`나 `UNDEPLOY`가 있을 때만 읽고 검사한다. `Config::from_env`의 종류 검사는 **주입된 구현 집합**으로 한다: `Config::from_env_with(env, home, implemented: &[&str])`(기존 `from_env`는 `contract::IMPLEMENTED_KINDS`로 위임) — Task 12 전까지 운영 동작은 그대로.
  - `api::ApiClient::with_supports(self, tokens: &[&str]) -> ApiClient`(쿼리에 `supports=`를 쉼표로, 비면 생략), `post_deploy_log(&self, task_id: i64, seq: i32, content: &str)`(실패는 삼키고 경고도 줄마다 찍지 않는다 — 첫 실패만 한 번), `active_worktree_tasks(&self) -> Result<Vec<ActiveTask>, ApiError>`.
  - `contract::DOCKERFILE_PROMPT: &str`, `contract::deploy_texts() -> &'static DeployTexts`(rules·blocks·markers), `contract::deploy_defaults()`.

- [ ] **Step 1: 실패하는 시험**
  - dto: `claim_deploy_deserializes`(env 2, prebuild, head 값), `claim_overrides_keep_entry_order`, `claim_override_error_deserializes`, `claim_undeploy_deserializes`, `result_deployed_matches_contract`·`result_deploy_failed_matches_contract`·`result_undeployed_matches_contract`, `deploy_log_chunk_matches_contract`, `active_tasks_deserialize_unknown_status`, `debug_never_shows_env_values_or_override_entries`(`{:?}`·`{:#?}`, `TaskClaim`·`EnvVar`·`DeployOverrides`·`FileOverride`), `bad_claim_json_error_does_not_echo_values`(값이 든 깨진 JSON을 파싱한 오류 문자열에 `fake-password-123` 없음 — API 클라이언트의 파싱 오류 문구 포함).
  - mask: `secret_values_are_replaced_longest_first`, `short_secrets_are_not_masked`(5자), `non_secret_values_stay`, `masker_also_masks_credential_urls`, `overrides_env_secrets_are_included`.
  - config: `deploy_config_absent_when_kinds_are_analysis_only`(배포 env가 엉망이어도 기동 OK), `deploy_defaults_match_contract`, `port_range_parse_errors_are_fatal`, `cloudflare_requires_public_access_suffix_and_ids`(Java와 같은 조건 셋 각각), `dns_owner_defaults_to_worker_id_and_env_overrides`, `toolchain_configured_only_with_java_home`, `remote_daemon_detection`(`ssh://`·`tcp://` 원격, `npipe://`·`unix://`·빈 값 로컬), `docker_bin_missing_is_fatal`, `debug_hides_cloudflare_token`, `unimplemented_kind_still_fatal_with_default_set`(`from_env`에 `DEPLOY` → 실패, `from_env_with(.., ["ANALYSIS","DEPLOY","UNDEPLOY"])` → 통과).
  - api: `supports_param_only_when_set`(쿼리 문자열 정확히 `…&kinds=ANALYSIS,DEPLOY,UNDEPLOY&supports=deployOverrides`), `post_deploy_log_body_matches_contract`, `post_deploy_log_failure_is_swallowed`, `active_worktree_tasks_parses_contract`.
- [ ] **Step 2: 실패 확인.**
- [ ] **Step 3: 구현.**
- [ ] **Step 4: 통과 확인** — 전체 검증 명령. 기존 시험 167개가 그대로 통과.
- [ ] **Step 5: Commit** — `feat(worker-rs): deploy DTOs, config, API calls and secret masker`

---

### Task 4: 프로세스 실행 확장

**Files:** Modify `worker-rs/src/proc.rs`; Modify `worker-rs/src/bin/fake_claude.rs`(필요한 옵션 추가)

**Interfaces:**
- Consumes: Task 2의 `command-echo.json`·`process-errors.json`.
- Produces:
  - `proc::StreamOutput { exit_code: i32, output: String, timed_out: bool, duration_ms: u64 }`
  - `proc::run_merged(cmd: &mut Command, timeout: Duration, on_line: Option<&mut dyn FnMut(&str)>) -> std::io::Result<StreamOutput>` — stdout·stderr를 도착 순서대로 한 흐름으로 합쳐 줄 단위로 콜백(줄 끝 `\n`·`\r\n` 제거, `\r`만으로 끝나는 진행 줄도 한 줄), 누적 텍스트도 돌려준다. 종료를 상한까지 기다리고(EOF 아님) 넘으면 트리 종료, 반환 뒤에는 콜백이 불리지 않는다.
  - `proc::apply_env(cmd: &mut Command, parent: &[(String, String)], remove: &[String], extra: &[(String, String)])` — Java `applyEnv` 규칙(대소문자 무시로 빼고 얹기), `env_clear` 뒤 다시 넣는다.
  - `proc::describe(args: &[String]) -> String`(`-e`·`--env`·`--env=` 값 가림, 인증 URL 가림), `proc::ProcError::{Failed { code: i32, message: String }, Timeout { message: String }, Io(String)}`, `proc::require_success(cmd_args: &[String], out: &StreamOutput) -> Result<(), ProcError>`, `proc::timeout_message(secs: u64, args: &[String]) -> String` — 문구는 계약 사례와 같게.

- [ ] **Step 1: 실패하는 시험** — `merged_output_keeps_arrival_order_roughly`(stdout 줄 → stderr 줄 → stdout 줄을 시차 두고 내는 가짜), `callback_gets_each_line_once`, `cr_only_progress_lines_are_split`, `invalid_utf8_does_not_panic`, `very_long_line_is_delivered`(1MB 한 줄), `no_callback_after_return_when_grandchild_holds_pipe`, `timeout_kills_tree_and_reports_timed_out`, `apply_env_removes_case_insensitively_then_adds`(부모 `Path`·추가 `PATH` → 자식에 `PATH` 하나), `apply_env_strips_secret_names`, `describe_cases_from_contract`, `process_error_texts_from_contract`, `require_success_ok_on_zero`.
- [ ] **Step 2: 실패 확인.** — [ ] **Step 3: 구현**(1단계 `run`은 그대로 둔다 — claude 실행이 쓴다). — [ ] **Step 4: 통과 확인**(3회 연속, 남는 프로세스 없음).
- [ ] **Step 5: Commit** — `feat(worker-rs): merged streaming process runner with env rules`

---

### Task 5: 배포 worktree

**Files:** Create `worker-rs/src/worktree.rs`; Modify `worker-rs/src/repo.rs`

**Interfaces:**
- Consumes: `repo::GitCache`(잠금), `proc`.
- Produces:
  - `GitCache::fetch_only(&self, r: &RepoRef, branch: &str) -> Result<CheckedOut, String>`(Java `fetchOnly` — 캐시가 없으면 clone, 있으면 origin 씻기 + `git fetch --force <인증 URL> <br>:refs/remotes/origin/<br>`; 체크아웃은 바꾸지 않는다), `GitCache::with_repo_lock<T>(&self, key: &str, f: impl FnOnce() -> Result<T, String>) -> Result<T, String>`(1단계 잠금을 공개).
  - `worktree::Worktrees { root: PathBuf }`, `create_for_deploy(&self, cache: &GitCache, repo_dir: &Path, local_key: &str, head_branch: &str, task_id: i64) -> Result<PathBuf, String>`(경로 `<root>/<key>/deploy-<id>`, 있으면 강제 제거 뒤 `git worktree add --force --detach <dir> origin/<br>`), `discard_deploy(&self, cache: &GitCache, repo_dir: &Path, local_key: &str, task_id: i64)`(`git worktree remove --force` → 남으면 재귀 삭제 → `git worktree prune`; 실패는 로그만).
  - `worktree::remove_dir_no_follow(dir: &Path) -> std::io::Result<()>` — 심볼릭 링크·Windows 정션은 링크만 지우고 안으로 들어가지 않는다.

- [ ] **Step 1: 실패하는 시험**(로컬 bare 저장소) — `fetch_only_gets_branch_without_moving_checkout`, `fetch_only_clones_when_cache_missing`, `create_for_deploy_checks_out_head_branch_tip`, `create_replaces_existing_dir`, `discard_removes_worktree_and_prunes`, `discard_is_quiet_when_already_gone`, `operations_take_the_repo_lock`(시험이 잠금을 쥐면 대기 뒤 `repo lock timeout`), `remove_dir_no_follow_keeps_junction_target`(Windows: 정션(`cmd /c mklink /J`), 유닉스: 심볼릭 링크 — 대상 폴더의 파일이 남는다), `origin_has_no_credentials_after_fetch_only`.
- [ ] **Step 2~4.** — [ ] **Step 5: Commit** — `feat(worker-rs): deploy worktree and fetch-only`

---

### Task 6: Dockerfile 해석·후처리·프롬프트

**Files:** Create `worker-rs/src/dockerfile.rs`

**Interfaces:**
- Consumes: Task 1의 `deploy-texts.json`·`dockerfile-prompt.txt`, Task 2의 `cases/dockerfile.json`.
- Produces: `dockerfile::parse_base_images(text: &str) -> Vec<String>`, `parse_exposed_port(text: &str) -> Option<u16>`, `append_java_locale(text: &str) -> (String, bool)`(붙였는지), `touches_tomcat_context(text: &str) -> bool`, `final_stage_image(text: &str) -> Option<String>`, `tomcat_major(image: &str) -> Option<u32>`, `append_config_override(text: &str, tomcat_major: u32) -> String`, `append_artifact_copy(text: &str) -> String`, `dockerignore_for_prebuild() -> &'static str`, `build_prompt(github_repo: &str, branch: &str, prebuild: Option<(&str, &str)>, with_override_rule: bool, regenerate_missing: Option<&[String]>) -> String`.

- [ ] **Step 1: 실패하는 시험** — `dockerfile_cases_from_contract`(사례 파일 전부, 함수별로 나눠 실패 메시지에 사례 이름), `prompt_has_no_unreplaced_placeholders`.
- [ ] **Step 2~4.** — [ ] **Step 5: Commit** — `feat(worker-rs): Dockerfile parsing, post-processing and prompt`

---

### Task 7: 미리 빌드

**Files:** Create `worker-rs/src/prebuild.rs`

**Interfaces:**
- Consumes: `proc::{run_merged, apply_env}`, `config::Toolchain`, `contract::secret_env_names`, `cases/prebuild.json`.
- Produces: `prebuild::Staged { artifact_name: String, delivery_name: Option<String> }`, `prebuild::PrebuildError { message: String, log_tail: String }`, `prebuild::run(spec: &PrebuildSpec, worktree: &Path, toolchains: &BTreeMap<String, Toolchain>, timeout: Duration, parent_env: &[(String, String)], sink: &mut dyn FnMut(&str)) -> Result<Staged, PrebuildError>`, 순수 함수 `toolchain_env(tc, current_path, sep) -> Vec<(String,String)>`, `shell_command(cmd: &str, windows: bool) -> Vec<String>`, `resolve_artifact(worktree: &Path, pattern: &str) -> Result<PathBuf, String>`(glob은 마지막 구간만, 일반 파일 정확히 하나, worktree 밖 금지, 링크 안 따름), `stage_delivery(worktree) -> Result<Option<String>, String>`, `prompt_section_args(staged: &Staged, pattern: &str)`.

- [ ] **Step 1: 실패하는 시험** — `prebuild_cases_from_contract`, `unknown_toolchain_fails_with_java_text`, `command_runs_in_worktree_with_toolchain_env_and_without_secrets`(시험용 명령은 가짜 실행 파일로 env 키 기록), `output_lines_reach_sink_and_header_line_first`, `nonzero_exit_reports_exit_code_and_tail`, `timeout_text_uses_minutes_or_seconds`, `artifact_exactly_one`(없음·여러 개(5개까지 정렬 나열)·디렉터리·worktree 밖), `artifact_staged_under_netis_prebuild`, `delivery_dir_rules`(없음 → None, 하나 → 복사, 여러 개·확장자 밖 → Java 문구 — 허용 확장자는 `util/ArtifactNames.java` 그대로).
- [ ] **Step 2~4.** — [ ] **Step 5: Commit** — `feat(worker-rs): deploy prebuild`

---

### Task 8: 설정 파일 덮어쓰기와 사본 폴더

**Files:** Create `worker-rs/src/overrides.rs`; Modify `worker-rs/Cargo.toml`(zip 읽기 크레이트 — 순수 Rust 압축 해제 기능만)

**Interfaces:**
- Consumes: `dto::FileOverride`, `cases/properties.json`, `api::ApiClient::active_worktree_tasks`(트레이트로 주입), `worktree::remove_dir_no_follow`.
- Produces: `overrides::escape_key(s) -> String`, `escape_value(s) -> String`, `build_block(original: &[u8], entries: &[(String,String)]) -> Vec<u8>`, `write_overrides(war: &Path, files: &[FileOverride], root: &Path) -> Result<(), OverrideError>`(`OverrideError::{MissingEntry(String), OutsideRoot(String), Io(String)}` — 문구는 Java와 같게), `override_root(repos_dir: &Path) -> PathBuf`(`<repos_dir의 형제>/deploy-override`), `task_dir(root, task_id) -> PathBuf`, `prepare_task_dir(root, task_id) -> io::Result<PathBuf>`(옛 것 지우고 새로, 부모가 사라지는 경합에 한 번 재시도), `cleanup_task_dir(root, task_id)`(비면 부모도), `trait ActiveTasks { fn active_ids(&self) -> Result<HashSet<i64>, String>; }`, `clean_stale(root: &Path, active: &dyn ActiveTasks) -> Result<usize, String>`(후보가 없으면 API를 부르지 않는다; 목록 실패면 Err이고 아무것도 지우지 않는다).

- [ ] **Step 1: 실패하는 시험** — `properties_cases_from_contract`, `writes_original_plus_block_for_each_file`(시험이 만든 zip), `missing_entry_is_error_with_path`, `path_escape_outside_root_is_rejected`(`../x`), `prepare_replaces_old_tree`, `cleanup_removes_task_dir_and_empty_parent_only`, `clean_stale_skips_active_ids_and_non_matching_names`(`task-0`·`task-abc`·파일은 그대로), `clean_stale_does_not_call_api_without_candidates`, `clean_stale_deletes_nothing_when_api_fails`, `error_messages_never_contain_entry_values`.
- [ ] **Step 2~4**(`cargo tree`에 C 의존성 없음 확인). — [ ] **Step 5: Commit** — `feat(worker-rs): WAR config overrides and override folders`

---

### Task 9: 도커

**Files:** Create `worker-rs/src/docker.rs`, `worker-rs/src/bin/fake_docker.rs`; Modify `worker-rs/Cargo.toml`(`[[bin]] fake-docker`, `required-features = ["test-bins"]`)

**Interfaces:**
- Consumes: `proc`, `config::DeployConfig`, `mask::SecretMasker`, `cases/{docker-args,ports,readiness,public-route}.json`, `deploy_texts`.
- Produces:
  - `docker::DeploySpec { task_id: i64, context_dir: PathBuf, image: String, container: String, container_port: u16, env: Vec<(String,String)>, labels: Vec<(String,String)>, build_args: Vec<(String,String)>, override_dir: Option<PathBuf> }`
  - `docker::Deployed { container_id: String, host_port: u16, url: String, log: String }`, `docker::DeployFailed { message: String, log: String }`
  - `docker::Docker::new(cfg: &DeployConfig) -> Docker`, `deploy(&self, spec: &DeploySpec, masker: &SecretMasker, sink: &mut dyn FnMut(&str)) -> Result<Deployed, DeployFailed>`(빌드 → 기존 컨테이너 제거 → 포트 → 실행(또는 생성·복사·시작) → 헬스체크 → 재시작 정책 → 컨테이너 로그 한 번 중계; **포트 충돌 재시도** 스펙 §7), `stop(&self, container: &str) -> Result<(), String>`, `check_image(&self, image: &str) -> ImageAvailability`(`Present|Missing|Unknown`), `image_name(task_id, sha: Option<&str>) -> String`, `container_name(task_id) -> String`.
  - 순수 함수: `build_args(...)`, `run_args(...)`, `create_args(...)`, `copy_args(...)`, `pick_port(from, to, published: &HashSet<u16>, tried: &HashSet<u16>, remote: bool) -> Result<u16, String>`, `parse_published_ports(ps_output: &str) -> HashSet<u16>`, `is_port_conflict(output: &str) -> bool`, `judge_readiness(code: i32, logs: Option<&str>) -> Readiness`, `startup_failure_marker(logs: &str) -> Option<&'static str>`, `route::hostname(task_id, base_domain, suffix)`, `route::url(...)`, `route::labels(...)`, `route::task_id_of(host, base_domain, suffix)`.
  - `fake-docker`(시험 전용): env `FAKE_DOCKER_SCRIPT`(JSON: 하위 명령(`build`,`run`,`create`,`cp`,`start`,`rm`,`ps`,`inspect`,`logs`,`update`,`stop`,`image`,`manifest`)별 응답 목록 `{exit, stdout, sleepMs}` — 같은 명령이 여러 번 불리면 차례로, 마지막 것 반복), `FAKE_DOCKER_RECORD`(호출마다 `{args, cwd, envKeys}` 한 줄씩 덧붙임).
  - 헬스체크 HTTP 주소는 `http://<public_host>:<port><path>` — 시험에서는 가짜 docker가 돌려준 포트에 tiny_http를 띄울 수 없으므로 `Docker::with_probe(self, probe: Box<dyn Fn(&str) -> i32 + Send + Sync>)`로 판정 함수를 주입한다(운영은 실제 GET, 2초 상한, 리다이렉트 안 따름).

- [ ] **Step 1: 실패하는 시험** — 순수: `docker_args_cases_from_contract`, `ports_cases_from_contract`, `readiness_cases_from_contract`, `public_route_cases_from_contract`, `port_conflict_detection`(세 문구·대소문자, 다른 오류는 false). 흐름(가짜 docker + 주입 probe): `happy_path_runs_commands_in_java_order`(기록된 호출 순서 == build, rm, ps, run, inspect…, update, logs), `build_failure_stops_before_run`, `override_path_uses_create_cp_start`, `cp_failure_removes_container`, `container_exits_early_is_failure_with_logs`, `http_404_with_marker_is_app_failure_and_stops_container`, `never_ready_but_alive_is_success`, `port_conflict_retries_with_new_port_and_removes_container`(run이 두 번 충돌 뒤 성공 → 고른 포트 셋이 서로 다르고 사이에 `rm -f`), `port_conflict_three_times_fails_and_logs_tried_ports`, `other_run_failure_is_not_retried`, `stop_succeeds_when_container_missing`, `stop_fails_only_on_timeout_or_spawn_error`, `echoed_run_command_masks_env_values`, `secret_values_never_appear_in_sink_or_failure`(env에 가짜 비밀, 가짜 docker가 그 값을 출력에 되뱉게 해도), `public_mode_adds_network_and_labels_and_https_url`, `remote_daemon_skips_bind_test`.
- [ ] **Step 2~4**(3회 연속, 남는 프로세스 없음, 릴리스 빌드에 `fake-docker.exe` 없음). — [ ] **Step 5: Commit** — `feat(worker-rs): docker build/run/health with port-conflict retry`

---

### Task 10: Cloudflare DNS

**Files:** Create `worker-rs/src/dns.rs`; Modify `worker-rs/Cargo.toml`(`ureq` 기능에 `native-tls`, `native-tls = "=0.2.14"`, `schannel = "=0.1.27"`(Windows 대상 한정) + 이유 주석)

**Interfaces:**
- Consumes: `config::DnsConfig`. 기준: `deploy/CloudflareDnsRegistrar.java`(`upsert`·`delete`·`findId`만 — `listOwned`는 옮기지 않는다).
- Produces: `dns::Cloudflare::new(cfg: &DnsConfig) -> Cloudflare`(운영 주소는 `https://api.cloudflare.com/client/v4`; `cfg.api_base`가 `http://127.0.0.1…`이면 TLS 없이 — 시험용), `upsert(&self, host: &str) -> Result<(), String>`, `delete(&self, host: &str) -> Result<(), String>`. 오류 문구는 Java와 같게(`Cloudflare API <METHOD> 실패 (HTTP <status>): <code message; …>`), 토큰은 어디에도 없음. 연결 10초·요청 20초 상한, 리다이렉트 안 따름. TLS는 OS 인증서 저장소로 검증(`RootCerts::PlatformVerifier`).

- [ ] **Step 1: 실패하는 시험**(가짜 서버) — `upsert_posts_when_absent`(본문 == `{"type":"CNAME","name":…,"content":"<tunnel>.cfargotunnel.com","proxied":true,"ttl":1,"comment":"netis-maker:<owner>"}`), `upsert_puts_when_present`, `lookup_rechecks_name_case_insensitively`, `delete_is_noop_when_absent`, `delete_deletes_by_id`, `authorization_header_is_bearer_token`, `failure_message_matches_java_and_hides_token`(errors 배열 있음/없음), `success_false_with_200_is_failure`, `redirect_is_not_followed`, `host_is_url_encoded_in_query`.
- [ ] **Step 2~3.**
- [ ] **Step 4: 통과 확인** — 전체 검증 명령 + `cargo build --release --locked` 성공 + `cargo tree -e normal | grep -Ei 'ring|aws-lc|openssl-sys|rustls|windows-sys v0\.6'`가 **Windows에서** 빈 출력(리눅스의 `openssl-sys`는 예외 — 보고서에 리눅스 CI에서 확인이 필요하다고 적는다).
- [ ] **Step 5: Commit** — `feat(worker-rs): Cloudflare DNS upsert/delete over native TLS`

---

### Task 11: 배포·배포 중지 흐름

**Files:** Create `worker-rs/src/deploy.rs`; Modify `worker-rs/src/claude.rs`(권한 건너뛰기 인자), `worker-rs/tests/`(흐름 시험)

**Interfaces:**
- Consumes: Task 3~10 전부, `claude::ClaudeExec`.
- Produces:
  - `claude::ClaudeExec::exec_skip_permissions(&self, prompt, dir, timeout, parent_env) -> Result<ExecResult, String>`(인자 `-p --output-format json --setting-sources project --dangerously-skip-permissions` + 기본 MCP 인자 — Java `buildCommand(…, true, …)`와 같은 순서; 모델·effort·추가 MCP 없음). 다른 호출 경로의 인자는 그대로.
  - `deploy::DeployDeps<'a> { worker_id: &'a str, cache: &'a GitCache, worktrees: &'a Worktrees, claude: &'a ClaudeExec, docker: &'a Docker, dns: Option<&'a Cloudflare>, cfg: &'a DeployConfig, repos_dir: &'a Path, parent_env: &'a [(String,String)] }`
  - `deploy::process_deploy(task: &TaskClaim, deps: &DeployDeps, relay: &mut dyn FnMut(&str)) -> ResultRequest`(항상 `DEPLOYED` 또는 `DEPLOY_FAILED`; 패닉도 `처리 중 예외: …` 실패로; 끝에 사본 폴더 정리; 성공이면 worktree 제거; relay로 가는 줄과 결과의 로그·사유는 `SecretMasker`를 거친다), `deploy::process_undeploy(task: &TaskClaim, deps: &DeployDeps) -> ResultRequest`.

- [ ] **Step 1: 실패하는 시험**(로컬 bare 저장소 + 가짜 claude + 가짜 docker + 가짜 Cloudflare)
  - `repo_dockerfile_path_reports_deployed`(결과 칸 전부, 이미지 `netis-task-<id>:<sha7>`, 로그에 `[기존 Dockerfile 사용]`·`[containerPort=…]`·`[env 주입: N개 키]`), `missing_head_branch_fails_before_git`, `override_error_fails_with_that_reason_before_git`, `generated_dockerfile_path_calls_claude_with_skip_permissions_and_prompt`(기록된 인자·stdin), `claude_nonzero_exit_reason`, `claude_did_not_create_dockerfile_reason`, `missing_base_image_regenerates_once`, `missing_base_image_without_time_left_fails`, `locale_block_appended_only_to_generated`, `prebuild_path_stages_and_writes_dockerignore_and_prompt_section`, `prebuild_failure_reason_and_log_tail`, `override_files_require_prebuild_war_and_no_repo_dockerfile`(세 실패 문구), `override_path_end_to_end`(사본이 `docker cp` 인자로 가고 끝난 뒤 폴더 없음), `override_dir_removed_on_failure_too`, `overrides_env_replaces_env_vars`, `built_sha_mismatch_line_and_reported_head_sha`, `dns_registered_after_health_and_log_lines`, `dns_failure_stops_container_and_fails`, `worktree_removed_on_success_kept_on_failure`, `relay_lines_and_result_log_follow_java_split`(요약 줄은 결과 로그에만, 빌드 출력은 relay에), `secret_env_value_masked_everywhere`, `failure_reasons_use_java_prefixes`(프로세스 실패·시간 초과·포트 소진), `panic_becomes_failed_result_and_cleans_override_dir`.
  - undeploy: `undeploy_reports_pr_created_with_log_text`, `undeploy_deletes_dns_and_ignores_dns_failure`, `undeploy_timeout_is_deploy_failed_with_prefix`.
- [ ] **Step 2~4**(3회 연속). — [ ] **Step 5: Commit** — `feat(worker-rs): deploy and undeploy flows`

---

### Task 12: 실행 루프 연결

**Files:** Modify `worker-rs/src/{contract.rs, config.rs, runner.rs, main.rs}`, `worker-rs/tests/fake_api.rs`, `worker-rs/README.md`

**Interfaces:**
- Consumes: 전부.
- Produces: `contract::IMPLEMENTED_KINDS = ["ANALYSIS", "DEPLOY", "UNDEPLOY"]`; 러너가 종류별로 처리(`DEPLOY` → `process_deploy` + 로그 중계(`seq` 0부터), `UNDEPLOY` → `process_undeploy`), 설정된 종류에 `DEPLOY`가 있으면 `supports=deployOverrides`; 기동 알림 성공 뒤 첫 폴링 전에 `overrides::clean_stale`를 성공할 때까지(실패하면 다음 폴링에 다시, 그동안에도 claim은 한다 — Java와 같게), 준비 줄에 `kinds=`와 함께 원격 도커 경고(해당 시).

- [ ] **Step 1: 실패하는 시험**(`tests/fake_api.rs`, 가짜 도구) — `deploy_claim_is_processed_and_reported`(result에 `DEPLOYED`, deploy-log 조각이 `seq` 0부터 순서대로), `undeploy_claim_is_processed_and_reported`, `supports_sent_only_when_deploy_is_configured`, `analysis_only_config_ignores_broken_deploy_env`, `stale_override_dirs_cleaned_once_after_startup`, `stale_cleanup_retries_until_api_ok_and_claims_meanwhile`, `design_claim_still_stops_the_worker`(미구현 종류는 여전히 fail-stop), `heartbeat_continues_during_long_deploy`.
- [ ] **Step 2~4** — 전체 검증 명령 + 릴리스 실행 파일 수동 확인: `WORKER_KINDS=ANALYSIS`면 배포 env 없이 `started`, `WORKER_KINDS=ANALYSIS,DEPLOY,UNDEPLOY`인데 docker를 못 찾게 하면 `worker-rs fatal:`.
- [ ] **Step 5: Commit** — `feat(worker-rs): wire deploy and undeploy into the run loop`

---

### Task 13: 스크립트·CI·문서

**Files:** Modify `scripts/start-public.ps1`, `scripts/tests/public-proc.test.ps1`(순수 함수가 생기면), `.github/workflows/ci.yml`, `CLAUDE.md`, `docs/rust-pilot/README.md`, `worker-rs/README.md`

- [ ] **Step 1: 시작 스크립트** — worker-rs env에 `DEPLOY_DNS_OWNER_ID = <Java 워커의 유효 이름>`(기존 `Get-EffectiveWorkerId $env:WORKER_ID 'win-worker-1'`) 추가. 그 밖의 배포 설정은 `public.env`에서 물려받는다(추가하지 않는다). 스위치가 꺼진 경로는 그대로 무출력.
- [ ] **Step 2: CI** — `worker-rs` 잡의 리눅스 다리에 TLS 빌드에 필요한 시스템 패키지 단계가 필요하면 추가(`libssl-dev`·`pkg-config`가 러너 기본 이미지에 있으면 추가하지 않는다 — 확인할 수 없으면 조건 없이 `sudo apt-get install -y libssl-dev pkg-config` 한 단계). 기존 세 잡은 그대로.
- [ ] **Step 3: 문서** — `CLAUDE.md` 다중 워커 절의 worker-rs 단락을 2단계 기준으로(구현 종류, 전담 전환 설정 두 줄: `WORKER_RS_KINDS=ANALYSIS,DEPLOY,UNDEPLOY`와 Java용 `WORKER_KINDS=ANALYSIS,IMPLEMENTATION,DESIGN,CLOSE`, 되돌리기, 상태 대조·정리는 Java에 남음, 배포 코드를 바꾸면 계약 시험 갱신). `docs/rust-pilot/README.md`에 2단계 절(전환·되돌리기·측정 항목·다음 조건).
- [ ] **Step 4: 확인** — 스크립트 ASCII·문법 0 오류·`public-proc.test.ps1` 통과, yml 들여쓰기 확인, 계약 시험·Rust 시험 통과.
- [ ] **Step 5: Commit** — `chore: worker-rs deploy wiring in scripts, CI and docs`

---

### Task 14: 격리 끝-끝(실제 도커)과 결과 (메인 세션이 직접)

**Files:** Create `docs/rust-pilot/phase2-results.md`

- [ ] **Step 1:** 스펙 §12-3의 조건 전부로 임시 PostgreSQL·임시 API·Rust 워커(임시 `REPOS_DIR`·`WORKTREE_ROOT`·`DEAD_LETTER_DIR`, 별도 포트 범위, 공개 접근·DNS 끔, 작업 번호 9백만대) 준비. Flyway `Database:` 줄 확인 뒤에만 진행. 시작 전 라이브 컨테이너 목록을 적어 둔다.
- [ ] **Step 2:** 경우별 실행 — 레포 Dockerfile 배포, claude 생성 배포, 미리 빌드 배포, 배포 중지, 실패 경로. 각각 상태·주소 접속·로그·중계 조각 확인.
- [ ] **Step 3:** 시험 컨테이너·이미지·worktree·임시 자원 정리, 라이브 컨테이너 목록이 그대로인지 확인.
- [ ] **Step 4:** 결과와 미확인 항목(실제 Cloudflare, 설정 파일 덮어쓰기의 실제 Tomcat 동작 등)을 `phase2-results.md`에. Commit `docs: worker-rs phase 2 isolated e2e results`.
