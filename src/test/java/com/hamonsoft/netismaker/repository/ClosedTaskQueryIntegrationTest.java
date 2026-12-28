package com.hamonsoft.netismaker.repository;

import com.hamonsoft.netismaker.workrecord.WorkRecordViewLoader;
import com.hamonsoft.netismaker.TestcontainersConfig;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.service.ClosedTaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 종료 작업 조회 쿼리와 V55 채우기를 실제 DB에서 본다 — 종료 상태만, 삭제 제외, 서울 날짜 경계, 레포 표시 이름, 정렬·쪽, 요청자 범위.
 *
 * Testcontainers 기반 (RUN_TESTCONTAINERS=true 일 때만 실행, 기본은 skip — 이 PC에는 Docker가 없어 CI에서만 돈다).
 * 어노테이션·정리 순서는 TaskListTypeFilterIntegrationTest와 같다.
 */
@EnabledIfEnvironmentVariable(named = "RUN_TESTCONTAINERS", matches = "true")
@SpringBootTest
@ContextConfiguration(initializers = TestcontainersConfig.class)
class ClosedTaskQueryIntegrationTest {

    @Autowired private TaskRepository taskRepo;
    @Autowired private TaskAnalysisRepository analysisRepo;
    @Autowired private TaskDesignRepository designRepo;
    @Autowired private InterviewSessionRepository sessionRepo;
    @Autowired private TaskStageUsageRepository usageRepo;
    @Autowired private WorkRecordViewLoader workRecords;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void cleanTasks() {
        designRepo.deleteAll();
        analysisRepo.deleteAll();
        sessionRepo.deleteAll();
        taskRepo.deleteAll();
    }

    private Long saved(String requester, String alias, TaskStatus status, String closedAt) {
        Task t = Task.create("group/app", "main", "종료", "d", requester, 3, List.of(), "claude-opus-5-6", "high");
        t.setRepoAlias(alias);
        t.setStatus(status);
        t.setClosedAt(closedAt == null ? null : OffsetDateTime.parse(closedAt));
        return taskRepo.save(t).getId();
    }

    /** 서비스를 직접 만든다 — 시험 컨텍스트의 프로파일과 무관하게 날짜 변환까지 함께 본다. */
    private ClosedTaskService service() {
        return new ClosedTaskService(taskRepo, usageRepo, workRecords);
    }

    private List<Long> ids(String viewer, boolean admin, String repo, LocalDate from, LocalDate to) {
        return service().list(viewer, admin, false, repo, from, to, 0, 50).map(r -> r.id()).getContent();
    }

    @Test
    void 종료된_작업만_종료일_최신순으로_나오고_삭제된_작업은_빠진다() {
        Long older = saved("user1", "A", TaskStatus.CLOSED, "2026-12-01T10:00:00+09:00");
        Long newer = saved("user1", "A", TaskStatus.CLOSED, "2026-12-20T10:00:00+09:00");
        saved("user1", "A", TaskStatus.DEPLOYED, null);
        saved("user1", "A", TaskStatus.CANCELLED, null);
        Long deleted = saved("user1", "A", TaskStatus.CLOSED, "2026-12-22T10:00:00+09:00");
        Task d = taskRepo.findById(deleted).orElseThrow();
        d.setDeletedAt(OffsetDateTime.now());
        taskRepo.save(d);

        assertThat(ids("admin", true, null, null, null)).containsExactly(newer, older);
    }

    @Test
    void 날짜_경계는_서울_자정이고_끝_날짜를_포함한다() {
        saved("user1", "A", TaskStatus.CLOSED, "2026-12-09T23:59:59+09:00");
        Long first = saved("user1", "A", TaskStatus.CLOSED, "2026-12-10T00:00:00+09:00");
        Long last = saved("user1", "A", TaskStatus.CLOSED, "2026-12-11T23:59:59+09:00");
        saved("user1", "A", TaskStatus.CLOSED, "2026-12-12T00:00:00+09:00");

        LocalDate from = LocalDate.of(2026, 12, 10);
        LocalDate to = LocalDate.of(2026, 12, 11);
        assertThat(ids("admin", true, null, from, to)).containsExactly(last, first);
        assertThat(ids("admin", true, null, from, from)).containsExactly(first);
        assertThat(ids("admin", true, null, from, null)).hasSize(3);
        assertThat(ids("admin", true, null, null, from)).hasSize(2);
    }

