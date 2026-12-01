package com.gilteuim.logger.detect;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.AppState;
import com.gilteuim.logger.collect.DeviceInfo;
import com.gilteuim.logger.collect.Prefs;
import com.gilteuim.logger.ui.HomeActivity;

/** 지오펜스 지연(2~6분)에 대비해 알림창에서 바로 감지를 켜고 끄는 빠른 설정 타일. */
public class DetectTileService extends TileService {
    public static void requestRefresh(Context ctx) {
        try {
            requestListeningState(ctx.getApplicationContext(),
                    new ComponentName(ctx.getApplicationContext(), DetectTileService.class));
        } catch (Throwable ignored) { }
    }

    @Override public void onStartListening() {
        super.onStartListening();
        updateTile();
    }

    @Override public void onClick() {
        super.onClick();
        if (AppState.detecting) {
            startService(new Intent(this, DetectionService.class)
                    .setAction(DetectionService.ACTION_STOP)
                    .putExtra(DetectionService.EXTRA_STOP_REASON, "tile_stop"));
            updateTile();
            return;
        }
        if (AppState.collecting || com.gilteuim.logger.diag.DiagState.running
                || !DeviceInfo.hasLocationPermission(this)) {
            openHomeToStart();
            return;
        }
        long bId = Prefs.sp(this).getLong(Prefs.K_LAST_BUILDING, -1);
        Intent start = new Intent(this, DetectionService.class)
                .setAction(DetectionService.ACTION_START)
                .putExtra(DetectionService.EXTRA_BUILDING_ID, bId)
                .putExtra(DetectionService.EXTRA_TRIGGER, "tile");
        try {
            startForegroundService(start);
        } catch (Exception e) {
            openHomeToStart();
        }
        updateTile();
    }

    @SuppressWarnings("deprecation")
    private void openHomeToStart() {
        Intent i = new Intent(this, HomeActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (Build.VERSION.SDK_INT >= 34) {
            PendingIntent pi = PendingIntent.getActivity(this, 5002, i,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            startActivityAndCollapse(pi);
        } else {
            startActivityAndCollapse(i);
        }
    }

    private void updateTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        if (AppState.detecting) {
            tile.setState(Tile.STATE_ACTIVE);
            tile.setLabel(getString(R.string.tile_detect_active));
            tile.setSubtitle(AppState.detectBuildingName == null || AppState.detectBuildingName.isEmpty()
                    ? getString(R.string.detect_running_short)
                    : AppState.detectBuildingName);
        } else {
            tile.setState(Tile.STATE_INACTIVE);
            tile.setLabel(getString(R.string.tile_detect_label));
            tile.setSubtitle(getString(R.string.tile_detect_idle));
        }
        tile.updateTile();
    }
}
