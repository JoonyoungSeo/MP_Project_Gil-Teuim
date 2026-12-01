"""Session loader matching the actual Android logger format (ao/sensor-logger-app/root)."""

from __future__ import annotations

import csv
import io
import json
import math
import re
import statistics
import zipfile
import zlib
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

import numpy as np

from .schema import (
    EventRecord,
    ScanRecord,
    SensorStream,
    SessionData,
    SessionQuality,
    SessionRef,
    WifiObs,
    map_kind_to_target,
    normalize_building_key,
    normalize_raw_kind,
    parse_kst_date,
)

SENSORS_HEADER = ["type", "t_event_ns", "t_recv_ns", "v0", "v1", "v2", "v3", "accuracy"]
WIFI_HEADER = ["scan_id", "t_recv_ns", "t_seen_us", "ap_id", "rssi_dbm", "freq_mhz", "is_80211mc"]
SCANS_HEADER = ["scan_id", "t_request_ns", "t_recv_ns", "source", "updated", "status"]
EVENTS_HEADER = [
    "event_id", "t_start_ns", "t_end_ns", "kind", "from_floor", "to_floor",
    "from_lobby", "to_lobby", "carry", "direction", "source", "uncertainty_ms", "revision",
]

SENSOR_NCOMP = {"ACC": 3, "GYR": 3, "MAG": 3, "GRV": 4, "PRS": 1}
REQUESTED_HZ = {"ACC": 100.0, "GYR": 100.0, "MAG": 100.0, "GRV": 100.0, "PRS": 10.0}
MAC_RE = re.compile(r"([0-9a-fA-F]{2}[:-]){5}[0-9a-fA-F]{2}")


def _pct(sorted_vals: Sequence[float], p: float) -> float:
    if not sorted_vals:
        return float("nan")
    idx = max(0, min(len(sorted_vals) - 1, int(math.ceil(p * len(sorted_vals))) - 1))
    return float(sorted_vals[idx])


def _read_csv_rows(text: str, expected_header: List[str], fname: str, warnings: List[str]) -> List[List[str]]:
    rows = list(csv.reader(io.StringIO(text)))
    if not rows:
        warnings.append(f"{fname}: empty file")
        return []
    if rows[0] != expected_header:
        raise ValueError(f"{fname}: header mismatch {rows[0]} != {expected_header}")
    return rows[1:]


