# 직접 작업 기록 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 사용자가 자기 PC의 Claude Code에서 직접 한 인터뷰·디자인·구현이 작업 탭에 카드로 자동으로 나타나고, 코드가 기준 브랜치에 들어가면 스스로 작업종료가 된다.

**Architecture:** PC에는 Claude Code 플러그인(훅 + MCP 도구, 의존성 없는 Node)이 "지금 상태"만 보낸다. API는 별도 보안 체인으로 받아 순수 규칙 엔진(`CardRules`·`CompletionRule`)으로 카드를 정하고, 전용 스레드 하나가 GitLab을 GET으로만 조회해 완료를 판정한다. 카드는 `record_only=true`인 `com.task` 행이라 기존 목록·상세·종료 화면을 그대로 쓴다.

**Tech Stack:** Java 21·Spring Boot·JPA·Flyway(V56)·Testcontainers, Nuxt 3·Quasar·vitest, Node(CommonJS, `node --test`, 외부 패키지 없음), Claude Code 플러그인(hooks·`.mcp.json`·skill).

**Spec:** `docs/superpowers/specs/2026-12-26-direct-work-record-design.md` — 이 계획과 설계가 어긋나면 설계가 이긴다. 이 계획을 쓰면서 확인된 사실로 고친 곳은 설계 §12에 모아 두었다.

## Global Constraints

- 모든 새 기능은 `WORK_RECORD_ENABLED`(기본 `false`) 뒤에 있다. 꺼져 있으면 수신 404, 완료 판정 안 함, 이미 만든 카드는 그대로 보인다.
- 워커가 직접 작업 카드를 가져가지 않는다. 기존 작업의 상태·브랜치·커밋 칸·이력을 바꾸지 않는다. 사용자의 브랜치를 올리거나 지우지 않는다. 끝나지 않은 일을 끝났다고 보이지 않는다.
- PC 밖으로 나가는 값은 설계 §5.6 표의 것뿐이다. 질문·답변·파일 내용·파일 이름·경로·명령·도구 결과·원격 주소·환경변수는 보내지 않는다.
- 훅은 Claude Code를 느리게 하거나 막지 않는다: 종료 코드는 언제나 0, 표준 출력은 언제나 빈 글, `Interrupt` 말고는 모두 `async`.
- 시간·개수(코드에서는 상수 한 곳, API `WorkRecordLimits` / 플러그인 `lib/limits.js`): 조용한 시간 60분 · 빈 카드 14일 · 판정 주기 1분 · 같은 카드 재확인 5분 · 한 번에 10장 · 낡은 활동 12시간 · "작업 중" 표시 30분 · 본문 64KB · 한 번에 20건 · 토큰당 분당 60번 · 하루 새 카드 30장 · 제목 200자 · 설명 300자(코드포인트) · git 명령 3초 · 연속 수정 때 git 확인 60초에 한 번 · 전송 5초 · 미전송 30일 뒤 버림 · 다시 볼 줄 14일 안 10개 · 함께 볼 거쳐 간 브랜치 10개 · 모르는 레포 하루 멈춤 · 훅 전체 20초 · `Interrupt` 훅 1초.
- "늦은"은 언제나 "보다 뒤"(같은 시각은 늦지 않음)다.
- 새 빈·설정·컨트롤러는 모두 `@Profile("api")`. `SecurityConfig` 생성자는 바꾸지 않는다(그 클래스를 쓰는 `@WebMvcTest` 여섯 개가 깨진다). `TaskService`·`WorkerService` 생성자도 바꾸지 않는다(시험 수십 곳) — 새 협력 객체는 `@Autowired` setter로 넣는다.
- 마이그레이션은 `V56__direct_work_record.sql`. 병합 직전에 `origin/main`의 가장 큰 번호를 다시 본다. `ddl-auto: validate`라 엔티티와 칸 타입이 같아야 한다.
- Java 시험: `./gradlew test --tests '*이름' --no-daemon`. `gradlew --stop` 금지. 라이브 체크아웃에서 빌드·시험하지 않는다.
- **`RUN_TESTCONTAINERS`가 없으면 Testcontainers 시험은 건너뛰고 초록으로 보인다. 건너뜀은 통과가 아니다.** 이름이 `*IntegrationTest`·`*MigrationTest`인 새 시험은 CI `Backend` 잡에서 확인하거나, 아래 "DB 시험을 이 PC에서 돌리기"로 확인하고 보고서에 어느 쪽인지 적는다.
- 프론트: 작은따옴표, 세미콜론 없음, 2칸, 끝 쉼표. 폭 분기는 `$q.screen.lt.md` 하나. 인증 분기는 `useHydrationSafeAuth()`. 확인창은 `confirmDialog($q)`. `q-dialog` 안 루트는 `<div>`. Quasar 반응형 헬퍼 이름(`xs sm md lg xl gt-* lt-* *-hide`)을 클래스로 쓰지 않는다. 새 `any` 경고를 만들지 않는다.
- 저장소가 공개다. 커밋·문서·시험에 고객사·사이트 이름, 사내 주소, 사용자 이름이 든 경로, 토큰을 넣지 않는다. 예시 호스트는 `git.example.com`, IP는 `192.0.2.x`.
- push·PR·라이브 반영·플러그인 설치·다른 PC 작업은 각각 사용자 승인 뒤에만 한다. 커밋 제목은 한국어, 끝줄은 `Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>`.

**DB 시험을 이 PC에서 돌리기:** 소스 폴더를 임시 폴더로 복사한 뒤 사본에서만 `TestcontainersConfig`가 버리는 PostgreSQL(`PG_BIN`의 `initdb`/`pg_ctl`, 포트 55432, trust)을 보게 고치고, `src/test/resources/init-test-schema.sql`을 먼저 넣고, `user.home`을 임시 폴더로 돌린 다음 `RUN_TESTCONTAINERS=true`로 돌린다. 고친 설정은 커밋하지 않는다. 이 방법에서는 첨부 절대 경로 시험 두 개(`QuestionApiIntegrationTest`·`TaskAttachmentApiIntegrationTest`에 하나씩)가 `main`에서도 실패한다.

## Review Focus

설계가 직접 말하지 않지만 쓰는 사람이 부딪힐 만한 것. 줄마다 담당 작업의 시험이 있다.

1. 폴더 이름에 한글·공백이 있거나 260자 가까운 경로 — 카드가 정상으로 나온다(Task 14 `한글과 공백이 든 폴더`).
2. detached HEAD, 커밋이 하나도 없는 레포, git이 아닌 폴더, 다른 git 버전의 낯선 reflog 문구 — 그 줄만 세지 않고 훅은 0으로 끝난다(Task 14 `모르는 reflog 줄`·`커밋 없는 레포`).
3. 두 PC나 두 훅이 같은 순간에 보내거나, 보내는 중에 사람이 다시 열기·삭제를 누름 — 카드가 한 장이고 500이 없다(Task 8 `ConcurrentIngestIntegrationTest`).
4. 전원이 끊겨 PC 상태 파일이 반쯤 써짐, 훅 여러 개가 동시에 씀 — 새로 시작하되 다음 신호부터 정상이고 순번이 거꾸로 가지 않는다(Task 15 `깨진 상태 파일`·`동시에 쓰는 훅 20개`).
5. GitLab이 머리만 보내고 본문에서 멈추거나 429를 준다 — 판정 스레드가 15초 안에 풀리고 카드는 그대로다(Task 9 `본문이_멈추면_시간_안에_돌아온다`).

## File Structure

J = `src/main/java/com/hamonsoft/netismaker`, T = `src/test/java/com/hamonsoft/netismaker`, W = `J/workrecord`, P = `claude-plugin/symphony-record`, F = `frontend`.

| 파일 | 맡는 일 | Task |
|---|---|---|
| `docs/superpowers/plans/2026-12-26-direct-work-record-trial.md` | 설계 §8 시험 결과와 그에 따른 결정 | 1 |
| `src/main/resources/db/migration/V56__direct_work_record.sql` | 칸·제약·표 4개·`task_queue_stats` 뷰 | 2 |
| `J/entity/WorkRecord.java`·`WorkRecordLine.java`·`WorkRecordSession.java`·`WorkRecordDevice.java`, `J/repository/` 같은 이름 | 표와 1:1 | 2 |
| `J/entity/Task.java`, `J/repository/TaskRepository.java` | `recordOnly`, 직접 작업 만들기, 제외 조건, 삭제 포함 잠금 조회 | 2·3 |
| `W/DirectWork.java` | 직접 작업이면 409 — 기존 서비스가 부르는 함수 하나 | 3 |
| `W/WorkRecordProperties.java`·`WorkRecordLimits.java`·`WorkRecordConfig.java` | 스위치, 상수, 등록 | 4 |
| `W/WorkRecordSecurityConfig.java`·`WorkRecordTokenFilter.java`·`DevicePrincipal.java`·`IngestRateLimiter.java` | 수신 전용 보안 체인 | 4 |
| `W/WorkRecordDeviceService.java`, `J/controller/WorkRecordDeviceController.java` | 토큰 발급·목록·폐기 | 4 |
| `P/contract/*.json` | Node와 Java가 함께 읽는 예시 | 5 |
| `W/wire/*.java`, `W/RepoKeys.java`, `W/WorkRecordMasker.java` | 받은 글 → 검증된 값, 레포 찾기, 가리기 | 5 |
| `W/Card.java`·`CardLine.java`·`LineKey.java`·`SessionState.java`·`CardRepo.java`·`CardStore.java`·`CardRules.java`·`BranchTasks.java` | 카드 규칙(설계 §5.3·§5.4), 저장 방식과 무관 | 6 |
| `W/CompletionRule.java`·`LandingState.java`·`CardActions.java` | 끝남 판정(§5.5)과 사람의 동작, 저장 방식과 무관 | 7 |
| `T/workrecord/DayFlowSuite.java`·`InMemoryCardStore.java`·`FakePc.java`, `src/test/resources/workrecord/day-flows.txt`·`day-flows-more.txt` | 하루 흐름 61개와 덤 39개 | 7 |
| `W/JpaCardStore.java`·`WorkRecordLocks.java`·`WorkRecordRemoval.java`·`DefaultBranches.java`·`SnapshotIngestService.java`, `J/controller/WorkRecordIngestController.java` | 저장·잠금·수신 | 8 |
| `W/LandingChecker.java`·`WorkRecordCompletionService.java`·`WorkRecordCompletionJob.java`, `J/service/GitLabProjectClient.java` | GitLab 조회와 완료 처리 | 9 |
| `W/WorkRecordActionService.java`·`WorkRecordViewLoader.java`, `J/dto/WorkRecordView.java`, `J/controller/WorkRecordTaskController.java` | 사람의 동작 4개, 화면용 묶음 | 10 |
| `F/composables/workRecord.ts`, `F/components/tasks/WorkRecordLine.vue`, 카드·목록·시트 | 카드 화면 | 11 |
| `F/components/tasks/WorkRecordCard.vue`, `F/composables/useWorkRecordActions.ts`, `F/pages/tasks/[id].vue`·`TaskDetailMobile.vue`·`F/pages/closed.vue` | 상세·종료 화면 | 12 |
| `F/pages/admin/work-record-devices.vue` | 관리 화면 "기록 연결" | 13 |
| `P/package.json`, `P/lib/{limits,git,commits,repo,mask}.js`, `.github/workflows/ci.yml` | git 조회·커밋 세기·CI 잡 | 14 |
| `P/lib/{store,track,plans,snapshot,send}.js`, `P/scripts/hook.js`, `P/hooks/hooks.json` | 상태 보관·신호 만들기·전송 | 15 |
| `P/mcp/server.js`, `P/.mcp.json`, `P/skills/check/SKILL.md`, `P/.claude-plugin/plugin.json`, `.claude-plugin/marketplace.json`, `P/README.md` | 도구 2개, 설치 | 16 |
| `CLAUDE.md`, `README.md`, `F/scripts/hydration-smoke.mjs` | 문서·전체 확인 | 17 |

순서: Task 1의 "혼자 할 수 있는 줄"은 먼저 한다. "사용자와 함께 할 줄"은 Task 14 전까지만 끝나면 된다 — Task 2~13은 그 결과에 기대지 않는다. 다만 B9의 다른 PC 부분과 B10은 그 PC에 설치할 때 확인한다(Task 17 Step 7 ⑥).

---

### Task 1: 먼저 시험하기 (설계 §8)

**Files:**
- Create: `docs/superpowers/plans/2026-12-26-direct-work-record-trial.md`
- 시험용 플러그인은 저장소 밖 임시 폴더에 만들고 커밋하지 않는다.

**Interfaces:**
- Produces: 결과 문서의 표 — 줄마다 `되는가 / 확인한 방법 / 안 되면 바뀌는 곳`. Task 9·14·15·16이 이 표를 읽는다.

시험용 플러그인은 훅이 받은 JSON에서 `hook_event_name`·`tool_name`·`tool_input.skill`·`command_name`·`agent_id` 유무·`cwd`와 `file_path`의 `.claude/worktrees/` 뒤 두 단계만 뽑아 임시 파일에 적는다. 프롬프트·파일 내용은 적지 않는다.

**혼자 할 수 있는 줄**

| # | 확인할 것 | 안 되면 |
|---|---|---|
| A1 | 공개 프론트 주소로 `POST /api/work-records/ingest/v1/snapshots`(가짜 Bearer)를 보내면 API가 준 401이 오는가(프록시·CDN이 막거나 바꾸지 않는가) | 멈추고 사용자와 전송 길을 다시 정한다 |
| A2 | 이미 병합되고 원격 브랜치가 지워진 MR의 마지막 커밋(`sha`)으로 `repository/merge_base`가 답하는가(GET만, 토큰 출력 금지) | Task 9 Step 5에서 `merge_requests/{iid}/commits`에 그 커밋이 있는지로 바꾼다 |
| A3 | `claude plugin validate`가 Task 16의 매니페스트 모양을 받아들이는가 | Task 16의 JSON을 고친다 |

**사용자와 함께 할 줄** — 시작 전에 멈추고 묻는다(사용자 범위 플러그인 설치는 이 worktree 밖의 변경). 끝나면 `claude plugin uninstall`로 지운다.

| # | 확인할 것 | 안 되면 |
|---|---|---|
| B1 | Windows 데스크톱 앱에서 `"command":"node"`+`args`+`async` 훅이 도는가 | Task 16 `hooks.json`의 `command`를 설정값(node 절대 경로)으로, 그래도 안 되면 멈추고 사용자에게 알린다 |
| B2 | Claude가 부른 스킬은 `PostToolUse(Skill)`, 사람이 친 `/superpowers:brainstorming`은 `UserPromptExpansion`으로 오는가 | 오지 않는 쪽은 `UserPromptSubmit`에서 첫 낱말이 `/superpowers:`인지만 본다(저장·전송 안 함) |
| B3 | 이 레포에서 세션·워커를 열 때 루트 `.claude-plugin/marketplace.json` 때문에 플러그인이 저절로 붙지 않는가 | 파일을 `claude-plugin/` 안으로 옮기고 README의 등록 명령을 바꾼다 |
| B4 | 비밀 설정값이 async 훅까지 오고, 데스크톱 앱이나 `claude plugin configure`로 넣을 수 있는가 | 플러그인 자료 폴더의 파일에서 읽는다(README에 만드는 법) |
| B5 | 기록 도구의 권한 물음이 레포마다 한 번을 넘지 않는가 | 사용자에게 묻고, 원치 않으면 Task 16에서 `report_work`를 뺀다 |
| B6 | 워커·인터뷰 서비스가 띄운 claude에서 신호가 0건인가(`CLAUDE_CODE_ENTRYPOINT`가 `sdk-`로 시작하는가) | 두 서비스의 claude 자식 env에 `SYMPHONY_RECORD_OFF=1`을 넣고 훅이 그것을 본다 |
| B7 | 서브에이전트가 만든 임시 worktree를 `agent_id`와 폴더·브랜치 이름으로 알아볼 수 있는가(실제 이름을 적는다) | 알려진 한계로 README에 적는다 |
| B8 | `ExitPlanMode`를 matcher에 넣으면 `/plan`의 동작이 달라지는가 | matcher에서 뺀다 — 계획 모드 승인은 카드를 만들지 않고 첫 수정이 만든다 |
| B9 | `Stop`이 끊김·오류 때 안 오고 `Interrupt`·`StopFailure`가 오는가. 다른 PC의 CLI 버전이 모르는 훅 이름 때문에 플러그인 전체를 거부하지 않는가 | 거부하면 README에 최소 CLI 버전을 적고 `check`가 알려 준다 |
| B10 | 다른 PC에도 `.superpowers/sdd/<계획>/progress.md`가 생기는가 | 진행 수는 도구 보고만 쓴다 |

