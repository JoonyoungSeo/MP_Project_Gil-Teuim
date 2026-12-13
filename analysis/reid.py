"""Floor & entrance (lobby) re-identification without floor plans (secondary analysis b).

Combines:
1. Relative barometric pressure floor estimation (3 s stable median delta vs training floor model).
2. Fresh Wi-Fi AP set Jaccard similarity:
   - Based on S25 Ultra diagnostics (full sweep takes 5.7-6.0 s; 2.4 GHz APs are stamped 5.3-6.0 s
     before scan result reception while 5 GHz APs are ~0.1 s before), uses AP observations from
     scans whose result reception completed strictly before boarding (`t_recv_ns <= t_board_ns`,
     preventing future leakage) and whose channel observation satisfies
     `t_seen_ns >= t_board_ns - max_age_s` (default `max_age_s = 15.0 s`, parameterized).
   - Sensitivity analysis evaluates `5 s`, `10 s`, `15 s` (primary), and `20 s` windows.
3. Pre-ride 2 s magnetic field magnitude median & dispersion (IQR) standardized distance.

Compares with-Wi-Fi vs without-Wi-Fi and reports:
- Arrival floor accuracy (denominator = all true rides, including missed & abstained)
- Auto-proposed lobby precision (denominator = all auto-proposals, including false & duplicate proposals)
- Auto-proposal rate / coverage (denominator = all true rides, including missed & abstained)
"""

from __future__ import annotations

import math
import re
from collections import defaultdict
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional, Sequence, Set, Tuple

import numpy as np

from .buildings import LOBBY_REID_BUILDING_ID
from .decoding import match_events_1to1
from .schema import POSITIVE_CLASSES, EventRecord, PredictedEvent, PreprocessedSession, SessionData, WifiObs

DEFAULT_WIFI_MAX_AGE_S = 15.0
WIFI_SENSITIVITY_WINDOWS_S: Tuple[float, ...] = (5.0, 10.0, 15.0, 20.0)
TOP_K_APS = 5
MAG_WINDOW_NS = 2_000_000_000          # 2 s before boarding
PRS_STABLE_NS = 3_000_000_000          # 3 s stable median before/after ride
DEFAULT_HPA_PER_FLOOR = -0.42          # ~3.5 m floor height at sea level (-0.12 hPa/m)


def parse_floor_number(floor_str: str) -> Optional[int]:
    """Parse floor label like 'B2', 'B1', '1', '2F', '3층' into continuous floor step index.

    Convention: B2 -> -1, B1 -> 0, 1 -> 1, 2 -> 2, 3 -> 3 so adjacent floors differ by 1.
    """
    if not floor_str:
        return None
    s = floor_str.strip().upper().replace("층", "").replace("F", "")
    m = re.fullmatch(r"B(\d+)", s)
    if m:
        return 1 - int(m.group(1))
    m2 = re.fullmatch(r"-?(\d+)", s)
    if m2:
        val = int(s)
        return val if val >= 1 else val + 1
    return None


def canonical_floor_key(floor_str: Optional[str]) -> Optional[str]:
    """Canonical floor identity so equivalent spellings ('3', '3F', '3층') match cleanly."""
    if not floor_str or not str(floor_str).strip():
        return None
    idx = parse_floor_number(str(floor_str))
    if idx is not None:
        return f"idx:{idx}"
    return str(floor_str).strip().upper()


def _slice_prs_median(prep: PreprocessedSession, t_start_ns: int, t_end_ns: int, t_dec_ns: int) -> Optional[float]:
    t = prep.t_grid_ns
    if len(t) == 0:
        return None
    mask = (t >= t_start_ns) & (t <= t_end_ns) & (prep.src_max_ns["PRS"] <= t_dec_ns) & np.isfinite(prep.prs)
    if not np.any(mask):
        return None
    return float(np.median(prep.prs[mask]))


