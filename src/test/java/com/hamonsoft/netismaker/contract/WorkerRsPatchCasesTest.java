package com.hamonsoft.netismaker.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hamonsoft.netismaker.workerdaemon.patch.ClosePatchWorkerProperties;
import com.hamonsoft.netismaker.workerdaemon.patch.PatchBase;
import com.hamonsoft.netismaker.workerdaemon.patch.PatchDelta;
import com.hamonsoft.netismaker.workerdaemon.patch.PatchDiff;
import com.hamonsoft.netismaker.workerdaemon.patch.PatchException;
import com.hamonsoft.netismaker.workerdaemon.patch.PatchInfoDoc;
import com.hamonsoft.netismaker.workerdaemon.patch.PatchTree;
import com.hamonsoft.netismaker.workerdaemon.patch.PatchZipWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 종료 부분 패치(스펙 2026-12-15) 순수 함수 사례 파일(worker-rs/contract/cases/patch-*.json) — Rust 이식이 같은 입력으로 같은 결과를
 * 내는지 보는 기준. 모든 expected는 아래에서 실제 Java 함수를 불러 만든다(손으로 적은 기대값 없음). 입력은 가짜 값뿐.
 * 다시 쓰기: ./gradlew test --tests '*WorkerRsPatchCasesTest' -Dcontract.update=true --no-daemon
 *
 * 파일 모양은 기존 종료 사례와 같다: [{ "name": "함수/사례", "input": {"fn": 함수 이름, ...}, "expected": ... }].
 * 오류는 {"error": 메시지}(PatchException 메시지 그대로). Java에서 private·package-private인 함수는 리플렉션으로 부른다(운영 코드는 안 바꾼다).
 * 정렬하는 문자열은 UTF-16 코드 단위 순(Java String 기본 순서)이다 — Rust str 기본 순서(코드 포인트 순)와 U+E000–FFFF·보조 문자에서 갈린다.
 */
class WorkerRsPatchCasesTest {

    private static final String PKG = "com.hamonsoft.netismaker.workerdaemon.patch.";
    private static final String SHA_A = "0123456789abcdef0123456789abcdef01234567";
    private static final String SHA_B = "89abcdef0123456789abcdef0123456789abcdef";
    private static final String SHA_C = "fedcba9876543210fedcba9876543210fedcba98";
    private static final String SHA_D = "00112233445566778899aabbccddeeff00112233";

    private final WorkerRsContractTest contract = new WorkerRsContractTest();
    private final ObjectMapper api = contract.api;

    @TempDir
    Path tmp;

    // ================= case builder =================

    private final class Cases {
        final ArrayNode arr = api.createArrayNode();
        private final Set<String> names = new HashSet<>();

        Case add(String fn, String name) {
            String full = fn + "/" + name;
            assertThat(names.add(full)).as("중복 사례 이름: " + full).isTrue();
            ObjectNode node = arr.addObject();
            node.put("name", full);
            ObjectNode in = node.putObject("input");
            in.put("fn", fn);
            return new Case(node, in);
        }

        JsonNode expected(String full) {
            for (JsonNode n : arr) if (full.equals(n.get("name").asText())) return n.get("expected");
            throw new AssertionError("no case " + full);
        }
    }

    private final class Case {
        final ObjectNode node;
        final ObjectNode in;

        Case(ObjectNode node, ObjectNode in) {
            this.node = node;
            this.in = in;
        }

        Case str(String k, String v) {
            if (v == null) in.putNull(k);
            else in.put(k, v);
            return this;
        }

        Case num(String k, long v) {
            in.put(k, v);
            return this;
        }

        Case node(String k, JsonNode v) {
            in.set(k, v);
            return this;
        }

        /** 문자열 목록 — null이면 JSON null, 원소 null도 그대로. */
        Case list(String k, List<String> v) {
            in.set(k, v == null ? api.nullNode() : api.valueToTree(v));
            return this;
        }

        void out(JsonNode v) {
            node.set("expected", v);
        }

        void out(String v) {
            if (v == null) node.putNull("expected");
            else node.put("expected", v);
        }
    }

    private void check(String file, Cases cases, int minimum) throws IOException {
        assertThat(cases.arr.size()).as(file + " 사례 수").isGreaterThanOrEqualTo(minimum);
        contract.checkJson("cases/" + file, cases.arr);
    }

    private ObjectNode obj() {
        return api.createObjectNode();
    }

    private ObjectNode error(String message) {
        return obj().put("error", message);
    }

    /** 사람이 읽고 비교할 수 있게 위 사례 설명에 쓰는 줄임 — 7자 sha. */
    private static String s7(String sha) {
        return sha.substring(0, 7);
    }

    // ================= patch-base.json =================

