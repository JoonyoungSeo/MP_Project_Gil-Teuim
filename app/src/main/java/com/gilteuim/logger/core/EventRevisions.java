package com.gilteuim.logger.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 편집 revision 규칙: 원본은 지우지 않고 revision+1 행을 추가한다. 최신 revision 이 현재 값. */
public final class EventRevisions {
    private EventRevisions() {}

    public interface Rev {
        String eventId();
        int revision();
    }

    /** eventId 별 revision 이 가장 큰 행만(입력 순서 유지). */
    public static <T extends Rev> List<T> latest(List<T> all) {
        Map<String, T> m = new LinkedHashMap<>();
        for (T r : all) {
            T cur = m.get(r.eventId());
            if (cur == null || r.revision() > cur.revision()) m.put(r.eventId(), r);
        }
        return new ArrayList<>(m.values());
    }

    public static <T extends Rev> int nextRevision(List<T> all, String eventId) {
        int max = 0;
        for (T r : all) if (r.eventId().equals(eventId) && r.revision() > max) max = r.revision();
        return max + 1;
    }

    /** 경계 조정: 0.1 s 단위 ns 이동, 음수 방지. */
    public static long shiftNs(long ns, int deciSeconds) {
        return ns + deciSeconds * 100_000_000L;
    }
}
