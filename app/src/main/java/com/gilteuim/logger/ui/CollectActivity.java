package com.gilteuim.logger.ui;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.AppState;
import com.gilteuim.logger.collect.CollectionService;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.ChipGroup;

public class CollectActivity extends BaseActivity {
    private static final int[] KIND_IDS = {R.id.kind_elevator, R.id.kind_escalator, R.id.kind_moving_walk, R.id.kind_stairs,
            R.id.kind_wait, R.id.kind_pass, R.id.kind_ordinary};
    private static final String[] KINDS = {"elevator", "escalator", "moving_walk", "stairs", "wait", "pass", "ordinary"};
    private final Handler h = new Handler(Looper.getMainLooper());
    private TextView timer, stats, marking, reduced, lobbyMsg;
    private ChipGroup kindGroup;
    private MaterialButton btnStart, btnEnd;
    private View btnLobby, btnStop;
    private boolean everRan;
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (AppState.collecting) {
                everRan = true;
                long sec = (SystemClock.elapsedRealtimeNanos() - AppState.startElapsedNs) / 1_000_000_000L;
                timer.setText(String.format("%02d:%02d:%02d", sec / 3600, (sec / 60) % 60, sec % 60));
                stats.setText(getString(R.string.stats_fmt, AppState.rowsTotal, AppState.wifiRows, AppState.scanCount, AppState.gapCount));
                String k = AppState.openEventKind;
                marking.setText(k == null ? "" : getString(R.string.marking_fmt, k));
                boolean stopping = AppState.stopping;
                btnStart.setEnabled(k == null && !stopping);
                btnEnd.setEnabled(k != null && !stopping);
                btnLobby.setEnabled(!stopping);
                btnStop.setEnabled(!stopping);
                if (stopping) marking.setText(R.string.stopping_msg);
                lobbyMsg.setText(AppState.lobbyMarkCount == 0 ? "" : getString(R.string.lobby_msg_fmt, AppState.lobbyMarkCount, AppState.lobbyMarkMsg));
                reduced.setVisibility(AppState.reduced ? View.VISIBLE : View.GONE);
            } else if (everRan) {
                String err = AppState.errorMsg;
                if (err != null) {
                    AppState.errorMsg = null;
                    new androidx.appcompat.app.AlertDialog.Builder(CollectActivity.this).setTitle(R.string.write_failed_title)
                            .setMessage(err).setPositiveButton(android.R.string.ok, (d, w) -> finish()).setCancelable(false).show();
                    return;
                }
                finish();
                return;
            }
            h.postDelayed(this, 500);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_collect);
        setSupportActionBar(findViewById(R.id.toolbar));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        timer = findViewById(R.id.timer);
        stats = findViewById(R.id.stats);
        marking = findViewById(R.id.marking);
        reduced = findViewById(R.id.reduced);
        lobbyMsg = findViewById(R.id.lobby_msg);
        kindGroup = findViewById(R.id.kind_group);
        btnStart = findViewById(R.id.btn_mark_start);
        btnEnd = findViewById(R.id.btn_mark_end);
        btnLobby = findViewById(R.id.btn_lobby);
        btnStop = findViewById(R.id.btn_stop);
        btnStart.setOnClickListener(v -> {
            // 버튼을 누른 시각을 그대로 전달(서비스 도착 지연 제거). 비탑승도 동일 동작.
            long t = SystemClock.elapsedRealtimeNanos();
            int id = kindGroup.getCheckedChipId();
            String kind = "elevator";
            for (int i = 0; i < KIND_IDS.length; i++) if (KIND_IDS[i] == id) kind = KINDS[i];
            startService(new Intent(this, CollectionService.class).setAction(CollectionService.ACTION_MARK_START)
                    .putExtra(CollectionService.EXTRA_KIND, kind).putExtra(CollectionService.EXTRA_T_NS, t));
        });
        btnEnd.setOnClickListener(v -> {
            long t = SystemClock.elapsedRealtimeNanos();
            startService(new Intent(this, CollectionService.class).setAction(CollectionService.ACTION_MARK_END)
                    .putExtra(CollectionService.EXTRA_T_NS, t));
        });
        findViewById(R.id.btn_lobby).setOnClickListener(v ->
                startService(new Intent(this, CollectionService.class).setAction(CollectionService.ACTION_LOBBY_MARK)));
        findViewById(R.id.btn_stop).setOnClickListener(v -> {
            // 종료가 수락되면 즉시 모든 컨트롤을 잠근다(서비스가 센서를 비우는 동안 들어온 마킹이 이벤트 경계를 깨지 않도록)
            AppState.stopping = true;
            btnStart.setEnabled(false); btnEnd.setEnabled(false); btnLobby.setEnabled(false); btnStop.setEnabled(false);
            startService(new Intent(this, CollectionService.class).setAction(CollectionService.ACTION_STOP));
            everRan = true;
        });
    }

    @Override protected void onResume() { super.onResume(); h.post(refresh); }
    @Override protected void onPause() { super.onPause(); h.removeCallbacks(refresh); }
}
