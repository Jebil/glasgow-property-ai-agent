package com.glasgow.propertyagent.security;

import com.glasgow.propertyagent.entity.AppUserEntity;
import com.glasgow.propertyagent.repository.AppUserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Resolves and auto-provisions Cloudflare Access users in {@code app_users}, deriving ADMIN vs USER
 * roles from configured admin email allowlists and throttling {@code last_seen_at} updates.
 */
@Service
public class AppUserService {

    private static final Logger log = LoggerFactory.getLogger(AppUserService.class);
    private static final long LAST_SEEN_THROTTLE_MS = 300_000L; // 5 minutes

    private final AppUserRepository repository;
    private final Set<String> adminEmails;
    private final Map<String, Long> lastSeenWriteMs = new ConcurrentHashMap<>();

    @Autowired
    public AppUserService(
            @Autowired(required = false) AppUserRepository repository,
            @Value("${property-agent.security.cloudflare-access.admin-emails:}") String adminEmailsCsv) {
        this.repository = repository;
        if (adminEmailsCsv == null || adminEmailsCsv.isBlank()) {
            this.adminEmails = Set.of();
        } else {
            this.adminEmails = Collections.unmodifiableSet(
                Arrays.stream(adminEmailsCsv.split(","))
                    .map(s -> s.trim().toLowerCase(Locale.ROOT))
                    .filter(s -> !s.isBlank())
                    .collect(Collectors.toSet())
            );
        }
    }

    public CurrentUser resolveOrProvisionCloudflareUser(CloudflareAccessJwtVerifier.VerifiedClaims claims) {
        String email = claims.email().trim().toLowerCase(Locale.ROOT);
        String role = adminEmails.contains(email) ? AppUserEntity.ROLE_ADMIN : AppUserEntity.ROLE_USER;
        String deterministicId = "cf-" + sha256Hex(email).substring(0, 16);
        String displayName = (claims.displayName() == null || claims.displayName().isBlank())
            ? email
            : truncate(claims.displayName().trim(), 128);

        if (repository == null) {
            return new CurrentUser(deterministicId, email, displayName, role, CurrentUser.AUTH_MODE_CLOUDFLARE_ACCESS);
        }

        try {
            Instant now = Instant.now();
            AppUserEntity entity = repository.findByEmailIgnoreCase(email).orElse(null);
            boolean isNew = (entity == null);
            boolean changed = false;
            if (entity == null) {
                entity = new AppUserEntity();
                entity.setUserId(deterministicId);
                entity.setEmail(truncate(email, 255));
                entity.setDisplayName(displayName);
                entity.setRole(role);
                entity.setCreatedAt(now);
                entity.setLastSeenAt(now);
                changed = true;
            } else {
                if (!role.equals(entity.getRole())) {
                    entity.setRole(role);
                    changed = true;
                }
                if (!displayName.equals(entity.getDisplayName()) && !displayName.isBlank()) {
                    entity.setDisplayName(displayName);
                    changed = true;
                }
                long prevMs = lastSeenWriteMs.getOrDefault(entity.getUserId(), 0L);
                if (now.toEpochMilli() - prevMs >= LAST_SEEN_THROTTLE_MS) {
                    entity.setLastSeenAt(now);
                    changed = true;
                }
            }

            if (changed) {
                entity = repository.save(entity);
                lastSeenWriteMs.put(entity.getUserId(), now.toEpochMilli());
                if (isNew) {
                    log.info("Provisioned new Cloudflare Access user '{}' (role={})", email, entity.getRole());
                }
            }
            return new CurrentUser(
                entity.getUserId(),
                entity.getEmail(),
                entity.getDisplayName(),
                entity.getRole(),
                CurrentUser.AUTH_MODE_CLOUDFLARE_ACCESS
            );
        } catch (Exception e) {
            log.warn("Could not persist user lookup for '{}': {}", email, e.getMessage());
            return new CurrentUser(deterministicId, email, displayName, role, CurrentUser.AUTH_MODE_CLOUDFLARE_ACCESS);
        }
    }

    private static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.ROOT, "%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private static String truncate(String val, int maxLen) {
        return val.length() <= maxLen ? val : val.substring(0, maxLen);
    }
}
