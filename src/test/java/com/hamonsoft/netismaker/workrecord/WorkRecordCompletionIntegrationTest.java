package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.TestcontainersConfig;
import com.hamonsoft.netismaker.entity.MrState;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.entity.TitleSource;
import com.hamonsoft.netismaker.entity.WorkActivity;
import com.hamonsoft.netismaker.repository.WorkRecordRepository;
import com.hamonsoft.netismaker.service.CloseCompletedEvent;
import com.hamonsoft.netismaker.service.ClosedTaskService;
import com.hamonsoft.netismaker.service.TaskService;
import com.hamonsoft.netismaker.workrecord.FakePc.Signal;
import com.hamonsoft.netismaker.workrecord.LandingChecker.Answer;
import com.hamonsoft.netismaker.workrecord.LandingState.Kind;
import com.hamonsoft.netismaker.workrecord.LandingState.Mr;
import com.hamonsoft.netismaker.workrecord.wire.IngestReply.Code;
import com.hamonsoft.netismaker.workrecord.wire.IngestReply.Result;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot.Item;
import com.hamonsoft.netismaker.workrecord.wire.SnapshotParser.Parsed;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.hamonsoft.netismaker.workrecord.CardFixtures.at;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * GitLab의 답을 카드에 적는 일. GitLab만 가짜이고, 그 가짜가 묻는 사이에 일어나는 일을 끼워 넣는다.
 * Testcontainers 기반 (RUN_TESTCONTAINERS=true 일 때만 실행, 기본은 skip).
 */
@EnabledIfEnvironmentVariable(named = "RUN_TESTCONTAINERS", matches = "true")
@SpringBootTest(properties = {"app.work-record.enabled=true", "app.gitlab.base-url=https://git.example.com"})
@AutoConfigureMockMvc
@ContextConfiguration(initializers = TestcontainersConfig.class)
@RecordApplicationEvents
class WorkRecordCompletionIntegrationTest {

    private static final Mr MERGED = new Mr(7, "https://git.example.com/acme/shop/-/merge_requests/7",
            MrState.MERGED, "main", "주문 화면 고침");
    private static final LandingState LANDED = new LandingState(Kind.LANDED, "main", MERGED);
    private static final LandingState NOT_LANDED = new LandingState(Kind.NOT_LANDED, null, null);
    private static final LandingState UNKNOWN = new LandingState(Kind.UNKNOWN, null, null);

    @Autowired private WorkRecordCompletionService completion;
    @Autowired private SnapshotIngestService ingest;
    @Autowired private WorkRecordLocks locks;
    @Autowired private JpaCardStore store;
    @Autowired private WorkRecordRepository records;
    @Autowired private ClosedTaskService closedTasks;
    @Autowired private TaskService taskService;
    @Autowired private PlatformTransactionManager txManager;
    @Autowired private TransactionTemplate tx;
    @Autowired private EntityManager em;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationEvents events;

    /** 가짜 GitLab이 받은 MR 번호. */
    private final List<Integer> askedMr = new ArrayList<>();
    private WorkRecordRows rows;
    private String user;
    private CardRepo repo;
    private DevicePrincipal who;
    private FakePc pc;

    @BeforeEach
    void setUp() {
        rows = new WorkRecordRows(jdbc);
        user = rows.user();
        repo = rows.repo();
        who = new DevicePrincipal(rows.device(user, "a"), user, "a");
        pc = new FakePc("a", WorkRecordRows.hash(repo));
        pc.folder("X").switchTo("fix/a");
    }

    @AfterEach
    void cleanUp() {
        rows.deleteAll();
    }

    // ── 끝내기 ────────────────────────────────────────────────

    @Test
    void 끝나면_종료_작업_목록에_closed_at과_함께_나온다() {
        long task = committedCard();

        check(task, LANDED);

        assertThat(closedTasks.list(user, false, true, null, null, null, 0, 10).getContent()).singleElement()
                .satisfies(closed -> {
                    assertThat(closed.id()).isEqualTo(task);
                    assertThat(closed.title()).isEqualTo("주문 화면 고침");
                    assertThat(closed.closedAt()).isCloseTo(OffsetDateTime.now(), within(1, ChronoUnit.MINUTES));
                });
        assertThat(card(task).key).isNull();
        assertThat(reasons(task)).last().isEqualTo("커밋이 모두 main에 들어감");
        assertThat(checkedAt(task)).isCloseTo(OffsetDateTime.now(), within(1, ChronoUnit.MINUTES));
        assertThat(checkError(task)).isNull();
    }

