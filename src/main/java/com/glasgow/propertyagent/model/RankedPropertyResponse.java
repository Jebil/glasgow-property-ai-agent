package com.glasgow.propertyagent.model;

import java.util.List;

public record RankedPropertyResponse(
    String listingId,
    String title,
    String address,
    String propertyType,
    int priceGbp,
    Integer previousPriceGbp,
    int priceDropGbp,
    String priceQualifier,
    int bedrooms,
    String rightmoveUrl,
    String thumbnailUrl,
    String floorplanUrl,
    List<String> allImageUrls,
    List<String> allFloorplanUrls,
    int downloadedImageCount,
    String rawDescription,
    String nearestStationName,
    double distanceToStationMiles,
    StationProfile stationProfile,
    int estimatedDoorToCentralMins,
    String targetDestination,
    double distanceFromTargetMiles,
    String bestTransitMode,
    String transitStopName,
    int inVehicleMins,
    int doorToTargetMins,
    int servicesPerHourPeak,
    String frequencyLabel,
    String transitRouteSummary,
    String alternativeTransitSummary,
    ExtractedPropertyMetadata metadata,
    String llmResponseLog,
    int overallScore,
    int commuteScore,
    int layoutScore,
    int valueScore,
    List<String> matchedCriteria,
    List<String> compromisedCriteria,
    String aiFamilyVerdict,
    // Phase 3 extensions: Map coords (FEAT-02), Cost & LBTT (FEAT-01), Schools & SIMD (FEAT-03/07),
    // Dual-Commuter Partner B (FEAT-04), Buyer Shortlist/Notes & Home Report (FEAT-05/06)
    double latitude,
    double longitude,
    ScottishCostBreakdown costBreakdown,
    SchoolAndAreaProfile schoolAndArea,
    SecondCommuteSummary secondCommute,
    BuyerWorkflowState workflow,
    List<PriceHistoryEvent> priceHistory
) {
    /**
     * Backward-compatible 39-arg constructor for Phase 1 / Phase 2 / Phase 2.5 callers.
     */
    public RankedPropertyResponse(
        String listingId,
        String title,
        String address,
        String propertyType,
        int priceGbp,
        Integer previousPriceGbp,
        int priceDropGbp,
        String priceQualifier,
        int bedrooms,
        String rightmoveUrl,
        String thumbnailUrl,
        String floorplanUrl,
        List<String> allImageUrls,
        List<String> allFloorplanUrls,
        int downloadedImageCount,
        String rawDescription,
        String nearestStationName,
        double distanceToStationMiles,
        StationProfile stationProfile,
        int estimatedDoorToCentralMins,
        String targetDestination,
        double distanceFromTargetMiles,
        String bestTransitMode,
        String transitStopName,
        int inVehicleMins,
        int doorToTargetMins,
        int servicesPerHourPeak,
        String frequencyLabel,
        String transitRouteSummary,
        String alternativeTransitSummary,
        ExtractedPropertyMetadata metadata,
        String llmResponseLog,
        int overallScore,
        int commuteScore,
        int layoutScore,
        int valueScore,
        List<String> matchedCriteria,
        List<String> compromisedCriteria,
        String aiFamilyVerdict
    ) {
        this(
            listingId, title, address, propertyType, priceGbp, previousPriceGbp, priceDropGbp,
            priceQualifier, bedrooms, rightmoveUrl, thumbnailUrl, floorplanUrl, allImageUrls,
            allFloorplanUrls, downloadedImageCount, rawDescription, nearestStationName,
            distanceToStationMiles, stationProfile, estimatedDoorToCentralMins, targetDestination,
            distanceFromTargetMiles, bestTransitMode, transitStopName, inVehicleMins,
            doorToTargetMins, servicesPerHourPeak, frequencyLabel, transitRouteSummary,
            alternativeTransitSummary, metadata, llmResponseLog, overallScore, commuteScore,
            layoutScore, valueScore, matchedCriteria, compromisedCriteria, aiFamilyVerdict,
            0.0, 0.0, null, null, null, BuyerWorkflowState.empty(), List.of()
        );
    }

    /**
     * Backward-compatible 46-arg constructor for Phase 3 / Batch 1-4 callers without priceHistory.
     */
    public RankedPropertyResponse(
        String listingId,
        String title,
        String address,
        String propertyType,
        int priceGbp,
        Integer previousPriceGbp,
        int priceDropGbp,
        String priceQualifier,
        int bedrooms,
        String rightmoveUrl,
        String thumbnailUrl,
        String floorplanUrl,
        List<String> allImageUrls,
        List<String> allFloorplanUrls,
        int downloadedImageCount,
        String rawDescription,
        String nearestStationName,
        double distanceToStationMiles,
        StationProfile stationProfile,
        int estimatedDoorToCentralMins,
        String targetDestination,
        double distanceFromTargetMiles,
        String bestTransitMode,
        String transitStopName,
        int inVehicleMins,
        int doorToTargetMins,
        int servicesPerHourPeak,
        String frequencyLabel,
        String transitRouteSummary,
        String alternativeTransitSummary,
        ExtractedPropertyMetadata metadata,
        String llmResponseLog,
        int overallScore,
        int commuteScore,
        int layoutScore,
        int valueScore,
        List<String> matchedCriteria,
        List<String> compromisedCriteria,
        String aiFamilyVerdict,
        double latitude,
        double longitude,
        ScottishCostBreakdown costBreakdown,
        SchoolAndAreaProfile schoolAndArea,
        SecondCommuteSummary secondCommute,
        BuyerWorkflowState workflow
    ) {
        this(
            listingId, title, address, propertyType, priceGbp, previousPriceGbp, priceDropGbp,
            priceQualifier, bedrooms, rightmoveUrl, thumbnailUrl, floorplanUrl, allImageUrls,
            allFloorplanUrls, downloadedImageCount, rawDescription, nearestStationName,
            distanceToStationMiles, stationProfile, estimatedDoorToCentralMins, targetDestination,
            distanceFromTargetMiles, bestTransitMode, transitStopName, inVehicleMins,
            doorToTargetMins, servicesPerHourPeak, frequencyLabel, transitRouteSummary,
            alternativeTransitSummary, metadata, llmResponseLog, overallScore, commuteScore,
            layoutScore, valueScore, matchedCriteria, compromisedCriteria, aiFamilyVerdict,
            latitude, longitude, costBreakdown, schoolAndArea, secondCommute, workflow, List.of()
        );
    }

    public RankedPropertyResponse withDetailTexts(String rawDesc, String llmLog) {
        return new RankedPropertyResponse(
            listingId, title, address, propertyType, priceGbp, previousPriceGbp, priceDropGbp,
            priceQualifier, bedrooms, rightmoveUrl, thumbnailUrl, floorplanUrl, allImageUrls,
            allFloorplanUrls, downloadedImageCount, rawDesc != null ? rawDesc : "",
            nearestStationName, distanceToStationMiles, stationProfile, estimatedDoorToCentralMins,
            targetDestination, distanceFromTargetMiles, bestTransitMode, transitStopName, inVehicleMins,
            doorToTargetMins, servicesPerHourPeak, frequencyLabel, transitRouteSummary,
            alternativeTransitSummary, metadata, llmLog != null ? llmLog : "",
            overallScore, commuteScore, layoutScore, valueScore, matchedCriteria, compromisedCriteria,
            aiFamilyVerdict, latitude, longitude, costBreakdown, schoolAndArea, secondCommute, workflow,
            priceHistory != null ? priceHistory : List.of()
        );
    }

    public RankedPropertyResponse withPriceHistory(List<PriceHistoryEvent> events) {
        return new RankedPropertyResponse(
            listingId, title, address, propertyType, priceGbp, previousPriceGbp, priceDropGbp,
            priceQualifier, bedrooms, rightmoveUrl, thumbnailUrl, floorplanUrl, allImageUrls,
            allFloorplanUrls, downloadedImageCount, rawDescription,
            nearestStationName, distanceToStationMiles, stationProfile, estimatedDoorToCentralMins,
            targetDestination, distanceFromTargetMiles, bestTransitMode, transitStopName, inVehicleMins,
            doorToTargetMins, servicesPerHourPeak, frequencyLabel, transitRouteSummary,
            alternativeTransitSummary, metadata, llmResponseLog,
            overallScore, commuteScore, layoutScore, valueScore, matchedCriteria, compromisedCriteria,
            aiFamilyVerdict, latitude, longitude, costBreakdown, schoolAndArea, secondCommute, workflow,
            events != null ? events : List.of()
        );
    }
}
