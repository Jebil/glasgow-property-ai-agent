package com.glasgow.propertyagent.service.scraping;

import com.glasgow.propertyagent.service.ai.WebSearchClient;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Downloads and caches property gallery images & architectural floorplans under ./data/property-images/<listingId>/.
 * Enforces SSRF public host checks, canonical directory containment, streaming 10 MB size cap,
 * Content-Type & magic-byte validation, atomic writes, and interruptible futures (B4-07).
 */
@Slf4j
@Service
public class PropertyMediaService {

    private static final Path ROOT_MEDIA_DIR = Path.of("data", "property-images").toAbsolutePath().normalize();
    static final int MAX_IMAGE_BYTES = 10 * 1024 * 1024;
    static final Pattern NON_PHOTO_URL_TOKEN_PATTERN = Pattern.compile(
        "(?i)(?:^|[/._-])(epc|energy|logo|qr|qrcode|badge|watermark)(?:$|[/._-])"
    );
    private static final String BROWSER_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final String IMAGE_ACCEPT_HEADER =
        "image/avif,image/webp,image/apng,image/*,*/*;q=0.8";

    private volatile HttpClient httpClient;
    private final ExecutorService downloadExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService streamTimeoutScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "media-stream-timeout");
        t.setDaemon(true);
        return t;
    });
    private final Semaphore concurrencyLimiter = new Semaphore(4);
    private final ConcurrentHashMap<String, AtomicLong> hostCooldownUntilMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> hostConsecutiveBlocks = new ConcurrentHashMap<>();
    private volatile long baseThrottleBackoffMs = 3_000L;

    private static final class BundleDownloadStats {
        final AtomicInteger failedCount = new AtomicInteger(0);
        final AtomicInteger throttledCount = new AtomicInteger(0);
        final AtomicReference<String> firstFailureReason = new AtomicReference<>("");

        void recordFailure(String reason) {
            failedCount.incrementAndGet();
            if (reason != null && !reason.isBlank()) {
                firstFailureReason.compareAndSet("", reason);
            }
        }

        void recordThrottle(String reason) {
            throttledCount.incrementAndGet();
            if (reason != null && !reason.isBlank()) {
                firstFailureReason.compareAndSet("", reason);
            }
        }
    }

    public record DownloadedMediaBundle(
        String listingId,
        List<Path> floorplanFiles,
        List<Path> photoFiles,
        List<String> localFloorplanWebUrls,
        List<String> localPhotoWebUrls,
        int totalDownloadedFiles
    ) {
        public String localThumbnailWebUrl(String fallbackUrl) {
            if (listingId == null || listingId.isBlank()) {
                return fallbackUrl;
            }
            String safeId = listingId.replaceAll("[^a-zA-Z0-9_-]", "_");
            Path thumbFile = ROOT_MEDIA_DIR.resolve(safeId).resolve("photo-01-thumb.jpg");
            if (Files.exists(thumbFile) && thumbFile.toFile().length() > 200) {
                return "/property-media/" + safeId + "/photo-01-thumb.jpg";
            }
            if (localPhotoWebUrls != null && !localPhotoWebUrls.isEmpty()) {
                return localPhotoWebUrls.get(0);
            }
            return fallbackUrl;
        }
    }

    public PropertyMediaService() {
    }

    private HttpClient getHttpClient() {
        HttpClient client = this.httpClient;
        if (client == null) {
            synchronized (this) {
                client = this.httpClient;
                if (client == null) {
                    client = HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .connectTimeout(Duration.ofSeconds(10))
                        .build();
                    this.httpClient = client;
                }
            }
        }
        return client;
    }

    @PreDestroy
    public void shutdown() {
        streamTimeoutScheduler.shutdownNow();
        try {
            downloadExecutor.shutdown();
            if (!downloadExecutor.awaitTermination(3, TimeUnit.SECONDS)) {
                downloadExecutor.shutdownNow();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            downloadExecutor.shutdownNow();
        } catch (Exception e) {
            log.debug("Error closing media download executor: {}", e.getMessage());
        }
        if (httpClient != null) {
            try {
                httpClient.close();
            } catch (Exception e) {
                log.debug("Error closing media HttpClient: {}", e.getMessage());
            }
        }
    }

    public static boolean isLikelyNonPhotoUrl(String url) {
        return url != null && NON_PHOTO_URL_TOKEN_PATTERN.matcher(url).find();
    }

    public static Path resolveListingDir(String listingId) {
        if (listingId == null || listingId.isBlank() || listingId.contains("..")) {
            throw new IllegalArgumentException("Invalid listingId for media storage");
        }
        String safeId = listingId.replaceAll("[^a-zA-Z0-9_-]", "_");
        if (safeId.isBlank() || safeId.equals("_") || safeId.equals("__")) {
            throw new IllegalArgumentException("Invalid sanitized listingId for media storage");
        }
        Path candidate = ROOT_MEDIA_DIR.resolve(safeId).normalize();
        if (!candidate.startsWith(ROOT_MEDIA_DIR) || candidate.equals(ROOT_MEDIA_DIR)) {
            throw new IllegalArgumentException("Listing media path escaped root media directory: " + listingId);
        }
        return candidate;
    }

    public static boolean isValidImageMagicBytes(byte[] bytes) {
        if (bytes == null || bytes.length < 12) return false;
        // JPEG
        if ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF) {
            return true;
        }
        // PNG
        if ((bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') {
            return true;
        }
        // WEBP
        if (bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return true;
        }
        // GIF
        return bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8';
    }

    public DownloadedMediaBundle downloadAllPropertyMedia(
            String listingId,
            List<String> remoteFloorplanUrls,
            List<String> remotePhotoUrls) {

        Path listingDir = resolveListingDir(listingId);
        String safeId = listingDir.getFileName().toString();
        try {
            Files.createDirectories(listingDir);
        } catch (Exception e) {
            log.warn("Could not create media directory {}: {}", listingDir, e.getMessage());
        }

        Set<String> uniqueFloorplans = new LinkedHashSet<>();
        if (remoteFloorplanUrls != null) {
            for (String u : remoteFloorplanUrls) {
                if (u != null && u.startsWith("http")) uniqueFloorplans.add(u);
            }
        }

        Set<String> uniquePhotos = new LinkedHashSet<>();
        if (remotePhotoUrls != null) {
            for (String u : remotePhotoUrls) {
                if (u != null && u.startsWith("http") && !uniqueFloorplans.contains(u)) {
                    if (NON_PHOTO_URL_TOKEN_PATTERN.matcher(u).find()) {
                        continue;
                    }
                    uniquePhotos.add(u);
                }
            }
        }

        List<String> firstBatchHosts = new ArrayList<>();
        if (!uniqueFloorplans.isEmpty()) {
            firstBatchHosts.add(uniqueFloorplans.iterator().next());
        } else if (!uniquePhotos.isEmpty()) {
            firstBatchHosts.add(uniquePhotos.iterator().next());
        }
        if (!firstBatchHosts.isEmpty()) {
            try {
                String firstHost = extractNormalizedHost(URI.create(firstBatchHosts.get(0)));
                long remainingCooldown = getRemainingCooldownMs(firstHost);
                if (remainingCooldown > 0) {
                    log.info("Pausing {} ms before downloading media for {} due to CDN rate-limit cooldown on {}...",
                        Math.min(remainingCooldown, 30_000L), listingId, firstHost);
                    awaitHostCooldownIfNeeded(firstHost, 30_000L);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
            }
        }

        BundleDownloadStats stats = new BundleDownloadStats();
        List<Future<Path>> fpFutures = new ArrayList<>();
        int fpIdx = 1;
        for (String fpUrl : uniqueFloorplans) {
            String ext = guessExtension(fpUrl);
            Path target = listingDir.resolve(String.format("floorplan-%02d.%s", fpIdx++, ext));
            fpFutures.add(downloadExecutor.submit(() -> downloadIfMissing(fpUrl, target, stats)));
        }

        List<Future<Path>> photoFutures = new ArrayList<>();
        int photoIdx = 1;
        for (String photoUrl : uniquePhotos) {
            String ext = guessExtension(photoUrl);
            Path target = listingDir.resolve(String.format("photo-%02d.%s", photoIdx++, ext));
            photoFutures.add(downloadExecutor.submit(() -> downloadIfMissing(photoUrl, target, stats)));
        }

        long bundleDeadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        List<Path> savedFloorplans = new ArrayList<>();
        List<String> webFloorplans = new ArrayList<>();
        collectCompletedPaths(fpFutures, safeId, savedFloorplans, webFloorplans, bundleDeadlineNanos);

        List<Path> savedPhotos = new ArrayList<>();
        List<String> webPhotos = new ArrayList<>();
        collectCompletedPaths(photoFutures, safeId, savedPhotos, webPhotos, bundleDeadlineNanos);

        // Generate thumbnail from first valid downloaded photo (not strictly index 1 if photo-01 failed)
        if (!savedPhotos.isEmpty()) {
            Path thumbTarget = listingDir.resolve("photo-01-thumb.jpg");
            generateThumbnailIfMissing(savedPhotos.get(0), thumbTarget);
        }

        int total = savedFloorplans.size() + savedPhotos.size();
        int requestedTotal = uniqueFloorplans.size() + uniquePhotos.size();
        if (requestedTotal > 0 && (total == 0 || stats.throttledCount.get() > 0)) {
            String reason = stats.firstFailureReason.get();
            log.warn("Media download degraded for {}: {}/{} files saved ({} failed, {} rate-limited/blocked; first reason: {}) -> {}",
                listingId, total, requestedTotal, stats.failedCount.get(), stats.throttledCount.get(),
                (reason == null || reason.isBlank()) ? "unknown" : reason, listingDir);
        }
        log.info("Downloaded/verified {} media files for {} ({} floorplans + {} photos) -> {}",
            total, listingId, savedFloorplans.size(), savedPhotos.size(), listingDir);

        return new DownloadedMediaBundle(
            listingId,
            savedFloorplans,
            savedPhotos,
            webFloorplans,
            webPhotos,
            total
        );
    }

    private static void collectCompletedPaths(
            List<Future<Path>> futures,
            String safeId,
            List<Path> savedPaths,
            List<String> webUrls,
            long bundleDeadlineNanos) {
        for (int i = 0; i < futures.size(); i++) {
            long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(bundleDeadlineNanos - System.nanoTime()));
            try {
                Path p = futures.get(i).get(remainingMs, TimeUnit.MILLISECONDS);
                if (p != null) {
                    savedPaths.add(p);
                    webUrls.add("/property-media/" + safeId + "/" + p.getFileName().toString());
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                for (int j = i; j < futures.size(); j++) {
                    futures.get(j).cancel(true);
                }
                break;
            } catch (Exception e) {
                futures.get(i).cancel(true);
                log.debug("Media download future skipped: {}", e.getMessage());
            }
        }
    }

    public DownloadedMediaBundle loadExistingLocalMedia(String listingId) {
        Path listingDir = resolveListingDir(listingId);
        String safeId = listingDir.getFileName().toString();
        List<Path> floorplans = new ArrayList<>();
        List<Path> photos = new ArrayList<>();
        List<String> webFloorplans = new ArrayList<>();
        List<String> webPhotos = new ArrayList<>();

        if (Files.isDirectory(listingDir)) {
            try (Stream<Path> stream = Files.list(listingDir)) {
                stream.sorted().forEach(p -> {
                    String name = p.getFileName().toString();
                    if (name.contains("-thumb.") || name.endsWith(".tmp")) return;
                    if (name.startsWith("floorplan-")) {
                        floorplans.add(p);
                        webFloorplans.add("/property-media/" + safeId + "/" + name);
                    } else if (name.startsWith("photo-")) {
                        photos.add(p);
                        webPhotos.add("/property-media/" + safeId + "/" + name);
                    }
                });
            } catch (Exception e) {
                log.debug("Failed listing local media dir {}: {}", listingDir, e.getMessage());
            }
        }

        return new DownloadedMediaBundle(
            listingId,
            floorplans,
            photos,
            webFloorplans,
            webPhotos,
            floorplans.size() + photos.size()
        );
    }

    public void deleteListingMedia(String listingId) {
        Path listingDir = resolveListingDir(listingId);
        if (!Files.exists(listingDir)) return;
        try (Stream<Path> walk = Files.walk(listingDir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception e) {
                    log.debug("Could not delete media file {}: {}", p, e.getMessage());
                }
            });
        } catch (Exception e) {
            log.debug("Could not delete listing media dir {}: {}", listingDir, e.getMessage());
        }
    }

    public void deleteAllDownloadedMedia() {
        if (!Files.exists(ROOT_MEDIA_DIR)) return;
        try (Stream<Path> walk = Files.walk(ROOT_MEDIA_DIR)) {
            walk.sorted(Comparator.reverseOrder())
                .filter(p -> !p.equals(ROOT_MEDIA_DIR))
                .forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (Exception e) {
                        log.debug("Could not delete media item {}: {}", p, e.getMessage());
                    }
                });
            log.info("Cleared local downloaded media directory: {}", ROOT_MEDIA_DIR);
        } catch (Exception e) {
            log.warn("Could not clear media directory: {}", e.getMessage());
        }
    }

    public static void generateThumbnailIfMissing(Path original, Path thumbTarget) {
        if (Files.exists(thumbTarget) && thumbTarget.toFile().length() > 200) {
            return;
        }
        BufferedImage img = null;
        BufferedImage thumb = null;
        Path tmp = null;
        try {
            tmp = Files.createTempFile(thumbTarget.getParent(), "thumb-", ".tmp");
            img = decodeBoundedThumbnailSource(original);
            if (img == null) return;
            int origW = img.getWidth();
            int origH = img.getHeight();
            if (origW <= 0 || origH <= 0) return;
            int newW = Math.min(400, origW);
            int newH = origW <= 400 ? origH : Math.max(1, (int) Math.round((double) origH * (400.0 / origW)));
            thumb = new BufferedImage(newW, newH, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = thumb.createGraphics();
            try {
                g.setColor(Color.WHITE);
                g.fillRect(0, 0, newW, newH);
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.drawImage(img, 0, 0, newW, newH, null);
            } finally {
                g.dispose();
            }
            ImageIO.write(thumb, "jpg", tmp.toFile());
            Files.move(tmp, thumbTarget, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (Exception cleanupEx) { log.debug("Temp thumbnail cleanup failed: {}", cleanupEx.getMessage()); }
            }
            log.debug("Thumbnail generation skipped for {}: {}", original.getFileName(), e.getMessage());
        } finally {
            if (thumb != null) thumb.flush();
            if (img != null) img.flush();
        }
    }

    private static BufferedImage decodeBoundedThumbnailSource(Path original) throws Exception {
        try (ImageInputStream iis = ImageIO.createImageInputStream(original.toFile())) {
            if (iis == null) {
                return null;
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) {
                return null;
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int w = reader.getWidth(0);
                int h = reader.getHeight(0);
                if (w <= 0 || h <= 0 || w > 12_000 || h > 12_000 || ((long) w * h) > 64_000_000L) {
                    log.debug("Rejected oversized image dimensions ({}x{}) for thumbnail {}", w, h, original.getFileName());
                    return null;
                }
                ImageReadParam param = reader.getDefaultReadParam();
                int subsample = Math.max(1, Math.min(w / 400, h / 400));
                if (subsample > 1) {
                    param.setSourceSubsampling(subsample, subsample, 0, 0);
                }
                return reader.read(0, param);
            } finally {
                reader.dispose();
            }
        }
    }

    public static String resolveRefererForHost(String host) {
        if (host == null || host.isBlank()) {
            return null;
        }
        String lower = host.trim().toLowerCase(Locale.ROOT);
        if ("rightmove.co.uk".equals(lower) || lower.endsWith(".rightmove.co.uk")) {
            return "https://www.rightmove.co.uk/";
        }
        if ("onthemarket.com".equals(lower) || lower.endsWith(".onthemarket.com")) {
            return "https://www.onthemarket.com/";
        }
        return null;
    }

    public static long parseRetryAfterMs(String retryAfterHeader) {
        if (retryAfterHeader == null || retryAfterHeader.isBlank()) {
            return -1L;
        }
        try {
            long seconds = Long.parseLong(retryAfterHeader.trim());
            if (seconds <= 0L) {
                return -1L;
            }
            return Math.clamp(seconds * 1000L, 1_000L, 60_000L);
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    public void setBaseThrottleBackoffMsForTesting(long ms) {
        this.baseThrottleBackoffMs = Math.max(1L, ms);
    }

    public void resetThrottleStateForTesting() {
        hostCooldownUntilMs.clear();
        hostConsecutiveBlocks.clear();
    }

    public long recordHostThrottle(String host, String retryAfterHeader) {
        if (host == null || host.isBlank()) {
            return baseThrottleBackoffMs;
        }
        String key = host.trim().toLowerCase(Locale.ROOT);
        int blocks = hostConsecutiveBlocks.computeIfAbsent(key, k -> new AtomicInteger(0)).incrementAndGet();
        long retryMs = parseRetryAfterMs(retryAfterHeader);
        long exponentialMs = Math.min(60_000L, baseThrottleBackoffMs * (1L << Math.min(4, Math.max(0, blocks - 1))));
        long backoffMs = retryMs > 0 ? retryMs : exponentialMs;
        long candidateUntil = System.currentTimeMillis() + backoffMs;
        hostCooldownUntilMs.computeIfAbsent(key, k -> new AtomicLong(0L))
            .accumulateAndGet(candidateUntil, Math::max);
        return backoffMs;
    }

    public void recordHostSuccess(String host) {
        if (host == null || host.isBlank()) {
            return;
        }
        String key = host.trim().toLowerCase(Locale.ROOT);
        AtomicInteger counter = hostConsecutiveBlocks.get(key);
        if (counter != null) {
            counter.set(0);
        }
        hostCooldownUntilMs.remove(key);
    }

    public long getRemainingCooldownMs(String host) {
        if (host == null || host.isBlank()) {
            return 0L;
        }
        AtomicLong until = hostCooldownUntilMs.get(host.trim().toLowerCase(Locale.ROOT));
        if (until == null) {
            return 0L;
        }
        return Math.max(0L, until.get() - System.currentTimeMillis());
    }

    void awaitHostCooldownIfNeeded(String host, long maxWaitMs) throws InterruptedException {
        long remaining = getRemainingCooldownMs(host);
        if (remaining > 0L && maxWaitMs > 0L) {
            try {
                Thread.sleep(Math.min(remaining, maxWaitMs));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw ie;
            }
        }
    }

    private static String extractNormalizedHost(URI uri) {
        if (uri == null || uri.getHost() == null) {
            return "";
        }
        return uri.getHost().trim().toLowerCase(Locale.ROOT);
    }

    private Path downloadIfMissing(String url, Path target, BundleDownloadStats stats) {
        Path tmp = null;
        try {
            if (Files.exists(target) && Files.size(target) > 500) {
                return target;
            }
            concurrencyLimiter.acquire();
            try {
                if (Files.exists(target) && Files.size(target) > 500) {
                    return target;
                }
                for (int attempt = 0; attempt < 2; attempt++) {
                    URI currentUri = URI.create(url);
                    String requestHost = extractNormalizedHost(currentUri);
                    awaitHostCooldownIfNeeded(requestHost, 15_000L);

                    HttpResponse<InputStream> res = null;
                    for (int hop = 0; hop <= 2; hop++) {
                        if (Thread.currentThread().isInterrupted()) {
                            throw new InterruptedException("Image download interrupted");
                        }
                        WebSearchClient.assertPublicHttpUri(currentUri);
                        String hopHost = extractNormalizedHost(currentUri);
                        requestHost = hopHost;
                        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(currentUri)
                            .header("User-Agent", BROWSER_USER_AGENT)
                            .header("Accept", IMAGE_ACCEPT_HEADER)
                            .header("Accept-Language", "en-GB,en;q=0.9")
                            .timeout(Duration.ofSeconds(10))
                            .GET();
                        String referer = resolveRefererForHost(hopHost);
                        if (referer != null) {
                            reqBuilder.header("Referer", referer);
                        }
                        res = getHttpClient().send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
                        int status = res.statusCode();
                        if (status == 301 || status == 302 || status == 307 || status == 308) {
                            res.body().close();
                            String loc = res.headers().firstValue("Location").orElse("");
                            currentUri = WebSearchClient.resolveAndValidateRedirect(currentUri, loc);
                            continue;
                        }
                        break;
                    }
                    if (res == null) {
                        if (stats != null) stats.recordFailure("No HTTP response from " + requestHost);
                        return null;
                    }
                    int status = res.statusCode();
                    if (status == 429 || status == 403) {
                        String retryAfter = res.headers().firstValue("Retry-After").orElse(null);
                        res.body().close();
                        long backoffMs = recordHostThrottle(requestHost, retryAfter);
                        String reason = "HTTP " + status + " from " + requestHost;
                        if (stats != null) {
                            stats.recordThrottle(reason);
                        }
                        log.debug("Media download blocked ({}) for {}", reason, url);
                        if (status == 429 && attempt == 0 && backoffMs <= 10_000L) {
                            Thread.sleep(backoffMs);
                            continue;
                        }
                        if (stats != null) {
                            stats.recordFailure(reason);
                        }
                        return null;
                    }
                    if (status != 200) {
                        res.body().close();
                        String reason = "HTTP " + status + " from " + requestHost;
                        if (stats != null) {
                            stats.recordFailure(reason);
                        }
                        log.debug("Image download unsuccessful (HTTP {}): {}", status, url);
                        return null;
                    }
                    String ct = res.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
                    if (!ct.isBlank() && !ct.startsWith("image/") && !ct.startsWith("application/octet-stream")) {
                        res.body().close();
                        String reason = "Non-image Content-Type '" + ct + "' from " + requestHost;
                        if (ct.contains("text/html")) {
                            recordHostThrottle(requestHost, null);
                            if (stats != null) {
                                stats.recordThrottle(reason);
                            }
                        }
                        if (stats != null) {
                            stats.recordFailure(reason);
                        }
                        log.debug("Rejected non-image Content-Type '{}' for {}", ct, url);
                        return null;
                    }

                    byte[] bytes;
                    final InputStream rawBody = res.body();
                    ScheduledFuture<?> readWatchdog = streamTimeoutScheduler.schedule(() -> {
                        try {
                            rawBody.close();
                        } catch (Exception ignored) {
                        }
                    }, 15, TimeUnit.SECONDS);
                    try (InputStream in = rawBody) {
                        bytes = readBoundedBytes(in, MAX_IMAGE_BYTES);
                    } finally {
                        readWatchdog.cancel(false);
                    }
                    if (bytes == null || bytes.length <= 500 || !isValidImageMagicBytes(bytes)) {
                        String reason = "Invalid/oversized image payload (len=" + (bytes == null ? -1 : bytes.length) + ") from " + requestHost;
                        if (stats != null) {
                            stats.recordFailure(reason);
                        }
                        log.debug("Rejected invalid/oversized image payload (len={}) from {}", bytes == null ? -1 : bytes.length, url);
                        return null;
                    }
                    Path finalTarget = withExtension(target, detectImageExtension(bytes));
                    tmp = Files.createTempFile(finalTarget.getParent(), "media-", ".tmp");
                    Files.write(tmp, bytes);
                    Files.move(tmp, finalTarget, StandardCopyOption.REPLACE_EXISTING);
                    recordHostSuccess(requestHost);
                    return finalTarget;
                }
            } finally {
                concurrencyLimiter.release();
            }
        } catch (InterruptedException ie) {
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (Exception cleanupEx) { log.debug("Temp image cleanup on interrupt failed: {}", cleanupEx.getMessage()); }
            }
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (Exception cleanupEx) { log.debug("Temp image cleanup failed: {}", cleanupEx.getMessage()); }
            }
            if (stats != null) {
                stats.recordFailure(e.getClass().getSimpleName() + ": " + e.getMessage());
            }
            log.debug("Failed downloading image {} -> {}: {}", url, target.getFileName(), e.getMessage());
        }
        return null;
    }

    private static Path withExtension(Path target, String ext) {
        String name = target.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String nextName = base + "." + ext;
        return nextName.equals(name) ? target : target.resolveSibling(nextName);
    }

    private static String detectImageExtension(byte[] bytes) {
        if (bytes != null && bytes.length >= 12) {
            if ((bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') {
                return "png";
            }
            if (bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                    && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
                return "webp";
            }
            if (bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8') {
                return "gif";
            }
        }
        return "jpg";
    }

    private static byte[] readBoundedBytes(InputStream in, int maxBytes) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(32_768);
        byte[] buf = new byte[8192];
        int total = 0;
        int r;
        while ((r = in.read(buf)) != -1) {
            total += r;
            if (total > maxBytes) {
                return null;
            }
            bos.write(buf, 0, r);
        }
        return bos.toByteArray();
    }

    private String guessExtension(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.contains(".png")) return "png";
        if (lower.contains(".webp")) return "webp";
        return "jpg";
    }
}
