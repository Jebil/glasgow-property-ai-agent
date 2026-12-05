package com.glasgow.propertyagent.service.app;

import com.glasgow.propertyagent.entity.UserPropertyStateEntity;
import com.glasgow.propertyagent.model.BuyerWorkflowState;
import com.glasgow.propertyagent.repository.UserPropertyStateRepository;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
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

/**
 * FEAT-05 & FEAT-06 / B4-11: Manages persistent buyer shortlist, hide/dismiss, viewing status/notes,
 * and inspected Home Report fields in PostgreSQL with validated DTOs and atomic upsert support.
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

    private final UserPropertyStateRepository repository;
    private final ObjectMapper objectMapper;
    private final Map<String, UserPropertyStateEntity> fallbackMemoryStore = new ConcurrentHashMap<>();

    public BuyerWorkflowService() {
        this(null, new ObjectMapper());
    }

    @Autowired
    public BuyerWorkflowService(UserPropertyStateRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public List<String> getShortlistedListingIds() {
        if (repository != null) {
            return repository.findShortlistedListingIds();
        }
        return fallbackMemoryStore.values().stream()
            .filter(e -> e.isShortlisted() && !e.isHidden())
            .map(UserPropertyStateEntity::getListingId)
            .toList();
    }

    public List<String> getHiddenListingIds() {
        if (repository != null) {
            return repository.findHiddenListingIds();
        }
        return fallbackMemoryStore.values().stream()
            .filter(UserPropertyStateEntity::isHidden)
            .map(UserPropertyStateEntity::getListingId)
            .toList();
    }

    public Map<String, BuyerWorkflowState> loadStatesForListings(Collection<String> listingIds) {
        if (listingIds == null || listingIds.isEmpty()) {
            return Map.of();
        }
        Map<String, BuyerWorkflowState> out = new HashMap<>();
        if (repository != null) {
            for (UserPropertyStateEntity e : repository.findAllByListingIdIn(listingIds)) {
                out.put(e.getListingId(), toDto(e));
            }
        } else {
            for (String id : listingIds) {
                UserPropertyStateEntity e = fallbackMemoryStore.get(id);
                if (e != null) {
                    out.put(id, toDto(e));
                }
            }
        }
        return out;
    }

    public BuyerWorkflowState getState(String listingId) {
        if (listingId == null || listingId.isBlank()) {
            return BuyerWorkflowState.empty();
        }
        UserPropertyStateEntity entity = repository != null
            ? repository.findById(listingId).orElse(null)
            : fallbackMemoryStore.get(listingId);
        return entity != null ? toDto(entity) : BuyerWorkflowState.empty();
    }

    @Transactional
    public BuyerWorkflowState updateWorkflow(String listingId, WorkflowUpdateRequest req) {
        if (listingId == null || listingId.isBlank() || listingId.length() > 128) {
            throw new IllegalArgumentException("Valid listingId (<= 128 characters) is required");
        }
        if (req == null) {
            throw new IllegalArgumentException("Workflow update body is required");
        }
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

        if (repository != null) {
            int affected = repository.upsertWorkflowStateAtomic(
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
                return repository.findById(listingId).map(this::toDto).orElse(BuyerWorkflowState.empty());
            }
        }

        UserPropertyStateEntity entity = findOrCreate(listingId);
        if (effShortlisted != null) entity.setShortlisted(effShortlisted);
        if (effHidden != null) entity.setHidden(effHidden);
        if (effViewingStatus != null) entity.setViewingStatus(effViewingStatus);
        if (req.viewingNotes() != null) entity.setViewingNotes(req.viewingNotes());
        if (req.homeReportValuationGbp() != null) entity.setHomeReportValuationGbp(effHrVal);
        if (req.floorAreaSqm() != null) entity.setFloorAreaSqm(effFloorSqm);
        if (req.councilTaxBand() != null) entity.setCouncilTaxBand(effTaxBand);
        entity.setUpdatedAt(now);
        return toDto(saveEntity(entity));
    }

    @Transactional
    public BuyerWorkflowState saveHomeReportAnalysis(
            String listingId,
            HomeReportAnalyzerService.HomeReportAnalysis analysis) {
        if (listingId == null || listingId.isBlank() || listingId.length() > 128) {
            throw new IllegalArgumentException("Invalid listingId for Home Report analysis.");
        }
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
        if (repository != null) {
            repository.upsertHomeReportAnalysisAtomic(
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
            return toDto(findOrCreate(listingId));
        }

        UserPropertyStateEntity entity = findOrCreate(listingId);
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
        return toDto(saveEntity(entity));
    }

    public WorkflowSummary getSummary() {
        if (repository != null) {
            UserPropertyStateRepository.WorkflowSummaryProjection counts = repository.fetchWorkflowSummaryCounts();
            if (counts != null) {
                return new WorkflowSummary(
                    counts.getShortlistedCount(),
                    counts.getHiddenCount(),
                    counts.getHomeReportCount()
                );
            }
            return new WorkflowSummary(0L, 0L, 0L);
        }
        long shortlisted = fallbackMemoryStore.values().stream().filter(e -> e.isShortlisted() && !e.isHidden()).count();
        long hidden = fallbackMemoryStore.values().stream().filter(UserPropertyStateEntity::isHidden).count();
        long hr = fallbackMemoryStore.values().stream().filter(e -> e.getHomeReportValuationGbp() != null).count();
        return new WorkflowSummary(shortlisted, hidden, hr);
    }

    private UserPropertyStateEntity findOrCreate(String listingId) {
        if (repository != null) {
            return repository.findById(listingId).orElseGet(() -> {
                UserPropertyStateEntity fresh = new UserPropertyStateEntity();
                fresh.setListingId(listingId);
                return fresh;
            });
        }
        return fallbackMemoryStore.computeIfAbsent(listingId, id -> {
            UserPropertyStateEntity fresh = new UserPropertyStateEntity();
            fresh.setListingId(id);
            return fresh;
        });
    }

    private UserPropertyStateEntity saveEntity(UserPropertyStateEntity entity) {
        if (repository != null) {
            return repository.save(entity);
        }
        fallbackMemoryStore.put(entity.getListingId(), entity);
        return entity;
    }

    private BuyerWorkflowState toDto(UserPropertyStateEntity e) {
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
            e.getHrSummary()
        );
    }
}
