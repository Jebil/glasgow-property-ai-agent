package com.glasgow.propertyagent.security;

import com.glasgow.propertyagent.entity.AppUserEntity;

/**
 * Authenticated principal bound to an HTTP request (Cloudflare Access JWT or local loopback dev admin).
 */
public record CurrentUser(
    String userId,
    String email,
    String displayName,
    String role,
    String authMode
) {
    public static final String LOCAL_ADMIN_ID = "local-admin";
    public static final String AUTH_MODE_LOCAL_DEV = "LOCAL_DEV";
    public static final String AUTH_MODE_LOCAL_LOGIN = "LOCAL_LOGIN";
    public static final String AUTH_MODE_CLOUDFLARE_ACCESS = "CLOUDFLARE_ACCESS";

    public boolean isAdmin() {
        return AppUserEntity.ROLE_ADMIN.equalsIgnoreCase(role);
    }

    public static CurrentUser localAdmin() {
        return new CurrentUser(
            LOCAL_ADMIN_ID,
            "local-admin@localhost",
            "Local Admin",
            AppUserEntity.ROLE_ADMIN,
            AUTH_MODE_LOCAL_DEV
        );
    }

    public static CurrentUser localLoginAdmin() {
        return new CurrentUser(
            LOCAL_ADMIN_ID,
            "local-admin@localhost",
            "Local Admin",
            AppUserEntity.ROLE_ADMIN,
            AUTH_MODE_LOCAL_LOGIN
        );
    }
}
