package com.gilteuim.logger.ui;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.SessionFiles;
import com.gilteuim.logger.core.EventRevisions;
import com.gilteuim.logger.core.TimeConv;
import com.gilteuim.logger.data.AppDao;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.EventEntity;
import com.gilteuim.logger.data.SessionEntity;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.textfield.TextInputEditText;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 사후 타임라인 편집기: 경계 ±0.1 s 조정, 층·로비·방향 입력, 음성 동기 환산. 저장은 항상 revision 추가. */
public class EditorActivity extends BaseActivity {
    public static final String EXTRA_SESSION = "session";
    private static final int[] KIND_IDS = {R.id.ek_elevator, R.id.ek_escalator, R.id.ek_moving_walk, R.id.ek_stairs, R.id.ek_wait, R.id.ek_pass, R.id.ek_ordinary};
    private static final String[] KINDS = {"elevator", "escalator", "moving_walk", "stairs", "wait", "pass", "ordinary"};
    private static final int[] DIR_IDS = {R.id.ed_up, R.id.ed_down, R.id.ed_none};
    private static final String[] DIRS = {"up", "down", ""};
    private static final int[] CARRY_IDS = {R.id.ec_hand_view, R.id.ec_hand_swing, R.id.ec_pocket, R.id.ec_bag};
    private static final String[] CARRYS = {"hand_view", "hand_swing", "pocket", "bag"};