    @Test
    void 레포는_화면에_보이는_이름으로_거르고_남의_작업은_관리자만_본다() {
        Long a = saved("user1", "Widgets", TaskStatus.CLOSED, "2026-12-01T10:00:00+09:00");
        Long b = saved("user2", "Widgets", TaskStatus.CLOSED, "2026-12-02T10:00:00+09:00");
        Long noAlias = saved("user1", null, TaskStatus.CLOSED, "2026-12-03T10:00:00+09:00");

        assertThat(ids("admin", true, "Widgets", null, null)).containsExactly(b, a);
        assertThat(ids("admin", true, "group/app", null, null)).containsExactly(noAlias);
        assertThat(ids("user1", false, null, null, null)).containsExactly(noAlias, a);
        assertThat(ids("user1", false, "Widgets", null, null)).containsExactly(a);

        assertThat(service().repos("admin", true, false))
                .extracting(r -> r.name() + ":" + r.count())
                .containsExactlyInAnyOrder("Widgets:2", "group/app:1");
        assertThat(service().repos("user2", false, false))
                .extracting(r -> r.name() + ":" + r.count()).containsExactly("Widgets:1");
    }

    @Test
    void 쪽을_나누고_전체_건수를_준다() {
        for (int i = 1; i <= 5; i++) saved("user1", "A", TaskStatus.CLOSED, "2026-12-0" + i + "T10:00:00+09:00");

        Page<?> second = service().list("admin", true, false, null, null, null, 1, 2);
        assertThat(second.getTotalElements()).isEqualTo(5);
        assertThat(second.getTotalPages()).isEqualTo(3);
        assertThat(second.getContent()).hasSize(2);
    }

    @Test
    void 작업_목록은_요청하면_종료된_작업을_뺀다() {
        Long open = saved("user1", "A", TaskStatus.PENDING, null);
        Long closed = saved("user1", "A", TaskStatus.CLOSED, "2026-12-01T10:00:00+09:00");
        PageRequest page = PageRequest.of(0, 50);

        assertThat(taskRepo.findAllActive(null, true, null, true, page).map(Task::getId)).containsExactly(open);
        assertThat(taskRepo.findByRequester("user1", null, true, null, true, page).map(Task::getId)).containsExactly(open);
        assertThat(taskRepo.findAllActive(null, true, null, false, page).map(Task::getId))
                .containsExactlyInAnyOrder(open, closed);
        assertThat(taskRepo.findByRequester("user1", null, true, null, false, page).map(Task::getId))
                .containsExactlyInAnyOrder(open, closed);
    }

    @Test
    void V55는_기존_종료_작업의_종료일을_종료_전이_시각으로_채운다() throws Exception {
        Long id = saved("user1", "A", TaskStatus.CLOSED, null);
        Long open = saved("user1", "A", TaskStatus.CLOSE_FAILED, null);
        history(id, "종료중", "종료실패", "2026-12-01T09:00:00+09:00");
        history(id, "종료중", "작업종료", "2026-12-01T10:00:00+09:00");
        // 종료 뒤 같은 상태로 남는 기록(메일 건너뜀)은 종료 시각이 아니다
        history(id, "작업종료", "작업종료", "2026-12-02T10:00:00+09:00");

        jdbc.execute(new ClassPathResource("db/migration/V55__task_closed_at.sql").getContentAsString(StandardCharsets.UTF_8));

        assertThat(taskRepo.findById(id).orElseThrow().getClosedAt().toInstant())
                .isEqualTo(OffsetDateTime.parse("2026-12-01T10:00:00+09:00").toInstant());
        assertThat(taskRepo.findById(open).orElseThrow().getClosedAt()).isNull();
    }

    private void history(Long taskId, String from, String to, String at) {
        jdbc.update("INSERT INTO com.task_status_history (task_id, from_status, to_status, actor_type, at) VALUES (?,?,?,?,?)",
                taskId, from, to, "worker", OffsetDateTime.parse(at));
    }
}
