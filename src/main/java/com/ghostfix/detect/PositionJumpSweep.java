package com.ghostfix.detect;

import com.ghostfix.ingest.RegionStatsCollector;
import com.ghostfix.model.AircraftTrack;
import com.ghostfix.model.PositionPoint;
import com.ghostfix.model.Region;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;

/**
 * Single-pass streaming evaluator for {@link PositionJumpDetector} across multiple regions and
 * position-noise allowances.
 *
 * <p>Consumes one {@link AircraftTrack} at a time in bounded memory:
 * <ul>
 *   <li>Assigns each candidate to a region by the candidate's own position ({@code lat, lon}).</li>
 *   <li>Counts airborne ADS-B aircraft, candidate aircraft, total candidates, rate per 1,000
 *       airborne ADS-B aircraft, and overlap with sustained degraded GPS quality (&ge;3 consecutive
 *       direct airborne ADS-B {@code nic = 0} readings spanning &ge;60 s after {@code nic >= 7}).</li>
 *   <li>Uses fixed-seed Algorithm R reservoir sampling to retain a uniform random sample of up to
 *       {@code sampleSize} candidates per region for the primary allowance without keeping all
 *       candidates in memory.</li>
 * </ul>
 */
public final class PositionJumpSweep {

    public static final List<Double> DEFAULT_ALLOWANCES_KM = List.of(0.5, 1.0, 2.0, 5.0);
    public static final double DEFAULT_SAMPLE_ALLOWANCE_KM = 1.0;

    private final List<Region> regions;
    private final List<PositionJumpDetector> detectors;
    private final int sampleDetectorIndex;
    private final int sampleSize;
    private final long seed;

    // Region-level denominators (independent of position allowance)
    private final long[] airborneAdsbAircraft;
    private final long[] sustainedNic0AircraftInRegion;

    // [allowanceIndex][regionIndex] counters
    private final MutableAllowanceRegionCounts[][] counts;

    // Reservoir samplers per region for sampleDetectorIndex
    private final ReservoirSampler[] samplers;

    public PositionJumpSweep(
            List<Region> regions,
            List<Double> allowancesKm,
            double sampleAllowanceKm,
            int sampleSize,
            long seed
    ) {
        Objects.requireNonNull(regions, "regions must not be null");
        Objects.requireNonNull(allowancesKm, "allowancesKm must not be null");
        if (regions.isEmpty() || allowancesKm.isEmpty()) {
            throw new IllegalArgumentException("regions and allowancesKm must not be empty");
        }
        if (sampleSize < 0) {
            throw new IllegalArgumentException("sampleSize must be >= 0");
        }

        this.regions = List.copyOf(regions);
        this.detectors = new ArrayList<>(allowancesKm.size());
        int foundSampleIdx = -1;
        for (int i = 0; i < allowancesKm.size(); i++) {
            double allowance = allowancesKm.get(i);
            this.detectors.add(new PositionJumpDetector(allowance));
            if (Double.compare(allowance, sampleAllowanceKm) == 0) {
                foundSampleIdx = i;
            }
        }
        if (foundSampleIdx < 0) {
            throw new IllegalArgumentException("sampleAllowanceKm (" + sampleAllowanceKm + ") must be in allowancesKm");
        }
        this.sampleDetectorIndex = foundSampleIdx;
        this.sampleSize = sampleSize;
        this.seed = seed;

        int rCount = this.regions.size();
        int aCount = this.detectors.size();
        this.airborneAdsbAircraft = new long[rCount];
        this.sustainedNic0AircraftInRegion = new long[rCount];
        this.counts = new MutableAllowanceRegionCounts[aCount][rCount];
        for (int a = 0; a < aCount; a++) {
            for (int r = 0; r < rCount; r++) {
                this.counts[a][r] = new MutableAllowanceRegionCounts();
            }
        }
        this.samplers = new ReservoirSampler[rCount];
        for (int r = 0; r < rCount; r++) {
            // Independent deterministic RNG per region derived from the fixed seed
            this.samplers[r] = new ReservoirSampler(sampleSize, new Random(seed + (r * 1009L)));
        }
    }

    /** Immutable summary for one (allowance, region) cell. */
    public record RegionAllowanceResult(
            double allowanceKm,
            String regionName,
            long airborneAdsbAircraft,
            long sustainedNic0AircraftInRegion,
            long candidateAircraft,
            long totalCandidates,
            double candidateAircraftPer1000AirborneAdsb,
            long candidateAircraftWithSustainedNic0InRegion,
            long candidateAircraftWithSustainedNic0Anywhere
    ) {}

    /** One sampled candidate paired with the region its position fell into. */
    public record SampledCandidate(
            String regionName,
            PositionJumpDetector.JumpDetail detail
    ) {}

