#!/usr/bin/env python3
"""validate_session.py 의 핵심 검사를 고정하는 단위 테스트: python3 tools/test_validate_session.py"""
import unittest
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).parent))
import validate_session as v  # noqa: E402

HDR = "scan_id,t_request_ns,t_recv_ns,source,updated,status\n"
WIFI = "scan_id,t_recv_ns,t_seen_us,ap_id,rssi_dbm,freq_mhz,is_80211mc\n"


def scans(rows):
    return HDR + "".join(f"{i},{t},{t + 6_000_000_000},{src},true,{st}\n" for i, (t, src, st) in enumerate(rows, 1))


def run(rows):
    rep = v.Report("t")
    v.check_wifi(WIFI, scans(rows), {}, rep)
    return rep


class ScanBudget(unittest.TestCase):
    def test_lobby_only_over_budget_fails(self):
        rep = run([(i * 10_000_000_000, "lobby_mark", "ok") for i in range(5)])  # 5회 / 40 s
        self.assertTrue(any("120초" in e for e in rep.errors), rep.errors)

    def test_mixed_active_and_lobby_over_budget_fails(self):
        rows = [(0, "active", "ok"), (10e9, "lobby_mark", "ok"), (20e9, "active", "ok"),
                (30e9, "lobby_mark", "ok"), (40e9, "active", "ok")]
        self.assertTrue(any("120초" in e for e in run([(int(t), s, st) for t, s, st in rows]).errors))

    def test_within_budget_and_bucket_denied_ignored(self):
        rows = [(i * 10_000_000_000, "lobby_mark", "ok") for i in range(4)]
        rows.append((45_000_000_000, "lobby_mark", "bucket_denied"))  # 거절은 요청으로 세지 않음
        self.assertEqual(run(rows).errors, [])

    def test_malformed_rows_reported_per_line_and_budget_continues(self):
        text = HDR + "1,abc,200,lobby_mark,true,ok\n" + "2,100,x,active,true,ok\n" + "3,1,2,3\n"
        text += "".join(f"{i + 4},{i * 10_000_000_000},{i * 10_000_000_000 + 1},lobby_mark,true,ok\n" for i in range(5))
        rep = v.Report("t")
        v.check_wifi(WIFI, text, {}, rep)  # 예외 없이 끝나야 한다
        joined = "\n".join(rep.errors)
        self.assertIn("scans.csv:2 숫자 형식 오류", joined)
        self.assertIn("scans.csv:3 숫자 형식 오류", joined)
        self.assertIn("scans.csv:4 열 수 4 != 6", joined)
        self.assertIn("120초", joined)  # 유효한 행만으로 예산 검사는 계속된다

    def test_unknown_source_is_error(self):
        self.assertTrue(run([(0, "bogus", "ok")]).errors)

    def test_notification_event_source_is_accepted(self):
        ev_hdr = ",".join(v.EVENTS_HEADER) + "\n"
        ev_row = "e1,1000,5000,elevator,1,3,동문,,hand_view,up,notification,2000,1\n"
        rep = v.Report("t")
        v.check_events(ev_hdr + ev_row, {"start_elapsed_ns": 0, "end_elapsed_ns": 10000}, rep)
        self.assertEqual(rep.errors, [])
        self.assertEqual(rep.info["events"]["active_events"], 1)


class Loading(unittest.TestCase):
    def _zip(self, members):
        import tempfile, zipfile
        d = tempfile.mkdtemp()
        zp = Path(d) / "t.zip"
        with zipfile.ZipFile(zp, "w") as z:
            for n, data in members.items():
                z.writestr(n, data)
        return zp

    def test_invalid_utf8_member_is_isolated_per_session(self):
        good = {f"good/{n}": "x\n" for n in ("session.json", "sensors.csv", "wifi.csv", "scans.csv", "events.csv")}
        members = dict(good)
        members["bad/sensors.csv"] = b"\xff\xfe\x00bad"  # 잘못된 UTF-8
        members["bad/session.json"] = "{}"
        zp = self._zip(members)
        sessions, errs, perr = v.load_sources(str(zp))
        self.assertIsNone(perr)
        self.assertIn("good", sessions)
        self.assertIn("bad", sessions)                 # 손상된 세션도 목록에 남는다
        self.assertTrue(any("sensors.csv" in m for m in errs.get("bad", [])))
        self.assertNotIn("good", errs)                 # 정상 세션은 영향을 받지 않는다

    def test_unreadable_archive_reported_against_input_path(self):
        import tempfile
        d = Path(tempfile.mkdtemp())
        bad = d / "broken.zip"
        bad.write_bytes(b"not a zip")
        sessions, errs, perr = v.load_sources(str(bad))
        self.assertEqual(sessions, {})
        self.assertIn("BadZipFile", perr)

    def test_unlistable_session_dir_is_isolated_from_siblings(self):
        import os, tempfile
        root = Path(tempfile.mkdtemp())
        for sid in ("good", "locked"):
            d = root / sid
            d.mkdir()
            for n in ("session.json", "sensors.csv", "wifi.csv", "scans.csv", "events.csv"):
                (d / n).write_text("x\n")
        os.chmod(root / "locked", 0)
        try:
            if os.access(root / "locked", os.R_OK):
                self.skipTest("권한 제한이 적용되지 않는 환경(root 등)")
            sessions, errs, perr = v.load_sources(str(root))
        finally:
            os.chmod(root / "locked", 0o755)
        self.assertIsNone(perr)
        self.assertEqual(len(sessions["good"]), 5)          # 형제 세션은 그대로 읽힘
        self.assertIn("locked", errs)                        # 실패는 해당 세션에만 기록
        self.assertNotIn("good", errs)

    def test_empty_inputs_reported_and_batch_fails(self):
        import tempfile, subprocess, zipfile
        d = Path(tempfile.mkdtemp())
        empty = d / "empty.zip"
        with zipfile.ZipFile(empty, "w"):
            pass
        toplevel = self._zip({"readme.txt": "hi"})
        good = self._zip({f"s/{n}": "x\n" for n in ("session.json", "sensors.csv", "wifi.csv", "scans.csv", "events.csv")})
        out = subprocess.run([sys.executable, str(Path(__file__).parent / "validate_session.py"), str(empty), str(toplevel), str(good)],
                             capture_output=True, text=True)
        self.assertIn("== empty.zip", out.stdout)             # 모든 입력이 보고에 나타난다
        self.assertIn("== t.zip\n", out.stdout)               # 최상위 파일만 있는 ZIP
        self.assertEqual(out.stdout.count("입력에 세션이 없음"), 2)
        self.assertEqual(out.returncode, 1)

    def test_main_continues_after_bad_input(self):
        import tempfile, subprocess
        d = Path(tempfile.mkdtemp())
        bad = d / "broken.zip"
        bad.write_bytes(b"not a zip")
        good = self._zip({"s/session.json": "{}"})
        out = subprocess.run([sys.executable, str(Path(__file__).parent / "validate_session.py"), str(bad), str(good)],
                             capture_output=True, text=True)
        self.assertIn("broken.zip", out.stdout)       # 입력 경로로 보고
        self.assertIn("t.zip:s", out.stdout)          # 두 번째 입력도 처리됨
        self.assertEqual(out.returncode, 1)


if __name__ == "__main__":
    unittest.main()
