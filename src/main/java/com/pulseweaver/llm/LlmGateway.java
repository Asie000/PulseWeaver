package com.pulseweaver.llm;

import com.pulseweaver.bot.SsrfGuard;
import com.pulseweaver.common.Json;
import com.pulseweaver.common.TextUtils;
import com.pulseweaver.config.PulseProperties;
import com.pulseweaver.service.SettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI-compatible model router with per-slot timeout, 429/5xx/timeout fallback to the backup model,
 * embedding fallback to deterministic local vectors, and budget accounting.
 */
@Component
public class LlmGateway {
    private static final Logger log = LoggerFactory.getLogger(LlmGateway.class);
    private final SettingsService settings;
    private final PulseProperties props;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public record ChatResult(String content, List<Map<String, Object>> toolCalls, String modelUsed,
                             boolean isFallback, int tokensIn, int tokensOut, long latencyMs) {}

    public static class LlmException extends RuntimeException {
        public final int statusCode;
        public LlmException(int statusCode, String message) { super(message); this.statusCode = statusCode; }
    }

    public LlmGateway(SettingsService settings, PulseProperties props) {
        this.settings = settings;
        this.props = props;
    }

    public boolean isConfigured(String slot) {
        Map<String, Object> cfg = settings.getModelConfig(slot);
        return !Json.str(cfg.get("apiKey"), "").isBlank() && !Json.str(cfg.get("baseUrl"), "").isBlank();
    }

    public ChatResult chatWithFallback(List<Map<String, Object>> messages, List<Map<String, Object>> tools,
                                       boolean jsonObject, Double temperature) {
        return chatWithFallback("main", messages, tools, jsonObject, temperature);
    }

    /** Primary slot may be "main" or downgraded "fast"; retryable failures switch to the backup slot. */
    public ChatResult chatWithFallback(String primarySlot, List<Map<String, Object>> messages, List<Map<String, Object>> tools,
                                       boolean jsonObject, Double temperature) {
        if (!isConfigured(primarySlot)) throw new LlmException(0, primarySlot + " 模型未配置 API Key");
        try {
            return chat(primarySlot, messages, tools, jsonObject, temperature, false);
        } catch (LlmException e) {
            boolean retryable = e.statusCode == 0 || e.statusCode == 408 || e.statusCode == 409 || e.statusCode == 429 || e.statusCode >= 500;
            if (retryable && isConfigured("fallback") && !primarySlot.equals("fallback")) {
                return chat("fallback", messages, tools, jsonObject, temperature, true);
            }
            throw e;
        }
    }

