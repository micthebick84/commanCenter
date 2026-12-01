# Rust 워커 종료(CLOSE) 이식 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** `worker-rs`가 CLOSE 작업을 Java 워커와 같은 결과(병합·진행 보고·노트 파일·산출물·실패 사유)로 처리한다. 부분 패치는 제외하고 API가 그런 종료를 Rust에 넘기지 않게 막는다. 두 구현은 종료 범위까지 계약 파일로 묶인다.

**Architecture:** 1·2단계의 뼈대(폴링·보고·git 캐시·claude 실행·도커·배포 중지) 위에 종료 모듈을 얹는다. 동작의 기준은 Java 코드다. 순수 로직(노트 파일·프런트매터·폴더 결정·산출물 고르기·가리기)과 GitLab 요청 순서는 Java가 만든 사례 파일로 고정한다. 외부(GitLab·`gh`·docker·claude·API)는 주소·실행 파일 경로를 주입해 가짜로 시험한다.

**Tech Stack:** Rust 1.100.1(`x86_64-pc-windows-gnu`), 기존 의존성(`ureq`+`native-tls` 고정 그대로, 새 C 의존성 없음). Java 21·JUnit(계약 시험과 API 가드), GitHub Actions.

**Spec:** `docs/superpowers/specs/2026-12-01-rust-worker-close-design.md` (앞 단계: `2026-11-28-rust-worker-skeleton-design.md`, `2026-11-29-rust-worker-deploy-design.md`)

## Global Constraints

- **Java 코드가 기준**: "Java와 같게"인 동작은 해당 Java 파일을 읽고 옮긴다. 스펙 요약과 Java가 다르면 Java를 따른다. 예외는 스펙의 "Java와 다르게" 하나뿐: 예상 못 한 오류의 실패 사유는 `<단계> 실패: <원인>`(Java의 예외 클래스 이름 없음). 고정 문구는 글자까지 같게.
- 기준 파일(`src/main/java/com/hamonsoft/netismaker/workerdaemon/`): `TaskCloser.java`, `MergeRequestCloser.java`, `GitLabMrCloser.java`, `GitHubPrCloser.java`, `ArtifactPublisher.java`, `ArtifactProperties.java`, `CloseNoteFolderResolver.java`, `CloseNotePrompt.java`, `CloseNoteWriter.java`, `CloseProperties.java`, `GitOpsService.remoteBranchTip`, `WorktreeService.discard`, `WorktreeKind.java`, `ClaudeExecAdapter.NO_TOOLS_ARGS`, `WorkerHttpClient`(`postCloseProgress`·산출물 조회·업로드), 그리고 `util/ArtifactNames`, `util/SecretMasks`, `git/GitRemotes.mask`. 설정 기본값은 `application-worker.yml`.
- **부분 패치는 구현하지 않는다.** Rust 워커는 `supports`에 `closePatch`를 절대 보내지 않는다. claim에 `closePatch`가 있으면(아직 `PATCH_BUILT` 전) 되돌릴 수 없는 단계 전에 종료실패: `부분 패치는 이 워커가 처리하지 않습니다 — 종료를 Java 워커로 되돌리고 재시도하세요`. 진행 보고의 `baseSha`·`patchEmpty`·`patchFileCount`는 늘 비운다.
- **2단계 배포 코드는 동작을 바꾸지 않는 꺼내기·넓히기만**(스펙 §11). 기존 배포 시험이 고치지 않은 채 그대로 통과해야 한다.
- 구현 종류 집합 `contract::IMPLEMENTED_KINDS`에 `CLOSE`를 더하는 것은 **Task 12에서만**. claim의 `supports`에 `closeKeepBranch`를 붙이는 것은 설정된 종류에 `CLOSE`가 있을 때만.
- 비밀: GitLab·GitHub 토큰, claim의 env 값은 로그·실패 사유·노트·디버그 출력·계약 파일·시험 실패 메시지 어디에도 나가지 않는다. 계약 파일·시험에는 가짜 값만(`gitlab.example.test`, `glpat-FAKE…`, 지어낸 레포 `acme/widgets`). 실제 고객·현장 이름, 사내 IP, 사용자 이름이 든 경로 금지(공개 저장소).
- 문자열 길이·자르기는 UTF-16 단위, 정규식은 Java 의미(1단계와 같다). 파일 이름 slug 규칙은 Java 사례로 고정한다.
- 시험은 실제 GitLab·GitHub·docker·claude·볼트·홈·`%USERPROFILE%\netis-maker`·포트 8090을 건드리지 않는다. 가짜 실행 파일과 `127.0.0.1`의 임시 포트, 임시 폴더만. 시험 뒤 남는 프로세스가 없어야 한다.
- 작업 폴더는 이 worktree뿐. `scripts\start-public.ps1`·`stop-public.ps1`은 실행 금지(라이브 스택). 이 계획은 스크립트를 고치지 않는다(스펙 §8 — 값은 이미 물려받는다).
- 명령: Git Bash에서 `export PATH="$HOME/.cargo/bin:$PATH"` 뒤 `worker-rs/`에서 `cargo fmt --check && cargo clippy --all-targets --features test-bins -- -D warnings && cargo clippy --all-targets -- -D warnings && cargo test --locked --features test-bins --no-fail-fast`. 소켓·프로세스를 쓰는 작업은 세 번 연속 통과를 보고한다. Gradle은 worktree 루트에서 `JAVA_HOME="$USERPROFILE/.jdks/jdk-21.0.12.1+1" ./gradlew test --tests '<패턴>' --no-daemon`(`gradlew --stop` 금지). 계약 파일 갱신은 `-Dcontract.update=true`. Rust 작업은 골든 파일을 손으로 고치지 않는다.
- 코드 조사: 첫 grep 전에 `C:\Users\mic\NetisMaker\commanCenter`에서 `graphify query "<질문>"`(읽기 전용).
- 푸시·PR·라이브 설정 변경, 시험용 GitLab 프로젝트 만들기는 이 계획의 범위 밖(사용자에게 따로 묻는다).
- 커밋 메시지 끝: `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## Review Focus

- 사전 확인이 실패해야 할 때(볼트 없음, 부분 패치 claim, 브랜치 유지 종료의 원격 브랜치 없음) **병합·배포 중지 요청이 하나라도 나가는 것** — 가짜 GitLab·가짜 docker가 받은 요청 0건을 단언(Task 11).
- 재시도에서 이미 끝난 되돌릴 수 없는 단계(병합·배포 중지·브랜치 삭제)를 다시 하는 것 — `closeProgress` 조합마다 나간 요청을 단언(Task 11).
- target 옮기기가 실패했는데 브랜치를 지우는 것, 브랜치 삭제의 404 중 `Branch Not Found`가 아닌 것을 성공으로 보는 것(Task 7·11).
- 토큰이 실패 사유·로그·노트에 새는 것 — GitLab 응답 본문이 토큰을 되비치는 경우, `gh` 오류 출력, git URL 오류(Task 7·8·10·11).
- 큰 산출물을 메모리에 통째로 읽는 것 — 업로드가 `Read`로 흘려 보내는지, 해시 계산이 버퍼 단위인지(Task 9).
- 노트를 다시 쓸 때 진행상황 줄이 두 번 붙는 것, 같은 경로를 덮어쓰지 않고 새 파일을 만드는 것(Task 10).

---

## 파일 구조

```
worker-rs/src/
  dto.rs config.rs api.rs contract.rs mask.rs claude.rs worktree.rs deploy.rs runner.rs   # 기존 — 확장
  close.rs           # 종료 흐름 (Task 11)
  closer/mod.rs      # 병합기 trait과 고르기 (Task 7)
  closer/gitlab.rs   # GitLab REST 병합기 (Task 7)
  closer/github.rs   # gh 병합기 + 원격 브랜치 끝 읽기 (Task 8)
  artifact.rs        # 산출물 꺼내기·업로드 (Task 9)
  note.rs            # 노트 폴더·프롬프트·쓰기 (Task 10)
  bin/fake_gh.rs     # 시험용 가짜 gh (Task 8)
