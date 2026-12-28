package com.ghostfix.detect;

import com.ghostfix.model.AircraftTrack;
import com.ghostfix.model.PositionPoint;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Specification tests for {@link PositionJumpDetector}.
 *
 * <p>Tagged {@code "todo"} so the default {@code ./mvnw test} build stays green while the detector
 * body remains {@code TODO}. Run explicitly with {@code ./mvnw test -Ptodo-tests}.
 */
@Tag("todo")
class PositionJumpDetectorTest {

    private final Detector detector = new PositionJumpDetector();

    @Test
    void normalFlightProducesNoCandidates() {
        // Steady cruise due north near 58N at 450 kt (~1.16 km every 5 s -> ~0.0104 deg lat)
        AircraftTrack track = new AircraftTrack("4ca100", 1000.0, List.of(
                point(1000.0, 58.0000, 20.0, 450.0),
                point(1005.0, 58.0104, 20.0, 450.0),
                point(1010.0, 58.0208, 20.0, 450.0),
                point(1015.0, 58.0312, 20.0, 450.0),
                point(1020.0, 58.0416, 20.0, 450.0)
        ));

        List<DetectionCandidate> candidates = detector.detect(track);
        assertTrue(candidates.isEmpty(), "Normal cruise should not produce candidates");
    }

    @Test
    void impossibleJumpProducesCandidate() {
        // Jumps ~200 km north in 5 s while reporting 450 kt ground speed
        AircraftTrack track = new AircraftTrack("4ca101", 1000.0, List.of(
                point(1000.0, 58.0000, 20.0, 450.0),
                point(1005.0, 58.0104, 20.0, 450.0),
                point(1010.0, 59.8104, 20.0, 450.0),
                point(1015.0, 59.8208, 20.0, 450.0)
        ));

        List<DetectionCandidate> candidates = detector.detect(track);
        assertEquals(1, candidates.size(), "Expected exactly one candidate at the impossible jump");
        DetectionCandidate candidate = candidates.get(0);
        assertEquals("4ca101", candidate.icao());
        assertEquals(1010.0, candidate.time());
        assertEquals(59.8104, candidate.lat());
        assertEquals(20.0, candidate.lon());
        assertEquals(PositionJumpDetector.DETECTOR_NAME, candidate.detectorName());
    }

    @Test
    void longGapWithPlausibleDistanceProducesNoCandidates() {
        // 600 s gap covering ~133 km (~432 kt implied speed vs 450 kt reported)
        AircraftTrack track = new AircraftTrack("4ca102", 1000.0, List.of(
                point(1000.0, 58.0000, 20.0, 450.0),
                new PositionPoint(1600.0, 59.2000, 20.0, 35000.0, false, 450.0, true, false, 8, 9, "adsb_icao")
        ));

        List<DetectionCandidate> candidates = detector.detect(track);
        assertTrue(candidates.isEmpty(), "Long time gap with plausible travel distance should not be flagged");
    }

    @Test
    void duplicateTimestampsDoNotThrowOrFlag() {
        AircraftTrack track = new AircraftTrack("4ca103", 1000.0, List.of(
                point(1000.0, 58.0000, 20.0, 450.0),
                point(1005.0, 58.0104, 20.0, 450.0),
                point(1005.0, 58.0104, 20.0, 450.0),
                point(1010.0, 58.0208, 20.0, 450.0)
        ));

        List<DetectionCandidate> candidates = assertDoesNotThrow(() -> detector.detect(track));
        assertTrue(candidates.isEmpty(), "Duplicate timestamps must not crash or create false candidates");
    }

    @Test
    void missingGroundSpeedDoesNotThrow() {
        AircraftTrack track = new AircraftTrack("4ca104", 1000.0, List.of(
                point(1000.0, 58.0000, 20.0, null),
                point(1005.0, 58.0104, 20.0, null),
                point(1010.0, 58.0208, 20.0, null)
        ));

        List<DetectionCandidate> candidates = assertDoesNotThrow(() -> detector.detect(track));
        assertTrue(candidates.isEmpty(), "Normal cruise with missing groundSpeed must not throw or flag");
    }

    @Test
    void jumpBackToTrueTrackProducesCandidates() {
        // True track -> ~165 km jump north -> normal step while offset -> ~163 km jump back to true track
        AircraftTrack track = new AircraftTrack("4ca105", 1000.0, List.of(
                point(1000.0, 58.0000, 20.0, 450.0),
                point(1005.0, 58.0104, 20.0, 450.0),
                point(1010.0, 59.5000, 20.0, 450.0),
                point(1015.0, 59.5104, 20.0, 450.0),
                point(1020.0, 58.0416, 20.0, 450.0),
                point(1025.0, 58.0520, 20.0, 450.0)
        ));

        List<DetectionCandidate> candidates = detector.detect(track);
        List<Double> flaggedTimes = candidates.stream().map(DetectionCandidate::time).toList();
        assertEquals(List.of(1010.0, 1020.0), flaggedTimes,
                "Both the outbound jump and the impossible jump back to the true track should be flagged");
    }

    @Test
    void smallPositionNoiseAtVeryShortIntervalProducesNoCandidates() {
        // ~22 m position jitter over 0.05 s interval during normal 450 kt cruise
        AircraftTrack track = new AircraftTrack("4ca106", 1000.0, List.of(
                point(1000.00, 58.00000, 20.00000, 450.0),
                point(1000.05, 58.00020, 20.00000, 450.0),
                point(1005.00, 58.01040, 20.00000, 450.0)
        ));

        List<DetectionCandidate> candidates = detector.detect(track);
        assertTrue(candidates.isEmpty(),
                "Small position noise over a very short interval should not be flagged as an impossible jump");
    }

    private static PositionPoint point(double time, double lat, double lon, Double groundSpeed) {
        return new PositionPoint(time, lat, lon, 35000.0, false, groundSpeed, false, false, 8, 9, "adsb_icao");
    }
}
