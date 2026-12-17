package com.hamonsoft.netismaker.dto;

import com.hamonsoft.netismaker.entity.TaskStatus;

import java.time.OffsetDateTime;

/** 질문에 붙일 수 있는 배포 작업 한 줄. statusLabel은 화면 표시용(TaskStatus.dbValue()). */
public record DeployTaskView(long id, String title, TaskStatus status, String statusLabel, OffsetDateTime deployedAt,
                             boolean usable) {
}
