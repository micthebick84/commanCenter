package com.hamonsoft.netismaker.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hamonsoft.netismaker.dto.CloseProgressRequest;
import com.hamonsoft.netismaker.dto.PatchInfo;
import com.hamonsoft.netismaker.entity.CloseStep;
import com.hamonsoft.netismaker.workerdaemon.WorkerHttpClient;
import com.hamonsoft.netismaker.workerdaemon.WorkerProperties;
import com.hamonsoft.netismaker.workerdaemon.patch.ClosePatchWorkerProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 종료 부분 패치(스펙 2026-12-15)의 worker-rs 계약 골든 파일 — 고정 문구·상수·진행 보고 본문·업로드/조회 호출 모양.
 * 생성·대조 방식은 {@link WorkerRsContractTest}와 같다(-Dcontract.update=true면 쓰고, 아니면 다르면 실패).
 * 다시 쓰기: ./gradlew test --tests '*WorkerRsPatchContractTest' -Dcontract.update=true --no-daemon
 * 값은 전부 가짜(공개 저장소).
 */
class WorkerRsPatchContractTest {

    private static final String FAKE_MERGE_SHA = "89abcdef0123456789abcdef0123456789abcdef";
    private static final String FAKE_BASE_SHA = "fedcba9876543210fedcba9876543210fedcba98";
    private static final String FAKE_SHA256 = "a".repeat(64);
    private static final long TASK_ID = 9000001L;

    private static final Path SRC = Path.of("src", "main", "java", "com", "hamonsoft", "netismaker");
    private static final Path WORKER_YML = Path.of("src", "main", "resources", "application-worker.yml");

    private static final String BASE = "workerdaemon/patch/PatchBase.java";
    private static final String DIFF = "workerdaemon/patch/PatchDiff.java";
    private static final String SCANNER = "workerdaemon/patch/PatchScanner.java";
    private static final String BUILDER = "workerdaemon/patch/PatchBuilder.java";
    private static final String ZIP = "workerdaemon/patch/PatchZipWriter.java";
    private static final String CLOSER = "workerdaemon/TaskCloser.java";
    private static final String CACHE = "workerdaemon/GitRepoCache.java";
    private static final String WORKTREES = "workerdaemon/WorktreeService.java";
    private static final String GIT_OPS = "workerdaemon/GitOpsService.java";

    private static final String PATCH_PKG = "com.hamonsoft.netismaker.workerdaemon.patch.";

    private final WorkerRsContractTest contract = new WorkerRsContractTest();

    @TempDir
    Path tmp;

    // ---------- fixed texts ----------

