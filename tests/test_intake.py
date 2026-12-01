"""End-to-end tests for `python -m analysis.intake` data quality & exploratory intake tool."""

from __future__ import annotations

import json
import zipfile
from pathlib import Path

from analysis.intake import main as intake_cli_main
from analysis.intake import run_intake
from analysis.synthetic import generate_synthetic_session


def test_intake_train_only_exploratory_zip_and_building_b_lock(tmp_path: Path) -> None:
    """Run `python -m analysis.intake` on synthetic train-only ZIPs + locked building B + dev session."""
    raw_dir = tmp_path / "raw"
    out_dir = tmp_path / "runs" / "2026-12-01"

    a1_sched = [
        {"kind": "wait", "duration_s": 10.0, "gap_before_s": 6.0, "from_floor": "1", "to_floor": "1"},
        {"kind": "elevator", "duration_s": 14.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 3, "from_floor": "1", "to_floor": "4", "from_lobby": "east_lobby"},
        {"kind": "stairs", "duration_s": 12.0, "gap_before_s": 6.0, "direction": "down", "delta_floors": 1, "from_floor": "4", "to_floor": "3"},
    ]
    a2_sched = [
        {"kind": "escalator", "duration_s": 16.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 1, "from_floor": "1", "to_floor": "2", "from_lobby": "gate_a"},
        {"kind": "pass", "duration_s": 10.0, "gap_before_s": 6.0, "from_floor": "2", "to_floor": "2"},
    ]

    generate_synthetic_session(
        raw_dir, "a1_day1_01", "inha_60th", "2026-12-01T14:00:00+09:00", "train", "pocket",
        a1_sched, seed=401, inject_gap_s=4.0, include_revision_and_tombstone=True, as_zip=True,
    )
    generate_synthetic_session(
        raw_dir, "a2_day1_01", "inha_univ_stn", "2026-12-01T15:00:00+09:00", "train", "hand_swing",
        a2_sched, seed=402, inject_train_spikes=True, include_revision_and_tombstone=False, as_zip=True,
    )
    # Developer test session (split_role=dev, dev_home) -> flagged & excluded from research exploratory stats
    generate_synthetic_session(
        raw_dir, "dev_home_test", "dev_home", "2026-12-01T02:51:00+09:00", "dev", "hand_view",
        [{"kind": "ordinary", "duration_s": 8.0, "gap_before_s": 4.0}], seed=403, as_zip=True,
    )
    # Locked building B session with deliberately corrupted sensors.csv -> MUST remain locked and untouched!
    b_zip = generate_synthetic_session(
        raw_dir, "b_locked_01", "ganseok_stn", "2026-12-09T10:00:00+09:00", "test_external", "pocket",
        a1_sched, seed=404, as_zip=True,
    )
    # Replace sensors.csv inside b_zip with corrupt header to prove intake never opens B payloads while locked
    with zipfile.ZipFile(b_zip, "r") as zin:
        items = {n: zin.read(n) for n in zin.namelist()}
    items["b_locked_01/sensors.csv"] = b"BAD_HEADER\n0,0\n"
    with zipfile.ZipFile(b_zip, "w", compression=zipfile.ZIP_DEFLATED) as zout:
        for n, data in items.items():
            zout.writestr(n, data)

    rc = intake_cli_main(["--raw", str(raw_dir), "--out", str(out_dir)])
    assert rc == 0

    report_path = out_dir / "intake_report.md"
    summary_path = out_dir / "intake_summary.json"
    assert report_path.is_file()
    assert summary_path.is_file()
    assert (out_dir / "figures" / "intake_pressure_accel_summary.png").is_file()
    assert (out_dir / "figures" / "intake_event_signals.png").is_file()
    assert (out_dir / "figures" / "intake_exploratory_features.png").is_file()

    summary = json.loads(summary_path.read_text(encoding="utf-8"))
    assert summary["exploratory_train_only"] is True
    assert summary["external_b_locked_count"] == 1
    assert summary["external_b_locked_sessions"] == ["b_locked_01"]
    assert summary["dev_sessions_excluded"] == ["dev_home_test"]
    assert summary["n_sessions_inspected"] == 3  # a1, a2, dev (B is locked!)
    assert summary["n_windows_exploratory"] > 0

    # Validator passed on the clean synthetic ZIPs and anomalies caught the 0.8 s gap & dev session
    by_sid = {s["session_id"]: s for s in summary["sessions"]}
    assert by_sid["a1_day1_01"]["validator_pass"] is True
    assert by_sid["a2_day1_01"]["validator_pass"] is True
    assert any("공백 과다" in a for a in by_sid["a1_day1_01"]["anomalies"])
    assert any("split_role=dev" in a for a in by_sid["dev_home_test"]["anomalies"])

    rep_txt = report_path.read_text(encoding="utf-8")
    assert "탐색용(Exploratory) 모드" in rep_txt
    assert "외부 시험 건물 B(`ganseok_stn`) 잠금 유지" in rep_txt
    assert "합성(Synthetic)" in rep_txt


