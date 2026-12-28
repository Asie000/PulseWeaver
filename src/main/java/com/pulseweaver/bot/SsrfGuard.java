package com.pulseweaver.bot;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import java.io.InputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

public final class SsrfGuard {
    private SsrfGuard() {}

    /** Strict check for untrusted URLs (e.g. Agent page fetch tool): blocks all private, loopback and metadata ranges. */
    public static void assertSafeUrl(String rawUrl) {
        assertSafeUrl(rawUrl, false);
    }

    /**
     * Validates http/https URL against SSRF.
     * Cloud metadata (169.254.0.0/16, fe80::/10, fd00:ec2::/48), link-local, CGNAT (100.64/10, covers Aliyun metadata),
     * unspecified (0.0.0.0 / ::) and multicast addresses are ALWAYS blocked.
     * When allowPrivate=true, loopback and RFC1918/ULA private addresses are allowed so local RSSHub / Ollama / intranet feeds work.
     */
    public static void assertSafeUrl(String rawUrl, boolean allowPrivate) {
        URI uri = assertStaticSafeUrl(rawUrl, allowPrivate);
        String host = uri.getHost();
        try {
            for (InetAddress addr : InetAddress.getAllByName(host)) {
                checkAddress(addr, allowPrivate);
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("无法解析目标主机 DNS: " + host);
        }
    }

    /**
     * Syntax + literal-IP + hostname policy check WITHOUT DNS resolution (safe for saving configs/domains
     * whose DNS may be temporarily unavailable). Literal IP addresses (including metadata IPs) are still checked.
     */
    public static URI assertStaticSafeUrl(String rawUrl, boolean allowPrivate) {
        if (rawUrl == null || rawUrl.isBlank()) throw new IllegalArgumentException("URL 不能为空");
        URI uri;
        try { uri = URI.create(rawUrl.trim()); } catch (Exception e) { throw new IllegalArgumentException("URL 格式非法"); }
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("仅允许 http/https 协议");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) throw new IllegalArgumentException("URL 缺少主机名");
        String h = host.toLowerCase();
        if (h.equals("metadata.google.internal") || h.equals("metadata") || h.equals("instance-data")) {
            throw new IllegalArgumentException("禁止访问云元数据域名，已拦截 SSRF");
        }
        if (!allowPrivate && (h.equals("localhost") || h.endsWith(".localhost") || h.endsWith(".local")
                || h.endsWith(".internal") || h.endsWith(".lan"))) {
            throw new IllegalArgumentException("禁止访问本机或内网域名");
        }
        boolean literalIp = h.contains(":") || h.matches("^[0-9.]+$");
        if (literalIp) {
            try {
                for (InetAddress addr : InetAddress.getAllByName(h)) checkAddress(addr, allowPrivate);
            } catch (IllegalArgumentException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalArgumentException("IP 地址格式非法: " + host);
            }
        }
        return uri;
    }

    private static void checkAddress(InetAddress addr, boolean allowPrivate) {
        byte[] b = addr.getAddress();
        if (addr.isAnyLocalAddress() || addr.isLinkLocalAddress() || addr.isMulticastAddress()) {
            throw new IllegalArgumentException("目标 IP 属于未指定/链路本地(含云元数据)/组播网段，已拦截 SSRF: " + addr.getHostAddress());
        }
        if (b.length == 4) {
            int b0 = b[0] & 0xff, b1 = b[1] & 0xff, b2 = b[2] & 0xff;
            if ((b0 == 100 && b1 >= 64 && b1 <= 127) || (b0 == 192 && b1 == 0 && b2 == 0)) {
                throw new IllegalArgumentException("目标 IP 属于保留/CGNAT 地址段，已拦截 SSRF: " + addr.getHostAddress());
            }
            if (!allowPrivate && (b0 == 127 || b0 == 10 || (b0 == 172 && b1 >= 16 && b1 <= 31)
                    || (b0 == 192 && b1 == 168) || (b0 == 169 && b1 == 254) || (b0 == 192 && b1 == 0))) {
                throw new IllegalArgumentException("目标 IP 属于内网/回环网段，已拦截 SSRF: " + addr.getHostAddress());
            }
        } else if (b.length == 16) {
            if ((b[0] & 0xff) == 0xfd && b[1] == 0 && b[2] == 0 && (b[3] & 0xff) == 0xec && (b[4] & 0xff) == 2) {
                throw new IllegalArgumentException("目标 IPv6 属于云元数据段，已拦截 SSRF");
            }
            if (!allowPrivate && ((b[0] & 0xfe) == 0xfc || addr.isLoopbackAddress())) {
                throw new IllegalArgumentException("目标 IPv6 属于私有/回环地址段，已拦截 SSRF");
            }
        }
    }

    public static Map<String, String> fetchCleanPage(String rawUrl) throws Exception {
        String current = rawUrl.trim();
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6)).followRedirects(HttpClient.Redirect.NEVER).build();
        for (int redirect = 0; redirect <= 3; redirect++) {
            assertSafeUrl(current);
            HttpRequest req = HttpRequest.newBuilder(URI.create(current))
                    .timeout(Duration.ofSeconds(10))
                    .header("User-Agent", "PulseWeaverReader/1.0")
                    .header("Accept", "text/html,text/plain,application/xhtml+xml")
                    .GET().build();
            HttpResponse<InputStream> resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
            int code = resp.statusCode();
            if (code >= 300 && code < 400 && resp.headers().firstValue("Location").isPresent()) {
                String next = URI.create(current).resolve(resp.headers().firstValue("Location").get()).toString();
                current = next;
                continue;
            }
            if (code < 200 || code >= 300) throw new IllegalArgumentException("外部链接返回 HTTP " + code);
            String contentType = resp.headers().firstValue("Content-Type").orElse("text/html").toLowerCase();
            if (contentType.contains("application/pdf") || contentType.contains("application/zip") || contentType.contains("octet-stream")) {
                throw new IllegalArgumentException("不支持直接抓取二进制文件类型: " + contentType);
            }
            byte[] bytes = resp.body().readNBytes(2 * 1024 * 1024);
            String html = new String(bytes, StandardCharsets.UTF_8);
            Document doc = Jsoup.parse(html);
            doc.select("script, style, noscript, nav, footer, header").remove();
            String title = doc.title().isBlank() ? current : doc.title();
            String text = doc.body() != null ? doc.body().text() : doc.text();
            text = text.replaceAll("\\s+", " ").trim();
            if (text.length() > 12000) text = text.substring(0, 12000) + "…(已截断)";
            return Map.of("url", current, "title", title, "text", text);
        }
        throw new IllegalArgumentException("重定向次数超过上限(3)");
    }
}
