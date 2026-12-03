package com.hamonsoft.netismaker.migration;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hamonsoft.netismaker.TestcontainersConfig;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.InterviewTurn;
import com.hamonsoft.netismaker.repository.InterviewSessionRepository;
import com.hamonsoft.netismaker.repository.InterviewTurnRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V51 질문 턴 입력 폼 surface 칸 통합 테스트 (스펙 2026-12-03 §6).
 * Testcontainers 기반 (RUN_TESTCONTAINERS=true 일 때만 실행, 기본은 skip — 이 PC에는 Docker가 없어 CI에서만 돈다).
 */
@EnabledIfEnvironmentVariable(named = "RUN_TESTCONTAINERS", matches = "true")
@SpringBootTest
@ContextConfiguration(initializers = TestcontainersConfig.class)
class InterviewTurnSurfaceMigrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired private JdbcTemplate jdbc;
    @Autowired private InterviewSessionRepository sessionRepo;
    @Autowired private InterviewTurnRepository turnRepo;

    private Long sessionId;

    @AfterEach
    void cleanUp() {
        if (sessionId != null) jdbc.update("DELETE FROM com.interview_session WHERE id = ?", sessionId); // 턴은 ON DELETE CASCADE
    }

    private InterviewSession newSession() {
        InterviewSession s = sessionRepo.saveAndFlush(
                InterviewSession.create("acme/x", "main", "t", "d", "user1", List.of(), null, null));
        sessionId = s.getId();
        return s;
    }

    @Test
    void surface_칸이_JSONB이고_null을_허용한다() {
        Map<String, Object> col = jdbc.queryForMap(
                "SELECT data_type, is_nullable, column_default FROM information_schema.columns"
                        + " WHERE table_schema = 'com' AND table_name = 'interview_turn' AND column_name = 'surface'");

        assertThat(col.get("data_type")).isEqualTo("jsonb");
        assertThat(col.get("is_nullable")).isEqualTo("YES");
        assertThat(col.get("column_default")).as("기본값 없음 — 기존 행은 null").isNull();
    }

    @Test
    void surface를_저장하면_그대로_다시_읽힌다() throws Exception {
        InterviewSession s = newSession();
        Map<String, Object> surface = JSON.readValue("""
                {"version":"1.0","createSurface":{"surfaceId":"form",
                  "components":[{"id":"root","component":"Column","children":["q1"]},
                                {"id":"q1","component":"TextField","label":"1. 질문","value":{"@path":"/q1"}}],
                  "dataModel":{"q1":""}}}
                """, new TypeReference<Map<String, Object>>() {});

        turnRepo.saveAndFlush(InterviewTurn.of(s.getId(), 0, "assistant", "question", "질문", null).withSurface(surface));
        turnRepo.saveAndFlush(InterviewTurn.of(s.getId(), 1, "assistant", "question", "폼 없는 질문", null));

        // 별도 트랜잭션이라 영속성 컨텍스트가 비어 있다 — 아래는 DB에서 다시 읽은 값이다
        List<InterviewTurn> back = turnRepo.findBySessionIdOrderBySeqAsc(s.getId());
        assertThat(back).hasSize(2);
        assertThat(back.get(0).getSurface()).isEqualTo(surface);
        assertThat(back.get(1).getSurface()).isNull();

        // 칼럼에는 JSON 객체로 들어가 있고(문자열로 이중 인코딩되지 않았다) 폼 없는 턴은 SQL NULL이다
        Map<String, Object> raw = jdbc.queryForObject(
                "SELECT surface::text FROM com.interview_turn WHERE session_id = ? AND seq = 0",
                (rs, i) -> readMap(rs.getString(1)), s.getId());
        assertThat(raw).isEqualTo(surface);
        assertThat(jdbc.queryForObject(
                "SELECT jsonb_typeof(surface) FROM com.interview_turn WHERE session_id = ? AND seq = 0",
                String.class, s.getId())).isEqualTo("object");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM com.interview_turn WHERE session_id = ? AND surface IS NULL",
                Integer.class, s.getId())).isEqualTo(1);
    }

    private static Map<String, Object> readMap(String json) {
        try {
            return JSON.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
