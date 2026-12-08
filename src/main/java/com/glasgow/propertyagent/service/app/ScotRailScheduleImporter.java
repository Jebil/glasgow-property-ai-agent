package com.glasgow.propertyagent.service.app;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Compiles official Network Rail NTROD JSON schedule extracts ({@code toc-full.gz}) into a compact,
 * deterministic weekday timetable resource ({@code scotrail-timetable.json}) covering Greater Glasgow &
 * Strathclyde stations and terminal footpath links.
 */
public final class ScotRailScheduleImporter {

    private static final Logger log = LoggerFactory.getLogger(ScotRailScheduleImporter.class);
    private static final Pattern CRS_PATTERN = Pattern.compile("CRS:\\s*([A-Z]{3})");
    private static final Set<String> PASSENGER_CATEGORIES = Set.of("OO", "XX");
    private static final Map<String, String> CORE_HUBS = Map.ofEntries(
        Map.entry("GLC", "Glasgow Central"),
        Map.entry("GCL", "Glasgow Central Low Level"),
        Map.entry("GLQ", "Glasgow Queen Street"),
        Map.entry("GQL", "Glasgow Queen Street Low Level"),
        Map.entry("EDB", "Edinburgh Waverley"),
        Map.entry("STG", "Stirling"),
        Map.entry("FKK", "Falkirk High"),
        Map.entry("FKG", "Falkirk Grahamston")
    );

    private record PublicStop(String crs, int depMins, int arrMins) {}

    private record RawSchedule(
        String uid,
        String stp,
        String startDate,
        String endDate,
        String daysRuns,
        List<PublicStop> stops
    ) {}

    private static final class PairAccumulator {
        final List<Integer> peakDurations = new ArrayList<>();
        final List<Integer> daytimeDurations = new ArrayList<>();
        final List<Integer> allDurations = new ArrayList<>();

        void add(int depMins, int durMins) {
            allDurations.add(durMins);
            if (depMins >= 390 && depMins <= 1200) {
                daytimeDurations.add(durMins);
            }
            if (depMins >= 420 && depMins <= 570) {
                peakDurations.add(durMins);
            }
        }

        ScotRailJourneyRouter.DirectEdge toEdge(String from, String to) {
            List<Integer> speedBase = !daytimeDurations.isEmpty() ? daytimeDurations : allDurations;
            int fastest = speedBase.stream().mapToInt(Integer::intValue).min().orElse(0);
            int max = speedBase.stream().mapToInt(Integer::intValue).max().orElse(fastest);

            List<Integer> typicalBase = peakDurations.size() >= 2
                ? peakDurations
                : (!daytimeDurations.isEmpty() ? daytimeDurations : allDurations);
            int typical = median(typicalBase);
            int peakTph = peakDurations.isEmpty() ? 0 : Math.max(1, (int) Math.round(peakDurations.size() / 2.5));
            int daytimeTph = daytimeDurations.isEmpty() ? 0 : Math.max(1, (int) Math.round(daytimeDurations.size() / 13.5));
            return new ScotRailJourneyRouter.DirectEdge(
                from, to, fastest, typical, max, peakTph, daytimeTph, allDurations.size()
            );
        }

        private static int median(List<Integer> values) {
            if (values == null || values.isEmpty()) return 0;
            List<Integer> sorted = new ArrayList<>(values);
            Collections.sort(sorted);
            int mid = sorted.size() / 2;
            if (sorted.size() % 2 == 1) {
                return sorted.get(mid);
            }
            return (int) Math.round((sorted.get(mid - 1) + sorted.get(mid)) / 2.0);
        }
    }

    private ScotRailScheduleImporter() {}

