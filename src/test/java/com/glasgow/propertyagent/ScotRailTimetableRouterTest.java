package com.glasgow.propertyagent;

import com.glasgow.propertyagent.model.StationProfile;
import com.glasgow.propertyagent.service.app.OsmOverpassTransitClient;
import com.glasgow.propertyagent.service.app.ScotRailJourneyRouter;
import com.glasgow.propertyagent.service.app.ScotRailScheduleImporter;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ScotRailTimetableRouterTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void compiledTimetableLoadsAllStrathclydeStationsAndDirectLinks() {
        ScotRailJourneyRouter router = ScotRailJourneyRouter.loadFromClasspath(objectMapper);
        assertTrue(router.isAvailable());
        assertTrue(router.getStationCount() >= 145, "Expected >= 145 stations, got " + router.getStationCount());
        assertTrue(router.getDirectEdgeCount() >= 1000, "Expected >= 1000 directed edges, got " + router.getDirectEdgeCount());
    }

    @Test
    void croyToGlasgowCentralRoutesViaQueenStreetWithRealisticWalkAndCroyToQueenStreetIsDirect() {
        StationCommuteService scs = new StationCommuteService(new OsmOverpassTransitClient(objectMapper), objectMapper);
        StationProfile croy = scs.resolveStation("Croy");
        assertNotNull(croy);

        double[] centralCoords = scs.resolveCenterCoordinates("Glasgow Central");
        StationCommuteService.ModeOption toCentral = scs.evaluateSingleStationTrainOption(
            croy, 0.40, "Glasgow Central", "glasgow central", centralCoords
        );
        // Croy -> GLQ (~16m train) + 12m Queen St->Central walk = ~28m rail+transfer (NOT ~20m!)
        assertTrue(toCentral.inVehicleMins() >= 25 && toCentral.inVehicleMins() <= 33,
            "Expected Croy -> Glasgow Central train+walk between 25m and 33m, got " + toCentral.inVehicleMins() + "m");
        assertTrue(toCentral.routeSummary().contains("Glasgow Queen Street"), toCentral.routeSummary());
        assertTrue(toCentral.routeSummary().contains("12m walk to Glasgow Central"), toCentral.routeSummary());
        assertTrue(toCentral.servicesPerHourPeak() >= 4, "Expected >= 4/hr peak, got " + toCentral.servicesPerHourPeak());

        // DB-persisted calculateDoorToCentralMins must include the Queen St -> Central transfer too
        int dbDoorMins = scs.calculateDoorToCentralMins(0.40, croy);
        assertEquals(toCentral.doorToTargetMins(), dbDoorMins);
        assertTrue(dbDoorMins >= 34, "Croy door-to-Central including walk+access should be >= 34m, got " + dbDoorMins);

        // Croy -> Glasgow Queen Street directly (no terminal walk)
        double[] queenCoords = scs.resolveCenterCoordinates("Glasgow Queen Street");
        StationCommuteService.ModeOption toQueenSt = scs.evaluateSingleStationTrainOption(
            croy, 0.40, "Glasgow Queen Street", "glasgow queen street", queenCoords
        );
        assertTrue(toQueenSt.inVehicleMins() >= 13 && toQueenSt.inVehicleMins() <= 19,
            "Expected Croy -> Glasgow Queen St between 13m and 19m, got " + toQueenSt.inVehicleMins() + "m");
        assertFalse(toQueenSt.routeSummary().contains("walk to Glasgow"), toQueenSt.routeSummary());
    }

    @Test
    void routesCrossCityHelensburghBearsdenMilngavieAndCroyToPartickAccurately() {
        StationCommuteService scs = new StationCommuteService(new OsmOverpassTransitClient(objectMapper), objectMapper);

        // Helensburgh Central -> no direct train to Central; routes via Dalmuir/Partick Argyle Line change (~47m) or Queen St LL + walk (~54m)
        Optional<ScotRailJourneyRouter.RoutedJourney> hlcToCentral = scs.routeScotRail("Helensburgh Central", "Glasgow Central");
        assertTrue(hlcToCentral.isPresent());
        assertFalse(hlcToCentral.get().directTrain());
        assertTrue(hlcToCentral.get().totalMins() >= 44 && hlcToCentral.get().totalMins() <= 58,
            "Expected Helensburgh -> Central ~47-54m, got " + hlcToCentral.get().totalMins() + "m");

        // Bearsden -> Glasgow Central finds peak 1-change via Partick or Queen St+walk (more frequent than evening-only 7/day direct GCL)
        Optional<ScotRailJourneyRouter.RoutedJourney> brnToCentral = scs.routeScotRail("Bearsden", "Glasgow Central");
        assertTrue(brnToCentral.isPresent());
        assertTrue(brnToCentral.get().peakTph() >= 4,
            "Bearsden -> Central peak frequency should reflect 4/hr peak service, got " + brnToCentral.get().peakTph());
        assertTrue(brnToCentral.get().totalMins() <= 35,
            "Bearsden -> Central should be <= 35m, got " + brnToCentral.get().totalMins() + "m");

        // Croy -> Partick uses GLQ -> GQL 4-5m interchange + North Clyde train to PTK
        Optional<ScotRailJourneyRouter.RoutedJourney> croToPartick = scs.routeScotRail("Croy", "Partick");
        assertTrue(croToPartick.isPresent());
        assertEquals(1, croToPartick.get().changes());
        assertTrue(croToPartick.get().viaStationName().contains("Queen Street"), croToPartick.get().viaStationName());
        assertTrue(croToPartick.get().totalMins() >= 24 && croToPartick.get().totalMins() <= 34,
            "Expected Croy -> Partick ~26-28m, got " + croToPartick.get().totalMins() + "m");

        // Croy -> Edinburgh Waverley direct intercity link
        Optional<ScotRailJourneyRouter.RoutedJourney> croToEdinburgh = scs.routeScotRail("Croy", "Edinburgh Waverley");
        assertTrue(croToEdinburgh.isPresent());
        assertTrue(croToEdinburgh.get().directTrain());
        assertTrue(croToEdinburgh.get().totalMins() >= 35 && croToEdinburgh.get().totalMins() <= 45,
            "Expected Croy -> Edinburgh ~39m, got " + croToEdinburgh.get().totalMins() + "m");
    }

    @Test
    void importerAppliesNtrodStpOverlayAndCancellationPrecedenceCorrectly() throws Exception {
        String ndjson = String.join("\n",
            "{\"JsonTimetableV1\":{\"timestamp\":1796689910,\"Metadata\":{\"sequence\":\"9999\"}}}",
            "{\"TiplocV1\":{\"tiploc_code\":\"CROY\",\"crs_code\":\"CRO\"}}",
            "{\"TiplocV1\":{\"tiploc_code\":\"GLGQHL\",\"crs_code\":\"GLQ\"}}",
            // Permanent schedule UID_A: 18m (0800 -> 0818)
            "{\"JsonScheduleV1\":{\"CIF_train_uid\":\"UID_A\",\"CIF_stp_indicator\":\"P\",\"atoc_code\":\"SR\",\"applicable_timetable\":\"Y\",\"schedule_start_date\":\"2026-12-01\",\"schedule_end_date\":\"2026-12-20\",\"schedule_days_runs\":\"1111100\",\"schedule_segment\":{\"CIF_train_category\":\"OO\",\"schedule_location\":[{\"tiploc_code\":\"CROY\",\"public_departure\":\"0800\"},{\"tiploc_code\":\"GLGQHL\",\"public_arrival\":\"0818\"}]}}}",
            // Overlay schedule UID_A: replaces Permanent with 14m (0802 -> 0816)
            "{\"JsonScheduleV1\":{\"CIF_train_uid\":\"UID_A\",\"CIF_stp_indicator\":\"O\",\"atoc_code\":\"SR\",\"applicable_timetable\":\"Y\",\"schedule_start_date\":\"2026-12-08\",\"schedule_end_date\":\"2026-12-08\",\"schedule_days_runs\":\"1111100\",\"schedule_segment\":{\"CIF_train_category\":\"OO\",\"schedule_location\":[{\"tiploc_code\":\"CROY\",\"public_departure\":\"0802\"},{\"tiploc_code\":\"GLGQHL\",\"public_arrival\":\"0816\"}]}}}",
            // Permanent UID_B: 20m, cancelled by C
            "{\"JsonScheduleV1\":{\"CIF_train_uid\":\"UID_B\",\"CIF_stp_indicator\":\"P\",\"atoc_code\":\"SR\",\"applicable_timetable\":\"Y\",\"schedule_start_date\":\"2026-12-01\",\"schedule_end_date\":\"2026-12-20\",\"schedule_days_runs\":\"1111100\",\"schedule_segment\":{\"CIF_train_category\":\"OO\",\"schedule_location\":[{\"tiploc_code\":\"CROY\",\"public_departure\":\"0820\"},{\"tiploc_code\":\"GLGQHL\",\"public_arrival\":\"0840\"}]}}}",
            "{\"JsonScheduleV1\":{\"CIF_train_uid\":\"UID_B\",\"CIF_stp_indicator\":\"C\",\"atoc_code\":\"SR\",\"applicable_timetable\":\"Y\",\"schedule_start_date\":\"2026-12-08\",\"schedule_end_date\":\"2026-12-08\",\"schedule_days_runs\":\"1111100\",\"schedule_segment\":{\"CIF_train_category\":\"OO\",\"schedule_location\":[]}}}",
            // New schedule UID_C: 16m (0830 -> 0846)
            "{\"JsonScheduleV1\":{\"CIF_train_uid\":\"UID_C\",\"CIF_stp_indicator\":\"N\",\"atoc_code\":\"SR\",\"applicable_timetable\":\"Y\",\"schedule_start_date\":\"2026-12-08\",\"schedule_end_date\":\"2026-12-08\",\"schedule_days_runs\":\"1111100\",\"schedule_segment\":{\"CIF_train_category\":\"OO\",\"schedule_location\":[{\"tiploc_code\":\"CROY\",\"public_departure\":\"0830\"},{\"tiploc_code\":\"GLGQHL\",\"public_arrival\":\"0846\"}]}}}"
        );

        ScotRailJourneyRouter.TimetableData data = ScotRailScheduleImporter.compileFromStream(
            objectMapper,
            new ByteArrayInputStream(ndjson.getBytes(StandardCharsets.UTF_8)),
            Map.of("CRO", "Croy", "GLQ", "Glasgow Queen Street")
        );

        assertEquals("2026-12-08", data.metadata().referenceDate());
        assertEquals(2, data.metadata().activeTrainCount(), "UID_A(O) + UID_C(N) active; UID_B cancelled");
        ScotRailJourneyRouter router = new ScotRailJourneyRouter(data);
        ScotRailJourneyRouter.DirectEdge edge = router.findDirectEdge("CRO", "GLQ").orElseThrow();
        assertEquals(2, edge.trainsPerDay());
        assertEquals(14, edge.fastestMins());
        assertEquals(15, edge.typicalMins(), "Median of [14, 16] = 15m");
    }
}
