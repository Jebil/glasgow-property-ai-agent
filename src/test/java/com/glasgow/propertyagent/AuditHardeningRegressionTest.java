package com.glasgow.propertyagent;

import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.model.BuyerWorkflowState;
import com.glasgow.propertyagent.model.ExtractedPropertyMetadata;
import com.glasgow.propertyagent.model.RankedPropertyResponse;
import com.glasgow.propertyagent.model.SchoolAndAreaProfile;
import com.glasgow.propertyagent.model.ScottishCostBreakdown;
import com.glasgow.propertyagent.model.SearchFilterRequest;
import com.glasgow.propertyagent.model.StationProfile;
import com.glasgow.propertyagent.service.ai.HeuristicMetadataExtractor;
import com.glasgow.propertyagent.service.ai.OllamaPromptTemplates;
import com.glasgow.propertyagent.service.ai.WebSearchClient;
import com.glasgow.propertyagent.service.app.GlasgowSchoolAndAreaService;
import com.glasgow.propertyagent.service.app.OsmOverpassTransitClient;
import com.glasgow.propertyagent.service.app.PropertyScoringEngine;
import com.glasgow.propertyagent.service.app.ScottishOfferAndLbttService;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import com.glasgow.propertyagent.service.schedule.PropertyDailyFetchScheduler;
import com.glasgow.propertyagent.service.scraping.OnTheMarketPortalClient;
import com.glasgow.propertyagent.service.scraping.PortalListingCandidate;
import com.glasgow.propertyagent.service.scraping.RightmovePortalClient;
import com.glasgow.propertyagent.service.scraping.RightmoveScraperService;
import com.glasgow.propertyagent.service.scraping.ScrapeJobStateTracker;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class AuditHardeningRegressionTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void jackson3NullNodeFallbacksPreserveDefaultsInPortalClients() {
        OnTheMarketPortalClient otmClient = new OnTheMarketPortalClient(objectMapper, "TestAgent");
        String otmJson = """
            {
              "props": {
                "pageProps": {
                  "initialReduxState": {
                    "results": {
                      "totalResults": null,
                      "propertyCount": "12 properties",
                      "list": [
                        {
                          "id": "999",
                          "address": "10 Main Street, Uddingston",
                          "price": "£250,000",
                          "details-url": null,
                          "cover-image": { "default": null },
                          "agent": { "name": null }
                        }
                      ]
                    }
                  }
                }
              }
            }
            """;

        PortalListingCandidate.PageCards otmCards = otmClient.parseSearchCards(otmJson);
        assertEquals(12, otmCards.totalResults());
        assertEquals(1, otmCards.candidates().size());
        PortalListingCandidate otmCandidate = otmCards.candidates().get(0);
        assertEquals("https://www.onthemarket.com/details/999/", otmCandidate.listingUrl());
        assertTrue(otmCandidate.coverImgUrl().startsWith("https://images.unsplash.com/"),
            "Null cover-image.default must fall back to DEFAULT_COVER_IMG, got: " + otmCandidate.coverImgUrl());
        assertEquals("Local Agent", otmCandidate.agentName());

        StationCommuteService stationService = new StationCommuteService(
            new OsmOverpassTransitClient(objectMapper), objectMapper
        );
        RightmovePortalClient rmClient = new RightmovePortalClient(null, stationService, objectMapper, "TestAgent");
        String rmJson = """
            {
              "props": {
                "pageProps": {
                  "searchResults": {
                    "resultCount": "1",
                    "properties": [
                      {
                        "id": "123456",
                        "displayAddress": null,
                        "price": { "amount": 310000 }
                      }
                    ]
                  }
                }
              }
            }
            """;

        PortalListingCandidate.PageCards rmCards = rmClient.parseSearchCards(rmJson);
        assertEquals(1, rmCards.candidates().size());
        assertEquals("Greater Glasgow", rmCards.candidates().get(0).address());
    }

    static class StubSchedulerScraper extends RightmoveScraperService {
        Consumer<ScrapeJobStatus> listener;
        boolean acceptNext = true;
        String startedAtToReturn = "2026-12-05T16:00:00Z";
        int calls = 0;

        StubSchedulerScraper() {
            super(null, new ScrapeJobStateTracker(), null, null, null, null);
        }

        @Override
        public Runnable subscribeStatusUpdates(Consumer<ScrapeJobStatus> l) {
            this.listener = l;
            return () -> {};
        }

        @Override
        public ScrapeJobStatus startBackgroundScrape(
                String centerLocation,
                double radiusMiles,
                String provider,
                List<String> propertyTypes,
                int maxPrice,
                int minBedrooms) {
            calls++;
            boolean accepted = acceptNext;
            return new ScrapeJobStatus(
                accepted, accepted, "SCRAPE", "RUNNING", centerLocation, radiusMiles,
                "", 0, 0, 0, 0, 0, "", "", "", 0, 0, 0, 0, 0, 0, 10L,
                startedAtToReturn, "", 0, accepted ? "Job started" : "Busy",
                centerLocation, radiusMiles, 0, 0, List.of()
            );
        }
    }

    @Test
    void schedulerCorrelatesJobCompletionByStartedAtAndCancelsPendingRetryOnManualTrigger() throws Exception {
        StubSchedulerScraper scraper = new StubSchedulerScraper();
        PropertyDailyFetchScheduler scheduler = new PropertyDailyFetchScheduler(scraper);
        try {
            scraper.startedAtToReturn = "2026-12-05T16:00:00Z";
            scheduler.runDailyPropertyFetch();
            assertEquals(1, scraper.calls);
            assertTrue(scheduler.getLastStatus().startsWith("Job started (SCHEDULED)"));

            // Mismatched startedAt must be ignored
            scraper.listener.accept(new RightmoveScraperService.ScrapeJobStatus(
                false, true, "SCRAPE", "COMPLETED", "Glasgow Central", 15.0,
                "", 0, 0, 0, 0, 0, "", "", "", 0, 0, 0, 0, 0, 0, 10L,
                "1999-01-01T00:00:00Z", "1999-01-01T00:01:00Z", 60, "Old job finished",
                "Glasgow Central", 15.0, 0, 0, List.of()
            ));
            assertTrue(scheduler.getLastStatus().startsWith("Job started (SCHEDULED)"),
                "Mismatched startedAt should not overwrite active outcome: " + scheduler.getLastStatus());

            // Matching startedAt updates outcome
            scraper.listener.accept(new RightmoveScraperService.ScrapeJobStatus(
                false, true, "SCRAPE", "COMPLETED", "Glasgow Central", 15.0,
                "", 0, 0, 0, 0, 0, "", "", "", 0, 0, 1, 0, 0, 0, 11L,
                "2026-12-05T16:00:00Z", "2026-12-05T16:02:00Z", 120, "All done",
                "Glasgow Central", 15.0, 0, 0, List.of()
            ));
            assertTrue(scheduler.getLastStatus().startsWith("COMPLETED (SCHEDULED)"),
                "Matching startedAt should update lastStatus: " + scheduler.getLastStatus());

            // Rejected scheduled fetch schedules deferred retry; manual trigger cancels that retry
            scheduler.setRetryDelayMs(120L);
            scraper.acceptNext = false;
            scheduler.runDailyPropertyFetch();
            assertEquals(2, scraper.calls);

            scraper.acceptNext = true;
            scheduler.triggerManualFetch();
            assertEquals(3, scraper.calls);

            Thread.sleep(250L);
            assertEquals(3, scraper.calls, "Pending deferred retry should have been cancelled by manual trigger");
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    void heuristicExtractorAndPromptJsonRepairHandleConditionNegationAndEscapes() {
        HeuristicMetadataExtractor extractor = new HeuristicMetadataExtractor();

        ExtractedPropertyMetadata showerOnly = extractor.extract(
            "Three bedroom semi-detached home featuring a modern walk-in shower room and fitted kitchen."
        );
        assertNotEquals("Walk-in / Modern", showerOnly.interiorCondition(),
            "\"walk-in shower\" must not mark overall property condition as Walk-in / Modern");

        ExtractedPropertyMetadata needsWork = extractor.extract(
            "This property is offered in walk-in condition on paper yet requires modernisation throughout."
        );
        assertEquals("Needs Renovation", needsWork.interiorCondition());

        ExtractedPropertyMetadata negated = extractor.extract(
            "Traditional home with no patio doors, without enclosed garden, no solar panels, and no gas central heating."
        );
        assertFalse(negated.directGardenAccessFromLiving());
        assertFalse(negated.gardenEnclosedForKids());
        assertFalse(negated.extractedHighlights().contains("Solar panels installed"));
        assertNotEquals("Gas", negated.heatingType());

        String firstObj = OllamaPromptTemplates.extractCleanJsonObject(
            "Here is the summary: {\"hasDownstairsWc\":true,\"interiorCondition\":\"Good\"} Note: trailing {\"ignored\":123}"
        );
        JsonNode parsedFirst = objectMapper.readTree(firstObj);
        assertTrue(parsedFirst.path("hasDownstairsWc").asBoolean());
        assertTrue(parsedFirst.path("ignored").isMissingNode());

        String repaired = OllamaPromptTemplates.repairTruncatedJson("{\"note\":\"Price dropped \\u00");
        JsonNode parsedRepaired = objectMapper.readTree(repaired);
        assertEquals("Price dropped ", parsedRepaired.path("note").asString());
    }

    @Test
    void scottishFixedLikeQualifiersAndScoringBypassPenaltiesWorkCorrectly() {
        ScottishOfferAndLbttService lbttService = new ScottishOfferAndLbttService();
        GlasgowSchoolAndAreaService schoolService = new GlasgowSchoolAndAreaService(objectMapper);
        PropertyScoringEngine scoringEngine = new PropertyScoringEngine(objectMapper, null, schoolService, lbttService);
        StationCommuteService stationService = new StationCommuteService(
            new OsmOverpassTransitClient(objectMapper), objectMapper
        );

        SchoolAndAreaProfile topTierArea = new SchoolAndAreaProfile(
            "Prime Area", "East Renfrewshire", "Williamwood High", "St Ninian's", "TOP_TIER", 80, 10, "Band F", 15
        );
        SearchFilterRequest autoFilter = new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of("Detached"), List.of("Train"), 2, 500_000, 0, 45,
            false, false, List.of(), "rightmove", false
        );

        for (String qualifier : List.of("Guide Price", "Offers Around", "Offers in the Region of")) {
            IndexedPropertyEntity entity = new IndexedPropertyEntity();
            entity.setListingId("QUAL-" + qualifier);
            entity.setPriceGbp(300_000);
            entity.setPriceQualifier(qualifier);
            entity.setRawDescription("Modern detached family house.");
            ScottishCostBreakdown breakdown = lbttService.evaluateCostBreakdown(
                entity, topTierArea, BuyerWorkflowState.empty(), autoFilter
            );
            assertEquals(300_000, breakdown.estimatedClosingPriceGbp(),
                qualifier + " should default to 0% uplift when no negative override is set");
            assertEquals(0, breakdown.premiumPctApplied());
        }

        // minBedrooms == 0 must not award +2 bedroom bonus
        StationProfile nonFreeNonCatAStation = new StationProfile(
            "Burnside", "Cathcart", 16, 17, 2, false, 10, "B2", "Stepped access"
        );
        StationProfile freeCatAStation = new StationProfile(
            "Giffnock", "East Kilbride", 17, 18, 2, true, 60, "A", "Step-free lifts"
        );

        IndexedPropertyEntity baseEntity = new IndexedPropertyEntity();
        baseEntity.setListingId("SCORE-1");
        baseEntity.setTitle("2 Bed Detached Villa");
        baseEntity.setAddress("10 Main Rd, Burnside, G73");
        baseEntity.setPropertyType("Detached");
        baseEntity.setPriceGbp(280_000);
        baseEntity.setPriceQualifier("Fixed Price");
        baseEntity.setBedrooms(2);
        baseEntity.setLatitude(55.821);
        baseEntity.setLongitude(-4.212);
        baseEntity.setNearestStationName("Burnside");
        baseEntity.setRawDescription("Detached house with garden and driveway.");

        StationCommuteService.TransitEvaluation transit =
            stationService.evaluateBestPublicTransport(baseEntity, nonFreeNonCatAStation, "Glasgow Central", List.of("Train"));

        ExtractedPropertyMetadata meta = new ExtractedPropertyMetadata(
            false, false, 1, "Rear", false, "None", "Separate", false,
            false, false, "None", false, "South", 1, "Good / Minor Cosmetic", "C", "Gas", List.of()
        );

        RankedPropertyResponse anyBedsScore = scoringEngine.evaluateAndScoreProperty(
            baseEntity, meta, nonFreeNonCatAStation, transit, autoFilter
        );
        assertTrue(anyBedsScore.matchedCriteria().stream().noneMatch(s -> s.contains("Matches or exceeds min bedroom")),
            "minBedrooms=0 should not trigger bedroom surplus bonus");

        // bypassHardFilters = true should penalize violating minBedrooms, free P&R, and Cat A step-free
        SearchFilterRequest bypassedStrictReq = new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of("Detached"), List.of("Train"), 2, 500_000, 4, 45,
            true, true, List.of(), "rightmove", true
        );
        RankedPropertyResponse compliantScore = scoringEngine.evaluateAndScoreProperty(
            baseEntity, meta, freeCatAStation, transit, bypassedStrictReq
        );
        baseEntity.setBedrooms(4);
        RankedPropertyResponse bedsMetScore = scoringEngine.evaluateAndScoreProperty(
            baseEntity, meta, freeCatAStation, transit, bypassedStrictReq
        );
        baseEntity.setBedrooms(2);
        RankedPropertyResponse penalizedScore = scoringEngine.evaluateAndScoreProperty(
            baseEntity, meta, nonFreeNonCatAStation, transit, bypassedStrictReq
        );

        assertTrue(bedsMetScore.overallScore() > compliantScore.overallScore(),
            "Meeting bypassed minBedrooms=4 should outscore 2-bed penalty");
        assertTrue(compliantScore.overallScore() > penalizedScore.overallScore(),
            "Free P&R + Cat A station should outscore bypassed violation penalty");
    }

    @Test
    void webSearchClientPairsSnippetsPerResultContainerAndValidatesContentType() {
        String html = """
            <html><body>
              <div class="result">
                <a class="result__a" href="https://example.com/one">First Result Without Snippet</a>
              </div>
              <div class="result">
                <a class="result__a" href="https://example.com/two">Second Result With Snippet</a>
                <a class="result__snippet">Snippet belonging to second result only</a>
              </div>
            </body></html>
            """;

        List<WebSearchClient.WebResult> results = WebSearchClient.parseResults(html, 5);
        assertEquals(2, results.size());
        assertEquals("", results.get(0).snippet(),
            "First result without snippet must not steal second result's snippet");
        assertEquals("Snippet belonging to second result only", results.get(1).snippet());

        assertTrue(WebSearchClient.isAllowedContentType(null));
        assertTrue(WebSearchClient.isAllowedContentType(""));
        assertTrue(WebSearchClient.isAllowedContentType("text/html; charset=utf-8"));
        assertTrue(WebSearchClient.isAllowedContentType("text/plain"));
        assertTrue(WebSearchClient.isAllowedContentType("application/xhtml+xml"));
        assertFalse(WebSearchClient.isAllowedContentType("application/pdf"));
        assertFalse(WebSearchClient.isAllowedContentType("image/png"));
        assertFalse(WebSearchClient.isAllowedContentType("application/octet-stream"));
    }

    @Test
    void reconcileRescuesUtilityAndGroundFloorWcFalseNegativesWithoutOverfiringUpstairsOrNegatedWc() {
        HeuristicMetadataExtractor extractor = new HeuristicMetadataExtractor();
        ExtractedPropertyMetadata llmFalseWc = new ExtractedPropertyMetadata(
            false, true, 2, "Front", false, "Partial via Kitchen/Diner", "Open plan", false,
            true, false, "None", false, "Unknown", 0, "Walk-in / Modern", "Unknown", "Unknown", List.of()
        );

        ExtractedPropertyMetadata utilityWc = extractor.reconcileLlmMetadata(
            llmFalseWc,
            "A modern dining kitchen with French Doors. Off the kitchen is a handy utility room and spacious WC.",
            ""
        );
        assertTrue(utilityWc.hasDownstairsWc(), "'utility room and spacious WC' should rescue hasDownstairsWc=true");

        ExtractedPropertyMetadata completesGround = extractor.reconcileLlmMetadata(
            llmFalseWc,
            "Separate utility room for laundry appliances. A convenient WC completes the ground floor.",
            ""
        );
        assertTrue(completesGround.hasDownstairsWc(), "'convenient WC completes the ground floor' should rescue hasDownstairsWc=true");

        ExtractedPropertyMetadata upstairsOnly = extractor.reconcileLlmMetadata(
            llmFalseWc,
            "Upstairs three bedrooms and a family bathroom with WC upstairs and wash hand basin.",
            ""
        );
        assertFalse(upstairsOnly.hasDownstairsWc(), "Upstairs bathroom WC must keep hasDownstairsWc=false");

        ExtractedPropertyMetadata negatedWc = extractor.reconcileLlmMetadata(
            llmFalseWc,
            "Detached villa with utility room. No downstairs WC or ground floor cloakroom.",
            ""
        );
        assertFalse(negatedWc.hasDownstairsWc(), "Negated downstairs WC must keep hasDownstairsWc=false");
    }

    @Test
    void rightmoveResolveCorridorsUsesVerifiedCouncilCodesAndCleanSecondaryRadii() {
        StationCommuteService stationService = new StationCommuteService(
            new OsmOverpassTransitClient(objectMapper), objectMapper
        );
        RightmovePortalClient client = new RightmovePortalClient(null, stationService, objectMapper, "TestAgent");

        List<RightmovePortalClient.RightmoveCorridor> corridors = client.resolveCorridors("Glasgow Central", 15.0);
        RightmovePortalClient.RightmoveCorridor central = corridors.stream()
            .filter(c -> "REGION^550".equals(c.code()))
            .findFirst()
            .orElseThrow();
        assertEquals(15.0, central.queryRadiusMiles(), 0.001);

        for (String councilCode : List.of("REGION^61265", "REGION^61263", "REGION^61463", "REGION^61259")) {
            RightmovePortalClient.RightmoveCorridor council = corridors.stream()
                .filter(c -> councilCode.equals(c.code()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing corridor " + councilCode));
            assertEquals(0.0, council.queryRadiusMiles(), 0.001,
                councilCode + " boundary corridor should use queryRadiusMiles=0.0");
        }
        assertTrue(corridors.stream().noneMatch(c -> "REGION^61412".equals(c.code()) || "REGION^61413".equals(c.code())));
    }

    @Test
    void bungalowSatisfiesDownstairsWcMustHaveWithoutSeparateCloakroomFlag() {
        ScottishOfferAndLbttService lbttService = new ScottishOfferAndLbttService();
        GlasgowSchoolAndAreaService schoolService = new GlasgowSchoolAndAreaService(objectMapper);
        PropertyScoringEngine scoringEngine = new PropertyScoringEngine(objectMapper, null, schoolService, lbttService);
        StationCommuteService stationService = new StationCommuteService(
            new OsmOverpassTransitClient(objectMapper), objectMapper
        );
        StationProfile station = stationService.resolveStation("Giffnock");

        IndexedPropertyEntity bungalow = new IndexedPropertyEntity();
        bungalow.setListingId("BUNG-1");
        bungalow.setTitle("3 Bed Detached Bungalow");
        bungalow.setAddress("12 Main Rd, Giffnock, G46");
        bungalow.setPropertyType("Bungalow");
        bungalow.setPriceGbp(320_000);
        bungalow.setPriceQualifier("Offers Over");
        bungalow.setBedrooms(3);
        bungalow.setLatitude(55.8035);
        bungalow.setLongitude(-4.2940);
        bungalow.setNearestStationName("Giffnock");
        bungalow.setRawDescription("Charming single-storey bungalow with shower room and private garden.");

        ExtractedPropertyMetadata metaNoSeparateWc = new ExtractedPropertyMetadata(
            false, false, 1, "Rear", true, "Direct", "Open-plan", false,
            false, false, "Detached", true, "South", 1, "Walk-in / Modern", "C", "Gas", List.of()
        );
        SearchFilterRequest wcReq = new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of("Detached", "Bungalow"), List.of("Train"), 2, 500_000, 1, 45,
            false, false, List.of(new SearchFilterRequest.CriterionWeight("Downstairs WC present on ground floor", "MUST_HAVE")),
            "all", false
        );
        StationCommuteService.TransitEvaluation transit =
            stationService.evaluateBestPublicTransport(bungalow, station, "Glasgow Central", List.of("Train"));

        RankedPropertyResponse bungalowScore = scoringEngine.evaluateAndScoreProperty(
            bungalow, metaNoSeparateWc, station, transit, wcReq
        );
        assertTrue(bungalowScore.matchedCriteria().stream().anyMatch(s -> s.contains("main bathroom/WC is on the ground floor")),
            "Bungalow should satisfy Downstairs WC rule cleanly: " + bungalowScore.matchedCriteria());
        assertTrue(bungalowScore.compromisedCriteria().stream().noneMatch(s -> s.contains("[MUST_HAVE Missing]")),
            "Bungalow must not be penalized with [MUST_HAVE Missing] for downstairs WC");

        bungalow.setPropertyType("Detached");
        RankedPropertyResponse twoStoreyScore = scoringEngine.evaluateAndScoreProperty(
            bungalow, metaNoSeparateWc, station, transit, wcReq
        );
        assertTrue(twoStoreyScore.compromisedCriteria().stream().anyMatch(s -> s.contains("[MUST_HAVE Missing]")),
            "Two-storey Detached without downstairs WC should still report [MUST_HAVE Missing]");
    }
}
