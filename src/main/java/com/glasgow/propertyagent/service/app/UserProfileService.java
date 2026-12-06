package com.glasgow.propertyagent.service.app;

import com.glasgow.propertyagent.entity.UserPreferencesEntity;
import com.glasgow.propertyagent.entity.UserSavedStationEntity;
import com.glasgow.propertyagent.model.SearchFilterRequest;
import com.glasgow.propertyagent.model.SearchFilterRequest.CriterionWeight;
import com.glasgow.propertyagent.repository.UserPreferencesRepository;
import com.glasgow.propertyagent.repository.UserSavedStationRepository;
import com.glasgow.propertyagent.security.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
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
 * Milestone 2: Manages per-user persisted search preferences and multiple saved target stations
 * (with one atomic default per user), plus in-memory fallbacks for unit tests without PostgreSQL.
 */
@Service
public class UserProfileService {

    private static final Logger log = LoggerFactory.getLogger(UserProfileService.class);
    private static final int MAX_SAVED_STATIONS_PER_USER = 25;
    private static final Set<String> VALID_PROPERTY_TYPES = Set.of(
        "Detached", "Semi-Detached", "Terraced", "Bungalow", "Flat"
    );
    private static final Set<String> VALID_TRANSPORT_MODES = Set.of("Train", "Subway", "Bus");
    private static final Set<String> VALID_PORTAL_PROVIDERS = Set.of("rightmove", "onthemarket", "all");
    private static final List<String> DEFAULT_PROPERTY_TYPES = List.of("Detached", "Semi-Detached", "Bungalow");
    private static final List<String> DEFAULT_TRANSPORT_MODES = List.of("Train", "Subway", "Bus");

    public record UserPreferencesDto(
        @Size(max = 128) String centerLocation,
        @DecimalMin("0.5") @DecimalMax("50.0") Double radiusMiles,
        @Min(5) @Max(240) Integer maxDoorToCentralCommuteMins,
        List<String> transportModes,
        @Min(0) @Max(60) Integer minServicesPerHour,
        @Size(max = 128) String secondCenterLocation,
        @Min(5) @Max(240) Integer maxSecondCommuteMins,
        List<String> secondTransportModes,
        @Min(0) @Max(10_000_000) Integer maxPrice,
        @Min(0) @Max(15) Integer minBedrooms,
        List<String> propertyTypes,
        @Size(max = 32) String portalProvider,
        Boolean requireFreeStationParking,
        Boolean requireStepFreeCategoryA,
        @Min(-20) @Max(50) Integer offersOverPremiumPct,
        @Min(0) @Max(100) Integer depositPct,
        Boolean firstTimeBuyer,
        Boolean additionalDwelling,
        @Min(0) @Max(10_000_000) Integer maxUpfrontCashGbp,
        @Size(max = 25) List<@Valid CriterionWeight> dynamicCriteria,
        @Size(max = 16) String theme,
        Boolean customized
    ) {
        public UserPreferencesDto {
            if (customized == null) {
                customized = false;
            }
        }
        public static UserPreferencesDto defaults() {
            return new UserPreferencesDto(
                "Glasgow Central",
                15.0,
                45,
                DEFAULT_TRANSPORT_MODES,
                2,
                "",
                45,
                DEFAULT_TRANSPORT_MODES,
                500_000,
                1,
                DEFAULT_PROPERTY_TYPES,
                "rightmove",
                false,
                false,
                null,
                15,
                false,
                false,
                0,
                null,
                "light",
                false
            );
        }
    }

    public record SavedStationDto(
        Long id,
        String label,
        String stationName,
        List<String> transportModes,
        int maxCommuteMins,
        boolean isDefault,
        int sortOrder,
        Instant updatedAt
    ) {}

    public record SavedStationRequest(
        @NotBlank(message = "Station label is required")
        @Size(max = 64, message = "Label cannot exceed 64 characters")
        String label,
        @NotBlank(message = "Station or workplace name is required")
        @Size(max = 128, message = "Station name cannot exceed 128 characters")
        String stationName,
        List<String> transportModes,
        @Min(5) @Max(240)
        Integer maxCommuteMins,
        Boolean isDefault,
        Integer sortOrder
    ) {}

    private final UserPreferencesRepository preferencesRepository;
    private final UserSavedStationRepository stationRepository;
    private final ObjectMapper objectMapper;

    private final Map<String, UserPreferencesEntity> fallbackPreferences = new ConcurrentHashMap<>();
    private final Map<String, List<UserSavedStationEntity>> fallbackStations = new ConcurrentHashMap<>();
    private final AtomicLong fallbackStationIdSeq = new AtomicLong(1L);

