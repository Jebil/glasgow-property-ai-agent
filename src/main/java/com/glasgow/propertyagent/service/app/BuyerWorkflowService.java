package com.glasgow.propertyagent.service.app;

import com.glasgow.propertyagent.entity.UserPropertyCommentEntity;
import com.glasgow.propertyagent.entity.UserPropertyStateEntity;
import com.glasgow.propertyagent.model.BuyerWorkflowState;
import com.glasgow.propertyagent.repository.UserPropertyCommentRepository;
import com.glasgow.propertyagent.repository.UserPropertyStateRepository;
import com.glasgow.propertyagent.security.CurrentUser;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * FEAT-05 & FEAT-06 / Milestone 2: Manages strictly private per-user buyer shortlist, hide/dismiss,
 * viewing status/notes, timestamped comments, and Home Report fields in PostgreSQL.
 */
@Service
public class BuyerWorkflowService {

    private static final Logger log = LoggerFactory.getLogger(BuyerWorkflowService.class);
    private static final Set<String> ALLOWED_VIEWING_STATUSES = Set.of("NONE", "BOOKED", "VISITED", "OFFER_PLACED");

    public record WorkflowUpdateRequest(
        Boolean shortlisted,
        Boolean hidden,
        @Pattern(regexp = "^(?i)(NONE|BOOKED|VISITED|OFFER_PLACED)?$", message = "viewingStatus must be NONE, BOOKED, VISITED, or OFFER_PLACED")
        String viewingStatus,
        @Size(max = 4000, message = "viewingNotes cannot exceed 4000 characters")
        String viewingNotes,
        @Min(0) @Max(20_000_000)
        Integer homeReportValuationGbp,
        @DecimalMin("0.0") @DecimalMax("5000.0")
        Double floorAreaSqm,
        @Pattern(regexp = "^(?i)[A-H]?$", message = "councilTaxBand must be A-H")
        String councilTaxBand
    ) {}

    public record WorkflowSummary(
        long shortlistedCount,
        long hiddenCount,
        long homeReportsCount
    ) {}

    public record PropertyComment(
        Long id,
        String listingId,
        String body,
        Instant createdAt,
        Instant updatedAt
    ) {}

    public record CommentBodyRequest(
        @NotBlank(message = "Comment body is required")
        @Size(max = 4000, message = "Comment cannot exceed 4000 characters")
        String body
    ) {}

    private final UserPropertyStateRepository repository;
    private final UserPropertyCommentRepository commentRepository;
    private final ObjectMapper objectMapper;
    private final Map<String, UserPropertyStateEntity> fallbackMemoryStore = new ConcurrentHashMap<>();
    private final Map<String, List<UserPropertyCommentEntity>> fallbackCommentsStore = new ConcurrentHashMap<>();
    private final AtomicLong fallbackCommentIdSeq = new AtomicLong(1L);

    public BuyerWorkflowService() {
        this(null, null, new ObjectMapper());
    }

    public BuyerWorkflowService(UserPropertyStateRepository repository, ObjectMapper objectMapper) {
        this(repository, null, objectMapper);
    }

