package com.hamonsoft.netismaker.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hamonsoft.netismaker.dbmcp.SessionDbMcpTokens;
import com.hamonsoft.netismaker.dto.InterviewClaimResponse;
import com.hamonsoft.netismaker.entity.InterviewKind;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.InterviewTurn;
import com.hamonsoft.netismaker.service.DbConnectionService;
import com.hamonsoft.netismaker.service.InterviewService;
import com.hamonsoft.netismaker.service.InterviewStreamService;
import com.hamonsoft.netismaker.service.TaskException;
import com.hamonsoft.netismaker.service.suggest.QuestionSuggestService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 인터뷰 claim의 같은 PC 판정·종류 필터·이어받기 안내 (스펙 2026-12-18 §5.1~§5.3).
 * 같은 PC는 TCP 상대 주소(루프백)로만 정하고, 다른 PC의 claim에는 평문 DB 접속정보를 싣지 않는다.
 * 주소는 문서용 주소(RFC 5737)만 쓴다.
 */
class InterviewWorkerControllerSameHostTest {

    private static final Set<InterviewKind> ALL = EnumSet.allOf(InterviewKind.class);
    private static final String REMOTE = "192.0.2.10";

    private final InterviewService interviewService = mock(InterviewService.class);
    private final InterviewStreamService stream = mock(InterviewStreamService.class);
    private final DbConnectionService db = mock(DbConnectionService.class);
    private final InterviewWorkerController controller =
            new InterviewWorkerController(interviewService, stream, db, mock(QuestionSuggestService.class));

    private final SessionDbMcpTokens sessionTokens = mock(SessionDbMcpTokens.class);

    private static final InterviewClaimResponse.DbConnectionRef REF =
            new InterviewClaimResponse.DbConnectionRef("db-7", "운영 (MySQL)", "MYSQL", "db.example.test", 3306, "app", "dbuser", "s3cr3t-PW-9");

