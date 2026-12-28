package com.ghostfix.model;

/**
 * One position sample from a readsb aircraft trace.
 *
 * <p>Nullable boxed types ({@link Double}, {@link Integer}, {@link String}) are used for
 * optional telemetry so that missing values stay {@code null} and are never silently coerced
 * to {@code 0} or {@code 0.0}.
 *
 * <p>The {@code nic} and {@code nacP} fields always hold the <strong>direct</strong> values
 * present on this point's {@code aircraft} object (index 8 in the readsb trace format).
 * Carried-forward values are tracked separately and never written into {@code PositionPoint}.
 *
 * @param time        absolute Unix timestamp in seconds ({@code baseTimestamp + offset})
 * @param lat         latitude in decimal degrees, or {@code null} if missing
 * @param lon         longitude in decimal degrees, or {@code null} if missing
 * @param altitude    barometric altitude in feet, or {@code null} if missing or on ground
 * @param onGround    {@code true} when readsb reported {@code "ground"} at index 3
 * @param groundSpeed reported ground speed in knots, or {@code null} if missing
 * @param stale       {@code true} when {@code (flags & 1) != 0} (&gt;20 s gap before this point)
 * @param newLeg      {@code true} when {@code (flags & 2) != 0} (heuristic new flight leg)
 * @param nic         direct Navigation Integrity Category from index 8, or {@code null} if absent
 * @param nacP        direct Navigation Accuracy Category for Position from index 8, or {@code null}
 * @param source      position source string from index 9 (e.g. {@code "adsb_icao"}, {@code "mlat"}), or {@code null}
 */
public record PositionPoint(
        double time,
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
) {
    /** Returns {@code true} if both latitude and longitude are present. */
    public boolean hasCoordinates() {
        return lat != null && lon != null;
    }

    /** Returns {@code true} if the point is not marked {@code "ground"}. */
    public boolean isAirborne() {
        return !onGround;
    }

    /**
     * Returns {@code true} if index 9 indicates a direct ADS-B transponder or emitter
     * ({@code adsb_icao}, {@code adsb_icao_nt}, or {@code adsb_other}), strictly excluding
     * {@code mlat}, {@code tisb_*}, {@code adsr_*}, {@code adsc}, and {@code null}.
     */
    public boolean isDirectAdsb() {
        return "adsb_icao".equals(source)
                || "adsb_icao_nt".equals(source)
                || "adsb_other".equals(source);
    }

    /** Returns {@code true} if index 9 indicates multilateration ({@code mlat}). */
    public boolean isMlat() {
        return "mlat".equals(source);
    }
}
