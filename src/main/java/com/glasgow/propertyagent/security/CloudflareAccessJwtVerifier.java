package com.glasgow.propertyagent.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Verifies Cloudflare Zero Trust Access {@code Cf-Access-Jwt-Assertion} JWTs against the team's
 * {@code /cdn-cgi/access/certs} JWKS endpoint using pure JDK RSA/JWK primitives.
 */
@Component
public class CloudflareAccessJwtVerifier {

    private static final Logger log = LoggerFactory.getLogger(CloudflareAccessJwtVerifier.class);
    private static final long JWKS_CACHE_TTL_MS = Duration.ofMinutes(10).toMillis();
    private static final long KID_REFRESH_COOLDOWN_MS = Duration.ofSeconds(30).toMillis();
    private static final long CLOCK_SKEW_SECONDS = 60L;

    public record VerifiedClaims(String subject, String email, String displayName) {}

    private final ObjectMapper objectMapper;
    private final String normalizedTeamDomain;
    private final String expectedAudience;
    private final Supplier<String> certsJsonSupplier;
    private final Object jwksLock = new Object();
    private volatile Map<String, RSAPublicKey> cachedKeys = Map.of();
    private final AtomicLong keysFetchedAtMs = new AtomicLong(0L);
    private final AtomicLong lastForceRefreshMs = new AtomicLong(0L);
    private volatile HttpClient httpClient;

    @Autowired
    public CloudflareAccessJwtVerifier(
            ObjectMapper objectMapper,
            @Value("${property-agent.security.cloudflare-access.team-domain:}") String teamDomain,
            @Value("${property-agent.security.cloudflare-access.audience:}") String audience) {
        this(objectMapper, teamDomain, audience, null);
    }

