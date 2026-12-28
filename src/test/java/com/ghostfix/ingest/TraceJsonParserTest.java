package com.ghostfix.ingest;

import com.ghostfix.model.AircraftTrack;
import com.ghostfix.model.PositionPoint;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class TraceJsonParserTest {

    private final TraceJsonParser parser = new TraceJsonParser();

    @Test
    void parsesGzipCompressedJsonWithAllFields() throws IOException {
        String json = """
                {
                  "icao": "3c66b0",
                  "r": "D-AIUP",
                  "timestamp": 1700000000.5,
                  "trace": [
                    [10.25, 58.1234, 20.5678, 35000, 452.5, 90.0, 3, -512,
                      {"type": "adsb_icao", "nic": 8, "nac_p": 9, "nav_modes": ["autopilot"]},
                      "adsb_icao", 35200, -500, 280, 1.5]
                  ]
                }
                """;

        TraceJsonParser.ParseResult result = parser.parse(new ByteArrayInputStream(gzip(json)));

        assertTrue(result.gzipCompressed());
        assertFalse(result.hadOutOfOrderTimes());
        assertEquals(0, result.malformedEntries());
        assertTrue(result.track().isPresent());

        AircraftTrack track = result.track().get();
        assertEquals("3c66b0", track.icao());
        assertEquals(1700000000.5, track.baseTimestamp());
        assertEquals(1, track.points().size());

        PositionPoint pt = track.points().get(0);
        assertEquals(1700000010.75, pt.time(), 1e-6);
        assertEquals(58.1234, pt.lat());
        assertEquals(20.5678, pt.lon());
        assertEquals(35000.0, pt.altitude());
        assertFalse(pt.onGround());
        assertEquals(452.5, pt.groundSpeed());
        assertTrue(pt.stale());
        assertTrue(pt.newLeg());
        assertEquals(8, pt.nic());
        assertEquals(9, pt.nacP());
        assertEquals("adsb_icao", pt.source());
    }

    @Test
    void rejectsCorruptGzipStream() {
        byte[] corrupt = new byte[]{0x1f, (byte) 0x8b, 0x08, 0x00, 0x11, 0x22, 0x33, 0x44};
        assertThrows(IOException.class, () -> parser.parse(new ByteArrayInputStream(corrupt)));
    }

    @Test
    void missingFieldsStayNullNeverZero() throws IOException {
        String json = """
                {
                  "icao": "abc123",
                  "timestamp": 1000.0,
                  "trace": [
                    [5.0, 57.0, 18.0],
                    [10.0, 57.1, 18.1, null, null, null, null, null, {}, null]
                  ]
                }
                """;

        TraceJsonParser.ParseResult result = parser.parse(
                new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));

        assertFalse(result.gzipCompressed());
        AircraftTrack track = result.track().orElseThrow();
        assertEquals(2, track.points().size());

        for (PositionPoint pt : track.points()) {
            assertNull(pt.altitude(), "Missing altitude must stay null, never 0");
            assertFalse(pt.onGround());
            assertNull(pt.groundSpeed(), "Missing groundSpeed must stay null, never 0");
            assertFalse(pt.stale());
            assertFalse(pt.newLeg());
            assertNull(pt.nic(), "Missing nic must stay null, never 0");
            assertNull(pt.nacP(), "Missing nacP must stay null, never 0");
            assertNull(pt.source(), "Missing source must stay null");
        }
    }

    @Test
    void handlesNullAircraftObject() throws IOException {
        String json = """
                {
                  "icao": "4ca698",
                  "timestamp": 2000.0,
                  "trace": [
                    [4.0, 56.0, 19.0, 28000, 420.0, 180.0, 0, 0, null, "adsb_icao"]
                  ]
                }
                """;

        AircraftTrack track = parser.parse(
                new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8))).track().orElseThrow();
        PositionPoint pt = track.points().get(0);

        assertEquals(28000.0, pt.altitude());
        assertEquals(420.0, pt.groundSpeed());
        assertNull(pt.nic());
        assertNull(pt.nacP());
        assertEquals("adsb_icao", pt.source());
    }

    @Test
    void handlesGroundAltitudeString() throws IOException {
        String json = """
                {
                  "icao": "4ca699",
                  "timestamp": 3000.0,
                  "trace": [
                    [1.5, 59.65, 17.92, "ground", 12.0, 210.0, 0, null, {"nic": 8, "nac_p": 9}, "adsb_icao"]
                  ]
                }
                """;

        AircraftTrack track = parser.parse(
                new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8))).track().orElseThrow();
        PositionPoint pt = track.points().get(0);

        assertTrue(pt.onGround());
        assertFalse(pt.isAirborne());
        assertNull(pt.altitude(), "Ground altitude string must leave numeric altitude null, never 0");
        assertEquals(12.0, pt.groundSpeed());
        assertEquals(8, pt.nic());
    }

    @Test
    void sortsOutOfOrderTimestampsStably() throws IOException {
        String json = """
                {
                  "trace": [
                    [30.0, 58.3, 20.0, 30000, 450.0, 0.0, 0, 0, null, "adsb_icao"],
                    [10.0, 58.1, 20.0, 30000, 450.0, 0.0, 1, 0, {"nic": 8}, "adsb_icao"],
                    [20.0, 58.2, 20.0, 30000, 450.0, 0.0, 0, 0, null, "adsb_icao"],
                    [20.0, 58.25, 20.0, 30000, 450.0, 0.0, 0, 0, null, "adsb_icao"]
                  ],
                  "timestamp": 5000.0,
                  "icao": "400001"
                }
                """;

        TraceJsonParser.ParseResult result = parser.parse(
                new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));

        assertTrue(result.hadOutOfOrderTimes());
        AircraftTrack track = result.track().orElseThrow();
        assertEquals("400001", track.icao());
        assertEquals(4, track.points().size());

        assertEquals(5010.0, track.points().get(0).time());
        assertEquals(5020.0, track.points().get(1).time());
        assertEquals(58.2, track.points().get(1).lat());
        assertEquals(5020.0, track.points().get(2).time());
        assertEquals(58.25, track.points().get(2).lat());
        assertEquals(5030.0, track.points().get(3).time());
    }

    private static byte[] gzip(String text) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }
}
