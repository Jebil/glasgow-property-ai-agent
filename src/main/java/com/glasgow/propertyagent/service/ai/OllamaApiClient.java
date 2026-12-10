package com.glasgow.propertyagent.service.ai;

import com.appplatform.ai.LlamaCppClient;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Shared OpenAI-compatible AI client facade delegating chat, streaming SSE, vision,
 * and embeddings to {@code platform-ai-starter}'s {@link LlamaCppClient}.
 */
@Component
public class OllamaApiClient {

    @FunctionalInterface
    public interface StreamTokenConsumer {
        void onChunk(String contentDelta, String thinkingDelta);
    }

    private final ObjectMapper objectMapper;
    private final int timeoutSeconds;
    private final int defaultNumCtx;
    private final int embeddingNumGpu;
    private final int modelNumGpu;
    private volatile String rawChatProvider = "llamacpp";
    private volatile String rawEmbeddingProvider = "llamacpp";
    private volatile LlamaCppClient llamaCppClient;
    private volatile boolean ownsLlamaCppClient;

    public OllamaApiClient(ObjectMapper objectMapper, String baseUrl) {
        this(objectMapper, null, baseUrl, 90, 8192, 0, 99);
    }

    public OllamaApiClient(ObjectMapper objectMapper, String baseUrl, int timeoutSeconds, int defaultNumCtx) {
        this(objectMapper, null, baseUrl, timeoutSeconds, defaultNumCtx, 0, 99);
    }

    public OllamaApiClient(
            ObjectMapper objectMapper,
            String baseUrl,
            int timeoutSeconds,
            int defaultNumCtx,
            int embeddingNumGpu) {
        this(objectMapper, null, baseUrl, timeoutSeconds, defaultNumCtx, embeddingNumGpu, 99);
    }

    public OllamaApiClient(
            ObjectMapper objectMapper,
            String baseUrl,
            int timeoutSeconds,
            int defaultNumCtx,
            int embeddingNumGpu,
            int modelNumGpu) {
        this(objectMapper, null, baseUrl, timeoutSeconds, defaultNumCtx, embeddingNumGpu, modelNumGpu);
    }

