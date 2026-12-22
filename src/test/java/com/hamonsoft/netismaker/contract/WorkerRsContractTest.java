package com.hamonsoft.netismaker.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hamonsoft.netismaker.dto.ActiveWorktreeTaskSummary;
import com.hamonsoft.netismaker.dto.DeployLogChunkRequest;
import com.hamonsoft.netismaker.dto.DeployOverrides;
import com.hamonsoft.netismaker.dto.WorkerHeartbeatRequest;
import com.hamonsoft.netismaker.dto.WorkerResultRequest;
import com.hamonsoft.netismaker.dto.WorkerStartupRequest;
import com.hamonsoft.netismaker.dto.WorkerStartupResponse;
import com.hamonsoft.netismaker.dto.WorkerTaskResponse;
import com.hamonsoft.netismaker.entity.EnvVar;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskMcpSpec;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.git.GitRemotes;
import com.hamonsoft.netismaker.util.ArtifactNames;
import com.hamonsoft.netismaker.util.StackSecretEnv;
import com.hamonsoft.netismaker.workerdaemon.DeployPrebuilder;
import com.hamonsoft.netismaker.workerdaemon.DeployService;
import com.hamonsoft.netismaker.workerdaemon.PrebuildProperties;
import com.hamonsoft.netismaker.workerdaemon.PromptResultParser;
import com.hamonsoft.netismaker.workerdaemon.WorkerHttpClient;
import com.hamonsoft.netismaker.workerdaemon.WorkerProperties;
import com.hamonsoft.netismaker.workerdaemon.deploy.DockerfileSupport;
import com.hamonsoft.netismaker.workerdaemon.deploy.LocalDockerTarget;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.test.util.ReflectionTestUtils;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * worker-rs 계약 골든 파일(worker-rs/contract/)을 지키는 시험 (스펙 2026-11-28-rust-worker-skeleton §9).
 * 실제 Java 클래스에서 만든 내용 == 파일을 단언한다. Rust는 같은 파일을 내장하거나 시험에서 읽는다.
 * 다시 쓰기: ./gradlew test --tests '*WorkerRsContractTest' -Dcontract.update=true --no-daemon
 * 파일은 항상 UTF-8·LF로 쓰고 읽는다(.gitattributes가 체크아웃 때도 LF를 고정한다).
 */
class WorkerRsContractTest {

    static final Path DIR = Path.of("worker-rs", "contract");
    private static final boolean UPDATE = Boolean.parseBoolean(System.getProperty("contract.update", "false"));
    /** 계약 파일을 만드는 시험 클래스 이름이 파일마다 다르다 — 다시 쓰기 명령은 그 파일을 만드는 클래스를 가리켜야 한다. */
    private static String hintFor(String file) {
        String cls;
        if (file.startsWith("cases/job-usage-") && !file.equals("cases/job-usage-paths.json")) cls = "WorkerRsJobsUsageCasesTest";
        else if (file.equals("cases/job-worktree-cleanup.json") || file.equals("cases/job-repo-cache-cleanup.json")) cls = "WorkerRsCleanupCasesTest";
        else if (file.startsWith("cases/job-") || file.startsWith("runtime-status-") || file.equals("deployed-tasks.json")
                || file.equals("usage-call.json")) cls = "WorkerRsJobsCasesTest";
        else if (file.startsWith("cases/patch-")) cls = "WorkerRsPatchCasesTest";
        else if (file.startsWith("patch-") || file.startsWith("close-progress-patch-") || file.equals("close-progress-merged-base.json")) cls = "WorkerRsPatchContractTest";
        else if (file.startsWith("cases/close-") || file.equals("cases/artifact-pick.json") || file.equals("cases/bare-token-mask.json")) cls = "WorkerRsCloseCasesTest";
        else if (file.startsWith("cases/gitlab-") || file.equals("cases/gh-commands.json")) cls = "WorkerRsCloseRequestCasesTest";
        else if (file.startsWith("cases/")) cls = "WorkerRsDeployCasesTest";
        else if (file.contains("close") || file.equals("artifact-upload.json")) cls = "WorkerRsCloseContractTest";
        else cls = "WorkerRsContractTest";
        return "계약 파일이 Java와 다르다. 의도한 변경이면 Rust 쪽도 맞춘 뒤 다시 쓴다: "
                + "./gradlew test --tests '*" + cls + "' -Dcontract.update=true --no-daemon";
    }

    /** API와 같은 매퍼 — 이 API는 사용자 정의 ObjectMapper 설정이 없어 스프링 부트 기본이다(빌더 + JacksonAutoConfiguration이 끄는 날짜·기간 타임스탬프 쓰기). */
    final ObjectMapper api = Jackson2ObjectMapperBuilder.json()
            .featuresToDisable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS,
                    com.fasterxml.jackson.databind.SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
            .build();
    /** Rust가 보내는 모양 — null 칸 없음. */
    private final ObjectMapper nonNull = api.copy().setSerializationInclusion(JsonInclude.Include.NON_NULL);

    // ---------- constants ----------

