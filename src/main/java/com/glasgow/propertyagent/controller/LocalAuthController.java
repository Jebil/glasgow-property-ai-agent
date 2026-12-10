package com.glasgow.propertyagent.controller;

import com.glasgow.propertyagent.security.CurrentUser;
import com.glasgow.propertyagent.security.LocalSessionAuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Provides local session login/logout and auth-mode discovery when Cloudflare Access is disabled.
 */
@RestController
@RequestMapping("/api/auth")
public class LocalAuthController {

    public record LoginRequest(String username, String password, String passcode) {
        public LoginRequest(String username, String password) {
            this(username, password, null);
        }
    }

    private final LocalSessionAuthService localAuthService;
    private final boolean cloudflareEnabled;

    @Autowired
    public LocalAuthController(
            LocalSessionAuthService localAuthService,
            @Value("${property-agent.security.cloudflare-access.enabled:false}") boolean cloudflareEnabled) {
        this.localAuthService = localAuthService;
        this.cloudflareEnabled = cloudflareEnabled;
    }

    @GetMapping("/status")
    public Map<String, Object> getAuthStatus(HttpServletRequest request) {
        boolean localEnabled = !cloudflareEnabled && localAuthService != null && localAuthService.isEnabled();
        boolean authenticated = !localEnabled || localAuthService.isAuthenticatedRequest(request);
        String authMode = cloudflareEnabled
            ? CurrentUser.AUTH_MODE_CLOUDFLARE_ACCESS
            : (localEnabled ? CurrentUser.AUTH_MODE_LOCAL_LOGIN : CurrentUser.AUTH_MODE_LOCAL_DEV);
        return Map.of(
            "cloudflareEnabled", cloudflareEnabled,
            "localAuthEnabled", localEnabled,
            "authRequired", localEnabled,
            "authenticated", authenticated,
            "authMode", authMode
        );
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(
            @RequestBody(required = false) LoginRequest req,
            HttpServletRequest request,
            HttpServletResponse response) {
        if (cloudflareEnabled) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("error", "Cloudflare Zero Trust Access is active; local password login is disabled."));
        }
        if (localAuthService == null || !localAuthService.isEnabled()) {
            return ResponseEntity.ok(CurrentUser.localAdmin());
        }
        String clientKey = (request != null && request.getRemoteAddr() != null) ? request.getRemoteAddr() : "unknown";
        if (localAuthService.isRateLimited(clientKey)) {
            long retryAfter = localAuthService.remainingLockoutSeconds(clientKey);
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter))
                .body(Map.of(
                    "error", "Too many failed login attempts. Try again in " + retryAfter + "s.",
                    "retryAfterSeconds", retryAfter
                ));
        }
        String username = req != null && req.username() != null ? req.username().trim() : "";
        String password = (req != null && req.passcode() != null && !req.passcode().isBlank())
            ? req.passcode()
            : (req != null && req.password() != null ? req.password() : "");
        String token = localAuthService.authenticateCredentials(username, password);
        if (token == null) {
            localAuthService.recordFailedAttempt(clientKey);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(Map.of("error", "Invalid admin credentials."));
        }
        localAuthService.clearFailedAttempts(clientKey);
        ResponseCookie cookie = ResponseCookie.from(LocalSessionAuthService.COOKIE_NAME, token)
            .httpOnly(true)
            .secure(isHttps(request))
            .path("/")
            .sameSite("Lax")
            .maxAge(LocalSessionAuthService.SESSION_TTL)
            .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        return ResponseEntity.ok(CurrentUser.localLoginAdmin());
    }

    @PostMapping("/logout")
    public ResponseEntity<?> logout(HttpServletRequest request, HttpServletResponse response) {
        if (localAuthService != null) {
            String token = localAuthService.extractSessionCookie(request);
            localAuthService.invalidateSession(token);
        }
        ResponseCookie expired = ResponseCookie.from(LocalSessionAuthService.COOKIE_NAME, "")
            .httpOnly(true)
            .secure(isHttps(request))
            .path("/")
            .sameSite("Lax")
            .maxAge(0)
            .build();
        response.addHeader(HttpHeaders.SET_COOKIE, expired.toString());
        return ResponseEntity.ok(Map.of("loggedOut", true));
    }

    private static boolean isHttps(HttpServletRequest request) {
        return request != null && request.isSecure();
    }
}
