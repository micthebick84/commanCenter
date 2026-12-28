package com.hamonsoft.netismaker.controller;

import com.hamonsoft.netismaker.dto.ApproveRequest;
import com.hamonsoft.netismaker.dto.DeployEnvSuggestionResponse;
import com.hamonsoft.netismaker.dto.DeployRequest;
import com.hamonsoft.netismaker.dto.ImplementationRetryRequest;
import com.hamonsoft.netismaker.dto.InterviewSummaryResponse;
import com.hamonsoft.netismaker.dto.RejectDesignRequest;
import com.hamonsoft.netismaker.dto.TaskCreateRequest;
import com.hamonsoft.netismaker.dto.TaskHistoryResponse;
import com.hamonsoft.netismaker.dto.TaskResponse;
import com.hamonsoft.netismaker.dto.WorkRecordView;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskAttachment;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.service.DeployLogStreamService;
import com.hamonsoft.netismaker.service.InterviewService;
import com.hamonsoft.netismaker.service.TaskException;
import com.hamonsoft.netismaker.service.TaskFixService;
import com.hamonsoft.netismaker.service.TaskService;
import com.hamonsoft.netismaker.service.TaskTypeFilter;
import com.hamonsoft.netismaker.workrecord.WorkRecordViewLoader;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 *  사용자/관리자 작업 API. DESIGN §12 표면 그대로.
 *
 *  권한:
 *    GET/POST/cancel/delete/retry — JWT(USER 또는 ADMIN)
 *    POST /approve                — ROLE_ADMIN 한정 (@PreAuthorize)
 */
@RestController
@RequestMapping("/api/tasks")
@Profile("api")
public class TaskController {

    private final TaskService taskService;
    private final DeployLogStreamService deployLogStream;
    private final InterviewService interviewService;
    private final TaskFixService fixService;
    private final WorkRecordViewLoader workRecords;

    public TaskController(TaskService taskService, DeployLogStreamService deployLogStream,
                          InterviewService interviewService, TaskFixService fixService,
                          WorkRecordViewLoader workRecords) {
        this.taskService = taskService;
        this.deployLogStream = deployLogStream;
        this.interviewService = interviewService;
        this.fixService = fixService;
        this.workRecords = workRecords;
    }

    /**
     * 상세 응답의 참조 칩을 진행 중 인터뷰 세션 값(고정·실패 상태 포함)으로 싣는 단계 (스펙 2026-10-24 §4.9).
     * 목록·다른 엔드포인트는 작업의 참조만 — 세션 조회를 늘리지 않는다.
     */
    private static final Set<TaskStatus> INTERVIEW_STAGE = EnumSet.of(
            TaskStatus.INTERVIEWING, TaskStatus.INTERVIEW_INPUT, TaskStatus.INTERVIEW_REVIEW);

    /** 관리자가 아니면 비밀 env 값을 비운다 (스펙 2026-10-07 §7). 관리자 전용 엔드포인트에는 쓰지 않는다. TaskCloseController도 쓴다. */
    static TaskResponse forViewer(TaskResponse r, boolean isAdmin) {
        return isAdmin ? r : r.redactSecretValues();
    }

    @PostMapping
    public ResponseEntity<TaskResponse> create(@RequestBody @Valid TaskCreateRequest req,
                                               JwtAuthenticationToken auth) {
        String userId = AuthContext.requireUserId(auth);
        boolean isAdmin = AuthContext.isAdmin(auth);
        Task t = taskService.create(req, userId, AuthContext.email(auth), isAdmin);
        TaskResponse body = forViewer(TaskResponse.of(t, null), isAdmin);
        return ResponseEntity.created(URI.create("/api/tasks/" + t.getId())).body(body);
    }

