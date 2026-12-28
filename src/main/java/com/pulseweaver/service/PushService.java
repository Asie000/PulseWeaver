package com.pulseweaver.service;

import com.pulseweaver.bot.FeishuService;
import com.pulseweaver.common.ApiException;
import com.pulseweaver.common.DbUtil;
import com.pulseweaver.common.Json;
import com.pulseweaver.common.TextUtils;
import com.pulseweaver.config.PulseProperties;
import com.pulseweaver.push.PushCardBuilder;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;

@Service
public class PushService {
    private static final Logger log = LoggerFactory.getLogger(PushService.class);
    private final JdbcTemplate jdbc;
    private final ThreadPoolTaskScheduler taskScheduler;
    private final PushCardBuilder cardBuilder;
    private final FeishuService feishuService;
    private final PipelineService pipelineService;
    private final PulseProperties props;
    private final Executor virtualExecutor;

    private final Map<Long, ScheduledFuture<?>> futures = new ConcurrentHashMap<>();
    private final ZoneId zone;

    public PushService(JdbcTemplate jdbc, ThreadPoolTaskScheduler taskScheduler, PushCardBuilder cardBuilder,
                       FeishuService feishuService, PipelineService pipelineService, PulseProperties props,
                       Executor virtualExecutor) {
        this.jdbc = jdbc;
        this.taskScheduler = taskScheduler;
        this.cardBuilder = cardBuilder;
        this.feishuService = feishuService;
        this.pipelineService = pipelineService;
        this.props = props;
        this.virtualExecutor = virtualExecutor;
        this.zone = ZoneId.of(props.getTimezone());
    }

    @EventListener(ApplicationReadyEvent.class)
    public void init() {
        refreshAllJobs();
    }

    public void refreshAllJobs() {
        List<Map<String, Object>> jobs = DbUtil.camelRows(jdbc.queryForList("SELECT * FROM push_jobs"));
        for (Map<String, Object> job : jobs) applySchedule(job);
    }

    public List<Map<String, Object>> listJobs() {
        List<Map<String, Object>> jobs = DbUtil.camelRows(jdbc.queryForList("SELECT * FROM push_jobs ORDER BY id ASC"));
        for (Map<String, Object> j : jobs) enrichJob(j);
        return jobs;
    }

    public Map<String, Object> getJob(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM push_jobs WHERE id=?", id);
        if (rows.isEmpty()) throw ApiException.notFound("推送任务不存在: " + id);
        Map<String, Object> job = DbUtil.camelRow(rows.get(0));
        enrichJob(job);
        return job;
    }

    private void enrichJob(Map<String, Object> job) {
        Long nextRun = (Long) job.get("nextRunAt");
        job.put("nextRunIso", nextRun != null ? TextUtils.iso(nextRun) : null);
        job.put("filter", Json.map(Json.str(job.get("filterJson"), "{}")));
        job.put("enabledBool", Json.integer(job.get("enabled"), 0) == 1);
        job.put("scheduledInMemory", futures.containsKey(((Number) job.get("id")).longValue()));
    }