    @Test
    void patchBaseCases() throws Exception {
        Cases c = new Cases();
        // 이름, 병합 커밋, 기록된 기준, 부모들
        Object[][] rows = {
                {"merge-blank-empty", "", SHA_A, List.of(SHA_B, SHA_C)},
                {"merge-blank-spaces", "   ", SHA_A, List.of(SHA_B, SHA_C)},
                {"merge-null", null, SHA_A, List.of(SHA_B, SHA_C)},
                {"parents-empty", SHA_D, SHA_A, List.of()},
                {"parents-empty-without-record", SHA_D, null, List.of()},
                {"recorded-equals-first-parent", SHA_D, SHA_B, List.of(SHA_B, SHA_C)},
                {"recorded-equals-first-parent-single-parent", SHA_D, SHA_B, List.of(SHA_B)},
                {"recorded-differs-from-first-parent", SHA_D, SHA_A, List.of(SHA_B, SHA_C)},
                {"recorded-equals-merge-sha-two-parents", SHA_D, SHA_D, List.of(SHA_B, SHA_C)},
                {"recorded-equals-merge-sha-single-parent", SHA_D, SHA_D, List.of(SHA_B)},
                {"no-record-null-single-parent", SHA_D, null, List.of(SHA_B)},
                {"no-record-null-two-parents", SHA_D, null, List.of(SHA_B, SHA_C)},
                {"no-record-blank-two-parents", SHA_D, "  ", List.of(SHA_B, SHA_C)},
                {"no-record-empty-string-two-parents", SHA_D, "", List.of(SHA_B, SHA_C)},
                {"no-record-three-parents", SHA_D, null, List.of(SHA_B, SHA_C, SHA_A)},
                {"recorded-short-sha-differs", "dddddddd", "abc12", List.of("def", "ghi")},
                {"recorded-seven-chars-not-shortened", "dddddddd", "abcdefg", List.of("1234567", "ghi")},
                {"recorded-eight-chars-cut-to-seven", "dddddddd", "abcdefgh", List.of("12345678", "ghi")},
                {"recorded-empty-parent-first", "dddddddd", "abc", List.of("", "ghi")},
        };
        for (Object[] r : rows) {
            @SuppressWarnings("unchecked") List<String> parents = (List<String>) r[3];
            Case k = c.add("resolve", (String) r[0]).str("mergeSha", (String) r[1]).str("recordedBase", (String) r[2])
                    .list("parents", parents);
            try {
                k.out(PatchBase.resolve((String) r[1], (String) r[2], parents));
            } catch (PatchException e) {
                k.out(error(e.getMessage()));
            }
        }
        check("patch-base.json", c, 19);
        assertThat(c.expected("resolve/recorded-equals-first-parent").asText()).isEqualTo(SHA_B);
        assertThat(c.expected("resolve/recorded-differs-from-first-parent").get("error").asText())
                .isEqualTo("패치 기준 커밋을 확인할 수 없습니다: 병합 직전 기준 브랜치 끝(" + s7(SHA_A) + ")과 병합 커밋의 부모(" + s7(SHA_B)
                        + ")가 다릅니다");
        assertThat(c.expected("resolve/recorded-equals-merge-sha-two-parents").asText()).isEqualTo(SHA_B);
        assertThat(c.expected("resolve/no-record-null-single-parent").get("error").asText())
                .endsWith("병합 직전 기준 브랜치를 기록하지 못했고 병합 커밋이 아닙니다");
        assertThat(c.expected("resolve/recorded-short-sha-differs").get("error").asText())
                .contains("끝(abc12)과 병합 커밋의 부모(def)가");
        assertThat(c.expected("resolve/recorded-eight-chars-cut-to-seven").get("error").asText())
                .contains("끝(abcdefg)과 병합 커밋의 부모(1234567)가");
    }

    // ================= patch-diff.json =================

