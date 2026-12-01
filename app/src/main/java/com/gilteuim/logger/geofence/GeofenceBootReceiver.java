package com.gilteuim.logger.geofence;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** 기기 재부팅 또는 앱 업데이트 후 등록된 건물 지오펜스를 자동 재등록한다. */
public class GeofenceBootReceiver extends BroadcastReceiver {
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();

    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String a = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) return;
        final Context appCtx = context.getApplicationContext();
        final PendingResult pr = goAsync();
        final AtomicBoolean done = new AtomicBoolean(false);
        Runnable finishOnce = () -> {
            if (done.compareAndSet(false, true)) pr.finish();
        };
        EXEC.execute(() -> {
            try {
                // 비동기 removeGeofences -> addGeofences 콜백이 끝날 때까지 브로드캐스트 수명을 유지한다.
                GeofenceManager.syncAll(appCtx, (ok, msg) -> finishOnce.run());
            } catch (Throwable t) {
                finishOnce.run();
            }
        });
    }
}