    public Map<String, Object> createJob(Map<String, Object> body) {
        String name = Json.str(body.get("name"), "").trim();
        if (name.isEmpty()) throw ApiException.badRequest("任务名称不能为空");
        String mode = Json.str(body.get("mode"), "DIGEST").toUpperCase();
        if (!mode.equals("DIGEST") && !mode.equals("BREAKING")) throw ApiException.badRequest("mode 只能是 DIGEST 或 BREAKING");
        String cron = normalizeCron(Json.str(body.get("cronExpr"), "0 30 8 * * ?"));
        if (mode.equals("DIGEST")) validateCron(cron);
        String dnd = Json.str(body.get("dndRange"), null);
        validateDnd(dnd);
        String channel = Json.str(body.get("channel"), "MOCK").toUpperCase();
        String target = Json.str(body.get("targetId"), "mock_chat_default");
        Map<String, Object> filter = body.get("filter") instanceof Map<?, ?> ? Json.safeMap(body.get("filter")) : new HashMap<>();
        int topN = Math.max(1, Math.min(50, Json.integer(body.get("topN"), 6)));
        boolean enabled = Json.bool(body.get("enabled"), true);
        long now = TextUtils.now();
        Long nextRun = mode.equals("DIGEST") ? nextRunMs(cron) : null;
        jdbc.update("INSERT INTO push_jobs(name,mode,cron_expr,channel,target_id,filter_json,top_n,dnd_range,enabled,next_run_at,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                name, mode, cron, channel, target, Json.write(filter), topN, dnd, enabled ? 1 : 0, nextRun, now, now);
        Long id = jdbc.queryForObject("SELECT id FROM push_jobs WHERE name=? AND created_at=?", Long.class, name, now);
        applySchedule(getJob(id));
        return getJob(id);
    }

    public Map<String, Object> updateJob(long id, Map<String, Object> body) {
        Map<String, Object> cur = getJob(id);
        String name = Json.str(body.get("name"), Json.str(cur.get("name"), ""));
        String mode = Json.str(body.get("mode"), Json.str(cur.get("mode"), "DIGEST")).toUpperCase();
        String cron = body.containsKey("cronExpr") ? normalizeCron(Json.str(body.get("cronExpr"), "")) : Json.str(cur.get("cronExpr"), null);
        if (mode.equals("DIGEST") && cron != null && !cron.isBlank()) validateCron(cron);
        String dnd = body.containsKey("dndRange") ? Json.str(body.get("dndRange"), null) : Json.str(cur.get("dndRange"), null);
        validateDnd(dnd);
        String channel = Json.str(body.get("channel"), Json.str(cur.get("channel"), "MOCK")).toUpperCase();
        String target = Json.str(body.get("targetId"), Json.str(cur.get("targetId"), "mock_chat_default"));
        Object fObj = body.get("filter");
        String filterJson = fObj instanceof Map<?, ?> ? Json.write(fObj) : Json.str(cur.get("filterJson"), "{}");
        int topN = Math.max(1, Math.min(50, Json.integer(body.get("topN"), Json.integer(cur.get("topN"), 6))));
        boolean enabled = body.containsKey("enabled") ? Json.bool(body.get("enabled"), true) : Json.integer(cur.get("enabled"), 1) == 1;
        Long nextRun = mode.equals("DIGEST") && enabled && cron != null ? nextRunMs(cron) : null;
        jdbc.update("UPDATE push_jobs SET name=?,mode=?,cron_expr=?,channel=?,target_id=?,filter_json=?,top_n=?,dnd_range=?,enabled=?,next_run_at=?,updated_at=? WHERE id=?",
                name, mode, cron, channel, target, filterJson, topN, dnd, enabled ? 1 : 0, nextRun, TextUtils.now(), id);
        applySchedule(getJob(id));
        return getJob(id);
    }

    public Map<String, Object> toggleJob(long id, Boolean enabledOverride) {
        Map<String, Object> cur = getJob(id);
        boolean enabled = enabledOverride != null ? enabledOverride : Json.integer(cur.get("enabled"), 0) != 1;
        return updateJob(id, Map.of("enabled", enabled));
    }

    @Transactional
    public void deleteJob(long id) {
        ScheduledFuture<?> f = futures.remove(id);
        if (f != null) f.cancel(false);
        jdbc.update("DELETE FROM push_deliveries WHERE job_id=?", id);
        jdbc.update("DELETE FROM push_jobs WHERE id=?", id);
    }

    private synchronized void applySchedule(Map<String, Object> job) {
        long id = ((Number) job.get("id")).longValue();
        ScheduledFuture<?> old = futures.remove(id);
        if (old != null) old.cancel(false);
        boolean enabled = Json.integer(job.get("enabled"), 0) == 1;
        String mode = Json.str(job.get("mode"), "DIGEST");
        String cron = Json.str(job.get("cronExpr"), null);
        if (enabled && mode.equals("DIGEST") && cron != null && !cron.isBlank()) {
            ScheduledFuture<?> future = taskScheduler.schedule(() -> virtualExecutor.execute(() -> {
                try { executeJob(id, null, false, false); } catch (Exception e) { log.error("定时推送任务 {} 执行失败: {}", id, e.getMessage(), e); }
            }), new CronTrigger(cron, java.util.TimeZone.getTimeZone(zone)));
            if (future != null) futures.put(id, future);
            Long next = nextRunMs(cron);
            jdbc.update("UPDATE push_jobs SET next_run_at=? WHERE id=?", next, id);
        }
    }

    public Map<String, Object> validateCronInfo(String cronExpr) {
        String cron = normalizeCron(cronExpr);
        try {
            validateCron(cron);
            ZonedDateTime zdt = ZonedDateTime.now(zone);
            CronExpression ce = CronExpression.parse(cron);
            List<String> nextIso = new ArrayList<>();
            List<Long> nextEpoch = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                zdt = ce.next(zdt);
                if (zdt == null) break;
                nextEpoch.add(zdt.toInstant().toEpochMilli());
                nextIso.add(zdt.toOffsetDateTime().toString());
            }
            return Map.of("valid", true, "cronExpr", cron, "nextFive", nextIso, "nextFiveEpoch", nextEpoch);
        } catch (Exception e) {
            return Map.of("valid", false, "cronExpr", cron == null ? "" : cron, "message", e.getMessage(), "nextFive", List.of());
        }
    }

