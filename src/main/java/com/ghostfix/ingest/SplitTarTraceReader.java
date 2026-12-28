package com.ghostfix.ingest;

import com.ghostfix.model.AircraftTrack;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Streams one or more split tar archive parts (such as {@code .tar.aa} and {@code .tar.ab}) as
 * a single continuous stream without extracting to disk and without holding more than one
 * {@link AircraftTrack} in memory at a time.
 */
public final class SplitTarTraceReader {

    private static final int IO_BUFFER_BYTES = 1024 * 1024; // 1 MiB sequential read buffer

    private final TraceJsonParser traceJsonParser;

    public SplitTarTraceReader() {
        this(new TraceJsonParser());
    }

    public SplitTarTraceReader(TraceJsonParser traceJsonParser) {
        this.traceJsonParser = Objects.requireNonNull(traceJsonParser, "traceJsonParser must not be null");
    }

    /**
     * Summary counts collected while streaming through a tar archive.
     */
    public record ArchiveReadStats(
            int totalTarMembers,
            int regularFileMembers,
            int traceFilesParsed,
            int traceFilesGzipCompressed,
            int traceFilesPlainJson,
            int traceFilesCorruptOrUnreadable,
            int nonTraceFilesSkipped,
            int tracesEmptyOrMissingFields,
            int tracesOutOfOrder,
            int malformedTraceEntries
    ) {}

    /**
     * Streams all {@code traces/.../trace_full_*.json[.gz]} entries across the given ordered tar
     * parts and delivers each valid {@link AircraftTrack} to {@code trackConsumer}.
     *
     * @param archiveParts  ordered list of split tar files (e.g. {@code .tar.aa}, {@code .tar.ab})
     * @param trackConsumer callback invoked once per parsed aircraft track
     * @return summary statistics of archive entries parsed, skipped, or found corrupt
     * @throws IOException if opening or reading the outer tar stream fails
     */
    public ArchiveReadStats readAll(List<Path> archiveParts, Consumer<AircraftTrack> trackConsumer) throws IOException {
        Objects.requireNonNull(archiveParts, "archiveParts must not be null");
        Objects.requireNonNull(trackConsumer, "trackConsumer must not be null");
        if (archiveParts.isEmpty()) {
            throw new IllegalArgumentException("At least one archive part is required");
        }

        int totalTarMembers = 0;
        int regularFileMembers = 0;
        int traceFilesParsed = 0;
        int traceFilesGzipCompressed = 0;
        int traceFilesPlainJson = 0;
        int traceFilesCorruptOrUnreadable = 0;
        int nonTraceFilesSkipped = 0;
        int tracesEmptyOrMissingFields = 0;
        int tracesOutOfOrder = 0;
        int malformedTraceEntries = 0;

        Enumeration<InputStream> partStreams = new LazyPathStreamEnumeration(archiveParts);
        try (InputStream combined = new BufferedInputStream(new SequenceInputStream(partStreams), IO_BUFFER_BYTES);
             TarArchiveInputStream tar = new TarArchiveInputStream(combined)) {

            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                totalTarMembers++;
                if (!entry.isFile()) {
                    continue;
                }
                regularFileMembers++;

                if (!isTraceMember(entry.getName())) {
                    nonTraceFilesSkipped++;
                    continue;
                }

                // Wrap tar stream so closing GZIPInputStream/JsonParser never closes the outer tar stream.
                InputStream entryView = new NonClosingInputStream(tar);
                try {
                    TraceJsonParser.ParseResult result = traceJsonParser.parse(entryView);
                    traceFilesParsed++;
                    if (result.gzipCompressed()) {
                        traceFilesGzipCompressed++;
                    } else {
                        traceFilesPlainJson++;
                    }
                    malformedTraceEntries += result.malformedEntries();
                    if (result.hadOutOfOrderTimes()) {
                        tracesOutOfOrder++;
                    }
                    if (result.track().isPresent()) {
                        trackConsumer.accept(result.track().get());
                    } else {
                        tracesEmptyOrMissingFields++;
                    }
                } catch (IOException corruptEntry) {
                    traceFilesCorruptOrUnreadable++;
                }
            }
        }

        return new ArchiveReadStats(
                totalTarMembers,
                regularFileMembers,
                traceFilesParsed,
                traceFilesGzipCompressed,
                traceFilesPlainJson,
                traceFilesCorruptOrUnreadable,
                nonTraceFilesSkipped,
                tracesEmptyOrMissingFields,
                tracesOutOfOrder,
                malformedTraceEntries
        );
    }

    static boolean isTraceMember(String name) {
        if (name == null) {
            return false;
        }
        String norm = name;
        while (norm.startsWith("./")) {
            norm = norm.substring(2);
        }
        if (!norm.startsWith("traces/")) {
            return false;
        }
        int lastSlash = norm.lastIndexOf('/');
        String base = lastSlash >= 0 ? norm.substring(lastSlash + 1) : norm;
        return base.startsWith("trace_full_")
                && (base.endsWith(".json") || base.endsWith(".json.gz"));
    }

    /**
     * Opens each split archive file lazily right when {@link SequenceInputStream} advances to it.
     */
    private static final class LazyPathStreamEnumeration implements Enumeration<InputStream> {
        private final List<Path> paths;
        private int index = 0;

        private LazyPathStreamEnumeration(List<Path> paths) {
            this.paths = Collections.unmodifiableList(paths);
        }

        @Override
        public boolean hasMoreElements() {
            return index < paths.size();
        }

        @Override
        public InputStream nextElement() {
            Path path = paths.get(index++);
            try {
                return Files.newInputStream(path);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException("Failed to open archive part: " + path, e);
            }
        }
    }

    /**
     * Prevents inner parsers and decompressors from closing the shared {@link TarArchiveInputStream}.
     */
    private static final class NonClosingInputStream extends FilterInputStream {
        private NonClosingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public void close() {
            // Intentionally no-op: TarArchiveInputStream manages the lifecycle of the underlying stream.
        }
    }
}
