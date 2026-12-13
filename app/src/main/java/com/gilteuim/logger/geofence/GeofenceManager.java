package com.gilteuim.logger.geofence;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import androidx.annotation.Nullable;

import com.gilteuim.logger.collect.DeviceInfo;
import com.gilteuim.logger.collect.Prefs;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.detect.VisitTracker;
import com.google.android.gms.location.Geofence;
import com.google.android.gms.location.GeofencingClient;
import com.google.android.gms.location.GeofencingRequest;
import com.google.android.gms.location.LocationServices;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Play Services {@link GeofencingClient} 로 등록된 건물의 지오펜스(기본 200 m)를 등록·갱신·해제한다.
 * - 지오펜스 PendingIntent 는 명시적 컴포넌트 + {@link PendingIntent#FLAG_MUTABLE} 로 생성한다.
 * - targetSdk 36 에서 지오펜스 모니터링은 정밀 위치 + 백그라운드 위치("항상 허용")가 모두 필요하다.
 * - 동일 프로세스 내 일반 onResume 에서는 변경 없는 지오펜스를 재등록하지 않아 INITIAL_TRIGGER_ENTER 반복 발화를 막고,
 *   강제 종료 후 새 프로세스로 복귀했을 때는 initialTrigger=0 으로 조용히 재등록해 모니터링을 복구한다.
 */
public final class GeofenceManager {
    private static final String TAG = "GilTeuimGeofence";
    public static final String REQ_PREFIX = "bldg_";
    public static final float DEFAULT_RADIUS_M = 200f;
    private static final int PENDING_REQ_CODE = 5001;

    /** 현재 프로세스에서 마지막으로 성공 동기화한 지오펜스 서명(강제 종료 후 새 프로세스에서는 null). */
    private static volatile String processSyncedSig = null;

    public interface Callback {
        void onResult(boolean ok, String message);
    }

    private GeofenceManager() {}

    public static String requestIdFor(long buildingId) {
        return REQ_PREFIX + buildingId;
    }

    public static long parseBuildingId(String reqId) {
        if (reqId == null || !reqId.startsWith(REQ_PREFIX)) return -1L;
        try {
            return Long.parseLong(reqId.substring(REQ_PREFIX.length()));
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    /** Geofence.Builder 좌표 범위 검증: 위도 [-90, 90], 경도 [-180, 180], 유한수. */
    public static boolean isValidCoordinates(@Nullable Double lat, @Nullable Double lng) {
        return lat != null && lng != null
                && Double.isFinite(lat) && Double.isFinite(lng)
                && lat >= -90.0 && lat <= 90.0
                && lng >= -180.0 && lng <= 180.0;
    }

    /** Android 지오펜스 등록·모니터링 필수 권한(전경 정밀 위치 + 백그라운드 위치) 확인. */
    public static boolean hasGeofencePermissions(Context ctx) {
        return DeviceInfo.hasLocationPermission(ctx) && DeviceInfo.hasBackgroundLocationPermission(ctx);
    }

    /** 지오펜스 전용 명시적 PendingIntent (FLAG_MUTABLE 필수). */
    public static PendingIntent geofencePendingIntent(Context ctx) {
        Intent i = new Intent(ctx.getApplicationContext(), GeofenceBroadcastReceiver.class);
        return PendingIntent.getBroadcast(
                ctx.getApplicationContext(),
                PENDING_REQ_CODE,
                i,
                PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /**
     * Home onResume 용 동기화:
     * - 동일 프로세스에서 이미 같은 서명으로 동기화돼 있으면 아무것도 하지 않는다.
     * - 새 프로세스(강제 종료 후 재실행 포함)에서 기존 서명과 같으면 initialTrigger=0 으로 등록만 복구한다.
     * - 건물/권한 구성이 실제로 바뀌었으면 INITIAL_TRIGGER_ENTER 로 재등록한다.
     */
    public static void syncIfChanged(Context ctx, @Nullable Callback cb) {
        syncInternal(ctx, false, cb);
    }

    /** 강제로 지오펜스를 재등록한다(건물 편집 저장, 재부팅/업데이트 복구용). */
    public static void syncAll(Context ctx, @Nullable Callback cb) {
        syncInternal(ctx, true, cb);
    }

    @SuppressLint("MissingPermission")
    private static void syncInternal(Context ctx, boolean force, @Nullable Callback cb) {
        Context appCtx = ctx.getApplicationContext();
        // A removed fence will never send EXIT. Serialized with delivery of real transitions.
        if (appCtx instanceof VisitTracker tracker) {
            appCtx.getMainExecutor().execute(tracker::reconcileMonitoring);
        }
        List<BuildingEntity> enabled = AppDatabase.get(appCtx).dao().geofencedBuildings();
        List<BuildingEntity> valid = new ArrayList<>();
        for (BuildingEntity b : enabled) {
            if (isValidCoordinates(b.latitude, b.longitude)) {
                valid.add(b);
            } else {
                Log.w(TAG, "Skipping building #" + b.id + " with out-of-range coordinates: lat=" + b.latitude + " lng=" + b.longitude);
            }
        }
        valid.sort(Comparator.comparingLong(b -> b.id));

        boolean permOk = hasGeofencePermissions(appCtx);
        String targetSig = buildSignature(permOk, valid);
        String prevPersistedSig = Prefs.sp(appCtx).getString(Prefs.K_GEOFENCE_SIG, "");
        if (!force && targetSig.equals(processSyncedSig)) {
            if (cb != null) cb.onResult(permOk, "지오펜스 변경 없음");
            return;
        }
        // 강제 종료 후 새 프로세스 복귀이면서 구성은 그대로일 때는 initialTrigger=0 으로 조용히 복구
        final int initialTrigger = (!force && processSyncedSig == null && targetSig.equals(prevPersistedSig))
                ? 0
                : GeofencingRequest.INITIAL_TRIGGER_ENTER;

        GeofencingClient client = LocationServices.getGeofencingClient(appCtx);
        PendingIntent pi = geofencePendingIntent(appCtx);

        client.removeGeofences(pi).addOnCompleteListener(rmTask -> {
            if (valid.isEmpty()) {
                processSyncedSig = targetSig;
                Prefs.sp(appCtx).edit().putString(Prefs.K_GEOFENCE_SIG, targetSig).apply();
                Log.i(TAG, "No active geofences to register.");
                if (cb != null) cb.onResult(true, "활성 지오펜스 0개");
                return;
            }
            if (!permOk) {
                processSyncedSig = targetSig;
                Prefs.sp(appCtx).edit().putString(Prefs.K_GEOFENCE_SIG, targetSig).apply();
                Log.w(TAG, "Background location permission missing; geofence monitoring paused (" + valid.size() + " buildings).");
                if (cb != null) {
                    cb.onResult(false, "지오펜스 자동 감지는 백그라운드 위치('항상 허용')가 필요합니다. 홈의 '지금 감지 시작'으로 수동 감지할 수 있습니다.");
                }
                return;
            }
            List<Geofence> list = new ArrayList<>();
            for (BuildingEntity b : valid) {
                float radius = effectiveRadius(b);
                try {
                    list.add(new Geofence.Builder()
                            .setRequestId(requestIdFor(b.id))
                            .setCircularRegion(b.latitude, b.longitude, radius)
                            .setExpirationDuration(Geofence.NEVER_EXPIRE)
                            .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER | Geofence.GEOFENCE_TRANSITION_EXIT)
                            .build());
                } catch (IllegalArgumentException e) {
                    Log.w(TAG, "Invalid geofence skipped for building #" + b.id, e);
                }
            }
            if (list.isEmpty()) {
                processSyncedSig = targetSig;
                Prefs.sp(appCtx).edit().putString(Prefs.K_GEOFENCE_SIG, targetSig).apply();
                if (cb != null) cb.onResult(true, "활성 지오펜스 0개");
                return;
            }
            GeofencingRequest req = new GeofencingRequest.Builder()
                    .setInitialTrigger(initialTrigger)
                    .addGeofences(list)
                    .build();
            client.addGeofences(req, pi)
                    .addOnSuccessListener(v -> {
                        processSyncedSig = targetSig;
                        Prefs.sp(appCtx).edit().putString(Prefs.K_GEOFENCE_SIG, targetSig).apply();
                        Log.i(TAG, "Registered " + list.size() + " geofences (initialTrigger=" + initialTrigger + ").");
                        if (cb != null) cb.onResult(true, "지오펜스 " + list.size() + "개 등록됨");
                    })
                    .addOnFailureListener(e -> {
                        processSyncedSig = null;
                        Prefs.sp(appCtx).edit().remove(Prefs.K_GEOFENCE_SIG).apply();
                        Log.w(TAG, "Failed to register geofences", e);
                        if (cb != null) cb.onResult(false, "지오펜스 등록 실패: " + e.getMessage());
                    });
        });
    }

    private static float effectiveRadius(BuildingEntity b) {
        return Math.max(50f, b.geofenceRadiusM > 0 ? b.geofenceRadiusM : DEFAULT_RADIUS_M);
    }

    private static String region(BuildingEntity b) {
        return String.format(Locale.US, "%.6f,%.6f,%.1f", b.latitude, b.longitude, effectiveRadius(b));
    }

    /** Compare only this building against the last successful registration, at sync precision. */
    public static boolean regionReplaced(String registered, BuildingEntity b) {
        if (registered == null || !registered.startsWith("1|")) return false;
        String key = "|" + b.id + ":";
        int start = registered.indexOf(key);
        if (start < 0) return false;
        start += key.length();
        int end = registered.indexOf('|', start);
        return !region(b).equals(registered.substring(start, end < 0 ? registered.length() : end));
    }

    private static String buildSignature(boolean permOk, List<BuildingEntity> valid) {
        StringBuilder sb = new StringBuilder();
        sb.append(permOk ? "1" : "0");
        for (BuildingEntity b : valid) {
            sb.append('|').append(b.id).append(':').append(region(b));
        }
        return sb.toString();
    }
}
