package com.hamonsoft.netismaker.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hamonsoft.netismaker.dto.ArtifactInfo;
import com.hamonsoft.netismaker.dto.CloseArtifactSpec;
import com.hamonsoft.netismaker.dto.CloseContext;
import com.hamonsoft.netismaker.dto.WorkerResultRequest;
import com.hamonsoft.netismaker.dto.WorkerTaskResponse;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.git.GitRemotes;
import com.hamonsoft.netismaker.util.SecretMasks;
import com.hamonsoft.netismaker.workerdaemon.ArtifactProperties;
import com.hamonsoft.netismaker.workerdaemon.ClaudeExecAdapter;
import com.hamonsoft.netismaker.workerdaemon.CloseNoteFolderResolver;
import com.hamonsoft.netismaker.workerdaemon.CloseNoteWriter;
import com.hamonsoft.netismaker.workerdaemon.CloseProperties;
import com.hamonsoft.netismaker.workerdaemon.ProcessRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 종료(CLOSE) 순수 함수 사례 파일(worker-rs/contract/cases/close-*.json·artifact-pick.json·bare-token-mask.json) —
 * Rust 이식이 같은 입력으로 같은 결과를 내는지 보는 기준. 모든 expected는 아래에서 실제 Java 함수를 불러 만든다(손으로 적은 기대값 없음).
 * 입력은 가짜 값뿐. 다시 쓰기: ./gradlew test --tests '*WorkerRsCloseCasesTest' -Dcontract.update=true --no-daemon
 *
 * 파일 모양은 배포 사례와 같다: [{ "name": "함수/사례", "input": {"fn": 함수 이름, ...}, "expected": ... }].
 * 규칙:
 *  - 작업은 claim 본문 그대로("task": claim-close.json과 같은 모양)로 싣는다.
 *  - claim 안의 금액(costUsd)은 소수 자릿수를 지킨 JSON 숫자다(0.4200은 0.4200, 2는 2 — exact BigDecimal 노드).
 *    claim 밖 입력·출력의 금액(sum·usageOf·claude 사용량)은 소수 자릿수까지 보이도록 문자열(BigDecimal.toPlainString)로 적는다.
 *  - 긴 문자열 입력은 {"repeat": [{"text","times"}, ...]}(조각을 차례로 이어 붙임). 아주 긴 결과는
 *    {"lengthUtf16","firstUtf16Max30","lastUtf16Max30","sha256Utf8"}로 줄여 적는다: 길이는 UTF-16 단위, 앞·뒤는 최대 30 UTF-16 단위이고
 *    서로게이트 쌍이 경계에 걸리면 그 반쪽을 버린다(쌍을 쪼개지 않는다), 해시는 전체 문자열 UTF-8의 SHA-256 소문자 hex.
 *  - 볼트 안 파일 목록("files")은 [경로, 내용] 쌍 배열이고 경로를 UTF-16 문자열 순서로 정렬한 것이다.
 *  - 오류는 {"error": 메시지[, "exception": 예외 클래스 단순 이름]}.
 *  - 볼트·이미지 안 파일 시스템은 임시 폴더에 입력대로 만든 것이고, 경로는 볼트 기준 상대 경로('/' 구분)로만 적는다.
 *  - 시험은 어느 OS에서나 같은 결과여야 하므로 OS마다 달라지는 입력(역슬래시 폴더, 대소문자만 다른 폴더)은 쓰지 않는다.
 */
class WorkerRsCloseCasesTest {

    private static final String FAKE_SHA = "0123456789abcdef0123456789abcdef01234567";
    private static final String FAKE_MERGE_SHA = "89abcdef0123456789abcdef0123456789abcdef";
    private static final long TASK_ID = 9000001L;
    /** 배포 이미지 이름 — DeployService.imageName(작업 번호, head sha 앞 7자). */
    private static final String IMAGE = "netis-task-9000001:0123456";
    private static final LocalDate DATE = LocalDate.of(2026, 12, 1);
    private static final String WD = "com.hamonsoft.netismaker.workerdaemon.";

