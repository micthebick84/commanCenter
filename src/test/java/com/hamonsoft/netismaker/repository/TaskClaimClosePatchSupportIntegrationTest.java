package com.hamonsoft.netismaker.repository;

import com.hamonsoft.netismaker.TestcontainersConfig;
import com.hamonsoft.netismaker.dto.TaskCreateRequest;
import com.hamonsoft.netismaker.dto.WorkerTaskResponse;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.service.TaskService;
import com.hamonsoft.netismaker.service.WorkerCapabilities;
import com.hamonsoft.netismaker.service.WorkerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * closePatch를 알리지 않은 워커(Rust 워커 등)는 부분 패치(close_patch_mode=REQUIRED)를 만드는 종료대기를 claim하지 못한다 —
 * 패치 없이 병합해 버리기 때문. 패치 모드가 없는(null) 종료대기는 어느 종료 워커나 받는다.
 * RUN_TESTCONTAINERS=true 전용 (이 PC에는 Docker가 없어 CI가 돌린다).
 */
@EnabledIfEnvironmentVariable(named = "RUN_TESTCONTAINERS", matches = "true")
@SpringBootTest
@ContextConfiguration(initializers = TestcontainersConfig.class)
class TaskClaimClosePatchSupportIntegrationTest {

    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
    private static final WorkerCapabilities NO_PATCH = new WorkerCapabilities(true, true, true, true, true, true, true, false);
    private static final WorkerCapabilities WITH_PATCH = WorkerCapabilities.ALL;

    @Autowired private TaskRepository taskRepo;
    @Autowired private TaskAnalysisRepository analysisRepo;
    @Autowired private TaskDesignRepository designRepo;
    @Autowired private InterviewSessionRepository sessionRepo;
    @Autowired private TaskFixRequestRepository fixRepo;
    @Autowired private TaskService taskService;
    @Autowired private WorkerService workerService;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        fixRepo.deleteAll();
        designRepo.deleteAll();
        analysisRepo.deleteAll();
        sessionRepo.deleteAll();
        taskRepo.deleteAll();
    }

    /** catalog id=1 = V14 seed. 생성 시각을 minutesAgo분 전으로 당겨 claim 순서(FIFO)를 정한다. */
    private Task closePending(String patchMode, int minutesAgo) {
        Task t = taskService.create(new TaskCreateRequest(1L, "main", "종료 claim", "설명"), "user1");
        t.setStatus(TaskStatus.CLOSE_PENDING);
        t.setHeadBranch("netismaker/task-" + t.getId() + "-x");
        t.setHeadSha(SHA);
        t.setClosePatchMode(patchMode);
        t = taskRepo.saveAndFlush(t);
        jdbc.update("UPDATE com.task SET created_at = now() - make_interval(mins => CAST(? AS integer)) WHERE id = ?",
                minutesAgo, t.getId());
        return t;
    }

    @Test
    void supports_without_closePatch_skips_patch_close() {
        Task patch = closePending("REQUIRED", 60);   // 먼저 생성
        Task skipped = closePending(null, 30);   // 앱은 패치 아닌 종료에 null을 쓴다 — NULL 행도 claim돼야 한다

        List<Task> noPatch = taskRepo.findClaimableAmongForUpdateSkipLocked(
                List.of(TaskStatus.CLOSE_PENDING), true, true, true, true, true, true, false);
        assertThat(noPatch).extracting(Task::getId).containsExactly(skipped.getId());

        assertThat(workerService.claimNextTask("rust-worker", NO_PATCH, null).orElseThrow().id()).isEqualTo(skipped.getId());
        assertThat(workerService.claimNextTask("rust-worker", NO_PATCH, null)).isEmpty();
        assertThat(taskRepo.findById(patch.getId()).orElseThrow().getStatus()).isEqualTo(TaskStatus.CLOSE_PENDING);
    }

    @Test
    void supports_with_closePatch_gets_patch_close() {
        Task patch = closePending("REQUIRED", 60);

        WorkerTaskResponse r = workerService.claimNextTask("java-worker", WITH_PATCH, null).orElseThrow();

        assertThat(r.id()).isEqualTo(patch.getId());
        assertThat(r.kind()).isEqualTo(WorkerTaskResponse.Kind.CLOSE);
    }

    @Test
    void close_without_patch_mode_goes_to_any_close_worker() {
        Task plain = closePending(null, 60);

        WorkerTaskResponse r = workerService.claimNextTask("rust-worker", NO_PATCH, null).orElseThrow();

        assertThat(r.id()).isEqualTo(plain.getId());
    }
}