    @Test
    void constantsMatchJavaSources() throws Exception {
        ObjectNode c = api.createObjectNode();
        ArrayNode secrets = c.putArray("secretEnvNames");
        StackSecretEnv.NAMES.forEach(secrets::add);
        ObjectNode statuses = c.putObject("taskStatuses");
        for (TaskStatus s : TaskStatus.values()) statuses.put(s.name(), s.dbValue());
        ArrayNode kinds = c.putArray("kinds");
        for (WorkerTaskResponse.Kind k : WorkerTaskResponse.Kind.values()) kinds.add(k.name());
        ArrayNode supports = c.putArray("supports");
        // 패키지 전용 상수 — 운영 코드를 바꾸지 않고 리플렉션으로 읽는다
        String supportsConst = (String) ReflectionTestUtils.getField(WorkerHttpClient.class, "SUPPORTS");
        assertThat(supportsConst).isNotBlank();
        Arrays.stream(supportsConst.split(",")).forEach(supports::add);
        // 배포 설정 기본값 - 설정 레코드의 compact 생성자 기본값에서 읽고, yml의 ${ENV:기본값}과도 맞는지 deployDefaultsMatchWorkerProperties가 본다
        WorkerProperties.Deploy d = defaultDeploy();
        ObjectNode dd = c.putObject("deployDefaults");
        dd.put("portRange", d.portRange());
        dd.put("defaultPort", d.defaultContainerPort());
        dd.put("buildTimeoutMinutes", d.buildTimeout().toMinutes());
        dd.put("dockerfileTimeoutMinutes", d.dockerfileTimeout().toMinutes());
        dd.put("prebuildTimeoutMinutes", new PrebuildProperties(null, null).timeout().toMinutes());
        dd.put("healthcheckSeconds", d.healthCheckSeconds());
        dd.put("readinessSeconds", d.readinessSeconds());
        dd.put("readinessPath", d.readinessPath());
        dd.put("publicNetwork", d.publicAccess().network());
        // OVERRIDE_CONTAINER_DIR은 docker cp용으로 끝에 '/'가 붙어 있다 - 계약 값은 슬래시 없는 폴더 이름
        String overrideDir = (String) ReflectionTestUtils.getField(LocalDockerTarget.class, "OVERRIDE_CONTAINER_DIR");
        assertThat(overrideDir).endsWith("/");
        c.put("deployOverrideContainerDir", overrideDir.substring(0, overrideDir.length() - 1));
        c.put("imageDirArtifact", ArtifactNames.IMAGE_DIR);
        checkJson("constants.json", c);
    }

    /**
     * claude 자식 env에 붙이는 git 긴 경로 설정 — {@code GIT_CONFIG_COUNT} 값마다 붙일 세 칸(거부면 null).
     * Rust {@code repo::long_paths_config_env}가 같은 사례를 따른다(worker-rs/tests/claude.rs). 사례는 git 2.55로 확인한 경계값이다.
     */
    @Test
    void claudeChildGitEnvMatchesJava() throws Exception {
        Class<?> workerGit = Class.forName("com.hamonsoft.netismaker.workerdaemon.WorkerGit"); // 패키지 전용 클래스
        ArrayNode cases = api.createArrayNode();
        java.util.Arrays.asList(null, "", "0", "2", " 2", "\t2", "+1", "-0", "007", "2147483646",
                "2 ", " ", "+", "-", "abc", "1.5", "-1", "2147483647", "2147483648", "99999999999999999999").forEach(count -> {
            ObjectNode row = cases.addObject();
            row.put("count", count);
            Map<?, ?> env = ReflectionTestUtils.invokeMethod(workerGit, "longPathsEnv", count);
            row.set("env", api.valueToTree(env));
        });
        checkJson("claude-git-env.json", cases);
    }

    @Test
    void analysisPromptMatchesWorkerYml() throws Exception {
        String yml = Files.readString(Path.of("src", "main", "resources", "application-worker.yml"), StandardCharsets.UTF_8);
        Map<?, ?> root = new Yaml().load(yml);
        Object template = ((Map<?, ?>) ((Map<?, ?>) root.get("netis-maker")).get("worker")).get("prompt-template");
        assertThat(template).isInstanceOf(String.class);
        checkText("analysis-prompt.txt", ((String) template).replace("\r\n", "\n"));
    }

    // ---------- API response shapes ----------

    @Test
    void claimAnalysisMatchesForAnalysis() throws Exception {
        Task t = Task.create("acme/widgets", "main", "위젯 목록 검색 추가",
                "목록 화면에 검색 상자를 추가합니다.\n두 번째 줄: 한글과 English 혼합", "requester-1", 3,
                List.of(new TaskMcpSpec("docs", "http://localhost:9/mcp", "http")), "sonnet", "high");
        ReflectionTestUtils.setField(t, "id", 1L);
        t.setGitUrl(null);
        checkJson("claim-analysis.json", api.valueToTree(WorkerTaskResponse.forAnalysis(t)));
    }

    @Test
    void startupResponseMatchesDto() throws Exception {
        var dto = new WorkerStartupResponse(
                List.of(new WorkerStartupResponse.Recovered(3L, TaskStatus.IN_PROGRESS, TaskStatus.PENDING)),
                List.of(7L));
        checkJson("startup-response.json", api.valueToTree(dto));
        String content = Files.readString(DIR.resolve("startup-response.json"), StandardCharsets.UTF_8);
        assertThat(api.readValue(content, WorkerStartupResponse.class)).isEqualTo(dto);
    }

    // ---------- request bodies (what Rust sends) ----------

    @Test
    void requestBodiesAreReadableAndStable() throws Exception {
        var usage = new WorkerResultRequest.UsageReport(new BigDecimal("0.12"), 100L, 50L, 0L, 0L);
        var ok = new WorkerResultRequest("w-1", TaskStatus.COMPLETED,
                "## 1. 요구사항 요약\n내용", "[]", null, 1234L, null,
                null, null, null, null, null,
                null, null, null, null, null,
                null, null, null, null, usage);
        var failed = new WorkerResultRequest("w-1", TaskStatus.FAILED,
                null, null, null, 500L, "분석 시간 초과",
                null, null, null, null, null,
                null, null, null, null, null,
                null, null, null, null, null);
        var heartbeat = new WorkerHeartbeatRequest("w-1", "host-a", "0.1.0", true, "UP", List.of("docs"), 0,
                "env-token", OffsetDateTime.of(2026, 12, 31, 0, 0, 0, 0, ZoneOffset.UTC), 0);
        var startup = new WorkerStartupRequest(List.of(3L, 7L));

        requestBody("result-analysis-ok.json", ok, WorkerResultRequest.class);
        requestBody("result-analysis-failed.json", failed, WorkerResultRequest.class);
        requestBody("heartbeat.json", heartbeat, WorkerHeartbeatRequest.class);
        requestBody("startup-request.json", startup, WorkerStartupRequest.class);
    }

    <T> void requestBody(String file, T expected, Class<T> type) throws IOException {
        // 기대 DTO를 null 제외로 쓴 것이 파일이다. usage.empty는 isEmpty()가 만드는 속성이라 Rust가 보내지 않는다 — 뺀다.
        checkJson(file, withoutUsageEmpty(nonNull.valueToTree(expected)));

        String content = Files.readString(DIR.resolve(file), StandardCharsets.UTF_8);
        T read = api.readValue(content, type);
        assertThat(read).as(file + " 을 API 매퍼로 읽은 DTO").isEqualTo(expected);
        assertThat(api.readTree(nonNull.writeValueAsString(withoutUsageEmpty(nonNull.valueToTree(read))))).as(file + " 재직렬화")
                .isEqualTo(api.readTree(content));
    }

