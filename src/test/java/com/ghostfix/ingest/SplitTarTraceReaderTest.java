package com.ghostfix.ingest;

import com.ghostfix.model.AircraftTrack;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class SplitTarTraceReaderTest {

    @TempDir
    Path tempDir;

    @Test
    void streamsRecordCrossingBoundaryBetweenTwoTarPartsAndSkipsCorruptEntries() throws IOException {
        String trace1 = """
                {"icao":"aaa001","timestamp":1000.0,"trace":[
                  [0.0, 58.0, 20.0, 32000, 440.0, 90.0, 1, 0, {"nic":8,"nac_p":9}, "adsb_icao"]
                ]}
                """;
        // Large enough payload that splitting mid-tar cuts straight across this gzipped trace entry
        StringBuilder trace2Builder = new StringBuilder();
        trace2Builder.append("{\"icao\":\"bbb002\",\"timestamp\":2000.0,\"trace\":[");
        for (int i = 0; i < 60; i++) {
            if (i > 0) {
                trace2Builder.append(',');
            }
            trace2Builder.append(String.format(
                    "[%.2f, %.5f, %.5f, 34000, 450.0, 90.0, 0, 0, %s, \"adsb_icao\"]",
                    i * 5.0,
                    57.0 + i * 0.005,
                    19.0 + i * 0.005,
                    (i % 4 == 0) ? "{\"nic\":8,\"nac_p\":9}" : "null"
            ));
        }
        trace2Builder.append("]}");
        String trace2 = trace2Builder.toString();

        String trace3Plain = """
                {"icao":"ccc003","timestamp":3000.0,"trace":[
                  [2.0, 51.5, -0.1, "ground", 5.0, 10.0, 0, null, null, "adsb_icao"]
                ]}
                """;

        byte[] corruptGzip = new byte[]{0x1f, (byte) 0x8b, 0x08, 0x00, 0x01, 0x02, 0x03, 0x04, 0x05};

        ByteArrayOutputStream tarBytesOut = new ByteArrayOutputStream();
        int midEntrySplitOffset;
        try (TarArchiveOutputStream tarOut = new TarArchiveOutputStream(tarBytesOut)) {
            addTarFile(tarOut, "./LICENSE-ODbL.txt", "ODbL text".getBytes(StandardCharsets.UTF_8));
            addTarFile(tarOut, "./traces/01/trace_full_aaa001.json", gzip(trace1));
            addTarFile(tarOut, "./traces/02/trace_full_bad000.json", corruptGzip);

            int beforeTrace2 = tarBytesOut.size();
            byte[] trace2Gzip = gzip(trace2);
            addTarFile(tarOut, "./traces/02/trace_full_bbb002.json", trace2Gzip);
            // Cut intentionally inside trace2's data payload (not on a 512-byte tar block boundary)
            midEntrySplitOffset = beforeTrace2 + 512 + (trace2Gzip.length / 2) + 7;

            addTarFile(tarOut, "./heatmap/00.bin.ttf", new byte[]{1, 2, 3, 4});
            addTarFile(tarOut, "./traces/03/trace_full_ccc003.json", trace3Plain.getBytes(StandardCharsets.UTF_8));
        }

        byte[] fullTar = tarBytesOut.toByteArray();
        assertTrue(midEntrySplitOffset > 0 && midEntrySplitOffset < fullTar.length);

        Path partAa = tempDir.resolve("fixture.tar.aa");
        Path partAb = tempDir.resolve("fixture.tar.ab");
        Files.write(partAa, Arrays.copyOfRange(fullTar, 0, midEntrySplitOffset));
        Files.write(partAb, Arrays.copyOfRange(fullTar, midEntrySplitOffset, fullTar.length));

        SplitTarTraceReader reader = new SplitTarTraceReader();
        List<AircraftTrack> tracks = new ArrayList<>();
        SplitTarTraceReader.ArchiveReadStats stats = reader.readAll(List.of(partAa, partAb), tracks::add);

        assertEquals(3, stats.traceFilesParsed());
        assertEquals(2, stats.traceFilesGzipCompressed());
        assertEquals(1, stats.traceFilesPlainJson());
        assertEquals(1, stats.traceFilesCorruptOrUnreadable());
        assertEquals(2, stats.nonTraceFilesSkipped());
        assertEquals(3, tracks.size());

        assertEquals("aaa001", tracks.get(0).icao());
        assertEquals("bbb002", tracks.get(1).icao());
        assertEquals(60, tracks.get(1).points().size());
        assertEquals("ccc003", tracks.get(2).icao());
        assertTrue(tracks.get(2).points().get(0).onGround());
    }

    private static void addTarFile(TarArchiveOutputStream tarOut, String name, byte[] content) throws IOException {
        TarArchiveEntry entry = new TarArchiveEntry(name);
        entry.setSize(content.length);
        tarOut.putArchiveEntry(entry);
        tarOut.write(content);
        tarOut.closeArchiveEntry();
    }

    private static byte[] gzip(String text) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }
}
