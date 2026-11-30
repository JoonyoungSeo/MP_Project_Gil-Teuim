#!/usr/bin/env python3
"""길트임 로거 세션 ZIP 검증기 (Python 3, 표준 라이브러리만 사용).

사용법:
    python3 tools/validate_session.py gilteuim_xxxx.zip [more.zip | session_dir ...]
    python3 tools/validate_session.py --json report.json gilteuim_xxxx.zip

ZIP(또는 세션 폴더)을 풀어 센서별 행 수·실효 Hz·간격 중앙값/p95/최대 공백, 시각 단조성,
이벤트 범위 유효성, Wi-Fi 관측 나이 분포를 출력한다. 오류가 있으면 종료 코드 1.
"""
import argparse
import csv
import io
import json
import re
import statistics
import sys
import zipfile
from collections import Counter, defaultdict
from pathlib import Path

SENSOR_HEADER = ["type", "t_event_ns", "t_recv_ns", "v0", "v1", "v2", "v3", "accuracy"]
WIFI_HEADER = ["scan_id", "t_recv_ns", "t_seen_us", "ap_id", "rssi_dbm", "freq_mhz", "is_80211mc"]
SCANS_HEADER = ["scan_id", "t_request_ns", "t_recv_ns", "source", "updated", "status"]
EVENTS_HEADER = ["event_id", "t_start_ns", "t_end_ns", "kind", "from_floor", "to_floor", "from_lobby",
                 "to_lobby", "carry", "direction", "source", "uncertainty_ms", "revision"]
SENSOR_TYPES = {"ACC": 3, "GYR": 3, "MAG": 3, "GRV": 4, "PRS": 1}
REQUESTED_HZ = {"ACC": 100, "GYR": 100, "MAG": 100, "GRV": 100, "PRS": 10}
KINDS = {"elevator", "escalator", "moving_walk", "stairs", "wait", "pass", "ordinary", "deleted"}
SOURCES = {"button", "sync_audio_edit", "edit", "notification"}
SESSION_KEYS = ["schema_version", "session_id", "building_id", "start_floor", "start_lobby", "carry",
                "start_kst", "start_wall_ms", "start_elapsed_ns", "end_elapsed_ns", "device",
                "sensors", "wake_lock_used", "permissions", "end_status", "split_role"]
SPLIT_ROLES = {"train", "val", "test_internal", "test_external", "dev"}
MAC_RE = re.compile(r"([0-9a-fA-F]{2}[:-]){5}[0-9a-fA-F]{2}")


