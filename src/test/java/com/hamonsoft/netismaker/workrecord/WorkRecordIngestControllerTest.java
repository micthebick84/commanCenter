package com.hamonsoft.netismaker.workrecord;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hamonsoft.netismaker.config.CorsConfig;
import com.hamonsoft.netismaker.config.SecurityConfig;
import com.hamonsoft.netismaker.config.WorkerApiKeyFilter;
import com.hamonsoft.netismaker.controller.WorkRecordIngestController;
import com.hamonsoft.netismaker.entity.RepoCatalogEntry;
import com.hamonsoft.netismaker.repository.RepoCatalogRepository;
import com.hamonsoft.netismaker.service.GitLabProjectClient;
import com.hamonsoft.netismaker.service.TaskException;
import com.hamonsoft.netismaker.service.UserProvisioner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = WorkRecordIngestController.class, properties = "app.gitlab.base-url=https://git.example.com")
@Import({SecurityConfig.class, CorsConfig.class, WorkerApiKeyFilter.class,
        WorkRecordConfig.class, WorkRecordSecurityConfig.class,
        SnapshotIngestService.class, RepoKeys.class, DefaultBranches.class})
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class WorkRecordIngestControllerTest {

    private static final String URL = "/api/work-records/ingest/v1/snapshots";
    private static final String TOKEN = "swr_FAKE" + "a".repeat(39);
    private static final long DEVICE = 7;

    private static final String REPO_URL = "https://git.example.com/acme/shop.git";
    private static final String REPO = hash("git.example.com/acme/shop");
    private static final String PAY = hash("git.example.com/acme/pay");
    private static final String UNKNOWN = hash("git.example.com/acme/other");
    private static final long T = 1767225600000L;

    /** DB 대신 규칙 시험이 쓰는 메모리 저장소. */
    @TestConfiguration
    static class MemoryStore {
        @Bean
        InMemoryCardStore cardStore() {
            return new InMemoryCardStore();
        }
    }

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private InMemoryCardStore store;

    @MockBean private JwtDecoder jwtDecoder;
    @MockBean private UserProvisioner userProvisioner;
    @MockBean private WorkRecordProperties properties;
    @MockBean private WorkRecordDeviceService devices;
    @MockBean private RepoCatalogRepository catalog;
    @MockBean private GitLabProjectClient gitlab;
    @MockBean private WorkRecordLocks locks;
    @MockBean private PlatformTransactionManager transactions;

    @BeforeEach
    void setUp() {
        when(properties.enabled()).thenReturn(true);
        when(devices.authenticate(TOKEN)).thenReturn(Optional.of(new DevicePrincipal(DEVICE, "dev1", "pc-1")));
        when(transactions.getTransaction(any())).thenAnswer(i -> new SimpleTransactionStatus());
        catalogHas(shop("main"));
    }

    private void catalogHas(RepoCatalogEntry... entries) {
        when(catalog.findByEnabledTrueOrderByAlias()).thenReturn(List.of(entries));
    }

    private static RepoCatalogEntry shop(String defaultBranch) {
        return entry(3, "쇼핑", REPO_URL, "acme/shop", defaultBranch);
    }

    private static RepoCatalogEntry pay(String defaultBranch) {
        return entry(4, "결제", "https://git.example.com/acme/pay.git", "acme/pay", defaultBranch);
    }

    private static RepoCatalogEntry entry(long id, String alias, String url, String path, String defaultBranch) {
        RepoCatalogEntry e = RepoCatalogEntry.create(alias, url, "gitlab", path, defaultBranch, null, "admin");
        ReflectionTestUtils.setField(e, "id", id);
        return e;
    }

    // ── 받는 모양 ──────────────────────────────────────────────

    @Test
    void 빈_목록은_200이고_신호로_남는다() throws Exception {
        send(body(List.of()))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"results\":[],\"unknownRepos\":[]}", true));
        verify(devices).noteSignal(eq(DEVICE), eq("0.1.0"), any());
        verify(devices, never()).noteReject(anyLong(), anyString());
    }

    @Test
    void 본문은_64KB까지_받고_넘으면_413() throws Exception {
        byte[] fits = Arrays.copyOf(bytes(body(List.of())), 64 * 1024);
        Arrays.fill(fits, bytes(body(List.of())).length, fits.length, (byte) ' ');
        send(fits).andExpect(status().isOk());

        byte[] over = Arrays.copyOf(fits, fits.length + 1);
        over[fits.length] = ' ';
        send(over).andExpect(status().isPayloadTooLarge());
        verify(devices).noteReject(DEVICE, "TOO_LARGE");
        verify(devices, times(1)).noteSignal(anyLong(), any(), any());
    }

    @Test
    void 길이_머리글_없이_보내도_넘으면_413() throws Exception {
        byte[] over = new byte[64 * 1024 + 1];
        Arrays.fill(over, (byte) ' ');
        mvc.perform(post(URL).with(request -> withoutLength(request, over)))
                .andExpect(status().isPayloadTooLarge());
        verify(devices).noteReject(DEVICE, "TOO_LARGE");
    }

    @Test
    void 토막이_21개면_400이고_이유가_기기에_남는다() throws Exception {
        List<Object> items = new ArrayList<>();
        for (int seq = 1; seq <= 21; seq++) items.add(session(seq));
        send(body(items)).andExpect(status().isBadRequest());
        verify(devices).noteReject(DEVICE, "TOO_MANY");
        verify(devices, never()).noteSignal(anyLong(), any(), any());
        assertThat(store.cards()).isEmpty();
    }

    @Test
    void 깨진_JSON은_400이고_이유가_기기에_남는다() throws Exception {
        send("{\"format\":1,").andExpect(status().isBadRequest());
        verify(devices).noteReject(DEVICE, "BAD_JSON");
    }

    // ── 답 ────────────────────────────────────────────────────

    @Test
    void 묻는_레포는_모르는_것만_알려_주고_아무것도_적지_않는다() throws Exception {
        Map<String, Object> body = body(List.of());
        body.put("probe", List.of(REPO, UNKNOWN));
        send(body).andExpect(status().isOk())
                .andExpect(content().json("{\"results\":[],\"unknownRepos\":[\"" + UNKNOWN + "\"]}", true));
        assertThat(store.cards()).isEmpty();
        assertThat(store.history()).isEmpty();
        verifyNoInteractions(locks, gitlab);
    }

    /** PC는 이 답을 보고 하루 멈춤을 푼다. 받을 때와 답이 갈리면 풀었다가 다음 신호에 다시 멈춘다. */
    @Test
    void 묻는_레포도_기본_브랜치가_없다는_것만_모르는_레포다() throws Exception {
        catalogHas(shop(null), pay(null));
        when(gitlab.findByPath("acme/shop")).thenReturn(Optional.empty());
        when(gitlab.findByPath("acme/pay")).thenThrow(new TaskException(HttpStatus.BAD_GATEWAY, "GitLab 응답 없음"));
        Map<String, Object> body = body(List.of());
        body.put("probe", List.of(REPO, PAY));
        send(body).andExpect(status().isOk())
                .andExpect(content().json("{\"results\":[],\"unknownRepos\":[\"" + REPO + "\"]}", true));
        assertThat(store.cards()).isEmpty();
        verifyNoInteractions(locks);
    }

    @Test
    void 틀린_토막이_섞이면_그_토막만_BAD_ITEM으로_답에_있고_나머지는_처리된다() throws Exception {
        send(body(List.of(edited(30, "feature/a"), Map.of("seq", 10), edited(20, "feature/b"))))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"results\":[{\"seq\":30,\"code\":\"OK\"},{\"seq\":10,\"code\":\"BAD_ITEM\"},"
                        + "{\"seq\":20,\"code\":\"OK\"}],\"unknownRepos\":[]}", true));
        assertThat(store.cards()).extracting(c -> c.key).containsExactly("b:feature/a", "b:feature/b");
    }

    @Test
    void 답에는_제목도_레포도_카드_번호도_없다() throws Exception {
        String answer = send(body(List.of(edited(1, "feature/a")))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(answer).isEqualTo("{\"results\":[{\"seq\":1,\"code\":\"OK\"}],\"unknownRepos\":[]}");
        assertThat(store.cards()).singleElement().satisfies(c -> assertThat(c.title).isNotBlank());
    }

    @Test
    void 카탈로그에_없는_레포의_일은_받고_모르는_레포로_알려_준다() throws Exception {
        Map<String, Object> item = edited(1, "feature/a");
        item.put("session", Map.of("id", "S1", "repo", UNKNOWN));
        item.put("lines", List.of(line(2, UNKNOWN, "feature/a")));
        send(body(List.of(item))).andExpect(status().isOk())
                .andExpect(content().json("{\"results\":[{\"seq\":1,\"code\":\"OK\"}],\"unknownRepos\":[\"" + UNKNOWN + "\"]}", true));
        assertThat(store.cards()).isEmpty();
    }

    @Test
    void 레포를_셀_수_없는_세션은_받고_모르는_레포로_치지_않는다() throws Exception {
        send(body(List.of(session(1)))).andExpect(status().isOk())
                .andExpect(content().json("{\"results\":[{\"seq\":1,\"code\":\"OK\"}],\"unknownRepos\":[]}", true));
    }

    /** 지워진 프로젝트이거나, 아직 아무것도 push하지 않아 기본 브랜치가 없는 프로젝트. */
    @ParameterizedTest(name = "프로젝트가 있음 = {0}")
    @ValueSource(booleans = {false, true})
    void 기본_브랜치가_없다는_레포는_모르는_레포로_답하고_뒤_토막을_처리한다(boolean exists) throws Exception {
        catalogHas(shop(null), pay("main"));
        when(gitlab.findByPath("acme/shop")).thenReturn(exists ? Optional.of(
                new GitLabProjectClient.GitLabProject(1, "shop", "acme/shop", null, null)) : Optional.empty());
        send(body(List.of(edited(1, "feature/a"), edited(2, PAY, "feature/b"))))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"results\":[{\"seq\":1,\"code\":\"OK\"},{\"seq\":2,\"code\":\"OK\"}],"
                        + "\"unknownRepos\":[\"" + REPO + "\"]}", true));
        assertThat(store.cards()).singleElement().satisfies(c -> assertThat(c.repo.alias()).isEqualTo("결제"));
    }

    @Test
    void 한_토막에_섞여_있으면_기본_브랜치가_없다는_레포의_줄만_건너뛴다() throws Exception {
        catalogHas(shop(null), pay("main"));
        when(gitlab.findByPath("acme/shop")).thenReturn(Optional.empty());
        Map<String, Object> item = edited(1, "feature/a");
        Map<String, Object> other = new LinkedHashMap<>(line(102, PAY, "feature/b"));
        other.put("checkout", "co-2");
        item.put("lines", List.of(line(101, REPO, "feature/a"), other));
        send(body(List.of(item))).andExpect(status().isOk())
                .andExpect(content().json("{\"results\":[{\"seq\":1,\"code\":\"OK\"}],\"unknownRepos\":[\"" + REPO + "\"]}", true));
        assertThat(store.cards()).singleElement().satisfies(c -> {
            assertThat(c.repo.alias()).isEqualTo("결제");
            assertThat(c.key).isEqualTo("b:feature/b");
        });
    }

    // ── 멈춤 ──────────────────────────────────────────────────

    @Test
    void 기본_브랜치를_묻지_못하면_RETRY를_적고_멈춘다(CapturedOutput output) throws Exception {
        catalogHas(shop(null));
        when(gitlab.findByPath(anyString())).thenThrow(new TaskException(HttpStatus.BAD_GATEWAY, "GitLab 응답 없음"));
        send(body(List.of(session(1), edited(2, "feature/a"), session(3))))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"results\":[{\"seq\":1,\"code\":\"OK\"},{\"seq\":2,\"code\":\"RETRY\"}],"
                        + "\"unknownRepos\":[]}", true));
        assertThat(store.cards()).isEmpty();
        verify(gitlab).findByPath("acme/shop");
        assertThat(output.getAll()).contains("기본 브랜치를 묻지 못했습니다: 카탈로그 3")
                .as("까닭을 이미 적었으니, 받을 때마다 저장 오류로 또 적지 않는다").doesNotContain("저장하지 못했습니다");
    }

    @Test
    void 카탈로그에_기본_브랜치가_없으면_GitLab의_것을_쓴다() throws Exception {
        catalogHas(shop(" "));
        when(gitlab.findByPath("acme/shop")).thenReturn(Optional.of(
                new GitLabProjectClient.GitLabProject(1, "shop", "acme/shop", "develop", null)));
        send(body(List.of(edited(1, "develop")))).andExpect(status().isOk());
        assertThat(store.cards()).singleElement().satisfies(c -> {
            assertThat(c.repo).isEqualTo(new CardRepo(3, "쇼핑", "acme/shop", REPO_URL, "develop"));
            assertThat(c.key).isEqualTo("c:7:co-1");
        });
    }

    @Test
    void 예상_못_한_오류는_RETRY로_멈추고_로그에_내용을_남기지_않는다(CapturedOutput output) throws Exception {
        doThrow(new IllegalStateException("feature/secret-name 저장 실패")).when(locks).lockUser("dev1");
        send(body(List.of(edited(1, "feature/secret-name"), edited(2, "feature/b"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results.length()").value(1))
                .andExpect(jsonPath("$.results[0].code").value("RETRY"));
        assertThat(output.getAll()).contains("기기 7").contains("RETRY 1")
                .containsPattern("IllegalStateException \\(WorkRecordLocks:\\d+\\)")
                .doesNotContain("secret-name").doesNotContain("acme/shop").doesNotContain("쇼핑");
    }

    @Test
    void 한_요청에서_카탈로그는_레포마다_한_번만_읽는다() throws Exception {
        List<Object> items = new ArrayList<>();
        for (int seq = 1; seq <= 20; seq++) items.add(edited(seq, "feature/" + seq));
        send(body(items)).andExpect(status().isOk());
        assertThat(store.cards()).hasSize(20);
        verify(catalog, times(1)).findByEnabledTrueOrderByAlias();
    }

    // ── 보내는 것 ──────────────────────────────────────────────

    private ResultActions send(Object body) throws Exception {
        return mvc.perform(post(URL).header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN)
                .contentType(MediaType.APPLICATION_JSON).content(bytes(body)));
    }

    private byte[] bytes(Object body) throws Exception {
        if (body instanceof byte[] raw) return raw;
        if (body instanceof String text) return text.getBytes(StandardCharsets.UTF_8);
        return json.writeValueAsBytes(body);
    }

    private static Map<String, Object> body(List<?> items) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("format", 1);
        body.put("plugin", "0.1.0");
        body.put("items", items);
        return body;
    }

    /** 레포를 모르는 폴더에서 연 세션. */
    private static Map<String, Object> session(long seq) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("seq", seq);
        item.put("session", Map.of("id", "S" + seq));
        return item;
    }

    /** 세션 하나가 브랜치 하나를 고쳤다. */
    private static Map<String, Object> edited(long seq, String branch) {
        return edited(seq, REPO, branch);
    }

    private static Map<String, Object> edited(long seq, String repo, String branch) {
        Map<String, Object> item = session(seq);
        item.put("session", Map.of("id", "S" + seq, "repo", repo));
        item.put("lines", List.of(line(100 + seq, repo, branch)));
        return item;
    }

    private static Map<String, Object> line(long seq, String repo, String branch) {
        return Map.of("seq", seq, "repo", repo, "checkout", "co-1", "branch", branch, "session", "S1",
                "editedAt", T, "dirty", true);
    }

    private static String hash(String repo) {
        return WorkRecordDeviceService.sha256Hex(repo);
    }

    /** 나눠 보내는(chunked) 요청처럼 길이를 모르는 본문. */
    private static MockHttpServletRequest withoutLength(MockHttpServletRequest from, byte[] body) {
        MockHttpServletRequest request = new MockHttpServletRequest(from.getServletContext(), from.getMethod(), from.getRequestURI()) {
            @Override
            public int getContentLength() {
                return -1;
            }

            @Override
            public long getContentLengthLong() {
                return -1;
            }
        };
        request.setPathInfo(from.getPathInfo());
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN);
        request.setContentType(MediaType.APPLICATION_JSON_VALUE);
        request.setContent(body);
        return request;
    }
}
