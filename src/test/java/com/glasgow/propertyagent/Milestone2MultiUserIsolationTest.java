package com.glasgow.propertyagent;

import com.glasgow.propertyagent.controller.BuyerWorkflowController;
import com.glasgow.propertyagent.controller.GlobalApiExceptionHandler;
import com.glasgow.propertyagent.controller.PropertyAgentController;
import com.glasgow.propertyagent.controller.UserProfileController;
import com.glasgow.propertyagent.entity.AppUserEntity;
import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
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
import com.glasgow.propertyagent.service.app.UserProfileService;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies Milestone 2: Strict per-user isolation across buyer workflow, Home Reports,
 * timestamped private comments, saved target stations, synced user preferences,
 * chat tool execution, and V9 Flyway migration DDL.
 */
class Milestone2MultiUserIsolationTest {

    private static final CurrentUser USER_A = new CurrentUser(
        "cf-alice-001", "alice@example.com", "Alice", AppUserEntity.ROLE_USER, CurrentUser.AUTH_MODE_CLOUDFLARE_ACCESS
    );
    private static final CurrentUser USER_B = new CurrentUser(
        "cf-bob-002", "bob@example.com", "Bob", AppUserEntity.ROLE_USER, CurrentUser.AUTH_MODE_CLOUDFLARE_ACCESS
    );

    private ObjectMapper om;
    private BuyerWorkflowService workflowService;
    private UserProfileService userProfileService;
    private ChatAssistantService chatService;
    private LocalValidatorFactoryBean validator;
    private MockMvc mockMvc;

    private static RequestPostProcessor asUser(CurrentUser user) {
        return request -> {
            request.setAttribute(RequestUserContext.ATTR_CURRENT_USER, user);
            return request;
        };
    }

    @BeforeEach
    void setUp() {
        om = new ObjectMapper();
        workflowService = new BuyerWorkflowService();
        userProfileService = new UserProfileService();

        IndexedPropertyEntity prop1 = new IndexedPropertyEntity();
        prop1.setListingId("RM-ISO-1");
        prop1.setTitle("4 Bed Detached — Bearsden");
        prop1.setAddress("12 Westbourne Drive, Bearsden, G61 4AA");
        prop1.setPropertyType("Detached");
        prop1.setPriceGbp(410_000);
        prop1.setPriceQualifier("Offers Over");
        prop1.setBedrooms(4);
        prop1.setLatitude(55.9185);
        prop1.setLongitude(-4.3330);
        prop1.setRightmoveUrl("https://www.rightmove.co.uk/properties/111001");
        prop1.setNearestStationName("Bearsden");
        prop1.setDistanceToStationMiles(0.3);
        prop1.setRawDescription("Detached villa near station.");
        prop1.setIndexedAt(Instant.now());

        IndexedPropertyEntity prop2 = new IndexedPropertyEntity();
        prop2.setListingId("RM-ISO-2");
        prop2.setTitle("3 Bed Semi-Detached — Milngavie");
        prop2.setAddress("8 Craigton Road, Milngavie, G62 7AA");
        prop2.setPropertyType("Semi-Detached");
        prop2.setPriceGbp(345_000);
        prop2.setPriceQualifier("Fixed Price");
        prop2.setBedrooms(3);
        prop2.setLatitude(55.9410);
        prop2.setLongitude(-4.3180);
        prop2.setRightmoveUrl("https://www.rightmove.co.uk/properties/111002");
        prop2.setNearestStationName("Milngavie");
        prop2.setDistanceToStationMiles(0.4);
        prop2.setRawDescription("Semi-detached family home.");
        prop2.setIndexedAt(Instant.now());

        Map<String, IndexedPropertyEntity> catalog = Map.of(
            prop1.getListingId(), prop1,
            prop2.getListingId(), prop2
        );

        IndexedPropertyRepository repoStub = (IndexedPropertyRepository) Proxy.newProxyInstance(
            IndexedPropertyRepository.class.getClassLoader(),
            new Class<?>[]{IndexedPropertyRepository.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "count" -> (long) catalog.size();
                case "findAll" -> new ArrayList<>(catalog.values());
                case "findById" -> (args != null && args.length == 1)
                    ? Optional.ofNullable(catalog.get(args[0]))
                    : Optional.empty();
                case "findPriceGbpByListingId" -> (args != null && args.length == 1 && catalog.containsKey(args[0]))
                    ? Optional.of(catalog.get(args[0]).getPriceGbp())
                    : Optional.empty();
                case "findAllMetadataJson", "findAllStationUpgradeProjections" -> List.of();
                default -> null;
            }
        );

        StationCommuteService stationService = new StationCommuteService(new OsmOverpassTransitClient(om), om);
        GlasgowSchoolAndAreaService schoolService = new GlasgowSchoolAndAreaService(om);
        OllamaAgentService ollamaAgent = new OllamaAgentService(om, null, "http://127.0.0.1:1", "gemma4:e4b", "gemma4:e4b");
        HomeReportAnalyzerService hrService = new HomeReportAnalyzerService(om, null, "gemma4:e4b");

        PropertyAgentController propertyController = new PropertyAgentController(
            repoStub, stationService, ollamaAgent, null, null, new PropertyMetadataCache(),
            workflowService, hrService, schoolService, new CommuteAdvisoryService(stationService, ollamaAgent), om, null
        );
        BuyerWorkflowController workflowController = new BuyerWorkflowController(workflowService, hrService, repoStub);
        UserProfileController profileController = new UserProfileController(userProfileService);

        chatService = new ChatAssistantService(
            null, om, null, null, null, null, null, workflowService, stationService, "qwen3:8b", 8192
        );

        validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();

        mockMvc = MockMvcBuilders
            .standaloneSetup(propertyController, workflowController, profileController)
            .setControllerAdvice(new GlobalApiExceptionHandler())
            .setValidator(validator)
            .build();
    }

