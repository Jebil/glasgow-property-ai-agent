package com.glasgow.propertyagent.service.app;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * P3-02: Zero-key live UK postcode & outward code resolution via {@code api.postcodes.io}
 * backed by bounded Caffeine caches, negative caching, and an optional atomic disk cache.
 */
@Service
public class UkPostcodeGeocodingClient {

    private static final Logger log = LoggerFactory.getLogger(UkPostcodeGeocodingClient.class);

    private static final Pattern FULL_UK_POSTCODE_PATTERN = Pattern.compile(
        "\\b([A-Z]{1,2}\\d[A-Z\\d]?)\\s*(\\d[A-Z]{2})\\b"
    );
    private static final Pattern OUTCODE_ONLY_PATTERN = Pattern.compile(
        "^([A-Z]{1,2}\\d[A-Z\\d]?)$"
    );
    private static final Path DEFAULT_DISK_CACHE_PATH = Path.of("data", "transit-cache", "uk-postcodes.json");
    private static final int MAX_POSITIVE_CACHE = 4_000;
    private static final int MAX_NEGATIVE_CACHE = 1_000;

    private record FetchOutcome(Optional<PostcodeLookupResult> result, boolean definiteNotFound, boolean transportOffline) {}

    public record PostcodeLookupResult(
        String normalizedPostcode,
        boolean fullPostcode,
        double latitude,
        double longitude,
        String adminDistrict,
        String outcode,
        String dataZone,
        String source
    ) {}

    private final ObjectMapper objectMapper;
    private final boolean enabled;
    private final String baseUrl;
    private final boolean diskCacheEnabled;
    private final Path diskCachePath;

    private final Cache<String, PostcodeLookupResult> positiveCache = Caffeine.newBuilder()
        .maximumSize(MAX_POSITIVE_CACHE)
        .expireAfterWrite(Duration.ofDays(30))
        .build();

    private final Cache<String, Boolean> negativeCache = Caffeine.newBuilder()
        .maximumSize(MAX_NEGATIVE_CACHE)
        .expireAfterWrite(Duration.ofMinutes(30))
        .build();

    private final Cache<String, Boolean> transientFailureCache = Caffeine.newBuilder()
        .maximumSize(500)
        .expireAfterWrite(Duration.ofSeconds(45))
        .build();

    private final ScheduledExecutorService diskFlushExecutor;
    private final AtomicBoolean flushDirty = new AtomicBoolean(false);
    private volatile ScheduledFuture<?> pendingFlush;
    private volatile HttpClient httpClient;

