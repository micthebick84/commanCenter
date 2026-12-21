package com.hamonsoft.netismaker.controller;

import com.hamonsoft.netismaker.dbmcp.SessionDbMcpTokens;
import com.hamonsoft.netismaker.dto.InterviewClaimResponse;
import com.hamonsoft.netismaker.dto.InterviewMockupSummary;
import com.hamonsoft.netismaker.dto.InterviewStartupResponse;
import com.hamonsoft.netismaker.dto.SuggestionView;
import com.hamonsoft.netismaker.dto.WorkerActivityRequest;
import com.hamonsoft.netismaker.dto.WorkerPlanRequest;
import com.hamonsoft.netismaker.dto.WorkerQuestionRequest;
import com.hamonsoft.netismaker.entity.InterviewKind;
import com.hamonsoft.netismaker.entity.InterviewPlan;
import com.hamonsoft.netismaker.entity.InterviewStatus;
import com.hamonsoft.netismaker.entity.InterviewTurn;
import com.hamonsoft.netismaker.service.DbConnectionService;
import com.hamonsoft.netismaker.service.InterviewService;
import com.hamonsoft.netismaker.service.InterviewStreamService;
import com.hamonsoft.netismaker.service.QuestionDeployTaskService;
import com.hamonsoft.netismaker.service.TaskException;
import com.hamonsoft.netismaker.service.suggest.QuestionSuggestService;
import com.hamonsoft.netismaker.util.LoopbackAddresses;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 인터뷰 워커 API (X-Worker-API-Key 인증, WorkerController 미러).
 *
 *   POST /worker/interviews/claim?workerId=…   ─► QUEUED 세션 1건 claim (SKIP LOCKED) 또는 204
 *                                                  (claim이 work_dir 할당/반환 — Phase 1)
 *        &kinds=QUESTION&remoteReady=true          (여러 PC, 스펙 2026-12-18 §5.1 — 같은 PC는 상대 주소 루프백으로만 판정)
 *   POST /worker/interviews/startup?workerId=… ─► 재기동으로 중단된 RUNNING 세션을 QUEUED로 되돌림(턴당 2회, 소진 시 FAILED)
 *   POST /worker/interviews/{id}/question       ─► assistant turn 저장(+ 목업 묶기) + SSE question|design/mockup(목업마다)/status + AWAITING_INPUT
 *   POST /worker/interviews/{id}/plan           ─► interview_plan 저장(+ 목업 묶기) + SSE plan_ready(객체)/mockup(목업마다)/status + PLAN_READY
 *   POST /worker/interviews/{id}/activity?workerId=… ─► SSE activity fan-out (transient, DB 미접근)
 *   POST /worker/interviews/{id}/heartbeat?workerId=… ─► last_activity_at 갱신
 *   POST /worker/interviews/{id}/fail?workerId=…&reason=… ─► FAILED + SSE status/done
 */
@RestController
@RequestMapping("/worker/interviews")
@PreAuthorize("hasAuthority('ROLE_WORKER')")
@Profile("api")
public class InterviewWorkerController {

    private static final Logger log = LoggerFactory.getLogger(InterviewWorkerController.class);

    private final InterviewService interviewService;
    private final InterviewStreamService interviewStream;
    private final DbConnectionService dbConnectionService;
    private final QuestionSuggestService suggestService;
    private QuestionDeployTaskService deployTaskService;
    private SessionDbMcpTokens sessionDbMcpTokens;

    /** remoteReady 없이 루프백이 아닌 곳에서 claim한 워커 id — 경고를 워커마다 한 번만 남긴다. */
    private final Set<String> remoteNotReadyWarned = ConcurrentHashMap.newKeySet();

    public InterviewWorkerController(InterviewService interviewService, InterviewStreamService interviewStream,
                                     DbConnectionService dbConnectionService, QuestionSuggestService suggestService) {
        this.suggestService = suggestService;
        this.interviewService = interviewService;
        this.interviewStream = interviewStream;
        this.dbConnectionService = dbConnectionService;
    }

