package com.glasgow.propertyagent;

import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.model.ExtractedPropertyMetadata;
import com.glasgow.propertyagent.repository.IndexedPropertyRepository;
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
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the two-phase "Discover All Pages First -> Job Queue Processing" architecture
 * and completeness fixes across Rightmove and OnTheMarket pagination.
 */
class TwoPhaseScrapePipelineTest {

    private final ObjectMapper om = new ObjectMapper();

    private static PortalListingCandidate candidate(
            String portal,
            String rawId,
            int priceGbp,
            String address,
            String type,
            int bedrooms,
            double lat,
            double lon) {
        String prefix = "ONTHEMARKET".equalsIgnoreCase(portal) ? "OTM-" : "RM-";
        return new PortalListingCandidate(
            portal, rawId, prefix + rawId, priceGbp, "Offers Over",
            address, type, bedrooms, 2, lat, lon,
            "https://example.test/" + prefix + rawId,
            "", List.of(), List.of("Downstairs WC", "Garden"),
            "Lovely family home", bedrooms + " Bed " + type, "Test Agent"
        );
    }

    private record TestHarness(
        RightmoveScraperService scraper,
        ScrapeJobStateTracker tracker,
        List<IndexedPropertyEntity> savedEntities,
        AtomicInteger detailCallCount,
        AtomicInteger llmCallCount
    ) {}

    private TestHarness createHarness(
            List<RightmovePortalClient.RightmoveCorridor> rmCorridors,
            Function<String, String> rmSearchResponder,
            Function<String, PortalListingCandidate.PageCards> rmCardsParser,
            List<String> otmCorridors,
            Function<String, String> otmSearchResponder,
            Function<String, PortalListingCandidate.PageCards> otmCardsParser,
            List<String> eventLog) {
        List<IndexedPropertyEntity> savedEntities = Collections.synchronizedList(new ArrayList<>());
        IndexedPropertyRepository repoStub = (IndexedPropertyRepository) Proxy.newProxyInstance(
            IndexedPropertyRepository.class.getClassLoader(),
            new Class<?>[]{IndexedPropertyRepository.class},
            (proxy, method, args) -> {
                switch (method.getName()) {
                    case "findAllPriceSnapshots":
                    case "findAllDedupeProjections":
                        return List.of();
                    case "save":
                        if (args != null && args.length == 1) {
                            IndexedPropertyEntity entity = (IndexedPropertyEntity) args[0];
                            savedEntities.add(entity);
                            return entity;
                        }
                        return null;
                    case "count":
                        return (long) savedEntities.size();
                    default:
                        return null;
                }
            }
        );

        ScrapeJobStateTracker tracker = new ScrapeJobStateTracker(repoStub);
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

        AtomicInteger detailCallCount = new AtomicInteger(0);
        AtomicInteger llmCallCount = new AtomicInteger(0);
        HeuristicMetadataExtractor heuristic = new HeuristicMetadataExtractor();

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
            public String fetchSearchPageNextData(String url, String corridorName) throws Exception {
                eventLog.add("RM_SEARCH:" + corridorName + "|" + url);
                return rmSearchResponder.apply(url);
            }

            @Override
            public PortalListingCandidate.PageCards parseSearchCards(String nextDataJson) {
                return rmCardsParser.apply(nextDataJson);
            }

            @Override
            public PortalListingCandidate.DetailEnrichment fetchDetail(PortalListingCandidate candidate) {
                detailCallCount.incrementAndGet();
                eventLog.add("RM_DETAIL:" + candidate.listingId());
                return new PortalListingCandidate.DetailEnrichment("Spacious interior with WC", "", List.of(), List.of(), List.of());
            }
        };

        OnTheMarketPortalClient otmClient = new OnTheMarketPortalClient(om, "TestAgent") {
            @Override
            public List<String> resolveCorridorSlugs(String centerLocation, double radiusMiles) {
                return otmCorridors != null ? otmCorridors : List.of();
            }

            @Override
            public String fetchSearchPageNextData(String url, String corridorSlug) throws Exception {
                eventLog.add("OTM_SEARCH:" + corridorSlug + "|" + url);
                return otmSearchResponder.apply(url);
            }

            @Override
            public PortalListingCandidate.PageCards parseSearchCards(String nextDataJson) {
                return otmCardsParser.apply(nextDataJson);
            }

            @Override
            public PortalListingCandidate.DetailEnrichment fetchDetail(PortalListingCandidate candidate) {
                detailCallCount.incrementAndGet();
                eventLog.add("OTM_DETAIL:" + candidate.listingId());
                return new PortalListingCandidate.DetailEnrichment("Bright OTM property", "", List.of(), List.of(), List.of());
            }
        };

