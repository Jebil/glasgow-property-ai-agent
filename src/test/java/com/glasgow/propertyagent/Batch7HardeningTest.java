package com.glasgow.propertyagent;

import com.glasgow.propertyagent.repository.IndexedPropertyRepository;
import com.glasgow.propertyagent.service.app.OsmOverpassTransitClient;
import com.glasgow.propertyagent.service.app.PropertyIngestionPipeline;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import com.glasgow.propertyagent.service.app.UkPostcodeGeocodingClient;
import com.glasgow.propertyagent.service.schedule.DailyFetchScheduleProperties;
import com.glasgow.propertyagent.service.schedule.PropertyDailyFetchScheduler;
import com.glasgow.propertyagent.service.scraping.HeadlessChromeService;
import com.glasgow.propertyagent.service.scraping.OnTheMarketPortalClient;
import com.glasgow.propertyagent.service.scraping.PortalListingCandidate;
import com.glasgow.propertyagent.service.scraping.RightmovePortalClient;
import com.glasgow.propertyagent.service.scraping.RightmoveScraperService;
import com.glasgow.propertyagent.service.scraping.ScrapeJobStateTracker;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted regression suite covering Batch 7 fixes across portal normalization,
 * dedupe guards, SSE/scheduler state integrity, Chrome flags, geocoder retries, and V6 migration.
 */
class Batch7HardeningTest {

    private final ObjectMapper om = new ObjectMapper();

    @Test
    void propertyTypeNormalizationPrioritizesBungalowAndReconcilesEndTerrace() {
        assertEquals("Bungalow", PortalListingCandidate.normalizePropertyType("Detached Bungalow"));
        assertEquals("Bungalow", PortalListingCandidate.normalizePropertyType("Semi-Detached Bungalow"));
        assertEquals("Terraced", PortalListingCandidate.normalizePropertyType("", "3 bed end-terrace house", ""));
        assertEquals("Terraced", PortalListingCandidate.normalizePropertyType("Semi-Detached", "3 bed end-terrace house", ""));
        assertEquals("Semi-Detached", PortalListingCandidate.normalizePropertyType("Semi-Detached", "3 bed semi-detached house", ""));
    }

    @Test
    void portalClientsPreserveBlankQualifiersParseCommasAndFallbackUrls() {
        StationCommuteService stationService = new StationCommuteService(new OsmOverpassTransitClient(om), om);
        RightmovePortalClient rmClient = new RightmovePortalClient(null, stationService, om, "TestAgent");
        String rmPayload = """
            {"props":{"pageProps":{"searchResults":{"resultCount":"1,042","properties":[{
              "id":"123456",
              "price":{"amount":285000,"displayPrices":[{"displayPrice":"£285,000","displayPriceQualifier":""}]},
              "displayAddress":"12 Main Street, Bearsden",
              "propertySubType":"Detached Bungalow",
              "bedrooms":3,
              "bathrooms":2,
              "location":{"latitude":55.91,"longitude":-4.33},
              "propertyUrl":""
            }]}}}}
            """;
        PortalListingCandidate.PageCards rmCards = rmClient.parseSearchCards(rmPayload);
        assertEquals(1042, rmCards.totalResults());
        assertEquals(1, rmCards.candidates().size());
        PortalListingCandidate rm = rmCards.candidates().get(0);
        assertEquals("", rm.priceQualifier());
        assertEquals("Bungalow", rm.normalizedType());
        assertEquals("https://www.rightmove.co.uk/properties/123456", rm.listingUrl());

        OnTheMarketPortalClient otmClient = new OnTheMarketPortalClient(om, "TestAgent");
        String otmPayload = """
            {"props":{"pageProps":{"initialReduxState":{"results":{"totalResults":"1,250","pageSize":24,"list":[{
              "id":"98765",
              "price":295000,
              "price-qualifier":"",
              "address":"20 Station Road, Bearsden",
              "humanised-property-type":"",
              "property-title":"3 bedroom end-terrace house",
              "bedrooms":3,
              "location":{"lat":55.92,"lon":-4.32}
            }]}}}}}
            """;
        PortalListingCandidate.PageCards otmCards = otmClient.parseSearchCards(otmPayload);
        assertEquals(1250, otmCards.totalResults());
        assertEquals(1, otmCards.candidates().size());
        assertEquals("", otmCards.candidates().get(0).priceQualifier());
        assertEquals("Terraced", otmCards.candidates().get(0).normalizedType());
    }

    @Test
    void crossPortalDedupeRequiresStreetAndHouseCompatibilityAtShortDistance() {
        PortalListingCandidate cand12 = new PortalListingCandidate(
            "ONTHEMARKET", "1", "OTM-1", 250_000, "Fixed Price",
            "12 Main Street, Bearsden, G61 2SY", "Semi-Detached", 3, 1,
            55.9180, -4.3310, "https://example.com/1", "https://example.com/1.jpg",
            List.of(), List.of(), "", "3 bed semi-detached", "Agent"
        );
        assertFalse(PropertyIngestionPipeline.isCrossPortalDuplicate(
            cand12, 55.9180, -4.3310, 3, 250_000, "Semi-Detached", "14 Main Street, Bearsden, G61 2SY"
        ));
        assertTrue(PropertyIngestionPipeline.isCrossPortalDuplicate(
            cand12, 55.9180, -4.3310, 3, 250_000, "Semi-Detached", "12 Main St, Bearsden, G61 2SY"
        ));
    }

