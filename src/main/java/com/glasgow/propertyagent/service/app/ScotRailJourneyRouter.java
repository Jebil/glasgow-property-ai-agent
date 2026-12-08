package com.glasgow.propertyagent.service.app;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Deterministic station-to-station ScotRail journey router backed by the compiled
 * Network Rail NTROD weekday schedule ({@code scotrail-timetable.json}).
 */
public class ScotRailJourneyRouter {

    private static final Logger log = LoggerFactory.getLogger(ScotRailJourneyRouter.class);
    public static final String DEFAULT_CLASSPATH_TIMETABLE = "/data/scotrail-timetable.json";

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TimetableData(
        TimetableMetadata metadata,
        List<StationNode> stations,
        List<FootpathLink> footpaths,
        List<DirectEdge> edges
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TimetableMetadata(
        String source,
        String ntrodSequence,
        String referenceDate,
        int stationCount,
        int directEdgeCount,
        int activeTrainCount
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record StationNode(
        String crs,
        String name,
        int mctMins
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FootpathLink(
        String from,
        String to,
        int walkMins,
        int interchangeMins
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DirectEdge(
        String from,
        String to,
        int fastestMins,
        int typicalMins,
        int maxMins,
        int peakTph,
        int daytimeTph,
        int trainsPerDay
    ) {}

    public record JourneyLeg(
        String type,
        String fromCrs,
        String fromName,
        String toCrs,
        String toName,
        int typicalMins,
        int fastestMins,
        int peakTph
    ) {}

    public record RoutedJourney(
        String originCrs,
        String destinationCrs,
        int railMins,
        int fastestRailMins,
        int transferWalkMins,
        int totalMins,
        int fastestTotalMins,
        int peakTph,
        boolean directTrain,
        int changes,
        String viaStationName,
        List<JourneyLeg> legs
    ) {}

    private record CandidateRoute(RoutedJourney journey, double generalizedCost) {}

    private final TimetableMetadata metadata;
    private final Map<String, StationNode> stationsByCrs;
    private final Map<String, Map<String, DirectEdge>> edgesByOrigin;
    private final Map<String, List<FootpathLink>> footpathsByOrigin;
    private final ConcurrentHashMap<String, Optional<RoutedJourney>> routeCache = new ConcurrentHashMap<>();

    public static ScotRailJourneyRouter loadFromClasspath(ObjectMapper objectMapper) {
        return loadFromClasspath(objectMapper, DEFAULT_CLASSPATH_TIMETABLE);
    }

    public static ScotRailJourneyRouter loadFromClasspath(ObjectMapper objectMapper, String resourcePath) {
        try (InputStream is = ScotRailJourneyRouter.class.getResourceAsStream(resourcePath)) {
            if (is == null) {
                log.warn("ScotRail timetable resource '{}' not found — router initialized empty (heuristic fallback active).", resourcePath);
                return new ScotRailJourneyRouter(new TimetableData(null, List.of(), List.of(), List.of()));
            }
            ObjectMapper mapper = objectMapper != null ? objectMapper : new ObjectMapper();
            TimetableData data = mapper.readValue(is, TimetableData.class);
            ScotRailJourneyRouter router = new ScotRailJourneyRouter(data);
            log.info("Loaded ScotRail NTROD timetable: {} stations, {} direct station-to-station links (refDate={})",
                router.getStationCount(), router.getDirectEdgeCount(),
                data != null && data.metadata() != null ? data.metadata().referenceDate() : "unknown");
            return router;
        } catch (Exception e) {
            log.warn("Failed loading ScotRail timetable resource '{}': {}", resourcePath, e.getMessage());
            return new ScotRailJourneyRouter(new TimetableData(null, List.of(), List.of(), List.of()));
        }
    }

    public static ScotRailJourneyRouter loadFromFile(ObjectMapper objectMapper, Path filePath) {
        try {
            ObjectMapper mapper = objectMapper != null ? objectMapper : new ObjectMapper();
            try (InputStream is = Files.newInputStream(filePath)) {
                return new ScotRailJourneyRouter(mapper.readValue(is, TimetableData.class));
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed loading ScotRail timetable from " + filePath + ": " + e.getMessage(), e);
        }
    }

    public ScotRailJourneyRouter(TimetableData data) {
        this.metadata = data != null ? data.metadata() : null;

        Map<String, StationNode> stMap = new LinkedHashMap<>();
        if (data != null && data.stations() != null) {
            for (StationNode st : data.stations()) {
                if (st != null && st.crs() != null && !st.crs().isBlank()) {
                    String crs = st.crs().trim().toUpperCase(Locale.ROOT);
                    stMap.put(crs, new StationNode(crs, st.name() != null ? st.name() : crs, Math.max(2, st.mctMins())));
                }
            }
        }
        this.stationsByCrs = Collections.unmodifiableMap(stMap);

        Map<String, Map<String, DirectEdge>> adj = new LinkedHashMap<>();
        if (data != null && data.edges() != null) {
            for (DirectEdge e : data.edges()) {
                if (e == null || e.from() == null || e.to() == null) continue;
                String from = e.from().trim().toUpperCase(Locale.ROOT);
                String to = e.to().trim().toUpperCase(Locale.ROOT);
                adj.computeIfAbsent(from, k -> new LinkedHashMap<>()).put(to, e);
            }
        }
        Map<String, Map<String, DirectEdge>> frozenAdj = new LinkedHashMap<>();
        adj.forEach((k, v) -> frozenAdj.put(k, Collections.unmodifiableMap(v)));
        this.edgesByOrigin = Collections.unmodifiableMap(frozenAdj);

        Map<String, List<FootpathLink>> fpMap = new LinkedHashMap<>();
        if (data != null && data.footpaths() != null) {
            for (FootpathLink fp : data.footpaths()) {
                if (fp == null || fp.from() == null || fp.to() == null) continue;
                String from = fp.from().trim().toUpperCase(Locale.ROOT);
                String to = fp.to().trim().toUpperCase(Locale.ROOT);
                fpMap.computeIfAbsent(from, k -> new ArrayList<>())
                    .add(new FootpathLink(from, to, Math.max(1, fp.walkMins()), Math.max(1, fp.interchangeMins())));
            }
        }
        Map<String, List<FootpathLink>> frozenFp = new LinkedHashMap<>();
        fpMap.forEach((k, v) -> frozenFp.put(k, List.copyOf(v)));
        this.footpathsByOrigin = Collections.unmodifiableMap(frozenFp);
    }

    public TimetableMetadata getMetadata() {
        return metadata;
    }

    public int getStationCount() {
        return stationsByCrs.size();
    }

    public int getDirectEdgeCount() {
        return edgesByOrigin.values().stream().mapToInt(Map::size).sum();
    }

    public boolean isAvailable() {
        return !edgesByOrigin.isEmpty();
    }

    public Optional<DirectEdge> findDirectEdge(String fromCrs, String toCrs) {
        if (fromCrs == null || toCrs == null) return Optional.empty();
        Map<String, DirectEdge> out = edgesByOrigin.get(fromCrs.trim().toUpperCase(Locale.ROOT));
        if (out == null) return Optional.empty();
        return Optional.ofNullable(out.get(toCrs.trim().toUpperCase(Locale.ROOT)));
    }

    public Optional<RoutedJourney> route(String originCrs, String targetCrs) {
        if (targetCrs == null || targetCrs.isBlank()) {
            return Optional.empty();
        }
        return route(originCrs, Set.of(targetCrs.trim().toUpperCase(Locale.ROOT)));
    }

    public Optional<RoutedJourney> route(String originCrs, Set<String> targetCrsSet) {
        if (!isAvailable() || originCrs == null || originCrs.isBlank() || targetCrsSet == null || targetCrsSet.isEmpty()) {
            return Optional.empty();
        }
        String normOrigin = originCrs.trim().toUpperCase(Locale.ROOT);
        List<String> sortedTargets = targetCrsSet.stream()
            .filter(s -> s != null && !s.isBlank())
            .map(s -> s.trim().toUpperCase(Locale.ROOT))
            .distinct()
            .sorted()
            .toList();
        if (sortedTargets.isEmpty()) {
            return Optional.empty();
        }
        String cacheKey = normOrigin + "->" + String.join(",", sortedTargets);
        return routeCache.computeIfAbsent(cacheKey, k -> computeBestRoute(normOrigin, new LinkedHashSet<>(sortedTargets)));
    }

    private Optional<RoutedJourney> computeBestRoute(String originCrs, Set<String> targets) {
        if (targets.contains(originCrs)) {
            String name = stationName(originCrs);
            return Optional.of(new RoutedJourney(
                originCrs, originCrs, 0, 0, 0, 0, 0, 12, true, 0, null,
                List.of(new JourneyLeg("TRAIN", originCrs, name, originCrs, name, 0, 0, 12))
            ));
        }

        Map<String, DirectEdge> originEdges = edgesByOrigin.get(originCrs);
        if (originEdges == null || originEdges.isEmpty()) {
            return Optional.empty();
        }

        List<CandidateRoute> candidates = new ArrayList<>();

        // 1. Direct trains to any target terminal/station in targetCrsSet
        List<DirectEdge> directHits = new ArrayList<>();
        for (String target : targets) {
            DirectEdge edge = originEdges.get(target);
            if (edge != null) {
                directHits.add(edge);
            }
        }
        if (!directHits.isEmpty()) {
            int sumPeak = directHits.stream().mapToInt(DirectEdge::peakTph).sum();
            int combinedPeakTph = sumPeak > 0
                ? Math.min(16, sumPeak)
                : Math.min(16, directHits.stream().mapToInt(ScotRailJourneyRouter::effectiveTph).sum());
            DirectEdge bestDirect = directHits.stream()
                .min(Comparator.comparingDouble(e -> e.typicalMins() + (30.0 / Math.max(1, effectiveTph(e)))))
                .orElseThrow();
            int freq = Math.max(effectiveTph(bestDirect), combinedPeakTph);
            int fastest = Math.min(bestDirect.fastestMins(), bestDirect.typicalMins());
            JourneyLeg leg = new JourneyLeg(
                "TRAIN", originCrs, stationName(originCrs),
                bestDirect.to(), stationName(bestDirect.to()),
                bestDirect.typicalMins(), fastest, freq
            );
            RoutedJourney j = new RoutedJourney(
                originCrs, bestDirect.to(),
                bestDirect.typicalMins(), fastest, 0,
                bestDirect.typicalMins(), fastest, freq,
                true, 0, null, List.of(leg)
            );
            candidates.add(new CandidateRoute(j, bestDirect.typicalMins() + (30.0 / Math.max(1, freq))));
        }

        // 2. Direct train + final footpath walk (e.g. Croy -> Glasgow Queen St (16m) + 12m walk -> Glasgow Central)
        for (DirectEdge leg1 : originEdges.values()) {
            String midCrs = leg1.to();
            List<FootpathLink> fps = footpathsByOrigin.getOrDefault(midCrs, List.of());
            for (FootpathLink fp : fps) {
                if (!targets.contains(fp.to())) {
                    continue;
                }
                int freq = effectiveTph(leg1);
                int fastestRail = Math.min(leg1.fastestMins(), leg1.typicalMins());
                int total = leg1.typicalMins() + fp.walkMins();
                int fastestTotal = fastestRail + fp.walkMins();
                String midName = stationName(midCrs);
                String targetName = stationName(fp.to());
                List<JourneyLeg> legs = List.of(
                    new JourneyLeg("TRAIN", originCrs, stationName(originCrs), midCrs, midName, leg1.typicalMins(), fastestRail, freq),
                    new JourneyLeg("WALK", midCrs, midName, fp.to(), targetName, fp.walkMins(), fp.walkMins(), 60)
                );
                RoutedJourney j = new RoutedJourney(
                    originCrs, fp.to(),
                    leg1.typicalMins(), fastestRail, fp.walkMins(),
                    total, fastestTotal, freq,
                    false, 0, midName, legs
                );
                // Small penalty (+1) prefers direct central train if times match, otherwise picks best total time
                double cost = total + (30.0 / Math.max(1, freq)) + 1.0;
                candidates.add(new CandidateRoute(j, cost));
            }
        }

        // 3. 1-change train-to-train interchange (same station OR via terminal footpath)
        for (DirectEdge leg1 : originEdges.values()) {
            String mid1 = leg1.to();
            if (targets.contains(mid1)) {
                continue;
            }
            // 3a: same-station transfer at mid1
            Map<String, DirectEdge> mid1Out = edgesByOrigin.getOrDefault(mid1, Map.of());
            int mct = stationMct(mid1);
            for (String target : targets) {
                DirectEdge leg2 = mid1Out.get(target);
                if (leg2 == null) continue;
                int tph1 = effectiveTph(leg1);
                int tph2 = effectiveTph(leg2);
                int combinedFreq = Math.max(1, Math.min(tph1, tph2));
                int transferWait = Math.max(mct, Math.min(10, (int) Math.round(15.0 / Math.max(1, tph2))));
                int railMins = leg1.typicalMins() + transferWait + leg2.typicalMins();
                int fastestRail = Math.min(leg1.fastestMins(), leg1.typicalMins())
                    + mct + Math.min(leg2.fastestMins(), leg2.typicalMins());
                String midName = stationName(mid1);
                List<JourneyLeg> legs = List.of(
                    new JourneyLeg("TRAIN", originCrs, stationName(originCrs), mid1, midName, leg1.typicalMins(), leg1.fastestMins(), tph1),
                    new JourneyLeg("WALK", mid1, midName, mid1, midName, transferWait, mct, 60),
                    new JourneyLeg("TRAIN", mid1, midName, target, stationName(target), leg2.typicalMins(), leg2.fastestMins(), tph2)
                );
                RoutedJourney j = new RoutedJourney(
                    originCrs, target,
                    railMins, fastestRail, 0,
                    railMins, fastestRail, combinedFreq,
                    false, 1, midName, legs
                );
                candidates.add(new CandidateRoute(j, railMins + (30.0 / Math.max(1, combinedFreq)) + 4.0));
            }

            // 3b: cross-station footpath interchange (e.g. GLQ -> GQL or GLC -> GLQ)
            for (FootpathLink fp : footpathsByOrigin.getOrDefault(mid1, List.of())) {
                String mid2 = fp.to();
                if (targets.contains(mid2)) {
                    continue;
                }
                Map<String, DirectEdge> mid2Out = edgesByOrigin.getOrDefault(mid2, Map.of());
                for (String target : targets) {
                    DirectEdge leg2 = mid2Out.get(target);
                    if (leg2 == null) continue;
                    int tph1 = effectiveTph(leg1);
                    int tph2 = effectiveTph(leg2);
                    int combinedFreq = Math.max(1, Math.min(tph1, tph2));
                    int transferMins = fp.interchangeMins();
                    int railMins = leg1.typicalMins() + transferMins + leg2.typicalMins();
                    int fastestRail = Math.min(leg1.fastestMins(), leg1.typicalMins())
                        + transferMins + Math.min(leg2.fastestMins(), leg2.typicalMins());
                    String mid1Name = stationName(mid1);
                    String mid2Name = stationName(mid2);
                    String viaLabel = mid1Name.equals(mid2Name) ? mid1Name : (mid1Name + " / " + mid2Name);
                    List<JourneyLeg> legs = List.of(
                        new JourneyLeg("TRAIN", originCrs, stationName(originCrs), mid1, mid1Name, leg1.typicalMins(), leg1.fastestMins(), tph1),
                        new JourneyLeg("WALK", mid1, mid1Name, mid2, mid2Name, transferMins, transferMins, 60),
                        new JourneyLeg("TRAIN", mid2, mid2Name, target, stationName(target), leg2.typicalMins(), leg2.fastestMins(), tph2)
                    );
                    RoutedJourney j = new RoutedJourney(
                        originCrs, target,
                        railMins, fastestRail, 0,
                        railMins, fastestRail, combinedFreq,
                        false, 1, viaLabel, legs
                    );
                    candidates.add(new CandidateRoute(j, railMins + (30.0 / Math.max(1, combinedFreq)) + 4.5));
                }
            }
        }

        return candidates.stream()
            .min(Comparator.comparingDouble(CandidateRoute::generalizedCost))
            .map(CandidateRoute::journey);
    }

    private String stationName(String crs) {
        StationNode node = stationsByCrs.get(crs);
        return node != null && node.name() != null ? node.name() : crs;
    }

    private int stationMct(String crs) {
        StationNode node = stationsByCrs.get(crs);
        return node != null ? Math.max(2, node.mctMins()) : 5;
    }

    private static int effectiveTph(DirectEdge edge) {
        if (edge == null) return 1;
        if (edge.peakTph() > 0) return edge.peakTph();
        return Math.max(1, edge.daytimeTph());
    }
}