src/test/java/com/hamonsoft/netismaker/contract/
  WorkerRsCloseContractTest.java   # 통신 본문·문구 (Task 2)
  WorkerRsCloseCasesTest.java      # 순수 함수·요청 순서 사례 (Task 3·4)
```

---

### Task 1: API — 능력 토큰 `closePatch`

**Files:**
- Modify: `src/main/java/com/hamonsoft/netismaker/service/WorkerCapabilities.java`, `repository/TaskRepository.java`(`findClaimableAmong`), `controller/WorkerController.java`(supports 해석), `service/WorkerService.java`(전달), `workerdaemon/WorkerHttpClient.java`(`SUPPORTS`)
- Test: 기존 `WorkerCapabilities`·`WorkerController` claim 시험 옆에 추가, Testcontainers 쿼리 시험(이 PC에서는 건너뛰고 CI가 돈다)

**Interfaces:**
- Produces: `WorkerCapabilities`의 새 칸 `boolean closePatch`(마지막 자리, 기존 호환 생성자 사슬은 `false`로). `needsFilteredQueue()`가 `closePatch`도 본다. 네이티브 쿼리에 `includeClosePatch` 조건: false면 `NOT (t.status = :closePending AND t.close_patch_mode = 'REQUIRED')`. `WorkerHttpClient.SUPPORTS` = `"refRepos,fixRounds,dbWrite,mockups,baseSync,closeKeepBranch,deployOverrides,closePatch"`.

- [ ] **Step 1: 실패하는 시험** — `supports_without_closePatch_skips_patch_close`(REQUIRED 종료대기가 큐에 있어도 넘기지 않음), `supports_with_closePatch_gets_patch_close`, `close_without_patch_mode_goes_to_any_close_worker`, `capabilities_parse_closePatch_token`, `java_worker_announces_closePatch`(SUPPORTS 문자열). 쿼리 시험은 기존 `closeKeepBranch` 쿼리 시험과 같은 파일·같은 방식으로.
- [ ] **Step 2: 실행해 실패 확인** — 단위 시험만 이 PC에서(`--tests '*WorkerCapabilities*' --tests '*WorkerController*'`).
- [ ] **Step 3: 구현** — `closeKeepBranch`가 들어간 모양 그대로(쿼리 조건 한 줄, 생성자 사슬, 컨트롤러 토큰 해석).
- [ ] **Step 4: 통과 확인** — 같은 명령 + `--tests '*Worker*'` 패키지 전체.
- [ ] **Step 5: Commit** `feat(api): closePatch capability keeps partial-patch closes off workers without it`

### Task 2: 계약 확장 — 종료 통신 본문과 문구

**Files:**
- Create: `src/test/java/com/hamonsoft/netismaker/contract/WorkerRsCloseContractTest.java`, `worker-rs/contract/{claim-close.json, claim-close-keep-branch.json, claim-close-artifact.json, claim-close-retry.json, claim-close-patch.json, close-progress-merged.json, close-progress-note.json, close-progress-step.json, result-closed.json, result-close-failed.json, artifact-upload.json, close-note-prompt.txt, close-folder-prompt.txt, close-texts.json}`

**Interfaces:**
- Produces:
  - claim 다섯: id 9000001, repo `acme/widgets`, `gitUrl` `https://gitlab.example.test/acme/widgets.git`(GitLab), PR 번호 7, head 브랜치 `netismaker/task-9000001-x`, head sha 40자 가짜. `claim-close.json`은 진행 없음·`closeContext`(계획·분석·구현 끝 일부, 배포 주소·시각, 이력·사용량 각 둘, 레포 별칭 `widgets`, 노트 폴더 null). `-keep-branch`는 `closeKeepBranch: true`. `-artifact`는 `closeArtifact.path` 있음. `-retry`는 `closeProgress: "MERGED,UNDEPLOYED"`·`mergeCommitSha` 있음. `-patch`는 `closePatch` 있음. API 매퍼 모양(null 칸 포함).
  - 진행 보고: `MERGED`(병합 sha), `NOTE_WRITTEN`(노트 경로·폴더), 그 밖 단계(값 없음). Java `CloseProgressRequest`를 1단계 `requestBody` 방식(null 없는 최소 모양, 양방향 확인)으로.
  - 결과: `WorkerResultRequest.closed(id, usage)`(사용량 있음)·`closeFailed(id, reason, usage)`.
  - `artifact-upload.json`: `{"method":"PUT","path":"/worker/tasks/9000001/artifact","query":{"workerId":…,"name":…,"source":…},"headers":{"X-Artifact-Sha256":…}}` — Java `WorkerHttpClient`의 업로드 호출을 가짜 서버로 받아 기록. 산출물 조회(GET) 응답 모양도 같은 파일에.
  - 프롬프트 둘: `CloseNotePrompt.DEFAULT_TEMPLATE` 원문, 폴더 고르기 프롬프트 원문(`CloseNoteFolderResolver`).
  - `close-texts.json`: 종료 고정 문구 조각 목록(볼트 없음·볼트 폴더 없음·PR 번호 없음·브랜치 유지 확인 실패·병합 거부·계산 중·충돌·target 없음·head 불일치·이미 병합됨 메모·산출물 0개/2개/확장자 밖·노트 생성 실패 머리·호스트 미지원·각 단계 이름) — 조각마다 그것이 든 Java 소스 파일 이름. 시험이 그 소스에 조각이 그대로 있는지 확인한다.

