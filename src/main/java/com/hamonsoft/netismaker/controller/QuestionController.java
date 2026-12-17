package com.hamonsoft.netismaker.controller;

import com.hamonsoft.netismaker.dto.DeployTaskListResponse;
import com.hamonsoft.netismaker.dto.InterviewResponse;
import com.hamonsoft.netismaker.dto.QuestionAskRequest;
import com.hamonsoft.netismaker.dto.QuestionCreateRequest;
import com.hamonsoft.netismaker.dto.QuestionRouteRequest;
import com.hamonsoft.netismaker.dto.QuestionRouteResponse;
import com.hamonsoft.netismaker.service.route.QuestionRouteService;
import com.hamonsoft.netismaker.dto.QuestionSummaryResponse;
import com.hamonsoft.netismaker.dto.SuggestionView;
import com.hamonsoft.netismaker.service.TaskException;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.InterviewStatus;
import com.hamonsoft.netismaker.entity.InterviewTurn;
import com.hamonsoft.netismaker.entity.QuestionAttachment;
import com.hamonsoft.netismaker.service.InterviewStreamService;
import com.hamonsoft.netismaker.service.QuestionDeployTaskService;
import com.hamonsoft.netismaker.service.QuestionService;
import com.hamonsoft.netismaker.service.suggest.QuestionSuggestService;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

/**
 * 질문 세션(Q&A) API — 스펙 2026-08-30 §5. JWT 인증만(USER+ADMIN 공용, @PreAuthorize 없음).
 * ACL은 세션 소유자 OR 관리자(InterviewService.requireOwner) — InterviewController와 달리 isAdmin을
 * 하드코딩하지 않고 AuthContext.isAdmin(auth) 실값을 넘긴다. kind 불일치는 404, 타인 소유는 403.
 * SSE 이벤트/상태 전이는 InterviewStreamService·InterviewService를 그대로 공유한다.
 *
 * 2026-09-13(스펙 question-mcp-attachments): 등록/추가질문에 multipart 매핑(meta JSON + files) 추가,
 * 대화 중 MCP 변경 시 note SSE, 첨부 다운로드. 기존 JSON 매핑은 consumes 미지정 그대로 — 달지 말 것.
 */
@RestController
@RequestMapping("/api/questions")
@Profile("api")
public class QuestionController {

    private static final Logger log = LoggerFactory.getLogger(QuestionController.class);

    private final QuestionService questionService;
    private final InterviewStreamService interviewStream;
    private final QuestionRouteService routeService;
    private final QuestionSuggestService suggestService;

    public QuestionController(QuestionService questionService, InterviewStreamService interviewStream,
                              QuestionRouteService routeService, QuestionSuggestService suggestService) {
        this.questionService = questionService;
        this.interviewStream = interviewStream;
        this.routeService = routeService;
        this.suggestService = suggestService;
    }

    /**
     * 질문 스냅샷에 대화 중 제안을 붙인다 (스펙 2026-11-22 §6.2). 질문 조회 트랜잭션 밖에서 - 안에서 하면 제안 조회의 예외가
     * 트랜잭션을 롤백 전용으로 만들어 대화 화면 자체가 열리지 않는다. 실패하면 제안 없이 응답한다(로그에는 예외 종류만).
     */
    private InterviewResponse withSuggestions(InterviewResponse r) {
        try {
            return r.withSuggestions(suggestService.views(r.id()));
        } catch (RuntimeException e) {
            log.warn("질문 제안 조회 실패 session={}: {}", r.id(), e.getClass().getSimpleName());
            return r;
        }
    }

    /** 배포 작업 도구(스펙 2026-10-28 §4.1). 생성자를 바꾸지 않으려고 setter 주입 - 없는 구성(단위 시험)에서는 꺼짐으로 답한다. */
    private QuestionDeployTaskService deployTaskService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDeployTaskService(QuestionDeployTaskService deployTaskService) {
        this.deployTaskService = deployTaskService;
    }

    /** 질문 등록 전 레포 추천 (스펙 2026-11-20 §6.1). 추천 쪽 문제는 오류가 아니라 200 + UNAVAILABLE. */
    @PostMapping("/route")
    public QuestionRouteResponse route(@RequestBody @Valid QuestionRouteRequest req, JwtAuthenticationToken auth) {
        return routeService.route(req.question(), AuthContext.requireUserId(auth));
    }

