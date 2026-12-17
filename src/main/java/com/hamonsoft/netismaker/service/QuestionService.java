package com.hamonsoft.netismaker.service;

import com.hamonsoft.netismaker.service.suggest.QuestionSuggestService;
import com.hamonsoft.netismaker.dto.DbConnectionDto;
import com.hamonsoft.netismaker.dto.InterviewResponse;
import com.hamonsoft.netismaker.dto.QuestionAskRequest;
import com.hamonsoft.netismaker.dto.QuestionCreateRequest;
import com.hamonsoft.netismaker.dto.QuestionSummaryResponse;
import com.hamonsoft.netismaker.dto.RefRepoInput;
import com.hamonsoft.netismaker.entity.InterviewKind;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.InterviewTurn;
import com.hamonsoft.netismaker.entity.AttachmentRendition;
import com.hamonsoft.netismaker.entity.QuestionAttachment;
import com.hamonsoft.netismaker.entity.RenderStatus;
import com.hamonsoft.netismaker.entity.RefRepo;
import com.hamonsoft.netismaker.entity.TaskMcpSpec;
import com.hamonsoft.netismaker.repository.InterviewSessionRepository;
import com.hamonsoft.netismaker.repository.InterviewTurnRepository;
import com.hamonsoft.netismaker.repository.QuestionAttachmentRepository;
import org.springframework.beans.factory.annotation.Value;
import com.hamonsoft.netismaker.service.render.AttachmentRenderRequested;
import com.hamonsoft.netismaker.service.render.RenderTargetPolicy;
import com.hamonsoft.netismaker.service.route.QuestionRouteService;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 질문 세션(Q&A) — 스펙 docs/superpowers/specs/2026-08-30-question-sessions-design.md.
 * 상태 전이는 전부 InterviewService에 위임하고, 여기서는 (1) kind=QUESTION 교차 가드(404),
 * (2) 등록 시 남용 가드(429)와 모델/MCP 스냅샷, (3) 문답 턴 상한(400), (4) 대화 중 모델·effort 변경,
 * (5) 대화 중 MCP 변경 + 메시지 단위 첨부(스펙 2026-09-13)만 담당한다.
 * 등록 즉시 QUEUED — 승인 게이트 없음. taskId는 항상 null(만료/취소의 Task 부수효과는 mirrorTask가 no-op).
 */
@Service
@Profile("api")
public class QuestionService {

    /** 자동 생성 제목 최대 길이(초과 시 절단 + '…'). 스펙 2026-09-05 §2. */
    static final int DERIVED_TITLE_MAX = 60;

    private final InterviewService interviewService;
    private final InterviewSessionRepository sessionRepo;
    private final InterviewTurnRepository turnRepo;
    private final RepoCatalogService repoCatalogService;
    private final McpCatalogService mcpCatalogService;
    private final AttachmentStorage attachmentStorage;
    private final TikaExtractionService tika;
    private final QuestionAttachmentRepository attachmentRepo;
    private final DbConnectionService dbConnectionService;
    private final RenderTargetPolicy renderPolicy;
    private final ApplicationEventPublisher events;
    private final QuestionRouteService routeService;
    private final int maxActivePerUser;
    private final int maxQaTurns;

    public QuestionService(InterviewService interviewService,
                           InterviewSessionRepository sessionRepo,
                           InterviewTurnRepository turnRepo,
                           RepoCatalogService repoCatalogService,
                           McpCatalogService mcpCatalogService,
                           AttachmentStorage attachmentStorage,
                           TikaExtractionService tika,
                           QuestionAttachmentRepository attachmentRepo,
                           DbConnectionService dbConnectionService,
                           RenderTargetPolicy renderPolicy,
                           ApplicationEventPublisher events,
                           QuestionRouteService routeService,
                           @Value("${app.question.max-active-per-user:3}") int maxActivePerUser,
                           @Value("${app.question.max-qa-turns:10}") int maxQaTurns) {
        this.interviewService = interviewService;
        this.sessionRepo = sessionRepo;
        this.turnRepo = turnRepo;
        this.repoCatalogService = repoCatalogService;
        this.mcpCatalogService = mcpCatalogService;
        this.attachmentStorage = attachmentStorage;
        this.tika = tika;
        this.attachmentRepo = attachmentRepo;
        this.dbConnectionService = dbConnectionService;
        this.renderPolicy = renderPolicy;
        this.events = events;
        this.routeService = routeService;
        this.maxActivePerUser = maxActivePerUser;
        this.maxQaTurns = maxQaTurns;
    }

