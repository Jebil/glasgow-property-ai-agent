package com.glasgow.propertyagent.service.scraping;

import com.glasgow.propertyagent.entity.ScrapeQueueEntity;
import com.glasgow.propertyagent.repository.ScrapeQueueRepository;
import com.glasgow.propertyagent.service.app.PropertyIngestionPipeline;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Coordinates durable PostgreSQL queue persistence and status transitions
 * (QUEUED -> IN_PROGRESS -> COMPLETED / FAILED) for discovered scrape candidates.
 */
@Service
public class ScrapeQueueService {

    private static final Logger log = LoggerFactory.getLogger(ScrapeQueueService.class);

    public record QueueStats(long queued, long inProgress, long completed, long failed) {}

    private final ScrapeQueueRepository repository;
    private final ObjectMapper objectMapper;

    public ScrapeQueueService(ScrapeQueueRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    public int enqueueDiscovered(
            List<PropertyIngestionPipeline.DiscoveredCandidate> discovered,
            String centerLocation,
            double radiusMiles) {
        if (repository == null || discovered == null || discovered.isEmpty()) {
            return 0;
        }
        try {
            List<String> ids = new ArrayList<>(discovered.size());
            for (PropertyIngestionPipeline.DiscoveredCandidate dc : discovered) {
                if (dc != null && dc.item() != null && dc.item().listingId() != null) {
                    ids.add(safeTruncate(dc.item().listingId(), 64));
                }
            }
            if (ids.isEmpty()) {
                return 0;
            }

            Map<String, ScrapeQueueEntity> existingMap = new HashMap<>();
            List<ScrapeQueueEntity> existingRows = repository.findAllById(ids);
            if (existingRows != null) {
                for (ScrapeQueueEntity row : existingRows) {
                    if (row != null && row.getListingId() != null) {
                        existingMap.put(row.getListingId(), row);
                    }
                }
            }

            Instant now = Instant.now();
            String safeCenter = safeTruncate(
                (centerLocation == null || centerLocation.isBlank()) ? "Glasgow Central" : centerLocation.trim(), 128
            );
            List<ScrapeQueueEntity> toSave = new ArrayList<>(discovered.size());

            for (PropertyIngestionPipeline.DiscoveredCandidate dc : discovered) {
                if (dc == null || dc.item() == null || dc.item().listingId() == null) {
                    continue;
                }
                PortalListingCandidate item = dc.item();
                String lid = safeTruncate(item.listingId(), 64);
                String json = objectMapper.writeValueAsString(item);

                ScrapeQueueEntity entity = existingMap.get(lid);
                if (entity == null) {
                    entity = new ScrapeQueueEntity();
                    entity.setListingId(lid);
                    entity.setAttempts(0);
                    entity.setStatus(ScrapeQueueEntity.STATUS_QUEUED);
                    entity.setDiscoveredAt(now);
                } else {
                    String curStatus = entity.getStatus();
                    if (ScrapeQueueEntity.STATUS_FAILED.equals(curStatus)
                            || ScrapeQueueEntity.STATUS_COMPLETED.equals(curStatus)) {
                        entity.setStatus(ScrapeQueueEntity.STATUS_QUEUED);
                        entity.setStartedAt(null);
                        entity.setCompletedAt(null);
                        entity.setLastError(null);
                    } else if (!ScrapeQueueEntity.STATUS_IN_PROGRESS.equals(curStatus)) {
                        entity.setStatus(ScrapeQueueEntity.STATUS_QUEUED);
                    }
                    if (entity.getDiscoveredAt() == null) {
                        entity.setDiscoveredAt(now);
                    }
                }

                entity.setPortal(safeTruncate(item.portal() != null ? item.portal() : "RIGHTMOVE", 32));
                entity.setCorridorName(safeTruncate(dc.corridorName() != null ? dc.corridorName() : "", 128));
                entity.setCorridorIdx(Math.max(1, dc.corridorIdx()));
                entity.setTotalCorridors(Math.max(1, dc.totalCorridors()));
                entity.setHumanPage(Math.max(1, dc.humanPage()));
                entity.setCenterLocation(safeCenter);
                entity.setRadiusMiles(radiusMiles > 0 ? radiusMiles : 15.0);
                entity.setAddress(safeTruncate(item.address(), 255));
                entity.setPriceGbp(Math.max(0, item.priceGbp()));
                entity.setPropertyType(safeTruncate(item.normalizedType(), 64));
                entity.setBedrooms(Math.max(0, item.bedrooms()));
                entity.setCandidateJson(json);
                entity.setUpdatedAt(now);
                toSave.add(entity);
            }

            if (!toSave.isEmpty()) {
                repository.saveAll(toSave);
            }
            return toSave.size();
        } catch (Exception e) {
            log.warn("Failed persisting discovered listings to scrape_queue: {}", e.getMessage(), e);
            return 0;
        }
    }

    public int recoverStaleInProgress() {
        if (repository == null) return 0;
        try {
            return repository.resetStaleInProgressToQueued(Instant.now());
        } catch (Exception e) {
            log.warn("Failed recovering stale IN_PROGRESS scrape_queue entries: {}", e.getMessage());
            return 0;
        }
    }

    public void resetToQueued(String listingId) {
        if (repository == null || listingId == null || listingId.isBlank()) return;
        try {
            repository.resetSingleInProgressToQueued(safeTruncate(listingId, 64), Instant.now());
        } catch (Exception e) {
            log.debug("[{}] Could not reset scrape_queue status back to QUEUED: {}", listingId, e.getMessage());
        }
    }

    public List<ScrapeQueueEntity> loadPendingQueued() {
        if (repository == null) return List.of();
        try {
            List<ScrapeQueueEntity> rows = repository.findByStatusOrderByDiscoveredAtAscListingIdAsc(ScrapeQueueEntity.STATUS_QUEUED);
            return rows != null ? rows : List.of();
        } catch (Exception e) {
            log.warn("Failed loading pending QUEUED entries from scrape_queue: {}", e.getMessage());
            return List.of();
        }
    }

    public PortalListingCandidate deserializeCandidate(ScrapeQueueEntity row) {
        if (row == null || row.getCandidateJson() == null || row.getCandidateJson().isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(row.getCandidateJson(), PortalListingCandidate.class);
        } catch (Exception e) {
            log.warn("[{}] Failed deserializing scrape_queue candidate JSON: {}", row.getListingId(), e.getMessage());
            return null;
        }
    }

    public void markInProgress(String listingId) {
        if (repository == null || listingId == null || listingId.isBlank()) return;
        try {
            repository.markInProgress(safeTruncate(listingId, 64), Instant.now());
        } catch (Exception e) {
            log.debug("[{}] Could not mark scrape_queue entry IN_PROGRESS: {}", listingId, e.getMessage());
        }
    }

    public void markCompleted(String listingId) {
        if (repository == null || listingId == null || listingId.isBlank()) return;
        try {
            repository.markCompleted(safeTruncate(listingId, 64), Instant.now());
        } catch (Exception e) {
            log.debug("[{}] Could not mark scrape_queue entry COMPLETED: {}", listingId, e.getMessage());
        }
    }

    public void markFailed(String listingId, String errorMessage) {
        if (repository == null || listingId == null || listingId.isBlank()) return;
        try {
            String truncatedErr = errorMessage != null && !errorMessage.isBlank()
                ? safeTruncate(errorMessage.trim(), 950)
                : "Processing failed";
            repository.markFailed(safeTruncate(listingId, 64), truncatedErr, Instant.now());
        } catch (Exception e) {
            log.debug("[{}] Could not mark scrape_queue entry FAILED: {}", listingId, e.getMessage());
        }
    }

    public int requeueFailed() {
        if (repository == null) return 0;
        try {
            return repository.requeueAllFailed(Instant.now());
        } catch (Exception e) {
            log.warn("Failed requeuing FAILED scrape_queue entries: {}", e.getMessage());
            return 0;
        }
    }

    public QueueStats getStats() {
        if (repository == null) {
            return new QueueStats(0, 0, 0, 0);
        }
        try {
            long queued = repository.countByStatus(ScrapeQueueEntity.STATUS_QUEUED);
            long inProgress = repository.countByStatus(ScrapeQueueEntity.STATUS_IN_PROGRESS);
            long completed = repository.countByStatus(ScrapeQueueEntity.STATUS_COMPLETED);
            long failed = repository.countByStatus(ScrapeQueueEntity.STATUS_FAILED);
            return new QueueStats(queued, inProgress, completed, failed);
        } catch (Exception e) {
            log.debug("Could not read scrape_queue stats: {}", e.getMessage());
            return new QueueStats(0, 0, 0, 0);
        }
    }

    public void clearAll() {
        if (repository == null) return;
        try {
            repository.deleteAllInBatch();
        } catch (Exception e) {
            log.warn("Failed clearing scrape_queue table: {}", e.getMessage());
        }
    }

    private static String safeTruncate(String val, int maxLen) {
        if (val == null) return null;
        return val.length() <= maxLen ? val : val.substring(0, maxLen);
    }
}