- [ ] **Step 1: 시험 작성** — 2단계 `WorkerRsContractTest`의 생성·대조 방식 그대로(`-Dcontract.update=true`면 쓰고, 아니면 다르면 실패).
- [ ] **Step 2: 생성** — `--tests '*WorkerRsCloseContractTest' -Dcontract.update=true`.
- [ ] **Step 3: 대조 모드로 다시 실행해 통과 확인**, 기존 `WorkerRsContractTest`·`WorkerRsDeployCasesTest`도 통과.
- [ ] **Step 4: Commit** `test(contract): close claim, progress, result bodies and texts for worker-rs`

### Task 3: 계약 확장 — 노트·산출물·가리기 순수 함수 사례

**Files:**
- Create: `src/test/java/com/hamonsoft/netismaker/contract/WorkerRsCloseCasesTest.java`, `worker-rs/contract/cases/{close-note-writer.json, close-note-clean.json, close-note-meta.json, close-note-prompt-render.json, close-folder.json, close-never-deployed.json, close-usage-sum.json, artifact-pick.json, bare-token-mask.json}`

**Interfaces:**
- Produces (각 파일은 `[{"name":…,"input":…,"expected":…}]`, Java 함수를 직접 불러 만든다 — 비공개는 2단계처럼 `ReflectionTestUtils`):
  - `close-note-writer`: `CloseNoteWriter.write`를 임시 볼트에 돌린 결과 — 상대 경로, 노트 파일 전체 내용, 진행상황 파일 전체 내용. 경우: 병합 종료, 브랜치 유지, 산출물 있음, 같은 경로 재기록(덮어씀·진행상황 줄 한 번), 한글·특수문자·긴 제목 slug, 날짜.
  - `close-note-clean`: 코드펜스·앞뒤 공백·빈 출력.
  - `close-note-meta`: `TaskCloser.noteMeta` — 산출물 이번 업로드/claim 기록/건너뜀/없음, 브랜치 유지, 크기 MB 반올림.
  - `close-note-prompt-render`: `CloseNotePrompt.render` — 이력·사용량·긴 본문 자르기.
  - `close-folder`: `CloseNoteFolderResolver`의 판정 — 카탈로그 값 있음, claude 답이 후보 중 하나/후보 밖/빈 답/여러 줄, 후보 0개 → 별칭, 별칭 없음 → `CLOSE_NOTE_FOLDER`. 입력은 볼트 폴더 목록과 claude 출력, 출력은 폴더와 기록 여부.
  - `close-never-deployed`, `close-usage-sum`(null 조합).
  - `artifact-pick`: `ArtifactPublisher`의 파일 고르기 — 카탈로그 경로, `/opt/netis-artifact` 하나/둘/없음, 검색 폴더의 WAR 하나/둘, 허용 확장자 밖. 입력은 `docker cp`로 나온 폴더 목록을 흉내 낸 파일 이름 목록.
  - `bare-token-mask`: `SecretMasks`의 맨 토큰 규칙 + `GitRemotes.mask` — `glpat-`, `ghp_`, `github_pat_`, `sk-ant-`, URL 자격증명, 섞인 문장.

