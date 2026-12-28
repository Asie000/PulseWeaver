package com.pulseweaver.common;

import com.pulseweaver.config.PulseProperties;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Map;

@Component
public class JwtService {
    private final byte[] secret;
    private final long ttlMs = 12 * 3600 * 1000L;

    public JwtService(PulseProperties props) {
        this.secret = props.getJwtSecret().getBytes(StandardCharsets.UTF_8);
    }

    public String issue(String subject) {
        long now = System.currentTimeMillis() / 1000;
        String header = b64(Json.write(Map.of("alg", "HS256", "typ", "JWT")).getBytes(StandardCharsets.UTF_8));
        String payload = b64(Json.write(Map.of("sub", subject, "iat", now, "exp", now + ttlMs / 1000)).getBytes(StandardCharsets.UTF_8));
        String body = header + "." + payload;
        return body + "." + b64(sign(body));
    }

    public String verify(String token) {
        if (token == null || token.isBlank()) return null;
        try {
            String[] parts = token.split("\\.");
            if (parts.length != 3) return null;
            Map<String, Object> header = Json.map(new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8));
            if (!"HS256".equals(header.get("alg"))) return null;
            byte[] expected = sign(parts[0] + "." + parts[1]);
            byte[] actual = Base64.getUrlDecoder().decode(parts[2]);
            if (!MessageDigest.isEqual(expected, actual)) return null;
            Map<String, Object> claims = Json.map(new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
            long exp = ((Number) claims.getOrDefault("exp", 0)).longValue() * 1000L;
            if (exp < System.currentTimeMillis()) return null;
            return Json.str(claims.get("sub"));
        } catch (Exception e) {
            return null;
        }
    }

    private byte[] sign(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
