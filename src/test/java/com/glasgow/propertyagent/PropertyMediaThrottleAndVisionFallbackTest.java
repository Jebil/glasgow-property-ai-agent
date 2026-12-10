package com.glasgow.propertyagent;

import com.glasgow.propertyagent.repository.IndexedPropertyRepository;
import com.glasgow.propertyagent.service.ai.HeuristicMetadataExtractor;
import com.glasgow.propertyagent.service.ai.OllamaAgentService;
import com.glasgow.propertyagent.service.ai.OllamaApiClient;
import com.glasgow.propertyagent.service.ai.PropertyEmbeddingService;
import com.glasgow.propertyagent.service.app.PropertyScoringEngine;
import com.glasgow.propertyagent.service.scraping.PropertyMediaService;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.Query;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PropertyMediaThrottleAndVisionFallbackTest {

    private final ObjectMapper om = new ObjectMapper();

    @Test
    void resolveRefererMatchesRightmoveAndOnTheMarketSubdomainsOnly() {
        assertEquals("https://www.rightmove.co.uk/", PropertyMediaService.resolveRefererForHost("media.rightmove.co.uk"));
        assertEquals("https://www.rightmove.co.uk/", PropertyMediaService.resolveRefererForHost("RIGHTMOVE.CO.UK"));
        assertEquals("https://www.onthemarket.com/", PropertyMediaService.resolveRefererForHost("media.onthemarket.com"));
        assertNull(PropertyMediaService.resolveRefererForHost("cdn.example.com"));
        assertNull(PropertyMediaService.resolveRefererForHost("notrightmove.co.uk"));
        assertNull(PropertyMediaService.resolveRefererForHost(null));
    }

    @Test
    void throttleExponentialBackoffRetryAfterClampingAndSuccessReset() {
        assertEquals(-1L, PropertyMediaService.parseRetryAfterMs(null));
        assertEquals(-1L, PropertyMediaService.parseRetryAfterMs("0"));
        assertEquals(-1L, PropertyMediaService.parseRetryAfterMs("Wed, 21 Oct 2026 07:28:00 GMT"));
        assertEquals(1_000L, PropertyMediaService.parseRetryAfterMs("1"));
        assertEquals(12_000L, PropertyMediaService.parseRetryAfterMs("12"));
        assertEquals(60_000L, PropertyMediaService.parseRetryAfterMs("180"));

        PropertyMediaService service = new PropertyMediaService();
        service.setBaseThrottleBackoffMsForTesting(10L);
        service.resetThrottleStateForTesting();

        long first = service.recordHostThrottle("media.rightmove.co.uk", null);
        long second = service.recordHostThrottle("media.rightmove.co.uk", null);
        long third = service.recordHostThrottle("media.rightmove.co.uk", null);
        assertEquals(10L, first);
        assertEquals(20L, second);
        assertEquals(40L, third);
        assertTrue(service.getRemainingCooldownMs("media.rightmove.co.uk") > 0L);
        assertEquals(0L, service.getRemainingCooldownMs("media.onthemarket.com"));

        long honoredHeader = service.recordHostThrottle("media.rightmove.co.uk", "2");
        assertEquals(2_000L, honoredHeader);

        service.recordHostSuccess("media.rightmove.co.uk");
        assertEquals(0L, service.getRemainingCooldownMs("media.rightmove.co.uk"));
        assertEquals(10L, service.recordHostThrottle("media.rightmove.co.uk", null));
    }

    @Test
    void zeroDownloadedImagesUsesTextLlmBadgeAndProgressWithoutZeroOfZeroVisionClaim() {
        OllamaApiClient stubClient = new OllamaApiClient(om, "http://127.0.0.1:1") {
            @Override
            public List<String> fetchInstalledModels() {
                return List.of("gemma4:e2b");
            }

            @Override
            public String postChatRaw(Map<String, Object> requestBody) {
                return """
                    {"message":{"role":"assistant","content":"{\\"hasDownstairsWc\\":true,\\"hasMasterEnsuite\\":true,\\"totalBathrooms\\":2,\\"livingRoomLocation\\":\\"Rear\\",\\"directGardenAccessFromLiving\\":true,\\"gardenSightlineFromSofa\\":\\"Direct (Watch kids from sofa)\\",\\"kitchenLayout\\":\\"Open-plan dining kitchen\\",\\"kitchenExtensionPotentialToRear\\":false,\\"hasUtilityRoom\\":true,\\"hasDedicatedStudyOrOffice\\":false,\\"garageType\\":\\"Integral\\",\\"gardenEnclosedForKids\\":true,\\"gardenOrientation\\":\\"South\\",\\"drivewayCarCapacity\\":2,\\"interiorCondition\\":\\"Walk-in / Modern\\",\\"epcRating\\":\\"C\\",\\"heatingType\\":\\"Gas central heating\\",\\"extractedHighlights\\":[\\"Downstairs WC\\",\\"Enclosed south garden\\"]}"}}
                    """;
            }
        };

        PropertyEmbeddingService embedStub = new PropertyEmbeddingService(
            null, null, om, "http://127.0.0.1:11434", "nomic-embed-text"
        );
        OllamaAgentService agent = new OllamaAgentService(
            om, stubClient, new HeuristicMetadataExtractor(), new PropertyScoringEngine(om, embedStub),
            "gemma4:e2b", "gemma4:e2b", 1280, 768, 3
        );

        PropertyMediaService.DownloadedMediaBundle emptyBundle = new PropertyMediaService.DownloadedMediaBundle(
            "RM-TEST-0IMG", List.of(), List.of(), List.of(), List.of(), 0
        );
        List<String> progressMessages = new ArrayList<>();
        OllamaAgentService.LlmExtractionResult result = agent.extractMetadataWithTranscript(
            "RM-TEST-0IMG",
            "Detached 4 bed family home with downstairs wc, utility room and south facing enclosed garden.",
            emptyBundle,
            (cur, total, msg) -> progressMessages.add(msg)
        );

        assertEquals("TEXT_LLM", result.metadataSource());
        assertTrue(result.metadata().extractedHighlights().stream()
            .anyMatch(h -> h.contains("0 images available") && h.contains("Text LLM")),
            "Highlights should report Text LLM (0 images available): " + result.metadata().extractedHighlights());
        assertFalse(result.metadata().extractedHighlights().stream()
            .anyMatch(h -> h.contains("Verified by Ollama Vision (0/0")),
            "Must never stamp misleading 'Verified by Ollama Vision (0/0' badge");
        assertTrue(progressMessages.stream().anyMatch(m -> m.contains("0 images available")),
            "Progress listener should report '0 images available': " + progressMessages);
        assertFalse(progressMessages.stream().anyMatch(m -> m.contains("from 0 inspected images")),
            "Progress listener must not claim 'from 0 inspected images': " + progressMessages);
    }

    @Test
    void failedReanalysisQueryIncludesTextLlmAndZeroImageListings() throws Exception {
        Method m = IndexedPropertyRepository.class.getMethod("findFailedReanalysisListingIds");
        Query q = m.getAnnotation(Query.class);
        assertNotNull(q);
        String jpql = q.value();
        assertTrue(jpql.contains("TEXT_LLM"), "Query should include TEXT_LLM: " + jpql);
        assertTrue(jpql.contains("downloadedImageCount = 0"), "Query should include downloadedImageCount = 0: " + jpql);
    }
}
