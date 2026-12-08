package com.glasgow.propertyagent.service.app;

import com.glasgow.propertyagent.model.StationProfile;
import com.glasgow.propertyagent.repository.IndexedPropertyRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Admin-only background downloader and compiler for official Network Rail NTROD schedule extracts.
 * Authenticates via Basic Auth against Network Rail's CifFileAuthenticate endpoint with manual
 * redirect handling so credentials are never forwarded to pre-signed S3 storage URLs, then
 * compiles and hot-reloads {@link StationCommuteService}'s active ScotRail timetable.
 */
@Service
public class NetworkRailFeedSyncService {

    private static final Logger log = LoggerFactory.getLogger(NetworkRailFeedSyncService.class);

    public static final String DEFAULT_AUTH_BASE_URL = "https://publicdatafeeds.networkrail.co.uk/ntrod/CifFileAuthenticate";
    public static final Set<String> ALLOWED_FEED_TYPES = Set.of("CIF_HA_TOC_FULL_DAILY", "CIF_ALL_FULL_DAILY");
    public static final long MAX_FEED_BYTES = 250L * 1024L * 1024L;

    public record RailSyncStatus(
        boolean running,
        String state,
        String feedType,
        String statusMessage,
        long bytesDownloaded,
        String startedAt,
        String finishedAt,
        int propertiesUpdated,
        boolean rawFeedPresent,
        long rawFeedSizeBytes,
        String rawFeedLastModified,
        Map<String, Object> timetableSummary
    ) {}