    public static void main(String[] args) throws IOException {
        Path ntrodPath = args.length > 0 ? Path.of(args[0]) : Path.of("data", "rail-schedule", "toc-full.gz");
        Path transitNetworkPath = args.length > 1
            ? Path.of(args[1])
            : Path.of("src", "main", "resources", "data", "glasgow-transit-network.json");
        Path outputPath = args.length > 2
            ? Path.of(args[2])
            : Path.of("src", "main", "resources", "data", "scotrail-timetable.json");

        ScotRailJourneyRouter.TimetableData result = compileTimetable(ntrodPath, transitNetworkPath, outputPath);
        System.out.printf(Locale.ROOT,
            "Compiled ScotRail timetable -> %s (%d stations, %d direct links, %d weekday trains, refDate=%s)%n",
            outputPath,
            result.stations().size(),
            result.edges().size(),
            result.metadata().activeTrainCount(),
            result.metadata().referenceDate());
    }

    public static ScotRailJourneyRouter.TimetableData compileTimetable(
            Path ntrodPath,
            Path transitNetworkJsonPath,
            Path outputTimetableJsonPath) throws IOException {
        ObjectMapper mapper = JsonMapper.builder()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .build();
        Map<String, String> trackedNames = loadTrackedStations(mapper, transitNetworkJsonPath);
        ScotRailJourneyRouter.TimetableData data;
        try (InputStream rawIn = openPossiblyGzipped(ntrodPath)) {
            data = compileFromStream(mapper, rawIn, trackedNames);
        }
        if (outputTimetableJsonPath != null) {
            if (outputTimetableJsonPath.getParent() != null) {
                Files.createDirectories(outputTimetableJsonPath.getParent());
            }
            mapper.writeValue(outputTimetableJsonPath.toFile(), data);
        }
        return data;
    }

    public static ScotRailJourneyRouter.TimetableData compileTimetableUsingClasspathStations(
            Path ntrodPath,
            Path outputTimetableJsonPath) throws IOException {
        ObjectMapper mapper = JsonMapper.builder()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .build();
        Map<String, String> trackedNames = loadTrackedStationsFromClasspath(mapper);
        ScotRailJourneyRouter.TimetableData data;
        try (InputStream rawIn = openPossiblyGzipped(ntrodPath)) {
            data = compileFromStream(mapper, rawIn, trackedNames);
        }
        if (outputTimetableJsonPath != null) {
            if (outputTimetableJsonPath.getParent() != null) {
                Files.createDirectories(outputTimetableJsonPath.getParent());
            }
            mapper.writeValue(outputTimetableJsonPath.toFile(), data);
        }
        return data;
    }

