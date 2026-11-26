package com.glasgow.propertyagent.service.app;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Paid car park ranking/formatting, Google Maps parking query builder, and ORR step-free
 * accessibility helpers extracted from {@link StationCommuteService}.
 */
public final class StationParkingDirectory {

    private static final double RETAIL_ANPR_RANK_PENALTY_MILES = 0.40;

    private StationParkingDirectory() {}

    public static List<Map.Entry<StationCommuteService.PublicPaidCarPark, Double>> findNearestPaidCarParks(
            List<StationCommuteService.PublicPaidCarPark> publicPaidCarParks,
            double lat,
            double lon,
            double maxMiles,
            int limit) {
        if (publicPaidCarParks == null || publicPaidCarParks.isEmpty() || !StationCommuteService.isValidCoordinates(lat, lon)) {
            return List.of();
        }
        record ScoredCarPark(StationCommuteService.PublicPaidCarPark cp, double rawMiles, double effectiveMiles) {}
        List<ScoredCarPark> withinCap = new ArrayList<>();
        for (StationCommuteService.PublicPaidCarPark cp : publicPaidCarParks) {
            double raw = StationCommuteService.roundOneDecimal(
                StationCommuteService.haversineMiles(lat, lon, cp.lat(), cp.lon()));
            if (raw <= maxMiles) {
                double effective = raw + (isRetailAnpr(cp) ? RETAIL_ANPR_RANK_PENALTY_MILES : 0.0);
                withinCap.add(new ScoredCarPark(cp, raw, effective));
            }
        }
        withinCap.sort(Comparator.comparingDouble(ScoredCarPark::effectiveMiles)
            .thenComparingDouble(ScoredCarPark::rawMiles));

        List<Map.Entry<StationCommuteService.PublicPaidCarPark, Double>> result =
            new ArrayList<>(Math.min(limit, withinCap.size()));
        for (int i = 0; i < Math.min(limit, withinCap.size()); i++) {
            ScoredCarPark item = withinCap.get(i);
            result.add(Map.entry(item.cp(), item.rawMiles()));
        }
        return result;
    }

    public static boolean isRetailAnpr(StationCommuteService.PublicPaidCarPark cp) {
        if (cp == null) return false;
        if ("RETAIL_ANPR_PREBOOK".equalsIgnoreCase(cp.parkingType())) {
            return true;
        }
        String nameLower = cp.name() != null ? cp.name().toLowerCase(Locale.ROOT) : "";
        return nameLower.contains("morrisons") || nameLower.contains("asda") || nameLower.contains("co-op");
    }

    public static String formatNearestPaidParkingSummary(
            List<StationCommuteService.PublicPaidCarPark> publicPaidCarParks,
            double lat,
            double lon) {
        List<Map.Entry<StationCommuteService.PublicPaidCarPark, Double>> ranked = findNearestPaidCarParks(
            publicPaidCarParks, lat, lon, StationCommuteService.MAX_PAID_PARKING_MILES, 8);
        if (ranked.isEmpty()) {
            return StationCommuteService.NO_MAPPED_PAID_PARKING_FALLBACK;
        }

        Map.Entry<StationCommuteService.PublicPaidCarPark, Double> primary = ranked.get(0);
        StationCommuteService.PublicPaidCarPark p1 = primary.getKey();
        StringBuilder sb = new StringBuilder();
        sb.append(formatPaidCarParkEntry(p1, primary.getValue(), true));

        boolean primaryIsMajor = isMajorBrandOrMultiStorey(p1);
        Map.Entry<StationCommuteService.PublicPaidCarPark, Double> secondary = null;
        if (!primaryIsMajor) {
            for (int i = 1; i < ranked.size(); i++) {
                Map.Entry<StationCommuteService.PublicPaidCarPark, Double> cand = ranked.get(i);
                if (cand.getValue() <= StationCommuteService.MAX_PAID_PARKING_MILES
                        && isMajorBrandOrMultiStorey(cand.getKey())) {
                    secondary = cand;
                    break;
                }
            }
        }
        if (secondary == null && ranked.size() > 1
                && ranked.get(1).getValue() <= StationCommuteService.MAX_PAID_PARKING_MILES) {
            secondary = ranked.get(1);
        }
        if (secondary != null) {
            StationCommuteService.PublicPaidCarPark p2 = secondary.getKey();
            sb.append(" | Alt: ").append(formatPaidCarParkEntry(p2, secondary.getValue(), false));
        }
        return sb.toString();
    }