- [ ] **Step 1:** 결과 문서를 두 표와 빈 결과 칸으로 만든다.
- [ ] **Step 2:** A1~A3를 돌리고 결과를 적는다. A1이 실패하면 여기서 멈추고 사용자에게 알린다.
- [ ] **Step 3:** 커밋 `docs: 직접 작업 기록 사전 시험 결과(혼자 확인한 것)`
- [ ] **Step 4:** (Task 14 전) 사용자에게 시험용 플러그인 설치를 묻고, 승인을 받으면 B1~B8과 B9의 이 PC 부분을 함께 확인해 적은 뒤 지운다. B9의 다른 PC 부분과 B10 칸에는 `설치할 때 확인`이라고 적는다.
- [ ] **Step 5:** 커밋 `docs: 직접 작업 기록 사전 시험 결과(앱에서 확인한 것)`

---

### Task 2: V56과 엔티티

**Files:**
- Create: `src/main/resources/db/migration/V56__direct_work_record.sql`, `J/entity/WorkRecord.java`·`WorkRecordLine.java`·`WorkRecordSession.java`·`WorkRecordDevice.java`·`WorkActivity.java`·`TitleSource.java`·`RemovedReason.java`·`MrState.java`, `J/repository/WorkRecordRepository.java`·`WorkRecordLineRepository.java`·`WorkRecordSessionRepository.java`·`WorkRecordDeviceRepository.java`
- Modify: `J/entity/Task.java`(칸 + 만들기 함수), `J/repository/TaskRepository.java`(삭제 포함 잠금 조회)
- Test: `T/migration/DirectWorkRecordMigrationTest.java`, `T/entity/TaskDirectWorkTest.java`

**Interfaces:**
- Produces:
  - `Task.createDirectWork(RepoCatalogEntry repo, String defaultBranch, String title, String description, String requesterId, TaskStatus status, OffsetDateTime now)` → 저장 전 상태가 이미 `status`이고 `recordOnly=true`, `maxRetry=0`
  - `Task.isRecordOnly()`, `Task.editDirectWork(String title, String description)`(null = 유지, 직접 작업이 아니면 `IllegalStateException`)
  - `TaskRepository.findByIdForUpdate(Long id)` — 삭제된 행도 준다(기존 `findActiveByIdForUpdate`는 그대로)
  - `WorkActivity {WORKING, ASKING, IDLE}`, `TitleSource {FALLBACK, COMMIT, DOC, MR, TOOL, HUMAN}`(뒤가 우선), `RemovedReason {USER, MERGED, EXPIRED}`, `MrState {OPEN, MERGED, CLOSED}`

V56의 이름과 뜻(타입은 이대로):

```sql
ALTER TABLE com.task ADD COLUMN record_only BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE com.task ADD CONSTRAINT ck_task_record_only CHECK (NOT record_only OR (
  status IN ('인터뷰중','디자인중','구현중','PR생성','작업종료')
  AND worker_id IS NULL AND claimed_at IS NULL AND pr_url IS NULL AND pr_number IS NULL
  AND head_branch IS NULL AND head_sha IS NULL AND active_fix_request_id IS NULL
  AND task_type IS DISTINCT FROM 'DB_WORK'
  AND (status <> '작업종료' OR closed_at IS NOT NULL)));
CREATE TABLE com.work_record_device (
  id BIGSERIAL PRIMARY KEY, user_id VARCHAR(20) NOT NULL REFERENCES com."user"(user_id),
  pc_name VARCHAR(100) NOT NULL, token_hash VARCHAR(64) NOT NULL UNIQUE, plugin_version VARCHAR(40),
  last_signal_at TIMESTAMPTZ, last_reject_reason VARCHAR(40), last_reject_at TIMESTAMPTZ,
  revoked_at TIMESTAMPTZ, created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  CONSTRAINT uq_work_record_device_pc UNIQUE (user_id, pc_name));
CREATE TABLE com.work_record (                       -- 카드 한 장(직접 작업)에 한 줄
  task_id BIGINT PRIMARY KEY REFERENCES com.task(id) ON DELETE CASCADE,
  user_id VARCHAR(20) NOT NULL, repo_catalog_id BIGINT REFERENCES com.repo_catalog(id) ON DELETE SET NULL,
  card_key VARCHAR(300), base_at TIMESTAMPTZ, signal_at TIMESTAMPTZ,   -- signal_at = 이 카드를 만든 새 일 신호
  title_source VARCHAR(10) NOT NULL, plan_written_at TIMESTAMPTZ, designed BOOLEAN NOT NULL DEFAULT false,
  stage_pinned BOOLEAN NOT NULL DEFAULT false, hand_adjusted BOOLEAN NOT NULL DEFAULT false,
  mr_iid INT, mr_url VARCHAR(500), mr_state VARCHAR(10), mr_target VARCHAR(255),
  continued_from_task_id BIGINT, merged_into_task_id BIGINT, removed_reason VARCHAR(10),
  last_signal_at TIMESTAMPTZ NOT NULL DEFAULT now(),   -- Card.lastSignalAt: 이 카드에 마지막으로 온 신호(서버 시각). 빈 카드 14일 판정과 화면의 나이
  last_checked_at TIMESTAMPTZ, check_error VARCHAR(40), created_at TIMESTAMPTZ NOT NULL DEFAULT now());
CREATE UNIQUE INDEX uq_work_record_open_key ON com.work_record (user_id, repo_catalog_id, card_key)
  WHERE card_key IS NOT NULL;                        -- 끝나거나 지워지거나 넘기면 card_key를 비운다
CREATE TABLE com.work_record_line (
  id BIGSERIAL PRIMARY KEY, task_id BIGINT NOT NULL REFERENCES com.task(id) ON DELETE CASCADE,
  device_id BIGINT NOT NULL REFERENCES com.work_record_device(id), checkout_id VARCHAR(64) NOT NULL,
  branch VARCHAR(255) NOT NULL, seq BIGINT NOT NULL, base_at TIMESTAMPTZ, steps_base_at TIMESTAMPTZ,
  session_id VARCHAR(64), edited_at TIMESTAMPTZ, dirty BOOLEAN NOT NULL DEFAULT false,
  own_sha VARCHAR(40), own_at TIMESTAMPTZ, own_title VARCHAR(400),
  steps_done INT, steps_total INT, steps_at TIMESTAMPTZ, landed_at TIMESTAMPTZ, landed_branch VARCHAR(255),
  CONSTRAINT uq_work_record_line UNIQUE (task_id, device_id, checkout_id, branch));
CREATE TABLE com.work_record_session (
  id BIGSERIAL PRIMARY KEY, device_id BIGINT NOT NULL REFERENCES com.work_record_device(id),
  session_id VARCHAR(64) NOT NULL, task_id BIGINT REFERENCES com.task(id) ON DELETE SET NULL,
  seq BIGINT NOT NULL, activity VARCHAR(10), activity_at TIMESTAMPTZ,
  handled JSONB NOT NULL DEFAULT '{}',               -- 신호 종류 → 마지막으로 처리한 시각(epoch ms)
  removed_at TIMESTAMPTZ, removed_catalog_id BIGINT, removed_lifted_at TIMESTAMPTZ, -- 사람이 이 세션의 카드를 지운 시각·레포, 그 뒤 새 일 신호 시각
  removed_task_id BIGINT REFERENCES com.task(id) ON DELETE SET NULL,                 -- 그 지운 카드. 그 뒤 카드로 만들지 않은 수정·커밋을 여기에 적어 둔다
  CONSTRAINT uq_work_record_session UNIQUE (device_id, session_id));
```

뷰 `com.task_queue_stats`는 V18의 정의를 그대로 옮기고 마지막 줄만 `FROM com.task WHERE NOT record_only`로 바꾼다(23칸, 순서 유지 — `QueueStatsRepository`가 위치로 읽는다). `task_id`를 가리키는 줄·세션의 `task_id`는 평범한 작업일 수도 있다(심포니 작업 브랜치).

- [ ] **Step 1:** `TaskDirectWorkTest`를 쓴다: 만든 행의 `status==INTERVIEWING`, `recordOnly==true`, `workerId==null`, `githubRepo==repo.ownerRepo`, `githubBranch==기준 브랜치`, `createdAt==updatedAt==now`; `CLOSED`로 만들면 `closedAt==now`; 보통 작업에 `editDirectWork`를 부르면 `IllegalStateException`.
- [ ] **Step 2:** `./gradlew test --tests '*TaskDirectWorkTest' --no-daemon` → 컴파일 실패(메서드 없음).
- [ ] **Step 3:** V56, 엔티티 4개(`TaskDbMcpToken` 모양: `@Getter`, protected 생성자, 연관관계 없음), 저장소, `Task` 칸과 함수를 만든다. IDENTITY라 저장 즉시 INSERT되므로 상태를 먼저 정한다.
- [ ] **Step 4:** 같은 명령 → PASS.
- [ ] **Step 5:** `DirectWorkRecordMigrationTest`(Testcontainers)를 쓴다. `ck_task_record_only` 위반 여섯 가지(다른 상태 `작업대기`, `worker_id`, `pr_url`, `head_sha`, `DB_WORK`, `closed_at` 없는 작업종료)가 `DataIntegrityViolationException`이고 메시지에 제약 이름이 있다; `task_type`이 NULL인 직접 작업은 들어간다; 같은 (사용자, 레포, 열쇠) 열린 카드 둘은 `uq_work_record_open_key`로 막히고 열쇠가 NULL이면 둘 다 들어간다; `DELETE FROM com.task`가 딸린 줄까지 지운다; 구현중 직접 작업을 넣어도 `task_queue_stats.implementing`이 늘지 않는다; 기존 행은 `record_only=false`다.
- [ ] **Step 6:** DB 시험 방법으로 돌려 PASS. 애플리케이션 컨텍스트가 뜨는 것(`validate`)도 이때 확인된다.
- [ ] **Step 7:** 커밋 `feat: 직접 작업 기록 표와 엔티티(V56)`

---

### Task 3: 기존 기능이 직접 작업을 건드리지 않게

**Files:**
- Create: `W/DirectWork.java`
- Modify: `J/repository/TaskRepository.java:26,135,152,441`, `J/service/TaskService.java`(deploy 941, approve 635, retry 798, retryImplementation 844, redeploy, undeploy, approveDesign, rejectDesign), `J/service/WorkerService.java:491`(`recordResult` 맨 앞), `J/service/TaskCloseService.java`(lockOwned 320, approve 121, reject 163, retry 171, cancel 186, syncBase 212, skipArtifact 255, skipPatch 277), `J/service/TaskFixService.java`(lockOwned 286, approve 108, reject 122, abort 158), `J/dto/TaskResponse.java:183`(`closeViewOf`)
- Test: `T/repository/TaskStatusQueryListTest.java`, `T/workrecord/DirectWorkGuardTest.java`, `T/workrecord/DirectWorkExclusionIntegrationTest.java`

**Interfaces:**
- Produces: `static void DirectWork.reject(Task t)` — `recordOnly`면 `TaskException.conflict("직접 작업 기록에는 쓸 수 없는 기능입니다")`

`TaskRepository`에서 상태를 보는 조회 전부와 정한 것:

| 조회 | 직접 작업 | 이유 |
|---|---|---|
| `countActiveByRequester`, `findActiveByBaseBranch`, `findOpenByRepo`, `findWorktreeActive` | **뺀다**(`AND t.recordOnly = false`) | 등록 한도·기준 브랜치 옮김·DB 쓰기 소유·worktree 보호가 사람의 카드에 끌려가지 않게 |
| `findByRequester`, `findAllActive`, `findClosed`, `countClosedByRepo` | 보인다 | 목록에 나와야 한다 |
| `findDeployTargets`, `findDeployReconcilable`, `findRecentlyDeployedWithEnv`, `findRecentlyDeployedWithInput` | 그대로 | 배포 상태·배포 자료가 있어야 걸린다 — CHECK가 막는다 |
| `findClaimableForUpdateSkipLocked`, `findClaimableAmong` | 그대로 | 대기 상태가 될 수 없다 |
| `findInFlightClaimedForUpdateSkipLocked`, `findInFlightClaimedByWorkerForUpdate` | 그대로 | `worker_id`가 언제나 비어 있다 — 오래된 작업 회수(`StaleTaskRecoveryJob`)와 워커 기동 정리가 잡지 않는다 |

- [ ] **Step 1:** `TaskStatusQueryListTest`(리플렉션, `TaskRepositoryClaimableStatusesTest`와 같은 방식): `@Query` 글에 `status`가 든 메서드 이름 집합이 위 16개와 같다; 첫 줄 네 개의 글에 `recordOnly = false`가 있다; `@Query` 없는 추상 메서드가 없다; `src/main/java`에서 `TaskRepository.java` 밖에 `FROM Task `·`com.task `(뒤가 공백)를 쓰는 파일이 없다.
- [ ] **Step 2:** `DirectWorkGuardTest`(Mockito, 기존 서비스 시험의 만들기 방식): 위 Modify에 적은 메서드 하나하나에 직접 작업을 주면 409이고 저장소에 저장이 없다. `recordResult`는 이력·사용량도 적지 않는다. `TaskResponse`의 `close`는 작업종료인 직접 작업에서 null이다. `softDelete`는 409가 아니다.
- [ ] **Step 3:** 두 시험을 돌려 FAIL 확인.
- [ ] **Step 4:** 구현한다. `recordResult`의 검사는 늦은 보고 처리(496~511행)보다 앞에 둔다. CHECK 위반은 500이 되므로 서비스가 먼저 막아야 한다.
- [ ] **Step 5:** 두 시험 PASS, `./gradlew test --tests '*TaskServiceTest' --tests '*WorkerServiceTest' --tests '*TaskCloseServiceTest' --tests '*TaskFixServiceTest' --no-daemon` PASS.
- [ ] **Step 6:** `DirectWorkExclusionIntegrationTest`: 다섯 상태의 직접 작업을 넣고 — 워커 종류 여섯 가지(`TaskClaimClosePatchSupportIntegrationTest`의 `Kind`)로 claim하면 모두 빈손; `findWorktreeActive`·`countActiveByRequester`에 없음; 오래된 작업 회수 한 번과 `/worker/startup` 뒤에도 상태가 그대로이고 같이 넣은 보통 작업은 정상으로 회수됨; `GET /api/tasks`에는 보임.
- [ ] **Step 7:** 커밋 `feat: 직접 작업 기록을 워커·배포·종료 경로에서 제외`

---

### Task 4: PC 토큰과 수신 보안 체인

**Files:**
- Create: `W/WorkRecordProperties.java`·`WorkRecordLimits.java`·`WorkRecordConfig.java`·`WorkRecordSecurityConfig.java`·`WorkRecordTokenFilter.java`·`DevicePrincipal.java`·`IngestRateLimiter.java`·`WorkRecordDeviceService.java`, `J/controller/WorkRecordDeviceController.java`, `J/dto/WorkRecordDeviceDto.java`
- Modify: `src/main/resources/application.yml`(`app.close.patch` 옆에 `app.work-record.enabled: ${WORK_RECORD_ENABLED:false}`)
- Test: `T/workrecord/WorkRecordIngestSecurityTest.java`, `T/workrecord/IngestRateLimiterTest.java`, `T/workrecord/WorkRecordDeviceServiceTest.java`, `T/config/WorkRecordPropertiesTest.java`

**Interfaces:**
- Produces:
  - `record DevicePrincipal(long deviceId, String userId, String pcName)` — 수신 체인의 `Authentication.getPrincipal()`
  - `WorkRecordDeviceService.issue(String adminUserId, String pcName) → Issued(long id, String pcName, String token)`, `list()`, `revoke(long id)`, `Optional<DevicePrincipal> authenticate(String token)`, `noteSignal(long deviceId, String pluginVersion, OffsetDateTime at)`, `noteReject(long deviceId, String reason)`
  - `IngestRateLimiter.tryAcquire(long deviceId)`(생성자가 `Clock`을 받는다)
  - HTTP: `POST /api/admin/work-record-devices {pcName}` → 201 `{id, pcName, token}`(토큰은 이 응답에만) · `GET` → `[{id, userId, pcName, pluginVersion, lastSignalAt, lastRejectReason, lastRejectAt, revoked, createdAt}]` · `DELETE /{id}` → 204

정한 것: 토큰은 `swr_` + 32바이트 base64url(앞머리가 있어 가리기 규칙이 잡는다), 저장은 SHA-256만. 같은 관리자·같은 PC 이름으로 다시 발급하면 같은 행의 해시를 바꾸고 폐기를 푼다(카드의 PC가 이어진다). 사용자와 PC 이름은 언제나 토큰에서 얻고 본문에서 받지 않는다. `com."user"`에 행이 없으면 400 `이 계정은 기록을 연결할 수 없습니다(사용자 행 없음)`.

