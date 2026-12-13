package com.gilteuim.logger.data;

import com.gilteuim.logger.core.EventRevisions;
import com.gilteuim.logger.core.ProgressCalc;

import java.util.ArrayList;
import java.util.List;

/**
 * 역(building_id) 진행률 집계용 이벤트 수집. 읽기 전용이며 세션 파일·Room 스키마를 바꾸지 않는다.
 * completed/aborted 세션의 최신 revision 중 deleted 를 뺀 이벤트에, 필요하면 진행 중인 세션(includeSessionId)을 더한다.
 */
public final class ProgressRepo {
    private ProgressRepo() {}

    public static boolean matchesBuilding(SessionEntity s, String code, long buildingRowId) {
        if (code != null && code.equals(s.buildingCode)) return true;
        return buildingRowId > 0 && s.buildingId == buildingRowId && s.buildingCode == null;
    }

    /** 개발(dev) 세션(감지 원시 기록·집에서 만든 세션)은 연구 수집 목표에 넣지 않는다. */
    private static boolean isDev(SessionEntity s) { return s != null && "dev".equals(s.splitRole); }

    private static void addEvents(AppDao dao, String sessionId, List<ProgressCalc.Ev> out) {
        for (EventEntity e : EventRevisions.latest(dao.events(sessionId))) {
            if ("deleted".equals(e.kind)) continue;
            out.add(new ProgressCalc.Ev(e.kind, e.carry, e.tStartNs, e.tEndNs));
        }
    }

    /** 종료(completed/aborted)된 세션의 이벤트. */
    public static List<ProgressCalc.Ev> finishedEvents(AppDao dao, String buildingCode) {
        BuildingEntity b = dao.buildingByCode(buildingCode);
        long rowId = b == null ? -1 : b.id;
        List<ProgressCalc.Ev> out = new ArrayList<>();
        for (SessionEntity s : dao.sessions()) {
            if (!"completed".equals(s.status) && !"aborted".equals(s.status)) continue;
            if (isDev(s) || !matchesBuilding(s, buildingCode, rowId)) continue;
            addEvents(dao, s.sessionId, out);
        }
        return out;
    }

    /** 진행 중인 현재 세션의 이벤트(수집 화면의 실시간 남은 개수용). */
    public static List<ProgressCalc.Ev> sessionEvents(AppDao dao, String sessionId) {
        List<ProgressCalc.Ev> out = new ArrayList<>();
        if (sessionId != null && !isDev(dao.session(sessionId))) addEvents(dao, sessionId, out);
        return out;
    }
}