    /**
     * ask 결과 (스펙 2026-09-13 §5.2, 2026-10-02 §5.3, 2026-10-22 §4.2). mcpNote/dbNote/refNote/deployNote = MCP·DB·참조 repo·배포 작업
     * 선택이 실제로 바뀌었을 때의 system note 턴, 아니면 null.
     */
    public record AskResult(InterviewSession session, InterviewTurn mcpNote, InterviewTurn dbNote, InterviewTurn refNote,
                            List<Long> changedSuggestionIds, InterviewTurn deployNote) {
        public AskResult {
            if (changedSuggestionIds == null) changedSuggestionIds = List.of();
        }

        public AskResult(InterviewSession session, InterviewTurn mcpNote, InterviewTurn dbNote, InterviewTurn refNote,
                         List<Long> changedSuggestionIds) {
            this(session, mcpNote, dbNote, refNote, changedSuggestionIds, null);
        }

        public AskResult(InterviewSession session, InterviewTurn mcpNote, InterviewTurn dbNote, InterviewTurn refNote) {
            this(session, mcpNote, dbNote, refNote, List.of(), null);
        }

        public AskResult(InterviewSession session, InterviewTurn mcpNote) {
            this(session, mcpNote, null, null, List.of(), null);
        }

        public AskResult(InterviewSession session, InterviewTurn mcpNote, InterviewTurn dbNote) {
            this(session, mcpNote, dbNote, null, List.of(), null);
        }
    }

    @Transactional
    public InterviewSession create(QuestionCreateRequest req, String requesterId) {
        return createInternal(req, requesterId, false);
    }

    private InterviewSession createInternal(QuestionCreateRequest req, String requesterId, boolean requesterIsAdmin) {
        long active = sessionRepo.countActiveQuestionsByRequester(requesterId);
        if (active >= maxActivePerUser) {
            throw TaskException.tooManyRequests(
                    "동시에 진행할 수 있는 질문 세션 한도(" + maxActivePerUser + ")를 초과했습니다");
        }
        RepoCatalogService.ResolvedRepo repo = repoCatalogService.resolveForRegistration(req.repoCatalogId());
        List<TaskMcpSpec> extras = mcpCatalogService.resolveExtras(req.mcpCatalogIds());
        String model = ModelEffortPolicy.resolveModel(req.model());
        String effort = ModelEffortPolicy.resolveEffort(req.effort());
        ModelEffortPolicy.validate(model, effort);   // 검증이 먼저 — 실패 시 세션이 생기면 안 된다
        // DB 선택 검증도 세션 생성 전에 (스펙 2026-10-02 §5.3) — 기준은 등록자(=세션 소유자)와 선택 레포
        List<Long> dbIds = dbConnectionService.validateSelection(repo.catalogId(), requesterId, req.dbConnectionIds());
        // 배포 작업 선택 검증도 같은 자리에서 — 등록자 기준(관리자는 남의 작업도). 실패하면 세션은 만들어지지 않는다
        List<Long> deployIds = validateDeploySelection(repo.catalogId(), requesterId, requesterIsAdmin, req.deployTaskIds());
        // 참조 repo 검증·스냅샷도 세션 생성 전에 (스펙 2026-10-22 §4.1) — 대상 카탈로그 id 기준으로 상한·대상과 같음·중복을
        // 거르고 항목마다 카탈로그를 확인한다. 하나라도 거절되면 400이고 세션은 만들어지지 않는다.
        List<RefRepo> refs = repoCatalogService.resolveReferences(repo.catalogId(), req.refRepos());

        InterviewSession s = InterviewSession.createQuestion(repo.ownerRepo(), req.githubBranch(),
                deriveTitle(req.title(), req.question()), req.question(), requesterId, extras, model, effort);
        s.setGitUrl(repo.gitUrl());
        s.setRepoAlias(repo.alias());
        s.setRepoCatalogId(repo.catalogId());
        // 선택 id 스냅샷 — 프론트 픽커 시딩 + applyMcpChange 집합 비교 (스펙 2026-09-13 §4)
        s.setMcpCatalogIds(req.mcpCatalogIds() == null ? new ArrayList<>() : new ArrayList<>(req.mcpCatalogIds()));
        s.setDbConnectionIds(dbIds);
        s.setRefRepos(new ArrayList<>(refs));   // resolveReferences는 불변 리스트를 돌려준다
        s.setDeployTaskIds(new ArrayList<>(deployIds));
        s.setOwnerIsAdmin(requesterIsAdmin);   // 등록 때 박제 — 배포 작업 목록·ask 검증이 보는 사람이 아니라 이 값을 쓴다
        InterviewSession saved = sessionRepo.save(s);
        // 추천 기록 연결 — 없는·남의·이미 선택된 routeId는 조용히 무시되고 linkChoice 안의 예외는 잡힌다. 다만 등록 트랜잭션 안에서
        // 도므로 진짜 DB 장애는(어차피 등록도 실패할) 예외다
        routeService.linkChoice(req.routeId(), requesterId, repo.catalogId(), saved.getId());
        return saved;
    }

