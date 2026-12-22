package com.hamonsoft.netismaker.contract;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hamonsoft.netismaker.workerdaemon.ClaudeCodeUsageCollector;
import com.hamonsoft.netismaker.workerdaemon.ClaudeCodeUsageLineParser;
import com.hamonsoft.netismaker.workerdaemon.JsonlTail;
import com.hamonsoft.netismaker.workerdaemon.UsageCollectProperties;
import com.hamonsoft.netismaker.workerdaemon.UsageCollectorState;
import com.hamonsoft.netismaker.workerdaemon.WorkerHttpClient;
import com.hamonsoft.netismaker.workerdaemon.WorkerProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * worker-rs 사용량 수집 이식의 계약(스펙 2026-12-22 §5.4·§7.1) — 줄 해석·꼬리 읽기·상태 파일·회차. 모든 {@code out}은 진짜 Java
 * 코드를 돌려 만든다. 다시 쓰기: ./gradlew test --tests '*WorkerRsJobsUsageCasesTest' -Dcontract.update=true --no-daemon
 *
 * <p>{@code cases/job-usage-line.json}: {@code in.base64}는 줄의 바이트(개행 없음).
 *
 * <p>{@code cases/job-usage-run.json}: {@code in.op}이 {@code "machine"}이면 PC 이름 사례(호스트 이름은 {hostname}),
 * {@code "run"}이면 {@code in.rounds}를 같은 임시 홈에서 차례로 돈다. 회차의 {@code writes}는 {@code {projects}} 아래 파일 조작이다:
 * {@code content}(새로 씀)·{@code append}(덧붙임)·{@code delete}·셋 다 없으면 수정 시각만 바꿈. {@code mtimeNanos}는 조작 뒤의 수정 시각
 * (epoch 나노초). 내용은 조각 목록이고 조각은 {@code {"text"}}, {@code {"pad":{prefix,char,count,suffix}}}(prefix + char×count + suffix),
 * {@code {"repeat":{template,count}}}(template의 {i} = 0부터) 중 하나다. {@code reply}는 묶음마다 돌려주는 응답이다. {@code out.rounds}의 {@code batches}는 가짜 서버가
 * 받은 JSON이되, 한 묶음이라도 이벤트가 100건을 넘는 회차는 모든 묶음을
 * {@code {machine,unreadableLines,size,first,last}}로 줄여 적는다. {@code reply} 대신 {@code replies}(목록)가 있으면 n번째 묶음에 n번째
 * 응답을 돌려준다(목록보다 묶음이 많으면 마지막 것). {@code in.config}의 worktreeRoot·reposDir은 SYMPHONY 판정에 쓰는 값이다.
 *
 * <p>적어 둔 묶음의 숫자는 JSON 트리를 거치며 표기가 바뀐다({@code 1.7934912E+9}) — 전선 위의 정확한 글자는 {@code usage-call.json}이
 * 묶는다. {@code machine} 사례의 {@code configured}는 운영자가 설정한 값이다: {@code UsageCollectProperties}가 빈 값을 {@code machineName()}에
 * 닿기 전에 null로 바꾸므로 빈 값도 호스트 이름이 된다.
 * {@code state}는 회차 뒤 상태 파일(없으면 null)이고 키의 임시 경로는 {@code {projects}/…}(구분자 {@code /})로 바꾼다.
 */
class WorkerRsJobsUsageCasesTest {

    private final WorkerRsContractTest contract = new WorkerRsContractTest();
    /** 받은 숫자(occurredAt)의 자릿수를 잃지 않게 BigDecimal로 읽는다. */
    private final ObjectMapper exact = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    @TempDir
    Path tmp;

    // ---------- line parser ----------

    private static final String TS = "2026-11-01T00:00:00Z";
    private static final String USAGE = "{\"input_tokens\":1,\"output_tokens\":2,\"cache_read_input_tokens\":3}";

    /** 정상 assistant 줄 — 칸은 JSON 글자 그대로 넣는다. null이면 그 칸을 뺀다. */
    private static String line(String type, String id, String requestId, String timestamp, String model, String usage,
                               String extraRoot) {
        StringBuilder message = new StringBuilder("{");
        if (id != null) message.append("\"id\":").append(id).append(',');
        if (model != null) message.append("\"model\":").append(model).append(',');
        if (usage != null) message.append("\"usage\":").append(usage).append(',');
        message.append("\"role\":\"assistant\"}");
        StringBuilder root = new StringBuilder("{");
        if (type != null) root.append("\"type\":").append(type).append(',');
        if (requestId != null) root.append("\"requestId\":").append(requestId).append(',');
        if (timestamp != null) root.append("\"timestamp\":").append(timestamp).append(',');
        if (extraRoot != null) root.append(extraRoot).append(',');
        root.append("\"message\":").append(message).append('}');
        return root.toString();
    }

    private static String usageLine(String usage) {
        return line("\"assistant\"", "\"msg_1\"", "\"req_1\"", q(TS), "\"m\"", usage, null);
    }

    private static String extra(String extraRoot) {
        return line("\"assistant\"", "\"msg_1\"", "\"req_1\"", q(TS), "\"m\"", USAGE, extraRoot);
    }

