package com.pulseweaver.web;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.pulseweaver.common.ApiException;
import com.pulseweaver.common.ApiResponse;
import com.pulseweaver.common.Json;
import com.pulseweaver.common.JwtService;
import com.pulseweaver.config.PulseProperties;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@RestController
@RequestMapping("/api/v1")
public class AuthController {
    private final PulseProperties props;
    private final JwtService jwt;
    private final Cache<String, AtomicInteger> loginFailures = Caffeine.newBuilder()
            .expireAfterWrite(5, TimeUnit.MINUTES).maximumSize(20_000).build();

    public AuthController(PulseProperties props, JwtService jwt) {
        this.props = props;
        this.jwt = jwt;
    }

    @PostMapping("/auth/login")
    public ApiResponse<Map<String, Object>> login(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        String username = Json.str(body.get("username"), "").trim();
        String ip = clientIp(request);
        String limitKey = ip + "|" + username;
        AtomicInteger attempts = loginFailures.getIfPresent(limitKey);
        if (attempts != null && attempts.get() >= 8) {
            throw new ApiException(429, "登录失败次数过多，请 5 分钟后再试");
        }

        String password = Json.str(body.get("password"), "");
        boolean userOk = MessageDigest.isEqual(username.getBytes(StandardCharsets.UTF_8), props.getAdminUsername().getBytes(StandardCharsets.UTF_8));
        boolean passOk = MessageDigest.isEqual(password.getBytes(StandardCharsets.UTF_8), props.getAdminPassword().getBytes(StandardCharsets.UTF_8));
        if (!userOk || !passOk) {
            loginFailures.get(limitKey, k -> new AtomicInteger(0)).incrementAndGet();
            throw ApiException.unauthorized("用户名或密码错误");
        }
        loginFailures.invalidate(limitKey);
        return ApiResponse.ok(Map.of("token", jwt.issue(username), "username", username, "tokenType", "Bearer", "expiresIn", 43200));
    }

    /**
     * Only trust X-Forwarded-For / X-Real-IP when the direct peer is in pulse.trusted-proxies.
     * Walks XFF right-to-left to skip trusted proxy hops so forged left-most entries cannot spoof rate-limit keys.
     */
    String clientIp(HttpServletRequest request) {
        String remote = request.getRemoteAddr() == null ? "unknown" : request.getRemoteAddr();
        if (!isTrustedProxy(remote)) return remote;
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            String[] hops = forwarded.split(",");
            for (int i = hops.length - 1; i >= 0; i--) {
                String hop = hops[i].trim();
                if (!hop.isEmpty() && !isTrustedProxy(hop)) return hop;
            }
        }
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) return realIp.trim();
        return remote;
    }

    private boolean isTrustedProxy(String ip) {
        if (ip == null || ip.isBlank() || props.getTrustedProxies() == null) return false;
        for (String entry : props.getTrustedProxies()) {
            if (entry == null || entry.isBlank()) continue;
            String rule = entry.trim();
            if (!rule.contains("/")) {
                if (rule.equals(ip)) return true;
            } else if (cidrMatches(ip, rule)) {
                return true;
            }
        }
        return false;
    }

    private static boolean cidrMatches(String ip, String cidr) {
        try {
            String[] parts = cidr.split("/", 2);
            byte[] addr = java.net.InetAddress.getByName(ip).getAddress();
            byte[] net = java.net.InetAddress.getByName(parts[0]).getAddress();
            if (addr.length != net.length) return false;
            int prefix = Integer.parseInt(parts[1]);
            if (prefix < 0 || prefix > addr.length * 8) return false;
            int fullBytes = prefix / 8;
            int remBits = prefix % 8;
            for (int i = 0; i < fullBytes; i++) if (addr[i] != net[i]) return false;
            if (remBits == 0) return true;
            int mask = 0xff << (8 - remBits);
            return ((addr[fullBytes] & 0xff) & mask) == ((net[fullBytes] & 0xff) & mask);
        } catch (Exception e) {
            return false;
        }
    }

    @GetMapping("/auth/me")
    public ApiResponse<Map<String, Object>> me(HttpServletRequest req) {
        return ApiResponse.ok(Map.of("username", String.valueOf(req.getAttribute("authUser"))));
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("status", "UP", "service", "PulseWeaver", "version", "1.0.0");
    }
}
