package com.pulseweaver.service;

import com.pulseweaver.bot.SsrfGuard;
import com.pulseweaver.common.ApiException;
import com.pulseweaver.common.DbUtil;
import com.pulseweaver.common.Json;
import com.pulseweaver.common.TextUtils;
import com.pulseweaver.collect.FeedParser;
import com.pulseweaver.collect.ParsedEntry;
import com.pulseweaver.config.PulseProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class SourceService {
    private static final Logger log = LoggerFactory.getLogger(SourceService.class);
    private final JdbcTemplate jdbc;
    private final FeedParser feedParser;
    private final PipelineService pipelineService;
    private final PulseProperties props;
    private final HttpClient httpClient;

    public record FetchOutcome(boolean success, boolean notModified, long elapsedMs, String error,
                               List<ParsedEntry> entries, Map<String, Object> ingestStats) {}

    public SourceService(JdbcTemplate jdbc, FeedParser feedParser, PipelineService pipelineService, PulseProperties props) {
        this.jdbc = jdbc;
        this.feedParser = feedParser;
        this.pipelineService = pipelineService;
        this.props = props;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public List<Map<String, Object>> list() {
        return DbUtil.camelRows(jdbc.queryForList("SELECT * FROM sources ORDER BY id ASC"));
    }

    public Map<String, Object> get(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM sources WHERE id=?", id);
        if (rows.isEmpty()) throw ApiException.notFound("信源不存在: " + id);
        return DbUtil.camelRow(rows.get(0));
    }

    public Map<String, Object> create(Map<String, Object> body) {
        String name = Json.str(body.get("name"), "").trim();
        String url = normalizeRssUrl(Json.str(body.get("url"), "").trim(), Json.str(body.get("rsshubBase"), null));
        if (name.isEmpty()) throw ApiException.badRequest("信源名称不能为空");
        if (url.isEmpty()) throw ApiException.badRequest("信源 URL 不能为空");
        if (!url.startsWith("http://") && !url.startsWith("https://")) throw ApiException.badRequest("信源 URL 必须以 http:// 或 https:// 开头");
        SsrfGuard.assertStaticSafeUrl(url, props.isSsrfAllowPrivate());
        String type = Json.str(body.get("type"), "RSS").toUpperCase();
        String category = Json.str(body.get("category"), "未分类");
        double weight = Json.dbl(body.get("baseWeight"), 1.0);
        long now = TextUtils.now();
        try {
            jdbc.update("INSERT INTO sources(name,type,url,category,base_weight,status,fail_count,created_at) VALUES(?,?,?,?,?,'ACTIVE',0,?)",
                    name, type, url, category, weight, now);
        } catch (RuntimeException e) {
            if (isUniqueViolation(e)) throw ApiException.badRequest("该信源 URL 已存在");
            throw e;
        }
        List<Long> ids = jdbc.queryForList("SELECT id FROM sources WHERE url=?", Long.class, url);
        return get(ids.get(0));
    }

    public Map<String, Object> update(long id, Map<String, Object> body) {
        Map<String, Object> cur = get(id);
        String name = Json.str(body.get("name"), Json.str(cur.get("name"), ""));
        String url = normalizeRssUrl(Json.str(body.get("url"), Json.str(cur.get("url"), "")).trim(), Json.str(body.get("rsshubBase"), null));
        String type = Json.str(body.get("type"), Json.str(cur.get("type"), "RSS"));
        String category = Json.str(body.get("category"), Json.str(cur.get("category"), ""));
        if (!url.startsWith("http://") && !url.startsWith("https://")) throw ApiException.badRequest("信源 URL 必须以 http:// 或 https:// 开头");
        SsrfGuard.assertStaticSafeUrl(url, props.isSsrfAllowPrivate());
        double weight = Json.dbl(body.get("baseWeight"), Json.dbl(cur.get("baseWeight"), 1.0));
        String status = Json.str(body.get("status"), Json.str(cur.get("status"), "ACTIVE"));
        try {
            jdbc.update("UPDATE sources SET name=?, url=?, type=?, category=?, base_weight=?, status=? WHERE id=?",
                    name, url, type, category, weight, status, id);
        } catch (RuntimeException e) {
            if (isUniqueViolation(e)) throw ApiException.badRequest("该信源 URL 已存在");
            throw e;
        }
        return get(id);
    }

    @Transactional
    public void delete(long id) {
        get(id);
        List<Long> affectedEventIds = jdbc.queryForList("SELECT DISTINCT event_id FROM raw_articles WHERE source_id=? AND event_id IS NOT NULL", Long.class, id);
        jdbc.update("DELETE FROM raw_articles WHERE source_id=?", id);
        jdbc.update("DELETE FROM sources WHERE id=?", id);
        for (Long eid : affectedEventIds) {
            Integer remaining = jdbc.queryForObject("SELECT COUNT(*) FROM raw_articles WHERE event_id=?", Integer.class, eid);
            if (remaining == null || remaining == 0) {
                jdbc.update("DELETE FROM event_timeline WHERE event_id=?", eid);
                jdbc.update("DELETE FROM push_deliveries WHERE event_id=?", eid);
                jdbc.update("DELETE FROM events WHERE id=?", eid);
            } else {
                jdbc.update("UPDATE events SET article_count=?, updated_at=? WHERE id=?", remaining, TextUtils.now(), eid);
            }
        }
    }

    public FetchOutcome fetch(long id, boolean persist) {
        Map<String, Object> src = get(id);
        long start = System.currentTimeMillis();
        String url = Json.str(src.get("url"), "");
        try {
            String currentUrl = url;
            HttpResponse<String> resp = null;
            for (int hop = 0; hop <= 3; hop++) {
                SsrfGuard.assertSafeUrl(currentUrl, props.isSsrfAllowPrivate());
                HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(currentUrl))
                        .timeout(Duration.ofSeconds(15))
                        .header("User-Agent", "PulseWeaver/1.0 (+RSS Intelligence Bot)")
                        .header("Accept", "application/rss+xml, application/atom+xml, application/xml, application/json, text/xml, */*");
                if (persist) {
                    Object etag = src.get("etag");
                    if (etag != null && !etag.toString().isBlank()) rb.header("If-None-Match", etag.toString());
                    Object lm = src.get("lastModified");
                    if (lm != null && !lm.toString().isBlank()) rb.header("If-Modified-Since", lm.toString());
                }
                resp = httpClient.send(rb.GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int code = resp.statusCode();
                if (code >= 300 && code < 400 && resp.headers().firstValue("Location").isPresent()) {
                    if (hop == 3) return fail(id, persist, System.currentTimeMillis() - start, "重定向次数超过上限(3)");
                    currentUrl = URI.create(currentUrl).resolve(resp.headers().firstValue("Location").get()).toString();
                    continue;
                }
                break;
            }
            if (resp == null) return fail(id, persist, System.currentTimeMillis() - start, "请求未返回响应");
            long elapsed = System.currentTimeMillis() - start;
            if (persist) {
                if (resp.statusCode() == 304) {
                    jdbc.update("UPDATE sources SET last_fetched_at=?, fail_count=0, status=CASE WHEN status='CIRCUIT_OPEN' THEN 'ACTIVE' ELSE status END WHERE id=?",
                            TextUtils.now(), id);
                    return new FetchOutcome(true, true, elapsed, null, List.of(), Map.of("fetched", 0));
                }
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    return fail(id, persist, elapsed, "HTTP " + resp.statusCode());
                }
            } else if (resp.statusCode() == 304) {
                return new FetchOutcome(true, true, elapsed, null, List.of(), Map.of("fetched", 0));
            } else if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                return new FetchOutcome(false, false, elapsed, "HTTP " + resp.statusCode(), List.of(), Map.of());
            }

            String bodyStr = resp.body();
            if (bodyStr.length() > 12_000_000) bodyStr = bodyStr.substring(0, 12_000_000);
            List<ParsedEntry> entries = feedParser.parse(Json.str(src.get("type"), "RSS"), bodyStr, Json.str(src.get("category"), null));
            if (persist) {
                String etag = resp.headers().firstValue("ETag").orElse(null);
                String lm = resp.headers().firstValue("Last-Modified").orElse(null);
                jdbc.update("UPDATE sources SET etag=COALESCE(?,etag), last_modified=COALESCE(?,last_modified), last_fetched_at=?, fail_count=0, status=CASE WHEN status='CIRCUIT_OPEN' THEN 'ACTIVE' ELSE status END WHERE id=?",
                        etag, lm, TextUtils.now(), id);
            }
            Map<String, Object> stats = persist ? pipelineService.ingest(src, entries) : Map.of("parsed", entries.size());
            return new FetchOutcome(true, false, elapsed, null, entries, stats);
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - start;
            return fail(id, persist, elapsed, e.getClass().getSimpleName() + ": " + (e.getMessage() == null ? "抓取失败" : e.getMessage()));
        }
    }

    private FetchOutcome fail(long id, boolean persist, long elapsed, String message) {
        if (persist) {
            jdbc.update("UPDATE sources SET fail_count=fail_count+1, last_fetched_at=?, status=CASE WHEN fail_count+1>=5 THEN 'CIRCUIT_OPEN' ELSE status END WHERE id=?",
                    TextUtils.now(), id);
        }
        return new FetchOutcome(false, false, elapsed, message, List.of(), Map.of());
    }

    public Map<String, Object> testFetch(long id) {
        Map<String, Object> src = get(id);
        FetchOutcome out = fetch(id, false);
        Map<String, Object> result = new HashMap<>();
        result.put("ok", out.success());
        result.put("notModified", out.notModified());
        result.put("elapsedMs", out.elapsedMs());
        result.put("error", out.error());
        List<Map<String, Object>> preview = new ArrayList<>();
        int limit = Math.min(5, out.entries().size());
        for (int i = 0; i < limit; i++) {
            ParsedEntry e = out.entries().get(i);
            String norm = TextUtils.normalizeUrl(e.url());
            String hash = TextUtils.sha256Hex(norm);
            String sim = TextUtils.simhash(e.title(), e.content());
            String dedup = "NEW";
            Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM raw_articles WHERE url_hash=?", Integer.class, hash);
            if (count != null && count > 0) dedup = "URL_DUPLICATE";
            else {
                List<String> sims = jdbc.queryForList("SELECT simhash FROM raw_articles WHERE simhash IS NOT NULL AND fetched_at>=? LIMIT 1000",
                        String.class, TextUtils.now() - 48 * 3600_000L);
                for (String s : sims) {
                    if (TextUtils.hamming(sim, s) <= 3) { dedup = "SIMHASH_DUPLICATE"; break; }
                }
            }
            Map<String, Object> item = new HashMap<>();
            item.put("title", e.title());
            item.put("url", norm);
            item.put("excerpt", TextUtils.excerpt(e.content(), 220));
            item.put("publishedAt", TextUtils.iso(e.publishedAt()));
            item.put("dedupStatus", dedup);
            preview.add(item);
        }
        result.put("items", preview);
        result.put("sourceName", src.get("name"));
        return result;
    }

    public Map<String, Object> fetchNow(long id) {
        FetchOutcome out = fetch(id, true);
        Map<String, Object> result = new HashMap<>();
        result.put("ok", out.success());
        result.put("notModified", out.notModified());
        result.put("elapsedMs", out.elapsedMs());
        result.put("error", out.error());
        result.put("stats", out.ingestStats());
        result.put("source", get(id));
        return result;
    }

    public Map<String, Object> fetchAll() {
        List<Map<String, Object>> sources = DbUtil.camelRows(jdbc.queryForList("SELECT id, name FROM sources WHERE status='ACTIVE' ORDER BY id"));
        int okCount = 0, failCount = 0, notModified = 0;
        Map<String, Integer> totals = new HashMap<>();
        totals.put("fetched", 0); totals.put("urlDedup", 0); totals.put("simhashDedup", 0);
        totals.put("ruleFiltered", 0); totals.put("newEvents", 0); totals.put("updatedEvents", 0);
        List<String> errors = java.util.Collections.synchronizedList(new ArrayList<>());
        // Bounded concurrency (4 workers) + per-source overall cap so slow/broken feeds cannot stall the whole request
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        List<java.util.concurrent.Future<Map<String, Object>>> futures = new ArrayList<>();
        try {
            for (Map<String, Object> s : sources) {
                long sid = ((Number) s.get("id")).longValue();
                String name = Json.str(s.get("name"), String.valueOf(sid));
                futures.add(pool.submit(() -> {
                    FetchOutcome out = fetch(sid, true);
                    Map<String, Object> r = new HashMap<>();
                    r.put("ok", out.success());
                    r.put("notModified", out.notModified());
                    r.put("error", out.error());
                    r.put("name", name);
                    r.put("stats", out.ingestStats());
                    return r;
                }));
            }
            for (java.util.concurrent.Future<Map<String, Object>> f : futures) {
                Map<String, Object> r;
                try {
                    r = f.get(25, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Exception ex) {
                    f.cancel(true);
                    r = Map.of("ok", false, "notModified", false, "error", "抓取超时或异常", "name", "信源", "stats", Map.of());
                }
                if (!Json.bool(r.get("ok"), false)) { failCount++; errors.add(Json.str(r.get("name"), "") + ": " + Json.str(r.get("error"), "失败")); }
                else if (Json.bool(r.get("notModified"), false)) notModified++;
                else okCount++;
                Map<String, Object> st = Json.safeMap(r.get("stats"));
                for (Map.Entry<String, Integer> e : totals.entrySet()) {
                    e.setValue(e.getValue() + (int) Json.dbl(st.get(e.getKey()), 0));
                }
            }
        } finally {
            pool.shutdown();
            try {
                pool.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        Map<String, Object> result = new HashMap<>(totals);
        result.put("totalSources", sources.size());
        result.put("okSources", okCount);
        result.put("notModifiedSources", notModified);
        result.put("failedSources", failCount);
        result.put("errors", errors.stream().limit(5).toList());
        return result;
    }

    public Map<String, Object> resetCircuit(long id) {
        jdbc.update("UPDATE sources SET status='ACTIVE', fail_count=0 WHERE id=?", id);
        return get(id);
    }

    public String exportOpml() {
        List<Map<String, Object>> sources = list();
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<opml version=\"2.0\"><head><title>PulseWeaver Subscriptions</title></head><body>\n");
        Map<String, List<Map<String, Object>>> byCat = new java.util.TreeMap<>();
        for (Map<String, Object> s : sources) byCat.computeIfAbsent(Json.str(s.get("category"), "未分类"), k -> new ArrayList<>()).add(s);
        for (Map.Entry<String, List<Map<String, Object>>> e : byCat.entrySet()) {
            sb.append("  <outline text=\"").append(xmlEsc(e.getKey())).append("\" title=\"").append(xmlEsc(e.getKey())).append("\">\n");
            for (Map<String, Object> s : e.getValue()) {
                sb.append("    <outline type=\"rss\" text=\"").append(xmlEsc(Json.str(s.get("name"), "")))
                        .append("\" title=\"").append(xmlEsc(Json.str(s.get("name"), "")))
                        .append("\" xmlUrl=\"").append(xmlEsc(Json.str(s.get("url"), ""))).append("\"/>\n");
            }
            sb.append("  </outline>\n");
        }
        sb.append("</body></opml>");
        return sb.toString();
    }

    public Map<String, Object> importOpml(String xml) {
        int imported = 0, skipped = 0;
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            dbf.setXIncludeAware(false);
            dbf.setExpandEntityReferences(false);
            Document doc = dbf.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
            List<java.util.Map.Entry<Element, String>> outlines = new ArrayList<>();
            collectOutlines(doc.getDocumentElement(), null, outlines);
            for (java.util.Map.Entry<Element, String> pair : outlines) {
                Element el = pair.getKey();
                String url = el.getAttribute("xmlUrl");
                if (url == null || url.isBlank()) continue;
                String title = el.getAttribute("title").isBlank() ? el.getAttribute("text") : el.getAttribute("title");
                String cat = pair.getValue() == null ? "OPML导入" : pair.getValue();
                try {
                    Map<String, Object> body = new HashMap<>();
                    body.put("name", title.isBlank() ? url : title);
                    body.put("url", url);
                    body.put("category", cat);
                    body.put("type", "RSS");
                    body.put("baseWeight", 1.0);
                    create(body);
                    imported++;
                } catch (Exception e) {
                    skipped++;
                }
            }
        } catch (Exception e) {
            throw ApiException.badRequest("OPML 解析失败: " + e.getMessage());
        }
        Map<String, Object> res = new HashMap<>();
        res.put("imported", imported);
        res.put("skipped", skipped);
        return res;
    }

    private void collectOutlines(Element parent, String parentTitle, List<java.util.Map.Entry<Element, String>> out) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (!(children.item(i) instanceof Element el) || !el.getTagName().equalsIgnoreCase("outline")) continue;
            String groupTitle = parentTitle;
            if (el.hasAttribute("xmlUrl") && !el.getAttribute("xmlUrl").isBlank()) {
                out.add(new java.util.AbstractMap.SimpleEntry<>(el, parentTitle));
            } else {
                groupTitle = el.getAttribute("title").isBlank() ? el.getAttribute("text") : el.getAttribute("title");
            }
            collectOutlines(el, groupTitle, out);
        }
    }

    private String normalizeRssUrl(String url, String rsshubBase) {
        if (url.isBlank()) return "";
        if (!url.startsWith("/")) return url;
        String base = rsshubBase == null || rsshubBase.isBlank() ? "http://localhost:1200" : rsshubBase;
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base + url;
    }

    /** SQLite JDBC wraps UNIQUE constraint errors (code 19) in UncategorizedSQLException rather than DuplicateKeyException. */
    private boolean isUniqueViolation(Throwable t) {
        while (t != null) {
            if (t instanceof DuplicateKeyException) return true;
            String msg = t.getMessage();
            if (msg != null && msg.contains("UNIQUE constraint failed")) return true;
            t = t.getCause();
        }
        return false;
    }

    private String xmlEsc(String s) {
        if (s == null) return "";
        // Strip XML 1.0 invalid control characters before escaping
        String clean = s.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", "");
        return clean.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }
}
