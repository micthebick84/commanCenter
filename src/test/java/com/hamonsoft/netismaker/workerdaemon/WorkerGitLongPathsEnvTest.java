package com.hamonsoft.netismaker.workerdaemon;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * claude 자식 env에 붙이는 git 긴 경로 설정({@link WorkerGit#addLongPathsEnv}) — 번호 잇기와 {@code GIT_CONFIG_COUNT} 해석.
 * 해석 규칙은 git 2.55(Windows)로 확인한 값이다: {@code GIT_CONFIG_COUNT=<값> git config --get-regexp …}가 받는지·{@code bogus count}·
 * {@code too many entries}인지. 같은 사례를 Rust가 계약 파일 {@code claude-git-env.json}으로 따른다.
 */
class WorkerGitLongPathsEnvTest {

    @Test
    void adds_entry_zero_when_the_env_has_no_git_config() {
        Map<String, String> env = new HashMap<>(Map.of("PATH", "/bin"));

        assertThat(WorkerGit.addLongPathsEnv(env)).isTrue();

        assertThat(env).containsExactlyInAnyOrderEntriesOf(Map.of(
                "PATH", "/bin",
                "GIT_CONFIG_COUNT", "1",
                "GIT_CONFIG_KEY_0", "core.longpaths",
                "GIT_CONFIG_VALUE_0", "true"));
    }

    @Test
    void appends_after_the_existing_entries_without_touching_them() {
        Map<String, String> env = new HashMap<>(Map.of(
                "GIT_CONFIG_COUNT", "2",
                "GIT_CONFIG_KEY_0", "maintenance.auto", "GIT_CONFIG_VALUE_0", "false",
                "GIT_CONFIG_KEY_1", "core.longpaths", "GIT_CONFIG_VALUE_1", "false"));

        assertThat(WorkerGit.addLongPathsEnv(env)).isTrue();

        // 앞의 core.longpaths=false는 그대로 두지만 뒤에 붙인 true가 이긴다(git은 마지막 값을 쓴다)
        assertThat(env).containsExactlyInAnyOrderEntriesOf(Map.of(
                "GIT_CONFIG_COUNT", "3",
                "GIT_CONFIG_KEY_0", "maintenance.auto", "GIT_CONFIG_VALUE_0", "false",
                "GIT_CONFIG_KEY_1", "core.longpaths", "GIT_CONFIG_VALUE_1", "false",
                "GIT_CONFIG_KEY_2", "core.longpaths", "GIT_CONFIG_VALUE_2", "true"));
    }

    @Test
    void leaves_the_env_alone_when_git_rejects_the_count() {
        Map<String, String> env = new HashMap<>(Map.of("GIT_CONFIG_COUNT", "abc", "GIT_CONFIG_KEY_0", "user.name"));
        Map<String, String> before = Map.copyOf(env);

        assertThat(WorkerGit.addLongPathsEnv(env)).isFalse();

        assertThat(env).isEqualTo(before);
    }

    /** git이 받는 값 → 그 개수 뒤에 붙인다. */
    @ParameterizedTest(name = "[{0}] → {1}")
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "\"\"          | 0",
            "0             | 0",
            "2             | 2",
            "\" 2\"        | 2",
            "\"\t2\"       | 2",
            "+1            | 1",
            "-0            | 0",
            "007           | 7",
            "2147483646    | 2147483646",
    })
    void counts_git_accepts_are_continued(String count, int index) {
        assertThat(WorkerGit.longPathsEnv(count)).containsExactly(
                Map.entry("GIT_CONFIG_COUNT", Integer.toString(index + 1)),
                Map.entry("GIT_CONFIG_KEY_" + index, "core.longpaths"),
                Map.entry("GIT_CONFIG_VALUE_" + index, "true"));
    }

    /** git이 거부하는 값(bogus count·too many entries), 그리고 하나 더 붙이면 거부될 INT_MAX → 손대지 않는다. */
    @ParameterizedTest(name = "[{0}]")
    @ValueSource(strings = {"2 ", " ", "+", "-", "abc", "1.5", "-1", "2147483647", "2147483648", "99999999999999999999"})
    void counts_git_rejects_are_left_alone(String count) {
        assertThat(WorkerGit.longPathsEnv(count)).isNull();
    }

    @Test
    void a_missing_count_is_zero() {
        assertThat(WorkerGit.longPathsEnv(null)).containsEntry("GIT_CONFIG_KEY_0", "core.longpaths");
    }

    @Test
    void the_prefix_and_the_env_turn_on_the_same_setting() {
        assertThat(WorkerGit.PREFIX).containsExactly("git", "-c",
                WorkerGit.LONG_PATHS_KEY + "=" + WorkerGit.LONG_PATHS_VALUE);
    }
}
