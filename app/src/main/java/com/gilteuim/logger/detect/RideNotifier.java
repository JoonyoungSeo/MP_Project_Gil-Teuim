package com.gilteuim.logger.detect;

import android.Manifest;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import androidx.core.app.NotificationCompat;

import com.gilteuim.logger.BuildConfig;
import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.DeviceInfo;
import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.data.RideCandidateEntity;
import com.gilteuim.logger.ui.GeofencePromptActivity;
import com.gilteuim.logger.ui.RideConfirmActivity;

import java.util.Locale;

/**
 * 탑승 확인 알림(사건 1건당 알림 1개, 액션 3개 + 본문 탭 상세 화면) 및
 * 백그라운드 위치 권한이 없을 때의 지오펜스 진입 안내 알림을 발행한다.
 * POST_NOTIFICATIONS 거절 시 알림만 생략하고 앱 내 미확정 목록으로 이어지게 한다.
 */
public final class RideNotifier {
    public static final String CH_RIDE_CONFIRM = "ride_confirm";
    public static final String CH_GEOFENCE_PROMPT = "geofence_prompt";

    // Visit IDs are unique across the installation and outside the legacy notification ranges.
    public static final int FIRST_VISIT_ID = 100_000;

    private RideNotifier() {}

    public static void ensureChannels(Context ctx) {
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(
                CH_RIDE_CONFIRM, ctx.getString(R.string.channel_ride_confirm), NotificationManager.IMPORTANCE_HIGH));
        nm.createNotificationChannel(new NotificationChannel(
                CH_GEOFENCE_PROMPT, ctx.getString(R.string.channel_geofence_prompt), NotificationManager.IMPORTANCE_HIGH));
    }

    public static boolean canPostNotifications(Context ctx) {
        if (Build.VERSION.SDK_INT >= 33) {
            return DeviceInfo.has(ctx, Manifest.permission.POST_NOTIFICATIONS);
        }
        return true;
    }

    public static int notificationIdFor(long candidateId) {
        return 20_000 + (int) (Math.abs(candidateId) % 10_000);
    }

    /** The map component is declared only in the debug manifest. */
    static Intent destination(Context context, long buildingId, Class<?> fallback) {
        if (!"debug".equals(BuildConfig.BUILD_TYPE)) {
            Intent legacy = new Intent(context, fallback);
            if (fallback == RideConfirmActivity.class) {
                legacy.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            }
            return legacy;
        }
        return new Intent().setClassName(context, "com.gilteuim.logger.map.NotificationMapActivity")
                .putExtra(DetectionService.EXTRA_BUILDING_ID, buildingId);
    }

    /** 감지된 탑승 후보 1건에 대해 확인 질문 알림을 띄운다. */
    public static void showRideConfirmation(Context ctx, RideCandidateEntity cand) {
        if (cand == null || !canPostNotifications(ctx)) return;
        ensureChannels(ctx);
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        boolean isEv = "elevator".equals(cand.predictedKind);
        String title = isEv
                ? ctx.getString(R.string.ride_notif_title_ev)
                : ctx.getString(R.string.ride_notif_title_es);
        String body = buildSummaryText(ctx, cand);
        int notifId = cand.notificationId != 0 ? cand.notificationId : notificationIdFor(cand.id);
        int baseReq = 30_000 + (int) (Math.abs(cand.id) % 5_000) * 4;

        // 감지 앱은 건물 카드에서 후보를 강조한 뒤 기존 수정 화면으로 연결한다.
        Intent editIntent = destination(ctx, cand.buildingId, RideConfirmActivity.class)
                .putExtra(RideConfirmActivity.EXTRA_CANDIDATE_ID, cand.id);
        PendingIntent contentPi = PendingIntent.getActivity(
                ctx, baseReq, editIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        // 명시적 BroadcastReceiver 액션 3개: [맞아요] [반대 수단] [아니에요]
        PendingIntent yesPi = actionPi(ctx, baseReq + 1, RideConfirmReceiver.ACTION_YES, cand.id, notifId);
        PendingIntent swapPi = actionPi(ctx, baseReq + 2, RideConfirmReceiver.ACTION_SWAP, cand.id, notifId);
        PendingIntent noPi = actionPi(ctx, baseReq + 3, RideConfirmReceiver.ACTION_NO, cand.id, notifId);

        String swapLabel = isEv
                ? ctx.getString(R.string.ride_action_was_es)
                : ctx.getString(R.string.ride_action_was_ev);

        NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, CH_RIDE_CONFIRM)
                .setSmallIcon(R.drawable.ic_stat_collect)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(false) // 응답하거나 수정 화면에서 저장할 때 취소
                .setContentIntent(contentPi)
                .addAction(0, ctx.getString(R.string.ride_action_yes), yesPi)
                .addAction(0, swapLabel, swapPi)
                .addAction(0, ctx.getString(R.string.ride_action_no), noPi);

        nm.notify(notifId, b.build());
    }

    private static PendingIntent actionPi(Context ctx, int reqCode, String action, long candidateId, int notifId) {
        Intent i = new Intent(ctx, RideConfirmReceiver.class)
                .setAction(action)
                .putExtra(RideConfirmReceiver.EXTRA_CANDIDATE_ID, candidateId)
                .putExtra(RideConfirmReceiver.EXTRA_NOTIF_ID, notifId);
        return PendingIntent.getBroadcast(
                ctx, reqCode, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** 백그라운드 위치 권한이 없을 때 지오펜스 진입 안내 알림(탭 → 전경에서 감지 시작). */
    public static void showGeofenceStartPrompt(Context ctx, BuildingEntity b) {
        if (b == null || !canPostNotifications(ctx)) return;
        ensureChannels(ctx);
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        Intent open = new Intent(ctx, GeofencePromptActivity.class)
                .putExtra(GeofencePromptActivity.EXTRA_BUILDING_ID, b.id)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int notifId = 40_000 + (int) (Math.abs(b.id) % 5_000);
        PendingIntent pi = PendingIntent.getActivity(
                ctx, notifId, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        String title = ctx.getString(R.string.geofence_prompt_title, b.name);
        String text = ctx.getString(R.string.geofence_prompt_body);
        nm.notify(notifId, new NotificationCompat.Builder(ctx, CH_GEOFENCE_PROMPT)
                .setSmallIcon(R.drawable.ic_stat_collect)
                .setContentTitle(title)
                .setContentText(text)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build());
    }

    public static void cancel(Context ctx, int notifId) {
        if (notifId == 0) return;
        if (ctx.getApplicationContext() instanceof VisitTracker && notifId >= FIRST_VISIT_ID
                && !com.gilteuim.logger.data.AppDatabase.get(ctx).dao().pendingVisit(notifId).isEmpty()) return;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(notifId);
    }

    public static String buildSummaryText(Context ctx, RideCandidateEntity cand) {
        StringBuilder sb = new StringBuilder();
        if (cand.buildingName != null && !cand.buildingName.isEmpty()) {
            sb.append(cand.buildingName);
        }
        String floorPart = formatFloorMove(cand);
        if (!floorPart.isEmpty()) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(floorPart);
        }
        if (cand.lobbyName != null && !cand.lobbyName.isEmpty()) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(cand.lobbyName);
        } else if (cand.isNewLobby) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(ctx.getString(R.string.new_lobby_candidate));
        }
        if (sb.length() > 0) sb.append(" · ");
        sb.append(String.format(Locale.KOREA, "신뢰도 %d%%", (int) Math.round(cand.confidence * 100.0)));
        return sb.toString();
    }

    public static String formatFloorMove(RideCandidateEntity cand) {
        boolean hasFrom = cand.fromFloor != null && !cand.fromFloor.trim().isEmpty();
        boolean hasTo = cand.toFloor != null && !cand.toFloor.trim().isEmpty();
        if (hasFrom && hasTo) {
            return withFloorSuffix(cand.fromFloor) + " → " + withFloorSuffix(cand.toFloor);
        }
        if (hasFrom) return withFloorSuffix(cand.fromFloor) + " 출발";
        if (hasTo) return withFloorSuffix(cand.toFloor) + " 도착";
        if (cand.deltaFloors != 0) {
            return (cand.deltaFloors > 0 ? "+" : "") + cand.deltaFloors + "층 이동";
        }
        return "";
    }

    private static String withFloorSuffix(String label) {
        String s = label.trim();
        if (s.endsWith("층") || s.endsWith("F") || s.endsWith("f")) return s;
        return s + "층";
    }
}
