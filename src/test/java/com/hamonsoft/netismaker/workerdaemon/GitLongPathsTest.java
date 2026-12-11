package com.hamonsoft.netismaker.workerdaemon;

import com.hamonsoft.netismaker.dto.WorkerTaskResponse;
import com.hamonsoft.netismaker.git.GitRemotes;
import com.hamonsoft.netismaker.git.RepoRef;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Windows 경로 한도(260자)를 넘는 파일을 워커 git이 전역 설정 없이 꺼내는지 — 실제 git, file:// bare 원격.
 *
 * Git for Windows는 {@code core.longpaths}가 꺼져 있으면(기본) 체크아웃 폴더와 레포 안 경로를 합쳐 260자를 넘는 파일에서
 * {@code Filename too long}으로 멈춘다 — 2026-12-11 질문 세션 #81(인터뷰 서비스, PR #161). 워커 캐시·worktree 경로도 이 레포에서
 * 약 244·257자라 여유가 거의 없다. 이 PC는 전역 {@code core.longpaths=true}라, build.gradle의 test 블록이 전역·시스템 git 설정을
 * 비운다(빈 {@code GIT_CONFIG_GLOBAL} + {@code GIT_CONFIG_NOSYSTEM}) — 그 설정이 먹었는지는 두 번째 시험의 대조군(평범한 git clone이
 * 실패해야 한다)이 확인한다. 다른 OS의 git에는 이 한도가 없어 Windows에서만 돈다.
 */
@EnabledOnOs(OS.WINDOWS)
class GitLongPathsTest {

    /** 레포 안 경로(159자) — 원격 폴더에서는 260자 안이고, 체크아웃 폴더와 합치면 넘는다. */
    private static final String LONG_FILE = "deep/" + "a".repeat(150) + ".txt";
    /** 긴 파일의 전체 경로 길이. */
    private static final int TOTAL = 270;

    @TempDir Path tmp;
    private Path bare;
    private String sha;

    @BeforeEach
    void longRemote() throws Exception {
        Path seed = Files.createDirectories(tmp.resolve("seed").resolve("deep")).getParent();
        git(seed, "init", "-q", "-b", "main");
        Files.writeString(seed.resolve(LONG_FILE), "long\n");
        git(seed, "add", "-A");
        git(seed, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "long");
        sha = git(seed, "rev-parse", "HEAD").strip();
        bare = tmp.resolve("remote.git");
        git(tmp, "clone", "-q", "--bare", seed.toString(), bare.toString());
    }

    @Test
    void ensure_fresh_clones_the_long_file() throws Exception {
        Path repos = padded("a", "repos/acme/widgets/" + LONG_FILE).resolve("repos");

        GitRepoCache.CheckedOutRepo repo = new GitRepoCache(props(repos, tmp.resolve("w"))).ensureFresh(ref(), "main");

        assertLong(repo.dir().toPath().resolve(LONG_FILE));
    }

    @Test
    void ensure_fresh_finishes_a_cache_whose_earlier_checkout_failed() throws Exception {
        Path repos = padded("b", "repos/acme/widgets/" + LONG_FILE).resolve("repos");
        Path cacheDir = repos.resolve("acme").resolve("widgets");
        Files.createDirectories(cacheDir.getParent());
        // 대조군: 전역·시스템 설정이 비어 있으면 평범한 git은 그 파일을 꺼내지 못하고 .git만 남긴다(세션 #81의 체크아웃 폴더).
        // 여기서 성공하면 build.gradle의 빈 설정이 자식 git에 닿지 않은 것이라 이 클래스의 다른 시험도 믿을 수 없다.
        ProcessRunner.Result plain = ProcessRunner.run(tmp.toFile(),
                List.of("git", "clone", "-q", "--depth=1", "--branch", "main", bare.toUri().toString(),
                        cacheDir.toString()), 60);
        assertThat(plain.exitCode()).as(plain.stdout()).isNotZero();
        assertThat(plain.stdout()).contains("Filename too long");
        assertThat(cacheDir.resolve(".git")).isDirectory();
        assertThat(cacheDir.resolve(LONG_FILE)).doesNotExist();

        new GitRepoCache(props(repos, tmp.resolve("w"))).ensureFresh(ref(), "main");

        assertLong(cacheDir.resolve(LONG_FILE));
    }

