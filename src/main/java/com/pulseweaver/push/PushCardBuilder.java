package com.pulseweaver.push;

import com.pulseweaver.common.Json;
import com.pulseweaver.common.TextUtils;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class PushCardBuilder {
    private final String publicUrl;

    public PushCardBuilder(@org.springframework.beans.factory.annotation.Value("${PULSE_PUBLIC_URL:http://localhost:8088}") String publicUrl) {
        this.publicUrl = publicUrl.replaceAll("/+$", "");
    }

    public record CardBatch(Map<String, Object> card, List<Map<String, Object>> items) {
        public List<Long> eventIds() {
            List<Long> ids = new ArrayList<>();
            for (Map<String, Object> item : items) ids.add(((Number) item.get("id")).longValue());
            return ids;
        }
    }

    /** Pack events into cards below byte budget (Feishu card limit is ~30KB) and ~50 elements. */
    public List<CardBatch> buildBatches(String baseTitle, String mode, List<Map<String, Object>> items, int maxBytes) {
        List<List<Map<String, Object>>> groups = new ArrayList<>();
        List<Map<String, Object>> current = new ArrayList<>();
        int currentBytes = 600;
        for (Map<String, Object> item : items) {
            Map<String, Object> elDiv = itemElement(item);
            int size = Json.write(elDiv).getBytes(StandardCharsets.UTF_8).length + 900; // reserve action bar
            if (!current.isEmpty() && (currentBytes + size > maxBytes || current.size() >= 6)) {
                groups.add(current);
                current = new ArrayList<>();
                currentBytes = 600;
            }
            current.add(item);
            currentBytes += size;
        }
        if (!current.isEmpty() || groups.isEmpty()) groups.add(current);

        List<CardBatch> result = new ArrayList<>();
        int total = groups.size();
        for (int i = 0; i < total; i++) {
            List<Map<String, Object>> g = groups.get(i);
            String title = total > 1 ? baseTitle + "（" + (i + 1) + "/" + total + "）" : baseTitle;
            result.add(new CardBatch(buildCard(title, mode, g), g));
        }
        return result;
    }

    public Map<String, Object> buildCard(String title, String mode, List<Map<String, Object>> items) {
        List<Map<String, Object>> elements = new ArrayList<>();
        String banner = mode != null && mode.equals("BREAKING")
                ? "**⚡ 突发高优情报** · 命中价值分/特别关注规则，请优先关注。"
                : "**PulseWeaver 情报简报** · 精选跨源去重后的高价值事件，可点击卡片按钮深度追问。";
        elements.add(div(banner));

        for (int i = 0; i < items.size(); i++) {
            if (i > 0 || !items.isEmpty()) elements.add(Map.of("tag", "hr"));
            elements.add(itemElement(items.get(i)));
            elements.add(actionsElement(items.get(i)));
        }

        Map<String, Object> config = new LinkedHashMap<>();
        config.put("wide_screen_mode", true);
        config.put("enable_forward", true);
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("title", Map.of("tag", "plain_text", "content", title));
        header.put("template", mode != null && mode.equals("BREAKING") ? "red" : "blue");
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("config", config);
        card.put("header", header);
        card.put("elements", elements);
        return card;
    }

    public Map<String, Object> buildTextAnswerCard(String title, String markdownAnswer, List<Map<String, Object>> citedArticles, String traceId) {
        List<Map<String, Object>> elements = new ArrayList<>();
        elements.add(div(markdownAnswer));
        if (!citedArticles.isEmpty()) {
            StringBuilder refs = new StringBuilder("**参考信源**\n");
            int idx = 1;
            for (Map<String, Object> a : citedArticles) {
                refs.append('[').append(idx++).append("] [").append(Json.str(a.get("title"), "原文")).append("](")
                        .append(Json.str(a.get("url"), "#")).append(")  \n");
            }
            elements.add(div(refs.toString()));
        }
        elements.add(div("<font color='grey'>Trace: " + traceId + " · 由 PulseWeaver 检索归档库生成</font>"));
        return buildCard(title, "DIGEST", List.of()).entrySet().stream()
                .collect(LinkedHashMap::new, (m, e) -> m.put(e.getKey(), e.getKey().equals("elements") ? elements : e.getValue()), (m1, m2) -> m1.putAll(m2));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> itemElement(Map<String, Object> item) {
        Map<String, Object> summary = item.get("summary") instanceof Map<?, ?> m
                ? (Map<String, Object>) Json.safeMap(m) : Json.map(Json.str(item.get("summaryJson"), "{}"));
        String headline = Json.str(summary.get("headline"), Json.str(item.get("topicTitle"), ""));
        StringBuilder md = new StringBuilder();
        double score = Json.dbl(item.get("importanceScore"), 0);
        md.append("**[").append(String.format("%.1f", score)).append(" 分] ")
                .append(Json.str(item.get("topicTitle"), "未命名事件")).append("**\n");
        md.append("<font color='grey'>分类: ").append(Json.str(item.get("category"), "其他"))
                .append(" · 信源数: ").append(item.getOrDefault("articleCount", 1)).append("</font>\n");
        if (!headline.isBlank()) md.append(headline).append('\n');

        int count = 0;
        for (Object kp : Json.safeList(summary.get("key_points"))) {
            String point = kp instanceof Map<?, ?> m ? Json.str(Json.safeMap(m).get("point"), "") : String.valueOf(kp);
            if (!point.isBlank()) {
                md.append("• ").append(point).append('\n');
                if (++count >= 2) break;
            }
        }
        String delta = Json.str(summary.get("delta_note"), "");
        if (!delta.isBlank()) md.append("**增量:** ").append(TextUtils.excerpt(delta, 140)).append('\n');

        List<String> urls = item.get("articleUrls") instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of();
        if (!urls.isEmpty()) md.append("[阅读原文](").append(urls.get(0)).append(")  ");
        Object eid = item.get("id");
        md.append("[查看时间线 #").append(eid).append("](").append(publicUrl).append("/#/events?open=").append(eid).append(")");

        return div(md.toString());
    }

    private Map<String, Object> actionsElement(Map<String, Object> item) {
        long eventId = ((Number) item.get("id")).longValue();
        List<Map<String, Object>> actions = List.of(
                button("深度追问", "primary", Json.mapOf("action", "ask", "event_id", eventId)),
                button("信源对比", "default", Json.mapOf("action", "compare", "event_id", eventId)),
                button("标为噪音", "danger", Json.mapOf("action", "noise", "event_id", eventId)),
                button("追踪后续", "default", Json.mapOf("action", "track", "event_id", eventId))
        );
        Map<String, Object> action = new LinkedHashMap<>();
        action.put("tag", "action");
        action.put("actions", actions);
        return action;
    }

    private Map<String, Object> button(String text, String type, Map<String, Object> value) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("tag", "button");
        b.put("text", Map.of("tag", "plain_text", "content", text));
        b.put("type", type);
        b.put("value", value);
        return b;
    }

    private Map<String, Object> div(String content) {
        return Map.of("tag", "div", "text", Map.of("tag", "lark_md", "content", content));
    }
}
