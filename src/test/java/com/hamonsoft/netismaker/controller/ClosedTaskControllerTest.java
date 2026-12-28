package com.hamonsoft.netismaker.controller;

import com.hamonsoft.netismaker.workrecord.WorkRecordViewLoader;
import com.hamonsoft.netismaker.dto.ClosedRepoCount;
import com.hamonsoft.netismaker.dto.ClosedTaskResponse;
import com.hamonsoft.netismaker.service.ClosedTaskService;
import com.hamonsoft.netismaker.service.DeployLogStreamService;
import com.hamonsoft.netismaker.service.InterviewService;
import com.hamonsoft.netismaker.service.TaskFixService;
import com.hamonsoft.netismaker.service.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.web.PageableHandlerMethodArgumentResolver;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 종료 작업 API의 주소·파라미터 — 작업 상세({@code /api/tasks/{id}})와 함께 올려 'closed'가 작업 번호로 읽히지 않는지도 본다.
 */
class ClosedTaskControllerTest {

    private ClosedTaskService service;
    private TaskService taskService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = mock(ClosedTaskService.class);
        taskService = mock(TaskService.class);
        mvc = MockMvcBuilders.standaloneSetup(new ClosedTaskController(service),
                        new TaskController(taskService, mock(DeployLogStreamService.class), mock(InterviewService.class),
                                mock(TaskFixService.class), mock(WorkRecordViewLoader.class)))
                .setCustomArgumentResolvers(new PageableHandlerMethodArgumentResolver())
                .build();
        ClosedTaskResponse row = new ClosedTaskResponse(7L, "제목", "Widgets", "user1", "BUG_FIX",
                OffsetDateTime.parse("2026-12-20T10:00:00+09:00"), OffsetDateTime.parse("2026-12-24T10:00:00+09:00"),
                null, null, null, null, null);
        when(service.list(any(), anyBoolean(), anyBoolean(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(new PageImpl<>(List.of(row), PageRequest.of(0, 20), 1));
        when(service.repos(any(), anyBoolean(), anyBoolean())).thenReturn(List.of(new ClosedRepoCount("Widgets", 5L)));
    }

    private static JwtAuthenticationToken auth(String username, String role) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").claim("username", username).build();
        return new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority(role)));
    }

    @Test
    void 조건이_없으면_첫_쪽_20건() throws Exception {
        mvc.perform(get("/api/tasks/closed").principal(auth("user1", "ROLE_USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(7))
                .andExpect(jsonPath("$.content[0].repo").value("Widgets"))
                .andExpect(jsonPath("$.totalElements").value(1));
        verify(service).list("user1", false, false, null, null, null, 0, 20);
        verifyNoInteractions(taskService);
    }

    @Test
    void 레포와_날짜와_쪽을_넘긴다() throws Exception {
        mvc.perform(get("/api/tasks/closed").param("repo", "Widgets").param("from", "2026-12-01").param("to", "2026-12-24")
                        .param("mine", "true").param("page", "2").param("size", "50").principal(auth("admin", "ROLE_ADMIN")))
                .andExpect(status().isOk());
        verify(service).list("admin", true, true, "Widgets",
                LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 24), 2, 50);
    }

    @Test
    void 날짜_형식이_틀리면_400() throws Exception {
        mvc.perform(get("/api/tasks/closed").param("from", "12/01/2026").principal(auth("user1", "ROLE_USER")))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @Test
    void 레포_목록() throws Exception {
        mvc.perform(get("/api/tasks/closed/repos").param("mine", "true").principal(auth("admin", "ROLE_ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].name").value("Widgets"))
                .andExpect(jsonPath("$[0].count").value(5));
        verify(service).repos("admin", true, true);
    }
}
