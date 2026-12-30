package com.pulseweaver;

import com.pulseweaver.common.Json;

import com.jayway.jsonpath.JsonPath;
import com.pulseweaver.bot.AgentTools;
import com.pulseweaver.collect.FeedParser;
import com.pulseweaver.collect.ParsedEntry;
import com.pulseweaver.service.PipelineService;
import com.pulseweaver.service.PushService;
import com.pulseweaver.service.SettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK, properties = {
        "pulse.seed-demo=false",
        "pulse.collect.enabled=false",
        "pulse.admin-username=admin",
        "pulse.admin-password=test-admin-pass",
        "pulse.jwt-secret=integration-test-jwt-secret-key-32-bytes-minimum-length"
})
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PulseWeaverIntegrationTest {
    private static final Path DB_DIR;
    static {
        try {
            DB_DIR = Files.createTempDirectory("pulseweaver-it-");
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + DB_DIR.resolve("test.db").toString().replace("\\", "/"));
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired PipelineService pipelineService;
    @Autowired FeedParser feedParser;
    @Autowired PushService pushService;
    @Autowired SettingsService settings;
    @Autowired AgentTools agentTools;

    private String token;
    private long sourceId;

    @BeforeEach
    void login() throws Exception {
        if (token == null) {
            MvcResult res = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"admin\",\"password\":\"test-admin-pass\"}"))
                    .andExpect(status().isOk()).andReturn();
            token = JsonPath.read(res.getResponse().getContentAsString(), "$.data.token");
        }
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder withAuth(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder b) {
        return b.header("Authorization", "Bearer " + token);
    }

    @Test
    @Order(1)
    void securityBlocksUnauthenticatedAndBadLogin() throws Exception {
        mvc.perform(get("/api/v1/sources")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"admin\",\"password\":\"wrong\"}")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/health")).andExpect(status().isOk());
    }

    @Test
    @Order(2)
    void feedParsingPipelineDedupClusterAndCircuit() throws Exception {
        String rss = """
                <?xml version="1.0" encoding="UTF-8"?>
                <rss version="2.0"><channel><title>Tech Feed</title>
                <item><title>OpenAI 发布全新推理模型提升复杂工具调用能力</title><link>https://tech.example.com/ai-model?utm_medium=rss</link><description><![CDATA[<p>OpenAI 正式发布全新推理模型，支持超长上下文与多步工具调用，企业级智能体开发效率大幅提升。该模型在代码生成、逻辑推理和多模态理解测试中均取得领先成绩。</p>]]></description><pubDate>Sun, 27 Dec 2026 10:00:00 GMT</pubDate></item>
                <item><title>英伟达推出新一代数据中心 GPU 芯片</title><link>https://tech.example.com/gpu-chip</link><description>新一代 GPU 面向大规模推理集群优化显存带宽与能效表现，单机柜算力密度提升超过百分之三十，多家云服务商宣布首批部署计划，预计下季度开始规模供货。</description></item>
                <item><title>广告推广：稳赚不赔投资群</title><link>https://tech.example.com/ad</link><description>这是一个普通的正文内容长度超过六十个字符用来验证关键词黑名单是否生效不会被广告干扰。</description></item>
                </channel></rss>
                """;
        var parsed = feedParser.parse("RSS", rss, "AI");
        assertEquals(3, parsed.size());

        Map<String, Object> src = sourcePost("Tech Source", "https://tech.example.com/feed.xml");
        sourceId = ((Number) src.get("id")).longValue();
        Map<String, Object> stats = pipelineService.ingest(jdbc.queryForMap("SELECT * FROM sources WHERE id=?", sourceId), parsed);
        assertEquals(3, ((Number) stats.get("fetched")).intValue());
        assertEquals(1, ((Number) stats.get("ruleFiltered")).intValue());

        // Exact URL dedup with tracking param difference
        List<ParsedEntry> dupUrl = List.of(new ParsedEntry("https://tech.example.com/ai-model?utm_source=twitter",
                "OpenAI 发布全新推理模型提升复杂工具调用能力", parsed.get(0).content(), "", System.currentTimeMillis(), "AI"));
        Map<String, Object> stats2 = pipelineService.ingest(jdbc.queryForMap("SELECT * FROM sources WHERE id=?", sourceId), dupUrl);
        assertEquals(1, ((Number) stats2.get("urlDedup")).intValue());

        // Circuit breaker opens after 5 failures using unroutable local test URL (persist updates fail_count)
        Map<String, Object> bad = sourcePost("Unstable Source", "http://127.0.0.1:1/unreachable-rss");
        long badId = ((Number) bad.get("id")).longValue();
        for (int i = 0; i < 5; i++) {
            com.pulseweaver.service.SourceService ss = applicationContextSourceService();
            ss.fetch(badId, true);
        }
        Integer failCount = jdbc.queryForObject("SELECT fail_count FROM sources WHERE id=?", Integer.class, badId);
        String status = jdbc.queryForObject("SELECT status FROM sources WHERE id=?", String.class, badId);
        assertEquals(5, failCount);
        assertEquals("CIRCUIT_OPEN", status);
        mvc.perform(withAuth(post("/api/v1/sources/" + badId + "/reset-circuit"))).andExpect(status().isOk());
        assertEquals("ACTIVE", jdbc.queryForObject("SELECT status FROM sources WHERE id=?", String.class, badId));
    }

    @Autowired private org.springframework.context.ApplicationContext applicationContext;
    private com.pulseweaver.service.SourceService applicationContextSourceService() {
        return applicationContext.getBean(com.pulseweaver.service.SourceService.class);
    }

    private Map<String, Object> sourcePost(String name, String url) throws Exception {
        MvcResult res = mvc.perform(withAuth(post("/api/v1/sources")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"url\":\"" + url + "\",\"type\":\"RSS\",\"category\":\"AI\",\"baseWeight\":1.2}"))
                .andExpect(status().isOk()).andReturn();
        return JsonPath.read(res.getResponse().getContentAsString(), "$.data");
    }

    @Test
    @Order(3)
    void pushEngineIdempotencyCardSplitAndDynamicCron() throws Exception {
        // Seed events with distinct scores if not present
        MvcResult evRes = mvc.perform(withAuth(get("/api/v1/events?limit=50"))).andExpect(status().isOk()).andReturn();
        Integer total = JsonPath.read(evRes.getResponse().getContentAsString(), "$.data.total");
        assertTrue(total != null && total >= 2, "Expected at least 2 clustered events from pipeline");

        String jobBody = """
                {"name":"集成测试早报","mode":"DIGEST","cronExpr":"0 15 9 * * ?","channel":"MOCK","targetId":"mock_it","topN":10,
                 "dndRange":"23:00-07:30","enabled":true,"filter":{"minScore":1,"cardMaxBytes":1600,"lookbackHours":72}}
                """;
        MvcResult jRes = mvc.perform(withAuth(post("/api/v1/push-jobs")).contentType(MediaType.APPLICATION_JSON).content(jobBody))
                .andExpect(status().isOk()).andReturn();
        Integer jobId = JsonPath.read(jRes.getResponse().getContentAsString(), "$.data.id");
        Boolean scheduled = JsonPath.read(jRes.getResponse().getContentAsString(), "$.data.scheduledInMemory");
        assertTrue(scheduled, "Job must be registered in TaskScheduler without restart");

        MvcResult prev = mvc.perform(withAuth(post("/api/v1/push-jobs/" + jobId + "/preview"))).andReturn();
        Integer cardCount = JsonPath.read(prev.getResponse().getContentAsString(), "$.data.cardCount");
        assertNotNull(cardCount);
        assertTrue(cardCount >= 1);

        MvcResult trig1 = mvc.perform(withAuth(post("/api/v1/push-jobs/" + jobId + "/trigger-now")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))).andReturn();
        int sent1 = JsonPath.read(trig1.getResponse().getContentAsString(), "$.data.sentEvents");
        assertTrue(sent1 > 0);

        // Repeat trigger without force -> idempotent skip, zero new rows
        Integer beforeCount = jdbc.queryForObject("SELECT COUNT(*) FROM push_deliveries WHERE job_id=? AND status='SENT'", Integer.class, jobId);
        MvcResult trig2 = mvc.perform(withAuth(post("/api/v1/push-jobs/" + jobId + "/trigger-now")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))).andReturn();
        int sent2 = JsonPath.read(trig2.getResponse().getContentAsString(), "$.data.sentEvents");
        assertEquals(0, sent2);
        Integer afterCount = jdbc.queryForObject("SELECT COUNT(*) FROM push_deliveries WHERE job_id=? AND status='SENT'", Integer.class, jobId);
        assertEquals(beforeCount, afterCount);

        // Dynamic update disables scheduler entry and changes Cron immediately
        MvcResult toggled = mvc.perform(withAuth(post("/api/v1/push-jobs/" + jobId + "/toggle")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))).andReturn();
        assertFalse((Boolean) JsonPath.read(toggled.getResponse().getContentAsString(), "$.data.enabledBool"));

        mvc.perform(withAuth(post("/api/v1/push-jobs/validate-cron").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cronExpr\":\"0 0 8 * * ?\"}"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(true))
                .andExpect(jsonPath("$.data.nextFive.length()").value(5));
        mvc.perform(withAuth(post("/api/v1/push-jobs/validate-cron").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cronExpr\":\"not-a-cron\"}"))).andExpect(jsonPath("$.data.valid").value(false));
    }

    @Test
    @Order(4)
    void agentContextPinningSsrfHitlAndMcpProtocol() throws Exception {
        // Seed push binding for context pinning
        Long evId = jdbc.queryForObject("SELECT id FROM events ORDER BY importance_score DESC LIMIT 1", Long.class);
        jdbc.update("INSERT OR IGNORE INTO push_bindings(channel,platform_msg_id,event_ids_json,pushed_at) VALUES('MOCK',?,?,?)",
                "om_it_card", "[" + evId + "]", System.currentTimeMillis());

        // Context pinned chat
        MvcResult chatRes = mvc.perform(withAuth(post("/api/v1/agent/chat")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"这件事目前有哪些关键事实？\",\"parentMsgId\":\"om_it_card\"}"))
                .andExpect(status().isOk()).andReturn();
        assertEquals(evId, ((Number) JsonPath.read(chatRes.getResponse().getContentAsString(), "$.data.pinnedEventId")).longValue());
        String traceId = JsonPath.read(chatRes.getResponse().getContentAsString(), "$.data.traceId");
        mvc.perform(withAuth(get("/api/v1/traces/" + traceId))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.steps").isArray())
                .andExpect(jsonPath("$.data.steps[0].type").value("context_pin"));

        // SSRF blocked
        String ssrf = agentTools.read_external_url("http://127.0.0.1:8080/api/v1/health");
        assertTrue(ssrf.contains("SSRF") || ssrf.contains("拦截"), ssrf);

        // HITL subscription update only applies after confirmation
        List<Map<String, Object>> jobsBefore = jdbc.queryForList("SELECT id, cron_expr FROM push_jobs WHERE name LIKE '%晚报%' OR name LIKE '%早报%'");
        MvcResult hitlChat = mvc.perform(withAuth(post("/api/v1/agent/chat")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"把晚报改到 22 点\"}")).andExpect(status().isOk()).andReturn();
        String cToken = JsonPath.read(hitlChat.getResponse().getContentAsString(), "$.data.confirmationCard.confirmationToken");
        assertNotNull(cToken);

        mvc.perform(withAuth(post("/api/v1/agent/confirm")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + cToken + "\",\"approved\":true}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.applied").value(true));
        // Reusing token fails (one-time token)
        mvc.perform(withAuth(post("/api/v1/agent/confirm")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + cToken + "\",\"approved\":true}")).andExpect(jsonPath("$.data.ok").value(false));

        // MCP JSON-RPC endpoint auth and tools/list & tools/call
        String mcpToken = settings.getMcpToken();
        mvc.perform(post("/mcp").contentType(MediaType.APPLICATION_JSON).content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/mcp").header("Authorization", "Bearer " + mcpToken).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.result.serverInfo.name").value("pulseweaver-mcp-server"));
        mvc.perform(post("/mcp").header("Authorization", "Bearer " + mcpToken).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.result.tools.length()").value(6));
        mvc.perform(post("/mcp").header("Authorization", "Bearer " + mcpToken).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"search_news_archive\",\"arguments\":{\"query\":\"OpenAI\"}}}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.result.isError").value(false));
    }

    @Test
    @Order(5)
    void eventMergeSplitAnd25CaseEvaluationPass() throws Exception {
        List<Long> ids = jdbc.queryForList("SELECT id FROM events WHERE status IN ('SUMMARIZED','SCORED') ORDER BY id LIMIT 3", Long.class);
        assertTrue(ids.size() >= 2);
        if (ids.size() >= 3) {
            MvcResult mergeRes = mvc.perform(withAuth(post("/api/v1/events/merge")).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"targetEventId\":" + ids.get(0) + ",\"sourceEventIds\":[" + ids.get(2) + "]}"))
                    .andExpect(status().isOk()).andReturn();
            Integer newTotal = JsonPath.read(mergeRes.getResponse().getContentAsString(), "$.data.articleCount");
            assertTrue(newTotal >= 2);
        }

        List<Long> arts = jdbc.queryForList("SELECT id FROM raw_articles WHERE event_id=?", Long.class, ids.get(0));
        if (arts.size() >= 2) {
            mvc.perform(withAuth(post("/api/v1/events/" + ids.get(0) + "/split")).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"articleIds\":[" + arts.get(arts.size() - 1) + "],\"topicTitle\":\"人工拆分验证事件\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").exists());
        }

        MvcResult eval = mvc.perform(withAuth(post("/api/v1/traces/evals/run"))).andExpect(status().isOk()).andReturn();
        Integer passed = JsonPath.read(eval.getResponse().getContentAsString(), "$.data.passedCases");
        assertEquals(25, passed, "All 25 offline evaluation cases should pass: " + eval.getResponse().getContentAsString());
    }

    @Test
    @Order(6)
    void naturalLanguageAgentSearchAndUnanchoredTimelineWork() throws Exception {
        MvcResult r1 = mvc.perform(withAuth(post("/api/v1/agent/chat")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"有哪些 AI 大模型最新动态？\"}")).andExpect(status().isOk()).andReturn();
        String body1 = r1.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        String ans1 = JsonPath.read(body1, "$.data.answer");
        Integer citedCount1 = JsonPath.read(body1, "$.data.citedArticles.length()");
        assertFalse(ans1.contains("当前归档库无相关信源"), "Natural Chinese query should recall archived AI events: " + ans1);
        assertTrue(citedCount1 != null && citedCount1 > 0, "Answer should carry verified citations");

        MvcResult r2 = mvc.perform(withAuth(post("/api/v1/agent/chat")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"英伟达 GPU 芯片相关报道有哪些？\"}")).andExpect(status().isOk()).andReturn();
        String body2 = r2.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(((String) JsonPath.read(body2, "$.data.answer")).contains("当前归档库无相关信源"), body2);

        MvcResult r3 = mvc.perform(withAuth(post("/api/v1/agent/chat")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"对比当前事件各信源观点与分歧\"}")).andExpect(status().isOk()).andReturn();
        String body3 = r3.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(((String) JsonPath.read(body3, "$.data.answer")).contains("自动选择"), body3);
        assertTrue(r3.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8).contains("get_event_timeline"));
    }

    @Test
    @Order(7)
    void hitlDoesNotConfuseTimeDigitsWithJobId() throws Exception {
        Long eveningId = jdbc.queryForObject("SELECT id FROM push_jobs WHERE name LIKE '%晚报%' ORDER BY id LIMIT 1", Long.class);
        Long maxId = jdbc.queryForObject("SELECT MAX(id) FROM push_jobs", Long.class);
        long nextId = maxId == null ? 1 : maxId;
        int n = 0;
        while (nextId < 25) {
            n++;
            nextId++;
            jdbc.update("INSERT INTO push_jobs(name,mode,cron_expr,channel,target_id,top_n,enabled,created_at,updated_at) VALUES(?,?,?,?,?,?,0,?,?)",
                    "填充任务" + n, "DIGEST", "0 0 6 * * ?", "MOCK", "mock", 5, System.currentTimeMillis(), System.currentTimeMillis());
        }
        MvcResult chat = mvc.perform(withAuth(post("/api/v1/agent/chat")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"把晚报改到 22 点\"}")).andExpect(status().isOk()).andReturn();
        Integer targetJobId = JsonPath.read(chat.getResponse().getContentAsString(), "$.data.confirmationCard.params.jobId");
        assertEquals(eveningId.intValue(), targetJobId.intValue(), "22 in '22 点' must never be mistaken for job id 22");
    }

    @Test
    @Order(8)
    void partialWindowRecoverySkipsSentEventsAndRetryActuallyResends() {
        Long jobId = jdbc.queryForObject("SELECT id FROM push_jobs WHERE name='集成测试早报'", Long.class);
        List<Long> eids = jdbc.queryForList("SELECT id FROM events WHERE status IN ('SUMMARIZED','SCORED') ORDER BY id LIMIT 2", Long.class);
        assertTrue(eids.size() >= 2);
        long preSentEvent = eids.get(0);
        String windowKey = "recovery_it_" + System.nanoTime();
        jdbc.update("INSERT INTO push_deliveries(job_id,window_key,event_id,platform_msg_id,status,sent_at) VALUES(?,?,?,'om_keep_original_msg_id','SENT',?)",
                jobId, windowKey, preSentEvent, System.currentTimeMillis());

        Map<String, Object> res = pushService.executeJob(jobId, windowKey, true, true);
        assertTrue(((Number) res.get("sentEvents")).intValue() >= 1);
        List<String> msgIds = jdbc.queryForList("SELECT platform_msg_id FROM push_deliveries WHERE job_id=? AND window_key=? AND event_id=?",
                String.class, jobId, windowKey, preSentEvent);
        assertEquals(1, msgIds.size(), "Already-sent event in same window must not be resent or duplicated");
        assertEquals("om_keep_original_msg_id", msgIds.get(0));

        Long rowId = jdbc.queryForObject("SELECT id FROM push_deliveries WHERE job_id=? AND window_key=? AND event_id=?",
                Long.class, jobId, windowKey, preSentEvent);
        int newRowsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM push_deliveries WHERE event_id=? AND window_key LIKE 'retry_%'", Integer.class, preSentEvent);
        Map<String, Object> retryRes = pushService.retryDelivery(rowId);
        assertEquals(1, ((Number) retryRes.get("sentEvents")).intValue());
        int newRowsAfter = jdbc.queryForObject("SELECT COUNT(*) FROM push_deliveries WHERE event_id=? AND window_key LIKE 'retry_%'", Integer.class, preSentEvent);
        assertEquals(newRowsBefore + 1, newRowsAfter, "Retry on an already-SENT row should create a fresh resend record");
    }

    @Test
    @Order(9)
    void monthlyBudgetEnforcementAndInputValidation() throws Exception {
        Map<String, Object> orig = new java.util.HashMap<>(settings.getBudgetPolicy());
        try {
            Map<String, Object> mod = new java.util.HashMap<>(orig);
            mod.put("dailyTokenBudget", 1_000_000_000L);
            mod.put("monthlyTokenBudget", 1000L);
            settings.saveBudgetPolicy(mod);
            settings.recordUsage("main", 1500, 0);
            assertTrue(settings.isBudgetExceeded(), "Monthly budget overage must trigger budget exceeded");
            assertTrue((double) settings.getTodayUsage().get("monthlyBudgetUsagePercent") >= 100.0);
        } finally {
            settings.saveBudgetPolicy(orig);
        }

        mvc.perform(withAuth(post("/api/v1/preferences")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dimension\":\"KEYWORD\",\"targetKey\":\"\",\"weight\":1}")).andExpect(status().isBadRequest());
        Long evId = jdbc.queryForObject("SELECT id FROM events LIMIT 1", Long.class);
        mvc.perform(withAuth(patch("/api/v1/events/" + evId)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"HACKED\"}")).andExpect(status().isBadRequest());
    }

    @Test
    @Order(10)
    void loginRateLimitBlocksBruteForceAfterRepeatedFailures() throws Exception {
        for (int i = 0; i < 8; i++) {
            mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"username\":\"bruteforce_user\",\"password\":\"bad" + i + "\"}")).andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"bruteforce_user\",\"password\":\"bad-again\"}"))
                .andExpect(status().is(429));
    }

    @Test
    void exportDigestAndBatchStatusWork() throws Exception {
        MvcResult evRes = mvc.perform(withAuth(get("/api/v1/events?limit=5"))).andExpect(status().isOk()).andReturn();
        List<Map<String, Object>> items = (List<Map<String, Object>>) ((Map<String, Object>) Json.map(evRes.getResponse().getContentAsString()).get("data")).get("items");

        MvcResult digestRes = mvc.perform(withAuth(get("/api/v1/events/export-digest?limit=10")))
                .andExpect(status().isOk())
                .andReturn();
        String md = digestRes.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(md.contains("# PulseWeaver 情报简报"));

        if (!items.isEmpty()) {
            long firstId = ((Number) items.get(0).get("id")).longValue();
            String prevStatus = String.valueOf(items.get(0).get("status"));
            mvc.perform(withAuth(post("/api/v1/events/batch-status"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(Json.write(Map.of("eventIds", List.of(firstId), "status", "ARCHIVED"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.updated").value(1));
            // Restore original status so other tests remain unaffected
            if (List.of("SUMMARIZED", "NOISE", "ARCHIVED", "SCORED").contains(prevStatus)) {
                mvc.perform(withAuth(post("/api/v1/events/batch-status"))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(Json.write(Map.of("eventIds", List.of(firstId), "status", prevStatus))))
                        .andExpect(status().isOk());
            }
        }
    }
}
