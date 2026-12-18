# 인터뷰 서비스 여러 PC 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 원격 PC 2대의 인터뷰 서비스도 질문 세션을 가져가 답하게 한다. 이어 묻기는 첫 턴을 잡은 PC에 고정하고, 그 PC가 사라지면 다른 PC가 앞 문답을 붙여 이어받는다.

**Architecture:**
- **API:** claim에 종류 필터, 세션 고정, 이어받기, 같은 PC 판정(루프백)을 더한다. claim 순번(`claim_seq`)으로 늦은 보고를 거른다. 원격용 첨부 내려받기, 정리 후보, 세션 단위 DB 토큰을 연다.
- **인터뷰 서비스:** 원격 claim이면 경로를 자기 루트로 바꾸고(첨부는 내려받음), DB 도구는 API를 거치는 프록시 MCP를 쓴다. 남은 메모리를 보고 claim하고, 매일 자기 폴더를 정리한다.

**Tech Stack:** Spring Boot(Java 21, JPA, Flyway), Node 22 + TypeScript + Claude Agent SDK, vitest, JUnit 5 + Mockito(+ Testcontainers는 CI).

**Spec:** `docs/superpowers/specs/2026-12-18-interview-multi-pc-design.md`

## Global Constraints

- 파라미터 없는 claim(`claim?workerId=`만)과 루프백에서 온 claim은 지금과 같은 결과를 낸다. API PC 인터뷰 서비스는 설정을 바꾸지 않는다.
- 이어받기 기준: 고정 워커의 `worker_heartbeat.last_seen_at`이 **10분** 넘게 없거나 행이 없음. API 기동 뒤 **10분**은 이어받기를 하지 않는다. 설정 `app.interview.takeover-heartbeat-minutes: 10`이 두 값을 함께 정한다.
- 앞 문답 상한은 **40,000자**다. 첫 질문(`description`)은 항상 남기고 가운데부터 버린다.
- 답변 도중 두절은 실패가 아니라 대기로 되돌린다. 재큐 한도는 기존 `MAX_RESTART_RELEASES = 2`(턴당)와 횟수 칸을 같이 쓴다. `running-dead-seconds` 600과 `queued-ttl-minutes` 60은 바꾸지 않는다.
- 안내 문구(스펙 §5.3 그대로):
  - 이어받기: `이전 PC가 응답하지 않아 다른 PC가 앞 문답을 이어받아 답합니다. 앞에서 읽은 파일·도구 결과는 다시 확인합니다.`
  - 질문 두절 재큐: `답변 중이던 PC가 응답하지 않아 다시 대기합니다. 다른 PC가 앞 문답을 이어받아 답할 수 있습니다.`
- 원격 claim(루프백 아님)에는 평문 DB 접속정보(`dbConnections`)를 싣지 않는다. 토큰 평문은 로그·예외·응답 로그에 남기지 않는다.
- 원격 초기값: Windows `INTERVIEW_KINDS=QUESTION`, `INTERVIEW_CONCURRENCY=2`, `INTERVIEW_MIN_FREE_MB=2048`. Mac은 `QUESTION`, `1`, `1536`.
- 원격 정리 보존 기간은 7일이다(`app.interview.checkout-cleanup.retention-days`와 같은 값).
- 공개 저장소다. 코드·문서·시험에 실제 IP, 고객사 이름, 사용자 이름이 든 경로를 넣지 않는다.
- Java 빌드·시험은 이 worktree에서만, `./gradlew … --no-daemon`으로 돌린다. `gradlew --stop`은 금지다. Testcontainers 시험은 이 PC에서 건너뛰고 CI가 돌린다.
- 마이그레이션은 `V54__interview_multi_pc.sql`이다. 병합 직전에 `origin/main`의 최대 번호를 다시 확인한다.
- 프론트·워커(Java·Rust)는 바꾸지 않는다.

**계획에서 정한 것(스펙이 열어 둔 것)**
- 이어받기 때 새 `priorTurns` 필드를 만들지 않는다. claim은 이미 `description`·`turns`·`lastAnswer`를 싣고 있다. API는 `takeover: true` 표지만 주고, 러너가 앞 대화를 조립한다.
- 이어받기 기록은 새 열 대신 system/note 턴(이어받기 안내 문구)으로 남긴다.
- 이어받기는 **QUESTION 세션만** 한다. 작업 인터뷰는 원격에서 받지 않으므로(스펙 §10.1) 받을 다른 PC가 없다. 원격에서 작업 인터뷰를 켤 때 다시 다룬다(Task 10 문서에 적는다).
- 루프백이 아닌 claim은 `remoteReady=true`를 보낼 때만 세션을 받는다. `INTERVIEW_WORK_ROOT`가 없는 원격 서비스나 옛 버전 서비스가 질문을 가져가 줄줄이 실패시키는 것을 막는다. 스펙 §5.1의 "턴 실패"보다 안전하다.
- 원격 첨부 사본은 짧은 이름 `{root}/_attachments/{세션}/{첨부 id}/{part}{확장자}`로 둔다. 원본 이름은 프롬프트의 `fileName`에만 남는다. Windows 260자 한도 때문이다.

## Review Focus

1. **원격 서비스가 `INTERVIEW_WORK_ROOT` 없이 떴다.** 질문을 가져가 실패시키면 안 되고, 세션은 대기에 남아야 한다. Task 2에서 시험한다: 루프백 아님 + `remoteReady` 없음이면 204.
2. **API가 10분 넘게 꺼졌다 켜졌다.** 모든 하트비트가 낡아 보여도 살아 있는 PC의 세션을 이어받으면 안 된다. Task 2에서 기동 유예를 시험한다.
3. **긴 한글 이름의 첨부**(경로 260자 근처). 원격 사본 경로 길이가 원본 이름과 무관해야 한다. Task 7에서 시험한다.
4. **고정된 PC가 살아 있지만 바쁘다**(Mac 동시 1). 다른 PC가 그 이어 묻기를 가져가면 안 된다. Task 2에서 시험한다: 하트비트가 신선하면 남이 못 가져감.
5. **원격 정리가 루트 밖이나 진행 중 세션을 지운다.** 경로 모양 검사, 그리고 진행 중이고 고정이 자기인 세션 제외를 Task 4·Task 7에서 시험한다.