    private final WorkerRsContractTest contract = new WorkerRsContractTest();
    private final ObjectMapper api = contract.api;
    /** claim 트리용 — BigDecimal의 소수 자릿수(0.4200)를 지킨다(기본 노드 팩토리는 뒤의 0을 지운다). */
    private final ObjectMapper exact = api.copy().setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));

    @TempDir
    Path tmp;

    private final AtomicInteger dirSeq = new AtomicInteger();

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

        Case num(long v, String k) {
            in.put(k, v);
            return this;
        }

        Case node(String k, JsonNode v) {
            in.set(k, v);
            return this;
        }

        Case list(String k, List<String> v) {
            in.set(k, api.valueToTree(v));
            return this;
        }

        /** 긴 문자열 입력 - 조각 [text, times]들을 이어 붙인 값. */
        Case repeat(String k, Object... textTimes) {
            ObjectNode o = api.createObjectNode();
            ArrayNode a = o.putArray("repeat");
            for (int i = 0; i < textTimes.length; i += 2) {
                a.addObject().put("text", (String) textTimes[i]).put("times", ((Number) textTimes[i + 1]).intValue());
            }
            in.set(k, o);
            return this;
        }

        void out(JsonNode v) {
            node.set("expected", v);
        }

        void out(String v) {
            if (v == null) node.putNull("expected");
            else node.put("expected", v);
        }

        void out(boolean v) {
            node.put("expected", v);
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

    private ObjectNode error(Throwable e) {
        ObjectNode o = obj();
        o.put("error", e.getMessage());
        o.put("exception", e.getClass().getSimpleName());
        return o;
    }

    private static String expand(Object... textTimes) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < textTimes.length; i += 2) sb.append(((String) textTimes[i]).repeat(((Number) textTimes[i + 1]).intValue()));
        return sb.toString();
    }

    private ObjectNode summary(String s) throws Exception {
        ObjectNode o = obj();
int end = Math.min(30, s.length());        if (end < s.length() && Character.isHighSurrogate(s.charAt(end - 1))) end--;        int start = Math.max(0, s.length() - 30);        if (start > 0 && Character.isLowSurrogate(s.charAt(start))) start++;        o.put("lengthUtf16", s.length());        o.put("firstUtf16Max30", s.substring(0, end));        o.put("lastUtf16Max30", s.substring(start));        o.put("sha256Utf8", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))));
        return o;
    }

    private static Object invokeStatic(String className, String method, Object... args) throws ClassNotFoundException {
        return ReflectionTestUtils.invokeMethod(Class.forName(WD + className), method, args);
    }

    // ================= fixtures =================

    private static Task closeTask(Consumer<Task> tweak) {
        Task t = Task.create("acme/widgets", "main", "위젯 목록 검색 추가",
                "목록 화면에 검색 상자를 추가합니다.", "requester-1", 3, List.of(), "sonnet", "high");
        ReflectionTestUtils.setField(t, "id", TASK_ID);
        t.setGitUrl("https://gitlab.example.test/acme/widgets.git");
        t.setHeadBranch("netismaker/task-9000001-x");
        t.setHeadSha(FAKE_SHA);
        t.setPrNumber(7);
        t.setPrUrl("https://gitlab.example.test/acme/widgets/-/merge_requests/7");
        tweak.accept(t);
        return t;
    }

    private static CloseContext context(Consumer<CtxBuilder> tweak) {
        CtxBuilder b = new CtxBuilder();
        tweak.accept(b);
        return b.build();
    }

    /** closeContext의 칸을 하나씩 바꾸기 위한 가변 틀 — 기본값은 claim-close.json과 같다. */
    private static final class CtxBuilder {
        OffsetDateTime t0 = OffsetDateTime.of(2026, 12, 1, 9, 0, 0, 0, ZoneOffset.UTC);
        String plan = "## 계획\n목록 화면에 검색 상자를 붙인다.";
        String analysis = "## 분석\n영향 범위는 목록 화면뿐이다.";
        String impl = "(앞부분 생략)…\n구현을 마쳤다. 시험 12개 통과.";
        String mergeSha = null;
        String deployUrl = "https://task-9000001.example.test";
        OffsetDateTime deployedAt = t0.plusHours(3);
        List<CloseContext.HistoryLine> history = List.of(
                new CloseContext.HistoryLine(t0, "승인대기", "인터뷰중", "admin-1", "승인"),
                new CloseContext.HistoryLine(t0.plusHours(3), "배포중", "배포완료", "worker-1", null));
        List<CloseContext.UsageLine> usage = List.of(
                new CloseContext.UsageLine("interview", new BigDecimal("0.42"), 1200L, 800L),
                new CloseContext.UsageLine("implementation", new BigDecimal("1.5"), 90000L, 40000L));
        String artifactName = null;
        Long artifactSize = null;
        boolean artifactSkipped = false;
        String taskUrl = "https://symphony.example.test/tasks/9000001";
        String repoAlias = "widgets";
        String repoDescription = "위젯 목록 서비스";
        String noteFolder = null;
        boolean noteFolderPerTask = false;

        CloseContext build() {
            return new CloseContext(plan, analysis, impl, mergeSha, deployUrl, deployedAt, history, usage,
                    artifactName, artifactSize, artifactSkipped, taskUrl, repoAlias, repoDescription, noteFolder,
                    noteFolderPerTask);
        }
    }

    private JsonNode claim(Consumer<Task> taskTweak, CloseContext ctx) {
        return exact.valueToTree(WorkerTaskResponse.forClose(closeTask(taskTweak), ctx));
    }

    private WorkerTaskResponse response(Consumer<Task> taskTweak, CloseContext ctx) {
        return WorkerTaskResponse.forClose(closeTask(taskTweak), ctx);
    }

    private Path newDir(String prefix) throws IOException {
        return Files.createDirectories(tmp.resolve(prefix + dirSeq.incrementAndGet()));
    }

    private static String rel(Path root, Path p) {
        return root.relativize(p).toString().replace('\\', '/');
    }

    private static void writeFile(Path root, String relPath, String content) throws IOException {
        Path p = root.resolve(relPath);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
    }

    // ================= close-note-writer.json =================

    private record WriteCall(String noteFolder, String progressFolder, CloseNoteWriter.NoteMeta meta, String body,
                             LocalDate date) {}

    private ObjectNode metaJson(CloseNoteWriter.NoteMeta m) {
        ObjectNode o = obj();
        o.put("taskId", m.taskId());
        o.put("title", m.title());
        o.put("prUrl", m.prUrl());
        o.put("mergeCommitSha", m.mergeCommitSha());
        o.put("artifact", m.artifact());
        o.put("artifactLine", m.artifactLine());
        o.put("branchKept", m.branchKept());
        return o;
    }

    private ObjectNode callJson(WriteCall c) {
        ObjectNode o = obj();
        o.put("noteFolder", c.noteFolder());
        o.put("progressFolder", c.progressFolder());
        o.set("meta", metaJson(c.meta()));
        o.put("body", c.body());
        o.put("date", c.date().toString());
        return o;
    }

    private static CloseNoteWriter.NoteMeta meta(long id, String title, String pr, String sha) {
        return new CloseNoteWriter.NoteMeta(id, title, pr, sha, null, null, null);
    }

    /** seed 파일을 깐 임시 볼트에서 호출을 차례로 하고, 끝난 뒤 볼트 안 모든 파일(경로 정렬)을 적는다. */
    private void writerCase(Cases c, String name, List<String[]> seed, List<WriteCall> calls) throws IOException {
        Case k = c.add("write", name);
        ArrayNode seedJson = k.in.putArray("seed");
        Path vault = newDir("vault");
        for (String[] s : seed) {
            seedJson.addArray().add(s[0]).add(s[1]);
            writeFile(vault, s[0], s[1]);
        }
        ArrayNode callsJson = k.in.putArray("calls");
        for (WriteCall wc : calls) callsJson.add(callJson(wc));

        ObjectNode expected = obj();
        ArrayNode results = expected.putArray("results");
        CloseNoteWriter writer = new CloseNoteWriter();
        for (WriteCall wc : calls) {
            try {
                CloseNoteWriter.Written w = wc.progressFolder() == null
                        ? writer.write(vault, wc.noteFolder(), wc.meta(), wc.body(), wc.date())
                        : writer.write(vault, wc.noteFolder(), wc.progressFolder(), wc.meta(), wc.body(), wc.date());
                assertThat(w.file()).isRegularFile();
                results.add(w.relativePath());
            } catch (IOException e) {
                results.add(error(e));
                break;
            }
        }
        ArrayNode files = expected.putArray("files");
        List<Path> all;
        try (Stream<Path> walk = Files.walk(vault)) {
            all = walk.filter(Files::isRegularFile).sorted((a, b) -> rel(vault, a).compareTo(rel(vault, b))).toList();
        }
        for (Path p : all) files.addArray().add(rel(vault, p)).add(Files.readString(p, StandardCharsets.UTF_8));
        k.out(expected);
    }

    private static List<WriteCall> one(WriteCall c) {
        return List.of(c);
    }

    @Test
    void closeNoteWriterCases() throws Exception {
        Cases c = new Cases();
        String vaultNote = "HamonSoft/widgets";
        String progress = "HamonSoft/netisMaker";
        String body = "# 위젯 목록 검색 추가 — 작업 #9000001 작업정리\n\n## 배경\n검색이 필요했다.\n\n## 한 일\n- 검색 상자\n";
        String pr = "https://gitlab.example.test/acme/widgets/-/merge_requests/7";

        writerCase(c, "merged-close", List.of(), one(new WriteCall(vaultNote, progress,
                meta(TASK_ID, "위젯 목록 검색 추가", pr, FAKE_MERGE_SHA), body, DATE)));
        writerCase(c, "branch-kept", List.of(), one(new WriteCall(vaultNote, progress,
                new CloseNoteWriter.NoteMeta(TASK_ID, "위젯 목록 검색 추가", pr, null, null, null, "netismaker/task-9000001-x"),
                body, DATE)));
        writerCase(c, "branch-kept-ignores-merge-sha-in-progress-line", List.of(), one(new WriteCall(vaultNote, progress,
                new CloseNoteWriter.NoteMeta(TASK_ID, "위젯 목록 검색 추가", pr, FAKE_MERGE_SHA, null, null, "netismaker/x"),
                body, DATE)));
        writerCase(c, "with-artifact", List.of(), one(new WriteCall(vaultNote, progress,
                new CloseNoteWriter.NoteMeta(TASK_ID, "위젯 목록 검색 추가", pr, FAKE_MERGE_SHA, "widgets-task-9000001-0123456.zip",
                        "산출물: widgets-task-9000001-0123456.zip (1.5 MB, 배포 커밋 0123456) — Symphony 작업 화면에서 로그인 후 내려받기: https://symphony.example.test/tasks/9000001",
                        null), body, DATE)));
        writerCase(c, "artifact-skipped", List.of(), one(new WriteCall(vaultNote, progress,
                new CloseNoteWriter.NoteMeta(TASK_ID, "위젯 목록 검색 추가", pr, FAKE_MERGE_SHA, "없음(관리자 건너뜀)",
                        "산출물: 없음(관리자가 산출물 없이 마무리)", null), body, DATE)));
        writerCase(c, "artifact-line-without-artifact-field", List.of(), one(new WriteCall(vaultNote, progress,
                new CloseNoteWriter.NoteMeta(TASK_ID, "제목", pr, FAKE_MERGE_SHA, null, "산출물: 줄만 있음", null), body, DATE)));
        writerCase(c, "rewrite-same-path-overwrites-and-keeps-one-progress-line", List.of(), List.of(
                new WriteCall(vaultNote, progress, meta(TASK_ID, "위젯 목록 검색 추가", pr, FAKE_MERGE_SHA), body, DATE),
                new WriteCall(vaultNote, progress, meta(TASK_ID, "위젯 목록 검색 추가", pr, "ffffffffffffffffffffffffffffffffffffffff"),
                        "# 다시 쓴 본문\n\n바뀐 내용\n", DATE)));
        writerCase(c, "same-folder-for-note-and-progress", List.of(), one(new WriteCall(progress, null,
                meta(TASK_ID, "위젯 목록 검색 추가", pr, FAKE_MERGE_SHA), body, DATE)));
        writerCase(c, "progress-appended-to-existing-file-without-trailing-newline",
                java.util.Collections.singletonList(new String[]{progress + "/netisMaker-진행상황-2026-12-01.md", "# netisMaker 진행상황 2026-12-01\n\n- [[다른-노트]] — 작업 #1 종료(병합 abcdef0)"}),
                one(new WriteCall(vaultNote, progress, meta(TASK_ID, "위젯 목록 검색 추가", pr, FAKE_MERGE_SHA), body, DATE)));
        writerCase(c, "progress-appended-to-existing-file-with-trailing-newline",
                java.util.Collections.singletonList(new String[]{progress + "/netisMaker-진행상황-2026-12-01.md", "# netisMaker 진행상황 2026-12-01\n\n- [[다른-노트]] — 작업 #1 종료(병합 abcdef0)\n"}),
                one(new WriteCall(vaultNote, progress, meta(TASK_ID, "위젯 목록 검색 추가", pr, FAKE_MERGE_SHA), body, DATE)));
        writerCase(c, "two-notes-same-day-share-progress-file", List.of(), List.of(
                new WriteCall(vaultNote, progress, meta(TASK_ID, "첫째", pr, FAKE_MERGE_SHA), body, DATE),
                new WriteCall("HamonSoft/gadgets", progress, meta(TASK_ID + 1, "둘째", null, null), body, DATE)));
        writerCase(c, "same-task-different-title-makes-a-second-note", List.of(), List.of(
                new WriteCall(vaultNote, progress, meta(TASK_ID, "처음 제목", pr, FAKE_MERGE_SHA), body, DATE),
                new WriteCall(vaultNote, progress, meta(TASK_ID, "바뀐 제목", pr, FAKE_MERGE_SHA), body, DATE)));
        writerCase(c, "date-is-zero-padded", List.of(), one(new WriteCall(vaultNote, progress,
                meta(TASK_ID, "새해", pr, FAKE_MERGE_SHA), body, LocalDate.of(2026, 1, 5))));
        writerCase(c, "short-merge-sha", List.of(), one(new WriteCall(vaultNote, progress, meta(TASK_ID, "짧은 해시", pr, "abc"), body, DATE)));
        writerCase(c, "empty-merge-sha", List.of(), one(new WriteCall(vaultNote, progress, meta(TASK_ID, "빈 해시", pr, ""), body, DATE)));
        writerCase(c, "null-merge-sha-and-null-pr", List.of(), one(new WriteCall(vaultNote, progress, meta(TASK_ID, "병합 없음", null, null), body, DATE)));
        writerCase(c, "null-body", List.of(), one(new WriteCall(vaultNote, progress, meta(TASK_ID, "본문 없음", pr, FAKE_MERGE_SHA), null, DATE)));
        writerCase(c, "fenced-body-and-secrets-are-cleaned", List.of(), one(new WriteCall(vaultNote, progress,
                new CloseNoteWriter.NoteMeta(TASK_ID, "비밀 가리기",
                        "https://oauth2:glpat-FAKEFAKEFAKEFAKEFAKE@gitlab.example.test/acme/widgets/-/merge_requests/7",
                        FAKE_MERGE_SHA, "a.zip", "산출물: a.zip — 토큰 ghp_FAKEFAKEFAKEFAKEFAKE12 은 가려진다", null),
                "```markdown\n# 제목\n\n토큰은 glpat-FAKEFAKEFAKEFAKEFAKE 이고 주소는 https://oauth2:secretpw@gitlab.example.test/a 이다.\n```\n", DATE)));
        writerCase(c, "nested-note-folder-with-trailing-slash-keeps-double-slash-in-relative-path", List.of(), one(new WriteCall(
                "HamonSoft/team/widgets/", progress, meta(TASK_ID, "깊은 폴더", pr, FAKE_MERGE_SHA), body, DATE)));
        writerCase(c, "note-folder-outside-vault", List.of(), one(new WriteCall("../outside", progress,
                meta(TASK_ID, "밖", pr, FAKE_MERGE_SHA), body, DATE)));
        writerCase(c, "progress-folder-outside-vault", List.of(), one(new WriteCall(vaultNote, "../outside",
                meta(TASK_ID, "밖", pr, FAKE_MERGE_SHA), body, DATE)));
        writerCase(c, "note-folder-climbs-out-through-a-subfolder", List.of(), one(new WriteCall("HamonSoft/../../outside", progress,
                meta(TASK_ID, "밖", pr, FAKE_MERGE_SHA), body, DATE)));
        writerCase(c, "note-folder-dot-dot-that-stays-inside", List.of(), one(new WriteCall("HamonSoft/a/../b", progress,
                meta(TASK_ID, "안쪽", pr, FAKE_MERGE_SHA), body, DATE)));

        // ---- 제목 → 파일 이름 slug (write를 거친 파일 이름) — 같은 규칙을 slug 함수로도 따로 적는다
        List<String[]> titles = new ArrayList<>();
        titles.add(new String[]{"special-characters", "검색: 위젯/목록 *개선* [긴급] #12 \"따옴표\" <꺾쇠>|파이프^끝\\역슬래시"});
        titles.add(new String[]{"blank-title", "   "});
        titles.add(new String[]{"null-title", null});
        titles.add(new String[]{"only-forbidden-characters", "///***"});
        titles.add(new String[]{"spaces-become-dashes", "a   b\t c\n d"});
        titles.add(new String[]{"dash-runs-collapse", "a -- b --- c"});
        titles.add(new String[]{"leading-and-trailing-dashes-trimmed", "-- 앞뒤 대시 --"});
        titles.add(new String[]{"forbidden-char-between-words", "a:b"});
        titles.add(new String[]{"forbidden-char-between-spaces", "a : b"});
        titles.add(new String[]{"long-korean-title", "가나다라마바사아자차".repeat(10)});
        titles.add(new String[]{"exactly-sixty-code-points", "가".repeat(60)});
        titles.add(new String[]{"sixty-one-code-points", "가".repeat(61)});
        titles.add(new String[]{"cut-leaves-trailing-dash-which-is-removed", "a".repeat(59) + " bbb"});
        titles.add(new String[]{"surrogate-pairs-count-as-one-code-point", "a".repeat(50) + "😀".repeat(15)});
        titles.add(new String[]{"surrogate-pair-then-text", "작업 😀 이모지 포함 제목"});
        titles.add(new String[]{"trailing-dot-is-kept", "끝에 점."});
        titles.add(new String[]{"underscore-and-parentheses-kept", "v1_2 (수정) {중괄호} @골뱅이 %퍼센트 & 앰퍼샌드"});
        titles.add(new String[]{"ideographic-space-is-not-whitespace-for-java-regex", "전각\u3000공백"});
        titles.add(new String[]{"nbsp-is-not-whitespace-for-trim-but-for-regex-s", "앞\u00a0뒤"});
        for (String[] t : titles) {
            writerCase(c, "slug-" + t[0], List.of(), one(new WriteCall(vaultNote, progress, meta(TASK_ID, t[1], pr, FAKE_MERGE_SHA), body, DATE)));
            Case k = c.add("slug", t[0]).str("title", t[1]);
            k.out((String) invokeStatic("CloseNoteWriter", "slug", t[1]));
        }

        check("close-note-writer.json", c, 40);
        // 대표 사례를 실제 값으로 한 번 더 단언 — 파일이 통째로 틀려도 이 시험은 알아챈다
        JsonNode merged = c.expected("write/merged-close");
        assertThat(merged.get("results").get(0).asText()).isEqualTo("HamonSoft/widgets/위젯-목록-검색-추가-작업9000001-2026-12-01.md");
        assertThat(merged.get("files").get(0).get(1).asText())
                .isEqualTo("# netisMaker 진행상황 2026-12-01\n\n- [[위젯-목록-검색-추가-작업9000001-2026-12-01]] — 작업 #9000001 종료(병합 89abcde)\n");
        JsonNode rewrite = c.expected("write/rewrite-same-path-overwrites-and-keeps-one-progress-line");
        assertThat(rewrite.get("files")).hasSize(2);
        assertThat(rewrite.get("files").get(1).get(1).asText()).contains("바뀐 내용").doesNotContain("검색이 필요했다");
        assertThat(rewrite.get("files").get(0).get(1).asText().split("\\[\\[", -1)).hasSize(2);
    }

    // ================= close-note-clean.json =================

    @Test
    void closeNoteCleanCases() throws Exception {
        Cases c = new Cases();
        List<String[]> bodies = new ArrayList<>();
        bodies.add(new String[]{"plain", "# 제목\n\n본문"});
        bodies.add(new String[]{"surrounding-whitespace", "  \n\n# 제목\n\n본문 \n\n  "});
        bodies.add(new String[]{"markdown-fence", "```markdown\n# 제목\n\n본문\n```"});
        bodies.add(new String[]{"markdown-fence-with-trailing-newline", "```markdown\n# 제목\n```\n"});
        bodies.add(new String[]{"fence-without-language", "```\n# 제목\n```"});
        bodies.add(new String[]{"fence-with-text-after-the-opening-backticks", "```md title\n본문\n```"});
        bodies.add(new String[]{"fence-without-closing", "```markdown\n# 제목\n\n본문"});
        bodies.add(new String[]{"only-opening-fence-no-newline", "```"});
        bodies.add(new String[]{"only-opening-fence-with-language", "```markdown"});
        bodies.add(new String[]{"empty-fence", "```\n```"});
        bodies.add(new String[]{"closing-fence-needs-no-newline-before", "```\n본문```"});
        bodies.add(new String[]{"fence-in-the-middle-is-kept", "# 제목\n\n```java\nint a;\n```\n\n끝"});
        bodies.add(new String[]{"inner-code-block-and-outer-fence", "```markdown\n# 제목\n\n```java\nint a;\n```\n```"});
        bodies.add(new String[]{"leading-whitespace-before-fence", "\n\n  ```markdown\n본문\n```  \n"});
        bodies.add(new String[]{"crlf-fence", "```markdown\r\n# 제목\r\n\r\n본문\r\n```\r\n"});
        bodies.add(new String[]{"empty", ""});
        bodies.add(new String[]{"whitespace-only", " \n\t \n"});
        bodies.add(new String[]{"null", null});
        bodies.add(new String[]{"secrets-bare-and-url", "토큰 glpat-FAKEFAKEFAKEFAKE1 과 https://oauth2:pw123@gitlab.example.test/x 와 sk-ant-FAKEFAKEFAKEFAKE9"});
        bodies.add(new String[]{"secrets-inside-fence", "```markdown\nghp_FAKEFAKEFAKEFAKEFAKE\n```"});
        for (String[] b : bodies) {
            Case k = c.add("clean", b[0]).str("body", b[1]);
            k.out((String) invokeStatic("CloseNoteWriter", "clean", b[1]));
        }
        // maskSecrets(= SecretMasks.maskUrlAndTokens) 단독
        for (String[] b : new String[][]{
                {"url-credentials", "git clone https://oauth2:glpat-FAKEFAKEFAKEFAKE1@gitlab.example.test/a.git"},
                {"null", null}}) {
            Case k = c.add("maskSecrets", b[0]).str("text", b[1]);
            k.out((String) invokeStatic("CloseNoteWriter", "maskSecrets", b[1]));
        }
        check("close-note-clean.json", c, 20);
        assertThat(c.expected("clean/markdown-fence").asText()).isEqualTo("# 제목\n\n본문");
        assertThat(c.expected("clean/fence-without-closing").asText()).isEqualTo("# 제목\n\n본문");
        assertThat(c.expected("clean/only-opening-fence-no-newline").asText()).isEmpty();
    }

    // ================= close-note-meta.json =================

    @Test
    void closeNoteMetaCases() throws Exception {
        Cases c = new Cases();
        ArtifactInfo up = new ArtifactInfo("widgets-task-9000001-0123456.zip", 1_572_864L, "a".repeat(64));

        meta(c, "merged-no-artifact", claim(t -> { }, context(b -> { })), FAKE_MERGE_SHA, null);
        meta(c, "merge-sha-null", claim(t -> { }, context(b -> { })), null, null);
        meta(c, "uploaded-this-round", claim(t -> { }, context(b -> { })), FAKE_MERGE_SHA, up);
        meta(c, "uploaded-this-round-wins-over-claim-record", claim(t -> { }, context(b -> {
            b.artifactName = "old-name.zip";
            b.artifactSize = 10L;
        })), FAKE_MERGE_SHA, up);
        meta(c, "claim-record-when-nothing-uploaded", claim(t -> { }, context(b -> {
            b.artifactName = "kept-earlier.war";
            b.artifactSize = 2_621_440L;
        })), FAKE_MERGE_SHA, null);
        meta(c, "claim-record-without-size", claim(t -> { }, context(b -> b.artifactName = "kept-earlier.war")), FAKE_MERGE_SHA, null);
        meta(c, "claim-record-without-task-url", claim(t -> { }, context(b -> {
            b.artifactName = "kept-earlier.war";
            b.artifactSize = 1048576L;
            b.taskUrl = null;
        })), FAKE_MERGE_SHA, null);
        meta(c, "skipped-by-admin", claim(t -> { }, context(b -> b.artifactSkipped = true)), FAKE_MERGE_SHA, null);
        meta(c, "skipped-wins-over-uploaded", claim(t -> { }, context(b -> b.artifactSkipped = true)), FAKE_MERGE_SHA, up);
        meta(c, "skipped-wins-over-claim-record", claim(t -> { }, context(b -> {
            b.artifactSkipped = true;
            b.artifactName = "x.zip";
            b.artifactSize = 5L;
        })), FAKE_MERGE_SHA, null);
        meta(c, "no-close-context-no-artifact", claim(t -> { }, null), FAKE_MERGE_SHA, null);
        meta(c, "no-close-context-but-uploaded", claim(t -> { }, null), FAKE_MERGE_SHA, up);
        meta(c, "branch-kept-drops-merge-sha", claim(t -> t.setCloseKeepBranch(true), context(b -> { })), FAKE_MERGE_SHA, null);
        meta(c, "branch-kept-with-uploaded-artifact", claim(t -> t.setCloseKeepBranch(true), context(b -> { })), null, up);
        meta(c, "branch-kept-explicit-false-is-a-merge-close", claim(t -> t.setCloseKeepBranch(false), context(b -> { })), FAKE_MERGE_SHA, null);
        meta(c, "head-sha-null-says-latest", claim(t -> t.setHeadSha(null), context(b -> { })), FAKE_MERGE_SHA, up);
        meta(c, "short-head-sha-is-used-whole", claim(t -> t.setHeadSha("abc"), context(b -> { })), FAKE_MERGE_SHA, up);
        meta(c, "title-and-pr-null", claim(t -> {
            ReflectionTestUtils.setField(t, "title", null);
            t.setPrUrl(null);
        }, context(b -> { })), FAKE_MERGE_SHA, null);
        // 크기 → MB 한 자리(Locale.ROOT, %.1f = HALF_UP)
        long mb = 1024L * 1024L;
        long[] sizes = {0L, 1L, 52428L, 52429L, 78643L, 78644L, mb, mb + mb / 20, mb * 5 / 4, 1_500_000L, 10 * mb - 1, 240 * mb + 102_000L, 4_294_967_296L};
        for (long s : sizes) {
            ArtifactInfo u = new ArtifactInfo("a.zip", s, "b".repeat(64));
            meta(c, "size-" + s + "-bytes", claim(t -> { }, context(b -> b.taskUrl = null)), FAKE_MERGE_SHA, u);
        }
        check("close-note-meta.json", c, 25);
        assertThat(c.expected("noteMeta/branch-kept-drops-merge-sha").get("mergeCommitSha").isNull()).isTrue();
        assertThat(c.expected("noteMeta/branch-kept-drops-merge-sha").get("branchKept").asText()).isEqualTo("netismaker/task-9000001-x");
        assertThat(c.expected("noteMeta/uploaded-this-round").get("artifactLine").asText())
                .contains("(1.5 MB, 배포 커밋 0123456)").endsWith("https://symphony.example.test/tasks/9000001");
    }

    private void meta(Cases c, String name, JsonNode claim, String mergeSha, ArtifactInfo uploaded) throws Exception {
        WorkerTaskResponse task = api.treeToValue(claim, WorkerTaskResponse.class);
        Case k = c.add("noteMeta", name).node("task", claim).str("mergeSha", mergeSha);
        k.in.set("uploaded", uploaded == null ? api.nullNode() : api.valueToTree(uploaded));
        CloseNoteWriter.NoteMeta m = (CloseNoteWriter.NoteMeta) invokeStatic("TaskCloser", "noteMeta", task, mergeSha, uploaded);
        k.out(metaJson(m));
    }

    // ================= close-note-prompt-render.json =================

    @Test
    void closeNotePromptRenderCases() throws Exception {
        Cases c = new Cases();
        render(c, "default-template", null, claim(t -> { }, context(b -> { })), null);
        render(c, "default-template-with-merge-sha-argument", null, claim(t -> { }, context(b -> { })), FAKE_MERGE_SHA);
        render(c, "merge-sha-from-close-context", null, claim(t -> { }, context(b -> b.mergeSha = FAKE_MERGE_SHA)), null);
        render(c, "merge-sha-argument-wins-over-context", null, claim(t -> { }, context(b -> b.mergeSha = "1111111")), FAKE_MERGE_SHA);
        render(c, "branch-kept-merge-line", null, claim(t -> t.setCloseKeepBranch(true), context(b -> b.mergeSha = FAKE_MERGE_SHA)), FAKE_MERGE_SHA);
        render(c, "branch-kept-with-null-head-branch", null, claim(t -> {
            t.setCloseKeepBranch(true);
            t.setHeadBranch(null);
        }, context(b -> { })), null);
        render(c, "blank-template-falls-back-to-default", "  \n ", claim(t -> { }, context(b -> { })), null);
        render(c, "empty-template-falls-back-to-default", "", claim(t -> { }, context(b -> { })), null);
        render(c, "no-close-context", null, claim(t -> { }, null), null);
        render(c, "no-close-context-with-merge-sha-argument", null, claim(t -> { }, null), FAKE_MERGE_SHA);
        render(c, "no-history-no-usage", null, claim(t -> { }, context(b -> {
            b.history = List.of();
            b.usage = List.of();
        })), null);
        render(c, "blank-sections-say-none", null, claim(t -> ReflectionTestUtils.setField(t, "description", "   "), context(b -> {
            b.plan = " \n";
            b.analysis = "";
            b.impl = null;
        })), null);
        render(c, "null-fields-render-empty", null, claim(t -> {
            ReflectionTestUtils.setField(t, "title", null);
            ReflectionTestUtils.setField(t, "description", null);
            t.setPrUrl(null);
            t.setHeadBranch(null);
        }, context(b -> {
            b.deployUrl = null;
            b.deployedAt = null;
            b.repoAlias = null;
            b.history = List.of(new CloseContext.HistoryLine(b.t0, null, null, null, null));
        })), null);
        render(c, "usage-cost-scale-is-kept", null, claim(t -> { }, context(b -> b.usage = List.of(
                new CloseContext.UsageLine("analysis", new BigDecimal("0.10"), 1L, 2L),
                new CloseContext.UsageLine("design", new BigDecimal("12"), 0L, 0L),
                new CloseContext.UsageLine("close", new BigDecimal("0.000123"), 3000000000L, 4L),
                new CloseContext.UsageLine("x", null, 5L, 6L)))), null);
render(c, "usage-cost-api-scale-0.4200-and-integer-2", null, claim(t -> { }, context(b -> b.usage = List.of(                new CloseContext.UsageLine("interview", new BigDecimal("0.4200"), 1200L, 800L),                new CloseContext.UsageLine("implementation", new BigDecimal("2"), 1L, 2L),                new CloseContext.UsageLine("design", new BigDecimal("3.00"), 1L, 2L)))), null);
        render(c, "history-time-is-printed-as-utc-instant", null, claim(t -> { }, context(b -> b.history = List.of(
                new CloseContext.HistoryLine(OffsetDateTime.of(2026, 12, 1, 9, 5, 7, 123_000_000, ZoneOffset.ofHours(9)), "a", "b", "u", "사유"),
                new CloseContext.HistoryLine(OffsetDateTime.of(2026, 12, 1, 0, 0, 0, 0, ZoneOffset.UTC), "b", "c", "u", ""),
                new CloseContext.HistoryLine(OffsetDateTime.of(2026, 12, 1, 0, 0, 30, 0, ZoneOffset.UTC), "c", "d", "u", "x")))), null);
        render(c, "deployed-at-is-printed-as-utc-instant", null, claim(t -> { }, context(b ->
                b.deployedAt = OffsetDateTime.of(2026, 12, 1, 12, 0, 0, 500_000_000, ZoneOffset.ofHours(-5)))), null);

        String tpl = "{id}|{title}|{repo}|{branch}|{pr_url}|{merge_sha}|{deploy_url}|{deployed_at}|{description}|{plan}|{analysis}|{implementation}|{history}|{usage}";
        render(c, "custom-template-every-placeholder", tpl, claim(t -> { }, context(b -> { })), null);
        render(c, "unknown-placeholder-stays", "a {unknown} b {Title} c {id2} d {id} {ID} {title}", claim(t -> { }, context(b -> { })), null);
        render(c, "braces-that-are-not-placeholders", "{} { id } {id } {1} {id_} json: {\"a\": 1} {{id}}", claim(t -> { }, context(b -> { })), null);
        render(c, "substituted-text-is-not-substituted-again", "T:{description} / {title}", claim(t ->
                ReflectionTestUtils.setField(t, "description", "설명에 {title} 과 {id} 가 있다"), context(b -> { })), null);
        render(c, "dollar-and-backslash-in-values-are-literal", "{description}|{title}", claim(t -> {
            ReflectionTestUtils.setField(t, "description", "비용 $1 ${x} \\n \\\\ $");
            ReflectionTestUtils.setField(t, "title", "a\\b$c");
        }, context(b -> { })), null);
        render(c, "template-without-placeholders", "고정 문장\n두번째 줄", claim(t -> { }, context(b -> { })), null);
        render(c, "repeated-placeholder", "{id}-{id}-{id}", claim(t -> { }, context(b -> { })), null);
        render(c, "template-keeps-crlf", "{id}\r\n{title}\r\n", claim(t -> { }, context(b -> { })), null);

        // 긴 본문 — API가 12000/8000/8000자에서 자르고(head/tail) 워커는 있는 그대로 끼워 넣는다
        String planLong = (String) ReflectionTestUtils.invokeMethod(CloseContext.class, "head", expand("계획 줄입니다.\n", 3000), 12_000);
        String analysisLong = (String) ReflectionTestUtils.invokeMethod(CloseContext.class, "head", expand("분석 😀 줄\n", 3000), 8_000);
        String implLong = (String) ReflectionTestUtils.invokeMethod(CloseContext.class, "tail", expand("로그 줄 끝부분입니다\n", 2000), 8_000);
        assertThat(planLong).endsWith("\n…(이하 생략)");
        assertThat(implLong).startsWith("(앞부분 생략)…\n");
        renderSummarized(c, "long-bodies-after-api-truncation", claim(t -> { }, context(b -> {
            b.plan = planLong;
            b.analysis = analysisLong;
            b.impl = implLong;
        })));
        renderSummarized(c, "many-history-and-usage-lines", claim(t -> { }, context(b -> {
            List<CloseContext.HistoryLine> h = new ArrayList<>();
            List<CloseContext.UsageLine> u = new ArrayList<>();
            for (int i = 0; i < 60; i++) {
                h.add(new CloseContext.HistoryLine(b.t0.plusMinutes(i), "상태" + i, "상태" + (i + 1), "actor-" + i, "사유 " + i));
                u.add(new CloseContext.UsageLine("stage-" + i, new BigDecimal(i).divide(new BigDecimal(8)), i * 100L, i * 10L));
            }
            b.history = h;
            b.usage = u;
        })));

        check("close-note-prompt-render.json", c, 25);
        String def = c.expected("render/default-template").asText();
        assertThat(def).startsWith("다음은 사내 코드 작업 큐(Symphony)에서 방금 종료된 작업의 기록입니다.")
                .contains("- 번호: 9000001 / 제목: 위젯 목록 검색 추가\n").contains("첫 줄은 \"# 위젯 목록 검색 추가 — 작업 #9000001 작업정리\".")
                .contains("승인대기 → 인터뷰중 (admin-1) 승인").contains("- interview: $0.42 (입력 1200 / 출력 800)");
        assertThat(c.expected("render/usage-cost-api-scale-0.4200-and-integer-2").asText())
                .contains("- interview: $0.4200 (입력").contains("- implementation: $2 (입력").contains("- design: $3.00 (입력");
        assertThat(c.expected("render/usage-cost-scale-is-kept").asText()).contains("- analysis: $0.10 (").contains("- close: $0.000123 (");
        assertThat(c.expected("render/substituted-text-is-not-substituted-again").asText())
                .isEqualTo("T:설명에 {title} 과 {id} 가 있다 / 위젯 목록 검색 추가");
    }

    private void render(Cases c, String name, String template, JsonNode claim, String mergeSha) throws Exception {
        WorkerTaskResponse task = api.treeToValue(claim, WorkerTaskResponse.class);
        Case k = c.add("render", name).str("template", template).node("task", claim).str("mergeSha", mergeSha);
        k.out((String) invokeStatic("CloseNotePrompt", "render", template, task, mergeSha));
    }

    private void renderSummarized(Cases c, String name, JsonNode claim) throws Exception {
        WorkerTaskResponse task = api.treeToValue(claim, WorkerTaskResponse.class);
        Case k = c.add("render", name).str("template", null).node("task", claim).str("mergeSha", null);
        k.out(summary((String) invokeStatic("CloseNotePrompt", "render", null, task, null)));
    }

    // ================= close-folder.json =================

    private ObjectNode usageJson(ClaudeExecAdapter.Usage u) {
        if (u == null) return null;
        ObjectNode o = obj();
        o.put("costUsd", u.costUsd().toPlainString());
        o.put("inputTokens", u.inputTokens());
        o.put("outputTokens", u.outputTokens());
        o.put("cacheCreationTokens", u.cacheCreationTokens());
        o.put("cacheReadTokens", u.cacheReadTokens());
        return o;
    }

    private static final String NOTE_MODEL = "sonnet";
    /** 폴더 고르기 claude의 시간 상한(CloseNoteFolderResolver.PICK_TIMEOUT) — 입력에 적고 실제 값과 같은지 단언한다. */
    private static final long PICK_TIMEOUT_SECONDS =
            ((Duration) ReflectionTestUtils.getField(CloseNoteFolderResolver.class, "PICK_TIMEOUT")).toSeconds();
    private static final ClaudeExecAdapter.Usage PICK_USAGE =
            new ClaudeExecAdapter.Usage(new BigDecimal("0.05"), 1200L, 30L, 400L, 800L);

    /**
     * 가짜 claude로 CloseNoteFolderResolver.resolve를 돌린다. claude = null이면 부르지 않는 것이 맞는 사례(불렀다면 실패).
     * dirs·files는 임시 볼트 안에 입력대로 만든다. 출력의 prompt·model·timeout은 claude가 받은 값이다.
     */
    private void folderCase(Cases c, String name, String noteFolderProp, List<String> dirs, List<String> files,
                            JsonNode claim, Integer exit, String stdout, boolean withUsage) throws Exception {
        Case k = c.add("resolve", name).str("closeNoteFolder", noteFolderProp).str("closeNoteModel", NOTE_MODEL).num(PICK_TIMEOUT_SECONDS, "pickTimeoutSeconds").list("dirs", dirs).list("files", files).node("task", claim);
        if (exit == null) {
            k.in.putNull("claude");
        } else {
            ObjectNode cl = k.in.putObject("claude");
            cl.put("exitCode", exit);
            cl.put("stdout", stdout);
            cl.set("usage", withUsage ? usageJson(PICK_USAGE) : api.nullNode());
        }
        Path vault = newDir("fvault");
        for (String d : dirs) Files.createDirectories(vault.resolve(d));
        for (String f : files) writeFile(vault, f, "x");
        Path work = vault.resolveSibling("fwork" + dirSeq.incrementAndGet());

        ClaudeExecAdapter claude = mock(ClaudeExecAdapter.class);
        List<String> prompts = new ArrayList<>();
        List<String> models = new ArrayList<>();
        List<Duration> timeouts = new ArrayList<>();
        when(claude.execWithoutTools(anyString(), any(File.class), any(Duration.class), any())).thenAnswer(inv -> {
            prompts.add(inv.getArgument(0));
            timeouts.add(inv.getArgument(2));
            models.add(inv.getArgument(3));
            if (exit == null) throw new AssertionError("claude를 부르면 안 되는 사례인데 불렀다: " + name);
            return new ClaudeExecAdapter.ExecResult(exit, stdout, 1L, withUsage ? PICK_USAGE : null);
        });
        CloseNoteFolderResolver resolver = new CloseNoteFolderResolver(claude,
                new CloseProperties(null, noteFolderProp, null, NOTE_MODEL, null, null));
        WorkerTaskResponse task = api.treeToValue(claim, WorkerTaskResponse.class);

        ObjectNode expected = obj();
        try {
            CloseNoteFolderResolver.Resolved r = resolver.resolve(vault, task, work);
            expected.put("folder", r.folder());
            expected.put("record", r.record());
            expected.set("usage", r.usage() == null ? api.nullNode() : usageJson(r.usage()));
        } catch (CloseNoteFolderResolver.ResolveFailed e) {
            expected.put("error", e.getMessage());
            expected.set("usage", e.usage() == null ? api.nullNode() : usageJson(e.usage()));
        }
        expected.put("claudeCalled", !prompts.isEmpty());
        expected.put("prompt", prompts.isEmpty() ? null : prompts.get(0));
        expected.put("model", models.isEmpty() ? null : models.get(0));
        if (timeouts.isEmpty()) expected.putNull("timeoutSeconds");
        else expected.put("timeoutSeconds", timeouts.get(0).toSeconds());
        k.out(expected);
    }

    private JsonNode folderClaim(Consumer<CtxBuilder> ctx) {
        return claim(t -> { }, context(ctx));
    }

    /** 공용 레포(카탈로그 noteFolderPerTask)의 종료 claim. */
    private JsonNode perTaskClaim(Consumer<Task> taskTweak, Consumer<CtxBuilder> ctx) {
        return claim(taskTweak, context(b -> {
            b.noteFolderPerTask = true;
            ctx.accept(b);
        }));
    }

    @Test
    void closeFolderCases() throws Exception {
        Cases c = new Cases();
        String dflt = "HamonSoft/netisMaker";
        List<String> task2Layout = List.of("HamonSoft/alpha", "HamonSoft/alpha/sub", "HamonSoft/beta");
        JsonNode plain = folderClaim(b -> { });

        // ---- 카탈로그 값이 있으면 그대로(기록 안 함, claude 안 부름)
        folderCase(c, "catalog-folder-used-as-is", dflt, task2Layout, List.of(), folderClaim(b -> b.noteFolder = "HamonSoft/alpha"), null, null, false);
        folderCase(c, "catalog-folder-normalized", dflt, task2Layout, List.of(), folderClaim(b -> b.noteFolder = "  HamonSoft\\alpha\\sub/ "), null, null, false);
        folderCase(c, "catalog-folder-need-not-exist", dflt, List.of(), List.of(), folderClaim(b -> b.noteFolder = "Elsewhere/새 폴더"), null, null, false);
        folderCase(c, "catalog-folder-dotdot-rejected", dflt, task2Layout, List.of(), folderClaim(b -> b.noteFolder = "HamonSoft/../x"), null, null, false);
        folderCase(c, "catalog-folder-absolute-rejected", dflt, task2Layout, List.of(), folderClaim(b -> b.noteFolder = "/etc"), null, null, false);
        folderCase(c, "catalog-folder-drive-letter-rejected", dflt, task2Layout, List.of(), folderClaim(b -> b.noteFolder = "C:/x"), null, null, false);
        folderCase(c, "catalog-folder-forbidden-character-rejected", dflt, task2Layout, List.of(), folderClaim(b -> b.noteFolder = "a/b*c"), null, null, false);
        folderCase(c, "catalog-folder-only-slash-rejected", dflt, task2Layout, List.of(), folderClaim(b -> b.noteFolder = "///"), null, null, false);
        folderCase(c, "catalog-folder-blank-falls-through-to-alias", dflt, List.of(), List.of(), folderClaim(b -> b.noteFolder = "   "), null, null, false);

        // ---- claude가 고른다 (Task 2의 close-folder-prompt.txt와 같은 후보 셋·같은 작업)
        folderCase(c, "claude-picks-a-candidate", dflt, task2Layout, List.of(), plain, 0, "HamonSoft/alpha/sub\n", true);
        assertThat(c.expected("resolve/claude-picks-a-candidate").get("prompt").asText())
                .isEqualTo(Files.readString(WorkerRsContractTest.DIR.resolve("close-folder-prompt.txt"), StandardCharsets.UTF_8));
        folderCase(c, "claude-picks-without-usage", dflt, task2Layout, List.of(), plain, 0, "HamonSoft/beta", false);
        folderCase(c, "answer-in-backticks", dflt, task2Layout, List.of(), plain, 0, "`HamonSoft/beta`", true);
        folderCase(c, "answer-in-quotes", dflt, task2Layout, List.of(), plain, 0, "\"HamonSoft/beta\"", true);
        folderCase(c, "answer-bullet", dflt, task2Layout, List.of(), plain, 0, "- HamonSoft/beta", true);
        folderCase(c, "answer-star-bullet", dflt, task2Layout, List.of(), plain, 0, "* HamonSoft/beta", true);
        folderCase(c, "answer-dot-bullet", dflt, task2Layout, List.of(), plain, 0, "• HamonSoft/beta", true);
        folderCase(c, "answer-numbered-dot", dflt, task2Layout, List.of(), plain, 0, "1. HamonSoft/beta", true);
        folderCase(c, "answer-numbered-paren", dflt, task2Layout, List.of(), plain, 0, "2) HamonSoft/beta", true);
        folderCase(c, "answer-trailing-slash", dflt, task2Layout, List.of(), plain, 0, "HamonSoft/beta/", true);
        folderCase(c, "answer-trailing-punctuation", dflt, task2Layout, List.of(), plain, 0, "HamonSoft/beta.", true);
        folderCase(c, "answer-trailing-sentence-marks", dflt, task2Layout, List.of(), plain, 0, "HamonSoft/beta ;,:。", true);
        folderCase(c, "answer-backslashes", dflt, task2Layout, List.of(), plain, 0, "HamonSoft\\alpha\\sub", true);
        folderCase(c, "answer-different-case", dflt, task2Layout, List.of(), plain, 0, "hamonsoft/ALPHA/Sub", true);
        folderCase(c, "answer-surrounded-by-spaces", dflt, task2Layout, List.of(), plain, 0, "   HamonSoft/alpha   \n", true);
        folderCase(c, "answer-in-code-fence", dflt, task2Layout, List.of(), plain, 0, "```\nHamonSoft/alpha\n```", true);
        folderCase(c, "answer-after-preamble-line", dflt, task2Layout, List.of(), plain, 0, "가장 관련 있는 폴더는 아래입니다.\nHamonSoft/beta\n", true);
        folderCase(c, "answer-crlf-lines", dflt, task2Layout, List.of(), plain, 0, "설명\r\nHamonSoft/beta\r\n", true);
        folderCase(c, "answer-same-candidate-twice-is-one-match", dflt, task2Layout, List.of(), plain, 0, "HamonSoft/beta\n- HamonSoft/beta/\n", true);
        folderCase(c, "answer-two-different-candidates-falls-back-to-alias", dflt, task2Layout, List.of(), plain, 0, "HamonSoft/alpha\nHamonSoft/beta\n", true);
        folderCase(c, "answer-outside-candidates-falls-back-to-alias", dflt, task2Layout, List.of(), plain, 0, "HamonSoft/gamma", true);
        folderCase(c, "answer-none-falls-back-to-alias", dflt, task2Layout, List.of(), plain, 0, "NONE", true);
        folderCase(c, "answer-none-lowercase-with-period", dflt, task2Layout, List.of(), plain, 0, "none.", true);
        folderCase(c, "answer-empty-falls-back-to-alias", dflt, task2Layout, List.of(), plain, 0, "", true);
        folderCase(c, "answer-blank-lines-only", dflt, task2Layout, List.of(), plain, 0, "\n  \n", true);
        folderCase(c, "answer-null-stdout", dflt, task2Layout, List.of(), plain, 0, null, true);
        folderCase(c, "answer-prefix-of-a-candidate-does-not-match", dflt, task2Layout, List.of(), plain, 0, "HamonSoft/alp", true);
        folderCase(c, "answer-nfd-korean-matches-nfc-candidate", dflt, List.of("HamonSoft/한글폴더"), List.of(), plain, 0,
                java.text.Normalizer.normalize("HamonSoft/한글폴더", java.text.Normalizer.Form.NFD), true);
        folderCase(c, "answer-nfc-korean-matches", dflt, List.of("HamonSoft/한글폴더"), List.of(), plain, 0, "HamonSoft/한글폴더", true);
        folderCase(c, "answer-root-itself-is-not-a-candidate", dflt, task2Layout, List.of(), plain, 0, "HamonSoft", true);

        // ---- claude 실패
        folderCase(c, "claude-exit-nonzero", dflt, task2Layout, List.of(), plain, 1, "rate limited", true);
        folderCase(c, "claude-exit-nonzero-masks-credentials", dflt, task2Layout, List.of(), plain, 2,
                "fatal: https://oauth2:glpat-FAKEFAKEFAKEFAKEFAKE@gitlab.example.test/x denied", false);
        folderCase(c, "claude-exit-nonzero-output-cut-at-300", dflt, task2Layout, List.of(), plain, 3, "가".repeat(500), true);
        folderCase(c, "claude-exit-nonzero-null-stdout", dflt, task2Layout, List.of(), plain, 4, null, false);
        folderCase(c, "claude-exit-nonzero-credentials-cut-in-half-at-300", dflt, task2Layout, List.of(), plain, 5,
                "a".repeat(290) + "https://user:secret@host", false);

        // ---- 후보 만들기: 2단계까지·정렬·숨김 폴더·파일 제외
        folderCase(c, "candidates-sorted-two-levels-hidden-and-files-excluded", dflt,
                List.of("HamonSoft/Zeta", "HamonSoft/alpha", "HamonSoft/alpha/deep", "HamonSoft/alpha/deep/deeper", "HamonSoft/가나",
                        "HamonSoft/.obsidian", "HamonSoft/.obsidian/x", "HamonSoft/alpha/.hidden", "HamonSoft/netisMaker", "HamonSoft/with space"),
                List.of("HamonSoft/readme.md", "HamonSoft/alpha/note.md"), plain, 0, "HamonSoft/alpha/deep", true);
        folderCase(c, "other-top-level-folders-are-not-candidates", dflt,
                List.of("HamonSoft/alpha", "Other/beta", "Personal"), List.of(), plain, 0, "Other/beta", true);
        folderCase(c, "custom-note-folder-property-root", "Notes/projects/main", List.of("Notes/x", "Notes/x/y", "HamonSoft/alpha"), List.of(),
                plain, 0, "Notes/x/y", true);
        folderCase(c, "note-folder-property-without-slash-is-its-own-root", "Vault", List.of("Vault/one"), List.of(), plain, 0, "Vault/one", true);

        // ---- 후보 0개 → 별칭 폴더(기록, claude 안 부름)
        folderCase(c, "no-candidates-alias-folder", dflt, List.of(), List.of(), plain, null, null, false);
        folderCase(c, "root-exists-but-empty", dflt, List.of("HamonSoft"), List.of(), plain, null, null, false);
        folderCase(c, "root-has-only-files-and-hidden-folders", dflt, List.of("HamonSoft/.git"), List.of("HamonSoft/a.md"), plain, null, null, false);

        // ---- 별칭 처리
        folderCase(c, "alias-special-characters-become-dashes", dflt, List.of(), List.of(), folderClaim(b -> b.repoAlias = "a/b\\c:d*e?f\"g<h>i|j#k^l[m]n"), null, null, false);
        folderCase(c, "alias-spaces-kept-edges-trimmed", dflt, List.of(), List.of(), folderClaim(b -> b.repoAlias = "  내 위젯 서비스  "), null, null, false);
        folderCase(c, "alias-leading-and-trailing-dots-trimmed", dflt, List.of(), List.of(), folderClaim(b -> b.repoAlias = "..a.b.."), null, null, false);
        folderCase(c, "alias-only-dots-means-no-alias", dflt, List.of(), List.of(), folderClaim(b -> b.repoAlias = "..."), null, null, false);
        folderCase(c, "alias-blank-means-no-alias", dflt, task2Layout, List.of(), folderClaim(b -> b.repoAlias = "   "), null, null, false);
        folderCase(c, "alias-null-means-no-alias", dflt, task2Layout, List.of(), folderClaim(b -> b.repoAlias = null), null, null, false);
        folderCase(c, "alias-null-custom-note-folder-property", "Notes/projects/main", List.of("Notes/x"), List.of(), folderClaim(b -> b.repoAlias = null), null, null, false);
        folderCase(c, "alias-under-custom-root", "Notes/projects/main", List.of(), List.of(), plain, null, null, false);
        folderCase(c, "alias-fallback-after-claude-none-uses-root", "Notes/projects/main", List.of("Notes/x"), List.of(), plain, 0, "NONE", true);
        folderCase(c, "alias-nbsp-edges-are-not-trimmed-by-the-regex-but-kept", dflt, List.of(), List.of(), folderClaim(b -> b.repoAlias = "\u00a0a\u00a0"), null, null, false);
        folderCase(c, "no-close-context-means-no-alias", dflt, task2Layout, List.of(), claim(t -> { }, null), null, null, false);

        // ---- 프롬프트 재료: 자격증명은 가려서, null은 빈 칸
        folderCase(c, "prompt-masks-credentials-in-description", dflt, task2Layout, List.of(),
                folderClaim(b -> b.repoDescription = "https://oauth2:secretpw@gitlab.example.test/x 에서 가져옴"), 0, "NONE", false);
        folderCase(c, "prompt-null-description-and-title", dflt, task2Layout, List.of(), claim(t -> {
            ReflectionTestUtils.setField(t, "title", null);
        }, context(b -> b.repoDescription = null)), 0, "NONE", false);

        // ---- 공용 레포(noteFolderPerTask, 스펙 2026-12-09): 종료마다 작업을 보고 고른다 — 카탈로그 값은 대체값, 기록하지 않는다
        String fb = "HamonSoft/fallback";
        JsonNode ptCatalog = perTaskClaim(t -> { }, b -> b.noteFolder = fb);
        JsonNode ptPlain = perTaskClaim(t -> { }, b -> { });
        folderCase(c, "per-task-claude-picks-a-candidate-over-the-catalog-folder", dflt, task2Layout, List.of(), ptCatalog, 0, "HamonSoft/beta\n", true);
        assertThat(c.expected("resolve/per-task-claude-picks-a-candidate-over-the-catalog-folder").get("record").asBoolean()).isFalse();
        folderCase(c, "per-task-picks-without-usage", dflt, task2Layout, List.of(), ptCatalog, 0, "`HamonSoft/alpha/sub`", false);
        folderCase(c, "per-task-none-falls-back-to-the-catalog-folder", dflt, task2Layout, List.of(), ptCatalog, 0, "NONE", true);
        folderCase(c, "per-task-catalog-folder-is-normalized-as-the-fallback", dflt, task2Layout, List.of(),
                perTaskClaim(t -> { }, b -> b.noteFolder = "  HamonSoft\\fallback/ "), 0, "NONE", true);
        folderCase(c, "per-task-blank-catalog-folder-falls-through-to-the-alias", dflt, task2Layout, List.of(),
                perTaskClaim(t -> { }, b -> b.noteFolder = "   "), 0, "NONE", true);
        folderCase(c, "per-task-none-without-catalog-falls-back-to-the-alias-folder-not-recorded", dflt, task2Layout, List.of(), ptPlain, 0, "NONE", true);
        folderCase(c, "per-task-none-without-catalog-or-alias-falls-back-to-the-default", dflt, task2Layout, List.of(),
                perTaskClaim(t -> { }, b -> b.repoAlias = null), 0, "NONE", true);
        folderCase(c, "per-task-answer-outside-candidates-falls-back", dflt, task2Layout, List.of(), ptCatalog, 0, "HamonSoft/gamma", true);
        folderCase(c, "per-task-two-candidates-fall-back", dflt, task2Layout, List.of(), ptCatalog, 0, "HamonSoft/alpha\nHamonSoft/beta\n", true);
        folderCase(c, "per-task-empty-answer-falls-back", dflt, task2Layout, List.of(), ptCatalog, 0, "", true);
        folderCase(c, "per-task-null-answer-falls-back", dflt, task2Layout, List.of(), ptCatalog, 0, null, false);

        // NEW: 루트 아래 새 폴더
        folderCase(c, "per-task-new-folder-under-the-root", dflt, task2Layout, List.of(), ptCatalog, 0, "NEW: 제주도청 공공와이파이\n", true);
        assertThat(c.expected("resolve/per-task-new-folder-under-the-root").get("folder").asText()).isEqualTo("HamonSoft/제주도청 공공와이파이");
        folderCase(c, "per-task-new-lowercase-with-space-before-the-colon-and-a-trailing-period", dflt, task2Layout, List.of(), ptCatalog, 0, "new :  제주도청 .", true);
        folderCase(c, "per-task-new-in-a-bullet-and-backticks", dflt, task2Layout, List.of(), ptCatalog, 0, "- `NEW: 한글폴더`", true);
        folderCase(c, "per-task-new-inside-a-code-fence", dflt, task2Layout, List.of(), ptCatalog, 0, "```\nNEW: 코드펜스\n```", true);
        folderCase(c, "per-task-new-name-of-an-existing-top-level-folder-reuses-it", dflt, task2Layout, List.of(), ptCatalog, 0, "NEW: BETA", true);
        folderCase(c, "per-task-new-name-of-an-existing-nested-folder-reuses-it", dflt, task2Layout, List.of(), ptCatalog, 0, "NEW: sub", true);
        folderCase(c, "per-task-new-nfd-korean-name-reuses-the-nfc-folder", dflt, List.of("HamonSoft/한글폴더"), List.of(), ptCatalog, 0,
                "NEW: " + java.text.Normalizer.normalize("한글폴더", java.text.Normalizer.Form.NFD), true);
        folderCase(c, "per-task-new-name-shared-by-two-folders-falls-back", dflt, List.of("HamonSoft/a", "HamonSoft/a/x", "HamonSoft/b", "HamonSoft/b/x"),
                List.of(), ptCatalog, 0, "NEW: x", true);
        folderCase(c, "per-task-new-name-with-a-slash-falls-back", dflt, task2Layout, List.of(), ptCatalog, 0, "NEW: a/b", true);
        folderCase(c, "per-task-new-name-with-a-backslash-falls-back", dflt, task2Layout, List.of(), ptCatalog, 0, "NEW: a\\b", true);
        folderCase(c, "per-task-new-name-of-61-units-falls-back", dflt, task2Layout, List.of(), ptCatalog, 0, "NEW: " + "가".repeat(61), true);
        folderCase(c, "per-task-new-name-of-60-units-is-kept", dflt, task2Layout, List.of(), ptCatalog, 0, "NEW: " + "가".repeat(60), true);
        folderCase(c, "per-task-new-name-with-path-characters-uses-dashes", dflt, task2Layout, List.of(), ptCatalog, 0, "NEW: 제주: 공공?#[x]", true);
        folderCase(c, "per-task-new-with-only-dots-falls-back", dflt, task2Layout, List.of(), ptCatalog, 0, "NEW: ...", true);
        folderCase(c, "per-task-new-colon-only-falls-back", dflt, task2Layout, List.of(), ptCatalog, 0, "NEW:", true);
        folderCase(c, "per-task-two-different-new-names-fall-back", dflt, task2Layout, List.of(), ptCatalog, 0, "NEW: a\nNEW: b\n", true);
        folderCase(c, "per-task-the-same-new-name-twice-is-one-name", dflt, task2Layout, List.of(), ptCatalog, 0, "NEW: a\nNEW: a\n", true);
        folderCase(c, "per-task-a-candidate-wins-over-a-new-line", dflt, task2Layout, List.of(), ptCatalog, 0, "NEW: x\nHamonSoft/alpha\n", true);
        folderCase(c, "per-task-new-name-starting-with-a-no-break-space-is-kept", dflt, task2Layout, List.of(), ptCatalog, 0, "NEW: abc", true);
        folderCase(c, "per-task-new-name-with-a-line-separator-falls-back", dflt, task2Layout, List.of(), ptCatalog, 0, "NEW: a b", true);

        // claude 실패·후보 없음·카탈로그 값 오류 — 종료를 멈추지 않고 대체 폴더(카탈로그 값이 틀린 것만 종료실패)
        folderCase(c, "per-task-claude-exit-nonzero-falls-back-with-usage", dflt, task2Layout, List.of(), ptCatalog, 1, "rate limited", true);
        folderCase(c, "per-task-claude-exit-nonzero-without-usage-falls-back-to-the-alias", dflt, task2Layout, List.of(), ptPlain, 2, null, false);
        folderCase(c, "per-task-no-candidates-falls-back-without-claude", dflt, List.of(), List.of(), ptCatalog, null, null, false);
        folderCase(c, "per-task-no-candidates-and-no-catalog-use-the-alias-without-claude", dflt, List.of(), List.of(), ptPlain, null, null, false);
        folderCase(c, "per-task-invalid-catalog-folder-is-rejected-without-claude", dflt, task2Layout, List.of(),
                perTaskClaim(t -> { }, b -> b.noteFolder = "HamonSoft/../x"), null, null, false);

        // 프롬프트: 작업 제목·설명·계획 앞부분(설명 1000·계획 1500 UTF-16 단위로 자름), 자격증명은 가림, null은 빈 칸
        folderCase(c, "per-task-prompt-has-the-task-description-and-plan", dflt, task2Layout, List.of(), ptCatalog, 0, "NONE", false);
        assertThat(c.expected("resolve/per-task-prompt-has-the-task-description-and-plan").get("prompt").asText())
                .isEqualTo(Files.readString(WorkerRsContractTest.DIR.resolve("close-folder-prompt-per-task.txt"), StandardCharsets.UTF_8));
        folderCase(c, "per-task-prompt-cuts-a-long-description-and-plan", dflt, task2Layout, List.of(),
                perTaskClaim(t -> ReflectionTestUtils.setField(t, "description", "가".repeat(1200)), b -> b.plan = "나".repeat(1600)), 0, "NONE", false);
        folderCase(c, "per-task-prompt-keeps-a-description-and-plan-exactly-at-the-limit", dflt, task2Layout, List.of(),
                perTaskClaim(t -> ReflectionTestUtils.setField(t, "description", "가".repeat(1000)), b -> b.plan = "나".repeat(1500)), 0, "NONE", false);
        folderCase(c, "per-task-prompt-one-unit-over-the-limit-is-cut", dflt, task2Layout, List.of(),
                perTaskClaim(t -> ReflectionTestUtils.setField(t, "description", "가".repeat(1001)), b -> b.plan = "나".repeat(1501)), 0, "NONE", false);
        folderCase(c, "per-task-prompt-drops-a-surrogate-pair-split-by-the-cut", dflt, task2Layout, List.of(),
                perTaskClaim(t -> ReflectionTestUtils.setField(t, "description", "a".repeat(999) + "😀b"), b -> b.plan = "c".repeat(1499) + "😀d"), 0, "NONE", false);
        folderCase(c, "per-task-prompt-keeps-a-surrogate-pair-that-ends-at-the-limit", dflt, task2Layout, List.of(),
                perTaskClaim(t -> ReflectionTestUtils.setField(t, "description", "a".repeat(998) + "😀b"), b -> b.plan = "c".repeat(1498) + "😀d"), 0, "NONE", false);
        folderCase(c, "per-task-prompt-strips-edge-whitespace-and-masks-credentials", dflt, task2Layout, List.of(),
                perTaskClaim(t -> ReflectionTestUtils.setField(t, "description", "  \n https://oauth2:secretpw@gitlab.example.test/x 에서 가져옴 \n\n"),
                        b -> b.plan = "\n\n## 계획\nhttps://user:pw@host/y  \n"), 0, "NONE", false);
        folderCase(c, "per-task-prompt-null-and-blank-fields-are-empty", dflt, task2Layout, List.of(),
                perTaskClaim(t -> {
                    ReflectionTestUtils.setField(t, "title", null);
                    ReflectionTestUtils.setField(t, "description", null);
                }, b -> {
                    b.plan = "  \n ";
                    b.repoAlias = null;
                    b.repoDescription = null;
                }), 0, "NONE", false);

        check("close-folder.json", c, 108);
        JsonNode picked = c.expected("resolve/claude-picks-a-candidate");
        assertThat(picked.get("folder").asText()).isEqualTo("HamonSoft/alpha/sub");
        assertThat(picked.get("record").asBoolean()).isTrue();
        assertThat(picked.get("model").asText()).isEqualTo("sonnet");
        assertThat(picked.get("timeoutSeconds").asLong()).isEqualTo(120L).isEqualTo(PICK_TIMEOUT_SECONDS);
        assertThat(c.expected("resolve/catalog-folder-used-as-is").get("claudeCalled").asBoolean()).isFalse();
        assertThat(c.expected("resolve/no-candidates-alias-folder").get("folder").asText()).isEqualTo("HamonSoft/widgets");
        assertThat(c.expected("resolve/alias-null-means-no-alias").get("folder").asText()).isEqualTo(dflt);
        assertThat(c.expected("resolve/alias-null-means-no-alias").get("record").asBoolean()).isFalse();
    }

    // ================= close-never-deployed.json · close-usage-sum.json =================

    @Test
    void closeNeverDeployedCases() throws Exception {
        Cases c = new Cases();
        OffsetDateTime at = OffsetDateTime.of(2026, 12, 1, 12, 0, 0, 0, ZoneOffset.UTC);
        Object[][] rows = {
                {"url-and-time-absent", null, null, true},
                {"url-present", "https://task-9000001.example.test", null, false},
                {"time-present", null, at, false},
                {"both-present", "https://task-9000001.example.test", at, false},
                {"blank-url-is-still-present", "", null, false},
        };
        for (Object[] r : rows) {
            CloseContext ctx = context(b -> {
                b.deployUrl = (String) r[1];
                b.deployedAt = (OffsetDateTime) r[2];
            });
            Case k = c.add("neverDeployed", (String) r[0]).node("closeContext", api.valueToTree(ctx));
            boolean v = (Boolean) invokeStatic("TaskCloser", "neverDeployed", ctx);
            assertThat(v).isEqualTo((Boolean) r[3]);
            k.out(v);
        }
        Case none = c.add("neverDeployed", "no-close-context");
        none.in.putNull("closeContext");
        none.out((boolean) (Boolean) invokeStatic("TaskCloser", "neverDeployed", new Object[]{null}));
        assertThat(c.expected("neverDeployed/no-close-context").asBoolean()).isFalse();
        check("close-never-deployed.json", c, 6);
    }

    private static WorkerResultRequest.UsageReport report(String cost, Long in, Long out, Long cc, Long cr) {
        return new WorkerResultRequest.UsageReport(cost == null ? null : new BigDecimal(cost), in, out, cc, cr);
    }

    private ObjectNode reportJson(WorkerResultRequest.UsageReport u) {
        if (u == null) return null;
        ObjectNode o = obj();
        o.put("costUsd", u.costUsd() == null ? null : u.costUsd().toPlainString());
        o.put("inputTokens", u.inputTokens());
        o.put("outputTokens", u.outputTokens());
        o.put("cacheCreationTokens", u.cacheCreationTokens());
        o.put("cacheReadTokens", u.cacheReadTokens());
        return o;
    }

    @Test
    void closeUsageSumCases() throws Exception {
        Cases c = new Cases();
        WorkerResultRequest.UsageReport full1 = report("0.05", 1200L, 30L, 400L, 800L);
        WorkerResultRequest.UsageReport full2 = report("1.50", 90000L, 4000L, 0L, 12L);
        Object[][] sums = {
                {"both-null", null, null},
                {"first-null", null, full2},
                {"second-null", full1, null},
                {"both-full", full1, full2},
                {"scale-is-the-larger-scale", report("0.10", 1L, 1L, 1L, 1L), report("0.2000", 2L, 2L, 2L, 2L)},
                {"decimal-sum-is-exact", report("0.1", null, null, null, null), report("0.2", null, null, null, null)},
                {"nulls-in-first-take-second", report(null, null, null, null, null), full2},
                {"nulls-in-second-take-first", full1, report(null, null, null, null, null)},
                {"mixed-nulls-per-field", report("1", null, 5L, null, 7L), report(null, 2L, null, 3L, 8L)},
                {"both-all-null-fields-stays-a-report", report(null, null, null, null, null), report(null, null, null, null, null)},
                {"zero-costs", report("0", 0L, 0L, 0L, 0L), report("0.00", 0L, 0L, 0L, 0L)},
                {"large-tokens-exceed-int", report("1", 3_000_000_000L, 3_000_000_000L, 0L, 0L), report("1", 3_000_000_000L, 1L, 0L, 0L)},
                {"negative-values-add-too", report("-0.5", -1L, 0L, 0L, 0L), report("0.75", 5L, 0L, 0L, 0L)},
        };
        for (Object[] s : sums) {
            WorkerResultRequest.UsageReport a = (WorkerResultRequest.UsageReport) s[1];
            WorkerResultRequest.UsageReport b = (WorkerResultRequest.UsageReport) s[2];
            Case k = c.add("sum", (String) s[0]);
            k.in.set("a", a == null ? api.nullNode() : reportJson(a));
            k.in.set("b", b == null ? api.nullNode() : reportJson(b));
            WorkerResultRequest.UsageReport r = (WorkerResultRequest.UsageReport) invokeStatic("TaskCloser", "sum", a, b);
            k.out(r == null ? api.nullNode() : reportJson(r));
        }
        assertThat(c.expected("sum/decimal-sum-is-exact").get("costUsd").asText()).isEqualTo("0.3");
        assertThat(c.expected("sum/scale-is-the-larger-scale").get("costUsd").asText()).isEqualTo("0.3000");
        assertThat(c.expected("sum/both-null").isNull()).isTrue();

        // ClaudeExecAdapter.Usage → UsageReport
        Case none = c.add("usageOf", "null");
        none.in.putNull("usage");
        none.out(api.nullNode());
        assertThat(invokeStatic("TaskCloser", "usageOf", new Object[]{null})).isNull();
        ClaudeExecAdapter.Usage u = new ClaudeExecAdapter.Usage(new BigDecimal("0.0500"), 1200L, 30L, 400L, 800L);
        Case some = c.add("usageOf", "all-fields");
        some.in.set("usage", usageJson(u));
        some.out(reportJson((WorkerResultRequest.UsageReport) invokeStatic("TaskCloser", "usageOf", u)));
        assertThat(c.expected("usageOf/all-fields").get("costUsd").asText()).isEqualTo("0.0500");

        check("close-usage-sum.json", c, 15);
    }

    // ================= artifact-pick.json =================

    private record Probe(int exit, String stdout) {}

    private static Probe probe(JsonNode n) {
        return n == null || n.isNull() ? null : new Probe(n.get("exit").asInt(), n.get("stdout").isNull() ? null : n.get("stdout").asText());
    }

    /** docker CLI seam(패키지 비공개 인터페이스)을 프록시로 만든 가짜 — 부른 인자를 기록하고 입력에 적은 대로 답한다. */
    private static final class FakeDocker {
        final List<List<String>> calls = new ArrayList<>();
        Probe inspect;
        Probe bundle;
        Probe search;

        Object proxy() throws ClassNotFoundException {
            Class<?> iface = Class.forName(WD + "ArtifactPublisher$Docker");
            return Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, (p, m, a) -> {
                @SuppressWarnings("unchecked") List<String> args = new ArrayList<>((List<String>) a[0]);
                calls.add(args);
                Probe r;
                if (args.contains("inspect")) r = inspect;
                else if (args.contains("-mindepth")) r = bundle;
                else if (args.contains("-name")) r = search;
                else throw new AssertionError("예상 밖 docker 호출: " + args);
                if (r == null) throw new AssertionError("답을 정해 두지 않은 docker 호출: " + args);
                return new ProcessRunner.Result(r.exit(), r.stdout());
            });
        }
    }

    private Object publisher(FakeDocker docker, ArtifactProperties cfg) throws Exception {
        Class<?> docIface = Class.forName(WD + "ArtifactPublisher$Docker");
        Constructor<?> ctor = Class.forName(WD + "ArtifactPublisher").getDeclaredConstructor(
                Class.forName(WD + "WorkerProperties"), ArtifactProperties.class, Class.forName(WD + "WorkerHttpClient"), docIface);
        ctor.setAccessible(true);
        return ctor.newInstance(null, cfg, null, docker.proxy());
    }

    /** private 메서드 호출 — 던진 예외(ArtifactException)는 그대로 꺼내 돌려준다. */
    private static Object callPrivate(Object target, String name, Object... args) throws Exception {
        for (Method m : target.getClass().getDeclaredMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == args.length) {
                m.setAccessible(true);
                try {
                    return m.invoke(target, args);
                } catch (InvocationTargetException e) {
                    if (e.getCause() instanceof Exception ex) throw ex;
                    throw e;
                }
            }
        }
        throw new NoSuchMethodException(name);
    }

    private ObjectNode probeJson(Probe p) {
        if (p == null) return null;
        ObjectNode o = obj();
        o.put("exit", p.exit());
        o.put("stdout", p.stdout());
        return o;
    }

    private void pickCase(Cases c, String name, JsonNode claim, List<String> searchDirs, Probe bundle, Probe search) throws Exception {
        Case k = c.add("resolvePath", name).str("image", IMAGE).node("task", claim);
        k.in.set("searchDirs", searchDirs == null ? api.nullNode() : api.valueToTree(searchDirs));
        k.in.set("bundleProbe", bundle == null ? api.nullNode() : probeJson(bundle));
        k.in.set("searchProbe", search == null ? api.nullNode() : probeJson(search));
        FakeDocker docker = new FakeDocker();
        docker.bundle = bundle;
        docker.search = search;
        Object pub = publisher(docker, new ArtifactProperties(searchDirs, null, null));
        WorkerTaskResponse task = api.treeToValue(claim, WorkerTaskResponse.class);
        ObjectNode expected = obj();
        try {
            expected.put("path", (String) callPrivate(pub, "resolvePath", task, IMAGE));
        } catch (Exception e) {
            assertThat(e.getClass().getSimpleName()).isEqualTo("ArtifactException");
            expected.put("error", e.getMessage());
        }
        ArrayNode calls = expected.putArray("dockerCalls");
        for (List<String> call : docker.calls) calls.add(api.valueToTree(call));
        k.out(expected);
    }

    private JsonNode artifactClaim(String path, Consumer<Task> tweak) {
        return exact.valueToTree(WorkerTaskResponse.forClose(closeTask(tweak), context(b -> { }), path == null ? null : new CloseArtifactSpec(path)));
    }

    @Test
    void artifactPickCases() throws Exception {
        Cases c = new Cases();
        JsonNode plain = artifactClaim(null, t -> { });
        String dir = "/opt/netis-artifact";
        Probe none = new Probe(0, "");
        Probe noDir = new Probe(1, "find: '/opt/netis-artifact': No such file or directory\n");

        // ---- 카탈로그 경로
        pickCase(c, "catalog-path", artifactClaim("/app/build/widgets.war", t -> { }), null, null, null);
        pickCase(c, "catalog-path-trimmed", artifactClaim("  /app/build/widgets.jar \n", t -> { }), null, null, null);
        pickCase(c, "catalog-path-uppercase-extension", artifactClaim("/app/Widgets.WAR", t -> { }), null, null, null);
        pickCase(c, "catalog-path-tar-gz", artifactClaim("/data/out.tar.gz", t -> { }), null, null, null);
        pickCase(c, "catalog-path-tgz", artifactClaim("/data/out.tgz", t -> { }), null, null, null);
        pickCase(c, "catalog-path-zip", artifactClaim("/data/out.zip", t -> { }), null, null, null);
        pickCase(c, "catalog-path-extension-not-allowed", artifactClaim("/app/readme.txt", t -> { }), null, null, null);
        pickCase(c, "catalog-path-no-extension", artifactClaim("/app/widgets", t -> { }), null, null, null);
        pickCase(c, "catalog-path-gz-alone-is-not-allowed", artifactClaim("/app/out.gz", t -> { }), null, null, null);
        pickCase(c, "catalog-path-extension-must-follow-a-dot", artifactClaim("/app/outzip", t -> { }), null, null, null);
        pickCase(c, "catalog-path-blank-falls-through-to-folder-probe", artifactClaim("   ", t -> { }), null,
                new Probe(0, dir + "/bundle.zip\n"), null);

        // ---- 납품 폴더 /opt/netis-artifact
        pickCase(c, "bundle-folder-one-file", plain, null, new Probe(0, dir + "/widgets-bundle.zip\n"), null);
        pickCase(c, "bundle-folder-one-file-extra-whitespace-and-blank-lines", plain, null,
                new Probe(0, "\n  " + dir + "/widgets-bundle.zip  \r\n\n"), null);
        pickCase(c, "bundle-folder-two-files", plain, null, new Probe(0, dir + "/b.zip\n" + dir + "/a.zip\n"), null);
        pickCase(c, "bundle-folder-duplicate-lines-count-once", plain, null, new Probe(0, dir + "/a.zip\n" + dir + "/a.zip\n"), null);
        pickCase(c, "bundle-folder-wins-over-war-search", plain, null, new Probe(0, dir + "/delivery.zip\n"),
                new Probe(0, "/usr/local/tomcat/webapps/ROOT.war\n"));
        pickCase(c, "bundle-folder-file-with-disallowed-extension", plain, null, new Probe(0, dir + "/readme.txt\n"), null);
        pickCase(c, "bundle-folder-lines-outside-the-folder-are-ignored", plain, null,
                new Probe(0, "/opt/other/x.zip\n" + dir + "x.zip\n" + dir + "/only.jar\n"), null);
        pickCase(c, "bundle-folder-error-noise-line-is-ignored", plain, null,
                new Probe(0, "find: warning: something\n" + dir + "/only.jar\n"), null);
        pickCase(c, "bundle-folder-nonzero-exit-with-a-file-still-counts", plain, null, new Probe(1, dir + "/only.jar\n"), null);
        pickCase(c, "bundle-folder-path-with-spaces", plain, null, new Probe(0, dir + "/my delivery.zip\n"), null);

        // ---- 폴더 없음·find 없음 → WAR·JAR 검색
        pickCase(c, "no-bundle-folder-then-one-war", plain, null, noDir, new Probe(0, "/usr/local/tomcat/webapps/ROOT.war\n"));
        pickCase(c, "empty-bundle-folder-then-one-jar", plain, null, none, new Probe(0, "/app/app.jar\n"));
        pickCase(c, "find-missing-in-image-then-one-war", plain, null,
                new Probe(127, "docker: Error response from daemon: OCI runtime create failed: exec: \"find\": executable file not found in $PATH: unknown\n"),
                new Probe(0, "/usr/local/tomcat/webapps/ROOT.war\n"));
        pickCase(c, "no-such-file-message-is-case-insensitive", plain, null, new Probe(1, "FIND: X: NO SUCH FILE OR DIRECTORY"),
                new Probe(0, "/app/a.jar\n"));
        pickCase(c, "search-two-candidates", plain, null, none,
                new Probe(0, "/usr/local/tomcat/webapps/ROOT.war\n/app/app.jar\n"));
        pickCase(c, "search-no-candidates", plain, null, none, new Probe(0, ""));
        pickCase(c, "search-candidates-with-other-extensions-and-noise-ignored", plain, null, none,
                new Probe(1, "find: '/app': No such file or directory\n/app/a.zip\n/app/b.WAR\nrelative/c.jar\n/app/d.jar\n"));
        pickCase(c, "search-duplicate-lines-count-once", plain, null, none, new Probe(0, "/app/a.jar\n/app/a.jar\n"));
        pickCase(c, "search-nonzero-exit-is-ignored", plain, null, none, new Probe(2, "/app/a.war\n"));
        pickCase(c, "search-null-stdout", plain, null, none, new Probe(0, null));
        pickCase(c, "search-custom-dirs", plain, List.of(" /srv/a ", "", "/srv/b"), none, new Probe(0, "/srv/a/x.war\n"));
        pickCase(c, "search-custom-dirs-blank-means-defaults", plain, List.of("  ", ""), none, new Probe(0, "/app/x.war\n"));

        // ---- 납품 폴더 확인 자체가 실패(데몬·ssh) → 마무리하지 않고 재시도 안내
        pickCase(c, "bundle-probe-daemon-error", plain, null,
                new Probe(125, "Cannot connect to the Docker daemon at tcp://192.0.2.10:2375. Is the docker daemon running?\n"), null);
        pickCase(c, "bundle-probe-error-with-credentials-masked", plain, null,
                new Probe(1, "error pulling https://user:secretpw@registry.example.test/v2/ failed"), null);
        pickCase(c, "bundle-probe-error-output-cut-to-last-300", plain, null, new Probe(125, "x".repeat(250) + "y".repeat(250)), null);
        pickCase(c, "bundle-probe-error-without-output", plain, null, new Probe(125, ""), null);
        pickCase(c, "bundle-probe-error-null-output", plain, null, new Probe(125, null), null);
        pickCase(c, "bundle-probe-error-whitespace-collapsed", plain, null, new Probe(1, "line one\n\n   line   two\t three\n"), null);

        // ---- 이미지 확인(inspect)
        for (Object[] r : new Object[][]{
                {"inspect-ok", 0, "sha256:abc\n"},
                {"inspect-no-such-image", 1, "Error: No such image: netis-task-9000001:0123456\n"},
                {"inspect-no-such-object", 1, "Error: No such object: netis-task-9000001:0123456"},
                {"inspect-no-such-image-uppercase", 1, "ERROR: NO SUCH IMAGE"},
                {"inspect-daemon-down", 1, "Cannot connect to the Docker daemon at tcp://192.0.2.10:2375. Is the docker daemon running?"},
                {"inspect-failure-without-output", 1, ""},
                {"inspect-failure-null-output", 1, null},
                {"inspect-failure-whitespace-collapsed", 1, "a\n\n  b\t c "},
                {"inspect-failure-long-output-tail-300", 125, "p".repeat(400) + "q".repeat(100)},
                {"inspect-failure-masks-credentials", 1, "ssh://user:secretpw@host denied"},
                {"inspect-exit-zero-ignores-output", 0, "No such image"},
        }) {
            Case k = c.add("inspect", (String) r[0]).str("image", IMAGE);
            ObjectNode pj = k.in.putObject("probe");
            pj.put("exit", (Integer) r[1]);
            pj.put("stdout", (String) r[2]);
            FakeDocker docker = new FakeDocker();
            docker.inspect = new Probe((Integer) r[1], (String) r[2]);
            ObjectNode expected = obj();
            try {
                callPrivate(publisher(docker, new ArtifactProperties(null, null, null)), "inspect", IMAGE);
                expected.put("ok", true);
            } catch (Exception e) {
                assertThat(e.getClass().getSimpleName()).isEqualTo("ArtifactException");
                expected.put("error", e.getMessage());
            }
            ArrayNode calls = expected.putArray("dockerCalls");
            for (List<String> call : docker.calls) calls.add(api.valueToTree(call));
            k.out(expected);
        }

        // ---- 순수 함수: find 출력 읽기·파일 이름
        String[] bundleOutputs = {
                dir + "/a.zip\n" + dir + "/b.zip\n", "", dir + "/a.zip\r\n  \r\n", "find: 'x'\n" + dir + "/a.zip", dir + "/a.zip\n" + dir + "/a.zip\n",
                dir + "x\n" + dir + "/", "  " + dir + "/ spaced.zip \n"};
        for (int i = 0; i < bundleOutputs.length; i++) {
            Case k = c.add("bundleFiles", "output-" + (i + 1)).str("stdout", bundleOutputs[i]);
            k.out(api.valueToTree(invokeStatic("ArtifactPublisher", "bundleFiles", bundleOutputs[i])));
        }
        Case bn = c.add("bundleFiles", "null-output").str("stdout", null);
        bn.out(api.valueToTree(invokeStatic("ArtifactPublisher", "bundleFiles", new Object[]{null})));
        String[] candOutputs = {
                "/app/a.war\n/app/b.jar\n", "", "/app/a.WAR\n/app/b.JAR\n", "relative/a.war\n/app/b.jar\n", "/app/a.zip\n/app/a.war\n", "/app/a.war\r\n/app/a.war\r\n",
                "find: '/app': No such file or directory\n/app/ok.jar\n"};
        for (int i = 0; i < candOutputs.length; i++) {
            Case k = c.add("candidates", "output-" + (i + 1)).str("stdout", candOutputs[i]);
            k.out(api.valueToTree(invokeStatic("ArtifactPublisher", "candidates", candOutputs[i])));
        }
        Case cn = c.add("candidates", "null-output").str("stdout", null);
        cn.out(api.valueToTree(invokeStatic("ArtifactPublisher", "candidates", new Object[]{null})));
        String[] absentOutputs = {"find: '/opt/netis-artifact': No such file or directory", "NO SUCH FILE OR DIRECTORY", "exec: \"find\": executable file not found in $PATH",
                "Executable File Not Found", "Cannot connect to the Docker daemon", "", "no such image"};
        for (int i = 0; i < absentOutputs.length; i++) {
            Case k = c.add("bundleAbsent", "output-" + (i + 1)).str("stdout", absentOutputs[i]);
            k.out((boolean) (Boolean) invokeStatic("ArtifactPublisher", "bundleAbsent", absentOutputs[i]));
        }
        Case an = c.add("bundleAbsent", "null-output").str("stdout", null);
        an.out((boolean) (Boolean) invokeStatic("ArtifactPublisher", "bundleAbsent", new Object[]{null}));

        // fileName: {마지막 조각}-task-{id}-{sha7}.{확장자}
        Object[][] names = {
                {"github-repo-zip", "acme/widgets", null, FAKE_SHA, "/opt/netis-artifact/widgets-bundle.zip"},
                {"nested-gitlab-group", "acme/team/widgets-api.v2", "https://gitlab.example.test/acme/team/widgets-api.v2.git", FAKE_SHA, "/app/a.war"},
                {"uppercase-extension-lowercased", "acme/widgets", null, FAKE_SHA, "/app/A.WAR"},
                {"tar-gz", "acme/widgets", null, FAKE_SHA, "/data/out.tar.gz"},
                {"tgz", "acme/widgets", null, FAKE_SHA, "/data/out.TGZ"},
                {"jar", "acme/widgets", null, FAKE_SHA, "/app/app.jar"},
                {"repo-with-disallowed-characters", "acme/wid gets+x@1", null, FAKE_SHA, "/app/a.war"},
                {"repo-with-korean-name", "acme/위젯", null, FAKE_SHA, "/app/a.war"},
                {"repo-last-starts-with-dot", "acme/.github", null, FAKE_SHA, "/app/a.war"},
                {"repo-last-is-a-single-dot", "acme/.", null, FAKE_SHA, "/app/a.war"},
                {"repo-last-is-empty", "acme/", null, FAKE_SHA, "/app/a.war"},
                {"repo-last-is-over-100-chars", "acme/" + "r".repeat(130), null, FAKE_SHA, "/app/a.war"},
                {"repo-last-exactly-100-chars", "acme/" + "r".repeat(100), null, FAKE_SHA, "/app/a.war"},
                {"dot-name-prefixed-then-cut-at-100", "acme/." + "d".repeat(120), null, FAKE_SHA, "/app/a.war"},
                {"head-sha-null-is-latest", "acme/widgets", null, null, "/app/a.war"},
                {"short-head-sha-is-used-whole", "acme/widgets", null, "abc", "/app/a.war"},
                {"repo-without-slash", "widgets", null, FAKE_SHA, "/app/a.war"},
        };
        for (Object[] n : names) {
            String repo = (String) n[1];
            String gitUrl = (String) n[2];
            String sha = (String) n[3];
            WorkerTaskResponse task = WorkerTaskResponse.forClose(closeTask(t -> {
                ReflectionTestUtils.setField(t, "githubRepo", repo);
                t.setGitUrl(gitUrl);
                t.setHeadSha(sha);
            }), context(b -> { }));
            Case k = c.add("fileName", (String) n[0]).node("task", api.valueToTree(task)).str("path", (String) n[4]);
            k.out((String) invokeStatic("ArtifactPublisher", "fileName", task, n[4]));
        }

        check("artifact-pick.json", c, 70);
        assertThat(c.expected("resolvePath/bundle-folder-one-file").get("path").asText()).isEqualTo(dir + "/widgets-bundle.zip");
        assertThat(c.expected("resolvePath/bundle-folder-one-file").get("dockerCalls")).hasSize(1);
        assertThat(c.expected("resolvePath/catalog-path").get("dockerCalls")).isEmpty();
        assertThat(c.expected("resolvePath/bundle-folder-two-files").get("error").asText())
                .startsWith("산출물: /opt/netis-artifact/에 파일이 여러 개입니다").endsWith("(후보: /opt/netis-artifact/b.zip, /opt/netis-artifact/a.zip)");
        assertThat(c.expected("resolvePath/search-no-candidates").get("error").asText()).endsWith("(후보: 없음)");
        assertThat(c.expected("resolvePath/catalog-path-extension-not-allowed").get("error").asText())
                .isEqualTo("산출물: .war·.jar·.zip·.tar.gz·.tgz만 보관합니다: /app/readme.txt");
        assertThat(c.expected("fileName/github-repo-zip").asText()).isEqualTo("widgets-task-9000001-0123456.zip");
    }

    // ================= bare-token-mask.json =================

    @Test
    void bareTokenMaskCases() throws Exception {
        Cases c = new Cases();
        String gl = "glpat-FAKEFAKEFAKEFAKE";
        String gh = "ghp_FAKEFAKEFAKEFAKEFAKE";
        String pat = "github_pat_FAKEFAKEFAKEFAKEFAKE_1";
        String ant = "sk-ant-FAKEFAKEFAKEFAKE";
        Object[][] rows = {
                {"gitlab-token", "token " + gl + " end"},
                {"github-classic-token", "token " + gh + " end"},
                {"github-fine-grained-token", "token " + pat + " end"},
                {"anthropic-key", "key " + ant + " end"},
                {"all-four-in-a-sentence", "a " + gl + ", b " + gh + "; c " + pat + ". d " + ant + "!"},
                {"same-token-twice", gl + " " + gl},
                {"token-alone", gl},
                {"token-at-start-and-end", gh + " middle " + gh},
                {"gitlab-token-shortest-16", "glpat-" + "A".repeat(16)},
                {"gitlab-token-15-too-short", "glpat-" + "A".repeat(15)},
                {"gitlab-token-with-dash-and-underscore", "glpat-ab_cd-ef_gh-ij_kl-mn"},
                {"github-classic-shortest-20", "ghp_" + "A".repeat(20)},
                {"github-classic-19-too-short", "ghp_" + "A".repeat(19)},
                {"github-classic-underscore-is-not-a-token-char", "ghp_" + "A".repeat(10) + "_" + "B".repeat(10)},
                {"github-fine-grained-shortest-20", "github_pat_" + "A".repeat(20)},
                {"github-fine-grained-19-too-short", "github_pat_" + "A".repeat(19)},
                {"anthropic-shortest-16", "sk-ant-" + "A".repeat(16)},
                {"anthropic-15-too-short", "sk-ant-" + "A".repeat(15)},
                {"anthropic-with-dash-and-underscore", "sk-ant-api03-AbC_dEf-GhI_jKl-123"},
                {"token-glued-to-word-before", "x" + gh},
                {"token-glued-to-word-after", gh + "xyz and more"},
                {"token-followed-by-non-token-chars", gh + ")]}\"'"},
                {"token-prefix-case-matters", "GLPAT-FAKEFAKEFAKEFAKE GHP_FAKEFAKEFAKEFAKEFAKE SK-ANT-FAKEFAKEFAKEFAKE"},
                {"token-inside-json", "{\"token\":\"" + gl + "\",\"n\":1}"},
                {"token-inside-env-line", "GITLAB_TOKEN=" + gl + "\nANTHROPIC_API_KEY=" + ant},
                {"token-in-url-query", "https://gitlab.example.test/x?private_token=" + gl + "&a=1"},
                {"token-across-lines", gl + "\n" + gh + "\r\n" + ant},
                {"url-credentials-user-password", "git clone https://user:secretpw@gitlab.example.test/acme/widgets.git"},
                {"url-credentials-oauth2-with-token", "https://oauth2:" + gl + "@gitlab.example.test/acme/widgets.git"},
                {"url-credentials-oauth2-with-non-token-secret", "https://oauth2:abc123XYZ@gitlab.example.test/a.git"},
                {"url-credentials-http-and-ssh-schemes", "http://u:p@h/x ssh://git:pw@host/x.git"},
                {"url-user-only-is-not-credentials", "https://git@gitlab.example.test/acme/widgets.git"},
                {"url-without-scheme-is-not-masked", "user:secretpw@gitlab.example.test"},
                {"url-password-with-colon-stops-at-second-colon-group", "https://u:p:q@h/x"},
                {"url-password-ends-at-slash", "https://u:pw/ord@h/x"},
                {"url-empty-password", "https://u:@h/x"},
                {"url-empty-user", "https://:pw@h/x"},
                {"url-credentials-two-urls", "https://a:b@h1/x and https://c:d@h2/y"},
                {"url-credentials-then-bare-token", "https://u:pw@h/x " + gh},
                {"bare-token-in-url-password-is-masked-by-url-rule-first", "https://u:" + gh + "@h/x"},
                {"mixed-sentence", "clone https://oauth2:" + gl + "@gitlab.example.test/a.git 후 토큰 " + gh + " 로 push, 키 " + ant + " 는 쓰지 않음."},
                {"no-secrets", "아무 비밀도 없는 평범한 문장 glpat- ghp_ sk-ant- github_pat_ https://example.test/a"},
                {"empty", ""},
                {"korean-text-around-token", "토큰은" + gh + "입니다"},
        };
        for (Object[] r : rows) {
            maskCase(c, (String) r[0], (String) r[1]);
        }
        maskCase(c, "null", null);
        check("bare-token-mask.json", c, 40);
        assertThat(c.expected("mask/gitlab-token").get("both").asText()).isEqualTo("token *** end");
        assertThat(c.expected("mask/url-credentials-oauth2-with-token").get("both").asText()).isEqualTo("https://***@gitlab.example.test/acme/widgets.git");
        assertThat(c.expected("mask/url-credentials-oauth2-with-token").get("bareTokensOnly").asText())
                .isEqualTo("https://oauth2:***@gitlab.example.test/acme/widgets.git");
        assertThat(c.expected("mask/null").get("both").isNull()).isTrue();
    }

    /** 세 가지를 모두 적는다 — URL 자격증명만(GitRemotes.mask), 맨 토큰만, CloseNoteWriter가 쓰는 순서대로 둘 다. */
    private void maskCase(Cases c, String name, String text) {
        Case k = c.add("mask", name).str("text", text);
        ObjectNode o = obj();
        o.put("gitRemotesMask", GitRemotes.mask(text));
        o.put("bareTokensOnly", SecretMasks.maskBareTokens(text));
        o.put("both", SecretMasks.maskUrlAndTokens(text));
        assertThat(o.get("both").isNull() ? null : o.get("both").asText())
                .isEqualTo(SecretMasks.maskBareTokens(GitRemotes.mask(text)));
        k.out(o);
    }
}
