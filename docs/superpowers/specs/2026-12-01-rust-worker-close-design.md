# Rust 워커 — 종료(CLOSE) 이식 설계 (2026-12-01, 승인 대기)

## 의도

Rust 워커 시범의 다음 조각이다. 지금까지는 1단계 뼈대와 분석(PR #153), 2단계 배포·배포 중지(PR #154)를 옮겼다. 사용량 서비스(PR #155)는 별도 서비스다.

**이후 단계의 목표는 사용자가 정했다(2026-12-01): 이 PC의 Java 워커를 내리는 것.** 처음 이유였던 메모리(Java 워커 JVM 약 315~385MB)는 Java 워커를 완전히 내릴 때만 얻는다. 순서는 사용자가 고른 대로 **종료 → 주기 작업 → 구현·디자인**이고, 조각마다 멈출 수 있다. 이 문서는 첫 조각인 **종료(CLOSE)** 다.

끝나면: 스위치를 바꿨을 때 Rust 워커가 실제 종료 작업을 받아 Java 워커와 같은 결과를 낸다(같은 병합·같은 진행 보고·같은 노트 파일·같은 산출물·같은 실패 사유). 두 구현은 계약 파일로 묶여 있고, 실제 GitLab 시험용 프로젝트로 검증한 기록이 있다.

숨기지 않을 사실:

- **이 조각만으로는 메모리 이득이 없다.** 구현·디자인과 주기 작업이 Java 워커에 남는다.
- **부분 패치는 이번에 옮기지 않는다(사용자 결정 2026-12-01).** 라이브에서 한 번도 켜진 적이 없고(스위치 `CLOSE_PATCH_ENABLED` 꺼짐), 종료 코드의 약 3분의 1(Java 약 1,000줄)이다. 서버가 부분 패치 종료를 Rust 워커에 넘기지 않게 막는다(§1). **Java 워커를 내리기 전에 다시 정해야 한다** — 옮기거나 기능을 없애거나.
- **종료는 되돌릴 수 없는 일을 한다**: 고객 레포의 기준 브랜치에 병합, 원격 브랜치 삭제, 컨테이너·DNS 삭제. 그래서 실제 GitLab 시험용 프로젝트로 먼저 확인한다(사용자 결정 2026-12-01).
- 실사용(최근 60일, 2026-12-01 조회): 종료 36건 **전부 GitLab**. 산출물 업로드 6건, 브랜치 유지 종료 3건, 부분 패치 0건. 종료 실패는 GitLab 병합 가능 여부 계산 중 422가 4건, 충돌 5건, head 불일치 1건. 라이브에는 `GITHUB_PAT`이 없어 GitHub 병합은 지금 쓸 수 없는 상태다.
- **2단계 조건이 아직 안 찼다.** "Rust가 처리한 배포 10건에 Rust 탓 실패 0"이 다음 단계의 조건인데, 전담 전환(2026-11-30 15:30) 뒤 실제 배포는 아직 0건이다. 설계와 구현은 지금 하고, **라이브 전환은 그 조건이 찬 뒤**로 둔다.

## 목표 / 비목표 / 반목표

- 목표
  1. `worker-rs`가 CLOSE를 처리한다:
     - 볼트 확인과, 브랜치 유지 종료의 원격 브랜치 확인
     - 병합(GitLab REST, GitHub `gh`)
     - 배포 중지(2단계 코드 재사용, 띄운 적 없는 작업은 기록만)
     - 산출물 꺼내기·업로드
     - 노트(폴더 고르기, 본문 생성, 볼트에 쓰기, 진행상황 노트 추기)
     - 의존 MR의 target 옮기기와 원격 브랜치 삭제, 로컬 worktree 정리
     - 단계별 진행 보고와 종료·종료실패 보고(claude 사용량 포함)
  2. 서버가 부분 패치 종료를 그것을 모르는 워커에 넘기지 않게 한다(능력 토큰 `closePatch`).
  3. 계약 파일을 종료 범위로 넓힌다.
  4. 전환은 `public.env` 두 줄이고, 되돌리기도 두 줄이다. 기본값은 지금과 같다.
  5. 시험용 GitLab 프로젝트로 격리 끝-끝을 하고, 실사용 종료로 검증해 결과를 남긴다.
- 비목표: 부분 패치(§1). 주기 작업 — 상태 대조, 도커·DNS 정리, worktree·레포 캐시 정리, 사용량 수집(다음 조각). 구현·디자인. 원격 워커 2대·macOS. 종료 메일(API가 보낸다). Java 종료 코드 삭제나 리팩터링.
- 반목표
  - head_sha 고정이 깨져 **확인하지 않은 커밋이 병합되는 것**.
  - 볼트·설정 누락을 **병합 뒤에야** 발견하는 것(Java처럼 되돌릴 수 없는 단계 전에 확인한다).
  - GitLab·GitHub 토큰이 로그·실패 사유·노트·계약 파일에 나가는 것.
  - 시험이 고객 레포·라이브 MR·라이브 볼트·라이브 컨테이너를 건드리는 것.
  - 부분 패치 종료를 Rust 워커가 패치 없이 끝내 버리는 것.
  - 스위치를 바꾸지 않았는데 라이브 동작이 달라지는 것.

## 접근

| 결정 | 선택 | 기각한 것과 이유 |
|---|---|---|
| 어디에 만드나 | 기존 `worker-rs`(동기 코드)에 종료를 더한다 | 별도 비동기 서비스 — 같은 PC에서 워커 둘이 레포 캐시와 잠금을 나눠 써야 해 얻는 게 없다. Java 코드를 감싸 부르기 — Java 워커를 못 내리므로 목표와 어긋난다 |
| 부분 패치(**사용자 결정**) | 미룬다. 서버가 능력 토큰 `closePatch`가 없는 워커에 부분 패치 종료를 넘기지 않는다 | 같이 옮기기 — 조각이 약 1.5배 커지고, 실사용이 없어 실제 일감으로 검증할 수 없다. Rust가 패치 종료를 받아 실패 처리 — 스위치를 켜는 순간 모든 패치 종료가 실패한다 |
| 전환 방식 | 2단계와 같은 **전담**: Rust가 CLOSE를 받고 Java에서 뺀다 | 경쟁 — 두 워커가 종료를 한 건씩 동시에 돌리면 같은 레포의 MR 병합·브랜치 삭제가 겹치고, 실패가 누구 탓인지 가르기 어렵다 |
| GitLab 호출 | 2단계에 이미 있는 HTTP 클라이언트(OS TLS)로 REST를 부른다 | `curl.exe` 하위 프로세스 — 동작하겠지만 의존성 없이 되는 길이 있다 |
| GitHub 병합 | Java처럼 `gh` CLI를 하위 프로세스로 부른다 | REST 직접 구현 — Java와 동작이 갈라진다. 라이브에서 쓰지 않는 경로라 같게 두는 쪽이 싸다 |
| 실제 GitLab 확인(**사용자 결정**) | 사내 GitLab의 **시험용 프로젝트**로 격리 끝-끝에서 실제 병합한다 | 가짜 서버만 — GitLab의 병합 가능 여부 계산 대기·충돌 판정을 흉내 낼 수 없고, 첫 실수가 고객 레포에서 난다 |
| 계약 | 지금까지의 방식(Java 시험이 골든 파일을 만들고 지킴)에 종료 사례를 더한다 | Java 로직을 Rust에서 다시 유도 — 파일 이름 규칙·프런트매터·실패 문구가 조용히 어긋난다 |

## 전환 방식

2단계에서 사용자가 고른 전담 방식을 그대로 따른다(작성자 판단 — 틀리면 고쳐 주세요).

| | 지금 | 전환 뒤 |
|---|---|---|
| Rust | `WORKER_RS_KINDS=ANALYSIS,DEPLOY,UNDEPLOY` | `WORKER_RS_KINDS=ANALYSIS,DEPLOY,UNDEPLOY,CLOSE` |
| Java | `WORKER_KINDS=ANALYSIS,IMPLEMENTATION,DESIGN,CLOSE` | `WORKER_KINDS=ANALYSIS,IMPLEMENTATION,DESIGN` |

- **전환 조건**: 2단계 조건(Rust 처리 배포 10건, Rust 탓 실패 0)이 찼고, 진행 중인 종료가 없을 때. 전환은 사용자 승인으로 한다.
- **되돌리기**: 두 줄을 전환 전 값으로 되돌리고 두 워커를 재기동한다(진행 중 작업이 없을 때). 종료는 단계 진행이 서버에 남으므로, 끊긴 종료는 다른 워커가 남은 단계부터 이어 한다.
- **Rust 워커가 죽으면** 종료대기가 쌓인다. 알림은 없고 관리 화면의 워커 상태와 대기 건수로만 보인다.
- **부분 패치를 켜려면**(`CLOSE_PATCH_ENABLED=true`) 먼저 종료를 Java로 되돌린다. Rust가 CLOSE를 맡은 동안 켜면 부분 패치 종료가 받을 워커 없이 종료대기에 남는다(실패하지는 않는다).

## 설계

**기준**(지금까지와 같다): "Java와 같게"인 동작은 이 문서의 요약과 Java 코드가 다르면 **Java 코드가 기준**이다. 예외는 "Java와 다르게"라고 적은 곳뿐이다.

기준 파일(모두 `workerdaemon/`):
- 오케스트레이션: `TaskCloser.java`
- 병합: `MergeRequestCloser.java`, `GitLabMrCloser.java`, `GitHubPrCloser.java`
- 산출물: `ArtifactPublisher.java`, `ArtifactProperties.java`, `util/ArtifactNames`
- 노트: `CloseNoteFolderResolver.java`, `CloseNotePrompt.java`, `CloseNoteWriter.java`, `CloseProperties.java`
- 그 밖: `DeployService.undeploy`, `GitOpsService.remoteBranchTip`, `WorktreeService.discard`, `WorkerMainLoop`의 CLOSE 분기

### 1. 종류와 능력

- Rust 워커는 `CLOSE`를 받을 수 있는 종류로 인식한다. 받는 것은 `WORKER_RS_KINDS`에 있을 때뿐이다(구현 안 한 종류를 받으면 멈추는 지금 규칙 그대로).
- Rust 워커는 `supports`에 `closeKeepBranch`를 더한다. **`closePatch`는 보내지 않는다.**
- **API 변경**:
  - 능력 토큰 `closePatch`를 더한다(`WorkerCapabilities`, `TaskRepository.findClaimableAmong`). 이 토큰이 없는 워커에는 `close_patch_mode='REQUIRED'`인 종료대기를 넘기지 않는다. 기존 `closeKeepBranch` 가드와 같은 모양이다.
  - Java 워커는 `WorkerHttpClient.SUPPORTS`에 `closePatch`를 더한다.
  - 스위치가 꺼져 있는 동안은 `REQUIRED`가 생기지 않으므로 실제 동작 차이는 없다.
- **방어**: 그래도 Rust 워커가 `closePatch`가 실린 claim(아직 `PATCH_BUILT` 전)을 받으면, 되돌릴 수 없는 단계 전에 종료실패로 끝낸다(구버전 API 대비). 문구 예: `부분 패치는 이 워커가 처리하지 않습니다 — 종료를 Java 워커로 되돌리고 재시도하세요`.

### 2. 종료 흐름 (Java `TaskCloser.process`와 같은 순서·같은 보고·같은 실패 사유)

1. **사전 확인**(아무것도 하기 전)
   - 노트 단계가 남았으면 볼트를 확인한다.
   - 브랜치 유지 종료이고 배포 중지가 남았으면, 작업 브랜치가 원격에 있는지 `git ls-remote`로 확인한다.
2. **병합**(병합 종료이고 `MERGED` 전): PR 번호가 없으면 실패. head_sha를 고정해 병합하고(`CLOSE_MERGE_METHOD`), `MERGED`를 병합 커밋과 함께 보고한다.
3. **배포 중지**(`UNDEPLOYED` 전): 띄운 적 없는 작업이면 중지 없이 기록만 한다. 판정은 `closeContext`에 배포 주소도 배포 시각도 없을 때로, API·Java와 같은 기준이다. 아니면 2단계의 배포 중지(컨테이너 삭제 + 공개 주소 DNS 삭제)를 부른다.
4. **산출물**(claim에 `closeArtifact`가 있고 `ARTIFACT_UPLOADED` 전): §5.
5. **노트**(`NOTE_WRITTEN` 전): §6. 진행 보고에 노트 경로와, 이번에 정한 폴더를 싣는다.
6. **브랜치 정리**(병합 종료이고 `BRANCH_DELETED` 전): 지울 브랜치를 target으로 쓰는 열린 MR을 기준 브랜치로 옮긴 뒤 원격 브랜치를 지운다.
7. **로컬 정리**: 그 작업의 worktree를 종류마다 지운다(레포 잠금 안에서, 실패는 경고만).
8. **결과 보고**: `closed` 또는 `closeFailed`. 두 claude 호출(폴더 고르기·노트 생성)의 사용량을 더해 싣고, 실패여도 claude가 돈 뒤면 그 사용량을 싣는다.

- 단계마다 claim의 `closeProgress`에 있으면 건너뛴다. 실패하면 그 뒤 단계는 하지 않는다.
- **실패 사유의 Java와 다른 점**: Java는 예상 못 한 예외를 `<단계> 실패: <예외 클래스 이름>: <메시지>`로 적는다. Rust에는 같은 클래스 이름이 없으므로 `<단계> 실패: <원인>`으로 적는다. 사람이 읽는 고정 문구(병합 거부·충돌·head 불일치·볼트 없음 등)는 계약 목록으로 Java와 같게 둔다. API·화면에는 종료 실패 사유의 글자를 비교하는 코드가 없다(점검 확인) — 사람이 읽는 데만 쓰인다.
- 모든 실패 사유·로그는 토큰을 가린다(1단계 `mask.rs`, Java `GitRemotes.mask`와 같은 규칙).

### 3. GitLab 병합 (Java `GitLabMrCloser`와 같게)

- 주소는 Java처럼 레포 URL에서 만든다(`RepoRef.apiBase()`) — 시험에서는 가짜 서버 `http://127.0.0.1:<포트>`를 쓸 수 있다.

- 쓰는 호출: MR 조회(상태·draft·sha·`detailed_merge_status`), draft 해제(제목의 `Draft:` 접두어 제거, 실패하면 원복), 병합(sha 고정, 병합 방식에 따라 squash), 브랜치 삭제(`404 Branch Not Found`만 이미 없음으로 본다), 브랜치를 target으로 쓰는 열린 MR 목록과 target 바꾸기, target 브랜치 존재 확인.
- **병합 가능 여부 계산 대기**: 2초 간격 최대 10회 다시 읽는다. 대기 뒤에는 상태와 고정 sha를 다시 확인한다. 계산 중이면 `병합 가능 여부 확인 중 — 잠시 뒤 재시도하세요`로 거부한다.
- 충돌 문구는 `기준 브랜치 반영`을 안내한다. MR이 충돌로 보이는데 target 브랜치가 없으면 `target 브랜치 없음: …`. 이미 병합된 MR이면 그 병합 커밋을 쓴다.
- 토큰은 `GITLAB_TOKEN`이고 요청 헤더로만 보낸다.
- **TLS**: 라이브 GitLab은 https다. Java는 자체 인증서 저장소를, Rust(OS TLS)는 Windows 인증서 저장소를 쓴다. 인증서가 사내 발급이면 Rust만 실패할 수 있다. **격리 끝-끝의 첫 단계로 Rust가 GitLab API를 한 번 부르는 것을 확인한다.** 실패하면 멈추고 보고한다(예비안은 그때 정한다). 이 PC의 git은 Windows 인증서 저장소(`http.sslBackend=schannel`)로 이미 라이브 GitLab에 붙으므로 통할 가능성이 높다.

### 4. GitHub 병합 (Java `GitHubPrCloser`와 같게)

- `gh` CLI로 PR 병합·브랜치 삭제·target 옮기기를 한다. 토큰 전달은 Java와 같다(`GITHUB_PAT` → `GH_TOKEN`).
- 라이브에 `GITHUB_PAT`이 없어 지금은 쓸 수 없는 경로다. 그래서 검증은 가짜 `gh`로만 한다. 이 사실을 결과 문서에 적는다.

### 5. 산출물 (Java `ArtifactPublisher`와 같게)

- 배포 이미지 `netis-task-{id}:{sha7}`에서 `docker create --entrypoint true` 뒤 `docker cp`로 꺼낸다. 원격 도커 서버라 파일이 원격에서 이 PC로 복사된다.
- 파일 고르기 규칙은 Java와 같다:
  - 카탈로그 경로가 있으면 그 경로.
  - 없으면 `/opt/netis-artifact/` 바로 아래 파일 하나(2개 이상이면 실패).
  - 그것도 없으면 `CLOSE_ARTIFACT_SEARCH_DIRS`에서 하나일 때만.
  - 허용 확장자는 `ArtifactNames`.
- 업로드는 `PUT /worker/tasks/{id}/artifact`에 원시 본문, 쿼리 `workerId`·`name`·`source`, 헤더 `X-Artifact-Sha256`을 싣는다. **파일을 메모리에 통째로 올리지 않고 흘려 보낸다**(라이브 최대 약 530MB). API는 입력 스트림으로 받고 `Content-Length`에 기대지 않는다. 해시를 먼저 계산하므로 파일을 두 번 읽는 것은 Java와 같다. 이미 보관된 것이면 다시 올리지 않는 규칙도 Java와 같다.
- 시간 상한(`CLOSE_ARTIFACT_COPY_TIMEOUT`·`CLOSE_ARTIFACT_UPLOAD_TIMEOUT`, 기본 10분)과 임시 컨테이너·임시 파일 정리도 Java와 같다.

### 6. 노트 (Java `CloseNoteFolderResolver`·`CloseNotePrompt`·`CloseNoteWriter`와 같게)

- **볼트**: `CLOSE_OBSIDIAN_VAULT_DIR`. 없거나 폴더가 아니면 Java와 같은 문구로 실패한다. 이 확인은 사전 확인(§2-1)에서 이미 한 번 한다.
- **폴더 결정**: 카탈로그 노트 폴더 → claude가 볼트 `{루트}` 아래 2단계 폴더 중에서 고르기(도구 없음, `CLOSE_NOTE_MODEL`, 2분) → `{루트}/{별칭}` → `CLOSE_NOTE_FOLDER`. 2·3에서 정한 폴더만 진행 보고로 기록을 요청한다.
- **본문 생성**: `claude -p`에 Java `ClaudeExecAdapter.NO_TOOLS_ARGS`(`--strict-mcp-config --tools ""`)와 `CLOSE_NOTE_MODEL`·`CLOSE_NOTE_TIMEOUT`. Rust `claude.rs`에는 이 실행 방식이 아직 없어 새로 넣는다. 프롬프트는 `CloseNotePrompt.DEFAULT_TEMPLATE`이다(yml에 덮어쓰는 키가 없다). 작업 폴더는 `{REPOS_DIR의 형제}/close/task-{id}`이고 끝나면 지운다. 출력이 비거나 코드펜스만 있으면 실패한다.
- **쓰기**: 파일 이름 규칙, 프런트매터(병합 커밋, 산출물, `branch_kept`), 본문 끝 산출물 줄을 Java와 같게 쓴다. 같은 경로면 덮어써서 재시도해도 결과가 같다. 진행상황 노트(`netisMaker-진행상황-{date}.md`)에 한 줄을 더하고, 이미 있으면 더하지 않는다.
- 가리기: 노트에 들어가는 글은 Java와 같은 규칙(`SecretMasks`·`GitRemotes.mask`)으로 가린다. Rust `mask.rs`에는 URL 자격증명 가리기만 있으므로 맨 토큰 규칙(`SecretMasks.BARE_TOKENS`)을 새로 옮기고 계약 사례로 묶는다.
- claude 자식 env에서 스택 비밀을 빼는 것은 1단계 그대로다.

### 7. 진행 보고·결과 보고

- 진행 보고 `POST /worker/tasks/{id}/close-progress`의 본문 모양은 Java `CloseProgressRequest`와 같다. 부분 패치 칸(`baseSha`·`patchEmpty`·`patchFileCount`)은 늘 비운다.
- 결과 보고의 재시도와 유실 보고 파일은 1단계 그대로다.

### 8. 설정 (env, Java와 같은 이름·기본값)

| 이름 | 기본 |
|---|---|
| `CLOSE_OBSIDIAN_VAULT_DIR` | 없음 |
| `CLOSE_NOTE_FOLDER` | `HamonSoft/netisMaker` |
| `CLOSE_MERGE_METHOD` | `merge` |
| `CLOSE_NOTE_MODEL` | `sonnet` |
| `CLOSE_NOTE_TIMEOUT` | `10m` |
| `CLOSE_ARTIFACT_SEARCH_DIRS` | `/usr/local/tomcat/webapps,/app` |
| `CLOSE_ARTIFACT_COPY_TIMEOUT` | `10m` |
| `CLOSE_ARTIFACT_UPLOAD_TIMEOUT` | `10m` |
| `GITLAB_TOKEN`, `GITHUB_PAT` | 없음 |

- 시작 스크립트는 `public.env`를 프로세스 env로 올리고 서비스마다 넘긴 키만 덮어쓰므로, Rust 워커는 이 값들을 이미 물려받는다(점검 확인). 스크립트는 바꾸지 않는다.
- CLOSE를 켰는데 볼트가 없으면 기동 로그에 경고 한 줄을 남긴다(기동은 계속한다). 종료가 오면 Java처럼 병합 전에 실패한다.

### 9. 계약 파일 확장 (`worker-rs/contract/`, Java 시험이 만들고 지킴)

| 묶음 | 내용 |
|---|---|
| 통신 본문 | 종료 claim — 병합 종료·브랜치 유지·산출물 있음·재시도(진행 일부 완료)·`closeContext` 각 경우. 진행 보고 단계별, 결과 `closed`·`closeFailed`(사용량 포함), 산출물 업로드 헤더 |
| 문구 | 노트 프롬프트 템플릿, 폴더 고르기 프롬프트, 종료 실패 고정 문구 목록(소스 파일에 그대로 있는지 Java 시험이 대조) |
| 순수 함수 사례(입력 → Java 출력) | 노트 파일 이름·경로, 프런트매터와 본문 조립, 진행상황 줄, 출력 정리(코드펜스), 산출물 줄, 띄운 적 없음 판정, 폴더 결정(claude 답 → 폴더), 산출물 파일 고르기, 사용량 합 |
| 요청 순서 사례 | 가짜 GitLab 서버에 대한 Java 병합기의 요청 순서(메서드·경로·본문) — 정상, draft, 계산 대기 뒤 성공, 계산 중 거부, 충돌, head 불일치, 이미 병합됨, target 옮기기, 브랜치 이미 없음. Rust 시험이 같은 응답을 주고 같은 요청이 나오는지 확인한다. GitHub는 `gh` 인자 목록 사례 |

계약 파일에는 가짜 값만 넣는다(가짜 호스트·가짜 토큰·지어낸 레포 이름). 공개 저장소다.

### 10. 기동·정지

- 스크립트 구조는 그대로다. 종료를 켜는 것은 §전환 방식의 두 줄이다.
- 재기동으로 종료가 끊기면 서버가 처리한다(기동 알림 때 `종료중` → `종료대기`로 재큐, 남은 단계부터). 종료중 상한은 claim부터 60분(`app.task.close-stale-threshold-minutes`)이고, Rust 하트비트는 처리 중에도 돈다. Rust 워커를 재기동할 때는 자기 이름으로 진행 중인 종료가 없는지 먼저 본다.

### 11. 2단계 코드를 건드리는 범위 (작성자 판단)

종료는 2단계 코드를 가져다 쓴다. 병합해 라이브를 재기동하면 지금 모든 배포를 맡은 worker-rs가 새 실행 파일로 바뀌므로, 배포 동작이 달라지면 안 된다.

- 고쳐야 하는 곳: 배포 중지의 안쪽 함수를 결과 보고에서 떼어 내기(`deploy.rs` `process_undeploy`), 도커·DNS 설정을 읽는 조건에 CLOSE 더하기(`config.rs`), worktree 지우기를 배포 한 종류에서 다섯 종류로 넓히기(`worktree.rs`).
- 규칙: **동작을 바꾸지 않는 꺼내기·넓히기만** 한다. 기존 배포 시험이 그대로 통과해야 하고, 격리 끝-끝에서 2단계의 배포 경우를 한 번 다시 돌린다.
- 2단계 조건(Rust 처리 배포 10건)은 새 실행 파일로도 이어 센다. 그 사이 Rust 탓 실패가 나면 어느 실행 파일에서 났는지 함께 적는다.
- 병합·라이브 반영 시점은 푸시 때 사용자가 정한다(`closePatch` 가드가 든 API·Java 워커 재기동 포함 — 스위치가 꺼진 동안은 동작이 같다).

### 12. 시험과 검증

1. **단위·계약 시험**(CI, Windows·Ubuntu): §9의 모든 사례, 설정 검사, 가리기.
2. **가짜 도구 시험**(CI): 가짜 GitLab 서버, 가짜 `gh`, 가짜 `docker`, 가짜 claude, 로컬 git 원격, 임시 볼트로 종료 흐름 전체.
   - 정상 종료, 브랜치 유지 종료, 재시도(남은 단계부터)
   - 볼트 없음(병합 전 실패), 원격 브랜치 없음(배포 중지 전 실패)
   - 계산 대기 뒤 성공, 충돌·head 불일치 거부, target 옮기기 실패 시 브랜치를 지우지 않음
   - 산출물 0개·2개·확장자 밖, 업로드 재사용, 큰 파일 흘려 보내기(메모리 상한 확인)
   - 노트 claude 실패(사용량 실림), 부분 패치 claim 거부(병합 전), 토큰이 어디에도 나오지 않음
3. **격리 끝-끝**(이 PC). 실제 GitLab 시험용 프로젝트·실제 원격 도커 서버·실제 claude를 쓰므로 아래 조건을 지킨다.
   - 지금까지의 격리 조건을 그대로 지킨다: 임시 PostgreSQL, 빈 환경에 데이터소스 명시, Flyway `Database:` 줄 확인, 임시 홈, 정리 잡 끔, 큰 작업 번호(9백만대), `REPOS_DIR`·`WORKTREE_ROOT`·`DEAD_LETTER_DIR` 임시, 공개 접근·DNS 명시적으로 끔, 라이브와 다른 워커 키.
   - **볼트는 임시 폴더**로 준다(라이브 볼트에 시험 노트를 쓰지 않는다).
   - **GitLab 토큰은 라이브 값을 쓰되 시험용 프로젝트에만 쓴다.** 하네스가 다른 프로젝트 경로의 작업을 만들지 않고, Rust 워커 쪽에서도 시험 실행 동안 허용 프로젝트를 하나로 제한하는 방법을 빌더가 마련한다(예: 시험 전용 설정 — 운영에는 영향 없음).
   - 첫 단계로 Rust가 GitLab API를 한 번 부른다(§3 TLS).
   - 경우:
     - Rust 배포 → 종료로 이어지는 한 줄(산출물 이미지가 실제로 있는 상태)
     - 병합 종료(의존 MR target 옮기기 포함), 브랜치 유지 종료, draft MR
     - 충돌 MR 거부와 재시도, 이미 병합된 MR
   - 끝나면 시험 컨테이너·이미지·worktree를 지우고, 라이브 컨테이너 목록과 라이브 DB(시험 작업 번호의 흔적 0)가 그대로인지 확인한다.
4. **라이브 전환**(병합 뒤, §전환 방식의 조건과 사용자 승인): 첫 실제 종료 몇 건을 지켜본다 — 병합 커밋, 노트 파일과 진행상황 줄, 산출물, 브랜치 삭제.

### 13. 측정과 다음 판단

`docs/rust-pilot/worker-close-results.md`에 적는다:
- Rust가 처리한 종료 건수와 성공·실패(Java 처리분과 나란히), 걸린 시간
- 코드·시험 줄 수와 같은 범위 Java 줄 수
- 이 기간에 Java 종료 코드가 바뀌어 계약 시험이 잡아 준 횟수
- 빌드·의존성에서 겪은 일

다음 조각(주기 작업)으로 가는 조건: Rust 처리 종료 10건 이상에서 Rust 탓 실패 0, 격리 끝-끝 전 항목 통과, 양쪽 CI 통과. 안 되면 원인과 함께 보고하고 멈춘다.

## 사용자에게 승인받을 것 (실행 때 각각)

1. **시험용 GitLab 프로젝트**: 누가 어떻게 만들지(사용자가 만들거나, 허락하면 토큰으로). 이름은 고객과 무관한 값, 비공개, 끝난 뒤 남길지 지울지.
2. **격리 끝-끝에서 라이브와 같은 원격 도커 서버를 쓰는 것**(산출물 이미지) — 2단계와 같은 조건으로.
3. **격리 끝-끝의 실제 claude 호출**(노트 생성·폴더 고르기, 몇 번).
4. 푸시·PR·병합, 그리고 라이브 전환 — 각각.

## 빌더에게 맡기는 것

모듈 나누기, 가짜 GitLab·가짜 `gh`의 만드는 방식, 큰 파일 업로드 방식(흘려 보내기만 지키면 됨), 계약 시험의 Java 쪽 구현 세부, 시험 중 허용 프로젝트 제한의 방식, 작업 순서.

## 후속으로 남기는 것

- **부분 패치**: Java 워커를 내리기 전에 옮길지 기능을 없앨지 정한다.
- 다음 조각: 주기 작업(상태 대조, 도커·DNS 정리, worktree·레포 캐시 정리, 사용량 수집).
- Rust 워커가 죽었을 때 대기가 쌓이는 것을 알리는 장치(2단계부터의 후속).
- `Worker RS (cargo test)`를 필수 체크로 올릴지(사용자 결정).
