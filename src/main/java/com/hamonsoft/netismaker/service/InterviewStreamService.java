package com.hamonsoft.netismaker.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hamonsoft.netismaker.dto.DesignEvent;
import com.hamonsoft.netismaker.dto.InterviewMockupSummary;
import com.hamonsoft.netismaker.dto.PlanReadyEvent;
import com.hamonsoft.netismaker.dto.QuestionEvent;
import com.hamonsoft.netismaker.dto.SuggestionView;
import com.hamonsoft.netismaker.dto.WorkerActivityRequest;
import com.hamonsoft.netismaker.entity.InterviewStatus;
import com.hamonsoft.netismaker.entity.InterviewTurn;
import com.hamonsoft.netismaker.repository.InterviewMockupRepository;
import com.hamonsoft.netismaker.repository.InterviewTurnRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 인터뷰 SSE 스트리밍 (api 프로파일).
 *
 *  이벤트: question | design | plan_ready | status | done | activity | note | mockup | suggestion
 *  - subscribe: 접속 시 keepalive ping + 기존 turn replay + 목업 replay 후 live 구독 (system 턴은 note로 replay).
 *  - pushQuestion/pushDesign/pushPlanReady/pushStatus/pushNote/pushMockup: 라이브 fan-out.
 *  - finish: done 이벤트 + emitter complete (세션 terminal 시).
 *
 *  LOCKED CONTRACT v2:
 *    status 페이로드 = InterviewStatus.name() (영문 enum, 예 "AWAITING_INPUT") — 한글 dbValue 아님.
 *    plan_ready 페이로드 = {designMarkdown, planMarkdown, planJson} JSON 객체 — bare string 아님.
 *    activity 페이로드 = {events:[{seq,type,label,detail,content}]} JSON — transient(미저장)·no-replay.
 *    mockup 페이로드 = InterviewMockupSummary JSON({id,n,name,version,title,description,turnSeq,turnKind,createdAt}) — html 없음.
 *    question 페이로드 = {seq, content[, surface]} — surface(질문 턴의 입력 폼, 스펙 2026-12-03 §6)는 있을 때만 키가 있다(라이브·replay 동일).
 *
 *  api 단일 인스턴스 전제 — emitter 레지스트리 in-memory.
 */
@Service
@Profile("api")
@Slf4j
public class InterviewStreamService {

    private final InterviewTurnRepository turnRepo;
    private final ObjectMapper json;
    private final Map<Long, List<SseEmitter>> emitters = new ConcurrentHashMap<>();
    /** replay의 목업 목록 조회용 — setter 주입(생성자를 바꾸지 않아 기존 시험의 2인자 생성이 그대로다). 없으면 replay에 목업이 없다. */
    private InterviewMockupRepository mockupRepo;

    public InterviewStreamService(InterviewTurnRepository turnRepo, ObjectMapper json) {
        this.turnRepo = turnRepo;
        this.json = json;
    }

    @Autowired(required = false)
    void setInterviewMockupRepository(InterviewMockupRepository mockupRepo) {
        this.mockupRepo = mockupRepo;
    }