- [ ] **Step 1~3:** Task 2와 같은 방식(작성 → `-Dcontract.update=true` → 대조 모드 통과).
- [ ] **Step 4: Commit** `test(contract): close note, artifact and masking cases for worker-rs`

### Task 4: 계약 확장 — GitLab 요청 순서와 gh 인자

**Files:**
- Modify: `WorkerRsCloseCasesTest.java`
- Create: `worker-rs/contract/cases/{gitlab-merge.json, gitlab-delete-branch.json, gitlab-retarget.json, gh-commands.json}`

**Interfaces:**
- Produces:
  - `gitlab-*`: 사례마다 `{"name", "call": {"op": "merge"|"deleteBranch"|"retarget", 인자}, "responses": [{"status", "body"}…], "requests": [{"method", "path", "body"}…], "outcome": {"ok": 값 | "refused": 문구 | "error": 문구}}`. Java `GitLabMrCloser`를 `127.0.0.1` 가짜 서버(응답을 순서대로 주는)에 붙이고 `Sleeper`를 즉시 반환으로 주입해 만든다. 경우: 정상 병합, draft 해제 뒤 병합, draft 해제 실패 원복, 계산 대기 뒤 성공, 계산 중 거부(10회), 충돌, 충돌인데 target 없음, head 불일치, 이미 병합됨, squash 방식, 브랜치 삭제 성공·`Branch Not Found`·다른 404·500, target 옮기기 0건·2건·실패. 토큰은 헤더로만 가는지 기록에 남긴다(값은 가짜).
  - `gh-commands`: `GitHubPrCloser`의 `Gh` seam에 기록기를 넣어 만든 인자 목록과, 출력에 따른 결과(병합·브랜치 삭제·target 옮기기·실패 문구).

- [ ] **Step 1~3:** Task 2와 같은 방식.
- [ ] **Step 4: Commit** `test(contract): GitLab request sequences and gh arguments for worker-rs`

### Task 5: Rust 기반 — DTO·설정·API·문구·가리기

**Files:**
- Modify: `worker-rs/src/{dto.rs, config.rs, api.rs, contract.rs, mask.rs}`
- Test: `worker-rs/tests/close_contract.rs`(새), 기존 시험 파일 옆

