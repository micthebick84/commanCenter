package com.hamonsoft.netismaker.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hamonsoft.netismaker.dto.ArtifactInfo;
import com.hamonsoft.netismaker.dto.CloseArtifactSpec;
import com.hamonsoft.netismaker.dto.CloseContext;
import com.hamonsoft.netismaker.dto.ClosePatchSpec;
import com.hamonsoft.netismaker.dto.CloseProgressRequest;
import com.hamonsoft.netismaker.dto.WorkerResultRequest;
import com.hamonsoft.netismaker.dto.WorkerTaskResponse;
import com.hamonsoft.netismaker.entity.CloseStep;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.workerdaemon.WorkerHttpClient;
import com.hamonsoft.netismaker.workerdaemon.WorkerProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 종료(CLOSE) 단계의 worker-rs 계약 골든 파일 — claim·진행 보고·결과 본문, 산출물 업로드 호출, 고정 문구.
 * 생성·대조 방식은 {@link WorkerRsContractTest}와 같다(-Dcontract.update=true면 쓰고, 아니면 다르면 실패).
 * 다시 쓰기: ./gradlew test --tests '*WorkerRsCloseContractTest' -Dcontract.update=true --no-daemon
 * 값은 전부 가짜(공개 저장소).
 */
class WorkerRsCloseContractTest {

    private static final String FAKE_SHA = "0123456789abcdef0123456789abcdef01234567";
    private static final String FAKE_MERGE_SHA = "89abcdef0123456789abcdef0123456789abcdef";
    private static final String FAKE_BASE_SHA = "fedcba9876543210fedcba9876543210fedcba98";
    private static final String FAKE_SHA256 = "a".repeat(64);
    private static final long TASK_ID = 9000001L;

    private static final String UPLOAD_SOURCE = "netis-task-9000001:0123456:/opt/netis-artifact/widgets-bundle.zip";

    private final WorkerRsContractTest contract = new WorkerRsContractTest();

    @TempDir
    Path tmp;

    // ---------- claims ----------

    /** 종료 claim 시험용 작업 — GitLab 레포·PR(MR) 7·작업 브랜치·head sha가 있다. */
    private static Task closeTask() {
        Task t = Task.create("acme/widgets", "main", "위젯 목록 검색 추가",
                "목록 화면에 검색 상자를 추가합니다.", "requester-1", 3, List.of(), "sonnet", "high");
        ReflectionTestUtils.setField(t, "id", TASK_ID);
        t.setGitUrl("https://gitlab.example.test/acme/widgets.git");
        t.setHeadBranch("netismaker/task-9000001-x");
        t.setHeadSha(FAKE_SHA);
        t.setPrNumber(7);
        t.setPrUrl("https://gitlab.example.test/acme/widgets/-/merge_requests/7");
        return t;
    }

    private static CloseContext closeContext(String mergeCommitSha) {
        OffsetDateTime t0 = OffsetDateTime.of(2026, 12, 1, 9, 0, 0, 0, ZoneOffset.UTC);
        return new CloseContext(
                "## 계획\n목록 화면에 검색 상자를 붙인다.",
                "## 분석\n영향 범위는 목록 화면뿐이다.",
                "(앞부분 생략)…\n구현을 마쳤다. 시험 12개 통과.",
                mergeCommitSha,
                "https://task-9000001.example.test",
                t0.plusHours(3),
                List.of(new CloseContext.HistoryLine(t0, "승인대기", "인터뷰중", "admin-1", "승인"),
                        new CloseContext.HistoryLine(t0.plusHours(3), "배포중", "배포완료", "worker-1", null)),
                List.of(new CloseContext.UsageLine("interview", new BigDecimal("0.42"), 1200L, 800L),
                        new CloseContext.UsageLine("implementation", new BigDecimal("1.5"), 90000L, 40000L)),
                null, null, false,
                "https://symphony.example.test/tasks/9000001",
                "widgets", "위젯 목록 서비스", null);
    }

