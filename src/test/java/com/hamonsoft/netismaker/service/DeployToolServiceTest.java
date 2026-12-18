package com.hamonsoft.netismaker.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hamonsoft.netismaker.config.DeployToolProperties;
import com.hamonsoft.netismaker.controller.DeployToolWorkerController;
import com.hamonsoft.netismaker.dto.DeployToolRequest;
import com.hamonsoft.netismaker.dto.DeployToolResponse;
import com.hamonsoft.netismaker.entity.DbConnection;
import com.hamonsoft.netismaker.entity.DbConnectionScope;
import com.hamonsoft.netismaker.entity.DbType;
import com.hamonsoft.netismaker.entity.DeployDbChoice;
import com.hamonsoft.netismaker.entity.EnvVar;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.InterviewStatus;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.repository.DbConnectionRepository;
import com.hamonsoft.netismaker.repository.InterviewSessionRepository;
import com.hamonsoft.netismaker.repository.RepoCatalogRepository;
import com.hamonsoft.netismaker.repository.TaskRepository;
import com.hamonsoft.netismaker.service.applog.AppLogAvailability;
import com.hamonsoft.netismaker.service.applog.DockerLogsLauncher;
import com.hamonsoft.netismaker.service.applog.FakeDockerProcess;
import com.hamonsoft.netismaker.service.deployconfig.DeployOverrideService;
import com.hamonsoft.netismaker.service.deploytool.DeployHttpClient;
import com.hamonsoft.netismaker.service.deploytool.DeployToolLimits;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 배포 작업 도구 실행 — docker는 가짜 launcher, HTTP는 가짜(또는 127.0.0.1의 임시 서버)만 쓴다. */
@Timeout(30)
class DeployToolServiceTest {

    private static final long SID = 5L;
    private static final long TID = 12L;
    private static final String TS = "2026-12-18T01:10:00.000000000Z";
    private static final String TS2 = "2026-12-18T01:10:01.000000000Z";
    private static final String STATUS_FORMAT =
            "state={{json .State}} restarts={{.RestartCount}} created={{.Created}} image={{.Config.Image}}";
    private static final String RUNNING_FORMAT = "{{.State.Running}} {{json .NetworkSettings.Ports}}";
    private static final String RUNNING_19007 = "true {\"8080/tcp\":[{\"HostIp\":\"0.0.0.0\",\"HostPort\":\"19007\"}]}\n";
    private static final String NO_SUCH = "Error: No such container: netis-task-12\n";

    private final InterviewSessionRepository sessionRepo = mock(InterviewSessionRepository.class);
    private final TaskRepository taskRepo = mock(TaskRepository.class);
    private final AppLogAvailability appLog = mock(AppLogAvailability.class);
    private final RecordingLauncher launcher = new RecordingLauncher();
    private final RecordingHttp http = new RecordingHttp();
    private final FakeTransactionManager tx = new FakeTransactionManager();
    private final List<Boolean> sessionReadTx = new CopyOnWriteArrayList<>();
    private InterviewSession session;
    private Task task;

    @BeforeEach
    void setUp() {
        when(appLog.docker()).thenReturn(Optional.of(Path.of("docker")));
        session = InterviewSession.createQuestion("owner/repo", "main", "t", "q", "owner", new ArrayList<>(),
                "claude-opus-5", "high");
        ReflectionTestUtils.setField(session, "id", SID);
        session.setRepoCatalogId(7L);
        session.setStatus(InterviewStatus.RUNNING);
        session.setWorkerId("w1");
        session.setDeployTaskIds(new ArrayList<>(List.of(TID)));
        when(sessionRepo.findActiveById(SID)).thenAnswer(inv -> {
            sessionReadTx.add(TransactionSynchronizationManager.isActualTransactionActive()
                    && TransactionSynchronizationManager.isCurrentTransactionReadOnly());
            return Optional.of(session);
        });

        task = Task.create("owner/repo", "main", "작업 12", "설명", "owner", 3, List.of(), null, null);
        ReflectionTestUtils.setField(task, "id", TID);
        task.setStatus(TaskStatus.DEPLOYED);
        task.setRepoCatalogId(7L);
        task.setDeployedAt(OffsetDateTime.ofInstant(Instant.parse("2026-12-18T01:10:00Z"), ZoneOffset.UTC));
        task.setDeployUrl("http://localhost:19001");
        task.setDeployHostPort(19001);
        task.setHeadBranch("netismaker/task-12-x");
        task.setHeadSha("abc1234def5678901234567890abcdef12345678");
        task.setEnvVars(List.of(new EnvVar("DB_PASSWORD", "dbPassw0rd", true)));
        when(taskRepo.findById(TID)).thenAnswer(inv -> Optional.of(task));
    }

    // ---- 조립 ----

    private DeployToolService service() {
        return service(timeouts(Duration.ofSeconds(5)), 4, true, "localhost");
    }

    private DeployToolService service(DeployToolService.Timeouts timeouts, int maxConcurrent, boolean enabled,
                                      String publicHost) {
        DeployToolProperties props = new DeployToolProperties(enabled, publicHost, maxConcurrent);
        QuestionDeployTaskService deployTasks =
                new QuestionDeployTaskService(props, appLog, taskRepo, mock(InterviewService.class));
        return new DeployToolService(props, deployTasks, sessionRepo, appLog, launcher, tx, http,
                Map.of("GITLAB_TOKEN", "stackPw99"), timeouts);
    }

    private static DeployToolService.Timeouts timeouts(Duration docker) {
        return new DeployToolService.Timeouts(docker, docker, Duration.ofSeconds(5), Duration.ofSeconds(5));
    }

