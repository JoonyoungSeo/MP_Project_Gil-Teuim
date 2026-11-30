"""Window-level, event-level, stairs-confusion, paired session bootstrap CI, and H1 preregistration evaluation."""

from __future__ import annotations

from collections import Counter, defaultdict
from dataclasses import dataclass
from typing import Any, Dict, List, Optional, Sequence, Tuple

import numpy as np
from sklearn.metrics import confusion_matrix, precision_recall_fscore_support

from .decoding import match_events_1to1, temporal_iou
from .schema import (
    CLASS_TO_IDX,
    IDX_TO_CLASS,
    POSITIVE_CLASSES,
    PREREG_CRITERIA,
    STAIRS_AND_DOOR_KINDS,
    TARGET_CLASSES,
    EventRecord,
    PredictedEvent,
    SessionData,
    WindowRecord,
)


def evaluate_windows(
    windows: Sequence[WindowRecord],
    y_pred: np.ndarray,
    exclude_near_boundary_2s: bool = False,
) -> Dict[str, Any]:
    """Compute window-level P/R/F1, confusion matrix, two-positive macro F1, and raw-kind breakdown."""
    if exclude_near_boundary_2s:
        keep = [i for i, w in enumerate(windows) if not w.near_boundary_2s]
        ws = [windows[i] for i in keep]
        yp = y_pred[keep] if len(keep) > 0 else np.array([], dtype=np.int64)
    else:
        ws = list(windows)
        yp = np.asarray(y_pred, dtype=np.int64)

    if not ws:
        return {
            "n_windows": 0,
            "per_class": {},
            "two_pos_macro_f1": 0.0,
            "confusion_matrix": [[0, 0, 0], [0, 0, 0], [0, 0, 0]],
            "raw_kind_confusion": {},
            "boundary_fraction": 0.0,
        }

    yt = np.array([CLASS_TO_IDX[w.target_class] for w in ws], dtype=np.int64)
    labels = list(range(len(TARGET_CLASSES)))
    prec, rec, f1, sup = precision_recall_fscore_support(
        yt, yp, labels=labels, average=None, zero_division=0.0
    )
    cm = confusion_matrix(yt, yp, labels=labels)

    per_class: Dict[str, Dict[str, Any]] = {}
    for i, cname in enumerate(TARGET_CLASSES):
        per_class[cname] = {
            "precision": float(prec[i]),
            "recall": float(rec[i]),
            "f1": float(f1[i]),
            "support": int(sup[i]),
        }

    pos_f1s = [per_class[c]["f1"] for c in POSITIVE_CLASSES]
    two_pos_f1 = float(np.mean(pos_f1s))

    # Detailed raw-kind confusion (highlights stairs, wait, pass, moving_walk, ordinary)
    raw_conf: Dict[str, Dict[str, Any]] = {}
    by_raw: Dict[str, Counter[str]] = defaultdict(Counter)
    for w, pred_idx in zip(ws, yp):
        by_raw[w.raw_kind][IDX_TO_CLASS[int(pred_idx)]] += 1
    for rkind, cnts in sorted(by_raw.items()):
        total = sum(cnts.values())
        fp_pos = cnts.get("elevator", 0) + cnts.get("escalator", 0)
        raw_conf[rkind] = {
            "total": int(total),
            "pred_neither": int(cnts.get("neither", 0)),
            "pred_elevator": int(cnts.get("elevator", 0)),
            "pred_escalator": int(cnts.get("escalator", 0)),
            "positive_rate": float(fp_pos / total) if total > 0 else 0.0,
        }

    return {
        "n_windows": len(ws),
        "per_class": per_class,
        "two_pos_macro_f1": two_pos_f1,
        "confusion_matrix": cm.tolist(),
        "raw_kind_confusion": raw_conf,
        "boundary_fraction": float(np.mean([w.is_boundary for w in ws])),
    }


def _union_duration_ns(intervals: Sequence[Tuple[int, int]]) -> int:
    """Compute union length (ns) of half-open intervals `[start, end)`."""
    valid = sorted((s, e) for s, e in intervals if e > s)
    if not valid:
        return 0
    total = 0
    cur_s, cur_e = valid[0]
    for s, e in valid[1:]:
        if s <= cur_e:
            cur_e = max(cur_e, e)
        else:
            total += cur_e - cur_s
            cur_s, cur_e = s, e
    total += cur_e - cur_s
    return total


