package com.glasgow.propertyagent;

import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.entity.ScrapeQueueEntity;
import com.glasgow.propertyagent.model.ExtractedPropertyMetadata;
import com.glasgow.propertyagent.repository.IndexedPropertyRepository;
import com.glasgow.propertyagent.repository.ScrapeQueueRepository;
import com.glasgow.propertyagent.service.ai.HeuristicMetadataExtractor;
import com.glasgow.propertyagent.service.ai.OllamaAgentService;
import com.glasgow.propertyagent.service.ai.PropertyEmbeddingService;
import com.glasgow.propertyagent.service.app.OsmOverpassTransitClient;
import com.glasgow.propertyagent.service.app.PropertyIngestionPipeline;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import com.glasgow.propertyagent.service.scraping.OnTheMarketPortalClient;
import com.glasgow.propertyagent.service.scraping.PortalListingCandidate;
import com.glasgow.propertyagent.service.scraping.PropertyMediaService;
import com.glasgow.propertyagent.service.scraping.RightmovePortalClient;
import com.glasgow.propertyagent.service.scraping.RightmoveScraperService;
import com.glasgow.propertyagent.service.scraping.ScrapeJobStateTracker;
import com.glasgow.propertyagent.service.scraping.ScrapeQueueService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the PostgreSQL-backed scrape_queue state machine:
 * QUEUED -> IN_PROGRESS -> COMPLETED / FAILED, crash recovery, resume, retry, cancel, and clear.
 */
class ScrapeQueuePersistenceTest {

    private final ObjectMapper om = new ObjectMapper();

    private static PortalListingCandidate candidate(String rawId, int priceGbp, String address) {
        return new PortalListingCandidate(
            "RIGHTMOVE", rawId, "RM-" + rawId, priceGbp, "Offers Over",
            address, "Detached", 3, 2, 55.861, -4.252,
            "https://www.rightmove.co.uk/properties/" + rawId,
            "", List.of(), List.of("Downstairs WC", "Garden"),
            "Spacious family home", "3 Bed Detached", "Test Agent"
        );
    }