    @Test
    void 종료_메일과_CloseCompletedEvent가_없다() {
        long task = committedCard();

        check(task, LANDED);

        assertThat(card(task).status).isEqualTo(TaskStatus.CLOSED);
        assertThat(events.stream(CloseCompletedEvent.class)).isEmpty();
        assertThat(jdbc.queryForMap("SELECT close_mail_status, close_mail_at FROM com.task WHERE id = ?", task).values())
                .containsOnlyNulls();
    }

    @Test
    void 달라진_것이_없으면_확인한_때만_적는다() {
        long task = committedCard();
        String before = taskRow(task);

        check(task, NOT_LANDED);

        assertThat(taskRow(task)).isEqualTo(before);
        assertThat(reasons(task)).hasSize(1);
        assertThat(checkedAt(task)).isNotNull();
        assertThat(checkError(task)).isNull();
    }

    @Test
    void 묻지_못하면_까닭과_확인한_때를_적고_다음에_답을_받으면_까닭을_지운다() {
        long task = committedCard();
        String before = taskRow(task);

        service(nothing(), UNKNOWN, "GitLab 응답 403").checkOne(task);

        assertThat(taskRow(task)).isEqualTo(before);
        assertThat(checkedAt(task)).isNotNull();
        assertThat(checkError(task)).isEqualTo("GitLab 응답 403");

        check(task, NOT_LANDED);
        assertThat(checkError(task)).isNull();
    }

    // ── 묻는 사이 ─────────────────────────────────────────────

    /** 옛 커밋의 답으로 새 커밋까지 끝난 것이 되면 안 된다. 새 커밋도 한 시간이 지난 것이라 규칙은 막지 않는다. */
    @Test
    void 조회하는_사이_새_수정이_오면_끝내지_않는다() {
        long task = committedCard();

        service(this::newCommit, LANDED, null).checkOne(task);

        Card card = card(task);
        assertThat(card.status).isEqualTo(TaskStatus.IMPLEMENTING);
        assertThat(card.mrIid).isNull();
        assertThat(card.lines.values()).singleElement().satisfies(line -> {
            assertThat(line.ownAt).isAtSameInstantAs(at(20));
            assertThat(line.landedAt).isNull();
        });
        assertThat(checkedAt(task)).as("다음 회차가 바로 다시 묻는다").isNull();

        check(task, LANDED);
        assertThat(card(task).status).isEqualTo(TaskStatus.CLOSED);
    }

    private enum Meanwhile {
        신호(test -> test.look("S1", "X", 20)),
        다른_폴더의_같은_브랜치(test -> {
            test.pc.folder("Y").switchTo("fix/a");
            test.pc.folder("Y").edit("S2", at(20));
            test.look("S2", "Y", 20);
        }),
        사람이_단계를_바꿈(test -> test.byHand(card -> CardActions.stage(card, TaskStatus.DESIGNING, Map.of(), at(20)))),
        사람이_끝냄(test -> test.byHand(card -> CardActions.finish(card, at(20)))),
        사람이_지움(test -> test.taskService.softDelete(test.onlyCard(), test.user, false)),
        카탈로그에서_없앰(test -> test.jdbc.update("DELETE FROM com.repo_catalog WHERE id = ?", test.repo.catalogId()));

        private final Consumer<WorkRecordCompletionIntegrationTest> happens;

        Meanwhile(Consumer<WorkRecordCompletionIntegrationTest> happens) {
            this.happens = happens;
        }
    }

    @ParameterizedTest
    @EnumSource
    void 묻는_사이에_카드가_바뀌면_답을_버리고_아무것도_적지_않는다(Meanwhile meanwhile) {
        assertAnswerDropped(committedCard(), () -> meanwhile.happens.accept(this));
    }

