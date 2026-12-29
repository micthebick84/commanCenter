package com.hamonsoft.netismaker.controller;

import com.hamonsoft.netismaker.dto.RepoCatalogDto;
import com.hamonsoft.netismaker.entity.RepoCatalogEntry;
import com.hamonsoft.netismaker.service.ClosePatchProperties;
import com.hamonsoft.netismaker.service.RepoCatalogService;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 *  레포 카탈로그 API.
 *
 *   GET    /api/repo-catalog               — 인증 사용자 모두 (활성 항목만) — 등록 폼 드롭다운용
 *   GET    /api/admin/repo-catalog         — ADMIN (전체)
 *   POST   /api/admin/repo-catalog         — ADMIN (등록)
 *   PUT    /api/admin/repo-catalog/{id}    — ADMIN (수정)
 *   DELETE /api/admin/repo-catalog/{id}    — ADMIN (삭제)
 *   POST   /api/admin/repo-catalog/{id}/check — ADMIN (라이브 ls-remote 도달성 확인)
 *   GET    /api/admin/repo-catalog/close-patch-switch — ADMIN (부분 패치 전역 스위치 상태 {"enabled":bool})
 *
 *  사용자가 작업/인터뷰 등록 시 활성 카탈로그에서 선택, 선택 항목은 owner/repo·git_url·alias 스냅샷으로 박제.
 */
@RestController
@Profile("api")
public class RepoCatalogController {

    private final RepoCatalogService service;
    private final ClosePatchProperties closePatch;

    public RepoCatalogController(RepoCatalogService service, ClosePatchProperties closePatch) {
        this.service = service;
        this.closePatch = closePatch;
    }

    @GetMapping("/api/repo-catalog")
    @PreAuthorize("isAuthenticated()")
    public List<RepoCatalogDto.View> listForUsers() {
        return service.listEnabled().stream().map(service::toView)
                .map(RepoCatalogDto.View::withoutRouteHint)
                .map(RepoCatalogDto.View::withoutDeployConfig)
                .map(RepoCatalogDto.View::withoutPrebuildCommand).toList();
    }

    @GetMapping("/api/admin/repo-catalog")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public List<RepoCatalogDto.View> listForAdmins() {
        return service.listAll().stream().map(service::toView).toList();
    }

    @PostMapping("/api/admin/repo-catalog")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    @ResponseStatus(HttpStatus.CREATED)
    public RepoCatalogDto.View create(@RequestBody @Valid RepoCatalogDto.UpsertRequest req,
                                      JwtAuthenticationToken auth) {
        String adminId = AuthContext.requireUserId(auth);
        RepoCatalogEntry saved = service.create(req, adminId);
        return service.toView(saved);
    }

    @PutMapping("/api/admin/repo-catalog/{id}")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public RepoCatalogDto.View update(@PathVariable Long id,
                                      @RequestBody @Valid RepoCatalogDto.UpsertRequest req) {
        return service.toView(service.update(id, req));
    }

    @DeleteMapping("/api/admin/repo-catalog/{id}")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long id) {
        service.delete(id);
    }

    @PostMapping("/api/admin/repo-catalog/{id}/check")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public RepoCatalogDto.CheckResult check(@PathVariable Long id) {
        return service.check(id);
    }

    /** 카탈로그 화면이 "부분 패치 만들기"가 지금 효과가 있는지 안내하려고 읽는다 */
    @GetMapping("/api/admin/repo-catalog/close-patch-switch")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public Map<String, Boolean> closePatchSwitch() {
        return Map.of("enabled", closePatch.enabled());
    }
}
