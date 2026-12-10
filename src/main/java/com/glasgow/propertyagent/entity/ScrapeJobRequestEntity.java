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
@Table(name = "scrape_job_requests")
public class ScrapeJobRequestEntity {

    public static final String STATUS_QUEUED = "QUEUED";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_CANCELLED = "CANCELLED";

    public static final String SOURCE_MANUAL = "MANUAL";
    public static final String SOURCE_ADMIN = "ADMIN";
    public static final String SOURCE_DAILY_SCHEDULE = "DAILY_SCHEDULE";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "job_id")
    private Long jobId;

    @Column(name = "requested_by_user_id", nullable = false, length = 64)
    private String requestedByUserId;

    @Column(name = "status", nullable = false, length = 24)
    private String status = STATUS_QUEUED;

    @Column(name = "bypass_user_limit", nullable = false)
    private boolean bypassUserLimit = false;

    @Column(name = "center_location", nullable = false, length = 128)
    private String centerLocation;

    @Column(name = "center_lat")
    private Double centerLat;

    @Column(name = "center_lon")
    private Double centerLon;

    @Column(name = "radius_miles", nullable = false)
    private double radiusMiles = 15.0;

    @Column(name = "portal_provider", nullable = false, length = 32)
    private String portalProvider = "all";

    @Column(name = "property_types_json", nullable = false, columnDefinition = "TEXT")
    private String propertyTypesJson = "[]";

    @Column(name = "max_price", nullable = false)
    private int maxPrice = 0;

    @Column(name = "min_bedrooms", nullable = false)
    private int minBedrooms = 0;

    @Column(name = "source", nullable = false, length = 24)
    private String source = SOURCE_MANUAL;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    @Column(name = "newly_indexed_count", nullable = false)
    private int newlyIndexedCount = 0;

    @Column(name = "result_summary", length = 500)
    private String resultSummary;

    @Column(name = "error_message", length = 1000)
    private String errorMessage;
}
