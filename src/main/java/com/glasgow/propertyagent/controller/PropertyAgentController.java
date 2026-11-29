package com.glasgow.propertyagent.controller;

import com.glasgow.propertyagent.service.app.StationCommuteService;
import com.glasgow.propertyagent.service.ai.PropertyEmbeddingService;
import com.glasgow.propertyagent.service.schedule.PropertyDailyFetchScheduler;
import com.glasgow.propertyagent.service.scraping.RightmoveScraperService;
import com.glasgow.propertyagent.service.app.HomeReportAnalyzerService;
import com.glasgow.propertyagent.service.app.GlasgowSchoolAndAreaService;
import com.glasgow.propertyagent.service.app.PropertyMetadataCache;
import com.glasgow.propertyagent.service.app.BuyerWorkflowService;
import com.glasgow.propertyagent.service.ai.OllamaAgentService;

import com.glasgow.propertyagent.service.app.CommuteAdvisoryService;
import com.glasgow.propertyagent.service.app.PriceHistoryService;
import com.glasgow.propertyagent.service.app.UkPostcodeGeocodingClient;
import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.model.BuyerWorkflowState;
import com.glasgow.propertyagent.model.ExtractedPropertyMetadata;
import com.glasgow.propertyagent.model.PriceHistoryEvent;
import com.glasgow.propertyagent.model.RankedPropertyResponse;
import com.glasgow.propertyagent.model.SearchFilterRequest;
import com.glasgow.propertyagent.model.StationProfile;
import com.glasgow.propertyagent.repository.IndexedPropertyRepository;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.ObjectMapper;

import java.beans.PropertyDescriptor;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/properties")
public class PropertyAgentController {

    private static final Logger log = LoggerFactory.getLogger(PropertyAgentController.class);

    /**
     * REF-04: Declarative RowMapper replacing 60+ lines of manual ResultSet extraction,
     * with safe primitive defaults and PostgreSQL TIMESTAMPTZ -> java.time.Instant conversion.
     */
    public static final RowMapper<IndexedPropertyEntity> CANDIDATE_ROW_MAPPER = createCandidateRowMapper();

    private static RowMapper<IndexedPropertyEntity> createCandidateRowMapper() {
        BeanPropertyRowMapper<IndexedPropertyEntity> mapper = new BeanPropertyRowMapper<>(IndexedPropertyEntity.class) {
            @Override
            protected Object getColumnValue(ResultSet rs, int index, PropertyDescriptor pd) throws SQLException {
                if (pd.getPropertyType() == Instant.class) {
                    Timestamp ts = rs.getTimestamp(index);
                    return ts != null ? ts.toInstant() : null;
                }
                return super.getColumnValue(rs, index, pd);
            }
        };
        mapper.setPrimitivesDefaultedForNullValue(true);
        return mapper;
    }

    private final IndexedPropertyRepository repository;
    private final StationCommuteService stationService;
    private final OllamaAgentService ollamaAgent;
    private final RightmoveScraperService scraperService;
    private final PropertyEmbeddingService embeddingService;
    private final PropertyMetadataCache metadataCache;
    private final BuyerWorkflowService buyerWorkflowService;
    private final HomeReportAnalyzerService homeReportAnalyzerService;
    private final GlasgowSchoolAndAreaService schoolAndAreaService;
    private final CommuteAdvisoryService commuteAdvisoryService;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;
    private final JdbcClient jdbcClient;

    // REF-05: Event-driven SSE subscriber pool (zero idle background timer polling)
    private final Set<SseEmitter> sseEmitters = ConcurrentHashMap.newKeySet();

    private PropertyDailyFetchScheduler scheduler;
    private volatile UkPostcodeGeocodingClient postcodeGeocodingClient;
    private volatile PriceHistoryService priceHistoryService;

    @Autowired(required = false)
    public void setDailyFetchScheduler(PropertyDailyFetchScheduler scheduler) {
        this.scheduler = scheduler;
    }

    @Autowired(required = false)
    public void setPostcodeGeocodingClient(UkPostcodeGeocodingClient postcodeGeocodingClient) {
        this.postcodeGeocodingClient = postcodeGeocodingClient;
    }

    @Autowired(required = false)
    public void setPriceHistoryService(PriceHistoryService priceHistoryService) {
        this.priceHistoryService = priceHistoryService;
    }

    public PropertyAgentController(
            IndexedPropertyRepository repository,
            StationCommuteService stationService,
            OllamaAgentService ollamaAgent,
            RightmoveScraperService scraperService,
            PropertyEmbeddingService embeddingService,
            PropertyMetadataCache metadataCache,
            ObjectMapper objectMapper,
            JdbcTemplate jdbcTemplate) {
        this(
            repository, stationService, ollamaAgent, scraperService, embeddingService,
            metadataCache, new BuyerWorkflowService(), new HomeReportAnalyzerService(),
            new GlasgowSchoolAndAreaService(objectMapper),
            new CommuteAdvisoryService(stationService, ollamaAgent),
            objectMapper, jdbcTemplate
        );
    }

    public PropertyAgentController(
            IndexedPropertyRepository repository,
            StationCommuteService stationService,
            OllamaAgentService ollamaAgent,
            RightmoveScraperService scraperService,
            PropertyEmbeddingService embeddingService,
            PropertyMetadataCache metadataCache,
            BuyerWorkflowService buyerWorkflowService,
            HomeReportAnalyzerService homeReportAnalyzerService,
            GlasgowSchoolAndAreaService schoolAndAreaService,
            ObjectMapper objectMapper,
            JdbcTemplate jdbcTemplate) {
        this(
            repository, stationService, ollamaAgent, scraperService, embeddingService,
            metadataCache, buyerWorkflowService, homeReportAnalyzerService,
            schoolAndAreaService, new CommuteAdvisoryService(stationService, ollamaAgent),
            objectMapper, jdbcTemplate
        );
    }

