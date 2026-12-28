package com.pulseweaver.common;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Json {
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    private Json() {}

    public static String write(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("JSON serialize failed: " + e.getMessage(), e);
        }
    }

    public static <T> T read(String json, Class<T> type) {
        if (json == null || json.isBlank()) return null;
        try {
            return MAPPER.readValue(json, type);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("JSON parse failed: " + e.getMessage(), e);
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> map(String json) {
        if (json == null || json.isBlank()) return new LinkedHashMap<>();
        try {
            Object v = MAPPER.readValue(json, Map.class);
            return v instanceof Map<?, ?> ? (Map<String, Object>) v : new LinkedHashMap<>();
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    @SuppressWarnings("unchecked")
    public static List<Object> list(String json) {
        if (json == null || json.isBlank()) return new ArrayList<>();
        try {
            Object v = MAPPER.readValue(json, List.class);
            return v instanceof List<?> ? (List<Object>) v : new ArrayList<>();
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    public static List<Long> longList(String json) {
        List<Long> result = new ArrayList<>();
        for (Object o : list(json)) {
            if (o instanceof Number n) result.add(n.longValue());
            else if (o != null) {
                try { result.add(Long.parseLong(o.toString())); } catch (NumberFormatException ignored) {}
            }
        }
        return result;
    }

    public static List<String> stringList(String json) {
        List<String> result = new ArrayList<>();
        for (Object o : list(json)) if (o != null) result.add(o.toString());
        return result;
    }

    public static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    public static String str(Object o, String defaultValue) {
        return o == null ? defaultValue : String.valueOf(o);
    }

    public static String str(Map<String, Object> map, String key, String defaultValue) {
        Object v = map == null ? null : map.get(key);
        return v == null ? defaultValue : String.valueOf(v);
    }

    public static double dbl(Object o, double def) {
        if (o instanceof Number n) return n.doubleValue();
        if (o != null) {
            try { return Double.parseDouble(o.toString()); } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    public static int integer(Object o, int def) {
        if (o instanceof Number n) return n.intValue();
        if (o != null) {
            try { return Integer.parseInt(o.toString().trim()); } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    public static boolean bool(Object o, boolean def) {
        if (o instanceof Boolean b) return b;
        if (o instanceof Number n) return n.intValue() != 0;
        if (o != null) return Boolean.parseBoolean(o.toString());
        return def;
    }

    public static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }

    public static Map<String, Object> safeMap(Object o) {
        if (o instanceof Map<?, ?> m) {
            Map<String, Object> copy = new LinkedHashMap<>();
            m.forEach((k, v) -> copy.put(String.valueOf(k), v));
            return copy;
        }
        return Collections.emptyMap();
    }

    public static List<Object> safeList(Object o) {
        return o instanceof List<?> l ? new ArrayList<>(l) : new ArrayList<>();
    }
}
