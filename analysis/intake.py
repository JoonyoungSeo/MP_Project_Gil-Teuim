"""Data intake, quality control, and exploratory inspection CLI.

Usage:
    python -m analysis.intake --raw ~/GilTeuim_data/raw --out ~/GilTeuim_data/runs/2026-12-01

Features:
- Discovers ZIP archives and session folders strictly from `session.json` first so external test
  building B (`ganseok_stn`) is ALWAYS kept metadata-only (locked) in intake; building B payloads
  can only be evaluated after model freeze via `analysis.run --unlock-external-test --freeze-manifest`.
- Isolates unreadable/truncated ZIPs, non-UTF-8 CSVs, and duplicate `session_id` exports per input
  so one damaged or repeated export never aborts QC for the rest of the batch.
- Automatically excludes `split_role=dev` / `dev_home` developer test sessions from research summaries
  and flags them with a warning.
- Runs the repository's `tools/validate_session.py` on every unlocked session and records PASS/FAIL,
  errors, warnings, sensor effective Hz / gaps, and Wi-Fi observation age distributions.
- Summarizes event counts/durations by kind, counts `deleted` tombstones, estimates per-event
  barometric pressure change (ΔP and estimated floor delta), plots acceleration magnitude & pressure
  strips, and detects collection anomalies (missing labels, too short/long events, excessive gaps,
  high deleted ratio, missing sync beeps, validator warnings, duplicate exports).
- Restricts exploratory feature distributions strictly to `split_role == "train"` sessions (never
  pooling `val`/`test_internal` labels into exploratory feature plots), and performs NO model
  training or evaluation.
"""

from __future__ import annotations

import argparse
import csv
import importlib.util
import io
import json
import zipfile
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np

from .buildings import (
    ACTIVE_BUILDING_IDS,
    ACTIVE_ROUTE_BUILDINGS,
    BUILDING_ALIASES,
    CARRY_MODES,
    EXTERNAL_TEST_BUILDINGS,
    LOBBY_REID_BUILDING_ID,
    LOBBY_REID_MIN_DISTINCT_LOBBIES,
    LOBBY_REID_MIN_RIDES_PER_LOBBY,
    ROUTE_ALL_KINDS,
    ROUTE_COUNT_KINDS,
    normalize_building_key,
)
from .features import FeatureConfig, extract_feature_matrix
from .loader import discover_sessions_with_diagnostics, load_session_ref
from .preprocess import GRAVITY_STD, preprocess_session
from .reid import DEFAULT_HPA_PER_FLOOR, PRS_STABLE_NS, _slice_prs_median, canonical_floor_key
from .schema import (
    POSITIVE_CLASSES,
    VALID_SPLIT_ROLES,
    ExternalTestLockError,
    PreprocessedSession,
    SessionData,
    SessionRef,
    assign_splits,
    normalize_raw_kind,
)
from .windowing import build_session_windows

plt.rcParams["axes.unicode_minus"] = False

MIN_EVENT_DURATION_S = 4.0
MAX_RIDE_DURATION_S = 180.0
MAX_NON_RIDE_DURATION_S = 300.0


def _load_validator_module() -> Any:
    """Load the repository's `tools/validate_session.py` dynamically."""
    repo_root = Path(__file__).resolve().parent.parent
    vpath = repo_root / "tools" / "validate_session.py"
    if not vpath.is_file():
        raise FileNotFoundError(f"Repository validator not found at {vpath}")
    spec = importlib.util.spec_from_file_location("gilteuim_validate_session", vpath)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"Could not load validator module from {vpath}")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def _read_raw_files_for_ref(ref: SessionRef) -> Dict[str, str]:
    """Read raw UTF-8 text files for a single unlocked SessionRef."""
    wanted = ("session.json", "sensors.csv", "wifi.csv", "scans.csv", "events.csv")
    out: Dict[str, str] = {}
    if ref.source_kind == "dir":
        for fname in wanted:
            fp = ref.source_path / fname
            if fp.is_file():
                out[fname] = fp.read_text(encoding="utf-8")
    elif ref.source_kind == "zip":
        with zipfile.ZipFile(ref.source_path, "r") as zf:
            for name in zf.namelist():
                if name.endswith("/") or "__MACOSX" in name:
                    continue
                parts = Path(name).parts
                prefix = "/".join(parts[:-1]) if len(parts) > 1 else ""
                fname = parts[-1]
                if prefix == (ref.zip_prefix or "") and fname in wanted:
                    out[fname] = zf.read(name).decode("utf-8")
    return out


def _count_event_revisions_and_deleted(events_csv_text: str) -> Dict[str, int]:
    """Inspect raw `events.csv` to count total event IDs, revision edits, and `deleted` tombstones."""
    rows = list(csv.reader(io.StringIO(events_csv_text)))
    if len(rows) <= 1:
        return {"total_event_ids": 0, "active_event_ids": 0, "deleted_event_ids": 0, "total_rows": 0}
    by_id: Dict[str, List[Tuple[int, str]]] = defaultdict(list)
    for r in rows[1:]:
        if len(r) != 13:
            continue
        try:
            rev = int(r[12])
        except ValueError:
            continue
        by_id[r[0]].append((rev, r[3].strip().lower()))
    deleted = 0
    active = 0
    for lst in by_id.values():
        _, latest_kind = max(lst, key=lambda x: x[0])
        if latest_kind == "deleted":
            deleted += 1
        else:
            active += 1
    return {
        "total_event_ids": len(by_id),
        "active_event_ids": active,
        "deleted_event_ids": deleted,
        "total_rows": len(rows) - 1,
    }


def _compute_wifi_age_distribution(session: SessionData) -> Dict[str, Any]:
    """Compute Wi-Fi observation age distribution (ms) and fractions exceeding 5 s and 15 s."""
    if not session.wifi:
        return {
            "rows": 0,
            "scans": len(session.scans),
            "age_median_ms": None,
            "age_p95_ms": None,
            "age_max_ms": None,
            "frac_gt_5s": None,
            "frac_gt_15s": None,
        }
    ages_ms = np.array([(w.t_recv_ns - w.t_seen_ns) / 1e6 for w in session.wifi], dtype=np.float64)
    return {
        "rows": int(len(ages_ms)),
        "scans": len(session.scans),
        "age_median_ms": round(float(np.median(ages_ms)), 1),
        "age_p95_ms": round(float(np.percentile(ages_ms, 95)), 1),
        "age_max_ms": round(float(np.max(ages_ms)), 1),
        "frac_gt_5s": round(float(np.mean(ages_ms > 5000.0)), 3),
        "frac_gt_15s": round(float(np.mean(ages_ms > 15000.0)), 3),
    }


