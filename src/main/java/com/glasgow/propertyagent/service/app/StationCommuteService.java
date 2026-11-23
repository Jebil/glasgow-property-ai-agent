package com.glasgow.propertyagent.service.app;

import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.model.StationProfile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Full Strathclyde / Greater Glasgow Multi-Modal Public Transport Engine (Zero-Key):
 *  - ~115 ScotRail stations across all 7 Strathclyde commuter rail corridors (published timetable mins, peak headways, P&R spaces, ORR step-free categories)
 *  - All 15 SPT Glasgow Subway stations (exact Inner/Outer Circle loop position 0..14 & 4-min peak headway)
 *  - Live OpenStreetMap Overpass / UK NaPTAN bus stop, walking distance & route number integration (cached locally)
 */
@Service
public class StationCommuteService {

    public static final double GLASGOW_CENTRAL_LAT = 55.8591;
    public static final double GLASGOW_CENTRAL_LON = -4.2581;

    private final OsmOverpassTransitClient osmTransitClient;

    private final Map<String, StationProfile> stationRegistry = new LinkedHashMap<>();
    private final Map<String, double[]> stationCoordinates = new LinkedHashMap<>();
    private final Map<String, String> stationCorridorGroup = new LinkedHashMap<>();
    private final Map<String, Boolean> stationTerminatesQueenStHigh = new LinkedHashMap<>();
    private final Map<String, double[]> centerLocationCoordinates = new LinkedHashMap<>();
    private final Map<String, SubwayHub> subwayRegistry = new LinkedHashMap<>();
    private List<ScotRailStationConfig> scotrailStationConfigs = List.of();
    private List<SubwayHub> subwayHubList = List.of();
    private List<PublicPaidCarPark> publicPaidCarParks = List.of();

    public record SubwayHub(
        String name,
        double lat,
        double lon,
        boolean hasParkAndRide,
        int circleIndex, // 0..14 around the 15-station SPT Subway loop (24 mins full circle, ~1.6 mins/station)
        Integer prSpaces,
        String parkingFeeSummary,
        String parkingOperator,
        String parkingInfoUrl,
        String parkingLocation,
        String stationFacilities
    ) {
        public SubwayHub(String name, double lat, double lon, boolean hasParkAndRide, int circleIndex) {
            this(name, lat, lon, hasParkAndRide, circleIndex, null, null, null, null, "", "");
        }

        public SubwayHub(
                String name,
                double lat,
                double lon,
                boolean hasParkAndRide,
                int circleIndex,
                Integer prSpaces,
                String parkingFeeSummary,
                String parkingOperator,
                String parkingInfoUrl) {
            this(name, lat, lon, hasParkAndRide, circleIndex, prSpaces, parkingFeeSummary, parkingOperator, parkingInfoUrl, "", "");
        }
    }

    public record ModeOption(
        String mode,               // "Train", "Subway", "Train + Subway", "Bus"
        String stopName,
        int inVehicleMins,
        int doorToTargetMins,
        int servicesPerHourPeak,
        String frequencyLabel,
        String routeSummary,
        double effectiveGeneralizedMins
    ) {}

    public record TransitEvaluation(
        String targetDestination,
        double distanceFromTargetMiles,
        String bestTransitMode,
        String transitStopName,
        int inVehicleMins,
        int doorToTargetMins,
        int servicesPerHourPeak,
        String frequencyLabel,
        String transitRouteSummary,
        String alternativeTransitSummary,
        List<ModeOption> allOptions,
        StationProfile bestStation,
        double distanceToStationMiles
    ) {
        public TransitEvaluation(
            String targetDestination,
            double distanceFromTargetMiles,
            String bestTransitMode,
            String transitStopName,
            int inVehicleMins,
            int doorToTargetMins,
            int servicesPerHourPeak,
            String frequencyLabel,
            String transitRouteSummary,
            String alternativeTransitSummary,
            List<ModeOption> allOptions
        ) {
            this(targetDestination, distanceFromTargetMiles, bestTransitMode, transitStopName,
                 inVehicleMins, doorToTargetMins, servicesPerHourPeak, frequencyLabel,
                 transitRouteSummary, alternativeTransitSummary, allOptions, null, 0.0);
        }
    }

    public record StationDist(StationProfile station, double distMiles) {}

    public record EvaluatedTrain(
        ModeOption modeOption,
        StationProfile bestStation,
        double distanceToStationMiles
    ) {}

    private static final Logger log = LoggerFactory.getLogger(StationCommuteService.class);
    private static final String TRANSIT_NETWORK_RESOURCE = "/data/glasgow-transit-network.json";

    public record ScotRailStationConfig(
        String name,
        String corridor,
        String corridorGroup,
        boolean queenStPrimary,
        int fastestMins,
        int avgMins,
        int tphPeak,
        boolean freePr,
        int prSpaces,
        String accessCat,
        String notes,
        double lat,
        double lon,
        String parkingFeeSummary,
        String parkingOperator,
        String parkingInfoUrl,
        String parkingLocation,
        String stationFacilities
    ) {}

    public record PublicPaidCarPark(
        String name,
        String operator,
        String address,
        double lat,
        double lon,
        int spaces,
        String feeSummary,
        String notes
    ) {}

    public record TransitNetworkDataset(
        List<ScotRailStationConfig> scotrailStations,
        List<SubwayHub> subwayHubs,
        List<PublicPaidCarPark> publicPaidCarParks,
        Map<String, double[]> additionalLocations
    ) {}

    public record NearestStationMatch(StationProfile station, double distanceToStationMiles, double distanceFromCentralMiles) {}

    public StationCommuteService(OsmOverpassTransitClient osmTransitClient) {
        this(osmTransitClient, new ObjectMapper());
    }

    @Autowired
    public StationCommuteService(OsmOverpassTransitClient osmTransitClient, ObjectMapper objectMapper) {
        this.osmTransitClient = osmTransitClient;
        loadTransitNetworkDataset(objectMapper != null ? objectMapper : new ObjectMapper());
    }

    private void loadTransitNetworkDataset(ObjectMapper mapper) {
        try (InputStream is = StationCommuteService.class.getResourceAsStream(TRANSIT_NETWORK_RESOURCE)) {
            if (is == null) {
                throw new IllegalStateException("Missing transit dataset resource: " + TRANSIT_NETWORK_RESOURCE);
            }
            TransitNetworkDataset dataset = mapper.readValue(is, TransitNetworkDataset.class);
            if (dataset.scotrailStations() != null) {
                this.scotrailStationConfigs = Collections.unmodifiableList(dataset.scotrailStations());
                for (ScotRailStationConfig s : dataset.scotrailStations()) {
                    reg(s.name(), s.corridor(), s.corridorGroup(), s.queenStPrimary(),
                        s.fastestMins(), s.avgMins(), s.tphPeak(), s.freePr(),
                        s.prSpaces(), s.accessCat(), s.notes(), s.lat(), s.lon(),
                        s.parkingFeeSummary(), s.parkingOperator(), s.parkingInfoUrl(),
                        s.parkingLocation(), s.stationFacilities());
                }
            }
            if (dataset.subwayHubs() != null) {
                List<SubwayHub> sortedSubway = new ArrayList<>(dataset.subwayHubs());
                sortedSubway.sort(Comparator.comparingInt(SubwayHub::circleIndex));
                this.subwayHubList = Collections.unmodifiableList(sortedSubway);
                for (SubwayHub hub : sortedSubway) {
                    registerSubway(hub);
                }
            }
            if (dataset.publicPaidCarParks() != null) {
                this.publicPaidCarParks = Collections.unmodifiableList(dataset.publicPaidCarParks());
            }
            if (dataset.additionalLocations() != null) {
                dataset.additionalLocations().forEach((k, coords) -> {
                    if (k != null && coords != null && coords.length >= 2) {
                        centerLocationCoordinates.put(k.toLowerCase(Locale.ROOT).trim(), coords);
                    }
                });
            }
            populateNearestFreeParkAndRides();
            populateNearestPaidParkings();
            log.info("Loaded Strathclyde transit network dataset: {} ScotRail stations, {} Subway hubs, {} paid car parks, {} total destination aliases",
                stationRegistry.size(), subwayRegistry.size(), publicPaidCarParks.size(), centerLocationCoordinates.size());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load " + TRANSIT_NETWORK_RESOURCE + ": " + e.getMessage(), e);
        }
    }