        OllamaAgentService ollamaStub = new OllamaAgentService(
            om, null, "http://127.0.0.1:11434", "gemma4:e2b", "gemma4:e2b"
        ) {
            @Override
            public LlmExtractionResult extractMetadataWithTranscript(
                    String listingId,
                    String description,
                    PropertyMediaService.DownloadedMediaBundle media,
                    List<Path> prefilteredPhotos,
                    ExtractionProgressListener progressListener) {
                llmCallCount.incrementAndGet();
                eventLog.add("LLM:" + listingId);
                ExtractedPropertyMetadata meta = heuristic.extract(description);
                return new LlmExtractionResult(meta, "test transcript", "VISION_LLM", "gemma4:e2b");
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
            repoStub, stationStub, ollamaStub, mediaStub, embedStub, null, rmClient, otmClient, tracker, om
        );
        RightmoveScraperService scraper = new RightmoveScraperService(
            repoStub, tracker, rmClient, otmClient, ingestion, mediaStub
        );
        scraper.setPageDelayMsForTesting(0L);
        return new TestHarness(scraper, tracker, savedEntities, detailCallCount, llmCallCount);
    }

    @Test
    void discoveryFetchesAllCorridorsAndPagesBeforeAnyDetailOrLlmWorkStarts() {
        List<String> events = new CopyOnWriteArrayList<>();
        List<String> stepSnapshots = new CopyOnWriteArrayList<>();
        final ScrapeJobStateTracker[] trackerHolder = new ScrapeJobStateTracker[1];

        List<RightmovePortalClient.RightmoveCorridor> rmCorridors = List.of(
            new RightmovePortalClient.RightmoveCorridor("REGION^550", "Corridor A", 55.8609, -4.2514, 7.5, 15.0),
            new RightmovePortalClient.RightmoveCorridor("REGION^1021", "Corridor B", 55.8456, -4.4239, 7.5, 3.0)
        );
        List<String> otmCorridors = List.of("glasgow", "bearsden");

        TestHarness h = createHarness(
            rmCorridors,
            url -> {
                if (trackerHolder[0] != null) {
                    stepSnapshots.add(trackerHolder[0].getSnapshot().currentStep());
                }
                return url;
            },
            url -> {
                if (url.contains("REGION%5E550") && url.contains("index=0")) {
                    return new PortalListingCandidate.PageCards(2, 24, List.of(
                        candidate("RIGHTMOVE", "101", 310_000, "10 Oak Rd, Rutherglen, G73 3AA", "Detached", 3, 55.8285, -4.2130)
                    ), 2);
                }
                if (url.contains("REGION%5E550") && url.contains("index=24")) {
                    return new PortalListingCandidate.PageCards(2, 24, List.of(
                        candidate("RIGHTMOVE", "102", 320_000, "12 Pine Rd, Rutherglen, G73 3AB", "Detached", 4, 55.8295, -4.2140)
                    ), 2);
                }
                if (url.contains("REGION%5E1021") && url.contains("index=0")) {
                    return new PortalListingCandidate.PageCards(1, 24, List.of(
                        candidate("RIGHTMOVE", "103", 280_000, "15 Elm St, Paisley, PA1 1AA", "Bungalow", 3, 55.8456, -4.4239)
                    ), 1);
                }
                return new PortalListingCandidate.PageCards(0, 24, List.of(), 0);
            },
            otmCorridors,
            url -> {
                if (trackerHolder[0] != null) {
                    stepSnapshots.add(trackerHolder[0].getSnapshot().currentStep());
                }
                return url;
            },
            url -> {
                if (url.contains("/glasgow/") && !url.contains("page=")) {
                    return new PortalListingCandidate.PageCards(2, 30, List.of(
                        candidate("ONTHEMARKET", "201", 295_000, "8 Birch Ave, Cambuslang, G72 8BA", "Detached", 3, 55.8180, -4.1680)
                    ));
                }
                if (url.contains("/bearsden/") && !url.contains("page=")) {
                    return new PortalListingCandidate.PageCards(1, 30, List.of(
                        candidate("ONTHEMARKET", "202", 340_000, "22 Roman Rd, Bearsden, G61 2BA", "Bungalow", 3, 55.9180, -4.3330)
                    ));
                }
                return new PortalListingCandidate.PageCards(0, 30, List.of());
            },
            events
        );

        trackerHolder[0] = h.tracker();
        h.tracker().subscribe(st -> {
            if (st.currentStep() != null && !st.currentStep().isBlank()) {
                stepSnapshots.add(st.currentStep());
            }
        });

        RightmoveScraperService.ScrapePassResult res = h.scraper().scrapeAndIndexProperties(
            "Glasgow Central", 15.0, "all", List.of("Detached", "Bungalow"), 350_000, 1
        );

        assertEquals(5, res.newlyIndexedCount());
        assertEquals(5, h.savedEntities().size());
        assertEquals(5, h.detailCallCount().get());
        assertEquals(5, h.llmCallCount().get());

        int lastSearchIdx = -1;
        int firstProcessingIdx = Integer.MAX_VALUE;
        for (int i = 0; i < events.size(); i++) {
            String ev = events.get(i);
            if (ev.startsWith("RM_SEARCH:") || ev.startsWith("OTM_SEARCH:")) {
                lastSearchIdx = i;
            } else if (ev.startsWith("RM_DETAIL:") || ev.startsWith("OTM_DETAIL:") || ev.startsWith("LLM:")) {
                firstProcessingIdx = Math.min(firstProcessingIdx, i);
            }
        }
        assertTrue(lastSearchIdx >= 0, "Expected search events");
        assertTrue(firstProcessingIdx > lastSearchIdx,
            "All Phase 1 search page fetches must complete before any Phase 2 detail fetch or Vision/LLM runs. Events: " + events);
        assertTrue(stepSnapshots.stream().anyMatch(s -> s.contains("Phase 1/2")), "Expected Phase 1/2 step updates");
        assertTrue(stepSnapshots.stream().anyMatch(s -> s.contains("Phase 2/2")), "Expected Phase 2/2 step updates");
    }

