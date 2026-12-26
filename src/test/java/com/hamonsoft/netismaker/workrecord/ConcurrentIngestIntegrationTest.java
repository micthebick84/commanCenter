package com.hamonsoft.netismaker.workrecord;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.hamonsoft.netismaker.TestcontainersConfig;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.entity.TitleSource;
import com.hamonsoft.netismaker.entity.WorkActivity;
import com.hamonsoft.netismaker.repository.TaskRepository;
import com.hamonsoft.netismaker.service.TaskException;
import com.hamonsoft.netismaker.service.TaskService;
import com.hamonsoft.netismaker.workrecord.FakePc.Signal;
import com.hamonsoft.netismaker.workrecord.wire.IngestReply;
import com.hamonsoft.netismaker.workrecord.wire.IngestReply.Code;
import com.hamonsoft.netismaker.workrecord.wire.IngestReply.Result;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot.Item;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot.LineSignal;
import com.hamonsoft.netismaker.workrecord.wire.SnapshotParser.Parsed;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.hamonsoft.netismaker.workrecord.CardFixtures.at;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 수신과 다른 동작이 겹칠 때, 그리고 토막마다 따로 저장되는 것. 겹치는 순서를 시험이 정하므로 잠금을 빼면 늘 실패한다.
 * Testcontainers 기반 (RUN_TESTCONTAINERS=true 일 때만 실행, 기본은 skip).
 */