def _analyze_session_events(
    session: SessionData,
    prep: PreprocessedSession,
) -> List[Dict[str, Any]]:
    """Compute per-event duration, ΔP, estimated floor change, and acceleration magnitude stats."""
    rows: List[Dict[str, Any]] = []
    t_grid = prep.t_grid_ns
    for ev in session.events:
        dur_s = (ev.t_end_ns - ev.t_start_ns) / 1e9
        p_before = _slice_prs_median(prep, ev.t_start_ns - PRS_STABLE_NS, ev.t_start_ns, ev.t_start_ns)
        p_after = _slice_prs_median(prep, ev.t_end_ns, ev.t_end_ns + PRS_STABLE_NS, ev.t_end_ns + PRS_STABLE_NS)
        if p_before is None:
            p_before = _slice_prs_median(prep, ev.t_start_ns, ev.t_start_ns + 2_000_000_000, ev.t_end_ns)
        if p_after is None:
            p_after = _slice_prs_median(prep, ev.t_end_ns - 2_000_000_000, ev.t_end_ns, ev.t_end_ns)
        delta_p = (p_after - p_before) if (p_before is not None and p_after is not None) else None
        est_floors = (delta_p / DEFAULT_HPA_PER_FLOOR) if delta_p is not None else None

        mask = (t_grid >= ev.t_start_ns) & (t_grid <= ev.t_end_ns)
        acc_sl = prep.acc[mask] if len(t_grid) > 0 else np.empty((0, 3))
        fin_acc = np.all(np.isfinite(acc_sl), axis=1) if len(acc_sl) > 0 else np.array([], dtype=bool)
        if np.any(fin_acc):
            acc_mag = np.linalg.norm(acc_sl[fin_acc], axis=1)
            acc_mag_std = float(np.std(acc_mag))
            acc_mag_max = float(np.max(acc_mag))
        else:
            acc_mag_std = None
            acc_mag_max = None

        az_sl = prep.a_z_world[mask] if len(t_grid) > 0 else np.array([])
        fin_az = np.isfinite(az_sl)
        az_dyn_std = float(np.std(az_sl[fin_az] - GRAVITY_STD)) if np.any(fin_az) else None

        rows.append({
            "session_id": session.session_id,
            "building": session.building_key,
            "event_id": ev.event_id,
            "kind": ev.kind,
            "t_start_s": round((ev.t_start_ns - session.start_elapsed_ns) / 1e9, 2),
            "t_end_s": round((ev.t_end_ns - session.start_elapsed_ns) / 1e9, 2),
            "duration_s": round(dur_s, 2),
            "from_floor": ev.from_floor,
            "to_floor": ev.to_floor,
            "from_lobby": ev.from_lobby,
            "direction": ev.direction,
            "carry": ev.carry or session.carry,
            "revision": ev.revision,
            "delta_p_hpa": round(delta_p, 4) if delta_p is not None else None,
            "est_delta_floors": round(est_floors, 2) if est_floors is not None else None,
            "acc_mag_std": round(acc_mag_std, 3) if acc_mag_std is not None else None,
            "acc_mag_max": round(acc_mag_max, 3) if acc_mag_max is not None else None,
            "az_dyn_std": round(az_dyn_std, 3) if az_dyn_std is not None else None,
        })
    return rows


def _detect_session_anomalies(
    session: SessionData,
    val_rep: Any,
    rev_counts: Dict[str, int],
    event_rows: Sequence[Dict[str, Any]],
) -> List[str]:
    """Flag data-collection anomalies requiring collector attention."""
    anomalies: List[str] = []

    if session.split_role == "dev":
        anomalies.append("split_role=dev (개발자 테스트 세션 — 연구 학습/평가에서 자동 제외됨)")
    if val_rep.errors:
        anomalies.append(f"validate_session.py FAIL ({len(val_rep.errors)} errors): " + "; ".join(val_rep.errors[:3]))
    for vw in val_rep.warnings:
        anomalies.append(f"validate_session.py WARN: {vw}")
    if session.end_status == "aborted" and not any("aborted" in a for a in anomalies):
        anomalies.append("세션이 aborted 상태로 비정상 종료됨")
    if session.quality.unit_warnings:
        anomalies.append("센서 단위 이상: " + "; ".join(session.quality.unit_warnings))

    # Sensor gaps & low Hz
    for stype, st in session.quality.sensor_stats.items():
        if st.get("gaps_over_500ms", 0) > 0:
            anomalies.append(
                f"{stype} 공백 과다: >0.5 s 공백 {st['gaps_over_500ms']}회 (최대 {st.get('max_gap_ms')} ms)"
            )
        req = 10.0 if stype == "PRS" else 100.0
        eff = st.get("effective_hz") or 0.0
        if eff < req * 0.5:
            anomalies.append(f"{stype} 실효 Hz 낮음: {eff:.1f} Hz (요청 {req:.0f} Hz)")

    # Missing labels
    if not event_rows:
        anomalies.append("라벨 누락: 활성 이벤트가 0개임")
    else:
        pos_missing_floor = sum(
            1 for r in event_rows
            if r["kind"] in POSITIVE_CLASSES and (not r["from_floor"] or not r["to_floor"])
        )
        if pos_missing_floor:
            anomalies.append(f"층 라벨 누락: 양성 탑승 중 출발/도착 층 미입력 {pos_missing_floor}건")
        if session.building_key == LOBBY_REID_BUILDING_ID:
            pos_missing_lobby = sum(
                1 for r in event_rows if r["kind"] in POSITIVE_CLASSES and not r["from_lobby"]
            )
            if pos_missing_lobby:
                anomalies.append(
                    f"로비 라벨 누락 ({LOBBY_REID_BUILDING_ID}): 양성 탑승 중 출발 로비 미입력 {pos_missing_lobby}건"
                )

    # Too short / too long events
    for r in event_rows:
        d = float(r["duration_s"])
        if d < MIN_EVENT_DURATION_S:
            anomalies.append(f"너무 짧은 이벤트: {r['event_id']} ({r['kind']}, {d:.1f} s < {MIN_EVENT_DURATION_S:.0f} s)")
        max_d = MAX_RIDE_DURATION_S if r["kind"] in POSITIVE_CLASSES else MAX_NON_RIDE_DURATION_S
        if d > max_d:
            anomalies.append(f"너무 긴 이벤트: {r['event_id']} ({r['kind']}, {d:.1f} s > {max_d:.0f} s)")

    # Excessive deleted tombstones
    del_cnt = rev_counts.get("deleted_event_ids", 0)
    tot_ids = rev_counts.get("total_event_ids", 0)
    if del_cnt >= 3 or (tot_ids > 0 and del_cnt / tot_ids > 0.30):
        anomalies.append(f"삭제 표식(kind=deleted) 다수: {del_cnt}/{tot_ids}건")

    # Missing sync beeps
    beeps = session.raw_meta.get("sync_beeps") or []
    if len(beeps) == 0:
        extra = " (주머니/가방 휴대 세션!)" if session.carry in ("pocket", "bag") else ""
        anomalies.append(f"동기음(sync_beeps) 누락{extra}")

    return anomalies


def _plot_event_pressure_and_accel(
    event_rows: Sequence[Dict[str, Any]],
    out_path: Path,
) -> Optional[str]:
    if not event_rows:
        return None
    kinds = sorted({r["kind"] for r in event_rows})
    fig, axes = plt.subplots(1, 2, figsize=(11.0, 4.4))

    # Left: |ΔP| (hPa) & estimated floors by kind
    dp_by_kind = [
        [abs(r["est_delta_floors"]) for r in event_rows if r["kind"] == k and r["est_delta_floors"] is not None]
        for k in kinds
    ]
    non_empty_k = [k for k, vals in zip(kinds, dp_by_kind) if vals]
    non_empty_v = [vals for vals in dp_by_kind if vals]
    if non_empty_v:
        axes[0].boxplot(non_empty_v, tick_labels=non_empty_k)
        axes[0].set_title("Per-Event Estimated |Delta Floors| (from dP / -0.42 hPa)")
        axes[0].set_ylabel("|Estimated Delta Floors|")
        axes[0].tick_params(axis="x", rotation=25)
        axes[0].grid(axis="y", linestyle="--", alpha=0.4)
    else:
        axes[0].set_title("Pressure delta unavailable")

    # Right: ||acc|| std by kind
    acc_by_kind = [
        [r["acc_mag_std"] for r in event_rows if r["kind"] == k and r["acc_mag_std"] is not None]
        for k in kinds
    ]
    ne_ak = [k for k, vals in zip(kinds, acc_by_kind) if vals]
    ne_av = [vals for vals in acc_by_kind if vals]
    if ne_av:
        axes[1].boxplot(ne_av, tick_labels=ne_ak)
        axes[1].set_title("Per-Event Acceleration Magnitude Std ||acc||")
        axes[1].set_ylabel("std(||acc||) (m/s^2)")
        axes[1].tick_params(axis="x", rotation=25)
        axes[1].grid(axis="y", linestyle="--", alpha=0.4)
    else:
        axes[1].set_title("Acceleration stats unavailable")

    fig.suptitle("Intake Event QC: Barometric Floor Change & Acceleration Magnitude", fontsize=11)
    fig.tight_layout()
    fig.savefig(out_path, dpi=150)
    plt.close(fig)
    return out_path.name


