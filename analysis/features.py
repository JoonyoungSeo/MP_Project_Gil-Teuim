"""Causal feature extraction for baseline, core 5 ablations, and full 2x2x2 factorial models.

Every feature is explicitly defined with simple scalar/DFT math so it can be ported 1:1 to Java
and verified against exported reference test vectors.
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Dict, List, Sequence, Tuple

import numpy as np

from .preprocess import GRAVITY_STD
from .schema import PreprocessedSession, WindowRecord

GAIT_FREQS_HZ: Tuple[float, ...] = (1.0, 1.5, 2.0, 2.5, 3.0)


@dataclass(frozen=True)
class FeatureConfig:
    name: str
    use_gravity: bool
    use_pressure: bool
    use_context_8s: bool


CORE_ABLATION_CONFIGS: Tuple[FeatureConfig, ...] = (
    FeatureConfig("baseline", use_gravity=False, use_pressure=False, use_context_8s=False),
    FeatureConfig("+gravity", use_gravity=True, use_pressure=False, use_context_8s=False),
    FeatureConfig("+pressure", use_gravity=False, use_pressure=True, use_context_8s=False),
    FeatureConfig("+context", use_gravity=False, use_pressure=False, use_context_8s=True),
    FeatureConfig("full", use_gravity=True, use_pressure=True, use_context_8s=True),
)

FULL_FACTORIAL_CONFIGS: Tuple[FeatureConfig, ...] = (
    FeatureConfig("baseline", use_gravity=False, use_pressure=False, use_context_8s=False),
    FeatureConfig("+gravity", use_gravity=True, use_pressure=False, use_context_8s=False),
    FeatureConfig("+pressure", use_gravity=False, use_pressure=True, use_context_8s=False),
    FeatureConfig("+context", use_gravity=False, use_pressure=False, use_context_8s=True),
    FeatureConfig("+gravity+pressure", use_gravity=True, use_pressure=True, use_context_8s=False),
    FeatureConfig("+gravity+context", use_gravity=True, use_pressure=False, use_context_8s=True),
    FeatureConfig("+pressure+context", use_gravity=False, use_pressure=True, use_context_8s=True),
    FeatureConfig("full", use_gravity=True, use_pressure=True, use_context_8s=True),
)


def get_ablation_configs(full_factorial: bool = False) -> Tuple[FeatureConfig, ...]:
    return FULL_FACTORIAL_CONFIGS if full_factorial else CORE_ABLATION_CONFIGS


def feature_names_for_config(cfg: FeatureConfig) -> List[str]:
    names = [
        # Base 9-axis, 2 s window (21 features)
        "acc_mag_mean",
        "acc_mag_std",
        "acc_mag_iqr",
        "acc_mag_range",
        "acc_mag_diff_abs_mean",
        "acc_mag_diff_std",
        "acc_mag_energy_1_3hz",
        "acc_vec_diff_mean",
        "gyr_mag_mean",
        "gyr_mag_std",
        "gyr_mag_iqr",
        "gyr_mag_max",
        "gyr_mag_diff_abs_mean",
        "gyr_mag_diff_std",
        "mag_mag_std",
        "mag_mag_iqr",
        "mag_mag_range",
        "mag_mag_diff_abs_mean",
        "mag_mag_diff_std",
        "mag_mag_delta",
        "mag_mag_abs_delta",
    ]
    if cfg.use_gravity:
        names.extend([
            "az_dyn_mean",
            "az_dyn_std",
            "az_dyn_iqr",
            "az_dyn_min",
            "az_dyn_max",
            "az_dyn_abs_max",
            "az_dyn_integral",
            "az_dyn_energy_1_3hz",
            "ah_world_mean",
            "ah_world_std",
            "az_to_ah_ratio",
        ])
    if cfg.use_pressure:
        names.extend([
            "prs_slope_2s",
            "prs_abs_slope_2s",
            "prs_delta_2s",
            "prs_abs_delta_2s",
            "prs_range_2s",
            "prs_slope_4s",
            "prs_abs_slope_4s",
            "prs_slope_8s",
            "prs_abs_slope_8s",
            "prs_abs_delta_8s",
            "prs_slope_consistency_8s",
            "prs_spike_ratio_8s",
        ])
    if cfg.use_context_8s:
        names.extend([
            "acc_mag_8s_mean",
            "acc_mag_8s_std",
            "acc_mag_8s_range",
            "acc_mag_8s_energy_1_3hz",
            "gyr_mag_8s_mean",
            "gyr_mag_8s_std",
            "mag_mag_8s_std",
            "mag_mag_8s_range",
            "acc_mag_sub_std_max",
            "acc_mag_sub_std_min",
            "acc_mag_sub_std_ratio",
            "gyr_mag_sub_mean_max",
            "gyr_mag_sub_mean_min",
            "acc_mag_delta_now_vs_past6s",
        ])
        if cfg.use_gravity:
            names.extend([
                "az_dyn_8s_std",
                "az_dyn_8s_abs_max",
                "az_dyn_8s_energy_1_3hz",
                "ah_world_8s_mean",
                "az_dyn_sub_mean_max",
                "az_dyn_sub_mean_min",
                "az_dyn_sub_mean_abs_max",
                "az_dyn_sub_mean_span",
                "az_dyn_past6s_abs_max",
                "ah_world_sub_mean_min",
            ])
        if cfg.use_pressure:
            names.extend([
                "prs_sub_slope_min_abs",
                "prs_sub_slope_same_sign_frac",
            ])
    return names


def _safe_mean(x: np.ndarray) -> float:
    return float(np.mean(x)) if len(x) > 0 else float("nan")


def _safe_std(x: np.ndarray) -> float:
    return float(np.std(x, ddof=0)) if len(x) > 0 else float("nan")


def _safe_iqr(x: np.ndarray) -> float:
    if len(x) == 0:
        return float("nan")
    q75, q25 = np.percentile(x, [75.0, 25.0])
    return float(q75 - q25)


def _safe_range(x: np.ndarray) -> float:
    return float(np.max(x) - np.min(x)) if len(x) > 0 else float("nan")


ADJACENT_GRID_MAX_DT_S = 0.015  # 100 Hz grid step is 0.01 s; larger dt indicates a masked gap


def _safe_diff_stats(t_s: np.ndarray, x: np.ndarray) -> Tuple[float, float]:
    """Mean |diff| and std(diff) strictly over adjacent valid 100 Hz grid samples (never bridging gaps)."""
    if len(x) < 2:
        return float("nan"), float("nan")
    dt = np.diff(t_s)
    adj = dt <= ADJACENT_GRID_MAX_DT_S
    if not np.any(adj):
        return float("nan"), float("nan")
    d = np.diff(x)[adj]
    return float(np.mean(np.abs(d))), float(np.std(d, ddof=0))


def _safe_vec_diff_mean(t_s: np.ndarray, v: np.ndarray) -> float:
    """Mean 3D vector step norm strictly over adjacent valid 100 Hz grid samples."""
    if len(v) < 2:
        return float("nan")
    dt = np.diff(t_s)
    adj = dt <= ADJACENT_GRID_MAX_DT_S
    if not np.any(adj):
        return float("nan")
    dv = np.diff(v, axis=0)[adj]
    return float(np.mean(np.linalg.norm(dv, axis=1)))


def _safe_trapezoidal_integral(t_s: np.ndarray, x: np.ndarray) -> float:
    """Trapezoidal integral strictly over adjacent valid 100 Hz grid intervals (never counting gaps)."""
    if len(x) < 2:
        return float("nan")
    dt = np.diff(t_s)
    adj = dt <= ADJACENT_GRID_MAX_DT_S
    if not np.any(adj):
        return float("nan")
    return float(np.sum(0.5 * (x[:-1][adj] + x[1:][adj]) * dt[adj]))


def _gait_band_energy(t_s: np.ndarray, x: np.ndarray) -> float:
    """Mean normalized DFT power across GAIT_FREQS_HZ (1.0..3.0 Hz) on detrended signal.

    Uses explicit cosine/sine sums so Java implementation matches bit-for-bit without FFT libraries.
    """
    n = len(x)
    if n < 10:
        return float("nan")
    xc = x - float(np.mean(x))
    t0 = t_s[0]
    dt = t_s - t0
    power_sum = 0.0
    inv_n = 1.0 / n
    for f in GAIT_FREQS_HZ:
        ang = 2.0 * np.pi * f * dt
        re = float(np.sum(xc * np.cos(ang))) * inv_n
        im = float(np.sum(xc * np.sin(ang))) * inv_n
        power_sum += re * re + im * im
    return power_sum / len(GAIT_FREQS_HZ)


def _ols_slope_and_resid(t_s: np.ndarray, y: np.ndarray) -> Tuple[float, float, float]:
    """Causal OLS slope (units/s), residual std, and endpoint delta (y[-1] - y[0])."""
    n = len(y)
    if n < 2:
        return float("nan"), float("nan"), float("nan")
    span = float(t_s[-1] - t_s[0])
    if span < 0.2:
        return float("nan"), float("nan"), float("nan")
    tm = float(np.mean(t_s))
    ym = float(np.mean(y))
    dt = t_s - tm
    dy = y - ym
    denom = float(np.sum(dt * dt))
    if denom <= 1e-12:
        return 0.0, float(np.std(dy, ddof=0)), float(y[-1] - y[0])
    slope = float(np.sum(dt * dy) / denom)
    resid = dy - slope * dt
    return slope, float(np.std(resid, ddof=0)), float(y[-1] - y[0])


def _slice_causal(
    prep: PreprocessedSession,
    start_idx: int,
    end_idx: int,
    t_decision_ns: int,
    sensor_key: str,
    arr: np.ndarray,
) -> Tuple[np.ndarray, np.ndarray]:
    """Return `(t_sec, valid_values)` within `[start_idx, end_idx)` strictly obeying `src_max_ns <= t_decision_ns`."""
    s = max(0, start_idx)
    e = min(len(prep.t_grid_ns), end_idx)
    if e <= s:
        empty_t = np.array([], dtype=np.float64)
        empty_v = np.empty((0, arr.shape[1]), dtype=np.float64) if arr.ndim == 2 else np.array([], dtype=np.float64)
        return empty_t, empty_v

    sub = arr[s:e]
    src_ok = prep.src_max_ns[sensor_key][s:e] <= t_decision_ns
    fin = np.all(np.isfinite(sub), axis=1) if sub.ndim == 2 else np.isfinite(sub)
    mask = src_ok & fin
    if not np.any(mask):
        empty_t = np.array([], dtype=np.float64)
        empty_v = np.empty((0, arr.shape[1]), dtype=np.float64) if arr.ndim == 2 else np.array([], dtype=np.float64)
        return empty_t, empty_v

    t_sec = (prep.t_grid_ns[s:e][mask] - prep.t_grid_ns[s]) * 1e-9
    return t_sec.astype(np.float64), sub[mask]


def extract_window_features(
    prep: PreprocessedSession,
    window: WindowRecord,
    cfg: FeatureConfig,
) -> np.ndarray:
    """Extract strictly causal feature vector for a single 2 s window under `cfg`."""
    end_i = window.end_grid_idx
    start_2s = window.start_grid_idx
    t_dec = window.t_end_ns
    step_2s = max(1, end_i - start_2s)
    start_4s = max(0, end_i - 2 * step_2s)
    start_8s = max(0, end_i - 4 * step_2s)

    feats: List[float] = []

    # ---- Base 9-axis 2 s ----
    t_acc, acc2 = _slice_causal(prep, start_2s, end_i, t_dec, "ACC", prep.acc)
    acc_mag = np.linalg.norm(acc2, axis=1) if len(acc2) > 0 else np.array([], dtype=np.float64)
    acc_d_abs, acc_d_std = _safe_diff_stats(t_acc, acc_mag)
    acc_vec_diff = _safe_vec_diff_mean(t_acc, acc2)

    t_gyr, gyr2 = _slice_causal(prep, start_2s, end_i, t_dec, "GYR", prep.gyr)
    gyr_mag = np.linalg.norm(gyr2, axis=1) if len(gyr2) > 0 else np.array([], dtype=np.float64)
    gyr_d_abs, gyr_d_std = _safe_diff_stats(t_gyr, gyr_mag)

    t_mag, mag2 = _slice_causal(prep, start_2s, end_i, t_dec, "MAG", prep.mag)
    mag_mag = np.linalg.norm(mag2, axis=1) if len(mag2) > 0 else np.array([], dtype=np.float64)
    mag_d_abs, mag_d_std = _safe_diff_stats(t_mag, mag_mag)
    mag_delta = float(mag_mag[-1] - mag_mag[0]) if len(mag_mag) >= 2 else float("nan")

    feats.extend([
        _safe_mean(acc_mag),
        _safe_std(acc_mag),
        _safe_iqr(acc_mag),
        _safe_range(acc_mag),
        acc_d_abs,
        acc_d_std,
        _gait_band_energy(t_acc, acc_mag),
        acc_vec_diff,
        _safe_mean(gyr_mag),
        _safe_std(gyr_mag),
        _safe_iqr(gyr_mag),
        float(np.max(gyr_mag)) if len(gyr_mag) > 0 else float("nan"),
        gyr_d_abs,
        gyr_d_std,
        _safe_std(mag_mag),
        _safe_iqr(mag_mag),
        _safe_range(mag_mag),
        mag_d_abs,
        mag_d_std,
        mag_delta,
        abs(mag_delta) if np.isfinite(mag_delta) else float("nan"),
    ])

    # ---- Gravity-aligned 2 s ----
    if cfg.use_gravity:
        t_az, az2 = _slice_causal(prep, start_2s, end_i, t_dec, "WORLD", prep.a_z_world)
        _, ah2 = _slice_causal(prep, start_2s, end_i, t_dec, "WORLD", prep.a_h_world)
        az_dyn = az2 - GRAVITY_STD if len(az2) > 0 else np.array([], dtype=np.float64)
        az_mean = _safe_mean(az_dyn)
        az_std = _safe_std(az_dyn)
        ah_mean = _safe_mean(ah2)
        az_int = _safe_trapezoidal_integral(t_az, az_dyn)
        ratio = az_std / (ah_mean + 0.25) if np.isfinite(az_std) and np.isfinite(ah_mean) else float("nan")

        feats.extend([
            az_mean,
            az_std,
            _safe_iqr(az_dyn),
            float(np.min(az_dyn)) if len(az_dyn) > 0 else float("nan"),
            float(np.max(az_dyn)) if len(az_dyn) > 0 else float("nan"),
            float(np.max(np.abs(az_dyn))) if len(az_dyn) > 0 else float("nan"),
            az_int,
            _gait_band_energy(t_az, az_dyn),
            ah_mean,
            _safe_std(ah2),
            ratio,
        ])

    # ---- Relative Pressure (2 s, 4 s, 8 s causal slopes & deltas) ----
    if cfg.use_pressure:
        t_p2, p2 = _slice_causal(prep, start_2s, end_i, t_dec, "PRS", prep.prs)
        t_p4, p4 = _slice_causal(prep, start_4s, end_i, t_dec, "PRS", prep.prs)
        t_p8, p8 = _slice_causal(prep, start_8s, end_i, t_dec, "PRS", prep.prs)

        s2, _, d2 = _ols_slope_and_resid(t_p2, p2)
        s4, _, _ = _ols_slope_and_resid(t_p4, p4)
        s8, r8, d8 = _ols_slope_and_resid(t_p8, p8)
        rng2 = _safe_range(p2)

        abs_s2 = abs(s2) if np.isfinite(s2) else float("nan")
        abs_d2 = abs(d2) if np.isfinite(d2) else float("nan")
        abs_s4 = abs(s4) if np.isfinite(s4) else float("nan")
        abs_s8 = abs(s8) if np.isfinite(s8) else float("nan")
        abs_d8 = abs(d8) if np.isfinite(d8) else float("nan")
        cons8 = abs_s8 / (r8 + 0.02) if np.isfinite(abs_s8) and np.isfinite(r8) else float("nan")
        spike_ratio = rng2 / (abs_d8 + 0.02) if np.isfinite(rng2) and np.isfinite(abs_d8) else float("nan")

        feats.extend([
            s2,
            abs_s2,
            d2,
            abs_d2,
            rng2,
            s4,
            abs_s4,
            s8,
            abs_s8,
            abs_d8,
            cons8,
            spike_ratio,
        ])

    # ---- 8 s Causal Past Context ----
    if cfg.use_context_8s:
        t_acc8, acc8 = _slice_causal(prep, start_8s, end_i, t_dec, "ACC", prep.acc)
        acc8_mag = np.linalg.norm(acc8, axis=1) if len(acc8) > 0 else np.array([], dtype=np.float64)
        _, gyr8 = _slice_causal(prep, start_8s, end_i, t_dec, "GYR", prep.gyr)
        gyr8_mag = np.linalg.norm(gyr8, axis=1) if len(gyr8) > 0 else np.array([], dtype=np.float64)
        _, mag8 = _slice_causal(prep, start_8s, end_i, t_dec, "MAG", prep.mag)
        mag8_mag = np.linalg.norm(mag8, axis=1) if len(mag8) > 0 else np.array([], dtype=np.float64)

        # 4 consecutive causal 2 s sub-windows within [t_end - 8s, t_end]
        sub_acc_stds: List[float] = []
        sub_gyr_means: List[float] = []
        for k in range(4):
            sb = end_i - (4 - k) * step_2s
            se = end_i - (3 - k) * step_2s
            if se <= 0:
                continue
            _, sa = _slice_causal(prep, max(0, sb), se, t_dec, "ACC", prep.acc)
            if len(sa) > 0:
                sub_acc_stds.append(float(np.std(np.linalg.norm(sa, axis=1), ddof=0)))
            _, sg = _slice_causal(prep, max(0, sb), se, t_dec, "GYR", prep.gyr)
            if len(sg) > 0:
                sub_gyr_means.append(float(np.mean(np.linalg.norm(sg, axis=1))))

        sub_acc_max = max(sub_acc_stds) if sub_acc_stds else float("nan")
        sub_acc_min = min(sub_acc_stds) if sub_acc_stds else float("nan")
        sub_acc_ratio = (
            sub_acc_max / (sub_acc_min + 0.05)
            if np.isfinite(sub_acc_max) and np.isfinite(sub_acc_min)
            else float("nan")
        )
        sub_gyr_max = max(sub_gyr_means) if sub_gyr_means else float("nan")
        sub_gyr_min = min(sub_gyr_means) if sub_gyr_means else float("nan")

        _, acc_past6 = _slice_causal(prep, start_8s, start_2s, t_dec, "ACC", prep.acc)
        past6_mean = float(np.mean(np.linalg.norm(acc_past6, axis=1))) if len(acc_past6) > 0 else float("nan")
        now_mean = _safe_mean(acc_mag)
        delta_now_past = (now_mean - past6_mean) if np.isfinite(now_mean) and np.isfinite(past6_mean) else 0.0

        feats.extend([
            _safe_mean(acc8_mag),
            _safe_std(acc8_mag),
            _safe_range(acc8_mag),
            _gait_band_energy(t_acc8, acc8_mag),
            _safe_mean(gyr8_mag),
            _safe_std(gyr8_mag),
            _safe_std(mag8_mag),
            _safe_range(mag8_mag),
            sub_acc_max,
            sub_acc_min,
            sub_acc_ratio,
            sub_gyr_max,
            sub_gyr_min,
            delta_now_past,
        ])

        if cfg.use_gravity:
            t_az8, az8 = _slice_causal(prep, start_8s, end_i, t_dec, "WORLD", prep.a_z_world)
            _, ah8 = _slice_causal(prep, start_8s, end_i, t_dec, "WORLD", prep.a_h_world)
            az8_dyn = az8 - GRAVITY_STD if len(az8) > 0 else np.array([], dtype=np.float64)

            sub_az_means: List[float] = []
            sub_ah_means: List[float] = []
            for k in range(4):
                sb = end_i - (4 - k) * step_2s
                se = end_i - (3 - k) * step_2s
                if se <= 0:
                    continue
                _, saz = _slice_causal(prep, max(0, sb), se, t_dec, "WORLD", prep.a_z_world)
                if len(saz) > 0:
                    sub_az_means.append(float(np.mean(saz - GRAVITY_STD)))
                _, sah = _slice_causal(prep, max(0, sb), se, t_dec, "WORLD", prep.a_h_world)
                if len(sah) > 0:
                    sub_ah_means.append(float(np.mean(sah)))

            sub_az_max = max(sub_az_means) if sub_az_means else float("nan")
            sub_az_min = min(sub_az_means) if sub_az_means else float("nan")
            sub_az_abs_max = max(abs(v) for v in sub_az_means) if sub_az_means else float("nan")
            sub_az_span = (sub_az_max - sub_az_min) if sub_az_means else float("nan")
            past6_az_abs = max(abs(v) for v in sub_az_means[:-1]) if len(sub_az_means) >= 2 else (sub_az_abs_max if sub_az_means else float("nan"))
            sub_ah_min = min(sub_ah_means) if sub_ah_means else float("nan")

            feats.extend([
                _safe_std(az8_dyn),
                float(np.max(np.abs(az8_dyn))) if len(az8_dyn) > 0 else float("nan"),
                _gait_band_energy(t_az8, az8_dyn),
                _safe_mean(ah8),
                sub_az_max,
                sub_az_min,
                sub_az_abs_max,
                sub_az_span,
                past6_az_abs,
                sub_ah_min,
            ])

        if cfg.use_pressure:
            sub_slopes: List[float] = []
            for k in range(4):
                sb = end_i - (4 - k) * step_2s
                se = end_i - (3 - k) * step_2s
                if se <= 0:
                    continue
                tp, sp = _slice_causal(prep, max(0, sb), se, t_dec, "PRS", prep.prs)
                sl, _, _ = _ols_slope_and_resid(tp, sp)
                if np.isfinite(sl):
                    sub_slopes.append(sl)
            if sub_slopes:
                min_abs_sl = min(abs(v) for v in sub_slopes)
                pos_cnt = sum(1 for v in sub_slopes if v > 0.005)
                neg_cnt = sum(1 for v in sub_slopes if v < -0.005)
                same_sign_frac = max(pos_cnt, neg_cnt) / len(sub_slopes)
            else:
                min_abs_sl = float("nan")
                same_sign_frac = float("nan")
            feats.extend([min_abs_sl, same_sign_frac])

    return np.array(feats, dtype=np.float64)


def extract_feature_matrix(
    prep_by_session: Dict[str, PreprocessedSession],
    windows: Sequence[WindowRecord],
    cfg: FeatureConfig,
) -> Tuple[np.ndarray, List[str]]:
    """Compute (N_windows, N_features) matrix and feature names for a list of windows."""
    names = feature_names_for_config(cfg)
    if not windows:
        return np.empty((0, len(names)), dtype=np.float64), names
    rows = [extract_window_features(prep_by_session[w.session_id], w, cfg) for w in windows]
    mat = np.vstack(rows)
    assert mat.shape == (len(windows), len(names)), f"Shape mismatch {mat.shape} vs {(len(windows), len(names))}"
    return mat, names
