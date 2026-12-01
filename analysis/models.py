"""Lightweight classifiers (standardized logistic regression + optional small GBM) tuned strictly on val."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any, Dict, List, Optional, Sequence, Tuple

import numpy as np
from sklearn.ensemble import HistGradientBoostingClassifier
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import f1_score

from .features import FeatureConfig
from .schema import CLASS_TO_IDX, POSITIVE_CLASSES, TARGET_CLASSES, WindowRecord


def two_positive_macro_f1(y_true: np.ndarray, y_pred: np.ndarray) -> float:
    """ELESON-style two-positive macro F1: 0.5 * (F1_elevator + F1_escalator)."""
    pos_idxs = [CLASS_TO_IDX[c] for c in POSITIVE_CLASSES]
    scores = f1_score(y_true, y_pred, labels=pos_idxs, average=None, zero_division=0.0)
    return float(np.mean(scores))


def _serialize_gbm_trees(estimator: HistGradientBoostingClassifier) -> Dict[str, Any]:
    """Serialize learned HistGradientBoostingClassifier baseline + trees for freeze hashing & Java export."""
    baseline = np.asarray(estimator._baseline_prediction, dtype=np.float64).reshape(-1)
    iterations: List[List[List[Dict[str, Any]]]] = []
    for iter_preds in estimator._predictors:
        iter_trees: List[List[Dict[str, Any]]] = []
        for pred in iter_preds:
            nodes_out: List[Dict[str, Any]] = []
            for nd in pred.nodes:
                nodes_out.append({
                    "is_leaf": bool(nd["is_leaf"]),
                    "feature_idx": int(nd["feature_idx"]),
                    "num_threshold": float(nd["num_threshold"]),
                    "missing_go_to_left": bool(nd["missing_go_to_left"]),
                    "left": int(nd["left"]),
                    "right": int(nd["right"]),
                    "value": float(nd["value"]),
                })
            iter_trees.append(nodes_out)
        iterations.append(iter_trees)
    return {
        "baseline_prediction": [float(v) for v in baseline],
        "trees": iterations,
    }


@dataclass
class TrainedClassifier:
    config: FeatureConfig
    classifier_type: str  # "logreg" or "gbm"
    feature_names: List[str]
    impute_medians: np.ndarray  # shape (F,)
    scaler_mean: np.ndarray     # shape (F,)
    scaler_std: np.ndarray      # shape (F,)
    best_params: Dict[str, Any]
    val_pos_f1: Optional[float]
    estimator: Any              # sklearn estimator fitted on standardized features
    hard_negatives_included: bool = True
    tuned_on_val: bool = True

    def transform(self, X: np.ndarray) -> np.ndarray:
        Xc = np.asarray(X, dtype=np.float64).copy()
        if Xc.size == 0:
            return Xc
        bad = ~np.isfinite(Xc)
        if np.any(bad):
            col_idx = np.where(bad)[1]
            Xc[bad] = self.impute_medians[col_idx]
        return (Xc - self.scaler_mean) / self.scaler_std

    def predict_proba(self, X: np.ndarray) -> np.ndarray:
        if len(X) == 0:
            return np.empty((0, len(TARGET_CLASSES)), dtype=np.float64)
        Xs = self.transform(X)
        raw_probs = self.estimator.predict_proba(Xs)
        out = np.zeros((len(X), len(TARGET_CLASSES)), dtype=np.float64)
        for col_i, cls_idx in enumerate(self.estimator.classes_):
            out[:, int(cls_idx)] = raw_probs[:, col_i]
        return out

    def predict(self, X: np.ndarray) -> np.ndarray:
        probs = self.predict_proba(X)
        return np.argmax(probs, axis=1) if len(probs) > 0 else np.array([], dtype=np.int64)

    def freeze_summary(self) -> Dict[str, Any]:
        """Deterministic serializable representation of full learned state for freeze hashing & Java export."""
        fitted_classes = [int(c) for c in self.estimator.classes_]
        if len(fitted_classes) == 2:
            prob_link = "sigmoid"
        elif len(fitted_classes) == 1:
            prob_link = "constant"
        else:
            prob_link = "softmax"

        summary: Dict[str, Any] = {
            "name": self.config.name,
            "use_gravity": self.config.use_gravity,
            "use_pressure": self.config.use_pressure,
            "use_context_8s": self.config.use_context_8s,
            "classifier_type": self.classifier_type,
            "hard_negatives_included": self.hard_negatives_included,
            "tuned_on_val": self.tuned_on_val,
            "classes": list(TARGET_CLASSES),
            "fitted_classes": fitted_classes,
            "prob_link": prob_link,
            "feature_names": list(self.feature_names),
            "best_params": self.best_params,
            "impute_medians": [float(v) for v in self.impute_medians],
            "scaler_mean": [float(v) for v in self.scaler_mean],
            "scaler_std": [float(v) for v in self.scaler_std],
        }
        if self.classifier_type == "logreg":
            # Preserve exact fitted weights and prob_link (binary sigmoid vs multiclass softmax)
            summary["coef"] = [[float(x) for x in row] for row in self.estimator.coef_]
            summary["intercept"] = [float(x) for x in np.asarray(self.estimator.intercept_).reshape(-1)]
        elif self.classifier_type == "gbm":
            summary["gbm_state"] = _serialize_gbm_trees(self.estimator)
        return summary


def _fit_preprocessor(X_train: np.ndarray) -> Tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray]:
    X = np.asarray(X_train, dtype=np.float64).copy()
    n_f = X.shape[1]
    medians = np.zeros(n_f, dtype=np.float64)
    for j in range(n_f):
        col = X[:, j]
        fin = col[np.isfinite(col)]
        medians[j] = float(np.median(fin)) if len(fin) > 0 else 0.0
    bad = ~np.isfinite(X)
    if np.any(bad):
        X[bad] = medians[np.where(bad)[1]]
    mean = np.mean(X, axis=0)
    std = np.std(X, axis=0, ddof=0)
    std = np.where(std < 1e-8, 1.0, std)
    return medians, mean, std, (X - mean) / std


def _apply_preprocessor(
    X: np.ndarray, medians: np.ndarray, mean: np.ndarray, std: np.ndarray
) -> np.ndarray:
    Xc = np.asarray(X, dtype=np.float64).copy()
    bad = ~np.isfinite(Xc)
    if np.any(bad):
        Xc[bad] = medians[np.where(bad)[1]]
    return (Xc - mean) / std


def labels_to_array(windows: Sequence[WindowRecord]) -> np.ndarray:
    return np.array([CLASS_TO_IDX[w.target_class] for w in windows], dtype=np.int64)


def fit_and_tune_classifier(
    X_train: np.ndarray,
    y_train: np.ndarray,
    X_val: np.ndarray,
    y_val: np.ndarray,
    cfg: FeatureConfig,
    feature_names: List[str],
    classifier_type: str = "logreg",
    random_state: int = 42,
    hard_negatives_included: bool = True,
) -> TrainedClassifier:
    """Fit classifier on train and select hyperparameters strictly on validation windows.

    If `X_val` is empty, hyperparameter search is skipped and a single fixed, explicitly untuned
    default configuration is used so training data is never used to tune hyperparameters.
    """
    if len(X_train) == 0:
        raise ValueError("Cannot train classifier with 0 training windows.")

    medians, mean, std, Xtr_s = _fit_preprocessor(X_train)
    has_val = len(X_val) > 0

    if classifier_type == "logreg":
        if not has_val:
            default_c = 1.0
            est = LogisticRegression(
                C=default_c,
                class_weight="balanced",
                max_iter=1000,
                random_state=random_state,
            )
            est.fit(Xtr_s, y_train)
            return TrainedClassifier(
                config=cfg,
                classifier_type=classifier_type,
                feature_names=list(feature_names),
                impute_medians=medians,
                scaler_mean=mean,
                scaler_std=std,
                best_params={"C": default_c, "class_weight": "balanced", "untuned_default": True},
                val_pos_f1=None,
                estimator=est,
                hard_negatives_included=hard_negatives_included,
                tuned_on_val=False,
            )

        Xva_s = _apply_preprocessor(X_val, medians, mean, std)
        best_score = -1.0
        best_est: Any = None
        best_params: Dict[str, Any] = {}
        for c_val in (0.01, 0.05, 0.1, 0.3, 1.0, 3.0, 10.0):
            est = LogisticRegression(
                C=c_val,
                class_weight="balanced",
                max_iter=1000,
                random_state=random_state,
            )
            est.fit(Xtr_s, y_train)
            preds = est.predict(Xva_s)
            score = two_positive_macro_f1(y_val, preds)
            if score > best_score + 1e-9:
                best_score = score
                best_est = est
                best_params = {"C": c_val, "class_weight": "balanced"}
        return TrainedClassifier(
            config=cfg,
            classifier_type=classifier_type,
            feature_names=list(feature_names),
            impute_medians=medians,
            scaler_mean=mean,
            scaler_std=std,
            best_params=best_params,
            val_pos_f1=float(best_score),
            estimator=best_est,
            hard_negatives_included=hard_negatives_included,
            tuned_on_val=True,
        )

    elif classifier_type == "gbm":
        classes, counts = np.unique(y_train, return_counts=True)
        total = float(len(y_train))
        w_map = {int(c): total / (len(classes) * float(cnt)) for c, cnt in zip(classes, counts)}
        sample_weight = np.array([w_map[int(y)] for y in y_train], dtype=np.float64)

        default_gbm = {"max_depth": 3, "learning_rate": 0.05, "max_iter": 80, "min_samples_leaf": 10}
        if not has_val:
            est = HistGradientBoostingClassifier(**default_gbm, random_state=random_state)
            est.fit(Xtr_s, y_train, sample_weight=sample_weight)
            return TrainedClassifier(
                config=cfg,
                classifier_type=classifier_type,
                feature_names=list(feature_names),
                impute_medians=medians,
                scaler_mean=mean,
                scaler_std=std,
                best_params={**default_gbm, "untuned_default": True},
                val_pos_f1=None,
                estimator=est,
                hard_negatives_included=hard_negatives_included,
                tuned_on_val=False,
            )

        Xva_s = _apply_preprocessor(X_val, medians, mean, std)
        best_score = -1.0
        best_est = None
        best_params = {}
        grid = [
            default_gbm,
            {"max_depth": 3, "learning_rate": 0.10, "max_iter": 80, "min_samples_leaf": 10},
            {"max_depth": 4, "learning_rate": 0.08, "max_iter": 100, "min_samples_leaf": 15},
        ]
        for params in grid:
            est = HistGradientBoostingClassifier(**params, random_state=random_state)
            est.fit(Xtr_s, y_train, sample_weight=sample_weight)
            preds = est.predict(Xva_s)
            score = two_positive_macro_f1(y_val, preds)
            if score > best_score + 1e-9:
                best_score = score
                best_est = est
                best_params = dict(params)
        return TrainedClassifier(
            config=cfg,
            classifier_type=classifier_type,
            feature_names=list(feature_names),
            impute_medians=medians,
            scaler_mean=mean,
            scaler_std=std,
            best_params=best_params,
            val_pos_f1=float(best_score),
            estimator=best_est,
            hard_negatives_included=hard_negatives_included,
            tuned_on_val=True,
        )

    else:
        raise ValueError(f"Unsupported classifier_type: {classifier_type!r}")