    /**
     * 파일 첨부 등록 (스펙 2026-09-13 §5.2). 검증 → 기존 create(같은 tx) → 등록분 첨부(turn_seq null) 쓰기.
     * 파일 쓰기는 마지막 — 모델/MCP 검증 400이 고아 파일을 남기지 않는다. 실패 시 tx 롤백 + 쓴 파일 정리.
     */
    @Transactional
    public InterviewSession create(QuestionCreateRequest req, List<MultipartFile> files, String requesterId) {
        return create(req, files, requesterId, false);
    }

    /** 컨트롤러 진입점 — requesterIsAdmin은 등록자의 관리자 여부(세션에 박제). */
    @Transactional
    public InterviewSession create(QuestionCreateRequest req, List<MultipartFile> files, String requesterId,
                                   boolean requesterIsAdmin) {
        List<MultipartFile> attached = files == null ? List.of() : files;
        attachmentStorage.validate(attached);
        InterviewSession s = createInternal(req, requesterId, requesterIsAdmin);   // 내부 호출 — 이미 @Transactional 안이라 같은 tx
        writeAttachments(s.getId(), null, attached, requesterId);
        return s;
    }

    /** 본인 목록. 관리자는 all=true일 때만 전체 (스펙 §5). */
    @Transactional(readOnly = true)
    public List<QuestionSummaryResponse> list(String viewerId, boolean isAdmin, boolean all) {
        List<InterviewSession> rows = (isAdmin && all)
                ? sessionRepo.findByKindOrderByCreatedAtDesc(InterviewKind.QUESTION)
                : sessionRepo.findByKindAndRequesterIdOrderByCreatedAtDesc(InterviewKind.QUESTION, viewerId);
        return rows.stream().map(QuestionSummaryResponse::of).toList();
    }

    /** 대화 중 제안 처리(받기·정리)용 (스펙 2026-11-22 §6.3, ask에서 쓴다). 생성자를 바꾸지 않으려고 setter 주입 - 없는 구성(단위 시험)에서는 건너뛴다. 화면용 조회는 여기서 하지 않는다(컨트롤러가 트랜잭션 밖에서 붙인다). */
    private QuestionSuggestService suggestService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setQuestionSuggestService(QuestionSuggestService suggestService) {
        this.suggestService = suggestService;
    }

    /** 배포 작업 도구 (질문 세션 배포 작업). 생성자를 바꾸지 않으려고 setter 주입 - 없는 구성(단위 시험)은 "기능 꺼짐"처럼 동작한다. */
    private QuestionDeployTaskService deployTaskService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setQuestionDeployTaskService(QuestionDeployTaskService deployTaskService) {
        this.deployTaskService = deployTaskService;
    }

