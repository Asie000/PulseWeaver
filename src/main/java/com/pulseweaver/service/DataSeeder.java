package com.pulseweaver.service;

import com.pulseweaver.common.Json;
import com.pulseweaver.common.TextUtils;
import com.pulseweaver.config.PulseProperties;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
public class DataSeeder implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final PushService pushService;
    private final SourceService sourceService;
    private final PulseProperties props;

    public DataSeeder(JdbcTemplate jdbc, PushService pushService, SourceService sourceService, PulseProperties props) {
        this.jdbc = jdbc;
        this.pushService = pushService;
        this.sourceService = sourceService;
        this.props = props;
    }

    @Override
    public void run(ApplicationArguments args) {
        long now = System.currentTimeMillis();
        Long sourceCount = jdbc.queryForObject("SELECT COUNT(*) FROM sources", Long.class);
        if (sourceCount == null || sourceCount == 0) {
            seedSources();
        }

        Long jobCount = jdbc.queryForObject("SELECT COUNT(*) FROM push_jobs", Long.class);
        if (jobCount == null || jobCount == 0) {
            pushService.createJob(Json.mapOf("name", "每日 AI 早报", "mode", "DIGEST", "cronExpr", "0 30 8 * * ?",
                    "channel", "MOCK", "targetId", "mock_chat_ai", "topN", 5, "dndRange", "23:00-07:30", "enabled", true,
                    "filter", Json.mapOf("categories", List.of("AI"), "minScore", 5.0, "lookbackHours", 24)));
            pushService.createJob(Json.mapOf("name", "技术深度晚报", "mode", "DIGEST", "cronExpr", "0 0 21 * * ?",
                    "channel", "MOCK", "targetId", "mock_chat_tech", "topN", 6, "dndRange", "23:00-07:30", "enabled", true,
                    "filter", Json.mapOf("minScore", 5.0, "lookbackHours", 24)));
            pushService.createJob(Json.mapOf("name", "周末技术周报", "mode", "DIGEST", "cronExpr", "0 0 20 ? * SUN",
                    "channel", "MOCK", "targetId", "mock_chat_week", "topN", 8, "enabled", true,
                    "filter", Json.mapOf("minScore", 5.0, "lookbackHours", 168)));
            pushService.createJob(Json.mapOf("name", "突发高优快讯", "mode", "BREAKING",
                    "channel", "MOCK", "targetId", "mock_chat_breaking", "topN", 3, "dndRange", "23:00-07:30", "enabled", true,
                    "filter", Json.mapOf("minScore", 9.0, "lookbackHours", 24)));
        }

        if (!props.isSeedDemo()) return;
        Long evCount = jdbc.queryForObject("SELECT COUNT(*) FROM events", Long.class);
        if (evCount != null && evCount == 0) seedDemoEvents(now);
        Long traceCount = jdbc.queryForObject("SELECT COUNT(*) FROM agent_traces", Long.class);
        if (traceCount != null && traceCount == 0) seedDemoTrace();
    }

    private void seedSources() {
        sourceService.create(Json.mapOf("name", "OpenAI Blog", "type", "RSS", "url", "https://openai.com/blog/rss.xml", "category", "AI", "baseWeight", 1.4));
        sourceService.create(Json.mapOf("name", "Hacker News", "type", "RSS", "url", "https://hnrss.org/frontpage", "category", "AI", "baseWeight", 1.1));
        sourceService.create(Json.mapOf("name", "阮一峰的网络日志", "type", "RSS", "url", "https://www.ruanyifeng.com/blog/atom.xml", "category", "后端", "baseWeight", 1.2));
        sourceService.create(Json.mapOf("name", "Solidot", "type", "RSS", "url", "https://www.solidot.org/index.rss", "category", "其他", "baseWeight", 1.0));
        sourceService.create(Json.mapOf("name", "InfoQ 中文", "type", "RSS", "url", "https://www.infoq.cn/feed", "category", "后端", "baseWeight", 1.0));
    }

    private void seedDemoEvents(long now) {
        String[][] seeds = {
                {"AI", "OpenAI 发布新一代推理模型 o4 旗舰版，Agent 工具调用成功率大幅提升",
                 "OpenAI 今日正式发布新一代推理模型，重点强化长链路工具调用与多智能体协作能力，在多项工程基准上刷新纪录。官方同步开放 API 与更低延迟的推理档位。",
                 "多信源确认新模型面向复杂工具链做了专门优化，但不同开发者对实际推理成本变化看法不一。", "9.6"},
                {"安全", "Linux 内核曝出高危本地提权漏洞 CVE-2026-XXXX，多个发行版紧急推送补丁",
                 "安全研究团队披露 Linux 内核内存子系统一处本地权限提升漏洞，攻击者可在特定配置下获取 root 权限。Ubuntu、Debian、RHEL 已陆续发布安全更新。",
                 "部分信源认为影响范围仅限特定模块，企业运维建议立即核对内核版本并优先重启受保护实例。", "9.4"},
                {"后端", "Spring Boot 4.2 正式版发布：原生支持 Java 21 虚拟线程调度增强与 Jackson 3",
                 "Spring 团队发布 Spring Boot 4.2，默认启用更细粒度的虚拟线程自动配置，升级 WebMVC 与 REST Client 体系，并带来新一代 Jackson 3 JSON 处理栈。",
                 "社区反馈升级平滑，但部分依赖 Jackson 2 内部 API 的第三方库仍需适配。", "8.8"},
                {"AI", "多家云厂商下调 Embedding 与轻量模型 API 价格最高达 40%",
                 "随着推理成本持续优化，多家主流云厂商本周集体下调向量嵌入和小参数模型调用价格，利好大规模 RAG 与语义检索应用。",
                 "分析师认为价格战利好开发者，但也压缩中小模型服务商利润空间。", "8.3"},
                {"硬件", "国产新一代 AI 加速芯片发布，推理能效比提升 35%",
                 "新一代推理芯片面向高并发在线推理场景优化内存带宽与互连结构，官方实测吞吐较前代提升约 35%。",
                 "首批量产供货周期与软件栈兼容性仍是下游客户评估重点。", "8.1"},
                {"财经", "企业级 AI 基础设施赛道完成新一轮 12 亿美元融资",
                 "多家机构联合领投企业级 AI 数据与调度基础设施公司新一轮融资，资金将用于全球化节点建设与推理编排引擎研发。",
                 "部分投资者提示估值偏高，关注商业化收入兑现节奏。", "7.6"},
                {"后端", "主流数据库发布 SIMD 向量化执行引擎新版本，分析查询提速 2 倍",
                 "新版本分析引擎在列式扫描与聚合路径引入 SIMD 指令优化，在标准基准测试中复杂分析查询平均提速约 2 倍。",
                 "实测收益依赖表结构与数据分布，老旧宽表收益相对有限。", "7.4"},
                {"AI", "开源社区推出轻量级本地代码审查 Agent，支持离线运行与 MCP 工具扩展",
                 "该项目基于 14B 参数代码模型构建，内置差异分析与安全规则检查工具，支持通过标准 MCP 协议接入私有代码库。",
                 "离线隐私优势明显，但大型跨仓库重构场景仍需云端大模型辅助。", "7.2"}
        };
        for (int i = 0; i < seeds.length; i++) {
            String[] s = seeds[i];
            String sourceName = i % 3 == 0 ? "OpenAI Blog" : i % 3 == 1 ? "Hacker News" : "InfoQ 中文";
            List<Long> sids = jdbc.queryForList("SELECT id FROM sources WHERE name=?", Long.class, sourceName);
            long sourceId = sids.get(0);
            long pub = now - (i * 38L + 15) * 60_000L;
            long created = now - (seeds.length - i) * 6 * 60_000L;

            jdbc.update("INSERT INTO events(topic_title,category,importance_score,centroid_vector,article_count,status,source_weight,preference_score,created_at,updated_at) VALUES(?,?,?,?,2,'SUMMARIZED',?,5.5,?,?)",
                    s[1], s[0], Double.parseDouble(s[4]), TextUtils.vectorToJson(TextUtils.localEmbed(s[1] + " " + s[2], 256)), 1.2, created, created);
            Long evId = jdbc.queryForObject("SELECT id FROM events WHERE topic_title=?", Long.class, s[1]);

            String u1 = "https://demo.pulseweaver.local/news/" + (1000 + i * 2);
            String u2 = "https://demo.pulseweaver.local/news/" + (1001 + i * 2) + "?utm_source=feed";
            String u1n = TextUtils.normalizeUrl(u1);
            String u2n = TextUtils.normalizeUrl(u2);
            jdbc.update("INSERT INTO raw_articles(source_id,url,url_hash,simhash,embedding_vector,title,content,published_at,fetched_at,event_id,process_status,category) VALUES(?,?,?,?,?,?,?,?,?,?,'SUMMARIZED',?)",
                    sourceId, u1n, TextUtils.sha256Hex(u1n), TextUtils.simhash(s[1], s[2]), TextUtils.vectorToJson(TextUtils.localEmbed(s[1] + " " + s[2], 256)),
                    s[1], s[2], pub, pub, evId, s[0]);
            Long a1 = jdbc.queryForObject("SELECT id FROM raw_articles WHERE url_hash=?", Long.class, TextUtils.sha256Hex(u1n));
            jdbc.update("INSERT INTO raw_articles(source_id,url,url_hash,simhash,embedding_vector,title,content,published_at,fetched_at,event_id,process_status,category) VALUES(?,?,?,?,?,?,?,?,?,?,'SUMMARIZED',?)",
                    sourceId, u2n, TextUtils.sha256Hex(u2n), TextUtils.simhash(s[1] + " 补充视角", s[3]), TextUtils.vectorToJson(TextUtils.localEmbed(s[1] + " " + s[3], 256)),
                    s[1] + "：各方回应与行业影响跟进", s[2] + " " + s[3], pub + 600_000, pub + 600_000, evId, s[0]);
            Long a2 = jdbc.queryForObject("SELECT id FROM raw_articles WHERE url_hash=?", Long.class, TextUtils.sha256Hex(u2n));

            Map<String, Object> summary = Json.mapOf(
                    "headline", s[1],
                    "key_points", List.of(
                            Json.mapOf("point", s[2], "cited_article_ids", List.of(a1)),
                            Json.mapOf("point", s[3], "cited_article_ids", List.of(a2))
                    ),
                    "perspectives", List.of(s[3]),
                    "delta_note", "多信源交叉验证完成，已形成首版结构化摘要。"
            );
            jdbc.update("UPDATE events SET summary_json=? WHERE id=?", Json.write(summary), evId);
            jdbc.update("INSERT INTO event_timeline(event_id,delta_summary,cited_article_ids,happened_at) VALUES(?,?,?,?)", evId, "首次报道：" + s[1], Json.write(List.of(a1)), pub);
            jdbc.update("INSERT INTO event_timeline(event_id,delta_summary,cited_article_ids,happened_at) VALUES(?,?,?,?)", evId, "信源补充视角：" + s[3], Json.write(List.of(a2)), pub + 600_000);
        }

        // Seed one realistic delivery + binding so parent_msg_id context pinning can be tested immediately
        Long jobId = jdbc.queryForObject("SELECT id FROM push_jobs WHERE name='技术深度晚报' LIMIT 1", Long.class);
        List<Long> topEventIds = jdbc.queryForList("SELECT id FROM events ORDER BY importance_score DESC LIMIT 3", Long.class);
        String msgId = "om_demo_card_001";
        int idx = 1;
        for (Long eid : topEventIds) {
            jdbc.update("INSERT INTO push_deliveries(job_id,window_key,event_id,platform_msg_id,status,error_msg,retry_count,sent_at,batch_index,batch_total,duration_ms) VALUES(?,?,?,?,'SENT',NULL,0,?,1,1,128)",
                    jobId, "demo_seed_20261227", eid, msgId, now - 3600_000L);
            idx++;
        }
        jdbc.update("INSERT INTO push_bindings(channel,platform_msg_id,event_ids_json,pushed_at) VALUES('MOCK',?,?,?)",
                msgId, Json.write(topEventIds), now - 3600_000L);
    }

    private void seedDemoTrace() {
        long now = System.currentTimeMillis();
        Long pinned = jdbc.queryForObject("SELECT id FROM events ORDER BY importance_score DESC LIMIT 1", Long.class);
        List<Map<String, Object>> steps = List.of(
                Json.mapOf("seq", 1, "type", "context_pin", "name", "上下文锚定", "latencyMs", 0, "input", Json.mapOf("parentMsgId", "om_demo_card_001"), "output", Json.mapOf("pinnedEventId", pinned)),
                Json.mapOf("seq", 2, "type", "tool_call", "name", "get_event_timeline", "latencyMs", 12, "input", Json.mapOf("eventId", pinned), "output", Json.mapOf("preview", "返回事件摘要、3 个时间线节点与 2 个信源链接")),
                Json.mapOf("seq", 3, "type", "citation_validation", "name", "引用合法性校验", "latencyMs", 1, "input", Map.of(), "output", Json.mapOf("removedHallucinatedRefs", 0))
        );
        jdbc.update("INSERT INTO agent_traces(trace_id,session_id,user_query,pinned_event_id,tool_calls_json,model_used,is_fallback,tokens_in,tokens_out,latency_ms,status,final_answer,created_at) VALUES(?,?,?,?,?,?,0,?,?,?,'SUCCESS',?,?)",
                "demo-trace-0001", "demo_session", "引用卡片追问：这件事目前有哪些实质性进展？", pinned, Json.write(steps), "local-planner", 420, 380, 86,
                "当前事件已完成跨源聚合，核心结论与最新节点均已整理（演示 Trace，可在上方调试对话框直接发起新对话生成真实记录）。", now - 1800_000L);
    }
}