def _extract_pre_ride_mag(prep: PreprocessedSession, t_ref_ns: int) -> Optional[Tuple[float, float]]:
    """Extract (median, IQR) of ||B|| in [t_ref - 2 s, t_ref], strictly causal."""
    t = prep.t_grid_ns
    if len(t) == 0:
        return None
    mask = (
        (t >= t_ref_ns - MAG_WINDOW_NS)
        & (t <= t_ref_ns)
        & (prep.src_max_ns["MAG"] <= t_ref_ns)
        & np.all(np.isfinite(prep.mag), axis=1)
    )
    if np.sum(mask) < 5:
        return None
    mags = np.linalg.norm(prep.mag[mask], axis=1)
    med = float(np.median(mags))
    q75, q25 = np.percentile(mags, [75.0, 25.0])
    return med, float(q75 - q25)


def extract_fresh_wifi_top_aps(
    wifi_obs: Sequence[WifiObs],
    t_board_ns: int,
    max_age_s: float = DEFAULT_WIFI_MAX_AGE_S,
    top_k: int = TOP_K_APS,
) -> Dict[str, int]:
    """Return top-K APs (ap_id -> max rssi_dbm) from scans completed before boarding within `max_age_s`.

    Strict causality rule:
    1. `t_recv_ns <= t_board_ns` (scan result reception finished before boarding; post-boarding scans forbidden).
    2. `t_board_ns - max_age_ns <= t_seen_ns <= t_board_ns` (within lookback window, default 15 s).
    """
    max_age_ns = int(round(max_age_s * 1e9))
    min_seen_ns = t_board_ns - max_age_ns
    best_rssi: Dict[str, int] = {}
    for w in wifi_obs:
        if w.t_recv_ns > t_board_ns:
            continue
        t_seen = w.t_seen_ns
        if min_seen_ns <= t_seen <= t_board_ns:
            prev = best_rssi.get(w.ap_id)
            if prev is None or w.rssi_dbm > prev:
                best_rssi[w.ap_id] = w.rssi_dbm
    if not best_rssi:
        return {}
    ranked = sorted(best_rssi.items(), key=lambda kv: (-kv[1], kv[0]))[:top_k]
    return dict(ranked)


def jaccard_similarity(a: Set[str], b: Set[str]) -> float:
    if not a and not b:
        return 0.0
    union = a | b
    return float(len(a & b)) / float(len(union)) if union else 0.0


@dataclass
class LobbyTemplate:
    building_key: str
    floor: str
    lobby_id: str
    ap_sets: List[Set[str]] = field(default_factory=list)
    mag_meds: List[float] = field(default_factory=list)
    mag_iqrs: List[float] = field(default_factory=list)


@dataclass
class LobbyReIDModel:
    hpa_per_floor: float
    floor_idx_to_label: Dict[int, str]
    templates: Dict[Tuple[str, str], LobbyTemplate]  # (floor, lobby_id) -> template
    mag_med_mean: float
    mag_med_std: float
    mag_iqr_mean: float
    mag_iqr_std: float
    wifi_max_age_s: float = DEFAULT_WIFI_MAX_AGE_S
    min_score: float = 0.25
    min_margin: float = 0.06


