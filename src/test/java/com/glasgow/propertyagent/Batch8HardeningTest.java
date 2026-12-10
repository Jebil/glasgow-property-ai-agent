package com.glasgow.propertyagent;

import com.glasgow.propertyagent.config.LocalRequestGuardFilter;
import com.glasgow.propertyagent.controller.GlobalApiExceptionHandler;
import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.model.ExtractedPropertyMetadata;
import com.glasgow.propertyagent.model.RankedPropertyResponse;
import com.glasgow.propertyagent.model.SearchFilterRequest;
import com.glasgow.propertyagent.model.StationProfile;
import com.glasgow.propertyagent.service.ai.OllamaApiClient;
import com.glasgow.propertyagent.service.ai.WebSearchClient;
import com.glasgow.propertyagent.service.app.OsmOverpassTransitClient;
import com.glasgow.propertyagent.service.app.PropertyScoringEngine;
import com.glasgow.propertyagent.service.app.ReadOnlySqlExecutor;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import com.glasgow.propertyagent.service.scraping.RightmovePortalClient;
import com.glasgow.propertyagent.service.scraping.RightmoveScraperService;
import com.glasgow.propertyagent.service.scraping.ScrapeJobStateTracker;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotWritableException;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Targeted regression suite covering maintenance-lock SSE lifecycle,
 * GlobalApiExceptionHandler MVC errors, LocalRequestGuardFilter CSRF/DNS-rebinding,
 * SQL sandbox escapes, SSRF IPv6/port blocks, null-safe metadata, converted garages, and Ollama think flags.
 */
class Batch8HardeningTest {

    private final ObjectMapper om = new ObjectMapper();

    @RestController
    @RequestMapping("/api/test")
    static class StubController {
        @GetMapping("/int")
        public Map<String, Integer> intParam(@RequestParam int n) {
            return Map.of("n", n);
        }

        @PostMapping("/body")
        public Map<String, Object> body(@RequestBody SearchFilterRequest req) {
            return Map.of("center", req.centerLocation());
        }
    }

    @Test
    void maintenanceLockLifecycleBroadcastsStatusAndUnlocksIdleStateOnRelease() {
        ScrapeJobStateTracker tracker = new ScrapeJobStateTracker();
        List<RightmoveScraperService.ScrapeJobStatus> events = new CopyOnWriteArrayList<>();
        tracker.subscribe(events::add);

        assertTrue(tracker.tryAcquireJobLock());
        RightmoveScraperService.ScrapeJobStatus started = tracker.beginMaintenanceJob(
            "STARTUP_UPGRADE",
            "Refreshing station/bus profiles & reconciling metadata...",
            "Running startup station/bus & metadata check..."
        );
        assertTrue(started.running());
        assertEquals("STARTUP_UPGRADE", started.jobType());
        assertEquals("RUNNING", started.state());
        assertNotEquals("Idle — ready to fetch", started.currentStep());
        assertFalse(events.isEmpty());
        assertTrue(events.get(events.size() - 1).running());

        tracker.releaseJobLock();

        RightmoveScraperService.ScrapeJobStatus released = tracker.getSnapshot();
        assertFalse(released.running());
        assertEquals("IDLE", released.jobType());
        assertEquals("IDLE", released.state());
        assertEquals("Idle — ready to fetch", released.currentStep());
        assertTrue(events.size() >= 2);
        assertFalse(events.get(events.size() - 1).running());
        assertEquals("IDLE", events.get(events.size() - 1).state());
    }

    @Test
    void globalExceptionHandlerMapsMvcErrorsWithout500OrClassLeaks() throws Exception {
        GlobalApiExceptionHandler handler = new GlobalApiExceptionHandler();

        ResponseEntity<Map<String, Object>> notFound = handler.handleUnexpected(
            new NoResourceFoundException(HttpMethod.GET, "/favicon.ico", "favicon.ico")
        );
        assertEquals(404, notFound.getStatusCode().value());
        assertEquals("Not found", notFound.getBody().get("error"));

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new StubController())
            .setControllerAdvice(handler)
            .build();

