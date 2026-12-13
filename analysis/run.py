"""End-to-end CLI entrypoint: `python -m analysis.run --data <dir> --out <dir>`."""

from __future__ import annotations

import argparse
import json
from datetime import datetime
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

import numpy as np

from .buildings import LOBBY_REID_BUILDING_ID
from .decoding import DecodingParams, decode_all_sessions, tune_decoding_params_on_val
from .export_model import export_model_bundle, verify_model_scalar_inference
from .features import GAIT_FREQS_HZ, FeatureConfig, extract_feature_matrix, get_ablation_configs
from .loader import discover_sessions, load_session_ref
from .metrics import (
    evaluate_events,
    evaluate_h1_preregistration,
    evaluate_windows,
    paired_session_bootstrap,
)
from .models import TrainedClassifier, fit_and_tune_classifier, labels_to_array
from .preprocess import GRAVITY_STD, GRID_FS_HZ, MAX_GAP_NS, PRS_EMA_ALPHA, preprocess_session
from .reid import DEFAULT_WIFI_MAX_AGE_S, evaluate_lobby_reid_loso_suite, evaluate_lobby_reid_suite
from .report import generate_report
from .schema import (
    EXTERNAL_TEST_BUILDINGS,
    HARD_NEGATIVE_KINDS,
    KST,
    POSITIVE_CLASSES,
    EventRecord,
    ExternalTestLockError,
    FreezeManifest,
    PreprocessedSession,
    PredictedEvent,
    SessionData,
    SessionRef,
    WindowRecord,
    assign_splits,
    compute_freeze_hash,
    verify_external_test_unlock,
)
from .windowing import BOUNDARY_SENSITIVITY_NS, STRIDE_SEC, WINDOW_SEC, build_session_windows


def _collect_windows(
    sessions: Sequence[SessionData],
    prep_by_sid: Dict[str, PreprocessedSession],
) -> List[WindowRecord]:
    out: List[WindowRecord] = []
    for s in sessions:
        out.extend(build_session_windows(s, prep_by_sid[s.session_id]))
    return out


def _gt_by_session(sessions: Sequence[SessionData]) -> Dict[str, List[EventRecord]]:
    return {s.session_id: list(s.events) for s in sessions}


def _predict_loso_events(
    sessions: Sequence[SessionData],
    train_windows: Sequence[WindowRecord],
    X_train: np.ndarray,
    y_train: np.ndarray,
    val_windows: Sequence[WindowRecord],
    X_val: np.ndarray,
    y_val: np.ndarray,
    val_gt: Dict[str, List[EventRecord]],
    cfg: FeatureConfig,
    feature_names: List[str],
    classifier_type: str,
    seed: int,
) -> Dict[str, List[PredictedEvent]]:
    """Reuse only per-window raw features. Fit imputation, scaling and detection anew per fold."""
    predictions: Dict[str, List[PredictedEvent]] = {}
    window_sids = np.asarray([w.session_id for w in train_windows])
    for session in sessions:
        held = window_sids == session.session_id
        if not held.any() or np.unique(y_train[~held]).size < 2:
            # Absent key means unavailable. A fitted detector with no detections returns [].
            continue
        model = fit_and_tune_classifier(
            X_train[~held], y_train[~held], X_val, y_val, cfg=cfg, feature_names=feature_names,
            classifier_type=classifier_type, random_state=seed, hard_negatives_included=True,
        )
        decoding = (
            tune_decoding_params_on_val(val_windows, model.predict_proba(X_val), val_gt)
            if val_windows else DecodingParams()
        )
        windows = [train_windows[i] for i in np.flatnonzero(held)]
        predictions.update(decode_all_sessions(windows, model.predict_proba(X_train[held]), decoding))
    return predictions


def _evaluate_split_for_model(
    model: TrainedClassifier,
    decoding: DecodingParams,
    sessions: Sequence[SessionData],
    prep_by_sid: Dict[str, PreprocessedSession],
    windows: Sequence[WindowRecord],
) -> Tuple[Dict[str, Any], np.ndarray, Dict[str, List[PredictedEvent]]]:
    X, _ = extract_feature_matrix(prep_by_sid, windows, model.config)
    probs = model.predict_proba(X)
    y_pred = np.argmax(probs, axis=1) if len(probs) > 0 else np.array([], dtype=np.int64)
    win_metrics = evaluate_windows(windows, y_pred, exclude_near_boundary_2s=False)
    win_no_bnd = evaluate_windows(windows, y_pred, exclude_near_boundary_2s=True)
    pred_events = decode_all_sessions(windows, probs, decoding)
    ev_metrics = evaluate_events(sessions, windows, pred_events, iou_threshold=0.5)
    return (
        {
            "window": win_metrics,
            "window_no_boundary_2s": win_no_bnd,
            "event": ev_metrics,
            "decoding_params": decoding.to_dict(),
            "best_params": model.best_params,
        },
        y_pred,
        pred_events,
    )


