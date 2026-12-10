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
}
