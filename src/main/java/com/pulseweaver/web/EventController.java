package com.pulseweaver.web;

import com.pulseweaver.common.ApiResponse;
import com.pulseweaver.common.DbUtil;
import com.pulseweaver.common.Json;
import com.pulseweaver.common.TextUtils;
import com.pulseweaver.bot.AgentTools;
import com.pulseweaver.service.PipelineService;
import com.pulseweaver.service.PushService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/events")
public class EventController {
    private final JdbcTemplate jdbc;
    private final PipelineService pipelineService;
    private final PushService pushService;
    private final AgentTools agentTools;

    public EventController(JdbcTemplate jdbc, PipelineService pipelineService, PushService pushService, AgentTools agentTools) {
        this.jdbc = jdbc;
        this.pipelineService = pipelineService;
        this.pushService = pushService;
        this.agentTools = agentTools;
    }

    @GetMapping
    public ApiResponse<Map<String, Object>> list(@RequestParam(required = false) String q,
                                                 @RequestParam(required = false) String status,
                                                 @RequestParam(required = false) String category,
                                                 @RequestParam(required = false) Double minScore,
                                                 @RequestParam(defaultValue = "score") String sort,
                                                 @RequestParam(defaultValue = "60") int limit,
                                                 @RequestParam(defaultValue = "0") int offset) {
        StringBuilder where = new StringBuilder(" WHERE status != 'MERGED' ");
        List<Object> args = new ArrayList<>();
        if (status != null && !status.isBlank() && !status.equals("ALL")) {
            where = new StringBuilder(" WHERE status = ? ");
            args.add(status);
        }
        if (category != null && !category.isBlank() && !category.equals("全部")) { where.append(" AND category=?"); args.add(category); }
        if (minScore != null) { where.append(" AND importance_score>=?"); args.add(minScore); }
        if (q != null && !q.isBlank()) { where.append(" AND (topic_title LIKE ? OR COALESCE(summary_json,'') LIKE ?)"); args.add("%" + q + "%"); args.add("%" + q + "%"); }

        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM events" + where, Long.class, args.toArray());
        String order = sort.equals("time") ? "updated_at DESC" : "importance_score DESC, updated_at DESC";
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(Math.max(1, Math.min(200, limit)));
        pageArgs.add(Math.max(0, offset));
        List<Map<String, Object>> rows = DbUtil.camelRows(jdbc.queryForList("SELECT * FROM events" + where + " ORDER BY " + order + " LIMIT ? OFFSET ?", pageArgs.toArray()));
        for (Map<String, Object> r : rows) {
            r.put("summary", Json.map(Json.str(r.get("summaryJson"), "{}")));
            r.remove("centroidVector");
            r.put("updatedAtIso", TextUtils.iso((Long) r.get("updatedAt")));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("items", rows);
        return ApiResponse.ok(out);
    }

    @GetMapping("/export-digest")
    public ResponseEntity<String> exportDigest(@RequestParam(required = false) String q,
                                               @RequestParam(required = false) String status,
                                               @RequestParam(required = false) String category,
                                               @RequestParam(required = false) Double minScore,
                                               @RequestParam(required = false) Integer days,
                                               @RequestParam(defaultValue = "30") int limit) {
        StringBuilder where = new StringBuilder(" WHERE status != 'MERGED' ");
        List<Object> args = new ArrayList<>();
        if (status != null && !status.isBlank() && !status.equals("ALL")) {
            where = new StringBuilder(" WHERE status = ? ");
            args.add(status);
        }
        if (category != null && !category.isBlank() && !category.equals("全部")) {
            where.append(" AND category=?");
            args.add(category);
        }
        if (minScore != null) {
            where.append(" AND importance_score>=?");
            args.add(minScore);
        }
        if (days != null && days > 0) {
            long cutoff = TextUtils.now() - days * 86_400_000L;
            where.append(" AND updated_at>=?");
            args.add(cutoff);
        }
        if (q != null && !q.isBlank()) {
            where.append(" AND (topic_title LIKE ? OR COALESCE(summary_json,'') LIKE ?)");
            args.add("%" + q + "%");
            args.add("%" + q + "%");
        }
        int safeLimit = Math.max(1, Math.min(100, limit));
        args.add(safeLimit);
        List<Map<String, Object>> rows = DbUtil.camelRows(jdbc.queryForList(
                "SELECT id, topic_title, category, status, importance_score, article_count, updated_at, summary_json FROM events"
                        + where + " ORDER BY importance_score DESC, updated_at DESC LIMIT ?",
                args.toArray()));

        String today = LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();
        StringBuilder md = new StringBuilder();
        md.append("# PulseWeaver 情报简报 (").append(today).append(")\n\n");
        md.append("> 共收录 **").append(rows.size()).append("** 条聚类事件");
        if (category != null && !category.isBlank() && !category.equals("全部")) {
            md.append(" · 分类：").append(category);
        }
        if (minScore != null) {
            md.append(" · 最低分：").append(minScore);
        }
        md.append("\n\n---\n\n");
        int idx = 1;
        for (Map<String, Object> r : rows) {
            Map<String, Object> summary = Json.map(Json.str(r.get("summaryJson"), "{}"));
            String title = Json.str(r.get("topicTitle"), "未命名事件");
            String cat = Json.str(r.get("category"), "其他");
            double score = Json.dbl(r.get("importanceScore"), 0);
            Object updated = r.get("updatedAt");
            String updatedIso = updated instanceof Number n ? TextUtils.iso(n.longValue()) : "";
            md.append("## ").append(idx++).append(". ").append(title).append("\n\n");
            md.append("- 评分：**").append(String.format(java.util.Locale.ROOT, "%.1f", score))
              .append("** · 分类：`").append(cat).append("` · 状态：`").append(Json.str(r.get("status"), ""))
              .append("` · 报道数：").append(r.get("articleCount") == null ? 0 : r.get("articleCount"))
              .append(updatedIso.isEmpty() ? "" : " · 更新：" + updatedIso)
              .append("\n");
            String headline = Json.str(summary.get("headline"), "");
            if (!headline.isEmpty()) {
                md.append("\n").append(headline).append("\n");
            }
            Object kps = summary.get("key_points");
            if (kps instanceof List<?> kpList && !kpList.isEmpty()) {
                md.append("\n**核心要点：**\n");
                for (Object kp : kpList) {
                    String pt = kp instanceof Map<?, ?> m ? String.valueOf(m.get("point")) : String.valueOf(kp);
                    if (pt != null && !pt.isBlank() && !"null".equals(pt)) {
                        md.append("- ").append(pt.trim()).append("\n");
                    }
                }
            }
            long evId = ((Number) r.get("id")).longValue();
            List<Map<String, Object>> arts = jdbc.queryForList(
                    "SELECT title, url FROM raw_articles WHERE event_id=? ORDER BY COALESCE(published_at, fetched_at) DESC LIMIT 5",
                    evId);
            if (!arts.isEmpty()) {
                md.append("\n**参考来源：**\n");
                for (Map<String, Object> a : arts) {
                    String aTitle = Json.str(a.get("title"), "原文");
                    String aUrl = Json.str(a.get("url"), "");
                    if (!aUrl.isEmpty()) {
                        md.append("- [").append(aTitle.replace("[", "(").replace("]", ")")).append("](").append(aUrl).append(")\n");
                    }
                }
            }
            md.append("\n---\n\n");
        }
        String filename = "pulseweaver-digest-" + today + ".md";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .contentType(new MediaType("text", "markdown", StandardCharsets.UTF_8))
                .body(md.toString());
    }

    @GetMapping("/{id}")
    public ApiResponse<Map<String, Object>> detail(@PathVariable long id) { return ApiResponse.ok(pipelineService.eventDetail(id)); }

    @GetMapping("/{id}/timeline")
    public ApiResponse<Map<String, Object>> timeline(@PathVariable long id) {
        Map<String, Object> d = pipelineService.eventDetail(id);
        return ApiResponse.ok(Json.mapOf("eventId", id, "topicTitle", d.get("topicTitle"), "timeline", d.get("timeline"), "articles", d.get("articles")));
    }

    @PostMapping("/batch-status")
    public ApiResponse<Map<String, Object>> batchStatus(@RequestBody Map<String, Object> body) {
        List<Long> ids = Json.longList(Json.write(body.get("eventIds")));
        if (ids.isEmpty() || ids.size() > 100) {
            throw com.pulseweaver.common.ApiException.badRequest("eventIds 数量需在 1~100 之间");
        }
        String status = Json.str(body.get("status"), "").toUpperCase();
        if (!List.of("SUMMARIZED", "NOISE", "ARCHIVED", "SCORED").contains(status)) {
            throw com.pulseweaver.common.ApiException.badRequest("非法事件状态: " + status);
        }
        long now = TextUtils.now();
        int updated = 0;
        for (Long id : ids) {
            if (id != null) {
                updated += jdbc.update("UPDATE events SET status=?, updated_at=? WHERE id=? AND status != 'MERGED'", status, now, id);
            }
        }
        return ApiResponse.ok(Json.mapOf("updated", updated, "status", status));
    }

    @PostMapping("/merge")
    public ApiResponse<Map<String, Object>> merge(@RequestBody Map<String, Object> body) {
        Long target = body.get("targetEventId") instanceof Number n ? n.longValue() : null;
        List<Long> sourceIds = body.get("sourceEventIds") != null ? Json.longList(Json.write(body.get("sourceEventIds")))
                : body.get("eventIds") != null ? Json.longList(Json.write(body.get("eventIds"))) : List.of();
        if (target == null && !sourceIds.isEmpty()) {
            target = sourceIds.get(0);
            sourceIds = sourceIds.subList(1, sourceIds.size());
        }
        if (target == null || sourceIds.isEmpty()) return mergeFail();
        return ApiResponse.ok(pipelineService.mergeEvents(target, sourceIds));
    }

    private ApiResponse<Map<String, Object>> mergeFail() {
        throw com.pulseweaver.common.ApiException.badRequest("请提供 targetEventId 和 sourceEventIds（或 eventIds 列表）");
    }

    @PostMapping("/{id}/split")
    public ApiResponse<Map<String, Object>> split(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(pipelineService.splitEvent(id, Json.longList(Json.write(body.get("articleIds"))), Json.str(body.get("topicTitle"), null)));
    }

    @PatchMapping("/{id}")
    public ApiResponse<Map<String, Object>> update(@PathVariable long id, @RequestBody Map<String, Object> body) {
        Map<String, Object> detail = pipelineService.eventDetail(id);
        double score = body.containsKey("importanceScore") ? Json.dbl(body.get("importanceScore"), 5) : Json.dbl(detail.get("importanceScore"), 5);
        String status = body.containsKey("status") ? Json.str(body.get("status"), "SUMMARIZED").toUpperCase() : Json.str(detail.get("status"), "SUMMARIZED");
        if (!List.of("NEW", "PENDING_DELTA", "SCORED", "SUMMARIZED", "NOISE", "ARCHIVED").contains(status)) {
            throw com.pulseweaver.common.ApiException.badRequest("非法事件状态: " + status);
        }
        String title = body.containsKey("topicTitle") ? Json.str(body.get("topicTitle"), "").trim() : Json.str(detail.get("topicTitle"), "");
        if (title.isEmpty()) throw com.pulseweaver.common.ApiException.badRequest("事件标题不能为空");
        jdbc.update("UPDATE events SET importance_score=?, status=?, topic_title=?, updated_at=? WHERE id=?",
                Math.max(1, Math.min(10, score)), status, title, TextUtils.now(), id);
        return ApiResponse.ok(pipelineService.eventDetail(id));
    }

    @PostMapping("/{id}/export-md")
    public ApiResponse<Map<String, Object>> exportMd(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body) {
        String traceId = body != null ? Json.str(body.get("traceId"), null) : null;
        return ApiResponse.ok(agentTools.exportMarkdownForEvent(id, traceId));
    }

    @GetMapping("/{id}/export-md")
    public ResponseEntity<String> downloadMd(@PathVariable long id) {
        Map<String, Object> m = agentTools.exportMarkdownForEvent(id, null);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + m.get("filename") + "\"")
                .contentType(new MediaType("text", "markdown", StandardCharsets.UTF_8))
                .body(String.valueOf(m.get("markdown")));
    }

    @PostMapping("/{id}/feedback")
    public ApiResponse<String> feedback(@PathVariable long id, @RequestBody Map<String, Object> body) {
        String type = Json.str(body.get("type"), "track").toLowerCase();
        if (!List.of("noise", "track").contains(type)) throw com.pulseweaver.common.ApiException.badRequest("反馈类型只能是 noise 或 track");
        return ApiResponse.ok(agentTools.record_feedback(id, type));
    }

    @PostMapping("/{id}/push-now")
    public ApiResponse<Map<String, Object>> pushNow(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body) {
        Long jobId = body != null && body.get("jobId") instanceof Number n ? n.longValue() : null;
        String channel = body != null ? Json.str(body.get("channel"), null) : null;
        String targetId = body != null ? Json.str(body.get("targetId"), null) : null;
        return ApiResponse.ok(pushService.pushSingleEvent(id, jobId, channel, targetId));
    }
}
