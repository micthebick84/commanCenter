package com.hamonsoft.netismaker.workrecord;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hamonsoft.netismaker.dto.TaskResponse;
import com.hamonsoft.netismaker.dto.WorkerResultRequest;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.repository.*;
import com.hamonsoft.netismaker.service.*;
import com.hamonsoft.netismaker.service.render.RenderTargetPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 직접 작업 카드는 워커·배포·수정·종료 경로의 어떤 요청도 받지 않는다 (설계 2026-12-26 §5.9). */
class DirectWorkGuardTest {

    private static final String OWNER = "user1";
    private static final String MESSAGE = "직접 작업 기록에는 쓸 수 없는 기능입니다";

    private TaskRepository taskRepo;
    private TaskStatusHistoryRepository historyRepo;
    private TaskAnalysisRepository analysisRepo;
    private TaskDesignRepository designRepo;
    private TaskFixRequestRepository fixRepo;
    private TaskStageUsageRepository stageUsageRepo;
    private TaskService taskService;
    private WorkerService workerService;
    private TaskCloseService closeService;
    private TaskFixService fixService;

    @BeforeEach
    void setUp() {
        taskRepo = mock(TaskRepository.class);
        historyRepo = mock(TaskStatusHistoryRepository.class);
        analysisRepo = mock(TaskAnalysisRepository.class);
        designRepo = mock(TaskDesignRepository.class);
        fixRepo = mock(TaskFixRequestRepository.class);
        stageUsageRepo = mock(TaskStageUsageRepository.class);
        taskService = new TaskService(taskRepo, analysisRepo, designRepo, historyRepo, mock(McpCatalogService.class),
                mock(RepoCatalogService.class), new ObjectMapper(), mock(InterviewService.class),
                mock(TaskAttachmentRepository.class), mock(AttachmentStorage.class), stageUsageRepo,
                mock(DbConnectionService.class), mock(TikaExtractionService.class), mock(RenderTargetPolicy.class),
                mock(ApplicationEventPublisher.class), mock(QuestionAttachmentRepository.class), 200);
        workerService = new WorkerService(taskRepo, analysisRepo, designRepo, mock(RepoCatalogRepository.class),
                historyRepo, stageUsageRepo, mock(WorkerHeartbeatRepository.class), mock(DeployLogStreamService.class),
                mock(InterviewSessionRepository.class), mock(InterviewPlanRepository.class));
        closeService = new TaskCloseService(taskRepo, historyRepo, mock(RepoCatalogRepository.class),
                new CloseArtifactProperties(false, null), new ClosePatchProperties(false, null), fixRepo, 3);
        fixService = new TaskFixService(taskRepo, historyRepo, fixRepo, 3);
    }

    private Task card(TaskStatus status) {
        Task t = Task.createDirectWork(1L, "widgets", "acme/widgets", "https://git.example.com/acme/widgets.git",
                "main", "T", "d", OWNER, TaskStatus.IMPLEMENTING, OffsetDateTime.now());
        ReflectionTestUtils.setField(t, "id", 42L);
        // DB가 허용하지 않는 상태도 넣는다 — 상태 검사를 통과하는 자리에서도 직접 작업 검사가 막는지 본다
        t.setStatus(status);
        when(taskRepo.findActiveByIdForUpdate(42L)).thenReturn(Optional.of(t));
        return t;
    }

    private DynamicTest refused(String name, TaskStatus status, Consumer<Long> call) {
        return DynamicTest.dynamicTest(name, () -> {
            setUp();
            Task t = card(status);

            assertThatThrownBy(() -> call.accept(42L))
                    .isInstanceOf(TaskException.class)
                    .hasMessage(MESSAGE)
                    .extracting(e -> ((TaskException) e).getStatus())
                    .isEqualTo(HttpStatus.CONFLICT);
            assertThat(t.getStatus()).isEqualTo(status);
            verify(taskRepo, never()).save(org.mockito.ArgumentMatchers.any());
            verifyNoInteractions(historyRepo, analysisRepo, designRepo, fixRepo, stageUsageRepo);
        });
    }

