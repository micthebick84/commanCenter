package com.hamonsoft.netismaker.service;

import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.InterviewStatus;
import com.hamonsoft.netismaker.repository.InterviewSessionRepository;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.OffsetDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class InterviewStaleRecoveryJobTest {

    private final InterviewSessionRepository sessionRepo = mock(InterviewSessionRepository.class);
    private final InterviewService interviewService = mock(InterviewService.class);
    private final InterviewStreamService stream = mock(InterviewStreamService.class);

    /** fail()은 이제 실패 노트를 함께 돌려준다 — 스윕이 그 노트를 SSE로 밀기 때문. */
    @org.junit.jupiter.api.BeforeEach
    void stubFailOutcome() {
        when(interviewService.fail(any(), any(), any())).thenAnswer(i -> new InterviewService.FailOutcome(
                null,
                com.hamonsoft.netismaker.entity.InterviewTurn.of(
                        i.getArgument(0), 0, "system", "note", "인터뷰 실패: " + i.getArgument(2), null)));
    }

    private InterviewStaleRecoveryJob job() {
        InterviewStaleRecoveryJob j = new InterviewStaleRecoveryJob(sessionRepo, interviewService, stream);
        ReflectionTestUtils.setField(j, "idleTtlMinutes", 1440);
        ReflectionTestUtils.setField(j, "staleRunningMinutes", 60);
        ReflectionTestUtils.setField(j, "runningDeadSeconds", 180);
        ReflectionTestUtils.setField(j, "queuedTtlMinutes", 60L);
        // 기동 유예를 지나 1b(heartbeat 두절) 스윕이 활성인 상태를 기본으로 한다.
        ReflectionTestUtils.setField(j, "startedAt", OffsetDateTime.now().minusHours(1));
        return j;
    }

    /** 방금 부팅한 잡 — 1b 기동 유예 검증용. */
    private InterviewStaleRecoveryJob freshlyBootedJob() {
        InterviewStaleRecoveryJob j = job();
        ReflectionTestUtils.setField(j, "startedAt", OffsetDateTime.now());
        return j;
    }

    private InterviewSession session(long id, InterviewStatus status, OffsetDateTime claimedAt,
                                     OffsetDateTime lastActivity) {
        InterviewSession s = InterviewSession.create("o/r", "main", "T", "d", "u1", List.of(), "claude-opus-4-8", "high");
        ReflectionTestUtils.setField(s, "id", id);
        s.setStatus(status);
        s.setClaimedAt(claimedAt);
        s.setLastActivityAt(lastActivity);
        return s;
    }

    @Test
    void running_with_stale_claimed_at_is_failed() {
        OffsetDateTime old = OffsetDateTime.now().minusMinutes(120);
        InterviewSession s = session(1L, InterviewStatus.RUNNING, old, old);
        when(sessionRepo.findStaleRunning(any())).thenReturn(List.of(s));
        when(sessionRepo.findIdleAwaitingInput(any())).thenReturn(List.of());

        job().recover();

        verify(interviewService).fail(eq(1L), eq("stale-recovery"), contains("초과"));
        // 사유 노트가 터미널 status보다 먼저 나가야 한다 — 프론트는 FAILED를 받는 즉시 스트림을 닫는다.
        InOrder order = inOrder(stream);
        order.verify(stream).pushNote(eq(1L), eq(0), contains("초과"));
        order.verify(stream).pushStatus(1L, InterviewStatus.FAILED);
        order.verify(stream).finish(1L);
    }

    @Test
    void running_with_dead_heartbeat_is_requeued_not_failed() {
        // heartbeat(lastActivityAt) 두절 = 워커 사망 — 실패가 아니라 대기로 되돌린다(스펙 2026-12-18 §5.3).
        OffsetDateTime deadActivity = OffsetDateTime.now().minusMinutes(10);
        InterviewSession s = session(8L, InterviewStatus.RUNNING, OffsetDateTime.now().minusMinutes(5), deadActivity);
        when(sessionRepo.findStaleRunning(any())).thenReturn(List.of());
        when(sessionRepo.findDeadRunning(any())).thenReturn(List.of(s));
        when(sessionRepo.findIdleAwaitingInput(any())).thenReturn(List.of());
        when(interviewService.requeueDead(8L)).thenReturn(java.util.Optional.of(new InterviewService.RestartOutcome(
                s, com.hamonsoft.netismaker.entity.InterviewTurn.of(8L, 3, "system", "note", "다시 대기", null), true)));

        job().recover();

        verify(interviewService).requeueDead(8L);
        verify(interviewService, never()).fail(any(), any(), any());
        InOrder order = inOrder(stream);
        order.verify(stream).pushNote(8L, 3, "다시 대기");
        order.verify(stream).pushStatus(8L, InterviewStatus.QUEUED);
        verify(stream, never()).finish(8L);
    }

    @Test
    void dead_heartbeat_with_exhausted_requeues_is_failed() {
        OffsetDateTime deadActivity = OffsetDateTime.now().minusMinutes(10);
        InterviewSession s = session(10L, InterviewStatus.RUNNING, OffsetDateTime.now().minusMinutes(5), deadActivity);
        when(sessionRepo.findStaleRunning(any())).thenReturn(List.of());
        when(sessionRepo.findDeadRunning(any())).thenReturn(List.of(s));
        when(sessionRepo.findIdleAwaitingInput(any())).thenReturn(List.of());
        when(interviewService.requeueDead(10L)).thenReturn(java.util.Optional.of(new InterviewService.RestartOutcome(
                s, com.hamonsoft.netismaker.entity.InterviewTurn.of(10L, 4, "system", "note", "인터뷰 실패: 소진", null), false)));

        job().recover();

        InOrder order = inOrder(stream);
        order.verify(stream).pushNote(10L, 4, "인터뷰 실패: 소진");
        order.verify(stream).pushStatus(10L, InterviewStatus.FAILED);
        order.verify(stream).finish(10L);
    }

    @Test
    void dead_heartbeat_no_longer_running_is_skipped() {
        OffsetDateTime deadActivity = OffsetDateTime.now().minusMinutes(10);
        InterviewSession s = session(11L, InterviewStatus.RUNNING, OffsetDateTime.now().minusMinutes(5), deadActivity);
        when(sessionRepo.findStaleRunning(any())).thenReturn(List.of());
        when(sessionRepo.findDeadRunning(any())).thenReturn(List.of(s));
        when(sessionRepo.findIdleAwaitingInput(any())).thenReturn(List.of());
        when(interviewService.requeueDead(11L)).thenReturn(java.util.Optional.empty());

        job().recover();

        verifyNoInteractions(stream);
    }

    @Test
    void session_matching_both_running_sweeps_is_failed_only_once() {
        // wall-clock과 heartbeat 두절 후보가 겹치면 1a에서 처리하고 1b는 스킵해야 한다.
        OffsetDateTime old = OffsetDateTime.now().minusMinutes(120);
        InterviewSession s = session(9L, InterviewStatus.RUNNING, old, old);
        when(sessionRepo.findStaleRunning(any())).thenReturn(List.of(s));
        when(sessionRepo.findDeadRunning(any())).thenReturn(List.of(s));
        when(sessionRepo.findIdleAwaitingInput(any())).thenReturn(List.of());

        job().recover();

        verify(interviewService, times(1)).fail(eq(9L), any(), any());
        verify(interviewService, never()).requeueDead(9L);
    }

    @Test
    void dead_running_sweep_is_suppressed_during_boot_grace() {
        // API 재기동 직후엔 다운타임 동안 실패한 heartbeat 때문에 last_activity_at이 낡아 있다 —
        // 살아있는 워커의 RUNNING 인터뷰를 오살하지 않도록 부팅 후 runningDeadSeconds 동안 1b를 쉰다.
        when(sessionRepo.findStaleRunning(any())).thenReturn(List.of());
        when(sessionRepo.findIdleAwaitingInput(any())).thenReturn(List.of());

        freshlyBootedJob().recover();

        verify(sessionRepo, never()).findDeadRunning(any());
        verify(interviewService, never()).fail(any(), any(), any());
        // 유예는 1b에만 적용 — idle/queued 스윕은 부팅 직후에도 돈다.
        verify(sessionRepo).findIdleAwaitingInput(any());
        verify(sessionRepo).findStaleQueued(any());
    }

    @Test
    void dead_running_cutoff_honors_running_dead_seconds() {
        when(sessionRepo.findStaleRunning(any())).thenReturn(List.of());
        when(sessionRepo.findDeadRunning(any())).thenReturn(List.of());
        when(sessionRepo.findIdleAwaitingInput(any())).thenReturn(List.of());

        OffsetDateTime before = OffsetDateTime.now();
        job().recover();
        OffsetDateTime after = OffsetDateTime.now();

        org.mockito.ArgumentCaptor<OffsetDateTime> cutoff =
                org.mockito.ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(sessionRepo).findDeadRunning(cutoff.capture());
        org.assertj.core.api.Assertions.assertThat(cutoff.getValue())
                .isAfterOrEqualTo(before.minusSeconds(180))
                .isBeforeOrEqualTo(after.minusSeconds(180));
    }

    @Test
    void awaiting_input_past_idle_ttl_is_expired() {
        OffsetDateTime old = OffsetDateTime.now().minusMinutes(2000);
        InterviewSession s = session(2L, InterviewStatus.AWAITING_INPUT, null, old);
        when(sessionRepo.findStaleRunning(any())).thenReturn(List.of());
        when(sessionRepo.findIdleAwaitingInput(any())).thenReturn(List.of(s));

        job().recover();

        verify(interviewService).expire(eq(2L), contains("idle"));
        verify(stream).pushStatus(2L, InterviewStatus.EXPIRED);
        verify(stream).finish(2L);
    }

    @Test
    void queued_past_ttl_is_expired() {
        // 인터뷰 서비스가 죽어 있으면 세션이 QUEUED에 무기한 체류 — TTL 스윕이 만료시켜야 한다.
        OffsetDateTime old = OffsetDateTime.now().minusMinutes(120);
        InterviewSession s = session(5L, InterviewStatus.QUEUED, null, old);
        when(sessionRepo.findStaleRunning(any())).thenReturn(List.of());
        when(sessionRepo.findIdleAwaitingInput(any())).thenReturn(List.of());
        when(sessionRepo.findStaleQueued(any())).thenReturn(List.of(s));

        job().recover();

        verify(interviewService).expire(eq(5L), contains("인터뷰대기"));
        verify(stream).pushStatus(5L, InterviewStatus.EXPIRED);
        verify(stream).finish(5L);
    }

    @Test
    void fresh_queued_is_untouched_and_cutoff_honors_ttl() {
        // 신선한 QUEUED는 후보 조회에 안 잡힌다 — 스윕은 아무것도 하지 않아야 하고,
        // 후보 조회 cutoff는 now - queuedTtlMinutes(60분)여야 한다.
        when(sessionRepo.findStaleRunning(any())).thenReturn(List.of());
        when(sessionRepo.findIdleAwaitingInput(any())).thenReturn(List.of());
        when(sessionRepo.findStaleQueued(any())).thenReturn(List.of());

        OffsetDateTime before = OffsetDateTime.now();
        job().recover();
        OffsetDateTime after = OffsetDateTime.now();

        org.mockito.ArgumentCaptor<OffsetDateTime> cutoff =
                org.mockito.ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(sessionRepo).findStaleQueued(cutoff.capture());
        org.assertj.core.api.Assertions.assertThat(cutoff.getValue())
                .isAfterOrEqualTo(before.minusMinutes(60))
                .isBeforeOrEqualTo(after.minusMinutes(60));
        verify(interviewService, never()).expire(any(), any());
        verifyNoInteractions(stream);
    }

    @Test
    void one_conflicting_queued_session_does_not_abort_the_sweep() {
        // 스윕 조회와 전이 사이에 claim이 선점하면 expire가 conflict를 던진다 — 다음 세션은 계속.
        OffsetDateTime old = OffsetDateTime.now().minusMinutes(120);
        InterviewSession a = session(6L, InterviewStatus.QUEUED, null, old);
        InterviewSession b = session(7L, InterviewStatus.QUEUED, null, old);
        when(sessionRepo.findStaleRunning(any())).thenReturn(List.of());
        when(sessionRepo.findIdleAwaitingInput(any())).thenReturn(List.of());
        when(sessionRepo.findStaleQueued(any())).thenReturn(List.of(a, b));
        doThrow(TaskException.conflict("이미 인터뷰중")).when(interviewService).expire(eq(6L), any());

        job().recover();

        verify(interviewService).expire(eq(7L), any()); // 두 번째 세션도 처리됨
        verify(stream, never()).pushStatus(eq(6L), any());
        verify(stream).pushStatus(7L, InterviewStatus.EXPIRED);
    }

    @Test
    void one_failing_session_does_not_abort_the_sweep() {
        OffsetDateTime old = OffsetDateTime.now().minusMinutes(120);
        InterviewSession a = session(1L, InterviewStatus.RUNNING, old, old);
        InterviewSession b = session(3L, InterviewStatus.RUNNING, old, old);
        when(sessionRepo.findStaleRunning(any())).thenReturn(List.of(a, b));
        when(sessionRepo.findIdleAwaitingInput(any())).thenReturn(List.of());
        doThrow(new RuntimeException("boom")).when(interviewService).fail(eq(1L), any(), any());

        job().recover();

        verify(interviewService).fail(eq(3L), any(), any()); // 두 번째 세션도 처리됨
    }
}
