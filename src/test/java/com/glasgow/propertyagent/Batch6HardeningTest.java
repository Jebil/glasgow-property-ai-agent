package com.glasgow.propertyagent;

import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.model.ExtractedPropertyMetadata;
import com.glasgow.propertyagent.model.RankedPropertyResponse;
import com.glasgow.propertyagent.model.SchoolAndAreaProfile;
import com.glasgow.propertyagent.model.SearchFilterRequest;
import com.glasgow.propertyagent.model.StationProfile;
import com.glasgow.propertyagent.service.ai.ChatAssistantService;
import com.glasgow.propertyagent.service.ai.HeuristicMetadataExtractor;
import com.glasgow.propertyagent.service.ai.OllamaApiClient;
import com.glasgow.propertyagent.service.ai.OllamaPromptTemplates;
import com.glasgow.propertyagent.service.ai.PropertyEmbeddingService;
import com.glasgow.propertyagent.service.app.GlasgowSchoolAndAreaService;
import com.glasgow.propertyagent.service.app.HomeReportAnalyzerService;
import com.glasgow.propertyagent.service.app.OsmOverpassTransitClient;
import com.glasgow.propertyagent.service.app.PriceHistoryService;
import com.glasgow.propertyagent.service.app.PropertyScoringEngine;
import com.glasgow.propertyagent.service.app.ScottishOfferAndLbttService;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted regression suite covering Batch 6 fixes across RAG chunking,
 * heuristic reconciliation, JSON repair, Home Report parsing, ChatAssistant,
 * Scottish LBTT/HR extraction, scoring, school catchments, commute, and price history.
 */
class Batch6HardeningTest {

    private final ObjectMapper om = new ObjectMapper();

    @Test
    void heuristicMetadataExtractorHandlesEpcWcGarageConversionAndVerbNegations() {
        HeuristicMetadataExtractor extractor = new HeuristicMetadataExtractor();

        assertEquals("C", HeuristicMetadataExtractor.normalizeEpcRating("EPC Band C", ""));
        assertEquals("B", HeuristicMetadataExtractor.normalizeEpcRating("EPC Rating: Band B", ""));
        assertEquals("Unknown", HeuristicMetadataExtractor.normalizeEpcRating("10-year NHBC", "EPC - A full Home Report is available on request."));

        ExtractedPropertyMetadata firstFloorWc = new ExtractedPropertyMetadata(
            true, true, 3, "Rear", false, "None", "Fitted Kitchen",
            false, false, false, "Converted", false, "Unknown", 2,
            "Walk-in / Modern", "C", "Gas Central Heating", List.of()
        );
        ExtractedPropertyMetadata reconciled = extractor.reconcileLlmMetadata(
            firstFloorWc,
            "Spacious home with 1st floor WC, converted garage now a playroom. Property does not have an en-suite.",
            ""
        );
        assertFalse(reconciled.hasDownstairsWc());
        assertFalse(reconciled.hasMasterEnsuite());
        assertEquals(0, reconciled.drivewayCarCapacity());
        assertEquals(1, reconciled.totalBathrooms());
    }

    @Test
    void repairTruncatedJsonClosesNestedArraysAndIncompleteLiterals() {
        String truncatedNested = "{\"items\":[{\"a\":1,\"ok\":tru";
        String repairedNested = OllamaPromptTemplates.repairTruncatedJson(truncatedNested);
        JsonNode parsedNested = om.readTree(repairedNested);
        assertTrue(parsedNested.get("items").isArray());
        assertEquals(1, parsedNested.get("items").get(0).get("a").asInt());
        assertTrue(parsedNested.get("items").get(0).get("ok").asBoolean());

        String truncatedFalse = "{\"flag\":fals";
        String repairedFalse = OllamaPromptTemplates.extractCleanJsonObject(truncatedFalse);
        JsonNode parsedFalse = om.readTree(repairedFalse);
        assertFalse(parsedFalse.get("flag").asBoolean());

        String truncatedNull = "{\"flag\":false,\"note\":nul";
        String repairedNull = OllamaPromptTemplates.extractCleanJsonObject(truncatedNull);
        JsonNode parsedNull = om.readTree(repairedNull);
        assertFalse(parsedNull.get("flag").asBoolean());
        assertTrue(parsedNull.get("note").isNull());
    }

