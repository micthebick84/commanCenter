package com.hamonsoft.netismaker.service;

import com.hamonsoft.netismaker.config.DeployToolProperties;
import com.hamonsoft.netismaker.dto.DeployTaskListResponse;
import com.hamonsoft.netismaker.entity.InterviewKind;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.repository.TaskRepository;
import com.hamonsoft.netismaker.service.applog.AppLogAvailability;
import com.hamonsoft.netismaker.service.deploytool.DeployTargetPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class QuestionDeployTaskServiceTest {

    private final TaskRepository repo = mock(TaskRepository.class);
    private final InterviewService interviews = mock(InterviewService.class);

    private QuestionDeployTaskService service(boolean enabled, boolean docker) {
        AppLogAvailability al = mock(AppLogAvailability.class);
        when(al.docker()).thenReturn(docker ? Optional.of(Path.of("docker")) : Optional.empty());
        return new QuestionDeployTaskService(new DeployToolProperties(enabled, "localhost", 4), al, repo, interviews);
    }

    private static Task task(long id, TaskStatus status) {
        Task t = Task.create("owner/repo", "main", "작업 " + id, "설명", "owner", 3, List.of(), null, null);
        ReflectionTestUtils.setField(t, "id", id);
        t.setStatus(status);
        t.setRepoCatalogId(7L);
        t.setDeployedAt(OffsetDateTime.now().minusMinutes(id));
        return t;
    }

    @Test
    void 목록은_판정을_통과한_것만_20개까지() {
        List<Task> rows = new ArrayList<>();
        for (long i = 1; i <= 25; i++) {
            rows.add(task(i, (i == 1 || i == 2) ? TaskStatus.PR_CREATED : TaskStatus.DEPLOYED));
        }
        when(repo.findDeployTargets(eq(7L), eq("owner"), eq(false), any())).thenReturn(rows);

        DeployTaskListResponse r = service(true, true).list(7L, "owner", false);

        assertThat(r.enabled()).isTrue();
        assertThat(r.items()).hasSize(20).allMatch(v -> v.usable());
        assertThat(r.items()).extracting(v -> v.id()).doesNotContain(1L, 2L);
        assertThat(r.items().get(0).statusLabel()).isEqualTo("배포완료");
        verify(repo).findDeployTargets(7L, "owner", false, DeployTargetPolicy.CANDIDATE_STATUSES);
    }

    @Test
    void 스위치가_꺼졌거나_docker가_없으면_목록은_꺼짐() {
        for (QuestionDeployTaskService s : List.of(service(false, true), service(true, false))) {
            DeployTaskListResponse r = s.list(7L, "owner", false);
            assertThat(r.enabled()).isFalse();
            assertThat(r.items()).isEmpty();
        }
        verifyNoInteractions(repo);
    }

    @Test
    void 세션_목록은_세션_요청자와_박제한_관리자_여부_기준() {
        InterviewSession s = InterviewSession.createQuestion("a/b", "main", "t", "q", "owner", List.of(), "claude-opus-5", "high");
        s.setRepoCatalogId(7L);
        s.setOwnerIsAdmin(false);
        when(interviews.getForView(5L, "adminUser", true)).thenReturn(s);
        when(repo.findDeployTargets(eq(7L), eq("owner"), eq(false), any())).thenReturn(List.of(task(3, TaskStatus.DEPLOYED)));

        DeployTaskListResponse r = service(true, true).listForSession(5L, "adminUser", true);

        assertThat(r.items()).hasSize(1);
        verify(interviews).requireKind(5L, InterviewKind.QUESTION);
        verify(repo).findDeployTargets(7L, "owner", false, DeployTargetPolicy.CANDIDATE_STATUSES);
    }

    @Test
    void 세션_목록은_볼_권한이_없으면_403() {
        when(interviews.getForView(5L, "other", false)).thenThrow(TaskException.forbidden());
        assertThatThrownBy(() -> service(true, true).listForSession(5L, "other", false))
                .isInstanceOfSatisfying(TaskException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
        verify(repo, never()).findDeployTargets(anyLong(), any(), anyBoolean(), any());
    }

    @Test
    void 레포가_없는_세션은_켜짐_빈_목록() {
        InterviewSession s = InterviewSession.createQuestion("a/b", "main", "t", "q", "owner", List.of(), "claude-opus-5", "high");
        when(interviews.getForView(5L, "owner", false)).thenReturn(s);
        DeployTaskListResponse r = service(true, true).listForSession(5L, "owner", false);
        assertThat(r.enabled()).isTrue();
        assertThat(r.items()).isEmpty();
        verifyNoInteractions(repo);
    }
}