    /** Processes one chronologically ordered aircraft track in constant per-track memory. */
    public void accept(AircraftTrack track) {
        List<PositionPoint> points = track.points();
        if (points.isEmpty() || !touchesAnyRegion(points)) {
            return;
        }

        int rCount = regions.size();
        boolean[] hasAirborneAdsb = new boolean[rCount];
        NicState[] nicInRegion = new NicState[rCount];
        for (int r = 0; r < rCount; r++) {
            nicInRegion[r] = new NicState();
        }
        NicState nicAnywhere = new NicState();

        for (PositionPoint pt : points) {
            if (!pt.isAirborne() || !pt.isDirectAdsb()) {
                continue;
            }
            if (pt.nic() != null) {
                nicAnywhere.observe(pt.time(), pt.nic());
            }
            if (!pt.hasCoordinates()) {
                continue;
            }
            for (int r = 0; r < rCount; r++) {
                if (regions.get(r).contains(pt)) {
                    hasAirborneAdsb[r] = true;
                    if (pt.nic() != null) {
                        nicInRegion[r].observe(pt.time(), pt.nic());
                    }
                }
            }
        }

        for (int r = 0; r < rCount; r++) {
            if (hasAirborneAdsb[r]) {
                airborneAdsbAircraft[r]++;
            }
            if (nicInRegion[r].sustained) {
                sustainedNic0AircraftInRegion[r]++;
            }
        }

        int aCount = detectors.size();
        for (int a = 0; a < aCount; a++) {
            List<PositionJumpDetector.JumpDetail> jumps = detectors.get(a).detectDetailed(track);
            if (jumps.isEmpty()) {
                continue;
            }
            boolean[] aircraftFlaggedInRegion = new boolean[rCount];
            for (PositionJumpDetector.JumpDetail jump : jumps) {
                for (int r = 0; r < rCount; r++) {
                    if (regions.get(r).contains(jump.lat(), jump.lon())) {
                        counts[a][r].totalCandidates++;
                        aircraftFlaggedInRegion[r] = true;
                        if (a == sampleDetectorIndex) {
                            samplers[r].offer(new SampledCandidate(regions.get(r).name(), jump));
                        }
                    }
                }
            }
            for (int r = 0; r < rCount; r++) {
                if (aircraftFlaggedInRegion[r]) {
                    counts[a][r].candidateAircraft++;
                    if (nicInRegion[r].sustained) {
                        counts[a][r].candidateAircraftWithSustainedNic0InRegion++;
                    }
                    if (nicAnywhere.sustained) {
                        counts[a][r].candidateAircraftWithSustainedNic0Anywhere++;
                    }
                }
            }
        }
    }

    /** Returns sensitivity results keyed by allowance (km) then region name. */
    public Map<Double, Map<String, RegionAllowanceResult>> snapshot() {
        Map<Double, Map<String, RegionAllowanceResult>> byAllowance = new LinkedHashMap<>();
        for (int a = 0; a < detectors.size(); a++) {
            double allowanceKm = detectors.get(a).positionAllowanceKm();
            Map<String, RegionAllowanceResult> byRegion = new LinkedHashMap<>();
            for (int r = 0; r < regions.size(); r++) {
                String regionName = regions.get(r).name();
                long denom = airborneAdsbAircraft[r];
                MutableAllowanceRegionCounts c = counts[a][r];
                double per1000 = denom > 0 ? (1000.0 * c.candidateAircraft / denom) : 0.0;
                byRegion.put(regionName, new RegionAllowanceResult(
                        allowanceKm,
                        regionName,
                        denom,
                        sustainedNic0AircraftInRegion[r],
                        c.candidateAircraft,
                        c.totalCandidates,
                        per1000,
                        c.candidateAircraftWithSustainedNic0InRegion,
                        c.candidateAircraftWithSustainedNic0Anywhere
                ));
            }
            byAllowance.put(allowanceKm, Map.copyOf(byRegion));
        }
        return Map.copyOf(byAllowance);
    }

    /** Returns the fixed-seed candidate sample per region (in region order). */
    public List<SampledCandidate> sampledCandidates() {
        List<SampledCandidate> all = new ArrayList<>();
        for (ReservoirSampler sampler : samplers) {
            all.addAll(sampler.items());
        }
        return List.copyOf(all);
    }

    public long seed() {
        return seed;
    }

    public int sampleSize() {
        return sampleSize;
    }

    public double sampleAllowanceKm() {
        return detectors.get(sampleDetectorIndex).positionAllowanceKm();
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

    /** Tracks sustained degraded GPS quality (>=3 consecutive direct nic=0 over >=60 s after nic>=7). */
    private static final class NicState {
        double seenNicGe7Time = Double.NaN;
        int nic0RunCount;
        double nic0RunStartTime = Double.NaN;
        boolean sustained;

        void observe(double time, int nic) {
            if (nic >= 7 && Double.isNaN(seenNicGe7Time)) {
                seenNicGe7Time = time;
            }
            if (nic == 0) {
                if (!Double.isNaN(seenNicGe7Time) && time > seenNicGe7Time) {
                    if (nic0RunCount == 0) {
                        nic0RunStartTime = time;
                    }
                    nic0RunCount++;
                    if (nic0RunCount >= RegionStatsCollector.SUSTAINED_NIC0_MIN_READINGS
                            && (time - nic0RunStartTime) >= RegionStatsCollector.SUSTAINED_NIC0_MIN_SPAN_SECONDS) {
                        sustained = true;
                    }
                }
            } else {
                nic0RunCount = 0;
                nic0RunStartTime = Double.NaN;
            }
        }
    }

    private static final class MutableAllowanceRegionCounts {
        long candidateAircraft;
        long totalCandidates;
        long candidateAircraftWithSustainedNic0InRegion;
        long candidateAircraftWithSustainedNic0Anywhere;
    }

    /** Fixed-seed Algorithm R reservoir sampler for uniform streaming sampling without full buffering. */
    private static final class ReservoirSampler {
        private final int capacity;
        private final Random random;
        private final List<SampledCandidate> reservoir;
        private long seen;

        private ReservoirSampler(int capacity, Random random) {
            this.capacity = capacity;
            this.random = random;
            this.reservoir = new ArrayList<>(capacity);
        }

        void offer(SampledCandidate item) {
            if (capacity == 0) {
                return;
            }
            seen++;
            if (reservoir.size() < capacity) {
                reservoir.add(item);
            } else {
                long slot = random.nextLong(seen);
                if (slot < capacity) {
                    reservoir.set((int) slot, item);
                }
            }
        }

        List<SampledCandidate> items() {
            return List.copyOf(reservoir);
        }
    }
}