    @Test
    void closeClaimsMatchFactories() throws Exception {
        Task plain = closeTask();
        WorkerTaskResponse close = WorkerTaskResponse.forClose(plain, closeContext(null));

        Task keep = closeTask();
        keep.setCloseKeepBranch(true);
        WorkerTaskResponse keepBranch = WorkerTaskResponse.forClose(keep, closeContext(null));

        WorkerTaskResponse artifact = WorkerTaskResponse.forClose(closeTask(), closeContext(null),
                new CloseArtifactSpec("/opt/netis-artifact/widgets-bundle.zip"));

        Task retry = closeTask();
        retry.setCloseProgress("MERGED,UNDEPLOYED");
        retry.setMergeCommitSha(FAKE_MERGE_SHA);
        WorkerTaskResponse retried = WorkerTaskResponse.forClose(retry, closeContext(FAKE_MERGE_SHA));

        // WorkerService.closePatchSpec가 채우는 모양 — 모드가 REQUIRED이고 PATCH_BUILT 전일 때만 실린다
        Task patchTask = closeTask();
        patchTask.setClosePatchMode(CloseStep.PATCH_REQUIRED);
        patchTask.setPatchBaseSha(FAKE_BASE_SHA);
        assertThat(CloseStep.PATCH_REQUIRED).isEqualTo(patchTask.getClosePatchMode());
        assertThat(CloseStep.parse(patchTask.getCloseProgress())).doesNotContain(CloseStep.PATCH_BUILT);
        WorkerTaskResponse patch = WorkerTaskResponse.forClose(patchTask, closeContext(null), null,
                new ClosePatchSpec("mvn -o -q package", "jdk8-maven", "target/*.war", patchTask.getPatchBaseSha()));

        contract.checkJson("claim-close.json", contract.api.valueToTree(close));
        contract.checkJson("claim-close-keep-branch.json", contract.api.valueToTree(keepBranch));
        contract.checkJson("claim-close-artifact.json", contract.api.valueToTree(artifact));
        contract.checkJson("claim-close-retry.json", contract.api.valueToTree(retried));
        contract.checkJson("claim-close-patch.json", contract.api.valueToTree(patch));

        // 파일을 API 매퍼로 읽으면 같은 DTO
        Map<String, WorkerTaskResponse> all = new LinkedHashMap<>();
        all.put("claim-close.json", close);
        all.put("claim-close-keep-branch.json", keepBranch);
        all.put("claim-close-artifact.json", artifact);
        all.put("claim-close-retry.json", retried);
        all.put("claim-close-patch.json", patch);
        for (Map.Entry<String, WorkerTaskResponse> e : all.entrySet()) {
            String text = Files.readString(WorkerRsContractTest.DIR.resolve(e.getKey()), StandardCharsets.UTF_8);
            assertThat(contract.api.readValue(text, WorkerTaskResponse.class)).as(e.getKey()).isEqualTo(e.getValue());
        }
        // 의도한 모양만 최소한으로 본다
        JsonNode c = read("claim-close.json");
        assertThat(c.get("kind").asText()).isEqualTo("CLOSE");
        assertThat(c.get("id").asLong()).isEqualTo(TASK_ID);
        assertThat(c.get("prNumber").asInt()).isEqualTo(7);
        assertThat(c.get("repoHost").isNull()).isFalse();
        assertThat(c.get("closeProgress").isNull()).isTrue();
        assertThat(c.get("closeContext").get("history")).hasSize(2);
        assertThat(c.get("closeContext").get("usage")).hasSize(2);
        assertThat(c.get("closeContext").get("repoAlias").asText()).isEqualTo("widgets");
        assertThat(c.get("closeContext").get("noteFolder").isNull()).isTrue();
        assertThat(c.get("closeKeepBranch").asBoolean()).isFalse();
        assertThat(c.get("closeArtifact").isNull()).isTrue();
        assertThat(c.get("closePatch").isNull()).isTrue();
        assertThat(read("claim-close-keep-branch.json").get("closeKeepBranch").asBoolean()).isTrue();
        assertThat(read("claim-close-artifact.json").get("closeArtifact").get("path").asText())
                .isEqualTo("/opt/netis-artifact/widgets-bundle.zip");
        assertThat(read("claim-close-retry.json").get("closeProgress").asText()).isEqualTo("MERGED,UNDEPLOYED");
        assertThat(read("claim-close-retry.json").get("closeContext").get("mergeCommitSha").asText()).isEqualTo(FAKE_MERGE_SHA);
        assertThat(read("claim-close-patch.json").get("closePatch").get("baseSha").asText()).isEqualTo(FAKE_BASE_SHA);
    }