## 작업 환경

- worktree: `.claude/worktrees/interview-multi-pc`, 브랜치 `feat/interview-multi-pc`
- 인터뷰 서비스 `node_modules`가 없으면 설치하지 말고, 라이브 체크아웃 쪽 `netismaker-interview-service\node_modules`로 정션을 만든다. 정션은 worktree를 지우기 전에 `[System.IO.Directory]::Delete(<정션 경로>, $false)`로 먼저 끊는다.
- 시험 명령
  - Java: `./gradlew test --tests '<패턴>' --no-daemon`
  - TS: `cd netismaker-interview-service && npx vitest run test/<파일>.test.ts`
  - 타입: `npx tsc --noEmit`

---

### Task 1: 고정 열·claim 순번·늦은 보고 거르기 (API)

**Files:**
- Create: `src/main/resources/db/migration/V54__interview_multi_pc.sql`
- Modify: `src/main/java/com/hamonsoft/netismaker/entity/InterviewSession.java`
- Modify: `src/main/java/com/hamonsoft/netismaker/service/InterviewService.java`(`claim`, `requireWorker`, `heartbeat`, `recordQuestion`, `recordPlan`, `failFromWorker`)
- Modify: `src/main/java/com/hamonsoft/netismaker/service/InterviewMockupService.java`(`upload`), `service/DeployToolService.java`(`check`)
- Modify: `controller/InterviewWorkerController.java`, `controller/InterviewMockupWorkerController.java`, `controller/DeployToolWorkerController.java`
- Modify: `dto/InterviewClaimResponse.java`
- Test: `src/test/java/com/hamonsoft/netismaker/service/InterviewServiceClaimSeqTest.java`(Mockito, `InterviewServiceRestartTest`와 같은 구성)

**Interfaces:**
- Produces:
  - 열: `pinned_worker_id VARCHAR(50) NULL`, `claim_seq INTEGER NOT NULL DEFAULT 0`, `db_mcp_token_hash VARCHAR(64) NULL`(Task 5에서 씀). `db_mcp_token_hash`에는 `WHERE … IS NOT NULL` 부분 유일 인덱스를 둔다.
  - 엔티티 getter/setter: `getPinnedWorkerId()`, `getClaimSeq()`, `getDbMcpTokenHash()`
  - `static void InterviewService.requireWorker(InterviewSession s, String workerId, Integer claimSeq)`. 기존 2인자 버전은 `claimSeq=null`로 위임한다.
  - `InterviewClaimResponse.claimSeq`(int)
  - 보고 엔드포인트 모두 `@RequestParam(required = false) Integer claimSeq`를 받는다: question·plan·heartbeat·fail·mockups·deploy-tools.

- [ ] **Step 1: 실패하는 시험 작성** — `InterviewServiceClaimSeqTest`
  - `claim_increments_seq_and_pins_worker`: QUEUED 세션(`claimSeq=0`)을 `claim("w1")` → 응답 `claimSeq()==1`, 세션 `getPinnedWorkerId()=="w1"`.
  - `report_with_stale_claim_seq_is_409`: RUNNING, `workerId="w1"`, `claimSeq=2`인 세션에 `recordQuestion(id, "w1", 1, req)` → `TaskException`(409), 메시지에 `지난 claim의 보고입니다` 포함.
  - `report_without_claim_seq_is_accepted`: 같은 세션에 `claimSeq=null`이면 지금처럼 통과한다(롤아웃 중 옛 서비스 호환).
  - `heartbeat_on_queued_session_is_409`: QUEUED(`workerId=null`) 세션에 `heartbeat(id, "w1", null)` → 409. 지금은 `requireWorker`가 null을 통과시켜 `touch`된다.
- [ ] **Step 2: 실패 확인** — `./gradlew test --tests '*InterviewServiceClaimSeqTest' --no-daemon` → 컴파일 실패 또는 FAIL
- [ ] **Step 3: 구현**
  - **마이그레이션 V54:** 위 열 셋과 인덱스를 추가만 한다.
  - **`claim`:** `s.setClaimSeq(s.getClaimSeq() + 1)`, `s.setPinnedWorkerId(workerId)`를 하고 응답에 `claimSeq`를 싣는다.
  - **`requireWorker` 3인자:** 기존 검사 뒤에 `claimSeq != null && claimSeq != s.getClaimSeq()`이면 `TaskException.conflict("지난 claim의 보고입니다 (현재 " + s.getClaimSeq() + ")")`.
  - **`heartbeat`:** 상태가 RUNNING이 아니면 409.
  - **서비스 메서드 시그니처:** 다섯 보고 메서드(`recordQuestion`·`recordPlan`·`heartbeat`·`failFromWorker`·목업 `upload`)와 배포 도구 `check`에 `Integer claimSeq`를 `workerId` 바로 뒤 인자로 더하고 컨트롤러에서 넘긴다. 기존 호출처·시험은 `null`을 넘긴다.
- [ ] **Step 4: 통과 확인** — 같은 명령 + `./gradlew test --tests '*Interview*' --tests '*DeployTool*' --no-daemon` → PASS(Testcontainers 제외)
- [ ] **Step 5: 커밋** — `feat: 인터뷰 세션 고정 열·claim 순번으로 늦은 보고 거르기`

### Task 2: claim 종류 필터·고정·이어받기·같은 PC 판정 (API)

**Files:**
- Create: `src/main/java/com/hamonsoft/netismaker/util/LoopbackAddresses.java`
- Modify: `repository/InterviewSessionRepository.java`(`findClaimableForUpdateSkipLocked`)
- Modify: `service/InterviewService.java`(`claim`), `service/InterviewWorkPaths.java`(`localKeyFor`)
- Modify: `controller/InterviewWorkerController.java`(`claim`), `dto/InterviewClaimResponse.java`
- Modify: `src/main/resources/application.yml`(`app.interview.takeover-heartbeat-minutes: 10`)
- Test: `src/test/java/com/hamonsoft/netismaker/service/InterviewClaimPinningIntegrationTest.java`(Testcontainers, `InterviewServiceClaimRenderWaitIntegrationTest`와 같은 구성)
- Test: `src/test/java/com/hamonsoft/netismaker/controller/InterviewWorkerControllerSameHostTest.java`(Mockito)
- Test: `src/test/java/com/hamonsoft/netismaker/util/LoopbackAddressesTest.java`

