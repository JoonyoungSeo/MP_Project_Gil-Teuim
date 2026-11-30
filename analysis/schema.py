"""Core data models, class mappings, split rules, and external-test lock."""

from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass, field
from datetime import datetime, timezone, timedelta
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple

import numpy as np

KST = timezone(timedelta(hours=9))

TARGET_CLASSES: Tuple[str, ...] = ("neither", "elevator", "escalator")
POSITIVE_CLASSES: Tuple[str, ...] = ("elevator", "escalator")
CLASS_TO_IDX: Dict[str, int] = {c: i for i, c in enumerate(TARGET_CLASSES)}
IDX_TO_CLASS: Dict[int, str] = {i: c for i, c in enumerate(TARGET_CLASSES)}

RAW_KIND_TO_TARGET: Dict[str, str] = {
    "elevator": "elevator",
    "lift": "elevator",
    "ev": "elevator",
    "escalator": "escalator",
    "es": "escalator",
    "stairs": "neither",
    "stair": "neither",
    "wait": "neither",
    "pass": "neither",
    "ordinary": "neither",
    "moving_walk": "neither",
    "other": "neither",
    "": "neither",
}

HARD_NEGATIVE_KINDS: Tuple[str, ...] = ("wait", "pass")
STAIRS_AND_DOOR_KINDS: Tuple[str, ...] = ("stairs", "wait", "pass")
VALID_SPLIT_ROLES: Tuple[str, ...] = ("train", "val", "test_internal", "test_external", "dev")
DEV_BUILDINGS = {"dev_home"}
EXTERNAL_TEST_BUILDINGS = {"ganseok_stn"}

BUILDING_ALIASES: Dict[str, str] = {
    "inha_60th": "inha_60th",
    "a1": "inha_60th",
    "a1_inha_60th": "inha_60th",
    "inha60th": "inha_60th",
    "60th": "inha_60th",
    "인하대60주년기념관": "inha_60th",
    "inha_univ_stn": "inha_univ_stn",
    "a2": "inha_univ_stn",
    "a2_inha_univ_stn": "inha_univ_stn",
    "inha_stn": "inha_univ_stn",
    "인하대역": "inha_univ_stn",
    "ganseok_stn": "ganseok_stn",
    "b": "ganseok_stn",
    "b_ganseok_stn": "ganseok_stn",
    "ganseok": "ganseok_stn",
    "간석역": "ganseok_stn",
    "dev_home": "dev_home",
    "개발_테스트(집)": "dev_home",
}

PREREG_BOOTSTRAP_REPLICATES = 2000
PREREG_BOOTSTRAP_SEED = 42

PREREG_CRITERIA: Dict[str, float] = {
    "min_delta_pos_f1": 0.03,
    "max_event_recall_drop": 0.05,
    "max_stairs_door_fp_hr_increase": 0.0,
    "min_external_sessions": 2,
    "min_external_events_per_class": 5,
    "prereg_bootstrap_replicates": PREREG_BOOTSTRAP_REPLICATES,
    "prereg_bootstrap_seed": PREREG_BOOTSTRAP_SEED,
}


class ExternalTestLockError(RuntimeError):
    """Raised when attempting to access external test building B without a valid freeze lock."""


def normalize_building_key(building_id: Any, building_name: Optional[str] = None) -> str:
    """Normalize building identifier/name into canonical building key.

    Prioritizes canonical `building_id` (e.g. `inha_60th`, `ganseok_stn`, `dev_home`) before
    human display `building_name` so Android presets with Korean display names always resolve cleanly.
    """
    candidates: List[str] = []
    if building_id is not None and str(building_id).strip() != "":
        candidates.append(str(building_id).strip())
    if building_name and str(building_name).strip() != "":
        candidates.append(str(building_name).strip())

    for raw in candidates:
        low = raw.lower().replace(" ", "_").replace("-", "_")
        if low in BUILDING_ALIASES:
            return BUILDING_ALIASES[low]
        for alias, canonical in BUILDING_ALIASES.items():
            if alias in low and len(alias) >= 4:
                return canonical

    # Prefer non-numeric string building_id over display name if both are present
    if building_id is not None:
        bid_str = str(building_id).strip()
        if bid_str and not bid_str.isdigit():
            return bid_str.lower().replace(" ", "_")
    if candidates:
        return candidates[0].lower().replace(" ", "_")
    return "unknown"


