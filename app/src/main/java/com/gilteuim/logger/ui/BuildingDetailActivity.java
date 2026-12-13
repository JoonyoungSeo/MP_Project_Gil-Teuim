package com.gilteuim.logger.ui;

import android.Manifest;
import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;

import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.AppState;
import com.gilteuim.logger.collect.DeviceInfo;
import com.gilteuim.logger.core.TimeConv;
import com.gilteuim.logger.data.AppDao;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.data.FacilityEntity;
import com.gilteuim.logger.data.RideCandidateEntity;
import com.gilteuim.logger.detect.DetectionService;
import com.gilteuim.logger.detect.FacilityManager;
import com.gilteuim.logger.detect.RideNotifier;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 건물 상세 시설 기록 화면:
 * - 확인된 엘리베이터 N대 · 에스컬레이터 M대 집계 (미확정 후보는 별도 섹션)
 * - 층별·로비별 시설 목록, 확인 횟수·마지막 이용 시각
 * - 시설 이름/위치 변경, 병합, 삭제
 */
public class BuildingDetailActivity extends BaseActivity {
    public static final String EXTRA_BUILDING_ID = "building_id";

    private AppDao dao;
    private long buildingId;
    private BuildingEntity building;
    private TextView countsView, geofenceView, pendingLabel, emptyView;
    private MaterialButton detectBtn;
    private LinearLayout pendingContainer, facilitiesContainer;
    private final android.os.Handler uiHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable statusTicker = new Runnable() {
        @Override public void run() {
            updateDetectButton();
            uiHandler.postDelayed(this, 1000);
        }
    };

