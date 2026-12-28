package com.hamonsoft.netismaker.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 사내 GitLab 프로젝트 조회 클라이언트(요청 게시판 REPO 요청 처리용).
 *   GET /api/v4/projects?search=…            프로젝트 검색
 *   GET /api/v4/projects/:fullPath|:id       단건 조회(404 → empty)
 * 상태 코드가 필요한 조회는 {@link #getRaw}를 쓴다(직접 작업의 완료 판정).
 * 토큰 원문은 로그·예외 메시지에 남기지 않는다(응답 본문도 로그에 남기지 않는다).
 */
@Slf4j
@Component
@Profile("api")
public class GitLabProjectClient {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    /** {@link #getRaw}가 기다리는 시간. 본문이 오다 멈추는 것까지 센다. */
    private static final Duration RAW_TIMEOUT = Duration.ofSeconds(15);
    private static final String NOT_CONFIGURED = "사내 GitLab이 설정되지 않았습니다";
    private static final String LOOKUP_FAILED = "GitLab 조회에 실패했습니다";

    /** GitLab 프로젝트 요약(검색·등록 후보). */
    public record GitLabProject(long id, String name, String pathWithNamespace,
                                String defaultBranch, String description) {}

    /**
     * 상태 코드를 지킨 답.
     *
     * @param status 답을 듣지 못했거나(설정 없음·연결 실패·시간 초과) 본문이 JSON이 아니면 0
     * @param body   status가 0이면 비어 있다({@link JsonNode#isMissingNode()})
     */
    public record Raw(int status, JsonNode body) {

        private static final Raw NONE = new Raw(0, MissingNode.getInstance());
    }

    private final String baseUrl;
    private final String token;
    private final ObjectMapper om;
    private final Duration rawTimeout;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

    @Autowired
    public GitLabProjectClient(@Value("${app.gitlab.base-url:}") String baseUrl,
                               @Value("${app.gitlab.token:}") String token,
                               ObjectMapper om) {
        this(baseUrl, token, om, RAW_TIMEOUT);
    }

    GitLabProjectClient(String baseUrl, String token, ObjectMapper om, Duration rawTimeout) {
        String b = baseUrl == null ? "" : baseUrl.strip();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        this.baseUrl = b;
        this.token = token == null ? "" : token.strip();
        this.om = om;
        this.rawTimeout = rawTimeout;
    }

    public boolean configured() {
        return !baseUrl.isEmpty() && !token.isEmpty();
    }

    public List<GitLabProject> search(String q, int limit) {
        int perPage = Math.max(1, Math.min(limit, 100));
        String path = "/api/v4/projects";
        String query = "?search=" + enc(q == null ? "" : q)
                + "&simple=true&archived=false&order_by=last_activity_at&per_page=" + perPage;
        JsonNode root = get(path, query).orElseThrow(this::failed);
        if (!root.isArray()) {
            log.warn("GitLab 응답 형식 오류 {}", path);
            throw failed();
        }
        List<GitLabProject> out = new ArrayList<>();
        for (JsonNode n : root) out.add(toProject(n));
        return out;
    }

    public Optional<GitLabProject> findByPath(String fullPath) {
        return get("/api/v4/projects/" + enc(fullPath), "").map(GitLabProjectClient::toProject);
    }

    public Optional<GitLabProject> findById(long id) {
        return get("/api/v4/projects/" + id, "").map(GitLabProjectClient::toProject);
    }

    /**
     * 상태 코드를 그대로 주는 조회. 예외를 던지지 않는다 — 권한 없음과 없음을 가르는 것은 부르는 쪽이 한다.
     * 기다리다 끊기면 status가 0이고 스레드의 끊김 표시가 남는다.
     *
     * @param path  인코딩을 마친 경로
     * @param query 물음표부터, 인코딩을 마친 글. 없으면 빈 글
     */
    public Raw getRaw(String path, String query) {
        if (!configured()) return Raw.NONE;
        CompletableFuture<HttpResponse<String>> future = null;
        int status = 0;
        String failure;
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path + query))
                    .header("PRIVATE-TOKEN", token)
                    .timeout(rawTimeout)
                    .GET().build();
            // HttpRequest.timeout은 머리까지만 잰다. 본문이 멈추는 것까지 묶으려고 future에서 기다린다
            future = http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            HttpResponse<String> res = future.get(rawTimeout.toMillis(), TimeUnit.MILLISECONDS);
            status = res.statusCode();
            return new Raw(status, om.readTree(res.body()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failure = "끊김";
        } catch (ExecutionException e) {
            failure = e.getCause().getClass().getSimpleName();
        } catch (TimeoutException | JsonProcessingException | IllegalArgumentException e) {
            failure = e.getClass().getSimpleName();
        }
        if (future != null) future.cancel(true);
        // 예외의 글에는 주소·머리·본문이 들어 있을 수 있어 종류만 남긴다
        log.warn("GitLab 조회 실패 status={} {} ({})", status, redact(path), failure);
        return Raw.NONE;
    }

    /** s 안의 토큰 원문을 ***로 치환한다. */
    String redact(String s) {
        if (s == null || token.isEmpty()) return s;
        return s.replace(token, "***");
    }

    /** 200이면 본문, 404면 empty, 그 밖은 502. 미설정이면 HTTP 없이 503. */
    private Optional<JsonNode> get(String path, String query) {
        if (!configured()) throw new TaskException(HttpStatus.SERVICE_UNAVAILABLE, NOT_CONFIGURED);
        HttpResponse<String> res;
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path + query))
                    .header("PRIVATE-TOKEN", token)
                    .timeout(TIMEOUT)
                    .GET().build();
            res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("GitLab 조회 중단 {}", redact(path));
            throw failed();
        } catch (IOException | IllegalArgumentException e) {
            log.warn("GitLab 조회 I/O 오류 {} ({})", redact(path), e.getClass().getSimpleName());
            throw failed();
        }
        int s = res.statusCode();
        if (s == 404) return Optional.empty();
        if (s != 200) {
            log.warn("GitLab 조회 실패 status={} {}", s, redact(path));
            throw failed();
        }
        try {
            return Optional.of(om.readTree(res.body()));
        } catch (JsonProcessingException e) {
            log.warn("GitLab 응답 파싱 실패 {}", redact(path));
            throw failed();
        }
    }

    private TaskException failed() {
        return new TaskException(HttpStatus.BAD_GATEWAY, LOOKUP_FAILED);
    }

    private static GitLabProject toProject(JsonNode n) {
        return new GitLabProject(n.path("id").asLong(), text(n, "name"), text(n, "path_with_namespace"),
                text(n, "default_branch"), text(n, "description"));
    }

    /** 없거나 null이면 null. */
    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
