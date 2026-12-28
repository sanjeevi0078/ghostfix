package com.ghostfix.cli;

import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.ghostfix.ingest.RegionStatsCollector;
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
import java.util.Map;

/**
 * Command-line entry point for cross-checking Java streaming ingestion counts against the Python
 * STOP A JSON report.
 *
 * <p>Usage:
 * <pre>
 *   java -cp ... com.ghostfix.cli.RegionCrossCheckMain [--output results/java_crosscheck.json] \
 *       data/raw/v2026.12.27-planes-readsb-prod-0.tar.aa \
 *       data/raw/v2026.12.27-planes-readsb-prod-0.tar.ab
 * </pre>
 */
public final class RegionCrossCheckMain {

    private RegionCrossCheckMain() {}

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
            System.err.println("Usage: RegionCrossCheckMain [--output path.json] <part1.tar.aa> [part2.tar.ab ...]");
            System.exit(2);
        }

        long startNanos = System.nanoTime();
        SplitTarTraceReader reader = new SplitTarTraceReader();
        RegionStatsCollector collector = new RegionStatsCollector(Region.DEFAULT_REGIONS);

        SplitTarTraceReader.ArchiveReadStats archiveStats = reader.readAll(archiveParts, collector::accept);
        double elapsedSeconds = (System.nanoTime() - startNanos) / 1_000_000_000.0;

        long peakHeapBytes = 0;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP && pool.getPeakUsage() != null) {
                peakHeapBytes += pool.getPeakUsage().getUsed();
            }
        }

        Map<String, RegionStatsCollector.RegionCounts> snapshot = collector.snapshot();
        String json = renderJson(archiveParts, archiveStats, snapshot, elapsedSeconds, peakHeapBytes);

        if (outputPath != null) {
            Path parent = outputPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(outputPath, json, StandardCharsets.UTF_8);
            System.err.printf(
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
            Map<String, RegionStatsCollector.RegionCounts> regions,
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

            gen.writeArrayFieldStart("inputs");
            for (Path part : archiveParts) {
                gen.writeString(part.toString());
            }
            gen.writeEndArray();

            gen.writeObjectFieldStart("archive_stats");
            gen.writeNumberField("total_tar_members", stats.totalTarMembers());
            gen.writeNumberField("regular_file_members", stats.regularFileMembers());
            gen.writeNumberField("trace_files_parsed", stats.traceFilesParsed());
            gen.writeNumberField("trace_files_gzip_compressed", stats.traceFilesGzipCompressed());
            gen.writeNumberField("trace_files_plain_json", stats.traceFilesPlainJson());
            gen.writeNumberField("trace_files_corrupt_or_unreadable", stats.traceFilesCorruptOrUnreadable());
            gen.writeNumberField("non_trace_files_skipped", stats.nonTraceFilesSkipped());
            gen.writeNumberField("traces_empty_or_missing_fields", stats.tracesEmptyOrMissingFields());
            gen.writeNumberField("traces_out_of_order", stats.tracesOutOfOrder());
            gen.writeNumberField("malformed_trace_entries", stats.malformedTraceEntries());
            gen.writeEndObject();

            gen.writeObjectFieldStart("regions");
            for (Region region : Region.DEFAULT_REGIONS) {
                RegionStatsCollector.RegionCounts rc = regions.get(region.name());
                gen.writeObjectFieldStart(region.name());
                gen.writeNumberField("aircraft_any_point", rc.aircraftAnyPoint());
                gen.writeNumberField("aircraft_airborne_adsb", rc.aircraftAirborneAdsb());
                gen.writeNumberField("aircraft_airborne_mlat", rc.aircraftAirborneMlat());
                gen.writeNumberField("aircraft_both_airborne_adsb_and_mlat", rc.aircraftBothAirborneAdsbAndMlat());
                gen.writeNumberField(
                        "aircraft_both_airborne_adsb_and_mlat_with_degraded_nic",
                        rc.aircraftBothAirborneAdsbAndMlatWithDegradedNic()
                );
                gen.writeNumberField("total_points", rc.totalPoints());
                gen.writeNumberField("ground_points", rc.groundPoints());
                gen.writeNumberField("stale_points", rc.stalePoints());
                gen.writeNumberField("airborne_adsb_points", rc.airborneAdsbPoints());
                gen.writeNumberField("airborne_adsb_non_stale_points", rc.airborneAdsbNonStalePoints());
                gen.writeNumberField("airborne_adsb_stale_points", rc.airborneAdsbStalePoints());
                gen.writeNumberField("direct_nic_points", rc.directNicPoints());
                gen.writeNumberField("direct_nac_p_points", rc.directNacPPoints());
                gen.writeNumberField("direct_both_nic_and_nac_p_points", rc.directBothNicAndNacPPoints());
                gen.writeNumberField("nic_within_60s_points", rc.nicWithin60sPoints());
                gen.writeNumberField("nac_p_within_60s_points", rc.nacPWithin60sPoints());
                gen.writeNumberField("both_within_60s_points", rc.bothWithin60sPoints());
                gen.writeNumberField("degraded_gps_quality_aircraft", rc.degradedGpsQualityAircraft());
                gen.writeNumberField(
                        "sustained_degraded_gps_quality_aircraft",
                        rc.sustainedDegradedGpsQualityAircraft()
                );
                gen.writeEndObject();
            }
            gen.writeEndObject();

            gen.writeEndObject();
        }
        return out.toString(StandardCharsets.UTF_8) + System.lineSeparator();
    }
}
