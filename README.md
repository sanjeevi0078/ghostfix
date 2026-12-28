# GhostFix

GhostFix detects signs of GPS jamming and spoofing from public aircraft ADS-B data, and measures honestly how often each detector is wrong.

- **Java** handles streaming ingestion, detection, and the API (Phase 1 Step 1+).
- **Python** handles data exploration and quantitative evaluation.

## Prior Work and Attribution

GhostFix does **not** claim novelty. Detecting GNSS interference from crowdsourced ADS-B navigation integrity/accuracy metrics (`NIC`, `NACp`) and trajectory anomalies builds directly on established public work, including:

- **GPSJam** (John Wiseman, [gpsjam.org](https://gpsjam.org)) — daily global maps of GPS interference computed from ADS-B `NACp` values.
- **Stanford GPS Laboratory** ([gps.stanford.edu](https://gps.stanford.edu)) — extensive academic research on detecting and characterizing aviation GNSS jamming and spoofing from ADS-B data (including work by Todd Walter, Sherman Lo, Zixi Liu, and collaborators).

## Data Source and Licence

Historical ADS-B trace archives come from **[adsb.lol](https://adsb.lol)** (`adsblol/globe_history_2026`), released under the **Open Database License (ODbL 1.0)** (`http://opendatacommons.org/licenses/odbl/1.0/`). Trace files are produced by **[wiedehopf/readsb](https://github.com/wiedehopf/readsb)**.

Raw downloaded archives live in `data/raw/` and are never committed to Git. See [docs/DATA_PROVENANCE.md](docs/DATA_PROVENANCE.md) for the exact release URL, date, sizes, and SHA-256 checksums, and [docs/LIMITS.md](docs/LIMITS.md) for known upstream filtering limits in `readsb`.

## Regional Roles

- **Baltic (`53–61°N, 14–31°E`)**: primary development region.
- **UK (`49–61°N, -9–3°E`)**: low-interference control region for measuring false-positive rates.
- **India (`6–37°N, 68–98°E`)**: case study region (kept in all audits and evaluations).

## Project Status (Phase 1)

- **Step 0:** Dataset provenance ([docs/DATA_PROVENANCE.md](docs/DATA_PROVENANCE.md)), `readsb` & data limits ([docs/LIMITS.md](docs/LIMITS.md)), and Python STOP A audit (`scripts/analyze_regions.py` → `results/stop_a_2026-12-27.json`).
- **Step 1:** Java 21 streaming ingestion (Maven Wrapper, JUnit 5, Jackson streaming `JsonParser`, Commons Compress `TarArchiveInputStream`) with exact cross-check against Python (`results/java_crosscheck_2026-12-27.json`). See [docs/LEARN.md](docs/LEARN.md) for a plain-English Java guide for Python developers.
- **Step 2:** `PositionJumpDetector` stub (`TODO: Sanjeevi`) and `@Tag("todo")` JUnit tests ready for implementation.

## Quick Commands

```bash
export JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-23.jdk/Contents/Home

# Run default ingestion unit tests (excludes @Tag("todo"))
./mvnw test

# Run PositionJumpDetector TODO tests (expected to fail until implemented)
./mvnw test -Ptodo-tests

# Run Java streaming cross-check over the split tar archive
./mvnw -q test-compile dependency:build-classpath -Dmdep.outputFile=target/classpath.txt -DincludeScope=runtime
/usr/bin/time -l "$JAVA_HOME/bin/java" -cp "target/classes:$(cat target/classpath.txt)" \
  com.ghostfix.cli.RegionCrossCheckMain \
  -o results/java_crosscheck_2026-12-27.json \
  data/raw/v2026.12.27-planes-readsb-prod-0.tar.aa \
  data/raw/v2026.12.27-planes-readsb-prod-0.tar.ab

# Verify exact equality between Python and Java counts
python3 scripts/crosscheck_java_python.py \
  results/stop_a_2026-12-27.json \
  results/java_crosscheck_2026-12-27.json
```
