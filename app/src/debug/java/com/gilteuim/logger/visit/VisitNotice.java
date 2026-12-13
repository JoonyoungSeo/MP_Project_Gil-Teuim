package com.gilteuim.logger.visit;

import android.annotation.SuppressLint;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

import androidx.core.app.NotificationCompat;

import com.gilteuim.logger.R;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.RideCandidateEntity;
import com.gilteuim.logger.detect.RideNotifier;
import com.gilteuim.logger.ui.RideConfirmActivity;

import java.util.List;

final class VisitNotice {
    static final String VISIT = "visit_id";
    static final String RIDE = "ride_id";
    static final String YES = "visit.yes";
    static final String NO = "visit.no";
    private static final int FLAGS = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;

    // A notification may be opened while another visit (or an unsaved editor) is the task root.
    // Never deliver it to that root, and do not leave standalone confirmation tasks in Recents.
    private static final int OPEN_FLAGS = Intent.FLAG_ACTIVITY_NEW_TASK
            | Intent.FLAG_ACTIVITY_MULTIPLE_TASK | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS;

    private VisitNotice() {}

    static String kind(RideCandidateEntity ride) {
        return "elevator".equals(ride.predictedKind) ? "엘리베이터" : "에스컬레이터";
    }

    static String question(List<RideCandidateEntity> rides) {
        RideCandidateEntity first = rides.get(0);
        return first.buildingName + "에서 " + (rides.size() == 1 ? kind(first) : "이렇게") + " 타셨나요?";
    }

    static String summary(List<RideCandidateEntity> rides) {
        if (rides.size() == 1) return "다르게 탔다면 기록을 수정할 수 있어요.";
        int lifts = 0;
        for (RideCandidateEntity ride : rides) if ("elevator".equals(ride.predictedKind)) lifts++;
        int escalators = rides.size() - lifts;
        return (lifts > 0 ? "엘리베이터 " + lifts + "번" : "")
                + (lifts > 0 && escalators > 0 ? ", " : "")
                + (escalators > 0 ? "에스컬레이터 " + escalators + "번" : "");
    }

    private static PendingIntent answer(Context c, int id, long ride, String action) {
        Intent intent = new Intent(c, VisitAnswer.class).setAction(action)
                .putExtra(VISIT, id).putExtra(RIDE, ride);
        return PendingIntent.getBroadcast(c, id, intent, FLAGS);
    }

    @SuppressLint("MissingPermission")
    static void post(Context c, int id) {
        List<RideCandidateEntity> rides = AppDatabase.get(c).dao().pendingVisit(id);
        if (rides.isEmpty() || !RideNotifier.canPostNotifications(c)) return;
        NotificationManager manager = c.getSystemService(NotificationManager.class);
        if (!manager.areNotificationsEnabled()) return;
        RideNotifier.ensureChannels(c);
        Intent target = new Intent(c, VisitActivity.class).addFlags(OPEN_FLAGS).putExtra(VISIT, id);
        PendingIntent open = PendingIntent.getActivity(c, id, target, FLAGS);
        NotificationCompat.Builder b = new NotificationCompat.Builder(c, RideNotifier.CH_RIDE_CONFIRM)
                .setSmallIcon(R.drawable.ic_stat_collect)
                .setContentTitle(question(rides)).setContentText(summary(rides))
                .setStyle(new NotificationCompat.BigTextStyle().bigText(summary(rides)))
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(open).setOnlyAlertOnce(true);
        if (rides.size() == 1) {
            long ride = rides.get(0).id;
            b.addAction(0, "맞아요", answer(c, id, ride, YES));
            b.addAction(0, "수정하기", PendingIntent.getActivity(c, id,
                    new Intent(c, RideConfirmActivity.class).addFlags(OPEN_FLAGS)
                            .putExtra(RideConfirmActivity.EXTRA_CANDIDATE_ID, ride), FLAGS));
            b.addAction(0, "안 탔어요", answer(c, id, ride, NO));
        } else {
            b.addAction(0, "기록 확인하기", open);
        }
        manager.notify(id, b.build());
    }
}
