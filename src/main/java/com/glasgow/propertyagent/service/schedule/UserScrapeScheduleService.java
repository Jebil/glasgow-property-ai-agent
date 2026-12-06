package com.glasgow.propertyagent.service.schedule;

import com.glasgow.propertyagent.entity.UserScrapeScheduleEntity;
import com.glasgow.propertyagent.repository.UserScrapeScheduleRepository;
import com.glasgow.propertyagent.security.CurrentUser;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import com.glasgow.propertyagent.service.scraping.ScrapeJobCoordinator;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Milestone 4: Manages each user's single recurring daily scrape schedule target
 * (`user_scrape_schedules`), enforcing USER <= 25 mi limits, unrestricted ADMIN bounds,
 * and automatic widening when a user triggers a broader scrape.
 */
@Service
public class UserScrapeScheduleService {

    private static final Logger log = LoggerFactory.getLogger(UserScrapeScheduleService.class);
    private static final double GLASGOW_CENTRAL_LAT = 55.8591;
    private static final double GLASGOW_CENTRAL_LON = -4.2581;
    private static final List<String> DEFAULT_PROPERTY_TYPES = List.of("Detached", "Semi-Detached", "Bungalow");

    public record UserScrapeScheduleDto(
        Boolean enabled,
        Integer runHourUk,
        String centerLocation,
        Double radiusMiles,
        String portalProvider,
        List<String> propertyTypes,
        Integer maxPrice,
        Integer minBedrooms,
        LocalDate lastTriggeredOn,
        Instant updatedAt,
        Boolean configured
    ) {
        public static UserScrapeScheduleDto unconfiguredDefault() {
            return new UserScrapeScheduleDto(
                false,
                4,
                "Glasgow Central",
                15.0,
                "all",
                DEFAULT_PROPERTY_TYPES,
                0,
                0,
                null,
                null,
                false
            );
        }
    }

    public record UserScrapeScheduleRequest(
        Boolean enabled,
        @Min(0) @Max(23) Integer runHourUk,
        @Size(max = 128) String centerLocation,
        @DecimalMin("0.5") @DecimalMax("50.0") Double radiusMiles,
        @Size(max = 32) String portalProvider,
        List<String> propertyTypes,
        @Min(0) @Max(10_000_000) Integer maxPrice,
        @Min(0) @Max(15) Integer minBedrooms
    ) {}

    private final UserScrapeScheduleRepository repository;
    private final StationCommuteService stationService;
    private final ObjectMapper objectMapper;
    private final Map<String, UserScrapeScheduleEntity> fallbackStore = new ConcurrentHashMap<>();

    public UserScrapeScheduleService() {
        this(null, null, new ObjectMapper());
    }

    @Autowired
    public UserScrapeScheduleService(
            @Autowired(required = false) UserScrapeScheduleRepository repository,
            @Autowired(required = false) StationCommuteService stationService,
            ObjectMapper objectMapper) {
        this.repository = repository;
        this.stationService = stationService;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public UserScrapeScheduleDto getSchedule(CurrentUser user) {
        String uid = normalizeUserId(user);
        Optional<UserScrapeScheduleEntity> found = findByUserId(uid);
        return found.map(e -> toDto(e, true)).orElseGet(UserScrapeScheduleDto::unconfiguredDefault);
    }

    @Transactional
    public UserScrapeScheduleDto saveSchedule(CurrentUser user, UserScrapeScheduleRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("Schedule payload is required");
        }
        CurrentUser actor = user != null ? user : CurrentUser.localAdmin();
        String uid = normalizeUserId(actor);
        boolean isAdmin = actor.isAdmin();

        double requestedRadius = req.radiusMiles() != null && Double.isFinite(req.radiusMiles()) && req.radiusMiles() > 0
            ? req.radiusMiles()
            : 15.0;
        if (!isAdmin && requestedRadius > ScrapeJobCoordinator.USER_MAX_RADIUS_MILES) {
            throw new IllegalArgumentException(String.format(Locale.ROOT,
                "Daily schedule radius %.1f mi exceeds the %.0f mi limit for standard users.",
                requestedRadius, ScrapeJobCoordinator.USER_MAX_RADIUS_MILES));
        }
        double effectiveRadius = Math.max(0.5, Math.min(
            isAdmin ? ScrapeJobCoordinator.ADMIN_MAX_RADIUS_MILES : ScrapeJobCoordinator.USER_MAX_RADIUS_MILES,
            requestedRadius
        ));

        String center = normalizeCenter(req.centerLocation());
        double[] coords = resolveCoordinates(center);
        String provider = DailyScheduleConsolidator.normalizeProvider(req.portalProvider());
        List<String> types = DailyScheduleConsolidator.normalizeTypes(
            req.propertyTypes() != null ? req.propertyTypes() : DEFAULT_PROPERTY_TYPES
        );

        UserScrapeScheduleEntity entity = findByUserId(uid).orElseGet(() -> {
            UserScrapeScheduleEntity fresh = new UserScrapeScheduleEntity();
            fresh.setUserId(uid);
            return fresh;
        });
        entity.setEnabled(req.enabled() == null || req.enabled());
        entity.setRunHourUk(req.runHourUk() != null ? Math.max(0, Math.min(23, req.runHourUk())) : 4);
        entity.setCenterLocation(center);
        entity.setCenterLat(coords[0]);
        entity.setCenterLon(coords[1]);
        entity.setRadiusMiles(effectiveRadius);
        entity.setPortalProvider(provider);
        entity.setPropertyTypesJson(toJson(types));
        entity.setMaxPrice(req.maxPrice() != null ? Math.max(0, req.maxPrice()) : 0);
        entity.setMinBedrooms(req.minBedrooms() != null ? Math.max(0, req.minBedrooms()) : 0);
        entity.setUpdatedAt(Instant.now());

        return toDto(saveEntity(entity), true);
    }