        mockMvc.perform(get("/api/test/int").param("n", "abc"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("Invalid request parameter"));

        mockMvc.perform(post("/api/test/int"))
            .andExpect(status().isMethodNotAllowed())
            .andExpect(jsonPath("$.error").value("Method not allowed"));

        mockMvc.perform(post("/api/test/body")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{bad json"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("Malformed request payload"))
            .andExpect(jsonPath("$.error", not(containsString("com.glasgow"))));
    }

    @Test
    void localRequestGuardFilterBlocksForeignHostAndCrossSiteMutations() throws Exception {
        LocalRequestGuardFilter filter = new LocalRequestGuardFilter();

        MockHttpServletRequest okReq = new MockHttpServletRequest("POST", "/api/properties/rank");
        okReq.addHeader("Host", "localhost:8080");
        okReq.addHeader("Origin", "http://127.0.0.1:8080");
        okReq.addHeader("Sec-Fetch-Site", "same-origin");
        MockHttpServletResponse okRes = new MockHttpServletResponse();
        MockFilterChain okChain = new MockFilterChain();
        filter.doFilter(okReq, okRes, okChain);
        assertEquals(200, okRes.getStatus());
        assertNotNull(okChain.getRequest());

        MockHttpServletRequest rebindReq = new MockHttpServletRequest("GET", "/api/properties/logs");
        rebindReq.addHeader("Host", "rebind.evil.com:8080");
        MockHttpServletResponse rebindRes = new MockHttpServletResponse();
        MockFilterChain rebindChain = new MockFilterChain();
        filter.doFilter(rebindReq, rebindRes, rebindChain);
        assertEquals(403, rebindRes.getStatus());
        assertNull(rebindChain.getRequest());

        MockHttpServletRequest csrfOriginReq = new MockHttpServletRequest("POST", "/api/properties/reanalyze-llm");
        csrfOriginReq.addHeader("Host", "127.0.0.1:8080");
        csrfOriginReq.addHeader("Origin", "https://evil.example");
        MockHttpServletResponse csrfOriginRes = new MockHttpServletResponse();
        MockFilterChain csrfOriginChain = new MockFilterChain();
        filter.doFilter(csrfOriginReq, csrfOriginRes, csrfOriginChain);
        assertEquals(403, csrfOriginRes.getStatus());
        assertNull(csrfOriginChain.getRequest());

        MockHttpServletRequest csrfFetchSiteReq = new MockHttpServletRequest("DELETE", "/api/properties/clear");
        csrfFetchSiteReq.addHeader("Host", "localhost:8080");
        csrfFetchSiteReq.addHeader("Sec-Fetch-Site", "cross-site");
        MockHttpServletResponse csrfFetchSiteRes = new MockHttpServletResponse();
        MockFilterChain csrfFetchSiteChain = new MockFilterChain();
        filter.doFilter(csrfFetchSiteReq, csrfFetchSiteRes, csrfFetchSiteChain);
        assertEquals(403, csrfFetchSiteRes.getStatus());
        assertNull(csrfFetchSiteChain.getRequest());
    }

    @Test
    void localRequestGuardFilterLanModeAllowsPrivateAndTailscaleHostsWhileBlockingRebindingAndCrossOrigin() throws Exception {
        LocalRequestGuardFilter filter = new LocalRequestGuardFilter(true, "glasgow-mac.custom.arpa,my-nas:9000");

        for (String allowedHost : List.of(
                "localhost:8080", "127.0.0.1:8080", "[::1]:8080",
                "192.168.0.17:8080", "10.0.0.4:8080", "172.20.10.2:8080",
                "100.88.12.34:8080", "my-pc.local:8080", "my-pc.tail123.ts.net:8080",
                "glasgow-mac.custom.arpa:8080", "my-nas:8080")) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/properties/stations");
            req.addHeader("Host", allowedHost);
            MockHttpServletResponse res = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(req, res, chain);
            assertEquals(200, res.getStatus(), "Expected allowed host: " + allowedHost);
            assertNotNull(chain.getRequest(), "Expected filter chain invoked for host: " + allowedHost);
        }

        MockHttpServletRequest lanPostOk = new MockHttpServletRequest("POST", "/api/properties/rank");
        lanPostOk.addHeader("Host", "192.168.0.17:8080");
        lanPostOk.addHeader("Origin", "http://192.168.0.17:8080");
        lanPostOk.addHeader("Sec-Fetch-Site", "same-origin");
        MockHttpServletResponse lanPostOkRes = new MockHttpServletResponse();
        MockFilterChain lanPostOkChain = new MockFilterChain();
        filter.doFilter(lanPostOk, lanPostOkRes, lanPostOkChain);
        assertEquals(200, lanPostOkRes.getStatus());
        assertNotNull(lanPostOkChain.getRequest());

        for (String blockedHost : List.of(
                "rebind.evil.com:8080", "8.8.8.8:8080", "172.32.0.1:8080", "100.128.0.1:8080")) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/properties/logs");
            req.addHeader("Host", blockedHost);
            MockHttpServletResponse res = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(req, res, chain);
            assertEquals(403, res.getStatus(), "Expected blocked host: " + blockedHost);
            assertNull(chain.getRequest(), "Expected chain blocked for host: " + blockedHost);
        }

        MockHttpServletRequest crossLanPost = new MockHttpServletRequest("POST", "/api/properties/rank");
        crossLanPost.addHeader("Host", "192.168.0.17:8080");
        crossLanPost.addHeader("Origin", "http://192.168.0.99:8080");
        MockHttpServletResponse crossLanRes = new MockHttpServletResponse();
        MockFilterChain crossLanChain = new MockFilterChain();
        filter.doFilter(crossLanPost, crossLanRes, crossLanChain);
        assertEquals(403, crossLanRes.getStatus());
        assertNull(crossLanChain.getRequest());

        MockHttpServletRequest externalOriginPost = new MockHttpServletRequest("POST", "/api/properties/rank");
        externalOriginPost.addHeader("Host", "192.168.0.17:8080");
        externalOriginPost.addHeader("Origin", "https://evil.example");
        MockHttpServletResponse externalOriginRes = new MockHttpServletResponse();
        MockFilterChain externalOriginChain = new MockFilterChain();
        filter.doFilter(externalOriginPost, externalOriginRes, externalOriginChain);
        assertEquals(403, externalOriginRes.getStatus());
        assertNull(externalOriginChain.getRequest());

        MockHttpServletRequest crossSiteDelete = new MockHttpServletRequest("DELETE", "/api/properties/clear");
        crossSiteDelete.addHeader("Host", "192.168.0.17:8080");
        crossSiteDelete.addHeader("Sec-Fetch-Site", "cross-site");
        MockHttpServletResponse crossSiteRes = new MockHttpServletResponse();
        MockFilterChain crossSiteChain = new MockFilterChain();
        filter.doFilter(crossSiteDelete, crossSiteRes, crossSiteChain);
        assertEquals(403, crossSiteRes.getStatus());
        assertNull(crossSiteChain.getRequest());
    }

