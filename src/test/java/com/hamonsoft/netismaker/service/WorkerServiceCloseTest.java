package com.hamonsoft.netismaker.service;

import com.hamonsoft.netismaker.dto.CloseProgressRequest;
import com.hamonsoft.netismaker.dto.WorkerResultRequest;
import com.hamonsoft.netismaker.dto.WorkerTaskResponse;
import com.hamonsoft.netismaker.entity.CloseStep;
import com.hamonsoft.netismaker.entity.RepoCatalogEntry;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.entity.TaskStatusHistory;
import com.hamonsoft.netismaker.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Limit;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkerServiceCloseTest {

    private TaskRepository taskRepo;
    private TaskStatusHistoryRepository historyRepo;
    private TaskStageUsageRepository stageUsageRepo;
    private RepoCatalogRepository catalogRepo;
    private WorkerService service;

    private Task task(TaskStatus status) {
        Task t = Task.create("owner/repo", "main", "T", "desc", "user1", 3, List.of(), "claude-opus-5-5", "high");
        ReflectionTestUtils.setField(t, "id", 7L);
        t.setStatus(status);
        t.setPrNumber(5);
        t.setPrUrl("https://github.com/owner/repo/pull/5");
        t.setHeadBranch("netismaker/task-7");
        t.setHeadSha("abcdef1234567890abcdef1234567890abcdef12");
        t.setDeployUrl("http://10.1.1.75:19001");
        t.setDeployedAt(java.time.OffsetDateTime.now().minusDays(1));
        return t;
    }

    @BeforeEach
    void setUp() {
        taskRepo = mock(TaskRepository.class);
        historyRepo = mock(TaskStatusHistoryRepository.class);
        stageUsageRepo = mock(TaskStageUsageRepository.class);
        catalogRepo = mock(RepoCatalogRepository.class);
        service = new WorkerService(taskRepo, mock(TaskAnalysisRepository.class), mock(TaskDesignRepository.class),
                catalogRepo, historyRepo, stageUsageRepo, mock(WorkerHeartbeatRepository.class),
                mock(DeployLogStreamService.class), mock(InterviewSessionRepository.class),
                mock(InterviewPlanRepository.class));
        when(historyRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(historyRepo.findByTaskIdOrderByAtDescIdDesc(anyLong(), any(Limit.class))).thenReturn(List.of(
                TaskStatusHistory.log(7L, TaskStatus.CLOSE_REVIEW, TaskStatus.CLOSE_PENDING, "user", "admin", "승인"),
                TaskStatusHistory.log(7L, TaskStatus.DEPLOYED, TaskStatus.CLOSE_REVIEW, "user", "user1", "요청")));
        when(stageUsageRepo.findByTaskIdOrderByStageAsc(7L)).thenReturn(List.of());
    }

    @Test
    void 종료대기를_claim하면_종료중_kind_CLOSE와_재료를_준다() {
        Task t = task(TaskStatus.CLOSE_PENDING);
        t.setCloseProgress("MERGED");
        t.setMergeCommitSha("feedface");
        when(taskRepo.findClaimableForUpdateSkipLocked(any())).thenReturn(List.of(t));

        WorkerTaskResponse r = service.claimNextTask("w1").orElseThrow();

        assertThat(t.getStatus()).isEqualTo(TaskStatus.CLOSING);
        assertThat(r.kind()).isEqualTo(WorkerTaskResponse.Kind.CLOSE);
        assertThat(r.prNumber()).isEqualTo(5);
        assertThat(r.headSha()).isEqualTo(t.getHeadSha());
        assertThat(r.closeProgress()).isEqualTo("MERGED");
        assertThat(r.closeContext().mergeCommitSha()).isEqualTo("feedface");
        assertThat(r.closeContext().deployUrl()).isEqualTo("http://10.1.1.75:19001");
        // 이력은 시간순(오래된 것 먼저)
        assertThat(r.closeContext().history()).extracting(com.hamonsoft.netismaker.dto.CloseContext.HistoryLine::to).containsExactly("종료승인대기", "종료대기");
    }

    private RepoCatalogEntry catalog(String noteFolder) {
        RepoCatalogEntry e = RepoCatalogEntry.create("동부병원 대시보드", "https://gitlab.hamon.vip/a/b.git", "gitlab",
                null, null, "동부병원 대시보드 레포", "admin");
        ReflectionTestUtils.setField(e, "id", 9L);
        e.setNoteFolder(noteFolder);
        return e;
    }

    @Test
    void 종료_claim_응답은_브랜치_유지_작업이면_closeKeepBranch_true_일반은_false() {
        Task keep = task(TaskStatus.CLOSE_PENDING);
        keep.setCloseKeepBranch(true);
        when(taskRepo.findClaimableForUpdateSkipLocked(any())).thenReturn(List.of(keep));
        assertThat(service.claimNextTask("w1").orElseThrow().closeKeepBranch()).isTrue();

        Task plain = task(TaskStatus.CLOSE_PENDING);
        when(taskRepo.findClaimableForUpdateSkipLocked(any())).thenReturn(List.of(plain));
        assertThat(service.claimNextTask("w2").orElseThrow().closeKeepBranch()).isFalse();
    }

    @Test
    void 종료_claim에_노트_폴더_재료를_싣는다() {
        Task t = task(TaskStatus.CLOSE_PENDING);
        t.setRepoAlias("동부병원 대시보드");
        t.setRepoCatalogId(9L);
        when(catalogRepo.findById(9L)).thenReturn(Optional.of(catalog("HamonSoft/동부병원")));
        when(taskRepo.findClaimableForUpdateSkipLocked(any())).thenReturn(List.of(t));

        WorkerTaskResponse r = service.claimNextTask("w1").orElseThrow();

        assertThat(r.closeContext().repoAlias()).isEqualTo("동부병원 대시보드");
        assertThat(r.closeContext().repoDescription()).isEqualTo("동부병원 대시보드 레포");
        assertThat(r.closeContext().noteFolder()).isEqualTo("HamonSoft/동부병원");
    }

    @Test
    void 카탈로그_id가_비어도_git_url로_찾아_싣는다() {
        Task t = task(TaskStatus.CLOSE_PENDING);
        t.setRepoAlias("동부병원 대시보드");
        t.setGitUrl("https://gitlab.hamon.vip/a/b.git");
        when(catalogRepo.findByGitUrl("https://gitlab.hamon.vip/a/b.git")).thenReturn(Optional.of(catalog("HamonSoft/동부병원")));
        when(taskRepo.findClaimableForUpdateSkipLocked(any())).thenReturn(List.of(t));

        WorkerTaskResponse r = service.claimNextTask("w1").orElseThrow();

        assertThat(r.closeContext().noteFolder()).isEqualTo("HamonSoft/동부병원");
    }

    private Task closingWithCatalog() {
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        t.setRepoCatalogId(9L);
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));
        when(catalogRepo.findById(9L)).thenReturn(Optional.of(catalog(null)));
        return t;
    }

    @Test
    void 노트_보고의_폴더를_카탈로그가_비었을_때만_기록한다() {
        closingWithCatalog();
        service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.NOTE_WRITTEN, null,
                "HamonSoft/라이나생명 대시보드 v6.8/a.md", "HamonSoft/라이나생명 대시보드 v6.8"));
        verify(catalogRepo).recordNoteFolderIfEmpty(9L, "HamonSoft/라이나생명 대시보드 v6.8");
    }

    @Test
    void 노트_보고에_폴더가_없으면_기록하지_않는다() {
        closingWithCatalog();
        service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.NOTE_WRITTEN, null, "HamonSoft/x/a.md", null));
        verify(catalogRepo, never()).recordNoteFolderIfEmpty(anyLong(), anyString());
    }

    @Test
    void 잘못된_폴더는_기록만_건너뛰고_단계는_누적한다() {
        Task t = closingWithCatalog();
        service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.NOTE_WRITTEN, null, "a.md", "../x"));
        verify(catalogRepo, never()).recordNoteFolderIfEmpty(anyLong(), anyString());
        assertThat(t.getCloseProgress()).isEqualTo("NOTE_WRITTEN");
    }

    // ---- 작업마다 정함(공용 레포) — 스펙 2026-12-09 close-note-folder-per-task

    @Test
    void 작업마다_정함이면_claim_재료에_플래그를_싣고_카탈로그_폴더는_대체값으로_그대로_싣는다() {
        Task t = task(TaskStatus.CLOSE_PENDING);
        t.setRepoCatalogId(9L);
        RepoCatalogEntry cat = catalog("HamonSoft/라이나생명");
        cat.setNoteFolderPerTask(true);
        when(catalogRepo.findById(9L)).thenReturn(Optional.of(cat));
        when(taskRepo.findClaimableForUpdateSkipLocked(any())).thenReturn(List.of(t));

        WorkerTaskResponse r = service.claimNextTask("w1").orElseThrow();

        assertThat(r.closeContext().noteFolderPerTask()).isTrue();
        assertThat(r.closeContext().noteFolder()).isEqualTo("HamonSoft/라이나생명");
    }

    @Test
    void 작업마다_정함이_아니면_플래그가_거짓이다() {
        Task t = task(TaskStatus.CLOSE_PENDING);
        t.setRepoCatalogId(9L);
        when(catalogRepo.findById(9L)).thenReturn(Optional.of(catalog("HamonSoft/동부병원")));
        when(taskRepo.findClaimableForUpdateSkipLocked(any())).thenReturn(List.of(t));

        assertThat(service.claimNextTask("w1").orElseThrow().closeContext().noteFolderPerTask()).isFalse();
    }

    private String lastHistoryNote() {
        ArgumentCaptor<TaskStatusHistory> cap = ArgumentCaptor.forClass(TaskStatusHistory.class);
        verify(historyRepo, atLeastOnce()).save(cap.capture());
        return cap.getAllValues().get(cap.getAllValues().size() - 1).getReason();
    }

    @Test
    void 작업마다_정함_노트_보고는_고른_폴더를_이력에_남기고_카탈로그에는_기록하지_않는다() {
        Task t = closingWithCatalog();
        RepoCatalogEntry cat = catalog(null);
        cat.setNoteFolderPerTask(true);
        when(catalogRepo.findById(9L)).thenReturn(Optional.of(cat));

        service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.NOTE_WRITTEN, null,
                "HamonSoft/제주도청 공공와이파이/작업62.md", null));

        verify(catalogRepo, never()).recordNoteFolderIfEmpty(anyLong(), anyString());
        assertThat(lastHistoryNote()).isEqualTo("노트 폴더(작업별 선택): HamonSoft/제주도청 공공와이파이");
        assertThat(t.getCloseProgress()).isEqualTo("NOTE_WRITTEN");
    }

    @Test
    void 작업마다_정함_레포는_이전_워커가_보낸_noteFolder도_카탈로그에_기록하지_않는다() {
        closingWithCatalog();
        RepoCatalogEntry cat = catalog(null);
        cat.setNoteFolderPerTask(true);
        when(catalogRepo.findById(9L)).thenReturn(Optional.of(cat));

        service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.NOTE_WRITTEN, null,
                "HamonSoft/제주도청 공공와이파이/작업62.md", "HamonSoft/제주도청 공공와이파이"));

        verify(catalogRepo, never()).recordNoteFolderIfEmpty(anyLong(), anyString());
    }

    @Test
    void 작업마다_정함이_아니면_노트_보고가_폴더_이력을_남기지_않는다() {
        closingWithCatalog();
        service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.NOTE_WRITTEN, null,
                "HamonSoft/x/a.md", null));
        ArgumentCaptor<TaskStatusHistory> cap = ArgumentCaptor.forClass(TaskStatusHistory.class);
        verify(historyRepo, atLeast(0)).save(cap.capture());
        assertThat(cap.getAllValues()).extracting(TaskStatusHistory::getReason)
                .noneMatch(r -> r != null && r.startsWith("노트 폴더(작업별 선택)"));
    }

    @Test
    void 노트_경로가_비었으면_작업별_폴더_이력도_남기지_않는다() {
        closingWithCatalog();
        RepoCatalogEntry cat = catalog(null);
        cat.setNoteFolderPerTask(true);
        when(catalogRepo.findById(9L)).thenReturn(Optional.of(cat));

        service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.NOTE_WRITTEN, null, null, null));

        ArgumentCaptor<TaskStatusHistory> cap = ArgumentCaptor.forClass(TaskStatusHistory.class);
        verify(historyRepo, atLeast(0)).save(cap.capture());
        assertThat(cap.getAllValues()).extracting(TaskStatusHistory::getReason)
                .noneMatch(r -> r != null && r.startsWith("노트 폴더(작업별 선택)"));
    }

    @Test
    void 카탈로그가_없으면_기록하지_않는다() {
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));
        service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.NOTE_WRITTEN, null, "HamonSoft/x/a.md", "HamonSoft/x"));
        verify(catalogRepo, never()).recordNoteFolderIfEmpty(anyLong(), anyString());
    }

    @Test
    void 진행_보고는_단계를_누적하고_단계별_값을_저장한다() {
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));

        service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.MERGED, "cafe1234", null));
        service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.UNDEPLOYED, null, null));
        service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.NOTE_WRITTEN, null, "HamonSoft/netisMaker/a.md"));
        service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.MERGED, null, null)); // 중복·null 무해

        assertThat(t.getCloseProgress()).isEqualTo("MERGED,UNDEPLOYED,NOTE_WRITTEN");
        assertThat(t.getMergeCommitSha()).isEqualTo("cafe1234");
        assertThat(t.getDeployUrl()).isNull();
        assertThat(t.getDeployedAt()).isNull(); // 배포 중지 복귀(PR_CREATED)와 같은 규칙
        assertThat(t.getCloseNotePath()).isEqualTo("HamonSoft/netisMaker/a.md");
    }

    private Task dependent(long id, String repo, String gitUrl) {
        Task d = Task.create(repo, "netismaker/task-7", "후속", "desc", "user1", 3, List.of(), "claude-opus-5-5", "high");
        ReflectionTestUtils.setField(d, "id", id);
        d.setGitUrl(gitUrl);
        d.setStatus(TaskStatus.DEPLOYED);
        return d;
    }

    @Test
    void 브랜치_삭제_보고는_그_브랜치를_기준으로_쓰던_작업을_기준_브랜치로_옮긴다() {
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        t.setCloseProgress("MERGED,UNDEPLOYED,NOTE_WRITTEN");
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));
        Task same = dependent(25L, "owner/repo", null);
        Task otherHost = dependent(26L, "owner/repo", "https://gitlab.hamon.vip/owner/repo.git");
        when(taskRepo.findActiveByBaseBranch("owner/repo", "netismaker/task-7", 7L)).thenReturn(List.of(same, otherHost));

        service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.BRANCH_DELETED, null, null));
        service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.BRANCH_DELETED, null, null)); // 중복 무해

        assertThat(same.getGithubBranch()).isEqualTo("main");
        assertThat(otherHost.getGithubBranch()).isEqualTo("netismaker/task-7");
        verify(taskRepo, times(1)).findActiveByBaseBranch(any(), any(), any());
        ArgumentCaptor<TaskStatusHistory> h = ArgumentCaptor.forClass(TaskStatusHistory.class);
        verify(historyRepo).save(h.capture());
        assertThat(h.getValue().getTaskId()).isEqualTo(25L);
        assertThat(h.getValue().getReason()).isEqualTo("기준 브랜치 변경: netismaker/task-7 → main (작업 #7 종료로 병합·삭제)");
        assertThat(t.getCloseProgress()).endsWith("BRANCH_DELETED");
    }

    @Test
    void progress_브랜치유지_MERGED_409() {
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        t.setCloseKeepBranch(true);
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));
        assertThatThrownBy(() -> service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.MERGED, "abc", null)))
                .isInstanceOfSatisfying(TaskException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(t.getCloseProgress()).isNull();
    }

    @Test
    void progress_브랜치유지_BRANCH_DELETED_409() {
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        t.setCloseKeepBranch(true);
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));
        assertThatThrownBy(() -> service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.BRANCH_DELETED, null, null)))
                .isInstanceOfSatisfying(TaskException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT));
        verify(taskRepo, never()).findActiveByBaseBranch(any(), any(), any());
    }

    @Test
    void closed_브랜치유지_병합없이_완료() {
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        t.setCloseKeepBranch(true);
        t.setCloseProgress("UNDEPLOYED,NOTE_WRITTEN");
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));
        service.recordResult(7L, WorkerResultRequest.closed("w1", null));
        assertThat(t.getStatus()).isEqualTo(TaskStatus.CLOSED);
    }

    @Test
    void 진행_보고는_종료중이_아니거나_다른_워커면_409() {
        Task t = task(TaskStatus.CLOSE_PENDING);
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));
        assertThatThrownBy(() -> service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.MERGED, null, null)))
                .isInstanceOf(TaskException.class);
        t.setStatus(TaskStatus.CLOSING);
        t.setWorkerId("w2");
        assertThatThrownBy(() -> service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.MERGED, null, null)))
                .isInstanceOf(TaskException.class);
    }

    @Test
    void 브랜치유지_작업종료_이력_사유에_병합_안_함이_붙는다() {
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        t.setCloseKeepBranch(true);
        t.setCloseProgress("UNDEPLOYED,NOTE_WRITTEN");
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));
        service.recordResult(7L, WorkerResultRequest.closed("w1", null));
        assertThat(t.getStatus()).isEqualTo(TaskStatus.CLOSED);
        var captor = org.mockito.ArgumentCaptor.forClass(TaskStatusHistory.class);
        verify(historyRepo).save(captor.capture());
        assertThat(captor.getValue().getReason()).isEqualTo("작업 종료 (병합 안 함·브랜치 유지)");
    }

    @Test
    void 작업종료_보고는_4단계가_다_끝났을때만_받는다() {
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        t.setCloseProgress("MERGED,UNDEPLOYED,NOTE_WRITTEN");
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));
        assertThatThrownBy(() -> service.recordResult(7L, WorkerResultRequest.closed("w1", null)))
                .isInstanceOf(TaskException.class);

        t.setCloseProgress("MERGED,UNDEPLOYED,NOTE_WRITTEN,BRANCH_DELETED");
        var usage = new WorkerResultRequest.UsageReport(new BigDecimal("0.12"), 100L, 50L, 0L, 0L);
        t.setMergeCommitSha("cafe1234567890");
        assertThat(t.getClosedAt()).isNull(); // 거절된 보고는 종료일을 남기지 않는다
        service.recordResult(7L, WorkerResultRequest.closed("w1", usage));
        assertThat(t.getStatus()).isEqualTo(TaskStatus.CLOSED);
        assertThat(t.getClosedAt()).isCloseTo(OffsetDateTime.now(), within(1, ChronoUnit.MINUTES));
        var captor = org.mockito.ArgumentCaptor.forClass(TaskStatusHistory.class);
        verify(historyRepo).save(captor.capture());
        assertThat(captor.getValue().getReason()).isEqualTo("작업 종료: 병합 cafe123");
        verify(stageUsageRepo).accumulate(eq(7L), eq("CLOSE"), any(), eq(100L), eq(50L), eq(0L), eq(0L));
    }

    @Test
    void 종료실패_보고는_사유를_남긴다() {
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));
        service.recordResult(7L, WorkerResultRequest.closeFailed("w1", "CI 대기 중: checks pending", null));
        assertThat(t.getStatus()).isEqualTo(TaskStatus.CLOSE_FAILED);
        assertThat(t.getClosedAt()).isNull();
        assertThat(t.getFailureReason()).startsWith("CI 대기 중");
    }

    @Test
    void 산출물_모드가_없으면_4단계로_작업종료() {
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        t.setCloseProgress("MERGED,UNDEPLOYED,NOTE_WRITTEN,BRANCH_DELETED");
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));
        service.recordResult(7L, WorkerResultRequest.closed("w1", null));
        assertThat(t.getStatus()).isEqualTo(TaskStatus.CLOSED);
    }

    @Test
    void 산출물_모드_REQUIRED면_산출물_단계_없이는_작업종료를_받지_않는다() {
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        t.setCloseArtifactMode("REQUIRED");
        t.setCloseProgress("MERGED,UNDEPLOYED,NOTE_WRITTEN,BRANCH_DELETED");
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));
        assertThatThrownBy(() -> service.recordResult(7L, WorkerResultRequest.closed("w1", null)))
                .isInstanceOf(TaskException.class).hasMessageContaining("종료 단계");

        t.setCloseProgress("MERGED,UNDEPLOYED,ARTIFACT_UPLOADED,NOTE_WRITTEN,BRANCH_DELETED");
        service.recordResult(7L, WorkerResultRequest.closed("w1", null));
        assertThat(t.getStatus()).isEqualTo(TaskStatus.CLOSED);
    }

    @Test
    void 산출물_진행_보고는_파일이_저장된_뒤에만_받는다() {
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));
        assertThatThrownBy(() -> service.recordCloseProgress(7L,
                new CloseProgressRequest("w1", CloseStep.ARTIFACT_UPLOADED, null, null)))
                .isInstanceOf(TaskException.class).hasMessageContaining("산출물");

        t.setArtifactName("repo-task-7-abcdef1.war");
        service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.ARTIFACT_UPLOADED, null, null));
        assertThat(t.getCloseProgress()).isEqualTo("ARTIFACT_UPLOADED");
    }

    @Test
    void 산출물_모드면_claim에_산출물_지시와_작업_주소를_싣는다() {
        Task t = task(TaskStatus.CLOSE_PENDING);
        t.setCloseProgress("MERGED,UNDEPLOYED");
        t.setCloseArtifactMode("REQUIRED");
        t.setRepoCatalogId(3L);
        RepoCatalogEntry e = RepoCatalogEntry.create("W", "https://github.com/owner/repo.git", "github",
                "owner/repo", null, null, "admin");
        e.setArtifactPath(" /usr/local/tomcat/webapps/ROOT.war ");
        when(catalogRepo.findById(3L)).thenReturn(Optional.of(e));
        ReflectionTestUtils.setField(service, "publicBaseUrl", "https://app-win.micthebick.dev/");
        when(taskRepo.findClaimableForUpdateSkipLocked(any())).thenReturn(List.of(t));

        WorkerTaskResponse r = service.claimNextTask("w1").orElseThrow();

        assertThat(r.closeArtifact().path()).isEqualTo("/usr/local/tomcat/webapps/ROOT.war");
        assertThat(r.closeContext().taskUrl()).isEqualTo("https://app-win.micthebick.dev/tasks/7");
        assertThat(r.closeContext().artifactSkipped()).isFalse();
    }

    @Test
    void 산출물_단계가_끝났거나_모드가_아니면_지시가_없고_건너뛴_작업은_표시한다() {
        Task t = task(TaskStatus.CLOSE_PENDING);
        t.setCloseArtifactMode("REQUIRED");
        t.setCloseProgress("MERGED,UNDEPLOYED,ARTIFACT_UPLOADED");
        t.setArtifactName("repo-task-7-abcdef1.war");
        t.setArtifactSize(1024L);
        when(taskRepo.findClaimableForUpdateSkipLocked(any())).thenReturn(List.of(t));
        WorkerTaskResponse r = service.claimNextTask("w1").orElseThrow();
        assertThat(r.closeArtifact()).isNull();
        assertThat(r.closeContext().artifactName()).isEqualTo("repo-task-7-abcdef1.war");
        assertThat(r.closeContext().artifactSizeBytes()).isEqualTo(1024L);

        Task u = task(TaskStatus.CLOSE_PENDING);
        u.setCloseArtifactMode("SKIPPED");
        when(taskRepo.findClaimableForUpdateSkipLocked(any())).thenReturn(List.of(u));
        WorkerTaskResponse s = service.claimNextTask("w1").orElseThrow();
        assertThat(s.closeArtifact()).isNull();
        assertThat(s.closeContext().artifactSkipped()).isTrue();
        assertThat(s.closeContext().taskUrl()).isNull();   // 기준 주소 미설정
    }

    @Test
    void 작업종료가_기록되면_메일_이벤트를_발행한다() {
        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        service.setEvents(events);
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        t.setCloseProgress("MERGED,UNDEPLOYED,NOTE_WRITTEN,BRANCH_DELETED");
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));

        service.recordResult(7L, WorkerResultRequest.closed("w1", null));

        verify(events).publishEvent(new CloseCompletedEvent(7L));
    }

    @Test
    void 종료실패면_메일_이벤트를_발행하지_않는다() {
        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        service.setEvents(events);
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));

        service.recordResult(7L, WorkerResultRequest.closeFailed("w1", "CI 대기 중: checks pending", null));

        verifyNoInteractions(events);
    }

    // ---- 부분 패치 (스펙 2026-11-10) ----

    private void catalogWithPrebuild() {
        RepoCatalogEntry e = RepoCatalogEntry.create("W", "https://github.com/owner/repo.git", "github",
                "owner/repo", null, null, "admin");
        e.setPrebuildCommand("mvn -q package");
        e.setPrebuildToolchain("jdk8-maven");
        e.setPrebuildArtifact("target/*.war");
        when(catalogRepo.findById(3L)).thenReturn(Optional.of(e));
    }

    @Test
    void claim은_패치_모드가_REQUIRED이고_아직_안_만들었을_때만_패치_지시를_싣는다() {
        Task t = task(TaskStatus.CLOSE_PENDING);
        t.setRepoCatalogId(3L);
        t.setClosePatchMode("REQUIRED");
        t.setPatchBaseSha("a".repeat(40));
        t.setCloseProgress("MERGED");
        catalogWithPrebuild();
        when(taskRepo.findClaimableForUpdateSkipLocked(any())).thenReturn(List.of(t));

        WorkerTaskResponse r = service.claimNextTask("w1").orElseThrow();
        assertThat(r.closePatch()).isEqualTo(new com.hamonsoft.netismaker.dto.ClosePatchSpec(
                "mvn -q package", "jdk8-maven", "target/*.war", "a".repeat(40)));

        // 이미 만들었으면 없음
        Task done = task(TaskStatus.CLOSE_PENDING);
        done.setRepoCatalogId(3L);
        done.setClosePatchMode("REQUIRED");
        done.setCloseProgress("MERGED,PATCH_BUILT");
        when(taskRepo.findClaimableForUpdateSkipLocked(any())).thenReturn(List.of(done));
        assertThat(service.claimNextTask("w1").orElseThrow().closePatch()).isNull();

        // SKIPPED·null이면 없음
        Task skipped = task(TaskStatus.CLOSE_PENDING);
        skipped.setClosePatchMode("SKIPPED");
        when(taskRepo.findClaimableForUpdateSkipLocked(any())).thenReturn(List.of(skipped));
        assertThat(service.claimNextTask("w1").orElseThrow().closePatch()).isNull();
        Task none = task(TaskStatus.CLOSE_PENDING);
        when(taskRepo.findClaimableForUpdateSkipLocked(any())).thenReturn(List.of(none));
        assertThat(service.claimNextTask("w1").orElseThrow().closePatch()).isNull();
    }

    @Test
    void 병합_보고의_baseSha를_기록하고_40자를_넘으면_400() {
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));

        service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.MERGED, "cafe1234", null, null,
                "b".repeat(40), null, null));
        assertThat(t.getPatchBaseSha()).isEqualTo("b".repeat(40));

        assertThatThrownBy(() -> service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.MERGED,
                "cafe1234", null, null, "b".repeat(41), null, null)))
                .isInstanceOfSatisfying(TaskException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(org.springframework.http.HttpStatus.BAD_REQUEST));
    }

    @Test
    void 패치_보고는_업로드_없이는_400() {
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        t.setClosePatchMode("REQUIRED");
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));

        assertThatThrownBy(() -> service.recordCloseProgress(7L,
                new CloseProgressRequest("w1", CloseStep.PATCH_BUILT, null, null, null, null, false, 3)))
                .isInstanceOfSatisfying(TaskException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(org.springframework.http.HttpStatus.BAD_REQUEST));

        t.setPatchName("20261110_T.zip");
        service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.PATCH_BUILT, null, null));
        assertThat(t.getPatchEmpty()).isFalse();
        assertThat(t.getCloseProgress()).isEqualTo("PATCH_BUILT");
    }

    @Test
    void 변경_없음_패치_보고는_empty_표시와_개수_0() {
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        t.setClosePatchMode("REQUIRED");
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));

        service.recordCloseProgress(7L, new CloseProgressRequest("w1", CloseStep.PATCH_BUILT, null, null, null,
                null, true, 0));

        assertThat(t.getPatchEmpty()).isTrue();
        assertThat(t.getPatchFileCount()).isEqualTo(0);
        assertThat(t.getCloseProgress()).isEqualTo("PATCH_BUILT");
    }

    @Test
    void 패치_모드가_없으면_패치_보고는_409() {
        Task t = task(TaskStatus.CLOSING);
        t.setWorkerId("w1");
        when(taskRepo.findActiveByIdForUpdate(7L)).thenReturn(Optional.of(t));

        assertThatThrownBy(() -> service.recordCloseProgress(7L,
                new CloseProgressRequest("w1", CloseStep.PATCH_BUILT, null, null, null, null, true, 0)))
                .isInstanceOfSatisfying(TaskException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT));
    }
}