    @PostMapping
    public ResponseEntity<QuestionSummaryResponse> create(@RequestBody @Valid QuestionCreateRequest req,
                                                          JwtAuthenticationToken auth) {
        String userId = AuthContext.requireUserId(auth);
        InterviewSession s = questionService.create(req, null, userId, AuthContext.isAdmin(auth));
        return ResponseEntity.created(URI.create("/api/questions/" + s.getId()))
                .body(QuestionSummaryResponse.of(s));
    }

    /**
     * 파일 첨부 등록 (스펙 2026-09-13 §5.1). TaskController.createMultipart 선례 — multipart 요청만
     * 이 더 구체적인 매핑으로 라우팅된다.
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<QuestionSummaryResponse> createMultipart(
            @RequestPart("meta") @Valid QuestionCreateRequest req,
            @RequestPart(value = "files", required = false) List<MultipartFile> files,
            JwtAuthenticationToken auth) {
        String userId = AuthContext.requireUserId(auth);
        InterviewSession s = questionService.create(req, files, userId, AuthContext.isAdmin(auth));
        return ResponseEntity.created(URI.create("/api/questions/" + s.getId()))
                .body(QuestionSummaryResponse.of(s));
    }

    @GetMapping
    public List<QuestionSummaryResponse> list(@RequestParam(defaultValue = "false") boolean all,
                                              JwtAuthenticationToken auth) {
        return questionService.list(AuthContext.requireUserId(auth), AuthContext.isAdmin(auth), all);
    }

    /** 새 질문에 붙일 수 있는 배포 작업 - 보는 사람 기준. 리터럴 경로라 /{id}보다 먼저 잡힌다. */
    @GetMapping("/deploy-tasks")
    public DeployTaskListResponse deployTasks(@RequestParam(required = false) Long repoCatalogId, JwtAuthenticationToken auth) {
        if (deployTaskService == null) return new DeployTaskListResponse(false, List.of());
        return deployTaskService.list(repoCatalogId, AuthContext.requireUserId(auth), AuthContext.isAdmin(auth));
    }

    /** 대화 화면용 - 질문 상세와 같은 볼 권한(403·404), 목록은 세션 요청자 기준. */
    @GetMapping("/{id}/deploy-tasks")
    public DeployTaskListResponse sessionDeployTasks(@PathVariable Long id, JwtAuthenticationToken auth) {
        if (deployTaskService == null) return new DeployTaskListResponse(false, List.of());
        return deployTaskService.listForSession(id, AuthContext.requireUserId(auth), AuthContext.isAdmin(auth));
    }

    @GetMapping("/{id}")
    public InterviewResponse get(@PathVariable Long id, JwtAuthenticationToken auth) {
        return withSuggestions(questionService.get(id, AuthContext.requireUserId(auth), AuthContext.isAdmin(auth)));
    }

    @GetMapping(value = "/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable Long id, JwtAuthenticationToken auth) {
        questionService.requireViewable(id, AuthContext.requireUserId(auth), AuthContext.isAdmin(auth));
        return interviewStream.subscribe(id);
    }

    /**
     * 추가 질문 — 바디 {answer, replyToSeq}는 AnswerRequest와 동일(프론트 InterviewPanel 재사용) +
     * 선택 {model, effort, mcpCatalogIds, dbConnectionIds, refRepos}(대화 중 변경 → 다음 턴부터 적용). 응답의
     * model/effort/mcpCatalogIds/refRepos는 갱신된 세션 값. MCP·DB·참조 repo가 실제로 바뀌면 status 다음에 note 이벤트를
     * 밀어 프론트가 즉시 표시한다.
     */
    @PostMapping("/{id}/ask")
    public InterviewResponse ask(@PathVariable Long id, @RequestBody @Valid QuestionAskRequest req,
                                 JwtAuthenticationToken auth) {
        return doAsk(id, req, null, auth);
    }

