package com.gilteuim.logger.ui;

import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.AppState;
import com.gilteuim.logger.collect.CollectionService;
import com.gilteuim.logger.collect.Prefs;
import com.gilteuim.logger.core.ProgressCalc;
import com.gilteuim.logger.core.RoutePlan;
import com.gilteuim.logger.data.AppDao;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.data.CollectionPlaces;
import com.gilteuim.logger.data.Presets;
import com.gilteuim.logger.data.ProgressRepo;
import com.gilteuim.logger.geofence.GeofenceManager;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 홈 = 오늘의 수집 체크리스트. 4개 역 카드마다 항목별 진행(예: 엘리베이터 3/10)과 진행 막대를 보여 주고,
 * 카드를 누르면 역 화면(StationActivity)으로 간다. 항목을 길게 누르면 '시설 없음'(목표에서 제외) 토글.
 * 기존 홈(건물 사전·감지)은 메뉴의 '고급'으로 보존된다.
 */
public class ChecklistHomeActivity extends BaseActivity {
    private AppDao dao;
    private View banner;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    /** 종료된 세션 이벤트(역별). 백그라운드에서 읽어 두고 '시설 없음' 토글 때는 이것만 다시 집계한다. */
    private final Map<String, List<ProgressCalc.Ev>> finished = new HashMap<>();
    private final Map<String, View> cardViews = new HashMap<>();
    private boolean loaded;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_checklist_home);
        setSupportActionBar(findViewById(R.id.toolbar));
        dao = AppDatabase.get(this).dao();
        // 비정상 종료 세션 복구(전체 CSV 를 읽을 수 있음)는 UI 스레드 밖에서
        final android.content.Context appCtx = getApplicationContext();
        new Thread(() -> CollectionService.recoverAborted(appCtx), "recover-aborted").start();
        Presets.seed(dao);

        banner = findViewById(R.id.running_banner);
        banner.setOnClickListener(v -> startActivity(new Intent(this, CollectActivity.class)));
        findViewById(R.id.btn_add_place).setOnClickListener(this::addPlace);
        LinearLayout host = findViewById(R.id.cards);
        LayoutInflater inf = LayoutInflater.from(this);
        for (RoutePlan.Station st : RoutePlan.STATIONS) {
            View card = inf.inflate(R.layout.item_station_card, host, false);
            card.setOnClickListener(v -> openStation(st.code));
            host.addView(card);
            cardViews.put(st.code, card);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        banner.setVisibility(AppState.collecting ? View.VISIBLE : View.GONE);
        for (RoutePlan.Station st : RoutePlan.STATIONS) render(st); // 캐시(없으면 빈 상태)로 즉시 그리고
        renderPlaces();
        loadFinished();
        GeofenceManager.syncIfChanged(this, null);
    }

    @Override protected void onDestroy() {
        io.shutdown();
        super.onDestroy();
    }

    private void renderPlaces() {
        LinearLayout host = findViewById(R.id.places);
        host.removeAllViews();
        List<BuildingEntity> places = dao.buildings();
        // 새로 추가한 장소가 항상 추가 버튼 바로 위에 나타나도록 등록 순서로 표시한다.
        places.sort(java.util.Comparator.comparingLong(b -> b.id));
        for (BuildingEntity b : places) {
            if (!CollectionPlaces.isCustom(b)) continue;
            View card = getLayoutInflater().inflate(R.layout.item_collection_place, host, false);
            ((TextView) card.findViewById(R.id.place_title)).setText(b.name);
            RoutePlan.Station required = CollectionPlaces.requiredStation(b.name);
            if (required != null) {
                ((TextView) card.findViewById(R.id.place_role)).setText(getString(R.string.place_use_card, required.name));
            }
            card.setOnClickListener(v -> {
                if (AppState.collecting) {
                    startActivity(new Intent(this, CollectActivity.class));
                    return;
                }
                if (required != null) {
                    Toast.makeText(this, getString(R.string.place_reserved, required.name), Toast.LENGTH_LONG).show();
                    openStation(required.code);
                    return;
                }
                startActivity(new Intent(this, StationActivity.class).putExtra(StationActivity.EXTRA_PLACE_ID, b.id));
            });
            host.addView(card);
        }
        findViewById(R.id.places_title).setVisibility(host.getChildCount() == 0 ? View.GONE : View.VISIBLE);
    }

    private void addPlace(View button) {
        button.setEnabled(false);
        View form = getLayoutInflater().inflate(R.layout.dialog_collection_place, null);
        TextInputLayout field = form.findViewById(R.id.place_field);
        TextInputEditText name = form.findViewById(R.id.place_name);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(R.string.place_dialog).setView(form)
                .setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.save, null).create();
        dialog.setOnDismissListener(d -> button.setEnabled(true));
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(save -> {
            String input = CollectionPlaces.clean(String.valueOf(name.getText()));
            if (input.isEmpty()) {
                field.setError(getString(R.string.place_empty));
                return;
            }
            RoutePlan.Station required = CollectionPlaces.requiredStation(input);
            if (required != null) {
                field.setError(getString(R.string.place_reserved, required.name));
                return;
            }
            if (CollectionPlaces.add(AppDatabase.get(this), input) == null) {
                field.setError(getString(R.string.place_duplicate));
                return;
            }
            save.setEnabled(false);
            dialog.dismiss();
            renderPlaces();
            ScrollView scroll = findViewById(R.id.checklist_scroll);
            scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        }));
        name.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            return true;
        });
        name.requestFocus();
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        dialog.show();
    }

    private void loadFinished() {
        io.execute(() -> {
            Map<String, List<ProgressCalc.Ev>> m = new HashMap<>();
            for (RoutePlan.Station st : RoutePlan.STATIONS) m.put(st.code, ProgressRepo.finishedEvents(dao, st.code));
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                finished.clear();
                finished.putAll(m);
                loaded = true;
                for (RoutePlan.Station st : RoutePlan.STATIONS) render(st);
            });
        });
    }

    private void openStation(String code) {
        if (AppState.collecting) { startActivity(new Intent(this, CollectActivity.class)); return; }
        startActivity(new Intent(this, StationActivity.class).putExtra(StationActivity.EXTRA_STATION, code));
    }

    private void render(RoutePlan.Station st) {
        View card = cardViews.get(st.code);
        List<ProgressCalc.Ev> evs = finished.containsKey(st.code) ? finished.get(st.code) : new ArrayList<>();
        ProgressCalc.Result r = ProgressCalc.compute(st, evs, Prefs.naKinds(this, st.code));
        ((TextView) card.findViewById(R.id.station_name)).setText(st.name);
        TextView badge = card.findViewById(R.id.station_badge);
        badge.setText(Labels.splitBadge(st.splitRole));
        badge.setBackgroundColor(MaterialColors.getColor(card, com.google.android.material.R.attr.colorSecondaryContainer));
        boolean complete = loaded && r.allComplete();
        ((TextView) card.findViewById(R.id.station_done)).setText(complete ? getString(R.string.station_done_mark) : "");
        LinearProgressIndicator bar = card.findViewById(R.id.station_progress);
        bar.setProgressCompat((int) Math.round(r.overallRatio() * 100), false);
        ChipGroup items = card.findViewById(R.id.station_items);
        items.removeAllViews();
        for (int k = 0; k < RoutePlan.KINDS.length; k++) items.addView(itemChip(st, r, k));
        // 휴대 방식 합계 + 다음에 권하는 휴대 방식
        int[] t = r.carryTotals();
        StringBuilder sb = new StringBuilder();
        for (int c = 0; c < RoutePlan.CARRIES.length; c++) {
            if (c > 0) sb.append(" · ");
            sb.append(Labels.carryShort(this, RoutePlan.CARRIES[c])).append(' ').append(t[c]);
        }
        String line = getString(R.string.carry_line_fmt, sb.toString());
        if (!complete) line += "  ·  " + getString(R.string.carry_next_fmt, Labels.carryShort(this, r.recommendCarry()));
        ((TextView) card.findViewById(R.id.station_carry_line)).setText(line);
        TextView hint = card.findViewById(R.id.station_hint);
        String h = hintFor(st);
        hint.setVisibility(h == null ? View.GONE : View.VISIBLE);
        if (h != null) hint.setText(h);
    }

    private String hintFor(RoutePlan.Station st) {
        if ("bupyeong_stn".equals(st.code)) return getString(R.string.station_reid_hint);
        if ("ganseok_stn".equals(st.code)) return getString(R.string.station_external_lock);
        return null;
    }

    private Chip itemChip(RoutePlan.Station st, ProgressCalc.Result r, int k) {
        String kind = RoutePlan.KINDS[k];
        boolean ordinary = RoutePlan.ORDINARY.equals(kind);
        Chip chip = new Chip(this);
        chip.setCheckable(false);
        String label = Labels.kind(this, kind);
        if (r.isNa(k)) {
            chip.setText(label + " " + getString(R.string.item_na_suffix));
            chip.setPaintFlags(chip.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
            chip.setAlpha(0.55f);
        } else if (r.target(k) == 0) {
            chip.setText(label + " —");
            chip.setAlpha(0.55f);
        } else {
            chip.setText(label + " " + Labels.progress(this, ordinary, r.done[k], r.target(k)));
            if (r.complete(k)) {
                chip.setChipIconResource(R.drawable.ic_check_small);
                chip.setChipIconVisible(true);
                chip.setChipBackgroundColor(ColorStateList.valueOf(
                        MaterialColors.getColor(chip, com.google.android.material.R.attr.colorPrimaryContainer)));
            }
        }
        chip.setOnClickListener(v -> openStation(st.code));
        chip.setOnLongClickListener(v -> {
            boolean now = !Prefs.isNa(this, st.code, kind);
            Prefs.setNa(this, st.code, kind, now);
            Toast.makeText(this, getString(now ? R.string.na_toggled_on : R.string.na_toggled_off, label), Toast.LENGTH_SHORT).show();
            render(st);
            return true;
        });
        return chip;
    }

    @Override public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.menu_checklist_home, menu);
        return true;
    }

    @Override public boolean onOptionsItemSelected(MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.menu_sessions) startActivity(new Intent(this, SessionsActivity.class));
        else if (id == R.id.menu_diag) startActivity(new Intent(this, DiagnosticsActivity.class));
        else if (id == R.id.menu_settings) startActivity(new Intent(this, SettingsActivity.class));
        else if (id == R.id.menu_advanced) startActivity(new Intent(this, HomeActivity.class));
        else return super.onOptionsItemSelected(item);
        return true;
    }
}
