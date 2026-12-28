package com.hamonsoft.netismaker.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hamonsoft.netismaker.service.GitLabProjectClient.Raw;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;

/** 상태 코드를 지키는 조회. "권한 없음"과 "없음"이 섞이면 안 끝난 일이 끝난 것으로 보인다. */
@ExtendWith(OutputCaptureExtension.class)
class GitLabProjectClientStatusTest {

    private static final String TOKEN = "FAKE-token-123";
    private static final String PATH = "/api/v4/projects/group%2Falpha/merge_requests";
    private static final Duration LIMIT = Duration.ofMillis(500);

    private HttpServer server;
    private final List<String> seen = new CopyOnWriteArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile int status = 200;
    private volatile String body = "[]";
    /** 참이면 머리와 본문 조금만 보내고 멈춘다. */
    private volatile boolean stalled;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            seen.add(ex.getRequestMethod() + " " + ex.getRequestURI() + " "
                    + ex.getRequestHeaders().getFirst("PRIVATE-TOKEN"));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            if (stalled) {
                ex.sendResponseHeaders(status, 0);
                ex.getResponseBody().write(bytes, 0, 1);
                ex.getResponseBody().flush();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else {
                ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
                ex.getResponseBody().write(bytes);
            }
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
    }

    private GitLabProjectClient client(String token) {
        return new GitLabProjectClient("http://127.0.0.1:" + server.getAddress().getPort(), token,
                new ObjectMapper(), LIMIT);
    }

    private Raw ask() {
        return client(TOKEN).getRaw(PATH, "?state=all");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "200 | {\"message\":\"있음\"}",
            "400 | {\"message\":\"Could not find ref: 1234\"}",
            "403 | {\"message\":\"403 Forbidden\"}",
            "404 | {\"message\":\"404 Project Not Found\"}",
            "429 | {\"message\":\"Retry later\"}",
            "500 | {\"message\":\"500 Internal Server Error\"}"})
    void 상태와_본문을_그대로_준다(int status, String body) throws IOException {
        this.status = status;
        this.body = body;

        assertThat(ask()).isEqualTo(new Raw(status, new ObjectMapper().readTree(body)));
    }

    @Test
    void 토큰은_머리로만_보낸다() {
        ask();

        assertThat(seen).containsExactly("GET " + PATH + "?state=all " + TOKEN);
    }

    @Test
    @Timeout(10)
    void 본문이_멈추면_시간_안에_돌아온다() {
        stalled = true;
        long start = System.nanoTime();

        assertThat(ask().status()).isZero();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(LIMIT.multipliedBy(6));
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 502})
    void JSON이_아니면_상태가_0이다(int status) {
        this.status = status;
        body = "<html>Bad Gateway</html>";

        assertThat(ask().status()).isZero();
    }

    @Test
    void 닿지_못하거나_주소가_틀리면_상태가_0이다() {
        assertThat(client(TOKEN).getRaw("/api/v4/projects/빈 칸", "").status()).isZero();
        assertThat(seen).isEmpty();

        GitLabProjectClient client = client(TOKEN);
        server.stop(0);
        assertThat(client.getRaw(PATH, "").status()).isZero();
    }

    @Test
    void 설정이_없으면_묻지_않고_상태가_0이다() {
        assertThat(client("").getRaw(PATH, "").status()).isZero();

        assertThat(seen).isEmpty();
    }

    /** 끊김을 알리지 않으면 부른 쪽이 "묻지 못함"과 구별할 수 없다. */
    @Test
    void 끊기면_바로_돌아오고_끊김_표시를_남긴다() {
        stalled = true;
        Thread.currentThread().interrupt();

        Raw raw = ask();

        assertThat(Thread.interrupted()).isTrue();
        assertThat(raw.status()).isZero();
    }

    @Test
    void 토큰과_본문은_로그에_남지_않는다(CapturedOutput output) {
        body = "비밀이 든 본문";
        GitLabProjectClient client = client(TOKEN);
        client.getRaw(PATH + "/" + TOKEN, "?source_branch=" + TOKEN);
        server.stop(0);
        client.getRaw(PATH + "/" + TOKEN, "?source_branch=" + TOKEN);
        // 머리로 보낼 수 없는 토큰의 예외 글에는 토큰이 그대로 들어 있다
        client(TOKEN + "\n끝").getRaw(PATH, "");

        assertThat(output).contains("GitLab 조회").doesNotContain(TOKEN).doesNotContain("비밀이 든 본문");
    }
}
