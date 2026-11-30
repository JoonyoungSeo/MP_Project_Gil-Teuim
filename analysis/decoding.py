"""Window-to-event decoding (probability threshold, min duration, gap merging) tuned strictly on val."""

from __future__ import annotations

from dataclasses import asdict, dataclass
from typing import Dict, List, Sequence, Tuple

import numpy as np

from .schema import CLASS_TO_IDX, EventRecord, POSITIVE_CLASSES, PredictedEvent, WindowRecord


@dataclass(frozen=True)
class DecodingParams:
    prob_threshold_elevator: float = 0.50
    prob_threshold_escalator: float = 0.50
    min_duration_s: float = 4.0
    max_merge_gap_s: float = 2.0

    def to_dict(self) -> Dict[str, float]:
        return asdict(self)


def decode_session_events(
    windows: Sequence[WindowRecord],
    probs: np.ndarray,
    params: DecodingParams,
) -> List[PredictedEvent]:
    """Convert ordered window probabilities for a single session into merged ride events.

    Rule:
    1. Each window picks its winning positive class if `p_c >= threshold_c` and `p_c >= p_other_pos`
       and `p_c >= p_neither` (or exceeds threshold decisively).
    2. Contiguous windows of the same positive class are grouped into segments.
    3. Adjacent segments of the same class separated by `<= max_merge_gap_s` are merged.
    4. Segments shorter than `min_duration_s` are discarded.
    """
    if not windows or len(probs) == 0:
        return []

    ev_idx = CLASS_TO_IDX["elevator"]
    es_idx = CLASS_TO_IDX["escalator"]

    # Step 1: assign per-window label
    win_labels: List[str] = []
    win_scores: List[float] = []
    for i in range(len(windows)):
        p_ev = float(probs[i, ev_idx])
        p_es = float(probs[i, es_idx])
        cand_ev = p_ev >= params.prob_threshold_elevator
        cand_es = p_es >= params.prob_threshold_escalator
        if cand_ev and cand_es:
            if p_ev >= p_es:
                win_labels.append("elevator")
                win_scores.append(p_ev)
            else:
                win_labels.append("escalator")
                win_scores.append(p_es)
        elif cand_ev:
            win_labels.append("elevator")
            win_scores.append(p_ev)
        elif cand_es:
            win_labels.append("escalator")
            win_scores.append(p_es)
        else:
            win_labels.append("neither")
            win_scores.append(0.0)

    # Step 2: collect raw runs of each positive class
    raw_runs: List[Dict[str, object]] = []
    cur: Dict[str, object] | None = None
    for i, (w, lbl, sc) in enumerate(zip(windows, win_labels, win_scores)):
        if lbl in POSITIVE_CLASSES:
            if cur is not None and cur["kind"] == lbl and w.t_start_ns <= int(cur["t_end_ns"]) + 1_000_000:
                cur["t_end_ns"] = w.t_end_ns
                cur["scores"].append(sc)  # type: ignore[union-attr]
                cur["indices"].append(i)  # type: ignore[union-attr]
                cur["win_ends"].append(w.t_end_ns)  # type: ignore[union-attr]
            else:
                if cur is not None:
                    raw_runs.append(cur)
                cur = {
                    "session_id": w.session_id,
                    "kind": lbl,
                    "t_start_ns": w.t_start_ns,
                    "t_end_ns": w.t_end_ns,
                    "scores": [sc],
                    "indices": [i],
                    "win_ends": [w.t_end_ns],
                }
        else:
            if cur is not None:
                raw_runs.append(cur)
                cur = None
    if cur is not None:
        raw_runs.append(cur)

    # Step 3: merge adjacent runs of the SAME class separated by <= max_merge_gap_s
    max_gap_ns = int(round(params.max_merge_gap_s * 1e9))
    merged: List[Dict[str, object]] = []
    for run in raw_runs:
        if (
            merged
            and merged[-1]["kind"] == run["kind"]
            and (int(run["t_start_ns"]) - int(merged[-1]["t_end_ns"])) <= max_gap_ns
        ):
            merged[-1]["t_end_ns"] = run["t_end_ns"]
            merged[-1]["scores"].extend(run["scores"])  # type: ignore[union-attr]
            merged[-1]["indices"].extend(run["indices"])  # type: ignore[union-attr]
            merged[-1]["win_ends"].extend(run["win_ends"])  # type: ignore[union-attr]
        else:
            merged.append(run)

    # Step 4: filter by min_duration_s and compute earliest causal confirmation timestamp
    min_dur_ns = int(round(params.min_duration_s * 1e9))
    out: List[PredictedEvent] = []
    for run in merged:
        t_start = int(run["t_start_ns"])
        t_end = int(run["t_end_ns"])
        dur_ns = t_end - t_start
        if dur_ns >= min_dur_ns:
            scores = run["scores"]
            indices = run["indices"]
            win_ends: List[int] = run["win_ends"]  # type: ignore[assignment]
            t_confirm = t_end
            for we in win_ends:
                if we - t_start >= min_dur_ns:
                    t_confirm = int(we)
                    break
            out.append(
                PredictedEvent(
                    session_id=str(run["session_id"]),
                    kind=str(run["kind"]),
                    t_start_ns=t_start,
                    t_end_ns=t_end,
                    score=float(np.mean(scores)),  # type: ignore[arg-type]
                    n_windows=len(indices),        # type: ignore[arg-type]
                    t_confirm_ns=t_confirm,
                    window_indices=list(indices),  # type: ignore[arg-type]
                )
            )
    return out


