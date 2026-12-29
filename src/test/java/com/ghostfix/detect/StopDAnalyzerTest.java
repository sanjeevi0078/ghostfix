package com.ghostfix.detect;

import com.ghostfix.model.AircraftTrack;
import com.ghostfix.model.PositionPoint;
import com.ghostfix.model.Region;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class StopDAnalyzerTest {

    @Test
    void maxGapAndHigherSpeedReduceLongGapLandingFalseCandidates() {
        // Aircraft cruises at 450 kt at t=0, disappears for 10,000 s (~2.78 h), reappears in UK
        // 1,800 km away on final approach at 80 kt (real cruise distance is plausible at 450 kt:
        // ~2,315 km, but at 80 kt current speed allowedKm is ~618 km).
        AircraftTrack longGapLanding = new AircraftTrack("400900", 1000.0, List.of(
                new PositionPoint(1000.0, 51.5, 25.0, 36000.0, false, 450.0, false, false, 8, 9, "adsb_icao"),
                new PositionPoint(11000.0, 51.5, -0.4, 2500.0, false, 80.0, true, false, 8, 9, "adsb_icao")
        ));

        StopDAnalyzer analyzer = new StopDAnalyzer(
                List.of(Region.BALTIC, Region.UK, Region.INDIA),
                StopDAnalyzer.DEFAULT_VARIANTS
        );
        analyzer.accept(longGapLanding);

        Map<String, Map<String, StopDAnalyzer.VariantRegionCounts>> snap = analyzer.variantSnapshot();
        // Default (no limit, current speed) flags it
        assertEquals(1, snap.get("no_limit_current_speed").get("uk").candidateAircraft());
        // Capping gap at 60 / 300 / 900 s does not compare across the 10,000 s gap
        assertEquals(0, snap.get("max_gap_60s").get("uk").candidateAircraft());
        assertEquals(0, snap.get("max_gap_300s").get("uk").candidateAircraft());
        assertEquals(0, snap.get("max_gap_900s").get("uk").candidateAircraft());
        // Using higher of previous (450 kt) and current (80 kt) speed also clears it
        assertEquals(0, snap.get("no_limit_max_prev_curr_speed").get("uk").candidateAircraft());
    }

    @Test
    void countsClusterPointsLastSeenDirectNicAndDefaultDetectorOverlap() {
        // Aircraft enters near cluster at 35,000 ft, jumps ~80 km in 20 s to (14.6316, 97.9064)
        // at 35,000 ft and 25 kt, with direct nic=0 on point 1 and null aircraft object on point 2
        // (last seen direct nic must carry forward as 0).
        AircraftTrack clusterAircraft = new AircraftTrack("800999", 1000.0, List.of(
                new PositionPoint(1000.0, 14.07, 98.60, 35000.0, false, 450.0, false, false, 8, 9, "adsb_icao"),
                new PositionPoint(1020.0, 14.6316, 97.9064, 35000.0, false, 25.0, true, false, 0, 0, "adsb_icao"),
                new PositionPoint(1025.0, 14.6317, 97.9065, 35000.0, false, 24.0, false, false, null, null, "adsb_icao"),
                // Below 20,000 ft -> must not count
                new PositionPoint(1030.0, 14.6316, 97.9064, 15000.0, false, 25.0, false, false, 0, 0, "adsb_icao"),
                // >= 60 kt -> must not count
                new PositionPoint(1035.0, 14.6316, 97.9064, 35000.0, false, 60.0, false, false, 0, 0, "adsb_icao")
        ));

        StopDAnalyzer analyzer = new StopDAnalyzer(
                List.of(Region.BALTIC, Region.UK, Region.INDIA),
                StopDAnalyzer.DEFAULT_VARIANTS
        );
        analyzer.accept(clusterAircraft);

        StopDAnalyzer.ClusterSummary summary = analyzer.clusterSummary();
        assertEquals(1, summary.matchingAircraft());
        assertEquals(2, summary.matchingPoints());
        assertEquals(1, summary.matchingStalePoints());
        assertEquals(Map.of("0", 2L), summary.nicDistributionLastSeenDirect());
        assertEquals(Map.of("0", 1L, "missing", 1L), summary.nicDistributionDirectOnPoint());
        assertEquals(1, summary.flaggedByDefault1kmDetectorAnywhere());
        assertEquals(1, summary.flaggedByDefault1kmDetectorInIndia());
        assertEquals(1, summary.flaggedByDefault1kmDetectorIntoClusterOnly());
        assertEquals(1, summary.flaggedByHigherSpeedFallbackFirstInIndia());
        assertEquals(1, summary.flaggedByHigherSpeedNonnullInIndia());
    }
}