**Interfaces:**
- Consumes: Task 1의 `pinnedWorkerId`, `claimSeq`
- Produces:
  - `static boolean LoopbackAddresses.isLoopback(String remoteAddr)`: `127.0.0.1`, `::1`, `0:0:0:0:0:0:0:1` → true. null·빈 값·호스트 이름 → false. DNS 조회는 하지 않는다.
  - `Optional<InterviewClaimResponse> InterviewService.claim(String workerId, Set<InterviewKind> kinds, boolean sameHost)`. 기존 `claim(String)`은 `(workerId, EnumSet.allOf(InterviewKind.class), true)`로 위임한다.
  - `String InterviewWorkPaths.localKeyFor(String githubRepo, String gitUrl)`: `workDirFor`가 쓰는 키(`_/` 방어 포함)를 그대로 돌려주고, `workDirFor`도 이것을 쓴다.
  - `InterviewClaimResponse` 새 필드: `boolean sameHost`, `String localKey`, `boolean takeover`
  - `public static final String TAKEOVER_NOTE`(Global Constraints 문구)

- [ ] **Step 1: 실패하는 시험 작성**
  - `LoopbackAddressesTest`: 위 다섯 값의 판정.
  - `InterviewClaimPinningIntegrationTest`(질문 세션 `claude_session_id="c1"`, `pinned_worker_id="a"`, QUEUED)
    - `pinned_follow_up_goes_only_to_pinned_worker`: `a`의 하트비트가 신선하면 `claim("b", all, false)`는 빈 값, `claim("a", all, false)`는 이 세션.
    - `first_turn_goes_to_anyone`: `claude_session_id=null` 세션은 `claim("b", all, false)`가 가져간다.
    - `legacy_unpinned_follow_up_only_same_host`: `pinned_worker_id=null` + `claude_session_id="c1"`이면 `sameHost=false`는 빈 값, `sameHost=true`는 가져간다.
    - `takeover_after_stale_heartbeat`: `a`의 `last_seen_at`이 11분 전이면 `claim("b", all, false)`가 가져간다. 응답 `takeover()==true`, `claudeSessionId()==null`. 세션 `pinned_worker_id=="b"`, 마지막 턴은 system/note `TAKEOVER_NOTE`.
    - `no_takeover_during_startup_grace`: 서비스 기동 시각을 지금으로 두면(시계 주입) 위 조건에서도 빈 값.
    - `takeover_only_for_question`: 같은 조건의 INTERVIEW 세션은 `b`가 못 가져간다.
    - `kinds_filter`: `kinds={QUESTION}`이면 INTERVIEW 세션을 건너뛴다.
  - `InterviewWorkerControllerSameHostTest`
    - `loopback_claim_is_same_host_and_carries_db`: `remoteAddr=127.0.0.1` → `service.claim(w, all, true)`를 부르고, `withDb`가 실린다.
    - `remote_claim_without_remote_ready_gets_204`: `remoteAddr=192.0.2.10`, `remoteReady` 없음 → 204, `service.claim`을 부르지 않는다.
    - `remote_claim_has_no_plain_db`: `remoteAddr=192.0.2.10`, `remoteReady=true` → 응답 `dbConnections()` 빈 목록, `sameHost()==false`.
    - `unknown_kind_is_400`: `kinds=FOO` → 400.
    - `takeover_pushes_note`: 응답 `takeover()==true`면 `interviewStream.pushNote(id, seq, TAKEOVER_NOTE)`를 부른다(마지막 system/note 턴의 seq).
- [ ] **Step 2: 실패 확인** — `./gradlew test --tests '*LoopbackAddressesTest' --tests '*InterviewWorkerControllerSameHostTest' --no-daemon` → FAIL. 통합 시험은 CI에서만 돈다.
- [ ] **Step 3: 구현**
  - **저장소 쿼리:** `findClaimableForUpdateSkipLocked(renderWaitCutoff, kinds, workerId, sameHost, takeoverAllowed, heartbeatCutoff, pageable)`. 기존 조건에 더하는 JPQL 조건:

    ```
    AND s.kind IN :kinds
    AND ( s.claudeSessionId IS NULL
       OR s.pinnedWorkerId = :workerId
       OR (s.pinnedWorkerId IS NULL AND :sameHost = true)
       OR (:takeoverAllowed = true
           AND s.kind = com.hamonsoft.netismaker.entity.InterviewKind.QUESTION
           AND s.pinnedWorkerId IS NOT NULL
           AND NOT EXISTS (SELECT h.workerId FROM WorkerHeartbeat h
                           WHERE h.workerId = s.pinnedWorkerId AND h.lastSeenAt > :heartbeatCutoff)) )
    ```

  - **`InterviewService.claim`:**
    - `takeoverAllowed = now ≥ 기동 시각 + takeover-heartbeat-minutes`. 기동 시각은 생성 때의 `Clock` 값이다. `InterviewService`에 `Clock`이 없으면 `setClock(Clock)` 세터(기본 `Clock.systemDefaultZone()`)를 더해 시험에서 주입한다.
    - `heartbeatCutoff = now - takeover-heartbeat-minutes`.
    - claim한 세션의 `claudeSessionId != null`이고 고정 워커가 있으며 요청 워커와 다르면 이어받기다: `claudeSessionId`를 비우고 `appendSystemNote(TAKEOVER_NOTE)`, 응답 `takeover=true`.
    - 응답에 `localKey = workPaths.localKeyFor(...)`, `sameHost`를 싣는다.
  - **컨트롤러 `claim`:** `@RequestParam(required=false) String kinds`, `@RequestParam(required=false) Boolean remoteReady`, `HttpServletRequest`를 받는다.
    - `kinds`는 쉼표로 나눠 `InterviewKind.valueOf`(대소문자 무시)로 읽고, 모르는 값은 400이다.
    - `sameHost = LoopbackAddresses.isLoopback(req.getRemoteAddr())`.
    - `sameHost`가 거짓이고 `remoteReady`가 참이 아니면 204를 주고 경고를 한 번 남긴다(워커 id별).
    - `sameHost`가 거짓이면 `withDb`를 건너뛴다(Task 5가 원격 DB를 채운다).
    - 이어받기 응답이면 note를 push한다.
