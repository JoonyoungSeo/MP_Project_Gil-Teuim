package com.gilteuim.logger.detect;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.gilteuim.logger.collect.AppState;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.RideCandidateEntity;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 탑승 확인 알림의 3개 액션([맞아요] / [반대 수단] / [아니에요])을 처리하는 명시적 BroadcastReceiver.
 * goAsync() + 전용 Executor 로 Room 에 저장하고 알림을 취소한다.
 */
public class RideConfirmReceiver extends BroadcastReceiver {
    public static final String ACTION_YES = "com.gilteuim.logger.detect.CONFIRM_YES";
    public static final String ACTION_SWAP = "com.gilteuim.logger.detect.CONFIRM_SWAP";
    public static final String ACTION_NO = "com.gilteuim.logger.detect.CONFIRM_NO";
    public static final String EXTRA_CANDIDATE_ID = "candidate_id";
    public static final String EXTRA_NOTIF_ID = "notif_id";

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();

    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        final long candId = intent.getLongExtra(EXTRA_CANDIDATE_ID, -1);
        final int notifId = intent.getIntExtra(EXTRA_NOTIF_ID, 0);
        final String action = intent.getAction();
        if (candId <= 0) return;

        final Context appCtx = context.getApplicationContext();
        final PendingResult pr = goAsync();
        EXEC.execute(() -> {
            try {
                RideCandidateEntity cand = AppDatabase.get(appCtx).dao().candidate(candId);
                if (cand != null) {
                    if (ACTION_YES.equals(action)) {
                        FacilityManager.confirmCandidate(appCtx, candId, cand.predictedKind,
                                cand.fromFloor, cand.toFloor, cand.lobbyName, null);
                    } else if (ACTION_SWAP.equals(action)) {
                        String other = "elevator".equals(cand.predictedKind) ? "escalator" : "elevator";
                        FacilityManager.confirmCandidate(appCtx, candId, other,
                                cand.fromFloor, cand.toFloor, cand.lobbyName, null);
                    } else if (ACTION_NO.equals(action)) {
                        FacilityManager.rejectCandidate(appCtx, candId);
                    }
                    RideNotifier.cancel(appCtx, notifId != 0 ? notifId : cand.notificationId);
                    if (AppState.detecting && AppState.detectBuildingId == cand.buildingId) {
                        appCtx.startService(new Intent(appCtx, DetectionService.class)
                                .setAction(DetectionService.ACTION_REFRESH_TEMPLATES));
                    }
                } else if (notifId != 0) {
                    RideNotifier.cancel(appCtx, notifId);
                }
            } finally {
                pr.finish();
            }
        });
    }
}
