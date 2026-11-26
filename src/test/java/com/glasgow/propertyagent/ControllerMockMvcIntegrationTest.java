package com.glasgow.propertyagent;

import com.glasgow.propertyagent.controller.BuyerWorkflowController;
import com.glasgow.propertyagent.controller.ChatController;
import com.glasgow.propertyagent.controller.GlobalApiExceptionHandler;
import com.glasgow.propertyagent.controller.PropertyAgentController;
import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.repository.IndexedPropertyRepository;
import com.glasgow.propertyagent.service.ai.ChatAssistantService;
import com.glasgow.propertyagent.service.ai.OllamaAgentService;
import com.glasgow.propertyagent.service.ai.PropertyEmbeddingService;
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
import com.glasgow.propertyagent.service.scraping.ScrapeJobStateTracker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B4-13: MockMvc HTTP integration suite exercising validation, GlobalApiExceptionHandler error payloads,
 * workflow mutations, Home Report multipart/text parsing, scrape locking, clear confirmation, log safety, and AI chat bounds.
 */
class ControllerMockMvcIntegrationTest {

    private ObjectMapper om;
    private Map<String, IndexedPropertyEntity> propertyStore;
    private AtomicBoolean scraperBusy;
    private PropertyAgentController propertyController;
    private MockMvc mockMvc;
    private LocalValidatorFactoryBean validator;
    private Path tempLogDir;
    private Path tempLogFile;

    private static RightmoveScraperService.ScrapeJobStatus sampleStatus(
            boolean running, boolean accepted, String jobType, String state, long totalIndexedCount, String msg) {
        return new RightmoveScraperService.ScrapeJobStatus(
            running, accepted, jobType, state, "Glasgow Central", 15.0,
            "", 0, 1, 0, 0, 0, "", "", "Idle",
            0, 0, 0, 0, 0, 0, totalIndexedCount,
            "", "", 0L, msg, "", 0.0, 0, 0, List.of()
        );
    }

