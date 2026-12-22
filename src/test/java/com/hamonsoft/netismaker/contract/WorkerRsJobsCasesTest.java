package com.hamonsoft.netismaker.contract;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hamonsoft.netismaker.dto.ClaudeCodeUsageBatchRequest;
import com.hamonsoft.netismaker.dto.ClaudeCodeUsageEvent;
import com.hamonsoft.netismaker.dto.DeployedTaskSummary;
import com.hamonsoft.netismaker.dto.WorkerRuntimeStatusRequest;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.workerdaemon.DeployReconcileJob;
import com.hamonsoft.netismaker.workerdaemon.GitRepoCache;
import com.hamonsoft.netismaker.workerdaemon.RepoCacheCleanupJob;
import com.hamonsoft.netismaker.workerdaemon.UsagePathClassifier;
import com.hamonsoft.netismaker.workerdaemon.WorkerHttpClient;
import com.hamonsoft.netismaker.workerdaemon.WorkerProperties;
import com.hamonsoft.netismaker.workerdaemon.WorktreeCleanupJob;
import com.hamonsoft.netismaker.workerdaemon.WorktreeKind;
import com.hamonsoft.netismaker.workerdaemon.WorktreeService;
import com.hamonsoft.netismaker.workerdaemon.deploy.DeployTarget;
import com.hamonsoft.netismaker.workerdaemon.deploy.DockerGcPlanner;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * worker-rs 주기 작업 이식의 계약 — 요청 본문과 순수 판단 사례(스펙 2026-12-22 §7.1). 사용량 줄·꼬리 읽기·상태 파일·회차 사례는
 * {@link WorkerRsJobsUsageCasesTest}에 있다. 모든 {@code out}은 진짜 Java 코드를 돌려 만든다(손으로 쓰지 않는다).
 * 사례 파일은 {@code [{"name","in","out"}]}이고 실패는 {@code "out":{"error":"<Java 예외 메시지>"}}.
 * 다시 쓰기: ./gradlew test --tests '*WorkerRsJobsCasesTest' -Dcontract.update=true --no-daemon
 */
class WorkerRsJobsCasesTest {

    private final WorkerRsContractTest contract = new WorkerRsContractTest();

    @TempDir
    Path tmp;

    /** 이름이 겹치지 않는 사례 목록. 같은 패키지의 다른 계약 시험도 쓴다. */
    static final class Cases {
        final ArrayNode arr;
        private final Set<String> names = new HashSet<>();

        Cases(WorkerRsContractTest contract) {
            arr = contract.api.createArrayNode();
        }

        ObjectNode add(String name) {
            assertThat(names.add(name)).as("중복 사례 이름: " + name).isTrue();
            ObjectNode n = arr.addObject();
            n.put("name", name);
            return n;
        }
    }

    // ---------- request bodies ----------

    @Test
    void deployedTasksShape() throws Exception {
        var list = List.of(new DeployedTaskSummary(11L, TaskStatus.DEPLOYED),
                new DeployedTaskSummary(12L, TaskStatus.DEPLOY_LOST),
                new DeployedTaskSummary(13L, TaskStatus.DEPLOYING));
        contract.checkJson("deployed-tasks.json", contract.api.valueToTree(list));
    }

    /** 진짜 DeployReconcileJob + WorkerHttpClient가 보낸 본문 — 11은 컨테이너가 없고 12는 돈다. */
    @Test
    void runtimeStatusBodiesMatchReconcileJob() throws Exception {
        var tasks = List.of(new DeployedTaskSummary(11L, TaskStatus.DEPLOYED),
                new DeployedTaskSummary(12L, TaskStatus.DEPLOY_LOST));
        Map<String, String> bodies = new LinkedHashMap<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/", ex -> {
                byte[] in = ex.getRequestBody().readAllBytes();
                byte[] out = new byte[0];
                if ("GET".equals(ex.getRequestMethod())) {
                    out = contract.api.writeValueAsBytes(tasks);
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                } else {
                    bodies.put(ex.getRequestURI().getRawPath(), new String(in, StandardCharsets.UTF_8));
                }
                ex.sendResponseHeaders(200, out.length == 0 ? -1 : out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            server.start();
            WorkerProperties props = serverProps(server);
            var deploy = new WorkerProperties.Deploy(null, null, 0, null, null, null, null, 0, 0, null,
                    null, 0, 0, 0, null, 0, null);
            when(props.deploy()).thenReturn(deploy);
            DeployTarget target = mock(DeployTarget.class);
            when(target.status("netis-task-11")).thenReturn(DeployTarget.DeployStatus.STOPPED);
            when(target.status("netis-task-12")).thenReturn(DeployTarget.DeployStatus.RUNNING);
            new DeployReconcileJob(new WorkerHttpClient(props), target, props).reconcile();
        } finally {
            server.stop(0);
        }
        assertThat(bodies).containsOnlyKeys("/worker/tasks/11/runtime-status", "/worker/tasks/12/runtime-status");
        runtimeStatusFile("runtime-status-lost.json", bodies.get("/worker/tasks/11/runtime-status"), false);
        runtimeStatusFile("runtime-status-recovered.json", bodies.get("/worker/tasks/12/runtime-status"), true);
    }

