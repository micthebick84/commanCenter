package com.hamonsoft.netismaker.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hamonsoft.netismaker.dbmcp.DbMcpTokenService;
import com.hamonsoft.netismaker.dbmcp.DbMcpTools;
import com.hamonsoft.netismaker.dbmcp.DbWriteGate;
import com.hamonsoft.netismaker.dbmcp.DbWriteService;
import com.hamonsoft.netismaker.dbmcp.SessionDbMcpTokens;
import com.hamonsoft.netismaker.dto.InterviewClaimResponse.DbConnectionRef;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.WriteClassification;
import com.hamonsoft.netismaker.service.DbConnectionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 디자인·구현 단계 DB MCP (스펙 2026-10-14 §6.1). MCP Streamable HTTP의 stateless JSON 응답만 — SSE·세션 id 없음.
 * 인증은 Authorization: Bearer <작업 토큰> 하나(워커 API 키 아님). 보안 체인에서는 permitAll(SecurityConfig).
 * ⚠️ 접속정보(평문 비밀번호)와 결과값을 로그로 남기지 않는다 — 감사 로그는 메타데이터만.
 * 구현 단계 쓰기(스펙 2026-11-03 §6.1): 토큰의 쓰기 허가와 판정(DbWriteGate)이 둘 다 참인 연결만 tools/list에 execute를 싣고,
 * execute 호출은 DbWriteService가 같은 판정을 다시 해 실행·승인 대기·거부한다. 승인 대기는 도구 오류가 아니다.
 */
@RestController
@RequestMapping("/mcp/db")
@Profile("api")
public class DbMcpController {

    private static final Logger log = LoggerFactory.getLogger(DbMcpController.class);
    static final String DEFAULT_PROTOCOL = "2025-06-18";
    private static final Set<String> KNOWN_PROTOCOLS = Set.of("2025-06-18", "2025-03-26", "2024-11-05");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final DbMcpTokenService tokens;
    private final DbConnectionService dbConnections;
    private final DbMcpTools tools;
    private final DbWriteGate writeGate;
    private final DbWriteService writes;
    private final SessionDbMcpTokens sessionTokens;

    /** 작업 토큰만 쓰는 호출처(시험)용 — 세션 토큰 경로는 꺼진다(인증이 항상 비어 401). */
    public DbMcpController(DbMcpTokenService tokens, DbConnectionService dbConnections, DbMcpTools tools,
                           DbWriteGate writeGate, DbWriteService writes) {
        this(tokens, dbConnections, tools, writeGate, writes, null);
    }

    @Autowired
    public DbMcpController(DbMcpTokenService tokens, DbConnectionService dbConnections, DbMcpTools tools,
                           DbWriteGate writeGate, DbWriteService writes, SessionDbMcpTokens sessionTokens) {
        this.sessionTokens = sessionTokens;
        this.tokens = tokens;
        this.dbConnections = dbConnections;
        this.tools = tools;
        this.writeGate = writeGate;
        this.writes = writes;
    }

    @PostMapping("/{connectionId}")
    public ResponseEntity<Object> handle(@PathVariable long connectionId,
                                         @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
                                         @RequestBody JsonNode body) {
        String token = bearer(authorization);
        Optional<DbMcpTokenService.TokenAuth> auth = tokens.authenticateWithGrant(token);
        // 작업 토큰이 아니면 세션 단위 토큰(다른 PC의 인터뷰 서비스, 스펙 2026-12-18 §5.7)을 본다 — 읽기 전용 경로
        Optional<InterviewSession> session = auth.isPresent() || sessionTokens == null
                ? Optional.empty() : sessionTokens.authenticate(token);
        if (auth.isEmpty() && session.isEmpty()) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        List<Long> ids = auth.isPresent() ? auth.get().task().getDbConnectionIds() : session.get().getDbConnectionIds();
        boolean selected = ids != null && ids.stream().anyMatch(n -> n != null && ((Number) n).longValue() == connectionId);
        if (!selected) return ResponseEntity.notFound().build();
        if (body == null || !body.isObject()) {
            return ResponseEntity.badRequest().body(error(null, -32600, "Invalid Request"));
        }
        JsonNode id = body.get("id");
        String method = body.path("method").asText("");
        if (id == null || id.isNull()) return ResponseEntity.accepted().build(); // notification

        Object result = switch (method) {
            case "initialize" -> initialize(connectionId, body.path("params").path("protocolVersion").asText(""));
            case "ping" -> Map.of();
            case "tools/list" -> Map.of("tools", tools.toolDefinitions(labelOf(connectionId),
                    auth.isPresent() && writable(auth.get(), connectionId)));
            case "tools/call" -> auth.isPresent()
                    ? callTool(auth.get(), connectionId, body.path("params"))
                    : callSessionTool(session.get(), connectionId, body.path("params"));
            default -> null;
        };
        if (result == null) return ResponseEntity.ok(error(id, -32601, "Method not found: " + method));
        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("jsonrpc", "2.0");
        ok.put("id", id);
        ok.put("result", result);
        return ResponseEntity.ok(ok);
    }

