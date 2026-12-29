# GhostFix

GhostFix detects signs of GPS jamming and spoofing from public aircraft ADS-B data, and aims to measure how often each detector is wrong.

- **Java** handles streaming ingestion, detection, and (in later phases) the API.
- **Python** handles data exploration and quantitative evaluation.

## Results so far (one day, 2026-12-27)

From streaming `v2026.12.27-planes-readsb-prod-0` (`59,516` global traces; [results/stop_d_2026-12-27.json](results/stop_d_2026-12-27.json)):

| Rule (`1.0 km` position allowance, no gap limit) | Baltic candidate aircraft (of 870) | UK candidate aircraft (of 3,846) | India candidate aircraft (of 1,745) |
| --- | ---: | ---: | ---: |
| Default (`current` ground speed; `null → 600 kt`) | 146 | 22 | 212 |
| Higher of `previous` and `current` speed (`null → 600 kt`) | 79 | 3 | 117 |

- **`14.6316°N, 97.9064°E` cluster:** Independently counting direct airborne ADS-B points within `1 km` of `14.6316°N, 97.9064°E` at `≥ 20,000 ft` and `< 60 kt` finds **90 aircraft** and **17,092 points** (`70.2%` carrying last-seen direct `NIC` of `7` or `8`). The default `1 km` detector flags **80** of these 90 aircraft inside the India box. This pattern is **consistent with spoofing, not proof**.
- **Trade-off:** Switching to the higher-of-both-speeds rule (missing speed treated as `600 kt`) cuts UK candidate aircraft from **22 to 3**, but also drops how many of those **90** cluster aircraft are flagged inside the India box from **80 to 48**.

## How this was built

GhostFix was built with AI-assisted development.

## Prior Work and Attribution

GhostFix does **not** claim novelty. Detecting GNSS interference from crowdsourced ADS-B navigation integrity/accuracy metrics (`NIC`, `NACp`) and trajectory anomalies builds directly on established public work, including:

