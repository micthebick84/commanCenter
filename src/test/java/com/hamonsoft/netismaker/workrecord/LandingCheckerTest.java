package com.hamonsoft.netismaker.workrecord;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hamonsoft.netismaker.entity.MrState;
import com.hamonsoft.netismaker.entity.RepoCatalogEntry;
import com.hamonsoft.netismaker.repository.RepoCatalogRepository;
import com.hamonsoft.netismaker.service.GitLabProjectClient;
import com.hamonsoft.netismaker.workrecord.LandingChecker.Answer;
import com.hamonsoft.netismaker.workrecord.LandingState.Kind;
import com.hamonsoft.netismaker.workrecord.LandingState.Mr;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class LandingCheckerTest {

    private static final String PROJECT = "/api/v4/projects/group%2Falpha";
    private static final String OWN = "c".repeat(40);
    /** MR의 마지막 커밋과, 내 커밋이 들어 있지 않을 때 나오는 갈라진 자리. */
    private static final String TIP = "a".repeat(40);
    private static final String FORK = "f".repeat(40);
    private static final OffsetDateTime OWN_AT = OffsetDateTime.parse("2026-01-10T09:00:00Z");
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Reply(int status, String body) {}

    private HttpServer server;
    private final List<String> seen = new CopyOnWriteArrayList<>();   // "METHOD 경로?쿼리", 받은 글 그대로
    private final Map<String, Reply> routes = new HashMap<>();        // 프로젝트 뒤의 경로?쿼리 → 답. 없으면 404
    private final RepoCatalogRepository catalog = mock(RepoCatalogRepository.class);
    private LandingChecker checker;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String uri = ex.getRequestURI().toString();
            seen.add(ex.getRequestMethod() + " " + uri);
            Reply reply = uri.startsWith(PROJECT) ? routes.get(uri.substring(PROJECT.length())) : null;
            if (reply == null) reply = new Reply(404, "{\"message\":\"404 Not Found\"}");
            byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(reply.status(), bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
        catalogUrl(baseUrl() + "/group/alpha.git");
        checker = new LandingChecker(new GitLabProjectClient(baseUrl(), "FAKE-token", JSON), catalog, baseUrl());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void catalogUrl(String gitUrl) {
        when(catalog.findById(CardFixtures.REPO.catalogId())).thenReturn(Optional.of(
                RepoCatalogEntry.create("알파", gitUrl, "gitlab", "group/alpha", "main", null, "admin")));
    }

    // --- 가짜 GitLab의 답 ---

    private static String mrsOf(String branch) {
        return "/merge_requests?source_branch=" + URLEncoder.encode(branch, StandardCharsets.UTF_8)
                + "&state=all&scope=all&per_page=100";
    }

    private static String baseOf(String ref, String sha) {
        return "/repository/merge_base?refs%5B%5D=" + URLEncoder.encode(ref, StandardCharsets.UTF_8)
                + "&refs%5B%5D=" + sha;
    }

    private void mrs(String branch, ObjectNode... mrs) {
        routes.put(mrsOf(branch), new Reply(200, Arrays.toString(mrs)));
    }

    /** ref에 내 커밋이 들어 있는가. */
    private void holds(String ref, boolean yes) {
        routes.put(baseOf(ref, OWN), new Reply(200, "{\"id\":\"" + (yes ? OWN : FORK) + "\"}"));
    }

    private void missing(String ref, String message) {
        routes.put(baseOf(ref, OWN), new Reply(400, "{\"message\":\"" + message + "\"}"));
    }

    private static ObjectNode mr(int iid, String state, String sha, String target) {
        ObjectNode mr = JSON.createObjectNode().put("iid", iid).put("state", state).put("sha", sha)
                .put("target_branch", target).put("title", "제목 " + iid)
                .put("web_url", "https://git.example.com/group/alpha/-/merge_requests/" + iid);
        return state.equals("merged") ? mr.put("merged_at", OWN_AT.plusHours(1).toString()) : mr;
    }

    private static Mr noted(int iid, MrState state, String target) {
        return new Mr(iid, "https://git.example.com/group/alpha/-/merge_requests/" + iid, state, target, "제목 " + iid);
    }

    // --- 묻기 ---

    private static CardLine line(String branch) {
        CardLine line = new CardLine(new LineKey(1, "X", branch));
        line.ownSha = OWN;
        line.ownAt = OWN_AT;
        return line;
    }

    private Answer ask(Integer knownMr, CardLine... lines) {
        return checker.ask(CardFixtures.REPO, List.of(lines), knownMr);
    }

    private LandingState landing(String branch, Integer knownMr) {
        CardLine line = line(branch);
        return ask(knownMr, line).landing().get(line.key);
    }

    private LandingState landing(String branch) {
        return landing(branch, null);
    }

    private static LandingState landed(String branch, Mr mr) {
        return new LandingState(Kind.LANDED, branch, mr);
    }

    private static LandingState notLanded(Mr mr) {
        return new LandingState(Kind.NOT_LANDED, null, mr);
    }

    private static final LandingState UNKNOWN = new LandingState(Kind.UNKNOWN, null, null);

    private void expectUnknown(String branch, String error) {
        CardLine line = line(branch);
        assertThat(ask(null, line)).isEqualTo(new Answer(Map.of(line.key, UNKNOWN), error));
    }

    private void expectSeen(String... uris) {
        assertThat(seen).containsExactly(Arrays.stream(uris).map(uri -> "GET " + PROJECT + uri).toArray(String[]::new));
    }

    // --- 기본 브랜치 줄 ---

    @Test
    void 기본_브랜치의_커밋은_기본_브랜치에_들어_있으면_끝났다() {
        holds("main", true);
        assertThat(landing("main")).isEqualTo(landed("main", null));

        holds("main", false);
        assertThat(landing("main")).isEqualTo(notLanded(null));
        expectSeen(baseOf("main", OWN), baseOf("main", OWN));
    }

    // --- 그 브랜치의 MR ---

    @ParameterizedTest
    @ValueSource(strings = {"opened", "locked"})
    void 열린_MR이_있으면_끝나지_않았고_더_묻지_않는다(String state) {
        mrs("fix/a", mr(4, state, OWN, "main"), mr(3, "merged", OWN, "main"));

        assertThat(landing("fix/a")).isEqualTo(notLanded(noted(4, MrState.OPEN, "main")));
        expectSeen(mrsOf("fix/a"));
    }

    @Test
    void 내_커밋이_마지막인_MR이_기본_브랜치에_병합되면_끝났다() {
        mrs("fix/a", mr(3, "merged", OWN, "main"));

        assertThat(landing("fix/a")).isEqualTo(landed("main", noted(3, MrState.MERGED, "main")));
        expectSeen(mrsOf("fix/a"));
    }

    /** squash면 기본 브랜치의 커밋 번호는 다르지만, MR의 sha는 원래 마지막 커밋이다. */
    @Test
    void 병합된_MR에_내_커밋이_들어_있으면_끝났다() {
        mrs("fix/a", mr(3, "merged", TIP, "main").put("squash_commit_sha", FORK));
        holds(TIP, true);

        assertThat(landing("fix/a")).isEqualTo(landed("main", noted(3, MrState.MERGED, "main")));
    }

    @Test
    void MR이_없으면_기본_브랜치에_바로_들어갔는지_본다() {
        mrs("fix/a");
        holds("main", true);
        assertThat(landing("fix/a")).isEqualTo(landed("main", null));

        holds("main", false);
        assertThat(landing("fix/a")).isEqualTo(notLanded(null));
    }

    @Test
    void 큰_번호부터_보다가_내_커밋이_든_것을_찾으면_멈춘다() {
        mrs("fix/a", mr(3, "merged", "1".repeat(40), "site-x"), mr(9, "merged", "9".repeat(40), "site-y"),
                mr(5, "merged", "5".repeat(40), "main"));
        holds("9".repeat(40), false);
        holds("5".repeat(40), true);

        assertThat(landing("fix/a")).isEqualTo(landed("main", noted(5, MrState.MERGED, "main")));
        expectSeen(mrsOf("fix/a"), baseOf("9".repeat(40), OWN), baseOf("5".repeat(40), OWN));
    }

    @Test
    void 내_커밋보다_하루_넘게_먼저_병합된_MR은_묻지_않는다() {
        OffsetDateTime dayBefore = OWN_AT.minusDays(1);
        mrs("fix/a", mr(3, "merged", TIP, "main").put("merged_at", dayBefore.minusSeconds(1).toString()));
        holds("main", false);
        assertThat(landing("fix/a")).isEqualTo(notLanded(null));
        expectSeen(mrsOf("fix/a"), baseOf("main", OWN));

        holds(TIP, true);
        mrs("fix/a", mr(3, "merged", TIP, "main").put("merged_at", dayBefore.toString()));
        assertThat(landing("fix/a").kind()).isEqualTo(Kind.LANDED);
        mrs("fix/a", mr(3, "merged", TIP, "main").putNull("merged_at"));
        assertThat(landing("fix/a").kind()).isEqualTo(Kind.LANDED);
    }

    // --- 카드에 적을 MR ---

    @Test
    void 이름을_다시_쓴_브랜치의_옛_MR은_싣지_않는다() {
        mrs("fix/a", mr(3, "merged", TIP, "main"), mr(2, "closed", TIP, "main"));
        holds(TIP, false);
        holds("main", false);
        assertThat(landing("fix/a")).isEqualTo(notLanded(null));

        holds("main", true);
        assertThat(landing("fix/a")).isEqualTo(landed("main", null));
    }

    @Test
    void 알던_MR이_닫히면_옛_병합_MR이_있어도_닫힌_것을_싣는다() {
        mrs("fix/a", mr(3, "merged", TIP, "main"), mr(2, "closed", OWN, "main"));
        holds(TIP, false);
        holds("main", false);

        assertThat(landing("fix/a", 2)).isEqualTo(notLanded(noted(2, MrState.CLOSED, "main")));
    }

    @Test
    void 실을_MR이_여럿이면_열린_것_병합된_것_닫힌_것_순이고_같으면_큰_번호다() {
        mrs("fix/a", mr(7, "opened", OWN, "main"), mr(8, "opened", OWN, "main"), mr(9, "closed", OWN, "main"));
        assertThat(landing("fix/a", 9).mr()).isEqualTo(noted(8, MrState.OPEN, "main"));

        mrs("fix/a", mr(7, "merged", OWN, "main"), mr(9, "closed", OWN, "main"));
        assertThat(landing("fix/a", 9).mr()).isEqualTo(noted(7, MrState.MERGED, "main"));
    }

    @Test
    void MR의_글은_가리고_자르고_너무_긴_주소는_버린다() {
        mrs("fix/a", mr(3, "opened", OWN, "main").put("title", "token=FAKE-1 " + "가".repeat(300))
                .put("web_url", "https://git.example.com/" + "a".repeat(500)));

        Mr mr = landing("fix/a").mr();

        assertThat(mr.title()).isEqualTo("token=*** " + "가".repeat(190));
        assertThat(mr.url()).isNull();
    }

    /** 들어간 브랜치는 이력과 카드에 그대로 쓰인다. 가려도 물음에는 원래 이름을 쓴다. */
    @Test
    void 브랜치_이름도_가리고_적는다() {
        String target = "token=FAKE-1/" + "b".repeat(300);
        mrs("fix/a", mr(3, "merged", OWN, target));
        mrs(target);
        holds("main", false);

        LandingState state = landing("fix/a");

        assertThat(state.branch()).isEqualTo("token=***");
        assertThat(state.mr().target()).isEqualTo("token=***");
        expectSeen(mrsOf("fix/a"), baseOf("main", OWN), mrsOf(target));
    }

    // --- 다른 브랜치로 병합된 MR ---

    @Test
    void 쌓은_MR은_아래_브랜치의_MR이_열려_있는_동안_끝나지_않는다() {
        mrs("fix/b", mr(4, "merged", OWN, "fix/a"));
        mrs("fix/a", mr(3, "opened", TIP, "main"));
        holds("main", false);

        assertThat(landing("fix/b")).isEqualTo(notLanded(noted(4, MrState.MERGED, "fix/a")));
    }

    @Test
    void 아래_브랜치까지_기본_브랜치에_들어가면_끝난다() {
        mrs("fix/b", mr(4, "merged", OWN, "fix/a"));
        holds("main", true);
        assertThat(landing("fix/b")).isEqualTo(landed("main", noted(4, MrState.MERGED, "fix/a")));

        // 아래 MR이 squash면 기본 브랜치에 내 커밋 번호가 없다
        holds("main", false);
        mrs("fix/a", mr(5, "merged", TIP, "main"));
        holds(TIP, true);
        assertThat(landing("fix/b")).isEqualTo(landed("main", noted(4, MrState.MERGED, "fix/a")));
    }

    @Test
    void 나가는_MR이_없는_브랜치는_최종_목적지다() {
        mrs("fix/b", mr(4, "merged", OWN, "site-x"));
        holds("main", false);
        mrs("site-x");
        assertThat(landing("fix/b")).isEqualTo(landed("site-x", noted(4, MrState.MERGED, "site-x")));

        // 닫혔거나 내 커밋이 없는 MR은 나가는 것이 아니다
        mrs("site-x", mr(6, "closed", TIP, "main"), mr(5, "merged", TIP, "main"));
        holds(TIP, false);
        assertThat(landing("fix/b").branch()).isEqualTo("site-x");
    }

    @ParameterizedTest
    @ValueSource(strings = {"opened", "merged"})
    void 두_브랜치가_서로_병합해도_맴돌지_않는다(String back) {
        mrs("a", mr(4, "merged", OWN, "b"));
        mrs("b", mr(5, back, OWN, "a"));
        holds("main", false);

        assertThat(landing("a")).isEqualTo(landed("b", noted(4, MrState.MERGED, "b")));
    }

    @Test
    void 따라간_브랜치를_보지_못하면_알_수_없음이다() {
        mrs("fix/b", mr(4, "merged", OWN, "site-x"));
        holds("main", false);
        routes.put(mrsOf("site-x"), new Reply(403, "{\"message\":\"403 Forbidden\"}"));

        expectUnknown("fix/b", "GitLab 응답 403");
    }

    @Test
    void 다섯_번_넘게_이어지면_끝나지_않은_것으로_둔다() {
        holds("main", false);
        IntStream.range(0, 5).forEach(i -> mrs("b" + i, mr(10 + i, "merged", OWN, "b" + (i + 1))));
        mrs("b5");
        assertThat(landing("b0")).isEqualTo(landed("b5", noted(10, MrState.MERGED, "b1")));

        mrs("b5", mr(15, "merged", OWN, "b6"));
        mrs("b6");
        assertThat(landing("b0")).isEqualTo(notLanded(noted(10, MrState.MERGED, "b1")));
    }

    // --- 서버에 없는 커밋 ---

    @ParameterizedTest
    @ValueSource(strings = {"Could not find ref: ", "Could not find refs: aaaaaaaa, "})
    void 서버에_내_커밋이_없으면_아직_올리지_않은_것이다(String message) {
        mrs("fix/a", mr(3, "merged", TIP, "main"), mr(2, "closed", TIP, "main"));
        missing(TIP, message + OWN);

        assertThat(landing("fix/a", 2)).isEqualTo(
                new LandingState(Kind.NOT_PUSHED, null, noted(2, MrState.CLOSED, "main")));
    }

    @Test
    void 기본_브랜치에_물었을_때도_내_커밋이_없으면_아직_올리지_않은_것이다() {
        missing("main", "Could not find ref: " + OWN);

        assertThat(landing("main")).isEqualTo(new LandingState(Kind.NOT_PUSHED, null, null));
    }

    @Test
    void MR의_커밋만_서버에_없으면_그_MR만_건너뛴다() {
        mrs("fix/a", mr(9, "merged", TIP, "site-y"), mr(3, "merged", OWN, "site-x"));
        missing(TIP, "Could not find ref: " + TIP);
        holds("main", false);
        mrs("site-x", mr(7, "merged", TIP, "main"));

        assertThat(landing("fix/a")).isEqualTo(landed("site-x", noted(3, MrState.MERGED, "site-x")));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "abc", "refs/heads/main", "gggggggggggggggggggggggggggggggggggggggg"})
    void 커밋_번호가_없거나_번호가_아니면_묻지_않고_올리지_않은_것으로_둔다(String sha) {
        CardLine line = line("fix/a");
        line.ownSha = sha;

        assertThat(ask(null, line)).isEqualTo(
                new Answer(Map.of(line.key, new LandingState(Kind.NOT_PUSHED, null, null)), null));
        assertThat(seen).isEmpty();
    }

    // --- 답이 아닌 것 ---

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 404, 429, 500})
    void 권한이_없으면_MR_없음이_아니라_알_수_없음(int status) {
        routes.put(mrsOf("fix/a"), new Reply(status, "{\"message\":\"안 됨\"}"));
        holds("main", true);

        expectUnknown("fix/a", "GitLab 응답 " + status);
        expectSeen(mrsOf("fix/a"));
    }

    @Test
    void 커밋을_견주지_못하면_알_수_없음이다() {
        routes.put(baseOf("main", OWN), new Reply(403, "{\"message\":\"403 Forbidden\"}"));
        expectUnknown("main", "GitLab 응답 403");

        // 기본 브랜치가 없다는 답은 내 커밋이 없다는 답이 아니다
        missing("main", "Could not find ref: main");
        expectUnknown("main", "GitLab 응답 400");
        missing("main", "refs is invalid, " + OWN);
        expectUnknown("main", "GitLab 응답 400");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "{}", "{\"message\":\"안내\"}", "[{}]",
            "[{\"iid\":3,\"state\":\"merged\",\"sha\":null,\"target_branch\":\"main\"}]",
            "[{\"iid\":3,\"state\":\"merged\",\"sha\":\"../x\",\"target_branch\":\"main\"}]",
            "[{\"iid\":3,\"state\":\"opened\",\"target_branch\":\"\"}]"})
    void MR_목록을_읽을_수_없으면_알_수_없음이다(String body) {
        routes.put(mrsOf("fix/a"), new Reply(200, body));
        holds("main", true);

        expectUnknown("fix/a", "GitLab 응답을 읽지 못함");
    }

    @Test
    void 갈라진_자리를_읽을_수_없으면_알_수_없음이다() {
        routes.put(baseOf("main", OWN), new Reply(200, "{}"));

        expectUnknown("main", "GitLab 응답을 읽지 못함");
    }

    @Test
    void 모르는_상태의_MR이_섞이면_알_수_없음이다() {
        mrs("fix/a", mr(4, "queued", OWN, "main"), mr(3, "merged", OWN, "main"));

        expectUnknown("fix/a", "GitLab 응답을 읽지 못함");
    }

    @Test
    void 목록이_꽉_차면_알_수_없음이다() {
        ObjectNode[] full = IntStream.rangeClosed(1, 100).mapToObj(i -> mr(i, "closed", TIP, "main")).toArray(ObjectNode[]::new);
        mrs("fix/a", full);
        holds("main", true);
        expectUnknown("fix/a", "MR이 많아 확인하지 못함");

        mrs("fix/a", Arrays.copyOf(full, 99));
        assertThat(landing("fix/a").kind()).isEqualTo(Kind.LANDED);

        mrs("fix/b", mr(200, "merged", OWN, "site-x"));
        mrs("site-x", full);
        holds("main", false);
        expectUnknown("fix/b", "MR이 많아 확인하지 못함");
    }

    @Test
    void 못_물은_줄이_있어도_다른_줄은_묻고_첫_까닭을_준다() {
        CardLine denied = line("fix/a");
        CardLine alsoDenied = line("fix/c");
        CardLine fine = line("main");
        routes.put(mrsOf("fix/a"), new Reply(403, "{}"));
        routes.put(mrsOf("fix/c"), new Reply(500, "{}"));
        holds("main", true);

        assertThat(ask(null, denied, alsoDenied, fine)).isEqualTo(new Answer(
                Map.of(denied.key, UNKNOWN, alsoDenied.key, UNKNOWN, fine.key, landed("main", null)),
                "GitLab 응답 403"));
    }

    @Test
    void 연결이_안_되면_나머지_줄은_묻지_않는다() {
        CardLine first = line("fix/a");
        CardLine second = line("main");
        routes.put(mrsOf("fix/a"), new Reply(502, "<html>"));   // JSON이 아니면 답을 받지 못한 것이다
        holds("main", true);

        assertThat(ask(null, first, second)).isEqualTo(
                new Answer(Map.of(first.key, UNKNOWN, second.key, UNKNOWN), "GitLab에 연결하지 못함"));
        expectSeen(mrsOf("fix/a"));
    }

    // --- 어디에 무엇을 묻는가 ---

    @Test
    void 같은_물음은_한_번만_하고_다음_확인에서는_다시_묻는다() {
        mrs("fix/a", mr(3, "merged", OWN, "site-x"));
        mrs("fix/b", mr(4, "merged", OWN, "site-x"));
        mrs("site-x");
        holds("main", false);

        ask(null, line("fix/a"), line("fix/b"));
        expectSeen(mrsOf("fix/a"), baseOf("main", OWN), mrsOf("site-x"), mrsOf("fix/b"));

        ask(null, line("fix/a"));
        assertThat(seen).hasSize(7);
    }

    /** 브랜치 이름은 PC와 GitLab이 준 글이다. 다른 물음으로 바뀌면 안 된다. */
    @Test
    void 이상한_브랜치_이름은_물음을_바꾸지_못한다() {
        String mine = "a&state=opened#x";
        String target = "../../9?private_token=y&한글";
        mrs(mine, mr(3, "merged", OWN, target));
        mrs(target);
        holds("main", false);

        assertThat(landing(mine).kind()).isEqualTo(Kind.LANDED);
        expectSeen(mrsOf(mine), baseOf("main", OWN), mrsOf(target));
        assertThat(mrsOf(mine)).contains("source_branch=a%26state%3Dopened%23x&");
    }

    @Test
    void 카드에_적힌_주소가_아니라_카탈로그의_지금_주소에_묻는다() {
        CardRepo moved = new CardRepo(CardFixtures.REPO.catalogId(), "알파", "old/place",
                "https://git.example.com/old/place.git", "main");
        CardLine line = line("main");
        holds("main", true);

        assertThat(checker.check(moved, List.of(line), null)).isEqualTo(Map.of(line.key, landed("main", null)));
        expectSeen(baseOf("main", OWN));
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://github.com/group/alpha.git", "https://git.example.com/group/alpha.git", "이상한 주소"})
    void GitLab_레포가_아니면_묻지_않는다(String gitUrl) {
        catalogUrl(gitUrl);

        expectUnknown("fix/a", "GitLab 레포가 아닙니다");
        assertThat(seen).isEmpty();
    }

    @Test
    void 카탈로그에서_없어진_레포도_묻지_않는다() {
        when(catalog.findById(CardFixtures.REPO.catalogId())).thenReturn(Optional.empty());

        expectUnknown("fix/a", "GitLab 레포가 아닙니다");
        assertThat(seen).isEmpty();
    }

    @Test
    void 물을_줄이_없으면_아무것도_읽지_않는다() {
        assertThat(checker.ask(CardFixtures.REPO, List.of(), 3)).isEqualTo(new Answer(Map.of(), null));
        verifyNoInteractions(catalog);
    }

    @Test
    void 카탈로그에_있는_우리_GitLab_레포만_물을_수_있다() {
        assertThat(checker.canAsk(CardFixtures.REPO)).isTrue();
        catalogUrl("https://github.com/group/alpha.git");
        assertThat(checker.canAsk(CardFixtures.REPO)).isFalse();
        assertThat(checker.canAsk(new CardRepo(0, "알파", "group/alpha", "https://git.example.com/group/alpha.git", "main")))
                .isFalse();
    }

    @Test
    void 조회가_실패해도_로그에_브랜치_이름과_커밋_번호는_남지_않는다() {
        // JSON이 아닌 답이면 조회 실패로 로그에 경로가 남는다
        routes.put(mrsOf("fix/secret-branch"), new Reply(502, "<html>bad gateway</html>"));
        routes.put(baseOf("main", OWN), new Reply(502, "<html>bad gateway</html>"));
        Logger logger = (Logger) LoggerFactory.getLogger(GitLabProjectClient.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            checker.ask(CardFixtures.REPO, List.of(line("fix/secret-branch")), null);
            checker.ask(CardFixtures.REPO, List.of(line("main")), null);
        } finally {
            logger.detachAppender(logs);
        }

        assertThat(logs.list).hasSize(2).allSatisfy(event -> assertThat(event.getFormattedMessage())
                .contains("GitLab 조회 실패").doesNotContain("secret-branch", OWN, "source_branch", "refs"));
    }
}
