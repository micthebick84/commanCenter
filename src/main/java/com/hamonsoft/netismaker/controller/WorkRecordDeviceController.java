package com.hamonsoft.netismaker.controller;

import com.hamonsoft.netismaker.dto.WorkRecordDeviceDto;
import com.hamonsoft.netismaker.workrecord.WorkRecordDeviceService;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 직접 작업 기록을 보내는 PC의 토큰 관리 — ADMIN만. 토큰의 사용자는 발급한 관리자 본인이다.
 *
 *   POST   /api/admin/work-record-devices       — 발급(같은 PC 이름이면 토큰 교체). 평문은 이 응답에만
 *   GET    /api/admin/work-record-devices       — 목록
 *   DELETE /api/admin/work-record-devices/{id}  — 폐기
 */
@RestController
@Profile("api")
@RequestMapping("/api/admin/work-record-devices")
@PreAuthorize("hasAuthority('ROLE_ADMIN')")
public class WorkRecordDeviceController {

    private final WorkRecordDeviceService service;

    public WorkRecordDeviceController(WorkRecordDeviceService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public WorkRecordDeviceDto.Issued issue(@RequestBody WorkRecordDeviceDto.IssueRequest req,
                                            JwtAuthenticationToken auth) {
        return service.issue(AuthContext.requireUserId(auth), req.pcName());
    }

    @GetMapping
    public List<WorkRecordDeviceDto.View> list() {
        return service.list();
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(@PathVariable long id) {
        service.revoke(id);
    }
}