    // ---------- request bodies (what Rust sends) ----------

    @Test
    void closeRequestBodiesAreReadableAndStable() throws Exception {
        var merged = new CloseProgressRequest("w-1", CloseStep.MERGED, FAKE_MERGE_SHA, null, null);
        var note = new CloseProgressRequest("w-1", CloseStep.NOTE_WRITTEN, null,
                "HamonSoft/widgets/위젯-목록-검색-추가-작업9000001-2026-12-01.md", "HamonSoft/widgets");
        var step = new CloseProgressRequest("w-1", CloseStep.UNDEPLOYED, null, null, null);
        var usage = new WorkerResultRequest.UsageReport(new BigDecimal("0.12"), 100L, 50L, 20L, 10L);
        var closed = WorkerResultRequest.closed("w-1", usage);
        var failed = WorkerResultRequest.closeFailed("w-1", "노트: 볼트 폴더가 없습니다: /fake/vault", usage);

        contract.requestBody("close-progress-merged.json", merged, CloseProgressRequest.class);
        contract.requestBody("close-progress-note.json", note, CloseProgressRequest.class);
        contract.requestBody("close-progress-step.json", step, CloseProgressRequest.class);
        contract.requestBody("result-closed.json", closed, WorkerResultRequest.class);
        contract.requestBody("result-close-failed.json", failed, WorkerResultRequest.class);

        assertThat(closed.status()).isEqualTo(TaskStatus.CLOSED);
        assertThat(failed.status()).isEqualTo(TaskStatus.CLOSE_FAILED);
        // Rust는 부분 패치 칸을 늘 비운다 — 파일에 그 칸이 없어야 한다
        for (String f : List.of("close-progress-merged.json", "close-progress-note.json", "close-progress-step.json")) {
            assertThat(read(f).has("baseSha")).as(f).isFalse();
            assertThat(read(f).has("patchEmpty")).as(f).isFalse();
            assertThat(read(f).has("patchFileCount")).as(f).isFalse();
        }
        assertThat(read("close-progress-merged.json").get("step").asText()).isEqualTo("MERGED");
        assertThat(read("close-progress-merged.json").get("mergeCommitSha").asText()).isEqualTo(FAKE_MERGE_SHA);
        assertThat(read("close-progress-note.json").get("noteFolder").asText()).isEqualTo("HamonSoft/widgets");
        assertThat(read("close-progress-step.json").size()).isEqualTo(2);   // workerId + step
        assertThat(read("result-closed.json").get("status").asText()).isEqualTo(TaskStatus.CLOSED.name());
    }

    // ---------- artifact upload / lookup against an in-process fake server ----------

