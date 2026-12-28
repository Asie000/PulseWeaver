package com.pulseweaver.service;

import com.pulseweaver.bot.FeishuService;
import com.pulseweaver.common.DbUtil;
import com.pulseweaver.common.Json;
import com.pulseweaver.common.TextUtils;
import com.pulseweaver.config.PulseProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class DashboardService {
    private final JdbcTemplate jdbc;
    private final SettingsService settings;
    private final ConfigService configService;
    private final PushService pushService;
    private final FeishuService feishuService;
    private final PulseProperties props;

    public DashboardService(JdbcTemplate jdbc, SettingsService settings, ConfigService configService,
                            PushService pushService, FeishuService feishuService, PulseProperties props) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.configService = configService;
        this.pushService = pushService;
        this.feishuService = feishuService;
        this.props = props;
    }

    public Map<String, Object> overview() {
        ZoneId zone = ZoneId.of(props.getTimezone());
        long todayStart = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli();
        long todayArticles = count("SELECT COUNT(*) FROM raw_articles WHERE fetched_at>=?", todayStart);
        long totalArticles = count("SELECT COUNT(*) FROM raw_articles");
        long newEventsToday = count("SELECT COUNT(*) FROM events WHERE created_at>=? AND status NOT IN ('NOISE','MERGED')", todayStart);
        long totalEvents = count("SELECT COUNT(*) FROM events WHERE status NOT IN ('NOISE','MERGED')");

        Map<String, Object> counters = configService.getMap("stats.counters", Map.of("urlDedupTotal", 0L, "processedTotal", 0L));
        long urlDedup = (long) Json.dbl(counters.get("urlDedupTotal"), 0);
        long processed = (long) Json.dbl(counters.get("processedTotal"), 0);
        long lifetimeFilteredRows = count("SELECT COUNT(*) FROM raw_articles WHERE process_status IN ('DUPLICATE','NOISE')");
        double dedupRate = processed > 0
                ? Math.min(100, Math.round((urlDedup + lifetimeFilteredRows) * 1000.0 / processed) / 10.0)
                : 0.0;

        List<Map<String, Object>> delivStats = jdbc.queryForList(
                "SELECT COUNT(*) AS total, SUM(CASE WHEN status='SENT' THEN 1 ELSE 0 END) AS ok FROM push_deliveries WHERE COALESCE(sent_at,0)>=?", todayStart);
        long dTotal = 0, dOk = 0;
        if (!delivStats.isEmpty()) {
            dTotal = ((Number) delivStats.get(0).get("total")).longValue();
            dOk = ((Number) delivStats.get(0).get("ok")).longValue();
        }
        double pushRate = dTotal == 0 ? 100.0 : Math.round(dOk * 1000.0 / dTotal) / 10.0;

        Map<String, Object> usage = settings.getTodayUsage();
        List<Map<String, Object>> abnormalSources = DbUtil.camelRows(jdbc.queryForList(
                "SELECT * FROM sources WHERE status='CIRCUIT_OPEN' OR fail_count>=3 ORDER BY fail_count DESC LIMIT 10"));
        List<Map<String, Object>> recentDeliveries = pushService.listDeliveries(null, null, 5);
        long activeJobs = jdbc.query("SELECT COUNT(*) FROM push_jobs WHERE enabled=1", rs -> rs.next() ? rs.getLong(1) : 0L);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("todayArticles", todayArticles);
        out.put("totalArticles", totalArticles);
        out.put("dedupFilterRate", dedupRate);
        out.put("urlDedupTotal", urlDedup);
        out.put("filteredRowsTotal", lifetimeFilteredRows);
        out.put("processedTotal", processed);
        out.put("newEventsToday", newEventsToday);
        out.put("totalEvents", totalEvents);
        out.put("pushSuccessRate", pushRate);
        out.put("todayDeliveries", dTotal);
        out.put("todayTokens", Json.dbl(usage.get("tokensIn"), 0) + Json.dbl(usage.get("tokensOut"), 0));
        out.put("estimatedCost", usage.get("estimatedCost"));
        out.put("dailyTokenBudget", usage.get("dailyTokenBudget"));
        out.put("budgetUsagePercent", usage.get("budgetUsagePercent"));
        out.put("abnormalSources", abnormalSources);
        out.put("recentDeliveries", recentDeliveries);
        out.put("activeJobs", activeJobs);
        out.put("feishu", feishuService.status());
        return out;
    }

    private long count(String sql, Object... args) {
        Long c = jdbc.queryForObject(sql, Long.class, args);
        return c == null ? 0L : c;
    }

    public List<Map<String, Object>> trends(int days) {
        int n = Math.max(1, Math.min(30, days));
        ZoneId zone = ZoneId.of(props.getTimezone());
        LocalDate today = LocalDate.now(zone);
        long startMs = today.minusDays(n - 1L).atStartOfDay(zone).toInstant().toEpochMilli();
        List<Map<String, Object>> articles = jdbc.queryForList("SELECT fetched_at FROM raw_articles WHERE fetched_at>=?", startMs);
        List<Map<String, Object>> events = jdbc.queryForList("SELECT created_at FROM events WHERE created_at>=? AND status NOT IN ('NOISE','MERGED')", startMs);

        Map<String, Integer> artByDay = new LinkedHashMap<>();
        Map<String, Integer> evByDay = new LinkedHashMap<>();
        for (Map<String, Object> r : articles) {
            String d = LocalDate.from(java.time.Instant.ofEpochMilli(((Number) r.get("fetched_at")).longValue()).atZone(zone)).toString();
            artByDay.merge(d, 1, Integer::sum);
        }
        for (Map<String, Object> r : events) {
            String d = LocalDate.from(java.time.Instant.ofEpochMilli(((Number) r.get("created_at")).longValue()).atZone(zone)).toString();
            evByDay.merge(d, 1, Integer::sum);
        }

        List<Map<String, Object>> series = new ArrayList<>();
        for (int i = n - 1; i >= 0; i--) {
            LocalDate date = today.minusDays(i);
            Map<String, Object> usage = configService.getMap("usage.daily." + date, Map.of("tokensIn", 0L, "tokensOut", 0L));
            long tokens = (long) (Json.dbl(usage.get("tokensIn"), 0) + Json.dbl(usage.get("tokensOut"), 0));
            double cost = settings.estimateCost(usage);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("date", date.toString().substring(5));
            item.put("fullDate", date.toString());
            item.put("articles", artByDay.getOrDefault(date.toString(), 0));
            item.put("events", evByDay.getOrDefault(date.toString(), 0));
            item.put("tokens", tokens);
            item.put("cost", Math.round(cost * 10000.0) / 10000.0);
            series.add(item);
        }
        return series;
    }
}
