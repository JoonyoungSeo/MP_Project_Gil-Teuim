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
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.location.Geofence;
import com.google.android.gms.location.GeofenceStatusCodes;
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

    private static final FenceSync SYNC = new FenceSync();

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

    public static boolean canMonitor(Context ctx) {
        return hasGeofencePermissions(ctx) && DeviceInfo.locationEnabled(ctx);
    }

    public static boolean isMonitoringActive() {
        String signature = SYNC.signature();
        return signature != null && signature.startsWith("1|");
    }

    static boolean discardsRegistration(int code) {
        return code == GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE;
    }

    /** Main thread only. Preserve the user's station settings for the next sync. */
    public static void monitoringLost(Context appCtx) {
        SYNC.invalidate();
        Prefs.sp(appCtx).edit().remove(Prefs.K_GEOFENCE_SIG).apply();
        if (appCtx instanceof VisitTracker tracker) tracker.monitoringLost();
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

    private static void syncInternal(Context ctx, boolean force, @Nullable Callback cb) {
        Context appCtx = ctx.getApplicationContext();
        appCtx.getMainExecutor().execute(() -> SYNC.enqueue(done -> {
            Callback finish = (ok, message) -> {
                try {
                    if (cb != null) cb.onResult(ok, message);
                } finally {
                    done.run();
                }
            };
            try {
                syncNow(appCtx, force, finish);
            } catch (RuntimeException failure) {
                finish.onResult(false, "지오펜스 동기화를 시작하지 못했어요.");
            }
        }));
    }

    @SuppressLint("MissingPermission")
    private static void syncNow(Context appCtx, boolean force, Callback cb) {
        VisitTracker tracker = appCtx instanceof VisitTracker visits ? visits : null;
        boolean available = tracker == null ? hasGeofencePermissions(appCtx) : canMonitor(appCtx);
        if (tracker != null) {
            if (available) tracker.reconcileMonitoring();
            else monitoringLost(appCtx);
        }
        long epoch = SYNC.epoch();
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

        String targetSig = buildSignature(available, valid);
        String prevPersistedSig = Prefs.sp(appCtx).getString(Prefs.K_GEOFENCE_SIG, "");
        if (!force && targetSig.equals(SYNC.signature())) {
            cb.onResult(available, "지오펜스 변경 없음");
            return;
        }
        // 강제 종료 후 새 프로세스 복귀이면서 구성은 그대로일 때는 initialTrigger=0 으로 조용히 복구
        final int initialTrigger = (!force && SYNC.signature() == null && targetSig.equals(prevPersistedSig))
                ? 0
                : GeofencingRequest.INITIAL_TRIGGER_ENTER;

        GeofencingClient client = LocationServices.getGeofencingClient(appCtx);
        PendingIntent pi = geofencePendingIntent(appCtx);

        FenceSync.replace(removed -> client.removeGeofences(pi).addOnCompleteListener(task -> {
            if (SYNC.current(epoch) && task.getException() instanceof ApiException error
                    && discardsRegistration(error.getStatusCode())) {
                monitoringLost(appCtx);
            }
            removed.accept(task.isSuccessful());
        }), added -> {
            if (!SYNC.current(epoch) || (tracker != null && available && !canMonitor(appCtx))) {
                added.accept(false);
                return;
            }
            if (valid.isEmpty() || !available) {
                added.accept(true); // Nothing should be registered.
                return;
            }
            GeofencingRequest.Builder request = new GeofencingRequest.Builder().setInitialTrigger(initialTrigger);
            for (BuildingEntity b : valid) {
                request.addGeofence(new Geofence.Builder()
                        .setRequestId(requestIdFor(b.id))
                        .setCircularRegion(b.latitude, b.longitude, effectiveRadius(b))
                        .setExpirationDuration(Geofence.NEVER_EXPIRE)
                        .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER | Geofence.GEOFENCE_TRANSITION_EXIT)
                        .build());
            }
            client.addGeofences(request.build(), pi).addOnCompleteListener(task -> added.accept(task.isSuccessful()));
        }, result -> {
            if (!SYNC.current(epoch)) {
                cb.onResult(false, "위치 서비스를 다시 확인해 주세요.");
                return;
            }
            if (tracker != null && available && !canMonitor(appCtx)) {
                monitoringLost(appCtx);
                cb.onResult(false, "위치 설정과 권한을 확인해 주세요.");
                return;
            }
            if (result == FenceSync.Result.REMOVE_FAILED) {
                // The old fences may still be live. Keep their last successful signature.
                SYNC.invalidate();
                Log.w(TAG, "Failed to remove geofences");
                cb.onResult(false, "기존 감지 범위를 해제하지 못했어요.");
                return;
            }
            if (result == FenceSync.Result.ADD_FAILED) {
                monitoringLost(appCtx);
                Log.w(TAG, "Failed to register geofences after removal");
                cb.onResult(false, "감지 범위를 등록하지 못했어요. 위치 설정을 확인해 주세요.");
                return;
            }
            SYNC.remember(epoch, targetSig);
            Prefs.sp(appCtx).edit().putString(Prefs.K_GEOFENCE_SIG, targetSig).apply();
            if (valid.isEmpty()) {
                Log.i(TAG, "No active geofences to register.");
                cb.onResult(true, "활성 지오펜스 0개");
            } else if (!available) {
                Log.w(TAG, "Location unavailable; geofence monitoring paused.");
                cb.onResult(false, "위치를 켜고 위치 권한을 ‘항상 허용’으로 바꿔 주세요.");
            } else {
                Log.i(TAG, "Registered " + valid.size() + " geofences (initialTrigger=" + initialTrigger + ").");
                cb.onResult(true, "지오펜스 " + valid.size() + "개 등록됨");
            }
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

    private static String buildSignature(boolean available, List<BuildingEntity> valid) {
        StringBuilder sb = new StringBuilder();
        sb.append(available ? "1" : "0");
        for (BuildingEntity b : valid) {
            sb.append('|').append(b.id).append(':').append(region(b));
        }
        return sb.toString();
    }
}
