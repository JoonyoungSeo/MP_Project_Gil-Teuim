"""Targeted regression tests for PR #1 round-2 review findings (9 items)."""

from __future__ import annotations

import json
from pathlib import Path

import numpy as np

from analysis.loader import load_sessions
from analysis.metrics import evaluate_events, evaluate_h1_preregistration, paired_session_bootstrap
from analysis.preprocess import preprocess_session
from analysis.reid import _score_lobby_candidates, fit_lobby_reid_model
from analysis.run import run_pipeline
from analysis.synthetic import generate_full_synthetic_dataset, generate_synthetic_session
from analysis.windowing import build_session_windows


def test_zip_generator_preserves_existing_directory_files(tmp_path: Path) -> None:
    """Generating a ZIP fixture must never delete pre-existing files in `out_dir / session_id`."""
    existing_dir = tmp_path / "sess_keep"
    existing_dir.mkdir()
    notes = existing_dir / "field-notes.txt"
    notes.write_text("important collector notes", encoding="utf-8")

    zpath = generate_synthetic_session(
        tmp_path,
        session_id="sess_keep",
        building_key="inha_60th",
        start_kst="2026-12-05T10:00:00+09:00",
        split_role="train",
        carry="hand_view",
        schedule=[{"kind": "elevator", "duration_s": 10.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2}],
        seed=71,
        as_zip=True,
    )
    assert zpath.is_file()
    assert notes.is_file()
    assert notes.read_text(encoding="utf-8") == "important collector notes"


def test_freeze_hash_includes_secondary_no_hn_and_preprocessing(tmp_path: Path) -> None:
    """Changing wait -> ordinary in train (same 3-class target!) must alter freeze_hash via secondary detector."""
    data_dir = generate_full_synthetic_dataset(tmp_path / "data", seed=300)
    res1 = run_pipeline(data_dir, tmp_path / "out1", n_bootstrap=50, seed=42)
    m1 = json.loads((tmp_path / "out1" / "freeze_manifest.json").read_text(encoding="utf-8"))
    assert "preprocessing" in m1["payload"]
    assert m1["payload"]["preprocessing"]["max_gap_ns"] == 500_000_000
    assert m1["payload"]["secondary_no_hard_negatives"] is not None

    # Change `wait` to `ordinary` in bupyeong_train_01/events.csv: 3-class targets are identical,
    # so primary models stay identical, but the no-hard-negatives training set changes!
    ev_p = data_dir / "bupyeong_train_01" / "events.csv"
    ev_p.write_text(ev_p.read_text(encoding="utf-8").replace(",wait,", ",ordinary,"), encoding="utf-8")
    res2 = run_pipeline(data_dir, tmp_path / "out2", n_bootstrap=50, seed=42)
    assert res2["freeze_hash"] != res1["freeze_hash"]