    @Transactional(readOnly = true)
    public InterviewResponse get(Long id, String viewerId, boolean isAdmin) {
        interviewService.requireKind(id, InterviewKind.QUESTION);
        InterviewResponse r = interviewService.getResponse(id, viewerId, isAdmin);
        InterviewResponse out = r.withDbConnections(dbConnectionService.chipsFor(r.dbConnectionIds()));
        // 배포 작업을 붙이지 않은 질문은 칩 조회를 건너뛴다(응답은 예전과 같다)
        if (deployTaskService != null && !r.deployTaskIds().isEmpty()) {
            out = out.withDeployTasks(deployTaskService.chipsFor(id));
        }
        return out;
    }

    /**
     * 제안 닫기(스펙 2026-11-22 §6.3). 볼 수 있는 사람(소유자·관리자)만 - kind 404 → 403. 이 메서드는 트랜잭션이 아니다:
     * 제안 서비스의 dismiss가 자기 트랜잭션으로 커밋되고, 화면용 뷰는 컨트롤러가 그 뒤에 만든다.
     */
    public long dismissSuggestion(Long id, Long suggestionId, String actorId, boolean isAdmin) {
        requireViewable(id, actorId, isAdmin);
        if (suggestService == null) throw new TaskException(HttpStatus.NOT_FOUND, "제안을 찾을 수 없습니다");
        return suggestService.dismiss(id, suggestionId, actorId);
    }

    /** SSE 구독·첨부 다운로드 전 ACL 검증 (kind 404 → 소유자/관리자 403). */
    @Transactional(readOnly = true)
    public void requireViewable(Long id, String viewerId, boolean isAdmin) {
        interviewService.requireKind(id, InterviewKind.QUESTION);
        interviewService.getForView(id, viewerId, isAdmin);
    }

    /** 첨부 없는 추가 질문 — 기존 호출처 호환(파일·MCP 변경 결과가 필요 없을 때). */
    @Transactional
    public InterviewSession ask(Long id, String actorId, boolean isAdmin, QuestionAskRequest req) {
        return ask(id, actorId, isAdmin, req, null).session();
    }

    /**
     * 추가 질문 = submitAnswer 재사용(재큐). 문답 상한(assistant 답변 수)은 여기서 400으로 우아하게 막는다 —
     * 러너의 maxTurns 가드(FAILED)는 방어선으로만 남긴다 (불변식: maxQaTurns < INTERVIEW_MAX_TURNS).
     *
     * model/effort가 오면(대화 중 변경, 스펙 2026-09-05 §2 개정) ACL·상태 가드를 통과한 세션에 검증 후 반영한다.
     * 같은 트랜잭션이므로 조합이 틀리면(400) 답변 턴·재큐까지 함께 롤백된다. 인터뷰 서비스는 claim마다
     * claim.model/effort로 SDK 옵션을 조립하므로(캐시 없음) 다음 턴부터 새 값으로 답한다 — CLI는 --resume 세션에서도
     * --model/--effort를 그대로 적용한다(2026-09-06 실측: sonnet 세션 resume + haiku → modelUsage=haiku).
     *
     * 순서(스펙 2026-09-13 §5.2): kind 가드 → 문답 상한 → validate(files) → submitAnswer → applyModelChange
     * → applyMcpChange → applyDbChange → applyRefChange(스펙 2026-10-22 §4.2) → applyDeployChange → (새 턴이 생겼을 때만) writeAttachments.
     * 파일 쓰기가 <b>마지막</b>이라 400 경로는 고아 파일을 남기지 않고, 중복 제출(turnSeq null)이면 첨부는 텍스트와
     * 마찬가지로 조용히 버려진다.
     */
    @Transactional
    public AskResult ask(Long id, String actorId, boolean isAdmin, QuestionAskRequest req,
                         List<MultipartFile> files) {
        interviewService.requireKind(id, InterviewKind.QUESTION);
        long answered = turnRepo.countBySessionIdAndRole(id, "assistant");
        if (answered >= maxQaTurns) {
            throw new TaskException(HttpStatus.BAD_REQUEST,
                    "최대 문답 수(" + maxQaTurns + ")에 도달했습니다 — 새 질문 세션을 열어주세요");
        }
        List<MultipartFile> attached = files == null ? List.of() : files;
        attachmentStorage.validate(attached);
        InterviewService.AnswerOutcome outcome =
                interviewService.submitAnswer(id, actorId, isAdmin, req.toAnswerRequest());
        InterviewSession s = outcome.session();
        applyModelChange(s, req.model(), req.effort());
        InterviewTurn note = applyMcpChange(s, req.mcpCatalogIds());
        InterviewTurn dbNote = applyDbChange(s, req.dbConnectionIds());
        InterviewTurn refNote = applyRefChange(s, req.refRepos());
        InterviewTurn deployNote = applyDeployChange(s, req.deployTaskIds());
        // 새 턴이 생겼을 때만 제안을 정리한다 - 중복 제출(turnSeq null)은 아무것도 바꾸지 않는다. 같은 트랜잭션이라 위 변경이 400이면 같이 롤백되고,
        // 받아들임은 ask의 일부라 실패하면 ask도 실패한다(일부러 try/catch 없음). 제안 서비스가 없는 구성(단위 시험)은 건너뛴다.
        List<Long> changedSuggestions = List.of();
        if (outcome.turnSeq() != null && suggestService != null) {
            changedSuggestions = suggestService.onAsk(id, req.acceptSuggestionIds(), actorId);
        }
        if (outcome.turnSeq() != null) {
            writeAttachments(id, outcome.turnSeq(), attached, actorId);
        }
        return new AskResult(s, note, dbNote, refNote, changedSuggestions, deployNote);
    }

