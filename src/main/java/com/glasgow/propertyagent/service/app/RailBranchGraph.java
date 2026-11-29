package com.glasgow.propertyagent.service.app;

import com.glasgow.propertyagent.model.StationProfile;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Models Strathclyde / ScotRail branch connectivity via {@code servedLines}, distinguishing
 * same-branch journeys, through-running cross-city trains (e.g. Argyle / North Clyde Lines),
 * and optimal 1-hop junction interchanges (e.g. Hyndland / Partick / Motherwell / Dalmuir).
 */
public final class RailBranchGraph {

    public record RailJourney(
        int inVehicleMins,
        int peakFreqPerHour,
        boolean directThrough,
        String viaHub,
        String sharedLine
    ) {}

    private static final List<String> INTERCHANGE_JUNCTIONS = List.of(
        "partick",
        "hyndland",
        "dalmuir",
        "paisley gilmour street",
        "mount florida",
        "newton",
        "cambuslang",
        "motherwell",
        "bellgrove",
        "springburn",
        "anniesland"
    );

    private RailBranchGraph() {}

    public static boolean isOppositeSideOfCityCentre(double[] originCoords, double[] targetCoords) {
        if (originCoords == null || targetCoords == null || originCoords.length < 2 || targetCoords.length < 2) {
            return false;
        }
        if (!StationCommuteService.isValidCoordinates(originCoords[0], originCoords[1])
                || !StationCommuteService.isValidCoordinates(targetCoords[0], targetCoords[1])) {
            return false;
        }
        double originDist = StationCommuteService.haversineMiles(
            StationCommuteService.GLASGOW_CENTRAL_LAT, StationCommuteService.GLASGOW_CENTRAL_LON,
            originCoords[0], originCoords[1]);
        double targetDist = StationCommuteService.haversineMiles(
            StationCommuteService.GLASGOW_CENTRAL_LAT, StationCommuteService.GLASGOW_CENTRAL_LON,
            targetCoords[0], targetCoords[1]);
        if (originDist < 1.5 || targetDist < 1.5) {
            return false;
        }
        double cosLat = Math.cos(Math.toRadians(StationCommuteService.GLASGOW_CENTRAL_LAT));
        double ox = (originCoords[1] - StationCommuteService.GLASGOW_CENTRAL_LON) * cosLat;
        double oy = originCoords[0] - StationCommuteService.GLASGOW_CENTRAL_LAT;
        double tx = (targetCoords[1] - StationCommuteService.GLASGOW_CENTRAL_LON) * cosLat;
        double ty = targetCoords[0] - StationCommuteService.GLASGOW_CENTRAL_LAT;
        double normO = Math.hypot(ox, oy);
        double normT = Math.hypot(tx, ty);
        if (normO < 1e-6 || normT < 1e-6) {
            return false;
        }
        double cosine = ((ox * tx) + (oy * ty)) / (normO * normT);
        return cosine < -0.15;
    }

    public static RailJourney computeJourney(
            String originKey,
            StationProfile origin,
            double[] originCoords,
            String targetKey,
            StationProfile target,
            double[] targetCoords,
            Map<String, StationProfile> stationRegistry,
            Map<String, double[]> stationCoordinates,
            Map<String, Set<String>> stationServedLines,
            Map<String, Boolean> stationTerminatesQueenStHigh,
            String cityHubName) {

        String oKey = originKey != null ? originKey.toLowerCase(Locale.ROOT).trim() : "";
        String tKey = targetKey != null ? targetKey.toLowerCase(Locale.ROOT).trim() : "";
        Set<String> originLines = stationServedLines.getOrDefault(oKey, Set.of());
        Set<String> targetLines = stationServedLines.getOrDefault(tKey, Set.of());

        String sharedDirectLine = firstSharedLine(originLines, targetLines);
        if (sharedDirectLine != null) {
            int mins = sameLineLegMins(origin, originCoords, target, targetCoords);
            int freq = Math.min(origin.trainsPerHourPeak(), Math.max(2, target.trainsPerHourPeak()));
            String via = isOppositeSideOfCityCentre(originCoords, targetCoords) ? "Glasgow (through-train)" : null;
            return new RailJourney(mins, freq, true, via, sharedDirectLine);
        }

        // No single direct line: search 1-hop Strathclyde interchange junctions before falling back to City Centre hubs
        RailJourney bestJunction = null;
        for (String jKey : INTERCHANGE_JUNCTIONS) {
            if (jKey.equals(oKey) || jKey.equals(tKey)) continue;
            Set<String> jLines = stationServedLines.get(jKey);
            StationProfile jStation = stationRegistry.get(jKey);
            if (jLines == null || jLines.isEmpty() || jStation == null) continue;

            String leg1Line = firstSharedLine(originLines, jLines);
            String leg2Line = firstSharedLine(jLines, targetLines);
            if (leg1Line == null || leg2Line == null) continue;

            double[] jCoords = stationCoordinates.get(jKey);
            int leg1Mins = sameLineLegMins(origin, originCoords, jStation, jCoords);
            int leg2Mins = sameLineLegMins(jStation, jCoords, target, targetCoords);
            int totalMins = leg1Mins + 6 + leg2Mins;
            int freq = Math.max(2, Math.min(origin.trainsPerHourPeak(), Math.min(jStation.trainsPerHourPeak(), target.trainsPerHourPeak())));
            if (bestJunction == null || totalMins < bestJunction.inVehicleMins()) {
                bestJunction = new RailJourney(totalMins, freq, false, jStation.stationName(), leg1Line + " -> " + leg2Line);
            }
        }

        boolean crossHub = Boolean.TRUE.equals(stationTerminatesQueenStHigh.get(oKey))
            != Boolean.TRUE.equals(stationTerminatesQueenStHigh.get(tKey));
        int cityInterchangeWait = crossHub ? 10 : 6;
        int cityHubMins = origin.typicalTrainToGlasgowCentralMins() + cityInterchangeWait + target.typicalTrainToGlasgowCentralMins();
        int cityFreq = Math.max(2, Math.min(origin.trainsPerHourPeak(), target.trainsPerHourPeak()));
        RailJourney cityHubJourney = new RailJourney(cityHubMins, cityFreq, false, cityHubName, null);

        if (bestJunction != null && bestJunction.inVehicleMins() < cityHubJourney.inVehicleMins()) {
            return bestJunction;
        }
        return cityHubJourney;
    }

    private static int sameLineLegMins(
            StationProfile a, double[] aCoords,
            StationProfile b, double[] bCoords) {
        if (isOppositeSideOfCityCentre(aCoords, bCoords)) {
            return Math.max(8, a.typicalTrainToGlasgowCentralMins() + b.typicalTrainToGlasgowCentralMins());
        }
        return Math.max(3, Math.abs(a.typicalTrainToGlasgowCentralMins() - b.typicalTrainToGlasgowCentralMins()) + 1);
    }

    private static String firstSharedLine(Set<String> a, Set<String> b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return null;
        for (String line : a) {
            if (b.contains(line)) return line;
        }
        return null;
    }
}
