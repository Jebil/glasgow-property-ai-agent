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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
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
 * OpenAI-compatible HTTP client targeting dedicated llama.cpp {@code llama-server} instances
 * (GPU vision/chat server + CPU embedding server), translating between the app's Ollama-shaped
 * internal DTOs and OpenAI {@code /v1/chat/completions}, {@code /v1/embeddings}, and {@code /v1/models}.
 */
@Component
public class LlamaCppApiClient {

    private static final Logger log = LoggerFactory.getLogger(LlamaCppApiClient.class);
    private static final long MODEL_CACHE_TTL_MS = 5_000L;
    private static final long MODEL_OFFLINE_CACHE_TTL_MS = 4_000L;

    private record CachedModels(List<String> models, long fetchedAtMs) {}

    private static final class StreamToolAccumulator {
        String id = "";
        String type = "function";
        String name = "";
        final StringBuilder arguments = new StringBuilder();
    }

    private final ObjectMapper objectMapper;
    private final String chatBaseUrl;
    private final String embeddingBaseUrl;
    private final String chatApiBaseUrl;
    private final String embeddingApiBaseUrl;
    private final String effectiveChatApiKey;
    private final String effectiveEmbeddingApiKey;
    private final int timeoutSeconds;
    private final boolean sendChatTemplateKwargs;
    private final int embeddingDimensions;
    private final boolean skipModelDiscovery;
    private final String cfAccessClientId;
    private final String cfAccessClientSecret;

