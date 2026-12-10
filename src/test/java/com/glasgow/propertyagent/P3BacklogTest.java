package com.glasgow.propertyagent;

import com.glasgow.propertyagent.controller.GlobalApiExceptionHandler;
import com.glasgow.propertyagent.controller.PropertyAgentController;
import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.model.PriceHistoryEvent;
import com.glasgow.propertyagent.model.SchoolAndAreaProfile;
import com.glasgow.propertyagent.model.StationProfile;
import com.glasgow.propertyagent.repository.IndexedPropertyRepository;
import com.glasgow.propertyagent.service.ai.ChatAssistantService;
import com.glasgow.propertyagent.service.ai.OllamaAgentService;
import com.glasgow.propertyagent.service.ai.OllamaApiClient;
import com.glasgow.propertyagent.service.app.BuyerWorkflowService;
import com.glasgow.propertyagent.service.app.CommuteAdvisoryService;
import com.glasgow.propertyagent.service.app.GlasgowSchoolAndAreaService;
import com.glasgow.propertyagent.service.app.HomeReportAnalyzerService;
import com.glasgow.propertyagent.service.app.OsmOverpassTransitClient;
import com.glasgow.propertyagent.service.app.PriceHistoryService;
import com.glasgow.propertyagent.service.app.PropertyIngestionPipeline;
import com.glasgow.propertyagent.service.app.PropertyMetadataCache;
import com.glasgow.propertyagent.service.app.RailBranchGraph;
import com.glasgow.propertyagent.service.app.RiverClydeTopology;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import com.glasgow.propertyagent.service.app.UkPostcodeGeocodingClient;
import com.glasgow.propertyagent.service.scraping.OnTheMarketPortalClient;
import com.glasgow.propertyagent.service.scraping.PropertyMediaService;
import com.glasgow.propertyagent.service.scraping.RightmovePortalClient;
import com.glasgow.propertyagent.service.scraping.RightmoveScraperService;
import com.glasgow.propertyagent.service.scraping.ScrapeJobStateTracker;
import com.sun.net.httpserver.HttpServer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration & unit test suite covering P3-01..P3-05 product enhancements.
 */
class P3BacklogTest {

    private final ObjectMapper om = new ObjectMapper();

