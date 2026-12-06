package com.glasgow.propertyagent.service.scraping;

import com.glasgow.propertyagent.entity.ScrapeQueueEntity;
import com.glasgow.propertyagent.model.ExtractedPropertyMetadata;
import com.glasgow.propertyagent.repository.IndexedPropertyRepository;
import com.glasgow.propertyagent.service.ai.OllamaAgentService;
import com.glasgow.propertyagent.service.ai.PropertyEmbeddingService;
import com.glasgow.propertyagent.service.app.PropertyIngestionPipeline;
import com.glasgow.propertyagent.service.app.PropertyMetadataCache;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Orchestrates multi-portal radius scraping and local LLM/Vision re-analysis across Greater Glasgow
 * & South Lanarkshire (REF-01, REF-05, SIMP-03, B4-04).
 */
@Service
public class RightmoveScraperService {

    private static final Logger log = LoggerFactory.getLogger(RightmoveScraperService.class);
    private static final int MAX_PAGES_PER_CORRIDOR_RIGHTMOVE = 45;
    private static final int MAX_PAGES_PER_CORRIDOR_OTM = 60;
    private static final int RIGHTMOVE_SATURATION_PAGE_THRESHOLD = 40;
    private static final int RIGHTMOVE_SATURATION_RESULT_THRESHOLD = 960;

    private record PassStats(
        int pagesFetched,
        int queuedCount,
        int reportedTotalResults,
        int lastPageUnseenCount,
        int minPriced,
        int maxPriced
    ) {}

    private volatile long pagePollDelayMs = 350L;

    public record ScrapePassResult(int newlyIndexedCount, long totalIndexedCount, String statusMessage) {}

    public record ScrapeJobStatus(
        boolean running,
        boolean accepted,
        String jobType,
        String state,
        String targetCenter,
        double targetRadiusMiles,
        String currentCorridor,
        int corridorsCompleted,
        int corridorsTotal,
        int currentPage,
        int currentCorridorMaxPages,
        int totalPagesFetched,
        String currentListingId,
        String currentListingAddress,
        String currentStep,
        int currentImageIndex,
        int currentImageTotal,
        int newlyIndexedCount,
        int skippedExistingCount,
        int priceChangesDetectedCount,
        int failedItemCount,
        long totalIndexedCount,
        String startedAt,
        String finishedAt,
        long elapsedSeconds,
        String statusMessage,
        String lastScrapedCenter,
        double lastScrapedRadiusMiles,
        int lastScrapedMaxPrice,
        int lastScrapedMinBedrooms,
        List<String> lastScrapedPropertyTypes
    ) {}

    private final IndexedPropertyRepository repository;
    private final ScrapeJobStateTracker stateTracker;
    private final RightmovePortalClient rightmoveClient;
    private final OnTheMarketPortalClient otmClient;
    private final PropertyIngestionPipeline ingestionPipeline;
    private final PropertyMediaService mediaService;
    private volatile ScrapeQueueService scrapeQueueService;

    @Autowired
    public RightmoveScraperService(
            IndexedPropertyRepository repository,
            ScrapeJobStateTracker stateTracker,
            RightmovePortalClient rightmoveClient,
            OnTheMarketPortalClient otmClient,
            PropertyIngestionPipeline ingestionPipeline,
            PropertyMediaService mediaService) {
        this.repository = repository;
        this.stateTracker = stateTracker;
        this.rightmoveClient = rightmoveClient;
        this.otmClient = otmClient;
        this.ingestionPipeline = ingestionPipeline;
        this.mediaService = mediaService;
    }

    /**
     * Convenience constructor preserved for standalone unit tests without a Spring ApplicationContext.
     */
    public RightmoveScraperService(
            IndexedPropertyRepository repository,
            StationCommuteService stationService,
            OllamaAgentService ollamaAgent,
            PropertyMediaService mediaService,
            PropertyEmbeddingService embeddingService,
            HeadlessChromeService headlessChromeService,
            PropertyMetadataCache metadataCache,
            ObjectMapper objectMapper,
            @Value("${property-agent.rightmove.user-agent:Mozilla/5.0}") String userAgent) {
        this.repository = repository;
        this.stateTracker = new ScrapeJobStateTracker(repository);
        this.rightmoveClient = new RightmovePortalClient(headlessChromeService, stationService, objectMapper, userAgent);
        this.otmClient = new OnTheMarketPortalClient(objectMapper, userAgent);
        this.ingestionPipeline = new PropertyIngestionPipeline(
            repository, stationService, ollamaAgent, mediaService, embeddingService,
            metadataCache, this.rightmoveClient, this.otmClient, this.stateTracker, objectMapper
        );
        this.mediaService = mediaService;
    }

    @PostConstruct
    public void seedInitialGlasgowCorridorListings() {
        List<String> fakeSeedIds = List.of(
            "RM-158901234", "RM-158902345", "RM-158903456",
            "RM-158904567", "RM-158905678", "RM-158906789"
        );
        repository.deleteAllById(fakeSeedIds);

        long existing = repository.count();
        stateTracker.resetCachedCount(existing);
        if (existing > 0) {
            log.info("PostgreSQL contains {} verified live properties.", existing);
        } else {
            log.info("PostgreSQL database is currently empty (0 properties). Click 'Fetch All Listings in Radius' in the UI to scrape and download all images.");
        }
    }

    @Autowired(required = false)
    public void setScrapeQueueService(ScrapeQueueService scrapeQueueService) {
        this.scrapeQueueService = scrapeQueueService;
    }

    public ScrapeQueueService.QueueStats getQueueStats() {
        return scrapeQueueService != null
            ? scrapeQueueService.getStats()
            : new ScrapeQueueService.QueueStats(0, 0, 0, 0);
    }

