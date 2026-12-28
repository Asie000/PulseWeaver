package com.pulseweaver.service;

import com.pulseweaver.bot.SsrfGuard;
import com.pulseweaver.common.ApiException;
import com.pulseweaver.common.CryptoService;
import com.pulseweaver.common.Json;
import com.pulseweaver.config.PulseProperties;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class SettingsService {
    public static final List<String> MODEL_SLOTS = List.of("fast", "main", "fallback", "embedding");

    private final ConfigService configService;
    private final PulseProperties props;

    public SettingsService(ConfigService configService, PulseProperties props) {
        this.configService = configService;
        this.props = props;
    }

    public Map<String, Object> modelDefaults(String slot) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("baseUrl", slot.equals("embedding") ? "https://api.openai.com/v1" : "https://api.openai.com/v1");
        m.put("model", switch (slot) {
            case "fast" -> "gpt-4.1-mini";
            case "main" -> "gpt-4.1";
            case "fallback" -> "deepseek-chat";
            default -> "text-embedding-3-small";
        });
        m.put("apiKey", "");
        m.put("timeoutSeconds", slot.equals("embedding") ? 20 : 45);
        m.put("inputPricePerMillion", slot.equals("main") ? 8.0 : 0.8);
        m.put("outputPricePerMillion", slot.equals("main") ? 24.0 : 2.0);
        return m;
    }

    public Map<String, Object> getModelConfig(String slot) {
        return configService.getMap("model." + slot, modelDefaults(slot));
    }

    public Map<String, Object> getModelsMasked() {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String slot : MODEL_SLOTS) {
            Map<String, Object> cfg = getModelConfig(slot);
            String key = Json.str(cfg.get("apiKey"), "");
            Map<String, Object> copy = new LinkedHashMap<>(cfg);
            copy.put("apiKeyMasked", CryptoService.mask(key));
            copy.put("hasApiKey", !key.isBlank());
            copy.remove("apiKey");
            result.put(slot, copy);
        }
        result.put("budget", getBudgetPolicy());
        result.put("usage", getTodayUsage());
        return result;
    }

    public void saveModels(Map<String, Object> body) {
        for (String slot : MODEL_SLOTS) {
            Object v = body.get(slot);
            if (!(v instanceof Map<?, ?> incomingRaw)) continue;
            Map<String, Object> incoming = Json.safeMap(incomingRaw);
            Map<String, Object> merged = getModelConfig(slot);
            for (String field : List.of("baseUrl", "model", "timeoutSeconds", "inputPricePerMillion", "outputPricePerMillion")) {
                if (incoming.containsKey(field) && incoming.get(field) != null) merged.put(field, incoming.get(field));
            }
            Object apiKey = incoming.get("apiKey");
            if (apiKey != null && !apiKey.toString().isBlank() && !CryptoService.isMasked(apiKey.toString())) {
                merged.put("apiKey", apiKey.toString().trim());
            }
            String baseUrl = Json.str(merged.get("baseUrl"), "").trim();
            if (baseUrl.isBlank()) throw ApiException.badRequest(slot + " 模型 baseUrl 不能为空");
            try {
                URI u = URI.create(baseUrl);
                if (u.getScheme() == null || (!u.getScheme().equalsIgnoreCase("http") && !u.getScheme().equalsIgnoreCase("https"))
                        || u.getHost() == null || u.getHost().isBlank()) {
                    throw ApiException.badRequest(slot + " 模型 baseUrl 必须是合法的 http/https 地址: " + baseUrl);
                }
                SsrfGuard.assertStaticSafeUrl(baseUrl, props.isSsrfAllowPrivate());
            } catch (ApiException ae) {
                throw ae;
            } catch (Exception e) {
                throw ApiException.badRequest(slot + " 模型 baseUrl 不合法或被安全策略拦截: " + e.getMessage());
            }
            merged.put("baseUrl", baseUrl);
            int timeoutSec = Json.integer(merged.get("timeoutSeconds"), 45);
            if (timeoutSec < 3 || timeoutSec > 600) throw ApiException.badRequest(slot + " 超时时间必须在 3~600 秒之间");
            merged.put("timeoutSeconds", timeoutSec);
            double inPrice = Json.dbl(merged.get("inputPricePerMillion"), -1);
            double outPrice = Json.dbl(merged.get("outputPricePerMillion"), -1);
            if (Double.isNaN(inPrice) || inPrice < 0 || Double.isNaN(outPrice) || outPrice < 0) {
                throw ApiException.badRequest(slot + " 模型输入/输出单价必须为非负数字");
            }
            merged.put("inputPricePerMillion", inPrice);
            merged.put("outputPricePerMillion", outPrice);
            configService.putMap("model." + slot, merged, "Model pool slot " + slot);
        }
        if (body.get("budget") instanceof Map<?, ?> budget) {
            saveBudgetPolicy(Json.safeMap(budget));
        }
    }

    public Map<String, Object> getBudgetPolicy() {
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("dailyTokenBudget", 1_000_000L);
        def.put("monthlyTokenBudget", 20_000_000L);
        def.put("overBudgetAction", "PAUSE_LOW_SCORE"); // or FAST_ONLY / PAUSE_ALL
        def.put("lowScoreThreshold", 7.0);
        return configService.getMap("budget.policy", def);
    }

    public void saveBudgetPolicy(Map<String, Object> in) {
        Map<String, Object> merged = getBudgetPolicy();
        for (String k : merged.keySet()) if (in.containsKey(k) && in.get(k) != null) merged.put(k, in.get(k));
        long daily = (long) Json.dbl(merged.get("dailyTokenBudget"), -1);
        long monthly = (long) Json.dbl(merged.get("monthlyTokenBudget"), -1);
        if (daily < 0 || monthly < 0) throw ApiException.badRequest("日/月 Token 预算不能为负数（0 表示不限制）");
        String action = Json.str(merged.get("overBudgetAction"), "PAUSE_LOW_SCORE");
        if (!List.of("PAUSE_LOW_SCORE", "FAST_ONLY", "PAUSE_ALL").contains(action)) {
            throw ApiException.badRequest("overBudgetAction 只能是 PAUSE_LOW_SCORE / FAST_ONLY / PAUSE_ALL");
        }
        merged.put("dailyTokenBudget", daily);
        merged.put("monthlyTokenBudget", monthly);
        merged.put("overBudgetAction", action);
        merged.put("lowScoreThreshold", Math.max(1.0, Math.min(10.0, Json.dbl(merged.get("lowScoreThreshold"), 7.0))));
        configService.putMap("budget.policy", merged, "Token budget guardrails");
    }

    public Map<String, Object> getFilterRules() {
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("blacklistKeywords", new ArrayList<>(List.of("广告推广", "博彩", "菠菜")));
        def.put("specialKeywords", new ArrayList<>(List.of("重大漏洞", "CVE-")));
        def.put("minContentLength", 60);
        return configService.getMap("rules.filter", def);
    }

    public void saveFilterRules(Map<String, Object> in) {
        Map<String, Object> merged = getFilterRules();
        if (in.get("blacklistKeywords") != null) merged.put("blacklistKeywords", Json.safeList(in.get("blacklistKeywords")));
        if (in.get("specialKeywords") != null) merged.put("specialKeywords", Json.safeList(in.get("specialKeywords")));
        if (in.get("minContentLength") != null) merged.put("minContentLength", Math.min(1_000_000, Math.max(0, Json.integer(in.get("minContentLength"), 60))));
        configService.putMap("rules.filter", merged, "Global filter and special keyword rules");
    }

    public Map<String, Object> getChannelConfig() {
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("appId", "");
        def.put("appSecret", "");
        def.put("encryptKey", "");
        def.put("verificationToken", "");
        def.put("domain", "https://open.feishu.cn");
        def.put("enabled", false);
        return configService.getMap("channel.feishu", def);
    }

    public void saveChannelConfig(Map<String, Object> incoming) {
        Map<String, Object> merged = getChannelConfig();
        for (String f : List.of("appId", "domain", "enabled")) {
            if (incoming.containsKey(f) && incoming.get(f) != null) merged.put(f, incoming.get(f));
        }
        for (String secret : List.of("appSecret", "encryptKey", "verificationToken")) {
            Object v = incoming.get(secret);
            if (v != null && !v.toString().isBlank() && !CryptoService.isMasked(v.toString())) merged.put(secret, v.toString().trim());
        }
        merged.put("enabled", Json.bool(merged.get("enabled"), false));
        configService.putMap("channel.feishu", merged, "Feishu bot credentials and WebSocket settings");
    }

    public String getMcpToken() {
        String token = configService.getRaw("mcp.token", null);
        if (token == null || token.isBlank()) {
            token = "mcp_" + UUID.randomUUID().toString().replace("-", "");
            configService.putRaw("mcp.token", token, "MCP Bearer auth token");
        }
        return token;
    }

    public void rotateMcpToken() {
        configService.putRaw("mcp.token", "mcp_" + UUID.randomUUID().toString().replace("-", ""), "MCP Bearer auth token");
    }

    /** Record LLM token usage per day and per month for budget guardrails and dashboard cost KPIs. */
    public synchronized void recordUsage(String slot, int tokensIn, int tokensOut) {
        LocalDate today = LocalDate.now(ZoneId.of(props.getTimezone()));
        updatePeriodUsage("usage.daily." + today, slot, tokensIn, tokensOut, "Daily LLM token usage");
        updatePeriodUsage("usage.monthly." + today.toString().substring(0, 7), slot, tokensIn, tokensOut, "Monthly LLM token usage");
    }

    private void updatePeriodUsage(String key, String slot, int tokensIn, int tokensOut, String description) {
        Map<String, Object> usage = configService.getMap(key, Map.of("tokensIn", 0L, "tokensOut", 0L));
        Map<String, Object> updated = new LinkedHashMap<>();
        updated.put("tokensIn", (long) Json.dbl(usage.get("tokensIn"), 0) + tokensIn);
        updated.put("tokensOut", (long) Json.dbl(usage.get("tokensOut"), 0) + tokensOut);
        Map<String, Object> bySlot = new LinkedHashMap<>(Json.safeMap(usage.get("bySlot")));
        Map<String, Object> slotEntry = new LinkedHashMap<>(Json.safeMap(bySlot.get(slot)));
        slotEntry.put("tokensIn", (long) (Json.dbl(slotEntry.get("tokensIn"), 0) + tokensIn));
        slotEntry.put("tokensOut", (long) (Json.dbl(slotEntry.get("tokensOut"), 0) + tokensOut));
        bySlot.put(slot, slotEntry);
        updated.put("bySlot", bySlot);
        configService.putMap(key, updated, description);
    }

    public Map<String, Object> getTodayUsage() {
        LocalDate today = LocalDate.now(ZoneId.of(props.getTimezone()));
        Map<String, Object> usage = configService.getMap("usage.daily." + today, Map.of("tokensIn", 0L, "tokensOut", 0L));
        double cost = estimateCost(usage);
        Map<String, Object> out = new LinkedHashMap<>(usage);
        out.put("estimatedCost", Math.round(cost * 10000.0) / 10000.0);
        Map<String, Object> budget = getBudgetPolicy();
        long dailyLimit = (long) Json.dbl(budget.get("dailyTokenBudget"), 1_000_000);
        long monthlyLimit = (long) Json.dbl(budget.get("monthlyTokenBudget"), 20_000_000);
        long dailyTotal = (long) (Json.dbl(usage.get("tokensIn"), 0) + Json.dbl(usage.get("tokensOut"), 0));
        out.put("dailyTokenBudget", dailyLimit);
        out.put("budgetUsagePercent", dailyLimit > 0 ? Math.round(dailyTotal * 1000.0 / dailyLimit) / 10.0 : 0);

        Map<String, Object> monthly = configService.getMap("usage.monthly." + today.toString().substring(0, 7), Map.of("tokensIn", 0L, "tokensOut", 0L));
        long monthlyTotal = (long) (Json.dbl(monthly.get("tokensIn"), 0) + Json.dbl(monthly.get("tokensOut"), 0));
        out.put("monthlyTokens", monthlyTotal);
        out.put("monthlyTokenBudget", monthlyLimit);
        out.put("monthlyEstimatedCost", Math.round(estimateCost(monthly) * 10000.0) / 10000.0);
        out.put("monthlyBudgetUsagePercent", monthlyLimit > 0 ? Math.round(monthlyTotal * 1000.0 / monthlyLimit) / 10.0 : 0);
        return out;
    }

    public double estimateCost(Map<String, Object> usage) {
        double cost = 0;
        Map<String, Object> bySlot = Json.safeMap(usage.get("bySlot"));
        for (String slot : MODEL_SLOTS) {
            Map<String, Object> su = Json.safeMap(bySlot.get(slot));
            Map<String, Object> mc = getModelConfig(slot);
            cost += Json.dbl(su.get("tokensIn"), 0) / 1_000_000.0 * Json.dbl(mc.get("inputPricePerMillion"), 0.8)
                    + Json.dbl(su.get("tokensOut"), 0) / 1_000_000.0 * Json.dbl(mc.get("outputPricePerMillion"), 2.0);
        }
        // Include Agent trace tokens when no slot breakdown exists yet
        if (bySlot.isEmpty()) {
            cost += (Json.dbl(usage.get("tokensIn"), 0) * 0.8 + Json.dbl(usage.get("tokensOut"), 0) * 2.0) / 1_000_000.0;
        }
        return cost;
    }

    public String overBudgetAction() {
        return Json.str(getBudgetPolicy().get("overBudgetAction"), "PAUSE_LOW_SCORE");
    }

    public boolean isBudgetExceeded() {
        Map<String, Object> u = getTodayUsage();
        return Json.dbl(u.get("budgetUsagePercent"), 0) >= 100.0
                || Json.dbl(u.get("monthlyBudgetUsagePercent"), 0) >= 100.0;
    }

    public boolean isDailyBudgetExceeded() {
        return isBudgetExceeded();
    }
}
