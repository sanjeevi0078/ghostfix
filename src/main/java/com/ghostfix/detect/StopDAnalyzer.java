package com.ghostfix.detect;

import com.ghostfix.model.AircraftTrack;
import com.ghostfix.model.PositionPoint;
import com.ghostfix.model.Region;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Single-pass streaming analyzer for STOP D experiments without modifying the default
 * {@link PositionJumpDetector}:
 * <ol>
 *   <li>Max-gap sensitivity ({@code 60 s, 300 s, 900 s, no limit}) at the default {@code 1.0 km}
 *       position allowance and current ground speed.</li>
 *   <li>Higher-of-previous-and-current ground speed comparison (at {@code 1.0 km} allowance).</li>
 *   <li>Independent cluster count within {@code 1.0 km} of {@code 14.6316 N, 97.9064 E} for
 *       direct airborne ADS-B points at {@code >= 20,000 ft} and {@code < 60 knots}, including
 *       last-seen direct NIC distribution and overlap with the default {@code 1 km} detector.</li>
 * </ol>
 */
public final class StopDAnalyzer {

    public static final double DEFAULT_SPEED_KNOTS = 600.0;
    public static final double KM_PER_NAUTICAL_MILE = 1.852;
    public static final double SPEED_MARGIN_MULTIPLIER = 1.5;
    public static final double POSITION_ALLOWANCE_KM = 1.0;

    public static final double CLUSTER_LAT = 14.6316;
    public static final double CLUSTER_LON = 97.9064;
    public static final double CLUSTER_RADIUS_KM = 1.0;
    public static final double CLUSTER_MIN_ALTITUDE_FT = 20_000.0;
    public static final double CLUSTER_MAX_SPEED_EXCLUSIVE_KT = 60.0;

    public enum SpeedMode {
        /** Default PositionJumpDetector behavior: use current.groundSpeed() (600 kt if null). */
        CURRENT_ONLY,
        /** Use max(prev, curr) ignoring null; 600 kt only if both are null. */
        MAX_PREV_CURRENT_NONNULL,
        /** Substitute 600 kt for any null first, then take max(prev, curr). */
        MAX_PREV_CURRENT_FALLBACK_FIRST
    }

    public record VariantSpec(String id, Double maxGapSeconds, SpeedMode speedMode) {}

    public static final List<VariantSpec> DEFAULT_VARIANTS = List.of(
            new VariantSpec("max_gap_60s", 60.0, SpeedMode.CURRENT_ONLY),
            new VariantSpec("max_gap_300s", 300.0, SpeedMode.CURRENT_ONLY),
            new VariantSpec("max_gap_900s", 900.0, SpeedMode.CURRENT_ONLY),
            new VariantSpec("no_limit_current_speed", null, SpeedMode.CURRENT_ONLY),
            new VariantSpec("no_limit_max_prev_curr_speed", null, SpeedMode.MAX_PREV_CURRENT_NONNULL),
            new VariantSpec("max_gap_60s_max_prev_curr_speed", 60.0, SpeedMode.MAX_PREV_CURRENT_NONNULL),
            new VariantSpec("max_gap_300s_max_prev_curr_speed", 300.0, SpeedMode.MAX_PREV_CURRENT_NONNULL),
            new VariantSpec("max_gap_900s_max_prev_curr_speed", 900.0, SpeedMode.MAX_PREV_CURRENT_NONNULL),
            new VariantSpec("no_limit_max_prev_curr_speed_fallback_first", null, SpeedMode.MAX_PREV_CURRENT_FALLBACK_FIRST)
    );

    public record VariantRegionCounts(
            String variantId,
            String regionName,
            long airborneAdsbAircraft,
            long candidateAircraft,
            long totalCandidates,
            double candidateAircraftPer1000AirborneAdsb
    ) {}

    public record ClusterSummary(
            double centerLat,
            double centerLon,
            double radiusKm,
            double minAltitudeFt,
            double maxSpeedExclusiveKnots,
            long matchingAircraft,
            long matchingPoints,
            long matchingStalePoints,
            Map<String, Long> nicDistributionLastSeenDirect,
            Map<String, Long> nicDistributionDirectOnPoint,
            Map<String, Long> nicDistributionLastSeenDirectWithin60s,
            long flaggedByDefault1kmDetectorAnywhere,
            long flaggedByDefault1kmDetectorInIndia,
            long flaggedByDefault1kmDetectorIntoOrOutOfCluster,
            long flaggedByDefault1kmDetectorIntoClusterOnly,
            long flaggedByHigherSpeedFallbackFirstInIndia,
            long flaggedByHigherSpeedFallbackFirstAnywhere,
            long flaggedByHigherSpeedNonnullInIndia
    ) {}

