package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.RepoCatalogEntry;
import com.hamonsoft.netismaker.service.GitLabProjectClient;
import com.hamonsoft.netismaker.service.GitLabProjectClient.GitLabProject;
import com.hamonsoft.netismaker.service.TaskException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DefaultBranchesTest {

    private final GitLabProjectClient gitlab = mock(GitLabProjectClient.class);
    private final Clock clock = mock(Clock.class);
    private final DefaultBranches branches = new DefaultBranches(gitlab, "https://git.example.com", clock);
    private Instant now = Instant.parse("2026-01-01T00:00:00Z");

    @BeforeEach
    void setUp() {
        when(clock.instant()).thenAnswer(i -> now);
    }

    private static RepoCatalogEntry repo(String path, String defaultBranch) {
        return RepoCatalogEntry.create(path, "https://git.example.com/" + path + ".git", "gitlab", path, defaultBranch, null, "admin");
    }

    private void gitlabSays(String path, String branch) {
        when(gitlab.findByPath(path)).thenReturn(Optional.of(new GitLabProject(1, path, path, branch, null)));
    }

    @Test
    void 카탈로그에_적힌_값이_있으면_묻지_않는다() {
        assertThat(branches.of(repo("acme/shop", "main"))).contains("main");
        verifyNoInteractions(gitlab);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "  "})
    void 비어_있으면_GitLab에_묻고_1시간_기억한다(String blank) {
        gitlabSays("acme/shop", "develop");
        assertThat(branches.of(repo("acme/shop", blank))).contains("develop");
        now = now.plus(Duration.ofMinutes(59));
        assertThat(branches.of(repo("acme/shop", blank))).contains("develop");
        verify(gitlab, times(1)).findByPath("acme/shop");

        gitlabSays("acme/shop", "main");
        now = now.plus(Duration.ofMinutes(1));
        assertThat(branches.of(repo("acme/shop", blank))).contains("main");
    }

    @Test
    void 묻지_못하면_모르는_것이고_1분_뒤에_다시_묻는다() {
        when(gitlab.findByPath("acme/shop")).thenThrow(new TaskException(HttpStatus.BAD_GATEWAY, "GitLab 응답 없음"));
        assertThat(branches.of(repo("acme/shop", null))).isEmpty();
        now = now.plus(Duration.ofSeconds(59));
        assertThat(branches.of(repo("acme/shop", null))).isEmpty();
        verify(gitlab, times(1)).findByPath("acme/shop");

        org.mockito.Mockito.reset(gitlab);
        gitlabSays("acme/shop", "main");
        now = now.plus(Duration.ofSeconds(1));
        assertThat(branches.of(repo("acme/shop", null))).contains("main");
    }

    @Test
    void 프로젝트가_없거나_기본_브랜치가_없으면_모르는_것이다() {
        when(gitlab.findByPath("acme/none")).thenReturn(Optional.empty());
        gitlabSays("acme/empty", null);
        assertThat(branches.of(repo("acme/none", null))).isEmpty();
        assertThat(branches.of(repo("acme/empty", null))).isEmpty();
    }

    @Test
    void 레포마다_따로_기억한다() {
        gitlabSays("acme/a", "main");
        gitlabSays("acme/b", "develop");
        assertThat(branches.of(repo("acme/a", null))).contains("main");
        assertThat(branches.of(repo("acme/b", null))).contains("develop");
    }
}