- **GPSJam** (John Wiseman, [gpsjam.org](https://gpsjam.org)) — daily global maps of GPS interference computed from ADS-B `NACp` values.
- **Stanford GPS Laboratory** ([gps.stanford.edu](https://gps.stanford.edu)) — extensive academic research on detecting and characterizing aviation GNSS jamming and spoofing from ADS-B data (including work by Todd Walter, Sherman Lo, Zixi Liu, and collaborators).

## Licences & Data Attribution

- **Code:** Licensed under the **MIT License** — see [LICENSE](LICENSE).
- **Data:** Historical ADS-B trace archives come from **[adsb.lol](https://adsb.lol)** (`adsblol/globe_history_2026`), released under the **Open Database License (ODbL 1.0)** (`http://opendatacommons.org/licenses/odbl/1.0/`). Trace files are produced by **[wiedehopf/readsb](https://github.com/wiedehopf/readsb)**.

Raw downloaded archives live in `data/raw/` and are never committed to Git. See [docs/DATA_PROVENANCE.md](docs/DATA_PROVENANCE.md) for the exact release URL, date, sizes, and SHA-256 checksums, and [docs/LIMITS.md](docs/LIMITS.md) for known upstream filtering limits in `readsb`.

## Regional Roles

- **Baltic (`53–61°N, 14–31°E`)**: primary development region.
- **UK (`49–61°N, -9–3°E`)**: low-interference control region. **UK candidates are not proven false positives**—the UK has low baseline degradation, not zero interference or zero real anomalies.
- **India (`6–37°N, 68–98°E`)**: case study region (kept in all audits and evaluations).

## Important Caveats on `PositionJumpDetector`

- **Initial guesses, not calibrated thresholds:** The current margins in `PositionJumpDetector` (`1.5×` speed margin, `1.0 km` fixed position allowance, `600 kt` fallback speed when ground speed is missing) are initial guesses chosen to test the pipeline and explore sensitivity—not tuned or validated parameters.
- **Known long-gap landing-speed flaw:** After a long coverage gap, the initial detector uses **only `current.groundSpeed()`** for the entire elapsed gap. When an aircraft cruises out of coverage for hours and reappears on approach at a low landing speed, normal cruise distance can exceed `allowedKm` and trigger a candidate. See [docs/LIMITS.md](docs/LIMITS.md) for details and ablation results (`results/stop_d_2026-12-27.json`).
- **Candidates, not confirmed spoofing:** Every flagged point is a **candidate** for inspection and evaluation, never proof of GPS spoofing. Receiver glitches, CPR decoding artifacts, transponder errors, or trajectory edge cases can also trigger position-jump candidates. Even when multiple independent aircraft cluster at one fixed high-altitude coordinate (a known spoofing-detection method studied by the **Stanford GPS Laboratory**), that pattern is consistent with spoofing rather than standalone proof.
- **UK candidates are not proven false positives:** Comparing candidate rates across Baltic, UK, and India provides context, but manual inspection and independent corroboration are required before labelling any individual candidate as true interference or a false alarm.

## Project Status (Phase 1)

- **Step 0:** Dataset provenance ([docs/DATA_PROVENANCE.md](docs/DATA_PROVENANCE.md)), `readsb` & data limits ([docs/LIMITS.md](docs/LIMITS.md)), and Python STOP A audit (`scripts/analyze_regions.py` → `results/stop_a_2026-12-27.json`).
- **Step 1:** Java 21 streaming ingestion (Maven Wrapper, JUnit 5, Jackson streaming `JsonParser`, Commons Compress `TarArchiveInputStream`) with exact cross-check against Python (`results/java_crosscheck_2026-12-27.json`). See [docs/LEARN.md](docs/LEARN.md) for a plain-English Java guide for Python developers.
- **Step 2:** `PositionJumpDetector` implemented with full unit tests (`./mvnw test`), single-pass streaming sensitivity sweep (`PositionJumpMain`), and fixed-seed CSV candidate samples for manual review.

## Quick Commands

```bash
export JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-23.jdk/Contents/Home

# Run all unit tests (ingestion + PositionJumpDetector + sweep)
./mvnw test

# Build runtime classpath once for CLI commands
./mvnw -q test-compile dependency:build-classpath -Dmdep.outputFile=target/classpath.txt -DincludeScope=runtime

# Run Java streaming cross-check over the split tar archive
/usr/bin/time -l "$JAVA_HOME/bin/java" -cp "target/classes:$(cat target/classpath.txt)" \
  com.ghostfix.cli.RegionCrossCheckMain \
  -o results/java_crosscheck_2026-12-27.json \
  data/raw/v2026.12.27-planes-readsb-prod-0.tar.aa \
  data/raw/v2026.12.27-planes-readsb-prod-0.tar.ab

# Verify exact equality between Python and Java counts
python3 scripts/crosscheck_java_python.py \
  results/stop_a_2026-12-27.json \
  results/java_crosscheck_2026-12-27.json

# Stream the full archive once through PositionJumpDetector (0.5, 1, 2, 5 km sensitivity + 20-candidate CSV sample per region)
/usr/bin/time -l "$JAVA_HOME/bin/java" -cp "target/classes:$(cat target/classpath.txt)" \
  com.ghostfix.cli.PositionJumpMain \
  --json-out results/position_jump_2026-12-27.json \
  --csv-out results/position_jump_candidates_sample_2026-12-27.csv \
  --seed 42 \
  --sample-size 20 \
  data/raw/v2026.12.27-planes-readsb-prod-0.tar.aa \
  data/raw/v2026.12.27-planes-readsb-prod-0.tar.ab

# Stream the full archive once for STOP D (max-gap & speed ablations + 14.6316N 97.9064E cluster audit)
/usr/bin/time -l "$JAVA_HOME/bin/java" -cp "target/classes:$(cat target/classpath.txt)" \
  com.ghostfix.cli.StopDMain \
  -o results/stop_d_2026-12-27.json \
  data/raw/v2026.12.27-planes-readsb-prod-0.tar.aa \
  data/raw/v2026.12.27-planes-readsb-prod-0.tar.ab
```