    /** 시험이 쓰는 4-인자 생성자를 건드리지 않으려 세터로 받는다. 없으면(null) claim에 배포 작업을 싣지 않는다. */
    @Autowired(required = false)
    public void setQuestionDeployTaskService(QuestionDeployTaskService deployTaskService) {
        this.deployTaskService = deployTaskService;
    }

    /** 원격 claim의 세션 단위 DB 토큰 발급기 — 세터로 받는다(4-인자 생성자 유지). 없으면(null) 원격 claim에 DB 도구를 싣지 않는다. */
    @Autowired(required = false)
    public void setSessionDbMcpTokens(SessionDbMcpTokens sessionDbMcpTokens) {
        this.sessionDbMcpTokens = sessionDbMcpTokens;
    }

    /**
     * 여러 PC(스펙 2026-12-18 §5.1~§5.3): 같은 PC인지는 TCP 상대 주소가 루프백인지로만 정한다(인터뷰 서비스가 알리는 값을 믿지 않는다 —
     * 원격 설정 한 줄이 빠져도 평문 DB 비밀번호가 나가지 않게). kinds = 받을 세션 종류(쉼표 구분, 대소문자 무시, 없거나 비면 전부,
     * 모르는 이름은 400). 루프백이 아닌 claim은 remoteReady=true일 때만 세션을 받고(아니면 204 + 워커별 경고 한 번), 평문 DB 접속정보를 싣지 않는다.
     * 파라미터 없는 루프백 claim은 예전과 같다.
     */
    @PostMapping("/claim")
    public ResponseEntity<InterviewClaimResponse> claim(@RequestParam String workerId,
                                                        @RequestParam(required = false) String kinds,
                                                        @RequestParam(required = false) Boolean remoteReady,
                                                        HttpServletRequest request) {
        Set<InterviewKind> kindSet = parseKinds(kinds);
        boolean sameHost = LoopbackAddresses.isLoopback(request.getRemoteAddr());
        if (!sameHost && !Boolean.TRUE.equals(remoteReady)) {
            if (remoteNotReadyWarned.add(workerId)) {
                log.warn("루프백이 아닌 곳의 인터뷰 claim을 받지 않습니다(remoteReady 없음 — 원격 준비가 안 된 인터뷰 서비스): worker={}",
                        workerId);
            }
            return ResponseEntity.noContent().build();
        }
        Optional<InterviewClaimResponse> claimed = interviewService.claim(workerId, kindSet, sameHost)
                .map(c -> sameHost ? withDb(c) : withRemoteDb(c)) // 다른 PC에는 평문 접속정보 대신 세션 단위 읽기 전용 토큰을 싣는다
                .map(this::withSuggest).map(this::withDeploy);
        claimed.ifPresent(this::pushTakeoverNote);
        return claimed.map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }

    /** kinds를 쉼표로 나눠 세션 종류 이름으로 읽는다(대소문자 무시). null·빈 값이면 전부, 모르는 이름이면 400 (WorkerController.parseKinds와 같은 규칙). */
    static Set<InterviewKind> parseKinds(String kinds) {
        Set<InterviewKind> out = EnumSet.noneOf(InterviewKind.class);
        if (kinds != null) {
            for (String token : kinds.split(",")) {
                String name = token.trim().toUpperCase(Locale.ROOT);
                if (name.isEmpty()) continue;
                try {
                    out.add(InterviewKind.valueOf(name));
                } catch (IllegalArgumentException e) {
                    throw new TaskException(HttpStatus.BAD_REQUEST, "모르는 세션 종류: " + token.trim());
                }
            }
        }
        return out.isEmpty() ? EnumSet.allOf(InterviewKind.class) : out;
    }

