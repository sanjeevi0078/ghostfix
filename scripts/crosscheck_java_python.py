#!/usr/bin/env python3
"""
Compare Python STOP A counts (results/stop_a_2026-12-27.json) against Java streaming
ingestion counts (results/java_crosscheck_2026-12-27.json). Exits non-zero on any mismatch.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path


FIELDS = [
    ("aircraft_any_point", lambda py: py["aircraft"]["any_point_in_region"]),
    ("total_points", lambda py: py["points_summary"]["total_points_in_region"]),
    ("aircraft_airborne_adsb", lambda py: py["aircraft"]["airborne_adsb"]),
    ("airborne_adsb_points", lambda py: py["points_summary"]["airborne_adsb_total"]),
    ("direct_nic_points", lambda py: py["nic_and_nac_p_on_airborne_adsb"]["direct"]["nic"]),
    ("nic_within_60s_points", lambda py: py["nic_and_nac_p_on_airborne_adsb"]["last_known_within_60s"]["nic"]),
    ("degraded_gps_quality_aircraft", lambda py: py["smoke_check_degraded_gps_quality"]["degraded_gps_quality_aircraft"]),
    (
        "sustained_degraded_gps_quality_aircraft",
        lambda py: py["smoke_check_degraded_gps_quality"]["sustained_degraded_gps_quality_aircraft"],
    ),
    ("aircraft_both_airborne_adsb_and_mlat", lambda py: py["aircraft"]["both_airborne_adsb_and_mlat"]),
    (
        "aircraft_both_airborne_adsb_and_mlat_with_degraded_nic",
        lambda py: py["aircraft"]["both_airborne_adsb_and_mlat_with_degraded_nic"],
    ),
]


def main() -> int:
    parser = argparse.ArgumentParser(description="Cross-check Java and Python region counts.")
    parser.add_argument("python_json", type=Path)
    parser.add_argument("java_json", type=Path)
    args = parser.parse_args()

    py_data = json.loads(args.python_json.read_text(encoding="utf-8"))
    java_data = json.loads(args.java_json.read_text(encoding="utf-8"))

    mismatches = 0
    print(f"{'Region':<8} {'Metric':<54} {'Python':>12} {'Java':>12} {'Match':>7}")
    print("-" * 97)
    for region in ("india", "baltic", "uk"):
        py_reg = py_data["regions"][region]
        java_reg = java_data["regions"][region]
        for java_key, py_getter in FIELDS:
            py_val = py_getter(py_reg)
            java_val = java_reg[java_key]
            ok = py_val == java_val
            if not ok:
                mismatches += 1
            print(f"{region:<8} {java_key:<54} {py_val:>12,} {java_val:>12,} {'OK' if ok else 'DIFF!':>7}")

    print("-" * 97)
    if mismatches == 0:
        print("ALL 30 REGION METRICS MATCH EXACTLY.")
        return 0
    print(f"ERROR: {mismatches} mismatch(es) found!", file=sys.stderr)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
