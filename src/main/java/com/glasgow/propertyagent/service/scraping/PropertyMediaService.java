package com.glasgow.propertyagent.service.scraping;

import com.glasgow.propertyagent.service.ai.WebSearchClient;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Downloads and caches property gallery images & architectural floorplans under ./data/property-images/<listingId>/.
 * Enforces SSRF public host checks, canonical directory containment, streaming 10 MB size cap,
 * Content-Type & magic-byte validation, atomic writes, and interruptible futures (B4-07).
 */
@Service
public class PropertyMediaService {

    private static final Logger log = LoggerFactory.getLogger(PropertyMediaService.class);
    private static final Path ROOT_MEDIA_DIR = Path.of("data", "property-images").toAbsolutePath().normalize();
    static final int MAX_IMAGE_BYTES = 10 * 1024 * 1024;
    static final Pattern NON_PHOTO_URL_TOKEN_PATTERN = Pattern.compile(
        "(?i)(?:^|[/._-])(epc|energy|logo|qr|qrcode|badge|watermark)(?:$|[/._-])"
    );

    private volatile HttpClient httpClient;
    private final ExecutorService downloadExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService streamTimeoutScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "media-stream-timeout");
        t.setDaemon(true);
        return t;
    });
    private final Semaphore concurrencyLimiter = new Semaphore(8);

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

        List<Future<Path>> fpFutures = new ArrayList<>();
        int fpIdx = 1;
        for (String fpUrl : uniqueFloorplans) {
            String ext = guessExtension(fpUrl);
            Path target = listingDir.resolve(String.format("floorplan-%02d.%s", fpIdx++, ext));
            fpFutures.add(downloadExecutor.submit(() -> downloadIfMissing(fpUrl, target)));
        }

        List<Future<Path>> photoFutures = new ArrayList<>();
        int photoIdx = 1;
        for (String photoUrl : uniquePhotos) {
            String ext = guessExtension(photoUrl);
            Path target = listingDir.resolve(String.format("photo-%02d.%s", photoIdx++, ext));
            photoFutures.add(downloadExecutor.submit(() -> downloadIfMissing(photoUrl, target)));
        }

        long bundleDeadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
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

    private Path downloadIfMissing(String url, Path target) {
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
                URI currentUri = URI.create(url);
                HttpResponse<InputStream> res = null;
                for (int hop = 0; hop <= 2; hop++) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new InterruptedException("Image download interrupted");
                    }
                    WebSearchClient.assertPublicHttpUri(currentUri);
                    HttpRequest req = HttpRequest.newBuilder(currentUri)
                        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                        .timeout(Duration.ofSeconds(10))
                        .GET()
                        .build();
                    res = getHttpClient().send(req, HttpResponse.BodyHandlers.ofInputStream());
                    int status = res.statusCode();
                    if (status == 301 || status == 302 || status == 307 || status == 308) {
                        res.body().close();
                        String loc = res.headers().firstValue("Location").orElse("");
                        currentUri = WebSearchClient.resolveAndValidateRedirect(currentUri, loc);
                        continue;
                    }
                    break;
                }
                if (res == null || res.statusCode() != 200) {
                    if (res != null) {
                        res.body().close();
                        log.debug("Image download unsuccessful (HTTP {}): {}", res.statusCode(), url);
                    }
                    return null;
                }
                String ct = res.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
                if (!ct.isBlank() && !ct.startsWith("image/") && !ct.startsWith("application/octet-stream")) {
                    res.body().close();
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
                    log.debug("Rejected invalid/oversized image payload (len={}) from {}", bytes == null ? -1 : bytes.length, url);
                    return null;
                }
                Path finalTarget = withExtension(target, detectImageExtension(bytes));
                tmp = Files.createTempFile(finalTarget.getParent(), "media-", ".tmp");
                Files.write(tmp, bytes);
                Files.move(tmp, finalTarget, StandardCopyOption.REPLACE_EXISTING);
                return finalTarget;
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
