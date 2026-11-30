"""Unit tests for loader, strict causality, >0.5 s gap masking, and GRV quaternion rotation."""

from __future__ import annotations

import copy
from pathlib import Path

import numpy as np
import pytest

from analysis.features import FeatureConfig, extract_window_features
from analysis.loader import load_sessions
from analysis.preprocess import GRAVITY_STD, preprocess_session, rotate_acc_to_world
from analysis.synthetic import _quat_from_euler, _rot_world_to_device, generate_synthetic_session
from analysis.windowing import build_session_windows


def test_quaternion_rotation_invariance_across_orientations() -> None:
    """Any arbitrary phone orientation at rest or under vertical impulse must recover world Z acceleration."""
    orientations = [
        (0.0, 0.0, 0.0),          # flat face up
        (np.pi / 2, 0.0, 0.0),    # upright portrait
        (0.0, np.pi / 2, 0.0),    # landscape
        (np.pi, 0.0, 0.5),        # upside down
        (1.37, -0.82, 2.41),      # arbitrary pocket tilt
    ]
    a_world_true = np.array([0.4, -0.3, GRAVITY_STD + 1.15], dtype=np.float64)

    for roll, pitch, yaw in orientations:
        q = _quat_from_euler(roll, pitch, yaw)
        a_dev = _rot_world_to_device(a_world_true, q)
        for sign in (1.0, -1.0):  # q and -q represent identical rotation
            aw, az, ah = rotate_acc_to_world(a_dev[None, :], (sign * q)[None, :])
            np.testing.assert_allclose(aw[0], a_world_true, atol=1e-6)
            assert abs(az[0] - (GRAVITY_STD + 1.15)) < 1e-6
            assert abs(ah[0] - np.hypot(0.4, -0.3)) < 1e-6


def test_loader_revisions_tombstone_zip_and_gap_masking(tmp_path: Path) -> None:
    """Verify ZIP loading, latest-revision resolution, tombstone removal, and >0.5 s gap NaN masking."""
    sched = [
        {"kind": "elevator", "duration_s": 12.0, "gap_before_s": 8.0, "direction": "up", "delta_floors": 2, "from_floor": "1", "to_floor": "3", "from_lobby": "east_lobby"},
    ]
    zpath = generate_synthetic_session(
        out_dir=tmp_path,
        session_id="sess_zip_gap",
        building_key="inha_60th",
        start_kst="2026-12-05T10:00:00+09:00",
        split_role="train",
        carry="pocket",
        schedule=sched,
        seed=7,
        inject_gap_s=5.0,  # 0.8 s gap from t=5.0s to t=5.8s (> 0.5 s)
        include_revision_and_tombstone=True,
        as_zip=True,
    )
    assert zpath.suffix == ".zip"

    sessions = load_sessions(zpath)
    assert len(sessions) == 1
    s = sessions[0]
    assert s.session_id == "sess_zip_gap"
    assert s.is_synthetic is True

    # Revision 2 kept, deleted tombstone removed -> only 1 active event
    assert len(s.events) == 1
    assert s.events[0].revision == 2
    assert s.events[0].source == "edit"
    assert s.events[0].kind == "elevator"

    # Sensor quality stats detected the >0.5 s gap
    assert s.quality.sensor_stats["ACC"]["gaps_over_500ms"] >= 1
    assert s.quality.sensor_stats["PRS"]["gaps_over_500ms"] >= 1
    assert not s.quality.unit_warnings

    # Preprocessing must mark interior of the 0.8 s gap (5.0..5.8 s) as NaN, never interpolating across it!
    prep = preprocess_session(s)
    t_rel = (prep.t_grid_ns - s.start_elapsed_ns) * 1e-9
    inside_gap = (t_rel > 5.05) & (t_rel < 5.75)
    assert np.any(inside_gap)
    assert np.all(np.isnan(prep.acc[inside_gap]))
    assert np.all(np.isnan(prep.gyr[inside_gap]))
    assert np.all(np.isnan(prep.mag[inside_gap]))
    assert np.all(np.isnan(prep.grv[inside_gap]))
    # For causal ZOH pressure, after 0.5 s without a new sample (> 5.5 s), it must be NaN
    prs_stale_gap = (t_rel > 5.55) & (t_rel < 5.75)
    assert np.all(np.isnan(prep.prs[prs_stale_gap]))