    @Test
    void readOnlySqlExecutorBlocksUnicodeIdentifiersAndDangerousFunctions() {
        assertThrows(IllegalArgumentException.class, () -> ReadOnlySqlExecutor.validate("SELECT U&\"pg_sleep\"(1)"));
        assertThrows(IllegalArgumentException.class, () -> ReadOnlySqlExecutor.validate("SELECT pg_sleep_for('1 second')"));
        assertThrows(IllegalArgumentException.class, () -> ReadOnlySqlExecutor.validate("SELECT pg_advisory_lock(1)"));
        assertThrows(IllegalArgumentException.class, () -> ReadOnlySqlExecutor.validate("SELECT dblink_connect('host=127.0.0.1')"));
        assertThrows(IllegalArgumentException.class, () -> ReadOnlySqlExecutor.validate("SELECT pg_ls_logdir()"));
        assertThrows(IllegalArgumentException.class, () -> ReadOnlySqlExecutor.validate("SELECT database_to_xml(true, true, '')"));
        assertDoesNotThrow(() -> ReadOnlySqlExecutor.validate("SELECT listing_id, price_gbp FROM indexed_properties LIMIT 5"));
    }

    @Test
    void webSearchClientSsrfGuardRejectsNonWebPortsAndSpecialIpv6Ipv4Ranges() {
        assertThrows(IllegalArgumentException.class, () -> WebSearchClient.assertPublicHttpUri(URI.create("http://example.com:11434/")));
        assertThrows(IllegalArgumentException.class, () -> WebSearchClient.assertPublicHttpUri(URI.create("http://[::127.0.0.1]/")));
        assertThrows(IllegalArgumentException.class, () -> WebSearchClient.assertPublicHttpUri(URI.create("http://[64:ff9b::127.0.0.1]/")));
        assertThrows(IllegalArgumentException.class, () -> WebSearchClient.assertPublicHttpUri(URI.create("http://[2002:7f00:0001::1]/")));
        assertThrows(IllegalArgumentException.class, () -> WebSearchClient.assertPublicHttpUri(URI.create("http://240.0.0.1/")));
    }