    private final List<Region> regions;
    private final List<VariantSpec> variants;
    private final PositionJumpDetector defaultDetector;

    private final long[] airborneAdsbAircraft;
    private final MutableCounts[][] variantCounts;

    // Independent cluster accumulators
    private long clusterAircraft;
    private long clusterPoints;
    private long clusterStalePoints;
    private final Map<String, Long> nicLastSeen = new TreeMap<>();
    private final Map<String, Long> nicDirectOnPoint = new TreeMap<>();
    private final Map<String, Long> nicWithin60s = new TreeMap<>();
    private long clusterFlaggedAnywhere;
    private long clusterFlaggedInIndia;
    private long clusterFlaggedIntoOrOutOfCluster;
    private long clusterFlaggedIntoClusterOnly;
    private long clusterFlaggedHigherSpeedFallbackFirstInIndia;
    private long clusterFlaggedHigherSpeedFallbackFirstAnywhere;
    private long clusterFlaggedHigherSpeedNonnullInIndia;

    public StopDAnalyzer(List<Region> regions, List<VariantSpec> variants) {
        Objects.requireNonNull(regions, "regions must not be null");
        Objects.requireNonNull(variants, "variants must not be null");
        this.regions = List.copyOf(regions);
        this.variants = List.copyOf(variants);
        this.defaultDetector = new PositionJumpDetector();

        int rCount = this.regions.size();
        int vCount = this.variants.size();
        this.airborneAdsbAircraft = new long[rCount];
        this.variantCounts = new MutableCounts[vCount][rCount];
        for (int v = 0; v < vCount; v++) {
            for (int r = 0; r < rCount; r++) {
                this.variantCounts[v][r] = new MutableCounts();
            }
        }
    }

    public void accept(AircraftTrack track) {
        List<PositionPoint> points = track.points();
        if (points.isEmpty()) {
            return;
        }

        // Independent check for the 14.6316 N, 97.9064 E cluster across ALL tracks
        inspectCluster(track);

        // Regional ablations only need tracks that touch at least one target region
        if (!touchesAnyRegion(points)) {
            return;
        }

        int rCount = regions.size();
        boolean[] hasAirborneAdsb = new boolean[rCount];
        for (PositionPoint pt : points) {
            if (!pt.hasCoordinates() || !pt.isAirborne() || !pt.isDirectAdsb()) {
                continue;
            }
            for (int r = 0; r < rCount; r++) {
                if (regions.get(r).contains(pt)) {
                    hasAirborneAdsb[r] = true;
                }
            }
        }
        for (int r = 0; r < rCount; r++) {
            if (hasAirborneAdsb[r]) {
                airborneAdsbAircraft[r]++;
            }
        }

        int vCount = variants.size();
        for (int v = 0; v < vCount; v++) {
            evaluateVariant(v, variants.get(v), points);
        }
    }

    private void evaluateVariant(int variantIndex, VariantSpec spec, List<PositionPoint> points) {
        int rCount = regions.size();
        boolean[] aircraftFlagged = new boolean[rCount];
        PositionPoint previous = null;

        for (PositionPoint current : points) {
            if (!current.hasCoordinates() || !current.isAirborne() || !current.isDirectAdsb()) {
                continue;
            }
            if (previous != null) {
                double seconds = current.time() - previous.time();
                if (seconds <= 0) {
                    continue;
                }
                if (spec.maxGapSeconds() != null && seconds > spec.maxGapSeconds()) {
                    previous = current;
                    continue;
                }

                double movedKm = distanceKm(previous.lat(), previous.lon(), current.lat(), current.lon());
                double speedKnots = resolveSpeedKnots(previous.groundSpeed(), current.groundSpeed(), spec.speedMode());
                double possibleKm = (speedKnots * KM_PER_NAUTICAL_MILE / 3600.0) * seconds;
                double allowedKm = possibleKm * SPEED_MARGIN_MULTIPLIER + POSITION_ALLOWANCE_KM;

                if (movedKm > allowedKm) {
                    for (int r = 0; r < rCount; r++) {
                        if (regions.get(r).contains(current.lat(), current.lon())) {
                            variantCounts[variantIndex][r].totalCandidates++;
                            aircraftFlagged[r] = true;
                        }
                    }
                }
            }
            previous = current;
        }

        for (int r = 0; r < rCount; r++) {
            if (aircraftFlagged[r]) {
                variantCounts[variantIndex][r].candidateAircraft++;
            }
        }
    }

