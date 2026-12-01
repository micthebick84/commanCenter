package com.hamonsoft.netismaker.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hamonsoft.netismaker.git.RepoRef;
import com.hamonsoft.netismaker.workerdaemon.GitHubPrCloser;
import com.hamonsoft.netismaker.workerdaemon.GitLabMrCloser;
import com.hamonsoft.netismaker.workerdaemon.MergeRequestCloser;
import com.hamonsoft.netismaker.workerdaemon.ProcessRunner;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 종료(CLOSE)의 GitLab 요청 순서·gh 명령 줄 사례 파일(worker-rs/contract/cases/gitlab-*.json, gh-commands.json).
 * 진짜 Java GitLabMrCloser를 127.0.0.1의 가짜 GitLab(응답을 사례가 정한 순서대로 준다)에 붙이고, 진짜 GitHubPrCloser의
 * Gh seam에 기록기를 넣어, 나간 요청·명령과 결과를 그대로 적는다(손으로 적은 기대값 없음). Rust 이식은 같은 응답 순서로 같은 요청을 내고 같은 결과를 내야 한다.
 * 다시 쓰기: ./gradlew test --tests '*WorkerRsCloseRequestCasesTest' -Dcontract.update=true --no-daemon
 *
 * gitlab-*.json 사례: {"name", "call": {"op", "repo", "tokenSet", 인자}, "responses": [{"status","body"}…],
 *   "requests": [{"method","path","body","contentType"}…], "tokenHeader", "sleeps": [ms…], "outcome"}.
 *  - responses.body는 가짜 서버가 그대로 보낸 글자(문자열)다. requests.path는 호스트·포트 없이 원문(퍼센트 인코딩 그대로)+쿼리, body는 파싱한 JSON 또는 null.
 *  - tokenHeader는 토큰이 실린 헤더 이름. 모든 요청에서 그 헤더 값이 가짜 토큰이고 토큰이 경로·본문에 없음을 생성 때 단언한다(값은 적지 않는다).
 *  - 응답을 사례가 정한 개수보다 더 요청하면 가짜 서버는 599를 주고 생성이 실패한다. 응답이 남아도 실패한다.
 *  - outcome: {"ok": 값|null} | {"refused": 문구} | {"error": "예외 단순 이름: 문구"}.
 * gh-commands.json 사례: {"name", "call", "replies": [{"exitCode","stdout"}…], "calls": [[gh 뒤 인자…]…], "sleeps", "outcome"}.
 *  - GH_TOKEN 환경 변수 설정은 GitHubPrCloser의 공개 생성자 안쪽이라 seam으로는 볼 수 없어 이 파일에 싣지 않는다.
 */
class WorkerRsCloseRequestCasesTest {

    private static final String WD = "com.hamonsoft.netismaker.workerdaemon.";
    private static final String TOKEN = "glpat-FAKEFAKEFAKEFAKE1";
    private static final String ECHO_URL = "https://oauth2:glpat-ECHOECHOECHOECHO1@gitlab.example.test/acme/widgets.git";
    /** 재생용 저장소 주소 모양 — {port}는 가짜 서버의 포트, {repo}는 call.repo. RepoRef.fromSnapshot(repo, 이 주소)로 만든다(GitHub 사례는 gitUrl 없음 = github). */
    private static final String GITLAB_URL_TEMPLATE = "http://127.0.0.1:{port}/{repo}.git";
    private static final String OUTCOME_RULES = "ok = 돌려준 값 또는 null; refused = CloseRefusedException 메시지 그대로; error = \"<예외 단순 이름>: <메시지>\"";
    private static final String BARE = "glpat-FAKEBAREBAREBARE1";
    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
    private static final String OTHER_SHA = "fedcba9876543210fedcba9876543210fedcba98";
    private static final String MERGE_SHA = "89abcdef0123456789abcdef0123456789abcdef";
    private static final String TITLE = "위젯 검색 추가";
    private static final String REPO = "acme/widgets";
    private static final String MR = "/api/v4/projects/acme%2Fwidgets/merge_requests/7";
    private static final String BRANCH = "netismaker/task-9000001-x";

    private final WorkerRsContractTest contract = new WorkerRsContractTest();
    private final ObjectMapper api = contract.api;

    // ================= builders =================

    private final class Cases {
        final ArrayNode arr = api.createArrayNode();
        private final Set<String> names = new HashSet<>();

        ObjectNode add(String name) {
            assertThat(names.add(name)).as("중복 사례 이름: " + name).isTrue();
            ObjectNode n = arr.addObject();
            n.put("name", name);
            return n;
        }
    }

    private record Reply(int status, String body) {
    }

    private Reply r(int status, JsonNode body) {
        return new Reply(status, body.toString());
    }

    private Reply r(int status, String raw) {
        return new Reply(status, raw);
    }

    private ObjectNode obj() {
        return api.createObjectNode();
    }

    private ObjectNode mr(String state, boolean draft, String sha, String detailed) {
        ObjectNode o = obj();
        o.put("state", state);
        o.put("draft", draft);
        o.put("title", draft ? "Draft: " + TITLE : TITLE);
        o.put("sha", sha);
        o.put("has_conflicts", false);
        o.put("detailed_merge_status", detailed);
        o.putNull("merge_commit_sha");
        return o;
    }

