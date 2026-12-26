package com.tomato.common;

public final class GeoUtils {
    private static final double EARTH_RADIUS_METERS = 6_371_000.0;

    private GeoUtils() {}

    public static double haversineMeters(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double rLat1 = Math.toRadians(lat1);
        double rLat2 = Math.toRadians(lat2);

        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(rLat1) * Math.cos(rLat2) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return EARTH_RADIUS_METERS * c;
    }

    public static double latDeltaForMeters(double meters) {
        return meters / 111_320.0;
    }

    public static double lngDeltaForMeters(double meters, double atLat) {
        double cosLat = Math.max(0.01, Math.cos(Math.toRadians(atLat)));
        return meters / (111_320.0 * cosLat);
    }

    /**
     * Estimates travel time in seconds using urban average speed.
     * Minimum 30s when distance is positive so UI doesn't flash 0 too early.
     */
    public static long estimateTravelSeconds(double distanceMeters, double avgSpeedKmh) {
        double safeSpeedMps = Math.max(1.0, (avgSpeedKmh * 1000.0) / 3600.0);
        if (distanceMeters <= 10.0) {
            return 0L;
        }
        return Math.max(30L, Math.round(distanceMeters / safeSpeedMps));
    }

    public static void validateCoordinates(double lat, double lng) {
        if (Double.isNaN(lat) || Double.isNaN(lng) || lat < -90.0 || lat > 90.0 || lng < -180.0 || lng > 180.0) {
            throw ApiException.badRequest("INVALID_COORDINATES", "Latitude must be in [-90, 90] and longitude in [-180, 180]");
        }
    }
}
