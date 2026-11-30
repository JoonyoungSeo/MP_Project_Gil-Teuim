package com.gilteuim.logger.core;

/** 비정상 종료 세션의 종료 시각 복구: 하트비트·센서 행·이벤트 중 가장 늦은, 실제로 남은 시각. */
public final class RecoverUtil {
    private RecoverUtil() {}

    public static long endNs(long sessionStartNs, long lastHeartbeatNs, long maxSensorEventNs, long maxEventNs) {
        long e = Math.max(sessionStartNs, lastHeartbeatNs);
        e = Math.max(e, maxSensorEventNs);
        e = Math.max(e, maxEventNs);
        return e;
    }
}