def test_h1_fixed_bootstrap_spec_and_no_stairs_door_exposure(tmp_path: Path) -> None:
    """H1 requires exact (B=2000, seed=42) AND nonzero stairs/door exposure; otherwise withholds supported."""
    base_win = {"two_pos_macro_f1": 0.70}
    full_win = {"two_pos_macro_f1": 0.90}
    base_ev_ok = {
        "per_class": {"elevator": {"gt_total": 6, "recall": 0.8}, "escalator": {"gt_total": 6, "recall": 0.8}},
        "stairs_door_fp_per_hr": 20.0,
    }
    full_ev_ok = {
        "per_class": {"elevator": {"gt_total": 6, "recall": 0.9}, "escalator": {"gt_total": 6, "recall": 0.9}},
        "stairs_door_fp_per_hr": 5.0,
    }

    # Exact preregistered spec (B=2000, seed=42) -> supported
    boot_exact = {"n_bootstrap": 2000, "seed": 42, "window_pos_f1_diff": {"ci_low": 0.12, "ci_high": 0.25}}
    v_ok = evaluate_h1_preregistration(2, base_win, full_win, base_ev_ok, full_ev_ok, boot_exact)
    assert v_ok["verdict"] == "supported"

    # B=2001 -> exploratory_withheld
    boot_2001 = {"n_bootstrap": 2001, "seed": 42, "window_pos_f1_diff": {"ci_low": 0.12, "ci_high": 0.25}}
    v_2001 = evaluate_h1_preregistration(2, base_win, full_win, base_ev_ok, full_ev_ok, boot_2001)
    assert v_2001["verdict"] == "exploratory_withheld"

    # Non-preregistered seed=99 -> exploratory_withheld
    boot_seed99 = {"n_bootstrap": 2000, "seed": 99, "window_pos_f1_diff": {"ci_low": 0.12, "ci_high": 0.25}}
    v_s99 = evaluate_h1_preregistration(2, base_win, full_win, base_ev_ok, full_ev_ok, boot_seed99)
    assert v_s99["verdict"] == "exploratory_withheld"

    # Zero stairs/door exposure (None FP/hr) -> inconclusive (never supported!)
    base_ev_none = {**base_ev_ok, "stairs_door_fp_per_hr": None}
    full_ev_none = {**full_ev_ok, "stairs_door_fp_per_hr": None}
    v_no_exp = evaluate_h1_preregistration(2, base_win, full_win, base_ev_none, full_ev_none, boot_exact)
    assert v_no_exp["verdict"] == "inconclusive"
    assert v_no_exp["has_stairs_door_exposure"] is False


