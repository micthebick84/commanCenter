package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.TestcontainersConfig;
import com.hamonsoft.netismaker.entity.EnvTemplateItem;
import com.hamonsoft.netismaker.entity.EnvVar;
import com.hamonsoft.netismaker.entity.MrState;
import com.hamonsoft.netismaker.entity.RefRepo;
import com.hamonsoft.netismaker.entity.RemovedReason;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskMcpSpec;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.entity.TitleSource;
import com.hamonsoft.netismaker.entity.WorkActivity;
import com.hamonsoft.netismaker.repository.TaskRepository;
import com.hamonsoft.netismaker.workrecord.CardStore.LiveTask;
import com.hamonsoft.netismaker.workrecord.FakePc.Signal;
import org.assertj.core.api.recursive.comparison.RecursiveComparisonConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static com.hamonsoft.netismaker.workrecord.CardFixtures.at;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 카드가 DB에 적히고 다시 읽히는 모양. 규칙이 맞는지는 하루 흐름 시험이 본다.
 * Testcontainers 기반 (RUN_TESTCONTAINERS=true 일 때만 실행, 기본은 skip).
 */
@EnabledIfEnvironmentVariable(named = "RUN_TESTCONTAINERS", matches = "true")
@SpringBootTest
@ContextConfiguration(initializers = TestcontainersConfig.class)
class JpaCardStoreIntegrationTest {

    /** 되읽은 시각은 시간대가 달라질 수 있다. 같은 순간이면 같은 값으로 본다. */
    private static final RecursiveComparisonConfiguration SAME_INSTANT = RecursiveComparisonConfiguration.builder()
            .withComparatorForType(OffsetDateTime.timeLineOrder(), OffsetDateTime.class).build();

    @Autowired private JpaCardStore store;
    @Autowired private TransactionTemplate tx;
    @Autowired private PlatformTransactionManager txManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TaskRepository tasks;

    private WorkRecordRows rows;
    private String user;
    private CardRepo repo;
    private long deviceA;
    private long deviceB;

    @BeforeEach
    void setUp() {
        rows = new WorkRecordRows(jdbc);
        user = rows.user();
        repo = rows.repo();
        deviceA = rows.device(user, "A");
        deviceB = rows.device(user, "B");
    }

    @AfterEach
    void cleanUp() {
        rows.deleteAll();
    }

    // ── 칸 ────────────────────────────────────────────────────

    @Test
    void 카드와_줄의_모든_칸이_저장한_그대로_다시_읽힌다() {
        Card card = created(c -> {});
        card.key = null;
        card.status = TaskStatus.CLOSED;
        card.removed = true;
        card.removedReason = RemovedReason.MERGED;
        card.mergedInto = 71L;
        card.continuedFrom = 72L;
        card.baseAt = at(1);
        card.signalAt = at(2);
        card.planWrittenAt = at(3);
        card.closedAt = at(4);
        card.lastSignalAt = at(5);
        card.designed = true;
        card.stagePinned = true;
        card.handAdjusted = true;
        card.title = "바꾼 제목";
        card.description = "바꾼 설명";
        card.titleSource = TitleSource.MR;
        card.mrIid = 9;
        card.mrUrl = "https://git.example.com/acme/shop/-/merge_requests/9";
        card.mrTarget = "main";
        card.mrState = MrState.MERGED;
        CardLine line = fullLine(new LineKey(deviceA, "X", "feat/a"));
        card.lines.put(line.key, line);
        assertThat(line).hasNoNullFieldsOrProperties();

        save(card, null);

        assertSame(read(card.taskId), card);
        assertThat(card).hasNoNullFieldsOrPropertiesExcept("key"); // 칸이 늘면 이 시험에도 넣어야 한다
        assertThat(read(card.taskId).lines.get(line.key)).hasNoNullFieldsOrProperties();
    }