    private static DeployToolRequest status() {
        return new DeployToolRequest("status", null, null, null, null, null);
    }

    private static DeployToolRequest logs(Integer tail, String since, Boolean timestamps) {
        return new DeployToolRequest("logs", tail, since, timestamps, null, null);
    }

    private static DeployToolRequest get(String path) {
        return new DeployToolRequest("http_get", null, null, null, path, null);
    }

    private static FakeDockerProcess done(int code, String out, String err) {
        FakeDockerProcess p = new FakeDockerProcess();
        p.writeOut(out);
        p.writeErr(err);
        p.exit(code);
        return p;
    }

    private static List<String> inspect(String format) {
        return List.of("docker", "inspect", "--type", "container", "--format", format, "netis-task-12");
    }

    // ---- status ----

    @Test
    void status는_고정_inspect_하나만_부른다() {
        launcher.responder = cmd -> done(0, "state={\"Status\":\"running\",\"Health\":{\"Log\":[{\"Output\":\"pw=dbPassw0rd\"}]}}"
                + " restarts=0 created=2026-12-18T01:09:00Z image=netis-task-12:abc1234\n", "");

        DeployToolResponse r = service().run(SID, "w1", null, TID, status());

        assertThat(launcher.commands).containsExactly(inspect(STATUS_FORMAT));
        assertThat(r.ok()).isTrue();
        assertThat(r.truncated()).isFalse();
        String[] lines = r.text().split("\n");
        assertThat(lines[0]).isEqualTo("작업 #12 · 배포완료 · 배포 2026-12-18 10:10 · 브랜치 netismaker/task-12-x · 커밋 abc1234");
        assertThat(lines[1]).startsWith("state=").contains("pw=••••").doesNotContain("dbPassw0rd");
        assertThat(http.uris).isEmpty();
    }

    @Test
    void status_첫_줄은_없는_칸을_뺀다() {
        task.setDeployedAt(null);
        task.setHeadBranch(null);
        task.setHeadSha(null);
        task.setDeployUrl("http://localhost:19001"); // 배포 기록은 URL로 남긴다
        launcher.responder = cmd -> done(0, "state={} restarts=0\n", "");

        DeployToolResponse r = service().run(SID, "w1", null, TID, status());

        assertThat(r.text().split("\n")[0]).isEqualTo("작업 #12 · 배포완료");
    }

    // ---- logs ----

    @Test
    void logs_명령_모양() {
        launcher.responder = cmd -> done(0, TS + " out line\n", TS2 + " err line pw=dbPassw0rd\n");
        DeployToolService s = service();

        DeployToolResponse withSince = s.run(SID, "w1", null, TID, logs(null, "10m", null));
        DeployToolResponse plain = s.run(SID, "w1", null, TID, logs(50, null, true));

        assertThat(launcher.commands).containsExactly(
                List.of("docker", "logs", "--tail", "200", "--timestamps", "--since", "10m", "netis-task-12"),
                List.of("docker", "logs", "--tail", "50", "--timestamps", "netis-task-12"));
        assertThat(withSince.ok()).isTrue();
        assertThat(withSince.text()).isEqualTo("out line\nerr line pw=••••");
        assertThat(plain.text()).isEqualTo(TS + " out line\n" + TS2 + " err line pw=••••");
    }

    @Test
    void logs는_docker_출력이_잘렸으면_truncated() {
        // 1MB가 넘는 한 줄 뒤의 짧은 줄 — docker 출력 버퍼가 앞을 버려 truncated지만 글 만들기는 아무것도 자르지 않는다
        launcher.responder = cmd -> done(0, "x".repeat(DeployToolLimits.MAX_STREAM_BYTES + 1000) + "\n" + TS + " hello\n", "");

        DeployToolResponse r = service().run(SID, "w1", null, TID, logs(null, null, null));

        assertThat(r.ok()).isTrue();
        assertThat(r.text()).isEqualTo("hello");
        assertThat(r.truncated()).isTrue();
    }

    // ---- http_get ----

    @Test
    void http_get은_데몬이_알려_준_포트로만_요청한다() {
        launcher.responder = cmd -> done(0, RUNNING_19007, "");

        DeployToolResponse r = service().run(SID, "w1", null, TID, get("/health"));

        assertThat(task.getDeployHostPort()).isEqualTo(19001);
        assertThat(launcher.commands).containsExactly(inspect(RUNNING_FORMAT));
        assertThat(http.uris).containsExactly(URI.create("http://localhost:19007/health"));
        assertThat(http.methods).containsExactly("GET");
        assertThat(r.ok()).isTrue();
    }

    @Test
    void 두_빗금_경로도_설정한_호스트와_데몬_포트로만_간다() {
        launcher.responder = cmd -> done(0, RUNNING_19007, "");

        service().run(SID, "w1", null, TID, new DeployToolRequest("http_get", null, null, null, "//evil.example/x", "HEAD"));

        assertThat(http.uris).hasSize(1);
        URI uri = http.uris.get(0);
        assertThat(uri.getHost()).isEqualTo("localhost");
        assertThat(uri.getPort()).isEqualTo(19007);
        assertThat(uri.getRawPath()).isEqualTo("//evil.example/x");
        assertThat(http.methods).containsExactly("HEAD");
    }