    /**
     * 이번 claim이 이어받기 안내 턴을 새로 남겼으면(takeoverNoteSeq) 그 턴을 화면에 민다 (스펙 2026-12-18 §5.3).
     * takeover는 재큐 뒤 claim에도 참으로 남으므로 그것으로 정하지 않는다 — 안내는 한 번만. 마지막 note 턴으로 찾지도 않는다
     * (재기동 재큐가 다른 안내를 뒤에 붙인다). claim 트랜잭션은 이미 커밋됐으므로 실패해도 응답을 깨지 않는다(withDb와 같은 이유).
     */
    private void pushTakeoverNote(InterviewClaimResponse c) {
        if (c.takeoverNoteSeq() == null) return;
        try {
            interviewStream.pushNote(c.sessionId(), c.takeoverNoteSeq(), InterviewService.TAKEOVER_NOTE);
        } catch (RuntimeException e) {
            log.warn("이어받기 안내 push 실패 session={}: {}", c.sessionId(), e.getClass().getSimpleName());
        }
    }

    /**
     * 질문·인터뷰 세션이면 DB 접속정보를 복호화해 싣는다 (스펙 2026-10-02 §5.4, 2026-10-14 §5). claim 트랜잭션은 이미 커밋됐으므로
     * 여기서 실패해도 응답을 깨지 않는다 — 500이면 세션이 RUNNING에 묶여 stale 회수까지 멈춘다.
     * ⚠️ 이 응답 본문(평문 비밀번호 포함)을 로그로 남기지 말 것.
     */
    private InterviewClaimResponse withDb(InterviewClaimResponse c) {
        if (c.dbConnectionIds().isEmpty()) return c;
        try {
            DbConnectionService.ClaimDb db = dbConnectionService.resolveForClaim(c.dbConnectionIds());
            return c.withDb(db.refs(), db.notices());
        } catch (RuntimeException e) {
            log.warn("claim DB 접속정보 조회 실패 session={}: {}", c.sessionId(), e.getClass().getSimpleName());
            String notice = "QUESTION".equals(c.kind())
                    ? "DB 접속정보를 불러오지 못해 DB 도구 없이 답합니다"
                    : "DB 접속정보를 불러오지 못해 DB 도구 없이 진행합니다";
            // DB 도구가 없는 인터뷰에 "구현 때 이 연결에 쓰인다"고 알리면 읽을 수도 없는 연결 이야기가 된다 — 쓰기 목록도 비운다 (스펙 2026-11-03 §5.1)
            return c.withDb(List.of(), List.of(notice)).withWritableDbConnections(List.of());
        }
    }

    /**
     * 다른 PC(루프백 아님)의 claim — 평문 접속정보 대신 세션 단위 읽기 전용 토큰과 연결 목록(이름·종류만)을 싣는다 (스펙 2026-12-18 §5.7).
     * 세션이 연결을 골랐고 쓸 수 있는 ref가 하나 이상일 때만 토큰을 발급한다. 원격 DB 경로는 읽기 전용이라 쓰기 연결 목록은 늘 비운다.
     * withDb와 같은 원칙 — claim 트랜잭션은 이미 커밋됐으므로 실패해도 응답을 깨지 않고 DB 도구 없이 안내만 싣는다.
     * ⚠️ 토큰·접속정보를 로그로 남기지 말 것(예외 종류만).
     */
    private InterviewClaimResponse withRemoteDb(InterviewClaimResponse c) {
        InterviewClaimResponse base = c.withWritableDbConnections(List.of());
        if (c.dbConnectionIds().isEmpty() || sessionDbMcpTokens == null) return base;
        try {
            DbConnectionService.ClaimDb db = dbConnectionService.resolveForClaim(c.dbConnectionIds());
            if (db.refs().isEmpty()) return base.withDb(List.of(), db.notices());
            List<InterviewClaimResponse.RemoteDbRef> refs = new ArrayList<>();
            for (InterviewClaimResponse.DbConnectionRef r : db.refs()) {
                String name = r.serverName();
                refs.add(new InterviewClaimResponse.RemoteDbRef(
                        Long.parseLong(name.substring(DbConnectionService.SERVER_PREFIX.length())),
                        name, r.label(), r.dbType()));
            }
            String token = sessionDbMcpTokens.issue(c.sessionId());
            return base.withDb(List.of(), db.notices()).withRemoteDbMcp(new InterviewClaimResponse.RemoteDb(token, refs));
        } catch (RuntimeException e) {
            log.warn("원격 claim DB 토큰 발급 실패 session={}: {}", c.sessionId(), e.getClass().getSimpleName());
            String notice = "QUESTION".equals(c.kind())
                    ? "DB 접속정보를 불러오지 못해 DB 도구 없이 답합니다"
                    : "DB 접속정보를 불러오지 못해 DB 도구 없이 진행합니다";
            return base.withDb(List.of(), List.of(notice));
        }
    }