def fit_lobby_reid_model(
    train_sessions: Sequence[SessionData],
    prep_by_session: Dict[str, PreprocessedSession],
    target_building: str = LOBBY_REID_BUILDING_ID,
    wifi_max_age_s: float = DEFAULT_WIFI_MAX_AGE_S,
) -> Optional[LobbyReIDModel]:
    """Build floor pressure model and registered lobby fingerprints strictly from `target_building` train sessions."""
    bldg_sessions = [s for s in train_sessions if s.building_key == target_building]
    if not bldg_sessions:
        return None

    slopes: List[float] = []
    floor_map: Dict[int, str] = {}
    templates: Dict[Tuple[str, str], LobbyTemplate] = {}
    all_meds: List[float] = []
    all_iqrs: List[float] = []

    for s in bldg_sessions:
        prep = prep_by_session.get(s.session_id)
        if prep is None:
            continue
        if s.start_floor:
            fi = parse_floor_number(s.start_floor)
            if fi is not None:
                floor_map.setdefault(fi, s.start_floor)

        for ev in s.events:
            if ev.target_class not in POSITIVE_CLASSES:
                continue
            f_from = parse_floor_number(ev.from_floor)
            f_to = parse_floor_number(ev.to_floor)
            if f_from is not None:
                floor_map.setdefault(f_from, ev.from_floor)
            if f_to is not None:
                floor_map.setdefault(f_to, ev.to_floor)

            # Barometric hPa per floor from rides with distinct known floors
            if f_from is not None and f_to is not None and f_from != f_to:
                p_before = _slice_prs_median(prep, ev.t_start_ns - PRS_STABLE_NS, ev.t_start_ns, ev.t_start_ns)
                p_after = _slice_prs_median(prep, ev.t_end_ns, ev.t_end_ns + PRS_STABLE_NS, ev.t_end_ns + PRS_STABLE_NS)
                if p_before is not None and p_after is not None:
                    slopes.append((p_after - p_before) / float(f_to - f_from))

            # Departure lobby fingerprint (keyed by canonical parsed floor key!)
            if ev.from_floor and ev.from_lobby:
                fkey = canonical_floor_key(ev.from_floor)
                if fkey is not None:
                    key = (fkey, ev.from_lobby)
                    tmpl = templates.setdefault(
                        key, LobbyTemplate(s.building_key, ev.from_floor, ev.from_lobby)
                    )
                    aps = extract_fresh_wifi_top_aps(s.wifi, ev.t_start_ns, max_age_s=wifi_max_age_s)
                    if aps:
                        tmpl.ap_sets.append(set(aps.keys()))
                    mag_feat = _extract_pre_ride_mag(prep, ev.t_start_ns)
                    if mag_feat is not None:
                        tmpl.mag_meds.append(mag_feat[0])
                        tmpl.mag_iqrs.append(mag_feat[1])
                        all_meds.append(mag_feat[0])
                        all_iqrs.append(mag_feat[1])

    if not templates:
        return None

    hpa_per_floor = float(np.median(slopes)) if slopes else DEFAULT_HPA_PER_FLOOR
    if abs(hpa_per_floor) < 0.05:
        hpa_per_floor = DEFAULT_HPA_PER_FLOOR

    med_mean = float(np.mean(all_meds)) if all_meds else 45.0
    med_std = float(np.std(all_meds)) if len(all_meds) >= 2 else 5.0
    iqr_mean = float(np.mean(all_iqrs)) if all_iqrs else 2.0
    iqr_std = float(np.std(all_iqrs)) if len(all_iqrs) >= 2 else 1.0
    med_std = max(med_std, 1.0)
    iqr_std = max(iqr_std, 0.5)

    return LobbyReIDModel(
        hpa_per_floor=hpa_per_floor,
        floor_idx_to_label=floor_map,
        templates=templates,
        mag_med_mean=med_mean,
        mag_med_std=med_std,
        mag_iqr_mean=iqr_mean,
        mag_iqr_std=iqr_std,
        wifi_max_age_s=float(wifi_max_age_s),
    )


def _predict_floor_from_delta_p(
    model: LobbyReIDModel,
    ref_floor_label: str,
    p_ref: Optional[float],
    p_target: Optional[float],
) -> Optional[str]:
    ref_idx = parse_floor_number(ref_floor_label)
    if ref_idx is None or p_ref is None or p_target is None:
        return None
    delta_floors = int(round((p_target - p_ref) / model.hpa_per_floor))
    pred_idx = ref_idx + delta_floors
    if pred_idx in model.floor_idx_to_label:
        return model.floor_idx_to_label[pred_idx]
    # Snap to nearest registered floor if slightly outside
    if model.floor_idx_to_label:
        nearest = min(model.floor_idx_to_label.keys(), key=lambda k: abs(k - pred_idx))
        return model.floor_idx_to_label[nearest]
    return str(pred_idx)


