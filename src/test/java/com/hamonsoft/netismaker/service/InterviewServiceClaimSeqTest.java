package com.hamonsoft.netismaker.service;

import com.hamonsoft.netismaker.dto.InterviewClaimResponse;
import com.hamonsoft.netismaker.dto.WorkerQuestionRequest;
import com.hamonsoft.netismaker.entity.InterviewKind;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.InterviewStatus;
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

    @Test
    void takeover_clears_the_claude_session_and_appends_the_note_before_loading_turns() {
        InterviewSession s = session(6L, InterviewStatus.QUEUED, null, 3);
        s.setClaudeSessionId("c1");
        s.setPinnedWorkerId("a");
        claimable(s);
        when(turnRepo.findMaxSeq(6L)).thenReturn(4);

        InterviewClaimResponse resp = service.claim("b", EnumSet.allOf(InterviewKind.class), false).orElseThrow();

        assertThat(resp.takeover()).isTrue();
        assertThat(resp.claudeSessionId()).isNull();
        assertThat(resp.sameHost()).isFalse();
        assertThat(resp.localKey()).isEqualTo("owner/repo");
        assertThat(s.getClaudeSessionId()).isNull();
        assertThat(s.getPinnedWorkerId()).isEqualTo("b");
        assertThat(s.getWorkerId()).isEqualTo("b");
        InOrder order = inOrder(turnRepo);
        order.verify(turnRepo).save(argThat(t -> t.getSeq() == 5 && "system".equals(t.getRole())
                && "note".equals(t.getKind()) && InterviewService.TAKEOVER_NOTE.equals(t.getContent())));
        order.verify(turnRepo).findBySessionIdOrderBySeqAsc(6L);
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
