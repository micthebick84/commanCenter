package com.hamonsoft.netismaker.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hamonsoft.netismaker.dto.ActiveWorktreeTaskSummary;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.util.FileTrees;
import com.hamonsoft.netismaker.workerdaemon.GitRepoCache;
import com.hamonsoft.netismaker.workerdaemon.RepoCacheCleanupJob;
import com.hamonsoft.netismaker.workerdaemon.WorkerHttpClient;
import com.hamonsoft.netismaker.workerdaemon.WorkerProperties;
import com.hamonsoft.netismaker.workerdaemon.WorktreeCleanupJob;
import com.hamonsoft.netismaker.workerdaemon.WorktreeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * worker-rs 정리 작업(worktree·레포 캐시) 이식의 계약(스펙 2026-12-22 §7.1) — 폴더 모양 사례. 사례의 {@code setup} 단계대로 임시 폴더를
 * 만들고 진짜 Java 작업을 한 번 돌려 결과({@code out})를 적는다. 다시 쓰기:
 * ./gradlew test --tests '*WorkerRsCleanupCasesTest' -Dcontract.update=true --no-daemon
 *
 * <p><b>사례 폴더</b>: 사례마다 새 폴더(실경로)이고 시작할 때 {@code repos/}·{@code worktrees/}·{@code outside/}만 있다. 모든 경로는
 * 사례 폴더 기준이고 구분자는 {@code /}다. 작업 설정은 reposDir = {@code repos}, worktreeRoot = {@code worktrees}, branchPrefix =
 * {@code netismaker/}, retentionDays = 7, unusedDays = 30이며 {@code config}에는 이와 다른 값만 있다({@code config.worktreeRoot}는
 * 없는 폴더를 가리킬 수 있다).
 *
 * <p><b>setup 단계</b>(적힌 순서로. 만들 때 없는 상위 폴더는 함께 만든다):
 * <ul>
 * <li>{@code dir} — 폴더. {@code file} — UTF-8 {@code text}를 그대로 쓴다({@code {root}} = 사례 폴더의 {@code /} 구분 절대 경로).
 * <li>{@code repo} — {@code git init -b main} 뒤 {@code a.txt}(내용 {@code hello})를 커밋한다. {@code branch} — {@code git branch name}.
 * <li>{@code worktree} — {@code repo}에서 {@code git worktree add --detach <path의 절대 경로>}. {@code gitlock} — {@code git worktree lock}.
 *     모든 git은 {@code -c user.name=t -c user.email=t@t -c core.longpaths=true}, 빈 전역 설정, 시스템 설정 없음.
 * <li>{@code link} — {@code path}에 {@code target}(절대 경로로)을 가리키는 링크. Windows는 정션, 그 밖은 심볼릭 링크.
 * <li>{@code ageTree} — {@code path} 아래 전부와 {@code path}의 수정 시각을 (지금 − {@code days}일)로, 깊은 것부터. 링크는 따라가지 않고
 *     링크 항목 자체의 시각도 바꾸지 않는다. {@code age} — {@code path} 하나만.
 * <li>{@code hold} — 파일을 열어(없으면 만든다, 내용은 건드리지 않는다) 회차 동안 배타 잠금을 쥔다.
 * </ul>
 *
 * <p>{@code active}(worktree 사례만)는 진행 중 작업 id 목록이고 {@code "error"}면 조회가 실패한다.
 *
 * <p><b>out</b>: {@code outcomes}의 키는 worktree는 사례 폴더 기준 경로, 레포 캐시는 localKey. {@code branches}의 키는 {@code repo} 단계의
 * path이고 값은 {@code refs/heads}의 정렬된 짧은 이름. {@code worktreeMeta}(worktree 사례만)는 같은 키에 회차 뒤 남은
 * {@code .git/worktrees/} 항목 이름(정렬, 폴더가 없으면 빈 목록). {@code holders} 문장 안의 사례 폴더는 {@code {root}}. {@code remaining}은 회차 뒤
 * 남은 모든 항목(사례 폴더 자신 제외)의 경로를 글자순으로 정렬한 것이다 — {@code .git}은 적되 안쪽은 빼고, 링크는 끝에
 * {@code " -> link"}를 붙이고 따라가지 않는다. 회차가 예외를 던지면 {@code out}은 {@code {"error":true, "remaining":[…]}}이다
 * (예외를 기대한다고 표시한 사례만 — 그 밖의 예외는 시험 실패).
 */
class WorkerRsCleanupCasesTest {

    private static final String WIDGETS = "repos/acme/widgets";
    private static final String WIDGETS_LOCK = "repos/acme/widgets.lock";
    private static final String WIDGETS_MARKER = "repos/acme/widgets.last-used";
    private static final String META = WIDGETS + "/.git/worktrees/task-1";
    private static final String WT = "worktrees/acme/widgets/";
    private static final String REFS = "worktrees/_refs/";