    @BeforeEach
    void setUp() throws Exception {
        om = new ObjectMapper();
        propertyStore = new ConcurrentHashMap<>();
        scraperBusy = new AtomicBoolean(false);

        IndexedPropertyEntity entity = new IndexedPropertyEntity();
        entity.setListingId("RM-MOCK-1");
        entity.setTitle("4 Bed Detached — Rutherglen");
        entity.setAddress("24 Buchanan Drive, Rutherglen, G73 3AA");
        entity.setPropertyType("Detached");
        entity.setPriceGbp(395_000);
        entity.setPriceQualifier("Offers Over");
        entity.setBedrooms(4);
        entity.setLatitude(55.8285);
        entity.setLongitude(-4.2130);
        entity.setRightmoveUrl("https://www.rightmove.co.uk/properties/999001");
        entity.setNearestStationName("Rutherglen");
        entity.setDistanceToStationMiles(0.35);
        entity.setRawDescription("Spacious detached villa with downstairs WC and enclosed south garden.");
        entity.setIndexedAt(Instant.now());
        propertyStore.put(entity.getListingId(), entity);

        IndexedPropertyRepository repoStub = (IndexedPropertyRepository) Proxy.newProxyInstance(
            IndexedPropertyRepository.class.getClassLoader(),
            new Class<?>[]{IndexedPropertyRepository.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "count" -> (long) propertyStore.size();
                case "findAll" -> new ArrayList<>(propertyStore.values());
                case "findById" -> (args != null && args.length == 1)
                    ? Optional.ofNullable(propertyStore.get(args[0]))
                    : Optional.empty();
                case "findPriceGbpByListingId" -> (args != null && args.length == 1 && propertyStore.containsKey(args[0]))
                    ? Optional.of(propertyStore.get(args[0]).getPriceGbp())
                    : Optional.empty();
                case "findAllMetadataJson", "findAllStationUpgradeProjections" -> List.of();
                case "deleteAllInBatch" -> {
                    propertyStore.clear();
                    yield null;
                }
                default -> null;
            }
        );

        StationCommuteService stationService = new StationCommuteService(new OsmOverpassTransitClient(om), om);
        GlasgowSchoolAndAreaService schoolService = new GlasgowSchoolAndAreaService(om);
        OllamaAgentService ollamaAgent = new OllamaAgentService(om, null, "http://127.0.0.1:1", "gemma4:e4b", "gemma4:e4b");
        BuyerWorkflowService workflowService = new BuyerWorkflowService();
        HomeReportAnalyzerService hrService = new HomeReportAnalyzerService(om, null, "gemma4:e4b");
        PropertyEmbeddingService embeddingService = new PropertyEmbeddingService(null, repoStub, om, "http://127.0.0.1:1", "nomic-embed-text");

        ScrapeJobStateTracker stateTracker = new ScrapeJobStateTracker(repoStub);
        RightmoveScraperService scraperStub = new RightmoveScraperService(
            repoStub,
            stateTracker,
            new RightmovePortalClient(null, stationService, om, "TestAgent"),
            new OnTheMarketPortalClient(om, "TestAgent"),
            null,
            new PropertyMediaService()
        ) {
            private volatile boolean mediaCleared = false;

            @Override
            public ScrapeJobStatus startBackgroundScrape(String centerLocation, double radiusMiles, String provider, List<String> propertyTypes, int maxPrice, int minBedrooms) {
                if (scraperBusy.get()) {
                    return sampleStatus(true, false, "SCRAPE_AND_INDEX", "RUNNING", propertyStore.size(), "Already running");
                }
                return sampleStatus(true, true, "SCRAPE_AND_INDEX", "RUNNING", propertyStore.size(), "Started scrape");
            }

            @Override
            public ScrapeJobStatus startBackgroundReanalyzeLlm(int limit, boolean onlyFailed) {
                return sampleStatus(true, true, "REANALYZE_LLM", "RUNNING", propertyStore.size(), "Started reanalyze");
            }

            @Override
            public ScrapeJobStatus getScrapeJobStatus() {
                return sampleStatus(scraperBusy.get(), true, "IDLE", scraperBusy.get() ? "RUNNING" : "IDLE", propertyStore.size(), "Status");
            }

            @Override
            public boolean tryAcquireMaintenanceLock() {
                return !scraperBusy.get();
            }

            @Override
            public void clearAllDownloadedMedia() {
                mediaCleared = true;
            }
        };

        propertyController = new PropertyAgentController(
            repoStub,
            stationService,
            ollamaAgent,
            scraperStub,
            embeddingService,
            new PropertyMetadataCache(),
            workflowService,
            hrService,
            schoolService,
            new CommuteAdvisoryService(stationService, ollamaAgent),
            om,
            null
        );

        tempLogDir = Files.createTempDirectory("mockmvc-logs-");
        tempLogFile = tempLogDir.resolve("property-agent.log");
        Files.writeString(tempLogFile, "2026-11-24 INFO MockMvc log line\n", StandardCharsets.UTF_8);
        propertyController.setLogFilePath(tempLogFile);

        BuyerWorkflowController workflowController = new BuyerWorkflowController(workflowService, hrService, repoStub);

        ChatAssistantService fakeChatService = new ChatAssistantService(null, om, null, null, null, null, "qwen3:8b") {
            @Override
            public ChatResponse chat(ChatRequest request) {
                return new ChatResponse(
                    "Top pick: 24 Buchanan Drive, Rutherglen.",
                    List.of(),
                    List.of("search_properties {}"),
                    "qwen3:8b"
                );
            }
        };
        ChatController chatController = new ChatController(fakeChatService);

        validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();

        mockMvc = MockMvcBuilders
            .standaloneSetup(propertyController, workflowController, chatController)
            .setControllerAdvice(new GlobalApiExceptionHandler())
            .setValidator(validator)
            .build();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (validator != null) {
            validator.close();
        }
        if (tempLogFile != null) {
            Files.deleteIfExists(tempLogFile);
        }
        if (tempLogDir != null) {
            Files.deleteIfExists(tempLogDir);
        }
    }

    @Test
    void rankEndpointReturnsRankedPropertiesAndRejectsNegativeRadiusWith400() throws Exception {
        String validJson = """
            {
              "centerLocation": "Glasgow Central",
              "radiusMiles": 15.0,
              "propertyTypes": ["Detached"],
              "transportModes": ["Train"],
              "minServicesPerHour": 2,
              "maxPrice": 500000,
              "minBedrooms": 3,
              "maxDoorToCentralCommuteMins": 45
            }
            """;
        mockMvc.perform(post("/api/properties/rank")
                .contentType(MediaType.APPLICATION_JSON)
                .content(validJson))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].listingId").value("RM-MOCK-1"));

