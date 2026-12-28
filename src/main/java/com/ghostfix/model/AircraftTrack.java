package com.ghostfix.model;

import java.util.List;
import java.util.Objects;

/**
 * One aircraft's daily trace parsed from a readsb {@code trace_full_<icao>.json} file.
 *
 * <p>Points are held in an unmodifiable list in non-decreasing timestamp order.
 *
 * @param icao          24-bit hex ICAO identifier (may be {@code null} if omitted in malformed input)
 * @param baseTimestamp root Unix epoch timestamp in seconds
 * @param points        unmodifiable list of position points sorted by {@link PositionPoint#time()}
 */
public record AircraftTrack(
        String icao,
        double baseTimestamp,
        List<PositionPoint> points
) {
    public AircraftTrack {
        Objects.requireNonNull(points, "points must not be null");
        points = List.copyOf(points);
    }
}