    @Autowired
    public UkPostcodeGeocodingClient(
            ObjectMapper objectMapper,
            @Value("${property-agent.geocoding.postcodes-io.enabled:true}") boolean enabled,
            @Value("${property-agent.geocoding.postcodes-io.base-url:https://api.postcodes.io}") String baseUrl,
            @Value("${property-agent.geocoding.postcodes-io.disk-cache-enabled:true}") boolean diskCacheEnabled) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.enabled = enabled;
        this.baseUrl = trimTrailingSlash((baseUrl == null || baseUrl.isBlank()) ? "https://api.postcodes.io" : baseUrl.trim());
        this.diskCacheEnabled = diskCacheEnabled;
        this.diskCachePath = DEFAULT_DISK_CACHE_PATH;
        this.diskFlushExecutor = diskCacheEnabled ? Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "postcode-cache-flush");
            t.setDaemon(true);
            return t;
        }) : null;
        if (diskCacheEnabled) {
            loadDiskCache();
        }
    }

    public UkPostcodeGeocodingClient(ObjectMapper objectMapper, boolean enabled, String baseUrl) {
        this(objectMapper, enabled, baseUrl, false);
    }

    private HttpClient getHttpClient() {
        HttpClient c = httpClient;
        if (c == null) {
            synchronized (this) {
                c = httpClient;
                if (c == null) {
                    c = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(2))
                        .build();
                    httpClient = c;
                }
            }
        }
        return c;
    }

    @PreDestroy
    public void shutdown() {
        if (pendingFlush != null) {
            pendingFlush.cancel(false);
        }
        if (diskCacheEnabled && flushDirty.getAndSet(false)) {
            flushDiskCacheSync();
        }
        if (diskFlushExecutor != null) {
            diskFlushExecutor.shutdownNow();
        }
        if (httpClient != null) {
            try {
                httpClient.close();
            } catch (Exception e) {
                log.debug("Postcode HttpClient close notice: {}", e.getMessage());
            }
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Optional<String> extractFullPostcode(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        Matcher m = FULL_UK_POSTCODE_PATTERN.matcher(text.toUpperCase(Locale.ROOT));
        if (m.find()) {
            return Optional.of(m.group(1) + " " + m.group(2));
        }
        return Optional.empty();
    }

    public void cacheResult(PostcodeLookupResult result) {
        if (result == null || result.normalizedPostcode() == null || result.normalizedPostcode().isBlank()) {
            return;
        }
        String cacheKey = buildCacheKey(result.fullPostcode(), result.normalizedPostcode());
        positiveCache.put(cacheKey, result);
        negativeCache.invalidate(cacheKey);
    }

    public Optional<PostcodeLookupResult> lookupCachedPostcode(String rawPostcode) {
        Optional<String> extracted = extractFullPostcode(rawPostcode);
        if (extracted.isEmpty()) {
            return Optional.empty();
        }
        String cacheKey = buildCacheKey(true, extracted.get());
        return Optional.ofNullable(positiveCache.getIfPresent(cacheKey));
    }

    public Optional<PostcodeLookupResult> lookupPostcode(String rawPostcode) {
        Optional<String> extracted = extractFullPostcode(rawPostcode);
        if (extracted.isEmpty()) {
            return Optional.empty();
        }
        String normalized = extracted.get();
        String compact = normalized.replace(" ", "");
        String cacheKey = buildCacheKey(true, normalized);

        PostcodeLookupResult cached = positiveCache.getIfPresent(cacheKey);
        if (cached != null) {
            return Optional.of(cached);
        }
        if (!enabled
                || Boolean.TRUE.equals(negativeCache.getIfPresent(cacheKey))
                || Boolean.TRUE.equals(transientFailureCache.getIfPresent(cacheKey))) {
            return Optional.empty();
        }

        String url = baseUrl + "/postcodes/" + URLEncoder.encode(compact, StandardCharsets.UTF_8);
        FetchOutcome outcome = fetchAndParse(url, true);
        if (outcome.result().isPresent()) {
            positiveCache.put(cacheKey, outcome.result().get());
            scheduleDiskFlush();
            return outcome.result();
        }
        if (outcome.definiteNotFound()) {
            negativeCache.put(cacheKey, Boolean.TRUE);
        } else if (outcome.transportOffline()) {
            transientFailureCache.put(cacheKey, Boolean.TRUE);
        }
        return Optional.empty();
    }

    public Optional<PostcodeLookupResult> lookupOutcode(String rawOutcode) {
        if (rawOutcode == null || rawOutcode.isBlank()) {
            return Optional.empty();
        }
        String upper = rawOutcode.trim().toUpperCase(Locale.ROOT);
        Matcher m = OUTCODE_ONLY_PATTERN.matcher(upper);
        if (!m.matches()) {
            return Optional.empty();
        }
        String outcode = m.group(1);
        String cacheKey = buildCacheKey(false, outcode);

        PostcodeLookupResult cached = positiveCache.getIfPresent(cacheKey);
        if (cached != null) {
            return Optional.of(cached);
        }
        if (!enabled
                || Boolean.TRUE.equals(negativeCache.getIfPresent(cacheKey))
                || Boolean.TRUE.equals(transientFailureCache.getIfPresent(cacheKey))) {
            return Optional.empty();
        }

        String url = baseUrl + "/outcodes/" + URLEncoder.encode(outcode, StandardCharsets.UTF_8);
        FetchOutcome outcome = fetchAndParse(url, false);
        if (outcome.result().isPresent()) {
            positiveCache.put(cacheKey, outcome.result().get());
            scheduleDiskFlush();
            return outcome.result();
        }
        if (outcome.definiteNotFound()) {
            negativeCache.put(cacheKey, Boolean.TRUE);
        } else if (outcome.transportOffline()) {
            transientFailureCache.put(cacheKey, Boolean.TRUE);
        }
        return Optional.empty();
    }

    private FetchOutcome fetchAndParse(String url, boolean fullPostcode) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(3))
                .GET()
                .build();
            HttpResponse<String> resp = getHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 404) {
                log.debug("postcodes.io lookup {} returned HTTP 404 (not found)", url);
                return new FetchOutcome(Optional.empty(), true, false);
            }
            if (resp.statusCode() != 200 || resp.body() == null || resp.body().isBlank()) {
                log.debug("postcodes.io lookup {} returned HTTP {}", url, resp.statusCode());
                return new FetchOutcome(Optional.empty(), false, false);
            }
            Optional<PostcodeLookupResult> parsed = fullPostcode ? parsePostcodeResponse(resp.body()) : parseOutcodeResponse(resp.body());
            return new FetchOutcome(parsed, false, false);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return new FetchOutcome(Optional.empty(), false, false);
        } catch (Exception e) {
            log.debug("postcodes.io lookup {} skipped offline/timeout: {}", url, e.getMessage());
            return new FetchOutcome(Optional.empty(), false, true);
        }
    }

    public Optional<PostcodeLookupResult> parsePostcodeResponse(String json) {
        try {
            JsonNode root = objectMapper.readTree(json);
            if (root == null || root.path("status").asInt(0) != 200) {
                return Optional.empty();
            }
            JsonNode result = root.path("result");
            if (result.isMissingNode() || result.isNull()) {
                return Optional.empty();
            }
            double lat = result.path("latitude").asDouble(Double.NaN);
            double lon = result.path("longitude").asDouble(Double.NaN);
            if (!StationCommuteService.isValidCoordinates(lat, lon)) {
                return Optional.empty();
            }
            String postcode = result.path("postcode").asString("").trim().toUpperCase(Locale.ROOT);
            String outcode = result.path("outcode").asString("").trim().toUpperCase(Locale.ROOT);
            if (postcode.isBlank()) {
                return Optional.empty();
            }
            String adminDistrict = result.path("admin_district").asString("").trim();
            String dataZone = firstNonBlank(
                result.path("codes").path("lsoa").asString(""),
                result.path("lsoa").asString("")
            );
            return Optional.of(new PostcodeLookupResult(
                postcode, true, lat, lon, adminDistrict, outcode, dataZone, "postcodes.io"
            ));
        } catch (Exception e) {
            log.debug("Failed parsing postcodes.io postcode JSON: {}", e.getMessage());
            return Optional.empty();
        }
    }

    public Optional<PostcodeLookupResult> parseOutcodeResponse(String json) {
        try {
            JsonNode root = objectMapper.readTree(json);
            if (root == null || root.path("status").asInt(0) != 200) {
                return Optional.empty();
            }
            JsonNode result = root.path("result");
            if (result.isMissingNode() || result.isNull()) {
                return Optional.empty();
            }
            double lat = result.path("latitude").asDouble(Double.NaN);
            double lon = result.path("longitude").asDouble(Double.NaN);
            if (!StationCommuteService.isValidCoordinates(lat, lon)) {
                return Optional.empty();
            }
            String outcode = result.path("outcode").asString("").trim().toUpperCase(Locale.ROOT);
            if (outcode.isBlank()) {
                return Optional.empty();
            }
            String adminDistrict = "";
            JsonNode districts = result.path("admin_district");
            if (districts.isArray() && !districts.isEmpty()) {
                adminDistrict = districts.get(0).asString("").trim();
            } else if (districts.isString()) {
                adminDistrict = districts.asString("").trim();
            }
            return Optional.of(new PostcodeLookupResult(
                outcode, false, lat, lon, adminDistrict, outcode, "", "postcodes.io"
            ));
        } catch (Exception e) {
            log.debug("Failed parsing postcodes.io outcode JSON: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private void loadDiskCache() {
        try {
            if (!Files.exists(diskCachePath)) return;
            Map<String, PostcodeLookupResult> loaded = objectMapper.readValue(
                diskCachePath.toFile(),
                new TypeReference<Map<String, PostcodeLookupResult>>() {}
            );
            if (loaded != null && !loaded.isEmpty()) {
                positiveCache.putAll(loaded);
                log.info("Loaded {} cached UK postcode lookups from {}", loaded.size(), diskCachePath);
            }
        } catch (Exception e) {
            log.debug("Skipping UK postcode disk cache load: {}", e.getMessage());
        }
    }

    private void scheduleDiskFlush() {
        if (!diskCacheEnabled || diskFlushExecutor == null || diskFlushExecutor.isShutdown()) {
            return;
        }
        synchronized (this) {
            flushDirty.set(true);
            if (pendingFlush != null && !pendingFlush.isDone()) {
                return;
            }
            try {
                pendingFlush = diskFlushExecutor.schedule(() -> {
                    while (flushDirty.getAndSet(false)) {
                        if (!flushDiskCacheSync()) {
                            flushDirty.set(true);
                            break;
                        }
                    }
                }, 3, TimeUnit.SECONDS);
            } catch (Exception e) {
                log.debug("Postcode cache flush schedule skipped: {}", e.getMessage());
            }
        }
    }

    private synchronized boolean flushDiskCacheSync() {
        try {
            Files.createDirectories(diskCachePath.getParent());
            Map<String, PostcodeLookupResult> snapshot = new LinkedHashMap<>(positiveCache.asMap());
            Path tmp = diskCachePath.resolveSibling(diskCachePath.getFileName() + ".tmp");
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), snapshot);
            try {
                Files.move(tmp, diskCachePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException | AccessDeniedException ex) {
                Files.move(tmp, diskCachePath, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (Exception e) {
            log.debug("Postcode disk cache flush skipped: {}", e.getMessage());
            return false;
        }
    }

    private static String buildCacheKey(boolean fullPostcode, String norm) {
        return (fullPostcode ? "FULL:" : "OUT:") + norm.replace(" ", "").toUpperCase(Locale.ROOT);
    }

    private static String trimTrailingSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a.trim();
        return b != null ? b.trim() : "";
    }
}