    private void runtimeStatusFile(String file, String sent, boolean running) throws IOException {
        contract.checkJson(file, contract.api.readTree(sent));
        var read = contract.api.readValue(sent, WorkerRuntimeStatusRequest.class);
        assertThat(read.running()).isEqualTo(running);
        assertThat(read.workerId()).isEqualTo("w-1");
    }

    /** 진짜 WorkerHttpClient.postClaudeCodeUsage가 보낸 요청 — bodyText는 보낸 글자 그대로(occurredAt 숫자 표기 포함). */
    @Test
    void usageCallMatchesWorkerHttpClient() throws Exception {
        var at = OffsetDateTime.ofInstant(Instant.ofEpochSecond(1_796_000_523L, 456_000_000), ZoneOffset.UTC);
        var full = new ClaudeCodeUsageEvent("msg_1:req_1", at, "SYMPHONY", "claude-opus-5-5", "standard",
                "standard", "cli", "session-1", true, 10, 20, 30, 40, 50);
        var sparse = new ClaudeCodeUsageEvent("msg_2", at.withOffsetSameInstant(ZoneOffset.ofHours(9)).withNano(0),
                "DIRECT", "unknown", null, null, null, null, false, 0, 0, 0, 0, 0);
        ObjectNode root = contract.api.createObjectNode();
        List<ObjectNode> seen = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/", ex -> {
                ObjectNode rec = contract.api.createObjectNode();
                rec.put("method", ex.getRequestMethod());
                rec.put("path", ex.getRequestURI().getRawPath());
                ArrayNode headers = rec.putArray("headers");
                ex.getRequestHeaders().keySet().stream()
                        .filter("X-Worker-API-Key"::equalsIgnoreCase)
                        .forEach(k -> headers.add("X-Worker-API-Key"));
                rec.put("bodyText", new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                seen.add(rec);
                byte[] out = "{\"received\":0,\"inserted\":0,\"updated\":0,\"skipped\":0}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            server.start();
            WorkerHttpClient client = new WorkerHttpClient(serverProps(server));
            client.postClaudeCodeUsage(new ClaudeCodeUsageBatchRequest("pc-test", 2, List.of(full, sparse)));
            client.postClaudeCodeUsage(new ClaudeCodeUsageBatchRequest("pc-test", 0, List.of()));
        } finally {
            server.stop(0);
        }
        assertThat(seen).hasSize(2);
        assertThat(seen.get(0).get("bodyText").asText()).contains("1796000523.456000000");
        assertThat(seen.get(0).get("headers")).hasSize(1);
        root.set("with-events", seen.get(0));
        root.set("empty", seen.get(1));
        contract.checkJson("usage-call.json", root);
    }

    private static WorkerProperties serverProps(HttpServer server) {
        WorkerProperties props = mock(WorkerProperties.class);
        when(props.apiBaseUrl()).thenReturn("http://127.0.0.1:" + server.getAddress().getPort());
        when(props.apiKey()).thenReturn("fake-api-key");
        when(props.id()).thenReturn("w-1");
        return props;
    }

    // ---------- docker gc ----------

    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-01T12:00:00Z");

    private static DockerGcPlanner.ContainerInfo c(String name, String state, Integer minutesAgo, String image) {
        return new DockerGcPlanner.ContainerInfo(name, state,
                minutesAgo == null ? null : NOW.minusMinutes(minutesAgo), image);
    }