def _score_lobby_candidates(
    model: LobbyReIDModel,
    floor_label: str,
    fresh_aps: Set[str],
    mag_feat: Optional[Tuple[float, float]],
    use_wifi: bool,
) -> Tuple[Optional[str], float, float]:
    """Return (best_lobby, best_score, margin_vs_second) strictly among registered lobbies on `floor_label`.

    Matches floors via `canonical_floor_key` so '3', '3F', '3층' share templates.
    If `floor_label` has no registered departure lobby template, returns `(None, 0.0, 0.0)` to abstain.
    """
    target_fkey = canonical_floor_key(floor_label)
    if target_fkey is None:
        return None, 0.0, 0.0
    cands = [t for (fkey, _), t in model.templates.items() if fkey == target_fkey]
    if not cands:
        return None, 0.0, 0.0

    scored: List[Tuple[float, str]] = []
    for tmpl in cands:
        # Magnetic similarity
        if mag_feat is not None and tmpl.mag_meds:
            t_med = float(np.median(tmpl.mag_meds))
            t_iqr = float(np.median(tmpl.mag_iqrs))
            dz_med = (mag_feat[0] - t_med) / model.mag_med_std
            dz_iqr = (mag_feat[1] - t_iqr) / model.mag_iqr_std
            d_mag = math.sqrt(dz_med * dz_med + 0.5 * dz_iqr * dz_iqr)
            sim_mag = math.exp(-0.5 * d_mag)
        else:
            sim_mag = 0.2

        # Fresh Wi-Fi Jaccard similarity
        if use_wifi and fresh_aps and tmpl.ap_sets:
            jacc = float(np.mean([jaccard_similarity(fresh_aps, ref_set) for ref_set in tmpl.ap_sets]))
            score = 0.65 * jacc + 0.35 * sim_mag
        else:
            score = sim_mag

        scored.append((score, tmpl.lobby_id))

    scored.sort(key=lambda x: x[0], reverse=True)
    best_score, best_lobby = scored[0]
    second_score = scored[1][0] if len(scored) >= 2 else 0.0
    margin = best_score - second_score
    return best_lobby, float(best_score), float(margin)