    public UserProfileService() {
        this(null, null, new ObjectMapper());
    }

    @Autowired
    public UserProfileService(
            UserPreferencesRepository preferencesRepository,
            UserSavedStationRepository stationRepository,
            ObjectMapper objectMapper) {
        this.preferencesRepository = preferencesRepository;
        this.stationRepository = stationRepository;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    private static String normalizeUserId(String userId) {
        return (userId == null || userId.isBlank()) ? CurrentUser.LOCAL_ADMIN_ID : userId.trim();
    }

    // ------------------------------------------------------------------ preferences

    public UserPreferencesDto getPreferences(String userId) {
        String uid = normalizeUserId(userId);
        Optional<UserPreferencesEntity> found = preferencesRepository != null
            ? preferencesRepository.findById(uid)
            : Optional.ofNullable(fallbackPreferences.get(uid));

        if (found.isPresent()) {
            return toPreferencesDto(found.get(), true);
        }

        // Adopt default saved station as initial target if the user saved one first
        UserPreferencesDto defaults = UserPreferencesDto.defaults();
        Optional<SavedStationDto> defaultStation = listSavedStations(uid).stream()
            .filter(SavedStationDto::isDefault)
            .findFirst();
        if (defaultStation.isPresent()) {
            SavedStationDto st = defaultStation.get();
            return new UserPreferencesDto(
                st.stationName(),
                defaults.radiusMiles(),
                st.maxCommuteMins(),
                st.transportModes(),
                defaults.minServicesPerHour(),
                defaults.secondCenterLocation(),
                defaults.maxSecondCommuteMins(),
                defaults.secondTransportModes(),
                defaults.maxPrice(),
                defaults.minBedrooms(),
                defaults.propertyTypes(),
                defaults.portalProvider(),
                defaults.requireFreeStationParking(),
                defaults.requireStepFreeCategoryA(),
                defaults.offersOverPremiumPct(),
                defaults.depositPct(),
                defaults.firstTimeBuyer(),
                defaults.additionalDwelling(),
                defaults.maxUpfrontCashGbp(),
                defaults.dynamicCriteria(),
                defaults.theme(),
                false
            );
        }
        return defaults;
    }

    @Transactional
    public UserPreferencesDto savePreferences(String userId, UserPreferencesDto req) {
        if (req == null) {
            throw new IllegalArgumentException("Preferences payload is required");
        }
        String uid = normalizeUserId(userId);
        UserPreferencesDto defaults = UserPreferencesDto.defaults();

        UserPreferencesEntity entity = (preferencesRepository != null
            ? preferencesRepository.findById(uid).orElse(null)
            : fallbackPreferences.get(uid));
        if (entity == null) {
            entity = new UserPreferencesEntity();
            entity.setUserId(uid);
        }

        String center = cleanText(req.centerLocation(), 128);
        entity.setCenterLocation(center.isEmpty() ? defaults.centerLocation() : center);

        double radius = req.radiusMiles() != null && Double.isFinite(req.radiusMiles())
            ? clampDouble(req.radiusMiles(), 0.5, 50.0)
            : defaults.radiusMiles();
        entity.setRadiusMiles(radius);

        entity.setMaxDoorCommuteMins(clampInt(req.maxDoorToCentralCommuteMins(), defaults.maxDoorToCentralCommuteMins(), 5, 240));
        entity.setTransportModesJson(toJson(sanitizeModes(req.transportModes(), true), "[\"Train\",\"Subway\",\"Bus\"]"));
        entity.setMinServicesPerHour(clampInt(req.minServicesPerHour(), defaults.minServicesPerHour(), 0, 60));

        entity.setSecondCenterLocation(cleanText(req.secondCenterLocation(), 128));
        entity.setMaxSecondCommuteMins(clampInt(req.maxSecondCommuteMins(), defaults.maxSecondCommuteMins(), 5, 240));
        entity.setSecondTransportModesJson(toJson(sanitizeModes(req.secondTransportModes(), true), "[\"Train\",\"Subway\",\"Bus\"]"));

        entity.setMaxPrice(clampInt(req.maxPrice(), defaults.maxPrice(), 0, 10_000_000));
        entity.setMinBedrooms(clampInt(req.minBedrooms(), defaults.minBedrooms(), 0, 15));
        entity.setPropertyTypesJson(toJson(sanitizePropertyTypes(req.propertyTypes()), "[\"Detached\",\"Semi-Detached\",\"Bungalow\"]"));

        String provider = cleanText(req.portalProvider(), 32).toLowerCase(Locale.ROOT);
        entity.setPortalProvider(VALID_PORTAL_PROVIDERS.contains(provider) ? provider : defaults.portalProvider());

        entity.setRequireFreeStationParking(Boolean.TRUE.equals(req.requireFreeStationParking()));
        entity.setRequireStepFreeCategoryA(Boolean.TRUE.equals(req.requireStepFreeCategoryA()));

        Integer uplift = req.offersOverPremiumPct();
        entity.setOffersOverPremiumPct(uplift != null ? clampInt(uplift, 0, -20, 50) : null);
        entity.setDepositPct(clampInt(req.depositPct(), defaults.depositPct(), 0, 100));

        boolean ads = Boolean.TRUE.equals(req.additionalDwelling());
        boolean ftb = !ads && Boolean.TRUE.equals(req.firstTimeBuyer());
        entity.setAdditionalDwelling(ads);
        entity.setFirstTimeBuyer(ftb);
        entity.setMaxUpfrontCashGbp(clampInt(req.maxUpfrontCashGbp(), defaults.maxUpfrontCashGbp(), 0, 10_000_000));

        if (req.dynamicCriteria() != null) {
            List<SearchFilterRequest.CriterionWeight> sanitized = sanitizeCriteria(req.dynamicCriteria());
            entity.setDynamicCriteriaJson(toJson(sanitized, "[]"));
        }

        String theme = cleanText(req.theme(), 16).toLowerCase(Locale.ROOT);
        entity.setTheme("dark".equals(theme) ? "dark" : "light");
        entity.setUpdatedAt(Instant.now());

        if (preferencesRepository != null) {
            return toPreferencesDto(preferencesRepository.save(entity), true);
        }
        fallbackPreferences.put(uid, entity);
        return toPreferencesDto(entity, true);
    }

    // ------------------------------------------------------------------ saved target stations

    public List<SavedStationDto> listSavedStations(String userId) {
        String uid = normalizeUserId(userId);
        if (stationRepository != null) {
            return stationRepository.findByUserIdOrderByDefaultStationDescSortOrderAscIdAsc(uid)
                .stream()
                .map(this::toStationDto)
                .toList();
        }
        List<UserSavedStationEntity> list = fallbackStations.getOrDefault(uid, List.of());
        synchronized (list) {
            return list.stream()
                .sorted(Comparator.comparing(UserSavedStationEntity::isDefaultStation).reversed()
                    .thenComparingInt(UserSavedStationEntity::getSortOrder)
                    .thenComparing(UserSavedStationEntity::getId))
                .map(this::toStationDto)
                .toList();
        }
    }

    @Transactional
    public SavedStationDto createSavedStation(String userId, SavedStationRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("Saved station payload is required");
        }
        String uid = normalizeUserId(userId);
        long existingCount = stationRepository != null
            ? stationRepository.countByUserId(uid)
            : fallbackStations.getOrDefault(uid, List.of()).size();
        if (existingCount >= MAX_SAVED_STATIONS_PER_USER) {
            throw new IllegalArgumentException("Maximum of " + MAX_SAVED_STATIONS_PER_USER + " saved target stations reached.");
        }

        String label = cleanText(req.label(), 64);
        String stationName = cleanText(req.stationName(), 128);
        if (label.isEmpty() || stationName.isEmpty()) {
            throw new IllegalArgumentException("Both label and stationName are required");
        }
        List<String> modes = sanitizeModes(req.transportModes(), false);
        int maxMins = clampInt(req.maxCommuteMins(), 45, 5, 240);
        boolean makeDefault = Boolean.TRUE.equals(req.isDefault()) || existingCount == 0;
        int sortOrder = req.sortOrder() != null ? req.sortOrder() : (int) existingCount;
        Instant now = Instant.now();

        if (makeDefault) {
            clearDefaultStation(uid, now);
        }

        UserSavedStationEntity entity = new UserSavedStationEntity();
        entity.setUserId(uid);
        entity.setLabel(label);
        entity.setStationName(stationName);
        entity.setTransportModes(String.join(",", modes));
        entity.setMaxCommuteMins(maxMins);
        entity.setDefaultStation(makeDefault);
        entity.setSortOrder(sortOrder);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);

