package com.gilteuim.logger.geofence;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 기기 재부팅 또는 앱 업데이트 후 등록된 건물 지오펜스를 자동 재등록한다. */
public class GeofenceBootReceiver extends BroadcastReceiver {
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();

    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String a = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) return;
        final Context appCtx = context.getApplicationContext();
        final PendingResult pr = goAsync();
        EXEC.execute(() -> {
            try {
                GeofenceManager.syncAll(appCtx, null);
            } finally {
                pr.finish();
            }
        });
    }
}
