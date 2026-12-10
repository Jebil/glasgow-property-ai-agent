package com.glasgow.propertyagent.service.ai;

import com.appplatform.ai.VisionImagePreprocessor;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import com.glasgow.propertyagent.service.scraping.PropertyMediaService;
import com.glasgow.propertyagent.service.app.PropertyScoringEngine;

import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.model.BuyerWorkflowState;
import com.glasgow.propertyagent.model.ExtractedPropertyMetadata;
import com.glasgow.propertyagent.model.RankedPropertyResponse;
import com.glasgow.propertyagent.model.SearchFilterRequest;
import com.glasgow.propertyagent.model.StationProfile;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * REF-02: Focused Multimodal Local AI Extraction & Commuter Research Orchestrator.
 * Delegates HTTP/process transport to OllamaApiClient, image scaling/WebP conversion to
 * VisionImagePreprocessor, regex fallback to HeuristicMetadataExtractor, and deterministic
 * Stage 2 CPU scoring to PropertyScoringEngine (zero circular @Lazy dependencies).
 */
@Slf4j
@Service
public class OllamaAgentService {

    private static final Pattern BATCH_LINE_PATTERN = Pattern.compile(
        "^(?:[-*•]\\s*)?(?:\\*\\*)?(?:\\[(\\d+)\\]|(?:Image|Photo)\\s+(\\d+)\\s*[.:\\-)]|(\\d+)[.:)])(?:\\*\\*)?\\s*(.*)$",
        Pattern.CASE_INSENSITIVE
    );

    private final ObjectMapper objectMapper;
    private final OllamaApiClient ollamaClient;
    private final HeuristicMetadataExtractor heuristicExtractor;
    private final PropertyScoringEngine scoringEngine;
    private final String visionModel;
    private final String rankingModel;
    private volatile String embeddingModel = "nomic-embed-text";
    private volatile String chatModel = "";
    private final int floorplanMaxDimension;
    private final int photoMaxDimension;
    private final int photoBatchSize;

    @Autowired(required = false)
    public void setWarmupModels(
            @Value("${AI_EMBEDDING_MODEL:${property-agent.ollama.embedding-model:nomic-embed-text}}") String embeddingModel,
            @Value("${AI_CHAT_MODEL:${property-agent.ollama.chat-model:}}") String chatModel) {
        if (embeddingModel != null && !embeddingModel.isBlank()) {
            this.embeddingModel = embeddingModel.trim();
        }
        if (chatModel != null && !chatModel.isBlank()) {
            this.chatModel = chatModel.trim();
        }
    }
    private final Set<String> singleImageOnlyModels = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Semaphore visionEncodeSemaphore = new Semaphore(Math.min(4, Math.max(2, Runtime.getRuntime().availableProcessors())));
    private final ExecutorService visionEncodeExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final ThreadLocal<BooleanSupplier> scopedCancellationCheck = new ThreadLocal<>();

    private record EncodedPhotoBatch(
        List<Path> originalBatch,
        List<String> b64Images,
        List<Path> validPaths,
        List<Integer> validOriginalIndices
    ) {}

    @PreDestroy
    public void shutdown() {
        visionEncodeExecutor.shutdownNow();
    }

    public record LlmStatusReport(
        boolean ollamaOnline,
        boolean visionModelAvailable,
        String configuredVisionModel,
        String configuredRankingModel,
        List<String> installedModels,
        String modeDescription,
        String setupHint
    ) {}

    public record LlmExtractionResult(
        ExtractedPropertyMetadata metadata,
        String fullLlmResponseLog,
        String metadataSource, // "VISION_LLM", "TEXT_LLM", "HEURISTIC"
        String metadataModel
    ) {
        public LlmExtractionResult(ExtractedPropertyMetadata metadata, String fullLlmResponseLog) {
            this(metadata, fullLlmResponseLog, "VISION_LLM", "gemma4:e2b");
        }
    }

    public record CommuteResearchReport(
        String listingId,
        String targetLocation,
        String modelUsed,
        boolean ollamaGenerated,
        String llmThinking,
        String llmCommuteBreakdown,
        String groundedDossier
    ) {}

    @FunctionalInterface
    public interface ExtractionProgressListener {
        void onProgress(int currentImage, int totalImages, String stepMessage);
    }

    // Convenience constructors for standalone unit tests
    public OllamaAgentService(
            ObjectMapper objectMapper,
            PropertyEmbeddingService embeddingService,
            String ollamaBaseUrl,
            String visionModel,
            String rankingModel) {
        this(objectMapper, embeddingService, ollamaBaseUrl, visionModel, rankingModel, 1280, 768, 3);
    }

    public OllamaAgentService(
            ObjectMapper objectMapper,
            PropertyEmbeddingService embeddingService,
            String ollamaBaseUrl,
            String visionModel,
            String rankingModel,
            int floorplanMaxDimension,
            int photoMaxDimension,
            int photoBatchSize) {
        this(
            objectMapper,
            new OllamaApiClient(objectMapper, ollamaBaseUrl),
            new HeuristicMetadataExtractor(),
            new PropertyScoringEngine(objectMapper, embeddingService),
            visionModel,
            rankingModel,
            floorplanMaxDimension,
            photoMaxDimension,
            photoBatchSize
        );
    }