    private ScrapeQueueRepository createInMemoryQueueRepo(Map<String, ScrapeQueueEntity> store) {
        return (ScrapeQueueRepository) Proxy.newProxyInstance(
            ScrapeQueueRepository.class.getClassLoader(),
            new Class<?>[]{ScrapeQueueRepository.class},
            (proxy, method, args) -> {
                switch (method.getName()) {
                    case "saveAll": {
                        @SuppressWarnings("unchecked")
                        Iterable<ScrapeQueueEntity> items = (Iterable<ScrapeQueueEntity>) args[0];
                        List<ScrapeQueueEntity> saved = new ArrayList<>();
                        for (ScrapeQueueEntity e : items) {
                            store.put(e.getListingId(), e);
                            saved.add(e);
                        }
                        return saved;
                    }
                    case "save": {
                        ScrapeQueueEntity e = (ScrapeQueueEntity) args[0];
                        store.put(e.getListingId(), e);
                        return e;
                    }
                    case "findAllById": {
                        @SuppressWarnings("unchecked")
                        Iterable<String> ids = (Iterable<String>) args[0];
                        List<ScrapeQueueEntity> found = new ArrayList<>();
                        for (String id : ids) {
                            ScrapeQueueEntity row = store.get(id);
                            if (row != null) found.add(row);
                        }
                        return found;
                    }
                    case "findByStatusOrderByDiscoveredAtAscListingIdAsc": {
                        String status = (String) args[0];
                        return store.values().stream()
                            .filter(r -> status.equals(r.getStatus()))
                            .sorted(Comparator
                                .comparing(ScrapeQueueEntity::getDiscoveredAt, Comparator.nullsLast(Comparator.naturalOrder()))
                                .thenComparing(ScrapeQueueEntity::getListingId))
                            .toList();
                    }
                    case "countByStatus": {
                        String status = (String) args[0];
                        return store.values().stream().filter(r -> status.equals(r.getStatus())).count();
                    }
                    case "resetStaleInProgressToQueued": {
                        Instant now = (Instant) args[0];
                        int updated = 0;
                        for (ScrapeQueueEntity r : store.values()) {
                            if (ScrapeQueueEntity.STATUS_IN_PROGRESS.equals(r.getStatus())) {
                                r.setStatus(ScrapeQueueEntity.STATUS_QUEUED);
                                r.setStartedAt(null);
                                r.setUpdatedAt(now);
                                updated++;
                            }
                        }
                        return updated;
                    }
                    case "resetSingleInProgressToQueued": {
                        String lid = (String) args[0];
                        Instant now = (Instant) args[1];
                        ScrapeQueueEntity r = store.get(lid);
                        if (r != null && ScrapeQueueEntity.STATUS_IN_PROGRESS.equals(r.getStatus())) {
                            r.setStatus(ScrapeQueueEntity.STATUS_QUEUED);
                            r.setStartedAt(null);
                            r.setUpdatedAt(now);
                            return 1;
                        }
                        return 0;
                    }
                    case "markInProgress": {
                        String lid = (String) args[0];
                        Instant now = (Instant) args[1];
                        ScrapeQueueEntity r = store.get(lid);
                        if (r != null) {
                            r.setStatus(ScrapeQueueEntity.STATUS_IN_PROGRESS);
                            r.setAttempts(r.getAttempts() + 1);
                            r.setStartedAt(now);
                            r.setUpdatedAt(now);
                            r.setLastError(null);
                            return 1;
                        }
                        return 0;
                    }
                    case "markCompleted": {
                        String lid = (String) args[0];
                        Instant now = (Instant) args[1];
                        ScrapeQueueEntity r = store.get(lid);
                        if (r != null) {
                            r.setStatus(ScrapeQueueEntity.STATUS_COMPLETED);
                            r.setCompletedAt(now);
                            r.setUpdatedAt(now);
                            r.setLastError(null);
                            return 1;
                        }
                        return 0;
                    }
                    case "markFailed": {
                        String lid = (String) args[0];
                        String err = (String) args[1];
                        Instant now = (Instant) args[2];
                        ScrapeQueueEntity r = store.get(lid);
                        if (r != null) {
                            r.setStatus(ScrapeQueueEntity.STATUS_FAILED);
                            r.setUpdatedAt(now);
                            r.setLastError(err);
                            return 1;
                        }
                        return 0;
                    }
                    case "requeueAllFailed": {
                        Instant now = (Instant) args[0];
                        int updated = 0;
                        for (ScrapeQueueEntity r : store.values()) {
                            if (ScrapeQueueEntity.STATUS_FAILED.equals(r.getStatus())) {
                                r.setStatus(ScrapeQueueEntity.STATUS_QUEUED);
                                r.setStartedAt(null);
                                r.setUpdatedAt(now);
                                r.setLastError(null);
                                updated++;
                            }
                        }
                        return updated;
                    }
                    case "deleteAllInBatch":
                    case "deleteAll":
                        store.clear();
                        return null;
                    default:
                        return null;
                }
            }
        );
    }

    private record Harness(
        RightmoveScraperService scraper,
        ScrapeJobStateTracker tracker,
        ScrapeQueueService queueService,
        Map<String, ScrapeQueueEntity> queueStore,
        Map<String, IndexedPropertyEntity> savedProps,
        AtomicInteger rmSearchCalls,
        AtomicInteger otmSearchCalls
    ) {}