    public void clearScrapeQueue() {
        if (scrapeQueueService != null) {
            scrapeQueueService.clearAll();
        }
    }

    public int recoverStaleQueueItems() {
        return scrapeQueueService != null ? scrapeQueueService.recoverStaleInProgress() : 0;
    }

    public Runnable subscribeStatusUpdates(Consumer<ScrapeJobStatus> listener) {
        return stateTracker.subscribe(listener);
    }

    public boolean isJobRunning() {
        return stateTracker.isJobRunning();
    }

    public boolean isCancelRequested() {
        return stateTracker.isCancelRequested();
    }

    public void cancelJob() {
        stateTracker.cancelJob();
    }

    public boolean tryAcquireMaintenanceLock() {
        return stateTracker.tryAcquireJobLock();
    }

    public ScrapeJobStatus beginMaintenanceJob(String jobType, String stepMessage, String statusMessage) {
        return stateTracker.beginMaintenanceJob(jobType, stepMessage, statusMessage);
    }

    public ScrapeJobStatus beginMaintenanceClearJob() {
        return stateTracker.beginMaintenanceClearJob();
    }

    public void releaseMaintenanceLock() {
        stateTracker.releaseJobLock();
    }

    public void resetStateOnDatabaseClear() {
        stateTracker.resetStateOnDatabaseClear();
    }

    public void resetCachedCount(long count) {
        stateTracker.resetCachedCount(count);
    }

    public ScrapeJobStatus getScrapeJobStatus() {
        return stateTracker.getSnapshot();
    }

    public void clearAllDownloadedMedia() {
        if (mediaService != null) {
            mediaService.deleteAllDownloadedMedia();
        }
    }

    public void syncExistingListingDelta(
            String listingId,
            int currentPriceGbp,
            String currentQualifier,
            Map<String, IndexedPropertyRepository.ListingPriceSnapshot> existingSnapshots) {
        ingestionPipeline.syncExistingListingDelta(listingId, currentPriceGbp, currentQualifier, existingSnapshots);
    }

    public static ExtractedPropertyMetadata assembleMetadata(
            ExtractedPropertyMetadata baseMeta,
            List<String> extraFeatures,
            int knownBathrooms) {
        return PropertyIngestionPipeline.assembleMetadata(baseMeta, extraFeatures, knownBathrooms);
    }

    public ScrapeJobStatus startBackgroundScrape(String centerLocation, double radiusMiles) {
        return startBackgroundScrape(centerLocation, radiusMiles, "rightmove", null, 0, 0);
    }

    public ScrapeJobStatus startBackgroundScrape(String centerLocation, double radiusMiles, String provider) {
        return startBackgroundScrape(centerLocation, radiusMiles, provider, null, 0, 0);
    }

    private record NormalizedScrapeParams(
        String centerLocation,
        double radiusMiles,
        String portalProvider,
        List<String> propertyTypes,
        String filterDesc
    ) {}

    private NormalizedScrapeParams normalizeScrapeParams(
            String centerLocation,
            double radiusMiles,
            String provider,
            List<String> propertyTypes,
            int maxPrice,
            int minBedrooms) {
        String resolvedCenter = (centerLocation == null || centerLocation.isBlank()) ? "Glasgow Central" : centerLocation.trim();
        double resolvedRadius = (!Double.isFinite(radiusMiles) || radiusMiles <= 0)
            ? 15.0
            : Math.max(0.5, Math.min(50.0, radiusMiles));
        String rawProvider = (provider == null || provider.isBlank()) ? "rightmove" : provider.trim().toLowerCase(Locale.ROOT);
        String resolvedProvider = ("all".equals(rawProvider) || "rightmove".equals(rawProvider) || "onthemarket".equals(rawProvider))
            ? rawProvider
            : "rightmove";
        List<String> fPropertyTypes = propertyTypes != null
            ? propertyTypes.stream().filter(t -> t != null && !t.isBlank()).toList()
            : null;
        StringBuilder filterDesc = new StringBuilder();
        if (fPropertyTypes != null && !fPropertyTypes.isEmpty() && fPropertyTypes.size() < 5) {
            filterDesc.append(" • types: ").append(String.join(", ", fPropertyTypes));
        }
        if (maxPrice > 0 && maxPrice < 5_000_000) {
            filterDesc.append(String.format(Locale.ROOT, " • max: £%,d", maxPrice));
        }
        if (minBedrooms > 1) {
            filterDesc.append(" • min beds: ").append(minBedrooms);
        }
        return new NormalizedScrapeParams(resolvedCenter, resolvedRadius, resolvedProvider, fPropertyTypes, filterDesc.toString());
    }

    private ScrapeJobStatus executeManagedScrapeBody(
            NormalizedScrapeParams params,
            int maxPrice,
            int minBedrooms) {
        boolean finished = false;
        try {
            stateTracker.beginScrapeJob(params.centerLocation(), params.radiusMiles(), params.portalProvider(), params.filterDesc());
            ScrapePassResult result = scrapeAndIndexProperties(
                params.centerLocation(), params.radiusMiles(), params.portalProvider(),
                params.propertyTypes(), maxPrice, minBedrooms
            );
            if (stateTracker.isCancelRequested()) {
                stateTracker.cancelCompleteJob("Cancelled background fetch", "Cancelled: " + result.statusMessage());
            } else {
                stateTracker.completeJob("Completed background fetch & local indexing", result.statusMessage());
            }
            finished = true;
            return stateTracker.getSnapshot();
        } catch (Throwable t) {
            log.error("Background scrape & indexing job failed: {}", t.getMessage(), t);
            stateTracker.failJob("Background fetch encountered an error: ", t.getMessage());
            finished = true;
            return stateTracker.getSnapshot();
        } finally {
            if (!finished) {
                stateTracker.releaseJobLock();
            }
        }
    }

