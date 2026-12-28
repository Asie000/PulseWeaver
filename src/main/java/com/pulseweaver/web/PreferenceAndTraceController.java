package com.pulseweaver.web;

import com.pulseweaver.common.ApiResponse;
import com.pulseweaver.common.Json;
import com.pulseweaver.service.AgentService;
import com.pulseweaver.service.EvalService;
import com.pulseweaver.service.PreferenceService;
import com.pulseweaver.service.SettingsService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class PreferenceAndTraceController {
    private final PreferenceService preferenceService;
    private final SettingsService settings;
    private final AgentService agentService;
    private final EvalService evalService;

    public PreferenceAndTraceController(PreferenceService preferenceService, SettingsService settings,
                                        AgentService agentService, EvalService evalService) {
        this.preferenceService = preferenceService;
        this.settings = settings;
        this.agentService = agentService;
        this.evalService = evalService;
    }

    @GetMapping("/preferences")
    public ApiResponse<List<Map<String, Object>>> preferences(@RequestParam(required = false) String dimension) {
        return ApiResponse.ok(preferenceService.list(dimension));
    }

    @PostMapping("/preferences")
    public ApiResponse<Map<String, Object>> upsertPreference(@RequestBody Map<String, Object> body) {
        String targetKey = Json.str(body.get("targetKey"), "").trim();
        if (targetKey.isEmpty()) throw com.pulseweaver.common.ApiException.badRequest("targetKey 不能为空");
        String dimension = Json.str(body.get("dimension"), "KEYWORD").toUpperCase();
        if (!List.of("SOURCE", "TAG", "KEYWORD").contains(dimension)) {
            throw com.pulseweaver.common.ApiException.badRequest("dimension 只能是 SOURCE / TAG / KEYWORD");
        }
        double weight = Math.max(-5, Math.min(5, Json.dbl(body.get("weight"), 0)));
        return ApiResponse.ok(preferenceService.upsert(
                Json.str(body.get("userId"), "default"), dimension, targetKey, weight,
                Json.bool(body.get("isBlocked"), false), Json.bool(body.get("learned"), false)));
    }

    @DeleteMapping("/preferences/{id}")
    public ApiResponse<Map<String, Object>> deletePreference(@PathVariable long id) {
        preferenceService.delete(id);
        return ApiResponse.ok(Map.of("deleted", id));
    }

    @PostMapping("/preferences/reset-learned")
    public ApiResponse<Map<String, Object>> resetLearned() {
        return ApiResponse.ok(preferenceService.resetLearned());
    }

    @GetMapping("/preferences/rules")
    public ApiResponse<Map<String, Object>> getRules() {
        return ApiResponse.ok(settings.getFilterRules());
    }

    @PutMapping("/preferences/rules")
    public ApiResponse<Map<String, Object>> saveRules(@RequestBody Map<String, Object> body) {
        settings.saveFilterRules(body);
        return ApiResponse.ok(settings.getFilterRules());
    }

    @GetMapping("/traces")
    public ApiResponse<List<Map<String, Object>>> traces(@RequestParam(required = false) String q,
                                                         @RequestParam(defaultValue = "100") int limit) {
        return ApiResponse.ok(agentService.listTraces(q, limit));
    }

    @GetMapping("/traces/model-stats")
    public ApiResponse<Map<String, Object>> modelStats() { return ApiResponse.ok(agentService.modelStats()); }

    @GetMapping("/traces/evals")
    public ApiResponse<List<Map<String, Object>>> evalHistory() { return ApiResponse.ok(evalService.history()); }

    @PostMapping("/traces/evals/run")
    public ApiResponse<Map<String, Object>> runEval() { return ApiResponse.ok(evalService.runEvaluation()); }

    @GetMapping("/traces/{traceId}")
    public ApiResponse<Map<String, Object>> traceDetail(@PathVariable String traceId) {
        return ApiResponse.ok(agentService.getTraceDetail(traceId));
    }
}
