package com.glasgow.propertyagent.security;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Request-scoped helper extracting the authenticated {@link CurrentUser} (with safe local-admin
 * fallback when servlet filters are absent in standalone unit tests).
 */
public final class RequestUserContext {

    public static final String ATTR_CURRENT_USER = "propertyAgent.currentUser";

    private RequestUserContext() {}

    public static CurrentUser fromRequest(HttpServletRequest request) {
        if (request == null) {
            return CurrentUser.localAdmin();
        }
        Object attr = request.getAttribute(ATTR_CURRENT_USER);
        if (attr instanceof CurrentUser cu) {
            return cu;
        }
        return CurrentUser.localAdmin();
    }

    public static CurrentUser requireAdmin(HttpServletRequest request) {
        CurrentUser user = fromRequest(request);
        if (!user.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Administrator role required.");
        }
        return user;
    }
}