    public static ScotRailJourneyRouter.TimetableData compileFromStream(
            ObjectMapper mapper,
            InputStream ntrodNdjsonStream,
            Map<String, String> trackedStationNames) throws IOException {
        Map<String, String> crsNames = new LinkedHashMap<>();
        if (trackedStationNames != null) {
            trackedStationNames.forEach((k, v) -> {
                if (k != null && !k.isBlank()) {
                    crsNames.put(k.trim().toUpperCase(Locale.ROOT), v != null && !v.isBlank() ? v.trim() : k.trim().toUpperCase(Locale.ROOT));
                }
            });
        }
        CORE_HUBS.forEach((crs, name) -> crsNames.putIfAbsent(crs, name));

        String sequence = "";
        LocalDate feedDate = null;
        Map<String, String> tiplocToCrs = new LinkedHashMap<>();
        List<RawSchedule> srSchedules = new ArrayList<>();

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(ntrodNdjsonStream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;

                if (trimmed.startsWith("{\"JsonTimetableV1\"")) {
                    JsonNode root = mapper.readTree(trimmed).path("JsonTimetableV1");
                    long ts = root.path("timestamp").asLong(0L);
                    if (ts > 0L) {
                        feedDate = Instant.ofEpochSecond(ts).atZone(ZoneOffset.UTC).toLocalDate();
                    }
                    sequence = root.path("Metadata").path("sequence").asString("");
                } else if (trimmed.startsWith("{\"TiplocV1\"")) {
                    JsonNode tip = mapper.readTree(trimmed).path("TiplocV1");
                    String tiploc = tip.path("tiploc_code").asString("").trim();
                    String crs = tip.path("crs_code").asString("").trim().toUpperCase(Locale.ROOT);
                    if (!tiploc.isEmpty() && !crs.isEmpty() && crsNames.containsKey(crs)) {
                        tiplocToCrs.put(tiploc, crs);
                    }
                } else if (trimmed.startsWith("{\"JsonScheduleV1\"")) {
                    JsonNode sched = mapper.readTree(trimmed).path("JsonScheduleV1");
                    if (!"SR".equalsIgnoreCase(sched.path("atoc_code").asString(""))) continue;
                    if (!"Y".equalsIgnoreCase(sched.path("applicable_timetable").asString(""))) continue;
                    JsonNode seg = sched.path("schedule_segment");
                    String cat = seg.path("CIF_train_category").asString("").trim().toUpperCase(Locale.ROOT);
                    if (!PASSENGER_CATEGORIES.contains(cat)) continue;

                    String uid = sched.path("CIF_train_uid").asString("").trim();
                    String stp = sched.path("CIF_stp_indicator").asString("P").trim().toUpperCase(Locale.ROOT);
                    String start = sched.path("schedule_start_date").asString("").trim();
                    String end = sched.path("schedule_end_date").asString("").trim();
                    String days = sched.path("schedule_days_runs").asString("").trim();
                    if (uid.isEmpty() || start.isEmpty() || end.isEmpty() || days.length() < 7) continue;

                    List<PublicStop> stops = extractPublicStops(seg.path("schedule_location"), tiplocToCrs);
                    if (stops.size() >= 2 || "C".equals(stp)) {
                        srSchedules.add(new RawSchedule(uid, stp, start, end, days, stops));
                    }
                }
            }
        }

        LocalDate refDate = chooseReferenceTuesday(feedDate, srSchedules);
        Map<String, RawSchedule> activeByUid = resolveActiveSchedulesForDate(refDate, srSchedules);

        Map<String, PairAccumulator> pairMap = new LinkedHashMap<>();
        int activeTrainCount = 0;
        for (RawSchedule sched : activeByUid.values()) {
            if (sched.stops().size() < 2) continue;
            activeTrainCount++;
            List<PublicStop> stops = sched.stops();
            for (int i = 0; i < stops.size() - 1; i++) {
                PublicStop origin = stops.get(i);
                int depMins = origin.depMins() >= 0 ? origin.depMins() : origin.arrMins();
                if (depMins < 0) continue;
                for (int j = i + 1; j < stops.size(); j++) {
                    PublicStop dest = stops.get(j);
                    if (origin.crs().equals(dest.crs())) continue;
                    int arrMins = dest.arrMins() >= 0 ? dest.arrMins() : dest.depMins();
                    if (arrMins < 0) continue;
                    int dur = arrMins - depMins;
                    if (dur < 1 || dur > 240) continue;
                    String key = origin.crs() + "->" + dest.crs();
                    pairMap.computeIfAbsent(key, k -> new PairAccumulator()).add(depMins, dur);
                }
            }
        }

        List<ScotRailJourneyRouter.StationNode> stations = crsNames.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .map(e -> new ScotRailJourneyRouter.StationNode(e.getKey(), e.getValue(), defaultMctMins(e.getKey())))
            .toList();

        List<ScotRailJourneyRouter.FootpathLink> footpaths = List.of(
            new ScotRailJourneyRouter.FootpathLink("GLC", "GCL", 4, 5),
            new ScotRailJourneyRouter.FootpathLink("GCL", "GLC", 4, 5),
            new ScotRailJourneyRouter.FootpathLink("GLQ", "GQL", 4, 5),
            new ScotRailJourneyRouter.FootpathLink("GQL", "GLQ", 4, 5),
            new ScotRailJourneyRouter.FootpathLink("GLQ", "GLC", 12, 15),
            new ScotRailJourneyRouter.FootpathLink("GLC", "GLQ", 12, 15),
            new ScotRailJourneyRouter.FootpathLink("GLQ", "GCL", 12, 15),
            new ScotRailJourneyRouter.FootpathLink("GCL", "GLQ", 12, 15),
            new ScotRailJourneyRouter.FootpathLink("GQL", "GLC", 12, 15),
            new ScotRailJourneyRouter.FootpathLink("GLC", "GQL", 12, 15),
            new ScotRailJourneyRouter.FootpathLink("GQL", "GCL", 12, 15),
            new ScotRailJourneyRouter.FootpathLink("GCL", "GQL", 12, 15)
        );

