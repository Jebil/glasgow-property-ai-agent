package com.glasgow.propertyagent.service.app;

/**
 * Spatial model of the tidal River Clyde / Firth of Clyde across Greater Glasgow & Strathclyde.
 * Prevents straight-line Haversine matching from jumping across river barriers (e.g., Renfrew <-> Yoker
 * or Langbank <-> Dumbarton) without modelling bridge/tunnel detours.
 */
public final class RiverClydeTopology {

    public enum ClydeBank {
        NORTH_BANK,
        SOUTH_BANK,
        EAST_OF_TIDAL_CLYDE
    }

    // Waypoints ordered west-to-east: (lon, lat) along Firth of Clyde / tidal River Clyde channel.
    private static final double[][] CLYDE_WAYPOINTS = {
        {-4.900, 55.980}, // Dunoon / Gourock Firth
        {-4.850, 55.975},
        {-4.720, 55.955}, // Greenock / Port Glasgow - Helensburgh channel
        {-4.600, 55.943}, // Langbank / Dumbarton
        {-4.520, 55.932}, // Bishopton / Bowling
        {-4.462, 55.919}, // Erskine Bridge
        {-4.415, 55.899}, // Old Kilpatrick / Erskine
        {-4.387, 55.887}, // Renfrew / Yoker Ferry & Bridge corridor
        {-4.335, 55.868}, // Clyde Tunnel (Whiteinch / Linthouse)
        {-4.310, 55.865}, // Partick / Govan
        {-4.285, 55.858}, // Finnieston / Pacific Quay
        {-4.258, 55.855}, // Glasgow Central / Tradeston
        {-4.235, 55.849}, // Glasgow Green / Gorbals
        {-4.210, 55.839}, // Dalmarnock / Rutherglen
        {-4.180, 55.830}  // Cambuslang / Carmyle eastern boundary
    };

    private static final double MIN_WEST_LON = -4.95;
    private static final double MAX_EAST_LON = -4.18;
    private static final double BANK_NEUTRAL_LAT_BUFFER = 0.001;

    private RiverClydeTopology() {}

    public static ClydeBank classifyBank(double lat, double lon) {
        if (!StationCommuteService.isValidCoordinates(lat, lon)) {
            return ClydeBank.EAST_OF_TIDAL_CLYDE;
        }
        if (lon > MAX_EAST_LON || lon < MIN_WEST_LON) {
            return ClydeBank.EAST_OF_TIDAL_CLYDE;
        }
        double riverLat = interpolateRiverLat(lon);
        if (lat > riverLat + BANK_NEUTRAL_LAT_BUFFER) {
            return ClydeBank.NORTH_BANK;
        }
        if (lat < riverLat - BANK_NEUTRAL_LAT_BUFFER) {
            return ClydeBank.SOUTH_BANK;
        }
        return ClydeBank.EAST_OF_TIDAL_CLYDE;
    }

    public static boolean crossesRiverClyde(double lat1, double lon1, double lat2, double lon2) {
        ClydeBank b1 = classifyBank(lat1, lon1);
        ClydeBank b2 = classifyBank(lat2, lon2);
        return (b1 == ClydeBank.NORTH_BANK && b2 == ClydeBank.SOUTH_BANK)
            || (b1 == ClydeBank.SOUTH_BANK && b2 == ClydeBank.NORTH_BANK);
    }

    public static double crossingPenaltyMiles(double lat1, double lon1, double lat2, double lon2) {
        if (!crossesRiverClyde(lat1, lon1, lat2, lon2)) {
            return 0.0;
        }
        double avgLon = (lon1 + lon2) / 2.0;
        if (avgLon < -4.47) {
            return 9.0; // Estuary / west of Erskine Bridge
        }
        if (avgLon < -4.345) {
            return 3.2; // Lower Clyde between Clyde Tunnel & Erskine Bridge
        }
        if (avgLon <= -4.25) {
            return 0.7; // Inner Glasgow bridges & tunnel zone
        }
        return 0.4; // Upper tidal Rutherglen / Dalmarnock footbridges
    }

    public static int crossingPenaltyMins(double lat1, double lon1, double lat2, double lon2, boolean driving) {
        if (!crossesRiverClyde(lat1, lon1, lat2, lon2)) {
            return 0;
        }
        double avgLon = (lon1 + lon2) / 2.0;
        if (avgLon < -4.47) {
            return 22;
        }
        if (avgLon < -4.345) {
            return driving ? 11 : 18;
        }
        if (avgLon <= -4.25) {
            return driving ? 5 : 4;
        }
        return 3;
    }

    public static String crossingLabel(double lat1, double lon1, double lat2, double lon2) {
        if (!crossesRiverClyde(lat1, lon1, lat2, lon2)) {
            return "";
        }
        double avgLon = (lon1 + lon2) / 2.0;
        if (avgLon < -4.47) {
            return "via Erskine Bridge / Clyde estuary detour";
        }
        if (avgLon < -4.345) {
            return "via Clyde Tunnel / Renfrew Bridge";
        }
        return "via Clyde crossing";
    }

    private static double interpolateRiverLat(double lon) {
        if (lon <= CLYDE_WAYPOINTS[0][0]) {
            return CLYDE_WAYPOINTS[0][1];
        }
        int last = CLYDE_WAYPOINTS.length - 1;
        if (lon >= CLYDE_WAYPOINTS[last][0]) {
            return CLYDE_WAYPOINTS[last][1];
        }
        for (int i = 0; i < last; i++) {
            double lonA = CLYDE_WAYPOINTS[i][0];
            double latA = CLYDE_WAYPOINTS[i][1];
            double lonB = CLYDE_WAYPOINTS[i + 1][0];
            double latB = CLYDE_WAYPOINTS[i + 1][1];
            if (lon >= lonA && lon <= lonB) {
                double span = lonB - lonA;
                double t = span == 0.0 ? 0.0 : (lon - lonA) / span;
                return latA + t * (latB - latA);
            }
        }
        return CLYDE_WAYPOINTS[last][1];
    }
}
