package com.ghostfix.detect;

import com.ghostfix.cli.PositionJumpMain;
import com.ghostfix.model.AircraftTrack;
import com.ghostfix.model.PositionPoint;
import com.ghostfix.model.Region;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PositionJumpSweepTest {

    @TempDir
    Path tempDir;

    @Test
    void assignsCandidatesByOwnPositionComputesSensitivityAndSustainedNic0AndWritesCsv() throws IOException {
        // Aircraft 1 starts outside Baltic (lat 52.0), jumps INTO Baltic (lat 58.0 -> ~667 km in 5 s),
        // then exhibits sustained nic=0 (>=3 consecutive readings spanning >=60 s after nic>=7 in Baltic).
        AircraftTrack jumpIntoBaltic = new AircraftTrack("4ca200", 1000.0, List.of(
                new PositionPoint(1000.0, 52.0000, 20.0, 35000.0, false, 450.0, false, false, 8, 9, "adsb_icao"),
                new PositionPoint(1005.0, 58.0000, 20.0, 35000.0, false, null, true, false, 8, 9, "adsb_icao"),
                new PositionPoint(1010.0, 58.0104, 20.0, 35000.0, false, 450.0, false, false, 0, 0, "adsb_icao"),
                new PositionPoint(1045.0, 58.0832, 20.0, 35000.0, false, 450.0, false, false, 0, 0, "adsb_icao"),
                new PositionPoint(1080.0, 58.1560, 20.0, 35000.0, false, 450.0, false, false, 0, 0, "adsb_icao")
        ));

        // Aircraft 2 in Baltic has a ~3.5 km step in 5 s at 450 kt (possibleKm ~1.16 km, 1.5*possibleKm ~1.74 km):
        // Flagged at 0.5 km (allowed ~2.24) and 1.0 km (allowed ~2.74), NOT at 2.0 km (allowed ~3.74) or 5.0 km.
        AircraftTrack borderlineBaltic = new AircraftTrack("4ca201", 2000.0, List.of(
                new PositionPoint(2000.0, 58.0000, 21.0, 35000.0, false, 450.0, false, false, 8, 9, "adsb_icao"),
                new PositionPoint(2005.0, 58.0315, 21.0, 35000.0, false, 450.0, false, false, null, null, "adsb_icao")
        ));

        PositionJumpSweep sweep = new PositionJumpSweep(
                List.of(Region.BALTIC, Region.UK, Region.INDIA),
                PositionJumpSweep.DEFAULT_ALLOWANCES_KM,
                1.0,
                20,
                42L
        );
        sweep.accept(jumpIntoBaltic);
        sweep.accept(borderlineBaltic);

        Map<Double, Map<String, PositionJumpSweep.RegionAllowanceResult>> snap = sweep.snapshot();

        PositionJumpSweep.RegionAllowanceResult b05 = snap.get(0.5).get("baltic");
        PositionJumpSweep.RegionAllowanceResult b10 = snap.get(1.0).get("baltic");
        PositionJumpSweep.RegionAllowanceResult b20 = snap.get(2.0).get("baltic");
        PositionJumpSweep.RegionAllowanceResult b50 = snap.get(5.0).get("baltic");

        assertEquals(2, b10.airborneAdsbAircraft());
        assertEquals(1, b10.sustainedNic0AircraftInRegion());
        assertEquals(2, b05.candidateAircraft());
        assertEquals(2, b10.candidateAircraft());
        assertEquals(1, b20.candidateAircraft());
        assertEquals(1, b50.candidateAircraft());
        assertEquals(1000.0, b10.candidateAircraftPer1000AirborneAdsb(), 1e-6);
        assertEquals(1, b10.candidateAircraftWithSustainedNic0InRegion());

        // Verify CSV output preserves blank ground_speed / nic and leaves my_verdict blank
        Path csvPath = tempDir.resolve("sample.csv");
        PositionJumpMain.writeSampleCsv(csvPath, sweep.sampledCandidates());
        List<String> lines = Files.readAllLines(csvPath);
        assertEquals(3, lines.size());
        assertEquals(
                "region,icao,time,prev_lat,prev_lon,lat,lon,seconds,moved_km,allowed_km,ground_speed,nic,stale,my_verdict",
                lines.get(0)
        );
        String[] row1 = lines.get(1).split(",", -1);
        assertEquals(14, row1.length);
        assertEquals("baltic", row1[0]);
        assertEquals("4ca200", row1[1]);
        assertEquals("", row1[10], "Missing ground_speed must stay empty in CSV, never 0");
        assertEquals("8", row1[11]);
        assertEquals("true", row1[12]);
        assertEquals("", row1[13], "my_verdict column must be left blank");

        String[] row2 = lines.get(2).split(",", -1);
        assertEquals("4ca201", row2[1]);
        assertEquals("450.0", row2[10]);
        assertEquals("", row2[11], "Missing nic must stay empty in CSV, never 0");
        assertEquals("", row2[13], "my_verdict column must be left blank");
    }
}