    @Test
    void extractedMetadataDefaultsNullFieldsSafely() {
        ExtractedPropertyMetadata meta = new ExtractedPropertyMetadata(
            null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null
        );
        assertFalse(meta.hasDownstairsWc());
        assertFalse(meta.hasMasterEnsuite());
        assertEquals(1, meta.totalBathrooms());
        assertFalse(meta.directGardenAccessFromLiving());
        assertFalse(meta.kitchenExtensionPotentialToRear());
        assertFalse(meta.hasUtilityRoom());
        assertFalse(meta.hasDedicatedStudyOrOffice());
        assertFalse(meta.gardenEnclosedForKids());
        assertNotNull(meta.extractedHighlights());
        assertTrue(meta.extractedHighlights().isEmpty());
    }

    @Test
    void convertedGarageDoesNotMatchOffStreetParkingCriterion() {
        PropertyScoringEngine engine = new PropertyScoringEngine(om, null);
        StationCommuteService stationService = new StationCommuteService(new OsmOverpassTransitClient(om), om);
        StationProfile bearsden = stationService.resolveStation("Bearsden");

        IndexedPropertyEntity house = new IndexedPropertyEntity();
        house.setListingId("conv-garage-1");
        house.setTitle("3 Bed Detached — Bearsden");
        house.setAddress("10 Main Road, Bearsden, G61 2SY");
        house.setPropertyType("Detached");
        house.setPriceGbp(340_000);
        house.setBedrooms(3);
        house.setLatitude(55.9182);
        house.setLongitude(-4.3315);
        house.setNearestStationName("Bearsden");
        house.setDistanceToStationMiles(0.3);
        house.setRawDescription("Former garage has been converted into a playroom; on-street parking.");

        ExtractedPropertyMetadata meta = new ExtractedPropertyMetadata(
            true, true, 2, "Rear", true, "Direct", "Open-plan Kitchen/Diner",
            false, false, false, "Converted", true, "South", 0,
            "Walk-in / Modern", "C", "Gas Central Heating", List.of()
        );
        StationCommuteService.TransitEvaluation transit = stationService.evaluateBestPublicTransport(
            house, bearsden, "Glasgow Central", List.of("Train")
        );
        SearchFilterRequest req = new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of("Detached"), List.of("Train"),
            3, 450_000, 1, 45, false, false,
            List.of(new SearchFilterRequest.CriterionWeight("Dedicated off-street parking or driveway", "HIGH")),
            "rightmove", false
        );

