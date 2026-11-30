package com.gilteuim.logger.core;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/** 타임스탬프 환산. 측정 시각은 elapsed(ns, 부팅 기준 단조); 벽시계는 표시용. */
public final class TimeConv {
    private TimeConv() {}

    /** elapsed ns → 벽시계 ms (세션 시작 쌍 기준). */
    public static long elapsedNsToWallMs(long elapsedNs, long startWallMs, long startElapsedNs) {
        return startWallMs + Math.floorDiv(elapsedNs - startElapsedNs, 1_000_000L);
    }

    public static String kst(long wallMs) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("Asia/Seoul"));
        return f.format(new Date(wallMs));
    }

    /** ScanResult.timestamp(부팅 후 µs) → ns. */
    public static long seenUsToNs(long tSeenUs) { return tSeenUs * 1000L; }

    /** 관측 나이(ms) = t_event − t_seen. */
    public static double observationAgeMs(long tEventNs, long tSeenUs) {
        return (tEventNs - seenUsToNs(tSeenUs)) / 1e6;
    }

    /**
     * 녹음 시각(초)을 elapsed ns 로 환산. 녹음에서 들린 시작음/종료음 시각과
     * 앱이 기록한 두 비프의 elapsed ns 로 선형 보정(오프셋+드리프트).
     * 종료음이 없으면(recEndBeep &lt; 0 또는 두 점이 같음) 오프셋만 적용.
     */
    public static long audioToElapsedNs(double recT, double recStartBeep, double recEndBeep,
                                        long startBeepNs, long endBeepNs) {
        double scale = 1.0;
        if (recEndBeep > recStartBeep && endBeepNs > startBeepNs) {
            scale = ((endBeepNs - startBeepNs) / 1e9) / (recEndBeep - recStartBeep);
        }
        return startBeepNs + Math.round((recT - recStartBeep) * scale * 1e9);
    }

    /** "83.4" 또는 "1:23.4" 또는 "01:02:03.5" → 초. 실패 시 NaN. */
    public static double parseSeconds(String s) {
        if (s == null) return Double.NaN;
        s = s.trim();
        if (s.isEmpty()) return Double.NaN;
        try {
            String[] p = s.split(":");
            double total = 0;
            for (String part : p) total = total * 60 + Double.parseDouble(part.trim());
            return total;
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    public static String formatSeconds(double sec) {
        if (sec < 0) sec = 0;
        int m = (int) (sec / 60);
        return String.format(Locale.US, "%d:%04.1f", m, sec - m * 60);
    }
}
