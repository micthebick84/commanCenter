package com.hamonsoft.netismaker.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 질문 턴 surface 상한 가드 (스펙 2026-12-03 §6) — 크기·개수·깊이·선택지·모양만 본다. 의미는 보지 않는다.
 * 거절 시험은 전부 결과가 null이라, 각각 "상한 바로 안쪽은 통과"하는 짝을 두어 엉뚱한 이유(없는 id 등)로 거절된 것이 아님을 보인다.
 */
class TurnSurfaceGuardTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 러너가 만드는 §5.4 모양의 실제 메시지(단일 선택 + 서술 + 추가 입력칸 + 보내기 버튼). */
    private static final String GOLDEN = """
            {
              "version": "1.0",
              "createSurface": {
                "surfaceId": "form",
                "catalogId": "https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json",
                "components": [
                  { "id": "root", "component": "Column", "children": ["q1", "q2", "extra", "submit"] },
                  { "id": "q1", "component": "ChoicePicker", "label": "1. 인증 방식은?", "variant": "mutuallyExclusive", "options": [{ "label": "세션", "value": "1" }, { "label": "JWT", "value": "2" }], "value": { "@path": "/q1" } },
                  { "id": "q2", "component": "TextField", "label": "2. 그 밖에 알아야 할 점", "variant": "longText", "value": { "@path": "/q2" } },
                  { "id": "extra", "component": "TextField", "label": "추가로 알려줄 것 (선택)", "variant": "longText", "value": { "@path": "/extra" } },
                  { "id": "submit", "component": "Button", "child": "submit-label", "variant": "primary", "action": { "event": { "name": "submit", "context": { "q1": { "@path": "/q1" }, "q2": { "@path": "/q2" }, "extra": { "@path": "/extra" } } } } },
                  { "id": "submit-label", "component": "Text", "text": "답변 보내기" }
                ],
                "dataModel": { "q1": [], "q2": "", "extra": "" }
              }
            }
            """;

    // ── 만드는 도우미 ────────────────────────────────────────────────

    private static Map<String, Object> comp(String id, String type, Object... keyValues) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("id", id);
        c.put("component", type);
        for (int i = 0; i < keyValues.length; i += 2) c.put((String) keyValues[i], keyValues[i + 1]);
        return c;
    }

    private static Map<String, Object> surface(List<?> components) {
        Map<String, Object> create = new LinkedHashMap<>();
        create.put("surfaceId", "form");
        create.put("components", components);
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("version", "1.0");
        msg.put("createSurface", create);
        return msg;
    }

    /** root가 Column이고 Text n개를 자식으로 가진다 — 컴포넌트 n+1개, 깊이 1. */
    private static Map<String, Object> flat(int textCount) {
        List<String> ids = new ArrayList<>();
        List<Object> components = new ArrayList<>();
        components.add(null); // root 자리 — 아래에서 채운다
        for (int i = 1; i <= textCount; i++) {
            ids.add("t" + i);
            components.add(comp("t" + i, "Text", "text", "문장 " + i));
        }
        components.set(0, comp("root", "Column", "children", ids));
        return surface(components);
    }

    /** root→n1→…→n{edges-1} 사슬(edges = root에서 가장 깊은 것까지의 간선 수). 번갈아 children 배열과 child 단건을 쓴다. */
    private static Map<String, Object> chain(int edges) {
        List<Object> components = new ArrayList<>();
        for (int i = 0; i <= edges; i++) {
            String id = i == 0 ? "root" : "n" + i;
            String next = "n" + (i + 1);
            if (i == edges) components.add(comp(id, "Text", "text", "끝"));
            else if (i % 2 == 0) components.add(comp(id, "Column", "children", List.of(next)));
            else components.add(comp(id, "Button", "child", next));
        }
        return surface(components);
    }

    private static Map<String, Object> choicePickerWith(int options) {
        List<Object> opts = new ArrayList<>();
        for (int i = 1; i <= options; i++) opts.add(Map.of("label", "선택지 " + i, "value", String.valueOf(i)));
        return surface(List.of(
                comp("root", "Column", "children", List.of("q1")),
                comp("q1", "ChoicePicker", "label", "1. 질문", "options", opts)));
    }

    private static Map<String, Object> koreanLabel(int chars) {
        return surface(List.of(
                comp("root", "Column", "children", List.of("q1")),
                comp("q1", "TextField", "label", "가".repeat(chars))));
    }

    // ── 시험 ────────────────────────────────────────────────────────

    @Test
    void passes_a_valid_surface_unchanged() throws Exception {
        Map<String, Object> golden = JSON.readValue(GOLDEN, new TypeReference<>() {});

        assertThat(TurnSurfaceGuard.sanitize(golden)).isSameAs(golden);
    }

    @Test
    void null_in_null_out() {
        assertThat(TurnSurfaceGuard.sanitize(null)).isNull();
    }

    @Test
    void rejects_over_16kb_utf8() throws Exception {
        // 글자 수는 둘 다 16,384 미만이지만 한글은 글자당 3바이트다 — 바이트로 재는지 가른다.
        Map<String, Object> under = koreanLabel(5_000);
        Map<String, Object> over = koreanLabel(6_000);
        assertThat(JSON.writeValueAsBytes(under).length).isLessThan(16 * 1024);
        assertThat(JSON.writeValueAsString(over).length()).isLessThan(16 * 1024);
        assertThat(JSON.writeValueAsString(over).getBytes(StandardCharsets.UTF_8).length).isGreaterThan(16 * 1024);

        assertThat(TurnSurfaceGuard.sanitize(under)).isSameAs(under);
        assertThat(TurnSurfaceGuard.sanitize(over)).isNull();
    }

    @Test
    void rejects_41_components() {
        Map<String, Object> forty = flat(39);     // root 포함 40
        Map<String, Object> fortyOne = flat(40);  // root 포함 41

        assertThat(TurnSurfaceGuard.sanitize(forty)).isSameAs(forty);
        assertThat(TurnSurfaceGuard.sanitize(fortyOne)).isNull();
    }

    @Test
    void rejects_depth_5() {
        Map<String, Object> four = chain(4);   // root→a→b→c→d
        Map<String, Object> five = chain(5);   // root→a→b→c→d→e

        assertThat(TurnSurfaceGuard.sanitize(four)).isSameAs(four);
        assertThat(TurnSurfaceGuard.sanitize(five)).isNull();
    }

    @Test
    void rejects_13_options_in_one_choice_picker() {
        Map<String, Object> twelve = choicePickerWith(12);
        Map<String, Object> thirteen = choicePickerWith(13);

        assertThat(TurnSurfaceGuard.sanitize(twelve)).isSameAs(twelve);
        assertThat(TurnSurfaceGuard.sanitize(thirteen)).isNull();
    }

    @Test
    void options_are_counted_per_choice_picker_not_across_the_form() {
        List<Object> components = List.of(
                comp("root", "Column", "children", List.of("a", "b")),
                comp("a", "ChoicePicker", "options", choicePickerOptions(8)),
                comp("b", "ChoicePicker", "options", choicePickerOptions(8)));
        Map<String, Object> s = surface(components);

        assertThat(TurnSurfaceGuard.sanitize(s)).isSameAs(s);
    }

    private static List<Object> choicePickerOptions(int n) {
        List<Object> opts = new ArrayList<>();
        for (int i = 1; i <= n; i++) opts.add(Map.of("label", "선택지 " + i, "value", String.valueOf(i)));
        return opts;
    }

    @Test
    void rejects_cycle_and_missing_createSurface_components() {
        // 같은 뼈대에서 한 군데만 망가뜨린다 — 뼈대 자체는 통과함을 먼저 보인다
        Map<String, Object> ok = surface(List.of(
                comp("root", "Column", "children", List.of("a")),
                comp("a", "Text", "text", "문장")));
        assertThat(TurnSurfaceGuard.sanitize(ok)).isSameAs(ok);

        // children 순환 root→a→root
        assertThat(TurnSurfaceGuard.sanitize(surface(List.of(
                comp("root", "Column", "children", List.of("a")),
                comp("a", "Column", "children", List.of("root")))))).isNull();
        // 자기 자신을 가리키는 child
        assertThat(TurnSurfaceGuard.sanitize(surface(List.of(
                comp("root", "Column", "children", List.of("a")),
                comp("a", "Button", "child", "a"))))).isNull();
        // root에서 닿지 않는 곳의 순환도 거절한다
        assertThat(TurnSurfaceGuard.sanitize(surface(List.of(
                comp("root", "Column", "children", List.of("a")),
                comp("a", "Text", "text", "문장"),
                comp("x", "Column", "children", List.of("y")),
                comp("y", "Column", "children", List.of("x")))))).isNull();

        // createSurface 없음
        Map<String, Object> noCreate = new LinkedHashMap<>();
        noCreate.put("version", "1.0");
        assertThat(TurnSurfaceGuard.sanitize(noCreate)).isNull();
        assertThat(TurnSurfaceGuard.sanitize(Map.of())).isNull();
        // createSurface가 객체가 아님
        assertThat(TurnSurfaceGuard.sanitize(Map.of("createSurface", "form"))).isNull();

        // components가 배열이 아님 (없음 / 문자열 / 객체)
        assertThat(TurnSurfaceGuard.sanitize(Map.of("createSurface", Map.of("surfaceId", "form")))).isNull();
        assertThat(TurnSurfaceGuard.sanitize(Map.of("createSurface", Map.of("components", "root")))).isNull();
        assertThat(TurnSurfaceGuard.sanitize(Map.of("createSurface", Map.of("components", Map.of("id", "root"))))).isNull();
    }

    @Test
    void rejects_dangling_ids() {
        assertThat(TurnSurfaceGuard.sanitize(surface(List.of(
                comp("root", "Column", "children", List.of("a", "ghost")),
                comp("a", "Text", "text", "문장"))))).isNull();
        assertThat(TurnSurfaceGuard.sanitize(surface(List.of(
                comp("root", "Button", "child", "ghost"))))).isNull();
    }

    @Test
    void rejects_surfaces_it_cannot_walk() {
        // root 없음 — 깊이를 잴 수 없다
        assertThat(TurnSurfaceGuard.sanitize(surface(List.of(comp("a", "Text", "text", "문장"))))).isNull();
        // 빈 components
        assertThat(TurnSurfaceGuard.sanitize(surface(List.of()))).isNull();
        // id 중복 — 어느 쪽을 따라가야 할지 정해지지 않는다
        assertThat(TurnSurfaceGuard.sanitize(surface(List.of(
                comp("root", "Column", "children", List.of("a")),
                comp("a", "Text", "text", "하나"),
                comp("a", "Text", "text", "둘"))))).isNull();
        // 컴포넌트가 객체가 아님 / id가 문자열이 아님
        assertThat(TurnSurfaceGuard.sanitize(surface(List.of("root")))).isNull();
        Map<String, Object> numericId = new LinkedHashMap<>();
        numericId.put("id", 7);
        numericId.put("component", "Column");
        assertThat(TurnSurfaceGuard.sanitize(surface(List.of(numericId)))).isNull();
        // children이 배열이 아님(템플릿 자식 객체) / 원소가 id 문자열이 아님 / child가 문자열이 아님
        assertThat(TurnSurfaceGuard.sanitize(surface(List.of(
                comp("root", "Column", "children", Map.of("componentId", "a", "path", "/items")))))).isNull();
        assertThat(TurnSurfaceGuard.sanitize(surface(List.of(
                comp("root", "Column", "children", List.of(1)))))).isNull();
        assertThat(TurnSurfaceGuard.sanitize(surface(List.of(
                comp("root", "Button", "child", 3))))).isNull();
    }

    @Test
    void a_shared_child_is_not_a_cycle() {
        Map<String, Object> diamond = surface(List.of(
                comp("root", "Column", "children", List.of("a", "b")),
                comp("a", "Column", "children", List.of("c")),
                comp("b", "Column", "children", List.of("c")),
                comp("c", "Text", "text", "공용")));

        assertThat(TurnSurfaceGuard.sanitize(diamond)).isSameAs(diamond);
    }

    @Test
    void never_throws_on_values_json_cannot_write() {
        Map<String, Object> odd = new LinkedHashMap<>(flat(2));
        odd.put("extra", new Object());   // 직렬화할 수 없는 값 — 예외가 아니라 null이어야 한다

        assertThat(TurnSurfaceGuard.sanitize(odd)).isNull();
    }

    @Test
    void does_not_check_meaning() {
        // 모르는 부품·이상한 속성이어도 상한 안이고 모양이 맞으면 그대로 통과한다 — 의미는 렌더러가 최종 방어선
        Map<String, Object> s = surface(List.of(
                comp("root", "Column", "children", List.of("img")),
                comp("img", "Image", "url", "https://example.com/x.png")));

        assertThat(TurnSurfaceGuard.sanitize(s)).isSameAs(s);
    }
}