    private void validateCron(String cron) {
        if (cron == null || cron.isBlank()) throw ApiException.badRequest("Cron 表达式不能为空");
        try { CronExpression.parse(cron); } catch (Exception e) { throw ApiException.badRequest("Cron 表达式无效: " + e.getMessage()); }
    }

    private void validateDnd(String dnd) {
        if (dnd == null || dnd.isBlank()) return;
        if (!dnd.matches("^([01]\\d|2[0-3]):[0-5]\\d-([01]\\d|2[0-3]):[0-5]\\d$")) {
            throw ApiException.badRequest("静默时段格式应为 HH:mm-HH:mm，例如 23:00-07:30");
        }
    }

    private String normalizeCron(String cron) {
        if (cron == null) return "";
        String c = cron.trim().replaceAll("\\s+", " ");
        // Allow 5-field Unix cron by prepending 0 seconds
        if (c.split(" ").length == 5) c = "0 " + c;
        return c;
    }

    private Long nextRunMs(String cron) {
        try {
            ZonedDateTime next = CronExpression.parse(cron).next(ZonedDateTime.now(zone));
            return next == null ? null : next.toInstant().toEpochMilli();
        } catch (Exception e) {
            return null;
        }
    }

    public static boolean isInDnd(String dndRange, ZonedDateTime now) {
        if (dndRange == null || dndRange.isBlank()) return false;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^([01]?\\d|2[0-3]):([0-5]\\d)-([01]?\\d|2[0-3]):([0-5]\\d)$").matcher(dndRange.trim());
        if (!m.matches()) {
            log.debug("非法 DND 时段格式，忽略静默判断: {}", dndRange);
            return false;
        }
        int start = Integer.parseInt(m.group(1)) * 60 + Integer.parseInt(m.group(2));
        int end = Integer.parseInt(m.group(3)) * 60 + Integer.parseInt(m.group(4));
        int cur = now.getHour() * 60 + now.getMinute();
        if (start == end) return false;
        if (start > end) return cur >= start || cur < end;
        return cur >= start && cur < end;
    }