    public ChatResult chat(String slot, List<Map<String, Object>> messages, List<Map<String, Object>> tools,
                           boolean jsonObject, Double temperature, boolean isFallbackFlag) {
        Map<String, Object> cfg = settings.getModelConfig(slot);
        String baseUrl = trimSlash(Json.str(cfg.get("baseUrl"), ""));
        String endpoint = baseUrl.endsWith("/chat/completions") ? baseUrl : baseUrl + "/chat/completions";
        String model = Json.str(cfg.get("model"), "gpt-4.1-mini");
        int timeout = Math.max(3, Json.integer(cfg.get("timeoutSeconds"), 45));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", messages);
        if (temperature != null) body.put("temperature", temperature);
        if (tools != null && !tools.isEmpty()) {
            body.put("tools", tools);
            body.put("tool_choice", "auto");
        }
        if (jsonObject) {
            Map<String, Object> rf = new LinkedHashMap<>();
            rf.put("type", "json_object");
            body.put("response_format", rf);
        }

        long start = System.currentTimeMillis();
        try {
            SsrfGuard.assertSafeUrl(endpoint, props.isSsrfAllowPrivate());
            HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(timeout))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + Json.str(cfg.get("apiKey"), ""))
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long elapsed = System.currentTimeMillis() - start;
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new LlmException(resp.statusCode(), "模型接口 HTTP " + resp.statusCode() + ": " + TextUtils.excerpt(resp.body(), 200));
            }
            Map<String, Object> root = Json.map(resp.body());
            List<Object> choices = Json.safeList(root.get("choices"));
            if (choices.isEmpty()) throw new LlmException(resp.statusCode(), "模型返回缺少 choices");
            Map<String, Object> choice0 = Json.safeMap(choices.get(0));
            Map<String, Object> message = Json.safeMap(choice0.get("message"));
            String content = Json.str(message.get("content"), "");
            List<Map<String, Object>> toolCalls = new ArrayList<>();
            for (Object tc : Json.safeList(message.get("tool_calls"))) {
                Map<String, Object> tcm = Json.safeMap(tc);
                Map<String, Object> fn = Json.safeMap(tcm.get("function"));
                Map<String, Object> norm = new LinkedHashMap<>();
                norm.put("id", Json.str(tcm.get("id"), "call_" + System.nanoTime()));
                norm.put("name", Json.str(fn.get("name"), ""));
                String args = Json.str(fn.get("arguments"), "{}");
                norm.put("arguments", args == null || args.isBlank() ? "{}" : args);
                toolCalls.add(norm);
            }
            Map<String, Object> usage = Json.safeMap(root.get("usage"));
            int tin = Json.integer(usage.get("prompt_tokens"), estimateTokens(messages.toString()));
            int tout = Json.integer(usage.get("completion_tokens"), estimateTokens(content));
            settings.recordUsage(slot, tin, tout);
            return new ChatResult(content, toolCalls, model, isFallbackFlag, tin, tout, elapsed);
        } catch (HttpTimeoutException e) {
            throw new LlmException(408, slot + " 模型请求超时");
        } catch (java.io.IOException e) {
            throw new LlmException(0, slot + " 网络异常: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException(0, "模型请求被中断");
        } catch (IllegalArgumentException e) {
            // Invalid URL or SSRF block: non-retryable configuration error (400 prevents fallback loop to same target)
            throw new LlmException(400, slot + " 模型地址校验失败: " + e.getMessage());
        }
    }

    public double[] embed(String text) {
        if (isConfigured("embedding")) {
            Map<String, Object> cfg = settings.getModelConfig("embedding");
            String baseUrl = trimSlash(Json.str(cfg.get("baseUrl"), ""));
            String endpoint = baseUrl.endsWith("/embeddings") ? baseUrl : baseUrl + "/embeddings";
            int timeout = Math.max(3, Json.integer(cfg.get("timeoutSeconds"), 20));
            try {
                SsrfGuard.assertSafeUrl(endpoint, props.isSsrfAllowPrivate());
                Map<String, Object> body = Map.of("model", Json.str(cfg.get("model"), "text-embedding-3-small"), "input", TextUtils.excerpt(text, 8000));
                HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint))
                        .timeout(Duration.ofSeconds(timeout))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + Json.str(cfg.get("apiKey"), ""))
                        .POST(HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    Map<String, Object> root = Json.map(resp.body());
                    List<Object> data = Json.safeList(root.get("data"));
                    if (!data.isEmpty()) {
                        List<Object> emb = Json.safeList(Json.safeMap(data.get(0)).get("embedding"));
                        double[] vec = new double[emb.size()];
                        double norm = 0;
                        for (int i = 0; i < emb.size(); i++) { vec[i] = Json.dbl(emb.get(i), 0); norm += vec[i] * vec[i]; }
                        norm = Math.sqrt(norm);
                        if (norm > 1e-9) for (int i = 0; i < vec.length; i++) vec[i] /= norm;
                        int totalTokens = Json.integer(Json.safeMap(root.get("usage")).get("total_tokens"), 0);
                        if (totalTokens > 0) settings.recordUsage("embedding", totalTokens, 0);
                        return vec;
                    }
                }
            } catch (Exception e) {
                // Fall back to local deterministic embedding so pipeline never stalls on embedding outage
                log.warn("Embedding 远程调用失败或地址被 SSRF 拦截，回退本地向量: {}", e.getMessage());
            }
        }
        return TextUtils.localEmbed(text, 256);
    }

    public Map<String, Object> ping(String slot) {
        long start = System.currentTimeMillis();
        try {
            if (slot.equals("embedding")) {
                double[] v = embed("ping test 测试向量");
                boolean remote = isConfigured("embedding") && v.length != 256;
                return Map.of("ok", true, "latencyMs", System.currentTimeMillis() - start,
                        "message", remote ? "Embedding 远程调用成功，维度 " + v.length : "本地向量可用（未配置远程 Key 或已回退）");
            }
            ChatResult r = chat(slot, List.of(Map.of("role", "user", "content", "只回复 OK 两个字符")), null, false, 0.0, false);
            return Map.of("ok", true, "latencyMs", System.currentTimeMillis() - start, "model", r.modelUsed(), "message", TextUtils.excerpt(r.content(), 80));
        } catch (Exception e) {
            return Map.of("ok", false, "latencyMs", System.currentTimeMillis() - start, "message", String.valueOf(e.getMessage()));
        }
    }

    private int estimateTokens(String s) { return Math.max(1, s.length() / 3); }

    private String trimSlash(String url) {
        if (url == null) return "";
        String s = url.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }
}