    /**
     * patch-texts.json — 부분 패치 단계의 사용자에게 보이는 실패 문구·PATCH-INFO.txt 줄 머리의 Java 문자열 리터럴 조각.
     * 모양과 지키는 방식은 close-texts.json과 같다: 각 entry는 소스 리터럴 하나의 따옴표 안 내용 전체이고, 따옴표까지 붙은
     * {@code "<내용>"}이 소스에 나오는 횟수를 count로 적는다 — 리터럴을 고치거나 지우거나 더하면 횟수가 달라져 시험이 깨진다.
     * Rust는 text를 같은 글자로 써야 한다(count는 Java 쪽 보호용 — Rust는 무시한다).
     * 일부러 뺀 것: log.*에만 쓰이는 문구, 이스케이프({@code \n}·{@code \0})가 든 리터럴("※ 이 패치는 … 적용한다.\n"·jar 해시 줄의
     * "\0") — 구조는 cases/patch-info.json·cases/patch-manifest.json 골든이 고정한다.
     * close-texts.json에는 넣지 않는다(Rust가 그 파일을 양방향으로 대조한다).
     */
    @Test
    void patchTextFragmentsAreCompleteJavaStringLiterals() throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        ObjectNode root = contract.api.createObjectNode();
        ArrayNode fragments = root.putArray("fragments");
        List<String> problems = new ArrayList<>();
        for (String[] f : FRAGMENTS) {
            assertThat(seen.add(f[0] + "|" + f[1])).as("중복 조각: " + f[1]).isTrue();
            assertThat(f[1]).as("빈 조각").isNotEmpty();
            assertThat(f[1]).as("이스케이프가 필요한 조각: " + f[1]).doesNotContain("\"", "\\", "\n", "\r", "\t");
            String src = sources.computeIfAbsent(f[0], file -> {
                try {
                    return Files.readString(SRC.resolve(file), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new IllegalStateException(file + " 을 읽지 못함", e);
                }
            });
            int count = occurrences(src, "\"" + f[1] + "\"");
            if (count == 0) problems.add(f[0] + " 에 완전한 리터럴이 없다(고쳐 썼거나 지워졌다): \"" + f[1] + "\"");
            ObjectNode o = fragments.addObject();
            o.put("file", f[0]);
            o.put("text", f[1]);
            o.put("count", count);
        }
        assertThat(problems).as("Java 소스에서 사라지거나 바뀐 문구 — Rust 쪽도 맞춘 뒤 FRAGMENTS를 고치고 계약 파일을 다시 쓴다").isEmpty();
        assertThat(FRAGMENTS.length).as("조각 수").isGreaterThanOrEqualTo(60);
        // 종료 단계 이름은 TaskCloser가 step("부분 패치", …)으로 부른다 — 예기치 못한 오류는 "부분 패치 실패: <클래스>: <메시지>"가 된다
        assertThat(sources.get(CLOSER)).contains("step(\"부분 패치\",");
        contract.checkJson("patch-texts.json", root);
        assertThat(read("patch-texts.json").get("fragments")).hasSize(FRAGMENTS.length);
    }