def _plot_sample_event_timelines(
    sessions_by_id: Dict[str, SessionData],
    prep_by_id: Dict[str, PreprocessedSession],
    event_rows: Sequence[Dict[str, Any]],
    out_path: Path,
    max_events: int = 6,
) -> Optional[str]:
    """Plot representative per-event pressure & acceleration magnitude strips."""
    if not event_rows:
        return None
    # Pick diverse kinds first (elevator, escalator, stairs, wait, pass, moving_walk, ordinary)
    picked: List[Dict[str, Any]] = []
    seen_kinds: set[str] = set()
    for r in event_rows:
        if r["kind"] not in seen_kinds:
            picked.append(r)
            seen_kinds.add(r["kind"])
            if len(picked) >= max_events:
                break
    if len(picked) < max_events:
        for r in event_rows:
            if r not in picked:
                picked.append(r)
                if len(picked) >= max_events:
                    break
    if not picked:
        return None

    fig, axes = plt.subplots(len(picked), 1, figsize=(10.5, 2.5 * len(picked)), squeeze=False)
    for idx, r in enumerate(picked):
        ax = axes[idx, 0]
        s = sessions_by_id[r["session_id"]]
        prep = prep_by_id[r["session_id"]]
        t_rel = (prep.t_grid_ns - s.start_elapsed_ns) * 1e-9
        ts, te = float(r["t_start_s"]), float(r["t_end_s"])
        pad = 6.0
        mask = (t_rel >= ts - pad) & (t_rel <= te + pad)
        if not np.any(mask):
            ax.set_title(f"{r['session_id']} {r['kind']}: no samples")
            continue
        tm = t_rel[mask]
        acc_mag = np.linalg.norm(prep.acc[mask], axis=1)
        prs = prep.prs[mask]
        prs_rel = prs - np.nanmedian(prs) if np.any(np.isfinite(prs)) else prs

        ax.plot(tm, acc_mag, color="#2563eb", linewidth=0.9, label="||acc|| (m/s^2)")
        ax.axvspan(ts, te, color="#22c55e" if r["kind"] in POSITIVE_CLASSES else "#94a3b8", alpha=0.18)
        ax.set_ylabel("||acc|| (m/s^2)", color="#2563eb", fontsize=8.5)
        ax2 = ax.twinx()
        ax2.plot(tm, prs_rel, color="#ea580c", linewidth=1.2, label="rel P (hPa)")
        ax2.set_ylabel("rel P (hPa)", color="#ea580c", fontsize=8.5)
        dp_txt = f"dP={r['delta_p_hpa']:+.3f} hPa (~{r['est_delta_floors']:+.1f} fl)" if r["delta_p_hpa"] is not None else "dP=N/A"
        ax.set_title(f"{r['session_id']} ({r['building']}) | {r['kind']} ({r['duration_s']:.1f}s) | {dp_txt}", fontsize=9.5)
        ax.grid(True, linestyle="--", alpha=0.3)

    axes[-1, 0].set_xlabel("Session elapsed time (s)")
    fig.suptitle("Representative Event Timelines: ||acc|| & Relative Pressure", fontsize=11)
    fig.tight_layout()
    fig.savefig(out_path, dpi=150)
    plt.close(fig)
    return out_path.name


def _plot_exploratory_features(
    X: np.ndarray,
    feature_names: Sequence[str],
    raw_kinds: Sequence[str],
    out_path: Path,
) -> Optional[str]:
    if len(X) == 0 or not raw_kinds:
        return None
    target_feats = [
        ("az_dyn_std", "World Vertical Accel Std (m/s^2)"),
        ("ah_world_mean", "World Horizontal Accel Mean (m/s^2)"),
        ("prs_abs_slope_8s", "|dP/dt| 8s Slope (hPa/s)"),
        ("az_dyn_energy_1_3hz", "Vertical Gait Energy 1-3 Hz"),
    ]
    name_to_col = {n: i for i, n in enumerate(feature_names)}
    avail = [(fn, lbl) for fn, lbl in target_feats if fn in name_to_col]
    if not avail:
        return None

    kinds = sorted(set(raw_kinds))
    fig, axes = plt.subplots(2, 2, figsize=(11.0, 7.2))
    flat_axes = axes.ravel()
    for ax, (fn, title) in zip(flat_axes, avail):
        col = X[:, name_to_col[fn]]
        data = []
        lbls = []
        for k in kinds:
            vals = [float(col[i]) for i, rk in enumerate(raw_kinds) if rk == k and np.isfinite(col[i])]
            if vals:
                data.append(vals)
                lbls.append(k)
        if data:
            ax.boxplot(data, tick_labels=lbls)
            ax.set_title(title, fontsize=10)
            ax.tick_params(axis="x", rotation=25)
            ax.grid(axis="y", linestyle="--", alpha=0.4)
    fig.suptitle("Exploratory Causal Feature Distributions by Raw Event Kind (No Model Fit/Eval)", fontsize=11)
    fig.tight_layout()
    fig.savefig(out_path, dpi=150)
    plt.close(fig)
    return out_path.name


_KOREAN_KIND_ALIASES: Dict[str, str] = {
    "엘리베이터": "elevator",
    "엘베": "elevator",
    "에스컬레이터": "escalator",
    "에스컬": "escalator",
    "계단": "stairs",
    "대기": "wait",
    "통과": "pass",
    "일반": "ordinary",
}


def _normalize_facility_kind(raw_kind: str) -> str:
    s = (raw_kind or "").strip()
    if not s:
        return ""  # Unlike unlabelled event windows, blank exclusions never mean ordinary.
    if s in _KOREAN_KIND_ALIASES:
        return _KOREAN_KIND_ALIASES[s]
    return normalize_raw_kind(s)


def _normalize_unavailable_facilities(
    raw_map: Optional[Dict[str, Sequence[str]]],
    sessions_meta: Sequence[Dict[str, Any]],
) -> Dict[str, set[str]]:
    """Merge CLI/API `--no-facility` overrides with optional per-session `unavailable_facilities` metadata."""
    merged: Dict[str, set[str]] = defaultdict(set)
    if raw_map:
        for raw_bldg, kinds in raw_map.items():
            bkey = normalize_building_key(raw_bldg, raw_bldg)
            for k in kinds:
                nk = _normalize_facility_kind(str(k))
                if nk in ROUTE_ALL_KINDS:
                    merged[bkey].add(nk)
    for item in sessions_meta:
        bkey = item["building_key"]
        meta = item.get("raw_meta") or {}
        if not isinstance(meta, dict):
            continue
        raw_list = meta.get("unavailable_facilities") or meta.get("no_facilities") or []
        if isinstance(raw_list, str):
            raw_list = [x.strip() for x in raw_list.split(",") if x.strip()]
        if isinstance(raw_list, list):
            for k in raw_list:
                nk = _normalize_facility_kind(str(k))
                if nk in ROUTE_ALL_KINDS:
                    merged[bkey].add(nk)
    return dict(merged)


def _parse_no_facility_cli(entries: Optional[Sequence[str]]) -> Dict[str, List[str]]:
    out: Dict[str, List[str]] = defaultdict(list)
    for entry in entries or ():
        if ":" not in entry:
            raise ValueError(f"--no-facility must be formatted as '<building>:<kind>' (got {entry!r})")
        b_raw, k_raw = (part.strip() for part in entry.split(":", 1))
        # CLI exclusions must name a route alias without an additional location qualifier.
        station = BUILDING_ALIASES.get(b_raw.lower().replace(" ", "_").replace("-", "_"))
        if station not in ACTIVE_BUILDING_IDS:
            raise ValueError(f"--no-facility unknown station {b_raw!r}, expected one of {', '.join(ACTIVE_BUILDING_IDS)}")
        kind = _normalize_facility_kind(k_raw)
        if kind not in ROUTE_ALL_KINDS:
            raise ValueError(f"--no-facility unknown kind {k_raw!r}, expected one of {', '.join(ROUTE_ALL_KINDS)}")
        out[station].append(kind)
    return dict(out)