    /**
     * blank = 현재 값 유지(등록 시의 resolve*와 달리 기본값으로 되돌리지 않는다).
     * 한쪽만 바뀌어도 model×effort 조합은 항상 함께 검증한다 (예: effort=max 세션을 Haiku로만 바꾸면 400).
     * 단, 결과가 현재 값과 같으면 no-op(검증 생략) — 프론트가 픽커 값을 매 질문에 동봉하므로, 목록에서 빠진
     * 박제 모델(fable-5 등) 세션도 값을 바꾸지 않는 한 그대로 이어간다(ModelEffortPolicy 주석의 "박제 값은 검증을 타지 않는다").
     */
    private static void applyModelChange(InterviewSession s, String model, String effort) {
        boolean hasModel = model != null && !model.isBlank();
        boolean hasEffort = effort != null && !effort.isBlank();
        if (!hasModel && !hasEffort) return;
        String nextModel = hasModel ? model : s.getModel();
        String nextEffort = hasEffort ? effort : s.getEffort();
        if (nextModel.equals(s.getModel()) && nextEffort.equals(s.getEffort())) return;
        ModelEffortPolicy.validate(nextModel, nextEffort);
        s.setModel(nextModel);
        s.setEffort(nextEffort);
    }

    /**
     * 대화 중 MCP 변경 (스펙 2026-09-13 §5.2). ids == null → 유지. 현재 선택과 집합이 같으면(순서 무관)
     * <b>검증 없이</b> 무시 — 사후 비활성화된 카탈로그 항목이 무관한 다음 질문을 400으로 막지 않게
     * (applyModelChange의 박제 보호와 같은 취지). 다르면 resolveExtras(400) → mcps_extra + mcp_catalog_ids 갱신
     * → system note 턴. 다음 claim이 mcpsExtra를 새로 복사하므로 러너 변경 없이 반영된다.
     * @return 노트 턴(변경 시) 또는 null
     */
    private InterviewTurn applyMcpChange(InterviewSession s, List<Long> ids) {
        if (ids == null) return null;
        if (idSet(ids).equals(idSet(s.getMcpCatalogIds()))) return null;
        List<TaskMcpSpec> extras = mcpCatalogService.resolveExtras(ids);
        s.setMcpsExtra(new ArrayList<>(extras));
        s.setMcpCatalogIds(new ArrayList<>(ids));
        String note = extras.isEmpty()
                ? "MCP 도구 변경: 없음(전부 해제)"
                : "MCP 도구 변경: " + extras.stream().map(TaskMcpSpec::name).collect(Collectors.joining(", "));
        return interviewService.appendSystemNote(s.getId(), note);
    }

