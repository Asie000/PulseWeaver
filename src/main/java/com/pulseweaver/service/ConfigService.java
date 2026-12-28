package com.pulseweaver.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.pulseweaver.common.CryptoService;
import com.pulseweaver.common.Json;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
public class ConfigService {
    private final JdbcTemplate jdbc;
    private final CryptoService crypto;
    private final Cache<String, Object> cache = Caffeine.newBuilder().expireAfterWrite(30, TimeUnit.SECONDS).maximumSize(500).build();

    public ConfigService(JdbcTemplate jdbc, CryptoService crypto) {
        this.jdbc = jdbc;
        this.crypto = crypto;
    }

    public String getRaw(String key, String defaultValue) {
        Object cached = cache.getIfPresent("raw:" + key);
        if (cached != null) return cached.toString();
        List<String> values = jdbc.query("SELECT config_value_enc FROM system_configs WHERE config_key=?", (rs, i) -> rs.getString(1), key);
        if (values.isEmpty()) return defaultValue;
        String val = crypto.decrypt(values.get(0));
        cache.put("raw:" + key, val);
        return val;
    }

    public void putRaw(String key, String value, String description) {
        long now = System.currentTimeMillis();
        String enc = crypto.encrypt(value == null ? "" : value);
        // Atomic UPSERT avoids INSERT-after-UPDATE primary key race on concurrent writes of a new key (SQLite 3.24+).
        jdbc.update("INSERT INTO system_configs(config_key, config_value_enc, encrypted, description, updated_at) VALUES(?,?,1,?,?) "
                        + "ON CONFLICT(config_key) DO UPDATE SET config_value_enc=excluded.config_value_enc, encrypted=1, "
                        + "description=COALESCE(excluded.description, system_configs.description), updated_at=excluded.updated_at",
                key, enc, description, now);
        cache.invalidate("raw:" + key);
        cache.invalidate("map:" + key);
    }

    public Map<String, Object> getMap(String key, Map<String, Object> defaults) {
        String raw = getRaw(key, null);
        if (raw == null || raw.isBlank()) return new java.util.LinkedHashMap<>(defaults);
        Map<String, Object> loaded = Json.map(raw);
        Map<String, Object> merged = new java.util.LinkedHashMap<>(defaults);
        merged.putAll(loaded);
        return merged;
    }

    public void putMap(String key, Map<String, Object> value, String description) {
        putRaw(key, Json.write(value), description);
    }
}
