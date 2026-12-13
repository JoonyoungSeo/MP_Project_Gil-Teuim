package com.gilteuim.logger.visit;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.gilteuim.logger.collect.AppState;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.RideCandidateEntity;
import com.gilteuim.logger.detect.DetectionService;
import com.gilteuim.logger.detect.FacilityManager;
import com.gilteuim.logger.detect.RideNotifier;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class VisitAnswer extends BroadcastReceiver {
    static final ExecutorService IO = Executors.newSingleThreadExecutor();

    @Override public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (!VisitNotice.YES.equals(action) && !VisitNotice.NO.equals(action)) return;
        Context app = context.getApplicationContext();
        PendingResult result = goAsync();
        IO.execute(() -> {
            try {
                save(app, intent.getIntExtra(VisitNotice.VISIT, 0),
                        intent.getLongExtra(VisitNotice.RIDE, 0), VisitNotice.YES.equals(action));
            } finally {
                result.finish();
            }
        });
    }

    static void save(Context c, int visit, long ride, boolean yes) {
        if (visit < RideNotifier.FIRST_VISIT_ID || ride <= 0) return;
        RideCandidateEntity row = AppDatabase.get(c).dao().candidate(ride);
        if (row == null || row.notificationId != visit) return;
        // FacilityManager rechecks pending inside the same transaction as facility creation.
        if (yes) {
            FacilityManager.confirmCandidate(c, ride, row.predictedKind,
                    row.fromFloor, row.toFloor, row.lobbyName, null);
        } else {
            FacilityManager.rejectCandidate(c, ride);
        }
        RideNotifier.cancel(c, visit);
        if (yes && AppState.detecting && AppState.detectBuildingId == row.buildingId) {
            c.startService(new Intent(c, DetectionService.class).setAction(DetectionService.ACTION_REFRESH_TEMPLATES));
        }
    }
}