    @Test
    void stateTrackerPreservesActiveListingProgressDuringPageUpdates() {
        ScrapeJobStateTracker tracker = new ScrapeJobStateTracker();
        tracker.beginScrapeJob("Glasgow Central", 15.0, "rightmove", "");
        tracker.updateListingStart("RM-777", "10 Test Road", 1, "Analyzing floorplans...");
        tracker.updateMediaProgress(3, 8, "Batch analyzing photos 3-6/8...");
        tracker.updateCorridorPageStart("Rightmove", "Greater Glasgow", 1, 2, 2);

        RightmoveScraperService.ScrapeJobStatus snap = tracker.getSnapshot();
        assertEquals("RM-777", snap.currentListingId());
        assertEquals(3, snap.currentImageIndex());
        assertEquals(8, snap.currentImageTotal());
        assertEquals("Batch analyzing photos 3-6/8...", snap.currentStep());
    }

    @Test
    void schedulerResetsDeferredRetryBudgetOnEachNewScheduledRun() throws Exception {
        IndexedPropertyRepository repoStub = (IndexedPropertyRepository) Proxy.newProxyInstance(
            IndexedPropertyRepository.class.getClassLoader(),
            new Class<?>[]{IndexedPropertyRepository.class},
            (proxy, method, args) -> "count".equals(method.getName()) ? 0L : null
        );
        ScrapeJobStateTracker tracker = new ScrapeJobStateTracker(repoStub);
        StationCommuteService stationService = new StationCommuteService(new OsmOverpassTransitClient(om), om);
        AtomicInteger callCount = new AtomicInteger(0);
        CountDownLatch firstCycleLatch = new CountDownLatch(3);
        CountDownLatch secondCycleLatch = new CountDownLatch(6);

        RightmoveScraperService alwaysBusyScraper = new RightmoveScraperService(
            repoStub, tracker,
            new RightmovePortalClient(null, stationService, om, "TestAgent"),
            new OnTheMarketPortalClient(om, "TestAgent"),
            new PropertyIngestionPipeline(repoStub, stationService, null, null, null, null, null, null, tracker, om),
            null
        ) {
            @Override
            public ScrapeJobStatus startBackgroundScrape(String center, double radius, String provider,
                    List<String> types, int maxPrice, int minBedrooms) {
                callCount.incrementAndGet();
                firstCycleLatch.countDown();
                secondCycleLatch.countDown();
                return tracker.buildRejectedSnapshot("Busy");
            }
        };

        DailyFetchScheduleProperties props = new DailyFetchScheduleProperties();
        props.setEnabled(true);
        PropertyDailyFetchScheduler scheduler = new PropertyDailyFetchScheduler(alwaysBusyScraper, props);
        try {
            scheduler.setRetryDelayMs(20L);
            scheduler.runDailyPropertyFetch();
            assertTrue(firstCycleLatch.await(3, TimeUnit.SECONDS), "First cron cycle should exhaust 2 retries (3 total calls)");
            Thread.sleep(60L);
            assertEquals(3, callCount.get());

            scheduler.runDailyPropertyFetch();
            assertTrue(secondCycleLatch.await(3, TimeUnit.SECONDS), "Second cron cycle should reset retry count and run 3 more attempts");
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    void chromeCommandIncludesCacheCapsAndCrashReporterDisabled() {
        HeadlessChromeService chrome = new HeadlessChromeService(om);
        List<String> cmd = chrome.buildWarmChromeLaunchCommand(9222, Path.of("temp-profile"));
        assertTrue(cmd.contains("--disk-cache-size=1"));
        assertTrue(cmd.contains("--media-cache-size=1"));
        assertTrue(cmd.contains("--disable-crash-reporter"));
    }

    @Test
    void postcodeClientOnlyNegativeCachesHttp404NotTransient5xx() throws Exception {
        AtomicInteger calls = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/postcodes/", exchange -> {
            int attempt = calls.incrementAndGet();
            if (attempt == 1) {
                exchange.sendResponseHeaders(503, -1);
                exchange.close();
                return;
            }
            byte[] body = """
                {"status":200,"result":{"postcode":"G61 2SY","outcode":"G61","latitude":55.9182,"longitude":-4.3315,"admin_district":"East Dunbartonshire"}}
                """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        UkPostcodeGeocodingClient client = new UkPostcodeGeocodingClient(om, true, baseUrl);
        try {
            assertTrue(client.lookupPostcode("G61 2SY").isEmpty());
            var second = client.lookupPostcode("G61 2SY");
            assertTrue(second.isPresent(), "HTTP 503 must not be negative-cached");
            assertEquals("East Dunbartonshire", second.get().adminDistrict());
        } finally {
            client.shutdown();
            server.stop(0);
        }
    }

    @Test
    void migrationV6DropsDuplicateFtsIndex() throws Exception {
        try (InputStream is = Batch7HardeningTest.class.getResourceAsStream("/db/migration/V6__drop_duplicate_fts_index.sql")) {
            assertNotNull(is, "V6 Flyway migration script must exist on classpath");
            String sql = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(sql.contains("DROP INDEX IF EXISTS idx_prop_embed_fts"));
        }
    }
}
