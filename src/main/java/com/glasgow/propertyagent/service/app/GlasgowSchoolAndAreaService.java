package com.glasgow.propertyagent.service.app;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.model.SchoolAndAreaProfile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * FEAT-03 & FEAT-07: Resolves Greater Glasgow & Strathclyde commuter-belt properties to
 * likely non-denominational & denominational secondary school catchments, S5/S6 attainment tier,
 * SIMD neighbourhood decile, Council Tax band guide, and typical area Offers-Over closing uplift.
 */
@Service
public class GlasgowSchoolAndAreaService {

    private static final Logger log = LoggerFactory.getLogger(GlasgowSchoolAndAreaService.class);
    private static final String DATASET_RESOURCE = "/data/glasgow-schools-and-areas.json";
    private static final Pattern POSTCODE_SECTOR_PATTERN = Pattern.compile(
        "\\b((?:G|ML|PA|KA|FK)\\d{1,2})(?:\\s*(\\d)[A-Z]{2}|\\s+(\\d)[A-Z]{0,2})\\b"
    );
    private static final Pattern FULL_POSTCODE_OUTWARD_PATTERN = Pattern.compile(
        "\\b((?:G|ML|PA|KA|FK)\\d{1,2})\\s*\\d[A-Z]{2}\\b"
    );
    private static final Pattern POSTCODE_DISTRICT_PATTERN = Pattern.compile("\\b((?:G|ML|PA|KA|FK)\\d{1,2})[A-Z]?\\b");
    private static final Pattern FLAT_PREFIX_BEFORE_DISTRICT = Pattern.compile("(?i)(?:flat|apt|apartment|unit|floor|plot|block|room|suite)\\s+$");
    private static final double GEOGRAPHIC_FALLBACK_MAX_MILES = 2.5;

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DatasetMetadata(
        String lastVerified,
        String version,
        List<String> sources,
        String notes
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AreaHubEntry(
        String neighbourhoodName,
        String councilArea,
        double lat,
        double lon,
        double radiusMiles,
        List<String> postcodePrefixes,
        List<String> keywords,
        String nonDenomSecondary,
        String denomSecondary,
        String attainmentTier,
        int higherPassPctApprox,
        int simdDecile,
        String councilTaxGuide,
        int typicalOffersOverPct
    ) {}

    private record KeywordPattern(Pattern pattern, int length) {}

    private final List<AreaHubEntry> areaHubs;
    private final DatasetMetadata datasetMetadata;
    private final Map<String, List<KeywordPattern>> keywordPatternsByArea;
    private volatile UkPostcodeGeocodingClient postcodeGeocodingClient;

    @Autowired(required = false)
    public void setPostcodeGeocodingClient(UkPostcodeGeocodingClient postcodeGeocodingClient) {
        this.postcodeGeocodingClient = postcodeGeocodingClient;
    }

    public GlasgowSchoolAndAreaService() {
        this(new ObjectMapper());
    }

    @Autowired
    public GlasgowSchoolAndAreaService(ObjectMapper objectMapper) {
        ObjectMapper mapper = objectMapper != null ? objectMapper : new ObjectMapper();
        try (InputStream is = GlasgowSchoolAndAreaService.class.getResourceAsStream(DATASET_RESOURCE)) {
            if (is == null) {
                throw new IllegalStateException("Missing school/area dataset: " + DATASET_RESOURCE);
            }
            JsonNode root = mapper.readTree(is);
            List<AreaHubEntry> loaded;
            DatasetMetadata meta = null;
            if (root != null && root.isObject()) {
                JsonNode areasNode = root.get("areas");
                loaded = areasNode != null
                    ? mapper.convertValue(areasNode, new TypeReference<List<AreaHubEntry>>() {})
                    : List.of();
                JsonNode metaNode = root.get("datasetMetadata");
                if (metaNode != null && !metaNode.isNull()) {
                    meta = mapper.convertValue(metaNode, DatasetMetadata.class);
                }
            } else {
                loaded = mapper.convertValue(root, new TypeReference<List<AreaHubEntry>>() {});
            }
            this.areaHubs = loaded != null ? Collections.unmodifiableList(loaded) : List.of();
            this.datasetMetadata = meta != null ? meta : new DatasetMetadata(
                "2026-04-20", "2026.04",
                List.of("Scottish Government SIMD 2020v2", "Education Scotland / Local Authority Catchments"),
                "Indicative Strathclyde secondary catchment profiles."
            );
            Map<String, List<KeywordPattern>> compiled = new LinkedHashMap<>();
            for (AreaHubEntry hub : this.areaHubs) {
                List<KeywordPattern> patterns = hub.keywords() == null ? List.of() : hub.keywords().stream()
                    .filter(kw -> kw != null && !kw.isBlank())
                    .map(kw -> {
                        String normKw = kw.toLowerCase(Locale.ROOT).trim();
                        return new KeywordPattern(
                            Pattern.compile("(?<![a-z0-9])" + Pattern.quote(normKw) + "(?![a-z0-9])"),
                            kw.length()
                        );
                    })
                    .toList();
                compiled.put(hub.neighbourhoodName(), patterns);
            }
            this.keywordPatternsByArea = Collections.unmodifiableMap(compiled);
            log.info("Loaded {} Greater Glasgow school catchment & neighbourhood profiles.", this.areaHubs.size());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load " + DATASET_RESOURCE + ": " + e.getMessage(), e);
        }
    }

    public List<AreaHubEntry> getAllAreaHubs() {
        return areaHubs;
    }

    public DatasetMetadata getDatasetMetadata() {
        return datasetMetadata;
    }

    public SchoolAndAreaProfile resolveProfile(IndexedPropertyEntity entity) {
        if (entity == null) {
            return defaultProfile();
        }
        return resolveProfile(entity.getAddress(), entity.getTitle(), entity.getLatitude(), entity.getLongitude());
    }

    public SchoolAndAreaProfile resolveProfile(String address, String title, double lat, double lon) {
        String addrUpper = address != null ? address.toUpperCase(Locale.ROOT) : "";
        String combinedLower = ((address != null ? address : "") + " " + (title != null ? title : "")).toLowerCase(Locale.ROOT);
        String postcodeSector = extractPostcodeSector(addrUpper);
        String postcodeDistrict = extractPostcodeDistrict(addrUpper);
        double resolvedLat = lat;
        double resolvedLon = lon;
        boolean hasCoords = StationCommuteService.isValidCoordinates(resolvedLat, resolvedLon);
        String resolvedAdminDistrict = null;

        UkPostcodeGeocodingClient geocoder = this.postcodeGeocodingClient;
        if (geocoder != null && geocoder.isEnabled() && address != null && !address.isBlank()) {
            var fullPc = geocoder.extractFullPostcode(address);
            if (fullPc.isPresent()) {
                var pcRes = geocoder.lookupCachedPostcode(fullPc.get());
                if (pcRes.isPresent()) {
                    resolvedAdminDistrict = pcRes.get().adminDistrict();
                    if (!hasCoords && StationCommuteService.isValidCoordinates(pcRes.get().latitude(), pcRes.get().longitude())) {
                        resolvedLat = pcRes.get().latitude();
                        resolvedLon = pcRes.get().longitude();
                        hasCoords = true;
                    }
                }
            }
        }

        AreaHubEntry bestHub = null;
        double bestScore = -1.0;

        for (AreaHubEntry hub : areaHubs) {
            double score = 0.0;

            List<KeywordPattern> kwPatterns = keywordPatternsByArea.getOrDefault(hub.neighbourhoodName(), List.of());
            for (KeywordPattern kp : kwPatterns) {
                if (kp.pattern().matcher(combinedLower).find()) {
                    score += 45.0 + Math.min(10.0, kp.length() * 0.5);
                    break;
                }
            }

            if (postcodeSector != null && matchesPostcodeSectorForHub(postcodeSector, hub.neighbourhoodName())) {
                score += 52.0;
            }

            if (postcodeDistrict != null && hub.postcodePrefixes() != null) {
                for (String pfx : hub.postcodePrefixes()) {
                    if (postcodeDistrict.equalsIgnoreCase(pfx)) {
                        score += 35.0;
                        break;
                    }
                }
            }

            if (resolvedAdminDistrict != null && !resolvedAdminDistrict.isBlank()
                    && hub.councilArea() != null && hub.councilArea().equalsIgnoreCase(resolvedAdminDistrict)) {
                score += 12.0;
            }

            boolean isStrictMicroEnclave = (hub.postcodePrefixes() == null || hub.postcodePrefixes().isEmpty())
                && hub.radiusMiles() <= 0.65;

            if (hasCoords) {
                double distMiles = haversineMiles(resolvedLat, resolvedLon, hub.lat(), hub.lon());
                if (distMiles <= hub.radiusMiles()) {
                    double proximityRatio = 1.0 - (distMiles / Math.max(0.35, hub.radiusMiles()));
                    score += isStrictMicroEnclave
                        ? (85.0 + (proximityRatio * 20.0))
                        : (30.0 + (proximityRatio * 25.0));
                } else if (!isStrictMicroEnclave && distMiles <= hub.radiusMiles() * 1.5) {
                    score += 8.0;
                } else if (distMiles > 5.0) {
                    score -= 25.0;
                }
            }

            if (score > bestScore && score >= 20.0) {
                bestScore = score;
                bestHub = hub;
            }
        }

        if (bestHub != null) {
            return refineSectorCatchment(toProfile(bestHub), postcodeSector, combinedLower);
        }

        // Nearest geographic fallback within 2.5 miles if coordinates are valid
        if (hasCoords) {
            AreaHubEntry closest = null;
            double minDist = GEOGRAPHIC_FALLBACK_MAX_MILES;
            for (AreaHubEntry hub : areaHubs) {
                double d = haversineMiles(resolvedLat, resolvedLon, hub.lat(), hub.lon());
                if (d < minDist) {
                    minDist = d;
                    closest = hub;
                }
            }
            if (closest != null) {
                return refineSectorCatchment(toProfile(closest), postcodeSector, combinedLower);
            }
        }

        return defaultProfile();
    }

    private static boolean matchesPostcodeSectorForHub(String sector, String neighbourhoodName) {
        if (sector == null || neighbourhoodName == null) return false;
        String n = neighbourhoodName.toLowerCase(Locale.ROOT);
        return switch (sector) {
            case "G76 0" -> n.contains("eaglesham");
            case "G76 7", "G76 8", "G76 9" -> n.contains("clarkston");
            case "G66 4", "G66 5" -> n.contains("lenzie");
            case "G66 1", "G66 2", "G66 3", "G66 7", "G66 8" -> n.contains("kirkintilloch");
            case "G72 7", "G72 8" -> n.contains("cambuslang");
            case "G72 0", "G72 9" -> n.contains("blantyre");
            case "G74 5" -> n.contains("thorntonhall");
            case "G74 1", "G74 2", "G74 3", "G74 4", "G74 6", "G74 7", "G74 8", "G74 9" -> n.contains("east kilbride");
            default -> false;
        };
    }

    private static SchoolAndAreaProfile refineSectorCatchment(
            SchoolAndAreaProfile base,
            String postcodeSector,
            String combinedLower) {
        if (base == null) return null;
        String nonDenom = base.nonDenomSecondary();
        boolean rawThornliebank = combinedLower != null && combinedLower.contains("thornliebank");
        boolean isEastRenContext = base.councilArea() == null
            || base.councilArea().equalsIgnoreCase("East Renfrewshire")
            || base.neighbourhoodName().toLowerCase(Locale.ROOT).contains("giffnock")
            || base.neighbourhoodName().toLowerCase(Locale.ROOT).contains("thornliebank");
        boolean mentionsThornliebank = rawThornliebank
            && (postcodeSector == null || postcodeSector.startsWith("G46 "))
            && isEastRenContext;
        if (postcodeSector != null) {
            if ("G61 4".equals(postcodeSector)) {
                nonDenom = "Boclair Academy (G61 4) / Bearsden Academy";
            } else if (postcodeSector.startsWith("G61 ")) {
                nonDenom = "Bearsden Academy (" + postcodeSector + ") / Boclair Academy";
            } else if ("G46 8".equals(postcodeSector) || mentionsThornliebank) {
                nonDenom = "Woodfarm High (G46 8) / Williamwood High";
            } else if ("G46 6".equals(postcodeSector) || "G46 7".equals(postcodeSector)) {
                nonDenom = "Williamwood High (" + postcodeSector + ") / Woodfarm High";
            } else if ("G77 5".equals(postcodeSector)) {
                nonDenom = "Mearns Castle High (G77 5) / Eastwood High";
            } else if ("G77 6".equals(postcodeSector)) {
                nonDenom = "Eastwood High (G77 6) / Mearns Castle High";
            }
        } else if (mentionsThornliebank) {
            nonDenom = "Woodfarm High (Thornliebank) / Williamwood High";
        }
        if (nonDenom.equals(base.nonDenomSecondary())) {
            return base;
        }
        return new SchoolAndAreaProfile(
            base.neighbourhoodName(),
            base.councilArea(),
            nonDenom,
            base.denomSecondary(),
            base.attainmentTier(),
            base.higherPassPctApprox(),
            base.simdDecile(),
            base.councilTaxGuide(),
            base.typicalOffersOverPct()
        );
    }

    private static SchoolAndAreaProfile toProfile(AreaHubEntry hub) {
        return new SchoolAndAreaProfile(
            hub.neighbourhoodName(),
            hub.councilArea(),
            hub.nonDenomSecondary(),
            hub.denomSecondary(),
            hub.attainmentTier(),
            hub.higherPassPctApprox(),
            hub.simdDecile(),
            hub.councilTaxGuide(),
            hub.typicalOffersOverPct()
        );
    }

    public static SchoolAndAreaProfile defaultProfile() {
        return new SchoolAndAreaProfile(
            "Greater Glasgow Commuter Belt",
            "Strathclyde",
            "Local Authority Catchment Secondary",
            "Local Denominational Secondary",
            "SOLID",
            50,
            6,
            "Band D-F",
            8
        );
    }

    private static String extractPostcodeSector(String upperText) {
        if (upperText == null || upperText.isBlank()) return null;
        Matcher m = POSTCODE_SECTOR_PATTERN.matcher(upperText);
        String found = null;
        while (m.find()) {
            String before = upperText.substring(Math.max(0, m.start() - 16), m.start());
            if (FLAT_PREFIX_BEFORE_DISTRICT.matcher(before).find()) {
                continue;
            }
            String sectorDigit = m.group(2) != null ? m.group(2) : m.group(3);
            if (sectorDigit != null) {
                found = m.group(1) + " " + sectorDigit;
            }
        }
        return found;
    }

    private static String extractPostcodeDistrict(String upperText) {
        if (upperText == null || upperText.isBlank()) return null;
        // Prefer full outward code from a complete UK postcode (e.g. "Flat G1, 200 Byres Rd, G12 8SN" -> "G12")
        Matcher full = FULL_POSTCODE_OUTWARD_PATTERN.matcher(upperText);
        String found = null;
        while (full.find()) {
            found = full.group(1);
        }
        if (found != null) {
            return found;
        }
        Matcher m = POSTCODE_DISTRICT_PATTERN.matcher(upperText);
        while (m.find()) {
            String before = upperText.substring(Math.max(0, m.start() - 16), m.start());
            if (FLAT_PREFIX_BEFORE_DISTRICT.matcher(before).find()) {
                continue;
            }
            found = m.group(1);
        }
        return found;
    }

    private static double haversineMiles(double lat1, double lon1, double lat2, double lon2) {
        double r = 3958.8;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
            + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
            * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        double clampedA = Math.min(1.0, Math.max(0.0, a));
        return r * 2.0 * Math.atan2(Math.sqrt(clampedA), Math.sqrt(1.0 - clampedA));
    }
}
