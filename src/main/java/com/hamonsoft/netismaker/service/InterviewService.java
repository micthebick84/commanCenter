package com.hamonsoft.netismaker.service;

import com.hamonsoft.netismaker.dbmcp.DbWriteGate;
import com.hamonsoft.netismaker.dto.AnswerRequest;
import com.hamonsoft.netismaker.dto.InterviewClaimResponse;
import com.hamonsoft.netismaker.dto.InterviewMockupSummary;
import com.hamonsoft.netismaker.dto.InterviewResponse;
import com.hamonsoft.netismaker.dto.InterviewSummaryResponse;
import com.hamonsoft.netismaker.dto.WorkerPlanRequest;
import com.hamonsoft.netismaker.dto.WorkerQuestionRequest;
import com.hamonsoft.netismaker.entity.*;
import com.hamonsoft.netismaker.git.GitRemotes;
import com.hamonsoft.netismaker.git.RepoRef;
import com.hamonsoft.netismaker.repository.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 인터뷰 세션 상태 전이의 단일 진입점. 모든 상태 변경은 여기서 (TaskService 패턴).
 *
 *   createForTask ─► QUEUED (관리자 승인, TaskService.approve의 유일한 출구)
 *   claim         ─► QUEUED → RUNNING (워커, SKIP LOCKED)
 *   recordQuestion─► RUNNING → AWAITING_INPUT (워커가 질문 emit, 반납)
 *   submitAnswer  ─► AWAITING_INPUT → QUEUED (사용자 답변, 재큐; idempotent)
 *                    | PLAN_READY → QUEUED (간단 인터뷰(superpowers 끔)의 계획 고쳐 달라기)
 *   submitAnswerWithRefs ─► submitAnswer + 참조 repo 변경(작업 인터뷰 답변, 한 트랜잭션)
 *   recordPlan    ─► RUNNING → PLAN_READY (writing-plans 완료)
 *   confirm       ─► PLAN_READY → REGISTERED (기존 task 갱신: analysis 프리필 + 구현/디자인 큐)
 *   cancel        ─► QUEUED/RUNNING/AWAITING_INPUT/PLAN_READY → CANCELLED
 *   expire        ─► AWAITING_INPUT → EXPIRED (idle TTL) | QUEUED → EXPIRED (인터뷰 서비스 미처리 TTL)
 *   fail          ─► QUEUED/RUNNING/AWAITING_INPUT → FAILED
 *   releaseForRestart ─► RUNNING → QUEUED (인터뷰 서비스 재기동 정합, 턴당 최대 2회; 소진 시 FAILED)
 *
 * 인터뷰 목업(스펙 2026-11-03 §5): recordQuestion·recordPlan이 턴 도중 올라온(안 묶인) 목업을 그 턴에 묶고,
 * 세션을 RUNNING 밖으로 보내 턴이 끝나지 못하는 releaseForRestart(재큐)·fail·cancel·expire·closeOpenSessionsForTask는
 * 안 묶인 목업을 버린다(같은 트랜잭션, 세션 행 잠금 아래).
 *
 * task_id가 있는 세션은 각 전이마다 소유 task 상태도 함께 미러링한다:
 *   recordQuestion → INTERVIEW_INPUT, submitAnswer → INTERVIEWING, recordPlan → INTERVIEW_REVIEW,
 *   fail/expire/cancel → AWAITING_APPROVAL.
 *
 * 세션 상태 전이는 행 잠금(FOR UPDATE) 하에서만 — claim(SKIP LOCKED)과 스윕(expire/fail)이
 * 같은 행을 두고 경합하기 때문. 읽기 경로(getForView/getResponse 등)는 잠그지 않는다.
 */
@Service
@Profile("api")
public class InterviewService {

    private final InterviewSessionRepository sessionRepo;
    private final InterviewTurnRepository turnRepo;
    private final InterviewPlanRepository planRepo;
    private final TaskRepository taskRepo;
    private final TaskAnalysisRepository analysisRepo;
    private final TaskStatusHistoryRepository historyRepo;
    private final TaskAttachmentRepository attachmentRepo;
    private final AttachmentStorage attachmentStorage;
    private final TaskStageUsageRepository stageUsageRepo;
    private final QuestionAttachmentRepository questionAttachmentRepo;
    private final InterviewWorkPaths workPaths;

    public InterviewService(InterviewSessionRepository sessionRepo,
                            InterviewTurnRepository turnRepo,
                            InterviewPlanRepository planRepo,
                            TaskRepository taskRepo,
                            TaskAnalysisRepository analysisRepo,
                            TaskStatusHistoryRepository historyRepo,
                            TaskAttachmentRepository attachmentRepo,
                            AttachmentStorage attachmentStorage,
                            TaskStageUsageRepository stageUsageRepo,
                            QuestionAttachmentRepository questionAttachmentRepo,
                            InterviewWorkPaths workPaths) {
        this.sessionRepo = sessionRepo;
        this.turnRepo = turnRepo;
        this.planRepo = planRepo;
        this.taskRepo = taskRepo;
        this.analysisRepo = analysisRepo;
        this.historyRepo = historyRepo;
        this.attachmentRepo = attachmentRepo;
        this.attachmentStorage = attachmentStorage;
        this.stageUsageRepo = stageUsageRepo;
        this.questionAttachmentRepo = questionAttachmentRepo;
        this.workPaths = workPaths;
    }

    /** 작업 인터뷰 답변 중 참조 repo 변경의 카탈로그 검증 (스펙 2026-10-24 §4.3). 생성자를 바꾸지 않으려고 setter 주입. */
    private RepoCatalogService repoCatalogService;

    @Autowired
    void setRepoCatalogService(RepoCatalogService repoCatalogService) {
        this.repoCatalogService = repoCatalogService;
    }

    /**
     * claim의 `writableDbConnections` 판정 (스펙 2026-11-03 §5.1). 생성자를 바꾸지 않으려고 setter 주입 —
     * 안 부른 단위 시험(옛 구성)에서는 null이고 쓰기 목록은 빈 목록이다.
     */
    private DbWriteGate dbWriteGate;

    @Autowired
    void setDbWriteGate(DbWriteGate dbWriteGate) {
        this.dbWriteGate = dbWriteGate;
    }

    /**
     * 인터뷰 목업 묶기·버리기·조회 (스펙 2026-11-03 §5). 생성자를 바꾸지 않으려고 setter 주입 —
     * 없는 구성(setter를 안 부른 단위 시험)에서는 셋 다 아무것도 하지 않고 조회는 빈 목록이다.
     */
    private InterviewMockupService mockupService;

    @Autowired(required = false)
    void setInterviewMockupService(InterviewMockupService mockupService) {
        this.mockupService = mockupService;
    }

    /** claim이 첨부 슬라이드 렌더링을 기다리는 최대 시간(초, 스펙 2026-10-27 §7.2). 0이면 기다리지 않는다. 생성자를 바꾸지 않으려고 setter 주입. */
    private int claimWaitSeconds = 180;

    @Autowired
    void setRenderProperties(com.hamonsoft.netismaker.config.RenderProperties props) {
        this.claimWaitSeconds = Math.max(0, props.claimWaitSeconds());
    }

    /**
     * 이어받기 기준(분, 스펙 2026-12-18 §5.2·§5.3) — 고정 워커의 하트비트가 이만큼 없으면(행이 없어도) 다른 워커가 질문 세션을 이어받고,
     * API 기동 뒤 이만큼은 이어받기를 하지 않는다(API가 내려가 있던 동안 끊긴 하트비트를 PC 사망으로 보지 않게). 한 값이 둘을 함께 정한다.
     * 필드 기본값은 setter를 안 거치는 단위 시험(Mockito 구성)용이다.
     */
    @Value("${app.interview.takeover-heartbeat-minutes:10}")
    private long takeoverHeartbeatMinutes = 10;

    /** 이어받기 판정의 시계 — 시험이 setClock으로 바꾼다. */
    private Clock clock = Clock.systemDefaultZone();

    /** API 기동 시각 — 생성 때의 시계 값. 이어받기 기동 유예의 기준. */
    private Instant startedAt = clock.instant();

    /** 시험용 시계 주입. 기동 시각도 이 시계의 지금으로 다시 잡는다(기동 시각 = 시계를 정한 때의 값). */
    void setClock(Clock clock) {
        this.clock = clock;
        this.startedAt = clock.instant();
    }

    /** 이어받기 claim 때 세션에 남기고 화면에 미는 안내 (스펙 2026-12-18 §5.3). */
    public static final String TAKEOVER_NOTE =
            "이전 PC가 응답하지 않아 다른 PC가 앞 문답을 이어받아 답합니다. 앞에서 읽은 파일·도구 결과는 다시 확인합니다.";

    static final String RENDER_NOTE_PENDING = "슬라이드 그림 준비 중(대기 시간 초과)";
    static final String RENDER_NOTE_MISSING_PREFIX = "슬라이드 그림 없음: ";
    static final String RENDER_NOTE_CLEANED = RENDER_NOTE_MISSING_PREFIX + "파일이 정리됨";

    /**
     * submitAnswer 결과 (스펙 2026-09-13 §5.2). turnSeq = 방금 붙인 user answer 턴의 seq —
     * 질문 첨부를 이 턴에 링크하는 키. 중복 제출 no-op이면 null(첨부는 조용히 버려진다).
     */
    public record AnswerOutcome(InterviewSession session, Integer turnSeq) {}

    /**
     * 작업 인터뷰 답변 결과 (스펙 2026-10-24 §4.3). refNote = 참조가 바뀌었을 때 남긴 system 메모 턴(아니면 null) —
     * 호출자(컨트롤러)가 status(QUEUED) 다음에 note 이벤트로 민다.
     */
    public record AnswerResult(AnswerOutcome outcome, InterviewTurn refNote) {}

    /**
     * fail 결과. note = 실패 사유를 담은 system 턴 — 호출자가 터미널 status보다 **먼저** SSE로 밀어야 한다
     * (프론트는 FAILED를 받는 즉시 스트림을 닫으므로, DB에만 남기면 사유가 라이브로 전달되지 않는다).
     */
    public record FailOutcome(InterviewSession session, InterviewTurn note) {}

    /**
     * 재기동 정합 결과. released=true면 QUEUED로 되돌렸고(note = 재개 안내), false면 상한 소진으로 FAILED(note = 실패 사유).
     * 호출자는 note를 status보다 먼저 SSE로 밀어야 한다(FailOutcome과 같은 이유).
     */
    public record RestartOutcome(InterviewSession session, InterviewTurn note, boolean released) {}

