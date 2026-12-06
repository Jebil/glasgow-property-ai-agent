package com.glasgow.propertyagent.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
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

    public UserSavedStationEntity() {}

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getUserId() { return userId; }
    public void setUserId(String userId) { this.userId = userId; }

    public String getLabel() { return label; }
    public void setLabel(String label) { this.label = label; }

    public String getStationName() { return stationName; }
    public void setStationName(String stationName) { this.stationName = stationName; }

    public String getTransportModes() { return transportModes; }
    public void setTransportModes(String transportModes) { this.transportModes = transportModes; }

    public int getMaxCommuteMins() { return maxCommuteMins; }
    public void setMaxCommuteMins(int maxCommuteMins) { this.maxCommuteMins = maxCommuteMins; }

    public boolean isDefaultStation() { return defaultStation; }
    public void setDefaultStation(boolean defaultStation) { this.defaultStation = defaultStation; }

    public int getSortOrder() { return sortOrder; }
    public void setSortOrder(int sortOrder) { this.sortOrder = sortOrder; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
