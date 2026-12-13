package com.gilteuim.logger.core;

import java.util.List;
import java.util.Set;

/**
 * 역별 수집 진행률 집계. 입력은 "최신 revision 이고 deleted 가 아닌" 이벤트 목록이다
 * (completed/aborted 세션 + 진행 중인 현재 세션). 개수 항목은 이벤트 수, 일반(ordinary)은 이벤트 시간 합(분).
 * 끝나지 않은 이벤트(t_end 없음)는 집계하지 않는다. Android 비의존.
 */
public final class ProgressCalc {
    private ProgressCalc() {}

    /** 집계 입력 한 줄. */
    public static final class Ev {
        public final String kind, carry;
        public final long tStartNs, tEndNs;

        public Ev(String kind, String carry, long tStartNs, long tEndNs) {
            this.kind = kind; this.carry = carry; this.tStartNs = tStartNs; this.tEndNs = tEndNs;
        }
    }

    /** 추천 한 건: 항목과 휴대 방식. */
    public static final class Next {
        public final String kind, carry;
        Next(String kind, String carry) { this.kind = kind; this.carry = carry; }
    }

    public static final class Result {
        public final RoutePlan.Station station;
        /** 항목별 완료량(개수 / ordinary 는 분). */
        public final double[] done = new double[RoutePlan.KINDS.length];
        /** 항목 × 휴대 방식 이벤트 수 (ordinary 도 이벤트 개수). */
        public final int[][] byCarry = new int[RoutePlan.KINDS.length][RoutePlan.CARRIES.length];
        private final boolean[] na = new boolean[RoutePlan.KINDS.length];

        Result(RoutePlan.Station st) { this.station = st; }

        public boolean isNa(int k) { return na[k]; }
        public int target(int k) { return station.target(k); }

        /** 이 항목이 목표 계산에 들어가는가(목표 > 0 이고 '시설 없음' 아님). */
        public boolean active(int k) { return station.target(k) > 0 && !na[k]; }

        public boolean complete(int k) { return !active(k) || done[k] >= station.target(k); }

        /** 남은 양(개수 / ordinary 는 분). 비활성이면 0. */
        public double remaining(int k) { return active(k) ? Math.max(0.0, station.target(k) - done[k]) : 0.0; }

        public double ratio(int k) {
            if (!active(k)) return 1.0;
            return Math.min(1.0, done[k] / station.target(k));
        }

        /** 활성 항목 비율의 평균(0~1). 활성 항목이 없으면 1. */
        public double overallRatio() {
            double s = 0; int n = 0;
            for (int k = 0; k < done.length; k++) if (active(k)) { s += ratio(k); n++; }
            return n == 0 ? 1.0 : s / n;
        }

        public boolean allComplete() {
            for (int k = 0; k < done.length; k++) if (!complete(k)) return false;
            return true;
        }

        /** 휴대 방식별 전체 이벤트 수(모든 항목 합). */
        public int[] carryTotals() {
            int[] t = new int[RoutePlan.CARRIES.length];
            for (int[] row : byCarry) for (int c = 0; c < t.length; c++) t[c] += row[c];
            return t;
        }

        /**
         * 이 역에서 가장 덜 모은 휴대 방식(동률이면 hand_view → pocket → hand_swing → bag 순).
         * 아직 끝나지 않은 항목이 있으면, 실제로 그 항목을 한 건 더 진행할 수 있는 방식(recommendNext != null)만 후보로 삼는다.
         * 후보가 하나도 없으면(모두 완료 등) 전체 최소 방식.
         */
        public String recommendCarry() {
            int[] t = carryTotals();
            String best = null; int bestN = Integer.MAX_VALUE;
            for (int pass = 0; pass < 2 && best == null; pass++) {
                for (String c : RoutePlan.CARRY_TIE_ORDER) {
                    if (pass == 0 && recommendNext(c) == null) continue;
                    int n = t[RoutePlan.carryIndex(c)];
                    if (n < bestN) { bestN = n; best = c; }
                }
            }
            return best;
        }

        /** 한 휴대 방식이 한 항목 목표의 절반을 넘지 않게 하는 상한(개수 항목만). */
        static int carryCap(int target) { return Math.max(1, target / 2); }

        /** 이 항목에서 이 휴대 방식이 이미 목표의 절반을 넘었는가(쏠림 경고). */
        public boolean carrySkewed(int k, String carry) {
            int c = RoutePlan.carryIndex(carry);
            if (c < 0 || !active(k) || RoutePlan.KINDS[k].equals(RoutePlan.ORDINARY)) return false;
            return byCarry[k][c] > Math.max(1, station.target(k) / 2);
        }

        /**
         * 주어진 휴대 방식으로 다음에 모을 항목 추천. 남은 비율이 가장 큰 항목이며,
         * 그 휴대 방식이 이미 목표의 절반에 도달한 개수 항목은 건너뛴다. 동률은 항목 순서. 없으면 null.
         */
        public Next recommendNext(String carry) {
            int c = RoutePlan.carryIndex(carry);
            int bestK = -1; double bestScore = -1;
            for (int k = 0; k < done.length; k++) {
                if (!active(k) || complete(k)) continue;
                boolean ordinary = RoutePlan.KINDS[k].equals(RoutePlan.ORDINARY);
                if (!ordinary && c >= 0 && byCarry[k][c] + 1 > carryCap(station.target(k))) continue;
                // 개수와 분은 단위가 달라 남은 '양'을 비교하지 않는다. 남은 비율이 같으면 항목 순서(KINDS)가 앞선 것.
                double score = remaining(k) / station.target(k);
                if (score > bestScore + 1e-9) { bestScore = score; bestK = k; }
            }
            return bestK < 0 ? null : new Next(RoutePlan.KINDS[bestK], carry);
        }
    }

    public static Result compute(RoutePlan.Station station, List<Ev> events, Set<String> naKinds) {
        Result r = new Result(station);
        for (int k = 0; k < RoutePlan.KINDS.length; k++) r.na[k] = naKinds != null && naKinds.contains(RoutePlan.KINDS[k]);
        double ordinaryNs = 0;
        for (Ev e : events) {
            if (e == null || e.kind == null) continue;
            if ("deleted".equals(e.kind)) continue;
            int k = RoutePlan.kindIndex(e.kind);
            if (k < 0) continue; // moving_walk 등 이 경로 계획에 없는 종류는 진행률에 넣지 않는다
            if (e.tEndNs < 0 || e.tEndNs < e.tStartNs) continue; // 끝나지 않은/잘못된 이벤트
            int c = RoutePlan.carryIndex(e.carry);
            if (c >= 0) r.byCarry[k][c]++;
            if (RoutePlan.KINDS[k].equals(RoutePlan.ORDINARY)) ordinaryNs += (e.tEndNs - e.tStartNs);
            else r.done[k] += 1;
        }
        int oi = RoutePlan.kindIndex(RoutePlan.ORDINARY);
        r.done[oi] = ordinaryNs / 60e9;
        return r;
    }
}