    /** 인터뷰 서비스 재기동으로 중단된 같은 턴을 자동으로 다시 돌리는 횟수 상한(턴당, D13). 소진되면 실패 처리. */
    static final int MAX_RESTART_RELEASES = 2;

    /** 답변 도중 하트비트 두절로 다시 대기시킬 때 세션에 남기고 화면에 미는 안내 (스펙 2026-12-18 §5.3). */
    public static final String DEAD_REQUEUE_NOTE_QUESTION =
            "답변 중이던 PC가 응답하지 않아 다시 대기합니다. 다른 PC가 앞 문답을 이어받아 답할 수 있습니다.";
    public static final String DEAD_REQUEUE_NOTE_INTERVIEW = "인터뷰를 진행하던 PC가 응답하지 않아 다시 대기합니다.";

    /** 하트비트 두절 판정 시간(초) — 잡의 같은 설정. 소진 사유 문구에만 쓴다. */
    @Value("${app.interview.running-dead-seconds:600}")
    private int runningDeadSeconds = 600;

    /**
     * 관리자 승인 → 해당 task의 인터뷰 세션 생성(QUEUED).
     * task 필드를 스냅샷으로 복사한다 — 워커는 세션만 보고 일하므로 계약이 바뀌지 않는다.
     * task 상태 전이는 호출자(TaskService)가 담당한다.
     * superpowersEnabled: 관리자가 승인 때 고른 인터뷰 방식(설계 2026-11-03-interview-superpowers-toggle §4) — false면 간단 인터뷰.
     * 세션 칸으로 그대로 저장한다(호출자가 바디의 null을 true로 풀어서 넘긴다).
     */
    @Transactional
    public InterviewSession createForTask(Task t, String model, String effort,
                                          List<TaskMcpSpec> extras, boolean superpowersEnabled) {
        InterviewSession s = InterviewSession.create(t.getGithubRepo(), t.getGithubBranch(),
                t.getTitle(), t.getDescription(), t.getRequesterId(),
                new ArrayList<>(extras == null ? List.of() : extras), model, effort);
        s.setSuperpowersEnabled(superpowersEnabled);
        s.setGitUrl(t.getGitUrl());
        s.setRepoAlias(t.getRepoAlias());
        s.setRepoCatalogId(t.getRepoCatalogId());
        s.setTaskId(t.getId());
        // 작업 DB 연결 선택(스펙 2026-10-14 §5) — 인터뷰 claim이 이 id로 접속정보를 싣는다
        s.setDbConnectionIds(new ArrayList<>(t.getDbConnectionIds() == null ? List.of() : t.getDbConnectionIds()));
        // 작업 참조 repo(스펙 2026-10-24 §3.2) — 승인 때 조정한 결과를 복사. 리스트를 따로 두어 세션 쪽 변경(고정 커밋·
        // 대화 중 추가·해제)이 작업 목록에 번지지 않게 한다
        s.setRefRepos(new ArrayList<>(t.getRefRepos() == null ? List.of() : t.getRefRepos()));
        return sessionRepo.save(s);
    }

    /** session_id의 다음 seq. 턴이 없으면 0. */
    private int nextSeq(Long sessionId) {
        Integer max = turnRepo.findMaxSeq(sessionId);
        return max == null ? 0 : max + 1;
    }

    /** assistant/system 턴 (reply_to_seq 없음). */
    private InterviewTurn appendTurn(Long sessionId, String role, String kind, String content) {
        return appendTurn(sessionId, role, kind, content, null);
    }

    /** user answer 턴은 replyToSeq를 함께 기록 (idempotency 키 + UI 스레딩). */
    private InterviewTurn appendTurn(Long sessionId, String role, String kind, String content,
                                     Integer replyToSeq) {
        return appendTurn(sessionId, role, kind, content, replyToSeq, null);
    }

    /** 입력 폼(surface)을 얹은 턴 — 저장 전에 얹어 INSERT 한 번으로 끝낸다(저장 뒤 변경은 UPDATE가 따라붙는다). null이면 폼 없음. */
    private InterviewTurn appendTurn(Long sessionId, String role, String kind, String content,
                                     Integer replyToSeq, Map<String, Object> surface) {
        return turnRepo.save(
                InterviewTurn.of(sessionId, nextSeq(sessionId), role, kind, content, replyToSeq).withSurface(surface));
    }

    /**
     * role=system,kind=note 턴 추가 — 상태 전이 없음. 호출자(QuestionService.applyMcpChange)가
     * 같은 트랜잭션에서 세션 행을 이미 잠그고 있으므로 여기서는 잠그지 않는다 (스펙 2026-09-13 §5.2).
     */
    @Transactional
    public InterviewTurn appendSystemNote(Long sessionId, String content) {
        return appendTurn(sessionId, "system", "note", content);
    }

    /** 같은 PC의 모든 종류 claim — 파라미터 없는 예전 claim과 같다. */
    @Transactional
    public Optional<InterviewClaimResponse> claim(String workerId) {
        return claim(workerId, EnumSet.allOf(InterviewKind.class), true);
    }