    private final WorkerRsContractTest contract = new WorkerRsContractTest();

    @TempDir
    Path tmp;

    private Path gitConfig;
    private int seq;

    @BeforeEach
    void setUp() throws IOException {
        tmp = tmp.toRealPath();
        gitConfig = Files.createFile(tmp.resolve("empty.gitconfig"));
    }

    // ---------- worktree cleanup ----------

    @Test
    void worktreeCleanupCases() throws Exception {
        WorkerRsJobsCasesTest.Cases cases = new WorkerRsJobsCasesTest.Cases(contract);
        JsonNode out;

        Case c = widgets(cases, "eight-days-old-removed");
        for (String b : List.of("netismaker/task-5-x", "netismaker/task-55-x", "netismaker/task-2-x")) c.branch(WIDGETS, b);
        for (String d : List.of("task-5", "deploy-2", "design-3", "patch-before-4", "patch-after-6")) c.worktree(WIDGETS, WT + d);
        c.ageTree("worktrees", 8);
        out = worktreeRound(c);
        for (String d : List.of("task-5", "deploy-2", "design-3", "patch-before-4", "patch-after-6")) outcome(out, WT + d, "REMOVED");
        meta(out, WIDGETS);
        assertThat(texts(out.get("branches").get(WIDGETS)))
                .containsExactly("main", "netismaker/task-2-x", "netismaker/task-55-x");

        c = widgets(cases, "branch-prefix-from-config");
        c.config.put("branchPrefix", "bot/");
        c.branch(WIDGETS, "bot/task-5-x").branch(WIDGETS, "netismaker/task-5-x")
                .worktree(WIDGETS, WT + "task-5").ageTree("worktrees", 8);
        out = worktreeRound(c);
        assertThat(texts(out.get("branches").get(WIDGETS))).containsExactly("main", "netismaker/task-5-x");

        c = widgets(cases, "six-days-old-kept").worktree(WIDGETS, WT + "task-1").ageTree("worktrees", 6);
        outcome(worktreeRound(c), WT + "task-1", "TOO_NEW");

        c = widgets(cases, "retention-days-from-config").worktree(WIDGETS, WT + "task-1").ageTree("worktrees", 6);
        c.config.put("retentionDays", 3);
        outcome(worktreeRound(c), WT + "task-1", "REMOVED");

        c = widgets(cases, "recent-git-file-keeps-old-folder").worktree(WIDGETS, WT + "task-1")
                .ageTree("worktrees", 30).age(WT + "task-1/.git", 0);
        outcome(worktreeRound(c), WT + "task-1", "TOO_NEW");

        c = widgets(cases, "active-task-kept").worktree(WIDGETS, WT + "task-4").worktree(WIDGETS, WT + "task-5")
                .ageTree("worktrees", 30);
        c.active.add(4L);
        out = worktreeRound(c);
        outcome(out, WT + "task-4", "ACTIVE");
        outcome(out, WT + "task-5", "REMOVED");

        c = widgets(cases, "active-lookup-fails-skips-round").worktree(WIDGETS, WT + "task-1").ageTree("worktrees", 30);
        c.activeError = true;
        out = worktreeRound(c);
        assertThat(out.get("skipReason").asText()).isEqualTo("진행 중 작업 조회 실패");

        c = widgets(cases, "job-lock-held-skips-round").worktree(WIDGETS, WT + "task-1").ageTree("worktrees", 30)
                .hold("worktrees/.worktree-cleanup.lock");
        out = worktreeRound(c);
        assertThat(out.get("skipReason").asText()).isEqualTo("같은 worktree-root를 다른 워커가 정리 중");

        c = widgets(cases, "repo-lock-held-busy").worktree(WIDGETS, WT + "task-1").ageTree("worktrees", 30)
                .hold(WIDGETS_LOCK);
        outcome(worktreeRound(c), WT + "task-1", "BUSY");

        c = widgets(cases, "git-worktree-lock-kept").worktree(WIDGETS, WT + "task-1").gitlock(WIDGETS, WT + "task-1")
                .ageTree("worktrees", 30);
        outcome(worktreeRound(c), WT + "task-1", "GIT_LOCKED");

        // .git을 읽을 수 없는 모양(폴더) — 잠긴 것으로 본다
        c = widgets(cases, "dot-git-folder-treated-as-locked").dir(WT + "task-1/.git").ageTree("worktrees", 30);
        outcome(worktreeRound(c), WT + "task-1", "GIT_LOCKED");

        // .git 파일이 gitdir: 로 시작하지 않음 — 모르는 모양이라 잠긴 것으로 본다
        c = widgets(cases, "dot-git-file-without-gitdir-treated-as-locked").file(WT + "task-1/.git", "not a gitdir line\n")
                .ageTree("worktrees", 30);
        outcome(worktreeRound(c), WT + "task-1", "GIT_LOCKED");

        // 상대 경로 gitdir은 worktree 폴더 기준이다 — 잘못 풀면 locked를 못 보고 지운다
        c = widgets(cases, "relative-gitdir-locked-kept")
                .file(WT + "task-1/.git", "gitdir: " + "../".repeat(4) + "outside/meta\n")
                .file("outside/meta/locked", "").ageTree("outside", 30).ageTree("worktrees", 30);
        outcome(worktreeRound(c), WT + "task-1", "GIT_LOCKED");

        c = cases(cases, "orphan-without-cache-removed").file("worktrees/acme/ghost/task-9/a.txt", "x")
                .ageTree("worktrees", 30);
        outcome(worktreeRound(c), "worktrees/acme/ghost/task-9", "REMOVED");

        c = widgets(cases, "unrecognised-names-ignored").worktree(WIDGETS, WT + "task-1")
                .dir(WT + "other-1").dir(WT + "task-007").dir(WT + "task-").dir(WT + "Task-2").dir(WT + "task-3-x")
                .file(WT + "task-8", "a file, not a folder").ageTree("worktrees", 30);
        out = worktreeRound(c);
        outcome(out, WT + "task-1", "REMOVED");
        assertThat(out.get("outcomes")).hasSize(1);

        c = cases(cases, "dot-repository-name-processed").file("worktrees/acme/.github/task-10/a.txt", "x")
                .ageTree("worktrees", 30);
        outcome(worktreeRound(c), "worktrees/acme/.github/task-10", "REMOVED");

        c = cases(cases, "dot-folder-at-root-ignored").file("worktrees/.hidden/widgets/task-11/a.txt", "x")
                .ageTree("worktrees", 30);
        assertThat(worktreeRound(c).get("outcomes")).isEmpty();

        c = cases(cases, "linked-owner-repo-and-worktree-ignored")
                .file("outside/owner/repo/task-1/a.txt", "x").file("outside/repo/task-2/a.txt", "x")
                .file("outside/wt/a.txt", "x").file(WT + "task-4/a.txt", "x")
                .link("worktrees/linked", "outside/owner").link("worktrees/acme/linkrepo", "outside/repo")
                .link(WT + "task-3", "outside/wt").ageTree("outside", 30).ageTree("worktrees", 30);
        out = worktreeRound(c);
        outcome(out, WT + "task-4", "REMOVED");
        assertThat(out.get("outcomes")).hasSize(1);
        assertThat(texts(out.get("remaining"))).contains("outside/owner/repo/task-1/a.txt", "outside/repo/task-2/a.txt",
                "outside/wt/a.txt", "worktrees/linked -> link");

        c = widgets(cases, "link-inside-worktree-not-followed").file("outside/keep/data.txt", "keep")
                .worktree(WIDGETS, WT + "task-1").file("worktrees/acme/ghost/task-2/a.txt", "x")
                .link(WT + "task-1/out", "outside/keep").link("worktrees/acme/ghost/task-2/out", "outside/keep")
                .ageTree("outside", 30).ageTree("worktrees", 30);
        out = worktreeRound(c);
        outcome(out, WT + "task-1", "REMOVED");
        outcome(out, "worktrees/acme/ghost/task-2", "REMOVED");
        assertThat(texts(out.get("remaining"))).contains("outside/keep/data.txt");

        // ---- 참조 폴더 worktrees/_refs/task-{id}/{카탈로그 id} ----
        c = widgets(cases, "ref-with-source-cache-removed").worktree(WIDGETS, REFS + "task-20/1").ageTree("worktrees", 30);
        out = worktreeRound(c);
        outcome(out, REFS + "task-20/1", "REMOVED");
        meta(out, WIDGETS);   // 원본 캐시를 찾아 git으로 지웠다 — 폴더만 지웠으면 "1"이 남는다
        assertThat(texts(out.get("remaining"))).doesNotContain(REFS + "task-20");

        c = cases(cases, "ref-without-source-cache-removed")
                .file(REFS + "task-20/2/.git", "gitdir: {root}/repos/acme/gone/.git/worktrees/2\n")
                .file(REFS + "task-20/3/a.txt", "x").ageTree("worktrees", 30);
        out = worktreeRound(c);
        outcome(out, REFS + "task-20/2", "REMOVED");
        outcome(out, REFS + "task-20/3", "REMOVED");

        c = widgets(cases, "ref-source-lock-held-busy").worktree(WIDGETS, REFS + "task-20/1").ageTree("worktrees", 30)
                .hold(WIDGETS_LOCK);
        out = worktreeRound(c);
        outcome(out, REFS + "task-20/1", "BUSY");
        meta(out, WIDGETS, "1");

        // 5. 상대 경로 gitdir — 원본을 찾아야 레포 락에 막힌다(못 찾으면 폴더만 지운다)
        c = widgets(cases, "ref-relative-gitdir-source-found-busy")
                .dir(WIDGETS + "/.git/worktrees/1")
                .file(REFS + "task-20/1/.git", "gitdir: " + "../".repeat(4) + WIDGETS + "/.git/worktrees/1\n")
                .ageTree("worktrees", 30).hold(WIDGETS_LOCK);
        outcome(worktreeRound(c), REFS + "task-20/1", "BUSY");

        // repos 밖의 캐시는 믿지 않는다 — git 없이 폴더만 지워 그 캐시의 메타는 남는다
        c = cases(cases, "ref-source-outside-repos-folder-only").repo("outside/acme/widgets")
                .worktree("outside/acme/widgets", REFS + "task-20/1").ageTree("worktrees", 30);
        out = worktreeRound(c);
        outcome(out, REFS + "task-20/1", "REMOVED");
        meta(out, "outside/acme/widgets", "1");

        c = widgets(cases, "ref-git-worktree-lock-kept").worktree(WIDGETS, REFS + "task-20/1")
                .gitlock(WIDGETS, REFS + "task-20/1").ageTree("worktrees", 30);
        outcome(worktreeRound(c), REFS + "task-20/1", "GIT_LOCKED");

        c = widgets(cases, "ref-of-active-task-kept").worktree(WIDGETS, REFS + "task-20/1").ageTree("worktrees", 30);
        c.active.add(20L);
        outcome(worktreeRound(c), REFS + "task-20/1", "ACTIVE");

        c = cases(cases, "ref-unrecognised-names-ignored")
                .file(REFS + "task-abc/1/a.txt", "x").file(REFS + "deploy-3/1/a.txt", "x")
                .file(REFS + "task-21/01/a.txt", "x").file(REFS + "task-21/abc/a.txt", "x")
                .file(REFS + "task-21/7", "a file, not a folder").file(REFS + "task-22/1/a.txt", "x")
                .ageTree("worktrees", 30);
        out = worktreeRound(c);
        outcome(out, REFS + "task-22/1", "REMOVED");
        assertThat(out.get("outcomes")).hasSize(1);

        c = cases(cases, "ref-non-empty-task-folder-kept").file(REFS + "task-5/1/a.txt", "x")
                .file(REFS + "task-5/note.txt", "x").ageTree("worktrees", 30);
        out = worktreeRound(c);
        outcome(out, REFS + "task-5/1", "REMOVED");
        assertThat(texts(out.get("remaining"))).contains(REFS + "task-5", REFS + "task-5/note.txt");

        check("cases/job-worktree-cleanup.json", cases.arr);
    }

