package com.glasgow.propertyagent.repository;

import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface IndexedPropertyRepository extends JpaRepository<IndexedPropertyEntity, String> {

    interface ListingPriceSnapshot {
        String getListingId();
        int getPriceGbp();
        Integer getPreviousPriceGbp();
        String getPriceQualifier();
    }

    interface ListingDedupeProjection {
        String getListingId();
        String getAddress();
        String getPropertyType();
        int getBedrooms();
        int getPriceGbp();
        Double getLatitude();
        Double getLongitude();
    }

    interface StationUpgradeProjection {
        String getListingId();
        String getAddress();
        Double getLatitude();
        Double getLongitude();
        double getDistanceFromGlasgowCentralMiles();
        String getNearestStationName();
        double getDistanceToStationMiles();
        int getFastestTrainMins();
        int getEstimatedDoorToCentralMins();
        boolean isStationFreeParking();
        String getStationAccessibilityCategory();
        String getNearestBusStopName();
    }

    @Query("SELECT p.listingId FROM IndexedPropertyEntity p")
    List<String> findAllListingIds();

    @Query("""
        SELECT p.listingId
        FROM IndexedPropertyEntity p
        WHERE p.metadataSource IS NULL
           OR UPPER(p.metadataSource) = 'HEURISTIC'
           OR UPPER(p.metadataSource) = 'TEXT_LLM'
           OR p.downloadedImageCount = 0
           OR p.llmResponseLog LIKE '%JSON SYNTHESIS FALLBACK%'
        """)
    List<String> findFailedReanalysisListingIds();

    @Query("SELECT p.priceGbp FROM IndexedPropertyEntity p WHERE p.listingId = :listingId")
    Optional<Integer> findPriceGbpByListingId(@Param("listingId") String listingId);

    @Query("""
        SELECT p.listingId AS listingId,
               p.address AS address,
               p.latitude AS latitude,
               p.longitude AS longitude,
               p.distanceFromGlasgowCentralMiles AS distanceFromGlasgowCentralMiles,
               p.nearestStationName AS nearestStationName,
               p.distanceToStationMiles AS distanceToStationMiles,
               p.fastestTrainMins AS fastestTrainMins,
               p.estimatedDoorToCentralMins AS estimatedDoorToCentralMins,
               p.stationFreeParking AS stationFreeParking,
               p.stationAccessibilityCategory AS stationAccessibilityCategory,
               p.nearestBusStopName AS nearestBusStopName
        FROM IndexedPropertyEntity p
        """)
    List<StationUpgradeProjection> findAllStationUpgradeProjections();

    @Modifying
    @Transactional
    @Query("""
        UPDATE IndexedPropertyEntity p
        SET p.nearestStationName = :stationName,
            p.distanceToStationMiles = :distanceMiles,
            p.fastestTrainMins = :fastestTrainMins,
            p.estimatedDoorToCentralMins = :doorToCentralMins,
            p.stationFreeParking = :freeParking,
            p.stationAccessibilityCategory = :accessCat
        WHERE p.listingId = :listingId
        """)
    int updateStationFields(
            @Param("listingId") String listingId,
            @Param("stationName") String stationName,
            @Param("distanceMiles") double distanceMiles,
            @Param("fastestTrainMins") int fastestTrainMins,
            @Param("doorToCentralMins") int doorToCentralMins,
            @Param("freeParking") boolean freeParking,
            @Param("accessCat") String accessCat
    );

    @Modifying
    @Transactional
    @Query("""
        UPDATE IndexedPropertyEntity p
        SET p.nearestBusStopName = :busStopName,
            p.distanceToBusStopMiles = :busDistMiles,
            p.walkToBusStopMins = :walkMins,
            p.busFrequencyPeakPerHour = :freqPerHour,
            p.busRouteRefs = :busRouteRefs,
            p.busPrimaryOperator = :primaryOp,
            p.busOsmVerified = :osmVerified
        WHERE p.listingId = :listingId
        """)
    int updateBusFields(
            @Param("listingId") String listingId,
            @Param("busStopName") String busStopName,
            @Param("busDistMiles") Double busDistMiles,
            @Param("walkMins") Integer walkMins,
            @Param("freqPerHour") Integer freqPerHour,
            @Param("busRouteRefs") String busRouteRefs,
            @Param("primaryOp") String primaryOp,
            @Param("osmVerified") Boolean osmVerified
    );

    @Query("SELECT p.listingId AS listingId, p.priceGbp AS priceGbp, p.previousPriceGbp AS previousPriceGbp, p.priceQualifier AS priceQualifier FROM IndexedPropertyEntity p")
    List<ListingPriceSnapshot> findAllPriceSnapshots();

    @Query("""
        SELECT p.listingId AS listingId, p.address AS address, p.propertyType AS propertyType,
               p.bedrooms AS bedrooms, p.priceGbp AS priceGbp, p.latitude AS latitude, p.longitude AS longitude
        FROM IndexedPropertyEntity p
        """)
    List<ListingDedupeProjection> findAllDedupeProjections();

    @Modifying
    @Transactional
    @Query("UPDATE IndexedPropertyEntity p SET p.priceQualifier = :priceQualifier, p.lastSeenAt = :seenAt WHERE p.listingId = :listingId")
    int updateListingQualifierOnly(
            @Param("listingId") String listingId,
            @Param("priceQualifier") String priceQualifier,
            @Param("seenAt") Instant seenAt
    );

    @Query("SELECT p.metadataJson FROM IndexedPropertyEntity p WHERE p.metadataJson IS NOT NULL")
    List<String> findAllMetadataJson();

    @Modifying
    @Transactional
    @Query("""
        UPDATE IndexedPropertyEntity p
        SET p.previousPriceGbp = :previousPriceGbp,
            p.priceGbp = :newPriceGbp,
            p.priceQualifier = :priceQualifier,
            p.priceChangedAt = :changedAt,
            p.lastSeenAt = :seenAt
        WHERE p.listingId = :listingId
    """)
    int updateListingPriceChange(
            @Param("listingId") String listingId,
            @Param("previousPriceGbp") Integer previousPriceGbp,
            @Param("newPriceGbp") int newPriceGbp,
            @Param("priceQualifier") String priceQualifier,
            @Param("changedAt") Instant changedAt,
            @Param("seenAt") Instant seenAt
    );

    @Modifying
    @Transactional
    @Query("UPDATE IndexedPropertyEntity p SET p.lastSeenAt = :seenAt WHERE p.listingId = :listingId")
    int touchLastSeen(@Param("listingId") String listingId, @Param("seenAt") Instant seenAt);

    @Modifying
    @Transactional
    @Query("UPDATE IndexedPropertyEntity p SET p.lastSeenAt = :seenAt WHERE p.listingId IN :listingIds")
    int touchLastSeenBatch(@Param("listingIds") Collection<String> listingIds, @Param("seenAt") Instant seenAt);
}
