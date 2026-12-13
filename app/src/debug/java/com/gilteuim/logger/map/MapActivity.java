package com.gilteuim.logger.map;

import static com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_COLLAPSED;
import static com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED;
import static com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_HALF_EXPANDED;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.room.InvalidationTracker;

import com.gilteuim.logger.BuildConfig;
import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.AppState;
import com.gilteuim.logger.collect.CollectionService;
import com.gilteuim.logger.collect.DeviceInfo;
import com.gilteuim.logger.collect.Prefs;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.detect.DetectionService;
import com.gilteuim.logger.detect.ModelLoader;
import com.gilteuim.logger.diag.DiagState;
import com.gilteuim.logger.geofence.GeofenceManager;
import com.gilteuim.logger.map.BuildingMap.Pin;
import com.gilteuim.logger.map.BuildingMap.Position;
import com.gilteuim.logger.map.MapState.Place;
import com.gilteuim.logger.map.MapState.Status;
import com.gilteuim.logger.ui.BaseActivity;
import com.gilteuim.logger.ui.ChecklistHomeActivity;
import com.gilteuim.logger.ui.FacilitiesActivity;
import com.gilteuim.logger.ui.HomeActivity;
import com.gilteuim.logger.ui.RideConfirmActivity;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.location.Priority;
import com.google.android.gms.tasks.CancellationTokenSource;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.slider.Slider;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MapActivity extends BaseActivity implements BuildingMap.Listener {
    private static final Position INITIAL = MapState.STATIONS.get("bupyeong_stn");
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final InvalidationTracker.Observer changes = new InvalidationTracker.Observer(
            "facility", "ride_candidate", "building") {
        @Override public void onInvalidated(@NonNull Set<String> tables) {
            runOnUiThread(() -> { if (visible) reload(); });
        }
    };
    private MapRepository repository;
    private MapRepository.Snapshot snapshot;
    private BuildingMap map;
    private MapCard card;
    private BottomSheetBehavior<View> behavior;
    private View canvas, top, sheet, locate, credit, scroll;
    private TextView status;
    private EditText query, name;
    private ChipGroup filters;
    private Slider slider;
    private MaterialSwitch auto;
    private long selected = -1, candidate = -1, editingId = -1;
    private long active = -1;
    private Position draft;
    private float originalRadius;
    private boolean radiusEdited;
    private boolean visible, registered, focusSelection, reset, saving, stopping, foreground;
    private int generation, syncGeneration;
    private CancellationTokenSource location;
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (!visible) return;
            long current = AppState.detecting ? AppState.detectBuildingId : -1;
            boolean monitoring = GeofenceManager.isMonitoringActive();
            if (registered != monitoring || active != current || stopping != AppState.detectStopping
                    || foreground != AppState.detectForegroundStarted) {
                registered = monitoring;
                foreground = AppState.detectForegroundStarted;
                active = current;
                stopping = AppState.detectStopping;
                render();
            }
            canvas.postDelayed(this, 1000);
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_map);
        repository = new MapRepository(AppDatabase.get(this));
        canvas = findViewById(R.id.map_canvas);
        top = findViewById(R.id.map_top);
        sheet = findViewById(R.id.map_sheet);
        locate = findViewById(R.id.map_locate);
        credit = findViewById(R.id.map_credit);
        scroll = findViewById(R.id.map_scroll);
        status = findViewById(R.id.map_status);
        query = findViewById(R.id.map_query);
        filters = findViewById(R.id.map_filter);
        name = findViewById(R.id.map_name);
        slider = findViewById(R.id.map_slider);
        auto = findViewById(R.id.map_auto);
        card = new MapCard(this);
        map = BuildConfig.USE_GOOGLE_MAPS
                ? new GoogleBuildingMap(findViewById(R.id.map_canvas), this)
                : new OsmBuildingMap(findViewById(R.id.map_canvas), this);
        if (BuildConfig.USE_GOOGLE_MAPS) ((TextView) credit).setText(R.string.station_credit);
        bindSheet();
        bindControls();
        if (state == null) {
            map.focus(INITIAL, 15, 0);
            open(getIntent());
            focusSelection = true;
        } else {
            selected = state.getLong("selected");
            candidate = state.getLong("candidate");
            map.focus(new Position(state.getDouble("lat"), state.getDouble("lon")), state.getDouble("zoom"), 0);
            if (state.containsKey("draftLat")) {
                draft = new Position(state.getDouble("draftLat"), state.getDouble("draftLon"));
                editingId = state.getLong("editingId");
                originalRadius = state.getFloat("originalRadius");
                radiusEdited = state.getBoolean("radiusEdited");
            }
        }
        android.content.Context app = getApplicationContext();
        new Thread(() -> CollectionService.recoverAborted(app), "map-recovery").start();
        io.execute(() -> {
            repository.seed();
            try {
                boolean dummy = ModelLoader.load(app).isDummyModel;
                runOnUiThread(() -> findViewById(R.id.map_trial).setVisibility(dummy ? View.VISIBLE : View.GONE));
            } catch (Exception e) {
                runOnUiThread(() -> findViewById(R.id.map_trial).setVisibility(View.VISIBLE));
            }
        });
    }

    private void bindSheet() {
        behavior = BottomSheetBehavior.from(sheet);
        behavior.addBottomSheetCallback(new BottomSheetBehavior.BottomSheetCallback() {
            @Override public void onStateChanged(@NonNull View v, int state) {
                positionButtons();
                if (state == STATE_HALF_EXPANDED || state == STATE_COLLAPSED) map.settled();
            }
            @Override public void onSlide(@NonNull View v, float offset) { positionButtons(); }
        });
        // CoordinatorLayout offsets the sheet after the child's own layout callback.
        sheet.getViewTreeObserver().addOnGlobalLayoutListener(this::positionButtons);
        findViewById(R.id.map_title).setOnClickListener(v -> behavior.setState(switch (behavior.getState()) {
            case STATE_COLLAPSED -> STATE_HALF_EXPANDED;
            case STATE_HALF_EXPANDED -> STATE_EXPANDED;
            default -> STATE_COLLAPSED;
        }));
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (draft != null) cancelEdit();
                else if (selected > 0 || behavior.getState() != STATE_COLLAPSED) showList();
                else finish();
            }
        });
    }

    private void positionButtons() {
        map.viewport(draft == null ? top.getHeight() : 0, Math.max(0, canvas.getHeight() - sheet.getTop()));
        credit.setY(Math.max(0, sheet.getTop() - credit.getHeight() - dp(BuildConfig.USE_GOOGLE_MAPS ? 36 : 6)));
        locate.setY(sheet.getTop() - locate.getHeight() - dp(10));
        locate.setVisibility(draft == null && locate.getY() > top.getBottom() ? View.VISIBLE : View.INVISIBLE);
    }

    private void bindControls() {
        credit.setOnClickListener(v -> startActivity(new Intent(Intent.ACTION_VIEW,
                Uri.parse("https://www.openstreetmap.org/copyright"))));
        locate.setOnClickListener(v -> locate());
        status.setOnClickListener(v -> permissions());
        findViewById(R.id.map_menu).setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("길트임").setItems(new String[]{"시설 기록과 탑승 확인", "권한 설정", "수집 체크리스트", "고급 설정과 수집"},
                        (dialog, which) -> startActivity(new Intent(this, switch (which) {
                            case 0 -> FacilitiesActivity.class;
                            case 1 -> PermissionActivity.class;
                            case 2 -> ChecklistHomeActivity.class;
                            default -> HomeActivity.class;
                        }))).show());
        query.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { if (query.hasFocus()) filterChanged(); }
        });
        query.setOnEditorActionListener((v, action, event) -> {
            hideKeyboard();
            filterChanged();
            return true;
        });
        filters.setOnCheckedStateChangeListener((group, ids) -> filterChanged());
        slider.setLabelFormatter(value -> Math.round(value) + " m");
        slider.addOnChangeListener((s, value, user) -> {
            if (user) radiusEdited = true;
            preview();
        });
        findViewById(R.id.map_save).setOnClickListener(v -> save());
    }

    private void filterChanged() {
        if (reset || draft != null || snapshot == null) return;
        cancelLocation();
        selected = candidate = -1;
        focusSelection = false;
        scroll.scrollTo(0, 0);
        behavior.setState(STATE_HALF_EXPANDED);
        render();
    }

    private void clearFilter() {
        reset = true;
        query.setText("");
        filters.check(R.id.map_all);
        reset = false;
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent.hasExtra(DetectionService.EXTRA_BUILDING_ID)) {
            cancelLocation();
            hideKeyboard();
            open(intent);
            if (visible) reload();
        }
    }

    private void open(Intent intent) {
        draft = null;
        clearFilter();
        selected = intent.getLongExtra(DetectionService.EXTRA_BUILDING_ID, -1);
        candidate = intent.getLongExtra(RideConfirmActivity.EXTRA_CANDIDATE_ID, -1);
        focusSelection = true;
        scroll.scrollTo(0, 0);
        if (selected > 0) behavior.setState(STATE_HALF_EXPANDED);
    }

    @Override protected void onSaveInstanceState(@NonNull Bundle out) {
        super.onSaveInstanceState(out);
        out.putLong("selected", selected);
        out.putLong("candidate", candidate);
        Position center = map.cameraCenter(canvas.getHeight());
        out.putDouble("lat", center.lat());
        out.putDouble("lon", center.lon());
        out.putDouble("zoom", map.zoom());
        if (draft != null && !saving) {
            out.putLong("editingId", editingId);
            out.putFloat("originalRadius", originalRadius);
            out.putBoolean("radiusEdited", radiusEdited);
            out.putDouble("draftLat", draft.lat());
            out.putDouble("draftLon", draft.lon());
        }
    }

    @Override protected void onStart() {
        super.onStart();
        map.start();
    }

    @Override protected void onStop() {
        map.stop();
        super.onStop();
    }

    @Override public void onLowMemory() {
        super.onLowMemory();
        if (map != null) map.lowMemory();
    }

    @Override protected void onResume() {
        super.onResume();
        visible = true;
        map.resume();
        AppDatabase.get(this).getInvalidationTracker().addObserver(changes);
        ticker.run();
        sync();
        reload();
    }

    @Override protected void onPause() {
        visible = false;
        canvas.removeCallbacks(ticker);
        AppDatabase.get(this).getInvalidationTracker().removeObserver(changes);
        cancelLocation();
        map.pause();
        super.onPause();
    }

    @Override protected void onDestroy() {
        io.shutdown();
        map.destroy();
        super.onDestroy();
    }

    private void sync() {
        int request = ++syncGeneration;
        registered = false;
        io.execute(() -> GeofenceManager.syncIfChanged(getApplicationContext(), (ok, message) ->
                runOnUiThread(() -> {
                    if (isDestroyed() || request != syncGeneration) return;
                    registered = ok && GeofenceManager.isMonitoringActive();
                    if (!ok && visible && GeofenceManager.hasGeofencePermissions(this)) toast("자동 감지를 켜지 못했어요. 위치 설정을 확인해 주세요.");
                    if (visible) render();
                })));
    }

    private void reload() {
        int request = ++generation;
        long rideId = candidate, buildingId = selected;
        io.execute(() -> {
            MapRepository.Snapshot data = repository.load(rideId, buildingId);
            runOnUiThread(() -> {
                if (isDestroyed() || request != generation || !visible) return;
                snapshot = data;
                if (selected > 0 && snapshot.find(selected) == null) {
                    selected = candidate = -1;
                    toast("이곳을 찾지 못했어요.");
                }
                render();
                if (focusSelection && draft == null) {
                    focusSelection = false;
                    Place place = snapshot.find(selected);
                    if (selected < 0) {
                        place = snapshot.find(active);
                        if (place == null || !place.located()) {
                            StationOverview overview = StationOverview.from(snapshot.places());
                            if (overview != null) {
                                focusStations(overview);
                                return;
                            }
                            for (Place p : snapshot.places()) {
                                if (p.browsable(active) && p.located()) { place = p; break; }
                            }
                        }
                    }
                    if (place != null && place.located()) focus(place);
                }
            });
        });
    }

    private void render() {
        top.setVisibility(draft == null ? View.VISIBLE : View.GONE);
        positionButtons();
        if (draft != null) {
            card.header(editingId > 0 ? "감지 범위 수정" : "건물 추가", "취소", this::cancelEdit, true);
            preview();
            return;
        }
        if (snapshot == null) return;
        int checked = filters.getCheckedChipId();
        Status filter = checked == R.id.map_active ? Status.ACTIVE
                : checked == R.id.map_wait ? Status.WAITING : checked == R.id.map_off ? Status.OFF : null;
        Place detail = snapshot.find(selected);
        List<Pin> pins = new ArrayList<>();
        List<Place> matches = new ArrayList<>();
        boolean waiting = false, approximate = false, configured = false;
        boolean monitoring = registered && DeviceInfo.locationEnabled(this);
        for (Place p : snapshot.places()) {
            Status state = p.status(active, monitoring);
            if (p.monitored(monitoring)) waiting = true;
            configured |= p.building.geofenceEnabled;
            // Direct ride links may still open historical buildings by ID.
            if (p != detail && (!p.browsable(active)
                    || !p.matches(query.getText().toString(), filter, state))) continue;
            matches.add(p);
            BuildingEntity b = p.building;
            if (p.located()) {
                int color = getColor(switch (state) {
                    case ACTIVE -> R.color.map_active;
                    case WAITING -> R.color.map_wait;
                    case OFF -> R.color.map_off;
                });
                approximate |= p.approximate();
                String counts = "엘리베이터 " + p.counts.elevators + " · 에스컬레이터 " + p.counts.escalators;
                pins.add(new Pin(b.id, p.position(), MapState.radius(b.geofenceRadiusM), color, b.name, counts));
            }
        }
        status.setText(switch (MapState.banner(active > 0, foreground, waiting)) {
            case VISIBLE_ONLY -> "앱을 보는 동안 감지 중";
            case VISIBLE_AND_WATCHING -> "앱에서 감지 중 · 자동 감지 대기";
            case ON -> active > 0 ? "탑승 감지 중" : "자동 감지 대기 중";
            case OFF -> configured ? "자동 감지 설정 확인" : "자동 감지 꺼짐 · 설정";
        });
        if (BuildConfig.USE_GOOGLE_MAPS) credit.setVisibility(approximate ? View.VISIBLE : View.GONE);
        map.render(pins, selected);
        if (detail != null) {
            card.detail(detail, detail.status(active, monitoring), snapshot.candidate());
        } else {
            card.list(matches.size(), snapshot.pending());
            for (Place p : matches) card.item(p, p.status(active, monitoring));
        }
    }

    @Override public void onSelect(long id) {
        if (draft != null || snapshot == null) return;
        cancelLocation();
        hideKeyboard();
        selected = id;
        candidate = -1;
        scroll.scrollTo(0, 0);
        behavior.setState(STATE_HALF_EXPANDED);
        focusSelection = true;
        reload();
    }

    void showList() {
        hideKeyboard();
        selected = candidate = -1;
        scroll.scrollTo(0, 0);
        behavior.setState(STATE_COLLAPSED);
        render();
    }

    @Override public void onBackgroundTap() {
        hideKeyboard();
        if (draft == null) showList();
        else behavior.setState(STATE_HALF_EXPANDED);
    }

    private int centerY(boolean half) {
        int bottom = half ? canvas.getHeight() / 2 : canvas.getHeight() - behavior.getPeekHeight();
        int start = draft == null ? top.getHeight() : 0;
        return Math.max(0, (start + bottom - dp(32)) / 2);
    }

    private void focusStations(StationOverview overview) {
        canvas.post(() -> {
            if (!visible || selected > 0 || draft != null) return;
            float density = getResources().getDisplayMetrics().density;
            int height = canvas.getHeight() - top.getHeight() - behavior.getPeekHeight();
            double zoom = overview.zoom(canvas.getWidth() / density, height / density);
            map.focus(overview.center(), zoom, centerY(false) - canvas.getHeight() / 2);
        });
    }

    private void focus(Place p) {
        BuildingEntity b = p.building;
        focus(p.position(), MapState.radius(b.geofenceRadiusM), selected > 0);
    }

    private void focus(Position center, float radius, boolean half) {
        canvas.post(() -> {
            if (!visible) return;
            int mid = centerY(half);
            int room = Math.max(dp(56), Math.min(canvas.getWidth() / 2, mid - (draft == null ? top.getHeight() : 0)));
            double scale = 156543.03392 * Math.cos(Math.toRadians(center.lat())) * room / getResources().getDisplayMetrics().density / radius;
            double zoom = Math.max(3, Math.min(19, Math.log(scale * 0.82) / Math.log(2)));
            map.focus(center, zoom, mid - canvas.getHeight() / 2);
        });
    }

    @Override public void onLongPress(Position position) {
        if (draft == null) {
            Place place = snapshot == null ? null : snapshot.find(selected);
            beginEdit(place == null ? null : place.building, position);
        } else if (!saving) {
            draft = position;
            preview();
            behavior.setState(STATE_HALF_EXPANDED);
            focus(position, Math.max(300, previewMeters()), true);
        }
    }

    void addAtCenter() {
        if (!map.ready()) { toast("지도를 불러온 뒤 다시 시도해 주세요."); return; }
        beginEdit(null, behavior.getState() == STATE_EXPANDED ? map.cameraCenter(canvas.getHeight())
                : map.at(centerY(behavior.getState() == STATE_HALF_EXPANDED)));
    }

    void edit(Place p) {
        BuildingEntity b = p.building;
        if (!p.located() && !map.ready()) { toast("지도를 불러온 뒤 다시 시도해 주세요."); return; }
        beginEdit(b, p.located() ? p.position() : map.at(centerY(true)));
    }

    private void beginEdit(BuildingEntity b, Position position) {
        cancelLocation();
        hideKeyboard();
        editingId = b == null ? -1 : b.id;
        draft = position;
        name.setError(null);
        name.setText(b == null ? "" : b.name);
        auto.setChecked(b == null || b.geofenceEnabled);
        originalRadius = b == null ? GeofenceManager.DEFAULT_RADIUS_M : b.geofenceRadiusM;
        radiusEdited = false;
        slider.setValue(MapState.sliderRadius(originalRadius));
        scroll.scrollTo(0, 0);
        behavior.setState(STATE_HALF_EXPANDED);
        render();
        focus(position, Math.max(300, previewMeters()), true);
    }

    private float previewMeters() {
        return MapState.previewRadius(originalRadius, radiusEdited, slider.getValue());
    }

    private void preview() {
        if (draft == null) return;
        if (BuildConfig.USE_GOOGLE_MAPS) {
            credit.setVisibility(MapState.isStationPosition(draft) ? View.VISIBLE : View.GONE);
        }
        float value = previewMeters();
        String meters = (value == Math.round(value) ? String.valueOf(Math.round(value)) : String.valueOf(value)) + " m";
        ((TextView) findViewById(R.id.map_meters)).setText(getString(
                value > 500 ? R.string.map_preserve_radius : R.string.map_meters, meters));
        map.render(List.of(new Pin(-1, draft, value, getColor(R.color.map_wait),
                "범위 미리보기", meters)), -1);
    }

    private void cancelEdit() {
        if (saving) return;
        hideKeyboard();
        draft = null;
        scroll.scrollTo(0, 0);
        behavior.setState(selected > 0 ? STATE_HALF_EXPANDED : STATE_COLLAPSED);
        render();
        Place p = snapshot == null ? null : snapshot.find(selected);
        if (p != null && p.located()) focus(p);
    }

    private void save() {
        if (saving || draft == null) return;
        String text = name.getText().toString().trim();
        if (text.isEmpty()) { name.setError("이름을 입력해 주세요."); return; }
        if (!GeofenceManager.isValidCoordinates(draft.lat(), draft.lon())) {
            toast("지도에서 위치를 다시 골라 주세요.");
            return;
        }
        hideKeyboard();
        saving = true;
        long id = editingId;
        Position position = draft;
        Integer meters = radiusEdited ? Math.round(slider.getValue()) : null;
        boolean enabled = auto.isChecked();
        io.execute(() -> {
            try {
                long saved = repository.save(id, text, position, meters, enabled);
                runOnUiThread(() -> {
                    if (isDestroyed()) {
                        GeofenceManager.syncIfChanged(getApplicationContext(), null);
                        return;
                    }
                    saving = false;
                    sync();
                    if (draft != position) return;
                    draft = null;
                    clearFilter();
                    selected = saved;
                    candidate = -1;
                    focusSelection = true;
                    reload();
                    if (visible && enabled && (!GeofenceManager.hasGeofencePermissions(this)
                            || !com.gilteuim.logger.detect.RideNotifier.canPostNotifications(this))) permissions();
                });
            } catch (RuntimeException e) {
                runOnUiThread(() -> { saving = false; toast("저장하지 못했어요. 다시 시도해 주세요."); });
            }
        });
    }

    void toggle(long id) {
        if (AppState.detectStopping) return;
        if (AppState.detecting) {
            if (id == AppState.detectBuildingId) startService(new Intent(this, DetectionService.class)
                    .setAction(DetectionService.ACTION_STOP).putExtra(DetectionService.EXTRA_STOP_REASON, "user_stop"));
            return;
        }
        if (AppState.collecting || DiagState.running) { toast(getString(R.string.detect_blocked_busy)); return; }
        boolean fine = DeviceInfo.hasLocationPermission(this);
        if (fine && !DeviceInfo.locationEnabled(this)) {
            startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
            return;
        }
        AutoCompleteTextView floor = new AutoCompleteTextView(this);
        floor.setHint("출발층 (선택)");
        floor.setSingleLine();
        floor.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_dropdown_item_1line, snapshot.floors()));
        floor.setOnClickListener(v -> floor.showDropDown());
        FrameLayout field = new FrameLayout(this);
        field.setPadding(dp(24), dp(12), dp(24), 0);
        field.addView(floor);
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle("탑승을 감지할까요?")
                .setMessage("직접 시작한 감지는 끝낼 때 탑승 기록을 모아서 알려드려요. 자동 감지 중인 곳에서는 나갈 때 알려드려요.")
                .setView(field)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(fine ? "감지 시작" : "센서만 사용", (d, which) ->
                        startManual(id, MapState.ManualStart.from(floor.getText().toString(), fine)));
        if (!fine) {
            dialog.setMessage("위치 권한 없이도 휴대폰 센서로 감지할 수 있어요. "
                    + "Wi-Fi와 자동 감지는 쓸 수 없고 앱을 닫으면 감지가 멈출 수 있어요.")
                    .setNeutralButton("권한 안내", (d, which) -> permissions());
        }
        dialog.show();
    }

    private void startManual(long id, MapState.ManualStart request) {
        if (!visible || AppState.detecting || AppState.detectStopping || AppState.collecting || DiagState.running) {
            toast("다른 감지나 수집을 먼저 끝내 주세요.");
            return;
        }
        if (request.foreground() != DeviceInfo.hasLocationPermission(this)) {
            toast("위치 권한이 바뀌었어요. 다시 시작해 주세요.");
            return;
        }
        Prefs.sp(this).edit().putLong(Prefs.K_LAST_BUILDING, id).apply();
        Intent start = new Intent(this, DetectionService.class).setAction(DetectionService.ACTION_START)
                .putExtra(DetectionService.EXTRA_BUILDING_ID, id)
                .putExtra(DetectionService.EXTRA_START_FLOOR, request.floor())
                .putExtra(DetectionService.EXTRA_TRIGGER, "manual");
        if (request.foreground()) startForegroundService(start);
        else startService(start);
    }

    @SuppressLint("MissingPermission")
    private void locate() {
        if (!DeviceInfo.hasLocationPermission(this)) { permissions(); return; }
        if (!DeviceInfo.locationEnabled(this)) { startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)); return; }
        cancelLocation();
        CancellationTokenSource task = new CancellationTokenSource();
        location = task;
        LocationServices.getFusedLocationProviderClient(this)
                .getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, task.getToken())
                .addOnCompleteListener(this, result -> {
                    if (location != task) return;
                    if (!result.isSuccessful() || result.getResult() == null) {
                        toast("위치를 찾지 못했어요. 잠시 뒤 다시 시도해 주세요.");
                        return;
                    }
                    Position p = new Position(result.getResult().getLatitude(), result.getResult().getLongitude());
                    showList();
                    map.locate(p);
                    focus(p, 200, false);
                });
    }

    private void cancelLocation() {
        if (location != null) location.cancel();
        location = null;
    }

    private void permissions() { startActivity(new Intent(this, PermissionActivity.class)); }
    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }
    int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private void hideKeyboard() {
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(canvas.getWindowToken(), 0);
        query.clearFocus();
        name.clearFocus();
    }
}