    private static JsonNode withoutUsageEmpty(JsonNode node) {
        if (node.has("usage") && node.get("usage").isObject()) ((ObjectNode) node.get("usage")).remove("empty");
        return node;
    }

    // ---------- parser / mask cases ----------

    private static final String S1 = "## 1. 요구사항 요약\n목록 화면에 검색 상자를 추가한다.\n\n";
    private static final String S2 = "## 2. 영향 범위\n- 수정 예상 파일: 목록 화면\n\n";
    private static final String S3 = "## 3. 접근 방법\n입력값으로 서버 쪽 조회를 거른다.\n\n";
    private static final String S4 = "## 4. Subtask 분해\n"
            + "- **검색 API 추가**: 조회 조건을 받는다\n"
            + "  - 대상 파일: `src/api/search.ts`, `src/api/index.ts`\n"
            + "  - 예상 LoC: 약 30줄\n"
            + "  - 위험도: M\n"
            + "  - 설명: 쿼리 매개변수를 추가한다\n"
            + "- **검색 상자 화면**: 입력 상자를 붙인다\n"
            + "  - 대상 파일: `src/ui/List.vue`\n"
            + "  - 예상 LoC: 약 20줄\n"
            + "  - 위험도: L\n"
            + "  - 설명: 입력 지연을 둔다\n\n";
    private static final String S5 = "## 5. 위험 요소 및 미해결 질문\n- 없음\n";
    private static final String NBSP = "\u00a0";
    private static final String IDEOGRAPHIC_SPACE = "\u3000";

    @Test
    void parserCasesMatchJavaParser() throws Exception {
        String full = S1 + S2 + S3 + S4 + S5;
        Map<String, String> inputs = new LinkedHashMap<>();
        inputs.put("normal", full);
        inputs.put("no-section-4", S1 + S2 + S3 + S5);
        inputs.put("section-4-empty-body", S1 + S2 + S3 + "## 4. Subtask 분해\n본문이 비어 있다\n\n" + S5);
        inputs.put("no-section-5", S1 + S2 + S3 + S4);
        inputs.put("missing-section-2", S1 + S3 + S4 + S5);
        inputs.put("empty-input", "");
        inputs.put("duplicate-section-number",
                S1 + S2 + S3 + S4 + "## 4. Subtask 분해\n- **뒤쪽 항목**: 나중 것이 이긴다\n\n" + S5);
        inputs.put("low-korean-ratio", "## 1. Summary\nAdd a search box to the list screen.\n\n"
                + "## 2. Scope\n- files: list view\n\n## 3. Approach\nFilter on the server side.\n\n"
                + "## 4. Subtasks\n- **Search API**: accept a filter\n  - 위험도: L\n\n## 5. Risks\n- none\n");
        inputs.put("crlf-line-endings", full.replace("\n", "\r\n"));
        inputs.put("ideographic-space-after-hashes", full.replace("## 2.", "##" + IDEOGRAPHIC_SPACE + "2."));
        inputs.put("nbsp-after-hashes", full.replace("## 3.", "##" + NBSP + "3."));
        inputs.put("fullwidth-section-number", full.replace("## 1.", "## \uff11."));
        inputs.put("nbsp-after-subtask-colon", full.replace("**검색 API 추가**: ", "**검색 API 추가**:" + NBSP));

        PromptResultParser parser = new PromptResultParser();
        ArrayNode cases = api.createArrayNode();
        inputs.forEach((name, input) -> {
            ObjectNode c = cases.addObject();
            c.put("name", name);
            c.put("input", input);
            try {
                PromptResultParser.ParseResult r = parser.parse(input);
                c.put("ok", true);
                c.put("subtasksJson", r.subtasksJson());
                ArrayNode w = c.putArray("warnings");
                r.warnings().forEach(w::add);
            } catch (PromptResultParser.ParseException e) {
                c.put("ok", false);
                c.put("error", e.getMessage());
            }
        });
        // 시험 입력이 의도한 분기를 지나가는지 최소한만 본다 (나머지 결과는 Java 파서가 기준)
        assertThat(caseWhere(cases, "name", "normal").get("ok").asBoolean()).isTrue();
        assertThat(api.readTree(caseWhere(cases, "name", "normal").get("subtasksJson").asText())).hasSize(2);
        assertThat(caseWhere(cases, "name", "missing-section-2").get("ok").asBoolean()).isFalse();
        assertThat(caseWhere(cases, "name", "empty-input").get("ok").asBoolean()).isFalse();
        checkJson("parser-cases.json", cases);
    }

    @Test
    void maskCasesMatchGitRemotes() throws Exception {
        List<String> inputs = new ArrayList<>(List.of(
                "https://oauth2:tok@host/x",
                "http://user:pw@h:8080/a",
                "https://host/plain/path.git",
                "clone https://oauth2:aaa@h1/x.git and http://u:bbb@h2/y.git done",
                "://user@host",
                "https://oauth2:tok@" + NBSP + "host/x",
                "https://u:pw" + NBSP + "x@h/x",
                "line one https://oauth2:tok@h/x\nline two no secret\nline three http://a:b@c/d\n"));
        ArrayNode cases = api.createArrayNode();
        for (String in : inputs) {
            ObjectNode c = cases.addObject();
            c.put("input", in);
            c.put("output", GitRemotes.mask(in));
        }
        // mask cases have no name field (adding one would change the golden file): looked up by input
        assertThat(caseWhere(cases, "input", "https://oauth2:tok@host/x").get("output").asText()).isEqualTo("https://***@host/x");
        assertThat(caseWhere(cases, "input", "://user@host").get("output").asText()).isEqualTo("://user@host");
        checkJson("mask-cases.json", cases);
    }

    // ---------- deploy / undeploy (phase 2) ----------

    private static final String FAKE_SHA = "0123456789abcdef0123456789abcdef01234567";

