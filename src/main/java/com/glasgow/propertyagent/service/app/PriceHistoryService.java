package com.glasgow.propertyagent.service.app;

import com.glasgow.propertyagent.entity.PropertyPriceHistoryEntity;
import com.glasgow.propertyagent.model.PriceHistoryEvent;
import com.glasgow.propertyagent.repository.PropertyPriceHistoryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * P3-03: Records and queries chronological asking-price and qualifier history per listing,
 * backed by PostgreSQL {@code property_price_history} with an in-memory fallback for standalone tests.
 */
@Service
public class PriceHistoryService {

    private static final Logger log = LoggerFactory.getLogger(PriceHistoryService.class);

    private final PropertyPriceHistoryRepository repository;
    private final Map<String, List<PriceHistoryEvent>> fallbackMemoryStore = new ConcurrentHashMap<>();

    public PriceHistoryService() {
        this(null);
    }

    @Autowired
    public PriceHistoryService(@Autowired(required = false) PropertyPriceHistoryRepository repository) {
        this.repository = repository;
    }

    public void recordInitialListing(String listingId, int priceGbp, String qualifier, Instant recordedAt) {
        if (listingId == null || listingId.isBlank() || priceGbp <= 0) {
            return;
        }
        List<PriceHistoryEvent> existing = getHistory(listingId);
        if (!existing.isEmpty()) {
            return;
        }
        persistEvent(listingId, priceGbp, null, qualifier, "LISTED", recordedAt != null ? recordedAt : Instant.now());
    }

    public void recordPriceChange(String listingId, int newPriceGbp, int previousPriceGbp, String qualifier, Instant recordedAt) {
        if (listingId == null || listingId.isBlank() || newPriceGbp <= 0) {
            return;
        }
        if (previousPriceGbp > 0 && newPriceGbp == previousPriceGbp) {
            return;
        }
        String eventType = (previousPriceGbp > 0 && newPriceGbp < previousPriceGbp) ? "PRICE_DROP" : "PRICE_INCREASE";
        persistEvent(listingId, newPriceGbp, previousPriceGbp > 0 ? previousPriceGbp : null,
            qualifier, eventType, recordedAt != null ? recordedAt : Instant.now());
    }

    public void recordQualifierChange(String listingId, int currentPriceGbp, String newQualifier, Instant recordedAt) {
        if (listingId == null || listingId.isBlank() || currentPriceGbp <= 0) {
            return;
        }
        persistEvent(listingId, currentPriceGbp, currentPriceGbp, newQualifier, "QUALIFIER_CHANGE",
            recordedAt != null ? recordedAt : Instant.now());
    }

    public List<PriceHistoryEvent> getHistory(String listingId) {
        if (listingId == null || listingId.isBlank()) {
            return List.of();
        }
        if (repository != null) {
            try {
                return repository.findByListingIdOrderByRecordedAtDescIdDesc(listingId).stream()
                    .map(PriceHistoryService::toDto)
                    .toList();
            } catch (Exception e) {
                log.debug("Falling back to in-memory price history for {}: {}", listingId, e.getMessage());
            }
        }
        List<PriceHistoryEvent> list = fallbackMemoryStore.get(listingId);
        return list != null ? List.copyOf(list) : List.of();
    }

    public Map<String, List<PriceHistoryEvent>> getHistoryForListings(Collection<String> listingIds) {
        if (listingIds == null || listingIds.isEmpty()) {
            return Map.of();
        }
        Map<String, List<PriceHistoryEvent>> grouped = new LinkedHashMap<>();
        if (repository != null) {
            try {
                for (PropertyPriceHistoryEntity e : repository.findByListingIdInOrderByRecordedAtDescIdDesc(listingIds)) {
                    grouped.computeIfAbsent(e.getListingId(), k -> new ArrayList<>()).add(toDto(e));
                }
                return grouped;
            } catch (Exception e) {
                log.debug("Batch price history query fallback to memory: {}", e.getMessage());
            }
        }
        for (String id : listingIds) {
            List<PriceHistoryEvent> list = fallbackMemoryStore.get(id);
            if (list != null && !list.isEmpty()) {
                grouped.put(id, List.copyOf(list));
            }
        }
        return grouped;
    }

    public int computePeakPrice(int currentPriceGbp, List<PriceHistoryEvent> events) {
        int peak = Math.max(0, currentPriceGbp);
        if (events != null) {
            for (PriceHistoryEvent ev : events) {
                peak = Math.max(peak, ev.priceGbp());
                if (ev.previousPriceGbp() != null) {
                    peak = Math.max(peak, ev.previousPriceGbp());
                }
            }
        }
        return peak;
    }

    public int computeTotalDropFromPeak(int currentPriceGbp, List<PriceHistoryEvent> events) {
        int peak = computePeakPrice(currentPriceGbp, events);
        return (currentPriceGbp > 0 && peak > currentPriceGbp) ? (peak - currentPriceGbp) : 0;
    }

    public void clearAll() {
        fallbackMemoryStore.clear();
        if (repository != null) {
            try {
                repository.deleteAllInBatch();
            } catch (Exception e) {
                log.debug("Skipping repository deleteAllInBatch on price history clear: {}", e.getMessage());
            }
        }
    }

    private void persistEvent(
            String listingId,
            int priceGbp,
            Integer previousPriceGbp,
            String qualifier,
            String eventType,
            Instant recordedAt) {
        String safeQual = PropertyIngestionPipeline.safeTruncate(qualifier, 64);
        if (repository != null) {
            try {
                PropertyPriceHistoryEntity entity = new PropertyPriceHistoryEntity();
                entity.setListingId(listingId);
                entity.setPriceGbp(priceGbp);
                entity.setPreviousPriceGbp(previousPriceGbp);
                entity.setPriceQualifier(safeQual);
                entity.setEventType(eventType);
                entity.setRecordedAt(recordedAt);
                repository.save(entity);
                return;
            } catch (Exception e) {
                log.debug("Persisting price history event in memory for {}: {}", listingId, e.getMessage());
            }
        }
        int delta = (previousPriceGbp != null && previousPriceGbp > 0) ? (priceGbp - previousPriceGbp) : 0;
        PriceHistoryEvent ev = new PriceHistoryEvent(priceGbp, previousPriceGbp, delta, safeQual, eventType, recordedAt);
        fallbackMemoryStore.compute(listingId, (k, cur) -> {
            List<PriceHistoryEvent> next = new ArrayList<>();
            next.add(ev); // Newest first (matches ORDER BY recorded_at DESC, id DESC)
            if (cur != null) {
                next.addAll(cur);
            }
            return Collections.unmodifiableList(next);
        });
    }

    private static PriceHistoryEvent toDto(PropertyPriceHistoryEntity e) {
        int delta = (e.getPreviousPriceGbp() != null && e.getPreviousPriceGbp() > 0)
            ? (e.getPriceGbp() - e.getPreviousPriceGbp())
            : 0;
        return new PriceHistoryEvent(
            e.getPriceGbp(),
            e.getPreviousPriceGbp(),
            delta,
            e.getPriceQualifier(),
            e.getEventType(),
            e.getRecordedAt()
        );
    }
}