    @Autowired
    public BuyerWorkflowService(
            UserPropertyStateRepository repository,
            @Autowired(required = false) UserPropertyCommentRepository commentRepository,
            ObjectMapper objectMapper) {
        this.repository = repository;
        this.commentRepository = commentRepository;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public static String normalizeUserId(String userId) {
        return (userId == null || userId.isBlank()) ? CurrentUser.LOCAL_ADMIN_ID : userId.trim();
    }

    private static String storeKey(String userId, String listingId) {
        return normalizeUserId(userId) + ":" + listingId;
    }

    public List<String> getShortlistedListingIds() {
        return getShortlistedListingIds(CurrentUser.LOCAL_ADMIN_ID);
    }

    public List<String> getShortlistedListingIds(String userId) {
        String uid = normalizeUserId(userId);
        if (repository != null) {
            return repository.findShortlistedListingIds(uid);
        }
        return fallbackMemoryStore.values().stream()
            .filter(e -> uid.equals(e.getUserId()) && e.isShortlisted() && !e.isHidden())
            .map(UserPropertyStateEntity::getListingId)
            .toList();
    }

    public List<String> getHiddenListingIds() {
        return getHiddenListingIds(CurrentUser.LOCAL_ADMIN_ID);
    }

    public List<String> getHiddenListingIds(String userId) {
        String uid = normalizeUserId(userId);
        if (repository != null) {
            return repository.findHiddenListingIds(uid);
        }
        return fallbackMemoryStore.values().stream()
            .filter(e -> uid.equals(e.getUserId()) && e.isHidden())
            .map(UserPropertyStateEntity::getListingId)
            .toList();
    }

    public Map<String, BuyerWorkflowState> loadStatesForListings(Collection<String> listingIds) {
        return loadStatesForListings(CurrentUser.LOCAL_ADMIN_ID, listingIds);
    }

    public Map<String, BuyerWorkflowState> loadStatesForListings(String userId, Collection<String> listingIds) {
        if (listingIds == null || listingIds.isEmpty()) {
            return Map.of();
        }
        String uid = normalizeUserId(userId);
        Map<String, Integer> commentCounts = loadCommentCounts(uid, listingIds);
        Map<String, BuyerWorkflowState> out = new HashMap<>();
        if (repository != null) {
            for (UserPropertyStateEntity e : repository.findAllByUserIdAndListingIdIn(uid, listingIds)) {
                int cCount = commentCounts.getOrDefault(e.getListingId(), 0);
                out.put(e.getListingId(), toDto(e, cCount));
            }
        } else {
            for (String id : listingIds) {
                UserPropertyStateEntity e = fallbackMemoryStore.get(storeKey(uid, id));
                if (e != null) {
                    int cCount = commentCounts.getOrDefault(id, 0);
                    out.put(id, toDto(e, cCount));
                }
            }
        }
        for (Map.Entry<String, Integer> entry : commentCounts.entrySet()) {
            if (entry.getValue() > 0 && !out.containsKey(entry.getKey())) {
                out.put(entry.getKey(), BuyerWorkflowState.empty().withCommentsCount(entry.getValue()));
            }
        }
        return out;
    }

    public BuyerWorkflowState getState(String listingId) {
        return getState(CurrentUser.LOCAL_ADMIN_ID, listingId);
    }

    public BuyerWorkflowState getState(String userId, String listingId) {
        if (listingId == null || listingId.isBlank()) {
            return BuyerWorkflowState.empty();
        }
        String uid = normalizeUserId(userId);
        int commentCount = loadCommentCounts(uid, List.of(listingId)).getOrDefault(listingId, 0);
        UserPropertyStateEntity entity = repository != null
            ? repository.findByUserIdAndListingId(uid, listingId).orElse(null)
            : fallbackMemoryStore.get(storeKey(uid, listingId));
        return entity != null
            ? toDto(entity, commentCount)
            : BuyerWorkflowState.empty().withCommentsCount(commentCount);
    }

    @Transactional
    public BuyerWorkflowState updateWorkflow(String listingId, WorkflowUpdateRequest req) {
        return updateWorkflow(CurrentUser.LOCAL_ADMIN_ID, listingId, req);
    }

    @Transactional
    public BuyerWorkflowState updateWorkflow(String userId, String listingId, WorkflowUpdateRequest req) {
        if (listingId == null || listingId.isBlank() || listingId.length() > 128) {
            throw new IllegalArgumentException("Valid listingId (<= 128 characters) is required");
        }
        if (req == null) {
            throw new IllegalArgumentException("Workflow update body is required");
        }
        String uid = normalizeUserId(userId);

        Boolean effShortlisted = req.shortlisted();
        Boolean effHidden = req.hidden();
        if (Boolean.TRUE.equals(effShortlisted)) {
            effHidden = false;
        } else if (Boolean.TRUE.equals(effHidden)) {
            effShortlisted = false;
        }

        String effViewingStatus = null;
        if (req.viewingStatus() != null && !req.viewingStatus().isBlank()) {
            String upper = req.viewingStatus().trim().toUpperCase(Locale.ROOT);
            if (!ALLOWED_VIEWING_STATUSES.contains(upper)) {
                throw new IllegalArgumentException("Invalid viewingStatus: " + req.viewingStatus());
            }
            effViewingStatus = upper;
        }

        String effTaxBand = null;
        if (req.councilTaxBand() != null) {
            if (!req.councilTaxBand().isBlank()) {
                String upperBand = req.councilTaxBand().trim().toUpperCase(Locale.ROOT);
                if (!upperBand.matches("^[A-H]$")) {
                    throw new IllegalArgumentException("Invalid councilTaxBand (must be A-H): " + req.councilTaxBand());
                }
                effTaxBand = upperBand;
            }
        }

        Integer effHrVal = req.homeReportValuationGbp() != null
            ? (req.homeReportValuationGbp() > 0 ? req.homeReportValuationGbp() : null)
            : null;
        Double effFloorSqm = req.floorAreaSqm() != null
            ? (req.floorAreaSqm() > 0 ? req.floorAreaSqm() : null)
            : null;
        Instant now = Instant.now();
        int commentCount = loadCommentCounts(uid, List.of(listingId)).getOrDefault(listingId, 0);

        if (repository != null) {
            int affected = repository.upsertWorkflowStateAtomic(
                uid,
                listingId,
                effShortlisted,
                effHidden,
                effViewingStatus,
                req.viewingNotes() != null,
                req.viewingNotes(),
                req.homeReportValuationGbp() != null,
                effHrVal,
                req.floorAreaSqm() != null,
                effFloorSqm,
                req.councilTaxBand() != null,
                effTaxBand,
                now
            );
            if (affected > 0) {
                return repository.findByUserIdAndListingId(uid, listingId)
                    .map(e -> toDto(e, commentCount))
                    .orElse(BuyerWorkflowState.empty().withCommentsCount(commentCount));
            }
        }

        UserPropertyStateEntity entity = findOrCreate(uid, listingId);
        if (effShortlisted != null) entity.setShortlisted(effShortlisted);
        if (effHidden != null) entity.setHidden(effHidden);
        if (effViewingStatus != null) entity.setViewingStatus(effViewingStatus);
        if (req.viewingNotes() != null) entity.setViewingNotes(req.viewingNotes());
        if (req.homeReportValuationGbp() != null) entity.setHomeReportValuationGbp(effHrVal);
        if (req.floorAreaSqm() != null) entity.setFloorAreaSqm(effFloorSqm);
        if (req.councilTaxBand() != null) entity.setCouncilTaxBand(effTaxBand);
        entity.setUpdatedAt(now);
        return toDto(saveEntity(entity), commentCount);
    }

    @Transactional
    public BuyerWorkflowState saveHomeReportAnalysis(
            String listingId,
            HomeReportAnalyzerService.HomeReportAnalysis analysis) {
        return saveHomeReportAnalysis(CurrentUser.LOCAL_ADMIN_ID, listingId, analysis);
    }

    @Transactional
    public BuyerWorkflowState saveHomeReportAnalysis(
            String userId,
            String listingId,
            HomeReportAnalyzerService.HomeReportAnalysis analysis) {
        if (listingId == null || listingId.isBlank() || listingId.length() > 128) {
            throw new IllegalArgumentException("Invalid listingId for Home Report analysis.");
        }
        String uid = normalizeUserId(userId);
        String warningsJson;
        try {
            warningsJson = objectMapper.writeValueAsString(
                analysis.repairWarnings() != null ? analysis.repairWarnings() : List.of()
            );
        } catch (Exception e) {
            log.debug("Failed serializing Home Report repair warnings for {}: {}", listingId, e.getMessage());
            warningsJson = "[]";
        }
        Instant now = Instant.now();
        int commentCount = loadCommentCounts(uid, List.of(listingId)).getOrDefault(listingId, 0);

        if (repository != null) {
            repository.upsertHomeReportAnalysisAtomic(
                uid,
                listingId,
                analysis.homeReportValuationGbp(),
                analysis.floorAreaSqm(),
                analysis.councilTaxBand(),
                analysis.energyBand(),
                analysis.category1Count(),
                analysis.category2Count(),
                analysis.category3Count(),
                warningsJson,
                analysis.summary(),
                now
            );
            return toDto(findOrCreate(uid, listingId), commentCount);
        }

        UserPropertyStateEntity entity = findOrCreate(uid, listingId);
        if (analysis.homeReportValuationGbp() != null) {
            entity.setHomeReportValuationGbp(analysis.homeReportValuationGbp());
        }
        if (analysis.floorAreaSqm() != null) {
            entity.setFloorAreaSqm(analysis.floorAreaSqm());
        }
        if (analysis.councilTaxBand() != null) {
            entity.setCouncilTaxBand(analysis.councilTaxBand());
        }
        if (analysis.energyBand() != null) {
            entity.setHrEnergyBand(analysis.energyBand());
        }
        entity.setHrCategory1Count(analysis.category1Count());
        entity.setHrCategory2Count(analysis.category2Count());
        entity.setHrCategory3Count(analysis.category3Count());
        entity.setHrRepairWarningsJson(warningsJson);
        entity.setHrSummary(analysis.summary());
        entity.setUpdatedAt(now);
        return toDto(saveEntity(entity), commentCount);
    }

    public WorkflowSummary getSummary() {
        return getSummary(CurrentUser.LOCAL_ADMIN_ID);
    }

    public WorkflowSummary getSummary(String userId) {
        String uid = normalizeUserId(userId);
        if (repository != null) {
            UserPropertyStateRepository.WorkflowSummaryProjection counts = repository.fetchWorkflowSummaryCounts(uid);
            if (counts != null) {
                return new WorkflowSummary(
                    counts.getShortlistedCount(),
                    counts.getHiddenCount(),
                    counts.getHomeReportCount()
                );
            }
            return new WorkflowSummary(0L, 0L, 0L);
        }
        long shortlisted = fallbackMemoryStore.values().stream()
            .filter(e -> uid.equals(e.getUserId()) && e.isShortlisted() && !e.isHidden()).count();
        long hidden = fallbackMemoryStore.values().stream()
            .filter(e -> uid.equals(e.getUserId()) && e.isHidden()).count();
        long hr = fallbackMemoryStore.values().stream()
            .filter(e -> uid.equals(e.getUserId()) && e.getHomeReportValuationGbp() != null).count();
        return new WorkflowSummary(shortlisted, hidden, hr);
    }

    // ------------------------------------------------------------------ private comments CRUD

    public List<PropertyComment> listComments(String userId, String listingId) {
        validateListingId(listingId);
        String uid = normalizeUserId(userId);
        if (commentRepository != null) {
            return commentRepository.findByUserIdAndListingIdOrderByCreatedAtDescIdDesc(uid, listingId)
                .stream()
                .map(BuyerWorkflowService::toCommentDto)
                .toList();
        }
        List<UserPropertyCommentEntity> list = fallbackCommentsStore.getOrDefault(storeKey(uid, listingId), List.of());
        synchronized (list) {
            return list.stream()
                .sorted(Comparator.comparing(UserPropertyCommentEntity::getCreatedAt).reversed()
                    .thenComparing(Comparator.comparing(UserPropertyCommentEntity::getId).reversed()))
                .map(BuyerWorkflowService::toCommentDto)
                .toList();
        }
    }

    @Transactional
    public PropertyComment addComment(String userId, String listingId, String rawBody) {
        validateListingId(listingId);
        String body = validateCommentBody(rawBody);
        String uid = normalizeUserId(userId);
        Instant now = Instant.now();

        UserPropertyCommentEntity entity = new UserPropertyCommentEntity();
        entity.setUserId(uid);
        entity.setListingId(listingId);
        entity.setBody(body);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);

        if (commentRepository != null) {
            return toCommentDto(commentRepository.save(entity));
        }

        entity.setId(fallbackCommentIdSeq.getAndIncrement());
        List<UserPropertyCommentEntity> list = fallbackCommentsStore.computeIfAbsent(
            storeKey(uid, listingId), k -> Collections.synchronizedList(new ArrayList<>())
        );
        list.add(entity);
        return toCommentDto(entity);
    }

