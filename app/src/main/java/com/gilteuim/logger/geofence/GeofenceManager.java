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
 * - 변경되지 않은 지오펜스를 onResume 마다 재등록해 INITIAL_TRIGGER_ENTER 가 반복 발화하지 않도록 서명을 비교한다.
 */
public final class GeofenceManager {
    private static final String TAG = "GilTeuimGeofence";
    public static final String REQ_PREFIX = "bldg_";
    public static final float DEFAULT_RADIUS_M = 200f;
    private static final int PENDING_REQ_CODE = 5001;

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

    /** 건물/권한 구성이 바뀐 경우에만 지오펜스를 재동기화한다(Home onResume 용). */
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
        String prevSig = Prefs.sp(appCtx).getString(Prefs.K_GEOFENCE_SIG, "");
        if (!force && targetSig.equals(prevSig)) {
            if (cb != null) cb.onResult(permOk, "지오펜스 변경 없음");
            return;
        }

        GeofencingClient client = LocationServices.getGeofencingClient(appCtx);
        PendingIntent pi = geofencePendingIntent(appCtx);

        client.removeGeofences(pi).addOnCompleteListener(rmTask -> {
            if (valid.isEmpty()) {
                Prefs.sp(appCtx).edit().putString(Prefs.K_GEOFENCE_SIG, targetSig).apply();
                Log.i(TAG, "No active geofences to register.");
                if (cb != null) cb.onResult(true, "활성 지오펜스 0개");
                return;
            }
            if (!permOk) {
                Prefs.sp(appCtx).edit().putString(Prefs.K_GEOFENCE_SIG, targetSig).apply();
                Log.w(TAG, "Background location permission missing; geofence monitoring paused (" + valid.size() + " buildings).");
                if (cb != null) {
                    cb.onResult(false, "지오펜스 자동 감지는 백그라운드 위치('항상 허용')가 필요합니다. 홈의 '지금 감지 시작'으로 수동 감지할 수 있습니다.");
                }
                return;
            }
            List<Geofence> list = new ArrayList<>();
            for (BuildingEntity b : valid) {
                float radius = Math.max(50f, b.geofenceRadiusM > 0 ? b.geofenceRadiusM : DEFAULT_RADIUS_M);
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
                Prefs.sp(appCtx).edit().putString(Prefs.K_GEOFENCE_SIG, targetSig).apply();
                if (cb != null) cb.onResult(true, "활성 지오펜스 0개");
                return;
            }
            GeofencingRequest req = new GeofencingRequest.Builder()
                    .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER)
                    .addGeofences(list)
                    .build();
            client.addGeofences(req, pi)
                    .addOnSuccessListener(v -> {
                        Prefs.sp(appCtx).edit().putString(Prefs.K_GEOFENCE_SIG, targetSig).apply();
                        Log.i(TAG, "Registered " + list.size() + " geofences.");
                        if (cb != null) cb.onResult(true, "지오펜스 " + list.size() + "개 등록됨");
                    })
                    .addOnFailureListener(e -> {
                        Prefs.sp(appCtx).edit().remove(Prefs.K_GEOFENCE_SIG).apply();
                        Log.w(TAG, "Failed to register geofences", e);
                        if (cb != null) cb.onResult(false, "지오펜스 등록 실패: " + e.getMessage());
                    });
        });
    }

    private static String buildSignature(boolean permOk, List<BuildingEntity> valid) {
        StringBuilder sb = new StringBuilder();
        sb.append(permOk ? "1" : "0");
        for (BuildingEntity b : valid) {
            float radius = Math.max(50f, b.geofenceRadiusM > 0 ? b.geofenceRadiusM : DEFAULT_RADIUS_M);
            sb.append('|').append(b.id).append(':')
                    .append(String.format(Locale.US, "%.6f,%.6f,%.1f", b.latitude, b.longitude, radius));
        }
        return sb.toString();
    }
}
