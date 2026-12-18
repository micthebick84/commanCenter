package com.hamonsoft.netismaker.service;

import com.hamonsoft.netismaker.config.DeployToolProperties;
import com.hamonsoft.netismaker.dto.DeployTaskListResponse;
import com.hamonsoft.netismaker.dto.DeployTaskView;
import com.hamonsoft.netismaker.dto.InterviewClaimResponse.DeployTargetRef;
import com.hamonsoft.netismaker.entity.InterviewKind;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.repository.TaskRepository;
import com.hamonsoft.netismaker.service.applog.AppLogAvailability;
import com.hamonsoft.netismaker.service.deploytool.DeployTargetPolicy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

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
    static final String DELETED_TITLE = "(삭제된 작업)";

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

    /**
     * 선택 검증 — 중복을 없애고(순서 유지) 상한 2개, 기능이 꺼졌으면 빈 선택만 통과. 작업마다 같은 레포·등록자 본인(관리자 제외)·
     * 지워지지 않음을 먼저 보고(못 보는 작업은 있는지 여부도 알리지 않는다), 그다음 상태 규칙을 본다.
     */
    public List<Long> validateSelection(Long repoCatalogId, String requesterId, boolean admin, List<Long> ids) {
        List<Long> distinct = ids == null ? List.of()
                : ids.stream().filter(Objects::nonNull).map(Number::longValue).distinct().toList();
        if (distinct.isEmpty()) return new ArrayList<>();
        if (!active) throw bad("배포 작업 도구를 쓸 수 없습니다");
        if (distinct.size() > MAX_DEPLOY_TASKS) {
            throw bad("배포 작업은 최대 " + MAX_DEPLOY_TASKS + "개까지 선택할 수 있습니다");
        }
        Map<Long, Task> byId = byId(distinct);
        for (Long id : distinct) {
            Task t = byId.get(id);
            if (t == null || !DeployTargetPolicy.visibleTo(t, repoCatalogId, requesterId, admin)) {
                throw bad("이 질문에 붙일 수 없는 작업입니다: #" + id);
            }
            if (!DeployTargetPolicy.statusAllowed(t)) {
                throw bad("배포된 작업만 붙일 수 있습니다: #" + id + " (" + t.getStatus().dbValue() + ")");
            }
        }
        return new ArrayList<>(distinct);
    }

    /**
     * 대화 화면 칩 — 세션에 붙은 작업을 선택 순서대로. usable은 세션 요청자·박제한 owner_is_admin 기준의 지금 판정이고,
     * 행이 없거나 지워진 작업은 제목 "(삭제된 작업)"·usable=false(행이 없으면 상태·배포 시각도 null).
     */
    public List<DeployTaskView> chipsFor(long sessionId) {
        InterviewSession s = interviewService.requireKind(sessionId, InterviewKind.QUESTION);
        List<Long> ids = deployTaskIds(s);
        if (ids.isEmpty()) return List.of();
        Map<Long, Task> byId = byId(ids);
        List<DeployTaskView> out = new ArrayList<>();
        for (Long id : ids) {
            Task t = byId.get(id);
            if (t == null) {
                out.add(new DeployTaskView(id, DELETED_TITLE, null, null, null, false));
            } else if (t.getDeletedAt() != null) {
                out.add(new DeployTaskView(id, DELETED_TITLE, t.getStatus(), t.getStatus().dbValue(), t.getDeployedAt(), false));
            } else {
                boolean usable = DeployTargetPolicy.usable(t, s.getRepoCatalogId(), s.getRequesterId(), s.isOwnerIsAdmin());
                out.add(new DeployTaskView(id, t.getTitle(), t.getStatus(), t.getStatus().dbValue(), t.getDeployedAt(), usable));
            }
        }
        return out;
    }

    /** claim에 실을 배포 작업 대상과 빼거나 못 쓰는 이유 안내. */
    public record ClaimTargets(List<DeployTargetRef> targets, List<String> notices) {}

    /**
     * claim 때 질문 세션의 배포 작업 중 지금 쓸 수 있는 것만 대상으로 만든다(판정은 칩과 같은 기준). 못 쓰는 작업은 안내 문장으로 남기고,
     * 세션의 deployTaskIds는 바꾸지 않는다 — 나중에 다시 쓸 수 있게 되면 다음 턴에 실린다. 고른 작업이 없으면 기능이 꺼져 있어도 안내하지 않는다.
     */
    @Transactional(readOnly = true)
    public ClaimTargets claimTargets(long sessionId) {
        InterviewSession s = interviewService.requireKind(sessionId, InterviewKind.QUESTION);
        List<Long> ids = deployTaskIds(s);
        if (ids.isEmpty()) return new ClaimTargets(List.of(), List.of());
        if (!active) {
            return new ClaimTargets(List.of(), List.of("배포 작업 도구가 꺼져 있어 배포 작업 없이 답합니다"));
        }
        Map<Long, Task> byId = byId(ids);
        List<DeployTargetRef> targets = new ArrayList<>();
        List<String> notices = new ArrayList<>();
        for (Long id : ids) {
            Task t = byId.get(id);
            if (t != null
                    && DeployTargetPolicy.usable(t, s.getRepoCatalogId(), s.getRequesterId(), s.isOwnerIsAdmin())) {
                targets.add(new DeployTargetRef("deploy-" + id, id, "#" + id + " " + t.getTitle(),
                        t.getStatus().dbValue(), t.getHeadBranch(), t.getHeadSha()));
            } else {
                notices.add("배포 작업 #" + id + "는 지금 볼 수 없어 뺐습니다");
            }
        }
        return new ClaimTargets(targets, notices);
    }

    /**
     * 도구 호출마다 다시 하는 판정 — taskId가 세션이 고른 작업이고, 작업이 지금도 칩·claim과 같은 기준(세션 요청자·박제한
     * owner_is_admin)을 넘을 때만 돌려준다. 세션이 고르지 않은 id면 저장소를 보지 않는다. 기능 스위치는 호출자가 따로 본다.
     */
    public Optional<Task> usableTask(InterviewSession s, long taskId) {
        if (!deployTaskIds(s).contains(taskId)) return Optional.empty();
        return taskRepo.findById(taskId)
                .filter(t -> DeployTargetPolicy.usable(t, s.getRepoCatalogId(), s.getRequesterId(), s.isOwnerIsAdmin()));
    }

    /**
     * 세션이 고른 작업 id. JSONB 칸이라 원소가 Integer로 읽힐 수 있어 {@code List<?>}로 돌며 Number로 바꾼다 —
     * {@code List<Long>}으로 돌면 원소마다 Long 캐스트가 끼어 깨지고, {@code contains(Long)}은 Integer 원소와 맞지 않는다.
     */
    private static List<Long> deployTaskIds(InterviewSession s) {
        List<?> raw = s.getDeployTaskIds();
        if (raw == null || raw.isEmpty()) return List.of();
        List<Long> ids = new ArrayList<>(raw.size());
        for (Object o : raw) {
            if (o instanceof Number n) ids.add(n.longValue());
        }
        return ids;
    }

    private Map<Long, Task> byId(List<Long> ids) {
        Map<Long, Task> m = new HashMap<>();
        for (Task t : taskRepo.findAllById(ids)) m.put(t.getId(), t);
        return m;
    }

    private static TaskException bad(String message) {
        return new TaskException(HttpStatus.BAD_REQUEST, message);
    }

    private static DeployTaskView view(Task t) {
        return new DeployTaskView(t.getId(), t.getTitle(), t.getStatus(), t.getStatus().dbValue(), t.getDeployedAt(), true);
    }
}