    private final ActivityResultLauncher<String[]> permLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), r -> launchDetection());

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_building_detail);
        setSupportActionBar(findViewById(R.id.toolbar));
        enableUp();

        dao = AppDatabase.get(this).dao();
        buildingId = getIntent().getLongExtra(EXTRA_BUILDING_ID, -1);
        countsView = findViewById(R.id.detail_counts);
        geofenceView = findViewById(R.id.detail_geofence);
        pendingLabel = findViewById(R.id.lbl_pending_section);
        emptyView = findViewById(R.id.empty_facilities);
        detectBtn = findViewById(R.id.btn_detail_detect);
        pendingContainer = findViewById(R.id.container_pending);
        facilitiesContainer = findViewById(R.id.container_facilities);

        findViewById(R.id.btn_detail_edit_bldg).setOnClickListener(v -> {
            if (building != null) BuildingDialog.show(this, building, this::reload);
        });
        detectBtn.setOnClickListener(v -> onToggleDetect());
    }

    @Override protected void onResume() {
        super.onResume();
        reload();
        uiHandler.removeCallbacks(statusTicker);
        uiHandler.postDelayed(statusTicker, 1000);
    }

    @Override protected void onPause() {
        super.onPause();
        uiHandler.removeCallbacks(statusTicker);
    }

    private void reload() {
        building = dao.building(buildingId);
        if (building == null) { finish(); return; }
        if (getSupportActionBar() != null) getSupportActionBar().setTitle(building.name);

        int evCount = dao.countFacilities(buildingId, "elevator");
        int esCount = dao.countFacilities(buildingId, "escalator");
        countsView.setText(getString(R.string.facility_counts_fmt, evCount, esCount));

        boolean validCoords = com.gilteuim.logger.geofence.GeofenceManager.isValidCoordinates(building.latitude, building.longitude);
        boolean gfPerm = com.gilteuim.logger.geofence.GeofenceManager.hasGeofencePermissions(this);
        if (getApplication() instanceof com.gilteuim.logger.detect.VisitTracker) {
            geofenceView.setText(building.geofenceEnabled && validCoords
                    ? (gfPerm ? getString(R.string.visit_radius, building.geofenceRadiusM) : getString(R.string.auto_paused))
                    : getString(R.string.auto_off));
        } else if (building.geofenceEnabled && validCoords && gfPerm) {
            geofenceView.setText(String.format(Locale.US,
                    getString(R.string.area_registered),
                    building.geofenceRadiusM, building.latitude, building.longitude, building.hpaPerFloor));
        } else if (building.geofenceEnabled && validCoords) {
            geofenceView.setText(String.format(Locale.US,
                    getString(R.string.area_paused),
                    building.hpaPerFloor));
        } else {
            geofenceView.setText(String.format(Locale.US,
                    getString(R.string.area_off), building.hpaPerFloor));
        }

        updateDetectButton();

        renderPending();
        renderFacilities();
    }

    private void updateDetectButton() {
        if (AppState.detecting && AppState.detectBuildingId == buildingId) {
            detectBtn.setEnabled(true);
            detectBtn.setText(R.string.detect_stop);
        } else if (AppState.detecting || AppState.detectStopping) {
            detectBtn.setEnabled(false);
            String activeName = AppState.detectBuildingName == null || AppState.detectBuildingName.isEmpty()
                    ? "다른 건물" : AppState.detectBuildingName;
            detectBtn.setText("감지 중: " + activeName);
        } else {
            detectBtn.setEnabled(true);
            detectBtn.setText(R.string.detect_start_now);
        }
    }

    private void renderPending() {
        pendingContainer.removeAllViews();
        List<RideCandidateEntity> pending = dao.pendingCandidatesForBuilding(buildingId);
        if (pending.isEmpty()) {
            pendingLabel.setVisibility(View.GONE);
            return;
        }
        pendingLabel.setVisibility(View.VISIBLE);
        pendingLabel.setText(getString(R.string.pending_section_title) + " (" + pending.size() + ")");
        LayoutInflater inf = LayoutInflater.from(this);
        for (RideCandidateEntity c : pending) {
            View card = inf.inflate(R.layout.item_pending_candidate, pendingContainer, false);
            boolean isEv = "elevator".equals(c.predictedKind);
            String title = (isEv ? "엘리베이터?" : "에스컬레이터?") + " · " + shortKst(c.detectedWallMs);
            ((TextView) card.findViewById(R.id.cand_title)).setText(title);
            ((TextView) card.findViewById(R.id.cand_detail)).setText(RideNotifier.buildSummaryText(this, c));

            card.findViewById(R.id.btn_cand_yes).setOnClickListener(v -> {
                FacilityEntity fac = FacilityManager.confirmCandidate(this, c.id, c.predictedKind, c.fromFloor, c.toFloor, c.lobbyName, null);
                RideNotifier.cancel(this, c.notificationId);
                if (fac == null) {
                    Toast.makeText(this, getString(R.string.handled_ride), Toast.LENGTH_SHORT).show();
                } else {
                    refreshDetectorIfRunning();
                }
                reload();
            });
            card.findViewById(R.id.btn_cand_edit).setOnClickListener(v ->
                    startActivity(new Intent(this, RideConfirmActivity.class)
                            .putExtra(RideConfirmActivity.EXTRA_CANDIDATE_ID, c.id)));
            card.findViewById(R.id.btn_cand_no).setOnClickListener(v -> {
                boolean ok = FacilityManager.rejectCandidate(this, c.id);
                RideNotifier.cancel(this, c.notificationId);
                if (!ok) Toast.makeText(this, getString(R.string.handled_ride), Toast.LENGTH_SHORT).show();
                reload();
            });
            pendingContainer.addView(card);
        }
    }

    private void renderFacilities() {
        facilitiesContainer.removeAllViews();
        List<FacilityEntity> facs = dao.facilitiesForBuilding(buildingId);
        emptyView.setVisibility(facs.isEmpty() ? View.VISIBLE : View.GONE);
        LayoutInflater inf = LayoutInflater.from(this);
        for (FacilityEntity f : facs) {
            View card = inf.inflate(R.layout.item_facility, facilitiesContainer, false);
            boolean isEv = "elevator".equals(f.kind);
            ((TextView) card.findViewById(R.id.fac_title)).setText(f.name);
            ((TextView) card.findViewById(R.id.fac_kind_badge)).setText(isEv ? "엘리베이터" : "에스컬레이터");

            StringBuilder loc = new StringBuilder();
            if (f.floorLabel != null && !f.floorLabel.isEmpty()) loc.append(f.floorLabel).append("층");
            if (f.lobbyName != null && !f.lobbyName.isEmpty()) {
                if (loc.length() > 0) loc.append(" · ");
                loc.append(f.lobbyName);
            }
            if (f.floorsServedCsv != null && !f.floorsServedCsv.isEmpty()) {
                if (loc.length() > 0) loc.append(" · ");
                loc.append("운행층: ").append(f.floorsServedCsv);
            }
            ((TextView) card.findViewById(R.id.fac_location)).setText(loc.length() == 0 ? "위치 미지정" : loc.toString());
            ((TextView) card.findViewById(R.id.fac_stats)).setText(
                    "확인 " + f.confirmCount + "회 · 마지막 이용: " + shortKst(f.lastUsedWallMs));

            card.findViewById(R.id.btn_fac_rename).setOnClickListener(v -> showRenameDialog(f));
            card.findViewById(R.id.btn_fac_merge).setOnClickListener(v -> showMergeDialog(f, facs));
            card.findViewById(R.id.btn_fac_delete).setOnClickListener(v -> showDeleteDialog(f));
            facilitiesContainer.addView(card);
        }
    }

    private void showRenameDialog(FacilityEntity f) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);

        TextInputEditText nameIn = addField(box, "시설 이름", f.name);
        TextInputEditText floorIn = addField(box, "기준 층 (예: 1, B1)", f.floorLabel);
        TextInputEditText lobbyIn = addField(box, "로비/승강장 이름", f.lobbyName);

        new AlertDialog.Builder(this)
                .setTitle(R.string.facility_rename)
                .setView(box)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.save, (d, w) -> {
                    FacilityManager.renameFacility(AppDatabase.get(this), f.id,
                            String.valueOf(nameIn.getText()),
                            String.valueOf(floorIn.getText()),
                            String.valueOf(lobbyIn.getText()));
                    refreshDetectorIfRunning();
                    reload();
                })
                .show();
    }

    private TextInputEditText addField(LinearLayout parent, String hint, String value) {
        TextInputLayout til = new TextInputLayout(this);
        til.setHint(hint);
        TextInputEditText et = new TextInputEditText(til.getContext());
        et.setText(value == null ? "" : value);
        til.addView(et);
        parent.addView(til);
        return et;
    }

    private void showMergeDialog(FacilityEntity source, List<FacilityEntity> all) {
        List<FacilityEntity> targets = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (FacilityEntity other : all) {
            if (other.id == source.id) continue;
            if (!source.kind.equals(other.kind)) continue;
            targets.add(other);
            labels.add(other.name + " (" + other.floorLabel + " · " + other.lobbyName + ", 확인 " + other.confirmCount + "회)");
        }
        if (targets.isEmpty()) {
            Toast.makeText(this, "병합할 같은 수단의 다른 시설이 없습니다.", Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("'" + source.name + "' 을(를) 어느 시설로 병합할까요?")
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    FacilityEntity target = targets.get(which);
                    FacilityManager.mergeFacilities(AppDatabase.get(this), target.id, source.id);
                    refreshDetectorIfRunning();
                    Toast.makeText(this, "'" + target.name + "' 으로 병합되었습니다.", Toast.LENGTH_SHORT).show();
                    reload();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void showDeleteDialog(FacilityEntity f) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.facility_delete)
                .setMessage("'" + f.name + "' 시설 기록과 연결된 로비 지문을 삭제할까요?")
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.delete, (d, w) -> {
                    FacilityManager.deleteFacility(AppDatabase.get(this), f.id);
                    refreshDetectorIfRunning();
                    reload();
                })
                .show();
    }

    private void onToggleDetect() {
        if (AppState.detecting && AppState.detectBuildingId == buildingId) {
            startService(new Intent(this, DetectionService.class)
                    .setAction(DetectionService.ACTION_STOP)
                    .putExtra(DetectionService.EXTRA_STOP_REASON, "user_stop"));
            detectBtn.postDelayed(this::reload, 400);
            return;
        }
        if (AppState.detecting && AppState.detectBuildingId != buildingId) {
            String activeName = AppState.detectBuildingName == null || AppState.detectBuildingName.isEmpty()
                    ? "다른 건물" : AppState.detectBuildingName;
            Toast.makeText(this, activeName + "에서 이미 감지가 실행 중입니다. 먼저 중지하세요.", Toast.LENGTH_LONG).show();
            updateDetectButton();
            return;
        }
        if (AppState.collecting || com.gilteuim.logger.diag.DiagState.running) {
            Toast.makeText(this, R.string.detect_blocked_busy, Toast.LENGTH_LONG).show();
            return;
        }
        List<String> need = new ArrayList<>();
        for (String p : new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.POST_NOTIFICATIONS}) {
            if (!DeviceInfo.has(this, p)) need.add(p);
        }
        if (need.isEmpty()) launchDetection(); else permLauncher.launch(need.toArray(new String[0]));
    }

    private void launchDetection() {
        Intent i = new Intent(this, DetectionService.class)
                .setAction(DetectionService.ACTION_START)
                .putExtra(DetectionService.EXTRA_BUILDING_ID, buildingId)
                .putExtra(DetectionService.EXTRA_TRIGGER, "manual");
        if (DeviceInfo.hasLocationPermission(this)) startForegroundService(i); else startService(i);
        detectBtn.postDelayed(this::reload, 400);
    }

    private void refreshDetectorIfRunning() {
        if (AppState.detecting && AppState.detectBuildingId == buildingId) {
            startService(new Intent(this, DetectionService.class)
                    .setAction(DetectionService.ACTION_REFRESH_TEMPLATES));
        }
    }

    private static String shortKst(long wallMs) {
        if (wallMs <= 0) return "-";
        String kst = TimeConv.kst(wallMs); // e.g. 2026-12-01T10:20:30.000+09:00
        return kst.length() >= 16 ? kst.substring(5, 16).replace('T', ' ') : kst;
    }
}