    @Test
    void patchDiffCases() throws Exception {
        Cases c = new Cases();
        String sixteen = "1".repeat(64);
        // UTF-16 순서와 코드 포인트 순서가 갈리는 키 — "aＡ"(U+FF21) vs "a😀"(U+1F600, 서로게이트 D83D DE00)
        String fullwidth = "a\uFF21";
        String emoji = "a\uD83D\uDE00";
        assertThat(fullwidth.compareTo(emoji)).as("Java(UTF-16) 순서에서는 이모지가 앞").isGreaterThan(0);
        assertThat(fullwidth.codePointAt(1)).isLessThan(emoji.codePointAt(1));   // 코드 포인트 순서는 반대

        diffCase(c, "mixed-added-changed-deleted", "single:war",
                map("WEB-INF/lib/a.jar", "h1", "WEB-INF/lib/gone.jar", "h2", "index.jsp", "h3", "same.txt", "h4"),
                "single:war",
                map("WEB-INF/lib/a.jar", "h1x", "z/new.txt", "h5", "index.jsp", "h3", "same.txt", "h4", "b/new.txt", "h6"));
        diffCase(c, "no-change", "single:jar", map("a", "h1", "b", "h2"), "single:jar", map("b", "h2", "a", "h1"));
        diffCase(c, "both-empty", "single:war", map(), "single:war", map());
        diffCase(c, "everything-added", "single:war", map(), "single:war", map("b", "1", "a", "2"));
        diffCase(c, "everything-deleted", "single:war", map("b", "1", "a", "2"), "single:war", map());
        diffCase(c, "shape-mismatch-war-vs-jar", "single:war", map("a", "1"), "single:jar", map("a", "1"));
        diffCase(c, "shape-mismatch-bundle-members", "bundle:[a.war, b.war]", map("a/x", "1"),
                "bundle:[a.war, c.war]", map("a/x", "1"));
        diffCase(c, "shape-match-bundle", "bundle:[a.war, b.war]", map("a/x", "1", "b/y", "2"),
                "bundle:[a.war, b.war]", map("a/x", "2", "b/y", "2", "b/z", "3"));
        diffCase(c, "hash-compare-is-case-sensitive", "single:war", map("a", "ABC"), "single:war", map("a", "abc"));
        // 결과 목록은 UTF-16 코드 단위 순 — 입력 객체의 순서와 무관하다
        diffCase(c, "utf16-order-added", "single:war", map(), "single:war",
                map(fullwidth, sixteen, emoji, sixteen, "a", sixteen, "a\uE000", sixteen, "a\uD7FF", sixteen));
        diffCase(c, "utf16-order-changed", "single:war",
                map(fullwidth, "1", emoji, "1", "a\uE000", "1"), "single:war",
                map(fullwidth, "2", emoji, "2", "a\uE000", "2"));
        diffCase(c, "utf16-order-deleted", "single:war",
                map(emoji, "1", fullwidth, "1", "a\uE000", "1", "한글", "1", "abc", "1"), "single:war", map());
        diffCase(c, "uppercase-sorts-before-lowercase-and-slash-before-dot", "single:war",
                map(), "single:war", map("a.b", "1", "a/b", "1", "B", "1", "a", "1", "A", "1", "a-b", "1"));

        check("patch-diff.json", c, 12);
        JsonNode mixed = c.expected("diff/mixed-added-changed-deleted");
        assertThat(texts(mixed.get("added"))).containsExactly("b/new.txt", "z/new.txt");
        assertThat(texts(mixed.get("changed"))).containsExactly("WEB-INF/lib/a.jar");
        assertThat(texts(mixed.get("deleted"))).containsExactly("WEB-INF/lib/gone.jar");
        assertThat(c.expected("diff/shape-mismatch-war-vs-jar").get("error").asText()).isEqualTo("패치 전·후 빌드 결과의 구성이 다릅니다");
        // UTF-16 순서: D7FF < D83D(이모지의 앞 서로게이트) < E000 < FF21 — 코드 포인트 순서였다면 이모지가 맨 끝이다
        assertThat(texts(c.expected("diff/utf16-order-added").get("added")))
                .containsExactly("a", "a\uD7FF", emoji, "a\uE000", fullwidth);
        assertThat(texts(c.expected("diff/utf16-order-changed").get("changed"))).containsExactly(emoji, "a\uE000", fullwidth);
    }

    private static List<String> texts(JsonNode arr) {
        List<String> out = new ArrayList<>();
        arr.forEach(n -> out.add(n.asText()));
        return out;
    }

    /** 삽입 순서를 지키는 키·값 쌍(짝수 개 인자). */
    private static List<String[]> map(String... kv) {
        List<String[]> out = new ArrayList<>();
        for (int i = 0; i < kv.length; i += 2) out.add(new String[]{kv[i], kv[i + 1]});
        return out;
    }

    private void diffCase(Cases c, String name, String beforeShape, List<String[]> before, String afterShape, List<String[]> after) {
        Case k = c.add("diff", name).node("before", treeNode(beforeShape, before)).node("after", treeNode(afterShape, after));
        try {
            PatchDelta d = PatchDiff.diff(tree(beforeShape, before), tree(afterShape, after));
            ObjectNode o = obj();
            o.set("added", api.valueToTree(d.added()));
            o.set("changed", api.valueToTree(d.changed()));
            o.set("deleted", api.valueToTree(d.deleted()));
            k.out(o);
        } catch (PatchException e) {
            k.out(error(e.getMessage()));
        }
    }

    private static PatchTree tree(String shape, List<String[]> entries) {
        TreeMap<String, String> hashes = new TreeMap<>();
        for (String[] e : entries) hashes.put(e[0], e[1]);
        return new PatchTree(shape, hashes);
    }

    private ObjectNode treeNode(String shape, List<String[]> entries) {
        ObjectNode o = obj();
        o.put("shape", shape);
        ObjectNode h = o.putObject("hashes");
        for (String[] e : entries) h.put(e[0], e[1]);   // 입력 순서 그대로 — Rust는 스스로 정렬해야 한다
        return o;
    }

    // ================= patch-glob.json =================

