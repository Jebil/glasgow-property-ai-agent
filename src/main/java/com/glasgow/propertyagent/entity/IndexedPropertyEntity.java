package com.glasgow.propertyagent.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

@Entity
@Getter
@Setter
@Table(name = "indexed_properties", indexes = {
    @Index(name = "idx_prop_filter", columnList = "propertyType, priceGbp, bedrooms"),
    @Index(name = "idx_prop_coords", columnList = "latitude, longitude"),
    @Index(name = "idx_prop_station", columnList = "nearestStationName"),
    @Index(name = "idx_prop_indexed_at", columnList = "indexedAt")
})
public class IndexedPropertyEntity {

    @Id
    private String listingId;

    private String title;
    private String address;
    private String propertyType;
    private int priceGbp;
    private Integer previousPriceGbp;
    private String priceQualifier;
    private Instant priceChangedAt;
    private Instant lastSeenAt;
    private int bedrooms;
    private double distanceFromGlasgowCentralMiles;
    private Double latitude;
    private Double longitude;

    @Column(length = 1000)
    private String rightmoveUrl;

    @Column(length = 1000)
    private String thumbnailUrl;

    @Column(length = 1000)
    private String floorplanUrl;

    @Column(length = 8000)
    private String rawDescription;

    private String nearestStationName;
    private double distanceToStationMiles;
    private int fastestTrainMins;
    private int estimatedDoorToCentralMins;
    private boolean stationFreeParking;
    private String stationAccessibilityCategory;

    // Bus transit fields (resolved at index time to prevent network calls during ranking)
    private String nearestBusStopName;
    private Double distanceToBusStopMiles;
    private Integer walkToBusStopMins;
    private Integer busFrequencyPeakPerHour;
    private String busRouteRefs;
    private String busPrimaryOperator;
    private Boolean busOsmVerified;

    // Convenience boolean columns for ultra-fast SQL pre-filtering
    private boolean hasDownstairsWc;
    private boolean hasMasterEnsuite;
    private boolean directGardenAccessFromLiving;

    @Column(columnDefinition = "TEXT")
    private String metadataJson;

    @Column(columnDefinition = "TEXT")
    private String allImagesJson;

    @Column(columnDefinition = "TEXT")
    private String allFloorplansJson;

    @Column(columnDefinition = "TEXT")
    private String llmResponseLog;

    private Integer downloadedImageCount;

    // Provenance of extracted metadata (N2: VISION_LLM, TEXT_LLM, HEURISTIC)
    private String metadataSource;
    private String metadataModel;
    private Instant analyzedAt;

    private Instant indexedAt;

    public double getLatitude() { return latitude == null ? 0.0 : latitude; }
    public double getLongitude() { return longitude == null ? 0.0 : longitude; }
    public int getDownloadedImageCount() { return downloadedImageCount == null ? 0 : downloadedImageCount; }
}