    public CloudflareAccessJwtVerifier(
            ObjectMapper objectMapper,
            String teamDomain,
            String audience,
            Supplier<String> certsJsonSupplier) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.normalizedTeamDomain = normalizeTeamDomain(teamDomain);
        this.expectedAudience = audience != null ? audience.trim() : "";
        this.certsJsonSupplier = certsJsonSupplier != null ? certsJsonSupplier : this::fetchCertsJsonFromCloudflare;
    }

    public boolean isConfigured() {
        return !normalizedTeamDomain.isBlank() && !expectedAudience.isBlank();
    }

    public VerifiedClaims verify(String jwtToken) {
        if (!isConfigured()) {
            throw new IllegalStateException("Cloudflare Access verifier is missing team-domain or audience configuration.");
        }
        if (jwtToken == null || jwtToken.isBlank()) {
            throw new IllegalArgumentException("Missing Cloudflare Access JWT.");
        }
        String[] parts = jwtToken.trim().split("\\.");
        if (parts.length != 3) {
            throw new IllegalArgumentException("Malformed JWT structure.");
        }

        JsonNode header;
        JsonNode payload;
        byte[] sigBytes;
        try {
            header = objectMapper.readTree(Base64.getUrlDecoder().decode(parts[0]));
            payload = objectMapper.readTree(Base64.getUrlDecoder().decode(parts[1]));
            sigBytes = Base64.getUrlDecoder().decode(parts[2]);
        } catch (Exception e) {
            throw new IllegalArgumentException("Malformed JWT encoding.");
        }

        String alg = header.path("alg").asString("").toUpperCase(Locale.ROOT);
        String jcaAlg = switch (alg) {
            case "RS256" -> "SHA256withRSA";
            case "RS384" -> "SHA384withRSA";
            case "RS512" -> "SHA512withRSA";
            default -> throw new IllegalArgumentException("Unsupported JWT algorithm: " + alg);
        };

        String kid = header.path("kid").asString("").trim();
        if (kid.isBlank()) {
            throw new IllegalArgumentException("Missing JWT key ID (kid).");
        }

        RSAPublicKey pubKey = resolvePublicKey(kid);
        if (pubKey == null) {
            throw new IllegalArgumentException("Unknown JWT signing key ID.");
        }

        byte[] signedInput = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);
        try {
            Signature verifier = Signature.getInstance(jcaAlg);
            verifier.initVerify(pubKey);
            verifier.update(signedInput);
            if (!verifier.verify(sigBytes)) {
                throw new IllegalArgumentException("Invalid JWT signature.");
            }
        } catch (IllegalArgumentException iae) {
            throw iae;
        } catch (Exception e) {
            throw new IllegalArgumentException("JWT signature verification error.");
        }

        String iss = normalizeTeamDomain(payload.path("iss").asString(""));
        if (!normalizedTeamDomain.equals(iss)) {
            throw new IllegalArgumentException("Unexpected JWT issuer.");
        }

        if (!matchesAudience(payload.path("aud"))) {
            throw new IllegalArgumentException("Unexpected JWT audience.");
        }

        long nowSec = Instant.now().getEpochSecond();
        long expSec = payload.path("exp").asLong(0L);
        if (expSec <= 0L || expSec < (nowSec - CLOCK_SKEW_SECONDS)) {
            throw new IllegalArgumentException("Cloudflare Access JWT has expired.");
        }
        long nbfSec = payload.path("nbf").asLong(0L);
        if (nbfSec > 0L && nbfSec > (nowSec + CLOCK_SKEW_SECONDS)) {
            throw new IllegalArgumentException("Cloudflare Access JWT is not yet valid.");
        }

        String email = payload.path("email").asString("").trim().toLowerCase(Locale.ROOT);
        if (email.isBlank() || !email.contains("@")) {
            throw new IllegalArgumentException("Cloudflare Access JWT missing valid email claim.");
        }
        String sub = payload.path("sub").asString("").trim();
        String name = payload.path("name").asString("").trim();
        if (name.isBlank()) {
            name = payload.path("common_name").asString("").trim();
        }
        if (name.isBlank()) {
            name = deriveDisplayNameFromEmail(email);
        }
        return new VerifiedClaims(sub, email, name);
    }

    private boolean matchesAudience(JsonNode audNode) {
        if (audNode == null || audNode.isMissingNode() || audNode.isNull()) {
            return false;
        }
        if (audNode.isArray()) {
            for (JsonNode entry : audNode) {
                if (expectedAudience.equals(entry.asString("").trim())) {
                    return true;
                }
            }
            return false;
        }
        return expectedAudience.equals(audNode.asString("").trim());
    }

    private RSAPublicKey resolvePublicKey(String kid) {
        long now = System.currentTimeMillis();
        Map<String, RSAPublicKey> current = cachedKeys;
        if (current.isEmpty() || (now - keysFetchedAtMs.get()) >= JWKS_CACHE_TTL_MS) {
            refreshKeysLocked(false);
            current = cachedKeys;
        }
        RSAPublicKey key = current.get(kid);
        if (key == null && (now - lastForceRefreshMs.get()) >= KID_REFRESH_COOLDOWN_MS) {
            refreshKeysLocked(true);
            key = cachedKeys.get(kid);
        }
        return key;
    }

    private void refreshKeysLocked(boolean forceKidMiss) {
        synchronized (jwksLock) {
            long now = System.currentTimeMillis();
            if (!forceKidMiss && !cachedKeys.isEmpty() && (now - keysFetchedAtMs.get()) < JWKS_CACHE_TTL_MS) {
                return;
            }
            if (forceKidMiss && (now - lastForceRefreshMs.get()) < KID_REFRESH_COOLDOWN_MS) {
                return;
            }
            if (forceKidMiss) {
                lastForceRefreshMs.set(now);
            }
            try {
                String json = certsJsonSupplier.get();
                if (json == null || json.isBlank()) {
                    return;
                }
                Map<String, RSAPublicKey> parsed = parseJwksKeys(json);
                if (!parsed.isEmpty()) {
                    cachedKeys = Map.copyOf(parsed);
                    keysFetchedAtMs.set(System.currentTimeMillis());
                }
            } catch (Exception e) {
                log.warn("Failed refreshing Cloudflare Access JWKS keys: {}", e.getMessage());
            }
        }
    }

    private Map<String, RSAPublicKey> parseJwksKeys(String json) throws Exception {
        JsonNode root = objectMapper.readTree(json);
        JsonNode keys = root.path("keys");
        if (!keys.isArray()) {
            return Map.of();
        }
        KeyFactory kf = KeyFactory.getInstance("RSA");
        Map<String, RSAPublicKey> out = new HashMap<>();
        for (JsonNode k : keys) {
            if (!"RSA".equalsIgnoreCase(k.path("kty").asString(""))) {
                continue;
            }
            String kid = k.path("kid").asString("").trim();
            String nB64 = k.path("n").asString("").trim();
            String eB64 = k.path("e").asString("").trim();
            if (kid.isBlank() || nB64.isBlank() || eB64.isBlank()) {
                continue;
            }
            BigInteger modulus = new BigInteger(1, Base64.getUrlDecoder().decode(nB64));
            BigInteger exponent = new BigInteger(1, Base64.getUrlDecoder().decode(eB64));
            RSAPublicKey pub = (RSAPublicKey) kf.generatePublic(new RSAPublicKeySpec(modulus, exponent));
            out.put(kid, pub);
        }
        return out;
    }

    private String fetchCertsJsonFromCloudflare() {
        try {
            HttpClient client = this.httpClient;
            if (client == null) {
                synchronized (this) {
                    client = this.httpClient;
                    if (client == null) {
                        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                        this.httpClient = client;
                    }
                }
            }
            String url = normalizedTeamDomain + "/cdn-cgi/access/certs";
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .header("Accept", "application/json")
                .GET()
                .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new IllegalStateException("Cloudflare certs endpoint returned HTTP " + resp.statusCode());
            }
            return resp.body();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted fetching Cloudflare certs");
        } catch (Exception e) {
            throw new IllegalStateException("Could not fetch Cloudflare Access certs: " + e.getMessage(), e);
        }
    }

    static String normalizeTeamDomain(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            trimmed = "https://" + trimmed;
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    private static String deriveDisplayNameFromEmail(String email) {
        int at = email.indexOf('@');
        return at > 0 ? email.substring(0, at) : email;
    }
}
