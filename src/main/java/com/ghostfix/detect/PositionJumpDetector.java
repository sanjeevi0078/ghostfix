package com.ghostfix.detect;

import com.ghostfix.model.AircraftTrack;
import com.ghostfix.model.PositionPoint;

import java.util.ArrayList;
import java.util.List;

/**
 * Flags candidate points where the movement implied by two consecutive positions is physically
 * inconsistent with the aircraft's reported ground speed.
 *
 * <p><strong>Contract:</strong>
 * <ul>
 *   <li>Compare only airborne, direct ADS-B points that have non-null coordinates.</li>
 *   <li>Skip non-ADS-B points (such as {@code mlat}), {@code "ground"} points, and points with
 *       {@code null} coordinates without throwing.</li>
 *   <li>Return each flagged point as a {@link DetectionCandidate} (never label results as
 *       confirmed spoofing).</li>
 *   <li>Handle edge cases safely without throwing or dividing by zero: missing ground speed
 *       (an obviously impossible jump such as 200 km in 5 s is still flagged even when ground
 *       speed is {@code null}), duplicate timestamps (including identical timestamps with
 *       different positions), long time gaps with plausible travel distances, jumps back toward
 *       the true track, and small position jitter over very short intervals.</li>
 * </ul>
 */
public final class PositionJumpDetector implements Detector {

    public static final String DETECTOR_NAME = "position_jump";

    private static final double DEFAULT_SPEED_KNOTS = 600.0;
    private static final double KM_PER_NAUTICAL_MILE = 1.852;
    private static final double SPEED_MARGIN_MULTIPLIER = 1.5;
    private static final double POSITION_ALLOWANCE_KM = 1.0;

    private final double positionAllowanceKm;

    /** Creates a detector with the initial default position-noise allowance ({@code 1.0 km}). */
    public PositionJumpDetector() {
        this(POSITION_ALLOWANCE_KM);
    }

    /** Creates a detector with a caller-supplied position-noise allowance in kilometres (for sensitivity sweeps). */
    public PositionJumpDetector(double positionAllowanceKm) {
        this.positionAllowanceKm = positionAllowanceKm;
    }

    /** Returns the fixed position-noise allowance in kilometres configured on this detector instance. */
    public double positionAllowanceKm() {
        return positionAllowanceKm;
    }

    /**
     * Structured details of a single flagged jump candidate, used for CSV inspection samples and
     * evaluation without changing the {@link Detector} interface.
     */
    public record JumpDetail(
            String icao,
            double time,
            double prevLat,
            double prevLon,
            double lat,
            double lon,
            double seconds,
            double movedKm,
            double allowedKm,
            Double groundSpeed,
            Integer nic,
            boolean stale
    ) {
        public DetectionCandidate toCandidate() {
            return new DetectionCandidate(
                    icao,
                    time,
                    lat,
                    lon,
                    DETECTOR_NAME,
                    "moved " + movedKm + " km, allowed " + allowedKm + " km"
            );
        }
    }

    @Override
    public String name() {
        return DETECTOR_NAME;
    }

    @Override
    public List<DetectionCandidate> detect(AircraftTrack track) {
        List<JumpDetail> details = detectDetailed(track);
        List<DetectionCandidate> found = new ArrayList<>(details.size());
        for (JumpDetail detail : details) {
            found.add(detail.toCandidate());
        }
        return found;
    }

    /**
     * Runs the exact same position-jump check as {@link #detect(AircraftTrack)}, returning
     * structured jump evidence (both positions, elapsed seconds, moved/allowed distance, speed,
     * direct {@code nic}, and {@code stale} flag) for each candidate.
     */
    public List<JumpDetail> detectDetailed(AircraftTrack track) {
        List<JumpDetail> found = new ArrayList<>();
        PositionPoint previous = null;

        for (PositionPoint current : track.points()) {
            // Skip points we cannot trust or compare
            if (!current.hasCoordinates() || !current.isAirborne() || !current.isDirectAdsb()) {
                continue;
            }
            if (previous != null) {
                // Elapsed seconds since the previous comparable point
                double seconds = current.time() - previous.time();
                if (seconds <= 0) {
                    continue;
                }

                double movedKm = distanceKm(previous.lat(), previous.lon(), current.lat(), current.lon());

                // If speed is missing, assume a fast jet: 600 knots
                double speedKnots = DEFAULT_SPEED_KNOTS;
                if (current.groundSpeed() != null) {
                    speedKnots = current.groundSpeed();
                }

                // Maximum distance possible at the reported (or fallback) speed
                double possibleKm = (speedKnots * KM_PER_NAUTICAL_MILE / 3600.0) * seconds;

                // Add speed margin and fixed position-noise allowance
                double allowedKm = possibleKm * SPEED_MARGIN_MULTIPLIER + positionAllowanceKm;

                // Flag as a candidate when actual distance exceeds allowed distance
                if (movedKm > allowedKm) {
                    found.add(new JumpDetail(
                            track.icao(),
                            current.time(),
                            previous.lat(),
                            previous.lon(),
                            current.lat(),
                            current.lon(),
                            seconds,
                            movedKm,
                            allowedKm,
                            current.groundSpeed(),
                            current.nic(),
                            current.stale()
                    ));
                }
            }
            previous = current;
        }
        return found;
    }

    private static double distanceKm(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dLat = p2 - p1, dLon = Math.toRadians(lon2 - lon1);
        double a = Math.pow(Math.sin(dLat / 2), 2)
                 + Math.cos(p1) * Math.cos(p2) * Math.pow(Math.sin(dLon / 2), 2);
        return 2 * 6371.0088 * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }
}