    @Test
    void 두_빗금_경로를_실제_클라이언트로_보내도_127_0_0_1의_서버가_받는다() throws Exception {
        // JDK HttpServer는 `//…` 요청 대상을 스스로 400으로 거부하므로 맨 소켓으로 요청 줄과 Host만 기록한다
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            int port = server.getLocalPort();
            CompletableFuture<List<String>> head = CompletableFuture.supplyAsync(() -> {
                try (Socket c = server.accept()) {
                    BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.ISO_8859_1));
                    List<String> lines = new ArrayList<>();
                    for (String l = in.readLine(); l != null && !l.isEmpty(); l = in.readLine()) lines.add(l);
                    OutputStream os = c.getOutputStream();
                    os.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 4\r\nConnection: close\r\n\r\nhere"
                            .getBytes(StandardCharsets.ISO_8859_1));
                    os.flush();
                    return lines;
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            launcher.responder = cmd -> done(0, "true {\"8080/tcp\":[{\"HostIp\":\"0.0.0.0\",\"HostPort\":\"" + port + "\"}]}\n", "");
            DeployToolProperties props = new DeployToolProperties(true, "127.0.0.1", 4);
            DeployToolService s = new DeployToolService(props,
                    new QuestionDeployTaskService(props, appLog, taskRepo, mock(InterviewService.class)), sessionRepo,
                    appLog, launcher, tx, new DeployHttpClient(), Map.of(), timeouts(Duration.ofSeconds(5)));

            DeployToolResponse r = s.run(SID, "w1", null, TID, get("//evil.example/x"));

            List<String> lines = head.get(5, TimeUnit.SECONDS);
            assertThat(lines.get(0)).isEqualTo("GET //evil.example/x HTTP/1.1");
            assertThat(lines).anySatisfy(l -> assertThat(l).isEqualToIgnoringCase("host: 127.0.0.1:" + port));
            assertThat(r.ok()).isTrue();
            assertThat(r.text()).startsWith("HTTP 200").endsWith("\n\nhere");
        }
    }

    @Test
    void 실행_중이_아니거나_게시_포트가_없으면_요청하지_않는다() {
        DeployToolService s = service();

        launcher.responder = cmd -> done(0, "false {}\n", "");
        DeployToolResponse stopped = s.run(SID, "w1", null, TID, get("/"));
        launcher.responder = cmd -> done(0, "true {\"8080/tcp\":null}\n", "");
        DeployToolResponse nullPort = s.run(SID, "w1", null, TID, get("/"));
        launcher.responder = cmd -> done(0, "true {}\n", "");
        DeployToolResponse noPorts = s.run(SID, "w1", null, TID, get("/"));
        launcher.responder = cmd -> done(0, "true {\"8080/tcp\":[{\"HostIp\":\"0.0.0.0\",\"HostPort\":\"\"}]}\n", "");
        DeployToolResponse blankPort = s.run(SID, "w1", null, TID, get("/"));
        launcher.responder = cmd -> done(0, "true not-json\n", "");
        DeployToolResponse garbled = s.run(SID, "w1", null, TID, get("/"));

        assertThat(stopped).isEqualTo(new DeployToolResponse(false, "앱이 실행 중이 아닙니다", false));
        assertThat(nullPort).isEqualTo(new DeployToolResponse(false, "게시 포트가 없습니다", false));
        assertThat(noPorts).isEqualTo(new DeployToolResponse(false, "게시 포트가 없습니다", false));
        assertThat(blankPort).isEqualTo(new DeployToolResponse(false, "게시 포트가 없습니다", false));
        assertThat(garbled.ok()).isFalse();
        assertThat(http.uris).isEmpty();
    }

    @Test
    void http_응답은_상태_헤더_본문_순서이고_글이_아니면_크기만() {
        launcher.responder = cmd -> done(0, RUNNING_19007, "");
        DeployToolService s = service();

        http.reply = new DeployHttpClient.Reply(200, List.of("content-length: 1234", "content-type: image/png"),
                "image/png", new byte[1234], false);
        DeployToolResponse png = s.run(SID, "w1", null, TID, get("/logo.png"));

        http.reply = new DeployHttpClient.Reply(404, List.of("Content-Type: application/json; charset=utf-8",
                "set-cookie: sid=dbPassw0rd"), "application/json; charset=utf-8",
                "{\"error\":\"없음\"}".getBytes(StandardCharsets.UTF_8), false);
        DeployToolResponse json = s.run(SID, "w1", null, TID, get("/api/x"));

        assertThat(png).isEqualTo(new DeployToolResponse(true,
                "HTTP 200\ncontent-length: 1234\ncontent-type: image/png\n\n(본문 생략: image/png, 1234바이트)", false));
        assertThat(json.text()).isEqualTo("HTTP 404\nContent-Type: application/json; charset=utf-8\n"
                + "set-cookie: sid=••••\n\n{\"error\":\"없음\"}");
    }

    @Test
    void 글로_볼_본문의_형식_판정() {
        launcher.responder = cmd -> done(0, RUNNING_19007, "");
        DeployToolService s = service();

        http.reply = new DeployHttpClient.Reply(200, List.of(), null, "plain body".getBytes(StandardCharsets.UTF_8), false);
        DeployToolResponse noTypeText = s.run(SID, "w1", null, TID, get("/"));
        http.reply = new DeployHttpClient.Reply(200, List.of(), null, new byte[]{'a', 0, 'b'}, false);
        DeployToolResponse noTypeNul = s.run(SID, "w1", null, TID, get("/"));
        http.reply = new DeployHttpClient.Reply(200, List.of(), "application/javascript", "let a=1".getBytes(StandardCharsets.UTF_8), false);
        DeployToolResponse js = s.run(SID, "w1", null, TID, get("/"));
        http.reply = new DeployHttpClient.Reply(200, List.of(), "application/xhtml+xml", "<p/>".getBytes(StandardCharsets.UTF_8), false);
        DeployToolResponse xml = s.run(SID, "w1", null, TID, get("/"));
        http.reply = new DeployHttpClient.Reply(200, List.of(), "application/octet-stream", "abc".getBytes(StandardCharsets.UTF_8), false);
        DeployToolResponse binary = s.run(SID, "w1", null, TID, get("/"));
        http.reply = new DeployHttpClient.Reply(200, List.of(), "text/html; charset=EUC-KR", "한글".getBytes(Charset.forName("EUC-KR")), false);
        DeployToolResponse euckr = s.run(SID, "w1", null, TID, get("/"));
        http.reply = new DeployHttpClient.Reply(204, List.of(), null, new byte[0], false);
        DeployToolResponse empty = s.run(SID, "w1", null, TID, get("/"));

        assertThat(noTypeText.text()).isEqualTo("HTTP 200\n\nplain body");
        assertThat(noTypeNul.text()).isEqualTo("HTTP 200\n\n(본문 생략: 형식 없음, 3바이트)");
        assertThat(js.text()).endsWith("let a=1");
        assertThat(xml.text()).endsWith("<p/>");
        assertThat(binary.text()).endsWith("(본문 생략: application/octet-stream, 3바이트)");
        assertThat(euckr.text()).endsWith("한글");
        assertThat(empty.text()).isEqualTo("HTTP 204\n\n(본문 없음)");
    }

    @Test
    void 잘린_본문의_끝에_걸친_비밀은_반쪽도_보이지_않는다() {
        task.setEnvVars(List.of(new EnvVar("TOKEN", "s3cretValue", true)));
        launcher.responder = cmd -> done(0, RUNNING_19007, "");
        http.reply = new DeployHttpClient.Reply(200, List.of("content-type: text/plain"), "text/plain",
                "first line\ntoken=s3cr".getBytes(StandardCharsets.UTF_8), true);

        DeployToolResponse r = service().run(SID, "w1", null, TID, get("/"));

        assertThat(r.ok()).isTrue();
        assertThat(r.truncated()).isTrue();
        assertThat(r.text()).contains("first line").doesNotContain("s3cr");
    }

    @Test
    void 줄바꿈_없는_큰_JSON이_잘려도_본문_앞부분이_남는다() {
        // 끝나지 않은 마지막 줄을 버리는 규칙이 한 줄짜리 본문 전체를 지우지 않는지 — 긴 줄은 앞 4000자로 남는다
        launcher.responder = cmd -> done(0, RUNNING_19007, "");
        String body = "{\"items\":[" + "\"x\",".repeat(DeployToolLimits.MAX_BODY_BYTES / 4);
        http.reply = new DeployHttpClient.Reply(200, List.of("content-type: application/json"), "application/json",
                body.substring(0, DeployToolLimits.MAX_BODY_BYTES).getBytes(StandardCharsets.UTF_8), true);

        DeployToolResponse r = service().run(SID, "w1", null, TID, get("/api/list"));

        assertThat(r.ok()).isTrue();
        assertThat(r.truncated()).isTrue();
        String shownBody = r.text().substring(r.text().indexOf("\n\n") + 2);
        assertThat(shownBody).startsWith("{\"items\":[\"x\",");
        assertThat(shownBody.length()).isBetween(DeployToolLimits.MAX_LINE_CHARS, DeployToolLimits.MAX_LINE_CHARS + 20);
    }

    @Test
    void 잘린_글이_아닌_본문은_크기에_이상을_붙인다() {
        launcher.responder = cmd -> done(0, RUNNING_19007, "");
        http.reply = new DeployHttpClient.Reply(200, List.of(), "image/png", new byte[DeployToolLimits.MAX_BODY_BYTES], true);

        DeployToolResponse r = service().run(SID, "w1", null, TID, get("/"));

        assertThat(r.text()).endsWith("(본문 생략: image/png, " + DeployToolLimits.MAX_BODY_BYTES + "바이트 이상)");
        assertThat(r.truncated()).isTrue();
    }

    @Test
    void 앱_요청_실패는_ok_false이고_주소를_싣지_않는다() {
        launcher.responder = cmd -> done(0, RUNNING_19007, "");
        DeployToolService s = service();

        http.failure = new ConnectException("Connection refused: localhost/127.0.0.1:19007");
        DeployToolResponse refused = s.run(SID, "w1", null, TID, get("/"));
        http.failure = new HttpTimeoutException("15000ms 안에 응답이 끝나지 않았습니다");
        DeployToolResponse slow = s.run(SID, "w1", null, TID, get("/"));

        assertThat(refused.ok()).isFalse();
        assertThat(refused.text()).contains("ConnectException").doesNotContain("localhost").doesNotContain("19007");
        assertThat(slow).isEqualTo(new DeployToolResponse(false, "앱이 5초 안에 응답을 끝내지 않았습니다", false));
    }

    // ---- 컨테이너 없음 ----

    @Test
    void 컨테이너가_없을_때() {
        launcher.responder = cmd -> done(1, "", NO_SUCH);
        DeployToolService s = service();

        DeployToolResponse st = s.run(SID, "w1", null, TID, status());
        assertThat(st.ok()).isTrue();
        assertThat(st.text()).contains("컨테이너 없음");
        assertThat(st.text().split("\n")[0]).startsWith("작업 #12 · 배포완료");

        task.setStatus(TaskStatus.DEPLOY_FAILED);
        String stored = IntStream.rangeClosed(1, 250).mapToObj(i -> "build " + i + (i == 250 ? " pw=dbPassw0rd" : ""))
                .collect(Collectors.joining("\n"));
        task.setDeployLog(stored);
        DeployToolResponse failedLogs = s.run(SID, "w1", null, TID, logs(null, null, null));
        assertThat(failedLogs.ok()).isTrue();
        List<String> lines = List.of(failedLogs.text().split("\n"));
        assertThat(lines.get(0)).isEqualTo("컨테이너 없음 — 저장된 배포 로그");
        assertThat(lines).hasSize(201);
        assertThat(lines.get(1)).isEqualTo("build 51");
        assertThat(lines.get(200)).isEqualTo("build 250 pw=••••");

        task.setDeployLog("  \n");
        DeployToolResponse emptyStored = s.run(SID, "w1", null, TID, logs(null, null, null));
        assertThat(emptyStored.ok()).isFalse();

        task.setStatus(TaskStatus.DEPLOY_LOST);
        task.setDeployLog(stored);
        DeployToolResponse lostLogs = s.run(SID, "w1", null, TID, logs(null, null, null));
        assertThat(lostLogs.ok()).isFalse();
        assertThat(lostLogs.text()).contains("컨테이너 없음");

        launcher.responder = cmd -> done(1, "", NO_SUCH);
        task.setStatus(TaskStatus.DEPLOYED);
        DeployToolResponse httpNoContainer = s.run(SID, "w1", null, TID, get("/"));
        assertThat(httpNoContainer.ok()).isFalse();
        assertThat(httpNoContainer.text()).contains("컨테이너 없음");
        assertThat(http.uris).isEmpty();
    }

    @Test
    void 컨테이너_없음_문구는_작업_상태를_말하지_않는다() {
        // 배포완료 작업에도 나오는 문구라 "배포실패 뒤"처럼 상태를 짐작해 말하지 않는다(판정 R7)
        launcher.responder = cmd -> done(1, "", NO_SUCH);
        DeployToolService s = service();
        String noContainer = "컨테이너 없음 — 정리되었거나 회수되었습니다";

        assertThat(s.run(SID, "w1", null, TID, status()).text().split("\n")).containsExactly(
                "작업 #12 · 배포완료 · 배포 2026-12-18 10:10 · 브랜치 netismaker/task-12-x · 커밋 abc1234", noContainer);
        assertThat(s.run(SID, "w1", null, TID, logs(null, null, null))).isEqualTo(new DeployToolResponse(false, noContainer, false));
        assertThat(s.run(SID, "w1", null, TID, get("/"))).isEqualTo(new DeployToolResponse(false, noContainer, false));
    }

    @Test
    void 저장된_배포_로그에_머리를_붙여도_상한을_넘지_않는다() {
        launcher.responder = cmd -> done(1, "", NO_SUCH);
        task.setStatus(TaskStatus.DEPLOY_FAILED);
        task.setDeployLog(IntStream.rangeClosed(1, 2500).mapToObj(i -> "build " + i).collect(Collectors.joining("\n")));

        DeployToolResponse r = service().run(SID, "w1", null, TID, logs(DeployToolLimits.MAX_TAIL, null, null));

        List<String> lines = List.of(r.text().split("\n"));
        assertThat(lines).hasSize(DeployToolLimits.MAX_TEXT_LINES);
        assertThat(lines.get(0)).isEqualTo("컨테이너 없음 — 저장된 배포 로그");
        assertThat(lines.get(lines.size() - 1)).isEqualTo("build 2500");
        assertThat(r.truncated()).isTrue();
    }

    // ---- docker 오류·시간 초과 ----

    @Test
    void docker_오류와_시간_초과는_ok_false() {
        // 비밀이 500자 경계에 걸친다 — 먼저 가리고 자르므로 앞부분도 안 보인다
        launcher.responder = cmd -> done(1, "", "a".repeat(497) + "dbPassw0rd and more\n");
        DeployToolResponse err = service().run(SID, "w1", null, TID, status());
        assertThat(err.ok()).isFalse();
        assertThat(err.text()).startsWith("docker 오류: ").doesNotContain("dbP");
        assertThat(err.text().length()).isLessThanOrEqualTo("docker 오류: ".length() + 500);

        launcher.responder = cmd -> done(125, "", "");
        assertThat(service().run(SID, "w1", null, TID, logs(null, null, null)).text()).isEqualTo("docker 오류(종료 코드 125)");

        Duration shortLimit = Duration.ofMillis(300);
        launcher.responder = cmd -> {
            FakeDockerProcess p = new FakeDockerProcess();
            p.writeOut(TS + " partial pw=dbPa"); // 끝나지 않은 마지막 줄 — 글에 실리면 안 된다
            return p;
        };
        DeployToolService slow = service(timeouts(shortLimit), 4, true, "localhost");
        DeployToolResponse timedOut = slow.run(SID, "w1", null, TID, logs(null, null, null));
        DeployToolResponse runningCheckTimedOut = slow.run(SID, "w1", null, TID, get("/"));

        assertThat(timedOut).isEqualTo(new DeployToolResponse(false, DeployToolService.timeoutMessage(shortLimit), false));
        assertThat(runningCheckTimedOut.text()).isEqualTo(DeployToolService.timeoutMessage(shortLimit));
        assertThat(http.uris).isEmpty();
    }

    @Test
    void 운영_시간_상한과_문구() {
        DeployToolService.Timeouts p = DeployToolService.Timeouts.PRODUCTION;
        assertThat(p.docker()).isEqualTo(DeployToolLimits.DOCKER_TIMEOUT);
        assertThat(p.runningCheck()).isEqualTo(DeployToolLimits.RUNNING_CHECK_TIMEOUT);
        assertThat(p.http()).isEqualTo(DeployToolLimits.HTTP_TIMEOUT);
        assertThat(p.permitWait()).isEqualTo(Duration.ofSeconds(5));
        assertThat(DeployToolService.timeoutMessage(p.docker())).isEqualTo("20초 안에 끝나지 않아 멈췄습니다");
        assertThat(DeployToolService.timeoutMessage(p.runningCheck())).isEqualTo("10초 안에 끝나지 않아 멈췄습니다");
    }

    @Test
    void docker를_실행하지_못하면_ok_false이고_경로를_싣지_않는다() {
        launcher.startFailure = new IOException("Cannot run program \"C:\\Users\\someone\\docker.exe\"");

        DeployToolResponse r = service().run(SID, "w1", null, TID, status());

        assertThat(r.ok()).isFalse();
        assertThat(r.text()).doesNotContain("Users").doesNotContain("docker.exe");
    }

    // ---- 비밀 가리기 재료 (판정 R6 — 배포 작업 도구는 fail closed) ----

    /** 이 시험의 작업이 배포 DB 연결 43을 고른 것으로 두고, 실제 DeployOverrideService를 붙인 서비스를 만든다. */
    private DeployToolService serviceWithOverrides(DbConnectionRepository dbRepo, PlatformTransactionManager overrideTx) {
        task.setDeployDbSelection(new ArrayList<>(List.of(new DeployDbChoice("main", 43L))));
        DeployOverrideService overrides = new DeployOverrideService(taskRepo, mock(RepoCatalogRepository.class), dbRepo,
                new DbSecretCipher("test-key", "0123456789abcdef"), overrideTx);
        DeployToolService s = service();
        ReflectionTestUtils.setField(s, "deployOverrideService", overrides);
        return s;
    }

    private void assertRefusedWithoutDocker(DeployToolService s) {
        launcher.responder = cmd -> done(0, RUNNING_19007, "");
        DeployToolResponse refused = new DeployToolResponse(false, "비밀 가리기 재료를 준비하지 못해 실행하지 않았습니다", false);

        assertThat(s.run(SID, "w1", null, TID, status())).isEqualTo(refused);
        assertThat(s.run(SID, "w1", null, TID, logs(null, null, null))).isEqualTo(refused);
        assertThat(s.run(SID, "w1", null, TID, get("/"))).isEqualTo(refused);
        assertThat(launcher.commands).isEmpty();
        assertThat(http.uris).isEmpty();
        assertThat(s.availablePermits()).isEqualTo(4);
    }

    @Test
    void 배포_DB_비밀번호는_로그와_HTTP_출력에서_가려진다() {
        DeployOverrideService overrides = mock(DeployOverrideService.class);
        when(overrides.secretsForMaskingOrThrow(task)).thenReturn(List.of(new EnvVar("deploy-db:main", "connPw#77", true)));
        DeployToolService s = service();
        ReflectionTestUtils.setField(s, "deployOverrideService", overrides);
        launcher.responder = cmd -> cmd.contains("logs")
                ? done(0, TS + " login as app with connPw#77\n", "")
                : done(0, RUNNING_19007, "");
        http.reply = new DeployHttpClient.Reply(200, List.of(), "text/plain",
                "datasource secret connPw#77 end".getBytes(StandardCharsets.UTF_8), false);

        DeployToolResponse logged = s.run(SID, "w1", null, TID, logs(null, null, null));
        DeployToolResponse page = s.run(SID, "w1", null, TID, get("/env"));

        assertThat(logged.text()).isEqualTo("login as app with ••••");
        assertThat(page.text()).endsWith("datasource secret •••• end").doesNotContain("connPw");
    }

    @Test
    void 배포_DB_비밀번호_목록_준비가_실패하면_docker를_부르지_않는다() {
        PlatformTransactionManager broken = mock(PlatformTransactionManager.class);
        when(broken.getTransaction(any())).thenThrow(new CannotCreateTransactionException("no tx"));

        assertRefusedWithoutDocker(serviceWithOverrides(mock(DbConnectionRepository.class), broken));
    }

    @Test
    void 고른_배포_DB_연결의_비밀번호를_풀지_못하면_docker를_부르지_않는다() {
        // 다른 키로 암호화된 행 — 예외 없이 빈 값이 되는 길(키 교체·손상)도 실패로 본다
        DbConnectionRepository dbRepo = mock(DbConnectionRepository.class);
        DbConnection c = DbConnection.create(DbConnectionScope.REPO, 7L, null, "개발DB", DbType.MYSQL, "db.example.test",
                3306, "app", "app", new DbSecretCipher("other-key", "fedcba9876543210").encrypt("connPw#77"), "admin");
        ReflectionTestUtils.setField(c, "id", 43L);
        when(dbRepo.findById(43L)).thenReturn(Optional.of(c));

        assertRefusedWithoutDocker(serviceWithOverrides(dbRepo, tx));
    }

    @Test
    void 고른_배포_DB_연결이_지워졌으면_docker를_부르지_않는다() {
        DbConnectionRepository dbRepo = mock(DbConnectionRepository.class);
        when(dbRepo.findById(43L)).thenReturn(Optional.empty());

        assertRefusedWithoutDocker(serviceWithOverrides(dbRepo, tx));
    }

    // ---- 다시 확인 ----

    @Test
    void 호출마다_작업을_다시_확인한다() {
        launcher.responder = cmd -> done(0, "state={} restarts=0\n", "");
        DeployToolService s = service();
        DeployToolResponse refused = new DeployToolResponse(false, "지금은 볼 수 없는 작업입니다: #12", false);

        assertThat(s.run(SID, "w1", null, TID, status()).ok()).isTrue();
        assertThat(launcher.commands).hasSize(1);

        session.setDeployTaskIds(new ArrayList<>(List.of(13L)));
        assertThat(s.run(SID, "w1", null, TID, status())).isEqualTo(refused);
        session.setDeployTaskIds(new ArrayList<>(List.of(TID)));

        task.setDeletedAt(OffsetDateTime.now());
        assertThat(s.run(SID, "w1", null, TID, status())).isEqualTo(refused);
        task.setDeletedAt(null);

        task.setStatus(TaskStatus.DEPLOYING);
        assertThat(s.run(SID, "w1", null, TID, status())).isEqualTo(refused);
        task.setStatus(TaskStatus.DEPLOYED);

        task.setRepoCatalogId(8L);
        assertThat(s.run(SID, "w1", null, TID, get("/"))).isEqualTo(refused);
        task.setRepoCatalogId(7L);

        when(taskRepo.findById(TID)).thenReturn(Optional.empty());
        assertThat(s.run(SID, "w1", null, TID, logs(null, null, null))).isEqualTo(refused);

        assertThat(launcher.commands).hasSize(1);
        assertThat(http.uris).isEmpty();
    }

    @Test
    void 기능이_꺼졌으면_docker를_부르지_않는다() {
        DeployToolResponse r = service(timeouts(Duration.ofSeconds(5)), 4, false, "localhost").run(SID, "w1", null, TID, status());

        assertThat(r).isEqualTo(new DeployToolResponse(false, "배포 작업 도구를 쓸 수 없습니다", false));
        assertThat(launcher.commands).isEmpty();
    }

    // ---- 호출 자체가 틀림 ----

    @Test
    void 세션이_틀리면_4xx() {
        DeployToolService s = service();

        when(sessionRepo.findActiveById(99L)).thenReturn(Optional.empty());
        assertStatus(() -> s.run(99L, "w1", null, TID, status()), HttpStatus.NOT_FOUND);

        InterviewSession interview = InterviewSession.create("owner/repo", "main", "t", "q", "owner", new ArrayList<>(),
                "claude-opus-5", "high");
        interview.setStatus(InterviewStatus.RUNNING);
        interview.setWorkerId("w1");
        when(sessionRepo.findActiveById(6L)).thenReturn(Optional.of(interview));
        assertStatus(() -> s.run(6L, "w1", null, TID, status()), HttpStatus.CONFLICT);

        session.setStatus(InterviewStatus.AWAITING_INPUT);
        assertStatus(() -> s.run(SID, "w1", null, TID, status()), HttpStatus.CONFLICT);
        session.setStatus(InterviewStatus.RUNNING);

        assertStatus(() -> s.run(SID, "w2", null, TID, status()), HttpStatus.CONFLICT);

        assertThat(launcher.commands).isEmpty();
        verify(taskRepo, never()).findById(anyLong());
    }

    @Test
    void 인자가_틀리면_DB를_보기_전에_400() {
        assertStatus(() -> service().run(SID, "w1", null, TID, new DeployToolRequest("exec", null, null, null, null, null)),
                HttpStatus.BAD_REQUEST);
        assertStatus(() -> service().run(SID, "w1", null, TID, null), HttpStatus.BAD_REQUEST);

        assertThat(sessionReadTx).isEmpty();
        assertThat(launcher.commands).isEmpty();
    }

    @Test
    void 네_건이_도는_동안_다섯_번째는_429() throws Exception {
        CountDownLatch started = new CountDownLatch(4);
        List<FakeDockerProcess> running = new CopyOnWriteArrayList<>();
        launcher.responder = cmd -> {
            FakeDockerProcess p = new FakeDockerProcess(); // 끝내기 전까지 자리를 쥔다
            running.add(p);
            started.countDown();
            return p;
        };
        DeployToolService s = new DeployToolServiceBuilder().permitWait(Duration.ofMillis(200)).build();

        ExecutorService pool = Executors.newFixedThreadPool(4); // 공용 풀은 코어가 적으면 넷을 동시에 못 돌린다
        List<CompletableFuture<DeployToolResponse>> calls = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            calls.add(CompletableFuture.supplyAsync(() -> s.run(SID, "w1", null, TID, status()), pool));
        }
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(s.availablePermits()).isZero();

        assertStatus(() -> s.run(SID, "w1", null, TID, status()), HttpStatus.TOO_MANY_REQUESTS);
        assertThat(launcher.commands).hasSize(4);

        running.forEach(p -> {
            p.writeOut("state={} restarts=0\n");
            p.exit(0);
        });
        for (CompletableFuture<DeployToolResponse> c : calls) {
            assertThat(c.get(5, TimeUnit.SECONDS).ok()).isTrue();
        }
        assertThat(s.availablePermits()).isEqualTo(4);
        pool.shutdown();

        // 예외로 끝나도 자리가 돌아온다
        launcher.responder = cmd -> {
            throw new IllegalStateException("launcher broke");
        };
        assertThatThrownBy(() -> s.run(SID, "w1", null, TID, status())).isInstanceOf(IllegalStateException.class);
        assertThat(s.availablePermits()).isEqualTo(4);
    }

    @Test
    void docker는_트랜잭션_밖에서_돈다() {
        launcher.responder = cmd -> done(0, RUNNING_19007, "");
        DeployToolService s = service();

        s.run(SID, "w1", null, TID, status());
        s.run(SID, "w1", null, TID, get("/"));

        assertThat(sessionReadTx).isNotEmpty().containsOnly(true); // 세션·작업 확인은 읽기 전용 트랜잭션 안
        assertThat(tx.begun()).isEqualTo(2);
        assertThat(tx.lastReadOnly()).isTrue();
        assertThat(launcher.txActive).hasSize(2).containsOnly(false);
        assertThat(http.txActive).hasSize(1).containsOnly(false);
    }

    @Test
    void INFO_한_줄에는_출력_경로_호스트를_싣지_않는다() {
        launcher.responder = cmd -> done(0, RUNNING_19007, "");
        http.reply = new DeployHttpClient.Reply(200, List.of(), "text/plain", "BODY-MARKER".getBytes(StandardCharsets.UTF_8), false);
        Logger logger = (Logger) LoggerFactory.getLogger(DeployToolService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            service().run(SID, "w1", null, TID, get("/health?token=abc"));
        } finally {
            logger.detachAppender(appender);
        }

        List<String> lines = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0)).startsWith("배포 도구 session=5 task=12 tool=http_get ok=true bytes=")
                .contains(" ms=")
                .doesNotContain("token").doesNotContain("health").doesNotContain("localhost")
                .doesNotContain("19007").doesNotContain("BODY-MARKER");
    }

    @Test
    void 스프링이_생성자가_둘이어도_운영_생성자로_만든다() {
        // 로컬 @SpringBootTest는 건너뛰므로 @Autowired 누락·launcher 주입 모호를 여기서 잡는다(AppLogStreamServiceTest 선례)
        launcher.responder = cmd -> done(0, "state={} restarts=0\n", "");
        try (var ctx = new AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().setActiveProfiles("api");
            DeployToolProperties props = new DeployToolProperties(true, "localhost", 4);
            ctx.registerBean(DeployToolProperties.class, () -> props);
            ctx.registerBean(QuestionDeployTaskService.class,
                    () -> new QuestionDeployTaskService(props, appLog, taskRepo, mock(InterviewService.class)));
            ctx.registerBean(InterviewSessionRepository.class, () -> sessionRepo);
            ctx.registerBean(AppLogAvailability.class, () -> appLog);
            ctx.registerBean(DockerLogsLauncher.class, () -> launcher);
            ctx.registerBean(PlatformTransactionManager.class, () -> tx);
            ctx.register(DeployToolService.class, DeployToolWorkerController.class);
            ctx.refresh();

            DeployToolResponse r = ctx.getBean(DeployToolService.class).run(SID, "w1", null, TID, status());

            assertThat(r.ok()).isTrue();
            assertThat(ctx.getBean(DeployToolWorkerController.class)).isNotNull();
            assertThat(launcher.commands).containsExactly(inspect(STATUS_FORMAT));
        }
    }

    // ---- 도우미 ----

    private static void assertStatus(Runnable call, HttpStatus expected) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(TaskException.class,
                e -> assertThat(e.getStatus()).isEqualTo(expected));
    }

    /** 429 시험용 — 동시 상한 4와 짧은 자리 대기. */
    private final class DeployToolServiceBuilder {
        private Duration permitWait = Duration.ofSeconds(5);

        DeployToolServiceBuilder permitWait(Duration d) {
            this.permitWait = d;
            return this;
        }

        DeployToolService build() {
            DeployToolProperties props = new DeployToolProperties(true, "localhost", 4);
            return new DeployToolService(props,
                    new QuestionDeployTaskService(props, appLog, taskRepo, mock(InterviewService.class)), sessionRepo,
                    appLog, launcher, tx, http, Map.of(),
                    new DeployToolService.Timeouts(Duration.ofSeconds(10), Duration.ofSeconds(10), Duration.ofSeconds(5),
                            permitWait));
        }
    }

    /** 받은 명령과 그때 트랜잭션이 열려 있었는지를 기록하고, responder가 정한 가짜 프로세스를 돌려준다. */
    static final class RecordingLauncher implements DockerLogsLauncher {
        final List<List<String>> commands = new CopyOnWriteArrayList<>();
        final List<Boolean> txActive = new CopyOnWriteArrayList<>();
        volatile Function<List<String>, Process> responder = cmd -> done(0, "", "");
        volatile IOException startFailure;

        @Override
        public Process start(List<String> command) throws IOException {
            commands.add(List.copyOf(command));
            txActive.add(TransactionSynchronizationManager.isActualTransactionActive());
            if (startFailure != null) throw startFailure;
            return responder.apply(command);
        }
    }

    /** 네트워크에 닿지 않는 HTTP — 받은 요청을 기록하고 정한 응답을 돌려준다. */
    static final class RecordingHttp extends DeployHttpClient {
        final List<URI> uris = new CopyOnWriteArrayList<>();
        final List<String> methods = new CopyOnWriteArrayList<>();
        final List<Boolean> txActive = new CopyOnWriteArrayList<>();
        volatile Reply reply = new Reply(200, List.of("content-type: text/plain"), "text/plain",
                "ok".getBytes(StandardCharsets.UTF_8), false);
        volatile IOException failure;

        @Override
        public Reply send(String method, URI uri, Duration timeout) throws IOException {
            methods.add(method);
            uris.add(uri);
            txActive.add(TransactionSynchronizationManager.isActualTransactionActive());
            if (failure != null) throw failure;
            return reply;
        }
    }
}
