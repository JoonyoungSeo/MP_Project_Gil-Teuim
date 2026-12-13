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

import java.util.Map;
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
        RideCandidateEntity row = AppDatabase.get(c).dao().candidate(ride);
        if (row == null || row.notificationId != visit) return;
        apply(c, visit, Map.of(ride, ReviewDraft.of(yes ? row.predictedKind : ReviewDraft.NO)));
    }

    static void apply(Context c, int visit, Map<Long, ReviewDraft> answers) {
        if (visit < RideNotifier.FIRST_VISIT_ID) return;
        boolean refresh = false;
        for (Map.Entry<Long, ReviewDraft> entry : answers.entrySet()) {
            RideCandidateEntity row = AppDatabase.get(c).dao().candidate(entry.getKey());
            ReviewDraft draft = entry.getValue();
            if (!draft.appliesTo(row, visit)) continue;
            // Each write also checks pending inside the facility transaction. Retrying is safe.
            if (draft.confirms()) {
                FacilityManager.confirmCandidate(c, row.id, draft.choice(), draft.from(), draft.to(),
                        draft.lobby(), draft.name());
                refresh |= AppState.detecting && AppState.detectBuildingId == row.buildingId;
            } else {
                FacilityManager.rejectCandidate(c, row.id);
            }
        }
        RideNotifier.cancel(c, visit);
        if (refresh) {
            try {
                c.startService(new Intent(c, DetectionService.class).setAction(DetectionService.ACTION_REFRESH_TEMPLATES));
            } catch (IllegalStateException stopped) {
                // Background recording ended while the answers were being saved.
            }
        }
    }
}
