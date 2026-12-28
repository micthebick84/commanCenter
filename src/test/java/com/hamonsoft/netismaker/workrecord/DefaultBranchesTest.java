package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.RepoCatalogEntry;
import com.hamonsoft.netismaker.service.GitLabProjectClient;
import com.hamonsoft.netismaker.service.GitLabProjectClient.GitLabProject;
import com.hamonsoft.netismaker.service.TaskException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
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
        doReturn(Optional.of(new GitLabProject(1, path, path, branch, null))).when(gitlab).findByPath(path);
    }

    private void gitlabHasNo(String path) {
        doReturn(Optional.empty()).when(gitlab).findByPath(path);
    }

    private void gitlabIsDown(String path) {
        doThrow(new TaskException(HttpStatus.BAD_GATEWAY, "GitLab 응답 없음")).when(gitlab).findByPath(path);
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
    void 묻지_못했고_앞서_들은_답도_없으면_예외이고_1분_뒤에_다시_묻는다() {
        gitlabIsDown("acme/shop");
        assertThatThrownBy(() -> branches.of(repo("acme/shop", null))).isInstanceOf(DefaultBranches.Unanswered.class);
        now = now.plus(Duration.ofSeconds(59));
        assertThatThrownBy(() -> branches.of(repo("acme/shop", null))).isInstanceOf(DefaultBranches.Unanswered.class);
        verify(gitlab, times(1)).findByPath("acme/shop");

        gitlabSays("acme/shop", "main");
        now = now.plus(Duration.ofSeconds(1));
        assertThat(branches.of(repo("acme/shop", null))).contains("main");
    }

    @Test
    void 알던_브랜치는_다시_묻지_못해도_계속_쓰고_1분마다_다시_묻는다() {
        gitlabSays("acme/shop", "main");
        assertThat(branches.of(repo("acme/shop", null))).contains("main");

        gitlabIsDown("acme/shop");
        now = now.plus(Duration.ofHours(1));
        for (int asked = 2; asked <= 3; asked++) {
            assertThat(branches.of(repo("acme/shop", null))).contains("main");
            now = now.plus(Duration.ofSeconds(59));
            assertThat(branches.of(repo("acme/shop", null))).contains("main");
            verify(gitlab, times(asked)).findByPath("acme/shop");
            now = now.plus(Duration.ofSeconds(1));
        }

        gitlabSays("acme/shop", "develop");
        assertThat(branches.of(repo("acme/shop", null))).contains("develop");
    }

    @Test
    void 없다고_들은_레포는_다시_묻지_못해도_없는_것이다() {
        gitlabHasNo("acme/none");
        assertThat(branches.of(repo("acme/none", null))).isEmpty();

        gitlabIsDown("acme/none");
        now = now.plus(Duration.ofMinutes(1));
        assertThat(branches.of(repo("acme/none", null))).isEmpty();
        verify(gitlab, times(2)).findByPath("acme/none");
    }

    @Test
    void 없다는_답은_빈_값이고_물을_때마다_카탈로그_id로_한_줄_경고한다(CapturedOutput output) {
        RepoCatalogEntry gone = withId(31, repo("acme/none", null));
        RepoCatalogEntry neverPushed = withId(32, repo("acme/empty", null));
        gitlabHasNo("acme/none");
        gitlabSays("acme/empty", null);
        for (RepoCatalogEntry e : List.of(gone, neverPushed)) {
            assertThat(branches.of(e)).isEmpty();
            assertThat(branches.of(e)).isEmpty();
        }
        assertThat(warnings(output)).hasSize(2).noneMatch(line -> line.contains("acme"));
        assertThat(warnings(output).get(0)).contains("카탈로그 31");
        assertThat(warnings(output).get(1)).contains("카탈로그 32");

        now = now.plus(Duration.ofMinutes(1));
        assertThat(branches.of(gone)).isEmpty();
        assertThat(warnings(output)).hasSize(3);
    }

    private static RepoCatalogEntry withId(long id, RepoCatalogEntry e) {
        ReflectionTestUtils.setField(e, "id", id);
        return e;
    }

    private static List<String> warnings(CapturedOutput output) {
        return output.getOut().lines().filter(line -> line.contains("WARN") && line.contains("DefaultBranches")).toList();
    }

    @Test
    void 레포마다_따로_기억한다() {
        gitlabSays("acme/a", "main");
        gitlabSays("acme/b", "develop");
        assertThat(branches.of(repo("acme/a", null))).contains("main");
        assertThat(branches.of(repo("acme/b", null))).contains("develop");
    }
}