체인: `@Order(-1)`, `/api/work-records/ingest/**`, 상태 없음, 권한 `WORK_RECORD_INGEST`. 필터는 `new`로 만든다(`@Component`면 전역 등록된다). 순서는 스위치 꺼짐 404 → 토큰 401 → 한도 429. 401은 진입점을 명시해야 한다(기본은 403).

- [ ] **Step 1:** `WorkRecordIngestSecurityTest`(`UsageReportSecurityTest` 방식의 `@WebMvcTest` + 새 설정 `@Import`, 시험용 컨트롤러 하나)를 쓴다:
  - `꺼져_있으면_토큰이_맞아도_404`, `토큰이_없으면_401`, `틀린_토큰은_401`, `폐기한_토큰은_401`, `맞는_토큰은_200이고_주인은_토큰의_사용자`
  - `기기_토큰으로_다른_api는_401`(`/api/tasks`에 실제 `Authorization` 머리글, `jwtDecoder.decode`는 `BadJwtException`), `JWT로_수신_주소는_401`, `61번째_요청은_429`
  - 관리 API: 일반 사용자 403, 관리자 201
- [ ] **Step 2:** `IngestRateLimiterTest`(시계를 옮겨 60번 뒤 막히고 1분 뒤 풀림, 기기별로 따로)와 `WorkRecordDeviceServiceTest`(토큰 평문이 저장·목록에 없음, 재발급은 같은 id, 폐기 뒤 인증 실패, 사용자 행 없음 400, 빈 PC 이름·100자 초과 400), `WorkRecordPropertiesTest`(기본 false, `WORK_RECORD_ENABLED=true`로 켜짐)를 쓴다.
- [ ] **Step 3:** 돌려서 FAIL → 구현 → PASS. `ArtifactDownloadControllerTest`·`MeControllerTest`·`TaskAppLogControllerTest`·`TaskControllerSseResolverTest`·`UsageReportSecurityTest`·`UsageWorkerControllerClaudeCodeTest`도 그대로 PASS.
- [ ] **Step 4:** 커밋 `feat: 직접 작업 기록 PC 토큰과 수신 보안 체인`

---

### Task 5: 주고받는 모양, 레포 찾기, 비밀 가리기

**Files:**
- Create: `P/contract/snapshot-v1.json`·`repo-hash.json`·`secret-mask.json`·`outbox.json`, `W/wire/Snapshot.java`·`SnapshotParser.java`·`IngestReply.java`, `W/RepoKeys.java`, `W/WorkRecordMasker.java`
- Modify: `build.gradle:86-87` 옆(`inputs.dir('claude-plugin/symphony-record/contract')`), `.gitattributes`(`claude-plugin/** text eol=lf`, `.claude-plugin/** text eol=lf`)
- Test: `T/workrecord/SnapshotParserTest.java`·`RepoKeysTest.java`·`WorkRecordMaskerTest.java`

**Interfaces:**
- Produces:

```java
record Snapshot(int format, String plugin, List<Item> items, List<String> probe) {}   // probe = 기록하는 레포인지만 묻는 레포 표시(10개까지)
record Item(long seq, SessionSignal session, List<LineSignal> lines) {}
record SessionSignal(String id, String repo, WorkActivity activity, OffsetDateTime activityAt,
    OffsetDateTime interviewAt, OffsetDateTime planWrittenAt, OffsetDateTime planExecAt, OffsetDateTime designAt,
    OffsetDateTime planApprovedAt, OffsetDateTime reportAt, OffsetDateTime newJobAt,
    String docTitle, String reportTitle, String reportSummary) {}
record LineSignal(long seq, String repo, String checkout, String branch, String session, OffsetDateTime editedAt,
    boolean dirty, String ownSha, OffsetDateTime ownAt, String ownTitle, Integer stepsDone, Integer stepsTotal,
    OffsetDateTime stepsAt) {}
// SnapshotParser.parse(byte[] body) → Parsed(Snapshot snapshot, List<IngestReply.Result> badItems) | BadBody(String reason) 예외(→ 400)
record IngestReply(List<Result> results, List<String> unknownRepos) { record Result(long seq, Code code) {} }
enum Code { OK, BAD_ITEM, CARD_LIMIT, RETRY }
Optional<RepoCatalogEntry> RepoKeys.find(String hash)   // 켜진 GitLab 카탈로그만, 겹치면 가장 작은 id
static String RepoKeys.normalize(String url)            // null = 셀 수 없는 주소
static String WorkRecordMasker.clean(String text, int maxCodePoints)  // 가리고 → 공백 정리 → 자르기, 빈 글은 null
```

**받은 쪽·보낸 쪽 약속(계약 파일이 고정한다)**
- 시각은 epoch 밀리초. 형식 번호 1이 아니면 400. 모르는 칸은 무시한다.
- 한 `item` = 한 세션의 한 토막. **새 일 신호(`interviewAt`·`newJobAt`)나 계획 실행(`planExecAt`)이 오면 새 토막을 연다.** 그때 아직 못 보낸 앞 토막이 있으면 새 신호 직전의 줄 값을 거기에 먼저 적는다(없으면 앞 토막을 새로 만들지 않는다). 이때 본 줄 값은 어느 경우든 새 토막에도 싣는다 — 새 신호보다 이른 근거는 규칙 6-b가 앞 카드로 보낸다. 아직 못 보낸 토막 안에서는 줄마다 가장 새 값만 남긴다. 어떤 줄을 새로 보아 토막에 적으면, 그보다 뒤에 나갈 토막에 남은 같은 줄의 옛 값(작은 `seq`)은 지운다 — 보내는 순서로 늘어놓았을 때 한 줄의 `seq`는 작아지지 않는다.
- 토막은 **처음 만들어진 순서**로 보낸다. 줄마다 자기 `seq`가 있어, 다른 세션의 토막에 든 더 오래된 관찰은 API가 버린다(같은 PC의 순번은 모두 한 줄에서 나온다).
- `OK`·`BAD_ITEM`이면 PC가 그 토막을 지운다(보낸 뒤 바뀌었으면 남긴다). `CARD_LIMIT`·`RETRY`면 API가 거기서 멈추고 뒤 토막은 결과에 넣지 않는다 — 순서가 뜻을 가지기 때문이다. PC는 다음 신호 때 다시 보내고, 같은 토막이 처음 `RETRY`를 받은 지 하루가 지나도 `RETRY`면 버린다(횟수로 세지 않는다 — 신호가 잦으면 몇 분 만에 버리게 된다). 예외: `unknownRepos`에 든 레포의 세션 신호는 `OK`를 받아도 지우지 않고 들고 있는다(Task 15).
- 검증: 세션·기기 폴더 표시는 `[A-Za-z0-9._-]{1,64}`, 레포 표시는 16진수 64자, 커밋은 40자, 브랜치 1~255자, 줄은 토막당 20개까지, `0 ≤ stepsDone ≤ stepsTotal ≤ 999`. 어기면 그 토막만 `BAD_ITEM`.
- PC가 해시하는 원격은 `origin`, 없으면 하나뿐인 원격, 여럿이면 세지 않는다.

`repo-hash.json`은 `[{name, url, normalized, sha256}]`: https·`ssh://user@host:2222/…`·`user@host:group/repo.git`·대문자·끝 `/`·`.git` 없음·사용자와 비밀번호가 든 https가 모두 같은 `git.example.com/group/sub/repo`가 되고, 로컬 경로·`file://`·빈 글은 `normalized: null`.
`secret-mask.json`은 `[{name, text, max, expected}]`: `password=…`·`비밀번호: …`·`api_key=…`, `https://토큰@host`, `glpat-…`·`ghp_…`·`sk-ant-…`, `swr_…`, 비밀이 자르는 위치에 걸친 글(가린 뒤 자른다), 이모지가 200번째에 걸친 글(반쪽 글자 없음), 비밀이 없는 글(그대로).
`outbox.json`은 `[{name, events, expectedItems}]`: 부록 A의 51~57·59·65번 상황과 이어진 PC에서 온 새 일 신호(16-2번), 첫 수정을 보낸 뒤 끊긴 채 시작한 새 일(K44·K45)을 PC 쪽 사건으로 적고 나와야 할 토막의 순서·줄 값·`seq` 대소를 적는다. Task 7의 `FakePc`와 Task 15의 `store.test.js`가 같은 파일을 읽는다.

- [ ] **Step 1:** 계약 파일 네 개를 손으로 쓴다(해시 값은 `node -e`로 계산해 넣는다).
- [ ] **Step 2:** 세 시험을 쓴다. `RepoKeysTest`에는 `깃허브_카탈로그는_찾지_않는다`(닫을 수 없는 카드가 생긴다), `꺼진_행은_찾지_않는다`, `겹치면_작은_id`가 있다. `SnapshotParserTest`는 계약 파일의 맞는 예·틀린 예 전부와 `21개째_토막은_400`.
- [ ] **Step 3:** FAIL → 구현 → PASS. 가리기는 `SecretMasks.maskUrlAndTokens` 뒤에 이 기능의 무늬를 더한다. `SecretMasks.BARE_TOKENS`는 늘리지 않는다(Rust와 계약으로 묶여 있다). 레포 찾기는 `RepoUrlParser.parse(...)`의 `canonicalUrl`에서 호스트를 얻는다(`host()`는 종류 이름이다).
- [ ] **Step 4:** 커밋 `feat: 직접 작업 기록 전송 형식과 공용 계약 파일`

---

### Task 6: 카드 규칙

**Files:**
- Create: `W/Card.java`, `W/CardLine.java`, `W/LineKey.java`, `W/SessionState.java`, `W/CardRepo.java`, `W/CardStore.java`, `W/CardRules.java`, `W/BranchTasks.java`
- Test: `T/workrecord/InMemoryCardStore.java`, `T/workrecord/CardRulesTest.java`, `T/workrecord/BranchTasksTest.java`

**Interfaces:**
- Consumes: Task 2의 enum, Task 5의 `Item`·`SessionSignal`·`LineSignal`·`WorkRecordMasker`
- Produces (모두 스프링·JPA를 모르는 자바 객체):

```java
record CardRepo(long catalogId, String alias, String ownerRepo, String gitUrl, String defaultBranch) {}
record LineKey(long deviceId, String checkoutId, String branch) {}
final class CardLine { LineKey key; long seq; String sessionId; OffsetDateTime editedAt; boolean dirty;
    String ownSha; OffsetDateTime ownAt; String ownTitle; Integer stepsDone, stepsTotal; OffsetDateTime stepsAt;
    OffsetDateTime baseAt, stepsBaseAt, landedAt; String landedBranch; OffsetDateTime evidenceAt(); }
final class Card { Long taskId; String userId; CardRepo repo; String key; TaskStatus status; boolean removed;
    RemovedReason removedReason; Long mergedInto, continuedFrom; OffsetDateTime baseAt, signalAt, planWrittenAt, closedAt, lastSignalAt;
    boolean designed, stagePinned, handAdjusted; String title, description; TitleSource titleSource;
    Integer mrIid; String mrUrl, mrTarget; MrState mrState; Map<LineKey, CardLine> lines;
    boolean open(); boolean empty(); boolean released(); Optional<CardLine> ownLine(LineKey k); }
final class SessionState { long deviceId; String sessionId; Long taskId; long seq; WorkActivity activity;
    OffsetDateTime activityAt; Map<String, OffsetDateTime> handled; OffsetDateTime removedAt, removedLiftedAt; Long removedCatalogId, removedTaskId; }
interface CardStore {
    List<Card> openCards(String userId, long catalogId);                      // 직접 작업만, id 순
    Optional<Card> lastCardWithLine(String userId, long catalogId, LineKey k); // 끝난 것·지운 것 포함, 그 줄의 seq가 가장 큰 카드(같으면 큰 id)
    Optional<Card> find(long taskId);
    Card create(Card c, String reason);                                        // 이력 첫 줄까지
    void save(Card c, String reasonOrNull);                                    // 상태가 바뀌었거나 이유가 있으면 이력 한 줄
    SessionState session(long deviceId, String sessionId);                     // 없으면 빈 것
    void save(SessionState s);
    List<SessionState> sessionsOf(long taskId);
    Optional<LiveTask> symphonyTask(long taskId);                              // LiveTask(long id, String ownerRepo, String gitUrl, boolean alive)
    Optional<CardLine> linkedLine(long taskId, LineKey k);                     // 보통 작업에 이어 둔 줄
    void saveLinkedLine(long taskId, CardLine line);
    int createdSince(String userId, OffsetDateTime from);
}
CardRules(CardStore store, Function<String, Optional<CardRepo>> repoByHash, int dailyLimit)
CardRules.apply(String userId, long deviceId, Item item, OffsetDateTime now) → Outcome(Code code, Set<String> unknownRepos)
static OptionalLong BranchTasks.taskIdOf(String branch)   // 끝이 netismaker/task-<번호> 이거나 그 뒤가 '-'
```

**말의 뜻(설계 §5.3)** — `근거(l)` = max(수정 시각, 내 커밋 시각). `내 커밋이 있는 줄` = `ownAt`이 카드 `baseAt`과 줄 `baseAt` 둘보다 늦은 줄. `빈 카드` = 내 커밋이 있는 줄도 미커밋 수정이 있는 줄도 없는 카드. 단 사람이 손댄 카드(`handAdjusted`)는 줄이 하나도 없을 때만 빈 카드다. 판정은 `Card.empty()` 한 곳에 둔다. `열림` = 지우지 않았고 작업종료가 아님. `놓은 카드` = 열려 있는데 열쇠가 비었음. 열쇠: 세션 `s:<기기>:<세션>`, 기본 브랜치 `c:<기기>:<폴더>`, 그 밖 `b:<브랜치>`.

**순서와 판단** — 설계 §5.3을 61개 하루 흐름으로 돌려 보며 확정했다. 아래에서 벗어나면 부록 표의 흐름이 틀어진다.