    /**
     * 대화 중 DB 연결 변경 (스펙 2026-10-02 §5.3) — applyMcpChange와 같은 규칙. ids == null → 유지, 같은 집합 → 검증 없는
     * no-op(사후 비활성화된 항목이 무관한 질문을 막지 않게), 다르면 <b>새로 추가되는 id만</b> 세션 소유자 기준으로 검증(400)한다.
     * 이미 세션에 있던 id는 사후 비활성·삭제·남의 것이어도 유지·해제할 수 있다 — claim이 쓸 수 없는 항목을 알아서 건너뛰고
     * notice를 붙이므로, 검증하면 사용자가 보이지 않는 stale id 때문에 선택을 영영 고치지 못한다. 상한(3)은 결과 집합 기준.
     * 갱신 후 system note. 다음 claim이 현재 행을 다시 조회하므로 러너는 턴마다 새 목록으로 조립한다.
     * "전부 해제" 문구는 칩이 아니라 결과 id 목록이 비었는지로 정한다(칩은 다른 이유로도 비어 보일 수 있다).
     */
    private InterviewTurn applyDbChange(InterviewSession s, List<Long> ids) {
        if (ids == null) return null;
        Set<Long> current = idSet(s.getDbConnectionIds());
        if (idSet(ids).equals(current)) return null;
        List<Long> next = ids.stream().filter(Objects::nonNull).map(Number::longValue).distinct().toList();
        if (next.size() > DbConnectionService.MAX_SELECTION) {
            throw new TaskException(HttpStatus.BAD_REQUEST,
                    "DB 연결은 최대 " + DbConnectionService.MAX_SELECTION + "개까지 선택할 수 있습니다");
        }
        List<Long> added = next.stream().filter(id -> !current.contains(id)).toList();
        if (!added.isEmpty()) {
            dbConnectionService.validateSelection(s.getRepoCatalogId(), s.getRequesterId(), added);
        }
        List<Long> validated = new ArrayList<>(next);
        s.setDbConnectionIds(validated);
        String note = validated.isEmpty()
                ? "DB 연결 변경: 없음(전부 해제)"
                : "DB 연결 변경: " + dbConnectionService.chipsFor(validated).stream()
                        .map(DbConnectionDto.Chip::name).collect(Collectors.joining(", "));
        return interviewService.appendSystemNote(s.getId(), note);
    }

    /**
     * 대화 중 참조 repo 변경 (스펙 2026-10-22 §4.2) — applyMcpChange·applyDbChange와 같은 규칙. inputs == null → 유지,
     * 같은 집합 → 검증 없는 no-op, 다르면 새로 들어오는 짝만 검증(400). 짝 맞춤·검증·문구는 {@link RefRepoChanges#diff}
     * (작업 승인·인터뷰 답변과 공용). 유지되는 짝은 기존 원소(sha·fetchedAt·error 포함)를 그대로 둔다 — 대화 끝까지 처음
     * 받은 커밋 기준(스펙 §3.2). 결과 목록은 입력 순서를 따른다.
     * 갱신 후 system note(추가 먼저, 해제 나중). 다음 claim이 현재 목록을 다시 읽으므로 러너는 턴마다 새 목록으로 받는다.
     * @return 노트 턴(변경 시) 또는 null
     */
    private InterviewTurn applyRefChange(InterviewSession s, List<RefRepoInput> inputs) {
        RefRepoChanges.Change change =
                RefRepoChanges.diff(s.getRepoCatalogId(), s.getRefRepos(), inputs, repoCatalogService);
        if (change == null) return null;
        s.setRefRepos(new ArrayList<>(change.next()));
        return interviewService.appendSystemNote(s.getId(), RefRepoChanges.systemNote(change));
    }

    /** 등록 때 배포 작업 선택 검증. 서비스가 없는 구성은 "기능 꺼짐"처럼 — 빈 선택만 통과한다. */
    private List<Long> validateDeploySelection(Long repoCatalogId, String requesterId, boolean admin, List<Long> ids) {
        if (deployTaskService != null) return deployTaskService.validateSelection(repoCatalogId, requesterId, admin, ids);
        if (ids == null || ids.isEmpty()) return new ArrayList<>();
        throw new TaskException(HttpStatus.BAD_REQUEST, "배포 작업 도구를 쓸 수 없습니다");
    }

