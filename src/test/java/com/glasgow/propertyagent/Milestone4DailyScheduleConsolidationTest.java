package com.glasgow.propertyagent;

import com.glasgow.propertyagent.controller.GlobalApiExceptionHandler;
import com.glasgow.propertyagent.controller.PropertyAgentController;
import com.glasgow.propertyagent.controller.UserProfileController;
import com.glasgow.propertyagent.entity.AppUserEntity;
import com.glasgow.propertyagent.entity.ScrapeJobRequestEntity;
import com.glasgow.propertyagent.repository.IndexedPropertyRepository;
import com.glasgow.propertyagent.security.CurrentUser;
import com.glasgow.propertyagent.security.RequestUserContext;
import com.glasgow.propertyagent.service.ai.OllamaAgentService;
import com.glasgow.propertyagent.service.app.BuyerWorkflowService;
import com.glasgow.propertyagent.service.app.CommuteAdvisoryService;
import com.glasgow.propertyagent.service.app.GlasgowSchoolAndAreaService;
import com.glasgow.propertyagent.service.app.HomeReportAnalyzerService;
import com.glasgow.propertyagent.service.app.OsmOverpassTransitClient;
import com.glasgow.propertyagent.service.app.PropertyMetadataCache;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import com.glasgow.propertyagent.service.app.UserProfileService;
import com.glasgow.propertyagent.service.schedule.DailyFetchScheduleProperties;
import com.glasgow.propertyagent.service.schedule.DailyScheduleConsolidator;
import com.glasgow.propertyagent.service.schedule.PropertyDailyFetchScheduler;
import com.glasgow.propertyagent.service.schedule.UserScrapeScheduleService;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies Milestone 4: DailyScheduleConsolidator widest-search circle merging & filter union,
 * UserScrapeScheduleService 1-slot per-user persistence & auto-sync on widened scrapes,
 * USER <= 25 mi vs ADMIN unlimited schedule bounds, PropertyDailyFetchScheduler integration,
 * and V11 Flyway migration DDL.
 */
class Milestone4DailyScheduleConsolidationTest {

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
    private DailyScheduleConsolidator consolidator;
    private UserScrapeScheduleService scheduleService;
    private ScrapeJobCoordinator coordinator;
    private PropertyDailyFetchScheduler scheduler;
    private LocalValidatorFactoryBean validator;

    private static RequestPostProcessor asUser(CurrentUser user) {
        return request -> {
            request.setAttribute(RequestUserContext.ATTR_CURRENT_USER, user);
            return request;
        };
    }

    @BeforeEach
    void setUp() {
        om = new ObjectMapper();
        stationService = new StationCommuteService(new OsmOverpassTransitClient(om), om);
        consolidator = new DailyScheduleConsolidator();
        scheduleService = new UserScrapeScheduleService(null, stationService, om);
    }