    /** 판정이 기대는 값 하나하나. 다른 값은 그대로여도 물은 것과 다른 카드다. */
    @ParameterizedTest
    @ValueSource(strings = {
            "com.work_record_line SET own_sha = repeat('b', 40)",
            "com.work_record_line SET own_at = own_at + INTERVAL '1 second'",
            "com.work_record_line SET edited_at = edited_at + INTERVAL '1 second'",
            "com.work_record_line SET dirty = true",
            "com.work_record_line SET steps_done = 1, steps_total = 3",
            "com.work_record_line SET base_at = own_at - INTERVAL '1 minute'",
            "com.work_record SET base_at = '2025-12-31T00:00:00Z'",
            "com.work_record SET mr_iid = 9",
            "com.work_record SET stage_pinned = true",
            "com.work_record_session SET seq = seq + 1"})
    void 물은_값이_하나라도_달라졌으면_답을_버린다(String change) {
        long task = committedCard();
        assertAnswerDropped(task, () -> assertThat(jdbc.update("UPDATE " + change + " WHERE task_id = ?", task)).isEqualTo(1));
    }

    private void assertAnswerDropped(long task, Runnable meanwhile) {
        List<String> after = new ArrayList<>();
        service(() -> {
            List<String> before = everything();
            meanwhile.run();
            after.addAll(everything());
            assertThat(after).as("정말 바뀌었다").isNotEqualTo(before);
        }, LANDED, "적히면 안 되는 까닭").checkOne(task);

        assertThat(everything()).isEqualTo(after);
    }

    /** 그 사람의 카드를 다른 쪽이 바꾸는 중이면 다음 회차로 미룬다. */
    @Test
    void 잠금을_얻지_못하면_아무것도_적지_않는다() {
        long task = committedCard();
        List<String> before = everything();

        tx.executeWithoutResult(s -> {
            locks.lockUser(user);
            CompletableFuture<Void> checking = CompletableFuture.runAsync(() -> check(task, LANDED));
            assertThat(checking).succeedsWithin(20, TimeUnit.SECONDS);
        });

        assertThat(everything()).isEqualTo(before);
        check(task, LANDED);
        assertThat(card(task).status).isEqualTo(TaskStatus.CLOSED);
    }

    /** 확인한 때를 두면 늘 실패하는 카드가 회차의 자리를 계속 차지한다. */
    @Test
    void 뜻밖의_오류는_알리되_확인한_때를_적는다() {
        long task = committedCard();
        String before = taskRow(task);

        assertThatThrownBy(() -> service(() -> {
            throw new IllegalStateException("고장");
        }, LANDED, null).checkOne(task)).hasMessage("고장");

        assertThat(checkedAt(task)).isNotNull();
        assertThat(taskRow(task)).isEqualTo(before);
    }

    // ── 치우기 ────────────────────────────────────────────────

    @Test
    void _14일_빈_카드는_이력을_남기고_지워지며_세션_기억이_없다() {
        long task = emptyCard();
        assertThat(due()).doesNotContain(task);
        jdbc.update("UPDATE com.work_record SET last_signal_at = now() - INTERVAL '14 days 1 minute' WHERE task_id = ?", task);
        assertThat(due()).contains(task);

        check(task, UNKNOWN);

        assertThat(jdbc.queryForMap("SELECT t.deleted_at IS NOT NULL AS deleted, r.card_key, r.removed_reason"
                + " FROM com.task t JOIN com.work_record r ON r.task_id = t.id WHERE t.id = ?", task))
                .containsEntry("deleted", true).containsEntry("card_key", null).containsEntry("removed_reason", "EXPIRED");
        assertThat(reasons(task)).last().isEqualTo("14일 동안 신호 없음");
        assertThat(jdbc.queryForMap("SELECT removed_at, removed_task_id, removed_catalog_id FROM com.work_record_session"
                + " WHERE device_id = ?", who.deviceId()).values()).containsOnlyNulls();

        // 사람이 지운 카드와 달리 같은 세션이 다시 일하면 카드가 생긴다
        pc.folder("X").edit("S1", at(30));
        look("S1", "X", 30);
        assertThat(onlyCard()).isNotEqualTo(task);
    }

    // ── 볼 카드 ───────────────────────────────────────────────

    @Test
    void 카탈로그_행이_없어진_카드는_보지_않는다() {
        long task = committedCard();
        assertThat(due()).contains(task);
        jdbc.update("DELETE FROM com.repo_catalog WHERE id = ?", repo.catalogId());

        assertThat(due()).doesNotContain(task);
        service(() -> {
            throw new AssertionError("묻지 않는다");
        }, LANDED, null).checkOne(task);
        assertThat(checkedAt(task)).isNull();
    }

