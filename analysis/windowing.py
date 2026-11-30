"""Session-first non-overlapping 2 s window generation with center-timestamp labeling and boundary flags."""

from __future__ import annotations

from typing import Dict, List, Optional, Sequence

import numpy as np

from .schema import EventRecord, PreprocessedSession, SessionData, WindowRecord

WINDOW_SEC = 2.0
STRIDE_SEC = 2.0
BOUNDARY_SENSITIVITY_NS = 2_000_000_000  # +/- 2 s around event boundaries


def _pick_center_event(events: Sequence[EventRecord], t_center_ns: int) -> Optional[EventRecord]:
    """Find active event covering `t_center_ns`. Positive rides take priority if overlapping."""
    hits = [e for e in events if e.t_start_ns <= t_center_ns < e.t_end_ns]
    if not hits:
        return None
    if len(hits) == 1:
        return hits[0]
    # Prefer positive ride classes if an overlap ever occurs in annotations
    pos = [e for e in hits if e.target_class in ("elevator", "escalator")]
    pool = pos if pos else hits
    return max(pool, key=lambda e: (e.revision, e.t_start_ns))


def build_session_windows(
    session: SessionData,
    prep: PreprocessedSession,
    window_s: float = WINDOW_SEC,
    stride_s: float = STRIDE_SEC,
    boundary_margin_ns: int = BOUNDARY_SENSITIVITY_NS,
) -> List[WindowRecord]:
    """Slice a single preprocessed session into non-overlapping 2 s windows.

    Note: Call this AFTER session-level splitting (`assign_splits`) so no session spans splits.
    Label input/button timestamps are never used as features — only to assign ground-truth targets.
    """
    t_grid = prep.t_grid_ns
    n_grid = len(t_grid)
    win_samples = int(round(window_s * prep.fs_hz))
    stride_samples = int(round(stride_s * prep.fs_hz))
    if n_grid < win_samples or win_samples <= 0:
        return []

    events = session.events
    boundary_times: List[int] = []
    for e in events:
        boundary_times.append(e.t_start_ns)
        boundary_times.append(e.t_end_ns)
    boundary_arr = np.array(boundary_times, dtype=np.int64) if boundary_times else np.array([], dtype=np.int64)

    windows: List[WindowRecord] = []
    w_idx = 0
    for start_i in range(0, n_grid - win_samples + 1, stride_samples):
        end_i = start_i + win_samples
        t_start = int(t_grid[start_i])
        t_end = int(t_grid[end_i - 1]) + int(round(1e9 / prep.fs_hz))
        t_center = (t_start + t_end) // 2

        ev = _pick_center_event(events, t_center)
        if ev is None:
            raw_kind = "ordinary"
            target_class = "neither"
            ev_id = None
            carry = session.carry
            from_floor = ""
            to_floor = ""
            from_lobby = ""
            to_lobby = ""
        else:
            raw_kind = ev.kind
            target_class = ev.target_class
            ev_id = ev.event_id
            carry = ev.carry or session.carry
            from_floor = ev.from_floor
            to_floor = ev.to_floor
            from_lobby = ev.from_lobby
            to_lobby = ev.to_lobby

        if len(boundary_arr) > 0:
            is_boundary = bool(np.any((boundary_arr > t_start) & (boundary_arr < t_end)))
            near_boundary_2s = bool(np.any(np.abs(boundary_arr - t_center) <= boundary_margin_ns))
        else:
            is_boundary = False
            near_boundary_2s = False

        # Strictly causal validity fraction within [start_i, end_i) using decision time t_end
        valid_fracs: Dict[str, float] = {}
        for sname, arr in (
            ("ACC", prep.acc),
            ("GYR", prep.gyr),
            ("MAG", prep.mag),
            ("GRV", prep.grv),
            ("PRS", prep.prs),
        ):
            src_ok = prep.src_max_ns[sname][start_i:end_i] <= t_end
            sl = arr[start_i:end_i]
            fin = np.all(np.isfinite(sl), axis=1) if sl.ndim == 2 else np.isfinite(sl)
            valid_fracs[sname] = float(np.mean(src_ok & fin))

        windows.append(
            WindowRecord(
                session_id=session.session_id,
                building_key=session.building_key,
                split_role=prep.split_role,
                window_idx=w_idx,
                t_start_ns=t_start,
                t_end_ns=t_end,
                t_center_ns=t_center,
                start_grid_idx=start_i,
                end_grid_idx=end_i,
                raw_kind=raw_kind,
                target_class=target_class,
                event_id=ev_id,
                is_boundary=is_boundary,
                near_boundary_2s=near_boundary_2s,
                carry=carry,
                from_floor=from_floor,
                to_floor=to_floor,
                from_lobby=from_lobby,
                to_lobby=to_lobby,
                valid_fractions=valid_fracs,
            )
        )
        w_idx += 1

    return windows
