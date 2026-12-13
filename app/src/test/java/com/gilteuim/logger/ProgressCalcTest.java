package com.gilteuim.logger;

import static org.junit.Assert.*;

import com.gilteuim.logger.core.ProgressCalc;
import com.gilteuim.logger.core.ProgressCalc.Ev;
import com.gilteuim.logger.core.RoutePlan;
import com.gilteuim.logger.core.SplitRole;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

public class ProgressCalcTest {
    private static final long S = 1_000_000_000L;

    private static Ev ev(String kind, String carry, double startSec, double endSec) {
        return new Ev(kind, carry, (long) (startSec * S), endSec < 0 ? -1 : (long) (endSec * S));
    }

    private static RoutePlan.Station bupyeong() { return RoutePlan.byCode("bupyeong_stn"); }

    @Test public void routeTargetsMatchRouteDocument() {
        int[][] expected = {{10, 8, 4, 4, 4, 10}, {6, 8, 2, 2, 2, 10}, {4, 4, 0, 2, 0, 5}, {8, 8, 2, 2, 0, 10}};
        String[] codes = {"bupyeong_stn", "dongam_stn", "baegun_stn", "ganseok_stn"};
        for (int i = 0; i < codes.length; i++) {
            RoutePlan.Station s = RoutePlan.byCode(codes[i]);
            assertNotNull(codes[i], s);
            for (int k = 0; k < RoutePlan.KINDS.length; k++) assertEquals(codes[i] + "/" + RoutePlan.KINDS[k], expected[i][k], s.target(k));
        }
        assertEquals(4, RoutePlan.STATIONS.size());
    }

    @Test public void splitRolesFollowRoute() {
        assertEquals("train", RoutePlan.byCode("bupyeong_stn").splitRole);
        assertEquals("train", RoutePlan.byCode("dongam_stn").splitRole);
        assertEquals("val", RoutePlan.byCode("baegun_stn").splitRole);
        assertEquals("test_external", RoutePlan.byCode("ganseok_stn").splitRole);
        for (RoutePlan.Station s : RoutePlan.STATIONS) assertEquals(s.splitRole, SplitRole.defaultFor(s.code));
        assertEquals("dev", SplitRole.defaultFor("dev_home"));
        assertTrue(RoutePlan.isHidden("inha_60th"));
        assertTrue(RoutePlan.isHidden("inha_univ_stn"));
        assertFalse(RoutePlan.isHidden("bupyeong_stn"));
    }

    @Test public void countsByKindAndCarry() {
        List<Ev> l = Arrays.asList(
                ev("elevator", "pocket", 0, 10), ev("elevator", "pocket", 20, 30), ev("elevator", "hand_view", 40, 50),
                ev("escalator", "bag", 60, 70), ev("stairs", "hand_swing", 80, 90));
        ProgressCalc.Result r = ProgressCalc.compute(bupyeong(), l, null);
        assertEquals(3, r.done[RoutePlan.kindIndex("elevator")], 1e-9);
        assertEquals(1, r.done[RoutePlan.kindIndex("escalator")], 1e-9);
        assertEquals(1, r.done[RoutePlan.kindIndex("stairs")], 1e-9);
        assertEquals(2, r.byCarry[RoutePlan.kindIndex("elevator")][RoutePlan.carryIndex("pocket")]);
        assertEquals(1, r.byCarry[RoutePlan.kindIndex("elevator")][RoutePlan.carryIndex("hand_view")]);
        assertEquals(7.0, r.remaining(RoutePlan.kindIndex("elevator")), 1e-9);
    }

    @Test public void ordinarySumsMinutesAndIgnoresOpenOrDeleted() {
        List<Ev> l = new ArrayList<>();
        l.add(ev("ordinary", "pocket", 0, 150));          // 2.5 분
        l.add(ev("ordinary", "hand_view", 200, 290));     // 1.5 분
        l.add(ev("ordinary", "bag", 300, -1));            // 끝나지 않음 → 제외
        l.add(ev("deleted", "bag", 400, 500));            // 삭제 표식 → 제외
        l.add(ev("elevator", "pocket", 600, -1));         // 끝나지 않음 → 제외
        l.add(ev("moving_walk", "pocket", 700, 710));     // 경로 계획에 없는 종류 → 제외
        ProgressCalc.Result r = ProgressCalc.compute(bupyeong(), l, null);
        assertEquals(4.0, r.done[RoutePlan.kindIndex("ordinary")], 1e-9);
        assertEquals(0.0, r.done[RoutePlan.kindIndex("elevator")], 1e-9);
        assertEquals(0.4, r.ratio(RoutePlan.kindIndex("ordinary")), 1e-9);
    }

