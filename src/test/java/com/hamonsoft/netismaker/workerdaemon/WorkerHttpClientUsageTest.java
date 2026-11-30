package com.hamonsoft.netismaker.workerdaemon;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hamonsoft.netismaker.dto.ClaudeCodeUsageBatchRequest;
import com.hamonsoft.netismaker.dto.ClaudeCodeUsageBatchResponse;
import com.hamonsoft.netismaker.dto.ClaudeCodeUsageEvent;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hamonsoft.netismaker.dto.WorkerHeartbeatRequest;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 사용량 묶음 보내기 — 경로·키 헤더·본문, 404는 그대로 던진다(수집기가 위치를 두고 다음 회차에 다시 보낸다). */
class WorkerHttpClientUsageTest {

    private static final String PATH = "/worker/usage/claude-code-events";

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private record Seen(String method, String path, String apiKey, String body) {}

    private WorkerHttpClient clientAnswering(int status, String json, AtomicReference<Seen> seen) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(PATH, ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seen.set(new Seen(ex.getRequestMethod(), ex.getRequestURI().getPath(),
                    ex.getRequestHeaders().getFirst("X-Worker-API-Key"), body));
            byte[] out = json.getBytes(StandardCharsets.UTF_8);
            if (out.length > 0) ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, out.length == 0 ? -1 : out.length);
            if (out.length > 0) ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        WorkerProperties props = mock(WorkerProperties.class);
        when(props.apiBaseUrl()).thenReturn("http://127.0.0.1:" + server.getAddress().getPort());
        when(props.apiKey()).thenReturn("k1");
        when(props.id()).thenReturn("w1");
        return new WorkerHttpClient(props);
    }

    private static ClaudeCodeUsageBatchRequest request() {
        ClaudeCodeUsageEvent e = new ClaudeCodeUsageEvent("msg_1:req_1", OffsetDateTime.parse("2026-11-01T00:30:00Z"),
                "SYMPHONY", "claude-test-1", null, "standard", "cli", "s-1", false, 10, 20, 30, 0, 40);
        return new ClaudeCodeUsageBatchRequest("pc-a", 2, List.of(e));
    }

    @Test
    void 경로_헤더_본문() throws Exception {
        AtomicReference<Seen> seen = new AtomicReference<>();
        WorkerHttpClient client = clientAnswering(200,
                "{\"received\":1,\"inserted\":1,\"updated\":0,\"skipped\":0,\"extra\":true}", seen);

        ClaudeCodeUsageBatchResponse resp = client.postClaudeCodeUsage(request());

        assertThat(resp).isEqualTo(new ClaudeCodeUsageBatchResponse(1, 1, 0, 0));
        assertThat(seen.get().method()).isEqualTo("POST");
        assertThat(seen.get().path()).isEqualTo(PATH);
        assertThat(seen.get().apiKey()).isEqualTo("k1");
        JsonNode body = new ObjectMapper().readTree(seen.get().body());
        assertThat(body.path("machine").asText()).isEqualTo("pc-a");
        assertThat(body.path("unreadableLines").asInt()).isEqualTo(2);
        assertThat(body.path("events").get(0).path("eventKey").asText()).isEqualTo("msg_1:req_1");
        assertThat(body.path("events").get(0).path("outputTokens").asLong()).isEqualTo(20);
        assertThat(body.path("events").get(0).has("cwd")).isFalse();
        // API 쪽 Jackson(JavaTimeModule)으로 다시 읽으면 같은 순간이다(직렬화 형식과 무관하게)
        ClaudeCodeUsageEvent back = new ObjectMapper().findAndRegisterModules()
                .treeToValue(body.path("events").get(0), ClaudeCodeUsageEvent.class);
        assertThat(back.occurredAt().toInstant()).isEqualTo(request().events().get(0).occurredAt().toInstant());
    }

    @Test
    void 상태_404는_RestClientException() throws Exception {   // 식별자는 숫자로 시작할 수 없어 '상태_'를 붙임
        WorkerHttpClient client = clientAnswering(404, "", new AtomicReference<>());

        assertThatThrownBy(() -> client.postClaudeCodeUsage(request()))
                .isInstanceOf(RestClientException.class)
                .isInstanceOf(HttpClientErrorException.NotFound.class);
    }

    @Test
    void 응답_본문이_없으면_실패() throws Exception {
        WorkerHttpClient client = clientAnswering(200, "", new AtomicReference<>());

        assertThatThrownBy(() -> client.postClaudeCodeUsage(request()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("응답 본문 없음");
    }

    // ---- 사용량 전송 주소 따로 두기 (USAGE_API_BASE_URL) ----

    private final List<HttpServer> extraServers = new ArrayList<>();

    @AfterEach
    void stopExtra() {
        extraServers.forEach(s -> s.stop(0));
    }

    /** 모든 경로에 200으로 답하며 받은 경로·키를 기록하는 서버. 주소(http://127.0.0.1:포트)를 돌려준다. */
    private String serverRecording(String json, AtomicReference<Seen> seen) throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seen.set(new Seen(ex.getRequestMethod(), ex.getRequestURI().getPath(),
                    ex.getRequestHeaders().getFirst("X-Worker-API-Key"), body));
            byte[] out = json.getBytes(StandardCharsets.UTF_8);
            if (out.length > 0) ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length == 0 ? -1 : out.length);
            if (out.length > 0) ex.getResponseBody().write(out);
            ex.close();
        });
        s.start();
        extraServers.add(s);
        return "http://127.0.0.1:" + s.getAddress().getPort();
    }

    private static WorkerHttpClient clientWith(String apiBase, String usageBase) {
        WorkerProperties props = mock(WorkerProperties.class);
        when(props.apiBaseUrl()).thenReturn(apiBase);
        when(props.apiKey()).thenReturn("k1");
        when(props.id()).thenReturn("w1");
        return new WorkerHttpClient(props, "", usageBase);
    }

    private static final String OK = "{\"received\":1,\"inserted\":1,\"updated\":0,\"skipped\":0}";

    @Test
    void usage_events_go_to_the_override_when_set() throws Exception {
        AtomicReference<Seen> api = new AtomicReference<>();
        AtomicReference<Seen> usage = new AtomicReference<>();
        WorkerHttpClient client = clientWith(serverRecording(OK, api), serverRecording(OK, usage));

        client.postClaudeCodeUsage(request());

        assertThat(api.get()).isNull();
        assertThat(usage.get().path()).isEqualTo(PATH);
        assertThat(usage.get().apiKey()).isEqualTo("k1");
        assertThat(new ObjectMapper().readTree(usage.get().body()).path("machine").asText()).isEqualTo("pc-a");
    }

    @Test
    void blank_override_uses_the_api_base() throws Exception {
        for (String blank : new String[] {null, "", "   "}) {
            AtomicReference<Seen> api = new AtomicReference<>();
            WorkerHttpClient client = clientWith(serverRecording(OK, api), blank);

            client.postClaudeCodeUsage(request());

            assertThat(api.get()).as("override=%s", blank).isNotNull();
            assertThat(api.get().path()).isEqualTo(PATH);
        }
    }

    @Test
    void other_worker_calls_ignore_the_override() throws Exception {
        AtomicReference<Seen> api = new AtomicReference<>();
        AtomicReference<Seen> usage = new AtomicReference<>();
        WorkerHttpClient client = clientWith(serverRecording("", api), serverRecording("", usage));

        client.heartbeat(new WorkerHeartbeatRequest("w1", "host", "v", null, null, null, null, null, null, null));

        assertThat(usage.get()).isNull();
        assertThat(api.get().path()).isEqualTo("/worker/heartbeat");
        assertThat(api.get().apiKey()).isEqualTo("k1");
    }

    @Test
    void trailing_slash_is_tolerated() throws Exception {
        AtomicReference<Seen> usage = new AtomicReference<>();
        String base = serverRecording(OK, usage);
        WorkerHttpClient client = clientWith("http://127.0.0.1:1", " " + base + "/// ");

        client.postClaudeCodeUsage(request());

        assertThat(usage.get().path()).isEqualTo(PATH);
    }

    @Test
    void startup_logs_the_usage_address_without_the_key() {
        Logger logger = (Logger) LoggerFactory.getLogger(WorkerHttpClient.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            clientWith("http://api.example.test", "http://usage.example.test:8091/");
            clientWith("http://api.example.test", "");
        } finally {
            logger.detachAppender(appender);
        }
        List<String> lines = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(lines).contains("사용량 전송 주소: http://usage.example.test:8091",
                "사용량 전송 주소: http://api.example.test (API_BASE_URL)");
        assertThat(String.join(" | ", lines)).doesNotContain("k1");
    }

    /** 생성자를 돌리며 '사용량 전송 주소' 줄만 모은다. */
    private static List<String> usageAddressLines(Runnable construct) {
        Logger logger = (Logger) LoggerFactory.getLogger(WorkerHttpClient.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            construct.run();
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.startsWith("사용량 전송 주소:")).toList();
    }

    @Test
    void startup_log_of_the_override_keeps_only_scheme_host_port() {
        List<String> lines = usageAddressLines(() -> clientWith("http://api.example.test",
                "http://usr:fake-password-123@usage.example.test:8091/base/?token=tok-xyz#frag"));

        assertThat(lines).containsExactly("사용량 전송 주소: http://usage.example.test:8091");
        String all = String.join(" | ", lines);
        assertThat(all).doesNotContain("usr", "fake-password-123", "@", "token", "tok-xyz", "frag", "/base", "?");
    }

    @Test
    void startup_log_of_the_api_base_keeps_only_scheme_host() {
        List<String> lines = usageAddressLines(() -> clientWith(
                "https://usr:fake-password-123@api.example.test/ctx?key=tok-xyz#frag", ""));

        assertThat(lines).containsExactly("사용량 전송 주소: https://api.example.test (API_BASE_URL)");
        String all = String.join(" | ", lines);
        assertThat(all).doesNotContain("usr", "fake-password-123", "@", "key=", "tok-xyz", "frag", "/ctx", "?");
    }

    @Test
    void address_for_log_never_throws_on_unparsable_values() {
        for (String bad : new String[] {null, "", "http://exa mple.test:8095", "localhost:8095", "::::",
                "http://[bad", "not a url", "http://"}) {
            assertThat(WorkerHttpClient.addressForLog(bad)).as("value=%s", bad)
                    .isEqualTo(WorkerHttpClient.UNPARSABLE_ADDRESS);
        }
    }

    // "http://exa mple.test:8095"(공백)은 여기 없다 — 그 값은 이 변경 전부터 RestClient 생성(baseUrl)이 거부해 기동이 실패한다.
    @Test
    void unparsable_override_does_not_throw_and_logs_a_placeholder() {
        for (String bad : new String[] {"localhost:8095", "::::", "http://[bad", "not a url", "http://"}) {
            List<String> lines = usageAddressLines(() -> clientWith("http://api.example.test", bad));

            assertThat(lines).as("override=%s", bad).containsExactly("사용량 전송 주소: (주소를 해석할 수 없음)");
        }
    }

    @Test
    void blank_override_reuses_the_same_client() {
        for (String blank : new String[] {null, "", "   "}) {
            WorkerHttpClient client = clientWith("http://api.example.test", blank);

            assertThat(ReflectionTestUtils.getField(client, "usageHttp")).as("override=%s", blank)
                    .isSameAs(ReflectionTestUtils.getField(client, "http"));
        }
        WorkerHttpClient separate = clientWith("http://api.example.test", "http://usage.example.test:8095");
        assertThat(ReflectionTestUtils.getField(separate, "usageHttp"))
                .isNotSameAs(ReflectionTestUtils.getField(separate, "http"));
    }
}
