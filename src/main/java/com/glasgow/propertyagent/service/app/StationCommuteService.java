package com.glasgow.propertyagent.service.app;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Full Strathclyde / Greater Glasgow Multi-Modal Public Transport Engine (Zero-Key):
 *  - 143 ScotRail stations across Strathclyde commuter corridors (timetable mins, peak headways, P&R spaces, branch topology, ORR step-free categories)
 *  - All 15 SPT Glasgow Subway stations (exact Inner/Outer Circle loop position 0..14 & 4-min peak headway)
 *  - Live OpenStreetMap Overpass / UK NaPTAN bus stop, walking distance & route number integration (cached locally)
 */
@Service
public class StationCommuteService {

    public static final double GLASGOW_CENTRAL_LAT = 55.8591;
    public static final double GLASGOW_CENTRAL_LON = -4.2581;
    public static final double GLASGOW_QUEEN_ST_LAT = 55.8623;
    public static final double GLASGOW_QUEEN_ST_LON = -4.2512;
    public static final double MAX_PAID_PARKING_MILES = 2.0;
    public static final double WALKABLE_STATION_MAX_MILES = 0.65;
    public static final Path RUNTIME_TIMETABLE_PATH = Path.of("data", "rail-schedule", "scotrail-timetable.json");
    private static final int MAX_TARGET_ANCHOR_CACHE_SIZE = 256;
    private static final int QUEEN_ST_CENTRAL_WALK_MINS = 12;
    private static final Pattern UK_OUTWARD_CODE_PATTERN = Pattern.compile("\\b([a-z]{1,2}\\d{1,2}[a-z]?)(?:\\s*\\d[a-z]{2})?\\b");
    private static final Pattern CRS_CODE_PATTERN = Pattern.compile("CRS:\\s*([A-Z]{3})");
    public static final String NO_MAPPED_PAID_PARKING_FALLBACK =
        "No mapped public paid car park within 2.0 mi — use nearby free Park & Ride hub or local on-street/Google Maps search";

    private record StationCoord(StationProfile station, double lat, double lon) {}
    private record TargetTransitAnchor(
        double[] coords,
        NearestStationMatch nearestRail,
        SubwayHub nearestSubway,
        double nearestSubwayDistMiles
    ) {}

    private final OsmOverpassTransitClient osmTransitClient;
    private volatile UkPostcodeGeocodingClient postcodeGeocodingClient;

    @Autowired(required = false)
    public void setPostcodeGeocodingClient(UkPostcodeGeocodingClient postcodeGeocodingClient) {
        this.postcodeGeocodingClient = postcodeGeocodingClient;
    }

    private final Map<String, StationProfile> stationRegistry = new LinkedHashMap<>();
    private final Map<String, double[]> stationCoordinates = new LinkedHashMap<>();
    private final Map<String, String> stationCorridorGroup = new LinkedHashMap<>();
    private final Map<String, Set<String>> stationServedLines = new LinkedHashMap<>();
    private final Map<String, Boolean> stationTerminatesQueenStHigh = new LinkedHashMap<>();
    private final Map<String, String> stationKeyToCrs = new LinkedHashMap<>();
    private final Map<String, String> crsToStationKey = new LinkedHashMap<>();
    private final Map<String, double[]> centerLocationCoordinates = new LinkedHashMap<>();
    private final Map<String, SubwayHub> subwayRegistry = new LinkedHashMap<>();
    private final Cache<String, TargetTransitAnchor> targetAnchorCache = Caffeine.newBuilder()
        .maximumSize(MAX_TARGET_ANCHOR_CACHE_SIZE)
        .build();
    private List<ScotRailStationConfig> scotrailStationConfigs = List.of();
    private List<SubwayHub> subwayHubList = List.of();
    private List<PublicPaidCarPark> publicPaidCarParks = List.of();
    private List<StationCoord> freeParkingStations = List.of();
    private List<StationCoord> categoryAStations = List.of();
    private DatasetMetadata datasetMetadata;
    private volatile ScotRailJourneyRouter scotRailRouter;
    private volatile boolean runtimeTimetableActive = false;

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DatasetMetadata(
        String lastVerified,
        String version,
        List<String> sources,
        String notes
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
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

    @JsonIgnoreProperties(ignoreUnknown = true)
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
        String stationFacilities,
        List<String> servedLines
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PublicPaidCarPark(
        String name,
        String operator,
        String address,
        double lat,
        double lon,
        Integer spaces,
        String feeSummary,
        String notes,
        String parkingType
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TransitNetworkDataset(
        DatasetMetadata datasetMetadata,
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
            this.datasetMetadata = dataset.datasetMetadata() != null ? dataset.datasetMetadata() : new DatasetMetadata(
                "2026-04-20", "2026.04",
                List.of("ScotRail Station Information", "SPT Subway Park & Ride", "Scottish Local Authority Off-Street Parking"),
                "Strathclyde rail, Subway, and public paid parking network."
            );
            if (dataset.scotrailStations() != null) {
                this.scotrailStationConfigs = Collections.unmodifiableList(dataset.scotrailStations());
                for (ScotRailStationConfig s : dataset.scotrailStations()) {
                    reg(s.name(), s.corridor(), s.corridorGroup(), s.queenStPrimary(),
                        s.fastestMins(), s.avgMins(), s.tphPeak(), s.freePr(),
                        s.prSpaces(), s.accessCat(), s.notes(), s.lat(), s.lon(),
                        s.parkingFeeSummary(), s.parkingOperator(), s.parkingInfoUrl(),
                        s.parkingLocation(), s.stationFacilities(), s.servedLines());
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
                    if (k != null && coords != null && coords.length >= 2 && isValidCoordinates(coords[0], coords[1])) {
                        centerLocationCoordinates.put(k.toLowerCase(Locale.ROOT).trim(), coords.clone());
                    }
                });
            }
            populateNearestFreeParkAndRides();
            populateNearestPaidParkings();
            rebuildPartitionedStationLists();
            registerCoreTerminusCrsMappings();
            ScotRailJourneyRouter loadedRouter = null;
            if (Files.isRegularFile(RUNTIME_TIMETABLE_PATH)) {
                try {
                    loadedRouter = ScotRailJourneyRouter.loadFromFile(mapper, RUNTIME_TIMETABLE_PATH);
                    this.runtimeTimetableActive = true;
                    log.info("Loaded runtime ScotRail timetable override from {} ({} stations, {} direct links)",
                        RUNTIME_TIMETABLE_PATH, loadedRouter.getStationCount(), loadedRouter.getDirectEdgeCount());
                } catch (Exception rtEx) {
                    log.warn("Failed loading runtime timetable {} (falling back to bundled classpath): {}",
                        RUNTIME_TIMETABLE_PATH, rtEx.getMessage());
                }
            }
            if (loadedRouter == null) {
                loadedRouter = ScotRailJourneyRouter.loadFromClasspath(mapper);
                this.runtimeTimetableActive = false;
            }
            this.scotRailRouter = loadedRouter;
            log.info("Loaded Strathclyde transit network dataset: {} ScotRail stations ({} free P&R, {} Cat A), {} Subway hubs, {} paid car parks, {} total destination aliases",
                stationRegistry.size(), freeParkingStations.size(), categoryAStations.size(),
                subwayRegistry.size(), publicPaidCarParks.size(), centerLocationCoordinates.size());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load " + TRANSIT_NETWORK_RESOURCE + ": " + e.getMessage(), e);
        }
    }

    private void registerCoreTerminusCrsMappings() {
        stationKeyToCrs.put("glasgow central", "GLC");
        stationKeyToCrs.put("glasgow central station", "GLC");
        stationKeyToCrs.put("glasgow central low level", "GCL");
        stationKeyToCrs.put("glasgow queen street", "GLQ");
        stationKeyToCrs.put("glasgow queen st", "GLQ");
        stationKeyToCrs.put("glasgow queen street low level", "GQL");
        stationKeyToCrs.put("edinburgh", "EDB");
        stationKeyToCrs.put("edinburgh waverley", "EDB");
        stationKeyToCrs.put("stirling", "STG");
        stationKeyToCrs.put("falkirk high", "FKK");
        stationKeyToCrs.put("falkirk grahamston", "FKG");
        crsToStationKey.putIfAbsent("GLC", "glasgow central");
        crsToStationKey.putIfAbsent("GCL", "glasgow central low level");
        crsToStationKey.putIfAbsent("GLQ", "glasgow queen street");
        crsToStationKey.putIfAbsent("GQL", "glasgow queen street low level");
        crsToStationKey.putIfAbsent("EDB", "edinburgh waverley");
        crsToStationKey.putIfAbsent("STG", "stirling");
        crsToStationKey.putIfAbsent("FKK", "falkirk high");
        crsToStationKey.putIfAbsent("FKG", "falkirk grahamston");
    }

