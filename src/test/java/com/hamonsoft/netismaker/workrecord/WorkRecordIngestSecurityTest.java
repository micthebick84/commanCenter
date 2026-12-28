package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.config.CorsConfig;
import com.hamonsoft.netismaker.config.SecurityConfig;
import com.hamonsoft.netismaker.config.WorkerApiKeyFilter;
import com.hamonsoft.netismaker.controller.WorkRecordDeviceController;
import com.hamonsoft.netismaker.entity.WorkRecordDevice;
import com.hamonsoft.netismaker.repository.WorkRecordDeviceRepository;
import com.hamonsoft.netismaker.service.UserProvisioner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {WorkRecordDeviceController.class, WorkRecordIngestSecurityTest.ProbeController.class})
@Import({SecurityConfig.class, CorsConfig.class, WorkerApiKeyFilter.class,
        WorkRecordConfig.class, WorkRecordSecurityConfig.class, WorkRecordDeviceService.class,
        WorkRecordIngestSecurityTest.ProbeController.class})
@AutoConfigureMockMvc
class WorkRecordIngestSecurityTest {

    private static final String URL = "/api/work-records/ingest/v1/probe";
    private static final String ADMIN_URL = "/api/admin/work-record-devices";
    private static final String TOKEN = "swr_" + "a".repeat(43);

    /** 진짜 받는 주소 대신 — 체인이 붙인 신원을 그대로 돌려준다. */
    @RestController
    static class ProbeController {
        @PostMapping(URL)
        DevicePrincipal probe(@AuthenticationPrincipal DevicePrincipal who) {
            return who;
        }
    }

    @Autowired private MockMvc mvc;

    @MockBean private JwtDecoder jwtDecoder;
    @MockBean private UserProvisioner userProvisioner;
    @MockBean private WorkRecordDeviceRepository devices;
    @MockBean private JdbcTemplate jdbc;
    @MockBean private WorkRecordProperties properties;

    @BeforeEach
    void setUp() {
        when(properties.enabled()).thenReturn(true);
        when(jwtDecoder.decode(anyString())).thenThrow(new BadJwtException("JWT가 아님"));
    }

    private WorkRecordDevice registered(long id, String token) {
        WorkRecordDevice d = WorkRecordDevice.create("owner1", "pc-1", WorkRecordDeviceService.sha256Hex(token),
                OffsetDateTime.parse("2026-12-26T10:00:00+09:00"));
        ReflectionTestUtils.setField(d, "id", id);
        when(devices.findByTokenHash(WorkRecordDeviceService.sha256Hex(token))).thenReturn(Optional.of(d));
        return d;
    }

    private ResultActions send(String token) throws Exception {
        return mvc.perform(post(URL).header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
    }

    /** 수신 문지기가 거절했다는 확인 — JWT 체인도 401을 주므로 본문과 JWT 해석이 없었는지까지 본다. */
    private void refused(ResultActions result) throws Exception {
        result.andExpect(status().isUnauthorized()).andExpect(jsonPath("$.message").value("Unauthorized"));
        verifyNoInteractions(jwtDecoder);
    }

    private static RequestPostProcessor as(String username, String role) {
        return jwt().jwt(b -> b.claim("username", username).claim("authorities", List.of(role)))
                .authorities(new SimpleGrantedAuthority(role));
    }

    @Test
    void 토큰이_없으면_401() throws Exception {
        refused(mvc.perform(post(URL)));
    }

    @Test
    void 틀린_토큰은_401() throws Exception {
        registered(1, TOKEN);
        refused(send("swr_" + "b".repeat(43)));
    }

    @Test
    void 폐기한_토큰은_401() throws Exception {
        registered(2, TOKEN).setRevokedAt(OffsetDateTime.parse("2026-12-26T11:00:00+09:00"));
        refused(send(TOKEN));
    }

    @Test
    void 주소_쿼리의_토큰은_받지_않는다() throws Exception {
        registered(3, TOKEN);
        refused(mvc.perform(post(URL).queryParam("access_token", TOKEN)));
    }

    @Test
    void 맞는_토큰은_200이고_주인은_토큰의_사용자() throws Exception {
        registered(4, TOKEN);
        send(TOKEN).andExpect(status().isOk())
                .andExpect(jsonPath("$.deviceId").value(4))
                .andExpect(jsonPath("$.userId").value("owner1"))
                .andExpect(jsonPath("$.pcName").value("pc-1"));
        verifyNoInteractions(jwtDecoder, userProvisioner);
    }

    @Test
    void 기기_토큰으로_다른_api는_401() throws Exception {
        registered(5, TOKEN);
        mvc.perform(get("/api/tasks").header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(ADMIN_URL).header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void JWT로_수신_주소는_401() throws Exception {
        refused(send("header.payload.signature"));
        verifyNoInteractions(jwtDecoder, userProvisioner);
    }

    @Test
    void 번째_61_요청은_429() throws Exception {
        // 한도 기록은 컨텍스트에 남으므로 다른 시험과 겹치지 않는 기기 번호를 쓴다
        registered(61, TOKEN);
        for (int i = 0; i < 60; i++) send(TOKEN).andExpect(status().isOk());
        send(TOKEN).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.message").value("Too Many Requests"));
    }

    @Test
    void 일반_사용자는_관리_API_403() throws Exception {
        mvc.perform(get(ADMIN_URL).with(as("u", "ROLE_USER"))).andExpect(status().isForbidden());
        mvc.perform(post(ADMIN_URL).with(as("u", "ROLE_USER")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"pcName\":\"pc-1\"}")).andExpect(status().isForbidden());
        mvc.perform(delete(ADMIN_URL + "/1").with(as("u", "ROLE_USER"))).andExpect(status().isForbidden());
        verifyNoInteractions(devices, jdbc);
    }

    @Test
    void 관리자는_발급_201() throws Exception {
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq("boss"))).thenReturn(1);
        when(devices.save(any())).thenAnswer(i -> {
            ReflectionTestUtils.setField((Object) i.getArgument(0), "id", 9L);
            return i.getArgument(0);
        });

        mvc.perform(post(ADMIN_URL).with(as("boss", "ROLE_ADMIN")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pcName\":\"pc-1\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(9))
                .andExpect(jsonPath("$.pcName").value("pc-1"))
                .andExpect(jsonPath("$.token").value(startsWith("swr_")));
    }

    @Test
    void 관리자는_목록을_보고_폐기한다() throws Exception {
        WorkRecordDevice d = registered(7, TOKEN);
        when(devices.findAll(any(org.springframework.data.domain.Sort.class))).thenReturn(List.of(d));
        when(devices.findById(7L)).thenReturn(Optional.of(d));

        mvc.perform(get(ADMIN_URL).with(as("boss", "ROLE_ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].userId").value("owner1"))
                .andExpect(jsonPath("$[0].revoked").value(false))
                .andExpect(jsonPath("$[0].tokenHash").doesNotExist())
                .andExpect(jsonPath("$[0].token").doesNotExist());
        mvc.perform(delete(ADMIN_URL + "/7").with(as("boss", "ROLE_ADMIN")))
                .andExpect(status().isNoContent())
                .andExpect(content().string(""));
        send(TOKEN).andExpect(status().isUnauthorized());
    }

    @Test
    void 꺼져_있으면_토큰이_맞아도_404() throws Exception {
        when(properties.enabled()).thenReturn(false);
        registered(1, TOKEN);

        send(TOKEN).andExpect(status().isNotFound()).andExpect(jsonPath("$.message").value("Not Found"));
        mvc.perform(post(URL)).andExpect(status().isNotFound());
        verifyNoInteractions(devices);
    }
}