@EnabledIfEnvironmentVariable(named = "RUN_TESTCONTAINERS", matches = "true")
@SpringBootTest(properties = {"app.work-record.enabled=true", "app.gitlab.base-url=" + ConcurrentIngestIntegrationTest.GITLAB})
@AutoConfigureMockMvc
@ContextConfiguration(initializers = TestcontainersConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class ConcurrentIngestIntegrationTest {

    static final String GITLAB = "https://git.example.com";
    private static final long WAIT_SECONDS = 20;

    /** PC가 보내는 모양 — 빈 칸은 싣지 않고 시각은 epoch 밀리초다. */
    private static final ObjectMapper WIRE = JsonMapper.builder()
            .serializationInclusion(JsonInclude.Include.NON_NULL)
            .addModule(new SimpleModule().addSerializer(OffsetDateTime.class, new JsonSerializer<>() {
                @Override
                public void serialize(OffsetDateTime at, JsonGenerator out, SerializerProvider provider) throws IOException {
                    out.writeNumber(at.toInstant().toEpochMilli());
                }
            })).build();

    @Autowired private SnapshotIngestService ingest;
    @Autowired private WorkRecordLocks locks;
    @Autowired private JpaCardStore store;
    @Autowired private RepoKeys repoKeys;
    @Autowired private DefaultBranches defaultBranches;
    @Autowired private WorkRecordDeviceService devices;
    @Autowired private TaskService taskService;
    @Autowired private TaskRepository tasks;
    @Autowired private PlatformTransactionManager txManager;
    @Autowired private TransactionTemplate tx;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;

    private final ExecutorService threads = Executors.newCachedThreadPool();
    private WorkRecordRows rows;
    private String user;
    private CardRepo repo;
    private Pc a;
    private Pc b;

    /** 한 PC와 그 기기. */
    private record Pc(DevicePrincipal who, FakePc pc) {}

    @BeforeEach
    void setUp() {
        rows = new WorkRecordRows(jdbc);
        user = rows.user();
        repo = rows.repo();
        a = pc("a");
        b = pc("b");
    }

    @AfterEach
    void cleanUp() {
        threads.shutdownNow();
        rows.deleteAll();
    }

    // ── 겹침 ──────────────────────────────────────────────────

    @Test
    void 두_PC가_동시에_같은_브랜치를_보내도_카드가_한_장() throws Exception {
        for (int n = 1; n <= 20; n++) {
            CyclicBarrier start = new CyclicBarrier(2);
            List<Future<IngestReply>> replies = new ArrayList<>();
            for (Pc pc : List.of(a, b)) {
                pc.pc().folder("X" + n).switchTo("feat/" + n);
                Parsed body = edited(pc, "S" + n, "X" + n, n);
                replies.add(threads.submit(() -> {
                    start.await(WAIT_SECONDS, TimeUnit.SECONDS);
                    return ingest.ingest(pc.who(), body);
                }));
            }
            for (Future<IngestReply> reply : replies) {
                assertThat(codes(reply.get(WAIT_SECONDS, TimeUnit.SECONDS))).as("%d번째", n).containsExactly(Code.OK);
            }
        }
        assertThat(openCards()).hasSize(20)
                .allSatisfy(card -> assertThat(card.lines.keySet()).extracting(LineKey::deviceId)
                        .containsExactlyInAnyOrder(a.who().deviceId(), b.who().deviceId()));
    }

    /** 카드를 읽은 뒤에 지우면, 읽어 둔 값이 지운 것을 덮어 카드가 되살아날 수 있다. */
    @Test
    void 보내는_중에_사람이_지워도_500이_없고_카드가_되살아나지_않는다() throws Exception {
        a.pc().signal(at(10), "S1", Signal.INTERVIEW, WorkActivity.WORKING, null);
        assertThat(codes(ingest.ingest(a.who(), waiting(a)))).containsExactly(Code.OK);
        long task = onlyOpenCard().taskId;

        AtomicReference<Future<Integer>> removing = new AtomicReference<>();
        IngestReply reply = interrupted(() -> removing.set(startAside(() -> deleteByUser(task))))
                .ingest(a.who(), edited(a, "S1", "X", 20));

        assertThat(codes(reply)).containsExactly(Code.OK);
        assertThat(removing.get().get(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo(204);
        assertRemoved(task);
        assertThat(codes(ingest.ingest(a.who(), edited(a, "S1", "X", 30)))).containsExactly(Code.OK);
        assertRemoved(task);
        assertThat(openCards()).isEmpty();
    }

    /** 잠그기 전에 카드를 읽어 두면, 기다렸다가 옛 값으로 적는다. */
    @Test
    void 지우는_중에_온_신호는_지운_카드를_보고_적는다() throws Exception {
        assertThat(codes(ingest.ingest(a.who(), edited(a, "S1", "X", 10)))).containsExactly(Code.OK);
        long task = onlyOpenCard().taskId;

        Future<IngestReply> reply = tx.execute(s -> {
            taskService.softDelete(task, user, false);
            return startAside(() -> ingest.ingest(a.who(), edited(a, "S1", "X", 20)));
        });

        assertThat(codes(reply.get(WAIT_SECONDS, TimeUnit.SECONDS))).containsExactly(Code.OK);
        assertRemoved(task);
        assertThat(openCards()).isEmpty();
        assertThat(card(task).lines.values()).singleElement()
                .satisfies(line -> assertThat(line.editedAt).isAtSameInstantAs(at(20)));
    }

    @Test
    void 다시_열기와_새_카드가_겹치면_하나만_열쇠를_갖는다() throws Exception {
        assertThat(codes(ingest.ingest(a.who(), edited(a, "S1", "X", 10)))).containsExactly(Code.OK);
        long first = onlyOpenCard().taskId;
        finish(first, 30);

        // 여는 동안 온 수정은 연 카드에 적힌다
        AtomicReference<Future<IngestReply>> sending = new AtomicReference<>();
        assertThat(reopen(first, () -> sending.set(startAside(() -> ingest.ingest(a.who(), edited(a, "S1", "X", 40))))))
                .isTrue();
        assertThat(codes(sending.get().get(WAIT_SECONDS, TimeUnit.SECONDS))).containsExactly(Code.OK);
        assertThat(cardsWithKey()).containsExactly(first);
        assertThat(card(first).lines.values()).singleElement()
                .satisfies(line -> assertThat(line.editedAt).isAtSameInstantAs(at(40)));

        // 새 카드가 생기는 동안에는 열지 못한다
        finish(first, 50);
        AtomicReference<Future<Boolean>> reopening = new AtomicReference<>();
        IngestReply reply = interrupted(() -> reopening.set(startAside(() -> reopen(first, () -> {}))))
                .ingest(a.who(), edited(a, "S1", "X", 60));
        assertThat(codes(reply)).containsExactly(Code.OK);
        assertThat(reopening.get().get(WAIT_SECONDS, TimeUnit.SECONDS)).isFalse();
        assertThat(cardsWithKey()).hasSize(1).doesNotContain(first);
    }

    /** 잠그는 쪽은 이 카드를 보고 판정한다. 기다리기 전에 읽은 것이면 방금 받은 수정을 모르고 끝낼 수 있다. */
    @Test
    void 잠근_카드에는_기다리는_동안_받은_것이_들어_있다() throws Exception {
        assertThat(codes(ingest.ingest(a.who(), edited(a, "S1", "X", 10)))).containsExactly(Code.OK);
        long task = onlyOpenCard().taskId;

        AtomicReference<Future<Card>> locking = new AtomicReference<>();
        IngestReply reply = interrupted(() -> locking.set(startAside(() -> tx.execute(s -> locks.lockCard(task).orElseThrow()))))
                .ingest(a.who(), edited(a, "S1", "X", 20));

        assertThat(codes(reply)).containsExactly(Code.OK);
        assertThat(locking.get().get(WAIT_SECONDS, TimeUnit.SECONDS).lines.values()).singleElement()
                .satisfies(line -> assertThat(line.editedAt).isAtSameInstantAs(at(20)));
    }

    /** 끝없이 기다리면, 멈춘 트랜잭션 하나 뒤로 그 사람의 요청이 DB 연결을 하나씩 쥔 채 쌓인다. */
    @Test
    void 잠금을_오래_기다리면_RETRY로_끝내고_풀린_뒤에는_받는다() {
        Parsed body = edited(a, "S1", "X", 10);
        IngestReply reply = tx.execute(s -> {
            locks.lockUser(user);
            return await(startAside(() -> ingest.ingest(a.who(), body)));
        });
        assertThat(codes(reply)).containsExactly(Code.RETRY);
        assertThat(openCards()).isEmpty();

        assertThat(codes(ingest.ingest(a.who(), body))).containsExactly(Code.OK);
        assertThat(openCards()).hasSize(1);
    }

    @Test
    void 직접_작업이_아니거나_지운_것이면_잠글_카드가_없다() throws Exception {
        Task task = Task.create(repo.ownerRepo(), "main", "보통 작업", "d", user, 3, List.of(), "claude-opus-5-5", "high");
        long normal = tasks.saveAndFlush(task).getId();
        tx.executeWithoutResult(s -> {
            assertThat(locks.lockCard(normal)).isEmpty();
            assertThat(locks.lockCard(Long.MAX_VALUE)).isEmpty();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pg_locks WHERE locktype = 'advisory'"
                    + " AND pid = pg_backend_pid()", Long.class)).isZero();
        });

        assertThat(codes(ingest.ingest(a.who(), edited(a, "S1", "X", 10)))).containsExactly(Code.OK);
        long card = onlyOpenCard().taskId;
        assertThat(tx.<Optional<Card>>execute(s -> locks.lockCard(card))).isPresent();
        assertThat(deleteByUser(card)).isEqualTo(204);
        assertThat(tx.<Optional<Card>>execute(s -> locks.lockCard(card))).isEmpty();

        // 트랜잭션이 없으면 잠그자마자 풀려 아무것도 지키지 못한다
        assertThatThrownBy(() -> locks.lockUser(user)).isInstanceOf(IllegalTransactionStateException.class);
    }

    // ── 토막마다 따로 저장된다 ──────────────────────────────────

    @Test
    void 세_번째_토막이_실패하면_앞_둘은_남고_뒤는_결과에_없다(CapturedOutput output) {
        List<Item> items = new ArrayList<>();
        for (int n = 1; n <= 4; n++) {
            FakePc.Folder folder = a.pc().folder("X" + n);
            folder.edit("S" + n, at(n));
            a.pc().signal(at(n), "S" + n, Signal.LOOK, WorkActivity.WORKING, folder);
        }
        items.addAll(a.pc().drain());
        Item third = items.get(2);
        items.set(2, new Item(third.seq(), third.session(), List.of(withSha(third.lines().getFirst(), "f".repeat(50)))));

        assertThat(codes(ingest.ingest(a.who(), parsed(items)))).containsExactly(Code.OK, Code.OK, Code.RETRY);
        assertThat(output.getOut()).as("프록시가 아니라 우리 코드의 줄")
                .containsPattern("DataIntegrityViolationException \\((CardRules|JpaCardStore)[\\w$]*:\\d+\\)");
        assertThat(openCards()).hasSize(2);
        assertThat(sessions()).containsExactly("S1", "S2");
        long lines = historyLines();

        items.set(2, third);
        assertThat(codes(ingest.ingest(a.who(), parsed(items)))).containsExactly(Code.OK, Code.OK, Code.OK, Code.OK);
        assertThat(openCards()).hasSize(4);
        assertThat(sessions()).containsExactly("S1", "S2", "S3", "S4");
        assertThat(historyLines()).as("다시 받은 앞 둘은 이력을 더하지 않는다").isEqualTo(lines + 2);
    }

    /** 한 토막이 오늘의 마지막 카드를 만들고 그다음 카드에서 걸린다. 앞엣것이 남으면 PC가 그 토막을 다시 보내도 또 걸린다. */
    @Test
    void 하루_한도에_걸린_토막은_쓴_것을_모두_되돌린다() {
        tx.executeWithoutResult(s -> {
            for (int n = 1; n < WorkRecordLimits.NEW_CARDS_PER_DAY; n++) store.create(anyCard(), "새 일");
        });
        List<String> before = everything();

        for (String folder : List.of("X", "Y")) {
            a.pc().folder(folder).edit("S1", at(20));
            a.pc().signal(at(20), "S1", Signal.LOOK, WorkActivity.WORKING, a.pc().folder(folder));
        }
        a.pc().signal(at(21), "S2", Signal.LOOK, WorkActivity.WORKING, null);
        Parsed body = waiting(a);
        assertThat(body.snapshot().items()).extracting(item -> item.lines().size()).containsExactly(2, 0);
        assertThat(codes(ingest.ingest(a.who(), body))).containsExactly(Code.CARD_LIMIT);
        assertThat(everything()).isEqualTo(before);

        jdbc.update("UPDATE com.work_record SET created_at = created_at - INTERVAL '2 days' WHERE user_id = ?", user);
        assertThat(codes(ingest.ingest(a.who(), body))).as("하루가 지나면 그 토막이 그대로 들어간다")
                .containsExactly(Code.OK, Code.OK);
        assertThat(cardsWithKey()).hasSize(2);
    }

    // ── 작업 행을 건드리지 않는 것 ───────────────────────────────

    @Test
    void 활동_신호는_updated_at을_안_바꾼다() {
        assertThat(codes(ingest.ingest(a.who(), edited(a, "S1", "X", 10)))).containsExactly(Code.OK);
        long task = onlyOpenCard().taskId;
        String before = taskRow(task);
        OffsetDateTime signalled = onlyOpenCard().lastSignalAt;

        a.pc().signal(at(20), "S1", Signal.LOOK, WorkActivity.ASKING, a.pc().folder("X"));
        assertThat(codes(ingest.ingest(a.who(), waiting(a)))).containsExactly(Code.OK);
        assertThat(codes(ingest.ingest(a.who(), edited(a, "S1", "X", 30)))).containsExactly(Code.OK);

        assertThat(taskRow(task)).isEqualTo(before);
        assertThat(onlyOpenCard().lastSignalAt).isAfterOrEqualTo(signalled);
        assertThat(tx.<List<SessionState>>execute(s -> store.sessionsOf(task))).singleElement()
                .satisfies(session -> assertThat(session.activityAt).isAtSameInstantAs(at(30)));
    }

    @Test
    void 보통_작업에_붙은_세션은_상태_이력_head_sha를_안_바꾼다() {
        Task task = Task.create(repo.ownerRepo(), "main", "보통 작업", "d", user, 3, List.of(), "claude-opus-5-5", "high");
        task.setGitUrl(repo.gitUrl());
        task.setStatus(TaskStatus.PR_CREATED);
        task.setHeadSha("a".repeat(40));
        long id = tasks.saveAndFlush(task).getId();
        String before = taskRow(id);

        FakePc.Folder folder = a.pc().folder("X");
        folder.switchTo("netismaker/task-" + id + "-shop");
        assertThat(codes(ingest.ingest(a.who(), edited(a, "S1", "X", 10)))).containsExactly(Code.OK);
        folder.commit(at(20));
        a.pc().signal(at(20), "S1", Signal.LOOK, WorkActivity.WORKING, folder);
        assertThat(codes(ingest.ingest(a.who(), waiting(a)))).containsExactly(Code.OK);

        assertThat(taskRow(id)).isEqualTo(before);
        assertThat(historyLines()).isZero();
        assertThat(openCards()).as("직접 작업 카드는 생기지 않는다").isEmpty();
        assertThat(tx.<List<SessionState>>execute(s -> store.sessionsOf(id))).hasSize(1);
        LineKey key = new LineKey(a.who().deviceId(), "X", "netismaker/task-" + id + "-shop");
        assertThat(tx.<Optional<CardLine>>execute(s -> store.linkedLine(id, key)))
                .hasValueSatisfying(line -> assertThat(line.ownAt).isAtSameInstantAs(at(20)));
    }

    // ── 지우기 ────────────────────────────────────────────────

    /** 진짜 요청으로 — 토큰으로 받고, 사람이 작업 화면에서 지운다. */
    @Test
    void 삭제하면_열쇠가_풀리고_같은_세션은_카드를_다시_안_만든다() throws Exception {
        String token = devices.issue(user, a.who().pcName()).token();
        sendOverHttp(token, edited(a, "S1", "X", 10));
        long task = onlyOpenCard().taskId;
        // 다른 PC의 세션도 이 카드에 붙어 있다
        tx.executeWithoutResult(s -> {
            SessionState other = store.session(b.who().deviceId(), "S9");
            other.taskId = task;
            store.save(other);
        });
        assertThat(cardsWithKey()).containsExactly(task);

        assertThat(deleteByUser(task)).isEqualTo(204);
        assertRemoved(task);
        assertThat(jdbc.queryForList("SELECT reason FROM com.task_status_history WHERE task_id = ? ORDER BY id",
                String.class, task)).containsExactly("코드 수정", "삭제");
        assertThat(jdbc.queryForList("SELECT session_id FROM com.work_record_session"
                + " WHERE removed_task_id = ? AND removed_catalog_id = ? AND removed_at IS NOT NULL ORDER BY session_id",
                String.class, task, repo.catalogId())).containsExactly("S1", "S9");
        assertThat(deleteByUser(task)).as("이미 지운 작업").isEqualTo(404);

        sendOverHttp(token, edited(a, "S1", "X", 20));
        assertThat(openCards()).isEmpty();
        assertRemoved(task);

        sendOverHttp(token, edited(a, "S2", "X", 30));
        assertThat(cardsWithKey()).as("다른 세션은 그 열쇠로 새 카드를 만든다").hasSize(1).doesNotContain(task);
    }

    @Test
    void 카탈로그에서_지운_레포의_카드도_지울_수_있다() throws Exception {
        assertThat(codes(ingest.ingest(a.who(), edited(a, "S1", "X", 10)))).containsExactly(Code.OK);
        long task = onlyOpenCard().taskId;
        jdbc.update("DELETE FROM com.repo_catalog WHERE id = ?", repo.catalogId());

        assertThat(deleteByUser(task)).isEqualTo(204);
        assertRemoved(task);
    }

    // ── 끼어들기 ──────────────────────────────────────────────

    /** 규칙이 열린 카드를 처음 읽은 바로 뒤에 끼어드는 수신. 읽은 값이 낡을 수 있는 가장 이른 때다. */
    private SnapshotIngestService interrupted(Runnable meanwhile) {
        AtomicBoolean first = new AtomicBoolean(true);
        CardStore interrupted = (CardStore) Proxy.newProxyInstance(CardStore.class.getClassLoader(),
                new Class<?>[]{CardStore.class}, (proxy, method, args) -> {
                    try {
                        Object result = method.invoke(store, args);
                        if (method.getName().equals("openCards") && first.getAndSet(false)) meanwhile.run();
                        return result;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        return new SnapshotIngestService(interrupted, locks, repoKeys, defaultBranches, GITLAB, txManager);
    }

    /** 다른 연결에서 시작해, 끝나거나 잠금에 걸려 설 때까지 둔다. 잠금이 없으면 여기서 끝까지 간다. */
    private <T> Future<T> startAside(Callable<T> other) {
        Future<T> running = threads.submit(other);
        long deadline = System.nanoTime() + Duration.ofSeconds(WAIT_SECONDS).toNanos();
        while (!running.isDone() && !someoneWaits()) {
            if (System.nanoTime() > deadline) throw new AssertionError("끝나지도 잠금에 걸리지도 않는다");
            Thread.onSpinWait();
        }
        return running;
    }

    private static <T> T await(Future<T> running) {
        try {
            return running.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("답이 오지 않는다", e);
        }
    }

    private boolean someoneWaits() {
        return jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM pg_locks WHERE NOT granted)", Boolean.class);
    }

    private boolean reopen(long task, Runnable meanwhile) {
        try {
            tx.executeWithoutResult(s -> {
                Card card = locks.lockCard(task).orElseThrow();
                String key = CardActions.keyOf(card).orElseThrow();
                Optional<Card> holder = store.openCards(user, repo.catalogId()).stream()
                        .filter(other -> key.equals(other.key)).findFirst();
                meanwhile.run();
                CardActions.reopen(card, holder, Map.of(), OffsetDateTime.now());
                store.save(card, "사람이 다시 엶", "user", user);
            });
            return true;
        } catch (TaskException conflict) {
            return false;
        }
    }

    private void finish(long task, int minute) {
        tx.executeWithoutResult(s -> {
            Card card = locks.lockCard(task).orElseThrow();
            CardActions.finish(card, at(minute));
            store.save(card, "사람이 끝냄", "user", user);
        });
        assertThat(cardsWithKey()).isEmpty();
    }

    private int deleteByUser(long task) throws Exception {
        return mvc.perform(delete("/api/tasks/" + task).with(jwt()
                .jwt(j -> j.claim("username", user).claim("authorities", List.of("ROLE_USER")))
                .authorities(new SimpleGrantedAuthority("ROLE_USER")))).andReturn().getResponse().getStatus();
    }

    // ── 보내기 ────────────────────────────────────────────────

    private Pc pc(String name) {
        return new Pc(new DevicePrincipal(rows.device(user, name), user, name), new FakePc(name, WorkRecordRows.hash(repo)));
    }

    /** 그 폴더를 고치고 만든 본문. */
    private static Parsed edited(Pc pc, String session, String folder, int minute) {
        pc.pc().folder(folder).edit(session, at(minute));
        pc.pc().signal(at(minute), session, Signal.LOOK, WorkActivity.WORKING, pc.pc().folder(folder));
        return waiting(pc);
    }

    private static Parsed waiting(Pc pc) {
        return parsed(pc.pc().drain());
    }

    private static Parsed parsed(List<Item> items) {
        return new Parsed(new Snapshot(1, "0.1.0", List.copyOf(items), List.of()), List.of(),
                items.stream().map(Item::seq).toList());
    }

    private static LineSignal withSha(LineSignal l, String sha) {
        return new LineSignal(l.seq(), l.repo(), l.checkout(), l.branch(), l.session(), l.editedAt(), l.dirty(), sha,
                l.editedAt(), l.ownTitle(), l.stepsDone(), l.stepsTotal(), l.stepsAt());
    }

    private void sendOverHttp(String token, Parsed body) throws Exception {
        mvc.perform(post("/api/work-records/ingest/v1/snapshots").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(WIRE.writeValueAsBytes(body.snapshot())))
                .andExpect(status().isOk());
    }

    private static List<Code> codes(IngestReply reply) {
        return reply.results().stream().map(Result::code).toList();
    }

    // ── 보기 ──────────────────────────────────────────────────

    private Card anyCard() {
        Card card = new Card(user, repo);
        card.status = TaskStatus.IMPLEMENTING;
        card.title = "직접 작업";
        card.description = "직접 작업 기록입니다.";
        card.titleSource = TitleSource.FALLBACK;
        card.lastSignalAt = OffsetDateTime.now();
        return card;
    }

    private List<Card> openCards() {
        return tx.execute(s -> store.openCards(user, repo.catalogId()));
    }

    private Card onlyOpenCard() {
        assertThat(openCards()).hasSize(1);
        return openCards().getFirst();
    }

    private Card card(long task) {
        return tx.execute(s -> store.find(task).orElseThrow());
    }

    private List<Long> cardsWithKey() {
        return jdbc.queryForList("SELECT task_id FROM com.work_record WHERE user_id = ? AND card_key IS NOT NULL",
                Long.class, user);
    }

    private void assertRemoved(long task) {
        assertThat(jdbc.queryForMap("SELECT t.deleted_at IS NOT NULL AS deleted, r.card_key, r.removed_reason"
                + " FROM com.task t JOIN com.work_record r ON r.task_id = t.id WHERE t.id = ?", task))
                .containsEntry("deleted", true).containsEntry("card_key", null).containsEntry("removed_reason", "USER");
    }

    private String taskRow(long task) {
        return jdbc.queryForObject("SELECT to_jsonb(t)::text FROM com.task t WHERE id = ?", String.class, task);
    }

    private List<String> sessions() {
        return jdbc.queryForList("SELECT session_id FROM com.work_record_session WHERE device_id = ? ORDER BY session_id",
                String.class, a.who().deviceId());
    }

    private long historyLines() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM com.task_status_history h JOIN com.task t ON t.id = h.task_id"
                + " WHERE t.requester_id = ?", Long.class, user);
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
