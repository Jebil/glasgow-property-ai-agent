package com.glasgow.propertyagent.model;

/**
 * Deterministic commuter rail profile for Greater Glasgow & South Lanarkshire stations.
 */
public record StationProfile(
    String stationName,
    String corridor,
    int fastestTrainToGlasgowCentralMins,
    int averageTrainToGlasgowCentralMins,
    int trainsPerHourPeak,
    boolean freeParkAndRide,
    int parkAndRideSpaces,
    String accessibilityCategory,   // "A" (Full step-free lifts/level), "B1", "B2", "B3", "C"
    String accessibilityNotes,
    String parkingFeeSummary,
    String parkingOperator,
    String parkingInfoUrl,
    String nearestFreeParkAndRide,
    String parkingLocation,
    String stationFacilities,
    String nearestPaidParking
) {
    private static final String DEFAULT_PARKING_INFO_URL = "https://www.scotrail.co.uk/stations-and-facilities";

    public StationProfile(
            String stationName,
            String corridor,
            int fastestTrainToGlasgowCentralMins,
            int averageTrainToGlasgowCentralMins,
            int trainsPerHourPeak,
            boolean freeParkAndRide,
            int parkAndRideSpaces,
            String accessibilityCategory,
            String accessibilityNotes) {
        this(
            stationName,
            corridor,
            fastestTrainToGlasgowCentralMins,
            averageTrainToGlasgowCentralMins,
            trainsPerHourPeak,
            freeParkAndRide,
            parkAndRideSpaces,
            accessibilityCategory,
            accessibilityNotes,
            freeParkAndRide ? "Free Park & Ride" : (parkAndRideSpaces > 0 ? "Paid station car park" : "No station car park"),
            freeParkAndRide ? "ScotRail / SPT" : (parkAndRideSpaces > 0 ? "ScotRail / Local Council" : "None"),
            DEFAULT_PARKING_INFO_URL,
            "",
            "",
            "",
            ""
        );
    }

    public StationProfile(
            String stationName,
            String corridor,
            int fastestTrainToGlasgowCentralMins,
            int averageTrainToGlasgowCentralMins,
            int trainsPerHourPeak,
            boolean freeParkAndRide,
            int parkAndRideSpaces,
            String accessibilityCategory,
            String accessibilityNotes,
            String parkingFeeSummary,
            String parkingOperator,
            String parkingInfoUrl) {
        this(
            stationName,
            corridor,
            fastestTrainToGlasgowCentralMins,
            averageTrainToGlasgowCentralMins,
            trainsPerHourPeak,
            freeParkAndRide,
            parkAndRideSpaces,
            accessibilityCategory,
            accessibilityNotes,
            parkingFeeSummary,
            parkingOperator,
            parkingInfoUrl,
            "",
            "",
            "",
            ""
        );
    }

    public StationProfile(
            String stationName,
            String corridor,
            int fastestTrainToGlasgowCentralMins,
            int averageTrainToGlasgowCentralMins,
            int trainsPerHourPeak,
            boolean freeParkAndRide,
            int parkAndRideSpaces,
            String accessibilityCategory,
            String accessibilityNotes,
            String parkingFeeSummary,
            String parkingOperator,
            String parkingInfoUrl,
            String nearestFreeParkAndRide) {
        this(
            stationName,
            corridor,
            fastestTrainToGlasgowCentralMins,
            averageTrainToGlasgowCentralMins,
            trainsPerHourPeak,
            freeParkAndRide,
            parkAndRideSpaces,
            accessibilityCategory,
            accessibilityNotes,
            parkingFeeSummary,
            parkingOperator,
            parkingInfoUrl,
            nearestFreeParkAndRide,
            "",
            "",
            ""
        );
    }

    public StationProfile(
            String stationName,
            String corridor,
            int fastestTrainToGlasgowCentralMins,
            int averageTrainToGlasgowCentralMins,
            int trainsPerHourPeak,
            boolean freeParkAndRide,
            int parkAndRideSpaces,
            String accessibilityCategory,
            String accessibilityNotes,
            String parkingFeeSummary,
            String parkingOperator,
            String parkingInfoUrl,
            String nearestFreeParkAndRide,
            String parkingLocation,
            String stationFacilities) {
        this(
            stationName,
            corridor,
            fastestTrainToGlasgowCentralMins,
            averageTrainToGlasgowCentralMins,
            trainsPerHourPeak,
            freeParkAndRide,
            parkAndRideSpaces,
            accessibilityCategory,
            accessibilityNotes,
            parkingFeeSummary,
            parkingOperator,
            parkingInfoUrl,
            nearestFreeParkAndRide,
            parkingLocation,
            stationFacilities,
            ""
        );
    }

    public int typicalTrainToGlasgowCentralMins() {
        return averageTrainToGlasgowCentralMins > 0
            ? averageTrainToGlasgowCentralMins
            : fastestTrainToGlasgowCentralMins;
    }

    public String parkingStatus() {
        if (freeParkAndRide) return "FREE_PARK_AND_RIDE";
        return parkAndRideSpaces > 0 ? "PAID_STATION_CAR_PARK" : "NO_STATION_CAR_PARK";
    }
}
