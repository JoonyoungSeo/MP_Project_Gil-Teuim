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


def test_receipt_time_cutoff_enforced_in_preprocess(tmp_path: Path) -> None:
    """A sample measured before t_decision but received AFTER t_decision must not leak into features."""
    sched = [{"kind": "elevator", "duration_s": 12.0, "gap_before_s": 8.0, "direction": "up", "delta_floors": 2}]
    sdir = generate_synthetic_session(
        tmp_path,
        session_id="sess_recv_cutoff",
        building_key="inha_60th",
        start_kst="2026-12-05T10:00:00+09:00",
        split_role="train",
        carry="pocket",
        schedule=sched,
        seed=19,
    )
    sess = load_sessions(sdir)[0]
    prep0 = preprocess_session(sess)
    wins0 = build_session_windows(sess, prep0)
    w = wins0[6]
    t_dec = w.t_end_ns

    # Delay receipt of the last ACC sample strictly BEFORE t_dec so t_event < t_dec < t_recv
    acc = sess.sensors["ACC"]
    before_idx = int(np.flatnonzero(acc.t_event_ns <= t_dec)[-1])
    acc.t_recv_ns[before_idx] = t_dec + 50_000_000  # delivered 50 ms AFTER decision time
    acc.values[before_idx] = np.array([500.0, 500.0, 500.0])

    prep1 = preprocess_session(sess)
    # Grid samples that depend on `before_idx` must have src_max_ns > t_dec and therefore be masked out
    cfg = FeatureConfig("full", use_gravity=True, use_pressure=True, use_context_8s=True)
    feats1 = extract_window_features(prep1, w, cfg)
    # If the late-delivered +500 m/s^2 sample had leaked, acc_mag_max/range would explode > 500
    assert np.isfinite(feats1[0])
    assert feats1[3] < 50.0  # acc_mag_range unaffected by late-received sample