    @RequestMapping(value = "/{connectionId}", method = {RequestMethod.GET, RequestMethod.DELETE})
    public ResponseEntity<Void> notAllowed() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).header(HttpHeaders.ALLOW, "POST").build();
    }

    private Map<String, Object> initialize(long connectionId, String requested) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("protocolVersion", KNOWN_PROTOCOLS.contains(requested) ? requested : DEFAULT_PROTOCOL);
        r.put("capabilities", Map.of("tools", Map.of()));
        r.put("serverInfo", Map.of("name", "netismaker-db-" + connectionId, "version", "1.0.0"));
        return r;
    }

    private String labelOf(long connectionId) {
        DbConnectionService.ClaimDb db = dbConnections.resolveForClaim(List.of(connectionId));
        return db.refs().isEmpty() ? "DB #" + connectionId : db.refs().get(0).label();
    }

    /**
     * 쓰기 도구를 보일지(스펙 2026-11-03 §6.1) — 토큰 발급 때 쓰기가 허가됐고(조건 6) 지금 조건 1~5가 참일 때.
     * execute 호출도 같은 판정을 서버에서 다시 한다(DbWriteService) — 목록에 없는 도구를 직접 불러도 거부·기록된다.
     */
    private boolean writable(DbMcpTokenService.TokenAuth auth, long connectionId) {
        return auth.writeGranted() && writeGate.check(auth.task(), true, connectionId).allowed();
    }

    private Map<String, Object> callTool(DbMcpTokenService.TokenAuth auth, long connectionId, JsonNode params) {
        Task task = auth.task();
        String name = params.path("name").asText("");
        @SuppressWarnings("unchecked")
        Map<String, Object> args = params.path("arguments").isObject()
                ? JSON.convertValue(params.path("arguments"), Map.class) : Map.of();
        long start = System.currentTimeMillis();
        Object sql = args.get("sql");
        DbMcpTools.ToolResult r;
        if ("execute".equals(name)) {
            DbWriteService.ExecuteResult x = writes.execute(task, auth.writeGranted(), connectionId,
                    sql instanceof String text ? text : null);
            boolean failed = x.classification() == WriteClassification.REJECTED
                    || x.classification() == WriteClassification.FAILED;
            r = new DbMcpTools.ToolResult(DbMcpTools.formatWriteResult(x), failed);
        } else {
            r = readTool(connectionId, name, args);
        }
        log.info("db-mcp task={} conn={} tool={} sql={} error={} chars={} ms={}", task.getId(), connectionId,
                logSafe(name, 100), sql instanceof String s ? logSafe(s, 200) : "-",
                r.isError(), r.text().length(), System.currentTimeMillis() - start);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("content", List.of(Map.of("type", "text", "text", r.text())));
        out.put("isError", r.isError());
        return out;
    }

    /** 세션 토큰 호출 — 읽기 도구만. execute는 실행기를 부르지 않고 오류 결과로 거절한다(스펙 2026-12-18 §5.7). */
    private Map<String, Object> callSessionTool(InterviewSession session, long connectionId, JsonNode params) {
        String name = params.path("name").asText("");
        @SuppressWarnings("unchecked")
        Map<String, Object> args = params.path("arguments").isObject()
                ? JSON.convertValue(params.path("arguments"), Map.class) : Map.of();
        long start = System.currentTimeMillis();
        Object sql = args.get("sql");
        DbMcpTools.ToolResult r = "execute".equals(name)
                ? new DbMcpTools.ToolResult("읽기 전용 도구입니다", true)
                : readTool(connectionId, name, args);
        log.info("db-mcp session={} conn={} tool={} sql={} error={} chars={} ms={}", session.getId(), connectionId,
                logSafe(name, 100), sql instanceof String s ? logSafe(s, 200) : "-",
                r.isError(), r.text().length(), System.currentTimeMillis() - start);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("content", List.of(Map.of("type", "text", "text", r.text())));
        out.put("isError", r.isError());
        return out;
    }

    /** 읽기 도구(query·list_tables·describe_table) — 읽기 경로는 지금 그대로(READ ONLY + ROLLBACK). */
    private DbMcpTools.ToolResult readTool(long connectionId, String name, Map<String, Object> args) {
        DbConnectionService.ClaimDb db = dbConnections.resolveForClaim(List.of(connectionId));
        if (db.refs().isEmpty()) {
            return new DbMcpTools.ToolResult(db.notices().isEmpty()
                    ? "DB 연결 #" + connectionId + "를 사용할 수 없습니다" : String.join(" / ", db.notices()), true);
        }
        DbConnectionRef ref = db.refs().get(0);
        return tools.call(ref, name, args);
    }

    /** 감사 로그용 — 앞 max자만, CR/LF 등 제어문자(C0·C1)와 유니코드 줄 구분자는 공백으로(로그 줄 위조 방지). */
    static String logSafe(String s, int max) {
        String head = s.length() > max ? s.substring(0, max) + "…" : s;
        return head.replaceAll("[\\p{Cc}\\u2028\\u2029]", " ");
    }

    private static Map<String, Object> error(JsonNode id, int code, String message) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("jsonrpc", "2.0");
        e.put("id", id);
        e.put("error", Map.of("code", code, "message", message));
        return e;
    }

    private static String bearer(String auth) {
        if (auth == null) return null;
        String a = auth.strip();
        return a.regionMatches(true, 0, "Bearer ", 0, 7) ? a.substring(7).strip() : null;
    }
}