    /**
     * Auto-upserts a user's single recurring daily schedule target when they run an initial
     * or widened manual scrape, always retaining the widest filter bounds.
     */
    @Transactional
    public UserScrapeScheduleDto syncOnWidenedScrape(
            CurrentUser user,
            String centerLocation,
            double radiusMiles,
            String portalProvider,
            List<String> propertyTypes,
            int maxPrice,
            int minBedrooms) {
        CurrentUser actor = user != null ? user : CurrentUser.localAdmin();
        String uid = normalizeUserId(actor);
        boolean isAdmin = actor.isAdmin();

        String center = normalizeCenter(centerLocation);
        double[] coords = resolveCoordinates(center);
        double maxCap = isAdmin ? ScrapeJobCoordinator.ADMIN_MAX_RADIUS_MILES : ScrapeJobCoordinator.USER_MAX_RADIUS_MILES;
        double safeRadius = Math.max(0.5, Math.min(maxCap, Double.isFinite(radiusMiles) && radiusMiles > 0 ? radiusMiles : 15.0));
        String normProvider = DailyScheduleConsolidator.normalizeProvider(portalProvider);
        List<String> normTypes = DailyScheduleConsolidator.normalizeTypes(propertyTypes);
        int safeMaxPrice = Math.max(0, maxPrice);
        int safeMinBeds = Math.max(0, minBedrooms);

        Optional<UserScrapeScheduleEntity> existingOpt = findByUserId(uid);
        if (existingOpt.isEmpty()) {
            UserScrapeScheduleEntity fresh = new UserScrapeScheduleEntity();
            fresh.setUserId(uid);
            fresh.setEnabled(true);
            fresh.setRunHourUk(4);
            fresh.setCenterLocation(center);
            fresh.setCenterLat(coords[0]);
            fresh.setCenterLon(coords[1]);
            fresh.setRadiusMiles(safeRadius);
            fresh.setPortalProvider(normProvider);
            fresh.setPropertyTypesJson(toJson(normTypes));
            fresh.setMaxPrice(safeMaxPrice);
            fresh.setMinBedrooms(safeMinBeds);
            fresh.setUpdatedAt(Instant.now());
            return toDto(saveEntity(fresh), true);
        }

        UserScrapeScheduleEntity existing = existingOpt.get();
        double existingRadius = existing.getRadiusMiles() > 0 ? existing.getRadiusMiles() : 15.0;
        double existingLat = existing.getCenterLat() != null ? existing.getCenterLat() : coords[0];
        double existingLon = existing.getCenterLon() != null ? existing.getCenterLon() : coords[1];
        double shiftDist = ScrapeJobCoordinator.haversineMiles(coords[0], coords[1], existingLat, existingLon);

        // Update geographic center/radius when the new scrape extends beyond the saved schedule circle
        if (shiftDist + safeRadius > existingRadius + 0.05 || safeRadius >= existingRadius) {
            existing.setCenterLocation(center);
            existing.setCenterLat(coords[0]);
            existing.setCenterLon(coords[1]);
            existing.setRadiusMiles(Math.min(maxCap, Math.max(existingRadius, safeRadius)));
        }

        existing.setPortalProvider(DailyScheduleConsolidator.widenProvider(existing.getPortalProvider(), normProvider));
        existing.setPropertyTypesJson(toJson(
            DailyScheduleConsolidator.widenPropertyTypes(fromJsonList(existing.getPropertyTypesJson()), normTypes)
        ));
        existing.setMaxPrice(DailyScheduleConsolidator.widenMaxPrice(existing.getMaxPrice(), safeMaxPrice));
        existing.setMinBedrooms(Math.min(Math.max(0, existing.getMinBedrooms()), safeMinBeds));
        existing.setUpdatedAt(Instant.now());

        return toDto(saveEntity(existing), true);
    }