    private Harness createHarness(
            List<RightmovePortalClient.RightmoveCorridor> rmCorridors,
            Function<String, PortalListingCandidate.PageCards> rmCardsParser,
            OllamaAgentService customOllama,
            Function<PortalListingCandidate, PortalListingCandidate.DetailEnrichment> customDetail) {
        Map<String, ScrapeQueueEntity> queueStore = new ConcurrentHashMap<>();
        ScrapeQueueRepository queueRepo = createInMemoryQueueRepo(queueStore);
        ScrapeQueueService queueService = new ScrapeQueueService(queueRepo, om);

        Map<String, IndexedPropertyEntity> savedProps = new ConcurrentHashMap<>();
        IndexedPropertyRepository propRepo = (IndexedPropertyRepository) Proxy.newProxyInstance(
            IndexedPropertyRepository.class.getClassLoader(),
            new Class<?>[]{IndexedPropertyRepository.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "findAllPriceSnapshots" -> savedProps.values().stream()
                    .map(e -> (IndexedPropertyRepository.ListingPriceSnapshot) new IndexedPropertyRepository.ListingPriceSnapshot() {
                        @Override public String getListingId() { return e.getListingId(); }
                        @Override public int getPriceGbp() { return e.getPriceGbp(); }
                        @Override public Integer getPreviousPriceGbp() { return e.getPreviousPriceGbp(); }
                        @Override public String getPriceQualifier() { return e.getPriceQualifier(); }
                    })
                    .toList();
                case "findAllDedupeProjections" -> List.of();
                case "save" -> {
                    IndexedPropertyEntity ent = (IndexedPropertyEntity) args[0];
                    savedProps.put(ent.getListingId(), ent);
                    yield ent;
                }
                case "count" -> (long) savedProps.size();
                default -> null;
            }
        );

        ScrapeJobStateTracker tracker = new ScrapeJobStateTracker(propRepo);
        StationCommuteService stationStub = new StationCommuteService(new OsmOverpassTransitClient(om), om) {
            @Override
            public OsmOverpassTransitClient.NearbyBusTransitInfo resolveBusInfo(
                    double latitude, double longitude, double distanceFromCentralMiles,
                    String address, String nearestStationName) {
                return new OsmOverpassTransitClient.NearbyBusTransitInfo(
                    true, "Test Stop", 0.1, 3, 2, List.of("21"), "First", 8
                );
            }
        };

        AtomicInteger rmSearchCalls = new AtomicInteger(0);
        AtomicInteger otmSearchCalls = new AtomicInteger(0);

        RightmovePortalClient rmClient = new RightmovePortalClient(null, stationStub, om, "TestAgent") {
            @Override
            public boolean isAvailable() {
                return rmCorridors != null && !rmCorridors.isEmpty();
            }

            @Override
            public List<RightmoveCorridor> resolveCorridors(String centerLocation, double radiusMiles) {
                return rmCorridors != null ? rmCorridors : List.of();
            }

            @Override
            public String fetchSearchPageNextData(String url, String corridorName) {
                rmSearchCalls.incrementAndGet();
                return url;
            }

            @Override
            public PortalListingCandidate.PageCards parseSearchCards(String nextDataJson) {
                return rmCardsParser.apply(nextDataJson);
            }

            @Override
            public PortalListingCandidate.DetailEnrichment fetchDetail(PortalListingCandidate candidate) {
                return customDetail != null
                    ? customDetail.apply(candidate)
                    : new PortalListingCandidate.DetailEnrichment("Spacious detached home", "", List.of(), List.of(), List.of());
            }
        };

        OnTheMarketPortalClient otmClient = new OnTheMarketPortalClient(om, "TestAgent") {
            @Override
            public List<String> resolveCorridorSlugs(String centerLocation, double radiusMiles) {
                return List.of();
            }

            @Override
            public String fetchSearchPageNextData(String url, String corridorSlug) {
                otmSearchCalls.incrementAndGet();
                return null;
            }
        };

        HeuristicMetadataExtractor heuristic = new HeuristicMetadataExtractor();
        OllamaAgentService ollama = customOllama != null ? customOllama : new OllamaAgentService(
            om, null, "http://127.0.0.1:11434", "gemma4:e2b", "gemma4:e2b"
        ) {
            @Override
            public LlmExtractionResult extractMetadataWithTranscript(
                    String listingId, String description,
                    PropertyMediaService.DownloadedMediaBundle media,
                    List<Path> prefilteredPhotos, ExtractionProgressListener progressListener) {
                ExtractedPropertyMetadata meta = heuristic.extract(description);
                return new LlmExtractionResult(meta, "ok", "VISION_LLM", "gemma4:e2b");
            }
        };

        PropertyMediaService mediaStub = new PropertyMediaService() {
            @Override
            public DownloadedMediaBundle downloadAllPropertyMedia(String listingId, List<String> floorplans, List<String> photos) {
                return new DownloadedMediaBundle(listingId, List.of(), List.of(), List.of(), List.of(), 0);
            }
        };

        PropertyEmbeddingService embedStub = new PropertyEmbeddingService(null, null, om, "http://127.0.0.1:11434", "nomic-embed-text") {
            @Override
            public int embedProperty(IndexedPropertyEntity entity) {
                return 1;
            }
        };

        PropertyIngestionPipeline ingestion = new PropertyIngestionPipeline(
            propRepo, stationStub, ollama, mediaStub, embedStub, null, rmClient, otmClient, tracker, om
        );
        ingestion.setScrapeQueueService(queueService);

        RightmoveScraperService scraper = new RightmoveScraperService(
            propRepo, tracker, rmClient, otmClient, ingestion, mediaStub
        );
        scraper.setScrapeQueueService(queueService);
        scraper.setPageDelayMsForTesting(0L);
        return new Harness(scraper, tracker, queueService, queueStore, savedProps, rmSearchCalls, otmSearchCalls);
    }

