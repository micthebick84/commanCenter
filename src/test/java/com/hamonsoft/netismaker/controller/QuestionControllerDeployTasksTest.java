package com.hamonsoft.netismaker.controller;

import com.hamonsoft.netismaker.dto.DeployTaskListResponse;
import com.hamonsoft.netismaker.service.InterviewStreamService;
import com.hamonsoft.netismaker.service.QuestionDeployTaskService;
import com.hamonsoft.netismaker.service.QuestionService;
import com.hamonsoft.netismaker.service.TaskException;
import com.hamonsoft.netismaker.service.route.QuestionRouteService;
import com.hamonsoft.netismaker.service.suggest.QuestionSuggestService;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.http.HttpStatus;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 배포 작업 목록 두 경로: 새 질문용은 보는 사람 기준, 대화용은 세션 기준(서비스가 정한다). */
class QuestionControllerDeployTasksTest {

    private final QuestionDeployTaskService deploy = mock(QuestionDeployTaskService.class);
    private final QuestionController controller = new QuestionController(mock(QuestionService.class),
            mock(InterviewStreamService.class), mock(QuestionRouteService.class), mock(QuestionSuggestService.class));
    private final MockMvc mvc;

    QuestionControllerDeployTasksTest() {
        controller.setDeployTaskService(deploy);
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    private static JwtAuthenticationToken user(String name, boolean admin) {
        return new JwtAuthenticationToken(Jwt.withTokenValue("t").header("alg", "none").claim("username", name).build(),
                admin ? List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN")) : List.of());
    }

    @Test
    void 새_질문용_목록은_id_경로로_가지_않고_보는_사람_기준() throws Exception {
        when(deploy.list(7L, "user1", false)).thenReturn(new DeployTaskListResponse(true, List.of()));

        mvc.perform(get("/api/questions/deploy-tasks").param("repoCatalogId", "7").principal(user("user1", false)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true));

        verify(deploy).list(7L, "user1", false);
        verifyNoMoreInteractions(deploy);
    }

    @Test
    void 대화용_목록은_세션_경로로_보는_사람과_관리자_여부를_넘긴다() throws Exception {
        when(deploy.listForSession(5L, "boss", true)).thenReturn(new DeployTaskListResponse(true, List.of()));

        mvc.perform(get("/api/questions/5/deploy-tasks").principal(user("boss", true)))
                .andExpect(status().isOk());

        verify(deploy).listForSession(5L, "boss", true);
    }

    @Test
    void 볼_권한_오류는_그대로_올라간다() {
        when(deploy.listForSession(5L, "other", false)).thenThrow(TaskException.forbidden());
        try {
            controller.sessionDeployTasks(5L, user("other", false));
            org.junit.jupiter.api.Assertions.fail("403 예상");
        } catch (TaskException e) {
            assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        }
    }

    @Test
    void 서비스가_없는_구성은_꺼짐으로_답한다() {
        QuestionController bare = new QuestionController(mock(QuestionService.class), mock(InterviewStreamService.class),
                mock(QuestionRouteService.class), mock(QuestionSuggestService.class));
        assertThat(bare.deployTasks(7L, user("u", false)).enabled()).isFalse();
    }
}
