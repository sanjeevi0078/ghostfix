package com.ghostfix.detect;

import com.ghostfix.model.AircraftTrack;

import java.util.List;

/**
 * Common interface for GhostFix anomaly detectors.
 *
 * <p>Implementations inspect a single chronologically ordered {@link AircraftTrack} and return
 * zero or more {@link DetectionCandidate} records representing flagged points for evaluation.
 */
public interface Detector {

    /** Short stable name identifying this detector in candidate records and reports. */
    String name();

    /**
     * Inspects one aircraft track and returns candidate anomaly points.
     *
     * @param track chronologically ordered aircraft track (must not be {@code null})
     * @return immutable or newly allocated list of candidate points; empty when none are flagged
     */
    List<DetectionCandidate> detect(AircraftTrack track);
}