    /**
     * 파일 첨부 등록 (스펙 2026-08-16 §5.1). 기존 JSON 매핑은 consumes 미지정 그대로 —
     * multipart 요청만 이 더 구체적인 매핑으로 라우팅된다. 기존 매핑에 consumes를 달지 말 것.
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<TaskResponse> createMultipart(
            @RequestPart("meta") @Valid TaskCreateRequest req,
            @RequestPart(value = "files", required = false) List<MultipartFile> files,
            JwtAuthenticationToken auth) {
        String userId = AuthContext.requireUserId(auth);
        boolean isAdmin = AuthContext.isAdmin(auth);
        Task t = taskService.create(req, files, userId, AuthContext.email(auth), isAdmin);
        TaskResponse body = forViewer(TaskResponse.of(t, null), isAdmin);
        return ResponseEntity.created(URI.create("/api/tasks/" + t.getId())).body(body);
    }

    /** excludeClosed=true면 작업종료를 뺀다 — 작업 화면은 진행 중인 작업만 보고, 끝난 작업은 종료 작업 메뉴(ClosedTaskController)가 맡는다. */
    @GetMapping
    public Page<TaskResponse> list(@RequestParam(required = false) TaskStatus status,
                                   @RequestParam(required = false) String type,
                                   @RequestParam(defaultValue = "false") boolean mine,
                                   @RequestParam(defaultValue = "false") boolean excludeClosed,
                                   @PageableDefault(size = 20) Pageable pageable,
                                   JwtAuthenticationToken auth) {
        String userId = AuthContext.requireUserId(auth);
        boolean isAdmin = AuthContext.isAdmin(auth);
        Page<Task> page = taskService.list(userId, isAdmin, mine, status, TaskTypeFilter.parse(type),
                excludeClosed, pageable);
        List<Long> ids = page.getContent().stream().map(Task::getId).toList();
        Map<Long, BigDecimal> totals = taskService.costTotals(ids);
        Map<Long, WorkRecordView> views = workRecords.forList(ids);
        return page.map(t -> {
            TaskResponse base = TaskResponse.of(t, null).withWorkRecord(views.get(t.getId()));
            BigDecimal total = totals.get(t.getId());
            return forViewer(total == null ? base : TaskResponse.withTotalCost(base, total), isAdmin);
        });
    }

    @GetMapping("/{id}")
    public TaskResponse get(@PathVariable Long id, JwtAuthenticationToken auth) {
        String userId = AuthContext.requireUserId(auth);
        boolean isAdmin = AuthContext.isAdmin(auth);
        Task t = taskService.getForView(id, userId, isAdmin);
        // 최신 세션은 한 번만 읽는다 — 상세가 열 세션 id와, 인터뷰 단계면 보여 줄 그 세션의 참조, 그 세션의 인터뷰 방식
        Optional<InterviewService.LatestSession> latest = interviewService.latestSessionForTask(id);
        TaskResponse r = TaskResponse.ofWithUsage(t, taskService.getAnalysis(id).orElse(null),
                taskService.getDesign(id).orElse(null),
                latest.map(InterviewService.LatestSession::id).orElse(null),
                taskService.getAttachments(id),
                taskService.getStageUsage(id));
        if (INTERVIEW_STAGE.contains(t.getStatus()) && latest.isPresent()) {
            r = r.withRefRepos(latest.get().refRepos());
        }
        // 인터뷰 방식(superpowers 끔 칩·계획 고쳐 달라기 안내)은 상태와 무관하게 최신 세션 값 — 세션이 없으면 null (설계 2026-11-03-interview-superpowers-toggle §4)
        r = r.withInterviewSuperpowersEnabled(latest.map(InterviewService.LatestSession::superpowersEnabled).orElse(null));
        // 수정 요청 회차 현황은 상세에서만 — 목록은 null (스펙 2026-11-03 §6)
        r = r.withFix(fixService.fixViewOf(t));
        r = r.withWorkRecord(workRecords.detail(id));
        return forViewer(r, isAdmin);
    }