    private final StationCommuteService stationCommuteService;
    private final IndexedPropertyRepository propertyRepository;
    private final PropertyMetadataCache metadataCache;
    private final String authBaseUrl;
    private final Path rawFeedPath;
    private final Path runtimeTimetablePath;
    private final AtomicBoolean runningLock = new AtomicBoolean(false);
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpClient httpClient = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(15))
        .build();

    private volatile String state = "IDLE";
    private volatile String activeFeedType = "CIF_HA_TOC_FULL_DAILY";
    private volatile String statusMessage = "Idle — ready to download or recompile Network Rail schedule.";
    private volatile long bytesDownloaded = 0L;
    private volatile String startedAt = "";
    private volatile String finishedAt = "";
    private volatile int propertiesUpdated = 0;

    @Autowired
    public NetworkRailFeedSyncService(
            StationCommuteService stationCommuteService,
            @Autowired(required = false) IndexedPropertyRepository propertyRepository,
            @Autowired(required = false) PropertyMetadataCache metadataCache) {
        this(
            DEFAULT_AUTH_BASE_URL,
            Path.of("data", "rail-schedule", "toc-full.gz"),
            StationCommuteService.RUNTIME_TIMETABLE_PATH,
            stationCommuteService,
            propertyRepository,
            metadataCache
        );
    }

    public NetworkRailFeedSyncService(
            String authBaseUrl,
            Path rawFeedPath,
            Path runtimeTimetablePath,
            StationCommuteService stationCommuteService,
            IndexedPropertyRepository propertyRepository,
            PropertyMetadataCache metadataCache) {
        this.authBaseUrl = (authBaseUrl == null || authBaseUrl.isBlank()) ? DEFAULT_AUTH_BASE_URL : authBaseUrl.trim();
        this.rawFeedPath = rawFeedPath != null ? rawFeedPath : Path.of("data", "rail-schedule", "toc-full.gz");
        this.runtimeTimetablePath = runtimeTimetablePath != null ? runtimeTimetablePath : StationCommuteService.RUNTIME_TIMETABLE_PATH;
        this.stationCommuteService = stationCommuteService;
        this.propertyRepository = propertyRepository;
        this.metadataCache = metadataCache;
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
        try {
            httpClient.close();
        } catch (Exception e) {
            log.debug("NetworkRailFeedSyncService client close notice: {}", e.getMessage());
        }
    }

    public RailSyncStatus getStatus() {
        boolean rawPresent = Files.isRegularFile(rawFeedPath);
        long rawSize = 0L;
        String rawMod = "";
        if (rawPresent) {
            try {
                rawSize = Files.size(rawFeedPath);
                rawMod = Files.getLastModifiedTime(rawFeedPath).toInstant().toString();
            } catch (IOException ignored) {
            }
        }
        Map<String, Object> summary = stationCommuteService != null
            ? stationCommuteService.getScotRailTimetableSummary()
            : Map.of();
        return new RailSyncStatus(
            runningLock.get(),
            state,
            activeFeedType,
            statusMessage,
            bytesDownloaded,
            startedAt,
            finishedAt,
            propertiesUpdated,
            rawPresent,
            rawSize,
            rawMod,
            summary
        );
    }

    public Optional<RailSyncStatus> startDownloadAndProcess(
            String username,
            String password,
            String feedType,
            boolean refreshPropertyCommutes) {
        String cleanUser = username != null ? username.trim() : "";
        String cleanPass = password != null ? password : "";
        if (cleanUser.isEmpty() || cleanPass.isBlank()) {
            throw new IllegalArgumentException("Network Rail username/email and password are required.");
        }
        String resolvedFeedType = resolveFeedType(feedType);

        if (!runningLock.compareAndSet(false, true)) {
            return Optional.empty();
        }

        this.activeFeedType = resolvedFeedType;
        this.state = "DOWNLOADING";
        this.statusMessage = "Connecting to Network Rail NTROD feed (" + resolvedFeedType + ")...";
        this.bytesDownloaded = 0L;
        this.propertiesUpdated = 0;
        this.startedAt = Instant.now().toString();
        this.finishedAt = "";

        executor.submit(() -> {
            try {
                downloadFeed(cleanUser, cleanPass, resolvedFeedType);
                compileAndReload(refreshPropertyCommutes);
            } catch (Throwable t) {
                log.warn("Network Rail schedule download/compile failed: {}", t.getMessage());
                this.state = "FAILED";
                this.statusMessage = sanitizeErrorMessage(t.getMessage(), cleanPass);
                this.finishedAt = Instant.now().toString();
            } finally {
                runningLock.set(false);
            }
        });
        return Optional.of(getStatus());
    }

    public Optional<RailSyncStatus> startRecompileLocalFeed(boolean refreshPropertyCommutes) {
        if (!Files.isRegularFile(rawFeedPath)) {
            throw new IllegalArgumentException("No local toc-full.gz feed found at " + rawFeedPath + ". Download a feed first.");
        }
        if (!runningLock.compareAndSet(false, true)) {
            return Optional.empty();
        }

        this.state = "COMPILING";
        this.statusMessage = "Compiling existing local NTROD schedule (" + rawFeedPath.getFileName() + ")...";
        this.bytesDownloaded = 0L;
        this.propertiesUpdated = 0;
        this.startedAt = Instant.now().toString();
        this.finishedAt = "";

        executor.submit(() -> {
            try {
                compileAndReload(refreshPropertyCommutes);
            } catch (Throwable t) {
                log.warn("Local ScotRail schedule recompile failed: {}", t.getMessage());
                this.state = "FAILED";
                this.statusMessage = t.getMessage() != null ? t.getMessage() : "Failed compiling local rail schedule.";
                this.finishedAt = Instant.now().toString();
            } finally {
                runningLock.set(false);
            }
        });
        return Optional.of(getStatus());
    }

    public int recalculateStoredPropertyCommutes() {
        if (propertyRepository == null || stationCommuteService == null) {
            return 0;
        }
        List<IndexedPropertyRepository.StationUpgradeProjection> rows = propertyRepository.findAllStationUpgradeProjections();
        int updated = 0;
        for (IndexedPropertyRepository.StationUpgradeProjection row : rows) {
            if (row == null || row.getNearestStationName() == null || row.getNearestStationName().isBlank()) {
                continue;
            }
            StationProfile station = stationCommuteService.resolveStation(row.getNearestStationName());
            if (station == null) {
                continue;
            }
            int newDoorMins = stationCommuteService.calculateDoorToCentralMins(row.getDistanceToStationMiles(), station);
            int newFastest = stationCommuteService.routeScotRail(station.stationName(), "Glasgow Central")
                .map(ScotRailJourneyRouter.RoutedJourney::fastestTotalMins)
                .filter(v -> v > 0)
                .orElse(row.getFastestTrainMins());
            if (newDoorMins != row.getEstimatedDoorToCentralMins() || newFastest != row.getFastestTrainMins()) {
                propertyRepository.updateStationFields(
                    row.getListingId(),
                    row.getNearestStationName(),
                    row.getDistanceToStationMiles(),
                    newFastest,
                    newDoorMins,
                    row.isStationFreeParking(),
                    row.getStationAccessibilityCategory()
                );
                updated++;
            }
        }
        if (updated > 0 && metadataCache != null) {
            metadataCache.clear();
        }
        return updated;
    }

    private void downloadFeed(String username, String password, String feedType) throws IOException, InterruptedException {
        URI initialUri = URI.create(authBaseUrl
            + "?type=" + URLEncoder.encode(feedType, StandardCharsets.UTF_8)
            + "&day=toc-full");
        String basicToken = Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));

        HttpRequest authReq = HttpRequest.newBuilder(initialUri)
            .header("Authorization", "Basic " + basicToken)
            .header("User-Agent", "glasgow-property-ai-agent/2.0")
            .timeout(Duration.ofSeconds(45))
            .GET()
            .build();

        HttpResponse<InputStream> response = httpClient.send(authReq, HttpResponse.BodyHandlers.ofInputStream());
        URI currentUri = initialUri;
        int redirects = 0;

        while (response.statusCode() >= 300 && response.statusCode() < 400) {
            try (InputStream ignored = response.body()) {
                // Close redirect body before following pre-signed redirect
            }
            if (++redirects > 4) {
                throw new IllegalStateException("Too many HTTP redirects from Network Rail endpoint.");
            }
            String location = response.headers().firstValue("Location").orElse("");
            if (location.isBlank()) {
                throw new IllegalStateException("Network Rail redirect missing Location header (HTTP " + response.statusCode() + ").");
            }
            URI nextUri = currentUri.resolve(location.trim());
            validateRedirectUri(nextUri);

            // Critically omit Authorization header when following redirects (e.g. to pre-signed Amazon S3 URLs)
            HttpRequest redirectReq = HttpRequest.newBuilder(nextUri)
                .header("User-Agent", "glasgow-property-ai-agent/2.0")
                .timeout(Duration.ofMinutes(3))
                .GET()
                .build();
            currentUri = nextUri;
            response = httpClient.send(redirectReq, HttpResponse.BodyHandlers.ofInputStream());
        }

        int code = response.statusCode();
        if (code == 401 || code == 403) {
            try (InputStream ignored = response.body()) {
            }
            throw new IllegalStateException(
                "Network Rail authentication failed (HTTP " + code + "). Check your email, password, and Schedule feed subscription.");
        }
        if (code < 200 || code >= 300) {
            try (InputStream ignored = response.body()) {
            }
            throw new IllegalStateException("Network Rail download failed with HTTP " + code + ".");
        }

        if (rawFeedPath.getParent() != null) {
            Files.createDirectories(rawFeedPath.getParent());
        }
        Path tmpFile = rawFeedPath.resolveSibling(rawFeedPath.getFileName() + ".tmp");
        long totalRead = 0L;
        byte[] headerMagic = new byte[2];
        int magicRead = 0;

        try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(tmpFile)) {
            byte[] buf = new byte[32_768];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("Feed download interrupted");
                }
                if (magicRead < 2) {
                    int take = Math.min(2 - magicRead, n);
                    System.arraycopy(buf, 0, headerMagic, magicRead, take);
                    magicRead += take;
                }
                totalRead += n;
                if (totalRead > MAX_FEED_BYTES) {
                    throw new IllegalStateException("Feed exceeds 250 MB safety limit — aborting download.");
                }
                out.write(buf, 0, n);
                this.bytesDownloaded = totalRead;
            }
        } catch (Throwable t) {
            Files.deleteIfExists(tmpFile);
            throw t;
        }

        if (magicRead < 2 || headerMagic[0] != (byte) 0x1f || headerMagic[1] != (byte) 0x8b) {
            Files.deleteIfExists(tmpFile);
            throw new IllegalStateException("Downloaded payload is not a valid GZIP archive (verify Network Rail feed credentials & type).");
        }
        atomicReplace(tmpFile, rawFeedPath);
    }

    private void compileAndReload(boolean refreshPropertyCommutes) throws IOException {
        this.state = "COMPILING";
        this.statusMessage = "Compiling NTROD schedule into Greater Glasgow station-to-station timetable...";
        if (runtimeTimetablePath.getParent() != null) {
            Files.createDirectories(runtimeTimetablePath.getParent());
        }
        Path tmpJson = runtimeTimetablePath.resolveSibling(runtimeTimetablePath.getFileName() + ".tmp");
        ScotRailJourneyRouter.TimetableData compiled;
        try {
            compiled = ScotRailScheduleImporter.compileTimetableUsingClasspathStations(rawFeedPath, tmpJson);
            atomicReplace(tmpJson, runtimeTimetablePath);
        } catch (Throwable t) {
            Files.deleteIfExists(tmpJson);
            throw t;
        }

        stationCommuteService.reloadScotRailTimetable(compiled, true);

        int updatedProps = 0;
        if (refreshPropertyCommutes && propertyRepository != null) {
            this.state = "UPDATING_DB";
            this.statusMessage = "Recalculating stored property commute times from updated ScotRail timetable...";
            updatedProps = recalculateStoredPropertyCommutes();
        }
        this.propertiesUpdated = updatedProps;
        this.state = "COMPLETED";
        String refDate = compiled.metadata() != null ? compiled.metadata().referenceDate() : "";
        this.statusMessage = String.format(Locale.ROOT,
            "Loaded %d ScotRail stations & %d direct links (%d weekday trains, ref %s)%s.",
            compiled.stations().size(),
            compiled.edges().size(),
            compiled.metadata() != null ? compiled.metadata().activeTrainCount() : 0,
            refDate,
            refreshPropertyCommutes ? String.format(Locale.ROOT, " • updated %d stored properties", updatedProps) : "");
        this.finishedAt = Instant.now().toString();
    }

    private void validateRedirectUri(URI nextUri) {
        String scheme = nextUri.getScheme() != null ? nextUri.getScheme().toLowerCase(Locale.ROOT) : "";
        if ("https".equals(scheme)) {
            return;
        }
        if ("http".equals(scheme) && isLoopbackAuthBaseUrl() && isLoopbackHost(nextUri.getHost())) {
            return;
        }
        throw new IllegalStateException("Blocked unsafe non-HTTPS redirect from Network Rail endpoint.");
    }

    private boolean isLoopbackAuthBaseUrl() {
        try {
            URI authUri = URI.create(authBaseUrl);
            return "http".equalsIgnoreCase(authUri.getScheme()) && isLoopbackHost(authUri.getHost());
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        if ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host) || "::1".equals(host)) {
            return true;
        }
        try {
            return InetAddress.getByName(host).isLoopbackAddress();
        } catch (Exception e) {
            return false;
        }
    }

    private static String resolveFeedType(String raw) {
        if (raw == null || raw.isBlank()) {
            return "CIF_HA_TOC_FULL_DAILY";
        }
        String clean = raw.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_FEED_TYPES.contains(clean)) {
            throw new IllegalArgumentException("Unsupported feedType '" + clean + "'. Allowed: " + ALLOWED_FEED_TYPES);
        }
        return clean;
    }

    private static void atomicReplace(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String sanitizeErrorMessage(String msg, String password) {
        if (msg == null || msg.isBlank()) {
            return "Network Rail feed sync failed.";
        }
        String sanitized = msg;
        if (password != null && !password.isBlank()) {
            sanitized = sanitized.replace(password, "***");
        }
        return sanitized;
    }
}
