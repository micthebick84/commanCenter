package com.hamonsoft.netismaker.controller;

import com.hamonsoft.netismaker.dbmcp.DbMcpTokenService;
import com.hamonsoft.netismaker.dbmcp.DbMcpTools;
import com.hamonsoft.netismaker.dbmcp.DbWriteGate;
import com.hamonsoft.netismaker.dbmcp.DbWriteService;
import com.hamonsoft.netismaker.dbmcp.SessionDbMcpTokens;
import com.hamonsoft.netismaker.dto.InterviewClaimResponse.DbConnectionRef;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.service.DbConnectionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 세션 단위 토큰으로 DB MCP를 부르는 경로 (스펙 2026-12-18 §5.7) — 읽기 전용, 세션이 고른 연결만. */
class DbMcpControllerSessionTokenTest {

    private final DbMcpTokenService taskTokens = mock(DbMcpTokenService.class);
    private final SessionDbMcpTokens sessionTokens = mock(SessionDbMcpTokens.class);
    private final DbConnectionService db = mock(DbConnectionService.class);
    private final DbMcpTools tools = mock(DbMcpTools.class);
    private final DbWriteGate gate = mock(DbWriteGate.class);
    private final DbWriteService writes = mock(DbWriteService.class);
    private MockMvc mvc;
    private final DbConnectionRef ref =
            new DbConnectionRef("db-12", "운영 (MySQL)", "MYSQL", "h", 3306, "app", "u", "pw");

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(
                new DbMcpController(taskTokens, db, tools, gate, writes, sessionTokens)).build();
        InterviewSession s = InterviewSession.createQuestion("a/b", "main", "t", "q", "user1", new ArrayList<>(),
                "claude-sonnet-5", "medium");
        ReflectionTestUtils.setField(s, "id", 7L);
        s.setDbConnectionIds(new ArrayList<>(List.of(12L)));
        when(taskTokens.authenticateWithGrant(anyString())).thenReturn(Optional.empty());
        when(sessionTokens.authenticate("sess")).thenReturn(Optional.of(s));
        when(sessionTokens.authenticate("bad")).thenReturn(Optional.empty());
        when(db.resolveForClaim(List.of(12L))).thenReturn(new DbConnectionService.ClaimDb(List.of(ref), List.of()));
    }

    private ResultActions rpc(String token, long conn, String body) throws Exception {
        var req = post("/mcp/db/" + conn).contentType(MediaType.APPLICATION_JSON).content(body);
        if (token != null) req.header("Authorization", "Bearer " + token);
        return mvc.perform(req);
    }

    @Test
    void tools_list_is_read_only() throws Exception {
        when(tools.toolDefinitions("운영 (MySQL)", false)).thenReturn(List.of(
                Map.of("name", "query"), Map.of("name", "list_tables"), Map.of("name", "describe_table")));

        rpc("sess", 12, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.tools[0].name").value("query"))
                .andExpect(jsonPath("$.result.tools[1].name").value("list_tables"))
                .andExpect(jsonPath("$.result.tools[2].name").value("describe_table"))
                .andExpect(jsonPath("$.result.tools.length()").value(3));
        verify(tools).toolDefinitions("운영 (MySQL)", false);
        verify(tools, never()).toolDefinitions(anyString(), eq(true));
    }

    @Test
    void execute_is_refused_without_calling_the_executor() throws Exception {
        rpc("sess", 12, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"execute\",\"arguments\":{\"sql\":\"DROP TABLE t\"}}}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(true))
                .andExpect(jsonPath("$.result.content[0].text").value("읽기 전용 도구입니다"));
        verifyNoInteractions(writes);
        verify(tools, never()).call(any(), any(), any());
    }

    @Test
    void read_tools_go_through_the_normal_read_path() throws Exception {
        when(tools.call(eq(ref), eq("query"), anyMap())).thenReturn(new DbMcpTools.ToolResult("{\"rows\":[]}", false));

        rpc("sess", 12, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"query\",\"arguments\":{\"sql\":\"SELECT 1\"}}}")
                .andExpect(jsonPath("$.result.content[0].text").value("{\"rows\":[]}"))
                .andExpect(jsonPath("$.result.isError").value(false));
        verifyNoInteractions(writes);
    }

    @Test
    void a_connection_the_session_did_not_choose_is_404() throws Exception {
        rpc("sess", 99, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}").andExpect(status().isNotFound());
        verify(db, never()).resolveForClaim(any());
    }

    @Test
    void an_unknown_session_token_is_401() throws Exception {
        rpc("bad", 12, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}").andExpect(status().isUnauthorized());
        rpc(null, 12, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}").andExpect(status().isUnauthorized());
    }

    @Test
    void the_task_token_path_is_tried_first_and_unchanged() throws Exception {
        var t = com.hamonsoft.netismaker.entity.Task.create("a/b", "main", "t", "d", "user1", 3, List.of(), null, null);
        t.setDbConnectionIds(new ArrayList<>(List.of(12L)));
        when(taskTokens.authenticateWithGrant("task")).thenReturn(Optional.of(new DbMcpTokenService.TokenAuth(t, false)));

        rpc("task", 12, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}").andExpect(status().isOk());
        verifyNoInteractions(sessionTokens);
    }
}
