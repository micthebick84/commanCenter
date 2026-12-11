package com.hamonsoft.netismaker.workerdaemon;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * 워커 git 명령은 {@link WorkerGit}로만 조립한다 — 맨 {@code "git"}으로 시작하는 명령이 새로 생기면 그 호출만
 * {@code core.longpaths} 없이 돌아 Windows 긴 경로에서 {@code Filename too long}으로 멈춘다(2026-12-11 질문
 * 세션 #81). 실제 git으로 긴 경로를 확인하는 {@link GitLongPathsTest}는 Windows에서만 돌므로(CI 백엔드 잡은 Ubuntu)
 * 어느 OS에서나 도는 이 소스 검사가 새 호출처를 잡는다.
 */
class WorkerGitPrefixGuardTest {

    private static final Path WORKER_SOURCES = Path.of("src/main/java/com/hamonsoft/netismaker/workerdaemon");
    private static final Pattern BARE_GIT = Pattern.compile("\"git\"");

    @Test
    void only_worker_git_spells_the_git_executable() throws IOException {
        assertThat(WORKER_SOURCES).isDirectory();
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(WORKER_SOURCES)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                if (file.getFileName().toString().equals("WorkerGit.java")) continue;
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    if (BARE_GIT.matcher(lines.get(i)).find()) {
                        offenders.add(WORKER_SOURCES.relativize(file) + ":" + (i + 1) + ": " + lines.get(i).strip());
                    }
                }
            }
        }
        assertThat(offenders).as("WorkerGit.git(...)로 조립할 것").isEmpty();
    }

    @Test
    void the_prefix_turns_long_paths_on_right_after_the_executable() {
        assertThat(WorkerGit.PREFIX).containsExactly("git", "-c", "core.longpaths=true");
        assertThat(WorkerGit.git("status", "--porcelain"))
                .containsExactly("git", "-c", "core.longpaths=true", "status", "--porcelain");
    }
}