    private void inspectCluster(AircraftTrack track) {
        List<PositionPoint> points = track.points();

        // Fast bounding-box pre-check (~0.02 deg > 1 km) so we skip non-matching tracks in nanoseconds
        boolean nearCluster = false;
        for (PositionPoint pt : points) {
            if (pt.hasCoordinates()
                    && Math.abs(pt.lat() - CLUSTER_LAT) <= 0.02
                    && Math.abs(pt.lon() - CLUSTER_LON) <= 0.02) {
                nearCluster = true;
                break;
            }
        }
        if (!nearCluster) {
            return;
        }

        Integer lastDirectNic = null;
        double lastDirectNicTime = Double.NaN;
        boolean aircraftMatched = false;

        for (PositionPoint pt : points) {
            if (pt.isDirectAdsb() && pt.nic() != null) {
                lastDirectNic = pt.nic();
                lastDirectNicTime = pt.time();
            }

            if (!pt.hasCoordinates() || !pt.isAirborne() || !pt.isDirectAdsb()) {
                continue;
            }
            if (pt.altitude() == null || pt.altitude() < CLUSTER_MIN_ALTITUDE_FT) {
                continue;
            }
            if (pt.groundSpeed() == null || pt.groundSpeed() >= CLUSTER_MAX_SPEED_EXCLUSIVE_KT) {
                continue;
            }
            if (distanceKm(pt.lat(), pt.lon(), CLUSTER_LAT, CLUSTER_LON) > CLUSTER_RADIUS_KM) {
                continue;
            }

            aircraftMatched = true;
            clusterPoints++;
            if (pt.stale()) {
                clusterStalePoints++;
            }

            incrementBucket(nicLastSeen, lastDirectNic);
            incrementBucket(nicDirectOnPoint, pt.nic());
            Integer nic60 = (!Double.isNaN(lastDirectNicTime)
                    && (pt.time() - lastDirectNicTime) >= 0.0
                    && (pt.time() - lastDirectNicTime) <= 60.0)
                    ? lastDirectNic
                    : null;
            incrementBucket(nicWithin60s, nic60);
        }

        if (!aircraftMatched) {
            return;
        }

        clusterAircraft++;
        List<PositionJumpDetector.JumpDetail> jumps = defaultDetector.detectDetailed(track);
        if (!jumps.isEmpty()) {
            clusterFlaggedAnywhere++;
            boolean inIndia = false;
            boolean touchCluster = false;
            boolean intoCluster = false;
            for (PositionJumpDetector.JumpDetail j : jumps) {
                if (Region.INDIA.contains(j.lat(), j.lon())) {
                    inIndia = true;
                }
                boolean curIn = distanceKm(j.lat(), j.lon(), CLUSTER_LAT, CLUSTER_LON) <= CLUSTER_RADIUS_KM;
                boolean prevIn = distanceKm(j.prevLat(), j.prevLon(), CLUSTER_LAT, CLUSTER_LON) <= CLUSTER_RADIUS_KM;
                if (curIn) {
                    intoCluster = true;
                    touchCluster = true;
                } else if (prevIn) {
                    touchCluster = true;
                }
            }
            if (inIndia) {
                clusterFlaggedInIndia++;
            }
            if (touchCluster) {
                clusterFlaggedIntoOrOutOfCluster++;
            }
            if (intoCluster) {
                clusterFlaggedIntoClusterOnly++;
            }
        }

        // Check overlap with higher-of-both-speeds rules (no gap limit, 1.0 km allowance)
        ClusterFlagResult higherFallback = checkTrackFlagged(points, SpeedMode.MAX_PREV_CURRENT_FALLBACK_FIRST);
        if (higherFallback.flaggedAnywhere) {
            clusterFlaggedHigherSpeedFallbackFirstAnywhere++;
        }
        if (higherFallback.flaggedInIndia) {
            clusterFlaggedHigherSpeedFallbackFirstInIndia++;
        }
        ClusterFlagResult higherNonnull = checkTrackFlagged(points, SpeedMode.MAX_PREV_CURRENT_NONNULL);
        if (higherNonnull.flaggedInIndia) {
            clusterFlaggedHigherSpeedNonnullInIndia++;
        }
    }

    private record ClusterFlagResult(boolean flaggedAnywhere, boolean flaggedInIndia) {}

    private static ClusterFlagResult checkTrackFlagged(List<PositionPoint> points, SpeedMode speedMode) {
        boolean anywhere = false;
        boolean inIndia = false;
        PositionPoint previous = null;
        for (PositionPoint current : points) {
            if (!current.hasCoordinates() || !current.isAirborne() || !current.isDirectAdsb()) {
                continue;
            }
            if (previous != null) {
                double seconds = current.time() - previous.time();
                if (seconds <= 0) {
                    continue;
                }
                double movedKm = distanceKm(previous.lat(), previous.lon(), current.lat(), current.lon());
                double speedKnots = resolveSpeedKnots(previous.groundSpeed(), current.groundSpeed(), speedMode);
                double possibleKm = (speedKnots * KM_PER_NAUTICAL_MILE / 3600.0) * seconds;
                double allowedKm = possibleKm * SPEED_MARGIN_MULTIPLIER + POSITION_ALLOWANCE_KM;
                if (movedKm > allowedKm) {
                    anywhere = true;
                    if (Region.INDIA.contains(current.lat(), current.lon())) {
                        inIndia = true;
                    }
                }
            }
            previous = current;
        }
        return new ClusterFlagResult(anywhere, inIndia);
    }