    private static DockerGcPlanner.ImageInfo img(String tag) {
        return new DockerGcPlanner.ImageInfo(tag, "sha256:" + Math.abs(String.valueOf(tag).hashCode()));
    }

    @Test
    void dockerGcCases() throws Exception {
        Cases cases = new Cases(contract);
        gc(cases, "active-and-protected-keep-images", List.of(
                        c("netis-task-1", "running", 600, "netis-task-1:aaa"),
                        c("netis-task-2", "ReStarting", 600, "netis-task-2:aaa"),
                        c("netis-task-3", "exited", 600, "netis-task-3:aaa"),
                        c("netis-task-4", "RUNNING", null, null),
                        c("netis-task-5", "exited", 600, "netis-task-5:aaa")),
                List.of(img("netis-task-1:new"), img("netis-task-1:aaa"), img("netis-task-2:new"), img("netis-task-2:aaa"),
                        img("netis-task-3:new"), img("netis-task-3:aaa"), img("netis-task-5:new"), img("netis-task-5:aaa")),
                1, Set.of("netis-task-3"));
        gc(cases, "grace-boundary", List.of(
                        c("netis-task-1", "exited", 59, "netis-task-1:a"),
                        c("netis-task-2", "exited", 60, "netis-task-2:a"),
                        c("netis-task-3", "exited", 61, "netis-task-3:a"),
                        c("netis-task-4", "created", null, "netis-task-4:a"),
                        c("netis-task-5", "dead", -5, "netis-task-5:a")),
                List.of(), 1, Set.of());
        gc(cases, "not-owned-ignored", List.of(
                        c("web", "exited", 600, "netis-task-1:a"),
                        c("netis-tasks-1", "exited", 600, null),
                        c("Netis-task-1", "exited", 600, null),
                        c(null, "exited", 600, null),
                        c("netis-task-", "exited", 600, null)),
                List.of(img("nginx:latest"), img("Netis-task-1:a"), img("registry.example/netis-task-1:a"),
                        img(null)), 0, Set.of());
        List<DockerGcPlanner.ImageInfo> many = List.of(img("netis-task-1:c"), img("netis-task-1:b"), img("netis-task-1:a"),
                img("netis-task-2:b"), img("netis-task-2:a"));
        gc(cases, "keep-one", List.of(), many, 1, Set.of());
        gc(cases, "keep-two", List.of(), many, 2, Set.of());
        gc(cases, "in-use-at-end-not-counted-beforehand",
                List.of(c("netis-task-1", "running", 0, "netis-task-1:a")), many, 2, Set.of());
        gc(cases, "in-use-newest-fills-keep-one",
                List.of(c("netis-task-1", "running", 0, "netis-task-1:c")), many, 1, Set.of());
        gc(cases, "untagged-image", List.of(), List.of(img("netis-task-1"), img("netis-task-1"),
                img("netis-task-2:<none>"), img("netis-task-2:x")), 1, Set.of());
        gc(cases, "keep-zero", List.of(), many, 0, Set.of());
        gc(cases, "empty", List.of(), List.of(), 1, Set.of());
        contract.checkJson("cases/job-docker-gc.json", cases.arr);
    }

    private void gc(Cases cases, String name, List<DockerGcPlanner.ContainerInfo> containers,
                    List<DockerGcPlanner.ImageInfo> images, int keep, Set<String> guarded) {
        ObjectNode n = cases.add(name);
        ObjectNode in = n.putObject("in");
        ArrayNode cs = in.putArray("containers");
        containers.forEach(x -> {
            ObjectNode o = cs.addObject();
            o.put("name", x.name());
            o.put("state", x.state());
            o.put("graceRefAt", x.graceRefAt() == null ? null : x.graceRefAt().toInstant().toString());
            o.put("imageRef", x.imageRef());
        });
        ArrayNode is = in.putArray("images");
        images.forEach(x -> is.addObject().put("repoTag", x.repoTag()).put("id", x.id()));
        in.put("now", NOW.toInstant().toString());
        in.put("orphanGraceMinutes", 60);
        in.put("keepImagesPerTask", keep);
        ArrayNode g = in.putArray("protected");
        guarded.stream().sorted().forEach(g::add);
        n.set("out", contract.api.valueToTree(DockerGcPlanner.plan(containers, images, NOW, 60, keep, guarded)));
    }