    @Autowired
    public OllamaAgentService(
            ObjectMapper objectMapper,
            OllamaApiClient ollamaClient,
            HeuristicMetadataExtractor heuristicExtractor,
            PropertyScoringEngine scoringEngine,
            @Value("${AI_VISION_MODEL:${property-agent.ollama.vision-model:gemma4:e2b}}") String visionModel,
            @Value("${AI_RANKING_MODEL:${property-agent.ollama.ranking-model:gemma4:e2b}}") String rankingModel,
            @Value("${property-agent.ollama.floorplan-max-dimension:1280}") int floorplanMaxDimension,
            @Value("${property-agent.ollama.photo-max-dimension:768}") int photoMaxDimension,
            @Value("${property-agent.ollama.photo-batch-size:4}") int photoBatchSize) {
        this.objectMapper = objectMapper;
        this.ollamaClient = ollamaClient;
        this.heuristicExtractor = heuristicExtractor;
        this.scoringEngine = scoringEngine;
        this.visionModel = visionModel;
        this.rankingModel = rankingModel;
        this.floorplanMaxDimension = Math.max(640, floorplanMaxDimension);
        this.photoMaxDimension = Math.max(512, photoMaxDimension);
        this.photoBatchSize = Math.max(1, photoBatchSize);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmupModelOnStartup() {
        Thread.ofVirtual().name("ollama-model-warmup").start(() -> {
            try {
                if (ollamaClient.isSkipModelDiscoveryForChat()) {
                    log.info("P7: Skipping startup model warmup because model discovery is disabled for {}.",
                        ollamaClient.getActiveChatProviderLabel());
                    return;
                }
                LlmStatusReport status = getLlmStatus(false);
                if (status.ollamaOnline() && !status.installedModels().isEmpty()) {
                    String model = status.visionModelAvailable()
                        ? status.configuredVisionModel()
                        : findBestTextModel(status.installedModels());
                    if (model != null && !model.isBlank()) {
                        boolean embedOnCpu = ollamaClient.getEmbeddingNumGpu() == 0;
                        String targetEmbed = this.embeddingModel != null ? this.embeddingModel.toLowerCase(Locale.ROOT) : "";
                        String targetChat = this.chatModel != null ? this.chatModel.toLowerCase(Locale.ROOT) : "";
                        String targetRank = this.rankingModel != null ? this.rankingModel.toLowerCase(Locale.ROOT) : "";
                        for (String running : ollamaClient.fetchRunningModels()) {
                            String lower = running.toLowerCase(Locale.ROOT);
                            boolean keep = running.equalsIgnoreCase(model)
                                || (!targetChat.isBlank() && lower.equals(targetChat))
                                || (!targetRank.isBlank() && lower.equals(targetRank))
                                || (!embedOnCpu && isEmbeddingModelName(lower))
                                || (!targetEmbed.isBlank() && (lower.equals(targetEmbed) || lower.startsWith(targetEmbed + ":")));
                            if (!keep) {
                                ollamaClient.unloadModel(running);
                            }
                        }
                        log.info("P7: Pre-pinning and warming up local model '{}' (visionProjector={}, num_ctx={}, num_gpu={}, keep_alive=30m)...",
                            model, status.visionModelAvailable(), ollamaClient.getDefaultNumCtx(), ollamaClient.getModelNumGpu());
                        ollamaClient.warmupModel(model, status.visionModelAvailable());
                        log.info("P7: Local model '{}' successfully pre-pinned in memory.", model);
                    } else {
                        log.info("P7: No non-embedding chat/vision model installed yet; skipping chat warmup.");
                    }

                    String configuredEmbedLower = this.embeddingModel != null ? this.embeddingModel.toLowerCase(Locale.ROOT) : "";
                    status.installedModels().stream()
                        .filter(m -> {
                            String ml = m.toLowerCase(Locale.ROOT);
                            return !configuredEmbedLower.isBlank()
                                ? (ml.equals(configuredEmbedLower) || ml.startsWith(configuredEmbedLower + ":"))
                                : isEmbeddingModelName(ml);
                        })
                        .findFirst()
                        .or(() -> status.installedModels().stream()
                            .filter(m -> isEmbeddingModelName(m.toLowerCase(Locale.ROOT)))
                            .findFirst())
                        .ifPresent(embedModel -> {
                            ollamaClient.embedBatch(embedModel, List.of("warmup"));
                            log.info("P7: Embedding model '{}' pre-pinned with keep_alive=30m (num_gpu={}).",
                                embedModel, ollamaClient.getEmbeddingNumGpu());
                        });
                }
            } catch (Exception e) {
                log.debug("P7: Model warmup non-fatal: {}", e.getMessage());
            }
        });
    }

    public LlmStatusReport getLlmStatus(boolean autoStartIfOffline) {
        if (ollamaClient.isSkipModelDiscoveryForChat()) {
            java.util.LinkedHashSet<String> configured = new java.util.LinkedHashSet<>();
            if (visionModel != null && !visionModel.isBlank()) configured.add(visionModel);
            if (rankingModel != null && !rankingModel.isBlank()) configured.add(rankingModel);
            return new LlmStatusReport(
                true,
                true,
                visionModel,
                rankingModel,
                List.copyOf(configured),
                ollamaClient.getActiveChatProviderLabel() + " Online (" + visionModel + ")",
                "Ready — Configured OpenAI-compatible model active (model discovery skipped)."
            );
        }
        List<String> models = ollamaClient.fetchInstalledModels();
        if (models == null && autoStartIfOffline) {
            ollamaClient.tryAutoStartLocalOllama();
            models = ollamaClient.fetchInstalledModels();
        }

        if (models == null) {
            String providerLabel = ollamaClient.getActiveChatProviderLabel();
            String setupHint = ollamaClient.isLlamaCppChatActive()
                ? "Run '.\\start-llama-servers.ps1' to start llama-server on :8081/:8082."
                : "Run 'ollama serve' and 'ollama pull gemma4:e2b' to enable multimodal floorplan & photo vision.";
            return new LlmStatusReport(
                false,
                false,
                visionModel,
                rankingModel,
                List.of(),
                "Heuristic Fallback Active (" + providerLabel + " daemon offline at " + ollamaClient.getBaseUrl() + ")",
                setupHint
            );
        }

        String matchedVision = findBestVisionModel(models);
        String matchedText = findBestTextModel(models);

        if (matchedVision != null) {
            return new LlmStatusReport(
                true,
                true,
                matchedVision,
                matchedText != null ? matchedText : matchedVision,
                models,
                "Ollama Multimodal Vision Online (" + matchedVision + " analyzing floorplans + photos)",
                "Ready — Vision LLM is active."
            );
        } else if (matchedText != null) {
            return new LlmStatusReport(
                true,
                false,
                visionModel,
                matchedText,
                models,
                "Ollama Text LLM Online (" + matchedText + ") — No Vision model pulled yet",
                "Run 'ollama pull gemma4:e2b' in terminal to enable floorplan & photo image inspection."
            );
        } else {
            return new LlmStatusReport(
                true,
                false,
                visionModel,
                rankingModel,
                models,
                "Ollama Online (0 models pulled) — Using Heuristic Parser until a model is pulled",
                "Run 'ollama pull gemma4:e2b' in terminal to download the local vision model."
            );
        }
    }

    private String findBestVisionModel(List<String> installed) {
        if (installed == null || installed.isEmpty()) return null;
        String configuredLower = visionModel != null ? visionModel.toLowerCase(Locale.ROOT) : "gemma4:e2b";
        String configuredFamily = configuredLower.split(":")[0];

        // Pass 1: Exact or tag-prefix match for configured visionModel (e.g. gemma4:e2b)
        for (String m : installed) {
            String lower = m.toLowerCase(Locale.ROOT);
            if (isEmbeddingModelName(lower)) continue;
            if (lower.equals(configuredLower) || lower.startsWith(configuredLower + "-")) {
                return m;
            }
        }
        // Pass 2: Configured model family match (e.g. gemma4)
        for (String m : installed) {
            String lower = m.toLowerCase(Locale.ROOT);
            if (isEmbeddingModelName(lower)) continue;
            if (!configuredFamily.isBlank() && (lower.equals(configuredFamily) || lower.startsWith(configuredFamily + ":"))) {
                return m;
            }
        }
        // Pass 3: Strong multi-image vision models
        for (String m : installed) {
            String lower = m.toLowerCase(Locale.ROOT);
            if (isEmbeddingModelName(lower)) continue;
            if (lower.contains("gemma4") || lower.contains("qwen2.5vl") || lower.contains("qwen2-vl")
                    || lower.contains("vision") || lower.contains("pixtral")
                    || lower.contains("minicpm-v") || lower.contains("llava")) {
                return m;
            }
        }
        // Pass 4: Lightweight single-image fallback (moondream)
        for (String m : installed) {
            String lower = m.toLowerCase(Locale.ROOT);
            if (isEmbeddingModelName(lower)) continue;
            if (lower.contains("moondream")) {
                return m;
            }
        }
        return null;
    }

    private static boolean isEmbeddingModelName(String lower) {
        return lower.contains("embed") || lower.contains("nomic") || lower.contains("bge")
            || lower.contains("minilm") || lower.contains("snowflake-arctic") || lower.contains("mxbai");
    }

    public String findBestTextModel(List<String> installed) {
        if (installed == null || installed.isEmpty()) return null;
        String configuredLower = rankingModel != null ? rankingModel.trim().toLowerCase(Locale.ROOT) : "";
        String rankingPrefix = configuredLower.split(":")[0];

        // Pass 1: Exact or tag-prefix match for configured rankingModel (e.g. gemma4:e2b)
        for (String m : installed) {
            String lower = m.toLowerCase(Locale.ROOT);
            if (isEmbeddingModelName(lower)) {
                continue;
            }
            if (!configuredLower.isBlank() && (lower.equals(configuredLower) || lower.contains(configuredLower))) {
                return m;
            }
        }
        // Pass 2: Configured model family match (e.g. gemma4)
        for (String m : installed) {
            String lower = m.toLowerCase(Locale.ROOT);
            if (isEmbeddingModelName(lower)) {
                continue;
            }
            if (!rankingPrefix.isBlank() && lower.contains(rankingPrefix)) {
                return m;
            }
        }
        // Pass 3: Any non-embedding text model
        for (String m : installed) {
            String lower = m.toLowerCase(Locale.ROOT);
            if (!isEmbeddingModelName(lower)) {
                return m;
            }
        }
        return null;
    }

    public CommuteResearchReport researchCommuteWithLlm(
            String listingId,
            String targetLocation,
            String groundedDossier) {

        String targetLabel = (targetLocation == null || targetLocation.isBlank()) ? "Glasgow Central" : targetLocation.trim();
        LlmStatusReport status = getLlmStatus(true);
        if (!status.ollamaOnline() || status.installedModels().isEmpty()) {
            log.info("[{}] Ollama offline during commute research to '{}' — returning grounded transit dossier.", listingId, targetLabel);
            return new CommuteResearchReport(
                listingId,
                targetLabel,
                "Grounded Transit Engine (Ollama Offline)",
                false,
                "",
                "Local Ollama LLM is currently offline. Showing verified ScotRail, SPT Subway & OpenStreetMap/NaPTAN transit dossier below:\n\n" + groundedDossier,
                groundedDossier
            );
        }

        String modelToUse = status.visionModelAvailable()
            ? status.configuredVisionModel()
            : findBestTextModel(status.installedModels());
        if (modelToUse == null || modelToUse.isBlank()) {
            return new CommuteResearchReport(
                listingId,
                targetLabel,
                "Grounded Transit Engine (No Chat Model)",
                false,
                "",
                "No non-embedding Ollama chat model installed. Showing verified ScotRail, SPT Subway & OpenStreetMap/NaPTAN transit dossier below:\n\n" + groundedDossier,
                groundedDossier
            );
        }

        String prompt = OllamaPromptTemplates.commutePrompt(targetLabel, groundedDossier);

        try {
            int numCtx = ollamaClient.getDefaultNumCtx();
            Map<String, Object> reqBody = new LinkedHashMap<>();
            reqBody.put("model", modelToUse);
            reqBody.put("stream", false);
            reqBody.put("think", false);
            reqBody.put("keep_alive", "30m");
            reqBody.put("options", ollamaClient.buildChatOptions(0.15, 512, numCtx));
            reqBody.put("messages", List.of(Map.of("role", "user", "content", prompt)));

            log.info("[{}] Running local LLM ('{}', think=false, num_ctx={}) grounded commute research -> target='{}'...",
                listingId, modelToUse, numCtx, targetLabel);

            JsonNode root = ollamaClient.postChatJson(reqBody);
            JsonNode msgNode = root.path("message");
            String answer = stripThinkTags(msgNode.path("content").asString("").trim());
            if (answer.isBlank()) {
                throw new IllegalStateException("Empty commute breakdown returned by Ollama");
            }

            log.info("[{}] LLM Commute Breakdown ('{}' -> '{}') -> LLM Response: {}",
                listingId, modelToUse, targetLabel, answer.replaceAll("\\s+", " "));

            return new CommuteResearchReport(
                listingId,
                targetLabel,
                modelToUse,
                true,
                "",
                answer,
                groundedDossier
            );
        } catch (Exception e) {
            log.warn("[{}] LLM Commute Breakdown failed ({}) — falling back to grounded dossier.", listingId, e.getMessage());
            return new CommuteResearchReport(
                listingId,
                targetLabel,
                modelToUse + " (Fallback)",
                false,
                "",
                "Grounded ScotRail / SPT Subway / NaPTAN Commute Dossier:\n\n" + groundedDossier,
                groundedDossier
            );
        }
    }

    static boolean looksLikeThinkingUnsupported(Exception ex) {
        String m = ex == null || ex.getMessage() == null ? "" : ex.getMessage().toLowerCase(Locale.ROOT);
        return m.contains("think") || (m.contains("400") && (m.contains("bad request") || m.contains("invalid") || m.contains("does not support")));
    }

    public static String stripThinkTags(String text) {
        return OllamaPromptTemplates.stripThinkTags(text);
    }

    public ExtractedPropertyMetadata extractMetadataFromDownloadedMedia(
            String listingId,
            String description,
            PropertyMediaService.DownloadedMediaBundle media) {
        return extractMetadataWithTranscript(listingId, description, media).metadata();
    }

    public LlmExtractionResult extractMetadataWithTranscript(
            String listingId,
            String description,
            PropertyMediaService.DownloadedMediaBundle media) {
        return extractMetadataWithTranscript(listingId, description, media, (c, t, m) -> {});
    }

    public LlmExtractionResult extractMetadataWithTranscript(
            String listingId,
            String description,
            PropertyMediaService.DownloadedMediaBundle media,
            ExtractionProgressListener progressListener) {
        return extractMetadataWithTranscript(listingId, description, media, null, progressListener);
    }

    public <T> T withExtractionCancellation(BooleanSupplier cancelledCheck, Supplier<T> action) {
        BooleanSupplier prev = scopedCancellationCheck.get();
        scopedCancellationCheck.set(cancelledCheck);
        try {
            return action.get();
        } finally {
            if (prev != null) {
                scopedCancellationCheck.set(prev);
            } else {
                scopedCancellationCheck.remove();
            }
        }
    }

    public LlmExtractionResult extractMetadataWithTranscript(
            String listingId,
            String description,
            PropertyMediaService.DownloadedMediaBundle media,
            List<Path> prefilteredPhotos,
            ExtractionProgressListener progressListener) {
        BooleanSupplier threadScoped = scopedCancellationCheck.get();
        return extractMetadataWithTranscript(
            listingId, description, media, prefilteredPhotos, progressListener,
            threadScoped != null ? threadScoped : () -> false
        );
    }

    public LlmExtractionResult extractMetadataWithTranscript(
            String listingId,
            String description,
            PropertyMediaService.DownloadedMediaBundle media,
            List<Path> prefilteredPhotos,
            ExtractionProgressListener progressListener,
            BooleanSupplier cancelledCheck) {

        BooleanSupplier isCancelled = cancelledCheck != null ? cancelledCheck : () -> false;
        ExtractionProgressListener listener = progressListener != null ? progressListener : (c, t, m) -> {};
        if (isCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            ExtractedPropertyMetadata fallback = heuristicExtractor.extract(description);
            return new LlmExtractionResult(fallback, "Extraction skipped due to job cancellation.", "HEURISTIC", "cancelled");
        }
        LlmStatusReport status = getLlmStatus(false);
        if (!status.ollamaOnline() || status.installedModels().isEmpty()) {
            log.info("[{}] Downloaded {} images locally ({} floorplans, {} photos). Ollama unavailable/0 models ({}); using heuristic parser.",
                listingId, media.totalDownloadedFiles(), media.floorplanFiles().size(), media.photoFiles().size(), status.modeDescription());
            listener.onProgress(media.totalDownloadedFiles(), media.totalDownloadedFiles(), "Ollama offline — running local heuristic metadata parser...");
            ExtractedPropertyMetadata fallback = heuristicExtractor.extract(description);
            return new LlmExtractionResult(fallback, "Ollama offline / 0 models installed — used heuristic fallback parser.", "HEURISTIC", "heuristic-offline");
        }

        if (status.visionModelAvailable()) {
            String activeVlm = status.configuredVisionModel();
            List<String> visualNotes = new ArrayList<>();

            List<Path> informativePhotos = prefilteredPhotos != null
                ? prefilteredPhotos
                : VisionImagePreprocessor.filterInformativePhotos(media.photoFiles(), 0);
            int totalFiles = media.floorplanFiles().size() + informativePhotos.size();
            int currentIdx = 0;

            if (totalFiles > 0) {
                log.info("[{}] Starting Vision analysis across {} selected files ({} floorplans + {} filtered photos, skipped {} non-informative photos) with '{}'...",
                    listingId, totalFiles, media.floorplanFiles().size(), informativePhotos.size(),
                    Math.max(0, media.photoFiles().size() - informativePhotos.size()), activeVlm);
            } else {
                log.info("[{}] Skipping Vision pass (0 floorplans + 0 photos available); running text-only synthesis with '{}'...",
                    listingId, activeVlm);
            }

            int batchSize = this.photoBatchSize;
            boolean canBatch = activeVlm != null
                && !activeVlm.toLowerCase(Locale.ROOT).contains("moondream")
                && !singleImageOnlyModels.contains(activeVlm);
            Future<EncodedPhotoBatch> nextBatchFuture = !informativePhotos.isEmpty()
                ? startAsyncBatchEncode(informativePhotos.subList(0, Math.min(batchSize, informativePhotos.size())), canBatch)
                : null;

            try {
                for (Path fpFile : media.floorplanFiles()) {
                    if (isCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    currentIdx++;
                    listener.onProgress(currentIdx, totalFiles,
                        "Analyzing floorplan " + currentIdx + "/" + totalFiles + " (" + fpFile.getFileName() + ") with " + activeVlm + "...");
                    String note = inspectSingleLocalImage(
                        activeVlm,
                        fpFile,
                        true,
                        OllamaPromptTemplates.floorplanPrompt()
                    );
                    String singleLineNote = (note == null || note.isBlank()) ? "(empty response)" : note.replaceAll("\\s+", " ").trim();
                    if (note != null && !note.isBlank()) {
                        visualNotes.add("Floorplan [" + currentIdx + "/" + totalFiles + "] (" + fpFile.getFileName() + "): " + singleLineNote);
                    }
                    log.info("[{}] Analyzed floorplan {}/{} ({}) -> LLM Response: {}",
                        listingId, currentIdx, totalFiles, fpFile.getFileName(), singleLineNote);
                }

                for (int i = 0; i < informativePhotos.size(); i += batchSize) {
                    if (isCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    int end = Math.min(i + batchSize, informativePhotos.size());
                    List<Path> batch = informativePhotos.subList(i, end);
                    int batchStartIdx = currentIdx;
                    currentIdx += batch.size();

                    Future<EncodedPhotoBatch> currentBatchFuture = nextBatchFuture;
                    nextBatchFuture = null;
                    int nextStart = i + batchSize;
                    if (nextStart < informativePhotos.size() && !isCancelled.getAsBoolean()) {
                        int nextEnd = Math.min(nextStart + batchSize, informativePhotos.size());
                        boolean batchSupported = canBatch && !singleImageOnlyModels.contains(activeVlm);
                        nextBatchFuture = startAsyncBatchEncode(informativePhotos.subList(nextStart, nextEnd), batchSupported);
                    }

                    listener.onProgress(currentIdx, totalFiles,
                        "Batch analyzing photos " + (batchStartIdx + 1) + "-" + currentIdx + "/" + totalFiles + " with " + activeVlm + "...");

                    EncodedPhotoBatch preEncoded = null;
                    if (currentBatchFuture != null) {
                        try {
                            preEncoded = currentBatchFuture.get();
                        } catch (InterruptedException ie) {
                            currentBatchFuture.cancel(true);
                            Thread.currentThread().interrupt();
                            break;
                        } catch (Exception encodeEx) {
                            log.debug("Async batch encode failed ({}); falling back to sync encode", encodeEx.getMessage());
                        }
                    }
                    if (isCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    List<String> batchNotes = inspectEncodedBatchLocalImages(activeVlm, batch, preEncoded, batchStartIdx, totalFiles);
                    for (String bn : batchNotes) {
                        visualNotes.add(bn);
                        log.info("[{}] {}", listingId, bn);
                    }
                }
            } finally {
                if (nextBatchFuture != null) {
                    nextBatchFuture.cancel(true);
                }
            }

            if (isCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                ExtractedPropertyMetadata fallback = heuristicExtractor.extract(description);
                return new LlmExtractionResult(fallback, "Extraction stopped due to job cancellation.", "HEURISTIC", "cancelled");
            }

            String combinedEvidence = buildSynthesisEvidence(description, visualNotes);

            String synthesisModel = (status.configuredRankingModel() != null && !status.configuredRankingModel().isBlank())
                ? status.configuredRankingModel()
                : activeVlm;

            if (visualNotes.isEmpty()) {
                listener.onProgress(totalFiles, totalFiles,
                    "Synthesizing architectural JSON (" + synthesisModel + ", think=false) from listing description (0 images available)...");
            } else {
                listener.onProgress(totalFiles, totalFiles,
                    "Synthesizing architectural JSON (" + synthesisModel + ", think=false) from " + visualNotes.size() + " inspected images...");
            }

            String verificationBadge = visualNotes.isEmpty()
                ? "Verified by Ollama Text LLM (" + synthesisModel + "; 0 images available)"
                : "Verified by Ollama Vision (" + visualNotes.size() + "/" + totalFiles + " images & floorplans analyzed)";

            return synthesizeStructuredMetadata(
                listingId,
                synthesisModel,
                combinedEvidence,
                description,
                visualNotes,
                verificationBadge
            );
        }

        if (isCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            ExtractedPropertyMetadata fallback = heuristicExtractor.extract(description);
            return new LlmExtractionResult(fallback, "Extraction stopped due to job cancellation.", "HEURISTIC", "cancelled");
        }
        String textModel = findBestTextModel(status.installedModels());
        if (textModel == null || textModel.isBlank()) {
            log.info("[{}] Only embedding models found; falling back to local heuristic metadata parser.", listingId);
            ExtractedPropertyMetadata fallback = heuristicExtractor.extract(description);
            return new LlmExtractionResult(fallback, "Only embedding models installed — used heuristic fallback parser.", "HEURISTIC", "heuristic-offline");
        }
        listener.onProgress(media.totalDownloadedFiles(), media.totalDownloadedFiles(),
            "Synthesizing metadata JSON via text LLM (" + textModel + ")...");
        log.info("[{}] Downloaded {} images locally; running text LLM '{}' (pull gemma4:e2b to inspect images)...",
            listingId, media.totalDownloadedFiles(), textModel);
        String budgetedDescription = buildSynthesisEvidence(description, List.of());
        return synthesizeStructuredMetadata(
            listingId,
            textModel,
            budgetedDescription,
            description,
            List.of(),
            "Verified by Ollama Text LLM (" + textModel + "; " + media.totalDownloadedFiles() + " images downloaded)"
        );
    }

    private String inspectSingleLocalImage(String visionModelName, Path imageFile, boolean isFloorplan, String prompt) {
        try {
            byte[] bytes = isFloorplan
                ? VisionImagePreprocessor.prepareFloorplanBytesForVision(imageFile, this.floorplanMaxDimension)
                : VisionImagePreprocessor.prepareImageBytesForVision(imageFile, this.photoMaxDimension, 0.82f);
            if (bytes == null || bytes.length < 500) return null;
            String b64 = Base64.getEncoder().encodeToString(bytes);

            Map<String, Object> userMsg = Map.of(
                "role", "user",
                "content", prompt,
                "images", List.of(b64)
            );
            Map<String, Object> reqBody = new LinkedHashMap<>();
            reqBody.put("model", visionModelName);
            reqBody.put("stream", false);
            reqBody.put("think", false);
            reqBody.put("keep_alive", "30m");
            reqBody.put("options", ollamaClient.buildChatOptions(0.2, isFloorplan ? 450 : 200, ollamaClient.getDefaultNumCtx()));
            reqBody.put("messages", List.of(userMsg));

            JsonNode root = ollamaClient.postChatJson(reqBody);
            JsonNode msgNode = root.path("message");
            String text = msgNode.path("content").asString("").trim();
            if (text.isBlank()) {
                text = msgNode.path("thinking").asString("").trim();
            }
            text = stripThinkTags(text);
            return (isSkipNote(text) || isVisionRefusal(text)) ? null : text;
        } catch (Exception e) {
            log.warn("Vision pass failed on {}: {}", imageFile.getFileName(), e.getMessage());
            return null;
        }
    }

    private Future<EncodedPhotoBatch> startAsyncBatchEncode(List<Path> batch, boolean batchSupported) {
        if (!batchSupported || batch == null || batch.size() <= 1) {
            return null;
        }
        return visionEncodeExecutor.submit(() -> encodePhotoBatch(batch));
    }

    private EncodedPhotoBatch encodePhotoBatch(List<Path> batch) {
        int maxDim = this.photoMaxDimension;
        List<Future<byte[]>> encodeFutures = new ArrayList<>(batch.size());
        for (Path img : batch) {
            encodeFutures.add(visionEncodeExecutor.submit(() -> {
                visionEncodeSemaphore.acquire();
                try {
                    return VisionImagePreprocessor.prepareImageBytesForVision(img, maxDim, 0.82f);
                } finally {
                    visionEncodeSemaphore.release();
                }
            }));
        }
        List<String> b64List = new ArrayList<>();
        List<Path> validPaths = new ArrayList<>();
        List<Integer> validOriginalIndices = new ArrayList<>();
        for (int idx = 0; idx < batch.size(); idx++) {
            Path img = batch.get(idx);
            byte[] bytes = null;
            try {
                bytes = encodeFutures.get(idx).get();
            } catch (InterruptedException ie) {
                for (Future<byte[]> f : encodeFutures) {
                    f.cancel(true);
                }
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.debug("Photo encode failed for {}: {}", img.getFileName(), e.getMessage());
            }
            if (bytes != null && bytes.length >= 500) {
                b64List.add(Base64.getEncoder().encodeToString(bytes));
                validPaths.add(img);
                validOriginalIndices.add(idx);
            }
        }
        return new EncodedPhotoBatch(batch, b64List, validPaths, validOriginalIndices);
    }

    private List<String> inspectEncodedBatchLocalImages(
            String visionModelName,
            List<Path> batch,
            EncodedPhotoBatch preEncoded,
            int startIndex,
            int totalFiles) {
        if (batch.isEmpty()) return List.of();
        boolean forceSingleImage = batch.size() == 1
            || (visionModelName != null && visionModelName.toLowerCase(Locale.ROOT).contains("moondream"))
            || (visionModelName != null && singleImageOnlyModels.contains(visionModelName));
        if (forceSingleImage) {
            return inspectBatchOneByOne(visionModelName, batch, startIndex, totalFiles);
        }

        try {
            EncodedPhotoBatch encoded = preEncoded != null ? preEncoded : encodePhotoBatch(batch);
            List<String> b64List = encoded.b64Images();
            List<Path> validPaths = encoded.validPaths();
            List<Integer> validOriginalIndices = encoded.validOriginalIndices();
            if (b64List.isEmpty()) return List.of();

            Map<String, Object> userMsg = Map.of(
                "role", "user",
                "content", OllamaPromptTemplates.photoBatchPrompt(b64List.size()),
                "images", b64List
            );
            int scaledNumPredict = Math.min(900, Math.max(450, b64List.size() * 180));
            Map<String, Object> reqBody = new LinkedHashMap<>();
            reqBody.put("model", visionModelName);
            reqBody.put("stream", false);
            reqBody.put("think", false);
            reqBody.put("keep_alive", "30m");
            reqBody.put("options", ollamaClient.buildChatOptions(0.2, scaledNumPredict, ollamaClient.getDefaultNumCtx()));
            reqBody.put("messages", List.of(userMsg));

            JsonNode root = ollamaClient.postChatJson(reqBody);
            JsonNode msgNode = root.path("message");
            String text = msgNode.path("content").asString("").trim();
            if (text.isBlank()) {
                text = msgNode.path("thinking").asString("").trim();
            }
            text = stripThinkTags(text);
            if (text.isBlank() || isVisionRefusal(text)) {
                log.info("Batch vision pass returned refusal/empty response for {} photo(s); falling back to single inspection", batch.size());
                return inspectBatchOneByOne(visionModelName, batch, startIndex, totalFiles);
            }

            List<String> results = new ArrayList<>();
            Map<Integer, String> parsed = new LinkedHashMap<>();
            Map<Integer, StringBuilder> accumulator = new LinkedHashMap<>();
            int currentTarget = -1;
            for (String rawLine : text.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (line.isBlank()) continue;
                Matcher m = BATCH_LINE_PATTERN.matcher(line);
                if (m.find()) {
                    String numStr = m.group(1) != null ? m.group(1) : (m.group(2) != null ? m.group(2) : m.group(3));
                    try {
                        int num = Integer.parseInt(numStr);
                        if (num >= 1 && num <= validPaths.size()) {
                            currentTarget = num;
                            StringBuilder targetSb = accumulator.computeIfAbsent(currentTarget, k -> new StringBuilder());
                            String fragment = m.group(4).trim();
                            if (!fragment.isEmpty()) {
                                if (targetSb.length() > 0 && !targetSb.toString().endsWith(" ")) {
                                    targetSb.append(" ");
                                }
                                targetSb.append(fragment);
                            }
                            continue;
                        }
                    } catch (Exception e) {
                        log.debug("Could not parse batch photo index '{}': {}", numStr, e.getMessage());
                    }
                }
                if (currentTarget > 0) {
                    StringBuilder sb = accumulator.get(currentTarget);
                    if (sb != null) {
                        if (sb.length() > 0 && !sb.toString().endsWith(" ")) sb.append(" ");
                        sb.append(line);
                    }
                }
            }
            for (Map.Entry<Integer, StringBuilder> entry : accumulator.entrySet()) {
                parsed.put(entry.getKey(), entry.getValue().toString().trim());
            }

            if (parsed.isEmpty()) {
                log.info("Batch vision response could not be parsed per photo index for {} photo(s); falling back to single inspection", batch.size());
                return inspectBatchOneByOne(visionModelName, batch, startIndex, totalFiles);
            }

            for (int i = 0; i < validPaths.size(); i++) {
                Path p = validPaths.get(i);
                int photoNum = startIndex + validOriginalIndices.get(i) + 1;
                String note = parsed.get(i + 1);
                if (isSkipNote(note)) {
                    continue;
                }
                if (note == null || note.isBlank()) {
                    note = inspectSingleLocalImage(visionModelName, p, false, OllamaPromptTemplates.singlePhotoPrompt());
                    if (note == null || note.isBlank() || isSkipNote(note)) {
                        continue;
                    }
                }
                results.add("Photo [" + photoNum + "/" + totalFiles + "] (" + p.getFileName() + "): " + note.replaceAll("\\s+", " ").trim());
            }
            return results;
        } catch (Exception e) {
            String errMsg = e.getMessage() != null ? e.getMessage() : "";
            if (visionModelName != null && (errMsg.contains("exceeds the available context size") || errMsg.contains("too many images"))) {
                if (singleImageOnlyModels.add(visionModelName)) {
                    log.info("Model '{}' has a fixed small context window ({}); switching to single-image inspection mode for remaining photos.",
                        visionModelName, errMsg.replaceAll("\\s+", " ").trim());
                }
            } else {
                log.warn("Batch vision pass failed: {}; falling back to single inspection", errMsg);
            }
            return inspectBatchOneByOne(visionModelName, batch, startIndex, totalFiles);
        }
    }

    private List<String> inspectBatchOneByOne(String visionModelName, List<Path> batch, int startIndex, int totalFiles) {
        List<String> fallbacks = new ArrayList<>();
        for (int i = 0; i < batch.size(); i++) {
            Path p = batch.get(i);
            int photoNum = startIndex + i + 1;
            String note = inspectSingleLocalImage(
                visionModelName,
                p,
                false,
                OllamaPromptTemplates.singlePhotoPrompt()
            );
            if (note != null && !note.isBlank()) {
                fallbacks.add("Photo [" + photoNum + "/" + totalFiles + "] (" + p.getFileName() + "): " + note.replaceAll("\\s+", " ").trim());
            }
        }
        return fallbacks;
    }

    // Pass-through helpers preserving static/instance API compatibility
    public static List<Path> filterInformativePhotos(List<Path> photos, int maxCap) {
        return VisionImagePreprocessor.filterInformativePhotos(photos, maxCap);
    }

    public static byte[] prepareFloorplanBytesForVision(Path imageFile, int maxDimension) {
        return VisionImagePreprocessor.prepareFloorplanBytesForVision(imageFile, maxDimension);
    }

    public static byte[] prepareImageBytesForVision(Path imageFile, int maxDimension, float jpegQuality) {
        return VisionImagePreprocessor.prepareImageBytesForVision(imageFile, maxDimension, jpegQuality);
    }

    public RankedPropertyResponse evaluateAndScoreProperty(
            IndexedPropertyEntity entity,
            ExtractedPropertyMetadata metadata,
            StationProfile station,
            StationCommuteService.TransitEvaluation transit,
            SearchFilterRequest filterRequest) {
        return scoringEngine.evaluateAndScoreProperty(entity, metadata, station, transit, filterRequest);
    }

    public RankedPropertyResponse evaluateAndScoreProperty(
            IndexedPropertyEntity entity,
            ExtractedPropertyMetadata metadata,
            StationProfile station,
            StationCommuteService.TransitEvaluation transit,
            StationCommuteService.TransitEvaluation secondTransit,
            BuyerWorkflowState workflowState,
            double[] resolvedCoords,
            SearchFilterRequest filterRequest) {
        return scoringEngine.evaluateAndScoreProperty(
            entity, metadata, station, transit, secondTransit, workflowState, resolvedCoords, filterRequest
        );
    }

    public ExtractedPropertyMetadata heuristicExtract(String description) {
        return heuristicExtractor.extract(description);
    }

    private LlmExtractionResult synthesizeStructuredMetadata(
            String listingId,
            String modelToUse,
            String fullEvidenceText,
            String rawDescription,
            List<String> visualNotes,
            String verificationBadge) {

        String prompt = OllamaPromptTemplates.synthesisPrompt(fullEvidenceText);

        String rawResponse = null;
        try {
            Map<String, Object> requestBody = new LinkedHashMap<>();
            requestBody.put("model", modelToUse);
            requestBody.put("stream", false);
            requestBody.put("think", false);
            requestBody.put("format", OllamaPromptTemplates.metadataJsonSchema());
            requestBody.put("keep_alive", "30m");
            requestBody.put("options", ollamaClient.buildChatOptions(0.1, 800, ollamaClient.getDefaultNumCtx()));
            requestBody.put("messages", List.of(Map.of("role", "user", "content", prompt)));

            rawResponse = ollamaClient.postChatRaw(requestBody);
            JsonNode root = objectMapper.readTree(rawResponse);
            JsonNode msgNode = root.path("message");
            String thinking = msgNode.path("thinking").asString("").trim();
            String content = msgNode.path("content").asString("").trim();
            String cleanJson = OllamaPromptTemplates.extractCleanJsonObject(content);
            if (cleanJson.isBlank()) {
                throw new IllegalStateException("Ollama returned empty JSON content (done_reason=" + root.path("done_reason").asString("") + ")");
            }

            if (!thinking.isBlank()) {
                log.info("[{}] Ollama Architectural Synthesis Thinking via '{}' -> Thinking: {}",
                    listingId, modelToUse, thinking.replaceAll("\\s+", " ").trim());
            }
            String compactJsonForLog = cleanJson.replaceAll("\\s+", " ").trim();
            log.info("[{}] Ollama JSON synthesis succeeded via '{}' ({}) -> LLM JSON Response: {}",
                listingId, modelToUse, verificationBadge, compactJsonForLog);

            ExtractedPropertyMetadata extracted = objectMapper.readValue(cleanJson, ExtractedPropertyMetadata.class);
            List<String> highlights = new ArrayList<>();
            if (extracted.extractedHighlights() != null) {
                Set<String> seenHighlights = new LinkedHashSet<>();
                for (String h : extracted.extractedHighlights()) {
                    if (h == null) continue;
                    String trimmed = h.trim();
                    if (trimmed.length() >= 5 && trimmed.chars().anyMatch(Character::isLetter) && seenHighlights.add(trimmed)) {
                        highlights.add(trimmed);
                    }
                }
            }
            highlights.add(verificationBadge);
            ExtractedPropertyMetadata finalMeta = new ExtractedPropertyMetadata(
                extracted.hasDownstairsWc(),
                extracted.hasMasterEnsuite(),
                extracted.totalBathrooms(),
                extracted.livingRoomLocation(),
                extracted.directGardenAccessFromLiving(),
                extracted.gardenSightlineFromSofa(),
                extracted.kitchenLayout(),
                extracted.kitchenExtensionPotentialToRear(),
                extracted.hasUtilityRoom(),
                extracted.hasDedicatedStudyOrOffice(),
                extracted.garageType(),
                extracted.gardenEnclosedForKids(),
                extracted.gardenOrientation(),
                extracted.drivewayCarCapacity(),
                extracted.interiorCondition(),
                extracted.epcRating(),
                extracted.heatingType(),
                highlights
            );
            String visualNotesJoined = visualNotes != null ? String.join("\n", visualNotes) : "";
            String reconciliationDesc = rawDescription != null ? rawDescription : fullEvidenceText;
            finalMeta = heuristicExtractor.reconcileLlmMetadata(finalMeta, reconciliationDesc, visualNotesJoined);
            String reconciledJsonForLog = objectMapper.writeValueAsString(finalMeta);

            StringBuilder transcript = new StringBuilder();
            if (visualNotes != null && !visualNotes.isEmpty()) {
                transcript.append("=== PER-IMAGE VISION LLM RESPONSES (").append(modelToUse).append(", think=false) ===\n");
                for (String vn : visualNotes) {
                    transcript.append(vn).append("\n");
                }
                transcript.append("\n");
            }
            if (!thinking.isBlank()) {
                transcript.append("=== ARCHITECTURAL REASONING / THINKING (").append(modelToUse).append(", think=false) ===\n");
                transcript.append(thinking).append("\n\n");
            }
            transcript.append("=== FINAL SYNTHESIZED LLM JSON (").append(modelToUse).append(") ===\n");
            transcript.append(reconciledJsonForLog);

            String src = (visualNotes != null && !visualNotes.isEmpty()) ? "VISION_LLM" : "TEXT_LLM";
            return new LlmExtractionResult(finalMeta, transcript.toString(), src, modelToUse);
        } catch (Exception e) {
            String rawPreview = (rawResponse == null) ? "(no HTTP response)" : rawResponse.replaceAll("\\s+", " ").trim();
            log.warn("[{}] Ollama JSON synthesis needed fallback ({}). Raw LLM response: {}",
                listingId, e.getMessage(), rawPreview);
            ExtractedPropertyMetadata fallback = heuristicExtractor.extract(fullEvidenceText);
            List<String> merged = new ArrayList<>(fallback.extractedHighlights());
            merged.add("Local Heuristic Parser (LLM Synthesis Fallback)");
            ExtractedPropertyMetadata fallbackMeta = new ExtractedPropertyMetadata(
                fallback.hasDownstairsWc(),
                fallback.hasMasterEnsuite(),
                fallback.totalBathrooms(),
                fallback.livingRoomLocation(),
                fallback.directGardenAccessFromLiving(),
                fallback.gardenSightlineFromSofa(),
                fallback.kitchenLayout(),
                fallback.kitchenExtensionPotentialToRear(),
                fallback.hasUtilityRoom(),
                fallback.hasDedicatedStudyOrOffice(),
                fallback.garageType(),
                fallback.gardenEnclosedForKids(),
                fallback.gardenOrientation(),
                fallback.drivewayCarCapacity(),
                fallback.interiorCondition(),
                fallback.epcRating(),
                fallback.heatingType(),
                merged
            );
            StringBuilder transcript = new StringBuilder();
            if (visualNotes != null && !visualNotes.isEmpty()) {
                transcript.append("=== PER-IMAGE VISION LLM RESPONSES (").append(modelToUse).append(") ===\n");
                for (String vn : visualNotes) {
                    transcript.append(vn).append("\n");
                }
                transcript.append("\n");
            }
            transcript.append("=== JSON SYNTHESIS FALLBACK ===\n").append(e.getMessage()).append("\nRaw Output: ").append(rawPreview);
            return new LlmExtractionResult(fallbackMeta, transcript.toString(), "HEURISTIC", "heuristic-fallback");
        }
    }

    public ExtractedPropertyMetadata reconcileLlmMetadata(
            ExtractedPropertyMetadata meta,
            String rawDescription,
            String llmResponseLog) {
        String preJsonVisionNotes = HeuristicMetadataExtractor.extractPreJsonVisionNotes(llmResponseLog);
        return heuristicExtractor.reconcileLlmMetadata(meta, rawDescription, preJsonVisionNotes);
    }

    public static boolean isSkipNote(String note) {
        return OllamaPromptTemplates.isSkipNote(note);
    }

    public static boolean isVisionRefusal(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        return lower.contains("do not have the capability to view")
            || lower.contains("don't have the capability to view")
            || lower.contains("cannot view or process images")
            || lower.contains("cannot process images")
            || lower.contains("cannot see or process images")
            || lower.contains("unable to view images")
            || lower.contains("unable to view the image")
            || lower.contains("cannot view images")
            || lower.contains("can't view images")
            || lower.contains("images that are not directly provided")
            || lower.contains("if you can provide the images")
            || lower.contains("please provide the images");
    }

    public static String buildSynthesisEvidence(String description, List<String> visualNotes) {
        return OllamaPromptTemplates.buildSynthesisEvidence(description, visualNotes);
    }

    public static String repairTruncatedJson(String json) {
        return OllamaPromptTemplates.repairTruncatedJson(json);
    }
}