    @Transactional(readOnly = true)
    public SseEmitter subscribe(Long sessionId) {
        SseEmitter emitter = new SseEmitter(0L); // 무제한 타임아웃; 종료는 finish가 close
        try {
            // 0) keepalive ping — 프록시/브라우저가 연결을 살아있게 유지
            emitter.send(SseEmitter.event().comment("ping"));
            // 1) 지금까지의 turn + 목업 replay (재연결 시 누락 복구). 직렬화 실패(IOException 하위)도 아래 catch가 함께 처리한다.
            for (ReplayEvent ev : replayEvents(sessionId)) {
                emitter.send(SseEmitter.event().name(ev.name()).data(ev.data()));
            }
        } catch (IOException e) {
            emitter.completeWithError(e);
            return emitter;
        }
        // 2) live 구독 등록
        emitters.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>()).add(emitter);
        emitter.onCompletion(() -> remove(sessionId, emitter));
        emitter.onTimeout(() -> remove(sessionId, emitter));
        emitter.onError(ex -> remove(sessionId, emitter));
        return emitter;
    }

    /** replay로 보낼 이벤트 한 건 — 이름과 JSON 본문. */
    record ReplayEvent(String name, String data) {}

    /**
     * 접속 시 다시 보낼 이벤트 목록: assistant·system 턴(seq 순) 뒤에 그 세션의 목업(버린 것 제외, n 순)을 {@code mockup}으로 잇는다 —
     * 화면이 목업을 질문·계획 턴에 붙이려면 턴이 먼저 도착해 있어야 한다. 목업이 없으면(저장소 미주입 포함) 예전과 같은 이벤트열이다.
     */
    List<ReplayEvent> replayEvents(Long sessionId) throws IOException {
        List<ReplayEvent> events = new ArrayList<>();
        for (InterviewTurn t : turnRepo.findBySessionIdOrderBySeqAsc(sessionId)) {
            if ("user".equals(t.getRole())) continue; // 사용자 답변은 클라가 이미 가짐
            String content = t.getContent() == null ? "" : t.getContent();
            // 라이브와 동일한 JSON 객체 포맷으로 replay (프론트는 question={seq,content},
            // design={key,title,body,approved}를 JSON.parse한다). writeValueAsString의
            // JsonProcessingException은 IOException 하위다.
            String event = replayEventName(t);
            if ("design".equals(event)) {
                events.add(new ReplayEvent("design",
                        json.writeValueAsString(new DesignEvent("design-" + t.getSeq(), "설계", content, false))));
            } else {
                // question | note — 둘 다 {seq, content} 객체 (프론트가 seq로 dedup). 입력 폼(surface)은 질문 턴에만 싣는다
                // (스펙 2026-12-03 §6 — 없으면 키 생략이라 폼 없는 턴·note는 예전과 같은 바이트).
                Map<String, Object> surface = "question".equals(event) ? t.getSurface() : null;
                events.add(new ReplayEvent(event, json.writeValueAsString(new QuestionEvent(t.getSeq(), content, surface))));
            }
        }
        if (mockupRepo != null) {
            for (InterviewMockupSummary m : mockupRepo.findSummaries(sessionId)) {
                events.add(new ReplayEvent("mockup", json.writeValueAsString(m)));
            }
        }
        return events;
    }

    /**
     * replay 이벤트명 매핑 (스펙 2026-09-13 §5.3): design 턴 → design, role=system 턴 → note
     * (예전엔 question으로 나가 프론트 hydrate dedup에만 기대던 버그), 그 외 assistant 턴 → question.
     * user 턴은 호출 전에 걸러진다.
     */
    static String replayEventName(InterviewTurn t) {
        if ("design".equals(t.getKind())) return "design";
        if ("system".equals(t.getRole())) return "note";
        return "question";
    }

    /** question 페이로드 = {seq, content} JSON 객체 (프론트가 seq로 dedup). 폼 없는 질문 — 4인자에 위임한다. */
    public void pushQuestion(Long sessionId, int seq, String content) {
        pushQuestion(sessionId, seq, content, null);
    }

    /** question 페이로드 = {seq, content[, surface]} — surface(입력 폼, 스펙 2026-12-03 §6)가 null이면 키를 내지 않는다. */
    public void pushQuestion(Long sessionId, int seq, String content, Map<String, Object> surface) {
        sendJson(sessionId, "question", new QuestionEvent(seq, content == null ? "" : content, surface));
    }

    /**
     * note 페이로드 = {seq, content} JSON 객체 — role=system,kind=note 턴의 라이브 전달
     * (대화 중 MCP 변경 노트, 스펙 2026-09-13 §5.3). 프론트는 system 말풍선으로 렌더.
     */
    public void pushNote(Long sessionId, int seq, String content) {
        sendJson(sessionId, "note", new QuestionEvent(seq, content == null ? "" : content));
    }

    /** design 페이로드 = {key, title, body, approved} JSON 객체 (프론트가 key로 섹션 upsert). */
    public void pushDesign(Long sessionId, int seq, String content) {
        sendJson(sessionId, "design", new DesignEvent("design-" + seq, "설계", content == null ? "" : content, false));
    }

    /** status 페이로드 = 영문 enum name (예 "AWAITING_INPUT"). 한글 dbValue 절대 아님. */
    public void pushStatus(Long sessionId, InterviewStatus status) {
        send(sessionId, "status", status.name());
    }

    /** plan_ready 페이로드 = {designMarkdown, planMarkdown, planJson} JSON 객체. */
    public void pushPlanReady(Long sessionId, String designMarkdown, String planMarkdown, String planJson) {
        try {
            String payload = json.writeValueAsString(
                    new PlanReadyEvent(designMarkdown, planMarkdown, planJson));
            send(sessionId, "plan_ready", payload);
        } catch (JsonProcessingException e) {
            log.error("plan_ready 직렬화 실패 session={}", sessionId, e);
        }
    }

    /**
     * mockup 페이로드 = {@link InterviewMockupSummary} JSON 객체 — 목업이 올라올 때와 턴에 묶일 때 보낸다(화면이 id로 거른다).
     * html은 싣지 않는다 — 본문은 단건 조회로만 나간다.
     */
    public void pushMockup(Long sessionId, InterviewMockupSummary m) {
        sendJson(sessionId, "mockup", m);
    }

    /** suggestion 페이로드 = SuggestionView JSON (스펙 2026-11-22 §6.2) — 저장 뒤 그 턴의 제안마다 한 번. replay는 스냅샷(suggestions)이 맡는다. */
    public void pushSuggestion(Long sessionId, SuggestionView v) {
        sendJson(sessionId, "suggestion", v);
    }

    /**
     * activity 페이로드 = {events:[{seq,type,label,detail,content}]} JSON — 워커 배치 그대로 fan-out.
     * transient: DB 미저장, subscribe()의 replay 대상 아님 (확정 내용은 question 턴이 대체).
     */
    public void pushActivity(Long sessionId, WorkerActivityRequest batch) {
        sendJson(sessionId, "activity", batch);
    }

    /** 객체를 JSON으로 직렬화해 라이브 fan-out. 직렬화 실패는 로깅만(이벤트 누락). */
    private void sendJson(Long sessionId, String event, Object payload) {
        try {
            send(sessionId, event, json.writeValueAsString(payload));
        } catch (JsonProcessingException e) {
            log.error("{} 직렬화 실패 session={}", event, sessionId, e);
        }
    }

    /** 키프얼라이브 핑 — 스케줄러가 주기적으로 호출 (idle 연결 유지). */
    public void ping(Long sessionId) {
        List<SseEmitter> subs = emitters.get(sessionId);
        if (subs == null) return;
        for (SseEmitter e : subs) {
            try { e.send(SseEmitter.event().comment("ping")); }
            catch (Exception ex) { remove(sessionId, e); }
        }
    }

    public void finish(Long sessionId) {
        List<SseEmitter> subs = emitters.remove(sessionId);
        if (subs != null) {
            for (SseEmitter e : subs) {
                try {
                    e.send(SseEmitter.event().name("done").data("end"));
                    e.complete();
                } catch (Exception ignore) { /* 이미 닫힘 */ }
            }
        }
    }

    public int subscriberCount(Long sessionId) {
        List<SseEmitter> subs = emitters.get(sessionId);
        return subs == null ? 0 : subs.size();
    }

    /** 30초마다 모든 활성 세션에 핑 — proxy idle 타임아웃/EventSource 끊김 방지. */
    @Scheduled(fixedRateString = "${app.interview.sse-ping-interval-ms:30000}")
    public void keepAlive() {
        for (Long sessionId : emitters.keySet()) ping(sessionId);
    }

    private void send(Long sessionId, String event, String data) {
        List<SseEmitter> subs = emitters.get(sessionId);
        if (subs == null) return;
        for (SseEmitter e : subs) {
            try { e.send(SseEmitter.event().name(event).data(data == null ? "" : data)); }
            catch (Exception ex) { remove(sessionId, e); }
        }
    }

    private void remove(Long sessionId, SseEmitter e) {
        List<SseEmitter> subs = emitters.get(sessionId);
        if (subs != null) subs.remove(e);
    }
}