    @Autowired
    public OllamaApiClient(
            ObjectMapper objectMapper,
            @Autowired(required = false) LlamaCppClient llamaCppClient,
            @Value("${LLAMACPP_CHAT_URL:${property-agent.ai.llamacpp.chat-base-url:http://127.0.0.1:8081}}") String baseUrl,
            @Value("${property-agent.ollama.timeout-seconds:90}") int timeoutSeconds,
            @Value("${property-agent.ollama.chat-num-ctx:8192}") int defaultNumCtx,
            @Value("${property-agent.ollama.embedding-num-gpu:0}") int embeddingNumGpu,
            @Value("${property-agent.ollama.model-num-gpu:99}") int modelNumGpu) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.timeoutSeconds = Math.max(30, timeoutSeconds);
        this.defaultNumCtx = Math.max(2048, defaultNumCtx);
        this.embeddingNumGpu = Math.max(-1, embeddingNumGpu);
        this.modelNumGpu = Math.max(-1, modelNumGpu);
        String resolvedUrl = (baseUrl == null || baseUrl.isBlank())
            ? "http://127.0.0.1:8081"
            : baseUrl.trim().replaceAll("/+$", "");
        if (llamaCppClient != null) {
            this.llamaCppClient = llamaCppClient;
            this.ownsLlamaCppClient = false;
        } else {
            this.llamaCppClient = new LlamaCppClient(this.objectMapper, resolvedUrl, resolvedUrl);
            this.ownsLlamaCppClient = true;
        }
    }

    @Autowired(required = false)
    public void configureAiProviders(
            @Value("${property-agent.ai.chat-provider:llamacpp}") String chatProvider,
            @Value("${property-agent.ai.embedding-provider:llamacpp}") String embeddingProvider,
            @Autowired(required = false) LlamaCppClient llamaCppClient) {
        this.rawChatProvider = chatProvider != null ? chatProvider.trim().toLowerCase(Locale.ROOT) : "llamacpp";
        this.rawEmbeddingProvider = embeddingProvider != null ? embeddingProvider.trim().toLowerCase(Locale.ROOT) : "llamacpp";
        if (llamaCppClient != null && this.llamaCppClient != llamaCppClient) {
            if (this.ownsLlamaCppClient && this.llamaCppClient != null) {
                this.llamaCppClient.shutdown();
            }
            this.llamaCppClient = llamaCppClient;
            this.ownsLlamaCppClient = false;
        }
        invalidateModelCache();
    }

    private static String resolveProviderLabel(String rawProvider) {
        if (rawProvider == null || rawProvider.isBlank()) {
            return "llama.cpp";
        }
        return switch (rawProvider.trim().toLowerCase(Locale.ROOT)) {
            case "gemini" -> "Gemini (OpenAI API)";
            case "bedrock" -> "Bedrock (OpenAI API)";
            case "openai" -> "OpenAI API";
            default -> "llama.cpp";
        };
    }

    public boolean isLlamaCppChatActive() {
        return true;
    }

    public boolean isSkipModelDiscoveryForChat() {
        return llamaCppClient.isSkipModelDiscovery();
    }

    public boolean isSkipModelDiscoveryForEmbeddings() {
        return llamaCppClient.isSkipModelDiscovery();
    }

    public String getActiveChatProviderLabel() {
        return resolveProviderLabel(rawChatProvider);
    }

    public String getBaseUrl() {
        return llamaCppClient.getChatBaseUrl();
    }

    public int getDefaultNumCtx() {
        return defaultNumCtx;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public int getEmbeddingNumGpu() {
        return embeddingNumGpu;
    }

    public int getModelNumGpu() {
        return modelNumGpu;
    }

    public Map<String, Object> buildChatOptions(Double temperature, int numPredict, int numCtx) {
        Map<String, Object> opts = new LinkedHashMap<>();
        if (temperature != null) {
            opts.put("temperature", temperature);
        }
        opts.put("num_predict", numPredict);
        opts.put("num_ctx", numCtx);
        if (modelNumGpu >= 0) {
            opts.put("num_gpu", modelNumGpu);
        }
        return opts;
    }

    @PreDestroy
    public void shutdown() {
        if (ownsLlamaCppClient && llamaCppClient != null) {
            llamaCppClient.shutdown();
        }
    }

    public void invalidateModelCache() {
        if (llamaCppClient != null) {
            llamaCppClient.invalidateModelCache();
        }
    }

    public List<String> fetchInstalledModels() {
        List<String> chatModels = llamaCppClient.fetchChatModelsOrNull();
        if (chatModels == null) {
            return null;
        }
        List<String> embedModels = llamaCppClient.fetchEmbeddingModelsOrNull();
        if (embedModels != null && !embedModels.isEmpty()) {
            Set<String> merged = new LinkedHashSet<>(chatModels);
            merged.addAll(embedModels);
            return List.copyOf(merged);
        }
        return chatModels;
    }

    public List<String> fetchRunningModels() {
        return llamaCppClient.fetchChatModels();
    }

    public boolean isModelInstalled(String modelPrefix) {
        if (modelPrefix == null || modelPrefix.isBlank()) {
            return false;
        }
        if (llamaCppClient.isSkipModelDiscovery()) {
            return true;
        }
        List<String> models = fetchInstalledModels();
        if (matchesModelPrefix(models, modelPrefix)) {
            return true;
        }
        return matchesModelPrefix(llamaCppClient.fetchEmbeddingModels(), modelPrefix);
    }

    private static boolean matchesModelPrefix(List<String> models, String modelPrefix) {
        if (models == null || models.isEmpty() || modelPrefix == null || modelPrefix.isBlank()) {
            return false;
        }
        String lower = LlamaCppClient.normalizeModelId(modelPrefix).toLowerCase(Locale.ROOT);
        if (lower.isEmpty()) {
            return false;
        }
        if (lower.contains(":")) {
            return models.stream().anyMatch(m -> {
                String ml = LlamaCppClient.normalizeModelId(m).toLowerCase(Locale.ROOT);
                return ml.equals(lower) || ml.startsWith(lower + "-");
            });
        }
        return models.stream().anyMatch(m -> {
            String ml = LlamaCppClient.normalizeModelId(m).toLowerCase(Locale.ROOT);
            return ml.equals(lower) || ml.startsWith(lower + ":");
        });
    }

    public String postChatRaw(Map<String, Object> requestBody) {
        return llamaCppClient.postOllamaCompatChatRaw(requestBody);
    }

    public boolean isStreamingSupported() {
        return getClass() == OllamaApiClient.class || getClass().getName().contains("$$SpringCGLIB");
    }

    public JsonNode postChatJson(Map<String, Object> requestBody) {
        return llamaCppClient.postOllamaCompatChatJson(requestBody);
    }

    public JsonNode postChatStream(
            Map<String, Object> requestBody,
            StreamTokenConsumer consumer,
            BooleanSupplier cancelledCheck) {
        return llamaCppClient.postOllamaCompatChatStream(
            requestBody,
            consumer != null ? consumer::onChunk : null,
            cancelledCheck
        );
    }

    public List<float[]> embedBatch(String embeddingModel, List<String> sanitizedInputs) {
        return llamaCppClient.embedBatch(embeddingModel, sanitizedInputs);
    }

    public void warmupModel(String model) {
        warmupModel(model, false);
    }

    public void warmupModel(String model, boolean warmVisionProjector) {
        llamaCppClient.warmupChat(model);
    }

    public void unloadModel(String model) {
        // Dedicated llama-server instances keep their pinned model resident; no-op.
    }

    public void tryAutoStartLocalOllama() {
        // Native Ollama daemon fallback removed; dedicated llama-server instances are used exclusively.
    }
}
