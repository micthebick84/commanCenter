package com.hamonsoft.netismaker.service;

import com.hamonsoft.netismaker.dto.InterviewClaimResponse;
import com.hamonsoft.netismaker.dto.WorkerQuestionRequest;
import com.hamonsoft.netismaker.entity.InterviewKind;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.InterviewStatus;
import com.hamonsoft.netismaker.entity.InterviewTurn;
import com.hamonsoft.netismaker.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * claim 순번(claim_seq)·고정 워커(pinned_worker_id)와 지난 claim의 늦은 보고 거르기 — 스펙 2026-12-18 §5.2~§5.3.
 * 구성은 {@link InterviewServiceRestartTest}와 같다.
 */
class InterviewServiceClaimSeqTest {

    InterviewSessionRepository sessionRepo;
    InterviewTurnRepository turnRepo;
    InterviewService service;

    @BeforeEach
    void setUp() {
        sessionRepo = mock(InterviewSessionRepository.class);
        turnRepo = mock(InterviewTurnRepository.class);
        service = new InterviewService(sessionRepo, turnRepo, mock(InterviewPlanRepository.class),
                mock(TaskRepository.class), mock(TaskAnalysisRepository.class),
                mock(TaskStatusHistoryRepository.class), mock(TaskAttachmentRepository.class),
                mock(AttachmentStorage.class), mock(TaskStageUsageRepository.class),
                mock(QuestionAttachmentRepository.class),
                new InterviewWorkPaths(System.getProperty("user.home") + "/netis-maker/interviews"));
        when(sessionRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(turnRepo.save(any())).thenAnswer(i -> i.getArgument(0));
    }

    private InterviewSession session(long id, InterviewStatus status, String workerId, int claimSeq) {
        InterviewSession s = InterviewSession.create("owner/repo", "main", "T", "d", "u1",
                List.of(), "claude-opus-4-8", "high");
        ReflectionTestUtils.setField(s, "id", id);
        s.setStatus(status);
        s.setWorkerId(workerId);
        s.setClaimSeq(claimSeq);
        when(sessionRepo.findByIdForUpdate(id)).thenReturn(Optional.of(s));
        return s;
    }

    private static WorkerQuestionRequest question() {
        return new WorkerQuestionRequest("답", "sess", "question", new BigDecimal("0.01"),
                null, null, null, null, null, null);
    }

    @Test
    void claim_increments_seq_and_pins_worker() {
        InterviewSession s = session(1L, InterviewStatus.QUEUED, null, 0);
        when(sessionRepo.findClaimableForUpdateSkipLocked(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any())).thenReturn(List.of(s));
        when(turnRepo.findBySessionIdOrderBySeqAsc(1L)).thenReturn(List.of());

        Optional<InterviewClaimResponse> resp = service.claim("w1");

        assertThat(resp).isPresent();
        assertThat(resp.get().claimSeq()).isEqualTo(1);
        assertThat(s.getClaimSeq()).isEqualTo(1);
        assertThat(s.getPinnedWorkerId()).isEqualTo("w1");
    }

    @Test
    void claim_clears_the_previous_turns_db_mcp_token_hash() {
        // 원격 PC가 앞 턴에 받은 토큰은 이번 claim(루프백이든 토큰 없는 원격이든)이 RUNNING으로 되돌릴 때 무효여야 한다 (스펙 §5.7 — 수명은 그 턴)
        InterviewSession s = session(1L, InterviewStatus.QUEUED, null, 0);
        s.setDbMcpTokenHash("0".repeat(64));
        when(sessionRepo.findClaimableForUpdateSkipLocked(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any())).thenReturn(List.of(s));
        when(turnRepo.findBySessionIdOrderBySeqAsc(1L)).thenReturn(List.of());

        service.claim("w1");

        assertThat(s.getDbMcpTokenHash()).isNull();
    }

    @Test
    void an_old_remote_token_does_not_authenticate_after_a_new_claim() {
        InterviewSession s = session(1L, InterviewStatus.RUNNING, "remote", 1);
        var tokens = new com.hamonsoft.netismaker.dbmcp.SessionDbMcpTokens(sessionRepo);
        when(sessionRepo.setDbMcpTokenHashIfRunning(eq(1L), any())).thenAnswer(i -> {
            s.setDbMcpTokenHash(i.getArgument(1));
            return 1;
        });
        when(sessionRepo.findByDbMcpTokenHash(any())).thenAnswer(i ->
                i.getArgument(0).equals(s.getDbMcpTokenHash()) ? Optional.of(s) : Optional.empty());
        String old = tokens.issue(1L);
        assertThat(tokens.authenticate(old)).isPresent();
        s.setStatus(InterviewStatus.QUEUED); // 턴이 끝나고 다음 질문이 들어와 다시 대기

        when(sessionRepo.findClaimableForUpdateSkipLocked(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any())).thenReturn(List.of(s));
        when(turnRepo.findBySessionIdOrderBySeqAsc(1L)).thenReturn(List.of());
        service.claim("local"); // 토큰을 새로 싣지 않는 claim

        assertThat(s.getStatus()).isEqualTo(InterviewStatus.RUNNING);
        assertThat(tokens.authenticate(old)).isEmpty();
    }

    @Test
    void report_with_stale_claim_seq_is_409() {
        session(2L, InterviewStatus.RUNNING, "w1", 2);

        assertThatThrownBy(() -> service.recordQuestion(2L, "w1", 1, question()))
                .isInstanceOfSatisfying(TaskException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.getMessage()).contains("지난 claim의 보고입니다").contains("현재 2");
                });
    }

    @Test
    void report_with_current_claim_seq_is_accepted() {
        session(2L, InterviewStatus.RUNNING, "w1", 2);

        service.recordQuestion(2L, "w1", 2, question());
    }

    @Test
    void report_without_claim_seq_is_accepted() {
        InterviewSession s = session(2L, InterviewStatus.RUNNING, "w1", 2);

        service.recordQuestion(2L, "w1", null, question()); // 옛 인터뷰 서비스는 순번을 보내지 않는다

        assertThat(s.getStatus()).isEqualTo(InterviewStatus.AWAITING_INPUT);
    }

    @Test
    void heartbeat_with_stale_claim_seq_is_409() {
        session(3L, InterviewStatus.RUNNING, "w1", 4);

        assertThatThrownBy(() -> service.heartbeat(3L, "w1", 3))
                .isInstanceOfSatisfying(TaskException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    void fail_with_stale_claim_seq_is_409() {
        session(4L, InterviewStatus.RUNNING, "w1", 4);

        assertThatThrownBy(() -> service.failFromWorker(4L, "w1", 3, "사유"))
                .isInstanceOfSatisfying(TaskException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    void heartbeat_on_queued_session_is_409() {
        InterviewSession s = session(5L, InterviewStatus.QUEUED, null, 1);

        assertThatThrownBy(() -> service.heartbeat(5L, "w1", null))
                .isInstanceOfSatisfying(TaskException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(s.getStatus()).isEqualTo(InterviewStatus.QUEUED);
    }

    // ── 종류·고정·이어받기 (스펙 2026-12-18 §5.2~§5.3) — 후보 조건 자체는 InterviewClaimPinningIntegrationTest(실 Postgres)가 본다 ──

    private static final Instant T0 = Instant.parse("2026-12-18T00:00:00Z");

    private void claimable(InterviewSession s) {
        when(sessionRepo.findClaimableForUpdateSkipLocked(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any()))
                .thenReturn(List.of(s));
        when(turnRepo.findBySessionIdOrderBySeqAsc(s.getId())).thenReturn(List.of());
    }

    @Test
    void query_gets_kinds_worker_same_host_and_the_takeover_window() {
        when(sessionRepo.findClaimableForUpdateSkipLocked(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any()))
                .thenReturn(List.of());
        service.setClock(Clock.fixed(T0, ZoneOffset.UTC)); // 기동 = 지금 → 기동 유예 중

        service.claim("b", EnumSet.of(InterviewKind.QUESTION), false);

        verify(sessionRepo).findClaimableForUpdateSkipLocked(any(), eq(EnumSet.of(InterviewKind.QUESTION)), eq("b"),
                eq(false), eq(false), eq(OffsetDateTime.ofInstant(T0.minus(Duration.ofMinutes(10)), ZoneOffset.UTC)), any());

        // 기동 10분 뒤부터 이어받기를 허용한다. null·빈 종류는 전부
        ReflectionTestUtils.setField(service, "startedAt", T0.minus(Duration.ofMinutes(10)));
        service.claim("b", null, true);
        service.claim("b", EnumSet.noneOf(InterviewKind.class), true);

        verify(sessionRepo, times(2)).findClaimableForUpdateSkipLocked(any(), eq(EnumSet.allOf(InterviewKind.class)),
                eq("b"), eq(true), eq(true), any(), any());
    }

    @Test
    void legacy_one_arg_claim_is_same_host_with_all_kinds() {
        when(sessionRepo.findClaimableForUpdateSkipLocked(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any()))
                .thenReturn(List.of());

        service.claim("w1");

        verify(sessionRepo).findClaimableForUpdateSkipLocked(any(), eq(EnumSet.allOf(InterviewKind.class)), eq("w1"),
                eq(true), anyBoolean(), any(), any());
    }

    /** 질문 세션(QUEUED) — 이어받기는 질문 세션만이다. */
    private InterviewSession questionSession(long id, String claudeSessionId, String pinnedWorkerId) {
        InterviewSession s = InterviewSession.createQuestion("owner/repo", "main", "T", "질문?", "u1",
                List.of(), "claude-opus-5-5", "high");
        ReflectionTestUtils.setField(s, "id", id);
        s.setClaudeSessionId(claudeSessionId);
        s.setPinnedWorkerId(pinnedWorkerId);
        when(sessionRepo.findClaimableForUpdateSkipLocked(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any()))
                .thenReturn(List.of(s));
        return s;
    }

    /** Claude가 한 번 답하고 사용자가 이어 물은 문답. */
    private static List<InterviewTurn> answeredOnce(long sessionId) {
        return List.of(InterviewTurn.of(sessionId, 0, "assistant", "question", "첫 답", null),
                InterviewTurn.of(sessionId, 1, "user", "answer", "추가 질문", 0));
    }

    @Test
    void takeover_clears_the_claude_session_and_appends_the_note_before_loading_turns() {
        InterviewSession s = questionSession(6L, "c1", "a");
        when(turnRepo.findMaxSeq(6L)).thenReturn(1);
        List<InterviewTurn> turns = new java.util.ArrayList<>(answeredOnce(6L));
        turns.add(InterviewTurn.of(6L, 2, "system", "note", InterviewService.TAKEOVER_NOTE, null));
        when(turnRepo.findBySessionIdOrderBySeqAsc(6L)).thenReturn(turns);

        InterviewClaimResponse resp = service.claim("b", EnumSet.allOf(InterviewKind.class), false).orElseThrow();

        assertThat(resp.takeover()).isTrue();
        assertThat(resp.takeoverNoteSeq()).isEqualTo(2);
        assertThat(resp.claudeSessionId()).isNull();
        assertThat(resp.sameHost()).isFalse();
        assertThat(resp.localKey()).isEqualTo("owner/repo");
        assertThat(s.getClaudeSessionId()).isNull();
        assertThat(s.getPinnedWorkerId()).isEqualTo("b");
        assertThat(s.getWorkerId()).isEqualTo("b");
        InOrder order = inOrder(turnRepo);
        order.verify(turnRepo).save(argThat(t -> t.getSeq() == 2 && "system".equals(t.getRole())
                && "note".equals(t.getKind()) && InterviewService.TAKEOVER_NOTE.equals(t.getContent())));
        order.verify(turnRepo).findBySessionIdOrderBySeqAsc(6L);
    }

    @Test
    void requeued_takeover_stays_a_takeover_without_a_second_note() {
        // 이어받은 턴이 첫 보고 전에 재큐됐다(재기동): 대화 id는 비어 있고 고정은 이어받은 워커, 끝에는 재기동 안내.
        // 다시 claim해도 takeover여야 러너가 첫 질문을 다시 묻지 않는다 — 같은 워커든 다른 워커든. 안내는 다시 남기지 않는다.
        List<InterviewTurn> turns = new java.util.ArrayList<>(answeredOnce(10L));
        turns.add(InterviewTurn.of(10L, 2, "system", "note", InterviewService.TAKEOVER_NOTE, null));
        turns.add(InterviewTurn.of(10L, 3, "system", "note", "인터뷰 서비스가 다시 시작돼 이 단계를 다시 진행합니다.", null));
        when(turnRepo.findBySessionIdOrderBySeqAsc(10L)).thenReturn(turns);

        for (String worker : List.of("b", "c")) {
            InterviewSession s = questionSession(10L, null, "b");
            InterviewClaimResponse resp = service.claim(worker, EnumSet.allOf(InterviewKind.class), false).orElseThrow();

            assertThat(resp.takeover()).as(worker).isTrue();
            assertThat(resp.takeoverNoteSeq()).as(worker).isNull();
            assertThat(resp.claudeSessionId()).as(worker).isNull();
            assertThat(s.getPinnedWorkerId()).isEqualTo(worker);
        }
        verify(turnRepo, never()).save(any());
    }

    @Test
    void question_without_a_claude_answer_is_not_a_takeover() {
        // 첫 턴이 Claude 답 없이 끊겨 재큐된 질문 세션(대화 id 없음, 고정은 남음) — description으로 새로 시작하는 것이 맞다
        questionSession(11L, null, "a");
        when(turnRepo.findBySessionIdOrderBySeqAsc(11L)).thenReturn(List.of(
                InterviewTurn.of(11L, 0, "system", "note", "인터뷰 서비스가 다시 시작돼 이 단계를 다시 진행합니다.", null)));

        InterviewClaimResponse resp = service.claim("b", EnumSet.allOf(InterviewKind.class), false).orElseThrow();

        assertThat(resp.takeover()).isFalse();
        assertThat(resp.takeoverNoteSeq()).isNull();
        verify(turnRepo, never()).save(any());
    }

    @Test
    void takeover_state_is_question_only() {
        InterviewSession interview = session(12L, InterviewStatus.QUEUED, null, 2);
        interview.setPinnedWorkerId("a");
        when(sessionRepo.findClaimableForUpdateSkipLocked(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any()))
                .thenReturn(List.of(interview));
        when(turnRepo.findBySessionIdOrderBySeqAsc(12L)).thenReturn(answeredOnce(12L));

        assertThat(service.claim("b", EnumSet.allOf(InterviewKind.class), false).orElseThrow().takeover()).isFalse();
    }

    @Test
    void same_pinned_worker_resumes_without_takeover() {
        InterviewSession s = session(7L, InterviewStatus.QUEUED, null, 3);
        s.setClaudeSessionId("c1");
        s.setPinnedWorkerId("a");
        claimable(s);

        InterviewClaimResponse resp = service.claim("a", EnumSet.allOf(InterviewKind.class), false).orElseThrow();

        assertThat(resp.takeover()).isFalse();
        assertThat(resp.claudeSessionId()).isEqualTo("c1");
        verify(turnRepo, never()).save(any());
    }

    @Test
    void legacy_unpinned_follow_up_and_first_turn_are_not_takeovers() {
        InterviewSession legacy = session(8L, InterviewStatus.QUEUED, null, 0);
        legacy.setClaudeSessionId("c1"); // 고정 칸 없음 = 배포 전 세션 — 같은 PC만 가져간다(쿼리)
        claimable(legacy);
        InterviewClaimResponse r1 = service.claim("b", EnumSet.allOf(InterviewKind.class), true).orElseThrow();
        assertThat(r1.takeover()).isFalse();
        assertThat(r1.claudeSessionId()).isEqualTo("c1");
        assertThat(r1.sameHost()).isTrue();

        InterviewSession first = session(9L, InterviewStatus.QUEUED, null, 1);
        first.setPinnedWorkerId("a"); // 첫 턴(대화 id 없음)은 누구나
        claimable(first);
        InterviewClaimResponse r2 = service.claim("b", EnumSet.allOf(InterviewKind.class), false).orElseThrow();
        assertThat(r2.takeover()).isFalse();
        assertThat(first.getPinnedWorkerId()).isEqualTo("b");
        verify(turnRepo, never()).save(any());
    }
}