    @Test
    void patchGlobCases() throws Exception {
        Cases c = new Cases();
        globCase(c, "double-star-slash-prefix", "**/x", "x", "a/x", "a/b/x", "ax", "a/xx", "/x", "x/", "a/x/y", "", "X");
        globCase(c, "slash-double-star-suffix", "a/**", "a/", "a/b", "a/b/c", "a", "ab/c", "b/a/c", "A/b", "a/b\r", "a/b\n");
        globCase(c, "star-extension", "*.jar", "x.jar", "a/x.jar", ".jar", "x.JAR", "x.jar2", "xjar", "lib.jar");
        globCase(c, "meta-inf-maven", "META-INF/maven/**", "META-INF/maven/a/pom.xml", "META-INF/maven/", "META-INF/maven",
                "META-INF/MANIFEST.MF", "META-INF/mavenx/a", "x/META-INF/maven/a", "meta-inf/maven/a");
        globCase(c, "exact-manifest", "META-INF/MANIFEST.MF", "META-INF/MANIFEST.MF", "META-INF/MANIFESTxMF", "META-INF/manifest.mf",
                "a/META-INF/MANIFEST.MF");
        globCase(c, "regex-specials", "a+b(1).txt", "a+b(1).txt", "aab(1).txt", "a+b1.txt", "a+b(1)xtxt", "ab(1).txt");
        globCase(c, "more-regex-specials", "x[0]{2}^$|?.\\y", "x[0]{2}^$|?.\\y", "x0", "x[0]{2}^$|?.y");
        globCase(c, "question-mark-is-literal", "a?b", "a?b", "axb", "ab");
        globCase(c, "double-star-in-the-middle", "a/**/b", "a/b", "a/x/b", "a/x/y/b", "a/xb", "a/b/c", "ab", "a//b");
        globCase(c, "double-star-without-slash", "a**z", "az", "a/z", "abcz", "a/b/z", "abc");
        globCase(c, "double-star-alone", "**", "", "a", "a/b/c", "a\rb", "a\nb");
        globCase(c, "star-does-not-cross-slash", "*", "", "a", "a/b", "/", ".hidden", "a\rb");
        globCase(c, "star-in-segment", "a/*/c", "a/b/c", "a//c", "a/b/d/c", "a/c", "a/b\r/c");
        globCase(c, "triple-star", "***", "", "a", "a/b");
        globCase(c, "line-terminators-after-double-star", "a/**",
                "a/b\r", "a/b\n", "a/b\r\n", "a/\u0085x", "a/\u2028x", "a/\u2029x", "a/b\u000bc", "a/b\u000cc");
        globCase(c, "line-terminators-in-double-star-slash", "**/x", "a\r/x", "a\n/x", "a\u0085/x", "a\u2028/x", "a/b\rc/x",
                "x", "\r/x");
        globCase(c, "line-terminator-in-name-for-star", "*.jar", "a\r.jar", "a\n.jar", "\r.jar");
        globCase(c, "unicode-and-hangul", "lib/한글/*.jar", "lib/한글/a.jar", "lib/한글/", "lib/한글/a/b.jar", "lib/한/a.jar");
        globCase(c, "case-sensitive", "A/**", "A/b", "a/b");
        globCase(c, "leading-slash-pattern", "/a/**", "/a/b", "a/b");
        globCase(c, "surrogate-pair-literal", "a\uD83D\uDE00/*", "a\uD83D\uDE00/x", "a\uD83D\uDE01/x", "a\uD83D\uDE00/");

        check("patch-glob.json", c, 20);
        // 눈으로 확인한 대표값 — 파일이 통째로 틀려도 이 시험이 알아챈다
        assertThat(matches(c.expected("glob/double-star-slash-prefix"))).containsExactly(
                true, true, true, false, false, true, false, false, false, false);
        assertThat(matches(c.expected("glob/slash-double-star-suffix"))).containsExactly(
                true, true, true, false, false, false, false, false, false);
        assertThat(matches(c.expected("glob/line-terminators-after-double-star"))).as("'.*'는 Java에서 줄 끝 문자를 넘지 않는다")
                .containsExactly(false, false, false, false, false, false, true, true);
        assertThat(matches(c.expected("glob/line-terminator-in-name-for-star"))).as("[^/]*는 줄 끝 문자도 맞는다")
                .containsExactly(true, true, true);
    }

    private static List<Boolean> matches(JsonNode results) {
        List<Boolean> out = new ArrayList<>();
        results.forEach(n -> out.add(n.get("matches").asBoolean()));
        return out;
    }

    private void globCase(Cases c, String name, String glob, String... names) throws Exception {
        Case k = c.add("glob", name).str("pattern", glob).list("names", Arrays.asList(names));
        // PatchScanner.globToRegex(private static) — 생성자는 glob을 strip한 뒤 이 메서드를 부른다
        Pattern p = (Pattern) ReflectionTestUtils.invokeMethod(Class.forName(PKG + "PatchScanner"), "globToRegex", glob);
        ArrayNode results = api.createArrayNode();
        for (String n : names) {
            ObjectNode r = results.addObject();
            r.put("name", n);
            r.put("matches", p.matcher(n).matches());
        }
        k.out(results);
    }

    // ================= patch-ignore.json =================

    @Test
    void patchIgnoreCases() throws Exception {
        Cases c = new Cases();
        List<List<String>> inputs = new ArrayList<>();
        List<String> names = new ArrayList<>();
        names.add("null");
        inputs.add(null);
        names.add("empty-list");
        inputs.add(List.of());
        names.add("only-blank");
        inputs.add(List.of("  "));
        names.add("only-empty-strings");
        inputs.add(List.of("", ""));
        names.add("trimmed-and-empty-dropped");
        inputs.add(List.of(" a/** ", ""));
        names.add("null-element-dropped");
        inputs.add(Arrays.asList(null, "x/**", null));
        names.add("order-and-duplicates-kept");
        inputs.add(List.of("b", "a", "b"));
        names.add("inner-spaces-kept");
        inputs.add(List.of("a b/**", "\tc\t"));
        names.add("default-spelled-out");
        inputs.add(List.of("META-INF/MANIFEST.MF", "META-INF/maven/**"));
        names.add("full-width-space-is-trimmed");   // String.trim()은 U+0020 이하만 — 전각 공백(U+3000)은 남는다
        inputs.add(List.of("\u3000a\u3000"));
        names.add("nbsp-is-not-trimmed");
        inputs.add(List.of("\u00A0a\u00A0"));
        names.add("control-characters-are-trimmed");
        inputs.add(List.of("\u0001a\u001f"));
        for (int i = 0; i < inputs.size(); i++) {
            Case k = c.add("ignore", names.get(i)).list("ignore", inputs.get(i));
            k.out(api.valueToTree(new ClosePatchWorkerProperties(inputs.get(i), null, null).ignore()));
        }
        check("patch-ignore.json", c, 12);
        assertThat(texts(c.expected("ignore/null"))).containsExactly("META-INF/MANIFEST.MF", "META-INF/maven/**");
        assertThat(texts(c.expected("ignore/trimmed-and-empty-dropped"))).containsExactly("a/**");
        assertThat(texts(c.expected("ignore/null-element-dropped"))).containsExactly("x/**");
        assertThat(texts(c.expected("ignore/order-and-duplicates-kept"))).containsExactly("b", "a", "b");
        assertThat(texts(c.expected("ignore/control-characters-are-trimmed"))).containsExactly("a");
        assertThat(texts(c.expected("ignore/nbsp-is-not-trimmed"))).containsExactly("\u00A0a\u00A0");
    }

