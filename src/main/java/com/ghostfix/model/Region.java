package com.ghostfix.model;

import java.util.List;

/**
 * Geographic latitude/longitude bounding box used to filter individual position points.
 *
 * @param name   short identifier (e.g. {@code "baltic"}, {@code "uk"}, {@code "india"})
 * @param latMin minimum latitude in decimal degrees (inclusive)
 * @param latMax maximum latitude in decimal degrees (inclusive)
 * @param lonMin minimum longitude in decimal degrees (inclusive)
 * @param lonMax maximum longitude in decimal degrees (inclusive)
 */
public record Region(
        String name,
        double latMin,
        double latMax,
        double lonMin,
        double lonMax
) {
    public static final Region INDIA = new Region("india", 6.0, 37.0, 68.0, 98.0);
    public static final Region BALTIC = new Region("baltic", 53.0, 61.0, 14.0, 31.0);
    public static final Region UK = new Region("uk", 49.0, 61.0, -9.0, 3.0);

    public static final List<Region> DEFAULT_REGIONS = List.of(INDIA, BALTIC, UK);

    /** Tests a single position point against this bounding box (inclusive on all edges). */
    public boolean contains(PositionPoint point) {
        if (!point.hasCoordinates()) {
            return false;
        }
        return contains(point.lat(), point.lon());
    }

    /** Tests a latitude/longitude pair against this bounding box (inclusive on all edges). */
    public boolean contains(double lat, double lon) {
        return lat >= latMin && lat <= latMax && lon >= lonMin && lon <= lonMax;
    }
}
