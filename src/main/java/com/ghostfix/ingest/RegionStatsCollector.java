package com.ghostfix.ingest;

import com.ghostfix.model.AircraftTrack;
import com.ghostfix.model.PositionPoint;
import com.ghostfix.model.Region;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Streaming per-region counter that consumes one {@link AircraftTrack} at a time in constant memory.
 *
 * <p>Direct {@code nic}/{@code nac_p} counts and carried-forward (&le;60 s) counts are tracked in
 * completely separate fields and never merged silently.
 */
public final class RegionStatsCollector {

    public static final double CARRY_FORWARD_MAX_SECONDS = 60.0;
    public static final int SUSTAINED_NIC0_MIN_READINGS = 3;
    public static final double SUSTAINED_NIC0_MIN_SPAN_SECONDS = 60.0;

    private final List<Region> regions;
    private final MutableRegionCounts[] counts;

    public RegionStatsCollector(List<Region> regions) {
        Objects.requireNonNull(regions, "regions must not be null");
        this.regions = List.copyOf(regions);
        this.counts = new MutableRegionCounts[this.regions.size()];
        for (int i = 0; i < this.regions.size(); i++) {
            this.counts[i] = new MutableRegionCounts();
        }
    }

    /**
     * Immutable summary of one region's counts.
     */
    public record RegionCounts(
            String regionName,
            long aircraftAnyPoint,
            long aircraftAirborneAdsb,
            long aircraftAirborneMlat,
            long aircraftBothAirborneAdsbAndMlat,
            long aircraftBothAirborneAdsbAndMlatWithDegradedNic,
            long totalPoints,
            long groundPoints,
            long stalePoints,
            long airborneAdsbPoints,
            long airborneAdsbNonStalePoints,
            long airborneAdsbStalePoints,
            long directNicPoints,
            long directNacPPoints,
            long directBothNicAndNacPPoints,
            long nicWithin60sPoints,
            long nacPWithin60sPoints,
            long bothWithin60sPoints,
            long degradedGpsQualityAircraft,
            long sustainedDegradedGpsQualityAircraft
    ) {}

    /** Processes one chronologically ordered aircraft track and updates per-region accumulators. */
    public void accept(AircraftTrack track) {
        List<PositionPoint> points = track.points();
        if (points.isEmpty()) {
            return;
        }

        // Fast skip: only allocate per-region scratch state if at least one point hits a target region.
        if (!touchesAnyRegion(points)) {
            return;
        }

        int regionCount = regions.size();
        PerAircraftRegionState[] states = new PerAircraftRegionState[regionCount];
        for (int i = 0; i < regionCount; i++) {
            states[i] = new PerAircraftRegionState();
        }

        // Per-aircraft carry-forward timestamps updated strictly from direct ADS-B points.
        double lastDirectNicTime = Double.NaN;
        double lastDirectNacPTime = Double.NaN;

        for (PositionPoint pt : points) {
            boolean isDirectAdsb = pt.isDirectAdsb();
            Integer directNic = pt.nic();
            Integer directNacP = pt.nacP();

            if (isDirectAdsb) {
                if (directNic != null) {
                    lastDirectNicTime = pt.time();
                }
                if (directNacP != null) {
                    lastDirectNacPTime = pt.time();
                }
            }

            for (int i = 0; i < regionCount; i++) {
                if (!regions.get(i).contains(pt)) {
                    continue;
                }

                MutableRegionCounts acc = counts[i];
                PerAircraftRegionState st = states[i];

                st.anyPoint = true;
                acc.totalPoints++;
                if (pt.onGround()) {
                    acc.groundPoints++;
                }
                if (pt.stale()) {
                    acc.stalePoints++;
                }

                if (!pt.isAirborne()) {
                    continue;
                }

                if (isDirectAdsb) {
                    st.airborneAdsb = true;
                    acc.airborneAdsbPoints++;
                    if (pt.stale()) {
                        acc.airborneAdsbStalePoints++;
                    } else {
                        acc.airborneAdsbNonStalePoints++;
                    }

                    boolean hasDirectNic = directNic != null;
                    boolean hasDirectNacP = directNacP != null;
                    if (hasDirectNic) {
                        acc.directNicPoints++;
                    }
                    if (hasDirectNacP) {
                        acc.directNacPPoints++;
                    }
                    if (hasDirectNic && hasDirectNacP) {
                        acc.directBothNicAndNacPPoints++;
                    }

                    boolean nicWithin60 = !Double.isNaN(lastDirectNicTime)
                            && (pt.time() - lastDirectNicTime) >= 0.0
                            && (pt.time() - lastDirectNicTime) <= CARRY_FORWARD_MAX_SECONDS;
                    boolean nacPWithin60 = !Double.isNaN(lastDirectNacPTime)
                            && (pt.time() - lastDirectNacPTime) >= 0.0
                            && (pt.time() - lastDirectNacPTime) <= CARRY_FORWARD_MAX_SECONDS;

                    if (nicWithin60) {
                        acc.nicWithin60sPoints++;
                    }
                    if (nacPWithin60) {
                        acc.nacPWithin60sPoints++;
                    }
                    if (nicWithin60 && nacPWithin60) {
                        acc.bothWithin60sPoints++;
                    }

                    // Degraded GPS quality smoke checks (using direct airborne ADS-B nic only)
                    if (hasDirectNic) {
                        int nicValue = directNic;
                        if (nicValue >= 7 && Double.isNaN(st.seenNicGe7Time)) {
                            st.seenNicGe7Time = pt.time();
                        }
                        if (nicValue == 0) {
                            if (!Double.isNaN(st.seenNicGe7Time) && pt.time() > st.seenNicGe7Time) {
                                st.degradedInRegion = true;
                                if (st.nic0RunCount == 0) {
                                    st.nic0RunStartTime = pt.time();
                                }
                                st.nic0RunCount++;
                                if (st.nic0RunCount >= SUSTAINED_NIC0_MIN_READINGS
                                        && (pt.time() - st.nic0RunStartTime) >= SUSTAINED_NIC0_MIN_SPAN_SECONDS) {
                                    st.sustainedDegradedInRegion = true;
                                }
                            }
                        } else {
                            st.nic0RunCount = 0;
                            st.nic0RunStartTime = Double.NaN;
                        }
                    }
                } else if (pt.isMlat()) {
                    st.airborneMlat = true;
                }
            }
        }

        for (int i = 0; i < regionCount; i++) {
            PerAircraftRegionState st = states[i];
            MutableRegionCounts acc = counts[i];
            if (st.anyPoint) {
                acc.aircraftAnyPoint++;
            }
            if (st.airborneAdsb) {
                acc.aircraftAirborneAdsb++;
            }
            if (st.airborneMlat) {
                acc.aircraftAirborneMlat++;
            }
            if (st.airborneAdsb && st.airborneMlat) {
                acc.aircraftBothAirborneAdsbAndMlat++;
                if (st.degradedInRegion) {
                    acc.aircraftBothAirborneAdsbAndMlatWithDegradedNic++;
                }
            }
            if (st.degradedInRegion) {
                acc.degradedGpsQualityAircraft++;
            }
            if (st.sustainedDegradedInRegion) {
                acc.sustainedDegradedGpsQualityAircraft++;
            }
        }
    }