def normalize_raw_kind(kind: str) -> str:
    """Normalize raw event kind string."""
    k = (kind or "").strip().lower()
    if k in ("lift", "ev"):
        return "elevator"
    if k == "es":
        return "escalator"
    if k == "stair":
        return "stairs"
    return k or "ordinary"


def map_kind_to_target(kind: str) -> str:
    """Map raw event kind to 3-class target ('neither', 'elevator', 'escalator')."""
    k = normalize_raw_kind(kind)
    return RAW_KIND_TO_TARGET.get(k, "neither")


def parse_kst_date(start_kst: Optional[str], start_wall_ms: Optional[int]) -> str:
    """Extract YYYY-MM-DD in KST from start_kst ISO string or start_wall_ms."""
    if start_kst:
        s = str(start_kst).strip()
        if len(s) >= 10 and s[4] == "-" and s[7] == "-":
            return s[:10]
        try:
            dt = datetime.fromisoformat(s)
            return dt.astimezone(KST).strftime("%Y-%m-%d")
        except ValueError:
            pass
    if start_wall_ms is not None:
        dt = datetime.fromtimestamp(int(start_wall_ms) / 1000.0, tz=KST)
        return dt.strftime("%Y-%m-%d")
    return "1970-01-01"


@dataclass
class SensorStream:
    sensor_type: str
    t_event_ns: np.ndarray  # int64, shape (N,)
    t_recv_ns: np.ndarray   # int64, shape (N,)
    values: np.ndarray      # float64, shape (N, C)
    accuracy: np.ndarray    # int32, shape (N,)


@dataclass
class EventRecord:
    event_id: str
    session_id: str
    t_start_ns: int
    t_end_ns: int
    kind: str
    target_class: str
    from_floor: str = ""
    to_floor: str = ""
    from_lobby: str = ""
    to_lobby: str = ""
    carry: str = ""
    direction: str = ""
    source: str = "button"
    uncertainty_ms: int = 0
    revision: int = 1


@dataclass
class WifiObs:
    scan_id: int
    t_recv_ns: int
    t_seen_us: int
    ap_id: str
    rssi_dbm: int
    freq_mhz: int
    is_80211mc: bool

    @property
    def t_seen_ns(self) -> int:
        return int(self.t_seen_us) * 1000


@dataclass
class ScanRecord:
    scan_id: int
    t_request_ns: Optional[int]
    t_recv_ns: Optional[int]
    source: str
    updated: bool
    status: str


@dataclass
class SessionQuality:
    sensor_stats: Dict[str, Dict[str, Any]] = field(default_factory=dict)
    nonmono_counts: Dict[str, int] = field(default_factory=dict)
    unit_warnings: List[str] = field(default_factory=list)
    warnings: List[str] = field(default_factory=list)
    wifi_stats: Dict[str, Any] = field(default_factory=dict)


@dataclass
class SessionData:
    session_id: str
    building_id: Any
    building_name: str
    building_key: str
    start_kst: str
    start_date_kst: str
    start_floor: str
    start_lobby: str
    carry: str
    start_elapsed_ns: int
    end_elapsed_ns: int
    end_status: str
    split_role: Optional[str]
    raw_meta: Dict[str, Any]
    sensors: Dict[str, SensorStream]
    events: List[EventRecord]
    wifi: List[WifiObs]
    scans: List[ScanRecord]
    quality: SessionQuality
    is_synthetic: bool = False


@dataclass
class PreprocessedSession:
    session_id: str
    building_key: str
    split_role: str
    t_grid_ns: np.ndarray        # int64, shape (T,)
    fs_hz: float                 # 100.0
    acc: np.ndarray              # float64, (T, 3)
    gyr: np.ndarray              # float64, (T, 3)
    mag: np.ndarray              # float64, (T, 3)
    grv: np.ndarray              # float64, (T, 4) [qx, qy, qz, qw]
    prs: np.ndarray              # float64, (T,) causally smoothed hPa
    prs_raw: np.ndarray          # float64, (T,) causal ZOH raw hPa
    acc_world: np.ndarray        # float64, (T, 3)
    a_z_world: np.ndarray        # float64, (T,)
    a_h_world: np.ndarray        # float64, (T,)
    src_max_ns: Dict[str, np.ndarray]  # sensor -> int64 (T,), max raw sample timestamp used
    gap_fractions: Dict[str, float]


