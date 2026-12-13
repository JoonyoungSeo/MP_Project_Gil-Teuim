package com.gilteuim.logger.map;

import android.Manifest;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Button;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;

import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.DeviceInfo;
import com.gilteuim.logger.detect.RideNotifier;
import com.gilteuim.logger.ui.BaseActivity;

/** Each permission is optional and user initiated. Never combine background and foreground requests. */
public final class PermissionActivity extends BaseActivity {
    private final ActivityResultLauncher<String[]> ask = registerForActivityResult(
            new ActivityResultContracts.RequestMultiplePermissions(), result -> refresh());

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_map_permissions);
        findViewById(R.id.map_fine).setOnClickListener(v -> ask.launch(new String[]{
                Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}));
        findViewById(R.id.map_bg).setOnClickListener(v -> settings());
        findViewById(R.id.map_settings).setOnClickListener(v -> settings());
        findViewById(R.id.map_notifications).setOnClickListener(v -> {
            if (Build.VERSION.SDK_INT >= 33 && !RideNotifier.canPostNotifications(this)) {
                ask.launch(new String[]{Manifest.permission.POST_NOTIFICATIONS});
            } else {
                startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
            }
        });
        findViewById(R.id.map_return).setOnClickListener(v -> finish());
    }

    private void settings() {
        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
    }

    @Override protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        boolean fine = DeviceInfo.hasLocationPermission(this);
        boolean bg = DeviceInfo.hasBackgroundLocationPermission(this);
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = manager.getNotificationChannel(RideNotifier.CH_RIDE_CONFIRM);
        boolean notifications = manager.areNotificationsEnabled() && RideNotifier.canPostNotifications(this)
                && (channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE);
        button(R.id.map_fine, fine, true, "위치 권한 확인");
        button(R.id.map_bg, bg && fine, fine, fine ? "설정에서 항상 허용" : "먼저 정확한 위치를 허용하세요");
        button(R.id.map_notifications, notifications, true, "알림 권한 확인");
    }

    private void button(int id, boolean granted, boolean enabled, String prompt) {
        Button button = findViewById(id);
        button.setEnabled(enabled && !granted);
        button.setText(granted ? "허용됨" : prompt);
    }
}
