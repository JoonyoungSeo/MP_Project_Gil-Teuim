package com.gilteuim.logger.ui;

import android.Manifest;
import android.content.Intent;
import android.graphics.Paint;
import android.os.Bundle;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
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
import com.gilteuim.logger.core.ProgressCalc;
import com.gilteuim.logger.core.RoutePlan;
import com.gilteuim.logger.core.SplitRole;
import com.gilteuim.logger.data.AppDao;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.data.CollectionPlaces;
import com.gilteuim.logger.data.ProgressRepo;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.progressindicator.LinearProgressIndicator;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 역 상세: 항목별 진행(휴대 방식별 분포 포함), '시설 없음' 토글, 휴대 방식 자동 추천 칩, 큰 '세션 시작' 버튼.
 * 건물·split_role 은 역에서 자동 지정되며 바꿀 수 없다(간석역은 test_external 고정).
 */
public class StationActivity extends BaseActivity {
    public static final String EXTRA_STATION = "station";
    public static final String EXTRA_PLACE_ID = "place_id";
    private static final int[] CARRY_IDS = {R.id.carry_hand_view, R.id.carry_hand_swing, R.id.carry_pocket, R.id.carry_bag};

    private long placeId;
    private AppDao dao;
    private RoutePlan.Station st;
    private ChipGroup carryGroup;
    private android.widget.LinearLayout rows;
    private LinearProgressIndicator bar;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private List<ProgressCalc.Ev> events = new ArrayList<>();
    private boolean carryTouched;
    private boolean suppressCarryListener;

