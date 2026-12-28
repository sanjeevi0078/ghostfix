package com.ghostfix.detect;

import com.ghostfix.model.AircraftTrack;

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

    @Override
    public String name() {
        return DETECTOR_NAME;
    }

    @Override
    public List<DetectionCandidate> detect(AircraftTrack track) {
        throw new UnsupportedOperationException("TODO: Sanjeevi");
    }
}
