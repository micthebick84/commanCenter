package com.hamonsoft.netismaker.service;

import com.hamonsoft.netismaker.dto.InterviewClaimResponse;
import com.hamonsoft.netismaker.dto.WorkerQuestionRequest;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.InterviewStatus;
import com.hamonsoft.netismaker.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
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
        when(sessionRepo.findClaimableForUpdateSkipLocked(any(), any())).thenReturn(List.of(s));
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
}