- [ ] **Step 4: 통과 확인** — Step 2 명령 + `./gradlew test --tests '*InterviewWorkerController*' --tests '*InterviewWorkPathsTest' --no-daemon` → PASS
- [ ] **Step 5: 커밋** — `feat: 인터뷰 claim에 종류·고정·이어받기·같은 PC 판정`

### Task 3: 답변 도중 두절 → 대기로 재큐 (API)

**Files:**
- Modify: `service/InterviewService.java`(`releaseForRestart` 리팩터, 새 `requeueDead`)
- Modify: `service/InterviewStaleRecoveryJob.java`(1b 블록)
- Test: `service/InterviewServiceRestartTest.java`(추가), `service/InterviewStaleRecoveryJobTest.java`(기대 변경)

**Interfaces:**
- Consumes: Task 1의 `pinnedWorkerId`(그대로 둠)
- Produces:
  - `Optional<RestartOutcome> InterviewService.requeueDead(Long sessionId)`: RUNNING이 아니면 empty.
  - `public static final String DEAD_REQUEUE_NOTE_QUESTION`(Global Constraints 문구)
  - `public static final String DEAD_REQUEUE_NOTE_INTERVIEW = "인터뷰를 진행하던 PC가 응답하지 않아 다시 대기합니다."`

- [ ] **Step 1: 실패하는 시험 작성**
  - `InterviewServiceRestartTest.requeueDead_requeues_and_keeps_pin`: RUNNING, `pinned="a"`, `claudeSessionId="c1"`, `restartRequeueCount=0` → QUEUED, `workerId==null`, `pinned=="a"`, `claudeSessionId=="c1"`, count 1, 질문 세션이면 note 내용이 `DEAD_REQUEUE_NOTE_QUESTION`.
  - `requeueDead_fails_when_exhausted`: count 2 → FAILED. note에 `자동 재개 2회 소진` 포함.
  - `InterviewStaleRecoveryJobTest`: 하트비트 두절 세션에 `interviewService.fail`이 아니라 `requeueDead`를 부르고, 재큐면 `pushNote` + `pushStatus(QUEUED)`를 하고 `finish`는 부르지 않는다. 소진이면 지금처럼 FAILED push + `finish`.
- [ ] **Step 2: 실패 확인** — `./gradlew test --tests '*InterviewServiceRestartTest' --tests '*InterviewStaleRecoveryJobTest' --no-daemon` → FAIL
- [ ] **Step 3: 구현**
  - `releaseForRestart`의 본문(카운트 확인 → QUEUED·`workerId`/`claimedAt` 비움·count+1·touch, 소진이면 `doFail`)을 `private Optional<RestartOutcome> requeue(InterviewSession s, String actor, String note, String exhaustedReason)`로 뽑는다.
  - `releaseForRestart`는 워커 일치 검사 뒤 이것을 부르고, `requeueDead`는 RUNNING 검사 뒤 부른다.
  - 두절 재큐도 목업 정리·작업 미러는 `releaseForRestart`와 같다.
  - 소진 사유: `"heartbeat 두절(" + runningDeadSeconds + "초) — 자동 재개 " + MAX_RESTART_RELEASES + "회 소진"`.
- [ ] **Step 4: 통과 확인** — 같은 명령 → PASS
- [ ] **Step 5: 커밋** — `feat: 인터뷰 턴 하트비트 두절은 실패 대신 대기로 재큐`

### Task 4: 원격용 첨부 내려받기·정리 후보 (API)

**Files:**
- Modify: `service/InterviewService.java`(새 `attachmentFile`, `cleanupCandidates`)
- Modify: `service/InterviewCheckoutCleanupPlanner.java`(공개 판정 함수 추가)
- Modify: `controller/InterviewWorkerController.java`
- Test: `service/InterviewServiceRemoteFilesTest.java`(Mockito), `service/InterviewCheckoutCleanupPlannerTest.java`(추가)

**Interfaces:**
- Consumes: Task 1의 `requireWorker(s, w, claimSeq)`, `pinnedWorkerId`
- Produces:
  - `GET /worker/interviews/{id}/attachments/{attachmentId}/{part}?workerId=&claimSeq=`(`claimSeq` 필수) → 파일 바이트(`application/octet-stream`, `Content-Length`).
    - `part`는 `original`, `text`, `slide-{n}`, `media-{n}`이다. `n`은 1부터 센다.
  - `Path InterviewService.attachmentFile(Long sessionId, String workerId, int claimSeq, long attachmentId, String part)`
    - 세션이 RUNNING이 아니면 409.
    - `requireWorker` 실패 → 409.
    - 그 세션 claim에 실리는 첨부(`attachmentRefsFor(s)`와 `turnAttachmentsFor(s)`의 모든 값)에 없는 id → 404.
    - part 범위 밖이거나 파일이 없으면 404.
    - 경로가 첨부 루트(`app.attachment.dir`) 밖이면 404.
  - `POST /worker/interviews/cleanup-candidates?workerId=` 바디 `{"sessionIds":[…]}`(최대 1000개, 넘으면 400) → `{"deletable":[…]}`
  - `List<Long> InterviewService.cleanupCandidates(String workerId, List<Long> sessionIds)`
  - `static boolean InterviewCheckoutCleanupPlanner.remoteDeletable(long sessionId, SessionRow row /*null=행 없음*/, String pinnedWorkerId, String workerId, Long maxSessionId, Instant now, Duration retention)`

- [ ] **Step 1: 실패하는 시험 작성**
  - `InterviewCheckoutCleanupPlannerTest.remoteDeletable`(표 형태 시험)
    - 고정이 다른 워커 → true(상태 무관)
    - 고정이 자기이고 RUNNING·QUEUED·AWAITING_INPUT → false
    - 고정이 자기이고 CANCELLED 8일 전 → true, 6일 전 → false
    - 행 없음 + `id ≤ maxId` → true, `id > maxId` → false
  - `InterviewServiceRemoteFilesTest`
    - `attachmentFile_returns_slide_path`: 질문 첨부(id 7, 슬라이드 2장) → `slide-2`는 두 번째 경로.
    - `attachmentFile_other_session_is_404`: 다른 세션의 첨부 id → 404.
    - `attachmentFile_wrong_claim_seq_is_409`
    - `attachmentFile_not_running_is_409`
    - `attachmentFile_out_of_range_is_404`: `slide-3`(2장뿐), `media-0`