def run_pipeline(
    data_path: Path | str,
    out_dir: Path | str,
    classifier_type: str = "logreg",
    full_factorial: bool = False,
    unlock_external_test: bool = False,
    freeze_manifest_path: Optional[Path | str] = None,
    n_bootstrap: int = 2000,
    seed: int = 42,
    wifi_max_age_s: float = DEFAULT_WIFI_MAX_AGE_S,
) -> Dict[str, Any]:
    """Run the full Gil-Teuim analysis pipeline and generate report, figures, and exported model."""
    out_path = Path(out_dir)
    out_path.mkdir(parents=True, exist_ok=True)

    # Step 1: Discover session.json metadata ONLY; defer reading building B CSVs until unlock succeeds!
    refs = discover_sessions(data_path)
    if not refs:
        raise ValueError(f"No sessions found at {data_path}")

    assign_splits(refs)
    refs_by_role: Dict[str, List[SessionRef]] = {
        "train": [],
        "val": [],
        "test_internal": [],
        "test_external": [],
        "dev": [],
    }
    for r in refs:
        role = r.split_role or "train"
        refs_by_role.setdefault(role, []).append(r)

    if not refs_by_role["train"]:
        raise ValueError("No 'train' sessions found after splitting.")

    # Sanity check: zero session overlap across splits (excluding dev test recordings from modeling)
    seen_sids: set[str] = set()
    for role in ("train", "val", "test_internal", "test_external", "dev"):
        role_sids = {r.session_id for r in refs_by_role[role]}
        overlap = seen_sids & role_sids
        if overlap:
            raise RuntimeError(f"Session leakage detected across splits: {overlap}")
        seen_sids |= role_sids

    # Materialize ONLY development splits (train/val/test_internal); NEVER open test_external CSVs yet!
    dev_roles = ("train", "val", "test_internal")
    by_role: Dict[str, List[SessionData]] = {
        "train": [],
        "val": [],
        "test_internal": [],
        "test_external": [],
    }
    prep_by_sid: Dict[str, PreprocessedSession] = {}
    win_by_role: Dict[str, List[WindowRecord]] = {}
    for role in dev_roles:
        for ref in refs_by_role[role]:
            s = load_session_ref(ref)
            by_role[role].append(s)
            prep_by_sid[s.session_id] = preprocess_session(s)
        win_by_role[role] = _collect_windows(by_role[role], prep_by_sid)

    configs = get_ablation_configs(full_factorial=full_factorial)
    trained_models: Dict[str, TrainedClassifier] = {}
    decoding_by_model: Dict[str, DecodingParams] = {}

    y_train = labels_to_array(win_by_role["train"])
    y_val = labels_to_array(win_by_role["val"])
    val_gt = _gt_by_session(by_role["val"])
    reid_train_bldg = [s for s in by_role["train"] if s.building_key == LOBBY_REID_BUILDING_ID]
    reid_roles = {
        role for role in dev_roles
        if any(s.building_key == LOBBY_REID_BUILDING_ID for s in by_role[role])
    }
    use_loso = reid_roles == {"train"}
    loso_preds: Dict[str, List[PredictedEvent]] = {}

    for cfg in configs:
        X_tr, fnames = extract_feature_matrix(prep_by_sid, win_by_role["train"], cfg)
        X_va, _ = extract_feature_matrix(prep_by_sid, win_by_role["val"], cfg)
        model = fit_and_tune_classifier(
            X_tr,
            y_train,
            X_va,
            y_val,
            cfg=cfg,
            feature_names=fnames,
            classifier_type=classifier_type,
            random_state=seed,
            hard_negatives_included=True,
        )
        trained_models[cfg.name] = model
        if len(X_va) > 0:
            val_probs = model.predict_proba(X_va)
            dec = tune_decoding_params_on_val(win_by_role["val"], val_probs, val_gt)
        else:
            dec = DecodingParams()
        decoding_by_model[cfg.name] = dec
        if use_loso and len(reid_train_bldg) >= 2 and cfg.name == "full":
            loso_preds = _predict_loso_events(
                reid_train_bldg, win_by_role["train"], X_tr, y_train,
                win_by_role["val"], X_va, y_val, val_gt, cfg, fnames, classifier_type, seed,
            )

    # Secondary Analysis (a) model fit BEFORE freezing so the no-hard-negatives detector & decoder are
    # included in freeze_hash before building B can ever be unlocked!
    full_cfg = trained_models["full"].config
    tr_no_hn = [w for w in win_by_role["train"] if w.raw_kind not in HARD_NEGATIVE_KINDS]
    m_no_hn: Optional[TrainedClassifier] = None
    dec_no_hn: Optional[DecodingParams] = None
    no_hn_unavailable_reason: Optional[str] = None
    if len(tr_no_hn) == 0 or len(tr_no_hn) == len(win_by_role["train"]):
        no_hn_unavailable_reason = "No wait/pass hard-negative windows to exclude in train split."
    else:
        y_tr_no_hn = labels_to_array(tr_no_hn)
        if len(np.unique(y_tr_no_hn)) < 2:
            no_hn_unavailable_reason = "Excluding wait/pass leaves fewer than 2 classes in train split."
        else:
            X_tr_no_hn, fnames_hn = extract_feature_matrix(prep_by_sid, tr_no_hn, full_cfg)
            X_va_full, _ = extract_feature_matrix(prep_by_sid, win_by_role["val"], full_cfg)
            m_no_hn = fit_and_tune_classifier(
                X_tr_no_hn,
                y_tr_no_hn,
                X_va_full,
                y_val,
                cfg=full_cfg,
                feature_names=fnames_hn,
                classifier_type=classifier_type,
                random_state=seed,
                hard_negatives_included=False,
            )
            dec_no_hn = (
                tune_decoding_params_on_val(win_by_role["val"], m_no_hn.predict_proba(X_va_full), val_gt)
                if len(X_va_full) > 0
                else DecodingParams()
            )

    # Compute deterministic freeze hash over preprocessing settings + ALL primary & secondary detectors
    freeze_payload = {
        "classifier_type": classifier_type,
        "full_factorial": full_factorial,
        "preprocessing": {
            "grid_fs_hz": GRID_FS_HZ,
            "max_gap_ns": MAX_GAP_NS,
            "prs_ema_alpha": PRS_EMA_ALPHA,
            "gravity_std": GRAVITY_STD,
            "window_s": WINDOW_SEC,
            "stride_s": STRIDE_SEC,
            "boundary_sensitivity_ns": BOUNDARY_SENSITIVITY_NS,
            "gait_freqs_hz": list(GAIT_FREQS_HZ),
        },
        "models": {
            name: {
                "classifier": trained_models[name].freeze_summary(),
                "decoding": decoding_by_model[name].to_dict(),
            }
            for name in [c.name for c in configs]
        },
        "secondary_no_hard_negatives": (
            {
                "classifier": m_no_hn.freeze_summary(),
                "decoding": dec_no_hn.to_dict(),
            }
            if m_no_hn is not None and dec_no_hn is not None
            else None
        ),
    }
    freeze_hash = compute_freeze_hash(freeze_payload)

    # Enforce code-level external test lock for building B (ganseok_stn)
    manifest_p = Path(freeze_manifest_path) if freeze_manifest_path is not None else None
    verified_manifest = verify_external_test_unlock(
        unlock_external_test=unlock_external_test,
        freeze_manifest_path=manifest_p,
        current_freeze_hash=freeze_hash,
    )

    if not unlock_external_test:
        manifest = FreezeManifest(
            schema_version=1,
            created_kst=datetime.now(KST).isoformat(timespec="seconds"),
            freeze_hash=freeze_hash,
            classifier_type=classifier_type,
            train_session_ids=[s.session_id for s in by_role["train"]],
            val_session_ids=[s.session_id for s in by_role["val"]],
            model_names=[c.name for c in configs],
            payload=freeze_payload,
        )
        manifest.save(out_path / "freeze_manifest.json")
        external_status = (
            f"LOCKED ({len(refs_by_role['test_external'])} external sessions deferred & excluded; freeze_manifest.json saved)"
            if refs_by_role["test_external"]
            else "LOCKED (no external test sessions present; freeze_manifest.json saved)"
        )
        eval_roles = [r for r in ("val", "test_internal") if by_role[r]]
    else:
        assert verified_manifest is not None
        # Only now open and preprocess external test building B recordings (strictly filtered to EXTERNAL_TEST_BUILDINGS)
        for ref in refs_by_role["test_external"]:
            if ref.building_key not in EXTERNAL_TEST_BUILDINGS:
                continue
            s = load_session_ref(ref)
            by_role["test_external"].append(s)
            prep_by_sid[s.session_id] = preprocess_session(s)
        win_by_role["test_external"] = _collect_windows(by_role["test_external"], prep_by_sid)
        external_status = (
            f"UNLOCKED (verified freeze_hash={freeze_hash[:12]} on {len(by_role['test_external'])} B sessions)"
        )
        eval_roles = [r for r in ("val", "test_internal", "test_external") if by_role[r]]

    # Evaluate all ablation models on each active evaluation split
    ablation_splits: Dict[str, Dict[str, Any]] = {}
    bootstrap_vs_baseline: Dict[str, Dict[str, Any]] = {}
    preds_by_split_model: Dict[str, Dict[str, Dict[str, List[PredictedEvent]]]] = {}
    evaluable_sessions_by_role: Dict[str, List[SessionData]] = {}

    for role in eval_roles:
        ablation_splits[role] = {}
        win_preds_map: Dict[str, np.ndarray] = {}
        ev_preds_map: Dict[str, Dict[str, List[PredictedEvent]]] = {}

        # Restrict evaluation & bootstrap strictly to evaluable sessions (those producing >= 1 window)
        win_sids = {w.session_id for w in win_by_role[role]}
        eval_sessions = [s for s in by_role[role] if s.session_id in win_sids]
        evaluable_sessions_by_role[role] = eval_sessions

        for cfg in configs:
            res, yp, pe = _evaluate_split_for_model(
                trained_models[cfg.name],
                decoding_by_model[cfg.name],
                eval_sessions,
                prep_by_sid,
                win_by_role[role],
            )
            ablation_splits[role][cfg.name] = res
            win_preds_map[cfg.name] = yp
            ev_preds_map[cfg.name] = pe

        preds_by_split_model[role] = ev_preds_map

        # Session-level paired bootstrap vs baseline on the exact same evaluable sessions
        bootstrap_vs_baseline[role] = {}
        if "baseline" in win_preds_map:
            for cfg in configs:
                if cfg.name == "baseline":
                    continue
                bootstrap_vs_baseline[role][cfg.name] = paired_session_bootstrap(
                    sessions=eval_sessions,
                    windows=win_by_role[role],
                    preds_a_win=win_preds_map["baseline"],
                    preds_b_win=win_preds_map[cfg.name],
                    preds_a_events=ev_preds_map["baseline"],
                    preds_b_events=ev_preds_map[cfg.name],
                    n_bootstrap=n_bootstrap,
                    seed=seed,
                )

    # Preregistered H1 verdict (always emitted when unlocked & external B cohort was opened, even with 0 evaluable sessions)
    h1_verdict = None
    ext_b_evaluable = [
        s for s in evaluable_sessions_by_role.get("test_external", []) if s.building_key in EXTERNAL_TEST_BUILDINGS
    ]
    if unlock_external_test and "test_external" in ablation_splits and "full" in ablation_splits["test_external"]:
        h1_verdict = evaluate_h1_preregistration(
            n_sessions=len(ext_b_evaluable),
            base_win=ablation_splits["test_external"]["baseline"]["window"],
            full_win=ablation_splits["test_external"]["full"]["window"],
            base_ev=ablation_splits["test_external"]["baseline"]["event"],
            full_ev=ablation_splits["test_external"]["full"]["event"],
            bootstrap_res=bootstrap_vs_baseline["test_external"]["full"],
        )

    # Secondary Analysis (a): Hard-negative (wait/pass) inclusion vs exclusion (using pre-frozen m_no_hn)
    primary_eval_role = (
        "test_external"
        if "test_external" in ablation_splits
        else ("test_internal" if "test_internal" in ablation_splits else "val")
    )
    hard_negative_analysis: Dict[str, Any] = {
        "eval_split": primary_eval_role,
        "with_hard_negatives": None,
        "without_hard_negatives": None,
        "unavailable_reason": no_hn_unavailable_reason,
    }
    if primary_eval_role in ablation_splits:
        hard_negative_analysis["with_hard_negatives"] = ablation_splits[primary_eval_role]["full"]
        if m_no_hn is not None and dec_no_hn is not None:
            res_no_hn, _, _ = _evaluate_split_for_model(
                m_no_hn,
                dec_no_hn,
                evaluable_sessions_by_role[primary_eval_role],
                prep_by_sid,
                win_by_role[primary_eval_role],
            )
            hard_negative_analysis["without_hard_negatives"] = res_no_hn
            hard_negative_analysis["unavailable_reason"] = None

    # Secondary Analysis (b): Floor & Entrance (Lobby) Re-Identification on configured target building
    # Amendment 2.3 permits LOSO only for a train-only target cohort.
    if not use_loso:
        has_internal = "test_internal" in reid_roles
        reid_preds = preds_by_split_model.get("test_internal", {}).get("full", {})
        lobby_reid = evaluate_lobby_reid_suite(
            train_sessions=by_role["train"] if has_internal else [],
            test_sessions=by_role["test_internal"],
            prep_by_session=prep_by_sid,
            preds_by_session=reid_preds,
            target_building=LOBBY_REID_BUILDING_ID,
            primary_max_age_s=wifi_max_age_s,
        )
        lobby_reid["eval_split"] = "test_internal" if has_internal else "not_applicable"
        if not has_internal:
            reason = (
                f"개정 2.3 평가 대상 아님 (실제 역할 {', '.join(sorted(reid_roles))}). "
                "내부 시험 세션이 없으면 모든 연구 세션이 train이어야 합니다."
                if reid_roles else f"{LOBBY_REID_BUILDING_ID} 연구 세션이 없습니다."
            )
            for mode in [lobby_reid["with_wifi"], lobby_reid["without_wifi"],
                         *lobby_reid["sensitivity_by_window_s"].values()]:
                mode["unavailable_reason"] = reason
    else:
        unavailable = [s.session_id for s in reid_train_bldg if s.session_id not in loso_preds]
        lobby_reid = evaluate_lobby_reid_loso_suite(
            sessions=reid_train_bldg,
            prep_by_session=prep_by_sid,
            preds_by_session=loso_preds,
            unavailable_detector_sessions=unavailable,
            target_building=LOBBY_REID_BUILDING_ID,
            primary_max_age_s=wifi_max_age_s,
        )
        lobby_reid["eval_split"] = "train_loso"
        lobby_reid["unavailable_detector_sessions"] = unavailable
    lobby_reid["detector_in_sample"] = False

    # Export final model + Java reference vectors (from val/train windows, never touching B!)
    sample_windows = win_by_role["val"] if win_by_role["val"] else win_by_role["train"]
    model_path, vectors_path = export_model_bundle(
        model=trained_models["full"],
        decoding=decoding_by_model["full"],
        freeze_hash=freeze_hash,
        prep_by_session=prep_by_sid,
        sample_windows=sample_windows,
        out_dir=out_path,
    )
    scalar_verified, scalar_err = verify_model_scalar_inference(model_path, vectors_path)

    # Summarize splits and sensor quality (excluding external B payloads when locked)
    visible_roles = ("train", "val", "test_internal", "test_external") if unlock_external_test else ("train", "val", "test_internal")
    split_summary: Dict[str, Any] = {}
    for role in ("train", "val", "test_internal", "test_external"):
        if role == "test_external" and not unlock_external_test:
            r_refs = refs_by_role[role]
            if not r_refs:
                continue
            split_summary[role] = {
                "n_sessions": len(r_refs),
                "buildings": sorted({r.building_key for r in r_refs}),
                "n_windows": 0,
                "ev_events": 0,
                "es_events": 0,
                "non_ride_hours": 0.0,
                "any_synthetic": any(r.is_synthetic for r in r_refs),
                "locked": True,
            }
            continue
        rs = by_role[role]
        if not rs:
            continue
        ws = win_by_role.get(role, [])
        ev_cnt = sum(1 for s in rs for e in s.events if e.target_class == "elevator")
        es_cnt = sum(1 for s in rs for e in s.events if e.target_class == "escalator")
        nr_hr = sum((w.t_end_ns - w.t_start_ns) for w in ws if w.target_class == "neither") / (3600.0 * 1e9)
        split_summary[role] = {
            "n_sessions": len(rs),
            "buildings": sorted({s.building_key for s in rs}),
            "n_windows": len(ws),
            "ev_events": ev_cnt,
            "es_events": es_cnt,
            "non_ride_hours": float(nr_hr),
            "any_synthetic": any(s.is_synthetic for s in rs),
            "locked": False,
        }

    session_quality_rows: List[Dict[str, Any]] = []
    loaded_sessions: List[SessionData] = []
    for role in visible_roles:
        for s in by_role[role]:
            loaded_sessions.append(s)
            st = s.quality.sensor_stats
            max_gaps = [v["max_gap_ms"] for v in st.values() if v.get("max_gap_ms") is not None]
            gaps_500 = sum(int(v.get("gaps_over_500ms", 0)) for v in st.values())
            session_quality_rows.append({
                "session_id": s.session_id,
                "building": s.building_key,
                "split_role": role,
                "acc_hz": st.get("ACC", {}).get("effective_hz"),
                "grv_hz": st.get("GRV", {}).get("effective_hz"),
                "prs_hz": st.get("PRS", {}).get("effective_hz"),
                "max_gap_ms": max(max_gaps) if max_gaps else None,
                "gaps_over_500ms": gaps_500,
                "nonmono_total": int(sum(s.quality.nonmono_counts.values())),
                "unit_warnings": list(s.quality.unit_warnings),
                "warnings": list(s.quality.warnings),
            })

    results: Dict[str, Any] = {
        "is_synthetic_run": any(r.is_synthetic for r in refs),
        "classifier_type": classifier_type,
        "full_factorial": full_factorial,
        "freeze_hash": freeze_hash,
        "external_test_status": external_status,
        "model_names": [c.name for c in configs],
        "split_summary": split_summary,
        "session_quality_rows": session_quality_rows,
        "ablation_splits": ablation_splits,
        "bootstrap_vs_baseline": bootstrap_vs_baseline,
        "h1_preregistration_verdict": h1_verdict,
        "hard_negative_analysis": hard_negative_analysis,
        "lobby_reid": lobby_reid,
        "model_export": {
            "model_path": model_path.name,
            "vectors_path": vectors_path.name,
            "scalar_verification_ran": bool(scalar_verified),
            "scalar_verification_max_err": float(f"{scalar_err:.3e}") if scalar_err is not None else None,
        },
    }

    (out_path / "results.json").write_text(json.dumps(results, indent=2, ensure_ascii=False), encoding="utf-8")

    sessions_by_id = {s.session_id: s for s in loaded_sessions}
    report_path = generate_report(results, sessions_by_id, prep_by_sid, preds_by_split_model, out_path)
    results["report_path"] = str(report_path)
    return results