    @Transactional
    public Optional<PropertyComment> updateComment(String userId, String listingId, Long commentId, String rawBody) {
        validateListingId(listingId);
        if (commentId == null || commentId <= 0) {
            return Optional.empty();
        }
        String body = validateCommentBody(rawBody);
        String uid = normalizeUserId(userId);
        Instant now = Instant.now();

        if (commentRepository != null) {
            Optional<UserPropertyCommentEntity> found = commentRepository.findByIdAndUserIdAndListingId(commentId, uid, listingId);
            if (found.isEmpty()) {
                return Optional.empty();
            }
            UserPropertyCommentEntity entity = found.get();
            entity.setBody(body);
            entity.setUpdatedAt(now);
            return Optional.of(toCommentDto(commentRepository.save(entity)));
        }

        List<UserPropertyCommentEntity> list = fallbackCommentsStore.get(storeKey(uid, listingId));
        if (list == null) {
            return Optional.empty();
        }
        synchronized (list) {
            for (UserPropertyCommentEntity entity : list) {
                if (commentId.equals(entity.getId()) && uid.equals(entity.getUserId())) {
                    entity.setBody(body);
                    entity.setUpdatedAt(now);
                    return Optional.of(toCommentDto(entity));
                }
            }
        }
        return Optional.empty();
    }

