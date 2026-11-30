"""Export frozen lightweight model (logreg or gbm) and Java-porting reference test vectors."""

from __future__ import annotations

import json
import math
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

import numpy as np

from .decoding import DecodingParams
from .features import GAIT_FREQS_HZ, extract_window_features
from .models import TrainedClassifier
from .preprocess import GRAVITY_STD, GRID_FS_HZ, MAX_GAP_NS, PRS_EMA_ALPHA
from .schema import PreprocessedSession, TARGET_CLASSES, WindowRecord


def _softmax(logits: Sequence[float]) -> List[float]:
    m = max(logits)
    exps = [math.exp(v - m) for v in logits]
    s = sum(exps)
    return [e / s for e in exps]


def _sigmoid(x: float) -> float:
    if x >= 0.0:
        z = math.exp(-x)
        return 1.0 / (1.0 + z)
    z = math.exp(x)
    return z / (1.0 + z)


def export_model_bundle(
    model: TrainedClassifier,
    decoding: DecodingParams,
    freeze_hash: str,
    prep_by_session: Dict[str, PreprocessedSession],
    sample_windows: Sequence[WindowRecord],
    out_dir: Path,
    max_vectors: int = 6,
) -> Tuple[Path, Path]:
    """Export `model_export.json` and `java_reference_vectors.json` for 1:1 Android Java porting."""
    out_dir.mkdir(parents=True, exist_ok=True)
    model_path = out_dir / "model_export.json"
    vectors_path = out_dir / "java_reference_vectors.json"

    summary = model.freeze_summary()
    model_payload: Dict[str, Any] = {
        "schema_version": 2,
        "freeze_hash": freeze_hash,
        "model_name": model.config.name,
        "classifier_type": model.classifier_type,
        "feature_config": {
            "use_gravity": model.config.use_gravity,
            "use_pressure": model.config.use_pressure,
            "use_context_8s": model.config.use_context_8s,
        },
        "preprocessing": {
            "grid_fs_hz": GRID_FS_HZ,
            "window_s": 2.0,
            "stride_s": 2.0,
            "context_s": 8.0 if model.config.use_context_8s else 2.0,
            "max_gap_s": MAX_GAP_NS / 1e9,
            "prs_ema_alpha": PRS_EMA_ALPHA,
            "gravity_std": GRAVITY_STD,
            "gait_freqs_hz": list(GAIT_FREQS_HZ),
            "quaternion_order": ["qx", "qy", "qz", "qw"],
            "rotation_convention": "a_world = R(q) @ a_device (Android SensorManager.getRotationMatrixFromVector)",
        },
        "classes": list(TARGET_CLASSES),
        "fitted_classes": summary["fitted_classes"],
        "prob_link": summary["prob_link"],
        "feature_names": summary["feature_names"],
        "impute_medians": summary["impute_medians"],
        "scaler_mean": summary["scaler_mean"],
        "scaler_std": summary["scaler_std"],
        "decoding": decoding.to_dict(),
    }
    if model.classifier_type == "logreg":
        model_payload["coef"] = summary["coef"]
        model_payload["intercept"] = summary["intercept"]
        if summary["prob_link"] == "sigmoid":
            model_payload["inference_formula"] = (
                "z_j = (x_j - mean_j) / std_j; p1 = sigmoid(coef[0] @ z + intercept[0]); "
                "probs[fitted_classes[0]] = 1 - p1; probs[fitted_classes[1]] = p1; absent classes = 0.0"
            )
        else:
            model_payload["inference_formula"] = (
                "z_j = (x_j - mean_j) / std_j; logits = coef @ z + intercept; "
                "map softmax(logits) into fitted_classes slots"
            )
    elif model.classifier_type == "gbm":
        model_payload["gbm_state"] = summary["gbm_state"]
        model_payload["inference_formula"] = (
            "z_j = (x_j - mean_j) / std_j; raw = baseline_prediction + sum_trees(z); "
            "apply sigmoid (binary) or softmax (multiclass) and map to fitted_classes slots"
        )

    model_path.write_text(json.dumps(model_payload, indent=2, ensure_ascii=False), encoding="utf-8")

    # Select balanced representative windows across classes for Java porting verification
    picked: List[WindowRecord] = []
    by_cls: Dict[str, List[WindowRecord]] = {c: [] for c in TARGET_CLASSES}
    for w in sample_windows:
        if w.window_idx >= 4:
            by_cls.setdefault(w.target_class, []).append(w)
    for w in sample_windows:
        if not by_cls.get(w.target_class):
            by_cls.setdefault(w.target_class, []).append(w)

    per_cls = max(1, max_vectors // len(TARGET_CLASSES))
    for c in TARGET_CLASSES:
        cands = by_cls.get(c, [])
        if not cands:
            continue
        step = max(1, len(cands) // per_cls)
        for w in cands[::step][:per_cls]:
            picked.append(w)
    picked = picked[:max_vectors]

    vectors: List[Dict[str, Any]] = []
    for idx, w in enumerate(picked):
        prep = prep_by_session[w.session_id]
        step_2s = max(1, w.end_grid_idx - w.start_grid_idx)
        horizon_start = max(0, w.end_grid_idx - 4 * step_2s)
        horizon_end = w.end_grid_idx
        t_dec = w.t_end_ns

        t_rel_s = ((prep.t_grid_ns[horizon_start:horizon_end] - prep.t_grid_ns[horizon_start]) * 1e-9).tolist()

        def _masked_list(sensor_key: str, arr: np.ndarray) -> List[Any]:
            sub = arr[horizon_start:horizon_end].copy()
            bad = prep.src_max_ns[sensor_key][horizon_start:horizon_end] > t_dec
            if sub.ndim == 2:
                sub[bad, :] = np.nan
                return [[None if not np.isfinite(v) else float(v) for v in row] for row in sub]
            sub[bad] = np.nan
            return [None if not np.isfinite(v) else float(v) for v in sub]

        raw_feats = extract_window_features(prep, w, model.config)
        X_one = raw_feats.reshape(1, -1)
        std_feats = model.transform(X_one)[0]
        probs = model.predict_proba(X_one)[0]
        pred_idx = int(np.argmax(probs))

        vec_entry: Dict[str, Any] = {
            "vector_id": f"vec_{idx:02d}_{w.target_class}",
            "session_id": w.session_id,
            "window_idx": w.window_idx,
            "ground_truth_class": w.target_class,
            "raw_kind": w.raw_kind,
            "n_samples": horizon_end - horizon_start,
            "current_window_offset": w.start_grid_idx - horizon_start,
            "inputs_100hz": {
                "t_rel_s": [round(float(x), 6) for x in t_rel_s],
                "acc": _masked_list("ACC", prep.acc),
                "gyr": _masked_list("GYR", prep.gyr),
                "mag": _masked_list("MAG", prep.mag),
                "grv": _masked_list("GRV", prep.grv),
                "prs_smoothed": _masked_list("PRS", prep.prs),
            },
            "expected": {
                "features": [None if not np.isfinite(v) else float(v) for v in raw_feats],
                "standardized_features": [float(v) for v in std_feats],
                "probabilities": [float(v) for v in probs],
                "predicted_class": TARGET_CLASSES[pred_idx],
            },
        }
        vectors.append(vec_entry)

    vectors_payload = {
        "schema_version": 2,
        "freeze_hash": freeze_hash,
        "model_name": model.config.name,
        "classifier_type": model.classifier_type,
        "classes": list(TARGET_CLASSES),
        "feature_names": summary["feature_names"],
        "vectors": vectors,
    }
    vectors_path.write_text(json.dumps(vectors_payload, indent=2, ensure_ascii=False), encoding="utf-8")
    return model_path, vectors_path


def _map_raw_scores_to_probs(
    raw_scores: Sequence[float],
    fitted_classes: Sequence[int],
    prob_link: str,
    n_total_classes: int,
) -> List[float]:
    probs = [0.0] * n_total_classes
    if prob_link == "constant" and fitted_classes:
        probs[int(fitted_classes[0])] = 1.0
    elif prob_link == "sigmoid" and len(fitted_classes) == 2:
        p1 = _sigmoid(float(raw_scores[0]))
        probs[int(fitted_classes[0])] = 1.0 - p1
        probs[int(fitted_classes[1])] = p1
    else:
        sm = _softmax(raw_scores)
        for c_idx, p in zip(fitted_classes, sm):
            probs[int(c_idx)] = p
    return probs


def _eval_tree(nodes: Sequence[Dict[str, Any]], z: Sequence[float]) -> float:
    idx = 0
    while True:
        nd = nodes[idx]
        if nd["is_leaf"]:
            return float(nd["value"])
        fval = z[int(nd["feature_idx"])]
        if math.isnan(fval):
            idx = int(nd["left"]) if nd["missing_go_to_left"] else int(nd["right"])
        elif fval <= float(nd["num_threshold"]):
            idx = int(nd["left"])
        else:
            idx = int(nd["right"])


def verify_model_scalar_inference(model_path: Path, vectors_path: Path, atol: float = 1e-5) -> Tuple[bool, Optional[float]]:
    """Pure scalar verification (mirroring Java inference) for both `logreg` and `gbm` exports.

    Returns `(verified, max_abs_prob_err)`. Never silently returns 0.0 without verifying predictions.
    """
    m = json.loads(model_path.read_text(encoding="utf-8"))
    vdoc = json.loads(vectors_path.read_text(encoding="utf-8"))
    vectors = vdoc.get("vectors", [])
    if not vectors:
        return False, None

    medians = m["impute_medians"]
    means = m["scaler_mean"]
    stds = m["scaler_std"]
    fitted_classes = m.get("fitted_classes", list(range(len(m["classes"]))))
    prob_link = m.get("prob_link", "softmax")
    n_total = len(m["classes"])
    ctype = m.get("classifier_type")

    max_err = 0.0
    for vec in vectors:
        raw_f = vec["expected"]["features"]
        z = [(medians[j] if val is None else float(val) - 0.0) for j, val in enumerate(raw_f)]
        z = [(z[j] - means[j]) / stds[j] for j in range(len(z))]

        if ctype == "logreg":
            coef = m["coef"]
            intercept = m["intercept"]
            raw_scores = [
                float(intercept[r]) + sum(float(coef[r][j]) * z[j] for j in range(len(z)))
                for r in range(len(intercept))
            ]
        elif ctype == "gbm":
            gbm_state = m["gbm_state"]
            raw_scores = [float(v) for v in gbm_state["baseline_prediction"]]
            for iter_trees in gbm_state["trees"]:
                for k, tree_nodes in enumerate(iter_trees):
                    raw_scores[k] += _eval_tree(tree_nodes, z)
        else:
            return False, None

        probs = _map_raw_scores_to_probs(raw_scores, fitted_classes, prob_link, n_total)
        exp_probs = vec["expected"]["probabilities"]
        for p, ep in zip(probs, exp_probs):
            err = abs(p - ep)
            if err > max_err:
                max_err = err

    if max_err > atol:
        raise AssertionError(f"Exported scalar inference mismatch ({ctype}): max_err={max_err:.3e} > {atol}")
    return True, max_err


def verify_logreg_scalar_inference(model_path: Path, vectors_path: Path, atol: float = 1e-5) -> float:
    """Backwards-compatible wrapper returning max error (raises if unverified or > atol)."""
    verified, max_err = verify_model_scalar_inference(model_path, vectors_path, atol=atol)
    if not verified or max_err is None:
        raise AssertionError("Scalar inference verification did not run.")
    return max_err