    // ---------- repo cache cleanup ----------

    @Test
    void repoCacheCleanupCases() throws Exception {
        WorkerRsJobsCasesTest.Cases cases = new WorkerRsJobsCasesTest.Cases(contract);
        JsonNode out;

        Case c = widgets(cases, "unused-31-days-deleted").file(WIDGETS_MARKER, "marker")
                .ageTree("repos/acme", 31);
        out = cacheRound(c);
        outcome(out, "acme/widgets", "DELETED");
        assertThat(texts(out.get("remaining"))).contains(WIDGETS_LOCK)
                .doesNotContain(WIDGETS, WIDGETS_MARKER);

        c = widgets(cases, "unused-29-days-recent").ageTree("repos/acme", 29);
        outcome(cacheRound(c), "acme/widgets", "RECENT");

        c = widgets(cases, "unused-days-from-config").ageTree("repos/acme", 6);
        c.config.put("unusedDays", 3);
        outcome(cacheRound(c), "acme/widgets", "DELETED");

        c = widgets(cases, "recent-marker-only").ageTree("repos/acme", 31).file(WIDGETS_MARKER, "marker");
        outcome(cacheRound(c), "acme/widgets", "RECENT");

        c = widgets(cases, "recent-git-file-only").file(WIDGETS_MARKER, "marker").ageTree("repos/acme", 31)
                .age(WIDGETS + "/.git/HEAD", 0);
        outcome(cacheRound(c), "acme/widgets", "RECENT");

        // 사용 근거 파일 하나만 최근 — 그 파일을 읽지 않으면 지워진다(FETCH_HEAD와 .git/worktrees는 먼저 만든다)
        c = widgets(cases, "recent-fetch-head-only").file(WIDGETS + "/.git/FETCH_HEAD", "")
                .ageTree("repos/acme", 31).age(WIDGETS + "/.git/FETCH_HEAD", 0);
        outcome(cacheRound(c), "acme/widgets", "RECENT");
        for (String[] evidence : new String[][] {{"index", "index"}, {"config", "config"}, {"head-log", "logs/HEAD"}}) {
            c = widgets(cases, "recent-" + evidence[0] + "-only").ageTree("repos/acme", 31)
                    .age(WIDGETS + "/.git/" + evidence[1], 0);
            outcome(cacheRound(c), "acme/widgets", "RECENT");
        }
        c = widgets(cases, "recent-worktrees-folder-only").dir(WIDGETS + "/.git/worktrees")
                .ageTree("repos/acme", 31).age(WIDGETS + "/.git/worktrees", 0);
        outcome(cacheRound(c), "acme/widgets", "RECENT");

        c = cases(cases, "no-lock-sibling-unknown").repo(WIDGETS).ageTree("repos/acme", 31);
        out = cacheRound(c);
        outcome(out, "acme/widgets", "UNKNOWN");
        assertThat(texts(out.get("remaining"))).doesNotContain(WIDGETS_LOCK);

        c = cases(cases, "no-git-folder-unknown").file(WIDGETS + "/a.txt", "x").file(WIDGETS_LOCK, "")
                .file(WIDGETS_MARKER, "marker").ageTree("repos/acme", 31);
        outcome(cacheRound(c), "acme/widgets", "UNKNOWN");

        c = cases(cases, "no-activity-time-unknown").dir(WIDGETS + "/.git").file(WIDGETS_LOCK, "")
                .ageTree("repos/acme", 31);
        outcome(cacheRound(c), "acme/widgets", "UNKNOWN");

        c = widgets(cases, "live-worktree-kept").worktree(WIDGETS, WT + "task-1").ageTree("worktrees", 31)
                .ageTree("repos/acme", 31);
        held(cacheRound(c), "{root}/" + WT + "task-1");

        c = widgets(cases, "git-file-missing-folder-remains-kept").file(META + "/gitdir", gitdir(WT + "task-1"))
                .dir(WT + "task-1").ageTree("repos/acme", 31);
        held(cacheRound(c), "{root}/" + WT + "task-1");

        c = widgets(cases, "gone-worktree-under-root-deleted").file(META + "/gitdir", gitdir(WT + "task-1"))
                .ageTree("repos/acme", 31);
        outcome(cacheRound(c), "acme/widgets", "DELETED");

        c = widgets(cases, "gone-worktree-outside-root-kept").file(META + "/gitdir", gitdir("outside/gone/task-1"))
                .ageTree("repos/acme", 31);
        held(cacheRound(c), "{root}/outside/gone/task-1 (worktree-root 밖 — 볼륨·링크 끊김?: {root}/outside)");

        c = widgets(cases, "worktree-root-missing-kept").file(META + "/gitdir", gitdir(WT + "task-1"))
                .ageTree("repos/acme", 31);
        c.config.put("worktreeRoot", "missing-worktrees");
        held(cacheRound(c), "{root}/" + WT + "task-1 (worktree-root 접근 불가)");

        c = widgets(cases, "locked-marker-kept").file(META + "/gitdir", gitdir(WT + "task-1"))
                .file(META + "/locked", "").ageTree("repos/acme", 31);
        held(cacheRound(c), "{root}/" + META + " (git worktree lock)");

        c = widgets(cases, "empty-gitdir-kept").file(META + "/gitdir", "\n").ageTree("repos/acme", 31);
        held(cacheRound(c), "{root}/" + META + " (gitdir 비어 있음)");

        c = widgets(cases, "gitdir-is-folder-kept").dir(META + "/gitdir").ageTree("repos/acme", 31);
        held(cacheRound(c), "{root}/" + META + " (gitdir 읽기 실패)");

        c = widgets(cases, "worktrees-meta-is-file-kept").file(WIDGETS + "/.git/worktrees", "x").ageTree("repos/acme", 31);
        held(cacheRound(c), "{root}/" + WIDGETS + "/.git/worktrees (목록 읽기 실패)");

        // 메타 폴더(repos/acme/widgets/.git/worktrees/task-1) 기준 상대 경로 — 사례 폴더까지 여섯 단계
        c = widgets(cases, "relative-gitdir-kept").file(WT + "task-1/.git", "x")
                .file(META + "/gitdir", "../".repeat(6) + WT + "task-1/.git\n").ageTree("repos/acme", 31);
        held(cacheRound(c), "{root}/" + WT + "task-1");

        c = widgets(cases, "repo-lock-held-busy").ageTree("repos/acme", 31).hold(WIDGETS_LOCK);
        outcome(cacheRound(c), "acme/widgets", "BUSY");

        c = widgets(cases, "job-lock-held-skips-round").ageTree("repos/acme", 31).hold("repos/.repo-cache-cleanup.lock");
        out = cacheRound(c);
        assertThat(out.get("skipped").asBoolean()).isTrue();
        assertThat(out.get("outcomes")).isEmpty();

        c = cases(cases, "leftover-trash-removed").file("repos/.trash/acme+gone-1/pack", "x");
        out = cacheRound(c);
        assertThat(texts(out.get("remaining"))).contains("repos/.trash").doesNotContain("repos/.trash/acme+gone-1");

        c = cases(cases, "gitlab-flattened-path-deleted").repo("repos/_gitlab/group+proj")
                .file("repos/_gitlab/group+proj.lock", "").ageTree("repos/_gitlab", 31);
        outcome(cacheRound(c), "_gitlab/group+proj", "DELETED");

        check("cases/job-repo-cache-cleanup.json", cases.arr);
    }