def _session_non_ride_hours(session: SessionData, windows: Sequence[WindowRecord]) -> Tuple[float, float]:
    """Return `(total_non_ride_hours, stairs_and_door_hours)` within the evaluated window span."""
    if not windows:
        return 0.0, 0.0
    win_dur_hr = sum((w.t_end_ns - w.t_start_ns) for w in windows if w.target_class == "neither") / (3600.0 * 1e9)
    span_start = min(w.t_start_ns for w in windows)
    span_end = max(w.t_end_ns for w in windows)
    sd_intervals = [
        (max(span_start, ev.t_start_ns), min(span_end, ev.t_end_ns))
        for ev in session.events
        if ev.kind in STAIRS_AND_DOOR_KINDS
    ]
    sd_dur_hr = _union_duration_ns(sd_intervals) / (3600.0 * 1e9)
    return float(win_dur_hr), float(sd_dur_hr)


def _overlapping_raw_kinds(pe: PredictedEvent, gt_events: Sequence[EventRecord]) -> List[str]:
    kinds = []
    for ge in gt_events:
        if min(pe.t_end_ns, ge.t_end_ns) > max(pe.t_start_ns, ge.t_start_ns):
            kinds.append(ge.kind)
    return sorted(set(kinds)) if kinds else ["ordinary"]