    /** 배포 claim 시험용 작업 — 가짜 값만(공개 저장소). */
    private static Task deployTask() {
        Task t = Task.create("acme/widgets", "main", "위젯 목록 검색 추가",
                "목록 화면에 검색 상자를 추가합니다.", "requester-1", 3, List.of(), "sonnet", "high");
        ReflectionTestUtils.setField(t, "id", 9000001L);
        t.setGitUrl(null);
        t.setHeadBranch("feature/x");
        t.setHeadSha(FAKE_SHA);
        t.setEnvVars(List.of(new EnvVar("APP_MODE", "dev", false), new EnvVar("DB_PASSWORD", "fake-password-123", true)));
        return t;
    }

    private static WorkerTaskResponse deployClaim() {
        return WorkerTaskResponse.forDeploy(deployTask(),
                new WorkerTaskResponse.PrebuildSpec("mvn -o -q package", "target/*.war", "jdk8-maven"));
    }

    @Test
    void deployClaimsMatchFactories() throws Exception {
        LinkedHashMap<String, String> entries = new LinkedHashMap<>();
        entries.put("jdbc.username", "netis");   // 일부러 사전순이 아닌 순서 — 항목 순서는 보존돼야 한다
        entries.put("jdbc.url", "jdbc:mysql://db.example.test:3306/netis");
        var overrides = new DeployOverrides(
                List.of(new EnvVar("SPRING_DATASOURCE_URL", "jdbc:mysql://db.example.test:3306/netis", false),
                        new EnvVar("SPRING_DATASOURCE_PASSWORD", "fake-password-123", true)),
                List.of(new DeployOverrides.FileOverride("WEB-INF/classes/app.properties", entries)),
                "netis@db.example.test:3306/netis", null);
        WorkerTaskResponse withOverrides = deployClaim().withDeployOverrides(overrides);
        WorkerTaskResponse withError = deployClaim()
                .withDeployOverrides(DeployOverrides.failed("배포 덮어쓰기 준비 실패: IllegalStateException"));
        WorkerTaskResponse undeploy = WorkerTaskResponse.forUndeploy(deployTask());

        checkJson("claim-deploy.json", api.valueToTree(deployClaim()));
        checkJson("claim-deploy-overrides.json", api.valueToTree(withOverrides));
        checkJson("claim-deploy-override-error.json", api.valueToTree(withError));
        checkJson("claim-undeploy.json", api.valueToTree(undeploy));

        // 파일 텍스트에서도 항목 순서가 보존돼 있어야 한다(JsonNode 비교는 객체 키 순서를 보지 않는다)
        String text = Files.readString(DIR.resolve("claim-deploy-overrides.json"), StandardCharsets.UTF_8);
        assertThat(text.indexOf("jdbc.username")).isPositive().isLessThan(text.indexOf("jdbc.url"));
        // 파일을 API 매퍼로 읽으면 같은 DTO
        assertThat(api.readValue(text, WorkerTaskResponse.class)).isEqualTo(withOverrides);
        assertThat(api.readValue(Files.readString(DIR.resolve("claim-deploy.json"), StandardCharsets.UTF_8),
                WorkerTaskResponse.class)).isEqualTo(deployClaim());
        // 의도한 모양만 최소한으로 본다
        JsonNode claim = api.readTree(Files.readString(DIR.resolve("claim-deploy.json"), StandardCharsets.UTF_8));
        assertThat(claim.get("kind").asText()).isEqualTo("DEPLOY");
        assertThat(claim.get("envVars")).hasSize(2);
        assertThat(claim.get("prebuild").get("toolchain").asText()).isEqualTo("jdk8-maven");
        assertThat(claim.get("deployOverrides").isNull()).isTrue();
    }

    @Test
    void deployResultBodiesAreReadableAndStable() throws Exception {
        var deployed = WorkerResultRequest.deployed("w-1", "https://task-9000001.example.test",
                "0123456789ab", 19001, "netis-task-9000001:0123456", 123456L,
                "[기존 Dockerfile 사용]\n[containerPort=8080]\n", FAKE_SHA);
        var failed = WorkerResultRequest.deployFailed("w-1", "docker build 실패 (exit=1)",
                "$ docker build -t netis-task-9000001:0123456 .\n");
        var undeployed = WorkerResultRequest.undeployed("w-1", "container netis-task-9000001 중지/제거");
        requestBody("result-deployed.json", deployed, WorkerResultRequest.class);
        requestBody("result-deploy-failed.json", failed, WorkerResultRequest.class);
        requestBody("result-undeployed.json", undeployed, WorkerResultRequest.class);
        assertThat(deployed.status()).isEqualTo(TaskStatus.DEPLOYED);
        assertThat(failed.status()).isEqualTo(TaskStatus.DEPLOY_FAILED);
        assertThat(undeployed.status()).isEqualTo(TaskStatus.PR_CREATED);
    }

    @Test
    void deployLogChunkAndActiveTasksShapes() throws Exception {
        requestBody("deploy-log-chunk.json", new DeployLogChunkRequest(3, "Step 1/5 : FROM tomcat:9\n"),
                DeployLogChunkRequest.class);
        // 응답 모양 — API 매퍼로 만들고, 파일을 같은 매퍼로 읽으면 같은 목록
        var active = List.of(new ActiveWorktreeTaskSummary(5L, TaskStatus.DEPLOYING),
                new ActiveWorktreeTaskSummary(6L, TaskStatus.IMPLEMENTING));
        checkJson("active-worktree-tasks.json", api.valueToTree(active));
        String content = Files.readString(DIR.resolve("active-worktree-tasks.json"), StandardCharsets.UTF_8);
        assertThat(api.readValue(content, new TypeReference<List<ActiveWorktreeTaskSummary>>() {})).isEqualTo(active);
    }

    @Test
    void dockerfilePromptMatchesWorkerYml() throws Exception {
        Object template = deployYml().get("dockerfile-prompt-template");
        assertThat(template).isInstanceOf(String.class);
        checkText("dockerfile-prompt.txt", ((String) template).replace("\r\n", "\n"));
    }

