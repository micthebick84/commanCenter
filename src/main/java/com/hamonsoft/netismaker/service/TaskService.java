package com.hamonsoft.netismaker.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hamonsoft.netismaker.dto.ApproveRequest;
import com.hamonsoft.netismaker.dto.DeployEnvSuggestionResponse;
import com.hamonsoft.netismaker.dto.TaskCreateRequest;
import com.hamonsoft.netismaker.entity.AttachmentRendition;
import com.hamonsoft.netismaker.entity.DeployConfig;
import com.hamonsoft.netismaker.service.deployconfig.DeployConfigValidator;
import com.hamonsoft.netismaker.service.deployconfig.DeployDbSelectionValidator;
import com.hamonsoft.netismaker.entity.DeployDbChoice;
import com.hamonsoft.netismaker.entity.EnvVar;
import com.hamonsoft.netismaker.entity.RepoCatalogEntry;
import com.hamonsoft.netismaker.entity.RenderStatus;
import com.hamonsoft.netismaker.entity.ImplementationMode;
import com.hamonsoft.netismaker.entity.QuestionAttachment;
import com.hamonsoft.netismaker.entity.RefRepo;
import com.hamonsoft.netismaker.entity.RequestAttachment;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskAnalysis;
import com.hamonsoft.netismaker.entity.TaskAttachment;
import com.hamonsoft.netismaker.entity.TaskDesign;
import com.hamonsoft.netismaker.entity.TaskFixRequest;
import com.hamonsoft.netismaker.entity.TaskMcpSpec;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.entity.TaskStatusHistory;
import com.hamonsoft.netismaker.entity.TaskStageUsage;
import com.hamonsoft.netismaker.entity.TaskType;
import com.hamonsoft.netismaker.git.RepoRef;
import com.hamonsoft.netismaker.repository.QuestionAttachmentRepository;
import com.hamonsoft.netismaker.repository.RepoCatalogRepository;
import com.hamonsoft.netismaker.repository.TaskAnalysisRepository;
import com.hamonsoft.netismaker.repository.TaskAttachmentRepository;
import com.hamonsoft.netismaker.repository.TaskDesignRepository;
import com.hamonsoft.netismaker.repository.TaskFixRequestRepository;
import com.hamonsoft.netismaker.repository.TaskRepository;
import com.hamonsoft.netismaker.repository.TaskStageUsageRepository;
import com.hamonsoft.netismaker.repository.TaskStatusHistoryRepository;
import com.hamonsoft.netismaker.service.render.AttachmentRenderRequested;
import com.hamonsoft.netismaker.service.render.RenderTargetPolicy;
import com.hamonsoft.netismaker.workrecord.DirectWork;
import com.hamonsoft.netismaker.workrecord.WorkRecordLocks;
import com.hamonsoft.netismaker.workrecord.WorkRecordRemoval;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 작업 상태 전이의 단일 진입점. 모든 상태 변경은 여기서 + 히스토리 로깅.
 *
 *   create   ─► AWAITING_APPROVAL  (모델/effort/MCP는 승인 시점에 결정, Task 4)
 *   cancel   ─► AWAITING_APPROVAL/PENDING → CANCELLED  (본인, 두 상태 한정)
 *   delete   ─► soft delete (deleted_at = now)
 *   approve  ─► 상태에 따라 두 갈래 (ADMIN 한정, 그 외 상태는 409)
 *                 AWAITING_APPROVAL → INTERVIEWING (인터뷰 세션 생성, 현행 경로)
 *                 COMPLETED         → APPROVED/DESIGN_PENDING + approved=true (레거시 자동분석 경로)
 *   retry    ─► FAILED → PENDING + retry_count++  (retry_count < max_retry)
 *
 * 락 정책: 상태를 전이시키는 모든 admin/user 진입점(approve/cancel/softDelete/retry/retryImplementation/
 * approveDesign/rejectDesign/deploy/redeploy/undeploy)은 findActiveByIdForUpdate
 * (FOR UPDATE, SKIP LOCKED 없음)로 task 행을 잠근 뒤 상태를 재판정한다 — 동시 호출(더블클릭,
 * 워커 보고와의 경합)은 앞선 커밋을 기다렸다가 가드에서 409/404로 거절. 읽기 경로는 잠그지 않는다.
 */
@Service
@Profile("api")
public class TaskService {

    static final int MAX_DESIGN_REJECTS = 3;

    private final TaskRepository taskRepo;
    private final TaskAnalysisRepository analysisRepo;
    private final TaskDesignRepository designRepo;
    private final TaskStatusHistoryRepository historyRepo;
    private final McpCatalogService mcpCatalogService;
    private final RepoCatalogService repoCatalogService;
    private final ObjectMapper objectMapper;
    private final InterviewService interviewService;
    private final TaskAttachmentRepository attachmentRepo;
    private final AttachmentStorage attachmentStorage;
    private final TaskStageUsageRepository stageUsageRepo;
    private final DbConnectionService dbConnectionService;
    private final TikaExtractionService tika;
    private final RenderTargetPolicy renderPolicy;
    private final ApplicationEventPublisher events;
    private final QuestionAttachmentRepository questionAttachmentRepo;
    /** 질문 → 작업 첨부 승계 총량 상한(MB, 원본 size_bytes 합) — 스펙 2026-10-27 §7.5. */
    private final int inheritMaxTotalMb;

    @Value("${app.task.user-concurrent-limit:5}")
    private int userConcurrentLimit;

    @Value("${app.task.max-retry:3}")
    private int maxRetry;

    /** 수정 회차의 구현 재시도가 읽는 요청 기록 (스펙 2026-11-03 §7). 생성자를 바꾸지 않으려고 setter 주입 — 회차 없는 단위 테스트에서는 null. */
    private TaskFixRequestRepository fixRequestRepo;

    @Autowired
    void setFixRequestRepository(TaskFixRequestRepository fixRequestRepo) {
        this.fixRequestRepo = fixRequestRepo;
    }

    /**
     * 요청 게시판 개발 요청 → 작업 등록 (스펙 2026-11-19 §5.4). RequestBoardService는 TaskService에 의존하지 않으므로
     * 순환이 없다. 생성자를 바꾸지 않으려고 setter 주입 — 출처 요청 없는 단위 테스트에서는 null.
     */
    private RequestBoardService requestBoardService;

    @Autowired
    void setRequestBoardService(RequestBoardService requestBoardService) {
        this.requestBoardService = requestBoardService;
    }

    /**
     * 배포 창 미리 채움이 읽는 레포 카탈로그 (스펙 2026-11-24). 생성자를 바꾸지 않으려고 setter 주입 —
     * 배포 설정 없는 단위 테스트에서는 null(= 배포 설정 없음으로 취급).
     */
    private RepoCatalogRepository repoCatalogRepo;

    @Autowired
    void setRepoCatalogRepository(RepoCatalogRepository repoCatalogRepo) {
        this.repoCatalogRepo = repoCatalogRepo;
    }

    /** 배포 요청의 DB 선택 검증이 읽는 연결 (스펙 2026-11-24). setter 주입 — 없으면 비지 않은 선택은 400. */
    private com.hamonsoft.netismaker.repository.DbConnectionRepository dbConnectionRepo;

    @Autowired
    void setDbConnectionRepository(com.hamonsoft.netismaker.repository.DbConnectionRepository dbConnectionRepo) {
        this.dbConnectionRepo = dbConnectionRepo;
    }

    /** 직접 작업 카드를 지울 때의 잠금과 기록 정리. 생성자를 바꾸지 않으려고 setter 주입 — 직접 작업 없는 단위 테스트에서는 null. */
    private WorkRecordLocks workRecordLocks;
    private WorkRecordRemoval workRecordRemoval;

    @Autowired
    void setWorkRecordLocks(WorkRecordLocks workRecordLocks) {
        this.workRecordLocks = workRecordLocks;
    }

    @Autowired
    void setWorkRecordRemoval(WorkRecordRemoval workRecordRemoval) {
        this.workRecordRemoval = workRecordRemoval;
    }