    @Test
    void 비운_칸도_비운_채로_저장된다() {
        LineKey key = new LineKey(deviceA, "X", "main");
        Card card = created(c -> {
            c.key = "c:1:X";
            c.baseAt = c.signalAt = c.planWrittenAt = at(1);
            c.mrIid = 9;
            c.mrUrl = "https://git.example.com/acme/shop/-/merge_requests/9";
            c.mrTarget = "main";
            c.mrState = MrState.CLOSED;
            c.stagePinned = c.handAdjusted = c.designed = true;
            c.lines.put(key, fullLine(key));
        });
        assertThat(read(card.taskId).lines.get(key)).hasNoNullFieldsOrProperties();

        card.key = null;
        card.baseAt = card.signalAt = card.planWrittenAt = null;
        card.mrIid = null;
        card.mrUrl = card.mrTarget = null;
        card.mrState = null;
        card.stagePinned = card.handAdjusted = card.designed = false;
        card.lines.put(key, new CardLine(key));
        save(card, null);

        assertSame(read(card.taskId), card);
    }

    @Test
    void 세션의_모든_칸이_다시_읽히고_다시_저장해도_한_줄이다() {
        Card card = created(c -> {});
        SessionState session = new SessionState(deviceA, "S1");
        session.taskId = card.taskId;
        session.seq = 7;
        session.activity = WorkActivity.ASKING;
        session.activityAt = at(1);
        session.handled.put("interview", at(2));
        session.handled.put("plan", at(3));
        session.removedAt = at(4);
        session.removedLiftedAt = at(5);
        session.removedCatalogId = repo.catalogId();
        session.removedTaskId = card.taskId;
        assertThat(session).hasNoNullFieldsOrProperties();
        saveSession(session);
        assertSame(readSession(deviceA, "S1"), session);

        SessionState emptied = new SessionState(deviceA, "S1");
        emptied.seq = 8;
        emptied.handled.put("interview", at(6));
        saveSession(emptied);

        assertSame(readSession(deviceA, "S1"), emptied);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM com.work_record_session WHERE device_id = ?",
                Long.class, deviceA)).isEqualTo(1);
    }

    @Test
    void 처음_보는_세션은_빈_상태이고_저장하기_전에는_행이_없다() {
        assertSame(readSession(deviceB, "S9"), new SessionState(deviceB, "S9"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM com.work_record_session WHERE device_id = ?",
                Long.class, deviceB)).isZero();
    }

    // ── 줄 ────────────────────────────────────────────────────

    /** 저장한 순서가 카드의 열쇠를 정한다. 고친 행은 표의 끝으로 옮겨 가므로 순서를 묻지 않으면 어긋난다. */
    @Test
    void 줄은_고쳐도_처음_적힌_순서로_읽힌다() {
        List<LineKey> keys = List.of(new LineKey(deviceB, "Z", "main"), new LineKey(deviceA, "Y", "feat/b"),
                new LineKey(deviceA, "X", "main"));
        Card card = created(c -> keys.subList(0, 2).forEach(key -> c.lines.put(key, new CardLine(key))));
        card.lines.put(keys.get(2), new CardLine(keys.get(2)));
        card.lines.get(keys.get(0)).seq = 5;
        save(card, null);

        assertThat(read(card.taskId).lines.keySet()).containsExactlyElementsOf(keys);
        assertThat(tx.<List<Card>>execute(s -> store.openCards(user, repo.catalogId())))
                .singleElement().satisfies(open -> assertThat(open.lines.keySet()).containsExactlyElementsOf(keys));
    }

    @Test
    void 줄을_나중에_적은_카드가_그_줄의_마지막_카드다() {
        LineKey key = new LineKey(deviceA, "X", "main");
        Card first = created(c -> c.lines.put(key, new CardLine(key)));
        Card second = created(c -> c.lines.put(key, new CardLine(key)));
        assertThat(lastWith(key)).as("순번이 같으면 뒤에 만든 카드").contains(second.taskId);

        first.lines.get(key).seq = 9;
        second.lines.get(key).seq = 8;
        first.status = TaskStatus.CLOSED;
        first.closedAt = at(30);
        save(first, null);
        save(second, null);
        assertThat(lastWith(key)).as("끝난 카드도 본다").contains(first.taskId);

        first.removed = true;
        first.removedReason = RemovedReason.USER;
        save(first, null);
        assertThat(lastWith(key)).as("지운 카드도 본다").contains(first.taskId);
        assertThat(lastWith(new LineKey(deviceB, "X", "main"))).isEmpty();
        assertThat(lastWith(new LineKey(deviceA, "Y", "main"))).isEmpty();
        assertThat(lastWith(new LineKey(deviceA, "X", "feat/a"))).isEmpty();
    }

    @Test
    void 남의_카드와_다른_레포의_카드는_주지_않는다() {
        LineKey key = new LineKey(deviceA, "X", "main");
        created(c -> c.lines.put(key, new CardLine(key)));

        tx.executeWithoutResult(s -> {
            assertThat(store.openCards(user, repo.catalogId())).hasSize(1);
            assertThat(store.openCards("user1", repo.catalogId())).isEmpty();
            assertThat(store.openCards(user, repo.catalogId() + 1000)).isEmpty();
            assertThat(store.lastCardWithLine("user1", repo.catalogId(), key)).isEmpty();
            assertThat(store.lastCardWithLine(user, repo.catalogId() + 1000, key)).isEmpty();
        });
    }

    // ── 저장하는 순서와 보이는 때 ────────────────────────────────

    @Test
    void 앞_카드의_열쇠를_비워_저장하면_같은_트랜잭션에서_다음_카드가_그_열쇠로_들어간다() {
        Card first = created(c -> c.key = "c:1:X");

        Card second = tx.execute(s -> {
            first.key = null;
            store.save(first, "다음 일로 넘어감");
            return store.create(card(c -> c.key = "c:1:X"), "새 일");
        });

        assertThat(read(first.taskId).key).isNull();
        assertThat(read(second.taskId).key).isEqualTo("c:1:X");
        assertThatThrownBy(() -> created(c -> c.key = "c:1:X")).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(tx.<List<Card>>execute(s -> store.openCards(user, repo.catalogId())))
                .extracting(c -> c.taskId).containsExactly(first.taskId, second.taskId);
    }

    @Test
    void 저장한_값은_같은_트랜잭션의_다음_조회에_보인다() {
        LineKey key = new LineKey(deviceA, "X", "main");
        tx.executeWithoutResult(s -> {
            Card card = store.create(card(c -> {}), "새 일");
            CardLine line = new CardLine(key);
            line.ownSha = "c1";
            card.lines.put(key, line);
            store.save(card, null);
            assertThat(store.find(card.taskId).orElseThrow().lines.get(key).ownSha).isEqualTo("c1");
            assertThat(store.lastCardWithLine(user, repo.catalogId(), key).orElseThrow().taskId).isEqualTo(card.taskId);

            // 두 PC의 세션이 붙은 카드를 합치면 모두 옮겨 간다
            Card into = store.create(card(c -> {}), "새 일");
            for (long device : List.of(deviceA, deviceB)) {
                SessionState session = store.session(device, "S" + device);
                session.taskId = card.taskId;
                store.save(session);
            }
            assertThat(store.sessionsOf(card.taskId)).extracting(a -> a.deviceId).containsExactly(deviceA, deviceB);
            for (SessionState attached : store.sessionsOf(card.taskId)) {
                attached.taskId = into.taskId;
                store.save(attached);
            }
            assertThat(store.sessionsOf(card.taskId)).isEmpty();
            assertThat(store.sessionsOf(into.taskId)).hasSize(2);

            card.removed = true;
            card.removedReason = RemovedReason.MERGED;
            store.save(card, "합침");
            assertThat(store.openCards(user, repo.catalogId())).extracting(c -> c.taskId).containsExactly(into.taskId);
        });
    }

    @Test
    void 돌려받은_카드를_고쳐도_저장하기_전에는_DB가_그대로다() {
        Card card = created(c -> c.key = "c:1:X");
        tx.executeWithoutResult(s -> store.find(card.taskId).orElseThrow().key = "c:1:Y");
        assertThat(read(card.taskId).key).isEqualTo("c:1:X");
    }

    @Test
    void 트랜잭션_없이_부르면_거절한다() {
        assertThatThrownBy(() -> store.find(1)).isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> store.save(new SessionState(deviceA, "S1")))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    // ── 작업 행과 이력 ──────────────────────────────────────────

    @Test
    void 만든_카드는_직접_작업_한_행과_이력_한_줄이_된다() {
        Card card = created(c -> c.description = "직접 작업 기록입니다.");
        Task task = tasks.findById(card.taskId).orElseThrow();
        assertThat(task.isRecordOnly()).isTrue();
        assertThat(task.getRepoCatalogId()).isEqualTo(repo.catalogId());
        assertThat(task.getRepoAlias()).isEqualTo(repo.alias());
        assertThat(task.getGithubRepo()).isEqualTo(repo.ownerRepo());
        assertThat(task.getGithubBranch()).isEqualTo("main");
        assertThat(task.getRequesterId()).isEqualTo(user);
        assertThat(task.getDescription()).isEqualTo("직접 작업 기록입니다.");
        assertThat(history(card)).containsExactly("null→구현중 system/null 새 일");
    }

    @Test
    void 이력은_단계가_바뀌거나_까닭이_있을_때만_남고_누가_했는지_적는다() {
        Card card = created(c -> {});
        save(card, null);
        card.status = TaskStatus.PR_CREATED;
        save(card, null);
        save(card, "MR !9 열림");
        card.status = TaskStatus.IMPLEMENTING;
        tx.executeWithoutResult(s -> store.save(card, "사람이 되돌림", "user", user));

        assertThat(history(card)).containsExactly("null→구현중 system/null 새 일", "구현중→PR생성 system/null null",
                "PR생성→PR생성 system/null MR !9 열림", "PR생성→구현중 user/" + user + " 사람이 되돌림");
    }

    /** 작업 목록은 updated_at 순이다. */
    @Test
    void 단계와_제목과_MR이_바뀔_때만_updated_at이_움직인다() {
        LineKey key = new LineKey(deviceA, "X", "main");
        Card card = created(c -> {});
        assertThat(movesUpdatedAt(card, c -> {
            c.lastSignalAt = at(50);
            c.planWrittenAt = c.baseAt = at(50);
            c.key = "c:1:X";
            c.stagePinned = c.designed = c.handAdjusted = true;
            c.lines.put(key, fullLine(key));
        })).as("활동").isFalse();
        assertThat(movesUpdatedAt(card, c -> c.status = TaskStatus.PR_CREATED)).as("단계").isTrue();
        assertThat(movesUpdatedAt(card, c -> c.title = "새 제목")).as("제목").isTrue();
        assertThat(movesUpdatedAt(card, c -> c.mrIid = 3)).as("MR 번호").isTrue();
        assertThat(movesUpdatedAt(card, c -> c.mrState = MrState.OPEN)).as("MR 상태").isTrue();
        assertThat(movesUpdatedAt(card, c -> {})).as("그대로").isFalse();
    }

    @Test
    void 끝내고_다시_열면_끝난_시각이_따라간다() {
        Card card = created(c -> {});
        card.status = TaskStatus.CLOSED;
        card.closedAt = at(30);
        save(card, "끝냄");
        assertThat(tasks.findById(card.taskId).orElseThrow().getClosedAt()).isAtSameInstantAs(at(30));

        card.status = TaskStatus.IMPLEMENTING;
        card.closedAt = null;
        save(card, "다시 엶");
        assertThat(tasks.findById(card.taskId).orElseThrow().getClosedAt()).isNull();
    }

    // ── 지운 카드 ──────────────────────────────────────────────

    /** 지운 일을 이어서 한 커밋은 지운 카드의 줄에만 남고, 그 줄로 생기는 다음 카드의 것이 되지 않는다. */
    @Test
    void 지운_카드에는_줄만_더_적히고_다음_카드는_그_커밋을_세지_않는다() {
        FakePc pc = new FakePc("a", WorkRecordRows.hash(repo));
        FakePc.Folder folder = pc.folder("X");
        LineKey key = new LineKey(deviceA, "X", "main");
        folder.edit("S1", at(10));
        send(pc, "S1", folder, 10);
        long removed = onlyOpenCard().taskId;
        tx.executeWithoutResult(s -> {
            Card card = store.find(removed).orElseThrow();
            CardActions.remove(card, store.sessionsOf(removed), at(11)).forEach(store::save);
            store.save(card, "삭제");
        });
        Map<String, Object> row = taskRow(removed);
        List<String> history = history(read(removed));
        assertThat(row.get("deleted_at")).isNotNull();

        folder.commit(at(12));
        send(pc, "S1", folder, 12);
        assertThat(tx.<List<Card>>execute(s -> store.openCards(user, repo.catalogId()))).isEmpty();
        assertThat(read(removed).lines.get(key).ownAt).isAtSameInstantAs(at(12));
        assertThat(taskRow(removed)).isEqualTo(row);
        assertThat(history(read(removed))).isEqualTo(history);

        folder.edit("S2", at(20));
        send(pc, "S2", folder, 20);
        Card next = onlyOpenCard();
        assertThat(next.taskId).isGreaterThan(removed);
        assertThat(next.baseAt).isAfterOrEqualTo(at(12));
        assertThat(next.ownLine(key)).as("지운 일의 커밋을 제 것으로 세지 않는다").isEmpty();
    }

    @Test
    void 지운_카드는_제목과_단계를_바꿔_저장해도_작업_행이_그대로다() {
        Card card = created(c -> {});
        card.removed = true;
        card.removedReason = RemovedReason.USER;
        save(card, "삭제");
        Map<String, Object> row = taskRow(card.taskId);
        List<String> history = history(card);

        card.title = "바꾼 제목";
        card.status = TaskStatus.CLOSED;
        card.mrIid = 4;
        save(card, "까닭");

        assertThat(taskRow(card.taskId)).isEqualTo(row);
        assertThat(history(card)).isEqualTo(history);
        assertThat(read(card.taskId).mrIid).as("기록은 적힌다").isEqualTo(4);
    }

    // ── 카탈로그가 지워진 카드 ────────────────────────────────────

    @Test
    void 카탈로그가_지워진_카드는_규칙에는_안_보이고_사람은_끝낼_수_있다() {
        LineKey key = new LineKey(deviceA, "X", "main");
        Card card = created(c -> c.lines.put(key, new CardLine(key)));
        jdbc.update("DELETE FROM com.repo_catalog WHERE id = ?", repo.catalogId());

        tx.executeWithoutResult(s -> {
            assertThat(store.find(card.taskId)).isEmpty();
            assertThat(store.openCards(user, repo.catalogId())).isEmpty();
            assertThat(store.lastCardWithLine(user, repo.catalogId(), key)).isEmpty();

            Card kept = store.findAny(card.taskId).orElseThrow();
            assertThat(kept.repo.gitUrl()).isEqualTo(repo.gitUrl());
            assertThat(kept.lines).containsOnlyKeys(key);
            CardActions.finish(kept, at(30));
            store.save(kept, "사람이 끝냄", "user", user);
        });

        assertThat(tasks.findById(card.taskId).orElseThrow().getStatus()).isEqualTo(TaskStatus.CLOSED);
        assertThat(tasks.findById(card.taskId).orElseThrow().getRepoCatalogId()).isNull();
    }

    // ── 하루 한도 ──────────────────────────────────────────────

    @Test
    void 하루에_만든_수는_지운_카드까지_세고_남의_것과_보통_작업은_안_센다() {
        symphonyTask(TaskStatus.IMPLEMENTING);
        created(c -> c.lastSignalAt = at(9));
        Card removed = created(c -> c.lastSignalAt = at(10));
        created(c -> c.lastSignalAt = at(11));
        removed.removed = true;
        removed.removedReason = RemovedReason.USER;
        save(removed, null);

        tx.executeWithoutResult(s -> {
            assertThat(store.createdSince(user, at(10))).as("그 시각에 만든 것까지").isEqualTo(2);
            assertThat(store.createdSince(user, at(0))).isEqualTo(3);
            assertThat(store.createdSince("user1", at(0))).isZero();
        });
    }

    // ── 심포니가 맡은 작업 ──────────────────────────────────────

    @Test
    void 심포니_작업은_끝났거나_지웠어도_답한다() {
        assertAlive(symphonyTask(TaskStatus.IMPLEMENTING), true);
        assertAlive(symphonyTask(TaskStatus.DEPLOYED), true);
        assertAlive(symphonyTask(TaskStatus.CLOSED), false);
        assertAlive(symphonyTask(TaskStatus.CANCELLED), false);
        Task removed = symphonyTask(TaskStatus.IMPLEMENTING);
        jdbc.update("UPDATE com.task SET deleted_at = now() WHERE id = ?", removed.getId());
        assertAlive(removed, false);

        Card direct = created(c -> {});
        tx.executeWithoutResult(s -> {
            assertThat(store.symphonyTask(direct.taskId)).as("직접 작업은 심포니 작업이 아니다").isEmpty();
            assertThat(store.find(direct.taskId)).as("물어본 뒤에도 카드는 그대로 읽힌다").isPresent();
            assertThat(store.symphonyTask(Long.MAX_VALUE)).isEmpty();
            assertThat(store.find(removed.getId())).as("심포니 작업은 카드가 아니다").isEmpty();
        });
    }

    @Test
    void 심포니_작업의_줄은_그_작업이_끝나도_읽히고_작업_행은_그대로다() {
        Task task = symphonyTask(TaskStatus.IMPLEMENTING);
        LineKey key = new LineKey(deviceA, "X", "netismaker/task-" + task.getId());
        Map<String, Object> row = taskRow(task.getId());

        tx.executeWithoutResult(s -> {
            assertThat(store.symphonyTask(task.getId())).isPresent();
            assertThat(store.linkedLine(task.getId(), key)).isEmpty();
            store.saveLinkedLine(task.getId(), fullLine(key));
            assertThat(store.linkedLine(task.getId(), key)).isPresent();
        });
        assertThat(taskRow(task.getId())).isEqualTo(row);

        jdbc.update("UPDATE com.task SET status = '작업종료' WHERE id = ?", task.getId());
        CardLine line = tx.execute(s -> store.linkedLine(task.getId(), key).orElseThrow());
        assertThat(line).usingRecursiveComparison(SAME_INSTANT).isEqualTo(fullLine(key));
        assertThat(tx.<Optional<Card>>execute(s -> store.lastCardWithLine(user, repo.catalogId(), key)))
                .as("심포니 작업의 줄은 카드의 줄이 아니다").isEmpty();
    }

    /** 읽는 사이 워커가 바꾼 상태를 되돌리면 안 된다. */
    @Test
    void 심포니_작업을_읽은_트랜잭션이_그사이_바뀐_상태를_덮지_않는다() {
        Task task = symphonyTask(TaskStatus.IMPLEMENTING);
        LineKey key = new LineKey(deviceA, "X", "netismaker/task-" + task.getId());
        TransactionTemplate worker = new TransactionTemplate(txManager,
                new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW));

        tx.executeWithoutResult(s -> {
            assertThat(store.symphonyTask(task.getId()).orElseThrow().alive()).isTrue();
            worker.executeWithoutResult(w ->
                    jdbc.update("UPDATE com.task SET status = 'PR생성', head_sha = 'abc' WHERE id = ?", task.getId()));
            store.saveLinkedLine(task.getId(), new CardLine(key));
        });

        assertThat(taskRow(task.getId())).containsEntry("status", "PR생성").containsEntry("head_sha", "abc");
    }

    // ── 돕는 것 ────────────────────────────────────────────────

    private Card card(Consumer<Card> with) {
        Card card = new Card(user, repo);
        card.status = TaskStatus.IMPLEMENTING;
        card.title = "직접 작업";
        card.description = "직접 작업 기록입니다.";
        card.titleSource = TitleSource.FALLBACK;
        card.lastSignalAt = at(0);
        with.accept(card);
        return card;
    }

    private Card created(Consumer<Card> with) {
        return tx.execute(s -> store.create(card(with), "새 일"));
    }

    private void save(Card card, String reason) {
        tx.executeWithoutResult(s -> store.save(card, reason));
    }

    private Card read(long taskId) {
        return tx.execute(s -> store.find(taskId).orElseThrow());
    }

    private void saveSession(SessionState session) {
        tx.executeWithoutResult(s -> store.save(session));
    }

    private SessionState readSession(long device, String id) {
        return tx.execute(s -> store.session(device, id));
    }

    private Optional<Long> lastWith(LineKey key) {
        return tx.execute(s -> store.lastCardWithLine(user, repo.catalogId(), key)).map(c -> c.taskId);
    }

    private Card onlyOpenCard() {
        List<Card> open = tx.execute(s -> store.openCards(user, repo.catalogId()));
        assertThat(open).hasSize(1);
        return open.getFirst();
    }

    private void send(FakePc pc, String session, FakePc.Folder folder, int minute) {
        pc.signal(at(minute), session, Signal.LOOK, WorkActivity.WORKING, folder);
        CardRules rules = new CardRules(store, hash -> Optional.of(repo).filter(r -> hash.equals(WorkRecordRows.hash(r))), 30);
        pc.drain().forEach(item ->
                tx.executeWithoutResult(s -> rules.apply(user, deviceA, item, at(minute))));
    }

    private static CardLine fullLine(LineKey key) {
        CardLine line = new CardLine(key);
        line.seq = 3;
        line.sessionId = "S1";
        line.editedAt = at(11);
        line.dirty = true;
        line.ownSha = "a".repeat(40);
        line.ownAt = at(12);
        line.ownTitle = "feat: 커밋 제목";
        line.stepsDone = 2;
        line.stepsTotal = 5;
        line.stepsAt = at(13);
        line.baseAt = at(14);
        line.stepsBaseAt = at(15);
        line.landedAt = at(16);
        line.landedBranch = "main";
        return line;
    }

    private Task symphonyTask(TaskStatus status) {
        Task task = Task.create(repo.ownerRepo(), "main", "보통 작업", "d", user, 3,
                List.of(new TaskMcpSpec("docs", "https://mcp.example.com", "http", Map.of("X-Test", "1"))),
                "claude-opus-5-5", "high");
        task.setStatus(status);
        task.setDbConnectionIds(List.of(1L));
        task.setEnvVars(List.of(new EnvVar("A", "1", false)));
        task.setEnvTemplate(List.of(new EnvTemplateItem("A", "값", false, true)));
        task.setRefRepos(List.of(new RefRepo(1L, "참조", "acme/ref", "https://git.example.com/acme/ref.git", "main",
                "abc", null, null)));
        return tasks.saveAndFlush(task);
    }

    private void assertAlive(Task task, boolean alive) {
        assertThat(tx.<Optional<LiveTask>>execute(s -> store.symphonyTask(task.getId()))).as(task.getStatus().dbValue())
                .contains(new LiveTask(task.getId(), task.getGithubRepo(), task.getGitUrl(), alive));
    }

    /** 시계의 한 눈금 안에 두 번 저장될 수 있다. 앞 값과 견주지 않고 옛 시각으로 돌려 놓은 뒤에 본다. */
    private boolean movesUpdatedAt(Card card, Consumer<Card> change) {
        jdbc.update("UPDATE com.task SET updated_at = ? WHERE id = ?", at(0), card.taskId);
        change.accept(card);
        save(card, null);
        return !tasks.findById(card.taskId).orElseThrow().getUpdatedAt().isEqual(at(0));
    }

    private Map<String, Object> taskRow(long taskId) {
        return jdbc.queryForMap("SELECT status, title, description, head_sha, updated_at, deleted_at, closed_at"
                + " FROM com.task WHERE id = ?", taskId);
    }

    private List<String> history(Card card) {
        return jdbc.query("SELECT from_status, to_status, actor_type, actor_id, reason FROM com.task_status_history"
                + " WHERE task_id = ? ORDER BY id", (row, n) -> row.getString(1) + "→" + row.getString(2) + " "
                + row.getString(3) + "/" + row.getString(4) + " " + row.getString(5), card.taskId);
    }

    private static void assertSame(Object read, Object saved) {
        assertThat(read).usingRecursiveComparison(SAME_INSTANT).isEqualTo(saved);
    }
}
