package com.pulseweaver;

import com.pulseweaver.bot.SsrfGuard;
import com.pulseweaver.common.JwtService;
import com.pulseweaver.config.PulseProperties;
import com.pulseweaver.config.SecurityStartupGuard;
import com.pulseweaver.service.ConfigService;
import com.pulseweaver.service.PushService;
import com.pulseweaver.service.SettingsService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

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
class AuditRegressionTests {
    private static final Path DB_DIR;
    static {
        try { DB_DIR = Files.createTempDirectory("pulseweaver-audit-it-"); }
        catch (Exception e) { throw new RuntimeException(e); }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + DB_DIR.resolve("test.db").toString().replace("\\", "/"));
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ConfigService configService;
    @Autowired PushService pushService;
    @Autowired SettingsService settingsService;
    @Autowired JwtService jwtService;

    private String login() throws Exception {
        MvcResult res = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"test-admin-pass\"}"))
                .andExpect(status().isOk()).andReturn();
        String body = res.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        return com.jayway.jsonpath.JsonPath.read(body, "$.data.token");
    }

    @Test
    void urlQueryTokenIsRejected() throws Exception {
        String token = login();
        mvc.perform(get("/api/v1/sources?access_token=" + token)).andExpect(status().isUnauthorized());
    }

    @Test
    void jwtRejectsNonHs256HeaderEvenWithValidHmac() throws Exception {
        PulseProperties p = new PulseProperties();
        String secret = "integration-test-jwt-secret-key-32-bytes-minimum-length";
        String header = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"HS384\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        long exp = System.currentTimeMillis() / 1000 + 3600;
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(("{\"sub\":\"admin\",\"exp\":" + exp + "}").getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal((header + "." + payload).getBytes(StandardCharsets.UTF_8)));
        assertNull(jwtService.verify(header + "." + payload + "." + sig), "Non-HS256 alg header must be rejected");
    }

    @Test
    void forgedXffCannotBypassLoginRateLimitWhenNoTrustedProxy() throws Exception {
        for (int i = 0; i < 8; i++) {
            mvc.perform(post("/api/v1/auth/login")
                            .header("X-Forwarded-For", "10.1.1." + i)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"xff_spoof_user\",\"password\":\"bad\"}"))
                    .andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/api/v1/auth/login")
                        .header("X-Forwarded-For", "10.99.99.99")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"xff_spoof_user\",\"password\":\"bad\"}"))
                .andExpect(status().is(429));
    }

    @Test
    void ssrfAlwaysBlocksMetadataAndHonorsAllowPrivateFlag() {
        assertThrows(IllegalArgumentException.class, () -> SsrfGuard.assertSafeUrl("http://169.254.169.254/latest/meta-data/", true));
        assertThrows(IllegalArgumentException.class, () -> SsrfGuard.assertSafeUrl("http://100.100.100.200/latest/meta-data/", true));
        assertThrows(IllegalArgumentException.class, () -> SsrfGuard.assertSafeUrl("https://metadata.google.internal/computeMetadata/v1", true));
        assertDoesNotThrow(() -> SsrfGuard.assertSafeUrl("http://127.0.0.1:1/unreachable-rss", true));
        assertThrows(IllegalArgumentException.class, () -> SsrfGuard.assertSafeUrl("http://127.0.0.1:1/unreachable-rss", false));
        assertThrows(IllegalArgumentException.class, () -> SsrfGuard.assertSafeUrl("http://[::1]:8080/feed", false));
    }

    @Test
    void dirtyDndNeverThrows() {
        ZonedDateTime now = ZonedDateTime.now(ZoneId.of("Asia/Shanghai"));
        assertFalse(PushService.isInDnd("23-7", now));
        assertFalse(PushService.isInDnd("ab:cd-ef:gh", now));
        assertFalse(PushService.isInDnd("25:00-26:00", now));
        assertFalse(PushService.isInDnd("", now));
    }

    @Test
    void concurrentConfigUpsertAndModelValidation() throws Exception {
        var pool = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<java.util.concurrent.Future<?>> fs = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                final int n = i;
                fs.add(pool.submit(() -> configService.putRaw("test.concurrent.key", "val-" + n, "race test")));
            }
            for (var f : fs) f.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(configService.getRaw("test.concurrent.key", "").startsWith("val-"));
        } finally {
            pool.close();
        }

        assertThrows(RuntimeException.class, () -> settingsService.saveModels(Map.of(
                "main", Map.of("baseUrl", "not-a-url"))));
        assertThrows(RuntimeException.class, () -> settingsService.saveModels(Map.of(
                "main", Map.of("inputPricePerMillion", -5))));
        assertThrows(RuntimeException.class, () -> settingsService.saveModels(Map.of(
                "main", Map.of("baseUrl", "http://169.254.169.254/v1"))));
    }

    @Test
    void sourceUpdateDuplicateReturns400AndDeleteJobCleansDeliveries() throws Exception {
        String token = login();
        String b1 = "{\"name\":\"源A\",\"url\":\"https://audit-it.example.com/a.xml\",\"type\":\"RSS\"}";
        String b2 = "{\"name\":\"源B\",\"url\":\"https://audit-it.example.com/b.xml\",\"type\":\"RSS\"}";
        MvcResult r1 = mvc.perform(post("/api/v1/sources").header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON).content(b1)).andExpect(status().isOk()).andReturn();
        MvcResult r2 = mvc.perform(post("/api/v1/sources").header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON).content(b2)).andExpect(status().isOk()).andReturn();
        long idB = ((Number) com.jayway.jsonpath.JsonPath.read(r2.getResponse().getContentAsString(), "$.data.id")).longValue();
        long idA = ((Number) com.jayway.jsonpath.JsonPath.read(r1.getResponse().getContentAsString(), "$.data.id")).longValue();

        mvc.perform(put("/api/v1/sources/" + idB).header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://audit-it.example.com/a.xml\"}"))
                .andExpect(status().isBadRequest());

        // SSRF metadata URL rejected on create/update
        mvc.perform(post("/api/v1/sources").header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"元数据\",\"url\":\"http://169.254.169.254/latest/meta-data/\"}"))
                .andExpect(status().isBadRequest());

        // Job deletion removes deliveries (no orphans)
        jdbc.update("INSERT INTO events(topic_title,category,importance_score,status,created_at,updated_at) VALUES('临时事件','AI',5,'SUMMARIZED',1,1)");
        Long tmpEv = jdbc.queryForObject("SELECT id FROM events WHERE topic_title='临时事件'", Long.class);
        var job = pushService.createJob(Map.of("name", "待删除任务", "mode", "BREAKING", "channel", "MOCK", "enabled", false));
        long jobId = ((Number) job.get("id")).longValue();
        jdbc.update("INSERT INTO push_deliveries(job_id,window_key,event_id,status) VALUES(?,?,?,'SENT')", jobId, "wk_audit", tmpEv);
        pushService.deleteJob(jobId);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM push_deliveries WHERE job_id=?", Integer.class, jobId));
        jdbc.update("DELETE FROM events WHERE id=?", tmpEv);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/v1/sources/" + idA).header("Authorization", "Bearer " + token)).andExpect(status().isOk());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM raw_articles WHERE source_id=?", Integer.class, idA));
    }

    @Test
    void mcpSessionIdIsStableAcrossRequests() throws Exception {
        String mcpToken = settingsService.getMcpToken();
        MvcResult init = mvc.perform(post("/mcp").header("Authorization", "Bearer " + mcpToken).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}"))
                .andExpect(status().isOk()).andExpect(header().exists("Mcp-Session-Id")).andReturn();
        String sid = init.getResponse().getHeader("Mcp-Session-Id");
        assertNotNull(sid);

        mvc.perform(post("/mcp").header("Authorization", "Bearer " + mcpToken).header("Mcp-Session-Id", sid).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"))
                .andExpect(status().isOk()).andExpect(header().string("Mcp-Session-Id", sid));
    }

    @Test
    void strictSecurityGuardFailsFastOnDefaults() {
        PulseProperties p = new PulseProperties();
        p.setStrictSecurity(true);
        SecurityStartupGuard guard = new SecurityStartupGuard(p);
        assertThrows(IllegalStateException.class, () -> guard.run(null));

        p.setAdminPassword("strong-password-123");
        p.setJwtSecret("a-very-long-random-jwt-secret-at-least-32-chars");
        p.setMasterKey("another-random-master-key-value");
        assertDoesNotThrow(() -> guard.run(null));
    }
}
