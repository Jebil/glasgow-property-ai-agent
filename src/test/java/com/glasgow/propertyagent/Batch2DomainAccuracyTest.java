package com.glasgow.propertyagent;

import com.glasgow.propertyagent.controller.PropertyAgentController;
import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.model.BuyerWorkflowState;
import com.glasgow.propertyagent.model.ExtractedPropertyMetadata;
import com.glasgow.propertyagent.model.RankedPropertyResponse;
import com.glasgow.propertyagent.model.SchoolAndAreaProfile;
import com.glasgow.propertyagent.model.ScottishCostBreakdown;
import com.glasgow.propertyagent.model.SearchFilterRequest;
import com.glasgow.propertyagent.model.StationProfile;
import com.glasgow.propertyagent.service.ai.OllamaAgentService;
import com.glasgow.propertyagent.service.app.BuyerWorkflowService;
import com.glasgow.propertyagent.service.app.GlasgowSchoolAndAreaService;
import com.glasgow.propertyagent.service.app.HomeReportAnalyzerService;
import com.glasgow.propertyagent.service.app.OsmOverpassTransitClient;
import com.glasgow.propertyagent.service.app.PropertyMetadataCache;
import com.glasgow.propertyagent.service.app.PropertyScoringEngine;
import com.glasgow.propertyagent.service.app.ScottishOfferAndLbttService;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class Batch2DomainAccuracyTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final StationCommuteService stationService =
        new StationCommuteService(new OsmOverpassTransitClient(objectMapper), objectMapper);
    private final GlasgowSchoolAndAreaService schoolService =
        new GlasgowSchoolAndAreaService(objectMapper);
    private final ScottishOfferAndLbttService lbttService =
        new ScottishOfferAndLbttService();
    private final PropertyScoringEngine scoringEngine =
        new PropertyScoringEngine(objectMapper, null, schoolService, lbttService);

    private static ExtractedPropertyMetadata blankMeta() {
        return new ExtractedPropertyMetadata(
            false, false, 1, "Front", false, "None", "Galley", false,
            false, false, "None", false, "North", 0, "Needs Renovation", "D", "Gas", List.of()
        );
    }

    private static ExtractedPropertyMetadata richWalkInMeta() {
        return new ExtractedPropertyMetadata(
            true, true, 3, "Rear", true, "Direct", "Open-plan Kitchen/Diner", true,
            true, true, "Integral", true, "South", 2, "Walk-in / Modern", "B", "Gas",
            List.of("Quiet cul-de-sac setting")
        );
    }

    private static IndexedPropertyEntity baseDetached(String id, String address, double lat, double lon, String stationName) {
        IndexedPropertyEntity e = new IndexedPropertyEntity();
        e.setListingId(id);
        e.setTitle("4 Bed Detached — " + address);
        e.setAddress(address);
        e.setPropertyType("Detached");
        e.setPriceGbp(350_000);
        e.setPriceQualifier("Offers Over");
        e.setBedrooms(4);
        e.setLatitude(lat);
        e.setLongitude(lon);
        e.setNearestStationName(stationName);
        e.setDistanceToStationMiles(0.4);
        e.setRawDescription("Spacious detached villa in a quiet cul-de-sac with driveway and gardens.");
        return e;
    }

    @Test
    void b2_01_verifiedHomeReportAtOrBelowAskingHasNoCliff() {
        IndexedPropertyEntity e = baseDetached("B2-HR-1", "10 Main St, Uddingston, G71", 55.8228, -4.0792, "Uddingston");
        SchoolAndAreaProfile solidArea = new SchoolAndAreaProfile("Solid Area", "South Lanarkshire", "Local", "Local", "SOLID", 50, 6, "Band D", 8);
        SchoolAndAreaProfile topTierArea = new SchoolAndAreaProfile("Top Tier Area", "East Renfrewshire", "Williamwood High", "St Ninian's", "TOP_TIER", 78, 10, "Band F", 15);
        SearchFilterRequest autoReq = new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of("Detached"), List.of("Train"), 2, 500_000, 3, 45,
            false, false, List.of(), "rightmove", false,
            null, 45, null, null, 15, false, false, 0, "ALL"
        );

        ScottishCostBreakdown solidAtAsking = lbttService.evaluateCostBreakdown(
            e, solidArea, new BuyerWorkflowState(false, false, "NONE", "", 350_000, null, null, null, null, null, null, List.of(), null), autoReq
        );
        ScottishCostBreakdown solidJustAbove = lbttService.evaluateCostBreakdown(
            e, solidArea, new BuyerWorkflowState(false, false, "NONE", "", 350_001, null, null, null, null, null, null, List.of(), null), autoReq
        );
        ScottishCostBreakdown solidBelow = lbttService.evaluateCostBreakdown(
            e, solidArea, new BuyerWorkflowState(false, false, "NONE", "", 340_000, null, null, null, null, null, null, List.of(), null), autoReq
        );

        assertEquals(350_000, solidAtAsking.estimatedClosingPriceGbp());
        assertTrue(Math.abs(solidAtAsking.estimatedClosingPriceGbp() - solidJustAbove.estimatedClosingPriceGbp()) <= 10);
        assertEquals(340_000, solidBelow.estimatedClosingPriceGbp());
        assertEquals(0, solidBelow.cashOverHomeReportGbp());

        ScottishCostBreakdown topAtAsking = lbttService.evaluateCostBreakdown(
            e, topTierArea, new BuyerWorkflowState(false, false, "NONE", "", 350_000, null, null, null, null, null, null, List.of(), null), autoReq
        );
        ScottishCostBreakdown topJustAbove = lbttService.evaluateCostBreakdown(
            e, topTierArea, new BuyerWorkflowState(false, false, "NONE", "", 350_001, null, null, null, null, null, null, List.of(), null), autoReq
        );
        assertEquals(357_000, topAtAsking.estimatedClosingPriceGbp());
        assertTrue(Math.abs(topAtAsking.estimatedClosingPriceGbp() - topJustAbove.estimatedClosingPriceGbp()) <= 10);
    }

    @Test
    void b2_02_fixedPriceIgnoresPositiveOverrideAndRegexesIgnoreGardenArea() {
        IndexedPropertyEntity fixedProp = baseDetached("B2-FP-1", "12 Fixed St, Giffnock, G46 6BZ", 55.8035, -4.2940, "Giffnock");
        fixedProp.setPriceQualifier("Fixed Price");
        SchoolAndAreaProfile area = schoolService.resolveProfile(fixedProp);

        SearchFilterRequest positiveOverrideReq = new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of("Detached"), List.of("Train"), 2, 500_000, 3, 45,
            false, false, List.of(), "rightmove", false,
            null, 45, null, 10, 15, false, false, 0, "ALL"
        );
        ScottishCostBreakdown fixedRes = lbttService.evaluateCostBreakdown(fixedProp, area, BuyerWorkflowState.empty(), positiveOverrideReq);
        assertEquals(0, fixedRes.premiumPctApplied());
        assertEquals(350_000, fixedRes.estimatedClosingPriceGbp());

        assertEquals(380_000, lbttService.extractExplicitHrFromDescription("Home Report 2025 valuation of £380k available on request.", 350_000));
        assertEquals(365_000, lbttService.extractExplicitHrFromDescription("Priced £15,000 below the Home Report valuation!", 350_000));

        String gardenFirstDesc = "Set within a generous south facing rear garden plot of 450 sq m. "
            + "Internally the property offers an internal floor area approx. 118 sq m across two levels.";
        Double floorSqm = lbttService.extractFloorAreaSqmFromDescription(gardenFirstDesc);
        assertNotNull(floorSqm);
        assertEquals(118.0, floorSqm, 0.2);

        assertNull(lbttService.extractFloorAreaSqmFromDescription("Spacious landscaped garden plot extending to 450 sq m."));
    }

    @Test
    void b2_04_negatedBuiltInCriteriaInvertProperly() {
        StationProfile station = stationService.resolveStation("Uddingston");
        IndexedPropertyEntity propWithFeatures = baseDetached("B2-NEG-1", "5 Oak Grove, Bothwell, G71", 55.8058, -4.0686, "Uddingston");
        propWithFeatures.setRawDescription("Executive villa in a quiet cul-de-sac with double driveway, master en-suite, and no onward chain.");
        IndexedPropertyEntity propWithoutFeatures = baseDetached("B2-NEG-2", "8 High Street, Uddingston, G71", 55.8228, -4.0792, "Uddingston");
        propWithoutFeatures.setRawDescription("Traditional detached villa on main road requiring full upgrading.");

        ExtractedPropertyMetadata hasMeta = richWalkInMeta();
        ExtractedPropertyMetadata noneMeta = blankMeta();
        StationCommuteService.TransitEvaluation transit = stationService.evaluateBestPublicTransport(
            propWithFeatures, station, "Glasgow Central", List.of("Train")
        );

        SearchFilterRequest avoidReq = new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of("Detached"), List.of("Train"), 2, 500_000, 3, 45,
            false, false,
            List.of(
                new SearchFilterRequest.CriterionWeight("Avoid cul-de-sac", "MUST_HAVE"),
                new SearchFilterRequest.CriterionWeight("No driveway", "HIGH"),
                new SearchFilterRequest.CriterionWeight("No en-suite", "MEDIUM"),
                new SearchFilterRequest.CriterionWeight("No onward chain", "HIGH"),
                new SearchFilterRequest.CriterionWeight("No major DIY", "MEDIUM")
            ),
            "rightmove", false
        );

        RankedPropertyResponse presentEval = scoringEngine.evaluateAndScoreProperty(propWithFeatures, hasMeta, station, transit, avoidReq);
        assertTrue(presentEval.compromisedCriteria().stream().anyMatch(s -> s.contains("Excluded feature present") && s.contains("cul-de-sac")));
        assertTrue(presentEval.compromisedCriteria().stream().anyMatch(s -> s.contains("Excluded feature present") && s.contains("parking")));
        assertTrue(presentEval.compromisedCriteria().stream().anyMatch(s -> s.contains("Excluded feature present") && s.contains("en-suite")));
        assertTrue(presentEval.matchedCriteria().stream().anyMatch(s -> s.contains("Chain-free")));
        assertTrue(presentEval.matchedCriteria().stream().anyMatch(s -> s.contains("Walk-in modern")));

        RankedPropertyResponse absentEval = scoringEngine.evaluateAndScoreProperty(propWithoutFeatures, noneMeta, station, transit, avoidReq);
        assertTrue(absentEval.matchedCriteria().stream().anyMatch(s -> s.contains("Confirmed free of excluded feature") && s.contains("cul-de-sac")));
        assertTrue(absentEval.matchedCriteria().stream().anyMatch(s -> s.contains("Confirmed free of excluded feature") && s.contains("en-suite")));
    }

    @Test
    void b2_05_everyNMinsHeadwayMath() {
        IndexedPropertyEntity prop = baseDetached("B2-FREQ", "10 Main St, Giffnock, G46", 55.8035, -4.2940, "Giffnock");
        StationProfile station4Tph = stationService.resolveStation("Rutherglen");
        StationProfile station2Tph = stationService.resolveStation("Burnside");
        ExtractedPropertyMetadata meta = richWalkInMeta();

        SearchFilterRequest headwayReq = new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of("Detached"), List.of("Train"), 2, 500_000, 3, 45,
            false, false,
            List.of(new SearchFilterRequest.CriterionWeight("Train every 15 mins", "MUST_HAVE")),
            "rightmove", false
        );

        StationCommuteService.TransitEvaluation t4 = new StationCommuteService.TransitEvaluation(
            "Glasgow Central", 3.0, "Train", "Rutherglen", 8, 12, 8, "Every 8m (8/hr)", "8/hr", "", List.of(), station4Tph, 0.3
        );
        StationCommuteService.TransitEvaluation t2 = new StationCommuteService.TransitEvaluation(
            "Glasgow Central", 4.5, "Train", "Burnside", 18, 23, 2, "Every 30m (2/hr)", "2/hr", "", List.of(), station2Tph, 0.3
        );

        RankedPropertyResponse pass4 = scoringEngine.evaluateAndScoreProperty(prop, meta, station4Tph, t4, headwayReq);
        RankedPropertyResponse fail2 = scoringEngine.evaluateAndScoreProperty(prop, meta, station2Tph, t2, headwayReq);

        assertTrue(pass4.matchedCriteria().stream().anyMatch(s -> s.contains("8/hr")));
        assertTrue(fail2.compromisedCriteria().stream().anyMatch(s -> s.contains("needs >= 4/hr")));
    }

    @Test
    void b2_06_walkInConditionPriorityCaseProportionalScoringAndFlatVerdict() {
        StationProfile giffSt = stationService.resolveStation("Giffnock");
        IndexedPropertyEntity prop = baseDetached("B2-B206", "18 Braidholm Rd, Giffnock, G46 6BZ", 55.8035, -4.2940, "Giffnock");
        prop.setRawDescription("Stunning villa in a cul de sac with utility room, home office, downstairs WC, double driveway.");
        ExtractedPropertyMetadata meta = richWalkInMeta();
        StationCommuteService.TransitEvaluation transit = stationService.evaluateBestPublicTransport(prop, giffSt, "Glasgow Central", List.of("Train"));

        // 1. "Needs Renovation" and null condition must be NO_MATCH (Missing), not Partial
        ExtractedPropertyMetadata renoMeta = blankMeta();
        SearchFilterRequest walkInReq = new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of("Detached"), List.of("Train"), 2, 500_000, 3, 45,
            false, false, List.of(new SearchFilterRequest.CriterionWeight("Walk-in condition", "MUST_HAVE")),
            "rightmove", false
        );
        RankedPropertyResponse renoRes = scoringEngine.evaluateAndScoreProperty(prop, renoMeta, giffSt, transit, walkInReq);
        assertTrue(renoRes.compromisedCriteria().stream().anyMatch(s -> s.contains("[MUST_HAVE Missing]") && s.contains("Needs Renovation")));

        ExtractedPropertyMetadata nullCondMeta = new ExtractedPropertyMetadata(
            false, false, 1, "Front", false, "None", "Galley", false,
            false, false, "None", false, "North", 0, null, "D", "Gas", List.of()
        );
        RankedPropertyResponse nullRes = scoringEngine.evaluateAndScoreProperty(prop, nullCondMeta, giffSt, transit, walkInReq);
        assertTrue(nullRes.compromisedCriteria().stream().anyMatch(s -> s.contains("[MUST_HAVE Missing]")));

        // 2. Lowercase priority normalization ("must_have" == "MUST_HAVE")
        SearchFilterRequest lowerReq = new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of("Detached"), List.of("Train"), 2, 500_000, 3, 45,
            false, false, List.of(new SearchFilterRequest.CriterionWeight("Walk-in condition", "must_have")),
            "rightmove", false
        );
        SearchFilterRequest upperReq = new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of("Detached"), List.of("Train"), 2, 500_000, 3, 45,
            false, false, List.of(new SearchFilterRequest.CriterionWeight("Walk-in condition", "MUST_HAVE")),
            "rightmove", false
        );
        assertEquals(
            scoringEngine.evaluateAndScoreProperty(prop, meta, giffSt, transit, upperReq).layoutScore(),
            scoringEngine.evaluateAndScoreProperty(prop, meta, giffSt, transit, lowerReq).layoutScore()
        );

        // 3. Proportional scoring: 8/8 > 7/8 > 6/8 without clipping at 60!
        List<SearchFilterRequest.CriterionWeight> eightRules = List.of(
            new SearchFilterRequest.CriterionWeight("Downstairs WC", "MUST_HAVE"),
            new SearchFilterRequest.CriterionWeight("En-suite", "MUST_HAVE"),
            new SearchFilterRequest.CriterionWeight("Utility room", "MUST_HAVE"),
            new SearchFilterRequest.CriterionWeight("Home office", "MUST_HAVE"),
            new SearchFilterRequest.CriterionWeight("South facing garden", "MUST_HAVE"),
            new SearchFilterRequest.CriterionWeight("Walk-in condition", "MUST_HAVE"),
            new SearchFilterRequest.CriterionWeight("cul de sac", "MUST_HAVE"),
            new SearchFilterRequest.CriterionWeight("2+ cars driveway", "MUST_HAVE")
        );
        RankedPropertyResponse match8 = scoringEngine.evaluateAndScoreProperty(prop, meta, giffSt, transit,
            new SearchFilterRequest("Glasgow Central", 15.0, List.of("Detached"), List.of("Train"), 2, 500_000, 3, 45, false, false, eightRules, "rightmove", false));
        ExtractedPropertyMetadata meta7 = new ExtractedPropertyMetadata(
            true, true, 3, "Rear", true, "Direct", "Open-plan", true,
            false, true, "Integral", true, "South", 2, "Walk-in / Modern", "B", "Gas", List.of("Quiet cul-de-sac")
        );
        ExtractedPropertyMetadata meta6 = new ExtractedPropertyMetadata(
            true, false, 2, "Rear", true, "Direct", "Open-plan", true,
            false, true, "Integral", true, "South", 2, "Walk-in / Modern", "B", "Gas", List.of("Quiet cul-de-sac")
        );
        RankedPropertyResponse match7 = scoringEngine.evaluateAndScoreProperty(prop, meta7, giffSt, transit,
            new SearchFilterRequest("Glasgow Central", 15.0, List.of("Detached"), List.of("Train"), 2, 500_000, 3, 45, false, false, eightRules, "rightmove", false));
        RankedPropertyResponse match6 = scoringEngine.evaluateAndScoreProperty(prop, meta6, giffSt, transit,
            new SearchFilterRequest("Glasgow Central", 15.0, List.of("Detached"), List.of("Train"), 2, 500_000, 3, 45, false, false, eightRules, "rightmove", false));

        assertTrue(match8.layoutScore() > match7.layoutScore(), "8/8 (" + match8.layoutScore() + ") must beat 7/8 (" + match7.layoutScore() + ")");
        assertTrue(match7.layoutScore() > match6.layoutScore(), "7/8 (" + match7.layoutScore() + ") must beat 6/8 (" + match6.layoutScore() + ")");

        // 4. Overflow numeric rule text does not throw NumberFormatException
        SearchFilterRequest overflowReq = new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of("Detached"), List.of("Train"), 2, 500_000, 3, 45,
            false, false, List.of(new SearchFilterRequest.CriterionWeight("Commute ref 20260401999999", "MEDIUM")),
            "rightmove", false
        );
        assertDoesNotThrow(() -> scoringEngine.evaluateAndScoreProperty(prop, meta, giffSt, transit, overflowReq));

        // 5. Flat verdict omits rear hallway garden claim, and newly synced school names evaluate structurally
        IndexedPropertyEntity flat = new IndexedPropertyEntity();
        flat.setListingId("B2-FLAT");
        flat.setTitle("2 Bed Flat");
        flat.setAddress("Flat 2/1, Govanhill, G42 8NN");
        flat.setPropertyType("Flat");
        flat.setPriceGbp(175_000);
        flat.setBedrooms(2);
        flat.setLatitude(55.8380);
        flat.setLongitude(-4.2540);
        flat.setNearestStationName("Crosshill");
        flat.setRawDescription("Top floor tenement flat with gas central heating.");
        SearchFilterRequest schoolReq = new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of("Flat"), List.of("Train"), 2, 500_000, 2, 45,
            false, false, List.of(new SearchFilterRequest.CriterionWeight("Holyrood Secondary catchment", "MUST_HAVE")),
            "rightmove", false
        );
        RankedPropertyResponse flatRes = scoringEngine.evaluateAndScoreProperty(flat, blankMeta(), stationService.resolveStation("Crosshill"), transit, schoolReq);
        assertFalse(flatRes.aiFamilyVerdict().contains("Garden access is via the kitchen/diner or rear hallway"));
        assertTrue(flatRes.matchedCriteria().stream().anyMatch(s -> s.contains("Holyrood Secondary")));
    }

    @Test
    void b2_08_schoolCatchmentsAndWordBoundaries() {
        SchoolAndAreaProfile scotstounhill = schoolService.resolveProfile("587 Anniesland Road, Scotstounhill, G13 1QG", "3 Bed Semi", 55.8861, -4.3653);
        assertTrue(scotstounhill.nonDenomSecondary().contains("Knightswood"), "G13 Scotstounhill must not map to Jordanhill School: " + scotstounhill.nonDenomSecondary());
        assertEquals("SOLID", scotstounhill.attainmentTier());

        SchoolAndAreaProfile garscadden = schoolService.resolveProfile("10 Kirkton Avenue, Garscadden, G14 0EY", "3 Bed Flat", 55.8825, -4.3506);
        assertTrue(garscadden.nonDenomSecondary().contains("Knightswood"), "G14 Garscadden must map to Knightswood: " + garscadden.nonDenomSecondary());

        SchoolAndAreaProfile jordanhill = schoolService.resolveProfile("15 Ashwood Gardens, G13 1QL", "4 Bed Semi", 55.8825, -4.3378);
        assertTrue(jordanhill.nonDenomSecondary().contains("Jordanhill School"), "Ashwood Gardens next to Jordanhill must resolve to Jordanhill: " + jordanhill.nonDenomSecondary());

        SchoolAndAreaProfile merrylee = schoolService.resolveProfile("22 Merrylee Road, Glasgow", "4 Bed Semi", 55.8130, -4.2830);
        assertEquals("Glasgow City", merrylee.councilArea());

        SchoolAndAreaProfile govanhill = schoolService.resolveProfile("100 Allison Street, Govanhill, G42 8NN", "2 Bed Tenement", 55.8380, -4.2540);
        assertEquals(3, govanhill.simdDecile());
        assertTrue(govanhill.neighbourhoodName().contains("Govanhill"));

        SchoolAndAreaProfile thorntonhall = schoolService.resolveProfile("Peel Road, Thorntonhall, G74 5AB", "5 Bed Detached", 55.7682, -4.2412);
        assertFalse(thorntonhall.nonDenomSecondary().contains("Williamwood"));

        SchoolAndAreaProfile dennistoun = schoolService.resolveProfile("25 Broompark Drive, Dennistoun, G31 2DX", "2 Bed Flat", 55.8620, -4.2155);
        assertEquals("Glasgow City", dennistoun.councilArea());
        assertFalse(dennistoun.neighbourhoodName().contains("Newton Mearns"));

        SchoolAndAreaProfile newtonSt = schoolService.resolveProfile("10 Newton Street, Charing Cross, G3 8BS", "2 Bed Flat", 55.8575, -4.2702);
        assertFalse(newtonSt.neighbourhoodName().contains("Cambuslang"));

        SchoolAndAreaProfile ballochG83 = schoolService.resolveProfile("5 Balloch Road, Balloch, G83 8SS", "3 Bed Semi", 56.0022, -4.5839);
        assertFalse(ballochG83.neighbourhoodName().contains("Cumbernauld"));

        SchoolAndAreaProfile flatG1 = schoolService.resolveProfile("Flat G1, 200 Byres Road, G12 8SN", "2 Bed Flat", 55.8753, -4.2914);
        assertTrue(flatG1.nonDenomSecondary().contains("Hyndland"), "Flat G1 in G12 must extract G12, not G1: " + flatG1);

        SchoolAndAreaProfile nospaceSector = schoolService.resolveProfile("10 Station Road, Bearsden, G614AB", "4 Bed", 55.9189, -4.3335);
        assertTrue(nospaceSector.nonDenomSecondary().contains("Boclair Academy"));

        SchoolAndAreaProfile thornliebankNoPostcode = schoolService.resolveProfile("10 Main Street, Thornliebank", "3 Bed Semi", 0.0, 0.0);
        assertTrue(thornliebankNoPostcode.nonDenomSecondary().contains("Woodfarm High"));

        assertNotNull(schoolService.getDatasetMetadata());
        assertFalse(schoolService.getDatasetMetadata().lastVerified().isBlank());
        assertFalse(schoolService.getDatasetMetadata().sources().isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void b2_09_and_b2_10_paidParkingDistanceCapTieringAndWestertonFix() {
        for (String outerStation : List.of("Langbank", "Carmyle", "Milliken Park")) {
            Map<String, Object> details = stationService.lookupStationDetails(outerStation);
            assertNotNull(details);
            List<?> paid = (List<?>) details.get("nearbyPaidCarParks");
            assertNotNull(paid);
            assertTrue(paid.isEmpty(), outerStation + " should not list paid car parks >2.0 mi away, got: " + paid);
            assertEquals(StationCommuteService.NO_MAPPED_PAID_PARKING_FALLBACK, details.get("nearestPaidParking"));
        }

        double[] westertonSt = stationService.resolveStationCoordinates("Westerton");
        StationCommuteService.PublicPaidCarPark westertonCp = stationService.getPublicPaidCarParks().stream()
            .filter(cp -> cp.name().equals("Westerton Station Car Park"))
            .findFirst()
            .orElseThrow();
        double westertonDist = StationCommuteService.haversineMiles(westertonSt[0], westertonSt[1], westertonCp.lat(), westertonCp.lon());
        assertTrue(westertonDist < 0.1, "Westerton Station Car Park must sit at Westerton Station (<0.1 mi), was " + westertonDist);

        for (String stName : List.of("Bridgeton", "Partick")) {
            Map<String, Object> details = stationService.lookupStationDetails(stName);
            List<Map<String, Object>> paid = (List<Map<String, Object>>) details.get("nearbyPaidCarParks");
            assertNotNull(paid);
            assertFalse(paid.isEmpty());
            assertNotEquals("RETAIL_ANPR_PREBOOK", paid.get(0).get("parkingType"),
                stName + " primary paid car park must not be a retail ANPR lot: " + paid.get(0));
            assertTrue(paid.stream().filter(m -> "RETAIL_ANPR_PREBOOK".equals(m.get("parkingType")))
                .allMatch(m -> Boolean.TRUE.equals(m.get("anprPrebookRequired"))));
        }

        StationCommuteService.PublicPaidCarPark unknownSpaces = stationService.getPublicPaidCarParks().stream()
            .filter(cp -> cp.name().equals("Morrisons Crossmyloof Car Park"))
            .findFirst()
            .orElseThrow();
        assertNull(unknownSpaces.spaces(), "Unknown bay count must be nullable null rather than 0");

        Map<String, Object> hillhead = stationService.lookupStationDetails("Hillhead Subway");
        assertNotNull(hillhead);
        assertTrue(((Map<?, ?>) hillhead.get("nearestSubwayParkAndRide")).containsKey("stationName"));

        assertNotNull(stationService.getDatasetMetadata());
        assertFalse(stationService.getDatasetMetadata().lastVerified().isBlank());
    }

    @Test
    void b2_11_branchLevelSameRailCorridor() {
        assertFalse(stationService.sameRailCorridor("east kilbride", "stewarton"));
        assertFalse(stationService.sameRailCorridor("gourock", "irvine"));
        assertFalse(stationService.sameRailCorridor("anniesland", "croy"));
        assertFalse(stationService.sameRailCorridor("carmyle", "shotts"));
        assertFalse(stationService.sameRailCorridor("neilston", "burnside"));

        StationProfile ek = stationService.resolveStation("East Kilbride");
        StationCommuteService.ModeOption ekToStewarton = stationService.evaluateSingleStationTrainOption(
            ek, 0.3, "Stewarton", "stewarton", stationService.resolveStationCoordinates("Stewarton")
        );
        assertTrue(ekToStewarton.routeSummary().contains("incl. change"),
            "Cross-branch East Kilbride -> Stewarton must route via interchange, got: " + ekToStewarton.routeSummary());

        assertTrue(stationService.sameRailCorridor("giffnock", "crossmyloof"));
        assertTrue(stationService.sameRailCorridor("lenzie", "bishopbriggs"));
        assertTrue(stationService.sameRailCorridor("maryhill", "anniesland"));
        assertTrue(stationService.sameRailCorridor("partick", "milngavie"));
    }

    @Test
    void b2_12_and_b2_13_geoLookupsNullIslandAndLiveBusDossier() {
        Optional<double[]> g72 = stationService.resolveCenterCoordinatesOptional("G72 7EA");
        assertTrue(g72.isPresent());
        assertTrue(g72.get()[1] > -4.20, "G72 should resolve east toward Cambuslang, not Glasgow Central");

        Optional<double[]> kilmarnock = stationService.resolveCenterCoordinatesOptional("Kilmarnock");
        assertTrue(kilmarnock.isPresent());
        assertTrue(kilmarnock.get()[0] < 55.65);

        assertTrue(stationService.resolveCenterCoordinatesOptional("Unknown Atlantis XYZ").isEmpty());

        for (String q : List.of("Glasgow Central", "Glasgow Queen Street", "Glasgow")) {
            Map<String, Object> d = stationService.lookupStationDetails(q);
            assertNotNull(d);
            assertEquals("SCOTRAIL_TERMINUS", d.get("kind"));
            assertFalse(String.valueOf(d.get("stationName")).contains("Port Glasgow"));
            assertFalse(((List<?>) d.get("nearbyPaidCarParks")).isEmpty());
        }

        assertNotEquals("Newton", stationService.resolveStation("10 Ayr Road, Newton Mearns").stationName());

        IndexedPropertyEntity nullIslandProp = baseDetached("B2-ZERO", "Unknown Rd, Uddingston", 0.0, 0.0, "Uddingston");
        StationCommuteService.TransitEvaluation zeroEval = stationService.evaluateBestPublicTransport(
            nullIslandProp, stationService.resolveStation("Uddingston"), "Glasgow Central", List.of("Train", "Subway", "Bus")
        );
        assertTrue(zeroEval.distanceFromTargetMiles() < 20.0);

        // Live OSM bus data must feed evaluateBusOption inside buildGroundedCommuteDossier (even with stale DB bus columns)
        OsmOverpassTransitClient stubOsm = new OsmOverpassTransitClient(objectMapper) {
            @Override
            public NearbyBusTransitInfo lookupNearbyBusStops(double lat, double lon, double distFromCentral, String fallbackCorridor) {
                return new NearbyBusTransitInfo(true, "Custom Test Stop", 0.11, 2, 5, List.of("X99"), "First Test", 12);
            }
        };
        StationCommuteService customSvc = new StationCommuteService(stubOsm, objectMapper);
        IndexedPropertyEntity staleBusEntity = baseDetached("B2-BUS", "10 Main St, Uddingston, G71", 55.8228, -4.0792, "Uddingston");
        staleBusEntity.setNearestBusStopName("Stale DB Stop");
        staleBusEntity.setWalkToBusStopMins(18);
        staleBusEntity.setBusFrequencyPeakPerHour(2);
        String dossier = customSvc.buildGroundedCommuteDossier(staleBusEntity, "Glasgow Central", List.of("Train", "Bus"));
        assertTrue(dossier.contains("Custom Test Stop"));
        assertTrue(dossier.contains("12/hr"));
    }

    @Test
    void b2_03_and_b2_07_controllerFilterAndSqlGuards() throws Exception {
        String controllerSrc = Files.readString(
            Path.of("src/main/java/com/glasgow/propertyagent/controller/PropertyAgentController.java"),
            StandardCharsets.UTF_8
        );
        assertFalse(controllerSrc.contains("LEFT(raw_description, 1500)"),
            "SQL projection must return full raw_description for HR & floor area extraction");

        OllamaAgentService ollamaAgent = new OllamaAgentService(objectMapper, null, "http://127.0.0.1:1", "gemma4:E2B", "gemma4:E2B");
        PropertyAgentController controller = new PropertyAgentController(
            null, stationService, ollamaAgent, null, null, new PropertyMetadataCache(),
            new BuyerWorkflowService(), new HomeReportAnalyzerService(objectMapper, null, "gemma4:E2B"),
            schoolService, objectMapper, null
        );

        IndexedPropertyEntity semi = baseDetached("B2-FLT-1", "10 Bothwell Rd, Uddingston, G71", 55.8228, -4.0792, "Uddingston");
        semi.setPropertyType("Semi-Detached");
        semi.setPriceGbp(320_000);

        // bypassHardFilters = true must keep Semi-Detached even when propertyTypes=["Detached"]
        SearchFilterRequest bypassReq = new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of("Detached"), List.of("Train"), 0, 500_000, 3, 45,
            false, false, List.of(), "rightmove", true
        );
        List<RankedPropertyResponse> bypassRes = controller.filterAndRankCandidates(
            bypassReq, List.of(semi), Map.of(), 1L
        );
        assertEquals(1, bypassRes.size());

        // maxPrice = 0 (unbounded) must not return []
        SearchFilterRequest zeroMaxPriceReq = new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of("Semi-Detached"), List.of("Train"), 0, 0, 0, 45,
            false, false, List.of(), "rightmove", false
        );
        List<RankedPropertyResponse> zeroMaxRes = controller.filterAndRankCandidates(
            zeroMaxPriceReq, List.of(semi), Map.of(), 1L
        );
        assertEquals(1, zeroMaxRes.size());
    }

    @Test
    void realisticScotRailAvgTimingAndDriveAccess() {
        StationProfile motherwell = stationService.resolveStation("Motherwell");
        assertNotNull(motherwell);
        assertEquals(16, motherwell.fastestTrainToGlasgowCentralMins());
        assertEquals(25, motherwell.averageTrainToGlasgowCentralMins());
        assertEquals(25, motherwell.typicalTrainToGlasgowCentralMins());
        assertEquals(4, motherwell.trainsPerHourPeak());

        double[] centralCoords = stationService.resolveCenterCoordinates("Glasgow Central");
        StationCommuteService.ModeOption opt = stationService.evaluateSingleStationTrainOption(
            motherwell, 0.70, "Glasgow Central", "glasgow central", centralCoords
        );
        assertEquals(24, opt.inVehicleMins());
        assertEquals(32, opt.doorToTargetMins(), "0.70 mi drive (8m) + 24m typical NTROD ScotRail = 32m");
        assertEquals(6, opt.servicesPerHourPeak());
        assertTrue(opt.routeSummary().contains("24m train (18m fastest)"), opt.routeSummary());
        assertTrue(opt.routeSummary().contains("8m drive"), opt.routeSummary());

        assertEquals(32, stationService.calculateDoorToCentralMins(0.70, motherwell));

        assertEquals(2, stationService.resolveStation("Wishaw").trainsPerHourPeak());
        assertEquals(2, stationService.resolveStation("Shieldmuir").trainsPerHourPeak());
        assertEquals(4, stationService.resolveStation("Dumbarton Central").trainsPerHourPeak());
        assertEquals(4, stationService.resolveStation("Dumbarton East").trainsPerHourPeak());
        assertEquals(4, stationService.resolveStation("Dalreoch").trainsPerHourPeak());
        assertEquals(3, stationService.resolveStation("Gourock").trainsPerHourPeak());
    }

    @Test
    void mustHaveDealbreakerCapsScoreAndSortsMatchingPropertiesFirst() {
        OllamaAgentService ollamaAgent = new OllamaAgentService(objectMapper, null, "http://127.0.0.1:1", "gemma4:e2b", "gemma4:e2b");
        PropertyAgentController controller = new PropertyAgentController(
            null, stationService, ollamaAgent, null, null, new PropertyMetadataCache(),
            new BuyerWorkflowService(), new HomeReportAnalyzerService(objectMapper, null, "gemma4:e2b"),
            schoolService, objectMapper, null
        );

        IndexedPropertyEntity fastMissingEnsuite = baseDetached("MH-MISS", "10 Fast St, Cambuslang, G72", 55.819, -4.1643, "Cambuslang");
        fastMissingEnsuite.setPriceGbp(280_000);
        fastMissingEnsuite.setMetadataSource("VISION_LLM");
        fastMissingEnsuite.setMetadataJson(
            "{\"hasDownstairsWc\":true,\"hasMasterEnsuite\":false,\"totalBathrooms\":1,"
            + "\"livingRoomLocation\":\"Rear\",\"directGardenAccessFromLiving\":true,"
            + "\"gardenSightlineFromSofa\":\"Direct (Watch kids from sofa)\",\"kitchenLayout\":\"Rear\","
            + "\"kitchenExtensionPotentialToRear\":true,\"hasUtilityRoom\":true,\"hasDedicatedStudyOrOffice\":true,"
            + "\"garageType\":\"Integral\",\"gardenEnclosedForKids\":true,\"gardenOrientation\":\"South\","
            + "\"drivewayCarCapacity\":2,\"interiorCondition\":\"Walk-in / Modern\","
            + "\"extractedHighlights\":[\"Verified by Ollama Vision\"]}"
        );

        IndexedPropertyEntity matchBoth = baseDetached("MH-MATCH", "12 Match Ave, Uddingston, G71", 55.8228, -4.0792, "Uddingston");
        matchBoth.setPriceGbp(340_000);
        matchBoth.setMetadataSource("VISION_LLM");
        matchBoth.setMetadataJson(
            "{\"hasDownstairsWc\":true,\"hasMasterEnsuite\":true,\"totalBathrooms\":2,"
            + "\"livingRoomLocation\":\"Rear\",\"directGardenAccessFromLiving\":true,"
            + "\"gardenSightlineFromSofa\":\"Direct (Watch kids from sofa)\",\"kitchenLayout\":\"Rear\","
            + "\"kitchenExtensionPotentialToRear\":true,\"hasUtilityRoom\":true,\"hasDedicatedStudyOrOffice\":true,"
            + "\"garageType\":\"Integral\",\"gardenEnclosedForKids\":true,\"gardenOrientation\":\"South\","
            + "\"drivewayCarCapacity\":2,\"interiorCondition\":\"Walk-in / Modern\","
            + "\"extractedHighlights\":[\"Verified by Ollama Vision\"]}"
        );

        SearchFilterRequest req = new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of("Detached"), List.of("Train"), 2, 500_000, 3, 45,
            false, false,
            List.of(
                new SearchFilterRequest.CriterionWeight("Downstairs WC present on ground floor", "MUST_HAVE"),
                new SearchFilterRequest.CriterionWeight("Master bedroom has attached en-suite", "MUST_HAVE")
            ),
            "rightmove", false
        );

        List<RankedPropertyResponse> ranked = controller.filterAndRankCandidates(
            req, List.of(fastMissingEnsuite, matchBoth), Map.of(), 2L
        );
        assertEquals(2, ranked.size());
        assertEquals("MH-MATCH", ranked.get(0).listingId(), "Property satisfying all MUST_HAVE criteria must rank #1");
        assertEquals("MH-MISS", ranked.get(1).listingId());
        assertTrue(ranked.get(0).overallScore() > ranked.get(1).overallScore());
        assertTrue(ranked.get(1).overallScore() <= 65,
            "Missing a MUST_HAVE criterion should cap overallScore <= 65, got " + ranked.get(1).overallScore());
        assertTrue(ranked.get(1).compromisedCriteria().stream().anyMatch(c -> c.contains("[MUST_HAVE Missing]")));
    }
}