def evaluate_events(
    sessions: Sequence[SessionData],
    windows: Sequence[WindowRecord],
    preds_by_session: Dict[str, List[PredictedEvent]],
    iou_threshold: float = 0.5,
) -> Dict[str, Any]:
    """Compute event-level 1:1 IoU>=0.5 metrics, non-ride FP/hr, latency, boundary errors, and failure cases."""
    win_by_sid: Dict[str, List[WindowRecord]] = defaultdict(list)
    for w in windows:
        win_by_sid[w.session_id].append(w)

    tp_c = Counter()
    fp_c = Counter()
    fn_c = Counter()
    gt_c = Counter()
    non_ride_hr = 0.0
    stairs_door_hr = 0.0
    stairs_door_fp = 0

    first_latencies_s: List[float] = []
    start_abs_err_s: List[float] = []
    end_abs_err_s: List[float] = []
    start_signed_err_s: List[float] = []
    end_signed_err_s: List[float] = []

    missed_cases: List[Dict[str, Any]] = []
    fp_cases: List[Dict[str, Any]] = []

    for s in sessions:
        sid = s.session_id
        nr_h, sd_h = _session_non_ride_hours(s, win_by_sid.get(sid, []))
        non_ride_hr += nr_h
        stairs_door_hr += sd_h

        gt_pos = [e for e in s.events if e.target_class in POSITIVE_CLASSES]
        for ge in gt_pos:
            gt_c[ge.target_class] += 1

        preds = preds_by_session.get(sid, [])
        matches, missed, fps = match_events_1to1(s.events, preds, iou_threshold=iou_threshold)

        for ge, pe, iou in matches:
            tp_c[ge.target_class] += 1
            # First-detection latency: time from true ride start to earliest causal decoder confirmation
            confirm_ns = pe.t_confirm_ns if pe.t_confirm_ns > 0 else pe.t_end_ns
            start_diff_s = (pe.t_start_ns - ge.t_start_ns) / 1e9
            end_diff_s = (pe.t_end_ns - ge.t_end_ns) / 1e9
            first_latencies_s.append(max(0.0, (confirm_ns - ge.t_start_ns) / 1e9))
            start_signed_err_s.append(start_diff_s)
            end_signed_err_s.append(end_diff_s)
            start_abs_err_s.append(abs(start_diff_s))
            end_abs_err_s.append(abs(end_diff_s))

        for ge in missed:
            fn_c[ge.target_class] += 1
            missed_cases.append({
                "type": "missed",
                "session_id": sid,
                "building": s.building_key,
                "event_id": ge.event_id,
                "kind": ge.target_class,
                "t_start_s": round((ge.t_start_ns - s.start_elapsed_ns) / 1e9, 2),
                "t_end_s": round((ge.t_end_ns - s.start_elapsed_ns) / 1e9, 2),
                "duration_s": round((ge.t_end_ns - ge.t_start_ns) / 1e9, 2),
                "carry": ge.carry or s.carry,
            })

        for pe in fps:
            fp_c[pe.kind] += 1
            ov_kinds = _overlapping_raw_kinds(pe, s.events)
            is_sd = any(k in STAIRS_AND_DOOR_KINDS for k in ov_kinds)
            if is_sd:
                stairs_door_fp += 1
            fp_cases.append({
                "type": "false_positive",
                "session_id": sid,
                "building": s.building_key,
                "pred_kind": pe.kind,
                "overlapping_raw_kinds": ov_kinds,
                "t_start_s": round((pe.t_start_ns - s.start_elapsed_ns) / 1e9, 2),
                "t_end_s": round((pe.t_end_ns - s.start_elapsed_ns) / 1e9, 2),
                "duration_s": round((pe.t_end_ns - pe.t_start_ns) / 1e9, 2),
                "score": round(pe.score, 3),
            })

    per_class: Dict[str, Dict[str, Any]] = {}
    for c in POSITIVE_CLASSES:
        tp, fp, fn = int(tp_c[c]), int(fp_c[c]), int(fn_c[c])
        p = tp / (tp + fp) if (tp + fp) > 0 else 0.0
        r = tp / (tp + fn) if (tp + fn) > 0 else 0.0
        f1 = (2 * p * r / (p + r)) if (p + r) > 0 else 0.0
        per_class[c] = {
            "tp": tp,
            "fp": fp,
            "fn": fn,
            "gt_total": int(gt_c[c]),
            "missed": fn,
            "precision": float(p),
            "recall": float(r),
            "f1": float(f1),
        }

    total_tp = sum(tp_c.values())
    total_fp = sum(fp_c.values())
    total_fn = sum(fn_c.values())
    overall_p = total_tp / (total_tp + total_fp) if (total_tp + total_fp) > 0 else 0.0
    overall_r = total_tp / (total_tp + total_fn) if (total_tp + total_fn) > 0 else 0.0
    overall_f1 = (2 * overall_p * overall_r / (overall_p + overall_r)) if (overall_p + overall_r) > 0 else 0.0
    macro_f1 = float(np.mean([per_class[c]["f1"] for c in POSITIVE_CLASSES]))

    fp_per_non_ride_hr = float(total_fp / non_ride_hr) if non_ride_hr > 1e-6 else None
    # Leave stairs/door FP/hr undefined (None) whenever there is no stairs/wait/pass exposure
    stairs_door_fp_hr = float(stairs_door_fp / stairs_door_hr) if stairs_door_hr > 1e-6 else None

    return {
        "per_class": per_class,
        "overall": {
            "tp": int(total_tp),
            "fp": int(total_fp),
            "fn": int(total_fn),
            "precision": float(overall_p),
            "recall": float(overall_r),
            "f1": float(overall_f1),
            "two_pos_macro_f1": macro_f1,
        },
        "non_ride_hours": float(non_ride_hr),
        "fp_per_non_ride_hr": fp_per_non_ride_hr,
        "stairs_door_hours": float(stairs_door_hr),
        "stairs_door_fp_count": int(stairs_door_fp),
        "stairs_door_fp_per_hr": stairs_door_fp_hr,
        "first_detection_latency_median_s": float(np.median(first_latencies_s)) if first_latencies_s else None,
        "first_detection_latency_mean_s": float(np.mean(first_latencies_s)) if first_latencies_s else None,
        "start_abs_error_median_s": float(np.median(start_abs_err_s)) if start_abs_err_s else None,
        "end_abs_error_median_s": float(np.median(end_abs_err_s)) if end_abs_err_s else None,
        "start_signed_error_mean_s": float(np.mean(start_signed_err_s)) if start_signed_err_s else None,
        "end_signed_error_mean_s": float(np.mean(end_signed_err_s)) if end_signed_err_s else None,
        "missed_cases": missed_cases,
        "fp_cases": fp_cases,
    }