        RankedPropertyResponse resp = engine.evaluateAndScoreProperty(house, meta, bearsden, transit, req);
        assertTrue(resp.compromisedCriteria().stream().anyMatch(c -> c.contains("off-street parking") || c.contains("driveway")),
            "Converted garage with 0 driveway capacity must not match off-street parking");
    }

    @Test
    void ollamaApiClientDoesNotDisableThinkWhenToolsAreUnsupported() throws Exception {
        List<String> requestBodies = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            String reqStr = new String(reqBytes, StandardCharsets.UTF_8);
            requestBodies.add(reqStr);
            if (requestBodies.size() == 1) {
                byte[] err = "{\"error\":\"registry.ollama.ai/library/test does not support tools\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, err.length);
                exchange.getResponseBody().write(err);
                exchange.close();
                return;
            }
            byte[] ok = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"hello\"},\"finish_reason\":\"stop\"}]}"
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });
        server.start();
        OllamaApiClient client = new OllamaApiClient(om, "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            assertThrows(HttpClientErrorException.BadRequest.class, () -> client.postChatRaw(Map.of(
                "model", "test-model",
                "think", false,
                "stream", false,
                "tools", List.of(Map.of("type", "function")),
                "messages", List.of(Map.of("role", "user", "content", "hi"))
            )));
            assertEquals(1, requestBodies.size(), "Unsupported-tools 400 should not silently retry as unsupported-think");

            client.postChatRaw(Map.of(
                "model", "test-model",
                "think", false,
                "stream", false,
                "messages", List.of(Map.of("role", "user", "content", "hi"))
            ));
            assertEquals(2, requestBodies.size());
            assertTrue(requestBodies.get(1).contains("\"enable_thinking\":false"),
                "enable_thinking=false must remain active after an unrelated 'does not support tools' 400");
        } finally {
            client.shutdown();
            server.stop(0);
        }
    }

    @Test
    void resolveCachedBusInfoOnlySkipsLiveOverpassHttpForUncachedCoordinates() {
        OsmOverpassTransitClient osm = new OsmOverpassTransitClient(om);
        StationCommuteService stationService = new StationCommuteService(osm, om);

        double uncachedLat = 56.4123;
        double uncachedLon = -5.4876;
        assertNull(osm.getCached(uncachedLat, uncachedLon), "Test coordinate must not exist in disk cache");

        IndexedPropertyEntity entity = new IndexedPropertyEntity();
        entity.setListingId("uncached-bus-1");
        entity.setAddress("10 Remote Road, Oban, PA34 4AA");
        entity.setLatitude(uncachedLat);
        entity.setLongitude(uncachedLon);
        entity.setNearestStationName("Larkhall");

        long startMs = System.currentTimeMillis();
        stationService.resolveCachedBusInfoOnly(entity);
        long elapsedMs = System.currentTimeMillis() - startMs;

        assertNull(entity.getNearestBusStopName(), "Uncached coordinates must not hit live Overpass HTTP");
        assertTrue(elapsedMs < 200L, "Cached-only startup bus lookup should finish in < 200ms, took " + elapsedMs + "ms");
    }

    @Test
    void globalExceptionHandlerSuppressesClientAbortSocketWriteErrors() {
        GlobalApiExceptionHandler handler = new GlobalApiExceptionHandler();

        ResponseEntity<Map<String, Object>> winAbort = handler.handleUnexpected(
            new HttpMessageNotWritableException(
                "Could not write JSON",
                new IOException("An established connection was aborted by the software in your host machine")
            )
        );
        assertNull(winAbort, "Client abort IOException should be ignored quietly instead of returning 500");

        ResponseEntity<Map<String, Object>> brokenPipe = handler.handleUnexpected(
            new HttpMessageNotWritableException("Could not write JSON", new IOException("Broken pipe"))
        );
        assertNull(brokenPipe, "Broken pipe IOException should be ignored quietly instead of returning 500");
    }

    @Test
    void rightmoveClientBuildsClassicTypeaheadPathAndIncludesNorthLanarkshireCorridor() {
        assertEquals("EA/ST/%20R/EN/FR/EW/SH/IR/E",
            RightmovePortalClient.buildClassicTypeaheadPath("East Renfrewshire"));
        assertEquals("WE/ST/%20D/UN/BA/RT/ON/SH/IR/E",
            RightmovePortalClient.buildClassicTypeaheadPath("West Dunbartonshire"));

        StationCommuteService stationService = new StationCommuteService(new OsmOverpassTransitClient(om), om);
        RightmovePortalClient offlineClient = new RightmovePortalClient(null, stationService, om, "TestAgent") {
            @Override
            protected RightmoveCorridor lookupRightmoveTypeahead(String rawLocation, double queryRadiusMiles) {
                return null;
            }
        };
        List<RightmovePortalClient.RightmoveCorridor> corridors = offlineClient.resolveCorridors("Glasgow Central", 15.0);
        assertTrue(corridors.stream().anyMatch(c -> "REGION^61263".equals(c.code())),
            "North Lanarkshire (REGION^61263) should be included without needing live typeahead");
        assertTrue(corridors.stream().anyMatch(c -> "REGION^61265".equals(c.code())),
            "South Lanarkshire (REGION^61265) should be included without needing live typeahead");
        assertTrue(corridors.stream().anyMatch(c -> "REGION^61463".equals(c.code())),
            "East Dunbartonshire (REGION^61463) should be included without needing live typeahead");
        assertTrue(corridors.stream().anyMatch(c -> "REGION^61259".equals(c.code())),
            "East Renfrewshire (REGION^61259) should be included without needing live typeahead");
        assertTrue(corridors.stream().noneMatch(c -> "REGION^61412".equals(c.code()) || "REGION^61413".equals(c.code())),
            "Broken region codes REGION^61412 / REGION^61413 must not be present");
    }
}