    /**
     * 대화 중 배포 작업 변경 — applyDbChange와 같은 규칙. ids == null → 유지, 같은 집합 → 검증 없는 no-op, 다르면 <b>새로 추가되는
     * id만</b> 검증(400)한다. 검증 기준은 보는 사람이 아니라 세션 요청자와 등록 때 박제한 owner_is_admin이다(관리자가 남의 세션에서
     * 물어도 요청자가 못 보는 작업이 붙지 않는다). 이미 있던 id는 재배포·삭제 뒤에도 유지·해제할 수 있다. 상한(2)은 결과 집합 기준.
     * 갱신 후 system note. 다음 claim이 현재 행을 다시 읽으므로 다음 턴부터 적용된다.
     * @return 노트 턴(변경 시) 또는 null
     */
    private InterviewTurn applyDeployChange(InterviewSession s, List<Long> ids) {
        if (ids == null) return null;
        Set<Long> current = idSet(s.getDeployTaskIds());
        if (idSet(ids).equals(current)) return null;
        List<Long> next = ids.stream().filter(Objects::nonNull).map(Number::longValue).distinct().toList();
        if (next.size() > QuestionDeployTaskService.MAX_DEPLOY_TASKS) {
            throw new TaskException(HttpStatus.BAD_REQUEST,
                    "배포 작업은 최대 " + QuestionDeployTaskService.MAX_DEPLOY_TASKS + "개까지 선택할 수 있습니다");
        }
        List<Long> added = next.stream().filter(id -> !current.contains(id)).toList();
        if (!added.isEmpty()) {
            validateDeploySelection(s.getRepoCatalogId(), s.getRequesterId(), s.isOwnerIsAdmin(), added);
        }
        s.setDeployTaskIds(new ArrayList<>(next));
        String note = next.isEmpty()
                ? "배포 작업 변경: 없음(전부 해제)"
                : "배포 작업 변경: " + next.stream().map(id -> "#" + id).collect(Collectors.joining(", "));
        return interviewService.appendSystemNote(s.getId(), note);
    }

    /** jsonb 역직렬화 숫자 타입(Integer/Long)에 흔들리지 않는 집합 비교용. */
    private static Set<Long> idSet(List<? extends Number> ids) {
        Set<Long> out = new HashSet<>();
        if (ids == null) return out;
        for (Number n : ids) if (n != null) out.add(n.longValue());
        return out;
    }

    /**
     * 첨부 쓰기 (스펙 2026-09-13 §5.2): 순번 1..N → write → 오피스면 Tika 추출 → 성공 시 sidecar(.txt) → 메타 행.
     * RuntimeException 시 이미 쓴 파일(sidecar 포함) best-effort 삭제 후 rethrow(tx 롤백 → 메타 행 취소).
     * written.add가 write보다 먼저 — 실패한 파일의 부분 쓰기도 정리 대상(TaskService.create 패턴).
     */
    private void writeAttachments(Long sessionId, Integer turnSeq, List<MultipartFile> files, String uploadedBy) {
        if (files.isEmpty()) return;
        List<String> written = new ArrayList<>();
        try {
            int ordinal = 1;
            boolean pendingRender = false;
            for (MultipartFile f : files) {
                String name = f.getOriginalFilename();
                String rel = attachmentStorage.relativePathForQuestion(sessionId, turnSeq, ordinal, name);
                written.add(rel);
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
                attachmentRepo.save(QuestionAttachment.create(sessionId, turnSeq,
                        AttachmentStorage.sanitize(name), rel, f.getContentType(), f.getSize(),
                        extractedRel, uploadedBy, rendition));
                ordinal++;
            }
            // 렌더링 대기 첨부가 있으면 업로드당 한 번 깨운다(리스너는 커밋 뒤에 받는다)
            if (pendingRender) events.publishEvent(new AttachmentRenderRequested());
        } catch (RuntimeException e) {
            written.forEach(attachmentStorage::deleteQuietly);
            throw e;   // tx 롤백 → 답변 턴/재큐/메타 행 전부 취소
        }
    }