def test_intake_detects_anomalies_short_event_deleted_and_missing_sync_beep(tmp_path: Path) -> None:
    """Verify anomaly flags for too-short events, many deleted tombstones, and missing sync_beeps."""
    raw_dir = tmp_path / "raw_anom"
    sdir = generate_synthetic_session(
        raw_dir, "a1_anom", "inha_60th", "2026-12-01T16:00:00+09:00", "train", "pocket",
        [{"kind": "elevator", "duration_s": 2.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 1, "from_floor": "", "to_floor": ""}],
        seed=410, include_revision_and_tombstone=False, as_zip=False,
    )
    # Remove sync_beeps and add 3 deleted tombstones
    meta_p = sdir / "session.json"
    meta = json.loads(meta_p.read_text(encoding="utf-8"))
    meta["sync_beeps"] = []
    meta_p.write_text(json.dumps(meta, indent=2), encoding="utf-8")

    ev_p = sdir / "events.csv"
    t0 = meta["start_elapsed_ns"]
    extra_del = "".join(
        f"del_{i},{t0 + 1_000_000_000},{t0 + 2_000_000_000},elevator,1,2,,,pocket,up,button,100,1\n"
        f"del_{i},{t0 + 1_000_000_000},{t0 + 2_000_000_000},deleted,1,2,,,pocket,up,edit,100,2\n"
        for i in range(3)
    )
    ev_p.write_text(ev_p.read_text(encoding="utf-8") + extra_del, encoding="utf-8")

    summary = run_intake(raw_dir, tmp_path / "out_anom")
    anoms = summary["sessions"][0]["anomalies"]
    assert any("너무 짧은 이벤트" in a for a in anoms)
    assert any("층 라벨 누락" in a for a in anoms)
    assert any("삭제 표식(kind=deleted) 다수" in a for a in anoms)
    assert any("동기음(sync_beeps) 누락" in a for a in anoms)


