package com.hamonsoft.netismaker.service;

import com.hamonsoft.netismaker.dto.ClosedRepoCount;
import com.hamonsoft.netismaker.dto.ClosedTaskResponse;
import com.hamonsoft.netismaker.dto.WorkRecordView;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.repository.TaskRepository;
import com.hamonsoft.netismaker.repository.TaskStageUsageRepository;
import com.hamonsoft.netismaker.workrecord.WorkRecordViewLoader;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 종료된 작업(작업종료) 조회 — 레포 이름과 종료일로 찾는다. 취소된 작업은 여기가 아니라 작업 목록에 남는다.
 * 열람 범위는 작업 목록과 같다: 관리자는 전체(원하면 내 작업만), 그 밖에는 자기 작업만.
 */
@Service
@Profile("api")
public class ClosedTaskService {

    /** 화면의 날짜는 서울 날짜다 — 서버 기본 시간대에 기대지 않는다. */
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    /** 날짜 조건이 없을 때의 양끝. 쿼리가 null 시각을 받지 않게 늘 구체적인 값을 넘긴다. */
    static final OffsetDateTime MIN = OffsetDateTime.parse("1970-01-01T00:00:00Z");
    static final OffsetDateTime MAX = OffsetDateTime.parse("9999-12-31T00:00:00Z");

    static final int MAX_SIZE = 100;

    private final TaskRepository taskRepo;
    private final TaskStageUsageRepository stageUsageRepo;

    private final WorkRecordViewLoader workRecords;

    public ClosedTaskService(TaskRepository taskRepo, TaskStageUsageRepository stageUsageRepo,
                             WorkRecordViewLoader workRecords) {
        this.taskRepo = taskRepo;
        this.stageUsageRepo = stageUsageRepo;
        this.workRecords = workRecords;
    }

    /**
     * 종료일 최신순 한 쪽.
     *
     * @param repo 화면에 보이는 레포 이름(별칭, 없으면 레포 경로)과 정확히 같은 것만. 비면 전체.
     * @param from 종료일 시작(서울 날짜, 포함). null이면 제한 없음.
     * @param to   종료일 끝(서울 날짜, 포함). null이면 제한 없음.
     */
    @Transactional(readOnly = true)
    public Page<ClosedTaskResponse> list(String viewerId, boolean isAdmin, boolean mineOnly, String repo,
                                         LocalDate from, LocalDate to, int page, int size) {
        if (from != null && to != null && from.isAfter(to)) {
            throw new TaskException(HttpStatus.BAD_REQUEST, "시작 날짜가 끝 날짜보다 늦습니다");
        }
        Page<Task> tasks = taskRepo.findClosed(
                requesterScope(viewerId, isAdmin, mineOnly),
                repo == null || repo.isBlank() ? null : repo.trim(),
                from == null ? MIN : startOfDay(from),
                to == null ? MAX : startOfDay(to.plusDays(1)),
                PageRequest.of(Math.max(page, 0), Math.clamp(size, 1, MAX_SIZE)));
        List<Long> ids = tasks.getContent().stream().map(Task::getId).toList();
        Map<Long, BigDecimal> costs = costTotals(ids);
        Map<Long, WorkRecordView> views = workRecords.forList(ids);
        return tasks.map(t -> ClosedTaskResponse.of(t, costs.get(t.getId()), views.get(t.getId())));
    }

    /** 종료 작업이 있는 레포 이름과 건수 — 이름순. 볼 수 있는 작업만 센다. */
    @Transactional(readOnly = true)
    public List<ClosedRepoCount> repos(String viewerId, boolean isAdmin, boolean mineOnly) {
        return taskRepo.countClosedByRepo(requesterScope(viewerId, isAdmin, mineOnly));
    }

    /** 볼 요청자 — null이면 전체(관리자가 내 작업만을 켜지 않았을 때만). */
    private static String requesterScope(String viewerId, boolean isAdmin, boolean mineOnly) {
        return isAdmin && !mineOnly ? null : viewerId;
    }

    private static OffsetDateTime startOfDay(LocalDate date) {
        return date.atStartOfDay(SEOUL).toOffsetDateTime();
    }

    private Map<Long, BigDecimal> costTotals(List<Long> taskIds) {
        if (taskIds.isEmpty()) return Map.of();
        return stageUsageRepo.sumCostByTaskIds(taskIds).stream()
                .collect(Collectors.toMap(
                        TaskStageUsageRepository.CostTotal::getTaskId,
                        TaskStageUsageRepository.CostTotal::getTotalCostUsd));
    }
}