    /**
     * Milestone 3: Synchronously executes a lock-protected scrape pass for the single serial outer queue dispatcher.
     */
    public ScrapeJobStatus runManagedScrapeSynchronously(
            String centerLocation,
            double radiusMiles,
            String provider,
            List<String> propertyTypes,
            int maxPrice,
            int minBedrooms) {
        NormalizedScrapeParams params = normalizeScrapeParams(centerLocation, radiusMiles, provider, propertyTypes, maxPrice, minBedrooms);
        if (!stateTracker.tryAcquireJobLock()) {
            String rejectMsg = String.format(Locale.ROOT,
                "Background job (%s for '%s', %.1f mi) is already running — cannot start managed scrape.",
                stateTracker.getJobType(), stateTracker.getTargetCenter(), stateTracker.getTargetRadiusMiles());
            log.warn("Rejected synchronous scrape pass (requested center='{}', radius={} mi): {}",
                params.centerLocation(), params.radiusMiles(), rejectMsg);
            return stateTracker.buildRejectedSnapshot(rejectMsg);
        }
        return executeManagedScrapeBody(params, maxPrice, minBedrooms);
    }

    public ScrapeJobStatus startBackgroundScrape(
            String centerLocation,
            double radiusMiles,
            String provider,
            List<String> propertyTypes,
            int maxPrice,
            int minBedrooms) {
        NormalizedScrapeParams params = normalizeScrapeParams(centerLocation, radiusMiles, provider, propertyTypes, maxPrice, minBedrooms);

        if (!stateTracker.tryAcquireJobLock()) {
            String rejectMsg = String.format(Locale.ROOT,
                "Background job (%s for '%s', %.1f mi) is already running — parallel fetches and queueing are disabled. Please wait for it to finish.",
                stateTracker.getJobType(), stateTracker.getTargetCenter(), stateTracker.getTargetRadiusMiles());
            log.warn("Rejected parallel scrape request (requested center='{}', radius={} mi): {}",
                params.centerLocation(), params.radiusMiles(), rejectMsg);
            return stateTracker.buildRejectedSnapshot(rejectMsg);
        }

        boolean handedOffToWorker = false;
        try {
            ScrapeJobStatus initialSnapshot = stateTracker.beginScrapeJob(
                params.centerLocation(), params.radiusMiles(), params.portalProvider(), params.filterDesc()
            );

            Thread.ofVirtual().name("bg-property-scraper").start(() -> {
                boolean finished = false;
                try {
                    ScrapePassResult result = scrapeAndIndexProperties(
                        params.centerLocation(), params.radiusMiles(), params.portalProvider(),
                        params.propertyTypes(), maxPrice, minBedrooms
                    );
                    if (stateTracker.isCancelRequested()) {
                        stateTracker.cancelCompleteJob("Cancelled background fetch", "Cancelled: " + result.statusMessage());
                    } else {
                        stateTracker.completeJob("Completed background fetch & local indexing", result.statusMessage());
                    }
                    finished = true;
                } catch (Throwable t) {
                    log.error("Background scrape & indexing job failed: {}", t.getMessage(), t);
                    stateTracker.failJob("Background fetch encountered an error: ", t.getMessage());
                    finished = true;
                } finally {
                    if (!finished) {
                        stateTracker.releaseJobLock();
                    }
                }
            });
            handedOffToWorker = true;
            return initialSnapshot;
        } finally {
            if (!handedOffToWorker) {
                stateTracker.releaseJobLock();
            }
        }
    }

    public ScrapeJobStatus startBackgroundReanalyzeLlm(int maxCount) {
        return startBackgroundReanalyzeLlm(maxCount, false);
    }

    public ScrapeJobStatus startBackgroundReanalyzeLlm(int maxCount, boolean onlyFailed) {
        if (!stateTracker.tryAcquireJobLock()) {
            String rejectMsg = String.format(Locale.ROOT,
                "Background job (%s for '%s', %.1f mi) is already running — parallel jobs and queueing are disabled. Please wait for it to finish.",
                stateTracker.getJobType(), stateTracker.getTargetCenter(), stateTracker.getTargetRadiusMiles());
            log.warn("Rejected parallel LLM re-scan request: {}", rejectMsg);
            return stateTracker.buildRejectedSnapshot(rejectMsg);
        }

        boolean handedOffToWorker = false;
        try {
            long dbTotal = repository.count();
            int planned = maxCount <= 0 ? (int) dbTotal : Math.min((int) dbTotal, maxCount);
            ScrapeJobStatus initialSnapshot = stateTracker.beginReanalyzeJob(planned, onlyFailed);

            Thread.ofVirtual().name("bg-property-reanalyzer").start(() -> {
                try {
                    Map<String, Object> res = reanalyzeIndexedPropertiesWithLlm(maxCount, onlyFailed);
                    String summaryMsg = String.format(Locale.ROOT,
                        "Completed LLM Vision re-scan: updated %s properties (%s local images verified/analyzed).",
                        res.get("reanalyzedCount"), res.get("totalImagesDownloaded"));
                    if (stateTracker.isCancelRequested()) {
                        stateTracker.cancelCompleteJob("Cancelled LLM re-scan", "Cancelled partial re-scan: " + summaryMsg);
                    } else {
                        stateTracker.completeJob("Completed local LLM Vision re-scan", summaryMsg);
                    }
                } catch (Throwable t) {
                    log.error("Background LLM re-scan failed: {}", t.getMessage(), t);
                    stateTracker.failJob("Background LLM re-scan encountered an error: ", t.getMessage());
                }
            });
            handedOffToWorker = true;
            return initialSnapshot;
        } finally {
            if (!handedOffToWorker) {
                stateTracker.releaseJobLock();
            }
        }
    }