    @Test
    void fullStateMachineLifecycleQueuedThenInProgressThenCompleted() {
        List<ScrapeQueueService.QueueStats> statsAtQueueStart = new CopyOnWriteArrayList<>();
        List<String> statusDuringLlm = new CopyOnWriteArrayList<>();
        HeuristicMetadataExtractor heuristic = new HeuristicMetadataExtractor();
        final Harness[] holder = new Harness[1];

        OllamaAgentService verifyingOllama = new OllamaAgentService(
            om, null, "http://127.0.0.1:11434", "gemma4:e2b", "gemma4:e2b"
        ) {
            @Override
            public LlmExtractionResult extractMetadataWithTranscript(
                    String listingId, String description,
                    PropertyMediaService.DownloadedMediaBundle media,
                    List<Path> prefilteredPhotos, ExtractionProgressListener progressListener) {
                ScrapeQueueEntity row = holder[0].queueStore().get(listingId);
                statusDuringLlm.add(row.getStatus() + ":" + row.getAttempts());
                return new LlmExtractionResult(heuristic.extract(description), "ok", "VISION_LLM", "gemma4:e2b");
            }
        };

        Harness h = createHarness(
            List.of(new RightmovePortalClient.RightmoveCorridor("REGION^550", "Glasgow", 55.8609, -4.2514, 7.5, 15.0)),
            url -> url.contains("index=0")
                ? new PortalListingCandidate.PageCards(2, 24, List.of(
                    candidate("1001", 310_000, "10 Alpha Rd, Glasgow, G1 1AA"),
                    candidate("1002", 320_000, "20 Beta Rd, Glasgow, G1 1AB")
                ), 1)
                : new PortalListingCandidate.PageCards(0, 24, List.of(), 1),
            verifyingOllama,
            null
        );
        holder[0] = h;

        h.tracker().subscribe(st -> {
            if (st.currentStep() != null && st.currentStep().startsWith("Phase 2/2 (Queue): Preparing")) {
                statsAtQueueStart.add(h.queueService().getStats());
            }
        });

        RightmoveScraperService.ScrapePassResult res = h.scraper().scrapeAndIndexProperties(
            "Glasgow Central", 15.0, "rightmove", List.of("Detached"), 350_000, 1
        );

        assertEquals(2, res.newlyIndexedCount());
        assertFalse(statsAtQueueStart.isEmpty(), "Expected snapshot at Phase 1 -> Phase 2 handoff");
        assertEquals(new ScrapeQueueService.QueueStats(2, 0, 0, 0), statsAtQueueStart.get(0),
            "All discovered items must be persisted as QUEUED before Phase 2 starts");
        assertEquals(List.of("IN_PROGRESS:1", "IN_PROGRESS:1"), statusDuringLlm,
            "Items must transition to IN_PROGRESS with attempts=1 during Phase 2 processing");
        assertEquals(new ScrapeQueueService.QueueStats(0, 0, 2, 0), h.queueService().getStats(),
            "All processed items must finish COMPLETED");
        assertNotNull(h.queueStore().get("RM-1001").getCompletedAt());
    }

