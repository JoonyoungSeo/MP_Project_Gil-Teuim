package com.gilteuim.logger.collect;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import com.gilteuim.logger.core.ApIdHasher;
import com.gilteuim.logger.core.TokenBucket;

import java.security.SecureRandom;

public final class Prefs {
    private Prefs() {}

    public static final String FILE = "gilteuim";
    public static final String K_LATENCY_US = "max_report_latency_us";
    public static final String K_WAKELOCK = "wake_lock";
    public static final String K_BEEP = "sync_beep";
    public static final String K_ONEUI = "oneui_manual";
    public static final String K_HMAC = "hmac_key";
    public static final String K_BUCKET = "scan_bucket";
    public static final String K_LAST_BUILDING = "last_building";
    public static final String K_LAST_CARRY = "last_carry";
    public static final String K_DETECT_SAVE_RAW = "detect_save_raw";
    public static final String K_GEOFENCE_SIG = "geofence_sig";
    public static final String K_DIRTY_EVENT_SESSIONS = "dirty_event_sessions";

    public static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    // ---- 역별 '시설 없음'(목표에서 제외) 표시: SharedPreferences 에만 저장(Room 스키마·세션 파일과 무관) ----
    private static String naKey(String code, String kind) { return "na_" + code + "_" + kind; }

    public static boolean isNa(Context c, String stationCode, String kind) {
        return sp(c).getBoolean(naKey(stationCode, kind), false);
    }

    public static void setNa(Context c, String stationCode, String kind, boolean na) {
        sp(c).edit().putBoolean(naKey(stationCode, kind), na).apply();
    }

    public static java.util.Set<String> naKinds(Context c, String stationCode) {
        java.util.Set<String> s = new java.util.HashSet<>();
        for (String k : com.gilteuim.logger.core.RoutePlan.KINDS) if (isNa(c, stationCode, k)) s.add(k);
        return s;
    }

    public static long latencyUs(Context c) { return sp(c).getLong(K_LATENCY_US, 0L); }
    public static boolean wakeLock(Context c) { return sp(c).getBoolean(K_WAKELOCK, true); }
    public static boolean beep(Context c) { return sp(c).getBoolean(K_BEEP, true); }
    /** 감지 모드 원자료 보존(기본 켬). */
    public static boolean detectSaveRaw(Context c) { return sp(c).getBoolean(K_DETECT_SAVE_RAW, true); }

    /** 설치별 고정 비밀키 → BSSID HMAC. 키는 앱 내부에만 있고 내보내지 않는다. */
    public static synchronized ApIdHasher hasher(Context c) {
        SharedPreferences p = sp(c);
        String k = p.getString(K_HMAC, null);
        byte[] key;
        if (k == null) {
            key = new byte[32];
            new SecureRandom().nextBytes(key);
            p.edit().putString(K_HMAC, Base64.encodeToString(key, Base64.NO_WRAP)).apply();
        } else {
            key = Base64.decode(k, Base64.NO_WRAP);
        }
        return new ApIdHasher(key);
    }

    private static TokenBucket bucket;

    /** 앱 전체(세션·진단 공유)·세션 간 유지되는 4회/120초 버킷. */
    public static synchronized TokenBucket scanBucket(Context c) {
        if (bucket == null) {
            bucket = new TokenBucket(4, 120_000);
            String s = sp(c).getString(K_BUCKET, "");
            if (!s.isEmpty()) {
                String[] p = s.split(",");
                long[] v = new long[p.length];
                try {
                    for (int i = 0; i < p.length; i++) v[i] = Long.parseLong(p[i]);
                    bucket.restore(v);
                } catch (NumberFormatException ignored) { }
            }
        }
        return bucket;
    }

    public static void saveBucket(Context c) {
        long[] v = scanBucket(c).snapshot();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < v.length; i++) { if (i > 0) sb.append(','); sb.append(v[i]); }
        sp(c).edit().putString(K_BUCKET, sb.toString()).apply();
    }
}
