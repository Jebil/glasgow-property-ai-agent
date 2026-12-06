package com.glasgow.propertyagent.service.schedule;

import com.glasgow.propertyagent.service.scraping.ScrapeJobCoordinator;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Milestone 4: Consolidates multiple per-user recurring schedules (plus the global baseline schedule)
 * into the minimal set of widest sweeps, absorbing geometrically contained circles and taking the
 * widest superset of portal provider, property types, price ceiling, and bedroom floor.
 */
@Service
public class DailyScheduleConsolidator {

    private static final double CONTAINMENT_TOLERANCE_MILES = 0.05;
    private static final List<String> CANONICAL_TYPES = List.of(
        "Detached", "Semi-Detached", "Terraced", "Bungalow", "Flat"
    );

    public record ScheduleSpec(
        String sourceLabel,
        String centerLocation,
        double centerLat,
        double centerLon,
        double radiusMiles,
        String portalProvider,
        List<String> propertyTypes,
        int maxPrice,
        int minBedrooms
    ) {}

    public record ConsolidatedSweep(
        String centerLocation,
        double centerLat,
        double centerLon,
        double radiusMiles,
        String portalProvider,
        List<String> propertyTypes,
        int maxPrice,
        int minBedrooms,
        int mergedScheduleCount,
        List<String> participatingSources
    ) {}

    private static final class MutableSweepGroup {
        final String centerLocation;
        final double centerLat;
        final double centerLon;
        final double radiusMiles;
        String portalProvider;
        List<String> propertyTypes;
        int maxPrice;
        int minBedrooms;
        final List<String> sources = new ArrayList<>();

        MutableSweepGroup(ScheduleSpec spec) {
            this.centerLocation = spec.centerLocation();
            this.centerLat = spec.centerLat();
            this.centerLon = spec.centerLon();
            this.radiusMiles = Math.max(0.5, spec.radiusMiles());
            this.portalProvider = normalizeProvider(spec.portalProvider());
            this.propertyTypes = normalizeTypes(spec.propertyTypes());
            this.maxPrice = Math.max(0, spec.maxPrice());
            this.minBedrooms = Math.max(0, spec.minBedrooms());
            if (spec.sourceLabel() != null && !spec.sourceLabel().isBlank()) {
                this.sources.add(spec.sourceLabel());
            }
        }

        void absorb(ScheduleSpec c) {
            this.portalProvider = widenProvider(this.portalProvider, c.portalProvider());
            this.propertyTypes = widenPropertyTypes(this.propertyTypes, c.propertyTypes());
            this.maxPrice = widenMaxPrice(this.maxPrice, c.maxPrice());
            this.minBedrooms = Math.min(this.minBedrooms, Math.max(0, c.minBedrooms()));
            if (c.sourceLabel() != null && !c.sourceLabel().isBlank() && !this.sources.contains(c.sourceLabel())) {
                this.sources.add(c.sourceLabel());
            }
        }

        ConsolidatedSweep toImmutable() {
            return new ConsolidatedSweep(
                centerLocation,
                centerLat,
                centerLon,
                radiusMiles,
                portalProvider,
                List.copyOf(propertyTypes),
                maxPrice,
                minBedrooms,
                Math.max(1, sources.size()),
                List.copyOf(sources)
            );
        }
    }

    public List<ConsolidatedSweep> consolidate(List<ScheduleSpec> specs) {
        if (specs == null || specs.isEmpty()) {
            return List.of();
        }

        List<ScheduleSpec> sorted = specs.stream()
            .filter(Objects::nonNull)
            .sorted((a, b) -> {
                int rCmp = Double.compare(b.radiusMiles(), a.radiusMiles());
                if (rCmp != 0) return rCmp;
                // Uncapped price (0) is widest, so sort it ahead of capped prices
                boolean aUncapped = a.maxPrice() <= 0;
                boolean bUncapped = b.maxPrice() <= 0;
                if (aUncapped != bUncapped) return aUncapped ? -1 : 1;
                int pCmp = Integer.compare(b.maxPrice(), a.maxPrice());
                if (pCmp != 0) return pCmp;
                int bedCmp = Integer.compare(a.minBedrooms(), b.minBedrooms());
                if (bedCmp != 0) return bedCmp;
                String aCenter = a.centerLocation() != null ? a.centerLocation() : "";
                String bCenter = b.centerLocation() != null ? b.centerLocation() : "";
                return aCenter.compareToIgnoreCase(bCenter);
            })
            .toList();

        List<MutableSweepGroup> groups = new ArrayList<>();
        for (ScheduleSpec spec : sorted) {
            double specRadius = Math.max(0.5, spec.radiusMiles());
            MutableSweepGroup container = null;
            for (MutableSweepGroup existing : groups) {
                double dist = ScrapeJobCoordinator.haversineMiles(
                    spec.centerLat(), spec.centerLon(), existing.centerLat, existing.centerLon
                );
                if (dist + specRadius <= existing.radiusMiles + CONTAINMENT_TOLERANCE_MILES) {
                    container = existing;
                    break;
                }
            }
            if (container != null) {
                container.absorb(spec);
            } else {
                groups.add(new MutableSweepGroup(spec));
            }
        }

        return groups.stream().map(MutableSweepGroup::toImmutable).toList();
    }

    public static String widenProvider(String a, String b) {
        String pA = normalizeProvider(a);
        String pB = normalizeProvider(b);
        if ("all".equals(pA) || "all".equals(pB) || !pA.equals(pB)) {
            return "all";
        }
        return pA;
    }

    public static int widenMaxPrice(int a, int b) {
        if (a <= 0 || b <= 0) {
            return 0;
        }
        return Math.max(a, b);
    }

    public static List<String> widenPropertyTypes(List<String> a, List<String> b) {
        List<String> nA = normalizeTypes(a);
        List<String> nB = normalizeTypes(b);
        if (nA.isEmpty() || nB.isEmpty()) {
            return List.of();
        }
        Set<String> merged = new LinkedHashSet<>(nA);
        merged.addAll(nB);
        if (merged.size() >= CANONICAL_TYPES.size()) {
            return List.of();
        }
        List<String> ordered = new ArrayList<>();
        for (String canonical : CANONICAL_TYPES) {
            if (merged.contains(canonical)) {
                ordered.add(canonical);
            }
        }
        return ordered;
    }

    public static String normalizeProvider(String provider) {
        if (provider == null || provider.isBlank()) return "all";
        String p = provider.trim().toLowerCase(Locale.ROOT);
        return ("all".equals(p) || "rightmove".equals(p) || "onthemarket".equals(p)) ? p : "all";
    }

    public static List<String> normalizeTypes(List<String> types) {
        if (types == null || types.isEmpty()) {
            return List.of();
        }
        Map<String, String> byLower = new LinkedHashMap<>();
        for (String canonical : CANONICAL_TYPES) {
            byLower.put(canonical.toLowerCase(Locale.ROOT), canonical);
        }
        Set<String> set = new LinkedHashSet<>();
        for (String raw : types) {
            if (raw == null) continue;
            String canonical = byLower.get(raw.trim().toLowerCase(Locale.ROOT));
            if (canonical != null) {
                set.add(canonical);
            }
        }
        if (set.isEmpty() || set.size() >= CANONICAL_TYPES.size()) {
            return List.of();
        }
        return List.copyOf(set);
    }
}
