package com.hamonsoft.netismaker.service;

import com.hamonsoft.netismaker.config.DeployToolProperties;
import com.hamonsoft.netismaker.dto.DeployTaskListResponse;
import com.hamonsoft.netismaker.dto.DeployTaskView;
import com.hamonsoft.netismaker.entity.InterviewKind;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.repository.TaskRepository;
import com.hamonsoft.netismaker.service.applog.AppLogAvailability;
import com.hamonsoft.netismaker.service.deploytool.DeployTargetPolicy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 질문에 붙일 수 있는 배포 작업 목록 (스펙 2026-10-28 §4.1). 켜짐 = 설정 enabled 이고 docker를 찾았을 때
 * (AppLogAvailability와 같은 판정 — 컨테이너를 읽는 도구라 docker가 없으면 의미가 없다).
 * 목록 20개 상한은 판정을 통과한 것에만 센다 — 저장소에서 먼저 자르면 못 쓰는 작업이 자리를 차지한다.
 */
@Slf4j
@Service
@Profile("api")
public class QuestionDeployTaskService {

    /** 세션당 붙일 수 있는 배포 작업 수. */
    public static final int MAX_DEPLOY_TASKS = 2;
    static final int MAX_LIST = 20;

    private final TaskRepository taskRepo;
    private final InterviewService interviewService;
    private final boolean active;

    public QuestionDeployTaskService(DeployToolProperties props, AppLogAvailability appLog, TaskRepository taskRepo,
                                     InterviewService interviewService) {
        this.taskRepo = taskRepo;
        this.interviewService = interviewService;
        this.active = props.enabled() && appLog.docker().isPresent();
        String hostKind = "localhost".equals(props.publicHost()) ? "localhost" : "설정됨";
        if (!props.enabled()) {
            log.info("배포 작업 도구: 꺼짐(설정 off)");
        } else if (!active) {
            log.info("배포 작업 도구: 꺼짐(docker 없음)");
        } else {
            log.info("배포 작업 도구: 켜짐(publicHost={})", hostKind);
        }
    }

    public boolean active() {
        return active;
    }

    /** 새 질문용 — 보는 사람 기준으로 고를 수 있는 작업을 배포 시각 최신순 20개까지. */
    public DeployTaskListResponse list(Long repoCatalogId, String userId, boolean admin) {
        if (!active) return new DeployTaskListResponse(false, List.of());
        if (repoCatalogId == null) return new DeployTaskListResponse(true, List.of());
        List<DeployTaskView> items = taskRepo
                .findDeployTargets(repoCatalogId, userId, admin, DeployTargetPolicy.CANDIDATE_STATUSES).stream()
                .filter(t -> DeployTargetPolicy.usable(t, repoCatalogId, userId, admin))
                .limit(MAX_LIST)
                .map(QuestionDeployTaskService::view)
                .toList();
        return new DeployTaskListResponse(true, items);
    }

    /**
     * 대화 화면용 — 질문을 볼 수 있는 사람(소유자·관리자, 질문 상세와 같은 403·404)만. 목록은 보는 사람이 아니라
     * 세션 요청자와 등록 때 박제한 owner_is_admin 기준이다(ask 검증과 같은 기준이라 고른 것이 400이 되지 않는다).
     */
    public DeployTaskListResponse listForSession(long sessionId, String viewerId, boolean viewerAdmin) {
        interviewService.requireKind(sessionId, InterviewKind.QUESTION);
        InterviewSession s = interviewService.getForView(sessionId, viewerId, viewerAdmin);
        return list(s.getRepoCatalogId(), s.getRequesterId(), s.isOwnerIsAdmin());
    }

    private static DeployTaskView view(Task t) {
        return new DeployTaskView(t.getId(), t.getTitle(), t.getStatus(), t.getStatus().dbValue(), t.getDeployedAt(), true);
    }
}