def _parse_sensors(text: str, quality: SessionQuality) -> Dict[str, SensorStream]:
    rows = _read_csv_rows(text, SENSORS_HEADER, "sensors.csv", quality.warnings)
    buckets: Dict[str, List[Tuple[int, int, List[float], int]]] = defaultdict(list)
    bad_rows = 0
    neg_latency = 0

    for r in rows:
        if len(r) != 8:
            bad_rows += 1
            continue
        stype = r[0]
        ncomp = SENSOR_NCOMP.get(stype)
        if ncomp is None:
            bad_rows += 1
            continue
        try:
            te = int(r[1])
            tr = int(r[2])
            vals = []
            for j in range(ncomp):
                raw_v = r[3 + j]
                if raw_v == "":
                    # GRV v3 (qw) may occasionally be omitted on older sensors -> reconstruct later
                    if stype == "GRV" and j == 3:
                        vals.append(float("nan"))
                    else:
                        raise ValueError("missing component")
                else:
                    vals.append(float(raw_v))
            acc = int(r[7])
        except ValueError:
            bad_rows += 1
            continue
        if tr < te:
            neg_latency += 1
        buckets[stype].append((te, tr, vals, acc))

    if bad_rows:
        quality.warnings.append(f"sensors.csv: skipped {bad_rows} malformed rows")
    if neg_latency:
        quality.warnings.append(f"sensors.csv: {neg_latency} rows with t_recv < t_event")

    streams: Dict[str, SensorStream] = {}
    for stype in SENSOR_NCOMP:
        lst = buckets.get(stype, [])
        if not lst:
            quality.warnings.append(f"{stype}: missing sensor rows")
            continue

        t_ev = np.array([x[0] for x in lst], dtype=np.int64)
        t_rc = np.array([x[1] for x in lst], dtype=np.int64)
        vals = np.array([x[2] for x in lst], dtype=np.float64)
        accs = np.array([x[3] for x in lst], dtype=np.int32)

        nonmono = int(np.sum(np.diff(t_ev) < 0)) if len(t_ev) > 1 else 0
        quality.nonmono_counts[stype] = nonmono
        if nonmono > 0:
            quality.warnings.append(f"{stype}: t_event_ns non-monotonic {nonmono} times; stably sorted")
            order = np.argsort(t_ev, kind="mergesort")
            t_ev, t_rc, vals, accs = t_ev[order], t_rc[order], vals[order], accs[order]

        # Deduplicate exact duplicate timestamps (keep last occurrence)
        if len(t_ev) > 1:
            keep = np.ones(len(t_ev), dtype=bool)
            keep[:-1] = t_ev[:-1] != t_ev[1:]
            if not np.all(keep):
                n_dup = int(np.sum(~keep))
                quality.warnings.append(f"{stype}: dropped {n_dup} duplicate timestamps")
                t_ev, t_rc, vals, accs = t_ev[keep], t_rc[keep], vals[keep], accs[keep]

        # Reconstruct GRV qw if NaN
        if stype == "GRV":
            nan_w = np.isnan(vals[:, 3])
            if np.any(nan_w):
                sq = np.sum(vals[nan_w, :3] ** 2, axis=1)
                vals[nan_w, 3] = np.sqrt(np.maximum(0.0, 1.0 - sq))

        # Stream quality statistics
        diffs_ms = sorted(((t_ev[1:] - t_ev[:-1]) / 1e6).tolist()) if len(t_ev) > 1 else []
        lats_ms = sorted(((t_rc - t_ev) / 1e6).tolist())
        dur_s = float(t_ev[-1] - t_ev[0]) / 1e9 if len(t_ev) > 1 else 0.0
        eff_hz = (len(t_ev) - 1) / dur_s if dur_s > 0 else 0.0
        gaps_over_500 = sum(1 for x in diffs_ms if x > 500.0)
        quality.sensor_stats[stype] = {
            "rows": int(len(t_ev)),
            "effective_hz": round(eff_hz, 2),
            "interval_median_ms": round(statistics.median(diffs_ms), 3) if diffs_ms else None,
            "interval_p95_ms": round(_pct(diffs_ms, 0.95), 3) if diffs_ms else None,
            "max_gap_ms": round(diffs_ms[-1], 2) if diffs_ms else None,
            "gaps_over_500ms": int(gaps_over_500),
            "latency_median_ms": round(statistics.median(lats_ms), 3) if lats_ms else None,
            "latency_p95_ms": round(_pct(lats_ms, 0.95), 3) if lats_ms else None,
        }
        if eff_hz > 0 and eff_hz < REQUESTED_HZ[stype] * 0.5:
            quality.warnings.append(
                f"{stype}: effective {eff_hz:.1f} Hz (< 50% of requested {REQUESTED_HZ[stype]:.0f} Hz)"
            )

        # Physical unit sanity checks
        _check_sensor_units(stype, vals, quality.unit_warnings)

        streams[stype] = SensorStream(
            sensor_type=stype,
            t_event_ns=t_ev,
            t_recv_ns=t_rc,
            values=vals,
            accuracy=accs,
        )

    return streams