@dataclass
class WindowRecord:
    session_id: str
    building_key: str
    split_role: str
    window_idx: int
    t_start_ns: int
    t_end_ns: int
    t_center_ns: int
    start_grid_idx: int
    end_grid_idx: int
    raw_kind: str
    target_class: str
    event_id: Optional[str]
    is_boundary: bool
    near_boundary_2s: bool
    carry: str = ""
    from_floor: str = ""
    to_floor: str = ""
    from_lobby: str = ""
    to_lobby: str = ""
    valid_fractions: Dict[str, float] = field(default_factory=dict)


@dataclass
class SessionRef:
    """Lightweight session descriptor loaded strictly from `session.json` without opening sensor/event CSVs."""

    session_id: str
    building_id: Any
    building_name: str
    building_key: str
    start_kst: str
    start_date_kst: str
    split_role: Optional[str]
    is_synthetic: bool
    source_kind: str        # "dir" or "zip"
    source_path: Path       # session dir or .zip archive path
    zip_prefix: Optional[str] = None
    raw_meta: Dict[str, Any] = field(default_factory=dict)


@dataclass
class PredictedEvent:
    session_id: str
    kind: str  # 'elevator' or 'escalator'
    t_start_ns: int
    t_end_ns: int
    score: float
    n_windows: int
    t_confirm_ns: int = 0   # Earliest decision timestamp when min_duration_s is satisfied
    window_indices: List[int] = field(default_factory=list)


def assign_splits(sessions: Sequence[Any]) -> Dict[str, str]:
    """Assign split_role per session (session-level split BEFORE windowing).

    Accepts `SessionRef` or `SessionData`.
    Enforces strict bidirectional isolation for external test building B (`ganseok_stn`):
    - `ganseok_stn` cannot be assigned to `train`/`val`/`test_internal`.
    - Non-B buildings cannot be assigned to `test_external`.

    Priority:
    1. Explicit session.json `split_role` if valid (`train`, `val`, `test_internal`, `test_external`).
    2. Building & KST date fallback:
       - External building (`ganseok_stn`) -> always `test_external`.
       - Other buildings -> sort unique KST dates ascending per building:
         * 1 date  -> train
         * 2 dates -> [train, val]
         * 3 dates -> [train, val, test_internal]
         * >=4     -> earliest n-2 dates train, second-to-last val, last test_internal
    """
    assigned: Dict[str, str] = {}
    unresolved_by_bldg: Dict[str, List[Any]] = {}
    all_dates_by_bldg: Dict[str, set[str]] = {}

    for s in sessions:
        role = (s.split_role or "").strip().lower()
        if role == "dev" or s.building_key in DEV_BUILDINGS:
            if s.building_key in EXTERNAL_TEST_BUILDINGS:
                raise ExternalTestLockError(
                    f"Session {s.session_id} belongs to external test building "
                    f"{s.building_key!r} and cannot be assigned split_role='dev'."
                )
            assigned[s.session_id] = "dev"
            continue
        all_dates_by_bldg.setdefault(s.building_key, set()).add(s.start_date_kst)
        if role in VALID_SPLIT_ROLES:
            if s.building_key in EXTERNAL_TEST_BUILDINGS and role != "test_external":
                raise ExternalTestLockError(
                    f"Session {s.session_id} belongs to external test building "
                    f"{s.building_key!r} and cannot be assigned split_role={role!r}."
                )
            if role == "test_external" and s.building_key not in EXTERNAL_TEST_BUILDINGS:
                raise ExternalTestLockError(
                    f"Session {s.session_id} belongs to non-external building "
                    f"{s.building_key!r} and cannot be assigned split_role='test_external' "
                    f"(external cohort is strictly restricted to {sorted(EXTERNAL_TEST_BUILDINGS)})."
                )
            assigned[s.session_id] = role
        elif s.building_key in EXTERNAL_TEST_BUILDINGS:
            assigned[s.session_id] = "test_external"
        else:
            unresolved_by_bldg.setdefault(s.building_key, []).append(s)

    for bldg, group in unresolved_by_bldg.items():
        # Build date->role map from the building's FULL date history (including explicitly labeled sessions)
        dates = sorted(all_dates_by_bldg.get(bldg, set()))
        if len(dates) == 1:
            date_to_role = {dates[0]: "train"}
        elif len(dates) == 2:
            date_to_role = {dates[0]: "train", dates[1]: "val"}
        elif len(dates) == 3:
            date_to_role = {dates[0]: "train", dates[1]: "val", dates[2]: "test_internal"}
        else:
            date_to_role = {}
            for d in dates[:-2]:
                date_to_role[d] = "train"
            date_to_role[dates[-2]] = "val"
            date_to_role[dates[-1]] = "test_internal"
        for s in group:
            assigned[s.session_id] = date_to_role[s.start_date_kst]

    for s in sessions:
        s.split_role = assigned[s.session_id]
    return assigned


