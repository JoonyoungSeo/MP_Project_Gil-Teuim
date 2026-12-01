package com.gilteuim.logger.ui;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.RadioGroup;
import android.widget.TextView;

import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.DeviceInfo;
import com.gilteuim.logger.collect.Prefs;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.TextInputEditText;

public class SettingsActivity extends BaseActivity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_settings);
        setSupportActionBar(findViewById(R.id.toolbar));
        enableUp();

        RadioGroup lat = findViewById(R.id.latency_group);
        lat.check(Prefs.latencyUs(this) == 0 ? R.id.lat0 : R.id.lat1s);
        lat.setOnCheckedChangeListener((g, id) ->
                Prefs.sp(this).edit().putLong(Prefs.K_LATENCY_US, id == R.id.lat0 ? 0L : 1_000_000L).apply());

        MaterialSwitch wl = findViewById(R.id.sw_wakelock);
        wl.setChecked(Prefs.wakeLock(this));
        wl.setOnCheckedChangeListener((v, c) -> Prefs.sp(this).edit().putBoolean(Prefs.K_WAKELOCK, c).apply());
        MaterialSwitch bp = findViewById(R.id.sw_beep);
        bp.setChecked(Prefs.beep(this));
        bp.setOnCheckedChangeListener((v, c) -> Prefs.sp(this).edit().putBoolean(Prefs.K_BEEP, c).apply());
        MaterialSwitch rawSw = findViewById(R.id.sw_detect_save_raw);
        rawSw.setChecked(Prefs.detectSaveRaw(this));
        rawSw.setOnCheckedChangeListener((v, c) -> Prefs.sp(this).edit().putBoolean(Prefs.K_DETECT_SAVE_RAW, c).apply());
        findViewById(R.id.btn_bg_loc_settings).setOnClickListener(v ->
                BuildingDialog.showBackgroundLocationRationale(this));

        TextInputEditText oneui = findViewById(R.id.oneui_manual);
        String auto = DeviceInfo.oneUiAuto();
        ((TextView) findViewById(R.id.oneui_auto)).setText("자동 판별: " + (auto == null ? "실패 — 아래에 직접 입력" : auto));
        oneui.setText(Prefs.sp(this).getString(Prefs.K_ONEUI, ""));
        oneui.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            public void onTextChanged(CharSequence s, int a, int b, int c) { }
            public void afterTextChanged(android.text.Editable e) {
                Prefs.sp(SettingsActivity.this).edit().putString(Prefs.K_ONEUI, e.toString().trim()).apply();
            }
        });

        findViewById(R.id.btn_battery_app).setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName()))));
        findViewById(R.id.btn_battery_opt).setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)));
    }

    @Override protected void onResume() {
        super.onResume();
        ((TextView) findViewById(R.id.battery_state)).setText("현재 절전 예외: "
                + (DeviceInfo.ignoringBatteryOptimizations(this) ? "예(제한 없음)" : "아니오"));
        ((TextView) findViewById(R.id.bg_loc_state)).setText("현재 상태: "
                + (com.gilteuim.logger.geofence.GeofenceManager.hasGeofencePermissions(this)
                ? "항상 허용됨 (지오펜스 진입 시 자동 감지 활성)"
                : "미허용 (지오펜스 대기 — 홈의 '지금 감지 시작' 또는 빠른 설정 타일로 수동 시작 가능)"));
    }
}