    @Test
    void otmFetchesAllPagesEvenWhenTotalResultsUnderestimatesPagination() {
        List<String> events = new CopyOnWriteArrayList<>();

        PortalListingCandidate promotedShared = candidate(
            "ONTHEMARKET", "900", 290_000, "1 Promoted Way, Glasgow, G1 1AA", "Detached", 3, 55.861, -4.252
        );
        PortalListingCandidate uniqueP1 = candidate(
            "ONTHEMARKET", "901", 300_000, "2 First St, Glasgow, G1 1AB", "Detached", 3, 55.862, -4.253
        );
        PortalListingCandidate uniqueP2 = candidate(
            "ONTHEMARKET", "902", 310_000, "3 Second St, Glasgow, G1 1AC", "Detached", 3, 55.863, -4.254
        );
        PortalListingCandidate uniqueP3 = candidate(
            "ONTHEMARKET", "903", 320_000, "4 Third St, Glasgow, G1 1AD", "Detached", 4, 55.864, -4.255
        );

        TestHarness h = createHarness(
            List.of(),
            url -> null,
            url -> new PortalListingCandidate.PageCards(0, 24, List.of()),
            List.of("glasgow"),
            url -> url,
            url -> {
                if (url.contains("page=4")) {
                    return new PortalListingCandidate.PageCards(60, 30, List.of());
                }
                if (url.contains("page=3")) {
                    return new PortalListingCandidate.PageCards(60, 30, List.of(promotedShared, uniqueP3));
                }
                if (url.contains("page=2")) {
                    return new PortalListingCandidate.PageCards(60, 30, List.of(promotedShared, uniqueP2));
                }
                return new PortalListingCandidate.PageCards(60, 30, List.of(promotedShared, uniqueP1));
            },
            events
        );

        RightmoveScraperService.ScrapePassResult res = h.scraper().scrapeAndIndexProperties(
            "Glasgow Central", 15.0, "onthemarket", List.of("Detached"), 350_000, 1
        );

        assertEquals(4, res.newlyIndexedCount(), "Must fetch page 3 beyond ceil(60/30)=2 and index all 4 unique listings");
        assertTrue(events.stream().anyMatch(e -> e.contains("page=3")), "OTM page 3 must be fetched");
        assertTrue(events.stream().anyMatch(e -> e.contains("page=4")), "OTM must continue until empty page 4");
    }

