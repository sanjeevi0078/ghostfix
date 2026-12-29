<img src="https://raw.githubusercontent.com/sanjeevi0078/ghostfix/main/docs/assets/hero.svg" width="100%" alt="90 planes. One spot. 25 knots. Lines run from the last position of 77 flights, scattered across the Bay of Bengal, Myanmar and Thailand, to a single point at 14.63 N, 97.91 E.">

# GhostFix

**Looks for GPS jamming and spoofing in public flight data, and shows where its own detector goes wrong.**

[![Tests](https://github.com/sanjeevi0078/ghostfix/actions/workflows/tests.yml/badge.svg)](https://github.com/sanjeevi0078/ghostfix/actions/workflows/tests.yml)
[![Java 21](https://img.shields.io/badge/java-21-7a2e20)](pom.xml)
[![Code: MIT](https://img.shields.io/badge/code-MIT-7a2e20)](LICENSE)
[![Data: ODbL 1.0](https://img.shields.io/badge/data-ODbL%201.0-7a2e20)](docs/DATA_PROVENANCE.md)

## 90 planes in one place

Aircraft broadcast their GPS position by radio, and volunteers around the world record it. On 27 December 2026, **90 different aircraft** flying at 20,000 feet or higher all reported being within 1 km of the same point near Myanmar (14.6316° N, 97.9064° E). Their reported speed there was about 25 knots. A jet can't fly that slowly.

In **70%** of those 17,092 reports, the aircraft's last GPS integrity value still looked healthy (NIC 7 or 8). A check that only watches GPS quality would miss most of them.

This is **consistent with GPS spoofing, not proof of it**. Grouping aircraft that report one location is a known method, not something this project invented.

## Fixing the false alarms costs real catches

The detector asks one question: could the aircraft have flown that far in that time? The first version uses only the current speed. After hours without radio coverage, a plane coming in to land looks as if it had crossed Asia at landing speed, and gets flagged.

Using the higher of the two speeds removes most of those alarms. It also loses many of the 90:

| Aircraft flagged on 27 December 2026 | Current speed only (default) | Higher of both speeds |
|---|---:|---:|
| UK, low-interference comparison (of 3,846) | 22 | **3** |
| Baltic (of 870) | 146 | 79 |
| India box, which includes Myanmar (of 1,745) | 212 | 117 |
| The 90 aircraft at the one spot | **80** | 48 |

One rule can't do both jobs. A second detector, for aircraft that are high up but impossibly slow, comes next.

## How it works

```mermaid
flowchart LR
    A["One day of flights<br/>3.48 GB, 59,516 traces"] --> B["Java 21<br/>streams it, no unpacking"]
    B --> C["Position-jump<br/>detector"]
    C --> D["Candidates<br/>for review"]
    A --> E["Python<br/>counts it separately"]
    B --> F{"Same<br/>numbers?"}
    E --> F
```

- **Nothing is unpacked.** Java reads the split archive as one stream: 284 seconds and 311 MiB of memory at peak on the author's laptop.
- **Counted twice.** Java and Python agree on all 30 regional counts ([results](results/java_crosscheck_2026-12-27.json)).
- **Tested.** 22 JUnit tests cover missing speeds, duplicate timestamps, long gaps, ground points and positions that don't come from GPS.

## Run it

You need Java 21 or newer. Maven downloads itself.

```bash
git clone https://github.com/sanjeevi0078/ghostfix && cd ghostfix
./mvnw test
```

<details>
<summary><b>Reproduce the results on the full day of data (3.48 GB)</b></summary>
<br>

```bash
# 1. Download the two archive parts from adsb.lol
mkdir -p data/raw
BASE=https://github.com/adsblol/globe_history_2026/releases/download/v2026.12.27-planes-readsb-prod-0
curl -fL -o data/raw/v2026.12.27-planes-readsb-prod-0.tar.aa $BASE/v2026.12.27-planes-readsb-prod-0.tar.aa
curl -fL -o data/raw/v2026.12.27-planes-readsb-prod-0.tar.ab $BASE/v2026.12.27-planes-readsb-prod-0.tar.ab

# 2. Build the classpath once
./mvnw -q test-compile dependency:build-classpath -Dmdep.outputFile=target/classpath.txt -DincludeScope=runtime
CP="target/classes:$(cat target/classpath.txt)"
PARTS="data/raw/v2026.12.27-planes-readsb-prod-0.tar.aa data/raw/v2026.12.27-planes-readsb-prod-0.tar.ab"

# 3. The two tables above: gap and speed rules, and the 90 aircraft
java -cp "$CP" com.ghostfix.cli.StopDMain -o results/stop_d_2026-12-27.json $PARTS

# 4. Position allowances of 0.5, 1, 2 and 5 km, plus 20 random candidates per region to review by hand
java -cp "$CP" com.ghostfix.cli.PositionJumpMain \
  --json-out results/position_jump_2026-12-27.json \
  --csv-out results/position_jump_candidates_sample_2026-12-27.csv \
  --seed 42 --sample-size 20 $PARTS

# 5. Count the regions in Java and in Python, then compare
java -cp "$CP" com.ghostfix.cli.RegionCrossCheckMain -o results/java_crosscheck_2026-12-27.json $PARTS
python3 scripts/analyze_regions.py $PARTS --verify-sha256 -o results/stop_a_2026-12-27.json
python3 scripts/crosscheck_java_python.py results/stop_a_2026-12-27.json results/java_crosscheck_2026-12-27.json
```

Checksums are in [DATA_PROVENANCE.md](docs/DATA_PROVENANCE.md).

</details>

## What it can't do

- **It doesn't confirm spoofing.** Every flag is a candidate. Receiver glitches and transponder faults can look the same.
- **There is no measured error rate yet.** The 60 sampled candidates still need to be reviewed by hand. UK flags are not proven false alarms either.
- **The limits are first guesses.** The 1.5× speed margin, the 1 km allowance and the 600-knot stand-in for a missing speed have not been tuned.
- **It has seen one day of data.** Coverage depends on where volunteers have receivers, so regions can't be compared directly.

More in [LIMITS.md](docs/LIMITS.md). If you know Python and are new to Java, [LEARN.md](docs/LEARN.md) walks through the code.

## Credits

- **Data:** [adsb.lol](https://adsb.lol), under the [Open Database License 1.0](http://opendatacommons.org/licenses/odbl/1.0/). Trace files are produced by [readsb](https://github.com/wiedehopf/readsb). No raw data is stored here.
- **Earlier work:** [GPSJam](https://gpsjam.org) by John Wiseman maps interference every day. The [Stanford GPS Laboratory](https://gps.stanford.edu) (Todd Walter, Sherman Lo, Zixi Liu and others) has published widely on finding spoofing in this kind of data.

Built with AI-assisted development. Code under the MIT licence.