def _check_sensor_units(stype: str, vals: np.ndarray, unit_warnings: List[str]) -> None:
    if len(vals) == 0:
        return
    if stype == "ACC":
        norms = np.linalg.norm(vals, axis=1)
        med = float(np.nanmedian(norms))
        if not (5.0 <= med <= 20.0):
            unit_warnings.append(f"ACC median norm={med:.3f} (expected ~9.81 m/s^2)")
    elif stype == "PRS":
        med = float(np.nanmedian(vals[:, 0]))
        if not (700.0 <= med <= 1150.0):
            unit_warnings.append(f"PRS median={med:.2f} (expected ~800-1100 hPa, not Pa)")
    elif stype == "GRV":
        norms = np.linalg.norm(vals, axis=1)
        med = float(np.nanmedian(norms))
        if not (0.85 <= med <= 1.15):
            unit_warnings.append(f"GRV quaternion median norm={med:.3f} (expected ~1.0)")
    elif stype == "MAG":
        norms = np.linalg.norm(vals, axis=1)
        med = float(np.nanmedian(norms))
        if not (5.0 <= med <= 500.0):
            unit_warnings.append(f"MAG median norm={med:.2f} (expected ~15-200 uT)")


def _parse_events(text: str, session_id: str, quality: SessionQuality) -> List[EventRecord]:
    rows = _read_csv_rows(text, EVENTS_HEADER, "events.csv", quality.warnings)
    by_id: Dict[str, List[Tuple[int, List[str]]]] = defaultdict(list)
    for r in rows:
        if len(r) != 13:
            quality.warnings.append(f"events.csv: skipped row with {len(r)} columns")
            continue
        try:
            rev = int(r[12])
        except ValueError:
            quality.warnings.append("events.csv: invalid revision")
            continue
        by_id[r[0]].append((rev, r))

    active: List[EventRecord] = []
    for eid, versions in by_id.items():
        rev, r = max(versions, key=lambda x: x[0])
        raw_kind = normalize_raw_kind(r[3])
        if raw_kind == "deleted":
            continue
        try:
            t_start = int(r[1])
            t_end = int(r[2]) if r[2] != "" else None
            unc_ms = int(r[11]) if r[11] != "" else 0
        except ValueError:
            quality.warnings.append(f"events.csv: invalid timestamps for event {eid}")
            continue
        if t_end is None or t_end <= t_start:
            quality.warnings.append(f"events.csv: skipping open/invalid event {eid}")
            continue
        active.append(
            EventRecord(
                event_id=eid,
                session_id=session_id,
                t_start_ns=t_start,
                t_end_ns=t_end,
                kind=raw_kind,
                target_class=map_kind_to_target(raw_kind),
                from_floor=r[4].strip(),
                to_floor=r[5].strip(),
                from_lobby=r[6].strip(),
                to_lobby=r[7].strip(),
                carry=r[8].strip(),
                direction=r[9].strip(),
                source=r[10].strip() or "button",
                uncertainty_ms=unc_ms,
                revision=rev,
            )
        )
    active.sort(key=lambda e: (e.t_start_ns, e.t_end_ns))
    return active


def _parse_wifi_and_scans(
    wifi_text: str,
    scans_text: str,
    quality: SessionQuality,
) -> Tuple[List[WifiObs], List[ScanRecord]]:
    w_rows = _read_csv_rows(wifi_text, WIFI_HEADER, "wifi.csv", quality.warnings)
    wifi: List[WifiObs] = []
    ages_ms: List[float] = []
    raw_mac_count = 0

    for r in w_rows:
        if len(r) != 7:
            continue
        try:
            scan_id = int(r[0])
            t_recv_ns = int(r[1])
            t_seen_us = int(r[2])
            ap_id = r[3].strip()
            rssi = int(r[4])
            freq = int(r[5])
            mc = r[6].strip() in ("1", "true", "True")
        except ValueError:
            continue
        if MAC_RE.fullmatch(ap_id):
            raw_mac_count += 1
        ages_ms.append((t_recv_ns - t_seen_us * 1000) / 1e6)
        wifi.append(
            WifiObs(
                scan_id=scan_id,
                t_recv_ns=t_recv_ns,
                t_seen_us=t_seen_us,
                ap_id=ap_id,
                rssi_dbm=rssi,
                freq_mhz=freq,
                is_80211mc=mc,
            )
        )

    if raw_mac_count:
        quality.warnings.append(f"wifi.csv: {raw_mac_count} rows appear to contain unhashed MAC BSSIDs")

    s_rows = _read_csv_rows(scans_text, SCANS_HEADER, "scans.csv", quality.warnings)
    scans: List[ScanRecord] = []
    status_counter: Counter[str] = Counter()
    for r in s_rows:
        if len(r) != 6:
            continue
        try:
            scan_id = int(r[0])
            t_req = int(r[1]) if r[1] != "" else None
            t_rec = int(r[2]) if r[2] != "" else None
            src = r[3].strip()
            upd = r[4].strip().lower() in ("true", "1")
            st = r[5].strip()
        except ValueError:
            continue
        status_counter[st] += 1
        scans.append(ScanRecord(scan_id, t_req, t_rec, src, upd, st))

    ages_ms.sort()
    quality.wifi_stats = {
        "rows": len(wifi),
        "scans": len(scans),
        "scan_status": dict(status_counter),
        "obs_age_median_ms": round(statistics.median(ages_ms), 1) if ages_ms else None,
        "obs_age_p95_ms": round(_pct(ages_ms, 0.95), 1) if ages_ms else None,
        "frac_age_gt_5s": round(sum(1 for a in ages_ms if a > 5000.0) / len(ages_ms), 3) if ages_ms else None,
    }
    return wifi, scans


