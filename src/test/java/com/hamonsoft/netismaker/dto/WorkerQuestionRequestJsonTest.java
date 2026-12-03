package com.hamonsoft.netismaker.dto;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hamonsoft.netismaker.dto.WorkerQuestionRequest.RefState;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 질문 답변 보고 JSON (스펙 2026-10-22 §4.5) — 레코드에 생성자가 둘(정규 11개 + 구버전 10개)이어도 Jackson은 정규
 * 생성자로 읽는다. 새 러너는 refStates를 싣고, 구버전 러너는 보내지 않는다(→ null, API는 아무것도 바꾸지 않는다).
 */
class WorkerQuestionRequestJsonTest {

    private static final String SHA = "a".repeat(40);

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void ref_states_bind_from_the_runner_report() throws Exception {
        WorkerQuestionRequest req = json.readValue("""
                {"content":"답변","claudeSessionId":"s1","kind":"question","costUsd":0.01,
                 "refStates":[
                   {"catalogId":11,"branch":"release/6.5","sha":"%s","error":null},
                   {"catalogId":12,"branch":"main","sha":null,"error":"브랜치를 찾을 수 없음"}]}
                """.formatted(SHA), WorkerQuestionRequest.class);

        assertThat(req.content()).isEqualTo("답변");
        assertThat(req.refStates()).containsExactly(
                new RefState(11L, "release/6.5", SHA, null),
                new RefState(12L, "main", null, "브랜치를 찾을 수 없음"));
    }

    @Test
    void a_report_without_ref_states_reads_as_null() throws Exception {
        // 구버전 러너 — refStates 필드를 아예 보내지 않는다
        WorkerQuestionRequest req = json.readValue(
                "{\"content\":\"답변\",\"claudeSessionId\":\"s1\",\"kind\":\"question\",\"contextWindow\":200000}",
                WorkerQuestionRequest.class);

        assertThat(req.refStates()).isNull();
        assertThat(req.content()).isEqualTo("답변");
        assertThat(req.contextWindow()).isEqualTo(200000L);
    }

    @Test
    void the_old_ten_argument_constructor_leaves_ref_states_null() {
        WorkerQuestionRequest req = new WorkerQuestionRequest("q", "s", "question", BigDecimal.ONE,
                1L, 2L, 3L, 4L, 5L, 6L);

        assertThat(req.refStates()).isNull();
        assertThat(req.contextTokens()).isEqualTo(5L);
        assertThat(req.contextWindow()).isEqualTo(6L);
    }

    @Test
    void a_report_with_ref_states_survives_a_json_round_trip() throws Exception {
        var req = new WorkerQuestionRequest("답변", "s1", "question", new BigDecimal("0.01"),
                1L, 2L, 3L, 4L, 5L, 6L, List.of(new RefState(11L, "main", SHA, null)));

        WorkerQuestionRequest back = json.readValue(json.writeValueAsString(req), WorkerQuestionRequest.class);

        assertThat(back).isEqualTo(req);
    }

    @Test
    void suggestions가_없는_바디는_null로_읽힌다() throws Exception {
        WorkerQuestionRequest req = json.readValue("{\"content\":\"답변\",\"kind\":\"question\"}", WorkerQuestionRequest.class);

        assertThat(req.suggestions()).isNull();
    }

    @Test
    void suggestions를_읽는다() throws Exception {
        WorkerQuestionRequest req = json.readValue("""
                {"content":"답변","kind":"question",
                 "suggestions":[{"kind":"DB","reason":"r","targets":["t"],"dbConnectionId":4}]}
                """, WorkerQuestionRequest.class);

        assertThat(req.suggestions()).containsExactly(
                new WorkerQuestionRequest.Suggestion("DB", 4L, null, "r", List.of("t")));
    }

    // ── 입력 폼 surface (스펙 2026-12-03 §6) ─────────────────────────────

    @Test
    void surface_객체가_바인딩된다() throws Exception {
        WorkerQuestionRequest req = json.readValue("""
                {"content":"질문","kind":"question",
                 "surface":{"version":"1.0","createSurface":{"surfaceId":"form",
                   "components":[{"id":"root","component":"Column","children":["q1"]}],
                   "dataModel":{"q1":[]}}}}
                """, WorkerQuestionRequest.class);

        assertThat(req.surface()).containsKey("createSurface");
        assertThat(req.surface().get("version")).isEqualTo("1.0");
        @SuppressWarnings("unchecked")
        Map<String, Object> create = (Map<String, Object>) req.surface().get("createSurface");
        assertThat(create.get("surfaceId")).isEqualTo("form");
        assertThat((List<?>) create.get("components")).hasSize(1);
        assertThat(req.content()).isEqualTo("질문");
    }

    @Test
    void surface가_없는_보고는_null로_읽힌다() throws Exception {
        // 구버전 러너·폼 없는 질문 — surface 키를 아예 보내지 않는다
        WorkerQuestionRequest req = json.readValue("{\"content\":\"질문\",\"kind\":\"question\"}", WorkerQuestionRequest.class);

        assertThat(req.surface()).isNull();
        assertThat(json.readValue("{\"content\":\"질문\",\"surface\":null}", WorkerQuestionRequest.class).surface()).isNull();
    }