def test_intake_isolates_corrupt_inputs_detects_duplicates_train_only_features_and_validator_warns(tmp_path: Path) -> None:
    """Verify all 5 round-5 review fixes on intake & duplicate export detection."""
    import pytest
    from analysis.loader import discover_sessions

    raw_dir = tmp_path / "raw_r5"
    # 1. Healthy train session (with missing GYR rows -> validator WARN must surface in Markdown report!)
    tr_dir = generate_synthetic_session(
        raw_dir, "a1_tr_nogyr", "inha_60th", "2026-12-01T10:00:00+09:00", "train", "hand_view",
        [{"kind": "elevator", "duration_s": 12.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2, "from_floor": "1", "to_floor": "3", "from_lobby": "east_lobby"}],
        seed=501, as_zip=False,
    )
    s_csv = tr_dir / "sensors.csv"
    s_csv.write_text("\n".join(l for l in s_csv.read_text(encoding="utf-8").splitlines() if not l.startswith("GYR,")) + "\n", encoding="utf-8")

    # 2. Internal test session with `moving_walk` kind -> must NOT be pooled into train-only exploratory feature summary!
    generate_synthetic_session(
        raw_dir, "a1_test_mw", "inha_60th", "2026-12-04T10:00:00+09:00", "test_internal", "pocket",
        [{"kind": "moving_walk", "duration_s": 12.0, "gap_before_s": 6.0}],
        seed=502, as_zip=True,
    )

    # 3. Repeated export of the same session_id in two timestamped ZIPs -> intake warns, discover_sessions raises!
    z1 = generate_synthetic_session(
        raw_dir, "dup_sess", "inha_60th", "2026-12-02T10:00:00+09:00", "train", "pocket",
        [{"kind": "elevator", "duration_s": 12.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2}],
        seed=503, as_zip=True,
    )
    z1_copy = raw_dir / "export_20261202_1000_dup_sess.zip"
    z1.rename(z1_copy)
    z2 = generate_synthetic_session(
        raw_dir, "dup_sess", "inha_60th", "2026-12-02T10:00:00+09:00", "train", "pocket",
        [{"kind": "elevator", "duration_s": 12.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2}],
        seed=504, as_zip=True,
    )
    z2_copy = raw_dir / "export_20261202_1015_dup_sess.zip"
    z2.rename(z2_copy)

    # Strict discover_sessions (used by analysis.run) must refuse duplicate session_id exports!
    with pytest.raises(ValueError, match="Duplicate session_id"):
        discover_sessions(raw_dir)

    # 4. Truncated/corrupt ZIP AND a session with non-UTF-8 sensors.csv -> both isolated as FAIL without aborting batch!
    (raw_dir / "truncated_broken.zip").write_bytes(b"PK\x03\x04broken_truncated_archive")
    bad_utf8_dir = generate_synthetic_session(
        raw_dir, "bad_utf8_sess", "inha_60th", "2026-12-03T10:00:00+09:00", "train", "pocket",
        [{"kind": "ordinary", "duration_s": 8.0, "gap_before_s": 4.0}], seed=505, as_zip=False,
    )
    (bad_utf8_dir / "sensors.csv").write_bytes(b"\xff\xfe\x00invalid_utf8")

    # 5. Building B session -> always metadata-only (intake has no --unlock-external-test flag)
    generate_synthetic_session(
        raw_dir, "b_always_locked", "ganseok_stn", "2026-12-09T10:00:00+09:00", "test_external", "pocket",
        [{"kind": "elevator", "duration_s": 12.0, "gap_before_s": 6.0}], seed=506, as_zip=True,
    )

    out_dir = tmp_path / "out_r5"
    summary = run_intake(raw_dir, out_dir)
    rep_txt = (out_dir / "intake_report.md").read_text(encoding="utf-8")

    # Healthy sessions completed, broken inputs isolated as FAIL
    by_sid = {s["session_id"]: s for s in summary["sessions"]}
    assert by_sid["a1_tr_nogyr"]["validator_pass"] is True
    assert by_sid["truncated_broken.zip"]["validator_pass"] is False
    assert by_sid["bad_utf8_sess"]["validator_pass"] is False

    # Validator warning for missing GYR stream surfaces in anomalies AND Markdown report!
    assert any("GYR" in a and "WARN" in a for a in by_sid["a1_tr_nogyr"]["anomalies"])
    assert "GYR: 행 없음" in rep_txt

    # Duplicate export surfaced in summary & anomalies
    assert "dup_sess" in summary["duplicate_sessions"]
    assert any("중복 세션 내보내기" in a for a in by_sid["dup_sess"]["anomalies"])

    # Exploratory feature summary strictly excludes test_internal (`moving_walk` was ONLY in test_internal!)
    assert "moving_walk" not in summary["exploratory_feature_summary"]
    assert summary["external_b_locked_sessions"] == ["b_always_locked"]