    // ================= patch-manifest.json =================

    @Test
    void patchManifestCases() throws Exception {
        Cases c = new Cases();
        Class<?> storeClass = Class.forName(PKG + "PatchManifestStore");
        Method key = storeClass.getDeclaredMethod("key", String.class, String.class, String.class, List.class);
        key.setAccessible(true);

        List<String> defaultIgnore = ClosePatchWorkerProperties.DEFAULT_IGNORE;
        Object[][] keyRows = {
                {"basic", "mvn -o -q package", "jdk8-maven", "target/*.war", defaultIgnore},
                {"toolchain-null", "mvn -o -q package", null, "target/*.war", defaultIgnore},
                {"command-null", null, "jdk8-maven", "target/*.war", defaultIgnore},
                {"artifact-null", "mvn -o -q package", "jdk8-maven", null, defaultIgnore},
                {"all-null-ignore-null", null, null, null, null},
                {"all-null-ignore-empty", null, null, null, List.of()},
                {"ignore-empty", "mvn -o -q package", "jdk8-maven", "target/*.war", List.of()},
                {"ignore-single", "mvn -o -q package", "jdk8-maven", "target/*.war", List.of("a/**")},
                {"ignore-comma-joined-equals-two-entries", "mvn -o -q package", "jdk8-maven", "target/*.war", List.of("META-INF/MANIFEST.MF,META-INF/maven/**")},
                {"ignore-order-matters", "mvn -o -q package", "jdk8-maven", "target/*.war", List.of("META-INF/maven/**", "META-INF/MANIFEST.MF")},
                {"literal-null-text-equals-null", "null", "null", "null", List.of()},
                {"empty-strings", "", "", "", List.of()},
                {"hangul", "빌드 명령 -P한글", "jdk8-maven", "대상/*.war", defaultIgnore},
                {"newline-in-command", "a\nb", "t", "x", List.of()},
                {"separator-shift-command-newline-toolchain", "a", "b\nc", "d", List.of()},
                {"separator-shift-command-with-newline", "a\nb", "c", "d", List.of()},
        };
        for (Object[] r : keyRows) {
            @SuppressWarnings("unchecked") List<String> ignore = (List<String>) r[4];
            Case k = c.add("key", (String) r[0]).str("command", (String) r[1]).str("toolchain", (String) r[2])
                    .str("artifact", (String) r[3]).list("ignore", ignore);
            k.out((String) key.invoke(null, r[1], r[2], r[3], ignore));
        }
        assertThat(c.expected("key/literal-null-text-equals-null").asText()).as("null → \"null\" 문자열과 같다")
                .isEqualTo(c.expected("key/all-null-ignore-empty").asText());
        assertThat(c.expected("key/separator-shift-command-newline-toolchain").asText()).as("구분자 \\n 때문에 칸 경계가 밀려도 같다(Java 동작 그대로)")
                .isEqualTo(c.expected("key/separator-shift-command-with-newline").asText());
        assertThat(c.expected("key/all-null-ignore-null").asText()).isEqualTo(c.expected("key/all-null-ignore-empty").asText());
        assertThat(c.expected("key/toolchain-null").asText()).isNotEqualTo(c.expected("key/basic").asText());
        assertThat(c.expected("key/ignore-comma-joined-equals-two-entries").asText()).isEqualTo(c.expected("key/basic").asText());

        // 저장 파일 이름 — <repoKey의 '/'→'+'>/<commit>-<key 앞 16>.json (key가 16자 이하면 통째로)
        String longKey = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        Object[][] fileRows = {
                {"github-style-repo-key", "acme/widgets", SHA_A, longKey},
                {"gitlab-style-repo-key", "_gitlab/group+sub/widgets", SHA_A, longKey},
                {"deep-repo-key", "a/b/c/d", SHA_B, longKey},
                {"key-exactly-16", "acme/widgets", SHA_A, "0123456789abcdef"},
                {"key-17-cut-to-16", "acme/widgets", SHA_A, "0123456789abcdefX"},
                {"key-shorter-than-16", "acme/widgets", SHA_A, "abc"},
                {"key-empty", "acme/widgets", SHA_A, ""},
                {"repo-key-without-slash", "widgets", SHA_A, longKey},
                {"repo-key-with-hangul", "고객/위젯", SHA_A, longKey},
        };
        Constructor<?> ctor = storeClass.getDeclaredConstructor(Path.class, int.class);
        ctor.setAccessible(true);
        Path dir = tmp.resolve("patch-manifests");
        Object store = ctor.newInstance(dir, 20);
        Method file = storeClass.getDeclaredMethod("file", String.class, String.class, String.class);
        file.setAccessible(true);
        for (Object[] r : fileRows) {
            Case k = c.add("file", (String) r[0]).str("repoKey", (String) r[1]).str("commit", (String) r[2]).str("key", (String) r[3]);
            Path p = (Path) file.invoke(store, r[1], r[2], r[3]);
            k.out(dir.relativize(p).toString().replace('\\', '/'));
        }
        assertThat(c.expected("file/github-style-repo-key").asText()).isEqualTo("acme+widgets/" + SHA_A + "-0123456789abcdef.json");
        assertThat(c.expected("file/key-17-cut-to-16").asText()).isEqualTo("acme+widgets/" + SHA_A + "-0123456789abcdef.json");
        assertThat(c.expected("file/key-shorter-than-16").asText()).isEqualTo("acme+widgets/" + SHA_A + "-abc.json");

        // 저장·읽기 — 저장 JSON의 모양과, 읽지 않거나 저장하지 않는 입력
        Method save = storeClass.getDeclaredMethod("save", String.class, String.class, String.class, PatchTree.class);
        Method load = storeClass.getDeclaredMethod("load", String.class, String.class, String.class);
        save.setAccessible(true);
        load.setAccessible(true);
        PatchTree sample = tree("bundle:[a.war, b.war]", map("b/y.txt", "h2", "a/x.jar", "h1", "a\uD83D\uDE00", "h3", "a\uFF21", "h4"));
        Path saveDir = tmp.resolve("save-cases");
        Object saveStore = ctor.newInstance(saveDir, 20);

        Case round = c.add("saveLoad", "roundtrip").str("repoKey", "acme/widgets").str("commit", SHA_A)
                .str("key", longKey).node("tree", treeNode(sample.shape(), map("b/y.txt", "h2", "a/x.jar", "h1", "a\uD83D\uDE00", "h3", "a\uFF21", "h4")));
        save.invoke(saveStore, "acme/widgets", SHA_A, longKey, sample);
        Path written = saveDir.resolve("acme+widgets").resolve(SHA_A + "-0123456789abcdef.json");
        assertThat(written).isRegularFile();
        JsonNode storedJson = api.readTree(Files.readString(written, StandardCharsets.UTF_8));
        Optional<?> loaded = (Optional<?>) load.invoke(saveStore, "acme/widgets", SHA_A, longKey);
        assertThat(loaded).isPresent();
        PatchTree back = (PatchTree) loaded.get();
        assertThat(back.shape()).isEqualTo(sample.shape());
        assertThat(back.hashes()).isEqualTo(sample.hashes());
        ObjectNode ro = obj();
        ro.put("file", saveDir.relativize(written).toString().replace('\\', '/'));
        ro.set("storedJson", storedJson);
        ro.set("loaded", treeNode(back.shape(), new ArrayList<>(back.hashes().entrySet().stream()
                .map(e -> new String[]{e.getKey(), e.getValue()}).toList())));
        round.out(ro);

        for (String[] bad : new String[][]{
                {"uppercase-commit", SHA_A.toUpperCase(java.util.Locale.ROOT)},
                {"short-commit", SHA_A.substring(0, 39)},
                {"long-commit", SHA_A + "0"},
                {"non-hex-commit", "g".repeat(40)},
                {"empty-commit", ""},
        }) {
            Case k = c.add("saveLoad", "invalid-" + bad[0]).str("repoKey", "acme/widgets").str("commit", bad[1])
                    .str("key", longKey).node("tree", treeNode(sample.shape(), map("a", "h1")));
            // 대소문자를 가리지 않는 파일 시스템(Windows)에서 앞 사례의 파일과 겹치지 않게 사례마다 새 폴더를 쓴다
            Path badDir = tmp.resolve("invalid-" + bad[0]);
            Object badStore = ctor.newInstance(badDir, 20);
            save.invoke(badStore, "acme/widgets", bad[1], longKey, sample);
            boolean fileWritten = Files.exists(badDir);
            Optional<?> l = (Optional<?>) load.invoke(badStore, "acme/widgets", bad[1], longKey);
            ObjectNode o = obj();
            o.put("fileWritten", fileWritten);
            o.put("loaded", l.isPresent());
            k.out(o);
            assertThat(fileWritten).as(bad[0]).isFalse();
            assertThat(l).as(bad[0]).isEmpty();
        }

        // 읽기 쪽 — 없는 파일, 깨진 JSON, 칸이 빠진 JSON은 모두 "없음"
        Path rdir = saveDir.resolve("acme+widgets");
        String[][] unreadable = {
                {"missing-file", null},
                {"corrupt-json", "{not json"},
                {"empty-file", ""},
                {"missing-shape", "{\"hashes\":{\"a\":\"h\"}}"},
                {"missing-hashes", "{\"shape\":\"single:war\"}"},
                {"null-shape", "{\"shape\":null,\"hashes\":{}}"},
                {"json-array", "[]"},
                {"unknown-field", "{\"shape\":\"single:war\",\"hashes\":{},\"extra\":1}"},
        };
        for (String[] u : unreadable) {
            Case k = c.add("saveLoad", "load-" + u[0]).str("repoKey", "acme/widgets").str("commit", SHA_C).str("key", longKey)
                    .str("fileContent", u[1]);
            Files.createDirectories(rdir);
            Path f = rdir.resolve(SHA_C + "-0123456789abcdef.json");
            Files.deleteIfExists(f);
            if (u[1] != null) Files.writeString(f, u[1], StandardCharsets.UTF_8);
            Optional<?> l = (Optional<?>) load.invoke(saveStore, "acme/widgets", SHA_C, longKey);
            k.out(obj().put("loaded", l.isPresent()));
            assertThat(l).as(u[0]).isEmpty();
        }
        // 읽을 수 있는 최소 JSON — hashes가 비어도 된다(모르는 칸은 위 unknown-field 사례처럼 읽기 실패)
        Case minimal = c.add("saveLoad", "load-minimal-valid-json").str("repoKey", "acme/widgets").str("commit", SHA_C)
                .str("key", longKey).str("fileContent", "{\"shape\":\"single:war\",\"hashes\":{}}");
        Files.writeString(rdir.resolve(SHA_C + "-0123456789abcdef.json"), "{\"shape\":\"single:war\",\"hashes\":{}}",
                StandardCharsets.UTF_8);
        Optional<?> lm = (Optional<?>) load.invoke(saveStore, "acme/widgets", SHA_C, longKey);
        assertThat(lm).isPresent();
        minimal.out(obj().put("loaded", true));
        // 키 계산·파일 이름은 null 입력을 받지 않는다 — save/load에 repoKey·key가 null이면 읽지도 저장하지도 않는다
        Case nullKey = c.add("saveLoad", "null-repo-key-or-key-is-ignored").str("repoKey", null).str("commit", SHA_A).str("key", null);
        save.invoke(saveStore, null, SHA_A, longKey, sample);
        save.invoke(saveStore, "acme/widgets", SHA_A, null, sample);
        assertThat(((Optional<?>) load.invoke(saveStore, null, SHA_A, longKey))).isEmpty();
        assertThat(((Optional<?>) load.invoke(saveStore, "acme/widgets", SHA_A, null))).isEmpty();
        nullKey.out(obj().put("loaded", false).put("fileWritten", false));

        check("patch-manifest.json", c, 30);
        assertThat(c.expected("saveLoad/roundtrip").get("storedJson").has("shape")).isTrue();
        assertThat(c.expected("saveLoad/roundtrip").get("storedJson").has("hashes")).isTrue();
        assertThat(c.expected("saveLoad/roundtrip").get("storedJson").size()).isEqualTo(2);
    }