    // ---------- worktree names ----------

    @Test
    void worktreeNameCases() throws Exception {
        Cases cases = new Cases(contract);
        for (String s : List.of("task-1", "deploy-22", "design-333", "patch-before-4", "patch-after-5",
                "task-0", "task-007", "task--1", "task-+1", "Task-1", "TASK-1", "task-1-x", "task-1 ", " task-1",
                "task-" + "9".repeat(18), "task-1" + "0".repeat(18), "task-", "patch-1", "patch-before-", "other-1",
                "task-１", "")) {
            ObjectNode n = cases.add("name:" + s);
            n.putObject("in").put("dirName", s);
            var parsed = WorktreeKind.parse(s);
            if (parsed.isEmpty()) n.putNull("out");
            else n.putObject("out").put("kind", parsed.get().kind().name()).put("taskId", parsed.get().taskId());
        }
        contract.checkJson("cases/job-worktree-names.json", cases.arr);
    }

    // ---------- OffsetDateTime ----------

    @Test
    void offsetDateTimeCases() throws Exception {
        Cases cases = new Cases(contract);
        for (String s : List.of("2026-12-01T10:20:30Z", "2026-12-01T10:20:30+09:00", "2026-12-01T10:20:30-05:30",
                "2026-12-01T10:20:30.123Z", "2026-12-01T10:20:30.123456789Z", "2026-12-01T10:20:30.1Z",
                "2026-12-01T10:20:30.1234567890Z", "2026-12-01T10:20:30.Z", "2026-12-01T10:20:30,5Z",
                "2026-12-01T10:20Z", "2026-12-01t10:20:30z", "2026-12-01T10:20:30+0900", "2026-12-01T10:20:30+09",
                "2026-12-01T10:20:30+09:00:30", "2026-12-01T10:20:30", "2026-12-01 10:20:30Z",
                "2026-02-30T10:20:30Z", "2028-02-29T00:00:00Z", "2026-12-01T24:00:00Z", "2026-12-01T24:00:01Z",
                "2026-12-31T23:59:60Z", "0001-01-01T00:00:00Z", "0000-01-01T00:00:00Z", "-0001-01-01T00:00:00Z",
                "+12026-01-01T00:00:00Z", "12026-01-01T00:00:00Z", "2026-12-01T10:20:30+18:00",
                "2026-12-01T10:20:30+18:01", "2026-12-01T10:20:30-18:00", "2026-12-01T10:20:30Z ", "")) {
            ObjectNode n = cases.add("at:" + s);
            n.putObject("in").put("text", s);
            ObjectNode out = n.putObject("out");
            try {
                OffsetDateTime at = OffsetDateTime.parse(s);
                out.put("epochSecond", at.toEpochSecond()).put("nano", at.getNano());
            } catch (DateTimeParseException e) {
                out.put("error", e.getMessage());
            }
        }
        contract.checkJson("cases/job-offset-datetime.json", cases.arr);
    }

    // ---------- usage paths ----------

