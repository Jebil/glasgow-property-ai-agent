package com.glasgow.propertyagent.service.scraping;

import jakarta.annotation.PreDestroy;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Portal client for OnTheMarket search corridors, Next.js card normalization,
 * and detail page enrichment (REF-01, B4-03).
 */
@Service
public class OnTheMarketPortalClient {

    private static final Logger log = LoggerFactory.getLogger(OnTheMarketPortalClient.class);
    private static final Pattern NEXT_DATA_PATTERN = Pattern.compile("<script id=\"__NEXT_DATA__\"[^>]*>(.*?)</script>", Pattern.DOTALL);
    private static final Pattern BEDROOM_PATTERN = Pattern.compile("(\\d+)\\s*(?:bed|bedroom)", Pattern.CASE_INSENSITIVE);
    private static final Pattern BATHROOM_PATTERN = Pattern.compile("(\\d+)\\s*(?:bath|bathroom)", Pattern.CASE_INSENSITIVE);
    private static final Pattern UK_POSTCODE_PATTERN = Pattern.compile("^([a-z]{1,2}\\d{1,2}[a-z]?)(?:\\s*\\d[a-z]{2})?$", Pattern.CASE_INSENSITIVE);
    private static final String DEFAULT_COVER_IMG =
        "https://images.unsplash.com/photo-1568605114967-8130f3a36994?auto=format&fit=crop&w=800&q=80";

    private final ObjectMapper objectMapper;
    private final String userAgent;
    private volatile HttpClient httpClient;

    public OnTheMarketPortalClient(
            ObjectMapper objectMapper,
            @Value("${property-agent.rightmove.user-agent:Mozilla/5.0}") String userAgent) {
        this.objectMapper = objectMapper;
        this.userAgent = (userAgent == null || userAgent.isBlank()) ? "Mozilla/5.0" : userAgent;
    }

    @PreDestroy
    public void shutdown() {
        if (httpClient != null) {
            try {
                httpClient.close();
            } catch (Exception e) {
                log.debug("Error closing OTM HttpClient: {}", e.getMessage());
            }
        }
    }

    private HttpClient getHttpClient() {
        HttpClient client = this.httpClient;
        if (client == null) {
            synchronized (this) {
                client = this.httpClient;
                if (client == null) {
                    client = HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .connectTimeout(Duration.ofSeconds(12))
                        .build();
                    this.httpClient = client;
                }
            }
        }
        return client;
    }

    public List<String> resolveCorridorSlugs(String centerLocation) {
        return resolveCorridorSlugs(centerLocation, 15.0);
    }

    public List<String> resolveCorridorSlugs(String centerLocation, double radiusMiles) {
        String primarySlug = toLocationSlug(centerLocation);
        List<String> locations = new ArrayList<>();
        locations.add(primarySlug);
        if (primarySlug.equals("glasgow") && radiusMiles >= 6.0) {
            for (String extra : List.of("uddingston", "cambuslang", "east-kilbride", "motherwell", "bearsden", "giffnock", "paisley")) {
                if (!locations.contains(extra)) {
                    locations.add(extra);
                }
            }
        }
        return locations;
    }

    public double normalizeOtmRadius(double radiusMiles) {
        if (radiusMiles <= 0.5) return 0.5;
        if (radiusMiles <= 1.0) return 1.0;
        if (radiusMiles <= 3.0) return 3.0;
        if (radiusMiles <= 5.0) return 5.0;
        if (radiusMiles <= 10.0) return 10.0;
        if (radiusMiles <= 15.0) return 15.0;
        if (radiusMiles <= 20.0) return 20.0;
        if (radiusMiles <= 30.0) return 30.0;
        return 40.0;
    }

