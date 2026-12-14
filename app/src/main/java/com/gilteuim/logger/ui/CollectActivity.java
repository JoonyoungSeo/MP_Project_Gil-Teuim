package com.gilteuim.logger.ui;

import android.content.Intent;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.AppState;
import com.gilteuim.logger.collect.CollectionService;
import com.gilteuim.logger.collect.Prefs;
import com.gilteuim.logger.core.LabelTiming;
import com.gilteuim.logger.core.ProgressCalc;
import com.gilteuim.logger.core.RoutePlan;
import com.gilteuim.logger.core.SplitRole;
import com.gilteuim.logger.data.AppDao;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.ProgressRepo;
import com.gilteuim.logger.data.SessionEntity;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 수집 중 화면: 수단별 큰 버튼(남은 개수) → 누르면 이벤트 시작과 동시에 화면 가득한 [끝] 버튼으로 전환,
 * 한 번 더 누르면 종료. [로비 도착]·[되돌리기] 상시. 세션 파일 포맷은 그대로(서비스 마킹 경로를 그대로 사용).
 */
public class CollectActivity extends BaseActivity {
    private static final int[] KIND_BTN = {R.id.btn_k_elevator, R.id.btn_k_escalator, R.id.btn_k_stairs,
            R.id.btn_k_wait, R.id.btn_k_pass, R.id.btn_k_ordinary};
    private final Handler h = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private AppDao dao;
    private TextView timer, stats, reduced, lobbyMsg, nextRec;
    private View panelIdle, panelActive, btnLobby, btnStop;
    private MaterialButton btnEndBig, btnUndo, btnTiming;
    private final MaterialButton[] kindBtn = new MaterialButton[KIND_BTN.length];
    private MaterialButton btnMovingWalk; // 경로 계획 밖 세션 전용(체크리스트 밖)
    private boolean everRan;

    // 진행률: 종료된 세션 이벤트(백그라운드 1회 로드) + 현재 세션 이벤트(마킹 때마다 다시 집계)
    private List<ProgressCalc.Ev> baseline;
    private String baselineFor;
    private SessionEntity customSession;
    private ProgressCalc.Result res;
    private int lastVersion = -1;