    @Test
    void usagePathCases() throws Exception {
        Cases cases = new Cases(contract);
        int i = 0;
        for (String p : Arrays.asList(null, "", "   ", "C:\\Fake\\Work", "\\\\?\\C:\\Fake", "//?/C:/Fake/",
                "/c/Fake/Home", "/c", "/c/", "/cc/fake", "/1/fake", "C:/Fake//a///b/", "  C:/fake/x  ", "/fake/unix/",
                "//server/share/x", "/", "C:/", "C:/ÄPFEL/İ", "relative\\Dir")) {
            ObjectNode n = cases.add("normalize-" + i++);
            n.putObject("in").put("op", "normalize").put("path", p);
            n.put("out", UsagePathClassifier.normalize(p));
        }
        String home = "C:/fake/home";
        roots(cases, "roots-defaults", "C:\\fake\\home\\wt", "C:\\fake\\home\\netis-maker\\repos", home, List.of());
        roots(cases, "roots-ignored-home-and-drive", "C:/", "C:/fake/home", home,
                Arrays.asList("C:/Fake/Home/", "D:\\", "  ", "~", "/c/fake/home", null));
        roots(cases, "roots-tilde", null, null, home, List.of("~/work", "~\\more", "~user/x", " ~/spaced "));
        roots(cases, "roots-duplicates", "C:/fake/wt", "C:/fake/r/repos", home, List.of("c:\\fake\\WT\\", "/c/fake/wt"));
        roots(cases, "roots-repos-without-parent", "wt", "repos", home, List.of());
        roots(cases, "roots-no-home", "C:/fake/wt", "C:/fake/r/repos", "", List.of("~/work"));
        roots(cases, "roots-nothing", null, null, null, null);

        List<String> accepted = UsagePathClassifier.roots("C:/fake/home/wt", "C:/fake/home/netis-maker/repos", home,
                List.of("D:/fake/extra")).accepted();
        int k = 0;
        for (String cwd : Arrays.asList(null, "", "  ", "C:/fake/home/wt", "C:\\Fake\\Home\\WT\\acme\\widgets\\task-1",
                "C:/fake/home/wt2", "C:/fake/home/netis-maker", "C:/fake/home/netis-maker/close/x",
                "C:/fake/home/netis-maker2", "C:/fake/home/netis-maker-old/a", "/d/fake/extra/a", "\\\\?\\D:\\fake\\extra",
                "D:/fake/extrax", "C:/fake/home", "C:/fake/home/other", "relative/path")) {
            ObjectNode n = cases.add("classify-" + k++);
            ObjectNode in = n.putObject("in");
            in.put("op", "classify").put("cwd", cwd);
            accepted.forEach(in.putArray("roots")::add);
            n.put("out", UsagePathClassifier.classify(cwd, accepted).name());
        }
        // reposDir 부모의 close: netis-maker 루트 없이도 SYMPHONY인지
        List<String> closeOnly = UsagePathClassifier.roots(null, "C:/fake/r/repos", null, null).accepted();
        for (String cwd : List.of("C:/fake/r/close/task-1", "C:/fake/r/closed", "C:/fake/r")) {
            ObjectNode n = cases.add("classify-close-" + cwd);
            ObjectNode in = n.putObject("in");
            in.put("op", "classify").put("cwd", cwd);
            closeOnly.forEach(in.putArray("roots")::add);
            n.put("out", UsagePathClassifier.classify(cwd, closeOnly).name());
        }
        contract.checkJson("cases/job-usage-paths.json", cases.arr);
    }

    private void roots(Cases cases, String name, String worktreeRoot, String reposDir, String home, List<String> conf) {
        ObjectNode n = cases.add(name);
        ObjectNode in = n.putObject("in");
        in.put("op", "roots").put("worktreeRoot", worktreeRoot).put("reposDir", reposDir).put("home", home);
        if (conf == null) in.putNull("configured");
        else conf.forEach(in.putArray("configured")::add);
        n.set("out", contract.api.valueToTree(UsagePathClassifier.roots(worktreeRoot, reposDir, home, conf)));
    }

    // ---------- summaries ----------

    @Test
    void summaryCases() throws Exception {
        Cases cases = new Cases(contract);
        usageSummary(cases, "usage-summary", false, 256);
        usageSummary(cases, "usage-summary-budget-hit", true, 64);
        for (long b : new long[]{0, 1, 1023, 1024, 1536, 1024L * 1024 - 1, 1024L * 1024, 1_610_612_736L,
                1024L * 1024 * 1024 * 1024, 1024L * 1024 * 1024 * 1024 * 1024, 1024L * 1024 * 1024 * 1024 * 1024 * 2}) {
            ObjectNode n = cases.add("human-bytes-" + b);
            n.putObject("in").put("op", "humanBytes").put("bytes", b);
            n.put("out", (String) ReflectionTestUtils.invokeMethod(RepoCacheCleanupJob.class, "humanBytes", b));
        }
        for (int count : new int[]{0, 1, 5, 6, 8}) {
            List<String> items = IntStream.range(0, count).mapToObj(x -> "wt-" + x).toList();
            ObjectNode n = cases.add("abbreviate-" + count);
            ObjectNode in = n.putObject("in");
            in.put("op", "abbreviate");
            items.forEach(in.putArray("items")::add);
            n.put("out", (String) ReflectionTestUtils.invokeMethod(RepoCacheCleanupJob.class, "abbreviate", items));
        }
        worktreeSummary(cases);
        repoCacheSummary(cases);
        contract.checkJson("cases/job-summaries.json", cases.arr);
    }

