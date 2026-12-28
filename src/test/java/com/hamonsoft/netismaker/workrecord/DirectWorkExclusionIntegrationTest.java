package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.TestcontainersConfig;
import com.hamonsoft.netismaker.dto.WorkerTaskResponse;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.repository.*;
import com.hamonsoft.netismaker.service.StaleTaskRecoveryJob;
import com.hamonsoft.netismaker.service.WorkerCapabilities;
import com.hamonsoft.netismaker.service.WorkerService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 직접 작업 카드는 다섯 상태 어느 것에 있어도 워커 claim·회수·기동 정합·보호 목록·등록 한도에 걸리지 않고
 * 작업 목록에는 보인다 (설계 2026-12-26 §5.9). RUN_TESTCONTAINERS=true 전용.
 */
@EnabledIfEnvironmentVariable(named = "RUN_TESTCONTAINERS", matches = "true")
@SpringBootTest
@AutoConfigureMockMvc
@ContextConfiguration(initializers = TestcontainersConfig.class)
class DirectWorkExclusionIntegrationTest {

    private static final String OWNER = "user1";
    private static final String REPO = "acme/widgets";
    private static final List<TaskStatus> DIRECT_STATUSES = List.of(TaskStatus.INTERVIEWING, TaskStatus.DESIGNING,
            TaskStatus.IMPLEMENTING, TaskStatus.PR_CREATED, TaskStatus.CLOSED);

    @Autowired private MockMvc mvc;
    @Autowired private TaskRepository taskRepo;
    @Autowired private TaskAnalysisRepository analysisRepo;
    @Autowired private TaskDesignRepository designRepo;
    @Autowired private InterviewSessionRepository sessionRepo;
    @Autowired private TaskFixRequestRepository fixRepo;
    @Autowired private WorkerService workerService;
    @Autowired private StaleTaskRecoveryJob recoveryJob;
    @Value("${app.worker.api-key}") private String apiKey;

    private final List<Task> cards = new ArrayList<>();

    @BeforeEach
    void insertCards() {
        clean();
        cards.clear();
        OffsetDateTime old = OffsetDateTime.now().minusDays(3);
        for (TaskStatus s : DIRECT_STATUSES) {
            cards.add(taskRepo.saveAndFlush(Task.createDirectWork(1L, "widgets", REPO,
                    "https://git.example.com/acme/widgets.git", "main", s.name(), "d", OWNER, s, old)));
        }
    }

    /** 다른 시험 클래스가 task를 지울 때 걸리지 않게 뒤에도 비운다. */
    @AfterEach
    void clean() {
        fixRepo.deleteAll();
        designRepo.deleteAll();
        analysisRepo.deleteAll();
        sessionRepo.deleteAll();
        taskRepo.deleteAll();
    }

    private Task normal(TaskStatus status, String workerId, OffsetDateTime claimedAt) {
        Task t = Task.create(REPO, "main", "normal", "d", OWNER, 3, List.of(), "claude-opus-5-5", "high");
        t.setStatus(status);
        t.setWorkerId(workerId);
        t.setClaimedAt(claimedAt);
        return taskRepo.saveAndFlush(t);
    }

    private TaskStatus statusOf(Task t) {
        return taskRepo.findById(t.getId()).orElseThrow().getStatus();
    }

    private void assertCardsUntouched() {
        for (int i = 0; i < cards.size(); i++) {
            Task now = taskRepo.findById(cards.get(i).getId()).orElseThrow();
            assertThat(now.getStatus()).isEqualTo(DIRECT_STATUSES.get(i));
            assertThat(now.getWorkerId()).isNull();
        }
    }

    @Test
    void no_kind_of_worker_claims_direct_work() {
        WorkerCapabilities oldWorker = new WorkerCapabilities(false, false);

        for (WorkerTaskResponse.Kind kind : WorkerTaskResponse.Kind.values()) {
            assertThat(workerService.claimNextTask("w-kind", WorkerCapabilities.ALL, Set.of(kind))).as(kind.name())
                    .isEmpty();
        }
        assertThat(WorkerTaskResponse.Kind.values()).hasSize(6);
        // 전체 큐(JPQL)와 구버전 워커의 큐(네이티브)
        assertThat(workerService.claimNextTask("w-all", WorkerCapabilities.ALL, null)).isEmpty();
        assertThat(workerService.claimNextTask("w-old", oldWorker, null)).isEmpty();
        assertCardsUntouched();
    }

    @Test
    void protection_list_limits_and_base_branch_queries_leave_direct_work_out() {
        assertThat(taskRepo.findWorktreeActive()).isEmpty();
        assertThat(taskRepo.countActiveByRequester(OWNER)).isZero();
        assertThat(taskRepo.findActiveByBaseBranch(REPO, "main", -1L)).isEmpty();
        assertThat(taskRepo.findOpenByRepo(REPO, null)).isEmpty();

        // 같은 레포의 보통 작업은 그대로 걸린다
        Task implementing = normal(TaskStatus.IMPLEMENTING, "w1", OffsetDateTime.now());
        Task waiting = normal(TaskStatus.AWAITING_APPROVAL, null, null);

        assertThat(taskRepo.findWorktreeActive()).extracting(Task::getId).containsExactly(implementing.getId());
        assertThat(taskRepo.countActiveByRequester(OWNER)).isEqualTo(1);
        assertThat(taskRepo.findActiveByBaseBranch(REPO, "main", -1L)).extracting(Task::getId)
                .containsExactly(implementing.getId(), waiting.getId());
        assertThat(taskRepo.findOpenByRepo(REPO, null)).extracting(Task::getId)
                .containsExactly(implementing.getId(), waiting.getId());
    }

    @Test
    void stale_recovery_takes_the_normal_task_and_leaves_direct_work() {
        Task stale = normal(TaskStatus.IMPLEMENTING, "w-dead", OffsetDateTime.now().minusDays(3));

        recoveryJob.recoverStale();

        assertThat(statusOf(stale)).isEqualTo(TaskStatus.IMPLEMENTATION_FAILED);
        assertCardsUntouched();
    }

    @Test
    void worker_startup_takes_the_normal_task_and_leaves_direct_work() throws Exception {
        Task mine = normal(TaskStatus.IMPLEMENTING, "w-start", OffsetDateTime.now());

        mvc.perform(post("/worker/startup").param("workerId", "w-start").header("X-Worker-API-Key", apiKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.recovered.length()").value(1))
                .andExpect(jsonPath("$.recovered[0].taskId").value(mine.getId().intValue()));

        // 재기동 회수는 구현중을 구현대기로 되돌린다
        assertThat(statusOf(mine)).isEqualTo(TaskStatus.APPROVED);
        assertCardsUntouched();
    }

    @Test
    void the_task_list_shows_direct_work() throws Exception {
        Object[] ids = cards.stream().map(t -> t.getId().intValue()).toArray();

        mvc.perform(get("/api/tasks").with(jwt()
                        .jwt(b -> b.claim("username", OWNER).claim("authorities", List.of("ROLE_USER")))
                        .authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[*].id", containsInAnyOrder(ids)));
    }
}
