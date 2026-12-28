package com.pulseweaver.service;

import com.pulseweaver.common.DbUtil;
import com.pulseweaver.common.Json;
import com.pulseweaver.common.TextUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
public class PreferenceService {
    private final JdbcTemplate jdbc;
    private final SettingsService settings;

    public PreferenceService(JdbcTemplate jdbc, SettingsService settings) {
        this.jdbc = jdbc;
        this.settings = settings;
    }

    public List<Map<String, Object>> list(String dimension) {
        if (dimension != null && !dimension.isBlank()) {
            return DbUtil.camelRows(jdbc.queryForList("SELECT * FROM user_preferences WHERE dimension=? ORDER BY updated_at DESC", dimension.toUpperCase()));
        }
        return DbUtil.camelRows(jdbc.queryForList("SELECT * FROM user_preferences ORDER BY is_blocked DESC, weight DESC, updated_at DESC"));
    }

    public Map<String, Object> upsert(String userId, String dimension, String targetKey, double weight, boolean isBlocked, boolean learned) {
        String uid = (userId == null || userId.isBlank()) ? "default" : userId;
        String dim = dimension.toUpperCase();
        long now = TextUtils.now();
        List<Long> ids = jdbc.queryForList("SELECT id FROM user_preferences WHERE user_id=? AND dimension=? AND target_key=?",
                Long.class, uid, dim, targetKey);
        if (ids.isEmpty()) {
            jdbc.update("INSERT INTO user_preferences(user_id,dimension,target_key,weight,is_blocked,learned,updated_at) VALUES(?,?,?,?,?,?,?)",
                    uid, dim, targetKey, weight, isBlocked ? 1 : 0, learned ? 1 : 0, now);
        } else {
            jdbc.update("UPDATE user_preferences SET weight=?, is_blocked=?, learned=?, updated_at=? WHERE id=?",
                    weight, isBlocked ? 1 : 0, learned ? 1 : 0, now, ids.get(0));
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM user_preferences WHERE user_id=? AND dimension=? AND target_key=?", uid, dim, targetKey);
        return DbUtil.camelRow(rows.get(0));
    }

    public void delete(long id) {
        jdbc.update("DELETE FROM user_preferences WHERE id=?", id);
    }

    public Map<String, Object> resetLearned() {
        int deleted = jdbc.update("DELETE FROM user_preferences WHERE learned=1");
        return Map.of("deleted", deleted);
    }

    public boolean isKeywordBlocked(String text) {
        List<String> blocked = jdbc.queryForList("SELECT target_key FROM user_preferences WHERE is_blocked=1 AND dimension='KEYWORD'", String.class);
        String lower = text == null ? "" : text.toLowerCase();
        for (String k : blocked) if (k != null && lower.contains(k.toLowerCase())) return true;
        return false;
    }

    /** 0-10 user preference score combining explicit/implicit TAG, SOURCE and KEYWORD weights. */
    public double preferenceScore(String category, String title, String sourceName) {
        double score = 5.0;
        List<Map<String, Object>> prefs = jdbc.queryForList("SELECT * FROM user_preferences WHERE is_blocked=0");
        String hay = ((title == null ? "" : title) + " " + (category == null ? "" : category) + " " + (sourceName == null ? "" : sourceName)).toLowerCase();
        for (Map<String, Object> p : prefs) {
            String key = Json.str(p.get("target_key"), "").toLowerCase();
            if (key.isEmpty()) continue;
            String dim = Json.str(p.get("dimension"), "TAG");
            boolean hit = dim.equals("TAG") ? (key.equals(category == null ? "" : category.toLowerCase()) || hay.contains(key)) : hay.contains(key);
            if (hit) score += Json.dbl(p.get("weight"), 0);
        }
        return Math.max(0, Math.min(10, score));
    }
}
