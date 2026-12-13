package com.gilteuim.logger.ui;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.location.Location;
import android.location.LocationManager;
import android.net.Uri;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.DeviceInfo;
import com.gilteuim.logger.data.AppDao;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.data.FloorEntity;
import com.gilteuim.logger.data.LobbyEntity;
import com.gilteuim.logger.geofence.GeofenceManager;
import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.location.Priority;
import com.google.android.gms.tasks.CancellationTokenSource;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.TextInputEditText;

import java.util.Locale;

/** 건물/층/로비 사전 + 지오펜스 좌표·반경 등록/수정 다이얼로그. existing==null 이면 신규. */
public final class BuildingDialog {
    private BuildingDialog() {}

    public static void show(Activity a, BuildingEntity existing, Runnable onDone) {
        AppDao dao = AppDatabase.get(a).dao();
        View v = LayoutInflater.from(a).inflate(R.layout.dialog_building, null);
        TextInputEditText name = v.findViewById(R.id.dlg_name);
        TextInputEditText floors = v.findViewById(R.id.dlg_floors);
        TextInputEditText lobbies = v.findViewById(R.id.dlg_lobbies);
        TextInputEditText latEdit = v.findViewById(R.id.dlg_lat);
        TextInputEditText lngEdit = v.findViewById(R.id.dlg_lng);
        TextInputEditText radEdit = v.findViewById(R.id.dlg_radius);
        MaterialSwitch gfSwitch = v.findViewById(R.id.dlg_geofence_enable);

        if (existing != null) {
            name.setText(existing.name);
            StringBuilder f = new StringBuilder(), l = new StringBuilder();
            for (FloorEntity e : dao.floors(existing.id)) { if (f.length() > 0) f.append(','); f.append(e.label); }
            for (LobbyEntity e : dao.lobbies(existing.id)) { if (l.length() > 0) l.append(','); l.append(e.name); }
            floors.setText(f);
            lobbies.setText(l);
            if (existing.latitude != null) latEdit.setText(String.format(Locale.US, "%.6f", existing.latitude));
            if (existing.longitude != null) lngEdit.setText(String.format(Locale.US, "%.6f", existing.longitude));
            radEdit.setText(String.format(Locale.US, "%.0f", existing.geofenceRadiusM > 0 ? existing.geofenceRadiusM : GeofenceManager.DEFAULT_RADIUS_M));
            gfSwitch.setChecked(existing.geofenceEnabled);
        } else {
            radEdit.setText("200");
        }

        v.findViewById(R.id.dlg_btn_fill_loc).setOnClickListener(btn -> fillCurrentLocation(a, latEdit, lngEdit, gfSwitch));

        AlertDialog dialog = new AlertDialog.Builder(a).setTitle(R.string.building_dialog_title).setView(v)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.save, null)
                .create();
        dialog.setOnShowListener(di -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(btn -> {
            String n = String.valueOf(name.getText()).trim();
            if (n.isEmpty()) {
                name.setError("건물 이름을 입력하세요.");
                return;
            }
            String latStr = String.valueOf(latEdit.getText()).trim();
            String lngStr = String.valueOf(lngEdit.getText()).trim();
            Double lat = parseDoubleOrNull(latStr);
            Double lng = parseDoubleOrNull(lngStr);
            boolean hasAnyCoord = !latStr.isEmpty() || !lngStr.isEmpty();
            if (hasAnyCoord && !GeofenceManager.isValidCoordinates(lat, lng)) {
                Toast.makeText(a, "좌표 범위가 올바르지 않습니다(위도 -90~90, 경도 -180~180).", Toast.LENGTH_LONG).show();
                return;
            }
            if (gfSwitch.isChecked() && !GeofenceManager.isValidCoordinates(lat, lng)) {
                Toast.makeText(a, a.getString(R.string.enter_coords), Toast.LENGTH_LONG).show();
                return;
            }

            Double radD = parseDoubleOrNull(String.valueOf(radEdit.getText()));
            float radius = (radD != null && Double.isFinite(radD) && radD >= 50.0) ? radD.floatValue() : GeofenceManager.DEFAULT_RADIUS_M;
            boolean gfOn = gfSwitch.isChecked() && GeofenceManager.isValidCoordinates(lat, lng);

            long id;
            if (existing == null) {
                BuildingEntity e = new BuildingEntity();
                e.name = n;
                e.latitude = lat;
                e.longitude = lng;
                e.geofenceRadiusM = radius;
                e.geofenceEnabled = gfOn;
                id = dao.insertBuilding(e);
                e.id = id;
                e.code = com.gilteuim.logger.core.SplitRole.customCode(id);
                dao.updateBuilding(e);
            } else {
                existing.name = n;
                existing.latitude = lat;
                existing.longitude = lng;
                existing.geofenceRadiusM = radius;
                existing.geofenceEnabled = gfOn;
                dao.updateBuilding(existing);
                id = existing.id;
                dao.deleteFloors(id);
                dao.deleteLobbies(id);
            }
            for (String s : split(String.valueOf(floors.getText()))) {
                FloorEntity f = new FloorEntity(); f.buildingId = id; f.label = s; dao.insertFloor(f);
            }
            for (String s : split(String.valueOf(lobbies.getText()))) {
                LobbyEntity l = new LobbyEntity(); l.buildingId = id; l.floorLabel = ""; l.name = s; dao.insertLobby(l);
            }
            // 이름·층·로비만 바꾼 경우 기존 지오펜스 등록을 유지해 불필요한 INITIAL_TRIGGER_ENTER 재발화를 막는다.
            GeofenceManager.syncIfChanged(a, (ok, msg) -> a.runOnUiThread(() -> {
                if (gfOn && !"지오펜스 변경 없음".equals(msg)) Toast.makeText(a, a.getApplication() instanceof com.gilteuim.logger.detect.VisitTracker
                        ? (ok ? "자동 감지를 켰어요." : "자동 감지 설정을 확인해 주세요.") : msg, Toast.LENGTH_SHORT).show();
            }));
            dialog.dismiss();
            if (gfOn && !GeofenceManager.hasGeofencePermissions(a)) {
                showBackgroundLocationRationale(a);
            }
            onDone.run();
        }));
        dialog.show();
    }

    @SuppressLint("MissingPermission")
    private static void fillCurrentLocation(Activity a, TextInputEditText latEdit,
                                            TextInputEditText lngEdit, MaterialSwitch gfSwitch) {
        if (!DeviceInfo.hasLocationPermission(a)) {
            Toast.makeText(a, "위치 권한이 먼저 필요합니다. 홈에서 감지를 시작하거나 권한을 허용하세요.", Toast.LENGTH_LONG).show();
            return;
        }
        FusedLocationProviderClient client = LocationServices.getFusedLocationProviderClient(a);
        CancellationTokenSource cts = new CancellationTokenSource();
        client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cts.getToken())
                .addOnSuccessListener(a, loc -> {
                    if (loc != null) {
                        applyLocation(a, loc, latEdit, lngEdit, gfSwitch);
                    } else {
                        fallbackLastLocation(a, client, latEdit, lngEdit, gfSwitch);
                    }
                })
                .addOnFailureListener(a, e -> fallbackLastLocation(a, client, latEdit, lngEdit, gfSwitch));
    }

    @SuppressLint("MissingPermission")
    private static void fallbackLastLocation(Activity a, FusedLocationProviderClient client,
                                             TextInputEditText latEdit, TextInputEditText lngEdit,
                                             MaterialSwitch gfSwitch) {
        client.getLastLocation().addOnSuccessListener(a, loc -> {
            if (loc != null) {
                applyLocation(a, loc, latEdit, lngEdit, gfSwitch);
                return;
            }
            LocationManager lm = (LocationManager) a.getSystemService(Context.LOCATION_SERVICE);
            Location best = null;
            if (lm != null) {
                for (String p : lm.getProviders(true)) {
                    try {
                        Location cand = lm.getLastKnownLocation(p);
                        if (cand != null && (best == null || cand.getTime() > best.getTime())) best = cand;
                    } catch (SecurityException ignored) { }
                }
            }
            if (best != null) {
                applyLocation(a, best, latEdit, lngEdit, gfSwitch);
            } else {
                Toast.makeText(a, "현재 위치를 가져오지 못했습니다. 위도·경도를 직접 입력하거나 야외에서 다시 시도하세요.", Toast.LENGTH_LONG).show();
            }
        });
    }

    private static void applyLocation(Activity a, Location loc, TextInputEditText latEdit,
                                      TextInputEditText lngEdit, MaterialSwitch gfSwitch) {
        latEdit.setText(String.format(Locale.US, "%.6f", loc.getLatitude()));
        lngEdit.setText(String.format(Locale.US, "%.6f", loc.getLongitude()));
        gfSwitch.setChecked(true);
        Toast.makeText(a, String.format(Locale.US, "현재 위치 입력됨 (정확도 %.0fm)", loc.getAccuracy()), Toast.LENGTH_SHORT).show();
    }

    public static void showBackgroundLocationRationale(Activity a) {
        new AlertDialog.Builder(a)
                .setTitle(R.string.bg_loc_title)
                .setMessage(R.string.bg_loc_msg)
                .setPositiveButton(R.string.bg_loc_open_settings, (d, w) -> {
                    Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + a.getPackageName()));
                    a.startActivity(i);
                })
                .setNegativeButton(R.string.bg_loc_later, null)
                .show();
    }

    private static Double parseDoubleOrNull(String s) {
        if (s == null || s.trim().isEmpty()) return null;
        try { return Double.parseDouble(s.trim()); } catch (NumberFormatException e) { return null; }
    }

    static String[] split(String s) {
        if (s.trim().isEmpty()) return new String[0];
        String[] p = s.split(",");
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        for (String x : p) if (!x.trim().isEmpty()) out.add(x.trim());
        return out.toArray(new String[0]);
    }
}