    /**
     * task의 인터뷰 세션 이력 (최신순, 경량). 재승인으로 세션이 여러 개 쌓인 task의
     * 과거 transcript 발견용. ACL(task 소유자 또는 관리자)은 서비스에서 검증.
     */
    @GetMapping("/{id}/interviews")
    public List<InterviewSummaryResponse> interviews(@PathVariable Long id, JwtAuthenticationToken auth) {
        String userId = AuthContext.requireUserId(auth);
        return interviewService.listForTask(id, userId, AuthContext.isAdmin(auth));
    }

    /**
     * 상태 변경 이력(최신순, 최대 200). ACL = 작업 조회와 동일(소유자 또는 관리자, 삭제된 작업 404).
     * 스펙 2026-09-06 §6 — 모바일 상세 "진행 이력" 타임라인.
     */
    @GetMapping("/{id}/history")
    public List<TaskHistoryResponse> history(@PathVariable Long id, JwtAuthenticationToken auth) {
        String userId = AuthContext.requireUserId(auth);
        taskService.getForView(id, userId, AuthContext.isAdmin(auth));
        return taskService.getHistory(id, 200).stream().map(TaskHistoryResponse::of).toList();
    }

    @PostMapping("/{id}/cancel")
    public TaskResponse cancel(@PathVariable Long id, JwtAuthenticationToken auth) {
        String userId = AuthContext.requireUserId(auth);
        boolean isAdmin = AuthContext.isAdmin(auth);
        Task t = taskService.cancel(id, userId, isAdmin);
        return forViewer(TaskResponse.of(t, null), isAdmin);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long id, JwtAuthenticationToken auth) {
        String userId = AuthContext.requireUserId(auth);
        boolean isAdmin = AuthContext.isAdmin(auth);
        taskService.softDelete(id, userId, isAdmin);
    }

    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public TaskResponse approve(@PathVariable Long id,
                                @Valid @RequestBody(required = false) ApproveRequest body,
                                JwtAuthenticationToken auth) {
        String adminId = AuthContext.requireUserId(auth);
        taskService.approve(id, adminId, body);
        Task t = taskService.getForView(id, adminId, true);
        return TaskResponse.of(t, taskService.getAnalysis(id).orElse(null));
    }

    @PostMapping("/{id}/design/approve")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public TaskResponse approveDesign(@PathVariable Long id, JwtAuthenticationToken auth) {
        String adminId = AuthContext.requireUserId(auth);
        taskService.approveDesign(id, adminId);
        Task t = taskService.getForView(id, adminId, true);
        return TaskResponse.of(t, taskService.getAnalysis(id).orElse(null),
                taskService.getDesign(id).orElse(null));
    }

    @PostMapping("/{id}/design/reject")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public TaskResponse rejectDesign(@PathVariable Long id,
                                     @RequestBody @Valid RejectDesignRequest body,
                                     JwtAuthenticationToken auth) {
        String adminId = AuthContext.requireUserId(auth);
        taskService.rejectDesign(id, adminId, body.feedback());
        Task t = taskService.getForView(id, adminId, true);
        return TaskResponse.of(t, taskService.getAnalysis(id).orElse(null),
                taskService.getDesign(id).orElse(null));
    }

    @PostMapping("/{id}/retry")
    public TaskResponse retry(@PathVariable Long id, JwtAuthenticationToken auth) {
        String userId = AuthContext.requireUserId(auth);
        boolean isAdmin = AuthContext.isAdmin(auth);
        Task t = taskService.retry(id, userId, isAdmin);
        return forViewer(TaskResponse.of(t, null), isAdmin);
    }

    /** 구현실패 → 구현대기, 방식 다시 고르기 (스펙 2026-10-15 §5.5) + 참조 repo 빼기 (스펙 2026-10-24 §4.10). */
    @PostMapping("/{id}/implementation/retry")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public TaskResponse retryImplementation(@PathVariable Long id,
                                            @RequestBody(required = false) ImplementationRetryRequest body,
                                            JwtAuthenticationToken auth) {
        String adminId = AuthContext.requireUserId(auth);
        taskService.retryImplementation(id, adminId, body == null ? null : body.implementationMode(),
                body == null ? null : body.removeRefCatalogIds());
        Task t = taskService.getForView(id, adminId, true);
        return TaskResponse.of(t, taskService.getAnalysis(id).orElse(null));
    }

