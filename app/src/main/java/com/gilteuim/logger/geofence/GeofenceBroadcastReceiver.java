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
import com.gilteuim.logger.detect.VisitTracker;
import com.google.android.gms.location.Geofence;
import com.google.android.gms.location.GeofencingEvent;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 지오펜스 ENTER / EXIT 수신 리시버.
 * - ENTER + 백그라운드 위치 권한 있음 → 지오펜스 예외로 location FGS 감지 모드 자동 시작
 *   (이미 다른 건물 감지 중이면 겹치는 건물 ID를 DetectionService 에 대기 등록)
 * - ENTER + 백그라운드 위치 권한 없음(또는 OS FGS 거절) → "○○ 근처입니다. 감지를 시작할까요?" 알림
 * - EXIT → 해당 건물 대기 해제 또는 활성 감지 종료(겹치는 대기 건물이 남아 있으면 이어서 감지 시작)
 */
public class GeofenceBroadcastReceiver extends BroadcastReceiver {
    private static final String TAG = "GilTeuimGeofence";
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();

    @Override public void onReceive(Context context, Intent intent) {
        GeofencingEvent ev = GeofencingEvent.fromIntent(intent);
        if (ev == null || ev.hasError()) {
            if (ev != null && GeofenceManager.discardsRegistration(ev.getErrorCode())) {
                GeofenceManager.monitoringLost(context.getApplicationContext());
            }
            Log.w(TAG, "GeofencingEvent error: " + (ev == null ? "null" : ev.getErrorCode()));
            return;
        }
        final int transition = ev.getGeofenceTransition();
        final List<Geofence> triggers = ev.getTriggeringGeofences();
        if (triggers == null || triggers.isEmpty()) return;

        final Context appCtx = context.getApplicationContext();
        if (appCtx instanceof VisitTracker visits) {
            if (transition != Geofence.GEOFENCE_TRANSITION_ENTER
                    && transition != Geofence.GEOFENCE_TRANSITION_EXIT) return;
            android.location.Location fix = ev.getTriggeringLocation();
            long time = fix == null ? 0 : fix.getElapsedRealtimeNanos();
            if (time <= 0) time = android.os.SystemClock.elapsedRealtimeNanos();
            for (Geofence fence : triggers) {
                long id = GeofenceManager.parseBuildingId(fence.getRequestId());
                if (id > 0) visits.transition(id, transition == Geofence.GEOFENCE_TRANSITION_ENTER, time);
            }
            return;
        }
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
            boolean startedFresh = false;
            for (Geofence gf : triggers) {
                long bId = GeofenceManager.parseBuildingId(gf.getRequestId());
                if (bId <= 0) continue;
                BuildingEntity b = AppDatabase.get(appCtx).dao().building(bId);
                if (b == null || !b.geofenceEnabled) continue;

                boolean alreadyRunning = AppState.detecting || AppState.detectStopping || startedFresh;
                if (alreadyRunning) {
                    if (AppState.detectBuildingId == b.id && !startedFresh) continue;
                    // 이미 감지 중이면 겹치는 건물 진입을 DetectionService 대기열에 전달한다
                    Intent queue = new Intent(appCtx, DetectionService.class)
                            .setAction(DetectionService.ACTION_START)
                            .putExtra(DetectionService.EXTRA_BUILDING_ID, b.id)
                            .putExtra(DetectionService.EXTRA_TRIGGER, "geofence");
                    try {
                        appCtx.startService(queue);
                        Log.i(TAG, "ENTER " + b.name + " while active -> queued overlapping building");
                    } catch (Exception e) {
                        Log.w(TAG, "Failed to queue overlapping ENTER for " + b.name, e);
                    }
                    continue;
                }

                if (DeviceInfo.hasLocationPermission(appCtx) && DeviceInfo.hasBackgroundLocationPermission(appCtx)) {
                    Intent svc = new Intent(appCtx, DetectionService.class)
                            .setAction(DetectionService.ACTION_START)
                            .putExtra(DetectionService.EXTRA_BUILDING_ID, b.id)
                            .putExtra(DetectionService.EXTRA_TRIGGER, "geofence");
                    try {
                        appCtx.startForegroundService(svc);
                        startedFresh = true;
                        Log.i(TAG, "ENTER " + b.name + " -> auto-started DetectionService");
                    } catch (Exception e) {
                        Log.w(TAG, "ENTER FGS start refused; falling back to prompt notification", e);
                        RideNotifier.showGeofenceStartPrompt(appCtx, b);
                        return;
                    }
                } else {
                    Log.i(TAG, "ENTER " + b.name + " (no background location) -> showing start prompt notification");
                    RideNotifier.showGeofenceStartPrompt(appCtx, b);
                    return;
                }
            }
        } else if (transition == Geofence.GEOFENCE_TRANSITION_EXIT) {
            if (!AppState.detecting && !AppState.detectStopping) return;
            for (Geofence gf : triggers) {
                long bId = GeofenceManager.parseBuildingId(gf.getRequestId());
                if (bId <= 0) continue;
                try {
                    appCtx.startService(new Intent(appCtx, DetectionService.class)
                            .setAction(DetectionService.ACTION_GEOFENCE_EXIT)
                            .putExtra(DetectionService.EXTRA_BUILDING_ID, bId));
                    Log.i(TAG, "EXIT building #" + bId + " -> notified DetectionService");
                } catch (Exception e) {
                    Log.w(TAG, "Failed to deliver EXIT for building #" + bId, e);
                }
            }
        }
    }
}
