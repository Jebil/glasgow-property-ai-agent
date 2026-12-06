package com.glasgow.propertyagent.service.ai;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.repository.IndexedPropertyRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class PropertyEmbeddingService {

    private static final Logger log = LoggerFactory.getLogger(PropertyEmbeddingService.class);

    static final int EXPECTED_EMBEDDING_DIMS = 768;
    static final int EMBED_SUB_BATCH_SIZE = 16;

    private static final Pattern PHOTO_LOG_PATTERN = Pattern.compile(
            "^(Photo|Floorplan)\\s+\\[(\\d+/\\d+)\\]\\s*\\(([^)]+)\\):\\s*(.*)$",
            Pattern.MULTILINE
    );

    private final JdbcTemplate jdbcTemplate;
    private final IndexedPropertyRepository propertyRepository;
    private final OllamaApiClient ollamaClient;
    private final String embeddingModel;
    private final String embeddingQueryPrefix;
    private final String embeddingDocumentPrefix;
    private volatile TransactionTemplate transactionTemplate;
    private volatile TransactionTemplate readOnlyTransactionTemplate;
    private final ConcurrentHashMap<String, Object> embedLocks = new ConcurrentHashMap<>();

    // SIMP-04: Bounded Caffeine cache for batch criteria vector evaluation (canonical rule -> (listingId -> match))
    private final Cache<String, Map<String, PropertyEmbeddingMatch>> criteriaBatchCache = Caffeine.newBuilder()
            .maximumSize(250)
            .expireAfterWrite(Duration.ofMinutes(30))
            .build();
    private final Cache<String, Boolean> negativeCriteriaCache = Caffeine.newBuilder()
            .maximumSize(250)
            .expireAfterWrite(Duration.ofSeconds(30))
            .build();

    public record SemanticSearchResult(
            String listingId,
            String title,
            String address,
            int priceGbp,
            int bedrooms,
            String thumbnailUrl,
            String rightmoveUrl,
            String chunkType,
            String chunkText,
            String imageRef,
            double similarityScore,
            String nearestStationName,
            int estimatedDoorToCentralMins
    ) {}

    public record PropertyEmbeddingMatch(
            double similarity,
            String chunkType,
            String chunkText,
            String imageRef
    ) {}

    public record EmbeddingStats(
            long totalProperties,
            long embeddedProperties,
            long totalChunks,
            String embeddingModel,
            boolean modelOnline,
            boolean embeddingInProgress,
            int batchProcessed,
            int batchTotal
    ) {}

    private final AtomicBoolean embeddingInProgress = new AtomicBoolean(false);
    private final AtomicInteger batchProcessed = new AtomicInteger(0);
    private final AtomicInteger batchTotal = new AtomicInteger(0);
    private volatile Set<String> supportedPgHnswSettings;

    public record ChunkRecord(
            String chunkType,
            String chunkText,
            String imageRef
    ) {}

    public PropertyEmbeddingService(
            JdbcTemplate jdbcTemplate,
            IndexedPropertyRepository propertyRepository,
            ObjectMapper objectMapper,
            String ollamaBaseUrl,
            String embeddingModel) {
        this(jdbcTemplate, propertyRepository, new OllamaApiClient(objectMapper, ollamaBaseUrl), embeddingModel);
    }

    public PropertyEmbeddingService(
            JdbcTemplate jdbcTemplate,
            IndexedPropertyRepository propertyRepository,
            OllamaApiClient ollamaClient,
            String embeddingModel) {
        this(jdbcTemplate, propertyRepository, ollamaClient, embeddingModel, "search_query: ", "search_document: ");
    }

    @Autowired
    public PropertyEmbeddingService(
            JdbcTemplate jdbcTemplate,
            IndexedPropertyRepository propertyRepository,
            OllamaApiClient ollamaClient,
            @Value("${AI_EMBEDDING_MODEL:${property-agent.ollama.embedding-model:nomic-embed-text}}") String embeddingModel,
            @Value("${property-agent.ai.embedding-query-prefix:search_query: }") String embeddingQueryPrefix,
            @Value("${property-agent.ai.embedding-document-prefix:search_document: }") String embeddingDocumentPrefix) {
        this.jdbcTemplate = jdbcTemplate;
        this.propertyRepository = propertyRepository;
        this.ollamaClient = ollamaClient;
        this.embeddingModel = embeddingModel;
        this.embeddingQueryPrefix = embeddingQueryPrefix != null ? embeddingQueryPrefix : "";
        this.embeddingDocumentPrefix = embeddingDocumentPrefix != null ? embeddingDocumentPrefix : "";
    }

    @Autowired(required = false)
    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        if (transactionManager != null) {
            this.transactionTemplate = new TransactionTemplate(transactionManager);
            TransactionTemplate ro = new TransactionTemplate(transactionManager);
            ro.setReadOnly(true);
            this.readOnlyTransactionTemplate = ro;
        } else {
            this.transactionTemplate = null;
            this.readOnlyTransactionTemplate = null;
        }
    }

    public boolean isEmbeddingInProgress() {
        return embeddingInProgress.get();
    }

    public boolean isModelOnline() {
        return ollamaClient.isModelInstalled(embeddingModel);
    }

    static String applyEmbeddingPrefix(String text, String prefix) {
        if (text == null) {
            return "";
        }
        String trimmedText = text.trim();
        if (prefix == null || prefix.isBlank()) {
            return trimmedText;
        }
        String trimmedPrefix = prefix.trim();
        if (trimmedText.startsWith(trimmedPrefix)) {
            return trimmedText;
        }
        return (prefix.endsWith(" ") ? prefix : prefix + " ") + trimmedText;
    }

    public float[] generateQueryEmbedding(String query) {
        if (query == null || query.isBlank()) return null;
        return generateEmbedding(applyEmbeddingPrefix(query, embeddingQueryPrefix));
    }

    /**
     * N11 / IMP-06 / B3-10: Evaluates a criteria rule using two-branch HNSW vector + GIN FTS CTEs
     * (via V4 generated chunk_tsv column) with NULL-safe COALESCE scoring and non-negative Caffeine caching.
     */
    public Map<String, PropertyEmbeddingMatch> findBestMatchesForCriteriaBatch(String rule) {
        if (rule == null || rule.isBlank() || jdbcTemplate == null) return Map.of();
        String canonicalKey = rule.trim().toLowerCase(Locale.ROOT);
        Map<String, PropertyEmbeddingMatch> cached = criteriaBatchCache.getIfPresent(canonicalKey);
        if (cached != null) {
            return cached;
        }
        if (Boolean.TRUE.equals(negativeCriteriaCache.getIfPresent(canonicalKey))) {
            return Map.of();
        }

        float[] queryVec = generateQueryEmbedding(rule.trim());
        if (queryVec == null || queryVec.length != EXPECTED_EMBEDDING_DIMS) {
            negativeCriteriaCache.put(canonicalKey, Boolean.TRUE);
            return Map.of();
        }
        String vecStr = vectorToString(queryVec);
        String lexicalQuery = rule.trim();

        String sql = """
            WITH vec_hits AS (
                SELECT pe.listing_id, pe.chunk_type, pe.chunk_text, pe.image_ref,
                       COALESCE(1.0 - (pe.embedding <=> ?::vector), 0.0) AS vec_sim,
                       COALESCE(ts_rank_cd(pe.chunk_tsv, websearch_to_tsquery('english', ?)), 0.0) AS fts_rank
                FROM property_embeddings pe
                WHERE pe.embedding IS NOT NULL
                ORDER BY pe.embedding <=> ?::vector
                LIMIT 1000
            ),
            fts_hits AS (
                SELECT pe.listing_id, pe.chunk_type, pe.chunk_text, pe.image_ref,
                       COALESCE(1.0 - (pe.embedding <=> ?::vector), 0.0) AS vec_sim,
                       COALESCE(ts_rank_cd(pe.chunk_tsv, websearch_to_tsquery('english', ?)), 0.0) AS fts_rank
                FROM property_embeddings pe
                WHERE pe.embedding IS NOT NULL
                  AND pe.chunk_tsv @@ websearch_to_tsquery('english', ?)
                ORDER BY fts_rank DESC
                LIMIT 1000
            ),
            merged AS (
                SELECT * FROM vec_hits
                UNION ALL
                SELECT * FROM fts_hits
            )
            SELECT DISTINCT ON (m.listing_id)
                   m.listing_id, m.chunk_type, m.chunk_text, m.image_ref,
                   LEAST(1.0, COALESCE(m.vec_sim, 0.0) + 0.08 * LEAST(1.0, COALESCE(m.fts_rank, 0.0) * 2.5)) AS similarity
            FROM merged m
            ORDER BY m.listing_id, similarity DESC
        """;

        try {
            Map<String, PropertyEmbeddingMatch> map = new HashMap<>();
            executeWithHnswScan(() -> {
                jdbcTemplate.query(sql, rs -> {
                    String lid = rs.getString("listing_id");
                    map.put(lid, new PropertyEmbeddingMatch(
                        rs.getDouble("similarity"),
                        rs.getString("chunk_type"),
                        rs.getString("chunk_text"),
                        rs.getString("image_ref")
                    ));
                }, vecStr, lexicalQuery, vecStr, vecStr, lexicalQuery, lexicalQuery);
                return null;
            });

            if (!map.isEmpty()) {
                Map<String, PropertyEmbeddingMatch> frozen = Map.copyOf(map);
                criteriaBatchCache.put(canonicalKey, frozen);
                negativeCriteriaCache.invalidate(canonicalKey);
                return frozen;
            }
            negativeCriteriaCache.put(canonicalKey, Boolean.TRUE);
            return Map.of();
        } catch (Exception e) {
            log.warn("Batch criteria query failed for '{}': {}", lexicalQuery, e.getMessage());
            negativeCriteriaCache.put(canonicalKey, Boolean.TRUE);
            return Map.of();
        }
    }

    public void clearCriteriaBatchCache() {
        criteriaBatchCache.invalidateAll();
        negativeCriteriaCache.invalidateAll();
    }

    /**
     * Synchronizes the OVERVIEW chunk text (and vector embedding if online) in property_embeddings
     * when a property's asking price or price qualifier changes during a delta scrape.
     * Marks chunks stale when Ollama is offline so the next embed pass refreshes them automatically.
     */
    public void markOverviewEmbeddingStale(String listingId) {
        if (listingId == null || listingId.isBlank() || jdbcTemplate == null) {
            return;
        }
        try {
            jdbcTemplate.update(
                "UPDATE property_embeddings SET embedding_stale = TRUE WHERE listing_id = ? AND chunk_type = 'OVERVIEW'",
                listingId
            );
            clearCriteriaBatchCache();
        } catch (Exception e) {
            log.debug("[{}] Failed marking OVERVIEW embedding stale: {}", listingId, e.getMessage());
        }
    }

    public void syncOverviewPriceChange(String listingId, int newPriceGbp, String newQualifier) {
        if (listingId == null || listingId.isBlank() || jdbcTemplate == null) return;
        try {
            List<String> existingTexts = jdbcTemplate.query(
                "SELECT chunk_text FROM property_embeddings WHERE listing_id = ? AND chunk_type = 'OVERVIEW'",
                (rs, rowNum) -> rs.getString("chunk_text"),
                listingId
            );
            if (existingTexts == null || existingTexts.isEmpty()) return;

            String oldText = existingTexts.get(0);
            String safeQual = newQualifier == null ? "" : newQualifier.trim();
            String replacement = "Price: £" + newPriceGbp + " (" + safeQual + ").";
            String updatedText = oldText.replaceAll("Price:\\s*£[0-9,]+\\s*\\([^)]*\\)\\.", Matcher.quoteReplacement(replacement));
            if (updatedText.equals(oldText)) return;

            float[] newVec = null;
            if (isModelOnline()) {
                String docText = applyEmbeddingPrefix(updatedText, embeddingDocumentPrefix);
                newVec = generateEmbedding(docText);
            }
            if (newVec != null && newVec.length == EXPECTED_EMBEDDING_DIMS) {
                jdbcTemplate.update(
                    "UPDATE property_embeddings SET chunk_text = ?, embedding = ?::vector, embedding_stale = FALSE WHERE listing_id = ? AND chunk_type = 'OVERVIEW'",
                    updatedText, vectorToString(newVec), listingId
                );
            } else {
                jdbcTemplate.update(
                    "UPDATE property_embeddings SET chunk_text = ?, embedding_stale = TRUE WHERE listing_id = ? AND chunk_type = 'OVERVIEW'",
                    updatedText, listingId
                );
            }
            clearCriteriaBatchCache();
        } catch (Exception e) {
            log.debug("[{}] Overview embedding price sync skipped: {}", listingId, e.getMessage());
        }
    }

    public float[] generateEmbedding(String text) {
        if (text == null || text.isBlank()) return null;
        List<float[]> res = generateBatchEmbeddings(List.of(text));
        return (res != null && !res.isEmpty()) ? res.get(0) : null;
    }

    public List<float[]> generateBatchEmbeddings(List<String> texts) {
        if (texts == null || texts.isEmpty()) return List.of();
        List<String> sanitized = texts.stream()
                .filter(Objects::nonNull)
                .map(t -> t.replaceAll("[\\r\\n]+", " ").trim())
                .filter(t -> !t.isBlank())
                .map(t -> t.length() > 2000 ? t.substring(0, 2000) : t)
                .toList();
        if (sanitized.isEmpty()) return List.of();
        if (sanitized.size() <= EMBED_SUB_BATCH_SIZE) {
            return ollamaClient.embedBatch(embeddingModel, sanitized);
        }
        List<float[]> combined = new ArrayList<>(sanitized.size());
        for (int i = 0; i < sanitized.size(); i += EMBED_SUB_BATCH_SIZE) {
            int end = Math.min(i + EMBED_SUB_BATCH_SIZE, sanitized.size());
            List<float[]> subVecs = ollamaClient.embedBatch(embeddingModel, sanitized.subList(i, end));
            if (subVecs == null || subVecs.size() != (end - i)) {
                return List.of();
            }
            combined.addAll(subVecs);
        }
        return combined;
    }

    private Set<String> getSupportedPgHnswSettings() {
        Set<String> cached = supportedPgHnswSettings;
        if (cached != null) {
            return cached;
        }
        Set<String> found = Set.of();
        if (jdbcTemplate != null) {
            try {
                List<String> names = jdbcTemplate.queryForList(
                    "SELECT name FROM pg_settings WHERE name IN ('hnsw.iterative_scan', 'hnsw.ef_search')",
                    String.class
                );
                found = names != null ? Set.copyOf(names) : Set.of();
            } catch (Exception e) {
                log.debug("Could not probe pg_settings for pgvector HNSW options: {}", e.getMessage());
                found = Set.of();
            }
        }
        supportedPgHnswSettings = found;
        return found;
    }

    private <T> T executeWithHnswScan(Supplier<T> queryAction) {
        TransactionTemplate roTemplate = this.readOnlyTransactionTemplate != null
            ? this.readOnlyTransactionTemplate
            : this.transactionTemplate;
        if (roTemplate != null) {
            Set<String> supported = getSupportedPgHnswSettings();
            return roTemplate.execute(status -> {
                if (supported.contains("hnsw.iterative_scan")) {
                    jdbcTemplate.execute("SET LOCAL hnsw.iterative_scan = relaxed_order");
                }
                if (supported.contains("hnsw.ef_search")) {
                    jdbcTemplate.execute("SET LOCAL hnsw.ef_search = 200");
                }
                return queryAction.get();
            });
        }
        return queryAction.get();
    }

    public int embedProperty(IndexedPropertyEntity entity) {
        if (entity == null || entity.getListingId() == null || jdbcTemplate == null) return 0;
        String listingId = entity.getListingId();

        List<ChunkRecord> chunks = extractPropertyChunks(entity);
        if (chunks.isEmpty()) {
            log.warn("[{}] embedProperty found 0 chunks to embed for listing '{}'", listingId, entity.getTitle());
            return 0;
        }

        List<String> chunkTexts = chunks.stream()
                .map(c -> applyEmbeddingPrefix(c.chunkText(), embeddingDocumentPrefix))
                .toList();
        List<float[]> embeddings = generateBatchEmbeddings(chunkTexts);

        if (embeddings == null || embeddings.size() != chunks.size()) {
            log.warn("[{}] Generated {} embeddings for {} chunks - embedding count mismatch",
                    listingId, embeddings == null ? 0 : embeddings.size(), chunks.size());
            return 0;
        }

        List<Object[]> batchArgs = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            float[] vec = embeddings.get(i);
            if (vec == null || vec.length != EXPECTED_EMBEDDING_DIMS) {
                log.warn("[{}] Invalid embedding dimension ({}) for chunk {} — aborting write to preserve existing index",
                    listingId, vec == null ? -1 : vec.length, i);
                return 0;
            }
            ChunkRecord chunk = chunks.get(i);
            batchArgs.add(new Object[]{listingId, chunk.chunkType(), chunk.chunkText(), chunk.imageRef(), vectorToString(vec)});
        }

        Object listingLock = embedLocks.computeIfAbsent(listingId, k -> new Object());
        try {
            synchronized (listingLock) {
                Runnable writeAction = () -> {
                    jdbcTemplate.update("DELETE FROM property_embeddings WHERE listing_id = ?", listingId);
                    String sql = "INSERT INTO property_embeddings (listing_id, chunk_type, chunk_text, image_ref, embedding, embedding_stale) VALUES (?, ?, ?, ?, ?::vector, FALSE)";
                    jdbcTemplate.batchUpdate(sql, batchArgs);
                };
                if (transactionTemplate != null) {
                    transactionTemplate.executeWithoutResult(status -> writeAction.run());
                } else {
                    writeAction.run();
                }
            }
            if (!embeddingInProgress.get()) {
                clearCriteriaBatchCache();
            }
            log.info("[{}] Successfully indexed {} vector chunks into pgvector", listingId, chunks.size());
            return chunks.size();
        } catch (Exception e) {
            log.error("[{}] Error inserting embeddings into PostgreSQL: {}", listingId, e.getMessage(), e);
            return 0;
        } finally {
            embedLocks.remove(listingId, listingLock);
        }
    }

    public List<ChunkRecord> extractPropertyChunks(IndexedPropertyEntity entity) {
        List<ChunkRecord> list = new ArrayList<>();

        StringBuilder overview = new StringBuilder();
        overview.append(entity.getTitle() != null ? entity.getTitle() : "Property").append(". ");
        overview.append("Located at: ").append(entity.getAddress()).append(". ");
        overview.append("Bedrooms: ").append(entity.getBedrooms()).append(", Type: ").append(entity.getPropertyType()).append(". ");
        overview.append("Price: £").append(entity.getPriceGbp()).append(" (").append(entity.getPriceQualifier() != null ? entity.getPriceQualifier() : "").append("). ");
        if (entity.getNearestStationName() != null && !entity.getNearestStationName().isBlank()) {
            overview.append("Nearest station: ").append(entity.getNearestStationName())
                    .append(" (~").append(entity.getEstimatedDoorToCentralMins()).append(" mins to Glasgow Central). ");
        }
        list.add(new ChunkRecord("OVERVIEW", overview.toString(), null));

        String llmLog = entity.getLlmResponseLog();
        if (llmLog != null && !llmLog.isBlank()) {
            Matcher m = PHOTO_LOG_PATTERN.matcher(llmLog);
            while (m.find()) {
                String type = m.group(1).toUpperCase(Locale.ROOT);
                String filename = m.group(3).trim();
                String note = m.group(4).trim();

                if (!note.isBlank() && note.length() > 15
                        && !note.toLowerCase(Locale.ROOT).startsWith("inspected property photo:")
                        && !note.toLowerCase(Locale.ROOT).contains("without detailed visual notes")) {
                    String prefix = type.equals("PHOTO") ? "Visual Photo Inspection: " : "Architectural Floorplan Inspection: ";
                    list.add(new ChunkRecord(type, prefix + note, filename));
                }
            }
        }

        String rawDesc = entity.getRawDescription();
        if (rawDesc != null && !rawDesc.isBlank()) {
            String[] paragraphs = rawDesc.split("(\\r?\\n){2,}");
            StringBuilder shortBuf = new StringBuilder();
            for (String p : paragraphs) {
                String cleaned = p.replaceAll("[\\r\\n]+", " ").trim();
                if (cleaned.isEmpty()) {
                    continue;
                }
                String lower = cleaned.toLowerCase(Locale.ROOT);
                // Only skip short purely boilerplate EPC/Council-Tax header/footer lines, never full property paragraphs!
                if (cleaned.length() < 90 && (lower.startsWith("epc") || lower.startsWith("council tax"))) {
                    continue;
                }
                if (cleaned.length() <= 40) {
                    if (shortBuf.length() > 0) {
                        shortBuf.append("; ");
                    }
                    shortBuf.append(cleaned);
                    if (shortBuf.length() >= 350) {
                        list.add(new ChunkRecord("DESCRIPTION", "Key Features: " + shortBuf, null));
                        shortBuf.setLength(0);
                    }
                    continue;
                }
                if (shortBuf.length() >= 15) {
                    list.add(new ChunkRecord("DESCRIPTION", "Key Features: " + shortBuf, null));
                    shortBuf.setLength(0);
                }
                for (String subChunk : splitParagraphIntoSentenceChunks(cleaned, 600)) {
                    list.add(new ChunkRecord("DESCRIPTION", subChunk, null));
                }
            }
            if (shortBuf.length() >= 15) {
                list.add(new ChunkRecord("DESCRIPTION", "Key Features: " + shortBuf, null));
            }
        }

        Set<String> seen = new HashSet<>();
        List<ChunkRecord> deduped = new ArrayList<>();
        for (ChunkRecord c : list) {
            String norm = c.chunkText().toLowerCase(Locale.ROOT).trim();
            if (seen.add(norm)) {
                deduped.add(c);
            }
        }

        return deduped;
    }

    public static List<String> splitParagraphIntoSentenceChunks(String paragraph, int maxChunkChars) {
        if (paragraph == null || paragraph.isBlank()) return List.of();
        if (paragraph.length() <= maxChunkChars) {
            return List.of(paragraph);
        }
        List<String> chunks = new ArrayList<>();
        String[] sentences = paragraph.split("(?<=[.!?])\\s+");
        StringBuilder current = new StringBuilder();
        for (String sentence : sentences) {
            String trimmed = sentence.trim();
            if (trimmed.isEmpty()) continue;
            if (trimmed.length() > maxChunkChars) {
                if (current.length() > 0) {
                    chunks.add(current.toString().trim());
                    current.setLength(0);
                }
                // Word-boundary split for an oversized single sentence
                int pos = 0;
                while (pos < trimmed.length()) {
                    int end = Math.min(trimmed.length(), pos + maxChunkChars);
                    if (end < trimmed.length()) {
                        int lastSpace = trimmed.lastIndexOf(' ', end);
                        if (lastSpace > pos + 60) {
                            end = lastSpace;
                        }
                    }
                    String piece = trimmed.substring(pos, end).trim();
                    if (!piece.isEmpty()) chunks.add(piece);
                    pos = end;
                    while (pos < trimmed.length() && trimmed.charAt(pos) == ' ') pos++;
                }
            } else {
                if (current.length() > 0 && current.length() + 1 + trimmed.length() > maxChunkChars) {
                    chunks.add(current.toString().trim());
                    current.setLength(0);
                }
                if (current.length() > 0) current.append(' ');
                current.append(trimmed);
            }
        }
        if (current.length() > 0) {
            chunks.add(current.toString().trim());
        }
        return chunks;
    }

    public PropertyEmbeddingMatch findBestMatchForProperty(String listingId, String query, float[] precomputedQueryVec) {
        if (jdbcTemplate == null || listingId == null || listingId.isBlank()) return null;
        float[] queryVec = precomputedQueryVec != null ? precomputedQueryVec : generateQueryEmbedding(query);
        if (queryVec == null || queryVec.length != EXPECTED_EMBEDDING_DIMS) return null;

        String vecStr = vectorToString(queryVec);
        String lexicalQuery = (query == null) ? "" : query.trim();
        String sql = """
            SELECT pe.chunk_type, pe.chunk_text, pe.image_ref,
                   LEAST(1.0, COALESCE(1.0 - (pe.embedding <=> ?::vector), 0.0)
                       + 0.08 * LEAST(1.0, COALESCE(ts_rank_cd(pe.chunk_tsv, websearch_to_tsquery('english', ?)), 0.0) * 2.5)) AS similarity
            FROM property_embeddings pe
            WHERE pe.listing_id = ?
              AND pe.embedding IS NOT NULL
            ORDER BY similarity DESC
            LIMIT 1
        """;

        try {
            return jdbcTemplate.query(sql, rs -> {
                if (rs.next()) {
                    return new PropertyEmbeddingMatch(
                            rs.getDouble("similarity"),
                            rs.getString("chunk_type"),
                            rs.getString("chunk_text"),
                            rs.getString("image_ref")
                    );
                }
                return null;
            }, vecStr, lexicalQuery, listingId);
        } catch (Exception e) {
            log.warn("[{}] Error finding best match for property: {}", listingId, e.getMessage());
            return null;
        }
    }

    public List<SemanticSearchResult> semanticSearch(String query, double minSimilarity, int limit) {
        if (jdbcTemplate == null || query == null || query.isBlank()) return List.of();
        float[] queryVec = generateQueryEmbedding(query);
        if (queryVec == null || queryVec.length != EXPECTED_EMBEDDING_DIMS) return List.of();

        String vecStr = vectorToString(queryVec);
        String lexicalQuery = query.trim();
        int maxResults = Math.min(Math.max(1, limit), 50);

        String sql = """
            WITH vec_hits AS (
                SELECT pe.listing_id, pe.chunk_type, pe.chunk_text, pe.image_ref,
                       COALESCE(1.0 - (pe.embedding <=> ?::vector), 0.0) AS vec_sim,
                       COALESCE(ts_rank_cd(pe.chunk_tsv, websearch_to_tsquery('english', ?)), 0.0) AS fts_rank
                FROM property_embeddings pe
                WHERE pe.embedding IS NOT NULL
                ORDER BY pe.embedding <=> ?::vector
                LIMIT 200
            ),
            fts_hits AS (
                SELECT pe.listing_id, pe.chunk_type, pe.chunk_text, pe.image_ref,
                       COALESCE(1.0 - (pe.embedding <=> ?::vector), 0.0) AS vec_sim,
                       COALESCE(ts_rank_cd(pe.chunk_tsv, websearch_to_tsquery('english', ?)), 0.0) AS fts_rank
                FROM property_embeddings pe
                WHERE pe.embedding IS NOT NULL
                  AND pe.chunk_tsv @@ websearch_to_tsquery('english', ?)
                ORDER BY fts_rank DESC
                LIMIT 200
            ),
            merged AS (
                SELECT listing_id, chunk_type, chunk_text, image_ref,
                       LEAST(1.0, COALESCE(vec_sim, 0.0) + 0.08 * LEAST(1.0, COALESCE(fts_rank, 0.0) * 2.5)) AS similarity
                FROM (SELECT * FROM vec_hits UNION ALL SELECT * FROM fts_hits) raw_hits
            ),
            best_per_listing AS (
                SELECT DISTINCT ON (listing_id)
                       listing_id, chunk_type, chunk_text, image_ref, similarity
                FROM merged
                ORDER BY listing_id, similarity DESC
            )
            SELECT b.listing_id, b.chunk_type, b.chunk_text, b.image_ref, b.similarity,
                   ip.title, ip.address, ip.price_gbp, ip.bedrooms, ip.thumbnail_url, ip.rightmove_url,
                   ip.nearest_station_name, ip.estimated_door_to_central_mins
            FROM best_per_listing b
            JOIN indexed_properties ip ON b.listing_id = ip.listing_id
            WHERE b.similarity >= ?
            ORDER BY b.similarity DESC
            LIMIT ?
        """;

        try {
            return executeWithHnswScan(() -> jdbcTemplate.query(sql, (rs, rowNum) -> new SemanticSearchResult(
                    rs.getString("listing_id"),
                    rs.getString("title"),
                    rs.getString("address"),
                    rs.getInt("price_gbp"),
                    rs.getInt("bedrooms"),
                    rs.getString("thumbnail_url"),
                    rs.getString("rightmove_url"),
                    rs.getString("chunk_type"),
                    rs.getString("chunk_text"),
                    rs.getString("image_ref"),
                    rs.getDouble("similarity"),
                    rs.getString("nearest_station_name"),
                    rs.getInt("estimated_door_to_central_mins")
            ), vecStr, lexicalQuery, vecStr, vecStr, lexicalQuery, lexicalQuery, minSimilarity, maxResults));
        } catch (Exception e) {
            log.error("Semantic search failed: {}", e.getMessage(), e);
            return List.of();
        }
    }

    public int embedAllProperties(boolean forceReembed) {
        if (jdbcTemplate == null || propertyRepository == null) return 0;
        if (!embeddingInProgress.compareAndSet(false, true)) {
            log.info("Batch embedding already in progress; ignoring duplicate trigger.");
            return 0;
        }
        try {
            Set<String> freshEmbedded = forceReembed
                ? Set.of()
                : new HashSet<>(jdbcTemplate.queryForList(
                    "SELECT listing_id FROM property_embeddings GROUP BY listing_id HAVING BOOL_AND(embedding_stale = FALSE)", String.class));

            List<String> allIds = propertyRepository.findAllListingIds();
            List<String> targetIds = forceReembed
                ? allIds
                : allIds.stream().filter(id -> !freshEmbedded.contains(id)).toList();

            batchTotal.set(targetIds.size());
            batchProcessed.set(0);
            int count = 0;
            for (String listingId : targetIds) {
                try {
                    IndexedPropertyEntity entity = propertyRepository.findById(listingId).orElse(null);
                    if (entity == null) {
                        continue;
                    }
                    int chunks = embedProperty(entity);
                    if (chunks > 0) count++;
                } finally {
                    batchProcessed.incrementAndGet();
                }
            }
            clearCriteriaBatchCache();
            log.info("Batch embedding complete: processed {} properties", count);
            return count;
        } finally {
            embeddingInProgress.set(false);
        }
    }

    public EmbeddingStats getEmbeddingStats() {
        long totalProps = 0;
        long embeddedProps = 0;
        long totalChunks = 0;
        try {
            if (propertyRepository != null) {
                totalProps = propertyRepository.count();
            }
            if (jdbcTemplate != null) {
                Long emb = jdbcTemplate.queryForObject(
                        "SELECT COUNT(DISTINCT listing_id) FROM property_embeddings",
                        Long.class
                );
                Long chunks = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM property_embeddings",
                        Long.class
                );
                embeddedProps = emb != null ? emb : 0;
                totalChunks = chunks != null ? chunks : 0;
            }
        } catch (Exception e) {
            log.debug("Embedding stats query fallback: {}", e.getMessage());
        }
        return new EmbeddingStats(
                totalProps,
                embeddedProps,
                totalChunks,
                embeddingModel,
                isModelOnline(),
                embeddingInProgress.get(),
                batchProcessed.get(),
                batchTotal.get()
        );
    }

    private String vectorToString(float[] vec) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < vec.length; i++) {
            if (i > 0) sb.append(",");
            sb.append(vec[i]);
        }
        sb.append("]");
        return sb.toString();
    }
}