def canonical_json_bytes(obj: Any) -> bytes:
    """Deterministic JSON encoding for SHA-256 hashing."""
    return json.dumps(obj, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode("utf-8")


def compute_freeze_hash(freeze_payload: Dict[str, Any]) -> str:
    """Compute SHA-256 hash of frozen models, feature config, and decoding thresholds."""
    return hashlib.sha256(canonical_json_bytes(freeze_payload)).hexdigest()


@dataclass
class FreezeManifest:
    schema_version: int
    created_kst: str
    freeze_hash: str
    classifier_type: str
    train_session_ids: List[str]
    val_session_ids: List[str]
    model_names: List[str]
    payload: Dict[str, Any]

    def to_dict(self) -> Dict[str, Any]:
        return {
            "schema_version": self.schema_version,
            "created_kst": self.created_kst,
            "freeze_hash": self.freeze_hash,
            "classifier_type": self.classifier_type,
            "train_session_ids": self.train_session_ids,
            "val_session_ids": self.val_session_ids,
            "model_names": self.model_names,
            "payload": self.payload,
        }

    def save(self, path: Path) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(self.to_dict(), indent=2, ensure_ascii=False), encoding="utf-8")

    @classmethod
    def load(cls, path: Path) -> "FreezeManifest":
        data = json.loads(path.read_text(encoding="utf-8"))
        manifest = cls(
            schema_version=int(data["schema_version"]),
            created_kst=str(data["created_kst"]),
            freeze_hash=str(data["freeze_hash"]),
            classifier_type=str(data["classifier_type"]),
            train_session_ids=list(data["train_session_ids"]),
            val_session_ids=list(data["val_session_ids"]),
            model_names=list(data["model_names"]),
            payload=dict(data["payload"]),
        )
        expected = compute_freeze_hash(manifest.payload)
        if expected != manifest.freeze_hash:
            raise ExternalTestLockError(
                f"Freeze manifest integrity check failed: stored={manifest.freeze_hash[:12]} "
                f"!= computed={expected[:12]}"
            )
        return manifest


def verify_external_test_unlock(
    unlock_external_test: bool,
    freeze_manifest_path: Optional[Path],
    current_freeze_hash: str,
) -> Optional[FreezeManifest]:
    """Enforce code-level external test lock for building B (ganseok_stn).

    - When `unlock_external_test` is False: external test stays locked (returns None).
    - When `unlock_external_test` is True: requires an existing, integrity-checked
      `freeze_manifest.json` whose freeze_hash matches `current_freeze_hash`.
    """
    if not unlock_external_test:
        return None
    if freeze_manifest_path is None:
        raise ExternalTestLockError(
            "External test unlock requires --freeze-manifest <path> created prior to touching building B."
        )
    if not freeze_manifest_path.is_file():
        raise ExternalTestLockError(
            f"Freeze manifest not found at {freeze_manifest_path}. "
            "Run the pipeline without --unlock-external-test first to freeze models and thresholds."
        )
    manifest = FreezeManifest.load(freeze_manifest_path)
    if manifest.freeze_hash != current_freeze_hash:
        raise ExternalTestLockError(
            "External test lock refused: current model/threshold hash "
            f"({current_freeze_hash[:12]}) does not match frozen manifest "
            f"({manifest.freeze_hash[:12]}). Do not re-tune or alter models when unlocking building B."
        )
    return manifest