    /**
     * Java가 PatchManifestStore.save로 실제로 쓴 파일 그대로(worker-rs/contract/patch-manifest-java.json) — Rust load가 읽어야 한다.
     * 경로에 U+FF21(BMP 끝쪽)과 보조 문자(U+1F600)를 넣어 UTF-16 순서(보조 문자가 먼저)도 함께 본다.
     */
    @Test
    void patchManifestJavaFile() throws Exception {
        Class<?> storeClass = Class.forName(PKG + "PatchManifestStore");
        Constructor<?> ctor = storeClass.getDeclaredConstructor(Path.class, int.class);
        ctor.setAccessible(true);
        Method save = storeClass.getDeclaredMethod("save", String.class, String.class, String.class, PatchTree.class);
        save.setAccessible(true);
        Path dir = tmp.resolve("java-manifest");
        Object store = ctor.newInstance(dir, 20);
        String longKey = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        PatchTree sample = tree("bundle:[a.war, b.war]", map("b/y.txt", "h2", "a/x.jar", "h1", "a\uD83D\uDE00", "h3",
                "a\uFF21", "h4", "한글/파일.txt", "h5"));
        save.invoke(store, "acme/widgets", SHA_A, longKey, sample);
        Path written = dir.resolve("acme+widgets").resolve(SHA_A + "-0123456789abcdef.json");
        String text = new String(Files.readAllBytes(written), StandardCharsets.UTF_8);
        assertThat(text).startsWith("{\"shape\":\"bundle:[a.war, b.war]\",\"hashes\":{\"a/x.jar\":\"h1\",");
        contract.checkText("patch-manifest-java.json", text);
    }