    public ScrapePassResult scrapeAndIndexRightmove(
            String centerLocation,
            double radiusMiles,
            List<String> propertyTypes,
            int maxPrice,
            int minBedrooms) {
        return scrapeAndIndexProperties(centerLocation, radiusMiles, "rightmove", propertyTypes, maxPrice, minBedrooms);
    }

    public ScrapePassResult scrapeAndIndexProperties(String centerLocation, double radiusMiles, String provider) {
        return scrapeAndIndexProperties(centerLocation, radiusMiles, provider, null, 0, 0);
    }

    public ScrapePassResult scrapeAndIndexProperties(
            String centerLocation,
            double radiusMiles,
            String provider,
            List<String> propertyTypes,
            int maxPrice,
            int minBedrooms) {
        int newlyIndexed = 0;
        log.info("Starting two-phase radius scrape: provider='{}', center='{}', radius={} mi, types={}, maxPrice={}, minBedrooms={}",
            provider, centerLocation, radiusMiles, propertyTypes, maxPrice, minBedrooms);

        Set<String> seenIdsInJob = ConcurrentHashMap.newKeySet();
        Set<String> allowedTypes = PortalListingCandidate.buildAllowedTypeSet(propertyTypes);
        Map<String, IndexedPropertyRepository.ListingPriceSnapshot> existingSnapshots = ingestionPipeline.loadPriceSnapshotMap();

        if (scrapeQueueService != null) {
            int recovered = scrapeQueueService.recoverStaleInProgress();
            if (recovered > 0) {
                log.info("Recovered {} stale IN_PROGRESS scrape_queue entries back to QUEUED before discovery.", recovered);
            }
            for (ScrapeQueueEntity pending : scrapeQueueService.loadPendingQueued()) {
                if (pending.getListingId() != null && !pending.getListingId().isBlank()) {
                    seenIdsInJob.add(pending.getListingId());
                }
            }
        }

        boolean runRm = "rightmove".equalsIgnoreCase(provider) || "all".equalsIgnoreCase(provider);
        boolean runOtm = "onthemarket".equalsIgnoreCase(provider) || "all".equalsIgnoreCase(provider);

        List<RightmovePortalClient.RightmoveCorridor> rmCorridors = (runRm && rightmoveClient.isAvailable())
            ? rightmoveClient.resolveCorridors(centerLocation, radiusMiles)
            : List.of();
        List<String> otmCorridors = runOtm
            ? otmClient.resolveCorridorSlugs(centerLocation, radiusMiles)
            : List.of();

        int totalCombinedCorridors = Math.max(1, rmCorridors.size() + otmCorridors.size());
        stateTracker.initCorridors(totalCombinedCorridors);

        PropertyIngestionPipeline.ScrapePipeline pipeline = ingestionPipeline.openScrapePipeline(
            centerLocation, radiusMiles, existingSnapshots, allowedTypes
        );

        List<PropertyIngestionPipeline.DiscoveredCandidate> discoveredQueue = new ArrayList<>();
        try {
            // Phase 1: Lightweight discovery across ALL portals, corridors, and pages before any Vision/LLM work
            if (runRm) {
                if (!rightmoveClient.isAvailable()) {
                    log.error("Cannot scrape Rightmove: Headless Chrome is not available on this system.");
                    stateTracker.setStatusMessage("Cannot scrape Rightmove: Google Chrome not found on system.");
                } else {
                    discoverRightmoveCorridors(
                        pipeline, rmCorridors, totalCombinedCorridors, seenIdsInJob,
                        propertyTypes, maxPrice, minBedrooms, centerLocation, radiusMiles, discoveredQueue
                    );
                }
            }
            if (runOtm && !stateTracker.isCancelRequested() && !Thread.currentThread().isInterrupted()) {
                discoverOnTheMarketCorridors(
                    pipeline, otmCorridors, rmCorridors.size(), totalCombinedCorridors,
                    centerLocation, radiusMiles, seenIdsInJob, allowedTypes, maxPrice, minBedrooms, discoveredQueue
                );
            }

            List<PropertyIngestionPipeline.DiscoveredCandidate> workList = resolvePhase2WorkList(discoveredQueue, existingSnapshots);

            log.info("Phase 1 discovery complete: fetched {} pages across {} corridors -> {} newly discovered ({} total queued in Phase 2, {} existing checked, {} price changes synced)",
                stateTracker.getTotalPagesFetched(), totalCombinedCorridors, discoveredQueue.size(), workList.size(),
                stateTracker.getSkippedExistingCount(), stateTracker.getPriceChangesDetectedCount());

            // Phase 2: Bounded producer-consumer queue processing for Vision/LLM + embeddings
            newlyIndexed = executePhase2Queue(pipeline, workList);
        } finally {
            pipeline.drainAndCleanupLeftovers();
            ingestionPipeline.awaitPendingEmbeddings();
        }

        Throwable producerErr = pipeline.getProducerError();
        if (producerErr != null && !stateTracker.isCancelRequested()) {
            throw new IllegalStateException("Queue preparer failed: " + producerErr.getMessage(), producerErr);
        }

        if (!stateTracker.isCancelRequested()) {
            stateTracker.recordScrapeEnvelope(centerLocation, radiusMiles, propertyTypes, maxPrice, minBedrooms);
        }

        long totalCount = repository.count();
        stateTracker.resetCachedCount(totalCount);
        int skipped = stateTracker.getSkippedExistingCount();
        int priceChanges = stateTracker.getPriceChangesDetectedCount();
        String skippedInfo = skipped > 0
            ? String.format(Locale.ROOT, " (%d existing checked%s) •",
                skipped, priceChanges > 0 ? ", " + priceChanges + " price changes synced" : "")
            : " •";
        String status = String.format(Locale.ROOT,
            "Indexed %d new live properties across %d portal pages within %.1f mi of %s%s %d total in local PostgreSQL",
            newlyIndexed, stateTracker.getTotalPagesFetched(), radiusMiles,
            (centerLocation == null || centerLocation.isBlank() ? "Glasgow" : centerLocation),
            skippedInfo, totalCount
        );
        log.info(status);
        return new ScrapePassResult(newlyIndexed, totalCount, status);
    }