def decode_all_sessions(
    windows: Sequence[WindowRecord],
    probs: np.ndarray,
    params: DecodingParams,
) -> Dict[str, List[PredictedEvent]]:
    """Decode window probabilities grouped by session_id."""
    by_sid: Dict[str, List[Tuple[WindowRecord, np.ndarray]]] = {}
    for i, w in enumerate(windows):
        by_sid.setdefault(w.session_id, []).append((w, probs[i]))

    preds_by_session: Dict[str, List[PredictedEvent]] = {}
    for sid, items in by_sid.items():
        items.sort(key=lambda pair: pair[0].t_start_ns)
        ws = [p[0] for p in items]
        ps = np.vstack([p[1] for p in items])
        preds_by_session[sid] = decode_session_events(ws, ps, params)
    return preds_by_session


def temporal_iou(a_start: int, a_end: int, b_start: int, b_end: int) -> float:
    inter = max(0, min(a_end, b_end) - max(a_start, b_start))
    if inter <= 0:
        return 0.0
    union = max(a_end, b_end) - min(a_start, b_start)
    return float(inter) / float(union) if union > 0 else 0.0


def match_events_1to1(
    gt_events: Sequence[EventRecord],
    pred_events: Sequence[PredictedEvent],
    iou_threshold: float = 0.5,
) -> Tuple[List[Tuple[EventRecord, PredictedEvent, float]], List[EventRecord], List[PredictedEvent]]:
    """1:1 matching of same-modality events with temporal IoU >= iou_threshold (maximum IoU greedy/optimal)."""
    gt_pos = [e for e in gt_events if e.target_class in POSITIVE_CLASSES]
    pairs: List[Tuple[float, int, int]] = []
    for gi, ge in enumerate(gt_pos):
        for pi, pe in enumerate(pred_events):
            if ge.target_class != pe.kind:
                continue
            iou = temporal_iou(ge.t_start_ns, ge.t_end_ns, pe.t_start_ns, pe.t_end_ns)
            if iou >= iou_threshold:
                pairs.append((iou, gi, pi))

    pairs.sort(key=lambda x: x[0], reverse=True)
    used_g = set()
    used_p = set()
    matches: List[Tuple[EventRecord, PredictedEvent, float]] = []
    for iou, gi, pi in pairs:
        if gi in used_g or pi in used_p:
            continue
        used_g.add(gi)
        used_p.add(pi)
        matches.append((gt_pos[gi], pred_events[pi], iou))

    missed = [ge for gi, ge in enumerate(gt_pos) if gi not in used_g]
    false_pos = [pe for pi, pe in enumerate(pred_events) if pi not in used_p]
    return matches, missed, false_pos


def tune_decoding_params_on_val(
    val_windows: Sequence[WindowRecord],
    val_probs: np.ndarray,
    val_gt_by_session: Dict[str, List[EventRecord]],
) -> DecodingParams:
    """Grid-search decoding thresholds & merge rules strictly on the validation split."""
    if not val_windows:
        return DecodingParams()

    thresh_grid = [0.35, 0.45, 0.50, 0.60, 0.70]
    min_dur_grid = [4.0, 6.0]
    merge_gap_grid = [2.0, 4.0]

    best_score = -1.0
    best_params = DecodingParams()

    for min_dur in min_dur_grid:
        for merge_gap in merge_gap_grid:
            for t_ev in thresh_grid:
                for t_es in thresh_grid:
                    cand = DecodingParams(
                        prob_threshold_elevator=t_ev,
                        prob_threshold_escalator=t_es,
                        min_duration_s=min_dur,
                        max_merge_gap_s=merge_gap,
                    )
                    pred_map = decode_all_sessions(val_windows, val_probs, cand)
                    tp_by_c = {"elevator": 0, "escalator": 0}
                    fp_by_c = {"elevator": 0, "escalator": 0}
                    fn_by_c = {"elevator": 0, "escalator": 0}
                    all_sids = set(val_gt_by_session.keys()) | set(pred_map.keys())
                    for sid in all_sids:
                        m, miss, fp = match_events_1to1(
                            val_gt_by_session.get(sid, []),
                            pred_map.get(sid, []),
                            iou_threshold=0.5,
                        )
                        for ge, _, _ in m:
                            tp_by_c[ge.target_class] += 1
                        for ge in miss:
                            fn_by_c[ge.target_class] += 1
                        for pe in fp:
                            fp_by_c[pe.kind] += 1

                    f1s = []
                    for c in POSITIVE_CLASSES:
                        tp, fp, fn = tp_by_c[c], fp_by_c[c], fn_by_c[c]
                        denom = 2 * tp + fp + fn
                        f1s.append((2.0 * tp / denom) if denom > 0 else 0.0)
                    macro_ev_f1 = float(np.mean(f1s))
                    # On ties, prefer well-centered thresholds (~0.50) and forgiving merge gap
                    tie_break = -1e-4 * (abs(t_ev - 0.50) + abs(t_es - 0.50)) + 1e-5 * merge_gap - 1e-5 * min_dur
                    if macro_ev_f1 + tie_break > best_score:
                        best_score = macro_ev_f1 + tie_break
                        best_params = cand

    return best_params