    /** 정상 줄의 message 안에 content를 넣는다. */
    private static String inContent(String content) {
        String ok = usageLine(USAGE);
        String at = "\"role\":\"assistant\"";
        assertThat(ok).contains(at);
        return ok.replace(at, at + ",\"content\":" + content);
    }

    private static String keyed(String id, String requestId) {
        return line("\"assistant\"", id, requestId, q(TS), "\"m\"", USAGE, null);
    }

    private static String q(String s) {
        return "\"" + s + "\"";
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** s 안의 \u0001 자리에 raw 바이트를 넣는다. */
    private static byte[] splice(String s, byte... raw) throws IOException {
        int at = s.indexOf('\u0001');
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(bytes(s.substring(0, at)));
        out.write(raw);
        out.write(bytes(s.substring(at + 1)));
        return out.toByteArray();
    }

    @Test
    void usageLineCases() throws Exception {
        String ok = usageLine(USAGE);
        String full = line("\"assistant\"", "\"msg_1\"", "\"req_1\"", q("2026-11-01T09:00:00.123+09:00"),
                "\"claude-opus-5-5\"", "{\"input_tokens\":10,\"output_tokens\":20,\"cache_read_input_tokens\":30,"
                        + "\"cache_creation_input_tokens\":99,\"cache_creation\":{\"ephemeral_5m_input_tokens\":40,"
                        + "\"ephemeral_1h_input_tokens\":50},\"speed\":\"fast\",\"service_tier\":\"standard\"}",
                "\"cwd\":\"C:\\\\fake\\\\wt\",\"entrypoint\":\"cli\",\"sessionId\":\"s-1\",\"isSidechain\":true");
        Map<String, byte[]> in = new java.util.LinkedHashMap<>();
        in.put("empty", new byte[0]);
        in.put("spaces", bytes("   "));
        in.put("tab-cr", bytes("\t\r"));
        in.put("broken-json", bytes("{\"type\":\"assistant\","));
        in.put("not-json", bytes("hello"));
        in.put("top-array", bytes("[1,2]"));
        in.put("top-number", bytes("42"));
        in.put("top-string", bytes("\"assistant\""));
        in.put("top-null", bytes("null"));
        in.put("full", bytes(full));
        in.put("minimal", bytes(ok));
        in.put("trailing-text", bytes(ok + " tail"));
        in.put("trailing-brace", bytes(ok + "}"));
        in.put("trailing-second-object", bytes(ok + "{\"type\":\"user\"}"));
        in.put("bom", splice("\u0001" + ok, (byte) 0xEF, (byte) 0xBB, (byte) 0xBF));
        in.put("invalid-utf8-in-content", splice(extra("\"content\":\"a\u0001b\""), (byte) 0xFF));
        in.put("type-user", bytes(line("\"user\"", "\"msg_1\"", null, q(TS), null, USAGE, null)));
        in.put("type-number", bytes(line("1", "\"msg_1\"", null, q(TS), null, USAGE, null)));
        in.put("type-missing", bytes(line(null, "\"msg_1\"", null, q(TS), null, USAGE, null)));
        in.put("no-message", bytes("{\"type\":\"assistant\"}"));
        in.put("message-string", bytes("{\"type\":\"assistant\",\"message\":\"x\"}"));
        in.put("no-usage", bytes(usageLine(null)));
        in.put("usage-string", bytes(usageLine("\"lots\"")));
        in.put("usage-null", bytes(usageLine("null")));
        in.put("usage-empty-object", bytes(usageLine("{}")));
        in.put("id-missing", bytes(keyed(null, "\"req_1\"")));
        in.put("id-blank", bytes(keyed("\"   \"", "\"req_1\"")));
        in.put("id-number", bytes(keyed("7", "\"req_1\"")));
        in.put("request-id-missing", bytes(keyed("\"msg_1\"", null)));
        in.put("request-id-blank", bytes(keyed("\"msg_1\"", "\"  \"")));
        in.put("request-id-number", bytes(keyed("\"msg_1\"", "5")));
        in.put("key-200-ascii", bytes(keyed(q("a".repeat(200)), null)));
        in.put("key-201-ascii", bytes(keyed(q("a".repeat(201)), null)));
        in.put("key-200-hangul", bytes(keyed(q("한".repeat(200)), null)));
        in.put("key-201-hangul", bytes(keyed(q("한".repeat(201)), null)));
        in.put("key-200-emoji", bytes(keyed(q("😀".repeat(100)), null)));
        in.put("key-201-emoji", bytes(keyed(q("😀".repeat(100) + "a"), null)));
        in.put("key-200-with-request", bytes(keyed(q("😀".repeat(50)), q("b".repeat(99)))));
        in.put("key-201-with-request", bytes(keyed(q("😀".repeat(50)), q("b".repeat(100)))));
        in.put("timestamp-missing", bytes(line("\"assistant\"", "\"msg_1\"", null, null, null, USAGE, null)));
        in.put("timestamp-number", bytes(line("\"assistant\"", "\"msg_1\"", null, "1796000523", null, USAGE, null)));
        in.put("timestamp-bad", bytes(line("\"assistant\"", "\"msg_1\"", null, q("yesterday"), null, USAGE, null)));
        in.put("cache-creation-absent", bytes(usageLine("{\"cache_creation_input_tokens\":7}")));
        in.put("cache-creation-present", bytes(usageLine("{\"cache_creation_input_tokens\":99,"
                + "\"cache_creation\":{\"ephemeral_5m_input_tokens\":1,\"ephemeral_1h_input_tokens\":2}}")));
        in.put("cache-creation-only-1h", bytes(usageLine("{\"cache_creation_input_tokens\":99,"
                + "\"cache_creation\":{\"ephemeral_1h_input_tokens\":2}}")));
        in.put("cache-creation-zero-sum", bytes(usageLine("{\"cache_creation_input_tokens\":7,"
                + "\"cache_creation\":{\"ephemeral_5m_input_tokens\":0,\"ephemeral_1h_input_tokens\":0}}")));
        in.put("cache-creation-number", bytes(usageLine("{\"cache_creation_input_tokens\":7,\"cache_creation\":5}")));
        in.put("tokens-text", bytes(usageLine("{\"input_tokens\":\"5\",\"output_tokens\":true,\"cache_read_input_tokens\":null}")));
        in.put("tokens-negative", bytes(usageLine("{\"input_tokens\":-5,\"output_tokens\":-1.5}")));
        in.put("tokens-fraction", bytes(usageLine("{\"input_tokens\":1.9,\"output_tokens\":1e3,\"cache_read_input_tokens\":0.5}")));
        in.put("tokens-long-max", bytes(usageLine("{\"input_tokens\":9223372036854775807}")));
        in.put("tokens-over-long", bytes(usageLine("{\"input_tokens\":9223372036854775808,\"output_tokens\":1e30,\"cache_read_input_tokens\":4}")));
        in.put("sidechain-true", bytes(extra("\"isSidechain\":true")));
        in.put("sidechain-false", bytes(extra("\"isSidechain\":false")));
        in.put("sidechain-text-true", bytes(extra("\"isSidechain\":\"true\"")));
        in.put("sidechain-text-true-spaced", bytes(extra("\"isSidechain\":\" true \"")));
        in.put("sidechain-text-upper", bytes(extra("\"isSidechain\":\"TRUE\"")));
        in.put("sidechain-one", bytes(extra("\"isSidechain\":1")));
        in.put("sidechain-two", bytes(extra("\"isSidechain\":2")));
        in.put("sidechain-zero", bytes(extra("\"isSidechain\":0")));
        in.put("sidechain-fraction", bytes(extra("\"isSidechain\":1.5")));
        in.put("sidechain-null", bytes(extra("\"isSidechain\":null")));
        in.put("sidechain-object", bytes(extra("\"isSidechain\":{}")));
        in.put("duplicate-field-root", bytes(extra("\"sessionId\":\"first\",\"sessionId\":\"last\"")));
        in.put("duplicate-field-usage", bytes(usageLine("{\"input_tokens\":1,\"input_tokens\":2}")));
        in.put("duplicate-type-user-then-assistant", bytes("{\"type\":\"user\"," + ok.substring(1)));
        in.put("duplicate-type-assistant-then-user", bytes(ok.substring(0, ok.length() - 1) + ",\"type\":\"user\"}"));
        in.put("deep-tool-input-200", bytes(extra("\"toolUseResult\":" + "{\"a\":".repeat(200) + "1" + "}".repeat(200))));
        in.put("lone-surrogate-escape", bytes(extra("\"content\":\"x\\ud83d y\"")));
        in.put("lone-surrogate-in-unused-root-field", bytes(line("\"assistant\"", "\"msg_1\"", null, q(TS), "\"m\"", USAGE, "\"note\":\"\\udc00\"")));
        // 실제 줄처럼 message.content 안 — 파서가 message를 읽더라도 content는 풀지 않아야 한다
        in.put("invalid-utf8-in-message-content", splice(inContent("\"a\u0001b\""), (byte) 0xFF));
        in.put("lone-surrogate-in-message-content", bytes(inContent("[{\"type\":\"text\",\"text\":\"x\\ud83d y\"}]")));
        in.put("deep-tool-input-200-in-message-content", bytes(inContent("[{\"type\":\"tool_use\",\"name\":\"t\",\"input\":"
                + "{\"a\":".repeat(200) + "1" + "}".repeat(200) + "}]")));
        in.put("model-missing", bytes(line("\"assistant\"", "\"msg_1\"", null, q(TS), null, USAGE, null)));
        in.put("model-blank", bytes(line("\"assistant\"", "\"msg_1\"", null, q(TS), "\"  \"", USAGE, null)));
        in.put("model-number", bytes(line("\"assistant\"", "\"msg_1\"", null, q(TS), "3", USAGE, null)));
        in.put("cwd-number", bytes(extra("\"cwd\":12,\"entrypoint\":false,\"sessionId\":{}")));

        WorkerRsJobsCasesTest.Cases cases = new WorkerRsJobsCasesTest.Cases(contract);
        in.forEach((name, raw) -> {
            ObjectNode n = cases.add(name);
            n.putObject("in").put("base64", Base64.getEncoder().encodeToString(raw));
            var parsed = ClaudeCodeUsageLineParser.parse(raw);
            ObjectNode out = n.putObject("out");
            out.put("kind", parsed.kind().name());
            var l = parsed.line();
            if (l == null) return;
            ObjectNode o = out.putObject("line");
            o.put("eventKey", l.eventKey());
            o.putObject("occurredAt").put("epochSecond", l.occurredAt().toEpochSecond()).put("nano", l.occurredAt().getNano());
            o.put("cwd", l.cwd()).put("model", l.model()).put("speed", l.speed()).put("serviceTier", l.serviceTier())
                    .put("entrypoint", l.entrypoint()).put("sessionId", l.sessionId()).put("sidechain", l.sidechain())
                    .put("input", l.input()).put("output", l.output()).put("cacheWrite5m", l.cacheWrite5m())
                    .put("cacheWrite1h", l.cacheWrite1h()).put("cacheRead", l.cacheRead());
        });
        contract.checkJson("cases/job-usage-line.json", cases.arr);
    }

    // ---------- tail ----------

    @Test
    void usageTailCases() throws Exception {
        WorkerRsJobsCasesTest.Cases cases = new WorkerRsJobsCasesTest.Cases(contract);
        tail(cases, "crlf", "a\r\nbb\r\n\r\nc\n", 0, 1000);
        tail(cases, "bare-cr-kept", "a\rb\r\r\n", 0, 1000);
        tail(cases, "partial-tail", "a\nbb\nccc", 0, 1000);
        tail(cases, "only-partial", "abc", 0, 1000);
        tail(cases, "from-middle", "aaa\nbbb\nccc\n", 4, 1000);
        tail(cases, "from-mid-line", "aaa\nbbb\n", 2, 1000);
        tail(cases, "budget-on-boundary", "aaa\nbbb\nccc\n", 0, 8);
        tail(cases, "budget-inside-line", "aaa\nbbb\nccc\n", 0, 5);
        tail(cases, "budget-from-offset", "aaa\nbbb\nccc\nddd\n", 4, 5);
        tail(cases, "budget-zero", "aaa\nbbb\n", 0, 0);
        tail(cases, "line-over-budget", "a".repeat(40) + "\nbb\n", 0, 4);
        tail(cases, "partial-line-over-budget", "a".repeat(40), 0, 4);
        tail(cases, "empty-file", "", 0, 1000);
        tail(cases, "offset-at-end", "aaa\n", 4, 1000);
        tail(cases, "offset-past-end", "aaa\n", 100, 1000);
        tail(cases, "multibyte", "한글\n😀\n", 0, 1000);
        contract.checkJson("cases/job-usage-tail.json", cases.arr);
    }

    private void tail(WorkerRsJobsCasesTest.Cases cases, String name, String content, long offset, long budget)
            throws IOException {
        Path file = Files.writeString(tmp.resolve(name + ".jsonl"), content, StandardCharsets.UTF_8);
        JsonlTail.Chunk chunk = JsonlTail.read(file, offset, budget);
        ObjectNode n = cases.add(name);
        n.putObject("in").put("content", content).put("offset", offset).put("budget", budget);
        ObjectNode out = n.putObject("out");
        ArrayNode lines = out.putArray("lines");
        chunk.lines().forEach(b -> lines.add(new String(b, StandardCharsets.UTF_8)));
        out.put("nextOffset", chunk.nextOffset());
    }

    // ---------- state ----------

    private static final String WRITTEN_BY_RUST =
            "{\"version\":1,\"files\":{\"C:\\\\fake\\\\a.jsonl\":{\"offset\":10,\"size\":12,\"mtimeMillis\":1796000523456}}}";

    @Test
    void usageStateCases() throws Exception {
        WorkerRsJobsCasesTest.Cases cases = new WorkerRsJobsCasesTest.Cases(contract);
        var mark = new UsageCollectorState.FileMark(10, 10, 5000);
        var partial = new UsageCollectorState.FileMark(8, 10, 5000);
        var overshoot = new UsageCollectorState.FileMark(12, 10, 5000);
        marks(cases, "no-mark", null, 10, 5000);
        marks(cases, "unchanged", mark, 10, 5000);
        marks(cases, "grown", mark, 15, 6000);
        marks(cases, "grown-same-mtime", mark, 15, 5000);
        marks(cases, "shrunk", mark, 9, 6000);
        marks(cases, "same-size-new-mtime", mark, 10, 5001);
        marks(cases, "partial-unchanged", partial, 10, 5000);
        marks(cases, "partial-grown", partial, 20, 6000);
        marks(cases, "partial-new-mtime", partial, 10, 5001);
        marks(cases, "offset-past-size", overshoot, 10, 5000);
        marks(cases, "offset-past-size-grown", overshoot, 11, 6000);
        marks(cases, "offset-equals-new-size", overshoot, 12, 6000);

        load(cases, "written-by-rust", WRITTEN_BY_RUST);
        load(cases, "two-files", "{\"version\":1,\"files\":{\"a\":{\"offset\":0,\"size\":0,\"mtimeMillis\":-1},"
                + "\"b\":{\"offset\":5,\"size\":3,\"mtimeMillis\":0}}}");
        load(cases, "unknown-fields", "{\"version\":1,\"extra\":true,\"files\":{\"a\":{\"offset\":1,\"size\":2,\"mtimeMillis\":3,\"x\":\"y\"}}}");
        load(cases, "empty-files", "{\"version\":1,\"files\":{}}");
        load(cases, "version-2", "{\"version\":2,\"files\":{}}");
        load(cases, "version-fraction", "{\"version\":1.0,\"files\":{}}");
        load(cases, "version-text", "{\"version\":\"1\",\"files\":{}}");
        load(cases, "version-missing", "{\"files\":{}}");
        load(cases, "files-array", "{\"version\":1,\"files\":[]}");
        load(cases, "files-missing", "{\"version\":1}");
        load(cases, "negative-offset", "{\"version\":1,\"files\":{\"a\":{\"offset\":-1,\"size\":2,\"mtimeMillis\":3}}}");
        load(cases, "negative-size", "{\"version\":1,\"files\":{\"a\":{\"offset\":1,\"size\":-2,\"mtimeMillis\":3}}}");
        load(cases, "offset-fraction", "{\"version\":1,\"files\":{\"a\":{\"offset\":1.0,\"size\":2,\"mtimeMillis\":3}}}");
        load(cases, "offset-text", "{\"version\":1,\"files\":{\"a\":{\"offset\":\"1\",\"size\":2,\"mtimeMillis\":3}}}");
        load(cases, "offset-over-long", "{\"version\":1,\"files\":{\"a\":{\"offset\":9223372036854775808,\"size\":2,\"mtimeMillis\":3}}}");
        load(cases, "mark-missing-field", "{\"version\":1,\"files\":{\"a\":{\"offset\":1,\"size\":2}}}");
        load(cases, "one-bad-mark-empties-all", "{\"version\":1,\"files\":{\"a\":{\"offset\":1,\"size\":2,\"mtimeMillis\":3},\"b\":null}}");
        load(cases, "top-array", "[]");
        load(cases, "broken", "{\"version\":1,\"files\":{");
        load(cases, "empty-text", "");
        load(cases, "trailing-text", "{\"version\":1,\"files\":{}} tail");
        contract.checkJson("cases/job-usage-state.json", cases.arr);

        // Java가 다시 저장해도 같은 JSON — 양쪽이 서로의 파일을 읽는다는 증거의 Java 쪽
        Path file = Files.writeString(tmp.resolve("resave.json"), WRITTEN_BY_RUST, StandardCharsets.UTF_8);
        UsageCollectorState.load(file).saveAtomically(file);
        assertThat(contract.api.readTree(Files.readAllBytes(file))).isEqualTo(contract.api.readTree(WRITTEN_BY_RUST));
    }

    private void marks(WorkerRsJobsCasesTest.Cases cases, String name, UsageCollectorState.FileMark prev, long size,
                       long mtime) {
        ObjectNode n = cases.add(name);
        ObjectNode in = n.putObject("in");
        in.put("op", "marks");
        in.set("prev", contract.api.valueToTree(prev));
        in.put("size", size).put("mtimeMillis", mtime);
        n.putObject("out").put("unchanged", UsageCollectorState.unchanged(prev, size, mtime))
                .put("startOffset", UsageCollectorState.startOffset(prev, size, mtime));
    }

    @SuppressWarnings("unchecked")
    private void load(WorkerRsJobsCasesTest.Cases cases, String name, String text) throws IOException {
        Path file = Files.writeString(tmp.resolve("state-" + name + ".json"), text, StandardCharsets.UTF_8);
        UsageCollectorState state = UsageCollectorState.load(file);
        ObjectNode n = cases.add(name);
        n.putObject("in").put("op", "load").put("text", text);
        ObjectNode out = n.putObject("out");
        out.put("fresh", state.fresh());
        var files = (Map<String, UsageCollectorState.FileMark>) ReflectionTestUtils.getField(state, "files");
        out.set("files", contract.api.valueToTree(new TreeMap<>(files)));
    }

    // ---------- collector rounds ----------

    private static final long MTIME = 1_796_000_523_456_789_100L;
    private static final String SYM = "\"cwd\":\"C:/fake/wt/acme/widgets/task-1\"";
    private static final String DIR_CWD = "\"cwd\":\"C:/fake/elsewhere\"";

    private static String event(String id, String extraRoot, String timestamp, int tokens) {
        return line("\"assistant\"", q(id), "\"req_" + id + "\"", q(timestamp), "\"m-" + tokens + "\"",
                "{\"input_tokens\":" + tokens + ",\"output_tokens\":1}", extraRoot);
    }

    private static String sym(String id) {
        return event(id, SYM, TS, 1) + "\n";
    }

    private ObjectNode text(String s) {
        return contract.api.createObjectNode().put("text", s);
    }

    private ObjectNode pad(String prefix, String ch, int count, String suffix) {
        ObjectNode o = contract.api.createObjectNode();
        o.putObject("pad").put("prefix", prefix).put("char", ch).put("count", count).put("suffix", suffix);
        return o;
    }

    private ObjectNode repeat(String template, int count) {
        ObjectNode o = contract.api.createObjectNode();
        o.putObject("repeat").put("template", template).put("count", count);
        return o;
    }

    private ObjectNode op(String path, String kind, long mtime, ObjectNode... parts) {
        ObjectNode o = contract.api.createObjectNode().put("path", path);
        if (kind.equals("delete")) return o.put("delete", true);
        o.put("mtimeNanos", mtime);
        if (!kind.equals("touch")) {
            ArrayNode a = o.putArray(kind);
            for (ObjectNode p : parts) a.add(p);
        }
        return o;
    }

    private ObjectNode write(String path, long mtime, ObjectNode... parts) {
        return op(path, "content", mtime, parts);
    }

    private ObjectNode round(int status, ObjectNode... writes) {
        ObjectNode o = contract.api.createObjectNode();
        ArrayNode a = o.putArray("writes");
        for (ObjectNode w : writes) a.add(w);
        o.set("reply", reply(status));
        return o;
    }

    private ObjectNode reply(int status) {
        return contract.api.createObjectNode().put("status", status).put("inserted", 5).put("updated", 3)
                .put("skipped", 2);
    }

    /** 묶음마다 다른 응답을 주는 회차. */
    private ObjectNode roundByBatch(int[] statuses, ObjectNode... writes) {
        ObjectNode o = round(200, writes);
        o.remove("reply");
        ArrayNode a = o.putArray("replies");
        for (int s : statuses) a.add(reply(s));
        return o;
    }

    private static final String WORKTREE_ROOT = "C:/fake/wt";
    private static final String REPOS_DIR = "C:/fake/netis/repos";

    private ObjectNode config(boolean includeDirect, int maxMb) {
        ObjectNode o = contract.api.createObjectNode();
        o.put("worktreeRoot", WORKTREE_ROOT).put("reposDir", REPOS_DIR);
        o.put("includeDirect", includeDirect).put("countFrom", "2026-10-01").put("machine", "pc-test")
                .put("maxMbPerRun", maxMb);
        o.putArray("symphonyRoots").add("C:/fake/extra");
        return o;
    }

    @Test
    void usageRunCases() throws Exception {
        WorkerRsJobsCasesTest.Cases cases = new WorkerRsJobsCasesTest.Cases(contract);

        String same1 = line("\"assistant\"", "\"dup\"", "\"req_dup\"", q(TS), "\"m-10\"",
                "{\"input_tokens\":10,\"output_tokens\":1,"
                        + "\"cache_creation\":{\"ephemeral_5m_input_tokens\":6,\"ephemeral_1h_input_tokens\":3}}",
                SYM + ",\"sessionId\":\"first\"") + "\n";
        String same2 = line("\"assistant\"", "\"dup\"", "\"req_dup\"", q("2026-11-02T00:00:00.5+09:00"), "\"later\"",
                "{\"input_tokens\":4,\"output_tokens\":9,\"cache_read_input_tokens\":7,"
                        + "\"cache_creation\":{\"ephemeral_5m_input_tokens\":2,\"ephemeral_1h_input_tokens\":8}}",
                DIR_CWD + ",\"sessionId\":\"second\"") + "\n";
        run(cases, "same-key-takes-max", config(true, 256), round(200,
                write("alpha/one.jsonl", MTIME, text(same1)),
                write("beta/two.jsonl", MTIME + 100, text(same2))));

        String mixed = event("old", SYM, "2026-09-30T14:59:59.999Z", 1) + "\n"
                + event("boundary", SYM, "2026-09-30T15:00:00Z", 2) + "\n"
                + event("direct", DIR_CWD, TS, 3) + "\n"
                + event("extra", "\"cwd\":\"C:\\\\Fake\\\\Extra\\\\x\"", TS, 4) + "\n"
                + event("no-cwd", null, TS, 5) + "\n"
                + "{broken\n"
                + line("\"assistant\"", null, null, q(TS), null, USAGE, null) + "\n"
                + "{\"type\":\"user\"}\n"
                + "\n"
                + "{\"type\":\"assistant\",\"partial\":";
        for (boolean includeDirect : new boolean[]{false, true}) {
            run(cases, includeDirect ? "direct-included" : "direct-dropped", config(includeDirect, 256), round(200,
                    write("alpha/one.jsonl", MTIME, text(mixed)),
                    write("alpha/notes.txt", MTIME, text(sym("not-jsonl"))),
                    write("beta/subagents/deep.jsonl", MTIME, text(sym("nested") + sym("nested-2").replace("\n", "\r\n")))));
        }

        // 깨진 줄 하나 — 읽지 못한 줄 수는 모든 묶음에 같은 값으로 실린다
        run(cases, "two-batches", config(false, 256), round(200, write("alpha/one.jsonl", MTIME,
                text("{broken\n"), repeat(event("k{i}", SYM, TS, 1) + "\n", 1001))));
        run(cases, "second-batch-fails", config(false, 256),
                round(200, write("alpha/one.jsonl", MTIME, text(sym("a")))),
                roundByBatch(new int[]{200, 500}, op("alpha/one.jsonl", "append", MTIME + 1_000_000_000L,
                        repeat(event("k{i}", SYM, TS, 1) + "\n", 1001))),
                round(200));
        // 파일 하나는 상한(1MB) 안, 둘을 합치면 넘는다 — 셋째 파일은 그 회차에 손대지 않는다
        run(cases, "budget-spans-two-files", config(false, 1),
                round(200,
                        write("alpha/one.jsonl", MTIME, text(sym("a1")),
                                pad("{\"type\":\"user\",\"pad\":\"", "x", 600_000, "\"}\n"), text(sym("a2"))),
                        write("beta/two.jsonl", MTIME, text(sym("b1")),
                                pad("{\"type\":\"user\",\"pad\":\"", "x", 600_000, "\"}\n"), text(sym("b2"))),
                        write("gamma/three.jsonl", MTIME, text(sym("c")))),
                round(200));
        run(cases, "no-files", config(false, 256), round(200));

        run(cases, "budget-hit-then-resume", config(false, 1),
                round(200,
                        write("alpha/one.jsonl", MTIME, text(sym("a")),
                                pad("{\"type\":\"user\",\"pad\":\"", "x", 1_100_000, "\"}\n"), text(sym("b"))),
                        write("beta/two.jsonl", MTIME, text(sym("c")))),
                round(200));

        run(cases, "server-error-keeps-state", config(false, 256),
                round(200, write("alpha/one.jsonl", MTIME, text(sym("a")))),
                round(500, op("alpha/one.jsonl", "append", MTIME + 1_000_000_000L, text(sym("b")))),
                round(200));
        run(cases, "server-error-first-round", config(false, 256),
                round(500, write("alpha/one.jsonl", MTIME, text(sym("a")))),
                round(200));
        run(cases, "deleted-file-mark-removed", config(false, 256),
                round(200, write("alpha/one.jsonl", MTIME, text(sym("a"))),
                        write("beta/two.jsonl", MTIME, text(sym("b")))),
                round(200, op("beta/two.jsonl", "delete", 0)));
        run(cases, "resume-appended-only", config(false, 256),
                round(200, write("alpha/one.jsonl", MTIME, text(sym("a") + "{\"type\":\"user\""))),
                round(200, op("alpha/one.jsonl", "append", MTIME + 2_000_000_000L, text("}\n" + sym("b")))));
        run(cases, "resume-same-size-new-mtime", config(false, 256),
                round(200, write("alpha/one.jsonl", MTIME, text(sym("a")))),
                round(200, op("alpha/one.jsonl", "touch", MTIME + 1_000_000L)));
        run(cases, "resume-sub-millisecond-mtime-change-ignored", config(false, 256),
                round(200, write("alpha/one.jsonl", MTIME, text(sym("a")))),
                round(200, op("alpha/one.jsonl", "touch", MTIME + 100_000L)));
        run(cases, "resume-nothing-changed", config(false, 256),
                round(200, write("alpha/one.jsonl", MTIME, text(sym("a")))),
                round(200));
        run(cases, "resume-rewritten-shorter", config(false, 256),
                round(200, write("alpha/one.jsonl", MTIME, text(sym("a") + sym("b")))),
                round(200, write("alpha/one.jsonl", MTIME + 1_000_000_000L, text(sym("c")))));

        machine(cases, "machine-trimmed", "  pc-test  ");
        machine(cases, "machine-blank-uses-hostname", "   ");
        machine(cases, "machine-unset-uses-hostname", null);
        machine(cases, "machine-100", "p".repeat(100));
        machine(cases, "machine-101", "p".repeat(101));
        machine(cases, "machine-utf16-cut", "😀".repeat(60));
        contract.checkJson("cases/job-usage-run.json", cases.arr);
    }

    private ClaudeCodeUsageCollector collector(UsageCollectProperties cfg, WorkerHttpClient http, Path home,
                                               String worktreeRoot, String reposDir) throws Exception {
        WorkerProperties props = mock(WorkerProperties.class);
        when(props.worktreeRoot()).thenReturn(worktreeRoot);
        when(props.reposDir()).thenReturn(reposDir);
        var ctor = ClaudeCodeUsageCollector.class.getDeclaredConstructor(WorkerProperties.class,
                UsageCollectProperties.class, WorkerHttpClient.class, Path.class, Map.class);
        ctor.setAccessible(true);
        return ctor.newInstance(props, cfg, http, home, Map.of());
    }

    private void machine(WorkerRsJobsCasesTest.Cases cases, String name, String configured) throws Exception {
        var cfg = new UsageCollectProperties(true, 300, false, List.of(), null, configured, 1, null);
        String got = ReflectionTestUtils.invokeMethod(
                collector(cfg, mock(WorkerHttpClient.class), tmp, WORKTREE_ROOT, REPOS_DIR), "machineName");
        if (configured == null || configured.isBlank()) {
            String host;
            try {
                host = InetAddress.getLocalHost().getHostName();
            } catch (IOException e) {
                host = "unknown";   // Java 수집기와 같은 대체
            }
            assertThat(got).isEqualTo(host);
            got = "{hostname}";
        }
        ObjectNode n = cases.add(name);
        n.putObject("in").put("op", "machine").put("configured", configured);
        n.put("out", got);
    }

    private static byte[] expand(JsonNode parts) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode p : parts) {
            if (p.has("text")) sb.append(p.get("text").asText());
            else if (p.has("pad")) {
                JsonNode d = p.get("pad");
                sb.append(d.get("prefix").asText()).append(d.get("char").asText().repeat(d.get("count").asInt()))
                        .append(d.get("suffix").asText());
            } else {
                JsonNode d = p.get("repeat");
                for (int i = 0; i < d.get("count").asInt(); i++) {
                    sb.append(d.get("template").asText().replace("{i}", String.valueOf(i)));
                }
            }
        }
        return bytes(sb.toString());
    }

    private void run(WorkerRsJobsCasesTest.Cases cases, String name, ObjectNode config, ObjectNode... rounds)
            throws Exception {
        ObjectNode n = cases.add(name);
        ObjectNode in = n.putObject("in");
        in.put("op", "run");
        in.set("config", config);
        ArrayNode inRounds = in.putArray("rounds");
        ArrayNode outRounds = n.putObject("out").putArray("rounds");

        Path home = Files.createDirectories(tmp.resolve("home-" + name));
        Path projects = Files.createDirectories(home.resolve(".claude").resolve("projects"));
        List<String> roots = new ArrayList<>();
        config.get("symphonyRoots").forEach(r -> roots.add(r.asText()));
        var cfg = new UsageCollectProperties(true, 300, config.get("includeDirect").asBoolean(), roots,
                config.get("countFrom").asText(), config.get("machine").asText(), config.get("maxMbPerRun").asInt(), null);

        List<JsonNode> received = new ArrayList<>();
        List<JsonNode> replies = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/worker/usage/claude-code-events", ex -> {
                JsonNode body = exact.readTree(ex.getRequestBody().readAllBytes());
                received.add(body);
                JsonNode reply = replies.get(Math.min(received.size(), replies.size()) - 1);
                int status = reply.get("status").asInt();
                ObjectNode res = contract.api.createObjectNode();
                res.put("received", body.get("events").size()).put("inserted", reply.get("inserted").asInt())
                        .put("updated", reply.get("updated").asInt()).put("skipped", reply.get("skipped").asInt());
                byte[] out = contract.api.writeValueAsBytes(res);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(status, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            server.start();
            WorkerProperties clientProps = mock(WorkerProperties.class);
            when(clientProps.apiBaseUrl()).thenReturn("http://127.0.0.1:" + server.getAddress().getPort());
            when(clientProps.apiKey()).thenReturn("fake-api-key");
            ClaudeCodeUsageCollector collector = collector(cfg, new WorkerHttpClient(clientProps), home,
                    config.get("worktreeRoot").asText(), config.get("reposDir").asText());

            for (ObjectNode round : rounds) {
                inRounds.add(round);
                for (JsonNode w : round.get("writes")) apply(projects, w);
                replies.clear();
                if (round.has("replies")) round.get("replies").forEach(replies::add);
                else replies.add(round.get("reply"));
                received.clear();
                Object result = ReflectionTestUtils.invokeMethod(collector, "runOnce");
                ObjectNode out = outRounds.addObject();
                ObjectNode r = out.putObject("result");
                for (String field : List.of("skipped", "files", "newLines", "symphony", "direct", "directDropped",
                        "beforeCountFrom", "unreadable", "budgetHit", "sent", "inserted", "updated", "rejected")) {
                    r.set(field, contract.api.valueToTree((Object) ReflectionTestUtils.invokeMethod(result, field)));
                }
                ArrayNode batches = out.putArray("batches");
                boolean large = received.stream().anyMatch(b -> b.get("events").size() > 100);
                received.forEach(b -> batches.add(large ? summarized(b) : b));
                out.set("state", state(home, projects));
            }
        } finally {
            server.stop(0);
        }
    }

    private static void apply(Path projects, JsonNode w) throws IOException {
        Path file = projects.resolve(w.get("path").asText());
        if (w.has("delete")) {
            Files.delete(file);
            return;
        }
        Files.createDirectories(file.getParent());
        if (w.has("content")) Files.write(file, expand(w.get("content")));
        if (w.has("append")) Files.write(file, expand(w.get("append")), StandardOpenOption.APPEND);
        long nanos = w.get("mtimeNanos").asLong();
        Files.setLastModifiedTime(file, FileTime.from(Instant.ofEpochSecond(0, nanos)));
    }

    private JsonNode summarized(JsonNode batch) {
        JsonNode events = batch.get("events");
        ObjectNode o = contract.api.createObjectNode();
        o.set("machine", batch.get("machine"));
        o.set("unreadableLines", batch.get("unreadableLines"));
        o.put("size", events.size());
        o.set("first", events.get(0));
        o.set("last", events.get(events.size() - 1));
        return o;
    }

    private JsonNode state(Path home, Path projects) throws IOException {
        Path file = home.resolve("netis-maker").resolve("claude-usage-collector.state.json");
        if (!Files.exists(file)) return contract.api.nullNode();
        ObjectNode root = (ObjectNode) contract.api.readTree(Files.readAllBytes(file));
        ObjectNode files = contract.api.createObjectNode();
        String prefix = projects.toString();
        Map<String, JsonNode> sorted = new TreeMap<>();
        root.get("files").properties().forEach(e -> {
            assertThat(e.getKey()).startsWith(prefix);
            sorted.put("{projects}" + e.getKey().substring(prefix.length()).replace('\\', '/'), e.getValue());
        });
        sorted.forEach(files::set);
        root.set("files", files);
        return root;
    }
}
