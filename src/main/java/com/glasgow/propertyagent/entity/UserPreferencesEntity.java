package com.glasgow.propertyagent.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "user_preferences")
public class UserPreferencesEntity {

    @Id
    @Column(name = "user_id", nullable = false, length = 64)
    private String userId;

    @Column(name = "center_location", nullable = false, length = 128)
    private String centerLocation = "Glasgow Central";

    @Column(name = "radius_miles", nullable = false)
    private double radiusMiles = 15.0;

    @Column(name = "max_door_commute_mins", nullable = false)
    private int maxDoorCommuteMins = 45;

    @Column(name = "transport_modes_json", nullable = false, columnDefinition = "TEXT")
    private String transportModesJson = "[\"Train\",\"Subway\",\"Bus\"]";

    @Column(name = "min_services_per_hour", nullable = false)
    private int minServicesPerHour = 2;

    @Column(name = "second_center_location", nullable = false, length = 128)
    private String secondCenterLocation = "";

    @Column(name = "max_second_commute_mins", nullable = false)
    private int maxSecondCommuteMins = 45;

    @Column(name = "second_transport_modes_json", nullable = false, columnDefinition = "TEXT")
    private String secondTransportModesJson = "[\"Train\",\"Subway\",\"Bus\"]";

    @Column(name = "max_price", nullable = false)
    private int maxPrice = 500_000;

    @Column(name = "min_bedrooms", nullable = false)
    private int minBedrooms = 1;

    @Column(name = "property_types_json", nullable = false, columnDefinition = "TEXT")
    private String propertyTypesJson = "[\"Detached\",\"Semi-Detached\",\"Bungalow\"]";

    @Column(name = "portal_provider", nullable = false, length = 32)
    private String portalProvider = "rightmove";

    @Column(name = "require_free_station_parking", nullable = false)
    private boolean requireFreeStationParking = false;

    @Column(name = "require_step_free_category_a", nullable = false)
    private boolean requireStepFreeCategoryA = false;

    @Column(name = "offers_over_premium_pct")
    private Integer offersOverPremiumPct;

    @Column(name = "deposit_pct", nullable = false)
    private int depositPct = 15;

    @Column(name = "first_time_buyer", nullable = false)
    private boolean firstTimeBuyer = false;

    @Column(name = "additional_dwelling", nullable = false)
    private boolean additionalDwelling = false;

    @Column(name = "max_upfront_cash_gbp", nullable = false)
    private int maxUpfrontCashGbp = 0;

    @Column(name = "dynamic_criteria_json", columnDefinition = "TEXT")
    private String dynamicCriteriaJson;

    @Column(name = "theme", nullable = false, length = 16)
    private String theme = "light";

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    public UserPreferencesEntity() {}

    public String getUserId() { return userId; }
    public void setUserId(String userId) { this.userId = userId; }

    public String getCenterLocation() { return centerLocation; }
    public void setCenterLocation(String centerLocation) { this.centerLocation = centerLocation; }

    public double getRadiusMiles() { return radiusMiles; }
    public void setRadiusMiles(double radiusMiles) { this.radiusMiles = radiusMiles; }

    public int getMaxDoorCommuteMins() { return maxDoorCommuteMins; }
    public void setMaxDoorCommuteMins(int maxDoorCommuteMins) { this.maxDoorCommuteMins = maxDoorCommuteMins; }

    public String getTransportModesJson() { return transportModesJson; }
    public void setTransportModesJson(String transportModesJson) { this.transportModesJson = transportModesJson; }

    public int getMinServicesPerHour() { return minServicesPerHour; }
    public void setMinServicesPerHour(int minServicesPerHour) { this.minServicesPerHour = minServicesPerHour; }

    public String getSecondCenterLocation() { return secondCenterLocation; }
    public void setSecondCenterLocation(String secondCenterLocation) { this.secondCenterLocation = secondCenterLocation; }

    public int getMaxSecondCommuteMins() { return maxSecondCommuteMins; }
    public void setMaxSecondCommuteMins(int maxSecondCommuteMins) { this.maxSecondCommuteMins = maxSecondCommuteMins; }

    public String getSecondTransportModesJson() { return secondTransportModesJson; }
    public void setSecondTransportModesJson(String secondTransportModesJson) { this.secondTransportModesJson = secondTransportModesJson; }

    public int getMaxPrice() { return maxPrice; }
    public void setMaxPrice(int maxPrice) { this.maxPrice = maxPrice; }

    public int getMinBedrooms() { return minBedrooms; }
    public void setMinBedrooms(int minBedrooms) { this.minBedrooms = minBedrooms; }

    public String getPropertyTypesJson() { return propertyTypesJson; }
    public void setPropertyTypesJson(String propertyTypesJson) { this.propertyTypesJson = propertyTypesJson; }

    public String getPortalProvider() { return portalProvider; }
    public void setPortalProvider(String portalProvider) { this.portalProvider = portalProvider; }

    public boolean isRequireFreeStationParking() { return requireFreeStationParking; }
    public void setRequireFreeStationParking(boolean requireFreeStationParking) { this.requireFreeStationParking = requireFreeStationParking; }

    public boolean isRequireStepFreeCategoryA() { return requireStepFreeCategoryA; }
    public void setRequireStepFreeCategoryA(boolean requireStepFreeCategoryA) { this.requireStepFreeCategoryA = requireStepFreeCategoryA; }

    public Integer getOffersOverPremiumPct() { return offersOverPremiumPct; }
    public void setOffersOverPremiumPct(Integer offersOverPremiumPct) { this.offersOverPremiumPct = offersOverPremiumPct; }

    public int getDepositPct() { return depositPct; }
    public void setDepositPct(int depositPct) { this.depositPct = depositPct; }

    public boolean isFirstTimeBuyer() { return firstTimeBuyer; }
    public void setFirstTimeBuyer(boolean firstTimeBuyer) { this.firstTimeBuyer = firstTimeBuyer; }

    public boolean isAdditionalDwelling() { return additionalDwelling; }
    public void setAdditionalDwelling(boolean additionalDwelling) { this.additionalDwelling = additionalDwelling; }

    public int getMaxUpfrontCashGbp() { return maxUpfrontCashGbp; }
    public void setMaxUpfrontCashGbp(int maxUpfrontCashGbp) { this.maxUpfrontCashGbp = maxUpfrontCashGbp; }

    public String getDynamicCriteriaJson() { return dynamicCriteriaJson; }
    public void setDynamicCriteriaJson(String dynamicCriteriaJson) { this.dynamicCriteriaJson = dynamicCriteriaJson; }

    public String getTheme() { return theme; }
    public void setTheme(String theme) { this.theme = theme; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
