package com.pulseweaver.web;

import com.pulseweaver.bot.FeishuService;
import com.pulseweaver.common.ApiResponse;
import com.pulseweaver.common.CryptoService;
import com.pulseweaver.common.Json;
import com.pulseweaver.llm.LlmGateway;
import com.pulseweaver.service.AgentService;
import com.pulseweaver.service.SettingsService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class SettingsAndAgentController {
    private final SettingsService settings;
    private final LlmGateway llm;
    private final FeishuService feishuService;
    private final AgentService agentService;

    public SettingsAndAgentController(SettingsService settings, LlmGateway llm, FeishuService feishuService, AgentService agentService) {
        this.settings = settings;
        this.llm = llm;
        this.feishuService = feishuService;
        this.agentService = agentService;
    }

    @GetMapping("/settings/models")
    public ApiResponse<Map<String, Object>> getModels() { return ApiResponse.ok(settings.getModelsMasked()); }

    @PutMapping("/settings/models")
    public ApiResponse<Map<String, Object>> saveModels(@RequestBody Map<String, Object> body) {
        settings.saveModels(body);
        return ApiResponse.ok(settings.getModelsMasked());
    }

    @PostMapping("/settings/models/test")
    public ApiResponse<Map<String, Object>> testModel(@RequestBody Map<String, Object> body) {
        String slot = Json.str(body.get("slot"), "main");
        return ApiResponse.ok(llm.ping(slot));
    }

    @GetMapping("/settings/channel")
    public ApiResponse<Map<String, Object>> getChannel() {
        Map<String, Object> cfg = settings.getChannelConfig();
        Map<String, Object> masked = new LinkedHashMap<>(cfg);
        masked.put("appSecretMasked", CryptoService.mask(Json.str(cfg.get("appSecret"), "")));
        masked.put("encryptKeyMasked", CryptoService.mask(Json.str(cfg.get("encryptKey"), "")));
        masked.put("verificationTokenMasked", CryptoService.mask(Json.str(cfg.get("verificationToken"), "")));
        masked.remove("appSecret");
        masked.remove("encryptKey");
        masked.remove("verificationToken");
        masked.put("wsStatus", feishuService.status());
        return ApiResponse.ok(masked);
    }

    @PutMapping("/settings/channel")
    public ApiResponse<Map<String, Object>> saveChannel(@RequestBody Map<String, Object> body) {
        settings.saveChannelConfig(body);
        feishuService.reloadWebSocket();
        return getChannel();
    }

    @PostMapping("/settings/channel/test")
    public ApiResponse<Map<String, Object>> testChannel() {
        return ApiResponse.ok(feishuService.testCredentials());
    }

    @PostMapping("/settings/channel/reload")
    public ApiResponse<Map<String, Object>> reloadChannel() {
        feishuService.reloadWebSocket();
        return ApiResponse.ok(feishuService.status());
    }

    @GetMapping("/settings/mcp")
    public ApiResponse<Map<String, Object>> mcpInfo() {
        return ApiResponse.ok(Json.mapOf("endpoint", "/mcp", "transport", "streamable-http", "protocolVersion", "2025-06-18",
                "bearerToken", settings.getMcpToken(), "tools", agentService.mcpToolList()));
    }

    @PostMapping("/settings/mcp/rotate")
    public ApiResponse<Map<String, Object>> rotateMcp() {
        settings.rotateMcpToken();
        return mcpInfo();
    }

    @PostMapping("/agent/chat")
    public ApiResponse<Map<String, Object>> agentChat(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(agentService.chat(body));
    }

    @PostMapping("/agent/confirm")
    public ApiResponse<Map<String, Object>> agentConfirm(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(agentService.confirmAction(Json.str(body.get("token"), ""), Json.bool(body.get("approved"), true)));
    }
}