def load_session_from_files(files: Dict[str, str], source_name: str = "") -> SessionData:
    """Load a single SessionData from an in-memory mapping of filename -> UTF-8 text."""
    for req in ("session.json", "sensors.csv", "events.csv"):
        if req not in files:
            raise FileNotFoundError(f"{source_name}: missing required file {req}")

    meta = json.loads(files["session.json"])
    quality = SessionQuality()

    session_id = str(meta.get("session_id") or source_name or "unknown_session")
    building_id = meta.get("building_id")
    building_name = str(meta.get("building_name") or "")
    building_key = normalize_building_key(building_id, building_name)
    start_kst = str(meta.get("start_kst") or "")
    start_wall_ms = meta.get("start_wall_ms")
    start_date_kst = parse_kst_date(start_kst, start_wall_ms)

    sensors = _parse_sensors(files["sensors.csv"], quality)
    events = _parse_events(files["events.csv"], session_id, quality)

    wifi_text = files.get("wifi.csv", ",".join(WIFI_HEADER) + "\n")
    scans_text = files.get("scans.csv", ",".join(SCANS_HEADER) + "\n")
    wifi, scans = _parse_wifi_and_scans(wifi_text, scans_text, quality)

    # Derive start/end elapsed ns if missing from meta
    all_starts = [int(s.t_event_ns[0]) for s in sensors.values() if len(s.t_event_ns) > 0]
    all_ends = [int(s.t_event_ns[-1]) for s in sensors.values() if len(s.t_event_ns) > 0]
    start_ns = int(meta["start_elapsed_ns"]) if meta.get("start_elapsed_ns") is not None else (min(all_starts) if all_starts else 0)
    end_ns = int(meta["end_elapsed_ns"]) if meta.get("end_elapsed_ns") is not None else (max(all_ends) if all_ends else start_ns)

    split_role = meta.get("split_role")
    if split_role is not None:
        split_role = str(split_role).strip().lower() or None

    is_synthetic = bool(meta.get("synthetic", False)) or str(meta.get("device", {}).get("model", "")).lower().startswith("synthetic")

    return SessionData(
        session_id=session_id,
        building_id=building_id,
        building_name=building_name,
        building_key=building_key,
        start_kst=start_kst,
        start_date_kst=start_date_kst,
        start_floor=str(meta.get("start_floor") or ""),
        start_lobby=str(meta.get("start_lobby") or ""),
        carry=str(meta.get("carry") or ""),
        start_elapsed_ns=start_ns,
        end_elapsed_ns=end_ns,
        end_status=str(meta.get("end_status") or "unknown"),
        split_role=split_role,
        raw_meta=meta,
        sensors=sensors,
        events=events,
        wifi=wifi,
        scans=scans,
        quality=quality,
        is_synthetic=is_synthetic,
    )


