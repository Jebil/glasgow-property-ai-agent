package com.glasgow.propertyagent.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

@Entity
@Getter
@Setter
@Table(name = "user_saved_stations")
public class UserSavedStationEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false, length = 64)
    private String userId;

    @Column(name = "label", nullable = false, length = 64)
    private String label;

    @Column(name = "station_name", nullable = false, length = 128)
    private String stationName;

    @Column(name = "transport_modes", nullable = false, length = 64)
    private String transportModes = "Train,Subway,Bus";

    @Column(name = "max_commute_mins", nullable = false)
    private int maxCommuteMins = 45;

    @Column(name = "is_default", nullable = false)
    private boolean defaultStation = false;

    @Column(name = "sort_order", nullable = false)
    private int sortOrder = 0;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();
}