    // ---------- case description ----------

    /** 사례 하나의 입력. setup은 JSON 그대로 두고 그 JSON을 실행한다 — 적힌 것과 만든 것이 달라질 수 없다. */
    private static final class Case {
        final ObjectNode node;
        final ArrayNode setup;
        final ObjectNode config;
        final List<Long> active = new ArrayList<>();
        boolean activeError;
        /** 회차 예외를 기대하는 사례만 켠다(지금은 없음). */
        boolean expectError;

        Case(ObjectNode node) {
            this.node = node;
            setup = node.putArray("setup");
            config = node.putObject("config");
        }

        private ObjectNode step(String op) {
            return setup.addObject().put("op", op);
        }

        Case dir(String path) {
            step("dir").put("path", path);
            return this;
        }

        Case file(String path, String text) {
            step("file").put("path", path).put("text", text);
            return this;
        }

        Case repo(String path) {
            step("repo").put("path", path);
            return this;
        }

        Case branch(String repo, String name) {
            step("branch").put("repo", repo).put("name", name);
            return this;
        }

        Case worktree(String repo, String path) {
            step("worktree").put("repo", repo).put("path", path);
            return this;
        }

        Case gitlock(String repo, String path) {
            step("gitlock").put("repo", repo).put("path", path);
            return this;
        }