    /** Returns an immutable snapshot of the counts collected so far, keyed by region name. */
    public Map<String, RegionCounts> snapshot() {
        Map<String, RegionCounts> result = new LinkedHashMap<>();
        for (int i = 0; i < regions.size(); i++) {
            String name = regions.get(i).name();
            MutableRegionCounts c = counts[i];
            result.put(name, new RegionCounts(
                    name,
                    c.aircraftAnyPoint,
                    c.aircraftAirborneAdsb,
                    c.aircraftAirborneMlat,
                    c.aircraftBothAirborneAdsbAndMlat,
                    c.aircraftBothAirborneAdsbAndMlatWithDegradedNic,
                    c.totalPoints,
                    c.groundPoints,
                    c.stalePoints,
                    c.airborneAdsbPoints,
                    c.airborneAdsbNonStalePoints,
                    c.airborneAdsbStalePoints,
                    c.directNicPoints,
                    c.directNacPPoints,
                    c.directBothNicAndNacPPoints,
                    c.nicWithin60sPoints,
                    c.nacPWithin60sPoints,
                    c.bothWithin60sPoints,
                    c.degradedGpsQualityAircraft,
                    c.sustainedDegradedGpsQualityAircraft
            ));
        }
        return Map.copyOf(result);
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

    private static final class PerAircraftRegionState {
        boolean anyPoint;
        boolean airborneAdsb;
        boolean airborneMlat;
        double seenNicGe7Time = Double.NaN;
        boolean degradedInRegion;
        int nic0RunCount;
        double nic0RunStartTime = Double.NaN;
        boolean sustainedDegradedInRegion;
    }

    private static final class MutableRegionCounts {
        long aircraftAnyPoint;
        long aircraftAirborneAdsb;
        long aircraftAirborneMlat;
        long aircraftBothAirborneAdsbAndMlat;
        long aircraftBothAirborneAdsbAndMlatWithDegradedNic;
        long totalPoints;
        long groundPoints;
        long stalePoints;
        long airborneAdsbPoints;
        long airborneAdsbNonStalePoints;
        long airborneAdsbStalePoints;
        long directNicPoints;
        long directNacPPoints;
        long directBothNicAndNacPPoints;
        long nicWithin60sPoints;
        long nacPWithin60sPoints;
        long bothWithin60sPoints;
        long degradedGpsQualityAircraft;
        long sustainedDegradedGpsQualityAircraft;
    }
}
