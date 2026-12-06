package com.glasgow.propertyagent.service.app;

import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.entity.ScrapeQueueEntity;
import com.glasgow.propertyagent.model.ExtractedPropertyMetadata;
import com.glasgow.propertyagent.model.StationProfile;
import com.glasgow.propertyagent.repository.IndexedPropertyRepository;
import com.glasgow.propertyagent.service.ai.OllamaAgentService;
import com.glasgow.propertyagent.service.ai.PropertyEmbeddingService;
import com.glasgow.propertyagent.service.ai.VisionImagePreprocessor;
import com.glasgow.propertyagent.service.scraping.OnTheMarketPortalClient;
import com.glasgow.propertyagent.service.scraping.PortalListingCandidate;
import com.glasgow.propertyagent.service.scraping.PropertyMediaService;
import com.glasgow.propertyagent.service.scraping.RightmovePortalClient;
import com.glasgow.propertyagent.service.scraping.ScrapeJobStateTracker;
import com.glasgow.propertyagent.service.scraping.ScrapeQueueService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Unified portal-agnostic ingestion, lookahead media prefetching, local LLM/Vision extraction,
 * asking-price delta sync, cross-portal deduplication, and DB persistence pipeline (REF-01, SIMP-03, B4-05).
 */
@Service
public class PropertyIngestionPipeline {

    private static final Logger log = LoggerFactory.getLogger(PropertyIngestionPipeline.class);
    private static final Pattern POSTCODE_PATTERN = Pattern.compile("\\b([A-Z]{1,2}[0-9][0-9A-Z]?\\s*[0-9][A-Z]{2})\\b", Pattern.CASE_INSENSITIVE);
    private static final int PIPELINE_QUEUE_CAPACITY = 3;

    public record DiscoveredCandidate(
        PortalListingCandidate item,
        StationCommuteService.NearestStationMatch stationMatch,
        Function<PortalListingCandidate, PortalListingCandidate.DetailEnrichment> detailFetcher,
        String corridorName,
        int corridorIdx,
        int totalCorridors,
        int humanPage
    ) {}

    public record PageCollectOutcome(
        List<DiscoveredCandidate> discovered,
        int itemsOnPage,
        int unseenInCorridorOnPage,
        int reportedTotalResults,
        int minPricedOnPage,
        int maxPricedOnPage,
        boolean reachedEnd
    ) {}

    public record PageParseOutcome(
        int newlyIndexed,
        int itemsOnPage,
        int unseenInCorridorOnPage,
        boolean reachedEnd
    ) {}

    public record PreparedListing(
        PortalListingCandidate item,
        StationCommuteService.NearestStationMatch stationMatch,
        PortalListingCandidate.DetailEnrichment detail,
        PropertyMediaService.DownloadedMediaBundle media,
        List<Path> informativePhotos,
        OsmOverpassTransitClient.NearbyBusTransitInfo busInfo,
        String corridorName,
        int corridorIdx,
        int totalCorridors,
        int humanPage,
        int queueIndex,
        int queueTotal
    ) {}

    private record PreparedReanalysis(
        int index,
        int limit,
        IndexedPropertyEntity entity,
        PortalListingCandidate.DetailEnrichment detail,
        PropertyMediaService.DownloadedMediaBundle media,
        List<Path> informativePhotos,
        String descToAnalyze
    ) {}

    private record PreloadedMedia(
        String listingId,
        PortalListingCandidate.DetailEnrichment detail,
        PropertyMediaService.DownloadedMediaBundle media
    ) {}

    private record InMemoryPriceSnapshot(
        String listingId,
        int priceGbp,
        Integer previousPriceGbp,
        String priceQualifier
    ) implements IndexedPropertyRepository.ListingPriceSnapshot {
        @Override public String getListingId() { return listingId; }
        @Override public int getPriceGbp() { return priceGbp; }
        @Override public Integer getPreviousPriceGbp() { return previousPriceGbp; }
        @Override public String getPriceQualifier() { return priceQualifier; }
    }

    private record DedupeRecord(
        String listingId,
        String address,
        String propertyType,
        int bedrooms,
        int priceGbp,
        double latitude,
        double longitude
    ) {}

    private final IndexedPropertyRepository repository;
    private final StationCommuteService stationService;
    private final OllamaAgentService ollamaAgent;
    private final PropertyMediaService mediaService;
    private final PropertyEmbeddingService embeddingService;
    private final PropertyMetadataCache metadataCache;
    private final RightmovePortalClient rightmoveClient;
    private final OnTheMarketPortalClient otmClient;
    private final ScrapeJobStateTracker stateTracker;
    private final ObjectMapper objectMapper;
    private final ExecutorService virtualIoExecutor = Executors.newThreadPerTaskExecutor(
        Thread.ofVirtual().name("bg-io-", 0).factory()
    );
    private final ExecutorService asyncEmbeddingExecutor = new ThreadPoolExecutor(
        1, 1,
        0L, TimeUnit.MILLISECONDS,
        new LinkedBlockingQueue<>(64),
        r -> {
            Thread t = new Thread(r, "bg-property-embedder");
            t.setDaemon(true);
            return t;
        },
        new ThreadPoolExecutor.AbortPolicy()
    );
    private final Queue<CompletableFuture<Void>> pendingEmbeddings = new ConcurrentLinkedQueue<>();
    private volatile PriceHistoryService priceHistoryService;
    private volatile TransactionTemplate transactionTemplate;
    private volatile ScrapeQueueService scrapeQueueService;

    @Autowired(required = false)
    public void setPriceHistoryService(PriceHistoryService priceHistoryService) {
        this.priceHistoryService = priceHistoryService;
    }

