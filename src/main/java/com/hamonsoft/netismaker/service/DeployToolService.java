package com.hamonsoft.netismaker.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hamonsoft.netismaker.config.DeployToolProperties;
import com.hamonsoft.netismaker.dto.DeployToolRequest;
import com.hamonsoft.netismaker.dto.DeployToolResponse;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.InterviewStatus;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.repository.InterviewSessionRepository;
import com.hamonsoft.netismaker.service.applog.AppLogAvailability;
import com.hamonsoft.netismaker.service.applog.AppLogPolicy;
import com.hamonsoft.netismaker.service.applog.DockerLogsLauncher;
import com.hamonsoft.netismaker.service.applog.SecretMasker;
import com.hamonsoft.netismaker.service.applog.TaskMaskEnv;
import com.hamonsoft.netismaker.service.deployconfig.DeployOverrideService;
import com.hamonsoft.netismaker.service.deploytool.DeployHttpClient;
import com.hamonsoft.netismaker.service.deploytool.DeployToolArgs;
import com.hamonsoft.netismaker.service.deploytool.DeployToolLimits;
import com.hamonsoft.netismaker.service.deploytool.DeployToolText;
import com.hamonsoft.netismaker.service.deploytool.DockerCommand;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 질문 세션 배포 작업 도구 실행 (스펙 2026-10-28 §4.3) — `POST /worker/interviews/{id}/deploy-tools/{taskId}`.
 * 인터뷰 서비스가 Claude의 `status`·`logs`·`http_get` 호출을 넘기면, 고정 모양의 docker 명령이나 앱 HTTP 요청 하나를 돌려
 * 가리고 자른 글로 돌려준다.
 * <p>
 * 순서: 인자 정규화(400) → 읽기 전용 트랜잭션에서 세션(404·409)·기능 스위치·작업 다시 확인 → 가리개 만들기(트랜잭션 밖 —
 * {@link DeployOverrideService#secretsForMaskingOrThrow}가 자체 트랜잭션을 열어 안에서 부르면 연결을 둘 쥔다. 배포 DB 비밀번호
 * 목록을 못 만들면 앱 로그 카드와 달리 빈 목록으로 대신하지 않고 docker·HTTP 없이 ok:false) → 동시 실행 자리(5초, 429)
 * → docker·HTTP(트랜잭션 밖) → 글.
 * <p>
 * 컨테이너 없음·docker 오류·시간 초과·앱 요청 실패는 200 {@code ok:false}다 — 4xx는 호출 자체가 틀렸을 때만 쓴다.
 * docker는 셸 없이 인자 목록으로, `inspect --type container --format <상수 틀>`과 `logs` 두 모양으로만 부른다
 * (`Config.Env`에 배포 비밀이 있어 `inspect` 전체는 열지 않는다). 앱 포트는 DB가 아니라 데몬에서 읽는다 — 재배포가 실패하면
 * DB에 남은 옛 포트를 다른 작업이 쓰고 있을 수 있다.
 * <p>
 * 모든 글은 가린 뒤에 자른다({@link DeployToolText}). 실패 글에 예외 메시지를 싣지 않는다 — docker 실행 예외에는 실행 파일
 * 경로(사용자 폴더)가, HTTP 예외에는 호스트가 들어 있다. 호출마다 INFO 한 줄을 남기되 도구 출력·경로·호스트는 싣지 않는다.
 */
@Slf4j
@Service
@Profile("api")
public class DeployToolService {

    /** 동시 실행 자리를 기다리는 시간(스펙 §7.2) — 넘으면 429. */
    static final Duration PERMIT_WAIT = Duration.ofSeconds(5);

    /** `status`의 inspect 틀 — 이것과 {@link #RUNNING_FORMAT} 말고는 쓰지 않는다. */
    static final String STATUS_FORMAT =
            "state={{json .State}} restarts={{.RestartCount}} created={{.Created}} image={{.Config.Image}}";

    /** `http_get` 앞의 실행 확인 틀 — 실행 중인지와 게시 포트. */
    static final String RUNNING_FORMAT = "{{.State.Running}} {{json .NetworkSettings.Ports}}";

    static final String UNAVAILABLE = "배포 작업 도구를 쓸 수 없습니다";
    static final String NOT_USABLE = "지금은 볼 수 없는 작업입니다: #";
    static final String NO_MASK_MATERIAL = "비밀 가리기 재료를 준비하지 못해 실행하지 않았습니다";
    /** 배포완료 작업에도 나오므로 작업 상태를 짐작해 말하지 않는다(판정 R7). */
    static final String NO_CONTAINER = "컨테이너 없음 — 정리되었거나 회수되었습니다";
    static final String STORED_LOG_HEADER = "컨테이너 없음 — 저장된 배포 로그";
    static final String NO_STORED_LOG = "컨테이너 없음 — 저장된 배포 로그도 없습니다";
    static final String NOT_RUNNING = "앱이 실행 중이 아닙니다";
    static final String NO_PORT = "게시 포트가 없습니다";
    static final String NO_LOGS = "(로그 없음)";
    static final String NO_BODY = "(본문 없음)";

    /** docker 오류 글에 싣는 stderr 앞부분 — 가린 뒤 이만큼(코드포인트)에서 자른다. */
    static final int MAX_ERROR_CHARS = 500;

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter DEPLOYED_AT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern HOST_PORT = Pattern.compile("\\d{1,5}");
    private static final int SHORT_SHA = 7;

    /** 시간 상한 묶음 — 시험이 줄여 넣을 수 있게 한곳에 둔다. */
    record Timeouts(Duration docker, Duration runningCheck, Duration http, Duration permitWait) {
        static final Timeouts PRODUCTION = new Timeouts(DeployToolLimits.DOCKER_TIMEOUT,
                DeployToolLimits.RUNNING_CHECK_TIMEOUT, DeployToolLimits.HTTP_TIMEOUT, PERMIT_WAIT);
    }

    /** 세션·작업 확인 결과 — 쓸 수 있으면 task, 아니면 ok:false로 돌려줄 문구. */
    private record Target(Task task, String refusal) {
    }

    /** 실행 확인 결과 — 게시 포트, 아니면 ok:false로 돌려줄 문구. */
    private record PortCheck(int port, String problem) {
    }

    private final DeployToolProperties props;
    private final QuestionDeployTaskService deployTasks;
    private final InterviewSessionRepository sessionRepo;
    private final AppLogAvailability appLog;
    private final DockerCommand docker;
    private final DeployHttpClient http;
    private final TransactionTemplate readTx;
    private final Map<String, String> processEnv;
    private final Timeouts timeouts;
    private final Semaphore permits;

    /** 배포에 고른 DB 연결의 비밀번호를 가리기 위한 목록 제공자(AppLogStreamService와 같은 재료, 실패는 fail closed). 시험 생성자에서는 null. */
    @Autowired(required = false)
    private DeployOverrideService deployOverrideService;

    /** 생성자가 둘이라 @Autowired가 없으면 Spring이 기본 생성자를 찾다 기동에 실패한다(AppLogStreamService 선례). */
    @Autowired
    public DeployToolService(DeployToolProperties props, QuestionDeployTaskService deployTasks,
                             InterviewSessionRepository sessionRepo, AppLogAvailability appLog,
                             DockerLogsLauncher launcher, PlatformTransactionManager txManager) {
        this(props, deployTasks, sessionRepo, appLog, launcher, txManager, new DeployHttpClient(), System.getenv(),
                Timeouts.PRODUCTION);
    }

    /** 시험용 — HTTP 클라이언트, 가리기에 쓸 프로세스 env, 시간 상한을 직접 넘긴다. */
    DeployToolService(DeployToolProperties props, QuestionDeployTaskService deployTasks,
                      InterviewSessionRepository sessionRepo, AppLogAvailability appLog, DockerLogsLauncher launcher,
                      PlatformTransactionManager txManager, DeployHttpClient http, Map<String, String> processEnv,
                      Timeouts timeouts) {
        this.props = props;
        this.deployTasks = deployTasks;
        this.sessionRepo = sessionRepo;
        this.appLog = appLog;
        this.docker = new DockerCommand(launcher);
        this.http = http;
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setReadOnly(true);
        this.processEnv = processEnv;
        this.timeouts = timeouts;
        this.permits = new Semaphore(props.maxConcurrent());
    }

    /**
     * 도구 한 번. 호출 자체가 틀렸으면 {@link TaskException}(400 인자, 404 세션 없음, 409 질문 아님·답변 중 아님·다른 워커,
     * 429 동시 실행 초과)을 던지고, 그 밖의 결과는 모두 응답의 ok로 알린다.
     */
    public DeployToolResponse run(long sessionId, String workerId, Integer claimSeq, long taskId, DeployToolRequest request) {
        long started = System.nanoTime();
        String tool = "-";
        String ok = "error";
        int bytes = 0;
        try {
            DeployToolRequest req = DeployToolArgs.normalize(request);
            tool = req.tool();
            DeployToolResponse res = execute(sessionId, workerId, claimSeq, taskId, req);
            ok = Boolean.toString(res.ok());
            bytes = res.text() == null ? 0 : res.text().getBytes(StandardCharsets.UTF_8).length;
            return res;
        } finally {
            log.info("배포 도구 session={} task={} tool={} ok={} bytes={} ms={}", sessionId, taskId, tool, ok, bytes,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        }
    }

    /** 실행 중인 자리 수 — 시험용. */
    int availablePermits() {
        return permits.availablePermits();
    }

    /** 시간 상한을 넘었을 때의 문구. 넘은 뒤의 출력은 싣지 않는다(마지막 줄이 비밀 중간에서 끊겼을 수 있다). */
    static String timeoutMessage(Duration limit) {
        return limit.toSeconds() + "초 안에 끝나지 않아 멈췄습니다";
    }

    // ---- 확인 ----

    private DeployToolResponse execute(long sessionId, String workerId, Integer claimSeq, long taskId, DeployToolRequest req) {
        Target target = Objects.requireNonNull(readTx.execute(st -> check(sessionId, workerId, claimSeq, taskId)));
        if (target.refusal() != null) return fail(target.refusal());
        Optional<Path> dockerPath = appLog.docker();
        if (dockerPath.isEmpty()) return fail(UNAVAILABLE);
        Task task = target.task();
        SecretMasker masker;
        try {
            masker = SecretMasker.of(TaskMaskEnv.ofOrThrow(task, deployOverrideService), processEnv);
        } catch (RuntimeException e) {
            // 출력이 질문 대화에 남으므로 빈 재료로 대신하지 않는다(판정 R6). 예외 메시지는 싣지 않는다.
            log.warn("배포 도구: 비밀 가리기 재료 준비 실패 session={} task={} ({})", sessionId, taskId,
                    e.getClass().getSimpleName());
            return fail(NO_MASK_MATERIAL);
        }
        acquire();
        try {
            String exe = dockerPath.get().toString();
            return switch (req.tool()) {
                case DeployToolArgs.STATUS -> status(exe, task, masker);
                case DeployToolArgs.LOGS -> logs(exe, task, req, masker);
                default -> httpGet(exe, task, req, masker);
            };
        } finally {
            permits.release();
        }
    }

    /** 읽기 전용 트랜잭션 안 — 세션이 틀리면 던지고, 작업을 못 쓰면 거절 문구를 돌려준다. */
    private Target check(long sessionId, String workerId, Integer claimSeq, long taskId) {
        InterviewSession s = sessionRepo.findActiveById(sessionId)
                .orElseThrow(() -> new TaskException(HttpStatus.NOT_FOUND, "질문 세션을 찾을 수 없습니다"));
        if (!s.isQuestion()) {
            throw TaskException.conflict("질문 세션에서만 배포 작업 도구를 쓸 수 있습니다");
        }
        if (s.getStatus() != InterviewStatus.RUNNING) {
            throw TaskException.conflict("답변 중인 질문에서만 배포 작업 도구를 쓸 수 있습니다 (현재: "
                    + s.getStatus().dbValue() + ")");
        }
        InterviewService.requireWorker(s, workerId, claimSeq);
        if (!deployTasks.active()) return new Target(null, UNAVAILABLE);
        return deployTasks.usableTask(s, taskId)
                .map(t -> new Target(t, null))
                .orElseGet(() -> new Target(null, NOT_USABLE + taskId));
    }

    private void acquire() {
        String busy = "배포 작업 도구 동시 실행이 " + props.maxConcurrent() + "건으로 차 있습니다 — 잠시 뒤 다시 시도하세요";
        boolean acquired;
        try {
            acquired = permits.tryAcquire(timeouts.permitWait().toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw TaskException.tooManyRequests(busy);
        }
        if (!acquired) throw TaskException.tooManyRequests(busy);
    }

    // ---- status ----

    private DeployToolResponse status(String exe, Task task, SecretMasker masker) {
        DockerCommand.Output out;
        try {
            out = docker.run(inspect(exe, STATUS_FORMAT, task.getId()), timeouts.docker());
        } catch (IOException e) {
            return launchFailed(e);
        }
        if (out.timedOut()) return fail(timeoutMessage(timeouts.docker()));
        String header = statusLine(task);
        if (out.exitCode() != 0) {
            if (!noSuchContainer(out)) return dockerError(out, masker);
            DeployToolText.Rendered r = DeployToolText.head(header + "\n" + NO_CONTAINER, false, masker);
            return new DeployToolResponse(true, r.text(), r.truncated());
        }
        String body = String.join("\n", out.stdout());
        // docker 출력 버퍼는 앞을 버리므로 끝은 온전하다 — 끝 줄을 버리는 head(…, true)가 아니다
        DeployToolText.Rendered r = DeployToolText.head(body.isEmpty() ? header : header + "\n" + body, false, masker);
        return new DeployToolResponse(true, r.text(), r.truncated() || out.truncated());
    }

    /** `작업 #12 · 배포완료 · 배포 2026-12-18 10:10 · 브랜치 … · 커밋 abc1234` — 시각은 서울, 없는 칸은 뺀다. */
    static String statusLine(Task task) {
        List<String> cells = new ArrayList<>();
        cells.add("작업 #" + task.getId());
        cells.add(task.getStatus().dbValue());
        if (task.getDeployedAt() != null) {
            cells.add("배포 " + DEPLOYED_AT.format(task.getDeployedAt().atZoneSameInstant(SEOUL)));
        }
        if (task.getHeadBranch() != null && !task.getHeadBranch().isBlank()) {
            cells.add("브랜치 " + task.getHeadBranch());
        }
        String sha = task.getHeadSha();
        if (sha != null && !sha.isBlank()) {
            cells.add("커밋 " + sha.substring(0, Math.min(SHORT_SHA, sha.length())));
        }
        return String.join(" · ", cells);
    }

    // ---- logs ----

    private DeployToolResponse logs(String exe, Task task, DeployToolRequest req, SecretMasker masker) {
        List<String> cmd = new ArrayList<>(List.of(exe, "logs", "--tail", Integer.toString(req.tail()), "--timestamps"));
        if (req.since() != null) {
            cmd.add("--since");
            cmd.add(req.since());
        }
        cmd.add(AppLogPolicy.containerName(task.getId()));
        DockerCommand.Output out;
        try {
            out = docker.run(cmd, timeouts.docker());
        } catch (IOException e) {
            return launchFailed(e);
        }
        if (out.timedOut()) return fail(timeoutMessage(timeouts.docker()));
        if (out.exitCode() != 0) {
            return noSuchContainer(out) ? storedLog(task, req.tail(), masker) : dockerError(out, masker);
        }
        DeployToolText.Rendered r = DeployToolText.logs(out.stdout(), out.stderr(),
                Boolean.TRUE.equals(req.timestamps()), masker);
        // DeployToolText는 docker 출력이 이미 잘렸는지 모른다
        return new DeployToolResponse(true, r.text().isEmpty() ? NO_LOGS : r.text(), r.truncated() || out.truncated());
    }

    /** 컨테이너가 없을 때 — 배포실패면 저장된 배포 로그의 끝, 그 밖이면 ok:false. */
    private DeployToolResponse storedLog(Task task, int tail, SecretMasker masker) {
        if (task.getStatus() != TaskStatus.DEPLOY_FAILED) return fail(NO_CONTAINER);
        String stored = task.getDeployLog();
        if (stored == null || stored.isBlank()) return fail(NO_STORED_LOG);
        return withHeader(STORED_LOG_HEADER, DeployToolText.tail(stored, tail, masker));
    }

    /** 머리 줄 + 로그(끝을 남김). 머리를 붙여 상한을 넘으면 로그의 앞(오래된) 줄을 더 버린다. */
    private static DeployToolResponse withHeader(String header, DeployToolText.Rendered body) {
        List<String> lines = body.text().isEmpty() ? List.of() : List.of(body.text().split("\n", -1));
        int maxBytes = DeployToolLimits.MAX_TEXT_BYTES - utf8(header);
        int maxLines = DeployToolLimits.MAX_TEXT_LINES - 1;
        int from = lines.size();
        int bytes = 0;
        while (from > 0) {
            int next = bytes + 1 + utf8(lines.get(from - 1)); // 앞 줄과 잇는 \n 포함
            if (lines.size() - from + 1 > maxLines || next > maxBytes) break;
            bytes = next;
            from--;
        }
        String text = from == lines.size() ? header
                : header + "\n" + String.join("\n", lines.subList(from, lines.size()));
        return new DeployToolResponse(true, text, body.truncated() || from > 0);
    }

    // ---- http_get ----

    private DeployToolResponse httpGet(String exe, Task task, DeployToolRequest req, SecretMasker masker) {
        DockerCommand.Output out;
        try {
            out = docker.run(inspect(exe, RUNNING_FORMAT, task.getId()), timeouts.runningCheck());
        } catch (IOException e) {
            return launchFailed(e);
        }
        if (out.timedOut()) return fail(timeoutMessage(timeouts.runningCheck()));
        if (out.exitCode() != 0) return noSuchContainer(out) ? fail(NO_CONTAINER) : dockerError(out, masker);
        PortCheck port = publishedPort(out.stdout());
        if (port.problem() != null) return fail(port.problem());

        // 문자열로만 잇는다 — path `//host/x`도 정규식을 통과하므로 URI.resolve를 쓰면 그 호스트로 간다
        URI uri;
        try {
            uri = URI.create("http://" + props.publicHost() + ":" + port.port() + req.path());
        } catch (IllegalArgumentException e) {
            return fail("요청 주소를 만들지 못했습니다");
        }
        DeployHttpClient.Reply reply;
        try {
            reply = http.send(req.method(), uri, timeouts.http());
        } catch (HttpTimeoutException e) {
            return fail("앱이 " + timeouts.http().toSeconds() + "초 안에 응답을 끝내지 않았습니다");
        } catch (IOException e) {
            return fail("앱에 요청하지 못했습니다(" + e.getClass().getSimpleName() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail("앱 요청을 기다리다 중단되었습니다");
        } catch (IllegalArgumentException e) {
            return fail("요청을 보내지 못했습니다");
        }
        return httpText(reply, masker);
    }

    /**
     * 실행 확인 출력 `true {"8080/tcp":[{"HostIp":"0.0.0.0","HostPort":"19007"}]}` → 첫 게시 포트.
     * 첫 낱말이 `true`가 아니면 실행 중이 아니고, 값이 비었거나 null인 항목은 건너뛴다.
     */
    private static PortCheck publishedPort(List<String> stdout) {
        String line = stdout.stream().map(String::strip).filter(l -> !l.isEmpty()).findFirst().orElse("");
        int space = line.indexOf(' ');
        String running = space < 0 ? line : line.substring(0, space);
        if (!"true".equals(running)) return new PortCheck(0, NOT_RUNNING);
        JsonNode ports;
        try {
            ports = JSON.readTree(space < 0 ? "" : line.substring(space + 1));
        } catch (JsonProcessingException e) {
            return new PortCheck(0, "실행 확인 결과를 읽지 못했습니다");
        }
        if (ports == null || !ports.isObject()) return new PortCheck(0, NO_PORT);
        for (JsonNode bindings : ports) {
            if (!bindings.isArray()) continue;
            for (JsonNode binding : bindings) {
                String hostPort = binding.path("HostPort").asText("");
                if (HOST_PORT.matcher(hostPort).matches()) {
                    int p = Integer.parseInt(hostPort);
                    if (p >= 1 && p <= 65535) return new PortCheck(p, null);
                }
            }
        }
        return new PortCheck(0, NO_PORT);
    }

    /**
     * 상태 줄 → 헤더(받은 순서 그대로 — JDK가 이름순으로 준다, 판정 R3) → 빈 줄 → 본문을 한 글로 만들어 한 번에 가리고 자른다.
     * 글로 보는 본문: `text/*`, 형식에 json·xml·javascript가 든 것, 형식이 없고 NUL이 없는 것. 그 밖은 형식과 크기만.
     * 본문을 256KB에서 끊어 받았으면 끝나지 않은 마지막 줄을 버린다(거기 걸친 비밀이 반쪽으로 남지 않게).
     */
    private static DeployToolResponse httpText(DeployHttpClient.Reply reply, SecretMasker masker) {
        StringBuilder sb = new StringBuilder("HTTP ").append(reply.status());
        for (String header : reply.headerLines()) {
            sb.append('\n').append(header);
        }
        sb.append("\n\n");
        byte[] body = reply.body() == null ? new byte[0] : reply.body();
        boolean textBody = false;
        if (body.length == 0) {
            sb.append(NO_BODY);
        } else if (isText(reply.contentType(), body)) {
            sb.append(new String(body, charsetOf(reply.contentType())));
            textBody = true;
        } else {
            sb.append("(본문 생략: ").append(mediaType(reply.contentType())).append(", ").append(body.length)
                    .append("바이트").append(reply.truncated() ? " 이상" : "").append(')');
        }
        DeployToolText.Rendered r = DeployToolText.head(sb.toString(), textBody && reply.truncated(), masker);
        return new DeployToolResponse(true, r.text(), r.truncated() || reply.truncated());
    }

    static boolean isText(String contentType, byte[] body) {
        if (contentType == null || contentType.isBlank()) {
            for (byte b : body) {
                if (b == 0) return false;
            }
            return true;
        }
        String mime = contentType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        return mime.startsWith("text/") || mime.contains("json") || mime.contains("xml") || mime.contains("javascript");
    }

    private static String mediaType(String contentType) {
        if (contentType == null) return "형식 없음";
        String mime = contentType.split(";", 2)[0].strip();
        return mime.isEmpty() ? "형식 없음" : mime;
    }

    /** Content-Type의 charset, 없거나 모르는 이름이면 UTF-8. */
    private static Charset charsetOf(String contentType) {
        if (contentType != null) {
            for (String param : contentType.split(";")) {
                String p = param.strip();
                if (p.regionMatches(true, 0, "charset=", 0, 8)) {
                    String name = p.substring(8).strip().replace("\"", "");
                    try {
                        return Charset.forName(name);
                    } catch (IllegalArgumentException e) {
                        return StandardCharsets.UTF_8;
                    }
                }
            }
        }
        return StandardCharsets.UTF_8;
    }

    // ---- 공통 ----

    private static List<String> inspect(String exe, String format, long taskId) {
        return List.of(exe, "inspect", "--type", "container", "--format", format, AppLogPolicy.containerName(taskId));
    }

    private static boolean noSuchContainer(DockerCommand.Output out) {
        return out.stderr().stream().anyMatch(l -> l.toLowerCase(Locale.ROOT).contains("no such container"));
    }

    /** docker가 실패로 끝남 — stderr 앞부분을 가린 뒤 {@value #MAX_ERROR_CHARS}자에서 자른다(먼저 자르면 비밀이 반쪽으로 남는다). */
    private static DeployToolResponse dockerError(DockerCommand.Output out, SecretMasker masker) {
        String err = String.join("\n", out.stderr()).strip();
        if (err.isEmpty()) return fail("docker 오류(종료 코드 " + out.exitCode() + ")");
        String masked = masker.mask(err);
        boolean cut = masked.codePointCount(0, masked.length()) > MAX_ERROR_CHARS;
        String shown = cut ? masked.substring(0, masked.offsetByCodePoints(0, MAX_ERROR_CHARS)) : masked;
        return new DeployToolResponse(false, "docker 오류: " + shown, cut);
    }

    /** docker를 띄우지 못함 — 예외 메시지에는 실행 파일 경로가 들어 있어 종류만 싣는다. */
    private static DeployToolResponse launchFailed(IOException e) {
        log.warn("배포 도구: docker 실행 실패({})", e.getClass().getSimpleName());
        return fail("docker를 실행하지 못했습니다(" + e.getClass().getSimpleName() + ")");
    }

    private static DeployToolResponse fail(String text) {
        return new DeployToolResponse(false, text, false);
    }

    private static int utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }
}
