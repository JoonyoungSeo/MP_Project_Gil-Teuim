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

from .features import FeatureConfig, extract_feature_matrix
from .loader import discover_sessions_with_diagnostics, load_session_ref
from .preprocess import GRAVITY_STD, preprocess_session
from .reid import DEFAULT_HPA_PER_FLOOR, PRS_STABLE_NS, _slice_prs_median
from .schema import (
    EXTERNAL_TEST_BUILDINGS,
    POSITIVE_CLASSES,
    VALID_SPLIT_ROLES,
    ExternalTestLockError,
    PreprocessedSession,
    SessionData,
    SessionRef,
    assign_splits,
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
        if session.building_key == "inha_60th":
            pos_missing_lobby = sum(
                1 for r in event_rows if r["kind"] in POSITIVE_CLASSES and not r["from_lobby"]
            )
            if pos_missing_lobby:
                anomalies.append(f"로비 라벨 누락 (A1): 양성 탑승 중 출발 로비 미입력 {pos_missing_lobby}건")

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


def run_intake(
    raw_dir: Path | str,
    out_dir: Path | str,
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
        lines.append(
            f"> **외부 시험 건물 B(`ganseok_stn`) 잠금 유지**: {len(locked_external_refs)}개 세션({locked_ids})은 "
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

    # Anomalies section
    lines.append("## 2. 이상치 및 수집 경고")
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
    lines.append("## 3. 센서별 실효 Hz·공백 및 Wi-Fi 관측 나이 분포")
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
    lines.append("## 4. 이벤트 종류별 개수·길이 및 기압 변화(층 추정)")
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
        lines.append("### 4.1 이벤트별 기압 변화량(ΔP · 추정 층 수) 및 가속도 변동")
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
    lines.append("## 5. 탐색용(Exploratory) 특징 분포 (`train` 분할 전용 · 모델 학습·평가 미수행)")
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
    return p


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = build_arg_parser().parse_args(argv)
    res = run_intake(raw_dir=args.raw, out_dir=args.out)
    print(f"Intake report generated: {res['report_path']}")
    print(f"Sessions inspected: {res['n_sessions_inspected']} | Locked B: {res['external_b_locked_count']} | Exploratory train-only: {res['exploratory_train_only']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