def test_round6_dev_home_preset_null_meta_and_split_conflict_isolation(tmp_path: Path) -> None:
    """Verify Android dev_home Korean display name normalization, null/bad metadata isolation, and split conflict isolation."""
    from analysis.schema import assign_splits, normalize_building_key

    # 1. Real Android dev_home preset with Korean display name must normalize to `dev_home`
    assert normalize_building_key("dev_home", "개발 테스트(집) — 연구 데이터 아님") == "dev_home"
    assert normalize_building_key("inha_60th", "인하대학교 60주년기념관") == "inha_60th"

    raw_dir = tmp_path / "raw_r6"
    # Healthy A1 train session
    generate_synthetic_session(
        raw_dir, "a1_healthy", "inha_60th", "2026-12-01T10:00:00+09:00", "train", "hand_view",
        [{"kind": "elevator", "duration_s": 12.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2, "from_floor": "1", "to_floor": "3", "from_lobby": "east_lobby"}],
        seed=601, as_zip=False,
    )

    # Android dev_home preset with Korean building_name AND collector accidentally leaving split_role="train"
    dev_dir = generate_synthetic_session(
        raw_dir, "dev_korean_preset", "dev_home", "2026-12-01T02:51:00+09:00", "train", "hand_view",
        [{"kind": "elevator", "duration_s": 10.0, "gap_before_s": 4.0}],
        seed=602, as_zip=False,
    )
    dm = json.loads((dev_dir / "session.json").read_text(encoding="utf-8"))
    dm["building_id"] = "dev_home"
    dm["building_name"] = "개발 테스트(집) — 연구 데이터 아님"
    dm["split_role"] = "train"
    (dev_dir / "session.json").write_text(json.dumps(dm, ensure_ascii=False), encoding="utf-8")

    # Malformed session.json containing JSON `null` and another with non-numeric start_wall_ms
    null_dir = raw_dir / "bad_null_meta"
    null_dir.mkdir(parents=True)
    (null_dir / "session.json").write_text("null", encoding="utf-8")
    bad_wall_dir = raw_dir / "bad_wall_ms"
    bad_wall_dir.mkdir(parents=True)
    (bad_wall_dir / "session.json").write_text(json.dumps({
        "session_id": "bad_wall_ms", "building_id": "inha_60th", "start_kst": "", "start_wall_ms": "not_an_int",
    }), encoding="utf-8")

    # Building B session accidentally labeled `train` + corrupted sensors.csv (payload MUST stay closed!)
    b_conf = generate_synthetic_session(
        raw_dir, "b_conflict_train", "ganseok_stn", "2026-12-09T10:00:00+09:00", "train", "pocket",
        [{"kind": "elevator", "duration_s": 12.0, "gap_before_s": 6.0}],
        seed=603, as_zip=False,
    )
    (b_conf / "sensors.csv").write_text("CORRUPT_HEADER\n", encoding="utf-8")

    out_dir = tmp_path / "out_r6"
    summary = run_intake(raw_dir, out_dir)
    by_sid = {s["session_id"]: s for s in summary["sessions"]}

    # Healthy sibling still passed!
    assert by_sid["a1_healthy"]["validator_pass"] is True
    # Korean dev_home preset was resolved to dev_home and excluded from research!
    assert "dev_korean_preset" in summary["dev_sessions_excluded"]
    assert by_sid["dev_korean_preset"]["building"] == "dev_home"
    assert by_sid["dev_korean_preset"]["split_role"] == "dev"
    # Malformed metadata sessions isolated into discovery_errors without aborting batch!
    assert len(summary["discovery_errors"]) == 2
    # Building/split conflict isolated as metadata-only FAIL without opening corrupt B sensors.csv!
    assert by_sid["b_conflict_train"]["validator_pass"] is False
    assert by_sid["b_conflict_train"]["end_status"] == "split_conflict"
    assert any("건물/분할 충돌" in a for a in by_sid["b_conflict_train"]["anomalies"])