    @AfterEach
    void tearDown() {
        if (validator != null) {
            validator.close();
        }
    }

    @Test
    void workflowHomeReportsRankAndInspectAreStrictlyIsolatedBetweenUsers() throws Exception {
        // User A shortlists RM-ISO-1, hides RM-ISO-2, and analyzes a private Home Report on RM-ISO-1
        mockMvc.perform(put("/api/properties/RM-ISO-1/workflow")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"shortlisted\":true,\"viewingStatus\":\"BOOKED\",\"viewingNotes\":\"Alice private view\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.shortlisted").value(true));

        mockMvc.perform(put("/api/properties/RM-ISO-2/workflow")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"hidden\":true}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.hidden").value(true));

        String hrPayload = om.writeValueAsString(Map.of(
            "rawText",
            "Scottish Single Survey Home Report\nMarket Valuation: £430,000\nCouncil Tax Band: F\nGross internal floor area: 145 sq m\n"
        ));
        mockMvc.perform(post("/api/properties/RM-ISO-1/home-report-text")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content(hrPayload))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.workflow.homeReportValuationGbp").value(430000));

        // User A sees summary counts (1 shortlisted, 1 hidden, 1 HR) and does not see hidden RM-ISO-2 in ALL rank
        mockMvc.perform(get("/api/properties/workflow-summary").with(asUser(USER_A)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.shortlistedCount").value(1))
            .andExpect(jsonPath("$.hiddenCount").value(1))
            .andExpect(jsonPath("$.homeReportsCount").value(1));

        String rankBody = "{\"centerLocation\":\"Glasgow Central\",\"radiusMiles\":25.0,\"propertyTypes\":[\"Detached\",\"Semi-Detached\"],\"maxPrice\":500000,\"minBedrooms\":1,\"maxDoorToCentralCommuteMins\":60}";

        mockMvc.perform(post("/api/properties/rank")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content(rankBody))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].listingId").value("RM-ISO-1"))
            .andExpect(jsonPath("$[0].workflow.shortlisted").value(true))
            .andExpect(jsonPath("$[0].workflow.homeReportValuationGbp").value(430000));

        // User B has completely clean state: 0 summary counts, sees BOTH properties in ALL rank, 0 shortlisted in SHORTLISTED tab
        mockMvc.perform(get("/api/properties/workflow-summary").with(asUser(USER_B)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.shortlistedCount").value(0))
            .andExpect(jsonPath("$.hiddenCount").value(0))
            .andExpect(jsonPath("$.homeReportsCount").value(0));

        mockMvc.perform(post("/api/properties/rank")
                .with(asUser(USER_B))
                .contentType(MediaType.APPLICATION_JSON)
                .content(rankBody))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(2));

        // Inspecting RM-ISO-1 as User B must NOT expose Alice's viewing notes or Home Report
        mockMvc.perform(post("/api/properties/RM-ISO-1/inspect")
                .with(asUser(USER_B))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.workflow.shortlisted").value(false))
            .andExpect(jsonPath("$.workflow.viewingStatus").value("NONE"))
            .andExpect(jsonPath("$.workflow.viewingNotes").value(""))
            .andExpect(jsonPath("$.workflow.homeReportValuationGbp").doesNotExist());

        // Inspecting RM-ISO-1 as User A returns Alice's full state
        mockMvc.perform(post("/api/properties/RM-ISO-1/inspect")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.workflow.shortlisted").value(true))
            .andExpect(jsonPath("$.workflow.homeReportValuationGbp").value(430000));
    }

    @Test
    void privateTimestampedCommentsCrudOwnershipAndRankCountHydration() throws Exception {
        MvcResult createRes = mockMvc.perform(post("/api/properties/RM-ISO-1/comments")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"body\":\"South garden gets afternoon sun\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.body").value("South garden gets afternoon sun"))
            .andReturn();
        long aliceCommentId = om.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        mockMvc.perform(post("/api/properties/RM-ISO-1/comments")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"body\":\"Ask solicitor about roof tiles\"}"))
            .andExpect(status().isCreated());

        // User B sees 0 comments on RM-ISO-1 and gets 404 trying to edit/delete Alice's comment
        mockMvc.perform(get("/api/properties/RM-ISO-1/comments").with(asUser(USER_B)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(0));

        mockMvc.perform(put("/api/properties/RM-ISO-1/comments/" + aliceCommentId)
                .with(asUser(USER_B))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"body\":\"Tampered note\"}"))
            .andExpect(status().isNotFound());

        mockMvc.perform(delete("/api/properties/RM-ISO-1/comments/" + aliceCommentId)
                .with(asUser(USER_B)))
            .andExpect(status().isNotFound());

        // User A updates and verifies commentsCount is hydrated on /inspect and /rank
        mockMvc.perform(put("/api/properties/RM-ISO-1/comments/" + aliceCommentId)
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"body\":\"South garden gets sun until 7pm\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.body").value("South garden gets sun until 7pm"));

        mockMvc.perform(post("/api/properties/RM-ISO-1/inspect")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.workflow.commentsCount").value(2));

        mockMvc.perform(post("/api/properties/RM-ISO-1/inspect")
                .with(asUser(USER_B))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.workflow.commentsCount").value(0));

        // User A deletes one comment; count drops to 1
        mockMvc.perform(delete("/api/properties/RM-ISO-1/comments/" + aliceCommentId)
                .with(asUser(USER_A)))
            .andExpect(status().isOk());

        mockMvc.perform(get("/api/properties/RM-ISO-1/comments").with(asUser(USER_A)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void savedTargetStationsAtomicDefaultSwitchAndCrossUserOwnership() throws Exception {
        MvcResult firstRes = mockMvc.perform(post("/api/me/saved-stations")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"label\":\"City Office\",\"stationName\":\"Glasgow Central\",\"transportModes\":[\"Train\"],\"maxCommuteMins\":35,\"isDefault\":true}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.isDefault").value(true))
            .andReturn();
        long st1Id = om.readTree(firstRes.getResponse().getContentAsString()).get("id").asLong();

        MvcResult secondRes = mockMvc.perform(post("/api/me/saved-stations")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"label\":\"Hospital Shift\",\"stationName\":\"QEUH\",\"transportModes\":[\"Subway\",\"Bus\"],\"maxCommuteMins\":30,\"isDefault\":true}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.isDefault").value(true))
            .andReturn();
        long st2Id = om.readTree(secondRes.getResponse().getContentAsString()).get("id").asLong();

        // Only 1 station may remain default for Alice (st2 promoted, st1 cleared)
        MvcResult listRes = mockMvc.perform(get("/api/me/saved-stations").with(asUser(USER_A)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(2))
            .andReturn();
        JsonNode stations = om.readTree(listRes.getResponse().getContentAsString());
        int defaultCount = 0;
        for (JsonNode st : stations) {
            if (st.get("isDefault").asBoolean()) {
                defaultCount++;
                assertEquals(st2Id, st.get("id").asLong());
            }
        }
        assertEquals(1, defaultCount);

        // User A's default uncustomized preferences adopt Alice's default saved station ("QEUH")
        mockMvc.perform(get("/api/me/preferences").with(asUser(USER_A)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.customized").value(false))
            .andExpect(jsonPath("$.centerLocation").value("QEUH"))
            .andExpect(jsonPath("$.maxDoorToCentralCommuteMins").value(30));

        // User B has 0 saved stations, default "Glasgow Central", and gets 404 editing/deleting Alice's stations
        mockMvc.perform(get("/api/me/saved-stations").with(asUser(USER_B)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(0));

        mockMvc.perform(put("/api/me/saved-stations/" + st1Id)
                .with(asUser(USER_B))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"label\":\"Hijack\",\"stationName\":\"Partick\",\"isDefault\":true}"))
            .andExpect(status().isNotFound());

        mockMvc.perform(delete("/api/me/saved-stations/" + st1Id).with(asUser(USER_B)))
            .andExpect(status().isNotFound());
    }

    @Test
    void userPreferencesPersistPerUserAndClampInvalidCombinations() throws Exception {
        String alicePrefs = """
            {
              "centerLocation": "Hillhead Subway",
              "radiusMiles": 12.5,
              "maxDoorToCentralCommuteMins": 25,
              "transportModes": ["Subway", "Bus"],
              "minServicesPerHour": 6,
              "secondCenterLocation": "QEUH",
              "maxSecondCommuteMins": 35,
              "maxPrice": 425000,
              "minBedrooms": 3,
              "propertyTypes": ["Detached"],
              "firstTimeBuyer": true,
              "additionalDwelling": true,
              "dynamicCriteria": [{"rule": "South garden", "priority": "MUST_HAVE"}],
              "theme": "dark"
            }
            """;

        mockMvc.perform(put("/api/me/preferences")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content(alicePrefs))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.customized").value(true))
            .andExpect(jsonPath("$.centerLocation").value("Hillhead Subway"))
            .andExpect(jsonPath("$.theme").value("dark"))
            .andExpect(jsonPath("$.additionalDwelling").value(true))
            .andExpect(jsonPath("$.firstTimeBuyer").value(false));

        // Out-of-range radius rejects via bean validation (400)
        mockMvc.perform(put("/api/me/preferences")
                .with(asUser(USER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"radiusMiles\": 120.0}"))
            .andExpect(status().isBadRequest());

        // User B preferences remain isolated defaults
        mockMvc.perform(get("/api/me/preferences").with(asUser(USER_B)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.customized").value(false))
            .andExpect(jsonPath("$.centerLocation").value("Glasgow Central"))
            .andExpect(jsonPath("$.theme").value("light"));
    }

    @Test
    void chatToolUpdateBuyerWorkflowIsScopedToCurrentUser() throws Exception {
        String outA = chatService.executeTool(
            "update_buyer_workflow",
            Map.of("listing_id", "RM-ISO-2", "shortlisted", true, "viewing_status", "VISITED"),
            new ArrayList<>(),
            List.of(),
            "",
            USER_A
        );
        assertTrue(outA.contains("\"status\":\"updated\""), "Expected updated JSON: " + outA);
        assertTrue(workflowService.getShortlistedListingIds(USER_A.userId()).contains("RM-ISO-2"));
        assertFalse(workflowService.getShortlistedListingIds(USER_B.userId()).contains("RM-ISO-2"));
        assertEquals("VISITED", workflowService.getState(USER_A.userId(), "RM-ISO-2").viewingStatus());
        assertEquals("NONE", workflowService.getState(USER_B.userId(), "RM-ISO-2").viewingStatus());
    }

    @Test
    void v9MigrationContainsCompositePkCommentsBackfillSavedStationsAndPreferences() throws Exception {
        Path v9Path = Path.of("src/main/resources/db/migration/V9__user_multiuser_state.sql");
        assertTrue(Files.exists(v9Path), "V9__user_multiuser_state.sql must exist");
        String sql = Files.readString(v9Path, StandardCharsets.UTF_8).replaceAll("\\s+", " ");

        assertTrue(sql.contains("ADD CONSTRAINT pk_user_property_state PRIMARY KEY (user_id, listing_id)"));
        assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS user_property_comments"));
        assertTrue(sql.contains("INSERT INTO user_property_comments (user_id, listing_id, body, created_at, updated_at)"));
        assertTrue(sql.contains("CREATE UNIQUE INDEX IF NOT EXISTS idx_user_saved_stations_one_default"));
        assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS user_preferences"));
    }
}
