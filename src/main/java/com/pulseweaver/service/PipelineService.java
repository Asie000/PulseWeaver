package com.pulseweaver.service;

import com.pulseweaver.collect.ParsedEntry;
import com.pulseweaver.common.ApiException;
import com.pulseweaver.common.DbUtil;
import com.pulseweaver.common.Json;
import com.pulseweaver.common.TextUtils;
import com.pulseweaver.config.PulseProperties;
import com.pulseweaver.llm.LlmGateway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class PipelineService {
    private static final Logger log = LoggerFactory.getLogger(PipelineService.class);
    private static final int LOCK_STRIPES = 64;
    private final Object[] summaryLocks = new Object[LOCK_STRIPES];
    private final JdbcTemplate jdbc;
    private final LlmGateway llm;
    private final SettingsService settings;
    private final PreferenceService preferences;
    private final PulseProperties props;
    private final ApplicationEventPublisher publisher;
    private final ConfigService configService;

    public record ScoredEvent(long eventId, double importanceScore) {}
    public record BatchResult(Map<String, Integer> stats) {}

    public PipelineService(JdbcTemplate jdbc, LlmGateway llm, SettingsService settings, PreferenceService preferences,
                           PulseProperties props, ApplicationEventPublisher publisher, ConfigService configService) {
        this.jdbc = jdbc;
        this.llm = llm;
        this.settings = settings;
        this.preferences = preferences;
        this.props = props;
        this.publisher = publisher;
        this.configService = configService;
        for (int i = 0; i < LOCK_STRIPES; i++) summaryLocks[i] = new Object();
    }

    public Map<String, Object> ingest(Map<String, Object> source, List<ParsedEntry> entries) {
        int fetched = 0, urlDedup = 0, simDedup = 0, ruleFiltered = 0, newEvents = 0, updatedEvents = 0;
        long sourceId = ((Number) source.get("id")).longValue();
        double baseWeight = Json.dbl(source.get("baseWeight"), Json.dbl(source.get("base_weight"), 1.0));
        String sourceName = Json.str(source.get("name"), "");
        Map<String, Object> rules = settings.getFilterRules();
        List<String> blacklist = Json.stringList(Json.write(rules.getOrDefault("blacklistKeywords", List.of())));
        int minLen = Json.integer(rules.get("minContentLength"), 60);
        long now = TextUtils.now();

        Set<Long> affectedEvents = new LinkedHashSet<>();
        Set<Long> newEventSet = new LinkedHashSet<>();

        for (ParsedEntry e : entries) {
            fetched++;
            if (e.title() == null || e.title().isBlank()) { ruleFiltered++; continue; }
            String normUrl = TextUtils.normalizeUrl(e.url());
            if (normUrl.isBlank()) { ruleFiltered++; continue; }
            String urlHash = TextUtils.sha256Hex(normUrl);
            Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM raw_articles WHERE url_hash=?", Integer.class, urlHash);
            if (exists != null && exists > 0) { urlDedup++; continue; }

            String content = e.content() == null ? "" : e.content();
            String category = (e.category() != null && !e.category().isBlank()) ? e.category() : Json.str(source.get("category"), classifyCategory(e.title() + " " + content));

            // Rule filter before LLM
            String lower = (e.title() + " " + content).toLowerCase();
            String ruleReason = null;
            for (String kw : blacklist) if (kw != null && !kw.isBlank() && lower.contains(kw.toLowerCase())) ruleReason = "黑名单关键词: " + kw;
            if (ruleReason == null && preferences.isKeywordBlocked(lower)) ruleReason = "用户屏蔽关键词";
            if (ruleReason == null && content.length() < minLen) ruleReason = "正文过短(" + content.length() + "字 < " + minLen + ")";
            if (ruleReason != null) {
                try {
                    jdbc.update("INSERT INTO raw_articles(source_id,url,url_hash,simhash,title,content,author,category,published_at,fetched_at,process_status,noise_reason) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                            sourceId, normUrl, urlHash, TextUtils.simhash(e.title(), content), e.title(), content, e.author(), category,
                            e.publishedAt() != null ? e.publishedAt() : now, now, "NOISE", ruleReason);
                    ruleFiltered++;
                } catch (DuplicateKeyException dup) {
                    urlDedup++;
                }
                continue;
            }

            // Approximate dedup: SimHash Hamming <= 3 in last 48h
            String simhash = TextUtils.simhash(e.title(), content);
            List<String> recentSims = jdbc.queryForList(
                    "SELECT simhash FROM raw_articles WHERE simhash IS NOT NULL AND process_status NOT IN ('NOISE','DUPLICATE') AND fetched_at>=? ORDER BY fetched_at DESC LIMIT 3000",
                    String.class, now - 48 * 3600_000L);
            boolean nearDup = false;
            for (String rs : recentSims) {
                if (TextUtils.hamming(simhash, rs) <= 3) { nearDup = true; break; }
            }
            if (nearDup) {
                try {
                    jdbc.update("INSERT INTO raw_articles(source_id,url,url_hash,simhash,title,content,author,category,published_at,fetched_at,process_status,noise_reason) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                            sourceId, normUrl, urlHash, simhash, e.title(), content, e.author(), category,
                            e.publishedAt() != null ? e.publishedAt() : now, now, "DUPLICATE", "SimHash近似重复(海明距离<=3)");
                    simDedup++;
                } catch (DuplicateKeyException dup) {
                    urlDedup++;
                }
                continue;
            }

            // Semantic clustering against 72h active event centroids (+ lexical safeguard when using local hash embeddings)
            double[] vec = llm.embed(e.title() + " " + TextUtils.excerpt(content, 1200));
            long windowStart = now - props.getCluster().getWindowHours() * 3600_000L;
            List<Map<String, Object>> candidates = jdbc.queryForList(
                    "SELECT id, topic_title, centroid_vector FROM events WHERE status IN ('NEW','PENDING_DELTA','SUMMARIZED','SCORED') AND updated_at>=? AND centroid_vector IS NOT NULL",
                    windowStart);
            boolean remoteEmbedding = llm.isConfigured("embedding");
            Set<String> titleTokens = TextUtils.keywordSet(e.title());
            double bestRank = -1;
            Long bestEventId = null;
            for (Map<String, Object> c : candidates) {
                double[] cv = TextUtils.jsonToVector(Json.str(c.get("centroid_vector"), "[]"));
                double sim = TextUtils.cosine(vec, cv);
                double jac = TextUtils.jaccard(titleTokens, TextUtils.keywordSet(Json.str(c.get("topic_title"), "")));
                boolean hit = sim >= props.getCluster().getThreshold()
                        || (!remoteEmbedding && sim >= 0.40 && jac >= 0.34);
                double rankScore = sim + 0.25 * jac;
                if (hit && rankScore > bestRank) {
                    bestRank = rankScore;
                    bestEventId = ((Number) c.get("id")).longValue();
                }
            }

            long articleId;
            try {
                articleId = insertForId("INSERT INTO raw_articles(source_id,url,url_hash,simhash,embedding_vector,title,content,author,category,published_at,fetched_at,process_status) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                        sourceId, normUrl, urlHash, simhash, TextUtils.vectorToJson(vec), e.title(), content, e.author(), category,
                        e.publishedAt() != null ? e.publishedAt() : now, now, "FETCHED");
            } catch (DuplicateKeyException dup) {
                urlDedup++;
                continue;
            }

            Long eventId;
            if (bestEventId != null) {
                eventId = bestEventId;
                jdbc.update("UPDATE raw_articles SET event_id=?, category=?, process_status='CLUSTERED' WHERE id=?", eventId, category, articleId);
                mergeArticleIntoEvent(eventId, articleId, vec, baseWeight);
                affectedEvents.add(eventId);
                updatedEvents++;
            } else {
                long newEventId = insertForId("INSERT INTO events(topic_title,category,importance_score,centroid_vector,article_count,status,source_weight,preference_score,created_at,updated_at) VALUES(?,?,?,?,1,'NEW',?,?,?,?)",
                        e.title(), category, 5.0, TextUtils.vectorToJson(vec), baseWeight, preferences.preferenceScore(category, e.title(), sourceName), now, now);
                eventId = newEventId;
                jdbc.update("UPDATE raw_articles SET event_id=?, category=?, process_status='CLUSTERED' WHERE id=?", eventId, category, articleId);
                jdbc.update("INSERT INTO event_timeline(event_id,delta_summary,cited_article_ids,happened_at) VALUES(?,?,?,?)",
                        eventId, "事件创建：" + e.title(), Json.write(List.of(articleId)), now);
                affectedEvents.add(eventId);
                newEventSet.add(eventId);
                newEvents++;
            }
        }

        int summarized = 0;
        for (Long eventId : affectedEvents) {
            try {
                if (scoreAndSummarizeEvent(eventId, newEventSet.contains(eventId), false)) summarized++;
            } catch (Exception e) {
                // Single event summarization failure must not abort remaining batch
                log.error("事件 {} 打分/摘要失败，跳过该事件继续处理本批次: {}", eventId, e.getMessage(), e);
            }
        }

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("fetched", fetched);
        stats.put("urlDedup", urlDedup);
        stats.put("simhashDedup", simDedup);
        stats.put("ruleFiltered", ruleFiltered);
        stats.put("newEvents", newEvents);
        stats.put("updatedEvents", updatedEvents);
        stats.put("summarized", summarized);
        synchronized (this) {
            Map<String, Object> counters = configService.getMap("stats.counters", Map.of("urlDedupTotal", 0L, "processedTotal", 0L));
            long uTotal = (long) Json.dbl(counters.get("urlDedupTotal"), 0) + urlDedup;
            long pTotal = (long) Json.dbl(counters.get("processedTotal"), 0) + fetched;
            Map<String, Object> cUpdated = new LinkedHashMap<>();
            cUpdated.put("urlDedupTotal", uTotal);
            cUpdated.put("processedTotal", pTotal);
            configService.putMap("stats.counters", cUpdated, "Cumulative dedup counters");
        }
        return stats;
    }

    private long insertForId(String sql, Object... args) {
        Long id = jdbc.execute((ConnectionCallback<Long>) con -> {
            // Execute INSERT and read generated key on the SAME connection (pool-safe for last_insert_rowid()).
            try (PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    if (rs.next()) return rs.getLong(1);
                } catch (Exception e) {
                    log.debug("JDBC getGeneratedKeys 不可用，改用同连接 last_insert_rowid(): {}", e.getMessage());
                }
                try (Statement st = con.createStatement(); ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
                    if (rs.next()) return rs.getLong(1);
                }
            }
            throw new IllegalStateException("无法获取插入记录主键");
        });
        if (id == null) throw new IllegalStateException("无法获取插入记录主键");
        return id;
    }

    private void mergeArticleIntoEvent(long eventId, long articleId, double[] vec, double sourceWeight) {
        Map<String, Object> ev = jdbc.queryForList("SELECT article_count, centroid_vector FROM events WHERE id=?", eventId).get(0);
        int oldCount = Json.integer(ev.get("article_count"), 1);
        double[] oldVec = TextUtils.jsonToVector(Json.str(ev.get("centroid_vector"), "[]"));
        double[] combined = new double[vec.length];
        for (int i = 0; i < vec.length; i++) {
            double prev = i < oldVec.length ? oldVec[i] : 0;
            combined[i] = (prev * oldCount + vec[i]) / (oldCount + 1);
        }
        jdbc.update("UPDATE events SET centroid_vector=?, article_count=article_count+1, source_weight=((source_weight*?)+?)/(?+1), status='PENDING_DELTA', updated_at=? WHERE id=?",
                TextUtils.vectorToJson(combined), oldCount, sourceWeight, oldCount, TextUtils.now(), eventId);
    }

    /**
     * Layer 1 fast model (or heuristic) scoring + substantive delta check;
     * Layer 2 main model (or fallback model, or local extractive) structured JSON summary.
     */
    /** Striped per-event locking: serializes LLM/summary work for the same event without blocking unrelated events. */
    public boolean scoreAndSummarizeEvent(long eventId, boolean isNew, boolean forceSummary) {
        Object lock = summaryLocks[(int) (Math.abs(eventId % LOCK_STRIPES))];
        synchronized (lock) {
            return doScoreAndSummarizeEvent(eventId, isNew, forceSummary);
        }
    }

    private boolean doScoreAndSummarizeEvent(long eventId, boolean isNew, boolean forceSummary) {
        List<Map<String, Object>> evRows = jdbc.queryForList("SELECT * FROM events WHERE id=?", eventId);
        if (evRows.isEmpty()) return false;
        Map<String, Object> ev = evRows.get(0);
        String status = Json.str(ev.get("status"), "NEW");
        List<Map<String, Object>> articles = jdbc.queryForList("SELECT * FROM raw_articles WHERE event_id=? ORDER BY COALESCE(published_at, fetched_at) DESC LIMIT 12", eventId);
        if (articles.isEmpty()) return false;

        String prevSummary = Json.str(ev.get("summary_json"), "");
        List<Map<String, Object>> newArticles = new ArrayList<>();
        for (Map<String, Object> a : articles) {
            String s = Json.str(a.get("process_status"), "");
            if (!s.equals("SUMMARIZED") || forceSummary) newArticles.add(a);
        }
        if (newArticles.isEmpty()) newArticles = articles.subList(0, Math.min(2, articles.size()));

        // Budget guardrail: pause low-value summarization first
        boolean budgetExceeded = settings.isDailyBudgetExceeded();
        String budgetAction = settings.overBudgetAction();
        double heuristicScore = heuristicScore(articles, ev);
        if (budgetExceeded && (budgetAction.equals("PAUSE_ALL") || (budgetAction.equals("PAUSE_LOW_SCORE") && heuristicScore < Json.dbl(settings.getBudgetPolicy().get("lowScoreThreshold"), 7.0)))) {
            jdbc.update("UPDATE events SET importance_score=?, status=CASE WHEN status='NEW' THEN 'SCORED' ELSE status END, updated_at=? WHERE id=?",
                    heuristicScore, TextUtils.now(), eventId);
            return false;
        }

        // Layer 1: fast model scoring / delta judgment
        boolean substantiveDelta = true;
        String category = Json.str(ev.get("category"), classifyCategory(Json.str(ev.get("topic_title"), "")));
        double importance = heuristicScore;
        if (llm.isConfigured("fast") && (!budgetExceeded || budgetAction.equals("FAST_ONLY") || heuristicScore >= 7.0)) {
            try {
                StringBuilder ab = new StringBuilder();
                for (int i = 0; i < Math.min(4, newArticles.size()); i++) {
                    Map<String, Object> a = newArticles.get(i);
                    ab.append("- [id=").append(a.get("id")).append("] ").append(a.get("title")).append(": ")
                            .append(TextUtils.excerpt(Json.str(a.get("content"), ""), 400)).append('\n');
                }
                List<Map<String, Object>> msgs = List.of(
                        Map.of("role", "system", "content", "你是新闻情报快筛器，只输出严格 JSON：{\"category\":\"AI|后端|硬件|财经|安全|其他\",\"score\":1到10的小数,\"substantiveDelta\":true/false}。若属于旧事件追加报道且只是复述没有新事实，substantiveDelta=false。"),
                        Map.of("role", "user", "content", "当前摘要：" + TextUtils.excerpt(prevSummary, 600) + "\n最新报道：\n" + ab));
                var r = llm.chat("fast", msgs, null, true, 0.0, false);
                Map<String, Object> parsed = Json.map(stripFence(r.content()));
                category = Json.str(parsed.get("category"), category);
                importance = Math.max(1, Math.min(10, Json.dbl(parsed.get("score"), heuristicScore)));
                substantiveDelta = isNew || forceSummary || Json.bool(parsed.get("substantiveDelta"), true);
            } catch (Exception e) {
                // Keep heuristic values on fast model failure
                log.warn("事件 {} 快筛模型调用失败，回退启发式打分: {}", eventId, e.getMessage());
            }
        } else if (!isNew && !forceSummary) {
            substantiveDelta = hasSubstantiveDelta(articles, prevSummary);
        }

        double prefScore = preferences.preferenceScore(category, Json.str(ev.get("topic_title"), ""), "");
        jdbc.update("UPDATE events SET importance_score=?, category=?, preference_score=? WHERE id=?", importance, category, prefScore, eventId);
        jdbc.update("UPDATE raw_articles SET category=? WHERE event_id=? AND process_status IN ('FETCHED','CLUSTERED')", category, eventId);

        if (!substantiveDelta) {
            jdbc.update("UPDATE events SET status=CASE WHEN summary_json IS NOT NULL AND summary_json!='' THEN 'SUMMARIZED' ELSE status END WHERE id=?", eventId);
            return false;
        }

        // Layer 2: structured summary via main model with fallback, or local extractive
        Map<String, Object> summary = null;
        String summaryModel = "local-extractive";
        boolean usedFallback = false;
        boolean useMain = !budgetExceeded && llm.isConfigured("main");
        boolean useFastForSummary = budgetExceeded && budgetAction.equals("FAST_ONLY") && llm.isConfigured("fast");
        if (useMain || useFastForSummary) {
            try {
                StringBuilder context = new StringBuilder();
                for (Map<String, Object> a : articles) {
                    context.append("文章 id=").append(a.get("id")).append(" | 标题: ").append(a.get("title"))
                            .append(" | 正文: ").append(TextUtils.excerpt(Json.str(a.get("content"), ""), 700)).append('\n');
                }
                List<Map<String, Object>> msgs = List.of(
                        Map.of("role", "system", "content", "你是科技情报主编。基于给定信源输出严格 JSON，不要编造信源之外的事实，格式：{\"headline\":\"一句话结论\",\"key_points\":[{\"point\":\"关键事实\",\"cited_article_ids\":[文章id]}],\"perspectives\":[\"多信源分歧或补充视角\"],\"delta_note\":\"本次新增变化或首次要点\"}。key_points 3-5 条，cited_article_ids 只能引用输入里真实存在的 id。"),
                        Map.of("role", "user", "content", "旧摘要（可能为空）：" + TextUtils.excerpt(prevSummary, 500) + "\n\n本次信源：\n" + context));
                var r = useFastForSummary
                        ? llm.chat("fast", msgs, null, true, 0.2, true)
                        : llm.chatWithFallback("main", msgs, null, true, 0.2);
                summary = sanitizeSummary(Json.map(stripFence(r.content())), articles);
                summaryModel = r.modelUsed();
                usedFallback = r.isFallback() || useFastForSummary;
            } catch (Exception e) {
                summary = null;
                log.warn("事件 {} 远程 LLM 摘要失败，回退本地抽取摘要: {}", eventId, e.getMessage());
            }
        }
        if (summary == null) {
            summary = localSummary(articles, newArticles, isNew, ev);
        }

        long now = TextUtils.now();
        jdbc.update("UPDATE events SET summary_json=?, status='SUMMARIZED', article_count=?, updated_at=? WHERE id=?",
                Json.write(summary), ((Number) articlesTotal(eventId)).intValue(), now, eventId);
        jdbc.update("UPDATE raw_articles SET process_status='SUMMARIZED' WHERE event_id=?", eventId);

        String delta = Json.str(summary.get("delta_note"), Json.str(summary.get("headline"), "事件更新"));
        List<Long> cited = new ArrayList<>();
        for (Object kp : Json.safeList(summary.get("key_points"))) {
            if (kp instanceof Map<?, ?> m) cited.addAll(Json.longList(Json.write(m.get("cited_article_ids"))));
        }
        if (cited.isEmpty()) cited = articles.stream().limit(3).map(a -> ((Number) a.get("id")).longValue()).toList();
        jdbc.update("INSERT INTO event_timeline(event_id,delta_summary,cited_article_ids,happened_at) VALUES(?,?,?,?)",
                eventId, delta, Json.write(cited), now);

        // Publish breaking eligibility event (PushService decides score >= 9 / special keywords + DND)
        publisher.publishEvent(new ScoredEvent(eventId, importance));

        return true;
    }

    private long articlesTotal(long eventId) {
        Long c = jdbc.queryForObject("SELECT COUNT(*) FROM raw_articles WHERE event_id=?", Long.class, eventId);
        return c == null ? 0 : c;
    }

    private double heuristicScore(List<Map<String, Object>> articles, Map<String, Object> ev) {
        String text = (Json.str(ev.get("topic_title"), "") + " " + articles.stream().limit(5).map(a -> Json.str(a.get("title"), "")).reduce("", (a, b) -> a + " " + b)).toLowerCase();
        double score = 4.5 + Math.min(2.0, Json.dbl(ev.get("source_weight"), 1.0));
        String[] boosts = {"发布", "推出", "开源", "漏洞", "cve-", "融资", "收购", "官宣", "突破", "重大", "紧急", "发布", "gpt", "claude", "gemini", "qwen", "deepseek", "security", "release", "launch", "billion"};
        for (String b : boosts) if (text.contains(b)) score += 0.45;
        List<String> special = Json.stringList(Json.write(settings.getFilterRules().get("specialKeywords")));
        for (String kw : special) if (kw != null && !kw.isBlank() && text.contains(kw.toLowerCase())) score += 2.2;
        score = Math.min(10, Math.max(1, score));
        return Math.round(score * 10.0) / 10.0;
    }

    public boolean isSpecialKeywordHit(long eventId) {
        List<String> titles = jdbc.queryForList("SELECT title FROM raw_articles WHERE event_id=?", String.class, eventId);
        String joined = String.join(" ", titles).toLowerCase();
        List<String> special = Json.stringList(Json.write(settings.getFilterRules().get("specialKeywords")));
        for (String kw : special) if (kw != null && !kw.isBlank() && joined.contains(kw.toLowerCase())) return true;
        return false;
    }

    private boolean hasSubstantiveDelta(List<Map<String, Object>> articles, String prevSummary) {
        String newText = newArticlesText(articles);
        String lower = newText.toLowerCase();
        String[] signalWords = {"确认", "宣布", "正式", "修复", "补丁", "延期", "回应", "财报", "公布", "价格", "上线", "封号", "漏洞利用", "补丁", "confirmed", "released", "patched", "price"};
        for (String w : signalWords) if (lower.contains(w) && !prevSummary.toLowerCase().contains(w)) return true;
        // New percentage/number facts not present in old summary
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\d+(\\.\\d+)?%").matcher(newText);
        while (m.find()) if (!prevSummary.contains(m.group())) return true;
        return false;
    }

    private String newArticlesText(List<Map<String, Object>> articles) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(3, articles.size()); i++) sb.append(articles.get(i).get("title")).append(' ').append(TextUtils.excerpt(Json.str(articles.get(i).get("content"), ""), 300)).append('\n');
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> sanitizeSummary(Map<String, Object> raw, List<Map<String, Object>> articles) {
        Set<Long> validIds = new HashSet<>();
        for (Map<String, Object> a : articles) validIds.add(((Number) a.get("id")).longValue());
        String headline = Json.str(raw.get("headline"), "");
        List<Map<String, Object>> kps = new ArrayList<>();
        for (Object kp : Json.safeList(raw.get("key_points"))) {
            if (kp instanceof Map<?, ?> m) {
                Map<String, Object> mm = Json.safeMap(m);
                String point = Json.str(mm.get("point"), Json.str(mm.get("text"), ""));
                List<Long> cited = Json.longList(Json.write(mm.get("cited_article_ids"))).stream().filter(validIds::contains).distinct().toList();
                if (!point.isBlank() && !cited.isEmpty()) kps.add(Json.mapOf("point", point, "cited_article_ids", cited));
            } else if (kp != null && validIds != null && !validIds.isEmpty()) {
                kps.add(Json.mapOf("point", kp.toString(), "cited_article_ids", List.of(articles.get(0).get("id"))));
            }
        }
        if (headline.isBlank() || kps.isEmpty()) return null;
        List<String> perspectives = new ArrayList<>();
        for (Object p : Json.safeList(raw.get("perspectives"))) if (p != null) perspectives.add(p instanceof Map<?, ?> ? Json.str(Json.safeMap(p).get("viewpoint"), Json.write(p)) : p.toString());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("headline", headline);
        out.put("key_points", kps);
        out.put("perspectives", perspectives);
        out.put("delta_note", Json.str(raw.get("delta_note"), ""));
        return out;
    }

    private Map<String, Object> localSummary(List<Map<String, Object>> articles, List<Map<String, Object>> newArticles, boolean isNew, Map<String, Object> ev) {
        List<Map<String, Object>> kps = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Map<String, Object> a : newArticles) {
            String sentence = firstSentences(Json.str(a.get("content"), ""), 130);
            if (sentence.isBlank()) sentence = Json.str(a.get("title"), "");
            if (seen.add(sentence)) {
                kps.add(Json.mapOf("point", sentence, "cited_article_ids", List.of(a.get("id"))));
                if (kps.size() >= 3) break;
            }
        }
        if (kps.isEmpty()) {
            Map<String, Object> a0 = articles.get(0);
            kps.add(Json.mapOf("point", Json.str(a0.get("title"), ""), "cited_article_ids", List.of(a0.get("id"))));
        }
        List<String> perspectives = new ArrayList<>();
        Set<String> sources = new LinkedHashSet<>();
        for (Map<String, Object> a : articles) {
            Long sid = ((Number) a.get("source_id")).longValue();
            String sname = jdbc.query("SELECT name FROM sources WHERE id=?", rs -> rs.next() ? rs.getString(1) : "信源" + sid, sid);
            sources.add(sname);
        }
        if (sources.size() > 1) {
            perspectives.add("共有 " + sources.size() + " 个独立信源跟进（" + String.join("、", sources.stream().limit(3).toList()) + "），核心事实一致，细节侧重各有不同。");
        } else {
            perspectives.add("当前报道主要来自 " + (sources.isEmpty() ? "单一信源" : sources.iterator().next()) + "，其他信源观点持续收集中。");
        }
        String firstTitle = Json.str(articles.get(0).get("title"), Json.str(ev.get("topic_title"), ""));
        String deltaNote = isNew ? "首次聚合 " + articles.size() + " 篇报道，核心结论已提炼。" : "最新进展来自 " + newArticles.size() + " 篇新增信源：" + Json.str(newArticles.get(0).get("title"), "");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("headline", TextUtils.excerpt(firstTitle, 80));
        out.put("key_points", kps);
        out.put("perspectives", perspectives);
        out.put("delta_note", TextUtils.excerpt(deltaNote, 200));
        return out;
    }

    private String firstSentences(String text, int max) {
        String clean = text.replaceAll("\\s+", " ").trim();
        if (clean.isEmpty()) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[^。！？!?\\n]{10,}[。！？!?]").matcher(clean);
        StringBuilder sb = new StringBuilder();
        while (m.find() && sb.length() < max) sb.append(m.group());
        if (sb.length() == 0) sb.append(TextUtils.excerpt(clean, max));
        return TextUtils.excerpt(sb.toString().trim(), max);
    }

    public String classifyCategory(String text) {
        String t = text == null ? "" : text.toLowerCase();
        if (t.contains("gpt") || t.contains("claude") || t.contains("模型") || t.contains("openai") || t.contains("llm") || t.contains("ai ") || t.contains("智能体")) return "AI";
        if (t.contains("漏洞") || t.contains("cve") || t.contains("安全") || t.contains("勒索")) return "安全";
        if (t.contains("芯片") || t.contains("gpu") || t.contains("英伟达") || t.contains("nvidia") || t.contains("硬件")) return "硬件";
        if (t.contains("财报") || t.contains("融资") || t.contains("股价") || t.contains("收购") || t.contains("市值")) return "财经";
        if (t.contains("java") || t.contains("spring") || t.contains("rust") || t.contains("后端") || t.contains("数据库")) return "后端";
        return "其他";
    }

    public String stripFence(String s) {
        if (s == null) return "{}";
        String t = s.trim();
        if (t.startsWith("```")) {
            int firstNl = t.indexOf('\n');
            int end = t.lastIndexOf("```");
            if (firstNl > 0 && end > firstNl) t = t.substring(firstNl + 1, end).trim();
        }
        int objStart = t.indexOf('{');
        int objEnd = t.lastIndexOf('}');
        if (objStart >= 0 && objEnd > objStart) return t.substring(objStart, objEnd + 1);
        return t;
    }

    public Map<String, Object> mergeEvents(long targetId, List<Long> sourceIds) {
        if (targetId <= 0 || sourceIds == null || sourceIds.isEmpty()) throw ApiException.badRequest("请指定目标事件与待合并事件");
        List<String> targetStatus = jdbc.queryForList("SELECT status FROM events WHERE id=?", String.class, targetId);
        if (targetStatus.isEmpty()) throw ApiException.notFound("目标事件不存在: " + targetId);
        if ("MERGED".equals(targetStatus.get(0))) throw ApiException.badRequest("目标事件已被合并，请选择有效事件");
        List<Long> validSources = sourceIds.stream().filter(sid -> sid != null && sid != targetId).distinct()
                .filter(sid -> {
                    List<String> st = jdbc.queryForList("SELECT status FROM events WHERE id=?", String.class, sid);
                    return !st.isEmpty() && !"MERGED".equals(st.get(0));
                }).toList();
        if (validSources.isEmpty()) throw ApiException.badRequest("没有可合并的有效来源事件");
        for (Long sid : validSources) {
            jdbc.update("UPDATE raw_articles SET event_id=? WHERE event_id=?", targetId, sid);
            jdbc.update("UPDATE event_timeline SET event_id=? WHERE event_id=?", targetId, sid);
            jdbc.update("UPDATE events SET status='MERGED', article_count=0, updated_at=? WHERE id=?", TextUtils.now(), sid);
        }
        recomputeCentroid(targetId);
        jdbc.update("UPDATE raw_articles SET process_status='CLUSTERED' WHERE event_id=?", targetId);
        scoreAndSummarizeEvent(targetId, false, true);
        return eventDetail(targetId);
    }

    public Map<String, Object> splitEvent(long eventId, List<Long> articleIds, String topicTitle) {
        if (articleIds == null || articleIds.isEmpty()) throw ApiException.badRequest("请选择要拆分出的文章");
        List<Long> owned = jdbc.queryForList("SELECT id FROM raw_articles WHERE event_id=?", Long.class, eventId);
        List<Long> valid = articleIds.stream().filter(owned::contains).distinct().toList();
        if (valid.isEmpty()) throw ApiException.badRequest("所选文章不属于该事件");
        if (valid.size() >= owned.size()) throw ApiException.badRequest("拆分时原事件至少保留一篇文章");

        String placeholders = String.join(",", java.util.Collections.nCopies(valid.size(), "?"));
        List<Map<String, Object>> firstRows = jdbc.queryForList("SELECT * FROM raw_articles WHERE id=?", valid.get(0));
        String firstTitle = topicTitle == null || topicTitle.isBlank() ? Json.str(firstRows.get(0).get("title"), "拆分事件") : topicTitle;
        double[] centroid = meanArticleVectors(valid);
        long now = TextUtils.now();
        long newId = insertForId("INSERT INTO events(topic_title,category,importance_score,centroid_vector,article_count,status,source_weight,preference_score,created_at,updated_at) VALUES(?,?,5.0,?,?, 'NEW',1.0,5.0,?,?)",
                firstTitle, classifyCategory(firstTitle), TextUtils.vectorToJson(centroid), valid.size(), now, now);
        jdbc.update("UPDATE raw_articles SET event_id=?, process_status='CLUSTERED' WHERE id IN (" + placeholders + ")", prependArgs(newId, valid));

        // Remove stale timeline nodes on original event that only reference moved articles
        Set<Long> movedSet = new HashSet<>(valid);
        for (Map<String, Object> t : jdbc.queryForList("SELECT id, cited_article_ids FROM event_timeline WHERE event_id=?", eventId)) {
            List<Long> cited = Json.longList(Json.str(t.get("cited_article_ids"), "[]"));
            if (!cited.isEmpty() && movedSet.containsAll(cited)) {
                jdbc.update("DELETE FROM event_timeline WHERE id=?", t.get("id"));
            }
        }

        recomputeCentroid(eventId);
        jdbc.update("UPDATE raw_articles SET process_status='CLUSTERED' WHERE event_id=?", eventId);
        scoreAndSummarizeEvent(newId, true, true);
        scoreAndSummarizeEvent(eventId, false, true);
        return eventDetail(newId);
    }

    private double[] meanArticleVectors(List<Long> ids) {
        String ph = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        List<String> vecsJson = jdbc.queryForList("SELECT embedding_vector FROM raw_articles WHERE id IN (" + ph + ") AND embedding_vector IS NOT NULL", String.class, ids.toArray());
        List<double[]> vecs = new ArrayList<>();
        for (String v : vecsJson) vecs.add(TextUtils.jsonToVector(v));
        return TextUtils.meanVector(vecs, 256);
    }

    private void recomputeCentroid(long eventId) {
        List<String> vecsJson = jdbc.queryForList("SELECT embedding_vector FROM raw_articles WHERE event_id=? AND embedding_vector IS NOT NULL LIMIT 60", String.class, eventId);
        List<double[]> vecs = new ArrayList<>();
        for (String v : vecsJson) vecs.add(TextUtils.jsonToVector(v));
        double[] mean = TextUtils.meanVector(vecs, 256);
        jdbc.update("UPDATE events SET centroid_vector=?, article_count=(SELECT COUNT(*) FROM raw_articles WHERE event_id=?) WHERE id=?", TextUtils.vectorToJson(mean), eventId, eventId);
    }

    private Object[] prependArgs(Object first, List<Long> rest) {
        List<Object> args = new ArrayList<>();
        args.add(first);
        args.addAll(rest);
        return args.toArray();
    }

    public Map<String, Object> eventDetail(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM events WHERE id=?", id);
        if (rows.isEmpty()) throw ApiException.notFound("事件不存在");
        Map<String, Object> ev = DbUtil.camelRow(rows.get(0));
        List<Map<String, Object>> arts = DbUtil.camelRows(jdbc.queryForList("SELECT a.id, a.source_id, s.name AS source_name, a.title, a.url, a.published_at, a.process_status FROM raw_articles a LEFT JOIN sources s ON s.id=a.source_id WHERE a.event_id=? ORDER BY COALESCE(a.published_at, a.fetched_at) DESC", id));
        List<Map<String, Object>> timeline = new ArrayList<>();
        for (Map<String, Object> t : DbUtil.camelRows(jdbc.queryForList("SELECT * FROM event_timeline WHERE event_id=? ORDER BY happened_at ASC", id))) {
            t.put("citedIds", Json.longList(Json.str(t.get("citedArticleIds"), "[]")));
            t.put("happenedAtIso", TextUtils.iso((Long) t.get("happenedAt")));
            timeline.add(t);
        }
        ev.put("summary", Json.map(Json.str(rows.get(0).get("summary_json"), "{}")));
        ev.put("articles", arts);
        ev.put("timeline", timeline);
        return ev;
    }
}
