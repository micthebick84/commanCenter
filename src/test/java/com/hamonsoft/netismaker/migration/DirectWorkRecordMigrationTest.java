package com.hamonsoft.netismaker.migration;

import com.hamonsoft.netismaker.TestcontainersConfig;
import com.hamonsoft.netismaker.entity.*;
import com.hamonsoft.netismaker.repository.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V56 직접 작업 기록 표 통합 테스트 (설계 2026-12-26 §5.8).
 * Testcontainers 기반 (RUN_TESTCONTAINERS=true 일 때만 실행, 기본은 skip).
 */
@EnabledIfEnvironmentVariable(named = "RUN_TESTCONTAINERS", matches = "true")
@SpringBootTest
@ContextConfiguration(initializers = TestcontainersConfig.class)
class DirectWorkRecordMigrationTest {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate tx;
    @Autowired private TaskRepository taskRepo;
    @Autowired private RepoCatalogRepository repoRepo;
    @Autowired private WorkRecordRepository recordRepo;
    @Autowired private WorkRecordLineRepository lineRepo;
    @Autowired private WorkRecordSessionRepository sessionRepo;
    @Autowired private WorkRecordDeviceRepository deviceRepo;
    @Autowired private QueueStatsRepository statsRepo;

    // DB는 시험 클래스끼리 나눠 쓴다 — 마이크로초로 잘라 되읽은 값과 비교한다
    private final OffsetDateTime now = OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS);
    private final List<Long> taskIds = new ArrayList<>();
    private RepoCatalogEntry repo;

    @BeforeEach
    void setUp() {
        repo = repoRepo.saveAndFlush(RepoCatalogEntry.create("direct-work-test",
                "https://git.example.com/acme/direct-work-test.git", "gitlab", "acme/direct-work-test",
                "main", null, "admin1"));
    }

    @AfterEach
    void cleanUp() {
        taskIds.forEach(id -> jdbc.update("DELETE FROM com.task WHERE id = ?", id)); // 기록·줄은 CASCADE
        jdbc.update("DELETE FROM com.work_record_session WHERE device_id IN"
                + " (SELECT id FROM com.work_record_device WHERE pc_name LIKE 'test-pc%')");
        jdbc.update("DELETE FROM com.work_record_device WHERE pc_name LIKE 'test-pc%'");
        repoRepo.deleteById(repo.getId());
    }

    private Task save(Task t) {
        Task saved = taskRepo.saveAndFlush(t);
        taskIds.add(saved.getId());
        return saved;
    }

    private Task direct(TaskStatus status) {
        return save(Task.createDirectWork(repo.getId(), repo.getAlias(), repo.getOwnerRepo(), repo.getGitUrl(),
                "main", "제목", "설명", "user1", status, now));
    }

    private WorkRecordDevice device() {
        return deviceRepo.saveAndFlush(WorkRecordDevice.create("user1", "test-pc", "a".repeat(64), now));
    }

    private WorkRecord record(Task t, String cardKey) {
        WorkRecord r = WorkRecord.create(t.getId(), "user1", repo.getId(), TitleSource.FALLBACK, now);
        r.setCardKey(cardKey);
        return recordRepo.saveAndFlush(r);
    }

    private int count(String table, String column, Object value) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE " + column + " = ?",
                Integer.class, value);
    }

    @Test
    void 직접_작업은_정해진_다섯_상태로_들어가고_task_type은_비어_있어도_된다() {
        for (TaskStatus status : List.of(TaskStatus.INTERVIEWING, TaskStatus.DESIGNING, TaskStatus.IMPLEMENTING,
                TaskStatus.PR_CREATED, TaskStatus.CLOSED)) {
            Task back = taskRepo.findById(direct(status).getId()).orElseThrow();

            assertThat(back.isRecordOnly()).isTrue();
            assertThat(back.getStatus()).isEqualTo(status);
            assertThat(back.getTaskType()).isNull();
        }
    }

    @Test
    void 직접_작업에_금지된_값은_ck_task_record_only가_막는다() {
        Long id = direct(TaskStatus.IMPLEMENTING).getId();

        for (String change : List.of(
                "status = '작업대기'", "worker_id = 'worker-1'", "claimed_at = now()",
                "pr_url = 'https://git.example.com/acme/x/-/merge_requests/1'", "pr_number = 1",
                "head_branch = 'feat/x'", "head_sha = 'abc'", "active_fix_request_id = 1",
                "task_type = 'DB_WORK'", "status = '작업종료'")) {   // 마지막은 closed_at 없는 작업종료
            assertThatThrownBy(() -> jdbc.update("UPDATE com.task SET " + change + " WHERE id = ?", id))
                    .as(change)
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining("ck_task_record_only");
        }
    }

    @Test
    void 기존_방식으로_넣은_행은_record_only가_false다() {
        Long id = jdbc.queryForObject("INSERT INTO com.task (github_repo, title, description, requester_id)"
                + " VALUES ('acme/x', 't', 'd', 'user1') RETURNING id", Long.class);
        taskIds.add(id);

        assertThat(jdbc.queryForObject("SELECT record_only FROM com.task WHERE id = ?", Boolean.class, id))
                .isFalse();
    }

    @Test
    void 열린_카드의_열쇠는_하나뿐이고_비운_열쇠는_겹쳐도_된다() {
        record(direct(TaskStatus.IMPLEMENTING), "branch:feat/a");
        Task second = direct(TaskStatus.IMPLEMENTING);

        assertThatThrownBy(() -> record(second, "branch:feat/a"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uq_work_record_open_key");

        record(second, null);
        record(direct(TaskStatus.CLOSED), null);
        assertThat(recordRepo.findByUserIdAndRepoCatalogIdAndCardKey("user1", repo.getId(), "branch:feat/a"))
                .isPresent();
        assertThat(count("com.work_record", "repo_catalog_id", repo.getId())).isEqualTo(3);
    }

    /** 신호를 한 토막 받을 때마다 도는 조회 — 그 사람의 레포별 카드, 그 줄이 적힌 카드, 카드에 붙은 세션. */
    @Test
    void 토막마다_도는_조회에는_색인이_있다() {
        assertThat(jdbc.queryForList("SELECT indexdef FROM pg_indexes WHERE schemaname = 'com'"
                + " AND tablename LIKE 'work_record%'", String.class))
                .anyMatch(d -> d.endsWith(" ON com.work_record USING btree (user_id, repo_catalog_id)"))
                .anyMatch(d -> d.endsWith(" ON com.work_record_line USING btree (device_id, checkout_id, branch)"))
                .anyMatch(d -> d.endsWith(" ON com.work_record_session USING btree (task_id)"));
    }

    @Test
    void 네_표의_행이_저장한_그대로_다시_읽힌다() {
        Task task = direct(TaskStatus.IMPLEMENTING);
        WorkRecordDevice device = device();

        WorkRecord r = WorkRecord.create(task.getId(), "user1", repo.getId(), TitleSource.COMMIT, now);
        r.setMrState(MrState.OPEN);
        r.setRemovedReason(RemovedReason.EXPIRED);
        r.setMrIid(3);
        r.setDesigned(true);
        recordRepo.saveAndFlush(r);

        WorkRecordLine line = WorkRecordLine.create(task.getId(), device.getId(), "c1", "feat/a", 5);
        line.setOwnAt(now);
        line.setStepsDone(4);
        line.setDirty(true);
        lineRepo.saveAndFlush(line);

        WorkRecordSession session = WorkRecordSession.create(device.getId(), "s1", 9);
        session.setTaskId(task.getId());
        session.setActivity(WorkActivity.ASKING);
        session.setHandled(Map.of("edit", 1_798_000_000_000L));
        session.setRemovedLiftedAt(now);
        session.setRemovedTaskId(task.getId());
        sessionRepo.saveAndFlush(session);

        WorkRecord back = recordRepo.findById(task.getId()).orElseThrow();
        assertThat(back.getTitleSource()).isEqualTo(TitleSource.COMMIT);
        assertThat(back.getMrState()).isEqualTo(MrState.OPEN);
        assertThat(back.getRemovedReason()).isEqualTo(RemovedReason.EXPIRED);
        assertThat(back.getMrIid()).isEqualTo(3);
        assertThat(back.isDesigned()).isTrue();
        assertThat(back.getLastSignalAt().toInstant()).isEqualTo(now.toInstant());

        WorkRecordLine lineBack = lineRepo
                .findByTaskIdAndDeviceIdAndCheckoutIdAndBranch(task.getId(), device.getId(), "c1", "feat/a")
                .orElseThrow();
        assertThat(lineBack.getSeq()).isEqualTo(5);
        assertThat(lineBack.getStepsDone()).isEqualTo(4);
        assertThat(lineBack.isDirty()).isTrue();
        assertThat(lineBack.getOwnAt().toInstant()).isEqualTo(now.toInstant());

        WorkRecordSession sessionBack = sessionRepo.findByDeviceIdAndSessionId(device.getId(), "s1").orElseThrow();
        assertThat(sessionBack.getActivity()).isEqualTo(WorkActivity.ASKING);
        assertThat(sessionBack.getHandled()).containsExactly(Map.entry("edit", 1_798_000_000_000L));
        assertThat(sessionBack.getRemovedLiftedAt().toInstant()).isEqualTo(now.toInstant());
        assertThat(sessionBack.getRemovedTaskId()).isEqualTo(task.getId());
        assertThat(jdbc.queryForObject("SELECT jsonb_typeof(handled) FROM com.work_record_session WHERE id = ?",
                String.class, session.getId())).isEqualTo("object");

        assertThat(deviceRepo.findByTokenHash("a".repeat(64))).map(WorkRecordDevice::getId).contains(device.getId());
        assertThat(deviceRepo.findByUserIdAndPcName("user1", "test-pc")).isPresent();
    }

    @Test
    void 작업_행을_지우면_기록과_줄이_함께_지워지고_세션은_떨어진다() {
        Task task = direct(TaskStatus.IMPLEMENTING);
        WorkRecordDevice device = device();
        record(task, "branch:feat/a");
        lineRepo.saveAndFlush(WorkRecordLine.create(task.getId(), device.getId(), "c1", "feat/a", 1));
        WorkRecordSession session = WorkRecordSession.create(device.getId(), "s1", 1);
        session.setTaskId(task.getId());
        session.setRemovedTaskId(task.getId());
        sessionRepo.saveAndFlush(session);

        jdbc.update("DELETE FROM com.task WHERE id = ?", task.getId());

        assertThat(count("com.work_record", "task_id", task.getId())).isZero();
        assertThat(count("com.work_record_line", "task_id", task.getId())).isZero();
        WorkRecordSession sessionBack = sessionRepo.findById(session.getId()).orElseThrow();
        assertThat(sessionBack.getTaskId()).isNull();
        assertThat(sessionBack.getRemovedTaskId()).isNull();
    }

    @Test
    void 직접_작업은_큐_통계에_들지_않는다() {
        long before = statsRepo.fetch().implementing();

        direct(TaskStatus.IMPLEMENTING);

        assertThat(statsRepo.fetch().implementing()).isEqualTo(before);
    }

    @Test
    void findByIdForUpdate는_삭제된_행도_준다() {
        Task task = direct(TaskStatus.IMPLEMENTING);
        task.setDeletedAt(now);
        Long id = taskRepo.saveAndFlush(task).getId();

        tx.executeWithoutResult(s -> {
            assertThat(taskRepo.findByIdForUpdate(id)).isPresent();
            assertThat(taskRepo.findActiveByIdForUpdate(id)).isEmpty();
        });
    }
}