    public TaskService(TaskRepository taskRepo,
                       TaskAnalysisRepository analysisRepo,
                       TaskDesignRepository designRepo,
                       TaskStatusHistoryRepository historyRepo,
                       McpCatalogService mcpCatalogService,
                       RepoCatalogService repoCatalogService,
                       ObjectMapper objectMapper,
                       InterviewService interviewService,
                       TaskAttachmentRepository attachmentRepo,
                       AttachmentStorage attachmentStorage,
                       TaskStageUsageRepository stageUsageRepo,
                       DbConnectionService dbConnectionService,
                       TikaExtractionService tika,
                       RenderTargetPolicy renderPolicy,
                       ApplicationEventPublisher events,
                       QuestionAttachmentRepository questionAttachmentRepo,
                       @Value("${app.attachment.inherit-max-total-mb:200}") int inheritMaxTotalMb) {
        this.taskRepo = taskRepo;
        this.analysisRepo = analysisRepo;
        this.designRepo = designRepo;
        this.historyRepo = historyRepo;
        this.mcpCatalogService = mcpCatalogService;
        this.repoCatalogService = repoCatalogService;
        this.objectMapper = objectMapper;
        this.interviewService = interviewService;
        this.attachmentRepo = attachmentRepo;
        this.attachmentStorage = attachmentStorage;
        this.stageUsageRepo = stageUsageRepo;
        this.dbConnectionService = dbConnectionService;
        this.tika = tika;
        this.renderPolicy = renderPolicy;
        this.events = events;
        this.questionAttachmentRepo = questionAttachmentRepo;
        this.inheritMaxTotalMb = inheritMaxTotalMb;
    }

    @Transactional
    public Task create(TaskCreateRequest req, String requesterId) {
        return create(req, requesterId, null);
    }

    /** requesterEmail: JWT email — 종료 메일 수신 주소 (스펙 2026-10-14 §7). null이면 저장하지 않는다. */
    @Transactional
    public Task create(TaskCreateRequest req, String requesterId, String requesterEmail) {
        return create(req, requesterId, requesterEmail, false);
    }

    /**
     * requesterIsAdmin: 등록자가 관리자인지 — sourceQuestionId가 있을 때 그 질문을 볼 수 있는지 판정한다 (스펙 2026-10-24 §4.1).
     * 출처 질문이 있으면 대화 전문을 첨부 순번 1로 남긴다. 쓰기가 실패하면 쓴 파일을 지우고 예외를 그대로 던진다(tx 롤백).
     */
    @Transactional
    public Task create(TaskCreateRequest req, String requesterId, String requesterEmail, boolean requesterIsAdmin) {
        Registration reg = register(req, requesterId, requesterEmail, requesterIsAdmin);
        List<String> written = new ArrayList<>();
        try {
            attachTranscript(reg, 1, requesterId, written);
            // 질문 첨부 승계는 대화 전문 다음 순번부터 (스펙 2026-10-27 §7.5)
            InheritOutcome inherited = inheritQuestionAttachments(reg.task(), 2, written);
            // 요청 첨부 승계는 (대화 전문)·질문 첨부 다음 순번부터 (스펙 2026-11-19 §5.4)
            int next = 1 + (reg.transcript() != null ? 1 : 0) + inherited.copied();
            InheritOutcome fromRequest = inheritRequestAttachments(reg.task(), reg.requestSource(), next, written);
            if (inherited.renderPending() || fromRequest.renderPending()) {
                events.publishEvent(new AttachmentRenderRequested());
            }
        } catch (RuntimeException e) {
            written.forEach(attachmentStorage::deleteQuietly);
            throw e;   // tx 롤백 → task/메타 행 전부 취소
        }
        return reg.task();
    }

    /**
     * 파일 첨부 등록 (스펙 2026-08-16 §6.2). 검증 → 등록(같은 tx) →
     * 메타 행 + 디스크 쓰기. 실패 시 tx 롤백 + 이미 쓴 파일 best-effort 삭제 — 부분 상태 없음.
     * 경로의 ordinal은 업로드 순번(1..N) — IDENTITY라 INSERT 전 id를 못 쓴다.
     */
    @Transactional
    public Task create(TaskCreateRequest req, List<MultipartFile> files, String requesterId) {
        return create(req, files, requesterId, null);
    }

    @Transactional
    public Task create(TaskCreateRequest req, List<MultipartFile> files, String requesterId, String requesterEmail) {
        return create(req, files, requesterId, requesterEmail, false);
    }

    /**
     * 출처 질문이 있으면 대화 전문을 사용자 파일 1..N 다음 순번 N+1로 남긴다 (스펙 2026-10-24 §4.1) —
     * 사용자 첨부 한도(validate)는 사용자 파일만 센다.
     */
    @Transactional
    public Task create(TaskCreateRequest req, List<MultipartFile> files, String requesterId, String requesterEmail,
                       boolean requesterIsAdmin) {
        List<MultipartFile> attached = files == null ? List.of() : files;
        attachmentStorage.validate(attached);
        Registration reg = register(req, requesterId, requesterEmail, requesterIsAdmin);
        Task saved = reg.task();
        List<String> written = new ArrayList<>();
        try {
            int ordinal = 1;
            boolean pendingRender = false;
            for (MultipartFile f : attached) {
                String name = f.getOriginalFilename();
                String rel = attachmentStorage.relativePath(saved.getId(), ordinal, name);
                written.add(rel);   // write보다 먼저 — 반쯤 쓰인 파일도 롤백 때 지운다
                attachmentStorage.write(rel, f);
                String extractedRel = null;
                Optional<String> text = tika.extractText(attachmentStorage.resolve(rel), name);
                if (text.isPresent()) {
                    extractedRel = attachmentStorage.extractedTextRelativePath(rel);
                    written.add(extractedRel);
                    attachmentStorage.writeText(extractedRel, text.get());
                }
                AttachmentRendition rendition = renderPolicy.initial(name);
                pendingRender |= rendition != null && rendition.getStatus() == RenderStatus.PENDING;
                attachmentRepo.save(TaskAttachment.create(saved.getId(),
                        AttachmentStorage.sanitize(name), rel, f.getContentType(), f.getSize(), requesterId,
                        extractedRel, rendition, null));
                ordinal++;
            }
            attachTranscript(reg, ordinal, requesterId, written);
            // 질문 첨부 승계는 대화 전문 다음 순번부터 (스펙 2026-10-27 §7.5)
            InheritOutcome inherited = inheritQuestionAttachments(saved, ordinal + 1, written);
            pendingRender |= inherited.renderPending();
            // 요청 첨부 승계는 사용자 파일·(대화 전문)·질문 첨부 다음 순번부터 (스펙 2026-11-19 §5.4)
            int next = ordinal + (reg.transcript() != null ? 1 : 0) + inherited.copied();
            pendingRender |= inheritRequestAttachments(saved, reg.requestSource(), next, written).renderPending();
            // 렌더링 대기 첨부가 있으면 업로드당 한 번 깨운다(리스너는 커밋 뒤에 받는다)
            if (pendingRender) events.publishEvent(new AttachmentRenderRequested());
        } catch (RuntimeException e) {
            written.forEach(attachmentStorage::deleteQuietly);
            throw e;   // tx 롤백 → task/메타 행 전부 취소
        }
        return saved;
    }

    /**
     * 등록 결과 — 저장한 작업과, 출처 질문이 있으면 첨부할 대화 전문(없으면 null), 출처 요청이 있으면 그 재료(없으면 null).
     */
    private record Registration(Task task, String transcript, RequestBoardService.RequestSource requestSource) {}