        Case link(String path, String target) {
            step("link").put("path", path).put("target", target);
            return this;
        }

        Case ageTree(String path, int days) {
            step("ageTree").put("path", path).put("days", days);
            return this;
        }

        Case age(String path, int days) {
            step("age").put("path", path).put("days", days);
            return this;
        }

        Case hold(String path) {
            step("hold").put("path", path);
            return this;
        }
    }

    private static Case cases(WorkerRsJobsCasesTest.Cases cases, String name) {
        return new Case(cases.add(name));
    }

    /** 캐시 repos/acme/widgets + 소유 표식(.lock). */
    private static Case widgets(WorkerRsJobsCasesTest.Cases cases, String name) {
        return cases(cases, name).repo(WIDGETS).file(WIDGETS_LOCK, "");
    }

    /** git이 쓰는 모양의 gitdir 한 줄 — worktree의 .git 파일 절대 경로. */
    private static String gitdir(String worktree) {
        return "{root}/" + worktree + "/.git\n";
    }

    // ---------- rounds ----------

    private JsonNode worktreeRound(Case c) throws Exception {
        ObjectNode n = c.node;
        if (c.activeError) n.put("active", "error");
        else c.active.forEach(n.putArray("active")::add);
        return round(c, (root, props, out) -> {
            WorkerHttpClient http = mock(WorkerHttpClient.class);
            if (c.activeError) {
                when(http.activeWorktreeTasks()).thenThrow(new RestClientException("404 Not Found"));
            } else {
                when(http.activeWorktreeTasks()).thenReturn(c.active.stream()
                        .map(id -> new ActiveWorktreeTaskSummary(id, TaskStatus.IMPLEMENTING)).toList());
            }
            GitRepoCache repos = new GitRepoCache(props);
            Object r = ReflectionTestUtils.invokeMethod(
                    new WorktreeCleanupJob(props, repos, new WorktreeService(props, repos), http), "runOnce");
            out.put("skipReason", (String) ReflectionTestUtils.invokeMethod(r, "skipReason"));
            Map<String, String> outcomes = new TreeMap<>();
            Map<Path, Object> raw = ReflectionTestUtils.invokeMethod(r, "outcomes");
            raw.forEach((path, o) -> outcomes.put(relative(root, path), o.toString()));
            outcomes.forEach(out.putObject("outcomes")::put);
        }, true);
    }