**Interfaces:**
- Consumes: Task 2·3의 계약 파일.
- Produces:
  - `dto::TaskClaim`에 `pr_number: Option<i32>`, `pr_url: Option<String>`, `close_progress: Option<String>`, `close_context: Option<CloseContext>`, `close_artifact: Option<CloseArtifactSpec>`, `close_patch: Option<serde_json::Value>`(내용은 쓰지 않음 — 있음만 본다), `close_keep_branch: Option<bool>`. `CloseContext`는 Java 레코드의 칸 전부. `CloseStep` enum(`MERGED, PATCH_BUILT, UNDEPLOYED, ARTIFACT_UPLOADED, NOTE_WRITTEN, BRANCH_DELETED`)과 `CloseStep::parse(&str) -> BTreeSet<CloseStep>`(Java `CloseStep.parse`와 같게 — 모르는 이름 처리 포함). `CloseProgressRequest`. `ResultRequest::closed(worker_id, usage: Option<Usage>)`, `ResultRequest::close_failed(worker_id, reason, usage: Option<Usage>)`(`Usage`는 기존 `dto::Usage`). `pub struct ArtifactInfo { pub name: String, pub size_bytes: u64, pub sha256: String }`(Java `ArtifactInfo`와 같은 JSON).
  - `config::CloseConfig { vault_dir: Option<PathBuf>, note_folder: String, merge_method: String, note_model: String, note_timeout: Duration, artifact_search_dirs: Vec<String>, artifact_copy_timeout: Duration, artifact_upload_timeout: Duration, gitlab_token: Option<String>, github_pat: Option<String>, test_only_project: Option<String> }` — `test_only_project`는 env `CLOSE_TEST_ONLY_PROJECT`(격리 끝-끝 전용, 운영에서는 비움 — 스펙 §12-3의 허용 프로젝트 제한): 값이 있으면 claim의 레포 경로가 그것과 다를 때 아무것도 하기 전에 종료실패. `Config.close: Option<CloseConfig>`는 종류에 `CLOSE`가 있을 때만 `Some`. 이름·기본값은 스펙 §8. 도커 설정(`Config.deploy`)을 읽는 조건에 `CLOSE`를 더한다(배포 중지와 산출물에 필요). `Debug`에 토큰이 나오지 않는다.
  - `api::ApiClient::post_close_progress(&self, task_id: i64, req: &CloseProgressRequest) -> Result<(), ApiError>`, `get_artifact(&self, task_id: i64) -> Result<Option<ArtifactInfo>, ApiError>`, `put_artifact(&self, task_id: i64, name: &str, source: &str, sha256: &str, body: &mut dyn Read, timeout: Duration) -> Result<ArtifactInfo, ApiError>`(본문을 흘려 보낸다).
  - `contract`에 `close-texts.json`의 문구를 이름으로 꺼내는 함수(2단계 `deploy-texts.json` 방식 그대로).
  - `mask::mask_note(text: &str) -> String` — `bare-token-mask` 사례와 같은 결과.
- [ ] **Step 1: 실패하는 시험** — 계약 claim 다섯 파싱(모든 칸), 진행·결과 본문이 골든과 같음(`serde_json::Value` 비교), 설정 기본값·`CLOSE_TEST_ONLY_PROJECT` 없으면 `None`·`CLOSE` 없을 때 `close`가 `None`·`CLOSE`만 있어도 `deploy` 설정을 읽음·토큰 `Debug` 없음, 업로드가 쿼리·헤더를 골든대로 보내고 본문을 흘려 보냄(가짜 서버가 받은 바이트 수·`Transfer-Encoding` 또는 길이 확인), `bare-token-mask` 전 사례, `close-texts.json` 이름 전부 조회됨.
- [ ] **Step 2~4:** 실패 확인 → 구현 → 전체 줄 세 번 통과(기존 배포 시험 그대로 통과 포함).
- [ ] **Step 5: Commit** `feat(worker-rs): close claim, settings, API calls and note masking`

### Task 6: 2단계 코드 꺼내기 — 배포 중지·worktree·도구 없는 claude

**Files:**
- Modify: `worker-rs/src/{deploy.rs, worktree.rs, claude.rs}`
- Test: 기존 `tests/deploy.rs`(고치지 않고 통과), 새 시험은 각 파일 옆

**Interfaces:**
- Produces:
  - `deploy::stop_container(task_id: i64, deps: &DeployDeps) -> Result<(), String>` — 지금의 비공개 `undeploy`를 그대로 공개로(컨테이너 삭제 + DNS 삭제 경고). `process_undeploy`는 이것을 부르고 결과·문구는 그대로.
  - `worktree::Worktrees::discard_all(&self, cache: &GitCache, repo_dir: &Path, local_key: &str, task_id: i64)` — Java `WorktreeKind` 다섯(`task-`, `deploy-`, `design-`, `patch-before-`, `patch-after-`) 모두를 `discard_deploy`와 같은 방식(레포 잠금 안, 실패는 경고)으로. `discard_deploy`는 그대로 둔다.
  - `claude::ClaudeExec::exec_without_tools(&self, prompt: &str, dir: &Path, timeout: Duration, model: &str) -> Result<ExecResult, String>` — 인자는 Java `NO_TOOLS_ARGS`(`--strict-mcp-config --tools ""`) + 모델, 자식 env는 1단계 그대로(스택 비밀 제거). 인자 목록은 시험으로 Java 상수와 대조.