    /**
     * 작업 행 + 등록 이력. 거절(429 한도·400 카탈로그/참조·403/404/409 출처 질문·출처 요청)은 모두 저장 전에 난다.
     * 출처 질문은 등록자가 볼 수 있고 답변이 끝난 것이어야 한다(InterviewService.questionTranscript).
     * 출처 요청(스펙 2026-11-19 §5.4)이면 호출자(requesterId)는 관리자이고, 작업의 등록자는 요청의 원 요청자가 된다 —
     * 맨 먼저 요청 행을 잠가 검증하고, 원 요청자의 동시 보유 한도는 보지 않으며, 저장 뒤 요청을 작업에 연결해 닫는다.
     */
    private Registration register(TaskCreateRequest req, String requesterId, String requesterEmail,
                                  boolean requesterIsAdmin) {
        RequestBoardService.RequestSource source = null;
        if (req.sourceRequestId() != null) {
            if (req.sourceQuestionId() != null) {
                throw new TaskException(HttpStatus.BAD_REQUEST, "출처는 하나만 지정할 수 있습니다");
            }
            source = requestBoardService.claimForTask(req.sourceRequestId(), requesterIsAdmin);
        }
        String adminId = source == null ? null : requesterId;
        String ownerId = source == null ? requesterId : source.requesterId();
        // 작업 타입 (스펙 2026-11-03 §4.2) — 모르는 값은 400, 없으면 타입 없음(null). 아무것도 저장하기 전에 해석한다.
        TaskType taskType = TaskType.parseRequest(req.taskType());
        if (source == null) {
            long active = taskRepo.countActiveByRequester(requesterId);
            if (active >= userConcurrentLimit) {
                throw TaskException.tooManyRequests(
                        "동시에 보유할 수 있는 미완료 작업 한도(" + userConcurrentLimit + ")를 초과했습니다");
            }
        }
        RepoCatalogService.ResolvedRepo repo = repoCatalogService.resolveForRegistration(req.repoCatalogId());
        // 읽기 전용 참조 repo (스펙 2026-10-24 §4.1) — 대상 기준 검증·스냅샷(400이면 저장 전에 끝난다)
        List<RefRepo> refs = repoCatalogService.resolveReferences(repo.catalogId(), req.refRepos());
        String transcript = req.sourceQuestionId() == null ? null
                : interviewService.questionTranscript(req.sourceQuestionId(), requesterId, requesterIsAdmin);
        // 모델/effort/MCP는 승인 시점에 관리자가 결정 — 등록은 서버 기본값으로 시작한다.
        Task t = Task.create(repo.ownerRepo(), req.githubBranch(), req.title(),
                             req.description(), ownerId, maxRetry,
                             new ArrayList<>(), null, null);
        t.setStatus(TaskStatus.AWAITING_APPROVAL);
        t.setGitUrl(repo.gitUrl());
        t.setRepoAlias(repo.alias());
        t.setRepoCatalogId(repo.catalogId());
        // 출처 요청이면 관리자의 JWT email을 남기지 않는다 — 종료 메일은 원 요청자의 com."user".email로 대체된다.
        t.setRequesterEmail(source == null ? requesterEmail : null);
        t.setRefRepos(new ArrayList<>(refs));
        t.setSourceQuestionId(req.sourceQuestionId());
        t.setSourceRequestId(source == null ? null : source.id());
        t.setTaskType(taskType);
        Task saved = taskRepo.save(t);
        historyRepo.save(TaskStatusHistory.log(saved.getId(), null, TaskStatus.AWAITING_APPROVAL,
                "user", requesterId,
                source == null ? "작업 등록" : "요청 #" + source.id() + "에서 등록(관리자 " + adminId + ")"));
        if (source != null) requestBoardService.linkTask(source.id(), saved.getId(), adminId);
        return new Registration(saved, transcript, source);
    }

    /**
     * 대화 전문을 작업 첨부로 남긴다 — 사용자 첨부와 같은 순서(경로 → 메타 행 → 정리 목록 → 쓰기).
     * 정리 목록에 쓰기보다 먼저 넣어 반쯤 쓰인 파일도 롤백 때 지운다. 대화 전문이 없으면 아무것도 하지 않는다.
     */
    private void attachTranscript(Registration reg, int ordinal, String requesterId, List<String> written) {
        if (reg.transcript() == null) return;
        Task saved = reg.task();
        String name = QuestionTranscript.fileName(saved.getSourceQuestionId());
        String rel = attachmentStorage.relativePath(saved.getId(), ordinal, name);
        attachmentRepo.save(TaskAttachment.create(saved.getId(), AttachmentStorage.sanitize(name), rel,
                QuestionTranscript.CONTENT_TYPE, reg.transcript().getBytes(StandardCharsets.UTF_8).length,
                requesterId));
        written.add(rel);
        attachmentStorage.writeText(rel, reg.transcript());
    }

    /**
     * 승계 결과 — 옮긴 개수, 원본이 없어(질문 쪽 정리됨) 뺀 개수, 총량 상한으로 뺀 개수,
     * 렌더링 대기(PENDING)로 넣은 행이 있는지(호출자가 깨우기 이벤트를 등록당 한 번만 낸다).
     */
    record InheritOutcome(int copied, int skippedMissing, int skippedOverLimit, boolean renderPending) {
        static final InheritOutcome NONE = new InheritOutcome(0, 0, 0, false);
    }

    /**
     * 출처 질문의 첨부(등록·추가 질문 턴, id 순)를 작업 첨부로 복사한다 (스펙 2026-10-27 §7.5) — 순번은 firstOrdinal부터.
     * 원본 → sidecar(있으면) → .render(질문 쪽 DONE이고 폴더가 있으면) 순서로, 각 대상은 복사보다 먼저 정리 목록에 넣는다
     * (.render는 폴더째). 원본이 없으면 그 첨부만 건너뛰고, 원본 size_bytes 누적이 상한을 넘는 첨부도 건너뛴다(뒤의 작은
     * 첨부는 계속 본다). 사용자 첨부 한도(validate)에는 세지 않는다. 복사가 실패하면 예외 — 호출자가 정리하고 롤백한다.
     * 승계 대상이 하나라도 있으면 같은 상태 이력 한 줄, 0개면 이력도 없다.
     */
    private InheritOutcome inheritQuestionAttachments(Task saved, int firstOrdinal, List<String> written) {
        Long questionId = saved.getSourceQuestionId();
        if (questionId == null) return InheritOutcome.NONE;
        List<QuestionAttachment> sources = questionAttachmentRepo.findBySessionIdOrderByIdAsc(questionId);
        if (sources.isEmpty()) return InheritOutcome.NONE;
        long capBytes = (long) inheritMaxTotalMb * 1024 * 1024;
        long totalBytes = 0;
        int ordinal = firstOrdinal;
        int copied = 0;
        int skippedMissing = 0;
        int skippedOverLimit = 0;
        boolean renderPending = false;
        for (QuestionAttachment q : sources) {
            if (!attachmentStorage.exists(q.getStoredPath())) {
                skippedMissing++;   // 질문 첨부 정리 잡이 이미 지웠다(다운로드 410과 같은 경우)
                continue;
            }
            if (totalBytes + q.getSizeBytes() > capBytes) {
                skippedOverLimit++;
                continue;
            }
            String name = q.getOriginalFilename();
            String rel = attachmentStorage.relativePath(saved.getId(), ordinal, name);
            written.add(rel);   // 복사보다 먼저 — 반쯤 복사된 파일도 롤백 때 지운다
            attachmentStorage.copyTree(q.getStoredPath(), rel);
            String extractedRel = null;
            if (q.getExtractedTextPath() != null && attachmentStorage.exists(q.getExtractedTextPath())) {
                extractedRel = attachmentStorage.extractedTextRelativePath(rel);
                written.add(extractedRel);
                attachmentStorage.copyTree(q.getExtractedTextPath(), extractedRel);
            }
            AttachmentRendition rendition = inheritRendition(q, name, rel, written);
            renderPending |= rendition != null && rendition.getStatus() == RenderStatus.PENDING;
            attachmentRepo.save(TaskAttachment.create(saved.getId(), AttachmentStorage.sanitize(name), rel,
                    q.getContentType(), q.getSizeBytes(), q.getUploadedBy(), extractedRel, rendition, q.getId()));
            totalBytes += q.getSizeBytes();
            ordinal++;
            copied++;
        }
        int skipped = skippedMissing + skippedOverLimit;
        String reason = "질문 #" + questionId + " 첨부 승계: " + copied + "개"
                + (skipped > 0 ? " / 제외 " + skipped + "개(정리됨·용량 상한)" : "");
        historyRepo.save(TaskStatusHistory.log(saved.getId(), saved.getStatus(), saved.getStatus(),
                "user", saved.getRequesterId(), reason));
        return new InheritOutcome(copied, skippedMissing, skippedOverLimit, renderPending);
    }

