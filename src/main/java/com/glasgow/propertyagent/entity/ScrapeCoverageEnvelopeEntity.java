package com.glasgow.propertyagent.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "scrape_coverage_envelopes")
public class ScrapeCoverageEnvelopeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "coverage_id")
    private Long coverageId;

    @Column(name = "center_location", nullable = false, length = 128)
    private String centerLocation;

    @Column(name = "center_lat", nullable = false)
    private double centerLat;

    @Column(name = "center_lon", nullable = false)
    private double centerLon;

    @Column(name = "radius_miles", nullable = false)
    private double radiusMiles;

    @Column(name = "portal_provider", nullable = false, length = 32)
    private String portalProvider = "all";

    @Column(name = "property_types_json", nullable = false, columnDefinition = "TEXT")
    private String propertyTypesJson = "[]";

    @Column(name = "max_price", nullable = false)
    private int maxPrice = 0;

    @Column(name = "min_bedrooms", nullable = false)
    private int minBedrooms = 0;

    @Column(name = "covered_at", nullable = false)
    private Instant coveredAt = Instant.now();

    public ScrapeCoverageEnvelopeEntity() {}

    public Long getCoverageId() { return coverageId; }
    public void setCoverageId(Long coverageId) { this.coverageId = coverageId; }

    public String getCenterLocation() { return centerLocation; }
    public void setCenterLocation(String centerLocation) { this.centerLocation = centerLocation; }

    public double getCenterLat() { return centerLat; }
    public void setCenterLat(double centerLat) { this.centerLat = centerLat; }

    public double getCenterLon() { return centerLon; }
    public void setCenterLon(double centerLon) { this.centerLon = centerLon; }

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

    public Instant getCoveredAt() { return coveredAt; }
    public void setCoveredAt(Instant coveredAt) { this.coveredAt = coveredAt; }
}