def _lobby_progress(sessions: Sequence[SessionData]) -> Dict[str, Any]:
    """Match button requests (including denied scans) to the next ride within the same session."""
    counts: Counter[Tuple[str, str]] = Counter()
    marked: Counter[Tuple[str, str]] = Counter()
    floor_labels: Dict[str, str] = {}
    # Preserve the existing name-only totals for consumers of intake_summary.json.
    by_name: Counter[str] = Counter()
    marked_by_name: Counter[str] = Counter()
    total = missing_name = missing_floor = missing_mark = 0
    for session in sessions:
        marks = [s.t_request_ns for s in session.scans
                 if s.source == "lobby_mark" and s.t_request_ns is not None]
        # The loader returns active events in time order. Intervening rides, including
        # escalators, consume prior marks. Waiting at the lobby does not.
        previous_end = session.start_elapsed_ns
        for ride in session.events:
            if ride.target_class not in POSITIVE_CLASSES:
                continue
            if ride.kind == "elevator":
                total += 1
                has_mark = any(previous_end <= t <= ride.t_start_ns for t in marks)
                if not has_mark:
                    missing_mark += 1
                floor_key = canonical_floor_key(ride.from_floor)
                if floor_key is None:
                    missing_floor += 1
                if ride.from_lobby:
                    by_name[ride.from_lobby] += 1
                    if has_mark:
                        marked_by_name[ride.from_lobby] += 1
                else:
                    missing_name += 1
                if floor_key is not None and ride.from_lobby:
                    floor_labels.setdefault(floor_key, ride.from_floor)
                    key = (floor_key, ride.from_lobby)
                    counts[key] += 1
                    if has_mark:
                        marked[key] += 1
            previous_end = max(previous_end, ride.t_end_ns)
    qualified = sum(n >= LOBBY_REID_MIN_RIDES_PER_LOBBY for n in marked.values())
    return {
        "building_id": LOBBY_REID_BUILDING_ID,
        "target_min_distinct_lobbies": LOBBY_REID_MIN_DISTINCT_LOBBIES,
        "target_min_rides_per_lobby": LOBBY_REID_MIN_RIDES_PER_LOBBY,
        "n_elevator_rides": total,
        "n_distinct_lobbies": len(counts),
        "n_lobbies_meeting_min_rides": sum(n >= LOBBY_REID_MIN_RIDES_PER_LOBBY for n in counts.values()),
        "n_lobbies_meeting_marked_min": qualified,
        "missing_from_lobby_count": missing_name,
        "missing_from_floor_count": missing_floor,
        "missing_lobby_mark_count": missing_mark,
        "rides_by_lobby": dict(sorted(by_name.items())),
        "marked_rides_by_lobby": {name: marked_by_name[name] for name in sorted(by_name)},
        "by_floor_and_lobby": [
            {
                "floor_key": floor, "floor": floor_labels[floor], "lobby": name,
                "rides": count, "marked_rides": marked[(floor, name)],
            }
            for (floor, name), count in sorted(counts.items())
        ],
        "ready": qualified >= LOBBY_REID_MIN_DISTINCT_LOBBIES,
    }


def _compute_route_progress(
    research_sessions: Sequence[SessionData],
    all_event_rows: Sequence[Dict[str, Any]],
    locked_external_refs: Sequence[SessionRef],
    unavailable_facilities: Optional[Dict[str, Sequence[str]]] = None,
) -> Dict[str, Any]:
    """Compute per-station progress vs ROUTE_2026-12-13 targets (kind × carry mode).

    Strictly preserves the external test lock: locked `ganseok_stn` sessions are never
    opened beyond `session.json` metadata (event counts remain `None` / locked).
    """
    meta_sources = [
        {"building_key": s.building_key, "raw_meta": s.raw_meta} for s in research_sessions
    ] + [
        {"building_key": r.building_key, "raw_meta": r.raw_meta} for r in locked_external_refs
    ]
    no_fac_by_bldg = _normalize_unavailable_facilities(unavailable_facilities, meta_sources)

    sessions_by_bldg: Dict[str, List[SessionData]] = defaultdict(list)
    for s in research_sessions:
        sessions_by_bldg[s.building_key].append(s)

    locked_by_bldg: Dict[str, List[SessionRef]] = defaultdict(list)
    for r in locked_external_refs:
        locked_by_bldg[r.building_key].append(r)

    events_by_bldg: Dict[str, List[Dict[str, Any]]] = defaultdict(list)
    for ev in all_event_rows:
        events_by_bldg[ev["building"]].append(ev)

    stations_out: Dict[str, Dict[str, Any]] = {}
    for spec in ACTIVE_ROUTE_BUILDINGS:
        bkey = spec.building_id
        no_fac_set = no_fac_by_bldg.get(bkey, set())
        if spec.is_external_test:
            lrefs = locked_by_bldg.get(bkey, [])
            sess_carry = Counter()
            for r in lrefs:
                c = str(r.raw_meta.get("carry") or "").strip().lower()
                sess_carry[c if c in CARRY_MODES else "other"] += 1
            kinds_locked: Dict[str, Dict[str, Any]] = {}
            for k in ROUTE_COUNT_KINDS:
                kinds_locked[k] = {
                    "target": int(spec.targets.get(k, 0)),
                    "actual": None,
                    "no_facility": k in no_fac_set,
                    "locked": True,
                }
            kinds_locked["ordinary"] = {
                "target_min": int(spec.targets.get("ordinary_min", 0)),
                "actual_min": None,
                "no_facility": "ordinary" in no_fac_set,
                "locked": True,
            }
            stations_out[bkey] = {
                "building_id": bkey,
                "display_name": spec.display_name,
                "short_name": spec.short_name,
                "default_split_role": spec.default_split_role,
                "locked": True,
                "n_sessions": len(lrefs),
                "effective_role_counts": dict(Counter(r.split_role for r in lrefs)),
                "session_carry_counts": {c: int(sess_carry.get(c, 0)) for c in (*CARRY_MODES, "other")},
                "kinds": kinds_locked,
                "target_notes": dict(spec.target_notes),
                "role_note": spec.role_note,
                "h1_min_per_positive_class": 5,
            }
            continue

        b_sessions = sessions_by_bldg.get(bkey, [])
        b_events = events_by_bldg.get(bkey, [])
        role_counts = Counter(s.split_role for s in b_sessions)
        kinds_info: Dict[str, Dict[str, Any]] = {}
        all_targets_met = role_counts[spec.default_split_role] > 0
        # The export has no reliable mall/station indicator. Free-form lobby labels
        # and floor differences alone cannot establish the preregistered breakdown.
        unverified_subtargets = {
            kind: note for kind, note in spec.target_notes.items() if kind not in no_fac_set
        }

        for k in ROUTE_COUNT_KINDS:
            target = int(spec.targets.get(k, 0))
            is_no_fac = k in no_fac_set
            k_evs = [r for r in b_events if r["kind"] == k]
            actual = len(k_evs)
            carry_counts = Counter()
            for r in k_evs:
                c = str(r.get("carry") or "").strip().lower()
                carry_counts[c if c in CARRY_MODES else "other"] += 1
            carry_dict = {c: int(carry_counts.get(c, 0)) for c in (*CARRY_MODES, "other")}
            max_share: Optional[float] = None
            dominant_carry: Optional[str] = None
            balanced: Optional[bool] = None
            if actual > 0 and not is_no_fac:
                top_c, top_n = max(carry_dict.items(), key=lambda kv: kv[1])
                max_share = round(top_n / actual, 3)
                dominant_carry = top_c
                balanced = (top_n / actual) <= 0.5 + 1e-9
            if not is_no_fac and target > 0 and (actual < target or not balanced):
                all_targets_met = False
            kinds_info[k] = {
                "target": target,
                "actual": actual,
                "no_facility": is_no_fac,
                "locked": False,
                "carry_counts": carry_dict,
                "max_carry_share": max_share,
                "dominant_carry": dominant_carry,
                "carry_balanced": balanced,
                "note": spec.target_notes.get(k, ""),
            }

        # Ordinary duration (minutes)
        ord_target_min = int(spec.targets.get("ordinary_min", 0))
        ord_no_fac = "ordinary" in no_fac_set
        ord_evs = [r for r in b_events if r["kind"] == "ordinary"]
        ord_sec_total = sum(float(r["duration_s"]) for r in ord_evs)
        ord_min_total = round(ord_sec_total / 60.0, 2)
        ord_carry_sec: Dict[str, float] = {c: 0.0 for c in (*CARRY_MODES, "other")}
        for r in ord_evs:
            c = str(r.get("carry") or "").strip().lower()
            ord_carry_sec[c if c in CARRY_MODES else "other"] += float(r["duration_s"])
        ord_carry_min = {c: round(v / 60.0, 2) for c, v in ord_carry_sec.items()}
        ord_max_share: Optional[float] = None
        ord_dom: Optional[str] = None
        ord_bal: Optional[bool] = None
        if ord_sec_total > 0.0 and not ord_no_fac:
            top_c, top_s = max(ord_carry_sec.items(), key=lambda kv: kv[1])
            ord_max_share = round(top_s / ord_sec_total, 3)
            ord_dom = top_c
            ord_bal = (top_s / ord_sec_total) <= 0.5 + 1e-9
        if not ord_no_fac and ord_target_min > 0 and (ord_sec_total < ord_target_min * 60 or not ord_bal):
            all_targets_met = False
        kinds_info["ordinary"] = {
            "target_min": ord_target_min,
            "actual_min": ord_min_total,
            "n_events": len(ord_evs),
            "no_facility": ord_no_fac,
            "locked": False,
            "carry_minutes": ord_carry_min,
            "max_carry_share": ord_max_share,
            "dominant_carry": ord_dom,
            "carry_balanced": ord_bal,
        }

        stations_out[bkey] = {
            "building_id": bkey,
            "display_name": spec.display_name,
            "short_name": spec.short_name,
            "default_split_role": spec.default_split_role,
            "locked": False,
            "n_sessions": len(b_sessions),
            "effective_role_counts": dict(role_counts),
            "unverified_subtargets": unverified_subtargets,
            "kinds": kinds_info,
            "target_notes": dict(spec.target_notes),
            "role_note": spec.role_note,
            "all_targets_met": all_targets_met and not unverified_subtargets,
        }

    lobby_reid_progress = _lobby_progress(sessions_by_bldg[LOBBY_REID_BUILDING_ID])
    reid_station = stations_out[LOBBY_REID_BUILDING_ID]
    if not reid_station["kinds"]["elevator"]["no_facility"] and not lobby_reid_progress["ready"]:
        reid_station["all_targets_met"] = False

    return {
        "route_id": "ROUTE_2026-12-13",
        "stations": stations_out,
        "lobby_reid_progress": lobby_reid_progress,
    }