    @AfterEach
    void tearDown() {
        if (scheduler != null) {
            scheduler.shutdown();
            scheduler = null;
        }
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
    void consolidatorMergesSubsumedCirclesIntoWidestSupersetAndPreservesDisjointCircles() {
        double[] glasgow = stationService.resolveCenterCoordinates("Glasgow Central");
        double[] bearsden = stationService.resolveCenterCoordinates("Bearsden"); // ~5.5 mi NW of Central
        double[] edinburgh = new double[]{55.9533, -3.1883}; // ~42 mi East -> disjoint

        // Glasgow 15 mi (subsumes Bearsden 5 mi because 5.5 + 5 <= 15)
        DailyScheduleConsolidator.ScheduleSpec specA = new DailyScheduleConsolidator.ScheduleSpec(
            "user:a", "Glasgow Central", glasgow[0], glasgow[1], 15.0,
            "rightmove", List.of("Detached"), 350_000, 3
        );
        DailyScheduleConsolidator.ScheduleSpec specB = new DailyScheduleConsolidator.ScheduleSpec(
            "user:b", "Bearsden", bearsden[0], bearsden[1], 5.0,
            "onthemarket", List.of("Detached", "Bungalow"), 500_000, 2
        );
        DailyScheduleConsolidator.ScheduleSpec specC = new DailyScheduleConsolidator.ScheduleSpec(
            "user:c", "Edinburgh", edinburgh[0], edinburgh[1], 10.0,
            "rightmove", List.of("Flat"), 400_000, 1
        );

        List<DailyScheduleConsolidator.ConsolidatedSweep> sweeps = consolidator.consolidate(List.of(specB, specA, specC));
        assertEquals(2, sweeps.size(), "Contained Bearsden circle should merge into Glasgow; Edinburgh stays separate");

        DailyScheduleConsolidator.ConsolidatedSweep west = sweeps.stream()
            .filter(s -> "Glasgow Central".equals(s.centerLocation()))
            .findFirst().orElseThrow();
        assertEquals(15.0, west.radiusMiles(), 0.01);
        assertEquals("all", west.portalProvider(), "Distinct providers (rightmove + onthemarket) widen to 'all'");
        assertEquals(List.of("Detached", "Bungalow"), west.propertyTypes());
        assertEquals(500_000, west.maxPrice(), "Higher price ceiling wins");
        assertEquals(2, west.minBedrooms(), "Lower bedroom floor wins");
        assertEquals(2, west.mergedScheduleCount());

        // Adding an uncapped (0) spec inside the Glasgow circle widens maxPrice to 0
        DailyScheduleConsolidator.ScheduleSpec specUncapped = new DailyScheduleConsolidator.ScheduleSpec(
            "user:d", "Partick", bearsden[0], bearsden[1], 4.0,
            "rightmove", List.of(), 0, 1
        );
        List<DailyScheduleConsolidator.ConsolidatedSweep> uncappedSweeps = consolidator.consolidate(List.of(specA, specUncapped));
        assertEquals(1, uncappedSweeps.size());
        assertEquals(0, uncappedSweeps.get(0).maxPrice(), "Uncapped (0) must override capped price");
        assertTrue(uncappedSweeps.get(0).propertyTypes().isEmpty(), "Empty propertyTypes (ALL) widens superset");
    }

    @Test
    void scrapeScheduleEndpointsIsolateUsersEnforce25MiCapForUserAndAllowAdminRadius() throws Exception {
        UserProfileController controller = new UserProfileController(new UserProfileService(), scheduleService);
        validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        MockMvc mockMvc = MockMvcBuilders
            .standaloneSetup(controller)
            .setControllerAdvice(new GlobalApiExceptionHandler())
            .setValidator(validator)
            .build();

        // Unconfigured default for USER_A
        mockMvc.perform(get("/api/me/scrape-schedule").with(asUser(USER_A)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.configured").value(false))
            .andExpect(jsonPath("$.enabled").value(false));

        // USER_A > 25 mi rejected with 400
        mockMvc.perform(put("/api/me/scrape-schedule")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\":true,\"centerLocation\":\"Bearsden\",\"radiusMiles\":28.0}"))
            .andExpect(status().isBadRequest());

        // USER_A saves valid 18 mi schedule
        mockMvc.perform(put("/api/me/scrape-schedule")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\":true,\"centerLocation\":\"Bearsden\",\"radiusMiles\":18.0,\"portalProvider\":\"all\",\"maxPrice\":475000,\"minBedrooms\":3}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.configured").value(true))
            .andExpect(jsonPath("$.enabled").value(true))
            .andExpect(jsonPath("$.centerLocation").value("Bearsden"))
            .andExpect(jsonPath("$.radiusMiles").value(18.0));

        // USER_B still sees unconfigured schedule (strict isolation)
        mockMvc.perform(get("/api/me/scrape-schedule").with(asUser(USER_B)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.configured").value(false));

        // ADMIN can set 35 mi daily schedule unrestricted
        mockMvc.perform(put("/api/me/scrape-schedule")
                .with(asUser(ADMIN_USER))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\":true,\"centerLocation\":\"Glasgow Central\",\"radiusMiles\":35.0}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.radiusMiles").value(35.0));
    }

    @Test
    void coordinatorAutoSyncsAndWidensUsersSingleDailyScheduleAndSchedulerEnqueuesConsolidatedSweep() throws Exception {
        IndexedPropertyRepository repoStub = (IndexedPropertyRepository) Proxy.newProxyInstance(
            IndexedPropertyRepository.class.getClassLoader(),
            new Class<?>[]{IndexedPropertyRepository.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "count" -> 0L;
                case "findAll", "findAllMetadataJson", "findAllStationUpgradeProjections" -> List.of();
                default -> null;
            }
        );

        RightmoveScraperService scraper = new RightmoveScraperService(
            repoStub,
            new ScrapeJobStateTracker(repoStub),
            new RightmovePortalClient(null, stationService, om, "TestAgent"),
            new OnTheMarketPortalClient(om, "TestAgent"),
            null,
            new PropertyMediaService()
        );

        // Keep dispatcher stopped so queued jobs remain inspectable in queue snapshot
        coordinator = new ScrapeJobCoordinator(scraper, stationService, om, false);
        coordinator.setUserScrapeScheduleService(scheduleService);

        // 1. User A submits initial narrow search
        ScrapeJobCoordinator.SubmitOutcome first = coordinator.submitScrapeRequest(
            USER_A,
            new ScrapeJobCoordinator.ScrapeSubmitRequest(
                "Glasgow Central", 10.0, "rightmove", List.of("Detached"), 350_000, 3
            ),
            false
        );
        assertTrue(first.accepted());

        UserScrapeScheduleService.UserScrapeScheduleDto afterFirst = scheduleService.getSchedule(USER_A);
        assertTrue(afterFirst.configured());
        assertEquals(10.0, afterFirst.radiusMiles(), 0.01);
        assertEquals(350_000, afterFirst.maxPrice());
        assertEquals(3, afterFirst.minBedrooms());

        // Cancel User A's queued job so User A can widen cleanly without 409 limit
        coordinator.cancelJob(USER_A, first.jobId());

        // 2. User A widens radius, types, price, bedrooms, and portal -> schedule slot widens rather than duplicating
        ScrapeJobCoordinator.SubmitOutcome widened = coordinator.submitScrapeRequest(
            USER_A,
            new ScrapeJobCoordinator.ScrapeSubmitRequest(
                "Glasgow Central", 15.0, "onthemarket", List.of("Semi-Detached"), 475_000, 2
            ),
            false
        );
        assertTrue(widened.accepted());
        coordinator.cancelJob(USER_A, widened.jobId());

        UserScrapeScheduleService.UserScrapeScheduleDto afterWide = scheduleService.getSchedule(USER_A);
        assertEquals(15.0, afterWide.radiusMiles(), 0.01);
        assertEquals("all", afterWide.portalProvider());
        assertEquals(List.of("Detached", "Semi-Detached"), afterWide.propertyTypes());
        assertEquals(475_000, afterWide.maxPrice());
        assertEquals(2, afterWide.minBedrooms());

        // Also add User B overlapping inside Glasgow 15 mi
        scheduleService.saveSchedule(
            USER_B,
            new UserScrapeScheduleService.UserScrapeScheduleRequest(
                true, 4, "Bearsden", 6.0, "rightmove", List.of("Bungalow"), 520_000, 2
            )
        );
        assertEquals(2, scheduleService.listEnabledSchedules().size());

        DailyFetchScheduleProperties props = new DailyFetchScheduleProperties();
        props.setCenterLocation("Glasgow Central");
        props.setRadiusMiles(12.0);
        props.setPortalProvider("rightmove");
        props.setMaxPrice(300_000);
        props.setMinBedrooms(3);
        props.setPropertyTypes(List.of("Detached"));

        scheduler = new PropertyDailyFetchScheduler(scraper, props);
        scheduler.setDailyScheduleConsolidator(consolidator);
        scheduler.setUserScrapeScheduleService(scheduleService);
        scheduler.setScrapeJobCoordinator(coordinator);
        scheduler.setStationCommuteService(stationService);

        RightmoveScraperService.ScrapeJobStatus triggerRes = scheduler.triggerManualFetch();
        assertTrue(triggerRes.accepted());

        // Overlapping schedules + baseline consolidate into 1 single widest DAILY_SCHEDULE job
        ScrapeJobCoordinator.ScrapeJobsSnapshot snap = coordinator.getQueueSnapshotForUser(ADMIN_USER);
        assertEquals(1, snap.queuedCount());
        assertEquals(ScrapeJobRequestEntity.SOURCE_DAILY_SCHEDULE, snap.queuedJobs().get(0).source());
        assertEquals("Glasgow Central", snap.queuedJobs().get(0).centerLocation());
        assertEquals(15.0, snap.queuedJobs().get(0).radiusMiles(), 0.01);

        // Both enabled user schedules marked triggered today in Europe/London
        assertNotNull(scheduleService.getSchedule(USER_A).lastTriggeredOn());
        assertNotNull(scheduleService.getSchedule(USER_B).lastTriggeredOn());

        // Controller schedule endpoint exposes anonymized consolidatedSweeps
        OllamaAgentService ollama = new OllamaAgentService(om, null, "http://127.0.0.1:1", "gemma4:E2B", "gemma4:E2B");
        PropertyAgentController controller = new PropertyAgentController(
            repoStub, stationService, ollama, scraper, null, new PropertyMetadataCache(),
            new BuyerWorkflowService(), new HomeReportAnalyzerService(om, null, "gemma4:E2B"),
            new GlasgowSchoolAndAreaService(om), new CommuteAdvisoryService(stationService, ollama), om, null
        );
        controller.setDailyFetchScheduler(scheduler);
        MockMvc ctrlMvc = MockMvcBuilders.standaloneSetup(controller).build();

        ctrlMvc.perform(get("/api/properties/scrape/schedule"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.consolidatedSweeps.length()").value(1))
            .andExpect(jsonPath("$.consolidatedSweeps[0].maxPrice").value(520_000))
            .andExpect(jsonPath("$.consolidatedSweeps[0].portalProvider").value("all"))
            .andExpect(jsonPath("$.consolidatedSweeps[0].mergedScheduleCount").value(3));
    }

    @Test
    void v11MigrationAddsHouseholdIdAndUserScrapeSchedules() throws Exception {
        Path v11 = Path.of("src/main/resources/db/migration/V11__user_scrape_schedules.sql");
        assertTrue(Files.exists(v11), "V11__user_scrape_schedules.sql must exist");
        String sql = Files.readString(v11, StandardCharsets.UTF_8).replaceAll("\\s+", " ");
        assertTrue(sql.contains("ADD COLUMN IF NOT EXISTS household_id VARCHAR(64)"));
        assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS user_scrape_schedules"));
        assertTrue(sql.contains("CREATE INDEX IF NOT EXISTS idx_user_scrape_schedules_enabled"));
    }
}