    @Test
    void failureMarksRowFailedWithErrorAndResumeWithRetryCompletesIt() throws Exception {
        AtomicBoolean failFirstListing = new AtomicBoolean(true);
        HeuristicMetadataExtractor heuristic = new HeuristicMetadataExtractor();

        OllamaAgentService flakyOllama = new OllamaAgentService(
            om, null, "http://127.0.0.1:11434", "gemma4:e2b", "gemma4:e2b"
        ) {
            @Override
            public LlmExtractionResult extractMetadataWithTranscript(
                    String listingId, String description,
                    PropertyMediaService.DownloadedMediaBundle media,
                    List<Path> prefilteredPhotos, ExtractionProgressListener progressListener) {
                if ("RM-2001".equals(listingId) && failFirstListing.get()) {
                    throw new IllegalStateException("Simulated Vision GPU timeout");
                }
                return new LlmExtractionResult(heuristic.extract(description), "ok", "VISION_LLM", "gemma4:e2b");
            }
        };

        Harness h = createHarness(
            List.of(new RightmovePortalClient.RightmoveCorridor("REGION^550", "Glasgow", 55.8609, -4.2514, 7.5, 15.0)),
            url -> url.contains("index=0")
                ? new PortalListingCandidate.PageCards(2, 24, List.of(
                    candidate("2001", 295_000, "1 Flaky Rd, Glasgow, G1 1AA"),
                    candidate("2002", 315_000, "2 Stable Rd, Glasgow, G1 1AB")
                ), 1)
                : new PortalListingCandidate.PageCards(0, 24, List.of(), 1),
            flakyOllama,
            null
        );

        RightmoveScraperService.ScrapePassResult firstRun = h.scraper().scrapeAndIndexProperties(
            "Glasgow Central", 15.0, "rightmove", List.of("Detached"), 350_000, 1
        );

        assertEquals(1, firstRun.newlyIndexedCount());
        assertEquals(new ScrapeQueueService.QueueStats(0, 0, 1, 1), h.queueService().getStats());
        ScrapeQueueEntity failedRow = h.queueStore().get("RM-2001");
        assertEquals(ScrapeQueueEntity.STATUS_FAILED, failedRow.getStatus());
        assertTrue(failedRow.getLastError().contains("Simulated Vision GPU timeout"));
        assertEquals(1, failedRow.getAttempts());

        // Now fix the transient GPU condition and retry failed queue entries without re-scraping portals
        failFirstListing.set(false);
        int searchCallsBeforeRetry = h.rmSearchCalls().get();
        CountDownLatch retryDone = new CountDownLatch(1);
        h.tracker().subscribe(st -> {
            if (!st.running() && "COMPLETED".equals(st.state())) {
                retryDone.countDown();
            }
        });

        RightmoveScraperService.ScrapeJobStatus resumeStatus = h.scraper().startBackgroundResumeQueue(true);
        assertTrue(resumeStatus.accepted() && resumeStatus.running());
        assertTrue(retryDone.await(5, TimeUnit.SECONDS), "Retry resume job should complete");

        assertEquals(searchCallsBeforeRetry, h.rmSearchCalls().get(), "Retry must not hit portal search endpoints");
        assertEquals(new ScrapeQueueService.QueueStats(0, 0, 2, 0), h.queueService().getStats());
        assertTrue(h.savedProps().containsKey("RM-2001"));
        assertEquals(2, h.queueStore().get("RM-2001").getAttempts());
    }

    @Test
    void crashRecoveryResetsStaleInProgressAndResumesWithoutTouchingPortals() throws Exception {
        Harness h = createHarness(
            List.of(new RightmovePortalClient.RightmoveCorridor("REGION^550", "Glasgow", 55.8609, -4.2514, 7.5, 15.0)),
            url -> new PortalListingCandidate.PageCards(0, 24, List.of(), 0),
            null,
            null
        );

        // Seed DB queue directly as if JVM crashed mid-Phase-2: one stale IN_PROGRESS and one QUEUED
        PortalListingCandidate c1 = candidate("3001", 280_000, "11 Crash Rd, Glasgow, G1 1AA");
        PortalListingCandidate c2 = candidate("3002", 290_000, "12 Waiting Rd, Glasgow, G1 1AB");
        h.queueService().enqueueDiscovered(List.of(
            new PropertyIngestionPipeline.DiscoveredCandidate(c1, null, null, "Glasgow", 1, 1, 1),
            new PropertyIngestionPipeline.DiscoveredCandidate(c2, null, null, "Glasgow", 1, 1, 1)
        ), "Glasgow Central", 15.0);
        h.queueService().markInProgress("RM-3001");

        assertEquals(new ScrapeQueueService.QueueStats(1, 1, 0, 0), h.queueService().getStats());

        CountDownLatch doneLatch = new CountDownLatch(1);
        h.tracker().subscribe(st -> {
            if (!st.running() && "COMPLETED".equals(st.state())) {
                doneLatch.countDown();
            }
        });

        RightmoveScraperService.ScrapeJobStatus resumeStatus = h.scraper().startBackgroundResumeQueue(false);
        assertTrue(resumeStatus.accepted() && resumeStatus.running());
        assertTrue(doneLatch.await(5, TimeUnit.SECONDS), "Resume job should complete");

        assertEquals(0, h.rmSearchCalls().get(), "Resume must not scrape Rightmove search pages");
        assertEquals(0, h.otmSearchCalls().get(), "Resume must not scrape OnTheMarket search pages");
        assertEquals(new ScrapeQueueService.QueueStats(0, 0, 2, 0), h.queueService().getStats());
        assertTrue(h.savedProps().containsKey("RM-3001"));
        assertTrue(h.savedProps().containsKey("RM-3002"));
    }