- [ ] **Step 2: 실패 확인** — `./gradlew test --tests '*InterviewCheckoutCleanupPlannerTest' --tests '*InterviewServiceRemoteFilesTest' --no-daemon` → FAIL
- [ ] **Step 3: 구현**
  - `attachmentFile`은 claim과 같은 private 계산(`attachmentRefsFor`·`turnAttachmentsFor`)을 재사용한다. 경로 계산을 둘로 만들지 않는다.
  - `cleanupCandidates`는 세션 상태를 500개씩 IN 조회하고 테이블 최대 id를 한 번 읽어 `remoteDeletable`로 거른다.
- [ ] **Step 4: 통과 확인** — 같은 명령 → PASS
- [ ] **Step 5: 커밋** — `feat: 원격 인터뷰용 첨부 내려받기·정리 후보 API`

### Task 5: 세션 단위 DB 토큰 (API)

**Files:**
- Create: `src/main/java/com/hamonsoft/netismaker/dbmcp/SessionDbMcpTokens.java`
- Modify: `repository/InterviewSessionRepository.java`(`findByDbMcpTokenHash`)
- Modify: `controller/DbMcpController.java`, `controller/InterviewWorkerController.java`(`withRemoteDb`), `dto/InterviewClaimResponse.java`
- Test: `dbmcp/SessionDbMcpTokensTest.java`, `controller/DbMcpControllerSessionTokenTest.java`

**Interfaces:**
- Consumes: Task 1의 `db_mcp_token_hash`, Task 2의 `sameHost`
- Produces:
  - `String SessionDbMcpTokens.issue(Long sessionId)`: 32바이트 무작위 base64url 평문을 돌려주고 sha256 hex를 세션에 저장한다. 자체 트랜잭션이다.
  - `Optional<InterviewSession> SessionDbMcpTokens.authenticate(String token)`: 해시가 일치하고 상태가 RUNNING일 때만.
  - `InterviewClaimResponse.RemoteDb(String token, List<RemoteDbRef> connections)`, `RemoteDbRef(long connectionId, String serverName, String label, String dbType)`. 필드 이름은 `dbMcp`이고, 원격 + DB 연결이 있을 때만 non-null이다.

- [ ] **Step 1: 실패하는 시험 작성**
  - `SessionDbMcpTokensTest`
    - 발급한 토큰으로 RUNNING 세션 인증 성공
    - 세션이 AWAITING_INPUT이 되면 실패
    - 새로 발급하면 옛 토큰 실패
  - `DbMcpControllerSessionTokenTest`
    - 세션 토큰으로 `tools/list` → `query`·`list_tables`·`describe_table`만 있고 `execute`는 없다.
    - `tools/call execute` → `isError=true`, 실행기를 부르지 않는다.
    - 세션이 고르지 않은 연결 id → 404.
    - 작업 토큰 경로는 기존 시험이 그대로 통과한다.
  - `InterviewWorkerControllerSameHostTest`에 추가: `remote_claim_with_db_gets_token_not_password`
    - 원격 + `dbConnectionIds=[3]` → `dbMcp().connections()`에 `connectionId=3`·`serverName="db-3"`이 있다.
    - `dbConnections()`는 빈 목록이다.
    - 응답 JSON 어디에도 비밀번호 문자열이 없다.
- [ ] **Step 2: 실패 확인** — `./gradlew test --tests '*SessionDbMcpTokensTest' --tests '*DbMcpControllerSessionTokenTest' --tests '*InterviewWorkerControllerSameHostTest' --no-daemon` → FAIL
- [ ] **Step 3: 구현**
  - `DbMcpController.handle`: 작업 토큰 인증이 비면 세션 토큰을 시도한다. 세션 경로는 `tools.toolDefinitions(label, false)`와 `readTool`만 쓰고, `execute`는 `읽기 전용 도구입니다` 오류 결과를 돌려준다.
  - 로그는 기존 줄과 같은 모양으로 `session=` 키를 쓴다.
  - `withRemoteDb`: `resolveForClaim` 결과에서 이름·종류만 옮긴다. `connectionId`는 `serverName`에서 `DbConnectionService.SERVER_PREFIX`를 뗀 값이고, 공지(`dbNotices`)는 그대로다. 토큰 발급 실패는 `withDb` 실패와 같은 안내로 처리한다.
- [ ] **Step 4: 통과 확인** — 같은 명령 + `./gradlew test --tests '*DbMcp*' --no-daemon` → PASS
- [ ] **Step 5: 커밋** — `feat: 원격 인터뷰용 세션 단위 읽기 전용 DB 토큰`

### Task 6: 설정·메모리 확인·종류·claim 순번·소유 상실 (인터뷰 서비스)

**Files:**
- Create: `netismaker-interview-service/src/memory.ts`, `test/memory.test.ts`, `test/fixtures/vm_stat.txt`(Intel Mac `vm_stat` 출력 모양, 숫자는 지어낸 값)
- Modify: `src/config.ts`, `src/claimLoop.ts`, `src/api/javaClient.ts`, `src/runner/heartbeat.ts`, `src/runner/interviewRunner.ts`(`run`), `src/types.ts`, `src/index.ts`
- Test: `test/config.test.ts`, `test/claimLoop.test.ts`, `test/javaClient.test.ts`, `test/heartbeat.test.ts`, `test/interviewRunner.test.ts`