def _meta_to_ref(
    meta: Dict[str, Any],
    source_kind: str,
    source_path: Path,
    default_sid: str,
    zip_prefix: Optional[str] = None,
) -> SessionRef:
    if not isinstance(meta, dict):
        raise ValueError(f"session.json must be a JSON object, got {type(meta).__name__}")
    session_id = str(meta.get("session_id") or default_sid or "unknown_session")
    building_id = meta.get("building_id")
    building_name = str(meta.get("building_name") or "")
    building_key = normalize_building_key(building_id, building_name)
    start_kst = str(meta.get("start_kst") or "")
    start_date_kst = parse_kst_date(start_kst, meta.get("start_wall_ms"))
    split_role = meta.get("split_role")
    if split_role is not None:
        split_role = str(split_role).strip().lower() or None
    dev_obj = meta.get("device") if isinstance(meta.get("device"), dict) else {}
    is_synthetic = bool(meta.get("synthetic", False)) or str(
        dev_obj.get("model", "")
    ).lower().startswith("synthetic")
    return SessionRef(
        session_id=session_id,
        building_id=building_id,
        building_name=building_name,
        building_key=building_key,
        start_kst=start_kst,
        start_date_kst=start_date_kst,
        split_role=split_role,
        is_synthetic=is_synthetic,
        source_kind=source_kind,
        source_path=source_path,
        zip_prefix=zip_prefix,
        raw_meta=meta,
    )


def discover_sessions_with_diagnostics(
    path: Path | str,
) -> Tuple[List[SessionRef], List[Dict[str, str]], Dict[str, List[str]]]:
    """Discover sessions from `session.json` only, isolating corrupt inputs and tracking duplicate exports.

    Returns:
        refs: List of discovered `SessionRef` (when duplicates exist, keeps the latest-sorted export
              and records all conflicting paths in `duplicates`).
        discovery_errors: List of `{source_path, error}` for unreadable/truncated ZIPs or corrupt `session.json`.
        duplicates: Mapping `session_id -> [source_path_1, source_path_2, ...]` for any repeated exports.
    """
    p = Path(path)
    if not p.exists():
        raise FileNotFoundError(f"Data path not found: {p}")

    found: Dict[str, SessionRef] = {}
    sources_by_sid: Dict[str, List[str]] = defaultdict(list)
    discovery_errors: List[Dict[str, str]] = []

    def _register(ref: SessionRef, src_label: str) -> None:
        sources_by_sid[ref.session_id].append(src_label)
        # Keep the latest-sorted entry (e.g. later timestamped export) while recording the duplicate
        found[ref.session_id] = ref

    def _scan_zip(zpath: Path) -> None:
        try:
            with zipfile.ZipFile(zpath, "r") as zf:
                found_meta = False
                for name in sorted(zf.namelist()):
                    if name.endswith("/") or "__MACOSX" in name:
                        continue
                    parts = Path(name).parts
                    if parts[-1] != "session.json":
                        continue
                    found_meta = True
                    prefix = "/".join(parts[:-1]) if len(parts) > 1 else ""
                    default_sid = parts[-2] if len(parts) > 1 else zpath.stem
                    try:
                        meta = json.loads(zf.read(name).decode("utf-8"))
                        ref = _meta_to_ref(meta, "zip", zpath, default_sid, zip_prefix=prefix)
                    except (
                        UnicodeDecodeError,
                        json.JSONDecodeError,
                        zipfile.BadZipFile,
                        zlib.error,
                        EOFError,
                        NotImplementedError,
                        OSError,
                        RuntimeError,
                        ValueError,
                        TypeError,
                        AttributeError,
                    ) as exc:
                        discovery_errors.append({
                            "source_path": f"{zpath}:{name}",
                            "error": f"{type(exc).__name__}: {exc}",
                        })
                        continue
                    _register(ref, f"{zpath}:{prefix or name}")
                if not found_meta:
                    discovery_errors.append({
                        "source_path": str(zpath),
                        "error": "No session.json found inside ZIP archive",
                    })
        except (zipfile.BadZipFile, OSError, RuntimeError) as exc:
            discovery_errors.append({
                "source_path": str(zpath),
                "error": f"{type(exc).__name__}: {exc}",
            })

    def _scan_dir_meta(meta_path: Path) -> None:
        try:
            meta = json.loads(meta_path.read_text(encoding="utf-8"))
            ref = _meta_to_ref(meta, "dir", meta_path.parent, meta_path.parent.name)
        except (UnicodeDecodeError, json.JSONDecodeError, OSError, ValueError, TypeError, AttributeError) as exc:
            discovery_errors.append({
                "source_path": str(meta_path),
                "error": f"{type(exc).__name__}: {exc}",
            })
            return
        _register(ref, str(meta_path.parent))

    if p.is_file() and p.suffix.lower() == ".zip":
        _scan_zip(p)
    elif p.is_dir():
        if (p / "session.json").is_file():
            _scan_dir_meta(p / "session.json")
        else:
            for child in sorted(p.rglob("session.json")):
                _scan_dir_meta(child)
            for zpath in sorted(p.rglob("*.zip")):
                _scan_zip(zpath)
    else:
        raise ValueError(f"Unsupported data path: {p}")

    duplicates = {sid: srcs for sid, srcs in sorted(sources_by_sid.items()) if len(srcs) > 1}
    refs = sorted(found.values(), key=lambda r: (r.building_key, r.start_date_kst, r.session_id))
    return refs, discovery_errors, duplicates