    @Test
    void rightmoveOverflowSweepsRecoverListingsBeyond42PageCapAndRunMiddleGapWhenBothSaturated() {
        List<String> events = new CopyOnWriteArrayList<>();
        Set<String> observedSortUrls = ConcurrentHashMap.newKeySet();

        List<RightmovePortalClient.RightmoveCorridor> rmCorridors = List.of(
            new RightmovePortalClient.RightmoveCorridor("REGION^550", "Greater Glasgow", 55.8609, -4.2514, 7.5, 15.0)
        );

        // Subcase A: sortType=6 hits 42 pages (1,000+ results); sortType=1 stops after 2 pages (lowPassMax=220k);
        // sortType=2 overlaps early when page 2 maxPricedOnPage (190k) < 220k.
        TestHarness hEarlyStop = createHarness(
            rmCorridors,
            url -> {
                observedSortUrls.add(url);
                return url;
            },
            url -> {
                if (url.contains("sortType=6")) {
                    int indexIdx = extractIndex(url);
                    int pageNum = (indexIdx / 24) + 1;
                    if (pageNum <= 42) {
                        List<PortalListingCandidate> cards = new ArrayList<>();
                        int itemsCount = (pageNum == 1) ? 2 : 20;
                        // Emit 1 listing per page except on page 1 where we test 20+ items on page 42 saturation
                        int count = (pageNum == 42) ? 20 : 1;
                        for (int i = 0; i < count; i++) {
                            cards.add(candidate(
                                "RIGHTMOVE", "S6P" + pageNum + "I" + i, 250_000,
                                pageNum + " Sort6 St, Glasgow, G1 1AA", "Detached", 3, 55.861, -4.252
                            ));
                        }
                        return new PortalListingCandidate.PageCards(1200, 24, cards, 42);
                    }
                    return new PortalListingCandidate.PageCards(1200, 24, List.of(), 42);
                }
                if (url.contains("sortType=1")) {
                    int pageNum = (extractIndex(url) / 24) + 1;
                    if (pageNum == 1) {
                        return new PortalListingCandidate.PageCards(1200, 24, List.of(
                            candidate("RIGHTMOVE", "LOW1", 220_000, "10 Low St, Glasgow, G1 1AA", "Detached", 3, 55.861, -4.252)
                        ), 1);
                    }
                    return new PortalListingCandidate.PageCards(1200, 24, List.of(), 1);
                }
                if (url.contains("sortType=2")) {
                    int pageNum = (extractIndex(url) / 24) + 1;
                    if (pageNum == 1) {
                        return new PortalListingCandidate.PageCards(1200, 24, List.of(
                            candidate("RIGHTMOVE", "HIGH1", 340_000, "20 High St, Glasgow, G1 1AA", "Detached", 4, 55.862, -4.253)
                        ), 3);
                    }
                    if (pageNum == 2) {
                        return new PortalListingCandidate.PageCards(1200, 24, List.of(
                            candidate("RIGHTMOVE", "HIGH2", 190_000, "21 Overlap St, Glasgow, G1 1AA", "Detached", 3, 55.863, -4.254)
                        ), 3);
                    }
                    fail("sortType=2 page 3 should have early-stopped after page 2 maxPrice 190000 < lowPassMax 220000");
                }
                return new PortalListingCandidate.PageCards(0, 24, List.of(), 0);
            },
            List.of(),
            url -> null,
            url -> new PortalListingCandidate.PageCards(0, 30, List.of()),
            events
        );

        RightmoveScraperService.ScrapePassResult resA = hEarlyStop.scraper().scrapeAndIndexProperties(
            "Glasgow Central", 15.0, "rightmove", List.of("Detached"), 350_000, 1
        );

        assertTrue(resA.newlyIndexedCount() >= 64, "Expected all 42 pages + overflow listings, got " + resA.newlyIndexedCount());
        assertTrue(observedSortUrls.stream().anyMatch(u -> u.contains("sortType=1")), "Expected Low Price overflow pass");
        assertTrue(observedSortUrls.stream().anyMatch(u -> u.contains("sortType=2")), "Expected High Price overflow pass");
        assertFalse(observedSortUrls.stream().anyMatch(u -> u.contains("sortType=2") && u.contains("index=48")),
            "High price pass should stop after overlap without requesting page 3");

        // Subcase B: both sortType=1 and sortType=2 saturate 40+ pages with a middle price gap (200k..300k) -> triggers Mid Band sweep
        List<String> midBandUrls = new CopyOnWriteArrayList<>();
        TestHarness hMidBand = createHarness(
            rmCorridors,
            url -> {
                if (url.contains("minPrice=")) {
                    midBandUrls.add(url);
                }
                return url;
            },
            url -> {
                int pageNum = (extractIndex(url) / 24) + 1;
                if (url.contains("minPrice=")) {
                    if (pageNum == 1) {
                        return new PortalListingCandidate.PageCards(1, 24, List.of(
                            candidate("RIGHTMOVE", "MIDGAP1", 250_000, "99 Mid Gap Rd, Glasgow, G1 1AA", "Detached", 3, 55.864, -4.255)
                        ), 1);
                    }
                    return new PortalListingCandidate.PageCards(1, 24, List.of(), 1);
                }
                if (url.contains("sortType=6") && pageNum <= 42) {
                    return new PortalListingCandidate.PageCards(1500, 24, List.of(
                        candidate("RIGHTMOVE", "MB6P" + pageNum, 250_000, pageNum + " Base St, Glasgow, G1 1AA", "Detached", 3, 55.861, -4.252)
                    ), 42);
                }
                if (url.contains("sortType=1") && pageNum <= 42) {
                    return new PortalListingCandidate.PageCards(1500, 24, List.of(
                        candidate("RIGHTMOVE", "MBLP" + pageNum, 150_000 + pageNum * 1_000, pageNum + " Low St, Glasgow, G1 1AA", "Detached", 3, 55.861, -4.252)
                    ), 42);
                }
                if (url.contains("sortType=2") && pageNum <= 42) {
                    return new PortalListingCandidate.PageCards(1500, 24, List.of(
                        candidate("RIGHTMOVE", "MBHP" + pageNum, 350_000 - pageNum * 1_000, pageNum + " High St, Glasgow, G1 1AA", "Detached", 4, 55.862, -4.253)
                    ), 42);
                }
                return new PortalListingCandidate.PageCards(0, 24, List.of(), 0);
            },
            List.of(),
            url -> null,
            url -> new PortalListingCandidate.PageCards(0, 30, List.of()),
            new CopyOnWriteArrayList<>()
        );

        hMidBand.scraper().scrapeAndIndexProperties(
            "Glasgow Central", 15.0, "rightmove", List.of("Detached"), 350_000, 1
        );

        assertFalse(midBandUrls.isEmpty(), "Middle-band overflow pass must execute when both sortType=1 and sortType=2 saturate");
        assertTrue(midBandUrls.stream().anyMatch(u -> u.contains("minPrice=192000") && u.contains("maxPrice=308000")),
            "Middle band URL should narrow to [lowPassMax=192000, highPassMin=308000]: " + midBandUrls);
        assertTrue(hMidBand.savedEntities().stream().anyMatch(e -> "RM-MIDGAP1".equals(e.getListingId())),
            "Middle-band listing RM-MIDGAP1 should be recovered and saved");
    }