def evaluate_lobby_reid(
    model: Optional[LobbyReIDModel],
    test_sessions: Sequence[SessionData],
    prep_by_session: Dict[str, PreprocessedSession],
    preds_by_session: Dict[str, List[PredictedEvent]],
    target_building: str = LOBBY_REID_BUILDING_ID,
    use_wifi: bool = True,
    wifi_max_age_s: Optional[float] = None,
) -> Dict[str, Any]:
    """Evaluate floor & lobby re-ID strictly on `target_building` test sessions (detector replay mode).

    - Never leaks test ride annotations into the floor reference (uses `session.start_floor` only).
    - Scores false-positive proposals even in sessions with zero true rides.
    - Denominator for arrival floor accuracy, lobby auto-proposal rate, and correct coverage is
      ALL true rides (including missed, abstained, and unannotated); annotation completeness is
      reported separately.
    """
    eff_max_age_s = float(wifi_max_age_s) if wifi_max_age_s is not None else (
        model.wifi_max_age_s if model is not None else DEFAULT_WIFI_MAX_AGE_S
    )
    bldg_sessions = [s for s in test_sessions if s.building_key == target_building]

    # Count true rides & annotation completeness across eligible test sessions independently of model availability
    n_true_rides_all = 0
    n_true_with_arrival_all = 0
    n_true_with_lobby_all = 0
    for s in bldg_sessions:
        for e in s.events:
            if e.target_class in POSITIVE_CLASSES:
                n_true_rides_all += 1
                if e.to_floor:
                    n_true_with_arrival_all += 1
                if e.from_lobby:
                    n_true_with_lobby_all += 1

    if model is None or not bldg_sessions:
        reason = (
            f"No registered {target_building} templates in training split."
            if model is None
            else f"No {target_building} sessions in internal test split."
        )
        return {
            "available": False,
            "unavailable_reason": reason,
            "use_wifi": use_wifi,
            "wifi_max_age_s": eff_max_age_s,
            "target_building": target_building,
            "n_sessions_evaluated": len(bldg_sessions),
            "n_true_rides": int(n_true_rides_all),
            "n_true_with_arrival_gt": int(n_true_with_arrival_all),
            "n_true_with_lobby_gt": int(n_true_with_lobby_all),
            "arrival_gt_completeness": float(n_true_with_arrival_all / n_true_rides_all) if n_true_rides_all > 0 else None,
            "lobby_gt_completeness": float(n_true_with_lobby_all / n_true_rides_all) if n_true_rides_all > 0 else None,
            "arrival_floor_accuracy": None,
            "lobby_auto_precision": None,
            "lobby_auto_rate": None,
            "lobby_correct_coverage": None,
        }

    n_true_rides = 0
    n_true_with_arrival_gt = 0
    n_arrival_correct = 0
    n_true_with_lobby_gt = 0
    n_auto_proposed_total = 0       # includes false/duplicate proposals on FP events (incl. 0-ride sessions)
    n_auto_proposed_on_true = 0     # matched true rides receiving an auto proposal (regardless of annotation)
    n_auto_correct = 0
    n_fresh_wifi_hits = 0
    n_abstained = 0
    n_missed_rides = 0

    for s in bldg_sessions:
        prep = prep_by_session.get(s.session_id)
        if prep is None:
            continue
        gt_rides = [e for e in s.events if e.target_class in POSITIVE_CLASSES]

        # Session baseline pressure at session-provided start_floor ONLY (never peek at test event annotations!)
        t0 = int(prep.t_grid_ns[0]) if len(prep.t_grid_ns) > 0 else s.start_elapsed_ns
        p_session_ref = _slice_prs_median(prep, t0, t0 + PRS_STABLE_NS, t0 + PRS_STABLE_NS)
        ref_floor = (s.start_floor or "").strip() or None

        preds = preds_by_session.get(s.session_id, [])
        matches, missed, fps = match_events_1to1(s.events, preds, iou_threshold=0.5)

        n_true_rides += len(gt_rides)
        n_missed_rides += len(missed)
        for ge in gt_rides:
            if ge.to_floor:
                n_true_with_arrival_gt += 1
            if ge.from_lobby:
                n_true_with_lobby_gt += 1

        # Evaluate matched predicted events (detector-estimated timestamps)
        for ge, pe, _ in matches:
            p_start = _slice_prs_median(prep, pe.t_start_ns - PRS_STABLE_NS, pe.t_start_ns, pe.t_start_ns)
            p_end = _slice_prs_median(prep, pe.t_end_ns, pe.t_end_ns + PRS_STABLE_NS, pe.t_end_ns + PRS_STABLE_NS)

            if ref_floor is not None:
                # Estimate departure and arrival floors independently from the session pressure reference
                # so a pre-boarding pressure gap does not drop an otherwise valid arrival floor prediction.
                pred_from_floor = _predict_floor_from_delta_p(model, ref_floor, p_session_ref, p_start)
                pred_to_floor = _predict_floor_from_delta_p(model, ref_floor, p_session_ref, p_end)
            else:
                pred_from_floor = None
                pred_to_floor = None

            if (
                ge.to_floor
                and pred_to_floor is not None
                and canonical_floor_key(pred_to_floor) == canonical_floor_key(ge.to_floor)
            ):
                n_arrival_correct += 1

            fresh_aps = (
                set(extract_fresh_wifi_top_aps(s.wifi, pe.t_start_ns, max_age_s=eff_max_age_s).keys())
                if use_wifi
                else set()
            )
            if fresh_aps:
                n_fresh_wifi_hits += 1
            mag_feat = _extract_pre_ride_mag(prep, pe.t_start_ns)

            if pred_from_floor is not None:
                pred_lobby, score, margin = _score_lobby_candidates(
                    model, pred_from_floor, fresh_aps, mag_feat, use_wifi=use_wifi
                )
                auto_ok = (pred_lobby is not None) and (score >= model.min_score) and (margin >= model.min_margin)
            else:
                pred_lobby, auto_ok = None, False

            if auto_ok:
                n_auto_proposed_total += 1
                n_auto_proposed_on_true += 1
                if (
                    ge.from_lobby
                    and pred_lobby == ge.from_lobby
                    and canonical_floor_key(pred_from_floor) == canonical_floor_key(ge.from_floor)
                ):
                    n_auto_correct += 1
            else:
                n_abstained += 1

        # False positive events (including in zero-ride sessions!) penalize precision when auto-proposed
        for pe in fps:
            if ref_floor is None:
                continue
            p_start = _slice_prs_median(prep, pe.t_start_ns - PRS_STABLE_NS, pe.t_start_ns, pe.t_start_ns)
            pred_from_floor = _predict_floor_from_delta_p(model, ref_floor, p_session_ref, p_start)
            if pred_from_floor is None:
                continue
            fresh_aps = (
                set(extract_fresh_wifi_top_aps(s.wifi, pe.t_start_ns, max_age_s=eff_max_age_s).keys())
                if use_wifi
                else set()
            )
            mag_feat = _extract_pre_ride_mag(prep, pe.t_start_ns)
            pred_lobby, score, margin = _score_lobby_candidates(
                model, pred_from_floor, fresh_aps, mag_feat, use_wifi=use_wifi
            )
            if (pred_lobby is not None) and (score >= model.min_score) and (margin >= model.min_margin):
                n_auto_proposed_total += 1

    arr_acc = (n_arrival_correct / n_true_rides) if n_true_rides > 0 else None
    lobby_prec = (n_auto_correct / n_auto_proposed_total) if n_auto_proposed_total > 0 else None
    lobby_auto_rate = (n_auto_proposed_on_true / n_true_rides) if n_true_rides > 0 else None
    lobby_correct_cov = (n_auto_correct / n_true_rides) if n_true_rides > 0 else None

    return {
        "available": (n_true_rides > 0) or (n_auto_proposed_total > 0),
        "use_wifi": use_wifi,
        "wifi_max_age_s": eff_max_age_s,
        "target_building": target_building,
        "hpa_per_floor": round(model.hpa_per_floor, 4),
        "n_registered_lobbies": len(model.templates),
        "n_sessions_evaluated": len(bldg_sessions),
        "n_true_rides": int(n_true_rides),
        "n_true_with_arrival_gt": int(n_true_with_arrival_gt),
        "n_true_with_lobby_gt": int(n_true_with_lobby_gt),
        "arrival_gt_completeness": float(n_true_with_arrival_gt / n_true_rides) if n_true_rides > 0 else None,
        "lobby_gt_completeness": float(n_true_with_lobby_gt / n_true_rides) if n_true_rides > 0 else None,
        "n_missed_rides": int(n_missed_rides),
        "n_abstained": int(n_abstained),
        "n_fresh_wifi_hits": int(n_fresh_wifi_hits),
        "n_auto_proposed_total": int(n_auto_proposed_total),
        "n_auto_proposed_on_true": int(n_auto_proposed_on_true),
        "n_auto_correct": int(n_auto_correct),
        "arrival_floor_accuracy": float(arr_acc) if arr_acc is not None else None,
        "lobby_auto_precision": float(lobby_prec) if lobby_prec is not None else None,
        "lobby_auto_rate": float(lobby_auto_rate) if lobby_auto_rate is not None else None,
        "lobby_correct_coverage": float(lobby_correct_cov) if lobby_correct_cov is not None else None,
    }