    /**
     * 질문 세션이면 대화 중 제안 후보를 싣는다. withDb와 같은 원칙 — claim 트랜잭션은 이미 커밋됐으므로
     * 여기서 실패해도 응답을 깨지 않고(500이면 세션이 RUNNING에 묶인다) 후보 없이 그대로 돌려준다.
     */
    private InterviewClaimResponse withSuggest(InterviewClaimResponse c) {
        try {
            return suggestService.claimCandidates(c.sessionId()).map(c::withSuggest).orElse(c);
        } catch (RuntimeException e) {
            log.warn("claim 제안 후보 조회 실패 session={}: {}", c.sessionId(), e.getClass().getSimpleName());
            return c;
        }
    }

    /**
     * 질문 세션이면 붙은 배포 작업 대상을 싣는다. withDb와 같은 원칙 — 실패해도 claim은 성공하고 대상 없이 안내만 싣는다.
     * 로그에는 예외 종류만 남긴다(메시지·작업 id 제외).
     */
    private InterviewClaimResponse withDeploy(InterviewClaimResponse c) {
        if (deployTaskService == null || !"QUESTION".equals(c.kind())) return c;
        try {
            QuestionDeployTaskService.ClaimTargets t = deployTaskService.claimTargets(c.sessionId());
            return c.withDeploy(t.targets(), t.notices());
        } catch (RuntimeException e) {
            log.warn("claim 배포 작업 조회 실패 session={}: {}", c.sessionId(), e.getClass().getSimpleName());
            return c.withDeploy(List.of(), List.of("배포 작업을 불러오지 못해 배포 작업 없이 답합니다"));
        }
    }

    /**
     * 인터뷰 서비스 기동 정합 — 첫 claim 전에 호출된다. 이 워커가 RUNNING으로 잡고 있던 세션(재기동으로 끊긴 턴)을
     * 세션마다 별도 트랜잭션으로 QUEUED로 되돌리거나(자동 재개 2회 소진이면 FAILED) SSE로 알린다.
     * 한 세션의 예외는 로그만 남기고 다음 세션으로 넘어간다(InterviewStaleRecoveryJob과 같은 독립 try/catch).
     */
    @PostMapping("/startup")
    public InterviewStartupResponse startup(@RequestParam String workerId) {
        List<Long> released = new ArrayList<>();
        List<Long> failed = new ArrayList<>();
        for (Long id : interviewService.runningSessionIdsOf(workerId)) {
            try {
                Optional<InterviewService.RestartOutcome> out = interviewService.releaseForRestart(id, workerId);
                if (out.isEmpty()) continue;
                InterviewTurn note = out.get().note();
                // 노트가 먼저 — 프론트는 FAILED status를 받는 즉시 스트림을 닫는다.
                interviewStream.pushNote(id, note.getSeq(), note.getContent());
                if (out.get().released()) {
                    interviewStream.pushStatus(id, InterviewStatus.QUEUED);
                    released.add(id);
                } else {
                    interviewStream.pushStatus(id, InterviewStatus.FAILED);
                    interviewStream.finish(id);
                    failed.add(id);
                }
            } catch (Exception e) {
                log.error("인터뷰 기동 정합 실패: interview={} worker={}", id, workerId, e);
            }
        }
        if (!released.isEmpty() || !failed.isEmpty()) {
            log.warn("인터뷰 기동 정합: worker={} 재개 {} 실패 {}", workerId, released, failed);
        }
        return new InterviewStartupResponse(released, failed);
    }