        String negativeRadiusJson = """
            {
              "centerLocation": "Glasgow Central",
              "radiusMiles": -5.0,
              "maxDoorToCentralCommuteMins": 45
            }
            """;
        mockMvc.perform(post("/api/properties/rank")
                .contentType(MediaType.APPLICATION_JSON)
                .content(negativeRadiusJson))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("Validation failed"))
            .andExpect(jsonPath("$.details", hasItem(containsString("radiusMiles"))));
    }

    @Test
    void inspectEndpointReturnsHydratedListingAnd404ForMissing() throws Exception {
        mockMvc.perform(post("/api/properties/RM-MOCK-1/inspect")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.listingId").value("RM-MOCK-1"))
            .andExpect(jsonPath("$.stationProfile.stationName").value("Rutherglen"));

        mockMvc.perform(post("/api/properties/RM-DOES-NOT-EXIST/inspect")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isNotFound());
    }

    @Test
    void workflowEndpointUpdatesValidFieldsAndRejectsInvalidAllowlists() throws Exception {
        String validWorkflow = """
            {
              "shortlisted": true,
              "viewingStatus": "BOOKED",
              "viewingNotes": "Booked Saturday viewing",
              "councilTaxBand": "E"
            }
            """;
        mockMvc.perform(put("/api/properties/RM-MOCK-1/workflow")
                .contentType(MediaType.APPLICATION_JSON)
                .content(validWorkflow))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.shortlisted").value(true))
            .andExpect(jsonPath("$.viewingStatus").value("BOOKED"))
            .andExpect(jsonPath("$.councilTaxBand").value("E"));

        String invalidStatus = """
            {
              "viewingStatus": "INVALID_STAGE"
            }
            """;
        mockMvc.perform(put("/api/properties/RM-MOCK-1/workflow")
                .contentType(MediaType.APPLICATION_JSON)
                .content(invalidStatus))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("Validation failed"));

        String invalidBand = """
            {
              "councilTaxBand": "Z"
            }
            """;
        mockMvc.perform(put("/api/properties/RM-MOCK-1/workflow")
                .contentType(MediaType.APPLICATION_JSON)
                .content(invalidBand))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("Validation failed"));
    }

    @Test
    void homeReportMultipartAndTextEndpointsExtractDataAndRejectEmptyInput() throws Exception {
        String hrText = """
            Scottish Single Survey Home Report
            Market Valuation: £420,000
            Council Tax Band: F
            Energy Performance Certificate Rating: B
            Gross internal floor area: 140 sq m
            Category 2 repairs: external timber painting required.
            """;
        MockMultipartFile validFile = new MockMultipartFile(
            "file",
            "home-report.txt",
            MediaType.TEXT_PLAIN_VALUE,
            hrText.getBytes(StandardCharsets.UTF_8)
        );
        mockMvc.perform(multipart("/api/properties/RM-MOCK-1/home-report").file(validFile))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.analysis.homeReportValuationGbp").value(420_000))
            .andExpect(jsonPath("$.workflow.councilTaxBand").value("F"));

        MockMultipartFile emptyFile = new MockMultipartFile("file", "empty.txt", MediaType.TEXT_PLAIN_VALUE, new byte[0]);
        mockMvc.perform(multipart("/api/properties/RM-MOCK-1/home-report").file(emptyFile))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").exists());

        mockMvc.perform(post("/api/properties/RM-MOCK-1/home-report-text")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rawText\":\"   \"}"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void scrapeReanalyzeClearAndLogsEndpointsEnforceLocksValidationAndPathSafety() throws Exception {
        mockMvc.perform(post("/api/properties/scrape")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"centerLocation\":\"Glasgow Central\",\"radiusMiles\":15.0}"))
            .andExpect(status().isAccepted())
            .andExpect(jsonPath("$.accepted").value(true));

        scraperBusy.set(true);
        mockMvc.perform(post("/api/properties/scrape")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"centerLocation\":\"Glasgow Central\",\"radiusMiles\":15.0}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.accepted").value(false));
        scraperBusy.set(false);

        mockMvc.perform(post("/api/properties/reanalyze-llm").param("limit", "-1"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error", containsString("limit")));

        mockMvc.perform(get("/api/properties/logs"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.logFilePath").value("logs/property-agent.log"))
            .andExpect(jsonPath("$.logFilePath", not(containsString(":\\"))))
            .andExpect(jsonPath("$.lines.length()", greaterThanOrEqualTo(1)))
            .andExpect(jsonPath("$.lines[0]", containsString("MockMvc log line")));

        mockMvc.perform(delete("/api/properties/clear"))
            .andExpect(status().isBadRequest());

        mockMvc.perform(delete("/api/properties/clear").param("confirm", "true"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.deletedCount").value(1))
            .andExpect(jsonPath("$.totalIndexedCount").value(0));
        assertTrue(propertyStore.isEmpty());
    }

    @Test
    void chatEndpointReturnsReplyAndRejectsEmptyOrOversizedConversations() throws Exception {
        mockMvc.perform(post("/api/chat")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"messages\":[{\"role\":\"user\",\"content\":\"Find a house\"}]}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.reply", containsString("Buchanan Drive")))
            .andExpect(jsonPath("$.model").value("qwen3:8b"));

        mockMvc.perform(post("/api/chat")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"messages\":[]}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error", containsString("messages")));

        List<Map<String, String>> tooMany = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            tooMany.add(Map.of("role", "user", "content", "msg " + i));
        }
        String overLimitJson = om.writeValueAsString(Map.of("messages", tooMany));
        assertEquals(51, tooMany.size());
        mockMvc.perform(post("/api/chat")
                .contentType(MediaType.APPLICATION_JSON)
                .content(overLimitJson))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error", containsString("Too many messages")));
    }
}