    @PostMapping("/{id}/deploy")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public TaskResponse deploy(@PathVariable Long id,
                               @Valid @RequestBody(required = false) DeployRequest body,
                               JwtAuthenticationToken auth) {
        String adminId = AuthContext.requireUserId(auth);
        taskService.deploy(id, adminId, body == null ? null : body.envVars(),
                body == null ? null : body.dbSelection());
        Task t = taskService.getForView(id, adminId, true);
        return TaskResponse.of(t, taskService.getAnalysis(id).orElse(null));
    }

    @PostMapping("/{id}/redeploy")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public TaskResponse redeploy(@PathVariable Long id,
                                 @Valid @RequestBody(required = false) DeployRequest body,
                                 JwtAuthenticationToken auth) {
        String adminId = AuthContext.requireUserId(auth);
        taskService.redeploy(id, adminId, body == null ? null : body.envVars(),
                body == null ? null : body.dbSelection());
        Task t = taskService.getForView(id, adminId, true);
        return TaskResponse.of(t, taskService.getAnalysis(id).orElse(null));
    }

    @PostMapping("/{id}/undeploy")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public TaskResponse undeploy(@PathVariable Long id, JwtAuthenticationToken auth) {
        String adminId = AuthContext.requireUserId(auth);
        taskService.undeploy(id, adminId);
        Task t = taskService.getForView(id, adminId, true);
        return TaskResponse.of(t, taskService.getAnalysis(id).orElse(null));
    }

    /** 배포 다이얼로그 미리 채움 — 구현 시 추출한 이름 + 직전 배포 값(비밀 포함, 평문)이라 관리자 한정 (스펙 2026-10-07 §6). */
    @GetMapping("/{id}/deploy-env")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public DeployEnvSuggestionResponse deployEnv(@PathVariable Long id, JwtAuthenticationToken auth) {
        return taskService.deployEnvSuggestion(id, AuthContext.requireUserId(auth));
    }

    @GetMapping(value = "/{id}/logs/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter logsStream(@PathVariable Long id, JwtAuthenticationToken auth) {
        String userId = AuthContext.requireUserId(auth);
        boolean isAdmin = AuthContext.isAdmin(auth);
        taskService.getForView(id, userId, isAdmin); // 접근 권한 검증 (없으면 예외)
        return deployLogStream.subscribe(id);
    }

    /**
     * 첨부 다운로드 (스펙 2026-08-16 §5.3). ACL = getForView(요청자 본인 or ADMIN) —
     * logsStream과 동일 패턴. 한글 파일명은 RFC 5987 filename*으로.
     */
    @GetMapping("/{id}/attachments/{attId}")
    public ResponseEntity<Resource> downloadAttachment(@PathVariable Long id,
                                                       @PathVariable Long attId,
                                                       JwtAuthenticationToken auth) {
        String userId = AuthContext.requireUserId(auth);
        boolean isAdmin = AuthContext.isAdmin(auth);
        taskService.getForView(id, userId, isAdmin); // 접근 권한 검증 (없으면 403/404 예외)
        TaskAttachment att = taskService.getAttachment(id, attId);
        Path file = taskService.resolveAttachmentPath(att);
        if (!Files.exists(file)) {
            throw new TaskException(HttpStatus.NOT_FOUND, "첨부 파일이 서버에 존재하지 않습니다");
        }
        ContentDisposition cd = ContentDisposition.attachment()
                .filename(att.getOriginalFilename(), StandardCharsets.UTF_8)
                .build();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, cd.toString())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .contentLength(att.getSizeBytes())
                .body(new FileSystemResource(file));
    }
}