    /** 첨부 포함 추가 질문 (스펙 2026-09-13 §5.1) — meta JSON 파트 + files 파트. */
    @PostMapping(value = "/{id}/ask", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public InterviewResponse askMultipart(@PathVariable Long id,
                                          @RequestPart("meta") @Valid QuestionAskRequest req,
                                          @RequestPart(value = "files", required = false) List<MultipartFile> files,
                                          JwtAuthenticationToken auth) {
        return doAsk(id, req, files, auth);
    }

    private InterviewResponse doAsk(Long id, QuestionAskRequest req, List<MultipartFile> files,
                                    JwtAuthenticationToken auth) {
        String userId = AuthContext.requireUserId(auth);
        boolean isAdmin = AuthContext.isAdmin(auth);
        QuestionService.AskResult result = questionService.ask(id, userId, isAdmin, req, files);
        interviewStream.pushStatus(id, InterviewStatus.QUEUED);
        InterviewTurn note = result.mcpNote();
        if (note != null) interviewStream.pushNote(id, note.getSeq(), note.getContent());
        InterviewTurn dbNote = result.dbNote();
        if (dbNote != null) interviewStream.pushNote(id, dbNote.getSeq(), dbNote.getContent());
        InterviewTurn refNote = result.refNote();
        if (refNote != null) interviewStream.pushNote(id, refNote.getSeq(), refNote.getContent());
        InterviewTurn deployNote = result.deployNote();
        if (deployNote != null) interviewStream.pushNote(id, deployNote.getSeq(), deployNote.getContent());
        pushChangedSuggestions(id, result.changedSuggestionIds());
        return withSuggestions(questionService.get(id, userId, isAdmin));
    }

    /** ask 커밋 뒤 상태가 바뀐 제안을 화면에 민다. 실패해도 ask 응답은 그대로 나간다(다음 스냅샷이 바로잡는다). */
    private void pushChangedSuggestions(Long id, List<Long> ids) {
        if (ids == null || ids.isEmpty()) return;
        try {
            for (SuggestionView v : suggestService.viewsOf(id, ids)) interviewStream.pushSuggestion(id, v);
        } catch (RuntimeException e) {
            log.warn("질문 제안 밀기 실패 session={}: {}", id, e.getClass().getSimpleName());
        }
    }

    /**
     * 제안 닫기(스펙 2026-11-22 §6.3). 닫기가 커밋된 뒤에 뷰를 읽는다 - 뷰를 읽다 실패하면 그대로 올려 보낸다(이미 저장됐고 화면은 다음
     * 스냅샷에서 알게 된다). 민 이벤트가 실패한 것은 응답에 영향이 없다.
     */
    @PostMapping("/{id}/suggestions/{suggestionId}/dismiss")
    public SuggestionView dismissSuggestion(@PathVariable Long id, @PathVariable Long suggestionId,
                                            JwtAuthenticationToken auth) {
        long done = questionService.dismissSuggestion(id, suggestionId, AuthContext.requireUserId(auth), AuthContext.isAdmin(auth));
        SuggestionView view = suggestService.viewsOf(id, List.of(done)).stream().findFirst()
                .orElseThrow(() -> new TaskException(HttpStatus.NOT_FOUND, "제안을 찾을 수 없습니다"));
        try {
            interviewStream.pushSuggestion(id, view);
        } catch (RuntimeException e) {
            log.warn("질문 제안 밀기 실패 session={}: {}", id, e.getClass().getSimpleName());
        }
        return view;
    }

    @PostMapping("/{id}/close")
    public InterviewResponse close(@PathVariable Long id, JwtAuthenticationToken auth) {
        String userId = AuthContext.requireUserId(auth);
        boolean isAdmin = AuthContext.isAdmin(auth);
        questionService.close(id, userId, isAdmin);
        interviewStream.pushStatus(id, InterviewStatus.CANCELLED);
        interviewStream.finish(id); // terminal → done 이벤트
        return withSuggestions(questionService.get(id, userId, isAdmin));
    }

    /**
     * 첨부 다운로드 (스펙 2026-09-13 §2). ACL = requireViewable(kind 404 → 소유자/관리자 403) —
     * TaskController.downloadAttachment 패턴. 한글 파일명은 RFC 5987 filename*으로.
     * 메타 행은 있는데 파일이 없으면 QuestionService.requireAttachmentFile이 가른다 — 종료된 질문이면 410
     * (AttachmentCleanupJob이 보존 기간 뒤 지움, 행은 감사용으로 남김), 진행 중이면 404(정리 대상이 아니므로 실제 유실).
     */
    @GetMapping("/{id}/attachments/{attId}")
    public ResponseEntity<Resource> downloadAttachment(@PathVariable Long id,
                                                       @PathVariable Long attId,
                                                       JwtAuthenticationToken auth) {
        questionService.requireViewable(id, AuthContext.requireUserId(auth), AuthContext.isAdmin(auth));
        QuestionAttachment att = questionService.getAttachment(id, attId);
        Path file = questionService.requireAttachmentFile(att);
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