    /**
     * 출처 요청의 첨부(순번 순)를 작업 첨부로 복사한다 (스펙 2026-11-19 §5.4) — 순번은 firstOrdinal부터.
     * {@link #inheritQuestionAttachments}와 같은 규칙: 원본이 없으면 건너뛰고, 원본 크기 누적이 inheritMaxTotalMb를 넘는 첨부도
     * 건너뛰며, 복사보다 먼저 정리 목록에 넣는다. 요청 첨부는 렌더링·텍스트 추출을 하지 않으므로 작업에 직접 올린 첨부와
     * 같게 Tika sidecar를 만들고 렌더 상태는 정책 초기값으로 둔다. 복사가 실패하면 예외 — 호출자가 정리하고 롤백한다
     * (같은 tx의 linkTask도 함께 취소된다). 승계 대상이 하나라도 있으면 이력 한 줄, 없으면 이력도 없다.
     */
    private InheritOutcome inheritRequestAttachments(Task saved, RequestBoardService.RequestSource src,
                                                     int firstOrdinal, List<String> written) {
        if (src == null || src.attachments().isEmpty()) return InheritOutcome.NONE;
        long capBytes = (long) inheritMaxTotalMb * 1024 * 1024;
        long totalBytes = 0;
        int ordinal = firstOrdinal;
        int copied = 0;
        int skippedMissing = 0;
        int skippedOverLimit = 0;
        boolean renderPending = false;
        for (RequestAttachment r : src.attachments()) {
            if (!attachmentStorage.exists(r.getStoredPath())) {
                skippedMissing++;   // 요청 첨부 정리 잡이 이미 지웠다(다운로드 410과 같은 경우)
                continue;
            }
            if (totalBytes + r.getSizeBytes() > capBytes) {
                skippedOverLimit++;
                continue;
            }
            String name = r.getOriginalName();
            String rel = attachmentStorage.relativePath(saved.getId(), ordinal, name);
            written.add(rel);   // 복사보다 먼저 — 반쯤 복사된 파일도 롤백 때 지운다
            attachmentStorage.copyTree(r.getStoredPath(), rel);
            String extractedRel = null;
            Optional<String> text = tika.extractText(attachmentStorage.resolve(rel), name);
            if (text.isPresent()) {
                extractedRel = attachmentStorage.extractedTextRelativePath(rel);
                written.add(extractedRel);
                attachmentStorage.writeText(extractedRel, text.get());
            }
            AttachmentRendition rendition = renderPolicy.initial(name);
            renderPending |= rendition != null && rendition.getStatus() == RenderStatus.PENDING;
            attachmentRepo.save(TaskAttachment.create(saved.getId(), AttachmentStorage.sanitize(name), rel,
                    r.getMimeType(), r.getSizeBytes(), src.requesterId(), extractedRel, rendition, null));
            totalBytes += r.getSizeBytes();
            ordinal++;
            copied++;
        }
        int skipped = skippedMissing + skippedOverLimit;
        String reason = "요청 첨부 승계: " + copied + "개"
                + (skipped > 0 ? " / 제외 " + skipped + "개(정리됨·용량 상한)" : "");
        historyRepo.save(TaskStatusHistory.log(saved.getId(), saved.getStatus(), saved.getStatus(),
                "user", saved.getRequesterId(), reason));
        return new InheritOutcome(copied, skippedMissing, skippedOverLimit, renderPending);
    }

    /**
     * 렌더링 상태 승계 (스펙 2026-10-27 §7.5): DONE이고 .render 폴더가 있으면 폴더를 복사하고 칸 값을 새 경로로 옮긴다.
     * 질문 쪽이 PENDING·RUNNING이거나 DONE인데 폴더가 없으면 새 첨부처럼 정책 초기값(대상이면 PENDING) — 작업 쪽을 따로
     * 렌더링한다. SKIPPED(질문 업로드 때 렌더링이 꺼져 있었음)도 정책 초기값 — 지금 켜져 있으면 렌더링한다. FAILED·NONE은 칸 값(사유 포함)을 그대로 옮긴다.
     */
    private AttachmentRendition inheritRendition(QuestionAttachment q, String name, String rel, List<String> written) {
        AttachmentRendition src = q.getRendition();
        if (src == null) return AttachmentRendition.of(RenderStatus.NONE, null);
        switch (src.getStatus()) {
            case DONE -> {
                if (src.getDir() == null || !attachmentStorage.exists(src.getDir())) return renderPolicy.initial(name);
                String renderRel = attachmentStorage.renderDirRelativePath(rel);
                written.add(renderRel);   // 폴더째 지우는 정리 항목(deleteQuietly가 트리째 지운다)
                attachmentStorage.copyTree(src.getDir(), renderRel);
                return src.copyWithDir(renderRel);
            }
            case PENDING, RUNNING, SKIPPED -> {   // SKIPPED = 질문 업로드 때 렌더링이 꺼져 있었음 — 지금 켜져 있으면 렌더링한다
                return renderPolicy.initial(name);
            }
            default -> {
                return src.copyWithDir(null);
            }
        }
    }

    @Transactional(readOnly = true)
    public List<TaskAttachment> getAttachments(Long taskId) {
        return attachmentRepo.findByTaskIdOrderByIdAsc(taskId);
    }

    /** 첨부 단건 — task 소속이 아니면 존재를 숨긴다(404). ACL은 컨트롤러의 getForView가 담당. */
    @Transactional(readOnly = true)
    public TaskAttachment getAttachment(Long taskId, Long attachmentId) {
        TaskAttachment a = attachmentRepo.findById(attachmentId)
                .orElseThrow(TaskException::notFound);
        if (!a.getTaskId().equals(taskId)) throw TaskException.notFound();
        return a;
    }

    public Path resolveAttachmentPath(TaskAttachment att) {
        return attachmentStorage.resolve(att.getStoredPath());
    }

    @Transactional(readOnly = true)
    public List<TaskStageUsage> getStageUsage(Long taskId) {
        return stageUsageRepo.findByTaskIdOrderByStageAsc(taskId);
    }

    @Transactional(readOnly = true)
    public Map<Long, BigDecimal> costTotals(List<Long> taskIds) {
        if (taskIds.isEmpty()) return Map.of();
        return stageUsageRepo.sumCostByTaskIds(taskIds).stream()
                .collect(java.util.stream.Collectors.toMap(
                        TaskStageUsageRepository.CostTotal::getTaskId,
                        TaskStageUsageRepository.CostTotal::getTotalCostUsd));
    }

    /** 카탈로그 id 리스트 → snapshot 스펙. 비활성/누락 id는 거절. 실제 구현은 McpCatalogService가 소유(질문 등록과 공유). */
    private List<TaskMcpSpec> resolveMcpExtras(List<Long> catalogIds) {
        return mcpCatalogService.resolveExtras(catalogIds);
    }

    @Transactional(readOnly = true)
    public Task getForView(Long taskId, String viewerId, boolean isAdmin) {
        Task t = taskRepo.findActiveById(taskId).orElseThrow(TaskException::notFound);
        if (!isAdmin && !t.isOwnedBy(viewerId)) {
            throw TaskException.forbidden();
        }
        return t;
    }

    /** 상태 변경 이력, 최신순(at 동률은 id 내림차순), 상한 limit(DB LIMIT). ACL은 호출자가 getForView로 먼저 검증한다. */
    @Transactional(readOnly = true)
    public List<TaskStatusHistory> getHistory(Long taskId, int limit) {
        return historyRepo.findByTaskIdOrderByAtDescIdDesc(taskId, Limit.of(limit));
    }

    @Transactional(readOnly = true)
    public Optional<TaskAnalysis> getAnalysis(Long taskId) {
        return analysisRepo.findById(taskId);
    }

    @Transactional(readOnly = true)
    public Optional<TaskDesign> getDesign(Long taskId) {
        return designRepo.findById(taskId);
    }

    @Transactional(readOnly = true)
    public Page<Task> list(String viewerId, boolean isAdmin, boolean mineOnly,
                           TaskStatus status, TaskTypeFilter type, boolean excludeClosed, Pageable pageable) {
        if (isAdmin && !mineOnly) {
            return taskRepo.findAllActive(status, type.any(), type.type(), excludeClosed, pageable);
        }
        return taskRepo.findByRequester(viewerId, status, type.any(), type.type(), excludeClosed, pageable);
    }

    @Transactional
    public Task cancel(Long taskId, String actorId, boolean isAdmin) {
        // 비관적 락(FOR UPDATE) — 동시 취소/워커 claim과 경합 시 갱신된 상태를 재판정해 중복 전이 방지.
        Task t = taskRepo.findActiveByIdForUpdate(taskId).orElseThrow(TaskException::notFound);
        if (!t.isOwnedBy(actorId) && !isAdmin) {
            throw TaskException.forbidden();
        }
        if (t.getStatus() != TaskStatus.PENDING && t.getStatus() != TaskStatus.AWAITING_APPROVAL) {
            throw TaskException.conflict("승인대기/작업대기 상태에서만 취소할 수 있습니다 (현재: "
                    + t.getStatus().dbValue() + ")");
        }
        TaskStatus from = t.getStatus();
        t.setStatus(TaskStatus.CANCELLED);
        t.setUpdatedAt(OffsetDateTime.now());
        historyRepo.save(TaskStatusHistory.log(t.getId(), from, TaskStatus.CANCELLED,
                "user", actorId, "사용자 취소"));
        return t;
    }