def test_decoder_confirmation_latency_and_binary_export_and_reid_guards(tmp_path: Path) -> None:
    """Verify decoder t_confirm_ns latency, binary logreg sigmoid export, untuned no-val, and re-ID cohort rules."""
    from analysis.decoding import DecodingParams, decode_session_events
    from analysis.export_model import export_model_bundle, verify_model_scalar_inference
    from analysis.metrics import evaluate_events
    from analysis.models import fit_and_tune_classifier
    from analysis.reid import evaluate_lobby_reid, fit_lobby_reid_model
    from analysis.schema import EventRecord, PredictedEvent, WindowRecord

    # 1. Decoder confirmation latency: 3 windows of 2 s with min_duration_s = 6.0 s -> confirms at 6.0 s!
    t0 = 100_000_000_000
    ws = [
        WindowRecord("s1", "inha_60th", "val", i, t0 + i * 2_000_000_000, t0 + (i + 1) * 2_000_000_000,
                     t0 + (2 * i + 1) * 1_000_000_000, i * 200, (i + 1) * 200, "elevator", "elevator", "e1", False, False)
        for i in range(4)
    ]
    probs = np.array([[0.05, 0.90, 0.05]] * 4, dtype=np.float64)
    dec = decode_session_events(ws, probs, DecodingParams(0.5, 0.5, min_duration_s=6.0, max_merge_gap_s=2.0))
    assert len(dec) == 1
    assert dec[0].t_confirm_ns == t0 + 6_000_000_000

    # Gap-merged event [0,2] + gap[2,4] + [4,6] with min_duration_s=6.0 -> confirms at 6.0 s
    probs_gap = np.array([
        [0.05, 0.90, 0.05],
        [0.90, 0.05, 0.05],
        [0.05, 0.90, 0.05],
        [0.90, 0.05, 0.05],
    ], dtype=np.float64)
    dec_gap = decode_session_events(ws, probs_gap, DecodingParams(0.5, 0.5, min_duration_s=6.0, max_merge_gap_s=2.0))
    assert len(dec_gap) == 1
    assert dec_gap[0].t_confirm_ns == t0 + 6_000_000_000

    # 2. Binary logistic regression (only neither=0 and elevator=1) + empty val -> untuned default + exact sigmoid export
    rng = np.random.default_rng(3)
    X_bin = np.vstack([rng.normal(-1.0, 0.5, size=(30, 4)), rng.normal(1.0, 0.5, size=(30, 4))])
    y_bin = np.array([0] * 30 + [1] * 30, dtype=np.int64)
    cfg = FeatureConfig("baseline", False, False, False)
    m_bin = fit_and_tune_classifier(
        X_bin, y_bin, np.empty((0, 4)), np.array([], dtype=np.int64),
        cfg=cfg, feature_names=["f0", "f1", "f2", "f3"], classifier_type="logreg",
    )
    assert m_bin.tuned_on_val is False
    assert m_bin.val_pos_f1 is None
    assert m_bin.best_params.get("untuned_default") is True
    summ = m_bin.freeze_summary()
    assert summ["prob_link"] == "sigmoid"
    assert summ["fitted_classes"] == [0, 1]

    # Verify binary sigmoid scalar inference matches sklearn predict_proba on a synthetic vector
    mp = tmp_path / "bin_model.json"
    vp = tmp_path / "bin_vecs.json"
    import json
    mp.write_text(json.dumps({**summ, "decoding": DecodingParams().to_dict()}), encoding="utf-8")
    test_x = np.array([[0.0, 0.0, 0.0, 0.0], [1.5, 0.5, -0.2, 1.0]])
    exp_p = m_bin.predict_proba(test_x)
    vp.write_text(json.dumps({
        "vectors": [
            {"expected": {"features": test_x[i].tolist(), "probabilities": exp_p[i].tolist()}}
            for i in range(len(test_x))
        ]
    }), encoding="utf-8")
    verified, err = verify_model_scalar_inference(mp, vp, atol=1e-6)
    assert verified is True and err is not None and err < 1e-6

    # 3. Re-ID strict A1 cohort, zero-ride FP precision penalty, blank start_floor abstain, and all-true-rides denominator
    a1_train_dir = generate_synthetic_session(
        tmp_path, "a1_tr", "inha_60th", "2026-12-05T10:00:00+09:00", "train", "hand_view",
        [{"kind": "elevator", "duration_s": 12.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2,
          "from_floor": "1", "to_floor": "3", "from_lobby": "east_lobby"},
         {"kind": "elevator", "duration_s": 12.0, "gap_before_s": 6.0, "direction": "down", "delta_floors": 2,
          "from_floor": "3", "to_floor": "1", "from_lobby": "west_lobby"}],
        seed=31,
    )
    a2_only_dir = generate_synthetic_session(
        tmp_path, "a2_te", "inha_univ_stn", "2026-12-08T10:00:00+09:00", "test_internal", "pocket",
        [{"kind": "escalator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 1,
          "from_floor": "1", "to_floor": "2", "from_lobby": "gate_a"}],
        seed=32,
    )
    a1_zero_ride_dir = generate_synthetic_session(
        tmp_path, "a1_stairs_only", "inha_60th", "2026-12-08T11:00:00+09:00", "test_internal", "pocket",
        [{"kind": "stairs", "duration_s": 12.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 1,
          "from_floor": "1", "to_floor": "2"}],
        seed=33,
    )
    a1_blank_floor_dir = generate_synthetic_session(
        tmp_path, "a1_blank_sf", "inha_60th", "2026-12-08T12:00:00+09:00", "test_internal", "pocket",
        [{"kind": "elevator", "duration_s": 12.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2,
          "from_floor": "1", "to_floor": "3", "from_lobby": "east_lobby"}],
        seed=34,
    )
    s_tr = load_sessions(a1_train_dir)[0]
    s_a2 = load_sessions(a2_only_dir)[0]
    s_zero = load_sessions(a1_zero_ride_dir)[0]
    s_blank = load_sessions(a1_blank_floor_dir)[0]
    s_blank.start_floor = ""  # blank session start_floor -> must abstain, never peek at gt event!

    preps = {s.session_id: preprocess_session(s) for s in (s_tr, s_a2, s_zero, s_blank)}
    reid_m = fit_lobby_reid_model([s_tr], preps, target_building="inha_60th")
    assert reid_m is not None
    # A2-only test split must NOT be evaluated as inha_60th
    r_a2 = evaluate_lobby_reid(reid_m, [s_a2], preps, {}, target_building="inha_60th")
    assert r_a2["available"] is False

    # Blank start_floor must abstain (0 arrival correct, 0 auto proposals -> undefined precision, 0% auto rate)
    ev_b = s_blank.events[0]
    pred_b = [PredictedEvent(s_blank.session_id, "elevator", ev_b.t_start_ns, ev_b.t_end_ns, 0.9, 6, ev_b.t_end_ns)]
    r_blank = evaluate_lobby_reid(reid_m, [s_blank], preps, {s_blank.session_id: pred_b}, target_building="inha_60th")
    assert r_blank["arrival_floor_accuracy"] == 0.0
    assert r_blank["n_auto_proposed_total"] == 0
    assert r_blank["lobby_auto_rate"] == 0.0
    assert r_blank["lobby_auto_precision"] is None

    # Zero-ride session with a false-positive elevator detection must still count in precision denominator!
    st_ev = s_zero.events[0]
    fp_pred = [PredictedEvent(s_zero.session_id, "elevator", st_ev.t_start_ns, st_ev.t_end_ns, 0.9, 6, st_ev.t_end_ns)]
    r_zero = evaluate_lobby_reid(reid_m, [s_zero], preps, {s_zero.session_id: fp_pred}, target_building="inha_60th")
    assert r_zero["n_auto_proposed_total"] >= 1
    assert r_zero["lobby_auto_precision"] == 0.0
    assert r_zero["arrival_floor_accuracy"] is None
    assert r_zero["lobby_auto_rate"] is None