    public String buildSearchUrl(
            String corridorSlug,
            double radiusMiles,
            Set<String> allowedTypes,
            int maxPrice,
            int minBedrooms,
            int pageIdx) {
        String otmCategory = "property";
        if (allowedTypes != null && !allowedTypes.isEmpty() && allowedTypes.size() < 5) {
            boolean hasFlats = allowedTypes.contains("Flat");
            boolean hasBungalow = allowedTypes.contains("Bungalow");
            boolean hasHouses = allowedTypes.stream().anyMatch(t -> !"Flat".equals(t) && !"Bungalow".equals(t));
            if (hasBungalow && !hasFlats && !hasHouses) {
                otmCategory = "bungalows";
            } else if (hasHouses && !hasBungalow && !hasFlats) {
                otmCategory = "houses";
            } else if (hasFlats && !hasBungalow && !hasHouses) {
                otmCategory = "flats";
            }
        }

        StringBuilder otmParams = new StringBuilder();
        if (maxPrice > 0 && maxPrice < 5_000_000) {
            otmParams.append("&max-price=").append(maxPrice);
        }
        if (minBedrooms > 1) {
            otmParams.append("&min-bedrooms=").append(minBedrooms);
        }

        double portalRadius = normalizeOtmRadius(radiusMiles);
        int humanPage = pageIdx + 1;
        return (pageIdx == 0)
            ? String.format(Locale.ROOT, "https://www.onthemarket.com/for-sale/%s/%s/?radius=%.1f%s", otmCategory, corridorSlug, portalRadius, otmParams)
            : String.format(Locale.ROOT, "https://www.onthemarket.com/for-sale/%s/%s/?radius=%.1f&page=%d%s", otmCategory, corridorSlug, portalRadius, humanPage, otmParams);
    }

    public String fetchSearchPageNextData(String url, String corridorSlug) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
            .header("User-Agent", userAgent)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-GB,en-US;q=0.9,en;q=0.8")
            .timeout(Duration.ofSeconds(12))
            .GET()
            .build();