**Interfaces:**
- Consumes: API의 `claim?kinds=&remoteReady=`, 응답 `claimSeq`·`sameHost`·`localKey`·`takeover`·`dbMcp`(Task 1·2·5)
- Produces:
  - `Config`: `kinds: Array<'QUESTION' | 'INTERVIEW'>`(env `INTERVIEW_KINDS`, 기본 둘 다, 모르는 값이면 `loadConfig`가 던짐), `minFreeMb: number`(`INTERVIEW_MIN_FREE_MB`, 기본 0), `workRoot?: string`(`INTERVIEW_WORK_ROOT`, 절대경로가 아니면 던짐)
  - `parseVmStat(text: string): number`(MB), `availableMemoryMb(): Promise<number>`
  - `LoopConfig.minFreeMb?`, `LoopConfig.availableMemoryMb?: () => Promise<number>`
  - `JavaApiClient` 설정에 `kinds`와 `remoteReady: boolean`(= `workRoot`가 있음)을 더한다.
    - claim URL에 `&kinds=…`를 늘 붙이고, `remoteReady`면 `&remoteReady=true`를 붙인다.
    - claim 응답의 `claimSeq`를 세션별로 기억해 세션 단위 호출(question·plan·heartbeat·fail·mockups·deploy-tools·attachments)에 `&claimSeq=`를 붙인다.
    - `heartbeat(id)`는 409면 `HttpStatusError(409)`를 던진다.
  - `HeartbeatTicker` 생성자 4번째 인자 `onLost?: () => void`: 하트비트가 409면 한 번 부른다.
  - `InterviewClaimResponse`(TS) 새 필드: `claimSeq?: number`, `sameHost?: boolean`, `localKey?: string`, `takeover?: boolean`, `dbMcp?: { token: string; connections: Array<{ connectionId: number; serverName: string; label: string; dbType: DbType }> } | null`

- [ ] **Step 1: 실패하는 시험 작성**
  - `memory.test.ts`
    - `parseVmStat`: 픽스처(페이지 4096바이트, free 100000 + inactive 200000 + speculative 50000 페이지) → `1367`(내림).
    - 페이지 크기 줄이 없으면 4096으로 본다.
  - `config.test.ts`
    - `INTERVIEW_KINDS=question` → `['QUESTION']`
    - `INTERVIEW_KINDS=FOO` → 던짐
    - `INTERVIEW_MIN_FREE_MB=2048` → 2048
    - `INTERVIEW_WORK_ROOT=relative` → 던짐
  - `claimLoop.test.ts`
    - `skips_claim_when_memory_low`: `minFreeMb=2048`, 메모리 1000 → `client.claim`을 부르지 않는다.
    - 메모리 3000 → 부른다.
  - `javaClient.test.ts`
    - claim URL에 `kinds=QUESTION`이 있고, `workRoot`가 있으면 `remoteReady=true`가 있다.
    - claim 응답 `claimSeq: 5` 뒤 `postQuestion(id)` URL에 `claimSeq=5`가 있다.
  - `heartbeat.test.ts`
    - 409 → `onLost`를 한 번 부른다.
    - 500 → 부르지 않는다.
  - `interviewRunner.test.ts`
    - `lost_ownership_aborts_without_fail_report`: 하트비트가 `onLost`를 부르면 controller가 abort되고 `client.fail`은 불리지 않는다.
    - 로그에 `세션 소유를 잃음`이 남는다.
- [ ] **Step 2: 실패 확인** — `npx vitest run test/memory.test.ts test/config.test.ts test/claimLoop.test.ts test/javaClient.test.ts test/heartbeat.test.ts test/interviewRunner.test.ts` → FAIL
- [ ] **Step 3: 구현**
  - **`availableMemoryMb`:** darwin은 `vm_stat`(execFile, 5초 상한) 결과를 `parseVmStat`로 계산한다. 그 밖은 `os.freemem()`. 실패하면 `Infinity`를 돌려 claim을 막지 않고 경고를 남긴다.
  - **메모리 부족 로그:** 부족 ↔ 충분이 바뀔 때만 `[claim-loop] 남은 메모리 N MB < 기준 M MB — claim 쉼`.
  - **소유 상실:** `run()`의 race에 `'lost'` 분기를 더한다. abort하고, 보고 없이 `[runner] 세션 소유를 잃음: session=N — 결과를 버립니다`를 남긴다.
  - **기동 로그:** `index.ts` 기동 줄에 `kinds=… minFreeMb=… workRoot=있음|없음`을 더한다.
- [ ] **Step 4: 통과 확인** — 같은 명령 + `npx vitest run` 전체 + `npx tsc --noEmit` → PASS
- [ ] **Step 5: 커밋** — `feat(interview): 받는 종류·메모리 기준·claim 순번·소유 상실 처리`

### Task 7: 원격 claim 경로·첨부 사본·정리 (인터뷰 서비스)

**Files:**
- Create: `netismaker-interview-service/src/runner/remoteClaim.ts`, `src/remoteCleanup.ts`, `test/remoteClaim.test.ts`, `test/remoteCleanup.test.ts`
- Modify: `src/api/javaClient.ts`(`downloadAttachment`, `cleanupCandidates`), `src/runner/interviewRunner.ts`(`run` 첫머리), `src/index.ts`

**Interfaces:**
- Consumes: Task 6의 `Config.workRoot`, claim `sameHost`·`localKey`·`claimSeq`. Task 4의 API.
- Produces:
  - `localizeClaim(claim, opts: { workRoot?: string; download: (sessionId: number, attachmentId: number, part: string, dest: string) => Promise<void> }): Promise<InterviewClaimResponse>`
    - `sameHost !== false`면 claim을 그대로 돌려준다.
    - 원격인데 `workRoot`가 없으면 `Error('INTERVIEW_WORK_ROOT가 없어 원격 질문을 처리할 수 없습니다')`를 던진다.
  - `JavaApiClient.downloadAttachment(sessionId, attachmentId, part, dest): Promise<void>`: `dest + '.part'`에 받은 뒤 rename한다.
  - `JavaApiClient.cleanupCandidates(ids: number[]): Promise<number[]>`
  - `class RemoteCheckoutCleaner { constructor(client, workRoot, opts?: { firstDelayMs?: number; intervalMs?: number; activeIds?: () => Set<number> }); start(); stop(); runOnce(): Promise<{ deleted: number; failed: number }> }`

