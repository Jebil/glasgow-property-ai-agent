package com.glasgow.propertyagent;

import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.model.ExtractedPropertyMetadata;
import com.glasgow.propertyagent.repository.IndexedPropertyRepository;
import com.glasgow.propertyagent.service.ai.ChatToolSchemaRegistry;
import com.glasgow.propertyagent.service.ai.HeuristicMetadataExtractor;
import com.glasgow.propertyagent.service.ai.OllamaAgentService;
import com.glasgow.propertyagent.service.ai.OllamaApiClient;
import com.glasgow.propertyagent.service.ai.OllamaPromptTemplates;
import com.glasgow.propertyagent.service.ai.PropertyEmbeddingService;
import com.glasgow.propertyagent.service.ai.WebSearchClient;
import com.glasgow.propertyagent.service.app.OsmOverpassTransitClient;
import com.glasgow.propertyagent.service.app.PropertyIngestionPipeline;
import com.glasgow.propertyagent.service.app.PropertyScoringEngine;
import com.glasgow.propertyagent.service.app.ReadOnlySqlExecutor;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import com.glasgow.propertyagent.service.app.StationParkingDirectory;
import com.glasgow.propertyagent.service.schedule.DailyFetchScheduleProperties;
import com.glasgow.propertyagent.service.schedule.PropertyDailyFetchScheduler;
import com.glasgow.propertyagent.service.scraping.HeadlessChromeService;
import com.glasgow.propertyagent.service.scraping.OnTheMarketPortalClient;
import com.glasgow.propertyagent.service.scraping.PortalListingCandidate;
import com.glasgow.propertyagent.service.scraping.PropertyMediaService;
import com.glasgow.propertyagent.service.scraping.RightmovePortalClient;
import com.glasgow.propertyagent.service.scraping.RightmoveScraperService;
import com.glasgow.propertyagent.service.scraping.ScrapeJobStateTracker;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted regression suite covering Batch 4 hardening items (B4-01..B4-15).
 */
class Batch4HardeningTest {

    private final ObjectMapper om = new ObjectMapper();

