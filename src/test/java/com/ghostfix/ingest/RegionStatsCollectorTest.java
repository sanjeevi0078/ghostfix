package com.ghostfix.ingest;

import com.ghostfix.model.AircraftTrack;
import com.ghostfix.model.PositionPoint;
import com.ghostfix.model.Region;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RegionStatsCollectorTest {

    @Test
    void separatesDirectAndCarriedForwardNicAndCountsSustainedDegradedAircraft() {
        // Aircraft 1 in Baltic: nic=8, carried-forward point (+20s), expired point (+80s),
        // MLAT point with nic=1 (must never count), then 3 consecutive nic=0 spanning 70s -> sustained!
        AircraftTrack sustainedTrack = new AircraftTrack("4ca001", 1000.0, List.of(
                new PositionPoint(1000.0, 58.0, 20.0, 32000.0, false, 450.0, true, false, 8, 9, "adsb_icao"),
                new PositionPoint(1020.0, 58.1, 20.0, 32000.0, false, 450.0, false, false, null, null, "adsb_icao"),
                new PositionPoint(1080.0, 58.2, 20.0, 32000.0, false, 450.0, false, false, null, null, "adsb_icao"),
                new PositionPoint(1090.0, 58.25, 20.0, 32000.0, false, 450.0, false, false, 1, 1, "mlat"),
                new PositionPoint(1100.0, 58.3, 20.0, 32000.0, false, 450.0, false, false, 0, 0, "adsb_icao"),
                new PositionPoint(1135.0, 58.4, 20.0, 32000.0, false, 450.0, false, false, 0, 0, "adsb_icao"),
                new PositionPoint(1170.0, 58.5, 20.0, 32000.0, false, 450.0, false, false, 0, 0, "adsb_icao"),
                // Ground point inside region (must not count as airborne)
                new PositionPoint(1200.0, 58.5, 20.0, null, true, 10.0, false, false, 8, 9, "adsb_icao"),
                // Point outside Baltic (must not count in Baltic)
                new PositionPoint(1250.0, 45.0, 10.0, 32000.0, false, 450.0, false, false, 8, 9, "adsb_icao")
        ));

        // Aircraft 2 in Baltic: single nic=0 after nic=8 -> degraded, but NOT sustained
        AircraftTrack briefDropTrack = new AircraftTrack("4ca002", 2000.0, List.of(
                new PositionPoint(2000.0, 58.0, 21.0, 30000.0, false, 430.0, false, false, 8, 9, "adsb_icao"),
                new PositionPoint(2030.0, 58.1, 21.0, 30000.0, false, 430.0, false, false, 0, 0, "adsb_icao"),
                new PositionPoint(2060.0, 58.2, 21.0, 30000.0, false, 430.0, false, false, 8, 9, "adsb_icao")
        ));

        RegionStatsCollector collector = new RegionStatsCollector(Region.DEFAULT_REGIONS);
        collector.accept(sustainedTrack);
        collector.accept(briefDropTrack);

        RegionStatsCollector.RegionCounts baltic = collector.snapshot().get("baltic");
        assertEquals(2, baltic.aircraftAnyPoint());
        assertEquals(2, baltic.aircraftAirborneAdsb());
        assertEquals(1, baltic.aircraftAirborneMlat());
        assertEquals(1, baltic.aircraftBothAirborneAdsbAndMlat());
        assertEquals(1, baltic.aircraftBothAirborneAdsbAndMlatWithDegradedNic());
        assertEquals(11, baltic.totalPoints());
        assertEquals(1, baltic.groundPoints());
        assertEquals(1, baltic.stalePoints());
        assertEquals(9, baltic.airborneAdsbPoints());
        assertEquals(7, baltic.directNicPoints());
        assertEquals(8, baltic.nicWithin60sPoints());
        assertEquals(2, baltic.degradedGpsQualityAircraft());
        assertEquals(1, baltic.sustainedDegradedGpsQualityAircraft());
    }
}