    // ================= patch-info.json =================

    @Test
    void patchInfoCases() throws Exception {
        Cases c = new Cases();
        LocalDateTime base = LocalDateTime.of(2026, 12, 15, 9, 30, 0);
        long epoch = base.toEpochSecond(ZoneOffset.ofHours(9));

        // 만든 시각 세 가지 — 소수 초 0 / 끝이 0(.120) / 9자리, 그리고 한 자리 소수 초(.5)
        Object[][] times = {
                {"fraction-zero", 0},
                {"fraction-trailing-zero", 120_000_000},
                {"fraction-nine-digits", 123_456_789},
                {"fraction-one-digit", 500_000_000},
                {"fraction-one-nano", 1},
        };
        PatchDelta full = new PatchDelta(List.of("WEB-INF/classes/new.class", "z/added.txt"),
                List.of("WEB-INF/lib/a.jar", "index.jsp"), List.of("WEB-INF/lib/gone.jar"));
        for (Object[] t : times) {
            infoCase(c, "full-" + t[0], 9000001L, "위젯 목록 검색 추가", "widgets", SHA_A, SHA_B, epoch, (int) t[1],
                    "mvn -o -q package", full, List.of("M\tsrc/Main.java", "A\tsrc/New.java", "D\tsrc/Old.java"));
        }
        infoCase(c, "empty-sections-and-null-source-changes", 7L, "Hangul 제목", "alias", SHA_A, SHA_B, epoch, 0,
                "mvn -P dev package", new PatchDelta(List.of(), List.of(), List.of()), null);
        infoCase(c, "empty-sections-and-empty-source-changes", 7L, "t", "alias", SHA_A, SHA_B, epoch, 0,
                "c", new PatchDelta(List.of(), List.of(), List.of()), List.of());
        infoCase(c, "only-deleted", 8L, "삭제만", "alias", SHA_A, SHA_B, epoch, 0, "c",
                new PatchDelta(List.of(), List.of(), List.of("a.txt", "b.txt")), List.of());
        infoCase(c, "only-added-with-hangul-paths", 9L, "추가만", "widgets", SHA_C, SHA_D, epoch, 0, "c",
                new PatchDelta(List.of("WEB-INF/classes/한글.class"), List.of(), List.of()), List.of("A\tsrc/한글.java"));
        infoCase(c, "title-with-special-characters", 10L, "제목 ‘따옴표’ & <태그> \"쌍따옴표\"", "widgets", SHA_A, SHA_B, epoch, 0,
                "echo \"hi\" && make", full, List.of());
        infoCase(c, "source-change-lines-kept-as-given", 11L, "t", "r", SHA_A, SHA_B, epoch, 0, "c", full,
                List.of("R100\told.txt\tnew.txt", "  leading space", ""));

        // deletedText
        Object[][] deleted = {
                {"empty", List.of()},
                {"one", List.of("a/b.txt")},
                {"several-in-given-order", List.of("b.txt", "a.txt", "한글/파일.txt")},
        };
        for (Object[] d : deleted) {
            @SuppressWarnings("unchecked") List<String> list = (List<String>) d[1];
            Case k = c.add("deletedText", (String) d[0]).list("deleted", list);
            k.out((String) ReflectionTestUtils.invokeMethod(PatchZipWriter.class, "deletedText", list));
        }
        check("patch-info.json", c, 14);

        assertThat(c.expected("deletedText/empty").asText()).isEqualTo("(없음)\n");
        assertThat(c.expected("deletedText/several-in-given-order").asText()).isEqualTo("b.txt\na.txt\n한글/파일.txt\n");
        String zero = c.expected("infoText/full-fraction-zero").asText();
        assertThat(zero).contains("만든 시각: 2026-12-15T09:30:00+09:00\n");
        assertThat(c.expected("infoText/full-fraction-trailing-zero").asText()).contains("만든 시각: 2026-12-15T09:30:00.12+09:00\n");
        assertThat(c.expected("infoText/full-fraction-nine-digits").asText()).contains("만든 시각: 2026-12-15T09:30:00.123456789+09:00\n");
        assertThat(zero).startsWith("작업: #9000001 위젯 목록 검색 추가\n레포: widgets\n패치 전 커밋: " + SHA_A + "\n패치 후 커밋: " + SHA_B + "\n");
        assertThat(zero).contains("추가 2 · 변경 2 · 삭제 1\n[추가]\nWEB-INF/classes/new.class\nz/added.txt\n[변경]\n");
        assertThat(c.expected("infoText/empty-sections-and-null-source-changes").asText())
                .endsWith("추가 0 · 변경 0 · 삭제 0\n[추가]\n(없음)\n[변경]\n(없음)\n[삭제]\n(없음)\n[소스 변경(참고)]\n(없음)\n");
    }