    private int sentVersion = -1;
    private long sentNs;

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (AppState.collecting) {
                everRan = true;
                tick();
            } else if (everRan) {
                String err = AppState.errorMsg;
                if (err != null) {
                    AppState.errorMsg = null;
                    new AlertDialog.Builder(CollectActivity.this).setTitle(R.string.write_failed_title)
                            .setMessage(err).setPositiveButton(android.R.string.ok, (d, w) -> finish()).setCancelable(false).show();
                    return;
                }
                finish();
                return;
            }
            h.postDelayed(this, 250);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_collect);
        setSupportActionBar(findViewById(R.id.toolbar));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        dao = AppDatabase.get(this).dao();
        timer = findViewById(R.id.timer);
        stats = findViewById(R.id.stats);
        reduced = findViewById(R.id.reduced);
        lobbyMsg = findViewById(R.id.lobby_msg);
        nextRec = findViewById(R.id.next_rec);
        panelIdle = findViewById(R.id.panel_idle);
        panelActive = findViewById(R.id.panel_active);
        btnTiming = findViewById(R.id.btn_timing);
        btnTiming.setOnClickListener(v -> showTiming());
        btnEndBig = findViewById(R.id.btn_end_big);
        btnUndo = findViewById(R.id.btn_undo);
        btnLobby = findViewById(R.id.btn_lobby);
        btnStop = findViewById(R.id.btn_stop);
        for (int i = 0; i < KIND_BTN.length; i++) {
            final String kind = RoutePlan.KINDS[i];
            kindBtn[i] = findViewById(KIND_BTN[i]);
            kindBtn[i].setText(Labels.kind(this, kind));
            kindBtn[i].setOnClickListener(v -> onKindClicked(v, kind));
        }
        btnMovingWalk = findViewById(R.id.btn_k_moving_walk);
        btnMovingWalk.setText(Labels.kind(this, "moving_walk"));
        btnMovingWalk.setOnClickListener(v -> onKindClicked(v, "moving_walk"));
        btnEndBig.setOnClickListener(v -> onEndClicked(v));
        btnUndo.setOnClickListener(v -> onUndoClicked(v));
        btnLobby.setOnClickListener(v ->
                startService(new Intent(this, CollectionService.class).setAction(CollectionService.ACTION_LOBBY_MARK)));
        btnStop.setOnClickListener(v -> confirmStop());
        applyPanels();
    }

    @Override protected void onResume() { super.onResume(); h.post(refresh); }
    @Override protected void onPause() { super.onPause(); h.removeCallbacks(refresh); }
    @Override protected void onDestroy() { io.shutdown(); super.onDestroy(); }

    // ---- 동작 ----
    private void showTiming() {
        String session = AppState.sessionId;
        if (session == null || AppState.openTiming != null || AppState.stopping) return;
        View form = getLayoutInflater().inflate(R.layout.dialog_label_timing, null);
        Spinner delay = form.findViewById(R.id.delay);
        Spinner trim = form.findViewById(R.id.trim);
        List<String> choices = new ArrayList<>();
        for (int i = 0; i <= LabelTiming.MAX_SECONDS; i++) choices.add(getString(R.string.label_seconds, i));
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, choices);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        delay.setAdapter(adapter);
        trim.setAdapter(adapter);
        delay.setSelection(AppState.labelDelay);
        trim.setSelection(AppState.labelTrim);
        new AlertDialog.Builder(this).setTitle(R.string.label_settings).setView(form)
                .setPositiveButton(R.string.label_apply, (d, w) -> {
                    if (!session.equals(AppState.sessionId) || AppState.stopping || AppState.openTiming != null) return;
                    AppState.labelDelay = delay.getSelectedItemPosition();
                    AppState.labelTrim = trim.getSelectedItemPosition();
                    applyPanels();
                }).setNegativeButton(R.string.cancel, null).show();
    }

    private boolean blocked(long now) {
        return !AppState.collecting || AppState.stopping || now < AppState.markBlockedUntilNs
                || (sentVersion == AppState.marksVersion && now - sentNs < LabelTiming.GUARD_NS);
    }

    private void sendMark(View v, String action, String kind, long now) {
        sentVersion = AppState.marksVersion;
        sentNs = now;
        startService(new Intent(this, CollectionService.class).setAction(action)
                .putExtra(CollectionService.EXTRA_SESSION, AppState.sessionId)
                .putExtra(CollectionService.EXTRA_VERSION, sentVersion)
                .putExtra(CollectionService.EXTRA_KIND, kind).putExtra(CollectionService.EXTRA_T_NS, now));
        v.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
        applyPanels();
    }

    private void onKindClicked(View v, String kind) {
        long now = SystemClock.elapsedRealtimeNanos();
        if (blocked(now) || AppState.openTiming != null) return;
        sendMark(v, CollectionService.ACTION_MARK_START, kind, now);
    }

    private void onEndClicked(View v) {
        long now = SystemClock.elapsedRealtimeNanos();
        LabelTiming timing = AppState.openTiming;
        if (blocked(now) || timing == null || !timing.canEnd(now)) return;
        sendMark(v, CollectionService.ACTION_MARK_END, null, now);
    }

    private void onUndoClicked(View v) {
        long now = SystemClock.elapsedRealtimeNanos();
        if (blocked(now) || AppState.undoKind == null) return;
        LabelTiming timing = AppState.openTiming;
        int message = R.string.undone_toast;
        if (timing != null) {
            message = timing.adjusted() ? R.string.adjusted_label_cancelled : R.string.label_cancelled;
        }
        sendMark(v, CollectionService.ACTION_UNDO_MARK, null, now);
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private void confirmStop() {
        String session = AppState.sessionId;
        if (session == null || AppState.stopping) return;
        LabelTiming timing = AppState.openTiming;
        int message = timing != null && timing.adjusted() ? R.string.stop_adjusted : R.string.stop_confirm_msg;
        new AlertDialog.Builder(this).setTitle(R.string.stop_confirm_title).setMessage(message)
                .setPositiveButton(R.string.btn_stop_session, (d, w) -> {
                    if (!session.equals(AppState.sessionId) || AppState.stopping) return;
                    // 종료가 수락되면 즉시 모든 컨트롤을 잠근다(서비스가 센서를 비우는 동안 들어온 마킹이 이벤트 경계를 깨지 않도록)
                    AppState.stopping = true;
                    startService(new Intent(this, CollectionService.class).setAction(CollectionService.ACTION_STOP));
                    everRan = true;
                })
                .setNegativeButton(R.string.cancel, null).show();
    }

    // ---- 화면 갱신 ----
    private void tick() {
        long sec = (SystemClock.elapsedRealtimeNanos() - AppState.startElapsedNs) / 1_000_000_000L;
        timer.setText(String.format(Locale.US, "%02d:%02d:%02d", sec / 3600, (sec / 60) % 60, sec % 60));
        stats.setText(getString(R.string.stats_fmt, AppState.rowsTotal, AppState.wifiRows, AppState.scanCount, AppState.gapCount));
        lobbyMsg.setText(AppState.lobbyMarkCount == 0 ? "" : getString(R.string.lobby_msg_fmt, AppState.lobbyMarkCount, AppState.lobbyMarkMsg));
        reduced.setVisibility(AppState.reduced ? View.VISIBLE : View.GONE);
        ensureBaseline();
        if (lastVersion != AppState.marksVersion) {
            lastVersion = AppState.marksVersion;
            recompute();
        }
        boolean stopping = AppState.stopping;
        btnLobby.setEnabled(!stopping);
        applyPanels();
        if (stopping) nextRec.setText(R.string.stopping_msg);
        if (getSupportActionBar() != null) {
            RoutePlan.Station st = RoutePlan.byCode(AppState.sessionBuildingCode);
            String title = st != null ? st.name : customSession != null ? customSession.buildingName : null;
            getSupportActionBar().setSubtitle((title == null ? "" : title + " · ") + Labels.carryShort(this, AppState.sessionCarry));
        }
    }

    private void applyPanels() {
        LabelTiming timing = AppState.openTiming;
        long now = SystemClock.elapsedRealtimeNanos();
        boolean active = timing != null;
        boolean locked = blocked(now);
        btnStop.setEnabled(AppState.collecting && !AppState.stopping && sentVersion != AppState.marksVersion);
        btnTiming.setEnabled(!active && !locked);
        btnTiming.setText(getString(R.string.label_current, AppState.labelDelay, AppState.labelTrim));
        btnUndo.setEnabled(!locked && AppState.undoKind != null);
        btnUndo.setText(active ? getString(R.string.label_cancel) : AppState.undoKind == null
                ? getString(R.string.btn_undo) : getString(R.string.btn_undo_fmt, Labels.kind(this, AppState.undoKind)));
        panelIdle.setVisibility(active ? View.GONE : View.VISIBLE);
        panelActive.setVisibility(active ? View.VISIBLE : View.GONE);
        if (active) {
            String open = AppState.openEventKind;
            String name = Labels.kind(this, open);
            boolean ready = timing.canEnd(now);
            String text;
            if (now < timing.startNs) {
                text = getString(R.string.label_waiting, name, timing.secondsLeft(now));
            } else if (!ready) {
                text = getString(R.string.label_collecting, name, timing.secondsLeft(now));
            } else {
                long tenths = timing.durationNs(now) / 100_000_000L;
                text = getString(R.string.label_end, name, tenths / 10, tenths % 10);
            }
            btnEndBig.setEnabled(ready && !locked);
            if (!text.contentEquals(btnEndBig.getText())) btnEndBig.setText(text);
            int bg = ready ? TimelineView.kindColor(open)
                    : MaterialColors.getColor(btnEndBig, com.google.android.material.R.attr.colorSecondaryContainer);
            btnEndBig.setBackgroundTintList(ColorStateList.valueOf(bg));
            btnEndBig.setTextColor(androidx.core.graphics.ColorUtils.calculateContrast(0xFFFFFFFF, bg) >= 4.5
                    ? 0xFFFFFFFF : 0xFF000000);
        }
        btnMovingWalk.setEnabled(!locked);
        for (int i = 0; i < kindBtn.length; i++) {
            boolean na = res != null && res.isNa(i);
            kindBtn[i].setEnabled(!locked && !na);
        }
    }

    private void ensureBaseline() {
        final String code = AppState.sessionBuildingCode;
        if (code == null || code.equals(baselineFor)) return;
        baselineFor = code;
        baseline = null;
        customSession = null;
        if (RoutePlan.byCode(code) == null) {
            if (code.startsWith("custom_")) customSession = dao.session(AppState.sessionId);
            return;
        }
        io.execute(() -> {
            List<ProgressCalc.Ev> evs = ProgressRepo.finishedEvents(dao, code);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !code.equals(baselineFor)) return;
                baseline = evs;
                recompute();
            });
        });
    }

    private void recompute() {
        RoutePlan.Station st = RoutePlan.byCode(AppState.sessionBuildingCode);
        if (st == null) { // 경로 계획에 없는 건물(dev_home 등): 진행률 없이 버튼만
            res = null;
            btnMovingWalk.setVisibility(View.VISIBLE);
            if (customSession == null) nextRec.setText(R.string.next_rec_no_plan);
            else if (SplitRole.TRAIN.equals(customSession.splitRole)) nextRec.setText(R.string.place_train);
            else nextRec.setText(customSession.splitRole);
            for (int i = 0; i < kindBtn.length; i++) styleKind(i, null);
            return;
        }
        btnMovingWalk.setVisibility(View.GONE);
        if (baseline == null) { nextRec.setText(R.string.next_rec_unknown); return; }
        List<ProgressCalc.Ev> evs = new ArrayList<>(baseline);
        evs.addAll(ProgressRepo.sessionEvents(dao, AppState.sessionId)); // 진행 중 세션의 종료된 이벤트
        res = ProgressCalc.compute(st, evs, Prefs.naKinds(this, st.code));
        ProgressCalc.Next next = res.recommendNext(AppState.sessionCarry);
        if (next != null) {
            nextRec.setText(getString(R.string.next_rec_fmt, Labels.kind(this, next.kind), Labels.carryShort(this, next.carry)));
        } else if (res.allComplete()) {
            nextRec.setText(R.string.next_rec_none_done);
        } else {
            nextRec.setText(getString(R.string.next_rec_other_carry, Labels.carryShort(this, res.recommendCarry())));
        }
        for (int i = 0; i < kindBtn.length; i++) styleKind(i, next);
        applyPanels();
    }

    private void styleKind(int i, ProgressCalc.Next next) {
        String kind = RoutePlan.KINDS[i];
        boolean ordinary = RoutePlan.ORDINARY.equals(kind);
        String label = Labels.kind(this, kind);
        MaterialButton b = kindBtn[i];
        int bg, fg;
        String sub;
        if (res == null) {
            sub = "";
            bg = MaterialColors.getColor(b, com.google.android.material.R.attr.colorSecondaryContainer);
            fg = MaterialColors.getColor(b, com.google.android.material.R.attr.colorOnSecondaryContainer);
        } else if (res.isNa(i)) {
            sub = getString(R.string.kind_btn_na);
            bg = MaterialColors.getColor(b, com.google.android.material.R.attr.colorSurfaceVariant);
            fg = MaterialColors.getColor(b, com.google.android.material.R.attr.colorOnSurfaceVariant);
        } else if (res.target(i) == 0) {
            sub = getString(R.string.kind_btn_no_target);
            bg = MaterialColors.getColor(b, com.google.android.material.R.attr.colorSecondaryContainer);
            fg = MaterialColors.getColor(b, com.google.android.material.R.attr.colorOnSecondaryContainer);
        } else if (res.complete(i)) {
            sub = getString(R.string.kind_btn_done, Labels.progress(this, ordinary, res.done[i], res.target(i)));
            bg = MaterialColors.getColor(b, com.google.android.material.R.attr.colorSurfaceVariant);
            fg = MaterialColors.getColor(b, com.google.android.material.R.attr.colorOnSurfaceVariant);
        } else {
            sub = getString(R.string.kind_btn_remaining, Labels.remaining(this, ordinary, res.remaining(i)));
            boolean rec = next != null && next.kind.equals(kind);
            bg = MaterialColors.getColor(b, rec ? androidx.appcompat.R.attr.colorPrimary
                    : com.google.android.material.R.attr.colorSecondaryContainer);
            fg = MaterialColors.getColor(b, rec ? com.google.android.material.R.attr.colorOnPrimary
                    : com.google.android.material.R.attr.colorOnSecondaryContainer);
        }
        b.setText(sub.isEmpty() ? label : label + "\n" + sub);
        b.setBackgroundTintList(ColorStateList.valueOf(bg));
        b.setTextColor(fg);
    }
}
