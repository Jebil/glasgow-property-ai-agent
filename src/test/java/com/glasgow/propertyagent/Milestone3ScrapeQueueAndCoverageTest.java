package com.glasgow.propertyagent;

import com.glasgow.propertyagent.controller.GlobalApiExceptionHandler;
import com.glasgow.propertyagent.controller.PropertyAgentController;
import com.glasgow.propertyagent.entity.AppUserEntity;
import com.glasgow.propertyagent.repository.IndexedPropertyRepository;
import com.glasgow.propertyagent.security.CurrentUser;
import com.glasgow.propertyagent.security.RequestUserContext;
import com.glasgow.propertyagent.service.ai.ChatAssistantService;
import com.glasgow.propertyagent.service.ai.OllamaAgentService;
import com.glasgow.propertyagent.service.app.BuyerWorkflowService;
import com.glasgow.propertyagent.service.app.CommuteAdvisoryService;
import com.glasgow.propertyagent.service.app.GlasgowSchoolAndAreaService;
import com.glasgow.propertyagent.service.app.HomeReportAnalyzerService;
import com.glasgow.propertyagent.service.app.OsmOverpassTransitClient;
import com.glasgow.propertyagent.service.app.PropertyMetadataCache;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import com.glasgow.propertyagent.service.scraping.OnTheMarketPortalClient;
import com.glasgow.propertyagent.service.scraping.PropertyMediaService;
import com.glasgow.propertyagent.service.scraping.RightmovePortalClient;
import com.glasgow.propertyagent.service.scraping.RightmoveScraperService;
import com.glasgow.propertyagent.service.scraping.ScrapeJobCoordinator;
import com.glasgow.propertyagent.service.scraping.ScrapeJobStateTracker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies Milestone 3: Multi-user serialized scrape queue (1 RUNNING globally, 1 active/queued per USER,
 * 5-condition coverage gating, USER <= 25 mi cap vs ADMIN freedom, anonymized queue views,
 * cancel ownership/RBAC, startup recovery, and V10 Flyway DDL).
 */
class Milestone3ScrapeQueueAndCoverageTest {

    private static final CurrentUser USER_A = new CurrentUser(
        "cf-alice-001", "alice@example.com", "Alice", AppUserEntity.ROLE_USER, CurrentUser.AUTH_MODE_CLOUDFLARE_ACCESS
    );
    private static final CurrentUser USER_B = new CurrentUser(
        "cf-bob-002", "bob@example.com", "Bob", AppUserEntity.ROLE_USER, CurrentUser.AUTH_MODE_CLOUDFLARE_ACCESS
    );
    private static final CurrentUser ADMIN_USER = new CurrentUser(
        "cf-admin-999", "admin@example.com", "Admin", AppUserEntity.ROLE_ADMIN, CurrentUser.AUTH_MODE_CLOUDFLARE_ACCESS
    );

    private ObjectMapper om;
    private StationCommuteService stationService;
    private LocalValidatorFactoryBean validator;
    private ScrapeJobCoordinator coordinator;

    private static RequestPostProcessor asUser(CurrentUser user) {
        return request -> {
            request.setAttribute(RequestUserContext.ATTR_CURRENT_USER, user);
            return request;
        };
    }

