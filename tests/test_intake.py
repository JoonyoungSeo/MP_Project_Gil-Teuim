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