```
세션 신호 (item.session)
 1 세션 행의 seq보다 큰 것만: activity, activityAt을 적는다. 붙은 카드의 lastSignalAt = now
   (카드를 만들 때, 세션을 붙일 때, 줄을 적을 때도 그 카드의 lastSignalAt = now)
 2 신호마다 handled에 적힌 시각보다 늦은 것만 새 신호다. 처리하면 handled를 올린다
   새 일 T = 늦은 쪽(interviewAt, newJobAt) / 약한 시작 = planWrittenAt, planApprovedAt, reportAt
   T가 새 신호: 같은 레포의 지운 기억이 있고 T <= removedAt 이면 무시. 아니면
      지운 기억이 있고(어느 레포든) T > removedAt 이고 removedLiftedAt이 비었으면 removedLiftedAt = T(처음 푼 때를 남긴다)
      붙은 카드가 (없음 | 안 열림 | 빈 카드 아님)이면 세션 열쇠의 빈 카드를 만든다(signalAt = T)
   약한 시작이 새 신호: 붙은 열린 카드도, 붙은 살아 있는 심포니 작업도, 같은 레포의 안 풀린 지운 기억도 없을 때만
      세션 열쇠의 빈 카드를 만든다. signalAt은 비운다(새 일이 아니라서 앞서 한 수정·커밋도 이 카드로 온다)
   세션 열쇠를 줄 때는(여기와 3) 같은 레포에서 그 열쇠를 가진 다른 열린 카드의 열쇠를 먼저 비운다(기록 "다음 일로 넘어감")
 3 planExecAt이 새 신호면: 같은 건의 planWrittenAt도 새것이고 planExecAt보다 늦지 않을 때 4의 계획 부분(planWrittenAt, 문서 제목)을 붙은 열린 카드에
      먼저 적는다(일어난 순서대로. 4에서 또 적지 않는다). 그다음 아래 가운데 하나라도 참이면 이어받지 않는다
        살아 있는 심포니 작업에 붙어 있음 | 붙은 카드가 (열린 카드이면서 비었지 않거나 planWrittenAt이 있음)
        같은 레포의 지운 기억이 있고 planExecAt <= removedAt
        같은 레포의 안 풀린 지운 기억이 있고 제 계획이 있음 = 이 건의 planWrittenAt이 새것이면 planWrittenAt <= planExecAt,
          새것이 아니면 removedAt < handled의 planWrittenAt <= planExecAt
      후보 = 나를 뺀 같은 레포의 열린 빈 카드, 세션 열쇠, planWrittenAt < planExecAt. 정확히 하나면
      내 빈 카드를 후보에 합치고(MERGED) 후보의 열쇠를 내 세션 열쇠로 바꿔 붙는다. 후보.signalAt = 늦은 쪽(후보.signalAt, planExecAt).
      지운 기억이 있고(어느 레포든) planExecAt > removedAt 이고 removedLiftedAt이 비었으면 removedLiftedAt = planExecAt
 4 붙은 열린 카드에 적는다: planWrittenAt, designAt이면 designed와 인터뷰중 → 디자인중(고정이 아니면),
      제목(함께 온 신호가 새것이고 TitleSource가 같거나 높을 때), 설명(새 보고의 reportSummary. 새 카드는 어느 길로 만들든 요약이 없으면 `직접 작업 기록입니다.`)
 세션 신호의 레포를 모르면(카탈로그에 없음) unknownRepos에 넣고 2~4를 건너뛰며 handled를 올리지 않는다
줄 (item.lines) — 모르는 레포의 줄은 unknownRepos에 넣고 건너뛴다. 저장된 같은 줄(작업에 이어 둔 줄 포함, 그 작업이 끝났어도)의 seq보다 작은 seq는 버린다
 5 앞 = lastCardWithLine. 아는 근거 = 앞의 그 줄 근거(없으면 처음). 앞이 열려 있으면 앞.baseAt과 비교해 늦은 쪽.
   BranchTasks.taskIdOf가 있으면 그 작업의 linkedLine 근거와도 비교해 늦은 쪽(작업이 끝났어도). 앞 줄의 stepsAt도 같다
   새 근거가 없는 줄을 먼저 모두: 앞이 열려 있고 놓지 않았으면 앞의 줄 값만 고친다.
   살아 있는 작업에 이어 둔 줄이 있으면 그 줄의 진행 수와 seq만 고친다(수정·커밋 시각은 그대로. 작업이 끝났으면 고치지 않는다)
 6 새 근거가 있는 줄을 근거가 오래된 것부터 하나씩. "그 세션" = 줄에 적힌 세션
   a BranchTasks.taskIdOf가 있고 레포가 맞는 작업이 살아 있으면: linkedLine과 견줘 새 근거일 때만
       줄을 작업에 적고, 세션을 그 작업에 붙이고, 그 세션의 같은 레포 빈 카드를 합침 처리. 끝. 죽은 작업이면 continuedFrom만 적고 b로.
       그 빈 카드가 머묾(b)이면 줄만 적고 끝낸다
   b 나 = 그 세션의 붙은 카드(같은 레포), 자리 = 열쇠가 같은 열린 카드
     머묾 = 나가 열린 빈 카드이고 signalAt이 있고 근거 <= signalAt   (세션은 나에 붙은 채로 둔다)
   c 지움 = 그 세션에 지운 기억이 있고(같은 레포) 근거 > removedLiftedAt 이 아님. 새 카드를 만드는 것만 막는다(e·g). d와 f는 지움이어도 한다
     버림 = 카드를 만들지 않고 지운 기억에 적힌 카드(removedTaskId, 없으면 아무 데도)에 그 줄만 적어 둔다(들어옴과 같은 기준). 그 카드의 단계·제목·고정·
       마지막 신호·열쇠와 세션이 붙은 곳은 그대로다. 안 적으면 그 줄로 생기는 다음 카드가 지운 일의 커밋·진행 수를 제 것으로 센다
     들어옴 = 이미 있는 카드에 줄을 적는 것(d의 합치기, e). 앞(5)이 그 카드가 아니면 그때까지는 앞 일의 것이다. 그 카드의 그 줄(없으면 빈 줄)에
       줄.baseAt = 늦은 쪽(줄.baseAt, 아는 근거), 줄.stepsBaseAt = 늦은 쪽(줄.stepsBaseAt, 앞 줄의 stepsAt)을 먼저 걸고 적는다
   d 나가 열린 빈 카드, 나 != 자리, 근거 > signalAt(비었으면 참):
       자리가 있고 자리의 "어느 줄이든" 미커밋 수정이 있으면 → 나를 자리에 합치고 줄을 자리에 적는다(들어옴)
       아니면 자리는 열쇠를 놓고(기록 "다음 일로 넘어감") 나가 그 열쇠를 갖는다.
         나.baseAt = 늦은 쪽(나.baseAt, 아는 근거), 줄.stepsBaseAt = 늦은 쪽(줄.stepsBaseAt, 앞 줄의 stepsAt)
   e 자리가 있으면: 자리가 빈 카드이고 나가 아니면 → 지움이면 버림(자리의 열쇠는 그대로). 지움이 아니면 자리는 열쇠를 놓고 새 카드(g)
     아니면 자리에 적는다(들어옴)
   f 앞이 작업종료이고 지우지 않았고 근거 < 앞.closedAt → 앞을 다시 연다(구현중, 열쇠 되돌림)
   g 지움이면 버림. 아니면 새 카드(구현중, baseAt = 아는 근거, stepsBaseAt = 앞 줄의 stepsAt)
     e·f·g에서 머묾이면 세션을 카드에 붙이지 않는다
 7 줄을 적은 뒤: 먼저, 고정인데 이 신호로 내 커밋 시각이 더 늦어졌고 그 줄이 내 커밋이 있는 줄이면 고정을 푼다. 그다음 내 커밋이 있는 줄이나
     미커밋 수정이 있는 줄이 있고 단계가 구현중보다 앞이고 고정이 아니면 구현중. 커밋 제목으로 제목을 채운다(FALLBACK일 때)
 새 카드를 만들 때마다 createdSince(하루)가 한도면 그 건 전체를 CARD_LIMIT으로 되돌린다(아무것도 안 바뀜).
   되돌리는 것은 부른 쪽이다: Task 8은 그 토막의 트랜잭션, 시험은 InMemoryCardStore의 되돌리기
```

- [ ] **Step 1:** `InMemoryCardStore`(모든 저장·조회에 깊은 복사 — 저장을 잊은 코드가 통과하지 않게)와 `BranchTasksTest`를 쓴다: `netismaker/task-12`·`x/netismaker/task-12`·`netismaker/task-12-foo` → 12, `netismaker/task-12foo`·`task-12`·`netismaker/task-`·`netismaker/task-99999999999999999999` → 없음.
- [ ] **Step 2:** `CardRulesTest`를 쓴다. 하루 흐름(Task 7)이 못 보는 것만:
  - `같은_신호를_두_번_받아도_카드와_이력이_그대로`(같은 seq, 그리고 seq만 커진 같은 값)
  - `순번이_작은_줄은_버리고_활동은_그대로`, `다른_세션_건에_든_옛_줄은_무시`
  - `살아_있는_심포니_작업_브랜치는_카드를_안_만들고_세션만_붙는다`, `…빈_카드는_합침`, `다른_레포의_같은_번호는_연결하지_않는다`, `끝난_작업_브랜치는_새_카드와_이어짐_번호`
  - `디자인_도구를_부르면_디자인중이고_수정하면_구현중`, `단계는_뒤로_가지_않는다`
  - `사람이_고친_제목은_도구와_커밋이_못_바꾼다`, `도구_제목은_문서_제목보다_앞선다`, `제목이_없으면_별칭_직접_작업`
  - `계획_작성만으로도_카드가_생기고_이미_붙어_있으면_안_생긴다`
  - `모르는_레포는_알려_주고_나머지_줄은_처리한다`
  - `하루_30장을_넘으면_CARD_LIMIT이고_그_건은_아무것도_안_바꾼다`
  - `다른_사용자의_같은_브랜치에는_붙지_않는다`
  - `심포니_작업에_붙은_세션이_보고해도_카드가_안_생긴다`, `심포니_작업에_붙은_세션은_남의_계획_카드를_안_가져간다`
  - `다른_레포를_고친_세션이_처음_레포에서_새_인터뷰를_해도_열쇠가_겹치지_않는다`(앞 빈 카드는 열쇠를 놓고 새 카드)
  - `다른_레포의_지운_기억은_약한_시작을_안_막는다`, `지운_뒤_다른_레포에서_시작한_새_일도_기억을_푼다`
  - `요약이_없으면_기본_설명`, `모르는_레포의_세션_신호는_나중에_다시_처리된다`
- [ ] **Step 3:** FAIL 확인 → `CardRules` 구현 → `./gradlew test --tests '*CardRulesTest' --tests '*BranchTasksTest' --no-daemon` PASS.
- [ ] **Step 4:** 커밋 `feat: 직접 작업을 어느 카드에 붙일지 정하는 규칙`

---

### Task 7: 끝남 판정, 사람의 동작, 하루 흐름 시험

**Files:**
- Create: `W/LandingState.java`, `W/CompletionRule.java`, `W/CardActions.java`
- Create(시험): `T/workrecord/DayFlowSuite.java`(추상), `T/workrecord/InMemoryDayFlowTest.java`, `T/workrecord/FakePc.java`, `T/workrecord/FakeGitLab.java`, `T/workrecord/FakePcTest.java`, `T/workrecord/CompletionRuleTest.java`, `T/workrecord/CardActionsTest.java`
- Move: `docs/superpowers/plans/2026-12-26-direct-work-record-flows.txt` → `src/test/resources/workrecord/day-flows.txt`, `docs/superpowers/plans/2026-12-26-direct-work-record-flows-more.txt` → `src/test/resources/workrecord/day-flows-more.txt`

**Interfaces:**
- Consumes: Task 6의 `Card`·`CardStore`·`CardRules`
- Produces:

```java
record LandingState(Kind kind, String branch, Mr mr) { enum Kind { NOT_PUSHED, NOT_LANDED, LANDED, UNKNOWN }
    record Mr(int iid, String url, MrState state, String target, String title) {} }   // mr은 없으면 null
record Decision(boolean changed, String reason) {}
static Decision CompletionRule.apply(Card card, Map<LineKey, LandingState> landing,
    List<SessionState> attached, OffsetDateTime now)          // 카드를 고친다(단계·MR·landed·작업종료)
static Decision CompletionRule.expire(Card card, OffsetDateTime now)   // 빈 카드 14일. handAdjusted면 지우지 않는다
final class CardActions { static void rename(Card c, String title);
    static void stage(Card c, TaskStatus to, Map<LineKey, LandingState> landing, OffsetDateTime now);
    static void finish(Card c, OffsetDateTime now);
    static Optional<String> keyOf(Card c);   // 가장 최근 줄의 열쇠, 줄이 없으면 빈 값. 부르는 쪽이 holder를 찾을 때 쓴다
    static void reopen(Card c, Optional<Card> holder, Map<LineKey, LandingState> landing, OffsetDateTime now);
    static List<SessionState> remove(Card c, List<SessionState> attached, OffsetDateTime now); }
record Env(CardStore store, String userId, CardRepo repo, Map<String, Long> devices) {}   // devices: "A"·"B" → 기기 id
abstract class DayFlowSuite { abstract Env env(String flow); @TestFactory Stream<DynamicTest> 하루_흐름(); }
```

`CompletionRule.apply`의 순서: ① 내 커밋이 있는 줄마다 `LANDED`면 `landedAt`·`landedBranch`를 적고 아니면 비운다(`UNKNOWN`은 그대로) ② 답에 온 MR 가운데 하나를 적는다(열린 것 > 병합된 것 > 닫힌 것, 같으면 번호가 큰 것). `mrState`가 앞과 다르면 고정을 푼다 ③ 고정이 아니면 열린 MR → PR생성. PR생성인데 카드에 적혀 있던 MR이 이번 답에서 병합 안 되고 닫혔고 열린 MR이 없으면 → 구현중(병합된 다른 MR이 있어도). 내 줄 가운데 묻지 못한 줄이 있고 카드에 적혀 있던 MR이 이번 답에 없으면 ②와 ③을 건너뛴다 ④ 설계 §5.5의 다섯 조건이 모두 맞으면 작업종료 + `closedAt` + 열쇠 비움. 조건 가운데 60분만 놓은 카드에서 건너뛰고, `UNKNOWN`이 하나라도 있으면 끝내지 않는다. 진행 수는 `stepsAt`이 카드 `baseAt`과 줄 `stepsBaseAt`보다 늦을 때만 본다.

`CardActions`: `stage`는 인터뷰중·디자인중·구현중만(그 밖 400), `stage`·`finish`는 이미 작업종료인 카드면 409. `stage`는 `stagePinned = handAdjusted = true`, `LANDED`인 줄의 `baseAt = ownAt`. `reopen`은 작업종료만(그 밖 409). `stage`와 똑같이 고정·손댐 표시와 `LANDED`인 줄의 `baseAt = ownAt`을 적용하고, 구현중 + `closedAt` 비움 + 열쇠를 `keyOf`로 다시 만든다. 줄이 없는 카드(인터뷰만 하고 끝낸 것)는 열쇠 없이 연다. `holder`가 있으면 409 `같은 자리에 열린 작업 #N이 있습니다`. `remove`는 열쇠를 비우고 `removedReason = USER`, 붙어 있던 세션마다 `removedAt = now`·`removedCatalogId`·`removedTaskId`(이 카드)·`removedLiftedAt = null`.

**흐름 시험이 도는 방식** — 규칙을 직접 부르지 않고 실제 길을 지난다: `FakePc`가 표의 문장을 받아 Task 5의 토막 규칙대로 `Item`을 만들고(끊긴 동안 쌓고, 토막이 생긴 순서로 보냄) JSON으로 바꿔 `SnapshotParser` → `CardRules`로 넣는다. `check`는 `FakeGitLab`(push·MR 상태)이 답한 `LandingState`로 `CompletionRule`을 부른다. 시각은 `2026-01-01T00:00Z + t분`이다.
표 문법: `;`로 나눈 문장. `<분> <세션|-> <동작> <자리…> [asking|working]` — 동작은 `edit commit look interview plan exec newjob report`(`report`는 기록 도구를 부른 것: `reportAt`만 적고 새 토막을 열지 않으며 git도 보지 않는다), `-`는 신호 없이 한 커밋(다음 신호 때 보인다), 자리는 `X`·`Y`(PC A의 폴더)·`B:Y`(PC B의 폴더). `push`·`undo`(수정 되돌림)·`drop`(마지막 커밋 버림)·`steps X 3/7`·`switch X <브랜치>`·`mr <브랜치> open|merged`·`offline`·`online`·`check a-b`(5분마다)·`<분> reopen|finish|delete n`·`<분> stage n <단계>`. 기대는 만들어진 순서대로 단계, 지워졌으면 `삭제(합침|사람|14일)`이다.
문장의 뜻: `push X`는 그 폴더의 지금 브랜치에 있는 커밋이 모두 기본 브랜치에 들어갔다는 뜻이다(브랜치 이름과 상관없이 `FakeGitLab`이 LANDED로 답한다. 열린 MR이 있으면 NOT_LANDED가 먼저다). `mr <브랜치> merged`는 그때까지 모든 폴더의 그 브랜치 커밋이 병합됐다는 뜻이다. `switch`는 커밋 안 한 수정이 있을 때만 그 표시와 수정 시각을 새 브랜치 줄로 옮기고 앞 줄은 수정 없음으로 만든다. 없으면 아무것도 옮기지 않는다. 어느 쪽이든 앞 줄에 수정 시각이나 커밋이 있거나 그 줄을 보낸 적이 있으면, 다음에 그 폴더를 볼 때 지금 줄보다 먼저 함께 싣는다(PC가 거쳐 간 브랜치도 보는 것과 같다). 활동을 안 적으면 쉬는 중이다. 자리가 있는 신호는 동작이 무엇이든 그 폴더의 지금 줄을 함께 싣고, 자리가 없으면 PC A의 세션 신호만 싣는다(레포는 언제나 하나). 분이 없는 문장은 바로 앞 문장의 시각이고, `n`은 카드가 만들어진 순서다.

- [ ] **Step 1:** 두 표를 옮기고 `DayFlowSuite`·`InMemoryDayFlowTest`를 쓴다. 줄 수가 61과 43이라는 단언을 넣는다(읽다 만 표가 초록이 되지 않게). `FakePcTest`: 계약 파일 `outbox.json`의 사례 전부.
- [ ] **Step 2:** `CompletionRuleTest`: `알_수_없는_줄이_있으면_안_끝난다`, `아직_안_올린_줄이_있으면_안_끝난다`, `59분은_안_끝나고_60분은_끝난다`, `12시간_넘은_작업_중은_무시한다`, `고정한_단계는_열린_MR이_그대로면_안_바뀐다`, `MR_상태가_바뀌면_고정이_풀린다`, `고정이어도_끝난다`, `MR이_닫히면_구현중으로_돌아온다`, `알던_MR이_닫히면_병합된_다른_MR이_있어도_구현중으로_돌아온다`, `알던_MR을_묻지_못했으면_다른_줄의_MR로_바꾸지_않는다`, `병합된_MR이_닫힌_MR보다_먼저다`, `병합된_MR의_대상이_기본_브랜치가_아니어도_끝난다`, `끝나면_closedAt과_빈_열쇠`. `CardActionsTest`: 위 400·409, `지운_뒤_세션마다_기억이_남는다`, `줄이_없는_카드도_다시_열린다`, `손댄_카드는_14일이_지나도_안_지워진다`.
- [ ] **Step 3:** FAIL → 구현 → `./gradlew test --tests '*InMemoryDayFlowTest' --tests '*CompletionRuleTest' --tests '*CardActionsTest' --tests '*FakePcTest' --no-daemon` PASS(하루 흐름 61개와 덤 39개).
- [ ] **Step 4:** 흐름이 규칙을 정말 지키는지 본다: `CardRules` 6-c의 `removedLiftedAt` 비교, 6-d의 "어느 줄이든", 6의 정렬, `CompletionRule`의 60분을 하나씩 망가뜨려 각각 36-2, 33-2, 58, 42번이 실패하는지 확인하고 되돌린다. 보고서에 적는다.
- [ ] **Step 5:** 커밋 `feat: 직접 작업의 끝남 판정과 하루 흐름 시험`