    @Test
    void homeReportAnalyzerDeduplicatesSectionsRejectsDimensionsAndGuardsCleanSurveys() {
        HomeReportAnalyzerService service = new HomeReportAnalyzerService();
        String duplicateAndDimensionSurvey = """
            Section 1 Summary Table
            Roof coverings: Repair category: 2
            Main walls 2.5m
            Roof coverings 2 storey

            Section 2 Detailed Notes
            Roof coverings
            Repair category: 2 Older moss growth noted.
            Heating and hot water
            Repair category: 1 Modern boiler.
            """;
        HomeReportAnalyzerService.HomeReportAnalysis parsed = service.analyzeHomeReportText(duplicateAndDimensionSurvey, 300_000);
        assertEquals(1, parsed.category1Count());
        assertEquals(1, parsed.category2Count());
        assertEquals(0, parsed.category3Count());

        OllamaApiClient hallucinatingLlm = new OllamaApiClient(om, "http://127.0.0.1:1") {
            @Override
            public List<String> fetchInstalledModels() {
                return List.of("gemma4:e2b");
            }

            @Override
            public JsonNode postChatJson(Map<String, Object> requestBody) {
                try {
                    return om.readTree("""
                        {"message":{"content":"{\\"homeReportValuationGbp\\":310000,\\"floorAreaSqm\\":120,\\"councilTaxBand\\":\\"E\\",\\"energyBand\\":\\"C\\",\\"category2Count\\":0,\\"category3Count\\":2,\\"repairWarnings\\":[\\"[Cat 3 Urgent] Roof: Severe failure\\"],\\"summary\\":\\"Summary.\\"}"}}
                        """);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };
        HomeReportAnalyzerService llmService = new HomeReportAnalyzerService(om, hallucinatingLlm, "gemma4:e2b");
        HomeReportAnalyzerService.HomeReportAnalysis cleanSurvey = llmService.analyzeHomeReportText(
            "Market value £310,000\nHeating and hot water\nRepair category: 1 Modern system.",
            300_000
        );
        assertEquals(1, cleanSurvey.category1Count());
        assertEquals(0, cleanSurvey.category3Count());
        assertTrue(cleanSurvey.repairWarnings().isEmpty());
    }

    @Test
    void chatAssistantPruningDropsWholeTurnsAndAcceptsStringifiedFilterValues() {
        List<Map<String, Object>> convo = new ArrayList<>();
        convo.add(Map.of("role", "system", "content", "System prompt"));
        convo.add(Map.of("role", "user", "content", "Old user question " + "x".repeat(4000)));
        convo.add(Map.of("role", "assistant", "content", "Old assistant reply " + "y".repeat(4000)));
        convo.add(Map.of("role", "user", "content", "Current question " + "z".repeat(4000)));

        ChatAssistantService.pruneConversationToBudget(convo, 4096);
        assertTrue(convo.size() >= 2);
        assertEquals("system", convo.get(0).get("role"));
        assertEquals("user", convo.get(1).get("role"));

        ChatAssistantService chat = new ChatAssistantService(
            new OllamaApiClient(om, "http://127.0.0.1:1"),
            om, null, null, null, null, "gemma4:e2b"
        );
        List<Map<String, Object>> actions = new ArrayList<>();
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("radiusMiles", "12.5");
        args.put("firstTimeBuyer", "true");
        args.put("maxPrice", "425,000");
        String toolOut = chat.executeTool("apply_filters", args, actions);
        assertTrue(toolOut.contains("\"queued\""));
        assertEquals(1, actions.size());
        @SuppressWarnings("unchecked")
        Map<String, Object> appliedFilters = (Map<String, Object>) actions.get(0).get("filters");
        assertEquals(12.5, appliedFilters.get("radiusMiles"));
        assertEquals(Boolean.TRUE, appliedFilters.get("firstTimeBuyer"));
        assertEquals(425_000, appliedFilters.get("maxPrice"));
    }

    @Test
    void scottishOfferAndLbttServicePrioritizesBelowHrSentenceBoundsAndInternalArea() {
        ScottishOfferAndLbttService svc = new ScottishOfferAndLbttService();

        assertEquals(315_000, svc.extractExplicitHrFromDescription(
            "Home Report available. Offers Over £300,000 — £15,000 below Home Report valuation!",
            300_000
        ));
        assertNull(svc.extractExplicitHrFromDescription(
            "Full Home Report available on request. Offers Over £210,000.",
            210_000
        ));

        Double sqm = svc.extractFloorAreaSqmFromDescription(
            "Generous garden patio 45 m2 with gross internal floor area 1,200 sq ft throughout."
        );
        assertNotNull(sqm);
        assertEquals(111.5, sqm, 0.2);
    }

    @Test
    void propertyScoringEngineHandlesMultiSchoolOrFlatNoMatchTightCommuteAndVerdictCap() {
        PropertyScoringEngine engine = new PropertyScoringEngine(om, null);
        StationCommuteService stationService = new StationCommuteService(new OsmOverpassTransitClient(om), om);
        StationProfile bearsden = stationService.resolveStation("Bearsden");

        IndexedPropertyEntity flat = new IndexedPropertyEntity();
        flat.setListingId("flat-test-1");
        flat.setTitle("2 Bed Flat — Roman Road, Bearsden");
        flat.setAddress("Roman Road, Bearsden, G61 2SY");
        flat.setPropertyType("Flat");
        flat.setPriceGbp(240_000);
        flat.setBedrooms(2);
        flat.setLatitude(55.9182);
        flat.setLongitude(-4.3315);
        flat.setNearestStationName("Bearsden");
        flat.setDistanceToStationMiles(0.3);
        flat.setRawDescription("Communal resident grounds and on-street parking.");

        ExtractedPropertyMetadata meta = new ExtractedPropertyMetadata(
            false, false, 1, "Front", false, "None", "Fitted Kitchen",
            false, false, false, "None", false, "Unknown", 0,
            "Good / Minor Cosmetic", "C", "Gas Central Heating", List.of()
        );
        StationCommuteService.TransitEvaluation transit = stationService.evaluateBestPublicTransport(
            flat, bearsden, "Glasgow Central", List.of("Train", "Bus")
        );

        SearchFilterRequest req = new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of("Flat"), List.of("Train", "Bus"),
            2, 350_000, 2, 45, false, false,
            List.of(
                new SearchFilterRequest.CriterionWeight("Bearsden Academy or Douglas Academy", "HIGH"),
                new SearchFilterRequest.CriterionWeight("Enclosed child-safe flat rear lawn", "MUST_HAVE"),
                new SearchFilterRequest.CriterionWeight("Private driveway parking", "HIGH")
            ),
            "rightmove", false
        );

        RankedPropertyResponse resp = engine.evaluateAndScoreProperty(flat, meta, bearsden, transit, req);
        assertTrue(resp.matchedCriteria().stream().anyMatch(m -> m.contains("Bearsden Academy")));
        assertTrue(resp.compromisedCriteria().stream().anyMatch(c -> c.startsWith("[MUST_HAVE Missing]")));
        assertTrue(resp.compromisedCriteria().stream().anyMatch(c -> c.startsWith("[HIGH Missing]") && c.contains("driveway")));
        assertTrue(resp.aiFamilyVerdict().contains("capped: 1 Must-Have missed"));
        assertTrue(resp.overallScore() <= 65);

        IndexedPropertyEntity lenzieProp = new IndexedPropertyEntity();
        lenzieProp.setListingId("lenzie-subway-gate");
        lenzieProp.setAddress("Kirkintilloch Road, Lenzie, G66");
        lenzieProp.setLatitude(55.9225);
        lenzieProp.setLongitude(-4.1544);
        lenzieProp.setNearestStationName("Lenzie");
        lenzieProp.setDistanceToStationMiles(0.2);
        StationCommuteService.TransitEvaluation subwayOnly = stationService.evaluateBestPublicTransport(
            lenzieProp, stationService.resolveStation("Lenzie"), "Hillhead Subway", List.of("Subway")
        );
        assertEquals("Subway", subwayOnly.bestTransitMode());
    }

    @Test
    void schoolCatchmentAndPriceHistoryEdgeCasesAreGuarded() {
        GlasgowSchoolAndAreaService schoolService = new GlasgowSchoolAndAreaService(om);
        SchoolAndAreaProfile shawlands = schoolService.resolveProfile(
            "120 Thornliebank Road, Shawlands, Glasgow G43 1AA",
            "2 Bed Flat — Shawlands",
            55.8295, -4.2810
        );
        assertFalse(shawlands.nonDenomSecondary().contains("Woodfarm High"));

        PriceHistoryService priceHistory = new PriceHistoryService();
        priceHistory.recordInitialListing("prop-1", 250_000, "Offers Over", null);
        priceHistory.recordPriceChange("prop-1", 250_000, 250_000, "Offers Over", null);
        assertEquals(1, priceHistory.getHistory("prop-1").size());
    }

    @Test
    void embeddingServiceAggregatesShortFeatureParagraphsInsteadOfDroppingThem() {
        PropertyEmbeddingService embeddingService = new PropertyEmbeddingService(
            null, null, om, "http://127.0.0.1:1", "nomic-embed-text"
        );
        IndexedPropertyEntity entity = new IndexedPropertyEntity();
        entity.setListingId("chunk-test-1");
        entity.setTitle("3 Bed Semi-Detached");
        entity.setAddress("Bearsden, G61");
        entity.setPropertyType("Semi-Detached");
        entity.setPriceGbp(325_000);
        entity.setBedrooms(3);
        entity.setRawDescription("Downstairs WC\n\nMaster En-Suite\n\nPrivate driveway\n\nCouncil Tax Band E");

        List<PropertyEmbeddingService.ChunkRecord> chunks = embeddingService.extractPropertyChunks(entity);
        assertTrue(chunks.stream().anyMatch(c ->
            "DESCRIPTION".equals(c.chunkType())
                && c.chunkText().contains("Downstairs WC")
                && c.chunkText().contains("Master En-Suite")
                && !c.chunkText().contains("Council Tax Band E")
        ));
    }
}
