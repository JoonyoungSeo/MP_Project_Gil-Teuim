package com.gilteuim.logger.geofence;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import androidx.annotation.Nullable;

import com.gilteuim.logger.collect.DeviceInfo;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.BuildingEntity;
import com.google.android.gms.location.Geofence;
import com.google.android.gms.location.GeofencingClient;
import com.google.android.gms.location.GeofencingRequest;
import com.google.android.gms.location.LocationServices;

import java.util.ArrayList;
import java.util.List;

/**
 * Play Services {@link GeofencingClient} 로 등록된 건물의 지오펜스(기본 200 m)를 등록·갱신·해제한다.
 * 지오펜스 PendingIntent 는 반드시 명시적 컴포넌트 + {@link PendingIntent#FLAG_MUTABLE} 로 생성한다.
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

    /** 지오펜스 전용 명시적 PendingIntent (FLAG_MUTABLE 필수). */
    public static PendingIntent geofencePendingIntent(Context ctx) {
        Intent i = new Intent(ctx.getApplicationContext(), GeofenceBroadcastReceiver.class);
        return PendingIntent.getBroadcast(
                ctx.getApplicationContext(),
                PENDING_REQ_CODE,
                i,
                PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** Room 에 저장된 활성 지오펜스 건물 목록을 GeofencingClient 에 동기화한다. */
    @SuppressLint("MissingPermission")
    public static void syncAll(Context ctx, @Nullable Callback cb) {
        Context appCtx = ctx.getApplicationContext();
        GeofencingClient client = LocationServices.getGeofencingClient(appCtx);
        PendingIntent pi = geofencePendingIntent(appCtx);

        List<BuildingEntity> enabled = AppDatabase.get(appCtx).dao().geofencedBuildings();
        client.removeGeofences(pi).addOnCompleteListener(rmTask -> {
            if (enabled.isEmpty()) {
                Log.i(TAG, "No active geofences to register.");
                if (cb != null) cb.onResult(true, "활성 지오펜스 0개");
                return;
            }
            if (!DeviceInfo.hasLocationPermission(appCtx)) {
                Log.w(TAG, "Location permission missing; skipped registering " + enabled.size() + " geofences.");
                if (cb != null) cb.onResult(false, "위치 권한이 없어 지오펜스를 등록하지 못했습니다.");
                return;
            }
            List<Geofence> list = new ArrayList<>();
            for (BuildingEntity b : enabled) {
                if (b.latitude == null || b.longitude == null) continue;
                float radius = Math.max(50f, b.geofenceRadiusM > 0 ? b.geofenceRadiusM : DEFAULT_RADIUS_M);
                list.add(new Geofence.Builder()
                        .setRequestId(requestIdFor(b.id))
                        .setCircularRegion(b.latitude, b.longitude, radius)
                        .setExpirationDuration(Geofence.NEVER_EXPIRE)
                        .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER | Geofence.GEOFENCE_TRANSITION_EXIT)
                        .build());
            }
            if (list.isEmpty()) {
                if (cb != null) cb.onResult(true, "활성 지오펜스 0개");
                return;
            }
            GeofencingRequest req = new GeofencingRequest.Builder()
                    .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER)
                    .addGeofences(list)
                    .build();
            client.addGeofences(req, pi)
                    .addOnSuccessListener(v -> {
                        Log.i(TAG, "Registered " + list.size() + " geofences.");
                        if (cb != null) cb.onResult(true, "지오펜스 " + list.size() + "개 등록됨");
                    })
                    .addOnFailureListener(e -> {
                        Log.w(TAG, "Failed to register geofences", e);
                        if (cb != null) cb.onResult(false, "지오펜스 등록 실패: " + e.getMessage());
                    });
        });
    }
}
