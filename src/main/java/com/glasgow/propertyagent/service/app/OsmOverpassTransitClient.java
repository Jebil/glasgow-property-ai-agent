package com.glasgow.propertyagent.service.app;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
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
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Zero-key OpenStreetMap Overpass & UK NaPTAN transit stop lookup with bounded Caffeine cache,
 * remark timeout detection, rate limiting, 429/504 backoff, and debounced atomic disk persistence (B4-02).
 */
@Component
public class OsmOverpassTransitClient {

    private static final Logger log = LoggerFactory.getLogger(OsmOverpassTransitClient.class);
    private static final Path CACHE_FILE = Path.of("data", "transit-cache", "osm-bus-stops.json");
    private static final long MIN_REQUEST_INTERVAL_MS = 1_100L;
    private static final List<String> OVERPASS_ENDPOINTS = List.of(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter"
    );

    public record NearbyBusTransitInfo(
        boolean osmVerified,
        String nearestStopName,
        double nearestStopDistanceMiles,
        int walkToStopMins,
        int stopsWithin600m,
        List<String> routeRefs,
        String primaryOperator,
        int estimatedPeakBusesPerHour
    ) {}

    private final ObjectMapper objectMapper;
    private volatile HttpClient httpClient;
    private final Cache<String, NearbyBusTransitInfo> cache = Caffeine.newBuilder()
        .maximumSize(5_000)
        .build();
    private final Cache<String, Boolean> fallbackRetryCache = Caffeine.newBuilder()
        .maximumSize(5_000)
        .expireAfterWrite(Duration.ofSeconds(60))
        .build();
    private final Map<String, Long> endpointCooldownUntilMs = new ConcurrentHashMap<>();
    private final AtomicLong nextAllowedRequestMs = new AtomicLong(0L);
    private final AtomicBoolean cacheDirty = new AtomicBoolean(false);
    private final AtomicBoolean flushScheduled = new AtomicBoolean(false);
    private final ScheduledExecutorService diskFlushScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "osm-cache-flusher");
        t.setDaemon(true);
        return t;
    });

    public OsmOverpassTransitClient(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        loadCacheFromDisk();
    }

    @PreDestroy
    public void shutdown() {
        flushCacheIfDirty();
        diskFlushScheduler.shutdownNow();
        if (httpClient != null) {
            try {
                httpClient.close();
            } catch (Exception e) {
                log.debug("Error closing OSM HttpClient: {}", e.getMessage());
            }
        }
    }

    private HttpClient getHttpClient() {
        HttpClient client = this.httpClient;
        if (client == null) {
            synchronized (this) {
                client = this.httpClient;
                if (client == null) {
                    client = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(5))
                        .build();
                    this.httpClient = client;
                }
            }
        }
        return client;
    }

    /**
     * Pure in-memory cache lookup or deterministic fallback.
     * Guaranteed never to make an HTTP network request — used during /rank evaluation.
     */
    public NearbyBusTransitInfo lookupCachedOrFallback(double lat, double lon, double distToTargetMiles, String fallbackCorridorName) {
        if (lat != 0.0 && lon != 0.0) {
            String gridKey = String.format(Locale.ROOT, "%.3f,%.3f", lat, lon);
            NearbyBusTransitInfo cached = cache.getIfPresent(gridKey);
            if (cached != null) {
                return cached;
            }
        }
        return fallbackInfo(distToTargetMiles, fallbackCorridorName);
    }

    public NearbyBusTransitInfo getCached(double lat, double lon) {
        if (lat == 0.0 || lon == 0.0) return null;
        String gridKey = String.format(Locale.ROOT, "%.3f,%.3f", lat, lon);
        return cache.getIfPresent(gridKey);
    }

    public NearbyBusTransitInfo lookupNearbyBusStops(double lat, double lon, double distToTargetMiles, String fallbackCorridorName) {
        if (lat == 0.0 || lon == 0.0) {
            return fallbackInfo(distToTargetMiles, fallbackCorridorName);
        }

        String gridKey = String.format(Locale.ROOT, "%.3f,%.3f", lat, lon);
        NearbyBusTransitInfo cached = cache.getIfPresent(gridKey);
        if (cached != null) {
            return cached;
        }
        if (Boolean.TRUE.equals(fallbackRetryCache.getIfPresent(gridKey))) {
            return fallbackInfo(distToTargetMiles, fallbackCorridorName);
        }

        NearbyBusTransitInfo fetched = queryOverpass(lat, lon, distToTargetMiles, fallbackCorridorName);
        if (fetched != null && fetched.osmVerified()) {
            fallbackRetryCache.invalidate(gridKey);
            cache.put(gridKey, fetched);
            scheduleDebouncedCacheFlush();
            return fetched;
        }

        fallbackRetryCache.put(gridKey, Boolean.TRUE);
        return fallbackInfo(distToTargetMiles, fallbackCorridorName);
    }

    private NearbyBusTransitInfo queryOverpass(double lat, double lon, double distToTargetMiles, String fallbackCorridorName) {
        String ql = String.format(Locale.ROOT,
            "[out:json][timeout:10];" +
            "(" +
            "node(around:650,%.5f,%.5f)[\"highway\"=\"bus_stop\"];" +
            "node(around:650,%.5f,%.5f)[\"public_transport\"=\"platform\"][\"bus\"=\"yes\"];" +
            ")->.stops;" +
            ".stops out;" +
            "rel(bn.stops)[\"route\"=\"bus\"];" +
            "out tags;",
            lat, lon, lat, lon
        );
        String formBody = "data=" + URLEncoder.encode(ql, StandardCharsets.UTF_8);

        for (String endpoint : OVERPASS_ENDPOINTS) {
            long now = System.currentTimeMillis();
            long cooldownUntil = endpointCooldownUntilMs.getOrDefault(endpoint, 0L);
            if (now < cooldownUntil) {
                continue;
            }
            try {
                awaitRateLimitSlot();
                HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("User-Agent", "GlasgowPropertyAiAgent/2.0 (Local Commuter Transit Lookup)")
                    .timeout(Duration.ofSeconds(12))
                    .POST(HttpRequest.BodyPublishers.ofString(formBody))
                    .build();

                HttpResponse<String> res = getHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() == 429) {
                    endpointCooldownUntilMs.put(endpoint, System.currentTimeMillis() + 60_000L);
                    log.debug("Overpass endpoint {} rate-limited (429); backing off 60s", endpoint);
                    continue;
                }
                if (res.statusCode() == 504 || res.statusCode() == 502 || res.statusCode() == 503) {
                    endpointCooldownUntilMs.put(endpoint, System.currentTimeMillis() + 30_000L);
                    log.debug("Overpass endpoint {} returned HTTP {}; backing off 30s", endpoint, res.statusCode());
                    continue;
                }
                if (res.statusCode() != 200 || res.body() == null || res.body().isBlank()) {
                    continue;
                }

                NearbyBusTransitInfo parsed = parseOverpassResponse(res.body(), lat, lon, distToTargetMiles, fallbackCorridorName);
                if (parsed != null) {
                    return parsed;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception e) {
                log.debug("Overpass endpoint {} timed out or failed: {}", endpoint, e.getMessage());
            }
        }
        return null;
    }

    private void awaitRateLimitSlot() throws InterruptedException {
        long sleepMs = 0L;
        synchronized (nextAllowedRequestMs) {
            long now = System.currentTimeMillis();
            long allowed = Math.max(now, nextAllowedRequestMs.get());
            sleepMs = allowed - now;
            nextAllowedRequestMs.set(allowed + MIN_REQUEST_INTERVAL_MS);
        }
        if (sleepMs > 0L) {
            Thread.sleep(sleepMs);
        }
    }

    public NearbyBusTransitInfo parseOverpassResponse(
            String jsonBody,
            double lat,
            double lon,
            double distToTargetMiles,
            String fallbackCorridorName) {
        try {
            JsonNode root = objectMapper.readTree(jsonBody);
            // B4-02: Overpass returns HTTP 200 with a JSON "remark" on server-side timeout/OOM
            String remark = root.path("remark").asString("");
            if (!remark.isBlank()) {
                String remarkLower = remark.toLowerCase(Locale.ROOT);
                if (remarkLower.contains("timeout") || remarkLower.contains("timed out")
                        || remarkLower.contains("runtime error") || remarkLower.contains("memory")
                        || remarkLower.contains("rate")) {
                    log.warn("Ignoring Overpass response containing server remark '{}'", remark);
                    return null;
                }
            }

            JsonNode elements = root.path("elements");
            if (!elements.isArray()) {
                return null;
            }

            String bestNamedStop = null;
            double bestNamedDistMiles = Double.MAX_VALUE;
            double bestAnyDistMiles = Double.MAX_VALUE;
            int stopCount = 0;
            Set<String> routes = new LinkedHashSet<>();
            Set<String> operators = new LinkedHashSet<>();

            for (JsonNode el : elements) {
                String type = el.path("type").asString("");
                JsonNode tags = el.path("tags");

                if ("node".equals(type)) {
                    stopCount++;
                    double sLat = el.path("lat").asDouble(0.0);
                    double sLon = el.path("lon").asDouble(0.0);
                    double d = StationCommuteService.haversineMiles(lat, lon, sLat, sLon);

                    String name = firstNonBlank(
                        tags.path("name").asString(""),
                        tags.path("naptan:CommonName").asString(""),
                        tags.path("naptan:Street").asString("")
                    );
                    String indicator = tags.path("naptan:Indicator").asString("");
                    if (!name.isBlank() && !indicator.isBlank() && !name.toLowerCase(Locale.ROOT).contains(indicator.toLowerCase(Locale.ROOT))) {
                        name = name + " (" + indicator + ")";
                    }

                    String routeRef = tags.path("route_ref").asString("");
                    if (!routeRef.isBlank()) {
                        for (String r : routeRef.split("[;,\\s]+")) {
                            if (!r.isBlank() && routes.size() < 8) routes.add(r.trim());
                        }
                    }
                    String op = firstNonBlank(tags.path("operator").asString(""), tags.path("network").asString(""));
                    if (!op.isBlank()) operators.add(op);

                    if (d < bestAnyDistMiles) {
                        bestAnyDistMiles = d;
                    }
                    if (!name.isBlank() && d < bestNamedDistMiles) {
                        bestNamedDistMiles = d;
                        bestNamedStop = name;
                    }
                } else if ("relation".equals(type)) {
                    String ref = tags.path("ref").asString("").trim();
                    if (!ref.isBlank() && routes.size() < 8) {
                        routes.add(ref);
                    }
                    String op = firstNonBlank(tags.path("operator").asString(""), tags.path("network").asString(""));
                    if (!op.isBlank()) {
                        operators.add(op);
                    }
                }
            }

            if (stopCount == 0 && routes.isEmpty()) {
                // Valid OSM response with no remark error: rural / >650m from mapped NaPTAN bus stop
                return new NearbyBusTransitInfo(
                    true,
                    fallbackCorridorName + " Stop (>0.4 mi)",
                    0.45,
                    9,
                    0,
                    List.of(),
                    fallbackCorridorName,
                    2
                );
            }

            // Pair exact distance with the chosen stop name (never mix unnamed closer dist with farther named stop!)
            String resolvedStop = (bestNamedStop != null && !bestNamedStop.isBlank())
                ? bestNamedStop
                : fallbackCorridorName + " NaPTAN Stop";
            double pairedDistMiles = (bestNamedStop != null)
                ? bestNamedDistMiles
                : (bestAnyDistMiles < Double.MAX_VALUE ? bestAnyDistMiles : 0.25);

            double streetWalkMiles = Math.round(Math.min(0.6, pairedDistMiles * 1.22) * 100.0) / 100.0;
            int walkMins = Math.max(1, (int) Math.round(streetWalkMiles * 19.0));
            String primaryOp = operators.isEmpty() ? fallbackCorridorName : operators.iterator().next();

            int routeCount = routes.size();
            int estFreq;
            if (routeCount >= 4) {
                estFreq = distToTargetMiles <= 6.0 ? 12 : 8;
            } else if (routeCount >= 2) {
                estFreq = distToTargetMiles <= 8.0 ? 8 : 6;
            } else if (routeCount == 1) {
                estFreq = distToTargetMiles <= 8.0 ? 5 : 4;
            } else {
                estFreq = stopCount >= 4 ? 6 : (distToTargetMiles <= 8.0 ? 4 : 3);
            }

            NearbyBusTransitInfo result = new NearbyBusTransitInfo(
                true,
                resolvedStop,
                streetWalkMiles,
                walkMins,
                stopCount,
                new ArrayList<>(routes),
                primaryOp,
                estFreq
            );

            log.info("[OSM-Transit] Verified NaPTAN/OSM stops near ({}, {}): stop='{}' ({} mi, {}m walk), {} stops in 650m, routes={}, op='{}'",
                String.format(Locale.ROOT, "%.4f", lat), String.format(Locale.ROOT, "%.4f", lon),
                resolvedStop, streetWalkMiles, walkMins, stopCount, routes, primaryOp);

            return result;
        } catch (Exception e) {
            log.debug("Failed parsing Overpass JSON payload: {}", e.getMessage());
            return null;
        }
    }

    private NearbyBusTransitInfo fallbackInfo(double distToTargetMiles, String fallbackCorridorName) {
        int freq = distToTargetMiles <= 6.5 ? 5 : (distToTargetMiles <= 11.0 ? 4 : 2);
        return new NearbyBusTransitInfo(
            false,
            fallbackCorridorName + " Stop (~0.35 mi)",
            0.35,
            7,
            2,
            List.of(),
            fallbackCorridorName,
            freq
        );
    }

    private String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
    }

    private void loadCacheFromDisk() {
        try {
            if (Files.exists(CACHE_FILE)) {
                Map<String, NearbyBusTransitInfo> loaded = objectMapper.readValue(
                    CACHE_FILE.toFile(),
                    new TypeReference<Map<String, NearbyBusTransitInfo>>() {}
                );
                if (loaded != null) {
                    cache.putAll(loaded);
                    log.info("Loaded {} cached OpenStreetMap/NaPTAN bus stop lookups from {}", loaded.size(), CACHE_FILE);
                }
            }
        } catch (Exception e) {
            log.warn("Could not load OSM transit cache: {}", e.getMessage());
        }
    }

    private void scheduleDebouncedCacheFlush() {
        cacheDirty.set(true);
        if (diskFlushScheduler.isShutdown()) {
            return;
        }
        if (flushScheduled.compareAndSet(false, true)) {
            try {
                diskFlushScheduler.schedule(this::flushCacheIfDirty, 5, TimeUnit.SECONDS);
            } catch (Exception e) {
                flushScheduled.set(false);
                log.debug("Deferred OSM cache flush scheduling skipped: {}", e.getMessage());
            }
        }
    }

    private synchronized void flushCacheIfDirty() {
        flushScheduled.set(false);
        if (!cacheDirty.compareAndSet(true, false)) {
            return;
        }
        try {
            Files.createDirectories(CACHE_FILE.getParent());
            Path tmp = CACHE_FILE.resolveSibling(CACHE_FILE.getFileName() + ".tmp");
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), new TreeMap<>(cache.asMap()));
            try {
                Files.move(tmp, CACHE_FILE, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException | AccessDeniedException ex) {
                Files.move(tmp, CACHE_FILE, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            cacheDirty.set(true);
            if (!diskFlushScheduler.isShutdown() && flushScheduled.compareAndSet(false, true)) {
                try {
                    diskFlushScheduler.schedule(this::flushCacheIfDirty, 15, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    flushScheduled.set(false);
                }
            }
            log.debug("Could not persist OSM transit cache atomically: {}", e.getMessage());
        }
    }
}