    @Test
    void deployTextsMatchJavaConstants() throws Exception {
        checkJson("deploy-texts.json", deployTexts());
        // 규칙·블록은 Java 상수 그대로 — 빈 값이 아니고 CR이 없어야 한다(checkJson이 파일 쪽 CR을 이미 본다)
        JsonNode t = api.readTree(Files.readString(DIR.resolve("deploy-texts.json"), StandardCharsets.UTF_8));
        for (String group : List.of("rules", "blocks")) {
            t.get(group).fields().forEachRemaining(e -> assertThat(e.getValue().asText())
                    .as(group + "." + e.getKey()).isNotBlank().doesNotContain("\r"));
        }
        assertThat(t.get("startupFailureMarkers")).isNotEmpty();
    }

    @Test
    void deployTextFragmentsExistInJavaSources() throws Exception {
        assertThat(FRAGMENTS.length).as("조각 수").isGreaterThanOrEqualTo(45);
        java.util.Set<String> seen = new java.util.HashSet<>();
        Map<String, String> sources = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        for (String[] f : FRAGMENTS) {
            assertThat(seen.add(f[0] + "|" + f[1])).as("중복 조각: " + f[1]).isTrue();
            String src = sources.computeIfAbsent(f[0], file -> {
                try {
                    return Files.readString(SRC.resolve(file), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new IllegalStateException(file + " 을 읽지 못함", e);
                }
            });
            if (!src.contains(f[1])) missing.add(f[0] + " 에서 사라진 조각: " + f[1]);
        }
        assertThat(missing).as("Java 소스에서 사라지거나 바뀐 문구 조각 — Rust 쪽도 맞춘 뒤 FRAGMENTS를 고치고 계약 파일을 다시 쓴다").isEmpty();
        // 파일의 조각 목록 == FRAGMENTS (deployTextsMatchJavaConstants도 같은 내용을 본다)
        JsonNode fromFile = api.readTree(Files.readString(DIR.resolve("deploy-texts.json"), StandardCharsets.UTF_8)).get("fragments");
        assertThat(fromFile).hasSize(FRAGMENTS.length);
        for (int i = 0; i < FRAGMENTS.length; i++) {
            assertThat(fromFile.get(i).get("file").asText()).isEqualTo(FRAGMENTS[i][0]);
            assertThat(fromFile.get(i).get("text").asText()).isEqualTo(FRAGMENTS[i][1]);
        }
    }

    @Test
    void deployDefaultsMatchWorkerProperties() throws Exception {
        WorkerProperties.Deploy d = defaultDeploy();
        Map<?, ?> yml = deployYml();
        // yml의 ${ENV:기본값}의 기본값 == 설정 레코드 기본값 == constants.json
        assertThat(ymlDefault(yml.get("port-range"))).isEqualTo(d.portRange());
        assertThat(ymlDefault(yml.get("default-container-port"))).isEqualTo(String.valueOf(d.defaultContainerPort()));
        assertThat(ymlDefault(yml.get("build-timeout"))).isEqualTo(d.buildTimeout().toMinutes() + "m");
        assertThat(ymlDefault(yml.get("dockerfile-timeout"))).isEqualTo(d.dockerfileTimeout().toMinutes() + "m");
        assertThat(ymlDefault(((Map<?, ?>) yml.get("prebuild")).get("timeout")))
                .isEqualTo(new PrebuildProperties(null, null).timeout().toMinutes() + "m");
        assertThat(ymlDefault(yml.get("health-check-seconds"))).isEqualTo(String.valueOf(d.healthCheckSeconds()));
        assertThat(ymlDefault(yml.get("readiness-seconds"))).isEqualTo(String.valueOf(d.readinessSeconds()));
        assertThat(ymlDefault(yml.get("readiness-path"))).isEqualTo(d.readinessPath());
        assertThat(((Map<?, ?>) yml.get("public-access")).get("network")).isEqualTo(d.publicAccess().network());
        JsonNode constants = api.readTree(Files.readString(DIR.resolve("constants.json"), StandardCharsets.UTF_8));
        JsonNode dd = constants.get("deployDefaults");
        assertThat(dd.get("portRange").asText()).isEqualTo("19000-19099");
        assertThat(dd.get("defaultPort").asInt()).isEqualTo(8080);
        assertThat(dd.get("buildTimeoutMinutes").asInt()).isEqualTo(30);
        assertThat(dd.get("dockerfileTimeoutMinutes").asInt()).isEqualTo(10);
        assertThat(dd.get("prebuildTimeoutMinutes").asInt()).isEqualTo(20);
        assertThat(dd.get("healthcheckSeconds").asInt()).isEqualTo(15);
        assertThat(dd.get("readinessSeconds").asInt()).isEqualTo(40);
        assertThat(dd.get("readinessPath").asText()).isEqualTo("/");
        assertThat(dd.get("publicNetwork").asText()).isEqualTo("netis-deploy");
        assertThat(constants.get("deployOverrideContainerDir").asText()).isEqualTo("/opt/netis-override");
        assertThat(constants.get("imageDirArtifact").asText()).isEqualTo("/opt/netis-artifact");
    }

    private static WorkerProperties.Deploy defaultDeploy() {
        return new WorkerProperties.Deploy(null, null, 0, null, null, null, null, 0, 0, null, null, 0, 0, 0, null, 0, null);
    }

    private static Map<?, ?> deployYml() throws IOException {
        String yml = Files.readString(Path.of("src", "main", "resources", "application-worker.yml"), StandardCharsets.UTF_8);
        Map<?, ?> root = new Yaml().load(yml);
        return (Map<?, ?>) ((Map<?, ?>) ((Map<?, ?>) root.get("netis-maker")).get("worker")).get("deploy");
    }

    /** "${ENV_NAME:기본값}" → 기본값. 자리표시자가 아니면 그대로. */
    private static String ymlDefault(Object raw) {
        String s = String.valueOf(raw);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\$\\{[^:}]+:(.*)}").matcher(s);
        return m.matches() ? m.group(1) : s;
    }