    @Test
    void p3_01_riverClydeTopologyAndServedLinesBranchGraph() {
        assertEquals(RiverClydeTopology.ClydeBank.SOUTH_BANK, RiverClydeTopology.classifyBank(55.8780, -4.3880)); // Renfrew
        assertEquals(RiverClydeTopology.ClydeBank.NORTH_BANK, RiverClydeTopology.classifyBank(55.8925, -4.3867)); // Yoker
        assertEquals(RiverClydeTopology.ClydeBank.SOUTH_BANK, RiverClydeTopology.classifyBank(55.9250, -4.5760)); // Langbank
        assertEquals(RiverClydeTopology.ClydeBank.NORTH_BANK, RiverClydeTopology.classifyBank(55.9461, -4.5664)); // Dumbarton
        assertEquals(RiverClydeTopology.ClydeBank.EAST_OF_TIDAL_CLYDE, RiverClydeTopology.classifyBank(55.8180, -4.0840)); // Uddingston

        assertTrue(RiverClydeTopology.crossesRiverClyde(55.8780, -4.3880, 55.8925, -4.3867));
        assertFalse(RiverClydeTopology.crossesRiverClyde(55.8780, -4.3880, 55.8467, -4.4239)); // Renfrew <-> Paisley
        assertEquals(9.0, RiverClydeTopology.crossingPenaltyMiles(55.9250, -4.5760, 55.9461, -4.5664));
        assertEquals(3.2, RiverClydeTopology.crossingPenaltyMiles(55.8780, -4.3880, 55.8925, -4.3867));
        assertEquals(0.7, RiverClydeTopology.crossingPenaltyMiles(55.8500, -4.2900, 55.8690, -4.2900));

        StationCommuteService scs = new StationCommuteService(new OsmOverpassTransitClient(om), om);

        // Renfrew sits geographically close to North Bank Yoker across the Clyde, so Clyde penalty steers to South Bank rail
        StationCommuteService.NearestStationMatch renfrewMatch = scs.resolveNearestStation(55.8780, -4.3880, "Renfrew PA4");
        double[] matchedCoords = scs.resolveStationCoordinates(renfrewMatch.station().stationName());
        assertEquals(RiverClydeTopology.ClydeBank.SOUTH_BANK,
            RiverClydeTopology.classifyBank(matchedCoords[0], matchedCoords[1]),
            "Renfrew must resolve to a South Bank station, got " + renfrewMatch.station().stationName());

        // Langbank on South Bank: Dumbarton Central is 1.42 mi straight-line across the Firth (Bishopton on South Bank is 2.99 mi)
        IndexedPropertyEntity langbankProp = new IndexedPropertyEntity();
        langbankProp.setLatitude(55.9250);
        langbankProp.setLongitude(-4.5760);
        langbankProp.setAddress("Main Road, Langbank, PA14");
        assertFalse(scs.hasNearbyFreeParkingStation(langbankProp, 2.5));

        // Renfrew on South Bank: Jordanhill/Drumry/Dalmuir (<2.5 mi straight-line across Clyde) are penalized; Hawkhead (2.64 mi South Bank) succeeds at 3.0 mi
        IndexedPropertyEntity renfrewProp = new IndexedPropertyEntity();
        renfrewProp.setLatitude(55.8780);
        renfrewProp.setLongitude(-4.3880);
        renfrewProp.setAddress("Glebe Street, Renfrew, PA4");
        assertFalse(scs.hasNearbyFreeParkingStation(renfrewProp, 2.5));
        assertTrue(scs.hasNearbyFreeParkingStation(renfrewProp, 3.0));

        Map<String, Object> partickInfo = scs.lookupStationDetails("Partick");
        assertNotNull(partickInfo);
        assertEquals("NORTH_BANK", partickInfo.get("clydeBank"));
        @SuppressWarnings("unchecked")
        List<String> served = (List<String>) partickInfo.get("servedLines");
        assertTrue(served.contains("ARGYLE_VIA_MILNGAVIE") && served.contains("HELENSBURGH_SINGER_NC"));

        // Opposite-side same-line through-train (Milngavie NW -> Motherwell SE on ARGYLE_VIA_MILNGAVIE)
        StationProfile milngavie = scs.resolveStation("Milngavie");
        double[] motherwellCoords = scs.resolveStationCoordinates("Motherwell");
        StationCommuteService.ModeOption crossThrough = scs.evaluateSingleStationTrainOption(
            milngavie, 0.2, null, "Motherwell", "motherwell", motherwellCoords
        );
        assertTrue(crossThrough.inVehicleMins() >= 30,
            "Milngavie -> Motherwell cross-city trip should be >= 30m, got " + crossThrough.inVehicleMins() + "m");
        assertTrue(crossThrough.routeSummary().contains("Milngavie") && crossThrough.routeSummary().contains("Motherwell"),
            crossThrough.routeSummary());
        assertTrue(scs.getScotRailRouter().findDirectEdge("MLN", "MTH").isPresent(),
            "Evening Milngavie -> Motherwell direct through-trains remain recorded in NTROD edges");

        // 1-hop junction interchange (Bearsden -> Dalmuir via Hyndland/Partick faster than going into Central + back)
        StationProfile bearsden = scs.resolveStation("Bearsden");
        double[] dalmuirCoords = scs.resolveStationCoordinates("Dalmuir");
        StationCommuteService.ModeOption junctionOpt = scs.evaluateSingleStationTrainOption(
            bearsden, 0.3, null, "Dalmuir", "dalmuir", dalmuirCoords
        );
        assertTrue(junctionOpt.inVehicleMins() < bearsden.typicalTrainToGlasgowCentralMins()
            + scs.resolveStation("Dalmuir").typicalTrainToGlasgowCentralMins(),
            "Bearsden -> Dalmuir junction interchange should beat via-Central sum (" + junctionOpt.inVehicleMins() + "m)");
        assertFalse(RailBranchGraph.isOppositeSideOfCityCentre(
            scs.resolveStationCoordinates("Bearsden"),
            scs.resolveStationCoordinates("Hyndland")
        ));
    }

