package com.gilteuim.logger.ui;

import android.Manifest;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;

import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.AppState;
import com.gilteuim.logger.collect.DeviceInfo;
import com.gilteuim.logger.collect.Prefs;
import com.gilteuim.logger.detect.DetectionService;

import java.util.ArrayList;
import java.util.List;

/**
 * 지오펜스 진입 안내 알림 탭 전용 비공개(exported=false) 진입점.
 * 외부 앱이 exported 런처(HomeActivity)를 통해 임의로 센서·Wi-Fi 녹화를 시작하지 못하도록 분리한다.
 */
public class GeofencePromptActivity extends BaseActivity {
    public static final String EXTRA_BUILDING_ID = "prompt_detect_building_id";
    private static final String STATE_BLDG = "state_bldg_id";

    private long buildingId = -1L;

    private final ActivityResultLauncher<String[]> permLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), r -> startAndOpenHome());

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putLong(STATE_BLDG, buildingId);
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        buildingId = b != null ? b.getLong(STATE_BLDG, -1L) : getIntent().getLongExtra(EXTRA_BUILDING_ID, -1L);
        if (buildingId <= 0) {
            finish();
            return;
        }
        if (AppState.collecting || com.gilteuim.logger.diag.DiagState.running) {
            Toast.makeText(this, R.string.detect_blocked_busy, Toast.LENGTH_LONG).show();
            openHomeAndFinish();
            return;
        }
        if (AppState.detecting) {
            openHomeAndFinish();
            return;
        }
        List<String> need = new ArrayList<>();
        for (String p : new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.POST_NOTIFICATIONS}) {
            if (!DeviceInfo.has(this, p)) need.add(p);
        }
        if (need.isEmpty()) startAndOpenHome();
        else permLauncher.launch(need.toArray(new String[0]));
    }

    private void startAndOpenHome() {
        if (!AppState.detecting && !AppState.collecting && !com.gilteuim.logger.diag.DiagState.running) {
            Prefs.sp(this).edit().putLong(Prefs.K_LAST_BUILDING, buildingId).apply();
            Intent svc = new Intent(this, DetectionService.class)
                    .setAction(DetectionService.ACTION_START)
                    .putExtra(DetectionService.EXTRA_BUILDING_ID, buildingId)
                    .putExtra(DetectionService.EXTRA_TRIGGER, "geofence_prompt");
            if (DeviceInfo.hasLocationPermission(this)) startForegroundService(svc); else startService(svc);
        }
        openHomeAndFinish();
    }

    private void openHomeAndFinish() {
        startActivity(new Intent(this, HomeActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }
}
