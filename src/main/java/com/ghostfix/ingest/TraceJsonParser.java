package com.ghostfix.ingest;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.ghostfix.model.AircraftTrack;
import com.ghostfix.model.PositionPoint;

import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.zip.GZIPInputStream;

/**
 * Streaming parser for a single readsb trace JSON file (plain JSON or gzip-compressed JSON).
 *
 * <p>Uses Jackson's low-level {@link JsonParser} token stream directly rather than loading a DOM
 * tree. Gzip compression is detected by inspecting the two-byte gzip magic header
 * ({@code 0x1f 0x8b}), so members compressed with gzip are handled even when their filename ends
 * in {@code .json}.
 *
 * <p>Field positions follow {@code wiedehopf/readsb} {@code README-json.md} ({@code trace jsons}):
 * <ul>
 *   <li>{@code [0]} seconds after root {@code timestamp}</li>
 *   <li>{@code [1]} latitude (decimal degrees)</li>
 *   <li>{@code [2]} longitude (decimal degrees)</li>
 *   <li>{@code [3]} barometric altitude in feet, {@code "ground"}, or {@code null}</li>
 *   <li>{@code [4]} ground speed in knots, or {@code null}</li>
 *   <li>{@code [6]} flags bitfield ({@code & 1} stale, {@code & 2} new leg)</li>
 *   <li>{@code [8]} optional {@code aircraft} object carrying direct {@code nic} and {@code nac_p}</li>
 *   <li>{@code [9]} position source string, or {@code null}</li>
 * </ul>
 */
public final class TraceJsonParser {

    private static final int GZIP_MAGIC_BYTE_1 = 0x1f;
    private static final int GZIP_MAGIC_BYTE_2 = 0x8b;

    private final JsonFactory jsonFactory;

    public TraceJsonParser() {
        this.jsonFactory = new JsonFactory();
    }

    /**
     * Outcome of parsing one trace stream.
     *
     * @param track              parsed track, or empty if root {@code timestamp} or {@code trace} was missing/empty
     * @param gzipCompressed     {@code true} if the stream started with gzip magic bytes
     * @param hadOutOfOrderTimes {@code true} if timestamps were not monotonically non-decreasing and had to be sorted
     * @param malformedEntries   count of trace array entries skipped because they lacked a valid numeric time offset
     */
    public record ParseResult(
            Optional<AircraftTrack> track,
            boolean gzipCompressed,
            boolean hadOutOfOrderTimes,
            int malformedEntries
    ) {}

    /**
     * Parses one readsb trace stream (auto-detecting gzip compression).
     *
     * @param rawStream input stream positioned at the start of one trace file
     * @return parse result containing the chronologically ordered track when valid
     * @throws IOException if gzip decompression or JSON tokenization fails (e.g. corrupt gzip or truncated JSON)
     */
    public ParseResult parse(InputStream rawStream) throws IOException {
        PushbackInputStream pushback = new PushbackInputStream(rawStream, 2);
        byte[] header = new byte[2];
        int bytesRead = readFullyUpTo(pushback, header);
        if (bytesRead <= 0) {
            throw new IOException("Empty trace stream");
        }
        pushback.unread(header, 0, bytesRead);

        boolean isGzip = bytesRead == 2
                && (header[0] & 0xff) == GZIP_MAGIC_BYTE_1
                && (header[1] & 0xff) == GZIP_MAGIC_BYTE_2;

        InputStream jsonStream = isGzip ? new GZIPInputStream(pushback, 8192) : pushback;
        try (JsonParser parser = jsonFactory.createParser(jsonStream)) {
            return parseTokens(parser, isGzip);
        }
    }

    private ParseResult parseTokens(JsonParser parser, boolean isGzip) throws IOException {
        JsonToken first = parser.nextToken();
        if (first != JsonToken.START_OBJECT) {
            return new ParseResult(Optional.empty(), isGzip, false, 0);
        }

        String icao = null;
        Double baseTimestamp = null;
        List<RawPoint> rawPoints = null;
        int malformedEntries = 0;

        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String fieldName = parser.currentName();
            JsonToken valueToken = parser.nextToken();
            if ("icao".equals(fieldName)) {
                if (valueToken == JsonToken.VALUE_STRING) {
                    icao = parser.getText();
                } else {
                    parser.skipChildren();
                }
            } else if ("timestamp".equals(fieldName)) {
                if (valueToken == JsonToken.VALUE_NUMBER_FLOAT || valueToken == JsonToken.VALUE_NUMBER_INT) {
                    baseTimestamp = parser.getDoubleValue();
                } else {
                    parser.skipChildren();
                }
            } else if ("trace".equals(fieldName)) {
                if (valueToken == JsonToken.START_ARRAY) {
                    rawPoints = new ArrayList<>();
                    while (parser.nextToken() != JsonToken.END_ARRAY) {
                        if (parser.currentToken() == JsonToken.START_ARRAY) {
                            RawPoint pt = parseTraceEntry(parser);
                            if (pt != null) {
                                rawPoints.add(pt);
                            } else {
                                malformedEntries++;
                            }
                        } else {
                            malformedEntries++;
                            parser.skipChildren();
                        }
                    }
                } else {
                    parser.skipChildren();
                }
            } else {
                parser.skipChildren();
            }
        }