def test_aborted_short_b_session_excluded_and_unit_warning_surfaced(tmp_path: Path) -> None:
    """Aborted <2 s B session must not count toward 2-session minimum; unit warnings must surface in report & JSON."""
    # Single usable train session with ONLY elevator + wait (tests single-class no-hn skip too!)
    tr_dir = generate_synthetic_session(
        tmp_path / "data",
        session_id="a1_only_ev_wait",
        building_key="inha_60th",
        start_kst="2026-12-05T10:00:00+09:00",
        split_role="train",
        carry="hand_view",
        schedule=[
            {"kind": "wait", "duration_s": 10.0, "gap_before_s": 0.0, "from_floor": "1", "to_floor": "1"},
            {"kind": "elevator", "duration_s": 12.0, "gap_before_s": 0.0, "direction": "up", "delta_floors": 2, "from_floor": "1", "to_floor": "3", "from_lobby": "east_lobby"},
        ],
        seed=81,
    )
    # Trim session events so ALL windows are wait or elevator, and corrupt ACC to g-scale (~1.0) to trigger unit warning
    s_csv = tr_dir / "sensors.csv"
    out_lines = []
    for line in s_csv.read_text(encoding="utf-8").splitlines():
        if line.startswith("ACC,"):
            parts = line.split(",")
            for k in (3, 4, 5):
                parts[k] = f"{float(parts[k]) / 9.80665:.5f}"
            out_lines.append(",".join(parts))
        else:
            out_lines.append(line)
    s_csv.write_text("\n".join(out_lines) + "\n", encoding="utf-8")

    # Add a valid val session
    generate_synthetic_session(
        tmp_path / "data",
        session_id="a1_val",
        building_key="inha_60th",
        start_kst="2026-12-07T10:00:00+09:00",
        split_role="val",
        carry="pocket",
        schedule=[
            {"kind": "elevator", "duration_s": 12.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2, "from_floor": "1", "to_floor": "3"},
            {"kind": "escalator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "down", "delta_floors": 1, "from_floor": "3", "to_floor": "2"},
        ],
        seed=82,
    )

    # Add 1 usable B session + 1 aborted 1.0 s B session (0 windows!)
    generate_synthetic_session(
        tmp_path / "data",
        session_id="b_usable",
        building_key="ganseok_stn",
        start_kst="2026-12-09T10:00:00+09:00",
        split_role="test_external",
        carry="pocket",
        schedule=[
            {"kind": "elevator", "duration_s": 12.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2},
            {"kind": "escalator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "down", "delta_floors": 1},
        ],
        seed=83,
    )
    aborted_dir = tmp_path / "data" / "b_aborted_short"
    aborted_dir.mkdir(parents=True)
    t0 = 900_000_000_000
    (aborted_dir / "session.json").write_text(json.dumps({
        "schema_version": 1, "synthetic": True, "session_id": "b_aborted_short",
        "building_id": "ganseok_stn", "building_name": "ganseok_stn", "split_role": "test_external",
        "start_floor": "1", "start_lobby": "", "carry": "pocket",
        "start_kst": "2026-12-10T10:00:00+09:00", "start_wall_ms": 1796500000000,
        "start_elapsed_ns": t0, "end_elapsed_ns": t0 + 1_000_000_000, "end_status": "aborted",
        "device": {"model": "SYNTHETIC_SM-S938N", "one_ui": "8.5"}, "sensors": [],
        "wake_lock_used": True, "permissions": {},
    }), encoding="utf-8")
    (aborted_dir / "sensors.csv").write_text(
        f"type,t_event_ns,t_recv_ns,v0,v1,v2,v3,accuracy\n"
        f"ACC,{t0},{t0+1000},0,0,9.81,,3\nACC,{t0+500_000_000},{t0+500_001_000},0,0,9.81,,3\n",
        encoding="utf-8",
    )
    (aborted_dir / "events.csv").write_text(
        "event_id,t_start_ns,t_end_ns,kind,from_floor,to_floor,from_lobby,to_lobby,carry,direction,source,uncertainty_ms,revision\n",
        encoding="utf-8",
    )

    out_l = tmp_path / "out_l"
    res_l = run_pipeline(tmp_path / "data", out_l, n_bootstrap=50, seed=42)
    # Unit warning on ACC in g-scale must surface in both results.json and report.md
    row_a1 = [r for r in res_l["session_quality_rows"] if r["session_id"] == "a1_only_ev_wait"][0]
    assert any("ACC median norm" in w for w in row_a1["unit_warnings"])
    assert "ACC median norm" in (out_l / "report.md").read_text(encoding="utf-8")

    # Unlock B: aborted short session has 0 windows -> only 1 evaluable B session enters H1 & bootstrap!
    out_u = tmp_path / "out_u"
    res_u = run_pipeline(
        tmp_path / "data", out_u, unlock_external_test=True,
        freeze_manifest_path=out_l / "freeze_manifest.json", n_bootstrap=2000, seed=42,
    )
    assert res_u["h1_preregistration_verdict"]["n_sessions"] == 1
    assert res_u["bootstrap_vs_baseline"]["test_external"]["full"]["n_sessions"] == 1
    assert res_u["h1_preregistration_verdict"]["verdict"] == "inconclusive"


def test_reid_abstains_on_unregistered_departure_floor(tmp_path: Path) -> None:
    """A floor seen only as an arrival floor (no registered departure lobby) must abstain, not match other floors."""
    tr_dir = generate_synthetic_session(
        tmp_path, "a1_fl1_only", "inha_60th", "2026-12-05T10:00:00+09:00", "train", "hand_view",
        [{"kind": "elevator", "duration_s": 12.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 3,
          "from_floor": "1", "to_floor": "4", "from_lobby": "east_lobby"}],
        seed=91,
    )
    s = load_sessions(tr_dir)[0]
    prep = preprocess_session(s)
    model = fit_lobby_reid_model([s], {s.session_id: prep}, target_building="inha_60th")
    assert model is not None
    # Floor "4" was only an arrival floor -> has NO departure template -> must return (None, 0.0, 0.0)
    lobby, score, margin = _score_lobby_candidates(model, "4", {"some_ap"}, (45.0, 1.5), use_wifi=True)
    assert lobby is None and score == 0.0 and margin == 0.0


def test_single_class_after_hard_negative_exclusion_does_not_crash(tmp_path: Path) -> None:
    """When removing wait/pass leaves only 1 class in train, secondary analysis skips cleanly without crashing."""
    # Session with NO lead-in ordinary windows: make events cover the whole session (wait + elevator only)
    sdir = generate_synthetic_session(
        tmp_path / "data", "a1_ev_wait_exact", "inha_60th", "2026-12-05T10:00:00+09:00", "train", "hand_view",
        [{"kind": "elevator", "duration_s": 12.0, "gap_before_s": 0.0, "direction": "up", "delta_floors": 2}],
        seed=95,
    )
    # Overwrite events.csv so first half is `wait` and second half is `elevator` (zero `ordinary` windows!)
    meta = json.loads((sdir / "session.json").read_text(encoding="utf-8"))
    ts, te = meta["start_elapsed_ns"], meta["end_elapsed_ns"]
    mid = (ts + te) // 2
    (sdir / "events.csv").write_text(
        "event_id,t_start_ns,t_end_ns,kind,from_floor,to_floor,from_lobby,to_lobby,carry,direction,source,uncertainty_ms,revision\n"
        f"e1,{ts},{mid},wait,1,1,,,hand_view,,button,100,1\n"
        f"e2,{mid},{te},elevator,1,3,,,hand_view,up,button,100,1\n",
        encoding="utf-8",
    )
    res = run_pipeline(tmp_path / "data", tmp_path / "out", n_bootstrap=50, seed=42)
    assert res["hard_negative_analysis"]["without_hard_negatives"] is None
    assert "fewer than 2 classes" in res["hard_negative_analysis"].get("unavailable_reason", "")


def test_round3_mixed_split_bootstrap1_plot_zero_exposure_fp_and_empty_unlocked_b(tmp_path: Path) -> None:
    """Verify all 4 round-3 review fixes: mixed-role date history, B=1 CI plot, zero-exposure FP/hr, 0-evaluable B."""
    from types import SimpleNamespace
    from analysis.schema import EventRecord, PredictedEvent, SessionData, SessionQuality, WindowRecord, assign_splits

    # 1. Mixed explicit/missing split_role across 3 A1 dates: day 3 (missing role) must map to test_internal!
    fake_sessions = [
        SimpleNamespace(session_id="a1_1", building_key="inha_60th", start_date_kst="2026-12-05", split_role="train"),
        SimpleNamespace(session_id="a1_2", building_key="inha_60th", start_date_kst="2026-12-06", split_role="val"),
        SimpleNamespace(session_id="a1_3", building_key="inha_60th", start_date_kst="2026-12-07", split_role=None),
    ]
    roles = assign_splits(fake_sessions)
    assert roles == {"a1_1": "train", "a1_2": "val", "a1_3": "test_internal"}

    # 2. Zero-exposure FP/hr bootstrap: ride-only session produces 0 non-ride hours -> fp_hr_diff is None
    t0 = 100_000_000_000
    s_ride_only = SessionData(
        "s_ro", "ganseok_stn", "ganseok_stn", "ganseok_stn", "2026-12-09T10:00:00+09:00", "2026-12-09",
        "1", "", "pocket", t0, t0 + 4_000_000_000, "completed", "test_external", {}, {},
        [EventRecord("e1", "s_ro", t0, t0 + 4_000_000_000, "elevator", "elevator")], [], [], SessionQuality(), True,
    )
    ws_ro = [
        WindowRecord("s_ro", "ganseok_stn", "test_external", 0, t0, t0 + 2_000_000_000, t0 + 1_000_000_000, 0, 200, "elevator", "elevator", "e1", False, False),
        WindowRecord("s_ro", "ganseok_stn", "test_external", 1, t0 + 2_000_000_000, t0 + 4_000_000_000, t0 + 3_000_000_000, 200, 400, "elevator", "elevator", "e1", False, False),
    ]
    boot_ro = paired_session_bootstrap(
        [s_ride_only], ws_ro, np.array([1, 1]), np.array([1, 1]), {}, {}, n_bootstrap=50, seed=42
    )
    assert boot_ro["fp_hr_diff"]["point"] is None
    assert boot_ro["fp_hr_diff"]["ci_low"] is None
    assert boot_ro["fp_hr_diff"]["n_valid_draws"] == 0

    # 3 & 4. --bootstrap 1 plotting never crashes with negative xerr, AND unlocked B with ONLY aborted <2 s session
    # returns formal `inconclusive` verdict with n_sessions=0 (never reports B as LOCKED!).
    data_dir = tmp_path / "data_r3"
    generate_synthetic_session(
        data_dir, "a1_tr", "inha_60th", "2026-12-05T10:00:00+09:00", "train", "hand_view",
        [{"kind": "elevator", "duration_s": 12.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2}], seed=101,
    )
    generate_synthetic_session(
        data_dir, "a2_tr", "inha_univ_stn", "2026-12-05T12:00:00+09:00", "train", "pocket",
        [{"kind": "escalator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 1}], seed=102,
    )
    generate_synthetic_session(
        data_dir, "a1_va", "inha_60th", "2026-12-07T10:00:00+09:00", "val", "pocket",
        [{"kind": "elevator", "duration_s": 12.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2}], seed=103,
    )
    generate_synthetic_session(
        data_dir, "a2_va", "inha_univ_stn", "2026-12-07T12:00:00+09:00", "val", "hand_swing",
        [{"kind": "escalator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 1}], seed=104,
    )
    aborted = data_dir / "b_only_aborted"
    aborted.mkdir(parents=True)
    (aborted / "session.json").write_text(json.dumps({
        "schema_version": 1, "synthetic": True, "session_id": "b_only_aborted",
        "building_id": "ganseok_stn", "building_name": "ganseok_stn", "split_role": "test_external",
        "start_floor": "1", "start_lobby": "", "carry": "pocket",
        "start_kst": "2026-12-09T10:00:00+09:00", "start_wall_ms": 1796500000000,
        "start_elapsed_ns": t0, "end_elapsed_ns": t0 + 1_000_000_000, "end_status": "aborted",
        "device": {"model": "SYNTHETIC_SM-S938N", "one_ui": "8.5"}, "sensors": [],
        "wake_lock_used": True, "permissions": {},
    }), encoding="utf-8")
    (aborted / "sensors.csv").write_text(
        f"type,t_event_ns,t_recv_ns,v0,v1,v2,v3,accuracy\n"
        f"ACC,{t0},{t0+1000},0,0,9.81,,3\nACC,{t0+500_000_000},{t0+500_001_000},0,0,9.81,,3\n",
        encoding="utf-8",
    )
    (aborted / "events.csv").write_text(
        "event_id,t_start_ns,t_end_ns,kind,from_floor,to_floor,from_lobby,to_lobby,carry,direction,source,uncertainty_ms,revision\n",
        encoding="utf-8",
    )

    out_l = tmp_path / "out_l_r3"
    # Runs --bootstrap 1 on val (2 sessions) -> exercises percentile CI plot when B=1 differs from pooled point!
    run_pipeline(data_dir, out_l, n_bootstrap=1, seed=42)
    assert (out_l / "report.md").is_file()
    assert (out_l / "figures" / "bootstrap_ci.png").is_file()

    out_u = tmp_path / "out_u_r3"
    res_u = run_pipeline(
        data_dir, out_u, unlock_external_test=True,
        freeze_manifest_path=out_l / "freeze_manifest.json", n_bootstrap=1, seed=42,
    )
    assert res_u["h1_preregistration_verdict"] is not None
    assert res_u["h1_preregistration_verdict"]["verdict"] == "inconclusive"
    assert res_u["h1_preregistration_verdict"]["n_sessions"] == 0
    rep_txt = (out_u / "report.md").read_text(encoding="utf-8")
    assert "INCONCLUSIVE" in rep_txt
    assert "잠금 중 (`LOCKED`)" not in rep_txt


def test_round4_gap_aware_diffs_integrals_and_pooled_fp_preserved() -> None:
    """Verify gap-aware diff/integral skips 0.8 s dropouts, and pooled pt_fp is preserved when CI draws=0."""
    from analysis.features import _safe_diff_stats, _safe_trapezoidal_integral, _safe_vec_diff_mean
    from analysis.schema import EventRecord, PredictedEvent, SessionData, SessionQuality, WindowRecord

    # 1. Two 0.5 s blocks separated by a 0.8 s dropout (t=0.0..0.49 and t=1.30..1.79)
    t_a = np.arange(50, dtype=np.float64) * 0.01
    t_b = 1.30 + np.arange(50, dtype=np.float64) * 0.01
    t_s = np.concatenate([t_a, t_b])
    # Constant 1.0 in block A, constant 10.0 in block B -> adjacent diff is 0.0 everywhere, jump is ONLY across gap!
    x = np.concatenate([np.ones(50), np.full(50, 10.0)])
    d_abs, d_std = _safe_diff_stats(t_s, x)
    assert d_abs == 0.0 and d_std == 0.0

    v = np.column_stack([x, np.zeros_like(x), np.zeros_like(x)])
    assert _safe_vec_diff_mean(t_s, v) == 0.0

    # Constant 2.0 across two 0.49 s observed spans (total observed dt = 0.98 s, NOT 1.79 s!)
    az = np.full(100, 2.0)
    integ = _safe_trapezoidal_integral(t_s, az)
    assert abs(integ - 2.0 * 0.98) < 1e-9

    # 2. Pooled pt_fp preserved when B=1 draw selects only the ride-only session
    t0 = 100_000_000_000
    s_ro = SessionData(
        "s0_ride_only", "ganseok_stn", "ganseok_stn", "ganseok_stn", "2026-12-09T10:00:00+09:00", "2026-12-09",
        "1", "", "pocket", t0, t0 + 2_000_000_000, "completed", "test_external", {}, {},
        [EventRecord("e1", "s0_ride_only", t0, t0 + 2_000_000_000, "elevator", "elevator")], [], [], SessionQuality(), True,
    )
    s_nr = SessionData(
        "s1_non_ride", "ganseok_stn", "ganseok_stn", "ganseok_stn", "2026-12-10T10:00:00+09:00", "2026-12-10",
        "1", "", "pocket", t0, t0 + 2_000_000_000, "completed", "test_external", {}, {},
        [], [], [], SessionQuality(), True,
    )
    ws = [
        WindowRecord("s0_ride_only", "ganseok_stn", "test_external", 0, t0, t0 + 2_000_000_000, t0 + 1_000_000_000, 0, 200, "elevator", "elevator", "e1", False, False),
        WindowRecord("s1_non_ride", "ganseok_stn", "test_external", 0, t0, t0 + 2_000_000_000, t0 + 1_000_000_000, 0, 200, "ordinary", "neither", None, False, False),
    ]
    # Find a seed where rng.integers(0, 2, size=2) draws [0, 0] (only ride-only session)
    chosen_seed = None
    for cand_seed in range(100):
        if np.all(np.random.default_rng(cand_seed).integers(0, 2, size=2) == 0):
            chosen_seed = cand_seed
            break
    assert chosen_seed is not None
    fp_a = {"s1_non_ride": [PredictedEvent("s1_non_ride", "elevator", t0, t0 + 2_000_000_000, 0.9, 1, t0 + 2_000_000_000)]}
    boot = paired_session_bootstrap(
        [s_ro, s_nr], ws, np.array([1, 1]), np.array([1, 0]), fp_a, {}, n_bootstrap=1, seed=chosen_seed
    )
    assert boot["fp_hr_diff"]["n_valid_draws"] == 0
    assert boot["fp_hr_diff"]["ci_low"] is None
    assert boot["fp_hr_diff"]["point"] is not None and boot["fp_hr_diff"]["point"] < 0.0


def test_round7_zip_zlib_error_reid_session_ref_arrival_floor_spelling_and_true_ride_count(tmp_path: Path) -> None:
    """Verify all 4 round-7 fixes: zlib decompression isolation, arrival floor via session ref, floor spelling canonicalization, true ride count preserved."""
    import zipfile
    from analysis.loader import discover_sessions_with_diagnostics
    from analysis.reid import canonical_floor_key, evaluate_lobby_reid, fit_lobby_reid_model
    from analysis.schema import PredictedEvent

    # 1. ZIP with readable central directory but corrupted compressed bytes of one session.json -> zlib.error isolated!
    zpath = tmp_path / "corrupt_member.zip"
    good_meta = json.dumps({"session_id": "good_s", "building_id": "inha_60th", "split_role": "train", "start_kst": "2026-12-01T10:00:00+09:00"}).encode("utf-8")
    bad_meta = (json.dumps({"session_id": "bad_s", "building_id": "inha_60th", "pad": "x" * 200})).encode("utf-8")
    with zipfile.ZipFile(zpath, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("a_bad/session.json", bad_meta)
        zf.writestr("b_good/session.json", good_meta)
    # Corrupt compressed payload bytes of a_bad/session.json (immediately after its local file header)
    raw_bytes = bytearray(zpath.read_bytes())
    with zipfile.ZipFile(zpath, "r") as zf:
        info = zf.getinfo("a_bad/session.json")
        # Local header = 30 bytes + filename length + extra length
        payload_off = info.header_offset + 30 + len(info.filename.encode("utf-8"))
        for k in range(min(12, info.compress_size)):
            raw_bytes[payload_off + k] ^= 0xFF
    zpath.write_bytes(bytes(raw_bytes))

    refs, derrs, _ = discover_sessions_with_diagnostics(zpath)
    assert [r.session_id for r in refs] == ["good_s"]
    assert len(derrs) == 1 and "a_bad/session.json" in derrs[0]["source_path"]

    # 2 & 3. Canonical floor spelling ('3F' vs '3층') + arrival floor predicted from session ref even when pre-boarding p_start has a gap!
    assert canonical_floor_key("3") == canonical_floor_key("3F") == canonical_floor_key("3층")
    tr_dir = generate_synthetic_session(
        tmp_path, "a1_tr_fl", "inha_60th", "2026-12-05T10:00:00+09:00", "train", "hand_view",
        [{"kind": "elevator", "duration_s": 12.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2,
          "from_floor": "1F", "to_floor": "3F", "from_lobby": "east_lobby"}],
        seed=701,
    )
    te_dir = generate_synthetic_session(
        tmp_path, "a1_te_fl", "inha_60th", "2026-12-08T10:00:00+09:00", "test_internal", "pocket",
        [{"kind": "elevator", "duration_s": 12.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2,
          "from_floor": "1층", "to_floor": "3층", "from_lobby": "east_lobby"}],
        seed=702,
    )
    s_tr = load_sessions(tr_dir)[0]
    s_te = load_sessions(te_dir)[0]
    s_te.start_floor = "1층"
    p_tr = preprocess_session(s_tr)
    p_te = preprocess_session(s_te)
    # Wipe out pressure strictly during the 3 s BEFORE boarding in test session -> p_start is None, but p_session_ref & p_end are valid!
    ev_te = s_te.events[0]
    pre_mask = (p_te.t_grid_ns >= ev_te.t_start_ns - 3_500_000_000) & (p_te.t_grid_ns <= ev_te.t_start_ns)
    p_te.prs[pre_mask] = np.nan

    reid_m = fit_lobby_reid_model([s_tr], {s_tr.session_id: p_tr}, target_building="inha_60th")
    assert reid_m is not None
    pred_te = [PredictedEvent(s_te.session_id, "elevator", ev_te.t_start_ns, ev_te.t_end_ns, 0.9, 6, ev_te.t_end_ns)]
    res_te = evaluate_lobby_reid(reid_m, [s_te], {s_te.session_id: p_te}, {s_te.session_id: pred_te}, target_building="inha_60th")
    assert res_te["arrival_floor_accuracy"] == 1.0  # Predicted '3F' matched GT '3층' despite missing p_start!

    # 4. When training yields no lobby templates (model is None), n_true_rides in test_internal is still preserved!
    res_none = evaluate_lobby_reid(None, [s_te], {s_te.session_id: p_te}, {s_te.session_id: pred_te}, target_building="inha_60th")
    assert res_none["available"] is False
    assert res_none["n_true_rides"] == 1
    assert res_none["unavailable_reason"] is not None


def test_round8_lobby_chart_preserves_none_as_na_and_measured_zero_precision(tmp_path: Path, monkeypatch) -> None:
    """Verify _plot_lobby_reid labels undefined (None) rates as N/A while keeping measured 0.0% precision."""
    import matplotlib.axes
    from analysis.report import _plot_lobby_reid

    annotations: list[str] = []
    bar_calls: list[float] = []
    orig_annotate = matplotlib.axes.Axes.annotate
    orig_bar = matplotlib.axes.Axes.bar

    def _spy_annotate(self, text, *args, **kwargs):
        annotations.append(str(text))
        return orig_annotate(self, text, *args, **kwargs)

    def _spy_bar(self, x, height, *args, **kwargs):
        bar_calls.extend([float(h) for h in height])
        return orig_bar(self, x, height, *args, **kwargs)

    monkeypatch.setattr(matplotlib.axes.Axes, "annotate", _spy_annotate)
    monkeypatch.setattr(matplotlib.axes.Axes, "bar", _spy_bar)

    reid_zero_ride_fp = {
        "primary_wifi_max_age_s": 15.0,
        "with_wifi": {
            "available": True,
            "arrival_floor_accuracy": None,
            "lobby_auto_precision": 0.0,
            "lobby_auto_rate": None,
        },
        "without_wifi": {
            "available": True,
            "arrival_floor_accuracy": None,
            "lobby_auto_precision": 0.0,
            "lobby_auto_rate": None,
        },
    }
    out_png = tmp_path / "lobby_na.png"
    res = _plot_lobby_reid(reid_zero_ride_fp, out_png)
    assert res == "lobby_na.png" and out_png.is_file()
    assert annotations.count("N/A") == 4
    assert annotations.count("0.0%") == 2
    assert len(bar_calls) == 2 and all(h == 0.0 for h in bar_calls)

    # Also verify the abstain (0 proposals, 1+ true rides) case: precision is None (N/A) while auto rate is 0.0%
    annotations.clear()
    bar_calls.clear()
    reid_abstain = {
        "primary_wifi_max_age_s": 15.0,
        "with_wifi": {
            "available": True,
            "arrival_floor_accuracy": 0.0,
            "lobby_auto_precision": None,
            "lobby_auto_rate": 0.0,
        },
        "without_wifi": {
            "available": True,
            "arrival_floor_accuracy": 0.0,
            "lobby_auto_precision": None,
            "lobby_auto_rate": 0.0,
        },
    }
    out_png2 = tmp_path / "lobby_abstain_na.png"
    res2 = _plot_lobby_reid(reid_abstain, out_png2)
    assert res2 == "lobby_abstain_na.png" and out_png2.is_file()
    assert annotations.count("N/A") == 2
    assert annotations.count("0.0%") == 4
    assert len(bar_calls) == 4 and all(h == 0.0 for h in bar_calls)




