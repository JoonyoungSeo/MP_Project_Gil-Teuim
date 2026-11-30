"""Causal signal preprocessing: 100 Hz grid resampling, >0.5 s gap masking, GRV gravity alignment, causal PRS smoothing."""

from __future__ import annotations

from typing import Dict, Tuple

import numpy as np

from .schema import PreprocessedSession, SensorStream, SessionData

GRID_FS_HZ = 100.0
GRID_STEP_NS = 10_000_000  # 10 ms = 100 Hz
MAX_GAP_NS = 500_000_000   # 0.5 s: gaps strictly larger than this are marked NaN, never interpolated
PRS_EMA_ALPHA = 0.25       # Causal EMA smoothing factor on ~10 Hz barometer (~0.35 s time constant)
GRAVITY_STD = 9.80665


def rotate_acc_to_world(acc_dev: np.ndarray, grv_quat: np.ndarray) -> Tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Rotate device-frame acceleration (N, 3) into world frame using Android GRV quaternion (N, 4) [qx, qy, qz, qw].

    Matches Android `SensorManager.getRotationMatrixFromVector(R, q)` where `a_world = R @ a_device`.
    World Z points UP (opposite to gravity), so at rest a_z_world ~= +9.80665 m/s^2.
    """
    qx = grv_quat[:, 0]
    qy = grv_quat[:, 1]
    qz = grv_quat[:, 2]
    qw = grv_quat[:, 3]

    norm = np.sqrt(qx * qx + qy * qy + qz * qz + qw * qw)
    valid = (
        np.isfinite(norm)
        & (norm > 1e-9)
        & np.all(np.isfinite(acc_dev), axis=1)
    )
    out = np.full_like(acc_dev, np.nan, dtype=np.float64)
    if not np.any(valid):
        return out, out[:, 2].copy(), np.full(len(acc_dev), np.nan, dtype=np.float64)

    inv_n = np.where(valid, 1.0 / np.where(valid, norm, 1.0), 0.0)
    x = qx * inv_n
    y = qy * inv_n
    z = qz * inv_n
    w = qw * inv_n

    ax = acc_dev[:, 0]
    ay = acc_dev[:, 1]
    az = acc_dev[:, 2]

    r00 = 1.0 - 2.0 * (y * y + z * z)
    r01 = 2.0 * (x * y - z * w)
    r02 = 2.0 * (x * z + y * w)

    r10 = 2.0 * (x * y + z * w)
    r11 = 1.0 - 2.0 * (x * x + z * z)
    r12 = 2.0 * (y * z - x * w)

    r20 = 2.0 * (x * z - y * w)
    r21 = 2.0 * (y * z + x * w)
    r22 = 1.0 - 2.0 * (x * x + y * y)

    wx = r00 * ax + r01 * ay + r02 * az
    wy = r10 * ax + r11 * ay + r12 * az
    wz = r20 * ax + r21 * ay + r22 * az

    out[valid, 0] = wx[valid]
    out[valid, 1] = wy[valid]
    out[valid, 2] = wz[valid]

    a_z_world = out[:, 2].copy()
    a_h_world = np.where(valid, np.sqrt(out[:, 0] ** 2 + out[:, 1] ** 2), np.nan)
    return out, a_z_world, a_h_world


def resample_stream_to_grid(
    stream: SensorStream | None,
    t_grid_ns: np.ndarray,
    n_comp: int,
    max_gap_ns: int = MAX_GAP_NS,
    is_quaternion: bool = False,
) -> Tuple[np.ndarray, np.ndarray]:
    """Resample a multi-component sensor stream onto 100 Hz grid without interpolating across gaps > max_gap_ns.

    Returns:
        grid_vals: float64 (T, n_comp), NaN where missing or inside a gap > max_gap_ns.
        src_max_ns: int64 (T,), timestamp of latest raw sample used for each grid point (int64 max if invalid).
            Downstream causal window slicing masks out any sample whose `src_max_ns > t_decision_ns`,
            guaranteeing strict causality at every decision timestamp.
    """
    n_grid = len(t_grid_ns)
    out = np.full((n_grid, n_comp), np.nan, dtype=np.float64)
    src_max = np.full(n_grid, np.iinfo(np.int64).max, dtype=np.int64)

    if stream is None or len(stream.t_event_ns) == 0 or n_grid == 0:
        return out, src_max

    t_raw = stream.t_event_ns
    # A sample is only available to a live causal detector once it has BOTH occurred and been received.
    t_avail = np.maximum(stream.t_event_ns, stream.t_recv_ns)
    vals = stream.values[:, :n_comp]

    idx_right = np.searchsorted(t_raw, t_grid_ns, side="left")
    n_raw = len(t_raw)

    # Exact timestamp hits
    in_bounds_r = idx_right < n_raw
    exact = np.zeros(n_grid, dtype=bool)
    exact[in_bounds_r] = t_raw[idx_right[in_bounds_r]] == t_grid_ns[in_bounds_r]
    if np.any(exact):
        ir = idx_right[exact]
        v_exact = vals[ir]
        if is_quaternion:
            norms = np.linalg.norm(v_exact, axis=1, keepdims=True)
            v_exact = np.where(norms > 1e-9, v_exact / np.where(norms > 1e-9, norms, 1.0), np.nan)
        out[exact] = v_exact
        src_max[exact] = t_avail[ir]

    # Strict interior points between t_raw[idx_right - 1] and t_raw[idx_right]
    interp_mask = (~exact) & (idx_right > 0) & (idx_right < n_raw)
    if np.any(interp_mask):
        ir = idx_right[interp_mask]
        il = ir - 1
        tl = t_raw[il]
        tr = t_raw[ir]
        gap = tr - tl
        ok_gap = gap <= max_gap_ns

        if np.any(ok_gap):
            g_indices = np.flatnonzero(interp_mask)[ok_gap]
            il_ok = il[ok_gap]
            ir_ok = ir[ok_gap]
            tl_ok = tl[ok_gap]
            tr_ok = tr[ok_gap]
            alpha = ((t_grid_ns[g_indices] - tl_ok) / (tr_ok - tl_ok))[:, None]

            vl = vals[il_ok]
            vr = vals[ir_ok].copy()
            if is_quaternion:
                # Align quaternion hemisphere before nLERP to prevent sign-flip artifacts
                dots = np.sum(vl * vr, axis=1)
                flip = dots < 0.0
                vr[flip] = -vr[flip]

            vi = (1.0 - alpha) * vl + alpha * vr
            if is_quaternion:
                norms = np.linalg.norm(vi, axis=1, keepdims=True)
                vi = np.where(norms > 1e-9, vi / np.where(norms > 1e-9, norms, 1.0), np.nan)

            out[g_indices] = vi
            # Both interpolation endpoints must have been received by decision time
            src_max[g_indices] = np.maximum(t_avail[il_ok], t_avail[ir_ok])

    return out, src_max


def preprocess_pressure_causal(
    stream: SensorStream | None,
    t_grid_ns: np.ndarray,
    max_gap_ns: int = MAX_GAP_NS,
    ema_alpha: float = PRS_EMA_ALPHA,
) -> Tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Causally smooth 10 Hz pressure (EMA) and project to 100 Hz grid via causal ZOH.

    Strictly causal: tracks the maximum receipt-availability timestamp across every raw sample
    contributing to the EMA state so no sample received after decision time can leak.
    If no raw pressure sample arrived within the last `max_gap_ns` (0.5 s), outputs NaN.
    """
    n_grid = len(t_grid_ns)
    smoothed_grid = np.full(n_grid, np.nan, dtype=np.float64)
    raw_grid = np.full(n_grid, np.nan, dtype=np.float64)
    src_max = np.full(n_grid, np.iinfo(np.int64).max, dtype=np.int64)

    if stream is None or len(stream.t_event_ns) == 0 or n_grid == 0:
        return smoothed_grid, raw_grid, src_max

    t_raw = stream.t_event_ns
    t_avail = np.maximum(stream.t_event_ns, stream.t_recv_ns)
    p_raw = stream.values[:, 0].astype(np.float64)

    # Strictly causal EMA on raw 10 Hz stream, resetting across > max_gap_ns gaps
    # Track cumulative availability timestamp of all samples contributing to each EMA output
    p_ema = np.full_like(p_raw, np.nan, dtype=np.float64)
    ema_avail = np.full(len(p_raw), np.iinfo(np.int64).max, dtype=np.int64)
    state = np.nan
    state_avail = np.iinfo(np.int64).max
    prev_t = -1
    for i in range(len(p_raw)):
        v = p_raw[i]
        ti = int(t_raw[i])
        ai = int(t_avail[i])
        if not np.isfinite(v):
            state = np.nan
            state_avail = np.iinfo(np.int64).max
            continue
        if not np.isfinite(state) or (prev_t >= 0 and (ti - prev_t) > max_gap_ns):
            state = v
            state_avail = ai
        else:
            state = ema_alpha * v + (1.0 - ema_alpha) * state
            state_avail = max(state_avail, ai)
        p_ema[i] = state
        ema_avail[i] = state_avail
        prev_t = ti

    # Causal ZOH onto 100 Hz grid: latest raw sample with t_raw <= t_grid
    idx_left = np.searchsorted(t_raw, t_grid_ns, side="right") - 1
    valid = idx_left >= 0
    if np.any(valid):
        il = idx_left[valid]
        age = t_grid_ns[valid] - t_raw[il]
        fresh = age <= max_gap_ns
        v_indices = np.flatnonzero(valid)[fresh]
        il_fresh = il[fresh]
        smoothed_grid[v_indices] = p_ema[il_fresh]
        raw_grid[v_indices] = p_raw[il_fresh]
        src_max[v_indices] = ema_avail[il_fresh]

    return smoothed_grid, raw_grid, src_max


