package com.hamonsoft.netismaker.dto;

import com.hamonsoft.netismaker.entity.Task;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * 종료 작업 목록 한 줄. 목록에 필요한 것만 싣는다 — 구현·배포 로그와 환경변수는 상세(TaskResponse)에서 본다.
 *
 * @param repo         화면에 보이는 레포 이름 — 별칭, 없으면 레포 경로. 레포 조건이 비교하는 값과 같다.
 * @param taskType     작업 타입 enum 이름. 타입 없음은 null.
 * @param totalCostUsd 단계별 비용 합. 기록이 없으면 null(0이 아니다).
 * @param workRecord   직접 작업의 화면용 묶음(세션 목록 없이). 해당 없으면 null.
 */
public record ClosedTaskResponse(
        Long id,
        String title,
        String repo,
        String requesterId,
        String taskType,
        OffsetDateTime createdAt,
        OffsetDateTime closedAt,
        String prUrl,
        Integer prNumber,
        BigDecimal totalCostUsd,
        TaskResponse.CloseView close,
        WorkRecordView workRecord
) {
    public static ClosedTaskResponse of(Task t, BigDecimal totalCostUsd, WorkRecordView workRecord) {
        return new ClosedTaskResponse(
                t.getId(),
                t.getTitle(),
                t.getRepoAlias() == null ? t.getGithubRepo() : t.getRepoAlias(),
                t.getRequesterId(),
                t.getTaskType() == null ? null : t.getTaskType().name(),
                t.getCreatedAt(),
                t.getClosedAt(),
                t.getPrUrl(),
                t.getPrNumber(),
                totalCostUsd,
                TaskResponse.closeViewOf(t),
                workRecord);
    }
}
