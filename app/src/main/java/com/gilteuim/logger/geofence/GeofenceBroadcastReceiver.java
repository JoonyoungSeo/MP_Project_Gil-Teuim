package com.gilteuim.logger.geofence;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.gilteuim.logger.collect.AppState;
import com.gilteuim.logger.collect.DeviceInfo;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.detect.DetectionService;
import com.gilteuim.logger.detect.RideNotifier;
import com.google.android.gms.location.Geofence;
import com.google.android.gms.location.GeofencingEvent;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 지오펜스 ENTER / EXIT 수신 리시버.
 * - ENTER + 백그라운드 위치 권한 있음 → 지오펜스 예외로 location FGS 감지 모드 자동 시작
 * - ENTER + 백그라운드 위치 권한 없음(또는 OS FGS 거절) → "○○ 근처입니다. 감지를 시작할까요?" 알림
 * - EXIT → 해당 건물 감지 중이면 자동 종료
 */
public class GeofenceBroadcastReceiver extends BroadcastReceiver {
    private static final String TAG = "GilTeuimGeofence";
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();

    @Override public void onReceive(Context context, Intent intent) {
        GeofencingEvent ev = GeofencingEvent.fromIntent(intent);
        if (ev == null || ev.hasError()) {
            Log.w(TAG, "GeofencingEvent error: " + (ev == null ? "null" : ev.getErrorCode()));
            return;
        }
        final int transition = ev.getGeofenceTransition();
        final List<Geofence> triggers = ev.getTriggeringGeofences();
        if (triggers == null || triggers.isEmpty()) return;

        final Context appCtx = context.getApplicationContext();
        final PendingResult pr = goAsync();
        EXEC.execute(() -> {
            try {
                handleTransition(appCtx, transition, triggers);
            } finally {
                pr.finish();
            }
        });
    }

    private void handleTransition(Context appCtx, int transition, List<Geofence> triggers) {
        if (transition == Geofence.GEOFENCE_TRANSITION_ENTER) {
            if (AppState.collecting || com.gilteuim.logger.diag.DiagState.running) {
                Log.i(TAG, "ENTER ignored because collection or diagnostic is active.");
                return;
            }
            for (Geofence gf : triggers) {
                long bId = GeofenceManager.parseBuildingId(gf.getRequestId());
                if (bId <= 0) continue;
                BuildingEntity b = AppDatabase.get(appCtx).dao().building(bId);
                if (b == null || !b.geofenceEnabled) continue;
                if (AppState.detecting && AppState.detectBuildingId == b.id) return;

                if (DeviceInfo.hasLocationPermission(appCtx) && DeviceInfo.hasBackgroundLocationPermission(appCtx)) {
                    Intent svc = new Intent(appCtx, DetectionService.class)
                            .setAction(DetectionService.ACTION_START)
                            .putExtra(DetectionService.EXTRA_BUILDING_ID, b.id)
                            .putExtra(DetectionService.EXTRA_TRIGGER, "geofence");
                    try {
                        appCtx.startForegroundService(svc);
                        Log.i(TAG, "ENTER " + b.name + " -> auto-started DetectionService");
                    } catch (Exception e) {
                        Log.w(TAG, "ENTER FGS start refused; falling back to prompt notification", e);
                        RideNotifier.showGeofenceStartPrompt(appCtx, b);
                    }
                } else {
                    Log.i(TAG, "ENTER " + b.name + " (no background location) -> showing start prompt notification");
                    RideNotifier.showGeofenceStartPrompt(appCtx, b);
                }
                return;
            }
        } else if (transition == Geofence.GEOFENCE_TRANSITION_EXIT) {
            if (!AppState.detecting) return;
            for (Geofence gf : triggers) {
                long bId = GeofenceManager.parseBuildingId(gf.getRequestId());
                if (bId > 0 && bId == AppState.detectBuildingId) {
                    Log.i(TAG, "EXIT building #" + bId + " -> stopping DetectionService");
                    appCtx.startService(new Intent(appCtx, DetectionService.class)
                            .setAction(DetectionService.ACTION_STOP)
                            .putExtra(DetectionService.EXTRA_STOP_REASON, "geofence_exit"));
                    return;
                }
            }
        }
    }
}