def evaluate_lobby_reid_suite(
    train_sessions: Sequence[SessionData],
    test_sessions: Sequence[SessionData],
    prep_by_session: Dict[str, PreprocessedSession],
    preds_by_session: Dict[str, List[PredictedEvent]],
    target_building: str = LOBBY_REID_BUILDING_ID,
    primary_max_age_s: float = DEFAULT_WIFI_MAX_AGE_S,
    sensitivity_windows_s: Sequence[float] = WIFI_SENSITIVITY_WINDOWS_S,
) -> Dict[str, Any]:
    """Run primary lobby re-ID (default 15 s Wi-Fi vs no Wi-Fi) plus 5/10/15/20 s window sensitivity."""
    primary_model = fit_lobby_reid_model(
        train_sessions, prep_by_session, target_building=target_building, wifi_max_age_s=primary_max_age_s
    )
    with_wifi = evaluate_lobby_reid(
        primary_model,
        test_sessions,
        prep_by_session,
        preds_by_session,
        target_building=target_building,
        use_wifi=True,
        wifi_max_age_s=primary_max_age_s,
    )
    without_wifi = evaluate_lobby_reid(
        primary_model,
        test_sessions,
        prep_by_session,
        preds_by_session,
        target_building=target_building,
        use_wifi=False,
        wifi_max_age_s=primary_max_age_s,
    )

    windows_ordered = sorted({float(w) for w in sensitivity_windows_s} | {float(primary_max_age_s)})
    sensitivity: Dict[str, Dict[str, Any]] = {}
    for w_s in windows_ordered:
        key = f"{int(w_s)}s" if float(w_s).is_integer() else f"{w_s:g}s"
        if abs(w_s - primary_max_age_s) < 1e-9:
            sensitivity[key] = with_wifi
        else:
            m_w = fit_lobby_reid_model(
                train_sessions, prep_by_session, target_building=target_building, wifi_max_age_s=w_s
            )
            sensitivity[key] = evaluate_lobby_reid(
                m_w,
                test_sessions,
                prep_by_session,
                preds_by_session,
                target_building=target_building,
                use_wifi=True,
                wifi_max_age_s=w_s,
            )

    return {
        "primary_wifi_max_age_s": float(primary_max_age_s),
        "with_wifi": with_wifi,
        "without_wifi": without_wifi,
        "sensitivity_by_window_s": sensitivity,
    }