---

### Task 8: 저장과 수신

**Files:**
- Create: `W/JpaCardStore.java`, `W/WorkRecordLocks.java`, `W/DefaultBranches.java`, `W/SnapshotIngestService.java`, `J/controller/WorkRecordIngestController.java`
- Modify: `J/repository/WorkRecord*Repository.java`(조회 추가), `J/service/TaskService.java:593-626`(`softDelete`의 첫 문장으로 `work_record.user_id`를 작업 id로 값만 읽는다 — `Task` 엔티티는 올리지 않는다. 값이 있으면 그 주인으로 `WorkRecordLocks.lockUser`를 먼저 잡고, 없으면(보통 작업) 아무것도 하지 않는다. 그다음 기존 `findActiveByIdForUpdate`부터는 그대로 두고, 삭제 표시를 할 때 직접 작업이면 `WorkRecordRemoval`을 부른다 — `@Autowired` setter, 주입되지 않은 기존 시험에서는 건너뛴다)
- Create: `W/WorkRecordRemoval.java`
- Test: `T/workrecord/JpaDayFlowIntegrationTest.java`, `T/workrecord/ConcurrentIngestIntegrationTest.java`, `T/workrecord/WorkRecordIngestControllerTest.java`

**Interfaces:**
- Consumes: Task 4 `DevicePrincipal`·`WorkRecordDeviceService.noteSignal/noteReject`, Task 5 `SnapshotParser`·`RepoKeys`·`IngestReply`, Task 6·7
- Produces:
  - `WorkRecordLocks.lockUser(String userId)` — `pg_advisory_xact_lock(hashtextextended('work-record:' || :userId, 0))`, 트랜잭션 안에서만
  - `WorkRecordLocks.lockCard(long taskId) → Optional<Card>` — `work_record.user_id`를 값으로만 읽음(이 트랜잭션에서 잠그기 전에 `Task`·`WorkRecord` 엔티티를 올리지 않는다 — 이미 올라온 엔티티는 잠금 조회가 새 값으로 바꿔 주지 않는다. 권한 확인도 잠근 뒤에 한다. 직접 작업이 아니면 아무것도 잠그지 않고 빈 값) → 사용자 잠금 → `findByIdForUpdate` → 다시 확인(직접 작업이고 안 지움)
  - `SnapshotIngestService.ingest(DevicePrincipal who, SnapshotParser.Parsed p) → IngestReply` — `badItems`도 보낸 순서 자리에 결과로 담는다(멈춘 뒤의 것은 담지 않는다)
  - `WorkRecordRemoval.removeByUser(Task t, OffsetDateTime now)` — 사용자와 작업 행이 이미 잠긴 상태에서만 부르고 스스로 잠그지 않는다
  - `DefaultBranches.of(RepoCatalogEntry e) → Optional<String>` — 카탈로그 값, 비었으면 GitLab 프로젝트 값(1시간 기억). GitLab이 없다고 답하면(프로젝트 없음·기본 브랜치 없음) 빈 값, 묻지 못하면 앞서 안 값, 그것도 없으면 예외(둘 다 1분 뒤에 다시 묻는다)

정한 것
- **잠금 순서는 언제나 사용자 → 작업 행 → 딸린 줄이다.** 카드의 열쇠나 상태를 쓰는 곳(수신, 끝남 판정, 14일 정리, 사람의 동작 4개, 삭제)은 모두 `WorkRecordLocks`를 지난다. 다른 곳에서 `work_record`를 쓰지 않는다.
- 토막 하나가 트랜잭션 하나다. 저장하지 못할 토막은 `BAD_ITEM`으로 받아 버리고, 예상 못 한 오류면 그 토막을 되돌리고 `RETRY`를 적은 뒤 멈춘다. `CARD_LIMIT`이면 역시 그 토막의 트랜잭션을 되돌리고 멈춘다. 기본 브랜치를 GitLab에 묻지 못했으면 `RETRY`다. GitLab이 없다고 답한 레포는 카탈로그에 없는 레포와 똑같이 다룬다(그 레포의 것만 건너뛰고 `unknownRepos`로 답한다. `probe`도 같은 기준) — 그런 레포 하나가 그 PC의 다른 레포 기록까지 세우지 않게. GitLab 조회는 트랜잭션 밖에서 먼저 한다.
- 열쇠를 넘길 때는 앞 카드의 열쇠를 비우고 flush한 다음 새 카드에 넣는다(부분 유니크 인덱스는 문장마다 검사된다).
- 활동 신호는 `task.updated_at`을 바꾸지 않는다. 단계·제목·MR이 바뀔 때만 바꾼다 — 작업 탭이 `updated_at` 순이라 켜 둔 세션이 맨 위를 차지하지 않게.
- 카드가 가리키는 `repo_catalog_id`가 비면(카탈로그 행 삭제) 그 카드는 규칙이 찾지 않고 판정도 하지 않는다.
- 본문은 컨트롤러가 `getInputStream()`에서 64KB+1바이트까지만 읽는다(넘으면 413). 로그는 `기기 id · 건수 · 결과`만. 예상 못 한 오류는 종류와 이 앱의 코드 자리(클래스:줄)만 적고, 기본 브랜치가 없는 레포는 카탈로그 id로 경고한다. 수신은 잠금을 3초까지만 기다린다(넘으면 `RETRY`) — 멈춘 트랜잭션 하나가 DB 연결을 다 붙잡지 않게.

- [ ] **Step 1:** `WorkRecordIngestControllerTest`(`@WebMvcTest`): 빈 목록 200과 `noteSignal`, `probe`의 레포는 모르는 레포(카탈로그에 없거나 기본 브랜치가 없음)만 `unknownRepos`로(카드·기록은 안 바뀜), 64KB+1 → 413(길이 머리글 없이 보내도), 21건 → 400과 `noteReject("TOO_MANY")`, 깨진 JSON 400, 응답 본문에 제목·레포·카드 번호가 없음. `틀린 토막이 섞이면 그 토막만 BAD_ITEM으로 답에 있고 나머지는 처리된다`, `기본 브랜치가 없다는 레포는 모르는 레포로 답하고 뒤 토막을 처리한다`, `기본 브랜치를 묻지 못하면 RETRY를 적고 멈춘다`.
- [ ] **Step 2:** `JpaDayFlowIntegrationTest extends DayFlowSuite`(흐름마다 새 사용자 id). `ConcurrentIngestIntegrationTest`:
  - `두_PC가_동시에_같은_브랜치를_보내도_카드가_한_장`(스레드 둘, 20회 반복, 예외 0)
  - `보내는_중에_사람이_지워도_500이_없고_카드가_되살아나지_않는다`
  - `다시_열기와_새_카드가_겹치면_하나만_열쇠를_갖는다`
  - `세_번째_토막이_실패하면_앞_둘은_남고_뒤는_결과에_없다`
  - `잠금을_오래_기다리면_RETRY로_끝내고_풀린_뒤에는_받는다`
  - `활동_신호는_updated_at을_안_바꾼다`, `보통_작업에_붙은_세션은_상태·이력·head_sha를_안_바꾼다`(종료 반려가 최근 이력 50줄에서 앞 상태를 찾는다)
  - `삭제하면_열쇠가_풀리고_같은_세션은_카드를_다시_안_만든다`(`DELETE /api/tasks/{id}`로)
- [ ] **Step 3:** FAIL → 구현 → 컨트롤러 시험은 이 PC에서, 통합 시험은 DB 시험 방법으로 PASS.
- [ ] **Step 4:** 커밋 `feat: 직접 작업 기록 수신과 저장`

---

### Task 9: GitLab 조회와 끝내기

**Files:**
- Modify: `J/service/GitLabProjectClient.java`(메서드 하나 추가), `T/TestcontainersConfig.java:41-48`(새 잡 끄기), `W/CompletionRule.java`·`W/CardActions.java`(Step 0)와 그 시험, `src/test/resources/workrecord/day-flows-more.txt`(두 줄, 41개)
- Create: `W/LandingChecker.java`, `W/WorkRecordCompletionService.java`, `W/WorkRecordCompletionJob.java`
- Test: `T/service/GitLabProjectClientStatusTest.java`, `T/workrecord/LandingCheckerTest.java`, `T/workrecord/WorkRecordCompletionJobTest.java`, `T/workrecord/WorkRecordCompletionIntegrationTest.java`

**Interfaces:**
- Produces:
  - `GitLabProjectClient.getRaw(String path, String query) → Raw(int status, JsonNode body)` — 예외를 던지지 않는다. 전체 15초 상한(`sendAsync` + `get(timeout)`, `JevClient:107-109` 방식), 연결 실패·시간 초과·JSON 아님은 `status = 0`. 본문은 로그에 남기지 않는다. 기존 `get`은 그대로
  - `LandingChecker.check(CardRepo repo, Collection<CardLine> lines, Integer knownMr) → Map<LineKey, LandingState>`(`knownMr` = 카드에 이미 적힌 MR 번호, 없으면 null)
  - `WorkRecordCompletionService.dueCards(OffsetDateTime now) → List<Long>`(마지막 확인 5분 지남, 오래된 것부터 10장, 빈 카드는 만료 후보만), `checkOne(long taskId)`
  - 설정 `app.work-record.completion-job-enabled`(기본 true, 시험 설정에서 false)

조회 규칙(프로젝트는 `enc(ownerRepo)`, GET만):

| 줄 | 순서 |
|---|---|
| 기본 브랜치 | `repository/merge_base?refs[]=<기본>&refs[]=<ownSha>` 결과 id == `ownSha` → LANDED(기본), 다르면 NOT_LANDED |
| 그 밖 | `merge_requests?source_branch=…&state=all&scope=all&per_page=100` → 열린 것이 있으면 NOT_LANDED + MR. 병합된 것마다 `sha == ownSha`이거나 `merge_base(sha, ownSha) == ownSha`면 그 대상을 따라간다(아래). 그런 것이 없으면 기본 브랜치로 한 번 더 |
| 병합된 MR의 대상 | 기본 브랜치 → LANDED(기본). 다른 브랜치면 `merge_base(기본, ownSha) == ownSha` → LANDED(기본). 아니면 그 브랜치에서 나가는 MR을 같은 조회로 본다: 열린 것이 있으면 NOT_LANDED, `ownSha`가 든 병합된 것이 있으면 그 대상으로 넘어가 되풀이, 둘 다 없으면 LANDED(그 브랜치). 이미 본 브랜치로 가는 MR은 세지 않고, 다섯 번 넘게 이어지면 NOT_LANDED |

`merge_base` 400이고 메시지가 `Could not find ref`로 시작 → NOT_PUSHED, MR 200 빈 목록 → MR 없음, 그 밖의 상태 → UNKNOWN. `Could not find ref`가 MR의 `sha` 쪽 때문이면 그 MR만 건너뛴다. `LandingState`에 싣는 MR은 그 카드의 것뿐이다: 열린 것, `ownSha`가 든 병합된 것, `knownMr`. 그 가운데 여럿이면 열린 것 > 병합된 것 > 닫힌 것, 같으면 번호가 큰 것. 대상을 따라가며 본 다른 브랜치의 MR은 싣지 않는다. (Step 5에서) Task 1의 A2가 "안 됨"이면 병합 확인을 `merge_requests/{iid}/commits`에 `ownSha`가 있는지로 바꾼다.

- [ ] **Step 0:** 규칙 두 곳을 먼저 고친다. PR생성으로는 이번 답에 열린 MR이 있을 때만 옮긴다(저장된 상태로는 옮기지 않는다). 사람이 단계를 바꾸거나 다시 열 때 그때 물은 답의 MR도 카드에 적는다(적은 뒤에 단계를 고정한다). 덤 표에 K42·K43을 더한다.
- [ ] **Step 1:** `GitLabProjectClientStatusTest`(JDK `HttpServer`): 200·400(본문 유지)·404·500·429, `본문이_멈추면_시간_안에_돌아온다`(머리만 보내고 멈추는 서버 → 상한 안에 `status 0`), 토큰이 예외·로그에 없음. 상한은 생성자(package-private)로 줄여 시험한다.
- [ ] **Step 2:** `LandingCheckerTest`(`GitLabMrCloserTest`의 `route` 방식): 표의 갈래 전부, `권한이_없으면_MR_없음이_아니라_알_수_없음`, `이름을_다시_쓴_브랜치의_옛_MR은_싣지_않는다`, `알던_MR이_닫히면_옛_병합_MR이_있어도_닫힌_것을_싣는다`, `쌓은_MR은_아래_브랜치의_MR이_열려_있는_동안_끝나지_않는다`, `아래_브랜치까지_기본_브랜치에_들어가면_끝난다`, `나가는_MR이_없는_브랜치는_최종_목적지다`, `두_브랜치가_서로_병합해도_맴돌지_않는다`, 보낸 요청이 모두 GET이고 주소가 카탈로그 프로젝트뿐.
- [ ] **Step 3:** `WorkRecordCompletionJobTest`(`AttachmentRenderJobTest` 방식): 꺼짐·GitLab 미설정이면 스레드를 안 만들고 로그 한 줄(`직접 작업 완료 판정: 켜짐|꺼짐(설정 off)|꺼짐(GitLab 미설정)`), 한 장이 예외여도 다음 장을 본다, 종료 때 5초 안에 멈춘다, 끊긴 조회를 "알 수 없음"으로 적지 않는다.
- [ ] **Step 4:** `WorkRecordCompletionIntegrationTest`: `조회하는_사이_새_수정이_오면_끝내지_않는다`(조회 뒤 저장 전에 수신을 끼워 넣는 가짜 checker), `끝나면_종료_작업_목록에_closed_at과_함께_나온다`, `종료_메일과_CloseCompletedEvent가_없다`, `14일_빈_카드는_이력을_남기고_지워지며_세션_기억이_없다`, `카탈로그_행이_없어진_카드는_보지_않는다`.
- [ ] **Step 5:** FAIL → 구현 → PASS. `checkOne`은 읽기(트랜잭션) → 조회(밖) → 잠그고 줄 값·`baseAt`·세션 seq가 읽을 때와 같은지 본 뒤 `CompletionRule.apply`(새로 알게 된 MR 제목은 제목 우선순위대로 반영) → `last_checked_at`·`check_error` 순서다. 다르면 `last_checked_at`도 올리지 않는다.
- [ ] **Step 6:** 커밋 `feat: 직접 작업이 기준 브랜치에 들어가면 끝내기`

---

### Task 10: 사람의 동작과 화면용 묶음

**Files:**
- Create: `W/WorkRecordActionService.java`, `W/WorkRecordViewLoader.java`, `J/dto/WorkRecordView.java`, `J/controller/WorkRecordTaskController.java`
- Modify: `J/dto/TaskResponse.java`(칸 하나, 내부 `new TaskResponse(` 6곳), `J/dto/ClosedTaskResponse.java`, `J/controller/TaskController.java:117-131,152`, `J/service/ClosedTaskService.java:67-68`
- Test: `T/workrecord/WorkRecordActionServiceTest.java`, `T/workrecord/WorkRecordViewIntegrationTest.java`, `T/controller/ClosedTaskControllerTest.java:54`

**Interfaces:**
- Consumes: Task 7 `CardActions`, Task 8 `WorkRecordLocks`, Task 9 `LandingChecker`
- Produces:
  - `POST /api/tasks/{id}/work-record/title {title}` · `/stage {status}` · `/finish` · `/reopen` → 200 `TaskResponse`. 등록자 본인이나 관리자(아니면 보통 작업과 같은 403/404), 직접 작업이 아니면 409
  - `TaskResponse.workRecord`·`ClosedTaskResponse.workRecord`(없으면 null):