def preprocess_session(
    session: SessionData,
    fs_hz: float = GRID_FS_HZ,
    max_gap_ns: int = MAX_GAP_NS,
    prs_ema_alpha: float = PRS_EMA_ALPHA,
) -> PreprocessedSession:
    """Align all sensors of a session onto a common 100 Hz grid with strict causality metadata."""
    step_ns = int(round(1e9 / fs_hz))

    # Determine grid span from available sensor timestamps intersected with session bounds
    starts = [int(s.t_event_ns[0]) for s in session.sensors.values() if len(s.t_event_ns) > 0]
    ends = [int(s.t_event_ns[-1]) for s in session.sensors.values() if len(s.t_event_ns) > 0]
    if not starts:
        t_grid = np.array([], dtype=np.int64)
    else:
        t0 = max(session.start_elapsed_ns, min(starts)) if session.start_elapsed_ns else min(starts)
        t1 = min(session.end_elapsed_ns, max(ends)) if session.end_elapsed_ns and session.end_elapsed_ns > t0 else max(ends)
        if t1 < t0:
            t0, t1 = min(starts), max(ends)
        n_steps = int((t1 - t0) // step_ns) + 1
        t_grid = t0 + np.arange(n_steps, dtype=np.int64) * step_ns

    acc, src_acc = resample_stream_to_grid(session.sensors.get("ACC"), t_grid, 3, max_gap_ns=max_gap_ns)
    gyr, src_gyr = resample_stream_to_grid(session.sensors.get("GYR"), t_grid, 3, max_gap_ns=max_gap_ns)
    mag, src_mag = resample_stream_to_grid(session.sensors.get("MAG"), t_grid, 3, max_gap_ns=max_gap_ns)
    grv, src_grv = resample_stream_to_grid(
        session.sensors.get("GRV"), t_grid, 4, max_gap_ns=max_gap_ns, is_quaternion=True
    )
    prs, prs_raw, src_prs = preprocess_pressure_causal(
        session.sensors.get("PRS"), t_grid, max_gap_ns=max_gap_ns, ema_alpha=prs_ema_alpha
    )

    acc_world, a_z_world, a_h_world = rotate_acc_to_world(acc, grv)
    src_world = np.maximum(src_acc, src_grv)

    src_max_ns: Dict[str, np.ndarray] = {
        "ACC": src_acc,
        "GYR": src_gyr,
        "MAG": src_mag,
        "GRV": src_grv,
        "PRS": src_prs,
        "WORLD": src_world,
    }

    gap_fractions: Dict[str, float] = {}
    if len(t_grid) > 0:
        gap_fractions["ACC"] = float(np.mean(~np.all(np.isfinite(acc), axis=1)))
        gap_fractions["GYR"] = float(np.mean(~np.all(np.isfinite(gyr), axis=1)))
        gap_fractions["MAG"] = float(np.mean(~np.all(np.isfinite(mag), axis=1)))
        gap_fractions["GRV"] = float(np.mean(~np.all(np.isfinite(grv), axis=1)))
        gap_fractions["PRS"] = float(np.mean(~np.isfinite(prs)))
    else:
        for k in ("ACC", "GYR", "MAG", "GRV", "PRS"):
            gap_fractions[k] = 1.0

    return PreprocessedSession(
        session_id=session.session_id,
        building_key=session.building_key,
        split_role=session.split_role or "unassigned",
        t_grid_ns=t_grid,
        fs_hz=fs_hz,
        acc=acc,
        gyr=gyr,
        mag=mag,
        grv=grv,
        prs=prs,
        prs_raw=prs_raw,
        acc_world=acc_world,
        a_z_world=a_z_world,
        a_h_world=a_h_world,
        src_max_ns=src_max_ns,
        gap_fractions=gap_fractions,
    )
