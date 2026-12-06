package com.glasgow.propertyagent.service.ai;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * REF-02 / SIMP-03: Shared, Virtual-Thread-friendly Ollama HTTP & Process Client.
 * Replaces duplicated RestClient + SimpleClientHttpRequestFactory instances across
 * OllamaAgentService and PropertyEmbeddingService, using a lazy JdkClientHttpRequestFactory
 * so unit tests in restricted sandboxes never open NIO selector pipes on construction.
 */
@Component
public class OllamaApiClient {

    private static final Logger log = LoggerFactory.getLogger(OllamaApiClient.class);
    private static final long MODEL_CACHE_TTL_MS = 5_000L;
    private static final long MODEL_OFFLINE_CACHE_TTL_MS = 4_000L;

    private record CachedModels(List<String> models, long fetchedAtMs) {}

    private final ObjectMapper objectMapper;
    private final String ollamaBaseUrl;
    private final int timeoutSeconds;
    private final int defaultNumCtx;
    private final int embeddingNumGpu;
    private final int modelNumGpu;
    private final AtomicLong lastOllamaAutoStartEpochMs = new AtomicLong(0);
    private final AtomicReference<CachedModels> installedModelsCache = new AtomicReference<>();
    private final Set<String> noThinkModels = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService streamTimeoutScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ollama-stream-watchdog");
        t.setDaemon(true);
        return t;
    });

    private volatile HttpClient httpClient;
    private volatile ExecutorService httpExecutor;
    private volatile RestClient restClient;
    private volatile RestClient metadataRestClient;
    private volatile String chatProvider = "ollama";
    private volatile String embeddingProvider = "ollama";
    private volatile String rawChatProvider = "ollama";
    private volatile String rawEmbeddingProvider = "ollama";
    private volatile LlamaCppApiClient llamaCppClient;

    public OllamaApiClient(ObjectMapper objectMapper, String ollamaBaseUrl) {
        this(objectMapper, ollamaBaseUrl, 90, 8192, 0, 99);
    }

    public OllamaApiClient(ObjectMapper objectMapper, String ollamaBaseUrl, int timeoutSeconds, int defaultNumCtx) {
        this(objectMapper, ollamaBaseUrl, timeoutSeconds, defaultNumCtx, 0, 99);
    }

    public OllamaApiClient(
            ObjectMapper objectMapper,
            String ollamaBaseUrl,
            int timeoutSeconds,
            int defaultNumCtx,
            int embeddingNumGpu) {
        this(objectMapper, ollamaBaseUrl, timeoutSeconds, defaultNumCtx, embeddingNumGpu, 99);
    }

    @Autowired
    public OllamaApiClient(
            ObjectMapper objectMapper,
            @Value("${property-agent.ollama.base-url:http://127.0.0.1:11434}") String ollamaBaseUrl,
            @Value("${property-agent.ollama.timeout-seconds:90}") int timeoutSeconds,
            @Value("${property-agent.ollama.chat-num-ctx:8192}") int defaultNumCtx,
            @Value("${property-agent.ollama.embedding-num-gpu:0}") int embeddingNumGpu,
            @Value("${property-agent.ollama.model-num-gpu:99}") int modelNumGpu) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.ollamaBaseUrl = (ollamaBaseUrl == null || ollamaBaseUrl.isBlank())
            ? "http://127.0.0.1:11434"
            : ollamaBaseUrl.trim().replaceAll("/+$", "");
        this.timeoutSeconds = Math.max(30, timeoutSeconds);
        this.defaultNumCtx = Math.max(2048, defaultNumCtx);
        this.embeddingNumGpu = Math.max(-1, embeddingNumGpu);
        this.modelNumGpu = Math.max(-1, modelNumGpu);
    }

    @Autowired(required = false)
    public void configureAiProviders(
            @Value("${property-agent.ai.chat-provider:ollama}") String chatProvider,
            @Value("${property-agent.ai.embedding-provider:ollama}") String embeddingProvider,
            LlamaCppApiClient llamaCppClient) {
        this.rawChatProvider = chatProvider != null ? chatProvider.trim().toLowerCase(Locale.ROOT) : "ollama";
        this.rawEmbeddingProvider = embeddingProvider != null ? embeddingProvider.trim().toLowerCase(Locale.ROOT) : "ollama";
        this.chatProvider = normalizeProvider(chatProvider);
        this.embeddingProvider = normalizeProvider(embeddingProvider);
        this.llamaCppClient = llamaCppClient;
        invalidateModelCache();
    }

    private static String normalizeProvider(String provider) {
        if (provider == null || provider.isBlank()) {
            return "ollama";
        }
        String p = provider.trim().toLowerCase(Locale.ROOT);
        if ("llama.cpp".equals(p) || "llama-server".equals(p) || "openai".equals(p)
                || "gemini".equals(p) || "bedrock".equals(p)) {
            return "llamacpp";
        }
        return p;
    }

    private static String resolveProviderLabel(String rawProvider) {
        if (rawProvider == null || rawProvider.isBlank()) {
            return "Ollama";
        }
        return switch (rawProvider.trim().toLowerCase(Locale.ROOT)) {
            case "gemini" -> "Gemini (OpenAI API)";
            case "bedrock" -> "Bedrock (OpenAI API)";
            case "openai" -> "OpenAI API";
            case "llamacpp", "llama.cpp", "llama-server" -> "llama.cpp";
            default -> "Ollama";
        };
    }

    private boolean useLlamaCppForChat() {
        return "llamacpp".equals(chatProvider) && llamaCppClient != null;
    }

    private boolean useLlamaCppForEmbeddings() {
        return "llamacpp".equals(embeddingProvider) && llamaCppClient != null;
    }

    public boolean isLlamaCppChatActive() {
        return useLlamaCppForChat();
    }

    public boolean isSkipModelDiscoveryForChat() {
        return useLlamaCppForChat() && llamaCppClient.isSkipModelDiscovery();
    }

    public boolean isSkipModelDiscoveryForEmbeddings() {
        return useLlamaCppForEmbeddings() && llamaCppClient.isSkipModelDiscovery();
    }

    public String getActiveChatProviderLabel() {
        return useLlamaCppForChat() ? resolveProviderLabel(rawChatProvider) : "Ollama";
    }

    public String getBaseUrl() {
        return useLlamaCppForChat() ? llamaCppClient.getChatBaseUrl() : ollamaBaseUrl;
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

    private void ensureClientsInitialized() {
        if (this.restClient == null || this.metadataRestClient == null) {
            synchronized (this) {
                if (this.httpExecutor == null) {
                    this.httpExecutor = Executors.newVirtualThreadPerTaskExecutor();
                }
                if (this.httpClient == null) {
                    this.httpClient = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(5))
                        .executor(this.httpExecutor)
                        .build();
                }
                if (this.restClient == null) {
                    JdkClientHttpRequestFactory reqFactory = new JdkClientHttpRequestFactory(this.httpClient);
                    reqFactory.setReadTimeout(Duration.ofSeconds(timeoutSeconds));
                    this.restClient = RestClient.builder()
                        .baseUrl(ollamaBaseUrl)
                        .requestFactory(reqFactory)
                        .build();
                }
                if (this.metadataRestClient == null) {
                    JdkClientHttpRequestFactory shortFactory = new JdkClientHttpRequestFactory(this.httpClient);
                    shortFactory.setReadTimeout(Duration.ofSeconds(5));
                    this.metadataRestClient = RestClient.builder()
                        .baseUrl(ollamaBaseUrl)
                        .requestFactory(shortFactory)
                        .build();
                }
            }
        }
    }

    private RestClient getRestClient() {
        ensureClientsInitialized();
        return this.restClient;
    }

    private RestClient getMetadataRestClient() {
        ensureClientsInitialized();
        return this.metadataRestClient;
    }

    @PreDestroy
    public void shutdown() {
        streamTimeoutScheduler.shutdownNow();
        if (httpClient != null) {
            try {
                httpClient.close();
            } catch (Exception e) {
                log.debug("Ollama HTTP client close notice: {}", e.getMessage());
            }
        }
        if (httpExecutor != null) {
            httpExecutor.shutdownNow();
        }
    }

    public void invalidateModelCache() {
        installedModelsCache.set(null);
        LlamaCppApiClient lc = this.llamaCppClient;
        if (lc != null) {
            lc.invalidateModelCache();
        }
    }

    public List<String> fetchInstalledModels() {
        List<String> chatModels = useLlamaCppForChat()
            ? llamaCppClient.fetchChatModels()
            : fetchNativeOllamaInstalledModels();
        if (chatModels == null) {
            return null;
        }
        if (useLlamaCppForEmbeddings()) {
            List<String> embedModels = llamaCppClient.fetchEmbeddingModels();
            if (embedModels != null && !embedModels.isEmpty()) {
                java.util.LinkedHashSet<String> merged = new java.util.LinkedHashSet<>(chatModels);
                merged.addAll(embedModels);
                return List.copyOf(merged);
            }
        }
        return chatModels;
    }

    private List<String> fetchNativeOllamaInstalledModels() {
        long now = System.currentTimeMillis();
        CachedModels cached = installedModelsCache.get();
        if (cached != null) {
            long ttl = cached.models() != null ? MODEL_CACHE_TTL_MS : MODEL_OFFLINE_CACHE_TTL_MS;
            if ((now - cached.fetchedAtMs()) < ttl) {
                return cached.models();
            }
        }
        try {
            String raw = getMetadataRestClient().get()
                .uri("/api/tags")
                .retrieve()
                .body(String.class);
            if (raw == null || raw.isBlank()) {
                installedModelsCache.set(new CachedModels(null, System.currentTimeMillis()));
                return null;
            }
            JsonNode root = objectMapper.readTree(raw);
            List<String> names = new ArrayList<>();
            JsonNode arr = root.path("models");
            if (arr.isArray()) {
                for (JsonNode m : arr) {
                    String name = m.path("name").asString("");
                    if (!name.isBlank()) names.add(name);
                }
            }
            List<String> immutable = List.copyOf(names);
            installedModelsCache.set(new CachedModels(immutable, System.currentTimeMillis()));
            return immutable;
        } catch (Exception e) {
            installedModelsCache.set(new CachedModels(null, System.currentTimeMillis()));
            return null;
        }
    }

    public List<String> fetchRunningModels() {
        if (useLlamaCppForChat()) {
            List<String> chatModels = llamaCppClient.fetchChatModels();
            return chatModels != null ? chatModels : List.of();
        }
        try {
            String raw = getMetadataRestClient().get()
                .uri("/api/ps")
                .retrieve()
                .body(String.class);
            if (raw == null || raw.isBlank()) return List.of();
            JsonNode root = objectMapper.readTree(raw);
            List<String> names = new ArrayList<>();
            JsonNode arr = root.path("models");
            if (arr.isArray()) {
                for (JsonNode m : arr) {
                    String name = m.path("name").asString("");
                    if (!name.isBlank()) names.add(name);
                }
            }
            return names;
        } catch (Exception e) {
            return List.of();
        }
    }

    public boolean isModelInstalled(String modelPrefix) {
        if (modelPrefix == null || modelPrefix.isBlank()) return false;
        if ((useLlamaCppForChat() || useLlamaCppForEmbeddings()) && llamaCppClient.isSkipModelDiscovery()) {
            return true;
        }
        List<String> models = fetchInstalledModels();
        if (matchesModelPrefix(models, modelPrefix)) {
            return true;
        }
        if (useLlamaCppForEmbeddings()) {
            return matchesModelPrefix(llamaCppClient.fetchEmbeddingModels(), modelPrefix);
        }
        return false;
    }

    private static boolean matchesModelPrefix(List<String> models, String modelPrefix) {
        if (models == null || models.isEmpty() || modelPrefix == null || modelPrefix.isBlank()) {
            return false;
        }
        String lower = LlamaCppApiClient.normalizeModelId(modelPrefix).toLowerCase(Locale.ROOT);
        if (lower.isEmpty()) {
            return false;
        }
        if (lower.contains(":")) {
            return models.stream().anyMatch(m -> {
                String ml = LlamaCppApiClient.normalizeModelId(m).toLowerCase(Locale.ROOT);
                return ml.equals(lower) || ml.startsWith(lower + "-");
            });
        }
        return models.stream().anyMatch(m -> {
            String ml = LlamaCppApiClient.normalizeModelId(m).toLowerCase(Locale.ROOT);
            return ml.equals(lower) || ml.startsWith(lower + ":");
        });
    }

    private Map<String, Object> sanitizeThinkOption(Map<String, Object> requestBody) {
        if (requestBody == null || !requestBody.containsKey("think")) {
            return requestBody;
        }
        String model = String.valueOf(requestBody.getOrDefault("model", "")).trim();
        if (!model.isEmpty() && noThinkModels.contains(model)) {
            Map<String, Object> copy = new LinkedHashMap<>(requestBody);
            copy.remove("think");
            return copy;
        }
        return requestBody;
    }

    private static boolean isThinkUnsupportedError(int statusCode, String text) {
        if (statusCode != 400 || text == null) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        // Must mention "think" explicitly: "does not support tools/images" are unrelated capability errors.
        return lower.contains("think");
    }

    public String postChatRaw(Map<String, Object> requestBody) {
        Map<String, Object> effectiveBody = sanitizeThinkOption(requestBody);
        if (useLlamaCppForChat()) {
            return llamaCppClient.postChatRaw(effectiveBody);
        }
        try {
            return withTransientRetry(() -> getRestClient().post()
                .uri("/api/chat")
                .contentType(MediaType.APPLICATION_JSON)
                .body(effectiveBody)
                .retrieve()
                .body(String.class));
        } catch (HttpStatusCodeException ex) {
            String errText = ex.getResponseBodyAsString() + " " + ex.getMessage();
            if (effectiveBody != null && effectiveBody.containsKey("think")
                    && isThinkUnsupportedError(ex.getStatusCode().value(), errText)) {
                String model = String.valueOf(effectiveBody.getOrDefault("model", "")).trim();
                if (!model.isEmpty()) noThinkModels.add(model);
                Map<String, Object> retryBody = new LinkedHashMap<>(effectiveBody);
                retryBody.remove("think");
                return withTransientRetry(() -> getRestClient().post()
                    .uri("/api/chat")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(retryBody)
                    .retrieve()
                    .body(String.class));
            }
            throw ex;
        }
    }

    @FunctionalInterface
    public interface StreamTokenConsumer {
        void onChunk(String contentDelta, String thinkingDelta);
    }

    public boolean isStreamingSupported() {
        return getClass() == OllamaApiClient.class || getClass().getName().contains("$$SpringCGLIB");
    }

    public JsonNode postChatJson(Map<String, Object> requestBody) {
        if (useLlamaCppForChat()) {
            return llamaCppClient.postChatJson(sanitizeThinkOption(requestBody));
        }
        String raw = postChatRaw(requestBody);
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("Ollama /api/chat returned an empty response body.");
        }
        return objectMapper.readTree(raw);
    }

    /**
     * P3-05: Executes Ollama {@code /api/chat} with {@code "stream": true} over persistent JDK HttpClient,
     * emitting incremental NDJSON deltas to {@code consumer} and returning an aggregated Ollama-shaped payload.
     */
    public JsonNode postChatStream(
            Map<String, Object> requestBody,
            StreamTokenConsumer consumer,
            BooleanSupplier cancelledCheck) {
        if (useLlamaCppForChat()) {
            return llamaCppClient.postChatStream(sanitizeThinkOption(requestBody), consumer, cancelledCheck);
        }
        ensureClientsInitialized();
        Map<String, Object> streamingBody = new LinkedHashMap<>(sanitizeThinkOption(requestBody != null ? requestBody : Map.of()));
        streamingBody.put("stream", true);
        try {
            for (int attempt = 0; attempt < 2; attempt++) {
                String jsonBody = objectMapper.writeValueAsString(streamingBody);
                HttpRequest req = HttpRequest.newBuilder(URI.create(ollamaBaseUrl + "/api/chat"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                    .build();
                CompletableFuture<HttpResponse<InputStream>> future = httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream());
                HttpResponse<InputStream> resp;
                try {
                    resp = future.get(timeoutSeconds, TimeUnit.SECONDS);
                } catch (Exception connectOrWaitEx) {
                    future.cancel(true);
                    throw connectOrWaitEx;
                }
                try (InputStream bodyStream = resp.body()) {
                    if (resp.statusCode() >= 400) {
                        byte[] errBytes = bodyStream != null ? bodyStream.readNBytes(2048) : new byte[0];
                        String errText = new String(errBytes, StandardCharsets.UTF_8).trim();
                        if (attempt == 0 && streamingBody.containsKey("think")
                                && isThinkUnsupportedError(resp.statusCode(), errText)) {
                            String model = String.valueOf(streamingBody.getOrDefault("model", "")).trim();
                            if (!model.isEmpty()) noThinkModels.add(model);
                            streamingBody.remove("think");
                            continue;
                        }
                        throw new IllegalStateException("Ollama /api/chat stream failed (HTTP " + resp.statusCode() + "): " + errText);
                    }
                    final AtomicLong lastChunkAt = new AtomicLong(System.currentTimeMillis());
                    final long idleTimeoutMs = Math.max(30_000L, timeoutSeconds * 1000L);
                    ScheduledFuture<?> streamWatchdog = streamTimeoutScheduler.scheduleAtFixedRate(() -> {
                        boolean isCancelled = cancelledCheck != null && cancelledCheck.getAsBoolean();
                        boolean idleExpired = (System.currentTimeMillis() - lastChunkAt.get()) > idleTimeoutMs;
                        if ((isCancelled || idleExpired) && bodyStream != null) {
                            try {
                                bodyStream.close();
                            } catch (Exception ignored) {
                            }
                        }
                    }, 500L, 500L, TimeUnit.MILLISECONDS);
                    try {
                        StreamTokenConsumer trackingConsumer = (contentDelta, thinkingDelta) -> {
                            lastChunkAt.set(System.currentTimeMillis());
                            if (consumer != null) {
                                consumer.onChunk(contentDelta, thinkingDelta);
                            }
                        };
                        return aggregateNdjsonStream(bodyStream, trackingConsumer, cancelledCheck);
                    } finally {
                        streamWatchdog.cancel(false);
                    }
                }
            }
            throw new IllegalStateException("Ollama /api/chat stream exhausted attempts");
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Ollama chat stream interrupted", ie);
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            throw new IllegalStateException("Ollama chat stream failed: " + e.getMessage(), e);
        }
    }

    public JsonNode aggregateNdjsonStream(
            InputStream in,
            StreamTokenConsumer consumer,
            BooleanSupplier cancelledCheck) throws IOException {
        StringBuilder fullContent = new StringBuilder();
        StringBuilder fullThinking = new StringBuilder();
        ArrayNode mergedToolCalls = objectMapper.createArrayNode();
        String doneReason = "";
        int promptTokens = -1;
        int evalTokens = -1;

        if (in != null) {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (cancelledCheck != null && cancelledCheck.getAsBoolean()) {
                        break;
                    }
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) continue;
                    if (trimmed.startsWith("data:")) {
                        trimmed = trimmed.substring(5).trim();
                        if (trimmed.isEmpty() || "[DONE]".equals(trimmed)) continue;
                    }
                    JsonNode chunk = objectMapper.readTree(trimmed);
                    if (chunk.has("error") && !chunk.path("error").isNull() && !chunk.path("error").asString("").isBlank()) {
                        throw new IllegalStateException("Ollama stream error: " + chunk.path("error").asString(""));
                    }
                    JsonNode msg = chunk.path("message");
                    String contentDelta = msg.path("content").isString() ? msg.path("content").asString("") : "";
                    String thinkingDelta = msg.path("thinking").isString()
                        ? msg.path("thinking").asString("")
                        : (msg.path("reasoning_content").isString() ? msg.path("reasoning_content").asString("") : "");

                    if (!contentDelta.isEmpty()) {
                        fullContent.append(contentDelta);
                    }
                    if (!thinkingDelta.isEmpty()) {
                        fullThinking.append(thinkingDelta);
                    }
                    if (consumer != null && (!contentDelta.isEmpty() || !thinkingDelta.isEmpty())) {
                        consumer.onChunk(contentDelta, thinkingDelta);
                    }

                    JsonNode chunkTools = msg.path("tool_calls");
                    if (chunkTools.isArray()) {
                        for (JsonNode tc : chunkTools) {
                            mergedToolCalls.add(tc);
                        }
                    }
                    if (chunk.has("prompt_eval_count") && chunk.path("prompt_eval_count").isNumber()) {
                        promptTokens = chunk.path("prompt_eval_count").asInt(-1);
                    }
                    if (chunk.has("eval_count") && chunk.path("eval_count").isNumber()) {
                        evalTokens = chunk.path("eval_count").asInt(-1);
                    }
                    if (chunk.has("done_reason") && chunk.path("done_reason").isString()) {
                        doneReason = chunk.path("done_reason").asString("");
                    }
                    if (chunk.path("done").asBoolean(false)) {
                        break;
                    }
                }
            }
        }

        ObjectNode result = objectMapper.createObjectNode();
        ObjectNode msgNode = result.putObject("message");
        msgNode.put("role", "assistant");
        msgNode.put("content", fullContent.toString());
        msgNode.put("thinking", fullThinking.toString());
        if (!mergedToolCalls.isEmpty()) {
            msgNode.set("tool_calls", mergedToolCalls);
        }
        result.put("done", true);
        result.put("done_reason", doneReason);
        result.put("prompt_eval_count", promptTokens);
        result.put("eval_count", evalTokens);
        return result;
    }

    public Map<String, Object> buildEmbedRequest(String embeddingModel, List<String> sanitizedInputs) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("model", embeddingModel);
        req.put("input", sanitizedInputs);
        req.put("keep_alive", "30m");
        if (embeddingNumGpu >= 0) {
            req.put("options", Map.of("num_gpu", embeddingNumGpu));
        }
        return req;
    }

    public List<float[]> embedBatch(String embeddingModel, List<String> sanitizedInputs) {
        if (sanitizedInputs == null || sanitizedInputs.isEmpty()) return List.of();
        if (useLlamaCppForEmbeddings()) {
            return llamaCppClient.embedBatch(embeddingModel, sanitizedInputs);
        }
        try {
            Map<String, Object> req = buildEmbedRequest(embeddingModel, sanitizedInputs);
            String responseBody = withTransientRetry(() -> getRestClient().post()
                .uri("/api/embed")
                .contentType(MediaType.APPLICATION_JSON)
                .body(req)
                .retrieve()
                .body(String.class));

            if (responseBody == null || responseBody.isBlank()) return List.of();
            JsonNode root = objectMapper.readTree(responseBody);
            JsonNode embeddingsNode = root.path("embeddings");
            if (!embeddingsNode.isArray()) return List.of();

            List<float[]> results = new ArrayList<>();
            for (JsonNode arr : embeddingsNode) {
                if (arr.isArray()) {
                    float[] vec = new float[arr.size()];
                    for (int i = 0; i < arr.size(); i++) {
                        vec[i] = (float) arr.get(i).asDouble();
                    }
                    results.add(vec);
                }
            }
            return results;
        } catch (Exception e) {
            log.warn("Failed generating embeddings via Ollama ({}: {}): {}", embeddingModel, ollamaBaseUrl, e.getMessage());
            return List.of();
        }
    }

    private <T> T withTransientRetry(Supplier<T> call) {
        try {
            return call.get();
        } catch (RuntimeException firstEx) {
            if (!isRetryable(firstEx) || Thread.currentThread().isInterrupted()) {
                throw firstEx;
            }
            try {
                Thread.sleep(400);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw firstEx;
            }
            return call.get();
        }
    }

    private static boolean isRetryable(RuntimeException ex) {
        if (ex instanceof ResourceAccessException) {
            Throwable cause = ex.getCause();
            while (cause != null) {
                if (cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException) {
                    return false;
                }
                cause = cause.getCause();
            }
            return true;
        }
        if (ex instanceof HttpStatusCodeException statusEx) {
            int code = statusEx.getStatusCode().value();
            return code == 502 || code == 503 || code == 504;
        }
        return false;
    }

    public void warmupModel(String model) {
        warmupModel(model, false);
    }

    public void warmupModel(String model, boolean warmVisionProjector) {
        if (model == null || model.isBlank()) return;
        if (useLlamaCppForChat()) {
            llamaCppClient.warmupChat(model);
            return;
        }
        if (warmVisionProjector) {
            try {
                java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(8, 8, java.awt.image.BufferedImage.TYPE_INT_RGB);
                java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                javax.imageio.ImageIO.write(img, "png", baos);
                String tinyPngB64 = java.util.Base64.getEncoder().encodeToString(baos.toByteArray());
                Map<String, Object> visionWarmReq = Map.of(
                    "model", model,
                    "messages", List.of(Map.of("role", "user", "content", "ok", "images", List.of(tinyPngB64))),
                    "stream", false,
                    "think", false,
                    "keep_alive", "30m",
                    "options", buildChatOptions(null, 1, defaultNumCtx)
                );
                postChatRaw(visionWarmReq);
                return;
            } catch (Exception e) {
                log.debug("Vision projector warmup fell back to text warmup for '{}': {}", model, e.getMessage());
            }
        }
        Map<String, Object> req = Map.of(
            "model", model,
            "messages", List.of(Map.of("role", "user", "content", "hi")),
            "stream", false,
            "think", false,
            "keep_alive", "30m",
            "options", buildChatOptions(null, 1, defaultNumCtx)
        );
        postChatRaw(req);
    }

    public void unloadModel(String model) {
        if (model == null || model.isBlank() || useLlamaCppForChat()) return;
        try {
            Map<String, Object> req = Map.of(
                "model", model,
                "messages", List.of(),
                "keep_alive", 0
            );
            getMetadataRestClient().post()
                .uri("/api/chat")
                .contentType(MediaType.APPLICATION_JSON)
                .body(req)
                .retrieve()
                .body(String.class);
        } catch (Exception e) {
            log.debug("Non-fatal Ollama unload notice: {}", e.getMessage());
        }
    }

    public void tryAutoStartLocalOllama() {
        if (useLlamaCppForChat()) {
            return;
        }
        if (!isLocalOllamaEndpoint()) {
            log.debug("Skipping local Ollama auto-start because configured base URL '{}' is non-local.", ollamaBaseUrl);
            return;
        }
        long now = System.currentTimeMillis();
        // N16: Rate limit auto-start to at most once per 60 seconds
        long prev = lastOllamaAutoStartEpochMs.get();
        if (now - prev < 60_000L) {
            return;
        }
        if (!lastOllamaAutoStartEpochMs.compareAndSet(prev, now)) {
            return;
        }
        try {
            String ollamaCommand = resolveOllamaExecutable();
            if (ollamaCommand == null) {
                return;
            }
            log.info("Found local Ollama executable at '{}'; starting 'ollama serve' in background...", ollamaCommand);
            new ProcessBuilder(ollamaCommand, "serve")
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
            invalidateModelCache();
            Thread.sleep(2000);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            log.debug("Interrupted while waiting for local Ollama startup.");
        } catch (Exception e) {
            log.warn("Could not auto-start local Ollama daemon: {}", e.getMessage());
        }
    }

    private boolean isLocalOllamaEndpoint() {
        try {
            String host = URI.create(ollamaBaseUrl).getHost();
            if (host == null) return false;
            String normalized = host.trim().toLowerCase(Locale.ROOT);
            return "localhost".equals(normalized)
                || "127.0.0.1".equals(normalized)
                || "::1".equals(normalized)
                || "[::1]".equals(normalized);
        } catch (Exception e) {
            return false;
        }
    }

    private static String resolveOllamaExecutable() {
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null && !pathEnv.isBlank()) {
            for (String dir : pathEnv.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
                if (dir == null || dir.isBlank()) continue;
                File winExe = new File(dir.trim(), "ollama.exe");
                if (winExe.isFile() && winExe.canExecute()) {
                    return winExe.getAbsolutePath();
                }
                File unixBin = new File(dir.trim(), "ollama");
                if (unixBin.isFile() && unixBin.canExecute()) {
                    return unixBin.getAbsolutePath();
                }
            }
        }
        File localExe = new File(System.getProperty("user.home", ""), "AppData\\Local\\Programs\\Ollama\\ollama.exe");
        if (localExe.isFile()) {
            return localExe.getAbsolutePath();
        }
        return null;
    }
}