        if (baseTimestamp == null || rawPoints == null || rawPoints.isEmpty()) {
            return new ParseResult(Optional.empty(), isGzip, false, malformedEntries);
        }

        List<PositionPoint> points = new ArrayList<>(rawPoints.size());
        double prevTime = Double.NEGATIVE_INFINITY;
        boolean outOfOrder = false;
        double base = baseTimestamp;

        for (RawPoint raw : rawPoints) {
            double absTime = base + raw.offsetSeconds;
            if (absTime < prevTime) {
                outOfOrder = true;
            }
            prevTime = absTime;
            points.add(new PositionPoint(
                    absTime,
                    raw.lat,
                    raw.lon,
                    raw.altitude,
                    raw.onGround,
                    raw.groundSpeed,
                    raw.stale,
                    raw.newLeg,
                    raw.nic,
                    raw.nacP,
                    raw.source
            ));
        }

        if (outOfOrder) {
            points.sort(Comparator.comparingDouble(PositionPoint::time));
        }

        return new ParseResult(
                Optional.of(new AircraftTrack(icao, base, points)),
                isGzip,
                outOfOrder,
                malformedEntries
        );
    }

    private RawPoint parseTraceEntry(JsonParser parser) throws IOException {
        Double offsetSeconds = null;
        Double lat = null;
        Double lon = null;
        Double altitude = null;
        boolean onGround = false;
        Double groundSpeed = null;
        boolean stale = false;
        boolean newLeg = false;
        Integer nic = null;
        Integer nacP = null;
        String source = null;

        int index = 0;
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            JsonToken token = parser.currentToken();
            switch (index) {
                case 0 -> {
                    if (isNumber(token)) {
                        offsetSeconds = parser.getDoubleValue();
                    } else {
                        parser.skipChildren();
                    }
                }
                case 1 -> {
                    if (isNumber(token)) {
                        lat = parser.getDoubleValue();
                    } else {
                        parser.skipChildren();
                    }
                }
                case 2 -> {
                    if (isNumber(token)) {
                        lon = parser.getDoubleValue();
                    } else {
                        parser.skipChildren();
                    }
                }
                case 3 -> {
                    if (isNumber(token)) {
                        altitude = parser.getDoubleValue();
                    } else if (token == JsonToken.VALUE_STRING) {
                        if ("ground".equals(parser.getText())) {
                            onGround = true;
                        }
                    } else {
                        parser.skipChildren();
                    }
                }
                case 4 -> {
                    if (isNumber(token)) {
                        groundSpeed = parser.getDoubleValue();
                    } else {
                        parser.skipChildren();
                    }
                }
                case 6 -> {
                    if (token == JsonToken.VALUE_NUMBER_INT) {
                        int flags = parser.getIntValue();
                        stale = (flags & 1) != 0;
                        newLeg = (flags & 2) != 0;
                    } else {
                        parser.skipChildren();
                    }
                }
                case 8 -> {
                    if (token == JsonToken.START_OBJECT) {
                        while (parser.nextToken() != JsonToken.END_OBJECT) {
                            String acField = parser.currentName();
                            JsonToken acVal = parser.nextToken();
                            if ("nic".equals(acField)) {
                                if (acVal == JsonToken.VALUE_NUMBER_INT) {
                                    nic = parser.getIntValue();
                                } else {
                                    parser.skipChildren();
                                }
                            } else if ("nac_p".equals(acField)) {
                                if (acVal == JsonToken.VALUE_NUMBER_INT) {
                                    nacP = parser.getIntValue();
                                } else {
                                    parser.skipChildren();
                                }
                            } else {
                                parser.skipChildren();
                            }
                        }
                    } else {
                        parser.skipChildren();
                    }
                }
                case 9 -> {
                    if (token == JsonToken.VALUE_STRING) {
                        source = parser.getText();
                    } else {
                        parser.skipChildren();
                    }
                }
                default -> parser.skipChildren();
            }
            index++;
        }

        if (index < 3 || offsetSeconds == null) {
            return null;
        }
        return new RawPoint(offsetSeconds, lat, lon, altitude, onGround, groundSpeed, stale, newLeg, nic, nacP, source);
    }

    private static boolean isNumber(JsonToken token) {
        return token == JsonToken.VALUE_NUMBER_FLOAT || token == JsonToken.VALUE_NUMBER_INT;
    }

    private static int readFullyUpTo(InputStream in, byte[] buf) throws IOException {
        int total = 0;
        while (total < buf.length) {
            int n = in.read(buf, total, buf.length - total);
            if (n < 0) {
                break;
            }
            total += n;
        }
        return total;
    }

    private record RawPoint(
            double offsetSeconds,
            Double lat,
            Double lon,
            Double altitude,
            boolean onGround,
            Double groundSpeed,
            boolean stale,
            boolean newLeg,
            Integer nic,
            Integer nacP,
            String source
    ) {}
}