    private final AtomicReference<CachedModels> chatModelsCache = new AtomicReference<>();
    private final AtomicReference<CachedModels> embedModelsCache = new AtomicReference<>();
    private final ScheduledExecutorService streamTimeoutScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "llamacpp-stream-watchdog");
        t.setDaemon(true);
        return t;
    });

    private volatile HttpClient httpClient;
    private volatile ExecutorService httpExecutor;
    private volatile RestClient chatRestClient;
    private volatile RestClient embedRestClient;
    private volatile RestClient chatMetadataRestClient;
    private volatile RestClient embedMetadataRestClient;

    public LlamaCppApiClient(ObjectMapper objectMapper, String chatBaseUrl, String embeddingBaseUrl) {
        this(objectMapper, chatBaseUrl, embeddingBaseUrl, "", 120);
    }

    public LlamaCppApiClient(
            ObjectMapper objectMapper,
            String chatBaseUrl,
            String embeddingBaseUrl,
            String apiKey,
            int timeoutSeconds) {
        this(objectMapper, chatBaseUrl, embeddingBaseUrl, apiKey, "", "", timeoutSeconds, true, 0, false, "", "");
    }

    @Autowired
    public LlamaCppApiClient(
            ObjectMapper objectMapper,
            @Value("${property-agent.ai.llamacpp.chat-base-url:http://127.0.0.1:8081}") String chatBaseUrl,
            @Value("${property-agent.ai.llamacpp.embedding-base-url:http://127.0.0.1:8082}") String embeddingBaseUrl,
            @Value("${property-agent.ai.llamacpp.api-key:}") String apiKey,
            @Value("${property-agent.ai.llamacpp.chat-api-key:}") String chatApiKey,
            @Value("${property-agent.ai.llamacpp.embedding-api-key:}") String embeddingApiKey,
            @Value("${property-agent.ai.llamacpp.timeout-seconds:120}") int timeoutSeconds,
            @Value("${property-agent.ai.llamacpp.send-chat-template-kwargs:true}") boolean sendChatTemplateKwargs,
            @Value("${property-agent.ai.llamacpp.embedding-dimensions:0}") int embeddingDimensions,
            @Value("${property-agent.ai.llamacpp.skip-model-discovery:false}") boolean skipModelDiscovery,
            @Value("${property-agent.ai.llamacpp.cf-access-client-id:}") String cfAccessClientId,
            @Value("${property-agent.ai.llamacpp.cf-access-client-secret:}") String cfAccessClientSecret) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.chatBaseUrl = normalizeBaseUrl(chatBaseUrl, "http://127.0.0.1:8081");
        this.embeddingBaseUrl = normalizeBaseUrl(embeddingBaseUrl, this.chatBaseUrl);
        this.chatApiBaseUrl = normalizeApiBaseUrl(this.chatBaseUrl);
        this.embeddingApiBaseUrl = normalizeApiBaseUrl(this.embeddingBaseUrl);
        String sharedKey = apiKey != null ? apiKey.trim() : "";
        this.effectiveChatApiKey = (chatApiKey != null && !chatApiKey.isBlank()) ? chatApiKey.trim() : sharedKey;
        this.effectiveEmbeddingApiKey = (embeddingApiKey != null && !embeddingApiKey.isBlank()) ? embeddingApiKey.trim() : sharedKey;
        this.timeoutSeconds = Math.max(30, timeoutSeconds);
        this.sendChatTemplateKwargs = sendChatTemplateKwargs;
        this.embeddingDimensions = Math.max(0, embeddingDimensions);
        this.skipModelDiscovery = skipModelDiscovery;
        this.cfAccessClientId = cfAccessClientId != null ? cfAccessClientId.trim() : "";
        this.cfAccessClientSecret = cfAccessClientSecret != null ? cfAccessClientSecret.trim() : "";
    }

    private static String normalizeBaseUrl(String raw, String fallback) {
        String candidate = (raw == null || raw.isBlank()) ? fallback : raw;
        return candidate.trim().replaceAll("/+$", "");
    }

    static String normalizeApiBaseUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return "";
        }
        String trimmed = baseUrl.trim().replaceAll("/+$", "");
        try {
            String path = URI.create(trimmed).getPath();
            if (path == null || path.isBlank() || "/".equals(path)) {
                return trimmed + "/v1";
            }
            return trimmed;
        } catch (IllegalArgumentException e) {
            return trimmed.endsWith("/v1") ? trimmed : trimmed + "/v1";
        }
    }

    static String normalizeModelId(String id) {
        if (id == null) {
            return "";
        }
        String trimmed = id.trim();
        if (trimmed.length() > 7 && trimmed.regionMatches(true, 0, "models/", 0, 7)) {
            return trimmed.substring(7).trim();
        }
        return trimmed;
    }

    public String getChatBaseUrl() {
        return chatBaseUrl;
    }

    public String getEmbeddingBaseUrl() {
        return embeddingBaseUrl;
    }

    public String getChatApiBaseUrl() {
        return chatApiBaseUrl;
    }

    public String getEmbeddingApiBaseUrl() {
        return embeddingApiBaseUrl;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public boolean isSendChatTemplateKwargs() {
        return sendChatTemplateKwargs;
    }

    public int getEmbeddingDimensions() {
        return embeddingDimensions;
    }

    public boolean isSkipModelDiscovery() {
        return skipModelDiscovery;
    }

    private boolean hasCfAccessServiceToken() {
        return !cfAccessClientId.isEmpty() && !cfAccessClientSecret.isEmpty();
    }

    private void ensureClientsInitialized() {
        if (this.chatRestClient == null || this.embedRestClient == null
                || this.chatMetadataRestClient == null || this.embedMetadataRestClient == null) {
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
                JdkClientHttpRequestFactory longFactory = new JdkClientHttpRequestFactory(this.httpClient);
                longFactory.setReadTimeout(Duration.ofSeconds(timeoutSeconds));
                JdkClientHttpRequestFactory shortFactory = new JdkClientHttpRequestFactory(this.httpClient);
                shortFactory.setReadTimeout(Duration.ofSeconds(5));

                if (this.chatRestClient == null) {
                    this.chatRestClient = buildRestClient(chatApiBaseUrl, effectiveChatApiKey, longFactory);
                }
                if (this.embedRestClient == null) {
                    this.embedRestClient = buildRestClient(embeddingApiBaseUrl, effectiveEmbeddingApiKey, longFactory);
                }
                if (this.chatMetadataRestClient == null) {
                    this.chatMetadataRestClient = buildRestClient(chatApiBaseUrl, effectiveChatApiKey, shortFactory);
                }
                if (this.embedMetadataRestClient == null) {
                    this.embedMetadataRestClient = buildRestClient(embeddingApiBaseUrl, effectiveEmbeddingApiKey, shortFactory);
                }
            }
        }
    }

    private RestClient buildRestClient(String apiBaseUrl, String resolvedApiKey, JdkClientHttpRequestFactory factory) {
        RestClient.Builder builder = RestClient.builder()
            .baseUrl(apiBaseUrl)
            .requestFactory(factory);
        if (resolvedApiKey != null && !resolvedApiKey.isEmpty()) {
            builder.defaultHeader("Authorization", "Bearer " + resolvedApiKey);
        }
        if (hasCfAccessServiceToken()) {
            builder.defaultHeader("CF-Access-Client-Id", cfAccessClientId);
            builder.defaultHeader("CF-Access-Client-Secret", cfAccessClientSecret);
        }
        return builder.build();
    }

    private RestClient getChatRestClient() {
        ensureClientsInitialized();
        return this.chatRestClient;
    }

    private RestClient getEmbedRestClient() {
        ensureClientsInitialized();
        return this.embedRestClient;
    }

    private RestClient getChatMetadataRestClient() {
        ensureClientsInitialized();
        return this.chatMetadataRestClient;
    }

    private RestClient getEmbedMetadataRestClient() {
        ensureClientsInitialized();
        return this.embedMetadataRestClient;
    }

    @PreDestroy
    public void shutdown() {
        streamTimeoutScheduler.shutdownNow();
        if (httpClient != null) {
            try {
                httpClient.close();
            } catch (Exception e) {
                log.debug("llama.cpp HTTP client close notice: {}", e.getMessage());
            }
        }
        if (httpExecutor != null) {
            httpExecutor.shutdownNow();
        }
    }

    public void invalidateModelCache() {
        chatModelsCache.set(null);
        embedModelsCache.set(null);
    }

    public List<String> fetchChatModels() {
        return fetchModelsFromServer(getChatMetadataRestClient(), chatModelsCache);
    }

    public List<String> fetchEmbeddingModels() {
        return fetchModelsFromServer(getEmbedMetadataRestClient(), embedModelsCache);
    }

    private List<String> fetchModelsFromServer(RestClient client, AtomicReference<CachedModels> cacheRef) {
        long now = System.currentTimeMillis();
        CachedModels cached = cacheRef.get();
        if (cached != null) {
            long ttl = cached.models() != null ? MODEL_CACHE_TTL_MS : MODEL_OFFLINE_CACHE_TTL_MS;
            if ((now - cached.fetchedAtMs()) < ttl) {
                return cached.models();
            }
        }
        try {
            String raw = client.get()
                .uri("/models")
                .retrieve()
                .body(String.class);
            if (raw == null || raw.isBlank()) {
                cacheRef.set(new CachedModels(null, System.currentTimeMillis()));
                return null;
            }
            JsonNode root = objectMapper.readTree(raw);
            List<String> names = new ArrayList<>();
            JsonNode data = root.path("data");
            if (data.isArray()) {
                for (JsonNode m : data) {
                    String id = normalizeModelId(m.path("id").asString(""));
                    if (!id.isBlank()) {
                        names.add(id);
                    }
                }
            }
            if (names.isEmpty()) {
                JsonNode modelsArr = root.path("models");
                if (modelsArr.isArray()) {
                    for (JsonNode m : modelsArr) {
                        String id = normalizeModelId(m.path("model").asString(m.path("name").asString("")));
                        if (!id.isBlank()) {
                            names.add(id);
                        }
                    }
                }
            }
            List<String> immutable = List.copyOf(names);
            cacheRef.set(new CachedModels(immutable, System.currentTimeMillis()));
            return immutable;
        } catch (Exception e) {
            cacheRef.set(new CachedModels(null, System.currentTimeMillis()));
            return null;
        }
    }

    public String postChatRaw(Map<String, Object> ollamaRequest) {
        JsonNode normalized = postChatJson(ollamaRequest);
        try {
            return objectMapper.writeValueAsString(normalized);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize normalized llama.cpp response: " + e.getMessage(), e);
        }
    }

    public JsonNode postChatJson(Map<String, Object> ollamaRequest) {
        Map<String, Object> openAiBody = buildOpenAiChatRequest(ollamaRequest, false);
        String raw = withTransientRetry(() -> getChatRestClient().post()
            .uri("/chat/completions")
            .contentType(MediaType.APPLICATION_JSON)
            .body(openAiBody)
            .retrieve()
            .body(String.class));
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("OpenAI-compatible /chat/completions returned an empty response body.");
        }
        JsonNode openAiRoot = objectMapper.readTree(raw);
        if (openAiRoot.has("error") && !openAiRoot.path("error").isNull()) {
            throw new IllegalStateException("OpenAI-compatible chat error: " + extractErrorMessage(openAiRoot.path("error")));
        }
        return normalizeOpenAiChatResponse(openAiRoot);
    }

    public JsonNode postChatStream(
            Map<String, Object> ollamaRequest,
            OllamaApiClient.StreamTokenConsumer consumer,
            BooleanSupplier cancelledCheck) {
        ensureClientsInitialized();
        Map<String, Object> openAiBody = buildOpenAiChatRequest(ollamaRequest, true);
        try {
            String jsonBody = objectMapper.writeValueAsString(openAiBody);
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(URI.create(chatApiBaseUrl + "/chat/completions"))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
            if (!effectiveChatApiKey.isEmpty()) {
                reqBuilder.header("Authorization", "Bearer " + effectiveChatApiKey);
            }
            if (hasCfAccessServiceToken()) {
                reqBuilder.header("CF-Access-Client-Id", cfAccessClientId);
                reqBuilder.header("CF-Access-Client-Secret", cfAccessClientSecret);
            }
            CompletableFuture<HttpResponse<InputStream>> future =
                httpClient.sendAsync(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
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
                    throw new IllegalStateException(
                        "llama.cpp /v1/chat/completions stream failed (HTTP " + resp.statusCode() + "): " + errText);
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
                    OllamaApiClient.StreamTokenConsumer trackingConsumer = (contentDelta, thinkingDelta) -> {
                        lastChunkAt.set(System.currentTimeMillis());
                        if (consumer != null) {
                            consumer.onChunk(contentDelta, thinkingDelta);
                        }
                    };
                    return aggregateSseStream(bodyStream, trackingConsumer, cancelledCheck);
                } finally {
                    streamWatchdog.cancel(false);
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("llama.cpp chat stream interrupted", ie);
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            throw new IllegalStateException("llama.cpp chat stream failed: " + e.getMessage(), e);
        }
    }

    public JsonNode aggregateSseStream(
            InputStream in,
            OllamaApiClient.StreamTokenConsumer consumer,
            BooleanSupplier cancelledCheck) throws IOException {
        StringBuilder fullContent = new StringBuilder();
        StringBuilder fullThinking = new StringBuilder();
        Map<Integer, StreamToolAccumulator> toolAccumulators = new TreeMap<>();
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
                    if (trimmed.isEmpty() || trimmed.startsWith(":")) {
                        continue;
                    }
                    if (trimmed.startsWith("data:")) {
                        trimmed = trimmed.substring(5).trim();
                    }
                    if (trimmed.isEmpty()) {
                        continue;
                    }
                    if ("[DONE]".equals(trimmed)) {
                        break;
                    }
                    JsonNode chunk = objectMapper.readTree(trimmed);
                    if (chunk.has("error") && !chunk.path("error").isNull()) {
                        throw new IllegalStateException("llama.cpp stream error: " + extractErrorMessage(chunk.path("error")));
                    }
                    JsonNode usage = chunk.path("usage");
                    if (!usage.isMissingNode() && !usage.isNull()) {
                        if (usage.has("prompt_tokens")) {
                            promptTokens = usage.path("prompt_tokens").asInt(promptTokens);
                        }
                        if (usage.has("completion_tokens")) {
                            evalTokens = usage.path("completion_tokens").asInt(evalTokens);
                        }
                    }
                    JsonNode choices = chunk.path("choices");
                    if (!choices.isArray() || choices.isEmpty()) {
                        continue;
                    }
                    JsonNode choice = choices.get(0);
                    String finish = choice.path("finish_reason").asString("");
                    if (!finish.isBlank()) {
                        doneReason = finish;
                    }
                    JsonNode delta = choice.path("delta");
                    if (delta.isMissingNode() || delta.isNull()) {
                        delta = choice.path("message");
                    }
                    String contentDelta = delta.path("content").isString() ? delta.path("content").asString("") : "";
                    String thinkingDelta = delta.path("reasoning_content").isString()
                        ? delta.path("reasoning_content").asString("")
                        : (delta.path("reasoning").isString() ? delta.path("reasoning").asString("") : "");

                    if (!contentDelta.isEmpty()) {
                        fullContent.append(contentDelta);
                    }
                    if (!thinkingDelta.isEmpty()) {
                        fullThinking.append(thinkingDelta);
                    }
                    if (consumer != null && (!contentDelta.isEmpty() || !thinkingDelta.isEmpty())) {
                        consumer.onChunk(contentDelta, thinkingDelta);
                    }
                    JsonNode deltaTools = delta.path("tool_calls");
                    if (deltaTools.isArray()) {
                        int fallbackIdx = 0;
                        for (JsonNode tc : deltaTools) {
                            int idx = tc.has("index") ? tc.path("index").asInt(fallbackIdx) : fallbackIdx;
                            fallbackIdx++;
                            StreamToolAccumulator acc = toolAccumulators.computeIfAbsent(idx, k -> new StreamToolAccumulator());
                            String id = tc.path("id").asString("");
                            if (!id.isBlank()) {
                                acc.id = id;
                            }
                            String type = tc.path("type").asString("");
                            if (!type.isBlank()) {
                                acc.type = type;
                            }
                            JsonNode fn = tc.path("function");
                            String name = fn.path("name").asString("");
                            if (!name.isBlank()) {
                                acc.name = name;
                            }
                            JsonNode argsNode = fn.path("arguments");
                            if (argsNode.isString()) {
                                acc.arguments.append(argsNode.asString(""));
                            } else if (argsNode.isObject()) {
                                acc.arguments.append(objectMapper.writeValueAsString(argsNode));
                            }
                        }
                    }
                }
            }
        }

        ObjectNode msgNode = objectMapper.createObjectNode();
        msgNode.put("role", "assistant");
        msgNode.put("content", fullContent.toString());
        if (fullThinking.length() > 0) {
            msgNode.put("thinking", fullThinking.toString());
        }
        if (!toolAccumulators.isEmpty()) {
            ArrayNode mergedTools = objectMapper.createArrayNode();
            for (Map.Entry<Integer, StreamToolAccumulator> entry : toolAccumulators.entrySet()) {
                StreamToolAccumulator acc = entry.getValue();
                ObjectNode tcNode = objectMapper.createObjectNode();
                tcNode.put("id", !acc.id.isBlank() ? acc.id : ("call_" + entry.getKey()));
                tcNode.put("type", acc.type);
                ObjectNode fnNode = objectMapper.createObjectNode();
                fnNode.put("name", acc.name);
                fnNode.put("arguments", acc.arguments.toString());
                tcNode.set("function", fnNode);
                mergedTools.add(tcNode);
            }
            msgNode.set("tool_calls", mergedTools);
        }

        ObjectNode result = objectMapper.createObjectNode();
        result.set("message", msgNode);
        result.put("done_reason", doneReason);
        result.put("prompt_eval_count", promptTokens);
        result.put("eval_count", evalTokens);
        return result;
    }

    public List<float[]> embedBatch(String embeddingModel, List<String> sanitizedInputs) {
        if (sanitizedInputs == null || sanitizedInputs.isEmpty()) {
            return List.of();
        }
        try {
            Map<String, Object> req = new LinkedHashMap<>();
            if (embeddingModel != null && !embeddingModel.isBlank()) {
                req.put("model", embeddingModel);
            }
            req.put("input", sanitizedInputs);
            if (embeddingDimensions > 0) {
                req.put("dimensions", embeddingDimensions);
            }

            String responseBody = withTransientRetry(() -> getEmbedRestClient().post()
                .uri("/embeddings")
                .contentType(MediaType.APPLICATION_JSON)
                .body(req)
                .retrieve()
                .body(String.class));
            if (responseBody == null || responseBody.isBlank()) {
                return List.of();
            }
            JsonNode root = objectMapper.readTree(responseBody);
            JsonNode dataNode = root.path("data");
            if (!dataNode.isArray()) {
                return List.of();
            }

            List<JsonNode> items = new ArrayList<>();
            for (JsonNode item : dataNode) {
                items.add(item);
            }
            items.sort(Comparator.comparingInt(n -> n.path("index").asInt(0)));

            List<float[]> results = new ArrayList<>(items.size());
            for (JsonNode item : items) {
                JsonNode embArr = item.path("embedding");
                if (embArr.isArray()) {
                    float[] vec = new float[embArr.size()];
                    for (int i = 0; i < embArr.size(); i++) {
                        vec[i] = (float) embArr.get(i).asDouble();
                    }
                    results.add(vec);
                }
            }
            return results;
        } catch (Exception e) {
            log.warn("Failed generating embeddings via llama.cpp ({}: {}): {}",
                embeddingModel, embeddingBaseUrl, e.getMessage());
            return List.of();
        }
    }

    public void warmupChat(String model) {
        if (model == null || model.isBlank()) {
            return;
        }
        Map<String, Object> req = Map.of(
            "model", model,
            "messages", List.of(Map.of("role", "user", "content", "hi")),
            "stream", false,
            "think", false,
            "options", Map.of("num_predict", 1)
        );
        postChatJson(req);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> buildOpenAiChatRequest(Map<String, Object> ollamaRequest, boolean stream) {
        Map<String, Object> src = ollamaRequest != null ? ollamaRequest : Map.of();
        Map<String, Object> out = new LinkedHashMap<>();

        Object modelObj = src.get("model");
        if (modelObj != null && !String.valueOf(modelObj).isBlank()) {
            out.put("model", String.valueOf(modelObj));
        }

        List<Map<String, Object>> convertedMessages = new ArrayList<>();
        Object rawMessages = src.get("messages");
        if (rawMessages instanceof List<?> msgList) {
            for (Object item : msgList) {
                if (item instanceof Map<?, ?> msgMap) {
                    convertedMessages.add(translateMessage((Map<String, Object>) msgMap));
                }
            }
        }
        out.put("messages", convertedMessages);

        Object rawOptions = src.get("options");
        if (rawOptions instanceof Map<?, ?> optMap) {
            Object temp = optMap.get("temperature");
            if (temp != null) {
                out.put("temperature", temp);
            }
            Object numPredict = optMap.get("num_predict");
            if (numPredict instanceof Number n && n.intValue() > 0) {
                out.put("max_tokens", n.intValue());
            }
        }

        Object rawFormat = src.get("format");
        if (rawFormat instanceof Map<?, ?> schemaMap && !schemaMap.isEmpty()) {
            out.put("response_format", Map.of(
                "type", "json_schema",
                "json_schema", Map.of(
                    "name", "structured_output",
                    "strict", false,
                    "schema", schemaMap
                )
            ));
        } else if ("json".equalsIgnoreCase(String.valueOf(rawFormat))) {
            out.put("response_format", Map.of("type", "json_object"));
        }

        Object rawThink = src.get("think");
        if (sendChatTemplateKwargs && Boolean.FALSE.equals(rawThink)) {
            out.put("chat_template_kwargs", Map.of("enable_thinking", false));
        }

        Object rawTools = src.get("tools");
        if (rawTools instanceof List<?> toolsList && !toolsList.isEmpty()) {
            out.put("tools", toolsList);
            out.put("tool_choice", "auto");
        }

        out.put("stream", stream);
        if (stream) {
            out.put("stream_options", Map.of("include_usage", true));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> translateMessage(Map<String, Object> msg) {
        String role = String.valueOf(msg.getOrDefault("role", "user"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("role", role);

        Object rawImages = msg.get("images");
        if (rawImages instanceof List<?> imgList && !imgList.isEmpty()) {
            List<Map<String, Object>> parts = new ArrayList<>();
            String text = msg.get("content") != null ? String.valueOf(msg.get("content")) : "";
            parts.add(Map.of("type", "text", "text", text));
            for (Object imgObj : imgList) {
                if (imgObj == null) continue;
                String b64 = String.valueOf(imgObj).trim();
                if (b64.isEmpty()) continue;
                String dataUri = b64.startsWith("data:")
                    ? b64
                    : ("data:" + detectBase64ImageMimeType(b64) + ";base64," + b64);
                parts.add(Map.of(
                    "type", "image_url",
                    "image_url", Map.of("url", dataUri)
                ));
            }
            out.put("content", parts);
            return out;
        }

        if ("tool".equals(role)) {
            String callId = msg.get("tool_call_id") != null ? String.valueOf(msg.get("tool_call_id")) : "";
            out.put("tool_call_id", !callId.isBlank() ? callId : "call_0");
            Object toolName = msg.get("name") != null ? msg.get("name") : msg.get("tool_name");
            if (toolName != null && !String.valueOf(toolName).isBlank()) {
                out.put("name", String.valueOf(toolName));
            }
            out.put("content", msg.get("content") != null ? String.valueOf(msg.get("content")) : "");
            return out;
        }

        if ("assistant".equals(role) && msg.get("tool_calls") instanceof List<?> rawCalls && !rawCalls.isEmpty()) {
            Object rawContent = msg.get("content");
            out.put("content", rawContent != null ? String.valueOf(rawContent) : "");
            List<Map<String, Object>> openAiCalls = new ArrayList<>(rawCalls.size());
            int idx = 0;
            for (Object tcObj : rawCalls) {
                if (!(tcObj instanceof Map<?, ?> tcMap)) continue;
                String id = tcMap.get("id") != null && !String.valueOf(tcMap.get("id")).isBlank()
                    ? String.valueOf(tcMap.get("id"))
                    : ("call_" + idx);
                Object fnObj = tcMap.get("function");
                String fnName = "";
                String fnArgs = "{}";
                if (fnObj instanceof Map<?, ?> fnMap) {
                    fnName = fnMap.get("name") != null ? String.valueOf(fnMap.get("name")) : "";
                    Object rawArgs = fnMap.get("arguments");
                    if (rawArgs instanceof String s) {
                        fnArgs = s;
                    } else if (rawArgs != null) {
                        try {
                            fnArgs = objectMapper.writeValueAsString(rawArgs);
                        } catch (Exception ignored) {
                            fnArgs = String.valueOf(rawArgs);
                        }
                    }
                }
                openAiCalls.add(Map.of(
                    "id", id,
                    "type", "function",
                    "function", Map.of("name", fnName, "arguments", fnArgs)
                ));
                idx++;
            }
            out.put("tool_calls", openAiCalls);
            return out;
        }

        Object content = msg.get("content");
        out.put("content", content != null ? content : "");
        return out;
    }

    public JsonNode normalizeOpenAiChatResponse(JsonNode openAiRoot) {
        JsonNode choice = openAiRoot.path("choices").path(0);
        JsonNode openAiMsg = choice.path("message");

        ObjectNode msgNode = objectMapper.createObjectNode();
        msgNode.put("role", openAiMsg.path("role").asString("assistant"));
        msgNode.put("content", openAiMsg.path("content").isString() ? openAiMsg.path("content").asString("") : "");

        String thinking = openAiMsg.path("reasoning_content").isString()
            ? openAiMsg.path("reasoning_content").asString("")
            : (openAiMsg.path("reasoning").isString() ? openAiMsg.path("reasoning").asString("") : "");
        if (!thinking.isEmpty()) {
            msgNode.put("thinking", thinking);
        }

        JsonNode toolCalls = openAiMsg.path("tool_calls");
        if (toolCalls.isArray() && !toolCalls.isEmpty()) {
            msgNode.set("tool_calls", toolCalls.deepCopy());
        }

        JsonNode usage = openAiRoot.path("usage");
        int promptTokens = usage.has("prompt_tokens") ? usage.path("prompt_tokens").asInt(-1) : -1;
        int evalTokens = usage.has("completion_tokens") ? usage.path("completion_tokens").asInt(-1) : -1;

        ObjectNode result = objectMapper.createObjectNode();
        result.set("message", msgNode);
        result.put("done_reason", choice.path("finish_reason").asString(""));
        result.put("prompt_eval_count", promptTokens);
        result.put("eval_count", evalTokens);
        return result;
    }

    private static String detectBase64ImageMimeType(String b64) {
        if (b64.startsWith("iVBOR")) return "image/png";
        if (b64.startsWith("UklGR")) return "image/webp";
        if (b64.startsWith("R0lGO")) return "image/gif";
        return "image/jpeg";
    }

    private static String extractErrorMessage(JsonNode errorNode) {
        if (errorNode == null || errorNode.isNull() || errorNode.isMissingNode()) {
            return "Unknown error";
        }
        if (errorNode.isString()) {
            return errorNode.asString("Unknown error");
        }
        String msg = errorNode.path("message").asString("");
        return !msg.isBlank() ? msg : errorNode.toString();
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
}