    @PostMapping("/{id}/question")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void question(@PathVariable Long id, @RequestParam String workerId,
                         @RequestParam(required = false) Integer claimSeq,
                         @RequestBody @Valid WorkerQuestionRequest req) {
        InterviewTurn turn = interviewService.recordQuestion(id, workerId, claimSeq, req);
        saveSuggestions(id, turn.getSeq(), req); // 답변 턴이 커밋된 뒤 별도 트랜잭션으로
        if ("design".equals(turn.getKind())) interviewStream.pushDesign(id, turn.getSeq(), turn.getContent());
        else interviewStream.pushQuestion(id, turn.getSeq(), turn.getContent(), turn.getSurface());
        pushMockups(id);
        pushSuggestions(id, turn.getSeq(), req);
        interviewStream.pushStatus(id, InterviewStatus.AWAITING_INPUT); // 영문 enum name
    }

    @PostMapping("/{id}/plan")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void plan(@PathVariable Long id, @RequestParam String workerId,
                     @RequestParam(required = false) Integer claimSeq,
                     @RequestBody @Valid WorkerPlanRequest req) {
        InterviewPlan plan = interviewService.recordPlan(id, workerId, claimSeq, req);
        // plan_ready = {designMarkdown, planMarkdown, planJson} JSON 객체 (LOCKED CONTRACT v2)
        interviewStream.pushPlanReady(id,
                plan.getDesignMarkdown(), plan.getPlanMarkdown(), plan.getPlanJson());
        pushMockups(id);
        interviewStream.pushStatus(id, InterviewStatus.PLAN_READY);
    }

    /**
     * 답변과 함께 보고된 제안을 저장한다 (스펙 2026-11-22 §6.2). 답변 트랜잭션은 이미 커밋됐고, 제안 저장은 자기 트랜잭션이다 -
     * 같은 트랜잭션 안이면 후보 계산이 거치는 다른 서비스의 예외가 트랜잭션을 롤백 전용으로 만들어 잡아도 답변 커밋이 실패한다.
     * 실패해도 경고만 남기고 답변 전달(question·status 이벤트)은 계속한다. 로그에는 예외 종류만(사용자 글이 섞일 수 있다).
     */
    private void saveSuggestions(Long id, int turnSeq, WorkerQuestionRequest req) {
        if (suggestService == null || req.suggestions() == null || req.suggestions().isEmpty()) return;
        try {
            suggestService.record(id, turnSeq, req.suggestions());
        } catch (RuntimeException e) {
            log.warn("제안 보고 저장 실패 session={}: {}", id, e.getClass().getSimpleName());
        }
    }

    /**
     * 답변과 함께 보고된 제안이 저장됐으면 그 턴의 제안을 화면에 민다 (스펙 2026-11-22 §6.2). status 앞 - 화면이 status를 받으면 입력이 열린다.
     * 보고는 이미 커밋됐으므로 조회·push가 실패해도 경고만 남긴다(답변 전달을 막지 않는다). 제안 없는 보고는 조회하지 않는다.
     */
    private void pushSuggestions(Long id, int turnSeq, WorkerQuestionRequest req) {
        if (suggestService == null || req.suggestions() == null || req.suggestions().isEmpty()) return;
        try {
            for (SuggestionView v : suggestService.views(id)) {
                if (v.turnSeq() == turnSeq) interviewStream.pushSuggestion(id, v);
            }
        } catch (RuntimeException e) {
            log.warn("보고 뒤 제안 push 실패 session={}: {}", id, e.getClass().getSimpleName());
        }
    }