```java
record WorkRecordView(boolean recordOnly, String activity, OffsetDateTime lastSignalAt, List<String> pcs, String branch,
    String commitSha, String commitTitle, Integer stepsDone, Integer stepsTotal, boolean planWritten, boolean designed,
    boolean landed, String landedBranch, Mr mr, Long continuedFromTaskId, boolean stagePinned, String checkError,
    List<Session> sessions) {                    // sessions는 상세에서만, 목록은 빈 목록
  record Mr(int iid, String url, String state, String target) {}
  record Session(String pcName, String activity, OffsetDateTime lastSignalAt) {} }
```

`activity`는 `WORKING|ASKING|IDLE|null`이고 서버가 세션마다 30분(작업 중)·12시간(답 기다림) 규칙을 본 뒤 `작업 중 > 답 기다림 > 쉼` 순서를 적용한다. `branch`는 가장 최근 근거의 줄, 커밋은 가장 늦은 내 커밋의 줄이다. `landed`는 내 커밋이 있는 줄이 모두 올라갔을 때만 참이다. 보통 작업에 세션이 붙었으면 `recordOnly=false`이고 활동·PC·마지막 신호만 채운다. 목록은 한 쪽의 id를 모아 세 표를 각각 한 번씩만 읽는다(`TaskController.list`의 기존 방식). 진행 수는 `stepsAt`이 카드 `baseAt`과 줄 `stepsBaseAt`보다 늦을 때만 채운다(`CompletionRule`과 함수 하나를 함께 쓴다).

- [ ] **Step 1:** `WorkRecordActionServiceTest`: `인터뷰중으로_되돌리면_올라간_커밋은_지난_일이_된다`, `GitLab에_물을_수_없으면_503이고_아무것도_안_바뀐다`(`stage`·`reopen`은 잠그기 전에 `LandingChecker`로 지금 올라갔는지 본다 — 방금 push하고 판정이 돌기 전에 되돌리면 저장된 값으로는 알 수 없다. 하루 흐름 10-2), `GitLab이_설정되지_않았으면_올라간_것이_없다고_본다`, `다시_열_자리가_찼으면_409와_번호`, `빈_제목은_400·501자는_400`, `남의_카드는_일반_사용자가_못_바꾼다`, 동작마다 이력 한 줄(actor `user`).
- [ ] **Step 2:** `WorkRecordViewIntegrationTest`: `목록_20건에_묶음_조회가_3번`(쿼리 수), `31분_전_작업_중은_활동이_null`, `보통_작업에는_키가_null이고_예전_칸은_그대로`, `일반_사용자_응답에도_비밀이_없다`(기기 토큰 해시·체크아웃 id·세션 id가 응답에 없음), `종료_목록에_MR이나_반영_커밋이_나온다`, `앞_일의_진행_수는_보이지_않는다`.
- [ ] **Step 3:** FAIL → 구현 → PASS(`ClosedTaskControllerTest`는 새 칸에 맞춰 고친다). 기존 `TaskController*Test` PASS.
- [ ] **Step 4:** 커밋 `feat: 직접 작업의 제목·단계·끝냄·다시 열기와 화면용 묶음`

---

### Task 11: 작업 탭 카드

**Files:**
- Create: `F/composables/workRecord.ts`, `F/composables/workRecord.spec.ts`, `F/components/tasks/WorkRecordLine.vue`
- Modify: `F/composables/taskStages.ts`(`moveFor`:159, `StageCardTask`:191, `buildStages`:235, `attentionGroup`:374, `sortForMobile`:391, `stageSteps`:432, `nextAction`:476), `F/pages/tasks/index.vue`(행 타입 37-62, 카드 773-884), `F/components/tasks/TaskCardCompact.vue`(18-38, 148-180), `F/components/tasks/TaskActionSheet.vue`(72-74, 130-149), `F/composables/useTaskActions.ts:13`, `F/composables/taskDetailTypes.ts:69-121`
- Test: `F/composables/taskStages.spec.ts`(기존에 더함), `F/test/work-record-cards.spec.ts`

**Interfaces:**
- Consumes: Task 10의 `workRecord` 칸(이름 그대로, 시각은 ISO 문자열)
- Produces:

```ts
export interface WorkRecordView { recordOnly: boolean; activity: 'WORKING' | 'ASKING' | 'IDLE' | null; lastSignalAt: string | null
  pcs: string[]; branch: string | null; commitSha: string | null; commitTitle: string | null
  stepsDone: number | null; stepsTotal: number | null; planWritten: boolean; designed: boolean
  landed: boolean; landedBranch: string | null; mr: { iid: number; url: string; state: 'OPEN' | 'MERGED' | 'CLOSED'; target: string } | null
  continuedFromTaskId: number | null; stagePinned: boolean; checkError: string | null
  sessions: { pcName: string; activity: WorkRecordView['activity']; lastSignalAt: string | null }[] }
export interface HasWorkRecord { workRecord?: WorkRecordView | null }
export function isRecordOnly(task: HasWorkRecord): boolean                       // workRecord?.recordOnly === true
export function workRecordLine(v: WorkRecordView, now?: number): string          // 카드 마지막 줄
export function landedText(v: WorkRecordView): string | null                     // 'main 반영 · 1a2b3c4d'
export const DIRECT_CHIP = '직접 작업'
```

`workRecordLine`의 글(조각 사이는 ` · `, 없는 조각은 뺀다): 직접 작업 = `PC` · `작업 중|답 기다리는 중|쉬는 중` · (`7개 중 4개`, 없으면 `계획 작성됨`) · (`{landedBranch} 반영됨` — 올라갔지만 안 끝났을 때) · `3분 전`. PC가 둘 이상이면 `사무실 PC 외 1대`. 보통 작업 = `직접 작업 중` · PC · `3분 전`, 활동이 null이면 앞 조각이 `직접 작업`이다. 나이는 `ageOf(lastSignalAt)` + ` 전`.

화면에서 정한 것
- **숨기는 기준은 언제나 `isRecordOnly(task)`다.** 보통 작업도 `workRecord`를 가질 수 있다.
- 단계 막대: 배포는 끝난 뒤에도 `skipped`, 디자인은 `designed`일 때만 `done`이고 아니면 `skipped`(현재 디자인중이면 `current`). `attentionGroup`은 직접 작업의 PR생성을 `active`로 돌려준다. 데스크톱 카드의 작은 막대(`buildStages`의 `steps`)도 직접 작업이면 `stageSteps` 결과로 색을 정한다(`skipped`는 초록이 아니라 회색).
- `moveFor`는 직접 작업에 null(끌기·승인 버튼 없음). `nextAction`은 null을 주지 않는다(null이면 모바일 아래 막대와 ⋮까지 사라진다) — `primary` 없이 글만: 작업종료 밖은 `PC에서 진행 중입니다 — 기준 브랜치에 들어가면 저절로 끝납니다`, 작업종료는 `작업 종료 — {landedText}`(`mr.state`가 `MERGED`면 `작업 종료 — !{iid} 병합`, 아니고 `landedText`도 없으면 `작업 종료 — 사람이 끝냄`).
- 카드: 상태 칩 옆에 `직접 작업` 칩, 카드와 모바일 시트 머리글의 브랜치 자리에 `workRecord.branch`(없으면 `githubBranch`). 모바일 카드의 나이(`ageOf(updatedAt)` 자리)는 `lastSignalAt`(없으면 `updatedAt`), 데스크톱의 `등록 후`와 경과 막대는 지금처럼 `createdAt`. 재시도·배포·종료·수정 요청 단추와 모바일 시트의 배포 항목은 없고 삭제와 ⋮는 그대로다.

- [ ] **Step 1:** `workRecord.spec.ts`: 위 글 모양마다 한 줄(조각이 하나씩 빠진 경우, PC 둘, 활동 null, 보통 작업). `taskStages.spec.ts`에 직접 작업 다섯 상태 × `stageSteps`·`attentionGroup`·`moveFor`·`nextAction`, 그리고 `workRecord`가 붙은 보통 작업은 결과가 예전과 같다는 시험. MR이 `OPEN`·`CLOSED`인 작업종료는 `병합`이라고 하지 않는다. 직접 작업의 `buildStages`에서 건너뛴 단계는 회색이다.
- [ ] **Step 2:** `work-record-cards.spec.ts`(`setViewportWidth`로 1280·390): 칩·브랜치·마지막 줄이 보이고, `draggable`이 false이고, 재시도·배포·종료가 없고, `board-delete`(데스크톱)·`sheet-remove`(모바일)가 있다. 보통 작업 + 연결된 세션은 단추가 그대로이고 마지막 줄만 늘어난다. 제목은 평문으로만 그린다(`<img onerror>`가 글자로 보인다).
- [ ] **Step 3:** `npx vitest run composables/workRecord.spec.ts composables/taskStages.spec.ts test/work-record-cards.spec.ts` FAIL → 구현 → PASS, `npx vitest run` 전체 PASS.
- [ ] **Step 4:** 커밋 `feat: 작업 탭에 직접 작업 카드 표시`

---

### Task 12: 상세와 종료 화면

**Files:**
- Create: `F/components/tasks/WorkRecordCard.vue`(상세의 직접 작업 묶음 + 동작 4개, 데스크톱·모바일 공용), `F/composables/useWorkRecordActions.ts`
- Modify: `F/composables/workRecord.ts`(`mrText`), `F/pages/tasks/[id].vue`, `F/components/tasks/TaskDetailMobile.vue`(16-51, 151, 203-246, 280-305), `F/composables/closedTasks.ts:6-19`, `F/pages/closed.vue`(277-321, 357-378)
- Test: `F/test/work-record-detail.spec.ts`, `F/test/closed-page.spec.ts`(더함)

**Interfaces:**
- Consumes: Task 10의 주소 4개, Task 11의 `workRecord.ts`
- Produces: `useWorkRecordActions(task, reload)` → `{ rename, fixStage, finish, reopen }`(`busy`를 함께 돌려주고, 오류 글은 서버의 `message`를 그대로 알림으로); `mrText(mr: NonNullable<WorkRecordView['mr']>): string` → `!12 열림`·`!12 병합됨 → fix/a`·`!12 닫힘`(병합됐는데 대상 브랜치가 아직 안 올라가 끝나지 않은 카드에서 까닭이 보이게)

상세에서 직접 작업일 때 — 보인다: PC, 작업 브랜치, 마지막 커밋(앞 8자리 + 제목), MR 링크(글은 `mrText`), 올라간 브랜치, 진행 수, 연결된 세션(PC · 활동 · 마지막 신호), `작업 #N에서 이어짐` 링크, `단계 고정됨`, 판정 오류(`GitLab을 확인하지 못했습니다`), 이력(기존 카드 633·1328). 없앤다: 모델·노력·구현 방식 칩(436-439), 워커 안내 띠(466), `새 작업으로 등록`(471·730), 종료 카드(486-617), 배포 카드(1073-1236), 수정 요청 이력(653·1238), DB 변경(661·1070), 지난 인터뷰(973). 이 카드들이 부르는 조회도 하지 않는다.

동작과 글: `제목 바꾸기`(prompt, 200자), `단계 바로잡기`(라디오 `인터뷰중·디자인중·구현중`, 아래 `고정됩니다 — 새 커밋이나 MR 변화가 생기면 다시 저절로 움직입니다`), `끝났다고 표시`(확인창 `GitLab을 확인하지 않고 끝난 것으로 옮깁니다. 계속할까요?`), `다시 열기`(작업종료일 때만, 확인창 `구현중으로 되돌립니다. 이미 올라간 커밋은 지난 일로 봅니다.`). 409·503은 서버의 글을 그대로 알림으로 보이고 상세를 다시 읽는다(창은 확인을 누를 때 닫힌다).

종료 화면: 직접 작업이면 PR 자리에 MR 링크, 없으면 `landedText`, 둘 다 없으면 `사람이 끝냄`. 납품 파일·부분 패치 단추는 없다. `다시 열기`는 상세에만 둔다.

- [ ] **Step 1:** `work-record-detail.spec.ts`(1280·390): 보이는 것·없어진 것 목록 그대로, MR 글 세 가지(병합됨은 끝나지 않은 카드에서도), 없어진 카드의 API가 안 불림, 동작 4개의 주소와 바디, 409·503 글이 알림으로 보이고 성공 알림은 없음, 등록자도 관리자도 아니면 동작이 없음, 보통 작업 상세는 그대로. `closed-page.spec.ts`에 세 가지 결과물 표시.
- [ ] **Step 2:** FAIL → 구현 → PASS, `npx vitest run` 전체와 `npm run typecheck` PASS(이 PC에서 `.nuxt`가 없으면 `npx nuxi prepare` 먼저).
- [ ] **Step 3:** 커밋 `feat: 직접 작업 상세와 종료 작업 화면`

---

### Task 13: 관리 화면 "기록 연결"

**Files:**
- Create: `F/pages/admin/work-record-devices.vue`, `F/test/admin-work-record-devices.spec.ts`
- Modify: `F/layouts/default.vue:107-109`, `F/components/tasks/AdminSectionTabs.vue:18-20`, `F/test/layout-default.spec.ts:146-150`(8 → 9)

**Interfaces:**
- Consumes: Task 4의 `/api/admin/work-record-devices` 세 주소

모양은 `pages/admin/mcp-catalog.vue:191-418`(데스크톱 표, 모바일 `AdminCatalogCard`, `AdminFormDialog`). 열: PC 이름 · 사용자 · 마지막 신호(`3분 전`, 없으면 `신호 없음`) · 플러그인 버전 · 마지막 오류(이유 + 시각) · 상태(`연결됨|폐기됨`) · 폐기 단추. `발급`은 PC 이름만 묻고, 응답의 토큰을 고를 수 있는 칸과 `복사`로 한 번 보여 준다(`navigator.clipboard`가 없으면 글을 선택해 준다). 창을 닫으면 값을 지우고, 닫기 전에 `이 토큰은 다시 볼 수 없습니다`를 보인다. 토큰은 주소·저장소·콘솔에 남기지 않는다.

- [ ] **Step 1:** 시험: 발급 → 토큰이 창에 한 번 보임 → 닫으면 DOM 어디에도 없음, 목록 조회 응답에 토큰 칸이 없음, 폐기는 확인창 뒤 `DELETE`, 일반 사용자는 기존 관리 화면처럼 막힘, 390px에서 카드로 보임. 탭이 9개.
- [ ] **Step 2:** FAIL → 구현 → PASS. 1024px에서 탭 9개 때문에 브랜드 글자가 잘리지 않는지 `npm run build` 뒤 실제 브라우저로 본다(`default.vue:86-89`의 전례). 잘리면 관리 탭 이름을 줄인다(`기록 연결`은 유지).
- [ ] **Step 3:** 커밋 `feat: 관리 화면에 기록 연결(PC 토큰) 추가`

---

### Task 14: 플러그인의 git 읽기

Task 1의 B1~B8과 B9의 이 PC 부분이 채워진 뒤 시작한다(B9의 다른 PC 부분과 B10은 Task 17에서 채운다). "안 되면" 칸에 걸린 줄은 이 작업과 다음 두 작업에 먼저 반영한다.

**Files:**
- Create: `P/package.json`(`version: 0.1.0`, `private`, `type: commonjs`, `engines.node >=18`, `scripts.test = "node --test"`, 의존성 없음), `P/lib/limits.js`, `P/lib/git.js`, `P/lib/repo.js`, `P/lib/commits.js`, `P/lib/mask.js`
- Create(시험): `P/test/helpers/tempRepo.js`, `P/test/git.test.js`·`commits.test.js`·`repo.test.js`·`mask.test.js`
- Modify: `.github/workflows/ci.yml`(잡 `claude-plugin`, 이름 `Claude plugin (node test)`, `windows-latest`+Node 24와 `ubuntu-latest`+Node 18, `npm ci`·캐시 없음)

**Interfaces:**
- Produces:

```js
git(root, args) → Promise<{ code, out } | null>      // null = 3초 초과·실행 실패
repoOf(anyPath) → Promise<{ root, branch, remoteUrl } | null>   // branch는 HEAD가 브랜치에 없으면 null
visitedBranches(root, sinceMs, current) → Promise<string[]>     // 거쳐 간 로컬 브랜치. 최근 것부터 10개, current는 뺀다
isAgentBranch(name) → boolean;  isAgentFolder(root) → boolean   // 하위 에이전트용 임시 이름
isProductFile(relPath) → boolean                     // '/' 구분, docs/ 아래와 *.md(대소문자 무시) 제외
isIgnored(root, relPath) → Promise<boolean>
dirtyOf(root, relPaths) → Promise<string[] | null>   // 아직 커밋 안 된 것만
editedSince(root, sinceMs) → Promise<{ paths, at } | null>       // 커밋 안 된 제품 파일 가운데 파일의 고친 시각이 sinceMs 뒤인 것(셸 명령으로 고친 것을 찾는다). at은 가장 늦은 시각
ownCommits({ root, branch, prev, sessionStartedAt, hadDirtyFiles, dirtyCheckedAt }) → Promise<{ counted, own: { sha, at, title } | null } | null>
normalize(url) → string | null;  repoHash(url) → string | null
clean(text, maxCodePoints) → string | null
```