- [ ] **Step 1: 실패하는 시험** — `stop_container_matches_process_undeploy_steps`(가짜 docker·가짜 DNS가 받은 호출이 `process_undeploy`와 같음), `discard_all_removes_every_kind_and_keeps_others`(다른 작업 번호·다른 접두사 폴더는 남음), `no_tools_args_match_java`(가짜 claude가 받은 인자), `exec_without_tools_strips_stack_secrets`.
- [ ] **Step 2~4:** 실패 확인 → 구현 → 전체 줄 세 번. **`tests/deploy.rs`는 한 줄도 고치지 않는다.**
- [ ] **Step 5: Commit** `refactor(worker-rs): expose undeploy, discard all worktree kinds, tool-less claude`

### Task 7: GitLab 병합기

**Files:**
- Create: `worker-rs/src/closer/mod.rs`, `worker-rs/src/closer/gitlab.rs`
- Test: `worker-rs/tests/closer_gitlab.rs`

**Interfaces:**
- Consumes: Task 4의 `gitlab-*.json`, Task 5의 `contract` 문구·`mask`.
- Produces:
  - `closer::Closer` trait: `fn supports(&self, r: &RepoRef) -> bool; fn merge(&self, r: &RepoRef, pr: i32, head_sha: &str, method: &str) -> Result<Option<String>, CloseError>; fn delete_branch(&self, r: &RepoRef, branch: &str) -> Result<(), CloseError>; fn retarget_dependents(&self, r: &RepoRef, branch: &str, new_target: &str) -> Result<Vec<String>, CloseError>;` (Java `MergeRequestCloser`와 같은 뜻). `CloseError::Refused(String)`(사람이 읽는 사유 그대로) / `CloseError::Other(String)`.
  - `closer::GitLabCloser::new(token: Option<String>, sleeper: Box<dyn Fn(Duration)>)` — API 주소는 `RepoRef`에서 Java `RepoRef.apiBase()`와 같게.
- [ ] **Step 1: 실패하는 시험** — `gitlab_cases_replay`: 사례마다 가짜 서버에 `responses`를 순서대로 주고, 나간 요청이 `requests`와 같고(메서드·경로·본문), 결과가 `outcome`과 같음. 사례 수를 세어 0이면 실패. 추가: 토큰이 요청 헤더에만 있고 실패 사유에 없음(응답 본문이 토큰을 되비치는 사례 포함), 대기 횟수가 10을 넘지 않음.
- [ ] **Step 2~4:** 실패 확인 → 구현 → 전체 줄 세 번.
- [ ] **Step 5: Commit** `feat(worker-rs): GitLab merge, branch delete and retarget like Java`

### Task 8: GitHub 병합기와 원격 브랜치 끝

**Files:**
- Create: `worker-rs/src/closer/github.rs`, `worker-rs/src/bin/fake_gh.rs`(기능 `test-bins`)
- Modify: `worker-rs/src/repo.rs`(원격 브랜치 끝), `Cargo.toml`(bin 항목)
- Test: `worker-rs/tests/closer_github.rs`, `worker-rs/tests/remote_tip.rs`

**Interfaces:**
- Consumes: Task 4의 `gh-commands.json`, Task 7의 `Closer`.
- Produces: `closer::GitHubCloser::new(gh_path: PathBuf, pat: Option<String>, sleeper: Box<dyn Fn(Duration)>)` — `Closer` 구현, `GH_TOKEN` 전달은 Java와 같게. `repo::GitCache::remote_branch_tip(&self, r: &RepoRef, branch: &str) -> Option<String>` — Java `GitOpsService.remoteBranchTip`과 같게(`git ls-remote`, 무프롬프트, 자격증명은 전송에만, 못 읽으면 `None`).
- [ ] **Step 1: 실패하는 시험** — `gh_cases_replay`(가짜 gh가 받은 인자 목록·결과가 사례와 같음, `GH_TOKEN`이 env로만 가고 인자·출력에 없음), `remote_tip_reads_existing_branch`, `remote_tip_none_for_missing_branch`(로컬 bare 저장소), `remote_tip_error_never_shows_token`.
- [ ] **Step 2~4:** 실패 확인 → 구현 → 전체 줄 세 번.
- [ ] **Step 5: Commit** `feat(worker-rs): GitHub close via gh and remote branch tip`

### Task 9: 산출물 꺼내기·업로드

**Files:**
- Create: `worker-rs/src/artifact.rs`
- Modify: `worker-rs/src/bin/fake_docker.rs`(필요하면 `create`·`cp` 흉내 확장 — 2단계 시험이 그대로 통과해야 함)
- Test: `worker-rs/tests/artifact.rs`

