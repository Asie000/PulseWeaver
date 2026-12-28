package com.pulseweaver.common;

import org.jsoup.Jsoup;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

public final class TextUtils {
    private static final Set<String> TRACKING = Set.of(
            "spm", "ref", "from", "source", "fbclid", "gclid", "dclid", "msclkid", "scm", "cmpid", "campaign");
    public static final DateTimeFormatter ISO_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'");

    private TextUtils() {}

    public static long now() { return System.currentTimeMillis(); }

    public static String iso(Long epochMs) {
        if (epochMs == null) return null;
        return DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(epochMs));
    }

    public static Long parseEpoch(Object value) {
        if (value == null) return null;
        if (value instanceof Number n) return n.longValue();
        String s = value.toString().trim();
        if (s.isEmpty()) return null;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ignored) {
            try { return Instant.parse(s).toEpochMilli(); } catch (Exception ignored2) { return null; }
        }
    }

    public static String normalizeUrl(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        try {
            URI uri = new URI(trimmed);
            String scheme = uri.getScheme() == null ? "https" : uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            String path = uri.getPath() == null ? "" : uri.getPath();
            if (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
            TreeMap<String, String> cleanParams = new TreeMap<>();
            String q = uri.getRawQuery();
            if (q != null) {
                for (String pair : q.split("&")) {
                    if (pair.isBlank()) continue;
                    String[] kv = pair.split("=", 2);
                    String k = urlDecode(kv[0]);
                    String kl = k.toLowerCase(Locale.ROOT);
                    if (kl.startsWith("utm_") || TRACKING.contains(kl)) continue;
                    String v = kv.length > 1 ? urlDecode(kv[1]) : "";
                    cleanParams.put(k, v);
                }
            }
            StringBuilder sb = new StringBuilder();
            sb.append(scheme).append("://").append(host);
            if (uri.getPort() > 0 && !((scheme.equals("http") && uri.getPort() == 80) || (scheme.equals("https") && uri.getPort() == 443))) {
                sb.append(':').append(uri.getPort());
            }
            sb.append(path);
            if (!cleanParams.isEmpty()) {
                sb.append('?');
                boolean first = true;
                for (Map.Entry<String, String> e : cleanParams.entrySet()) {
                    if (!first) sb.append('&');
                    first = false;
                    sb.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
                            .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
                }
            }
            return sb.toString();
        } catch (Exception e) {
            return trimmed.split("#", 2)[0];
        }
    }

    private static String urlDecode(String s) {
        try { return URLDecoder.decode(s, StandardCharsets.UTF_8); } catch (Exception e) { return s; }
    }

    public static String sha256Hex(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String cleanHtml(String html) {
        if (html == null) return "";
        return Jsoup.parse(html).text().replaceAll("\\s+", " ").trim();
    }

    public static List<String> tokens(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        String lower = text.toLowerCase(Locale.ROOT);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[a-z0-9]{2,}|[\\u4e00-\\u9fff]+").matcher(lower);
        while (m.find()) {
            String tok = m.group();
            if (tok.charAt(0) >= 0x4e00 && tok.charAt(0) <= 0x9fff) {
                if (tok.length() == 1) out.add(tok);
                for (int i = 0; i < tok.length() - 1; i++) out.add(tok.substring(i, i + 2));
            } else {
                out.add(tok);
            }
        }
        return out;
    }

    public static String simhash(String title, String content) {
        String input = (title == null ? "" : title + " ") + (content == null ? "" : content.substring(0, Math.min(500, content.length())));
        Map<String, Integer> freq = new LinkedHashMap<>();
        for (String t : tokens(input)) freq.merge(t, 1, Integer::sum);
        int[] weights = new int[64];
        for (Map.Entry<String, Integer> e : freq.entrySet()) {
            long h = hash64(e.getKey());
            int w = Math.min(5, e.getValue());
            for (int i = 0; i < 64; i++) {
                weights[i] += ((h >>> i) & 1L) != 0 ? w : -w;
            }
        }
        long result = 0L;
        for (int i = 0; i < 64; i++) if (weights[i] > 0) result |= (1L << i);
        return String.format("%016x", result);
    }

    public static long hash64(String s) {
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8));
            long v = 0;
            for (int i = 0; i < 8; i++) v = (v << 8) | (d[i] & 0xffL);
            return v;
        } catch (Exception e) {
            return s.hashCode();
        }
    }

    public static int hamming(String hex1, String hex2) {
        if (hex1 == null || hex2 == null) return 64;
        try {
            long a = Long.parseUnsignedLong(hex1, 16);
            long b = Long.parseUnsignedLong(hex2, 16);
            return Long.bitCount(a ^ b);
        } catch (Exception e) {
            return 64;
        }
    }

    /** Deterministic local feature-hashing embedding (256-dim L2-normalized), used when no external embedding model is set. */
    public static double[] localEmbed(String text, int dim) {
        double[] vec = new double[dim];
        for (String t : tokens(text)) {
            long h = hash64(t);
            int idx = (int) Long.remainderUnsigned(h, dim);
            double sign = ((h >>> 62) & 1L) == 0 ? 1.0 : -1.0;
            vec[idx] += sign;
        }
        double norm = 0;
        for (double v : vec) norm += v * v;
        norm = Math.sqrt(norm);
        if (norm > 1e-9) for (int i = 0; i < dim; i++) vec[i] /= norm;
        return vec;
    }

    public static double cosine(double[] a, double[] b) {
        if (a == null || b == null || a.length != b.length || a.length == 0) return 0;
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        return (na == 0 || nb == 0) ? 0 : dot / (Math.sqrt(na) * Math.sqrt(nb));
    }

    public static String vectorToJson(double[] v) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < v.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(Math.round(v[i] * 1_000_000.0) / 1_000_000.0);
        }
        return sb.append(']').toString();
    }

    public static double[] jsonToVector(String json) {
        List<Object> list = Json.list(json);
        if (list.isEmpty()) return new double[0];
        double[] v = new double[list.size()];
        for (int i = 0; i < list.size(); i++) v[i] = Json.dbl(list.get(i), 0);
        return v;
    }

    public static double[] meanVector(List<double[]> vectors, int dim) {
        double[] out = new double[dim];
        if (vectors.isEmpty()) return out;
        for (double[] v : vectors) if (v != null && v.length == dim) for (int i = 0; i < dim; i++) out[i] += v[i] / vectors.size();
        double norm = 0;
        for (double d : out) norm += d * d;
        norm = Math.sqrt(norm);
        if (norm > 1e-9) for (int i = 0; i < dim; i++) out[i] /= norm;
        return out;
    }

    public static String excerpt(String text, int maxChars) {
        if (text == null) return "";
        String clean = text.replaceAll("\\s+", " ").trim();
        return clean.length() <= maxChars ? clean : clean.substring(0, maxChars) + "…";
    }

    public static Set<String> keywordSet(String text) {
        Set<String> set = new HashSet<>();
        for (String t : tokens(text)) if (t.length() >= 2) set.add(t);
        return set;
    }

    public static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0;
        long inter = a.stream().filter(b::contains).count();
        return (double) inter / (a.size() + b.size() - inter);
    }

    public static String localTimeLabel(long epochMs, ZoneId zone) {
        return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(zone).format(Instant.ofEpochMilli(epochMs));
    }
}