    @Test
    void 끝났거나_지운_카드는_보지_않는다() {
        long finished = committedCard();
        check(finished, LANDED);
        pc.folder("X").switchTo("fix/b");
        pc.folder("X").commit(at(30));
        look("S1", "X", 30);
        long removed = onlyCard();
        taskService.softDelete(removed, user, false);
        jdbc.update("UPDATE com.work_record SET last_checked_at = NULL WHERE user_id = ?", user);

        assertThat(due()).doesNotContain(finished, removed);
    }

    /** 질의가 빈 카드로 보는 것과 규칙이 빈 카드로 보는 것이 갈리면, 끝날 카드를 영영 보지 않거나 빈 카드로 자리가 찬다. */
    @Test
    void 빈_카드는_치울_때가_된_것만_본다() {
        OffsetDateTime now = OffsetDateTime.now();
        LineKey x = new LineKey(who.deviceId(), "X", "fix/a");
        List<Consumer<Card>> kinds = List.of(
                card -> CardFixtures.edited(card, x, 10),
                card -> CardFixtures.committed(card, x, 10),
                card -> {
                    CardFixtures.committed(card, x, 10);
                    card.baseAt = at(9);
                },
                card -> {
                    CardFixtures.committed(card, x, 10);
                    card.baseAt = at(10);
                },
                card -> CardFixtures.committed(card, x, 10).baseAt = at(10),
                card -> CardFixtures.edited(card, x, 10).dirty = false,
                card -> { },
                card -> card.handAdjusted = true,
                card -> card.titleSource = TitleSource.HUMAN,
                card -> {
                    CardFixtures.committed(card, x, 10);
                    card.titleSource = TitleSource.HUMAN;
                },
                card -> {
                    CardFixtures.edited(card, x, 10).dirty = false;
                    card.handAdjusted = true;
                });
        Map<Long, Boolean> expected = kinds.stream().flatMap(kind -> List.of(0, 13, 15).stream().map(days -> {
            Card card = anyCard();
            card.lastSignalAt = now.minusDays(days);
            kind.accept(card);
            return card;
        })).collect(Collectors.toMap(this::create,
                card -> !card.empty() || CompletionRule.expire(card, now).changed()));
        assertThat(expected.values()).contains(true, false);

        expected.forEach((task, seen) -> {
            jdbc.update("UPDATE com.work_record SET last_checked_at = now() WHERE user_id = ?", user);
            jdbc.update("UPDATE com.work_record SET last_checked_at = NULL WHERE task_id = ?", task);
            assertThat(completion.dueCards(now).contains(task)).as("카드 %d", task).isEqualTo(seen);
        });
    }

    @Test
    void 확인한_지_5분이_지난_것을_오래된_것부터_10장_본다() {
        OffsetDateTime now = OffsetDateTime.now();
        List<Long> cards = IntStream.range(0, 12).mapToObj(i -> {
            Card card = anyCard();
            CardFixtures.edited(card, new LineKey(who.deviceId(), "X", "fix/" + i), 10);
            return create(card);
        }).toList();
        IntStream.range(0, 12).forEach(i -> jdbc.update("UPDATE com.work_record SET last_checked_at = ? WHERE task_id = ?",
                now.minusMinutes(5 + i), cards.get(i)));
        jdbc.update("UPDATE com.work_record SET last_checked_at = NULL WHERE task_id = ?", cards.get(3));

        assertThat(completion.dueCards(now)).containsExactly(cards.get(3), cards.get(11), cards.get(10), cards.get(9),
                cards.get(8), cards.get(7), cards.get(6), cards.get(5), cards.get(4), cards.get(2));

        jdbc.update("UPDATE com.work_record SET last_checked_at = ? WHERE user_id = ?", now.minusMinutes(5).plusSeconds(1), user);
        assertThat(completion.dueCards(now)).doesNotContainAnyElementsOf(cards);
    }

    @Test
    void 카드에_적힌_MR_번호를_함께_묻는다() {
        long task = committedCard();
        jdbc.update("UPDATE com.work_record SET mr_iid = 9 WHERE task_id = ?", task);
        check(task, NOT_LANDED);
        assertThat(askedMr).containsExactly(9);
    }

    // ── 확인하기 ──────────────────────────────────────────────

    private static Runnable nothing() {
        return () -> { };
    }

    private void check(long task, LandingState state) {
        service(nothing(), state, null).checkOne(task);
    }

