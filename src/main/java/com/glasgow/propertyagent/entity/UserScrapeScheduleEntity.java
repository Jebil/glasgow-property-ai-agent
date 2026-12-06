package com.glasgow.propertyagent.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.time.LocalDate;

@Entity
@Table(name = "user_scrape_schedules")
public class UserScrapeScheduleEntity {

    @Id
    @Column(name = "user_id", nullable = false, length = 64)
    private String userId;

    @Column(name = "enabled", nullable = false)
    private boolean enabled = true;

    @Column(name = "run_hour_uk", nullable = false)
    private int runHourUk = 4;

    @Column(name = "center_location", nullable = false, length = 128)
    private String centerLocation = "Glasgow Central";

    @Column(name = "center_lat")
    private Double centerLat;

    @Column(name = "center_lon")
    private Double centerLon;

    @Column(name = "radius_miles", nullable = false)
    private double radiusMiles = 15.0;

    @Column(name = "portal_provider", nullable = false, length = 32)
    private String portalProvider = "all";

    @Column(name = "property_types_json", nullable = false, columnDefinition = "TEXT")
    private String propertyTypesJson = "[\"Detached\",\"Semi-Detached\",\"Bungalow\"]";

    @Column(name = "max_price", nullable = false)
    private int maxPrice = 0;

    @Column(name = "min_bedrooms", nullable = false)
    private int minBedrooms = 0;

    @Column(name = "last_triggered_on")
    private LocalDate lastTriggeredOn;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    public UserScrapeScheduleEntity() {}

    public String getUserId() { return userId; }
    public void setUserId(String userId) { this.userId = userId; }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public int getRunHourUk() { return runHourUk; }
    public void setRunHourUk(int runHourUk) { this.runHourUk = runHourUk; }

    public String getCenterLocation() { return centerLocation; }
    public void setCenterLocation(String centerLocation) { this.centerLocation = centerLocation; }

    public Double getCenterLat() { return centerLat; }
    public void setCenterLat(Double centerLat) { this.centerLat = centerLat; }

    public Double getCenterLon() { return centerLon; }
    public void setCenterLon(Double centerLon) { this.centerLon = centerLon; }

    public double getRadiusMiles() { return radiusMiles; }
    public void setRadiusMiles(double radiusMiles) { this.radiusMiles = radiusMiles; }

    public String getPortalProvider() { return portalProvider; }
    public void setPortalProvider(String portalProvider) { this.portalProvider = portalProvider; }

    public String getPropertyTypesJson() { return propertyTypesJson; }
    public void setPropertyTypesJson(String propertyTypesJson) { this.propertyTypesJson = propertyTypesJson; }

    public int getMaxPrice() { return maxPrice; }
    public void setMaxPrice(int maxPrice) { this.maxPrice = maxPrice; }

    public int getMinBedrooms() { return minBedrooms; }
    public void setMinBedrooms(int minBedrooms) { this.minBedrooms = minBedrooms; }

    public LocalDate getLastTriggeredOn() { return lastTriggeredOn; }
    public void setLastTriggeredOn(LocalDate lastTriggeredOn) { this.lastTriggeredOn = lastTriggeredOn; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