**Interfaces:**
- Consumes: Task 3의 `artifact-pick.json`, Task 5의 `put_artifact`·`get_artifact`, 2단계 `docker::Docker`.
- 의존성: SHA-256에 `sha2`(순수 Rust)를 더한다. 더한 뒤 `cargo tree -e normal`에 windows-sys 0.6x가 없음을 확인하고 `Cargo.toml`에 이유를 주석으로(2단계 고정 주석과 같은 규칙).
- Produces: `artifact::publish(task: &TaskClaim, docker: &Docker, api: &ApiClient, cfg: &CloseConfig, work_dir: &Path) -> Result<Published, String>`, `pub struct Published { pub info: ArtifactInfo, pub reused: bool }`. 이미지 이름 `netis-task-{id}:{head_sha 앞 7자}`(Java `DeployService.shortSha`와 같게). 임시 컨테이너·임시 파일은 성공·실패 모두 지운다.
- [ ] **Step 1: 실패하는 시험** — `artifact_pick_cases`(사례 전부), `publish_uploads_and_reports_info`(가짜 docker가 파일을 내놓고 가짜 API가 받은 바이트·해시가 같음), `publish_reuses_stored`(조회가 같은 이름·해시를 돌려주면 업로드 없음 — Java 재사용 규칙 그대로), `publish_cleans_up_on_failure`(임시 컨테이너 `rm`, 임시 폴더 없음), `publish_streams_large_file`(64MB 파일 — 업로드 함수가 `Read`로 흘려 보내고 해시는 버퍼 단위로 계산함을 가짜 서버가 받은 조각으로 확인), 시간 상한 초과 문구.
- [ ] **Step 2~4:** 실패 확인 → 구현 → 전체 줄 세 번.
- [ ] **Step 5: Commit** `feat(worker-rs): close artifact copy and streaming upload`

### Task 10: 노트

**Files:**
- Create: `worker-rs/src/note.rs`
- Test: `worker-rs/tests/note.rs`

**Interfaces:**
- Consumes: Task 3의 노트 사례·프롬프트, Task 5의 `mask_note`, Task 6의 `exec_without_tools`.
- Produces:
  - `note::render_prompt(task: &TaskClaim, merge_sha: Option<&str>) -> String`
  - `note::resolve_folder(vault: &Path, task: &TaskClaim, cfg: &CloseConfig, claude: &ClaudeExec, work: &Path) -> Result<Resolved, StepFailure>`, `pub struct Resolved { pub folder: String, pub record: bool, pub usage: Option<Usage> }`
  - `note::clean(raw: &str) -> String`, `note::meta(task: &TaskClaim, merge_sha: Option<&str>, uploaded: Option<&ArtifactInfo>) -> NoteMeta`
  - `note::write(vault: &Path, folder: &str, progress_folder: &str, meta: &NoteMeta, body: &str, today: time::Date) -> Result<Written, String>`, `pub struct Written { pub relative_path: String }`
  - `pub struct NoteMeta`(Java `CloseNoteWriter.NoteMeta`의 칸 전부: 작업 번호·제목·PR 주소·병합 커밋·산출물·산출물 줄·유지 브랜치)
  - `pub struct StepFailure { pub message: String, pub usage: Option<Usage> }` — Task 11이 같은 타입을 쓴다.
- [ ] **Step 1: 실패하는 시험** — 노트·폴더·정리·메타·프롬프트 사례 전부 재생(쓰기 사례는 임시 볼트에 쓰고 파일 내용을 바이트로 비교), `rewrite_same_note_overwrites_and_adds_progress_once`, `folder_claude_failure_carries_usage`(가짜 claude), `note_text_masks_bare_tokens`.
- [ ] **Step 2~4:** 실패 확인 → 구현 → 전체 줄 세 번.
- [ ] **Step 5: Commit** `feat(worker-rs): close note folder, prompt and vault writer like Java`

### Task 11: 종료 흐름

**Files:**
- Create: `worker-rs/src/close.rs`
- Test: `worker-rs/tests/close.rs`

**Interfaces:**
- Consumes: Task 5~10 전부, 2단계 `DeployDeps`.
- Produces: `close::CloseDeps<'a> { worker_id, api: &ApiClient, cache: &GitCache, worktrees: &Worktrees, claude: &ClaudeExec, docker: &Docker, deploy: &DeployDeps<'a>, closers: &[Box<dyn Closer>], cfg: &CloseConfig, repos_dir: &Path, today: fn() -> time::Date }`, `close::process_close(task: &TaskClaim, deps: &CloseDeps) -> ResultRequest` — 패닉하지 않는다(2단계 `catch_unwind` 방식). 순서·건너뛰기·진행 보고·실패 사유·사용량 합은 Java `TaskCloser.process`와 같게, 그리고 Global Constraints의 부분 패치 거부를 맨 앞에.
- [ ] **Step 1: 실패하는 시험**(가짜 API·가짜 GitLab·가짜 docker·가짜 claude·임시 볼트·로컬 git 원격으로 흐름 전체):
  - `merge_close_runs_all_steps_in_order`(진행 보고 순서·본문이 골든과 같음, 결과 `closed`와 사용량 합)
  - `keep_branch_close_skips_merge_and_delete`, `keep_branch_missing_remote_fails_before_undeploy`(docker 호출 0)
  - `missing_vault_fails_before_merge`(GitLab 요청 0), `patch_claim_refused_before_anything`(요청 0, 문구 일치)
  - `retry_skips_done_steps`(`MERGED,UNDEPLOYED`면 병합·중지 요청 0)
  - `never_deployed_records_undeploy_without_docker`
  - `retarget_failure_keeps_branch`(삭제 요청 0), `merge_refused_reports_reason_verbatim`
  - `note_failure_reports_usage`, `unexpected_error_reason_format`(`<단계> 실패: <원인>`)
  - `no_token_anywhere`(결과·진행 보고·로그 캡처·노트에 가짜 토큰 없음)
  - `test_only_project_refuses_other_repo`(`CLOSE_TEST_ONLY_PROJECT`가 다른 경로면 요청 0, 같으면 정상)
  - `local_worktrees_discarded_after_success`
