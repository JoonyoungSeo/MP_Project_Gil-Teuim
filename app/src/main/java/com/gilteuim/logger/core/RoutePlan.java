package com.gilteuim.logger.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 2026-12-13 수집 경로(경인선 연속 4개 역)와 역별 목표. 문서: ROUTE_2026-12-13.md.
 * 앱 화면(홈 체크리스트)과 진행률 집계가 공유하는 단일 정의이며 Android 에 의존하지 않는다.
 */
public final class RoutePlan {
    private RoutePlan() {}

    /** 항목 순서 = 화면 표시 순서. ordinary 는 개수가 아니라 '분' 단위 목표. */
    public static final String[] KINDS = {"elevator", "escalator", "stairs", "wait", "pass", "ordinary"};
    /** 휴대 방식. 순서는 events/session 의 carry 값과 동일한 문자열. */
    public static final String[] CARRIES = {"hand_view", "hand_swing", "pocket", "bag"};
    /** 휴대 방식 추천이 동률일 때 먼저 권하는 순서. */
    static final String[] CARRY_TIE_ORDER = {"hand_view", "pocket", "hand_swing", "bag"};

    public static final String ORDINARY = "ordinary";

    public static final class Station {
        public final String code;
        public final String name;
        public final String splitRole;
        private final int[] targets;

        Station(String code, String name, String splitRole, int... targets) {
            this.code = code;
            this.name = name;
            this.splitRole = splitRole;
            this.targets = targets;
        }

        /** 해당 항목 목표(개수, ordinary 는 분). 0 = 이 역에서는 목표 없음. */
        public int target(String kind) {
            int i = kindIndex(kind);
            return i < 0 ? 0 : targets[i];
        }

        public int target(int kindIdx) { return targets[kindIdx]; }
    }

    public static final List<Station> STATIONS = Collections.unmodifiableList(Arrays.asList(
            //                                                  엘리베이터 에스컬 계단 대기 통과 일반(분)
            new Station("bupyeong_stn", "부평역", SplitRole.TRAIN, 10, 8, 4, 4, 4, 10),
            new Station("dongam_stn", "동암역", SplitRole.TRAIN, 6, 8, 2, 2, 2, 10),
            new Station("baegun_stn", "백운역", SplitRole.VAL, 4, 4, 0, 2, 0, 5),
            new Station("ganseok_stn", "간석역", SplitRole.TEST_EXTERNAL, 8, 8, 2, 2, 0, 10)));

    /** 체크리스트에서 숨기는 이전 프리셋(데이터는 DB·파일에 그대로 유지). */
    private static final List<String> HIDDEN = Arrays.asList("inha_60th", "inha_univ_stn");

    public static boolean isHidden(String buildingCode) { return buildingCode != null && HIDDEN.contains(buildingCode); }

    public static Station byCode(String code) {
        for (Station s : STATIONS) if (s.code.equals(code)) return s;
        return null;
    }

    public static int kindIndex(String kind) {
        for (int i = 0; i < KINDS.length; i++) if (KINDS[i].equals(kind)) return i;
        return -1;
    }

    public static int carryIndex(String carry) {
        for (int i = 0; i < CARRIES.length; i++) if (CARRIES[i].equals(carry)) return i;
        return -1;
    }

    public static List<String> stationCodes() {
        List<String> l = new ArrayList<>();
        for (Station s : STATIONS) l.add(s.code);
        return l;
    }
}
