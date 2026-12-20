package com.hamonsoft.netismaker.dbmcp;

import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.InterviewStatus;
import com.hamonsoft.netismaker.repository.InterviewSessionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 세션 단위 DB 토큰 (스펙 2026-12-18 §5.7) — 해시만 저장하고, RUNNING 세션에서만 인증되며, 새로 발급하면 옛 토큰이 무효다. */
class SessionDbMcpTokensTest {

    private final InterviewSessionRepository repo = mock(InterviewSessionRepository.class);
    private final SessionDbMcpTokens tokens = new SessionDbMcpTokens(repo);
    private InterviewSession session;

    @BeforeEach
    void setUp() {
        session = InterviewSession.createQuestion("a/b", "main", "t", "q", "user1", new ArrayList<>(),
                "claude-sonnet-5", "medium");
        ReflectionTestUtils.setField(session, "id", 7L);
        session.setStatus(InterviewStatus.RUNNING);
        // 조건부 UPDATE 흉내 — RUNNING일 때만 해시를 바꾸고 바뀐 행 수를 돌려준다
        when(repo.setDbMcpTokenHashIfRunning(org.mockito.ArgumentMatchers.eq(7L), anyString())).thenAnswer(inv -> {
            if (session.getStatus() != InterviewStatus.RUNNING) return 0;
            session.setDbMcpTokenHash(inv.getArgument(1));
            return 1;
        });
        when(repo.findByDbMcpTokenHash(anyString())).thenAnswer(inv ->
                inv.getArgument(0).equals(session.getDbMcpTokenHash()) ? Optional.of(session) : Optional.empty());
    }

    @Test
    void issued_token_authenticates_a_running_session() {
        String token = tokens.issue(7L);

        assertThat(token).isNotBlank().matches("[A-Za-z0-9_-]{43}"); // 32바이트 base64url, 패딩 없음
        assertThat(tokens.authenticate(token)).containsSame(session);
    }

    @Test
    void only_a_hash_is_stored_never_the_plain_token() {
        String token = tokens.issue(7L);

        assertThat(session.getDbMcpTokenHash()).isNotEqualTo(token).matches("[0-9a-f]{64}")
                .isEqualTo(DbMcpTokenService.sha256Hex(token));
    }

    @Test
    void fails_once_the_session_is_no_longer_running() {
        String token = tokens.issue(7L);
        session.setStatus(InterviewStatus.AWAITING_INPUT);

        assertThat(tokens.authenticate(token)).isEmpty();
    }

    @Test
    void a_new_issue_invalidates_the_old_token() {
        String first = tokens.issue(7L);
        String second = tokens.issue(7L);

        assertThat(second).isNotEqualTo(first);
        assertThat(tokens.authenticate(first)).isEmpty();
        assertThat(tokens.authenticate(second)).containsSame(session);
    }

    @Test
    void blank_or_unknown_tokens_fail() {
        tokens.issue(7L);

        assertThat(tokens.authenticate(null)).isEmpty();
        assertThat(tokens.authenticate("  ")).isEmpty();
        assertThat(tokens.authenticate("nope")).isEmpty();
    }

    @Test
    void issue_on_a_session_that_is_not_running_fails_and_stores_nothing() {
        session.setStatus(InterviewStatus.AWAITING_INPUT);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> tokens.issue(7L))
                .isInstanceOf(IllegalStateException.class);
        assertThat(session.getDbMcpTokenHash()).isNull();
    }

    @Test
    void issue_for_a_missing_session_throws() {
        // 없는 세션 = 갱신된 행 0
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> tokens.issue(99L))
                .isInstanceOf(IllegalStateException.class);
    }
}