    private void usageSummary(Cases cases, String name, boolean budgetHit, int maxMb) throws Exception {
        Class<?> result = Class.forName("com.hamonsoft.netismaker.workerdaemon.ClaudeCodeUsageCollector$Result");
        var ctor = result.getDeclaredConstructor(boolean.class, int.class, long.class, int.class, int.class, int.class,
                int.class, int.class, boolean.class, boolean.class, int.class, int.class, int.class);
        ctor.setAccessible(true);
        Object r = ctor.newInstance(false, 1, 2L, 3, 4, 5, 6, 7, budgetHit, true, 8, 9, 10);
        ObjectNode n = cases.add(name);
        ObjectNode in = n.putObject("in");
        in.put("op", "usageSummary").put("files", 1).put("newLines", 2).put("symphony", 3).put("direct", 4)
                .put("directDropped", 5).put("beforeCountFrom", 6).put("unreadable", 7).put("budgetHit", budgetHit)
                .put("inserted", 8).put("updated", 9).put("rejected", 10).put("maxMbPerRun", maxMb);
        Class<?> collector = Class.forName("com.hamonsoft.netismaker.workerdaemon.ClaudeCodeUsageCollector");
        n.put("out", (String) ReflectionTestUtils.invokeMethod(collector, "summary", r, maxMb));
    }

    /** 결과별 개수를 서로 다르게 만들어(7~1) 칸 순서를 묶는다. 락 안 결과는 가짜 GitRepoCache가 레포 이름으로 정한다. */
    private void worktreeSummary(Cases cases) throws Exception {
        Path root = Files.createDirectories(tmp.resolve("wt"));
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("removed", 7);
        counts.put("active", 6);
        counts.put("tooNew", 5);
        counts.put("busy", 4);
        counts.put("gitLocked", 3);
        counts.put("unknown", 2);
        counts.put("failed", 1);
        Set<Long> active = new HashSet<>();
        long id = 0;
        for (var e : counts.entrySet()) {
            for (int x = 0; x < e.getValue(); x++) {
                Path wt = Files.createDirectories(root.resolve("acme").resolve(e.getKey().toLowerCase()).resolve("task-" + ++id));
                if (e.getKey().equals("active")) active.add(id);
                if (!e.getKey().equals("tooNew")) old(wt);
            }
        }
        WorkerProperties props = mock(WorkerProperties.class);
        when(props.worktreeRoot()).thenReturn(root.toString());
        when(props.reposDir()).thenReturn(tmp.resolve("no-repos").toString());
        when(props.worktreeCleanup()).thenReturn(new WorkerProperties.WorktreeCleanup(true, null, 7));
        WorkerHttpClient http = mock(WorkerHttpClient.class);
        when(http.activeWorktreeTasks()).thenReturn(active.stream()
                .map(a -> new com.hamonsoft.netismaker.dto.ActiveWorktreeTaskSummary(a, TaskStatus.IMPLEMENTING)).toList());
        GitRepoCache repos = lockAnswering("com.hamonsoft.netismaker.workerdaemon.WorktreeCleanupJob$Outcome", Map.of(
                "acme/removed", "REMOVED", "acme/gitlocked", "GIT_LOCKED", "acme/unknown", "UNKNOWN"),
                "acme/busy", "acme/failed");
        List<String> lines = capture(WorktreeCleanupJob.class,
                () -> new WorktreeCleanupJob(props, repos, mock(WorktreeService.class), http).cleanup());

        ObjectNode n = cases.add("worktree-cleanup-line");
        ObjectNode in = n.putObject("in");
        in.put("op", "worktreeCleanup").put("retentionDays", 7);
        counts.forEach(in::put);
        assertThat(lines).hasSize(1);
        n.put("out", lines.get(0));
    }