    private JsonNode cacheRound(Case c) throws Exception {
        return round(c, (root, props, out) -> {
            Object r = ReflectionTestUtils.invokeMethod(
                    new RepoCacheCleanupJob(props, new GitRepoCache(props)), "runOnce");
            out.put("skipped", (boolean) ReflectionTestUtils.invokeMethod(r, "skipped"));
            Map<String, Object> raw = ReflectionTestUtils.invokeMethod(r, "outcomes");
            Map<String, String> outcomes = new TreeMap<>();
            raw.forEach((key, o) -> outcomes.put(key, o.toString()));
            outcomes.forEach(out.putObject("outcomes")::put);
            Map<String, List<String>> holders = ReflectionTestUtils.invokeMethod(r, "worktreeHolders");
            ObjectNode h = out.putObject("holders");
            String prefix = root.toString().replace('\\', '/');
            new TreeMap<>(holders).forEach((key, list) -> {
                ArrayNode a = h.putArray(key);
                list.forEach(s -> a.add(s.replace('\\', '/').replace(prefix, "{root}")));
            });
            out.put("trashLeft", (int) ReflectionTestUtils.invokeMethod(r, "trashLeft"));
        }, false);
    }

    private interface Job {
        void run(Path root, WorkerProperties props, ObjectNode out) throws Exception;
    }

