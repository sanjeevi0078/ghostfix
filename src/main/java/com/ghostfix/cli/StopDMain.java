package com.ghostfix.cli;

import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.ghostfix.detect.StopDAnalyzer;
import com.ghostfix.ingest.SplitTarTraceReader;
import com.ghostfix.model.Region;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Single-pass CLI for STOP D:
 * <ul>
 *   <li>Max-gap sensitivity ({@code 60, 300, 900 s, no limit}) at {@code 1.0 km} allowance.</li>
 *   <li>Higher-of-previous-and-current ground speed comparison.</li>
 *   <li>Independent cluster count within {@code 1 km} of {@code 14.6316 N, 97.9064 E} at
 *       {@code >= 20,000 ft} and {@code < 60 kt}.</li>
 * </ul>
 */
public final class StopDMain {

    private static final List<Region> REPORT_REGIONS = List.of(Region.BALTIC, Region.UK, Region.INDIA);

    private StopDMain() {}

    public static void main(String[] args) throws IOException {
        Path outputPath = null;
        List<Path> archiveParts = new ArrayList<>();

        for (int i = 0; i < args.length; i++) {
            if ("--output".equals(args[i]) || "-o".equals(args[i])) {
                if (i + 1 >= args.length) {
                    System.err.println("ERROR: --output requires a file path");
                    System.exit(2);
                }
                outputPath = Path.of(args[++i]);
            } else {
                archiveParts.add(Path.of(args[i]));
            }
        }

        if (archiveParts.isEmpty()) {
            System.err.println("Usage: StopDMain [--output path.json] <part1.tar.aa> [part2.tar.ab ...]");
            System.exit(2);
        }

        long startNanos = System.nanoTime();
        SplitTarTraceReader reader = new SplitTarTraceReader();
        StopDAnalyzer analyzer = new StopDAnalyzer(REPORT_REGIONS, StopDAnalyzer.DEFAULT_VARIANTS);

        SplitTarTraceReader.ArchiveReadStats archiveStats = reader.readAll(archiveParts, analyzer::accept);
        double elapsedSeconds = (System.nanoTime() - startNanos) / 1_000_000_000.0;

        long peakHeapBytes = 0;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP && pool.getPeakUsage() != null) {
                peakHeapBytes += pool.getPeakUsage().getUsed();
            }
        }

        String json = renderJson(
                archiveParts,
                archiveStats,
                analyzer.variantSnapshot(),
                analyzer.clusterSummary(),
                elapsedSeconds,
                peakHeapBytes
        );

        if (outputPath != null) {
            Path parent = outputPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(outputPath, json, StandardCharsets.UTF_8);
            System.err.printf(
                    Locale.ROOT,
                    "Wrote %s (parsed %,d traces in %.2fs, peak heap %.1f MiB)%n",
                    outputPath,
                    archiveStats.traceFilesParsed(),
                    elapsedSeconds,
                    peakHeapBytes / (1024.0 * 1024.0)
            );
        } else {
            System.out.print(json);
        }
    }

    private static String renderJson(
            List<Path> archiveParts,
            SplitTarTraceReader.ArchiveReadStats stats,
            Map<String, Map<String, StopDAnalyzer.VariantRegionCounts>> variants,
            StopDAnalyzer.ClusterSummary cluster,
            double elapsedSeconds,
            long peakHeapBytes
    ) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        JsonFactory factory = new JsonFactory();
        try (JsonGenerator gen = factory.createGenerator(out, JsonEncoding.UTF8)) {
            gen.useDefaultPrettyPrinter();
            gen.writeStartObject();

            gen.writeNumberField("elapsed_seconds", Math.round(elapsedSeconds * 100.0) / 100.0);
            gen.writeNumberField("peak_heap_bytes", peakHeapBytes);
            gen.writeNumberField("peak_heap_mib", Math.round((peakHeapBytes / (1024.0 * 1024.0)) * 100.0) / 100.0);
            gen.writeNumberField("position_allowance_km", StopDAnalyzer.POSITION_ALLOWANCE_KM);

            gen.writeArrayFieldStart("inputs");
            for (Path part : archiveParts) {
                gen.writeString(part.toString());
            }
            gen.writeEndArray();

            gen.writeObjectFieldStart("archive_stats");
            gen.writeNumberField("total_tar_members", stats.totalTarMembers());
            gen.writeNumberField("regular_file_members", stats.regularFileMembers());
            gen.writeNumberField("trace_files_parsed", stats.traceFilesParsed());
            gen.writeNumberField("trace_files_corrupt_or_unreadable", stats.traceFilesCorruptOrUnreadable());
            gen.writeNumberField("non_trace_files_skipped", stats.nonTraceFilesSkipped());
            gen.writeEndObject();

            gen.writeObjectFieldStart("variants");
            for (Map.Entry<String, Map<String, StopDAnalyzer.VariantRegionCounts>> ve : variants.entrySet()) {
                gen.writeObjectFieldStart(ve.getKey());
                for (Region region : REPORT_REGIONS) {
                    StopDAnalyzer.VariantRegionCounts rc = ve.getValue().get(region.name());
                    gen.writeObjectFieldStart(region.name());
                    gen.writeNumberField("airborne_adsb_aircraft", rc.airborneAdsbAircraft());
                    gen.writeNumberField("candidate_aircraft", rc.candidateAircraft());
                    gen.writeNumberField("total_candidates", rc.totalCandidates());
                    gen.writeNumberField(
                            "candidate_aircraft_per_1000_airborne_adsb",
                            Math.round(rc.candidateAircraftPer1000AirborneAdsb() * 1000.0) / 1000.0
                    );
                    gen.writeEndObject();
                }
                gen.writeEndObject();
            }
            gen.writeEndObject();

            gen.writeObjectFieldStart("cluster_14_6316N_97_9064E");
            gen.writeNumberField("center_lat", cluster.centerLat());
            gen.writeNumberField("center_lon", cluster.centerLon());
            gen.writeNumberField("radius_km", cluster.radiusKm());
            gen.writeNumberField("min_altitude_ft", cluster.minAltitudeFt());
            gen.writeNumberField("max_speed_exclusive_knots", cluster.maxSpeedExclusiveKnots());
            gen.writeNumberField("matching_aircraft", cluster.matchingAircraft());
            gen.writeNumberField("matching_points", cluster.matchingPoints());
            gen.writeNumberField("matching_stale_points", cluster.matchingStalePoints());
            gen.writeNumberField("flagged_by_default_1km_detector_anywhere", cluster.flaggedByDefault1kmDetectorAnywhere());
            gen.writeNumberField("flagged_by_default_1km_detector_in_india", cluster.flaggedByDefault1kmDetectorInIndia());
            gen.writeNumberField(
                    "flagged_by_default_1km_detector_into_or_out_of_cluster",
                    cluster.flaggedByDefault1kmDetectorIntoOrOutOfCluster()
            );
            gen.writeNumberField(
                    "flagged_by_default_1km_detector_into_cluster_only",
                    cluster.flaggedByDefault1kmDetectorIntoClusterOnly()
            );
            gen.writeNumberField(
                    "flagged_by_higher_speed_fallback_first_in_india",
                    cluster.flaggedByHigherSpeedFallbackFirstInIndia()
            );
            gen.writeNumberField(
                    "flagged_by_higher_speed_fallback_first_anywhere",
                    cluster.flaggedByHigherSpeedFallbackFirstAnywhere()
            );
            gen.writeNumberField(
                    "flagged_by_higher_speed_nonnull_in_india",
                    cluster.flaggedByHigherSpeedNonnullInIndia()
            );

            writeNicMap(gen, "nic_distribution_last_seen_direct", cluster.nicDistributionLastSeenDirect());
            writeNicMap(gen, "nic_distribution_direct_on_point", cluster.nicDistributionDirectOnPoint());
            writeNicMap(gen, "nic_distribution_last_seen_direct_within_60s", cluster.nicDistributionLastSeenDirectWithin60s());
            gen.writeEndObject();

            gen.writeEndObject();
        }
        return out.toString(StandardCharsets.UTF_8) + System.lineSeparator();
    }

    private static void writeNicMap(JsonGenerator gen, String fieldName, Map<String, Long> map) throws IOException {
        gen.writeObjectFieldStart(fieldName);
        for (Map.Entry<String, Long> entry : map.entrySet()) {
            gen.writeNumberField(entry.getKey(), entry.getValue());
        }
        gen.writeEndObject();
    }
}
