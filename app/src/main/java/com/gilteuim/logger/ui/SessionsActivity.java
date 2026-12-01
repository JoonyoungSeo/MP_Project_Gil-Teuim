package com.gilteuim.logger.ui;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.FileProvider;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.ZipExporter;
import com.gilteuim.logger.core.TimeConv;
import com.gilteuim.logger.data.AppDao;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.SessionEntity;
import com.google.android.material.snackbar.Snackbar;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class SessionsActivity extends BaseActivity {
    private AppDao dao;
    private final List<SessionEntity> items = new ArrayList<>();
    private final Set<String> checked = new HashSet<>();
    private RecyclerView list;
    private static final String STATE_ZIP = "pending_zip";
    private File lastZip;

    @Override protected void onSaveInstanceState(android.os.Bundle out) {
        super.onSaveInstanceState(out);
        if (lastZip != null) out.putString(STATE_ZIP, lastZip.getAbsolutePath());
    }

    private final ActivityResultLauncher<String> createDoc =
            registerForActivityResult(new ActivityResultContracts.CreateDocument("application/zip"), this::copyZipTo);

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_sessions);
        // 문서 선택기가 열린 동안 액티비티가 재생성돼도 복사할 ZIP 경로를 되살린다
        if (b != null && b.getString(STATE_ZIP) != null) lastZip = new File(b.getString(STATE_ZIP));
        setSupportActionBar(findViewById(R.id.toolbar));
        enableUp();
        dao = AppDatabase.get(this).dao();
        list = findViewById(R.id.list);
        list.setLayoutManager(new LinearLayoutManager(this));
        list.setAdapter(new Adapter());
        findViewById(R.id.btn_zip).setOnClickListener(v -> makeZip());
    }

    private final android.os.Handler refreshHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable refreshTick = new Runnable() {
        @Override public void run() {
            reloadList();
            boolean anyRecording = false;
            for (SessionEntity s : items) if (isRecording(s)) anyRecording = true;
            if (anyRecording) refreshHandler.postDelayed(this, 2000);
        }
    };

    private void reloadList() {
        items.clear();
        items.addAll(dao.sessions());
        list.getAdapter().notifyDataSetChanged();
    }

    @Override protected void onResume() {
        super.onResume();
        refreshHandler.post(refreshTick);
    }

    @Override protected void onPause() {
        super.onPause();
        refreshHandler.removeCallbacks(refreshTick);
    }

    private final java.util.concurrent.ExecutorService io = java.util.concurrent.Executors.newSingleThreadExecutor();
    private volatile boolean busy;

    private void setBusy(boolean b, String msg) {
        busy = b;
        findViewById(R.id.btn_zip).setEnabled(!b);
        if (msg != null) Snackbar.make(list, msg, b ? Snackbar.LENGTH_INDEFINITE : Snackbar.LENGTH_SHORT).show();
    }

    private boolean alive() { return !isFinishing() && !isDestroyed(); }

    @Override protected void onDestroy() {
        io.shutdown();
        super.onDestroy();
    }

    /** ZIP 생성(수십만 행 압축)은 작업 스레드에서 수행하고 완료만 UI 로 되돌린다. */
    private void makeZip() {
        if (busy) return;
        List<File> dirs = new ArrayList<>();
        List<String> selectedIds = new ArrayList<>();
        for (SessionEntity s : items) {
            if (checked.contains(s.sessionId) && !isRecording(s)) {
                dirs.add(new File(s.folderPath));
                selectedIds.add(s.sessionId);
            }
        }
        if (dirs.isEmpty()) { Snackbar.make(list, R.string.select_sessions, Snackbar.LENGTH_SHORT).show(); return; }
        File exp = getExternalFilesDir("exports");
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String name = dirs.size() == 1 ? "gilteuim_" + dirs.get(0).getName().substring(0, 8) + "_" + ts + ".zip"
                : "gilteuim_multi" + dirs.size() + "_" + ts + ".zip";
        File out = new File(exp, name);
        setBusy(true, getString(R.string.zip_working));
        io.execute(() -> {
            String err = null;
            try {
                // Room 에 확정된 늦은 알림 확인·편집 이벤트를 빠짐없이 포함하기 위해 내보내기 직전 events.csv 를 직렬 재생성한다.
                for (String sid : selectedIds) {
                    if (!com.gilteuim.logger.detect.FacilityManager.writeSessionEventsLocked(this, sid)) {
                        throw new java.io.IOException("events.csv 동기화 실패: " + sid);
                    }
                }
                ZipExporter.zip(dirs.toArray(new File[0]), out);
            } catch (Exception e) {
                err = String.valueOf(e.getMessage());
            }
            final String error = err;
            runOnUiThread(() -> {
                if (!alive()) return;
                setBusy(false, null);
                if (error != null) {
                    Snackbar.make(list, "ZIP 실패: " + error, Snackbar.LENGTH_LONG).show();
                    return;
                }
                lastZip = out;
                Snackbar.make(list, getString(R.string.zip_done, out.getName()), Snackbar.LENGTH_LONG).show();
                new AlertDialog.Builder(this).setTitle(getString(R.string.zip_done, out.getName())).setMessage(out.getAbsolutePath()
                                + "\n\nadb pull " + out.getAbsolutePath())
                        .setPositiveButton(R.string.save_to, (d, w) -> createDoc.launch(out.getName()))
                        .setNeutralButton(R.string.share, (d, w) -> share(out))
                        .setNegativeButton(R.string.cancel, null).show();
            });
        });
    }

    /** SAF 문서 공급자가 느릴 수 있으므로 복사도 작업 스레드에서 수행. */
    private void copyZipTo(Uri uri) {
        if (uri == null) return;
        if (lastZip == null || !lastZip.isFile()) {
            Snackbar.make(list, "저장 실패: 복사할 ZIP 을 찾을 수 없습니다. ZIP 을 다시 만드세요.", Snackbar.LENGTH_LONG).show();
            return;
        }
        if (busy) return;
        final File src = lastZip;
        setBusy(true, getString(R.string.zip_saving));
        io.execute(() -> {
            String err = null;
            try (InputStream in = new FileInputStream(src); OutputStream o = getContentResolver().openOutputStream(uri)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
            } catch (Exception e) {
                err = String.valueOf(e.getMessage());
            }
            final String error = err;
            runOnUiThread(() -> {
                if (!alive()) return;
                setBusy(false, null);
                Snackbar.make(list, error == null ? "저장됨" : "저장 실패: " + error, error == null ? Snackbar.LENGTH_SHORT : Snackbar.LENGTH_LONG).show();
            });
        });
    }

    private void share(File f) {
        Uri u = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", f);
        Intent i = new Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM, u)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivity(Intent.createChooser(i, getString(R.string.share))); } catch (ActivityNotFoundException ignored) { }
    }

    /** 서비스가 아직 파일을 쓰고 있는 세션: 삭제·편집·내보내기 금지. */
    private static boolean isRecording(SessionEntity s) {
        return "recording".equals(s.status);
    }

    private void blocked() {
        Snackbar.make(list, R.string.session_recording_blocked, Snackbar.LENGTH_SHORT).show();
    }

    private void confirmDelete(SessionEntity s) {
        if (isRecording(s)) { blocked(); return; }
        String when = TimeConv.kst(s.startWallMs).substring(0, 19).replace('T', ' ');
        new AlertDialog.Builder(this).setTitle(getString(R.string.delete_session_title, s.sessionId.substring(0, 8)))
                .setMessage(getString(R.string.delete_session_detail, when, String.valueOf(s.buildingName), s.status)
                        + "\n\n" + getString(R.string.delete_session_q))
                .setPositiveButton(R.string.delete, (d, w) -> {
                    deleteRec(new File(s.folderPath));
                    dao.deleteEvents(s.sessionId);
                    dao.deleteSession(s.sessionId);
                    onResume();
                }).setNegativeButton(R.string.cancel, null).show();
    }

    private static void deleteRec(File f) {
        File[] c = f.listFiles();
        if (c != null) for (File x : c) deleteRec(x);
        f.delete();
    }

    private class Adapter extends RecyclerView.Adapter<VH> {
        @NonNull @Override public VH onCreateViewHolder(@NonNull ViewGroup p, int t) {
            return new VH(LayoutInflater.from(p.getContext()).inflate(R.layout.item_session, p, false));
        }

        @Override public void onBindViewHolder(@NonNull VH h, int pos) {
            SessionEntity s = items.get(pos);
            long dur = s.endElapsedNs > 0 ? (s.endElapsedNs - s.startElapsedNs) / 1_000_000_000L : 0;
            h.title.setText(TimeConv.kst(s.startWallMs).substring(0, 19).replace('T', ' ') + " · " + s.buildingName);
            h.sub.setText("ID " + s.sessionId.substring(0, 8) + " · " + s.status + " · " + dur / 60 + "분 " + dur % 60 + "초 · " + s.carry + "\n센서 "
                    + (s.accRows + s.gyrRows + s.magRows + s.grvRows + s.prsRows) + "행 · Wi-Fi " + s.wifiRows
                    + "행 · 공백>0.5s " + s.gapOver500msCount + " · 최대 공백 " + s.maxGapMs + "ms");
            boolean rec = isRecording(s);
            if (rec) checked.remove(s.sessionId);
            h.check.setOnCheckedChangeListener(null);
            h.check.setEnabled(!rec);
            h.check.setChecked(!rec && checked.contains(s.sessionId));
            h.check.setOnCheckedChangeListener((b, c) -> { if (c) checked.add(s.sessionId); else checked.remove(s.sessionId); });
            h.itemView.setOnClickListener(v -> { if (rec) { blocked(); return; } startActivity(new Intent(SessionsActivity.this, EditorActivity.class)
                    .putExtra(EditorActivity.EXTRA_SESSION, s.sessionId)); });
            h.itemView.setOnLongClickListener(v -> { confirmDelete(s); return true; });
        }

        @Override public int getItemCount() { return items.size(); }
    }

    private static class VH extends RecyclerView.ViewHolder {
        final TextView title, sub;
        final CheckBox check;
        VH(View v) {
            super(v);
            title = v.findViewById(R.id.item_title);
            sub = v.findViewById(R.id.item_sub);
            check = v.findViewById(R.id.item_check);
        }
    }
}