    public static String formatPaidCarParkEntry(
            StationCommuteService.PublicPaidCarPark cp,
            double distMiles,
            boolean includeOperator) {
        String anprTag = isRetailAnpr(cp) ? " [ANPR — Pre-book Required]" : "";
        String spacesPart = (cp.spaces() != null && cp.spaces() > 0) ? (", " + cp.spaces() + " sp") : "";
        if (includeOperator) {
            return String.format(Locale.ROOT, "%s%s (%s, %.1f mi%s — %s • %s)",
                cp.name(), anprTag, cp.operator(), distMiles, spacesPart, cp.address(), cp.feeSummary());
        }
        return String.format(Locale.ROOT, "%s%s (%.1f mi%s — %s • %s)",
            cp.name(), anprTag, distMiles, spacesPart, cp.address(), cp.feeSummary());
    }

    public static boolean isMajorBrandOrMultiStorey(StationCommuteService.PublicPaidCarPark cp) {
        if ("MULTI_STOREY".equalsIgnoreCase(cp.parkingType()) || "PUBLIC_COUNCIL".equalsIgnoreCase(cp.parkingType())) {
            return true;
        }
        String combined = (cp.name() + " " + cp.operator()).toLowerCase(Locale.ROOT);
        return combined.contains("q-park") || combined.contains("ncp") || combined.contains("multi-storey")
            || combined.contains("apcoa") || combined.contains("st enoch centre");
    }

    public static List<Map<String, Object>> buildNearbyPaidCarParkList(
            List<StationCommuteService.PublicPaidCarPark> publicPaidCarParks,
            double lat,
            double lon,
            int limit) {
        List<Map<String, Object>> paidList = new ArrayList<>();
        for (Map.Entry<StationCommuteService.PublicPaidCarPark, Double> e : findNearestPaidCarParks(
                publicPaidCarParks, lat, lon, StationCommuteService.MAX_PAID_PARKING_MILES, limit)) {
            StationCommuteService.PublicPaidCarPark cp = e.getKey();
            Map<String, Object> cpMap = new LinkedHashMap<>();
            cpMap.put("name", cp.name());
            cpMap.put("operator", cp.operator());
            cpMap.put("parkingType", cp.parkingType() != null ? cp.parkingType() : "PUBLIC_COUNCIL");
            cpMap.put("anprPrebookRequired", isRetailAnpr(cp));
            cpMap.put("distanceMiles", e.getValue());
            cpMap.put("address", cp.address());
            cpMap.put("spaces", cp.spaces());
            cpMap.put("feeSummary", cp.feeSummary());
            cpMap.put("notes", cp.notes());
            paidList.add(cpMap);
        }
        return paidList;
    }

    public static String buildGoogleMapsParkingSearchUrl(String queryTarget) {
        return "https://www.google.com/maps/search/?api=1&query="
            + URLEncoder.encode("paid parking near " + queryTarget, StandardCharsets.UTF_8);
    }

    public static String describeAccessibilityCategory(String cat) {
        if (cat == null) return "ORR accessibility category not specified";
        return switch (cat.trim().toUpperCase(Locale.ROOT)) {
            case "A" -> "Category A: Full step-free access to all platforms (lifts or level/ramp access)";
            case "B1" -> "Category B1: Step-free access to all platforms via long or steep ramps";
            case "B2" -> "Category B2: Partial step-free access (some platforms only, or stepped footbridge)";
            case "B3" -> "Category B3: Step-free access to one platform only (stairs to other platform)";
            case "B" -> "Category B: Partial step-free access (verify platform access on ScotRail)";
            case "C" -> "Category C: Stepped access only (no step-free route)";
            default -> "ORR Category " + cat;
        };
    }
}