    @Transactional
    public void softDelete(Long taskId, String actorId, boolean isAdmin) {
        // 직접 작업이면 기록 수신과 같은 차례(주인 → 작업 행)로 잠근다. 보통 작업에는 아무것도 잠그지 않는다.
        if (workRecordLocks != null) workRecordLocks.lockOwnerOf(taskId);
        // 비관적 락(FOR UPDATE) — approve(세션 생성)와 직렬화해 '삭제된 task + 살아있는 세션' 고아 방지.
        // 락 획득이 첫 문장, 세션 정리는 그 뒤 — task-먼저 락 순서로 approve와 데드락 없음.
        Task t = taskRepo.findActiveByIdForUpdate(taskId).orElseThrow(TaskException::notFound);
        if (!t.isOwnedBy(actorId) && !isAdmin) {
            throw TaskException.forbidden();
        }
        // 배포 계열 상태 가드: 삭제하면 reconcile 관측·GC 보호에서 빠져 컨테이너(재시작 정책
        // 부여 시 불멸)와 공개 URL이 추적 불가 고아로 남는다 — 먼저 중지(undeploy)를 요구.
        switch (t.getStatus()) {
            case DEPLOYED, DEPLOY_LOST, DEPLOY_PENDING, DEPLOYING, UNDEPLOY_PENDING, UNDEPLOYING ->
                    throw TaskException.conflict("배포 이력이 활성인 작업은 먼저 중지 후 삭제할 수 있습니다 (현재: "
                            + t.getStatus().dbValue() + ")");
            // 종료 단계는 배포 중지(②) 전까지 컨테이너가 살아 있고, 병합까지 진행됐을 수 있다 — 종료를 끝내거나 반려 후 삭제.
            case CLOSE_REVIEW, CLOSE_PENDING, CLOSING, CLOSE_FAILED ->
                    throw TaskException.conflict("종료 처리 중인 작업은 삭제할 수 없습니다 — 종료를 마치거나 반려한 뒤 삭제하세요 (현재: "
                            + t.getStatus().dbValue() + ")");
            // 수정 요청 승인 대기: 이전에 배포된 컨테이너를 사용자가 아직 보고 있다 (회차 id는 승인 때 채워지므로 아래 검사로는 못 막는다).
            case FIX_REVIEW ->
                    throw TaskException.conflict("수정 회차 진행 중에는 삭제할 수 없습니다 (현재: "
                            + t.getStatus().dbValue() + ")");
            default -> { }
        }
        // 열린 수정 회차: 구현중·구현실패·PR생성 등 어느 상태든 이전 배포 컨테이너가 살아 있다 — 회차가 닫혀야 삭제할 수 있다.
        if (t.getActiveFixRequestId() != null) {
            throw TaskException.conflict("수정 회차 진행 중에는 삭제할 수 없습니다 (현재: "
                    + t.getStatus().dbValue() + ")");
        }
        interviewService.closeOpenSessionsForTask(t.getId(), actorId);
        t.setDeletedAt(OffsetDateTime.now());
        t.setUpdatedAt(OffsetDateTime.now());
        historyRepo.save(TaskStatusHistory.log(t.getId(), t.getStatus(), t.getStatus(),
                isAdmin ? "system" : "user", actorId, "삭제"));
        if (t.isRecordOnly() && workRecordRemoval != null) workRecordRemoval.removeByUser(t, t.getDeletedAt());
    }

    /**
     * 관리자 승인. 상태에 따라 두 의미로 갈린다.
     *
     *  승인대기 → 인터뷰 세션 생성 + task=인터뷰중  (현행 경로)
     *  분석완료 → analysis.approved + task=구현대기|디자인대기 (레거시 자동분석 경로)
     */
    @Transactional
    public void approve(Long taskId, String adminId, ApproveRequest req) {
        // 비관적 락(FOR UPDATE, SKIP LOCKED 없음) — 동시 승인 더블클릭 시 두 번째 호출이
        // 첫 번째 커밋을 기다렸다가 갱신된 상태를 재판정하도록 한다 (세션 중복 생성 방지).
        Task t = taskRepo.findActiveByIdForUpdate(taskId).orElseThrow(TaskException::notFound);
        DirectWork.reject(t);
        switch (t.getStatus()) {
            case AWAITING_APPROVAL -> startInterview(t, adminId, req);
            case COMPLETED -> approveAnalysis(t, adminId);
            default -> throw TaskException.conflict(
                    "승인대기 또는 분석완료 상태에서만 승인할 수 있습니다 (현재: "
                            + t.getStatus().dbValue() + ")");
        }
    }

    /** 레거시 2-arg 호출부(테스트 등) 호환 — 바디 없는 승인. */
    @Transactional
    public void approve(Long taskId, String adminId) {
        approve(taskId, adminId, null);
    }

    /**
     * 승인대기 → 인터뷰중. 세션을 만들고 모델/effort/MCP/DB 선택을 task에도 박제한다.
     * 참조 repo(스펙 2026-10-24 §4.2): null = 등록 값 유지, 같은 집합 = 검증 없는 no-op, 바뀌면 새로 들어온 것만 검증 —
     * 등록 뒤 비활성된 기존 참조로 400이 나지 않게. 세션을 만들기 전에 task에 반영해 createForTask가 복사하고,
     * 바뀌었으면 승인 이력 다음에 별도 이력 행을 남긴다(기존 승인 이력 문구는 그대로).
     * 작업 타입(스펙 2026-11-03 §4.2): null·공백 = 등록 값 유지, 같은 값 = 이력 없는 no-op, 다르면 세션을 만들기 전에 바꾸고
     * 참조 이력 다음에 `타입 변경: A → B` 행을 남긴다. 모르는 값은 다른 검증과 같이 세션 생성 전에 400.
     * 인터뷰가 실패·만료·취소되면 승인대기로 돌아오므로(InterviewService) 다시 승인할 때 한 번 더 바꿀 수 있다.
     * 인터뷰 방식(설계 2026-11-03-interview-superpowers-toggle §4): 끔은 {@code superpowersEnabled == FALSE}일 때만이다 — 바디가 없거나
     * 키가 없거나 true면 켬이다. 끔이면 세션에 false를 저장하고 타입 이력 다음에(마지막) `인터뷰 방식: 간단(superpowers 끔)` 행을 남긴다.
     * 레거시 분석완료 승인은 바디를 보지 않으므로 이 값도 무시된다.
     */
    private void startInterview(Task t, String adminId, ApproveRequest req) {
        List<TaskMcpSpec> extras = resolveMcpExtras(req == null ? null : req.mcpCatalogIds());
        String model = ModelEffortPolicy.resolveModel(req == null ? null : req.model());
        String effort = ModelEffortPolicy.resolveEffort(req == null ? null : req.effort());
        ModelEffortPolicy.validate(model, effort);   // 검증이 먼저 — 실패 시 세션이 생기면 안 된다
        TaskType requestedType = TaskType.parseRequest(req == null ? null : req.taskType());
        TaskType typeBefore = t.getTaskType();
        boolean typeChanged = requestedType != null && requestedType != typeBefore;
        // DB 연결 검증도 세션 생성 전 — 기준은 작업 등록자 (스펙 2026-10-14 §4)
        List<Long> dbIds = dbConnectionService.validateSelection(t.getRepoCatalogId(), t.getRequesterId(),
                req == null ? null : req.dbConnectionIds());
        RefRepoChanges.Change refChange = RefRepoChanges.diff(t.getRepoCatalogId(), t.getRefRepos(),
                req == null ? null : req.refRepos(), repoCatalogService);
        boolean superpowers = req == null || !Boolean.FALSE.equals(req.superpowersEnabled());

        t.setModel(model);
        t.setEffort(effort);
        t.setMcpsExtra(new ArrayList<>(extras));
        t.setDbConnectionIds(new ArrayList<>(dbIds));
        if (refChange != null) t.setRefRepos(new ArrayList<>(refChange.next()));
        if (typeChanged) t.setTaskType(requestedType);
        t.setFailureReason(null);
        interviewService.createForTask(t, model, effort, extras, superpowers);

        TaskStatus from = t.getStatus();
        t.setStatus(TaskStatus.INTERVIEWING);
        t.setUpdatedAt(OffsetDateTime.now());
        historyRepo.save(TaskStatusHistory.log(t.getId(), from, TaskStatus.INTERVIEWING,
                "user", adminId, "관리자 승인 → 인터뷰 시작"));
        if (refChange != null) {
            historyRepo.save(TaskStatusHistory.log(t.getId(), TaskStatus.INTERVIEWING, TaskStatus.INTERVIEWING,
                    "user", adminId, RefRepoChanges.approvalHistory(refChange)));
        }
        if (typeChanged) {
            historyRepo.save(TaskStatusHistory.log(t.getId(), TaskStatus.INTERVIEWING, TaskStatus.INTERVIEWING,
                    "user", adminId, "타입 변경: " + TaskType.labelOf(typeBefore) + " → " + TaskType.labelOf(requestedType)));
        }
        if (!superpowers) {
            historyRepo.save(TaskStatusHistory.log(t.getId(), TaskStatus.INTERVIEWING, TaskStatus.INTERVIEWING,
                    "user", adminId, "인터뷰 방식: 간단(superpowers 끔)"));
        }
    }