        HttpResponse<String> response = getHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 429 || response.statusCode() >= 500) {
            throw new java.io.IOException("OnTheMarket returned HTTP " + response.statusCode() + " for " + url);
        }
        if (response.statusCode() != 200) {
            log.warn("Received HTTP {} from {} — stopping pagination for corridor '{}'", response.statusCode(), url, corridorSlug);
            return null;
        }
        String nextData = extractNextDataJson(response.body());
        if (nextData == null || nextData.isBlank()) {
            log.info("No __NEXT_DATA__ payload on {} — stopping pagination for corridor '{}'", url, corridorSlug);
            return null;
        }
        return nextData;
    }

    static String extractNextDataJson(String html) {
        if (html == null || html.isBlank()) return null;
        try {
            Element script = Jsoup.parse(html).selectFirst("script#__NEXT_DATA__");
            if (script != null && !script.html().isBlank()) {
                return script.html();
            }
        } catch (Exception e) {
            log.debug("Jsoup __NEXT_DATA__ extraction fallback to regex: {}", e.getMessage());
        }
        Matcher m = NEXT_DATA_PATTERN.matcher(html);
        return m.find() ? m.group(1) : null;
    }

    /**
     * Parses OnTheMarket's __NEXT_DATA__ search payload into normalized {@link PortalListingCandidate} cards.
     */
    public PortalListingCandidate.PageCards parseSearchCards(String nextDataJson) {
        JsonNode root = objectMapper.readTree(nextDataJson);
        JsonNode resultsNode = root.path("props")
            .path("pageProps")
            .path("initialReduxState")
            .path("results");
        JsonNode listNode = resultsNode.path("list");
        if (!listNode.isArray() || listNode.isEmpty()) {
            return new PortalListingCandidate.PageCards(0, 20, List.of());
        }

        String totalRaw = nonBlankText(resultsNode.path("totalResults"), null);
        if (totalRaw == null) {
            totalRaw = nonBlankText(resultsNode.path("propertyCount"), "0");
        }
        String rawTotalDigits = totalRaw.replaceAll("[^0-9]", "");
        int totalResults = 0;
        if (!rawTotalDigits.isEmpty()) {
            try { totalResults = Integer.parseInt(rawTotalDigits); } catch (NumberFormatException ignored) {}
        }
        int rawPageSize = resultsNode.path("pageSize").asInt(
            resultsNode.path("perPage").asInt(0)
        );

        List<PortalListingCandidate> candidates = new ArrayList<>();
        for (JsonNode item : listNode) {
            String rawId = nonBlankText(item.path("id"), "");
            if (rawId.isBlank()) continue;

            int priceGbp = parseSafePriceGbp(item);
            String qualifier = nonBlankText(item.path("price-qualifier"), "").trim();

            String address = nonBlankText(item.path("address"), "Greater Glasgow");
            String propTitleRaw = nonBlankText(item.path("property-title"), "");
            String rawType = nonBlankText(item.path("humanised-property-type"), "");
            String normalizedType = PortalListingCandidate.normalizePropertyType(rawType, propTitleRaw, "");

            int bedrooms = item.path("bedrooms").asInt(0);
            if (bedrooms <= 0 && !propTitleRaw.isBlank()) {
                Matcher m = BEDROOM_PATTERN.matcher(propTitleRaw);
                if (m.find()) {
                    try { bedrooms = Integer.parseInt(m.group(1)); } catch (NumberFormatException ignored) {}
                }
            }
            int bathrooms = item.path("bathrooms").asInt(0);
            if (bathrooms <= 0 && !propTitleRaw.isBlank()) {
                Matcher m = BATHROOM_PATTERN.matcher(propTitleRaw);
                if (m.find()) {
                    try { bathrooms = Integer.parseInt(m.group(1)); } catch (NumberFormatException ignored) {}
                }
            }

            double lat = item.path("location").path("lat").asDouble(0.0);
            double lon = item.path("location").path("lon").asDouble(0.0);

            List<String> featuresList = new ArrayList<>();
            JsonNode featuresNode = item.path("features");
            if (featuresNode.isArray()) {
                for (JsonNode f : featuresNode) {
                    String ft = f.asString("");
                    if (!ft.isBlank()) featuresList.add(ft);
                }
            }

            String defaultDetailsPath = "/details/" + rawId + "/";
            String detailsPath = nonBlankText(item.path("details-url"), defaultDetailsPath).trim();
            if (detailsPath.isBlank()) {
                detailsPath = defaultDetailsPath;
            }
            String listingUrl = detailsPath.startsWith("http")
                ? detailsPath
                : "https://www.onthemarket.com" + (detailsPath.startsWith("/") ? detailsPath : "/" + detailsPath);

            String coverImg = nonBlankText(item.path("cover-image").path("default"), DEFAULT_COVER_IMG);

            String propTitle = !propTitleRaw.isBlank() ? propTitleRaw : (bedrooms + " bed " + normalizedType);
            String agentName = nonBlankText(item.path("agent").path("name"), "Local Agent");

            candidates.add(new PortalListingCandidate(
                "ONTHEMARKET",
                rawId,
                "OTM-" + rawId,
                priceGbp,
                qualifier,
                address,
                normalizedType,
                bedrooms,
                bathrooms,
                lat,
                lon,
                listingUrl,
                coverImg,
                List.of(),
                featuresList,
                "",
                propTitle,
                agentName
            ));
        }

        int effectivePageSize = rawPageSize > 0 ? rawPageSize : Math.max(candidates.size(), 20);
        return new PortalListingCandidate.PageCards(totalResults, effectivePageSize, candidates);
    }

    public PortalListingCandidate.DetailEnrichment fetchDetail(PortalListingCandidate candidate) {
        return fetchDetail(candidate.listingUrl(), candidate.coverImgUrl());
    }

    public PortalListingCandidate.DetailEnrichment fetchDetail(String detailUrl, String fallbackImg) {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(detailUrl))
                    .header("User-Agent", userAgent)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();
                HttpResponse<String> res = getHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() == 429 || res.statusCode() >= 500) {
                    log.warn("OnTheMarket detail returned HTTP {} for {} (attempt {})", res.statusCode(), detailUrl, attempt + 1);
                    if (attempt == 0) {
                        Thread.sleep(600);
                        continue;
                    }
                    break;
                }
                if (res.statusCode() == 403) {
                    log.warn("OnTheMarket detail blocked with HTTP 403 for {}", detailUrl);
                    break;
                }
                if (res.statusCode() != 200) {
                    log.debug("OnTheMarket detail returned HTTP {} for {}", res.statusCode(), detailUrl);
                    break;
                }
                String nextDataJson = extractNextDataJson(res.body());
                if (nextDataJson != null) {
                    JsonNode prop = objectMapper.readTree(nextDataJson)
                        .path("props")
                        .path("pageProps")
                        .path("initialReduxState")
                        .path("property");

                    String rawHtmlDesc = nonBlankText(prop.path("description"), "");
                    String cleanDesc = extractParagraphText(rawHtmlDesc);

                    List<String> floorplanUrls = new ArrayList<>();
                    JsonNode floorplans = prop.path("floorplans");
                    if (floorplans.isArray() && !floorplans.isEmpty()) {
                        for (JsonNode fp : floorplans) {
                            String fpUrl = nonBlankText(fp.path("largeUrl"), null);
                            if (fpUrl == null) {
                                fpUrl = nonBlankText(fp.path("original"), "");
                            }
                            if (!fpUrl.isBlank() && fpUrl.startsWith("http")) {
                                floorplanUrls.add(fpUrl);
                            }
                        }
                    }
                    String floorplanUrl = !floorplanUrls.isEmpty() ? floorplanUrls.get(0) : fallbackImg;

                    List<String> extraFeatures = new ArrayList<>();
                    JsonNode feats = prop.path("features");
                    if (feats.isArray()) {
                        for (JsonNode f : feats) {
                            String featText = nonBlankText(f.path("feature"), "");
                            if (!featText.isBlank()) extraFeatures.add(featText);
                        }
                    }

                    List<String> galleryImages = new ArrayList<>();
                    JsonNode imagesNode = prop.path("images");
                    if (imagesNode.isArray()) {
                        for (JsonNode img : imagesNode) {
                            String lg = nonBlankText(img.path("largeUrl"), null);
                            if (lg == null) {
                                lg = nonBlankText(img.path("default"), "");
                            }
                            if (!lg.isBlank() && lg.startsWith("http")) {
                                galleryImages.add(lg);
                            }
                        }
                    }
                    if (galleryImages.isEmpty() && fallbackImg != null && fallbackImg.startsWith("http")) {
                        galleryImages.add(fallbackImg);
                    }
                    return new PortalListingCandidate.DetailEnrichment(cleanDesc, floorplanUrl, floorplanUrls, extraFeatures, galleryImages);
                }
                break;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                log.debug("Interrupted while fetching OTM detail {}", detailUrl);
                break;
            } catch (Exception e) {
                log.warn("Failed fetching OTM detail {}: {}", detailUrl, e.getMessage());
                break;
            }
        }
        return new PortalListingCandidate.DetailEnrichment(
            "", fallbackImg, List.of(), List.of(), fallbackImg != null ? List.of(fallbackImg) : List.of()
        );
    }

    private int parseSafePriceGbp(JsonNode item) {
        if (item == null || item.isMissingNode()) return -1;
        JsonNode priceNode = item.path("price");
        if (priceNode.isNumber()) {
            long val = priceNode.asLong(-1L);
            return val > 0 ? (int) Math.min(Integer.MAX_VALUE, val) : -1;
        }
        int parsed = PortalListingCandidate.parseSafePriceString(priceNode.asString(""));
        if (parsed > 0) return parsed;
        return PortalListingCandidate.parseSafePriceString(item.path("short-price").asString(""));
    }

    private static final Set<String> GLASGOW_CITY_HUB_KEYWORDS = Set.of(
        "glasgow", "queen street", "partick", "exhibition centre", "charing cross",
        "argyle street", "high street", "buchanan street", "st enoch", "hillhead",
        "bridge street", "kelvinhall", "kelvinbridge", "cowcaddens", "st george",
        "cessnock", "ibrox", "govan", "shields road", "kinning park", "west street",
        "qeuh", "queen elizabeth", "royal infirmary", "gartnavel"
    );

    public String toLocationSlug(String centerLocation) {
        if (centerLocation == null || centerLocation.isBlank()) return "glasgow";
        String trimmed = centerLocation.trim();
        Matcher pcMatcher = UK_POSTCODE_PATTERN.matcher(trimmed);
        if (pcMatcher.matches()) {
            return pcMatcher.group(1).toLowerCase(Locale.ROOT);
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        for (String hubKw : GLASGOW_CITY_HUB_KEYWORDS) {
            if (lower.contains(hubKw)) {
                return "glasgow";
            }
        }
        String clean = lower
            .replaceAll("\\(.*?\\)", "")
            .replace("subway", "")
            .replace("station", "")
            .replace("central", "")
            .replace("gilmour street", "")
            .trim()
            .replaceAll("[^a-z0-9]+", "-")
            .replaceAll("^-|-$", "");
        return clean.isBlank() ? "glasgow" : clean;
    }

    private static String extractParagraphText(String rawHtmlDesc) {
        if (rawHtmlDesc == null || rawHtmlDesc.isBlank()) return "";
        String marked = rawHtmlDesc
            .replaceAll("(?i)<br\\s*/?>", "\n")
            .replaceAll("(?i)</(?:p|div|li|h[1-6])>", "\n\n")
            .replaceAll("(?i)<li[^>]*>", "\n• ");
        org.jsoup.nodes.Document doc = Jsoup.parse(marked);
        doc.outputSettings(new org.jsoup.nodes.Document.OutputSettings().prettyPrint(false));
        String whole = doc.body() != null ? doc.body().wholeText() : doc.wholeText();
        return whole.replaceAll("[ \\t\\r]+", " ")
            .replaceAll(" *\\n *", "\n")
            .replaceAll("\\n{3,}", "\n\n")
            .trim();
    }

    /**
     * Jackson 3 NullNode.asString(fallback) returns "" instead of fallback when a field is explicitly null.
     */
    private static String nonBlankText(JsonNode node, String fallback) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return fallback;
        }
        String text = node.asString("");
        return text.isBlank() ? fallback : text;
    }
}
