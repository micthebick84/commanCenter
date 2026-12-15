package com.hamonsoft.netismaker.controller;

import com.hamonsoft.netismaker.service.ClosePatchProperties;
import com.hamonsoft.netismaker.service.RepoCatalogService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;

import java.lang.reflect.Method;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 카탈로그 화면의 "전역 스위치 꺼짐" 안내가 읽는 API — 값 반영과 관리자 전용 표시. DB 없이 돈다. */
class RepoCatalogClosePatchSwitchTest {

    private static RepoCatalogController controller(boolean enabled) {
        return new RepoCatalogController(Mockito.mock(RepoCatalogService.class),
                new ClosePatchProperties(enabled, null));
    }

    @Test
    void reflects_switch_off() {
        assertThat(controller(false).closePatchSwitch()).isEqualTo(Map.of("enabled", false));
    }

    @Test
    void reflects_switch_on() {
        assertThat(controller(true).closePatchSwitch()).isEqualTo(Map.of("enabled", true));
    }

    @Test
    void endpoint_is_admin_only_at_the_expected_path() throws Exception {
        Method m = RepoCatalogController.class.getMethod("closePatchSwitch");
        assertThat(m.getAnnotation(GetMapping.class).value())
                .containsExactly("/api/admin/repo-catalog/close-patch-switch");
        assertThat(m.getAnnotation(PreAuthorize.class).value())
                .isEqualTo("hasAuthority('ROLE_ADMIN')");
    }
}