    private void rebuildPartitionedStationLists() {
        List<StationCoord> freeList = new ArrayList<>();
        List<StationCoord> catAList = new ArrayList<>();
        for (Map.Entry<String, StationProfile> entry : stationRegistry.entrySet()) {
            StationProfile st = entry.getValue();
            double[] c = stationCoordinates.get(entry.getKey());
            if (st == null || c == null || c.length < 2 || !isValidCoordinates(c[0], c[1])) continue;
            if (st.freeParkAndRide()) {
                freeList.add(new StationCoord(st, c[0], c[1]));
            }
            if ("A".equalsIgnoreCase(st.accessibilityCategory())) {
                catAList.add(new StationCoord(st, c[0], c[1]));
            }
        }
        this.freeParkingStations = Collections.unmodifiableList(freeList);
        this.categoryAStations = Collections.unmodifiableList(catAList);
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
            double bestEffective = Double.MAX_VALUE;
            for (Map.Entry<String, StationProfile> freeEntry : freeEntries) {
                double[] fc = stationCoordinates.get(freeEntry.getKey());
                double dist = roundOneDecimal(haversineMiles(coords[0], coords[1], fc[0], fc[1]));
                double effective = dist + RiverClydeTopology.crossingPenaltyMiles(coords[0], coords[1], fc[0], fc[1]);
                if (effective < bestEffective) {
                    bestEffective = effective;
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

    private List<Map.Entry<PublicPaidCarPark, Double>> findNearestPaidCarParks(double lat, double lon, int limit) {
        return findNearestPaidCarParks(lat, lon, MAX_PAID_PARKING_MILES, limit);
    }

    private List<Map.Entry<PublicPaidCarPark, Double>> findNearestPaidCarParks(
            double lat, double lon, double maxMiles, int limit) {
        return StationParkingDirectory.findNearestPaidCarParks(publicPaidCarParks, lat, lon, maxMiles, limit);
    }

    private String formatNearestPaidParkingSummary(double lat, double lon) {
        return StationParkingDirectory.formatNearestPaidParkingSummary(publicPaidCarParks, lat, lon);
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
            String stationFacilities,
            List<String> servedLines) {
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
        String key = name.toLowerCase(Locale.ROOT);
        stationRegistry.put(key, profile);
        stationCoordinates.put(key, new double[]{lat, lon});
        stationCorridorGroup.put(key, corridorGroup);
        stationServedLines.put(key, servedLines != null && !servedLines.isEmpty()
            ? Collections.unmodifiableSet(new LinkedHashSet<>(servedLines))
            : Set.of());
        stationTerminatesQueenStHigh.put(key, queenStPrimary);
        centerLocationCoordinates.put(key, new double[]{lat, lon});
        Matcher crsMatcher = CRS_CODE_PATTERN.matcher(effectiveFacilities);
        if (crsMatcher.find()) {
            String crs = crsMatcher.group(1).toUpperCase(Locale.ROOT);
            stationKeyToCrs.put(key, crs);
            crsToStationKey.putIfAbsent(crs, key);
        }
    }

    private void registerSubway(SubwayHub hub) {
        String key = hub.name().toLowerCase(Locale.ROOT);
        subwayRegistry.put(key, hub);
        centerLocationCoordinates.put(key, new double[]{hub.lat(), hub.lon()});
        // Also register clean short name (e.g. "ibrox", "cessnock", "govan")
        String shortKey = key.replaceAll("\\(.*?\\)", "").replace("subway", "").replace("p&r", "").replace("rail &", "").replace("hub", "").trim();
        if (!shortKey.isBlank()) {
            centerLocationCoordinates.putIfAbsent(shortKey, new double[]{hub.lat(), hub.lon()});
        }
    }

    public DatasetMetadata getDatasetMetadata() {
        return datasetMetadata;
    }

    public Collection<StationProfile> getAllStations() {
        return Collections.unmodifiableCollection(stationRegistry.values());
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

    public ScotRailJourneyRouter getScotRailRouter() {
        return scotRailRouter;
    }

    public synchronized void reloadScotRailTimetable(ScotRailJourneyRouter.TimetableData data, boolean fromRuntimeFile) {
        if (data == null) {
            return;
        }
        this.scotRailRouter = new ScotRailJourneyRouter(data);
        this.runtimeTimetableActive = fromRuntimeFile;
        this.targetAnchorCache.invalidateAll();
        log.info("Hot-reloaded ScotRail timetable ({} stations, {} direct links, runtimeOverride={})",
            this.scotRailRouter.getStationCount(), this.scotRailRouter.getDirectEdgeCount(), fromRuntimeFile);
    }

    public Map<String, Object> getScotRailTimetableSummary() {
        ScotRailJourneyRouter router = this.scotRailRouter;
        ScotRailJourneyRouter.TimetableMetadata meta = router != null ? router.getMetadata() : null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("loaded", router != null && router.isAvailable());
        out.put("runtimeOverrideActive", runtimeTimetableActive);
        out.put("source", meta != null && meta.source() != null ? meta.source() : "Bundled fallback");
        out.put("ntrodSequence", meta != null && meta.ntrodSequence() != null ? meta.ntrodSequence() : "");
        out.put("referenceDate", meta != null && meta.referenceDate() != null ? meta.referenceDate() : "");
        out.put("stationCount", router != null ? router.getStationCount() : 0);
        out.put("directEdgeCount", router != null ? router.getDirectEdgeCount() : 0);
        out.put("activeTrainCount", meta != null ? meta.activeTrainCount() : 0);
        return out;
    }

    public Optional<ScotRailJourneyRouter.RoutedJourney> routeScotRail(String originStationOrCrs, String targetLocationOrCrs) {
        String originCrs = resolveStationCrs(originStationOrCrs);
        Set<String> targetCrsSet = resolveTargetCrsSet(targetLocationOrCrs);
        if (originCrs == null || targetCrsSet.isEmpty() || scotRailRouter == null) {
            return Optional.empty();
        }
        return scotRailRouter.route(originCrs, targetCrsSet);
    }

    String resolveStationCrs(String stationOrCrs) {
        if (stationOrCrs == null || stationOrCrs.isBlank()) {
            return null;
        }
        String clean = stationOrCrs.trim();
        String lower = clean.toLowerCase(Locale.ROOT);
        String direct = stationKeyToCrs.get(lower);
        if (direct != null) {
            return direct;
        }
        if (clean.length() == 3 && clean.chars().allMatch(Character::isLetter)) {
            String upper = clean.toUpperCase(Locale.ROOT);
            if (crsToStationKey.containsKey(upper)) {
                return upper;
            }
        }
        StationProfile matched = resolveStation(clean);
        if (matched != null && matched.stationName() != null) {
            return stationKeyToCrs.get(matched.stationName().toLowerCase(Locale.ROOT));
        }
        return null;
    }

    Set<String> resolveTargetCrsSet(String targetLocationOrCrs) {
        if (targetLocationOrCrs == null || targetLocationOrCrs.isBlank()) {
            return Set.of();
        }
        String lower = targetLocationOrCrs.trim().toLowerCase(Locale.ROOT);
        if (lower.contains("glasgow central") || "glasgow".equals(lower)
                || lower.contains("st enoch") || lower.contains("argyle")) {
            return Set.of("GLC", "GCL");
        }
        if (lower.contains("queen street") || lower.contains("queen st") || lower.contains("buchanan")) {
            return Set.of("GLQ", "GQL");
        }
        if (lower.contains("edinburgh") || "edb".equals(lower)) {
            return Set.of("EDB");
        }
        if (lower.contains("stirling") || "stg".equals(lower)) {
            return Set.of("STG");
        }
        String direct = resolveStationCrs(targetLocationOrCrs);
        return direct != null ? Set.of(direct) : Set.of();
    }

    public StationProfile resolveStation(String rawStationName) {
        if (rawStationName == null || rawStationName.isBlank()) {
            return stationRegistry.get("rutherglen");
        }
        String normalized = rawStationName.toLowerCase(Locale.ROOT).trim();
        StationProfile exact = stationRegistry.get(normalized);
        if (exact != null) return exact;

        String cleaned = cleanStationQuery(normalized);
        StationProfile cleanedExact = stationRegistry.get(cleaned);
        if (cleanedExact != null) return cleanedExact;

        // Word-boundary match picking the most specific (longest) station name, avoiding false positives
        // such as matching "Newton" inside "Newton Mearns" or substring collisions.
        String bestKey = findWordBoundaryMatch(normalized, stationRegistry.keySet(), true);
        if (bestKey != null) {
            return stationRegistry.get(bestKey);
        }
        return new StationProfile(rawStationName, "Greater Glasgow ScotRail Network", 25, 30, 2, false, 0, "B", "ScotRail regional / suburban stop");
    }

    public double[] resolveStationCoordinates(String stationName) {
        if (stationName == null || stationName.isBlank()) return null;
        String lower = stationName.toLowerCase(Locale.ROOT).trim();
        double[] exact = stationCoordinates.get(lower);
        if (exact != null) return exact.clone();

        String bestKey = findWordBoundaryMatch(lower, stationCoordinates.keySet(), true);
        if (bestKey != null) {
            double[] c = stationCoordinates.get(bestKey);
            return c != null ? c.clone() : null;
        }
        SubwayHub hub = subwayRegistry.get(lower);
        if (hub != null) return new double[]{hub.lat(), hub.lon()};
        for (Map.Entry<String, SubwayHub> e : subwayRegistry.entrySet()) {
            String key = e.getKey();
            if (containsWholePhrase(lower, key) || (lower.length() >= 3 && containsWholePhrase(key, lower))) {
                return new double[]{e.getValue().lat(), e.getValue().lon()};
            }
        }
        return null;
    }

    public Map<String, Object> lookupStationDetails(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) return null;
        String lower = rawQuery.toLowerCase(Locale.ROOT).trim();

        // Explicit Glasgow termini handling (Central & Queen Street are terminals not in the 143-suburban-station list)
        if ("glasgow central".equals(lower) || "glasgow central station".equals(lower)
                || "glasgow central low level".equals(lower) || "central".equals(lower)
                || "central station".equals(lower) || "glasgow".equals(lower)) {
            String extraNote = "glasgow".equals(lower)
                ? "City centre terminal (Glasgow Central — GLC); see also Glasgow Queen Street (GLQ, 0.4 mi north)."
                : "Main National Rail & Argyle Line Low Level terminus for southern, Lanarkshire, Ayrshire & Inverclyde corridors.";
            return buildTerminusDetails("Glasgow Central", "West Coast, Argyle & Southside Lines Terminal",
                "GLC", GLASGOW_CENTRAL_LAT, GLASGOW_CENTRAL_LON, "Gordon Street / Hope Street, Glasgow, G1 3SL", extraNote);
        }
        if ("glasgow queen street".equals(lower) || "glasgow queen street station".equals(lower)
                || "glasgow queen st".equals(lower) || "queen street".equals(lower) || "queen st".equals(lower)) {
            return buildTerminusDetails("Glasgow Queen Street", "Edinburgh/Stirling Express & North Clyde Low Level Terminal",
                "GLQ", GLASGOW_QUEEN_ST_LAT, GLASGOW_QUEEN_ST_LON, "George Square / West George Street, Glasgow, G1 2AF",
                "Main High Level express & North Clyde / Maryhill Low Level terminus; direct travelator link to Buchanan Street Subway.");
        }

        String cleaned = cleanStationQuery(lower);
        if (cleaned.isBlank()) cleaned = lower;

        StationProfile matchedStation = null;
        boolean mentionsSubway = lower.contains("subway") || lower.contains("spt");
        if (!mentionsSubway) {
            matchedStation = stationRegistry.get(cleaned);
            if (matchedStation == null) {
                matchedStation = matchScotRailByPrecedence(lower, cleaned);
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
                out.put("clydeBank", RiverClydeTopology.classifyBank(coords[0], coords[1]).name());
                out.put("googleMapsUrl", String.format(Locale.ROOT, "https://www.google.com/maps/search/?api=1&query=%.4f,%.4f", coords[0], coords[1]));
            }
            Set<String> lines = stationServedLines.getOrDefault(key, Set.of());
            out.put("servedLines", lines.stream().sorted().toList());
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
                out.put("nearbyFreeParkAndRideStations", buildNearbyFreeParkAndRideList(coords[0], coords[1], 3));
            }
            if (!matchedStation.freeParkAndRide() && matchedStation.parkAndRideSpaces() == 0) {
                if (matchedStation.nearestPaidParking() != null && !matchedStation.nearestPaidParking().isBlank()) {
                    out.put("nearestPaidParking", matchedStation.nearestPaidParking());
                }
                if (coords != null && coords.length >= 2) {
                    out.put("nearbyPaidCarParks", buildNearbyPaidCarParkList(coords[0], coords[1], 5));
                }
                out.put("googleMapsParkingSearchUrl", buildGoogleMapsParkingSearchUrl(matchedStation.stationName() + " Station Glasgow"));
            }
            return out;
        }

        SubwayHub matchedSubway = matchSubwayByPrecedence(lower, cleaned);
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
                out.put("nearbyPaidCarParks", buildNearbyPaidCarParkList(matchedSubway.lat(), matchedSubway.lon(), 5));
                out.put("nearestSubwayParkAndRide", findNearestSubwayParkAndRideInfo(matchedSubway.lat(), matchedSubway.lon()));
                out.put("nearbyFreeParkAndRideStations", buildNearbyFreeParkAndRideList(matchedSubway.lat(), matchedSubway.lon(), 3));
                out.put("googleMapsParkingSearchUrl", buildGoogleMapsParkingSearchUrl(matchedSubway.name() + " Glasgow"));
            }
            return out;
        }
        return null;
    }