    private ObjectNode deployTexts() {
        ObjectNode root = api.createObjectNode();
        ObjectNode rules = root.putObject("rules");
        rules.put("noBuild", (String) ReflectionTestUtils.getField(DeployService.class, "DOCKERFILE_NO_BUILD_RULE"));
        rules.put("configOverride", (String) ReflectionTestUtils.getField(DeployService.class, "CONFIG_OVERRIDE_RULE"));
        // 자리표시자 %s 하나에 이미지 목록(", "로 이은 것)이 들어간다 — "%s" 한 개를 넣어 틀을 그대로 얻는다
        rules.put("regenerate", (String) ReflectionTestUtils.invokeMethod(DeployService.class, "regenerateSection", List.of("%s")));
        // {staged}·{artifact}는 스테이징된 파일 이름·카탈로그 산출물 패턴 자리
        rules.put("prebuildSection", (String) ReflectionTestUtils.invokeMethod(DeployPrebuilder.class, "promptSection", "{staged}", "{artifact}"));
        ObjectNode blocks = root.putObject("blocks");
        blocks.put("javaLocale", DockerfileSupport.JAVA_LOCALE_BLOCK);
        blocks.put("artifactCopy", DockerfileSupport.ARTIFACT_COPY_BLOCK);
        blocks.put("configOverrideTomcat7", DockerfileSupport.appendConfigOverride("", 7));
        blocks.put("configOverrideTomcat8", DockerfileSupport.appendConfigOverride("", 8));
        blocks.put("dockerignorePrebuild", (String) ReflectionTestUtils.getField(DeployPrebuilder.class, "DOCKERIGNORE"));
        ArrayNode markers = root.putArray("startupFailureMarkers");
        @SuppressWarnings("unchecked")
        List<String> list = (List<String>) ReflectionTestUtils.getField(LocalDockerTarget.class, "STARTUP_FAILURE_MARKERS");
        list.forEach(markers::add);
        ArrayNode fragments = root.putArray("fragments");
        for (String[] f : FRAGMENTS) {
            ObjectNode o = fragments.addObject();
            o.put("file", f[0]);
            o.put("text", f[1]);
        }
        return root;
    }

    private static final Path SRC = Path.of("src", "main", "java", "com", "hamonsoft", "netismaker");
    private static final String MAIN_LOOP = "workerdaemon/WorkerMainLoop.java";
    private static final String DEPLOY_SERVICE = "workerdaemon/DeployService.java";
    private static final String PREBUILDER = "workerdaemon/DeployPrebuilder.java";
    private static final String LOCAL_DOCKER = "workerdaemon/deploy/LocalDockerTarget.java";
    private static final String DNS_TARGET = "workerdaemon/deploy/DnsRegisteringDeployTarget.java";

