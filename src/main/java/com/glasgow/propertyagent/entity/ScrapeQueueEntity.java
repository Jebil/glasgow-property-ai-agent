package com.glasgow.propertyagent.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

/**
 * Persistent queue entry tracking a discovered property listing through
 * QUEUED -> IN_PROGRESS -> COMPLETED / FAILED across JVM restarts.
 */
@Entity
@Getter
@Setter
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
}