    /** 레거시: 분석완료 + admin 승인 → 구현/디자인 큐. 기존 동작 그대로. */
    private void approveAnalysis(Task t, String adminId) {
        TaskAnalysis a = analysisRepo.findById(t.getId())
                .orElseThrow(() -> TaskException.conflict("분석 결과가 없습니다"));
        boolean toDesign = t.isDesignRequested();
        String reason;
        if (!a.isApproved()) {
            a.setApproved(true);
            a.setApprovedBy(adminId);
            a.setApprovedAt(OffsetDateTime.now());
            reason = toDesign ? "관리자 승인 → 디자인 큐 진입" : "관리자 승인 → 구현 큐 진입";
        } else {
            reason = toDesign ? "이미 승인된 작업 → 디자인 큐 재진입" : "이미 승인된 작업 → 구현 큐 재진입";
        }
        TaskStatus from = t.getStatus();
        TaskStatus to = toDesign ? TaskStatus.DESIGN_PENDING : TaskStatus.APPROVED;
        t.setStatus(to);
        t.setUpdatedAt(OffsetDateTime.now());
        historyRepo.save(TaskStatusHistory.log(t.getId(), from, to, "user", adminId,
                reason + (to == TaskStatus.DESIGN_PENDING ? " (디자인 구간)" : "")));
    }

    /** 디자인승인대기 → 구현대기. admin 한정. */
    @Transactional
    public TaskDesign approveDesign(Long taskId, String adminId) {
        // 비관적 락(FOR UPDATE) — 동시 승인/반려 더블클릭과 스윕(DESIGNING stale 재큐잉)이
        // 같은 행을 두고 경합 시 갱신된 상태를 재판정해 이중 전이를 막는다.
        Task t = taskRepo.findActiveByIdForUpdate(taskId).orElseThrow(TaskException::notFound);
        DirectWork.reject(t);
        if (t.getStatus() != TaskStatus.DESIGN_REVIEW) {
            throw TaskException.conflict("디자인승인대기 상태에서만 승인할 수 있습니다 (현재: "
                    + t.getStatus().dbValue() + ")");
        }
        TaskDesign d = designRepo.findById(taskId)
                .orElseThrow(() -> TaskException.conflict("디자인 결과가 없습니다"));
        d.setApproved(true);
        d.setApprovedBy(adminId);
        d.setApprovedAt(OffsetDateTime.now());
        TaskStatus from = t.getStatus();
        t.setStatus(TaskStatus.APPROVED);
        t.setUpdatedAt(OffsetDateTime.now());
        historyRepo.save(TaskStatusHistory.log(t.getId(), from, TaskStatus.APPROVED,
                "user", adminId, "디자인 승인 → 구현 큐 진입"));
        return d;
    }

    /** 디자인승인대기 → 디자인대기 (피드백 반려, 최대 MAX_DESIGN_REJECTS회). admin 한정. */
    @Transactional
    public Task rejectDesign(Long taskId, String adminId, String feedback) {
        // 비관적 락(FOR UPDATE) — 동시 승인/반려 경합 시 재판정 (approveDesign과 동일 정책).
        Task t = taskRepo.findActiveByIdForUpdate(taskId).orElseThrow(TaskException::notFound);
        DirectWork.reject(t);
        if (t.getStatus() != TaskStatus.DESIGN_REVIEW) {
            throw TaskException.conflict("디자인승인대기 상태에서만 반려할 수 있습니다 (현재: "
                    + t.getStatus().dbValue() + ")");
        }
        TaskDesign d = designRepo.findById(taskId)
                .orElseThrow(() -> TaskException.conflict("디자인 결과가 없습니다"));
        if (d.getRejectCount() >= MAX_DESIGN_REJECTS) {
            throw TaskException.conflict("반려 한도(" + MAX_DESIGN_REJECTS
                    + ")에 도달했습니다 — 승인 또는 삭제만 가능합니다");
        }
        d.setFeedbackHistoryJson(appendFeedback(d.getFeedbackHistoryJson(), feedback, adminId));
        d.setRejectCount(d.getRejectCount() + 1);
        TaskStatus from = t.getStatus();
        t.setStatus(TaskStatus.DESIGN_PENDING);
        t.setWorkerId(null);
        t.setClaimedAt(null);
        t.setUpdatedAt(OffsetDateTime.now());
        historyRepo.save(TaskStatusHistory.log(t.getId(), from, TaskStatus.DESIGN_PENDING,
                "user", adminId, "디자인 반려 (" + d.getRejectCount() + "/" + MAX_DESIGN_REJECTS + ")"));
        return t;
    }

    /** feedback_history jsonb 배열에 항목 append. 파싱 실패 시 새 배열로 시작 (방어). */
    private String appendFeedback(String historyJson, String feedback, String adminId) {
        try {
            var list = objectMapper.readValue(
                    historyJson == null || historyJson.isBlank() ? "[]" : historyJson,
                    new com.fasterxml.jackson.core.type.TypeReference<java.util.List<java.util.Map<String, Object>>>() {});
            list.add(java.util.Map.of(
                    "feedback", feedback,
                    "rejectedBy", adminId,
                    "rejectedAt", OffsetDateTime.now().toString()));
            return objectMapper.writeValueAsString(list);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new TaskException(HttpStatus.INTERNAL_SERVER_ERROR, "피드백 이력 직렬화 실패");
        }
    }

    @Transactional
    public Task retry(Long taskId, String actorId, boolean isAdmin) {
        // 비관적 락(FOR UPDATE) — 더블클릭 재시도 시 retry_count 증분 유실/중복과 이중 재큐 방지.
        Task t = taskRepo.findActiveByIdForUpdate(taskId).orElseThrow(TaskException::notFound);
        if (!t.isOwnedBy(actorId) && !isAdmin) {
            throw TaskException.forbidden();
        }
        DirectWork.reject(t);
        if (t.getStatus() == TaskStatus.DESIGN_FAILED) {
            // 디자인 재시도: admin 수동 조작이므로 retryCount 소비 없음
            TaskStatus from = t.getStatus();
            t.setStatus(TaskStatus.DESIGN_PENDING);
            t.setFailureReason(null);
            t.setClaimedAt(null);
            t.setWorkerId(null);
            t.setUpdatedAt(OffsetDateTime.now());
            historyRepo.save(TaskStatusHistory.log(t.getId(), from, TaskStatus.DESIGN_PENDING,
                    isAdmin ? "system" : "user", actorId, "디자인 재시도"));
            return t;
        }
        if (t.getStatus() != TaskStatus.FAILED) {
            throw TaskException.conflict("분석실패/디자인실패 상태에서만 재시도할 수 있습니다 (현재: "
                    + t.getStatus().dbValue() + ")");
        }
        if (t.getRetryCount() >= t.getMaxRetry()) {
            throw TaskException.conflict("재시도 한도(" + t.getMaxRetry() + ")에 도달했습니다");
        }
        TaskStatus from = t.getStatus();
        t.setStatus(TaskStatus.PENDING);
        t.setRetryCount(t.getRetryCount() + 1);
        t.setFailureReason(null);
        t.setClaimedAt(null);
        t.setWorkerId(null);
        t.setUpdatedAt(OffsetDateTime.now());
        historyRepo.save(TaskStatusHistory.log(t.getId(), from, TaskStatus.PENDING,
                isAdmin ? "system" : "user", actorId,
                "재시도 (" + t.getRetryCount() + "/" + t.getMaxRetry() + ")"));
        return t;
    }

    /**
     * 구현실패 → 구현대기 (스펙 2026-10-15 §5.5). 관리자 한정(컨트롤러 @PreAuthorize). 시도 번호를 올려 워커가 베이스부터
     * 새 브랜치(-rN)로 다시 구현한다 — 이어하기 아님. rawMode가 null·공백이면 지금 방식 유지, 모르는 값이면 400.
     * 이전 실패 사유는 직전 이력에 남는다. 이전 브랜치는 이전 시도가 push했을 때(head_sha 있음)만 이 이력 사유에 적는다 —
     * 구현실패 보고의 head_branch는 push 여부와 무관해서, head_sha 없는 브랜치는 원격에 없을 수 있다.
     * 예외: 수정 회차가 열린 구현실패는 같은 회차를 같은 브랜치에서 다시 돈다(스펙 2026-11-03 §7, {@link #requeueFixRound}).
     */
    @Transactional
    public Task retryImplementation(Long taskId, String adminId, String rawMode) {
        return retryImplementation(taskId, adminId, rawMode, null);
    }