def _evaluate_lobby_reid_loso(
    bldg_sessions: Sequence[SessionData],
    prep_by_session: Dict[str, PreprocessedSession],
    preds_by_session: Dict[str, List[PredictedEvent]],
    target_building: str,
    use_wifi: bool,
    wifi_max_age_s: float,
    unavailable_detector_sessions: Sequence[str] = (),
) -> Dict[str, Any]:
    """Session-level Leave-One-Session-Out lobby re-ID evaluation when no test_internal split exists."""
    if len(bldg_sessions) < 2:
        result = evaluate_lobby_reid(
            None,
            bldg_sessions,
            prep_by_session,
            preds_by_session,
            target_building=target_building,
            use_wifi=use_wifi,
            wifi_max_age_s=wifi_max_age_s,
        )
        result["n_detector_sessions"] = 0
        result["unavailable_reason"] = "세션 단위 교차 평가에는 학습 세션 2개 이상이 필요합니다."
        return result

    agg_true = 0
    agg_arr_gt = 0
    agg_lob_gt = 0
    agg_arr_ok = 0
    agg_missed = 0
    agg_abstained = 0
    agg_wifi_hits = 0
    agg_auto_tot = 0
    agg_auto_true = 0
    agg_auto_ok = 0
    n_eval_folds = 0
    n_detector_sessions = 0
    reg_lobbies_max = 0
    hpa_vals: List[float] = []

    for i, held_out in enumerate(bldg_sessions):
        others = [s for j, s in enumerate(bldg_sessions) if j != i]
        detector_available = held_out.session_id not in unavailable_detector_sessions
        model = None if not detector_available else fit_lobby_reid_model(
            others, prep_by_session, target_building=target_building, wifi_max_age_s=wifi_max_age_s
        )
        fold_res = evaluate_lobby_reid(
            model,
            [held_out],
            prep_by_session,
            preds_by_session,
            target_building=target_building,
            use_wifi=use_wifi,
            wifi_max_age_s=wifi_max_age_s,
        )
        agg_true += int(fold_res.get("n_true_rides", 0))
        agg_arr_gt += int(fold_res["n_true_with_arrival_gt"])
        agg_lob_gt += int(fold_res["n_true_with_lobby_gt"])
        if detector_available:
            n_detector_sessions += 1
            if model is None:
                # Template fitting can fail even though the detector ran on this session.
                _, missed, _ = match_events_1to1(held_out.events, preds_by_session.get(held_out.session_id, []))
                agg_missed += len(missed)
            else:
                agg_missed += fold_res["n_missed_rides"]
        if not fold_res.get("available"):
            continue
        n_eval_folds += 1
        reg_lobbies_max = max(reg_lobbies_max, int(fold_res.get("n_registered_lobbies", 0)))
        if fold_res.get("hpa_per_floor") is not None:
            hpa_vals.append(float(fold_res["hpa_per_floor"]))
        agg_abstained += int(fold_res.get("n_abstained", 0))
        agg_wifi_hits += int(fold_res.get("n_fresh_wifi_hits", 0))
        agg_auto_tot += int(fold_res.get("n_auto_proposed_total", 0))
        agg_auto_true += int(fold_res.get("n_auto_proposed_on_true", 0))
        agg_auto_ok += int(fold_res.get("n_auto_correct", 0))
        if fold_res.get("arrival_floor_accuracy") is not None and fold_res.get("n_true_rides", 0) > 0:
            agg_arr_ok += int(round(float(fold_res["arrival_floor_accuracy"]) * int(fold_res["n_true_rides"])))

    if n_eval_folds == 0:
        result = evaluate_lobby_reid(
            None, bldg_sessions, prep_by_session, preds_by_session,
            target_building=target_building, use_wifi=use_wifi, wifi_max_age_s=wifi_max_age_s,
        )
        result["unavailable_reason"] = f"No evaluable LOSO folds with a detector and {target_building} lobby templates."
        result["n_detector_sessions"] = n_detector_sessions
        if n_detector_sessions:
            result["n_missed_rides"] = agg_missed
        return result

    arr_acc = (agg_arr_ok / agg_true) if agg_true > 0 else None
    lobby_prec = (agg_auto_ok / agg_auto_tot) if agg_auto_tot > 0 else None
    lobby_auto_rate = (agg_auto_true / agg_true) if agg_true > 0 else None
    lobby_correct_cov = (agg_auto_ok / agg_true) if agg_true > 0 else None

    return {
        "available": (agg_true > 0) or (agg_auto_tot > 0),
        "use_wifi": use_wifi,
        "wifi_max_age_s": float(wifi_max_age_s),
        "target_building": target_building,
        "hpa_per_floor": round(float(np.median(hpa_vals)), 4) if hpa_vals else DEFAULT_HPA_PER_FLOOR,
        "n_registered_lobbies": reg_lobbies_max,
        "n_sessions_evaluated": len(bldg_sessions),
        "n_detector_sessions": n_detector_sessions,
        "n_true_rides": int(agg_true),
        "n_true_with_arrival_gt": int(agg_arr_gt),
        "n_true_with_lobby_gt": int(agg_lob_gt),
        "arrival_gt_completeness": float(agg_arr_gt / agg_true) if agg_true > 0 else None,
        "lobby_gt_completeness": float(agg_lob_gt / agg_true) if agg_true > 0 else None,
        "n_missed_rides": int(agg_missed),
        "n_abstained": int(agg_abstained),
        "n_fresh_wifi_hits": int(agg_wifi_hits),
        "n_auto_proposed_total": int(agg_auto_tot),
        "n_auto_proposed_on_true": int(agg_auto_true),
        "n_auto_correct": int(agg_auto_ok),
        "arrival_floor_accuracy": float(arr_acc) if arr_acc is not None else None,
        "lobby_auto_precision": float(lobby_prec) if lobby_prec is not None else None,
        "lobby_auto_rate": float(lobby_auto_rate) if lobby_auto_rate is not None else None,
        "lobby_correct_coverage": float(lobby_correct_cov) if lobby_correct_cov is not None else None,
    }