    private void repoCacheSummary(Cases cases) throws Exception {
        Path base = Files.createDirectories(tmp.resolve("repos"));
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("deleted", 6);
        counts.put("recent", 5);
        counts.put("busy", 4);
        counts.put("worktree", 3);
        counts.put("unknown", 2);
        counts.put("failed", 1);
        Map<String, String> locked = new LinkedHashMap<>();
        List<String> busy = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (var e : counts.entrySet()) {
            for (int x = 0; x < e.getValue(); x++) {
                String name = e.getKey() + x;
                String key = "acme/" + name;
                Path cache = Files.createDirectories(base.resolve("acme").resolve(name));
                if (e.getKey().equals("unknown")) continue;                 // .git 없음
                Path git = Files.createDirectories(cache.resolve(".git"));
                Files.createFile(base.resolve("acme").resolve(name + ".lock"));
                if (e.getKey().equals("worktree")) {
                    Path meta = Files.createDirectories(git.resolve("worktrees").resolve("wt1"));
                    Files.createFile(meta.resolve("locked"));
                    old(git.resolve("worktrees"));
                }
                Path marker = Files.createFile(base.resolve("acme").resolve(name + ".last-used"));
                if (!e.getKey().equals("recent")) old(marker);
                if (e.getKey().equals("deleted")) locked.put(key, "DELETED");
                if (e.getKey().equals("busy")) busy.add(key);
                if (e.getKey().equals("failed")) failed.add(key);
            }
        }
        Path leftover = Files.createDirectories(base.resolve(".trash").resolve("acme+gone-1"));
        Files.write(leftover.resolve("pack"), new byte[1536]);

        WorkerProperties props = mock(WorkerProperties.class);
        when(props.reposDir()).thenReturn(base.toString());
        when(props.worktreeRoot()).thenReturn(tmp.resolve("no-wt").toString());
        when(props.repoCacheCleanup()).thenReturn(new WorkerProperties.RepoCacheCleanup(true, null, 30));
        GitRepoCache repos = lockAnswering("com.hamonsoft.netismaker.workerdaemon.RepoCacheCleanupJob$Outcome", locked,
                busy.toArray(String[]::new), failed.toArray(String[]::new));
        List<String> lines = capture(RepoCacheCleanupJob.class, () -> new RepoCacheCleanupJob(props, repos).cleanup());

        ObjectNode n = cases.add("repo-cache-cleanup-lines");
        ObjectNode in = n.putObject("in");
        in.put("op", "repoCacheCleanup").put("unusedDays", 30);
        counts.forEach(in::put);
        in.put("freedBytes", 1536).put("trashLeft", 0);
        in.put("holder", "{repos}/acme/<name>/.git/worktrees/wt1 (git worktree lock)");
        ObjectNode out = n.putObject("out");
        String real = base.toRealPath().toString();
        assertThat(lines).hasSize(4);
        out.put("summary", lines.get(0));
        ArrayNode holders = out.putArray("holders");
        lines.stream().skip(1).map(l -> l.replace(real, "{repos}").replace('\\', '/')).sorted().forEach(holders::add);
    }

    /** tryWithRepoLock만 흉내 낸다: 표에 있으면 그 결과, busy면 empty, failed면 예외. */
    private static GitRepoCache lockAnswering(String enumClass, Map<String, String> outcomes, String busy, String failed)
            throws Exception {
        return lockAnswering(enumClass, outcomes, new String[]{busy}, new String[]{failed});
    }

    private static GitRepoCache lockAnswering(String enumClass, Map<String, String> outcomes, String[] busy,
                                              String[] failed) throws Exception {
        Object[] constants = Class.forName(enumClass).getEnumConstants();
        GitRepoCache repos = mock(GitRepoCache.class);
        when(repos.tryWithRepoLock(anyString(), any())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            if (Arrays.asList(busy).contains(key)) return Optional.empty();
            if (Arrays.asList(failed).contains(key)) throw new IOException("가짜 실패");
            String want = outcomes.get(key);
            assertThat(want).as("락 결과가 정해지지 않은 레포: " + key).isNotNull();
            return Arrays.stream(constants).filter(o -> ((Enum<?>) o).name().equals(want)).findFirst();
        });
        return repos;
    }

    private static void old(Path p) throws IOException {
        Files.setLastModifiedTime(p, FileTime.from(Instant.now().minus(60, ChronoUnit.DAYS)));
    }

    /** 그 클래스 로거의 INFO 줄. 소요 시간만 {ms}로 바꾼다. */
    private static List<String> capture(Class<?> source, Runnable run) {
        Logger logger = (Logger) LoggerFactory.getLogger(source);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            run.run();
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list.stream()
                .filter(e -> e.getLevel() == ch.qos.logback.classic.Level.INFO)
                .map(e -> e.getFormattedMessage().replaceFirst("\\d+ms\\)", "{ms}ms)"))
                .toList();
    }
}
