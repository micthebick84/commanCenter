package com.hamonsoft.netismaker.service;

import com.hamonsoft.netismaker.config.DeployToolProperties;
import com.hamonsoft.netismaker.dto.DeployTaskListResponse;
import com.hamonsoft.netismaker.dto.DeployTaskView;
import com.hamonsoft.netismaker.dto.InterviewClaimResponse.DeployTargetRef;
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

    // ── 선택 검증·칩 ──────────────────────────────────────────────────────────────

    private void rows(Task... tasks) {
        when(repo.findAllById(any())).thenReturn(List.of(tasks));
    }

    private static void assertBad(Runnable r, String message) {
        assertThatThrownBy(r::run).isInstanceOfSatisfying(TaskException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(e.getMessage()).isEqualTo(message);
        });
    }

    @Test
    void 선택_검증_통과는_중복을_없애고_순서를_지킨다() {
        rows(task(12, TaskStatus.DEPLOYED), task(15, TaskStatus.DEPLOY_FAILED));
        assertThat(service(true, true).validateSelection(7L, "owner", false, List.of(15L, 12L, 15L)))
                .containsExactly(15L, 12L);
    }

    @Test
    void 선택_검증_null은_빈_목록() {
        assertThat(service(true, true).validateSelection(7L, "owner", false, null)).isEmpty();
        assertThat(service(false, true).validateSelection(7L, "owner", false, List.of())).isEmpty();
    }

    @Test
    void 선택_검증_실패_문구() {
        QuestionDeployTaskService s = service(true, true);
        // 없는 작업
        rows();
        assertBad(() -> s.validateSelection(7L, "owner", false, List.of(12L)), "이 질문에 붙일 수 없는 작업입니다: #12");
        // 다른 레포
        Task other = task(12, TaskStatus.DEPLOYED);
        other.setRepoCatalogId(8L);
        rows(other);
        assertBad(() -> s.validateSelection(7L, "owner", false, List.of(12L)), "이 질문에 붙일 수 없는 작업입니다: #12");
        // 남의 작업(일반 사용자)
        rows(task(12, TaskStatus.DEPLOYED));
        assertBad(() -> s.validateSelection(7L, "someone", false, List.of(12L)), "이 질문에 붙일 수 없는 작업입니다: #12");
        // 지워진 작업
        Task gone = task(12, TaskStatus.DEPLOYED);
        ReflectionTestUtils.setField(gone, "deletedAt", OffsetDateTime.now());
        rows(gone);
        assertBad(() -> s.validateSelection(7L, "owner", false, List.of(12L)), "이 질문에 붙일 수 없는 작업입니다: #12");
        // 상태가 안 맞음
        rows(task(12, TaskStatus.IMPLEMENTING));
        assertBad(() -> s.validateSelection(7L, "owner", false, List.of(12L)), "배포된 작업만 붙일 수 있습니다: #12 (구현중)");
    }

    @Test
    void 선택_검증_관리자는_남의_작업도_붙인다() {
        rows(task(12, TaskStatus.DEPLOYED));
        assertThat(service(true, true).validateSelection(7L, "boss", true, List.of(12L))).containsExactly(12L);
    }

    @Test
    void 선택_검증_세_개는_400() {
        assertBad(() -> service(true, true).validateSelection(7L, "owner", false, List.of(1L, 2L, 3L)),
                "배포 작업은 최대 2개까지 선택할 수 있습니다");
    }

    @Test
    void 기능이_꺼졌으면_ids가_있을_때만_400() {
        for (QuestionDeployTaskService s : List.of(service(false, true), service(true, false))) {
            assertBad(() -> s.validateSelection(7L, "owner", false, List.of(12L)), "배포 작업 도구를 쓸 수 없습니다");
            assertThat(s.validateSelection(7L, "owner", false, null)).isEmpty();
        }
        verifyNoInteractions(repo);
    }

    @Test
    void 칩은_선택_순서대로_지워진_작업은_삭제된_작업으로() {
        InterviewSession s = InterviewSession.createQuestion("a/b", "main", "t", "q", "owner", List.of(), "claude-opus-5", "high");
        s.setRepoCatalogId(7L);
        s.setDeployTaskIds(new ArrayList<>(List.of(15L, 12L, 99L, 20L)));
        when(interviews.requireKind(5L, InterviewKind.QUESTION)).thenReturn(s);
        Task gone = task(20, TaskStatus.DEPLOYED);
        ReflectionTestUtils.setField(gone, "deletedAt", OffsetDateTime.now());
        Task late = task(15, TaskStatus.PR_CREATED);   // 지금은 판정을 못 넘는 상태
        rows(task(12, TaskStatus.DEPLOYED), late, gone);

        List<DeployTaskView> chips = service(true, true).chipsFor(5L);

        assertThat(chips).extracting(DeployTaskView::id).containsExactly(15L, 12L, 99L, 20L);
        assertThat(chips).extracting(DeployTaskView::usable).containsExactly(false, true, false, false);
        assertThat(chips.get(1).title()).isEqualTo("작업 12");
        assertThat(chips.get(1).statusLabel()).isEqualTo("배포완료");
        assertThat(chips.get(2).title()).isEqualTo("(삭제된 작업)");
        assertThat(chips.get(2).status()).isNull();
        assertThat(chips.get(2).statusLabel()).isNull();
        assertThat(chips.get(2).deployedAt()).isNull();
        assertThat(chips.get(3).title()).isEqualTo("(삭제된 작업)");
    }

    @Test
    void 칩은_선택이_없으면_저장소를_부르지_않는다() {
        InterviewSession s = InterviewSession.createQuestion("a/b", "main", "t", "q", "owner", List.of(), "claude-opus-5", "high");
        when(interviews.requireKind(5L, InterviewKind.QUESTION)).thenReturn(s);
        assertThat(service(true, true).chipsFor(5L)).isEmpty();
        verifyNoInteractions(repo);
    }

    private InterviewSession questionWith(List<Long> ids) {
        InterviewSession s = InterviewSession.createQuestion("a/b", "main", "t", "q", "owner", List.of(), "claude-opus-5", "high");
        s.setRepoCatalogId(7L);
        s.setDeployTaskIds(new ArrayList<>(ids));
        when(interviews.requireKind(5L, InterviewKind.QUESTION)).thenReturn(s);
        return s;
    }

    @Test
    void 쓸_수_있는_작업만_싣고_나머지는_알림() {
        InterviewSession s = questionWith(List.of(12L, 15L));
        Task t12 = task(12, TaskStatus.DEPLOYED);
        t12.setHeadBranch("feat/x");
        t12.setHeadSha("abc123");
        Task gone = task(15, TaskStatus.DEPLOYED);
        ReflectionTestUtils.setField(gone, "deletedAt", OffsetDateTime.now());
        rows(t12, gone);

        QuestionDeployTaskService.ClaimTargets r = service(true, true).claimTargets(5L);

        assertThat(r.targets()).containsExactly(
                new DeployTargetRef("deploy-12", 12L, "#12 작업 12", "배포완료", "feat/x", "abc123"));
        assertThat(r.notices()).containsExactly("배포 작업 #15는 지금 볼 수 없어 뺐습니다");
        assertThat(s.getDeployTaskIds()).containsExactly(12L, 15L);
    }

    @Test
    void 기능이_꺼졌으면_대상_없이_알림만() {
        questionWith(List.of(12L));
        QuestionDeployTaskService.ClaimTargets r = service(false, true).claimTargets(5L);
        assertThat(r.targets()).isEmpty();
        assertThat(r.notices()).containsExactly("배포 작업 도구가 꺼져 있어 배포 작업 없이 답합니다");
        verifyNoInteractions(repo);
    }

    // ── 호출마다 다시 확인(usableTask) ─────────────────────────────────────────────

    private static InterviewSession sessionWith(List<?> ids, String requester, boolean ownerIsAdmin) {
        InterviewSession s = InterviewSession.createQuestion("a/b", "main", "t", "q", requester, List.of(), "claude-opus-5", "high");
        s.setRepoCatalogId(7L);
        s.setOwnerIsAdmin(ownerIsAdmin);
        ReflectionTestUtils.setField(s, "deployTaskIds", new ArrayList<>(ids)); // JSONB는 Integer로 읽힐 수 있다
        return s;
    }

    @Test
    void usableTask는_세션이_고른_작업이고_지금도_판정을_넘을_때만() {
        QuestionDeployTaskService svc = service(true, true);
        Task t = task(12, TaskStatus.DEPLOYED);
        when(repo.findById(12L)).thenReturn(Optional.of(t));

        assertThat(svc.usableTask(sessionWith(List.of(12L), "owner", false), 12L)).containsSame(t);
        assertThat(svc.usableTask(sessionWith(List.of(12), "owner", false), 12L)).containsSame(t);
        assertThat(svc.usableTask(sessionWith(List.of(12L), "boss", true), 12L)).containsSame(t);
        assertThat(svc.usableTask(sessionWith(List.of(12L), "someone", false), 12L)).isEmpty();

        t.setStatus(TaskStatus.DEPLOYING);
        assertThat(svc.usableTask(sessionWith(List.of(12L), "owner", false), 12L)).isEmpty();
        t.setStatus(TaskStatus.DEPLOYED);
        t.setRepoCatalogId(8L);
        assertThat(svc.usableTask(sessionWith(List.of(12L), "owner", false), 12L)).isEmpty();
        t.setRepoCatalogId(7L);
        t.setDeletedAt(OffsetDateTime.now());
        assertThat(svc.usableTask(sessionWith(List.of(12L), "owner", false), 12L)).isEmpty();
    }

    @Test
    void usableTask는_세션이_고르지_않은_작업이면_저장소를_보지_않는다() {
        assertThat(service(true, true).usableTask(sessionWith(List.of(15L), "owner", false), 12L)).isEmpty();
        when(repo.findById(12L)).thenReturn(Optional.empty());
        assertThat(service(true, true).usableTask(sessionWith(List.of(12L), "owner", false), 12L)).isEmpty();
        verify(repo).findById(12L);
    }

    @Test
    void 기능이_꺼졌어도_고른_작업이_없으면_알림도_없다() {
        questionWith(List.of());
        QuestionDeployTaskService.ClaimTargets r = service(false, true).claimTargets(5L);
        assertThat(r.targets()).isEmpty();
        assertThat(r.notices()).isEmpty();
    }
}
