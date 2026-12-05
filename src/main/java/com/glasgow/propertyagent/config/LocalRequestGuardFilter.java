package com.glasgow.propertyagent.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Protects the unauthenticated local/LAN API against DNS rebinding (foreign Host header) and
 * cross-site request forgery (cross-origin state-changing requests, including "simple" multipart/form POSTs).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class LocalRequestGuardFilter extends OncePerRequestFilter {

    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]", "::1");
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    private static final Pattern LOCAL_OR_TS_HOSTNAME = Pattern.compile(
            "^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*\\.(local|ts\\.net)$"
    );
    private static final Pattern IPV6_HEX_CHARS = Pattern.compile("^[0-9a-f:]+$");

    private final boolean allowLanAccess;
    private final Set<String> extraAllowedHosts;

    public LocalRequestGuardFilter() {
        this(false, "");
    }

    @Autowired
    public LocalRequestGuardFilter(
            @Value("${property-agent.network.allow-lan-access:false}") boolean allowLanAccess,
            @Value("${property-agent.network.allowed-hosts:}") String allowedHostsCsv) {
        this.allowLanAccess = allowLanAccess;
        if (allowedHostsCsv == null || allowedHostsCsv.isBlank()) {
            this.extraAllowedHosts = Set.of();
        } else {
            this.extraAllowedHosts = Collections.unmodifiableSet(
                    Arrays.stream(allowedHostsCsv.split(","))
                            .map(String::trim)
                            .filter(s -> !s.isBlank())
                            .map(LocalRequestGuardFilter::extractHostName)
                            .filter(s -> s != null && !s.isBlank())
                            .collect(Collectors.toSet())
            );
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String rawHostHeader = request.getHeader("Host");
        if (!isAllowedHostHeader(rawHostHeader)) {
            reject(response, "Unexpected Host header");
            return;
        }
        if (!SAFE_METHODS.contains(request.getMethod().toUpperCase(Locale.ROOT))) {
            String origin = request.getHeader("Origin");
            if (origin != null && !origin.isBlank() && !isAllowedOriginForRequest(origin, rawHostHeader)) {
                reject(response, "Cross-origin request rejected");
                return;
            }
            String fetchSite = request.getHeader("Sec-Fetch-Site");
            if (fetchSite != null && !fetchSite.isBlank()
                    && !"same-origin".equalsIgnoreCase(fetchSite) && !"none".equalsIgnoreCase(fetchSite)) {
                reject(response, "Cross-site request rejected");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    boolean isAllowedHostHeader(String hostHeader) {
        if (hostHeader == null || hostHeader.isBlank()) {
            return true; // HTTP/1.0 clients without a Host header
        }
        String name = extractHostName(hostHeader);
        return name != null && isAllowedHost(name);
    }

    private boolean isAllowedOriginForRequest(String origin, String rawHostHeader) {
        String originHost = extractOriginHost(origin);
        if (originHost == null || !isAllowedHost(originHost)) {
            return false;
        }
        if (rawHostHeader == null || rawHostHeader.isBlank()) {
            return true;
        }
        String requestHost = extractHostName(rawHostHeader);
        if (requestHost == null) {
            return false;
        }
        if (originHost.equals(requestHost)) {
            return true;
        }
        return LOCAL_HOSTS.contains(originHost) && LOCAL_HOSTS.contains(requestHost);
    }

    private boolean isAllowedHost(String normalizedHost) {
        if (LOCAL_HOSTS.contains(normalizedHost) || extraAllowedHosts.contains(normalizedHost)) {
            return true;
        }
        if (!allowLanAccess) {
            return false;
        }
        return isPrivateOrTailscaleIpLiteral(normalizedHost)
                || LOCAL_OR_TS_HOSTNAME.matcher(normalizedHost).matches();
    }

    static boolean isLocalHostHeader(String hostHeader) {
        if (hostHeader == null || hostHeader.isBlank()) {
            return true; // HTTP/1.0 clients without a Host header
        }
        String name = extractHostName(hostHeader);
        return name != null && LOCAL_HOSTS.contains(name);
    }

    static boolean isLocalOrigin(String origin) {
        String host = extractOriginHost(origin);
        return host != null && LOCAL_HOSTS.contains(host);
    }

    private static String extractOriginHost(String origin) {
        try {
            String host = URI.create(origin.trim()).getHost();
            return host == null ? null : host.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
    }

    static String extractHostName(String hostHeader) {
        if (hostHeader == null || hostHeader.isBlank()) {
            return null;
        }
        String h = hostHeader.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[")) {
            int end = h.indexOf(']');
            return end > 0 ? h.substring(0, end + 1) : null;
        }
        int firstColon = h.indexOf(':');
        int lastColon = h.lastIndexOf(':');
        if (firstColon != lastColon) {
            // Unbracketed IPv6 literal (e.g. ::1)
            return h;
        }
        return lastColon > 0 ? h.substring(0, lastColon) : h;
    }

    private static boolean isPrivateOrTailscaleIpLiteral(String normalizedHost) {
        String unbracketed = normalizedHost;
        if (unbracketed.startsWith("[") && unbracketed.endsWith("]") && unbracketed.length() > 2) {
            unbracketed = unbracketed.substring(1, unbracketed.length() - 1);
            if (isPrivateIpv6Literal(unbracketed)) {
                return true;
            }
            return false;
        }
        if (isPrivateIpv6Literal(unbracketed)) {
            return true;
        }
        int[] octets = parseIpv4Octets(normalizedHost);
        if (octets == null) {
            return false;
        }
        int a = octets[0];
        int b = octets[1];
        // 10.0.0.0/8 (RFC1918)
        if (a == 10) {
            return true;
        }
        // 172.16.0.0/12 (RFC1918: 172.16.0.0 - 172.31.255.255)
        if (a == 172 && b >= 16 && b <= 31) {
            return true;
        }
        // 192.168.0.0/16 (RFC1918)
        if (a == 192 && b == 168) {
            return true;
        }
        // 100.64.0.0/10 (Tailscale / CGNAT: 100.64.0.0 - 100.127.255.255)
        if (a == 100 && b >= 64 && b <= 127) {
            return true;
        }
        // 169.254.0.0/16 (Link-local)
        return a == 169 && b == 254;
    }

    private static boolean isPrivateIpv6Literal(String addr) {
        if (!addr.contains(":") || !IPV6_HEX_CHARS.matcher(addr).matches()) {
            return false;
        }
        return addr.startsWith("fc") || addr.startsWith("fd") || addr.startsWith("fe80:");
    }

    private static int[] parseIpv4Octets(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3) {
                return null;
            }
            if (p.length() > 1 && p.charAt(0) == '0') {
                return null;
            }
            int val = 0;
            for (int j = 0; j < p.length(); j++) {
                char ch = p.charAt(j);
                if (ch < '0' || ch > '9') {
                    return null;
                }
                val = val * 10 + (ch - '0');
            }
            if (val < 0 || val > 255) {
                return null;
            }
            octets[i] = val;
        }
        return octets;
    }

    private static void reject(HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":\"" + message + "\"}");
    }
}
