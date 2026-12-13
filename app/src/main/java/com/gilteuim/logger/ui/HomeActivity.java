package com.gilteuim.logger.ui;

import android.Manifest;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;

import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.AppState;
import com.gilteuim.logger.collect.CollectionService;
import com.gilteuim.logger.collect.DeviceInfo;
import com.gilteuim.logger.collect.Prefs;
import com.gilteuim.logger.data.AppDao;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.data.FloorEntity;
import com.gilteuim.logger.data.LobbyEntity;
import com.gilteuim.logger.detect.DetectionService;
import com.gilteuim.logger.geofence.GeofenceManager;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.textfield.MaterialAutoCompleteTextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class HomeActivity extends BaseActivity {
    private static final String STATE_PENDING_DETECT_BLDG = "pending_detect_bldg";

    private AppDao dao;
    private List<BuildingEntity> buildings = new ArrayList<>();
    private MaterialAutoCompleteTextView buildingView, floorView, lobbyView;
    private ChipGroup carryGroup, splitGroup;
    private View banner;
    private TextView detectStatusText;
    private MaterialButton detectToggleBtn, facilitiesBtn;
    private BuildingEntity selected;
    private long pendingDetectBuildingId = -1L;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Runnable detectUiTicker = new Runnable() {
        @Override public void run() {
            banner.setVisibility(AppState.collecting ? View.VISIBLE : View.GONE);
            updateDetectCard();
            uiHandler.postDelayed(this, 1000);
        }
    };

    // 수집 권한 요청과 감지 권한 요청을 별도 런처로 분리해 액티비티 재생성 시에도 교차 실행되지 않게 한다.
    private final ActivityResultLauncher<String[]> collectPermLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), r -> afterPermissions());
    private final ActivityResultLauncher<String[]> detectPermLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), r -> {
                long bId = pendingDetectBuildingId > 0
                        ? pendingDetectBuildingId
                        : (selected != null ? selected.id : Prefs.sp(this).getLong(Prefs.K_LAST_BUILDING, -1L));
                pendingDetectBuildingId = -1L;
                if (bId > 0) launchDetectionNow(bId);
            });

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putLong(STATE_PENDING_DETECT_BLDG, pendingDetectBuildingId);
    }

    private static final int[] SPLIT_IDS = {R.id.split_train, R.id.split_val, R.id.split_test_internal, R.id.split_test_external, R.id.split_dev};
    private static final int[] CARRY_IDS = {R.id.carry_hand_view, R.id.carry_hand_swing, R.id.carry_pocket, R.id.carry_bag};
    private static final String[] CARRY_VALUES = {"hand_view", "hand_swing", "pocket", "bag"};

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (b != null) pendingDetectBuildingId = b.getLong(STATE_PENDING_DETECT_BLDG, -1L);
        setContentView(R.layout.activity_home);
        setSupportActionBar(findViewById(R.id.toolbar));
        dao = AppDatabase.get(this).dao();
        // 비정상 종료 세션 복구(전체 CSV 를 읽을 수 있음)는 UI 스레드 밖에서; 끝나기 전엔 목록에서 recording 으로 보이며 보호된다
        final android.content.Context appCtx = getApplicationContext();
        new Thread(() -> CollectionService.recoverAborted(appCtx), "recover-aborted").start();
        com.gilteuim.logger.data.Presets.seed(dao);

        buildingView = findViewById(R.id.building);
        floorView = findViewById(R.id.floor);
        lobbyView = findViewById(R.id.lobby);
        carryGroup = findViewById(R.id.carry_group);
        splitGroup = findViewById(R.id.split_group);
        banner = findViewById(R.id.running_banner);
        detectStatusText = findViewById(R.id.detect_status_text);
        detectToggleBtn = findViewById(R.id.btn_detect_toggle);
        facilitiesBtn = findViewById(R.id.btn_facilities);

        String lastCarry = Prefs.sp(this).getString(Prefs.K_LAST_CARRY, "hand_view");
        for (int i = 0; i < CARRY_VALUES.length; i++) if (CARRY_VALUES[i].equals(lastCarry)) carryGroup.check(CARRY_IDS[i]);

        buildingView.setOnItemClickListener((p, v, pos, id) -> selectBuilding(buildings.get(pos)));
        findViewById(R.id.btn_building).setOnClickListener(v -> BuildingDialog.show(this, selected, this::reload));
        ((MaterialButton) findViewById(R.id.btn_start)).setOnClickListener(v -> onStartClicked());
        detectToggleBtn.setOnClickListener(v -> onDetectToggleClicked());
        facilitiesBtn.setOnClickListener(v -> startActivity(new Intent(this, FacilitiesActivity.class)));
        findViewById(R.id.btn_sessions).setOnClickListener(v -> startActivity(new Intent(this, SessionsActivity.class)));
        findViewById(R.id.btn_diag).setOnClickListener(v -> startActivity(new Intent(this, DiagnosticsActivity.class)));
        findViewById(R.id.btn_settings).setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        banner.setOnClickListener(v -> startActivity(new Intent(this, CollectActivity.class)));
    }

    @Override protected void onResume() {
        super.onResume();
        banner.setVisibility(AppState.collecting ? View.VISIBLE : View.GONE);
        reload();
        updateDetectCard();
        uiHandler.removeCallbacks(detectUiTicker);
        // 화면이 보이는 동안 외부 지오펜스/타일 진입 전환도 즉시 반영되도록 1초 주기로 상태 동기화
        uiHandler.postDelayed(detectUiTicker, 1000);
        // 건물·권한 구성이 바뀐 경우에만 지오펜스 동기화(일반 onResume 에서는 기존 등록을 유지)
        GeofenceManager.syncIfChanged(this, null);
    }

    @Override protected void onPause() {
        super.onPause();
        uiHandler.removeCallbacks(detectUiTicker);
    }

    private void reload() {
        buildings = new ArrayList<>();
        for (BuildingEntity be : dao.buildings()) {
            if (!com.gilteuim.logger.core.RoutePlan.isHidden(be.code)) buildings.add(be); // 이전 프리셋은 숨김(데이터는 유지)
        }
        List<String> names = new ArrayList<>();
        for (BuildingEntity e : buildings) names.add(e.name);
        buildingView.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, names));
        long last = Prefs.sp(this).getLong(Prefs.K_LAST_BUILDING, -1);
        BuildingEntity sel = null;
        for (BuildingEntity e : buildings) {
            if (selected != null && e.id == selected.id) sel = e;
            else if (sel == null && e.id == last) sel = e;
        }
        if (sel == null && !buildings.isEmpty()) sel = buildings.get(0);
        if (sel != null) selectBuilding(sel); else { selected = null; buildingView.setText("", false); }
    }

    private void selectBuilding(BuildingEntity e) {
        // split_role 기본값은 처음 선택하거나 실제로 건물이 바뀔 때만 적용(설정 화면 갔다 와도 사용자의 선택 유지)
        boolean changed = selected == null || selected.id != e.id;
        selected = e;
        buildingView.setText(e.name, false);
        List<String> floors = new ArrayList<>();
        for (FloorEntity f : dao.floors(e.id)) floors.add(f.label);
        List<String> lobbies = new ArrayList<>();
        for (LobbyEntity l : dao.lobbies(e.id)) lobbies.add(l.name);
        if (changed) {
            String role = com.gilteuim.logger.core.SplitRole.defaultFor(codeOf(e));
            for (int i = 0; i < SPLIT_IDS.length; i++) if (com.gilteuim.logger.core.SplitRole.ALL[i].equals(role)) splitGroup.check(SPLIT_IDS[i]);
        }
        floorView.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, floors));
        lobbyView.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, lobbies));
    }

    private static String codeOf(BuildingEntity e) {
        return e.code != null ? e.code : com.gilteuim.logger.core.SplitRole.customCode(e.id);
    }

    // ---- 실시간 감지 토글 ----
    private void onDetectToggleClicked() {
        if (AppState.detecting) {
            startService(new Intent(this, DetectionService.class)
                    .setAction(DetectionService.ACTION_STOP)
                    .putExtra(DetectionService.EXTRA_STOP_REASON, "user_stop"));
            uiHandler.postDelayed(this::updateDetectCard, 400);
            return;
        }
        if (selected == null) { Toast.makeText(this, R.string.need_building, Toast.LENGTH_SHORT).show(); return; }
        requestStartDetection(selected.id);
    }

    private void requestStartDetection(long buildingId) {
        if (AppState.collecting || com.gilteuim.logger.diag.DiagState.running) {
            Toast.makeText(this, R.string.detect_blocked_busy, Toast.LENGTH_LONG).show();
            return;
        }
        List<String> need = new ArrayList<>();
        for (String p : new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.POST_NOTIFICATIONS}) {
            if (!DeviceInfo.has(this, p)) need.add(p);
        }
        if (need.isEmpty()) {
            launchDetectionNow(buildingId);
        } else {
            pendingDetectBuildingId = buildingId;
            detectPermLauncher.launch(need.toArray(new String[0]));
        }
    }

    private void launchDetectionNow(long buildingId) {
        Prefs.sp(this).edit().putLong(Prefs.K_LAST_BUILDING, buildingId).apply();
        Intent i = new Intent(this, DetectionService.class)
                .setAction(DetectionService.ACTION_START)
                .putExtra(DetectionService.EXTRA_BUILDING_ID, buildingId)
                .putExtra(DetectionService.EXTRA_START_FLOOR, floorView.getText().toString().trim())
                .putExtra(DetectionService.EXTRA_TRIGGER, "manual");
        if (DeviceInfo.hasLocationPermission(this)) startForegroundService(i); else startService(i);
        uiHandler.postDelayed(this::updateDetectCard, 400);
    }

    private void updateDetectCard() {
        int pending = dao.countAllPendingCandidates();
        facilitiesBtn.setText(pending > 0
                ? (getString(R.string.facilities) + " (" + pending + ")")
                : getString(R.string.facilities));

        if (AppState.detecting) {
            long sec = Math.max(0L, (SystemClock.elapsedRealtimeNanos() - AppState.detectStartElapsedNs) / 1_000_000_000L);
            String t = String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60);
            detectStatusText.setText(getApplication() instanceof com.gilteuim.logger.detect.VisitTracker
                    ? getString(R.string.visit_status, AppState.detectBuildingName, t, AppState.detectCandidates)
                    : getString(R.string.detect_card_running,
                    AppState.detectBuildingName, t, AppState.detectWindows,
                    AppState.detectCandidates, AppState.detectLastInferMs));
            detectToggleBtn.setText(R.string.detect_stop);
        } else {
            detectStatusText.setText(R.string.detect_card_idle);
            detectToggleBtn.setText(R.string.detect_start_now);
        }
        if (AppState.detectStatusMsg != null && !AppState.detectStatusMsg.isEmpty()) {
            Toast.makeText(this, AppState.detectStatusMsg, Toast.LENGTH_LONG).show();
            AppState.detectStatusMsg = "";
        }
        if (AppState.errorMsg != null && !AppState.errorMsg.isEmpty()) {
            Toast.makeText(this, AppState.errorMsg, Toast.LENGTH_LONG).show();
            AppState.errorMsg = null;
        }
    }

    // ---- 기존 수집 모드 시작 (변경 없음, 감지 실행 중 충돌 방지 체크만 추가) ----
    private void onStartClicked() {
        if (AppState.collecting) { startActivity(new Intent(this, CollectActivity.class)); return; }
        if (AppState.detecting || AppState.detectStopping) {
            Toast.makeText(this, R.string.detect_blocked_collect, Toast.LENGTH_LONG).show();
            return;
        }
        if (selected == null) { Toast.makeText(this, R.string.need_building, Toast.LENGTH_SHORT).show(); return; }
        if (com.gilteuim.logger.diag.DiagState.running) { // 진단과 수집은 동시에 실행하지 않는다(배터리·센서 측정 오염 방지)
            Toast.makeText(this, R.string.diag_running_blocked, Toast.LENGTH_LONG).show();
            return;
        }
        List<String> need = new ArrayList<>();
        for (String p : new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.POST_NOTIFICATIONS}) {
            if (!DeviceInfo.has(this, p)) need.add(p);
        }
        if (need.isEmpty()) afterPermissions(); else collectPermLauncher.launch(need.toArray(new String[0]));
    }

    private void afterPermissions() {
        if (AppState.detecting || AppState.detectStopping) {
            Toast.makeText(this, R.string.detect_blocked_collect, Toast.LENGTH_LONG).show();
            return;
        }
        if (com.gilteuim.logger.diag.DiagState.running) {
            Toast.makeText(this, R.string.diag_running_blocked, Toast.LENGTH_LONG).show();
            return;
        }
        if (DeviceInfo.hasLocationPermission(this) && !DeviceInfo.locationEnabled(this)) {
            new AlertDialog.Builder(this).setTitle(R.string.loc_off_title).setMessage(R.string.loc_off_msg)
                    .setPositiveButton(R.string.open_settings, (d, w) -> startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)))
                    .setNegativeButton(R.string.continue_without_wifi, (d, w) -> launchSession(true))
                    .show();
            return;
        }
        launchSession(false);
    }

    private String splitRole() {
        int c = splitGroup.getCheckedChipId();
        for (int i = 0; i < SPLIT_IDS.length; i++) if (SPLIT_IDS[i] == c) return com.gilteuim.logger.core.SplitRole.ALL[i];
        return com.gilteuim.logger.core.SplitRole.TRAIN;
    }

    private void launchSession(boolean forceReduced) {
        int checked = carryGroup.getCheckedChipId();
        String carry = "hand_view";
        for (int i = 0; i < CARRY_IDS.length; i++) if (CARRY_IDS[i] == checked) carry = CARRY_VALUES[i];
        Prefs.sp(this).edit().putLong(Prefs.K_LAST_BUILDING, selected.id).putString(Prefs.K_LAST_CARRY, carry).apply();
        Intent i = new Intent(this, CollectionService.class).setAction(CollectionService.ACTION_START)
                .putExtra(CollectionService.EXTRA_BUILDING_ID, selected.id)
                .putExtra(CollectionService.EXTRA_BUILDING_NAME, selected.name)
                .putExtra(CollectionService.EXTRA_BUILDING_CODE, codeOf(selected))
                .putExtra(CollectionService.EXTRA_SPLIT_ROLE, splitRole())
                .putExtra(CollectionService.EXTRA_FLOOR, floorView.getText().toString().trim())
                .putExtra(CollectionService.EXTRA_LOBBY, lobbyView.getText().toString().trim())
                .putExtra(CollectionService.EXTRA_CARRY, carry)
                .putExtra(CollectionService.EXTRA_REDUCED, forceReduced);
        // "Wi-Fi 없이 계속"을 고르면 위치 권한이 있어도 FGS·Wi-Fi 없이 일반 서비스 경로로 시작
        if (DeviceInfo.hasLocationPermission(this) && !forceReduced) startForegroundService(i); else startService(i);
        startActivity(new Intent(this, CollectActivity.class));
    }
}