    private final ActivityResultLauncher<String[]> permLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), r -> afterPermissions());

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        st = RoutePlan.byCode(getIntent().getStringExtra(EXTRA_STATION));
        dao = AppDatabase.get(this).dao();
        placeId = getIntent().getLongExtra(EXTRA_PLACE_ID, -1);
        BuildingEntity place = st == null ? selectedBuilding() : null;
        if (st == null && (place == null || needsStationCard(place))) { finish(); return; }
        setContentView(R.layout.activity_station);
        setSupportActionBar(findViewById(R.id.toolbar));
        enableUp();
        getSupportActionBar().setTitle(st != null ? st.name : place.name);
        TextView badge = findViewById(R.id.station_badge_line);
        if (st != null) {
            badge.setText(getString(R.string.station_title_fmt, st.name, st.splitRole));
            TextView hint = findViewById(R.id.station_hint);
            String h = "bupyeong_stn".equals(st.code) ? getString(R.string.station_reid_hint)
                    : "ganseok_stn".equals(st.code) ? getString(R.string.station_external_lock) : null;
            hint.setVisibility(h == null ? View.GONE : View.VISIBLE);
            if (h != null) hint.setText(h);
        } else {
            badge.setText(R.string.place_hint);
            findViewById(R.id.station_progress).setVisibility(View.GONE);
            findViewById(R.id.rows).setVisibility(View.GONE);
            ((TextView) findViewById(R.id.carry_title)).setText(R.string.carry);
        }
        bar = findViewById(R.id.station_progress);
        rows = findViewById(R.id.rows);
        carryGroup = findViewById(R.id.carry_group);
        for (int i = 0; i < CARRY_IDS.length; i++) ((Chip) findViewById(CARRY_IDS[i])).setText(Labels.carryShort(this, RoutePlan.CARRIES[i]));
        if (st == null && b == null) carryGroup.check(CARRY_IDS[0]);
        carryGroup.setOnCheckedStateChangeListener((g, ids) -> { if (!suppressCarryListener) carryTouched = true; });
        ((MaterialButton) findViewById(R.id.btn_start_big)).setOnClickListener(v -> onStartClicked());
    }

    @Override protected void onResume() {
        super.onResume();
        if (st == null) return;
        render();
        io.execute(() -> {
            List<ProgressCalc.Ev> evs = ProgressRepo.finishedEvents(dao, st.code);
            runOnUiThread(() -> { if (!isFinishing() && !isDestroyed()) { events = evs; render(); } });
        });
    }

    @Override protected void onDestroy() {
        io.shutdown();
        super.onDestroy();
    }

    private void render() {
        ProgressCalc.Result r = ProgressCalc.compute(st, events, Prefs.naKinds(this, st.code));
        bar.setProgressCompat((int) Math.round(r.overallRatio() * 100), false);
        rows.removeAllViews();
        LayoutInflater inf = LayoutInflater.from(this);
        for (int k = 0; k < RoutePlan.KINDS.length; k++) rows.addView(row(inf, r, k));

        String rec = r.recommendCarry();
        suppressCarryListener = true;
        for (int i = 0; i < CARRY_IDS.length; i++) {
            Chip chip = findViewById(CARRY_IDS[i]);
            String c = RoutePlan.CARRIES[i];
            chip.setText(Labels.carryShort(this, c) + " " + r.carryTotals()[i] + (c.equals(rec) ? getString(R.string.station_recommended_suffix) : ""));
            if (!carryTouched && c.equals(rec)) chip.setChecked(true); // 사용자가 고르기 전에는 항상 추천을 따라간다
        }
        suppressCarryListener = false;
    }

    private View row(LayoutInflater inf, ProgressCalc.Result r, int k) {
        View v = inf.inflate(R.layout.item_station_row, rows, false);
        String kind = RoutePlan.KINDS[k];
        boolean ordinary = RoutePlan.ORDINARY.equals(kind);
        String label = Labels.kind(this, kind);
        TextView title = v.findViewById(R.id.row_title);
        TextView sub = v.findViewById(R.id.row_sub);
        MaterialButton na = v.findViewById(R.id.row_na);
        if (r.isNa(k)) {
            title.setText(label + " · " + getString(R.string.item_na_suffix));
            title.setPaintFlags(title.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
            sub.setText("");
            na.setText(R.string.station_na_restore);
        } else if (r.target(k) == 0) {
            title.setText(label + " · " + getString(R.string.item_no_target));
            sub.setText("");
        } else {
            title.setText(label + " " + Labels.progress(this, ordinary, r.done[k], r.target(k)) + (r.complete(k) ? "  ✓" : ""));
            StringBuilder sb = new StringBuilder();
            boolean skew = false;
            for (int c = 0; c < RoutePlan.CARRIES.length; c++) {
                if (c > 0) sb.append(" · ");
                sb.append(Labels.carryShort(this, RoutePlan.CARRIES[c])).append(' ').append(r.byCarry[k][c]);
                if (r.carrySkewed(k, RoutePlan.CARRIES[c])) skew = true;
            }
            sub.setText((skew ? "⚠ 한 방식에 쏠림 · " : "") + sb);
        }
        na.setOnClickListener(x -> toggleNa(kind, label));
        v.setOnLongClickListener(x -> { toggleNa(kind, label); return true; });
        return v;
    }

    private void toggleNa(String kind, String label) {
        boolean now = !Prefs.isNa(this, st.code, kind);
        Prefs.setNa(this, st.code, kind, now);
        Toast.makeText(this, getString(now ? R.string.na_toggled_on : R.string.na_toggled_off, label), Toast.LENGTH_SHORT).show();
        render();
    }

    // ---- 세션 시작 (기존 수집 시작 흐름과 동일: 권한 → 위치 설정 확인 → 서비스 시작) ----
    private BuildingEntity selectedBuilding() {
        if (st != null) return dao.buildingByCode(st.code);
        BuildingEntity place = dao.building(placeId);
        return CollectionPlaces.isCustom(place) ? place : null;
    }

    private boolean needsStationCard(BuildingEntity place) {
        RoutePlan.Station required = CollectionPlaces.requiredStation(place.name);
        if (required == null) return false;
        Toast.makeText(this, getString(R.string.place_reserved, required.name), Toast.LENGTH_LONG).show();
        return true;
    }

    private void onStartClicked() {
        if (AppState.collecting) { startActivity(new Intent(this, CollectActivity.class)); return; }
        if (AppState.detecting || AppState.detectStopping) {
            Toast.makeText(this, R.string.detect_blocked_collect, Toast.LENGTH_LONG).show();
            return;
        }
        if (com.gilteuim.logger.diag.DiagState.running) {
            Toast.makeText(this, R.string.diag_running_blocked, Toast.LENGTH_LONG).show();
            return;
        }
        List<String> need = new ArrayList<>();
        for (String p : new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.POST_NOTIFICATIONS}) {
            if (!DeviceInfo.has(this, p)) need.add(p);
        }
        if (need.isEmpty()) afterPermissions(); else permLauncher.launch(need.toArray(new String[0]));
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

    private void launchSession(boolean forceReduced) {
        if (AppState.collecting) { startActivity(new Intent(this, CollectActivity.class)); return; }
        BuildingEntity bld = selectedBuilding();
        if (bld == null) {
            Toast.makeText(this, st == null ? R.string.place_missing : R.string.station_missing, Toast.LENGTH_LONG).show();
            return;
        }
        // 권한 대기 중 고급 화면에서 이름이 바뀌었을 수 있어 저장할 이름으로 다시 검사한다.
        if (st == null && needsStationCard(bld)) { finish(); return; }
        String code = st == null ? SplitRole.customCode(bld.id) : st.code;
        int checked = carryGroup.getCheckedChipId();
        String carry = RoutePlan.CARRIES[0];
        for (int i = 0; i < CARRY_IDS.length; i++) if (CARRY_IDS[i] == checked) carry = RoutePlan.CARRIES[i];
        Prefs.sp(this).edit().putLong(Prefs.K_LAST_BUILDING, bld.id).putString(Prefs.K_LAST_CARRY, carry).apply();
        Intent i = new Intent(this, CollectionService.class).setAction(CollectionService.ACTION_START)
                .putExtra(CollectionService.EXTRA_BUILDING_ID, bld.id)
                .putExtra(CollectionService.EXTRA_BUILDING_NAME, bld.name)
                .putExtra(CollectionService.EXTRA_BUILDING_CODE, code)
                .putExtra(CollectionService.EXTRA_SPLIT_ROLE, st == null ? SplitRole.defaultFor(code) : st.splitRole) // 역에서 자동 지정(간석역 test_external 고정)
                .putExtra(CollectionService.EXTRA_FLOOR, "")
                .putExtra(CollectionService.EXTRA_LOBBY, "")
                .putExtra(CollectionService.EXTRA_CARRY, carry)
                .putExtra(CollectionService.EXTRA_REDUCED, forceReduced);
        if (DeviceInfo.hasLocationPermission(this) && !forceReduced) startForegroundService(i); else startService(i);
        startActivity(new Intent(this, CollectActivity.class));
    }
}