    @Test public void zeroTargetAndNaAreExcludedFromGoalButStillCountable() {
        RoutePlan.Station baegun = RoutePlan.byCode("baegun_stn"); // 계단 0, 통과 0
        int stairs = RoutePlan.kindIndex("stairs");
        assertFalse(ProgressCalc.compute(baegun, new ArrayList<>(), null).active(stairs));
        ProgressCalc.Result r = ProgressCalc.compute(baegun, Arrays.asList(ev("stairs", "bag", 0, 5)), null);
        assertEquals(1, r.done[stairs], 1e-9);          // 수집은 가능하고 집계도 된다
        assertTrue(r.complete(stairs));                  // 목표가 없으므로 항상 완료로 취급

        // 시설 없음: 목표에서 제외되어 전체 완료 판정에 영향 없음
        HashSet<String> na = new HashSet<>(Arrays.asList("escalator", "stairs"));
        List<Ev> l = new ArrayList<>();
        for (int i = 0; i < 4; i++) l.add(ev("elevator", RoutePlan.CARRIES[i], i * 10, i * 10 + 5));
        l.add(ev("wait", "pocket", 100, 105)); l.add(ev("wait", "bag", 110, 115));
        l.add(ev("ordinary", "pocket", 200, 200 + 5 * 60));
        ProgressCalc.Result r2 = ProgressCalc.compute(baegun, l, na);
        assertTrue(r2.isNa(RoutePlan.kindIndex("escalator")));
        assertTrue(r2.allComplete());
        assertEquals(1.0, r2.overallRatio(), 1e-9);
    }

    @Test public void overallRatioIsMeanOfActiveKinds() {
        RoutePlan.Station d = RoutePlan.byCode("dongam_stn"); // 6,8,2,2,2,10
        List<Ev> l = new ArrayList<>();
        for (int i = 0; i < 3; i++) l.add(ev("elevator", "pocket", i * 10, i * 10 + 5));   // 3/6 = 0.5
        for (int i = 0; i < 2; i++) l.add(ev("stairs", "bag", 100 + i * 10, 105 + i * 10)); // 2/2 = 1.0
        ProgressCalc.Result r = ProgressCalc.compute(d, l, null);
        // (0.5 + 0 + 1 + 0 + 0 + 0) / 6
        assertEquals(1.5 / 6.0, r.overallRatio(), 1e-9);
        assertFalse(r.allComplete());
    }

    @Test public void recommendCarryPicksLeastCollectedWithTieOrder() {
        ProgressCalc.Result empty = ProgressCalc.compute(bupyeong(), new ArrayList<>(), null);
        assertEquals("hand_view", empty.recommendCarry());   // 전부 0 → 동률 순서의 첫 번째
        List<Ev> l = Arrays.asList(
                ev("elevator", "hand_view", 0, 5), ev("elevator", "hand_view", 10, 15), ev("wait", "pocket", 20, 25),
                ev("stairs", "bag", 30, 35));
        // hand_view 2, pocket 1, bag 1, hand_swing 0 → hand_swing
        assertEquals("hand_swing", ProgressCalc.compute(bupyeong(), l, null).recommendCarry());
    }

