package com.glasgow.propertyagent.service.app;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.service.ai.OllamaAgentService;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Coordinates grounded public transport dossier assembly and local LLM commute synthesis
 * with bounded Caffeine caching and single-flight request deduplication (REF-07 / SIMP-04).
 */
@Service
public class CommuteAdvisoryService {

    private final StationCommuteService stationService;
    private final OllamaAgentService ollamaAgent;

    private final Cache<String, OllamaAgentService.CommuteResearchReport> commuteReportCache = Caffeine.newBuilder()
        .maximumSize(500)
        .expireAfterWrite(Duration.ofHours(2))
        .build();
    private final ConcurrentHashMap<String, CompletableFuture<OllamaAgentService.CommuteResearchReport>> inFlight =
        new ConcurrentHashMap<>();

    public CommuteAdvisoryService(StationCommuteService stationService, OllamaAgentService ollamaAgent) {
        this.stationService = stationService;
        this.ollamaAgent = ollamaAgent;
    }

    public OllamaAgentService.CommuteResearchReport researchCommute(
            IndexedPropertyEntity entity,
            String targetLocation,
            List<String> transportModes) {
        String target = (targetLocation != null && !targetLocation.isBlank())
            ? targetLocation.trim()
            : "Glasgow Central";
        List<String> modes = (transportModes != null && !transportModes.isEmpty())
            ? transportModes
            : List.of("Train", "Subway", "Bus");

        List<String> normalizedModes = modes.stream()
            .filter(Objects::nonNull)
            .map(m -> m.trim().toLowerCase(Locale.ROOT))
            .filter(m -> !m.isBlank())
            .distinct()
            .sorted()
            .toList();

        String cacheKey = entity.getListingId() + ":" + target.toLowerCase(Locale.ROOT) + ":" + String.join(",", normalizedModes);
        OllamaAgentService.CommuteResearchReport cached = commuteReportCache.getIfPresent(cacheKey);
        if (cached != null) {
            return cached;
        }

        boolean[] isLeader = {false};
        CompletableFuture<OllamaAgentService.CommuteResearchReport> future = inFlight.computeIfAbsent(cacheKey, k -> {
            isLeader[0] = true;
            return new CompletableFuture<>();
        });

        if (!isLeader[0]) {
            try {
                return future.join();
            } catch (CompletionException ce) {
                Throwable cause = ce.getCause();
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                throw new IllegalStateException("Commute advisory lookup failed", cause);
            }
        }

        try {
            OllamaAgentService.CommuteResearchReport rechecked = commuteReportCache.getIfPresent(cacheKey);
            if (rechecked != null) {
                future.complete(rechecked);
                return rechecked;
            }
            String dossier = stationService.buildGroundedCommuteDossier(entity, target, modes);
            OllamaAgentService.CommuteResearchReport report =
                ollamaAgent.researchCommuteWithLlm(entity.getListingId(), target, dossier);
            if (report != null && report.ollamaGenerated()) {
                commuteReportCache.put(cacheKey, report);
            }
            future.complete(report);
            return report;
        } catch (Throwable t) {
            future.completeExceptionally(t);
            throw t;
        } finally {
            inFlight.remove(cacheKey, future);
        }
    }

    public void invalidateAll() {
        commuteReportCache.invalidateAll();
    }
}
