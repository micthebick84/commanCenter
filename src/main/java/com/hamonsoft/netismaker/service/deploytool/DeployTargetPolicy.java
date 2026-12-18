package com.hamonsoft.netismaker.service.deploytool;

import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.service.applog.AppLogPolicy;

import java.util.EnumSet;
import java.util.Set;

/**
 * 질문에 붙일 수 있는 배포 작업인지의 판정 (스펙 2026-10-28 §2.1 ②·§4.1).
 * 상태 규칙 = 앱 로그를 볼 수 있는 작업(AppLogPolicy.isViewable) 또는 배포실패(배포 기록 불필요 — 저장된 배포 로그를 읽는다).
 * AppLogPolicy의 상태 목록은 고치지 않는다.
 */
public final class DeployTargetPolicy {

    /** 목록 조회 때 저장소에 넘기는 상태 — AppLogPolicy 허용 상태 + 배포실패. 열린 수정 회차는 저장소가 따로 건다. */
    public static final Set<TaskStatus> CANDIDATE_STATUSES = candidateStatuses();

    private DeployTargetPolicy() {
    }

    private static Set<TaskStatus> candidateStatuses() {
        Set<TaskStatus> s = EnumSet.copyOf(AppLogPolicy.VIEWABLE_STATUSES);
        s.add(TaskStatus.DEPLOY_FAILED);
        return s;
    }

    /** 상태만 본 판정 — 배포실패이거나 앱 로그를 볼 수 있는 상태. */
    public static boolean statusAllowed(Task t) {
        return t.getStatus() == TaskStatus.DEPLOY_FAILED || AppLogPolicy.isViewable(t);
    }

    /**
     * 이 질문(repoCatalogId)에 이 사람(userId, admin)이 붙일 수 있는가 — 삭제 안 됨, 같은 레포 카탈로그,
     * 등록자 본인이거나 관리자, 상태 규칙 통과.
     */
    public static boolean usable(Task t, Long repoCatalogId, String userId, boolean admin) {
        return visibleTo(t, repoCatalogId, userId, admin) && statusAllowed(t);
    }

    /** 상태를 뺀 판정 — 삭제 안 됨, 같은 레포 카탈로그, 등록자 본인이거나 관리자. 선택 검증이 상태 문구를 따로 내려고 나눴다. */
    public static boolean visibleTo(Task t, Long repoCatalogId, String userId, boolean admin) {
        if (t.getDeletedAt() != null) return false;
        if (t.getRepoCatalogId() == null || !t.getRepoCatalogId().equals(repoCatalogId)) return false;
        return admin || t.isOwnedBy(userId);
    }
}
