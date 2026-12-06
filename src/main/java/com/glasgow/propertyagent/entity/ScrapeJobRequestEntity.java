package com.glasgow.propertyagent.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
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

    public ScrapeJobRequestEntity() {}

    public Long getJobId() { return jobId; }
    public void setJobId(Long jobId) { this.jobId = jobId; }

    public String getRequestedByUserId() { return requestedByUserId; }
    public void setRequestedByUserId(String requestedByUserId) { this.requestedByUserId = requestedByUserId; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public boolean isBypassUserLimit() { return bypassUserLimit; }
    public void setBypassUserLimit(boolean bypassUserLimit) { this.bypassUserLimit = bypassUserLimit; }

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

    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getStartedAt() { return startedAt; }
    public void setStartedAt(Instant startedAt) { this.startedAt = startedAt; }

    public Instant getFinishedAt() { return finishedAt; }
    public void setFinishedAt(Instant finishedAt) { this.finishedAt = finishedAt; }

    public int getNewlyIndexedCount() { return newlyIndexedCount; }
    public void setNewlyIndexedCount(int newlyIndexedCount) { this.newlyIndexedCount = newlyIndexedCount; }

    public String getResultSummary() { return resultSummary; }
    public void setResultSummary(String resultSummary) { this.resultSummary = resultSummary; }

    public String getErrorMessage() { return errorMessage; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
}