def _render_route_progress_markdown(route_progress: Dict[str, Any]) -> List[str]:
    """Render Markdown tables for per-station goal progress and kind × carry balance."""
    lines: List[str] = []
    lines.append("## 2. 역별 수집 목표 대비 진행률 (ROUTE 2026-12-13 · 수단 × 휴대방식)")
    lines.append(
        "- 기준: 경인선 4개 역(`bupyeong_stn` 학습·로비 재식별, `dongam_stn` 학습, "
        "`baegun_stn` 검증, `ganseok_stn` 외부 시험 잠금). "
        "`--no-facility <역>:<수단>` 또는 `session.json` `unavailable_facilities`로 **시설 없음** 항목을 목표에서 제외할 수 있습니다."
    )
    lines.append("")
    lines.append("### 2.1 역별 목표 대비 진행 현황 (수단별)")
    lines.append("수단별 수량과 시간은 역 전체 합계입니다. 실제 역할별 세션 수는 분할 적용 후의 배정을 나타냅니다.")
    lines.append("")
    lines.append("| Station | 기본 역할 | 실제 역할별 세션 수 | Sessions | Elevator | Escalator | Stairs | Wait | Pass | Ordinary (min) | Status |")
    lines.append("|---|---|---|---:|---|---|---|---|---|---|---|")

    stations = route_progress["stations"]
    for spec in ACTIVE_ROUTE_BUILDINGS:
        st = stations[spec.building_id]
        kinds = st["kinds"]
        counts = st["effective_role_counts"]
        observed = ", ".join(
            f"`{role}` {counts.get(role, 0)}" for role in VALID_SPLIT_ROLES
            if role == spec.default_split_role or role in counts
        )
        prefix = f"| `{spec.building_id}` ({spec.short_name}) | `{spec.default_split_role}` | {observed} | {st['n_sessions']} | "
        if st["locked"]:
            def _locked_cell(k: str) -> str:
                info = kinds[k]
                if info["no_facility"]:
                    return "시설 없음 (제외)"
                t = info["target_min"] if k == "ordinary" else info["target"]
                unit = "분" if k == "ordinary" else ""
                return f"잠금 / {t}{unit}"

            status_str = "잠금 유지 (EV·ES 각 5회 미만 시 미확정)"
            lines.append(
                f"{prefix}"
                f"{_locked_cell('elevator')} | {_locked_cell('escalator')} | {_locked_cell('stairs')} | "
                f"{_locked_cell('wait')} | {_locked_cell('pass')} | {_locked_cell('ordinary')} | {status_str} |"
            )
            continue

        def _cell(k: str) -> str:
            info = kinds[k]
            if info["no_facility"]:
                return "시설 없음 (제외)"
            if k == "ordinary":
                act_m = info["actual_min"]
                tgt_m = info["target_min"]
                return f"{act_m:.1f} / {tgt_m}분"
            act = info["actual"]
            tgt = info["target"]
            note = f" ({st['unverified_subtargets'][k]} 미확인)" if k in st["unverified_subtargets"] else ""
            if tgt == 0:
                return f"{act} / 0"
            return f"{act} / {tgt}{note}"

        status_str = "목표 충족" if st["all_targets_met"] else "수집 진행 중"
        if st["unverified_subtargets"]:
            status_str += " · 세부 목표 별도 확인 필요"
        if st["n_sessions"] and not counts.get(spec.default_split_role):
            status_str += " · 기본 역할 세션 없음"
        lines.append(
            f"{prefix}"
            f"{_cell('elevator')} | {_cell('escalator')} | {_cell('stairs')} | "
            f"{_cell('wait')} | {_cell('pass')} | {_cell('ordinary')} | {status_str} |"
        )
    lines.append("")

    # Table 2.2: Kind × Carry mode matrix
    lines.append("### 2.2 역별 수단 × 휴대방식 균형 점검 (각 수단에서 단일 방식 50% 이하 목표)")
    lines.append("| Station | Kind | Target | Total | hand_view | hand_swing | pocket | bag | Other/Blank | Balance (≤50%) |")
    lines.append("|---|---|---|---:|---:|---:|---:|---:|---:|---|")
    for spec in ACTIVE_ROUTE_BUILDINGS:
        st = stations[spec.building_id]
        if st["locked"]:
            sc = st["session_carry_counts"]
            lines.append(
                f"| `{spec.building_id}` ({spec.short_name}) | *(잠금 · 세션 메타)* | EV8·ES8 | {st['n_sessions']}세션 | "
                f"{sc['hand_view']} | {sc['hand_swing']} | {sc['pocket']} | {sc['bag']} | {sc['other']} | "
                "잠금 유지 (이벤트 미열람) |"
            )
            continue
        kinds = st["kinds"]
        for k in ROUTE_ALL_KINDS:
            info = kinds[k]
            if info["no_facility"]:
                lines.append(
                    f"| `{spec.building_id}` ({spec.short_name}) | `{k}` | 시설 없음 | - | - | - | - | - | - | 목표 제외 |"
                )
                continue
            if k == "ordinary":
                tgt_s = f"{info['target_min']}분"
                tot_v = info["actual_min"]
                if info["target_min"] == 0 and tot_v == 0:
                    continue
                cm = info["carry_minutes"]
                if tot_v == 0:
                    bal_s = "미수집"
                elif info["carry_balanced"] is None:
                    bal_s = f"단일({info['n_events']}건)"
                elif info["carry_balanced"]:
                    bal_s = f"OK (최대 {info['max_carry_share']*100:.0f}%)"
                else:
                    bal_s = f"**편중** (`{info['dominant_carry']}` {info['max_carry_share']*100:.0f}% > 50%)"
                lines.append(
                    f"| `{spec.building_id}` ({spec.short_name}) | `{k}` (분) | {tgt_s} | {tot_v:.1f} | "
                    f"{cm['hand_view']:.1f} | {cm['hand_swing']:.1f} | {cm['pocket']:.1f} | {cm['bag']:.1f} | "
                    f"{cm['other']:.1f} | {bal_s} |"
                )
            else:
                tgt = info["target"]
                tot = info["actual"]
                if tgt == 0 and tot == 0:
                    continue
                cc = info["carry_counts"]
                if tot == 0:
                    bal_s = "미수집"
                elif info["carry_balanced"] is None:
                    bal_s = "단일(1건)"
                elif info["carry_balanced"]:
                    bal_s = f"OK (최대 {info['max_carry_share']*100:.0f}%)"
                else:
                    bal_s = f"**편중** (`{info['dominant_carry']}` {info['max_carry_share']*100:.0f}% > 50%)"
                lines.append(
                    f"| `{spec.building_id}` ({spec.short_name}) | `{k}` | {tgt} | {tot} | "
                    f"{cc['hand_view']} | {cc['hand_swing']} | {cc['pocket']} | {cc['bag']} | {cc['other']} | {bal_s} |"
                )
    lines.append("")

    # Lobby re-ID readiness bullet
    lp = route_progress["lobby_reid_progress"]
    lobby_detail = ", ".join(
        f"`{r['floor']} / {r['lobby']}` {r['marked_rides']}/{r['rides']}회"
        for r in lp["by_floor_and_lobby"]
    ) or "없음"
    marked = lp["n_elevator_rides"] - lp["missing_lobby_mark_count"]
    ready_str = "충족" if lp["ready"] else "미충족"
    lines.append(
        f"- **로비 재식별 준비도 (`{lp['building_id']}`)**: **{ready_str}** — "
        f"서로 다른 엘리베이터 승강장 {lp['n_distinct_lobbies']}곳 "
        f"(로비 도착 버튼 기록 {marked}/{lp['n_elevator_rides']}회, "
        f"기록이 있는 탑승 {lp['target_min_rides_per_lobby']}회 이상인 승강장 "
        f"{lp['n_lobbies_meeting_marked_min']}/{lp['target_min_distinct_lobbies']}곳, "
        f"출발층·로비별 기록/탑승 {lobby_detail}, 출발층 미입력 {lp['missing_from_floor_count']}건, "
        f"로비 미입력 {lp['missing_from_lobby_count']}건)"
    )
    lines.append("")
    return lines


