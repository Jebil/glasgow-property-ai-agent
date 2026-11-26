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

/**
 * Coordinates grounded public transport dossier assembly and local LLM commute synthesis
 * with bounded Caffeine caching (REF-07 / SIMP-04).
 */
@Service
public class CommuteAdvisoryService {

    private final StationCommuteService stationService;
    private final OllamaAgentService ollamaAgent;

    private final Cache<String, OllamaAgentService.CommuteResearchReport> commuteReportCache = Caffeine.newBuilder()
        .maximumSize(500)
        .expireAfterWrite(Duration.ofHours(2))
        .build();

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

        String dossier = stationService.buildGroundedCommuteDossier(entity, target, modes);
        OllamaAgentService.CommuteResearchReport report =
            ollamaAgent.researchCommuteWithLlm(entity.getListingId(), target, dossier);
        if (report != null && report.ollamaGenerated()) {
            commuteReportCache.put(cacheKey, report);
        }
        return report;
    }

    public void invalidateAll() {
        commuteReportCache.invalidateAll();
    }
}