- git은 `execFile('git', ['-c','core.longpaths=true','-c','core.quotePath=false','-c','core.fsmonitor=false', …])`, env에 `GIT_OPTIONAL_LOCKS=0`·`GIT_TERMINAL_PROMPT=0`·`LC_ALL=C`. 허용하는 하위 명령은 `rev-parse symbolic-ref remote config reflog show status merge-base check-ignore` 아홉과 `for-each-ref`뿐이고 그 밖의 이름은 던진다. `remote`는 `remote`·`remote get-url`, `config`는 `--get`, `reflog`는 `show`만. 3초 제한은 `execFile`의 `timeout`이 아니라 직접 건 타이머로 한다. Windows는 자식이 살아 있을 때 `taskkill /PID <pid> /T /F`로 트리째 끝내고(런처가 먼저 죽으면 진짜 git이 남고 taskkill도 못 찾는다, 전례 `repoPrepare.ts`의 `execFileWithTreeKill`) null을 준다.
- 브랜치 기록은 `git reflog show --date=unix --format=%H%x00%gd%x00%gs%x00%s -n 200 refs/heads/<브랜치> --`. 시각은 `%gd`의 `@{…}` 안 숫자(기록된 시각), 종류는 `%gs`의 첫 `:` 앞. 단, rebase 마침은 첫 `:`로 자르기 전에 본다 — `%gs`가 `rebase` 또는 `pull`로 시작하고 ` (finish): `를 담은 줄이다(git은 pull에 준 인자를 그대로 적는다). 세는 종류(충돌을 풀고 이어 간 cherry-pick은 `commit (cherry-pick)`으로 남는다)·rebase·"센 것은 계속 센다"는 설계 §5.2 그대로다. 하위 에이전트의 임시 브랜치를 병합한 줄도 센다 — `merge <이름들>: `이나 `commit (merge): Merge branch…`의 이름이 모두 임시 이름일 때만이고, 제품 파일은 `git show -m --first-parent --name-only --format= -z <바로 앞 기록의 번호>..<이 줄의 번호>`로 본다(병합 커밋만 보면 비어 있고 빨리 감기는 마지막 커밋만 보인다). `prev`(앞 결과의 `counted`)와 합치고 최근 것부터 `merge-base --is-ancestor`를 본다. 1이면 rebase 규칙을 먼저 적용하고 아니면 뺀다(실행 실패면 그대로 둔다). 닿는 것을 하나 찾으면 멈추고, 그보다 오래된 것은 확인하지 않고 남긴다. `counted`는 최근 50개.
- 거쳐 간 브랜치는 `git reflog show --date=unix --format=%gd%x00%gs -n 200 HEAD --`에서 `sinceMs`(초 단위로 내림) 뒤의 `checkout: moving from <A> to <B>` 줄의 A와 B다(git이 `@{-1}`을 푸는 데 쓰는 고정된 글이라 언어 설정과 무관하다). 로컬 브랜치가 아닌 이름(커밋 번호, 지운 브랜치)은 `for-each-ref`로 걸러 낸다.
- `hadDirtyFiles`(앞 확인 때 커밋 안 돼 있던 파일)가 있으면, 세션 시작 전이라도 그 앞 확인 시각(`dirtyCheckedAt`) 뒤에 기록된 커밋 가운데 그 파일을 담은 것만 센다. 그보다 오래된 커밋은 같은 파일을 담아도 세지 않는다. 파일이 없는 커밋(제품 파일 0개)은 `git show --name-only --format= -z <sha>`로 가른다.

- [ ] **Step 1:** `commits.test.js` — 실제 git을 임시 폴더에서(`GIT_CONFIG_GLOBAL`=빈 파일, `GIT_CONFIG_NOSYSTEM=1`, `-b main`, 고정한 날짜): 새 커밋·amend·revert·cherry-pick(충돌을 풀고 이어 간 것도)은 세고 merge·fast-forward pull은 안 센다; 하위 에이전트의 임시 브랜치를 병합한 것은 센다(빨리 감기·`--no-ff`·충돌을 풀고 이은 것·둘을 한꺼번에), 보통 브랜치가 하나라도 섞이면 안 센다; 문서만 든 커밋은 건너뛴다; 세션 전 커밋은 안 세고 `hadDirtyFiles`를 담은 커밋은 센다(앞 확인보다 오래된, 같은 파일을 담은 커밋은 안 센다); 새 브랜치만 만들면 null; reset으로 버리면 앞의 것으로 돌아간다; rebase하면(`git rebase`, `pull --rebase origin main`, `pull.rebase=true`의 `pull`) 번호는 새것·시각은 원래 것; rebase만 있고 센 것이 없으면 null; 브랜치를 지우면 `prev` 그대로; `모르는 reflog 줄`(지어낸 `%gs`)은 무시; `visitedBranches`는 브랜치를 만들어 커밋하고 돌아오면 그 브랜치 하나, `sinceMs`보다 앞선 이동·커밋 번호로의 이동·지운 브랜치·지금 브랜치는 빼고, 11개를 거치면 최근 10개, worktree에서는 그 worktree의 이동만; `커밋 없는 레포`·`detached HEAD`·git 아닌 폴더는 null이고 던지지 않는다; `한글과 공백이 든 폴더`와 한글 파일 이름; Windows에서는 260자 가까운 경로.
- [ ] **Step 2:** `git.test.js`: 허용 밖 명령은 던진다, 3초를 넘으면 null이고 자식이 남지 않는다(실행 파일과 앞 인자를 시험에서 바꿀 수 있게 해 `process.execPath` + 손자를 띄우는 느린 스크립트로 — Windows의 `execFile('git')`은 PATH의 `.cmd`·셸 스크립트를 쓰지 않는다 — 손자까지 남지 않는지 본다), 실행 뒤 `.git/index`의 mtime이 그대로다. `repo.test.js`·`mask.test.js`는 Task 5의 계약 파일을 그대로 돈다(`origin` 우선, 여럿이면 null).
- [ ] **Step 3:** `cd claude-plugin/symphony-record && node --test` FAIL → 구현 → PASS. `ci.yml`에 잡을 더한다.
- [ ] **Step 4:** 커밋 `feat: 기록 플러그인의 git 읽기와 커밋 세기`

---

### Task 15: 훅, 보관함, 전송

**Files:**
- Create: `P/lib/store.js`, `P/lib/track.js`, `P/lib/plans.js`, `P/lib/snapshot.js`, `P/lib/send.js`, `P/scripts/hook.js`, `P/hooks/hooks.json`
- Test: `P/test/store.test.js`·`track.test.js`·`plans.test.js`·`send.test.js`·`hook.test.js`

**Interfaces:**
- Consumes: Task 14 전부, Task 5의 `outbox.json`·`snapshot-v1.json`
- Produces: `openStore(dir)`(`{ secret, nextSeq(now), line(key), saveLine, session(id), saveSession, outbox, pause(repo, until) }`), `applyEvent(store, event, now)`(훅 입력 → 보관함 변화, `{ send: boolean }`), `flush(store, { serverUrl, token, pluginVersion, now })` → `{ status }`, `post(body, { serverUrl, token })` → `{ status, reply }`(`flush`도 이것으로만 보낸다 — 주소·넘겨주기·5초 규칙은 여기 한 곳). store에는 `paused()`·`unpause(repo)`·`outbox.summary()` → `{ count, oldestAt }`도 있다

보관 자리는 `~/.symphony-record/`(시험은 env `SYMPHONY_RECORD_HOME`). 파일: `id`(임의값, 한 번만 쓴다) · `state.json`(순번·멈춘 레포·거절된 토큰의 해시) · `lines/*.json`(줄마다 센 커밋·고친 파일·마지막으로 보낸 때) · `sessions/*.json`(시작 시각·고친 폴더·토막 번호, 30일 뒤 지움) · `outbox/*.json`(토막 하나에 한 파일).
- 쓰기는 잠금 파일(`wx`, 10초 지나면 낡은 것으로 보고 빼앗음, 5초 기다려도 못 잡으면 이번 신호를 버린다) → 임시 파일 → rename. 읽다 깨진 파일은 `.bad`로 옮기고 빈 것에서 시작한다. git은 잠금을 잡기 전에 돌리고, 잠금 안에서는 파일을 다시 읽어 합쳐 쓰기만 한다. git 결과는 그 git을 시작한 시각이 저장된 확인 시각보다 늦을 때만 줄에 적는다. `id`는 따로 두어 상태가 깨져도 같은 폴더가 같은 카드로 이어진다.
- 보내기는 별도 잠금(`send.lock`)으로 한 프로세스만 한다. 못 잡으면 보내지 않고 끝난다(잡은 쪽이 끝내기 전에 보관함을 한 번 더 본다).

| 훅 | 바꾸는 것 | git | 보냄 |
|---|---|---|---|
| SessionStart | 처음 보는 세션이면 시작 시각. 카드 신호 없음(`compact`·`clear`·`resume`·`fork`도) | 최근 14일 안에 보낸 줄 10개까지(다른 세션이 작업 중인 폴더는 건너뜀) | 언제나(빈 목록이라도 = 연결 확인) |
| UserPromptSubmit | 작업 중. `prompt`는 읽지 않는다 | 안 봄 | 예 |
| UserPromptExpansion `^superpowers:` · PostToolUse `Skill` | `brainstorming` → 인터뷰(새 토막), `writing-plans` → 계획 작성, `executing-plans`·`subagent-driven-development` → 계획 실행(새 토막) | 새 토막을 여는 신호면 토막을 열기 직전에 현재 폴더 + 이 세션이 고친 폴더(60초 제한 없음). 그 밖은 안 봄 | 예 |
| PreToolUse 선택 질문 | 답 기다리는 중 | 안 봄 | 예 |
| PostToolUse 선택 질문 | 작업 중 | 안 봄 | 예 |
| PostToolUse 수정 | 제품 파일이면 줄의 수정 시각·고친 파일과 세션의 활동(작업 중, 답 기다리는 중이면 그대로), `docs/superpowers/{specs,plans}/*.md`면 문서 제목과 — 이 세션에 인터뷰나 계획 작성 신호가 있을 때만 — 계획 작성 시각 | 줄마다 60초에 한 번 | git을 본 때만 |
| PostToolUse `report_work` | 제목·설명·디자인·진행 수, `new_job`이면 새 토막 | `new_job`이면 토막을 열기 직전에 현재 폴더 + 이 세션이 고친 폴더(60초 제한 없음). 그 밖은 안 봄 | 예 |
| Stop · StopFailure | 쉬는 중. `background_tasks`에 도는 것이 있으면 작업 중 그대로 | 이 턴에 훅이 본 현재 폴더 모두 + 이 세션이 고친 폴더, 이 턴에 셸 명령으로 고친 제품 파일, 진행 수 | 예 |
| Interrupt | 쉬는 중(보관함에만, 1초 안) | 안 봄 | 아니오 |

- **폴더를 볼 때는** 지금 브랜치의 줄에 더해, 앞 확인 뒤에 거쳐 간 브랜치(`visitedBranches`)의 줄도 본다. 앞 확인 시각은 그 폴더 줄들에 저장된 확인 시각 가운데 가장 늦은 것이고, 처음 보는 폴더면 세션 시작 시각이다. 거쳐 간 줄은 `dirty: false`다. 앞 확인 때 그 폴더에 커밋 안 된 파일이 있었으면 그 목록과 시각을 거쳐 간 브랜치의 `ownCommits`에도 준다. 수정 시각도 내 커밋도 없고 보낸 적도 없는 줄은 싣지 않는다. 거쳐 간 줄을 지금 줄보다 먼저 싣는다.
- 줄의 `session`은 보낸 세션이 아니라 그 줄을 마지막으로 고친 세션이다(없으면 그 폴더에 커밋 안 된 채 남아 있던 수정을 한 세션, 그것도 없으면 확인한 세션). 세션을 열 때 다시 보는 폴더가 이 세션이 일한 폴더가 아니면, 남아 있던 수정을 커밋한 것만 센다.
- 줄의 레포는 고친 파일이 속한 저장소다. 세션 신호의 레포는 스펙·계획 문서를 쓴 저장소, 없으면 현재 폴더의 저장소다. 둘 다 없거나, 원격을 셀 수 없거나, 멈춘 레포거나, `unknownRepos`로 답이 온 레포면 그 세션 신호는 `OK`를 받아도 지우지 않고 들고 있다가 첫 수정 때 그 레포로 바꿔 보낸다. 다만 새 토막을 열지 않는 신호는, 마지막으로 새 토막을 연 뒤에 그 세션이 고친 것이 있으면(새 토막을 연 적이 없으면 언제 고쳤든) 들고 있지 않고 마지막으로 고친 저장소로 보낸다. 현재 폴더가 저장소 안인데 아직 그 레포를 묻지 않았으면 앞 레포로 보내지 말고 물은 답으로 정한다. 들고 있는 동안 뒤 토막은 막지 않는다. 들고 있던 토막을 다시 보낼 때는, 받아진 때 이미 들어 있던 줄 값 가운데 그 줄의 새 값이 뒤에 있는 것을 뺀다. 받아진 뒤에 실린 값은 한 번도 나간 적이 없으므로 뺀 것 없이 보낸다.
- `agent_id`가 있고 폴더나 브랜치가 B7에서 적은 임시 이름이면 그 세션이 일하는 폴더(마지막으로 옮겨 온 폴더나 마지막으로 고친 폴더)의 줄에 수정 시각만 올린다. 일하는 폴더가 같은 저장소가 아니면 줄에는 적지 않고 활동만 올린다.
- 셸 명령으로 고친 파일은 수정 훅에 안 잡힌다. Stop·StopFailure와 새 토막을 열기 직전에 보는 폴더마다 `editedSince(root, 턴 시작 시각)`를 불러, 새로 나온 것을 수정 훅과 똑같이 줄에 적는다. 턴이 시작되기 전부터 고쳐져 있던 파일은 세지 않는다. 같은 폴더에서 다른 세션이 작업 중이면 그 세션의 턴이 시작되기 전에 고친 것만 센다.
- 신호가 연 토막에 그 신호보다 이른 근거(수정 시각이나 내 커밋)만 든 줄 값이 있고 앞 토막에는 그 값이 없으면, 신호보다 늦은 근거가 든 새 값으로 덮지 않고 다음 토막을 연다(계약 사례 K44·K45). 새 토막을 연 훅이 git을 보는 사이에 온 수정은 신호 뒤의 것이므로, 신호 때까지의 값을 먼저 싣고 그 뒤의 값을 이어서 싣는다.
- 폴더가 없어졌으면 남은 저장소(공용 git 폴더)에 있는 그 브랜치의 기록에서 마지막으로 본 뒤의 커밋을 세고 수정 없음으로 싣는다. 공용 git 폴더도 바로 윗폴더도 안 보이면 지금 닿지 않는 것이므로 앞 값을 그대로 둔다.
- 활동은 훅이 **시작한** 시각이 더 늦을 때만 덮는다.
- 진행 수: `.superpowers/sdd/*/progress.md` 중 가장 최근 것, 서로 다른 `^(?:[-*] +)?Task (\d+): complete` ÷ 첫 줄 `plan: <경로>` 문서의 `^### Task \d+` 수, 시각은 파일의 mtime. 계획 문서를 못 찾거나 0이면 없음. 그 폴더의 진행 기록을 앞서 읽은 뒤(처음이면 이 폴더에서 일을 시작한 뒤)에 바뀐 것만 새로 싣고, 이미 실린 수는 그대로 둔다. 고친 파일이 새 브랜치 줄로 옮겨 가면 진행 수도 함께 옮긴다. `report_work`가 보고한 수는 그 세션이 마지막으로 고친 줄에 싣고, 고친 줄이 없으면 싣지 않는다.
- 문서 제목은 첫 `# ` 줄에서 끝의 `Implementation Plan`·`설계`·`구현 계획`을 뗀 것.
- 전송: `POST {server_url}/api/work-records/ingest/v1/snapshots`, 주소는 `https:`만(`localhost`·`127.0.0.1`은 `http:` 허용), `redirect: 'error'`, 5초, 20건·60KB씩 순서대로. `401` → 그 토큰의 해시를 적고 토큰이 바뀔 때까지 안 보냄. `404`·`429`·`5xx`·끊김 → 그대로 두고 끝. `400`·`413` → 한 건씩 다시 보내 걸린 건만 버림. `unknownRepos` → 하루 멈춤.
- `hook.js`는 `CLAUDE_CODE_ENTRYPOINT`가 `sdk-`로 시작하거나 `SYMPHONY_RECORD_OFF=1`이거나 주소·토큰이 비면 아무 파일도 만들지 않고 끝난다. 시작하자마자 20초(Interrupt 1초) 감시 타이머를 걸고, 어떤 오류에서도 표준 출력·표준 오류 없이 종료 코드 0이다.