    public ScrapeJobStatus startBackgroundResumeQueue(boolean includeFailed) {
        if (scrapeQueueService == null) {
            return stateTracker.buildRejectedSnapshot("Persistent scrape queue is not configured.");
        }
        if (!stateTracker.tryAcquireJobLock()) {
            String rejectMsg = String.format(Locale.ROOT,
                "Background job (%s for '%s', %.1f mi) is already running — cannot resume queue simultaneously.",
                stateTracker.getJobType(), stateTracker.getTargetCenter(), stateTracker.getTargetRadiusMiles());
            log.warn("Rejected scrape queue resume request: {}", rejectMsg);
            return stateTracker.buildRejectedSnapshot(rejectMsg);
        }

        boolean handedOffToWorker = false;
        try {
            int recovered = scrapeQueueService.recoverStaleInProgress();
            int requeued = includeFailed ? scrapeQueueService.requeueFailed() : 0;
            Map<String, IndexedPropertyRepository.ListingPriceSnapshot> existingSnapshots = ingestionPipeline.loadPriceSnapshotMap();
            List<PropertyIngestionPipeline.DiscoveredCandidate> workList = resolvePhase2WorkList(List.of(), existingSnapshots);

            if (workList.isEmpty()) {
                stateTracker.releaseJobLock();
                return stateTracker.buildSnapshot(true, "No pending queued listings to resume.");
            }

            List<ScrapeQueueEntity> pendingRows = scrapeQueueService.loadPendingQueued();
            String resolvedCenter = !pendingRows.isEmpty() && pendingRows.get(0).getCenterLocation() != null
                ? pendingRows.get(0).getCenterLocation()
                : "Glasgow Central";
            double resolvedRadius = !pendingRows.isEmpty() && pendingRows.get(0).getRadiusMiles() > 0
                ? pendingRows.get(0).getRadiusMiles()
                : 15.0;
            String desc = (recovered > 0 || requeued > 0)
                ? String.format(Locale.ROOT, " • resuming %d queued (%d recovered, %d retried)", workList.size(), recovered, requeued)
                : String.format(Locale.ROOT, " • resuming %d queued", workList.size());

            ScrapeJobStatus initialSnapshot = stateTracker.beginScrapeJob(resolvedCenter, resolvedRadius, "queue-resume", desc);

            Thread.ofVirtual().name("bg-queue-resumer").start(() -> {
                PropertyIngestionPipeline.ScrapePipeline pipeline = ingestionPipeline.openScrapePipeline(
                    resolvedCenter, resolvedRadius, existingSnapshots, Set.of()
                );
                try {
                    int indexed;
                    try {
                        indexed = executePhase2Queue(pipeline, workList);
                    } finally {
                        pipeline.drainAndCleanupLeftovers();
                        ingestionPipeline.awaitPendingEmbeddings();
                    }
                    Throwable err = pipeline.getProducerError();
                    if (err != null && !stateTracker.isCancelRequested()) {
                        throw new IllegalStateException("Queue resume preparer failed: " + err.getMessage(), err);
                    }
                    long totalCount = repository.count();
                    stateTracker.resetCachedCount(totalCount);
                    String msg = String.format(Locale.ROOT,
                        "Resumed scrape queue: indexed %d properties • %d total in local PostgreSQL",
                        indexed, totalCount);
                    if (stateTracker.isCancelRequested()) {
                        stateTracker.cancelCompleteJob("Cancelled queue resume", "Cancelled: " + msg);
                    } else {
                        stateTracker.completeJob("Completed queued property processing", msg);
                    }
                } catch (Throwable t) {
                    log.error("Background queue resume failed: {}", t.getMessage(), t);
                    stateTracker.failJob("Background queue resume encountered an error: ", t.getMessage());
                }
            });
            handedOffToWorker = true;
            return initialSnapshot;
        } finally {
            if (!handedOffToWorker) {
                stateTracker.releaseJobLock();
            }
        }
    }

