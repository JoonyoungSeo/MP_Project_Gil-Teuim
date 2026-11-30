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


if __name__ == "__main__":
    unittest.main()
