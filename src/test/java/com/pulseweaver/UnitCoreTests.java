package com.pulseweaver;

import com.pulseweaver.common.CryptoService;
import com.pulseweaver.common.JwtService;
import com.pulseweaver.common.TextUtils;
import com.pulseweaver.config.PulseProperties;
import com.pulseweaver.bot.AgentTools;
import com.pulseweaver.common.Json;
import com.pulseweaver.push.PushCardBuilder;
import com.pulseweaver.service.AgentService;
import com.pulseweaver.service.PushService;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class UnitCoreTests {

    @Test
    void urlNormalizationStripsTrackingParamsAndSorts() {
        String u = TextUtils.normalizeUrl("HTTPS://Example.com/News/?utm_source=weibo&b=2&a=1&ref=share#top");
        assertEquals("https://example.com/News?a=1&b=2", u);
    }

    @Test
    void simHashDetectsNearDuplicateText() {
        String t1 = "OpenAI 发布新一代推理模型，工具调用能力与推理速度大幅提升";
        String t2 = "OpenAI 发布新一代推理模型，工具调用能力与推理速度大幅提升！";
        String s1 = TextUtils.simhash(t1, t1);
        String s2 = TextUtils.simhash(t2, t2);
        assertTrue(TextUtils.hamming(s1, s2) <= 3);
        String s3 = TextUtils.simhash("全球小麦期货市场波动加剧", "农产品供应链与气候影响分析");
        assertTrue(TextUtils.hamming(s1, s3) > 3);
    }

    @Test
    void aesGcmAndJwtRoundTripAndTamperRejection() {
        PulseProperties props = new PulseProperties();
        CryptoService crypto = new CryptoService(props);
        String secret = "my-super-secret-api-key-12345";
        String enc = crypto.encrypt(secret);
        assertTrue(enc.startsWith("v1:"));
        assertNotEquals(secret, enc);
        assertEquals(secret, crypto.decrypt(enc));

        JwtService jwt = new JwtService(props);
        String token = jwt.issue("admin");
        assertEquals("admin", jwt.verify(token));
        assertNull(jwt.verify(token.substring(0, token.length() - 2) + "xx"));
    }

    @Test
    void dndOvernightWindowLogic() {
        ZoneId zone = ZoneId.of("Asia/Shanghai");
        assertTrue(PushService.isInDnd("23:00-07:30", ZonedDateTime.of(2026, 12, 27, 23, 30, 0, 0, zone)));
        assertTrue(PushService.isInDnd("23:00-07:30", ZonedDateTime.of(2026, 12, 27, 6, 15, 0, 0, zone)));
        assertFalse(PushService.isInDnd("23:00-07:30", ZonedDateTime.of(2026, 12, 27, 7, 30, 0, 0, zone)));
        assertFalse(PushService.isInDnd("23:00-07:30", ZonedDateTime.of(2026, 12, 27, 12, 0, 0, 0, zone)));
    }

    @Test
    void citationValidatorStripsHallucinatedRefsOnly() {
        var check = AgentService.validateCitations("核心结论[1]成立[2]，但是[88]不存在。", Set.of(1, 2));
        assertEquals(1, check.removedCount());
        assertEquals(Set.of(1, 2), check.usedRefs());
        assertFalse(check.cleanedAnswer().contains("[88]"));
    }

    @Test
    void localChineseQueryCleaningAndToolRoutingWork() {
        assertEquals("AI 大模型", AgentTools.cleanLocalQuery("有哪些 AI 大模型最新动态？"));
        assertEquals("Spring Boot 4", AgentTools.cleanLocalQuery("帮我查一下最近关于 Spring Boot 4 的报道"));
        assertEquals("Linux 安全漏洞", AgentTools.cleanLocalQuery("Linux 安全漏洞相关报道有哪些？"));

        var d1 = AgentService.chooseToolByRule("有哪些 AI 大模型最新动态？", null);
        assertEquals("search_news_archive", d1.toolName());
        assertEquals("AI 大模型", d1.arguments().get("query"));

        var d2 = AgentService.chooseToolByRule("对比当前事件各信源观点与分歧", null);
        assertEquals("get_event_timeline", d2.toolName());
        assertEquals(0L, ((Number) d2.arguments().get("eventId")).longValue());
    }

    @Test
    void cardBuilderSplitsByByteBudgetWithoutLosingEvents() {
        PushCardBuilder builder = new PushCardBuilder("http://localhost:8088");
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Map<String, Object> item = new HashMap<>();
            item.put("id", (long) (i + 1));
            item.put("topicTitle", "跨源聚类长标题测试事件编号" + i);
            item.put("importanceScore", 8.4);
            item.put("category", "AI");
            item.put("articleCount", 2);
            item.put("summary", Json.mapOf("headline", "核心结论：跨源聚合事件的结构化摘要信息，包含足够长度的文本以测试自动拆包",
                    "key_points", List.of("要点一：详细描述本次情报的关键事实内容与背景信息，确保序列化后字节数足够大",
                            "要点二：补充第二个关键事实描述，包含更多中文内容字节以触发拆包逻辑"),
                    "delta_note", "增量变化说明：新增多家信源交叉验证结果与补充视角"));
            item.put("articleUrls", List.of("https://example.com/news/" + i));
            items.add(item);
        }
        var batches = builder.buildBatches("测试早报", "DIGEST", items, 1200);
        assertTrue(batches.size() >= 2, "Expected multiple cards when maxBytes=1200");
        List<Long> allIds = new ArrayList<>();
        for (int i = 0; i < batches.size(); i++) {
            allIds.addAll(batches.get(i).eventIds());
            Map<String, Object> header = Json.safeMap(batches.get(i).card().get("header"));
            Map<String, Object> title = Json.safeMap(header.get("title"));
            assertEquals("测试早报（" + (i + 1) + "/" + batches.size() + "）", String.valueOf(title.get("content")));
        }
        assertEquals(List.of(1L, 2L, 3L, 4L), allIds);
    }
}