    @TestFactory
    Stream<DynamicTest> task_service_refuses_direct_work() {
        return Stream.of(
                refused("approve", TaskStatus.AWAITING_APPROVAL, id -> taskService.approve(id, "admin")),
                refused("approve with body", TaskStatus.COMPLETED, id -> taskService.approve(id, "admin", null)),
                refused("retry", TaskStatus.DESIGN_FAILED, id -> taskService.retry(id, OWNER, false)),
                refused("retryImplementation", TaskStatus.IMPLEMENTATION_FAILED,
                        id -> taskService.retryImplementation(id, "admin", null)),
                refused("deploy", TaskStatus.PR_CREATED, id -> taskService.deploy(id, "admin", null)),
                refused("redeploy", TaskStatus.DEPLOYED, id -> taskService.redeploy(id, "admin", null)),
                refused("undeploy", TaskStatus.DEPLOYED, id -> taskService.undeploy(id, "admin")),
                refused("approveDesign", TaskStatus.DESIGN_REVIEW, id -> taskService.approveDesign(id, "admin")),
                refused("rejectDesign", TaskStatus.DESIGN_REVIEW,
                        id -> taskService.rejectDesign(id, "admin", "feedback")));
    }

    @TestFactory
    Stream<DynamicTest> close_service_refuses_direct_work() {
        return Stream.of(
                refused("requestClose", TaskStatus.DEPLOYED, id -> closeService.requestClose(id, OWNER, false)),
                refused("withdraw", TaskStatus.CLOSE_REVIEW, id -> closeService.withdraw(id, OWNER, false)),
                refused("approve", TaskStatus.CLOSE_REVIEW, id -> closeService.approve(id, "admin")),
                refused("reject", TaskStatus.CLOSE_REVIEW, id -> closeService.reject(id, "admin", "reason")),
                refused("retry", TaskStatus.CLOSE_FAILED, id -> closeService.retry(id, "admin")),
                refused("cancel", TaskStatus.CLOSE_FAILED, id -> closeService.cancel(id, "admin")),
                refused("syncBase", TaskStatus.CLOSE_FAILED, id -> closeService.syncBase(id, "admin")),
                refused("skipArtifact", TaskStatus.CLOSE_FAILED, id -> closeService.skipArtifact(id, "admin", null)),
                refused("skipPatch", TaskStatus.CLOSE_FAILED, id -> closeService.skipPatch(id, "admin", null)));
    }

    @TestFactory
    Stream<DynamicTest> fix_service_refuses_direct_work() {
        return Stream.of(
                refused("request", TaskStatus.DEPLOYED, id -> fixService.request(id, OWNER, false, "body", null)),
                refused("withdraw", TaskStatus.FIX_REVIEW, id -> fixService.withdraw(id, OWNER, false)),
                refused("approve", TaskStatus.FIX_REVIEW, id -> fixService.approve(id, "admin", null)),
                refused("reject", TaskStatus.FIX_REVIEW, id -> fixService.reject(id, "admin", "reason")),
                refused("abort", TaskStatus.IMPLEMENTATION_FAILED, id -> fixService.abort(id, "admin")));
    }

    /** 이전 시도의 늦은 보고는 보통 작업이면 이력·사용량을 남긴다 — 직접 작업에는 그것도 남기지 않는다. */
    @TestFactory
    Stream<DynamicTest> worker_result_refuses_direct_work() {
        WorkerResultRequest late = new WorkerResultRequest("w1", TaskStatus.PR_CREATED,
                null, null, null, 10L, null,
                "https://git.example.com/acme/widgets/pulls/9", 9, "netismaker/task-42-t", "abc1234", "log",
                null, null, null, null, null,
                null, null, null, null,
                new WorkerResultRequest.UsageReport(new BigDecimal("1.50"), 100L, 50L, 0L, 0L))
                .withImplementationAttempt(1);
        return Stream.of(refused("recordResult", TaskStatus.IMPLEMENTING, id -> {
            taskRepo.findActiveByIdForUpdate(id).orElseThrow().setImplementationAttempt(2);
            workerService.recordResult(id, late);
        }));
    }

    @Test
    void closed_direct_work_has_no_close_view() {
        Task t = card(TaskStatus.CLOSED);

        assertThat(TaskResponse.of(t, null).close()).isNull();
    }

    @Test
    void direct_work_can_still_be_deleted() {
        Task t = card(TaskStatus.IMPLEMENTING);

        taskService.softDelete(42L, OWNER, false);

        assertThat(t.getDeletedAt()).isNotNull();
    }
}
