package com.hamonsoft.netismaker.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 *  인터뷰 세션 큐 메인 엔티티. DESIGN(대화형 분석) §7 com.interview_session과 1:1 매핑.
 *
 *  Task와 동일 패턴: 상태 전이는 InterviewService에서만. 직접 setStatus 호출 금지.
 *  Task 상태머신(TaskStatus)은 변경하지 않음 — 인터뷰 상태는 전부 여기에.
 */
@Entity
@Table(name = "interview_session", schema = "com")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class InterviewSession {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "requester_id", nullable = false, length = 20)
    private String requesterId;

    @Column(name = "github_repo", nullable = false, length = 255)
    private String githubRepo;

    @Column(name = "github_branch", nullable = false, length = 255)
    private String githubBranch;

    @Column(nullable = false, length = 500)
    private String title;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String description;

    @Column(nullable = false, length = 30)
    @Convert(converter = InterviewStatusConverter.class)
    @Setter   // 서비스 레이어에서만 변경
    private InterviewStatus status;

    /** 세션 종류. QUESTION은 플랜/등록 전이 불가, 인터뷰 서비스가 Q&A 모드로 실행 (스펙 2026-08-30 §4). */
    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false, length = 20)
    private InterviewKind kind = InterviewKind.INTERVIEW;

    /** SDK 세션 resume 키. null이면 brainstorming 신규 시작, 있으면 resume. */
    @Column(name = "claude_session_id", length = 100)
    @Setter
    private String claudeSessionId;

    /**
     * resume cwd = 레포 체크아웃 경로. 첫 claim 시 InterviewService가 결정/영속화,
     * 이후 모든 resume claim에 동일 값 전달. Claude Code 세션 스토어가 cwd에 종속이라
     * (스파이크 02) resume 워커는 반드시 동일 cwd를 써야 한다. 단일 호스트/공유 FS 전제.
     */
    @Column(name = "work_dir", length = 500)
    @Setter
    private String workDir;

    @Column(name = "worker_id", length = 50)
    @Setter
    private String workerId;

    @Column(name = "claimed_at")
    @Setter
    private OffsetDateTime claimedAt;

    /** clone HEAD sha. 워커 claim 후 set. */
    @Column(name = "commit_sha", length = 40)
    @Setter
    private String commitSha;

    /** brainstorming / writing-plans. */
    @Column(name = "current_phase", length = 20)
    @Setter
    private String currentPhase;

    @Column(name = "total_cost_usd", nullable = false)
    @Setter
    private BigDecimal totalCostUsd = BigDecimal.ZERO;

    @Column(name = "input_tokens", nullable = false)
    @Setter
    private long inputTokens;

    @Column(name = "output_tokens", nullable = false)
    @Setter
    private long outputTokens;

    @Column(name = "cache_creation_tokens", nullable = false)
    @Setter
    private long cacheCreationTokens;

    @Column(name = "cache_read_tokens", nullable = false)
    @Setter
    private long cacheReadTokens;

    /**
     * 마지막 턴의 컨텍스트 토큰(input + cache_creation + cache_read, 마지막 최상위 assistant 메시지 기준).
     * null = 미보고(구버전 인터뷰 서비스). 스펙 2026-09-05 §4.2.
     */
    @Column(name = "context_tokens")
    @Setter
    private Long contextTokens;

    /** 마지막 턴 주 모델의 컨텍스트 창 크기(result.modelUsage[*].contextWindow). null = 미보고. */
    @Column(name = "context_window")
    @Setter
    private Long contextWindow;

    /** 인터뷰별 추가 MCP 스펙 스냅샷 (기존 freeze 패턴, Task.mcpsExtra와 동일). */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "mcps_extra", nullable = false, columnDefinition = "jsonb")
    @Setter
    private List<TaskMcpSpec> mcpsExtra = new ArrayList<>();

    /**
     * 선택한 MCP 카탈로그 id 스냅샷 (스펙 2026-09-13 §4). mcps_extra(런타임 계약)와 별개 —
     * ① 프론트 McpPicker 시딩 ② QuestionService.applyMcpChange의 "현재와 같으면 검증 없는 no-op"
     * (사후 비활성화된 카탈로그 항목이 무관한 다음 질문을 400으로 막지 않게). 인터뷰 세션은 항상 [].
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "mcp_catalog_ids", nullable = false, columnDefinition = "jsonb")
    @Setter
    private List<Long> mcpCatalogIds = new ArrayList<>();

    /**
     * 선택한 DB 접속정보 id (스펙 2026-10-02 §4). 내용을 박제하지 않는다 — claim 때 현재 행을 조회·복호화한다
     * (비밀번호/암호문을 세션 행마다 복제하지 않기 위해). 인터뷰 세션은 항상 [].
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "db_connection_ids", nullable = false, columnDefinition = "jsonb")
    @Setter
    private List<Long> dbConnectionIds = new ArrayList<>();

    /** 질문에 붙인 배포 작업 id (스펙 2026-10-28 §5.1). id만 둔다 — 작업 상태는 호출 때마다 다시 확인한다. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "deploy_task_ids", nullable = false, columnDefinition = "jsonb")
    @Setter
    private List<Long> deployTaskIds = new ArrayList<>();

    /** 등록 때 요청자의 관리자 여부(박제). V53 이전 세션은 false. 등록 뒤 권한이 바뀌어도 반영하지 않는다. */
    @Column(name = "owner_is_admin", nullable = false)
    @Setter
    private boolean ownerIsAdmin;

    /**
     * 읽기 전용 참조 repo — 선택 당시 스냅샷 + 러너가 보고한 고정 커밋·실패 사유 (스펙 2026-10-22 §3).
     * 대상 repo 박제(git_url·repo_alias·repo_catalog_id)·mcps_extra와 같은 방식이라 카탈로그를 고치거나 지워도 그대로다.
     * 질문 세션은 등록·대화 중 변경으로, 작업 인터뷰 세션은 승인 때 작업의 참조를 복사해 갖는다
     * (InterviewService.createForTask, 스펙 2026-10-24 §3.2).
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "ref_repos", nullable = false, columnDefinition = "jsonb")
    @Setter
    private List<RefRepo> refRepos = new ArrayList<>();

    /**
     * superpowers 인터뷰 켬/끔 (설계 2026-11-03-interview-superpowers-toggle §4). false = 간단 인터뷰(플러그인 없이 질문을 최대 한 번 모아서 묻고
     * 바로 계획) — 승인 때 관리자가 고르고({@code InterviewService.createForTask}) 세션 생애 동안 바뀌지 않는다.
     * 기본 true: 기존 세션·질문 세션(인터뷰 서비스가 이 값을 보지 않음)·바디 없는 승인은 지금과 같다. 컬럼은 NOT NULL DEFAULT true(V40).
     */
    @Setter
    @Column(name = "superpowers_enabled", nullable = false)
    private boolean superpowersEnabled = true;

    /** 작업 등록 시 선택된 Claude 모델. 워커가 claude --model에 사용.
     *  기본값은 ModelEffortPolicy.DEFAULT_MODEL과 반드시 일치해야 한다(둘 다 바꿀 것). */
    @Column(name = "model", nullable = false, length = 64)
    @Setter
    private String model = "claude-opus-5-5";

    /** 추론 effort (low/medium/high/xhigh/max). 워커가 claude --effort에 사용. */
    @Column(name = "effort", nullable = false, length = 16)
    @Setter
    private String effort = "medium";

    /** 인터뷰 서비스 재기동으로 중단돼 자동 재개한 횟수(턴 단위, 상한 2). 턴이 정상 끝나면 0으로 되돌린다. */
    @Column(name = "restart_requeue_count", nullable = false)
    @Setter
    private int restartRequeueCount;

    /** 이 세션을 고정해 둔 인터뷰 서비스(워커) id — claim마다 갱신. 다른 PC가 이어받을 때의 기준(스펙 2026-12-18 §5.2). */
    @Column(name = "pinned_worker_id", length = 50)
    @Setter
    private String pinnedWorkerId;

    /** claim 순번 — claim마다 +1. 보고가 되돌려 보낸 값이 다르면 지난 claim의 늦은 보고라 거른다. */
    @Column(name = "claim_seq", nullable = false)
    @Setter
    private int claimSeq;

    /** 세션 전용 DB MCP 토큰의 SHA-256 해시(hex 64자). 쓰는 쪽은 이후 작업. */
    @Column(name = "db_mcp_token_hash", length = 64)
    @Setter
    private String dbMcpTokenHash;

    @Column(name = "git_url", columnDefinition = "TEXT")
    @Setter
    private String gitUrl;

    @Column(name = "repo_alias", length = 100)
    @Setter
    private String repoAlias;

    @Column(name = "repo_catalog_id")
    @Setter
    private Long repoCatalogId;

    /** 등록 시 생성된 Task id. PLAN_READY → REGISTERED 전이에서 set. */
    @Column(name = "task_id")
    @Setter
    private Long taskId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    @Setter
    private OffsetDateTime updatedAt;

    /** idle TTL 만료 판정 기준. 질문 emit / 답변 도착 시 갱신. */
    @Column(name = "last_activity_at", nullable = false)
    @Setter
    private OffsetDateTime lastActivityAt;

    public static InterviewSession create(String githubRepo, String githubBranch, String title,
                                          String description, String requesterId,
                                          List<TaskMcpSpec> mcpsExtra, String model, String effort) {
        InterviewSession s = new InterviewSession();
        s.githubRepo = githubRepo;
        s.githubBranch = githubBranch == null || githubBranch.isBlank() ? "main" : githubBranch;
        s.title = title;
        s.description = description;
        s.requesterId = requesterId;
        s.status = InterviewStatus.QUEUED;
        s.totalCostUsd = BigDecimal.ZERO;
        s.mcpsExtra = mcpsExtra == null ? new ArrayList<>() : mcpsExtra;
        // blank이면 필드 초기자 기본값(s.model/s.effort) 유지 — 리터럴 중복 제거.
        if (model != null && !model.isBlank()) s.model = model;
        if (effort != null && !effort.isBlank()) s.effort = effort;
        OffsetDateTime now = OffsetDateTime.now();
        s.createdAt = now;
        s.updatedAt = now;
        s.lastActivityAt = now;
        return s;
    }

    /**
     * 질문 세션(Q&A). taskId 없음, description = 질문 본문. 나머지 컬럼은 인터뷰와 의미 동일
     * (레포/브랜치/모델/effort/MCP 스냅샷) — claim 응답 전파 경로도 그대로.
     */
    public static InterviewSession createQuestion(String githubRepo, String githubBranch, String title,
                                                  String question, String requesterId,
                                                  List<TaskMcpSpec> mcpsExtra, String model, String effort) {
        InterviewSession s = create(githubRepo, githubBranch, title, question, requesterId,
                mcpsExtra, model, effort);
        s.kind = InterviewKind.QUESTION;
        return s;
    }

    public boolean isQuestion() {
        return kind == InterviewKind.QUESTION;
    }

    public boolean isOwnedBy(String userId) {
        return requesterId.equals(userId);
    }
}