    private int executePhase2Queue(
            PropertyIngestionPipeline.ScrapePipeline pipeline,
            List<PropertyIngestionPipeline.DiscoveredCandidate> workList) {
        if (workList == null || workList.isEmpty() || stateTracker.isCancelRequested() || Thread.currentThread().isInterrupted()) {
            pipeline.markProducerDone();
            return 0;
        }
        int queueTotal = workList.size();
        stateTracker.beginProcessingQueue(queueTotal);
        Thread preparerThread = Thread.ofVirtual().name("bg-queue-preparer").start(() -> {
            try {
                for (int qIdx = 0; qIdx < queueTotal; qIdx++) {
                    if (stateTracker.isCancelRequested() || Thread.currentThread().isInterrupted()) {
                        log.info("Cancellation requested while preparing queued listing {}/{}", qIdx + 1, queueTotal);
                        break;
                    }
                    pipeline.prepareAndEnqueueCandidate(workList.get(qIdx), qIdx + 1, queueTotal);
                }
            } catch (Throwable t) {
                pipeline.markProducerFailed(t);
                log.warn("Queue preparer encountered error: {}", t.getMessage(), t);
            } finally {
                pipeline.markProducerDone();
            }
        });

        try {
            return pipeline.consumeUntilDone();
        } finally {
            try {
                if (stateTracker.isCancelRequested() || Thread.currentThread().isInterrupted()) {
                    preparerThread.interrupt();
                }
                preparerThread.join(TimeUnit.SECONDS.toMillis(5));
                if (preparerThread.isAlive()) {
                    preparerThread.interrupt();
                    preparerThread.join(TimeUnit.SECONDS.toMillis(3));
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                preparerThread.interrupt();
            }
        }
    }

    private List<PropertyIngestionPipeline.DiscoveredCandidate> resolvePhase2WorkList(
            List<PropertyIngestionPipeline.DiscoveredCandidate> inMemoryDiscovered,
            Map<String, IndexedPropertyRepository.ListingPriceSnapshot> existingSnapshots) {
        if (scrapeQueueService == null) {
            return inMemoryDiscovered != null ? inMemoryDiscovered : List.of();
        }
        Map<String, PropertyIngestionPipeline.DiscoveredCandidate> inMemoryById = new HashMap<>();
        if (inMemoryDiscovered != null) {
            for (PropertyIngestionPipeline.DiscoveredCandidate dc : inMemoryDiscovered) {
                if (dc != null && dc.item() != null && dc.item().listingId() != null) {
                    inMemoryById.putIfAbsent(dc.item().listingId(), dc);
                }
            }
        }
        List<ScrapeQueueEntity> pendingRows = scrapeQueueService.loadPendingQueued();
        List<PropertyIngestionPipeline.DiscoveredCandidate> workList = new ArrayList<>(pendingRows.size());
        for (ScrapeQueueEntity row : pendingRows) {
            String lid = row.getListingId();
            if (lid == null || lid.isBlank()) {
                continue;
            }
            if (existingSnapshots != null && existingSnapshots.containsKey(lid)) {
                scrapeQueueService.markCompleted(lid);
                continue;
            }
            PropertyIngestionPipeline.DiscoveredCandidate dc = inMemoryById.get(lid);
            if (dc == null) {
                dc = ingestionPipeline.hydrateQueuedCandidate(row);
            }
            if (dc != null) {
                workList.add(dc);
            }
        }
        return workList;
    }

    private void persistDiscoveredBatch(
            List<PropertyIngestionPipeline.DiscoveredCandidate> batch,
            String centerLocation,
            double radiusMiles) {
        if (scrapeQueueService != null && batch != null && !batch.isEmpty()) {
            scrapeQueueService.enqueueDiscovered(batch, centerLocation, radiusMiles);
        }
    }

    public void setPageDelayMsForTesting(long delayMs) {
        this.pagePollDelayMs = Math.max(0L, delayMs);
    }

    private void discoverRightmoveCorridors(
            PropertyIngestionPipeline.ScrapePipeline pipeline,
            List<RightmovePortalClient.RightmoveCorridor> corridors,
            int totalCorridors,
            Set<String> seenIdsInJob,
            List<String> rawPropertyTypes,
            int maxPrice,
            int minBedrooms,
            String centerLocation,
            double radiusMiles,
            List<PropertyIngestionPipeline.DiscoveredCandidate> discoveredQueue) {
        String queryFilters = rightmoveClient.buildRightmoveQueryParams(rawPropertyTypes, maxPrice, minBedrooms);

        for (int idx = 0; idx < corridors.size(); idx++) {
            if (stateTracker.isCancelRequested() || Thread.currentThread().isInterrupted()) {
                log.info("Cancellation requested before starting Rightmove corridor {}", idx + 1);
                break;
            }

            RightmovePortalClient.RightmoveCorridor corridor = corridors.get(idx);
            int oneBasedIdx = idx + 1;
            int queuedBeforeCorridor = discoveredQueue.size();

            PassStats pass1 = scanRightmovePass(
                pipeline, corridor, oneBasedIdx, totalCorridors,
                corridor.displayName(), 6, queryFilters,
                seenIdsInJob, centerLocation, radiusMiles, discoveredQueue, 0
            );

            boolean saturated = pass1.pagesFetched() >= RIGHTMOVE_SATURATION_PAGE_THRESHOLD
                && (pass1.reportedTotalResults() >= RIGHTMOVE_SATURATION_RESULT_THRESHOLD
                    || pass1.lastPageUnseenCount() >= 20);

            if (saturated && !stateTracker.isCancelRequested() && !Thread.currentThread().isInterrupted()) {
                log.info("Rightmove corridor '{}' saturated {} pages (reported total={} results); running price-sorted overflow sweeps...",
                    corridor.displayName(), pass1.pagesFetched(), pass1.reportedTotalResults());

                PassStats lowPass = scanRightmovePass(
                    pipeline, corridor, oneBasedIdx, totalCorridors,
                    corridor.displayName() + " • Lowest Price", 1, queryFilters,
                    seenIdsInJob, centerLocation, radiusMiles, discoveredQueue, 0
                );
                int lowPassMaxPrice = lowPass.maxPriced();

                if (!stateTracker.isCancelRequested() && !Thread.currentThread().isInterrupted()) {
                    PassStats highPass = scanRightmovePass(
                        pipeline, corridor, oneBasedIdx, totalCorridors,
                        corridor.displayName() + " • Highest Price", 2, queryFilters,
                        seenIdsInJob, centerLocation, radiusMiles, discoveredQueue, lowPassMaxPrice
                    );
                    int highPassMinPrice = highPass.minPriced();

                    boolean bothOverflowSaturated = lowPass.pagesFetched() >= RIGHTMOVE_SATURATION_PAGE_THRESHOLD
                        && highPass.pagesFetched() >= RIGHTMOVE_SATURATION_PAGE_THRESHOLD;
                    if (bothOverflowSaturated && !stateTracker.isCancelRequested() && !Thread.currentThread().isInterrupted()
                            && lowPassMaxPrice > 0 && highPassMinPrice > lowPassMaxPrice) {
                        int cappedHigh = (maxPrice > 0 && maxPrice < 5_000_000)
                            ? Math.min(highPassMinPrice, maxPrice)
                            : highPassMinPrice;
                        if (cappedHigh > lowPassMaxPrice) {
                            String middleFilters = rightmoveClient.buildRightmoveQueryParams(
                                rawPropertyTypes, lowPassMaxPrice, cappedHigh, minBedrooms
                            );
                            scanRightmovePass(
                                pipeline, corridor, oneBasedIdx, totalCorridors,
                                corridor.displayName() + " • Mid Band", 1, middleFilters,
                                seenIdsInJob, centerLocation, radiusMiles, discoveredQueue, 0
                            );
                        }
                    }
                }
            }

            int corridorTotalQueued = discoveredQueue.size() - queuedBeforeCorridor;
            log.info("Completed Rightmove corridor '{}' ({}/{}): queued {} new listings across {} pages",
                corridor.displayName(), oneBasedIdx, totalCorridors, corridorTotalQueued, stateTracker.getCurrentPage());
            stateTracker.markCorridorCompleted(oneBasedIdx);
        }
    }

    private PassStats scanRightmovePass(
            PropertyIngestionPipeline.ScrapePipeline pipeline,
            RightmovePortalClient.RightmoveCorridor corridor,
            int oneBasedIdx,
            int totalCorridors,
            String corridorLabel,
            int sortType,
            String queryFilters,
            Set<String> seenIdsInJob,
            String centerLocation,
            double radiusMiles,
            List<PropertyIngestionPipeline.DiscoveredCandidate> discoveredQueue,
            int stopIfHighPriceBelow) {
        Set<String> seenIdsInPass = new HashSet<>();
        stateTracker.resetCorridorPagination();
        int passQueued = 0;
        int passPagesFetched = 0;
        int reportedTotalResults = 0;
        int lastPageUnseenCount = 0;
        int passMinPriced = 0;
        int passMaxPriced = 0;

        int consecutivePageErrors = 0;
        for (int pageIdx = 0; pageIdx < MAX_PAGES_PER_CORRIDOR_RIGHTMOVE; pageIdx++) {
            if (stateTracker.isCancelRequested() || Thread.currentThread().isInterrupted()) {
                log.info("Cancellation requested in Rightmove corridor '{}' page {}", corridorLabel, pageIdx + 1);
                break;
            }

            int humanPage = pageIdx + 1;
            stateTracker.updateDiscoveryPageStart("Rightmove", corridorLabel, oneBasedIdx, totalCorridors, humanPage, discoveredQueue.size());
            String url = rightmoveClient.buildSearchUrl(corridor, pageIdx, queryFilters, sortType);

            try {
                String nextDataJson = fetchWithBoundedJitterRetry(
                    () -> rightmoveClient.fetchSearchPageNextData(url, corridorLabel),
                    "Rightmove", corridorLabel, humanPage
                );
                if (nextDataJson == null) {
                    break;
                }
                consecutivePageErrors = 0;
                stateTracker.incrementPagesFetched();
                passPagesFetched++;

                PortalListingCandidate.PageCards pageCards = rightmoveClient.parseSearchCards(nextDataJson);
                PropertyIngestionPipeline.PageCollectOutcome outcome = pipeline.collectPageCandidates(
                    pageCards, rightmoveClient::fetchDetail,
                    seenIdsInPass, seenIdsInJob,
                    corridorLabel, oneBasedIdx, totalCorridors, humanPage, MAX_PAGES_PER_CORRIDOR_RIGHTMOVE
                );
                if (!outcome.discovered().isEmpty()) {
                    persistDiscoveredBatch(outcome.discovered(), centerLocation, radiusMiles);
                    discoveredQueue.addAll(outcome.discovered());
                    passQueued += outcome.discovered().size();
                }
                reportedTotalResults = Math.max(reportedTotalResults, outcome.reportedTotalResults());
                lastPageUnseenCount = outcome.unseenInCorridorOnPage();
                if (outcome.minPricedOnPage() > 0) {
                    passMinPriced = (passMinPriced == 0)
                        ? outcome.minPricedOnPage()
                        : Math.min(passMinPriced, outcome.minPricedOnPage());
                }
                if (outcome.maxPricedOnPage() > 0) {
                    passMaxPriced = Math.max(passMaxPriced, outcome.maxPricedOnPage());
                }

                log.info("Rightmove corridor '{}' (sort={}) page {}/{}: queued {} new listings ({} items on page, {} unseen in corridor, {} total pages fetched)",
                    corridorLabel, sortType, humanPage,
                    (stateTracker.getCurrentCorridorMaxPages() > 0 ? stateTracker.getCurrentCorridorMaxPages() : "?"),
                    outcome.discovered().size(), outcome.itemsOnPage(), outcome.unseenInCorridorOnPage(), stateTracker.getTotalPagesFetched());

                if (stopIfHighPriceBelow > 0 && outcome.maxPricedOnPage() > 0 && outcome.maxPricedOnPage() < stopIfHighPriceBelow) {
                    log.info("Rightmove corridor '{}' high-price overflow reached £{} (< low-pass £{}); overlap complete.",
                        corridorLabel, outcome.maxPricedOnPage(), stopIfHighPriceBelow);
                    break;
                }
                if (outcome.reachedEnd()) {
                    break;
                }
                if (pagePollDelayMs > 0) {
                    Thread.sleep(pagePollDelayMs);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                stateTracker.incrementFailedItems();
                consecutivePageErrors++;
                log.warn("Error scraping Rightmove corridor '{}' page {} (consecutive error {}/3): {}",
                    corridorLabel, humanPage, consecutivePageErrors, e.getMessage());
                if (consecutivePageErrors >= 3) {
                    break;
                }
            }
        }
        return new PassStats(passPagesFetched, passQueued, reportedTotalResults, lastPageUnseenCount, passMinPriced, passMaxPriced);
    }

    private void discoverOnTheMarketCorridors(
            PropertyIngestionPipeline.ScrapePipeline pipeline,
            List<String> locations,
            int corridorOffset,
            int totalCorridors,
            String centerLocation,
            double radiusMiles,
            Set<String> seenIdsInJob,
            Set<String> allowedTypes,
            int maxPrice,
            int minBedrooms,
            List<PropertyIngestionPipeline.DiscoveredCandidate> discoveredQueue) {
        for (int idx = 0; idx < locations.size(); idx++) {
            if (stateTracker.isCancelRequested() || Thread.currentThread().isInterrupted()) {
                log.info("Cancellation requested before starting OnTheMarket corridor {}", idx + 1);
                break;
            }
            String loc = locations.get(idx);
            Set<String> seenIdsInCorridor = new HashSet<>();
            stateTracker.resetCorridorPagination();
            int corridorQueued = 0;
            int oneBasedIdx = corridorOffset + idx + 1;

            int consecutivePageErrors = 0;
            for (int pageIdx = 0; pageIdx < MAX_PAGES_PER_CORRIDOR_OTM; pageIdx++) {
                if (stateTracker.isCancelRequested() || Thread.currentThread().isInterrupted()) {
                    break;
                }
                int humanPage = pageIdx + 1;
                stateTracker.updateDiscoveryPageStart("OnTheMarket", loc, oneBasedIdx, totalCorridors, humanPage, discoveredQueue.size());
                String url = otmClient.buildSearchUrl(loc, radiusMiles, allowedTypes, maxPrice, minBedrooms, pageIdx);

                try {
                    String nextDataJson = fetchWithBoundedJitterRetry(
                        () -> otmClient.fetchSearchPageNextData(url, loc),
                        "OnTheMarket", loc, humanPage
                    );
                    if (nextDataJson == null) {
                        break;
                    }
                    consecutivePageErrors = 0;
                    stateTracker.incrementPagesFetched();

                    PortalListingCandidate.PageCards pageCards = otmClient.parseSearchCards(nextDataJson);
                    PropertyIngestionPipeline.PageCollectOutcome outcome = pipeline.collectPageCandidates(
                        pageCards, otmClient::fetchDetail,
                        seenIdsInCorridor, seenIdsInJob,
                        loc, oneBasedIdx, totalCorridors, humanPage, MAX_PAGES_PER_CORRIDOR_OTM
                    );
                    if (!outcome.discovered().isEmpty()) {
                        persistDiscoveredBatch(outcome.discovered(), centerLocation, radiusMiles);
                        discoveredQueue.addAll(outcome.discovered());
                        corridorQueued += outcome.discovered().size();
                    }
                    log.info("OnTheMarket corridor '{}' page {}/{}: queued {} new listings ({} items on page, {} unseen in corridor, {} total pages fetched)",
                        loc, humanPage,
                        (stateTracker.getCurrentCorridorMaxPages() > 0 ? stateTracker.getCurrentCorridorMaxPages() : "?"),
                        outcome.discovered().size(), outcome.itemsOnPage(), outcome.unseenInCorridorOnPage(), stateTracker.getTotalPagesFetched());

                    if (outcome.reachedEnd()) {
                        break;
                    }
                    if (pagePollDelayMs > 0) {
                        Thread.sleep(pagePollDelayMs);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    stateTracker.incrementFailedItems();
                    consecutivePageErrors++;
                    log.warn("Error scraping OnTheMarket corridor '{}' page {} (consecutive error {}/3): {}",
                        loc, humanPage, consecutivePageErrors, e.getMessage());
                    if (consecutivePageErrors >= 3) {
                        break;
                    }
                }
            }

            log.info("Completed OnTheMarket corridor '{}' ({}/{}): queued {} new listings across {} pages",
                loc, oneBasedIdx, totalCorridors, corridorQueued, stateTracker.getCurrentPage());
            stateTracker.markCorridorCompleted(oneBasedIdx);
        }
    }

    @FunctionalInterface
    private interface PageFetchCall {
        String fetch() throws Exception;
    }

    private String fetchWithBoundedJitterRetry(PageFetchCall call, String portal, String corridor, int humanPage) throws Exception {
        try {
            return call.fetch();
        } catch (InterruptedException ie) {
            throw ie;
        } catch (Exception firstEx) {
            if (stateTracker.isCancelRequested() || Thread.currentThread().isInterrupted()) {
                throw firstEx;
            }
            long jitterMs = 750L + ThreadLocalRandom.current().nextInt(500);
            log.debug("{} corridor '{}' page {} fetch failed ({}); retrying once after {} ms...",
                portal, corridor, humanPage, firstEx.getMessage(), jitterMs);
            Thread.sleep(jitterMs);
            return call.fetch();
        }
    }

    public Map<String, Object> reanalyzeIndexedPropertiesWithLlm(int maxCount) {
        return ingestionPipeline.reanalyzeIndexedPropertiesWithLlm(maxCount, false);
    }

    public Map<String, Object> reanalyzeIndexedPropertiesWithLlm(int maxCount, boolean onlyFailed) {
        return ingestionPipeline.reanalyzeIndexedPropertiesWithLlm(maxCount, onlyFailed);
    }
}