    private static double resolveSpeedKnots(Double prevSpeed, Double currSpeed, SpeedMode mode) {
        return switch (mode) {
            case CURRENT_ONLY -> currSpeed != null ? currSpeed : DEFAULT_SPEED_KNOTS;
            case MAX_PREV_CURRENT_NONNULL -> {
                if (prevSpeed != null && currSpeed != null) {
                    yield Math.max(prevSpeed, currSpeed);
                } else if (currSpeed != null) {
                    yield currSpeed;
                } else if (prevSpeed != null) {
                    yield prevSpeed;
                } else {
                    yield DEFAULT_SPEED_KNOTS;
                }
            }
            case MAX_PREV_CURRENT_FALLBACK_FIRST -> {
                double p = prevSpeed != null ? prevSpeed : DEFAULT_SPEED_KNOTS;
                double c = currSpeed != null ? currSpeed : DEFAULT_SPEED_KNOTS;
                yield Math.max(p, c);
            }
        };
    }

    private static void incrementBucket(Map<String, Long> map, Integer nic) {
        String key = nic != null ? Integer.toString(nic) : "missing";
        map.merge(key, 1L, Long::sum);
    }

    private boolean touchesAnyRegion(List<PositionPoint> points) {
        for (PositionPoint pt : points) {
            if (!pt.hasCoordinates()) {
                continue;
            }
            for (Region region : regions) {
                if (region.contains(pt)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static double distanceKm(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dLat = p2 - p1, dLon = Math.toRadians(lon2 - lon1);
        double a = Math.pow(Math.sin(dLat / 2), 2)
                 + Math.cos(p1) * Math.cos(p2) * Math.pow(Math.sin(dLon / 2), 2);
        return 2 * 6371.0088 * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }

    public Map<String, Map<String, VariantRegionCounts>> variantSnapshot() {
        Map<String, Map<String, VariantRegionCounts>> byVariant = new LinkedHashMap<>();
        for (int v = 0; v < variants.size(); v++) {
            String vid = variants.get(v).id();
            Map<String, VariantRegionCounts> byRegion = new LinkedHashMap<>();
            for (int r = 0; r < regions.size(); r++) {
                String rName = regions.get(r).name();
                long denom = airborneAdsbAircraft[r];
                MutableCounts c = variantCounts[v][r];
                double per1000 = denom > 0 ? (1000.0 * c.candidateAircraft / denom) : 0.0;
                byRegion.put(rName, new VariantRegionCounts(
                        vid, rName, denom, c.candidateAircraft, c.totalCandidates, per1000
                ));
            }
            byVariant.put(vid, byRegion);
        }
        return byVariant;
    }

    public ClusterSummary clusterSummary() {
        return new ClusterSummary(
                CLUSTER_LAT,
                CLUSTER_LON,
                CLUSTER_RADIUS_KM,
                CLUSTER_MIN_ALTITUDE_FT,
                CLUSTER_MAX_SPEED_EXCLUSIVE_KT,
                clusterAircraft,
                clusterPoints,
                clusterStalePoints,
                orderedNicMap(nicLastSeen),
                orderedNicMap(nicDirectOnPoint),
                orderedNicMap(nicWithin60s),
                clusterFlaggedAnywhere,
                clusterFlaggedInIndia,
                clusterFlaggedIntoOrOutOfCluster,
                clusterFlaggedIntoClusterOnly,
                clusterFlaggedHigherSpeedFallbackFirstInIndia,
                clusterFlaggedHigherSpeedFallbackFirstAnywhere,
                clusterFlaggedHigherSpeedNonnullInIndia
        );
    }

    private static Map<String, Long> orderedNicMap(Map<String, Long> raw) {
        List<String> keys = new ArrayList<>(raw.keySet());
        keys.sort((a, b) -> {
            if ("missing".equals(a)) return 1;
            if ("missing".equals(b)) return -1;
            return Integer.compare(Integer.parseInt(a), Integer.parseInt(b));
        });
        Map<String, Long> ordered = new LinkedHashMap<>();
        for (String k : keys) {
            ordered.put(k, raw.get(k));
        }
        return ordered;
    }

    private static final class MutableCounts {
        long candidateAircraft;
        long totalCandidates;
    }
}