def pct(sorted_vals, p):
    if not sorted_vals:
        return float("nan")
    idx = max(0, min(len(sorted_vals) - 1, int(-(-p * len(sorted_vals) // 1)) - 1))
    return sorted_vals[idx]


class Report:
    def __init__(self, name):
        self.name = name
        self.errors = []
        self.warnings = []
        self.info = {}

    def err(self, msg):
        self.errors.append(msg)

    def warn(self, msg):
        self.warnings.append(msg)


def read_csv(text, header, rep, fname):
    rows = list(csv.reader(io.StringIO(text)))
    if not rows:
        rep.err(f"{fname}: 비어 있음")
        return []
    if rows[0] != header:
        rep.err(f"{fname}: 헤더 불일치 {rows[0]} != {header}")
    return rows[1:]


def check_sensors(text, meta, rep):
    rows = read_csv(text, SENSOR_HEADER, rep, "sensors.csv")
    start = meta.get("start_elapsed_ns")
    end = meta.get("end_elapsed_ns")
    ev = defaultdict(list)
    lat_neg = 0
    bad = 0
    for i, r in enumerate(rows, start=2):
        if len(r) != 8:
            bad += 1
            continue
        t = r[0]
        if t not in SENSOR_TYPES:
            rep.err(f"sensors.csv:{i} 알 수 없는 type {t}")
            continue
        try:
            te, tr = int(r[1]), int(r[2])
            n = SENSOR_TYPES[t]
            vals = [float(x) for x in r[3:3 + n]]
            if any(x != "" for x in r[3 + n:7]):
                rep.err(f"sensors.csv:{i} {t} 에 불필요한 성분 값")
            int(r[7])
        except ValueError:
            bad += 1
            continue
        if tr < te:
            lat_neg += 1
        ev[t].append((te, tr))
    if bad:
        rep.err(f"sensors.csv: 형식 오류 행 {bad}개")
    if lat_neg:
        rep.warn(f"sensors.csv: t_recv < t_event 행 {lat_neg}개")
    stats = {}
    for t, lst in ev.items():
        times = [a for a, _ in lst]
        nonmono = sum(1 for a, b in zip(times, times[1:]) if b < a)
        if nonmono:
            rep.err(f"{t}: t_event 단조성 위반 {nonmono}회")
        ints = sorted((b - a) / 1e6 for a, b in zip(times, times[1:]))
        lats = sorted((b - a) / 1e6 for a, b in lst)
        dur = (times[-1] - times[0]) / 1e9 if len(times) > 1 else 0
        hz = (len(times) - 1) / dur if dur > 0 else 0
        gaps = sum(1 for x in ints if x > 500)
        s = {
            "rows": len(times), "effective_hz": round(hz, 2),
            "interval_median_ms": round(statistics.median(ints), 3) if ints else None,
            "interval_p95_ms": round(pct(ints, 0.95), 3) if ints else None,
            "max_gap_ms": round(ints[-1], 1) if ints else None,
            "gaps_over_500ms": gaps,
            "latency_median_ms": round(statistics.median(lats), 3),
            "latency_p95_ms": round(pct(lats, 0.95), 3),
            "latency_max_ms": round(lats[-1], 3),
        }
        if hz and hz < REQUESTED_HZ[t] * 0.5:
            rep.warn(f"{t}: 실효 {hz:.1f} Hz (요청 {REQUESTED_HZ[t]} Hz의 50% 미만)")
        if start is not None and times[0] < start - 5e9:
            rep.err(f"{t}: 세션 시작 이전 시각 포함")
        if end and times[-1] > end + 5e9:
            rep.err(f"{t}: 세션 종료 이후 시각 포함")
        stats[t] = s
    for t in SENSOR_TYPES:
        if t not in ev:
            rep.warn(f"{t}: 행 없음(센서 부재 또는 수집 실패)")
    rep.info["sensors"] = stats


def check_wifi(wifi_text, scans_text, meta, rep):
    rows = read_csv(wifi_text, WIFI_HEADER, rep, "wifi.csv")
    ages = []
    bad = 0
    for i, r in enumerate(rows, start=2):
        if len(r) != 7:
            bad += 1
            continue
        try:
            tr, ts = int(r[1]), int(r[2])
            int(r[4]); int(r[5]); int(r[6])
        except ValueError:
            bad += 1
            continue
        if MAC_RE.fullmatch(r[3]):
            rep.err(f"wifi.csv:{i} ap_id 가 원 BSSID 형식 — 해시되지 않음")
        ages.append((tr - ts * 1000) / 1e6)
    if bad:
        rep.err(f"wifi.csv: 형식 오류 행 {bad}개")
    ages.sort()
    w = {"rows": len(rows)}
    if ages:
        w.update({"obs_age_median_ms": round(statistics.median(ages), 1),
                  "obs_age_p95_ms": round(pct(ages, 0.95), 1),
                  "obs_age_max_ms": round(ages[-1], 1),
                  "frac_age_gt_5s": round(sum(1 for a in ages if a > 5000) / len(ages), 3),
                  "negative_age_rows": sum(1 for a in ages if a < 0)})
        if w["negative_age_rows"]:
            rep.warn(f"wifi.csv: 관측 나이가 음수인 행 {w['negative_age_rows']}개")
    srows = read_csv(scans_text, SCANS_HEADER, rep, "scans.csv")
    w["scans"] = len(srows)
    # 행 단위 검증: 열 수·숫자 형식이 잘못된 행은 줄 번호와 함께 오류로 기록하고 나머지로 계속한다.
    good = []
    for ln, r in enumerate(srows, start=2):
        if len(r) != 6:
            rep.err(f"scans.csv:{ln} 열 수 {len(r)} != 6")
            continue
        try:
            t_req = int(r[1]) if r[1] != "" else None
            if r[2] != "":
                int(r[2])
        except ValueError:
            rep.err(f"scans.csv:{ln} 숫자 형식 오류 (t_request_ns/t_recv_ns): {r[1]!r}, {r[2]!r}")
            continue
        if r[3] not in ("active", "passive", "lobby_mark"):
            rep.err(f"scans.csv:{ln} 알 수 없는 source {r[3]}")
        good.append((r, t_req))
    w["scan_status"] = dict(Counter(r[5] for r, _ in good))
    w["scan_source"] = dict(Counter(r[3] for r, _ in good))
    # 120초 내 능동 요청(active + lobby_mark, 버킷 거절 제외) ≤ 4회. lobby_mark 만 있는 로그도 검사한다.
    ts = sorted(t for r, t in good
                if r[3] in ("active", "lobby_mark") and t is not None and r[5] != "bucket_denied")
    if ts:
        worst = 0
        for i, t0 in enumerate(ts):
            worst = max(worst, sum(1 for t in ts[i:] if t - t0 < 120e9))
        w["max_active_requests_in_120s"] = worst
        if worst > 4:
            rep.err(f"scans.csv: 120초 내 능동 요청(active+lobby_mark) {worst}회 (>4)")
    rep.info["wifi"] = w


def check_events(text, meta, rep):
    rows = read_csv(text, EVENTS_HEADER, rep, "events.csv")
    start, end = meta.get("start_elapsed_ns"), meta.get("end_elapsed_ns")
    byid = defaultdict(list)
    for i, r in enumerate(rows, start=2):
        if len(r) != 13:
            rep.err(f"events.csv:{i} 열 수 {len(r)} != 13")
            continue
        try:
            ts = int(r[1])
            te = int(r[2]) if r[2] != "" else None
            rev = int(r[12])
            int(r[11])
        except ValueError:
            rep.err(f"events.csv:{i} 숫자 형식 오류")
            continue
        if r[3] not in KINDS:
            rep.err(f"events.csv:{i} 알 수 없는 kind {r[3]}")
        if r[10] not in SOURCES:
            rep.err(f"events.csv:{i} 알 수 없는 source {r[10]}")
        byid[r[0]].append((rev, ts, te, r))
    n_latest = 0
    kinds = Counter()
    for eid, lst in byid.items():
        revs = sorted(x[0] for x in lst)
        if revs != list(range(revs[0], revs[0] + len(revs))) or revs[0] != 1:
            rep.err(f"event {eid[:8]}: revision 이 1부터 연속이 아님 {revs}")
        latest = max(lst, key=lambda x: x[0])
        rev, ts, te, r = latest
        if r[3] == "deleted":
            continue
        n_latest += 1
        kinds[r[3]] += 1
        if te is None:
            rep.err(f"event {eid[:8]}: 최신 revision 에 t_end 없음")
            continue
        if te < ts:
            rep.err(f"event {eid[:8]}: t_end < t_start")
        if start is not None and ts < start:
            rep.err(f"event {eid[:8]}: 세션 시작 이전")
        if end and te > end:
            rep.err(f"event {eid[:8]}: 세션 종료 이후")
    rep.info["events"] = {"event_ids": len(byid), "rows_total": len(rows), "active_events": n_latest,
                          "kinds": dict(kinds)}


def validate_session(files, name):
    rep = Report(name)
    for need in ("session.json", "sensors.csv", "wifi.csv", "scans.csv", "events.csv"):
        if need not in files:
            rep.err(f"{need} 누락")
    if rep.errors:
        return rep
    try:
        meta = json.loads(files["session.json"])
    except json.JSONDecodeError as e:
        rep.err(f"session.json 파싱 실패: {e}")
        return rep
    for k in SESSION_KEYS:
        if k not in meta:
            rep.err(f"session.json: 키 누락 {k}")
    if meta.get("split_role") not in SPLIT_ROLES:
        rep.err(f"session.json: split_role 값 오류 {meta.get('split_role')}")
    if not isinstance(meta.get("building_id"), str):
        rep.err("session.json: building_id 는 문자열(예: inha_60th)이어야 함")
    rep.info["building_id"] = meta.get("building_id")
    rep.info["split_role"] = meta.get("split_role")
    if meta.get("split_role") == "dev":
        rep.warn("split_role=dev: 개발자 테스트 세션(연구 데이터 아님) — 분석에서 제외할 것")
    rep.info["end_status"] = meta.get("end_status")
    rep.info["device"] = (meta.get("device") or {}).get("model")
    rep.info["one_ui"] = (meta.get("device") or {}).get("one_ui")
    if meta.get("metadata_reconstructed"):
        rep.warn(f"session.json 이 복구 중 재구성됨: {meta.get('unavailable_fields')} 는 알 수 없음(null/빈 값)")
    if meta.get("end_status") == "aborted":
        rep.warn("세션이 aborted 로 종료됨 (완성된 행은 보존)")
    if meta.get("end_elapsed_ns") is None:
        rep.warn("end_elapsed_ns 없음")
    check_sensors(files["sensors.csv"], meta, rep)
    check_wifi(files["wifi.csv"], files["scans.csv"], meta, rep)
    check_events(files["events.csv"], meta, rep)
    beeps = meta.get("sync_beeps", [])
    rep.info["sync_beeps"] = [b.get("kind") for b in beeps]
    return rep


def load_sources(path):
    """입력(ZIP 또는 폴더)을 읽는다. 읽기/디코딩 실패는 해당 세션에만 기록하고 나머지는 계속 읽는다.

    반환: (sessions {sid: {파일명: 텍스트}}, load_errors {sid: [메시지]}, path_error 또는 None)
    path_error 는 입력 자체를 못 연 경우(손상된 ZIP, 없는 경로 등)다.
    """
    p = Path(path)
    sessions, errs = {}, {}

    def fail(sid, fname, e):
        sessions.setdefault(sid, {})
        errs.setdefault(sid, []).append(f"{fname}: 읽기/디코딩 실패 ({type(e).__name__}: {e})")

    try:
        if p.is_dir():
            dirs = [p] if (p / "session.json").exists() else [d for d in p.iterdir() if d.is_dir()]
            for d in dirs:
                sessions.setdefault(d.name, {})
                try:
                    children = list(d.iterdir())
                except OSError as e:  # 이 세션 폴더만 열거 실패(PermissionError 등): 형제 세션은 계속 처리
                    fail(d.name, "(디렉터리 목록)", e)
                    continue
                for f in children:
                    try:
                        if not f.is_file():
                            continue
                        sessions[d.name][f.name] = f.read_text(encoding="utf-8")
                    except (UnicodeDecodeError, OSError) as e:
                        fail(d.name, f.name, e)
        else:
            with zipfile.ZipFile(p) as z:
                for n in z.namelist():
                    if n.endswith("/"):
                        continue
                    sid, _, fname = n.partition("/")
                    if not fname:
                        continue
                    sessions.setdefault(sid, {})
                    try:
                        sessions[sid][fname] = z.read(n).decode("utf-8")
                    except Exception as e:  # UnicodeDecodeError, BadZipFile(CRC), zlib.error, RuntimeError ...
                        fail(sid, fname, e)
    except (zipfile.BadZipFile, OSError) as e:
        return {}, {}, f"{type(e).__name__}: {e}"
    return sessions, errs, None


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("paths", nargs="+", help="세션 ZIP 또는 세션 폴더")
    ap.add_argument("--json", help="전체 보고서를 JSON 으로 저장")
    args = ap.parse_args()
    reports = []
    for path in args.paths:
        name = Path(path).name
        sessions, lerrs, perr = load_sources(path)
        if perr:  # 입력 자체를 못 연 경우는 입력 경로 이름으로 보고하고 다음 입력으로 계속
            bad = Report(name)
            bad.err(f"입력을 열 수 없음: {perr}")
            reports.append(bad)
            continue
        if not sessions:  # 읽을 수는 있지만 세션이 하나도 없는 입력(빈 ZIP, 최상위 파일만 있는 ZIP 등)
            bad = Report(name)
            bad.err("입력에 세션이 없음(빈 ZIP/폴더이거나 '<session_id>/파일' 구조가 아님)")
            reports.append(bad)
            continue
        for sid, files in sessions.items():
            try:
                rep = validate_session(files, f"{name}:{sid}")
            except Exception as e:  # 한 세션의 예기치 못한 손상이 다른 세션의 결과를 가리지 않도록
                rep = Report(f"{name}:{sid}")
                rep.err(f"검증 중 예외: {type(e).__name__}: {e}")
            for m in lerrs.get(sid, []):
                rep.err(m)
            reports.append(rep)
    if not reports:
        print("검증할 세션이 없습니다.", file=sys.stderr)
        return 2
    failed = 0
    for r in reports:
        print(f"== {r.name}")
        print(f"   건물={r.info.get('building_id')} split={r.info.get('split_role')} 상태={r.info.get('end_status')} 기종={r.info.get('device')} One UI={r.info.get('one_ui')} 동기음={r.info.get('sync_beeps')}")
        for t, s in r.info.get("sensors", {}).items():
            print(f"   {t}: n={s['rows']} hz={s['effective_hz']} int_med={s['interval_median_ms']}ms p95={s['interval_p95_ms']}ms "
                  f"max_gap={s['max_gap_ms']}ms gaps>0.5s={s['gaps_over_500ms']} lat_med={s['latency_median_ms']}ms p95={s['latency_p95_ms']}ms")
        if "wifi" in r.info:
            print(f"   wifi: {r.info['wifi']}")
        if "events" in r.info:
            print(f"   events: {r.info['events']}")
        for w in r.warnings:
            print(f"   WARN  {w}")
        for e in r.errors:
            print(f"   ERROR {e}")
        print(f"   결과: {'FAIL' if r.errors else 'PASS'}")
        failed += bool(r.errors)
    if args.json:
        Path(args.json).write_text(json.dumps([r.__dict__ for r in reports], ensure_ascii=False, indent=2), encoding="utf-8")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