    /** 묻는 동안 meanwhile이 일어나고, 물은 줄마다 같은 답을 주는 GitLab. */
    private WorkRecordCompletionService service(Runnable meanwhile, LandingState state, String error) {
        LandingChecker gitlab = new LandingChecker(null, null, null) {
            @Override
            public Answer ask(CardRepo repo, Collection<CardLine> lines, Integer knownMr) {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).as("DB 연결을 쥐고 묻는다").isFalse();
                askedMr.add(knownMr);
                meanwhile.run();
                return new Answer(lines.stream().collect(Collectors.toMap(line -> line.key, line -> state)), error);
            }
        };
        return new WorkRecordCompletionService(em, store, locks, records, gitlab, txManager);
    }

    private List<Long> due() {
        return completion.dueCards(OffsetDateTime.now());
    }

    // ── 카드 만들기 ────────────────────────────────────────────

    /** fix/a에 커밋이 하나 있는 카드. */
    private long committedCard() {
        pc.folder("X").edit("S1", at(5));
        pc.folder("X").commit(at(10));
        look("S1", "X", 10);
        return onlyCard();
    }

    private void newCommit() {
        pc.folder("X").commit(at(20));
        look("S1", "X", 20);
    }

    /** 이야기만 시작한 카드. */
    private long emptyCard() {
        pc.signal(at(10), "S1", Signal.INTERVIEW, WorkActivity.WORKING, null);
        send();
        return onlyCard();
    }

    private void look(String session, String folder, int minute) {
        pc.signal(at(minute), session, Signal.LOOK, WorkActivity.IDLE, pc.folder(folder));
        send();
    }

    private void send() {
        List<Item> items = pc.drain();
        Parsed body = new Parsed(new Snapshot(1, "0.1.0", List.copyOf(items), List.of()), List.of(),
                items.stream().map(Item::seq).toList());
        assertThat(ingest.ingest(who, body).results()).extracting(Result::code).containsOnly(Code.OK);
    }

    private Card anyCard() {
        Card card = new Card(user, repo);
        card.status = TaskStatus.IMPLEMENTING;
        card.title = "직접 작업";
        card.description = "직접 작업 기록입니다.";
        card.titleSource = TitleSource.FALLBACK;
        card.lastSignalAt = OffsetDateTime.now();
        return card;
    }

    private long create(Card card) {
        return tx.execute(s -> store.create(card, "새 일").taskId);
    }

    private void byHand(Consumer<Card> action) {
        long task = onlyCard();
        tx.executeWithoutResult(s -> {
            Card card = locks.lockCard(task).orElseThrow();
            action.accept(card);
            store.save(card, "사람이 바꿈", "user", user);
        });
    }

    // ── 보기 ──────────────────────────────────────────────────

    private long onlyCard() {
        List<Card> open = tx.execute(s -> store.openCards(user, repo.catalogId()));
        assertThat(open).hasSize(1);
        return open.getFirst().taskId;
    }

    private Card card(long task) {
        return tx.execute(s -> store.findAny(task).orElseThrow());
    }

    private List<String> reasons(long task) {
        return jdbc.queryForList("SELECT reason FROM com.task_status_history WHERE task_id = ? ORDER BY id", String.class, task);
    }

    private OffsetDateTime checkedAt(long task) {
        return jdbc.queryForObject("SELECT last_checked_at FROM com.work_record WHERE task_id = ?", OffsetDateTime.class, task);
    }

    private String checkError(long task) {
        return jdbc.queryForObject("SELECT check_error FROM com.work_record WHERE task_id = ?", String.class, task);
    }

    private String taskRow(long task) {
        return jdbc.queryForObject("SELECT to_jsonb(t)::text FROM com.task t WHERE id = ?", String.class, task);
    }

    /** 이 사용자의 작업·이력·기록·줄·세션 행 전부. */
    private List<String> everything() {
        List<String> all = new ArrayList<>();
        for (String rows : List.of(
                "com.task x WHERE x.requester_id = ?",
                "com.task_status_history x WHERE x.task_id IN (SELECT id FROM com.task WHERE requester_id = ?)",
                "com.work_record x WHERE x.user_id = ?",
                "com.work_record_line x WHERE x.task_id IN (SELECT id FROM com.task WHERE requester_id = ?)",
                "com.work_record_session x WHERE x.device_id IN (SELECT id FROM com.work_record_device WHERE user_id = ?)")) {
            all.addAll(jdbc.queryForList("SELECT to_jsonb(x)::text AS row FROM " + rows + " ORDER BY 1", String.class, user));
        }
        return all;
    }
}