    @Test
    void crossPortalDuplicateIsFilteredOutDuringPhase1DiscoveryQueue() {
        List<String> events = new CopyOnWriteArrayList<>();

        PortalListingCandidate rmListing = candidate(
            "RIGHTMOVE", "5551", 315_000, "42 Queen Victoria Drive, Glasgow, G14 9BA", "Semi-Detached", 3, 55.8760, -4.3410
        );
        PortalListingCandidate otmDuplicate = candidate(
            "ONTHEMARKET", "8881", 315_000, "42 Queen Victoria Drive, Scotstoun, Glasgow, G14 9BA", "Semi-Detached", 3, 55.8760, -4.3410
        );

        TestHarness h = createHarness(
            List.of(new RightmovePortalClient.RightmoveCorridor("REGION^550", "Greater Glasgow", 55.8609, -4.2514, 7.5, 15.0)),
            url -> url,
            url -> url.contains("index=0")
                ? new PortalListingCandidate.PageCards(1, 24, List.of(rmListing), 1)
                : new PortalListingCandidate.PageCards(0, 24, List.of(), 1),
            List.of("glasgow"),
            url -> url,
            url -> !url.contains("page=")
                ? new PortalListingCandidate.PageCards(1, 30, List.of(otmDuplicate))
                : new PortalListingCandidate.PageCards(0, 30, List.of()),
            events
        );

        RightmoveScraperService.ScrapePassResult res = h.scraper().scrapeAndIndexProperties(
            "Glasgow Central", 15.0, "all", List.of("Semi-Detached"), 350_000, 1
        );

        assertEquals(1, res.newlyIndexedCount());
        assertEquals(1, h.detailCallCount().get(), "Cross-portal duplicate must not trigger a second detail fetch");
        assertEquals(1, h.llmCallCount().get(), "Cross-portal duplicate must not trigger a second Vision/LLM run");
        assertEquals(1, h.savedEntities().size());
        assertEquals("RM-5551", h.savedEntities().get(0).getListingId());
    }

