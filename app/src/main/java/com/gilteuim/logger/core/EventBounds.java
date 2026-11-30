package com.gilteuim.logger.core;

import java.util.Locale;

/** 이벤트 경계가 세션 구간 안에 있는지 검증하고, 문제가 되는 경계를 사람이 읽는 문장으로 알려 준다. */
public final class EventBounds {
    private EventBounds() {}

    /** 문제 없으면 null. */
    public static String validate(long tStartNs, long tEndNs, long sessionStartNs, long sessionEndNs) {
        double dur = (sessionEndNs - sessionStartNs) / 1e9;
        if (tStartNs < sessionStartNs)
            return String.format(Locale.US, "시작 경계가 세션 시작보다 %.1fs 앞입니다 (허용 0.0~%.1fs)", (sessionStartNs - tStartNs) / 1e9, dur);
        if (tStartNs > sessionEndNs)
            return String.format(Locale.US, "시작 경계가 세션 종료(%.1fs)보다 %.1fs 뒤입니다", dur, (tStartNs - sessionEndNs) / 1e9);
        if (tEndNs < sessionStartNs)
            return String.format(Locale.US, "끝 경계가 세션 시작보다 %.1fs 앞입니다", (sessionStartNs - tEndNs) / 1e9);
        if (tEndNs > sessionEndNs)
            return String.format(Locale.US, "끝 경계가 세션 종료(%.1fs)보다 %.1fs 뒤입니다", dur, (tEndNs - sessionEndNs) / 1e9);
        if (tEndNs < tStartNs) return "끝 경계가 시작 경계보다 앞입니다";
        return null;
    }
}
