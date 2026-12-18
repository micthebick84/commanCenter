package com.hamonsoft.netismaker.service.deploytool;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 앱 HTTP 요청 — 127.0.0.1의 임시 서버만 쓴다. */
@Timeout(10)
class DeployHttpClientTest {

    private HttpServer server;
    private ExecutorService pool;
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger secondCalls = new AtomicInteger();
    private final Map<String, Headers> seenHeaders = new ConcurrentHashMap<>();
    private final Map<String, String> seenMethods = new ConcurrentHashMap<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        pool = Executors.newCachedThreadPool();
        server.setExecutor(pool);
        server.createContext("/redirect", ex -> {
            ex.getResponseHeaders().add("Location", "/second");
            respond(ex, 302, new byte[0]);
        });
        server.createContext("/second", ex -> {
            secondCalls.incrementAndGet();
            respond(ex, 200, "second".getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/big", ex -> {
            byte[] mb = new byte[1024 * 1024];
            Arrays.fill(mb, (byte) 'b');
            respond(ex, 200, mb);
        });
        server.createContext("/stall", ex -> {
            try {
                ex.getResponseHeaders().add("Content-Type", "text/plain");
                ex.sendResponseHeaders(200, 0); // chunked — 헤더만 보내고 본문은 멈춘다
                ex.getResponseBody().write("par".getBytes(StandardCharsets.UTF_8));
                ex.getResponseBody().flush();
                release.await();
            } catch (IOException | InterruptedException ignored) {
                // 클라이언트가 끊었거나 정리 중
            }
            ex.close();
        });
        server.createContext("/echo", ex -> {
            seenHeaders.put(ex.getRequestURI().toString(), ex.getRequestHeaders());
            seenMethods.put(ex.getRequestURI().toString(), ex.getRequestMethod());
            ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            ex.getResponseHeaders().add("X-Multi", "one");
            ex.getResponseHeaders().add("X-Multi", "two");
            respond(ex, 200, "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
        });
        server.start();
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
        pool.shutdownNow();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
    }

    private static void respond(HttpExchange ex, int status, byte[] body) {
        try {
            ex.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(body);
                }
            }
        } catch (IOException ignored) {
            // 클라이언트가 먼저 끊은 경우(256KB에서 구독을 끊는 시험)
        }
        ex.close();
    }

    @Test
    void 리다이렉트를_따라가지_않는다() throws Exception {
        DeployHttpClient.Reply r = new DeployHttpClient().send("GET", uri("/redirect"), Duration.ofSeconds(5));

        assertThat(r.status()).isEqualTo(302);
        assertThat(r.headerLines()).anySatisfy(l -> assertThat(l).matches("(?i)location: /second"));
        assertThat(secondCalls.get()).isZero();
        assertThat(r.body()).isEmpty();
        assertThat(r.truncated()).isFalse();
    }

    @Test
    void 본문은_256KB까지만_읽는다() throws Exception {
        DeployHttpClient.Reply r = new DeployHttpClient().send("GET", uri("/big"), Duration.ofSeconds(5));

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().length).isEqualTo(262144);
        assertThat(r.truncated()).isTrue();
    }

    @Test
    void 본문이_멈춘_서버도_제한_시간에_끝난다() {
        DeployHttpClient client = new DeployHttpClient();
        long t0 = System.nanoTime();

        assertThatThrownBy(() -> client.send("GET", uri("/stall"), Duration.ofMillis(300)))
                .isInstanceOf(HttpTimeoutException.class);
        assertThat((System.nanoTime() - t0) / 1_000_000).isLessThan(2000);
    }

    @Test
    void 요청_헤더는_고정() throws Exception {
        DeployHttpClient.Reply r = new DeployHttpClient().send("GET", uri("/echo?x=1"), Duration.ofSeconds(5));

        Headers h = seenHeaders.get("/echo?x=1");
        assertThat(h.get("User-Agent")).containsExactly("symphony-question/1");
        assertThat(h.get("Accept")).containsExactly("*/*");
        assertThat(h.containsKey("Upgrade")).as("h2c 업그레이드를 시도하지 않는다").isFalse();
        assertThat(r.contentType()).isEqualTo("application/json; charset=utf-8");
        assertThat(new String(r.body(), StandardCharsets.UTF_8)).isEqualTo("{\"ok\":true}");
        assertThat(r.headerLines()).anySatisfy(l -> assertThat(l).matches("(?i)x-multi: one"));
        assertThat(r.headerLines()).anySatisfy(l -> assertThat(l).matches("(?i)x-multi: two"));
        assertThat(r.headerLines()).noneSatisfy(l -> assertThat(l).startsWith("HTTP/"));
    }

    @Test
    void HEAD는_본문을_보내지도_읽지도_않는다() throws Exception {
        DeployHttpClient.Reply r = new DeployHttpClient().send("HEAD", uri("/echo"), Duration.ofSeconds(5));

        assertThat(seenMethods.get("/echo")).isEqualTo("HEAD");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body()).isEmpty();
        assertThat(r.truncated()).isFalse();
    }

    @Test
    void GET_HEAD_밖의_방법은_거부() {
        assertThatThrownBy(() -> new DeployHttpClient().send("POST", uri("/echo"), Duration.ofSeconds(5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(seenMethods).isEmpty();
    }

    @Test
    void 연결이_거부되면_IOException() throws Exception {
        int port;
        try (java.net.ServerSocket s = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            port = s.getLocalPort();
        }
        URI closed = URI.create("http://127.0.0.1:" + port + "/");

        assertThatThrownBy(() -> new DeployHttpClient().send("GET", closed, Duration.ofSeconds(2)))
                .isInstanceOf(IOException.class);
    }
}
