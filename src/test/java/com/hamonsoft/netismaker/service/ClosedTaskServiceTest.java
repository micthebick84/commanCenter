package com.hamonsoft.netismaker.service;

import com.hamonsoft.netismaker.workrecord.WorkRecordViewLoader;
import com.hamonsoft.netismaker.dto.ClosedTaskResponse;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.repository.TaskRepository;
import com.hamonsoft.netismaker.repository.TaskStageUsageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 종료 작업 조회 — 누구 것을 보는가(관리자·내 작업만), 종료일 구간(서울 날짜, 끝 날짜 포함), 쪽 크기 상한, 응답 조립.
 * 쿼리 자체(정렬·날짜 경계·레포 이름)는 ClosedTaskQueryIntegrationTest가 실제 DB에서 본다.
 */
class ClosedTaskServiceTest {

    private static final OffsetDateTime CLOSED_AT = OffsetDateTime.parse("2026-12-24T15:47:30+09:00");

    private TaskRepository taskRepo;
    private TaskStageUsageRepository usageRepo;
    private ClosedTaskService service;

    @BeforeEach
    void setUp() {
        taskRepo = mock(TaskRepository.class);
        usageRepo = mock(TaskStageUsageRepository.class);
        service = new ClosedTaskService(taskRepo, usageRepo, mock(WorkRecordViewLoader.class));
        when(taskRepo.findClosed(any(), any(), any(), any(), any())).thenReturn(Page.empty());
    }

    private static Task closed(long id, String alias) {
        Task t = Task.create("group/app", "main", "제목 " + id, "본문", "user1", 3, List.of(), "claude-opus-5-6", "high");
        ReflectionTestUtils.setField(t, "id", id);
        t.setRepoAlias(alias);
        t.setStatus(TaskStatus.CLOSED);
        t.setClosedAt(CLOSED_AT);
        return t;
    }

    @Test
    void 일반_사용자는_늘_자기_작업만() {
        service.list("user1", false, false, null, null, null, 0, 20);
        verify(taskRepo).findClosed(eq("user1"), any(), any(), any(), any());
    }

    @Test
    void 관리자는_전체를_보고_내_작업만을_켜면_자기_것만() {
        service.list("admin", true, false, null, null, null, 0, 20);
        verify(taskRepo).findClosed(eq(null), any(), any(), any(), any());

        service.list("admin", true, true, null, null, null, 0, 20);
        verify(taskRepo).findClosed(eq("admin"), any(), any(), any(), any());
    }

    @Test
    void 날짜는_서울_기준이고_끝_날짜를_포함한다() {
        service.list("admin", true, false, " Widgets ", LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 24), 2, 20);

        verify(taskRepo).findClosed(null, "Widgets",
                OffsetDateTime.parse("2026-12-01T00:00:00+09:00"),
                OffsetDateTime.parse("2026-12-25T00:00:00+09:00"),
                PageRequest.of(2, 20));
    }

    @Test
    void 조건이_없으면_레포는_null이고_날짜는_양끝이_열린_구체적인_값() {
        service.list("admin", true, false, "  ", null, null, 0, 20);

        verify(taskRepo).findClosed(null, null, ClosedTaskService.MIN, ClosedTaskService.MAX,
                PageRequest.of(0, 20));
    }

    @Test
    void 시작일이_종료일보다_늦으면_400() {
        assertThatThrownBy(() -> service.list("admin", true, false, null,
                LocalDate.of(2026, 12, 25), LocalDate.of(2026, 12, 24), 0, 20))
                .isInstanceOfSatisfying(TaskException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
        verify(taskRepo, never()).findClosed(any(), any(), any(), any(), any());
    }

    @Test
    void 쪽_번호와_크기는_범위_안으로_맞춘다() {
        service.list("admin", true, false, null, null, null, -3, 5000);
        verify(taskRepo).findClosed(any(), any(), any(), any(), eq(PageRequest.of(0, ClosedTaskService.MAX_SIZE)));

        service.list("admin", true, false, null, null, null, 0, 0);
        verify(taskRepo).findClosed(any(), any(), any(), any(), eq(PageRequest.of(0, 1)));
    }

    @Test
    void 응답에_레포_이름_종료일_비용이_실린다() {
        Task withAlias = closed(7, "Widgets");
        withAlias.setPrUrl("https://gitlab.example/g/app/-/merge_requests/3");
        withAlias.setPrNumber(3);
        withAlias.setCloseKeepBranch(true);
        Task noAlias = closed(8, null);
        when(taskRepo.findClosed(any(), any(), any(), any(), any()))
                .thenReturn(new PageImpl<>(List.of(withAlias, noAlias)));
        TaskStageUsageRepository.CostTotal cost = mock(TaskStageUsageRepository.CostTotal.class);
        when(cost.getTaskId()).thenReturn(7L);
        when(cost.getTotalCostUsd()).thenReturn(new BigDecimal("1.25"));
        when(usageRepo.sumCostByTaskIds(List.of(7L, 8L))).thenReturn(List.of(cost));

        List<ClosedTaskResponse> rows = service.list("admin", true, false, null, null, null, 0, 20).getContent();

        assertThat(rows).extracting(ClosedTaskResponse::repo).containsExactly("Widgets", "group/app");
        ClosedTaskResponse first = rows.get(0);
        assertThat(first.closedAt()).isEqualTo(CLOSED_AT);
        assertThat(first.prNumber()).isEqualTo(3);
        assertThat(first.close().keepBranch()).isTrue();
        assertThat(first.totalCostUsd()).isEqualByComparingTo("1.25");
        assertThat(rows.get(1).totalCostUsd()).isNull();
    }

    @Test
    void 결과가_없으면_비용을_조회하지_않는다() {
        service.list("admin", true, false, null, null, null, 0, 20);
        verify(usageRepo, never()).sumCostByTaskIds(any());
    }

    @Test
    void 레포_목록도_같은_범위로_가른다() {
        service.repos("user1", false, false);
        verify(taskRepo).countClosedByRepo("user1");
        service.repos("admin", true, false);
        verify(taskRepo).countClosedByRepo(null);
        service.repos("admin", true, true);
        verify(taskRepo).countClosedByRepo("admin");
    }
}
