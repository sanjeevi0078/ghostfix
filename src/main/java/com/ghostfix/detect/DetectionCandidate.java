package com.ghostfix.detect;

/**
 * One flagged point produced by a {@link Detector}.
 *
 * <p>Flagged outputs are called <strong>candidates</strong>, never confirmed spoofing or jamming:
 * a detector raises an anomaly for downstream evaluation and false-positive measurement.
 *
 * @param icao         24-bit hex ICAO identifier of the aircraft
 * @param time         Unix epoch timestamp (seconds) of the flagged position point
 * @param lat          latitude of the flagged position point (decimal degrees)
 * @param lon          longitude of the flagged position point (decimal degrees)
 * @param detectorName identifier of the detector that produced this candidate
 * @param reason       short human-readable description of why the point was flagged
 */
public record DetectionCandidate(
        String icao,
        double time,
        double lat,
        double lon,
        String detectorName,
        String reason
) {}