    private void infoCase(Cases c, String name, long taskId, String title, String alias, String before, String after,
                          long epochSecond, int nano, String command, PatchDelta delta, List<String> sourceChanges) {
        infoCaseWith(c, name, taskId, title, alias, before, after, epochSecond, nano, ZoneOffset.ofHours(9), command, delta, sourceChanges);
    }

    private void infoCaseWith(Cases c, String name, long taskId, String title, String alias, String before, String after,
                              long epochSecond, int nano, ZoneOffset offset, String command, PatchDelta delta,
                              List<String> sourceChanges) {
        ObjectNode createdAt = obj();
        createdAt.put("epochSecond", epochSecond);
        createdAt.put("nano", nano);
        createdAt.put("offset", offset.getId().equals("Z") ? "+00:00" : offset.getId());
        ObjectNode deltaNode = obj();
        deltaNode.set("added", api.valueToTree(delta.added()));
        deltaNode.set("changed", api.valueToTree(delta.changed()));
        deltaNode.set("deleted", api.valueToTree(delta.deleted()));
        Case k = c.add("infoText", name).num("taskId", taskId).str("title", title).str("repoAlias", alias)
                .str("beforeSha", before).str("afterSha", after).node("createdAt", createdAt).str("command", command)
                .node("delta", deltaNode).list("sourceChanges", sourceChanges);
        OffsetDateTime t = OffsetDateTime.ofInstant(Instant.ofEpochSecond(epochSecond, nano), offset);
        k.out(PatchZipWriter.infoText(new PatchInfoDoc(taskId, title, alias, before, after, t, command, delta, sourceChanges)));
    }
}
