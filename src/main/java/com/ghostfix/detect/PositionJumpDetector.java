package com.ghostfix.detect;

import com.ghostfix.model.AircraftTrack;

import java.util.List;

/**
 * Flags candidate points where the movement implied by two consecutive positions is physically
 * inconsistent with the aircraft's reported ground speed.
 *
 * <p><strong>Contract:</strong>
 * <ul>
 *   <li>Inspect consecutive points along {@link AircraftTrack#points()}.</li>
 *   <li>Return each flagged point as a {@link DetectionCandidate} (never label results as
 *       confirmed spoofing).</li>
 *   <li>Handle edge cases safely without throwing: missing coordinates, missing ground speed,
 *       duplicate timestamps, long time gaps with plausible travel distances, jumps back toward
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
