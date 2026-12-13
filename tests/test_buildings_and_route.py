"""Tests for centralized building config, custom_* name mapping, split defaults, and intake route progress."""

from __future__ import annotations

import json
from pathlib import Path
from types import SimpleNamespace

import pytest

import analysis.run as pipeline
from analysis.buildings import (
    ACTIVE_BUILDING_IDS,
    DEFAULT_SPLIT_ROLE_BY_BUILDING,
    EXTERNAL_TEST_BUILDINGS,
    LOBBY_REID_BUILDING_ID,
    normalize_building_key,
)
from analysis.intake import main as intake_cli_main
from analysis.intake import _compute_route_progress, _render_route_progress_markdown
from analysis.loader import load_sessions
from analysis.preprocess import preprocess_session
from analysis.reid import evaluate_lobby_reid_loso_suite, fit_lobby_reid_model
from analysis.run import run_pipeline
from analysis.schema import ExternalTestLockError, PredictedEvent, ScanRecord, assign_splits
from analysis.synthetic import generate_synthetic_session


def test_central_building_config_and_custom_name_mapping() -> None:
    """Verify 4-station route constants and custom_* building_id -> building_name normalization."""
    assert ACTIVE_BUILDING_IDS == ("bupyeong_stn", "dongam_stn", "baegun_stn", "ganseok_stn")
    assert DEFAULT_SPLIT_ROLE_BY_BUILDING == {
        "bupyeong_stn": "train",
        "dongam_stn": "train",
        "baegun_stn": "val",
        "ganseok_stn": "test_external",
    }
    assert EXTERNAL_TEST_BUILDINGS == frozenset({"ganseok_stn"})
    assert LOBBY_REID_BUILDING_ID == "bupyeong_stn"

    # Preset IDs resolve directly
    assert normalize_building_key("bupyeong_stn", "부평역") == "bupyeong_stn"
    assert normalize_building_key("dongam_stn", "동암역") == "dongam_stn"
    assert normalize_building_key("baegun_stn", "백운역") == "baegun_stn"
    assert normalize_building_key("ganseok_stn", "간석역") == "ganseok_stn"

    # User-added custom_* IDs resolve via Korean or English building_name
    assert normalize_building_key("custom_1", "부평역") == "bupyeong_stn"
    assert normalize_building_key("custom_2", "부평역 (역사 + 지하/지상 상가)") == "bupyeong_stn"
    assert normalize_building_key("custom_3", "부평 지하상가") == "bupyeong_stn"
    assert normalize_building_key("custom_4", "Bupyeong Station") == "bupyeong_stn"
    assert normalize_building_key("custom_5", "동암역") == "dongam_stn"
    assert normalize_building_key("custom_6", "동암 남광장") == "dongam_stn"
    assert normalize_building_key("custom_7", "백운역") == "baegun_stn"
    assert normalize_building_key("custom_8", "간석역") == "ganseok_stn"
    assert normalize_building_key("custom_9", "간석 1번출구") == "ganseok_stn"
    assert normalize_building_key("custom_10", "Ganseok Station") == "ganseok_stn"
    assert normalize_building_key("custom_12", "간석역 (외부 시험)") == "ganseok_stn"
    assert normalize_building_key("custom_13", "Ganseok Station - platform 1") == "ganseok_stn"
    assert normalize_building_key("custom_14", "Bupyeong Station Exit 2") == "bupyeong_stn"
    assert normalize_building_key("custom_15", "부평역 지상상가") == "bupyeong_stn"

    # Preset IDs (e.g. dev_home) take priority over display name
    assert normalize_building_key("dev_home", "부평역 테스트") == "dev_home"
    assert normalize_building_key("custom_11", "개발 테스트(집) — 연구 데이터 아님") == "dev_home"

    # Unrecognized custom building stays distinct and does not false-match
    assert normalize_building_key("custom_99", "인천터미널") == "custom_99"
    # Legacy buildings remain recognized
    assert normalize_building_key("inha_60th", "인하대 60주년기념관") == "inha_60th"
    assert normalize_building_key("inha_univ_stn", "인하대역") == "inha_univ_stn"


@pytest.mark.parametrize("name", [
    "Bupyeong Market Station", "Bupyeong-gu Office Station", "East Bupyeong Station",
    "Bupyeong Station Plaza Hotel", "부평 시장역", "부평역사거리", "부평역 근처 아파트",
])
def test_distinct_custom_locations_keep_their_id(name: str) -> None:
    assert normalize_building_key("custom_42", name) == "custom_42"