    private Map<String, Object> buildTerminusDetails(
            String stationName,
            String corridor,
            String crs,
            double lat,
            double lon,
            String address,
            String accessNote) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", "SCOTRAIL_TERMINUS");
        out.put("stationName", stationName);
        out.put("corridor", corridor);
        out.put("latitude", lat);
        out.put("longitude", lon);
        out.put("googleMapsUrl", String.format(Locale.ROOT, "https://www.google.com/maps/search/?api=1&query=%.4f,%.4f", lat, lon));
        out.put("fastestTrainToGlasgowCentralMins", 0);
        out.put("averageTrainToGlasgowCentralMins", 0);
        out.put("trainsPerHourPeak", 30);
        out.put("parkingStatus", "NO_STATION_CAR_PARK");
        out.put("freeParkAndRide", false);
        out.put("parkAndRideSpaces", 0);
        out.put("parkingFeeSummary", "No ScotRail station car park (use city-centre commercial Q-Park / NCP / GCC multi-storeys)");
        out.put("parkingOperator", "None");
        out.put("parkingLocation", address);
        out.put("stationFacilities", "CRS: " + crs + " • Category A step-free main concourse & lifts • Staffed 7 days • TVMs, toilets, retail, Wi-Fi");
        out.put("parkingInfoUrl", "https://www.scotrail.co.uk/stations-and-facilities");
        out.put("accessibilityCategory", "A");
        out.put("accessibilityCategoryMeaning", describeAccessibilityCategory("A"));
        out.put("accessibilityNotes", accessNote);
        out.put("nearestPaidParking", formatNearestPaidParkingSummary(lat, lon));
        out.put("nearbyPaidCarParks", buildNearbyPaidCarParkList(lat, lon, 5));
        out.put("nearbyFreeParkAndRideStations", buildNearbyFreeParkAndRideList(lat, lon, 3));
        out.put("googleMapsParkingSearchUrl", buildGoogleMapsParkingSearchUrl(stationName + " Glasgow"));
        return out;
    }

    private List<Map<String, Object>> buildNearbyFreeParkAndRideList(double lat, double lon, int limit) {
        record FreePrCandidate(StationCoord sc, double distMiles, double effectiveMiles) {}
        List<FreePrCandidate> nearbyFree = new ArrayList<>();
        for (StationCoord sc : freeParkingStations) {
            double dist = roundOneDecimal(haversineMiles(lat, lon, sc.lat(), sc.lon()));
            double effective = dist + RiverClydeTopology.crossingPenaltyMiles(lat, lon, sc.lat(), sc.lon());
            nearbyFree.add(new FreePrCandidate(sc, dist, effective));
        }
        nearbyFree.sort(Comparator.comparingDouble(FreePrCandidate::effectiveMiles)
            .thenComparingDouble(FreePrCandidate::distMiles));
        List<Map<String, Object>> altList = new ArrayList<>();
        for (int i = 0; i < Math.min(limit, nearbyFree.size()); i++) {
            FreePrCandidate item = nearbyFree.get(i);
            StationProfile alt = item.sc().station();
            Map<String, Object> altMap = new LinkedHashMap<>();
            altMap.put("stationName", alt.stationName());
            altMap.put("distanceMiles", item.distMiles());
            altMap.put("parkAndRideSpaces", alt.parkAndRideSpaces());
            altMap.put("parkingLocation", alt.parkingLocation() != null ? alt.parkingLocation() : "");
            altMap.put("accessibilityCategory", alt.accessibilityCategory());
            altMap.put("fastestTrainMins", alt.fastestTrainToGlasgowCentralMins());
            altList.add(altMap);
        }
        return altList;
    }

    private Map<String, Object> findNearestSubwayParkAndRideInfo(double lat, double lon) {
        SubwayHub bestPr = null;
        double bestDist = Double.MAX_VALUE;
        for (SubwayHub hub : subwayHubList) {
            if (!hub.hasParkAndRide()) continue;
            double d = roundOneDecimal(haversineMiles(lat, lon, hub.lat(), hub.lon()));
            if (d < bestDist) {
                bestDist = d;
                bestPr = hub;
            }
        }
        if (bestPr == null) return Map.of();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("stationName", bestPr.name());
        m.put("distanceMiles", bestDist);
        m.put("spaces", bestPr.prSpaces() != null ? bestPr.prSpaces() : 0);
        m.put("feeSummary", bestPr.parkingFeeSummary() != null ? bestPr.parkingFeeSummary() : "");
        m.put("parkingLocation", bestPr.parkingLocation() != null ? bestPr.parkingLocation() : "");
        return m;
    }

    private StationProfile matchScotRailByPrecedence(String lower, String cleaned) {
        // 1. Word-boundary match where query contains full station name OR station name contains whole query phrase
        String boundaryKey = findWordBoundaryMatch(lower, stationRegistry.keySet(), true);
        if (boundaryKey != null) return stationRegistry.get(boundaryKey);

        if (cleaned.length() >= 3) {
            String bestWordMatchInKey = null;
            for (String key : stationRegistry.keySet()) {
                if (containsWholePhrase(key, cleaned)) {
                    if (bestWordMatchInKey == null || key.length() < bestWordMatchInKey.length()) {
                        bestWordMatchInKey = key;
                    }
                }
            }
            if (bestWordMatchInKey != null) return stationRegistry.get(bestWordMatchInKey);

            // 2. Prefix match picking shortest key
            String bestPrefix = null;
            for (String key : stationRegistry.keySet()) {
                if (key.startsWith(cleaned)) {
                    if (bestPrefix == null || key.length() < bestPrefix.length()) {
                        bestPrefix = key;
                    }
                }
            }
            if (bestPrefix != null) return stationRegistry.get(bestPrefix);

            // 3. Substring match inside key picking SHORTEST key (never longest substring!)
            String bestSubstring = null;
            for (String key : stationRegistry.keySet()) {
                if (key.contains(cleaned)) {
                    if (bestSubstring == null || key.length() < bestSubstring.length()) {
                        bestSubstring = key;
                    }
                }
            }
            if (bestSubstring != null) return stationRegistry.get(bestSubstring);
        }
        return null;
    }

    private SubwayHub matchSubwayByPrecedence(String lower, String cleaned) {
        SubwayHub exact = subwayRegistry.get(lower);
        if (exact != null) return exact;
        String cleanSub = cleaned.replace("subway", "").replace("spt", "").trim();
        String bestShortKey = null;
        for (String key : subwayRegistry.keySet()) {
            String shortKey = key.replaceAll("\\(.*?\\)", "").replace("subway", "").replace("p&r", "").replace("rail &", "").replace("hub", "").trim();
            if (key.equals(lower) || shortKey.equals(lower) || (!cleanSub.isBlank() && shortKey.equals(cleanSub))) {
                return subwayRegistry.get(key);
            }
            if (containsWholePhrase(lower, key) || (!shortKey.isBlank() && containsWholePhrase(lower, shortKey))) {
                if (bestShortKey == null || key.length() < bestShortKey.length()) {
                    bestShortKey = key;
                }
            }
        }
        if (bestShortKey != null) return subwayRegistry.get(bestShortKey);

        if (cleanSub.length() >= 3) {
            String bestPrefix = null;
            for (String key : subwayRegistry.keySet()) {
                if (key.startsWith(cleanSub) || key.contains(cleanSub)) {
                    if (bestPrefix == null || key.length() < bestPrefix.length()) {
                        bestPrefix = key;
                    }
                }
            }
            if (bestPrefix != null) return subwayRegistry.get(bestPrefix);
        }
        return null;
    }

    private static String cleanStationQuery(String lower) {
        return lower
            .replace("station", "")
            .replace("scotrail", "")
            .replace("train", "")
            .replace("p&r", "")
            .replaceAll("\\s+", " ")
            .trim();
    }

    private static String findWordBoundaryMatch(String text, Collection<String> keys, boolean preferLongest) {
        if (text == null || text.isBlank()) return null;
        boolean excludeBareNewton = text.contains("newton mearns");
        String best = null;
        for (String key : keys) {
            if (key == null || key.isBlank()) continue;
            if (excludeBareNewton && "newton".equals(key)) continue;
            if (containsWholePhrase(text, key)) {
                if (best == null || (preferLongest ? key.length() > best.length() : key.length() < best.length())) {
                    best = key;
                }
            }
        }
        return best;
    }

    private static boolean containsWholePhrase(String text, String phrase) {
        if (text == null || phrase == null || text.isBlank() || phrase.isBlank()) return false;
        int from = 0;
        while ((from = text.indexOf(phrase, from)) >= 0) {
            boolean startOk = (from == 0) || !Character.isLetterOrDigit(text.charAt(from - 1));
            int end = from + phrase.length();
            boolean endOk = (end == text.length()) || !Character.isLetterOrDigit(text.charAt(end));
            if (startOk && endOk) {
                return true;
            }
            from = from + 1;
        }
        return false;
    }

    private List<Map<String, Object>> buildNearbyPaidCarParkList(double lat, double lon) {
        return buildNearbyPaidCarParkList(lat, lon, 5);
    }

    private List<Map<String, Object>> buildNearbyPaidCarParkList(double lat, double lon, int limit) {
        return StationParkingDirectory.buildNearbyPaidCarParkList(publicPaidCarParks, lat, lon, limit);
    }

    private static String buildGoogleMapsParkingSearchUrl(String queryTarget) {
        return StationParkingDirectory.buildGoogleMapsParkingSearchUrl(queryTarget);
    }

    private static String describeAccessibilityCategory(String cat) {
        return StationParkingDirectory.describeAccessibilityCategory(cat);
    }

    public static boolean isValidCoordinates(Double lat, Double lon) {
        if (lat == null || lon == null || !Double.isFinite(lat) || !Double.isFinite(lon)) {
            return false;
        }
        if (Math.abs(lat) > 90.0 || Math.abs(lon) > 180.0) {
            return false;
        }
        return !(Math.abs(lat) < 0.001 && Math.abs(lon) < 0.001);
    }

    public Optional<double[]> resolveCenterCoordinatesOptional(String centerLocation) {
        if (centerLocation == null || centerLocation.isBlank()) {
            return Optional.of(new double[]{GLASGOW_CENTRAL_LAT, GLASGOW_CENTRAL_LON});
        }
        String trimmed = centerLocation.trim();
        UkPostcodeGeocodingClient geocoder = this.postcodeGeocodingClient;
        if (geocoder != null && geocoder.isEnabled()) {
            Optional<String> fullPostcode = geocoder.extractFullPostcode(trimmed);
            if (fullPostcode.isPresent()) {
                Optional<UkPostcodeGeocodingClient.PostcodeLookupResult> livePc = geocoder.lookupPostcode(fullPostcode.get());
                if (livePc.isPresent()) {
                    UkPostcodeGeocodingClient.PostcodeLookupResult res = livePc.get();
                    return Optional.of(new double[]{res.latitude(), res.longitude()});
                }
            }
        }

        String lower = trimmed.toLowerCase(Locale.ROOT);
        double[] exact = centerLocationCoordinates.get(lower);
        if (exact != null) return Optional.of(exact.clone());

        String bestKey = findWordBoundaryMatch(lower, centerLocationCoordinates.keySet(), true);
        if (bestKey != null) {
            double[] found = centerLocationCoordinates.get(bestKey);
            if (found != null) return Optional.of(found.clone());
        }

        // Extract UK outward postcode district (e.g. "G72 7EA" -> "g72")
        Matcher m = UK_OUTWARD_CODE_PATTERN.matcher(lower);
        while (m.find()) {
            String outward = m.group(1);
            double[] pcCoords = centerLocationCoordinates.get(outward);
            if (pcCoords != null) {
                return Optional.of(pcCoords.clone());
            }
            if (geocoder != null && geocoder.isEnabled()) {
                Optional<UkPostcodeGeocodingClient.PostcodeLookupResult> liveOut = geocoder.lookupOutcode(outward);
                if (liveOut.isPresent()) {
                    UkPostcodeGeocodingClient.PostcodeLookupResult res = liveOut.get();
                    return Optional.of(new double[]{res.latitude(), res.longitude()});
                }
            }
        }
        return Optional.empty();
    }

    public double[] resolveCenterCoordinates(String centerLocation) {
        return resolveCenterCoordinatesOptional(centerLocation)
            .orElseGet(() -> new double[]{GLASGOW_CENTRAL_LAT, GLASGOW_CENTRAL_LON});
    }

    public double[] resolvePropertyCoordinates(IndexedPropertyEntity entity) {
        if (entity == null) {
            return new double[]{0.0, 0.0};
        }
        double propLat = entity.getLatitude();
        double propLon = entity.getLongitude();
        if (isValidCoordinates(propLat, propLon)) {
            return new double[]{propLat, propLon};
        }
        String stKey = entity.getNearestStationName() == null ? "" : entity.getNearestStationName().toLowerCase(Locale.ROOT).trim();
        double[] stCoords = stationCoordinates.get(stKey);
        if (stCoords != null && isValidCoordinates(stCoords[0], stCoords[1])) {
            return stCoords.clone();
        }
        String matchedKey = findWordBoundaryMatch(stKey, stationCoordinates.keySet(), true);
        if (matchedKey != null) {
            double[] c = stationCoordinates.get(matchedKey);
            if (c != null && isValidCoordinates(c[0], c[1])) {
                return c.clone();
            }
        }
        return new double[]{0.0, 0.0};
    }

    public double calculateDistanceFromCenterMiles(String centerLocation, IndexedPropertyEntity entity) {
        double[] centerCoords = resolveCenterCoordinates(centerLocation);
        return calculateDistanceFromCoordsMiles(centerCoords, entity);
    }

    public double calculateDistanceFromCoordsMiles(double[] centerCoords, IndexedPropertyEntity entity) {
        if (centerCoords == null || centerCoords.length < 2 || !isValidCoordinates(centerCoords[0], centerCoords[1])) {
            return 999.0;
        }
        double[] propCoords = resolvePropertyCoordinates(entity);
        if (!isValidCoordinates(propCoords[0], propCoords[1])) {
            return 999.0;
        }
        return roundOneDecimal(haversineMiles(centerCoords[0], centerCoords[1], propCoords[0], propCoords[1]));
    }

    public double calculateDistanceFromCenterMiles(String centerLocation, double lat, double lon) {
        if (!isValidCoordinates(lat, lon)) {
            return 999.0;
        }
        double[] centerCoords = resolveCenterCoordinates(centerLocation);
        return roundOneDecimal(haversineMiles(centerCoords[0], centerCoords[1], lat, lon));
    }

    /**
     * Evaluates Train (143 ScotRail stations), Subway (all 15 SPT Subway stations + Rail/Subway interchanges),
     * and Bus (OpenStreetMap Overpass / UK NaPTAN stops & routes) to the user's target station or location.
     */
    public TransitEvaluation evaluateBestPublicTransport(
            IndexedPropertyEntity entity,
            StationProfile nearestRail,
            String targetLocation,
            List<String> allowedModes) {
        return evaluateBestPublicTransport(entity, nearestRail, targetLocation, allowedModes, null);
    }

    public TransitEvaluation evaluateBestPublicTransport(
            IndexedPropertyEntity entity,
            StationProfile nearestRail,
            String targetLocation,
            List<String> allowedModes,
            double[] preResolvedTargetCoords) {

        String targetLabel = (targetLocation == null || targetLocation.isBlank())
            ? "Glasgow Central"
            : targetLocation.trim();
        String targetLower = targetLabel.toLowerCase(Locale.ROOT);

        double[] propCoords = resolveEffectivePropertyCoords(entity, nearestRail);
        double[] targetCoords = (preResolvedTargetCoords != null && preResolvedTargetCoords.length >= 2
                && isValidCoordinates(preResolvedTargetCoords[0], preResolvedTargetCoords[1]))
            ? preResolvedTargetCoords
            : resolveCenterCoordinates(targetLabel);
        double distToTargetMiles = isValidCoordinates(propCoords[0], propCoords[1])
            ? roundOneDecimal(haversineMiles(propCoords[0], propCoords[1], targetCoords[0], targetCoords[1]))
            : 7.5;

        boolean allowTrain = allowedModes == null || allowedModes.isEmpty()
            || allowedModes.stream().anyMatch(m -> m.equalsIgnoreCase("Train"));
        boolean allowSubway = allowedModes == null || allowedModes.isEmpty()
            || allowedModes.stream().anyMatch(m -> m.equalsIgnoreCase("Subway"));
        boolean allowBus = allowedModes == null || allowedModes.isEmpty()
            || allowedModes.stream().anyMatch(m -> m.equalsIgnoreCase("Bus"));

        List<StationDist> nearbyCandidates = findNearbyCandidateStations(propCoords[0], propCoords[1], 3.5, 3);
        EvaluatedTrain evaluatedTrain = evaluateTrainOptionWithCandidates(
            entity, nearestRail, propCoords, nearbyCandidates, targetLabel, targetLower, targetCoords
        );
        StationProfile bestStation = evaluatedTrain.bestStation();
        double bestStationDist = evaluatedTrain.distanceToStationMiles();

        List<ModeOption> options = new ArrayList<>();

        if (allowTrain) {
            options.add(evaluatedTrain.modeOption());
        }
        if (allowSubway) {
            ModeOption subwayOpt = evaluateSubwayOption(entity, bestStation, bestStationDist, propCoords, targetLabel, targetLower, targetCoords, allowTrain);
            if (subwayOpt != null) {
                options.add(subwayOpt);
            }
        }
        if (allowBus) {
            options.add(evaluateBusOption(entity, propCoords, targetLabel, targetLower, distToTargetMiles, targetCoords, null));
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

    private double[] resolveEffectivePropertyCoords(IndexedPropertyEntity entity, StationProfile nearestRail) {
        double[] propCoords = resolvePropertyCoordinates(entity);
        if (isValidCoordinates(propCoords[0], propCoords[1])) {
            return propCoords;
        }
        if (nearestRail != null && nearestRail.stationName() != null) {
            double[] stCoords = resolveStationCoordinates(nearestRail.stationName());
            if (stCoords != null && isValidCoordinates(stCoords[0], stCoords[1])) {
                return stCoords;
            }
        }
        return new double[]{GLASGOW_CENTRAL_LAT, GLASGOW_CENTRAL_LON};
    }

    public List<StationDist> findNearbyCandidateStations(double lat, double lon, double maxRadiusMiles, int maxCount) {
        if (!isValidCoordinates(lat, lon)) {
            return List.of();
        }
        record RankedStationDist(StationDist sd, double effectiveMiles) {}
        List<RankedStationDist> withinRadius = new ArrayList<>();
        RankedStationDist closestOverall = null;
        for (Map.Entry<String, double[]> entry : stationCoordinates.entrySet()) {
            double[] c = entry.getValue();
            double raw = roundOneDecimal(Math.max(0.1, haversineMiles(lat, lon, c[0], c[1])));
            double effective = raw + RiverClydeTopology.crossingPenaltyMiles(lat, lon, c[0], c[1]);
            StationProfile profile = stationRegistry.get(entry.getKey());
            if (profile == null) continue;
            RankedStationDist rsd = new RankedStationDist(new StationDist(profile, raw), effective);
            if (closestOverall == null || effective < closestOverall.effectiveMiles()) {
                closestOverall = rsd;
            }
            if (effective <= maxRadiusMiles) {
                withinRadius.add(rsd);
            }
        }
        if (withinRadius.isEmpty()) {
            return closestOverall != null ? List.of(closestOverall.sd()) : List.of();
        }
        withinRadius.sort(Comparator.comparingDouble(RankedStationDist::effectiveMiles)
            .thenComparingDouble(r -> r.sd().distMiles()));
        return withinRadius.stream()
            .limit(maxCount)
            .map(RankedStationDist::sd)
            .toList();
    }

    public boolean hasNearbyFreeParkingStation(IndexedPropertyEntity entity, double maxMiles) {
        double[] coords = resolvePropertyCoordinates(entity);
        if (!isValidCoordinates(coords[0], coords[1])) return false;
        for (StationCoord sc : freeParkingStations) {
            double effective = haversineMiles(coords[0], coords[1], sc.lat(), sc.lon())
                + RiverClydeTopology.crossingPenaltyMiles(coords[0], coords[1], sc.lat(), sc.lon());
            if (effective <= maxMiles) {
                return true;
            }
        }
        return false;
    }

    public boolean hasNearbyCategoryAStation(IndexedPropertyEntity entity, double maxMiles) {
        double[] coords = resolvePropertyCoordinates(entity);
        if (!isValidCoordinates(coords[0], coords[1])) return false;
        for (StationCoord sc : categoryAStations) {
            double effective = haversineMiles(coords[0], coords[1], sc.lat(), sc.lon())
                + RiverClydeTopology.crossingPenaltyMiles(coords[0], coords[1], sc.lat(), sc.lon());
            if (effective <= maxMiles) {
                return true;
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

        double[] propCoords = resolveEffectivePropertyCoords(entity, fallbackRail);
        List<StationDist> candidates = findNearbyCandidateStations(propCoords[0], propCoords[1], 3.5, 3);
        return evaluateTrainOptionWithCandidates(entity, fallbackRail, propCoords, candidates, targetLabel, targetLower, targetCoords);
    }

    private EvaluatedTrain evaluateTrainOptionWithCandidates(
            IndexedPropertyEntity entity,
            StationProfile fallbackRail,
            double[] propCoords,
            List<StationDist> nearbyCandidates,
            String targetLabel,
            String targetLower,
            double[] targetCoords) {

        List<StationDist> candidates = nearbyCandidates;
        if (candidates == null || candidates.isEmpty()) {
            double fallbackDist = entity.getDistanceToStationMiles() > 0 ? entity.getDistanceToStationMiles() : 0.7;
            StationProfile st = fallbackRail != null ? fallbackRail : resolveStation(entity.getNearestStationName());
            candidates = List.of(new StationDist(st, fallbackDist));
        }

        List<EvaluatedTrain> evaluated = new ArrayList<>();
        for (StationDist cd : candidates) {
            ModeOption opt = evaluateSingleStationTrainOption(cd.station(), cd.distMiles(), propCoords, targetLabel, targetLower, targetCoords);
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

    private TargetTransitAnchor resolveTargetAnchor(String targetLabel, String targetLower, double[] targetCoords) {
        String normLower = targetLower != null ? targetLower : "";
        long latBucket = Math.round(targetCoords[0] * 10_000.0);
        long lonBucket = Math.round(targetCoords[1] * 10_000.0);
        String cacheKey = normLower + "|" + latBucket + "," + lonBucket;
        TargetTransitAnchor cached = targetAnchorCache.getIfPresent(cacheKey);
        if (cached != null) {
            return cached;
        }
        NearestStationMatch nearestRail = resolveNearestStation(targetCoords[0], targetCoords[1], targetLabel);
        SubwayHub nearestSubway = null;
        double minSubDist = Double.MAX_VALUE;
        for (SubwayHub hub : subwayRegistry.values()) {
            double d = haversineMiles(targetCoords[0], targetCoords[1], hub.lat(), hub.lon());
            if (d < minSubDist) {
                minSubDist = d;
                nearestSubway = hub;
            }
        }
        TargetTransitAnchor computed = new TargetTransitAnchor(
            targetCoords.clone(),
            nearestRail,
            nearestSubway,
            minSubDist == Double.MAX_VALUE ? 999.0 : minSubDist
        );
        targetAnchorCache.put(cacheKey, computed);
        return computed;
    }

    public ModeOption evaluateSingleStationTrainOption(
            StationProfile railStation,
            double distToStation,
            String targetLabel,
            String targetLower,
            double[] targetCoords) {
        return evaluateSingleStationTrainOption(railStation, distToStation, null, targetLabel, targetLower, targetCoords);
    }

    public ModeOption evaluateSingleStationTrainOption(
            StationProfile railStation,
            double distToStation,
            double[] propCoords,
            String targetLabel,
            String targetLower,
            double[] targetCoords) {

        boolean drivingToStation = distToStation > WALKABLE_STATION_MAX_MILES;
        int accessMins = estimateStationAccessMins(distToStation);
        String accessDesc = accessMins + (drivingToStation ? "m drive" : "m walk");

        String originKey = railStation.stationName().toLowerCase(Locale.ROOT);
        double[] originStationCoords = stationCoordinates.get(originKey);
        if (propCoords != null && propCoords.length >= 2 && originStationCoords != null
                && RiverClydeTopology.crossesRiverClyde(propCoords[0], propCoords[1], originStationCoords[0], originStationCoords[1])) {
            int clydePenalty = RiverClydeTopology.crossingPenaltyMins(
                propCoords[0], propCoords[1], originStationCoords[0], originStationCoords[1], drivingToStation);
            accessMins += clydePenalty;
            accessDesc = accessMins + (drivingToStation ? "m drive (" : "m walk (")
                + RiverClydeTopology.crossingLabel(propCoords[0], propCoords[1], originStationCoords[0], originStationCoords[1]) + ")";
        }

        boolean isQueenStLine = Boolean.TRUE.equals(stationTerminatesQueenStHigh.get(originKey))
            || "NORTH_CLYDE".equals(stationCorridorGroup.get(originKey));
        String cityHubName = Boolean.TRUE.equals(stationTerminatesQueenStHigh.get(originKey))
            ? "Glasgow Queen Street"
            : "Glasgow Central";

        TargetTransitAnchor anchor = resolveTargetAnchor(targetLabel, targetLower, targetCoords);
        NearestStationMatch targetRailMatch = anchor.nearestRail();
        StationProfile targetStation = targetRailMatch.station();
        String targetStationKey = targetStation.stationName().toLowerCase(Locale.ROOT);
        double[] targetStationCoords = stationCoordinates.get(targetStationKey);
        double targetEgressMiles = targetRailMatch.distanceToStationMiles();
        int targetEgressMins = targetEgressMiles <= 0.35 ? 2 : (int) Math.ceil(targetEgressMiles * 15.0);

        String normTargetLower = targetLower != null ? targetLower.toLowerCase(Locale.ROOT) : "";
        boolean targetIsCentral = normTargetLower.contains("glasgow central") || "glasgow".equals(normTargetLower)
            || normTargetLower.contains("st enoch") || normTargetLower.contains("argyle");
        boolean targetIsQueenSt = normTargetLower.contains("queen street") || normTargetLower.contains("queen st")
            || normTargetLower.contains("buchanan");
        boolean targetIsIntercity = normTargetLower.contains("edinburgh") || normTargetLower.contains("stirling");

        int trainMins;
        int freq = railStation.trainsPerHourPeak();
        String routeDesc;

        String originCrs = resolveStationCrs(railStation.stationName());
        Set<String> routerTargetCrs = Set.of();
        String targetDisplayName = targetStation.stationName();
        if (targetIsCentral) {
            routerTargetCrs = Set.of("GLC", "GCL");
            targetDisplayName = "Glasgow Central";
            targetEgressMins = 0;
        } else if (targetIsQueenSt) {
            routerTargetCrs = Set.of("GLQ", "GQL");
            targetDisplayName = "Glasgow Queen St";
            targetEgressMins = 0;
        } else if (targetIsIntercity) {
            routerTargetCrs = resolveTargetCrsSet(normTargetLower);
            targetDisplayName = normTargetLower.contains("edinburgh") ? "Edinburgh Waverley" : "Stirling";
            targetEgressMins = 3;
        } else if (!(originKey.equals(targetStationKey) && targetEgressMiles <= 1.2)) {
            String tCrs = resolveStationCrs(targetStation.stationName());
            if (tCrs != null) {
                routerTargetCrs = Set.of(tCrs);
            }
        }

        Optional<ScotRailJourneyRouter.RoutedJourney> timetableRoute =
            (originCrs != null && !routerTargetCrs.isEmpty() && scotRailRouter != null)
                ? scotRailRouter.route(originCrs, routerTargetCrs)
                : Optional.empty();

        if (!targetIsCentral && !targetIsQueenSt && !targetIsIntercity
                && originKey.equals(targetStationKey) && targetEgressMiles <= 1.2) {
            trainMins = 0;
            freq = Math.max(freq, 6);
            routeDesc = String.format(Locale.ROOT, "🚆 Local station %s (%s, %.1f mi)", railStation.stationName(), accessDesc, distToStation);
        } else if (timetableRoute.isPresent()) {
            ScotRailJourneyRouter.RoutedJourney j = timetableRoute.get();
            trainMins = j.totalMins();
            freq = j.peakTph();
            if (j.transferWalkMins() > 0 && j.changes() == 0) {
                routeDesc = String.format(Locale.ROOT,
                    "🚆 ScotRail %s → %s (%s) + %dm walk to %s + %s (%d/hr peak)",
                    railStation.stationName(), j.viaStationName(),
                    formatRailLegMins(j.railMins(), j.fastestRailMins(), "train"),
                    j.transferWalkMins(), targetDisplayName, accessDesc, freq);
            } else if (j.changes() == 0) {
                String prefix = (targetIsCentral || targetIsQueenSt || targetIsIntercity) ? "🚆 ScotRail " : "🚆 Direct ScotRail ";
                routeDesc = String.format(Locale.ROOT, "%s%s → %s (%s + %s, %d/hr peak)",
                    prefix, railStation.stationName(), targetDisplayName,
                    formatRailLegMins(j.railMins(), j.fastestRailMins(), "train"), accessDesc, freq);
            } else {
                routeDesc = String.format(Locale.ROOT, "🚆 ScotRail %s → %s → %s (%dm rail incl. change + %s, %d/hr)",
                    railStation.stationName(), j.viaStationName(), targetDisplayName, trainMins, accessDesc, freq);
            }
        } else if (targetIsCentral) {
            int hubTransfer = Boolean.TRUE.equals(stationTerminatesQueenStHigh.get(originKey)) ? QUEEN_ST_CENTRAL_WALK_MINS : 0;
            trainMins = railStation.typicalTrainToGlasgowCentralMins() + hubTransfer;
            int fastestWithTransfer = railStation.fastestTrainToGlasgowCentralMins() > 0
                ? railStation.fastestTrainToGlasgowCentralMins() + hubTransfer
                : 0;
            if (hubTransfer > 0) {
                routeDesc = String.format(Locale.ROOT,
                    "🚆 ScotRail %s → Glasgow Queen Street (%s) + %dm walk to Glasgow Central + %s (%d/hr peak)",
                    railStation.stationName(),
                    formatRailLegMins(railStation.typicalTrainToGlasgowCentralMins(), railStation.fastestTrainToGlasgowCentralMins(), "train"),
                    hubTransfer, accessDesc, freq);
            } else {
                routeDesc = String.format(Locale.ROOT, "🚆 ScotRail %s → Glasgow Central (%s + %s, %d/hr peak)",
                    railStation.stationName(), formatRailLegMins(trainMins, fastestWithTransfer, "train"), accessDesc, freq);
            }
        } else if (targetIsQueenSt) {
            int hubTransfer = isQueenStLine ? 0 : QUEEN_ST_CENTRAL_WALK_MINS;
            trainMins = railStation.typicalTrainToGlasgowCentralMins() + hubTransfer;
            int fastestWithTransfer = railStation.fastestTrainToGlasgowCentralMins() > 0
                ? railStation.fastestTrainToGlasgowCentralMins() + hubTransfer
                : 0;
            if (hubTransfer > 0) {
                routeDesc = String.format(Locale.ROOT,
                    "🚆 ScotRail %s → Glasgow Central (%s) + %dm walk to Glasgow Queen St + %s (%d/hr peak)",
                    railStation.stationName(),
                    formatRailLegMins(railStation.typicalTrainToGlasgowCentralMins(), railStation.fastestTrainToGlasgowCentralMins(), "train"),
                    hubTransfer, accessDesc, freq);
            } else {
                routeDesc = String.format(Locale.ROOT, "🚆 ScotRail %s → Glasgow Queen St (%s + %s, %d/hr peak)",
                    railStation.stationName(), formatRailLegMins(trainMins, fastestWithTransfer, "rail"), accessDesc, freq);
            }
        } else {
            RailBranchGraph.RailJourney journey = RailBranchGraph.computeJourney(
                originKey, railStation, originStationCoords,
                targetStationKey, targetStation, targetStationCoords,
                stationRegistry, stationCoordinates, stationServedLines, stationTerminatesQueenStHigh,
                cityHubName
            );
            trainMins = journey.inVehicleMins();
            freq = journey.peakFreqPerHour();
            if (journey.directThrough()) {
                String viaSuffix = journey.viaHub() != null ? (" via " + journey.viaHub()) : "";
                routeDesc = String.format(Locale.ROOT, "🚆 Direct ScotRail %s → %s%s (%dm train + %s, %d/hr peak)",
                    railStation.stationName(), targetStation.stationName(), viaSuffix, trainMins, accessDesc, freq);
            } else {
                routeDesc = String.format(Locale.ROOT, "🚆 ScotRail %s → %s → %s (%dm rail incl. change, %d/hr)",
                    railStation.stationName(), journey.viaHub(), targetStation.stationName(), trainMins, freq);
            }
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
            double[] targetCoords,
            boolean allowRailInterchange) {

        if (!isValidCoordinates(propCoords[0], propCoords[1]) || !isValidCoordinates(targetCoords[0], targetCoords[1])) {
            return null;
        }

        SubwayHub nearestOriginSubway = null;
        double distPropToSubway = Double.MAX_VALUE;
        double bestOriginEffective = Double.MAX_VALUE;
        SubwayHub nearestPrSubway = null;
        double distPropToPrSubway = Double.MAX_VALUE;
        double bestPrEffective = Double.MAX_VALUE;
        for (SubwayHub hub : subwayRegistry.values()) {
            double d = haversineMiles(propCoords[0], propCoords[1], hub.lat(), hub.lon());
            double effectiveDist = d + RiverClydeTopology.crossingPenaltyMiles(propCoords[0], propCoords[1], hub.lat(), hub.lon());
            if (effectiveDist < bestOriginEffective) {
                bestOriginEffective = effectiveDist;
                distPropToSubway = d;
                nearestOriginSubway = hub;
            }
            if (hub.hasParkAndRide() && effectiveDist < bestPrEffective) {
                bestPrEffective = effectiveDist;
                distPropToPrSubway = d;
                nearestPrSubway = hub;
            }
        }

        TargetTransitAnchor anchor = resolveTargetAnchor(targetLabel, targetLower, targetCoords);
        SubwayHub nearestTargetSubway = anchor.nearestSubway();
        double distTargetToSubway = anchor.nearestSubwayDistMiles();

        if (nearestOriginSubway == null || nearestTargetSubway == null) {
            return null;
        }

        int subwayFreq = 15; // SPT Glasgow Subway runs every 4 minutes at peak (15 services/hr)
        int targetEgressMins = distTargetToSubway <= 0.4 ? 2 : (int) Math.ceil(distTargetToSubway * 16.0);

        // Option A: Walk to nearest Subway station OR drive to an actual SPT Subway P&R hub (never assume driving to non-P&R urban Subway hubs)
        int walkHops = subwayCircleHops(nearestOriginSubway.circleIndex(), nearestTargetSubway.circleIndex());
        int walkRideMins = subwayCircleRideMins(walkHops);
        int walkAccessMins = Math.max(2, (int) Math.round(distPropToSubway * 1.22 * 19.0) + 2)
            + RiverClydeTopology.crossingPenaltyMins(propCoords[0], propCoords[1], nearestOriginSubway.lat(), nearestOriginSubway.lon(), false);
        int walkDirectDoorMins = walkAccessMins + walkRideMins + targetEgressMins;

        SubwayHub chosenDirectHub = nearestOriginSubway;
        double chosenDirectDist = distPropToSubway;
        int chosenDirectHops = walkHops;
        int chosenDirectRideMins = walkRideMins;
        int directSubwayDoorMins = walkDirectDoorMins;
        String accessTag = distPropToSubway <= 0.7 ? "walk" : "walk to Subway";

        if (distPropToSubway > 0.7 && nearestPrSubway != null) {
            int prHops = subwayCircleHops(nearestPrSubway.circleIndex(), nearestTargetSubway.circleIndex());
            int prRideMins = subwayCircleRideMins(prHops);
            int prDriveAccessMins = (int) Math.ceil(distPropToPrSubway * 3.8) + 6
                + RiverClydeTopology.crossingPenaltyMins(propCoords[0], propCoords[1], nearestPrSubway.lat(), nearestPrSubway.lon(), true);
            int prDirectDoorMins = prDriveAccessMins + prRideMins + targetEgressMins;
            if (prDirectDoorMins < walkDirectDoorMins) {
                chosenDirectHub = nearestPrSubway;
                chosenDirectDist = distPropToPrSubway;
                chosenDirectHops = prHops;
                chosenDirectRideMins = prRideMins;
                directSubwayDoorMins = prDirectDoorMins;
                accessTag = "drive to Subway P&R";
            }
        }

        // Option B: ScotRail into Partick / St Enoch / Buchanan St + SPT Subway transfer
        if (allowRailInterchange && nearestRail != null && nearestRail.stationName() != null) {
            String originRailKey = nearestRail.stationName().toLowerCase(Locale.ROOT);
            SubwayHub interchangeHub = "NORTH_CLYDE".equals(stationCorridorGroup.get(originRailKey))
                ? subwayRegistry.get("partick rail & subway hub")
                : (Boolean.TRUE.equals(stationTerminatesQueenStHigh.get(originRailKey))
                    ? subwayRegistry.get("buchanan street subway")
                    : subwayRegistry.get("st enoch subway"));
            if (interchangeHub == null) {
                interchangeHub = nearestOriginSubway;
            }

            int shortestInterchangeHops = subwayCircleHops(interchangeHub.circleIndex(), nearestTargetSubway.circleIndex());
            int subwayLegFromRail = shortestInterchangeHops == 0 ? 0 : subwayCircleRideMins(shortestInterchangeHops);

            double railDist = bestStationDist > 0 ? bestStationDist : entity.getDistanceToStationMiles();
            int railAccessMins = estimateStationAccessMins(railDist);
            double[] railCoords = stationCoordinates.get(originRailKey);
            if (propCoords != null && propCoords.length >= 2 && railCoords != null) {
                railAccessMins += RiverClydeTopology.crossingPenaltyMins(
                    propCoords[0], propCoords[1], railCoords[0], railCoords[1], railDist > WALKABLE_STATION_MAX_MILES
                );
            }
            int railPlusSubwayRide = nearestRail.typicalTrainToGlasgowCentralMins() + 4 + subwayLegFromRail;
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
                    String.format(Locale.ROOT, "🚆+🚇 ScotRail %s → %s → %s (%dm total, %d/hr peak)",
                        nearestRail.stationName(), interchangeHub.name().replace(" Subway", ""), nearestTargetSubway.name(), railPlusSubwayDoorMins, combinedFreq),
                    effective
                );
            }
        }

        double effective = directSubwayDoorMins + (30.0 / subwayFreq);
        return new ModeOption(
            "Subway",
            chosenDirectHub.name() + " (" + roundOneDecimal(chosenDirectDist) + " mi)",
            chosenDirectRideMins,
            directSubwayDoorMins,
            subwayFreq,
            "Every 4 mins (15/hr)",
            String.format(Locale.ROOT, "🚇 SPT Subway %s → %s (%s, %dm circle ride, %d stops, 15/hr peak)",
                chosenDirectHub.name(), nearestTargetSubway.name(), accessTag, chosenDirectRideMins, chosenDirectHops),
            effective
        );
    }

    private static int subwayCircleHops(int fromIdx, int toIdx) {
        int hopDiff = Math.abs(fromIdx - toIdx);
        return Math.min(hopDiff, 15 - hopDiff);
    }

    private static int subwayCircleRideMins(int shortestHops) {
        return shortestHops == 0 ? 2 : Math.max(3, (int) Math.round(shortestHops * 1.6) + 2);
    }

    private ModeOption evaluateBusOption(
            IndexedPropertyEntity entity,
            double[] propCoords,
            String targetLabel,
            String targetLower,
            double distToTargetMiles) {
        return evaluateBusOption(entity, propCoords, targetLabel, targetLower, distToTargetMiles, resolveCenterCoordinates(targetLabel), null);
    }

    private ModeOption evaluateBusOption(
            IndexedPropertyEntity entity,
            double[] propCoords,
            String targetLabel,
            String targetLower,
            double distToTargetMiles,
            OsmOverpassTransitClient.NearbyBusTransitInfo preFetchedOsmBus) {
        return evaluateBusOption(entity, propCoords, targetLabel, targetLower, distToTargetMiles, resolveCenterCoordinates(targetLabel), preFetchedOsmBus);
    }

    private ModeOption evaluateBusOption(
            IndexedPropertyEntity entity,
            double[] propCoords,
            String targetLabel,
            String targetLower,
            double distToTargetMiles,
            double[] targetCoords,
            OsmOverpassTransitClient.NearbyBusTransitInfo preFetchedOsmBus) {

        String addrLower = ((entity.getAddress() != null ? entity.getAddress() : "")
            + " " + (entity.getNearestStationName() != null ? entity.getNearestStationName() : "")).toLowerCase(Locale.ROOT);
        String fallbackCorridor = resolveBusCorridorName(addrLower, targetLower != null ? targetLower : "");

        OsmOverpassTransitClient.NearbyBusTransitInfo osmBus = preFetchedOsmBus;
        if (osmBus == null) {
            if (Boolean.TRUE.equals(entity.getBusOsmVerified())
                    && entity.getNearestBusStopName() != null && !entity.getNearestBusStopName().isBlank()) {
                List<String> routes = (entity.getBusRouteRefs() == null || entity.getBusRouteRefs().isBlank())
                    ? List.of()
                    : Arrays.stream(entity.getBusRouteRefs().split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .toList();
                osmBus = new OsmOverpassTransitClient.NearbyBusTransitInfo(
                    true,
                    entity.getNearestBusStopName(),
                    entity.getDistanceToBusStopMiles() == null ? 0.35 : entity.getDistanceToBusStopMiles(),
                    entity.getWalkToBusStopMins() == null ? 7 : entity.getWalkToBusStopMins(),
                    2,
                    routes,
                    entity.getBusPrimaryOperator() == null ? fallbackCorridor : entity.getBusPrimaryOperator(),
                    entity.getBusFrequencyPeakPerHour() == null ? 5 : entity.getBusFrequencyPeakPerHour()
                );
            } else {
                // Pure in-memory cache or conservative deterministic corridor fallback — ignore stale unverified DB stops
                osmBus = osmTransitClient.lookupCachedOrFallback(
                    propCoords[0], propCoords[1], distToTargetMiles, fallbackCorridor
                );
            }
        }

        int busFreq = osmBus.estimatedPeakBusesPerHour();
        int walkMins = osmBus.walkToStopMins();
        int clydePenalty = (isValidCoordinates(propCoords[0], propCoords[1])
                && targetCoords != null && targetCoords.length >= 2 && isValidCoordinates(targetCoords[0], targetCoords[1]))
            ? RiverClydeTopology.crossingPenaltyMins(propCoords[0], propCoords[1], targetCoords[0], targetCoords[1], true)
            : 0;
        int crossCityInterchange = (targetCoords != null && RailBranchGraph.isOppositeSideOfCityCentre(propCoords, targetCoords))
            ? 10
            : 0;
        int egressWalkMins = 3;
        int inBusMins = Math.max(8, (int) Math.round(distToTargetMiles * 6.0) + 6) + clydePenalty + crossCityInterchange;
        int doorToTargetMins = walkMins + inBusMins + egressWalkMins;

        String routeBadge;
        if (!osmBus.routeRefs().isEmpty()) {
            List<String> topRoutes = osmBus.routeRefs().subList(0, Math.min(4, osmBus.routeRefs().size()));
            routeBadge = osmBus.primaryOperator() + " Routes " + String.join("/", topRoutes);
        } else {
            routeBadge = osmBus.primaryOperator();
        }

        String stopDisplay = osmBus.nearestStopName() + " (" + osmBus.nearestStopDistanceMiles() + " mi, " + walkMins + "m walk)";
        String osmTag = osmBus.osmVerified() ? " [NaPTAN/OSM]" : "";
        String routeDesc = String.format(Locale.ROOT, "🚌 %s from %s → %s (%dm bus + %dm walk, %d/hr)%s",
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
     * Resolves bus transit stop and corridor data without mutating an entity (safe for async producer stages).
     */
    public OsmOverpassTransitClient.NearbyBusTransitInfo resolveBusInfo(
            double latitude,
            double longitude,
            double distanceFromCentralMiles,
            String address,
            String nearestStationName) {
        if (!isValidCoordinates(latitude, longitude)) return null;
        String addrLower = ((address != null ? address : "")
            + " " + (nearestStationName != null ? nearestStationName : "")).toLowerCase(Locale.ROOT);
        String fallbackCorridor = resolveBusCorridorName(addrLower, "glasgow central");
        return osmTransitClient.lookupNearbyBusStops(latitude, longitude, distanceFromCentralMiles, fallbackCorridor);
    }

    /**
     * Pure in-memory setter applying pre-resolved bus transit metadata onto an entity.
     */
    public void applyBusInfo(IndexedPropertyEntity entity, OsmOverpassTransitClient.NearbyBusTransitInfo bus) {
        if (entity == null || bus == null) return;
        if (!bus.osmVerified()) {
            entity.setBusOsmVerified(false);
            return;
        }
        entity.setNearestBusStopName(bus.nearestStopName());
        entity.setDistanceToBusStopMiles(bus.nearestStopDistanceMiles());
        entity.setWalkToBusStopMins(bus.walkToStopMins());
        entity.setBusFrequencyPeakPerHour(bus.estimatedPeakBusesPerHour());
        entity.setBusRouteRefs(bus.routeRefs() != null ? String.join(", ", bus.routeRefs()) : "");
        entity.setBusPrimaryOperator(bus.primaryOperator());
        entity.setBusOsmVerified(true);
    }

    /**
     * Resolves bus transit stop and corridor data at index time.
     * Stored on the entity so future ranking passes are 100% pure in-memory.
     */
    public void resolveAndPopulateBusInfo(IndexedPropertyEntity entity) {
        if (entity == null) return;
        OsmOverpassTransitClient.NearbyBusTransitInfo bus = resolveBusInfo(
            entity.getLatitude(),
            entity.getLongitude(),
            entity.getDistanceFromGlasgowCentralMiles(),
            entity.getAddress(),
            entity.getNearestStationName()
        );
        applyBusInfo(entity, bus);
    }

    /**
     * Pure in-memory startup/offline bus metadata population using only the local OSM disk/memory cache.
     * Guaranteed never to perform HTTP calls to Overpass API.
     */
    public void resolveCachedBusInfoOnly(IndexedPropertyEntity entity) {
        if (entity == null || osmTransitClient == null) return;
        OsmOverpassTransitClient.NearbyBusTransitInfo cached =
            osmTransitClient.getCached(entity.getLatitude(), entity.getLongitude());
        if (cached != null && cached.osmVerified()) {
            applyBusInfo(entity, cached);
        }
    }

    public boolean sameRailCorridor(String originKey, String targetStationKey) {
        if (originKey == null || targetStationKey == null) return false;
        String o = originKey.toLowerCase(Locale.ROOT).trim();
        String t = targetStationKey.toLowerCase(Locale.ROOT).trim();
        Set<String> originLines = stationServedLines.get(o);
        Set<String> targetLines = stationServedLines.get(t);
        if (originLines != null && !originLines.isEmpty() && targetLines != null && !targetLines.isEmpty()) {
            return originLines.stream().anyMatch(targetLines::contains);
        }
        String g1 = stationCorridorGroup.get(o);
        String g2 = stationCorridorGroup.get(t);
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
        if (!isValidCoordinates(lat, lon)) {
            StationProfile fallback = resolveStation(addressFallback);
            return new NearestStationMatch(fallback, 0.7, 7.5);
        }
        double distFromCentral = roundOneDecimal(haversineMiles(GLASGOW_CENTRAL_LAT, GLASGOW_CENTRAL_LON, lat, lon));
        StationProfile bestStation = null;
        double bestRawDist = Double.MAX_VALUE;
        double bestEffectiveDist = Double.MAX_VALUE;

        for (Map.Entry<String, double[]> entry : stationCoordinates.entrySet()) {
            double[] coords = entry.getValue();
            double d = haversineMiles(lat, lon, coords[0], coords[1]);
            double effective = d + RiverClydeTopology.crossingPenaltyMiles(lat, lon, coords[0], coords[1]);
            if (effective < bestEffectiveDist) {
                bestEffectiveDist = effective;
                bestRawDist = d;
                bestStation = stationRegistry.get(entry.getKey());
            }
        }
        if (bestStation == null) {
            bestStation = resolveStation(addressFallback);
            bestRawDist = 0.8;
        }
        return new NearestStationMatch(bestStation, roundOneDecimal(Math.max(0.1, bestRawDist)), distFromCentral);
    }

    public static double haversineMiles(double lat1, double lon1, double lat2, double lon2) {
        double rMiles = 3958.8;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        double clampedA = Math.min(1.0, Math.max(0.0, a));
        double c = 2 * Math.atan2(Math.sqrt(clampedA), Math.sqrt(1.0 - clampedA));
        return rMiles * c;
    }

    static double roundOneDecimal(double val) {
        return Math.round(val * 10.0) / 10.0;
    }

    static int estimateStationAccessMins(double distMiles) {
        if (distMiles <= WALKABLE_STATION_MAX_MILES) {
            // Walkable station access (~3.1 mph with 1.22x street factor + 2m platform entry)
            return Math.max(3, (int) Math.round(distMiles * 1.22 * 19.0) + 2);
        }
        // Car / drop-off / Park & Ride access (~20 mph with 1.3x road detour + 5m park & walk to platform)
        return (int) Math.ceil(distMiles * 1.3 * 3.0) + 5;
    }

    private static String formatRailLegMins(int typicalMins, int fastestMins, String noun) {
        if (fastestMins > 0 && fastestMins < typicalMins) {
            return String.format(Locale.ROOT, "%dm %s (%dm fastest)", typicalMins, noun, fastestMins);
        }
        return typicalMins + "m " + noun;
    }

    public int calculateDoorToCentralMins(double distanceToStationMiles, StationProfile station) {
        int accessMins = estimateStationAccessMins(distanceToStationMiles);
        if (station == null) {
            return accessMins;
        }
        String originCrs = resolveStationCrs(station.stationName());
        if (originCrs != null && scotRailRouter != null) {
            Optional<ScotRailJourneyRouter.RoutedJourney> routed = scotRailRouter.route(originCrs, Set.of("GLC", "GCL"));
            if (routed.isPresent()) {
                return accessMins + routed.get().totalMins();
            }
        }
        String originKey = station.stationName() != null ? station.stationName().toLowerCase(Locale.ROOT) : "";
        int fallbackTransfer = Boolean.TRUE.equals(stationTerminatesQueenStHigh.get(originKey)) ? QUEEN_ST_CENTRAL_WALK_MINS : 0;
        return accessMins + station.typicalTrainToGlasgowCentralMins() + fallbackTransfer;
    }

    /**
     * Builds a 100% tool-grounded multi-modal transit dossier for a single property to feed into the local Ollama LLM.
     * Combines the top 3 nearest ScotRail stations (143-station registry), top SPT Subway hub / P&R (15-station loop),
     * live OpenStreetMap Overpass / UK NaPTAN bus stops & routes, and transport sentences from the estate-agent listing.
     */
    public String buildGroundedCommuteDossier(
            IndexedPropertyEntity entity,
            String targetLocation,
            List<String> allowedModes) {

        String targetLabel = (targetLocation == null || targetLocation.isBlank()) ? "Glasgow Central" : targetLocation.trim();
        String targetLower = targetLabel.toLowerCase(Locale.ROOT);
        StationProfile fallbackRail = resolveStation(entity != null ? entity.getNearestStationName() : null);
        double[] propCoords = resolveEffectivePropertyCoords(entity, fallbackRail);
        double[] targetCoords = resolveCenterCoordinates(targetLabel);
        double distToTarget = roundOneDecimal(haversineMiles(propCoords[0], propCoords[1], targetCoords[0], targetCoords[1]));

        StringBuilder sb = new StringBuilder();
        sb.append("PROPERTY: ").append(entity.getTitle()).append(" (").append(entity.getAddress()).append(")\n");
        sb.append(String.format(Locale.ROOT, "COORDINATES: (%.4f, %.4f) | TARGET DESTINATION: %s (%.1f miles straight-line)\n\n",
            propCoords[0], propCoords[1], targetLabel, distToTarget));

        // 1. Top 3 Nearest ScotRail Stations
        List<StationDist> nearbyStations = findNearbyCandidateStations(propCoords[0], propCoords[1], 3.5, 3);
        if (nearbyStations.isEmpty() && fallbackRail != null) {
            nearbyStations = List.of(new StationDist(fallbackRail, entity.getDistanceToStationMiles() > 0 ? entity.getDistanceToStationMiles() : 0.7));
        }

        sb.append("1. TOP 3 NEAREST SCOTRAIL STATIONS (VERIFIED TIMETABLE & ACCESSIBILITY DATA):\n");
        for (int i = 0; i < Math.min(3, nearbyStations.size()); i++) {
            StationDist sd = nearbyStations.get(i);
            StationProfile st = sd.station();

            ModeOption railOpt = evaluateSingleStationTrainOption(st, sd.distMiles(), propCoords, targetLabel, targetLower, targetCoords);
            String accessMode = sd.distMiles() <= WALKABLE_STATION_MAX_MILES ? "Walkable" : "Drive / Park & Ride";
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

            String fastestNote = (st.fastestTrainToGlasgowCentralMins() > 0
                    && st.fastestTrainToGlasgowCentralMins() < st.typicalTrainToGlasgowCentralMins())
                ? String.format(Locale.ROOT, ", %dm fastest", st.fastestTrainToGlasgowCentralMins())
                : "";
            sb.append(String.format(Locale.ROOT,
                "   - Option #%d: %s Station (%.1f mi — %s) | Line: %s | Route to %s: %d mins door-to-target (%d mins on train%s, %s peak) | Parking: %s | Step-Free ORR Category %s (%s)%s%s%s\n",
                i + 1, st.stationName(), sd.distMiles(), accessMode, st.corridor(), targetLabel,
                railOpt.doorToTargetMins(), railOpt.inVehicleMins(), fastestNote, railOpt.frequencyLabel(),
                parkingInfo, st.accessibilityCategory(), st.accessibilityNotes(),
                locationPart, facilitiesPart, paidParkingPart
            ));
        }

        // 2. SPT Glasgow Subway & Rail+Subway Interchange
        StationProfile closestRail = nearbyStations.isEmpty() ? fallbackRail : nearbyStations.get(0).station();
        double closestRailDist = nearbyStations.isEmpty() ? entity.getDistanceToStationMiles() : nearbyStations.get(0).distMiles();
        ModeOption subwayOpt = evaluateSubwayOption(entity, closestRail, closestRailDist, propCoords, targetLabel, targetLower, targetCoords, true);
        sb.append("\n2. SPT GLASGOW SUBWAY / RAIL+SUBWAY OPTION:\n");
        if (subwayOpt != null) {
            sb.append(String.format(Locale.ROOT,
                "   - Mode: %s | Stop: %s | Door-to-%s: %d mins (%d mins in-vehicle) | Frequency: %s | Summary: %s\n",
                subwayOpt.mode(), subwayOpt.stopName(), targetLabel, subwayOpt.doorToTargetMins(),
                subwayOpt.inVehicleMins(), subwayOpt.frequencyLabel(), subwayOpt.routeSummary()
            ));
        } else {
            sb.append("   - Subway route unavailable (missing valid coordinates).\n");
        }

        // 3. OpenStreetMap Overpass / UK NaPTAN Bus Stops & Routes (pass live osmBus directly to evaluateBusOption)
        String closestRailName = closestRail != null && closestRail.stationName() != null ? closestRail.stationName() : "";
        String addrLower = ((entity.getAddress() != null ? entity.getAddress() : "") + " " + closestRailName).toLowerCase(Locale.ROOT);
        OsmOverpassTransitClient.NearbyBusTransitInfo osmBus = osmTransitClient.lookupNearbyBusStops(
            propCoords[0], propCoords[1], distToTarget, resolveBusCorridorName(addrLower, targetLower)
        );
        ModeOption busOpt = evaluateBusOption(entity, propCoords, targetLabel, targetLower, distToTarget, targetCoords, osmBus);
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
            String lower = clean.toLowerCase(Locale.ROOT);
            if (keywords.stream().anyMatch(lower::contains)) {
                matches.add(clean);
                if (matches.size() >= 5) break;
            }
        }
        return matches;
    }
}