`hooks.json`은 `{"type":"command","command":"node","args":["${CLAUDE_PLUGIN_ROOT}/scripts/hook.js"],"async":true}` 하나를 위 표의 사건에 건다. matcher: `UserPromptExpansion` `^superpowers:`, `PreToolUse` `AskUserQuestion`, `PostToolUse` `Edit|Write|NotebookEdit|Skill|AskUserQuestion|mcp__plugin_symphony-record_record__report_work`. `Interrupt`는 `async`를 붙이지 않는다.

- [ ] **Step 1:** `store.test.js`: `outbox.json`의 사례 전부, `깨진 상태 파일`(줄·상태·토막 각각 반쯤 잘린 JSON → 던지지 않고 순번은 앞보다 큼, `id`가 그대로라 폴더 표시가 같음), `동시에 쓰는 훅 20개`(자식 프로세스 20개 → 줄의 고친 파일 20개가 모두 남고 순번이 겹치지 않음), 낡은 잠금을 빼앗음, 30일 지난 토막을 버림.
- [ ] **Step 2:** `track.test.js`: 위 표의 줄마다 입력 하나 → 나온 신호. 여기에 `문서만 고치면 신호가 없다`, `셸로만 고치고 끝난 턴이면 줄이 생기고 수정이 남았다고 나간다`, `턴 전에 고쳐 둔 로컬 설정 파일은 세지 않는다`, `질문만 한 턴은 줄을 만들지 않는다`, `저장소 밖 파일은 무시`, `고친 파일이 남은 채 브랜치를 바꾸면 그 파일과 시각이 새 줄로 가고 앞 줄은 수정 없음`, `남은 파일이 없으면 시각도 옮기지 않는다`, `한 턴에 브랜치를 만들어 커밋하고 돌아오면 그 브랜치의 줄이 내 커밋과 함께 실리고 지금 줄은 수정 없음`(진짜 git으로, 보낸 적 없는 브랜치로), `세션 사이에 손으로 다른 브랜치에 커밋하고 돌아온 것도 다음 확인 때 실린다`, `구경만 한 브랜치는 싣지 않는다`, `폴더가 없어지면 수정 없음`, `늦게 끝난 앞 훅이 활동을 되돌리지 않는다`, `수정이 이어지면 작업 중의 시각이 올라간다`, `답 기다리는 중에 온 수정은 활동을 바꾸지 않는다`, `Stop보다 먼저 시작한 수정 훅은 쉬는 중을 되돌리지 않는다`, `배경 작업이 돌면 쉬는 중이 아니다`, `같은 턴에 커밋한 뒤 new_job·brainstorming이면 그 커밋이 새 신호 전의 줄 값으로 실린다`, `옆 세션이 확인한 줄도 session은 고친 세션`, `보고한 진행 수는 마지막으로 고친 줄에`, `카탈로그에 없는 폴더에서 한 인터뷰는 첫 수정 때 그 레포로 간다`, `하위 에이전트의 임시 worktree 수정은 새 줄을 만들지 않고 세션 폴더 줄의 수정 시각만 올린다`(B7이 "안 됨"이면 뺀다).
- [ ] **Step 3:** `send.test.js`(node `http` 서버): 순서·20건·60KB 나눔, 보내는 사이 바뀐 토막은 안 지움, 응답 코드별 동작, 넘겨주기(302)를 따라가지 않음, 본문에 멈춘 서버에서 5초 안에 끝남, 보낸 본문의 칸이 설계 §5.6 표의 이름뿐이고 파일 이름·경로·원격 주소·프롬프트에 심어 둔 표식이 없음.
- [ ] **Step 4:** `hook.test.js`(자식 프로세스): 빈 입력·깨진 JSON·모르는 사건·쓸 수 없는 보관 폴더·git 없음에서 모두 종료 코드 0·출력 없음, `sdk-ts`면 보관 폴더도 안 생김, 멈춘 서버에서 20초 안에 끝남, `Interrupt`는 1초 안이고 전송이 없음.
- [ ] **Step 5:** `node --test` FAIL → 구현 → PASS(Windows와 — CI에서 — Ubuntu).
- [ ] **Step 6:** 커밋 `feat: 기록 플러그인의 훅·보관함·전송`

---

### Task 16: 기록 도구, 점검, 설치

**Files:**
- Create: `P/mcp/server.js`, `P/.mcp.json`, `P/skills/check/SKILL.md`, `P/.claude-plugin/plugin.json`, `.claude-plugin/marketplace.json`, `P/README.md`
- Test: `P/test/mcp.test.js`, `P/test/manifest.test.js`

**Interfaces:**
- Consumes: Task 15의 `openStore`·`post`, Task 14의 `repoOf`·`repoHash`, Task 5의 `Snapshot.probe`
- Produces: 도구 `report_work`(입력은 설계 §5.6의 여섯, 모두 선택)와 `check`(입력 `folder?`)

- MCP는 줄마다 JSON-RPC 하나. `initialize`(클라이언트의 `protocolVersion`이 `2025-11-25`·`2025-06-18`·`2024-11-05`면 그대로, 아니면 `2025-11-25`)·`tools/list`·`tools/call`·`ping` `{}`, 모르는 요청은 바로 `-32601`, 알림에는 답하지 않는다. 표준 입력이 닫히면 끝난다.
- `report_work`는 입력을 저장하지 않고 `기록했습니다`만 답한다(훅이 보낸다). `steps_done > steps_total`이면 `isError`. 도구 설명은 설계 §5.6의 "Claude에게 주는 안내"를 그대로 옮긴다.
- `check`가 돌려주는 줄: 플러그인·Node 버전(18 미만이면 표시) · 서버 연결 · 토큰(맞음/거절/비어 있음) · 이 폴더의 레포(카탈로그에 있음/없음/원격을 셀 수 없음) · 못 보낸 토막 수와 가장 오래된 때 · 멈춘 레포. 레포 확인은 `items: []`, `probe: [해시]`로 묻고, 있으면 하루 멈춤을 푼다. 토큰·주소의 비밀 부분은 찍지 않는다.
- `plugin.json`: `name: symphony-record`, `version: 0.1.0`, `userConfig.server_url`·`userConfig.token`(`sensitive: true`) 각각 `type`·`title`·`description`. 훅에는 `CLAUDE_PLUGIN_OPTION_SERVER_URL`·`CLAUDE_PLUGIN_OPTION_TOKEN`으로 간다. MCP 서버는 이 둘을 받지 못하므로 `.mcp.json`의 `env`로 주소와 토큰을 모두 넘긴다(`${user_config.server_url}`, `${user_config.token}`). 같은 서버 항목에 `"alwaysLoad": true`를 둔다(없으면 도구가 지연 로드되어 Claude가 `report_work`를 스스로 부르지 않는다). `marketplace.json`: `name: symphony`, `owner.name: Symphony`, 플러그인 하나(`source: ./claude-plugin/symphony-record`).
- `SKILL.md`: `disable-model-invocation: true`, `allowed-tools: mcp__plugin_symphony-record_record__check`, 결과를 그대로 보여 주고 안 되는 줄마다 고치는 법을 한 줄로 말하라는 지시.
- `README.md`: 설치(등록 → 설치 `--scope user` → 주소·토큰 → `/symphony-record:check` → 관리 화면), 갱신, 끄기, 지우기, 보내는 값 표와 보내지 않는 것, **하지 말 것**(프로젝트 범위 설치, `claude mcp add`, 라이브 체크아웃을 마켓플레이스로 등록), 알아 둘 것: Windows에서는 토큰이 `~/.claude/.credentials.json`에 글 그대로 저장된다 — 새면 관리 화면에서 폐기한다 · 도구 권한 물음은 레포마다 한 번 나올 수 있고 사용자 설정의 허용 규칙으로 없앨 수 있다 · 예약 작업·다른 세션이 보낸 글도 "작업 중"으로 보인다 · 데스크톱 앱에서 `/reload-plugins`만으로는 도구가 붙지 않으니 새 세션을 연다.

- [ ] **Step 1:** `mcp.test.js`(자식 프로세스): 위 요청마다 답 모양, 모르는 요청(`server/discover`)에 바로 `-32601`, 한 덩어리에 두 줄·반 줄로 나뉜 입력, 입력이 닫히면 종료, `check`의 상태별 글(가짜 서버: 200·401·404·끊김), 답 어디에도 토큰이 없음.
- [ ] **Step 2:** `manifest.test.js`: 두 매니페스트·`hooks.json`·`.mcp.json`이 가리키는 파일이 실제로 있고, 훅 matcher의 도구 이름이 `mcp__plugin_{플러그인}_{서버}__{도구}`로 만든 이름과 같고, `version`이 `package.json`과 같고, `.mcp.json`에 `alwaysLoad: true`와 두 `env` 값이 있고, `P/`와 `.claude-plugin/` 전체에 사설 IP가 없고, `P/contract/`와 `P/test/`를 뺀 나머지에 `http://`(localhost·127.0.0.1 제외)와 `swr_`로 시작하는 실제 모양의 토큰이 없다(두 폴더의 토큰은 `FAKE`가 든 지어낸 값만 쓴다).
- [ ] **Step 3:** FAIL → 구현 → PASS. `claude plugin validate . --strict`와 `claude plugin validate claude-plugin/symphony-record --strict` 통과.
- [ ] **Step 4:** 커밋 `feat: 기록 도구와 점검 명령, 플러그인 설치 정보`

---

### Task 17: 문서, 전체 확인, 켜기

**Files:**
- Modify: `CLAUDE.md`(`## 핵심 설계 제약`·`## 자주 보는 코드`·`## 환경 메모`에 한 덩어리씩 — 스위치, 배포 순서, 되돌리기, 직접 작업이 빠지는 조회, 잠금 순서, 계약 파일), `README.md`(기능 한 줄 + 플러그인 README 링크), `F/scripts/hydration-smoke.mjs`(34·66·83·187·200: 직접 작업 두 장과 종료 한 장, `/admin/work-record-devices` 경로와 목)

**Interfaces:**
- Consumes: 앞의 모든 작업

- [ ] **Step 1:** 문서와 스모크 목을 고치고 `npm run build && npm run test:hydration` → 하이드레이션 경고 0건, `목 응답이 없어 null로 답한 API` 줄에 새 주소가 없음.
- [ ] **Step 2:** 전체 시험: `./gradlew test --no-daemon`, `npx vitest run` + `npm run typecheck`, `node --test`(플러그인). DB 시험은 이 PC에서 임시 PostgreSQL로 한 번 돌리고 결과 수를 적는다(건너뜀 0).
- [ ] **Step 3:** **V56을 실제 백업에:** 최근 백업의 `postgres.dump`를 임시 PostgreSQL(포트 55432, 라이브 서버가 아님)에 복원하고 이 브랜치의 API를 `WORK_RECORD_ENABLED=true`·다른 포트로 띄운다. 기동 성공, 기존 작업 수·상태별 수·`task_queue_stats`가 V56 전후로 같음, 꾸며 낸 신호로 카드가 생기고 지워짐을 본다. 끝나면 서버를 내리고 폴더째 지운다(고객 자료가 든 사본이다).
- [ ] **Step 4:** 공개 저장소 점검: `git diff origin/main --name-only`의 파일에서 사내 주소·사이트 이름·사용자 경로·토큰 모양을 찾는다 → 시험·계약 파일의 지어낸 예시(`FAKE`가 든 값) 말고 0건.
- [ ] **Step 5:** 커밋 `docs: 직접 작업 기록 안내와 화면 점검 경로`
- [ ] **Step 6:** 여기서 멈추고 사용자에게 push·PR을 묻는다. PR에서 `Claude plugin (node test)`는 필수 체크가 아니므로 초록을 눈으로 확인한 뒤 병합한다. 병합 직전에 `origin/main`의 가장 큰 마이그레이션 번호를 다시 본다.
- [ ] **Step 7:** (승인마다 따로) 켜기: ① API(V56, 스위치 꺼진 채) → 기동 로그 `직접 작업 완료 판정: 꺼짐(설정 off)` ② 프론트 재빌드 ③ 카탈로그에서 기본 브랜치 칸이 빈 레포를 관리 화면에서 채우고(빈 채로 두면 GitLab이 답하지 않는 동안 그 레포의 기록이 그 PC의 전송을 붙잡는다), `public.env`에 `WORK_RECORD_ENABLED=true`, API만 재기동 ④ 이 PC 토큰 발급·설치·점검 ⑤ 실제 확인 세 가지: main에 바로 올리는 일 하나, 브랜치 + MR 하나, 자동 작업 하나(카드가 안 생김) ⑥ 다른 PC는 `node -v` 확인 뒤 같은 순서. 이때 B9의 다른 PC 부분과 B10을 확인해 Task 1의 결과 문서에 적고, 안 되면 그 줄의 "안 되면" 칸대로 한다.
- [ ] **Step 8:** 되돌리기: 스위치를 끄고 API 재기동(카드는 보이고 신호는 404로 PC에 쌓인다). **API를 V56 이전으로 되돌리기 전에** 끝나지 않은 직접 작업을 먼저 지운다. 한 트랜잭션에서 이 순서로 한다(바꾸면 첫 문장의 조건에 걸리는 행이 없어 열쇠가 남는다): `UPDATE com.work_record SET card_key = NULL WHERE task_id IN (SELECT id FROM com.task WHERE record_only AND status <> '작업종료' AND deleted_at IS NULL);` → `UPDATE com.task SET deleted_at = now() WHERE record_only AND status <> '작업종료' AND deleted_at IS NULL;` — 옛 API는 이 카드를 보통 작업으로 본다.

---

## 부록 A. 하루 흐름 표

표는 이 계획 옆의 `2026-12-26-direct-work-record-flows.txt`(61줄)다. Task 7이 `src/test/resources/workrecord/day-flows.txt`로 옮긴다. 구현하며 찾은 빈틈을 지키는 흐름 41개는 덤 표 `2026-12-26-direct-work-record-flows-more.txt`에 있고 함께 옮긴다. 한 줄은 `번호 이름 | 문장들 | 기대`이고 문법은 Task 7에 있다.

| 번호 | 다루는 것 |
|---|---|
| 01~10-3 | 하루의 보통 흐름, 새 인터뷰·새 일, 두 PC, 계획을 새 세션에서, 다시 열기·바로잡기 |
| 11~21 | 안 올린 커밋, 되돌린 수정, 커밋 전 브랜치, 한 턴에 두 일, 계획 이어받기, 두 폴더, MR 대기 중 다른 일 |
| 31~41 | 늦게 온 수정, 섞인 수정, 지운 카드, 남은 진행 기록, 두 PC와 바로잡기, 세션 활동, 14일 |
| 42~44 | 60분 조건, 기준 시각 올리기, 놓은 카드 |
| 51~57 | 끊겼다 다시 이어진 PC — 토막의 순서와 줄마다의 순번 |
| 58, 33-2, 36-2 | 계획을 쓰며 찾은 구멍 셋(설계 §12) |
| 59~66 | 대조 검토에서 찾은 구멍 — 늦게 온 보고, 사람이 손댄 카드, 지운 기억, 자기 일을 하던 세션의 계획 실행 |

표는 시험용 모형으로 확인했다. 처음 53개는 따로 만든 모형 둘이, 나중에 더한 59~66번과 그때 바꾼 규칙은 그중 하나가 확인했다. 제품 코드로 확인한 것은 아직 없다. 61개 모두 기대와 같고, 규칙 23개를 하나씩 망가뜨리면 표나 `CardRulesTest`에 적은 사례 가운데 하나 이상이 실패한다. 문장을 무작위로 이은 순서도 돌려 본다. 처음에 "4만 8천 개"라고 적은 것은 틀렸다. 난수식이 짧게 되풀이돼 실제로는 돌릴 때마다 서로 다른 순서가 200~300개뿐이었다. 난수식을 고쳐 다시 돌리다 계획을 이어받은 카드의 구멍을 찾아 고쳤다(설계 §12 끝). 고친 뒤 서로 다른 순서 6만 개에서 열쇠가 겹치거나, 같은 신호를 두 번 받아 결과가 달라지거나, 수정이 남은 카드가 열쇠를 놓거나, 커밋 안 한 수정이 어느 카드에도 없거나 두 카드에 있는 일이 없었다.