    @Transactional
    public boolean deleteComment(String userId, String listingId, Long commentId) {
        validateListingId(listingId);
        if (commentId == null || commentId <= 0) {
            return false;
        }
        String uid = normalizeUserId(userId);

        if (commentRepository != null) {
            Optional<UserPropertyCommentEntity> found = commentRepository.findByIdAndUserIdAndListingId(commentId, uid, listingId);
            if (found.isEmpty()) {
                return false;
            }
            commentRepository.delete(found.get());
            return true;
        }

        List<UserPropertyCommentEntity> list = fallbackCommentsStore.get(storeKey(uid, listingId));
        if (list == null) {
            return false;
        }
        synchronized (list) {
            return list.removeIf(e -> commentId.equals(e.getId()) && uid.equals(e.getUserId()));
        }
    }

    private Map<String, Integer> loadCommentCounts(String uid, Collection<String> listingIds) {
        if (listingIds == null || listingIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Integer> counts = new HashMap<>();
        if (commentRepository != null) {
            for (UserPropertyCommentRepository.CommentCountProjection row :
                    commentRepository.countByUserIdAndListingIdIn(uid, listingIds)) {
                counts.put(row.getListingId(), (int) Math.min(Integer.MAX_VALUE, row.getCommentCount()));
            }
            return counts;
        }
        for (String id : listingIds) {
            List<UserPropertyCommentEntity> list = fallbackCommentsStore.get(storeKey(uid, id));
            if (list != null && !list.isEmpty()) {
                counts.put(id, list.size());
            }
        }
        return counts;
    }

    private static void validateListingId(String listingId) {
        if (listingId == null || listingId.isBlank() || listingId.length() > 128) {
            throw new IllegalArgumentException("Valid listingId (<= 128 characters) is required");
        }
    }

    private static String validateCommentBody(String rawBody) {
        String body = rawBody == null ? "" : rawBody.trim();
        if (body.isEmpty()) {
            throw new IllegalArgumentException("Comment body cannot be empty");
        }
        if (body.length() > 4000) {
            throw new IllegalArgumentException("Comment cannot exceed 4000 characters");
        }
        return body;
    }

    private static PropertyComment toCommentDto(UserPropertyCommentEntity e) {
        return new PropertyComment(e.getId(), e.getListingId(), e.getBody(), e.getCreatedAt(), e.getUpdatedAt());
    }

    private UserPropertyStateEntity findOrCreate(String uid, String listingId) {
        if (repository != null) {
            return repository.findByUserIdAndListingId(uid, listingId).orElseGet(() -> {
                UserPropertyStateEntity fresh = new UserPropertyStateEntity();
                fresh.setUserId(uid);
                fresh.setListingId(listingId);
                return fresh;
            });
        }
        return fallbackMemoryStore.computeIfAbsent(storeKey(uid, listingId), k -> {
            UserPropertyStateEntity fresh = new UserPropertyStateEntity();
            fresh.setUserId(uid);
            fresh.setListingId(listingId);
            return fresh;
        });
    }

    private UserPropertyStateEntity saveEntity(UserPropertyStateEntity entity) {
        if (repository != null) {
            return repository.save(entity);
        }
        fallbackMemoryStore.put(storeKey(entity.getUserId(), entity.getListingId()), entity);
        return entity;
    }

    private BuyerWorkflowState toDto(UserPropertyStateEntity e, int commentsCount) {
        List<String> warnings = List.of();
        if (e.getHrRepairWarningsJson() != null && !e.getHrRepairWarningsJson().isBlank()) {
            try {
                warnings = objectMapper.readValue(e.getHrRepairWarningsJson(), new TypeReference<List<String>>() {});
            } catch (Exception ex) {
                log.debug("Failed parsing HR repair warnings JSON for {}: {}", e.getListingId(), ex.getMessage());
            }
        }
        return new BuyerWorkflowState(
            e.isShortlisted(),
            e.isHidden(),
            e.getViewingStatus() != null ? e.getViewingStatus() : "NONE",
            e.getViewingNotes() != null ? e.getViewingNotes() : "",
            e.getHomeReportValuationGbp(),
            e.getFloorAreaSqm(),
            e.getCouncilTaxBand(),
            e.getHrEnergyBand(),
            e.getHrCategory1Count(),
            e.getHrCategory2Count(),
            e.getHrCategory3Count(),
            warnings,
            e.getHrSummary(),
            Math.max(0, commentsCount)
        );
    }
}
