package com.pulseweaver.service;

import com.pulseweaver.common.Json;
import com.pulseweaver.common.TextUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class EvalService {
    private final ConfigService configService;

    public EvalService(ConfigService configService) {
        this.configService = configService;
    }

    public List<Map<String, Object>> history() {
        List<Object> list = Json.list(configService.getRaw("eval.history", "[]"));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : list) out.add(Json.safeMap(o));
        return out;
    }

    public Map<String, Object> runEvaluation() {
        List<Map<String, Object>> details = new ArrayList<>();

        // 8 dedup cases (URL normalization + SimHash Hamming <= 3)
        Object[][] dedupCases = {
                {"https://example.com/a?id=1&utm_source=zhihu", "https://example.com/a?id=1", "AI 大模型发布新能力", "AI 大模型发布新能力", true, "exact"},
                {"https://example.com/b?spm=1&x=2", "https://example.com/b?x=2", "Spring Boot 4.2 正式发布", "Spring Boot 4.2 正式发布", true, "exact"},
                {"https://example.com/c", "https://example.com/c", "OpenAI 发布 GPT 新模型提升推理能力", "OpenAI 发布 GPT 新模型提升推理能力！", true, "simhash"},
                {"https://example.com/d1", "https://example.com/d2", "英伟达发布新一代 GPU 架构芯片性能翻倍提升数据中心算力", "英伟达发布新一代 GPU 架构芯片性能翻倍提升数据中心算力", true, "simhash"},
                {"https://example.com/e1", "https://example.com/e2", "苹果公司发布全新智能手机产品", "全球小麦产量因气候异常出现波动", false, "simhash"},
                {"https://example.com/f1", "https://example.com/f2", "Java 21 虚拟线程高并发实践总结", "Python 异步爬虫框架入门教程详解", false, "simhash"},
                {"https://example.com/g1", "https://example.com/g2", "Linux 内核 6.12 稳定版正式发布包含大量驱动更新", "某连锁餐饮品牌推出春季新品套餐", false, "simhash"},
                {"https://example.com/h1?ref=twitter", "https://example.com/h1", "Rust 语言在数据库内核中的应用", "Rust 语言在数据库内核中的应用", true, "exact"}
        };
        int dedupOk = 0;
        for (int i = 0; i < dedupCases.length; i++) {
            Object[] c = dedupCases[i];
            String u1 = TextUtils.normalizeUrl((String) c[0]);
            String u2 = TextUtils.normalizeUrl((String) c[1]);
            boolean predicted;
            String strategy = (String) c[5];
            if (u1.equals(u2)) predicted = true;
            else {
                String s1 = TextUtils.simhash((String) c[2], "");
                String s2 = TextUtils.simhash((String) c[3], "");
                predicted = TextUtils.hamming(s1, s2) <= 3;
            }
            boolean pass = predicted == (boolean) c[4];
            if (pass) dedupOk++;
            details.add(Json.mapOf("category", "DEDUP", "name", "去重样本 #" + (i + 1) + " (" + strategy + ")", "pass", pass, "expected", c[4], "actual", predicted));
        }

        // 12 tool routing cases
        String[][] toolCases = {
                {"帮我查一下最近关于 Spring Boot 4 的报道", "search_news_archive"},
                {"有哪些 AI 大模型相关新闻", "search_news_archive"},
                {"查一下今天的安全漏洞资讯", "search_news_archive"},
                {"查看事件 3 的完整时间线和演变", "get_event_timeline"},
                {"事件 #5 各个信源观点有什么分歧对比", "get_event_timeline"},
                {"https://blog.example.com/post/123 这篇外部文章讲了什么", "read_external_url"},
                {"把这个事件标为噪音，不感兴趣", "record_feedback"},
                {"帮我追踪后续进展，关注后续动态", "record_feedback"},
                {"把晚报改到 22 点推送", "manage_subscription"},
                {"把「广告推广」加入黑名单全局屏蔽", "manage_subscription"},
                {"将当前事件导出为 Markdown 笔记", "export_markdown_note"},
                {"每次推送改成 8 条，调整条数", "manage_subscription"}
        };
        int toolOk = 0;
        for (int i = 0; i < toolCases.length; i++) {
            AgentService.ToolDecision d = AgentService.chooseToolByRule(toolCases[i][0], null);
            boolean pass = d.toolName().equals(toolCases[i][1]);
            if (pass) toolOk++;
            details.add(Json.mapOf("category", "TOOL", "name", toolCases[i][0], "pass", pass, "expected", toolCases[i][1], "actual", d.toolName()));
        }

        // 5 citation faithfulness cases
        int citeOk = 0;
        Object[][] citeCases = {
                {"结论一[1]，补充说明[2]。", Set.of(1, 2), 0},
                {"编造的引用[1]混入了幻觉[99]。", Set.of(1, 2), 1},
                {"引用[2]正确，越界引用[88]和[77]应剔除。", Set.of(1, 2), 2},
                {"完全没有引用标号。", Set.of(1, 2), 0},
                {"最大边界[999]不在信源集合内。", Set.of(1), 1}
        };
        for (int i = 0; i < citeCases.length; i++) {
            @SuppressWarnings("unchecked")
            Set<Integer> allowed = (Set<Integer>) citeCases[i][1];
            int expectedRemoved = (int) citeCases[i][2];
            AgentService.CitationCheck check = AgentService.validateCitations((String) citeCases[i][0], allowed);
            boolean pass = check.removedCount() == expectedRemoved && check.usedRefs().stream().allMatch(allowed::contains);
            if (pass) citeOk++;
            details.add(Json.mapOf("category", "CITATION", "name", "引用校验样本 #" + (i + 1), "pass", pass,
                    "expectedRemoved", expectedRemoved, "actualRemoved", check.removedCount()));
        }

        Map<String, Object> run = new LinkedHashMap<>();
        run.put("runId", UUID.randomUUID().toString().substring(0, 8));
        run.put("createdAt", TextUtils.iso(System.currentTimeMillis()));
        run.put("totalCases", details.size());
        run.put("passedCases", dedupOk + toolOk + citeOk);
        run.put("dedupAccuracy", Math.round(dedupOk * 1000.0 / dedupCases.length) / 10.0);
        run.put("toolHitRate", Math.round(toolOk * 1000.0 / toolCases.length) / 10.0);
        run.put("citationFaithfulness", Math.round(citeOk * 1000.0 / citeCases.length) / 10.0);
        run.put("details", details);

        List<Map<String, Object>> hist = new ArrayList<>(history());
        Map<String, Object> compact = new LinkedHashMap<>(run);
        compact.remove("details");
        hist.add(compact);
        if (hist.size() > 30) hist = hist.subList(hist.size() - 30, hist.size());
        configService.putRaw("eval.history", Json.write(hist), "Offline evaluation history (25 cases)");
        return run;
    }
}