    /**
     * 사용자에게 보이는 로그 줄·실패 사유의 고정 부분 — 소스에서 사람이 읽고 골랐다(자동 추출 아님).
     * 각 text는 해당 Java 소스 파일 본문에 그대로 있는 글자다(String.contains로 확인): 따옴표 사이 소스 글자이며
     * 이스케이프(\" \n)가 든 조각은 넣지 않았다. 새 문구를 소스에 더하면 여기에도 더한다.
     * Rust는 같은 문구를 같은 글자로 써야 한다(deploy-texts.json의 fragments).
     */
    private static final String[][] FRAGMENTS = {
            // --- DeployService: 실패 사유(DeployException) ---
            {DEPLOY_SERVICE, "head 브랜치 정보 없음 (PR생성 안 된 task?)"},
            {DEPLOY_SERVICE, "미리 빌드 실행기가 없음"},
            {DEPLOY_SERVICE, "설정 파일 덮어쓰기는 미리 빌드가 켜진 레포에서만 됩니다"},
            {DEPLOY_SERVICE, "설정 파일 덮어쓰기는 WAR 산출물에만 됩니다: "},
            {DEPLOY_SERVICE, "레포에 Dockerfile이 있어 설정 파일 덮어쓰기를 붙이지 않습니다 — "},
            {DEPLOY_SERVICE, "베이스 이미지가 레지스트리에 없음: "},
            {DEPLOY_SERVICE, " (다시 생성할 시간이 남지 않음)"},
            {DEPLOY_SERVICE, "생성한 Dockerfile이 Tomcat 설정을 직접 바꿨습니다 — 다시 배포하세요"},
            {DEPLOY_SERVICE, "설정 파일 덮어쓰기는 tomcat 이미지에서만 됩니다: "},
            {DEPLOY_SERVICE, "WAR에 설정 파일이 없습니다: "},
            {DEPLOY_SERVICE, "컨테이너 중지 실패: "},
            {DEPLOY_SERVICE, "Dockerfile 생성 claude exit="},
            {DEPLOY_SERVICE, "claude가 Dockerfile을 생성하지 못함"},
            // --- DeployService: 배포 로그 줄 ---
            {DEPLOY_SERVICE, "[Dockerfile 없음 → claude 생성]"},
            {DEPLOY_SERVICE, "[베이스 이미지 없음] "},
            {DEPLOY_SERVICE, " → claude 다시 생성"},
            {DEPLOY_SERVICE, "[로케일] JAVA_TOOL_OPTIONS=-Duser.language=ko -Duser.country=KR 추가"},
            {DEPLOY_SERVICE, "[로케일] Dockerfile이 이미 정함 — 그대로 둠"},
            {DEPLOY_SERVICE, "[설정 덮어쓰기] tomcat "},
            {DEPLOY_SERVICE, " 블록 추가"},
            {DEPLOY_SERVICE, "[납품 파일] COPY "},
            {DEPLOY_SERVICE, "/ → "},
            {DEPLOY_SERVICE, "/ 추가"},
            {DEPLOY_SERVICE, "[빌드 컨텍스트] .dockerignore를 미리 빌드 산출물만 보내도록 씀"},
            {DEPLOY_SERVICE, " (레포의 .dockerignore 교체)"},
            {DEPLOY_SERVICE, "[기존 Dockerfile 사용]"},
            {DEPLOY_SERVICE, "[경고] Dockerfile이 "},
            {DEPLOY_SERVICE, "/를 쓰지 않음 — 납품 파일이 이미지에 들어가지 않음"},
            {DEPLOY_SERVICE, "/를 쓰지 않음 — 미리 빌드 산출물이 이미지에 들어가지 않을 수 있음"},
            {DEPLOY_SERVICE, "[containerPort="},
            {DEPLOY_SERVICE, "[env 주입: "},
            {DEPLOY_SERVICE, "개 키]"},
            {DEPLOY_SERVICE, "[DB 연결] "},
            {DEPLOY_SERVICE, "[베이스 이미지] "},
            {DEPLOY_SERVICE, "확인 못 함"},
            {DEPLOY_SERVICE, "[빌드 커밋] "},
            {DEPLOY_SERVICE, " — 기록된 head_sha는 "},
            {DEPLOY_SERVICE, ", 브랜치 끝을 빌드"},
            {DEPLOY_SERVICE, "[빌드 커밋] 확인 못 함 — 기록된 head_sha로 이미지 태그"},
            {DEPLOY_SERVICE, "40자 커밋이 아님: "},
            // --- DeployService: 워커 로그(서버 로그, 사용자 화면 밖이지만 같은 문구로 둔다) ---
            {DEPLOY_SERVICE, "배포 덮어쓰기 사본 정리 실패 {}건: {}"},
            {DEPLOY_SERVICE, "남은 배포 덮어쓰기 사본 정리 실패 {}건: {}"},
            {DEPLOY_SERVICE, "배포 덮어쓰기 사본 폴더를 읽지 못함"},
            {DEPLOY_SERVICE, "빌드 커밋 확인 실패(기록된 head_sha로 이미지 태그)"},
            // --- DeployPrebuilder ---
            {PREBUILDER, "미리 빌드 도구: {}"},
            {PREBUILDER, "미리 빌드 산출물 복사 실패: "},
            {PREBUILDER, "[미리 빌드 산출물] "},
            {PREBUILDER, "[미리 빌드] $ "},
            {PREBUILDER, "미리 빌드 도구 '"},
            {PREBUILDER, "'가 이 워커에 설정되지 않음"},
            {PREBUILDER, "미리 빌드 시간 초과("},
            {PREBUILDER, "미리 빌드 실행 실패: "},
            {PREBUILDER, "미리 빌드 중단(인터럽트)"},
            {PREBUILDER, "미리 빌드 실패 (exit="},
            {PREBUILDER, "[미리 빌드 납품] "},
            {PREBUILDER, "미리 빌드 납품 파일은 "},
            {PREBUILDER, "/ 바로 아래 하나여야 함("},
            {PREBUILDER, "확장자 밖: "},
            {PREBUILDER, "파일 없음"},
            {PREBUILDER, "여러 개: "},
            {PREBUILDER, "복사 실패: "},
            {PREBUILDER, "읽기 실패: "},
            {PREBUILDER, "미리 빌드 산출물 없음: "},
            {PREBUILDER, "미리 빌드 산출물이 일반 파일이 아님: "},
            {PREBUILDER, "미리 빌드 산출물이 여러 개: "},
            // --- LocalDockerTarget ---
            {LOCAL_DOCKER, "배포 docker 데몬: 원격 DOCKER_HOST 사용, publicHost={}"},
            {LOCAL_DOCKER, "DOCKER_HOST가 원격인데 DEPLOY_PUBLIC_HOST="},
            {LOCAL_DOCKER, " — readiness 확인과 deploy_url이 워커 PC를 가리켜 배포가 실패한다. 원격 PC 주소로 설정할 것"},
            {LOCAL_DOCKER, "docker build 실패 (exit="},
            {LOCAL_DOCKER, "설정 파일 사본을 컨테이너에 넣지 못했습니다"},
            {LOCAL_DOCKER, "[헬스체크: 최대 "},
            {LOCAL_DOCKER, "초 — 생존 확인 + HTTP readiness("},
            {LOCAL_DOCKER, "[헬스체크 실패: 컨테이너가 기동 직후 종료 (exit="},
            {LOCAL_DOCKER, "--- container logs ---"},
            {LOCAL_DOCKER, "컨테이너가 기동 직후 종료됨 (exit="},
            {LOCAL_DOCKER, "). 앱 부팅 실패 가능 — 컨테이너 로그 확인."},
            {LOCAL_DOCKER, "[헬스체크 통과: "},
            {LOCAL_DOCKER, "초 — HTTP readiness 확인("},
            {LOCAL_DOCKER, "초간 생존했으나 HTTP 응답 미확인 — liveness 기준으로 배포완료 처리(비-HTTP 앱 가능)]"},
            {LOCAL_DOCKER, "[재시작 정책 부여: --restart unless-stopped]"},
            {LOCAL_DOCKER, "[경고: 재시작 정책 부여 실패 (exit="},
            {LOCAL_DOCKER, ") — 데몬 재시작 시 자동 복구 안 됨]"},
            {LOCAL_DOCKER, "[헬스체크 실패: 앱 기동 실패 ("},
            {LOCAL_DOCKER, "앱 기동 실패 — 컨테이너는 떴지만 앱이 올라오지 않음("},
            {LOCAL_DOCKER, "). 컨테이너 로그 확인."},
            {LOCAL_DOCKER, "HTTP 응답 없음, "},
            {LOCAL_DOCKER, "(docker logs 조회 실패: "},
            {LOCAL_DOCKER, "docker update --restart 실패 (배포는 계속): {}"},
            {LOCAL_DOCKER, "배포 완료: container={} url={}"},
            {LOCAL_DOCKER, "컨테이너 중지/제거: {}"},
            {LOCAL_DOCKER, "앱 기동 실패 컨테이너 중지 실패 {}"},
            {LOCAL_DOCKER, "베이스 이미지 확인 실패 (빌드에 맡김)"},
            {LOCAL_DOCKER, "docker ps 포트 조회 실패 (계속)"},
            // --- DnsRegisteringDeployTarget ---
            {DNS_TARGET, "[공개 주소 DNS 등록 실패: "},
            {DNS_TARGET, "공개 주소 DNS 등록 실패: "},
            {DNS_TARGET, "[공개 주소 DNS 등록: "},
            {DNS_TARGET, "DNS 등록 실패 후 컨테이너 정리 실패"},
            {DNS_TARGET, "공개 주소 DNS 삭제 실패 (다음 GC에서 재시도)"},
            {DNS_TARGET, "공개 주소 DNS 목록 조회 실패 — 이번 주기 DNS 정리 스킵"},
            // --- WorkerMainLoop: processDeploy / processUndeploy / safePostDeployFailure / pollAndProcess ---
            {MAIN_LOOP, "처리 중 예외: "},
            {MAIN_LOOP, "중지 실패: "},
            {MAIN_LOOP, "container netis-task-"},
            {MAIN_LOOP, " 중지/제거"},
            {MAIN_LOOP, "배포 완료: task={} url={} 빌드 커밋={}"},
            {MAIN_LOOP, "(모름)"},
            {MAIN_LOOP, "배포 중지 완료: task={}"},
            {MAIN_LOOP, "작업 claim: id={} kind={} repo={}/{}"},
            {MAIN_LOOP, "작업 처리 중 예외 task={}: {}"},
            {MAIN_LOOP, "next-task 폴링 실패: {}"},
            {MAIN_LOOP, "이전 프로세스가 남긴 배포 덮어쓰기 사본 {}개를 지웠다"},
            {MAIN_LOOP, "남은 배포 덮어쓰기 사본 청소 실패(다음 폴링에 다시): {}"},
            // --- ProcessRunner ---
            {"workerdaemon/ProcessRunner.java", "process timeout ("},
            {"workerdaemon/ProcessRunner.java", "process failed ("},
            {"workerdaemon/ProcessRunner.java", "--- output ---"},
            // --- WarPropertiesOverride / PortAllocator / CloudflareDnsRegistrar ---
            {"workerdaemon/deploy/WarPropertiesOverride.java", "# Symphony 배포 덮어쓰기"},
            {"workerdaemon/deploy/WarPropertiesOverride.java", "덮어쓰기 경로가 루트 밖입니다: "},
            {"workerdaemon/deploy/PortAllocator.java", "사용 가능한 포트가 범위에 없음: "},
            {"workerdaemon/deploy/CloudflareDnsRegistrar.java", "DEPLOY_PUBLIC_DNS_PROVIDER=cloudflare는 DEPLOY_PUBLIC_ACCESS_ENABLED=true일 때만 쓸 수 있다"},
            {"workerdaemon/deploy/CloudflareDnsRegistrar.java", "Cloudflare DNS 설정 누락: "},
            {"workerdaemon/deploy/CloudflareDnsRegistrar.java", "Cloudflare API "},
            {"workerdaemon/deploy/CloudflareDnsRegistrar.java", " 실패 (HTTP "},
            {"workerdaemon/deploy/CloudflareDnsRegistrar.java", "(오류 메시지 없음)"},
            {"workerdaemon/deploy/CloudflareDnsRegistrar.java", "공개 주소 DNS upsert: {} → {}"},
            {"workerdaemon/deploy/CloudflareDnsRegistrar.java", "공개 주소 DNS 삭제: {}"},
    };

