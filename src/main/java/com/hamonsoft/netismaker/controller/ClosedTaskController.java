package com.hamonsoft.netismaker.controller;

import com.hamonsoft.netismaker.dto.ClosedRepoCount;
import com.hamonsoft.netismaker.dto.ClosedTaskResponse;
import com.hamonsoft.netismaker.service.ClosedTaskService;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.Page;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/**
 * 종료 작업 메뉴 API. 관리자는 전체(mine=true면 자기 것만), 그 밖에는 자기 작업만 — 비관리자의 mine 값은 결과를 바꾸지 않는다.
 *
 *   GET /api/tasks/closed?repo=&from=&to=&mine=&page=&size= — 종료일 최신순 한 쪽. from·to는 종료일(서울 날짜, 양끝 포함)
 *   GET /api/tasks/closed/repos?mine=                       — 레포 조건에 고를 이름과 건수
 */
@RestController
@RequestMapping("/api/tasks/closed")
@Profile("api")
public class ClosedTaskController {

    private final ClosedTaskService service;

    public ClosedTaskController(ClosedTaskService service) {
        this.service = service;
    }

    @GetMapping
    public Page<ClosedTaskResponse> list(
            @RequestParam(required = false) String repo,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "false") boolean mine,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            JwtAuthenticationToken auth) {
        return service.list(AuthContext.requireUserId(auth), AuthContext.isAdmin(auth), mine, repo, from, to, page, size);
    }

    @GetMapping("/repos")
    public List<ClosedRepoCount> repos(@RequestParam(defaultValue = "false") boolean mine, JwtAuthenticationToken auth) {
        return service.repos(AuthContext.requireUserId(auth), AuthContext.isAdmin(auth), mine);
    }
}