def paired_session_bootstrap(
    sessions: Sequence[SessionData],
    windows: Sequence[WindowRecord],
    preds_a_win: np.ndarray,
    preds_b_win: np.ndarray,
    preds_a_events: Dict[str, List[PredictedEvent]],
    preds_b_events: Dict[str, List[PredictedEvent]],
    n_bootstrap: int = 2000,
    seed: int = 42,
) -> Dict[str, Any]:
    """Session-level paired bootstrap 95% CI for (model_B - model_A) differences."""
    sids = sorted({s.session_id for s in sessions})
    if not sids:
        return {
            "n_sessions": 0,
            "n_bootstrap": n_bootstrap,
            "seed": int(seed),
            "window_pos_f1_diff": {"point": 0.0, "ci_low": 0.0, "ci_high": 0.0, "excludes_zero": False},
            "event_pos_f1_diff": {"point": 0.0, "ci_low": 0.0, "ci_high": 0.0, "excludes_zero": False},
            "fp_hr_diff": {"point": None, "ci_low": None, "ci_high": None, "excludes_zero": False, "n_valid_draws": 0},
        }

    # Pre-aggregate per-session confusion counts for fast exact bootstrapping
    sess_map = {s.session_id: s for s in sessions}
    win_idx_by_sid: Dict[str, List[int]] = defaultdict(list)
    for i, w in enumerate(windows):
        win_idx_by_sid[w.session_id].append(i)

    yt_all = np.array([CLASS_TO_IDX[w.target_class] for w in windows], dtype=np.int64)
    pos_idxs = [CLASS_TO_IDX[c] for c in POSITIVE_CLASSES]

    # Per-session window TP/FP/FN for A and B
    win_counts_a = np.zeros((len(sids), 2, 3), dtype=np.int64)  # [sess, pos_cls, (tp, fp, fn)]
    win_counts_b = np.zeros((len(sids), 2, 3), dtype=np.int64)
    ev_counts_a = np.zeros((len(sids), 2, 3), dtype=np.int64)
    ev_counts_b = np.zeros((len(sids), 2, 3), dtype=np.int64)
    nr_hours = np.zeros(len(sids), dtype=np.float64)

    for si, sid in enumerate(sids):
        idxs = win_idx_by_sid.get(sid, [])
        if idxs:
            yt = yt_all[idxs]
            ya = preds_a_win[idxs]
            yb = preds_b_win[idxs]
            for ci, cidx in enumerate(pos_idxs):
                win_counts_a[si, ci, 0] = int(np.sum((yt == cidx) & (ya == cidx)))
                win_counts_a[si, ci, 1] = int(np.sum((yt != cidx) & (ya == cidx)))
                win_counts_a[si, ci, 2] = int(np.sum((yt == cidx) & (ya != cidx)))

                win_counts_b[si, ci, 0] = int(np.sum((yt == cidx) & (yb == cidx)))
                win_counts_b[si, ci, 1] = int(np.sum((yt != cidx) & (yb == cidx)))
                win_counts_b[si, ci, 2] = int(np.sum((yt == cidx) & (yb != cidx)))

        s = sess_map[sid]
        nr_h, _ = _session_non_ride_hours(s, [windows[i] for i in idxs])
        nr_hours[si] = nr_h

        for ev_arr, pmap in ((ev_counts_a, preds_a_events), (ev_counts_b, preds_b_events)):
            m, miss, fps = match_events_1to1(s.events, pmap.get(sid, []), iou_threshold=0.5)
            for ge, _, _ in m:
                ci = 0 if ge.target_class == "elevator" else 1
                ev_arr[si, ci, 0] += 1
            for pe in fps:
                ci = 0 if pe.kind == "elevator" else 1
                ev_arr[si, ci, 1] += 1
            for ge in miss:
                ci = 0 if ge.target_class == "elevator" else 1
                ev_arr[si, ci, 2] += 1

    def _macro_f1_from_counts(counts: np.ndarray) -> float:
        # counts shape: (2, 3) -> [cls, (tp, fp, fn)]
        f1s = []
        for ci in range(2):
            tp, fp, fn = counts[ci, 0], counts[ci, 1], counts[ci, 2]
            denom = 2 * tp + fp + fn
            f1s.append((2.0 * tp / denom) if denom > 0 else 0.0)
        return float(0.5 * (f1s[0] + f1s[1]))

    def _fp_hr_from_counts(counts: np.ndarray, total_hr: float) -> Optional[float]:
        if total_hr <= 1e-6:
            return None
        fp = float(counts[0, 1] + counts[1, 1])
        return fp / total_hr

    # Point estimates on original sessions
    pt_win = _macro_f1_from_counts(win_counts_b.sum(axis=0)) - _macro_f1_from_counts(win_counts_a.sum(axis=0))
    pt_ev = _macro_f1_from_counts(ev_counts_b.sum(axis=0)) - _macro_f1_from_counts(ev_counts_a.sum(axis=0))
    total_nr_hr = float(nr_hours.sum())
    fp_a_all = _fp_hr_from_counts(ev_counts_a.sum(axis=0), total_nr_hr)
    fp_b_all = _fp_hr_from_counts(ev_counts_b.sum(axis=0), total_nr_hr)
    pt_fp = (fp_b_all - fp_a_all) if (fp_a_all is not None and fp_b_all is not None) else None

    rng = np.random.default_rng(seed)
    n_s = len(sids)
    boot_win = np.empty(n_bootstrap, dtype=np.float64)
    boot_ev = np.empty(n_bootstrap, dtype=np.float64)
    boot_fp_valid: List[float] = []

    for b in range(n_bootstrap):
        draw = rng.integers(0, n_s, size=n_s)
        wa = win_counts_a[draw].sum(axis=0)
        wb = win_counts_b[draw].sum(axis=0)
        ea = ev_counts_a[draw].sum(axis=0)
        eb = ev_counts_b[draw].sum(axis=0)
        hr = float(nr_hours[draw].sum())
        boot_win[b] = _macro_f1_from_counts(wb) - _macro_f1_from_counts(wa)
        boot_ev[b] = _macro_f1_from_counts(eb) - _macro_f1_from_counts(ea)
        if hr > 1e-6:
            fa = _fp_hr_from_counts(ea, hr)
            fb = _fp_hr_from_counts(eb, hr)
            if fa is not None and fb is not None:
                boot_fp_valid.append(fb - fa)

    def _pack(pt: float, arr: np.ndarray) -> Dict[str, Any]:
        lo, hi = float(np.percentile(arr, 2.5)), float(np.percentile(arr, 97.5))
        return {
            "point": float(pt),
            "ci_low": lo,
            "ci_high": hi,
            "excludes_zero": bool(lo > 0.0 or hi < 0.0),
        }

    if pt_fp is not None and boot_fp_valid:
        fp_arr = np.array(boot_fp_valid, dtype=np.float64)
        fp_lo, fp_hi = float(np.percentile(fp_arr, 2.5)), float(np.percentile(fp_arr, 97.5))
        fp_diff_pack: Dict[str, Any] = {
            "point": float(pt_fp),
            "ci_low": fp_lo,
            "ci_high": fp_hi,
            "excludes_zero": bool(fp_lo > 0.0 or fp_hi < 0.0),
            "n_valid_draws": len(boot_fp_valid),
        }
    else:
        fp_diff_pack = {
            "point": float(pt_fp) if pt_fp is not None else None,
            "ci_low": None,
            "ci_high": None,
            "excludes_zero": False,
            "n_valid_draws": len(boot_fp_valid),
        }

    return {
        "n_sessions": n_s,
        "n_bootstrap": n_bootstrap,
        "seed": int(seed),
        "window_pos_f1_diff": _pack(pt_win, boot_win),
        "event_pos_f1_diff": _pack(pt_ev, boot_ev),
        "fp_hr_diff": fp_diff_pack,
    }


