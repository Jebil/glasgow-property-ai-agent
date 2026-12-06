package com.glasgow.propertyagent.security;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Config-driven local administrator session authentication used when Cloudflare Access is disabled.
 * Issues cryptographically random 256-bit HttpOnly session tokens and supports HTTP Basic Auth.
 */
@Service
public class LocalSessionAuthService {

    public static final String COOKIE_NAME = "PA_LOCAL_SESSION";
    public static final Duration SESSION_TTL = Duration.ofHours(24);
    private static final int MAX_ACTIVE_SESSIONS = 128;

    private final boolean enabled;
    private final byte[] expectedUsernameBytes;
    private final byte[] expectedPasswordBytes;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<String, Instant> activeSessions = new ConcurrentHashMap<>();

    @Autowired
    public LocalSessionAuthService(
            @Value("${property-agent.security.local-auth.enabled:true}") boolean enabled,
            @Value("${property-agent.security.local-auth.username:admin}") String username,
            @Value("${property-agent.security.local-auth.password:N011KNWS}") String password) {
        this.enabled = enabled;
        this.expectedUsernameBytes = (username != null ? username : "admin").getBytes(StandardCharsets.UTF_8);
        this.expectedPasswordBytes = (password != null ? password : "").getBytes(StandardCharsets.UTF_8);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public String authenticateCredentials(String username, String password) {
        if (!enabled || username == null || password == null) {
            return null;
        }
        boolean userMatch = MessageDigest.isEqual(
            username.getBytes(StandardCharsets.UTF_8),
            expectedUsernameBytes
        );
        boolean passMatch = MessageDigest.isEqual(
            password.getBytes(StandardCharsets.UTF_8),
            expectedPasswordBytes
        );
        if (!userMatch || !passMatch) {
            return null;
        }

        evictExpiredSessions();
        if (activeSessions.size() >= MAX_ACTIVE_SESSIONS) {
            activeSessions.clear();
        }
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        activeSessions.put(token, Instant.now().plus(SESSION_TTL));
        return token;
    }

    public boolean isValidSessionToken(String token) {
        if (!enabled || token == null || token.isBlank()) {
            return false;
        }
        Instant expiresAt = activeSessions.get(token.trim());
        if (expiresAt == null) {
            return false;
        }
        if (Instant.now().isAfter(expiresAt)) {
            activeSessions.remove(token.trim());
            return false;
        }
        return true;
    }

    public void invalidateSession(String token) {
        if (token != null && !token.isBlank()) {
            activeSessions.remove(token.trim());
        }
    }

    public String extractSessionCookie(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie c : cookies) {
            if (c != null && COOKIE_NAME.equals(c.getName()) && c.getValue() != null && !c.getValue().isBlank()) {
                return c.getValue().trim();
            }
        }
        return null;
    }

    public boolean isValidBasicAuth(HttpServletRequest request) {
        if (!enabled || request == null) {
            return false;
        }
        String auth = request.getHeader("Authorization");
        if (auth == null || !auth.regionMatches(true, 0, "Basic ", 0, 6)) {
            return false;
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(auth.substring(6).trim());
            String pair = new String(decoded, StandardCharsets.UTF_8);
            int colonIdx = pair.indexOf(':');
            if (colonIdx < 0) {
                return false;
            }
            String u = pair.substring(0, colonIdx);
            String p = pair.substring(colonIdx + 1);
            return MessageDigest.isEqual(u.getBytes(StandardCharsets.UTF_8), expectedUsernameBytes)
                && MessageDigest.isEqual(p.getBytes(StandardCharsets.UTF_8), expectedPasswordBytes);
        } catch (Exception e) {
            return false;
        }
    }

    public boolean isAuthenticatedRequest(HttpServletRequest request) {
        if (!enabled) {
            return true;
        }
        String token = extractSessionCookie(request);
        return isValidSessionToken(token) || isValidBasicAuth(request);
    }

    private void evictExpiredSessions() {
        Instant now = Instant.now();
        activeSessions.entrySet().removeIf(entry -> now.isAfter(entry.getValue()));
    }
}