    private static MockHttpServletRequest from(String remoteAddr) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr(remoteAddr);
        return req;
    }

    private static InterviewSession question() {
        InterviewSession s = InterviewSession.createQuestion("a/b", "main", "t", "q", "user1", new ArrayList<>(),
                "claude-sonnet-5", "medium");
        ReflectionTestUtils.setField(s, "id", 7L);
        s.setDbConnectionIds(new ArrayList<>(List.of(7L)));
        return s;
    }

    /** 서비스가 받은 sameHost를 그대로 응답에 싣는 것처럼 돌려준다. */
    private void serviceEchoes(String workerId, Set<InterviewKind> kinds, boolean sameHost) {
        when(interviewService.claim(eq(workerId), eq(kinds), eq(sameHost))).thenAnswer(inv -> Optional.of(
                InterviewClaimResponse.of(question(), List.of(), List.of())
                        .withPlacement(inv.getArgument(2), "a/b", false, null)));
    }

    @Test
    void loopback_claim_is_same_host_and_carries_db() {
        serviceEchoes("w1", ALL, true);
        when(db.resolveForClaim(List.of(7L))).thenReturn(new DbConnectionService.ClaimDb(List.of(REF), List.of()));

        var res = controller.claim("w1", null, null, from("127.0.0.1"));

        verify(interviewService).claim("w1", ALL, true);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody().sameHost()).isTrue();
        assertThat(res.getBody().dbConnections()).containsExactly(REF);
    }

    @Test
    void ipv6_loopback_is_same_host() {
        serviceEchoes("w1", ALL, true);
        when(db.resolveForClaim(List.of(7L))).thenReturn(new DbConnectionService.ClaimDb(List.of(REF), List.of()));

        var res = controller.claim("w1", null, null, from("0:0:0:0:0:0:0:1"));

        verify(interviewService).claim("w1", ALL, true);
        assertThat(res.getBody().dbConnections()).containsExactly(REF);
    }

    @Test
    void remote_claim_without_remote_ready_gets_204() {
        assertThat(controller.claim("w1", null, null, from(REMOTE)).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(controller.claim("w1", "QUESTION", false, from(REMOTE)).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        // 같은 워커가 여러 번 와도 거절만 하고 세션을 잡지 않는다
        assertThat(controller.claim("w1", null, null, from(REMOTE)).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        verifyNoInteractions(interviewService);
        verifyNoInteractions(db);
    }

    @Test
    void remote_claim_has_no_plain_db() {
        serviceEchoes("w1", ALL, false);
        when(db.resolveForClaim(any())).thenReturn(new DbConnectionService.ClaimDb(List.of(REF), List.of()));

        var body = controller.claim("w1", null, true, from(REMOTE)).getBody();

        verify(interviewService).claim("w1", ALL, false);
        assertThat(body.sameHost()).isFalse();
        assertThat(body.dbConnections()).isEmpty();
        assertThat(body.dbConnectionIds()).containsExactly(7L);
        verify(db, never()).resolveForClaim(any());
    }

    @Test
    void remote_db_gate_uses_the_peer_address_not_the_response_flag() {
        // 응답 칸이 잘못 참이어도(기본값·목) 평문 접속정보는 상대 주소로만 정한다
        when(interviewService.claim(eq("w1"), eq(ALL), anyBoolean())).thenReturn(Optional.of(
                InterviewClaimResponse.of(question(), List.of(), List.of()).withPlacement(true, "a/b", false, null)));
        when(db.resolveForClaim(any())).thenReturn(new DbConnectionService.ClaimDb(List.of(REF), List.of()));

        var body = controller.claim("w1", null, true, from(REMOTE)).getBody();

        assertThat(body.dbConnections()).isEmpty();
        verify(db, never()).resolveForClaim(any());
    }

    @Test
    void kinds_are_comma_separated_and_case_insensitive() {
        when(interviewService.claim(any(), any(), anyBoolean())).thenReturn(Optional.empty());

        assertThat(controller.claim("w1", " question ", null, from("127.0.0.1")).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        controller.claim("w1", "Question,interview", null, from("127.0.0.1"));

        verify(interviewService).claim("w1", EnumSet.of(InterviewKind.QUESTION), true);
        verify(interviewService).claim("w1", ALL, true);
    }

    @Test
    void blank_kinds_mean_all_kinds() {
        when(interviewService.claim(any(), any(), anyBoolean())).thenReturn(Optional.empty());

        controller.claim("w1", "", null, from("127.0.0.1"));
        controller.claim("w1", " , ", null, from("127.0.0.1"));

        verify(interviewService, times(2)).claim("w1", ALL, true);
    }

    @Test
    void unknown_kind_is_400() {
        assertThatThrownBy(() -> controller.claim("w1", "QUESTION,FOO", null, from("127.0.0.1")))
                .isInstanceOfSatisfying(TaskException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
        verifyNoInteractions(interviewService);
    }

    @Test
    void takeover_pushes_note() {
        List<InterviewTurn> turns = List.of(
                InterviewTurn.of(7L, 0, "assistant", "question", "첫 답", null),
                InterviewTurn.of(7L, 1, "user", "answer", "추가 질문", 0),
                InterviewTurn.of(7L, 2, "system", "note", InterviewService.TAKEOVER_NOTE, null));
        when(interviewService.claim(eq("b"), eq(ALL), eq(false))).thenReturn(Optional.of(
                InterviewClaimResponse.of(question(), turns, List.of()).withPlacement(false, "a/b", true, 2)));

        var body = controller.claim("b", null, true, from(REMOTE)).getBody();

        assertThat(body.takeover()).isTrue();
        verify(stream).pushNote(7L, 2, InterviewService.TAKEOVER_NOTE);
    }

    @Test
    void persistent_takeover_without_a_new_note_pushes_nothing() {
        // 이어받은 턴이 재기동으로 재큐된 뒤의 claim: takeover는 남은 상태로 참이지만 이번 claim은 안내를 남기지 않았다.
        // 마지막 note는 재기동 안내라 그것으로 찾으면 엉뚱한 글을 이어받기 안내로 밀게 된다.
        List<InterviewTurn> turns = List.of(
                InterviewTurn.of(7L, 0, "assistant", "question", "첫 답", null),
                InterviewTurn.of(7L, 1, "user", "answer", "추가 질문", 0),
                InterviewTurn.of(7L, 2, "system", "note", InterviewService.TAKEOVER_NOTE, null),
                InterviewTurn.of(7L, 3, "system", "note", "인터뷰 서비스가 다시 시작돼 이 단계를 다시 진행합니다.", null));
        when(interviewService.claim(eq("b"), eq(ALL), eq(false))).thenReturn(Optional.of(
                InterviewClaimResponse.of(question(), turns, List.of()).withPlacement(false, "a/b", true, null)));

        var body = controller.claim("b", null, true, from(REMOTE)).getBody();

        assertThat(body.takeover()).isTrue();
        verify(stream, never()).pushNote(anyLong(), anyInt(), anyString());
    }

    @Test
    void ordinary_claim_pushes_no_note() {
        List<InterviewTurn> turns = List.of(InterviewTurn.of(7L, 0, "system", "note", "참조 repo 변경: 없음", null));
        when(interviewService.claim(eq("w1"), eq(ALL), eq(true))).thenReturn(Optional.of(
                InterviewClaimResponse.of(question(), turns, List.of()).withPlacement(true, "a/b", false, null)));

        controller.claim("w1", null, null, from("127.0.0.1"));

        verify(stream, never()).pushNote(anyLong(), anyInt(), anyString());
    }

    @Test
    void takeover_note_push_failure_does_not_break_the_claim() {
        // claim 트랜잭션은 이미 커밋됐다 — 안내를 못 밀어도 응답은 나가야 세션이 RUNNING에 묶이지 않는다
        List<InterviewTurn> turns = List.of(InterviewTurn.of(7L, 3, "system", "note", InterviewService.TAKEOVER_NOTE, null));
        when(interviewService.claim(eq("b"), eq(ALL), eq(false))).thenReturn(Optional.of(
                InterviewClaimResponse.of(question(), turns, List.of()).withPlacement(false, "a/b", true, 3)));
        doThrow(new RuntimeException("boom")).when(stream).pushNote(anyLong(), anyInt(), anyString());

        var res = controller.claim("b", null, true, from(REMOTE));

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody().takeover()).isTrue();
    }

    // ── 원격 DB 도구: 세션 단위 읽기 전용 토큰 (스펙 2026-12-18 §5.7) ──────────────────────────────

    @Test
    void remote_claim_with_db_gets_token_not_password() throws Exception {
        controller.setSessionDbMcpTokens(sessionTokens);
        serviceEchoes("w1", ALL, false);
        when(db.resolveForClaim(List.of(7L))).thenReturn(
                new DbConnectionService.ClaimDb(List.of(REF), List.of("참고 안내")));
        when(sessionTokens.issue(7L)).thenReturn("tok-plain");

        var body = controller.claim("w1", null, true, from(REMOTE)).getBody();

        assertThat(body.dbConnections()).isEmpty();
        assertThat(body.dbNotices()).containsExactly("참고 안내");
        assertThat(body.writableDbConnections()).isEmpty();
        assertThat(body.dbMcp()).isNotNull();
        assertThat(body.dbMcp().token()).isEqualTo("tok-plain");
        assertThat(body.dbMcp().connections()).containsExactly(
                new InterviewClaimResponse.RemoteDbRef(7L, "db-7", "운영 (MySQL)", "MYSQL"));
        String json = new ObjectMapper().findAndRegisterModules().writeValueAsString(body);
        assertThat(json).doesNotContain("s3cr3t-PW-9").doesNotContain("db.example.test").doesNotContain("dbuser");
    }

    @Test
    void remote_claim_forces_writable_connections_empty() {
        controller.setSessionDbMcpTokens(sessionTokens);
        when(interviewService.claim(eq("w1"), eq(ALL), eq(false))).thenReturn(Optional.of(
                InterviewClaimResponse.of(question(), List.of(), List.of())
                        .withPlacement(false, "a/b", false, null).withWritableDbConnections(List.of("운영 (MySQL)"))));
        when(db.resolveForClaim(List.of(7L))).thenReturn(new DbConnectionService.ClaimDb(List.of(REF), List.of()));
        when(sessionTokens.issue(7L)).thenReturn("tok");

        assertThat(controller.claim("w1", null, true, from(REMOTE)).getBody().writableDbConnections()).isEmpty();
    }

    @Test
    void remote_claim_without_db_ids_gets_no_token() {
        controller.setSessionDbMcpTokens(sessionTokens);
        InterviewSession s = question();
        s.setDbConnectionIds(new ArrayList<>());
        when(interviewService.claim(eq("w1"), eq(ALL), eq(false))).thenReturn(Optional.of(
                InterviewClaimResponse.of(s, List.of(), List.of()).withPlacement(false, "a/b", false, null)));

        var body = controller.claim("w1", null, true, from(REMOTE)).getBody();

        assertThat(body.dbMcp()).isNull();
        verifyNoInteractions(sessionTokens);
    }

    @Test
    void remote_claim_with_no_resolvable_ref_gets_no_token_but_keeps_notices() {
        controller.setSessionDbMcpTokens(sessionTokens);
        serviceEchoes("w1", ALL, false);
        when(db.resolveForClaim(List.of(7L))).thenReturn(
                new DbConnectionService.ClaimDb(List.of(), List.of("DB 연결 #7를 사용할 수 없습니다")));

        var body = controller.claim("w1", null, true, from(REMOTE)).getBody();

        assertThat(body.dbMcp()).isNull();
        assertThat(body.dbNotices()).containsExactly("DB 연결 #7를 사용할 수 없습니다");
        verifyNoInteractions(sessionTokens);
    }

    @Test
    void token_issue_failure_still_claims_without_db_tools() {
        controller.setSessionDbMcpTokens(sessionTokens);
        serviceEchoes("w1", ALL, false);
        when(db.resolveForClaim(List.of(7L))).thenReturn(new DbConnectionService.ClaimDb(List.of(REF), List.of()));
        when(sessionTokens.issue(7L)).thenThrow(new IllegalStateException("boom"));

        var res = controller.claim("w1", null, true, from(REMOTE));

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody().dbMcp()).isNull();
        assertThat(res.getBody().dbConnections()).isEmpty();
        assertThat(res.getBody().dbNotices()).containsExactly("DB 접속정보를 불러오지 못해 DB 도구 없이 답합니다");
    }

    @Test
    void loopback_claim_gets_no_remote_token() {
        controller.setSessionDbMcpTokens(sessionTokens);
        serviceEchoes("w1", ALL, true);
        when(db.resolveForClaim(List.of(7L))).thenReturn(new DbConnectionService.ClaimDb(List.of(REF), List.of()));

        var body = controller.claim("w1", null, null, from("127.0.0.1")).getBody();

        assertThat(body.dbMcp()).isNull();
        assertThat(body.dbConnections()).containsExactly(REF);
        verifyNoInteractions(sessionTokens);
    }
}