    private AppDao dao;
    private SessionEntity session;
    private TimelineView timeline;
    private LinearLayout eventList;
    private View panel;
    private TextView times;
    private ChipGroup kindGroup, dirGroup, carryGroup;
    private TextInputEditText fFrom, fTo, lFrom, lTo, unc;
    private List<EventEntity> allRevs = new ArrayList<>();
    private List<EventEntity> current = new ArrayList<>();
    private EventEntity cur; // 편집 중 복사본
    private boolean audioSynced;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_editor);
        setSupportActionBar(findViewById(R.id.toolbar));
        enableUp();
        dao = AppDatabase.get(this).dao();
        session = dao.session(getIntent().getStringExtra(EXTRA_SESSION));
        if (session == null) { finish(); return; }
        if ("recording".equals(session.status)) {
            Toast.makeText(this, R.string.session_recording_blocked, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        timeline = findViewById(R.id.timeline);
        eventList = findViewById(R.id.event_list);
        panel = findViewById(R.id.edit_panel);
        times = findViewById(R.id.times);
        kindGroup = findViewById(R.id.kind_group);
        dirGroup = findViewById(R.id.dir_group);
        carryGroup = findViewById(R.id.carry_group);
        fFrom = findViewById(R.id.f_from_floor);
        fTo = findViewById(R.id.f_to_floor);
        lFrom = findViewById(R.id.f_from_lobby);
        lTo = findViewById(R.id.f_to_lobby);
        unc = findViewById(R.id.f_unc);
        timeline.setListener(id -> select(id));

        findViewById(R.id.z_in).setOnClickListener(v -> timeline.zoom(1.6));
        findViewById(R.id.z_out).setOnClickListener(v -> timeline.zoom(1 / 1.6));
        findViewById(R.id.p_left).setOnClickListener(v -> timeline.pan(-0.4));
        findViewById(R.id.p_right).setOnClickListener(v -> timeline.pan(0.4));
        int[] sIds = {R.id.s_m10, R.id.s_m1, R.id.s_p1, R.id.s_p10, R.id.e_m10, R.id.e_m1, R.id.e_p1, R.id.e_p10};
        int[] deltas = {-10, -1, 1, 10, -10, -1, 1, 10};
        for (int i = 0; i < sIds.length; i++) {
            final int d = deltas[i];
            final boolean start = i < 4;
            findViewById(sIds[i]).setOnClickListener(v -> shift(start, d));
        }
        findViewById(R.id.btn_save).setOnClickListener(v -> saveRevision(false));
        findViewById(R.id.btn_delete).setOnClickListener(v -> saveRevision(true));
        findViewById(R.id.btn_add).setOnClickListener(v -> addEvent());
        findViewById(R.id.btn_audio).setOnClickListener(v -> audioDialog());
        reload(null);
        new Thread(this::loadSeries, "load-series").start();
    }

    private void loadSeries() {
        List<Double> pT = new ArrayList<>(), pV = new ArrayList<>(), aT = new ArrayList<>(), aV = new ArrayList<>();
        double bucketMax = 0; long bucket = Long.MIN_VALUE;
        File f = new File(session.folderPath, "sensors.csv");
        long t0 = session.startElapsedNs;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line = r.readLine();
            while ((line = r.readLine()) != null) {
                String[] p = line.split(",", -1);
                if (p.length < 8) continue;
                try {
                    double t = (Long.parseLong(p[1]) - t0) / 1e9;
                    if (p[0].equals("PRS")) { pT.add(t); pV.add(Double.parseDouble(p[3])); }
                    else if (p[0].equals("ACC")) {
                        double x = Double.parseDouble(p[3]), y = Double.parseDouble(p[4]), z = Double.parseDouble(p[5]);
                        double m = Math.sqrt(x * x + y * y + z * z);
                        long bk = (long) Math.floor(t * 10);
                        if (bk != bucket) {
                            if (bucket != Long.MIN_VALUE) { aT.add(bucket / 10.0); aV.add(bucketMax); }
                            bucket = bk; bucketMax = m;
                        } else bucketMax = Math.max(bucketMax, m);
                    }
                } catch (NumberFormatException ignored) { }
            }
            if (bucket != Long.MIN_VALUE) { aT.add(bucket / 10.0); aV.add(bucketMax); }
        } catch (IOException ignored) { }
        final double[] a = toArr(pT), b = toArr(pV), c = toArr(aT), d = toArr(aV);
        long end = session.endElapsedNs > 0 ? session.endElapsedNs : session.lastFlushElapsedNs;
        final double dur = (end - session.startElapsedNs) / 1e9;
        runOnUiThread(() -> timeline.setData(a, b, c, d, dur));
    }

    private static double[] toArr(List<Double> l) {
        double[] a = new double[l.size()];
        for (int i = 0; i < a.length; i++) a[i] = l.get(i);
        return a;
    }

    private double rel(long ns) { return (ns - session.startElapsedNs) / 1e9; }

    private void reload(String keepId) {
        allRevs = dao.events(session.sessionId);
        current = new ArrayList<>();
        for (EventEntity e : EventRevisions.latest(allRevs)) if (!"deleted".equals(e.kind)) current.add(e);
        java.util.Collections.sort(current, (x, y) -> Long.compare(x.tStartNs, y.tStartNs));
        refreshBands();
        eventList.removeAllViews();
        for (EventEntity e : current) {
            MaterialButton btn = new MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
            long end = e.tEndNs < 0 ? session.endElapsedNs : e.tEndNs;
            btn.setText(String.format("%s  %s–%s  rev%d  %s→%s", e.kind, TimeConv.formatSeconds(rel(e.tStartNs)),
                    TimeConv.formatSeconds(rel(end)), e.revision, e.fromFloor, e.toFloor));
            btn.setOnClickListener(v -> select(e.eventId));
            eventList.addView(btn);
        }
        if (keepId != null) select(keepId); else { cur = null; panel.setVisibility(View.GONE); }
    }

    private void refreshBands() {
        List<TimelineView.Band> bs = new ArrayList<>();
        for (EventEntity e : current) {
            TimelineView.Band b = new TimelineView.Band();
            b.eventId = e.eventId; b.kind = e.kind; b.t0 = rel(e.tStartNs);
            b.t1 = rel(e.tEndNs < 0 ? Math.max(session.endElapsedNs, e.tStartNs) : e.tEndNs);
            bs.add(b);
        }
        timeline.setBands(bs, cur == null ? null : cur.eventId);
    }

    private void select(String id) {
        for (EventEntity e : current) if (e.eventId.equals(id)) cur = e.copy();
        if (cur == null) return;
        audioSynced = false;
        panel.setVisibility(View.VISIBLE);
        for (int i = 0; i < KINDS.length; i++) if (KINDS[i].equals(cur.kind)) kindGroup.check(KIND_IDS[i]);
        for (int i = 0; i < DIRS.length; i++) if (DIRS[i].equals(cur.direction == null ? "" : cur.direction)) dirGroup.check(DIR_IDS[i]);
        carryGroup.clearCheck();
        for (int i = 0; i < CARRYS.length; i++) if (CARRYS[i].equals(cur.carry)) carryGroup.check(CARRY_IDS[i]);
        fFrom.setText(cur.fromFloor); fTo.setText(cur.toFloor); lFrom.setText(cur.fromLobby); lTo.setText(cur.toLobby);
        unc.setText(String.valueOf(cur.uncertaintyMs));
        updateTimes();
        refreshBands();
        timeline.centerOn((rel(cur.tStartNs) + rel(cur.tEndNs < 0 ? cur.tStartNs : cur.tEndNs)) / 2);
    }

    private void updateTimes() {
        times.setText(String.format("시작 %.1fs  끝 %.1fs  (길이 %.1fs) · 현재 rev%d",
                rel(cur.tStartNs), rel(cur.tEndNs), (cur.tEndNs - cur.tStartNs) / 1e9, cur.revision));
    }

    private void shift(boolean start, int deci) {
        if (cur == null) return;
        if (cur.tEndNs < 0) cur.tEndNs = cur.tStartNs;
        if (start) cur.tStartNs = EventRevisions.shiftNs(cur.tStartNs, deci);
        else cur.tEndNs = EventRevisions.shiftNs(cur.tEndNs, deci);
        if (cur.tEndNs < cur.tStartNs) { if (start) cur.tStartNs = cur.tEndNs; else cur.tEndNs = cur.tStartNs; }
        updateTimes();
        // 미리보기: 띠 갱신
        for (EventEntity e : current) if (e.eventId.equals(cur.eventId)) { e.tStartNs = cur.tStartNs; e.tEndNs = cur.tEndNs; }
        refreshBands();
    }

    private void readFields() {
        int k = kindGroup.getCheckedChipId();
        for (int i = 0; i < KIND_IDS.length; i++) if (KIND_IDS[i] == k) cur.kind = KINDS[i];
        int d = dirGroup.getCheckedChipId();
        cur.direction = "";
        for (int i = 0; i < DIR_IDS.length; i++) if (DIR_IDS[i] == d) cur.direction = DIRS[i];
        int c = carryGroup.getCheckedChipId();
        for (int i = 0; i < CARRY_IDS.length; i++) if (CARRY_IDS[i] == c) cur.carry = CARRYS[i];
        cur.fromFloor = String.valueOf(fFrom.getText()).trim();
        cur.toFloor = String.valueOf(fTo.getText()).trim();
        cur.fromLobby = String.valueOf(lFrom.getText()).trim();
        cur.toLobby = String.valueOf(lTo.getText()).trim();
        try { cur.uncertaintyMs = Integer.parseInt(String.valueOf(unc.getText()).trim()); } catch (NumberFormatException e) { cur.uncertaintyMs = 0; }
    }

    private void saveRevision(boolean delete) {
        if (cur == null) return;
        readFields();
        if (!delete) {
            long hi = session.endElapsedNs > 0 ? session.endElapsedNs : session.lastFlushElapsedNs;
            String problem = com.gilteuim.logger.core.EventBounds.validate(cur.tStartNs, cur.tEndNs, session.startElapsedNs, hi);
            if (problem != null) {
                new AlertDialog.Builder(this).setTitle("저장할 수 없음").setMessage(problem + "\n경계를 세션 구간 안으로 조정하세요.")
                        .setPositiveButton(android.R.string.ok, null).show();
                return;
            }
        }
        if (delete) cur.kind = "deleted";
        cur.source = audioSynced ? "sync_audio_edit" : "edit";
        cur.revision = EventRevisions.nextRevision(allRevs, cur.eventId);
        cur.rowId = 0;
        dao.insertEvent(cur);
        try { SessionFiles.writeEventsLocked(new File(session.folderPath), () -> dao.events(session.sessionId)); }
        catch (IOException e) { Toast.makeText(this, "events.csv 쓰기 실패: " + e.getMessage(), Toast.LENGTH_LONG).show(); }
        String id = cur.eventId;
        reload(delete ? null : id);
        Toast.makeText(this, delete ? "삭제 표식 revision 추가" : "revision 저장", Toast.LENGTH_SHORT).show();
    }

    private void addEvent() {
        long endNs = session.endElapsedNs > 0 ? session.endElapsedNs : session.lastFlushElapsedNs;
        long mid = session.startElapsedNs + (long) (timeline.centerTime() * 1e9);
        EventEntity e = new EventEntity();
        e.eventId = UUID.randomUUID().toString();
        e.sessionId = session.sessionId;
        e.revision = 1;
        e.kind = "ordinary";
        e.tStartNs = Math.min(mid, endNs);
        e.tEndNs = Math.min(mid + 10_000_000_000L, endNs);
        e.carry = session.carry == null ? "" : session.carry;
        e.source = "edit";
        dao.insertEvent(e);
        try { SessionFiles.writeEventsLocked(new File(session.folderPath), () -> dao.events(session.sessionId)); } catch (IOException ignored) { }
        reload(e.eventId);
    }

    private void audioDialog() {
        if (cur == null) return;
        if (session.syncStartNs == 0) { Toast.makeText(this, "이 세션에는 시작 동기음 기록이 없습니다.", Toast.LENGTH_LONG).show(); return; }
        View v = LayoutInflater.from(this).inflate(R.layout.dialog_audio_sync, null);
        TextInputEditText bs = v.findViewById(R.id.a_beep_start), be = v.findViewById(R.id.a_beep_end),
                us = v.findViewById(R.id.a_utt_start), ue = v.findViewById(R.id.a_utt_end);
        new AlertDialog.Builder(this).setTitle(R.string.audio_sync).setView(v)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.save, (d, w) -> {
                    double rbs = TimeConv.parseSeconds(String.valueOf(bs.getText()));
                    double rbe = TimeConv.parseSeconds(String.valueOf(be.getText()));
                    double rus = TimeConv.parseSeconds(String.valueOf(us.getText()));
                    double rue = TimeConv.parseSeconds(String.valueOf(ue.getText()));
                    if (Double.isNaN(rbs) || Double.isNaN(rus)) {
                        Toast.makeText(this, "시작 동기음과 시작 발화 시각은 필수", Toast.LENGTH_LONG).show();
                        return;
                    }
                    double endBeep = Double.isNaN(rbe) || session.syncEndNs == 0 ? -1 : rbe;
                    cur.tStartNs = TimeConv.audioToElapsedNs(rus, rbs, endBeep, session.syncStartNs, session.syncEndNs);
                    if (!Double.isNaN(rue)) cur.tEndNs = TimeConv.audioToElapsedNs(rue, rbs, endBeep, session.syncStartNs, session.syncEndNs);
                    if (cur.tEndNs < cur.tStartNs) cur.tEndNs = cur.tStartNs;
                    audioSynced = true;
                    if (endBeep < 0 && "0".equals(String.valueOf(unc.getText()))) unc.setText("500");
                    else if ("0".equals(String.valueOf(unc.getText()))) unc.setText("300");
                    updateTimes();
                    for (EventEntity e : current) if (e.eventId.equals(cur.eventId)) { e.tStartNs = cur.tStartNs; e.tEndNs = cur.tEndNs; }
                    refreshBands();
                    timeline.centerOn(rel(cur.tStartNs));
                }).show();
    }
}
