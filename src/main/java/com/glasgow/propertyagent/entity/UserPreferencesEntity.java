package com.glasgow.propertyagent.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

@Entity
@Getter
@Setter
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
}
