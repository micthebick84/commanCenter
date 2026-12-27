package com.hamonsoft.netismaker.workrecord;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hamonsoft.netismaker.TestcontainersConfig;
import com.hamonsoft.netismaker.dto.WorkRecordView;
import com.hamonsoft.netismaker.entity.MrState;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.entity.TitleSource;
import com.hamonsoft.netismaker.entity.WorkActivity;
import com.hamonsoft.netismaker.repository.TaskRepository;
import com.hamonsoft.netismaker.repository.WorkRecordLineRepository;
import com.hamonsoft.netismaker.repository.WorkRecordRepository;
import com.hamonsoft.netismaker.repository.WorkRecordSessionRepository;
import com.hamonsoft.netismaker.service.GitLabProjectClient;
import com.hamonsoft.netismaker.service.GitLabProjectClient.Raw;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 화면용 묶음과 사람의 동작을 실제 DB와 HTTP로 본다. GitLab만 가짜다. 받는 스위치는 꺼 둔 채다 — 화면과 동작은 그와 무관하다.
 * Testcontainers 기반 (RUN_TESTCONTAINERS=true 일 때만 실행, 기본은 skip).
 */
@EnabledIfEnvironmentVariable(named = "RUN_TESTCONTAINERS", matches = "true")
@SpringBootTest(properties = {"app.gitlab.base-url=https://git.example.com", "app.gitlab.token=FAKE-token"})
@AutoConfigureMockMvc
@ContextConfiguration(initializers = TestcontainersConfig.class)
class WorkRecordViewIntegrationTest {

    private static final String SHA = "c".repeat(40);
    private static final String CHECKOUT = "CHECKOUT-MARK";
    private static final String SESSION = "SESSION-MARK";

    @Autowired private WorkRecordViewLoader loader;
    @Autowired private WorkRecordCompletionService completion;
    @Autowired private WorkRecordRepository records;
    @Autowired private WorkRecordLineRepository lineRows;
    @Autowired private WorkRecordSessionRepository sessionRows;
    @Autowired private JpaCardStore store;
    @Autowired private TaskRepository tasks;
    @Autowired private TransactionTemplate tx;
    @Autowired private EntityManagerFactory emf;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;

    @MockitoBean private GitLabProjectClient gitlab;

    private WorkRecordRows rows;
    private String user;
    private CardRepo repo;
    private long office;
    private long home;
    private final OffsetDateTime now = OffsetDateTime.now().truncatedTo(ChronoUnit.SECONDS);

    @BeforeEach
    void setUp() {
        rows = new WorkRecordRows(jdbc);
        user = rows.user();
        repo = rows.repo();
        office = rows.device(user, "office");
        home = rows.device(user, "home");
        when(gitlab.configured()).thenReturn(true);
    }

    @AfterEach
    void cleanUp() {
        rows.deleteAll();
    }

    // ── 묶음 ──────────────────────────────────────────────────

    @Test
    void 목록_20건에_묶음_조회가_3번() {
        List<Long> ids = IntStream.range(0, 20).mapToObj(i -> {
            long task = card(c -> committed(c, office, "fix/" + i, 10));
            session(task, office, "s" + i, WorkActivity.IDLE, 1);
            return task;
        }).toList();
        Statistics stats = emf.unwrap(SessionFactory.class).getStatistics();
        boolean wasEnabled = stats.isStatisticsEnabled();
        try {
            stats.setStatisticsEnabled(true);
            stats.clear();
            Map<Long, WorkRecordView> views = loader.forList(ids);
            assertThat(views).hasSize(20);
            assertThat(views.get(ids.get(3)).sessions()).isEmpty();
            assertThat(views.get(ids.get(3)).pcs()).containsExactly("office");
            assertThat(stats.getPrepareStatementCount()).isEqualTo(3);
        } finally {
            stats.setStatisticsEnabled(wasEnabled);
        }
    }