    @Test
    void cancellingDuringPhase1DiscoveryStopsPaginationAndNeverEntersPhase2() {
        List<String> events = new CopyOnWriteArrayList<>();
        final ScrapeJobStateTracker[] trackerHolder = new ScrapeJobStateTracker[1];

        TestHarness h = createHarness(
            List.of(new RightmovePortalClient.RightmoveCorridor("REGION^550", "Greater Glasgow", 55.8609, -4.2514, 7.5, 15.0)),
            url -> {
                if (url.contains("index=24") && trackerHolder[0] != null) {
                    trackerHolder[0].cancelJob();
                }
                return url;
            },
            url -> {
                int pageNum = (extractIndex(url) / 24) + 1;
                return new PortalListingCandidate.PageCards(10, 24, List.of(
                    candidate("RIGHTMOVE", "CANC" + pageNum, 300_000, pageNum + " Cancel Rd, Glasgow, G1 1AA", "Detached", 3, 55.861, -4.252)
                ), 5);
            },
            List.of("glasgow"),
            url -> url,
            url -> new PortalListingCandidate.PageCards(1, 30, List.of(
                candidate("ONTHEMARKET", "OTMCANC", 300_000, "9 OTM Rd, Glasgow, G1 1AA", "Detached", 3, 55.861, -4.252)
            )),
            events
        );
        trackerHolder[0] = h.tracker();
        assertTrue(h.tracker().tryAcquireJobLock());
        try {
            RightmoveScraperService.ScrapePassResult res = h.scraper().scrapeAndIndexProperties(
                "Glasgow Central", 15.0, "all", List.of("Detached"), 350_000, 1
            );
            assertEquals(0, res.newlyIndexedCount());
        } finally {
            h.tracker().releaseJobLock();
        }

        assertEquals(0, h.detailCallCount().get(), "Phase 2 detail fetch must not run after Phase 1 cancellation");
        assertEquals(0, h.llmCallCount().get(), "Phase 2 Vision/LLM must not run after Phase 1 cancellation");
        assertFalse(events.stream().anyMatch(e -> e.startsWith("OTM_SEARCH:")),
            "OTM discovery must not start after cancellation in Rightmove Phase 1");
    }

    private static int extractIndex(String url) {
        int idx = url.indexOf("index=");
        if (idx < 0) return 0;
        int start = idx + "index=".length();
        int end = start;
        while (end < url.length() && Character.isDigit(url.charAt(end))) {
            end++;
        }
        try {
            return Integer.parseInt(url.substring(start, end));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