        List<ScotRailJourneyRouter.DirectEdge> edges = pairMap.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .map(e -> {
                int arrow = e.getKey().indexOf("->");
                return e.getValue().toEdge(e.getKey().substring(0, arrow), e.getKey().substring(arrow + 2));
            })
            .toList();

        ScotRailJourneyRouter.TimetableMetadata metadata = new ScotRailJourneyRouter.TimetableMetadata(
            "Network Rail NTROD Open Data (ATOC SR)",
            sequence,
            refDate.toString(),
            stations.size(),
            edges.size(),
            activeTrainCount
        );
        log.info("Compiled {} weekday SR schedules into {} stations and {} direct links (refDate={})",
            activeTrainCount, stations.size(), edges.size(), refDate);
        return new ScotRailJourneyRouter.TimetableData(metadata, stations, footpaths, edges);
    }

    static LocalDate chooseReferenceTuesday(LocalDate feedDate, List<RawSchedule> schedules) {
        LocalDate base = feedDate != null ? feedDate : LocalDate.of(2026, 12, 8);
        Set<LocalDate> candidates = new LinkedHashSet<>();
        LocalDate firstTuesday = base.with(TemporalAdjusters.nextOrSame(DayOfWeek.TUESDAY));
        candidates.add(firstTuesday);
        candidates.add(firstTuesday.plusWeeks(1));
        candidates.add(firstTuesday.plusWeeks(2));

        // If feed timestamps don't overlap synthetic test schedules, inspect schedule starts too
        String minStart = schedules.stream()
            .map(RawSchedule::startDate)
            .filter(s -> s != null && !s.isBlank())
            .min(Comparator.naturalOrder())
            .orElse("");
        if (!minStart.isEmpty()) {
            try {
                LocalDate parsedStart = LocalDate.parse(minStart);
                candidates.add(parsedStart.with(TemporalAdjusters.nextOrSame(DayOfWeek.TUESDAY)));
            } catch (Exception ignored) {
            }
        }

        LocalDate bestDate = firstTuesday;
        int bestCount = -1;
        for (LocalDate candidate : candidates) {
            String iso = candidate.toString();
            int dayIdx = candidate.getDayOfWeek().getValue() - 1; // 0=Mon, 1=Tue
            int count = 0;
            for (RawSchedule s : schedules) {
                if (isActiveOn(s, iso, dayIdx)) {
                    count++;
                }
            }
            if (count > bestCount) {
                bestCount = count;
                bestDate = candidate;
            }
        }
        return bestDate;
    }

    static Map<String, RawSchedule> resolveActiveSchedulesForDate(LocalDate refDate, List<RawSchedule> schedules) {
        String iso = refDate.toString();
        int dayIdx = refDate.getDayOfWeek().getValue() - 1;
        Map<String, RawSchedule> byUid = new LinkedHashMap<>();
        for (RawSchedule s : schedules) {
            if (!isActiveOn(s, iso, dayIdx)) continue;
            RawSchedule existing = byUid.get(s.uid());
            if (existing == null || stpRank(s.stp()) > stpRank(existing.stp())) {
                byUid.put(s.uid(), s);
            }
        }
        byUid.entrySet().removeIf(e -> "C".equals(e.getValue().stp()));
        return byUid;
    }

    private static boolean isActiveOn(RawSchedule s, String isoDate, int dayIdx) {
        if (s.daysRuns().length() <= dayIdx || s.daysRuns().charAt(dayIdx) != '1') {
            return false;
        }
        return isoDate.compareTo(s.startDate()) >= 0 && isoDate.compareTo(s.endDate()) <= 0;
    }

    private static int stpRank(String stp) {
        return switch (stp) {
            case "C" -> 4;
            case "O" -> 3;
            case "N" -> 2;
            default -> 1; // "P" permanent
        };
    }

    private static List<PublicStop> extractPublicStops(JsonNode locArr, Map<String, String> tiplocToCrs) {
        if (locArr == null || !locArr.isArray()) {
            return List.of();
        }
        List<PublicStop> out = new ArrayList<>();
        int dayOffset = 0;
        int prevRawMin = -1;
        for (JsonNode loc : locArr) {
            String pubDep = loc.path("public_departure").asString("");
            String pubArr = loc.path("public_arrival").asString("");
            if (pubDep.isBlank() && pubArr.isBlank()) {
                continue;
            }
            int rawDep = parseHhmm(pubDep);
            int rawArr = parseHhmm(pubArr);
            int probe = rawArr >= 0 ? rawArr : rawDep;
            if (probe >= 0) {
                if (prevRawMin >= 0 && (probe + 600) < prevRawMin) {
                    dayOffset += 1440;
                }
                prevRawMin = probe;
            }
            String crs = tiplocToCrs.get(loc.path("tiploc_code").asString("").trim());
            if (crs == null) {
                continue;
            }
            int dep = rawDep >= 0 ? (dayOffset + rawDep) : -1;
            int arr = rawArr >= 0 ? (dayOffset + rawArr) : -1;
            if (dep >= 0 || arr >= 0) {
                out.add(new PublicStop(crs, dep, arr));
            }
        }
        return out;
    }

    private static int parseHhmm(String raw) {
        if (raw == null || raw.length() < 4) return -1;
        String clean = raw.trim();
        if (clean.length() < 4) return -1;
        try {
            int hh = Integer.parseInt(clean.substring(0, 2));
            int mm = Integer.parseInt(clean.substring(2, 4));
            if (hh < 0 || hh > 23 || mm < 0 || mm > 59) return -1;
            return hh * 60 + mm;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static int defaultMctMins(String crs) {
        return ("GLC".equals(crs) || "GLQ".equals(crs)) ? 10 : 5;
    }

    private static Map<String, String> loadTrackedStations(ObjectMapper mapper, Path transitNetworkJsonPath) throws IOException {
        Map<String, String> map = new LinkedHashMap<>(CORE_HUBS);
        if (transitNetworkJsonPath != null && Files.exists(transitNetworkJsonPath)) {
            extractStationCrsFromRoot(mapper.readTree(transitNetworkJsonPath.toFile()), map);
        }
        return map;
    }

    private static Map<String, String> loadTrackedStationsFromClasspath(ObjectMapper mapper) throws IOException {
        Map<String, String> map = new LinkedHashMap<>(CORE_HUBS);
        try (InputStream is = ScotRailScheduleImporter.class.getResourceAsStream("/data/glasgow-transit-network.json")) {
            if (is != null) {
                extractStationCrsFromRoot(mapper.readTree(is), map);
            }
        }
        return map;
    }

    private static void extractStationCrsFromRoot(JsonNode root, Map<String, String> map) {
        if (root == null) return;
        JsonNode stations = root.path("scotrailStations");
        if (stations.isArray()) {
            for (JsonNode st : stations) {
                String name = st.path("name").asString("").trim();
                String facilities = st.path("stationFacilities").asString("");
                Matcher m = CRS_PATTERN.matcher(facilities);
                if (m.find() && !name.isEmpty()) {
                    map.putIfAbsent(m.group(1).toUpperCase(Locale.ROOT), name);
                }
            }
        }
    }

    private static InputStream openPossiblyGzipped(Path file) throws IOException {
        InputStream raw = Files.newInputStream(file);
        if (file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".gz")) {
            return new GZIPInputStream(raw);
        }
        return raw;
    }
}
