package com.glasgow.propertyagent;

import com.glasgow.propertyagent.controller.AdminController;
import com.glasgow.propertyagent.controller.GlobalApiExceptionHandler;
import com.glasgow.propertyagent.security.CurrentUser;
import com.glasgow.propertyagent.security.RequestUserContext;
import com.glasgow.propertyagent.service.app.NetworkRailFeedSyncService;
import com.glasgow.propertyagent.service.app.OsmOverpassTransitClient;
import com.glasgow.propertyagent.service.app.PropertyMetadataCache;
import com.glasgow.propertyagent.service.app.ScotRailJourneyRouter;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AdminRailFeedAndSecurityTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void adminEndpointsRejectNonAdminUsersWith403AndAllowAdmin() throws Exception {
        Path tmpDir = Files.createTempDirectory("admin-rail-rbac");
        StationCommuteService scs = new StationCommuteService(new OsmOverpassTransitClient(objectMapper), objectMapper);
        NetworkRailFeedSyncService syncService = new NetworkRailFeedSyncService(
            "http://127.0.0.1:9/ntrod/CifFileAuthenticate",
            tmpDir.resolve("toc-full.gz"),
            tmpDir.resolve("scotrail-timetable.json"),
            scs,
            null,
            new PropertyMetadataCache()
        );

        MockMvc mvc = MockMvcBuilders.standaloneSetup(new AdminController(syncService))
            .setControllerAdvice(new GlobalApiExceptionHandler())
            .build();

        CurrentUser standardUser = new CurrentUser("user-2", "bob@example.com", "Bob", "USER", "CLOUDFLARE_ACCESS");
        CurrentUser adminUser = CurrentUser.localLoginAdmin();

        mvc.perform(get("/api/admin/rail-schedule/status")
                .requestAttr(RequestUserContext.ATTR_CURRENT_USER, standardUser))
            .andExpect(status().isForbidden());

        mvc.perform(post("/api/admin/rail-schedule/sync")
                .requestAttr(RequestUserContext.ATTR_CURRENT_USER, standardUser)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"u\",\"password\":\"p\"}"))
            .andExpect(status().isForbidden());

        mvc.perform(post("/api/admin/rail-schedule/recompile")
                .requestAttr(RequestUserContext.ATTR_CURRENT_USER, standardUser))
            .andExpect(status().isForbidden());

        mvc.perform(post("/api/admin/rail-schedule/recalculate-db")
                .requestAttr(RequestUserContext.ATTR_CURRENT_USER, standardUser))
            .andExpect(status().isForbidden());

        mvc.perform(get("/api/admin/rail-schedule/status")
                .requestAttr(RequestUserContext.ATTR_CURRENT_USER, adminUser))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.state").value("IDLE"))
            .andExpect(jsonPath("$.timetableSummary.loaded").value(true));

        mvc.perform(post("/api/admin/rail-schedule/sync")
                .requestAttr(RequestUserContext.ATTR_CURRENT_USER, adminUser)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"\",\"password\":\"\"}"))
            .andExpect(status().isBadRequest());

        mvc.perform(post("/api/admin/rail-schedule/recalculate-db")
                .requestAttr(RequestUserContext.ATTR_CURRENT_USER, adminUser))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.updatedCount").value(0));

        syncService.shutdown();
    }

    @Test
    void downloadsWithRedirectSafeBasicAuthCompilesHotReloadsAndHandlesAuthFailureWithoutLeakingPassword() throws Exception {
        String expectedAuthHeader = "Basic " + Base64.getEncoder()
            .encodeToString("alice@example.com:MyTopSecretPass99!".getBytes(StandardCharsets.UTF_8));
        AtomicReference<String> authStepHeader = new AtomicReference<>();
        AtomicReference<String> redirectStepAuthHeader = new AtomicReference<>();
        AtomicBoolean redirectCalled = new AtomicBoolean(false);

        String ndjson = String.join("\n",
            "{\"JsonTimetableV1\":{\"timestamp\":1796689910,\"Metadata\":{\"sequence\":\"7777\"}}}",
            "{\"TiplocV1\":{\"tiploc_code\":\"CROY\",\"crs_code\":\"CRO\"}}",
            "{\"TiplocV1\":{\"tiploc_code\":\"GLGQHL\",\"crs_code\":\"GLQ\"}}",
            "{\"JsonScheduleV1\":{\"CIF_train_uid\":\"TEST1\",\"CIF_stp_indicator\":\"P\",\"atoc_code\":\"SR\",\"applicable_timetable\":\"Y\",\"schedule_start_date\":\"2026-12-01\",\"schedule_end_date\":\"2026-12-20\",\"schedule_days_runs\":\"1111100\",\"schedule_segment\":{\"CIF_train_category\":\"OO\",\"schedule_location\":[{\"tiploc_code\":\"CROY\",\"public_departure\":\"0800\"},{\"tiploc_code\":\"GLGQHL\",\"public_arrival\":\"0812\"}]}}}",
            "{\"JsonScheduleV1\":{\"CIF_train_uid\":\"TEST2\",\"CIF_stp_indicator\":\"P\",\"atoc_code\":\"SR\",\"applicable_timetable\":\"Y\",\"schedule_start_date\":\"2026-12-01\",\"schedule_end_date\":\"2026-12-20\",\"schedule_days_runs\":\"1111100\",\"schedule_segment\":{\"CIF_train_category\":\"OO\",\"schedule_location\":[{\"tiploc_code\":\"CROY\",\"public_departure\":\"0830\"},{\"tiploc_code\":\"GLGQHL\",\"public_arrival\":\"0842\"}]}}}"
        );
        ByteArrayOutputStream gzBuf = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(gzBuf)) {
            gz.write(ndjson.getBytes(StandardCharsets.UTF_8));
        }
        byte[] gzBytes = gzBuf.toByteArray();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/ntrod/CifFileAuthenticate", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            authStepHeader.set(auth);
            if (!expectedAuthHeader.equals(auth)) {
                exchange.sendResponseHeaders(401, -1);
                return;
            }
            exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + port + "/s3-presigned/toc-full.gz");
            exchange.sendResponseHeaders(302, -1);
        });
        server.createContext("/s3-presigned/toc-full.gz", exchange -> {
            redirectCalled.set(true);
            redirectStepAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getResponseHeaders().add("Content-Type", "application/gzip");
            exchange.sendResponseHeaders(200, gzBytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(gzBytes);
            }
        });
        server.start();

        Path tmpDir = Files.createTempDirectory("admin-rail-sync");
        Path rawPath = tmpDir.resolve("toc-full.gz");
        Path runtimeJson = tmpDir.resolve("scotrail-timetable.json");
        StationCommuteService scs = new StationCommuteService(new OsmOverpassTransitClient(objectMapper), objectMapper);
        NetworkRailFeedSyncService syncService = new NetworkRailFeedSyncService(
            "http://127.0.0.1:" + port + "/ntrod/CifFileAuthenticate",
            rawPath,
            runtimeJson,
            scs,
            null,
            new PropertyMetadataCache()
        );

        try {
            // 1. Bad credentials -> FAILED without leaking password
            Optional<NetworkRailFeedSyncService.RailSyncStatus> failStart = syncService.startDownloadAndProcess(
                "alice@example.com", "WrongSecretPass!", "CIF_HA_TOC_FULL_DAILY", false
            );
            assertTrue(failStart.isPresent());
            NetworkRailFeedSyncService.RailSyncStatus failDone = awaitSyncDone(syncService);
            assertEquals("FAILED", failDone.state());
            assertTrue(failDone.statusMessage().contains("HTTP 401"));
            assertFalse(failDone.statusMessage().contains("WrongSecretPass!"));

            // 2. Valid credentials -> 302 redirect without forwarding Authorization header, compile & hot reload
            Optional<NetworkRailFeedSyncService.RailSyncStatus> okStart = syncService.startDownloadAndProcess(
                "alice@example.com", "MyTopSecretPass99!", "CIF_HA_TOC_FULL_DAILY", false
            );
            assertTrue(okStart.isPresent());
            NetworkRailFeedSyncService.RailSyncStatus okDone = awaitSyncDone(syncService);
            assertEquals("COMPLETED", okDone.state(), okDone.statusMessage());
            assertTrue(redirectCalled.get());
            assertEquals(expectedAuthHeader, authStepHeader.get());
            assertNull(redirectStepAuthHeader.get(), "Redirect to S3 pre-signed URL must never forward Basic Auth header");
            assertTrue(Files.isRegularFile(rawPath));
            assertTrue(Files.isRegularFile(runtimeJson));
            assertTrue(okDone.bytesDownloaded() == gzBytes.length);

            ScotRailJourneyRouter.RoutedJourney reloaded = scs.routeScotRail("Croy", "Glasgow Queen Street").orElseThrow();
            assertEquals(12, reloaded.totalMins(), "Hot-reloaded timetable must immediately update Croy -> Queen St to 12m");
        } finally {
            syncService.shutdown();
            server.stop(0);
        }
    }

    @Test
    void adminConsoleUiIsGatedBehindIsAdminAndExposesNetworkRailForm() throws Exception {
        String html = Files.readString(Path.of("src/main/resources/static/index.html"));
        String appJs = Files.readString(Path.of("src/main/resources/static/js/app.js"));
        String apiJs = Files.readString(Path.of("src/main/resources/static/js/api.js"));

        assertTrue(html.contains("x-show=\"isAdmin()\" type=\"button\" @click=\"openAdminPage()\""));
        assertTrue(html.contains("x-show=\"isAdmin() && showAdminPage\""));
        assertTrue(html.contains("submitNetworkRailSync()"));
        assertTrue(html.contains("adminRailForm.username") && html.contains("adminRailForm.password"));
        assertTrue(html.contains("reanalyzeLlm(false)") && html.contains("clearDatabase()"));
        assertTrue(appJs.contains("openAdminPage()") && appJs.contains("submitNetworkRailSync()"));
        assertTrue(apiJs.contains("/api/admin/rail-schedule/sync"));
    }

    private static NetworkRailFeedSyncService.RailSyncStatus awaitSyncDone(NetworkRailFeedSyncService service) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        NetworkRailFeedSyncService.RailSyncStatus st = service.getStatus();
        while (st.running() && System.currentTimeMillis() < deadline) {
            Thread.sleep(40);
            st = service.getStatus();
        }
        assertFalse(st.running(), "Timed out waiting for sync task: " + st.statusMessage());
        return st;
    }
}
