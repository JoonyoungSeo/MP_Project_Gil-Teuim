"""Tests for centralized building config, custom_* name mapping, split defaults, and intake route progress."""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from analysis.buildings import (
    ACTIVE_BUILDING_IDS,
    DEFAULT_SPLIT_ROLE_BY_BUILDING,
    EXTERNAL_TEST_BUILDINGS,
    LOBBY_REID_BUILDING_ID,
    normalize_building_key,
)
from analysis.intake import main as intake_cli_main
from analysis.intake import run_intake
from analysis.loader import load_sessions
from analysis.run import run_pipeline
from analysis.schema import ExternalTestLockError, assign_splits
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

    # Preset IDs (e.g. dev_home) take priority over display name
    assert normalize_building_key("dev_home", "부평역 테스트") == "dev_home"
    assert normalize_building_key("custom_11", "개발 테스트(집) — 연구 데이터 아님") == "dev_home"

    # Unrecognized custom building stays distinct and does not false-match
    assert normalize_building_key("custom_99", "인천터미널") == "custom_99"
    # Legacy buildings remain recognized
    assert normalize_building_key("inha_60th", "인하대 60주년기념관") == "inha_60th"
    assert normalize_building_key("inha_univ_stn", "인하대역") == "inha_univ_stn"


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
            {"kind": "elevator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "down", "delta_floors": 3, "from_floor": "4", "to_floor": "1", "from_lobby": "stn_east"},
            {"kind": "ordinary", "duration_s": 60.0, "gap_before_s": 4.0},
        ],
        seed=901,
    )
    m1 = json.loads((bp1 / "session.json").read_text(encoding="utf-8"))
    m1["building_id"] = "custom_101"
    m1["building_name"] = "부평역 (역사 + 지하/지상 상가)"
    (bp1 / "session.json").write_text(json.dumps(m1, ensure_ascii=False), encoding="utf-8")

    # Bupyeong session 2: pocket, 2 more elevators across same 2 lobbies (satisfies >=2 lobbies, >=2 rides each & <=50% carry!)
    generate_synthetic_session(
        raw_dir,
        "bp_s2",
        "bupyeong_stn",
        "2026-12-13T11:00:00+09:00",
        "",
        "pocket",
        [
            {"kind": "elevator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 3, "from_floor": "1", "to_floor": "4", "from_lobby": "mall_north"},
            {"kind": "elevator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "down", "delta_floors": 3, "from_floor": "4", "to_floor": "1", "from_lobby": "stn_east"},
            {"kind": "escalator", "duration_s": 16.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 1, "from_floor": "1", "to_floor": "2"},
            {"kind": "escalator", "duration_s": 16.0, "gap_before_s": 6.0, "direction": "down", "delta_floors": 1, "from_floor": "2", "to_floor": "1"},
        ],
        seed=902,
    )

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

    # Bupyeong lobby re-ID readiness satisfied (2 distinct lobbies, 2 rides each)
    lp = rp["lobby_reid_progress"]
    assert lp["building_id"] == "bupyeong_stn"
    assert lp["n_distinct_lobbies"] == 2
    assert lp["n_lobbies_meeting_min_rides"] == 2
    assert lp["ready"] is True

    rep_txt = (out_dir / "intake_report.md").read_text(encoding="utf-8")
    assert "역별 수집 목표 대비 진행률" in rep_txt
    assert "수단 × 휴대방식 균형 점검" in rep_txt
    assert "시설 없음 (제외)" in rep_txt
    assert "**편중**" in rep_txt
    assert "**로비 재식별 준비도 (`bupyeong_stn`)**: **충족**" in rep_txt


def test_bupyeong_lobby_reid_loso_fallback_when_no_test_internal(tmp_path: Path) -> None:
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

    res = run_pipeline(data_dir, out_dir, n_bootstrap=30, seed=42)
    reid = res["lobby_reid"]
    assert reid["eval_split"] == "train_loso"
    assert reid["detector_in_sample"] is True
    assert reid["with_wifi"]["target_building"] == "bupyeong_stn"
    assert reid["with_wifi"]["available"] is True
    assert reid["with_wifi"]["n_sessions_evaluated"] == 2
    assert reid["with_wifi"]["n_true_rides"] >= 4