    /**
     * QUEUED 1건을 atomic claim → RUNNING. 없으면 Optional.empty.
     * SELECT FOR UPDATE SKIP LOCKED, last_activity_at ASC (TaskRepository.claim 패턴).
     *
     * 첫 claim 시 work_dir를 결정적 경로로 배정/영속화하고,
     * resume claim에서는 저장된 값을 그대로 반환 (Claude Code 세션 스토어가 cwd 종속, 스파이크 02).
     *
     * 여러 PC(스펙 2026-12-18 §5.2~§5.3): kinds(null·빈 집합 = 전부)에 든 종류만, 이어 묻기는 고정 워커만(고정 칸이 비면 같은 PC만)
     * 가져간다. 질문 세션의 고정 워커 하트비트가 끊겼으면(기동 유예 뒤) 다른 워커가 이어받는다 — 대화 id를 비우고 안내 턴을 남긴다.
     * sameHost는 컨트롤러가 TCP 상대 주소로 정한 값이고 응답에 그대로 싣는다.
     */
    @Transactional
    public Optional<InterviewClaimResponse> claim(String workerId, Set<InterviewKind> kinds, boolean sameHost) {
        Set<InterviewKind> effectiveKinds = kinds == null || kinds.isEmpty() ? EnumSet.allOf(InterviewKind.class) : kinds;
        // 렌더링 중인 첨부가 있는 세션은 그 첨부를 올린 지 claimWaitSeconds가 지날 때까지 건너뛴다 (스펙 2026-10-27 §7.2)
        OffsetDateTime renderWaitCutoff = OffsetDateTime.now().minusSeconds(claimWaitSeconds);
        // 이어받기 — 0 이하 설정이면 매 턴 이어받기가 되어 대화가 끊기므로 1분 아래로는 내리지 않는다
        Duration takeoverWindow = Duration.ofMinutes(Math.max(1, takeoverHeartbeatMinutes));
        Instant now = clock.instant();
        boolean takeoverAllowed = !now.isBefore(startedAt.plus(takeoverWindow));
        OffsetDateTime heartbeatCutoff = OffsetDateTime.ofInstant(now.minus(takeoverWindow), clock.getZone());
        List<InterviewSession> candidates = sessionRepo.findClaimableForUpdateSkipLocked(renderWaitCutoff,
                effectiveKinds, workerId, sameHost, takeoverAllowed, heartbeatCutoff, PageRequest.of(0, 1));
        if (candidates.isEmpty()) return Optional.empty();
        InterviewSession s = candidates.get(0);
        if (s.getStatus() != InterviewStatus.QUEUED) {
            throw new TaskException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "claim 후보가 처리 가능한 상태가 아님: " + s.getStatus());
        }
        // 이번 claim이 이어받는가: 이어 묻기인데 다른 워커에 고정돼 있었다 — 쿼리상 고정 워커의 하트비트가 끊긴 질문 세션뿐이다.
        // 고정 칸을 덮어쓰기 전에 판정한다. 그 PC의 Claude 대화 기록은 여기서 쓸 수 없으므로 새 대화로 시작하게 대화 id를 비우고
        // 안내 턴은 이때 한 번만 남긴다(아래 turns 조회보다 먼저 — 응답 turns에 들어간다). 응답의 takeover는 이것이 아니라 아래 남은 상태로 정한다.
        Integer takeoverNoteSeq = null;
        if (s.getClaudeSessionId() != null && s.getPinnedWorkerId() != null
                && !s.getPinnedWorkerId().equals(workerId)) {
            s.setClaudeSessionId(null);
            takeoverNoteSeq = appendSystemNote(s.getId(), TAKEOVER_NOTE).getSeq();
        }
        s.setStatus(InterviewStatus.RUNNING);
        s.setWorkerId(workerId);
        s.setPinnedWorkerId(workerId);
        s.setClaimSeq(s.getClaimSeq() + 1);
        s.setClaimedAt(OffsetDateTime.now());
        // 앞 턴의 세션 단위 DB 토큰은 이 claim이 RUNNING으로 되돌리는 순간 무효 — 새 값은 원격 claim 경로(SessionDbMcpTokens.issue)만 쓴다 (스펙 2026-12-18 §5.7)
        s.setDbMcpTokenHash(null);
        // 첫 claim에만 work_dir 배정. resume이면 기존 값 유지.
        if (s.getWorkDir() == null || s.getWorkDir().isBlank()) {
            s.setWorkDir(workPaths.workDirFor(s.getGithubRepo(), s.getGitUrl(), s.getId()));
        }
        touch(s);
        List<InterviewTurn> turns = turnRepo.findBySessionIdOrderBySeqAsc(s.getId());
        // 작업 타입과 쓰기 판정이 같은 작업 행을 쓴다 — claim마다 한 번만 읽는다
        Task task = activeTaskOf(s);
        return Optional.of(InterviewClaimResponse.of(s, turns, attachmentRefsFor(s),
                turnAttachmentsFor(s), attachmentRootFor(s))
                .withRefRepos(refsFor(s))
                .withRefsCleared(refsCleared(s, turns))
                .withTaskType(taskTypeOf(task))
                .withWritableDbConnections(writableDbConnectionsOf(s, task))
                .withPlacement(sameHost, workPaths.localKeyFor(s.getGithubRepo(), s.getGitUrl()),
                        isTakeover(s, turns), takeoverNoteSeq));
    }

    /**
     * 이어받은 질문 세션인지 (스펙 2026-12-18 §5.3) — 이번 claim이 바꾼 것이 아니라 남은 상태로 정한다: 질문 세션 + 대화 id 없음
     * + Claude 답변 턴(assistant, recordQuestion이 남김)이 하나 이상. 그래서 이어받은 턴이 첫 보고 전에 재큐돼(재기동 등) 다시 claim돼도
     * 참이라 러너가 첫 질문(description)을 다시 묻지 않는다. 대화 id는 이어받기만 비우므로(재보고 때 다시 채워짐) 다른 경로와 섞이지 않는다.
     * 첫 턴이 Claude 답 없이 끊긴 세션은 거짓 — description으로 새로 시작하는 것이 맞다.
     */
    static boolean isTakeover(InterviewSession s, List<InterviewTurn> turns) {
        return s.isQuestion() && s.getClaudeSessionId() == null
                && turns.stream().anyMatch(t -> "assistant".equals(t.getRole()));
    }

    /** 세션의 소유 작업(삭제되지 않은 것). 질문 세션·작업 없는 레거시 세션·삭제된 작업은 null — 질문 세션은 작업을 읽지 않는다. */
    private Task activeTaskOf(InterviewSession s) {
        if (s.getTaskId() == null) return null;
        return taskRepo.findActiveById(s.getTaskId()).orElse(null);
    }

    /**
     * 작업 인터뷰의 작업 타입 (스펙 2026-11-03 §5.1) — enum 이름, 타입 없음·작업 없음·삭제된 작업은 null.
     * 세션에 칸을 두지 않고 claim 때 작업 행에서 읽는다(승인 때 관리자가 바꾼 값이 곧바로 반영되고, {@link #attachmentRefsFor}가
     * 작업을 읽는 것과 같은 방식).
     */
    private static String taskTypeOf(Task task) {
        return task == null || task.getTaskType() == null ? null : task.getTaskType().name();
    }

    /**
     * 구현 단계에서 개발 DB 쓰기가 열릴 연결의 표시 이름 (스펙 2026-11-03 §5.1) — 인터뷰가 "구현 때 개발 DB에 직접 적용된다"고
     * 계획에 DB 변경 단계를 넣게 하는 재료. 판정은 {@link DbWriteGate#writableLabels}(쓰기 조건 1·3·4·5와 REPO·enabled 재확인,
     * 값은 claim DB 절과 같은 label)이고 단계(2)·워커(6)는 구현 때 정해지므로 보지 않는다. 입력은 세션이 인터뷰에 싣는 연결 id다.
     * 질문 세션·작업이 없는 세션·고른 연결이 없는 세션은 판정 없이 빈 목록, 판정기가 없는 구성(setter를 안 부른 단위 시험)도 빈 목록이다.
     */
    private List<String> writableDbConnectionsOf(InterviewSession s, Task task) {
        if (dbWriteGate == null || task == null || s.isQuestion()) return List.of();
        List<Long> ids = s.getDbConnectionIds();
        if (ids == null || ids.isEmpty()) return List.of();
        return dbWriteGate.writableLabels(task, ids);
    }

    /**
     * 세션의 참조 repo를 claim 원소로 바꾼다 — 질문·인터뷰 세션 공통 (스펙 2026-10-22 §4.4, 2026-10-24 §4.4).
     * dir은 저장하지 않고 claim마다 같은 규칙({루트}/_refs/{세션 id}/{카탈로그 id})으로 계산한다.
     * sha는 처음 받아 고정한 커밋이고 아직 없으면 null — 러너는 그 커밋을 쓰고, 없으면 브랜치 최신을 받아 보고한다.
     */
    private List<InterviewClaimResponse.ClaimRefRepo> refsFor(InterviewSession s) {
        if (s.getRefRepos() == null) return List.of();
        return s.getRefRepos().stream()
                .map(r -> new InterviewClaimResponse.ClaimRefRepo(
                        r.catalogId(), r.alias(), r.path(), r.gitUrl(),
                        RepoRef.fromSnapshot(r.path(), r.gitUrl()).host(),
                        r.branch(), workPaths.refDir(s.getId(), r.catalogId()), r.sha()))
                .toList();
    }

    /**
     * 작업 인터뷰에서 참조를 대화 중 모두 뺐는지 (스펙 2026-10-24 §4.4) — INTERVIEW이고, 지금 참조가 없고, 마지막 참조 변경 메모
     * (system·note 턴 중 {@link RefRepoChanges#NOTE_PREFIX}로 시작하는 것)가 {@link RefRepoChanges#CLEARED_NOTE}일 때만 true.
     * 참조를 한 번도 고르지 않은 세션(메모 없음)과 질문 세션은 false라 프롬프트가 그대로다. claim이 이미 읽은 턴을 쓴다(조회 추가 없음).
     */
    private static boolean refsCleared(InterviewSession s, List<InterviewTurn> turns) {
        if (s.isQuestion() || (s.getRefRepos() != null && !s.getRefRepos().isEmpty())) return false;
        for (int i = turns.size() - 1; i >= 0; i--) {
            InterviewTurn t = turns.get(i);
            if ("system".equals(t.getRole()) && "note".equals(t.getKind())
                    && t.getContent() != null && t.getContent().startsWith(RefRepoChanges.NOTE_PREFIX)) {
                return RefRepoChanges.CLEARED_NOTE.equals(t.getContent());
            }
        }
        return false;
    }

    /**
     * 세션 레벨 첨부 → 절대경로 ref (스펙 §5.4). kind 분기(스펙 2026-09-13 §5.2):
     * INTERVIEW = 소유 task의 첨부(task 없는 레거시 세션은 []), QUESTION = turn_seq null(킥오프) 행.
     */
    private List<InterviewClaimResponse.AttachmentRef> attachmentRefsFor(InterviewSession s) {
        if (s.isQuestion()) {
            return questionAttachmentRepo.findBySessionIdAndTurnSeqIsNullOrderByIdAsc(s.getId()).stream()
                    .map(this::toRef)
                    .toList();
        }
        if (s.getTaskId() == null) return List.of();
        List<TaskAttachment> rows = attachmentRepo.findByTaskIdOrderByIdAsc(s.getTaskId());
        // 질문에서 이어받은 첨부가 있을 때만 task를 읽는다 (스펙 2026-10-27 §7.1)
        Long sourceQuestionId = rows.stream().anyMatch(a -> a.getSourceQuestionAttachmentId() != null)
                ? taskRepo.findActiveById(s.getTaskId()).map(Task::getSourceQuestionId).orElse(null)
                : null;
        return rows.stream().map(a -> toRef(a, sourceQuestionId)).toList();
    }

    /** QUESTION: 추가 질문 첨부를 답변 turn seq별로 묶는다 (id 순 유지). INTERVIEW는 빈 맵. */
    private Map<Integer, List<InterviewClaimResponse.AttachmentRef>> turnAttachmentsFor(InterviewSession s) {
        if (!s.isQuestion()) return Map.of();
        Map<Integer, List<InterviewClaimResponse.AttachmentRef>> byTurn = new LinkedHashMap<>();
        for (QuestionAttachment a : questionAttachmentRepo.findBySessionIdAndTurnSeqIsNotNullOrderByIdAsc(s.getId())) {
            byTurn.computeIfAbsent(a.getTurnSeq(), k -> new ArrayList<>()).add(toRef(a));
        }
        return byTurn;
    }

    private static final Pattern REMOTE_PART = Pattern.compile("(slide|media)-([1-9][0-9]{0,8})");
    private static final int CLEANUP_MAX_IDS = 1000;
    private static final int CLEANUP_CHUNK = 500;

    /** 원격 정리 후보의 보존 기간 — 로컬 체크아웃 정리 잡과 같은 설정이다(스펙 2026-12-18 §5.6). 필드 기본값은 단위 시험용. */
    @Value("${app.interview.checkout-cleanup.retention-days:7}")
    private long checkoutRetentionDays = 7;

    /**
     * 원격 PC에 첨부 한 조각을 내려 준다 (스펙 2026-12-18 §5.5). part = original | text | slide-n | media-n (n은 1부터).
     * 이 세션이 claim에 싣는 첨부({@link #attachmentRefsFor}·{@link #turnAttachmentsFor})의 id만 허용하고, 경로는 claim과 같은
     * 계산을 재사용한다. 잘못된 id·part·없는 파일·루트 밖·일반 파일 아님은 이유를 알리지 않고 모두 404.
     */
    @Transactional(readOnly = true)
    public java.nio.file.Path attachmentFile(Long sessionId, String workerId, int claimSeq, long attachmentId, String part) {
        InterviewSession s = requireSession(sessionId);
        requireWorker(s, workerId, claimSeq);
        if (s.getStatus() != InterviewStatus.RUNNING) {
            throw TaskException.conflict("진행 중인 세션이 아닙니다");
        }
        List<InterviewClaimResponse.AttachmentRef> all = new ArrayList<>(attachmentRefsFor(s));
        turnAttachmentsFor(s).values().forEach(all::addAll);
        InterviewClaimResponse.AttachmentRef ref = all.stream().filter(a -> a.id() == attachmentId).findFirst()
                .orElseThrow(TaskException::notFound);
        String raw = remotePartPath(ref, part);
        if (raw == null || raw.isBlank()) throw TaskException.notFound();
        java.nio.file.Path p;
        try {
            p = java.nio.file.Path.of(raw).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            throw TaskException.notFound();
        }
        if (!attachmentStorage.isRegularFileUnderRoot(p)) throw TaskException.notFound();
        return p;
    }

    private static String remotePartPath(InterviewClaimResponse.AttachmentRef ref, String part) {
        if (part == null) return null;
        if ("original".equals(part)) return ref.absolutePath();
        if ("text".equals(part)) return ref.extractedTextPath();
        java.util.regex.Matcher m = REMOTE_PART.matcher(part);
        if (!m.matches()) return null;
        List<String> list = "slide".equals(m.group(1)) ? ref.slideImagePaths() : ref.mediaImagePaths();
        long n = Long.parseLong(m.group(2));
        return n <= list.size() ? list.get((int) n - 1) : null;
    }

    /**
     * 원격 PC가 디스크에 가진 세션 폴더 id 중 지워도 되는 것 (스펙 2026-12-18 §5.6). 판정은
     * {@link InterviewCheckoutCleanupPlanner#remoteDeletable} — 세션 상태는 500개씩 IN 조회하고 테이블 최대 id는 한 번만 읽는다.
     * 조회가 실패하면 예외가 올라가 아무것도 지우라고 하지 않는다(fail-closed).
     */
    @Transactional(readOnly = true)
    public List<Long> cleanupCandidates(String workerId, List<Long> sessionIds) {
        if (sessionIds == null || sessionIds.isEmpty()) return List.of();
        if (sessionIds.size() > CLEANUP_MAX_IDS) {
            throw new TaskException(HttpStatus.BAD_REQUEST, "한 번에 " + CLEANUP_MAX_IDS + "개까지만 물을 수 있습니다");
        }
        List<Long> ids = sessionIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        Map<Long, InterviewSessionRepository.RemoteCleanupState> rows = new java.util.HashMap<>();
        for (int i = 0; i < ids.size(); i += CLEANUP_CHUNK) {
            for (InterviewSessionRepository.RemoteCleanupState r
                    : sessionRepo.findRemoteCleanupStates(ids.subList(i, Math.min(i + CLEANUP_CHUNK, ids.size())))) {
                rows.put(r.getId(), r);
            }
        }
        Long maxId = sessionRepo.findMaxId();
        Instant now = clock.instant();
        Duration retention = Duration.ofDays(Math.max(1, checkoutRetentionDays));
        List<Long> out = new ArrayList<>();
        for (Long id : ids) {
            InterviewSessionRepository.RemoteCleanupState r = rows.get(id);
            InterviewCheckoutCleanupPlanner.SessionRow row = r == null ? null
                    : new InterviewCheckoutCleanupPlanner.SessionRow(r.getStatus(), r.getLastActivityAt());
            if (InterviewCheckoutCleanupPlanner.remoteDeletable(id, row, r == null ? null : r.getPinnedWorkerId(),
                    workerId, maxId, now, retention)) {
                out.add(id);
            }
        }
        return out;
    }

    /** QUESTION이면 {dir}/question-{sid} 절대경로(러너 Read 게이트의 두 번째 허용 루트), INTERVIEW면 null. */
    private String attachmentRootFor(InterviewSession s) {
        if (!s.isQuestion()) return null;
        return attachmentStorage.absolutePathOf(attachmentStorage.questionRootRelative(s.getId()));
    }

    private InterviewClaimResponse.AttachmentRef toRef(QuestionAttachment a) {
        return toRef(a.getId(), a.getOriginalFilename(), a.getStoredPath(), a.getContentType(), a.getSizeBytes(),
                a.getExtractedTextPath(), a.getRendition(), null);
    }

    /** 작업 첨부 — 추출본도 싣고, 질문에서 이어받았으면 그 질문 id (스펙 2026-10-27 §7.1). */
    private InterviewClaimResponse.AttachmentRef toRef(TaskAttachment a, Long sourceQuestionId) {
        return toRef(a.getId(), a.getOriginalFilename(), a.getStoredPath(), a.getContentType(), a.getSizeBytes(),
                a.getExtractedTextPath(), a.getRendition(),
                a.getSourceQuestionAttachmentId() != null ? sourceQuestionId : null);
    }

    private InterviewClaimResponse.AttachmentRef toRef(long id, String fileName, String storedPath, String contentType,
                                                       long sizeBytes, String extractedTextPath,
                                                       AttachmentRendition r, Long inheritedFromQuestionId) {
        String abs = attachmentStorage.absolutePathOf(storedPath);
        String txt = extractedTextPath == null ? null : attachmentStorage.absolutePathOf(extractedTextPath);
        RenderStatus status = r == null || r.getStatus() == null ? RenderStatus.NONE : r.getStatus();
        List<String> slides = List.of();
        List<String> media = List.of();
        Integer totalPages = null;
        String note = null;
        switch (status) {
            case DONE -> {
                String dir = r.getDir() != null ? r.getDir() : attachmentStorage.renderDirRelativePath(storedPath);
                java.nio.file.Path renderDir = attachmentStorage.resolve(dir);
                slides = slidePaths(renderDir, r.getPageCount() == null ? 0 : r.getPageCount());
                if (slides.isEmpty()) note = RENDER_NOTE_CLEANED;
                totalPages = r.getTotalPages();
                media = mediaPaths(renderDir);
            }
            case FAILED, SKIPPED -> note = RENDER_NOTE_MISSING_PREFIX + (r.getError() == null ? "" : r.getError());
            case PENDING, RUNNING -> note = RENDER_NOTE_PENDING;
            case NONE -> { }
        }
        return new InterviewClaimResponse.AttachmentRef(id, fileName, abs, contentType, sizeBytes, txt,
                slides, totalPages, media, note, inheritedFromQuestionId);
    }

    /** slide-001.png..slide-{pageCount}.png 절대경로. 첫 파일이 없으면(정리됨) 빈 목록 (스펙 2026-10-27 §7.1). */
    static List<String> slidePaths(java.nio.file.Path renderDir, int pageCount) {
        if (pageCount <= 0 || !Files.isRegularFile(renderDir.resolve(slideName(1)))) return List.of();
        List<String> out = new ArrayList<>(pageCount);
        for (int i = 1; i <= pageCount; i++) out.add(renderDir.resolve(slideName(i)).toString());
        return out;
    }

    private static String slideName(int page) {
        return String.format("slide-%03d.png", page);
    }

    /** {renderDir}/media 아래 일반 파일 절대경로(이름순). 폴더가 없거나 못 읽으면 빈 목록. */
    static List<String> mediaPaths(java.nio.file.Path renderDir) {
        java.nio.file.Path mediaDir = renderDir.resolve("media");
        if (!Files.isDirectory(mediaDir)) return List.of();
        try (java.util.stream.Stream<java.nio.file.Path> files = Files.list(mediaDir)) {
            return files.filter(Files::isRegularFile)
                    .sorted(java.util.Comparator.comparing(p -> p.getFileName().toString()))
                    .map(java.nio.file.Path::toString)
                    .toList();
        } catch (java.io.IOException | java.io.UncheckedIOException e) {
            return List.of();
        }
    }

    /**
     * 워커가 질문(평문) emit → AWAITING_INPUT, 워커 반납.
     * turn(role=assistant) 저장 + claude_session_id 캡처 + 비용 누적.
     * 간단 인터뷰의 질문 보고에 입력 폼(surface)이 실려 오면 {@link TurnSurfaceGuard}를 통과한 것만 그 턴에 저장한다.
     */
    @Transactional
    public InterviewTurn recordQuestion(Long sessionId, String workerId, Integer claimSeq, WorkerQuestionRequest req) {
        InterviewSession s = requireSessionForUpdate(sessionId);
        if (s.getStatus() != InterviewStatus.RUNNING) {
            throw TaskException.conflict("인터뷰중 상태에서만 질문을 보고할 수 있습니다 (현재: "
                    + s.getStatus().dbValue() + ")");
        }
        requireWorker(s, workerId, claimSeq);
        if (req.claudeSessionId() != null && !req.claudeSessionId().isBlank()) {
            s.setClaudeSessionId(req.claudeSessionId());
        }
        addUsage(s, req.costUsd(), req.inputTokens(), req.outputTokens(),
                req.cacheCreationTokens(), req.cacheReadTokens());
        // 컨텍스트 스냅샷(스펙 2026-09-05 §4.2): 마지막 턴 값으로 덮어쓴다. 미보고(null)면 이전 값 유지.
        if (req.contextTokens() != null) s.setContextTokens(req.contextTokens());
        if (req.contextWindow() != null) s.setContextWindow(req.contextWindow());
        applyRefStates(s, req.refStates());
        s.setRestartRequeueCount(0); // 턴이 정상 종료 → 재기동 재개 횟수는 턴 단위(D13)
        String kind = req.kind() == null || req.kind().isBlank() ? "question" : req.kind();
        // 입력 폼(스펙 2026-12-03 §6): 질문 세션이 아니고 kind=question일 때만 받는다. 상한을 못 지키면 surface만 버리고 턴은 정상 저장한다.
        Map<String, Object> surface = !s.isQuestion() && "question".equals(kind)
                ? TurnSurfaceGuard.sanitize(req.surface()) : null;
        InterviewTurn turn = appendTurn(sessionId, "assistant", kind,
                req.content() == null ? "" : req.content(), null, surface);
        bindMockups(s, turn);
        s.setStatus(InterviewStatus.AWAITING_INPUT);
        s.setWorkerId(null);
        s.setClaimedAt(null);
        // 질문 세션은 phase 개념이 없다 (스펙 §4) — brainstorming 표기를 남기지 않는다.
        if (!s.isQuestion()) s.setCurrentPhase("brainstorming");
        touch(s);
        mirrorTask(s, TaskStatus.INTERVIEW_INPUT, workerId, "인터뷰 질문 도착 → 관리자 답변 대기");
        return turn;
    }

    /**
     * 러너가 보고한 참조 repo 준비 결과를 세션의 현재 참조에 반영한다 (스펙 2026-10-22 §4.5).
     * 상태마다 {@link RefRepo#matches}(카탈로그 id + 브랜치)인 원소에만 적용하고, 그새 빠진 참조의 보고는 무시한다.
     * <ul>
     *   <li>error가 있으면 그 사유를 기록한다(같은 상태의 sha는 무시). 이미 고정된 커밋·시각은 건드리지 않는다.
     *       저장하는 값은 자격증명을 한 번 더 가리고({@link GitRemotes#mask}) {@value #REF_ERROR_MAX_LENGTH}자로 자른 것이다
     *       ({@link #storedRefError}) — 러너가 이미 가리고 줄여 보내지만 워커 API는 러너의 출력을 그대로 믿지 않는다.</li>
     *   <li>아니고 sha가 온전한 커밋 id(40자·64자 16진수, {@link #isFullSha})면 처음 받은 커밋으로 고정하고 낡은 error를
     *       지운다 — 이미 고정된 sha는 바뀌지 않는다({@link RefRepo#pinned}). 형식이 다른 sha는 무시한다(error도 그대로) —
     *       화면이 '고정'으로 보여 준 참조가 구현(워커 isFullSha와 같은 정의)에서 형식 오류로 실패하지 않게(스펙 2026-10-24 §4.5).</li>
     *   <li>둘 다 없으면 무시한다.</li>
     * </ul>
     * 바뀐 게 있을 때만 목록을 갈아 끼운다. refStates가 null이거나 비면(구버전 러너·참조 없는 질문) 아무것도 하지 않는다.
     * 질문 보고(recordQuestion)와 계획 보고(recordPlan) 모두 이 메서드를 쓴다.
     */
    private void applyRefStates(InterviewSession s, List<WorkerQuestionRequest.RefState> states) {
        if (states == null || states.isEmpty() || s.getRefRepos() == null || s.getRefRepos().isEmpty()) return;
        List<RefRepo> next = new ArrayList<>(s.getRefRepos());
        boolean changed = false;
        for (WorkerQuestionRequest.RefState st : states) {
            if (st == null) continue;
            for (int i = 0; i < next.size(); i++) {
                RefRepo cur = next.get(i);
                if (!cur.matches(st.catalogId(), st.branch())) continue;
                RefRepo upd;
                if (st.error() != null) {
                    upd = cur.withError(storedRefError(st.error()));
                } else if (isFullSha(st.sha())) {
                    upd = cur.pinned(st.sha(), OffsetDateTime.now().toString());
                } else {
                    continue;
                }
                if (!upd.equals(cur)) {
                    next.set(i, upd);
                    changed = true;
                }
            }
        }
        if (changed) s.setRefRepos(new ArrayList<>(next));
    }

    /** 고정 커밋으로 인정하는 sha — 40자(SHA-1)·64자(SHA-256) 16진수, 대소문자 무관 (워커 isFullSha와 같은 정의). */
    private static final Pattern FULL_SHA = Pattern.compile("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}");

    private static boolean isFullSha(String sha) {
        return sha != null && FULL_SHA.matcher(sha).matches();
    }

    /** 저장하는 참조 실패 사유의 글자 수 상한(UTF-16 단위). 러너는 이미 200자 이내로 줄여 보내므로 이 값은 방어용이다. */
    static final int REF_ERROR_MAX_LENGTH = 500;

    /**
     * 러너가 보고한 참조 실패 사유를 저장 형태로 바꾼다 — 자격증명을 가리고 나서 {@value #REF_ERROR_MAX_LENGTH}자로 자른다
     * ({@link GitRemotes#maskAndCut}). 서로게이트 쌍의 반쪽을 남기지 않으므로 JSONB 직렬화가 깨져 답변 보고 전체가 500이 되지 않는다.
     */
    private static String storedRefError(String error) {
        return GitRemotes.maskAndCut(error, REF_ERROR_MAX_LENGTH);
    }

    /**
     * writing-plans 완료 → PLAN_READY. design+plan 영속화, 비용 누적, 참조 repo 준비 결과 반영, 워커 반납.
     * 참조 결과도 반영해야 마지막 답변에서 더한 참조가 계획 턴에 처음 받아졌을 때 커밋이 고정된다 (스펙 2026-10-24 §4.5).
     * <p>계획 고쳐 달라기 (설계 2026-11-03-interview-superpowers-toggle §4.1):
     * <ul>
     *   <li>claudeSessionId가 비어 있지 않으면 저장한다(recordQuestion과 같은 규칙) — 첫 턴에 바로 계획이 나온 간단 인터뷰는
     *       질문 보고가 없으므로 여기서 저장해야 고쳐 달라기가 새 kickoff가 아니라 같은 대화의 resume이 된다.</li>
     *   <li>interview_plan은 PK가 session_id라 고친 계획이 같은 행을 덮어쓴다 — confirm·구현 claim은 늘 최신 계획을 읽는다.
     *       이전 계획 본문은 design 턴에 남기려고 간단 인터뷰(끔)만 design 턴 본문에 계획 본문을 함께 담는다({@link #designTurnContent}).</li>
     * </ul>
     */
    @Transactional
    public InterviewPlan recordPlan(Long sessionId, String workerId, Integer claimSeq, WorkerPlanRequest req) {
        InterviewSession s = requireSessionForUpdate(sessionId);
        requireNotQuestion(s, "플랜 보고");
        if (s.getStatus() != InterviewStatus.RUNNING) {
            throw TaskException.conflict("인터뷰중 상태에서만 플랜을 보고할 수 있습니다 (현재: "
                    + s.getStatus().dbValue() + ")");
        }
        requireWorker(s, workerId, claimSeq);
        if (req.claudeSessionId() != null && !req.claudeSessionId().isBlank()) {
            s.setClaudeSessionId(req.claudeSessionId());
        }
        addUsage(s, req.costUsd(), req.inputTokens(), req.outputTokens(),
                req.cacheCreationTokens(), req.cacheReadTokens());
        applyRefStates(s, req.refStates());
        s.setRestartRequeueCount(0); // 턴이 정상 종료 → 재기동 재개 횟수는 턴 단위(D13)
        InterviewPlan plan = planRepo.save(InterviewPlan.create(sessionId,
                req.designMarkdown(), req.planMarkdown(), req.planJson(),
                req.durationMs(), s.getTotalCostUsd()));
        InterviewTurn design = appendTurn(sessionId, "assistant", "design", designTurnContent(s, req));
        bindMockups(s, design); // 계획 턴의 목업은 design 턴에 묶인다(turn_kind = design)
        s.setStatus(InterviewStatus.PLAN_READY);
        s.setWorkerId(null);
        s.setClaimedAt(null);
        s.setCurrentPhase("writing-plans");
        touch(s);
        mirrorTask(s, TaskStatus.INTERVIEW_REVIEW, workerId, "플랜 생성 완료 → 확정 대기");
        return plan;
    }

    /**
     * 계획 보고의 design 턴 본문. 켬은 지금처럼 design만(null이면 "") — 바이트 그대로.
     * 끔(간단 인터뷰)은 계획 본문을 함께 담는다: design이 있으면 design + 빈 줄 + 계획, 없으면(공백뿐 포함) 계획만.
     * 간단 인터뷰는 design이 대개 비어 있고 interview_plan 행은 고친 계획이 덮어쓰므로, 이렇게 해야 고치기 전 계획이 대화 기록에 남는다
     * (설계 2026-11-03-interview-superpowers-toggle §4.1). 계획 본문이 비어 오면 덧붙일 것이 없어 켬과 같다.
     * interview_plan의 design 칸은 보고 그대로다 — confirm이 그 값을 task_analysis.markdown_result(design 전용)로 옮긴다.
     */
    private static String designTurnContent(InterviewSession s, WorkerPlanRequest req) {
        String design = req.designMarkdown() == null ? "" : req.designMarkdown();
        String plan = req.planMarkdown();
        if (s.isSuperpowersEnabled() || plan == null || plan.isBlank()) return design;
        return design.isBlank() ? plan : design + "\n\n" + plan;
    }

    /**
     * 워커 heartbeat — 생존 신호는 last_activity_at에만 기록한다 (touch).
     * claimed_at은 갱신하지 않는다: claimed_at은 "이 턴이 시작된 시각"(claim이 기록)이고
     * 스윕의 wall-clock 백스톱 기준이다. heartbeat가 이를 갱신하면 SDK가 행업해도
     * (워커 프로세스는 살아서 계속 heartbeat) stale-RUNNING 회수가 영영 발동하지 않는다.
     */
    @Transactional
    public void heartbeat(Long sessionId, String workerId, Integer claimSeq) {
        InterviewSession s = requireSessionForUpdate(sessionId);
        // 큐에 돌아간(QUEUED, 주인 없음) 세션을 touch하면 재claim 대기 시각만 밀린다 — RUNNING일 때만 받는다
        if (s.getStatus() != InterviewStatus.RUNNING) {
            throw TaskException.conflict("인터뷰중 상태에서만 heartbeat를 받을 수 있습니다 (현재: "
                    + s.getStatus().dbValue() + ")");
        }
        requireWorker(s, workerId, claimSeq);
        touch(s);
    }

    /** 시스템/스윕용 실패 처리 → FAILED. terminal 상태에선 거부. */
    @Transactional
    public FailOutcome fail(Long sessionId, String actor, String reason) {
        InterviewSession s = requireSessionForUpdate(sessionId);
        InterviewStatus st = s.getStatus();
        if (st != InterviewStatus.QUEUED && st != InterviewStatus.RUNNING
                && st != InterviewStatus.AWAITING_INPUT) {
            throw TaskException.conflict("진행중 인터뷰만 실패 처리할 수 있습니다 (현재: "
                    + st.dbValue() + ")");
        }
        return doFail(s, actor, reason);
    }

    /**
     * 워커발 실패 보고 — 소유권 강제 버전. RUNNING + 소유 워커일 때만 FAILED로 전이한다.
     * 워커는 RUNNING 세션만 소유하므로, 지각 도착한 실패 보고(턴 타임아웃 fail이
     * in-flight postQuestion과 경합하는 경계 등)가 이미 질문을 전달해 AWAITING_INPUT이
     * 된 세션이나 다른 워커가 재클레임한 세션을 파괴하지 못하게 409로 거절한다.
     * 스윕/시스템 경로는 기존 fail()을 그대로 쓴다.
     */
    @Transactional
    public FailOutcome failFromWorker(Long sessionId, String workerId, Integer claimSeq, String reason) {
        InterviewSession s = requireSessionForUpdate(sessionId);
        if (s.getStatus() != InterviewStatus.RUNNING) {
            throw TaskException.conflict("인터뷰중(워커 소유) 상태에서만 워커 실패 보고를 받을 수 있습니다 (현재: "
                    + s.getStatus().dbValue() + ")");
        }
        requireWorker(s, workerId, claimSeq);
        return doFail(s, workerId, reason);
    }

    private FailOutcome doFail(InterviewSession s, String actor, String reason) {
        // 세션 종류에 맞는 라벨을 노트에 그대로 넣는다 — 프론트 배너가 이 문장을 접두사 없이 쓴다
        // (질문 세션 배너는 '답변 실패', 인터뷰는 '인터뷰 실패').
        String label = s.getKind() == InterviewKind.QUESTION ? "답변 실패" : "인터뷰 실패";
        InterviewTurn note = appendTurn(s.getId(), "system", "note",
                label + ": " + (reason == null ? "원인 미상" : reason));
        s.setStatus(InterviewStatus.FAILED);
        s.setWorkerId(null);
        s.setClaimedAt(null);
        touch(s);
        discardUnboundMockups(s);
        mirrorTask(s, TaskStatus.AWAITING_APPROVAL, actor, "인터뷰 실패 → 승인대기 복귀");
        return new FailOutcome(s, note);
    }

    /**
     * 사용자 답변 → AWAITING_INPUT → QUEUED 재큐. idempotent:
     * 같은 replyToSeq에 응답하는 user answer 턴이 이미 있으면 무시 (reply_to_seq 컬럼이 키).
     * <p>계획 고쳐 달라기 (설계 2026-11-03-interview-superpowers-toggle §4.1): 간단 인터뷰(superpowers 끔) 작업 세션은
     * PLAN_READY에서도 받는다 — 같은 user/answer 턴으로 남기고 PLAN_READY → QUEUED, 작업은 플랜승인대기 → 인터뷰중
     * (이력 {@code 계획 수정 요청 → 인터뷰 재개}). 화면은 replyToSeq를 null로 보내므로(계획의 design 턴 seq를 모른다) 중복 no-op이 아니라
     * 두 번째 제출은 아래 상태 검사의 409로 막힌다. 켬 세션의 PLAN_READY는 지금처럼 409·같은 메시지다.
     */
    @Transactional
    public AnswerOutcome submitAnswer(Long sessionId, String actorId, boolean isAdmin, AnswerRequest req) {
        InterviewSession s = requireSessionForUpdate(sessionId);
        requireOwner(s, actorId, isAdmin);
        // idempotency: 같은 replyToSeq에 대한 user answer 턴이 이미 있으면 중복 → 무시 (상태 무관).
        // status 가드보다 먼저 검사해야 한다 — 1차 답변이 이미 AWAITING_INPUT→QUEUED로 전이시킨 뒤
        // 동일 답변이 재제출되면(클라 재시도/더블서밋) conflict가 아니라 no-op 성공이어야 하기 때문.
        if (req.replyToSeq() != null) {
            boolean already = turnRepo.findBySessionIdOrderBySeqAsc(sessionId).stream()
                    .anyMatch(t -> "user".equals(t.getRole()) && "answer".equals(t.getKind())
                            && req.replyToSeq().equals(t.getReplyToSeq()));
            if (already) return new AnswerOutcome(s, null); // no-op, 상태 유지, 턴 없음
        }
        // 질문 세션은 PLAN_READY가 되지 않는다 — !isQuestion()은 방어다(질문 세션은 superpowers 값을 보지 않는다)
        boolean planFix = s.getStatus() == InterviewStatus.PLAN_READY
                && !s.isSuperpowersEnabled() && !s.isQuestion();
        if (s.getStatus() != InterviewStatus.AWAITING_INPUT && !planFix) {
            throw TaskException.conflict("입력대기 상태에서만 답변할 수 있습니다 (현재: "
                    + s.getStatus().dbValue() + ")");
        }
        InterviewTurn answer = appendTurn(sessionId, "user", "answer", req.answer(), req.replyToSeq());
        s.setStatus(InterviewStatus.QUEUED);
        touch(s);
        mirrorTask(s, TaskStatus.INTERVIEWING, actorId,
                planFix ? "계획 수정 요청 → 인터뷰 재개" : "관리자 답변 → 인터뷰 재개");
        return new AnswerOutcome(s, answer.getSeq());
    }

    /**
     * 작업 인터뷰 답변(관리자) + 대화 중 참조 repo 변경 (스펙 2026-10-24 §4.3). 1단계 질문 ask와 같은 순서·규칙:
     * submitAnswer(재큐, 중복 제출은 no-op) → {@link RefRepoChanges#diff}(대상 = 세션의 repoCatalogId; null = 유지, [] = 전부 해제,
     * 같은 집합 = 검증 없는 no-op, 다르면 새로 들어오는 짝만 검증) → 바뀌었으면 세션 참조 갱신 + system 메모.
     * 한 트랜잭션이라 참조가 거절(400)되면 답변 턴·재큐·작업 상태 미러링까지 함께 롤백된다. 유지되는 짝은 기존 원소(고정 커밋 포함)를
     * 그대로 두고, 다음 claim이 현재 목록을 다시 읽으므로 러너는 다음 턴부터 새 목록으로 받는다.
     */
    @Transactional
    public AnswerResult submitAnswerWithRefs(Long sessionId, String adminId, AnswerRequest req) {
        AnswerOutcome outcome = submitAnswer(sessionId, adminId, true, req);
        InterviewSession s = outcome.session();
        RefRepoChanges.Change change =
                RefRepoChanges.diff(s.getRepoCatalogId(), s.getRefRepos(), req.refRepos(), repoCatalogService);
        if (change == null) return new AnswerResult(outcome, null);
        s.setRefRepos(new ArrayList<>(change.next()));
        return new AnswerResult(outcome, appendSystemNote(s.getId(), RefRepoChanges.systemNote(change)));
    }

    /** 이 워커가 잡고 있는(RUNNING) 세션 id들 — 기동 정합 대상. */
    @Transactional(readOnly = true)
    public List<Long> runningSessionIdsOf(String workerId) {
        return sessionRepo.findRunningIdsByWorker(workerId);
    }

    /**
     * 인터뷰 서비스 재기동 정합 — 이 워커가 RUNNING으로 잡고 있던 세션 1건을 QUEUED로 되돌려 같은 답을 다시 돌린다.
     * 횟수(restart_requeue_count)는 턴 단위다: recordQuestion/recordPlan(정상 종료)이 0으로 되돌린다.
     * 상한({@value #MAX_RESTART_RELEASES}회) 소진이면 기존 doFail 경로로 FAILED.
     * RUNNING이 아니거나 다른 워커 소유면 아무것도 바꾸지 않고 empty — 정합 호출과 경합한 정상 보고·회수를 건드리지 않는다.
     */
    @Transactional
    public Optional<RestartOutcome> releaseForRestart(Long sessionId, String workerId) {
        InterviewSession s = requireSessionForUpdate(sessionId);
        if (s.getStatus() != InterviewStatus.RUNNING || !java.util.Objects.equals(s.getWorkerId(), workerId)) {
            return Optional.empty();
        }
        // 문구 앞부분("인터뷰 서비스가 다시 시작돼")을 인터뷰 서비스 interviewMode.ts resumedAfterRestart가 본다 — 바꾸면 둘 다 고친다
        return requeue(s, "worker-restart", "인터뷰 서비스가 다시 시작돼 이 단계를 다시 진행합니다.",
                "인터뷰 서비스 재기동 → 인터뷰 재개",
                "인터뷰 서비스 재기동으로 중단(자동 재개 " + MAX_RESTART_RELEASES + "회 소진)");
    }

    /**
     * 답변 도중 하트비트 두절(PC 사망) — 실패 대신 QUEUED로 되돌린다(스펙 2026-12-18 §5.3). 스케줄러 잡이 부르므로 워커·claimSeq 검사는 없고 RUNNING이면 된다.
     * 고정 워커(pinnedWorkerId)와 claudeSessionId는 그대로 둔다 — 고정 PC가 돌아오면 이어서, 10분 넘게 안 오면 claim의 이어받기가 다른 PC에 넘긴다.
     * 재큐 횟수는 releaseForRestart와 같은 턴당 {@value #MAX_RESTART_RELEASES}회를 같이 쓰고 소진이면 FAILED.
     */
    @Transactional
    public Optional<RestartOutcome> requeueDead(Long sessionId) {
        InterviewSession s = requireSessionForUpdate(sessionId);
        if (s.getStatus() != InterviewStatus.RUNNING) {
            return Optional.empty();
        }
        String note = s.isQuestion() ? DEAD_REQUEUE_NOTE_QUESTION : DEAD_REQUEUE_NOTE_INTERVIEW;
        return requeue(s, "stale-recovery", note, "인터뷰 PC 두절 → 인터뷰 재개",
                "heartbeat 두절(" + runningDeadSeconds + "초) — 자동 재개 " + MAX_RESTART_RELEASES + "회 소진");
    }

    /** releaseForRestart·requeueDead 공용 — 횟수 확인 → QUEUED(워커·claimedAt 비움, 횟수 +1) 또는 소진이면 doFail. 호출자가 RUNNING·소유를 먼저 확인한다. */
    private Optional<RestartOutcome> requeue(InterviewSession s, String actor, String noteText,
                                             String mirrorReason, String exhaustedReason) {
        if (s.getRestartRequeueCount() >= MAX_RESTART_RELEASES) {
            FailOutcome f = doFail(s, actor, exhaustedReason);
            return Optional.of(new RestartOutcome(f.session(), f.note(), false));
        }
        s.setStatus(InterviewStatus.QUEUED);
        s.setWorkerId(null);
        s.setClaimedAt(null);
        s.setRestartRequeueCount(s.getRestartRequeueCount() + 1);
        touch(s);
        discardUnboundMockups(s); // 같은 턴을 처음부터 다시 돌리므로 끊긴 턴이 올린 목업은 버린다
        InterviewTurn note = appendTurn(s.getId(), "system", "note", noteText);
        mirrorTask(s, TaskStatus.INTERVIEWING, actor, mirrorReason);
        return Optional.of(new RestartOutcome(s, note, true));
    }


    /** 사용자 취소 — QUEUED/RUNNING/AWAITING_INPUT/PLAN_READY에서만. */
    @Transactional
    public InterviewSession cancel(Long sessionId, String actorId, boolean isAdmin) {
        InterviewSession s = requireSessionForUpdate(sessionId);
        requireOwner(s, actorId, isAdmin);
        InterviewStatus st = s.getStatus();
        if (st != InterviewStatus.QUEUED && st != InterviewStatus.RUNNING
                && st != InterviewStatus.AWAITING_INPUT && st != InterviewStatus.PLAN_READY) {
            throw TaskException.conflict("진행중 인터뷰만 취소할 수 있습니다 (현재: " + st.dbValue() + ")");
        }
        appendTurn(sessionId, "system", "note", "사용자 취소");
        s.setStatus(InterviewStatus.CANCELLED);
        s.setWorkerId(null);
        s.setClaimedAt(null);
        touch(s);
        discardUnboundMockups(s);
        mirrorTask(s, TaskStatus.AWAITING_APPROVAL, actorId, "인터뷰 취소 → 승인대기 복귀");
        return s;
    }

    /**
     * TTL 초과 → EXPIRED. AWAITING_INPUT(사람 미복귀) 또는 QUEUED(인터뷰 서비스 미처리) 한정.
     * QUEUED 만료도 task 미러는 AWAITING_APPROVAL 복귀가 맞다 — 승인 시 task가 INTERVIEWING이 됐으므로.
     */
    @Transactional
    public InterviewSession expire(Long sessionId, String reason) {
        InterviewSession s = requireSessionForUpdate(sessionId);
        if (s.getStatus() != InterviewStatus.AWAITING_INPUT
                && s.getStatus() != InterviewStatus.QUEUED) {
            throw TaskException.conflict("인터뷰대기/입력대기 상태에서만 만료할 수 있습니다 (현재: "
                    + s.getStatus().dbValue() + ")");
        }
        appendTurn(sessionId, "system", "note", "만료: " + (reason == null ? "idle TTL 초과" : reason));
        s.setStatus(InterviewStatus.EXPIRED);
        touch(s);
        discardUnboundMockups(s);
        mirrorTask(s, TaskStatus.AWAITING_APPROVAL, "system", "인터뷰 만료 → 승인대기 복귀");
        return s;
    }

    /**
     * 플랜 확정 — 세션 PLAN_READY + task 플랜승인대기 → task 구현대기|디자인대기, 세션 REGISTERED.
     *
     * TaskAnalysis 프리필 계약(고정):
     *   markdown_result = design_markdown ONLY (합본 X)
     *   subtasks_json   = plan_json
     *   claude_log      = null
     *   duration_ms     = plan.durationMs
     * 확정이 곧 승인이므로 approved=true로 저장한다 (별도 승인 게이트 없음).
     */
    @Transactional
    public Long confirm(Long sessionId, String adminId, boolean designRequested) {
        return confirm(sessionId, adminId, designRequested, ImplementationMode.DIRECT);
    }

    /** mode: 확정 때 고른 구현 방식 — null이면 직접 (스펙 2026-10-15 §5.1). */
    @Transactional
    public Long confirm(Long sessionId, String adminId, boolean designRequested, ImplementationMode mode) {
        return confirm(sessionId, adminId, designRequested, mode, List.of());
    }

    /**
     * mockupIds: 확정 때 고른 인터뷰 목업 id (스펙 2026-11-03 §7) — null·빈 목록이면 고른 것 없음. 이 세션의 버리지 않은
     * 목업이 아니거나 10개를 넘으면 상태를 바꾸기 전에 400.
     */
    @Transactional
    public Long confirm(Long sessionId, String adminId, boolean designRequested, ImplementationMode mode,
                        List<Long> mockupIds) {
        InterviewSession s = requireSessionForUpdate(sessionId);
        requireNotQuestion(s, "확정");
        if (s.getStatus() != InterviewStatus.PLAN_READY) {
            throw TaskException.conflict("플랜완료 상태에서만 확정할 수 있습니다 (현재: "
                    + s.getStatus().dbValue() + ")");
        }
        if (s.getTaskId() == null) {
            throw TaskException.conflict("작업에 연결되지 않은 세션입니다");
        }
        // task도 비관적 락(FOR UPDATE) — softDelete/approve 등 task 진입점과 경합 시 갱신된
        // 상태를 재판정한다(무락이면 상태 가드가 낡은 스냅샷을 보고 이중 전이·lost update 가능).
        // 락 순서는 세션 → task (cancel 등 동일 순서의 세션 진입점과는 대기-재판정으로 수렴).
        Task t = taskRepo.findActiveByIdForUpdate(s.getTaskId()).orElseThrow(TaskException::notFound);
        if (t.getStatus() != TaskStatus.INTERVIEW_REVIEW) {
            throw TaskException.conflict("플랜승인대기 상태에서만 확정할 수 있습니다 (현재: "
                    + t.getStatus().dbValue() + ")");
        }
        InterviewPlan plan = planRepo.findById(sessionId)
                .orElseThrow(() -> TaskException.conflict("인터뷰 플랜이 없습니다"));
        // 고른 목업 검증은 첫 상태 변경 전에 — 400이면 아무것도 바뀌지 않는다 (서비스가 없는 구성은 목업 없음)
        InterviewMockupService.ConfirmSelection mockups = mockupService == null
                ? InterviewMockupService.ConfirmSelection.EMPTY
                : mockupService.resolveForConfirm(sessionId, mockupIds, plan.getPlanMarkdown());

        TaskAnalysis a = TaskAnalysis.create(t.getId(), plan.getDesignMarkdown(),
                plan.getPlanJson(), null, plan.getDurationMs());
        a.setApproved(true);
        a.setApprovedBy(adminId);
        a.setApprovedAt(OffsetDateTime.now());
        analysisRepo.save(a);

        t.setDesignRequested(designRequested);
        t.setImplementationMode(mode == null ? ImplementationMode.DIRECT : mode);
        TaskStatus from = t.getStatus();
        TaskStatus to = designRequested ? TaskStatus.DESIGN_PENDING : TaskStatus.APPROVED;
        t.setStatus(to);
        t.setUpdatedAt(OffsetDateTime.now());
        historyRepo.save(TaskStatusHistory.log(t.getId(), from, to, "user", adminId,
                "플랜 확정 → " + to.dbValue() + " (interview_session " + sessionId
                        + ", 구현 방식: " + t.getImplementationMode().label() + ")"));
        copyPinnedRefs(s, t, to, adminId);
        t.setImplementationMockupIds(new ArrayList<>(mockups.idsByN()));
        t.setImplementationMockupExcluded(new ArrayList<>(mockups.excludedNumbers()));
        if (mockups.historyReason() != null) {
            historyRepo.save(TaskStatusHistory.log(t.getId(), to, to, "user", adminId, mockups.historyReason()));
        }

        // 인터뷰 사용량 이관 (스펙 §4.2) — 세션당 confirm 1회(PLAN_READY 가드)라 이중 누적 없음.
        if ((s.getTotalCostUsd() != null && s.getTotalCostUsd().signum() > 0)
                || s.getInputTokens() > 0 || s.getOutputTokens() > 0
                || s.getCacheCreationTokens() > 0 || s.getCacheReadTokens() > 0) {
            stageUsageRepo.accumulate(t.getId(), TaskStageUsage.STAGE_INTERVIEW,
                    s.getTotalCostUsd() == null ? BigDecimal.ZERO : s.getTotalCostUsd(),
                    s.getInputTokens(), s.getOutputTokens(),
                    s.getCacheCreationTokens(), s.getCacheReadTokens());
        }

        s.setStatus(InterviewStatus.REGISTERED);
        touch(s);
        return t.getId();
    }

    /**
     * 확정 때 세션의 참조를 작업으로 넘긴다 (스펙 2026-10-24 §3.2·§4.6) — 고정 커밋(sha)이 있는 원소만 error를 비워 복사하고,
     * 인터뷰에서 한 번도 받지 못한 원소(sha 없음)는 뺀다. 세션 참조가 비면 작업 참조도 []로 덮는다(인터뷰 중 모두 뺀 경우).
     * 세션에 참조가 있었으면 기존 확정 이력(문구 불변) 다음에 같은 상태의 별도 이력 행을 남긴다:
     * {@code 구현 참조: {별칭}({브랜치})@{sha7}, …}(고정된 것이 없으면 {@code 없음}) + 뺀 것이 있으면
     * {@code  / 제외(인터뷰에서 받지 못함): {별칭}({브랜치}), …}. 확정은 막지 않는다.
     */
    private void copyPinnedRefs(InterviewSession s, Task t, TaskStatus to, String adminId) {
        List<RefRepo> sessionRefs = s.getRefRepos() == null ? List.of() : s.getRefRepos();
        List<RefRepo> pinned = sessionRefs.stream().filter(r -> r.sha() != null && !r.sha().isBlank())
                .map(r -> r.withError(null)).toList();
        t.setRefRepos(new ArrayList<>(pinned));
        if (sessionRefs.isEmpty()) return;
        List<RefRepo> excluded = sessionRefs.stream().filter(r -> r.sha() == null || r.sha().isBlank()).toList();
        String reason = "구현 참조: " + (pinned.isEmpty() ? "없음" : pinned.stream()
                .map(r -> r.label() + "@" + r.sha().substring(0, Math.min(7, r.sha().length())))
                .collect(Collectors.joining(", ")));
        if (!excluded.isEmpty()) {
            reason += " / 제외(인터뷰에서 받지 못함): "
                    + excluded.stream().map(RefRepo::label).collect(Collectors.joining(", "));
        }
        historyRepo.save(TaskStatusHistory.log(t.getId(), to, to, "user", adminId, reason));
    }

    /** ACL 검증 후 세션 반환 (소유자/관리자만). 스트림 구독 전 권한 체크에도 사용. */
    @Transactional(readOnly = true)
    public InterviewSession getForView(Long id, String viewerId, boolean isAdmin) {
        InterviewSession s = sessionRepo.findActiveById(id).orElseThrow(TaskException::notFound);
        requireOwner(s, viewerId, isAdmin);
        return s;
    }

    /**
     * 상세 뷰 조립 (status + turns + plan [+ 질문 첨부·MCP id]). ACL은 getForView가 강제.
     * QUESTION이면 첨부를 등록분(turn_seq null)/턴별로 나눠 싣는다 — 경로는 내보내지 않는다 (스펙 2026-09-13 §5.1).
     */
    @Transactional(readOnly = true)
    public InterviewResponse getResponse(Long id, String viewerId, boolean isAdmin) {
        InterviewSession s = getForView(id, viewerId, isAdmin);
        List<InterviewTurn> turns = turnRepo.findBySessionIdOrderBySeqAsc(id);
        InterviewPlan plan = planRepo.findById(id).orElse(null);
        // INTERVIEW — 목업 요약(html 없음)을 스냅샷에 싣는다: 패널이 스트림이 늦거나 끊겨도 목록·확정 체크 목록을 채운다. QUESTION은 []
        if (!s.isQuestion()) return InterviewResponse.of(s, turns, plan).withMockups(mockupSummaries(id));
        List<InterviewResponse.AttachmentView> kickoff = new ArrayList<>();
        Map<Integer, List<InterviewResponse.AttachmentView>> byTurn = new LinkedHashMap<>();
        // 정리 잡은 종료된 질문의 첨부만 지운다 — 진행 중이면 파일 검사 없이 false(없으면 실제 유실, 다운로드가 404로 알린다)
        boolean closed = AttachmentCleanupPlanner.QUESTION_CLOSED.contains(s.getStatus());
        for (QuestionAttachment a : questionAttachmentRepo.findBySessionIdOrderByIdAsc(id)) {
            boolean expired = closed && !Files.exists(attachmentStorage.resolve(a.getStoredPath()));
            InterviewResponse.AttachmentView v = new InterviewResponse.AttachmentView(
                    a.getId(), a.getOriginalFilename(), a.getContentType(), a.getSizeBytes(), expired);
            if (a.getTurnSeq() == null) kickoff.add(v);
            else byTurn.computeIfAbsent(a.getTurnSeq(), k -> new ArrayList<>()).add(v);
        }
        return InterviewResponse.of(s, turns, plan, kickoff, byTurn);
    }

    /**
     * 세션의 목업 목록(html 없음, 버린 것 제외, n 순, 스펙 2026-11-03 §5) — 워커 보고 뒤 SSE로 다시 밀 목록.
     * ACL 없음(호출자가 정한다). 목업 서비스가 없는 구성이면 빈 목록. 질문 세션은 업로드가 막혀 행이 없으므로 빈 목록이 나온다.
     */
    @Transactional(readOnly = true)
    public List<InterviewMockupSummary> mockupSummaries(Long sessionId) {
        return mockupService == null ? List.of() : mockupService.list(sessionId);
    }

    /** task 상세가 열 세션 — 최신 1건. */
    @Transactional(readOnly = true)
    public Optional<Long> latestSessionIdForTask(Long taskId) {
        return sessionRepo.findTopByTaskIdOrderByCreatedAtDesc(taskId).map(InterviewSession::getId);
    }

    /**
     * task 상세가 열 세션(최신 1건)의 id와 참조 사본 — 상세 조회가 최신 세션을 한 번만 읽도록 둘을 함께 돌려준다.
     * 참조는 인터뷰 단계일 때 보여 줄 값이다(고정 커밋·실패 사유 포함, 스펙 2026-10-24 §4.9). 세션이 없으면 empty,
     * 세션 값이 null이면 []. 인터뷰 방식(superpowersEnabled)은 세션 상태와 무관하게 그 세션 값이다
     * (설계 2026-11-03-interview-superpowers-toggle §4 — 작업 상세 {@code interviewSuperpowersEnabled}).
     */
    @Transactional(readOnly = true)
    public Optional<LatestSession> latestSessionForTask(Long taskId) {
        return sessionRepo.findTopByTaskIdOrderByCreatedAtDesc(taskId)
                .map(s -> new LatestSession(s.getId(),
                        s.getRefRepos() == null ? List.of() : List.copyOf(s.getRefRepos()),
                        s.isSuperpowersEnabled()));
    }

    /** {@link #latestSessionForTask}의 결과 — 최신 세션 id와 그 참조 사본, 그 세션의 인터뷰 방식(false = 간단 인터뷰). */
    public record LatestSession(Long id, List<RefRepo> refRepos, boolean superpowersEnabled) {
        /** 인터뷰 방식을 모르는 호출처(켬이 기본) — 2인자 호환. */
        public LatestSession(Long id, List<RefRepo> refRepos) {
            this(id, refRepos, true);
        }
    }

    /**
     * task의 전체 세션 이력 (최신순, 경량 — turns/plan 미포함).
     * ACL은 세션이 아니라 task 소유자 기준으로 통일: TaskController.get과 동일 의미론
     * (소프트삭제된 task는 404, 비소유자·비관리자는 403).
     */
    @Transactional(readOnly = true)
    public List<InterviewSummaryResponse> listForTask(Long taskId, String viewerId, boolean isAdmin) {
        Task t = taskRepo.findActiveById(taskId).orElseThrow(TaskException::notFound);
        if (!isAdmin && !t.isOwnedBy(viewerId)) {
            throw TaskException.forbidden();
        }
        return sessionRepo.findByTaskIdOrderByCreatedAtDesc(taskId).stream()
                .map(InterviewSummaryResponse::of)
                .toList();
    }

    /**
     * task 삭제 시 열린 세션을 닫는다. 워커가 이미 잡고 있어도 다음 보고에서 상태 가드에 걸려
     * 조용히 실패하므로(고아 컨테이너 같은 부작용 없음) 차단 대신 정리로 처리한다.
     * task 상태는 이미 삭제 대상이므로 미러링하지 않는다.
     */
    @Transactional
    public void closeOpenSessionsForTask(Long taskId, String actorId) {
        for (InterviewSession s : sessionRepo.findOpenByTaskId(taskId)) {
            appendTurn(s.getId(), "system", "note", "작업 삭제로 인터뷰 취소 (" + actorId + ")");
            s.setStatus(InterviewStatus.CANCELLED);
            s.setWorkerId(null);
            s.setClaimedAt(null);
            touch(s);
            discardUnboundMockups(s);
        }
    }

    /**
     * "이 대화로 작업 등록"이 첨부할 질문 대화 전문 (스펙 2026-10-24 §4.1). 등록자가 그 질문을 볼 수 있어야 한다 —
     * 없거나 질문이 아니면 404, 소유자도 관리자도 아니면 403(QuestionService.requireViewable과 같은 규칙).
     * 답변 중(QUEUED·RUNNING)이면 아직 대화가 끝나지 않았으므로 409. 끝난 질문(종료·만료·실패)도 등록할 수 있다.
     */
    @Transactional(readOnly = true)
    public String questionTranscript(Long questionId, String viewerId, boolean isAdmin) {
        InterviewSession q = requireKind(questionId, InterviewKind.QUESTION);
        requireOwner(q, viewerId, isAdmin);
        if (q.getStatus() == InterviewStatus.QUEUED || q.getStatus() == InterviewStatus.RUNNING) {
            throw TaskException.conflict("답변이 끝난 뒤에 작업으로 등록할 수 있습니다");
        }
        return QuestionTranscript.render(q, turnRepo.findBySessionIdOrderBySeqAsc(questionId),
                questionAttachmentRepo.findBySessionIdOrderByIdAsc(questionId));
    }

    /** 질문 세션은 플랜/등록 경로 진입 불가 (스펙 §6-③). 상태와 무관하게 400. */
    private void requireNotQuestion(InterviewSession s, String action) {
        if (s.isQuestion()) {
            throw new TaskException(HttpStatus.BAD_REQUEST, "질문 세션에서는 " + action + "이(가) 불가능합니다");
        }
    }

    /**
     * 컨트롤러 교차 kind 가드 — 다른 kind의 세션은 다른 리소스로 취급한다(404, 스펙 §5).
     * /api/interviews/*는 INTERVIEW만, /api/questions/*는 QUESTION만 조작 가능.
     */
    @Transactional(readOnly = true)
    public InterviewSession requireKind(Long id, InterviewKind kind) {
        InterviewSession s = sessionRepo.findActiveById(id).orElseThrow(TaskException::notFound);
        if (s.getKind() != kind) throw TaskException.notFound();
        return s;
    }

    private void requireOwner(InterviewSession s, String actorId, boolean isAdmin) {
        if (!s.isOwnedBy(actorId) && !isAdmin) {
            throw TaskException.forbidden();
        }
    }

    private InterviewSession requireSession(Long sessionId) {
        return sessionRepo.findActiveById(sessionId).orElseThrow(TaskException::notFound);
    }

    /**
     * 상태 전이용 잠금 로드(FOR UPDATE). claim(SKIP LOCKED)/스윕과 경합하는 전이는
     * 앞선 트랜잭션 커밋을 기다렸다가 갱신된 상태를 재판정해야 하므로 이쪽을 쓴다.
     */
    private InterviewSession requireSessionForUpdate(Long sessionId) {
        return sessionRepo.findByIdForUpdate(sessionId).orElseThrow(TaskException::notFound);
    }

    /** 그 세션을 잡은 워커만 쓸 수 있다. 목업 업로드({@link InterviewMockupService#upload})도 같은 규칙·문구를 쓰려고 package-private static이다. */
    static void requireWorker(InterviewSession s, String workerId) {
        requireWorker(s, workerId, null);
    }

    /**
     * 3인자: 위 검사에 더해 보고가 들고 온 claim 순번이 세션의 현재 순번과 다르면 지난 claim의 늦은 보고라 409로 거른다.
     * {@code claimSeq == null}이면 순번 검사를 건너뛴다 — 옛 인터뷰 서비스(순번을 안 보내는 쪽)와의 롤아웃 호환.
     */
    static void requireWorker(InterviewSession s, String workerId, Integer claimSeq) {
        if (s.getWorkerId() != null && !s.getWorkerId().equals(workerId)) {
            throw TaskException.conflict("다른 워커가 잡은 인터뷰입니다 (소유: " + s.getWorkerId() + ")");
        }
        if (claimSeq != null && claimSeq != s.getClaimSeq()) {
            throw TaskException.conflict("지난 claim의 보고입니다 (현재 " + s.getClaimSeq() + ")");
        }
    }

    private void addUsage(InterviewSession s, BigDecimal cost,
                          Long in, Long out, Long cc, Long cr) {
        if (cost != null) {
            BigDecimal base = s.getTotalCostUsd() == null ? BigDecimal.ZERO : s.getTotalCostUsd();
            s.setTotalCostUsd(base.add(cost));
        }
        s.setInputTokens(s.getInputTokens() + nz(in));
        s.setOutputTokens(s.getOutputTokens() + nz(out));
        s.setCacheCreationTokens(s.getCacheCreationTokens() + nz(cc));
        s.setCacheReadTokens(s.getCacheReadTokens() + nz(cr));
    }
    private static long nz(Long v) { return v == null ? 0L : v; }

    private void touch(InterviewSession s) {
        OffsetDateTime now = OffsetDateTime.now();
        s.setUpdatedAt(now);
        s.setLastActivityAt(now);
    }

    /**
     * 턴 도중 올라온(안 묶인) 목업을 방금 끝난 턴(질문 보고의 question|design 턴, 계획 보고의 design 턴)에 묶는다 (스펙 2026-11-03 §5).
     * 질문 세션은 목업을 받지 않으므로(업로드 404) 묶지 않는다.
     */
    private void bindMockups(InterviewSession s, InterviewTurn turn) {
        if (mockupService == null || s.isQuestion()) return;
        mockupService.bindUnbound(s.getId(), turn.getSeq(), turn.getKind());
    }

    /**
     * 세션이 RUNNING 밖(재큐·실패·취소·만료·작업 삭제)으로 가서 그 턴이 질문·계획으로 끝나지 못할 때, 안 묶인 목업을 버린다
     * (스펙 2026-11-03 §5). 버림은 SSE로 따로 알리지 않는다 — 화면은 status 이벤트 때 안 묶인 목업을 지운다.
     * 질문 세션은 목업이 없으므로 건너뛴다(질문 세션의 실패·취소·만료 쿼리를 늘리지 않는다).
     */
    private void discardUnboundMockups(InterviewSession s) {
        if (mockupService == null || s.isQuestion()) return;
        mockupService.discardUnbound(s.getId());
    }

    /**
     * 세션 전이를 소유 task 상태로 미러링한다. 관리자가 행동해야 하는 구간(입력대기/플랜승인대기)을
     * 작업 목록에서 바로 식별하기 위한 것. task_id가 없는 레거시 세션은 조용히 무시한다.
     */
    private void mirrorTask(InterviewSession s, TaskStatus to, String actorId, String reason) {
        if (s.getTaskId() == null) return;
        // 비관적 락(FOR UPDATE) — softDelete 등 task 진입점과 경합 시 커밋을 기다렸다가
        // 재판정한다(무락이면 JPA 전체-컬럼 UPDATE가 상대 변경을 되돌리는 lost update 가능).
        // 삭제가 먼저 커밋됐으면 findActive가 비어 조용히 스킵된다.
        Task t = taskRepo.findActiveByIdForUpdate(s.getTaskId()).orElse(null);
        if (t == null || t.getStatus() == to) return;
        TaskStatus from = t.getStatus();
        t.setStatus(to);
        t.setUpdatedAt(OffsetDateTime.now());
        historyRepo.save(TaskStatusHistory.log(t.getId(), from, to, "system", actorId, reason));
    }
}
