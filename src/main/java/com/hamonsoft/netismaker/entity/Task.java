package com.hamonsoft.netismaker.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 *  작업 큐 메인 엔티티. DESIGN §7 com.task와 1:1 매핑.
 *
 *  상태 전이는 TaskService에서 일관 처리. 직접 setStatus 호출 금지.
 */
@Entity
@Table(name = "task", schema = "com")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Task {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "github_repo", nullable = false, length = 255)
    private String githubRepo;

    /** 기준 브랜치. 이 브랜치를 head로 쓰던 다른 작업이 종료돼 브랜치가 지워지면 그 작업의 target으로 옮긴다. */
    @Setter
    @Column(name = "github_branch", nullable = false, length = 255)
    private String githubBranch;

    @Column(nullable = false, length = 500)
    private String title;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String description;

    @Column(nullable = false, length = 30)
    @Convert(converter = TaskStatusConverter.class)
    @Setter   // 서비스 레이어에서만 변경
    private TaskStatus status;

    @Column(name = "requester_id", nullable = false, length = 20)
    private String requesterId;

    @Column(name = "retry_count", nullable = false)
    @Setter
    private int retryCount;

    @Column(name = "max_retry", nullable = false)
    private int maxRetry;

    @Column(name = "worker_id", length = 50)
    @Setter
    private String workerId;

    @Column(name = "claimed_at")
    @Setter
    private OffsetDateTime claimedAt;

    @Column(name = "failure_reason", columnDefinition = "TEXT")
    @Setter
    private String failureReason;

    @Column(name = "deleted_at")
    @Setter
    private OffsetDateTime deletedAt;

    /** 직접 작업 기록 카드 — 워커가 실행하지 않는다. 상태·워커 칸은 ck_task_record_only가 묶는다. */
    @Column(name = "record_only", nullable = false)
    private boolean recordOnly;

    /** 작업 등록 시 선택된 추가 MCP 스펙 스냅샷. 워커가 claude -p에 주입. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "mcps_extra", nullable = false, columnDefinition = "jsonb")
    @Setter
    private List<TaskMcpSpec> mcpsExtra = new ArrayList<>();

    /** 승인 때 고른 DB 연결 id (스펙 2026-10-14 §3). 접속정보는 실행 시점에 현재 행으로 해석한다. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "db_connection_ids", nullable = false, columnDefinition = "jsonb")
    @Setter
    private List<Long> dbConnectionIds = new ArrayList<>();

    /**
     * 구현에 넘기기로 한 인터뷰 목업 id (스펙 2026-11-03 §7) — 계획 확정 때 관리자가 고른 interview_mockup.id.
     * 세션 행이 남으므로 복사하지 않고 id만 참조한다. 기본 빈 목록(기존 작업·목업 없는 인터뷰).
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "implementation_mockup_ids", nullable = false, columnDefinition = "jsonb")
    @Setter
    private List<Long> implementationMockupIds = new ArrayList<>();

    /**
     * 계획이 가리켰는데 구현에 넘기지 않은 목업 번호(interview_mockup.n) — 확정 때 채운다(스펙 §7 "전달하지 않은 목업").
     * 구현 프롬프트가 "전달되지 않은 목업은 찾지 말고 계획 글만 따르라"를 넣는 근거다. 기본 빈 목록.
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "implementation_mockup_excluded", nullable = false, columnDefinition = "jsonb")
    @Setter
    private List<Integer> implementationMockupExcluded = new ArrayList<>();

    /**
     * 읽기 전용 참조 repo (스펙 2026-10-24 §3.2) — 등록·승인 때 고른 스냅샷, 계획 확정 뒤에는 인터뷰가 고정한 커밋(sha)까지.
     * 원소는 질문 세션과 같은 RefRepo. 구현(재시도·재기동 재큐 포함)은 이 값을 그대로 쓴다.
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "ref_repos", nullable = false, columnDefinition = "jsonb")
    @Setter
    private List<RefRepo> refRepos = new ArrayList<>();

    /** 이 작업을 등록한 질문 세션 id ("이 대화로 작업 등록", 스펙 2026-10-24 §2). 기록용이라 FK가 없다. */
    @Column(name = "source_question_id")
    @Setter
    private Long sourceQuestionId;

    /** 이 작업을 등록한 요청 게시판 개발 요청 id (스펙 2026-11-19 §5.4). 기록용이라 FK가 없다. */
    @Column(name = "source_request_id")
    @Setter
    private Long sourceRequestId;

    /** 배포 때 DB 슬롯마다 고른 연결 (스펙 2026-11-24). 기본 빈 목록. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "deploy_db_selection", nullable = false, columnDefinition = "jsonb")
    @Setter
    private List<DeployDbChoice> deployDbSelection = new ArrayList<>();

    /** 작업 등록 시 선택된 Claude 모델. 워커가 claude --model에 사용.
     *  기본값은 ModelEffortPolicy.DEFAULT_MODEL과 반드시 일치해야 한다(둘 다 바꿀 것). */
    @Column(name = "model", nullable = false, length = 64)
    @Setter
    private String model = "claude-opus-5-6";

    /** 추론 effort (low/medium/high/xhigh/max). 워커가 claude --effort에 사용. */
    @Column(name = "effort", nullable = false, length = 16)
    @Setter
    private String effort = "medium";

    /** 배포 시 컨테이너에 주입할 환경변수 (key/value/secret). 배포 다이얼로그에서 set. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "env_vars", nullable = false, columnDefinition = "jsonb")
    @Setter
    private List<EnvVar> envVars = new ArrayList<>();

    /**
     * 구현 시 추출한 배포 환경변수 템플릿 (이름·설명·비밀·필수, 값 없음). 구현 성공(PR_CREATED) 보고에서 set —
     * 배포 다이얼로그 미리 채움에 쓴다 (스펙 2026-10-07).
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "env_template", nullable = false, columnDefinition = "jsonb")
    @Setter
    private List<EnvTemplateItem> envTemplate = new ArrayList<>();

    /** 디자인 단계 포함 여부 (등록 시 토글). true면 분석 승인 시 구현대기 대신 디자인대기로. */
    @Column(name = "design_requested", nullable = false)
    @Setter
    private boolean designRequested;

    /** 구현 방식 (스펙 2026-10-15 §4). 플랜 확정·구현 재시도 때 정한다. */
    @Enumerated(EnumType.STRING)
    @Column(name = "implementation_mode", nullable = false, length = 10)
    @Setter
    private ImplementationMode implementationMode = ImplementationMode.DIRECT;

    /**
     * 작업 타입 (스펙 2026-11-03 §4). null = 타입 없음(기존 작업·옛 화면이 등록한 작업) — 권한이 아니라 성격 표시와
     * 인터뷰·구현 지시, 커밋·PR 제목 앞머리용. 등록 때 정하고 승인 때 관리자가 바꿀 수 있다.
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "task_type", length = 20)
    @Setter
    private TaskType taskType;

    /** 구현 시도 번호 — 구현 재시도마다 +1. 2회째부터 브랜치 이름에 -rN, 결과 보고의 시도 번호와 대조한다. */
    @Column(name = "implementation_attempt", nullable = false)
    @Setter
    private int implementationAttempt = 1;

    /** 워커 재기동으로 중단돼 자동 재큐한 횟수(구현 단계만, 상한 2). 관리자 구현 재시도가 0으로 되돌린다. */
    @Column(name = "restart_requeue_count", nullable = false)
    @Setter
    private int restartRequeueCount;

    /**
     * 지금 진행 중인 수정 요청 회차의 TaskFixRequest id (스펙 2026-11-03 §4·§8). null = 수정 회차 없음.
     * 승인(또는 관리자 직접 요청)에서 채우고 회차가 닫힐 때 비운다. 기록용이라 FK가 없다.
     */
    @Column(name = "active_fix_request_id")
    @Setter
    private Long activeFixRequestId;

    /** 이번 시도의 구현 상한(분) — claim 때 방식별 설정값으로 기록, 화면 경과 표시용. 그 전에는 null. */
    @Column(name = "implementation_timeout_minutes")
    @Setter
    private Integer implementationTimeoutMinutes;

    /** 구현 결과 PR URL. PR_CREATED 시 set. */
    @Column(name = "pr_url", length = 500)
    @Setter
    private String prUrl;

    @Column(name = "pr_number")
    @Setter
    private Integer prNumber;

    /** 구현 시 푸시한 브랜치명 (예: netismaker/task-12-add-rbac). */
    @Column(name = "head_branch", length = 255)
    @Setter
    private String headBranch;

    @Column(name = "head_sha", length = 40)
    @Setter
    private String headSha;

    /** 구현 시 claude/git/gh 출력 합본. 디버그 + admin 검토용. */
    @Column(name = "implementation_log", columnDefinition = "TEXT")
    @Setter
    private String implementationLog;

    /** 종료 단계 진행(끝난 CloseStep 콤마 목록). 종료 전에는 null. */
    @Column(name = "close_progress", length = 100)
    @Setter
    private String closeProgress;

    /** 종료 노트의 볼트 상대 경로(예: HamonSoft/netisMaker/제목-작업12-2026-10-13.md). */
    @Column(name = "close_note_path", length = 500)
    @Setter
    private String closeNotePath;

    /** 종료 시 병합 커밋 SHA. */
    @Column(name = "merge_commit_sha", length = 40)
    @Setter
    private String mergeCommitSha;

    /** 종료 메일 수신 주소 — 등록 때 JWT email, 등록자의 종료 요청 때 갱신 (스펙 2026-10-14 §7). */
    @Column(name = "requester_email", length = 320)
    @Setter
    private String requesterEmail;

    /** 종료 산출물 모드 null | REQUIRED | SKIPPED — 종료 승인 때 정한다 (CloseStep.ARTIFACT_*). */
    @Column(name = "close_artifact_mode", length = 10)
    @Setter
    private String closeArtifactMode;

    /** 종료 부분 패치 모드 null | REQUIRED | SKIPPED — 종료 승인 때 정한다 (CloseStep.PATCH_*). */
    @Column(name = "close_patch_mode", length = 20)
    @Setter
    private String closePatchMode;

    /** 병합하지 않고 종료 — 브랜치·PR을 그대로 둔다. 종료 승인 때 정한다. */
    @Column(name = "close_keep_branch", nullable = false)
    @Setter
    private boolean closeKeepBranch;

    /** 부분 패치 기준 커밋(배포된 커밋). */
    @Column(name = "patch_base_sha", length = 40)
    @Setter
    private String patchBaseSha;

    @Column(name = "patch_name", length = 255)
    @Setter
    private String patchName;

    @Column(name = "patch_size")
    @Setter
    private Long patchSize;

    @Column(name = "patch_sha256", length = 64)
    @Setter
    private String patchSha256;

    @Column(name = "patch_file_count")
    @Setter
    private Integer patchFileCount;

    /** 변경 파일이 없어 패치가 비었는지. */
    @Column(name = "patch_empty")
    @Setter
    private Boolean patchEmpty;

    @Column(name = "patch_uploaded_at")
    @Setter
    private OffsetDateTime patchUploadedAt;

    /** 보관한 산출물 파일 이름. 파일은 ArtifactStore가 attachments/task-{id}/artifact/ 아래에 둔다. */
    @Column(name = "artifact_name", length = 255)
    @Setter
    private String artifactName;

    @Column(name = "artifact_size")
    @Setter
    private Long artifactSize;

    @Column(name = "artifact_sha256", length = 64)
    @Setter
    private String artifactSha256;

    /** 꺼낸 곳 — {이미지}:{이미지 안 경로}. */
    @Column(name = "artifact_source", length = 500)
    @Setter
    private String artifactSource;

    @Column(name = "artifact_uploaded_at")
    @Setter
    private OffsetDateTime artifactUploadedAt;

    /** 작업종료로 바뀐 시각 — 종료 작업 메뉴의 정렬·날짜 조회 기준. 종료 전에는 null. */
    @Column(name = "closed_at")
    @Setter
    private OffsetDateTime closedAt;

    /** 종료 메일 결과 SENT | FAILED | NO_ADDRESS | DISABLED. 메일 대상이 아니면 null. */
    @Column(name = "close_mail_status", length = 20)
    @Setter
    private String closeMailStatus;

    @Column(name = "close_mail_at")
    @Setter
    private OffsetDateTime closeMailAt;

    /** 작업 등록 시 선택된 레포 카탈로그의 전체 Git URL 스냅샷. */
    @Column(name = "git_url", columnDefinition = "TEXT")
    @Setter
    private String gitUrl;

    /** 작업 등록 시 선택된 레포 카탈로그의 한글 별칭 스냅샷 (목록/상세 표시용). */
    @Column(name = "repo_alias", length = 100)
    @Setter
    private String repoAlias;

    /** 선택된 레포 카탈로그 id (편의 FK — 소스 오브 트루스는 스냅샷). */
    @Column(name = "repo_catalog_id")
    @Setter
    private Long repoCatalogId;

    /** 배포 접속 URL. DEPLOYED 시 set. 예: http://localhost:19000 */
    @Column(name = "deploy_url", length = 500)
    @Setter
    private String deployUrl;

    /** 실행 중인 docker 컨테이너 ID (또는 이름 netis-task-{id}). */
    @Column(name = "deploy_container_id", length = 100)
    @Setter
    private String deployContainerId;

    /** 호스트에 게시된 포트. */
    @Column(name = "deploy_host_port")
    @Setter
    private Integer deployHostPort;

    /** 빌드된 이미지 태그 netis-task-{id}:{shortsha}. */
    @Column(name = "deploy_image", length = 200)
    @Setter
    private String deployImage;

    @Column(name = "deployed_at")
    @Setter
    private OffsetDateTime deployedAt;

    /** docker build/run 출력 tail (실패 디버깅 + 성공 기록). */
    @Column(name = "deploy_log", columnDefinition = "TEXT")
    @Setter
    private String deployLog;

    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    @Setter
    private OffsetDateTime updatedAt;

    public static Task create(String githubRepo, String githubBranch, String title,
                              String description, String requesterId, int maxRetry,
                              List<TaskMcpSpec> mcpsExtra, String model, String effort) {
        Task t = new Task();
        t.githubRepo = githubRepo;
        t.githubBranch = githubBranch == null || githubBranch.isBlank() ? "main" : githubBranch;
        t.title = title;
        t.description = description;
        t.requesterId = requesterId;
        t.status = TaskStatus.PENDING;
        t.retryCount = 0;
        t.maxRetry = maxRetry;
        t.mcpsExtra = mcpsExtra == null ? new ArrayList<>() : mcpsExtra;
        // blank이면 필드 초기자 기본값(t.model/t.effort) 유지 — 리터럴 중복 제거.
        if (model != null && !model.isBlank()) t.model = model;
        if (effort != null && !effort.isBlank()) t.effort = effort;
        OffsetDateTime now = OffsetDateTime.now();
        t.createdAt = now;
        t.updatedAt = now;
        return t;
    }

    /**
     * 직접 작업 카드 — 저장하기 전에 상태까지 정한다. {@link #create}의 기본값(작업대기)으로 저장되면 워커가 가져간다.
     * 레포 값은 카탈로그에 박제된 {@code repo_catalog.owner_repo}가 아니라 git_url을 다시 해석한 값을 받는다.
     */
    public static Task createDirectWork(Long repoCatalogId, String repoAlias, String ownerRepo, String gitUrl,
                                        String defaultBranch, String title, String description, String requesterId,
                                        TaskStatus status, OffsetDateTime now) {
        Task t = new Task();
        t.recordOnly = true;
        t.githubRepo = ownerRepo;
        t.githubBranch = defaultBranch;
        t.gitUrl = gitUrl;
        t.repoAlias = repoAlias;
        t.repoCatalogId = repoCatalogId;
        t.title = title;
        t.description = description;
        t.requesterId = requesterId;
        t.status = status;
        t.maxRetry = 0;
        t.createdAt = now;
        t.updatedAt = now;
        if (status == TaskStatus.CLOSED) t.closedAt = now;
        return t;
    }

    /** 직접 작업의 제목·설명 바꾸기 — null은 그대로 둔다. updatedAt은 호출자가 정한다. */
    public void editDirectWork(String title, String description) {
        if (!recordOnly) {
            throw new IllegalStateException("직접 작업이 아닙니다: " + id);
        }
        if (title != null) this.title = title;
        if (description != null) this.description = description;
    }

    /**
     * 구현을 처음부터 다시 큐에 넣을 준비 — 시도 번호 +1, 구현대기(APPROVED), 이전 시도의 결과·점유 흔적 비움.
     * 구현 방식과 재기동 재큐 횟수는 건드리지 않는다(호출자가 정한다).
     */
    public void prepareImplementationRequeue() {
        this.implementationAttempt = this.implementationAttempt + 1;
        this.status = TaskStatus.APPROVED;
        this.failureReason = null;
        this.headBranch = null;
        this.headSha = null;
        this.prUrl = null;
        this.prNumber = null;
        this.implementationLog = null;
        this.implementationTimeoutMinutes = null;
        this.workerId = null;
        this.claimedAt = null;
        this.updatedAt = OffsetDateTime.now();
    }

    /**
     * 수정 회차의 구현을 같은 회차·같은 브랜치에서 다시 큐에 넣을 준비 (스펙 2026-11-03 §7) — 구현대기(APPROVED), 직전 시도의
     * 결과·점유 흔적만 비운다. 이어 갈 브랜치·head_sha·PR 칸과 시도 번호는 그대로 둔다 — {@link #prepareImplementationRequeue()}처럼
     * 지우면 워커가 base에서 -rN 브랜치를 새로 딴다. 회차 안 시도 번호(요청 기록의 attempt)는 호출자가 올린다.
     */
    public void prepareFixRoundRequeue() {
        this.status = TaskStatus.APPROVED;
        this.failureReason = null;
        this.implementationLog = null;
        this.implementationTimeoutMinutes = null;
        this.workerId = null;
        this.claimedAt = null;
        this.updatedAt = OffsetDateTime.now();
    }

    public boolean isOwnedBy(String userId) {
        return requesterId.equals(userId);
    }

    public boolean isDeleted() {
        return deletedAt != null;
    }
}
