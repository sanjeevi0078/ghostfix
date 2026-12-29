package com.ghostfix.cli;

import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.ghostfix.detect.PositionJumpDetector;
import com.ghostfix.detect.PositionJumpSweep;
import com.ghostfix.ingest.SplitTarTraceReader;
import com.ghostfix.model.Region;

import java.io.BufferedWriter;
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
 * Command-line entry point that streams a split tar archive once through
 * {@link PositionJumpDetector}, computes regional counts and an allowance sensitivity table
 * ({@code 0.5, 1.0, 2.0, 5.0 km}), and writes a fixed-seed CSV sample of candidates for manual
 * review.
 */
public final class PositionJumpMain {

    private static final List<Region> REPORT_REGIONS = List.of(Region.BALTIC, Region.UK, Region.INDIA);

    private PositionJumpMain() {}

    public static void main(String[] args) throws IOException {
        Path jsonOut = null;
        Path csvOut = null;
        long seed = 42L;
        int sampleSize = 20;
        List<Path> archiveParts = new ArrayList<>();

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--json-out", "-o" -> {
                    if (i + 1 >= args.length) {
                        System.err.println("ERROR: --json-out requires a file path");
                        System.exit(2);
                    }
                    jsonOut = Path.of(args[++i]);
                }
                case "--csv-out" -> {
                    if (i + 1 >= args.length) {
                        System.err.println("ERROR: --csv-out requires a file path");
                        System.exit(2);
                    }
                    csvOut = Path.of(args[++i]);
                }
                case "--seed" -> {
                    if (i + 1 >= args.length) {
                        System.err.println("ERROR: --seed requires a long integer");
                        System.exit(2);
                    }
                    seed = Long.parseLong(args[++i]);
                }
                case "--sample-size" -> {
                    if (i + 1 >= args.length) {
                        System.err.println("ERROR: --sample-size requires an integer");
                        System.exit(2);
                    }
                    sampleSize = Integer.parseInt(args[++i]);
                }
                default -> archiveParts.add(Path.of(args[i]));
            }
        }

        if (archiveParts.isEmpty()) {
            System.err.println("Usage: PositionJumpMain [--json-out path.json] [--csv-out path.csv] "
                    + "[--seed 42] [--sample-size 20] <part1.tar.aa> [part2.tar.ab ...]");
            System.exit(2);
        }

        long startNanos = System.nanoTime();
        SplitTarTraceReader reader = new SplitTarTraceReader();
        PositionJumpSweep sweep = new PositionJumpSweep(
                REPORT_REGIONS,
                PositionJumpSweep.DEFAULT_ALLOWANCES_KM,
                PositionJumpSweep.DEFAULT_SAMPLE_ALLOWANCE_KM,
                sampleSize,
                seed
        );

        SplitTarTraceReader.ArchiveReadStats archiveStats = reader.readAll(archiveParts, sweep::accept);
        double elapsedSeconds = (System.nanoTime() - startNanos) / 1_000_000_000.0;

        long peakHeapBytes = 0;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP && pool.getPeakUsage() != null) {
                peakHeapBytes += pool.getPeakUsage().getUsed();
            }
        }

        Map<Double, Map<String, PositionJumpSweep.RegionAllowanceResult>> results = sweep.snapshot();
        List<PositionJumpSweep.SampledCandidate> sample = sweep.sampledCandidates();

        String json = renderJson(archiveParts, archiveStats, sweep, results, elapsedSeconds, peakHeapBytes);
        if (jsonOut != null) {
            Path parent = jsonOut.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(jsonOut, json, StandardCharsets.UTF_8);
            System.err.printf(
                    Locale.ROOT,
                    "Wrote %s (parsed %,d traces in %.2fs, peak heap %.1f MiB)%n",
                    jsonOut,
                    archiveStats.traceFilesParsed(),
                    elapsedSeconds,
                    peakHeapBytes / (1024.0 * 1024.0)
            );
        } else {
            System.out.print(json);
        }

        if (csvOut != null) {
            writeSampleCsv(csvOut, sample);
            System.err.printf(
                    Locale.ROOT,
                    "Wrote %s (%d sampled candidates at %.1f km allowance, seed=%d)%n",
                    csvOut,
                    sample.size(),
                    sweep.sampleAllowanceKm(),
                    seed
            );
        }
    }

    public static void writeSampleCsv(Path csvPath, List<PositionJumpSweep.SampledCandidate> sample) throws IOException {
        Path parent = csvPath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (BufferedWriter w = Files.newBufferedWriter(csvPath, StandardCharsets.UTF_8)) {
            w.write("region,icao,time,prev_lat,prev_lon,lat,lon,seconds,moved_km,allowed_km,ground_speed,nic,stale,my_verdict");
            w.newLine();
            for (PositionJumpSweep.SampledCandidate sc : sample) {
                PositionJumpDetector.JumpDetail d = sc.detail();
                w.write(String.format(
                        Locale.ROOT,
                        "%s,%s,%.2f,%.6f,%.6f,%.6f,%.6f,%.2f,%.4f,%.4f,%s,%s,%s,",
                        csvField(sc.regionName()),
                        csvField(d.icao()),
                        d.time(),
                        d.prevLat(),
                        d.prevLon(),
                        d.lat(),
                        d.lon(),
                        d.seconds(),
                        d.movedKm(),
                        d.allowedKm(),
                        d.groundSpeed() != null ? String.format(Locale.ROOT, "%.1f", d.groundSpeed()) : "",
                        d.nic() != null ? Integer.toString(d.nic()) : "",
                        Boolean.toString(d.stale())
                ));
                w.newLine();
            }
        }
    }

    private static String csvField(String value) {
        if (value == null) {
            return "";
        }
        if (value.indexOf(',') >= 0 || value.indexOf('"') >= 0 || value.indexOf('\n') >= 0) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }

    private static String renderJson(
            List<Path> archiveParts,
            SplitTarTraceReader.ArchiveReadStats stats,
            PositionJumpSweep sweep,
            Map<Double, Map<String, PositionJumpSweep.RegionAllowanceResult>> results,
            double elapsedSeconds,
            long peakHeapBytes
    ) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        JsonFactory factory = new JsonFactory();
        try (JsonGenerator gen = factory.createGenerator(out, JsonEncoding.UTF8)) {
            gen.useDefaultPrettyPrinter();
            gen.writeStartObject();

            gen.writeStringField("detector", PositionJumpDetector.DETECTOR_NAME);
            gen.writeNumberField("elapsed_seconds", Math.round(elapsedSeconds * 100.0) / 100.0);
            gen.writeNumberField("peak_heap_bytes", peakHeapBytes);
            gen.writeNumberField("peak_heap_mib", Math.round((peakHeapBytes / (1024.0 * 1024.0)) * 100.0) / 100.0);
            gen.writeNumberField("sample_seed", sweep.seed());
            gen.writeNumberField("sample_size_per_region", sweep.sampleSize());
            gen.writeNumberField("sample_allowance_km", sweep.sampleAllowanceKm());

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

            gen.writeObjectFieldStart("sensitivity_by_allowance_km");
            for (Map.Entry<Double, Map<String, PositionJumpSweep.RegionAllowanceResult>> entry : results.entrySet()) {
                String allowanceKey = formatAllowanceKey(entry.getKey());
                gen.writeObjectFieldStart(allowanceKey);
                for (Region region : REPORT_REGIONS) {
                    PositionJumpSweep.RegionAllowanceResult r = entry.getValue().get(region.name());
                    gen.writeObjectFieldStart(region.name());
                    gen.writeNumberField("airborne_adsb_aircraft", r.airborneAdsbAircraft());
                    gen.writeNumberField("sustained_nic0_aircraft_in_region", r.sustainedNic0AircraftInRegion());
                    gen.writeNumberField("candidate_aircraft", r.candidateAircraft());
                    gen.writeNumberField("total_candidates", r.totalCandidates());
                    gen.writeNumberField(
                            "candidate_aircraft_per_1000_airborne_adsb",
                            Math.round(r.candidateAircraftPer1000AirborneAdsb() * 1000.0) / 1000.0
                    );
                    gen.writeNumberField(
                            "candidate_aircraft_with_sustained_nic0_in_region",
                            r.candidateAircraftWithSustainedNic0InRegion()
                    );
                    gen.writeNumberField(
                            "candidate_aircraft_with_sustained_nic0_anywhere",
                            r.candidateAircraftWithSustainedNic0Anywhere()
                    );
                    gen.writeEndObject();
                }
                gen.writeEndObject();
            }
            gen.writeEndObject();

            gen.writeEndObject();
        }
        return out.toString(StandardCharsets.UTF_8) + System.lineSeparator();
    }

    private static String formatAllowanceKey(double km) {
        if (km == Math.floor(km)) {
            return String.format(Locale.ROOT, "%.0f", km);
        }
        return String.format(Locale.ROOT, "%.1f", km);
    }
}