    @Test public void recommendNextSkipsKindsWhereCarryReachedHalf() {
        RoutePlan.Station g = RoutePlan.byCode("ganseok_stn"); // 8,8,2,2,0,10
        // 엘리베이터에서 pocket 이 이미 4/8(절반) → pocket 으로는 더 권하지 않는다
        List<Ev> l = new ArrayList<>();
        for (int i = 0; i < 4; i++) l.add(ev("elevator", "pocket", i * 10, i * 10 + 5));
        ProgressCalc.Next n = ProgressCalc.compute(g, l, null).recommendNext("pocket");
        assertNotNull(n);
        assertNotEquals("elevator", n.kind);
        assertEquals("pocket", n.carry);
        // 다른 휴대 방식으로는 엘리베이터도 후보(남은 비율 0.5 < 에스컬레이터 1.0 이므로 에스컬레이터가 먼저)
        assertEquals("escalator", ProgressCalc.compute(g, l, null).recommendNext("hand_view").kind);
        // 쏠림 경고
        assertFalse(ProgressCalc.compute(g, l, null).carrySkewed(RoutePlan.kindIndex("elevator"), "pocket")); // 4 == 절반, 초과 아님
        l.add(ev("elevator", "pocket", 100, 105));
        assertTrue(ProgressCalc.compute(g, l, null).carrySkewed(RoutePlan.kindIndex("elevator"), "pocket"));
    }

    @Test public void recommendNextNullWhenEverythingDone() {
        RoutePlan.Station b = RoutePlan.byCode("baegun_stn"); // 4,4,0,2,0,5
        List<Ev> l = new ArrayList<>();
        String[] cs = RoutePlan.CARRIES;
        for (int i = 0; i < 4; i++) l.add(ev("elevator", cs[i], i * 10, i * 10 + 5));
        for (int i = 0; i < 4; i++) l.add(ev("escalator", cs[i], 100 + i * 10, 105 + i * 10));
        l.add(ev("wait", cs[0], 300, 305)); l.add(ev("wait", cs[2], 310, 315));
        l.add(ev("ordinary", cs[0], 400, 400 + 300));
        ProgressCalc.Result r = ProgressCalc.compute(b, l, null);
        assertTrue(r.allComplete());
        assertNull(r.recommendNext("pocket"));
    }

    @Test public void tombstoneKeepsOriginalAndFillsOpenEnd() {
        com.gilteuim.logger.data.EventEntity e = new com.gilteuim.logger.data.EventEntity();
        e.eventId = "x"; e.sessionId = "s"; e.revision = 1; e.kind = "elevator"; e.carry = "pocket";
        e.tStartNs = 5 * S; e.tEndNs = -1;
        com.gilteuim.logger.data.EventEntity t = e.tombstone(9 * S);
        assertEquals("elevator", e.kind);          // 원본은 그대로
        assertEquals(-1, e.tEndNs);
        assertEquals("deleted", t.kind);
        assertEquals(2, t.revision);
        assertEquals("x", t.eventId);
        assertEquals(0L, t.rowId);
        assertEquals(9 * S, t.tEndNs);             // 열려 있던 이벤트는 끝 시각이 채워진다
        assertEquals("pocket", t.carry);
        e.tEndNs = 8 * S;                          // 이미 끝난 이벤트는 끝 시각 유지
        assertEquals(8 * S, e.tombstone(20 * S).tEndNs);
        e.revision = 3;
        assertEquals(4, e.tombstone(0).revision);
    }

    @Test public void recommendCarrySkipsModeThatCannotAdvance() {
        // 백운: 대기 2회 중 hand_view 1회 → hand_view는 대기를 더 못 한다(절반 상한). 전체 합은 hand_view가 가장 적어도 추천은 다른 방식.
        List<Ev> l = new ArrayList<>();
        l.add(ev("wait", "hand_view", 0, 5));
        for (String k : new String[]{"elevator", "escalator"}) {
            l.add(ev(k, "hand_swing", 10, 15));
            l.add(ev(k, "pocket", 20, 25)); l.add(ev(k, "pocket", 30, 35));
            l.add(ev(k, "bag", 40, 45));
        }
        l.add(ev("ordinary", "pocket", 100, 400));
        ProgressCalc.Result r = ProgressCalc.compute(RoutePlan.byCode("baegun_stn"), l, null);
        assertNull(r.recommendNext("hand_view"));
        String c = r.recommendCarry();
        assertNotEquals("hand_view", c);
        assertNotNull(r.recommendNext(c));
    }
}
