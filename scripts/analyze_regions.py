#!/usr/bin/env python3
"""
GhostFix — Phase 1, Step 0 (STOP A) regional coverage & quality audit.

Streams split tar archives from adsb.lol globe_history without extracting to disk,
handles gzip-compressed trace members even when filenames end in .json, and computes
regional ADS-B / MLAT / NIC / NACp statistics for India, the Baltic, and the UK.

Trace JSON field positions follow wiedehopf/readsb README-json.md:
  [0] seconds_after_timestamp
  [1] lat
  [2] lon
  [3] altitude (feet as number, "ground", or null)
  [4] ground_speed (knots or null)
  [5] track (degrees or null)
  [6] flags bitfield (&1 stale: >20s since prior position, &2 new leg, &4 geom vrate, &8 geom alt)
  [7] vertical_rate (fpm or null)
  [8] aircraft object (dict or null; carries nic and nac_p when present)
  [9] position source string (e.g. "adsb_icao", "mlat", "tisb_icao", ...) or null
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
import os
import shutil
import sys
import tarfile
import time
from collections import Counter
from concurrent.futures import ProcessPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
from typing import Any


REGIONS: dict[str, tuple[float, float, float, float]] = {
    # name: (lat_min, lat_max, lon_min, lon_max)
    "india": (6.0, 37.0, 68.0, 98.0),
    "baltic": (53.0, 61.0, 14.0, 31.0),
    "uk": (49.0, 61.0, -9.0, 3.0),
}

# Direct ADS-B position sources (index 9) per readsb README-json.md.
# Kept strictly separate from mlat, tisb_*, adsr_*, adsc, other, mode_s, and null.
DIRECT_ADSB_SOURCES: frozenset[str] = frozenset({
    "adsb_icao",
    "adsb_icao_nt",
    "adsb_other",
})

CARRY_FORWARD_MAX_SECONDS: float = 60.0
COOCCURRENCE_WINDOW_SECONDS: float = 600.0  # 10 minutes
SUSTAINED_NIC0_MIN_READINGS: int = 3
SUSTAINED_NIC0_MIN_SPAN_SECONDS: float = 60.0
GZIP_MAGIC: bytes = b"\x1f\x8b"


class MultiFileStream(io.RawIOBase):
    """Sequentially streams multiple files as a single continuous byte stream."""

    def __init__(self, paths: list[Path]) -> None:
        if not paths:
            raise ValueError("At least one archive path is required")
        self._paths = list(paths)
        self._index = 0
        self._current = open(self._paths[0], "rb")

    def readable(self) -> bool:
        return True

    def readinto(self, b: bytearray | memoryview) -> int:
        if self._current is None:
            return 0
        mv = memoryview(b)
        total = 0
        while total < len(mv):
            n = self._current.readinto(mv[total:])
            if n:
                total += n
                continue
            self._current.close()
            self._index += 1
            if self._index >= len(self._paths):
                self._current = None
                break
            self._current = open(self._paths[self._index], "rb")
        return total

    def close(self) -> None:
        if self._current is not None:
            self._current.close()
            self._current = None
        super().close()


def median_from_centisecond_counter(counter: Counter[int]) -> float | None:
    """Compute exact median (in seconds) from a Counter of integer centiseconds."""
    total = sum(counter.values())
    if total == 0:
        return None
    items = sorted(counter.items())
    if total % 2 == 1:
        target = total // 2
        acc = 0
        for val_cs, count in items:
            acc += count
            if acc > target:
                return round(val_cs / 100.0, 2)
    else:
        target_lo = total // 2 - 1
        target_hi = total // 2
        val_lo = None
        val_hi = None
        acc = 0
        for val_cs, count in items:
            acc += count
            if val_lo is None and acc > target_lo:
                val_lo = val_cs
            if acc > target_hi:
                val_hi = val_cs
                break
        assert val_lo is not None and val_hi is not None
        return round((val_lo + val_hi) / 200.0, 3)
    return None


def quantile_from_centisecond_counter(counter: Counter[int], q: float) -> float | None:
    """Compute quantile q in [0, 1] (in seconds) from a Counter of integer centiseconds."""
    total = sum(counter.values())
    if total == 0:
        return None
    target = int(q * (total - 1))
    acc = 0
    for val_cs, count in sorted(counter.items()):
        acc += count
        if acc > target:
            return round(val_cs / 100.0, 2)
    return None


def source_group(src: str | None) -> str:
    """Group raw index-9 position source into reporting buckets."""
    if src is None:
        return "null"
    if src == "adsb_icao":
        return "adsb_icao"
    if src in DIRECT_ADSB_SOURCES:
        return "other_direct_adsb"
    if src == "mlat":
        return "mlat"
    if src.startswith("tisb"):
        return "tisb"
    if src.startswith("adsr"):
        return "adsr"
    if src == "adsc":
        return "adsc"
    return f"other:{src}"


def is_valid_int(val: Any) -> bool:
    return isinstance(val, int) and not isinstance(val, bool)


def make_region_accumulator() -> dict[str, Any]:
    return {
        # Aircraft counts
        "aircraft_any_point": 0,
        "aircraft_airborne_adsb": 0,
        "aircraft_airborne_adsb_icao": 0,
        "aircraft_airborne_mlat": 0,
        "aircraft_both_airborne_adsb_and_mlat": 0,
        "aircraft_both_airborne_adsb_and_mlat_with_degraded_nic": 0,
        "aircraft_adsb_and_mlat_10m_sliding": 0,
        "aircraft_adsb_and_mlat_10m_fixed_bin": 0,
        "aircraft_with_direct_nic_airborne": 0,
        "aircraft_with_nic_ge_7_airborne": 0,
        "aircraft_with_nic_eq_0_airborne": 0,
        "degraded_gps_quality_aircraft": 0,
        "degraded_gps_quality_aircraft_non_stale_only": 0,
        "degraded_gps_quality_aircraft_prior_anywhere": 0,
        "sustained_degraded_gps_quality_aircraft": 0,
        # Point totals and ground/stale separation
        "total_points": 0,
        "ground_points": 0,
        "stale_points": 0,
        "ground_and_stale_points": 0,
        "null_altitude_points": 0,
        "airborne_all_sources_points": 0,
        "airborne_non_stale_all_sources_points": 0,
        # Source breakdowns (index 9)
        "points_by_source_all": Counter(),
        "points_by_source_group_all": Counter(),
        "points_by_source_airborne": Counter(),
        "points_by_source_group_airborne": Counter(),
        "points_by_source_airborne_non_stale": Counter(),
        "points_by_source_group_airborne_non_stale": Counter(),
        # Airborne direct ADS-B points (all airborne = alt != "ground"; stale split out separately)
        "airborne_adsb_points": 0,
        "airborne_adsb_non_stale_points": 0,
        "airborne_adsb_stale_points": 0,
        "airborne_adsb_icao_points": 0,
        "airborne_other_direct_adsb_points": 0,
        "ground_adsb_points": 0,
        "airborne_adsb_null_altitude_points": 0,
        # NIC & NACp on airborne direct ADS-B points (direct vs <=60s carry-forward, never merged)
        "nic_nacp_direct_nic": 0,
        "nic_nacp_direct_nac_p": 0,
        "nic_nacp_direct_both": 0,
        "nic_nacp_within_60s_nic": 0,
        "nic_nacp_within_60s_nac_p": 0,
        "nic_nacp_within_60s_both": 0,
        "nic_nacp_carried_only_60s_nic": 0,
        "nic_nacp_carried_only_60s_nac_p": 0,
        "nic_nacp_carried_only_60s_both": 0,
        # Same NIC & NACp subset restricted to non-stale airborne ADS-B points
        "nic_nacp_non_stale_direct_nic": 0,
        "nic_nacp_non_stale_direct_nac_p": 0,
        "nic_nacp_non_stale_direct_both": 0,
        "nic_nacp_non_stale_within_60s_nic": 0,
        "nic_nacp_non_stale_within_60s_nac_p": 0,
        "nic_nacp_non_stale_within_60s_both": 0,
        # Cadence histograms (centiseconds) on airborne direct ADS-B points
        "dt_points_cs": Counter(),
        "dt_nic_updates_cs": Counter(),
        "dt_nac_p_updates_cs": Counter(),
        "dt_both_updates_cs": Counter(),
        # Points per UTC hour (0..23)
        "airborne_adsb_points_by_utc_hour": [0] * 24,
        "all_points_by_utc_hour": [0] * 24,
    }


def make_worker_trace_stats() -> dict[str, int]:
    return {
        "trace_files_parsed": 0,
        "trace_files_gzip_compressed": 0,
        "trace_files_plain_json": 0,
        "trace_files_corrupt_or_unreadable": 0,
        "traces_empty_or_missing_fields": 0,
        "traces_touching_target_regions": 0,
        "traces_out_of_order": 0,
        "malformed_trace_entries": 0,
        "non_adsb_points_with_nic_or_nacp": 0,
    }


def merge_region_accumulators(dst: dict[str, Any], src: dict[str, Any]) -> None:
    for key, val in src.items():
        if isinstance(val, Counter):
            dst[key].update(val)
        elif isinstance(val, list):
            for i, x in enumerate(val):
                dst[key][i] += x
        else:
            dst[key] += val


def point_in_any_region(lat: float, lon: float) -> bool:
    if 6.0 <= lat <= 37.0 and 68.0 <= lon <= 98.0:
        return True
    if 49.0 <= lat <= 61.0 and -9.0 <= lon <= 3.0:
        return True
    if 53.0 <= lat <= 61.0 and 14.0 <= lon <= 31.0:
        return True
    return False


def process_trace(
    data: dict[str, Any],
    region_stats: dict[str, dict[str, Any]],
    trace_stats: dict[str, int],
) -> None:
    base_ts = data.get("timestamp")
    trace = data.get("trace")
    if not isinstance(base_ts, (int, float)) or not isinstance(trace, list) or not trace:
        trace_stats["traces_empty_or_missing_fields"] += 1
        return

    # Fast check: does any point fall in India, Baltic, or UK?
    touches_any = False
    for entry in trace:
        if not isinstance(entry, list) or len(entry) < 3:
            continue
        lat = entry[1]
        lon = entry[2]
        if isinstance(lat, (int, float)) and isinstance(lon, (int, float)):
            if point_in_any_region(lat, lon):
                touches_any = True
                break
    if not touches_any:
        return

    trace_stats["traces_touching_target_regions"] += 1

    # Extract points and check chronological order
    points: list[tuple[float, float | None, float | None, Any, int | None, Any, str | None]] = []
    prev_t: float | None = None
    out_of_order = False
    for entry in trace:
        if not isinstance(entry, list) or len(entry) < 3:
            trace_stats["malformed_trace_entries"] += 1
            continue
        dt_offset = entry[0]
        if not isinstance(dt_offset, (int, float)):
            trace_stats["malformed_trace_entries"] += 1
            continue
        t = float(base_ts) + float(dt_offset)
        if prev_t is not None and t < prev_t:
            out_of_order = True
        prev_t = t

        lat = entry[1] if isinstance(entry[1], (int, float)) else None
        lon = entry[2] if isinstance(entry[2], (int, float)) else None
        alt = entry[3] if len(entry) > 3 else None
        flags = entry[6] if len(entry) > 6 and is_valid_int(entry[6]) else None
        ac_obj = entry[8] if len(entry) > 8 and isinstance(entry[8], dict) else None
        pos_src = entry[9] if len(entry) > 9 and isinstance(entry[9], str) else None
        points.append((t, lat, lon, alt, flags, ac_obj, pos_src))

    if out_of_order:
        trace_stats["traces_out_of_order"] += 1
        points.sort(key=lambda x: x[0])

    # Per-aircraft carry-forward state (updated ONLY from direct ADS-B sources)
    last_nic_t: float | None = None
    last_nac_p_t: float | None = None
    seen_airborne_nic_ge7_anywhere_t: float | None = None

    # Per-region per-aircraft tracking state
    per_region: dict[str, dict[str, Any]] = {}
    for rname in REGIONS:
        per_region[rname] = {
            "any_point": False,
            "airborne_adsb": False,
            "airborne_adsb_icao": False,
            "airborne_mlat": False,
            "prev_in_region": False,
            "prev_airborne_adsb_t": None,
            "prev_nic_t": None,
            "prev_nac_p_t": None,
            "prev_both_t": None,
            "last_adsb_t": None,
            "last_mlat_t": None,
            "cooccur_sliding": False,
            "adsb_bins": set(),
            "mlat_bins": set(),
            "has_direct_nic": False,
            "seen_nic_ge7_t": None,
            "seen_nic_ge7_non_stale_t": None,
            "seen_nic_eq0": False,
            "degraded_in_region": False,
            "degraded_non_stale_only": False,
            "degraded_prior_anywhere": False,
            # Sustained degraded GPS quality: >=3 consecutive direct nic == 0
            # spanning >=60s after a nic >= 7 in region
            "nic0_run_count": 0,
            "nic0_run_start_t": None,
            "sustained_degraded": False,
        }

    for t, lat, lon, alt, flags, ac_obj, pos_src in points:
        is_ground = alt == "ground"
        is_stale = flags is not None and (flags & 1) != 0
        is_new_leg = flags is not None and (flags & 2) != 0
        is_direct_adsb = pos_src in DIRECT_ADSB_SOURCES

        direct_nic: int | None = None
        direct_nac_p: int | None = None
        if ac_obj is not None:
            raw_nic = ac_obj.get("nic")
            raw_nac_p = ac_obj.get("nac_p")
            if is_valid_int(raw_nic):
                direct_nic = raw_nic
            if is_valid_int(raw_nac_p):
                direct_nac_p = raw_nac_p
            if not is_direct_adsb and (direct_nic is not None or direct_nac_p is not None):
                trace_stats["non_adsb_points_with_nic_or_nacp"] += 1

        # Update carry-forward ONLY from direct ADS-B points (never MLAT/TIS-B/etc.)
        if is_direct_adsb:
            if direct_nic is not None:
                last_nic_t = t
            if direct_nac_p is not None:
                last_nac_p_t = t

        utc_hour = int(t // 3600) % 24
        bin_10m = int(t // COOCCURRENCE_WINDOW_SECONDS)

        for rname, (lat_min, lat_max, lon_min, lon_max) in REGIONS.items():
            st = per_region[rname]
            in_region = (
                lat is not None
                and lon is not None
                and lat_min <= lat <= lat_max
                and lon_min <= lon <= lon_max
            )
            if not in_region:
                if st["prev_in_region"]:
                    st["prev_in_region"] = False
                    st["prev_airborne_adsb_t"] = None
                    st["prev_nic_t"] = None
                    st["prev_nac_p_t"] = None
                    st["prev_both_t"] = None
                continue

            acc = region_stats[rname]
            st["any_point"] = True
            st["prev_in_region"] = True

            if is_new_leg:
                st["prev_airborne_adsb_t"] = None
                st["prev_nic_t"] = None
                st["prev_nac_p_t"] = None
                st["prev_both_t"] = None

            acc["total_points"] += 1
            acc["all_points_by_utc_hour"][utc_hour] += 1
            if is_ground:
                acc["ground_points"] += 1
            if is_stale:
                acc["stale_points"] += 1
            if is_ground and is_stale:
                acc["ground_and_stale_points"] += 1
            if alt is None:
                acc["null_altitude_points"] += 1

            src_key = pos_src if pos_src is not None else "null"
            src_grp = source_group(pos_src)
            acc["points_by_source_all"][src_key] += 1
            acc["points_by_source_group_all"][src_grp] += 1

            if is_ground:
                if is_direct_adsb:
                    acc["ground_adsb_points"] += 1
                continue

            # Airborne points (alt != "ground"), with stale tracked separately
            acc["airborne_all_sources_points"] += 1
            acc["points_by_source_airborne"][src_key] += 1
            acc["points_by_source_group_airborne"][src_grp] += 1
            if not is_stale:
                acc["airborne_non_stale_all_sources_points"] += 1
                acc["points_by_source_airborne_non_stale"][src_key] += 1
                acc["points_by_source_group_airborne_non_stale"][src_grp] += 1

            if is_direct_adsb:
                st["airborne_adsb"] = True
                if pos_src == "adsb_icao":
                    st["airborne_adsb_icao"] = True
                    acc["airborne_adsb_icao_points"] += 1
                else:
                    acc["airborne_other_direct_adsb_points"] += 1

                acc["airborne_adsb_points"] += 1
                if is_stale:
                    acc["airborne_adsb_stale_points"] += 1
                else:
                    acc["airborne_adsb_non_stale_points"] += 1

                acc["airborne_adsb_points_by_utc_hour"][utc_hour] += 1
                if alt is None:
                    acc["airborne_adsb_null_altitude_points"] += 1

                # 10-minute ADS-B / MLAT co-occurrence (airborne points in region)
                st["last_adsb_t"] = t
                st["adsb_bins"].add(bin_10m)
                if st["last_mlat_t"] is not None and (t - st["last_mlat_t"]) <= COOCCURRENCE_WINDOW_SECONDS:
                    st["cooccur_sliding"] = True

                # Inter-point cadence (within continuous in-region non-new-leg segment)
                if st["prev_airborne_adsb_t"] is not None:
                    dt_cs = int(round((t - st["prev_airborne_adsb_t"]) * 100.0))
                    if dt_cs >= 0:
                        acc["dt_points_cs"][dt_cs] += 1
                st["prev_airborne_adsb_t"] = t

                # Direct vs <=60s carry-forward NIC and NACp (strictly separate)
                has_direct_nic = direct_nic is not None
                has_direct_nac_p = direct_nac_p is not None
                has_direct_both = has_direct_nic and has_direct_nac_p

                if has_direct_nic:
                    acc["nic_nacp_direct_nic"] += 1
                    if not is_stale:
                        acc["nic_nacp_non_stale_direct_nic"] += 1
                    if st["prev_nic_t"] is not None:
                        dt_cs = int(round((t - st["prev_nic_t"]) * 100.0))
                        if dt_cs >= 0:
                            acc["dt_nic_updates_cs"][dt_cs] += 1
                    st["prev_nic_t"] = t

                if has_direct_nac_p:
                    acc["nic_nacp_direct_nac_p"] += 1
                    if not is_stale:
                        acc["nic_nacp_non_stale_direct_nac_p"] += 1
                    if st["prev_nac_p_t"] is not None:
                        dt_cs = int(round((t - st["prev_nac_p_t"]) * 100.0))
                        if dt_cs >= 0:
                            acc["dt_nac_p_updates_cs"][dt_cs] += 1
                    st["prev_nac_p_t"] = t

                if has_direct_both:
                    acc["nic_nacp_direct_both"] += 1
                    if not is_stale:
                        acc["nic_nacp_non_stale_direct_both"] += 1
                    if st["prev_both_t"] is not None:
                        dt_cs = int(round((t - st["prev_both_t"]) * 100.0))
                        if dt_cs >= 0:
                            acc["dt_both_updates_cs"][dt_cs] += 1
                    st["prev_both_t"] = t

                nic_within_60 = (
                    last_nic_t is not None and 0.0 <= (t - last_nic_t) <= CARRY_FORWARD_MAX_SECONDS
                )
                nac_p_within_60 = (
                    last_nac_p_t is not None and 0.0 <= (t - last_nac_p_t) <= CARRY_FORWARD_MAX_SECONDS
                )
                both_within_60 = nic_within_60 and nac_p_within_60

                if nic_within_60:
                    acc["nic_nacp_within_60s_nic"] += 1
                    if not is_stale:
                        acc["nic_nacp_non_stale_within_60s_nic"] += 1
                    if not has_direct_nic:
                        acc["nic_nacp_carried_only_60s_nic"] += 1
                if nac_p_within_60:
                    acc["nic_nacp_within_60s_nac_p"] += 1
                    if not is_stale:
                        acc["nic_nacp_non_stale_within_60s_nac_p"] += 1
                    if not has_direct_nac_p:
                        acc["nic_nacp_carried_only_60s_nac_p"] += 1
                if both_within_60:
                    acc["nic_nacp_within_60s_both"] += 1
                    if not is_stale:
                        acc["nic_nacp_non_stale_within_60s_both"] += 1
                    if not has_direct_both:
                        acc["nic_nacp_carried_only_60s_both"] += 1

                # Smoke check: degraded GPS quality (single nic=0 and sustained >=3 consecutive nic=0 spanning >=60s)
                if has_direct_nic:
                    st["has_direct_nic"] = True
                    if direct_nic >= 7:
                        if st["seen_nic_ge7_t"] is None:
                            st["seen_nic_ge7_t"] = t
                        if not is_stale and st["seen_nic_ge7_non_stale_t"] is None:
                            st["seen_nic_ge7_non_stale_t"] = t

                    if direct_nic == 0:
                        st["seen_nic_eq0"] = True
                        if st["seen_nic_ge7_t"] is not None and t > st["seen_nic_ge7_t"]:
                            st["degraded_in_region"] = True
                            if st["nic0_run_count"] == 0:
                                st["nic0_run_start_t"] = t
                            st["nic0_run_count"] += 1
                            if (
                                st["nic0_run_count"] >= SUSTAINED_NIC0_MIN_READINGS
                                and (t - st["nic0_run_start_t"]) >= SUSTAINED_NIC0_MIN_SPAN_SECONDS
                            ):
                                st["sustained_degraded"] = True
                        if (
                            not is_stale
                            and st["seen_nic_ge7_non_stale_t"] is not None
                            and t > st["seen_nic_ge7_non_stale_t"]
                        ):
                            st["degraded_non_stale_only"] = True
                        if (
                            seen_airborne_nic_ge7_anywhere_t is not None
                            and t > seen_airborne_nic_ge7_anywhere_t
                        ):
                            st["degraded_prior_anywhere"] = True
                    else:
                        # Any direct non-zero nic breaks a consecutive nic=0 run
                        st["nic0_run_count"] = 0
                        st["nic0_run_start_t"] = None

            elif pos_src == "mlat":
                st["airborne_mlat"] = True
                st["last_mlat_t"] = t
                st["mlat_bins"].add(bin_10m)
                if st["last_adsb_t"] is not None and (t - st["last_adsb_t"]) <= COOCCURRENCE_WINDOW_SECONDS:
                    st["cooccur_sliding"] = True

        # Track global airborne direct-ADS-B nic >= 7 after evaluating current timestamp
        if is_direct_adsb and not is_ground and direct_nic is not None and direct_nic >= 7:
            if seen_airborne_nic_ge7_anywhere_t is None:
                seen_airborne_nic_ge7_anywhere_t = t

    # Finalize per-aircraft region flags
    for rname in REGIONS:
        st = per_region[rname]
        acc = region_stats[rname]
        if st["any_point"]:
            acc["aircraft_any_point"] += 1
        if st["airborne_adsb"]:
            acc["aircraft_airborne_adsb"] += 1
        if st["airborne_adsb_icao"]:
            acc["aircraft_airborne_adsb_icao"] += 1
        if st["airborne_mlat"]:
            acc["aircraft_airborne_mlat"] += 1
        if st["airborne_adsb"] and st["airborne_mlat"]:
            acc["aircraft_both_airborne_adsb_and_mlat"] += 1
            if st["degraded_in_region"]:
                acc["aircraft_both_airborne_adsb_and_mlat_with_degraded_nic"] += 1
        if st["cooccur_sliding"]:
            acc["aircraft_adsb_and_mlat_10m_sliding"] += 1
        if st["adsb_bins"] and st["mlat_bins"] and (st["adsb_bins"] & st["mlat_bins"]):
            acc["aircraft_adsb_and_mlat_10m_fixed_bin"] += 1
        if st["has_direct_nic"]:
            acc["aircraft_with_direct_nic_airborne"] += 1
        if st["seen_nic_ge7_t"] is not None:
            acc["aircraft_with_nic_ge_7_airborne"] += 1
        if st["seen_nic_eq0"]:
            acc["aircraft_with_nic_eq_0_airborne"] += 1
        if st["degraded_in_region"]:
            acc["degraded_gps_quality_aircraft"] += 1
        if st["degraded_non_stale_only"]:
            acc["degraded_gps_quality_aircraft_non_stale_only"] += 1
        if st["degraded_prior_anywhere"]:
            acc["degraded_gps_quality_aircraft_prior_anywhere"] += 1
        if st["sustained_degraded"]:
            acc["sustained_degraded_gps_quality_aircraft"] += 1


def process_raw_batch(raw_blobs: list[bytes]) -> tuple[dict[str, dict[str, Any]], dict[str, int]]:
    """Worker entrypoint: decompress, parse, and aggregate a batch of raw trace files."""
    region_stats = {rname: make_region_accumulator() for rname in REGIONS}
    trace_stats = make_worker_trace_stats()
    for raw_bytes in raw_blobs:
        try:
            if raw_bytes[:2] == GZIP_MAGIC:
                trace_stats["trace_files_gzip_compressed"] += 1
                payload = gzip.decompress(raw_bytes)
            else:
                trace_stats["trace_files_plain_json"] += 1
                payload = raw_bytes
            data = json.loads(payload)
        except Exception:
            trace_stats["trace_files_corrupt_or_unreadable"] += 1
            continue

        trace_stats["trace_files_parsed"] += 1
        if isinstance(data, dict):
            process_trace(data, region_stats, trace_stats)
        else:
            trace_stats["traces_empty_or_missing_fields"] += 1
    return region_stats, trace_stats


def is_trace_member(name: str) -> bool:
    norm = name.lstrip("./")
    if not norm.startswith("traces/"):
        return False
    base = os.path.basename(norm)
    return base.startswith("trace_full_") and (base.endswith(".json") or base.endswith(".json.gz"))


def compute_sha256(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            chunk = f.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def finalize_region(rname: str, bounds: tuple[float, float, float, float], acc: dict[str, Any]) -> dict[str, Any]:
    airborne_adsb = acc["airborne_adsb_points"]
    airborne_adsb_non_stale = acc["airborne_adsb_non_stale_points"]

    def pct(n: int, denom: int) -> float | None:
        return round(100.0 * n / denom, 3) if denom > 0 else None

    return {
        "bounds": {
            "lat_min": bounds[0],
            "lat_max": bounds[1],
            "lon_min": bounds[2],
            "lon_max": bounds[3],
        },
        "aircraft": {
            "any_point_in_region": acc["aircraft_any_point"],
            "airborne_adsb": acc["aircraft_airborne_adsb"],
            "airborne_adsb_icao": acc["aircraft_airborne_adsb_icao"],
            "airborne_mlat": acc["aircraft_airborne_mlat"],
            "both_airborne_adsb_and_mlat": acc["aircraft_both_airborne_adsb_and_mlat"],
            "both_airborne_adsb_and_mlat_with_degraded_nic": acc[
                "aircraft_both_airborne_adsb_and_mlat_with_degraded_nic"
            ],
            "both_adsb_and_mlat_within_10min_sliding": acc["aircraft_adsb_and_mlat_10m_sliding"],
            "both_adsb_and_mlat_same_10min_utc_bin": acc["aircraft_adsb_and_mlat_10m_fixed_bin"],
        },
        "points_summary": {
            "total_points_in_region": acc["total_points"],
            "ground_points": acc["ground_points"],
            "stale_points": acc["stale_points"],
            "ground_and_stale_overlap": acc["ground_and_stale_points"],
            "null_altitude_points": acc["null_altitude_points"],
            "airborne_all_sources": acc["airborne_all_sources_points"],
            "airborne_non_stale_all_sources": acc["airborne_non_stale_all_sources_points"],
            "airborne_adsb_total": airborne_adsb,
            "airborne_adsb_non_stale": airborne_adsb_non_stale,
            "airborne_adsb_stale": acc["airborne_adsb_stale_points"],
            "airborne_adsb_icao": acc["airborne_adsb_icao_points"],
            "airborne_other_direct_adsb": acc["airborne_other_direct_adsb_points"],
            "ground_adsb": acc["ground_adsb_points"],
            "airborne_adsb_null_altitude": acc["airborne_adsb_null_altitude_points"],
        },
        "points_by_position_source": {
            "all_points_raw": dict(sorted(acc["points_by_source_all"].items())),
            "all_points_grouped": dict(sorted(acc["points_by_source_group_all"].items())),
            "airborne_raw": dict(sorted(acc["points_by_source_airborne"].items())),
            "airborne_grouped": dict(sorted(acc["points_by_source_group_airborne"].items())),
            "airborne_non_stale_raw": dict(sorted(acc["points_by_source_airborne_non_stale"].items())),
            "airborne_non_stale_grouped": dict(sorted(acc["points_by_source_group_airborne_non_stale"].items())),
        },
        "nic_and_nac_p_on_airborne_adsb": {
            "denominator_airborne_adsb_points": airborne_adsb,
            "direct": {
                "nic": acc["nic_nacp_direct_nic"],
                "nic_pct": pct(acc["nic_nacp_direct_nic"], airborne_adsb),
                "nac_p": acc["nic_nacp_direct_nac_p"],
                "nac_p_pct": pct(acc["nic_nacp_direct_nac_p"], airborne_adsb),
                "both_nic_and_nac_p": acc["nic_nacp_direct_both"],
                "both_pct": pct(acc["nic_nacp_direct_both"], airborne_adsb),
            },
            "last_known_within_60s": {
                "nic": acc["nic_nacp_within_60s_nic"],
                "nic_pct": pct(acc["nic_nacp_within_60s_nic"], airborne_adsb),
                "nac_p": acc["nic_nacp_within_60s_nac_p"],
                "nac_p_pct": pct(acc["nic_nacp_within_60s_nac_p"], airborne_adsb),
                "both_nic_and_nac_p": acc["nic_nacp_within_60s_both"],
                "both_pct": pct(acc["nic_nacp_within_60s_both"], airborne_adsb),
                "carried_forward_only_nic": acc["nic_nacp_carried_only_60s_nic"],
                "carried_forward_only_nac_p": acc["nic_nacp_carried_only_60s_nac_p"],
                "carried_forward_only_both": acc["nic_nacp_carried_only_60s_both"],
            },
            "non_stale_subset": {
                "denominator_airborne_non_stale_adsb_points": airborne_adsb_non_stale,
                "direct_nic": acc["nic_nacp_non_stale_direct_nic"],
                "direct_nac_p": acc["nic_nacp_non_stale_direct_nac_p"],
                "direct_both": acc["nic_nacp_non_stale_direct_both"],
                "within_60s_nic": acc["nic_nacp_non_stale_within_60s_nic"],
                "within_60s_nac_p": acc["nic_nacp_non_stale_within_60s_nac_p"],
                "within_60s_both": acc["nic_nacp_non_stale_within_60s_both"],
            },
        },
        "cadence_seconds_airborne_adsb": {
            "between_points": {
                "count_intervals": sum(acc["dt_points_cs"].values()),
                "median": median_from_centisecond_counter(acc["dt_points_cs"]),
                "p25": quantile_from_centisecond_counter(acc["dt_points_cs"], 0.25),
                "p75": quantile_from_centisecond_counter(acc["dt_points_cs"], 0.75),
            },
            "between_direct_nic_updates": {
                "count_intervals": sum(acc["dt_nic_updates_cs"].values()),
                "median": median_from_centisecond_counter(acc["dt_nic_updates_cs"]),
                "p25": quantile_from_centisecond_counter(acc["dt_nic_updates_cs"], 0.25),
                "p75": quantile_from_centisecond_counter(acc["dt_nic_updates_cs"], 0.75),
            },
            "between_direct_nac_p_updates": {
                "count_intervals": sum(acc["dt_nac_p_updates_cs"].values()),
                "median": median_from_centisecond_counter(acc["dt_nac_p_updates_cs"]),
                "p25": quantile_from_centisecond_counter(acc["dt_nac_p_updates_cs"], 0.25),
                "p75": quantile_from_centisecond_counter(acc["dt_nac_p_updates_cs"], 0.75),
            },
            "between_direct_both_nic_and_nac_p_updates": {
                "count_intervals": sum(acc["dt_both_updates_cs"].values()),
                "median": median_from_centisecond_counter(acc["dt_both_updates_cs"]),
                "p25": quantile_from_centisecond_counter(acc["dt_both_updates_cs"], 0.25),
                "p75": quantile_from_centisecond_counter(acc["dt_both_updates_cs"], 0.75),
            },
        },
        "points_per_utc_hour": {
            "airborne_adsb": {
                f"{h:02d}": acc["airborne_adsb_points_by_utc_hour"][h] for h in range(24)
            },
            "all_points": {
                f"{h:02d}": acc["all_points_by_utc_hour"][h] for h in range(24)
            },
        },
        "smoke_check_degraded_gps_quality": {
            "definition": (
                "Aircraft with direct airborne direct-ADS-B nic >= 7 followed at a strictly later "
                "timestamp by nic == 0 while airborne inside the region. "
                "Called degraded GPS quality, not jamming."
            ),
            "sustained_definition": (
                "At least 3 consecutive direct airborne direct-ADS-B nic == 0 readings spanning at "
                "least 60 seconds, after an airborne direct-ADS-B nic >= 7 inside the region. "
                "Called sustained degraded GPS quality, not jamming."
            ),
            "aircraft_with_direct_nic_airborne": acc["aircraft_with_direct_nic_airborne"],
            "aircraft_with_nic_ge_7_airborne": acc["aircraft_with_nic_ge_7_airborne"],
            "aircraft_with_nic_eq_0_airborne": acc["aircraft_with_nic_eq_0_airborne"],
            "degraded_gps_quality_aircraft": acc["degraded_gps_quality_aircraft"],
            "degraded_pct_of_nic_ge_7_aircraft": pct(
                acc["degraded_gps_quality_aircraft"], acc["aircraft_with_nic_ge_7_airborne"]
            ),
            "sustained_degraded_gps_quality_aircraft": acc[
                "sustained_degraded_gps_quality_aircraft"
            ],
            "sustained_degraded_pct_of_nic_ge_7_aircraft": pct(
                acc["sustained_degraded_gps_quality_aircraft"],
                acc["aircraft_with_nic_ge_7_airborne"],
            ),
            "degraded_gps_quality_aircraft_non_stale_only": acc[
                "degraded_gps_quality_aircraft_non_stale_only"
            ],
            "degraded_gps_quality_aircraft_prior_nic_ge_7_anywhere": acc[
                "degraded_gps_quality_aircraft_prior_anywhere"
            ],
        },
    }


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Stream adsb.lol split tar archives and compute STOP A regional coverage counts."
    )
    parser.add_argument(
        "archive_parts",
        nargs="+",
        type=Path,
        help="Ordered split tar files (e.g. ...tar.aa ...tar.ab)",
    )
    parser.add_argument(
        "--output",
        "-o",
        type=Path,
        required=True,
        help="Path to write JSON results.",
    )
    parser.add_argument(
        "--min-free-gb",
        type=float,
        default=15.0,
        help="Abort if free disk space is below this many GB (default: 15.0).",
    )
    parser.add_argument(
        "--verify-sha256",
        action="store_true",
        help="Compute and record SHA-256 of each input archive part in the output JSON.",
    )
    parser.add_argument(
        "--workers",
        type=int,
        default=min(8, os.cpu_count() or 1),
        help="Worker processes for parallel gzip/JSON parsing (default: min(8, CPU count)).",
    )
    parser.add_argument(
        "--batch-size",
        type=int,
        default=250,
        help="Number of raw trace files per worker batch when --workers > 1 (default: 250).",
    )
    parser.add_argument(
        "--progress-every",
        type=int,
        default=25000,
        help="Print progress to stderr every N trace files (default: 25000, 0 disables).",
    )
    args = parser.parse_args()

    free_gb = shutil.disk_usage(args.output.parent if args.output.parent.exists() else Path(".")).free / 1e9
    if free_gb < args.min_free_gb:
        print(
            f"ERROR: Free disk space ({free_gb:.2f} GB) is below --min-free-gb ({args.min_free_gb:.2f} GB).",
            file=sys.stderr,
        )
        return 2

    parts: list[Path] = args.archive_parts
    for p in parts:
        if not p.is_file():
            print(f"ERROR: Input file not found: {p}", file=sys.stderr)
            return 2

    input_meta = []
    for p in parts:
        entry: dict[str, Any] = {"path": str(p), "size_bytes": p.stat().st_size}
        if args.verify_sha256:
            entry["sha256"] = compute_sha256(p)
        input_meta.append(entry)

    region_stats = {rname: make_region_accumulator() for rname in REGIONS}
    trace_stats = make_worker_trace_stats()
    archive_meta: dict[str, Any] = {
        "total_tar_members": 0,
        "regular_file_members": 0,
        "non_trace_files_skipped": 0,
        "skipped_by_prefix": Counter(),
        "other_trace_prefixes_seen": Counter(),
    }

    t0 = time.monotonic()
    next_progress = args.progress_every if args.progress_every > 0 else 0

    def maybe_log_progress() -> None:
        nonlocal next_progress
        if next_progress and trace_stats["trace_files_parsed"] >= next_progress:
            elapsed = time.monotonic() - t0
            print(
                f"Processed {trace_stats['trace_files_parsed']:,} traces "
                f"({trace_stats['traces_touching_target_regions']:,} touching regions) "
                f"in {elapsed:.1f}s...",
                file=sys.stderr,
            )
            while next_progress <= trace_stats["trace_files_parsed"]:
                next_progress += args.progress_every

    def merge_worker_result(worker_regions: dict[str, dict[str, Any]], worker_traces: dict[str, int]) -> None:
        for rname in REGIONS:
            merge_region_accumulators(region_stats[rname], worker_regions[rname])
        for k, v in worker_traces.items():
            trace_stats[k] += v
        maybe_log_progress()

    raw_stream = MultiFileStream(parts)
    buffered = io.BufferedReader(raw_stream, buffer_size=1024 * 1024)
    workers = max(1, args.workers)
    batch_size = max(1, args.batch_size)
    try:
        with tarfile.open(fileobj=buffered, mode="r|") as tar:
            if workers == 1:
                for member in tar:
                    archive_meta["total_tar_members"] += 1
                    if not member.isfile():
                        continue
                    archive_meta["regular_file_members"] += 1
                    norm_name = member.name.lstrip("./")
                    if not is_trace_member(norm_name):
                        archive_meta["non_trace_files_skipped"] += 1
                        top = norm_name.split("/", 1)[0]
                        archive_meta["skipped_by_prefix"][top] += 1
                        if norm_name.startswith("traces/"):
                            base = os.path.basename(norm_name)
                            parts_name = base.split("_", 2)
                            prefix = "_".join(parts_name[:2]) if len(parts_name) >= 2 else base
                            archive_meta["other_trace_prefixes_seen"][prefix] += 1
                        continue

                    fobj = tar.extractfile(member)
                    if fobj is None:
                        trace_stats["trace_files_corrupt_or_unreadable"] += 1
                        continue
                    raw_bytes = fobj.read()
                    try:
                        if raw_bytes[:2] == GZIP_MAGIC:
                            trace_stats["trace_files_gzip_compressed"] += 1
                            payload = gzip.decompress(raw_bytes)
                        else:
                            trace_stats["trace_files_plain_json"] += 1
                            payload = raw_bytes
                        data = json.loads(payload)
                    except Exception:
                        trace_stats["trace_files_corrupt_or_unreadable"] += 1
                        continue

                    trace_stats["trace_files_parsed"] += 1
                    if isinstance(data, dict):
                        process_trace(data, region_stats, trace_stats)
                    else:
                        trace_stats["traces_empty_or_missing_fields"] += 1
                    maybe_log_progress()
            else:
                max_in_flight = workers * 2
                pending = []
                batch: list[bytes] = []
                with ProcessPoolExecutor(max_workers=workers) as pool:
                    for member in tar:
                        archive_meta["total_tar_members"] += 1
                        if not member.isfile():
                            continue
                        archive_meta["regular_file_members"] += 1
                        norm_name = member.name.lstrip("./")
                        if not is_trace_member(norm_name):
                            archive_meta["non_trace_files_skipped"] += 1
                            top = norm_name.split("/", 1)[0]
                            archive_meta["skipped_by_prefix"][top] += 1
                            if norm_name.startswith("traces/"):
                                base = os.path.basename(norm_name)
                                parts_name = base.split("_", 2)
                                prefix = "_".join(parts_name[:2]) if len(parts_name) >= 2 else base
                                archive_meta["other_trace_prefixes_seen"][prefix] += 1
                            continue

                        fobj = tar.extractfile(member)
                        if fobj is None:
                            trace_stats["trace_files_corrupt_or_unreadable"] += 1
                            continue
                        batch.append(fobj.read())
                        if len(batch) >= batch_size:
                            pending.append(pool.submit(process_raw_batch, batch))
                            batch = []
                            while len(pending) >= max_in_flight:
                                fut = pending.pop(0)
                                w_reg, w_tr = fut.result()
                                merge_worker_result(w_reg, w_tr)
                    if batch:
                        pending.append(pool.submit(process_raw_batch, batch))
                        batch = []
                    for fut in pending:
                        w_reg, w_tr = fut.result()
                        merge_worker_result(w_reg, w_tr)
    finally:
        buffered.close()

    elapsed_total = round(time.monotonic() - t0, 2)
    archive_stats = {
        "total_tar_members": archive_meta["total_tar_members"],
        "regular_file_members": archive_meta["regular_file_members"],
        "trace_files_parsed": trace_stats["trace_files_parsed"],
        "trace_files_gzip_compressed": trace_stats["trace_files_gzip_compressed"],
        "trace_files_plain_json": trace_stats["trace_files_plain_json"],
        "trace_files_corrupt_or_unreadable": trace_stats["trace_files_corrupt_or_unreadable"],
        "non_trace_files_skipped": archive_meta["non_trace_files_skipped"],
        "skipped_by_prefix": dict(sorted(archive_meta["skipped_by_prefix"].items())),
        "other_trace_prefixes_seen": dict(sorted(archive_meta["other_trace_prefixes_seen"].items())),
        "traces_empty_or_missing_fields": trace_stats["traces_empty_or_missing_fields"],
        "traces_touching_target_regions": trace_stats["traces_touching_target_regions"],
        "traces_out_of_order": trace_stats["traces_out_of_order"],
        "malformed_trace_entries": trace_stats["malformed_trace_entries"],
        "non_adsb_points_with_nic_or_nacp": trace_stats["non_adsb_points_with_nic_or_nacp"],
    }

    result = {
        "generated_at_utc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "elapsed_seconds": elapsed_total,
        "inputs": input_meta,
        "parameters": {
            "direct_adsb_sources": sorted(DIRECT_ADSB_SOURCES),
            "carry_forward_max_seconds": CARRY_FORWARD_MAX_SECONDS,
            "cooccurrence_window_seconds": COOCCURRENCE_WINDOW_SECONDS,
            "sustained_nic0_min_readings": SUSTAINED_NIC0_MIN_READINGS,
            "sustained_nic0_min_span_seconds": SUSTAINED_NIC0_MIN_SPAN_SECONDS,
            "airborne_definition": (
                "altitude != 'ground' (stale flags & 1 and ground points reported separately; "
                "non-stale airborne subset also reported)"
            ),
            "cadence_segment_rule": (
                "Consecutive airborne direct-ADS-B points of the same aircraft within a continuous "
                "in-region segment (reset on leaving region or flags & 2 new-leg)."
            ),
        },
        "archive_stats": archive_stats,
        "regions": {
            rname: finalize_region(rname, bounds, region_stats[rname])
            for rname, bounds in REGIONS.items()
        },
    }

    args.output.parent.mkdir(parents=True, exist_ok=True)
    with open(args.output, "w", encoding="utf-8") as f:
        json.dump(result, f, indent=2)
        f.write("\n")

    print(
        f"Done in {elapsed_total:.2f}s. Parsed {archive_stats['trace_files_parsed']:,} traces "
        f"({archive_stats['traces_touching_target_regions']:,} touching target regions). "
        f"Wrote {args.output}",
        file=sys.stderr,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