- [ ] **Step 1: 실패하는 시험 작성**
  - `remoteClaim.test.ts`(루트 = 임시 폴더)
    - `same_host_claim_unchanged`: `sameHost` 없음 → 같은 객체.
    - `rewrites_paths`
      - `workDir == join(root, 'owner/repo', 'session-12')`
      - `refRepos[0].dir == join(root, '_refs', '12', '4')`
      - `attachmentRoot == join(root, '_attachments', '12')`
    - `attachments_downloaded_with_short_names`
      - `fileName`이 한글 150자 + `.pptx`인 첨부 id 7(original + slide 2장) → 지역 경로는 `…/_attachments/12/7/original.pptx`, `…/7/slide-1.png`, `…/7/slide-2.png`.
      - `download`가 그 세 경로로 불린다.
      - `fileName`은 바뀌지 않는다.
      - 지역 경로 길이 ≤ `root.length + 60`.
    - `existing_original_with_same_size_not_redownloaded`
    - `turn_attachments_also_localized`: `turns[].attachments`도 같은 규칙.
    - `missing_work_root_throws`
  - `remoteCleanup.test.ts`
    - `deletes_only_api_approved_dirs`
      - 루트에 `a/b/session-3`, `_refs/3/9`, `_attachments/3`, `a/b/session-4`, `a/b/not-a-session`을 만든다.
      - API가 `[3]`을 돌려주면 3의 세 폴더만 지운다. 4와 `not-a-session`은 남는다.
      - API에는 `[3, 4]`만 보낸다.
    - `skips_active_ids`: `activeIds()`에 4가 있으면 4는 API에 보내지도 않는다.
    - `api_failure_deletes_nothing`
- [ ] **Step 2: 실패 확인** — `npx vitest run test/remoteClaim.test.ts test/remoteCleanup.test.ts` → FAIL
- [ ] **Step 3: 구현**
  - **사본 규칙:** `{root}/_attachments/{sid}/{attId}/{part}{ext}`. `ext`는 원본 경로의 확장자다. `text`는 `.txt`, slide·media는 원래 확장자.
  - **사본 재사용:** original은 `sizeBytes`와 크기가 같으면 다시 받지 않는다. 나머지는 파일이 있으면 받지 않는다.
  - **`run()` 연결:** 맨 앞에서 `localizeClaim`을 부르고, 실패하면 `safeFail`(사유 그대로)로 끝낸다.
  - **정리기:** 루트 아래 정규형 폴더만 모은다(`*/*/session-N`, `_refs/N`, `_attachments/N`). `fs.rm(…, { recursive: true })` 전에 대상이 루트 안이고 위 모양인지 다시 확인한다.
  - **정리기 시작:** `index.ts`에서 `workRoot`가 있을 때만 시작한다. 첫 회는 10분 뒤, 이후 24시간마다. `activeIds`는 ClaimLoop의 진행 중 세션이다.
- [ ] **Step 4: 통과 확인** — 같은 명령 + 전체 `npx vitest run` + `npx tsc --noEmit` → PASS
- [ ] **Step 5: 커밋** — `feat(interview): 원격 claim 경로·첨부 사본·폴더 정리`

### Task 8: 이어받기 프롬프트 (인터뷰 서비스)

**Files:**
- Create: `netismaker-interview-service/src/runner/takeover.ts`, `test/takeover.test.ts`
- Modify: `src/runner/interviewRunner.ts`(`questionPromptFor`의 새 세션 분기)

**Interfaces:**
- Consumes: claim `takeover`·`description`·`turns`·`lastAnswer`(Task 2)
- Produces:
  - `export const PRIOR_MAX_CHARS = 40_000`
  - `takeoverPreamble(claim: InterviewClaimResponse, maxChars = PRIOR_MAX_CHARS): string`

- [ ] **Step 1: 실패하는 시험 작성** — `takeover.test.ts`
  - `includes_first_question_and_turns_in_order`
    - `description="처음 질문"`, turns가 [user/answer "두 번째", assistant/answer "답2", system/note "메모", user/answer "세 번째(지금)"]이다.
    - 결과는 `## 앞 대화 (다른 PC에서 진행됨)`으로 시작한다.
    - `사용자: 처음 질문` → `사용자: 두 번째` → `Claude: 답2` 순서다.
    - `메모`와 마지막 사용자 턴 `세 번째(지금)`는 없다.
  - `cuts_middle_keeps_first_and_latest`
    - 항목 50개, 각 2,000자, `maxChars=40_000`이다.
    - 첫 질문과 마지막 항목이 남는다.
    - `(중간 문답 N개 생략)` 줄이 있다.
    - 전체 길이 ≤ 40,000 + 그 줄 길이.
  - `interviewRunner.test.ts`에 추가: `takeover_question_prompt`
    - `takeover: true`, `claudeSessionId: null`인 질문 claim의 첫 프롬프트에 Q&A 규칙 절, 앞 대화 절, `이번 질문: 세 번째(지금)`이 있다.
    - `질문: 처음 질문` 줄은 없다.
    - `takeover`가 없는 새 세션 프롬프트는 바이트까지 지금과 같다.
- [ ] **Step 2: 실패 확인** — `npx vitest run test/takeover.test.ts test/interviewRunner.test.ts` → FAIL
- [ ] **Step 3: 구현**
  - **포함할 턴:** role이 user·assistant인 턴만 넣는다. seq가 가장 큰 user 턴은 빼고, 그 글(= `lastAnswer`)을 `이번 질문:` 줄로 쓴다.
  - **자르기:** 첫 질문을 고정하고, 최신 항목부터 거꾸로 상한 안에서 채운다. 빠진 개수를 생략 줄로 넣는다.
  - **프롬프트 구성:** `questionPromptFor`의 새 세션 분기에서 "제목/질문" 두 줄을 takeover일 때 `제목:` + 앞 대화 절 + `이번 질문: …` + 그 메시지의 첨부 절(`lastAnswerAttachments`)로 바꾼다. 나머지 규칙 문단은 같은 문자열을 쓴다.
- [ ] **Step 4: 통과 확인** — 같은 명령 + 전체 `npx vitest run` → PASS
- [ ] **Step 5: 커밋** — `feat(interview): 다른 PC 이어받기 프롬프트(앞 대화 절)`

### Task 9: 원격 DB 프록시 MCP (인터뷰 서비스)

