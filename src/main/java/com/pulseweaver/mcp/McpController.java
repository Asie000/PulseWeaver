package com.pulseweaver.mcp;

import com.pulseweaver.common.Json;
import com.pulseweaver.service.AgentService;
import com.pulseweaver.service.SettingsService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Standard Model Context Protocol (MCP) Streamable HTTP endpoint at /mcp.
 * JSON-RPC 2.0: initialize, ping, tools/list, tools/call, notifications/*.
 * Tool schemas and execution are bridged from Spring AI 2 ToolCallbacks (see AgentService).
 */
@RestController
@RequestMapping("/mcp")
public class McpController {
    private final AgentService agentService;
    private final SettingsService settings;
    private final com.github.benmanes.caffeine.cache.Cache<String, Long> sessions = com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
            .expireAfterAccess(30, TimeUnit.MINUTES).maximumSize(10_000).build();

    public McpController(AgentService agentService, SettingsService settings) {
        this.agentService = agentService;
        this.settings = settings;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> info(@RequestHeader(value = "Authorization", required = false) String auth) {
        if (!authorized(auth)) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Unauthorized"));
        return ResponseEntity.ok(Map.of("name", "pulseweaver-mcp-server", "version", "1.0.0",
                "protocolVersion", "2025-06-18", "transport", "streamable-http", "tools", agentService.mcpToolList()));
    }

    @PostMapping
    public ResponseEntity<Object> handle(@RequestBody Object body,
                                         @RequestHeader(value = "Authorization", required = false) String auth,
                                         @RequestHeader(value = "Mcp-Session-Id", required = false) String sessionId) {
        if (!authorized(auth)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .header("WWW-Authenticate", "Bearer realm=\"pulseweaver-mcp\"")
                    .body(Map.of("jsonrpc", "2.0", "error", Map.of("code", -32001, "message", "Unauthorized")));
        }
        // Maintain a stable session id: issue on initialize (reusing a valid client-supplied one), echo on subsequent calls.
        boolean isInit = isInitialize(body);
        String activeSession = null;
        if (isInit) {
            activeSession = (sessionId != null && !sessionId.isBlank() && sessionId.length() <= 128)
                    ? sessionId : UUID.randomUUID().toString();
            sessions.put(activeSession, System.currentTimeMillis());
        } else if (sessionId != null && !sessionId.isBlank() && sessionId.length() <= 128) {
            activeSession = sessionId;
            sessions.put(activeSession, System.currentTimeMillis());
        }

        if (body instanceof List<?> batch) {
            List<Object> responses = new ArrayList<>();
            for (Object item : batch) {
                Object r = process(item);
                if (r != null) responses.add(r);
            }
            if (responses.isEmpty()) return accepted(activeSession);
            return okWithSession(responses, activeSession);
        }
        Object resp = process(body);
        if (resp == null) return accepted(activeSession);
        return okWithSession(resp, activeSession);
    }

    private ResponseEntity<Object> accepted(String sessionId) {
        ResponseEntity.BodyBuilder b = ResponseEntity.accepted();
        if (sessionId != null) b.header("Mcp-Session-Id", sessionId);
        return b.build();
    }

    private ResponseEntity<Object> okWithSession(Object payload, String sessionId) {
        ResponseEntity.BodyBuilder b = ResponseEntity.ok().contentType(org.springframework.http.MediaType.APPLICATION_JSON);
        if (sessionId != null) b.header("Mcp-Session-Id", sessionId);
        return b.body(payload);
    }

    private boolean isInitialize(Object body) {
        if (body instanceof Map<?, ?> m) return "initialize".equals(Json.str(m.get("method"), ""));
        if (body instanceof List<?> list) {
            for (Object o : list) if (isInitialize(o)) return true;
        }
        return false;
    }

    private Object process(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) return error(null, -32600, "Invalid Request");
        Map<String, Object> req = Json.safeMap(map);
        String method = Json.str(req.get("method"), "");
        Object id = req.get("id");
        Map<String, Object> params = Json.safeMap(req.get("params"));

        if (method.startsWith("notifications/")) return null;

        Object result;
        switch (method) {
            case "initialize" -> {
                String requested = Json.str(params.get("protocolVersion"), "2025-06-18");
                String negotiated = List.of("2025-06-18", "2025-03-26", "2024-11-05").contains(requested) ? requested : "2025-06-18";
                result = Map.of(
                        "protocolVersion", negotiated,
                        "capabilities", Map.of("tools", Map.of("listChanged", false)),
                        "serverInfo", Map.of("name", "pulseweaver-mcp-server", "version", "1.0.0"));
            }
            case "ping" -> result = Map.of();
            case "tools/list" -> result = Map.of("tools", agentService.mcpToolList());
            case "tools/call" -> {
                String toolName = Json.str(params.get("name"), "");
                Map<String, Object> arguments = Json.safeMap(params.get("arguments"));
                try {
                    String out = agentService.callToolDirect(toolName, arguments);
                    result = Map.of("content", List.of(Map.of("type", "text", "text", out)), "isError", false);
                } catch (Exception e) {
                    result = Map.of("content", List.of(Map.of("type", "text", "text", String.valueOf(e.getMessage()))), "isError", true);
                }
            }
            default -> { return error(id, -32601, "Method not found: " + method); }
        }
        Map<String, Object> resp = new java.util.LinkedHashMap<>();
        resp.put("jsonrpc", "2.0");
        resp.put("id", id);
        resp.put("result", result);
        return resp;
    }

    private Map<String, Object> error(Object id, int code, String message) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("error", Map.of("code", code, "message", message));
        return m;
    }

    private boolean authorized(String auth) {
        if (auth == null || !auth.startsWith("Bearer ")) return false;
        String token = auth.substring(7).trim();
        return !token.isEmpty() && java.security.MessageDigest.isEqual(
                token.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                settings.getMcpToken().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
}