    @Autowired(required = false)
    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        this.transactionTemplate = transactionManager != null ? new TransactionTemplate(transactionManager) : null;
    }

    @Autowired(required = false)
    public void setScrapeQueueService(ScrapeQueueService scrapeQueueService) {
        this.scrapeQueueService = scrapeQueueService;
    }

    public DiscoveredCandidate hydrateQueuedCandidate(ScrapeQueueEntity row) {
        if (row == null || scrapeQueueService == null) {
            return null;
        }
        PortalListingCandidate item = scrapeQueueService.deserializeCandidate(row);
        if (item == null || item.listingId() == null || item.listingId().isBlank()) {
            scrapeQueueService.markFailed(row.getListingId(), "Malformed queued candidate JSON");
            return null;
        }
        StationCommuteService.NearestStationMatch stationMatch =
            stationService.resolveNearestStation(item.latitude(), item.longitude(), item.address());
        Function<PortalListingCandidate, PortalListingCandidate.DetailEnrichment> fetcher =
            "ONTHEMARKET".equalsIgnoreCase(row.getPortal())
                ? otmClient::fetchDetail
                : rightmoveClient::fetchDetail;
        return new DiscoveredCandidate(
            item,
            stationMatch,
            fetcher,
            row.getCorridorName() != null ? row.getCorridorName() : "",
            Math.max(1, row.getCorridorIdx()),
            Math.max(1, row.getTotalCorridors()),
            Math.max(1, row.getHumanPage())
        );
    }

    public PropertyIngestionPipeline(
            IndexedPropertyRepository repository,
            StationCommuteService stationService,
            OllamaAgentService ollamaAgent,
            PropertyMediaService mediaService,
            PropertyEmbeddingService embeddingService,
            PropertyMetadataCache metadataCache,
            RightmovePortalClient rightmoveClient,
            OnTheMarketPortalClient otmClient,
            ScrapeJobStateTracker stateTracker,
            ObjectMapper objectMapper) {
        this.repository = repository;
        this.stationService = stationService;
        this.ollamaAgent = ollamaAgent;
        this.mediaService = mediaService;
        this.embeddingService = embeddingService;
        this.metadataCache = metadataCache;
        this.rightmoveClient = rightmoveClient;
        this.otmClient = otmClient;
        this.stateTracker = stateTracker;
        this.objectMapper = objectMapper;
    }

    @PreDestroy
    public void shutdown() {
        try {
            virtualIoExecutor.shutdown();
            if (!virtualIoExecutor.awaitTermination(3, TimeUnit.SECONDS)) {
                virtualIoExecutor.shutdownNow();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            virtualIoExecutor.shutdownNow();
        } catch (Exception e) {
            log.debug("Error shutting down ingestion prefetch executor: {}", e.getMessage());
        }
        try {
            asyncEmbeddingExecutor.shutdown();
            if (!asyncEmbeddingExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                asyncEmbeddingExecutor.shutdownNow();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            asyncEmbeddingExecutor.shutdownNow();
        } catch (Exception e) {
            log.debug("Error shutting down ingestion embedding executor: {}", e.getMessage());
        }
    }

    private void submitOverviewPriceChangeAsync(String listingId, int newPriceGbp, String newQualifier) {
        if (embeddingService == null || listingId == null || listingId.isBlank() || asyncEmbeddingExecutor.isShutdown()) {
            return;
        }
        while (true) {
            CompletableFuture<Void> head = pendingEmbeddings.peek();
            if (head != null && head.isDone()) {
                pendingEmbeddings.poll();
            } else {
                break;
            }
        }
        try {
            CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
                try {
                    embeddingService.syncOverviewPriceChange(listingId, newPriceGbp, newQualifier);
                } catch (Exception embEx) {
                    log.debug("[{}] Async overview price sync skipped: {}", listingId, embEx.getMessage());
                }
            }, asyncEmbeddingExecutor);
            pendingEmbeddings.add(future);
        } catch (RejectedExecutionException rej) {
            log.debug("[{}] Overview price sync queue saturated; marking OVERVIEW stale", listingId);
            embeddingService.markOverviewEmbeddingStale(listingId);
        }
    }

    public CompletableFuture<Void> submitAsyncEmbedding(IndexedPropertyEntity entity) {
        if (embeddingService == null || entity == null || asyncEmbeddingExecutor.isShutdown()) {
            return CompletableFuture.completedFuture(null);
        }
        while (true) {
            CompletableFuture<Void> head = pendingEmbeddings.peek();
            if (head != null && head.isDone()) {
                pendingEmbeddings.poll();
            } else {
                break;
            }
        }
        final String lid = entity.getListingId();
        try {
            CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
                try {
                    embeddingService.embedProperty(entity);
                } catch (Exception embEx) {
                    log.warn("[{}] Background vector embedding generation skipped: {}", lid, embEx.getMessage());
                }
            }, asyncEmbeddingExecutor);
            pendingEmbeddings.add(future);
            return future;
        } catch (RejectedExecutionException rej) {
            log.warn("[{}] Background vector embedding queue saturated/shutting down — will be caught by batch embed pass.", lid);
            return CompletableFuture.completedFuture(null);
        }
    }

    public void awaitPendingEmbeddings() {
        CompletableFuture<Void> f;
        while ((f = pendingEmbeddings.poll()) != null) {
            try {
                f.get(30, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.debug("Background embedding wait note: {}", e.getMessage());
            }
        }
    }

    public Map<String, IndexedPropertyRepository.ListingPriceSnapshot> loadPriceSnapshotMap() {
        Map<String, IndexedPropertyRepository.ListingPriceSnapshot> map = new ConcurrentHashMap<>();
        try {
            List<IndexedPropertyRepository.ListingPriceSnapshot> rows = repository.findAllPriceSnapshots();
            if (rows != null) {
                for (IndexedPropertyRepository.ListingPriceSnapshot row : rows) {
                    if (row != null && row.getListingId() != null) {
                        map.put(row.getListingId(), row);
                    }
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed loading existing property price snapshots from PostgreSQL: " + e.getMessage(), e);
        }
        return map;
    }

    private List<DedupeRecord> loadDedupeRecords() {
        List<DedupeRecord> list = new ArrayList<>();
        try {
            List<IndexedPropertyRepository.ListingDedupeProjection> rows = repository.findAllDedupeProjections();
            if (rows != null) {
                for (IndexedPropertyRepository.ListingDedupeProjection r : rows) {
                    if (r == null || r.getListingId() == null) continue;
                    list.add(new DedupeRecord(
                        r.getListingId(),
                        r.getAddress(),
                        r.getPropertyType(),
                        r.getBedrooms(),
                        r.getPriceGbp(),
                        r.getLatitude() != null ? r.getLatitude() : 0.0,
                        r.getLongitude() != null ? r.getLongitude() : 0.0
                    ));
                }
            }
        } catch (Exception e) {
            log.debug("Cross-portal dedupe preload skipped: {}", e.getMessage());
        }
        return list;
    }

    /**
     * Checks whether a portal candidate duplicates an already-indexed listing from another portal (e.g. RM-* vs OTM-*).
     */
    public static boolean isCrossPortalDuplicate(
            PortalListingCandidate cand,
            double existingLat,
            double existingLon,
            int existingBeds,
            int existingPrice,
            String existingType,
            String existingAddress) {
        if (cand == null) return false;
        if (cand.bedrooms() > 0 && existingBeds > 0 && cand.bedrooms() != existingBeds) {
            return false;
        }
        if (cand.normalizedType() != null && existingType != null
                && !"Unknown".equalsIgnoreCase(cand.normalizedType())
                && !"Unknown".equalsIgnoreCase(existingType)
                && !cand.normalizedType().equalsIgnoreCase(existingType)) {
            return false;
        }
        if (cand.priceGbp() > 0 && existingPrice > 0) {
            int diff = Math.abs(cand.priceGbp() - existingPrice);
            double maxDelta = Math.max(5_000.0, existingPrice * 0.03);
            if (diff > maxDelta) {
                return false;
            }
        }
        if (cand.latitude() != 0.0 && cand.longitude() != 0.0 && existingLat != 0.0 && existingLon != 0.0) {
            double dist = StationCommuteService.haversineMiles(cand.latitude(), cand.longitude(), existingLat, existingLon);
            if (dist <= 0.04) {
                return addressesCompatibleAtShortDistance(cand.address(), existingAddress);
            }
            if (dist > 0.25) {
                return false;
            }
        }
        return addressesMatchForDedupe(cand.address(), existingAddress);
    }

    private static final Pattern LEADING_HOUSE_NUM_PATTERN = Pattern.compile(
        "^\\s*(?:flat\\s+[a-z0-9/]+\\s*,?\\s*)?(\\d+[a-z]?)\\b",
        Pattern.CASE_INSENSITIVE
    );
    private static final Set<String> STREET_STOP_WORDS = Set.of(
        "road", "street", "avenue", "drive", "lane", "place", "court", "gardens",
        "terrace", "crescent", "close", "way", "view", "glasgow", "scotland", "flat", "north", "south", "east", "west"
    );

    private static boolean addressesCompatibleAtShortDistance(String a, String b) {
        if (a == null || b == null || a.isBlank() || b.isBlank()) {
            return false;
        }
        Matcher mA = LEADING_HOUSE_NUM_PATTERN.matcher(a.trim());
        Matcher mB = LEADING_HOUSE_NUM_PATTERN.matcher(b.trim());
        if (mA.find() && mB.find() && !mA.group(1).equalsIgnoreCase(mB.group(1))) {
            return false;
        }
        if (addressesMatchForDedupe(a, b)) {
            return true;
        }
        String pcA = extractNormalizedPostcode(a);
        String pcB = extractNormalizedPostcode(b);
        if (pcA != null && pcA.equals(pcB)) {
            return true;
        }
        Set<String> tokensA = streetTokens(a);
        Set<String> tokensB = streetTokens(b);
        for (String tok : tokensA) {
            if (tokensB.contains(tok)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> streetTokens(String addr) {
        Set<String> out = new HashSet<>();
        for (String tok : normalizeStreetAddress(addr).split("[^a-z]+")) {
            if (tok.length() >= 3 && !STREET_STOP_WORDS.contains(tok)) {
                out.add(tok);
            }
        }
        return out;
    }

    private static boolean addressesMatchForDedupe(String a, String b) {
        if (a == null || b == null || a.isBlank() || b.isBlank()) return false;
        String na = normalizeStreetAddress(a);
        String nb = normalizeStreetAddress(b);
        if (na.length() >= 8 && na.equals(nb)) {
            return true;
        }
        String pcA = extractNormalizedPostcode(a);
        String pcB = extractNormalizedPostcode(b);
        if (pcA != null && pcA.equals(pcB)) {
            String streetA = firstStreetSegment(na);
            String streetB = firstStreetSegment(nb);
            return !streetA.isBlank() && (streetA.equals(streetB) || streetA.contains(streetB) || streetB.contains(streetA));
        }
        return false;
    }

    private static String normalizeStreetAddress(String raw) {
        return raw.toLowerCase(Locale.ROOT)
            .replaceAll("[^a-z0-9\\s,]", " ")
            .replaceAll("\\s+", " ")
            .trim();
    }

    private static String extractNormalizedPostcode(String raw) {
        Matcher m = POSTCODE_PATTERN.matcher(raw);
        if (m.find()) {
            return m.group(1).replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
        }
        return null;
    }

    private static String firstStreetSegment(String norm) {
        int comma = norm.indexOf(',');
        String seg = comma > 0 ? norm.substring(0, comma) : norm;
        return seg.trim();
    }

    /**
     * IMP-05 / B4-05: Syncs asking-price reductions, increases, or qualifier changes
     * while preserving historical priceChangedAt on qualifier-only updates.
     */
    public void syncExistingListingDelta(
            String listingId,
            int currentPriceGbp,
            String currentQualifier,
            Map<String, IndexedPropertyRepository.ListingPriceSnapshot> existingSnapshots) {
        syncExistingListingDelta(listingId, currentPriceGbp, currentQualifier, existingSnapshots, null);
    }

    public void syncExistingListingDelta(
            String listingId,
            int currentPriceGbp,
            String currentQualifier,
            Map<String, IndexedPropertyRepository.ListingPriceSnapshot> existingSnapshots,
            List<String> unchangedIdsCollector) {
        stateTracker.incrementSkippedExisting();
        IndexedPropertyRepository.ListingPriceSnapshot snap = existingSnapshots.get(listingId);
        if (snap == null) return;

        Instant now = Instant.now();
        String normNewQual = (currentQualifier == null || currentQualifier.isBlank()) ? snap.getPriceQualifier() : currentQualifier.trim();
        String normOldQual = snap.getPriceQualifier() == null ? "" : snap.getPriceQualifier().trim();

        boolean priceChanged = currentPriceGbp > 0 && currentPriceGbp != snap.getPriceGbp();
        boolean qualChanged = normNewQual != null && !normNewQual.isBlank() && !normNewQual.equalsIgnoreCase(normOldQual);

        try {
            if (priceChanged) {
                Integer prevToStore;
                if (currentPriceGbp < snap.getPriceGbp()) {
                    prevToStore = (snap.getPreviousPriceGbp() != null && snap.getPreviousPriceGbp() > snap.getPriceGbp())
                        ? snap.getPreviousPriceGbp()
                        : snap.getPriceGbp();
                } else {
                    prevToStore = (snap.getPreviousPriceGbp() != null && snap.getPreviousPriceGbp() > currentPriceGbp)
                        ? snap.getPreviousPriceGbp()
                        : null;
                }
                String safeQual = safeTruncate(normNewQual, 64);
                Runnable writeTx = () -> {
                    repository.updateListingPriceChange(listingId, prevToStore, currentPriceGbp, safeQual, now, now);
                    if (priceHistoryService != null) {
                        priceHistoryService.recordPriceChange(listingId, currentPriceGbp, snap.getPriceGbp(), normNewQual, now);
                    }
                };
                if (transactionTemplate != null) {
                    transactionTemplate.executeWithoutResult(status -> writeTx.run());
                } else {
                    writeTx.run();
                }
                existingSnapshots.put(listingId, new InMemoryPriceSnapshot(listingId, currentPriceGbp, prevToStore, normNewQual));
                if (metadataCache != null) {
                    metadataCache.invalidateSuggestions();
                }
                submitOverviewPriceChangeAsync(listingId, currentPriceGbp, normNewQual);
                stateTracker.incrementPriceChangesDetected();
                log.info("[{}] Synced asking-price change: £{} -> £{} ({})", listingId, snap.getPriceGbp(), currentPriceGbp, normNewQual);
            } else if (qualChanged) {
                String safeQual = safeTruncate(normNewQual, 64);
                Runnable writeTx = () -> {
                    repository.updateListingQualifierOnly(listingId, safeQual, now);
                    if (priceHistoryService != null) {
                        priceHistoryService.recordQualifierChange(listingId, snap.getPriceGbp(), normNewQual, now);
                    }
                };
                if (transactionTemplate != null) {
                    transactionTemplate.executeWithoutResult(status -> writeTx.run());
                } else {
                    writeTx.run();
                }
                existingSnapshots.put(listingId, new InMemoryPriceSnapshot(listingId, snap.getPriceGbp(), snap.getPreviousPriceGbp(), normNewQual));
                if (metadataCache != null) {
                    metadataCache.invalidateSuggestions();
                }
                submitOverviewPriceChangeAsync(listingId, snap.getPriceGbp(), normNewQual);
                stateTracker.incrementPriceChangesDetected();
                log.info("[{}] Synced price qualifier change: '{}' -> '{}'", listingId, normOldQual, normNewQual);
            } else if (unchangedIdsCollector != null) {
                unchangedIdsCollector.add(listingId);
            } else {
                repository.touchLastSeen(listingId, now);
            }
        } catch (Exception e) {
            log.debug("[{}] Price delta sync skipped: {}", listingId, e.getMessage());
        }
    }

    public ScrapePipeline openScrapePipeline(
            String centerLocation,
            double maxRadiusMiles,
            Map<String, IndexedPropertyRepository.ListingPriceSnapshot> existingSnapshots,
            Set<String> allowedTypes) {
        return new ScrapePipeline(centerLocation, maxRadiusMiles, existingSnapshots, allowedTypes);
    }

    /**
     * Bounded 4-stage producer-consumer ingestion pipeline separating I/O + OSM bus resolution + photo pre-filtering
     * from single-stream GPU Vision and async CPU embeddings (eliminating inter-listing & page-boundary stalls).
     */
    public final class ScrapePipeline {

        private final String centerLocation;
        private final double maxRadiusMiles;
        private final Map<String, IndexedPropertyRepository.ListingPriceSnapshot> existingSnapshots;
        private final Set<String> allowedTypes;
        private final BlockingQueue<PreparedListing> readyQueue = new ArrayBlockingQueue<>(PIPELINE_QUEUE_CAPACITY);
        private final AtomicBoolean producerDone = new AtomicBoolean(false);
        private final AtomicBoolean consumerStopped = new AtomicBoolean(false);
        private final AtomicReference<Throwable> producerError = new AtomicReference<>();
        private final Set<String> savedListingIds = ConcurrentHashMap.newKeySet();
        private final Map<Integer, List<DedupeRecord>> dedupeBuckets = new ConcurrentHashMap<>();
        private final double[] glasgowCentralCoords;

        private ScrapePipeline(
                String centerLocation,
                double maxRadiusMiles,
                Map<String, IndexedPropertyRepository.ListingPriceSnapshot> existingSnapshots,
                Set<String> allowedTypes) {
            this.centerLocation = centerLocation;
            this.maxRadiusMiles = maxRadiusMiles;
            this.existingSnapshots = existingSnapshots != null ? existingSnapshots : new ConcurrentHashMap<>();
            this.allowedTypes = allowedTypes;
            this.glasgowCentralCoords = stationService != null
                ? stationService.resolveCenterCoordinates("Glasgow Central")
                : new double[]{55.8591, -4.2581};
            for (DedupeRecord rec : loadDedupeRecords()) {
                dedupeBuckets.computeIfAbsent(Math.max(0, rec.bedrooms()), k -> new CopyOnWriteArrayList<>()).add(rec);
            }
        }

        private void registerDedupeRecord(DedupeRecord rec) {
            dedupeBuckets.computeIfAbsent(Math.max(0, rec.bedrooms()), k -> new CopyOnWriteArrayList<>()).add(rec);
        }

        private void removeDedupeRecord(String listingId, int bedrooms) {
            if (listingId == null) return;
            List<DedupeRecord> bucket = dedupeBuckets.get(Math.max(0, bedrooms));
            if (bucket != null) {
                bucket.removeIf(r -> listingId.equals(r.listingId()));
            }
        }

        private boolean isCancelled() {
            return (stateTracker != null && stateTracker.isCancelRequested()) || Thread.currentThread().isInterrupted();
        }

        public void markProducerDone() {
            producerDone.set(true);
        }

        public void markProducerFailed(Throwable error) {
            producerError.set(error);
            producerDone.set(true);
        }

        public Throwable getProducerError() {
            return producerError.get();
        }

        public PageCollectOutcome collectPageCandidates(
                PortalListingCandidate.PageCards pageCards,
                Function<PortalListingCandidate, PortalListingCandidate.DetailEnrichment> detailFetcher,
                Set<String> seenIdsInCorridor,
                Set<String> seenIdsInJob,
                String corridorName,
                int corridorIdx,
                int totalCorridors,
                int humanPage,
                int maxPagesCap) {
            List<PortalListingCandidate> items = pageCards != null ? pageCards.candidates() : null;
            if (items == null || items.isEmpty()) {
                return new PageCollectOutcome(List.of(), 0, 0, pageCards != null ? pageCards.totalResults() : 0, 0, 0, true);
            }

            List<DiscoveredCandidate> discovered = new ArrayList<>();
            int itemsOnPage = items.size();
            int unseenInCorridor = 0;
            int minPriced = 0;
            int maxPriced = 0;
            List<String> unchangedLastSeenIds = new ArrayList<>();

            int estPages = 0;
            if (pageCards.exactTotalPages() > 0) {
                estPages = Math.min(maxPagesCap, pageCards.exactTotalPages());
            } else if (pageCards.totalResults() > 0) {
                estPages = Math.min(maxPagesCap, Math.max(humanPage, (int) Math.ceil((double) pageCards.totalResults() / Math.max(1, pageCards.pageSize()))));
            }
            if (estPages > 0 && stateTracker != null) {
                stateTracker.updateEstimatedMaxPages(corridorName, corridorIdx, totalCorridors, humanPage, estPages);
            }

            for (PortalListingCandidate item : items) {
                if (isCancelled()) {
                    log.info("Cancellation requested while discovering corridor '{}' page {}", corridorName, humanPage);
                    break;
                }
                if (item.priceGbp() > 0) {
                    minPriced = (minPriced == 0) ? item.priceGbp() : Math.min(minPriced, item.priceGbp());
                    maxPriced = Math.max(maxPriced, item.priceGbp());
                }

                try {
                    if (item.rawId() == null || item.rawId().isBlank()) continue;

                    if (!seenIdsInCorridor.add(item.rawId())) {
                        continue;
                    }
                    unseenInCorridor++;

                    String listingId = item.listingId();
                    if (!seenIdsInJob.add(listingId)) {
                        continue;
                    }

                    if (existingSnapshots.containsKey(listingId)) {
                        syncExistingListingDelta(listingId, item.priceGbp(), item.priceQualifier(), existingSnapshots, unchangedLastSeenIds);
                        continue;
                    }

                    if (isDuplicateInBuckets(item, listingId)) {
                        continue;
                    }

                    if (allowedTypes != null && !allowedTypes.isEmpty() && allowedTypes.size() < 5) {
                        if (!allowedTypes.contains(item.normalizedType()) && !"Unknown".equalsIgnoreCase(item.normalizedType())) {
                            continue;
                        }
                    }

                    if (item.priceGbp() <= 0) {
                        if (stateTracker != null) stateTracker.incrementFailedItems();
                        log.info("Skipping unpriced/POA {} listing {} ({}) on corridor '{}' page {}",
                            item.portal(), listingId, item.address(), corridorName, humanPage);
                        continue;
                    }

                    StationCommuteService.NearestStationMatch stationMatch =
                        stationService.resolveNearestStation(item.latitude(), item.longitude(), item.address());

                    double distFromTarget = (item.latitude() != 0.0 && item.longitude() != 0.0)
                        ? stationService.calculateDistanceFromCenterMiles(centerLocation, item.latitude(), item.longitude())
                        : stationMatch.distanceFromCentralMiles();
                    if (distFromTarget > maxRadiusMiles) {
                        continue;
                    }

                    registerDedupeRecord(new DedupeRecord(
                        listingId, item.address(), item.normalizedType(),
                        item.bedrooms(), item.priceGbp(), item.latitude(), item.longitude()
                    ));
                    discovered.add(new DiscoveredCandidate(
                        item, stationMatch, detailFetcher,
                        corridorName, corridorIdx, totalCorridors, humanPage
                    ));
                } catch (Exception itemEx) {
                    if (stateTracker != null) stateTracker.incrementFailedItems();
                    log.warn("Skipping malformed {} listing item (id={}) on corridor '{}' page {}: {}",
                        item.portal(), item.rawId(), corridorName, humanPage, itemEx.getMessage());
                }
            }

            flushUnchangedLastSeen(unchangedLastSeenIds);

            boolean reachedExactTotal = pageCards.exactTotalPages() > 0 && humanPage >= pageCards.exactTotalPages();
            boolean trailingFeaturedOnly = unseenInCorridor <= 1 && itemsOnPage <= 2 && estPages > 0 && humanPage > estPages;
            boolean reachedEnd = (unseenInCorridor == 0) || reachedExactTotal || trailingFeaturedOnly || (humanPage >= maxPagesCap);
            return new PageCollectOutcome(discovered, itemsOnPage, unseenInCorridor, pageCards.totalResults(), minPriced, maxPriced, reachedEnd);
        }

        public boolean prepareAndEnqueueCandidate(DiscoveredCandidate candidate, int queueIndexOneBased, int queueTotal) {
            if (candidate == null || isCancelled() || consumerStopped.get()) {
                return false;
            }
            PortalListingCandidate item = candidate.item();
            String listingId = item.listingId();
            StationCommuteService.NearestStationMatch stationMatch = candidate.stationMatch();
            String activeMediaListingId = null;
            if (scrapeQueueService != null) {
                scrapeQueueService.markInProgress(listingId);
            }
            try {
                CompletableFuture<OsmOverpassTransitClient.NearbyBusTransitInfo> busFuture = CompletableFuture.supplyAsync(
                    () -> stationService.resolveBusInfo(
                        item.latitude(),
                        item.longitude(),
                        stationMatch.distanceFromCentralMiles(),
                        item.address(),
                        stationMatch.station().stationName()
                    ),
                    virtualIoExecutor
                );

                PortalListingCandidate.DetailEnrichment detail = candidate.detailFetcher() != null
                    ? candidate.detailFetcher().apply(item)
                    : null;
                if (detail == null) {
                    detail = new PortalListingCandidate.DetailEnrichment("", item.coverImgUrl(), List.of(), List.of(), List.of());
                }
                PropertyMediaService.DownloadedMediaBundle media = mediaService != null
                    ? mediaService.downloadAllPropertyMedia(listingId, detail.floorplanUrls(), detail.galleryImageUrls())
                    : new PropertyMediaService.DownloadedMediaBundle(listingId, List.of(), List.of(), List.of(), List.of(), 0);
                activeMediaListingId = listingId;
                List<Path> informativePhotos = VisionImagePreprocessor.filterInformativePhotos(media.photoFiles(), 0);

                OsmOverpassTransitClient.NearbyBusTransitInfo busInfo = null;
                try {
                    busInfo = busFuture.join();
                } catch (Exception busEx) {
                    log.debug("Async bus lookup skipped for {}: {}", listingId, busEx.getMessage());
                }

                if (isCancelled() || consumerStopped.get()) {
                    if (scrapeQueueService != null) {
                        scrapeQueueService.resetToQueued(listingId);
                    }
                    removeDedupeRecord(listingId, item.bedrooms());
                    cleanupUnpersistedMedia(listingId);
                    activeMediaListingId = null;
                    return false;
                }

                PreparedListing prepared = new PreparedListing(
                    item, stationMatch, detail, media, informativePhotos, busInfo,
                    candidate.corridorName(), candidate.corridorIdx(), candidate.totalCorridors(), candidate.humanPage(),
                    queueIndexOneBased, queueTotal
                );

                boolean offered = false;
                while (!isCancelled() && !consumerStopped.get()) {
                    if (readyQueue.offer(prepared, 200, TimeUnit.MILLISECONDS)) {
                        offered = true;
                        break;
                    }
                }
                if (!offered) {
                    if (scrapeQueueService != null) {
                        scrapeQueueService.resetToQueued(listingId);
                    }
                    removeDedupeRecord(listingId, item.bedrooms());
                    cleanupUnpersistedMedia(listingId);
                    activeMediaListingId = null;
                    return false;
                }
                activeMediaListingId = null;
                return true;
            } catch (InterruptedException ie) {
                if (scrapeQueueService != null) {
                    scrapeQueueService.resetToQueued(listingId);
                }
                removeDedupeRecord(listingId, item.bedrooms());
                cleanupUnpersistedMedia(activeMediaListingId != null ? activeMediaListingId : listingId);
                Thread.currentThread().interrupt();
                return false;
            } catch (Exception itemEx) {
                if (scrapeQueueService != null) {
                    scrapeQueueService.markFailed(listingId, itemEx.getMessage());
                }
                removeDedupeRecord(listingId, item.bedrooms());
                cleanupUnpersistedMedia(activeMediaListingId != null ? activeMediaListingId : listingId);
                if (stateTracker != null) stateTracker.incrementFailedItems();
                log.warn("Skipping malformed {} listing item (id={}) on corridor '{}' page {}: {}",
                    item.portal(), item.rawId(), candidate.corridorName(), candidate.humanPage(), itemEx.getMessage());
                return false;
            }
        }

        private boolean isDuplicateInBuckets(PortalListingCandidate item, String listingId) {
            String portalPrefix = listingId.startsWith("RM-") ? "RM-" : (listingId.startsWith("OTM-") ? "OTM-" : "");
            Iterable<Integer> bucketKeys = item.bedrooms() > 0
                ? List.of(item.bedrooms(), 0)
                : dedupeBuckets.keySet();
            for (Integer bKey : bucketKeys) {
                List<DedupeRecord> recs = dedupeBuckets.get(bKey);
                if (recs == null) continue;
                for (DedupeRecord rec : recs) {
                    if (!portalPrefix.isEmpty() && rec.listingId().startsWith(portalPrefix)) {
                        continue;
                    }
                    if (isCrossPortalDuplicate(item, rec.latitude(), rec.longitude(), rec.bedrooms(), rec.priceGbp(), rec.propertyType(), rec.address())) {
                        log.debug("Skipping cross-portal duplicate {} (matches indexed {})", listingId, rec.listingId());
                        return true;
                    }
                }
            }
            return false;
        }

        private void flushUnchangedLastSeen(List<String> unchangedLastSeenIds) {
            if (unchangedLastSeenIds.isEmpty()) {
                return;
            }
            Instant now = Instant.now();
            try {
                repository.touchLastSeenBatch(unchangedLastSeenIds, now);
            } catch (Exception batchEx) {
                for (String lid : unchangedLastSeenIds) {
                    try {
                        repository.touchLastSeen(lid, now);
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        public PageParseOutcome producePageCandidates(
                PortalListingCandidate.PageCards pageCards,
                Function<PortalListingCandidate, PortalListingCandidate.DetailEnrichment> detailFetcher,
                Set<String> seenIdsInCorridor,
                Set<String> seenIdsInJob,
                String corridorName,
                int corridorIdx,
                int totalCorridors,
                int humanPage,
                int maxPagesCap) {
            List<PortalListingCandidate> items = pageCards != null ? pageCards.candidates() : null;
            if (items == null || items.isEmpty()) {
                return new PageParseOutcome(0, 0, 0, true);
            }

            int enqueued = 0;
            int itemsOnPage = items.size();
            int unseenInCorridor = 0;
            List<String> unchangedLastSeenIds = new ArrayList<>();

            int estPages = 0;
            if (pageCards.exactTotalPages() > 0) {
                estPages = Math.min(maxPagesCap, pageCards.exactTotalPages());
            } else if (pageCards.totalResults() > 0) {
                estPages = Math.min(maxPagesCap, Math.max(humanPage, (int) Math.ceil((double) pageCards.totalResults() / Math.max(1, pageCards.pageSize()))));
            }
            if (estPages > 0 && stateTracker != null) {
                stateTracker.updateEstimatedMaxPages(corridorName, corridorIdx, totalCorridors, humanPage, estPages);
            }

            for (PortalListingCandidate item : items) {
                if (isCancelled()) {
                    log.info("Cancellation requested while preparing corridor '{}' page {}", corridorName, humanPage);
                    break;
                }

                String activeMediaListingId = null;
                try {
                    if (item.rawId() == null || item.rawId().isBlank()) continue;

                    if (!seenIdsInCorridor.add(item.rawId())) {
                        continue;
                    }
                    unseenInCorridor++;

                    String listingId = item.listingId();
                    if (!seenIdsInJob.add(listingId)) {
                        continue;
                    }

                    if (existingSnapshots.containsKey(listingId)) {
                        syncExistingListingDelta(listingId, item.priceGbp(), item.priceQualifier(), existingSnapshots, unchangedLastSeenIds);
                        continue;
                    }

                    if (isDuplicateInBuckets(item, listingId)) {
                        continue;
                    }

                    if (allowedTypes != null && !allowedTypes.isEmpty() && allowedTypes.size() < 5) {
                        if (!allowedTypes.contains(item.normalizedType()) && !"Unknown".equalsIgnoreCase(item.normalizedType())) {
                            continue;
                        }
                    }

                    if (item.priceGbp() <= 0) {
                        if (stateTracker != null) stateTracker.incrementFailedItems();
                        log.info("Skipping unpriced/POA {} listing {} ({}) on corridor '{}' page {}",
                            item.portal(), listingId, item.address(), corridorName, humanPage);
                        continue;
                    }

                    StationCommuteService.NearestStationMatch stationMatch =
                        stationService.resolveNearestStation(item.latitude(), item.longitude(), item.address());

                    double distFromTarget = (item.latitude() != 0.0 && item.longitude() != 0.0)
                        ? stationService.calculateDistanceFromCenterMiles(centerLocation, item.latitude(), item.longitude())
                        : stationMatch.distanceFromCentralMiles();
                    if (distFromTarget > maxRadiusMiles) {
                        continue;
                    }

                    CompletableFuture<OsmOverpassTransitClient.NearbyBusTransitInfo> busFuture = CompletableFuture.supplyAsync(
                        () -> stationService.resolveBusInfo(
                            item.latitude(),
                            item.longitude(),
                            stationMatch.distanceFromCentralMiles(),
                            item.address(),
                            stationMatch.station().stationName()
                        ),
                        virtualIoExecutor
                    );

                    PortalListingCandidate.DetailEnrichment detail = detailFetcher.apply(item);
                    if (detail == null) {
                        detail = new PortalListingCandidate.DetailEnrichment("", item.coverImgUrl(), List.of(), List.of(), List.of());
                    }
                    PropertyMediaService.DownloadedMediaBundle media = mediaService != null
                        ? mediaService.downloadAllPropertyMedia(listingId, detail.floorplanUrls(), detail.galleryImageUrls())
                        : new PropertyMediaService.DownloadedMediaBundle(listingId, List.of(), List.of(), List.of(), List.of(), 0);
                    activeMediaListingId = listingId;
                    List<Path> informativePhotos = VisionImagePreprocessor.filterInformativePhotos(media.photoFiles(), 0);

                    OsmOverpassTransitClient.NearbyBusTransitInfo busInfo = null;
                    try {
                        busInfo = busFuture.join();
                    } catch (Exception busEx) {
                        log.debug("Async bus lookup skipped for {}: {}", listingId, busEx.getMessage());
                    }

                    if (isCancelled()) {
                        cleanupUnpersistedMedia(listingId);
                        activeMediaListingId = null;
                        break;
                    }

                    PreparedListing prepared = new PreparedListing(
                        item, stationMatch, detail, media, informativePhotos, busInfo,
                        corridorName, corridorIdx, totalCorridors, humanPage, 0, 0
                    );

                    DedupeRecord tentativeRec = new DedupeRecord(
                        listingId, item.address(), item.normalizedType(),
                        item.bedrooms(), item.priceGbp(), item.latitude(), item.longitude()
                    );
                    registerDedupeRecord(tentativeRec);
                    boolean offered = false;
                    while (!isCancelled() && !consumerStopped.get()) {
                        if (readyQueue.offer(prepared, 200, TimeUnit.MILLISECONDS)) {
                            offered = true;
                            break;
                        }
                    }
                    if (!offered) {
                        removeDedupeRecord(listingId, item.bedrooms());
                        cleanupUnpersistedMedia(listingId);
                        activeMediaListingId = null;
                        break;
                    }
                    activeMediaListingId = null;
                    enqueued++;
                } catch (InterruptedException ie) {
                    cleanupUnpersistedMedia(activeMediaListingId);
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception itemEx) {
                    cleanupUnpersistedMedia(activeMediaListingId);
                    if (stateTracker != null) stateTracker.incrementFailedItems();
                    log.warn("Skipping malformed {} listing item (id={}) on corridor '{}' page {}: {}",
                        item.portal(), item.rawId(), corridorName, humanPage, itemEx.getMessage());
                }
            }

            flushUnchangedLastSeen(unchangedLastSeenIds);

            boolean reachedExactTotal = pageCards.exactTotalPages() > 0 && humanPage >= pageCards.exactTotalPages();
            boolean trailingFeaturedOnly = unseenInCorridor <= 1 && itemsOnPage <= 2 && estPages > 0 && humanPage > estPages;
            boolean reachedEnd = (unseenInCorridor == 0) || reachedExactTotal || trailingFeaturedOnly || (humanPage >= maxPagesCap);
            return new PageParseOutcome(enqueued, itemsOnPage, unseenInCorridor, reachedEnd);
        }

        public int consumeUntilDone() {
            int savedCount = 0;
            try {
                while (!isCancelled() && (!producerDone.get() || !readyQueue.isEmpty())) {
                    PreparedListing work;
                    try {
                        work = readyQueue.poll(200, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    if (work == null) {
                        continue;
                    }

                    PortalListingCandidate item = work.item();
                    String listingId = item.listingId();
                    try {
                        PortalListingCandidate.DetailEnrichment detail = work.detail();
                        PropertyMediaService.DownloadedMediaBundle media = work.media();
                        List<Path> informativePhotos = work.informativePhotos();
                        StationCommuteService.NearestStationMatch stationMatch = work.stationMatch();

                        List<String> featuresList = new ArrayList<>(item.keyFeatures());
                        for (String ef : detail.extraFeatures()) {
                            if (!featuresList.contains(ef)) {
                                featuresList.add(ef);
                            }
                        }

                        String combinedDescription = buildCombinedDescription(item, detail.fullDescription(), featuresList);
                        int selectedMediaCount = media.floorplanFiles().size() + informativePhotos.size();
                        if (stateTracker != null) {
                            if (work.queueTotal() > 0) {
                                stateTracker.updateQueuedListingStart(
                                    work.queueIndex(),
                                    work.queueTotal(),
                                    listingId,
                                    item.address(),
                                    work.corridorName(),
                                    "Phase 2/2 — Running Vision/LLM on " + selectedMediaCount
                                        + " photos & floorplans for " + listingId
                                        + " (" + work.queueIndex() + "/" + work.queueTotal() + ")..."
                                );
                            } else {
                                stateTracker.updateListingStart(
                                    listingId,
                                    item.address(),
                                    work.humanPage(),
                                    "Running Ollama Vision on " + selectedMediaCount + " photos & floorplans for " + listingId + "..."
                                );
                            }
                            stateTracker.updateMediaProgress(0, selectedMediaCount,
                                "Analyzing " + selectedMediaCount + " floorplans & gallery photos on local Ollama...");
                        }

                        OllamaAgentService.LlmExtractionResult extraction = ollamaAgent.withExtractionCancellation(
                            this::isCancelled,
                            () -> ollamaAgent.extractMetadataWithTranscript(
                                listingId,
                                combinedDescription + " " + String.join(" ", featuresList),
                                media,
                                informativePhotos,
                                stateTracker != null ? stateTracker::updateMediaProgress : null
                            )
                        );
                        if (isCancelled() || Thread.currentThread().isInterrupted()) {
                            if (scrapeQueueService != null) {
                                scrapeQueueService.resetToQueued(listingId);
                            }
                            cleanupUnpersistedMedia(listingId);
                            break;
                        }

                        ExtractedPropertyMetadata metadata = assembleMetadata(extraction.metadata(), featuresList, item.bathrooms());

                        StationProfile station = stationMatch.station();
                        double distStation = stationMatch.distanceToStationMiles();

                        IndexedPropertyEntity entity = new IndexedPropertyEntity();
                        final String persistedId = safeTruncate(listingId, 64);
                        entity.setListingId(persistedId);
                        entity.setTitle(safeTruncate(item.bedrooms() + " Bed " + item.normalizedType() + " — " + item.address(), 255));
                        entity.setAddress(safeTruncate(item.address(), 255));
                        entity.setPropertyType(safeTruncate(item.normalizedType(), 64));
                        entity.setPriceGbp(item.priceGbp());
                        entity.setPriceQualifier(safeTruncate(item.priceQualifier(), 64));
                        entity.setBedrooms(item.bedrooms());
                        entity.setDistanceFromGlasgowCentralMiles(stationMatch.distanceFromCentralMiles());
                        entity.setLatitude(item.latitude());
                        entity.setLongitude(item.longitude());

                        List<String> storedPhotos = !media.localPhotoWebUrls().isEmpty() ? media.localPhotoWebUrls() : detail.galleryImageUrls();
                        List<String> storedFloorplans = !media.localFloorplanWebUrls().isEmpty() ? media.localFloorplanWebUrls() : detail.floorplanUrls();

                        entity.setRightmoveUrl(safeTruncate(item.listingUrl(), 1000));
                        entity.setThumbnailUrl(safeTruncate(media.localThumbnailWebUrl(item.coverImgUrl()), 1000));
                        entity.setFloorplanUrl(safeTruncate(!storedFloorplans.isEmpty() ? storedFloorplans.get(0) : detail.floorplanUrl(), 1000));
                        entity.setAllImagesJson(objectMapper.writeValueAsString(storedPhotos));
                        entity.setAllFloorplansJson(objectMapper.writeValueAsString(storedFloorplans));
                        entity.setDownloadedImageCount(media.totalDownloadedFiles());
                        entity.setRawDescription(safeTruncate(combinedDescription, 7800));
                        entity.setNearestStationName(safeTruncate(station.stationName(), 128));
                        entity.setDistanceToStationMiles(distStation);
                        entity.setFastestTrainMins(station.fastestTrainToGlasgowCentralMins());
                        int doorToCentralMins = stationService.calculateDoorToCentralMins(distStation, station);
                        try {
                            StationCommuteService.ModeOption centralOpt = stationService.evaluateSingleStationTrainOption(
                                station,
                                distStation,
                                new double[]{item.latitude(), item.longitude()},
                                "Glasgow Central",
                                "glasgow central",
                                glasgowCentralCoords
                            );
                            if (centralOpt != null && centralOpt.doorToTargetMins() > 0) {
                                doorToCentralMins = centralOpt.doorToTargetMins();
                            }
                        } catch (Exception ignored) {
                        }
                        entity.setEstimatedDoorToCentralMins(doorToCentralMins);
                        entity.setStationFreeParking(station.freeParkAndRide());
                        entity.setStationAccessibilityCategory(safeTruncate(station.accessibilityCategory(), 16));
                        entity.setHasDownstairsWc(Boolean.TRUE.equals(metadata.hasDownstairsWc()));
                        entity.setHasMasterEnsuite(Boolean.TRUE.equals(metadata.hasMasterEnsuite()));
                        entity.setDirectGardenAccessFromLiving(Boolean.TRUE.equals(metadata.directGardenAccessFromLiving()));
                        entity.setMetadataJson(objectMapper.writeValueAsString(metadata));
                        entity.setLlmResponseLog(extraction.fullLlmResponseLog());
                        entity.setMetadataSource(safeTruncate(extraction.metadataSource(), 64));
                        entity.setMetadataModel(safeTruncate(extraction.metadataModel(), 128));
                        Instant now = Instant.now();
                        entity.setAnalyzedAt(now);
                        entity.setIndexedAt(now);
                        entity.setLastSeenAt(now);

                        if (work.busInfo() != null) {
                            stationService.applyBusInfo(entity, work.busInfo());
                        } else {
                            stationService.resolveAndPopulateBusInfo(entity);
                        }
                        truncateEntityBusFields(entity);

                        Runnable persistListingTx = () -> {
                            repository.save(entity);
                            if (priceHistoryService != null) {
                                priceHistoryService.recordInitialListing(persistedId, entity.getPriceGbp(), entity.getPriceQualifier(), now);
                            }
                        };
                        if (transactionTemplate != null) {
                            transactionTemplate.executeWithoutResult(status -> persistListingTx.run());
                        } else {
                            persistListingTx.run();
                        }
                        savedListingIds.add(persistedId);
                        if (scrapeQueueService != null) {
                            scrapeQueueService.markCompleted(persistedId);
                        }
                        if (metadataCache != null) {
                            metadataCache.put(persistedId, metadata);
                        }
                        existingSnapshots.put(persistedId, new InMemoryPriceSnapshot(persistedId, item.priceGbp(), null, item.priceQualifier()));
                        submitAsyncEmbedding(entity);
                        savedCount++;
                        if (stateTracker != null) {
                            stateTracker.onListingSaved(persistedId, item.address());
                        }
                    } catch (Exception itemEx) {
                        if (scrapeQueueService != null) {
                            scrapeQueueService.markFailed(listingId, itemEx.getMessage());
                        }
                        removeDedupeRecord(listingId, item.bedrooms());
                        if (stateTracker != null) stateTracker.incrementFailedItems();
                        cleanupUnpersistedMedia(listingId);
                        log.warn("Skipping malformed {} listing item (id={}) on corridor '{}' page {}: {}",
                            item.portal(), item.rawId(), work.corridorName(), work.humanPage(), itemEx.getMessage());
                    } finally {
                        if (work.queueTotal() > 0 && stateTracker != null && !isCancelled()) {
                            stateTracker.markCorridorCompleted(work.queueIndex());
                        }
                    }
                }
            } finally {
                consumerStopped.set(true);
                drainAndCleanupLeftovers();
                awaitPendingEmbeddings();
            }
            return savedCount;
        }

        public void drainAndCleanupLeftovers() {
            PreparedListing leftover;
            while ((leftover = readyQueue.poll()) != null) {
                String id = leftover.item().listingId();
                if (scrapeQueueService != null) {
                    scrapeQueueService.resetToQueued(id);
                }
                removeDedupeRecord(id, leftover.item().bedrooms());
                cleanupUnpersistedMedia(id);
            }
        }

        private void cleanupUnpersistedMedia(String listingId) {
            if (listingId != null
                    && mediaService != null
                    && !savedListingIds.contains(listingId)
                    && !existingSnapshots.containsKey(listingId)) {
                mediaService.deleteListingMedia(listingId);
            }
        }
    }

    /**
     * Unified single-page ingestion pass delegating through the bounded ScrapePipeline.
     */
    public PageParseOutcome ingestPageCandidates(
            PortalListingCandidate.PageCards pageCards,
            Function<PortalListingCandidate, PortalListingCandidate.DetailEnrichment> detailFetcher,
            String centerLocation,
            double maxRadiusMiles,
            Set<String> seenIdsInCorridor,
            Set<String> seenIdsInJob,
            Map<String, IndexedPropertyRepository.ListingPriceSnapshot> existingSnapshots,
            Set<String> allowedTypes,
            String corridorName,
            int corridorIdx,
            int totalCorridors,
            int humanPage,
            int maxPagesCap) {
        ScrapePipeline pipeline = openScrapePipeline(centerLocation, maxRadiusMiles, existingSnapshots, allowedTypes);
        CompletableFuture<PageParseOutcome> prodFuture = CompletableFuture.supplyAsync(() -> {
            try {
                return pipeline.producePageCandidates(
                    pageCards, detailFetcher, seenIdsInCorridor, seenIdsInJob,
                    corridorName, corridorIdx, totalCorridors, humanPage, maxPagesCap
                );
            } finally {
                pipeline.markProducerDone();
            }
        }, virtualIoExecutor);
        int saved = pipeline.consumeUntilDone();
        PageParseOutcome prodOutcome = prodFuture.join();
        return new PageParseOutcome(saved, prodOutcome.itemsOnPage(), prodOutcome.unseenInCorridorOnPage(), prodOutcome.reachedEnd());
    }

    private static void truncateEntityBusFields(IndexedPropertyEntity entity) {
        entity.setNearestBusStopName(safeTruncate(entity.getNearestBusStopName(), 255));
        entity.setBusRouteRefs(safeTruncate(entity.getBusRouteRefs(), 255));
        entity.setBusPrimaryOperator(safeTruncate(entity.getBusPrimaryOperator(), 255));
    }

    public static String safeTruncate(String s, int maxLen) {
        if (s == null) return null;
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    private String buildCombinedDescription(
            PortalListingCandidate item,
            String detailDescription,
            List<String> featuresList) {
        if (detailDescription != null && !detailDescription.isBlank()) {
            return detailDescription;
        }
        String summary = item.summary() == null ? "" : item.summary();
        if (!summary.isBlank() && !featuresList.isEmpty()) {
            return String.format("%s at %s (Marketed by %s). %s. Key features: %s.",
                item.propertyTitle(), item.address(), item.agentName(), summary, String.join("; ", featuresList));
        } else if (!summary.isBlank()) {
            return String.format("%s at %s (Marketed by %s). %s.",
                item.propertyTitle(), item.address(), item.agentName(), summary);
        } else if (!featuresList.isEmpty()) {
            return String.format("%s at %s (Marketed by %s). %d bedrooms, %d bathrooms. Key features: %s.",
                item.propertyTitle(), item.address(), item.agentName(), item.bedrooms(), item.bathrooms(), String.join("; ", featuresList));
        }
        return String.format("%s at %s (Marketed by %s). %d bedrooms, %d bathrooms.",
            item.propertyTitle(), item.address(), item.agentName(), item.bedrooms(), item.bathrooms());
    }

    /**
     * Downloads ALL gallery photos + ALL floorplans locally and runs local Ollama Vision / LLM analysis
     * across indexed properties using a bounded producer-consumer queue.
     */
    public Map<String, Object> reanalyzeIndexedPropertiesWithLlm(int maxCount, boolean onlyFailed) {
        OllamaAgentService.LlmStatusReport status = ollamaAgent.getLlmStatus(true);
        List<String> candidateIds = onlyFailed
            ? repository.findFailedReanalysisListingIds()
            : repository.findAllListingIds();
        if (onlyFailed) {
            log.info("Filtering re-analysis to {} properties with fallback/heuristic metadata...", candidateIds.size());
        }
        int limit = maxCount <= 0 ? candidateIds.size() : Math.min(candidateIds.size(), maxCount);
        int updated = 0;
        int totalImagesDownloaded = 0;

        if (stateTracker != null) {
            stateTracker.initCorridors(limit);
        }

        log.info("Starting pipelined full image download & LLM/Vision analysis for {} properties (onlyFailed={}, Status: {})...",
            limit, onlyFailed, status.modeDescription());

        BlockingQueue<PreparedReanalysis> readyQueue = new ArrayBlockingQueue<>(PIPELINE_QUEUE_CAPACITY);
        AtomicBoolean producerDone = new AtomicBoolean(false);
        Thread producerThread = Thread.ofVirtual().name("bg-reanalysis-producer").start(() -> {
            try {
                for (int i = 0; i < limit; i++) {
                    if ((stateTracker != null && stateTracker.isCancelRequested()) || Thread.currentThread().isInterrupted()) {
                        log.info("Cancellation requested during re-analysis producer at property {}/{}", i + 1, limit);
                        break;
                    }
                    String candidateId = candidateIds.get(i);
                    IndexedPropertyEntity entity = repository.findById(candidateId).orElse(null);
                    if (entity == null) {
                        continue;
                    }
                    try {
                        PreloadedMedia currentMedia = prepareMediaForReanalysis(entity);
                        PortalListingCandidate.DetailEnrichment detail = currentMedia.detail();
                        PropertyMediaService.DownloadedMediaBundle media = currentMedia.media();

                        String existingDesc = entity.getRawDescription() != null ? entity.getRawDescription() : "";
                        String descToAnalyze = detail.fullDescription().length() > existingDesc.length()
                            ? detail.fullDescription()
                            : (!existingDesc.isBlank() ? existingDesc : detail.fullDescription());

                        if (media.totalDownloadedFiles() == 0 && descToAnalyze.isBlank()) {
                            log.warn("[{}] Re-analysis skipped: No local/remote media and no description found.", entity.getListingId());
                            continue;
                        }
                        List<Path> informativePhotos = VisionImagePreprocessor.filterInformativePhotos(media.photoFiles(), 0);
                        PreparedReanalysis prepared = new PreparedReanalysis(
                            i, limit, entity, detail, media, informativePhotos, descToAnalyze
                        );
                        while (!(stateTracker != null && stateTracker.isCancelRequested()) && !Thread.currentThread().isInterrupted()) {
                            if (readyQueue.offer(prepared, 200, TimeUnit.MILLISECONDS)) {
                                break;
                            }
                            if (producerDone.get()) break;
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    } catch (Exception e) {
                        if (stateTracker != null) {
                            stateTracker.incrementFailedItems();
                            stateTracker.markCorridorCompleted(i + 1);
                        }
                        log.warn("Failed preparing re-analysis media for {}: {}", entity.getListingId(), e.getMessage());
                    }
                }
            } finally {
                producerDone.set(true);
            }
        });

        try {
            while (!(stateTracker != null && stateTracker.isCancelRequested()) && (!producerDone.get() || !readyQueue.isEmpty())) {
                PreparedReanalysis work;
                try {
                    work = readyQueue.poll(200, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (work == null) {
                    continue;
                }

                IndexedPropertyEntity entity = work.entity();
                if (stateTracker != null) {
                    stateTracker.updateReanalysisItemStart(work.index(), work.limit(), entity.getListingId(), entity.getAddress());
                }
                try {
                    PortalListingCandidate.DetailEnrichment detail = work.detail();
                    PropertyMediaService.DownloadedMediaBundle media = work.media();
                    String descToAnalyze = work.descToAnalyze();
                    totalImagesDownloaded += media.totalDownloadedFiles();

                    OllamaAgentService.LlmExtractionResult extraction = ollamaAgent.withExtractionCancellation(
                        () -> (stateTracker != null && stateTracker.isCancelRequested()) || Thread.currentThread().isInterrupted(),
                        () -> ollamaAgent.extractMetadataWithTranscript(
                            entity.getListingId(),
                            descToAnalyze,
                            media,
                            work.informativePhotos(),
                            stateTracker != null ? stateTracker::updateMediaProgress : null
                        )
                    );
                    if ((stateTracker != null && stateTracker.isCancelRequested()) || Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    int knownBathrooms = extractKnownBathrooms(entity);
                    List<String> extraFeats = !detail.extraFeatures().isEmpty() ? detail.extraFeatures() : List.of();
                    ExtractedPropertyMetadata meta = assembleMetadata(extraction.metadata(), extraFeats, knownBathrooms);

                    IndexedPropertyEntity target = repository.findById(entity.getListingId()).orElse(entity);
                    String targetDesc = target.getRawDescription() != null ? target.getRawDescription() : "";
                    List<String> storedPhotos = !media.localPhotoWebUrls().isEmpty() ? media.localPhotoWebUrls() : detail.galleryImageUrls();
                    List<String> storedFloorplans = !media.localFloorplanWebUrls().isEmpty() ? media.localFloorplanWebUrls() : detail.floorplanUrls();
                    target.setThumbnailUrl(safeTruncate(media.localThumbnailWebUrl(target.getThumbnailUrl()), 1000));
                    if (!storedFloorplans.isEmpty()) target.setFloorplanUrl(safeTruncate(storedFloorplans.get(0), 1000));
                    if (!storedPhotos.isEmpty()) target.setAllImagesJson(objectMapper.writeValueAsString(storedPhotos));
                    if (!storedFloorplans.isEmpty()) target.setAllFloorplansJson(objectMapper.writeValueAsString(storedFloorplans));
                    target.setDownloadedImageCount(media.totalDownloadedFiles());
                    if (descToAnalyze.length() > targetDesc.length()) {
                        target.setRawDescription(safeTruncate(descToAnalyze, 7800));
                    }

                    target.setHasDownstairsWc(Boolean.TRUE.equals(meta.hasDownstairsWc()));
                    target.setHasMasterEnsuite(Boolean.TRUE.equals(meta.hasMasterEnsuite()));
                    target.setDirectGardenAccessFromLiving(Boolean.TRUE.equals(meta.directGardenAccessFromLiving()));
                    target.setMetadataJson(objectMapper.writeValueAsString(meta));
                    target.setLlmResponseLog(extraction.fullLlmResponseLog());
                    target.setMetadataSource(safeTruncate(extraction.metadataSource(), 64));
                    target.setMetadataModel(safeTruncate(extraction.metadataModel(), 128));
                    target.setAnalyzedAt(Instant.now());

                    repository.save(target);
                    if (metadataCache != null) {
                        metadataCache.put(target.getListingId(), meta);
                    }

                    submitAsyncEmbedding(target);
                    updated++;
                    if (stateTracker != null) {
                        stateTracker.onReanalysisItemSaved(updated, work.index() + 1, work.limit(), totalImagesDownloaded);
                    }
                } catch (Exception e) {
                    if (stateTracker != null) {
                        stateTracker.incrementFailedItems();
                        stateTracker.markCorridorCompleted(work.index() + 1);
                    }
                    log.warn("Failed analyzing {}: {}", entity.getListingId(), e.getMessage());
                }
            }
            if (stateTracker != null && stateTracker.isCancelRequested()) {
                stateTracker.setStatusMessage("Job cancelled by user.");
            }
        } finally {
            producerDone.set(true);
            readyQueue.clear();
            try {
                if (stateTracker != null && stateTracker.isCancelRequested()) {
                    producerThread.interrupt();
                }
                producerThread.join(TimeUnit.SECONDS.toMillis(5));
                if (producerThread.isAlive()) {
                    producerThread.interrupt();
                    producerThread.join(TimeUnit.SECONDS.toMillis(2));
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                producerThread.interrupt();
            }
            readyQueue.clear();
            awaitPendingEmbeddings();
        }

        log.info("Completed full media download ({} files) & metadata analysis for {}/{} properties ({}).",
            totalImagesDownloaded, updated, limit, status.modeDescription());
        return Map.of(
            "reanalyzedCount", updated,
            "totalImagesDownloaded", totalImagesDownloaded,
            "llmStatus", status
        );
    }

    private PreloadedMedia prepareMediaForReanalysis(IndexedPropertyEntity entity) {
        String listingId = entity.getListingId();
        String url = entity.getRightmoveUrl() != null ? entity.getRightmoveUrl() : "";
        String existingDesc = entity.getRawDescription() != null ? entity.getRawDescription() : "";

        PropertyMediaService.DownloadedMediaBundle localExisting = mediaService.loadExistingLocalMedia(listingId);
        // Only short-circuit from local media when description is rich AND floorplans (if expected) are already downloaded
        boolean missingExpectedFloorplan = localExisting.floorplanFiles().isEmpty()
            && entity.getFloorplanUrl() != null
            && entity.getFloorplanUrl().contains("floorplan");
        if (localExisting.totalDownloadedFiles() > 0 && existingDesc.length() >= 280 && !missingExpectedFloorplan) {
            PortalListingCandidate.DetailEnrichment cachedDetail = new PortalListingCandidate.DetailEnrichment(
                existingDesc,
                entity.getFloorplanUrl() != null ? entity.getFloorplanUrl() : entity.getThumbnailUrl(),
                localExisting.localFloorplanWebUrls(),
                List.of(),
                localExisting.localPhotoWebUrls()
            );
            return new PreloadedMedia(listingId, cachedDetail, localExisting);
        }

        boolean isRightmove = listingId.startsWith("RM-") || url.contains("rightmove.co.uk");
        PortalListingCandidate.DetailEnrichment remoteDetail;
        if (isRightmove && !url.isBlank()) {
            List<String> seedRemotePhotos = parseRemoteUrlsFromJson(entity.getAllImagesJson());
            remoteDetail = rightmoveClient.fetchDetail(url, entity.getThumbnailUrl(), seedRemotePhotos, List.of(), existingDesc);
        } else if (!url.isBlank()) {
            remoteDetail = otmClient.fetchDetail(url, entity.getThumbnailUrl());
        } else {
            remoteDetail = new PortalListingCandidate.DetailEnrichment(existingDesc, entity.getThumbnailUrl(), List.of(), List.of(), List.of());
        }

        PropertyMediaService.DownloadedMediaBundle finalMedia = localExisting;
        boolean needsDownload = localExisting.totalDownloadedFiles() == 0
            || (localExisting.floorplanFiles().isEmpty() && !remoteDetail.floorplanUrls().isEmpty());
        if (needsDownload && (!remoteDetail.floorplanUrls().isEmpty() || !remoteDetail.galleryImageUrls().isEmpty())) {
            PropertyMediaService.DownloadedMediaBundle downloaded = mediaService.downloadAllPropertyMedia(
                listingId,
                remoteDetail.floorplanUrls(),
                remoteDetail.galleryImageUrls()
            );
            if (downloaded.totalDownloadedFiles() >= localExisting.totalDownloadedFiles()) {
                finalMedia = downloaded;
            }
        }
        return new PreloadedMedia(listingId, remoteDetail, finalMedia);
    }

    private List<String> parseRemoteUrlsFromJson(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            List<String> parsed = objectMapper.readValue(json, new TypeReference<List<String>>() {});
            if (parsed == null) return List.of();
            return parsed.stream().filter(u -> u != null && u.startsWith("http")).toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    private int extractKnownBathrooms(IndexedPropertyEntity entity) {
        if (entity.getMetadataJson() != null && !entity.getMetadataJson().isBlank()) {
            try {
                ExtractedPropertyMetadata existing = objectMapper.readValue(entity.getMetadataJson(), ExtractedPropertyMetadata.class);
                if (existing != null && existing.totalBathrooms() > 0) {
                    return existing.totalBathrooms();
                }
            } catch (Exception e) {
                log.debug("Could not parse prior metadata JSON for {}: {}", entity.getListingId(), e.getMessage());
            }
        }
        return 1;
    }

    /**
     * N6: Reusable metadata assembler ensuring both initial scrape and re-analysis
     * preserve extra listing features, valid bathroom counts, and avoid data loss.
     */
    public static ExtractedPropertyMetadata assembleMetadata(
            ExtractedPropertyMetadata baseMeta,
            List<String> extraFeatures,
            int knownBathrooms) {
        if (baseMeta == null) return null;
        Set<String> mergedHighlights = new LinkedHashSet<>();
        if (baseMeta.extractedHighlights() != null) {
            mergedHighlights.addAll(baseMeta.extractedHighlights());
        }
        if (extraFeatures != null) {
            for (String feat : extraFeatures) {
                if (feat != null && feat.length() <= 68 && !feat.toLowerCase(Locale.ROOT).startsWith("tenure")) {
                    mergedHighlights.add(feat);
                }
            }
        }
        int totalBaths = Math.max(knownBathrooms, baseMeta.totalBathrooms());
        return new ExtractedPropertyMetadata(
            baseMeta.hasDownstairsWc(),
            baseMeta.hasMasterEnsuite(),
            totalBaths,
            baseMeta.livingRoomLocation(),
            baseMeta.directGardenAccessFromLiving(),
            baseMeta.gardenSightlineFromSofa(),
            baseMeta.kitchenLayout(),
            baseMeta.kitchenExtensionPotentialToRear(),
            baseMeta.hasUtilityRoom(),
            baseMeta.hasDedicatedStudyOrOffice(),
            baseMeta.garageType(),
            baseMeta.gardenEnclosedForKids(),
            baseMeta.gardenOrientation(),
            baseMeta.drivewayCarCapacity(),
            baseMeta.interiorCondition(),
            baseMeta.epcRating(),
            baseMeta.heatingType(),
            new ArrayList<>(mergedHighlights)
        );
    }
}
