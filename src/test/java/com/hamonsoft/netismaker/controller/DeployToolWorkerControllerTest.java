package com.hamonsoft.netismaker.controller;

import com.hamonsoft.netismaker.dto.DeployToolRequest;
import com.hamonsoft.netismaker.dto.DeployToolResponse;
import com.hamonsoft.netismaker.service.DeployToolService;
import com.hamonsoft.netismaker.service.GlobalExceptionHandler;
import com.hamonsoft.netismaker.service.TaskException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 배포 작업 도구 워커 경로 — 경로·쿼리·바디가 서비스로 그대로 가고, 응답은 {ok, text, truncated}, 서비스의 TaskException은
 * 공통 오류 형식의 4xx로 나간다. 워커 키 인증(@PreAuthorize)은 standalone MockMvc가 보지 않는다 — 다른 /worker/** 경로와 같은 체인이다.
 */
class DeployToolWorkerControllerTest {

    private final DeployToolService service = mock(DeployToolService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new DeployToolWorkerController(service))
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    @Test
    void 경로와_바디를_서비스로_넘기고_결과를_돌려준다() throws Exception {
        DeployToolRequest req = new DeployToolRequest("logs", 50, "10m", true, null, null);
        when(service.run(5L, "w1", null, 12L, req)).thenReturn(new DeployToolResponse(true, "line", true));

        mvc.perform(post("/worker/interviews/5/deploy-tools/12").param("workerId", "w1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tool\":\"logs\",\"tail\":50,\"since\":\"10m\",\"timestamps\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.text").value("line"))
                .andExpect(jsonPath("$.truncated").value(true));

        verify(service).run(5L, "w1", null, 12L, req);
    }

    @Test
    void 도구_결과의_실패는_200_ok_false() throws Exception {
        when(service.run(eq(5L), eq("w1"), any(), eq(12L), any()))
                .thenReturn(new DeployToolResponse(false, "지금은 볼 수 없는 작업입니다: #12", false));

        mvc.perform(post("/worker/interviews/5/deploy-tools/12").param("workerId", "w1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"tool\":\"status\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.text").value("지금은 볼 수 없는 작업입니다: #12"));
    }

    @Test
    void 세션이_틀리면_4xx() throws Exception {
        expectStatus(new TaskException(HttpStatus.NOT_FOUND, "질문 세션을 찾을 수 없습니다"), 404);
        expectStatus(TaskException.conflict("다른 워커가 잡은 인터뷰입니다 (소유: w2)"), 409);
        expectStatus(TaskException.tooManyRequests("배포 작업 도구 동시 실행이 많습니다"), 429);
        expectStatus(new TaskException(HttpStatus.BAD_REQUEST, "tool은 status·logs·http_get 중 하나여야 합니다"), 400);
    }

    @Test
    void workerId가_없으면_서비스를_부르지_않는다() throws Exception {
        mvc.perform(post("/worker/interviews/5/deploy-tools/12")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"tool\":\"status\"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    private void expectStatus(TaskException e, int code) throws Exception {
        doThrow(e).when(service).run(anyLong(), anyString(), any(), anyLong(), any()); // when(...)은 앞 스텁의 예외를 던진다
        mvc.perform(post("/worker/interviews/5/deploy-tools/12").param("workerId", "w1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"tool\":\"status\"}"))
                .andExpect(status().is(code))
                .andExpect(jsonPath("$.message").value(e.getMessage()));
    }
}