def test_custom_market_station_excluded_from_quota_and_lobby_evaluation(tmp_path: Path) -> None:
    folder = generate_synthetic_session(
        tmp_path, "market", "custom_42", "2026-12-13T10:00:00+09:00", "train", "bag",
        [{"kind": "elevator", "duration_s": 12, "from_floor": "1", "to_floor": "2", "from_lobby": "East"}],
    )
    meta_path = folder / "session.json"
    meta = json.loads(meta_path.read_text())
    meta.update(building_id="custom_42", building_name="Bupyeong Market Station")
    meta_path.write_text(json.dumps(meta))
    session, = load_sessions(tmp_path)
    events = [{"building": session.building_key, "kind": "elevator", "carry": "bag"}]
    rp = _compute_route_progress([session], events, [])
    assert rp["stations"]["bupyeong_stn"]["kinds"]["elevator"]["actual"] == 0
    assert rp["lobby_reid_progress"]["n_elevator_rides"] == 0
    assert fit_lobby_reid_model([session], {"market": preprocess_session(session)}) is None


def test_route_default_split_roles_and_custom_ganseok_lock(tmp_path: Path) -> None:
    """Blank split_role uses 4-station defaults; custom_* named 간석역 enforces external test lock."""
    sched = [{"kind": "elevator", "duration_s": 10.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2}]

    specs = [
        ("s_bp", "custom_1", "부평역", ""),
        ("s_da", "custom_2", "동암역", ""),
        ("s_bg", "custom_3", "백운역", ""),
        ("s_gs", "custom_4", "간석역", ""),
        ("s_bp_ti", "bupyeong_stn", "부평역", "test_internal"),
    ]
    for i, (sid, bid, bname, role) in enumerate(specs):
        sdir = generate_synthetic_session(
            tmp_path,
            session_id=sid,
            building_key=bid,
            start_kst=f"2026-12-13T1{i}:00:00+09:00",
            split_role=role,
            carry="hand_view",
            schedule=sched,
            seed=800 + i,
        )
        mp = sdir / "session.json"
        meta = json.loads(mp.read_text(encoding="utf-8"))
        meta["building_id"] = bid
        meta["building_name"] = bname
        mp.write_text(json.dumps(meta, ensure_ascii=False), encoding="utf-8")

    sessions = load_sessions(tmp_path)
    by_sid = {s.session_id: s for s in sessions}
    assert by_sid["s_bp"].building_key == "bupyeong_stn"
    assert by_sid["s_da"].building_key == "dongam_stn"
    assert by_sid["s_bg"].building_key == "baegun_stn"
    assert by_sid["s_gs"].building_key == "ganseok_stn"

    roles = assign_splits(sessions)
    assert roles["s_bp"] == "train"
    assert roles["s_da"] == "train"
    assert roles["s_bg"] == "val"
    assert roles["s_gs"] == "test_external"
    assert roles["s_bp_ti"] == "test_internal"

    # Forcing custom_* 간석역 into train must trigger ExternalTestLockError
    by_sid["s_gs"].split_role = "train"
    with pytest.raises(ExternalTestLockError):
        assign_splits([by_sid["s_gs"]])