    @Test
    void artifactUploadAndLookupCallsMatchWorkerHttpClient() throws Exception {
        List<Map<String, Object>> seen = new ArrayList<>();
        AtomicReference<Map<String, Object>> progressCall = new AtomicReference<>();
        ArtifactInfo info = new ArtifactInfo("widgets-task-9000001-0123456.zip", 12, FAKE_SHA256);
        AtomicReference<Integer> lookupStatus = new AtomicReference<>(200);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/worker/tasks/" + TASK_ID + "/artifact", ex -> {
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
                int status = get ? lookupStatus.get() : 200;
                byte[] out = status == 200 ? contract.api.writeValueAsBytes(info) : "{\"message\":\"없음\"}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(status, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            server.createContext("/worker/tasks/" + TASK_ID + "/close-progress", ex -> {
                ex.getRequestBody().readAllBytes();
                Map<String, Object> rec = new LinkedHashMap<>();
                rec.put("method", ex.getRequestMethod());
                rec.put("path", ex.getRequestURI().getRawPath());
                rec.put("headers", recordedHeaders(ex.getRequestHeaders(), "Content-Type"));
                rec.put("secretHeaderNames", secretHeaderNames(ex.getRequestHeaders()));
                progressCall.set(rec);
                ex.sendResponseHeaders(200, -1);
                ex.close();
            });
            server.start();
            WorkerProperties props = mock(WorkerProperties.class);
            when(props.apiBaseUrl()).thenReturn("http://127.0.0.1:" + server.getAddress().getPort());
            when(props.apiKey()).thenReturn("fake-api-key");
            when(props.id()).thenReturn("w-1");
            WorkerHttpClient client = new WorkerHttpClient(props);

            Path file = Files.writeString(tmp.resolve("widgets.zip"), "FAKEZIPBYTES");   // 12바이트
            ArtifactInfo uploaded = client.uploadArtifact(TASK_ID, info.name(), UPLOAD_SOURCE, file, FAKE_SHA256, Duration.ofSeconds(10));
            client.uploadArtifact(TASK_ID, info.name(), null, file, FAKE_SHA256, Duration.ofSeconds(10));
            Optional<ArtifactInfo> found = client.currentArtifact(TASK_ID);
            lookupStatus.set(404);
            Optional<ArtifactInfo> none = client.currentArtifact(TASK_ID);
            client.postCloseProgress(TASK_ID, new CloseProgressRequest("w-1", CloseStep.MERGED, FAKE_MERGE_SHA, null, null));

            assertThat(uploaded).isEqualTo(info);
            assertThat(found).contains(info);
            assertThat(none).isEmpty();
            assertThat(seen).hasSize(4);
        } finally {
            server.stop(0);
        }
        Map<String, Object> upload = seen.get(0);
        Map<String, Object> uploadNoSource = seen.get(1);
        Map<String, Object> lookup = seen.get(2);
        assertThat(upload.get("method")).isEqualTo("PUT");
        assertThat(lookup.get("method")).isEqualTo("GET");

        ObjectNode root = contract.api.createObjectNode();
        ObjectNode up = root.putObject("upload");
        up.setAll((ObjectNode) contract.api.valueToTree(upload));
        up.put("bodyDescription", "원시 파일 본문 — 계약에는 길이만 기록한다. Content-Type이 application/octet-stream이 아니면 API가 415로 거절한다");
        up.set("response", contract.api.valueToTree(info));
        ObjectNode upNo = root.putObject("uploadWithoutSource");
        upNo.setAll((ObjectNode) contract.api.valueToTree(uploadNoSource));
        ObjectNode lk = root.putObject("lookup");
        lk.setAll((ObjectNode) contract.api.valueToTree(lookup));
        lk.set("response", contract.api.valueToTree(info));
        lk.put("notFoundStatus", 404);
        lk.put("notFoundMeans", "보관된 산출물 없음");
        contract.checkJson("artifact-upload.json", root);

        // 종료 진행 보고 호출 — POST /worker/tasks/{id}/close-progress (본문은 close-progress-*.json)
        ObjectNode progress = contract.api.createObjectNode();
        progress.setAll((ObjectNode) contract.api.valueToTree(progressCall.get()));
        progress.put("pathTemplate", "/worker/tasks/{id}/close-progress");
        progress.put("bodyFiles", "close-progress-merged.json, close-progress-note.json, close-progress-step.json");
        contract.checkJson("close-progress-call.json", progress);

        JsonNode f = read("artifact-upload.json");
        assertThat(f.get("upload").get("path").asText()).isEqualTo("/worker/tasks/9000001/artifact");
        assertThat(f.get("upload").get("query").get("workerId").asText()).isEqualTo("w-1");
        assertThat(f.get("upload").get("query").get("source").asText()).isEqualTo(UPLOAD_SOURCE);
        assertThat(f.get("upload").get("headers").get("X-Artifact-Sha256").asText()).isEqualTo(FAKE_SHA256);
        assertThat(f.get("upload").get("bodyBytes").asInt()).isEqualTo(12);
        assertThat(f.get("upload").get("headers").get("Content-Type").asText()).isEqualTo("application/octet-stream");
        for (String k : List.of("upload", "uploadWithoutSource", "lookup")) {
            assertThat(f.get(k).get("secretHeaderNames")).as(k + " 키 헤더 이름").hasSize(1);
            assertThat(f.get(k).get("secretHeaderNames").get(0).asText()).isEqualTo("X-Worker-API-Key");
        }
        JsonNode pc = read("close-progress-call.json");
        assertThat(pc.get("method").asText()).isEqualTo("POST");
        assertThat(pc.get("path").asText()).isEqualTo("/worker/tasks/9000001/close-progress");
        assertThat(pc.get("secretHeaderNames").get(0).asText()).isEqualTo("X-Worker-API-Key");
        assertThat(f.get("uploadWithoutSource").get("query").has("source")).isFalse();
        assertThat(f.get("lookup").get("query")).isEmpty();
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

    // ---------- prompts ----------

    @Test
    void notePromptMatchesDefaultTemplate() throws Exception {
        String template = (String) ReflectionTestUtils.getField(
                Class.forName("com.hamonsoft.netismaker.workerdaemon.CloseNotePrompt"), "DEFAULT_TEMPLATE");
        assertThat(template).isNotBlank();
        contract.checkText("close-note-prompt.txt", template.replace("\r\n", "\n"));
    }

    /** 폴더 고르기 프롬프트 — claim-close.json의 작업(별칭 widgets·설명 "위젯 목록 서비스")과 아래 후보 폴더 셋으로 만든 전문. */
    @Test
    void folderPromptMatchesResolver() throws Exception {
        WorkerTaskResponse task = WorkerTaskResponse.forClose(closeTask(), closeContext(null));
        String prompt = (String) ReflectionTestUtils.invokeMethod(
                Class.forName("com.hamonsoft.netismaker.workerdaemon.CloseNoteFolderResolver"), "render",
                task, List.of("HamonSoft/alpha", "HamonSoft/alpha/sub", "HamonSoft/beta"));
        assertThat(prompt).contains("- 별칭: widgets\n").contains("- 경로: acme/widgets\n")
                .contains("- 설명: 위젯 목록 서비스\n").contains("- 이번 작업 제목: 위젯 목록 검색 추가\n")
                .endsWith("- HamonSoft/alpha\n- HamonSoft/alpha/sub\n- HamonSoft/beta\n");
        contract.checkText("close-folder-prompt.txt", prompt.replace("\r\n", "\n"));
    }

    /** 공용 레포용 폴더 고르기 프롬프트 — 같은 작업·같은 후보 셋(작업 제목·설명·계획 앞부분이 더해진다, 스펙 2026-12-09). */
    @Test
    void folderPromptPerTaskMatchesResolver() throws Exception {
        WorkerTaskResponse task = WorkerTaskResponse.forClose(closeTask(), closeContext(null));
        String prompt = (String) ReflectionTestUtils.invokeMethod(
                Class.forName("com.hamonsoft.netismaker.workerdaemon.CloseNoteFolderResolver"), "renderPerTask",
                task, List.of("HamonSoft/alpha", "HamonSoft/alpha/sub", "HamonSoft/beta"));
        assertThat(prompt).contains("- 별칭: widgets\n").contains("- 경로: acme/widgets\n")
                .contains("- 설명: 위젯 목록 서비스\n\n## 이번 작업\n").contains("- 제목: 위젯 목록 검색 추가\n")
                .contains("- 설명: 목록 화면에 검색 상자를 추가합니다.\n")
                .contains("- 확정 계획(앞부분): ## 계획\n목록 화면에 검색 상자를 붙인다.\n\n## 후보 폴더\n")
                .endsWith("- HamonSoft/alpha\n- HamonSoft/alpha/sub\n- HamonSoft/beta\n");
        contract.checkText("close-folder-prompt-per-task.txt", prompt.replace("\r\n", "\n"));
    }

    // ---------- fixed texts ----------

    /**
     * close-texts.json — 종료 단계의 사용자에게 보이는 실패·보고 문구의 Java 문자열 리터럴 조각.
     * 각 entry는 소스에 쓰인 리터럴 하나의 따옴표 안 내용 전체다(이어 붙인 문구는 리터럴마다 따로, 값이 끼어드는 자리는 쪼갠다).
     * 지키는 방식: 소스에서 따옴표까지 붙인 {@code "<내용>"}이 나오는 횟수를 세어 파일에 count로 적는다 — 리터럴 하나라도
     * 고쳐 쓰거나 지우거나 새로 더하면 횟수가 달라져 시험이 깨진다("조각이 어딘가에 있기만 하면" 통과하던 이전 방식이 아니다).
     * Rust는 text를 같은 글자로 써야 한다(count는 Java 쪽 보호용 — Rust는 무시한다).
     */
    @Test
    void closeTextFragmentsAreCompleteJavaStringLiterals() throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        ObjectNode root = contract.api.createObjectNode();
        ArrayNode labels = root.putArray("stepLabels");
        for (String l : STEP_LABELS) labels.add(l);
        ArrayNode fragments = root.putArray("fragments");
        List<String> problems = new ArrayList<>();
        for (String[] f : FRAGMENTS) {
            assertThat(seen.add(f[0] + "|" + f[1])).as("중복 조각: " + f[1]).isTrue();
            assertThat(f[1]).as("빈 조각").isNotEmpty();
            // 이스케이프가 필요한 글자(따옴표·역슬래시·제어 문자)는 소스 글자와 달라지므로 이 파일에 넣지 않는다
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
        assertThat(FRAGMENTS.length).as("조각 수").isGreaterThanOrEqualTo(120);
        // 단계 이름은 TaskCloser가 step("<이름>", …)으로 부른다 — 소스에 그 호출이 그대로 있어야 한다
        String closer = sources.get(CLOSER);
        for (String l : STEP_LABELS) assertThat(closer).as("단계 이름 " + l).contains("step(\"" + l + "\",");
        assertThat(closer).contains("step(\"진행 보고(\" + req.step() + \")\",");
        contract.checkJson("close-texts.json", root);
        assertThat(read("close-texts.json").get("fragments")).hasSize(FRAGMENTS.length);
    }

    private static int occurrences(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) n++;
        return n;
    }

    private static final Path SRC = Path.of("src", "main", "java", "com", "hamonsoft", "netismaker");
    private static final String CLOSER = "workerdaemon/TaskCloser.java";
    private static final String GITLAB = "workerdaemon/GitLabMrCloser.java";
    private static final String GITHUB = "workerdaemon/GitHubPrCloser.java";
    private static final String ARTIFACT = "workerdaemon/ArtifactPublisher.java";
    private static final String FOLDER = "workerdaemon/CloseNoteFolderResolver.java";
    private static final String WRITER = "workerdaemon/CloseNoteWriter.java";
    private static final String MR_CLOSER = "workerdaemon/MergeRequestCloser.java";
    private static final String HTTP_CLIENT = "workerdaemon/WorkerHttpClient.java";

    /**
     * step(라벨, …)의 라벨 — 예기치 못한 오류 사유는 "<라벨> 실패: …", 인터럽트는 "<라벨> 중단됨"이고 진행 보고는
     * "진행 보고(<단계>)" 모양이다. 부분 패치 단계("부분 패치")는 뺐다 — 그 문구는 patch-texts.json(WorkerRsPatchContractTest)이 지킨다.
     */
    private static final List<String> STEP_LABELS = List.of("병합", "배포 중지", "브랜치 삭제", "브랜치 삭제 전 target 옮기기", "노트 생성", "노트 저장");

    /**
     * 일부러 뺀 것(소스 여섯 파일 + MergeRequestCloser를 훑어 확인했다): ① log.*에만 쓰이는 문구(이미 병합됨 — 성공 처리, 브랜치 이미 없음 등)와
     * {} 자리표시자가 든 것 ② 부분 패치 문구(TaskCloser의 "부분 패치…" — patch-texts.json(WorkerRsPatchContractTest)이 지키고 worker-rs/tests/patch_texts.rs가 Rust 소스와 대조한다)
     * ③ "산출물: 워커에 산출물 업로더가 없습니다"(Java 빈 연결 오류, Rust에 해당 없음) ④ 이스케이프가 든 리터럴(frontmatter의
     * "tags:\n  - netismaker/작업종료\n", 폴더 프롬프트의 "\n\n## 후보 폴더\n", 각 "\n" 이음) — 구조는 cases/close-note-writer.json·
     * close-folder-prompt.txt가 고정한다 ⑤ 폴더 프롬프트 줄("- 별칭: " 등) — close-folder-prompt.txt가 고정한다.
     */
    private static final String[][] FRAGMENTS = {
            // --- TaskCloser: 단계 실패·중단 모양 ---
            {CLOSER, " 중단됨"},
            {CLOSER, " 실패: "},
            {CLOSER, "진행 보고("},
            {CLOSER, "PR 번호가 없어 병합할 수 없습니다"},
            {CLOSER, "이 레포 호스트의 병합을 지원하지 않습니다: "},
            {CLOSER, "브랜치 유지: 작업 브랜치 "},
            {CLOSER, "를 원격에서 찾지 못했습니다 — 브랜치가 남아 있는지 확인하세요"},
            {CLOSER, "노트: CLOSE_OBSIDIAN_VAULT_DIR 미설정 — 워커 public.env에 볼트 경로를 넣고 재시도하세요"},
            {CLOSER, "노트: 볼트 폴더가 없습니다: "},
            {CLOSER, "노트 생성 실패(exit="},
            {CLOSER, "): "},
            {CLOSER, "노트 폴더 고르기 중단됨"},
            {CLOSER, "산출물 중단됨"},
            // --- TaskCloser: 노트에 적는 산출물 줄(noteMeta) ---
            {CLOSER, "없음(관리자 건너뜀)"},
            {CLOSER, "산출물: 없음(관리자가 산출물 없이 마무리)"},
            {CLOSER, "산출물: "},
            {CLOSER, " ("},
            {CLOSER, "%.1f MB, "},
            {CLOSER, "배포 커밋 "},
            {CLOSER, ")"},
            {CLOSER, " — Symphony 작업 화면에서 로그인 후 내려받기: "},
            // --- MergeRequestCloser: 공용 거부 문구 ---
            {MR_CLOSER, "충돌: 기준 브랜치와 충돌합니다 — 작업 상세의 '기준 브랜치 반영'으로 해결하세요"},
            {MR_CLOSER, " — '종료 취소' 뒤 재배포(또는 '기준 브랜치 반영')로 새 커밋을 확인하고 다시 종료하세요"},
            // --- GitLabMrCloser ---
            {GITLAB, "병합 가능 여부 확인 중 — 잠시 뒤 재시도하세요"},
            {GITLAB, "head 불일치: 병합 요청 직전 브랜치가 바뀌었습니다 (HTTP 409)"},
            {GITLAB, " (HTTP "},
            {GITLAB, "MR !"},
            {GITLAB, "이 병합 없이 닫혀 있습니다("},
            {GITLAB, ") — 다시 열거나 직접 처리한 뒤 재시도하세요"},
            {GITLAB, "head 불일치: 확인한 커밋 "},
            {GITLAB, " 이후 브랜치가 "},
            {GITLAB, "(으)로 바뀌었습니다"},
            {GITLAB, "target 브랜치 없음: "},
            {GITLAB, "이(가) 삭제됐습니다 — MR의 target 브랜치를 바꾼 뒤 재시도하세요"},
            {GITLAB, "병합 진행 중 — 잠시 뒤 재시도하세요"},
            {GITLAB, "draft 해제 실패("},
            {GITLAB, "draft 해제 실패 — 제목의 Draft 접두어를 확인하세요"},
            {GITLAB, " (draft 원복 실패 — 수동으로 draft 전환 필요)"},
            {GITLAB, "병합 가능 여부 확인 중"},
            {GITLAB, "CI 대기 중"},
            {GITLAB, "CI 실패 또는 미통과"},
            {GITLAB, "충돌 — 작업 상세의 '기준 브랜치 반영'으로 해결하세요"},
            {GITLAB, "리베이스 필요 — 작업 상세의 '기준 브랜치 반영'으로 해결하세요"},
            {GITLAB, "승인 필요"},
            {GITLAB, "미해결 토론"},
            {GITLAB, "병합 거부("},
            {GITLAB, "사유 미상"},
            {GITLAB, "GitLab MR 조회 실패("},
            {GITLAB, "GITLAB_TOKEN 미설정 — GitLab MR을 다룰 수 없습니다"},
            {GITLAB, "GitLab 인증 실패("},
            {GITLAB, ") — 토큰 scope(api) 확인"},
            {GITLAB, "브랜치 삭제 실패("},
            {GITLAB, "): "},
            {GITLAB, "target이 "},
            {GITLAB, "인 MR 조회 실패("},
            {GITLAB, " target 변경 실패("},
            {GITLAB, "…"},
            // --- GitHubPrCloser ---
            {GITHUB, "PR #"},
            {GITHUB, "이 병합 없이 닫혀 있습니다 — 다시 열거나 직접 처리한 뒤 재시도하세요"},
            {GITHUB, "head 불일치: 확인한 커밋 "},
            {GITHUB, " 이후 브랜치가 "},
            {GITHUB, "(으)로 바뀌었습니다"},
            {GITHUB, "draft 해제 실패: "},
            {GITHUB, "병합 대기열/진행 중 — 병합이 끝난 뒤 재시도하세요"},
            {GITHUB, "브랜치 삭제 실패: "},
            {GITHUB, "base가 "},
            {GITHUB, "인 PR 조회 실패: "},
            {GITHUB, " base 변경 실패: "},
            {GITHUB, "gh pr view 실패: "},
            {GITHUB, "head 불일치"},
            {GITHUB, "base보다 뒤처짐 — 브랜치 업데이트 필요"},
            {GITHUB, "CI 대기 중·실패 또는 필수 리뷰 미충족"},
            {GITHUB, "권한·보호 규칙"},
            {GITHUB, "병합 거부"},
            {GITHUB, ": "},
            {GITHUB, " (draft 원복 실패 — 수동으로 draft 전환 필요)"},
            {GITHUB, "…"},
            // --- ArtifactPublisher ---
            {ARTIFACT, "산출물: 보관 여부 조회 실패: "},
            {ARTIFACT, "산출물: 임시 파일 처리 실패 — "},
            {ARTIFACT, "산출물: 업로드 실패 — "},
            {ARTIFACT, "API 서버 연결 시간 초과"},
            {ARTIFACT, "시간 초과("},
            {ARTIFACT, "초)"},
            {ARTIFACT, "산출물: 이미지 없음("},
            {ARTIFACT, ") — 재시도하거나 '산출물 없이 마무리'"},
            {ARTIFACT, "산출물: docker 이미지 확인 실패("},
            {ARTIFACT, " — "},
            {ARTIFACT, " — 데몬 상태를 확인하고 재시도"},
            {ARTIFACT, "산출물: 납품 폴더 확인 실패"},
            {ARTIFACT, "산출물: "},
            {ARTIFACT, "/에 파일이 여러 개입니다 — 하나만 두거나 "},
            {ARTIFACT, "카탈로그에 경로를 지정하세요(후보: "},
            {ARTIFACT, ", "},
            {ARTIFACT, ")"},
            {ARTIFACT, "만 보관합니다: "},
            {ARTIFACT, "산출물: 경로를 정할 수 없습니다 — 레포 카탈로그에 이미지 안 산출물 경로를 지정하세요(후보: "},
            {ARTIFACT, "없음"},
            {ARTIFACT, "산출물: 임시 컨테이너 생성 실패: "},
            {ARTIFACT, "산출물: 이미지에서 꺼내기 실패("},
            {ARTIFACT, "산출물: docker "},
            {ARTIFACT, " 실패: "},
            {ARTIFACT, "…"},
            // --- WorkerHttpClient: 산출물 업로드 거절 사유(ArtifactPublisher가 "산출물: 업로드 실패 — " 뒤에 붙인다) ---
            {HTTP_CLIENT, "서버 응답 "},
            // --- CloseNoteFolderResolver ---
            {FOLDER, "노트: 카탈로그 노트 폴더 값이 잘못됐습니다: "},
            {FOLDER, " ("},
            {FOLDER, ") — 레포 카탈로그에서 고친 뒤 재시도하세요"},
            {FOLDER, "노트 폴더 고르기 실패: "},
            {FOLDER, ": "},
            {FOLDER, "노트 폴더 고르기 실패(exit="},
            {FOLDER, "): "},
            // --- CloseNoteWriter ---
            {WRITER, "노트 폴더가 볼트 밖입니다: "},
            {WRITER, "-작업"},
            {WRITER, "작업"},
            {WRITER, "netisMaker-진행상황-"},
            {WRITER, "# netisMaker 진행상황 "},
            {WRITER, "[["},
            {WRITER, "]]"},
            {WRITER, "(병합 안 함 · 브랜치 유지)"},
            {WRITER, "(병합 "},
            {WRITER, "- "},
            {WRITER, " — 작업 #"},
            {WRITER, " 종료"},
    };

    // ---------- helpers ----------

    private static JsonNode read(String file) throws IOException {
        return new WorkerRsContractTest().api.readTree(Files.readString(WorkerRsContractTest.DIR.resolve(file), StandardCharsets.UTF_8));
    }
}