        if (stationRepository != null) {
            return toStationDto(stationRepository.save(entity));
        }

        entity.setId(fallbackStationIdSeq.getAndIncrement());
        List<UserSavedStationEntity> list = fallbackStations.computeIfAbsent(
            uid, k -> Collections.synchronizedList(new ArrayList<>())
        );
        list.add(entity);
        return toStationDto(entity);
    }

    @Transactional
    public Optional<SavedStationDto> updateSavedStation(String userId, Long id, SavedStationRequest req) {
        if (id == null || id <= 0 || req == null) {
            return Optional.empty();
        }
        String uid = normalizeUserId(userId);
        Instant now = Instant.now();

        if (stationRepository != null) {
            Optional<UserSavedStationEntity> found = stationRepository.findByIdAndUserId(id, uid);
            if (found.isEmpty()) {
                return Optional.empty();
            }
            UserSavedStationEntity entity = found.get();
            boolean promoteDefault = Boolean.TRUE.equals(req.isDefault()) && !entity.isDefaultStation();
            if (promoteDefault) {
                clearDefaultStation(uid, now);
            }
            applyStationUpdates(entity, req, now);
            return Optional.of(toStationDto(stationRepository.save(entity)));
        }

        List<UserSavedStationEntity> list = fallbackStations.get(uid);
        if (list == null) {
            return Optional.empty();
        }
        synchronized (list) {
            UserSavedStationEntity target = list.stream()
                .filter(s -> id.equals(s.getId()) && uid.equals(s.getUserId()))
                .findFirst()
                .orElse(null);
            if (target == null) {
                return Optional.empty();
            }
            if (Boolean.TRUE.equals(req.isDefault()) && !target.isDefaultStation()) {
                for (UserSavedStationEntity s : list) {
                    if (s.isDefaultStation()) {
                        s.setDefaultStation(false);
                        s.setUpdatedAt(now);
                    }
                }
            }
            applyStationUpdates(target, req, now);
            return Optional.of(toStationDto(target));
        }
    }

    @Transactional
    public boolean deleteSavedStation(String userId, Long id) {
        if (id == null || id <= 0) {
            return false;
        }
        String uid = normalizeUserId(userId);
        if (stationRepository != null) {
            Optional<UserSavedStationEntity> found = stationRepository.findByIdAndUserId(id, uid);
            if (found.isEmpty()) {
                return false;
            }
            stationRepository.delete(found.get());
            return true;
        }
        List<UserSavedStationEntity> list = fallbackStations.get(uid);
        if (list == null) {
            return false;
        }
        synchronized (list) {
            return list.removeIf(s -> id.equals(s.getId()) && uid.equals(s.getUserId()));
        }
    }

    private void clearDefaultStation(String uid, Instant now) {
        if (stationRepository != null) {
            stationRepository.clearDefaultForUser(uid, now);
            return;
        }
        List<UserSavedStationEntity> list = fallbackStations.get(uid);
        if (list != null) {
            synchronized (list) {
                for (UserSavedStationEntity s : list) {
                    if (s.isDefaultStation()) {
                        s.setDefaultStation(false);
                        s.setUpdatedAt(now);
                    }
                }
            }
        }
    }

    private void applyStationUpdates(UserSavedStationEntity entity, SavedStationRequest req, Instant now) {
        String label = cleanText(req.label(), 64);
        String stationName = cleanText(req.stationName(), 128);
        if (label.isEmpty() || stationName.isEmpty()) {
            throw new IllegalArgumentException("Both label and stationName are required");
        }
        entity.setLabel(label);
        entity.setStationName(stationName);
        if (req.transportModes() != null) {
            entity.setTransportModes(String.join(",", sanitizeModes(req.transportModes(), false)));
        }
        if (req.maxCommuteMins() != null) {
            entity.setMaxCommuteMins(clampInt(req.maxCommuteMins(), 45, 5, 240));
        }
        if (req.isDefault() != null) {
            entity.setDefaultStation(req.isDefault());
        }
        if (req.sortOrder() != null) {
            entity.setSortOrder(req.sortOrder());
        }
        entity.setUpdatedAt(now);
    }

    // ------------------------------------------------------------------ mapping & helpers

    private UserPreferencesDto toPreferencesDto(UserPreferencesEntity e, boolean customized) {
        List<String> primaryModes = fromJsonList(e.getTransportModesJson(), DEFAULT_TRANSPORT_MODES);
        List<String> secondModes = fromJsonList(e.getSecondTransportModesJson(), DEFAULT_TRANSPORT_MODES);
        List<String> propTypes = fromJsonList(e.getPropertyTypesJson(), DEFAULT_PROPERTY_TYPES);
        List<SearchFilterRequest.CriterionWeight> criteria = null;
        if (e.getDynamicCriteriaJson() != null) {
            try {
                criteria = objectMapper.readValue(
                    e.getDynamicCriteriaJson(),
                    new TypeReference<List<SearchFilterRequest.CriterionWeight>>() {}
                );
            } catch (Exception ex) {
                log.debug("Failed parsing dynamic_criteria_json for {}: {}", e.getUserId(), ex.getMessage());
            }
        }
        return new UserPreferencesDto(
            e.getCenterLocation(),
            e.getRadiusMiles(),
            e.getMaxDoorCommuteMins(),
            primaryModes,
            e.getMinServicesPerHour(),
            e.getSecondCenterLocation() != null ? e.getSecondCenterLocation() : "",
            e.getMaxSecondCommuteMins(),
            secondModes,
            e.getMaxPrice(),
            e.getMinBedrooms(),
            propTypes,
            e.getPortalProvider() != null ? e.getPortalProvider() : "rightmove",
            e.isRequireFreeStationParking(),
            e.isRequireStepFreeCategoryA(),
            e.getOffersOverPremiumPct(),
            e.getDepositPct(),
            e.isFirstTimeBuyer(),
            e.isAdditionalDwelling(),
            e.getMaxUpfrontCashGbp(),
            criteria,
            "dark".equalsIgnoreCase(e.getTheme()) ? "dark" : "light",
            customized
        );
    }

    private SavedStationDto toStationDto(UserSavedStationEntity s) {
        List<String> modes = new ArrayList<>();
        if (s.getTransportModes() != null && !s.getTransportModes().isBlank()) {
            for (String m : s.getTransportModes().split(",")) {
                String trimmed = m.trim();
                if (VALID_TRANSPORT_MODES.contains(trimmed) && !modes.contains(trimmed)) {
                    modes.add(trimmed);
                }
            }
        }
        if (modes.isEmpty()) {
            modes = DEFAULT_TRANSPORT_MODES;
        }
        return new SavedStationDto(
            s.getId(),
            s.getLabel(),
            s.getStationName(),
            modes,
            s.getMaxCommuteMins(),
            s.isDefaultStation(),
            s.getSortOrder(),
            s.getUpdatedAt()
        );
    }

    private List<String> sanitizeModes(List<String> input, boolean allowEmpty) {
        if (input == null) {
            return DEFAULT_TRANSPORT_MODES;
        }
        List<String> filtered = input.stream()
            .filter(Objects::nonNull)
            .map(String::trim)
            .filter(VALID_TRANSPORT_MODES::contains)
            .distinct()
            .toList();
        return (!allowEmpty && filtered.isEmpty()) ? DEFAULT_TRANSPORT_MODES : filtered;
    }

    private List<String> sanitizePropertyTypes(List<String> input) {
        if (input == null) {
            return DEFAULT_PROPERTY_TYPES;
        }
        return input.stream()
            .filter(Objects::nonNull)
            .map(String::trim)
            .filter(VALID_PROPERTY_TYPES::contains)
            .distinct()
            .toList();
    }

    private List<SearchFilterRequest.CriterionWeight> sanitizeCriteria(List<SearchFilterRequest.CriterionWeight> input) {
        if (input == null) {
            return List.of();
        }
        Set<String> validPriorities = Set.of("MUST_HAVE", "HIGH", "MEDIUM", "NICE_TO_HAVE");
        List<SearchFilterRequest.CriterionWeight> out = new ArrayList<>();
        for (SearchFilterRequest.CriterionWeight c : input) {
            if (c == null || c.rule() == null || c.rule().isBlank()) continue;
            String rule = cleanText(c.rule(), 200);
            String priority = c.priority() != null ? c.priority().trim().toUpperCase(Locale.ROOT) : "HIGH";
            out.add(new SearchFilterRequest.CriterionWeight(
                rule,
                validPriorities.contains(priority) ? priority : "HIGH"
            ));
            if (out.size() >= 25) break;
        }
        return out;
    }

    private List<String> fromJsonList(String json, List<String> fallback) {
        if (json == null || json.isBlank()) {
            return fallback;
        }
        try {
            List<String> parsed = objectMapper.readValue(json, new TypeReference<List<String>>() {});
            return parsed != null ? parsed : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    private String toJson(Object value, String fallback) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String cleanText(String s, int maxLen) {
        if (s == null) return "";
        String trimmed = s.trim();
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    private static int clampInt(Integer val, int fallback, int min, int max) {
        if (val == null) return fallback;
        return Math.max(min, Math.min(max, val));
    }

    private static double clampDouble(double val, double min, double max) {
        return Math.max(min, Math.min(max, val));
    }
}