def test_intake_route_progress_kind_by_carry_no_facility_and_custom_ganseok_lock(tmp_path: Path) -> None:
    """Verify intake route progress tables (kind × carry balance, --no-facility, bupyeong re-ID, ganseok lock)."""
    raw_dir = tmp_path / "raw"
    out_dir = tmp_path / "out"

    # Bupyeong session 1 (custom_* + '부평역'): hand_view, 2 elevators across 2 lobbies + ordinary
    bp1 = generate_synthetic_session(
        raw_dir,
        "bp_s1",
        "bupyeong_stn",
        "2026-12-13T10:00:00+09:00",
        "",
        "hand_view",
        [
            {"kind": "elevator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 3, "from_floor": "1", "to_floor": "4", "from_lobby": "mall_north"},
            {"kind": "elevator", "duration_s": 14.0, "gap_before_s": 8.0, "direction": "down", "delta_floors": 3, "from_floor": "4", "to_floor": "1", "from_lobby": "stn_east"},
            {"kind": "ordinary", "duration_s": 60.0, "gap_before_s": 4.0},
        ],
        seed=901,
    )
    m1 = json.loads((bp1 / "session.json").read_text(encoding="utf-8"))
    m1["building_id"] = "custom_101"
    m1["building_name"] = "부평역 (역사 + 지하/지상 상가)"
    (bp1 / "session.json").write_text(json.dumps(m1, ensure_ascii=False), encoding="utf-8")

    # Synthetic requests start 6.8 s before boarding, within the 8 s gap between rides.
    bp2 = generate_synthetic_session(
        raw_dir,
        "bp_s2",
        "bupyeong_stn",
        "2026-12-13T11:00:00+09:00",
        "",
        "pocket",
        [
            {"kind": "elevator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 3, "from_floor": "1", "to_floor": "4", "from_lobby": "mall_north"},
            {"kind": "elevator", "duration_s": 14.0, "gap_before_s": 8.0, "direction": "down", "delta_floors": 3, "from_floor": "4", "to_floor": "1", "from_lobby": "stn_east"},
            {"kind": "escalator", "duration_s": 16.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 1, "from_floor": "1", "to_floor": "2"},
            {"kind": "escalator", "duration_s": 16.0, "gap_before_s": 6.0, "direction": "down", "delta_floors": 1, "from_floor": "2", "to_floor": "1"},
        ],
        seed=902,
    )
    for folder in (bp1, bp2):
        scans = folder / "scans.csv"
        scans.write_text(scans.read_text().replace(",active,", ",lobby_mark,"))

    # Baegun (val default via building_name '백운역')
    bg = generate_synthetic_session(
        raw_dir,
        "bg_s1",
        "baegun_stn",
        "2026-12-13T12:00:00+09:00",
        "",
        "bag",
        [{"kind": "wait", "duration_s": 12.0, "gap_before_s": 4.0}],
        seed=903,
    )
    mb = json.loads((bg / "session.json").read_text(encoding="utf-8"))
    mb["building_id"] = "custom_202"
    mb["building_name"] = "백운역"
    (bg / "session.json").write_text(json.dumps(mb, ensure_ascii=False), encoding="utf-8")

    # Ganseok (custom_* + '간석역') with corrupt sensors.csv -> MUST remain locked and untouched!
    gs = generate_synthetic_session(
        raw_dir,
        "gs_custom_locked",
        "ganseok_stn",
        "2026-12-13T13:00:00+09:00",
        "",
        "hand_swing",
        [{"kind": "elevator", "duration_s": 12.0, "gap_before_s": 6.0}],
        seed=904,
    )
    mg = json.loads((gs / "session.json").read_text(encoding="utf-8"))
    mg["building_id"] = "custom_303"
    mg["building_name"] = "간석역"
    (gs / "session.json").write_text(json.dumps(mg, ensure_ascii=False), encoding="utf-8")
    (gs / "sensors.csv").write_text("CORRUPT_SHOULD_NOT_OPEN\n", encoding="utf-8")

    rc = intake_cli_main(["--raw", str(raw_dir), "--out", str(out_dir), "--no-facility", "동암역:계단"])
    assert rc == 0

    summary = json.loads((out_dir / "intake_summary.json").read_text(encoding="utf-8"))
    assert summary["external_b_locked_sessions"] == ["gs_custom_locked"]

    rp = summary["route_progress"]
    assert rp["route_id"] == "ROUTE_2026-12-13"

    bp_info = rp["stations"]["bupyeong_stn"]
    assert bp_info["n_sessions"] == 2
    assert bp_info["kinds"]["elevator"]["actual"] == 4
    assert bp_info["kinds"]["elevator"]["target"] == 10
    assert bp_info["kinds"]["elevator"]["carry_counts"]["hand_view"] == 2
    assert bp_info["kinds"]["elevator"]["carry_counts"]["pocket"] == 2
    assert bp_info["kinds"]["elevator"]["carry_balanced"] is True
    # Escalator has 2 rides both in pocket -> imbalanced (>50%)
    assert bp_info["kinds"]["escalator"]["actual"] == 2
    assert bp_info["kinds"]["escalator"]["carry_balanced"] is False
    assert bp_info["kinds"]["ordinary"]["actual_min"] == pytest.approx(1.0, abs=0.05)

    # --no-facility 동암역:계단 resolved to dongam_stn:stairs
    da_info = rp["stations"]["dongam_stn"]
    assert da_info["kinds"]["stairs"]["no_facility"] is True

    # Baegun resolved via custom_202 + '백운역' -> val
    by_sid = {s["session_id"]: s for s in summary["sessions"]}
    assert by_sid["bg_s1"]["building"] == "baegun_stn"
    assert by_sid["bg_s1"]["split_role"] == "val"

    # Ganseok locked & never opened
    gs_info = rp["stations"]["ganseok_stn"]
    assert gs_info["locked"] is True
    assert gs_info["n_sessions"] == 1
    assert gs_info["kinds"]["elevator"]["actual"] is None
    assert gs_info["session_carry_counts"]["hand_swing"] == 1
    assert gs_info["effective_role_counts"] == {"test_external": 1}

    # Bupyeong lobby re-ID readiness satisfied (2 distinct lobbies, 2 rides each)
    lp = rp["lobby_reid_progress"]
    assert lp["building_id"] == "bupyeong_stn"
    assert lp["n_distinct_lobbies"] == 2
    assert lp["n_lobbies_meeting_min_rides"] == 2
    assert lp["marked_rides_by_lobby"] == {"mall_north": 2, "stn_east": 2}
    assert lp["ready"] is True

    rep_txt = (out_dir / "intake_report.md").read_text(encoding="utf-8")
    assert "역별 수집 목표 대비 진행률" in rep_txt
    assert "수단 × 휴대방식 균형 점검" in rep_txt
    assert "시설 없음 (제외)" in rep_txt
    assert "**편중**" in rep_txt
    assert "**로비 재식별 준비도 (`bupyeong_stn`)**: **충족**" in rep_txt


def test_bupyeong_lobby_reid_loso_fallback_when_no_test_internal(tmp_path: Path, monkeypatch) -> None:
    """When bupyeong_stn sessions are train-only (ROUTE default), run_pipeline runs LOSO lobby re-ID cleanly."""
    data_dir = tmp_path / "data"
    out_dir = tmp_path / "out"

    bp_sched = [
        {"kind": "wait", "duration_s": 10.0, "gap_before_s": 6.0, "from_floor": "1", "to_floor": "1"},
        {"kind": "elevator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 3, "from_floor": "1", "to_floor": "4", "from_lobby": "mall_north"},
        {"kind": "elevator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "down", "delta_floors": 3, "from_floor": "4", "to_floor": "1", "from_lobby": "stn_east"},
        {"kind": "escalator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 1, "from_floor": "1", "to_floor": "2"},
    ]
    generate_synthetic_session(data_dir, "bp_tr1", "bupyeong_stn", "2026-12-13T10:00:00+09:00", "", "hand_view", bp_sched, seed=911)
    generate_synthetic_session(data_dir, "bp_tr2", "bupyeong_stn", "2026-12-13T11:00:00+09:00", "", "pocket", bp_sched, seed=912)
    generate_synthetic_session(data_dir, "da_tr1", "dongam_stn", "2026-12-13T12:00:00+09:00", "", "hand_swing", bp_sched, seed=913)
    generate_synthetic_session(data_dir, "bg_va1", "baegun_stn", "2026-12-13T13:00:00+09:00", "", "bag", bp_sched, seed=914)

    # Track real feature rows across fitting, validation tuning and held-out decoding.
    extract = pipeline.extract_feature_matrix
    fit = pipeline.fit_and_tune_classifier
    tune = pipeline.tune_decoding_params_on_val
    decode = pipeline.decode_all_sessions
    rows = {}
    fits = {}
    predictions = {}
    decoders = {}
    decoded = set()

    def track_features(prep, windows, cfg):
        X, names = extract(prep, windows, cfg)
        if cfg.name == "full":
            for w, row in zip(windows, X):
                rows[row.tobytes()] = w.session_id
        return X, names

    def sessions(X):
        return {rows[row.tobytes()] for row in X}

    def track_fit(X, y, X_val, y_val, **kwargs):
        model = fit(X, y, X_val, y_val, **kwargs)
        if model.config.name == "full" and model.hard_negatives_included:
            assert sessions(X_val) == {"bg_va1"}
            fits[id(model)] = sessions(X)
            predict = model.predict_proba

            def track_predict(data):
                probs = predict(data)
                predictions[id(probs)] = (id(model), sessions(data))
                return probs

            model.predict_proba = track_predict
        return model

    def track_tune(windows, probs, gt):
        params = tune(windows, probs, gt)
        if id(probs) in predictions:
            model_id, predicted = predictions.pop(id(probs))
            assert predicted == set(gt) == {"bg_va1"}
            decoders[id(params)] = model_id
        return params

    def track_decode(windows, probs, params):
        held = {w.session_id for w in windows}
        if held & {"bp_tr1", "bp_tr2"}:
            assert len(held) == 1
            model_id, predicted = predictions.pop(id(probs))
            assert predicted == held
            assert fits[model_id] == {"bp_tr1", "bp_tr2", "da_tr1"} - held
            assert decoders[id(params)] == model_id
            decoded.update(held)
        return decode(windows, probs, params)

    monkeypatch.setattr(pipeline, "extract_feature_matrix", track_features)
    monkeypatch.setattr(pipeline, "fit_and_tune_classifier", track_fit)
    monkeypatch.setattr(pipeline, "tune_decoding_params_on_val", track_tune)
    monkeypatch.setattr(pipeline, "decode_all_sessions", track_decode)
    res = run_pipeline(data_dir, out_dir, n_bootstrap=30, seed=42)
    assert decoded == {"bp_tr1", "bp_tr2"}
    reid = res["lobby_reid"]
    assert reid["eval_split"] == "train_loso"
    assert reid["detector_in_sample"] is False
    assert "LOSO" in (out_dir / "report.md").read_text()
    assert reid["with_wifi"]["target_building"] == "bupyeong_stn"
    assert reid["with_wifi"]["available"] is True
    assert reid["with_wifi"]["n_sessions_evaluated"] == 2
    assert reid["with_wifi"]["n_true_rides"] >= 4


@pytest.mark.parametrize("first_floor", ["1", ""])
def test_loso_counts_annotations_even_without_templates(tmp_path: Path, first_floor: str) -> None:
    for i in range(2):
        generate_synthetic_session(
            tmp_path, f"bp_{i}", "bupyeong_stn", f"2026-12-13T1{i}:00:00+09:00", "", "pocket",
            [{"kind": "elevator", "duration_s": 12, "from_floor": first_floor if i == 0 else "2",
              "to_floor": "3", "from_lobby": "west" if i == 0 else ""}], seed=96 + i,
        )
    sessions = load_sessions(tmp_path)
    prep = {s.session_id: preprocess_session(s) for s in sessions}
    result = evaluate_lobby_reid_loso_suite(sessions, prep, {})
    for r in [result["with_wifi"], result["without_wifi"], *result["sensitivity_by_window_s"].values()]:
        assert r["available"] is bool(first_floor)
        assert r["n_true_rides"] == r["n_true_with_arrival_gt"] == 2
        assert r["n_true_with_lobby_gt"] == 1
        assert r["arrival_gt_completeness"] == 1
        assert r["lobby_gt_completeness"] == 0.5
        assert r["lobby_auto_precision"] is None
        assert r["n_missed_rides"] == 2
    partial = evaluate_lobby_reid_loso_suite(sessions, prep, {}, unavailable_detector_sessions=["bp_1"])
    assert partial["with_wifi"]["n_missed_rides"] == 1
    assert partial["with_wifi"]["n_detector_sessions"] == 1
    ride = sessions[0].events[0]
    detected = PredictedEvent("bp_0", "elevator", ride.t_start_ns, ride.t_end_ns, 1.0, 10)
    matched = evaluate_lobby_reid_loso_suite(sessions, prep, {"bp_0": [detected]})
    assert matched["with_wifi"]["n_missed_rides"] == 1


def test_lobby_readiness_needs_marks_for_each_lobby(tmp_path: Path) -> None:
    generate_synthetic_session(
        tmp_path, "bp", "bupyeong_stn", "2026-12-13T10:00:00+09:00", "", "hand_view",
        [{"kind": "elevator", "duration_s": 12, "from_lobby": lobby} for lobby in ("A", "A", "B", "B")],
    )
    session, = load_sessions(tmp_path)
    events = [{"building": session.building_key, "kind": e.kind, "from_lobby": e.from_lobby,
               "session_id": session.session_id, "event_id": e.event_id} for e in session.events]

    def progress():
        return _compute_route_progress([session], events, [])["lobby_reid_progress"]

    assert not progress()["ready"]  # active/passive scans alone do not document a button press
    for i, ride in enumerate(session.events[:3]):
        session.scans.append(ScanRecord(100 + i, ride.t_start_ns - 1, None, "lobby_mark", False, "bucket_denied"))
    # Neither a duplicate, a mid-ride mark, nor a post-boarding mark covers the last ride.
    for i, t in enumerate([session.events[0].t_start_ns - 2, session.events[-2].t_end_ns - 1,
                           session.events[-1].t_start_ns + 1]):
        session.scans.append(ScanRecord(110 + i, t, None, "lobby_mark", False, "timeout"))
    assert progress()["marked_rides_by_lobby"] == {"A": 2, "B": 1}
    assert progress()["missing_lobby_mark_count"] == 1
    assert not progress()["ready"]
    session.scans.append(ScanRecord(120, session.events[-1].t_start_ns - 1, None, "lobby_mark", False, "timeout"))
    assert progress()["ready"]
    lines = _render_route_progress_markdown(_compute_route_progress([session], events, []))
    assert any("로비 도착" in line and "4/4" in line for line in lines)


@pytest.mark.parametrize("floors, expected_lobbies, missing, ready", [
    (("1", "2", "1", "2"), 4, 0, False),
    (("1", "", "2", " "), 2, 2, False),
    (("1", "1F", "2층", "2"), 2, 0, True),
])
def test_readiness_uses_fitted_floor_lobby_identity(tmp_path, floors, expected_lobbies, missing, ready):
    generate_synthetic_session(
        tmp_path, "bp", "bupyeong_stn", "2026-12-13T10:00:00+09:00", "train", "bag",
        [{"kind": "elevator", "duration_s": 12, "from_floor": floor, "to_floor": "3", "from_lobby": name}
         for floor, name in zip(floors, ("East", "East", "West", "West"))],
    )
    session, = load_sessions(tmp_path)
    for i, ride in enumerate(session.events):
        session.scans.append(ScanRecord(100 + i, ride.t_start_ns - 1, None, "lobby_mark", False, "timeout"))
    model = fit_lobby_reid_model([session], {"bp": preprocess_session(session)})
    rp = _compute_route_progress([session], [], [])
    lp = rp["lobby_reid_progress"]
    assert lp["ready"] is ready
    assert lp["n_distinct_lobbies"] == expected_lobbies
    assert lp["missing_from_floor_count"] == missing
    assert {(r["floor_key"], r["lobby"]) for r in lp["by_floor_and_lobby"]} == set(model.templates)
    assert sum(r["marked_rides"] for r in lp["by_floor_and_lobby"]) == 4 - missing
    assert json.loads(json.dumps(rp)) == rp
    report = "\n".join(_render_route_progress_markdown(rp))
    assert f"출발층 미입력 {missing}건" in report
    assert "1 / East" in report


@pytest.mark.parametrize("imbalanced", ["elevator", "ordinary", "single", "none"])
def test_station_completion_requires_carry_balance(imbalanced: str) -> None:
    events = []
    for kind, count in (("elevator", 4), ("escalator", 4), ("wait", 2), ("ordinary", 2)):
        if kind == "ordinary" and imbalanced == "single":
            count = 1
        for i in range(count):
            carry = "pocket" if i % 2 == 0 or kind == imbalanced else "bag"
            events.append({"building": "baegun_stn", "kind": kind, "carry": carry, "duration_s": 300 / count})
    session = SimpleNamespace(building_key="baegun_stn", split_role="val", raw_meta={})
    rp = _compute_route_progress([session], events, [])
    station = rp["stations"]["baegun_stn"]
    assert station["all_targets_met"] is (imbalanced == "none")
    row = next(line for line in _render_route_progress_markdown(rp) if line.startswith("| `baegun_stn` ("))
    assert ("목표 충족" in row) is (imbalanced == "none")
    session.split_role = "train"
    assert not _compute_route_progress([session], events, [])["stations"]["baegun_stn"]["all_targets_met"]


@pytest.mark.parametrize("entry", ["baegun_stn:", "백운역:  ", ":stairs", "baegun_stn_typo:stairs",
                                   "unknown:stairs", "dongam_stn:staris", "dev_home:stairs", "baegun_stn"])
def test_no_facility_rejects_invalid_fields(tmp_path: Path, capsys, entry: str) -> None:
    with pytest.raises(SystemExit) as exc:
        intake_cli_main(["--raw", str(tmp_path), "--out", str(tmp_path / "out"), "--no-facility", entry])
    assert exc.value.code == 2
    assert "--no-facility" in capsys.readouterr().err
    assert not (tmp_path / "out").exists()


def test_loso_no_validation_and_single_class_fold(tmp_path: Path) -> None:
    """Do not fall back to the global detector when holding out the only positive session."""
    for i, kind in enumerate(("elevator", "ordinary")):
        generate_synthetic_session(
            tmp_path / "data", kind, "bupyeong_stn", f"2026-12-13T1{i}:00:00+09:00", "", "pocket",
            [{"kind": kind, "duration_s": 12, "from_lobby": "west", "to_floor": "2"}], seed=101 + i,
        )
    res = run_pipeline(tmp_path / "data", tmp_path / "out", n_bootstrap=10)
    reid = res["lobby_reid"]
    assert reid["unavailable_detector_sessions"] == ["elevator"]
    assert reid["with_wifi"]["n_true_with_lobby_gt"] == 1
    assert "탐지기 평가 불가 1개 세션 (elevator)" in (tmp_path / "out" / "report.md").read_text()


@pytest.mark.parametrize("roles", [("train",), ("train", "train", "val")])
def test_loso_selects_cohort_before_counting_folds(tmp_path: Path, roles, monkeypatch) -> None:
    for i, role in enumerate(roles):
        generate_synthetic_session(
            tmp_path / "data", f"bp{i}", "bupyeong_stn", f"2026-12-13T1{i}:00:00+09:00", role, "bag",
            [{"kind": "elevator", "duration_s": 12, "from_lobby": "east", "to_floor": "2"}], seed=200 + i,
        )
    monkeypatch.setattr(pipeline, "_predict_loso_events", lambda *a, **kw: pytest.fail("No eligible folds"))
    res = run_pipeline(tmp_path / "data", tmp_path / "out", n_bootstrap=10)
    reid = res["lobby_reid"]
    report = (tmp_path / "out" / "report.md").read_text()
    if len(roles) == 1:
        assert reid["eval_split"] == "train_loso"
        assert reid["with_wifi"]["n_true_rides"] == reid["with_wifi"]["n_true_with_lobby_gt"] == 1
        assert "학습 세션 2개 이상" in report
    else:
        assert reid["eval_split"] == "not_applicable"
        assert "개정 2.3" in report
    for r in [reid["with_wifi"], reid["without_wifi"], *reid["sensitivity_by_window_s"].values()]:
        assert not r["available"]
        assert r["unavailable_reason"]


def test_bupyeong_cannot_verify_mall_quota_from_lobby_names(tmp_path: Path) -> None:
    generate_synthetic_session(
        tmp_path, "bp", "bupyeong_stn", "2026-12-13T10:00:00+09:00", "train", "bag",
        [{"kind": "elevator", "duration_s": 12, "from_lobby": f"station_{i % 2}"} for i in range(10)],
    )
    session, = load_sessions(tmp_path)
    for i, ride in enumerate(session.events):
        session.scans.append(ScanRecord(100 + i, ride.t_start_ns - 1, None, "lobby_mark", False, "timeout"))
    events = [
        {"building": session.building_key, "kind": kind, "carry": ("bag", "pocket")[i % 2], "duration_s": 300}
        for kind, n in (("elevator", 10), ("escalator", 8), ("stairs", 4), ("wait", 4), ("pass", 4), ("ordinary", 2))
        for i in range(n)
    ]
    rp = _compute_route_progress([session], events, [])
    assert rp["lobby_reid_progress"]["ready"]
    assert not rp["stations"]["bupyeong_stn"]["all_targets_met"]
    assert any("상가" in line and "미확인" in line for line in _render_route_progress_markdown(rp))


def test_intake_shows_effective_roles_separately_from_defaults(tmp_path: Path) -> None:
    folder = generate_synthetic_session(
        tmp_path, "custom_bg", "custom_43", "2026-12-13T10:00:00+09:00", "train", "bag",
        [{"kind": "wait", "duration_s": 12}],
    )
    meta_path = folder / "session.json"
    meta = json.loads(meta_path.read_text())
    meta["building_name"] = "백운역"
    meta_path.write_text(json.dumps(meta, ensure_ascii=False))
    sessions = load_sessions(tmp_path)
    assign_splits(sessions)
    rp = _compute_route_progress(sessions, [], [])
    station = rp["stations"]["baegun_stn"]
    assert station["default_split_role"] == "val"
    assert station["effective_role_counts"] == {"train": 1}
    row = next(line for line in _render_route_progress_markdown(rp) if line.startswith("| `baegun_stn` ("))
    assert "`train` 1" in row and "`val` 0" in row