    private JsonNode round(Case c, Job job, boolean worktreeCase) throws Exception {
        Path root = Files.createDirectory(tmp.resolve("c" + ++seq));
        List<FileChannel> held = new ArrayList<>();
        try {
            for (String d : List.of("repos", "worktrees", "outside")) Files.createDirectory(root.resolve(d));
            for (JsonNode step : c.setup) apply(root, step, held);
            WorkerProperties props = props(root, c.config);
            ObjectNode out = c.node.putObject("out");
            try {
                job.run(root, props, out);
            } catch (Exception e) {
                if (!c.expectError) throw e;   // 시험 자신의 실수를 {"error":true}로 적지 않는다
                out.removeAll();
                out.put("error", true);
            }
            for (FileChannel ch : held) ch.close();
            if (worktreeCase && !out.has("error")) {
                branches(root, c.setup, out.putObject("branches"));
                worktreeMeta(root, c.setup, out.putObject("worktreeMeta"));
            }
            remaining(root).forEach(out.putArray("remaining")::add);
            return out;
        } finally {
            for (FileChannel ch : held) ch.close();
            // 링크를 따라가지 않고 읽기 전용(git 객체)도 지운다
            assertThat(FileTrees.deleteTree(root).failures()).as("사례 폴더 삭제 실패: " + root).isZero();
        }
    }

    private WorkerProperties props(Path root, JsonNode config) {
        WorkerProperties props = mock(WorkerProperties.class);
        when(props.reposDir()).thenReturn(root.resolve("repos").toString());
        when(props.worktreeRoot()).thenReturn(root.resolve(config.path("worktreeRoot").asText("worktrees")).toString());
        when(props.branchPrefix()).thenReturn(config.path("branchPrefix").asText("netismaker/"));
        when(props.worktreeCleanup()).thenReturn(
                new WorkerProperties.WorktreeCleanup(true, null, config.path("retentionDays").asInt(7)));
        when(props.repoCacheCleanup()).thenReturn(
                new WorkerProperties.RepoCacheCleanup(true, null, config.path("unusedDays").asInt(30)));
        return props;
    }

    // ---------- setup steps ----------

    private void apply(Path root, JsonNode step, List<FileChannel> held) throws Exception {
        String op = step.get("op").asText();
        Path path = step.has("path") ? root.resolve(step.get("path").asText()) : null;
        switch (op) {
            case "dir" -> Files.createDirectories(path);
            case "file" -> {
                Files.createDirectories(path.getParent());
                String text = step.get("text").asText().replace("{root}", root.toString().replace('\\', '/'));
                Files.write(path, text.getBytes(StandardCharsets.UTF_8));
            }
            case "repo" -> {
                Files.createDirectories(path);
                git(path, "init", "-b", "main");
                Files.writeString(path.resolve("a.txt"), "hello");
                git(path, "add", "-A");
                git(path, "commit", "-m", "init");
            }
            case "branch" -> git(root.resolve(step.get("repo").asText()), "branch", step.get("name").asText());
            case "worktree" -> git(root.resolve(step.get("repo").asText()), "worktree", "add", "--detach", path.toString());
            case "gitlock" -> git(root.resolve(step.get("repo").asText()), "worktree", "lock", path.toString());
            case "link" -> link(path, root.resolve(step.get("target").asText()));
            case "ageTree" -> ageTree(path, step.get("days").asInt());
            case "age" -> age(path, step.get("days").asInt());
            case "hold" -> {
                Files.createDirectories(path.getParent());
                FileChannel ch = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                held.add(ch);
                ch.lock();   // 채널을 닫으면 풀린다
            }
            default -> throw new IllegalArgumentException("모르는 단계: " + op);
        }
    }