    @Test
    void worktree_add_checks_out_the_long_file_for_implementation_and_deploy() throws Exception {
        // 캐시는 짧은 경로, worktree 자리만 길다 — worktree add만 본다
        Path root = padded("c", "w/acme/widgets/deploy-7/" + LONG_FILE).resolve("w");
        WorkerProperties p = props(tmp.resolve("r"), root);
        GitRepoCache cache = new GitRepoCache(p);
        File cacheDir = cache.ensureFresh(ref(), "main").dir();
        String key = GitRemotes.localKey(ref());
        WorktreeService worktrees = new WorktreeService(p, cache);

        File impl = worktrees.create(cacheDir, key, "main", 7, "long").dir();
        File deploy = worktrees.createForDeploy(cacheDir, key, "main", 7);

        assertLong(impl.toPath().resolve(LONG_FILE));
        assertLong(deploy.toPath().resolve(LONG_FILE));
    }

    @Test
    void ref_worktree_checks_out_the_long_file() throws Exception {
        Path root = padded("d", "w/_refs/task-7/3/" + LONG_FILE).resolve("w");
        WorkerProperties p = props(tmp.resolve("r"), root);
        var refRepo = new WorkerTaskResponse.TaskRefRepo(3L, "legacy", "acme/legacy", bare.toUri().toString(),
                "github", "main", sha);

        WorktreeService.RefWorktree made = new WorktreeService(p, new GitRepoCache(p)).createRefWorktree(7, refRepo);

        assertLong(made.dir().toPath().resolve(LONG_FILE));
        assertThat(made.baseline()).isEmpty();
    }

    @Test
    void commit_and_push_sees_an_edit_to_the_long_file() throws Exception {
        Path dir = padded("e", "c/" + LONG_FILE).resolve("c");
        // 준비는 시험 쪽 git(긴 경로 켬)으로 — GitOpsService의 status·add·commit·push만 본다
        git(tmp, "-c", "core.longpaths=true", "clone", "-q", bare.toUri().toString(), dir.toString());
        Files.writeString(dir.resolve(LONG_FILE), "changed\n");

        String pushed = new GitOpsService(props(tmp.resolve("r"), tmp.resolve("w")))
                .commitAndPush(dir.toFile(), ref(), "netismaker/task-7", "feat: long");

        assertThat(git(bare, "rev-parse", "refs/heads/netismaker/task-7").strip()).isEqualTo(pushed);
        assertThat(git(bare, "show", pushed + ":" + LONG_FILE)).isEqualTo("changed\n");
    }

    // ── 도우미 ──

    private RepoRef ref() {
        return new RepoRef("github", "acme/widgets", bare.toUri().toString());
    }

    /** {@code tmp/<tag><p…>/<tail>}이 정확히 {@link #TOTAL}자가 되는 {@code tmp/<tag><p…>} — 긴 파일 하나만 260자를 넘게. */
    private Path padded(String tag, String tail) {
        int base = tmp.resolve(tag).resolve(tail).toString().length();
        Path dir = tmp.resolve(tag + "p".repeat(TOTAL - base));
        assertThat(dir.resolve(tail).toString()).hasSize(TOTAL);
        return dir;
    }

    private static void assertLong(Path file) throws Exception {
        assertThat(file.toString().length()).isGreaterThan(260);
        assertThat(Files.readString(file)).matches("long\\r?\\n");
    }

    private static WorkerProperties props(Path reposDir, Path worktreeRoot) {
        var deploy = new WorkerProperties.Deploy(null, null, 0, null, null, null, null, 0, 0, null,
                null, 0, 0, 0, null, 0, null);
        return new WorkerProperties("w1", null, null, null, 0, 0, 0, 0, 0, reposDir.toString(), null,
                null, null, null, null, null, worktreeRoot.toString(), null, null, null, null, null, null,
                null, deploy, new WorkerProperties.RepoCacheCleanup(false, null, 30), null);
    }

    private static String git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        return ProcessRunner.requireSuccess(dir.toFile(), cmd, 60);
    }
}