def discover_sessions(path: Path | str) -> List[SessionRef]:
    """Discover sessions reading ONLY `session.json` metadata (never opening CSV payloads).

    Strict mode (used by `analysis.run`): raises on duplicate `session_id` exports or corrupt inputs
    so stale/repeated ZIP exports can never silently overwrite newer edited labels.
    """
    refs, discovery_errors, duplicates = discover_sessions_with_diagnostics(path)
    if discovery_errors:
        first = discovery_errors[0]
        raise ValueError(
            f"Unreadable session metadata at {first['source_path']}: {first['error']} "
            f"(total discovery errors: {len(discovery_errors)})"
        )
    if duplicates:
        details = "; ".join(f"{sid}: {srcs}" for sid, srcs in duplicates.items())
        raise ValueError(
            f"Duplicate session_id exports detected (remove stale export before running): {details}"
        )
    return refs


def load_session_ref(ref: SessionRef) -> SessionData:
    """Materialize full `SessionData` (CSVs + metadata) for a single discovered `SessionRef`."""
    fmap: Dict[str, str] = {}
    wanted = ("session.json", "sensors.csv", "wifi.csv", "scans.csv", "events.csv")
    if ref.source_kind == "dir":
        for fname in wanted:
            fp = ref.source_path / fname
            if fp.is_file():
                fmap[fname] = fp.read_text(encoding="utf-8")
        sess = load_session_from_files(fmap, source_name=ref.source_path.name)
    elif ref.source_kind == "zip":
        with zipfile.ZipFile(ref.source_path, "r") as zf:
            for name in zf.namelist():
                if name.endswith("/") or "__MACOSX" in name:
                    continue
                parts = Path(name).parts
                prefix = "/".join(parts[:-1]) if len(parts) > 1 else ""
                fname = parts[-1]
                if prefix == (ref.zip_prefix or "") and fname in wanted:
                    fmap[fname] = zf.read(name).decode("utf-8")
        sess = load_session_from_files(fmap, source_name=f"{ref.source_path.name}:{ref.session_id}")
    else:
        raise ValueError(f"Unknown SessionRef.source_kind: {ref.source_kind!r}")

    if ref.split_role is not None:
        sess.split_role = ref.split_role
    return sess


def load_sessions(path: Path | str) -> List[SessionData]:
    """Load one or more sessions from a session folder, ZIP archive, or parent directory."""
    refs = discover_sessions(path)
    return [load_session_ref(r) for r in refs]
