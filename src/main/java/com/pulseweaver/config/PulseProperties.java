package com.pulseweaver.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConfigurationProperties(prefix = "pulse")
public class PulseProperties {
    private String adminUsername = "admin";
    private String adminPassword = "admin123";
    private String jwtSecret = "pulseweaver-dev-jwt-secret-key-at-least-32-bytes-long";
    private String masterKey = "pulseweaver-dev-master-key-change-in-production";
    private String timezone = "Asia/Shanghai";
    private boolean seedDemo = true;
    private boolean strictSecurity = false;
    private boolean ssrfAllowPrivate = true;
    private java.util.List<String> trustedProxies = new java.util.ArrayList<>();
    private java.util.List<String> corsAllowedOrigins = new java.util.ArrayList<>(java.util.List.of(
            "http://localhost:5175", "http://localhost:8088", "http://127.0.0.1:5175", "http://127.0.0.1:8088"));
    private Collect collect = new Collect();
    private Cluster cluster = new Cluster();

    public static class Collect {
        private boolean enabled = true;
        private long intervalMs = 600000;
        private long initialDelayMs = 30000;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public long getIntervalMs() { return intervalMs; }
        public void setIntervalMs(long intervalMs) { this.intervalMs = intervalMs; }
        public long getInitialDelayMs() { return initialDelayMs; }
        public void setInitialDelayMs(long initialDelayMs) { this.initialDelayMs = initialDelayMs; }
    }

    public static class Cluster {
        private int windowHours = 72;
        private double threshold = 0.82;
        public int getWindowHours() { return windowHours; }
        public void setWindowHours(int windowHours) { this.windowHours = windowHours; }
        public double getThreshold() { return threshold; }
        public void setThreshold(double threshold) { this.threshold = threshold; }
    }

    public String getAdminUsername() { return adminUsername; }
    public void setAdminUsername(String adminUsername) { this.adminUsername = adminUsername; }
    public String getAdminPassword() { return adminPassword; }
    public void setAdminPassword(String adminPassword) { this.adminPassword = adminPassword; }
    public String getJwtSecret() { return jwtSecret; }
    public void setJwtSecret(String jwtSecret) { this.jwtSecret = jwtSecret; }
    public String getMasterKey() { return masterKey; }
    public void setMasterKey(String masterKey) { this.masterKey = masterKey; }
    public String getTimezone() { return timezone; }
    public void setTimezone(String timezone) { this.timezone = timezone; }
    public boolean isSeedDemo() { return seedDemo; }
    public void setSeedDemo(boolean seedDemo) { this.seedDemo = seedDemo; }
    public boolean isStrictSecurity() { return strictSecurity; }
    public void setStrictSecurity(boolean strictSecurity) { this.strictSecurity = strictSecurity; }
    public boolean isSsrfAllowPrivate() { return ssrfAllowPrivate; }
    public void setSsrfAllowPrivate(boolean ssrfAllowPrivate) { this.ssrfAllowPrivate = ssrfAllowPrivate; }
    public java.util.List<String> getTrustedProxies() { return trustedProxies; }
    public void setTrustedProxies(java.util.List<String> trustedProxies) { this.trustedProxies = trustedProxies; }
    public java.util.List<String> getCorsAllowedOrigins() { return corsAllowedOrigins; }
    public void setCorsAllowedOrigins(java.util.List<String> corsAllowedOrigins) { this.corsAllowedOrigins = corsAllowedOrigins; }
    public Collect getCollect() { return collect; }
    public void setCollect(Collect collect) { this.collect = collect; }
    public Cluster getCluster() { return cluster; }
    public void setCluster(Cluster cluster) { this.cluster = cluster; }
}
