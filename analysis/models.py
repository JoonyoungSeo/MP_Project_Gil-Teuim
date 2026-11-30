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


@dataclass
class TrainedClassifier:
    config: FeatureConfig
    classifier_type: str  # "logreg" or "gbm"
    feature_names: List[str]
    impute_medians: np.ndarray  # shape (F,)
    scaler_mean: np.ndarray     # shape (F,)
    scaler_std: np.ndarray      # shape (F,)
    best_params: Dict[str, Any]
    val_pos_f1: float
    estimator: Any              # sklearn estimator fitted on standardized features
    hard_negatives_included: bool = True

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
        # Ensure output columns always align to TARGET_CLASSES indices [0, 1, 2]
        out = np.zeros((len(X), len(TARGET_CLASSES)), dtype=np.float64)
        for col_i, cls_idx in enumerate(self.estimator.classes_):
            out[:, int(cls_idx)] = raw_probs[:, col_i]
        return out

    def predict(self, X: np.ndarray) -> np.ndarray:
        probs = self.predict_proba(X)
        return np.argmax(probs, axis=1) if len(probs) > 0 else np.array([], dtype=np.int64)

    def freeze_summary(self) -> Dict[str, Any]:
        """Deterministic serializable representation for freeze hashing & Java export."""
        summary: Dict[str, Any] = {
            "name": self.config.name,
            "use_gravity": self.config.use_gravity,
            "use_pressure": self.config.use_pressure,
            "use_context_8s": self.config.use_context_8s,
            "classifier_type": self.classifier_type,
            "hard_negatives_included": self.hard_negatives_included,
            "classes": list(TARGET_CLASSES),
            "feature_names": list(self.feature_names),
            "best_params": self.best_params,
            "impute_medians": [round(float(v), 10) for v in self.impute_medians],
            "scaler_mean": [round(float(v), 10) for v in self.scaler_mean],
            "scaler_std": [round(float(v), 10) for v in self.scaler_std],
        }
        if self.classifier_type == "logreg":
            # Re-align coef/intercept rows to TARGET_CLASSES order
            n_f = len(self.feature_names)
            coef = np.zeros((len(TARGET_CLASSES), n_f), dtype=np.float64)
            intercept = np.zeros((len(TARGET_CLASSES),), dtype=np.float64)
            est_classes = list(self.estimator.classes_)
            if len(est_classes) == 2 and self.estimator.coef_.shape[0] == 1:
                # Binary fallback if a synthetic/degenerate split missed one class
                c0, c1 = int(est_classes[0]), int(est_classes[1])
                coef[c1] = self.estimator.coef_[0]
                coef[c0] = -self.estimator.coef_[0]
                intercept[c1] = float(self.estimator.intercept_[0])
                intercept[c0] = -float(self.estimator.intercept_[0])
            else:
                for row_i, cls_idx in enumerate(est_classes):
                    coef[int(cls_idx)] = self.estimator.coef_[row_i]
                    intercept[int(cls_idx)] = float(self.estimator.intercept_[row_i])
            summary["coef"] = [[round(float(x), 10) for x in row] for row in coef]
            summary["intercept"] = [round(float(x), 10) for x in intercept]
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
    """Fit classifier on train and select hyperparameters strictly on val."""
    if len(X_train) == 0:
        raise ValueError("Cannot train classifier with 0 training windows.")

    medians, mean, std, Xtr_s = _fit_preprocessor(X_train)
    use_val = len(X_val) > 0
    Xva_s = _apply_preprocessor(X_val, medians, mean, std) if use_val else Xtr_s
    y_eval = y_val if use_val else y_train

    best_score = -1.0
    best_est: Any = None
    best_params: Dict[str, Any] = {}

    if classifier_type == "logreg":
        c_grid = [0.01, 0.05, 0.1, 0.3, 1.0, 3.0, 10.0]
        for c_val in c_grid:
            est = LogisticRegression(
                C=c_val,
                class_weight="balanced",
                max_iter=1000,
                random_state=random_state,
            )
            est.fit(Xtr_s, y_train)
            preds = est.predict(Xva_s)
            score = two_positive_macro_f1(y_eval, preds)
            if score > best_score + 1e-9:
                best_score = score
                best_est = est
                best_params = {"C": c_val, "class_weight": "balanced"}
    elif classifier_type == "gbm":
        # Lightweight tree model option; balanced sample weights
        classes, counts = np.unique(y_train, return_counts=True)
        total = float(len(y_train))
        w_map = {int(c): total / (len(classes) * float(cnt)) for c, cnt in zip(classes, counts)}
        sample_weight = np.array([w_map[int(y)] for y in y_train], dtype=np.float64)

        grid = [
            {"max_depth": 3, "learning_rate": 0.05, "max_iter": 80, "min_samples_leaf": 10},
            {"max_depth": 3, "learning_rate": 0.10, "max_iter": 80, "min_samples_leaf": 10},
            {"max_depth": 4, "learning_rate": 0.08, "max_iter": 100, "min_samples_leaf": 15},
        ]
        for params in grid:
            est = HistGradientBoostingClassifier(
                max_depth=params["max_depth"],
                learning_rate=params["learning_rate"],
                max_iter=params["max_iter"],
                min_samples_leaf=params["min_samples_leaf"],
                random_state=random_state,
            )
            est.fit(Xtr_s, y_train, sample_weight=sample_weight)
            preds = est.predict(Xva_s)
            score = two_positive_macro_f1(y_eval, preds)
            if score > best_score + 1e-9:
                best_score = score
                best_est = est
                best_params = dict(params)
    else:
        raise ValueError(f"Unsupported classifier_type: {classifier_type!r}")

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
    )
