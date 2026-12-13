"""Synthetic session generator matching the exact Android logger format (ao/sensor-logger-app/root).

Generates physically realistic synthetic sessions covering:
- Elevator (vertical launch/brake impulse + quiet constant-velocity cruise + smooth pressure ramp)
- Escalator (steady pressure slope + mild mechanical hum + low walking motion)
- Stairs (2 Hz gait periodicity + horizontal/gyro swing + pressure ramp)
- Ordinary walking, quiet standing pauses, hand-shaking bursts, and 3D pocket/bag rotations
- Hard negatives (wait at elevator door with cabin-like magnetic anomaly, pass by lobby)
- Station train-entry barometric pressure spikes (transient pulse returning to baseline)
- Building-dependent ambient geomagnetic offsets (so 9-axis baseline cannot cheat on building B)
- Hashed Wi-Fi AP sets per (building, floor, lobby) with fresh (<=5 s) and stale (>5 s) observations
- Multi-revision events and tombstone deletions, plus optional >0.5 s sensor gaps

NOTE: Synthetic sessions are tagged `"synthetic": true` in `session.json` so reports always warn
that synthetic runs are verification only and NOT real research results.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import zipfile
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

import numpy as np

from .loader import EVENTS_HEADER, SCANS_HEADER, SENSORS_HEADER, WIFI_HEADER
from .preprocess import GRAVITY_STD

FLOOR_HPA_STEP = -0.44  # ~3.7 m per floor


def _quat_from_euler(roll: float, pitch: float, yaw: float) -> np.ndarray:
    """Return unit quaternion [qx, qy, qz, qw] (device -> world) for scalar angles."""
    cr, sr = np.cos(roll * 0.5), np.sin(roll * 0.5)
    cp, sp = np.cos(pitch * 0.5), np.sin(pitch * 0.5)
    cy, sy = np.cos(yaw * 0.5), np.sin(yaw * 0.5)
    qw = cr * cp * cy + sr * sp * sy
    qx = sr * cp * cy - cr * sp * sy
    qy = cr * sp * cy + sr * cp * sy
    qz = cr * cp * sy - sr * sp * cy
    q = np.array([qx, qy, qz, qw], dtype=np.float64)
    return q / np.linalg.norm(q)


def _quats_from_euler_vec(roll: np.ndarray, pitch: np.ndarray, yaw: np.ndarray) -> np.ndarray:
    cr, sr = np.cos(roll * 0.5), np.sin(roll * 0.5)
    cp, sp = np.cos(pitch * 0.5), np.sin(pitch * 0.5)
    cy, sy = np.cos(yaw * 0.5), np.sin(yaw * 0.5)
    qw = cr * cp * cy + sr * sp * sy
    qx = sr * cp * cy - cr * sp * sy
    qy = cr * sp * cy + sr * cp * sy
    qz = cr * cp * sy - sr * sp * cy
    q = np.column_stack([qx, qy, qz, qw])
    q /= np.linalg.norm(q, axis=1, keepdims=True)
    return q


def _rot_world_to_device(a_world: np.ndarray, q: np.ndarray) -> np.ndarray:
    """Inverse rotation R^T @ a_world using unit quaternion q = [qx, qy, qz, qw]."""
    single = a_world.ndim == 1
    aw = a_world[None, :] if single else a_world
    qv = q[None, :] if q.ndim == 1 else q

    x, y, z, w = qv[:, 0], qv[:, 1], qv[:, 2], qv[:, 3]
    r00 = 1.0 - 2.0 * (y * y + z * z)
    r01 = 2.0 * (x * y - z * w)
    r02 = 2.0 * (x * z + y * w)
    r10 = 2.0 * (x * y + z * w)
    r11 = 1.0 - 2.0 * (x * x + z * z)
    r12 = 2.0 * (y * z - x * w)
    r20 = 2.0 * (x * z - y * w)
    r21 = 2.0 * (y * z + x * w)
    r22 = 1.0 - 2.0 * (x * x + y * y)

    ax = r00 * aw[:, 0] + r10 * aw[:, 1] + r20 * aw[:, 2]
    ay = r01 * aw[:, 0] + r11 * aw[:, 1] + r21 * aw[:, 2]
    az = r02 * aw[:, 0] + r12 * aw[:, 1] + r22 * aw[:, 2]
    out = np.column_stack([ax, ay, az])
    return out[0] if single else out


def _hash_ap(raw_name: str) -> str:
    return hashlib.sha256(f"gilteuim_synth_salt:{raw_name}".encode("utf-8")).hexdigest()[:24]


def _lobby_ap_pool(building_key: str, floor: str, lobby: str) -> List[Tuple[str, int]]:
    base = f"{building_key}:{floor}:{lobby}"
    aps = [(_hash_ap(f"{base}:ap{k}"), -52 - k * 4) for k in range(5)]
    aps.append((_hash_ap(f"{building_key}:{floor}:common"), -72))
    return aps


def _lobby_mag_profile(building_key: str, floor: str, lobby: str) -> Tuple[float, float]:
    h = int(hashlib.md5(f"{building_key}:{floor}:{lobby}".encode("utf-8")).hexdigest()[:8], 16)
    med = 42.0 + (h % 14)  # moderate overlap across lobbies so Wi-Fi adds clear value
    jitter = 1.4 + ((h >> 8) % 4) * 0.35
    return med, jitter


def generate_synthetic_session(
    out_dir: Path,
    session_id: str,
    building_key: str,
    start_kst: str,
    split_role: str,
    carry: str,
    schedule: Sequence[Dict[str, Any]],
    seed: int = 42,
    base_pressure_hpa: float = 1013.0,
    inject_gap_s: Optional[float] = None,
    inject_train_spikes: bool = False,
    include_revision_and_tombstone: bool = True,
    as_zip: bool = False,
) -> Path:
    """Generate a single synthetic session folder (or ZIP) matching exact Android logger CSV/JSON schemas."""
    rng = np.random.default_rng(seed)

    cur_t = 10.0
    cur_floor = 1
    event_specs: List[Dict[str, Any]] = []
    for item in schedule:
        dur = float(item["duration_s"])
        gap_before = float(item.get("gap_before_s", 8.0))
        cur_t += gap_before
        spec = dict(item)
        spec["t_start_s"] = cur_t
        spec["t_end_s"] = cur_t + dur
        spec.setdefault("from_floor", str(cur_floor))
        if "to_floor" not in spec:
            d_fl = int(item.get("delta_floors", 0))
            spec["to_floor"] = str(max(1, cur_floor + d_fl))
        event_specs.append(spec)
        cur_t += dur
        try:
            cur_floor = int(spec["to_floor"])
        except ValueError:
            pass
    total_s = cur_t + 10.0

    start_elapsed_ns = 100_000_000_000 + int(seed) * 1_000_000_000
    end_elapsed_ns = start_elapsed_ns + int(round(total_s * 1e9))
    n_imu = int(round(total_s * 100)) + 1
    n_prs = int(round(total_s * 10)) + 1

    t_imu_s = np.arange(n_imu, dtype=np.float64) * 0.01
    t_prs_s = np.arange(n_prs, dtype=np.float64) * 0.10

    if carry == "pocket":
        base_roll, base_pitch, base_yaw = 1.45, 0.35, 1.1
    elif carry == "bag":
        base_roll, base_pitch, base_yaw = 0.85, -1.15, 2.2
    elif carry == "hand_swing":
        base_roll, base_pitch, base_yaw = 0.25, 1.15, 0.4
    else:
        base_roll, base_pitch, base_yaw = 0.05, 0.55, 0.0

    # Building-dependent ambient magnetic baseline (unseen B has shifted geomagnetic field)
    if building_key == "ganseok_stn":
        mag_base = 54.0
    elif building_key in ("dongam_stn", "inha_univ_stn"):
        mag_base = 47.0
    elif building_key == "baegun_stn":
        mag_base = 49.0
    else:
        mag_base = 43.0

    a_world = np.zeros((n_imu, 3), dtype=np.float64)
    a_world[:, 2] = GRAVITY_STD
    gyr_dev = rng.normal(0.0, 0.08, size=(n_imu, 3))
    mag_dir = np.array([0.65, 0.30, -0.69])
    mag_dir /= np.linalg.norm(mag_dir)
    mag_dev = np.outer(np.full(n_imu, mag_base), mag_dir) + rng.normal(0.0, 1.2, size=(n_imu, 3))

    # Background ordinary behavior: mix of walking and brief standing/gliding pauses
    walk_phase = 2.0 * np.pi * 1.85 * t_imu_s + rng.uniform(0, 2 * np.pi)
    a_world[:, 0] += 0.85 * np.sin(walk_phase) + rng.normal(0.0, 0.30, size=n_imu)
    a_world[:, 1] += 0.65 * np.cos(walk_phase) + rng.normal(0.0, 0.30, size=n_imu)
    a_world[:, 2] += 1.25 * np.sin(2.0 * walk_phase) + rng.normal(0.0, 0.30, size=n_imu)
    if carry == "hand_swing":
        a_world[:, 0] += 1.3 * np.sin(walk_phase)
        gyr_dev[:, 0] += 1.1 * np.cos(walk_phase)
    elif carry == "pocket":
        gyr_dev[:, 1] += 0.6 * np.sin(walk_phase)

    prs_delta_track = np.zeros(n_prs, dtype=np.float64)
    cumulative_dp = 0.0

    for spec in event_specs:
        ts, te = spec["t_start_s"], spec["t_end_s"]
        dur = te - ts
        kind = spec["kind"]
        submode = spec.get("submode", "")
        direction = spec.get("direction", "up")
        sign_dir = 1.0 if direction == "up" else -1.0
        d_floors = abs(int(spec.get("delta_floors", 2 if kind == "elevator" else 1)))
        if kind in ("wait", "pass", "ordinary", "moving_walk"):
            d_floors = 0

        m_imu = (t_imu_s >= ts) & (t_imu_s < te)
        m_prs = (t_prs_s >= ts) & (t_prs_s < te)
        m_prs_after = t_prs_s >= te
        tau_imu = t_imu_s[m_imu] - ts
        tau_prs = t_prs_s[m_prs] - ts
        n_m = int(np.sum(m_imu))

        if kind == "elevator":
            # Quiet horizontal motion, vertical launch (0..2 s), quiet cruise (2..dur-2 s), brake (dur-2..dur)
            a_world[m_imu, 0] = rng.normal(0.0, 0.11, size=n_m)
            a_world[m_imu, 1] = rng.normal(0.0, 0.11, size=n_m)
            az_prof = np.zeros(n_m, dtype=np.float64)
            pulse_d = min(2.0, dur * 0.25)
            launch = tau_imu < pulse_d
            brake = tau_imu > (dur - pulse_d)
            az_prof[launch] = sign_dir * 0.85 * np.sin(np.pi * tau_imu[launch] / pulse_d)
            az_prof[brake] = -sign_dir * 0.85 * np.sin(np.pi * (tau_imu[brake] - (dur - pulse_d)) / pulse_d)
            a_world[m_imu, 2] = GRAVITY_STD + az_prof + rng.normal(0.0, 0.10, size=n_m)
            gyr_dev[m_imu] = rng.normal(0.0, 0.07, size=(n_m, 3))
            # Mild metallic cabin disturbance (similar scale to waiting near elevator door!)
            mag_dev[m_imu] += rng.normal(2.0, 1.5, size=(n_m, 3))

            total_dp = sign_dir * d_floors * FLOOR_HPA_STEP
            prs_delta_track[m_prs] = cumulative_dp + total_dp * (tau_prs / max(dur, 1e-6))
            cumulative_dp += total_dp
            prs_delta_track[m_prs_after] = cumulative_dp

        elif kind == "escalator":
            # Subtle vibration + steady slower pressure ramp; 2 s IMU overlaps heavily with quiet standing / flat glide!
            a_world[m_imu, 0] = 0.13 * np.sin(2.0 * np.pi * 12.0 * tau_imu) + rng.normal(0.0, 0.12, size=n_m)
            a_world[m_imu, 1] = 0.13 * np.cos(2.0 * np.pi * 12.0 * tau_imu) + rng.normal(0.0, 0.12, size=n_m)
            a_world[m_imu, 2] = (
                GRAVITY_STD + 0.14 * np.sin(2.0 * np.pi * 14.0 * tau_imu) + rng.normal(0.0, 0.12, size=n_m)
            )
            gyr_dev[m_imu] = rng.normal(0.0, 0.08, size=(n_m, 3))
            mag_dev[m_imu] += rng.normal(1.2, 1.1, size=(n_m, 3))

            total_dp = sign_dir * max(1, d_floors) * FLOOR_HPA_STEP * 1.1
            prs_delta_track[m_prs] = cumulative_dp + total_dp * (tau_prs / max(dur, 1e-6))
            cumulative_dp += total_dp
            prs_delta_track[m_prs_after] = cumulative_dp

        elif kind == "stairs":
            # Rhythmic 2 Hz gait + pressure ramp
            ph = 2.0 * np.pi * 2.0 * tau_imu
            a_world[m_imu, 0] = 1.35 * np.sin(ph) + rng.normal(0.0, 0.35, size=n_m)
            a_world[m_imu, 1] = 1.05 * np.cos(ph) + rng.normal(0.0, 0.35, size=n_m)
            a_world[m_imu, 2] = GRAVITY_STD + 2.30 * np.sin(ph) + 0.65 * np.cos(2 * ph) + rng.normal(0.0, 0.35, size=n_m)
            gyr_dev[m_imu] = np.column_stack([
                0.85 * np.sin(ph),
                0.70 * np.cos(ph),
                0.45 * np.sin(ph),
            ]) + rng.normal(0.0, 0.15, size=(n_m, 3))

            total_dp = sign_dir * max(1, d_floors) * FLOOR_HPA_STEP
            prs_delta_track[m_prs] = cumulative_dp + total_dp * (tau_prs / max(dur, 1e-6))
            cumulative_dp += total_dp
            prs_delta_track[m_prs_after] = cumulative_dp

        elif kind == "wait":
            # Standing still near elevator door: VERY similar 2 s IMU & mag to elevator cruise / escalator, but dP/dt = 0!
            a_world[m_imu, 0] = 0.08 * np.sin(2.0 * np.pi * 11.0 * tau_imu) + rng.normal(0.0, 0.11, size=n_m)
            a_world[m_imu, 1] = 0.08 * np.cos(2.0 * np.pi * 11.0 * tau_imu) + rng.normal(0.0, 0.11, size=n_m)
            a_world[m_imu, 2] = GRAVITY_STD + 0.09 * np.sin(2.0 * np.pi * 13.0 * tau_imu) + rng.normal(0.0, 0.11, size=n_m)
            gyr_dev[m_imu] = rng.normal(0.0, 0.075, size=(n_m, 3))
            mag_dev[m_imu] += rng.normal(2.2, 1.5, size=(n_m, 3))
            prs_delta_track[m_prs] = cumulative_dp

        elif kind == "pass":
            # Passing lobby + brief hand shake or horizontal accel impulse (traps non-gravity-aligned acc_mag!), dP/dt = 0
            ph = 2.0 * np.pi * 1.9 * tau_imu
            a_world[m_imu, 0] = 1.25 * np.sin(ph) + rng.normal(0.0, 0.35, size=n_m)
            a_world[m_imu, 1] = 0.95 * np.cos(ph) + rng.normal(0.0, 0.35, size=n_m)
            a_world[m_imu, 2] = GRAVITY_STD + 0.35 * np.sin(ph) + rng.normal(0.0, 0.25, size=n_m)
            gyr_dev[m_imu] = rng.normal(0.0, 0.35, size=(n_m, 3))
            mag_dev[m_imu] += rng.normal(1.8, 1.2, size=(n_m, 3))
            prs_delta_track[m_prs] = cumulative_dp

        elif kind in ("ordinary", "moving_walk"):
            if submode == "quiet_glide" or kind == "moving_walk":
                # Flat moving walk / quiet standing on train platform: identical 2 s IMU to escalator, dP/dt = 0!
                a_world[m_imu, 0] = 0.12 * np.sin(2.0 * np.pi * 12.0 * tau_imu) + rng.normal(0.0, 0.12, size=n_m)
                a_world[m_imu, 1] = 0.12 * np.cos(2.0 * np.pi * 12.0 * tau_imu) + rng.normal(0.0, 0.12, size=n_m)
                a_world[m_imu, 2] = (
                    GRAVITY_STD + 0.13 * np.sin(2.0 * np.pi * 14.0 * tau_imu) + rng.normal(0.0, 0.12, size=n_m)
                )
                gyr_dev[m_imu] = rng.normal(0.0, 0.08, size=(n_m, 3))
            else:
                # Horizontal brake/turn/phone shake: large ||acc|| pulse purely horizontal (a_z_world ~= g), dP/dt = 0
                a_world[m_imu, 0] = 0.85 * np.sin(2.0 * np.pi * 0.4 * tau_imu) + rng.normal(0.0, 0.18, size=n_m)
                a_world[m_imu, 1] = 0.70 * np.cos(2.0 * np.pi * 0.4 * tau_imu) + rng.normal(0.0, 0.18, size=n_m)
                a_world[m_imu, 2] = GRAVITY_STD + rng.normal(0.0, 0.12, size=n_m)
                gyr_dev[m_imu] = rng.normal(0.0, 0.15, size=(n_m, 3))
            prs_delta_track[m_prs] = cumulative_dp

        # Pre-ride 2 s magnetic lobby signature for lobby re-ID
        if kind in ("elevator", "escalator") and spec.get("from_lobby"):
            m_pre = (t_imu_s >= ts - 2.5) & (t_imu_s < ts)
            if np.any(m_pre):
                l_med, l_jit = _lobby_mag_profile(building_key, spec["from_floor"], spec["from_lobby"])
                mag_dev[m_pre] = np.outer(np.full(int(np.sum(m_pre)), l_med), mag_dir) + rng.normal(
                    0.0, l_jit, size=(int(np.sum(m_pre)), 3)
                )

    prs_vals = base_pressure_hpa + prs_delta_track + rng.normal(0.0, 0.018, size=n_prs)

    # Optional subway train-entry pressure spike in station sessions
    if inject_train_spikes and total_s > 20.0:
        spike_t = 5.5
        spike_mask = np.abs(t_prs_s - spike_t) < 2.0
        prs_vals[spike_mask] += 0.36 * np.exp(-0.5 * ((t_prs_s[spike_mask] - spike_t) / 0.55) ** 2)

    # Vectorized time-varying GRV quaternions & world->device acceleration rotation
    wob = 0.30 if carry in ("pocket", "hand_swing") else 0.06
    rolls = base_roll + wob * np.sin(0.35 * t_imu_s)
    pitches = base_pitch + wob * np.cos(0.27 * t_imu_s)
    yaws = base_yaw + 0.45 * np.sin(0.11 * t_imu_s)
    grv_quats = _quats_from_euler_vec(rolls, pitches, yaws)
    # Periodic sign flip (-q == q) to exercise hemisphere alignment
    flip_mask = ((np.arange(n_imu) // 450) % 2) == 1
    grv_quats[flip_mask] *= -1.0
    acc_dev = _rot_world_to_device(a_world, grv_quats)

    out_dir.mkdir(parents=True, exist_ok=True)
    # Build all five file payloads in memory so ZIP generation never modifies or deletes any existing directory
    gap_start_s = inject_gap_s if inject_gap_s is not None else -10.0
    gap_end_s = gap_start_s + 0.80  # 0.8 s gap (> 0.5 s)

    sensor_lines = [",".join(SENSORS_HEADER) + "\n"]
    keep_imu = ~((t_imu_s >= gap_start_s) & (t_imu_s < gap_end_s))
    imu_idxs = np.flatnonzero(keep_imu)
    t_imu_ns = start_elapsed_ns + np.rint(t_imu_s * 1e9).astype(np.int64)
    for i in imu_idxs:
        te = int(t_imu_ns[i])
        tr = te + 2_000_000
        a0, a1, a2 = acc_dev[i]
        g0, g1, g2 = gyr_dev[i]
        m0, m1, m2 = mag_dev[i]
        q0, q1, q2, q3 = grv_quats[i]
        sensor_lines.append(
            f"ACC,{te},{tr},{a0:.5f},{a1:.5f},{a2:.5f},,3\n"
            f"GYR,{te},{tr},{g0:.5f},{g1:.5f},{g2:.5f},,3\n"
            f"MAG,{te},{tr},{m0:.4f},{m1:.4f},{m2:.4f},,3\n"
            f"GRV,{te},{tr},{q0:.6f},{q1:.6f},{q2:.6f},{q3:.6f},3\n"
        )

    keep_prs = ~((t_prs_s >= gap_start_s) & (t_prs_s < gap_end_s))
    prs_idxs = np.flatnonzero(keep_prs)
    t_prs_ns = start_elapsed_ns + np.rint(t_prs_s * 1e9).astype(np.int64)
    for j in prs_idxs:
        te = int(t_prs_ns[j])
        tr = te + 3_000_000
        sensor_lines.append(f"PRS,{te},{tr},{prs_vals[j]:.4f},,,,3\n")
    sensors_text = "".join(sensor_lines)

    # Write wifi.csv and scans.csv (simulating S25 Ultra dual-band sweep: 2.4 GHz ~5.5 s lag, 5 GHz ~0.15 s lag)
    wifi_lines = [",".join(WIFI_HEADER) + "\n"]
    scan_lines = [",".join(SCANS_HEADER) + "\n"]
    scan_id = 0

    scan_times: List[Tuple[float, str, str, str, str]] = []  # (t_recv_s, floor, lobby, source, mode)
    for spec in event_specs:
        if spec["kind"] in ("elevator", "escalator") and spec.get("from_lobby"):
            # Pre-boarding completed scan (~1.0 s before boarding)
            scan_times.append((max(1.0, spec["t_start_s"] - 1.0), spec["from_floor"], spec["from_lobby"], "active", "dualband"))
            # Stale decoy scan (>20 s old -> excluded across 5/10/15/20 s windows)
            scan_times.append((max(1.0, spec["t_start_s"] - 0.5), "99", "stale_decoy", "passive", "stale"))
            # Post-boarding scan (t_recv > t_board even though t_seen < t_board -> must be rejected!)
            scan_times.append((spec["t_start_s"] + 0.6, "98", "future_decoy", "passive", "post_board"))
    scan_times.sort(key=lambda x: x[0])

    # Respect 120s <= 4 active scans throttle rule in validate_session.py!
    active_ts_hist: List[int] = []
    for t_scan_s, fl, lob, src, mode in scan_times:
        scan_id += 1
        t_rec_ns = start_elapsed_ns + int(round(t_scan_s * 1e9))
        use_src = src
        if use_src == "active":
            recent = [t for t in active_ts_hist if t_rec_ns - t < 120_000_000_000]
            if len(recent) >= 4:
                use_src = "passive"
            else:
                active_ts_hist.append(t_rec_ns)
        t_req_ns = t_rec_ns - 5_800_000_000 if use_src == "active" else -1
        scan_lines.append(
            f"{scan_id},{'' if t_req_ns < 0 else t_req_ns},{t_rec_ns},{use_src},{'true' if mode != 'stale' else 'false'},ok\n"
        )
        for ap_idx, (ap_id, base_rssi) in enumerate(_lobby_ap_pool(building_key, fl, lob)):
            rssi = int(base_rssi + rng.integers(-3, 4))
            if mode == "stale":
                age_from_recv_ns = 25_000_000_000
                freq = 2437
            elif mode == "post_board":
                age_from_recv_ns = 1_200_000_000  # t_seen is before t_board, but t_recv is AFTER t_board!
                freq = 5180
            elif ap_idx < 3:
                # 2.4 GHz APs visited ~5.3-5.9 s before scan completion (total age from t_board ~6.5 s)
                age_from_recv_ns = int(rng.integers(5_300_000_000, 5_900_000_000))
                freq = 2412 + ap_idx * 25
            else:
                # 5 GHz APs visited ~0.1-0.2 s before scan completion (total age from t_board ~1.1 s)
                age_from_recv_ns = int(rng.integers(100_000_000, 250_000_000))
                freq = 5180 + (ap_idx - 3) * 40
            t_seen_us = max(0, (t_rec_ns - age_from_recv_ns) // 1000)
            wifi_lines.append(f"{scan_id},{t_rec_ns},{t_seen_us},{ap_id},{rssi},{freq},0\n")

    wifi_text = "".join(wifi_lines)
    scans_text = "".join(scan_lines)

    # Write events.csv
    ev_lines = [",".join(EVENTS_HEADER) + "\n"]
    for idx, spec in enumerate(event_specs, start=1):
        eid = f"{session_id}_evt_{idx:02d}"
        ts_ns = start_elapsed_ns + int(round(spec["t_start_s"] * 1e9))
        te_ns = start_elapsed_ns + int(round(spec["t_end_s"] * 1e9))
        fl_from = spec.get("from_floor", "")
        fl_to = spec.get("to_floor", "")
        lob_from = spec.get("from_lobby", "")
        lob_to = spec.get("to_lobby", "")
        direction = spec.get("direction", "")

        if include_revision_and_tombstone and idx == 1:
            ev_lines.append(
                f"{eid},{ts_ns - 500_000_000},{te_ns},{spec['kind']},{fl_from},{fl_to},"
                f"{lob_from},{lob_to},{carry},{direction},button,500,1\n"
            )
            ev_lines.append(
                f"{eid},{ts_ns},{te_ns},{spec['kind']},{fl_from},{fl_to},"
                f"{lob_from},{lob_to},{carry},{direction},edit,100,2\n"
            )
        else:
            ev_lines.append(
                f"{eid},{ts_ns},{te_ns},{spec['kind']},{fl_from},{fl_to},"
                f"{lob_from},{lob_to},{carry},{direction},button,100,1\n"
            )

    if include_revision_and_tombstone:
        del_id = f"{session_id}_evt_deleted"
        ev_lines.append(
            f"{del_id},{start_elapsed_ns + 2_000_000_000},{start_elapsed_ns + 5_000_000_000},"
            f"elevator,1,2,,,{carry},up,button,100,1\n"
        )
        ev_lines.append(
            f"{del_id},{start_elapsed_ns + 2_000_000_000},{start_elapsed_ns + 5_000_000_000},"
            f"deleted,1,2,,,{carry},up,edit,100,2\n"
        )

    events_text = "".join(ev_lines)

    # Write session.json
    meta = {
        "schema_version": 1,
        "synthetic": True,
        "session_id": session_id,
        "building_id": building_key,
        "building_name": building_key,
        "split_role": split_role,
        "start_floor": "1",
        "start_lobby": "east_lobby",
        "carry": carry,
        "start_kst": start_kst,
        "start_wall_ms": 1796000000000 + int(seed) * 1000,
        "start_elapsed_ns": start_elapsed_ns,
        "end_elapsed_ns": end_elapsed_ns,
        "end_status": "completed",
        "device": {"model": "SYNTHETIC_SM-S938N", "one_ui": "8.5", "sdk_int": 36},
        "sensors": [],
        "wake_lock_used": True,
        "permissions": {"fine_location": True, "wifi_state": True},
        "sync_beeps": [{"kind": "start", "t_elapsed_ns": start_elapsed_ns + 1_500_000_000}],
    }
    meta_text = json.dumps(meta, indent=2, ensure_ascii=False)

    payloads = {
        "session.json": meta_text,
        "sensors.csv": sensors_text,
        "wifi.csv": wifi_text,
        "scans.csv": scans_text,
        "events.csv": events_text,
    }

    if as_zip:
        zpath = out_dir / f"{session_id}.zip"
        with zipfile.ZipFile(zpath, "w", compression=zipfile.ZIP_DEFLATED) as zf:
            for fname, content in payloads.items():
                zf.writestr(f"{session_id}/{fname}", content.encode("utf-8"))
        return zpath

    sess_dir = out_dir / session_id
    sess_dir.mkdir(parents=True, exist_ok=True)
    for fname, content in payloads.items():
        (sess_dir / fname).write_text(content, encoding="utf-8")
    return sess_dir


def generate_full_synthetic_dataset(out_dir: Path, seed: int = 100) -> Path:
    """Generate a full multi-building synthetic dataset for the 4-station route
    (bupyeong_stn, dongam_stn, baegun_stn, and external test ganseok_stn)."""
    out_dir = Path(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)

    a1_schedule = [
        {"kind": "wait", "duration_s": 12.0, "gap_before_s": 6.0, "from_floor": "1", "to_floor": "1"},
        {"kind": "elevator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 3, "from_floor": "1", "to_floor": "4", "from_lobby": "east_lobby"},
        {"kind": "stairs", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "down", "delta_floors": 1, "from_floor": "4", "to_floor": "3"},
        {"kind": "pass", "duration_s": 10.0, "gap_before_s": 6.0, "from_floor": "3", "to_floor": "3"},
        {"kind": "elevator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "down", "delta_floors": 2, "from_floor": "3", "to_floor": "1", "from_lobby": "west_lobby"},
        {"kind": "ordinary", "submode": "quiet_glide", "duration_s": 10.0, "gap_before_s": 6.0, "from_floor": "1", "to_floor": "1"},
        {"kind": "elevator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 3, "from_floor": "1", "to_floor": "4", "from_lobby": "west_lobby"},
        {"kind": "elevator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "down", "delta_floors": 3, "from_floor": "4", "to_floor": "1", "from_lobby": "east_lobby"},
    ]

    a2_schedule = [
        {"kind": "pass", "duration_s": 10.0, "gap_before_s": 6.0, "from_floor": "1", "to_floor": "1"},
        {"kind": "escalator", "duration_s": 16.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 1, "from_floor": "1", "to_floor": "2", "from_lobby": "gate_a"},
        {"kind": "ordinary", "submode": "quiet_glide", "duration_s": 12.0, "gap_before_s": 6.0, "from_floor": "2", "to_floor": "2"},
        {"kind": "escalator", "duration_s": 16.0, "gap_before_s": 6.0, "direction": "down", "delta_floors": 1, "from_floor": "2", "to_floor": "1", "from_lobby": "gate_b"},
        {"kind": "stairs", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 1, "from_floor": "1", "to_floor": "2"},
        {"kind": "wait", "duration_s": 12.0, "gap_before_s": 6.0, "from_floor": "2", "to_floor": "2"},
        {"kind": "escalator", "duration_s": 16.0, "gap_before_s": 6.0, "direction": "down", "delta_floors": 1, "from_floor": "2", "to_floor": "1", "from_lobby": "gate_b"},
    ]

    b_schedule = [
        {"kind": "wait", "duration_s": 14.0, "gap_before_s": 6.0, "from_floor": "1", "to_floor": "1"},
        {"kind": "elevator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2, "from_floor": "1", "to_floor": "3"},
        {"kind": "ordinary", "submode": "quiet_glide", "duration_s": 14.0, "gap_before_s": 6.0, "from_floor": "3", "to_floor": "3"},
        {"kind": "stairs", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "down", "delta_floors": 1, "from_floor": "3", "to_floor": "2"},
        {"kind": "escalator", "duration_s": 16.0, "gap_before_s": 6.0, "direction": "down", "delta_floors": 1, "from_floor": "2", "to_floor": "1"},
        {"kind": "pass", "duration_s": 12.0, "gap_before_s": 6.0, "from_floor": "1", "to_floor": "1"},
        {"kind": "elevator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2, "from_floor": "1", "to_floor": "3"},
        {"kind": "escalator", "duration_s": 28.0, "gap_before_s": 6.0, "direction": "down", "delta_floors": 2, "from_floor": "3", "to_floor": "1"},
        {"kind": "wait", "duration_s": 12.0, "gap_before_s": 6.0, "from_floor": "1", "to_floor": "1"},
        {"kind": "elevator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2, "from_floor": "1", "to_floor": "3"},
        {"kind": "escalator", "duration_s": 28.0, "gap_before_s": 6.0, "direction": "down", "delta_floors": 2, "from_floor": "3", "to_floor": "1"},
    ]

    configs = [
        ("bupyeong_train_01", "bupyeong_stn", "2026-12-05T10:00:00+09:00", "train", "hand_view", a1_schedule, False, False),
        ("bupyeong_train_02", "bupyeong_stn", "2026-12-06T10:00:00+09:00", "train", "pocket", a1_schedule, False, True),
        ("dongam_train_01", "dongam_stn", "2026-12-05T14:00:00+09:00", "train", "hand_swing", a2_schedule, True, False),
        ("dongam_train_02", "dongam_stn", "2026-12-06T14:00:00+09:00", "train", "pocket", a2_schedule, True, False),
        ("baegun_val_01", "baegun_stn", "2026-12-07T10:00:00+09:00", "val", "pocket", a1_schedule, False, False),
        ("baegun_val_02", "baegun_stn", "2026-12-07T14:00:00+09:00", "val", "hand_swing", a2_schedule, True, False),
        ("bupyeong_test_01", "bupyeong_stn", "2026-12-08T10:00:00+09:00", "test_internal", "bag", a1_schedule, False, False),
        ("dongam_test_01", "dongam_stn", "2026-12-08T14:00:00+09:00", "test_internal", "pocket", a2_schedule, True, True),
        ("b_ext_01", "ganseok_stn", "2026-12-09T10:00:00+09:00", "test_external", "pocket", b_schedule, True, False),
        ("b_ext_02", "ganseok_stn", "2026-12-10T10:00:00+09:00", "test_external", "hand_swing", b_schedule, True, False),
    ]

    for i, (sid, bldg, kst, role, carry, sched, spikes, as_zip) in enumerate(configs):
        generate_synthetic_session(
            out_dir=out_dir,
            session_id=sid,
            building_key=bldg,
            start_kst=kst,
            split_role=role,
            carry=carry,
            schedule=sched,
            seed=seed + i * 7,
            base_pressure_hpa=1012.0 + (i % 4) * 1.3,
            inject_gap_s=4.0 if i == 0 else None,
            inject_train_spikes=spikes,
            include_revision_and_tombstone=(i == 0),
            as_zip=as_zip,
        )
    return out_dir


def main() -> int:
    ap = argparse.ArgumentParser(description="Generate synthetic Gil-Teuim sessions in Android logger format")
    ap.add_argument("--out", required=True, help="Destination directory for synthetic sessions")
    ap.add_argument("--seed", type=int, default=100, help="Random seed")
    args = ap.parse_args()
    generate_full_synthetic_dataset(Path(args.out), seed=args.seed)
    print(f"Synthetic dataset generated at: {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
