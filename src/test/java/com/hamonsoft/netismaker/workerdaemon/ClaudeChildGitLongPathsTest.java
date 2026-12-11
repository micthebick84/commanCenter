package com.hamonsoft.netismaker.workerdaemon;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 워커가 띄운 claude 세션(과 그 서브에이전트)이 worktree 안에서 직접 부르는 git도 Windows 경로 한도(260자)를 넘는 파일을
 * 다루는지 — {@link ClaudeExecAdapter#processBuilder}가 만든 env를 받은 실제 git.
 *
 * <p>워커 자신의 git은 {@link WorkerGit#PREFIX}로 {@code -c core.longpaths=true}를 달지만(PR #162), 세션의 git은 그 PC의 git
 * 설정만 따랐다. 이 PC는 전역 {@code core.longpaths=true}라 build.gradle의 test 블록이 전역·시스템 git 설정을 비운다 — 대조군(평범한
 * git)이 실패해야 그 설정이 자식 git에 닿은 것이다. 긴 경로에서 git은 멈추기만 하는 게 아니라 조용히 틀린다: 추적 중인 긴 파일의
 * 수정은 {@code status}에 안 보이고 {@code add -A}는 종료 코드 0으로 아무것도 올리지 않는다(새 파일만 128). 그래서 종료 코드가 아니라
 * 출력을 본다. 다른 OS의 git에는 이 한도가 없어 Windows에서만 돈다.
 */
@EnabledOnOs(OS.WINDOWS)
class ClaudeChildGitLongPathsTest {

    /** 추적 중인 긴 파일(레포 안 159자) — worktree 폴더와 합치면 {@link #TOTAL}자. */
    private static final String TRACKED = "deep/" + "a".repeat(150) + ".txt";
    /** 세션이 새로 만든 긴 파일 — 같은 길이. */
    private static final String ADDED = "deep/" + "b".repeat(150) + ".txt";
    private static final int TOTAL = 270;

    @TempDir Path tmp;

    @Test
    void claude_child_git_sees_and_stages_files_past_260_characters() throws Exception {
        Path dir = padded("wt", TRACKED);
        Files.createDirectories(dir.resolve("deep"));
        git(dir, "init", "-q", "-b", "main");
        Files.writeString(dir.resolve(TRACKED), "long\n");
        // 준비는 시험 쪽 git(긴 경로 켬)으로 — 세션이 받은 worktree 상태를 만든다
        git(dir, "-c", "core.longpaths=true", "add", "-A");
        git(dir, "-c", "core.longpaths=true", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "long");
        // 세션이 한 일: 추적 중인 긴 파일 수정 + 새 긴 파일
        Files.writeString(dir.resolve(TRACKED), "changed\n");
        Files.writeString(dir.resolve(ADDED), "added\n");
        assertThat(dir.resolve(TRACKED).toString()).hasSize(TOTAL);

        // 대조군: 이 JVM의 env 그대로 받은 git — 수정을 못 보고, 새 파일은 Filename too long으로 못 올린다.
        // 여기서 성공하면 build.gradle의 빈 전역 설정이 자식 git에 닿지 않은 것이라 아래 확인도 믿을 수 없다.
        Out plainStatus = run(new ProcessBuilder(gitCmd("status", "--porcelain")).directory(dir.toFile()));
        assertThat(plainStatus.stdout()).doesNotContain(TRACKED);
        assertThat(plainStatus.stderr()).contains("Filename too long");
        Out plainAdd = run(new ProcessBuilder(gitCmd("add", "-A")).directory(dir.toFile()));
        assertThat(plainAdd.exit()).as(plainAdd.stderr()).isNotZero();
        assertThat(plainAdd.stderr()).contains("Filename too long");

        // claude 자식 env를 받은 git(세션의 Bash 도구가 부르는 git과 같은 env)
        Out status = claudeGit(dir, "status", "--porcelain");
        assertThat(status.stderr()).doesNotContain("Filename too long");
        assertThat(status.stdout()).contains(" M " + TRACKED, "?? " + ADDED);
        Out add = claudeGit(dir, "add", "-A");
        assertThat(add.exit()).as(add.stderr()).isZero();
        assertThat(claudeGit(dir, "diff", "--cached", "--name-only").stdout().lines())
                .containsExactlyInAnyOrder(TRACKED, ADDED);
    }

    // ── 도우미 ──

    /** {@code tmp/<tag><p…>/<tail>}이 정확히 {@link #TOTAL}자가 되는 {@code tmp/<tag><p…>}. */
    private Path padded(String tag, String tail) {
        int base = tmp.resolve(tag).resolve(tail).toString().length();
        Path dir = tmp.resolve(tag + "p".repeat(TOTAL - base));
        assertThat(dir.resolve(tail).toString()).hasSize(TOTAL);
        return dir;
    }

    private static Out claudeGit(Path dir, String... args) throws Exception {
        return run(ClaudeExecAdapter.processBuilder(gitCmd(args), dir.toFile(), Map.of()));
    }

    private static List<String> gitCmd(String... args) {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        return cmd;
    }

    private static void git(Path dir, String... args) throws Exception {
        ProcessRunner.requireSuccess(dir.toFile(), gitCmd(args), 60);
    }

    private record Out(int exit, String stdout, String stderr) {}

    /** stdout·stderr를 따로 읽는다 — 긴 경로 오류는 stderr로 가고 stdout은 조용히 비기 때문. */
    private static Out run(ProcessBuilder pb) throws Exception {
        Path err = Files.createTempFile("git-err", ".txt");
        try {
            Process p = pb.redirectError(err.toFile()).start();
            p.getOutputStream().close();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
            return new Out(p.exitValue(), out, Files.readString(err, StandardCharsets.UTF_8));
        } finally {
            Files.deleteIfExists(err);
        }
    }
}
