package com.glasgow.propertyagent.service.schedule;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Type-safe ConfigurationProperties binding for daily scheduled property fetches (B4-01).
 * Properly binds YAML lists under `property-agent.schedule.property-types`.
 */
@Component
@ConfigurationProperties(prefix = "property-agent.schedule")
public class DailyFetchScheduleProperties {

    private volatile boolean enabled = true;
    private volatile String cron = "0 0 4 * * *";
    private volatile String centerLocation = "Glasgow Central";
    private volatile double radiusMiles = 15.0;
    private volatile String portalProvider = "all";
    private volatile int maxPrice = 0;
    private volatile int minBedrooms = 0;
    private volatile List<String> propertyTypes = List.of("Detached", "Semi-Detached", "Bungalow");

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getCron() {
        return cron;
    }

    public void setCron(String cron) {
        if (cron != null && !cron.isBlank()) {
            this.cron = cron.trim();
        }
    }

    public String getCenterLocation() {
        return centerLocation;
    }

    public void setCenterLocation(String centerLocation) {
        if (centerLocation != null && !centerLocation.isBlank()) {
            this.centerLocation = centerLocation.trim();
        }
    }

    public double getRadiusMiles() {
        return radiusMiles;
    }

    private static final Set<String> VALID_PROVIDERS = Set.of("all", "rightmove", "onthemarket");

    public void setRadiusMiles(double radiusMiles) {
        if (Double.isFinite(radiusMiles) && radiusMiles > 0.0) {
            this.radiusMiles = Math.max(0.5, Math.min(50.0, radiusMiles));
        }
    }

    public String getPortalProvider() {
        return portalProvider;
    }

    public void setPortalProvider(String portalProvider) {
        if (portalProvider != null && !portalProvider.isBlank()) {
            String normalized = portalProvider.trim().toLowerCase(Locale.ROOT);
            if (VALID_PROVIDERS.contains(normalized)) {
                this.portalProvider = normalized;
            }
        }
    }

    public int getMaxPrice() {
        return maxPrice;
    }

    public void setMaxPrice(int maxPrice) {
        this.maxPrice = Math.max(0, maxPrice);
    }

    public int getMinBedrooms() {
        return minBedrooms;
    }

    public void setMinBedrooms(int minBedrooms) {
        this.minBedrooms = Math.max(0, minBedrooms);
    }

    public List<String> getPropertyTypes() {
        return propertyTypes;
    }

    public void setPropertyTypes(List<String> propertyTypes) {
        if (propertyTypes == null) {
            this.propertyTypes = List.of();
        } else {
            this.propertyTypes = propertyTypes.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .toList();
        }
    }
}