    /**
     * 재시도 + 참조 repo 빼기 (스펙 2026-10-24 §4.10). removeRefCatalogIds(null 원소는 무시)가 비면 위와 같다.
     * 고른 id는 모두 지금 작업 참조에 있어야 한다 — 아니면 아무것도 바꾸기 전에 400. 빼기만 하고 남은 참조는 같은 고정 커밋 그대로다.
     * 뺀 것이 있으면 재시도 이력(문구 불변) 다음에 같은 상태의 별도 이력 행 {@code 참조 제외(구현 재시도): {별칭}({브랜치}), …}
     * (작업 참조 순서)을 남긴다. 모두 빼면 참조 없는 구현이 된다(참조를 모르는 워커도 claim할 수 있다).
     */
    @Transactional
    public Task retryImplementation(Long taskId, String adminId, String rawMode, List<Long> removeRefCatalogIds) {
        ImplementationMode requested = ImplementationModePolicy.parse(rawMode, null);
        // 비관적 락(FOR UPDATE) — 연타 재시도의 시도 번호 이중 증가와 claim 경합 방지.
        Task t = taskRepo.findActiveByIdForUpdate(taskId).orElseThrow(TaskException::notFound);
        DirectWork.reject(t);
        if (t.getStatus() != TaskStatus.IMPLEMENTATION_FAILED) {
            throw TaskException.conflict("구현실패 상태에서만 구현을 재시도할 수 있습니다 (현재: "
                    + t.getStatus().dbValue() + ")");
        }
        Set<Long> removeIds = removeRefCatalogIds == null ? Set.of() : removeRefCatalogIds.stream()
                .filter(Objects::nonNull).collect(Collectors.toSet());
        List<RefRepo> refs = t.getRefRepos() == null ? List.of() : t.getRefRepos();
        Set<Long> present = refs.stream().map(RefRepo::catalogId).collect(Collectors.toSet());
        if (!present.containsAll(removeIds)) {
            throw new TaskException(HttpStatus.BAD_REQUEST, "작업에 없는 참조는 뺄 수 없습니다");
        }
        TaskStatus from = t.getStatus();
        String reason = t.getActiveFixRequestId() != null
                ? requeueFixRound(t, rawMode, requested)
                : requeueFromScratch(t, requested);
        historyRepo.save(TaskStatusHistory.log(t.getId(), from, TaskStatus.APPROVED, "user", adminId, reason));

        if (!removeIds.isEmpty()) {
            List<RefRepo> removed = refs.stream().filter(r -> removeIds.contains(r.catalogId())).toList();
            t.setRefRepos(new ArrayList<>(refs.stream().filter(r -> !removeIds.contains(r.catalogId())).toList()));
            historyRepo.save(TaskStatusHistory.log(t.getId(), TaskStatus.APPROVED, TaskStatus.APPROVED, "user", adminId,
                    "참조 제외(구현 재시도): " + removed.stream().map(RefRepo::label).collect(Collectors.joining(", "))));
        }
        return t;
    }

    /** 첫 구현의 재시도 — 시도 번호 +1, 베이스부터 새 브랜치(-rN). 이력 사유를 돌려준다. */
    private static String requeueFromScratch(Task t, ImplementationMode requested) {
        ImplementationMode before = t.getImplementationMode();
        ImplementationMode after = requested == null ? before : requested;
        boolean pushed = t.getHeadSha() != null && !t.getHeadSha().isBlank();
        String previousBranch = pushed ? t.getHeadBranch() : null;

        t.prepareImplementationRequeue();
        t.setImplementationMode(after);
        t.setRestartRequeueCount(0);

        return "구현 재시도 (" + t.getImplementationAttempt() + "회째, 구현 방식: " + modeChange(before, after)
                + (previousBranch == null || previousBranch.isBlank() ? "" : ", 이전 브랜치: " + previousBranch) + ")";
    }

    /**
     * 수정 회차의 재시도 (스펙 2026-11-03 §7) — 같은 회차를 같은 브랜치에서 다시 돈다. 작업의 시도 번호·브랜치·head_sha·PR·구현 방식은
     * 그대로 두고(prepareFixRoundRequeue) 회차 안 시도 번호만 올린다. 방식은 회차 기록의 것을 바꾼다 — 직접·리뷰만(parseFixMode, SDD 400),
     * 고르지 않으면 회차의 방식 그대로. 회차 기록이 없거나 깨졌으면 409 — 수정 중단(TaskFixService.abort)이 회차를 닫는 출구다.
     * 바꾸기 전에 모든 검증을 끝낸다. 이력 사유를 돌려준다.
     */
    private String requeueFixRound(Task t, String rawMode, ImplementationMode requested) {
        TaskFixRequest r = FixRounds.openRequest(fixRequestRepo, t);
        if (r == null) {
            throw TaskException.conflict("열린 수정 회차 기록(요청 #" + t.getActiveFixRequestId()
                    + ")이 없어 구현을 재시도할 수 없습니다 — 수정 중단으로 회차를 닫으세요");
        }
        ImplementationMode before = FixRounds.modeOf(r);
        // 기준 브랜치 반영 회차는 늘 DIRECT — 화면이 보낸 방식(SDD 포함)은 보지 않는다(parseFixMode는 SDD에 400)
        ImplementationMode after = FixRounds.isBaseSync(r) ? ImplementationMode.DIRECT
                : requested == null ? before : TaskFixService.parseFixMode(rawMode);

        t.prepareFixRoundRequeue();
        t.setRestartRequeueCount(0);
        r.setAttempt(r.getAttempt() + 1);
        r.setImplementationMode(after);
        fixRequestRepo.save(r);

        return FixRounds.label(r) + " 구현 재시도 (" + r.getAttempt() + "회째, 구현 방식: " + modeChange(before, after) + ")";
    }

    private static String modeChange(ImplementationMode before, ImplementationMode after) {
        return before == after ? after.label() : before.label() + " → " + after.label();
    }

    /** PR생성 → 배포대기. admin 한정. 워커가 다음 폴링에 claim해 배포 수행. */
    @Transactional
    public Task deploy(Long taskId, String adminId, List<EnvVar> envVars) {
        return deploy(taskId, adminId, envVars, null);
    }

    /** dbSelection==null이면 저장된 DB 선택 유지, 아니면 검증 뒤 그대로 저장 (스펙 2026-11-24). */
    @Transactional
    public Task deploy(Long taskId, String adminId, List<EnvVar> envVars, List<DeployDbChoice> dbSelection) {
        // 비관적 락(FOR UPDATE) — 더블클릭 이중 배포 큐 진입 방지 + env_vars 덮어쓰기 직렬화.
        Task t = taskRepo.findActiveByIdForUpdate(taskId).orElseThrow(TaskException::notFound);
        DirectWork.reject(t);
        if (t.getStatus() != TaskStatus.PR_CREATED) {
            throw TaskException.conflict("PR생성 상태에서만 배포할 수 있습니다 (현재: "
                    + t.getStatus().dbValue() + ")");
        }
        applyDeployInputs(t, adminId, envVars, dbSelection);
        return toDeployPending(t, adminId, "관리자 배포 요청 → 배포 큐 진입");
    }

    /** 배포완료/배포실패/배포중단됨 → 배포대기 (기존 컨테이너는 배포 시 stop 후 교체). */
    @Transactional
    public Task redeploy(Long taskId, String adminId, List<EnvVar> envVars) {
        return redeploy(taskId, adminId, envVars, null);
    }

    @Transactional
    public Task redeploy(Long taskId, String adminId, List<EnvVar> envVars, List<DeployDbChoice> dbSelection) {
        // 비관적 락(FOR UPDATE) — 재배포 vs 중지/reconcile 경합 시 갱신된 상태를 재판정.
        Task t = taskRepo.findActiveByIdForUpdate(taskId).orElseThrow(TaskException::notFound);
        DirectWork.reject(t);
        if (t.getStatus() != TaskStatus.DEPLOYED && t.getStatus() != TaskStatus.DEPLOY_FAILED
                && t.getStatus() != TaskStatus.DEPLOY_LOST) {
            throw TaskException.conflict("배포완료/배포실패/배포중단됨 상태에서만 재배포할 수 있습니다 (현재: "
                    + t.getStatus().dbValue() + ")");
        }
        applyDeployInputs(t, adminId, envVars, dbSelection);
        return toDeployPending(t, adminId, "관리자 재배포 요청 → 배포 큐 진입");
    }