- [ ] **Step 2~4:** 실패 확인 → 구현 → 전체 줄 세 번.
- [ ] **Step 5: Commit** `feat(worker-rs): close flow like Java TaskCloser`

### Task 12: 실행 루프 연결

**Files:**
- Modify: `worker-rs/src/{runner.rs, contract.rs, main.rs}`, `worker-rs/tests/`(실행 루프 시험)

**Interfaces:**
- Consumes: Task 11의 `process_close`.
- Produces: `IMPLEMENTED_KINDS = ["ANALYSIS", "DEPLOY", "UNDEPLOY", "CLOSE"]`. 실행기의 종류 분기에 `("CLOSE", …)`. `supports`는 설정된 종류에 `DEPLOY`가 있으면 `deployOverrides`, `CLOSE`가 있으면 `closeKeepBranch`(둘 다면 둘 다, `closePatch`는 없음). `CLOSE`를 켰는데 볼트가 없으면 기동 로그 경고 한 줄(기동은 계속). 결과 뒤 워커 로그 줄은 Java `WorkerMainLoop`의 CLOSE 분기와 같게.
- [ ] **Step 1: 실패하는 시험** — `close_kind_dispatches_to_close_flow`, `supports_tokens_follow_kinds`(네 조합, `closePatch` 없음), `close_without_vault_warns_at_startup`, `analysis_only_config_unchanged`(설정·supports·기동 로그가 지금과 같음), 계약 상수 시험의 종류 목록 갱신.
- [ ] **Step 2~4:** 실패 확인 → 구현 → 전체 줄 세 번.
- [ ] **Step 5: Commit** `feat(worker-rs): take CLOSE when configured`

### Task 13: 문서

**Files:**
- Modify: `worker-rs/README.md`, `docs/rust-pilot/README.md`(단계 표·종료 전환·되돌리기·부분 패치 주의), `CLAUDE.md`(Rust 워커 시범 단락), `.github/workflows/ci.yml`(바꿀 것이 없으면 그대로 — 새 시험 바이너리가 `--features test-bins`로 도는지만 확인)

- [ ] **Step 1:** 전환 두 줄(스펙 "전환 방식"), 되돌리기, "부분 패치를 켜려면 먼저 종료를 Java로", 계약 갱신 명령(새 시험 두 클래스 포함), Rust 워커가 죽었을 때 종료대기가 쌓인다는 사실을 적는다. 공개 저장소 규칙(사내 IP·고객 이름 없음).
- [ ] **Step 2:** Rust 전체 줄 한 번, 계약 시험 네 클래스.
- [ ] **Step 3: Commit** `docs: worker-rs close switch, rollback and contract refresh`

### Task 14: 격리 끝-끝과 결과 (메인 세션이 직접)

**Files:** Create `docs/rust-pilot/worker-close-results.md`

- [ ] **Step 0: 승인** — 시험용 GitLab 프로젝트(누가 만들지·이름·끝난 뒤 처리), 원격 도커 서버 사용, 실제 claude 호출. 승인 전에는 하지 않는다.
- [ ] **Step 1:** 첫 확인 — Rust가 시험용 프로젝트의 GitLab API를 한 번 부른다(TLS). 실패하면 멈추고 보고.
- [ ] **Step 2:** 격리 조건(스펙 §12-3)으로 임시 API·임시 DB·임시 볼트·임시 홈. Rust 워커에 `CLOSE_TEST_ONLY_PROJECT`를 시험 프로젝트 경로로 준다. 시험 프로젝트 밖의 작업은 만들지 않는다.
- [ ] **Step 3:** 경우 — Rust 배포 → 종료(산출물 포함) 한 줄, 병합 종료(의존 MR target 옮기기 포함), 브랜치 유지 종료, draft MR, 충돌 MR 거부와 재시도, 이미 병합된 MR. 2단계 배포 경우 하나를 다시 돌려 배포 동작이 같은지 확인.
- [ ] **Step 4:** 정리 — 시험 컨테이너·이미지·worktree·임시 클러스터 삭제, 라이브 컨테이너 목록·라이브 DB(시험 번호 흔적 0)·라이브 볼트(시험 노트 없음) 확인.
- [ ] **Step 5:** 결과 문서(스펙 §13 항목과 확인하지 못한 것 — GitHub 경로는 가짜로만). Commit `docs: worker-rs close isolated e2e results`.
