package com.hamonsoft.netismaker.dto;

import java.util.List;

/** 배포 작업 목록 응답. enabled=false면 도구가 꺼진 것이고 items는 빈 목록이다. */
public record DeployTaskListResponse(boolean enabled, List<DeployTaskView> items) {
}
