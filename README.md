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

## Project Status

- **Phase 1, Step 0 (in progress):** Dataset provenance, `readsb` limit documentation, and regional data coverage / quality audit (`scripts/analyze_regions.py` → `results/`).