    private void populateNearestFreeParkAndRides() {
        List<Map.Entry<String, StationProfile>> freeEntries = new ArrayList<>();
        for (Map.Entry<String, StationProfile> entry : stationRegistry.entrySet()) {
            if (entry.getValue().freeParkAndRide() && stationCoordinates.containsKey(entry.getKey())) {
                freeEntries.add(entry);
            }
        }
        if (freeEntries.isEmpty()) return;

        for (Map.Entry<String, StationProfile> entry : new ArrayList<>(stationRegistry.entrySet())) {
            StationProfile st = entry.getValue();
            if (st.freeParkAndRide()) continue;
            double[] coords = stationCoordinates.get(entry.getKey());
            if (coords == null || coords.length < 2) continue;

            StationProfile closest = null;
            double bestDist = Double.MAX_VALUE;
            for (Map.Entry<String, StationProfile> freeEntry : freeEntries) {
                double[] fc = stationCoordinates.get(freeEntry.getKey());
                double dist = roundOneDecimal(haversineMiles(coords[0], coords[1], fc[0], fc[1]));
                if (dist < bestDist) {
                    bestDist = dist;
                    closest = freeEntry.getValue();
                }
            }
            if (closest != null) {
                String locRaw = closest.parkingLocation() != null ? closest.parkingLocation().trim() : "";
                int parenIdx = locRaw.indexOf(" (");
                String conciseLoc = parenIdx > 0 ? locRaw.substring(0, parenIdx).trim() : locRaw;
                String summary = !conciseLoc.isBlank()
                    ? String.format(Locale.ROOT, "%s (%.1f mi, %d free spaces — %s)",
                        closest.stationName(), bestDist, closest.parkAndRideSpaces(), conciseLoc)
                    : String.format(Locale.ROOT, "%s (%.1f mi, %d free spaces)",
                        closest.stationName(), bestDist, closest.parkAndRideSpaces());
                stationRegistry.put(entry.getKey(), new StationProfile(
                    st.stationName(),
                    st.corridor(),
                    st.fastestTrainToGlasgowCentralMins(),
                    st.averageTrainToGlasgowCentralMins(),
                    st.trainsPerHourPeak(),
                    st.freeParkAndRide(),
                    st.parkAndRideSpaces(),
                    st.accessibilityCategory(),
                    st.accessibilityNotes(),
                    st.parkingFeeSummary(),
                    st.parkingOperator(),
                    st.parkingInfoUrl(),
                    summary,
                    st.parkingLocation(),
                    st.stationFacilities(),
                    st.nearestPaidParking()
                ));
            }
        }
    }

    private void populateNearestPaidParkings() {
        if (publicPaidCarParks == null || publicPaidCarParks.isEmpty()) return;
        for (Map.Entry<String, StationProfile> entry : new ArrayList<>(stationRegistry.entrySet())) {
            StationProfile st = entry.getValue();
            if (st.freeParkAndRide() || st.parkAndRideSpaces() > 0) continue;
            double[] coords = stationCoordinates.get(entry.getKey());
            if (coords == null || coords.length < 2) continue;

            String paidSummary = formatNearestPaidParkingSummary(coords[0], coords[1]);
            if (!paidSummary.isBlank()) {
                stationRegistry.put(entry.getKey(), new StationProfile(
                    st.stationName(),
                    st.corridor(),
                    st.fastestTrainToGlasgowCentralMins(),
                    st.averageTrainToGlasgowCentralMins(),
                    st.trainsPerHourPeak(),
                    st.freeParkAndRide(),
                    st.parkAndRideSpaces(),
                    st.accessibilityCategory(),
                    st.accessibilityNotes(),
                    st.parkingFeeSummary(),
                    st.parkingOperator(),
                    st.parkingInfoUrl(),
                    st.nearestFreeParkAndRide(),
                    st.parkingLocation(),
                    st.stationFacilities(),
                    paidSummary
                ));
            }
        }
    }

    private List<Map.Entry<PublicPaidCarPark, Double>> findNearestPaidCarParks(double lat, double lon, int limit) {
        if (publicPaidCarParks == null || publicPaidCarParks.isEmpty()) return List.of();
        List<Map.Entry<PublicPaidCarPark, Double>> ranked = new ArrayList<>();
        for (PublicPaidCarPark cp : publicPaidCarParks) {
            double d = roundOneDecimal(haversineMiles(lat, lon, cp.lat(), cp.lon()));
            ranked.add(Map.entry(cp, d));
        }
        ranked.sort(Comparator.comparingDouble(Map.Entry::getValue));
        return ranked.subList(0, Math.min(limit, ranked.size()));
    }