    @Autowired
    public PropertyAgentController(
            IndexedPropertyRepository repository,
            StationCommuteService stationService,
            OllamaAgentService ollamaAgent,
            RightmoveScraperService scraperService,
            PropertyEmbeddingService embeddingService,
            PropertyMetadataCache metadataCache,
            BuyerWorkflowService buyerWorkflowService,
            HomeReportAnalyzerService homeReportAnalyzerService,
            GlasgowSchoolAndAreaService schoolAndAreaService,
            CommuteAdvisoryService commuteAdvisoryService,
            ObjectMapper objectMapper,
            JdbcTemplate jdbcTemplate) {
        this.repository = repository;
        this.stationService = stationService;
        this.ollamaAgent = ollamaAgent;
        this.scraperService = scraperService;
        this.embeddingService = embeddingService;
        this.metadataCache = metadataCache != null ? metadataCache : new PropertyMetadataCache();
        this.buyerWorkflowService = buyerWorkflowService != null ? buyerWorkflowService : new BuyerWorkflowService();
        this.homeReportAnalyzerService = homeReportAnalyzerService != null ? homeReportAnalyzerService : new HomeReportAnalyzerService();
        this.schoolAndAreaService = schoolAndAreaService != null ? schoolAndAreaService : new GlasgowSchoolAndAreaService(objectMapper);
        this.commuteAdvisoryService = commuteAdvisoryService != null
            ? commuteAdvisoryService
            : new CommuteAdvisoryService(stationService, ollamaAgent);
        this.objectMapper = objectMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.jdbcClient = jdbcTemplate != null ? JdbcClient.create(jdbcTemplate) : null;
        if (this.scraperService != null) {
            this.scraperService.subscribeStatusUpdates(this::broadcastStatusSnapshot);
        }
    }

    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void runStartupStationAndBusUpgrade() {
        boolean hasLock = scraperService != null;
        if (hasLock && !scraperService.tryAcquireMaintenanceLock()) {
            log.info("Skipping startup station/bus upgrade because another background job holds the maintenance lock.");
            return;
        }
        try {
            Thread.ofVirtual().name("startup-station-bus-upgrade").start(() -> {
                try {
                    double[] centralCoords = stationService.resolveCenterCoordinates("Glasgow Central");
                    List<String> stationUpdatedIds = new ArrayList<>();
                    List<IndexedPropertyRepository.StationUpgradeProjection> projections = repository.findAllStationUpgradeProjections();
                    int upgraded = 0;
                    for (IndexedPropertyRepository.StationUpgradeProjection p : projections) {
                        if (p.getLatitude() == null || p.getLongitude() == null || p.getLatitude() == 0.0 || p.getLongitude() == 0.0) {
                            continue;
                        }
                        boolean changed = false;
                        StationCommuteService.NearestStationMatch match =
                            stationService.resolveNearestStation(p.getLatitude(), p.getLongitude(), p.getAddress());
                        StationProfile st = match.station();
                        int doorToCentral = stationService.evaluateSingleStationTrainOption(
                            st,
                            match.distanceToStationMiles(),
                            new double[]{p.getLatitude(), p.getLongitude()},
                            "Glasgow Central",
                            "glasgow central",
                            centralCoords
                        ).doorToTargetMins();
                        if (!Objects.equals(p.getNearestStationName(), st.stationName())
                                || Math.abs(p.getDistanceToStationMiles() - match.distanceToStationMiles()) > 0.05
                                || p.isStationFreeParking() != st.freeParkAndRide()
                                || !Objects.equals(p.getStationAccessibilityCategory(), st.accessibilityCategory())
                                || p.getFastestTrainMins() != st.fastestTrainToGlasgowCentralMins()
                                || p.getEstimatedDoorToCentralMins() != doorToCentral) {
                            repository.updateStationFields(
                                p.getListingId(),
                                st.stationName(),
                                match.distanceToStationMiles(),
                                st.fastestTrainToGlasgowCentralMins(),
                                doorToCentral,
                                st.freeParkAndRide(),
                                st.accessibilityCategory()
                            );
                            stationUpdatedIds.add(p.getListingId());
                            changed = true;
                        }
                        if (p.getNearestBusStopName() == null || p.getNearestBusStopName().isBlank()) {
                            IndexedPropertyEntity stub = new IndexedPropertyEntity();
                            stub.setListingId(p.getListingId());
                            stub.setAddress(p.getAddress());
                            stub.setLatitude(p.getLatitude());
                            stub.setLongitude(p.getLongitude());
                            stub.setDistanceFromGlasgowCentralMiles(p.getDistanceFromGlasgowCentralMiles());
                            stub.setNearestStationName(st.stationName());
                            stationService.resolveAndPopulateBusInfo(stub);
                            if (stub.getNearestBusStopName() != null && !stub.getNearestBusStopName().isBlank()) {
                                repository.updateBusFields(
                                    p.getListingId(),
                                    stub.getNearestBusStopName(),
                                    stub.getDistanceToBusStopMiles(),
                                    stub.getWalkToBusStopMins(),
                                    stub.getBusFrequencyPeakPerHour(),
                                    stub.getBusRouteRefs(),
                                    stub.getBusPrimaryOperator(),
                                    stub.getBusOsmVerified()
                                );
                                changed = true;
                            }
                        }
                        if (changed) {
                            upgraded++;
                        }
                    }
                    if (!stationUpdatedIds.isEmpty() && jdbcTemplate != null) {
                        try {
                            List<Object[]> batchIds = stationUpdatedIds.stream()
                                .map(id -> new Object[]{id})
                                .toList();
                            jdbcTemplate.batchUpdate(
                                "UPDATE property_embeddings SET embedding_stale = TRUE WHERE chunk_type = 'OVERVIEW' AND listing_id = ?",
                                batchIds
                            );
                        } catch (Exception staleEx) {
                            log.debug("Could not mark updated OVERVIEW chunks stale: {}", staleEx.getMessage());
                        }
                    }
                    if (upgraded > 0) {
                        log.info("One-off startup station & bus upgrade completed for {} existing DB entities.", upgraded);
                    }
                    reconcileStoredLlmMetadata();
                } catch (Exception ex) {
                    log.warn("Startup station/bus upgrade encountered non-fatal error: {}", ex.getMessage());
                } finally {
                    if (scraperService != null) {
                        scraperService.releaseMaintenanceLock();
                    }
                }
            });
        } catch (Throwable t) {
            if (hasLock) {
                scraperService.releaseMaintenanceLock();
            }
            throw t;
        }
    }