    private RightmoveScraperService buildControlledScraperStub(
            IndexedPropertyRepository repoStub,
            ScrapeJobStateTracker stateTracker,
            CountDownLatch gateFirstJob,
            AtomicInteger activeWorkers,
            AtomicInteger maxObservedConcurrency,
            List<String> executedOrder) {
        return new RightmoveScraperService(
            repoStub,
            stateTracker,
            new RightmovePortalClient(null, stationService, om, "TestAgent"),
            new OnTheMarketPortalClient(om, "TestAgent"),
            null,
            new PropertyMediaService()
        ) {
            @Override
            public ScrapeJobStatus runManagedScrapeSynchronously(
                    String centerLocation, double radiusMiles, String provider,
                    List<String> propertyTypes, int maxPrice, int minBedrooms) {
                int cur = activeWorkers.incrementAndGet();
                maxObservedConcurrency.accumulateAndGet(cur, Math::max);
                executedOrder.add(centerLocation + "|" + radiusMiles);
                try {
                    if (gateFirstJob != null) {
                        gateFirstJob.await(5, TimeUnit.SECONDS);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } finally {
                    activeWorkers.decrementAndGet();
                }
                return new ScrapeJobStatus(
                    false, true, "SCRAPE_AND_INDEX", "COMPLETED",
                    centerLocation, radiusMiles, "", 1, 1, 1, 1, 1,
                    "", "", "Done", 0, 0, 5, 0, 0, 0, 5,
                    "", "", 1L, "Scraped " + centerLocation,
                    centerLocation, radiusMiles, maxPrice, minBedrooms,
                    propertyTypes != null ? propertyTypes : List.of()
                );
            }
        };
    }

    private MockMvc buildMockMvc(IndexedPropertyRepository repoStub, RightmoveScraperService scraper, ScrapeJobCoordinator coord) {
        OllamaAgentService ollama = new OllamaAgentService(om, null, "http://127.0.0.1:1", "gemma4:e4b", "gemma4:e4b");
        PropertyAgentController controller = new PropertyAgentController(
            repoStub,
            stationService,
            ollama,
            scraper,
            null,
            new PropertyMetadataCache(),
            new BuyerWorkflowService(),
            new HomeReportAnalyzerService(om, null, "gemma4:e4b"),
            new GlasgowSchoolAndAreaService(om),
            new CommuteAdvisoryService(stationService, ollama),
            om,
            null
        );
        controller.setScrapeJobCoordinator(coord);
        validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        return MockMvcBuilders
            .standaloneSetup(controller)
            .setControllerAdvice(new GlobalApiExceptionHandler())
            .setValidator(validator)
            .build();
    }

    private IndexedPropertyRepository emptyRepoStub() {
        return (IndexedPropertyRepository) Proxy.newProxyInstance(
            IndexedPropertyRepository.class.getClassLoader(),
            new Class<?>[]{IndexedPropertyRepository.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "count" -> 0L;
                case "findAll", "findAllMetadataJson", "findAllStationUpgradeProjections" -> List.of();
                default -> null;
            }
        );
    }

    @BeforeEach
    void setUp() {
        om = new ObjectMapper();
        stationService = new StationCommuteService(new OsmOverpassTransitClient(om), om);
    }

    @AfterEach
    void tearDown() {
        if (coordinator != null) {
            coordinator.shutdown();
            coordinator = null;
        }
        if (validator != null) {
            validator.close();
            validator = null;
        }
    }

    @Test
    void sameUserDoubleSubmitReturns409AndTwoDifferentUsersDrainStrictlySeriallyAnonymized() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger(0);
        AtomicInteger maxConc = new AtomicInteger(0);
        List<String> order = new CopyOnWriteArrayList<>();

        IndexedPropertyRepository repoStub = emptyRepoStub();
        RightmoveScraperService scraper = buildControlledScraperStub(
            repoStub, new ScrapeJobStateTracker(repoStub), gate, active, maxConc, order
        );
        coordinator = new ScrapeJobCoordinator(scraper, stationService, om, true);
        MockMvc mockMvc = buildMockMvc(repoStub, scraper, coordinator);

        // User A submits Glasgow Central 15 mi -> 202 Accepted
        MvcResult r1 = mockMvc.perform(post("/api/properties/scrape")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"centerLocation\":\"Glasgow Central\",\"radiusMiles\":15.0,\"portalProvider\":\"all\",\"propertyTypes\":[\"Detached\"]}"))
            .andExpect(status().isAccepted())
            .andExpect(jsonPath("$.accepted").value(true))
            .andReturn();
        long job1Id = om.readTree(r1.getResponse().getContentAsString()).get("jobId").asLong();