    private ObjectNode merged(String commit) {
        return mr("merged", false, SHA, "not_open").put("merge_commit_sha", commit);
    }

    private ObjectNode conflicted(boolean draft, String target) {
        ObjectNode o = mr("opened", draft, SHA, "conflict").put("has_conflicts", true);
        if (target != null) o.put("target_branch", target);
        return o;
    }

    private ObjectNode outcome(Callable<Object> call) {
        ObjectNode o = obj();
        try {
            Object v = call.call();
            if (v == null) o.putNull("ok");
            else o.set("ok", api.valueToTree(v));
        } catch (MergeRequestCloser.CloseRefusedException e) {
            o.put("refused", e.getMessage());
        } catch (InvocationTargetException e) {
            throw new AssertionError(e);
        } catch (Exception e) {
            o.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return o;
    }

    private void check(String file, Cases c, int minimum) throws IOException {
        assertThat(c.arr.size()).as(file + " 사례 수").isGreaterThanOrEqualTo(minimum);
        contract.checkJson("cases/" + file, c.arr);
    }

    // ================= fake GitLab =================

    private final class FakeGitLab implements AutoCloseable {
        final HttpServer server;
        final List<Reply> script;
        final AtomicInteger next = new AtomicInteger();
        final List<ObjectNode> requests = new CopyOnWriteArrayList<>();
        volatile boolean overrun;
        volatile boolean tokenWrong;

        FakeGitLab(List<Reply> script) throws IOException {
            this.script = script;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", ex -> {
                String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                ObjectNode rec = obj();
                rec.put("method", ex.getRequestMethod());
                String q = ex.getRequestURI().getRawQuery();
                rec.put("path", ex.getRequestURI().getRawPath() + (q == null ? "" : "?" + q));
                JsonNode body = raw.isEmpty() ? null : api.readTree(raw);
                if (body == null) rec.putNull("body");
                else rec.set("body", body);
                String ct = ex.getRequestHeaders().getFirst("Content-Type");
                if (ct == null) rec.putNull("contentType");
                else rec.put("contentType", ct);
                if (!TOKEN.equals(ex.getRequestHeaders().getFirst("PRIVATE-TOKEN"))) tokenWrong = true;
                if (rec.get("path").asText().contains(TOKEN) || raw.contains(TOKEN)) tokenWrong = true;
                int i = next.getAndIncrement();
                Reply reply;
                synchronized (requests) {
                    requests.add(rec);
                }
                if (i < script.size()) {
                    reply = script.get(i);
                } else {
                    overrun = true;
                    reply = new Reply(599, "{\"message\":\"fake gitlab: unscripted request\"}");
                }
                byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(reply.status(), bytes.length == 0 ? -1 : bytes.length);
                if (bytes.length > 0) ex.getResponseBody().write(bytes);
                ex.close();
            });
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private MergeRequestCloser gitlabCloser(String token, List<Long> sleeps) throws Exception {
        Class<?> sleeperType = Class.forName(WD + "GitLabMrCloser$Sleeper");
        Object sleeper = Proxy.newProxyInstance(sleeperType.getClassLoader(), new Class<?>[]{sleeperType}, (p, m, a) -> {
            sleeps.add((Long) a[0]);
            return null;
        });
        Constructor<GitLabMrCloser> ctor = GitLabMrCloser.class.getDeclaredConstructor(String.class, sleeperType);
        ctor.setAccessible(true);
        return ctor.newInstance(token, sleeper);
    }

    /** 한 사례: op(merge|deleteBranch|retarget)를 진짜 GitLabMrCloser로 돌린다. */
    private void gitlab(Cases c, String name, ObjectNode args, boolean tokenSet, List<Reply> script) throws Exception {
        ObjectNode node = c.add(name);
        ObjectNode call = node.putObject("call");
        call.put("op", args.get("op").asText());
        String repo = args.has("repo") ? args.get("repo").asText() : REPO;
        call.put("repo", repo);
        call.put("tokenSet", tokenSet);
        call.put("gitUrlTemplate", GITLAB_URL_TEMPLATE);
        node.put("outcomeRules", OUTCOME_RULES);
        args.fieldNames().forEachRemaining(k -> {
            if (!k.equals("op") && !k.equals("repo")) call.set(k, args.get(k));
        });
        ArrayNode responses = node.putArray("responses");
        for (Reply s : script) responses.addObject().put("status", s.status()).put("body", s.body());
        List<Long> sleeps = new ArrayList<>();
        try (FakeGitLab fake = new FakeGitLab(script)) {
            RepoRef ref = RepoRef.fromSnapshot(repo, "http://127.0.0.1:" + fake.port() + "/" + repo + ".git");
            MergeRequestCloser closer = gitlabCloser(tokenSet ? TOKEN : "", sleeps);
            ObjectNode out = outcome(() -> switch (args.get("op").asText()) {
                case "merge" -> closer.merge(ref, args.get("iid").asInt(), args.get("headSha").asText(), args.get("method").asText());
                case "deleteBranch" -> {
                    closer.deleteBranch(ref, args.get("branch").asText());
                    yield null;
                }
                case "retarget" -> closer.retargetDependents(ref, args.get("branch").asText(), args.get("newTarget").asText());
                default -> throw new AssertionError("op");
            });
            assertThat(fake.overrun).as(name + ": Java가 사례에 없는 요청을 보냈다").isFalse();
            assertThat(fake.tokenWrong).as(name + ": 토큰이 PRIVATE-TOKEN 헤더로만 가야 한다").isFalse();
            assertThat(fake.next.get()).as(name + ": 쓰이지 않은 응답이 남았다").isEqualTo(script.size());
            node.put("tokenHeader", "PRIVATE-TOKEN");
            ArrayNode reqs = node.putArray("requests");
            fake.requests.forEach(reqs::add);
            ArrayNode sl = node.putArray("sleeps");
            sleeps.forEach(sl::add);
            node.set("outcome", out);
            assertThat(out.toString()).as(name + ": 결과에 토큰이 새면 안 된다").doesNotContain(TOKEN).doesNotContain("glpat-ECHO");
        }
        if (!tokenSet) assertThat(node.get("requests")).as(name).isEmpty();
    }

    private ObjectNode mergeArgs(String method, String headSha) {
        return obj().put("op", "merge").put("iid", 7).put("headSha", headSha).put("method", method);
    }

    private void merge(Cases c, String name, Reply... script) throws Exception {
        gitlab(c, name, mergeArgs("merge", SHA), true, List.of(script));
    }

    private void merge(Cases c, String name, String method, Reply... script) throws Exception {
        gitlab(c, name, mergeArgs(method, SHA), true, List.of(script));
    }

    // ================= gitlab-merge.json =================

    @Test
    void gitlabMergeCases() throws Exception {
        Cases c = new Cases();
        String nonMerged200 = "{\"state\":\"opened\"}";
        merge(c, "plain-merge", r(200, mr("opened", false, SHA, "mergeable")), r(200, merged(MERGE_SHA)));
        merge(c, "squash-uses-squash-commit-when-no-merge-commit", "squash", r(200, mr("opened", false, SHA, "mergeable")),
                r(200, mr("merged", false, SHA, "not_open").put("squash_commit_sha", "5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a")));
        merge(c, "rebase-is-sent-like-merge", "rebase", r(200, mr("opened", false, SHA, "mergeable")), r(200, merged(MERGE_SHA)));
        merge(c, "merged-response-without-commit-is-null", r(200, mr("opened", false, SHA, "mergeable")), r(200, mr("merged", false, SHA, "not_open")));
        merge(c, "already-merged", r(200, merged(MERGE_SHA)));
        merge(c, "already-merged-without-commit", r(200, mr("merged", false, SHA, "not_open")));
        merge(c, "closed-without-merge", r(200, mr("closed", false, SHA, "not_open")));
        merge(c, "head-compare-ignores-case", r(200, mr("opened", false, SHA.toUpperCase(), "mergeable")), r(200, merged(MERGE_SHA)));
        merge(c, "head-mismatch", r(200, mr("opened", false, OTHER_SHA, "mergeable")));
        merge(c, "head-mismatch-empty-sha", r(200, mr("opened", false, "", "mergeable")));
        gitlab(c, "invalid-method", mergeArgs("fast-forward", SHA), true, List.of());
        gitlab(c, "token-not-set", mergeArgs("merge", SHA), false, List.of());
        gitlab(c, "nested-group-path-and-large-iid", mergeArgs("merge", SHA).put("repo", "acme/team/widgets").put("iid", 1234), true,
                List.of(r(200, mr("opened", false, SHA, "mergeable")), r(200, merged(MERGE_SHA))));
        merge(c, "get-404", r(404, "{\"message\":\"404 Not found\"}"));
        merge(c, "get-500-empty-body", r(500, ""));
        merge(c, "get-error-body-with-url-credentials-is-masked", r(401, "{\"message\":\"bad " + ECHO_URL + "\"}"));
        merge(c, "get-error-body-longer-than-300-is-cut", r(502, "x".repeat(400)));
        merge(c, "get-error-body-is-stripped", r(500, "  \n boom \n "));
        merge(c, "get-error-body-with-bare-token-is-not-masked-by-java", r(401, "{\"message\":\"token " + BARE + " rejected\"}"));

        // 병합 PUT이 200인데 아직 merged가 아닌 경우 — 2초씩 최대 5번 다시 조회
        merge(c, "async-merge-completes-after-polling", r(200, mr("opened", false, SHA, "mergeable")), r(200, nonMerged200),
                r(200, mr("opened", false, SHA, "mergeable")), r(200, merged(MERGE_SHA)));
        merge(c, "async-merge-never-completes", r(200, mr("opened", false, SHA, "mergeable")), r(200, nonMerged200),
                r(200, nonMerged200), r(200, nonMerged200), r(200, nonMerged200), r(200, nonMerged200), r(200, nonMerged200));
        merge(c, "async-merge-poll-fails", r(200, mr("opened", false, SHA, "mergeable")), r(200, nonMerged200), r(500, "{}"));

        // 병합 PUT 거부 — 사유는 detailed_merge_status를 다시 조회해 분류
        String[] details = {"ci_still_running", "ci_must_pass", "conflict", "broken_status", "need_rebase", "not_approved",
                "discussions_not_resolved", "checking", "weird_status", ""};
        for (String d : details) {
            merge(c, "rejected-405-detail-" + (d.isEmpty() ? "blank" : d), r(200, mr("opened", false, SHA, "mergeable")),
                    r(405, "{\"message\":\"nope\"}"), r(200, obj().put("detailed_merge_status", d)));
        }
        merge(c, "rejected-422-detail-ci", r(200, mr("opened", false, SHA, "mergeable")), r(422, "{}"), r(200, obj().put("detailed_merge_status", "ci_must_pass")));
        merge(c, "rejected-406-detail-lookup-fails", r(200, mr("opened", false, SHA, "mergeable")), r(406, "{}"), r(500, "{}"));
        merge(c, "rejected-409-head-moved", r(200, mr("opened", false, SHA, "mergeable")), r(409, "{}"));
        merge(c, "rejected-squash-409", "squash", r(200, mr("opened", false, SHA, "mergeable")), r(409, "{}"));

        // draft
        Reply draftGet = r(200, mr("opened", true, SHA, "draft_status"));
        Reply released = r(200, mr("opened", false, SHA, "mergeable"));
        merge(c, "draft-released-then-merged", draftGet, released, r(200, merged(MERGE_SHA)));
        merge(c, "draft-released-then-squash", "squash", draftGet, released, r(200, merged(MERGE_SHA)));
        String[] prefixes = {"[Draft] ", "(draft) ", "wip: ", "DRAFT:   ", "  Draft: "};
        for (int i = 0; i < prefixes.length; i++) {
            ObjectNode d = mr("opened", true, SHA, "draft_status").put("title", prefixes[i] + TITLE);
            merge(c, "draft-prefix-variant-" + i, r(200, d), released, r(200, merged(MERGE_SHA)));
        }
        merge(c, "draft-by-work-in-progress-flag",
                r(200, mr("opened", false, SHA, "draft_status").put("work_in_progress", true).put("title", "WIP: " + TITLE)), released,
                r(200, merged(MERGE_SHA)));
        merge(c, "draft-release-http-500", draftGet, r(500, "oops"));
        merge(c, "draft-release-still-draft", draftGet, r(200, mr("opened", true, SHA, "draft_status")));
        merge(c, "draft-released-then-conflict-restores-title", draftGet,
                r(200, conflicted(false, "main")), r(200, "{\"name\":\"main\"}"), r(200, mr("opened", true, SHA, "draft_status")));
        merge(c, "draft-released-then-conflict-restore-fails", draftGet,
                r(200, conflicted(false, "main")), r(200, "{\"name\":\"main\"}"), r(500, "{}"));
        merge(c, "draft-released-then-target-missing-restores-title", draftGet,
                r(200, conflicted(false, "gone")), r(404, "{\"message\":\"404 Branch Not Found\"}"), r(200, mr("opened", true, SHA, "draft_status")));
        merge(c, "draft-released-then-merge-rejected-restores-title", draftGet, released, r(405, "{}"),
                r(200, obj().put("detailed_merge_status", "ci_must_pass")), r(200, mr("opened", true, SHA, "draft_status")));
        merge(c, "draft-released-then-merge-rejected-restore-fails", draftGet, released, r(405, "{}"),
                r(200, obj().put("detailed_merge_status", "ci_must_pass")), r(500, "{}"));
        merge(c, "draft-released-then-merge-409-restores-title", draftGet, released, r(409, "{}"), r(200, mr("opened", true, SHA, "draft_status")));
        merge(c, "draft-released-then-computing-then-merge", draftGet, r(200, mr("opened", false, SHA, "checking")),
                r(200, mr("opened", false, SHA, "mergeable")), r(200, merged(MERGE_SHA)));
        merge(c, "draft-released-then-computing-exhausted-restores-title", draftGet, r(200, mr("opened", false, SHA, "checking")),
                r(200, mr("opened", false, SHA, "checking")), r(200, mr("opened", false, SHA, "checking")),
                r(200, mr("opened", false, SHA, "checking")), r(200, mr("opened", false, SHA, "checking")),
                r(200, mr("opened", false, SHA, "checking")), r(200, mr("opened", false, SHA, "checking")),
                r(200, mr("opened", false, SHA, "checking")), r(200, mr("opened", false, SHA, "checking")),
                r(200, mr("opened", false, SHA, "checking")), r(200, mr("opened", false, SHA, "checking")),
                r(200, mr("opened", true, SHA, "draft_status")));
        merge(c, "draft-released-then-head-moved-restores-title", draftGet, r(200, mr("opened", false, SHA, "checking")),
                r(200, mr("opened", false, OTHER_SHA, "mergeable")), r(200, mr("opened", true, SHA, "draft_status")));
        merge(c, "draft-released-then-merged-outside", draftGet, r(200, mr("opened", false, SHA, "checking")), r(200, merged("ext0")));
        merge(c, "draft-released-then-wait-read-fails-restores-title", draftGet, r(200, mr("opened", false, SHA, "checking")),
                r(500, "{}"), r(200, mr("opened", true, SHA, "draft_status")));
        merge(c, "draft-waits-on-legacy-merge-status-before-release",
                r(200, mr("opened", true, SHA, "draft_status").put("merge_status", "checking")),
                r(200, mr("opened", true, SHA, "draft_status").put("merge_status", "can_be_merged")), released, r(200, merged(MERGE_SHA)));

        // 계산 대기
        Reply checking = r(200, mr("opened", false, SHA, "checking"));
        merge(c, "computing-then-success", checking, checking, r(200, mr("opened", false, SHA, "mergeable")), r(200, merged(MERGE_SHA)));
        merge(c, "computing-unchecked-and-preparing", r(200, mr("opened", false, SHA, "unchecked")), r(200, mr("opened", false, SHA, "preparing")),
                r(200, mr("opened", false, SHA, "mergeable")), r(200, merged(MERGE_SHA)));
        merge(c, "computing-exhausted-refused", checking, checking, checking, checking, checking, checking, checking, checking,
                checking, checking, checking);
        merge(c, "computing-draft-exhausted-no-title-change", r(200, mr("opened", true, SHA, "draft_status").put("merge_status", "checking")),
                r(200, mr("opened", true, SHA, "draft_status").put("merge_status", "checking")),
                r(200, mr("opened", true, SHA, "draft_status").put("merge_status", "cannot_be_merged_recheck")),
                r(200, mr("opened", true, SHA, "draft_status").put("merge_status", "unchecked")),
                r(200, mr("opened", true, SHA, "draft_status").put("merge_status", "checking")),
                r(200, mr("opened", true, SHA, "draft_status").put("merge_status", "checking")),
                r(200, mr("opened", true, SHA, "draft_status").put("merge_status", "checking")),
                r(200, mr("opened", true, SHA, "draft_status").put("merge_status", "checking")),
                r(200, mr("opened", true, SHA, "draft_status").put("merge_status", "checking")),
                r(200, mr("opened", true, SHA, "draft_status").put("merge_status", "checking")),
                r(200, mr("opened", true, SHA, "draft_status").put("merge_status", "checking")));
        merge(c, "blank-detailed-with-legacy-computing-waits", r(200, mr("opened", false, SHA, "").put("merge_status", "checking")),
                r(200, mr("opened", false, SHA, "mergeable")), r(200, merged(MERGE_SHA)));
        merge(c, "legacy-merge-status-ignored-when-detailed-is-settled", r(200, mr("opened", false, SHA, "mergeable").put("merge_status", "unchecked")),
                r(200, merged(MERGE_SHA)));
        merge(c, "computing-then-conflict", checking, r(200, conflicted(false, "main")), r(200, "{\"name\":\"main\"}"));
        merge(c, "computing-then-head-moved", checking, r(200, mr("opened", false, OTHER_SHA, "mergeable")));
        merge(c, "computing-then-closed", checking, r(200, mr("closed", false, SHA, "not_open")));
        merge(c, "computing-then-merged-outside", checking, r(200, merged("ext1")));
        merge(c, "computing-read-fails", checking, r(500, "{}"));

        // 충돌
        merge(c, "conflict-target-exists", r(200, conflicted(false, "main")), r(200, "{\"name\":\"main\"}"));
        merge(c, "conflict-draft-target-exists-no-title-change", r(200, conflicted(true, "main")), r(200, "{\"name\":\"main\"}"));
        merge(c, "conflict-target-missing", r(200, conflicted(false, "gone/branch")), r(404, "{\"message\":\"404 Branch Not Found\"}"));
        merge(c, "conflict-target-check-500", r(200, conflicted(false, "main")), r(500, "{}"));
        merge(c, "conflict-target-404-other-message", r(200, conflicted(false, "main")), r(404, "{\"message\":\"404 Project Not Found\"}"));
        merge(c, "conflict-no-target-branch-field", r(200, conflicted(false, null)));
        merge(c, "conflict-target-with-special-characters", r(200, conflicted(false, "feature/a b#c")), r(404, "{\"message\":\"404 Branch Not Found\"}"));

        check("gitlab-merge.json", c, 60);
        // 대표 사례를 실제 값으로 한 번 더 단언
        assertThat(find(c, "plain-merge").get("outcome").get("ok").asText()).isEqualTo(MERGE_SHA);
        assertThat(find(c, "plain-merge").get("requests").get(1).get("body").toString())
                .isEqualTo("{\"sha\":\"" + SHA + "\",\"should_remove_source_branch\":false}");
        assertThat(find(c, "computing-exhausted-refused").get("sleeps")).hasSize(10);
        assertThat(find(c, "conflict-target-missing").get("outcome").get("refused").asText()).startsWith("target 브랜치 없음: gone/branch");
    }

    private JsonNode find(Cases c, String name) {
        for (JsonNode n : c.arr) if (name.equals(n.get("name").asText())) return n;
        throw new AssertionError("no case " + name);
    }

    // ================= gitlab-delete-branch.json =================

    @Test
    void gitlabDeleteBranchCases() throws Exception {
        Cases c = new Cases();
        ObjectNode del = obj().put("op", "deleteBranch").put("branch", BRANCH);
        gitlab(c, "deleted-204", del, true, List.of(r(204, "")));
        gitlab(c, "deleted-200", del, true, List.of(r(200, "{}")));
        gitlab(c, "branch-not-found-is-success", del, true, List.of(r(404, "{\"message\":\"404 Branch Not Found\"}")));
        gitlab(c, "other-404-is-failure", del, true, List.of(r(404, "{\"message\":\"404 Project Not Found\"}")));
        gitlab(c, "404-empty-body-is-failure", del, true, List.of(r(404, "")));
        gitlab(c, "500-is-failure", del, true, List.of(r(500, "{\"message\":\"boom\"}")));
        gitlab(c, "401-auth-failure", del, true, List.of(r(401, "{\"message\":\"401 Unauthorized\"}")));
        gitlab(c, "403-auth-failure", del, true, List.of(r(403, "{}")));
        gitlab(c, "409-is-failure-with-masked-body", del, true, List.of(r(409, "conflict at " + ECHO_URL)));
        gitlab(c, "failure-body-longer-than-300-is-cut", del, true, List.of(r(500, "y".repeat(350))));
        gitlab(c, "token-not-set", del, false, List.of());
        gitlab(c, "failure-body-with-bare-token-is-not-masked-by-java", del, true, List.of(r(500, "oops " + BARE)));
        gitlab(c, "branch-name-encoding-uses-form-encoding", obj().put("op", "deleteBranch").put("branch", "feature/a b#c&d"), true, List.of(r(204, "")));
        gitlab(c, "non-ascii-branch-name", obj().put("op", "deleteBranch").put("branch", "작업/검색"), true, List.of(r(204, "")));
        gitlab(c, "nested-group-path", obj().put("op", "deleteBranch").put("branch", BRANCH).put("repo", "acme/team/widgets"), true,
                List.of(r(204, "")));
        check("gitlab-delete-branch.json", c, 12);
        assertThat(find(c, "branch-name-encoding-uses-form-encoding").get("requests").get(0).get("path").asText())
                .isEqualTo("/api/v4/projects/acme%2Fwidgets/repository/branches/feature%2Fa+b%23c%26d");
    }

    // ================= gitlab-retarget.json =================

    @Test
    void gitlabRetargetCases() throws Exception {
        Cases c = new Cases();
        ObjectNode ret = obj().put("op", "retarget").put("branch", BRANCH).put("newTarget", "main");
        gitlab(c, "none", ret, true, List.of(r(200, "[]")));
        gitlab(c, "one", ret, true, List.of(r(200, "[{\"iid\":8}]"), r(200, "{}")));
        gitlab(c, "two-in-listed-order", ret, true, List.of(r(200, "[{\"iid\":9},{\"iid\":8}]"), r(200, "{}"), r(200, "{}")));
        gitlab(c, "list-500", ret, true, List.of(r(500, "{\"message\":\"boom\"}")));
        gitlab(c, "list-failure-body-with-bare-token-is-not-masked-by-java", ret, true, List.of(r(500, "oops " + BARE)));
        gitlab(c, "list-403", ret, true, List.of(r(403, "{}")));
        gitlab(c, "update-fails-after-first-moved", ret, true,
                List.of(r(200, "[{\"iid\":8},{\"iid\":9},{\"iid\":10}]"), r(200, "{}"), r(409, "{\"message\":\"locked\"}")));
        gitlab(c, "first-update-fails-with-masked-body", ret, true, List.of(r(200, "[{\"iid\":8}]"), r(500, ECHO_URL)));
        gitlab(c, "token-not-set", ret, false, List.of());
        gitlab(c, "branch-and-target-with-special-characters",
                obj().put("op", "retarget").put("branch", "feature/a b#c").put("newTarget", "release/1.0 x"), true,
                List.of(r(200, "[{\"iid\":8}]"), r(200, "{}")));
        gitlab(c, "nested-group-path", obj().put("op", "retarget").put("branch", BRANCH).put("newTarget", "main").put("repo", "acme/team/widgets"),
                true, List.of(r(200, "[{\"iid\":8}]"), r(200, "{}")));
        check("gitlab-retarget.json", c, 10);
        assertThat(find(c, "one").get("outcome").get("ok").get(0).asText()).isEqualTo("!8");
        assertThat(find(c, "one").get("requests").get(0).get("path").asText())
                .isEqualTo("/api/v4/projects/acme%2Fwidgets/merge_requests?state=opened&per_page=100&target_branch=netismaker%2Ftask-9000001-x");
    }

    // ================= gh-commands.json =================

    private record GhReply(int exitCode, String stdout) {
    }

    private GhReply g(int exitCode, String stdout) {
        return new GhReply(exitCode, stdout);
    }

    private GhReply view(String state, boolean draft, String head, String mss, String oid) {
        ObjectNode o = obj();
        o.put("state", state);
        o.put("isDraft", draft);
        o.put("headRefOid", head);
        o.put("mergeStateStatus", mss);
        if (oid == null) o.putNull("mergeCommit");
        else o.putObject("mergeCommit").put("oid", oid);
        return g(0, o.toString());
    }

    private void gh(Cases c, String name, ObjectNode args, GhReply... script) throws Exception {
        ObjectNode node = c.add(name);
        node.set("call", args);
        args.put("host", "github").putNull("gitUrl");
        node.put("outcomeRules", OUTCOME_RULES);
        ArrayNode replies = node.putArray("replies");
        for (GhReply s : script) replies.addObject().put("exitCode", s.exitCode()).put("stdout", s.stdout());
        List<List<String>> calls = new ArrayList<>();
        List<Long> sleeps = new ArrayList<>();
        AtomicInteger next = new AtomicInteger();
        boolean[] overrun = {false};
        Class<?> ghType = Class.forName(WD + "GitHubPrCloser$Gh");
        Class<?> sleeperType = Class.forName(WD + "GitHubPrCloser$Sleeper");
        Object ghSeam = Proxy.newProxyInstance(ghType.getClassLoader(), new Class<?>[]{ghType}, (p, m, a) -> {
            @SuppressWarnings("unchecked")
            List<String> argv = (List<String>) a[0];
            calls.add(new ArrayList<>(argv));
            int i = next.getAndIncrement();
            if (i >= script.length) {
                overrun[0] = true;
                return new ProcessRunner.Result(599, "fake gh: unscripted command");
            }
            return new ProcessRunner.Result(script[i].exitCode(), script[i].stdout());
        });
        Object sleeper = Proxy.newProxyInstance(sleeperType.getClassLoader(), new Class<?>[]{sleeperType}, (p, m, a) -> {
            sleeps.add((Long) a[0]);
            return null;
        });
        Constructor<GitHubPrCloser> ctor = GitHubPrCloser.class.getDeclaredConstructor(ghType, sleeperType);
        ctor.setAccessible(true);
        MergeRequestCloser closer = ctor.newInstance(ghSeam, sleeper);
        RepoRef ref = RepoRef.fromSnapshot(args.get("repo").asText(), null);
        ObjectNode out = outcome(() -> switch (args.get("op").asText()) {
            case "merge" -> closer.merge(ref, args.get("number").asInt(), args.get("headSha").asText(), args.get("method").asText());
            case "deleteBranch" -> {
                closer.deleteBranch(ref, args.get("branch").asText());
                yield null;
            }
            case "retarget" -> closer.retargetDependents(ref, args.get("branch").asText(), args.get("newTarget").asText());
            default -> throw new AssertionError("op");
        });
        assertThat(overrun[0]).as(name + ": Java가 사례에 없는 gh 명령을 냈다").isFalse();
        assertThat(next.get()).as(name + ": 쓰이지 않은 응답이 남았다").isEqualTo(script.length);
        ArrayNode cl = node.putArray("calls");
        calls.forEach(cmd -> {
            ArrayNode a = cl.addArray();
            cmd.forEach(a::add);
        });
        ArrayNode sl = node.putArray("sleeps");
        sleeps.forEach(sl::add);
        node.set("outcome", out);
        assertThat(out.toString()).as(name).doesNotContain("glpat-ECHO").doesNotContain("ghp_");
    }

    private ObjectNode ghMerge(String method, String headSha) {
        return obj().put("op", "merge").put("repo", REPO).put("number", 5).put("headSha", headSha).put("method", method);
    }

    @Test
    void ghCommandCases() throws Exception {
        Cases c = new Cases();
        GhReply open = view("OPEN", false, SHA, "CLEAN", null);
        GhReply openDraft = view("OPEN", true, SHA, "CLEAN", null);
        GhReply done = view("MERGED", false, SHA, "UNKNOWN", MERGE_SHA);
        GhReply ok = g(0, "");
        ObjectNode m = ghMerge("merge", SHA);

        gh(c, "merge-plain", m, open, g(0, "merged"), done);
        gh(c, "merge-squash", ghMerge("squash", SHA), open, ok, done);
        gh(c, "merge-rebase", ghMerge("rebase", SHA), open, ok, done);
        gh(c, "merge-invalid-method", ghMerge("ff", SHA));
        gh(c, "merge-draft-ready-then-merge", m, openDraft, ok, ok, done);
        gh(c, "merge-already-merged", m, done);
        gh(c, "merge-already-merged-without-commit", m, view("MERGED", false, SHA, "UNKNOWN", null));
        gh(c, "merge-closed", m, view("CLOSED", false, SHA, "UNKNOWN", null));
        gh(c, "merge-head-mismatch", m, view("OPEN", false, OTHER_SHA, "CLEAN", null));
        gh(c, "merge-head-compare-ignores-case", m, view("OPEN", false, SHA.toUpperCase(), "CLEAN", null), ok, done);
        gh(c, "merge-conflict-dirty", m, view("OPEN", false, SHA, "DIRTY", null));
        gh(c, "merge-draft-conflict-does-nothing", m, view("OPEN", true, SHA, "DIRTY", null));
        gh(c, "merge-view-fails", m, g(1, "gh: Could not resolve to a PullRequest"));
        gh(c, "merge-view-fails-masks-url-credentials", m, g(1, "fatal: " + ECHO_URL));
        gh(c, "merge-draft-ready-fails", m, openDraft, g(1, "HTTP 403"));
        gh(c, "merge-rejected-head-modified", m, open, g(1, "X Head branch was modified. Review and try the merge again."));
        gh(c, "merge-rejected-head-commit", m, open, g(1, "the head commit does not match"));
        gh(c, "merge-rejected-behind-status", m, view("OPEN", false, SHA, "BEHIND", null), g(1, "nope"));
        gh(c, "merge-rejected-not-up-to-date", m, open, g(1, "Pull request is not up to date"));
        gh(c, "merge-rejected-blocked-status", m, view("OPEN", false, SHA, "BLOCKED", null), g(1, "nope"));
        gh(c, "merge-rejected-status-check-text", m, open, g(1, "required status check \"ci\" is expected"));
        gh(c, "merge-rejected-checks-text", m, open, g(1, "Checks are pending"));
        gh(c, "merge-rejected-permission", m, open, g(1, "GraphQL: Permission denied"));
        gh(c, "merge-rejected-protected", m, open, g(1, "protected branch rules"));
        gh(c, "merge-rejected-other", m, open, g(1, "  something else \n"));
        gh(c, "merge-rejected-empty-output", m, open, g(2, ""));
        gh(c, "merge-rejected-output-masks-url-credentials", m, open, g(1, "remote: " + ECHO_URL));
        gh(c, "merge-rejected-output-cut-at-300", m, open, g(1, "z".repeat(400)));
        gh(c, "merge-rejected-draft-restored", m, openDraft, ok, g(1, "required status check \"ci\" is expected"), ok);
        gh(c, "merge-rejected-draft-restore-fails", m, openDraft, ok, g(1, "protected branch"), g(1, "HTTP 500"));
        gh(c, "merge-accepted-but-queued-completes-after-polling", m, open, ok, view("OPEN", false, SHA, "CLEAN", null),
                view("OPEN", false, SHA, "CLEAN", null), done);
        gh(c, "merge-accepted-but-never-merged", m, open, ok, view("OPEN", false, SHA, "CLEAN", null), view("OPEN", false, SHA, "CLEAN", null),
                view("OPEN", false, SHA, "CLEAN", null), view("OPEN", false, SHA, "CLEAN", null), view("OPEN", false, SHA, "CLEAN", null),
                view("OPEN", false, SHA, "CLEAN", null));
        gh(c, "merge-accepted-draft-never-merged-does-not-restore", m, openDraft, ok, ok, view("OPEN", false, SHA, "CLEAN", null),
                view("OPEN", false, SHA, "CLEAN", null), view("OPEN", false, SHA, "CLEAN", null), view("OPEN", false, SHA, "CLEAN", null),
                view("OPEN", false, SHA, "CLEAN", null), view("OPEN", false, SHA, "CLEAN", null));
        gh(c, "merge-recheck-view-fails", m, open, ok, g(1, "gh: network"));
        gh(c, "merge-nested-repo-path", ghMerge("merge", SHA).put("repo", "acme/team/widgets"), open, ok, done);

        ObjectNode del = obj().put("op", "deleteBranch").put("repo", REPO).put("branch", BRANCH);
        gh(c, "delete-ok", del, ok);
        gh(c, "delete-reference-does-not-exist-is-success", del, g(1, "gh: Reference does not exist (HTTP 422)"));
        gh(c, "delete-other-failure", del, g(1, "HTTP 403: Resource not accessible"));
        gh(c, "delete-failure-empty-output", del, g(1, ""));
        gh(c, "delete-failure-masks-url-credentials", del, g(1, ECHO_URL));
        gh(c, "delete-failure-with-bare-token-is-not-masked-by-java", del, g(1, "HTTP 500 " + BARE));
        gh(c, "merge-rejected-output-with-bare-token-is-not-masked-by-java", m, open, g(1, "denied " + BARE));
        gh(c, "delete-branch-name-is-not-encoded", obj().put("op", "deleteBranch").put("repo", REPO).put("branch", "feature/a b#c"), ok);

        ObjectNode ret = obj().put("op", "retarget").put("repo", REPO).put("branch", BRANCH).put("newTarget", "main");
        gh(c, "retarget-none", ret, g(0, "[]"));
        gh(c, "retarget-one", ret, g(0, "[{\"number\":8}]"), ok);
        gh(c, "retarget-two-in-listed-order", ret, g(0, "[{\"number\":9},{\"number\":8}]"), ok, ok);
        gh(c, "retarget-list-fails", ret, g(1, "HTTP 500"));
        gh(c, "retarget-edit-fails-after-first-moved", ret, g(0, "[{\"number\":8},{\"number\":9}]"), ok, g(1, "HTTP 403"));
        gh(c, "retarget-first-edit-fails", ret, g(0, "[{\"number\":8}]"), g(1, "HTTP 403"));

        check("gh-commands.json", c, 45);
        assertThat(find(c, "merge-plain").get("calls").get(1).toString())
                .isEqualTo("[\"pr\",\"merge\",\"5\",\"--repo\",\"acme/widgets\",\"--merge\",\"--match-head-commit\",\"" + SHA + "\"]");
        assertThat(find(c, "merge-accepted-but-never-merged").get("sleeps")).hasSize(5);
    }
}
