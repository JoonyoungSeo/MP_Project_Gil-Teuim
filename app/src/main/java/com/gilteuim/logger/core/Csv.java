package com.gilteuim.logger.core;

import java.util.Locale;

/** CSV 직렬화 헬퍼 (UTF-8, LF). 헤더/행 형식은 명세 2장. */
public final class Csv {
    private Csv() {}

    public static final String SENSORS_HEADER = "type,t_event_ns,t_recv_ns,v0,v1,v2,v3,accuracy";
    public static final String WIFI_HEADER = "scan_id,t_recv_ns,t_seen_us,ap_id,rssi_dbm,freq_mhz,is_80211mc";
    public static final String SCANS_HEADER = "scan_id,t_request_ns,t_recv_ns,source,updated,status";
    public static final String EVENTS_HEADER =
            "event_id,t_start_ns,t_end_ns,kind,from_floor,to_floor,from_lobby,to_lobby,carry,direction,source,uncertainty_ms,revision";

    /** RFC 4180 방식 이스케이프. null → 빈 문자열. */
    public static String escape(String s) {
        if (s == null) return "";
        boolean need = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ',' || c == '"' || c == '\n' || c == '\r') { need = true; break; }
        }
        if (!need) return s;
        return '"' + s.replace("\"", "\"\"") + '"';
    }

    public static String f(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) return "";
        return Float.toString(v); // 최단 왕복 표현; 과학 표기(1.0E-4)도 Python float() 로 파싱 가능
    }

    /** type ∈ ACC/GYR/MAG/GRV/PRS. 사용하지 않는 v 는 빈 칸. n = 사용 성분 수(1~4). */
    public static void sensorRow(StringBuilder sb, String type, long tEventNs, long tRecvNs,
                                 float[] v, int n, int accuracy) {
        sb.append(type).append(',').append(tEventNs).append(',').append(tRecvNs);
        for (int i = 0; i < 4; i++) {
            sb.append(',');
            if (i < n) sb.append(f(v[i]));
        }
        sb.append(',').append(accuracy).append('\n');
    }

    public static String wifiRow(long scanId, long tRecvNs, long tSeenUs, String apId,
                                 int rssi, int freqMhz, boolean mc) {
        return scanId + "," + tRecvNs + "," + tSeenUs + "," + escape(apId) + ","
                + rssi + "," + freqMhz + "," + (mc ? 1 : 0) + "\n";
    }

    /** t_recv<0 이면 빈 칸(요청 실패 등). */
    public static String scanRow(long scanId, long tRequestNs, long tRecvNs, String source,
                                 boolean updated, String status) {
        return scanId + "," + (tRequestNs < 0 ? "" : tRequestNs) + "," + (tRecvNs < 0 ? "" : tRecvNs)
                + "," + source + "," + updated + "," + escape(status) + "\n";
    }

    public static String eventRow(String eventId, long tStartNs, long tEndNs, String kind,
                                  String fromFloor, String toFloor, String fromLobby, String toLobby,
                                  String carry, String direction, String source,
                                  int uncertaintyMs, int revision) {
        return escape(eventId) + "," + tStartNs + "," + (tEndNs < 0 ? "" : tEndNs) + "," + escape(kind) + ","
                + escape(fromFloor) + "," + escape(toFloor) + "," + escape(fromLobby) + ","
                + escape(toLobby) + "," + escape(carry) + "," + escape(direction) + ","
                + escape(source) + "," + uncertaintyMs + "," + revision + "\n";
    }
}