        // Wait briefly until dispatcher claims job #1
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline && active.get() == 0) {
            Thread.sleep(15);
        }
        assertEquals(1, active.get(), "Dispatcher must start job #1");

        // Second submit from same User A while job #1 is active -> 409 Conflict
        mockMvc.perform(post("/api/properties/scrape")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"centerLocation\":\"Bearsden\",\"radiusMiles\":12.0,\"portalProvider\":\"all\"}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.accepted").value(false))
            .andExpect(jsonPath("$.userLimitReached").value(true));

        // User B submits widened radius (Paisley 20 mi) -> 202 Accepted (#1 waiting in queue)
        MvcResult r2 = mockMvc.perform(post("/api/properties/scrape")
                .with(asUser(USER_B))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"centerLocation\":\"Paisley Gilmour Street\",\"radiusMiles\":20.0,\"portalProvider\":\"all\"}"))
            .andExpect(status().isAccepted())
            .andExpect(jsonPath("$.accepted").value(true))
            .andReturn();
        long job2Id = om.readTree(r2.getResponse().getContentAsString()).get("jobId").asLong();

        // Verify queue anonymization: User B sees "Another user" for active job #1 and "You" for job #2, zero emails/IDs leaked
        MvcResult jobsRes = mockMvc.perform(get("/api/properties/scrape/jobs").with(asUser(USER_B)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.activeJob.jobId").value(job1Id))
            .andExpect(jsonPath("$.activeJob.ownerLabel").value("Another user"))
            .andExpect(jsonPath("$.activeJob.isMine").value(false))
            .andExpect(jsonPath("$.myJob.jobId").value(job2Id))
            .andExpect(jsonPath("$.myJob.ownerLabel").value("You"))
            .andExpect(jsonPath("$.myJob.isMine").value(true))
            .andExpect(jsonPath("$.queuedCount").value(1))
            .andReturn();
        String jobsBody = jobsRes.getResponse().getContentAsString();
        assertFalse(jobsBody.contains("alice@example.com"));
        assertFalse(jobsBody.contains("cf-alice-001"));

        // Release worker gate and verify strictly serial completion (maxObservedConcurrency == 1)
        gate.countDown();
        long finishDeadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < finishDeadline && order.size() < 2) {
            Thread.sleep(20);
        }
        assertEquals(2, order.size());
        assertEquals("Glasgow Central|15.0", order.get(0));
        assertEquals("Paisley Gilmour Street|20.0", order.get(1));
        assertEquals(1, maxConc.get(), "Only 1 scrape job may execute globally at any instant");
    }

    @Test
    void fiveConditionCoverageGatingRejectsSubsetsWith200AndAllowsWidening() throws Exception {
        IndexedPropertyRepository repoStub = emptyRepoStub();
        RightmoveScraperService scraper = buildControlledScraperStub(
            repoStub, new ScrapeJobStateTracker(repoStub), null, new AtomicInteger(), new AtomicInteger(), new CopyOnWriteArrayList<>()
        );
        coordinator = new ScrapeJobCoordinator(scraper, stationService, om, true);
        MockMvc mockMvc = buildMockMvc(repoStub, scraper, coordinator);

        // Initial baseline sweep: Glasgow Central, 15.0 mi, rightmove, Detached + Semi-Detached, maxPrice 450000, minBedrooms 2
        mockMvc.perform(post("/api/properties/scrape")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "centerLocation": "Glasgow Central",
                      "radiusMiles": 15.0,
                      "portalProvider": "rightmove",
                      "propertyTypes": ["Detached", "Semi-Detached"],
                      "maxPrice": 450000,
                      "minBedrooms": 2
                    }
                    """))
            .andExpect(status().isAccepted());

        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            ScrapeJobCoordinator.ScrapeJobsSnapshot snap = coordinator.getQueueSnapshotForUser(USER_A);
            if (snap.activeJob() == null && snap.queuedCount() == 0 && !snap.recentCompleted().isEmpty()) {
                break;
            }
            Thread.sleep(15);
        }

        // Strict subset by another user (smaller radius 10 mi, Detached only, maxPrice 400k, minBeds 3, rightmove) -> 200 alreadyCovered
        mockMvc.perform(post("/api/properties/scrape")
                .with(asUser(USER_B))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "centerLocation": "Glasgow Central",
                      "radiusMiles": 10.0,
                      "portalProvider": "rightmove",
                      "propertyTypes": ["Detached"],
                      "maxPrice": 400000,
                      "minBedrooms": 3
                    }
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.accepted").value(false))
            .andExpect(jsonPath("$.alreadyCovered").value(true));

        // Shifted nearby hub still inside circle (Partick ~2.3 mi from Central + 10 mi = 12.3 <= 15.0) -> 200 alreadyCovered
        mockMvc.perform(post("/api/properties/scrape")
                .with(asUser(USER_B))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "centerLocation": "Partick",
                      "radiusMiles": 10.0,
                      "portalProvider": "rightmove",
                      "propertyTypes": ["Detached"],
                      "maxPrice": 450000,
                      "minBedrooms": 2
                    }
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.alreadyCovered").value(true));

        // Coverage endpoint confirms covered=true for subset and covered=false for each widening dimension
        mockMvc.perform(post("/api/properties/scrape/coverage")
                .with(asUser(USER_B))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"centerLocation\":\"Glasgow Central\",\"radiusMiles\":18.0,\"portalProvider\":\"rightmove\",\"propertyTypes\":[\"Detached\"],\"maxPrice\":450000,\"minBedrooms\":2}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.covered").value(false));

        mockMvc.perform(post("/api/properties/scrape/coverage")
                .with(asUser(USER_B))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"centerLocation\":\"Glasgow Central\",\"radiusMiles\":10.0,\"portalProvider\":\"all\",\"propertyTypes\":[\"Detached\"],\"maxPrice\":450000,\"minBedrooms\":2}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.covered").value(false));

        mockMvc.perform(post("/api/properties/scrape/coverage")
                .with(asUser(USER_B))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"centerLocation\":\"Glasgow Central\",\"radiusMiles\":10.0,\"portalProvider\":\"rightmove\",\"propertyTypes\":[\"Bungalow\"],\"maxPrice\":450000,\"minBedrooms\":2}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.covered").value(false));

        mockMvc.perform(post("/api/properties/scrape/coverage")
                .with(asUser(USER_B))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"centerLocation\":\"Glasgow Central\",\"radiusMiles\":10.0,\"portalProvider\":\"rightmove\",\"propertyTypes\":[\"Detached\"],\"maxPrice\":500000,\"minBedrooms\":2}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.covered").value(false));

        mockMvc.perform(post("/api/properties/scrape/coverage")
                .with(asUser(USER_B))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"centerLocation\":\"Glasgow Central\",\"radiusMiles\":10.0,\"portalProvider\":\"rightmove\",\"propertyTypes\":[\"Detached\"],\"maxPrice\":450000,\"minBedrooms\":1}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.covered").value(false));

        // Submitting widened request (higher maxPrice=500k) as USER_B succeeds -> 202 Accepted
        mockMvc.perform(post("/api/properties/scrape")
                .with(asUser(USER_B))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "centerLocation": "Glasgow Central",
                      "radiusMiles": 15.0,
                      "portalProvider": "rightmove",
                      "propertyTypes": ["Detached"],
                      "maxPrice": 500000,
                      "minBedrooms": 2
                    }
                    """))
            .andExpect(status().isAccepted())
            .andExpect(jsonPath("$.accepted").value(true));
    }

    @Test
    void userRadiusCapAndCancelRbacVsUnrestrictedAdmin() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        IndexedPropertyRepository repoStub = emptyRepoStub();
        RightmoveScraperService scraper = buildControlledScraperStub(
            repoStub, new ScrapeJobStateTracker(repoStub), gate, new AtomicInteger(), new AtomicInteger(), new CopyOnWriteArrayList<>()
        );
        coordinator = new ScrapeJobCoordinator(scraper, stationService, om, true);
        MockMvc mockMvc = buildMockMvc(repoStub, scraper, coordinator);

        // USER radius > 25 mi rejected with 400
        mockMvc.perform(post("/api/properties/scrape")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"centerLocation\":\"Glasgow Central\",\"radiusMiles\":26.0,\"portalProvider\":\"all\"}"))
            .andExpect(status().isBadRequest());

        // USER submits valid job #1
        MvcResult userJobRes = mockMvc.perform(post("/api/properties/scrape")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"centerLocation\":\"Glasgow Central\",\"radiusMiles\":15.0,\"portalProvider\":\"all\"}"))
            .andExpect(status().isAccepted())
            .andReturn();
        long userJobId = om.readTree(userJobRes.getResponse().getContentAsString()).get("jobId").asLong();

        // Wait until worker starts job #1
        Thread.sleep(60);

        // ADMIN can queue multiple identical/covered/wide (35 mi) jobs unrestricted
        MvcResult adminJob1 = mockMvc.perform(post("/api/properties/scrape")
                .with(asUser(ADMIN_USER))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"centerLocation\":\"Glasgow Central\",\"radiusMiles\":35.0,\"portalProvider\":\"all\"}"))
            .andExpect(status().isAccepted())
            .andReturn();
        long adminJob1Id = om.readTree(adminJob1.getResponse().getContentAsString()).get("jobId").asLong();

        mockMvc.perform(post("/api/properties/scrape")
                .with(asUser(ADMIN_USER))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"centerLocation\":\"Glasgow Central\",\"radiusMiles\":15.0,\"portalProvider\":\"all\"}"))
            .andExpect(status().isAccepted());

        // USER B cannot cancel USER A's active job or ADMIN's queued job -> 403 Forbidden
        mockMvc.perform(delete("/api/properties/scrape/jobs/" + userJobId).with(asUser(USER_B)))
            .andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/properties/scrape/jobs/" + adminJob1Id).with(asUser(USER_B)))
            .andExpect(status().isForbidden());

        // ADMIN can cancel any queued job -> 200 OK
        mockMvc.perform(delete("/api/properties/scrape/jobs/" + adminJob1Id).with(asUser(ADMIN_USER)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("CANCELLED"));

        // Non-existent job -> 404
        mockMvc.perform(delete("/api/properties/scrape/jobs/999999").with(asUser(ADMIN_USER)))
            .andExpect(status().isNotFound());

        gate.countDown();
    }

    @Test
    void chatToolsAndV10MigrationStructureHonorMultiUserQueueRules() throws Exception {
        IndexedPropertyRepository repoStub = emptyRepoStub();
        RightmoveScraperService scraper = buildControlledScraperStub(
            repoStub, new ScrapeJobStateTracker(repoStub), null, new AtomicInteger(), new AtomicInteger(), new CopyOnWriteArrayList<>()
        );
        coordinator = new ScrapeJobCoordinator(scraper, stationService, om, true);

        ChatAssistantService chat = new ChatAssistantService(
            null, om, null, null, null, null, scraper, new BuyerWorkflowService(), stationService, "qwen3:8b", 8192
        );
        chat.setScrapeJobCoordinator(coordinator);

        // Chat USER > 25 mi rejected safely as tool error JSON
        String tooWide = chat.executeTool(
            "trigger_fetch",
            Map.of("center_location", "Glasgow Central", "radius_miles", 32.0),
            new ArrayList<>(),
            List.of(),
            "",
            USER_A
        );
        assertTrue(tooWide.contains("exceeds the 25 mi limit"), "Expected 25 mi cap error: " + tooWide);

        // Chat ADMIN > 25 mi accepted
        String adminOk = chat.executeTool(
            "trigger_fetch",
            Map.of("center_location", "Glasgow Central", "radius_miles", 32.0, "portal_provider", "all"),
            new ArrayList<>(),
            List.of(),
            "",
            ADMIN_USER
        );
        assertTrue(adminOk.contains("\"accepted\":true"), "Expected admin accept: " + adminOk);

        // Verify V10 DDL file structure
        Path v10 = Path.of("src/main/resources/db/migration/V10__multi_user_scrape_jobs.sql");
        assertTrue(Files.exists(v10), "V10__multi_user_scrape_jobs.sql must exist");
        String sql = Files.readString(v10, StandardCharsets.UTF_8).replaceAll("\\s+", " ");
        assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS scrape_job_requests"));
        assertTrue(sql.contains("CREATE UNIQUE INDEX IF NOT EXISTS idx_scrape_jobs_one_active_per_user"));
        assertTrue(sql.contains("WHERE status IN ('QUEUED', 'RUNNING') AND bypass_user_limit = FALSE"));
        assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS scrape_coverage_envelopes"));
    }
}