    /**
     * 보고(질문·계획) 뒤 그 세션의 목업을 전부 다시 민다 (스펙 2026-11-03 §5) — 방금 묶인 목업의 turnSeq를 화면에 알린다.
     * 턴 이벤트 뒤·status 앞이어야 한다: 화면은 status 이벤트 때 안 묶인 목업을 지우므로 묶인 목업이 먼저 가야 한다.
     * recordPlan이 design 턴 seq를 돌려주지 않아 방금 묶인 것만 고르지 않고 전부 보낸다(세션당 40개 이하, html 없음, 화면은 id로 덮어쓴다).
     * 보고는 이미 커밋됐으므로 조회·push가 실패해도 경고만 남긴다 — 던지면 status가 안 가고 워커는 이미 반영된 보고를 실패로 안다
     * (claim의 {@code withDb}와 같은 이유).
     */
    private void pushMockups(Long id) {
        try {
            for (InterviewMockupSummary m : interviewService.mockupSummaries(id)) {
                interviewStream.pushMockup(id, m);
            }
        } catch (RuntimeException e) {
            log.warn("보고 뒤 목업 push 실패 session={}: {}", id, e.getClass().getSimpleName());
        }
    }

    /**
     * 원격 PC용 첨부 내려받기 (스펙 2026-12-18 §5.5) — 지금 이 워커가 잡고 있는(RUNNING·claimSeq 일치) 세션의 첨부 한 조각.
     * part = original | text | slide-n | media-n. 거부는 이유와 무관하게 404(409는 세션 상태·소유 불일치).
     */
    @GetMapping("/{id}/attachments/{attachmentId}/{part}")
    public ResponseEntity<Resource> attachment(@PathVariable Long id, @PathVariable long attachmentId, @PathVariable String part,
                                               @RequestParam String workerId, @RequestParam int claimSeq) {
        Path file = interviewService.attachmentFile(id, workerId, claimSeq, attachmentId, part);
        try {
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .contentLength(Files.size(file))
                    .body(new FileSystemResource(file));
        } catch (IOException e) {
            throw TaskException.notFound();
        }
    }

    /** 원격 PC가 가진 세션 폴더 중 지워도 되는 id (스펙 2026-12-18 §5.6). 최대 1000개, 넘으면 400. */
    @PostMapping("/cleanup-candidates")
    public CleanupCandidatesResponse cleanupCandidates(@RequestParam String workerId,
                                                       @RequestBody(required = false) CleanupCandidatesRequest req) {
        return new CleanupCandidatesResponse(
                interviewService.cleanupCandidates(workerId, req == null ? null : req.sessionIds()));
    }

    public record CleanupCandidatesRequest(List<Long> sessionIds) {}

    public record CleanupCandidatesResponse(List<Long> deletable) {}

    /**
     * 활동 스트림 중계 (transient) — DB 미접근이 계약: 300ms 배치 고빈도 호출이라
     * 커넥션 풀을 만지지 않는다(과거 SSE+OSIV 풀 고갈 사고 재발 방지). 세션 소유 검증도
     * 생략 — 신뢰 경계는 X-Worker-API-Key(다른 워커 엔드포인트와 동일).
     */
    @PostMapping("/{id}/activity")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void activity(@PathVariable Long id, @RequestParam String workerId,
                         @RequestBody @Valid WorkerActivityRequest req) {
        interviewStream.pushActivity(id, req);
    }

    @PostMapping("/{id}/heartbeat")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void heartbeat(@PathVariable Long id, @RequestParam String workerId,
                          @RequestParam(required = false) Integer claimSeq) {
        interviewService.heartbeat(id, workerId, claimSeq);
    }

    @PostMapping("/{id}/fail")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void fail(@PathVariable Long id, @RequestParam String workerId,
                     @RequestParam(required = false) Integer claimSeq,
                     @RequestParam(required = false) String reason) {
        InterviewService.FailOutcome out = interviewService.failFromWorker(id, workerId, claimSeq, reason);
        // 사유 노트가 먼저 — 프론트는 FAILED status를 받는 즉시 스트림을 닫는다.
        interviewStream.pushNote(id, out.note().getSeq(), out.note().getContent());
        interviewStream.pushStatus(id, InterviewStatus.FAILED);
        interviewStream.finish(id);
    }
}
