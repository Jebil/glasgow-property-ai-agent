package com.glasgow.propertyagent.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Persistent queue entry tracking a discovered property listing through
 * QUEUED -> IN_PROGRESS -> COMPLETED / FAILED across JVM restarts.
 */
@Entity
@Table(name = "scrape_queue")
public class ScrapeQueueEntity {

    public static final String STATUS_QUEUED = "QUEUED";
    public static final String STATUS_IN_PROGRESS = "IN_PROGRESS";
    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_FAILED = "FAILED";

    @Id
    @Column(name = "listing_id", nullable = false, length = 64)
    private String listingId;

    @Column(name = "portal", nullable = false, length = 32)
    private String portal;

    @Column(name = "status", nullable = false, length = 24)
    private String status = STATUS_QUEUED;

    @Column(name = "corridor_name", nullable = false, length = 128)
    private String corridorName = "";

    @Column(name = "corridor_idx", nullable = false)
    private int corridorIdx = 1;

    @Column(name = "total_corridors", nullable = false)
    private int totalCorridors = 1;

    @Column(name = "human_page", nullable = false)
    private int humanPage = 1;

    @Column(name = "center_location", nullable = false, length = 128)
    private String centerLocation = "Glasgow Central";

    @Column(name = "radius_miles", nullable = false)
    private double radiusMiles = 15.0;

    @Column(name = "address", length = 255)
    private String address;

    @Column(name = "price_gbp", nullable = false)
    private int priceGbp = 0;

    @Column(name = "property_type", length = 64)
    private String propertyType;

    @Column(name = "bedrooms", nullable = false)
    private int bedrooms = 0;

    @Column(name = "candidate_json", nullable = false, columnDefinition = "TEXT")
    private String candidateJson;

    @Column(name = "attempts", nullable = false)
    private int attempts = 0;

    @Column(name = "last_error", length = 1000)
    private String lastError;

    @Column(name = "discovered_at", nullable = false)
    private Instant discoveredAt;

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public String getListingId() { return listingId; }
    public void setListingId(String listingId) { this.listingId = listingId; }

    public String getPortal() { return portal; }
    public void setPortal(String portal) { this.portal = portal; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getCorridorName() { return corridorName; }
    public void setCorridorName(String corridorName) { this.corridorName = corridorName; }

    public int getCorridorIdx() { return corridorIdx; }
    public void setCorridorIdx(int corridorIdx) { this.corridorIdx = corridorIdx; }

    public int getTotalCorridors() { return totalCorridors; }
    public void setTotalCorridors(int totalCorridors) { this.totalCorridors = totalCorridors; }

    public int getHumanPage() { return humanPage; }
    public void setHumanPage(int humanPage) { this.humanPage = humanPage; }

    public String getCenterLocation() { return centerLocation; }
    public void setCenterLocation(String centerLocation) { this.centerLocation = centerLocation; }

    public double getRadiusMiles() { return radiusMiles; }
    public void setRadiusMiles(double radiusMiles) { this.radiusMiles = radiusMiles; }

    public String getAddress() { return address; }
    public void setAddress(String address) { this.address = address; }

    public int getPriceGbp() { return priceGbp; }
    public void setPriceGbp(int priceGbp) { this.priceGbp = priceGbp; }

    public String getPropertyType() { return propertyType; }
    public void setPropertyType(String propertyType) { this.propertyType = propertyType; }

    public int getBedrooms() { return bedrooms; }
    public void setBedrooms(int bedrooms) { this.bedrooms = bedrooms; }

    public String getCandidateJson() { return candidateJson; }
    public void setCandidateJson(String candidateJson) { this.candidateJson = candidateJson; }

    public int getAttempts() { return attempts; }
    public void setAttempts(int attempts) { this.attempts = attempts; }

    public String getLastError() { return lastError; }
    public void setLastError(String lastError) { this.lastError = lastError; }

    public Instant getDiscoveredAt() { return discoveredAt; }
    public void setDiscoveredAt(Instant discoveredAt) { this.discoveredAt = discoveredAt; }

    public Instant getStartedAt() { return startedAt; }
    public void setStartedAt(Instant startedAt) { this.startedAt = startedAt; }

    public Instant getCompletedAt() { return completedAt; }
    public void setCompletedAt(Instant completedAt) { this.completedAt = completedAt; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