    @Test
    void 객체가_아닌_surface는_400이_아니라_null로_읽혀_질문_턴을_잃지_않는다() throws Exception {
        // 스펙 §6: JSON 객체가 아니면 surface만 버리고 질문 턴은 정상 저장한다 — 바인딩이 던지면 보고 전체가 400이 된다
        for (String bad : List.of("\"form\"", "[1,2]", "[{\"a\":1}]", "7", "true")) {
            WorkerQuestionRequest req = json.readValue(
                    "{\"content\":\"질문\",\"kind\":\"question\",\"costUsd\":0.5,\"surface\":" + bad + ",\"contextWindow\":200000}",
                    WorkerQuestionRequest.class);

            assertThat(req.surface()).as("surface=%s", bad).isNull();
            assertThat(req.content()).isEqualTo("질문");
            assertThat(req.costUsd()).isEqualByComparingTo("0.5");
            assertThat(req.contextWindow()).as("surface 뒤의 필드도 그대로 읽힌다").isEqualTo(200000L);
        }
    }

    @Test
    void 객체가_아닌_surface는_경고_한_줄을_남기고_내용은_싣지_않는다() throws Exception {
        // CLAUDE.md의 약속 — 400 대신 surface만 버릴 때 경고 로그가 한 줄 남는다. 토큰 종류만 싣고 값은 싣지 않는다.
        Map<String, String> expectedToken = new LinkedHashMap<>();
        expectedToken.put("\"SECRET-PAYLOAD\"", "VALUE_STRING");
        expectedToken.put("[\"SECRET-PAYLOAD\"]", "START_ARRAY");
        expectedToken.put("7", "VALUE_NUMBER_INT");
        expectedToken.put("true", "VALUE_TRUE");

        for (Map.Entry<String, String> bad : expectedToken.entrySet()) {
            List<ILoggingEvent> events = captureLogs(() -> json.readValue(
                    "{\"content\":\"질문\",\"surface\":" + bad.getKey() + ",\"contextWindow\":1}", WorkerQuestionRequest.class));

            assertThat(events).as("surface=%s", bad.getKey()).hasSize(1);
            assertThat(events.get(0).getLevel()).isEqualTo(Level.WARN);
            assertThat(events.get(0).getFormattedMessage())
                    .contains("surface가 JSON 객체가 아니어서 버립니다")
                    .contains(bad.getValue())
                    .doesNotContain("SECRET-PAYLOAD");
        }
    }

    @Test
    void surface가_객체이거나_없거나_null이면_경고가_없다() throws Exception {
        for (String body : List.of(
                "{\"content\":\"질문\"}",
                "{\"content\":\"질문\",\"surface\":null}",
                "{\"content\":\"질문\",\"surface\":{\"version\":\"1.0\"}}")) {
            assertThat(captureLogs(() -> json.readValue(body, WorkerQuestionRequest.class))).as(body).isEmpty();
        }
    }

    /** {@link WorkerQuestionRequest.ObjectOrNullDeserializer}의 로그 이벤트를 모은다(TaskCloserTest와 같은 ListAppender 방식). */
    private static List<ILoggingEvent> captureLogs(ThrowingRunnable action) throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(WorkerQuestionRequest.ObjectOrNullDeserializer.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
            return new ArrayList<>(appender.list);
        } finally {
            logger.detachAppender(appender);
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    @Test
    void 구버전_11_12개_인자_생성자는_surface를_null로_둔다() {
        var eleven = new WorkerQuestionRequest("q", "s", "question", BigDecimal.ONE, 1L, 2L, 3L, 4L, 5L, 6L,
                List.of(new RefState(11L, "main", SHA, null)));
        var twelve = new WorkerQuestionRequest("q", "s", "question", BigDecimal.ONE, 1L, 2L, 3L, 4L, 5L, 6L,
                null, List.of());

        assertThat(eleven.surface()).isNull();
        assertThat(eleven.refStates()).hasSize(1);
        assertThat(eleven.suggestions()).isNull();
        assertThat(twelve.surface()).isNull();
        assertThat(twelve.suggestions()).isEmpty();
    }

    @Test
    void surface가_있는_보고는_JSON_왕복에서_그대로다() throws Exception {
        Map<String, Object> surface = Map.of("version", "1.0",
                "createSurface", Map.of("surfaceId", "form", "components", List.of(Map.of("id", "root", "component", "Column"))));
        var req = new WorkerQuestionRequest("질문", "s1", "question", BigDecimal.ZERO,
                null, null, null, null, null, null, null, null, surface);

        WorkerQuestionRequest back = json.readValue(json.writeValueAsString(req), WorkerQuestionRequest.class);

        assertThat(back).isEqualTo(req);
        assertThat(back.surface()).isEqualTo(surface);
    }
}
