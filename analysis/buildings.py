"""Central building configuration, alias/name mapping, split defaults, and collection targets.

Single source of truth for the Gil-Teuim study buildings (updated per Preregistration
Amendment 2 / ROUTE_2026-12-13.md: Gyeongin-line 4-station route):

- `bupyeong_stn` (부평역, 역사 + 지하/지상 상가): default `train`, lobby re-ID target
- `dongam_stn`   (동암역): default `train`
- `baegun_stn`   (백운역): default `val`
- `ganseok_stn`  (간석역): locked `test_external` (never opened before model freeze)

Legacy buildings (`inha_60th`, `inha_univ_stn`) and developer test preset (`dev_home`)
remain recognized for backward compatibility with existing tests and archived logs.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from typing import Any, Dict, FrozenSet, List, Optional, Tuple


CARRY_MODES: Tuple[str, ...] = ("hand_view", "hand_swing", "pocket", "bag")
ROUTE_COUNT_KINDS: Tuple[str, ...] = ("elevator", "escalator", "stairs", "wait", "pass")
ROUTE_ALL_KINDS: Tuple[str, ...] = ("elevator", "escalator", "stairs", "wait", "pass", "ordinary")


@dataclass(frozen=True)
class BuildingSpec:
    """Metadata, default split role, and field-collection targets for one study station/building."""

    building_id: str
    display_name: str
    short_name: str
    default_split_role: str
    is_external_test: bool = False
    is_lobby_reid_target: bool = False
    aliases: Tuple[str, ...] = ()
    substring_aliases: Tuple[str, ...] = ()
    targets: Dict[str, int] = field(default_factory=dict)
    target_notes: Dict[str, str] = field(default_factory=dict)
    role_note: str = ""


# Active preregistered route (Amendment 2, 2026-12-13 — pre-collection)
ACTIVE_ROUTE_BUILDINGS: Tuple[BuildingSpec, ...] = (
    BuildingSpec(
        building_id="bupyeong_stn",
        display_name="부평역 (역사 + 지하/지상 상가)",
        short_name="부평",
        default_split_role="train",
        is_external_test=False,
        is_lobby_reid_target=True,
        aliases=(
            "bupyeong_stn",
            "bupyeong",
            "bupyeong_station",
            "bp",
            "부평역",
            "부평",
            "부평역사",
            "부평역_상가",
            "부평역_(역사_+_지하/지상_상가)",
            "부평역(역사+지하/지상상가)",
        ),
        substring_aliases=(
            "bupyeong",
            "부평역",
            "부평지하상가",
            "부평상가",
        ),
        targets={
            "elevator": 10,
            "escalator": 8,
            "stairs": 4,
            "wait": 4,
            "pass": 4,
            "ordinary_min": 10,
        },
        target_notes={"elevator": "상가 여러 층 6 + 역 4"},
        role_note="학습 + 로비 재식별 평가(승강장 2곳 이상, 각 2회 이상)",
    ),
    BuildingSpec(
        building_id="dongam_stn",
        display_name="동암역",
        short_name="동암",
        default_split_role="train",
        is_external_test=False,
        is_lobby_reid_target=False,
        aliases=(
            "dongam_stn",
            "dongam",
            "dongam_station",
            "동암역",
            "동암",
        ),
        substring_aliases=(
            "dongam",
            "동암역",
        ),
        targets={
            "elevator": 6,
            "escalator": 8,
            "stairs": 2,
            "wait": 2,
            "pass": 2,
            "ordinary_min": 10,
        },
        role_note="학습",
    ),
    BuildingSpec(
        building_id="baegun_stn",
        display_name="백운역",
        short_name="백운",
        default_split_role="val",
        is_external_test=False,
        is_lobby_reid_target=False,
        aliases=(
            "baegun_stn",
            "baegun",
            "baegun_station",
            "백운역",
            "백운",
        ),
        substring_aliases=(
            "baegun",
            "백운역",
        ),
        targets={
            "elevator": 4,
            "escalator": 4,
            "stairs": 0,
            "wait": 2,
            "pass": 0,
            "ordinary_min": 5,
        },
        role_note="검증(모델·문턱 동결용)",
    ),
    BuildingSpec(
        building_id="ganseok_stn",
        display_name="간석역",
        short_name="간석",
        default_split_role="test_external",
        is_external_test=True,
        is_lobby_reid_target=False,
        aliases=(
            "ganseok_stn",
            "b",
            "b_ganseok_stn",
            "ganseok",
            "ganseok_station",
            "간석역",
            "간석",
        ),
        substring_aliases=(
            "ganseok",
            "간석역",
        ),
        targets={
            "elevator": 8,
            "escalator": 8,
            "stairs": 2,
            "wait": 2,
            "pass": 0,
            "ordinary_min": 10,
        },
        role_note="외부 시험 전용(잠금 유지; EV·ES 각 5회 미만 시 미확정)",
    ),
)

BUILDINGS_BY_ID: Dict[str, BuildingSpec] = {b.building_id: b for b in ACTIVE_ROUTE_BUILDINGS}
ACTIVE_BUILDING_IDS: Tuple[str, ...] = tuple(b.building_id for b in ACTIVE_ROUTE_BUILDINGS)
DEFAULT_SPLIT_ROLE_BY_BUILDING: Dict[str, str] = {
    b.building_id: b.default_split_role for b in ACTIVE_ROUTE_BUILDINGS
}
EXTERNAL_TEST_BUILDINGS: FrozenSet[str] = frozenset(
    b.building_id for b in ACTIVE_ROUTE_BUILDINGS if b.is_external_test
)
DEV_BUILDINGS: FrozenSet[str] = frozenset({"dev_home"})

_reid_targets = [b.building_id for b in ACTIVE_ROUTE_BUILDINGS if b.is_lobby_reid_target]
LOBBY_REID_BUILDING_ID: str = _reid_targets[0] if _reid_targets else "bupyeong_stn"
LOBBY_REID_MIN_DISTINCT_LOBBIES: int = 2
LOBBY_REID_MIN_RIDES_PER_LOBBY: int = 2

# Legacy (pre-Amendment 2) and developer test aliases retained for backward compatibility
LEGACY_BUILDING_ALIASES: Dict[str, str] = {
    "inha_60th": "inha_60th",
    "a1": "inha_60th",
    "a1_inha_60th": "inha_60th",
    "inha60th": "inha_60th",
    "60th": "inha_60th",
    "인하대60주년기념관": "inha_60th",
    "인하대학교_60주년기념관": "inha_60th",
    "inha_univ_stn": "inha_univ_stn",
    "a2": "inha_univ_stn",
    "a2_inha_univ_stn": "inha_univ_stn",
    "inha_stn": "inha_univ_stn",
    "인하대역": "inha_univ_stn",
    "dev_home": "dev_home",
    "개발_테스트(집)": "dev_home",
}

LEGACY_SUBSTRING_ALIASES: Tuple[Tuple[str, str], ...] = (
    ("inha_60th", "inha_60th"),
    ("inha60th", "inha_60th"),
    ("인하대60주년", "inha_60th"),
    ("60주년기념관", "inha_60th"),
    ("inha_univ_stn", "inha_univ_stn"),
    ("inha_stn", "inha_univ_stn"),
    ("인하대역", "inha_univ_stn"),
    ("dev_home", "dev_home"),
    ("개발_테스트(집)", "dev_home"),
    ("개발테스트(집)", "dev_home"),
)

# Short Korean 2-character station names matched only at start/token boundary (e.g. "부평 상가", "간석 1번출구")
SHORT_KOREAN_TOKEN_ALIASES: Tuple[Tuple[str, str], ...] = (
    ("부평", "bupyeong_stn"),
    ("동암", "dongam_stn"),
    ("백운", "baegun_stn"),
    ("간석", "ganseok_stn"),
)


def _build_alias_table() -> Dict[str, str]:
    table: Dict[str, str] = dict(LEGACY_BUILDING_ALIASES)
    for spec in ACTIVE_ROUTE_BUILDINGS:
        table[spec.building_id] = spec.building_id
        for alias in spec.aliases:
            key = alias.strip().lower().replace(" ", "_").replace("-", "_")
            table[key] = spec.building_id
            compact = re.sub(r"[\s_\-]+", "", alias.strip().lower())
            if compact:
                table[compact] = spec.building_id
    return table


def _build_substring_aliases() -> Tuple[Tuple[str, str], ...]:
    pairs: List[Tuple[str, str]] = list(LEGACY_SUBSTRING_ALIASES)
    for spec in ACTIVE_ROUTE_BUILDINGS:
        pairs.append((spec.building_id, spec.building_id))
        for sub in spec.substring_aliases:
            pairs.append((sub.strip().lower(), spec.building_id))
    # Match longest alias first so more specific tokens always win
    unique = sorted(set(pairs), key=lambda x: (-len(x[0]), x[0]))
    return tuple(unique)


BUILDING_ALIASES: Dict[str, str] = _build_alias_table()
SUBSTRING_ALIASES: Tuple[Tuple[str, str], ...] = _build_substring_aliases()


def _match_building_token(raw: str) -> Optional[str]:
    """Match a single raw building_id or building_name string to a canonical building_id."""
    text = raw.strip()
    if not text:
        return None
    low = text.lower().replace(" ", "_").replace("-", "_")
    compact = re.sub(r"[\s_\-]+", "", text.lower())

    if low in BUILDING_ALIASES:
        return BUILDING_ALIASES[low]
    if compact in BUILDING_ALIASES:
        return BUILDING_ALIASES[compact]

    for sub, canonical in SUBSTRING_ALIASES:
        if sub in low or sub in compact:
            return canonical

    # Match 2-char Korean station names at token boundary (e.g. "부평 상가", "간석 출구", "동암-남부")
    tokens = [tok for tok in re.split(r"[\s_\-/(),·]+", text.lower()) if tok]
    for tok in tokens:
        for short_name, canonical in SHORT_KOREAN_TOKEN_ALIASES:
            if tok == short_name or tok.startswith(short_name + "역"):
                return canonical

    return None


def normalize_building_key(building_id: Any, building_name: Optional[str] = None) -> str:
    """Normalize building identifier/name into a canonical building key.

    Resolution order:
    1. Known canonical/preset `building_id` (e.g. `bupyeong_stn`, `ganseok_stn`, `dev_home`)
       takes precedence so preset sessions with arbitrary display names always resolve cleanly.
    2. User-added `custom_*` `building_id` (or unrecognized ID) falls back to `building_name`
       matching (e.g. `building_id='custom_1'`, `building_name='부평역'` -> `'bupyeong_stn'`,
       `building_name='간석역'` -> `'ganseok_stn'` which enforces the external-test lock).
    3. If neither matches a known building, returns a cleaned non-numeric `building_id` (or name).
    """
    bid_str = str(building_id).strip() if building_id is not None else ""
    bname_str = str(building_name).strip() if building_name is not None else ""

    if bid_str:
        matched = _match_building_token(bid_str)
        if matched is not None:
            return matched

    if bname_str:
        matched = _match_building_token(bname_str)
        if matched is not None:
            return matched

    if bid_str and not bid_str.isdigit():
        return bid_str.lower().replace(" ", "_")
    if bname_str:
        return bname_str.lower().replace(" ", "_")
    if bid_str:
        return bid_str.lower().replace(" ", "_")
    return "unknown"


def get_building_spec(building_key: str) -> Optional[BuildingSpec]:
    """Return the active route BuildingSpec for a canonical building_key, if any."""
    return BUILDINGS_BY_ID.get(building_key)