    // ---------- file helpers ----------

    /** The one case whose {@code field} equals {@code value} - by content, not by position. */
    private static JsonNode caseWhere(ArrayNode cases, String field, String value) {
        JsonNode found = null;
        for (JsonNode c : cases) {
            if (value.equals(c.path(field).asText(null))) {
                assertThat(found).as("two cases with " + field + "=" + value).isNull();
                found = c;
            }
        }
        assertThat(found).as("no case with " + field + "=" + value).isNotNull();
        return found;
    }

    void checkText(String file, String expected) throws IOException {
        Path p = DIR.resolve(file);
        if (UPDATE) write(p, expected);
        assertThat(p).as(file + " 없음 — " + hintFor(file)).exists();
        String actual = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        assertThat(actual).as(file + " — " + hintFor(file)).isEqualTo(expected);
        assertThat(actual).as(file + " 에 CR이 있다 — LF만 써야 한다").doesNotContain("\r");
    }

    /** 패키지 공용 — WorkerRsDeployCasesTest도 같은 검사·갱신 방식을 쓴다. */
    void checkJson(String file, JsonNode expected) throws IOException {
        Path p = DIR.resolve(file);
        if (UPDATE) write(p, render(expected));
        assertThat(p).as(file + " 없음 — " + hintFor(file)).exists();
        String actual = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        // 문자열 안의 CR은 \r 이스케이프로만 있어야 한다 — 파일 자체는 LF
        assertThat(actual).as(file + " 에 CR이 있다 — LF만 써야 한다").doesNotContain("\r");
        // 숫자 노드 종류(Int/Long/Decimal)가 달라도 같은 JSON 값이면 같게 — 텍스트를 거쳐 다시 읽어 비교한다
        assertThat(api.readTree(actual)).as(file + " — " + hintFor(file)).isEqualTo(api.readTree(api.writeValueAsString(expected)));
    }

    private static void write(Path p, String content) throws IOException {
        Files.createDirectories(p.getParent());
        Files.write(p, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 눈에 안 보이거나 비슷해 보이는 글자 - NBSP·유니코드 공백류·줄 구분자(NEL·LS·PS)·폭 없는 글자·전각 숫자. */
    private static boolean isInvisibleOrConfusable(char ch) {
        return ch == '\u00a0' || ch == '\u00ad' || ch == '\u0085' || ch == '\u1680' || ch == '\u180e'
                || (ch >= '\u2000' && ch <= '\u200f') || ch == '\u2028' || ch == '\u2029' || ch == '\u202f'
                || ch == '\u205f' || ch == '\u2060' || ch == '\u3000' || ch == '\ufeff'
                || (ch >= '\uff10' && ch <= '\uff19');
    }

    /** 들여쓰기 2칸·LF·끝 줄바꿈. 눈에 안 보이는 공백류(NBSP·전각 공백·전각 숫자)는 \\uXXXX로 적어 파일에서도 보이게 한다. */
    private String render(JsonNode node) throws IOException {
        DefaultIndenter indenter = new DefaultIndenter("  ", "\n");
        DefaultPrettyPrinter printer = new DefaultPrettyPrinter()
                .withSeparators(com.fasterxml.jackson.core.util.Separators.createDefaultInstance()
                        .withObjectFieldValueSpacing(com.fasterxml.jackson.core.util.Separators.Spacing.AFTER)).withObjectIndenter(indenter).withArrayIndenter(indenter);
        String json = api.writer(printer).writeValueAsString(node);
        StringBuilder sb = new StringBuilder(json.length() + 16);
        for (int i = 0; i < json.length(); i++) {
            char ch = json.charAt(i);
            if (isInvisibleOrConfusable(ch)) {
                sb.append(String.format("\\u%04x", (int) ch));
            } else {
                sb.append(ch);
            }
        }
        return sb.append('\n').toString();
    }
}
