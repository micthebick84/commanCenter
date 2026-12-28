package com.hamonsoft.netismaker.workrecord;

import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hamonsoft.netismaker.entity.WorkActivity;
import com.hamonsoft.netismaker.workrecord.wire.IngestReply;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot;
import com.hamonsoft.netismaker.workrecord.wire.SnapshotParser;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.lang.reflect.RecordComponent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SnapshotParserTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** 짝 없는 대리 문자는 UTF-8로 옮기면 물음표가 된다. 계약 파일에 적힌 대로 이스케이프로 보낸다. */
    private static final ObjectMapper ASCII = JsonMapper.builder().enable(JsonWriteFeature.ESCAPE_NON_ASCII).build();
    private static final long T = 1767225600000L;

    @TestFactory
    Stream<DynamicTest> 계약_파일의_예() throws IOException {
        JsonNode examples = contract("snapshot-v1.json").get("examples");
        assertThat(examples.size()).isGreaterThan(40);
        return stream(examples).map(c -> DynamicTest.dynamicTest(c.get("name").asText(), () -> {
            SnapshotParser.Parsed parsed = parse(ASCII.writeValueAsString(c.get("body")));
            assertThat(parsed.snapshot().format()).isEqualTo(1);
            assertThat(parsed.snapshot().items()).extracting(Snapshot.Item::seq)
                    .containsExactlyElementsOf(longs(c.get("items")));
            assertThat(parsed.badItems()).containsExactlyElementsOf(longs(c.get("badItems")).stream()
                    .map(seq -> new IngestReply.Result(seq, IngestReply.Code.BAD_ITEM)).toList());
        }));
    }

    @TestFactory
    Stream<DynamicTest> 계약_파일의_거절하는_본문() throws IOException {
        JsonNode bodies = contract("snapshot-v1.json").get("badBodies");
        assertThat(bodies.size()).isGreaterThan(10);
        return stream(bodies).map(c -> DynamicTest.dynamicTest(c.get("name").asText(), () ->
                assertThatThrownBy(() -> parse(c.get("raw").asText()))
                        .isInstanceOfSatisfying(SnapshotParser.BadBody.class,
                                e -> assertThat(e.reason()).isEqualTo(c.get("reason").asText()))));
    }

    @Test
    void 모든_칸을_읽는다() throws IOException {
        JsonNode body = contract("snapshot-v1.json").get("examples").get(0).get("body");
        Snapshot snapshot = parse(body.toString()).snapshot();

        assertThat(snapshot.plugin()).isEqualTo("0.1.0");
        assertThat(snapshot.probe()).containsExactly(body.get("probe").get(0).asText());
        Snapshot.Item item = snapshot.items().get(0);
        String repo = body.get("probe").get(0).asText();
        assertThat(item.session()).isEqualTo(new Snapshot.SessionSignal("S1", repo, WorkActivity.ASKING,
                at(T + 9), at(T + 1), at(T + 2), at(T + 3), at(T + 4), at(T + 5), at(T + 6), at(T + 7),
                "로그인 화면 개선", "로그인 오류 수정", "실패 문구를 고침"));
        assertThat(item.lines()).containsExactly(new Snapshot.LineSignal(T + 8, repo, "co-1.a_b", "feature/login",
                "S.2-x_1", at(T + 1), false, "0123456789abcdef0123456789abcdef01234567", at(T + 2),
                "fix: 로그인 문구", 3, 7, at(T + 3)));
    }

    @Test
    void 계약의_모든_칸_예는_레코드의_칸을_빠짐없이_담는다() throws IOException {
        JsonNode body = contract("snapshot-v1.json").get("examples").get(0).get("body");

        assertThat(names(body)).containsExactlyInAnyOrderElementsOf(components(Snapshot.class));
        JsonNode item = body.get("items").get(0);
        assertThat(names(item)).containsExactlyInAnyOrderElementsOf(components(Snapshot.Item.class));
        assertThat(names(item.get("session")))
                .containsExactlyInAnyOrderElementsOf(components(Snapshot.SessionSignal.class));
        assertThat(names(item.get("lines").get(0)))
                .containsExactlyInAnyOrderElementsOf(components(Snapshot.LineSignal.class));
    }

    @Test
    void 계약의_응답_모양() throws IOException {
        JsonNode reply = contract("snapshot-v1.json").get("reply");
        IngestReply built = new IngestReply(List.of(
                new IngestReply.Result(1, IngestReply.Code.OK), new IngestReply.Result(2, IngestReply.Code.BAD_ITEM),
                new IngestReply.Result(3, IngestReply.Code.CARD_LIMIT),
                new IngestReply.Result(4, IngestReply.Code.RETRY)),
                List.of(reply.get("unknownRepos").get(0).asText()));

        assertThat(JSON.readTree(JSON.writeValueAsString(built))).isEqualTo(reply);
    }

    @Test
    void 글은_가린_뒤_정한_길이로_자른다() throws IOException {
        ObjectNode body = (ObjectNode) contract("snapshot-v1.json").get("examples").get(0).get("body");
        ObjectNode session = (ObjectNode) body.get("items").get(0).get("session");
        ObjectNode line = (ObjectNode) body.get("items").get(0).get("lines").get(0);
        session.put("docTitle", "문".repeat(250));
        session.put("reportTitle", "password=FAKEpass123");
        session.put("reportSummary", "요".repeat(350));
        line.put("ownTitle", "커".repeat(250));
        line.put("branch", "main");
        body.put("plugin", "v".repeat(100));

        Snapshot snapshot = parse(body.toString()).snapshot();

        Snapshot.Item item = snapshot.items().get(0);
        assertThat(item.session().docTitle()).isEqualTo("문".repeat(200));
        assertThat(item.session().reportTitle()).isEqualTo("password=***");
        assertThat(item.session().reportSummary()).isEqualTo("요".repeat(300));
        assertThat(item.lines().get(0).ownTitle()).isEqualTo("커".repeat(200));
        assertThat(snapshot.plugin()).isEqualTo("v".repeat(40));
    }

    @Test
    void 토막_20개까지는_받는다() {
        assertThat(parse(items(20)).snapshot().items()).hasSize(20);
    }

    @Test
    void 토막이_21개째면_400() {
        assertThatThrownBy(() -> parse(items(21))).isInstanceOfSatisfying(SnapshotParser.BadBody.class,
                e -> assertThat(e.reason()).isEqualTo("TOO_MANY"));
    }

    @Test
    void 보낸_순서를_틀린_토막까지_그대로_알려_준다() {
        SnapshotParser.Parsed parsed = parse("""
                {"format":1,"items":[{"seq":7,"session":{"id":"S1"}},{"seq":3},{"seq":5,"session":{"id":"S1"}}]}""");

        assertThat(parsed.order()).containsExactly(7L, 3L, 5L);
        assertThat(parsed.snapshot().items()).extracting(Snapshot.Item::seq).containsExactly(7L, 5L);
        assertThat(parsed.badItems()).containsExactly(new IngestReply.Result(3, IngestReply.Code.BAD_ITEM));
        assertThatThrownBy(() -> parsed.order().add(1L)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void 토막이_없으면_순서도_비어_있다() {
        assertThat(parse("{\"format\":1,\"items\":[]}").order()).isEmpty();
    }

    /** 이 파일을 실제로 읽는 시험은 PC 쪽 토막을 만드는 곳에 둔다 — 여기서는 읽히는지와 사례 이름만 고정한다. */
    @Test
    void 보관함_계약은_열두_사례() throws IOException {
        JsonNode cases = contract("outbox.json");

        assertThat(stream(cases).map(c -> c.get("name").asText())).containsExactly(
                "16-2 커밋하고 같은 턴에 새 일, 이어 고침",
                "51 끊김: 커밋하고 같은 턴에 새 일, 이어 고침",
                "52 끊김: 커밋하고 같은 턴에 새 인터뷰",
                "53 끊김: 구현하는 세션 옆에서 인터뷰",
                "54 끊김: 계획한 세션이 실행 세션보다 늦게까지 열림",
                "55 끊김: 먼저 연 세션이 옛 값을 들고 있음",
                "56 끊김: 커밋 전에 브랜치를 만듦",
                "57 끊김: 두 세션이 같은 폴더를 번갈아 고침",
                "59 고치고 올린 뒤 끊긴 채 보고",
                "65 끊긴 사이 자기 일 뒤 남의 계획 실행",
                "K44 첫 수정을 보낸 뒤 끊김: 커밋하고 같은 턴에 새 일, 이어 고침",
                "K45 끊김: 손으로 커밋하고 새 세션이 다음 일");
        assertThat(cases).allSatisfy(c -> {
            assertThat(c.get("events").size()).isPositive();
            assertThat(c.get("expectedItems").size()).isPositive();
        });
    }

    private static String items(int n) {
        List<String> items = new ArrayList<>();
        for (int i = 1; i <= n; i++) items.add("{\"seq\":" + i + ",\"session\":{\"id\":\"S1\"}}");
        return "{\"format\":1,\"items\":[" + String.join(",", items) + "]}";
    }

    private static SnapshotParser.Parsed parse(String body) {
        return SnapshotParser.parse(body.getBytes(StandardCharsets.UTF_8));
    }

    private static OffsetDateTime at(long millis) {
        return Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC);
    }

    private static JsonNode contract(String name) throws IOException {
        return JSON.readTree(Path.of("claude-plugin", "symphony-record", "contract", name).toFile());
    }

    private static Stream<JsonNode> stream(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false);
    }

    private static List<Long> longs(JsonNode array) {
        return stream(array).map(JsonNode::asLong).toList();
    }

    private static List<String> names(JsonNode object) {
        List<String> names = new ArrayList<>();
        object.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static List<String> components(Class<?> record) {
        return Arrays.stream(record.getRecordComponents()).map(RecordComponent::getName).toList();
    }
}