    public Map<String, Object> previewJob(long id) {
        Map<String, Object> job = getJob(id);
        Map<String, Object> filter = Json.safeMap(job.get("filter"));
        String mode = Json.str(job.get("mode"), "DIGEST");
        List<Map<String, Object>> selected = selectEvents(job, filter, mode, false, true);
        int topN = Json.integer(job.get("topN"), 6);
        selected = selected.stream().limit(topN).toList();
        String baseTitle = jobTitle(job, selected);
        int maxBytes = Json.integer(filter.get("cardMaxBytes"), 24000);
        List<PushCardBuilder.CardBatch> batches = cardBuilder.buildBatches(baseTitle, mode, selected, maxBytes);
        List<Map<String, Object>> cards = new ArrayList<>();
        for (int i = 0; i < batches.size(); i++) {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("index", i + 1);
            cm.put("total", batches.size());
            cm.put("eventIds", batches.get(i).eventIds());
            cm.put("byteSize", Json.write(batches.get(i).card()).getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
            cm.put("card", batches.get(i).card());
            cards.add(cm);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("jobId", id);
        res.put("jobName", job.get("name"));
        res.put("mode", mode);
        res.put("selectedEvents", selected);
        res.put("cards", cards);
        res.put("cardCount", cards.size());
        res.put("inDndNow", isInDnd(Json.str(job.get("dndRange"), null), ZonedDateTime.now(zone)));
        return res;
    }

    public Map<String, Object> triggerNow(long id, boolean forceResend) {
        return executeJob(id, null, true, forceResend);
    }

    public Map<String, Object> pushSingleEvent(long eventId, Long jobId, String channel, String targetId) {
        List<Map<String, Object>> evRows = jdbc.queryForList("SELECT * FROM events WHERE id=?", eventId);
        if (evRows.isEmpty()) throw ApiException.notFound("事件不存在: " + eventId);
        Map<String, Object> job;
        if (jobId != null) job = getJob(jobId);
        else {
            List<Map<String, Object>> existing = listJobs();
            if (!existing.isEmpty()) job = existing.get(0);
            else job = createJob(Map.of("name", "手动补推", "mode", "DIGEST", "cronExpr", "0 0 9 * * ?", "channel", "MOCK", "targetId", "mock_chat_default", "enabled", false));
        }
        if (channel != null && !channel.isBlank()) job.put("channel", channel);
        if (targetId != null && !targetId.isBlank()) job.put("targetId", targetId);
        Map<String, Object> ev = DbUtil.camelRow(evRows.get(0));
        ev.put("summary", Json.map(Json.str(evRows.get(0).get("summary_json"), "{}")));
        ev.put("articleUrls", jdbc.queryForList("SELECT url FROM raw_articles WHERE event_id=? LIMIT 3", String.class, eventId));
        ev.put("compositeScore", Json.dbl(ev.get("importanceScore"), 5));
        String windowKey = "single_" + job.get("id") + "_" + eventId + "_" + java.util.UUID.randomUUID().toString().substring(0, 8);
        List<PushCardBuilder.CardBatch> batches = cardBuilder.buildBatches("事件补推 · PulseWeaver", "DIGEST", List.of(ev), 24000);
        return deliverBatches(job, windowKey, batches, 0, false);
    }

    public synchronized Map<String, Object> executeJob(long jobId, String windowKeyOverride, boolean bypassDnd, boolean forceResend) {
        long start = System.currentTimeMillis();
        Map<String, Object> job = getJob(jobId);
        ZonedDateTime now = ZonedDateTime.now(zone);
        String windowKey = windowKeyOverride != null ? windowKeyOverride
                : forceResend ? "force_" + jobId + "_" + System.currentTimeMillis()
                : "job_" + jobId + "_" + DateTimeFormatter.ofPattern("yyyyMMdd_HHmm").withZone(zone).format(now);

        if (!forceResend) {
            Integer alreadyInWindow = jdbc.queryForObject("SELECT COUNT(*) FROM push_deliveries WHERE job_id=? AND window_key=? AND status='SENT'", Integer.class, jobId, windowKey);
            if (alreadyInWindow != null && alreadyInWindow > 0) {
                return Map.of("jobId", jobId, "windowKey", windowKey, "skipped", true,
                        "reason", "当前时间窗口已完成投递，window_key 幂等拦截（可点击强制重推）", "sentEvents", 0, "sentCards", 0);
            }
        }

        if (!bypassDnd && isInDnd(Json.str(job.get("dndRange"), null), now)) {
            return Map.of("jobId", jobId, "skipped", true, "reason", "DND 静默时段，突发消息顺延至窗口结束后合并发送", "sentEvents", 0);
        }

        Map<String, Object> filter = Json.safeMap(job.get("filter"));
        String mode = Json.str(job.get("mode"), "DIGEST");
        List<Map<String, Object>> selected = selectEvents(job, filter, mode, forceResend, true);
        int topN = Json.integer(job.get("topN"), 6);
        selected = selected.stream().limit(topN).toList();
        if (selected.isEmpty()) {
            return Map.of("jobId", jobId, "windowKey", windowKey == null ? "" : windowKey, "skipped", true,
                    "reason", "无满足条件且未推送过的新事件", "sentEvents", 0, "sentCards", 0);
        }
        if (windowKey == null || windowKey.isBlank()) {
            windowKey = "job_" + jobId + "_" + System.currentTimeMillis();
        }

        String baseTitle = jobTitle(job, selected);
        int maxBytes = Json.integer(filter.get("cardMaxBytes"), 24000);
        List<PushCardBuilder.CardBatch> batches = cardBuilder.buildBatches(baseTitle, mode, selected, maxBytes);
        Map<String, Object> result = deliverBatches(job, windowKey, batches, start, false);
        jdbc.update("UPDATE push_jobs SET next_run_at=?, updated_at=? WHERE id=?", nextRunMs(Json.str(job.get("cronExpr"), "")), TextUtils.now(), jobId);
        return result;
    }

    private boolean isSentInWindow(long jobId, String windowKey, long eventId) {
        Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM push_deliveries WHERE job_id=? AND window_key=? AND event_id=? AND status='SENT'",
                Integer.class, jobId, windowKey, eventId);
        return c != null && c > 0;
    }

    private Map<String, Object> deliverBatches(Map<String, Object> job, String windowKey, List<PushCardBuilder.CardBatch> batches, long jobStart, boolean manualRetry) {
        long jobId = ((Number) job.get("id")).longValue();
        String channel = Json.str(job.get("channel"), "MOCK");
        String targetId = Json.str(job.get("targetId"), "mock_chat_default");
        String mode = Json.str(job.get("mode"), "DIGEST");

        // Re-pack ONLY unsent events under this window_key so partial recovery never resends delivered items
        List<PushCardBuilder.CardBatch> pendingBatches = new ArrayList<>();
        for (PushCardBuilder.CardBatch batch : batches) {
            List<Map<String, Object>> pendingItems = new ArrayList<>();
            for (Map<String, Object> item : batch.items()) {
                long eid = ((Number) item.get("id")).longValue();
                if (!isSentInWindow(jobId, windowKey, eid)) pendingItems.add(item);
            }
            if (pendingItems.isEmpty()) continue;
            if (pendingItems.size() == batch.items().size()) pendingBatches.add(batch);
            else pendingBatches.addAll(cardBuilder.buildBatches(Json.str(job.get("name"), "情报推送"), mode, pendingItems, 24000));
        }

        int sentEvents = 0, sentCards = 0, failedEvents = 0, failedCards = 0;
        List<Map<String, Object>> details = new ArrayList<>();

        for (int b = 0; b < pendingBatches.size(); b++) {
            PushCardBuilder.CardBatch batch = pendingBatches.get(b);

            FeishuService.SendResult sendResult = null;
            int attempts = 0;
            for (int attempt = 0; attempt < 3; attempt++) {
                attempts = attempt + 1;
                sendResult = feishuService.sendCard(channel, targetId, batch.card());
                if (sendResult.ok()) break;
                if (attempt < 2) {
                    try { Thread.sleep((long) (300 * Math.pow(2, attempt))); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                }
            }
            assert sendResult != null;
            long now = TextUtils.now();
            for (Long eid : batch.eventIds()) {
                upsertDelivery(jobId, windowKey, eid, sendResult, attempts, b + 1, pendingBatches.size(), now, manualRetry);
                if (sendResult.ok()) {
                    sentEvents++;
                    if (mode.equals("BREAKING")) jdbc.update("UPDATE events SET breaking_triggered=1 WHERE id=?", eid);
                } else failedEvents++;
            }
            if (sendResult.ok()) {
                sentCards++;
                upsertBinding(channel, sendResult.platformMsgId(), batch.eventIds(), now);
            } else failedCards++;
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("batchIndex", b + 1);
            d.put("batchTotal", pendingBatches.size());
            d.put("platformMsgId", sendResult.platformMsgId());
            d.put("ok", sendResult.ok());
            d.put("error", sendResult.error());
            d.put("eventIds", batch.eventIds());
            d.put("attempts", attempts);
            details.add(d);
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("jobId", jobId);
        res.put("windowKey", windowKey);
        res.put("sentEvents", sentEvents);
        res.put("sentCards", sentCards);
        res.put("failedEvents", failedEvents);
        res.put("failedCards", failedCards);
        res.put("durationMs", System.currentTimeMillis() - (jobStart > 0 ? jobStart : nowStart()));
        res.put("batches", details);
        return res;
    }

    private long nowStart() { return System.currentTimeMillis(); }

    private void upsertDelivery(long jobId, String windowKey, long eventId, FeishuService.SendResult r, int attempts, int bIdx, int bTotal, long now, boolean manualRetry) {
        List<Long> ids = jdbc.queryForList("SELECT id FROM push_deliveries WHERE job_id=? AND window_key=? AND event_id=?",
                Long.class, jobId, windowKey, eventId);
        String status = r.ok() ? "SENT" : "FAILED";
        String platformMsgId = r.platformMsgId();
        int retryDelta = manualRetry ? 1 : Math.max(0, attempts - 1);
        if (!ids.isEmpty()) {
            jdbc.update("UPDATE push_deliveries SET platform_msg_id=COALESCE(?, platform_msg_id), status=?, error_msg=?, retry_count=retry_count+?, sent_at=?, batch_index=?, batch_total=?, duration_ms=? WHERE id=?",
                    platformMsgId, status, r.error(), retryDelta, now, bIdx, bTotal, r.durationMs(), ids.get(0));
        } else {
            jdbc.update("INSERT INTO push_deliveries(job_id,window_key,event_id,platform_msg_id,status,error_msg,retry_count,sent_at,batch_index,batch_total,duration_ms) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    jobId, windowKey, eventId, platformMsgId, status, r.error(), retryDelta, now, bIdx, bTotal, r.durationMs());
        }
    }

    private void upsertBinding(String channel, String platformMsgId, List<Long> eventIds, long now) {
        if (platformMsgId == null) return;
        List<Long> existing = jdbc.queryForList("SELECT id FROM push_bindings WHERE platform_msg_id=?", Long.class, platformMsgId);
        if (existing.isEmpty()) {
            jdbc.update("INSERT INTO push_bindings(channel,platform_msg_id,event_ids_json,pushed_at) VALUES(?,?,?,?)",
                    channel, platformMsgId, Json.write(eventIds), now);
        } else {
            jdbc.update("UPDATE push_bindings SET event_ids_json=?, pushed_at=? WHERE id=?",
                    Json.write(eventIds), now, existing.get(0));
        }
    }

    private String jobTitle(Map<String, Object> job, List<Map<String, Object>> selected) {
        ZonedDateTime z = ZonedDateTime.now(zone);
        String dateLabel = z.format(DateTimeFormatter.ofPattern("MM月dd日 HH:mm"));
        return job.get("name") + " · " + dateLabel;
    }

    private List<Map<String, Object>> selectEvents(Map<String, Object> job, Map<String, Object> filter, String mode,
                                                  boolean forceResend, boolean computeComposite) {
        long jobId = ((Number) job.get("id")).longValue();
        double minScore = Json.dbl(filter.get("minScore"), mode.equals("BREAKING") ? 9.0 : 4.0);
        int lookbackHours = Json.integer(filter.get("lookbackHours"), mode.equals("BREAKING") ? 24 : 24);
        long cutoff = TextUtils.now() - (long) lookbackHours * 3600_000L;
        List<Map<String, Object>> rows = DbUtil.camelRows(jdbc.queryForList(
                "SELECT * FROM events WHERE status IN ('SUMMARIZED','SCORED') AND importance_score>=? AND updated_at>=? ORDER BY importance_score DESC, updated_at DESC LIMIT 150",
                minScore, cutoff));

        List<String> cats = filter.get("categories") instanceof List<?> ? Json.stringList(Json.write(filter.get("categories"))) : List.of();
        List<String> keywords = filter.get("keywords") instanceof List<?> ? Json.stringList(Json.write(filter.get("keywords"))) : List.of();
        List<Map<String, Object>> blockedPrefs = DbUtil.camelRows(jdbc.queryForList("SELECT target_key FROM user_preferences WHERE is_blocked=1"));
        int topFilterN = Json.integer(filter.get("candidateLimit"), 150);

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> ev : rows) {
            long eid = ((Number) ev.get("id")).longValue();
            String title = Json.str(ev.get("topicTitle"), "");
            String cat = Json.str(ev.get("category"), "其他");
            if (!cats.isEmpty() && !cats.contains(cat)) continue;
            if (!keywords.isEmpty()) {
                String lower = title.toLowerCase();
                boolean hit = keywords.stream().anyMatch(k -> lower.contains(k.toLowerCase()));
                if (!hit) continue;
            }
            boolean blocked = blockedPrefs.stream().anyMatch(p -> title.toLowerCase().contains(Json.str(p.get("targetKey"), "").toLowerCase()));
            if (blocked) continue;
            if (!forceResend) {
                Integer sent = jdbc.queryForObject("SELECT COUNT(*) FROM push_deliveries WHERE job_id=? AND event_id=? AND status='SENT'", Integer.class, jobId, eid);
                if (sent != null && sent > 0) continue;
            }

            double valueScore = Json.dbl(ev.get("importanceScore"), 5);
            double sourceWeight = Json.dbl(ev.get("sourceWeight"), 1.0);
            double sourceScore = Math.max(0, Math.min(10, sourceWeight / 2.0 * 10.0));
            double prefScore = Json.dbl(ev.get("preferenceScore"), 5);
            long ageMs = Math.max(0, TextUtils.now() - (long) Json.dbl(ev.get("updatedAt"), TextUtils.now()));
            double ageHours = ageMs / 3600_000.0;
            double recency = Math.max(0, Math.min(10, 10.0 * (1.0 - ageHours / Math.max(1, lookbackHours))));
            double composite = valueScore * 0.5 + sourceScore * 0.2 + prefScore * 0.2 + recency * 0.1;

            ev.put("summary", Json.map(Json.str(ev.get("summaryJson"), "{}")));
            List<String> urls = jdbc.queryForList("SELECT url FROM raw_articles WHERE event_id=? ORDER BY id DESC LIMIT 3", String.class, eid);
            ev.put("articleUrls", urls);
            ev.put("compositeScore", Math.round(composite * 100.0) / 100.0);
            ev.put("ageHours", Math.round(ageHours * 10.0) / 10.0);
            out.add(ev);
        }
        out.sort(Comparator.comparingDouble((Map<String, Object> m) -> Json.dbl(m.get("compositeScore"), 0)).reversed());
        return out.stream().limit(topFilterN).toList();
    }

    public Map<String, Object> retryDelivery(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM push_deliveries WHERE id=?", id);
        if (rows.isEmpty()) throw ApiException.notFound("投递记录不存在: " + id);
        Map<String, Object> d = DbUtil.camelRow(rows.get(0));
        long jobId = ((Number) d.get("jobId")).longValue();
        long eventId = ((Number) d.get("eventId")).longValue();
        Map<String, Object> job = getJob(jobId);
        List<Map<String, Object>> evRows = DbUtil.camelRows(jdbc.queryForList("SELECT * FROM events WHERE id=?", eventId));
        if (evRows.isEmpty()) throw ApiException.notFound("关联事件已被删除");
        Map<String, Object> ev = evRows.get(0);
        ev.put("summary", Json.map(Json.str(ev.get("summaryJson"), "{}")));
        ev.put("articleUrls", jdbc.queryForList("SELECT url FROM raw_articles WHERE event_id=? LIMIT 3", String.class, eventId));
        // FAILED rows reuse window_key to overwrite their record; already-SENT rows get a fresh retry window so resend actually happens
        String windowKey = "SENT".equals(d.get("status"))
                ? "retry_" + id + "_" + java.util.UUID.randomUUID().toString().substring(0, 8)
                : Json.str(d.get("windowKey"), "retry_" + id);
        List<PushCardBuilder.CardBatch> batches = cardBuilder.buildBatches("补推重试 · " + job.get("name"), Json.str(job.get("mode"), "DIGEST"), List.of(ev), 24000);
        Map<String, Object> res = deliverBatches(job, windowKey, batches, 0, true);
        res.put("deliveryId", id);
        return res;
    }

    public List<Map<String, Object>> listDeliveries(Long jobId, String status, int limit) {
        StringBuilder sql = new StringBuilder("SELECT d.*, j.name AS job_name, e.topic_title FROM push_deliveries d LEFT JOIN push_jobs j ON j.id=d.job_id LEFT JOIN events e ON e.id=d.event_id WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (jobId != null) { sql.append(" AND d.job_id=?"); args.add(jobId); }
        if (status != null && !status.isBlank()) { sql.append(" AND d.status=?"); args.add(status); }
        sql.append(" ORDER BY COALESCE(d.sent_at,0) DESC, d.id DESC LIMIT ?");
        args.add(Math.max(1, Math.min(500, limit)));
        List<Map<String, Object>> rows = DbUtil.camelRows(jdbc.queryForList(sql.toString(), args.toArray()));
        for (Map<String, Object> r : rows) r.put("sentAtIso", TextUtils.iso((Long) r.get("sentAt")));
        return rows;
    }

    public Map<String, Object> findBindingByMessageId(String platformMsgId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM push_bindings WHERE platform_msg_id=?", platformMsgId);
        if (rows.isEmpty()) return null;
        Map<String, Object> b = DbUtil.camelRow(rows.get(0));
        b.put("eventIds", Json.longList(Json.str(b.get("eventIdsJson"), "[]")));
        return b;
    }

    /** Event-driven breaking push and DND release sweeper. Fires after DB commit when transactional context exists. */
    @org.springframework.transaction.event.TransactionalEventListener(phase = org.springframework.transaction.event.TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onEventScored(PipelineService.ScoredEvent ev) {
        List<Map<String, Object>> jobs = listJobs();
        boolean anyBreaking = jobs.stream().anyMatch(j -> Json.str(j.get("mode"), "").equals("BREAKING") && Json.integer(j.get("enabled"), 0) == 1);
        if (!anyBreaking) return;
        virtualExecutor.execute(() -> {
            for (Map<String, Object> job : jobs) {
                if (!Json.str(job.get("mode"), "").equals("BREAKING") || Json.integer(job.get("enabled"), 0) != 1) continue;
                try {
                    executeJobForSpecificEvent(job, ev.eventId(), ev.importanceScore(), false);
                } catch (Exception e) { log.error("突发推送执行失败 jobId={} eventId={}: {}", job.get("id"), ev.eventId(), e.getMessage(), e); }
            }
        });
    }

    private void executeJobForSpecificEvent(Map<String, Object> job, long eventId, double score, boolean ignoreDnd) {
        String dnd = Json.str(job.get("dndRange"), null);
        if (!ignoreDnd && isInDnd(dnd, ZonedDateTime.now(zone))) return; // deferred until DND window ends
        long jobId = ((Number) job.get("id")).longValue();
        Integer already = jdbc.queryForObject("SELECT COUNT(*) FROM push_deliveries WHERE job_id=? AND event_id=? AND status='SENT'", Integer.class, jobId, eventId);
        if (already != null && already > 0) return;

        Map<String, Object> filter = Json.safeMap(job.get("filter"));
        double minScore = Json.dbl(filter.get("minScore"), 9.0);
        boolean specialHit = pipelineService.isSpecialKeywordHit(eventId);
        if (score < minScore && !specialHit) return;

        List<Map<String, Object>> evRows = DbUtil.camelRows(jdbc.queryForList("SELECT * FROM events WHERE id=?", eventId));
        if (evRows.isEmpty()) return;
        Map<String, Object> ev = evRows.get(0);
        String title = Json.str(ev.get("topicTitle"), "");
        String cat = Json.str(ev.get("category"), "其他");

        List<String> cats = filter.get("categories") instanceof List<?> ? Json.stringList(Json.write(filter.get("categories"))) : List.of();
        if (!cats.isEmpty() && !cats.contains(cat)) return;
        List<String> keywords = filter.get("keywords") instanceof List<?> ? Json.stringList(Json.write(filter.get("keywords"))) : List.of();
        if (!keywords.isEmpty() && keywords.stream().noneMatch(k -> title.toLowerCase().contains(k.toLowerCase()))) return;
        List<String> blockedKeys = jdbc.queryForList("SELECT target_key FROM user_preferences WHERE is_blocked=1", String.class);
        if (blockedKeys.stream().anyMatch(k -> k != null && !k.isBlank() && title.toLowerCase().contains(k.toLowerCase()))) return;

        ev.put("summary", Json.map(Json.str(ev.get("summaryJson"), "{}")));
        ev.put("articleUrls", jdbc.queryForList("SELECT url FROM raw_articles WHERE event_id=? LIMIT 3", String.class, eventId));
        List<PushCardBuilder.CardBatch> batches = cardBuilder.buildBatches(job.get("name") + " · 突发快讯", "BREAKING", List.of(ev), 24000);
        deliverBatches(job, "breaking_" + jobId + "_" + eventId, batches, 0, false);
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60000, initialDelay = 45000)
    public void sweepBreakingAfterDnd() {
        ZonedDateTime now = ZonedDateTime.now(zone);
        for (Map<String, Object> job : listJobs()) {
            if (!Json.str(job.get("mode"), "").equals("BREAKING") || Json.integer(job.get("enabled"), 0) != 1) continue;
            if (isInDnd(Json.str(job.get("dndRange"), null), now)) continue;
            try { executeJob(((Number) job.get("id")).longValue(), null, false, false); } catch (Exception e) { log.error("DND 结束后补发推送失败 jobId={}: {}", job.get("id"), e.getMessage(), e); }
        }
    }
}