def evaluate_lobby_reid_loso_suite(
    sessions: Sequence[SessionData],
    prep_by_session: Dict[str, PreprocessedSession],
    preds_by_session: Dict[str, List[PredictedEvent]],
    target_building: str = LOBBY_REID_BUILDING_ID,
    primary_max_age_s: float = DEFAULT_WIFI_MAX_AGE_S,
    sensitivity_windows_s: Sequence[float] = WIFI_SENSITIVITY_WINDOWS_S,
    unavailable_detector_sessions: Sequence[str] = (),
) -> Dict[str, Any]:
    """Run session-level LOSO lobby re-ID (with/without Wi-Fi + sensitivity windows) on `target_building`."""
    bldg_sessions = [s for s in sessions if s.building_key == target_building]

    def evaluate(use_wifi: bool, age_s: float) -> Dict[str, Any]:
        return _evaluate_lobby_reid_loso(
            bldg_sessions, prep_by_session, preds_by_session, target_building,
            use_wifi, age_s, unavailable_detector_sessions,
        )

    with_wifi = evaluate(True, primary_max_age_s)
    without_wifi = evaluate(False, primary_max_age_s)
    windows_ordered = sorted({float(w) for w in sensitivity_windows_s} | {float(primary_max_age_s)})
    sensitivity: Dict[str, Dict[str, Any]] = {}
    for w_s in windows_ordered:
        key = f"{int(w_s)}s" if float(w_s).is_integer() else f"{w_s:g}s"
        if abs(w_s - primary_max_age_s) < 1e-9:
            sensitivity[key] = with_wifi
        else:
            sensitivity[key] = evaluate(True, w_s)
    return {
        "primary_wifi_max_age_s": float(primary_max_age_s),
        "with_wifi": with_wifi,
        "without_wifi": without_wifi,
        "sensitivity_by_window_s": sensitivity,
    }
