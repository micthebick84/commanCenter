package com.hamonsoft.netismaker.controller;

import com.hamonsoft.netismaker.dto.TaskResponse;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.service.TaskService;
import com.hamonsoft.netismaker.workrecord.WorkRecordActionService;
import com.hamonsoft.netismaker.workrecord.WorkRecordViewLoader;
import org.springframework.context.annotation.Profile;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 직접 작업 카드에 사람이 하는 일. 등록자 본인이나 관리자가 하고, 직접 작업이 아니면 409.
 * 응답은 바뀐 작업이고 {@code workRecord}에 세션 목록까지 담긴다.
 */
@RestController
@RequestMapping("/api/tasks/{id}/work-record")
@Profile("api")
public class WorkRecordTaskController {

    public record TitleRequest(String title) {}

    /** @param status 고를 단계의 enum 이름 */
    public record StageRequest(TaskStatus status) {}

    private final WorkRecordActionService actions;
    private final WorkRecordViewLoader views;
    private final TaskService taskService;

    public WorkRecordTaskController(WorkRecordActionService actions, WorkRecordViewLoader views,
                                    TaskService taskService) {
        this.actions = actions;
        this.views = views;
        this.taskService = taskService;
    }

    @PostMapping("/title")
    public TaskResponse title(@PathVariable Long id, @RequestBody TitleRequest body, JwtAuthenticationToken auth) {
        actions.rename(id, body.title(), AuthContext.requireUserId(auth), AuthContext.isAdmin(auth));
        return response(id, auth);
    }

    @PostMapping("/stage")
    public TaskResponse stage(@PathVariable Long id, @RequestBody StageRequest body, JwtAuthenticationToken auth) {
        actions.stage(id, body.status(), AuthContext.requireUserId(auth), AuthContext.isAdmin(auth));
        return response(id, auth);
    }

    @PostMapping("/finish")
    public TaskResponse finish(@PathVariable Long id, JwtAuthenticationToken auth) {
        actions.finish(id, AuthContext.requireUserId(auth), AuthContext.isAdmin(auth));
        return response(id, auth);
    }

    @PostMapping("/reopen")
    public TaskResponse reopen(@PathVariable Long id, JwtAuthenticationToken auth) {
        actions.reopen(id, AuthContext.requireUserId(auth), AuthContext.isAdmin(auth));
        return response(id, auth);
    }

    private TaskResponse response(Long id, JwtAuthenticationToken auth) {
        boolean isAdmin = AuthContext.isAdmin(auth);
        TaskResponse body = TaskResponse.of(taskService.getForView(id, AuthContext.requireUserId(auth), isAdmin), null)
                .withWorkRecord(views.detail(id));
        return TaskController.forViewer(body, isAdmin);
    }
}