    @Test
    void p3_02_postcodesIoClientResolvesFullPostcodesAndOutcodesWithCacheAndOfflineFallback() throws Exception {
        AtomicInteger hits = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/postcodes/", exchange -> {
            hits.incrementAndGet();
            String path = exchange.getRequestURI().getPath();
            byte[] body;
            int code;
            if (path.endsWith("/G733AA")) {
                code = 200;
                body = """
                    {
                      "status": 200,
                      "result": {
                        "postcode": "G73 3AA",
                        "latitude": 55.82851,
                        "longitude": -4.21302,
                        "admin_district": "South Lanarkshire",
                        "outcode": "G73",
                        "codes": {"lsoa": "S01012645"}
                      }
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            } else {
                code = 404;
                body = "{\"status\":404,\"error\":\"Postcode not found\"}".getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/outcodes/", exchange -> {
            hits.incrementAndGet();
            byte[] body = """
                {
                  "status": 200,
                  "result": {
                    "outcode": "FK10",
                    "latitude": 56.1152,
                    "longitude": -3.7901,
                    "admin_district": ["Clackmannanshire"]
                  }
                }
                """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            UkPostcodeGeocodingClient client = new UkPostcodeGeocodingClient(om, true, baseUrl);
            assertEquals("G73 3AA", client.extractFullPostcode("24 Buchanan Drive, g733aa").orElseThrow());

            StationCommuteService scs = new StationCommuteService(new OsmOverpassTransitClient(om), om);
            scs.setPostcodeGeocodingClient(client);

            double[] first = scs.resolveCenterCoordinatesOptional("G73 3AA").orElseThrow();
            assertEquals(55.82851, first[0], 0.0001);
            assertEquals(-4.21302, first[1], 0.0001);

            // Second lookup hits Caffeine cache with zero extra HTTP calls
            double[] second = scs.resolveCenterCoordinatesOptional("g733aa").orElseThrow();
            assertEquals(55.82851, second[0], 0.0001);
            assertEquals(1, hits.get());

            double[] outcodeCoords = scs.resolveCenterCoordinatesOptional("FK10").orElseThrow();
            assertEquals(56.1152, outcodeCoords[0], 0.0001);
            assertEquals(-3.7901, outcodeCoords[1], 0.0001);

            GlasgowSchoolAndAreaService schoolSvc = new GlasgowSchoolAndAreaService(om);
            schoolSvc.setPostcodeGeocodingClient(client);
            SchoolAndAreaProfile profile = schoolSvc.resolveProfile("99 Unknown Terrace, G73 3AA", "", 0.0, 0.0);
            assertTrue(profile.neighbourhoodName().toLowerCase().contains("rutherglen")
                || profile.councilArea().toLowerCase().contains("south lanarkshire"),
                "Resolved profile should align with Rutherglen / South Lanarkshire: " + profile);

            // Offline / unreachable URL falls back safely to Optional.empty()
            UkPostcodeGeocodingClient offlineClient = new UkPostcodeGeocodingClient(om, true, "http://127.0.0.1:1");
            assertTrue(offlineClient.lookupPostcode("G73 3AA").isEmpty());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void p3_03_multiEventPriceHistoryLedgerTracksDropsIncreasesAndApiExposure() throws Exception {
        Path v5 = Path.of("src/main/resources/db/migration/V5__price_history_ledger.sql");
        assertTrue(Files.exists(v5), "V5 migration must exist");
        String v5Sql = Files.readString(v5);
        assertTrue(v5Sql.contains("property_price_history"));
        assertTrue(v5Sql.contains("ON DELETE CASCADE"));
        assertTrue(v5Sql.contains("idx_price_history_listing_time"));

        IndexedPropertyEntity entity = new IndexedPropertyEntity();
        entity.setListingId("RM-LEDGER-1");
        entity.setTitle("4 Bed Detached — Bearsden");
        entity.setAddress("12 Roman Road, Bearsden, G61 2SL");
        entity.setPropertyType("Detached");
        entity.setPriceGbp(415_000);
        entity.setPreviousPriceGbp(450_000);
        entity.setPriceQualifier("Fixed Price");
        entity.setBedrooms(4);
        entity.setLatitude(55.9189);
        entity.setLongitude(-4.3331);
        entity.setNearestStationName("Bearsden");
        entity.setDistanceToStationMiles(0.3);
        entity.setIndexedAt(Instant.now());

        IndexedPropertyRepository repoStub = (IndexedPropertyRepository) Proxy.newProxyInstance(
            IndexedPropertyRepository.class.getClassLoader(),
            new Class<?>[]{IndexedPropertyRepository.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "count" -> 1L;
                case "findAll" -> List.of(entity);
                case "findById" -> (args != null && args.length == 1 && "RM-LEDGER-1".equals(args[0]))
                    ? Optional.of(entity) : Optional.empty();
                case "updateListingPriceChange", "updateListingQualifierOnly", "touchLastSeen" -> 1;
                case "findAllMetadataJson", "findAllStationUpgradeProjections" -> List.of();
                default -> null;
            }
        );

        PriceHistoryService historyService = new PriceHistoryService();
        StationCommuteService scs = new StationCommuteService(new OsmOverpassTransitClient(om), om);
        OllamaAgentService ollama = new OllamaAgentService(om, null, "http://127.0.0.1:1", "gemma4:E2B", "gemma4:E2B");
        ScrapeJobStateTracker tracker = new ScrapeJobStateTracker(repoStub);
        PropertyIngestionPipeline pipeline = new PropertyIngestionPipeline(
            repoStub, scs, ollama, new PropertyMediaService(), null, new PropertyMetadataCache(),
            new RightmovePortalClient(null, scs, om, "TestAgent"),
            new OnTheMarketPortalClient(om, "TestAgent"),
            tracker, om
        );
        pipeline.setPriceHistoryService(historyService);

        // Initial listing event
        historyService.recordInitialListing("RM-LEDGER-1", 450_000, "Offers Over", Instant.now().minusSeconds(300));
        Map<String, IndexedPropertyRepository.ListingPriceSnapshot> snapshots = new java.util.HashMap<>();
        snapshots.put("RM-LEDGER-1", new IndexedPropertyRepository.ListingPriceSnapshot() {
            @Override public String getListingId() { return "RM-LEDGER-1"; }
            @Override public int getPriceGbp() { return 450_000; }
            @Override public Integer getPreviousPriceGbp() { return null; }
            @Override public String getPriceQualifier() { return "Offers Over"; }
        });

        pipeline.syncExistingListingDelta("RM-LEDGER-1", 435_000, "Offers Over", snapshots);
        pipeline.syncExistingListingDelta("RM-LEDGER-1", 435_000, "Fixed Price", snapshots);
        pipeline.syncExistingListingDelta("RM-LEDGER-1", 415_000, "Fixed Price", snapshots);

        List<PriceHistoryEvent> events = historyService.getHistory("RM-LEDGER-1");
        assertEquals(4, events.size());
        assertEquals(415_000, events.get(0).priceGbp());
        assertEquals("PRICE_DROP", events.get(0).eventType());
        assertEquals(-20_000, events.get(0).deltaGbp());
        assertEquals("QUALIFIER_CHANGE", events.get(1).eventType());
        assertEquals(450_000, historyService.computePeakPrice(415_000, events));
        assertEquals(35_000, historyService.computeTotalDropFromPeak(415_000, events));

        PropertyAgentController controller = new PropertyAgentController(
            repoStub, scs, ollama, null, null, new PropertyMetadataCache(),
            new BuyerWorkflowService(), new HomeReportAnalyzerService(),
            new GlasgowSchoolAndAreaService(om), new CommuteAdvisoryService(scs, ollama), om, null
        );
        controller.setPriceHistoryService(historyService);

        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(new GlobalApiExceptionHandler())
            .build();

        mvc.perform(get("/api/properties/RM-LEDGER-1/price-history"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.listingId").value("RM-LEDGER-1"))
            .andExpect(jsonPath("$.eventCount").value(4))
            .andExpect(jsonPath("$.peakPriceGbp").value(450_000))
            .andExpect(jsonPath("$.totalPriceDropGbp").value(35_000));

        mvc.perform(post("/api/properties/RM-LEDGER-1/inspect"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.priceHistory.length()").value(4));
    }

    @Test
    void p3_04_scannedHomeReportPdfTriggersVisionOcrFallback() throws Exception {
        byte[] scannedPdfBytes;
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            BufferedImage img = new BufferedImage(400, 560, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 400, 560);
            g.setColor(Color.BLACK);
            g.drawString("SCANNED SINGLE SURVEY", 40, 60);
            g.dispose();

            PDImageXObject pdImage = LosslessFactory.createFromImage(doc, img);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.drawImage(pdImage, 0, 0, 400, 560);
            }
            doc.save(baos);
            scannedPdfBytes = baos.toByteArray();
        }

        HomeReportAnalyzerService noOcrService = new HomeReportAnalyzerService(om, null, "gemma4:E2B");
        assertTrue(noOcrService.extractTextFromPdfBytes(scannedPdfBytes).isBlank(),
            "Image-only scanned PDF must have zero embedded text");
        List<byte[]> renderedPages = noOcrService.renderPdfPagesForOcr(scannedPdfBytes, 2, 120f);
        assertEquals(1, renderedPages.size());
        assertEquals((byte) 0xFF, renderedPages.get(0)[0]);
        assertEquals((byte) 0xD8, renderedPages.get(0)[1]);
        assertThrows(IllegalArgumentException.class, () -> noOcrService.analyzePdfBytes(scannedPdfBytes, 355_000));

        AtomicBoolean sawImagesField = new AtomicBoolean(false);
        OllamaApiClient visionStub = new OllamaApiClient(om, "http://127.0.0.1:1") {
            @Override
            public JsonNode postChatJson(Map<String, Object> requestBody) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> msgs = (List<Map<String, Object>>) requestBody.get("messages");
                if (msgs != null && !msgs.isEmpty() && msgs.get(0).containsKey("images")) {
                    sawImagesField.set(true);
                    return om.readTree("""
                        {
                          "message": {
                            "content": "Scottish Home Report Single Survey\\nSection 4 Market Value: £365,000\\nGross internal floor area: 118 sq m\\nCouncil Tax Band: E\\nCurrent Energy Efficiency Rating: C\\nRoof coverings: Repair Category 2 - cracked slates require routine overhaul."
                          }
                        }
                        """);
                }
                return om.readTree("""
                    {
                      "message": {
                        "content": "{\\"homeReportValuationGbp\\":365000,\\"floorAreaSqm\\":118,\\"councilTaxBand\\":\\"E\\",\\"energyBand\\":\\"C\\",\\"category2Count\\":1,\\"category3Count\\":0,\\"repairWarnings\\":[\\"[Cat 2 Repair] Roof coverings: cracked slates\\"],\\"summary\\":\\"Sound family home valued at £365,000 with minor Cat 2 roof maintenance.\\"}"
                      }
                    }
                    """);
            }
        };

        HomeReportAnalyzerService ocrService = new HomeReportAnalyzerService(om, visionStub, "gemma4:E2B", "gemma4:E2B");
        HomeReportAnalyzerService.HomeReportAnalysis analysis = ocrService.analyzePdfBytes(scannedPdfBytes, 355_000);
        assertTrue(sawImagesField.get(), "Vision OCR fallback must transmit rendered page JPEG images");
        assertTrue(analysis.llmEnriched());
        assertEquals(365_000, analysis.homeReportValuationGbp());
        assertEquals(118.0, analysis.floorAreaSqm());
        assertEquals("E", analysis.councilTaxBand());
        assertEquals("C", analysis.energyBand());
        assertTrue(analysis.category2Count() >= 1);
        assertTrue(analysis.summary().contains("Vision OCR"), analysis.summary());
    }

    @Test
    void p3_05_ollamaChatTokenStreamingEmitsToolTokenThinkingAndDoneEvents() throws Exception {
        // 1. Direct SSE aggregation + mid-stream cancellation check
        String sampleSse = """
            data: {"choices":[{"delta":{"content":"","reasoning_content":"Checking "}}]}

            data: {"choices":[{"delta":{"content":"Hello ","reasoning_content":"done."}}]}

            data: {"choices":[{"delta":{"content":"world!"},"finish_reason":"stop"}],"usage":{"prompt_tokens":42,"completion_tokens":15}}

            data: [DONE]
            """;
        com.appplatform.ai.LlamaCppClient directClient = new com.appplatform.ai.LlamaCppClient(om, "http://127.0.0.1:1", "http://127.0.0.1:1");
        List<String> contentChunks = new ArrayList<>();
        List<String> thinkingChunks = new ArrayList<>();
        JsonNode agg = directClient.aggregateSseStream(
            new ByteArrayInputStream(sampleSse.getBytes(StandardCharsets.UTF_8)),
            (cDelta, tDelta) -> {
                if (!cDelta.isEmpty()) contentChunks.add(cDelta);
                if (!tDelta.isEmpty()) thinkingChunks.add(tDelta);
            },
            () -> false
        );
        directClient.shutdown();
        assertEquals(List.of("Hello ", "world!"), contentChunks);
        assertEquals(List.of("Checking ", "done."), thinkingChunks);
        assertEquals("Hello world!", agg.path("message").path("content").asString());
        assertEquals("Checking done.", agg.path("message").path("thinking").asString());
        assertEquals(42, agg.path("prompt_eval_count").asInt());

        // 2. End-to-end streaming round-trip through ChatAssistantService -> OpenAI SSE server -> token SSE events
        AtomicInteger callNum = new AtomicInteger(0);
        HttpServer llamaServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llamaServer.createContext("/v1/chat/completions", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode reqJson = om.readTree(reqBody);
            assertTrue(reqJson.path("stream").asBoolean(false), "ChatAssistantService must request stream=true");

            int call = callNum.incrementAndGet();
            String sse;
            if (call == 1) {
                sse = "data: {\"choices\":[{\"delta\":{\"content\":\"\",\"tool_calls\":[{\"index\":0,\"id\":\"tc1\",\"type\":\"function\",\"function\":{\"name\":\"get_job_status\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":50,\"completion_tokens\":12}}\n\n"
                    + "data: [DONE]\n\n";
            } else {
                sse = ""
                    + "data: {\"choices\":[{\"delta\":{\"content\":\"<think>check \"}}]}\n\n"
                    + "data: {\"choices\":[{\"delta\":{\"content\":\"ok</think>Recommended: \"}}]}\n\n"
                    + "data: {\"choices\":[{\"delta\":{\"content\":\"24 Buchanan Drive.\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":80,\"completion_tokens\":10}}\n\n"
                    + "data: [DONE]\n\n";
            }
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        llamaServer.start();
        try {
            String llamaUrl = "http://127.0.0.1:" + llamaServer.getAddress().getPort();
            OllamaApiClient streamingClient = new OllamaApiClient(om, llamaUrl, 30, 8192);
            IndexedPropertyRepository repoStub = (IndexedPropertyRepository) Proxy.newProxyInstance(
                IndexedPropertyRepository.class.getClassLoader(),
                new Class<?>[]{IndexedPropertyRepository.class},
                (proxy, method, args) -> "count".equals(method.getName()) ? 0L : null
            );
            StationCommuteService scs = new StationCommuteService(new OsmOverpassTransitClient(om), om);
            RightmoveScraperService scraper = new RightmoveScraperService(
                repoStub, new ScrapeJobStateTracker(repoStub),
                new RightmovePortalClient(null, scs, om, "TestAgent"),
                new OnTheMarketPortalClient(om, "TestAgent"),
                null, new PropertyMediaService()
            );
            ChatAssistantService chatService = new ChatAssistantService(
                streamingClient, om, null, null, null, null, scraper, null, scs, "qwen3:8b", 8192
            );

            List<String> emittedEventTypes = Collections.synchronizedList(new ArrayList<>());
            List<String> streamedDeltas = Collections.synchronizedList(new ArrayList<>());
            AtomicBoolean doneSeen = new AtomicBoolean(false);

            ChatAssistantService.ChatRequest req = new ChatAssistantService.ChatRequest(
                List.of(new ChatAssistantService.ChatMessage("user", "Check scraper status and recommend a listing.")),
                Map.of("maxPrice", 450000),
                List.of()
            );
            ChatAssistantService.ChatResponse response = chatService.chat(req, (eventType, payload) -> {
                emittedEventTypes.add(eventType);
                if ("token".equals(eventType) && payload instanceof Map<?, ?> map) {
                    Object d = map.get("delta");
                    if (d != null) streamedDeltas.add(String.valueOf(d));
                } else if ("done".equals(eventType)) {
                    doneSeen.set(true);
                }
            }, () -> false);

            assertTrue(doneSeen.get());
            assertTrue(emittedEventTypes.contains("tool"), "Expected tool SSE event: " + emittedEventTypes);
            assertTrue(emittedEventTypes.contains("thinking"), "Expected thinking SSE event: " + emittedEventTypes);
            assertTrue(emittedEventTypes.contains("token"), "Expected incremental token SSE events: " + emittedEventTypes);
            assertEquals("Recommended: 24 Buchanan Drive.", String.join("", streamedDeltas));
            assertEquals("Recommended: 24 Buchanan Drive.", response.reply());
            assertEquals("check ok", response.thinking());
            streamingClient.shutdown();
        } finally {
            llamaServer.stop(0);
        }
    }
}