def evaluate_h1_preregistration(
    n_sessions: int,
    base_win: Dict[str, Any],
    full_win: Dict[str, Any],
    base_ev: Dict[str, Any],
    full_ev: Dict[str, Any],
    bootstrap_res: Dict[str, Any],
) -> Dict[str, Any]:
    """Apply preregistered H1 decision criteria on external test building B (ganseok_stn).

    - Enforces the exact fixed preregistered bootstrap specification (`B = 2000`, `seed = 42`);
      any other draw count or seed withholds the formal verdict as `exploratory_withheld`.
    - Withholds `supported` (returns `inconclusive`) if stairs/door exposure is absent (rate undefined).
    """
    ev_gt_ev = base_ev["per_class"]["elevator"]["gt_total"]
    ev_gt_es = base_ev["per_class"]["escalator"]["gt_total"]
    n_boot = int(bootstrap_res.get("n_bootstrap", 0))
    boot_seed = bootstrap_res.get("seed")
    req_boot = int(PREREG_CRITERIA["prereg_bootstrap_replicates"])
    req_seed = int(PREREG_CRITERIA["prereg_bootstrap_seed"])
    matches_prereg_bootstrap = (n_boot == req_boot) and (boot_seed == req_seed)

    base_sd_fp = base_ev.get("stairs_door_fp_per_hr")
    full_sd_fp = full_ev.get("stairs_door_fp_per_hr")
    has_sd_exposure = (base_sd_fp is not None) and (full_sd_fp is not None)

    sufficient_sample = (
        n_sessions >= PREREG_CRITERIA["min_external_sessions"]
        and ev_gt_ev >= PREREG_CRITERIA["min_external_events_per_class"]
        and ev_gt_es >= PREREG_CRITERIA["min_external_events_per_class"]
        and has_sd_exposure
    )

    delta_f1 = full_win["two_pos_macro_f1"] - base_win["two_pos_macro_f1"]
    ci_low = bootstrap_res["window_pos_f1_diff"]["ci_low"]
    ev_rec_drop = base_ev["per_class"]["elevator"]["recall"] - full_ev["per_class"]["elevator"]["recall"]
    es_rec_drop = base_ev["per_class"]["escalator"]["recall"] - full_ev["per_class"]["escalator"]["recall"]
    fp_hr_delta = (float(full_sd_fp) - float(base_sd_fp)) if has_sd_exposure else None

    checks = {
        "delta_pos_f1_ge_0_03": bool(delta_f1 >= PREREG_CRITERIA["min_delta_pos_f1"]),
        "bootstrap_ci_excludes_zero_positive": bool(ci_low > 0.0),
        "elevator_recall_drop_le_0_05": bool(ev_rec_drop <= PREREG_CRITERIA["max_event_recall_drop"] + 1e-9),
        "escalator_recall_drop_le_0_05": bool(es_rec_drop <= PREREG_CRITERIA["max_event_recall_drop"] + 1e-9),
        "stairs_door_fp_hr_no_worse": bool(
            fp_hr_delta is not None and fp_hr_delta <= PREREG_CRITERIA["max_stairs_door_fp_hr_increase"] + 1e-9
        ),
        "prereg_bootstrap_exact_spec": bool(matches_prereg_bootstrap),
    }

    if not sufficient_sample:
        verdict = "inconclusive"
    elif not matches_prereg_bootstrap:
        verdict = "exploratory_withheld"
    elif all(checks.values()):
        verdict = "supported"
    else:
        verdict = "refuted"

    return {
        "verdict": verdict,
        "sufficient_sample": sufficient_sample,
        "has_stairs_door_exposure": has_sd_exposure,
        "exploratory_bootstrap": not matches_prereg_bootstrap,
        "n_bootstrap": n_boot,
        "required_bootstrap": req_boot,
        "bootstrap_seed": boot_seed,
        "required_bootstrap_seed": req_seed,
        "n_sessions": int(n_sessions),
        "gt_counts": {"elevator": int(ev_gt_ev), "escalator": int(ev_gt_es)},
        "delta_pos_f1": float(delta_f1),
        "bootstrap_ci_low": float(ci_low),
        "bootstrap_ci_high": float(bootstrap_res["window_pos_f1_diff"]["ci_high"]),
        "elevator_recall_drop": float(ev_rec_drop),
        "escalator_recall_drop": float(es_rec_drop),
        "stairs_door_fp_hr_delta": fp_hr_delta,
        "checks": checks,
    }
