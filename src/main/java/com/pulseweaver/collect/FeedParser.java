package com.pulseweaver.collect;

import com.pulseweaver.common.Json;
import com.pulseweaver.common.TextUtils;
import com.rometools.rome.feed.synd.SyndContent;
import com.rometools.rome.feed.synd.SyndEntry;
import com.rometools.rome.feed.synd.SyndFeed;
import com.rometools.rome.io.SyndFeedInput;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;

@Component
public class FeedParser {

    public List<ParsedEntry> parse(String type, String body, String defaultCategory) {
        if (body == null || body.isBlank()) return List.of();
        String trimmed = body.stripLeading();
        if (type != null && (type.equalsIgnoreCase("JSON_API") || type.equalsIgnoreCase("JSON")) || trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return parseJson(body, defaultCategory);
        }
        return parseRss(body, defaultCategory);
    }

    private List<ParsedEntry> parseRss(String xml, String defaultCategory) {
        List<ParsedEntry> list = new ArrayList<>();
        try {
            SyndFeedInput input = new SyndFeedInput();
            javax.xml.parsers.DocumentBuilderFactory dbf = javax.xml.parsers.DocumentBuilderFactory.newInstance();
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            dbf.setNamespaceAware(true);
            dbf.setXIncludeAware(false);
            dbf.setExpandEntityReferences(false);
            org.w3c.dom.Document doc = dbf.newDocumentBuilder().parse(new org.xml.sax.InputSource(new java.io.StringReader(xml)));
            SyndFeed feed = input.build(doc);
            if (feed.getEntries() == null) return list;
            for (SyndEntry e : feed.getEntries()) {
                String link = e.getLink();
                if ((link == null || link.isBlank()) && e.getUri() != null) link = e.getUri();
                if (link == null || link.isBlank()) continue;
                String content = null;
                if (e.getContents() != null) {
                    StringBuilder sb = new StringBuilder();
                    for (SyndContent c : e.getContents()) if (c.getValue() != null) sb.append(c.getValue()).append(' ');
                    content = sb.toString();
                }
                if (content == null || content.isBlank()) {
                    if (e.getDescription() != null) content = e.getDescription().getValue();
                }
                Long published = null;
                Date d = e.getPublishedDate() != null ? e.getPublishedDate() : e.getUpdatedDate();
                if (d != null) published = d.getTime();
                String category = defaultCategory;
                if ((category == null || category.isBlank()) && e.getCategories() != null && !e.getCategories().isEmpty()) {
                    category = e.getCategories().get(0).getName();
                }
                list.add(new ParsedEntry(link, e.getTitle() == null ? "未命名" : e.getTitle().trim(),
                        TextUtils.cleanHtml(content), e.getAuthor(), published, category));
            }
        } catch (Exception e) {
            throw new IllegalArgumentException("RSS/Atom 解析失败: " + e.getMessage(), e);
        }
        return list;
    }

    private List<ParsedEntry> parseJson(String body, String defaultCategory) {
        List<ParsedEntry> out = new ArrayList<>();
        Object parsed;
        try {
            if (body.trim().startsWith("[")) {
                parsed = Json.list(body);
            } else {
                Map<String, Object> root = Json.map(body);
                Object items = root.get("items");
                if (items == null) items = root.get("data");
                if (items == null) items = root.get("list");
                if (items == null && root.get("entries") != null) items = root.get("entries");
                parsed = items != null ? items : List.of(root);
            }
        } catch (Exception e) {
            throw new IllegalArgumentException("JSON 数据源解析失败: " + e.getMessage(), e);
        }
        for (Object o : Json.safeList(parsed)) {
            Map<String, Object> m = Json.safeMap(o);
            String link = Json.str(m.get("url"), Json.str(m.get("link"), Json.str(m.get("id"), "")));
            if (link == null || link.isBlank()) continue;
            Object rawContentObj = m.get("content_html") != null ? m.get("content_html")
                    : (m.get("content") != null ? m.get("content")
                    : (m.get("summary") != null ? m.get("summary") : m.get("description")));
            String rawContent = rawContentObj instanceof String s ? s : (rawContentObj == null ? "" : Json.write(rawContentObj));
            Object dateObj = m.get("date_published") != null ? m.get("date_published") : (m.get("pubDate") != null ? m.get("pubDate") : m.get("published_at"));
            Long pub = parseDate(dateObj);
            String cat = Json.str(m.get("category"), defaultCategory);
            out.add(new ParsedEntry(link, Json.str(m.get("title"), "未命名"), TextUtils.cleanHtml(rawContent), Json.str(m.get("author"), ""), pub, cat));
        }
        return out;
    }

    private Long parseDate(Object obj) {
        if (obj == null) return null;
        if (obj instanceof Number n) return n.longValue() < 10_000_000_000L ? n.longValue() * 1000L : n.longValue();
        String s = obj.toString().trim();
        if (s.isEmpty()) return null;
        try { long v = Long.parseLong(s); return v < 10_000_000_000L ? v * 1000L : v; } catch (Exception ignored) {}
        try { return Instant.parse(s).toEpochMilli(); } catch (Exception ignored) {}
        try { return ZonedDateTime.parse(s).toInstant().toEpochMilli(); } catch (Exception ignored) {}
        try { return Date.from(Instant.parse(s)).getTime(); } catch (Exception ignored) { return null; }
    }
}
