package com.glasgow.propertyagent.config;

import com.glasgow.propertyagent.security.AppUserService;
import com.glasgow.propertyagent.security.CloudflareAccessJwtVerifier;
import com.glasgow.propertyagent.security.CurrentUser;
import com.glasgow.propertyagent.security.LocalSessionAuthService;
import com.glasgow.propertyagent.security.RequestUserContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.InetAddress;
import java.util.Set;

/**
 * Validates Cloudflare Zero Trust Access JWT assertions at the origin when enabled,
 * attaching a resolved {@link CurrentUser} (with optional loopback dev bypass on localhost).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public class CloudflareAccessAuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(CloudflareAccessAuthFilter.class);
    private static final String CF_JWT_HEADER = "Cf-Access-Jwt-Assertion";
    private static final String CF_AUTH_COOKIE = "CF_Authorization";
    private static final Set<String> LOOPBACK_LITERALS = Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1");

    private final boolean enabled;
    private final boolean allowLocalBypass;
    private final CloudflareAccessJwtVerifier jwtVerifier;
    private final AppUserService appUserService;
    private final LocalSessionAuthService localAuthService;

    public CloudflareAccessAuthFilter(
            boolean enabled,
            boolean allowLocalBypass,
            CloudflareAccessJwtVerifier jwtVerifier,
            AppUserService appUserService) {
        this(enabled, allowLocalBypass, jwtVerifier, appUserService, null);
    }

    @Autowired
    public CloudflareAccessAuthFilter(
            @Value("${property-agent.security.cloudflare-access.enabled:false}") boolean enabled,
            @Value("${property-agent.security.cloudflare-access.allow-local-bypass:true}") boolean allowLocalBypass,
            CloudflareAccessJwtVerifier jwtVerifier,
            AppUserService appUserService,
            @Autowired(required = false) LocalSessionAuthService localAuthService) {
        this.enabled = enabled;
        this.allowLocalBypass = allowLocalBypass;
        this.jwtVerifier = jwtVerifier;
        this.appUserService = appUserService;
        this.localAuthService = localAuthService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!enabled) {
            if (localAuthService == null || !localAuthService.isEnabled()) {
                request.setAttribute(RequestUserContext.ATTR_CURRENT_USER, CurrentUser.localAdmin());
                chain.doFilter(request, response);
                return;
            }
            if (localAuthService.isAuthenticatedRequest(request)) {
                request.setAttribute(RequestUserContext.ATTR_CURRENT_USER, CurrentUser.localLoginAdmin());
                chain.doFilter(request, response);
                return;
            }
            if (isPublicLocalAuthPath(request)) {
                chain.doFilter(request, response);
                return;
            }
            rejectUnauthorized(response, "Local login required.");
            return;
        }

        String jwt = extractJwt(request);
        if (jwt != null && !jwt.isBlank()) {
            try {
                CloudflareAccessJwtVerifier.VerifiedClaims claims = jwtVerifier.verify(jwt);
                CurrentUser user = appUserService.resolveOrProvisionCloudflareUser(claims);
                request.setAttribute(RequestUserContext.ATTR_CURRENT_USER, user);
                chain.doFilter(request, response);
                return;
            } catch (Exception ex) {
                log.warn("Rejected Cloudflare Access request ({}): {}", request.getRequestURI(), ex.getMessage());
                rejectUnauthorized(response, "Invalid or expired Cloudflare Access token.");
                return;
            }
        }

        if (allowLocalBypass && isDirectLoopback(request)) {
            request.setAttribute(RequestUserContext.ATTR_CURRENT_USER, CurrentUser.localAdmin());
            chain.doFilter(request, response);
            return;
        }

        rejectUnauthorized(response, "Authentication required via Cloudflare Zero Trust Access.");
    }

    private static String extractJwt(HttpServletRequest request) {
        String header = request.getHeader(CF_JWT_HEADER);
        if (header != null && !header.isBlank()) {
            return header.trim();
        }
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie c : cookies) {
                if (c != null && CF_AUTH_COOKIE.equals(c.getName()) && c.getValue() != null && !c.getValue().isBlank()) {
                    return c.getValue().trim();
                }
            }
        }
        return null;
    }

    private static boolean isDirectLoopback(HttpServletRequest request) {
        String cfIp = request.getHeader("CF-Connecting-IP");
        String xff = request.getHeader("X-Forwarded-For");
        if ((cfIp != null && !cfIp.isBlank()) || (xff != null && !xff.isBlank())) {
            return false;
        }
        String remoteAddr = request.getRemoteAddr();
        if (remoteAddr == null || remoteAddr.isBlank()) {
            return false;
        }
        if (LOOPBACK_LITERALS.contains(remoteAddr)) {
            return true;
        }
        try {
            return InetAddress.getByName(remoteAddr).isLoopbackAddress();
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isPublicLocalAuthPath(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        String uri = request.getRequestURI();
        if (uri == null || uri.isBlank()) {
            return true;
        }
        String contextPath = request.getContextPath();
        String path = (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath))
            ? uri.substring(contextPath.length())
            : uri;
        if (path.contains("..")) {
            return false;
        }
        if ("/".equals(path)
                || "/index.html".equals(path)
                || "/manifest.json".equals(path)
                || "/favicon.ico".equals(path)
                || "/robots.txt".equals(path)
                || "/api/auth/status".equals(path)
                || "/api/auth/login".equals(path)
                || "/api/auth/logout".equals(path)) {
            return true;
        }
        return path.startsWith("/css/")
            || path.startsWith("/js/")
            || path.startsWith("/vendor/")
            || path.startsWith("/img/");
    }

    private static void rejectUnauthorized(HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json");
        boolean localLogin = message != null && message.contains("Local login");
        response.getWriter().write("{\"error\":\"" + message + "\",\"loginRequired\":" + localLogin + "}");
    }
}