    private static int occurrences(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) n++;
        return n;
    }

    private static final String[][] FRAGMENTS = {
            // --- TaskCloser.requirePatchReady (병합 전 거절) + 단계 이름 ---
            {CLOSER, "부분 패치"},
            {CLOSER, "부분 패치: 워커에 패치 빌더가 없습니다"},
            {CLOSER, "rebase"},
            {CLOSER, "부분 패치는 rebase 병합을 지원하지 않습니다"},
            {CLOSER, "부분 패치 빌드 명령이 비어 있습니다"},
            {CLOSER, "부분 패치 빌드 도구가 워커에 설정되지 않았습니다: "},
            // --- PatchBase ---
            {BASE, "패치 기준 커밋을 확인할 수 없습니다: "},
            {BASE, "병합 커밋이 기록되지 않았습니다"},
            {BASE, "병합 커밋의 부모를 읽지 못했습니다"},
            {BASE, "병합 직전 기준 브랜치 끝("},
            {BASE, ")과 병합 커밋의 부모("},
            {BASE, ")가 다릅니다"},
            {BASE, "병합 직전 기준 브랜치를 기록하지 못했고 병합 커밋이 아닙니다"},
            // --- PatchDiff ---
            {DIFF, "패치 전·후 빌드 결과의 구성이 다릅니다"},
            // --- PatchScanner ---
            {SCANNER, "패치 경로가 겹칩니다: "},
            {SCANNER, "압축 항목 경로가 잘못됐습니다: "},
            {SCANNER, "패치 항목을 찾지 못했습니다: "},
            {SCANNER, "묶음 안에 같은 이름의 war가 둘 이상 있습니다: "},
            {SCANNER, "대소문자만 다른 경로가 있습니다: "},
            {SCANNER, " / "},
            {SCANNER, "tar.gz 묶음은 부분 패치를 지원하지 않습니다"},
            {SCANNER, "지원하지 않는 산출물 형식입니다: "},
            {SCANNER, "single:war"},
            {SCANNER, "single:jar"},
            {SCANNER, "bundle:"},
            // --- PatchBuilder ---
            {BUILDER, "부분 패치 지시가 없습니다"},
            {BUILDER, "부분 패치: 보관 여부 조회 실패 — "},
            {BUILDER, "부분 패치 실패: "},
            {BUILDER, "패치 빌드 실패("},
            {BUILDER, "): "},
            {BUILDER, "패치 파일 수가 맞지 않습니다: 기대 "},
            {BUILDER, ", 실제 "},
            {BUILDER, "부분 패치: 업로드 실패 — "},
            {BUILDER, "API 서버 연결 시간 초과"},
            {BUILDER, "시간 초과("},
            {BUILDER, "초)"},
            {BUILDER, "전"},
            {BUILDER, "후"},
            {BUILDER, "…"},
            {BUILDER, "Asia/Seoul"},
            // --- PatchZipWriter (PATCH-INFO.txt 줄 머리·절 머리) ---
            {ZIP, "(없음)"},
            {ZIP, "작업: #"},
            {ZIP, "레포: "},
            {ZIP, "패치 전 커밋: "},
            {ZIP, "패치 후 커밋: "},
            {ZIP, "만든 시각: "},
            {ZIP, "빌드 명령: "},
            {ZIP, "추가 "},
            {ZIP, " · 변경 "},
            {ZIP, " · 삭제 "},
            {ZIP, "[추가]"},
            {ZIP, "[변경]"},
            {ZIP, "[삭제]"},
            {ZIP, "[소스 변경(참고)]"},
            {ZIP, "PATCH-INFO.txt"},
            {ZIP, "DELETED.txt"},
            {ZIP, "patch/"},
            // --- 작업 폴더·경로 이름 ---
            {BUILDER, "patch-manifests"},
            {BUILDER, "close"},
            {BUILDER, "task-"},
            {BUILDER, "patch"},
            {BUILDER, "patch.zip"},
            // --- 패치용 git 받기·부모·diff·커밋 지정 worktree (GitRepoCache·GitOpsService·WorktreeService) ---
            {CACHE, "병합 커밋 정보가 올바르지 않습니다"},
            {CACHE, "기준 브랜치 정보가 없습니다"},
            {CACHE, "병합 커밋을 받지 못했습니다"},
            {WORKTREES, "커밋 정보가 올바르지 않습니다"},
            {GIT_OPS, "커밋의 부모를 읽지 못했습니다: "},
    };

    // ---------- constants ----------

    /**
     * patch-constants.json — 값은 Java 상수·{@link ClosePatchWorkerProperties} 기본값·소스·application-worker.yml에서 읽는다
     * (손으로 적지 않는다). 상수가 아닌 리터럴(작업 폴더 이름·zip 항목 이름·자르는 길이)은 소스에서 정규식으로 꺼내고,
     * 못 찾으면 시험이 실패한다.
     */
    @Test
    void patchConstantsMatchJavaSources() throws Exception {
        ClosePatchWorkerProperties defaults = new ClosePatchWorkerProperties(null, null, null);
        String builder = Files.readString(SRC.resolve(BUILDER), StandardCharsets.UTF_8);
        String zip = Files.readString(SRC.resolve(ZIP), StandardCharsets.UTF_8);
        String yml = Files.readString(WORKER_YML, StandardCharsets.UTF_8);

        ObjectNode c = contract.api.createObjectNode();
        ArrayNode ignore = c.putArray("ignoreDefault");
        ClosePatchWorkerProperties.DEFAULT_IGNORE.forEach(ignore::add);
        assertThat(defaults.ignore()).isEqualTo(ClosePatchWorkerProperties.DEFAULT_IGNORE);
        c.put("uploadTimeoutSeconds", defaults.uploadTimeout().toSeconds());
        c.put("keepManifests", defaults.keepManifests());
        c.put("reasonTailUnits", (int) privateStatic("PatchBuilder", "REASON_TAIL_CHARS"));

        // 실패 사유 detail 자르기 — PatchBuilder.detail의 "m.length() > N ? m.substring(0, N)" (두 N이 같아야 한다)
        Matcher detail = find(builder, "m\\.length\\(\\) > (\\d+) \\? m\\.substring\\(0, (\\d+)\\)");
        assertThat(detail.group(2)).isEqualTo(detail.group(1));
        c.put("detailUnits", Integer.parseInt(detail.group(1)));

        c.put("shaDepth", (int) privateStatic(com.hamonsoft.netismaker.workerdaemon.GitRepoCache.class, "PATCH_SHA_DEPTH"));
        c.put("branchDepth", (int) privateStatic(com.hamonsoft.netismaker.workerdaemon.GitRepoCache.class, "PATCH_BRANCH_DEPTH"));
        c.put("manifestsDir", find(builder, "closeRoot\\.resolve\\(\"([^\"]+)\"\\), cfg\\.keepManifests\\(\\)").group(1));
        c.put("workDir", find(builder, "resolve\\(\"task-\" \\+ id\\)\\.resolve\\(\"([^\"]+)\"\\)").group(1));

        // 환경변수 이름은 application-worker.yml의 ${이름:기본값}에서 — 기본값이 위 Java 기본값과 같아야 한다
        Matcher envIgnore = find(yml, "\\$\\{(CLOSE_PATCH_IGNORE):([^}]*)\\}");
        assertThat(List.of(envIgnore.group(2).split(","))).isEqualTo(ClosePatchWorkerProperties.DEFAULT_IGNORE);
        Matcher envUpload = find(yml, "\\$\\{(CLOSE_PATCH_UPLOAD_TIMEOUT):(\\d+)m\\}");
        assertThat(Duration.ofMinutes(Long.parseLong(envUpload.group(2)))).isEqualTo(defaults.uploadTimeout());
        c.put("envIgnore", envIgnore.group(1));
        c.put("envUploadTimeout", envUpload.group(1));

        c.put("zipInfoEntry", find(zip, "putText\\(zos, \"([^\"]+)\", infoText\\(").group(1));
        c.put("zipDeletedEntry", find(zip, "putText\\(zos, \"([^\"]+)\", deletedText\\(").group(1));
        c.put("zipPatchPrefix", find(zip, "new ZipEntry\\(\"([^\"]+)\" \\+ entryName").group(1));

        contract.checkJson("patch-constants.json", c);
        JsonNode f = read("patch-constants.json");
        assertThat(f.get("uploadTimeoutSeconds").asInt()).isEqualTo(600);
        assertThat(f.get("keepManifests").asInt()).isEqualTo(20);
        assertThat(f.get("reasonTailUnits").asInt()).isEqualTo(1500);
        assertThat(f.get("detailUnits").asInt()).isEqualTo(300);
        assertThat(f.get("shaDepth").asInt()).isEqualTo(2);
        assertThat(f.get("branchDepth").asInt()).isEqualTo(50);
    }

    private static Matcher find(String text, String regex) {
        Matcher m = Pattern.compile(regex).matcher(text);
        assertThat(m.find()).as("소스에서 못 찾음: " + regex).isTrue();
        return m;
    }

    private static Object privateStatic(String patchClass, String field) throws Exception {
        return privateStatic(Class.forName(PATCH_PKG + patchClass), field);
    }

    private static Object privateStatic(Class<?> cls, String field) throws Exception {
        Field f = cls.getDeclaredField(field);
        f.setAccessible(true);
        return f.get(null);
    }

    // ---------- progress report bodies (what Rust sends) ----------

    @Test
    void patchProgressBodiesAreReadableAndStable() throws Exception {
        var mergedBase = new CloseProgressRequest("w-1", CloseStep.MERGED, FAKE_MERGE_SHA, null, null,
                FAKE_BASE_SHA, null, null);
        var built = new CloseProgressRequest("w-1", CloseStep.PATCH_BUILT, null, null, null, null, false, 3);
        var empty = new CloseProgressRequest("w-1", CloseStep.PATCH_BUILT, null, null, null, null, true, 0);

        contract.requestBody("close-progress-merged-base.json", mergedBase, CloseProgressRequest.class);
        contract.requestBody("close-progress-patch-built.json", built, CloseProgressRequest.class);
        contract.requestBody("close-progress-patch-empty.json", empty, CloseProgressRequest.class);

        JsonNode m = read("close-progress-merged-base.json");
        assertThat(m.get("step").asText()).isEqualTo("MERGED");
        assertThat(m.get("mergeCommitSha").asText()).isEqualTo(FAKE_MERGE_SHA);
        assertThat(m.get("baseSha").asText()).isEqualTo(FAKE_BASE_SHA);
        assertThat(m.has("patchEmpty")).isFalse();
        assertThat(m.has("patchFileCount")).isFalse();
        JsonNode b = read("close-progress-patch-built.json");
        assertThat(b.get("step").asText()).isEqualTo("PATCH_BUILT");
        assertThat(b.get("patchEmpty").isBoolean()).isTrue();
        assertThat(b.get("patchEmpty").asBoolean()).isFalse();
        assertThat(b.get("patchFileCount").asInt()).isEqualTo(3);
        assertThat(b.has("baseSha")).isFalse();
        assertThat(b.has("mergeCommitSha")).isFalse();
        JsonNode e = read("close-progress-patch-empty.json");
        assertThat(e.get("patchEmpty").asBoolean()).isTrue();
        assertThat(e.get("patchFileCount").asInt()).isZero();
        assertThat(e.size()).isEqualTo(4);   // workerId + step + patchEmpty + patchFileCount
    }

    // ---------- patch upload / lookup against an in-process fake server ----------

    @Test
    void patchUploadAndLookupCallsMatchWorkerHttpClient() throws Exception {
        List<Map<String, Object>> seen = new ArrayList<>();
        PatchInfo info = new PatchInfo("20261215_위젯-검색.zip", 12, FAKE_SHA256, 3);
        AtomicReference<Integer> uploadStatus = new AtomicReference<>(200);
        AtomicReference<Integer> lookupStatus = new AtomicReference<>(200);
        String rejectBody = "{\"message\":\"too large\"}";
        IOException rejected;
        Optional<PatchInfo> found;
        Optional<PatchInfo> none;
        PatchInfo uploaded;
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/worker/tasks/" + TASK_ID + "/patch", ex -> {
                byte[] body = ex.getRequestBody().readAllBytes();
                Map<String, Object> rec = new LinkedHashMap<>();
                rec.put("method", ex.getRequestMethod());
                rec.put("path", ex.getRequestURI().getRawPath());
                rec.put("query", queryOf(ex.getRequestURI().getRawQuery()));
                rec.put("headers", recordedHeaders(ex.getRequestHeaders(), "X-Artifact-Sha256", "Content-Type"));
                rec.put("secretHeaderNames", secretHeaderNames(ex.getRequestHeaders()));
                rec.put("bodyBytes", body.length);
                seen.add(rec);
                boolean get = "GET".equals(ex.getRequestMethod());
                int status = get ? lookupStatus.get() : uploadStatus.get();
                byte[] out = status == 200 ? contract.api.writeValueAsBytes(info)
                        : (get ? "{\"message\":\"없음\"}" : rejectBody).getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(status, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            server.start();
            WorkerProperties props = mock(WorkerProperties.class);
            when(props.apiBaseUrl()).thenReturn("http://127.0.0.1:" + server.getAddress().getPort());
            when(props.apiKey()).thenReturn("fake-api-key");
            when(props.id()).thenReturn("w-1");
            WorkerHttpClient client = new WorkerHttpClient(props);

            Path file = Files.writeString(tmp.resolve("patch.zip"), "FAKEZIPBYTES");   // 12바이트
            uploaded = client.uploadPatch(TASK_ID, 3, file, FAKE_SHA256, Duration.ofSeconds(10));
            found = client.currentPatch(TASK_ID);
            lookupStatus.set(404);
            none = client.currentPatch(TASK_ID);
            uploadStatus.set(413);
            rejected = null;
            try {
                client.uploadPatch(TASK_ID, 3, file, FAKE_SHA256, Duration.ofSeconds(10));
            } catch (IOException e) {
                rejected = e;
            }
            assertThat(seen).hasSize(4);
        } finally {
            server.stop(0);
        }
        assertThat(uploaded).isEqualTo(info);
        assertThat(found).contains(info);
        assertThat(none).isEmpty();
        assertThat(rejected).as("2xx가 아닌 업로드 응답은 IOException").isNotNull();

        Map<String, Object> upload = seen.get(0);
        Map<String, Object> lookup = seen.get(1);
        assertThat(upload.get("method")).isEqualTo("PUT");
        assertThat(lookup.get("method")).isEqualTo("GET");

        ObjectNode root = contract.api.createObjectNode();
        ObjectNode up = root.putObject("upload");
        up.setAll((ObjectNode) contract.api.valueToTree(upload));
        up.put("bodyDescription", "원시 파일 본문 — 계약에는 길이만 기록한다. Content-Type이 application/octet-stream이 아니면 API가 415로 거절한다");
        up.set("response", contract.api.valueToTree(info));
        ObjectNode rej = root.putObject("uploadRejected");
        rej.put("status", 413);
        rej.put("responseBody", rejectBody);
        rej.put("errorMessage", rejected.getMessage());
        rej.put("errorMessageRule", "\"서버 응답 <상태>: <본문을 가린 뒤 300 UTF-16 단위까지>\" — 부분 패치는 이 문구 앞에 \"부분 패치: 업로드 실패 — \"을 붙인다");
        ObjectNode lk = root.putObject("lookup");
        lk.setAll((ObjectNode) contract.api.valueToTree(lookup));
        lk.set("response", contract.api.valueToTree(info));
        lk.put("notFoundStatus", 404);
        lk.put("notFoundMeans", "보관된 패치 없음");
        contract.checkJson("patch-calls.json", root);

        JsonNode f = read("patch-calls.json");
        assertThat(f.get("upload").get("path").asText()).isEqualTo("/worker/tasks/9000001/patch");
        assertThat(f.get("upload").get("query").get("workerId").asText()).isEqualTo("w-1");
        assertThat(f.get("upload").get("query").get("fileCount").asText()).isEqualTo("3");
        assertThat(f.get("upload").get("query")).hasSize(2);
        assertThat(f.get("upload").get("headers").get("X-Artifact-Sha256").asText()).isEqualTo(FAKE_SHA256);
        assertThat(f.get("upload").get("headers").get("Content-Type").asText()).isEqualTo("application/octet-stream");
        assertThat(f.get("upload").get("bodyBytes").asInt()).isEqualTo(12);
        assertThat(f.get("lookup").get("path").asText()).isEqualTo("/worker/tasks/9000001/patch");
        assertThat(f.get("lookup").get("query")).isEmpty();
        for (String k : List.of("upload", "lookup")) {
            assertThat(f.get(k).get("secretHeaderNames")).as(k + " 키 헤더 이름").hasSize(1);
            assertThat(f.get(k).get("secretHeaderNames").get(0).asText()).isEqualTo("X-Worker-API-Key");
        }
        assertThat(f.get("uploadRejected").get("errorMessage").asText()).startsWith("서버 응답 413: ");
    }

    /** 값을 계약에 적어도 되는 헤더만 — 이름 목록으로 고른다. */
    private static Map<String, String> recordedHeaders(com.sun.net.httpserver.Headers h, String... names) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String n : names) {
            String v = h.getFirst(n);
            if (v != null) out.put(n, v);
        }
        return out;
    }

    /** 키 헤더는 이름만 기록한다 — 값은 가짜 키와 같을 때만 "보냈다"고 센다(값은 어디에도 적지 않는다). */
    private static List<String> secretHeaderNames(com.sun.net.httpserver.Headers h) {
        return "fake-api-key".equals(h.getFirst("X-Worker-API-Key")) ? List.of("X-Worker-API-Key") : List.of();
    }

    private static Map<String, String> queryOf(String raw) {
        Map<String, String> q = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return q;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            String v = eq < 0 ? "" : pair.substring(eq + 1);
            q.put(URLDecoder.decode(k, StandardCharsets.UTF_8), URLDecoder.decode(v, StandardCharsets.UTF_8));
        }
        return q;
    }

    // ---------- helpers ----------

    private static JsonNode read(String file) throws IOException {
        return new WorkerRsContractTest().api.readTree(Files.readString(WorkerRsContractTest.DIR.resolve(file), StandardCharsets.UTF_8));
    }
}