def build_arg_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="Gil-Teuim (길트임) Sensor Analysis Pipeline")
    p.add_argument("--data", required=True, help="Path to session folder, ZIP archive, or directory of sessions/ZIPs")
    p.add_argument("--out", required=True, help="Output directory for report.md, figures/, and exported model JSONs")
    p.add_argument("--classifier", choices=("logreg", "gbm"), default="logreg", help="Classifier family (default: logreg)")
    p.add_argument("--full-factorial", action="store_true", help="Run all 2x2x2=8 ablation combinations instead of core 5")
    p.add_argument(
        "--unlock-external-test",
        action="store_true",
        help="Unlock external test building B (ganseok_stn); requires matching --freeze-manifest",
    )
    p.add_argument(
        "--freeze-manifest",
        default=None,
        help="Path to freeze_manifest.json created prior to unlocking building B",
    )
    p.add_argument("--bootstrap", type=int, default=2000, help="Number of paired session bootstrap replicates (default: 2000)")
    p.add_argument("--seed", type=int, default=42, help="Random seed (default: 42)")
    p.add_argument(
        "--wifi-max-age-s",
        type=float,
        default=DEFAULT_WIFI_MAX_AGE_S,
        help="Primary Wi-Fi lookback window in seconds (t_recv <= t_board and t_seen >= t_board - window; default: 15.0)",
    )
    return p


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    try:
        res = run_pipeline(
            data_path=args.data,
            out_dir=args.out,
            classifier_type=args.classifier,
            full_factorial=args.full_factorial,
            unlock_external_test=args.unlock_external_test,
            freeze_manifest_path=args.freeze_manifest,
            n_bootstrap=args.bootstrap,
            seed=args.seed,
            wifi_max_age_s=args.wifi_max_age_s,
        )
    except ExternalTestLockError as exc:
        print(f"EXTERNAL TEST LOCK ERROR: {exc}")
        return 2
    print(f"Report generated: {res['report_path']}")
    print(f"Freeze hash:      {res['freeze_hash']}")
    print(f"External test B:  {res['external_test_status']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