    /** 첨부 단건 — 세션 소속이 아니면 존재를 숨긴다(404). ACL은 컨트롤러의 requireViewable이 담당. */
    @Transactional(readOnly = true)
    public QuestionAttachment getAttachment(Long sessionId, Long attachmentId) {
        QuestionAttachment a = attachmentRepo.findById(attachmentId).orElseThrow(TaskException::notFound);
        if (!a.getSessionId().equals(sessionId)) throw TaskException.notFound();
        return a;
    }

    public Path resolveAttachmentPath(QuestionAttachment att) {
        return attachmentStorage.resolve(att.getStoredPath());
    }

    /**
     * 다운로드할 첨부 파일 경로. 메타 행은 있는데 파일이 없으면 —
     *  - 종료된 질문(AttachmentCleanupPlanner.QUESTION_CLOSED): 정리 잡이 보존 기간 뒤 지운 것 → 410 + 보존 기간 안내.
     *  - 그 밖(진행 중·답변 완료): 정리 잡은 이 디렉터리를 절대 지우지 않는다 → 실제 유실이므로 404.
     *    여기에 410 안내를 붙이면 디스크 장애·운영 실수가 '정상 정리'로 보인다.
     */
    @Transactional(readOnly = true)
    public Path requireAttachmentFile(QuestionAttachment att) {
        Path file = resolveAttachmentPath(att);
        if (Files.exists(file)) return file;
        boolean cleanedUp = sessionRepo.findById(att.getSessionId())
                .map(s -> AttachmentCleanupPlanner.QUESTION_CLOSED.contains(s.getStatus()))
                .orElse(false);
        if (cleanedUp) {
            throw new TaskException(HttpStatus.GONE,
                    "첨부 파일이 서버에 남아 있지 않습니다 — 종료된 질문의 첨부는 보존 기간이 지나면 정리됩니다");
        }
        throw new TaskException(HttpStatus.NOT_FOUND, "첨부 파일이 서버에 존재하지 않습니다");
    }

    /** 종료 = cancel 재사용 → CANCELLED (질문 문맥 라벨 "종료됨"). */
    @Transactional
    public InterviewSession close(Long id, String actorId, boolean isAdmin) {
        interviewService.requireKind(id, InterviewKind.QUESTION);
        return interviewService.cancel(id, actorId, isAdmin);
    }

    /**
     * 제목 미입력 시 질문 첫 줄에서 생성: strip → 첫 줄 → 연속 공백 1칸 → 60자 초과면 절단+'…'.
     * 명시 제목은 trim만 한다. question이 blank인 경우는 @NotBlank가 먼저 400으로 막는다.
     */
    static String deriveTitle(String title, String question) {
        if (title != null && !title.isBlank()) return title.trim();
        // 첫 "글자 있는" 줄 — 코드 펜스(```·~~~)와 기호만 있는 줄(#, ---)은 건너뛴다. 없으면 예전처럼 첫 줄.
        String firstLine = question.strip().lines()
                .filter(l -> !CODE_FENCE.matcher(l).lookingAt())
                .map(QuestionService::stripMarkdownMarkers)
                .filter(l -> l.codePoints().anyMatch(Character::isLetterOrDigit))
                .findFirst()
                .orElseGet(() -> question.strip().lines().findFirst().orElse(""))
                .replaceAll("\\s+", " ").trim();
        if (firstLine.codePointCount(0, firstLine.length()) <= DERIVED_TITLE_MAX) return firstLine;
        // 코드포인트 경계에서 자른다 — 이모지(서로게이트 쌍) 한가운데를 자르면 깨진 문자가 남는다
        return firstLine.substring(0, firstLine.offsetByCodePoints(0, DERIVED_TITLE_MAX)) + "…";
    }

    private static final Pattern CODE_FENCE = Pattern.compile("\\s*(```|~~~)");
    /** 줄 앞의 제목(#)·인용(>)·목록(- * + 1.) 기호 — 여러 겹(> > , > - )도 벗긴다. */
    private static final Pattern LEADING_MARKERS = Pattern.compile("^\\s*(?:(?:#{1,6}|>|[-*+]|\\d+[.)])(?:\\s+|$))+");

    private static String stripMarkdownMarkers(String line) {
        return LEADING_MARKERS.matcher(line).replaceFirst("").replace("`", "");
    }
}