    private String formatNearestPaidParkingSummary(double lat, double lon) {
        List<Map.Entry<PublicPaidCarPark, Double>> ranked = findNearestPaidCarParks(lat, lon, 12);
        if (ranked.isEmpty()) return "";

        Map.Entry<PublicPaidCarPark, Double> primary = ranked.get(0);
        PublicPaidCarPark p1 = primary.getKey();
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "%s (%s, %.1f mi — %s • %s)",
            p1.name(), p1.operator(), primary.getValue(), p1.address(), p1.feeSummary()));

        boolean primaryIsMajor = isMajorBrandOrMultiStorey(p1);
        Map.Entry<PublicPaidCarPark, Double> secondary = null;
        if (!primaryIsMajor) {
            for (int i = 1; i < ranked.size(); i++) {
                Map.Entry<PublicPaidCarPark, Double> cand = ranked.get(i);
                if (cand.getValue() <= 1.5 && isMajorBrandOrMultiStorey(cand.getKey())) {
                    secondary = cand;
                    break;
                }
            }
        }
        if (secondary == null && ranked.size() > 1 && ranked.get(1).getValue() <= 2.5) {
            secondary = ranked.get(1);
        }
        if (secondary != null) {
            PublicPaidCarPark p2 = secondary.getKey();
            sb.append(String.format(Locale.ROOT, " | Alt: %s (%.1f mi — %s • %s)",
                p2.name(), secondary.getValue(), p2.address(), p2.feeSummary()));
        }
        return sb.toString();
    }

    private static boolean isMajorBrandOrMultiStorey(PublicPaidCarPark cp) {
        String combined = (cp.name() + " " + cp.operator()).toLowerCase(Locale.ROOT);
        return combined.contains("q-park") || combined.contains("ncp") || combined.contains("multi-storey")
            || combined.contains("apcoa") || combined.contains("st enoch centre");
    }

    private void reg(
            String name,
            String corridor,
            String corridorGroup,
            boolean queenStPrimary,
            int fastestMins,
            int avgMins,
            int tphPeak,
            boolean freePr,
            int prSpaces,
            String accessCat,
            String notes,
            double lat,
            double lon,
            String parkingFeeSummary,
            String parkingOperator,
            String parkingInfoUrl,
            String parkingLocation,
            String stationFacilities) {
        String effectiveFee = (parkingFeeSummary != null && !parkingFeeSummary.isBlank())
            ? parkingFeeSummary
            : (freePr ? "Free Park & Ride" : (prSpaces > 0 ? "Paid station car park" : "No station car park"));
        String effectiveOperator = (parkingOperator != null && !parkingOperator.isBlank())
            ? parkingOperator
            : (freePr ? "ScotRail / SPT" : (prSpaces > 0 ? "ScotRail / Local Council" : "None"));
        String effectiveUrl = (parkingInfoUrl != null && !parkingInfoUrl.isBlank())
            ? parkingInfoUrl
            : "https://www.scotrail.co.uk/stations-and-facilities";
        String effectiveLocation = (parkingLocation != null && !parkingLocation.isBlank())
            ? parkingLocation.trim()
            : "";
        String effectiveFacilities = (stationFacilities != null && !stationFacilities.isBlank())
            ? stationFacilities.trim()
            : "";
        StationProfile profile = new StationProfile(
            name, corridor, fastestMins, avgMins, tphPeak, freePr, prSpaces, accessCat, notes,
            effectiveFee, effectiveOperator, effectiveUrl, "", effectiveLocation, effectiveFacilities, ""
        );
        String key = name.toLowerCase();
        stationRegistry.put(key, profile);
        stationCoordinates.put(key, new double[]{lat, lon});
        stationCorridorGroup.put(key, corridorGroup);
        stationTerminatesQueenStHigh.put(key, queenStPrimary);
        centerLocationCoordinates.put(key, new double[]{lat, lon});
    }

    private void registerSubway(SubwayHub hub) {
        String key = hub.name().toLowerCase();
        subwayRegistry.put(key, hub);
        centerLocationCoordinates.put(key, new double[]{hub.lat(), hub.lon()});
        // Also register clean short name (e.g. "ibrox", "cessnock", "govan")
        String shortKey = key.replaceAll("\\(.*?\\)", "").replace("subway", "").replace("p&r", "").replace("rail &", "").replace("hub", "").trim();
        if (!shortKey.isBlank()) {
            centerLocationCoordinates.putIfAbsent(shortKey, new double[]{hub.lat(), hub.lon()});
        }
    }

    public Collection<StationProfile> getAllStations() {
        return stationRegistry.values();
    }

    public List<ScotRailStationConfig> getScotRailStationConfigs() {
        return scotrailStationConfigs;
    }

    public List<SubwayHub> getSubwayHubs() {
        return subwayHubList;
    }

    public List<PublicPaidCarPark> getPublicPaidCarParks() {
        return publicPaidCarParks;
    }

    public StationProfile resolveStation(String rawStationName) {
        if (rawStationName == null || rawStationName.isBlank()) {
            return stationRegistry.get("rutherglen");
        }
        String normalized = rawStationName.toLowerCase().trim();
        StationProfile exact = stationRegistry.get(normalized);
        if (exact != null) return exact;

        // Match longest key contained in rawStationName (so "hamilton west" beats "hamilton")
        String bestKey = null;
        for (String key : stationRegistry.keySet()) {
            if (normalized.contains(key) && (bestKey == null || key.length() > bestKey.length())) {
                bestKey = key;
            }
        }
        if (bestKey != null) {
            return stationRegistry.get(bestKey);
        }
        return new StationProfile(rawStationName, "Greater Glasgow ScotRail Network", 25, 30, 2, false, 0, "B", "ScotRail regional / suburban stop");
    }

    public double[] resolveStationCoordinates(String stationName) {
        if (stationName == null || stationName.isBlank()) return null;
        String lower = stationName.toLowerCase(Locale.ROOT).trim();
        double[] exact = stationCoordinates.get(lower);
        if (exact != null) return exact;
        String bestKey = null;
        for (String key : stationCoordinates.keySet()) {
            if (lower.contains(key) && (bestKey == null || key.length() > bestKey.length())) {
                bestKey = key;
            }
        }
        if (bestKey != null) return stationCoordinates.get(bestKey);
        SubwayHub hub = subwayRegistry.get(lower);
        if (hub != null) return new double[]{hub.lat(), hub.lon()};
        for (Map.Entry<String, SubwayHub> e : subwayRegistry.entrySet()) {
            if (lower.contains(e.getKey()) || e.getKey().contains(lower)) {
                return new double[]{e.getValue().lat(), e.getValue().lon()};
            }
        }
        return null;
    }

    public Map<String, Object> lookupStationDetails(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) return null;
        String lower = rawQuery.toLowerCase(Locale.ROOT).trim();
        String cleaned = lower
            .replace("station", "")
            .replace("scotrail", "")
            .replace("train", "")
            .replace("p&r", "")
            .trim();
        if (cleaned.isBlank()) cleaned = lower;

        StationProfile matchedStation = null;
        boolean mentionsSubway = lower.contains("subway") || lower.contains("spt");
        if (!mentionsSubway) {
            matchedStation = stationRegistry.get(cleaned);
            if (matchedStation == null) {
                String bestKey = null;
                for (String key : stationRegistry.keySet()) {
                    if ((lower.contains(key) || key.contains(cleaned)) && (bestKey == null || key.length() > bestKey.length())) {
                        bestKey = key;
                    }
                }
                if (bestKey != null) {
                    matchedStation = stationRegistry.get(bestKey);
                }
            }
        }

        if (matchedStation != null) {
            String key = matchedStation.stationName().toLowerCase(Locale.ROOT);
            double[] coords = stationCoordinates.get(key);
            String parkingStatus = matchedStation.parkingStatus();

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("kind", "SCOTRAIL_STATION");
            out.put("stationName", matchedStation.stationName());
            out.put("corridor", matchedStation.corridor());
            if (coords != null && coords.length >= 2) {
                out.put("latitude", coords[0]);
                out.put("longitude", coords[1]);
                out.put("googleMapsUrl", String.format(Locale.ROOT, "https://www.google.com/maps/search/?api=1&query=%.4f,%.4f", coords[0], coords[1]));
            }
            out.put("fastestTrainToGlasgowCentralMins", matchedStation.fastestTrainToGlasgowCentralMins());
            out.put("averageTrainToGlasgowCentralMins", matchedStation.averageTrainToGlasgowCentralMins());
            out.put("trainsPerHourPeak", matchedStation.trainsPerHourPeak());
            out.put("parkingStatus", parkingStatus);
            out.put("freeParkAndRide", matchedStation.freeParkAndRide());
            out.put("parkAndRideSpaces", matchedStation.parkAndRideSpaces());
            out.put("parkingFeeSummary", matchedStation.parkingFeeSummary());
            out.put("parkingOperator", matchedStation.parkingOperator());
            out.put("parkingLocation", matchedStation.parkingLocation() != null ? matchedStation.parkingLocation() : "");
            out.put("stationFacilities", matchedStation.stationFacilities() != null ? matchedStation.stationFacilities() : "");
            out.put("parkingInfoUrl", matchedStation.parkingInfoUrl());
            out.put("accessibilityCategory", matchedStation.accessibilityCategory());
            out.put("accessibilityCategoryMeaning", describeAccessibilityCategory(matchedStation.accessibilityCategory()));
            out.put("accessibilityNotes", matchedStation.accessibilityNotes());

            if (!matchedStation.freeParkAndRide() && coords != null && coords.length >= 2) {
                List<Map.Entry<StationProfile, Double>> nearbyFree = new ArrayList<>();
                for (Map.Entry<String, double[]> e : stationCoordinates.entrySet()) {
                    StationProfile candidate = stationRegistry.get(e.getKey());
                    if (candidate == null || !candidate.freeParkAndRide()) continue;
                    double dist = roundOneDecimal(haversineMiles(coords[0], coords[1], e.getValue()[0], e.getValue()[1]));
                    nearbyFree.add(Map.entry(candidate, dist));
                }
                nearbyFree.sort(Comparator.comparingDouble(Map.Entry::getValue));
                List<Map<String, Object>> altList = new ArrayList<>();
                for (int i = 0; i < Math.min(3, nearbyFree.size()); i++) {
                    StationProfile alt = nearbyFree.get(i).getKey();
                    Map<String, Object> altMap = new LinkedHashMap<>();
                    altMap.put("stationName", alt.stationName());
                    altMap.put("distanceMiles", nearbyFree.get(i).getValue());
                    altMap.put("parkAndRideSpaces", alt.parkAndRideSpaces());
                    altMap.put("parkingLocation", alt.parkingLocation() != null ? alt.parkingLocation() : "");
                    altMap.put("accessibilityCategory", alt.accessibilityCategory());
                    altMap.put("fastestTrainMins", alt.fastestTrainToGlasgowCentralMins());
                    altList.add(altMap);
                }
                out.put("nearbyFreeParkAndRideStations", altList);
            }
            if (!matchedStation.freeParkAndRide() && matchedStation.parkAndRideSpaces() == 0) {
                if (matchedStation.nearestPaidParking() != null && !matchedStation.nearestPaidParking().isBlank()) {
                    out.put("nearestPaidParking", matchedStation.nearestPaidParking());
                }
                if (coords != null && coords.length >= 2) {
                    out.put("nearbyPaidCarParks", buildNearbyPaidCarParkList(coords[0], coords[1]));
                }
                out.put("googleMapsParkingSearchUrl", buildGoogleMapsParkingSearchUrl(matchedStation.stationName() + " Station Glasgow"));
            }
            return out;
        }

        SubwayHub matchedSubway = subwayRegistry.get(lower);
        if (matchedSubway == null) {
            String bestSubKey = null;
            for (String key : subwayRegistry.keySet()) {
                String shortKey = key.replaceAll("\\(.*?\\)", "").replace("subway", "").replace("p&r", "").replace("rail &", "").replace("hub", "").trim();
                if (lower.contains(key) || (!shortKey.isBlank() && lower.contains(shortKey)) || key.contains(cleaned)) {
                    if (bestSubKey == null || key.length() > bestSubKey.length()) {
                        bestSubKey = key;
                    }
                }
            }
            if (bestSubKey != null) {
                matchedSubway = subwayRegistry.get(bestSubKey);
            }
        }
        if (matchedSubway != null) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("kind", "SPT_SUBWAY");
            out.put("stationName", matchedSubway.name());
            out.put("latitude", matchedSubway.lat());
            out.put("longitude", matchedSubway.lon());
            out.put("googleMapsUrl", String.format(Locale.ROOT, "https://www.google.com/maps/search/?api=1&query=%.4f,%.4f", matchedSubway.lat(), matchedSubway.lon()));
            out.put("hasParkAndRide", matchedSubway.hasParkAndRide());
            out.put("parkAndRideSpaces", matchedSubway.prSpaces() != null ? matchedSubway.prSpaces() : 0);
            out.put("parkingFeeSummary", matchedSubway.parkingFeeSummary() != null && !matchedSubway.parkingFeeSummary().isBlank()
                ? matchedSubway.parkingFeeSummary()
                : (matchedSubway.hasParkAndRide() ? "Paid SPT Subway Park & Ride" : "No Subway car park"));
            out.put("parkingOperator", matchedSubway.parkingOperator() != null && !matchedSubway.parkingOperator().isBlank()
                ? matchedSubway.parkingOperator()
                : (matchedSubway.hasParkAndRide() ? "SPT" : "None"));
            out.put("parkingLocation", matchedSubway.parkingLocation() != null ? matchedSubway.parkingLocation() : "");
            out.put("stationFacilities", matchedSubway.stationFacilities() != null ? matchedSubway.stationFacilities() : "");
            out.put("parkingInfoUrl", matchedSubway.parkingInfoUrl() != null && !matchedSubway.parkingInfoUrl().isBlank()
                ? matchedSubway.parkingInfoUrl()
                : "https://www.spt.co.uk/travel-with-spt/subway/park-and-ride/");
            if (!matchedSubway.hasParkAndRide()) {
                String paidSummary = formatNearestPaidParkingSummary(matchedSubway.lat(), matchedSubway.lon());
                if (!paidSummary.isBlank()) {
                    out.put("nearestPaidParking", paidSummary);
                }
                out.put("nearbyPaidCarParks", buildNearbyPaidCarParkList(matchedSubway.lat(), matchedSubway.lon()));
                out.put("googleMapsParkingSearchUrl", buildGoogleMapsParkingSearchUrl(matchedSubway.name() + " Glasgow"));
            }
            return out;
        }
        return null;
    }

    private List<Map<String, Object>> buildNearbyPaidCarParkList(double lat, double lon) {
        List<Map<String, Object>> paidList = new ArrayList<>();
        for (Map.Entry<PublicPaidCarPark, Double> e : findNearestPaidCarParks(lat, lon, 3)) {
            PublicPaidCarPark cp = e.getKey();
            Map<String, Object> cpMap = new LinkedHashMap<>();
            cpMap.put("name", cp.name());
            cpMap.put("operator", cp.operator());
            cpMap.put("distanceMiles", e.getValue());
            cpMap.put("address", cp.address());
            cpMap.put("spaces", cp.spaces());
            cpMap.put("feeSummary", cp.feeSummary());
            cpMap.put("notes", cp.notes());
            paidList.add(cpMap);
        }
        return paidList;
    }

    private static String buildGoogleMapsParkingSearchUrl(String queryTarget) {
        return "https://www.google.com/maps/search/?api=1&query=" + URLEncoder.encode("paid parking near " + queryTarget, StandardCharsets.UTF_8);
    }

    private static String describeAccessibilityCategory(String cat) {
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

    public double[] resolveCenterCoordinates(String centerLocation) {
        if (centerLocation == null || centerLocation.isBlank()) {
            return new double[]{GLASGOW_CENTRAL_LAT, GLASGOW_CENTRAL_LON};
        }
        String lower = centerLocation.toLowerCase().trim();
        double[] exact = centerLocationCoordinates.get(lower);
        if (exact != null) return exact;

        // Match longest key contained in centerLocation (so "hamilton west" beats "hamilton")
        String bestKey = null;
        for (String key : centerLocationCoordinates.keySet()) {
            if (lower.contains(key) && (bestKey == null || key.length() > bestKey.length())) {
                bestKey = key;
            }
        }
        if (bestKey != null) {
            return centerLocationCoordinates.get(bestKey);
        }
        return new double[]{GLASGOW_CENTRAL_LAT, GLASGOW_CENTRAL_LON};
    }

    public double[] resolvePropertyCoordinates(IndexedPropertyEntity entity) {
        double propLat = entity.getLatitude();
        double propLon = entity.getLongitude();
        if (propLat != 0.0 && propLon != 0.0) {
            return new double[]{propLat, propLon};
        }
        String stKey = entity.getNearestStationName() == null ? "" : entity.getNearestStationName().toLowerCase();
        double[] stCoords = stationCoordinates.get(stKey);
        if (stCoords != null) {
            return stCoords;
        }
        for (Map.Entry<String, double[]> entry : stationCoordinates.entrySet()) {
            if (stKey.contains(entry.getKey())) {
                return entry.getValue();
            }
        }
        return new double[]{0.0, 0.0};
    }

    public double calculateDistanceFromCenterMiles(String centerLocation, IndexedPropertyEntity entity) {
        double[] centerCoords = resolveCenterCoordinates(centerLocation);
        double[] propCoords = resolvePropertyCoordinates(entity);
        if (propCoords[0] == 0.0 || propCoords[1] == 0.0) {
            return 999.0;
        }
        return roundOneDecimal(haversineMiles(centerCoords[0], centerCoords[1], propCoords[0], propCoords[1]));
    }

    public double calculateDistanceFromCenterMiles(String centerLocation, double lat, double lon) {
        if (lat == 0.0 || lon == 0.0) {
            return 999.0;
        }
        double[] centerCoords = resolveCenterCoordinates(centerLocation);
        return roundOneDecimal(haversineMiles(centerCoords[0], centerCoords[1], lat, lon));
    }

    /**
     * Evaluates Train (~115 ScotRail stations), Subway (all 15 SPT Subway stations + Rail/Subway interchanges),
     * and Bus (OpenStreetMap Overpass / UK NaPTAN stops & routes) to the user's target station or location.
     */
    public TransitEvaluation evaluateBestPublicTransport(
            IndexedPropertyEntity entity,
            StationProfile nearestRail,
            String targetLocation,
            List<String> allowedModes) {

        String targetLabel = (targetLocation == null || targetLocation.isBlank())
            ? "Glasgow Central"
            : targetLocation.trim();
        String targetLower = targetLabel.toLowerCase();

        double[] propCoords = resolvePropertyCoordinates(entity);
        double[] targetCoords = resolveCenterCoordinates(targetLabel);
        double distToTargetMiles = roundOneDecimal(haversineMiles(propCoords[0], propCoords[1], targetCoords[0], targetCoords[1]));

        boolean allowTrain = allowedModes == null || allowedModes.isEmpty()
            || allowedModes.stream().anyMatch(m -> m.equalsIgnoreCase("Train"));
        boolean allowSubway = allowedModes == null || allowedModes.isEmpty()
            || allowedModes.stream().anyMatch(m -> m.equalsIgnoreCase("Subway"));
        boolean allowBus = allowedModes == null || allowedModes.isEmpty()
            || allowedModes.stream().anyMatch(m -> m.equalsIgnoreCase("Bus"));

        // Evaluate optimal ScotRail candidate station within driving / P&R radius (~3.5 mi), not merely the closest halt
        EvaluatedTrain evaluatedTrain = evaluateTrainOption(entity, nearestRail, targetLabel, targetLower, targetCoords);
        StationProfile bestStation = evaluatedTrain.bestStation();
        double bestStationDist = evaluatedTrain.distanceToStationMiles();

        List<ModeOption> options = new ArrayList<>();

        if (allowTrain) {
            options.add(evaluatedTrain.modeOption());
        }
        if (allowSubway) {
            options.add(evaluateSubwayOption(entity, bestStation, bestStationDist, propCoords, targetLabel, targetLower, targetCoords));
        }
        if (allowBus) {
            options.add(evaluateBusOption(entity, propCoords, targetLabel, targetLower, distToTargetMiles));
        }
        if (options.isEmpty()) {
            options.add(evaluatedTrain.modeOption());
        }

        options.sort(Comparator.comparingDouble(ModeOption::effectiveGeneralizedMins));
        ModeOption best = options.get(0);

        List<String> altSummaries = new ArrayList<>();
        for (int i = 1; i < options.size(); i++) {
            ModeOption alt = options.get(i);
            altSummaries.add(modeIcon(alt.mode()) + " " + alt.mode() + ": " + alt.doorToTargetMins() + "m (" + alt.servicesPerHourPeak() + "/hr)");
        }
        String altText = altSummaries.isEmpty() ? "Single mode filter active" : String.join(" • ", altSummaries);

        return new TransitEvaluation(
            targetLabel,
            distToTargetMiles,
            best.mode(),
            best.stopName(),
            best.inVehicleMins(),
            best.doorToTargetMins(),
            best.servicesPerHourPeak(),
            best.frequencyLabel(),
            best.routeSummary(),
            altText,
            options,
            bestStation,
            bestStationDist
        );
    }

    public List<StationDist> findNearbyCandidateStations(double lat, double lon, double maxRadiusMiles, int maxCount) {
        if (lat == 0.0 || lon == 0.0) {
            return List.of();
        }
        List<StationDist> allByDist = new ArrayList<>();
        for (Map.Entry<String, double[]> entry : stationCoordinates.entrySet()) {
            double[] c = entry.getValue();
            double d = roundOneDecimal(Math.max(0.1, haversineMiles(lat, lon, c[0], c[1])));
            StationProfile profile = stationRegistry.get(entry.getKey());
            if (profile != null) {
                allByDist.add(new StationDist(profile, d));
            }
        }
        allByDist.sort(Comparator.comparingDouble(StationDist::distMiles));
        if (allByDist.isEmpty()) {
            return List.of();
        }

        List<StationDist> candidates = new ArrayList<>();
        candidates.add(allByDist.get(0));
        for (int i = 1; i < allByDist.size() && candidates.size() < maxCount; i++) {
            StationDist sd = allByDist.get(i);
            if (sd.distMiles() <= maxRadiusMiles) {
                candidates.add(sd);
            }
        }
        return candidates;
    }

    public boolean hasNearbyFreeParkingStation(IndexedPropertyEntity entity, double maxMiles) {
        double[] coords = resolvePropertyCoordinates(entity);
        if (coords[0] == 0.0 || coords[1] == 0.0) return false;
        for (Map.Entry<String, double[]> entry : stationCoordinates.entrySet()) {
            double[] c = entry.getValue();
            double d = haversineMiles(coords[0], coords[1], c[0], c[1]);
            if (d <= maxMiles) {
                StationProfile p = stationRegistry.get(entry.getKey());
                if (p != null && p.freeParkAndRide()) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean hasNearbyCategoryAStation(IndexedPropertyEntity entity, double maxMiles) {
        double[] coords = resolvePropertyCoordinates(entity);
        if (coords[0] == 0.0 || coords[1] == 0.0) return false;
        for (Map.Entry<String, double[]> entry : stationCoordinates.entrySet()) {
            double[] c = entry.getValue();
            double d = haversineMiles(coords[0], coords[1], c[0], c[1]);
            if (d <= maxMiles) {
                StationProfile p = stationRegistry.get(entry.getKey());
                if (p != null && "A".equalsIgnoreCase(p.accessibilityCategory())) {
                    return true;
                }
            }
        }
        return false;
    }

    public EvaluatedTrain evaluateTrainOption(
            IndexedPropertyEntity entity,
            StationProfile fallbackRail,
            String targetLabel,
            String targetLower,
            double[] targetCoords) {

        double[] propCoords = resolvePropertyCoordinates(entity);
        List<StationDist> candidates = findNearbyCandidateStations(propCoords[0], propCoords[1], 3.5, 3);
        if (candidates.isEmpty()) {
            double fallbackDist = entity.getDistanceToStationMiles() > 0 ? entity.getDistanceToStationMiles() : 0.7;
            StationProfile st = fallbackRail != null ? fallbackRail : resolveStation(entity.getNearestStationName());
            candidates = List.of(new StationDist(st, fallbackDist));
        }

        List<EvaluatedTrain> evaluated = new ArrayList<>();
        for (StationDist cd : candidates) {
            ModeOption opt = evaluateSingleStationTrainOption(cd.station(), cd.distMiles(), targetLabel, targetLower, targetCoords);
            evaluated.add(new EvaluatedTrain(opt, cd.station(), cd.distMiles()));
        }

        // Select the station that yields the fastest & most frequent journey (lowest effective generalized commute minutes)
        evaluated.sort(Comparator
            .comparingDouble((EvaluatedTrain t) -> t.modeOption().effectiveGeneralizedMins())
            .thenComparingInt(t -> t.modeOption().doorToTargetMins())
            .thenComparing(t -> !t.bestStation().freeParkAndRide())
            .thenComparingDouble(EvaluatedTrain::distanceToStationMiles)
        );

        return evaluated.get(0);
    }

    public ModeOption evaluateSingleStationTrainOption(
            StationProfile railStation,
            double distToStation,
            String targetLabel,
            String targetLower,
            double[] targetCoords) {

        int accessMins;
        String accessDesc;
        if (distToStation <= 0.65) {
            // Walkable station access (~3.1 mph with 1.22x street factor + 2m platform entry)
            accessMins = Math.max(3, (int) Math.round(distToStation * 1.22 * 19.0) + 2);
            accessDesc = accessMins + "m walk";
        } else {
            // Car / drop-off / Park & Ride access (~2.8 mins/mile + 3m park & platform entry)
            accessMins = (int) Math.ceil(distToStation * 2.8) + 3;
            accessDesc = accessMins + "m drive";
        }

        String originKey = railStation.stationName().toLowerCase();
        boolean isQueenStLine = Boolean.TRUE.equals(stationTerminatesQueenStHigh.get(originKey))
            || "NORTH_CLYDE".equals(stationCorridorGroup.get(originKey));
        String cityHubName = Boolean.TRUE.equals(stationTerminatesQueenStHigh.get(originKey))
            ? "Glasgow Queen Street"
            : "Glasgow Central";

        // Also find nearest ScotRail station to the target destination so station-to-station timetable differences work for all 115 stations!
        NearestStationMatch targetRailMatch = resolveNearestStation(targetCoords[0], targetCoords[1], targetLabel);
        StationProfile targetStation = targetRailMatch.station();
        String targetStationKey = targetStation.stationName().toLowerCase();
        double targetEgressMiles = targetRailMatch.distanceToStationMiles();
        int targetEgressMins = targetEgressMiles <= 0.35 ? 2 : (int) Math.ceil(targetEgressMiles * 15.0);

        boolean targetIsCentral = targetLower.contains("glasgow central") || targetLower.equals("glasgow") || targetLower.contains("st enoch") || targetLower.contains("argyle");
        boolean targetIsQueenSt = targetLower.contains("queen street") || targetLower.contains("buchanan");

        int trainMins;
        int freq = railStation.trainsPerHourPeak();
        String routeDesc;

        if (originKey.equals(targetStationKey) && targetEgressMiles <= 1.2) {
            trainMins = 0;
            freq = Math.max(freq, 6);
            routeDesc = String.format("🚆 Local station %s (%s, %.1f mi)", railStation.stationName(), accessDesc, distToStation);
            targetEgressMins = 0;
        } else if (targetIsCentral) {
            int hubTransfer = Boolean.TRUE.equals(stationTerminatesQueenStHigh.get(originKey)) ? 6 : 0; // Queen St -> Central walk/link
            trainMins = railStation.fastestTrainToGlasgowCentralMins() + hubTransfer;
            targetEgressMins = 0;
            routeDesc = String.format("🚆 ScotRail %s → Glasgow Central (%dm train + %s, %d/hr peak)",
                railStation.stationName(), trainMins, accessDesc, freq);
        } else if (targetIsQueenSt) {
            int hubTransfer = isQueenStLine ? 0 : 6; // Central -> Queen St walk/Subway
            trainMins = railStation.fastestTrainToGlasgowCentralMins() + hubTransfer;
            targetEgressMins = 0;
            routeDesc = String.format("🚆 ScotRail %s → Glasgow Queen St (%dm rail + %s, %d/hr peak)",
                railStation.stationName(), trainMins, accessDesc, freq);
        } else if (sameRailCorridor(originKey, targetStationKey)) {
            // Direct intra-corridor ScotRail timetable difference!
            trainMins = Math.max(3, Math.abs(railStation.fastestTrainToGlasgowCentralMins() - targetStation.fastestTrainToGlasgowCentralMins()) + 1);
            freq = Math.min(railStation.trainsPerHourPeak(), Math.max(2, targetStation.trainsPerHourPeak()));
            routeDesc = String.format("🚆 Direct ScotRail %s → %s (%dm train + %s, %d/hr peak)",
                railStation.stationName(), targetStation.stationName(), trainMins, accessDesc, freq);
        } else {
            // Cross-city rail interchange via Glasgow Central / Queen Street / Partick
            int interchangeBuffer = (Boolean.TRUE.equals(stationTerminatesQueenStHigh.get(originKey))
                != Boolean.TRUE.equals(stationTerminatesQueenStHigh.get(targetStationKey))) ? 10 : 6;
            trainMins = railStation.fastestTrainToGlasgowCentralMins() + interchangeBuffer + targetStation.fastestTrainToGlasgowCentralMins();
            freq = Math.max(2, Math.min(railStation.trainsPerHourPeak(), targetStation.trainsPerHourPeak()));
            routeDesc = String.format("🚆 ScotRail %s → %s → %s (%dm rail incl. change, %d/hr)",
                railStation.stationName(), cityHubName, targetStation.stationName(), trainMins, freq);
        }

        int totalDoorMins = accessMins + trainMins + targetEgressMins;
        double effective = totalDoorMins + (30.0 / Math.max(1, freq));
        return new ModeOption(
            "Train",
            railStation.stationName() + " ScotRail (" + distToStation + " mi)",
            trainMins,
            totalDoorMins,
            freq,
            formatFrequency(freq),
            routeDesc,
            effective
        );
    }

    private ModeOption evaluateSubwayOption(
            IndexedPropertyEntity entity,
            StationProfile nearestRail,
            double bestStationDist,
            double[] propCoords,
            String targetLabel,
            String targetLower,
            double[] targetCoords) {

        SubwayHub nearestOriginSubway = null;
        double distPropToSubway = Double.MAX_VALUE;
        for (SubwayHub hub : subwayRegistry.values()) {
            double d = haversineMiles(propCoords[0], propCoords[1], hub.lat(), hub.lon());
            if (d < distPropToSubway) {
                distPropToSubway = d;
                nearestOriginSubway = hub;
            }
        }

        SubwayHub nearestTargetSubway = null;
        double distTargetToSubway = Double.MAX_VALUE;
        for (SubwayHub hub : subwayRegistry.values()) {
            double d = haversineMiles(targetCoords[0], targetCoords[1], hub.lat(), hub.lon());
            if (d < distTargetToSubway) {
                distTargetToSubway = d;
                nearestTargetSubway = hub;
            }
        }

        if (nearestOriginSubway == null || nearestTargetSubway == null) {
            return null;
        }

        int subwayFreq = 15; // SPT Glasgow Subway runs every 4 minutes at peak (15 services/hr)
        int hopDiff = Math.abs(nearestOriginSubway.circleIndex() - nearestTargetSubway.circleIndex());
        int shortestHops = Math.min(hopDiff, 15 - hopDiff); // Inner vs Outer Circle
        int circleRideMins = shortestHops == 0 ? 2 : Math.max(3, (int) Math.round(shortestHops * 1.6) + 2);
        int targetEgressMins = distTargetToSubway <= 0.4 ? 2 : (int) Math.ceil(distTargetToSubway * 16.0);

        // Option A: Walk or Park & Ride directly to nearest SPT Subway station
        int accessSubwayMins = distPropToSubway <= 0.7
            ? Math.max(2, (int) Math.round(distPropToSubway * 1.22 * 19.0) + 2)
            : (int) Math.ceil(distPropToSubway * 3.1) + 4;
        int directSubwayDoorMins = accessSubwayMins + circleRideMins + targetEgressMins;

        // Option B: ScotRail into Partick / St Enoch / Buchanan St + SPT Subway transfer
        String originRailKey = nearestRail != null && nearestRail.stationName() != null
            ? nearestRail.stationName().toLowerCase(Locale.ROOT)
            : "";
        SubwayHub interchangeHub = "NORTH_CLYDE".equals(stationCorridorGroup.get(originRailKey))
            ? subwayRegistry.get("partick rail & subway hub")
            : (Boolean.TRUE.equals(stationTerminatesQueenStHigh.get(originRailKey))
                ? subwayRegistry.get("buchanan street subway")
                : subwayRegistry.get("st enoch subway"));
        if (interchangeHub == null) {
            interchangeHub = nearestOriginSubway;
        }

        int interchangeHops = Math.abs(interchangeHub.circleIndex() - nearestTargetSubway.circleIndex());
        int shortestInterchangeHops = Math.min(interchangeHops, 15 - interchangeHops);
        int subwayLegFromRail = shortestInterchangeHops == 0 ? 0 : Math.max(3, (int) Math.round(shortestInterchangeHops * 1.6) + 2);

        double railDist = bestStationDist > 0 ? bestStationDist : entity.getDistanceToStationMiles();
        int railAccessMins = railDist <= 0.65
            ? Math.max(3, (int) Math.round(railDist * 1.22 * 19.0) + 2)
            : (int) Math.ceil(railDist * 2.8) + 3;
        int railPlusSubwayRide = nearestRail.fastestTrainToGlasgowCentralMins() + 4 + subwayLegFromRail;
        int railPlusSubwayDoorMins = railAccessMins + railPlusSubwayRide + targetEgressMins;

        if (distTargetToSubway <= 2.2 && subwayLegFromRail > 0 && railPlusSubwayDoorMins < directSubwayDoorMins && distPropToSubway > 2.5) {
            int combinedFreq = Math.min(subwayFreq, Math.max(1, nearestRail.trainsPerHourPeak()));
            double effective = railPlusSubwayDoorMins + (30.0 / combinedFreq) - 1.0;
            return new ModeOption(
                "Train + Subway",
                nearestRail.stationName() + " → " + nearestTargetSubway.name(),
                railPlusSubwayRide,
                railPlusSubwayDoorMins,
                combinedFreq,
                "ScotRail (" + nearestRail.trainsPerHourPeak() + "/hr) + Subway (15/hr)",
                String.format("🚆+🚇 ScotRail %s → %s → %s (%dm total, %d/hr peak)",
                    nearestRail.stationName(), interchangeHub.name().replace(" Subway", ""), nearestTargetSubway.name(), railPlusSubwayDoorMins, combinedFreq),
                effective
            );
        }

        double effective = directSubwayDoorMins + (30.0 / subwayFreq);
        return new ModeOption(
            "Subway",
            nearestOriginSubway.name() + " (" + roundOneDecimal(distPropToSubway) + " mi)",
            circleRideMins,
            directSubwayDoorMins,
            subwayFreq,
            "Every 4 mins (15/hr)",
            String.format("🚇 SPT Subway %s → %s (%dm circle ride, %d stops, 15/hr peak)",
                nearestOriginSubway.name(), nearestTargetSubway.name(), circleRideMins, shortestHops),
            effective
        );
    }

    private ModeOption evaluateBusOption(
            IndexedPropertyEntity entity,
            double[] propCoords,
            String targetLabel,
            String targetLower,
            double distToTargetMiles) {

        String addrLower = (entity.getAddress() + " " + entity.getNearestStationName()).toLowerCase();
        String fallbackCorridor = resolveBusCorridorName(addrLower, targetLower);

        OsmOverpassTransitClient.NearbyBusTransitInfo osmBus;
        if (entity.getNearestBusStopName() != null && !entity.getNearestBusStopName().isBlank()) {
            List<String> routes = (entity.getBusRouteRefs() == null || entity.getBusRouteRefs().isBlank())
                ? List.of()
                : Arrays.stream(entity.getBusRouteRefs().split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            osmBus = new OsmOverpassTransitClient.NearbyBusTransitInfo(
                Boolean.TRUE.equals(entity.getBusOsmVerified()),
                entity.getNearestBusStopName(),
                entity.getDistanceToBusStopMiles() == null ? 0.2 : entity.getDistanceToBusStopMiles(),
                entity.getWalkToBusStopMins() == null ? 4 : entity.getWalkToBusStopMins(),
                2,
                routes,
                entity.getBusPrimaryOperator() == null ? fallbackCorridor : entity.getBusPrimaryOperator(),
                entity.getBusFrequencyPeakPerHour() == null ? 6 : entity.getBusFrequencyPeakPerHour()
            );
        } else {
            // Pure in-memory cache or deterministic corridor fallback — zero network calls during ranking!
            osmBus = osmTransitClient.lookupCachedOrFallback(
                propCoords[0], propCoords[1], distToTargetMiles, fallbackCorridor
            );
        }

        int busFreq = osmBus.estimatedPeakBusesPerHour();
        int walkMins = osmBus.walkToStopMins();
        int inBusMins = Math.max(6, (int) Math.round(distToTargetMiles * 3.3) + 5);
        int doorToTargetMins = walkMins + inBusMins;

        String routeBadge;
        if (!osmBus.routeRefs().isEmpty()) {
            List<String> topRoutes = osmBus.routeRefs().subList(0, Math.min(4, osmBus.routeRefs().size()));
            routeBadge = osmBus.primaryOperator() + " Routes " + String.join("/", topRoutes);
        } else {
            routeBadge = osmBus.primaryOperator();
        }

        String stopDisplay = osmBus.nearestStopName() + " (" + osmBus.nearestStopDistanceMiles() + " mi, " + walkMins + "m walk)";
        String osmTag = osmBus.osmVerified() ? " [NaPTAN/OSM]" : "";
        String routeDesc = String.format("🚌 %s from %s → %s (%dm bus + %dm walk, %d/hr)%s",
            routeBadge, osmBus.nearestStopName(), targetLabel, inBusMins, walkMins, busFreq, osmTag);

        double effective = doorToTargetMins + (30.0 / Math.max(1, busFreq));
        return new ModeOption(
            "Bus",
            stopDisplay,
            inBusMins,
            doorToTargetMins,
            busFreq,
            formatFrequency(busFreq),
            routeDesc,
            effective
        );
    }

    /**
     * Resolves bus transit stop and corridor data at index time.
     * Stored on the entity so future ranking passes are 100% pure in-memory.
     */
    public void resolveAndPopulateBusInfo(IndexedPropertyEntity entity) {
        if (entity.getLatitude() == 0.0 || entity.getLongitude() == 0.0) return;
        String addrLower = (entity.getAddress() + " " + entity.getNearestStationName()).toLowerCase();
        String fallbackCorridor = resolveBusCorridorName(addrLower, "glasgow central");
        OsmOverpassTransitClient.NearbyBusTransitInfo bus = osmTransitClient.lookupNearbyBusStops(
            entity.getLatitude(), entity.getLongitude(), entity.getDistanceFromGlasgowCentralMiles(), fallbackCorridor
        );
        if (bus != null) {
            entity.setNearestBusStopName(bus.nearestStopName());
            entity.setDistanceToBusStopMiles(bus.nearestStopDistanceMiles());
            entity.setWalkToBusStopMins(bus.walkToStopMins());
            entity.setBusFrequencyPeakPerHour(bus.estimatedPeakBusesPerHour());
            entity.setBusRouteRefs(bus.routeRefs() != null ? String.join(", ", bus.routeRefs()) : "");
            entity.setBusPrimaryOperator(bus.primaryOperator());
            entity.setBusOsmVerified(bus.osmVerified());
        }
    }

    private boolean sameRailCorridor(String originKey, String targetStationKey) {
        String g1 = stationCorridorGroup.get(originKey);
        String g2 = stationCorridorGroup.get(targetStationKey);
        return g1 != null && g1.equals(g2);
    }

    private String resolveBusCorridorName(String addrLower, String targetLower) {
        if (addrLower.contains("uddingston") || addrLower.contains("bothwell") || addrLower.contains("bellshill") || addrLower.contains("motherwell") || targetLower.contains("motherwell")) {
            return "First X11 / 240";
        }
        if (addrLower.contains("cambuslang") || addrLower.contains("rutherglen") || addrLower.contains("blantyre") || addrLower.contains("hamilton")) {
            return "First 267 / 18";
        }
        if (addrLower.contains("east kilbride") || addrLower.contains("hairmyres") || targetLower.contains("east kilbride")) {
            return "First 18 / 201";
        }
        if (addrLower.contains("giffnock") || addrLower.contains("newton mearns") || addrLower.contains("clarkston") || addrLower.contains("whitecraigs")) {
            return "First 38 / 4A";
        }
        if (addrLower.contains("bearsden") || addrLower.contains("milngavie")) {
            return "First 60 / 60A";
        }
        if (addrLower.contains("dumbarton") || addrLower.contains("cardross") || addrLower.contains("dalmuir") || addrLower.contains("clydebank")) {
            return "First 1 / 1A / 206";
        }
        if (addrLower.contains("paisley") || addrLower.contains("renfrew") || addrLower.contains("johnstone") || addrLower.contains("glengarnock") || addrLower.contains("beith")) {
            return "McGill's 38 / X23";
        }
        if (addrLower.contains("finnieston") || addrLower.contains("partick") || addrLower.contains("kelvin")) {
            return "First 2 / 3 / 77";
        }
        return "First Glasgow Express";
    }

    private String formatFrequency(int perHour) {
        if (perHour <= 0) return "Hourly";
        int mins = Math.max(3, Math.round(60.0f / perHour));
        return "Every " + mins + "m (" + perHour + "/hr)";
    }

    private String modeIcon(String mode) {
        if (mode == null) return "🚆";
        if (mode.contains("Train") && mode.contains("Subway")) return "🚆+🚇";
        if (mode.equalsIgnoreCase("Subway")) return "🚇";
        if (mode.equalsIgnoreCase("Bus")) return "🚌";
        return "🚆";
    }

    public NearestStationMatch resolveNearestStation(double lat, double lon, String addressFallback) {
        if (lat == 0.0 || lon == 0.0) {
            StationProfile fallback = resolveStation(addressFallback);
            return new NearestStationMatch(fallback, 0.7, 7.5);
        }
        double distFromCentral = roundOneDecimal(haversineMiles(GLASGOW_CENTRAL_LAT, GLASGOW_CENTRAL_LON, lat, lon));
        StationProfile bestStation = null;
        double bestDist = Double.MAX_VALUE;

        for (Map.Entry<String, double[]> entry : stationCoordinates.entrySet()) {
            double[] coords = entry.getValue();
            double d = haversineMiles(lat, lon, coords[0], coords[1]);
            if (d < bestDist) {
                bestDist = d;
                bestStation = stationRegistry.get(entry.getKey());
            }
        }
        if (bestStation == null) {
            bestStation = resolveStation(addressFallback);
            bestDist = 0.8;
        }
        return new NearestStationMatch(bestStation, roundOneDecimal(Math.max(0.1, bestDist)), distFromCentral);
    }

    public static double haversineMiles(double lat1, double lon1, double lat2, double lon2) {
        double rMiles = 3958.8;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return rMiles * c;
    }

    private static double roundOneDecimal(double val) {
        return Math.round(val * 10.0) / 10.0;
    }

    public int calculateDoorToCentralMins(double distanceToStationMiles, StationProfile station) {
        int accessMins = distanceToStationMiles <= 0.65
            ? Math.max(3, (int) Math.round(distanceToStationMiles * 1.22 * 19.0) + 2)
            : (int) Math.ceil(distanceToStationMiles * 2.8) + 3;
        return accessMins + station.fastestTrainToGlasgowCentralMins();
    }

    /**
     * Builds a 100% tool-grounded multi-modal transit dossier for a single property to feed into the local Ollama LLM.
     * Combines the top 3 nearest ScotRail stations (~120-station registry), top 2 SPT Subway hubs (15-station loop),
     * OpenStreetMap Overpass / UK NaPTAN bus stops & routes, and transport sentences from the estate-agent listing.
     */
    public String buildGroundedCommuteDossier(
            IndexedPropertyEntity entity,
            String targetLocation,
            List<String> allowedModes) {

        String targetLabel = (targetLocation == null || targetLocation.isBlank()) ? "Glasgow Central" : targetLocation.trim();
        double[] propCoords = resolvePropertyCoordinates(entity);
        double[] targetCoords = resolveCenterCoordinates(targetLabel);
        double distToTarget = roundOneDecimal(haversineMiles(propCoords[0], propCoords[1], targetCoords[0], targetCoords[1]));

        StringBuilder sb = new StringBuilder();
        sb.append("PROPERTY: ").append(entity.getTitle()).append(" (").append(entity.getAddress()).append(")\n");
        sb.append(String.format(Locale.ROOT, "COORDINATES: (%.4f, %.4f) | TARGET DESTINATION: %s (%.1f miles straight-line)\n\n",
            propCoords[0], propCoords[1], targetLabel, distToTarget));

        // 1. Top 3 Nearest ScotRail Stations
        List<StationDist> nearbyStations = findNearbyCandidateStations(propCoords[0], propCoords[1], 3.5, 3);
        if (nearbyStations.isEmpty()) {
            StationProfile fallback = resolveStation(entity.getNearestStationName());
            nearbyStations = List.of(new StationDist(fallback, entity.getDistanceToStationMiles() > 0 ? entity.getDistanceToStationMiles() : 0.7));
        }

        sb.append("1. TOP 3 NEAREST SCOTRAIL STATIONS (VERIFIED TIMETABLE & ACCESSIBILITY DATA):\n");
        for (int i = 0; i < Math.min(3, nearbyStations.size()); i++) {
            StationDist sd = nearbyStations.get(i);
            StationProfile st = sd.station();

            ModeOption railOpt = evaluateSingleStationTrainOption(st, sd.distMiles(), targetLabel, targetLabel.toLowerCase(), targetCoords);
            String accessMode = sd.distMiles() <= 0.65 ? "Walkable" : "Drive / Park & Ride";
            String parkingInfo = st.freeParkAndRide()
                ? ("Free Park & Ride (" + st.parkAndRideSpaces() + " spaces)")
                : (st.parkAndRideSpaces() > 0
                    ? "Paid parking (" + st.parkAndRideSpaces() + " spaces — " + st.parkingFeeSummary() + ")"
                    : (st.parkingFeeSummary() != null && !st.parkingFeeSummary().isBlank() ? st.parkingFeeSummary() : "Street/No station car park"));

            String locationPart = (st.parkingLocation() != null && !st.parkingLocation().isBlank())
                ? " | Location: " + st.parkingLocation()
                : "";
            String facilitiesPart = (st.stationFacilities() != null && !st.stationFacilities().isBlank())
                ? " | Details: " + st.stationFacilities()
                : "";
            String paidParkingPart = (st.nearestPaidParking() != null && !st.nearestPaidParking().isBlank())
                ? " | Nearest Paid Parking: " + st.nearestPaidParking()
                : "";

            sb.append(String.format(Locale.ROOT,
                "   - Option #%d: %s Station (%.1f mi — %s) | Line: %s | Route to %s: %d mins door-to-target (%d mins on train, %s peak) | Parking: %s | Step-Free ORR Category %s (%s)%s%s%s\n",
                i + 1, st.stationName(), sd.distMiles(), accessMode, st.corridor(), targetLabel,
                railOpt.doorToTargetMins(), railOpt.inVehicleMins(), railOpt.frequencyLabel(),
                parkingInfo, st.accessibilityCategory(), st.accessibilityNotes(),
                locationPart, facilitiesPart, paidParkingPart
            ));
        }

        // 2. SPT Glasgow Subway & Rail+Subway Interchange
        StationProfile closestRail = nearbyStations.isEmpty() ? resolveStation(entity.getNearestStationName()) : nearbyStations.get(0).station();
        double closestRailDist = nearbyStations.isEmpty() ? entity.getDistanceToStationMiles() : nearbyStations.get(0).distMiles();
        ModeOption subwayOpt = evaluateSubwayOption(entity, closestRail, closestRailDist, propCoords, targetLabel, targetLabel.toLowerCase(), targetCoords);
        sb.append("\n2. SPT GLASGOW SUBWAY / RAIL+SUBWAY OPTION:\n");
        sb.append(String.format(Locale.ROOT,
            "   - Mode: %s | Stop: %s | Door-to-%s: %d mins (%d mins in-vehicle) | Frequency: %s | Summary: %s\n",
            subwayOpt.mode(), subwayOpt.stopName(), targetLabel, subwayOpt.doorToTargetMins(),
            subwayOpt.inVehicleMins(), subwayOpt.frequencyLabel(), subwayOpt.routeSummary()
        ));

        // 3. OpenStreetMap Overpass / UK NaPTAN Bus Stops & Routes
        String addrLower = (entity.getAddress() + " " + closestRail.stationName()).toLowerCase();
        OsmOverpassTransitClient.NearbyBusTransitInfo osmBus = osmTransitClient.lookupNearbyBusStops(
            propCoords[0], propCoords[1], distToTarget, resolveBusCorridorName(addrLower, targetLabel.toLowerCase())
        );
        ModeOption busOpt = evaluateBusOption(entity, propCoords, targetLabel, targetLabel.toLowerCase(), distToTarget);
        sb.append("\n3. NEARBY BUS STOPS & ROUTES (OPENSTREETMAP / UK NAPTAN):\n");
        sb.append(String.format(Locale.ROOT,
            "   - Nearest Stop: %s (%.2f mi street walk, ~%d mins walk) | Stops within 650m: %d | Operator: %s | Active Route Numbers: %s | Estimated Door-to-%s: %d mins (%s) | OSM Verified: %s\n",
            osmBus.nearestStopName(), osmBus.nearestStopDistanceMiles(), osmBus.walkToStopMins(),
            osmBus.stopsWithin600m(), osmBus.primaryOperator(),
            osmBus.routeRefs().isEmpty() ? "(corridor routes)" : String.join(", ", osmBus.routeRefs()),
            targetLabel, busOpt.doorToTargetMins(), busOpt.frequencyLabel(), osmBus.osmVerified() ? "Yes" : "Corridor Estimate"
        ));

        // 4. Estate-Agent Listing Transport Clues
        List<String> agentTransportSentences = extractTransportMentions(entity.getRawDescription());
        sb.append("\n4. ESTATE AGENT LISTING TRANSPORT & LOCATION MENTIONS:\n");
        if (agentTransportSentences.isEmpty()) {
            sb.append("   - No explicit rail/bus sentences mentioned in estate agent text.\n");
        } else {
            for (String s : agentTransportSentences) {
                sb.append("   - \"").append(s).append("\"\n");
            }
        }

        // 5. Overall Best Evaluated Mode for User's Active Mode Filter
        TransitEvaluation bestEval = evaluateBestPublicTransport(entity, closestRail, targetLabel, allowedModes);
        sb.append("\n5. ENGINE SELECTED BEST MODE (ALLOWED MODES: ").append(allowedModes).append("):\n");
        sb.append("   - Winner: ").append(bestEval.bestTransitMode()).append(" -> ").append(bestEval.transitRouteSummary())
          .append(" (").append(bestEval.doorToTargetMins()).append(" mins total, ").append(bestEval.frequencyLabel()).append(")\n");

        return sb.toString();
    }

    private List<String> extractTransportMentions(String description) {
        if (description == null || description.isBlank()) return List.of();
        String[] sentences = description.split("(?<=[.!?\\n])\\s+");
        List<String> matches = new ArrayList<>();
        List<String> keywords = List.of(
            "station", "train", "rail", "bus", "subway", "underground", "commut",
            "motorway", "m8", "m74", "m77", "m80", "a82", "a737", "glasgow", "park and ride", "walk"
        );
        for (String raw : sentences) {
            String clean = raw.replaceAll("\\s+", " ").trim();
            if (clean.length() < 15 || clean.length() > 320) continue;
            String lower = clean.toLowerCase();
            if (keywords.stream().anyMatch(lower::contains)) {
                matches.add(clean);
                if (matches.size() >= 5) break;
            }
        }
        return matches;
    }
}