    @Test
    void schedulePropertiesClampBoundsAndSchedulerCapsDeferredRetries() throws Exception {
        DailyFetchScheduleProperties props = new DailyFetchScheduleProperties();
        assertTrue(props.isEnabled());
        assertEquals("0 0 4 * * *", props.getCron());
        assertEquals("Glasgow Central", props.getCenterLocation());
        assertEquals(15.0, props.getRadiusMiles());
        assertEquals("all", props.getPortalProvider());

        props.setMaxPrice(-250_000);
        props.setMinBedrooms(-2);
        props.setPropertyTypes(List.of("Detached", "Bungalow"));
        assertEquals(0, props.getMaxPrice());
        assertEquals(0, props.getMinBedrooms());
        assertThrows(UnsupportedOperationException.class, () -> props.getPropertyTypes().add("Flat"));

        IndexedPropertyRepository repoStub = (IndexedPropertyRepository) Proxy.newProxyInstance(
            IndexedPropertyRepository.class.getClassLoader(),
            new Class<?>[]{IndexedPropertyRepository.class},
            (proxy, method, args) -> "count".equals(method.getName()) ? 0L : null
        );
        ScrapeJobStateTracker tracker = new ScrapeJobStateTracker(repoStub);
        StationCommuteService stationService = new StationCommuteService(new OsmOverpassTransitClient(om), om);
        AtomicInteger callCount = new AtomicInteger(0);
        CountDownLatch maxAttemptsLatch = new CountDownLatch(3);

        RightmoveScraperService alwaysBusyScraper = new RightmoveScraperService(
            repoStub,
            tracker,
            new RightmovePortalClient(null, stationService, om, "TestAgent"),
            new OnTheMarketPortalClient(om, "TestAgent"),
            null,
            new PropertyMediaService()
        ) {
            @Override
            public ScrapeJobStatus startBackgroundScrape(String center, double radius, String provider, List<String> types, int maxPrice, int minBedrooms) {
                callCount.incrementAndGet();
                maxAttemptsLatch.countDown();
                return new ScrapeJobStatus(
                    true, false, "SCRAPE_AND_INDEX", "RUNNING", center, radius,
                    "Busy", 0, 1, 0, 0, 0, "", "", "Busy",
                    0, 0, 0, 0, 0, 0, 0L,
                    "", "", 0L, "Busy", "", 0.0, 0, 0, List.of()
                );
            }
        };

        PropertyDailyFetchScheduler scheduler = new PropertyDailyFetchScheduler(alwaysBusyScraper, props);
        scheduler.setRetryDelayMs(15L);
        try {
            scheduler.runDailyPropertyFetch();
            assertTrue(maxAttemptsLatch.await(2, TimeUnit.SECONDS), "Expected initial run + 2 deferred retries");
            Thread.sleep(60L);
            // 1 initial SCHEDULED attempt + MAX_DEFERRED_RETRIES (2) = 3 total
            assertEquals(3, callCount.get());
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    void overpassRejectsServerTimeoutRemarkAndPairsNamedStopWithItsOwnDistance() {
        OsmOverpassTransitClient client = new OsmOverpassTransitClient(om);

        String timeoutJson = """
            {
              "version": 0.6,
              "remark": "runtime error: Query timed out after 10 seconds",
              "elements": [
                {"type":"node","id":1,"lat":55.829,"lon":-4.213,"tags":{"highway":"bus_stop","name":"Dummy"}}
              ]
            }
            """;
        assertNull(client.parseOverpassResponse(timeoutJson, 55.8285, -4.2130, 4.0, "Rutherglen"));

        // Unnamed bus stop sits right on the property (dist 0.0), while the named stop sits ~0.69 miles north.
        String pairedStopsJson = """
            {
              "version": 0.6,
              "elements": [
                {"type":"node","id":1,"lat":55.8285,"lon":-4.2130,"tags":{"highway":"bus_stop"}},
                {"type":"node","id":2,"lat":55.8385,"lon":-4.2130,"tags":{"highway":"bus_stop","name":"Main Street","route_ref":"21;75"}}
              ]
            }
            """;
        OsmOverpassTransitClient.NearbyBusTransitInfo parsed =
            client.parseOverpassResponse(pairedStopsJson, 55.8285, -4.2130, 4.0, "Rutherglen");
        assertNotNull(parsed);
        assertEquals("Main Street", parsed.nearestStopName());
        assertTrue(parsed.nearestStopDistanceMiles() >= 0.5,
            "Named stop distance should match Main Street (~0.7 mi), not unnamed node (0.0 mi), was " + parsed.nearestStopDistanceMiles());
        assertEquals(2, parsed.stopsWithin600m());
    }

    @Test
    void onTheMarketCategoriesRadiusOutwardPostcodeAndRightmove1000PlusCount() {
        OnTheMarketPortalClient otm = new OnTheMarketPortalClient(om, "TestAgent");
        StationCommuteService stationService = new StationCommuteService(new OsmOverpassTransitClient(om), om);
        RightmovePortalClient rm = new RightmovePortalClient(null, stationService, om, "TestAgent");

        String bungalowUrl = otm.buildSearchUrl("glasgow", 5.0, Set.of("Bungalow"), 0, 0, 0);
        assertTrue(bungalowUrl.contains("/for-sale/bungalows/"), "Bungalow-only filter must target /for-sale/bungalows/: " + bungalowUrl);

        String mixedUrl = otm.buildSearchUrl("glasgow", 8.0, Set.of("Detached", "Bungalow"), 450_000, 3, 1);
        assertTrue(mixedUrl.contains("/for-sale/property/"), "Mixed Detached+Bungalow must use /property/ rather than excluding bungalows: " + mixedUrl);
        assertTrue(mixedUrl.contains("radius=10.0"));
        assertTrue(mixedUrl.contains("page=2"));

        assertEquals(10.0, otm.normalizeOtmRadius(8.0));
        assertEquals(15.0, otm.normalizeOtmRadius(12.0));
        assertEquals("g72", otm.toLocationSlug("G72 7EA"));

        String rmJson = """
            {
              "props": {
                "pageProps": {
                  "searchResults": {
                    "resultCount": "1,000+",
                    "properties": [
                      {
                        "id": "148821473",
                        "price": {"amount": 395000},
                        "displayPrices": [{"displayPriceQualifier": "Offers Over"}],
                        "displayAddress": "Buchanan Drive, Rutherglen, G73",
                        "propertySubType": "Detached",
                        "bedrooms": 4,
                        "bathrooms": 2,
                        "location": {"latitude": 55.8285, "longitude": -4.2130},
                        "propertyUrl": "/properties/148821473"
                      }
                    ]
                  }
                }
              }
            }
            """;
        PortalListingCandidate.PageCards cards = rm.parseSearchCards(rmJson);
        assertEquals(1000, cards.totalResults());
        assertEquals(1, cards.candidates().size());
        assertEquals("RM-148821473", cards.candidates().get(0).listingId());
    }

    @Test
    void ingestionCrossPortalDeduplicationAndSafeTruncate() {
        PortalListingCandidate cand = new PortalListingCandidate(
            "onthemarket", "OTM123", "OTM-123", 399_000, "Offers Over",
            "24 Buchanan Drive, Rutherglen, G73 3AA", "Detached", 4, 2,
            55.82851, -4.21302, "https://www.onthemarket.com/details/123/",
            "", List.of(), List.of(), "Summary", "4 Bed Detached", "Agent"
        );
        assertTrue(PropertyIngestionPipeline.isCrossPortalDuplicate(
            cand, 55.82850, -4.21300, 4, 395_000, "Detached", "Buchanan Drive, G73"
        ));
        assertFalse(PropertyIngestionPipeline.isCrossPortalDuplicate(
            cand, 55.82850, -4.21300, 3, 395_000, "Detached", "Buchanan Drive, G73"
        ));
        assertFalse(PropertyIngestionPipeline.isCrossPortalDuplicate(
            cand, 55.87000, -4.29000, 4, 395_000, "Detached", "Far Away Street"
        ));

        assertEquals("abcd", PropertyIngestionPipeline.safeTruncate("abcdef", 4));
        assertEquals("abc", PropertyIngestionPipeline.safeTruncate("abc", 10));
        assertNull(PropertyIngestionPipeline.safeTruncate(null, 10));
    }

    @Test
    void mediaServiceEnforcesPathContainmentMagicBytesAndTokenBoundaries() {
        assertThrows(IllegalArgumentException.class, () -> PropertyMediaService.resolveListingDir("../outside"));
        assertThrows(IllegalArgumentException.class, () -> PropertyMediaService.resolveListingDir(" "));
        assertNotNull(PropertyMediaService.resolveListingDir("RM-148821473"));

        byte[] jpegHeader = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F', 0, 1};
        byte[] pngHeader = new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13};
        byte[] webpHeader = new byte[]{'R', 'I', 'F', 'F', 0, 0, 0, 12, 'W', 'E', 'B', 'P'};
        byte[] htmlPayload = "<!DOCTYPE html><html><body>403</body></html>".getBytes(StandardCharsets.UTF_8);

        assertTrue(PropertyMediaService.isValidImageMagicBytes(jpegHeader));
        assertTrue(PropertyMediaService.isValidImageMagicBytes(pngHeader));
        assertTrue(PropertyMediaService.isValidImageMagicBytes(webpHeader));
        assertFalse(PropertyMediaService.isValidImageMagicBytes(htmlPayload));

        assertFalse(PropertyMediaService.isLikelyNonPhotoUrl("https://cdn.example.com/square-garden-01.jpg"));
        assertTrue(PropertyMediaService.isLikelyNonPhotoUrl("https://cdn.example.com/media/qr-code.png"));
        assertTrue(PropertyMediaService.isLikelyNonPhotoUrl("https://cdn.example.com/media/epc_chart.png"));
    }

    @Test
    void stateTrackerMaintenanceClearCancelResetAndImmutableTypes() {
        IndexedPropertyRepository repoStub = (IndexedPropertyRepository) Proxy.newProxyInstance(
            IndexedPropertyRepository.class.getClassLoader(),
            new Class<?>[]{IndexedPropertyRepository.class},
            (proxy, method, args) -> "count".equals(method.getName()) ? 0L : null
        );
        ScrapeJobStateTracker tracker = new ScrapeJobStateTracker(repoStub);

        tracker.cancelJob();
        assertFalse(tracker.getSnapshot().running());

        RightmoveScraperService.ScrapeJobStatus clearStatus = tracker.beginMaintenanceClearJob();
        assertEquals("MAINTENANCE_CLEAR", clearStatus.jobType());
        assertTrue(clearStatus.running());

        tracker.cancelJob();
        tracker.cancelCompleteJob("Cancelled test", "Stopped cleanly");
        assertFalse(tracker.getSnapshot().running());
        assertEquals("CANCELLED", tracker.getSnapshot().state());

        tracker.recordScrapeEnvelope("Glasgow Central", 15.0, List.of("Detached", "Bungalow"), 500_000, 3);
        List<String> recordedTypes = tracker.getSnapshot().lastScrapedPropertyTypes();
        assertThrows(UnsupportedOperationException.class, () -> recordedTypes.add("Flat"));
    }

    @Test
    void webSearchClientBlocksPrivateUlaCgnatAndEnforcesStreamingByteCap() throws Exception {
        for (String blocked : List.of("127.0.0.1", "0.0.0.0", "100.64.0.1", "100.127.255.254", "198.18.0.1", "169.254.169.254", "fc00::1", "fd12:3456:789a::1", "::ffff:127.0.0.1")) {
            assertTrue(WebSearchClient.isNonPublicAddress(InetAddress.getByName(blocked)),
                "Expected SSRF guard to block " + blocked);
        }
        assertFalse(WebSearchClient.isNonPublicAddress(InetAddress.getByName("8.8.8.8")));

        byte[] small = "hello world".getBytes(StandardCharsets.UTF_8);
        assertEquals("hello world", WebSearchClient.readBoundedUtf8(new ByteArrayInputStream(small), 64));

        byte[] oversized = "x".repeat(128).getBytes(StandardCharsets.UTF_8);
        String capped = WebSearchClient.readBoundedUtf8(new ByteArrayInputStream(oversized), 64);
        assertEquals(64, capped.length());
    }

    @Test
    void flywayMigrationsDefineMonotonicPgvectorAndFtsSchemaAndSqlExecutorRejectsWrites() throws Exception {
        Path migDir = Path.of("src/main/resources/db/migration");
        Path v1 = migDir.resolve("V1__baseline_schema.sql");
        Path v2 = migDir.resolve("V2__price_tracking_and_hybrid_fts.sql");
        Path v3 = migDir.resolve("V3__phase3_buyer_workflow_and_home_report.sql");
        Path v4 = migDir.resolve("V4__batch3_pgvector_fts_and_indexes.sql");
        assertTrue(Files.exists(v1) && Files.exists(v2) && Files.exists(v3) && Files.exists(v4));

        String v1Sql = Files.readString(v1);
        String v3Sql = Files.readString(v3);
        String v4Sql = Files.readString(v4);

        assertTrue(v1Sql.contains("vector(768)"), "V1 must declare 768-dim pgvector column");
        assertTrue(v1Sql.contains("USING hnsw"), "V1 must create HNSW vector index");
        assertTrue(v3Sql.contains("listing_id                VARCHAR(255) PRIMARY KEY"),
            "V3 user_property_state must have PRIMARY KEY for atomic ON CONFLICT upserts");
        assertTrue(v4Sql.contains("chunk_tsv tsvector") && v4Sql.contains("GENERATED ALWAYS AS"),
            "V4 must declare generated chunk_tsv column");
        assertTrue(v4Sql.contains("USING gin (chunk_tsv)"), "V4 must declare GIN index on chunk_tsv");

        assertThrows(IllegalArgumentException.class, () -> ReadOnlySqlExecutor.validate("DELETE FROM indexed_properties"));
        assertThrows(IllegalArgumentException.class, () -> ReadOnlySqlExecutor.validate("UPDATE indexed_properties SET price_gbp = 1"));
        assertThrows(IllegalArgumentException.class, () -> ReadOnlySqlExecutor.validate("SELECT * FROM pg_read_file('/etc/passwd')"));
        assertDoesNotThrow(() -> ReadOnlySqlExecutor.validate("WITH top AS (SELECT listing_id FROM indexed_properties LIMIT 5) SELECT * FROM top"));
    }

    @Test
    void modularizedBackendHelpersAndFrontendModulesAreWiredCorrectly() throws Exception {
        assertFalse(ChatToolSchemaRegistry.buildToolDefinitions(true, true, true, true, true).isEmpty());
        assertFalse(OllamaPromptTemplates.floorplanPrompt().isBlank());
        assertFalse(OllamaPromptTemplates.metadataJsonSchema().isEmpty());
        assertEquals("Ok", OllamaPromptTemplates.stripThinkTags("<think>hmm</think>Ok"));
        assertEquals(OllamaPromptTemplates.stripThinkTags("<think>a</think>b"), OllamaAgentService.stripThinkTags("<think>a</think>b"));
        assertTrue(StationParkingDirectory.buildGoogleMapsParkingSearchUrl("Glasgow Central").contains("google.com/maps/search"));
        assertTrue(StationParkingDirectory.describeAccessibilityCategory("A").contains("Category A"));

        assertTrue(Files.exists(Path.of("src/main/resources/static/js/workflow.js")));
        assertTrue(Files.exists(Path.of("src/main/resources/static/js/chat.js")));
        String indexHtml = Files.readString(Path.of("src/main/resources/static/index.html"));
        int wfIdx = indexHtml.indexOf("/js/workflow.js");
        int chatIdx = indexHtml.indexOf("/js/chat.js");
        int appIdx = indexHtml.indexOf("/js/app.js");
        assertTrue(wfIdx > 0 && chatIdx > 0 && appIdx > 0, "Modular JS scripts must be included in index.html");
        assertTrue(wfIdx < appIdx && chatIdx < appIdx, "workflow.js and chat.js must precede app.js");
    }

    @Test
    void headlessChromeOmitsStaleUserAgentAndRightmoveSurfacesBlockPageTitle() {
        List<String> cmd = new HeadlessChromeService(om).buildWarmChromeLaunchCommand(9222, Path.of("tmp-profile"));
        assertTrue(cmd.contains("--headless=new"));
        assertTrue(cmd.contains("--remote-debugging-address=127.0.0.1"));
        assertTrue(cmd.stream().noneMatch(arg -> arg.startsWith("--user-agent=")),
            "Headless Chrome should not force a stale --user-agent by default: " + cmd);
        assertTrue(cmd.stream().noneMatch(arg -> arg.startsWith("--remote-allow-origins")),
            "Warm Chrome must not pass --remote-allow-origins: " + cmd);

        String varnish403 = "<html><head><title>403 Forbidden</title></head><body><h1>Error 403 Forbidden</h1></body></html>";
        assertEquals("403 Forbidden", RightmovePortalClient.extractPageTitle(varnish403));
        assertEquals("", RightmovePortalClient.extractPageTitle(null));
        assertEquals("", RightmovePortalClient.extractPageTitle("<html><body>No title</body></html>"));
        assertNull(RightmovePortalClient.extractNextDataJson(varnish403));
        assertEquals("{\"ok\":true}", RightmovePortalClient.extractNextDataJson(
            "<html><script id=\"__NEXT_DATA__\" type=\"application/json\">{\"ok\":true}</script></html>"));
    }

    @Test
    void ollamaDefaultsUseGemma4E2bAndCpuEmbeddings() throws Exception {
        String appYml = Files.readString(Path.of("src/main/resources/application.yml"));
        assertTrue(appYml.contains("vision-model: gemma4:e2b"), "Expected vision-model: gemma4:e2b in application.yml");
        assertTrue(appYml.contains("ranking-model: gemma4:e2b"), "Expected ranking-model: gemma4:e2b in application.yml");
        assertTrue(appYml.contains("model-num-gpu: 99"), "Expected model-num-gpu: 99 in application.yml");
        assertTrue(appYml.contains("embedding-num-gpu: 0"), "Expected embedding-num-gpu: 0 in application.yml");
        assertTrue(appYml.contains("photo-batch-size: 4"), "Expected photo-batch-size: 4 in application.yml");

        OllamaApiClient cpuEmbedClient = new OllamaApiClient(om, "http://127.0.0.1:11434");
        Map<String, Object> cpuReq = cpuEmbedClient.buildEmbedRequest("nomic-embed-text", List.of("test"));
        assertTrue(cpuReq.containsKey("options"));
        @SuppressWarnings("unchecked")
        Map<String, Object> opts = (Map<String, Object>) cpuReq.get("options");
        assertEquals(0, opts.get("num_gpu"));

        Map<String, Object> gpuChatOpts = cpuEmbedClient.buildChatOptions(0.2, 450, 8192);
        assertEquals(99, gpuChatOpts.get("num_gpu"));
        assertEquals(8192, gpuChatOpts.get("num_ctx"));
        assertEquals(450, gpuChatOpts.get("num_predict"));
        assertEquals(0.2, gpuChatOpts.get("temperature"));

        OllamaApiClient autoClient = new OllamaApiClient(om, "http://127.0.0.1:11434", 90, 8192, -1, -1);
        Map<String, Object> autoReq = autoClient.buildEmbedRequest("nomic-embed-text", List.of("test"));
        assertFalse(autoReq.containsKey("options"));
        Map<String, Object> autoChatOpts = autoClient.buildChatOptions(null, 1, 8192);
        assertFalse(autoChatOpts.containsKey("num_gpu"));
        assertFalse(autoChatOpts.containsKey("temperature"));
    }

    @Test
    void textModelSelectionPrefersExactConfiguredTagAndDetectsVisionRefusal() {
        OllamaAgentService agent = new OllamaAgentService(om, null, "http://127.0.0.1:11434", "gemma4:e2b", "gemma4:e2b");
        assertEquals("gemma4:e2b", agent.findBestTextModel(
            List.of("moondream:latest", "gemma4:e4b", "nomic-embed-text:latest", "gemma4:e2b", "gemma:2b")));
        assertEquals("gemma4:e4b", agent.findBestTextModel(
            List.of("moondream:latest", "gemma4:e4b", "nomic-embed-text:latest")));

        assertTrue(OllamaAgentService.isVisionRefusal(
            "I am an AI and do not have the capability to view or process images that are not directly provided to me in the prompt."));
        assertFalse(OllamaAgentService.isVisionRefusal(
            "This is a modern kitchen with fitted cabinetry and natural light."));
        assertFalse(OllamaAgentService.isVisionRefusal(null));
        assertFalse(OllamaAgentService.isVisionRefusal(""));
    }

    @Test
    void asyncEmbeddingPipelineRunsOffCallerThreadAndDrainsCleanly() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger completed = new AtomicInteger(0);
        AtomicReference<String> workerThreadName = new AtomicReference<>("");

        PropertyEmbeddingService stubEmbeddingService = new PropertyEmbeddingService(
                null, null, om, "http://127.0.0.1:11434", "nomic-embed-text") {
            @Override
            public int embedProperty(IndexedPropertyEntity entity) {
                workerThreadName.set(Thread.currentThread().getName());
                started.countDown();
                try {
                    assertTrue(release.await(3, TimeUnit.SECONDS), "Release latch timed out");
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                completed.incrementAndGet();
                return 1;
            }
        };

        PropertyIngestionPipeline pipeline = new PropertyIngestionPipeline(
            null, null, null, null, stubEmbeddingService, null, null, null, null, om
        );
        try {
            IndexedPropertyEntity entity = new IndexedPropertyEntity();
            entity.setListingId("RM-ASYNC-TEST-1");

            pipeline.submitAsyncEmbedding(entity);
            assertTrue(started.await(2, TimeUnit.SECONDS), "Embedding should start immediately on background thread");
            assertEquals("bg-property-embedder", workerThreadName.get());
            assertEquals(0, completed.get(), "Caller thread should return while embedding is still executing");

            release.countDown();
            pipeline.awaitPendingEmbeddings();
            assertEquals(1, completed.get(), "awaitPendingEmbeddings must wait until in-flight embedding completes");
        } finally {
            pipeline.shutdown();
        }
    }

    @Test
    void boundedScrapePipelineOverlapsProducerGpuConsumerAndPreResolvesBusInfo() throws Exception {
        List<IndexedPropertyEntity> savedEntities = Collections.synchronizedList(new ArrayList<>());
        IndexedPropertyRepository repoStub = (IndexedPropertyRepository) Proxy.newProxyInstance(
            IndexedPropertyRepository.class.getClassLoader(),
            new Class<?>[]{IndexedPropertyRepository.class},
            (proxy, method, args) -> {
                if ("save".equals(method.getName()) && args != null && args.length == 1) {
                    IndexedPropertyEntity ent = (IndexedPropertyEntity) args[0];
                    savedEntities.add(ent);
                    return ent;
                }
                if ("count".equals(method.getName())) return (long) savedEntities.size();
                if ("findAllDedupeProjections".equals(method.getName())) return List.of();
                return null;
            }
        );

        AtomicReference<String> busLookupThread = new AtomicReference<>("");
        StationCommuteService stationStub = new StationCommuteService(new OsmOverpassTransitClient(om), om) {
            @Override
            public OsmOverpassTransitClient.NearbyBusTransitInfo resolveBusInfo(
                    double latitude, double longitude, double distanceFromCentralMiles,
                    String address, String nearestStationName) {
                busLookupThread.set(Thread.currentThread().getName());
                return new OsmOverpassTransitClient.NearbyBusTransitInfo(
                    true, "Pipeline Test Stop", 0.12, 3, 2, List.of("21", "75"), "First", 8
                );
            }
        };

        CountDownLatch listing1InGpu = new CountDownLatch(1);
        CountDownLatch releaseListing1Gpu = new CountDownLatch(1);
        HeuristicMetadataExtractor heuristic = new HeuristicMetadataExtractor();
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
                assertNotNull(prefilteredPhotos, "Stage 1 producer must pre-filter informative photos");
                if ("RM-PIPE-1".equals(listingId)) {
                    listing1InGpu.countDown();
                    try {
                        assertTrue(releaseListing1Gpu.await(3, TimeUnit.SECONDS), "Listing 1 GPU release timed out");
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                ExtractedPropertyMetadata meta = heuristic.extract(description);
                return new LlmExtractionResult(meta, "stub vision transcript", "VISION_LLM", "gemma4:e2b");
            }
        };

        PropertyMediaService mediaStub = new PropertyMediaService() {
            @Override
            public DownloadedMediaBundle downloadAllPropertyMedia(String listingId, List<String> floorplans, List<String> photos) {
                return new DownloadedMediaBundle(listingId, List.of(), List.of(), List.of(), List.of(), 0);
            }
        };

        AtomicInteger embeddedCount = new AtomicInteger(0);
        PropertyEmbeddingService embedStub = new PropertyEmbeddingService(null, null, om, "http://127.0.0.1:11434", "nomic-embed-text") {
            @Override
            public int embedProperty(IndexedPropertyEntity entity) {
                embeddedCount.incrementAndGet();
                return 1;
            }
        };

        PropertyIngestionPipeline pipelineOrchestrator = new PropertyIngestionPipeline(
            repoStub, stationStub, ollamaStub, mediaStub, embedStub, null, null, null, null, om
        );

        try {
            PropertyIngestionPipeline.ScrapePipeline scrapePipeline = pipelineOrchestrator.openScrapePipeline(
                "Glasgow Central", 15.0, new java.util.concurrent.ConcurrentHashMap<>(), Set.of("Detached")
            );

            PortalListingCandidate c1 = new PortalListingCandidate(
                "rightmove", "PIPE-1", "RM-PIPE-1", 350_000, "Offers Over",
                "10 Stonelaw Road, Rutherglen, G73 3AA", "Detached", 4, 2,
                55.8285, -4.2130, "https://www.rightmove.co.uk/properties/1",
                "", List.of(), List.of("Downstairs WC"), "Spacious detached", "4 Bed Detached", "Agent"
            );
            PortalListingCandidate c2 = new PortalListingCandidate(
                "rightmove", "PIPE-2", "RM-PIPE-2", 375_000, "Offers Over",
                "20 Buchanan Drive, Cambuslang, G72 8BA", "Detached", 4, 2,
                55.8180, -4.1680, "https://www.rightmove.co.uk/properties/2",
                "", List.of(), List.of("Private driveway"), "Modern family home", "4 Bed Detached", "Agent"
            );

            AtomicInteger enqueuedCount = new AtomicInteger(0);
            CountDownLatch listing2EnqueuedWhileListing1InGpu = new CountDownLatch(1);
            Thread producer = Thread.ofVirtual().name("bg-portal-producer").start(() -> {
                try {
                    Set<String> seenCorridor = new HashSet<>();
                    Set<String> seenJob = new HashSet<>();
                    PortalListingCandidate.PageCards page1 = new PortalListingCandidate.PageCards(2, 24, List.of(c1));
                    PortalListingCandidate.PageCards page2 = new PortalListingCandidate.PageCards(2, 24, List.of(c2));

                    var r1 = scrapePipeline.producePageCandidates(
                        page1, c -> new PortalListingCandidate.DetailEnrichment("Desc 1", "", List.of(), List.of(), List.of()),
                        seenCorridor, seenJob, "Greater Glasgow", 1, 1, 1, 10
                    );
                    enqueuedCount.addAndGet(r1.newlyIndexed());

                    assertTrue(listing1InGpu.await(3, TimeUnit.SECONDS), "Listing 1 should start GPU Vision while producer advances to page 2");
                    var r2 = scrapePipeline.producePageCandidates(
                        page2, c -> new PortalListingCandidate.DetailEnrichment("Desc 2", "", List.of(), List.of(), List.of()),
                        seenCorridor, seenJob, "Greater Glasgow", 1, 1, 2, 10
                    );
                    enqueuedCount.addAndGet(r2.newlyIndexed());
                    listing2EnqueuedWhileListing1InGpu.countDown();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } finally {
                    scrapePipeline.markProducerDone();
                }
            });

            Thread.ofVirtual().start(() -> {
                try {
                    if (listing2EnqueuedWhileListing1InGpu.await(3, TimeUnit.SECONDS)) {
                        releaseListing1Gpu.countDown();
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            });

            String consumerThreadName = Thread.currentThread().getName();
            int saved = scrapePipeline.consumeUntilDone();
            producer.join(3000);

            assertEquals(1L, listing2EnqueuedWhileListing1InGpu.getCount() == 0 ? 1L : 0L,
                "Producer must enqueue page-2 listing while listing 1 is still on GPU");
            assertEquals(2, enqueuedCount.get());
            assertEquals(2, saved);
            assertEquals(2, savedEntities.size());
            assertEquals(2, embeddedCount.get());
            assertFalse(busLookupThread.get().isBlank(), "OSM bus lookup should execute in producer stage");
            assertNotEquals(consumerThreadName, busLookupThread.get(), "OSM bus lookup must run off the GPU consumer thread");
            assertEquals("Pipeline Test Stop", savedEntities.get(0).getNearestBusStopName());
        } finally {
            pipelineOrchestrator.shutdown();
            ollamaStub.shutdown();
        }
    }

    @Test
    void ollamaVisionPipelinesMultiBatchEncodingWithPrefilteredPhotos() throws Exception {
        Path tmpDir = Files.createTempDirectory("batch4-pipelined-vision-");
        List<Path> pngPhotos = new ArrayList<>();
        try {
            for (int p = 0; p < 5; p++) {
                Path png = tmpDir.resolve("photo-0" + (p + 1) + ".png");
                BufferedImage img = new BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB);
                java.util.Random rng = new java.util.Random(1000L + p);
                for (int y = 0; y < 128; y++) {
                    for (int x = 0; x < 128; x++) {
                        img.setRGB(x, y, rng.nextInt(0x1000000));
                    }
                }
                ImageIO.write(img, "png", png.toFile());
                pngPhotos.add(png);
            }

            List<Map<String, Object>> batchRequests = Collections.synchronizedList(new ArrayList<>());
            OllamaApiClient stubClient = new OllamaApiClient(om, "http://127.0.0.1:1") {
                @Override
                public List<String> fetchInstalledModels() {
                    return List.of("gemma4:e2b");
                }

                @Override
                public JsonNode postChatJson(Map<String, Object> body) {
                    batchRequests.add(body);
                    return om.readTree("""
                        {"message":{"role":"assistant","content":"[1] Living room with sofa.\\n[2] Kitchen with island."}}
                        """);
                }

                @Override
                public String postChatRaw(Map<String, Object> body) {
                    return """
                        {"message":{"role":"assistant","content":"{\\"hasDownstairsWc\\":true,\\"hasMasterEnsuite\\":true,\\"totalBathrooms\\":2,\\"livingRoomLocation\\":\\"Front\\",\\"directGardenAccessFromLiving\\":true,\\"gardenSightlineFromSofa\\":\\"Direct\\",\\"kitchenLayout\\":\\"Open-plan\\",\\"kitchenExtensionPotentialToRear\\":true,\\"hasUtilityRoom\\":false,\\"hasDedicatedStudyOrOffice\\":false,\\"garageType\\":\\"None\\",\\"gardenEnclosedForKids\\":true,\\"gardenOrientation\\":\\"South\\",\\"drivewayCarCapacity\\":2,\\"interiorCondition\\":\\"Modern\\",\\"epcRating\\":\\"C\\",\\"heatingType\\":\\"Gas\\",\\"extractedHighlights\\":[\\"Spacious kitchen\\"]}"}}
                        """;
                }
            };

            OllamaAgentService agent = new OllamaAgentService(
                om, stubClient, new HeuristicMetadataExtractor(), new PropertyScoringEngine(om, null),
                "gemma4:e2b", "gemma4:e2b", 1280, 768, 2
            );
            try {
                PropertyMediaService.DownloadedMediaBundle bundle = new PropertyMediaService.DownloadedMediaBundle(
                    "RM-VISION-PIPE", List.of(), pngPhotos, List.of(), List.of(), pngPhotos.size()
                );
                OllamaAgentService.LlmExtractionResult result = agent.extractMetadataWithTranscript(
                    "RM-VISION-PIPE", "Detached family home with downstairs WC", bundle, pngPhotos, (cur, tot, msg) -> {}
                );
                assertEquals("VISION_LLM", result.metadataSource());
                assertEquals(3, batchRequests.size(), "5 photos with batchSize=2 should issue 2+2+1=3 Ollama passes");
                assertTrue(result.metadata().hasDownstairsWc());
                assertTrue(result.fullLlmResponseLog().contains("Photo [5/5] (photo-05.png)"));
            } finally {
                agent.shutdown();
            }
        } finally {
            try (var walk = Files.walk(tmpDir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        }
    }

    @Test
    void batch5SqlLexerHardeningAndRightmovePhotoDedupeAndBusCalibration() throws Exception {
        // 1. ReadOnlySqlExecutor blocks quoted functions, E'...', U&'...', and nested block comments while allowing safe quoted columns
        assertThrows(IllegalArgumentException.class,
            () -> ReadOnlySqlExecutor.validate("SELECT \"pg_read_file\"('/etc/passwd')"));
        assertThrows(IllegalArgumentException.class,
            () -> ReadOnlySqlExecutor.validate("SELECT E'a\\' ', pg_read_file('/etc/passwd') -- '"));
        assertThrows(IllegalArgumentException.class,
            () -> ReadOnlySqlExecutor.validate("SELECT U&'test' FROM indexed_properties"));
        assertThrows(IllegalArgumentException.class,
            () -> ReadOnlySqlExecutor.validate("SELECT 1 /* /* */ ' */ , pg_sleep(5) -- '"));
        assertDoesNotThrow(
            () -> ReadOnlySqlExecutor.validate("SELECT \"price_gbp\" FROM indexed_properties LIMIT 1"));

        // 2. Rightmove canonicalizeRightmoveImageKey + flat PAGE_MODEL media extraction deduplicates resolutions
        String fullRes = "https://media.rightmove.co.uk/12k/11223/95001122/11223_ABC_IMG_00_0000.jpeg";
        String thumb476 = "https://media.rightmove.co.uk/dir/crop/10:9-16:9/12k/11223/95001122/11223_ABC_IMG_00_0000_max_476x317.jpeg";
        String thumb656 = "https://media.rightmove.co.uk/12k/11223/95001122/11223_ABC_IMG_00_0000_max_656x437.jpeg";
        String expectedKey = RightmovePortalClient.canonicalizeRightmoveImageKey(fullRes);
        assertEquals(expectedKey, RightmovePortalClient.canonicalizeRightmoveImageKey(thumb476));
        assertEquals(expectedKey, RightmovePortalClient.canonicalizeRightmoveImageKey(thumb656));

        JsonNode pageModelArr = om.readTree("""
            [
              {"propertyData": 1},
              {"images": 2, "floorplans": 5},
              [3, 4],
              {"url": "https://media.rightmove.co.uk/12k/1/IMG_00.jpeg"},
              {"url": 6},
              [7],
              "https://media.rightmove.co.uk/12k/1/IMG_01.jpeg",
              {"url": "https://media.rightmove.co.uk/property-floorplan/12k/1/FLP_00.jpeg"}
            ]
            """);
        JsonNode propData = pageModelArr.get(1);
        assertEquals(
            List.of("https://media.rightmove.co.uk/12k/1/IMG_00.jpeg", "https://media.rightmove.co.uk/12k/1/IMG_01.jpeg"),
            RightmovePortalClient.extractPageModelMediaUrls(pageModelArr, propData, "images")
        );
        assertEquals(
            List.of("https://media.rightmove.co.uk/property-floorplan/12k/1/FLP_00.jpeg"),
            RightmovePortalClient.extractPageModelMediaUrls(pageModelArr, propData, "floorplans")
        );

        // 3. Realistic Glasgow peak bus timing beats neither Cambuslang nor Bearsden ScotRail, and ignores unverified DB bus fallback
        OsmOverpassTransitClient osm = new OsmOverpassTransitClient(om);
        StationCommuteService commuteSvc = new StationCommuteService(osm);

        IndexedPropertyEntity cambuslang = new IndexedPropertyEntity();
        cambuslang.setListingId("RM-CAMB-BUS");
        cambuslang.setAddress("10 Burleigh Gardens, Cambuslang, G72");
        cambuslang.setLatitude(55.8170);
        cambuslang.setLongitude(-4.1600);
        cambuslang.setNearestStationName("Cambuslang");
        cambuslang.setDistanceToStationMiles(0.3);
        cambuslang.setNearestBusStopName("Fabricated Fake Stop");
        cambuslang.setWalkToBusStopMins(1);
        cambuslang.setBusFrequencyPeakPerHour(20);
        cambuslang.setBusOsmVerified(false);

        StationCommuteService.TransitEvaluation cambEval = commuteSvc.evaluateBestPublicTransport(
            cambuslang, commuteSvc.resolveStation("Cambuslang"), "Glasgow Central", List.of("Train", "Bus")
        );
        assertEquals("Train", cambEval.bestTransitMode(),
            "Cambuslang ScotRail must beat realistic peak Bus (options: " + cambEval.alternativeTransitSummary() + ")");
        StationCommuteService.ModeOption cambBus = cambEval.allOptions().stream()
            .filter(o -> "Bus".equals(o.mode())).findFirst().orElseThrow();
        assertTrue(cambBus.doorToTargetMins() >= 30, "Cambuslang Bus door-to-Central should be >= 30m, got " + cambBus.doorToTargetMins());
        assertFalse(cambBus.stopName().contains("Fabricated Fake Stop"), "Unverified DB bus stop must not be reused");

        // 4. PropertyIngestionPipeline post-shutdown submitAsyncEmbedding never queues uncompleted future / hangs
        PropertyEmbeddingService embSvc = new PropertyEmbeddingService(null, null, om, "http://127.0.0.1:1", "nomic-embed-text");
        PropertyIngestionPipeline pipeline = new PropertyIngestionPipeline(
            null, commuteSvc, null, null, embSvc, null, null, null, null, om
        );
        pipeline.shutdown();
        java.util.concurrent.CompletableFuture<Void> postShutdown = pipeline.submitAsyncEmbedding(cambuslang);
        assertTrue(postShutdown.isDone(), "Post-shutdown submitAsyncEmbedding must return an already-completed future");
        assertDoesNotThrow(pipeline::awaitPendingEmbeddings);
    }
}