    @PostMapping("/reconcile-metadata")
    public ResponseEntity<Map<String, Object>> reconcileMetadataEndpoint() {
        if (embeddingService != null && embeddingService.isEmbeddingInProgress()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "reconciledCount", 0,
                "message", "Cannot reconcile metadata while vector embedding batch is running. Wait for it to finish."
            ));
        }
        boolean hasLock = scraperService != null;
        if (hasLock && !scraperService.tryAcquireMaintenanceLock()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "reconciledCount", 0,
                "message", "Cannot reconcile metadata while another background scrape/maintenance job is running."
            ));
        }
        try {
            int updatedCount = reconcileStoredLlmMetadata();
            return ResponseEntity.ok(Map.of(
                "reconciledCount", updatedCount,
                "message", "Reconciled hallucinated LLM boolean/parking flags across stored listings (" + updatedCount + " updated)."
            ));
        } finally {
            if (hasLock) {
                scraperService.releaseMaintenanceLock();
            }
        }
    }

    public int reconcileStoredLlmMetadata() {
        if (jdbcTemplate == null || ollamaAgent == null) {
            return 0;
        }
        final int[] scanned = {0};
        final int[] updated = {0};
        String sql = "SELECT listing_id, raw_description, llm_response_log, metadata_json, "
            + "has_downstairs_wc, has_master_ensuite, direct_garden_access_from_living "
            + "FROM indexed_properties "
            + "WHERE metadata_json IS NOT NULL AND metadata_json <> '' "
            + "AND (metadata_source IN ('VISION_LLM', 'TEXT_LLM') OR metadata_source IS NULL)";
        jdbcTemplate.query(sql, rs -> {
            scanned[0]++;
            String listingId = rs.getString("listing_id");
            String metaJson = rs.getString("metadata_json");
            if (listingId == null || metaJson == null || metaJson.isBlank()) {
                return;
            }
            try {
                ExtractedPropertyMetadata current = objectMapper.readValue(metaJson, ExtractedPropertyMetadata.class);
                String rawDesc = rs.getString("raw_description");
                String llmLog = rs.getString("llm_response_log");
                ExtractedPropertyMetadata reconciled = ollamaAgent.reconcileLlmMetadata(current, rawDesc, llmLog);
                if (reconciled == null) {
                    return;
                }
                boolean colWc = Boolean.TRUE.equals(rs.getObject("has_downstairs_wc"));
                boolean colEnsuite = Boolean.TRUE.equals(rs.getObject("has_master_ensuite"));
                boolean colGarden = Boolean.TRUE.equals(rs.getObject("direct_garden_access_from_living"));
                boolean changed = !reconciled.equals(current)
                    || colWc != reconciled.hasDownstairsWc()
                    || colEnsuite != reconciled.hasMasterEnsuite()
                    || colGarden != reconciled.directGardenAccessFromLiving();
                if (!changed) {
                    return;
                }
                String reconciledJson = objectMapper.writeValueAsString(reconciled);
                String updatedLog = rewriteLlmLogJsonFooter(llmLog, reconciledJson);
                if (updatedLog != null) {
                    jdbcTemplate.update(
                        "UPDATE indexed_properties SET metadata_json = ?, llm_response_log = ?, has_downstairs_wc = ?, "
                        + "has_master_ensuite = ?, direct_garden_access_from_living = ? WHERE listing_id = ?",
                        reconciledJson,
                        updatedLog,
                        reconciled.hasDownstairsWc(),
                        reconciled.hasMasterEnsuite(),
                        reconciled.directGardenAccessFromLiving(),
                        listingId
                    );
                } else {
                    jdbcTemplate.update(
                        "UPDATE indexed_properties SET metadata_json = ?, has_downstairs_wc = ?, "
                        + "has_master_ensuite = ?, direct_garden_access_from_living = ? WHERE listing_id = ?",
                        reconciledJson,
                        reconciled.hasDownstairsWc(),
                        reconciled.hasMasterEnsuite(),
                        reconciled.directGardenAccessFromLiving(),
                        listingId
                    );
                }
                if (metadataCache != null) {
                    metadataCache.put(listingId, reconciled);
                }
                updated[0]++;
            } catch (Exception ex) {
                log.debug("Skipping metadata reconciliation for {}: {}", listingId, ex.getMessage());
            }
        });
        if (updated[0] > 0) {
            log.info("Reconciled hallucinated LLM metadata flags on {} of {} stored LLM properties.", updated[0], scanned[0]);
        }
        return updated[0];
    }

    private static String rewriteLlmLogJsonFooter(String llmLog, String reconciledJson) {
        if (llmLog == null || reconciledJson == null) {
            return null;
        }
        int markerIdx = llmLog.indexOf("=== FINAL SYNTHESIZED LLM JSON");
        if (markerIdx < 0) {
            return null;
        }
        int newlineAfterHeader = llmLog.indexOf('\n', markerIdx);
        if (newlineAfterHeader < 0) {
            return llmLog + "\n" + reconciledJson;
        }
        return llmLog.substring(0, newlineAfterHeader + 1) + reconciledJson;
    }

    @GetMapping("/stations")
    public Collection<StationProfile> getStations() {
        return stationService.getAllStations();
    }

    /**
     * FEAT-02: Serves all ScotRail stations (with coordinates & corridor groups), the 15-stop SPT Subway loop,
     * Greater Glasgow school/area hubs, and resolved coordinates for Partner A & Partner B target hubs.
     */
    @GetMapping("/transit-map-data")
    public Map<String, Object> getTransitMapData(
            @RequestParam(required = false) String center,
            @RequestParam(required = false) String secondCenter) {
        double[] primaryCoords = stationService.resolveCenterCoordinates(
            (center == null || center.isBlank()) ? "Glasgow Central" : center
        );
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("centerCoords", primaryCoords);
        if (secondCenter != null && !secondCenter.isBlank()) {
            payload.put("secondCenterCoords", stationService.resolveCenterCoordinates(secondCenter));
        }
        payload.put("scotrailStations", stationService.getScotRailStationConfigs());
        payload.put("subwayHubs", stationService.getSubwayHubs());
        payload.put("schoolAreas", schoolAndAreaService.getAllAreaHubs());
        return payload;
    }

    /**
     * P3-02: Live UK postcode & outcode geocoding endpoint via postcodes.io (with offline/disabled handling).
     */
    @GetMapping("/geocode")
    public ResponseEntity<?> geocodePostcode(@RequestParam String q) {
        if (q == null || q.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Query parameter 'q' is required"));
        }
        if (postcodeGeocodingClient == null || !postcodeGeocodingClient.isEnabled()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("error", "Live postcode geocoding is disabled or unavailable"));
        }
        Optional<UkPostcodeGeocodingClient.PostcodeLookupResult> res = postcodeGeocodingClient.extractFullPostcode(q).isPresent()
            ? postcodeGeocodingClient.lookupPostcode(q)
            : postcodeGeocodingClient.lookupOutcode(q);
        return res.<ResponseEntity<?>>map(ResponseEntity::ok)
            .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of("error", "UK postcode or outcode could not be resolved: " + q.trim())));
    }

    @GetMapping("/llm-status")
    public OllamaAgentService.LlmStatusReport getLlmStatus() {
        return ollamaAgent.getLlmStatus(true);
    }

    @GetMapping("/scrape-status")
    public RightmoveScraperService.ScrapeJobStatus getScrapeStatus() {
        return scraperService.getScrapeJobStatus();
    }

    /**
     * REF-05: Pure event-driven Server-Sent Events (SSE) stream for live scraping & LLM reanalysis progress.
     */
    @GetMapping(value = "/scrape-events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamScrapeEvents() {
        SseEmitter emitter = new SseEmitter(1_800_000L); // 30 minutes timeout
        try {
            emitter.send(SseEmitter.event()
                .name("status")
                .data(scraperService.getScrapeJobStatus(), MediaType.APPLICATION_JSON));
        } catch (Exception e) {
            log.debug("Initial SSE scrape status send failed: {}", e.getMessage());
            try {
                emitter.complete();
            } catch (Exception completeEx) {
                log.debug("SSE complete failed after initial send error: {}", completeEx.getMessage());
            }
            return emitter;
        }
        emitter.onCompletion(() -> sseEmitters.remove(emitter));
        emitter.onTimeout(() -> {
            sseEmitters.remove(emitter);
            try {
                emitter.complete();
            } catch (Exception timeoutEx) {
                log.debug("SSE complete failed on timeout: {}", timeoutEx.getMessage());
            }
        });
        emitter.onError(e -> sseEmitters.remove(emitter));
        sseEmitters.add(emitter);
        return emitter;
    }

    @ExceptionHandler(AsyncRequestTimeoutException.class)
    public void handleAsyncRequestTimeoutException() {
        // Client automatically reconnects via EventSource if needed.
    }

    public void broadcastStatusSnapshot(RightmoveScraperService.ScrapeJobStatus status) {
        if (status != null && !status.running()) {
            if (metadataCache != null) {
                metadataCache.invalidateSuggestions();
            }
            if (commuteAdvisoryService != null) {
                commuteAdvisoryService.invalidateAll();
            }
        }
        if (sseEmitters.isEmpty() || status == null) return;
        for (SseEmitter emitter : sseEmitters) {
            try {
                emitter.send(SseEmitter.event()
                    .name("status")
                    .data(status, MediaType.APPLICATION_JSON));
            } catch (Exception ex) {
                sseEmitters.remove(emitter);
                try {
                    emitter.complete();
                } catch (Exception completeEx) {
                    log.debug("SSE complete failed during broadcast cleanup: {}", completeEx.getMessage());
                }
            }
        }
    }

    @PostMapping("/reanalyze-llm")
    public ResponseEntity<RightmoveScraperService.ScrapeJobStatus> reanalyzeWithLlm(
            @RequestParam(defaultValue = "0") int limit,
            @RequestParam(defaultValue = "false") boolean onlyFailed) {
        if (limit < 0) {
            throw new IllegalArgumentException("limit must be >= 0");
        }
        if (metadataCache != null) {
            metadataCache.invalidateSuggestions();
        }
        if (commuteAdvisoryService != null) {
            commuteAdvisoryService.invalidateAll();
        }
        RightmoveScraperService.ScrapeJobStatus status = scraperService.startBackgroundReanalyzeLlm(limit, onlyFailed);
        HttpStatus code = status.accepted() ? HttpStatus.ACCEPTED : HttpStatus.CONFLICT;
        return ResponseEntity.status(code).body(status);
    }

    public record CommuteResearchRequest(
        String targetLocation,
        List<String> transportModes
    ) {}

    @GetMapping("/{listingId}")
    public ResponseEntity<IndexedPropertyEntity> getPropertyDetail(@PathVariable String listingId) {
        return repository.findById(listingId)
            .map(ResponseEntity::ok)
            .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping("/{listingId}/inspect")
    public ResponseEntity<RankedPropertyResponse> inspectProperty(
            @PathVariable String listingId,
            @RequestBody(required = false) SearchFilterRequest request) {
        Optional<IndexedPropertyEntity> opt = repository.findById(listingId);
        if (opt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        IndexedPropertyEntity entity = opt.get();
        SearchFilterRequest effectiveRequest = request != null ? request : new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of(), List.of("Train", "Subway", "Bus"),
            2, 500_000, 1, 45, false, false, List.of(), "rightmove", true
        );
        boolean hasSecondCommuter = effectiveRequest.secondCenterLocation() != null
            && !effectiveRequest.secondCenterLocation().isBlank();
        List<String> effectiveSecondModes = (effectiveRequest.secondTransportModes() != null
            && !effectiveRequest.secondTransportModes().isEmpty())
            ? effectiveRequest.secondTransportModes()
            : effectiveRequest.transportModes();
        BuyerWorkflowState wf = buyerWorkflowService.loadStatesForListings(List.of(listingId))
            .getOrDefault(listingId, BuyerWorkflowState.empty());
        RankedPropertyResponse ranked = evaluateCandidate(
            entity, wf, effectiveRequest, hasSecondCommuter, effectiveSecondModes
        );
        List<PriceHistoryEvent> history = priceHistoryService != null
            ? priceHistoryService.getHistory(listingId)
            : List.of();
        return ResponseEntity.ok(
            ranked.withDetailTexts(entity.getRawDescription(), entity.getLlmResponseLog())
                  .withPriceHistory(history)
        );
    }

    /**
     * P3-03: Full multi-event asking-price & qualifier history ledger for a listing.
     */
    @GetMapping("/{listingId}/price-history")
    public ResponseEntity<?> getPriceHistory(@PathVariable String listingId) {
        Optional<IndexedPropertyEntity> opt = repository.findById(listingId);
        int currentPrice = opt.map(IndexedPropertyEntity::getPriceGbp).orElse(0);
        List<PriceHistoryEvent> events = priceHistoryService != null
            ? priceHistoryService.getHistory(listingId)
            : List.of();
        if (opt.isEmpty() && events.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        int peak = priceHistoryService != null ? priceHistoryService.computePeakPrice(currentPrice, events) : currentPrice;
        int totalDrop = priceHistoryService != null ? priceHistoryService.computeTotalDropFromPeak(currentPrice, events) : 0;
        return ResponseEntity.ok(Map.of(
            "listingId", listingId,
            "currentPriceGbp", currentPrice,
            "eventCount", events.size(),
            "peakPriceGbp", peak,
            "totalPriceDropGbp", totalDrop,
            "events", events
        ));
    }

    @PostMapping("/{listingId}/commute-research")
    public OllamaAgentService.CommuteResearchReport researchPropertyCommute(
            @PathVariable String listingId,
            @RequestBody(required = false) CommuteResearchRequest req) {
        IndexedPropertyEntity entity = repository.findById(listingId)
            .orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                HttpStatus.NOT_FOUND, "Property not found: " + listingId));
        String target = (req != null && req.targetLocation() != null && !req.targetLocation().isBlank())
            ? req.targetLocation()
            : "Glasgow Central";
        List<String> modes = (req != null && req.transportModes() != null && !req.transportModes().isEmpty())
            ? req.transportModes()
            : List.of("Train", "Subway", "Bus");

        return commuteAdvisoryService.researchCommute(entity, target, modes);
    }

    private volatile Path logFilePath = Path.of("logs", "property-agent.log");

    public void setLogFilePath(Path logFilePath) {
        this.logFilePath = logFilePath != null ? logFilePath : Path.of("logs", "property-agent.log");
    }

    @GetMapping("/logs")
    public Map<String, Object> getRecentLogs(@RequestParam(defaultValue = "180") int lines) {
        Path logFile = this.logFilePath;
        int targetLines = Math.min(500, Math.max(10, lines));
        List<String> tail = readTailLines(logFile, targetLines);
        return Map.of(
            "logFilePath", "logs/property-agent.log",
            "totalIndexedCount", repository.count(),
            "lines", tail
        );
    }

    private static List<String> readTailLines(Path path, int maxLines) {
        if (!Files.exists(path)) return List.of("Log file ./logs/property-agent.log not created yet.");
        File file = path.toFile();
        long fileLength = file.length();
        if (fileLength == 0) return List.of();

        long seekStart = Math.max(0, fileLength - 131072L);
        int readLen = (int) (fileLength - seekStart);
        byte[] buffer = new byte[readLen];

        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(seekStart);
            raf.readFully(buffer);
        } catch (Exception e) {
            return List.of("Error reading log tail: " + e.getMessage());
        }

        String chunk = new String(buffer, StandardCharsets.UTF_8);
        String[] split = chunk.split("\r?\n");
        List<String> result = new ArrayList<>();
        int start = (seekStart > 0 && split.length > 1) ? 1 : 0;
        for (int i = start; i < split.length; i++) {
            result.add(split[i]);
        }
        if (result.size() > maxLines) {
            result = result.subList(result.size() - maxLines, result.size());
        }
        return result;
    }

    @GetMapping("/suggestions")
    public List<String> getDynamicSuggestions() {
        List<String> cached = metadataCache.getCachedSuggestions();
        if (cached != null) {
            return cached;
        }

        Set<String> baseSuggestions = new LinkedHashSet<>(List.of(
            "Public transport (Train/Subway/Bus) to target <= 25 mins",
            "High frequency public transport (>= 6 services/hr)",
            "Top-tier secondary school catchment (East Ren / Bearsden / Jordanhill / Lenzie)",
            "High-amenity neighbourhood (SIMD decile >= 8)",
            "Nearest station has Free Park & Ride",
            "Station has Category A step-free lift access",
            "Downstairs WC present on ground floor",
            "Master bedroom has attached en-suite",
            "Living room direct access & sightline to garden",
            "Plot allows outward rear kitchen extension into garden",
            "Dedicated off-street parking or private driveway",
            "Enclosed child-safe flat rear lawn",
            "South or South-West facing garden",
            "Dedicated utility room",
            "Dedicated home office / study",
            "Driveway for 2+ cars",
            "Quiet cul-de-sac location",
            "Walk-in condition (no major DIY)",
            "Built-in / fitted wardrobes in bedrooms",
            "Under-stairs / integrated storage cupboard",
            "Pantry / larder storage",
            "Floored attic / eaves storage",
            "Garden space for trampoline / kids play area",
            "Open plan kitchen with breakfast bar / island"
        ));

        Map<String, Integer> highlightFreq = new HashMap<>();
        for (String metaJson : repository.findAllMetadataJson()) {
            ExtractedPropertyMetadata meta = null;
            try {
                meta = objectMapper.readValue(metaJson, ExtractedPropertyMetadata.class);
            } catch (Exception e) {
                log.debug("Skipping malformed metadata JSON while building dynamic suggestions: {}", e.getMessage());
            }
            if (meta != null && meta.extractedHighlights() != null) {
                for (String h : meta.extractedHighlights()) {
                    if (h == null || h.isBlank() || h.length() < 10) continue;
                    String lower = h.toLowerCase(Locale.ROOT);
                    if (lower.startsWith("verified by") || lower.contains("sq ft") || lower.contains("floor area") || lower.contains("floorplan")) {
                        continue;
                    }
                    highlightFreq.merge(h.trim(), 1, Integer::sum);
                }
            }
        }

        highlightFreq.entrySet().stream()
            .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
            .limit(35)
            .forEach(e -> baseSuggestions.add(e.getKey()));

        List<String> result = new ArrayList<>(baseSuggestions);
        metadataCache.setCachedSuggestions(result);
        return result;
    }

    @PostMapping("/cancel-job")
    public ResponseEntity<Map<String, Object>> cancelJob() {
        scraperService.cancelJob();
        return ResponseEntity.ok(Map.of("message", "Background job cancellation requested."));
    }

    @PostMapping("/scrape")
    public ResponseEntity<RightmoveScraperService.ScrapeJobStatus> triggerScrape(@Valid @RequestBody SearchFilterRequest request) {
        metadataCache.invalidateSuggestions();
        String provider = request.portalProvider() != null && !request.portalProvider().isBlank()
            ? request.portalProvider().trim().toLowerCase(Locale.ROOT)
            : "rightmove";
        RightmoveScraperService.ScrapeJobStatus status = scraperService.startBackgroundScrape(
            request.centerLocation(),
            request.radiusMiles(),
            provider,
            request.propertyTypes(),
            request.maxPrice(),
            request.minBedrooms()
        );
        HttpStatus code = status.accepted() ? HttpStatus.ACCEPTED : HttpStatus.CONFLICT;
        return ResponseEntity.status(code).body(status);
    }

    @GetMapping("/scrape/schedule")
    public ResponseEntity<?> getScheduleInfo() {
        if (scheduler == null) {
            return ResponseEntity.ok(Map.of("enabled", false, "status", "Scheduler not initialized in this environment"));
        }
        return ResponseEntity.ok(scheduler.getScheduleInfo());
    }

    @PostMapping("/scrape/schedule/trigger")
    public ResponseEntity<RightmoveScraperService.ScrapeJobStatus> triggerScheduledFetch() {
        if (scheduler == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        metadataCache.invalidateSuggestions();
        RightmoveScraperService.ScrapeJobStatus status = scheduler.triggerManualFetch();
        HttpStatus code = status.accepted() ? HttpStatus.ACCEPTED : HttpStatus.CONFLICT;
        return ResponseEntity.status(code).body(status);
    }

    @DeleteMapping("/clear")
    @Transactional
    public ResponseEntity<Map<String, Object>> clearAllProperties(@RequestParam(defaultValue = "false") boolean confirm) {
        if (!confirm) {
            return ResponseEntity.badRequest().body(Map.of(
                "status", "Pass ?confirm=true to clear database."
            ));
        }
        if (embeddingService.isEmbeddingInProgress()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "deletedCount", 0L,
                "totalIndexedCount", repository.count(),
                "status", "Cannot clear database while vector embedding batch is running. Wait for it to finish."
            ));
        }
        if (!scraperService.tryAcquireMaintenanceLock()) {
            RightmoveScraperService.ScrapeJobStatus active = scraperService.getScrapeJobStatus();
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "deletedCount", 0L,
                "totalIndexedCount", active.totalIndexedCount(),
                "status", "Cannot clear database while background fetch/indexing is running (" + active.targetCenter() + ", " + active.targetRadiusMiles() + " mi). Wait for it to finish."
            ));
        }
        try {
            scraperService.beginMaintenanceClearJob();
            long countBefore = repository.count();
            try {
                jdbcTemplate.update("DELETE FROM property_embeddings");
            } catch (Exception e) {
                log.debug("Skipping property_embeddings delete: {}", e.getMessage());
            }
            repository.deleteAllInBatch();
            metadataCache.clear();
            commuteAdvisoryService.invalidateAll();
            embeddingService.clearCriteriaBatchCache();
            if (priceHistoryService != null) {
                priceHistoryService.clearAll();
            }
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        scraperService.clearAllDownloadedMedia();
                    }
                });
            } else {
                scraperService.clearAllDownloadedMedia();
            }
            scraperService.resetStateOnDatabaseClear();

            String msg = "Cleared " + countBefore + " properties and local downloaded images from PostgreSQL & disk (shortlist & Home Report notes preserved by listing ID).";
            log.info(msg);
            return ResponseEntity.ok(Map.of(
                "deletedCount", countBefore,
                "totalIndexedCount", 0L,
                "status", msg
            ));
        } finally {
            scraperService.releaseMaintenanceLock();
        }
    }

    @PostMapping("/rank")
    public List<RankedPropertyResponse> filterAndRank(@Valid @RequestBody SearchFilterRequest request) {
        List<String> allowedTypesLower = (request.propertyTypes() == null || request.propertyTypes().isEmpty())
            ? List.of()
            : request.propertyTypes().stream().map(t -> t.toLowerCase(Locale.ROOT)).toList();

        String workflowTab = request.workflowFilter() != null ? request.workflowFilter().trim().toUpperCase(Locale.ROOT) : "ALL";
        boolean isDedicatedWorkflowTab = "SHORTLISTED".equals(workflowTab) || "HIDDEN".equals(workflowTab);
        boolean showAllInDb = Boolean.TRUE.equals(request.bypassHardFilters()) || isDedicatedWorkflowTab;

        long totalInDb = repository.count();
        List<IndexedPropertyEntity> candidates = queryCandidatesWithoutLlmLog(
            showAllInDb, allowedTypesLower, request.maxPrice(), request.minBedrooms()
        );

        // FEAT-05: Single batch query for buyer workflow & Home Report state across all candidates (zero N+1)
        List<String> candidateIds = candidates.stream().map(IndexedPropertyEntity::getListingId).toList();
        Map<String, BuyerWorkflowState> workflowMap = buyerWorkflowService.loadStatesForListings(candidateIds);

        return filterAndRankCandidates(request, candidates, workflowMap, totalInDb);
    }

    public List<RankedPropertyResponse> filterAndRankCandidates(
            SearchFilterRequest request,
            List<IndexedPropertyEntity> candidates,
            Map<String, BuyerWorkflowState> workflowMap,
            long totalInDb) {
        List<String> allowedTypesLower = (request.propertyTypes() == null || request.propertyTypes().isEmpty())
            ? List.of()
            : request.propertyTypes().stream().map(t -> t.toLowerCase(Locale.ROOT)).toList();

        int criteriaCount = request.dynamicCriteria() == null ? 0 : request.dynamicCriteria().size();
        List<String> ruleSummaries = request.dynamicCriteria() == null
            ? List.of()
            : request.dynamicCriteria().stream().map(c -> c.rule() + " [" + c.priority() + "]").toList();

        int minFreq = Math.max(0, request.minServicesPerHour());
        String workflowTab = request.workflowFilter() != null ? request.workflowFilter().trim().toUpperCase(Locale.ROOT) : "ALL";
        boolean isDedicatedWorkflowTab = "SHORTLISTED".equals(workflowTab) || "HIDDEN".equals(workflowTab);
        boolean showAllInDb = Boolean.TRUE.equals(request.bypassHardFilters()) || isDedicatedWorkflowTab;

        boolean hasSecondCommuter = request.secondCenterLocation() != null && !request.secondCenterLocation().isBlank();
        List<String> effectiveSecondModes = (request.secondTransportModes() != null && !request.secondTransportModes().isEmpty())
            ? request.secondTransportModes()
            : request.transportModes();
        int maxSecondMins = request.maxSecondCommuteMins() != null && request.maxSecondCommuteMins() > 0
            ? request.maxSecondCommuteMins()
            : 45;
        int maxUpfrontCash = request.maxUpfrontCashGbp() != null ? request.maxUpfrontCashGbp() : 0;

        double[] resolvedCenterCoords = resolveCenterCoordsWithMedianFallback(request.centerLocation(), candidates, showAllInDb);

        Map<String, List<PriceHistoryEvent>> priceHistoryMap = priceHistoryService != null
            ? priceHistoryService.getHistoryForListings(candidates.stream().map(IndexedPropertyEntity::getListingId).toList())
            : Map.of();

        List<RankedPropertyResponse> ranked = candidates.stream()
            .filter(p -> {
                BuyerWorkflowState wf = workflowMap.getOrDefault(p.getListingId(), BuyerWorkflowState.empty());
                return switch (workflowTab) {
                    case "SHORTLISTED" -> wf.shortlisted() && !wf.hidden();
                    case "HIDDEN" -> wf.hidden();
                    default -> !wf.hidden();
                };
            })
            .filter(p -> showAllInDb || allowedTypesLower.isEmpty() || (p.getPropertyType() != null && allowedTypesLower.contains(p.getPropertyType().toLowerCase(Locale.ROOT))))
            .filter(p -> showAllInDb || resolvedCenterCoords == null || request.radiusMiles() <= 0
                || stationService.calculateDistanceFromCoordsMiles(resolvedCenterCoords, p) <= request.radiusMiles())
            .filter(p -> showAllInDb || request.maxPrice() <= 0 || p.getPriceGbp() <= request.maxPrice())
            .filter(p -> showAllInDb || request.minBedrooms() <= 0 || p.getBedrooms() >= request.minBedrooms())
            .filter(p -> showAllInDb || !request.requireFreeStationParking() || p.isStationFreeParking() || stationService.hasNearbyFreeParkingStation(p, 3.0))
            .filter(p -> showAllInDb || !request.requireStepFreeCategoryA() || "A".equalsIgnoreCase(p.getStationAccessibilityCategory()) || stationService.hasNearbyCategoryAStation(p, 3.0))
            .map(entity -> {
                BuyerWorkflowState wf = workflowMap.getOrDefault(entity.getListingId(), BuyerWorkflowState.empty());
                RankedPropertyResponse base = evaluateCandidate(entity, wf, request, hasSecondCommuter, effectiveSecondModes);
                List<PriceHistoryEvent> events = priceHistoryMap.getOrDefault(entity.getListingId(), List.of());
                return events.isEmpty() ? base : base.withPriceHistory(events);
            })
            .filter(r -> showAllInDb || request.maxDoorToCentralCommuteMins() <= 0 || r.doorToTargetMins() <= request.maxDoorToCentralCommuteMins())
            .filter(r -> showAllInDb || r.servicesPerHourPeak() >= minFreq)
            .filter(r -> showAllInDb || !hasSecondCommuter || r.secondCommute() == null || r.secondCommute().doorToTargetMins() <= maxSecondMins)
            .filter(r -> showAllInDb || maxUpfrontCash <= 0 || r.costBreakdown() == null || r.costBreakdown().totalUpfrontCashGbp() <= maxUpfrontCash)
            .sorted(Comparator.comparingInt(PropertyAgentController::countMissedMustHaves)
                .thenComparing(Comparator.comparingInt(RankedPropertyResponse::overallScore).reversed())
                .thenComparingInt(RankedPropertyResponse::doorToTargetMins)
                .thenComparing(Comparator.comparingInt(RankedPropertyResponse::servicesPerHourPeak).reversed())
                .thenComparingInt(RankedPropertyResponse::priceGbp))
            .collect(Collectors.toList());

        String topSummary = ranked.stream()
            .limit(3)
            .map(r -> r.address() + " (" + r.overallScore() + "/100 via " + r.bestTransitMode() + " " + r.doorToTargetMins() + "m)")
            .collect(Collectors.joining(", "));

        log.info("Re-rank executed: tab={}, target='{}'{}, modes={}, minFreq={}/hr, {} active criteria {}{} -> {}/{} DB properties displayed. Top 3: [{}]",
            workflowTab,
            request.centerLocation(),
            hasSecondCommuter ? " + PartnerB='" + request.secondCenterLocation() + "'" : "",
            request.transportModes(),
            minFreq,
            criteriaCount,
            ruleSummaries,
            showAllInDb ? " (Bypassing hard cutoffs)" : "",
            ranked.size(),
            totalInDb,
            topSummary);

        return ranked;
    }

    private static int countMissedMustHaves(RankedPropertyResponse r) {
        if (r == null || r.compromisedCriteria() == null || r.compromisedCriteria().isEmpty()) {
            return 0;
        }
        int missed = 0;
        for (String c : r.compromisedCriteria()) {
            if (c != null && c.contains("[MUST_HAVE Missing]")) {
                missed++;
            }
        }
        return missed;
    }

    private double[] resolveCenterCoordsWithMedianFallback(
            String centerLocation,
            List<IndexedPropertyEntity> candidates,
            boolean showAllInDb) {
        Optional<double[]> known = stationService.resolveCenterCoordinatesOptional(centerLocation);
        if (known.isPresent()) {
            return known.get();
        }
        if (showAllInDb) {
            return null;
        }
        List<Double> lats = new ArrayList<>();
        List<Double> lons = new ArrayList<>();
        for (IndexedPropertyEntity p : candidates) {
            double[] c = stationService.resolvePropertyCoordinates(p);
            if (StationCommuteService.isValidCoordinates(c[0], c[1])) {
                lats.add(c[0]);
                lons.add(c[1]);
            }
        }
        if (lats.isEmpty()) {
            log.warn("Unknown centerLocation '{}' and no valid candidate coordinates — skipping radius gate.", centerLocation);
            return null;
        }
        Collections.sort(lats);
        Collections.sort(lons);
        double medLat = lats.get(lats.size() / 2);
        double medLon = lons.get(lons.size() / 2);
        log.warn("Unknown centerLocation '{}' — falling back to median candidate coordinates ({}, {})", centerLocation, medLat, medLon);
        return new double[]{medLat, medLon};
    }

    private RankedPropertyResponse evaluateCandidate(
            IndexedPropertyEntity entity,
            BuyerWorkflowState wf,
            SearchFilterRequest request,
            boolean hasSecondCommuter,
            List<String> effectiveSecondModes) {
        ExtractedPropertyMetadata strictMeta = metadataCache.computeIfAbsent(entity.getListingId(), id -> {
            ExtractedPropertyMetadata heuristic = ollamaAgent.heuristicExtract(entity.getRawDescription());
            try {
                if (entity.getMetadataJson() != null && !entity.getMetadataJson().isBlank()) {
                    ExtractedPropertyMetadata stored = objectMapper.readValue(entity.getMetadataJson(), ExtractedPropertyMetadata.class);
                    boolean isLlmVerified = "VISION_LLM".equalsIgnoreCase(entity.getMetadataSource())
                        || "TEXT_LLM".equalsIgnoreCase(entity.getMetadataSource())
                        || (entity.getMetadataSource() == null && stored.extractedHighlights() != null
                            && stored.extractedHighlights().stream().anyMatch(h -> h.startsWith("Verified by Ollama")));
                    if (isLlmVerified) {
                        return stored;
                    } else if (stored.extractedHighlights() != null && !stored.extractedHighlights().isEmpty()) {
                        Set<String> mergedHighlights = new LinkedHashSet<>(heuristic.extractedHighlights());
                        mergedHighlights.addAll(stored.extractedHighlights());
                        return new ExtractedPropertyMetadata(
                            heuristic.hasDownstairsWc(),
                            heuristic.hasMasterEnsuite(),
                            heuristic.totalBathrooms(),
                            heuristic.livingRoomLocation(),
                            heuristic.directGardenAccessFromLiving(),
                            heuristic.gardenSightlineFromSofa(),
                            heuristic.kitchenLayout(),
                            heuristic.kitchenExtensionPotentialToRear(),
                            heuristic.hasUtilityRoom(),
                            heuristic.hasDedicatedStudyOrOffice(),
                            heuristic.garageType(),
                            heuristic.gardenEnclosedForKids(),
                            heuristic.gardenOrientation(),
                            heuristic.drivewayCarCapacity(),
                            heuristic.interiorCondition(),
                            heuristic.epcRating(),
                            heuristic.heatingType(),
                            new ArrayList<>(mergedHighlights)
                        );
                    }
                }
            } catch (Exception ex) {
                log.debug("Could not parse metadata_json for {}: {}", entity.getListingId(), ex.getMessage());
            }
            return heuristic;
        });

        StationProfile defaultStation = stationService.resolveStation(entity.getNearestStationName());
        StationCommuteService.TransitEvaluation transit = stationService.evaluateBestPublicTransport(
            entity, defaultStation, request.centerLocation(), request.transportModes()
        );
        StationCommuteService.TransitEvaluation secondTransit = hasSecondCommuter
            ? stationService.evaluateBestPublicTransport(entity, defaultStation, request.secondCenterLocation(), effectiveSecondModes)
            : null;
        StationProfile effectiveStation = transit.bestStation() != null ? transit.bestStation() : defaultStation;
        double[] resolvedCoords = stationService.resolvePropertyCoordinates(entity);

        return ollamaAgent.evaluateAndScoreProperty(
            entity, strictMeta, effectiveStation, transit, secondTransit, wf, resolvedCoords, request
        );
    }

    /**
     * IMP-01 & REF-04: Lightweight projection query excluding bulky llm_response_log (20-40KB/row),
     * executed via Spring JdbcClient + declarative CANDIDATE_ROW_MAPPER.
     */
    private List<IndexedPropertyEntity> queryCandidatesWithoutLlmLog(
            boolean showAllInDb,
            List<String> allowedTypesLower,
            int maxPrice,
            int minBedrooms) {
        if (jdbcClient == null) {
            return repository != null ? repository.findAll() : List.of();
        }
        StringBuilder sql = new StringBuilder("""
            SELECT listing_id, title, address, property_type, price_gbp, previous_price_gbp,
                   price_qualifier, price_changed_at, last_seen_at, bedrooms,
                   distance_from_glasgow_central_miles, latitude, longitude,
                   rightmove_url, thumbnail_url, floorplan_url, raw_description,
                   nearest_station_name, distance_to_station_miles, fastest_train_mins,
                   estimated_door_to_central_mins, station_free_parking, station_accessibility_category,
                   nearest_bus_stop_name, distance_to_bus_stop_miles, walk_to_bus_stop_mins,
                   bus_frequency_peak_per_hour, bus_route_refs, bus_primary_operator, bus_osm_verified,
                   has_downstairs_wc, has_master_ensuite, direct_garden_access_from_living,
                   metadata_json, all_images_json, all_floorplans_json, downloaded_image_count,
                   metadata_source, metadata_model, analyzed_at, indexed_at, '' AS llm_response_log
            FROM indexed_properties
            WHERE 1 = 1
        """);
        List<Object> params = new ArrayList<>();
        if (!showAllInDb && !allowedTypesLower.isEmpty() && allowedTypesLower.size() < 5) {
            String placeholders = allowedTypesLower.stream().map(t -> "?").collect(Collectors.joining(", "));
            sql.append(" AND LOWER(property_type) IN (").append(placeholders).append(")");
            params.addAll(allowedTypesLower);
        }
        if (!showAllInDb) {
            if (maxPrice > 0) {
                sql.append(" AND price_gbp <= ?");
                params.add(maxPrice);
            }
            if (minBedrooms > 1) {
                sql.append(" AND bedrooms >= ?");
                params.add(minBedrooms);
            }
        }

        return jdbcClient.sql(sql.toString())
            .params(params)
            .query(CANDIDATE_ROW_MAPPER)
            .list();
    }

    @GetMapping("/semantic-search")
    public ResponseEntity<?> semanticSearch(
            @RequestParam String q,
            @RequestParam(defaultValue = "0.50") double minSimilarity,
            @RequestParam(defaultValue = "20") int limit) {
        if (q == null || q.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Query parameter 'q' is required"));
        }
        List<PropertyEmbeddingService.SemanticSearchResult> results = embeddingService.semanticSearch(q, minSimilarity, limit);
        return ResponseEntity.ok(Map.of(
                "query", q,
                "minSimilarity", minSimilarity,
                "count", results.size(),
                "results", results
        ));
    }

    @GetMapping("/embedding-stats")
    public PropertyEmbeddingService.EmbeddingStats getEmbeddingStats() {
        return embeddingService.getEmbeddingStats();
    }

    @PostMapping("/embed-all")
    public ResponseEntity<?> triggerEmbedAll(@RequestParam(defaultValue = "false") boolean force) {
        if (embeddingService.isEmbeddingInProgress()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "status", "ALREADY_RUNNING",
                    "message", "Vector embedding batch process is already running."
            ));
        }
        if (scraperService.isJobRunning() || !scraperService.tryAcquireMaintenanceLock()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "status", "BUSY",
                    "message", "Wait for active scrape/re-analysis job to complete before syncing embeddings."
            ));
        }
        try {
            Thread.ofVirtual().name("bg-property-embedder").start(() -> {
                try {
                    embeddingService.embedAllProperties(force);
                } catch (Exception e) {
                    log.error("Batch embedding task error: {}", e.getMessage(), e);
                } finally {
                    scraperService.releaseMaintenanceLock();
                }
            });
        } catch (Throwable t) {
            scraperService.releaseMaintenanceLock();
            throw t;
        }
        return ResponseEntity.accepted().body(Map.of(
                "status", "STARTED",
                "message", "Vector embedding batch process started in background."
        ));
    }
}