    private String git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "user.name=t", "-c", "user.email=t@t",
                "-c", "core.longpaths=true"));
        cmd.addAll(List.of(args));
        return run(dir, cmd);
    }

    private String run(Path dir, List<String> cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true);
        pb.environment().put("GIT_CONFIG_GLOBAL", gitConfig.toString());
        pb.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).as("시간 초과: " + cmd).isTrue();
        assertThat(p.exitValue()).as(cmd + "\n" + out).isZero();
        return out;
    }

    private void link(Path link, Path target) throws Exception {
        Files.createDirectories(link.getParent());
        if (System.getProperty("os.name").startsWith("Windows")) {
            run(link.getParent(), List.of("cmd", "/c", "mklink", "/J", link.toString(), target.toString()));
        } else {
            Files.createSymbolicLink(link, target);
        }
    }

    private static void age(Path path, int days) throws IOException {
        Files.setLastModifiedTime(path, FileTime.from(Instant.now().minus(Duration.ofDays(days))));
    }

    private static void ageTree(Path top, int days) throws IOException {
        Files.walkFileTree(top, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                return attrs.isOther() ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;   // 정션
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!attrs.isSymbolicLink() && !attrs.isOther()) age(file, days);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) throw exc;
                age(dir, days);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    // ---------- what is left ----------

    private void branches(Path root, JsonNode setup, ObjectNode out) throws Exception {
        for (JsonNode step : setup) {
            if (!"repo".equals(step.get("op").asText())) continue;
            String path = step.get("path").asText();
            Path repo = root.resolve(path);
            if (!Files.isDirectory(repo.resolve(".git"))) continue;
            List<String> names = new ArrayList<>(
                    git(repo, "for-each-ref", "--format=%(refname:short)", "refs/heads").lines().toList());
            Collections.sort(names);
            names.forEach(out.putArray(path)::add);
        }
    }

    private static void worktreeMeta(Path root, JsonNode setup, ObjectNode out) throws IOException {
        for (JsonNode step : setup) {
            if (!"repo".equals(step.get("op").asText())) continue;
            String path = step.get("path").asText();
            Path meta = root.resolve(path).resolve(".git").resolve("worktrees");
            ArrayNode names = out.putArray(path);
            if (!Files.isDirectory(meta)) continue;
            try (var entries = Files.list(meta)) {
                entries.map(p -> p.getFileName().toString()).sorted().forEach(names::add);
            }
        }
    }

    private static List<String> remaining(Path root) throws IOException {
        List<String> found = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (dir.equals(root)) return FileVisitResult.CONTINUE;
                boolean link = attrs.isOther();
                found.add(relative(root, dir) + (link ? " -> link" : ""));
                return link || ".git".equals(dir.getFileName().toString())
                        ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                found.add(relative(root, file) + (attrs.isSymbolicLink() || attrs.isOther() ? " -> link" : ""));
                return FileVisitResult.CONTINUE;
            }
        });
        Collections.sort(found);
        return found;
    }

    private static String relative(Path root, Path path) {
        return root.relativize(path).toString().replace('\\', '/');
    }

    // ---------- guards (값은 적지 않는다 — 사례가 이름대로의 갈래에 닿았는지만 본다) ----------

    private static void outcome(JsonNode out, String key, String expected) {
        assertThat(out.path("outcomes").path(key).asText()).as(key + " in " + out).isEqualTo(expected);
    }

    private static void meta(JsonNode out, String repo, String... names) {
        assertThat(texts(out.path("worktreeMeta").get(repo))).as("worktreeMeta in " + out).containsExactly(names);
    }

    private static void held(JsonNode out, String holder) {
        outcome(out, "acme/widgets", "WORKTREE");
        assertThat(texts(out.get("holders").get("acme/widgets"))).containsExactly(holder);
    }

    private static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(x -> out.add(x.asText()));
        return out;
    }

    private void check(String file, JsonNode cases) throws IOException {
        // 임시 경로나 OS 구분자가 새면 Ubuntu에서 어긋난다
        String temp = tmp.toString().replace('\\', '/');
        List<String> strings = new ArrayList<>();
        cases.findValues("out").forEach(o -> collect(o, strings));
        assertThat(strings).noneMatch(s -> s.contains("\\") || s.contains(temp));
        contract.checkJson(file, cases);
    }

    private static void collect(JsonNode n, List<String> into) {
        if (n.isTextual()) into.add(n.asText());
        n.forEach(x -> collect(x, into));
    }
}
