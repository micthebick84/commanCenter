package com.hamonsoft.netismaker.workerdaemon;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedWriter;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 사용량 수집을 Rust 워커에 넘기기 전에 손으로 돌리는 확인. 고정해 둔 실제 기록 복사본을 진짜 수집기로 읽고
 * API가 받았을 이벤트를 키 순서로 파일에 쓴다 — 같은 복사본으로 worker-rs/tests/usage_real_check.rs가 쓴 파일과
 * 같아야 한다. 환경변수가 없으면 건너뛴다(CI·일반 시험에서 안 돈다).
 *
 * <pre>
 * USAGE_CHECK_PROJECTS=복사본을 "projects"로 품은 폴더 USAGE_CHECK_OUT=파일 \
 *   [USAGE_CHECK_ROOTS=쉼표 목록(글자로만 씀)] [USAGE_CHECK_MAX_MB=256] \
 *   ./gradlew test --tests '*ClaudeUsageRealCheck' --rerun
 * </pre>
 *
 * --rerun이 없으면 gradle이 바뀐 것이 없다며 건너뛴다(결과 파일이 안 생긴다). 결과 파일에는 세션 id가 있다 — 이 PC 밖으로 내보내지 말고 끝나면 지울 것.
 */
@EnabledIfEnvironmentVariable(named = "USAGE_CHECK_PROJECTS", matches = ".+")
@EnabledIfEnvironmentVariable(named = "USAGE_CHECK_OUT", matches = ".+")
class ClaudeUsageRealCheck {

    @TempDir
    Path home;

    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, String> events = new TreeMap<>();
    private final TreeSet<String> machines = new TreeSet<>();
    private volatile Throwable receiverFault;

    @Test
    void writesTheEventsOfAFrozenCopy() throws Exception {
        String roots = System.getenv().getOrDefault("USAGE_CHECK_ROOTS", "");
        int maxMb = Integer.parseInt(System.getenv().getOrDefault("USAGE_CHECK_MAX_MB", "256"));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        long[] total = new long[8];
        int rounds = 0;
        long began = System.nanoTime();
        try {
            server.createContext("/", ex -> {
                byte[] out = new byte[0];
                try {
                    int n = receive(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    out = ("{\"received\":" + n + ",\"inserted\":" + n + ",\"updated\":0,\"skipped\":0}")
                            .getBytes(StandardCharsets.UTF_8);
                } catch (Throwable t) {
                    receiverFault = t;
                }
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(receiverFault == null ? 200 : 500, out.length == 0 ? -1 : out.length);
                if (out.length > 0) ex.getResponseBody().write(out);
                ex.close();
            });
            server.start();
            WorkerProperties props = mock(WorkerProperties.class);
            when(props.apiBaseUrl()).thenReturn("http://127.0.0.1:" + server.getAddress().getPort());
            when(props.apiKey()).thenReturn("fake-api-key");
            when(props.id()).thenReturn("usage-check");
            when(props.worktreeRoot()).thenReturn(home.resolve("no-worktrees").toString());
            when(props.reposDir()).thenReturn(home.resolve("no-repos").toString());
            var cfg = new UsageCollectProperties(true, 300, true, List.of(roots.split(",")), "2026-10-01",
                    "usage-check", maxMb, null);
            var collector = new ClaudeCodeUsageCollector(props, cfg, new WorkerHttpClient(props), home,
                    Map.of("CLAUDE_CONFIG_DIR", System.getenv("USAGE_CHECK_PROJECTS")));
            ClaudeCodeUsageCollector.Result r;
            do {
                r = collector.runOnce();
                assertThat(receiverFault).isNull();
                assertThat(r.sent()).isTrue();
                rounds++;
                total[0] = r.files();
                total[1] += r.newLines();
                total[2] += r.symphony();
                total[3] += r.direct();
                total[4] += r.directDropped();
                total[5] += r.beforeCountFrom();
                total[6] += r.unreadable();
                total[7] += r.inserted();
            } while (r.budgetHit());
        } finally {
            server.stop(0);
        }
        long tookMs = (System.nanoTime() - began) / 1_000_000;
        try (BufferedWriter out = Files.newBufferedWriter(Path.of(System.getenv("USAGE_CHECK_OUT")))) {
            for (String text : events.values()) {
                out.write(text);
                out.write('\n');
            }
            out.write("TOTAL rounds=" + rounds + " files=" + total[0] + " newLines=" + total[1]
                    + " symphony=" + total[2] + " direct=" + total[3] + " directDropped=" + total[4]
                    + " beforeCountFrom=" + total[5] + " unreadable=" + total[6] + " sentEvents=" + total[7]
                    + " keys=" + events.size() + " machines=" + String.join("|", machines) + "\n");
        }
        System.out.println("usage check: " + rounds + " rounds, " + events.size() + " keys, " + tookMs + " ms");
    }

    /** 받은 묶음의 이벤트를 보낸 글자 그대로 키별로 남긴다(뒤에 온 것이 이긴다). */
    private int receive(String body) throws IOException {
        List<String> texts = new ArrayList<>();
        try (JsonParser p = new JsonFactory().createParser(body)) {
            while (p.nextToken() != null) {
                if (p.currentToken() == JsonToken.FIELD_NAME && "machine".equals(p.currentName())) {
                    machines.add(p.nextTextValue());
                } else if (p.currentToken() == JsonToken.START_ARRAY && "events".equals(p.currentName())) {
                    while (p.nextToken() == JsonToken.START_OBJECT) {
                        int from = (int) p.currentTokenLocation().getCharOffset();
                        p.skipChildren();
                        texts.add(body.substring(from, (int) p.currentLocation().getCharOffset()));
                    }
                }
            }
        }
        for (String text : texts) {
            JsonNode event = mapper.readTree(text);
            events.put(event.get("eventKey").asText(), text);
        }
        return texts.size();
    }
}