    public List<UserScrapeScheduleEntity> listEnabledSchedules() {
        if (repository != null) {
            return repository.findByEnabledTrue();
        }
        return fallbackStore.values().stream()
            .filter(UserScrapeScheduleEntity::isEnabled)
            .toList();
    }

    @Transactional
    public void markTriggeredToday(Collection<String> userIds, LocalDate ukDate) {
        if (userIds == null || userIds.isEmpty() || ukDate == null) return;
        Instant now = Instant.now();
        if (repository != null) {
            List<UserScrapeScheduleEntity> rows = repository.findAllById(userIds);
            for (UserScrapeScheduleEntity row : rows) {
                row.setLastTriggeredOn(ukDate);
                row.setUpdatedAt(now);
            }
            if (!rows.isEmpty()) {
                repository.saveAll(rows);
            }
            return;
        }
        for (String uid : userIds) {
            UserScrapeScheduleEntity row = fallbackStore.get(uid);
            if (row != null) {
                row.setLastTriggeredOn(ukDate);
                row.setUpdatedAt(now);
            }
        }
    }

    public List<String> parsePropertyTypesJson(String json) {
        return fromJsonList(json);
    }

    public double[] resolveCoordinates(String centerLocation) {
        if (stationService != null) {
            double[] resolved = stationService.resolveCenterCoordinates(centerLocation);
            if (resolved != null && resolved.length >= 2) {
                return resolved;
            }
        }
        return new double[]{GLASGOW_CENTRAL_LAT, GLASGOW_CENTRAL_LON};
    }

    private Optional<UserScrapeScheduleEntity> findByUserId(String uid) {
        if (repository != null) {
            return repository.findById(uid);
        }
        return Optional.ofNullable(fallbackStore.get(uid));
    }

    private UserScrapeScheduleEntity saveEntity(UserScrapeScheduleEntity entity) {
        if (repository != null) {
            return repository.save(entity);
        }
        fallbackStore.put(entity.getUserId(), entity);
        return entity;
    }

    private UserScrapeScheduleDto toDto(UserScrapeScheduleEntity e, boolean configured) {
        return new UserScrapeScheduleDto(
            e.isEnabled(),
            e.getRunHourUk(),
            e.getCenterLocation(),
            e.getRadiusMiles(),
            e.getPortalProvider(),
            fromJsonList(e.getPropertyTypesJson()),
            e.getMaxPrice(),
            e.getMinBedrooms(),
            e.getLastTriggeredOn(),
            e.getUpdatedAt(),
            configured
        );
    }

    private List<String> fromJsonList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = objectMapper.readValue(json, new TypeReference<List<String>>() {});
            return parsed != null ? parsed : List.of();
        } catch (Exception ex) {
            log.debug("Failed parsing property_types_json: {}", ex.getMessage());
            return List.of();
        }
    }

    private String toJson(List<String> types) {
        try {
            return objectMapper.writeValueAsString(types != null ? types : List.of());
        } catch (Exception ex) {
            return "[]";
        }
    }

    private static String normalizeUserId(CurrentUser user) {
        if (user == null || user.userId() == null || user.userId().isBlank()) {
            return CurrentUser.LOCAL_ADMIN_ID;
        }
        return user.userId().trim();
    }

    private static String normalizeCenter(String center) {
        if (center == null || center.isBlank()) return "Glasgow Central";
        String trimmed = center.trim();
        return trimmed.length() > 128 ? trimmed.substring(0, 128) : trimmed;
    }
}
