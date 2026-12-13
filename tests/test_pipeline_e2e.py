"""End-to-end integration tests on full multi-building synthetic data."""

from __future__ import annotations

import json
from pathlib import Path

from analysis.export_model import verify_logreg_scalar_inference
from analysis.run import main as cli_main
from analysis.run import run_pipeline
from analysis.synthetic import generate_full_synthetic_dataset


def test_full_pipeline_e2e_locked_then_unlocked(tmp_path: Path) -> None:
    """Run full pipeline: freeze on A -> unlock on external B -> verify H1, ablations, re-ID, report, and Java export."""
    data_dir = generate_full_synthetic_dataset(tmp_path / "synth_data", seed=100)
    out_locked = tmp_path / "out_locked"
    out_unlocked = tmp_path / "out_unlocked"

    # Step 1: CLI locked run (writes freeze_manifest.json, excludes building B)
    rc = cli_main(["--data", str(data_dir), "--out", str(out_locked), "--bootstrap", "200"])
    assert rc == 0
    assert (out_locked / "freeze_manifest.json").is_file()
    assert (out_locked / "report.md").is_file()
    assert (out_locked / "model_export.json").is_file()
    assert (out_locked / "java_reference_vectors.json").is_file()

    # Pure scalar Java-equivalent inference verification on exported model & reference vectors
    max_err = verify_logreg_scalar_inference(
        out_locked / "model_export.json",
        out_locked / "java_reference_vectors.json",
        atol=1e-5,
    )
    assert max_err < 1e-5

    # Step 2a: Exploratory bootstrap (< 2000) must withhold formal H1 verdict
    res_exp = run_pipeline(
        data_path=data_dir,
        out_dir=tmp_path / "out_unlocked_exploratory",
        classifier_type="logreg",
        full_factorial=False,
        unlock_external_test=True,
        freeze_manifest_path=out_locked / "freeze_manifest.json",
        n_bootstrap=50,
        seed=42,
    )
    assert res_exp["h1_preregistration_verdict"]["verdict"] == "exploratory_withheld"
    assert res_exp["h1_preregistration_verdict"]["exploratory_bootstrap"] is True

    # Step 2b: Formal unlocked run on external test building B using preregistered B=2000 bootstrap
    res = run_pipeline(
        data_path=data_dir,
        out_dir=out_unlocked,
        classifier_type="logreg",
        full_factorial=False,
        unlock_external_test=True,
        freeze_manifest_path=out_locked / "freeze_manifest.json",
        n_bootstrap=2000,
        seed=42,
    )

    assert res["is_synthetic_run"] is True
    assert "UNLOCKED" in res["external_test_status"]
    assert res["model_names"] == ["baseline", "+gravity", "+pressure", "+context", "full"]
    assert "test_external" in res["ablation_splits"]

    # On synthetic data with pocket/hand-swing rotations and train spikes, full(H1) should strongly beat 9-axis 2s baseline
    ext_base = res["ablation_splits"]["test_external"]["baseline"]
    ext_full = res["ablation_splits"]["test_external"]["full"]
    assert ext_full["window"]["two_pos_macro_f1"] > ext_base["window"]["two_pos_macro_f1"] + 0.03
    assert ext_full["window"]["two_pos_macro_f1"] >= 0.80
    assert ext_full["event"]["overall"]["two_pos_macro_f1"] >= 0.80

    # H1 preregistered verdict computed
    h1 = res["h1_preregistration_verdict"]
    assert h1 is not None
    assert h1["sufficient_sample"] is True
    assert h1["verdict"] == "supported"

    # Secondary analysis (a): hard negative comparison present
    hn = res["hard_negative_analysis"]
    assert hn["with_hard_negatives"] is not None
    assert hn["without_hard_negatives"] is not None

    # Secondary analysis (b): lobby re-ID with 15 s Wi-Fi beats/matches without Wi-Fi, plus 5/10/15/20 s sensitivity
    reid = res["lobby_reid"]
    assert reid["primary_wifi_max_age_s"] == 15.0
    assert reid["with_wifi"]["available"] is True
    assert reid["with_wifi"]["arrival_floor_accuracy"] >= 0.75
    assert reid["with_wifi"]["lobby_auto_precision"] >= reid["without_wifi"]["lobby_auto_precision"]
    assert set(reid["sensitivity_by_window_s"].keys()) == {"5s", "10s", "15s", "20s"}

    # Report & figures generated, with prominent synthetic-data warning and Wi-Fi sensitivity section
    report_txt = (out_unlocked / "report.md").read_text(encoding="utf-8")
    assert "합성 데이터" in report_txt
    assert "실제 연구 결과가 아닙니다" in report_txt
    assert "Wi-Fi 관측 창 민감도 분석" in report_txt
    assert (out_unlocked / "figures" / "ablation_f1.png").is_file()
    assert (out_unlocked / "figures" / "confusion_matrix_full_vs_baseline.png").is_file()
    assert (out_unlocked / "figures" / "bootstrap_ci.png").is_file()
    assert (out_unlocked / "figures" / "lobby_reid_comparison.png").is_file()

    # Check exported model structure for Java
    exported = json.loads((out_unlocked / "model_export.json").read_text(encoding="utf-8"))
    assert exported["classes"] == ["neither", "elevator", "escalator"]
    assert len(exported["coef"]) == 3
    assert len(exported["coef"][0]) == len(exported["feature_names"])
    assert "decoding" in exported
    vecs = json.loads((out_unlocked / "java_reference_vectors.json").read_text(encoding="utf-8"))
    assert len(vecs["vectors"]) >= 3


def test_full_factorial_and_gbm_options(tmp_path: Path) -> None:
    """Verify --full-factorial (8 models), --classifier gbm freeze hash & scalar tree verification."""
    data_dir = generate_full_synthetic_dataset(tmp_path / "synth_data", seed=123)
    res_fac = run_pipeline(data_dir, tmp_path / "out_fac", full_factorial=True, n_bootstrap=50)
    assert len(res_fac["model_names"]) == 8

    out_gbm = tmp_path / "out_gbm"
    res_gbm = run_pipeline(data_dir, out_gbm, classifier_type="gbm", n_bootstrap=50)
    assert res_gbm["classifier_type"] == "gbm"
    assert res_gbm["ablation_splits"]["test_internal"]["full"]["window"]["two_pos_macro_f1"] > 0.70
    assert res_gbm["model_export"]["scalar_verification_ran"] is True
    assert res_gbm["model_export"]["scalar_verification_max_err"] < 1e-5
    gbm_export = json.loads((out_gbm / "model_export.json").read_text(encoding="utf-8"))
    assert "gbm_state" in gbm_export and len(gbm_export["gbm_state"]["trees"]) > 0

    # Changing a training label must change GBM freeze_hash (proving fitted trees are included in the freeze!)
    ev_path = data_dir / "bupyeong_train_01" / "events.csv"
    orig_txt = ev_path.read_text(encoding="utf-8")
    ev_path.write_text(orig_txt.replace(",elevator,", ",stairs,", 1), encoding="utf-8")
    res_gbm2 = run_pipeline(data_dir, tmp_path / "out_gbm_mut", classifier_type="gbm", n_bootstrap=50)
    assert res_gbm2["freeze_hash"] != res_gbm["freeze_hash"]
