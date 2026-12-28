package com.pulseweaver.service;

import com.pulseweaver.bot.BotAgentBridge;
import com.pulseweaver.bot.AgentTools;
import com.pulseweaver.common.Json;
import com.pulseweaver.common.TextUtils;
import com.pulseweaver.llm.LlmGateway;
import com.pulseweaver.push.PushCardBuilder;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class AgentService implements BotAgentBridge {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AgentService.class);
    private final JdbcTemplate jdbc;
    private final AgentTools toolsBean;
    private final PushService pushService;
    private final LlmGateway llm;
    private final SettingsService settings;
    private final PushCardBuilder cardBuilder;
    private final com.pulseweaver.bot.FeishuService feishuService;
    private final Map<String, ToolCallback> toolCallbacks;

    public record ToolDecision(String toolName, Map<String, Object> arguments) {}
    public record CitationCheck(String cleanedAnswer, int removedCount, Set<Integer> usedRefs) {}

    public AgentService(JdbcTemplate jdbc, AgentTools toolsBean, PushService pushService, LlmGateway llm,
                        SettingsService settings, PushCardBuilder cardBuilder, com.pulseweaver.bot.FeishuService feishuService) {
        this.jdbc = jdbc;
        this.toolsBean = toolsBean;
        this.pushService = pushService;
        this.llm = llm;
        this.settings = settings;
        this.cardBuilder = cardBuilder;
        this.feishuService = feishuService;
        this.toolCallbacks = new LinkedHashMap<>();
        for (ToolCallback cb : ToolCallbacks.from(toolsBean)) {
            this.toolCallbacks.put(cb.getToolDefinition().name(), cb);
        }
    }

    public List<Map<String, Object>> toolSpecsForOpenAi() {
        List<Map<String, Object>> specs = new ArrayList<>();
        for (ToolCallback cb : toolCallbacks.values()) {
            Map<String, Object> fn = new LinkedHashMap<>();
            fn.put("name", cb.getToolDefinition().name());
            fn.put("description", cb.getToolDefinition().description());
            fn.put("parameters", Json.map(cb.getToolDefinition().inputSchema()));
            specs.add(Json.mapOf("type", "function", "function", fn));
        }
        return specs;
    }

    public List<Map<String, Object>> mcpToolList() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (ToolCallback cb : toolCallbacks.values()) {
            list.add(Json.mapOf("name", cb.getToolDefinition().name(), "description", cb.getToolDefinition().description(),
                    "inputSchema", Json.map(cb.getToolDefinition().inputSchema())));
        }
        return list;
    }

    public String callToolDirect(String name, Map<String, Object> args) {
        ToolCallback cb = toolCallbacks.get(name);
        if (cb == null) throw new IllegalArgumentException("未知工具: " + name);
        String result = cb.call(Json.write(args == null ? Map.of() : args));
        return result == null ? "{}" : result;
    }

    public Map<String, Object> chat(Map<String, Object> body) {
        String message = Json.str(body.get("message"), Json.str(body.get("query"), "")).trim();
        if (message.isBlank()) throw com.pulseweaver.common.ApiException.badRequest("消息内容不能为空");
        String sessionId = Json.str(body.get("sessionId"), "web_" + UUID.randomUUID().toString().substring(0, 8));
        Long pinnedEventId = body.get("pinnedEventId") instanceof Number n ? n.longValue() : null;
        String parentMsgId = Json.str(body.get("parentMsgId"), null);
        return runAgent(message, sessionId, pinnedEventId, parentMsgId);
    }

    private Map<String, Object> runAgent(String message, String sessionId, Long explicitPinnedEventId, String parentMsgId) {
        long start = System.currentTimeMillis();
        String traceId = UUID.randomUUID().toString();
        List<Map<String, Object>> steps = new ArrayList<>();
        LinkedHashMap<Long, Map<String, Object>> citationPool = new LinkedHashMap<>();

        // 1. Context pinning via parent message binding or explicit eventId
        Long pinnedEventId = explicitPinnedEventId;
        List<Long> pinnedEventIds = new ArrayList<>();
        if (parentMsgId != null && !parentMsgId.isBlank()) {
            Map<String, Object> binding = pushService.findBindingByMessageId(parentMsgId);
            if (binding != null) {
                pinnedEventIds = Json.longList(Json.write(binding.get("eventIds")));
                if (pinnedEventId == null && !pinnedEventIds.isEmpty()) pinnedEventId = pinnedEventIds.get(0);
            }
        }
        if (pinnedEventId != null) pinnedEventIds.add(pinnedEventId);

        String pinnedContext = "";
        if (pinnedEventId != null) {
            try {
                String detailJson = toolsBean.get_event_timeline(pinnedEventId);
                Map<String, Object> detail = Json.map(detailJson);
                Map<String, Object> summary = Json.safeMap(detail.get("summary"));
                StringBuilder ctx = new StringBuilder();
                ctx.append("【锚定事件 #").append(pinnedEventId).append("】").append(detail.get("topic_title")).append('\n');
                ctx.append("当前摘要：").append(Json.str(summary.get("headline"), "")).append('\n');
                for (Object kp : Json.safeList(summary.get("key_points"))) {
                    Map<String, Object> m = Json.safeMap(kp);
                    ctx.append("- ").append(m.get("point")).append('\n');
                }
                ctx.append("近期时间线：\n");
                List<Object> tl = Json.safeList(detail.get("timeline"));
                for (int i = Math.max(0, tl.size() - 4); i < tl.size(); i++) ctx.append("- ").append(Json.safeMap(tl.get(i)).get("delta_summary")).append('\n');
                pinnedContext = ctx.toString();
                addArticlesToPool(Json.safeList(detail.get("articles")), citationPool);
            } catch (Exception e) { log.warn("构建锚定事件上下文失败 eventId={}: {}", pinnedEventId, e.getMessage()); }
        }
        steps.add(traceStep(steps.size() + 1, "context_pin", "上下文锚定", 0,
                Json.mapOf("parentMsgId", parentMsgId, "pinnedEventId", pinnedEventId),
                Json.mapOf("pinnedEventIds", pinnedEventIds, "contextPreview", TextUtils.excerpt(pinnedContext, 1200), "seedArticles", citationPool.size()), 0, 0));

        String answer = null;
        String modelUsed = "local-planner";
        boolean isFallback = false;
        int totalTokensIn = 0, totalTokensOut = 0;
        Map<String, Object> confirmationCard = null;
        List<Map<String, Object>> messages = new ArrayList<>();

        boolean budgetExceeded = settings.isBudgetExceeded();
        String budgetAction = settings.overBudgetAction();
        String chatSlot = null;
        if (!budgetExceeded && llm.isConfigured("main")) {
            chatSlot = "main";
        } else if (budgetExceeded && "FAST_ONLY".equals(budgetAction) && llm.isConfigured("fast")) {
            chatSlot = "fast"; // degrade to fast model instead of shutting down LLM
        }
        boolean llmAvailable = chatSlot != null;
        boolean externalBasisUsed = false;
        if (llmAvailable) {
            String sysPrompt = "你是 PulseWeaver 情报分析 Agent。请优先使用工具检索真实归档信源再回答，不要编造。\n" +
                    "引用规则：使用 [1] [2] 这样的方括号数字角标引用信源，编号必须严格来自工具返回中的 _citation_index.ref。" +
                    "若归档库没有相关信源，明确声明“当前归档库无相关信源”。回答简洁、有结构、中文输出。\n" +
                    (pinnedContext.isBlank() ? "" : "当前用户锚定的上下文如下，请紧扣该事件回答：\n" + pinnedContext);
            messages.add(Map.of("role", "system", "content", sysPrompt));
            messages.add(Map.of("role", "user", "content", message));
            List<Map<String, Object>> toolSpecs = toolSpecsForOpenAi();

            try {
                for (int round = 0; round < 4; round++) {
                    long mStart = System.currentTimeMillis();
                    LlmGateway.ChatResult r = llm.chatWithFallback(chatSlot, messages, toolSpecs, false, 0.2);
                    modelUsed = r.modelUsed();
                    isFallback = isFallback || r.isFallback() || budgetExceeded;
                    totalTokensIn += r.tokensIn();
                    totalTokensOut += r.tokensOut();
                    steps.add(traceStep(steps.size() + 1, "model_call", r.modelUsed(), r.latencyMs(),
                            Json.mapOf("round", round + 1, "model", r.modelUsed(), "isFallback", r.isFallback()),
                            Json.mapOf("contentPreview", TextUtils.excerpt(r.content(), 500), "toolCallCount", r.toolCalls().size()), r.tokensIn(), r.tokensOut()));

                    if (r.toolCalls().isEmpty()) {
                        answer = r.content();
                        break;
                    }
                    List<Map<String, Object>> openAiToolCalls = new ArrayList<>();
                    for (Map<String, Object> tc : r.toolCalls()) {
                        openAiToolCalls.add(Map.of("id", tc.get("id"), "type", "function",
                                "function", Map.of("name", tc.get("name"), "arguments", tc.get("arguments"))));
                    }
                    Map<String, Object> assistantMsg = new LinkedHashMap<>();
                    assistantMsg.put("role", "assistant");
                    assistantMsg.put("content", r.content() == null ? "" : r.content());
                    assistantMsg.put("tool_calls", openAiToolCalls);
                    messages.add(assistantMsg);

                    for (Map<String, Object> tc : r.toolCalls()) {
                        String tName = Json.str(tc.get("name"), "");
                        Map<String, Object> args = Json.map(Json.str(tc.get("arguments"), "{}"));
                        ToolExec exec = executeAndRecordTool(tName, args, citationPool, steps);
                        if ("read_external_url".equals(tName) && exec.rawResult().contains("\"text\"")) externalBasisUsed = true;
                        messages.add(Map.of("role", "tool", "tool_call_id", tc.get("id"), "content", exec.forLlmJson()));
                        Map<String, Object> cc = extractConfirmation(exec.rawResult());
                        if (cc != null) confirmationCard = cc;
                    }
                }
            } catch (Exception e) {
                steps.add(traceStep(steps.size() + 1, "fallback", "模型异常切换本地规划器", 0,
                        Map.of("error", String.valueOf(e.getMessage())), Map.of("strategy", "local-deterministic-tools"), 0, 0));
                isFallback = true;
                modelUsed = "local-planner";
                answer = null;
            }
        }

        if (answer == null || answer.isBlank()) {
            modelUsed = "local-planner";
            ToolDecision decision = chooseToolByRule(message, pinnedEventId);
            ToolExec exec = executeAndRecordTool(decision.toolName(), decision.arguments(), citationPool, steps);
            confirmationCard = extractConfirmation(exec.rawResult());
            answer = composeLocalAnswer(decision.toolName(), Json.map(exec.rawResult()), citationPool);
        }

        CitationCheck check = validateCitations(answer, allowedRefs(citationPool));
        answer = check.cleanedAnswer();
        // If we have verified archive sources in context but model omitted bracket refs, attach a compact citation footer
        if (!citationPool.isEmpty() && check.usedRefs().isEmpty() && confirmationCard == null) {
            StringBuilder foot = new StringBuilder(answer).append("\n\n参考信源：");
            int added = 0;
            for (Map<String, Object> m : citationPool.values()) {
                if (added++ >= 5) break;
                foot.append('[').append(m.get("ref")).append("] ");
            }
            check = validateCitations(foot.toString(), allowedRefs(citationPool));
            answer = check.cleanedAnswer();
        }
        if (citationPool.isEmpty() && confirmationCard == null && !answer.contains("当前归档库无相关信源")) {
            answer = answer + (externalBasisUsed
                    ? "\n\n> 当前归档库无直接匹配信源，以上部分分析来自外部链接正文。"
                    : "\n\n> 当前归档库无相关信源。");
        }
        steps.add(traceStep(steps.size() + 1, "citation_validation", "引用合法性校验", 0,
                Json.mapOf("allowedRefs", allowedRefs(citationPool), "rawLength", answer.length()),
                Json.mapOf("removedHallucinatedRefs", check.removedCount(), "finalUsedRefs", check.usedRefs()), 0, 0));

        long latency = System.currentTimeMillis() - start;
        steps.add(traceStep(steps.size() + 1, "final_answer", "最终回复", latency, Map.of(), Map.of("answerPreview", TextUtils.excerpt(answer, 600)), 0, 0));

        jdbc.update("INSERT INTO agent_traces(trace_id,session_id,user_query,pinned_event_id,tool_calls_json,model_used,is_fallback,tokens_in,tokens_out,latency_ms,status,final_answer,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                traceId, sessionId, message, pinnedEventId, Json.write(steps), modelUsed, isFallback ? 1 : 0, totalTokensIn, totalTokensOut, latency, "SUCCESS", answer, System.currentTimeMillis());

        List<Map<String, Object>> citedList = new ArrayList<>();
        Set<Integer> sortedRefs = new java.util.TreeSet<>(check.usedRefs());
        for (Integer ref : sortedRefs) {
            for (Map<String, Object> item : citationPool.values()) {
                if (Json.integer(item.get("ref"), -1) == ref) citedList.add(item);
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("traceId", traceId);
        result.put("answer", answer);
        result.put("sessionId", sessionId);
        result.put("pinnedEventId", pinnedEventId);
        result.put("pinnedEventIds", pinnedEventIds.stream().distinct().toList());
        result.put("citedArticles", citedList);
        result.put("allContextSources", new ArrayList<>(citationPool.values()));
        result.put("toolCalls", steps);
        result.put("confirmationCard", confirmationCard);
        result.put("modelUsed", modelUsed);
        result.put("isFallback", isFallback);
        result.put("tokensIn", totalTokensIn);
        result.put("tokensOut", totalTokensOut);
        result.put("latencyMs", latency);
        return result;
    }

    private record ToolExec(String rawResult, String forLlmJson) {}

    private ToolExec executeAndRecordTool(String name, Map<String, Object> args, LinkedHashMap<Long, Map<String, Object>> pool,
                                          List<Map<String, Object>> steps) {
        long tStart = System.currentTimeMillis();
        String raw;
        String error = null;
        try {
            raw = callToolDirect(name, args);
        } catch (Exception e) {
            raw = Json.write(Map.of("error", String.valueOf(e.getMessage())));
            error = e.getMessage();
        }
        long latency = System.currentTimeMillis() - tStart;
        Map<String, Object> enrichedForLlm = enrichWithCitationIndex(raw, pool);
        steps.add(traceStep(steps.size() + 1, "tool_call", name, latency,
                args, Json.mapOf("preview", TextUtils.excerpt(raw, 3500), "error", error), 0, 0));
        return new ToolExec(raw, Json.write(enrichedForLlm));
    }

    private Map<String, Object> enrichWithCitationIndex(String raw, LinkedHashMap<Long, Map<String, Object>> pool) {
        Map<String, Object> map = new LinkedHashMap<>(Json.map(raw));
        addArticlesToPool(Json.safeList(map.get("articles")), pool);
        if (map.get("articles") instanceof List<?> list) {
            // Refresh preview excerpts in place is optional; LLM gets full original + index
        }
        map.put("_citation_index", new ArrayList<>(pool.values()));
        return map;
    }

    private void addArticlesToPool(List<Object> articles, LinkedHashMap<Long, Map<String, Object>> pool) {
        for (Object a : articles) {
            Map<String, Object> m = Json.safeMap(a);
            Object idObj = m.get("article_id") != null ? m.get("article_id") : m.get("id");
            if (!(idObj instanceof Number n)) continue;
            long aid = n.longValue();
            if (!pool.containsKey(aid)) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("ref", pool.size() + 1);
                entry.put("article_id", aid);
                entry.put("title", m.get("title"));
                entry.put("url", m.get("url"));
                entry.put("source_name", m.getOrDefault("source_name", m.get("sourceName")));
                entry.put("excerpt", m.get("excerpt"));
                pool.put(aid, entry);
            }
        }
    }

    private Map<String, Object> extractConfirmation(String rawResult) {
        Map<String, Object> m = Json.map(rawResult);
        if (Json.bool(m.get("requires_confirmation"), false)) {
            return Json.mapOf("confirmationToken", m.get("confirmation_token"), "summary", m.get("summary"),
                    "action", m.get("action"), "params", m.get("params"), "title", "操作确认（Human-in-the-Loop）");
        }
        return null;
    }

    private Set<Integer> allowedRefs(LinkedHashMap<Long, Map<String, Object>> pool) {
        Set<Integer> set = new LinkedHashSet<>();
        for (Map<String, Object> m : pool.values()) set.add(Json.integer(m.get("ref"), 0));
        return set;
    }

    public static CitationCheck validateCitations(String answer, Set<Integer> allowedRefs) {
        if (answer == null) return new CitationCheck("", 0, Set.of());
        Matcher m = Pattern.compile("\\[(\\d{1,3})]").matcher(answer);
        StringBuilder sb = new StringBuilder();
        Set<Integer> used = new java.util.TreeSet<>();
        int removed = 0;
        while (m.find()) {
            int ref = Integer.parseInt(m.group(1));
            String replacement;
            if (allowedRefs.contains(ref)) {
                used.add(ref);
                replacement = m.group();
            } else {
                replacement = "";
                removed++;
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        String cleaned = sb.toString().replaceAll("[ \\t]{2,}", " ").replaceAll("，\\s*。", "。").trim();
        return new CitationCheck(cleaned, removed, used);
    }

    /** Deterministic intent router shared by local planner and offline evaluation dataset. */
    public static ToolDecision chooseToolByRule(String query, Long pinnedEventId) {
        String q = query == null ? "" : query.trim();
        String lower = q.toLowerCase();
        Long eventId = extractEventId(q);
        if (eventId == null) eventId = pinnedEventId;

        Matcher urlM = Pattern.compile("https?://[^\\s，。]+").matcher(q);
        if (urlM.find()) return new ToolDecision("read_external_url", Map.of("url", urlM.group()));

        if ((lower.contains("导出") || lower.contains("markdown")) && (lower.contains("笔记") || lower.contains("导出") || eventId != null)) {
            return new ToolDecision("export_markdown_note", Map.of("eventId", eventId != null ? eventId : 0L));
        }
        if (q.contains("条数") || (q.contains("每次") && q.contains("推"))) {
            return new ToolDecision("manage_subscription", Json.mapOf("action", "update_top_n", "target", q, "value", q.replaceAll("[^0-9]", "")));
        }
        if ((q.contains("改到") || q.contains("改成") || q.contains("改为") || q.contains("调整时间")) && (q.contains("点") || q.contains(":") || q.contains("推送") || q.contains("晚报") || q.contains("早报"))) {
            Map<String, Object> args = new HashMap<>();
            args.put("action", "update_cron");
            args.put("target", q);
            String time = extractTime(q);
            args.put("value", time != null ? time : "22:00");
            return new ToolDecision("manage_subscription", args);
        }
        if (q.contains("加入黑名单") || q.contains("屏蔽关键词") || q.contains("不要推") || q.contains("全局屏蔽")) {
            String kw = q.replace("加入黑名单", "").replace("屏蔽关键词", "").replace("不要推", "").replace("全局屏蔽", "").replace("把", "").trim();
            return new ToolDecision("manage_subscription", Json.mapOf("action", "add_block", "target", kw));
        }
        if (q.contains("特别关注") && !q.contains("取消")) {
            String kw = q.replace("特别关注", "").replace("加入", "").replace("添加", "").trim();
            return new ToolDecision("manage_subscription", Json.mapOf("action", "add_special", "target", kw));
        }
        if (q.contains("噪音") || q.contains("不感兴趣") || q.contains("别推这类") || q.contains("垃圾")) {
            Map<String, Object> args = new HashMap<>();
            args.put("feedbackType", "noise");
            if (eventId != null) args.put("eventId", eventId);
            return new ToolDecision("record_feedback", args);
        }
        if (q.contains("追踪") || q.contains("关注后续")) {
            Map<String, Object> args = new HashMap<>();
            args.put("feedbackType", "track");
            if (eventId != null) args.put("eventId", eventId);
            return new ToolDecision("record_feedback", args);
        }
        if (q.contains("时间线") || q.contains("脉络") || q.contains("演变") || q.contains("对比") || q.contains("分歧") || (q.contains("信源") && eventId != null)) {
            return new ToolDecision("get_event_timeline", Map.of("eventId", eventId != null ? eventId : 0L));
        }

        Map<String, Object> args = new HashMap<>();
        String cleaned = AgentTools.cleanLocalQuery(q);
        args.put("query", cleaned.isBlank() ? q : cleaned);
        args.put("hours", lower.contains("今天") ? 24 : 168);
        String cat = detectCategory(lower);
        if (cat != null) args.put("category", cat);
        args.put("limit", 8);
        return new ToolDecision("search_news_archive", args);
    }

    private String composeLocalAnswer(String toolName, Map<String, Object> result, LinkedHashMap<Long, Map<String, Object>> pool) {
        switch (toolName) {
            case "manage_subscription" -> {
                if (result.containsKey("summary")) {
                    return "已为你准备好订阅变更方案：\n\n**" + result.get("summary") + "**\n\n该修改尚未写入数据库。请点击下方「确认执行」按钮，或发送确认指令后生效。";
                }
                return "无法生成订阅变更：" + Json.str(result.get("message"), "参数不完整");
            }
            case "record_feedback" -> {
                return Json.bool(result.get("recorded"), false)
                        ? "已记录你的反馈并更新偏好权重：" + Json.str(result.get("feedbackType"), "") + "。后续推送排序会参考这次反馈（可在管理后台「偏好规则」页查看或重置）。"
                        : "反馈记录失败，请检查事件 ID。";
            }
            case "export_markdown_note" -> {
                if (Json.bool(result.get("ok"), false)) {
                    return "已生成带 YAML Frontmatter、时间线和信源链接的 Markdown 笔记：`" + result.get("filename") + "`。\n\n可在事件库详情页点击「导出 Markdown」下载同名文件。";
                }
                return "导出失败：" + Json.str(result.get("message"), "未知错误");
            }
            case "read_external_url" -> {
                if (result.containsKey("error")) {
                    return "外部链接读取未成功：" + result.get("error") + "\n\n提示：为防止 SSRF，内网、回环和云元数据地址会被自动拦截。";
                }
                StringBuilder sb = new StringBuilder();
                sb.append("已读取外部页面：[").append(result.get("title")).append("](").append(result.get("url")).append(")\n\n");
                sb.append(TextUtils.excerpt(Json.str(result.get("text"), ""), 700)).append("\n\n");
                List<Object> related = Json.safeList(result.get("relatedEvents"));
                if (related.isEmpty()) sb.append("当前归档库无相关信源：暂未在库内找到与该页面直接对应的历史事件。");
                else {
                    sb.append("**库内相关事件比对**\n");
                    for (Object r : related) {
                        Map<String, Object> rm = Json.safeMap(r);
                        sb.append("- 事件 #").append(rm.get("event_id")).append("：").append(rm.get("topic_title")).append("（相似度 ").append(rm.get("similarity")).append("）\n");
                    }
                }
                return sb.toString();
            }
            case "get_event_timeline" -> {
                if (result.containsKey("error")) return "查询失败：" + result.get("error");
                StringBuilder sb = new StringBuilder();
                if (Json.bool(result.get("auto_selected"), false)) {
                    sb.append("未指定具体事件，已自动选择当前价值分最高的事件作为锚点。\n\n");
                }
                sb.append("**").append(result.get("topic_title")).append("**（价值分 ").append(result.get("importance_score")).append("）\n\n");
                Map<String, Object> summary = Json.safeMap(result.get("summary"));
                if (summary.get("headline") != null) sb.append("核心结论：").append(summary.get("headline")).append("\n\n");
                for (Object kp : Json.safeList(summary.get("key_points"))) {
                    Map<String, Object> m = Json.safeMap(kp);
                    sb.append("• ").append(m.get("point")).append(refsForCitedIds(Json.longList(Json.write(m.get("cited_article_ids"))), pool)).append('\n');
                }
                sb.append("\n**时间线节点**\n");
                List<Object> tl = Json.safeList(result.get("timeline"));
                for (int i = Math.max(0, tl.size() - 6); i < tl.size(); i++) {
                    Map<String, Object> t = Json.safeMap(tl.get(i));
                    sb.append("- ").append(t.get("happened_at")).append("：").append(t.get("delta_summary")).append('\n');
                }
                return sb.toString();
            }
            default -> {
                List<Object> articles = Json.safeList(result.get("articles"));
                if (articles.isEmpty()) return "当前归档库无相关信源：没有找到匹配「" + result.get("query") + "」的已入库报道。你可以先在「信源管理」中抓取信源后再试。";
                StringBuilder sb = new StringBuilder("在归档库中检索到 **").append(articles.size()).append("** 条相关报道，要点如下：\n\n");
                for (Object a : articles) {
                    Map<String, Object> am = Json.safeMap(a);
                    long aid = ((Number) am.get("article_id")).longValue();
                    int ref = refOfArticle(aid, pool);
                    sb.append("- **").append(am.get("title")).append("**").append(ref > 0 ? "[" + ref + "]" : "")
                            .append("\n  ").append(am.get("excerpt")).append("  \n  [原文](").append(am.get("url")).append(")\n");
                }
                return sb.toString();
            }
        }
    }

    private String refsForCitedIds(List<Long> ids, LinkedHashMap<Long, Map<String, Object>> pool) {
        List<String> refs = new ArrayList<>();
        for (Long id : ids) {
            int r = refOfArticle(id, pool);
            if (r > 0) refs.add("[" + r + "]");
        }
        return String.join("", refs);
    }

    private int refOfArticle(long aid, LinkedHashMap<Long, Map<String, Object>> pool) {
        Map<String, Object> m = pool.get(aid);
        return m == null ? 0 : Json.integer(m.get("ref"), 0);
    }

    private Map<String, Object> traceStep(int seq, String type, String name, long latencyMs, Object input, Object output, int tin, int tout) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("seq", seq);
        m.put("type", type);
        m.put("name", name);
        m.put("latencyMs", latencyMs);
        m.put("input", input);
        m.put("output", output);
        m.put("tokensIn", tin);
        m.put("tokensOut", tout);
        return m;
    }

    private static Long extractEventId(String q) {
        Matcher m = Pattern.compile("(?:事件|#)\\s*#?(\\d{1,7})").matcher(q);
        if (m.find()) return Long.parseLong(m.group(1));
        return null;
    }

    private static String extractTime(String q) {
        Matcher m = Pattern.compile("(\\d{1,2})\\s*[点时:：](\\d{1,2})?").matcher(q);
        if (m.find()) {
            int h = Math.min(23, Integer.parseInt(m.group(1)));
            int min = m.group(2) != null ? Math.min(59, Integer.parseInt(m.group(2))) : 0;
            return String.format("%02d:%02d", h, min);
        }
        return null;
    }

    private static String detectCategory(String lower) {
        if (lower.contains("ai") || lower.contains("模型") || lower.contains("大模型")) return "AI";
        if (lower.contains("安全") || lower.contains("漏洞")) return "安全";
        if (lower.contains("后端") || lower.contains("java")) return "后端";
        if (lower.contains("硬件") || lower.contains("芯片")) return "硬件";
        if (lower.contains("财经") || lower.contains("融资")) return "财经";
        return null;
    }

    public Map<String, Object> confirmAction(String token, boolean approved) {
        return toolsBean.confirmAction(token, approved);
    }

    public List<Map<String, Object>> listTraces(String q, int limit) {
        String sql = "SELECT trace_id, session_id, user_query, pinned_event_id, model_used, is_fallback, tokens_in, tokens_out, latency_ms, status, created_at FROM agent_traces";
        List<Object> args = new ArrayList<>();
        if (q != null && !q.isBlank()) { sql += " WHERE user_query LIKE ? OR trace_id LIKE ?"; args.add("%" + q + "%"); args.add("%" + q + "%"); }
        sql += " ORDER BY created_at DESC LIMIT ?";
        args.add(Math.max(1, Math.min(300, limit)));
        List<Map<String, Object>> rows = jdbc.queryForList(sql, args.toArray());
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("traceId", r.get("trace_id"));
            m.put("sessionId", r.get("session_id"));
            m.put("userQuery", r.get("user_query"));
            m.put("pinnedEventId", r.get("pinned_event_id"));
            m.put("modelUsed", r.get("model_used"));
            m.put("isFallback", Json.integer(r.get("is_fallback"), 0) == 1);
            m.put("tokensIn", r.get("tokens_in"));
            m.put("tokensOut", r.get("tokens_out"));
            m.put("latencyMs", r.get("latency_ms"));
            m.put("status", r.get("status"));
            m.put("createdAt", r.get("created_at"));
            m.put("createdAtIso", TextUtils.iso(((Number) r.get("created_at")).longValue()));
            out.add(m);
        }
        return out;
    }

    public Map<String, Object> getTraceDetail(String traceId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agent_traces WHERE trace_id=?", traceId);
        if (rows.isEmpty()) throw com.pulseweaver.common.ApiException.notFound("Trace 不存在: " + traceId);
        Map<String, Object> r = rows.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("traceId", r.get("trace_id"));
        m.put("sessionId", r.get("session_id"));
        m.put("userQuery", r.get("user_query"));
        m.put("pinnedEventId", r.get("pinned_event_id"));
        m.put("steps", Json.list(Json.str(r.get("tool_calls_json"), "[]")));
        m.put("modelUsed", r.get("model_used"));
        m.put("isFallback", Json.integer(r.get("is_fallback"), 0) == 1);
        m.put("tokensIn", r.get("tokens_in"));
        m.put("tokensOut", r.get("tokens_out"));
        m.put("latencyMs", r.get("latency_ms"));
        m.put("status", r.get("status"));
        m.put("finalAnswer", r.get("final_answer"));
        m.put("createdAtIso", TextUtils.iso(((Number) r.get("created_at")).longValue()));
        return m;
    }

    public Map<String, Object> modelStats() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT model_used, COUNT(*) AS calls, AVG(latency_ms) AS avg_latency_ms, SUM(CASE WHEN is_fallback=1 THEN 1 ELSE 0 END) AS fallback_calls, SUM(tokens_in) AS tokens_in, SUM(tokens_out) AS tokens_out FROM agent_traces GROUP BY model_used ORDER BY calls DESC");
        List<Map<String, Object>> stats = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long calls = ((Number) r.get("calls")).longValue();
            long fb = ((Number) r.get("fallback_calls")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("model", r.get("model_used"));
            m.put("calls", calls);
            m.put("avgLatencyMs", Math.round(((Number) r.get("avg_latency_ms")).doubleValue()));
            m.put("fallbackCount", fb);
            m.put("fallbackRate", calls > 0 ? Math.round(fb * 1000.0 / calls) / 10.0 : 0.0);
            m.put("tokensIn", r.get("tokens_in"));
            m.put("tokensOut", r.get("tokens_out"));
            stats.add(m);
        }
        return Json.mapOf("byModel", stats, "todayUsage", settings.getTodayUsage());
    }

    // --- BotAgentBridge implementation for Feishu WS callbacks (already running on virtual threads) ---

    @Override
    public void handleCardAction(Map<String, Object> value, String messageId, String chatId) {
        String action = Json.str(value.get("action"), "ask");
        Long eventId = value.get("event_id") instanceof Number n ? n.longValue() : null;
        if (eventId == null && value.get("event_id") != null) {
            try { eventId = Long.parseLong(value.get("event_id").toString()); } catch (Exception ignored) {}
        }
        try {
            if (action.equals("ask") || action.equals("compare")) {
                String q = action.equals("compare")
                        ? "对比当前事件的各信源观点、事实侧重与分歧点（事件 #" + eventId + "）"
                        : "深度解读当前事件 #"+ eventId + " 的核心事实、影响与后续关注点";
                Map<String, Object> r = runAgent(q, "feishu_" + chatId, eventId, messageId);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> cited = (List<Map<String, Object>>) r.get("citedArticles");
                String cardTitle = action.equals("compare") ? "信源对比 · PulseWeaver Agent" : "深度追问 · PulseWeaver Agent";
                Map<String, Object> card = cardBuilder.buildTextAnswerCard(cardTitle, Json.str(r.get("answer"), ""), cited, Json.str(r.get("traceId"), ""));
                feishuService.replyMarkdownCard(messageId, chatId, card);
            } else if (action.equals("noise") || action.equals("track")) {
                toolsBean.record_feedback(eventId, action);
                Map<String, Object> card = cardBuilder.buildTextAnswerCard("反馈已记录", action.equals("noise")
                        ? "已将该事件标为噪音并降低同类偏好权重，后续推送将减少此类内容。" : "已加入追踪，后续增量进展将优先进入推送。", List.of(), "feedback");
                feishuService.replyMarkdownCard(messageId, chatId, card);
            } else if (action.equals("confirm_sub") || action.equals("cancel_sub")) {
                Map<String, Object> res = confirmAction(Json.str(value.get("token"), ""), action.equals("confirm_sub"));
                Map<String, Object> card = cardBuilder.buildTextAnswerCard("订阅变更确认结果", String.valueOf(res.get("message")), List.of(), "hitl");
                feishuService.replyMarkdownCard(messageId, chatId, card);
            }
        } catch (Exception e) {
            Map<String, Object> card = cardBuilder.buildTextAnswerCard("处理未完成", "抱歉，分析过程中出现异常：" + e.getMessage(), List.of(), "error");
            feishuService.replyMarkdownCard(messageId, chatId, card);
        }
    }

    @Override
    public void handleUserMessage(String text, String parentMsgId, String messageId, String chatId) {
        try {
            Map<String, Object> r = runAgent(text, "feishu_" + chatId, null, parentMsgId);
            String answer = Json.str(r.get("answer"), "");
            Map<String, Object> card;
            Map<String, Object> cc = r.get("confirmationCard") instanceof Map<?, ?> ? Json.safeMap(r.get("confirmationCard")) : null;
            if (cc != null) {
                // Confirmation card with approve / cancel buttons
                card = cardBuilder.buildTextAnswerCard("需要确认的操作", answer, List.of(), Json.str(r.get("traceId"), ""));
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> els = (List<Map<String, Object>>) card.get("elements");
                Map<String, Object> btn1 = new LinkedHashMap<>();
                btn1.put("tag", "button");
                btn1.put("text", Map.of("tag", "plain_text", "content", "确认执行"));
                btn1.put("type", "primary");
                btn1.put("value", Json.mapOf("action", "confirm_sub", "token", cc.get("confirmationToken")));
                Map<String, Object> btn2 = new LinkedHashMap<>();
                btn2.put("tag", "button");
                btn2.put("text", Map.of("tag", "plain_text", "content", "取消"));
                btn2.put("type", "danger");
                btn2.put("value", Json.mapOf("action", "cancel_sub", "token", cc.get("confirmationToken")));
                els.add(Map.of("tag", "action", "actions", List.of(btn1, btn2)));
            } else {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> cited = (List<Map<String, Object>>) r.get("citedArticles");
                card = cardBuilder.buildTextAnswerCard("PulseWeaver 情报助手", answer, cited, Json.str(r.get("traceId"), ""));
            }
            feishuService.replyMarkdownCard(messageId, chatId, card);
        } catch (Exception e) {
            feishuService.replyMarkdownCard(messageId, chatId,
                    cardBuilder.buildTextAnswerCard("服务异常", "抱歉，当前处理失败：" + e.getMessage(), List.of(), "error"));
        }
    }
}