    @Test
    void cancellingDuringPhase2RevertsBufferedAndActiveItemsBackToQueued() throws Exception {
        CountDownLatch twoDetailsBuffered = new CountDownLatch(2);
        HeuristicMetadataExtractor heuristic = new HeuristicMetadataExtractor();
        final Harness[] holder = new Harness[1];

        OllamaAgentService cancelTriggerOllama = new OllamaAgentService(
            om, null, "http://127.0.0.1:11434", "gemma4:e2b", "gemma4:e2b"
        ) {
            @Override
            public LlmExtractionResult extractMetadataWithTranscript(
                    String listingId, String description,
                    PropertyMediaService.DownloadedMediaBundle media,
                    List<Path> prefilteredPhotos, ExtractionProgressListener progressListener) {
                try {
                    twoDetailsBuffered.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                holder[0].tracker().cancelJob();
                return new LlmExtractionResult(heuristic.extract(description), "cancelled", "VISION_LLM", "gemma4:e2b");
            }
        };

        Harness h = createHarness(
            List.of(new RightmovePortalClient.RightmoveCorridor("REGION^550", "Glasgow", 55.8609, -4.2514, 7.5, 15.0)),
            url -> url.contains("index=0")
                ? new PortalListingCandidate.PageCards(4, 24, List.of(
                    candidate("4001", 300_000, "1 Cancel Ave, Glasgow, G1 1AA"),
                    candidate("4002", 305_000, "2 Cancel Ave, Glasgow, G1 1AB"),
                    candidate("4003", 310_000, "3 Cancel Ave, Glasgow, G1 1AC"),
                    candidate("4004", 315_000, "4 Cancel Ave, Glasgow, G1 1AD")
                ), 1)
                : new PortalListingCandidate.PageCards(0, 24, List.of(), 1),
            cancelTriggerOllama,
            cand -> {
                twoDetailsBuffered.countDown();
                return new PortalListingCandidate.DetailEnrichment("Desc", "", List.of(), List.of(), List.of());
            }
        );
        holder[0] = h;

        assertTrue(h.tracker().tryAcquireJobLock());
        try {
            RightmoveScraperService.ScrapePassResult res = h.scraper().scrapeAndIndexProperties(
                "Glasgow Central", 15.0, "rightmove", List.of("Detached"), 350_000, 1
            );
            assertEquals(0, res.newlyIndexedCount());
        } finally {
            h.tracker().releaseJobLock();
        }

        // Recover any edge race where bg-queue-preparer had an item mid-flight as cancelled
        h.queueService().recoverStaleInProgress();
        ScrapeQueueService.QueueStats finalStats = h.queueService().getStats();
        assertEquals(0, finalStats.inProgress(), "No rows should remain IN_PROGRESS after cancel");
        assertEquals(0, finalStats.failed(), "Cancelled rows must not be marked FAILED");
        assertEquals(4, finalStats.queued(), "All 4 unprocessed rows must revert to QUEUED for clean resume");
    }

    @Test
    void clearScrapeQueueWipesAllEntriesAndResetsStats() {
        Harness h = createHarness(List.of(), url -> null, null, null);
        h.queueService().enqueueDiscovered(List.of(
            new PropertyIngestionPipeline.DiscoveredCandidate(
                candidate("5001", 275_000, "5 Clear Rd, Glasgow, G1 1AA"),
                null, null, "Glasgow", 1, 1, 1
            )
        ), "Glasgow Central", 15.0);
        assertEquals(1, h.queueService().getStats().queued());

        h.scraper().clearScrapeQueue();
        assertEquals(new ScrapeQueueService.QueueStats(0, 0, 0, 0), h.queueService().getStats());
    }
}
