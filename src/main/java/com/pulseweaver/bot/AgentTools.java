package com.pulseweaver.bot;

import com.pulseweaver.common.ApiException;
import com.pulseweaver.common.Json;
import com.pulseweaver.common.TextUtils;
import com.pulseweaver.service.ConfigService;
import com.pulseweaver.service.PreferenceService;
import com.pulseweaver.service.PushService;
import com.pulseweaver.service.SettingsService;
import com.pulseweaver.llm.LlmGateway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class AgentTools {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AgentTools.class);
    private final JdbcTemplate jdbc;
    private final PushService pushService;
    private final PreferenceService preferenceService;
    private final SettingsService settings;
    private final LlmGateway llm;

    public record PendingAction(String token, String action, String summary, Map<String, Object> params, long expiresAt) {}
    private final Map<String, PendingAction> pendingActions = new ConcurrentHashMap<>();

    public AgentTools(JdbcTemplate jdbc, PushService pushService, PreferenceService preferenceService,
                      SettingsService settings, LlmGateway llm) {
        this.jdbc = jdbc;
        this.pushService = pushService;
        this.preferenceService = preferenceService;
        this.settings = settings;
        this.llm = llm;
    }

    private static final List<String> STOP_PHRASES = List.of(
            "帮我查一下", "帮我查查", "帮我搜一下", "帮我看看", "帮我查询", "查一下", "查询一下", "搜一下", "搜索一下",
            "有哪些", "有什么", "怎么查", "相关报道", "相关新闻", "相关资讯", "的最新报道", "的最新消息", "的最新动态",
            "的新闻", "的报道", "最新动态", "最新消息", "相关消息");
    private static final List<String> STOP_WORDS = List.of(
            "最近", "近期", "最新", "关于", "请", "麻烦", "一下", "告诉我", "说说", "哪些", "什么", "情况");

    /** Remove conversational filler so natural Chinese questions become keyword terms. */
    public static String cleanLocalQuery(String query) {
        String q = query == null ? "" : query;
        for (String phrase : STOP_PHRASES) q = q.replace(phrase, " ");
        for (String word : STOP_WORDS) q = q.replace(word, " ");
        q = q.replaceAll("[？?！!。，,、；;：:（）()\\[\\]\"“”']", " ");
        q = q.replaceAll("\\s+", " ").trim();
        return q;
    }

    /** Extract bounded OR terms: ASCII words + CJK phrases and their meaningful bigrams. */
    public static List<String> extractSearchTerms(String query) {
        String cleaned = cleanLocalQuery(query);
        List<String> terms = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._+-]*|[\\u4e00-\\u9fff]+").matcher(cleaned);
        while (m.find()) {
            String tok = m.group();
            if (tok.charAt(0) >= 0x4e00 && tok.charAt(0) <= 0x9fff) {
                if (tok.length() <= 6) terms.add(tok);
                if (tok.length() >= 3) {
                    for (int i = 0; i < tok.length() - 1; i++) {
                        String bi = tok.substring(i, i + 2);
                        if (!List.of("最新", "动态", "新闻", "报道", "消息", "情况", "有哪些").contains(bi)) terms.add(bi);
                    }
                }
            } else {
                terms.add(tok.toLowerCase(java.util.Locale.ROOT));
            }
            if (terms.size() >= 10) break;
        }
        return terms.stream().distinct().limit(10).toList();
    }

    @Tool(name = "search_news_archive", description = "按关键词、时间范围和分类检索 PulseWeaver 新闻归档库（支持中文分词与多词模糊召回），返回真实存在的 article_id、标题、摘要与原文链接")
    public String search_news_archive(
            @ToolParam(description = "检索关键词，留空表示最新") String query,
            @ToolParam(description = "检索最近多少小时，默认 168 小时", required = false) Integer hours,
            @ToolParam(description = "限定分类，如 AI/后端/硬件/财经/安全，可空", required = false) String category,
            @ToolParam(description = "返回条数，默认 8，最大 20", required = false) Integer limit) {
        int lim = limit == null ? 8 : Math.max(1, Math.min(20, limit));
        int hrs = hours == null ? 168 : Math.max(1, Math.min(24 * 90, hours));
        long cutoff = TextUtils.now() - hrs * 3600_000L;
        String kw = query == null ? "" : query.trim();
        List<String> terms = extractSearchTerms(kw);
        boolean hasCat = category != null && !category.isBlank() && !category.equals("全部");

        List<Map<String, Object>> rows;
        if (terms.isEmpty()) {
            if (hasCat) {
                rows = jdbc.queryForList("SELECT * FROM events WHERE status NOT IN ('NOISE','MERGED') AND category=? AND updated_at>=? ORDER BY updated_at DESC LIMIT ?",
                        category, cutoff, 60);
            } else {
                rows = jdbc.queryForList("SELECT * FROM events WHERE status NOT IN ('NOISE','MERGED') AND updated_at>=? ORDER BY importance_score DESC, updated_at DESC LIMIT ?",
                        cutoff, 60);
            }
        } else {
            StringBuilder sql = new StringBuilder("SELECT DISTINCT e.* FROM events e LEFT JOIN raw_articles a ON a.event_id=e.id WHERE e.status NOT IN ('NOISE','MERGED') AND e.updated_at>=? ");
            List<Object> args = new ArrayList<>();
            args.add(cutoff);
            if (hasCat) { sql.append("AND e.category=? "); args.add(category); }
            sql.append("AND (");
            for (int i = 0; i < terms.size(); i++) {
                if (i > 0) sql.append(" OR ");
                sql.append("(e.topic_title LIKE ? OR COALESCE(e.summary_json,'') LIKE ? OR a.title LIKE ? OR COALESCE(a.content,'') LIKE ?)");
                String like = "%" + terms.get(i).replace("%", "").replace("_", "") + "%";
                for (int k = 0; k < 4; k++) args.add(like);
            }
            sql.append(") ORDER BY e.importance_score DESC, e.updated_at DESC LIMIT 80");
            rows = jdbc.queryForList(sql.toString(), args.toArray());
        }

        // Rank candidate events by how many search terms match their title/summary/articles
        List<Map<String, Object>> ranked = new ArrayList<>();
        for (Map<String, Object> ev : rows) {
            long eventId = ((Number) ev.get("id")).longValue();
            List<Map<String, Object>> evArts = jdbc.queryForList(
                    "SELECT a.id, a.title, a.url, a.published_at, COALESCE(a.content,'') AS content, s.name AS source_name FROM raw_articles a LEFT JOIN sources s ON s.id=a.source_id WHERE a.event_id=? ORDER BY COALESCE(a.published_at,a.fetched_at) DESC LIMIT 10",
                    eventId);
            String evHay = (Json.str(ev.get("topic_title"), "") + " " + Json.str(ev.get("summary_json"), "")).toLowerCase(java.util.Locale.ROOT);
            int evHits = 0;
            for (String t : terms) if (evHay.contains(t.toLowerCase(java.util.Locale.ROOT))) evHits++;

            Map<String, Object> bestArt = null;
            int bestArtHits = -1;
            for (Map<String, Object> a : evArts) {
                String ah = (Json.str(a.get("title"), "") + " " + Json.str(a.get("content"), "")).toLowerCase(java.util.Locale.ROOT);
                int hits = 0;
                for (String t : terms) if (ah.contains(t.toLowerCase(java.util.Locale.ROOT))) hits++;
                if (hits > bestArtHits) { bestArtHits = hits; bestArt = a; }
            }
            if (!terms.isEmpty() && evHits == 0 && (bestArtHits < 0)) continue;
            int score = evHits * 10 + Math.max(0, bestArtHits) * 5;
            ranked.add(Json.mapOf("ev", ev, "arts", evArts, "bestArt", bestArt == null ? (evArts.isEmpty() ? null : evArts.get(0)) : bestArt, "score", score + Json.dbl(ev.get("importance_score"), 5) * 0.1));
        }
        ranked.sort((a, b) -> Double.compare(Json.dbl(b.get("score"), 0), Json.dbl(a.get("score"), 0)));

        List<Map<String, Object>> articles = new ArrayList<>();
        // One representative per event first, then fill extra slots with secondary articles from top events
        List<Map<String, Object>> candidatesArts = new ArrayList<>();
        for (Map<String, Object> r : ranked) {
            Map<String, Object> best = Json.safeMap(r.get("bestArt"));
            if (best != null && !best.isEmpty()) candidatesArts.add(best);
        }
        for (Map<String, Object> r : ranked) {
            for (Object ao : Json.safeList(r.get("arts"))) {
                Map<String, Object> am = Json.safeMap(ao);
                if (candidatesArts.size() < lim * 2 && candidatesArts.stream().noneMatch(x -> Objects.equals(x.get("id"), am.get("id")))) {
                    candidatesArts.add(am);
                }
            }
        }
        for (Map<String, Object> m : candidatesArts) {
            if (articles.size() >= lim || m == null || m.get("id") == null) break;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("article_id", m.get("id"));
            item.put("event_id", findEventIdForArticle(ranked, ((Number) m.get("id")).longValue()));
            item.put("title", m.get("title"));
            item.put("url", m.get("url"));
            item.put("source_name", m.get("source_name"));
            item.put("published_at", TextUtils.iso(m.get("published_at") instanceof Number n ? n.longValue() : null));
            item.put("excerpt", TextUtils.excerpt(Json.str(m.get("content"), ""), 280));
            articles.add(item);
        }
        if (articles.isEmpty() && hasCat) {
            // Inferred category from natural language can be wrong; retry without hard category constraint
            return search_news_archive(query, hours, null, limit);
        }
        return Json.write(Json.mapOf("count", articles.size(), "query", kw, "matchedTerms", terms, "articles", articles));
    }

    private Long findEventIdForArticle(List<Map<String, Object>> ranked, long articleId) {
        for (Map<String, Object> r : ranked) {
            for (Object ao : Json.safeList(r.get("arts"))) {
                Map<String, Object> a = Json.safeMap(ao);
                if (a.get("id") instanceof Number n && n.longValue() == articleId) {
                    Map<String, Object> ev = Json.safeMap(r.get("ev"));
                    return ((Number) ev.get("id")).longValue();
                }
            }
        }
        return null;
    }

    @Tool(name = "get_event_timeline", description = "获取指定事件的完整时间线演变节点、结构化摘要、多信源分歧与全部关联原文链接；eventId 传 0 或省略时自动选择当前价值分最高的事件")
    public String get_event_timeline(@ToolParam(description = "事件 ID（数字），传 0 表示自动选择当前最高优事件", required = false) Long eventId) {
        boolean autoSelected = eventId == null || eventId <= 0;
        Long targetId = eventId;
        if (autoSelected) {
            List<Long> topIds = jdbc.queryForList("SELECT id FROM events WHERE status IN ('SUMMARIZED','SCORED','NEW') ORDER BY importance_score DESC, updated_at DESC LIMIT 1", Long.class);
            if (topIds.isEmpty()) return Json.write(Map.of("error", "当前事件库为空，请先抓取信源或查看事件库"));
            targetId = topIds.get(0);
        }
        try {
            Map<String, Object> detail = new LinkedHashMap<>(pushServiceEventDetail(targetId));
            detail.put("auto_selected", autoSelected);
            return Json.write(detail);
        } catch (Exception e) {
            return Json.write(Map.of("error", String.valueOf(e.getMessage())));
        }
    }

    private Map<String, Object> pushServiceEventDetail(long eventId) {
        // Loaded via JdbcTemplate directly to keep tools decoupled and traceable
        List<Map<String, Object>> evs = jdbc.queryForList("SELECT * FROM events WHERE id=?", eventId);
        if (evs.isEmpty()) throw ApiException.notFound("事件不存在: " + eventId);
        Map<String, Object> ev = evs.get(0);
        List<Map<String, Object>> timeline = new ArrayList<>();
        for (Map<String, Object> t : jdbc.queryForList("SELECT * FROM event_timeline WHERE event_id=? ORDER BY happened_at ASC", eventId)) {
            timeline.add(Json.mapOf("delta_summary", t.get("delta_summary"), "cited_article_ids", Json.longList(Json.str(t.get("cited_article_ids"), "[]")), "happened_at", TextUtils.iso((Long) t.get("happened_at"))));
        }
        List<Map<String, Object>> articles = new ArrayList<>();
        for (Map<String, Object> a : jdbc.queryForList("SELECT a.id, a.title, a.url, a.content, s.name AS source_name FROM raw_articles a LEFT JOIN sources s ON s.id=a.source_id WHERE a.event_id=? ORDER BY COALESCE(a.published_at,a.fetched_at) DESC LIMIT 10", eventId)) {
            articles.add(Json.mapOf("article_id", a.get("id"), "event_id", eventId, "title", a.get("title"), "url", a.get("url"),
                    "source_name", a.get("source_name"), "excerpt", TextUtils.excerpt(Json.str(a.get("content"), ""), 320)));
        }
        return Json.mapOf("event_id", eventId, "topic_title", ev.get("topic_title"), "importance_score", ev.get("importance_score"),
                "category", ev.get("category"), "summary", Json.map(Json.str(ev.get("summary_json"), "{}")),
                "timeline", timeline, "articles", articles);
    }

    @Tool(name = "read_external_url", description = "抓取用户发来的外部网页正文（已做内网 SSRF 拦截与大小/超时限制），并与归档库历史事件比对")
    public String read_external_url(@ToolParam(description = "外部网页完整 URL，http/https 开头") String url) {
        try {
            Map<String, String> page = SsrfGuard.fetchCleanPage(url);
            double[] vec = TextUtils.localEmbed(page.get("title") + " " + page.get("text"), 256);
            List<Map<String, Object>> events = jdbc.queryForList("SELECT id, topic_title, centroid_vector FROM events WHERE status NOT IN ('NOISE','MERGED') ORDER BY updated_at DESC LIMIT 100");
            List<Map<String, Object>> related = new ArrayList<>();
            for (Map<String, Object> ev : events) {
                double sim = TextUtils.cosine(vec, TextUtils.jsonToVector(Json.str(ev.get("centroid_vector"), "[]")));
                if (sim >= 0.25) related.add(Json.mapOf("event_id", ev.get("id"), "topic_title", ev.get("topic_title"), "similarity", Math.round(sim * 1000.0) / 1000.0));
            }
            related.sort((a, b) -> Double.compare(Json.dbl(b.get("similarity"), 0), Json.dbl(a.get("similarity"), 0)));
            return Json.write(Json.mapOf("url", page.get("url"), "title", page.get("title"), "text", page.get("text"),
                    "relatedEvents", related.stream().limit(3).toList(), "archiveNote", related.isEmpty() ? "当前归档库无直接匹配事件" : "找到相关历史事件"));
        } catch (Exception e) {
            return Json.write(Map.of("url", url == null ? "" : url, "error", String.valueOf(e.getMessage())));
        }
    }

    @Tool(name = "manage_subscription", description = "修改推送订阅/定时规则（Human-in-the-Loop 二次确认）：不会直接改库，只生成确认令牌，用户确认后才执行")
    public String manage_subscription(
            @ToolParam(description = "动作类型: update_cron(改推送时间/Cron), add_block(屏蔽关键词), add_special(特别关注关键词), update_top_n(改每次推送条数)") String action,
            @ToolParam(description = "目标：任务名称或任务 ID，或要加入规则的关键词") String target,
            @ToolParam(description = "新值：时间如 22:00、Cron 表达式，或条数", required = false) String value) {
        String token = UUID.randomUUID().toString().replace("-", "");
        Map<String, Object> params = new HashMap<>();
        String summary;
        String act = action == null ? "" : action.trim();

        switch (act) {
            case "update_cron" -> {
                Long jobId = resolveJobId(target);
                if (jobId == null) return Json.write(Map.of("ok", false, "message", "未找到匹配推送任务: " + target));
                Map<String, Object> job = pushService.getJob(jobId);
                String cron = toCron(value != null ? value : target);
                params.put("jobId", jobId);
                params.put("cronExpr", cron);
                summary = "将推送任务「" + job.get("name") + "」的 Cron 改为 " + cron;
            }
            case "add_block" -> {
                String kw = target == null ? "" : target.trim();
                if (kw.isBlank()) return Json.write(Map.of("ok", false, "message", "屏蔽关键词不能为空"));
                params.put("keyword", kw);
                summary = "将关键词「" + kw + "」加入全局屏蔽名单";
            }
            case "add_special" -> {
                String kw = target == null ? "" : target.trim();
                if (kw.isBlank()) return Json.write(Map.of("ok", false, "message", "关注关键词不能为空"));
                params.put("keyword", kw);
                summary = "将关键词「" + kw + "」加入特别关注（触发快讯加分）";
            }
            case "update_top_n" -> {
                Long jobId = resolveJobId(target);
                int n = value != null ? Integer.parseInt(value.replaceAll("[^0-9]", "")) : 6;
                if (jobId == null) return Json.write(Map.of("ok", false, "message", "未找到匹配推送任务"));
                Map<String, Object> job = pushService.getJob(jobId);
                params.put("jobId", jobId);
                params.put("topN", Math.max(1, Math.min(50, n)));
                summary = "将推送任务「" + job.get("name") + "」的每次推送条数改为 " + params.get("topN");
            }
            default -> {
                return Json.write(Map.of("ok", false, "message", "不支持的订阅操作类型: " + action));
            }
        }

        pendingActions.put(token, new PendingAction(token, act, summary, params, System.currentTimeMillis() + 10 * 60_000L));
        return Json.write(Json.mapOf("requires_confirmation", true, "confirmation_token", token, "summary", summary,
                "action", act, "params", params, "hint", "尚未落库，需用户确认后调用确认接口执行"));
    }

    @Tool(name = "record_feedback", description = "记录用户对事件的反馈（标为噪音 noise / 追踪后续 track），自动更新隐式偏好权重")
    public String record_feedback(
            @ToolParam(description = "关联事件 ID，可空", required = false) Long eventId,
            @ToolParam(description = "反馈类型：noise 或 track") String feedbackType) {
        String type = feedbackType == null ? "track" : feedbackType.toLowerCase();
        Map<String, Object> weights = new LinkedHashMap<>();
        long now = TextUtils.now();
        if (eventId != null && eventId > 0) {
            List<Map<String, Object>> evs = jdbc.queryForList("SELECT topic_title, category FROM events WHERE id=?", eventId);
            if (!evs.isEmpty()) {
                String cat = Json.str(evs.get(0).get("category"), "其他");
                if (type.equals("noise")) {
                    jdbc.update("UPDATE events SET status='NOISE' WHERE id=?", eventId);
                    preferenceService.upsert("default", "TAG", cat, -0.6, false, true);
                    preferenceService.upsert("default", "KEYWORD", TextUtils.excerpt(Json.str(evs.get(0).get("topic_title"), ""), 8), -0.2, false, true);
                    weights.put("categoryWeightDelta", -0.6);
                    weights.put("eventStatus", "NOISE");
                } else {
                    preferenceService.upsert("default", "TAG", cat, 0.8, false, true);
                    jdbc.update("UPDATE events SET importance_score=MIN(10.0, importance_score+0.5) WHERE id=?", eventId);
                    weights.put("categoryWeightDelta", 0.8);
                }
            }
        } else {
            preferenceService.upsert("default", "TAG", "general", type.equals("noise") ? -0.2 : 0.3, false, true);
        }
        return Json.write(Json.mapOf("recorded", true, "feedbackType", type, "eventId", eventId, "weights", weights, "updatedAt", now));
    }

    @Tool(name = "export_markdown_note", description = "将事件结构化摘要、时间线及信源链接（可选附上对话记录）导出为带 YAML Frontmatter 的 Markdown 笔记")
    public String export_markdown_note(
            @ToolParam(description = "事件 ID，传 0 表示自动导出当前最高优事件", required = false) Long eventId,
            @ToolParam(description = "关联对话 Trace ID，可空", required = false) String traceId) {
        if (eventId == null || eventId <= 0) {
            List<Long> topIds = jdbc.queryForList("SELECT id FROM events WHERE status IN ('SUMMARIZED','SCORED','NEW') ORDER BY importance_score DESC, updated_at DESC LIMIT 1", Long.class);
            if (topIds.isEmpty()) return Json.write(Map.of("ok", false, "message", "事件库为空，无可导出事件"));
            eventId = topIds.get(0);
        }
        List<Map<String, Object>> evs = jdbc.queryForList("SELECT * FROM events WHERE id=?", eventId);
        if (evs.isEmpty()) return Json.write(Map.of("ok", false, "message", "事件不存在: " + eventId));
        Map<String, Object> ev = evs.get(0);
        Map<String, Object> summary = Json.map(Json.str(ev.get("summary_json"), "{}"));
        List<Map<String, Object>> arts = jdbc.queryForList("SELECT a.id, a.title, a.url, a.published_at, s.name AS source_name FROM raw_articles a LEFT JOIN sources s ON s.id=a.source_id WHERE a.event_id=?", eventId);
        List<Map<String, Object>> timeline = jdbc.queryForList("SELECT delta_summary, happened_at FROM event_timeline WHERE event_id=? ORDER BY happened_at ASC", eventId);

        StringBuilder md = new StringBuilder();
        md.append("---\ntitle: \"").append(escYaml(Json.str(ev.get("topic_title"), "事件笔记"))).append("\"\n");
        md.append("date: \"").append(TextUtils.iso(TextUtils.now())).append("\"\n");
        md.append("event_id: ").append(eventId).append("\ntags: [PulseWeaver, ").append(Json.str(ev.get("category"), "情报")).append("]\n---\n\n");
        md.append("# ").append(ev.get("topic_title")).append("\n\n");
        md.append("## 核心结论\n\n").append(Json.str(summary.get("headline"), "暂无摘要")).append("\n\n## 关键事实\n\n");
        for (Object kp : Json.safeList(summary.get("key_points"))) {
            if (kp instanceof Map<?, ?> m) {
                Map<String, Object> mm = Json.safeMap(m);
                md.append("- ").append(mm.get("point")).append("（信源: ");
                List<String> links = new ArrayList<>();
                for (Long cid : Json.longList(Json.write(mm.get("cited_article_ids")))) {
                    for (Map<String, Object> a : arts) if (((Number) a.get("id")).longValue() == cid) links.add("[" + a.get("title") + "](" + a.get("url") + ")");
                }
                md.append(String.join(", ", links.isEmpty() ? List.of("归档库") : links)).append("）\n");
            }
        }
        md.append("\n## 事件时间线\n\n");
        for (Map<String, Object> t : timeline) {
            md.append("- ").append(TextUtils.iso((Long) t.get("happened_at"))).append("：").append(t.get("delta_summary")).append('\n');
        }
        md.append("\n## 全部信源\n\n");
        for (Map<String, Object> a : arts) md.append("- [").append(a.get("title")).append("](").append(a.get("url")).append(") — ").append(a.get("source_name")).append('\n');

        if (traceId != null && !traceId.isBlank()) {
            List<String> answers = jdbc.queryForList("SELECT final_answer FROM agent_traces WHERE trace_id=?", String.class, traceId);
            if (!answers.isEmpty() && answers.get(0) != null) md.append("\n## 对话问答记录\n\n").append(answers.get(0)).append('\n');
        }

        String filename = "pulseweaver-event-" + eventId + "-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss")) + ".md";
        try {
            Path dir = Path.of("./data/exports");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(filename), md.toString());
        } catch (Exception e) {
            log.warn("导出 Markdown 文件落盘失败 {}: {}", filename, e.getMessage());
        }
        return Json.write(Json.mapOf("ok", true, "filename", filename, "markdown", md.toString()));
    }

    public Map<String, Object> confirmAction(String token, boolean approved) {
        if (token == null) return Map.of("ok", false, "message", "缺少确认令牌");
        PendingAction pending = pendingActions.get(token);
        if (pending == null || pending.expiresAt() < System.currentTimeMillis()) {
            pendingActions.remove(token);
            return Map.of("ok", false, "message", "确认令牌不存在或已超过 10 分钟有效期");
        }
        pendingActions.remove(token);
        if (!approved) return Map.of("ok", true, "rejected", true, "message", "已取消该操作");

        switch (pending.action()) {
            case "update_cron" -> pushService.updateJob(((Number) pending.params().get("jobId")).longValue(),
                    Map.of("cronExpr", String.valueOf(pending.params().get("cronExpr"))));
            case "add_block" -> {
                String kw = String.valueOf(pending.params().get("keyword"));
                Map<String, Object> rules = new HashMap<>(settings.getFilterRules());
                List<Object> list = new ArrayList<>(Json.safeList(rules.get("blacklistKeywords")));
                if (!list.contains(kw)) list.add(kw);
                rules.put("blacklistKeywords", list);
                settings.saveFilterRules(rules);
                preferenceService.upsert("default", "KEYWORD", kw, -1, true, false);
            }
            case "add_special" -> {
                String kw = String.valueOf(pending.params().get("keyword"));
                Map<String, Object> rules = new HashMap<>(settings.getFilterRules());
                List<Object> list = new ArrayList<>(Json.safeList(rules.get("specialKeywords")));
                if (!list.contains(kw)) list.add(kw);
                rules.put("specialKeywords", list);
                settings.saveFilterRules(rules);
            }
            case "update_top_n" -> pushService.updateJob(((Number) pending.params().get("jobId")).longValue(),
                    Map.of("topN", pending.params().get("topN")));
            default -> { throw ApiException.badRequest("未知操作类型"); }
        }
        return Map.of("ok", true, "applied", true, "message", "已确认执行：" + pending.summary(), "summary", pending.summary());
    }

    private Long resolveJobId(String target) {
        List<Map<String, Object>> jobs = pushService.listJobs();
        if (jobs.isEmpty()) return null;
        if (target == null || target.isBlank()) return ((Number) jobs.get(0).get("id")).longValue();
        String t = target.trim();

        // Numeric ID ONLY when the target itself is an explicit ID, never extract digits from times like "22 点"
        String idMatcherText = t.replaceFirst("^#", "");
        if (idMatcherText.matches("\\d{1,6}") || idMatcherText.matches("^(?:任务|job|Job)\\s*#?\\d{1,6}$")) {
            long id = Long.parseLong(idMatcherText.replaceAll("[^0-9]", ""));
            for (Map<String, Object> j : jobs) if (((Number) j.get("id")).longValue() == id) return id;
            return null;
        }

        // Remove time expressions before matching job names
        String namePart = t.replaceAll("\\d{1,2}\\s*[点时:：]\\s*\\d{0,2}\\s*分?", " ")
                .replace("改到", " ").replace("改成", " ").replace("改为", " ")
                .replace("推送", " ").replace("的", " ").replaceAll("\\s+", " ").trim();
        for (Map<String, Object> j : jobs) {
            String name = Json.str(j.get("name"), "");
            if (name.equals(namePart) || (!namePart.isEmpty() && name.contains(namePart))) {
                return ((Number) j.get("id")).longValue();
            }
        }
        for (Map<String, Object> j : jobs) {
            String name = Json.str(j.get("name"), "");
            boolean hint = (t.contains("晚") && name.contains("晚")) || (t.contains("早") && name.contains("早"))
                    || ((t.contains("快讯") || t.contains("突发")) && (name.contains("快讯") || name.contains("突发")))
                    || (t.contains("周") && name.contains("周"));
            if (hint) return ((Number) j.get("id")).longValue();
        }
        // Generic phrases like "每次推送改成 8 条" may target the default digest job
        if (t.contains("每次") || namePart.equals("推送")) {
            return jobs.stream().filter(j -> "DIGEST".equals(Json.str(j.get("mode"), "DIGEST"))).findFirst()
                    .map(j -> ((Number) j.get("id")).longValue()).orElse(((Number) jobs.get(0).get("id")).longValue());
        }
        return null;
    }

    public static String toCron(String value) {
        if (value == null) return "0 30 8 * * ?";
        String v = value.trim();
        if (v.split("\\s+").length >= 5) return v;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d{1,2})\\s*[点时:：](\\d{1,2})?").matcher(v);
        if (m.find()) {
            int hour = Math.min(23, Integer.parseInt(m.group(1)));
            int min = m.group(2) != null ? Math.min(59, Integer.parseInt(m.group(2))) : 0;
            return String.format("0 %d %d * * ?", min, hour);
        }
        return "0 30 8 * * ?";
    }

    private String escYaml(String s) { return s.replace("\"", "'"); }

    public Map<String, Object> exportMarkdownForEvent(long eventId, String traceId) {
        String raw = export_markdown_note(eventId, traceId);
        Map<String, Object> m = Json.map(raw);
        if (!Json.bool(m.get("ok"), false)) throw ApiException.badRequest(Json.str(m.get("message"), "导出失败"));
        return m;
    }
}