def test_strict_causality_no_future_leakage(tmp_path: Path) -> None:
    """Mutating ALL raw sensor samples strictly after t_decision must not change features at t_decision."""
    sched = [
        {"kind": "elevator", "duration_s": 14.0, "gap_before_s": 8.0, "direction": "up", "delta_floors": 3, "from_floor": "1", "to_floor": "4"},
    ]
    sdir = generate_synthetic_session(
        out_dir=tmp_path,
        session_id="sess_causal",
        building_key="inha_60th",
        start_kst="2026-12-05T10:00:00+09:00",
        split_role="train",
        carry="pocket",
        schedule=sched,
        seed=11,
        as_zip=False,
    )
    sess_orig = load_sessions(sdir)[0]
    prep_orig = preprocess_session(sess_orig)
    windows_orig = build_session_windows(sess_orig, prep_orig)
    assert len(windows_orig) >= 12

    target_w = windows_orig[10]  # t_end around 22 s (full 8 s history)
    t_dec = target_w.t_end_ns
    cfg_full = FeatureConfig("full", use_gravity=True, use_pressure=True, use_context_8s=True)
    feat_orig = extract_window_features(prep_orig, target_w, cfg_full)

    # Create a mutated copy where EVERY sensor sample strictly after t_dec is corrupted dramatically
    sess_mut = copy.deepcopy(sess_orig)
    for stype, stream in sess_mut.sensors.items():
        future = stream.t_event_ns > t_dec
        assert np.any(future), f"Expected future samples for {stype}"
        if stype == "GRV":
            stream.values[future] = np.array([0.5, 0.5, 0.5, 0.5])
        else:
            stream.values[future] += 999.0

    prep_mut = preprocess_session(sess_mut)
    windows_mut = build_session_windows(sess_mut, prep_mut)
    feat_mut = extract_window_features(prep_mut, windows_mut[10], cfg_full)

    np.testing.assert_allclose(feat_mut, feat_orig, rtol=0.0, atol=0.0, equal_nan=True)


def test_raw_kind_mapping_includes_moving_walk() -> None:
    """Verify stairs, wait, pass, ordinary, moving_walk all map to neither during evaluation."""
    from analysis.schema import map_kind_to_target

    assert map_kind_to_target("elevator") == "elevator"
    assert map_kind_to_target("escalator") == "escalator"
    for neg in ("stairs", "wait", "pass", "ordinary", "moving_walk"):
        assert map_kind_to_target(neg) == "neither"


def test_wifi_reid_causality_dualband_and_empty_wifi(tmp_path: Path) -> None:
    """Verify S25 Ultra Wi-Fi lookback (default 15 s, 5/10/20 s sensitivity), post-boarding block, and empty wifi.csv."""
    from analysis.reid import extract_fresh_wifi_top_aps
    from analysis.schema import WifiObs

    t_board = 200_000_000_000  # 200.0 s
    obs = [
        # 5 GHz AP from scan completed 1 s before boarding, seen 1.1 s before boarding -> included in 5/10/15/20 s
        WifiObs(1, t_board - 1_000_000_000, (t_board - 1_100_000_000) // 1000, "ap_5g", -55, 5180, False),
        # 2.4 GHz AP from SAME pre-boarding scan, seen 6.5 s before boarding -> excluded at 5 s, included at 10/15/20 s
        WifiObs(1, t_board - 1_000_000_000, (t_board - 6_500_000_000) // 1000, "ap_24g", -50, 2412, False),
        # Older AP seen 18 s before boarding -> excluded at 15 s, included at 20 s
        WifiObs(2, t_board - 12_000_000_000, (t_board - 18_000_000_000) // 1000, "ap_18s", -48, 2437, False),
        # Post-boarding scan (t_recv > t_board) even though t_seen < t_board -> STRICTLY FORBIDDEN at every window!
        WifiObs(3, t_board + 500_000_000, (t_board - 500_000_000) // 1000, "ap_future_leak", -40, 5220, False),
    ]

    aps_5 = extract_fresh_wifi_top_aps(obs, t_board, max_age_s=5.0)
    aps_10 = extract_fresh_wifi_top_aps(obs, t_board, max_age_s=10.0)
    aps_15 = extract_fresh_wifi_top_aps(obs, t_board, max_age_s=15.0)
    aps_20 = extract_fresh_wifi_top_aps(obs, t_board, max_age_s=20.0)

    assert set(aps_5.keys()) == {"ap_5g"}
    assert set(aps_10.keys()) == {"ap_5g", "ap_24g"}
    assert set(aps_15.keys()) == {"ap_5g", "ap_24g"}
    assert set(aps_20.keys()) == {"ap_5g", "ap_24g", "ap_18s"}
    for m in (aps_5, aps_10, aps_15, aps_20):
        assert "ap_future_leak" not in m

    # Reduced-mode session (location permission denied -> empty wifi.csv) must load cleanly without crashing
    sched = [{"kind": "elevator", "duration_s": 10.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2}]
    sdir = generate_synthetic_session(
        tmp_path,
        session_id="sess_no_wifi",
        building_key="inha_60th",
        start_kst="2026-12-05T10:00:00+09:00",
        split_role="train",
        carry="hand_view",
        schedule=sched,
        seed=55,
    )
    (sdir / "wifi.csv").write_text("", encoding="utf-8")
    (sdir / "scans.csv").write_text("", encoding="utf-8")
    loaded = load_sessions(sdir)
    assert len(loaded) == 1
    assert loaded[0].wifi == []
    assert loaded[0].scans == []


