package com.glasgow.propertyagent;

import com.glasgow.propertyagent.controller.PropertyAgentController;
import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.model.ExtractedPropertyMetadata;
import com.glasgow.propertyagent.repository.UserPropertyStateRepository;
import com.glasgow.propertyagent.service.ai.ChatAssistantService;
import com.glasgow.propertyagent.service.ai.HeuristicMetadataExtractor;
import com.glasgow.propertyagent.service.ai.OllamaAgentService;
import com.glasgow.propertyagent.service.ai.OllamaApiClient;
import com.glasgow.propertyagent.service.ai.OllamaPromptTemplates;
import com.glasgow.propertyagent.service.ai.PropertyEmbeddingService;
import com.glasgow.propertyagent.service.ai.VisionImagePreprocessor;
import com.glasgow.propertyagent.service.ai.WebSearchClient;
import com.glasgow.propertyagent.service.app.BuyerWorkflowService;
import com.glasgow.propertyagent.service.app.CommuteAdvisoryService;
import com.glasgow.propertyagent.service.app.HomeReportAnalyzerService;
import com.glasgow.propertyagent.service.app.OsmOverpassTransitClient;
import com.glasgow.propertyagent.service.app.PropertyMetadataCache;
import com.glasgow.propertyagent.service.app.PropertyScoringEngine;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import com.glasgow.propertyagent.service.scraping.RightmoveScraperService;
import com.glasgow.propertyagent.service.scraping.ScrapeJobStateTracker;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class Batch3AiAndHomeReportTest {

    private final ObjectMapper om = new ObjectMapper();
    private final HomeReportAnalyzerService homeReportService = new HomeReportAnalyzerService(om, null, "gemma4:e4b");
    private final HeuristicMetadataExtractor heuristicExtractor = new HeuristicMetadataExtractor();
    private final PropertyEmbeddingService embeddingService =
        new PropertyEmbeddingService(null, null, om, "http://127.0.0.1:11434", "nomic-embed-text");
    private final StationCommuteService stationService =
        new StationCommuteService(new OsmOverpassTransitClient(om));

    @Test
    void b3_01_multipartUploadLimitsConfiguredInApplicationYml() throws Exception {
        String yml = Files.readString(Path.of("src/main/resources/application.yml"), StandardCharsets.UTF_8);
        assertTrue(yml.contains("max-file-size: 20MB"), "application.yml must allow 20MB Home Report uploads");
        assertTrue(yml.contains("max-request-size: 25MB"), "application.yml must configure 25MB multipart request cap");
    }

    @Test
    void b3_02_and_b3_03_pdfBoxMultiPageHomeReportExtractionAndRICSAccuracy() throws Exception {
        byte[] multiPagePdf = buildRealPdf(List.of(
            List.of(
                "Scottish Single Survey - Shepherd Chartered Surveyors",
                "Gross internal floor area extends to approximately 185 m2.",
                "Council Tax is a matter for the local authority. Council Tax Band: G",
                "Energy Efficiency Scale: A B C D E F G (92+ A, 81-91 B, 69-80 C)",
                "Current Energy Efficiency Rating: B"
            ),
            List.of(
                "Repair Category Descriptions",
                "Category 3 - Urgent repairs or replacement are needed now. Failure to deal with them may cause problems.",
                "Category 2 - Repairs or replacement requiring future attention, but estimates are still advised.",
                "Category 1 - No immediate action or repair is needed."
            ),
            List.of(
                "Roof coverings   Repair category: 1   Slate roof in serviceable condition.",
                "Section 4: Valuation and Market Comments",
                "Opinion of value: the present market value of the property is £1,250,000."
            )
        ));

        HomeReportAnalyzerService.HomeReportAnalysis analysis = homeReportService.analyzePdfBytes(multiPagePdf, 1_200_000);
        assertEquals(1_250_000, analysis.homeReportValuationGbp(), "Must parse >= £1,000,000 valuations accurately");
        assertEquals(185.0, analysis.floorAreaSqm());
        assertEquals("G", analysis.councilTaxBand(), "Must ignore lowercase 'a matter' and extract Band G");
        assertEquals("B", analysis.energyBand(), "Must ignore A-G scale legend and extract Band B");
        assertEquals(0, analysis.category3Count(), "RICS Page 2 boilerplate legend must NOT count as Cat 3 defect");
        assertEquals(0, analysis.category2Count(), "RICS Page 2 boilerplate legend must NOT count as Cat 2 defect");
        assertEquals(1, analysis.category1Count());
        assertTrue(analysis.repairWarnings().isEmpty(), "Clean Cat 1 survey must produce 0 repair warnings");

        // Verify Cat 3 warnings appear FIRST ahead of cap & no Pass 1 + Pass 2 double-counting
        String manyCat2AndOneCat3 = """
            Chimney stacks   Repair category: 2   Minor pointing required.
            Roof coverings   Repair category: 2   Moss growth present.
            Rainwater fittings   Repair category: 2   Slight rusting.
            Main walls   Repair category: 2   Hairline render crack.
            Windows, external doors and joinery   Repair category: 2   Weathered sills.
            External decorations   Repair category: 2   Faded paintwork.
            Conservatories / porches   Repair category: 2   Aged glazing seals.
            Outside areas and boundaries   Repair category: 2   Leaning boundary fence.
            Ceilings   Repair category: 2   Minor plaster crack.
            Internal walls   Repair category: 2   Shrinkage crack.
            Electricity   Repair category: 2   Older consumer unit.
            Heating and hot water   Repair category: 2   Annual service advised.
            Drainage   Repair category: 2   Slow gulley trap.
            Dampness, rot and infestation   Repair category: 3   Severe active wet rot in joists.
            Section 4: Market Value is £395,000.
            """;
        HomeReportAnalyzerService.HomeReportAnalysis cat3First = homeReportService.analyzeHomeReportText(manyCat2AndOneCat3, 395_000);
        assertEquals(1, cat3First.category3Count(), "Pass 1 + Pass 2 must not double count Cat 3");
        assertEquals(13, cat3First.category2Count(), "Pass 1 + Pass 2 must count each section once");
        assertFalse(cat3First.repairWarnings().isEmpty());
        assertTrue(cat3First.repairWarnings().get(0).startsWith("[Cat 3 Urgent]"),
            "[Cat 3 Urgent] warning must be prioritized at index 0 ahead of Cat 2 cap, got: " + cat3First.repairWarnings().get(0));

        // Verify encrypted PDF throws descriptive IllegalArgumentException
        byte[] encryptedPdf;
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 11);
                cs.newLineAtOffset(50, 700);
                cs.showText("Confidential Scottish Home Report £300,000");
                cs.endText();
            }
            StandardProtectionPolicy policy = new StandardProtectionPolicy("owner-pass", "user-pass", new AccessPermission());
            policy.setEncryptionKeyLength(128);
            doc.protect(policy);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            encryptedPdf = bos.toByteArray();
        }
        IllegalArgumentException encEx = assertThrows(IllegalArgumentException.class,
            () -> homeReportService.analyzePdfBytes(encryptedPdf, 300_000));
        assertTrue(encEx.getMessage().toLowerCase().contains("password") || encEx.getMessage().toLowerCase().contains("encrypted"));

        // Verify targeted LLM extract preserves Section 4 valuation at end of a 22,000-char document
        String hugeBody = "Single Survey room inspection details and standard homeowner notes. ".repeat(350)
            + "\nSection 4: Opinion of Market Value is £485,000 and Gross Internal Floor Area is 142 m2.";
        String targeted = HomeReportAnalyzerService.buildTargetedLlmExtract(hugeBody, 14_000);
        assertTrue(targeted.length() <= 14_000);
        assertTrue(targeted.contains("£485,000"), "Targeted extract must retain rear Section 4 Market Value");
    }

    @Test
    void b3_04_propertyEmbeddingChunksPreserveEpcParagraphsAndSplitOnSentenceBoundaries() {
        String longPara = "This expansive detached family residence offers bright dual-aspect reception space and an EPC rating C boiler setup. "
            + "Upstairs are four generous double bedrooms with fitted mirrored wardrobes and luxury porcelain tiling throughout the family bathroom. "
            + "The bespoke dining kitchen features quartz worktops, Bosch integrated appliances, and an adjoining boot utility room with external garden access. "
            + "Externally the home sits on a corner plot with monoblock off-street parking for multiple family vehicles and mature landscaped hedging. "
            + "Further highlights at the far rear include a landscaped south-facing walled garden and a spacious detached double garage with EV charger.";
        assertTrue(longPara.length() > 600);

        IndexedPropertyEntity entity = new IndexedPropertyEntity();
        entity.setListingId("RM-B3-CHUNK");
        entity.setTitle("4 Bed Detached — Bearsden");
        entity.setAddress("Bearsden, G61");
        entity.setPropertyType("Detached");
        entity.setPriceGbp(450_000);
        entity.setBedrooms(4);
        entity.setRawDescription(longPara);

        List<PropertyEmbeddingService.ChunkRecord> chunks = embeddingService.extractPropertyChunks(entity);
        List<PropertyEmbeddingService.ChunkRecord> descChunks = chunks.stream()
            .filter(c -> "DESCRIPTION".equals(c.chunkType()))
            .toList();
        assertTrue(descChunks.size() >= 2, "Long description paragraph must be split cleanly into >=2 sentence-boundary chunks");
        assertTrue(descChunks.stream().anyMatch(c -> c.chunkText().contains("double garage with EV charger")),
            "Rear sentences of >600-char paragraph must not be lost to truncation or EPC exclusion");
    }

    @Test
    void b3_05_heuristicMetadataExtractorWcNegationStudyEpcAndGarageFixes() {
        ExtractedPropertyMetadata mainBathOnly = heuristicExtractor.extract(
            "Spacious three bedroom villa with family bathroom with bath, wash hand basin and wc."
        );
        assertFalse(mainBathOnly.hasDownstairsWc(), "Main bathroom W.C. must NOT trigger downstairsWc");

        ExtractedPropertyMetadata cloakroomWc = heuristicExtractor.extract(
            "Entrance hallway with ground floor cloakroom w.c. and south-facing garden."
        );
        assertTrue(cloakroomWc.hasDownstairsWc(), "Ground floor cloakroom W.C. must set downstairsWc");

        ExtractedPropertyMetadata negated = heuristicExtractor.extract(
            "No downstairs wc, no en-suite, no garage or driveway, not south facing."
        );
        assertFalse(negated.hasDownstairsWc());
        assertFalse(negated.hasMasterEnsuite());
        assertEquals("None", negated.garageType());
        assertNull(negated.drivewayCarCapacity());
        assertNotEquals("South", negated.gardenOrientation());

        ExtractedPropertyMetadata postOfficeAndStudy = heuristicExtractor.extract(
            "Close to shops and post office. Dedicated study room off the main hallway."
        );
        assertTrue(postOfficeAndStudy.hasDedicatedStudyOrOffice(), "'post office' mention must not suppress genuine study");

        ExtractedPropertyMetadata epcAvailable = heuristicExtractor.extract("Bright flat with EPC available on request.");
        assertNull(epcAvailable.epcRating(), "'EPC available' must never capture 'A'");

        ExtractedPropertyMetadata epcAndParking = heuristicExtractor.extract(
            "Home with EPC Rating: B, triple driveway for 3 cars, and west-facing rear garden."
        );
        assertEquals("B", epcAndParking.epcRating());
        assertEquals(3, epcAndParking.drivewayCarCapacity());
        assertEquals("West", epcAndParking.gardenOrientation());
    }

    @Test
    void b3_06_b3_07_b3_08_ollamaClientAndAgentReliability() throws Exception {
        OllamaApiClient defaultClient = new OllamaApiClient(om, "http://127.0.0.1:11434");
        assertEquals(8192, defaultClient.getDefaultNumCtx());
        assertEquals(90, defaultClient.getTimeoutSeconds());

        AtomicInteger chatCallCount = new AtomicInteger(0);
        List<Map<String, Object>> capturedBodies = new ArrayList<>();
        OllamaApiClient retryingClient = new OllamaApiClient(om, "http://127.0.0.1:1") {
            @Override
            public List<String> fetchInstalledModels() {
                return List.of("nomic-embed-text:latest", "gemma4:e4b");
            }

            @Override
            public JsonNode postChatJson(Map<String, Object> body) {
                capturedBodies.add(new LinkedHashMap<>(body));
                return om.readTree("""
                    {"message":{"role":"assistant","content":"Commute summary complete.<think>unclosed draft"}}
                    """);
            }
        };

        OllamaAgentService agent = new OllamaAgentService(
            om, retryingClient, heuristicExtractor, new PropertyScoringEngine(om, embeddingService),
            "gemma4:e4b", "gemma4:e4b", 1280, 768, 3
        );

        assertNull(agent.findBestTextModel(List.of("nomic-embed-text:latest", "bge-m3")),
            "findBestTextModel must return null when only embedding models are installed");

        assertTrue(OllamaAgentService.isSkipNote("SKIP"));
        assertTrue(OllamaAgentService.isSkipNote("SKIP: EPC chart"));
        assertFalse(OllamaAgentService.isSkipNote("Skip-sized shed at end of rear lawn"));
        assertEquals("Clean output", OllamaAgentService.stripThinkTags("Clean output<think>unclosed"));

        assertEquals("{\"a\":1,\"b\":\"ok\"}", om.readTree(OllamaAgentService.repairTruncatedJson("{\"a\":1,\"b\":\"ok")).toString());
        assertEquals("{\"a\":1}", om.readTree(OllamaAgentService.repairTruncatedJson("{\"a\":1,\"b\":")).toString());
        assertEquals("{\"a\":1}", om.readTree(OllamaAgentService.repairTruncatedJson("{\"a\":1,\"b")).toString());
        assertEquals("{\"highlights\":[\"A\",\"B\"]}", om.readTree(OllamaAgentService.repairTruncatedJson("{\"highlights\":[\"A\",\"B\\")).toString());

        String cappedEvidence = OllamaAgentService.buildSynthesisEvidence("X".repeat(8000), List.of("Floorplan [1/2]: Y", "Photo [2/2]: Z"));
        assertTrue(cappedEvidence.length() <= 14_000);

        OllamaAgentService.CommuteResearchReport commute = agent.researchCommuteWithLlm("RM-1", "Glasgow Central", "Dossier text");
        assertTrue(commute.ollamaGenerated());
        assertEquals("Commute summary complete.", commute.llmCommuteBreakdown());
        assertEquals(1, capturedBodies.size(), "Commute synthesis must run in single fast think=false call");
        assertEquals(Boolean.FALSE, capturedBodies.get(0).get("think"));
        @SuppressWarnings("unchecked")
        Map<String, Object> opts = (Map<String, Object>) capturedBodies.get(0).get("options");
        assertEquals(8192, opts.get("num_ctx"));
        assertEquals(512, opts.get("num_predict"));
    }

    @Test
    void b3_09_visionImagePreprocessorMagicBytesCorruptGuardAndExif() throws Exception {
        Path tmpDir = Files.createTempDirectory("b3-vision-test");
        try {
            // PNG image saved under misleading .jpg filename
            Path misleadingJpg = tmpDir.resolve("misleading.jpg");
            BufferedImage img = new BufferedImage(60, 60, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            try {
                g.setColor(Color.WHITE);
                g.fillRect(0, 0, 60, 60);
                g.setColor(Color.BLUE);
                g.fillRect(10, 10, 40, 40);
            } finally {
                g.dispose();
            }
            ImageIO.write(img, "png", misleadingJpg.toFile());
            assertEquals(VisionImagePreprocessor.DetectedFormat.PNG, VisionImagePreprocessor.detectImageFormat(misleadingJpg));
            byte[] fpBytes = VisionImagePreprocessor.prepareFloorplanBytesForVision(misleadingJpg, 1280);
            assertNotNull(fpBytes);
            assertEquals((byte) 0x89, fpBytes[0]);
            assertEquals((byte) 'P', fpBytes[1]);

            // Corrupt garbage file & broken WebP file must return null (never pass garbage through)
            Path corrupt = tmpDir.resolve("corrupt.jpg");
            Files.write(corrupt, "not-an-image-at-all-random-garbage-bytes".repeat(20).getBytes(StandardCharsets.UTF_8));
            assertNull(VisionImagePreprocessor.prepareImageBytesForVision(corrupt, 768, 0.82f));

            Path badWebp = tmpDir.resolve("broken.webp");
            byte[] fakeWebp = new byte[512];
            System.arraycopy("RIFFxxxxWEBP".getBytes(StandardCharsets.US_ASCII), 0, fakeWebp, 0, 12);
            Files.write(badWebp, fakeWebp);
            assertNull(VisionImagePreprocessor.prepareImageBytesForVision(badWebp, 768, 0.82f));

            List<Path> informative = VisionImagePreprocessor.filterInformativePhotos(
                List.of(corrupt, badWebp, tmpDir.resolve("does-not-exist.jpg")), 5
            );
            assertTrue(informative.isEmpty(), "Unreadable/corrupt/missing photos must be skipped, not returned");
        } finally {
            try (var s = Files.walk(tmpDir)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        }
    }

    @Test
    void b3_11_commuteAdvisoryDoesNotCacheOfflineFallback() {
        AtomicInteger calls = new AtomicInteger(0);
        OllamaAgentService stubAgent = new OllamaAgentService(
            om, new OllamaApiClient(om, "http://127.0.0.1:1"), heuristicExtractor,
            new PropertyScoringEngine(om, embeddingService), "gemma4:e4b", "gemma4:e4b", 1280, 768, 3
        ) {
            @Override
            public CommuteResearchReport researchCommuteWithLlm(String listingId, String targetLocation, String groundedDossier) {
                int c = calls.incrementAndGet();
                boolean online = c >= 2;
                return new CommuteResearchReport(
                    listingId, targetLocation, online ? "gemma4:e4b" : "Offline", online,
                    "", online ? "Live LLM synthesis" : "Offline fallback", groundedDossier
                );
            }
        };

        CommuteAdvisoryService service = new CommuteAdvisoryService(stationService, stubAgent);
        IndexedPropertyEntity prop = new IndexedPropertyEntity();
        prop.setListingId("RM-CACHE-1");
        prop.setAddress("Clarkston, G76");
        prop.setLatitude(55.7875);
        prop.setLongitude(-4.2760);

        OllamaAgentService.CommuteResearchReport r1 = service.researchCommute(prop, "Glasgow Central", List.of("Train", "Bus"));
        assertFalse(r1.ollamaGenerated());
        assertEquals(1, calls.get());

        // Second call must NOT return cached offline fallback!
        OllamaAgentService.CommuteResearchReport r2 = service.researchCommute(prop, "glasgow central", List.of("Bus", "Train"));
        assertTrue(r2.ollamaGenerated());
        assertEquals(2, calls.get(), "Offline fallback must not be cached");

        // Third call with different case/mode order hits canonical cache key!
        OllamaAgentService.CommuteResearchReport r3 = service.researchCommute(prop, "Glasgow Central", List.of("Train", "Bus"));
        assertTrue(r3.ollamaGenerated());
        assertEquals(2, calls.get(), "Successful LLM report must be served from canonical cache");
    }

    @Test
    @SuppressWarnings("unchecked")
    void b3_12_and_b3_13_chatAssistantHardeningAndSseCleanup() throws Exception {
        ChatAssistantServiceTest.FakeOllama fake = new ChatAssistantServiceTest.FakeOllama(om);
        fake.script.add("""
            {"message":{"role":"assistant","content":"","tool_calls":[
              {"id":"call_str_1","function":{"name":"open_property_in_ui","arguments":"{\\"listing_id\\":\\"RM-555\\"}"}}]}}
            """);
        fake.script.add("""
            {"message":{"role":"assistant","content":"Opening RM-555 now."}}
            """);

        BuyerWorkflowService wf = new BuyerWorkflowService();
        ChatAssistantServiceTest.FakeScraperService rejectedScraper = new ChatAssistantServiceTest.FakeScraperService();
        rejectedScraper.accepted = false;

        ChatAssistantService chatSvc = new ChatAssistantService(
            fake, om, (JdbcTemplate) null, null, null, new WebSearchClient(false, 5000),
            rejectedScraper, wf, "gemma4:e4b"
        );

        // History starting with assistant must drop leading assistant & stringified tool args must work
        ChatAssistantService.ChatResponse resp = chatSvc.chat(new ChatAssistantService.ChatRequest(
            List.of(
                new ChatAssistantService.ChatMessage("assistant", "Stale greeting"),
                new ChatAssistantService.ChatMessage("user", "Open RM-555")
            ),
            Map.of(),
            List.of()
        ));
        assertEquals("Opening RM-555 now.", resp.reply());
        assertEquals(1, resp.actions().size());
        assertEquals("open_property", resp.actions().get(0).get("type"));
        // Verify first message after system was "user" (no leading assistant) & tool_call_id propagated on round 2
        List<Map<String, Object>> round2Msgs = (List<Map<String, Object>>) fake.requests.get(1).get("messages");
        assertEquals("user", round2Msgs.get(1).get("role"));
        assertEquals("call_str_1", round2Msgs.get(3).get("tool_call_id"));

        // Cooperative cancellation must prevent any Ollama calls
        int callsBefore = fake.requests.size();
        ChatAssistantService.ChatResponse cancelledResp = chatSvc.chat(
            new ChatAssistantService.ChatRequest(List.of(new ChatAssistantService.ChatMessage("user", "Hello")), Map.of(), List.of()),
            (t, p) -> {},
            () -> true
        );
        assertEquals("Request cancelled.", cancelledResp.reply());
        assertEquals(callsBefore, fake.requests.size());

        // Council tax validation & rejected fetch_started guard
        String invalidTax = chatSvc.executeTool("update_buyer_workflow",
            Map.of("listing_id", "RM-101", "council_tax_band", "Z"), new ArrayList<>());
        assertTrue(invalidTax.contains("Invalid council_tax_band"));

        List<Map<String, Object>> rejectedActions = new ArrayList<>();
        String rejectedFetchRes = chatSvc.executeTool("trigger_fetch", Map.of("center_location", "Bearsden"), rejectedActions);
        assertTrue(rejectedFetchRes.contains("\"accepted\":false"));
        assertTrue(rejectedActions.isEmpty(), "Rejected scrape must NOT emit fetch_started action");

        // PropertyAgentController SSE emitter removal when send & complete throw
        OllamaAgentService minimalOllama = new OllamaAgentService(
            om, new OllamaApiClient(om, "http://127.0.0.1:1"), heuristicExtractor,
            new PropertyScoringEngine(om, embeddingService), "gemma4:e4b", "gemma4:e4b", 1280, 768, 3
        );
        PropertyAgentController controller = new PropertyAgentController(
            null, stationService, minimalOllama, rejectedScraper, embeddingService,
            new PropertyMetadataCache(), om, null
        );
        Field emittersField = PropertyAgentController.class.getDeclaredField("sseEmitters");
        emittersField.setAccessible(true);
        Set<SseEmitter> emitters = (Set<SseEmitter>) emittersField.get(controller);
        emitters.add(new SseEmitter(60_000L) {
            @Override
            public void send(SseEventBuilder builder) throws IOException {
                throw new IOException("Broken pipe");
            }

            @Override
            public void complete() {
                throw new IllegalStateException("Already completed");
            }
        });
        assertEquals(1, emitters.size());
        controller.broadcastStatusSnapshot(rejectedScraper.getScrapeJobStatus());
        assertTrue(emitters.isEmpty(), "Dead SseEmitter must always be removed even when complete() throws");
    }

    @Test
    void b3_10_b3_14_b3_15_migrationAndBuyerWorkflowAggregateSummary() throws Exception {
        String v4 = Files.readString(
            Path.of("src/main/resources/db/migration/V4__batch3_pgvector_fts_and_indexes.sql"),
            StandardCharsets.UTF_8
        ).replaceAll("\\s+", " ");
        assertTrue(v4.contains("chunk_tsv tsvector GENERATED ALWAYS AS"));
        assertTrue(v4.contains("idx_prop_embed_chunk_tsv"));
        assertTrue(v4.contains("embedding_stale BOOLEAN NOT NULL DEFAULT FALSE"));
        assertTrue(v4.contains("idx_prop_lower_type_price_beds"));
        assertTrue(v4.contains("idx_user_state_shortlisted"));

        AtomicInteger aggregateCalls = new AtomicInteger(0);
        AtomicInteger legacyCountCalls = new AtomicInteger(0);
        UserPropertyStateRepository repoProxy = (UserPropertyStateRepository) Proxy.newProxyInstance(
            UserPropertyStateRepository.class.getClassLoader(),
            new Class<?>[]{UserPropertyStateRepository.class},
            (proxy, method, args) -> {
                switch (method.getName()) {
                    case "fetchWorkflowSummaryCounts" -> {
                        aggregateCalls.incrementAndGet();
                        return new UserPropertyStateRepository.WorkflowSummaryProjection() {
                            @Override public long getShortlistedCount() { return 4L; }
                            @Override public long getHiddenCount() { return 2L; }
                            @Override public long getHomeReportCount() { return 3L; }
                        };
                    }
                    case "countByShortlistedTrueAndHiddenFalse", "countByHiddenTrue", "countByHomeReportValuationGbpIsNotNull" -> {
                        legacyCountCalls.incrementAndGet();
                        return 0L;
                    }
                    default -> { return null; }
                }
            }
        );

        BuyerWorkflowService wfService = new BuyerWorkflowService(repoProxy, om);
        BuyerWorkflowService.WorkflowSummary summary = wfService.getSummary();
        assertEquals(4L, summary.shortlistedCount());
        assertEquals(2L, summary.hiddenCount());
        assertEquals(3L, summary.homeReportsCount());
        assertEquals(1, aggregateCalls.get());
        assertEquals(0, legacyCountCalls.get());
    }

    @Test
    void b3_16_reconcileLlmMetadataCurbsHallucinationsAndPreservesGroundedSignals() {
        String windsorDesc = "The accommodation on offer extends to a welcoming entrance hall with WC. "
            + "To the rear of the property is the bright and spacious lounge, featuring open outlooks and a large picture window. "
            + "To the front is the modern-fitted dining kitchen with base and wall-mounted units. "
            + "The hall allows for access to the private rear gardens. "
            + "On the second floor, three bedrooms, master with mirrored built-in storage. "
            + "Completing the second floor is the family bathroom with a three-piece suite and shower over the bath.";
        String windsorLog = "=== PER-IMAGE VISION LLM RESPONSES (gemma4:e2b, think=false) ===\n"
            + "Floorplan [1/48]: 1st Floor: Kitchen 4.63m x 2.71m, Living Room 4.65m x 3.70m, features a WC. "
            + "Office is 4.49m x 2.65m. Rear outward extension feasibility depends on external planning.\n"
            + "=== FINAL SYNTHESIZED LLM JSON (gemma4:e2b) ===\n"
            + "{\"hasDownstairsWc\":true,\"hasMasterEnsuite\":true,\"drivewayCarCapacity\":1}";

        ExtractedPropertyMetadata hallucinated = new ExtractedPropertyMetadata(
            true, true, 2, "Rear", true, "Direct (Watch kids from sofa)",
            "Front", true, false, true, "None", true, "Unknown", 1,
            "Good / Minor Cosmetic", "Unknown", "Gas Central Heating", List.of("Lounge", "WC")
        );
        ExtractedPropertyMetadata fixed = heuristicExtractor.reconcileLlmMetadata(
            hallucinated, windsorDesc, HeuristicMetadataExtractor.extractPreJsonVisionNotes(windsorLog)
        );
        assertTrue(fixed.hasDownstairsWc(), "Hall WC should stay true");
        assertTrue(fixed.hasDedicatedStudyOrOffice(), "Floorplan office should stay true");
        assertFalse(fixed.hasMasterEnsuite(), "Family bathroom must not trigger hasMasterEnsuite");
        assertFalse(fixed.directGardenAccessFromLiving(), "Hall garden access must not trigger directGardenAccessFromLiving");
        assertEquals("None", fixed.gardenSightlineFromSofa());
        assertFalse(fixed.kitchenExtensionPotentialToRear(), "Front kitchen must not trigger rear extension potential");
        assertEquals(0, fixed.drivewayCarCapacity(), "Unmentioned driveway must reset to 0");

        // Positive signals must stay true when explicitly grounded
        String positiveDesc = "Master bedroom with en-suite shower room. Rear lounge with French doors onto rear garden. "
            + "Rear kitchen with scope to extend into the generous plot. Monoblock driveway for 2 cars.";
        ExtractedPropertyMetadata grounded = new ExtractedPropertyMetadata(
            false, true, 2, "Rear", true, "Direct (Watch kids from sofa)",
            "Rear kitchen", true, false, false, "None", true, "South", 2,
            "Walk-in / Modern", "C", "Gas Central Heating", List.of("En-suite")
        );
        ExtractedPropertyMetadata kept = heuristicExtractor.reconcileLlmMetadata(grounded, positiveDesc, "");
        assertTrue(kept.hasMasterEnsuite());
        assertTrue(kept.directGardenAccessFromLiving());
        assertTrue(kept.kitchenExtensionPotentialToRear());
        assertEquals(2, kept.drivewayCarCapacity());

        // Negated en-suite phrasing in floorplan note must still force false
        ExtractedPropertyMetadata negated = heuristicExtractor.reconcileLlmMetadata(
            grounded,
            "Three bedroom semi detached villa.",
            "Floorplan [1/10]: No master en-suite is shown on the plan; en-suite not present."
        );
        assertFalse(negated.hasMasterEnsuite());
    }

    @Test
    @SuppressWarnings("unchecked")
    void b3_17_stratifiedEvidenceEpcSchemaAndHomeReportLlmHardening() {
        // 1. Stratified buildSynthesisEvidence preserves late exterior/garden/driveway notes over 50+ repetitive bedroom notes
        List<String> gallery = new ArrayList<>();
        for (int i = 1; i <= 50; i++) {
            gallery.add("Photo [" + i + "/52] (photo-" + i + ".jpg): Bedroom " + i + " with neutral walls, radiator, carpet and window. ".repeat(2));
        }
        gallery.add("Photo [51/52] (photo-51.jpg): Monoblock driveway for 2 cars and detached single garage.");
        gallery.add("Photo [52/52] (photo-52.jpg): Enclosed south-facing rear garden with flat lawn and timber fence.");
        String evidence = OllamaPromptTemplates.buildSynthesisEvidence("Three bedroom detached house.", gallery);
        assertTrue(evidence.length() <= 14_000);
        assertTrue(evidence.contains("Monoblock driveway for 2 cars"), "Late driveway photo must survive budget truncation");
        assertTrue(evidence.contains("Enclosed south-facing rear garden"), "Late garden photo must survive budget truncation");

        // 2. metadataJsonSchema constrains epcRating to enum A..G/Unknown and reconcileLlmMetadata cleans dirty EPC strings
        Map<String, Object> schemaProps = (Map<String, Object>) OllamaPromptTemplates.metadataJsonSchema().get("properties");
        Map<String, Object> epcSchema = (Map<String, Object>) schemaProps.get("epcRating");
        assertEquals(List.of("A", "B", "C", "D", "E", "F", "G", "Unknown"), epcSchema.get("enum"));

        ExtractedPropertyMetadata dirtyEpc = new ExtractedPropertyMetadata(
            false, false, 1, "Front", false, "None", "Rear", false, false, false, "None",
            false, "Unknown", 0, "Walk-in / Modern", "10-year NHBC warranty", "Gas Central Heating", List.of()
        );
        assertEquals("Unknown", heuristicExtractor.reconcileLlmMetadata(dirtyEpc, "Modern villa.", "").epcRating());
        ExtractedPropertyMetadata bandEpc = new ExtractedPropertyMetadata(
            false, false, 1, "Front", false, "None", "Rear", false, false, false, "None",
            false, "Unknown", 0, "Walk-in / Modern", "Band C", "Gas Central Heating", List.of()
        );
        assertEquals("C", heuristicExtractor.reconcileLlmMetadata(bandEpc, "EPC Band C.", "").epcRating());

        // 3. HomeReportAnalyzerService uses think=false, keep_alive=30m, strict JSON schema, and does not let LLM inflate clean deterministic Single Survey
        List<Map<String, Object>> hrBodies = new ArrayList<>();
        OllamaApiClient mockHrClient = new OllamaApiClient(om, "http://127.0.0.1:1") {
            @Override
            public List<String> fetchInstalledModels() {
                return List.of("gemma4:e2b");
            }

            @Override
            public JsonNode postChatJson(Map<String, Object> body) {
                hrBodies.add(new LinkedHashMap<>(body));
                return om.readTree("""
                    {"message":{"role":"assistant","content":"{\\"homeReportValuationGbp\\":360000,\\"floorAreaSqm\\":118.0,\\"councilTaxBand\\":\\"F\\",\\"energyBand\\":\\"C\\",\\"category2Count\\":0,\\"category3Count\\":1,\\"repairWarnings\\":[\\"[Cat 3 Urgent] Page 2 legend\\"],\\"summary\\":\\"Clean property summary.\\"}"}}
                    """);
            }
        };
        HomeReportAnalyzerService hrSvc = new HomeReportAnalyzerService(om, mockHrClient, "gemma4:e2b", "gemma4:e2b");
        String cleanSurvey = """
            SECTION 4 MARKET VALUE: £360,000
            Gross internal floor area: 118 m2. Council Tax Band F. Energy Efficiency Rating: Band C.
            Chimney stacks: Repair category: 1.
            Roof coverings: Repair category: 1.
            Main walls: Repair category: 1.
            """;
        HomeReportAnalyzerService.HomeReportAnalysis analysis = hrSvc.analyzeHomeReportText(cleanSurvey, 345_000);
        assertEquals(1, hrBodies.size());
        assertEquals(Boolean.FALSE, hrBodies.get(0).get("think"));
        assertEquals("30m", hrBodies.get(0).get("keep_alive"));
        assertTrue(hrBodies.get(0).get("format") instanceof Map, "Home Report request must pass strict JSON schema map");
        assertEquals(3, analysis.category1Count());
        assertEquals(0, analysis.category3Count(), "LLM hallucinated Cat 3 must not override clean deterministic Cat 1 survey");
    }

    private static byte[] buildRealPdf(List<List<String>> pages) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (List<String> lines : pages) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(font, 11);
                    cs.setLeading(14.5f);
                    cs.newLineAtOffset(50, 740);
                    for (String line : lines) {
                        cs.showText(line);
                        cs.newLine();
                    }
                    cs.endText();
                }
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            return bos.toByteArray();
        }
    }
}