    @Test
    void 빈_목록은_묻지_않는다() {
        assertThat(loader.forList(List.of())).isEmpty();
        assertThat(loader.detail(-1)).isNull();
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "WORKING, 30,  WORKING", "WORKING, 31,  -",
            "ASKING,  720, ASKING",  "ASKING,  721, -",
            "IDLE,    99999, IDLE",
            "WORKING, -, -", "ASKING, -, -", "-, 1, -"})
    void 활동은_오래되면_알_수_없다(WorkActivity activity, Integer minutesAgo, String shown) {
        long task = card(c -> { });
        session(task, office, SESSION, activity, minutesAgo);

        WorkRecordView view = fixedLoader().detail(task);

        assertThat(view.activity()).isEqualTo(shown);
        assertThat(view.sessions()).singleElement().extracting(WorkRecordView.Session::activity).isEqualTo(shown);
    }

    @Test
    void 삼십일분_전_작업_중은_활동이_null이고_마지막_신호는_남는다() {
        long task = card(c -> c.lastSignalAt = now.minusMinutes(31));
        session(task, office, SESSION, WorkActivity.WORKING, 31);

        WorkRecordView view = fixedLoader().detail(task);

        assertThat(view.activity()).isNull();
        assertThat(view.lastSignalAt()).isEqualTo(now.minusMinutes(31));
    }

    @Test
    void 여러_세션은_작업_중_답_기다림_쉼_순서이고_멈춘_작업_중은_쉬는_세션을_가리지_않는다() {
        long stale = card(c -> { });
        session(stale, office, "a", WorkActivity.WORKING, 31);
        session(stale, home, "b", WorkActivity.IDLE, 1);
        long busy = card(c -> { });
        session(busy, office, "c", WorkActivity.IDLE, 0);
        session(busy, office, "d", WorkActivity.ASKING, 5);
        session(busy, home, "e", WorkActivity.WORKING, 29);

        Map<Long, WorkRecordView> views = fixedLoader().forList(List.of(stale, busy));

        assertThat(views.get(stale).activity()).isEqualTo("IDLE");
        assertThat(views.get(busy).activity()).isEqualTo("WORKING");
        assertThat(fixedLoader().detail(busy).sessions()).extracting(WorkRecordView.Session::activity)
                .containsExactly("IDLE", "ASKING", "WORKING");
    }

    @Test
    void PC는_가장_최근에_쓴_것이_먼저다() {
        long task = card(c -> {
            committed(c, office, "fix/a", 20);
            committed(c, home, "fix/b", 10);   // 더 최근
        });
        assertThat(loader.detail(task).pcs()).containsExactly("home", "office");

        session(task, office, SESSION, WorkActivity.IDLE, -60);   // 줄보다 뒤의 세션 신호
        assertThat(loader.detail(task).pcs()).containsExactly("office", "home");
    }

    @Test
    void 두_줄_가운데_하나만_올라갔으면_반영이_아니다() {
        long task = card(c -> {
            land(committed(c, office, "fix/a", 10), "main");
            committed(c, home, "fix/b", 5);
        });
        WorkRecordView view = loader.detail(task);
        assertThat(view.landed()).isFalse();
        assertThat(view.landedBranch()).isNull();

        long all = card(c -> {
            land(committed(c, office, "fix/c", 10), "main");
            land(committed(c, home, "fix/d", 5), "release");
        });
        assertThat(loader.detail(all)).extracting(WorkRecordView::landed, WorkRecordView::landedBranch)
                .containsExactly(true, "release");   // 가장 늦은 커밋의 줄
    }

    @Test
    void 마지막_근거가_커밋_없는_줄이어도_끝난_카드에_커밋과_반영_브랜치가_나온다() {
        long task = card(c -> {
            land(committed(c, office, "fix/a", 10), "main");
            c.lines.computeIfAbsent(new LineKey(office, CHECKOUT, "tmp"), CardLine::new).editedAt = now.minusMinutes(1);
            c.status = TaskStatus.CLOSED;
            c.closedAt = now;
        });

        WorkRecordView view = loader.detail(task);

        assertThat(view.branch()).isEqualTo("tmp");
        assertThat(view.commitSha()).isEqualTo(SHA);
        assertThat(view.commitTitle()).isEqualTo("커밋 fix/a");
        assertThat(view.landedBranch()).isEqualTo("main");
    }

    @Test
    void 카드의_칸들이_그대로_실린다() {
        long continued = card(c -> { });
        long task = card(c -> {
            c.continuedFrom = continued;
            c.planWrittenAt = now;
            c.designed = true;
            c.stagePinned = true;
            c.mrIid = 4;
            c.mrUrl = "https://git.example.com/a/-/merge_requests/4";
            c.mrState = MrState.MERGED;
            c.mrTarget = "release";
        });
        jdbc.update("UPDATE com.work_record SET check_error = 'GitLab 응답 403' WHERE task_id = ?", task);

        WorkRecordView view = loader.detail(task);

        assertThat(view.recordOnly()).isTrue();
        assertThat(view.mr()).isEqualTo(new WorkRecordView.Mr(4, "https://git.example.com/a/-/merge_requests/4",
                "MERGED", "release"));
        assertThat(view).extracting(WorkRecordView::continuedFromTaskId, WorkRecordView::planWritten,
                        WorkRecordView::designed, WorkRecordView::stagePinned, WorkRecordView::checkError,
                        WorkRecordView::landed, WorkRecordView::branch, WorkRecordView::commitSha)
                .containsExactly(continued, true, true, true, "GitLab 응답 403", false, null, null);
    }

    @Test
    void 앞_일의_진행_수는_보이지_않는다() {
        long task = card(c -> {
            c.baseAt = now.minusMinutes(30);
            steps(committed(c, office, "fix/a", 10), 7, 7, 40);       // 카드보다 앞
            steps(committed(c, home, "fix/b", 20), 1, 3, 10).stepsBaseAt = now.minusMinutes(10); // 줄의 기준과 같은 때
        });
        WorkRecordView view = loader.detail(task);
        assertThat(view.stepsDone()).isNull();
        assertThat(view.stepsTotal()).isNull();

        long mine = card(c -> {
            steps(committed(c, office, "fix/c", 10), 2, 5, 20);
            steps(committed(c, home, "fix/d", 20), 4, 7, 5);
        });
        assertThat(loader.detail(mine)).extracting(WorkRecordView::stepsDone, WorkRecordView::stepsTotal)
                .containsExactly(4, 7);
    }

    @Test
    void 보통_작업에는_키가_null이고_예전_칸은_그대로() throws Exception {
        long plain = plainTask();

        JsonNode body = body(get("/api/tasks/" + plain), user, false, 200);
        assertThat(body.has("workRecord")).isTrue();
        assertThat(body.get("workRecord").isNull()).isTrue();
        assertThat(body.get("title").asText()).isEqualTo("보통");
        assertThat(body.get("status").asText()).isEqualTo("PENDING");

        // 그 작업 브랜치의 줄만 있고 붙은 세션이 없으면 여전히 null
        jdbc.update("INSERT INTO com.work_record_line (task_id, device_id, checkout_id, branch, seq)"
                + " VALUES (?, ?, ?, 'netismaker/task-1', 1)", plain, office, CHECKOUT);
        assertThat(loader.detail(plain)).isNull();

        session(plain, home, SESSION, WorkActivity.WORKING, 3);
        JsonNode view = body(get("/api/tasks"), user, false, 200).get("content").get(0).get("workRecord");
        assertThat(view.get("recordOnly").asBoolean()).isFalse();
        assertThat(view.get("activity").asText()).isEqualTo("WORKING");
        assertThat(view.get("pcs")).singleElement().extracting(JsonNode::asText).isEqualTo("home");
        assertThat(view.get("lastSignalAt").isNull()).isFalse();
        assertThat(view.get("branch").isNull()).isTrue();
        assertThat(view.get("sessions")).isEmpty();
        assertThat(body(get("/api/tasks/" + plain), user, false, 200).get("workRecord").get("sessions")).hasSize(1);
    }

    @Test
    void 일반_사용자_응답에도_비밀이_없다() throws Exception {
        long task = card(c -> committed(c, office, "fix/a", 10));
        session(task, office, SESSION, WorkActivity.IDLE, 1);
        long closed = card(c -> {
            committed(c, office, "fix/b", 10);
            c.status = TaskStatus.CLOSED;
            c.closedAt = now;
        });
        String tokenHash = jdbc.queryForObject("SELECT token_hash FROM com.work_record_device WHERE id = ?",
                String.class, office);

        String all = text(get("/api/tasks"), user, false, 200)
                + text(get("/api/tasks/" + task), user, false, 200)
                + text(get("/api/tasks/closed"), user, false, 200)
                + text(post("/api/tasks/" + closed + "/work-record/title").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"새 제목\"}"), user, false, 200);

        assertThat(all).contains("office", SHA).doesNotContain(tokenHash, CHECKOUT, SESSION,
                "tokenHash", "checkoutId", "deviceId", "\"sessionId\"");
    }

    @Test
    void 종료_목록에_MR이나_반영_커밋이_나온다() throws Exception {
        card(c -> {
            land(committed(c, office, "fix/a", 10), "main");
            c.mrIid = 5;
            c.mrUrl = "https://git.example.com/a/-/merge_requests/5";
            c.mrState = MrState.MERGED;
            c.mrTarget = "main";
            c.status = TaskStatus.CLOSED;
            c.closedAt = now;
        });

        JsonNode view = body(get("/api/tasks/closed"), user, false, 200).get("content").get(0).get("workRecord");

        assertThat(view.get("mr").get("url").asText()).endsWith("/5");
        assertThat(view.get("commitSha").asText()).isEqualTo(SHA);
        assertThat(view.get("landedBranch").asText()).isEqualTo("main");
        assertThat(view.get("sessions")).isEmpty();
    }

    // ── 사람의 동작 ───────────────────────────────────────────

    @Test
    void 방금_올린_커밋이_있는_카드를_되돌리면_다음_판정에도_남는다() throws Exception {
        long task = card(c -> committed(c, office, "fix/a", 90));
        inMain();

        JsonNode body = body(stage(task, "INTERVIEWING"), user, false, 200);
        assertThat(body.get("status").asText()).isEqualTo("INTERVIEWING");
        assertThat(body.get("workRecord").get("stagePinned").asBoolean()).isTrue();
        assertThat(body.get("workRecord").get("landed").asBoolean()).isFalse();

        completion.checkOne(task);

        assertThat(status(task)).isEqualTo("인터뷰중");
        assertThat(history(task)).endsWith("user/" + user + "/구현중→인터뷰중/단계 바꿈");
    }

    @Test
    void 동작마다_이력이_한_줄이고_바뀐_것이_없으면_없다() throws Exception {
        long task = card(c -> { });
        int created = history(task).size();

        body(title(task, "새 제목"), user, false, 200);
        body(title(task, "새 제목"), user, false, 200);
        body(stage(task, "DESIGNING"), user, false, 200);
        body(stage(task, "DESIGNING"), user, false, 200);
        body(post("/api/tasks/" + task + "/work-record/finish"), "admin1", true, 200);
        JsonNode reopened = body(post("/api/tasks/" + task + "/work-record/reopen"), user, false, 200);

        assertThat(reopened.get("status").asText()).isEqualTo("IMPLEMENTING");
        assertThat(reopened.get("title").asText()).isEqualTo("새 제목");
        assertThat(history(task).subList(created, history(task).size())).containsExactly(
                "user/" + user + "/구현중→구현중/제목 바꿈",
                "user/" + user + "/구현중→디자인중/단계 바꿈",
                "user/admin1/디자인중→작업종료/끝났다고 표시",
                "user/" + user + "/작업종료→구현중/다시 열기");
    }

    @Test
    void 거절은_상태_코드와_문구를_준다() throws Exception {
        long task = card(c -> committed(c, office, "fix/a", 10));
        long plain = plainTask();
        String other = rows.user();

        assertError(body(title(task, "  "), user, false, 400), "제목을 입력해 주세요");
        assertError(body(title(task, "가".repeat(501)), user, false, 400), "제목은 500자까지입니다");
        assertError(body(stage(task, "PR_CREATED"), user, false, 400), "단계는 인터뷰중·디자인중·구현중으로만 바꿀 수 있습니다");
        assertError(body(stage(task, "NOPE"), user, false, 400), "요청 본문을 읽을 수 없습니다 (JSON 형식 오류)");
        assertError(body(title(task, "남"), other, false, 403), "권한이 없습니다");
        assertError(body(title(-1, "없음"), user, false, 404), "작업을 찾을 수 없습니다");
        assertError(body(title(plain, "보통"), user, false, 409), "직접 작업 기록에만 쓸 수 있는 기능입니다");
        assertError(body(post("/api/tasks/" + task + "/work-record/reopen"), user, false, 409),
                "작업종료 상태에서만 다시 열 수 있습니다 (현재: 구현중)");

        when(gitlab.getRaw(anyString(), anyString())).thenReturn(new Raw(500, json.createObjectNode()));
        assertError(body(stage(task, "INTERVIEWING"), user, false, 503),
                "GitLab에 확인하지 못했습니다. 잠시 뒤 다시 시도해 주세요");
        assertThat(status(task)).isEqualTo("구현중");

        jdbc.update("UPDATE com.task SET deleted_at = now() WHERE id = ?", task);
        assertError(body(title(task, "지움"), user, false, 404), "작업을 찾을 수 없습니다");
    }

    @Test
    void 다시_열_자리를_새_카드가_쥐고_있으면_409와_그_번호() throws Exception {
        long old = card(c -> {
            committed(c, office, "fix/a", 10);
            c.status = TaskStatus.CLOSED;
            c.closedAt = now;
        });
        long holder = card(c -> c.key = "b:fix/a");

        assertError(body(post("/api/tasks/" + old + "/work-record/reopen"), user, false, 409),
                "같은 자리에 열린 작업 #" + holder + "이 있습니다");
        assertThat(status(old)).isEqualTo("작업종료");
        verify(gitlab, never()).getRaw(anyString(), anyString());
    }

    @Test
    void 카탈로그에서_없어진_레포의_카드는_GitLab에_묻지_않고_바꾼다() throws Exception {
        long task = card(c -> committed(c, office, "fix/a", 10));
        jdbc.update("DELETE FROM com.repo_catalog WHERE id = ?", repo.catalogId());

        body(stage(task, "INTERVIEWING"), user, false, 200);

        assertThat(status(task)).isEqualTo("인터뷰중");
        verify(gitlab, never()).getRaw(anyString(), anyString());
    }

    // ── 거들기 ────────────────────────────────────────────────

    private WorkRecordViewLoader fixedLoader() {
        return new WorkRecordViewLoader(records, lineRows, sessionRows,
                Clock.fixed(now.toInstant(), ZoneOffset.UTC));
    }

    private long card(Consumer<Card> shape) {
        Card card = new Card(user, repo);
        card.status = TaskStatus.IMPLEMENTING;
        card.title = "직접 작업";
        card.description = "직접 작업 기록입니다.";
        card.titleSource = TitleSource.FALLBACK;
        card.lastSignalAt = now;
        shape.accept(card);
        return tx.execute(s -> store.create(card, "새 일").taskId);
    }

    private CardLine committed(Card card, long device, String branch, int minutesAgo) {
        CardLine line = card.lines.computeIfAbsent(new LineKey(device, CHECKOUT, branch), CardLine::new);
        line.ownSha = SHA;
        line.ownAt = now.minusMinutes(minutesAgo);
        line.ownTitle = "커밋 " + branch;
        return line;
    }

    private CardLine land(CardLine line, String branch) {
        line.landedAt = now;
        line.landedBranch = branch;
        return line;
    }

    private CardLine steps(CardLine line, int done, int total, int minutesAgo) {
        line.stepsDone = done;
        line.stepsTotal = total;
        line.stepsAt = now.minusMinutes(minutesAgo);
        return line;
    }

    private void session(long task, long device, String id, WorkActivity activity, Integer minutesAgo) {
        SessionState session = new SessionState(device, id);
        session.taskId = task;
        session.activity = activity;
        session.activityAt = minutesAgo == null ? null : now.minusMinutes(minutesAgo);
        tx.executeWithoutResult(s -> store.save(session));
    }

    private long plainTask() {
        return tasks.save(Task.create("group/app", "main", "보통", "d", user, 3, List.of(), "claude-opus-5-6", "high"))
                .getId();
    }

    /** MR은 없고 물은 커밋이 main에 들어 있다고 답하는 GitLab. */
    private void inMain() {
        when(gitlab.getRaw(anyString(), anyString())).thenAnswer(call -> {
            String path = call.getArgument(0);
            return new Raw(200, path.endsWith("/merge_requests") ? json.createArrayNode()
                    : json.createObjectNode().put("id", SHA));
        });
    }

    private MockHttpServletRequestBuilder title(long task, String title) throws Exception {
        return post("/api/tasks/" + task + "/work-record/title").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("title", title)));
    }

    private MockHttpServletRequestBuilder stage(long task, String status) {
        return post("/api/tasks/" + task + "/work-record/stage").contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"" + status + "\"}");
    }

    private String text(MockHttpServletRequestBuilder request, String who, boolean admin, int expected) throws Exception {
        SimpleGrantedAuthority role = new SimpleGrantedAuthority(admin ? "ROLE_ADMIN" : "ROLE_USER");
        var response = mvc.perform(request.with(jwt()
                        .jwt(j -> j.claim("username", who).claim("authorities", List.of(role.getAuthority())))
                        .authorities(role)))
                .andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(expected);
        return body;
    }

    private JsonNode body(MockHttpServletRequestBuilder request, String who, boolean admin, int expected) throws Exception {
        return json.readTree(text(request, who, admin, expected));
    }

    private static void assertError(JsonNode body, String message) {
        assertThat(body.get("message").asText()).isEqualTo(message);
    }

    private String status(long task) {
        return jdbc.queryForObject("SELECT status FROM com.task WHERE id = ?", String.class, task);
    }

    private List<String> history(long task) {
        return jdbc.query("SELECT actor_type, actor_id, from_status, to_status, reason FROM com.task_status_history"
                        + " WHERE task_id = ? ORDER BY id",
                (rs, i) -> rs.getString(1) + "/" + rs.getString(2) + "/" + rs.getString(3) + "→" + rs.getString(4)
                        + "/" + rs.getString(5), task);
    }
}
