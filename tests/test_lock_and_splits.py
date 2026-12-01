"""Tests for session-level splitting, building B isolation, and freeze-hash external test lock."""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from analysis.loader import load_sessions
from analysis.run import run_pipeline
from analysis.schema import ExternalTestLockError, assign_splits
from analysis.synthetic import generate_full_synthetic_dataset, generate_synthetic_session


def test_split_fallback_and_building_b_guard(tmp_path: Path) -> None:
    """Building B must always resolve to test_external and refuse any other split_role."""
    sched = [{"kind": "elevator", "duration_s": 10.0, "gap_before_s": 6.0, "direction": "up", "delta_floors": 2}]
    for i, day in enumerate(("2026-12-05", "2026-12-06", "2026-12-07", "2026-12-08")):
        generate_synthetic_session(
            tmp_path,
            session_id=f"a1_d{i}",
            building_key="inha_60th",
            start_kst=f"{day}T10:00:00+09:00",
            split_role="",  # empty -> use date fallback
            carry="hand_view",
            schedule=sched,
            seed=i + 1,
        )
    generate_synthetic_session(
        tmp_path,
        session_id="b_d0",
        building_key="ganseok_stn",
        start_kst="2026-12-09T10:00:00+09:00",
        split_role="",
        carry="pocket",
        schedule=sched,
        seed=99,
    )

    sessions = load_sessions(tmp_path)
    roles = assign_splits(sessions)
    assert roles["a1_d0"] == "train"
    assert roles["a1_d1"] == "train"
    assert roles["a1_d2"] == "val"
    assert roles["a1_d3"] == "test_internal"
    assert roles["b_d0"] == "test_external"

    # Attempting to force ganseok_stn into train must raise ExternalTestLockError
    b_sess = [s for s in sessions if s.session_id == "b_d0"][0]
    b_sess.split_role = "train"
    with pytest.raises(ExternalTestLockError):
        assign_splits([b_sess])

    # Attempting to assign a non-B building (inha_60th) into test_external must also raise ExternalTestLockError
    a_sess = [s for s in sessions if s.session_id == "a1_d0"][0]
    a_sess.split_role = "test_external"
    with pytest.raises(ExternalTestLockError):
        assign_splits([a_sess])


def test_locked_run_defers_building_b_csv_reads(tmp_path: Path) -> None:
    """Corrupted CSV payloads inside locked building B must never be opened during a locked development run."""
    data_dir = generate_full_synthetic_dataset(tmp_path / "data", seed=205)
    # Deliberately corrupt building B's sensors.csv header
    (data_dir / "b_ext_01" / "sensors.csv").write_text("CORRUPT_HEADER\n1,2,3\n", encoding="utf-8")

    out_locked = tmp_path / "out_locked"
    res = run_pipeline(data_dir, out_locked, n_bootstrap=50, seed=42)
    assert "LOCKED" in res["external_test_status"]
    assert "test_external" not in res["ablation_splits"]
    assert (out_locked / "freeze_manifest.json").is_file()


def test_external_test_lock_enforced_and_tamper_detected(tmp_path: Path) -> None:
    """Default run locks building B; unlock fails without matching untampered freeze_manifest.json."""
    data_dir = generate_full_synthetic_dataset(tmp_path / "data", seed=200)
    out_locked = tmp_path / "out_locked"

    res_locked = run_pipeline(data_dir, out_locked, n_bootstrap=100, seed=42)
    assert "test_external" not in res_locked["ablation_splits"]
    assert res_locked["h1_preregistration_verdict"] is None
    assert "LOCKED" in res_locked["external_test_status"]
    manifest_path = out_locked / "freeze_manifest.json"
    assert manifest_path.is_file()

    # 1. Unlocking without manifest must fail
    with pytest.raises(ExternalTestLockError):
        run_pipeline(data_dir, tmp_path / "out_fail1", unlock_external_test=True, freeze_manifest_path=None, n_bootstrap=50)

    # 2. Tampering with manifest hash or payload must fail
    tampered = tmp_path / "tampered_manifest.json"
    mdata = json.loads(manifest_path.read_text(encoding="utf-8"))
    mdata["payload"]["classifier_type"] = "tampered"
    tampered.write_text(json.dumps(mdata), encoding="utf-8")
    with pytest.raises(ExternalTestLockError):
        run_pipeline(data_dir, tmp_path / "out_fail2", unlock_external_test=True, freeze_manifest_path=tampered, n_bootstrap=50)

    # 3. Changing classifier_type relative to frozen manifest must fail hash match
    with pytest.raises(ExternalTestLockError):
        run_pipeline(
            data_dir,
            tmp_path / "out_fail3",
            classifier_type="gbm",
            unlock_external_test=True,
            freeze_manifest_path=manifest_path,
            n_bootstrap=50,
        )