def run_intake(
    raw_dir: Path | str,
    out_dir: Path | str,
    unavailable_facilities: Optional[Dict[str, Sequence[str]]] = None,
) -> Dict[str, Any]:
    """Run data quality intake & train-only exploratory inspection on collected session ZIPs/folders.

    External test building B (`ganseok_stn`) is ALWAYS kept metadata-only (locked) in intake;
    never opens B CSV payloads before model freeze.
    """
    out_path = Path(out_dir)
    out_path.mkdir(parents=True, exist_ok=True)
    fig_dir = out_path / "figures"
    fig_dir.mkdir(parents=True, exist_ok=True)

    validator = _load_validator_module()
    refs, discovery_errors, duplicate_sessions = discover_sessions_with_diagnostics(raw_dir)
    if not refs and not discovery_errors:
        raise ValueError(f"No sessions found in {raw_dir}")

    # Isolate building/split conflicts (e.g. ganseok_stn marked as train) as metadata-only FAILs
    # so healthy sibling sessions still get QC reports while conflicting payloads remain unopened.
    split_conflict_rows: List[Dict[str, Any]] = []
    valid_refs: List[SessionRef] = []
    for ref in refs:
        raw_role = (ref.split_role or "").strip().lower()
        conflict_msg: Optional[str] = None
        if ref.building_key in EXTERNAL_TEST_BUILDINGS and raw_role in VALID_SPLIT_ROLES and raw_role != "test_external":
            conflict_msg = (
                f"건물/분할 충돌: 외부 시험 건물({ref.building_key})에 split_role={raw_role!r} 지정됨 "
                "(잠금 보호를 위해 페이로드를 열지 않음)"
            )
        elif raw_role == "test_external" and ref.building_key not in EXTERNAL_TEST_BUILDINGS:
            conflict_msg = (
                f"건물/분할 충돌: 비외부 건물({ref.building_key})에 split_role='test_external' 지정됨 "
                "(페이로드를 열지 않음)"
            )
        if conflict_msg is not None:
            split_conflict_rows.append({
                "session_id": ref.session_id,
                "source_file": ref.source_path.name,
                "building": ref.building_key,
                "split_role": raw_role or "conflict",
                "carry": str(ref.raw_meta.get("carry") or ""),
                "start_kst": ref.start_kst,
                "duration_s": 0.0,
                "end_status": "split_conflict",
                "is_synthetic": ref.is_synthetic,
                "validator_pass": False,
                "validator_errors": [conflict_msg],
                "validator_warnings": [],
                "sensor_stats": {},
                "wifi_age": {"rows": 0, "scans": 0, "age_median_ms": None, "age_p95_ms": None, "age_max_ms": None, "frac_gt_5s": None, "frac_gt_15s": None},
                "event_revisions": {"total_event_ids": 0, "active_event_ids": 0, "deleted_event_ids": 0, "total_rows": 0},
                "event_kind_counts": {},
                "event_kind_durations_s": {},
                "anomalies": [conflict_msg],
            })
        else:
            valid_refs.append(ref)

    if valid_refs:
        assign_splits(valid_refs)

    locked_external_refs: List[SessionRef] = []
    active_refs: List[SessionRef] = []
    for ref in valid_refs:
        if ref.split_role == "test_external" or ref.building_key in EXTERNAL_TEST_BUILDINGS:
            locked_external_refs.append(ref)
        else:
            active_refs.append(ref)

    session_summaries: List[Dict[str, Any]] = list(split_conflict_rows)
    all_event_rows: List[Dict[str, Any]] = []
    sessions_by_id: Dict[str, SessionData] = {}
    prep_by_id: Dict[str, PreprocessedSession] = {}
    research_sessions: List[SessionData] = []
    non_research_dev_ids: List[str] = []

    # Record unreadable/truncated inputs discovered during metadata scan as isolated FAIL rows
    for derr in discovery_errors:
        src = derr["source_path"]
        err_msg = derr["error"]
        session_summaries.append({
            "session_id": Path(src).name,
            "source_file": src,
            "building": "unknown",
            "split_role": "unreadable",
            "carry": "",
            "start_kst": "",
            "duration_s": 0.0,
            "end_status": "discovery_error",
            "is_synthetic": False,
            "validator_pass": False,
            "validator_errors": [err_msg],
            "validator_warnings": [],
            "sensor_stats": {},
            "wifi_age": {"rows": 0, "scans": 0, "age_median_ms": None, "age_p95_ms": None, "age_max_ms": None, "frac_gt_5s": None, "frac_gt_15s": None},
            "event_revisions": {"total_event_ids": 0, "active_event_ids": 0, "deleted_event_ids": 0, "total_rows": 0},
            "event_kind_counts": {},
            "event_kind_durations_s": {},
            "anomalies": [f"입력 읽기 실패 ({src}): {err_msg}"],
        })

    for ref in active_refs:
        val_errors: List[str] = []
        val_warnings: List[str] = []
        rev_counts = {"total_event_ids": 0, "active_event_ids": 0, "deleted_event_ids": 0, "total_rows": 0}
        try:
            raw_files = _read_raw_files_for_ref(ref)
            val_rep = validator.validate_session(raw_files, f"{ref.source_path.name}:{ref.session_id}")
            val_errors = list(val_rep.errors)
            val_warnings = list(val_rep.warnings)
            rev_counts = _count_event_revisions_and_deleted(raw_files.get("events.csv", ""))
            sess = load_session_ref(ref)
            prep = preprocess_session(sess)
        except Exception as exc:  # isolate unreadable UTF-8 / corrupt CSV / truncated ZIP per session
            dup_notes = []
            if ref.session_id in duplicate_sessions:
                dup_notes.append(f"중복 내보내기 감지: {duplicate_sessions[ref.session_id]}")
            session_summaries.append({
                "session_id": ref.session_id,
                "source_file": ref.source_path.name,
                "building": ref.building_key,
                "split_role": ref.split_role,
                "carry": str(ref.raw_meta.get("carry") or ""),
                "start_kst": ref.start_kst,
                "duration_s": 0.0,
                "end_status": str(ref.raw_meta.get("end_status") or "load_error"),
                "is_synthetic": ref.is_synthetic,
                "validator_pass": False,
                "validator_errors": val_errors or [f"{type(exc).__name__}: {exc}"],
                "validator_warnings": val_warnings,
                "sensor_stats": {},
                "wifi_age": {"rows": 0, "scans": 0, "age_median_ms": None, "age_p95_ms": None, "age_max_ms": None, "frac_gt_5s": None, "frac_gt_15s": None},
                "event_revisions": rev_counts,
                "event_kind_counts": {},
                "event_kind_durations_s": {},
                "anomalies": [f"세션 로드/디코딩 실패: {type(exc).__name__}: {exc}"] + [f"validate_session.py WARN: {w}" for w in val_warnings] + dup_notes,
            })
            continue
        sessions_by_id[sess.session_id] = sess
        prep_by_id[sess.session_id] = prep

        ev_rows = _analyze_session_events(sess, prep)
        wifi_dist = _compute_wifi_age_distribution(sess)
        anomalies = _detect_session_anomalies(sess, val_rep, rev_counts, ev_rows)
        if sess.session_id in duplicate_sessions:
            anomalies.insert(
                0,
                f"중복 세션 내보내기 감지 ({len(duplicate_sessions[sess.session_id])}건) — 오래된 ZIP을 정리하세요: "
                + ", ".join(duplicate_sessions[sess.session_id]),
            )

        kind_counts = Counter(r["kind"] for r in ev_rows)
        kind_dur_s: Dict[str, float] = defaultdict(float)
        for r in ev_rows:
            kind_dur_s[r["kind"]] += float(r["duration_s"])

        dur_total_s = max(0.0, (sess.end_elapsed_ns - sess.start_elapsed_ns) / 1e9)
        session_summaries.append({
            "session_id": sess.session_id,
            "source_file": ref.source_path.name,
            "building": sess.building_key,
            "split_role": sess.split_role,
            "carry": sess.carry,
            "start_kst": sess.start_kst,
            "duration_s": round(dur_total_s, 1),
            "end_status": sess.end_status,
            "is_synthetic": sess.is_synthetic,
            "validator_pass": len(val_rep.errors) == 0,
            "validator_errors": list(val_rep.errors),
            "validator_warnings": list(val_rep.warnings),
            "sensor_stats": sess.quality.sensor_stats,
            "wifi_age": wifi_dist,
            "event_revisions": rev_counts,
            "event_kind_counts": dict(kind_counts),
            "event_kind_durations_s": {k: round(v, 1) for k, v in kind_dur_s.items()},
            "anomalies": anomalies,
        })

        if sess.split_role == "dev":
            non_research_dev_ids.append(sess.session_id)
        else:
            research_sessions.append(sess)
            all_event_rows.extend(ev_rows)

    # Determine exploratory-only mode (when only train research sessions exist — no val/test splits!)
    research_roles = sorted({s.split_role for s in research_sessions if s.split_role})
    exploratory_train_only = bool(research_roles) and set(research_roles).issubset({"train"})

    # Exploratory causal feature distributions STRICTLY from `split_role == "train"` sessions
    # (never pooling val/test_internal labels into exploratory feature distributions!)
    train_research_sessions = [s for s in research_sessions if s.split_role == "train"]
    full_cfg = FeatureConfig("full", use_gravity=True, use_pressure=True, use_context_8s=True)
    train_windows = []
    for s in train_research_sessions:
        train_windows.extend(build_session_windows(s, prep_by_id[s.session_id]))
    X_exp, feat_names = extract_feature_matrix(prep_by_id, train_windows, full_cfg)
    raw_kinds = [w.raw_kind for w in train_windows]

    # Exploratory feature summary stats by raw_kind (train split only)
    key_feats = ["az_dyn_std", "ah_world_mean", "prs_abs_slope_8s", "az_dyn_energy_1_3hz"]
    feat_summary_by_kind: Dict[str, Dict[str, Optional[float]]] = {}
    if len(X_exp) > 0:
        n2i = {n: i for i, n in enumerate(feat_names)}
        for k in sorted(set(raw_kinds)):
            idxs = [i for i, rk in enumerate(raw_kinds) if rk == k]
            row_stats: Dict[str, Optional[float]] = {"n_windows": len(idxs)}
            for fn in key_feats:
                vals = X_exp[idxs, n2i[fn]]
                fin = vals[np.isfinite(vals)]
                row_stats[f"{fn}_med"] = round(float(np.median(fin)), 4) if len(fin) > 0 else None
            feat_summary_by_kind[k] = row_stats

    fig_overview = _plot_event_pressure_and_accel(all_event_rows, fig_dir / "intake_pressure_accel_summary.png")
    fig_timelines = _plot_sample_event_timelines(sessions_by_id, prep_by_id, all_event_rows, fig_dir / "intake_event_signals.png")
    fig_features = _plot_exploratory_features(X_exp, feat_names, raw_kinds, fig_dir / "intake_exploratory_features.png")

    route_progress = _compute_route_progress(
        research_sessions=research_sessions,
        all_event_rows=all_event_rows,
        locked_external_refs=locked_external_refs,
        unavailable_facilities=unavailable_facilities,
    )

    is_synthetic = any(r.is_synthetic for r in refs)
    summary: Dict[str, Any] = {
        "is_synthetic_run": is_synthetic,
        "exploratory_train_only": exploratory_train_only,
        "research_roles_present": research_roles,
        "external_b_locked_count": len(locked_external_refs),
        "external_b_locked_sessions": [r.session_id for r in locked_external_refs],
        "dev_sessions_excluded": non_research_dev_ids,
        "discovery_errors": discovery_errors,
        "duplicate_sessions": duplicate_sessions,
        "n_sessions_inspected": len(session_summaries),
        "n_events_total": len(all_event_rows),
        "n_train_sessions_exploratory": len(train_research_sessions),
        "n_windows_exploratory": len(train_windows),
        "route_progress": route_progress,
        "sessions": session_summaries,
        "events": all_event_rows,
        "exploratory_feature_summary": feat_summary_by_kind,
    }
    (out_path / "intake_summary.json").write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8")

    # Write Markdown data quality report
    lines: List[str] = []
    lines.append("# 길트임(Gil-Teuim) 수집 데이터 품질 및 탐색 리포트")
    lines.append("")
    if is_synthetic:
        lines.append(
            "> **주의 (합성 데이터 검증 결과)**: 합성(Synthetic) 세션이 포함되어 있습니다. "
            "**실제 연구 데이터가 아닌 파이프라인 검증 출력입니다.**"
        )
        lines.append("")

    if exploratory_train_only:
        lines.append(
            "> **탐색용(Exploratory) 모드**: 현재 `train` 분할 데이터만 존재(`val`/`test` 없음)하므로 "
            "**모델 학습·성능 평가는 수행하지 않고**, 데이터 품질 검증과 특징 분포 탐색만 출력합니다."
        )
        lines.append("")

    if locked_external_refs:
        locked_ids = ", ".join(f"`{r.session_id}`" for r in locked_external_refs)
        ext_label = ", ".join(sorted(EXTERNAL_TEST_BUILDINGS))
        lines.append(
            f"> **외부 시험 건물 B(`{ext_label}`) 잠금 유지**: {len(locked_external_refs)}개 세션({locked_ids})은 "
            "모델 동결 전 보호를 위해 열지 않았습니다."
        )
        lines.append("")

    lines.append("## 1. 세션 목록 및 `validate_session.py` 검증 결과")
    lines.append("| Session | Building | Split | Carry | Dur (s) | Status | Validator | Events (Active/Del) | Anomalies |")
    lines.append("|---|---|---|---|---:|---|---|---|---:|")
    for s in session_summaries:
        rc = s["event_revisions"]
        v_str = "PASS" if s["validator_pass"] else f"FAIL ({len(s['validator_errors'])})"
        lines.append(
            f"| `{s['session_id']}` | `{s['building']}` | `{s['split_role']}` | `{s['carry']}` | "
            f"{s['duration_s']:.1f} | `{s['end_status']}` | **{v_str}** | "
            f"{rc['active_event_ids']}/{rc['deleted_event_ids']} | {len(s['anomalies'])} |"
        )
    lines.append("")

    # Route target progress (kind × carry)
    lines.extend(_render_route_progress_markdown(route_progress))

    # Anomalies section
    lines.append("## 3. 이상치 및 수집 경고")
    any_anom = False
    for s in session_summaries:
        if not s["anomalies"]:
            continue
        any_anom = True
        lines.append(f"### `{s['session_id']}` (`{s['building']}` / `{s['split_role']}`)")
        for a in s["anomalies"]:
            lines.append(f"- {a}")
        lines.append("")
    if not any_anom:
        lines.append("- 감지된 이상치나 품질 경고가 없습니다.")
        lines.append("")

    # Sensor Hz & Gaps + Wi-Fi age distribution
    lines.append("## 4. 센서별 실효 Hz·공백 및 Wi-Fi 관측 나이 분포")
    lines.append("| Session | ACC Hz | GRV Hz | PRS Hz | Max Gap (ms) | Gaps > 0.5 s | Wi-Fi Rows | Age Med (ms) | Age p95 (ms) | >5 s | >15 s |")
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
    for s in session_summaries:
        st = s["sensor_stats"]
        max_gaps = [v["max_gap_ms"] for v in st.values() if v.get("max_gap_ms") is not None]
        g500 = sum(int(v.get("gaps_over_500ms", 0)) for v in st.values())
        w = s["wifi_age"]
        def _f(v: Any, d: int = 1) -> str:
            return f"{v:.{d}f}" if isinstance(v, (int, float)) else "N/A"
        def _p(v: Any) -> str:
            return f"{v*100:.1f}%" if isinstance(v, (int, float)) else "N/A"
        lines.append(
            f"| `{s['session_id']}` | {_f(st.get('ACC', {}).get('effective_hz'))} | "
            f"{_f(st.get('GRV', {}).get('effective_hz'))} | {_f(st.get('PRS', {}).get('effective_hz'))} | "
            f"{_f(max(max_gaps) if max_gaps else None)} | {g500} | {w['rows']} | "
            f"{_f(w['age_median_ms'])} | {_f(w['age_p95_ms'])} | {_p(w['frac_gt_5s'])} | {_p(w['frac_gt_15s'])} |"
        )
    lines.append("")

    # Event kind summary
    lines.append("## 5. 이벤트 종류별 개수·길이 및 기압 변화(층 추정)")
    agg_cnt: Counter[str] = Counter()
    agg_dur: Dict[str, float] = defaultdict(float)
    for r in all_event_rows:
        agg_cnt[r["kind"]] += 1
        agg_dur[r["kind"]] += float(r["duration_s"])
    lines.append("| Kind | Count | Total Duration (s) | Mean Duration (s) |")
    lines.append("|---|---:|---:|---:|")
    for k in sorted(agg_cnt):
        c = agg_cnt[k]
        d = agg_dur[k]
        lines.append(f"| `{k}` | {c} | {d:.1f} | {d / c:.1f} |")
    lines.append("")

    if fig_overview:
        lines.append(f"![Event Pressure & Accel Overview](figures/{fig_overview})")
        lines.append("")
    if fig_timelines:
        lines.append(f"![Representative Event Timelines](figures/{fig_timelines})")
        lines.append("")

    # Per-event detail table (first 50)
    if all_event_rows:
        lines.append("### 5.1 이벤트별 기압 변화량(ΔP · 추정 층 수) 및 가속도 변동")
        lines.append("| Session | Event | Kind | Dur (s) | Floors (From→To) | Lobby | ΔP (hPa) | Est ΔFloors | std(\\|\\|acc\\|\\|) |")
        lines.append("|---|---|---|---:|---|---|---:|---:|---:|")
        for r in all_event_rows[:50]:
            dp_s = f"{r['delta_p_hpa']:+.3f}" if r["delta_p_hpa"] is not None else "N/A"
            ef_s = f"{r['est_delta_floors']:+.1f}" if r["est_delta_floors"] is not None else "N/A"
            ac_s = f"{r['acc_mag_std']:.3f}" if r["acc_mag_std"] is not None else "N/A"
            fl_s = f"{r['from_floor'] or '-'}→{r['to_floor'] or '-'}"
            lines.append(
                f"| `{r['session_id']}` | `{r['event_id']}` | `{r['kind']}` | {r['duration_s']:.1f} | "
                f"{fl_s} | {r['from_lobby'] or '-'} | {dp_s} | {ef_s} | {ac_s} |"
            )
        lines.append("")

    # Exploratory causal feature distributions (strictly train split only)
    lines.append("## 6. 탐색용(Exploratory) 특징 분포 (`train` 분할 전용 · 모델 학습·평가 미수행)")
    if fig_features:
        lines.append(f"![Exploratory Feature Distributions](figures/{fig_features})")
        lines.append("")
    if feat_summary_by_kind:
        lines.append("| Raw Kind | Train Windows | med(az_dyn_std) | med(ah_world_mean) | med(|dP/dt| 8s) | med(gait_energy) |")
        lines.append("|---|---:|---:|---:|---:|---:|")
        for k, st in feat_summary_by_kind.items():
            def _f4(val: Any) -> str:
                return f"{val:.4f}" if isinstance(val, (int, float)) else "N/A"
            lines.append(
                f"| `{k}` | {st['n_windows']} | {_f4(st.get('az_dyn_std_med'))} | "
                f"{_f4(st.get('ah_world_mean_med'))} | {_f4(st.get('prs_abs_slope_8s_med'))} | "
                f"{_f4(st.get('az_dyn_energy_1_3hz_med'))} |"
            )
        lines.append("")

    report_path = out_path / "intake_report.md"
    report_path.write_text("\n".join(lines), encoding="utf-8")
    summary["report_path"] = str(report_path)
    return summary


def build_arg_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="Gil-Teuim (길트임) Data Intake, QC, and Train-Only Exploratory Report")
    p.add_argument("--raw", required=True, help="Directory of collected session ZIPs/folders (e.g. ~/GilTeuim_data/raw)")
    p.add_argument("--out", required=True, help="Output directory for intake_report.md and PNG figures")
    p.add_argument(
        "--no-facility",
        action="append",
        default=[],
        metavar="BUILDING:KIND",
        help="Mark a station's facility as absent ('시설 없음', excluded from target), e.g. baegun_stn:stairs or 백운역:계단",
    )
    return p


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    try:
        unavail = _parse_no_facility_cli(args.no_facility)
    except ValueError as exc:
        parser.error(str(exc))
    res = run_intake(raw_dir=args.raw, out_dir=args.out, unavailable_facilities=unavail)
    print(f"Intake report generated: {res['report_path']}")
    print(f"Sessions inspected: {res['n_sessions_inspected']} | Locked B: {res['external_b_locked_count']} | Exploratory train-only: {res['exploratory_train_only']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