    /** 검증을 모두 끝낸 뒤에만 작업을 바꾼다 — 위반이면 아무것도 바뀌지 않는다. */
    private void applyDeployInputs(Task t, String adminId, List<EnvVar> envVars, List<DeployDbChoice> dbSelection) {
        boolean selecting = dbSelection != null;
        DeployConfig cfg = null;
        Long catalogId = null;
        if (repoCatalogRepo != null && (envVars != null || selecting)) {
            RepoCatalogEntry cat = RepoCatalogRepository.findForTask(repoCatalogRepo, t.getRepoCatalogId(), t.getGitUrl())
                    .orElse(null);
            cfg = cat == null ? null : cat.getDeployConfig();
            catalogId = cat == null ? null : cat.getId();
        }
        if (envVars != null && cfg != null) {
            Set<String> dbNames = DeployConfigValidator.dbEnvNames(cfg);
            for (EnvVar v : envVars) {
                if (v != null && v.key() != null && dbNames.contains(v.key())) {
                    throw new TaskException(HttpStatus.BAD_REQUEST,
                            "배포 DB가 정하는 변수는 따로 넣을 수 없습니다: " + v.key());
                }
            }
        }
        List<DeployDbChoice> validated = null;
        if (selecting) {
            if (dbConnectionRepo == null && !dbSelection.isEmpty()) {
                throw new TaskException(HttpStatus.BAD_REQUEST, "DB 선택을 처리할 수 없습니다");
            }
            try {
                validated = DeployDbSelectionValidator.validate(cfg, t, catalogId, adminId, dbSelection,
                        id -> dbConnectionRepo == null ? Optional.empty() : dbConnectionRepo.findById(id));
            } catch (IllegalArgumentException e) {
                throw new TaskException(HttpStatus.BAD_REQUEST, e.getMessage());
            }
        }
        if (envVars != null) t.setEnvVars(new ArrayList<>(envVars));
        if (validated != null) t.setDeployDbSelection(new ArrayList<>(validated));
    }

    /**
     * 배포 다이얼로그 미리 채움 (스펙 2026-10-07 §6). 저장된 env가 없을 때만 같은 레포(같은 호스트)의
     * 직전 배포를 찾아 값을 가져온다. 삭제된 작업은 404.
     */
    @Transactional(readOnly = true)
    public DeployEnvSuggestionResponse deployEnvSuggestion(Long taskId) {
        return deployEnvSuggestion(taskId, null);
    }

    /**
     * adminId = 요청 관리자(DB 선택지의 "본인 개인 연결" 기준). 레포 카탈로그에 배포 설정이 있으면 카탈로그 변수·DB 자리를 싣는다
     * (스펙 2026-11-24 §7.2·§9). 없으면 예전과 같고 databases만 빈 목록.
     */
    @Transactional(readOnly = true)
    public DeployEnvSuggestionResponse deployEnvSuggestion(Long taskId, String adminId) {
        Task t = taskRepo.findActiveById(taskId).orElseThrow(TaskException::notFound);
        List<EnvVar> saved = t.getEnvVars() == null ? List.of() : t.getEnvVars();
        boolean hasSaved = saved.stream().anyMatch(v -> v != null && !v.key().isBlank());
        RepoCatalogEntry cat = repoCatalogRepo == null ? null
                : RepoCatalogRepository.findForTask(repoCatalogRepo, t.getRepoCatalogId(), t.getGitUrl()).orElse(null);
        DeployConfig cfg = cat == null ? null : cat.getDeployConfig();
        if (cfg == null) {
            Task previous = hasSaved ? null : findPreviousDeploy(t, false);
            return DeployEnvSuggester.suggest(saved, t.getEnvTemplate(),
                    previous == null ? List.of() : previous.getEnvVars(),
                    previous == null ? null : previous.getId());
        }

        List<DeployDbChoice> savedSelection = t.getDeployDbSelection() == null ? List.of() : t.getDeployDbSelection();
        boolean needDbPrevious = savedSelection.isEmpty() && !cfg.databases().isEmpty();
        Task previous = (!hasSaved || needDbPrevious) ? findPreviousDeploy(t, true) : null;
        List<DeployDbChoice> prevSelection = previous == null || previous.getDeployDbSelection() == null
                ? List.of() : previous.getDeployDbSelection();

        List<DeployEnvSuggestionResponse.DbSlotView> views = new ArrayList<>();
        for (DeployConfig.DbSlot slot : cfg.databases()) {
            DeployDbChoice savedChoice = findSlot(savedSelection, slot.slot());
            Long savedId = savedChoice == null ? null : savedChoice.connectionId();
            List<DeployEnvSuggestionResponse.Choice> choices = dbConnectionService.deployChoices(
                    cat.getId(), adminId, new HashSet<>(slot.dbTypes()), savedId);
            DeployEnvSuggestionResponse.Selected selected = null;
            if (!savedSelection.isEmpty()) {
                if (savedChoice != null) {
                    selected = new DeployEnvSuggestionResponse.Selected(savedId, DeployEnvSuggestionResponse.Source.SAVED);
                }
            } else {
                DeployDbChoice p = findSlot(prevSelection, slot.slot());
                if (p != null && p.connectionId() != null
                        && choices.stream().anyMatch(c -> c.id() == p.connectionId())) {
                    selected = new DeployEnvSuggestionResponse.Selected(p.connectionId(),
                            DeployEnvSuggestionResponse.Source.PREVIOUS);
                }
            }
            views.add(new DeployEnvSuggestionResponse.DbSlotView(slot.slot(), slot.label(),
                    slot.dbTypes().stream().map(Enum::name).toList(), targetSummary(slot.target()), selected, choices));
        }
        return DeployEnvSuggester.suggest(saved, t.getEnvTemplate(),
                previous == null ? List.of() : previous.getEnvVars(),
                previous == null ? null : previous.getId(), cfg, views);
    }

    private static DeployDbChoice findSlot(List<DeployDbChoice> selection, String slot) {
        for (DeployDbChoice c : selection) {
            if (c != null && slot.equals(c.slot())) return c;
        }
        return null;
    }

    private static String targetSummary(DeployConfig.Target target) {
        if (target == null) return "";
        if (target.kind() == DeployConfig.TargetKind.FILE) {
            return target.path() + " (" + String.join(", ", target.entries().keySet()) + ")";
        }
        return "env " + String.join(", ", target.entries().keySet());
    }

    private Task findPreviousDeploy(Task t, boolean withInput) {
        String host = RepoRef.fromSnapshot(t.getGithubRepo(), t.getGitUrl()).host();
        List<Task> candidates = withInput
                ? taskRepo.findRecentlyDeployedWithInput(t.getGithubRepo(), t.getId(), TaskStatus.DEPLOY_PENDING.dbValue())
                : taskRepo.findRecentlyDeployedWithEnv(t.getGithubRepo(), t.getId(), TaskStatus.DEPLOY_PENDING.dbValue());
        return candidates.stream()
                .filter(c -> host.equals(RepoRef.fromSnapshot(c.getGithubRepo(), c.getGitUrl()).host()))
                .findFirst()
                .orElse(null);
    }

    /** 배포완료/배포실패/배포중단됨 → 배포중지대기. 워커가 claim해 컨테이너 stop 후 PR생성 복귀. */
    @Transactional
    public Task undeploy(Long taskId, String adminId) {
        // 비관적 락(FOR UPDATE) — 중지 vs 재배포/reconcile 경합 시 갱신된 상태를 재판정.
        Task t = taskRepo.findActiveByIdForUpdate(taskId).orElseThrow(TaskException::notFound);
        DirectWork.reject(t);
        if (t.getStatus() != TaskStatus.DEPLOYED && t.getStatus() != TaskStatus.DEPLOY_FAILED
                && t.getStatus() != TaskStatus.DEPLOY_LOST) {
            throw TaskException.conflict("배포완료/배포실패/배포중단됨 상태에서만 중지할 수 있습니다 (현재: "
                    + t.getStatus().dbValue() + ")");
        }
        TaskStatus from = t.getStatus();
        t.setStatus(TaskStatus.UNDEPLOY_PENDING);
        t.setClaimedAt(null);
        t.setWorkerId(null);
        t.setUpdatedAt(OffsetDateTime.now());
        historyRepo.save(TaskStatusHistory.log(t.getId(), from, TaskStatus.UNDEPLOY_PENDING,
                "user", adminId, "관리자 배포 중지 요청"));
        return t;
    }

    private Task toDeployPending(Task t, String adminId, String reason) {
        TaskStatus from = t.getStatus();
        t.setStatus(TaskStatus.DEPLOY_PENDING);
        t.setFailureReason(null);   // 새 배포 시도 — 지난 배포 실패 사유를 넘기지 않는다(재시도 경로와 동일)
        t.setClaimedAt(null);
        t.setWorkerId(null);
        t.setUpdatedAt(OffsetDateTime.now());
        historyRepo.save(TaskStatusHistory.log(t.getId(), from, TaskStatus.DEPLOY_PENDING,
                "user", adminId, reason));
        return t;
    }
}