**Files:**
- Create: `netismaker-interview-service/src/sdk/remoteDbMcp.ts`, `test/remoteDbMcp.test.ts`
- Modify: `src/api/javaClient.ts`(`callDbTool`), `src/runner/interviewRunner.ts`(DB MCP 선택 두 곳)

**Interfaces:**
- Consumes: claim `dbMcp`(Task 5·6), `PreparedDbMcp`(`src/sdk/dbMcp.ts`), `checkReadOnlySql`
- Produces:
  - `createRemoteDbMcp(claim, call: (connectionId: number, token: string, tool: string, args: Record<string, unknown>) => Promise<{ text: string; isError: boolean }>): PreparedDbMcp`
  - `JavaApiClient.callDbTool(connectionId, token, tool, args)`: `POST /mcp/db/{id}`, `Authorization: Bearer`, JSON-RPC `tools/call` → `result.content[0].text`·`result.isError`.
    - HTTP 401·404는 `{ isError: true, text: 'DB 도구를 쓸 수 없습니다(HTTP N)' }`로 돌려준다.

- [ ] **Step 1: 실패하는 시험 작성** — `remoteDbMcp.test.ts`
  - `same_server_and_tool_names`: `connections=[{connectionId:3, serverName:'db-3', label:'개발', dbType:'postgresql'}]` → `servers`에 `db-3`, `tools['db-3']` 이름은 `['query','list_tables','describe_table']`. `labels`는 `[{serverName:'db-3', label:'개발'}]`.
  - `query_rejects_write_locally`: `DELETE FROM t` → `call`을 부르지 않고 isError 결과.
  - `forwards_select`: `SELECT 1` → `call(3, token, 'query', {sql:'SELECT 1'})`의 text를 그대로 돌려준다.
  - `close_is_noop`
  - `interviewRunner.test.ts`에 추가: `remote_db_uses_proxy`: claim에 `dbMcp`가 있으면 `createDbMcp`가 아니라 원격 프록시를 쓴다.
- [ ] **Step 2: 실패 확인** — `npx vitest run test/remoteDbMcp.test.ts test/interviewRunner.test.ts` → FAIL
- [ ] **Step 3: 구현**
  - 도구 설명·zod 스키마는 `dbMcp.ts`의 `dbToolsFor`와 같은 문자열·스키마를 공유한다(상수 추출). 질문 게이트(`permissions.ts`)는 도구 이름이 같아 그대로 적용된다.
  - 상한은 이미 같다: API `DbMcpLimits`와 TS `DB_LIMITS` 모두 30초·200행·셀 2000자·결과 60,000자(계획 작성 때 확인).
  - 러너의 두 `createDbMcp` 호출처는 `claim.dbMcp ? createRemoteDbMcp(claim, client.callDbTool) : createDbMcp(claim)`로 고른다. 주입 deps에 `createRemoteDbMcp?`를 더한다.
- [ ] **Step 4: 통과 확인** — 같은 명령 + 전체 `npx vitest run` + `npx tsc --noEmit` → PASS
- [ ] **Step 5: 커밋** — `feat(interview): 원격 질문의 DB 도구를 API 경유 프록시로`

### Task 10: 문서 — 운영 안내·CLAUDE.md

**Files:**
- Create: `docs/remote-interview/README.md`
- Modify: `CLAUDE.md`("다중 워커 운영" 절, 인터뷰 체크아웃 정리 메모, 질문 세션 상태 설명)
- Modify: `netismaker-interview-service/README.md`(env 표)

- [ ] **Step 1: `docs/remote-interview/README.md` 작성.** 실제 IP와 PC 이름 대신 `<API PC 주소>`, `<원격 Windows>`, `<원격 Mac>`을 쓴다. 담을 내용:
  - **설치:**
    - 빌드 묶음 만들기
    - 원격 Windows: `interview\` 폴더, env 파일 권한(관리자·SYSTEM만), 부팅 예약 작업, 중지 스크립트(프로세스 트리 종료)
    - 원격 Mac: LaunchAgent, 설치 폴더의 Node 22
  - **env 목록:** `API_BASE_URL`, `WORKER_API_KEY`, `CLAUDE_CODE_OAUTH_TOKEN`, git 토큰, `WORKER_ID`, `INTERVIEW_KINDS`, `INTERVIEW_CONCURRENCY`, `INTERVIEW_MIN_FREE_MB`, `INTERVIEW_WORK_ROOT`. 원격 초기값은 Global Constraints 그대로. `INTERVIEW_WORK_ROOT`는 그 PC의 사용량 수집 경로 안에 둔다.
  - **확인 순서:** 기동 줄(`kinds=… workRoot=있음`), 워커 헬스 행, 질문 1건, 이어 묻기가 같은 PC로 가는지.
  - **되돌리기:** 원격 서비스 중지.
  - **알려진 제약:** 카탈로그 MCP의 localhost 주소, 화면 로그인 세션(Mac), 공용 PC 메모리.
  - **원격에서 작업 인터뷰를 켜기 전에 할 일:** 이어받기가 지금 QUESTION만인 점, superpowers 경로.
- [ ] **Step 2: `CLAUDE.md` 갱신.**
  - "인터뷰 서비스 동시 처리" 절 뒤에 "인터뷰 서비스 여러 PC(2026-12-18)" 한 단락을 넣는다:
    - 같은 PC 판정
    - 고정·이어받기
    - **API PC 동작 변경**(턴 두절 600초 → 실패가 아니라 대기 재큐, 횟수 2)
    - 배포 순서: API(V54) → API PC 인터뷰 서비스 → 원격 설치
  - 인터뷰 체크아웃 정리 메모의 "전제: API와 인터뷰 서비스가 같은 PC" 문장을 "API PC 폴더만 이 잡이 지우고, 원격 PC는 자기 정리기가 지운다"로 고친다.
- [ ] **Step 3: 인터뷰 서비스 README env 표**에 새 env 3개를 넣는다.
- [ ] **Step 4: 확인** — 새 문서에 IP·사용자 경로가 없는지 `grep -nE "[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+|Users[\\/]" docs/remote-interview/README.md`로 확인. 출력이 없어야 한다(시험용 예시 주소 `192.0.2.x`도 쓰지 않는다).
- [ ] **Step 5: 커밋** — `docs: 인터뷰 서비스 여러 PC 운영 안내`
