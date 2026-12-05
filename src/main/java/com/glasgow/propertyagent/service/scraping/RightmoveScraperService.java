package com.glasgow.propertyagent.service.scraping;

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
    private static final int MAX_PAGES_PER_CORRIDOR = 40;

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

    public ScrapeJobStatus startBackgroundScrape(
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

        if (!stateTracker.tryAcquireJobLock()) {
            String rejectMsg = String.format(Locale.ROOT,
                "Background job (%s for '%s', %.1f mi) is already running — parallel fetches and queueing are disabled. Please wait for it to finish.",
                stateTracker.getJobType(), stateTracker.getTargetCenter(), stateTracker.getTargetRadiusMiles());
            log.warn("Rejected parallel scrape request (requested center='{}', radius={} mi): {}", resolvedCenter, resolvedRadius, rejectMsg);
            return stateTracker.buildRejectedSnapshot(rejectMsg);
        }

        boolean handedOffToWorker = false;
        try {
            final List<String> fPropertyTypes = propertyTypes != null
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

            ScrapeJobStatus initialSnapshot = stateTracker.beginScrapeJob(resolvedCenter, resolvedRadius, resolvedProvider, filterDesc.toString());

            Thread.ofVirtual().name("bg-property-scraper").start(() -> {
                try {
                    ScrapePassResult result = scrapeAndIndexProperties(
                        resolvedCenter, resolvedRadius, resolvedProvider, fPropertyTypes, maxPrice, minBedrooms);
                    if (stateTracker.isCancelRequested()) {
                        stateTracker.cancelCompleteJob("Cancelled background fetch", "Cancelled: " + result.statusMessage());
                    } else {
                        stateTracker.completeJob("Completed background fetch & local indexing", result.statusMessage());
                    }
                } catch (Throwable t) {
                    log.error("Background scrape & indexing job failed: {}", t.getMessage(), t);
                    stateTracker.failJob("Background fetch encountered an error: ", t.getMessage());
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
        log.info("Starting radius scrape: provider='{}', center='{}', radius={} mi, types={}, maxPrice={}, minBedrooms={}",
            provider, centerLocation, radiusMiles, propertyTypes, maxPrice, minBedrooms);

        Set<String> seenIdsInJob = ConcurrentHashMap.newKeySet();
        Set<String> allowedTypes = PortalListingCandidate.buildAllowedTypeSet(propertyTypes);
        Map<String, IndexedPropertyRepository.ListingPriceSnapshot> existingSnapshots = ingestionPipeline.loadPriceSnapshotMap();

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
        Thread producerThread = Thread.ofVirtual().name("bg-portal-producer").start(() -> {
            try {
                if (runRm) {
                    if (!rightmoveClient.isAvailable()) {
                        log.error("Cannot scrape Rightmove: Headless Chrome is not available on this system.");
                        stateTracker.setStatusMessage("Cannot scrape Rightmove: Google Chrome not found on system.");
                    } else {
                        produceRightmoveCorridors(
                            pipeline, rmCorridors, totalCombinedCorridors, seenIdsInJob,
                            propertyTypes, maxPrice, minBedrooms
                        );
                    }
                }
                if (runOtm && !stateTracker.isCancelRequested()) {
                    produceOnTheMarketCorridors(
                        pipeline, otmCorridors, rmCorridors.size(), totalCombinedCorridors,
                        radiusMiles, seenIdsInJob, allowedTypes, maxPrice, minBedrooms
                    );
                }
            } catch (Throwable t) {
                pipeline.markProducerFailed(t);
                log.warn("Portal producer encountered error: {}", t.getMessage(), t);
            } finally {
                pipeline.markProducerDone();
            }
        });

        try {
            newlyIndexed = pipeline.consumeUntilDone();
        } finally {
            try {
                if (stateTracker.isCancelRequested() || Thread.currentThread().isInterrupted()) {
                    producerThread.interrupt();
                }
                producerThread.join(TimeUnit.SECONDS.toMillis(5));
                if (producerThread.isAlive()) {
                    producerThread.interrupt();
                    producerThread.join(TimeUnit.SECONDS.toMillis(3));
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                producerThread.interrupt();
            }
            pipeline.drainAndCleanupLeftovers();
            ingestionPipeline.awaitPendingEmbeddings();
        }

        Throwable producerErr = pipeline.getProducerError();
        if (producerErr != null && !stateTracker.isCancelRequested()) {
            throw new IllegalStateException("Portal producer failed: " + producerErr.getMessage(), producerErr);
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

    private void produceRightmoveCorridors(
            PropertyIngestionPipeline.ScrapePipeline pipeline,
            List<RightmovePortalClient.RightmoveCorridor> corridors,
            int totalCorridors,
            Set<String> seenIdsInJob,
            List<String> rawPropertyTypes,
            int maxPrice,
            int minBedrooms) {
        String queryFilters = rightmoveClient.buildRightmoveQueryParams(rawPropertyTypes, maxPrice, minBedrooms);

        for (int idx = 0; idx < corridors.size(); idx++) {
            if (stateTracker.isCancelRequested() || Thread.currentThread().isInterrupted()) {
                log.info("Cancellation requested before starting Rightmove corridor {}", idx + 1);
                break;
            }

            RightmovePortalClient.RightmoveCorridor corridor = corridors.get(idx);
            Set<String> seenIdsInCorridor = new HashSet<>();
            stateTracker.resetCorridorPagination();
            int corridorQueued = 0;
            int oneBasedIdx = idx + 1;

            int consecutivePageErrors = 0;
            for (int pageIdx = 0; pageIdx < MAX_PAGES_PER_CORRIDOR; pageIdx++) {
                if (stateTracker.isCancelRequested() || Thread.currentThread().isInterrupted()) {
                    log.info("Cancellation requested in Rightmove corridor '{}' page {}", corridor.displayName(), pageIdx + 1);
                    break;
                }

                int humanPage = pageIdx + 1;
                stateTracker.updateCorridorPageStart("Rightmove", corridor.displayName(), oneBasedIdx, totalCorridors, humanPage);
                String url = rightmoveClient.buildSearchUrl(corridor, pageIdx, queryFilters);

                try {
                    String nextDataJson = fetchWithBoundedJitterRetry(
                        () -> rightmoveClient.fetchSearchPageNextData(url, corridor.displayName()),
                        "Rightmove", corridor.displayName(), humanPage
                    );
                    if (nextDataJson == null) {
                        break;
                    }
                    consecutivePageErrors = 0;
                    stateTracker.incrementPagesFetched();

                    PortalListingCandidate.PageCards pageCards = rightmoveClient.parseSearchCards(nextDataJson);
                    PropertyIngestionPipeline.PageParseOutcome outcome = pipeline.producePageCandidates(
                        pageCards, rightmoveClient::fetchDetail,
                        seenIdsInCorridor, seenIdsInJob,
                        corridor.displayName(), oneBasedIdx, totalCorridors, humanPage, MAX_PAGES_PER_CORRIDOR
                    );
                    corridorQueued += outcome.newlyIndexed();
                    log.info("Rightmove corridor '{}' page {}/{}: queued {} new listings ({} items on page, {} unseen in corridor, {} total pages fetched)",
                        corridor.displayName(), humanPage,
                        (stateTracker.getCurrentCorridorMaxPages() > 0 ? stateTracker.getCurrentCorridorMaxPages() : "?"),
                        outcome.newlyIndexed(), outcome.itemsOnPage(), outcome.unseenInCorridorOnPage(), stateTracker.getTotalPagesFetched());

                    if (outcome.reachedEnd()) {
                        break;
                    }
                    Thread.sleep(500);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    stateTracker.incrementFailedItems();
                    consecutivePageErrors++;
                    log.warn("Error scraping Rightmove corridor '{}' page {} (consecutive error {}/2): {}",
                        corridor.displayName(), humanPage, consecutivePageErrors, e.getMessage());
                    if (consecutivePageErrors >= 2) {
                        break;
                    }
                }
            }

            log.info("Completed Rightmove corridor '{}' ({}/{}): queued {} new listings across {} pages",
                corridor.displayName(), oneBasedIdx, totalCorridors, corridorQueued, stateTracker.getCurrentPage());
            stateTracker.markCorridorCompleted(oneBasedIdx);
        }
    }

    private void produceOnTheMarketCorridors(
            PropertyIngestionPipeline.ScrapePipeline pipeline,
            List<String> locations,
            int corridorOffset,
            int totalCorridors,
            double radiusMiles,
            Set<String> seenIdsInJob,
            Set<String> allowedTypes,
            int maxPrice,
            int minBedrooms) {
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
            for (int pageIdx = 0; pageIdx < MAX_PAGES_PER_CORRIDOR; pageIdx++) {
                if (stateTracker.isCancelRequested() || Thread.currentThread().isInterrupted()) {
                    break;
                }
                int humanPage = pageIdx + 1;
                stateTracker.updateCorridorPageStart("OnTheMarket", loc, oneBasedIdx, totalCorridors, humanPage);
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
                    PropertyIngestionPipeline.PageParseOutcome outcome = pipeline.producePageCandidates(
                        pageCards, otmClient::fetchDetail,
                        seenIdsInCorridor, seenIdsInJob,
                        loc, oneBasedIdx, totalCorridors, humanPage, MAX_PAGES_PER_CORRIDOR
                    );
                    corridorQueued += outcome.newlyIndexed();
                    log.info("OnTheMarket corridor '{}' page {}/{}: queued {} new listings ({} items on page, {} unseen in corridor, {} total pages fetched)",
                        loc, humanPage,
                        (stateTracker.getCurrentCorridorMaxPages() > 0 ? stateTracker.getCurrentCorridorMaxPages() : "?"),
                        outcome.newlyIndexed(), outcome.itemsOnPage(), outcome.unseenInCorridorOnPage(), stateTracker.getTotalPagesFetched());

                    if (outcome.reachedEnd()) {
                        break;
                    }
                    Thread.sleep(350);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    stateTracker.incrementFailedItems();
                    consecutivePageErrors++;
                    log.warn("Error scraping OnTheMarket corridor '{}' page {} (consecutive error {}/2): {}",
                        loc, humanPage, consecutivePageErrors, e.getMessage());
                    if (consecutivePageErrors >= 2) {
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
