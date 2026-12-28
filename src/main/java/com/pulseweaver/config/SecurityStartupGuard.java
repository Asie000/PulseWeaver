package com.pulseweaver.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Warns (or fails fast when pulse.strict-security=true) about weak default passwords and hardcoded dev keys.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SecurityStartupGuard implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(SecurityStartupGuard.class);
    static final String DEV_JWT = "pulseweaver-dev-jwt-secret-key-at-least-32-bytes-long";
    static final String DEV_MASTER = "pulseweaver-dev-master-key-change-in-production";

    private final PulseProperties props;

    public SecurityStartupGuard(PulseProperties props) {
        this.props = props;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<String> issues = new ArrayList<>();
        String jwt = props.getJwtSecret() == null ? "" : props.getJwtSecret();
        if (jwt.equals(DEV_JWT) || jwt.getBytes(StandardCharsets.UTF_8).length < 32) {
            issues.add("JWT 密钥仍为开发默认值或长度不足 32 字节，请通过 PULSE_JWT_SECRET 设置随机强密钥");
        }
        String master = props.getMasterKey() == null ? "" : props.getMasterKey();
        if (master.equals(DEV_MASTER) || master.length() < 16) {
            issues.add("AES master-key 仍为开发默认值或过短，请通过 PULSE_MASTER_KEY 设置随机强密钥（注意：更换后旧加密配置需重新录入）");
        }
        String pass = props.getAdminPassword() == null ? "" : props.getAdminPassword();
        if (pass.equals("admin123") || pass.length() < 8) {
            issues.add("管理员密码为默认弱口令或过短，请通过 PULSE_ADMIN_PASSWORD 设置强密码");
        }
        if (issues.isEmpty()) return;
        if (props.isStrictSecurity()) {
            throw new IllegalStateException("PULSE_STRICT_SECURITY=true 拒绝启动，存在不安全配置：\n - " + String.join("\n - ", issues));
        }
        for (String issue : issues) {
            log.warn("[安全告警] {}（生产环境请修正，或设置 PULSE_STRICT_SECURITY=true 强制拦截启动）", issue);
        }
    }
}
