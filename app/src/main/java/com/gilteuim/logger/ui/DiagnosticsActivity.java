package com.gilteuim.logger.ui;

import android.Manifest;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.FileProvider;

import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.AppState;
import com.gilteuim.logger.collect.DeviceInfo;
import com.gilteuim.logger.collect.ZipExporter;
import com.gilteuim.logger.diag.DiagInfo;
import com.gilteuim.logger.diag.DiagState;
import com.gilteuim.logger.diag.DiagnosticService;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.TextInputEditText;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class DiagnosticsActivity extends BaseActivity {
    private final Handler h = new Handler(Looper.getMainLooper());
    private TextView status, results;
    private RadioGroup latGroup;
    private MaterialSwitch swWake, swSensors;
    private TextInputEditText minutes;
    private Runnable pending;
    private static final String STATE_ZIP = "pending_zip";
    private File lastZip;

    @Override protected void onSaveInstanceState(android.os.Bundle out) {
        super.onSaveInstanceState(out);
        if (lastZip != null) out.putString(STATE_ZIP, lastZip.getAbsolutePath());
    }

    private final ActivityResultLauncher<String[]> perm =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), r -> { if (pending != null) pending.run(); pending = null; });
    private final ActivityResultLauncher<String> createDoc =
            registerForActivityResult(new ActivityResultContracts.CreateDocument("application/zip"), this::copyTo);

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (DiagState.running) {
                long el = (SystemClock.elapsedRealtimeNanos() - DiagState.startElapsedNs) / 1_000_000_000L;
                status.setText(String.format(Locale.US, "실행 중: %s  %d / %d s", DiagState.mode, el, DiagState.plannedSec));
            } else if (AppState.detecting) {
                status.setText("실시간 감지 실행 중 — 진단을 실행하려면 먼저 감지를 중지하세요.");
            } else {
                status.setText("대기 · " + DiagState.message);
            }
            showResults();
            h.postDelayed(this, 1000);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_diagnostics);
        // 문서 선택기가 열린 동안 액티비티가 재생성돼도 복사할 ZIP 경로를 되살린다
        if (b != null && b.getString(STATE_ZIP) != null) lastZip = new File(b.getString(STATE_ZIP));
        setSupportActionBar(findViewById(R.id.toolbar));
        enableUp();
        status = findViewById(R.id.diag_status);
        results = findViewById(R.id.diag_results);
        latGroup = findViewById(R.id.diag_lat);
        swWake = findViewById(R.id.diag_wake);
        swSensors = findViewById(R.id.diag_sensors);
        minutes = findViewById(R.id.diag_minutes);
        findViewById(R.id.btn_info).setOnClickListener(v -> saveInfo());
        findViewById(R.id.btn_rate).setOnClickListener(v -> run("rate"));
        findViewById(R.id.btn_screen).setOnClickListener(v -> run("screen"));
        findViewById(R.id.btn_wifi).setOnClickListener(v -> run("wifi"));
        findViewById(R.id.btn_cancel).setOnClickListener(v -> startService(new Intent(this, DiagnosticService.class).setAction(DiagnosticService.ACTION_CANCEL)));
        findViewById(R.id.btn_export).setOnClickListener(v -> export());
    }

    @Override protected void onResume() { super.onResume(); h.post(refresh); }
    @Override protected void onPause() { super.onPause(); h.removeCallbacks(refresh); }

    private void saveInfo() {
        try {
            File f = DiagInfo.write(this, "info", DiagInfo.snapshot(this));
            Toast.makeText(this, "저장: " + f.getName(), Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "실패: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void run(String mode) {
        if (DiagState.running) { Toast.makeText(this, "이미 실행 중", Toast.LENGTH_SHORT).show(); return; }
        if (AppState.collecting) { Toast.makeText(this, "수집 세션 중에는 진단을 실행할 수 없습니다.", Toast.LENGTH_SHORT).show(); return; }
        if (AppState.detecting) { Toast.makeText(this, "실시간 감지 중에는 진단을 실행할 수 없습니다. 먼저 감지를 중지하세요.", Toast.LENGTH_LONG).show(); return; }
        List<String> need = new ArrayList<>();
        for (String p : new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.POST_NOTIFICATIONS})
            if (!DeviceInfo.has(this, p)) need.add(p);
        Runnable go = () -> launch(mode);
        if (need.isEmpty()) go.run(); else { pending = go; perm.launch(need.toArray(new String[0])); }
    }

    private void launch(String mode) {
        int mins = 15;
        try { mins = Integer.parseInt(String.valueOf(minutes.getText()).trim()); } catch (NumberFormatException ignored) { }
        long lat = latGroup.getCheckedRadioButtonId() == R.id.diag_lat1 ? 1_000_000L : 0L;
        Intent i = new Intent(this, DiagnosticService.class).setAction(DiagnosticService.ACTION_START)
                .putExtra(DiagnosticService.EXTRA_MODE, mode)
                .putExtra(DiagnosticService.EXTRA_LATENCY_US, lat)
                .putExtra(DiagnosticService.EXTRA_WAKELOCK, swWake.isChecked())
                .putExtra(DiagnosticService.EXTRA_SENSORS_ON, swSensors.isChecked())
                .putExtra(DiagnosticService.EXTRA_MINUTES, Math.max(1, mins));
        DiagState.message = "시작 요청";
        if (DeviceInfo.hasLocationPermission(this)) startForegroundService(i); else startService(i);
        if ("screen".equals(mode)) Toast.makeText(this, "이제 화면을 끄고 " + mins + "분 뒤에 켜세요.", Toast.LENGTH_LONG).show();
        if ("wifi".equals(mode)) Toast.makeText(this, "약 2분 20초간 이 화면을 켜 두세요(전경 요청 측정).", Toast.LENGTH_LONG).show();
    }

    private File[] jsonFiles() {
        File[] fs = DiagInfo.dir(this).listFiles((d, n) -> n.endsWith(".json"));
        if (fs == null) return new File[0];
        Arrays.sort(fs);
        return fs;
    }

    private void showResults() {
        StringBuilder sb = new StringBuilder();
        File[] fs = jsonFiles();
        for (int i = fs.length - 1; i >= 0 && i >= fs.length - 8; i--) sb.append(summary(fs[i])).append("\n\n");
        results.setText(sb.length() == 0 ? "저장된 결과 없음" : sb.toString().trim());
    }

    static String summary(File f) {
        try {
            JSONObject o = new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            String kind = o.optString("kind");
            StringBuilder sb = new StringBuilder("▸ " + f.getName() + "\n");
            if ("info".equals(kind)) {
                JSONObject d = o.getJSONObject("device");
                sb.append(d.optString("model")).append(" · SDK ").append(d.optInt("sdk_int")).append(" · One UI ")
                        .append(d.optString("one_ui")).append(" · target ").append(d.optInt("target_sdk"))
                        .append("\n절전 예외=").append(d.optBoolean("battery_optimization_ignored"))
                        .append(" · RTT feature=").append(o.getJSONObject("wifi").optBoolean("feature_wifi_rtt"))
                        .append(" avail=").append(o.getJSONObject("wifi").optBoolean("rtt_is_available"));
            } else if ("wifi".equals(kind)) {
                JSONArray rq = o.getJSONArray("scan_requests");
                for (int i = 0; i < rq.length(); i++) {
                    JSONObject r = rq.getJSONObject(i);
                    sb.append(String.format(Locale.US, "t=%.0fs ok=%s 결과=%s 갱신=%s 나이=%sms\n", r.optDouble("t_offset_s"),
                            r.opt("start_scan_returned"), r.opt("result_broadcast"), r.opt("updated"), r.opt("newest_age_ms")));
                }
                sb.append("수동 수신 ").append(o.optInt("passive_broadcast_count")).append("회");
            } else {
                sb.append(String.format(Locale.US, "latency=%dus wake=%s %s분 · 배터리 %d→%d%%(%+dpp) · 화면꺼짐 %.0fs\n",
                        o.optLong("max_report_latency_us"), o.optBoolean("wake_lock"), String.format("%.1f", o.optDouble("elapsed_sec") / 60),
                        o.optInt("battery_start_pct"), o.optInt("battery_end_pct"), o.optInt("battery_delta_pp"), o.optDouble("screen_off_total_sec")));
                JSONArray st = o.optJSONArray("streams");
                if (st != null) for (int i = 0; i < st.length(); i++) {
                    JSONObject s = st.getJSONObject(i);
                    sb.append(String.format(Locale.US, "%s n=%d %.1fHz med=%.1f p95=%.1f maxgap=%.0fms gaps>0.5s=%d 커버리지=%.1f%% 꼬리=%.0fms%s\n", s.optString("sensor"),
                            s.optLong("n"), s.optDouble("effective_hz"), s.optDouble("interval_median_ms"), s.optDouble("interval_p95_ms"),
                            s.optDouble("max_gap_incl_edges_ms", s.optDouble("max_gap_ms")), s.optLong("gaps_over_500ms_incl_edges", s.optLong("gaps_over_500ms")),
                            s.optDouble("coverage_pct", 100), s.optDouble("tail_gap_ms", 0), s.optBoolean("no_samples") ? " [샘플 없음]" : ""));
                }
            }
            return sb.toString().trim();
        } catch (Exception e) {
            return "▸ " + f.getName() + " (읽기 실패)";
        }
    }

    /** 결과 JSON 전체 + 요약 CSV 를 ZIP(exports/)으로 묶어 저장/공유. */
    private void export() {
        File[] fs = jsonFiles();
        if (fs.length == 0) { Toast.makeText(this, "내보낼 결과가 없습니다.", Toast.LENGTH_SHORT).show(); return; }
        File exp = getExternalFilesDir("exports");
        exp.mkdirs();
        File out = new File(exp, "diagnostics_" + DiagInfo.stamp() + ".zip");
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(out))) {
            for (File f : fs) {
                z.putNextEntry(new ZipEntry(f.getName()));
                z.write(java.nio.file.Files.readAllBytes(f.toPath()));
                z.closeEntry();
            }
            z.putNextEntry(new ZipEntry("diagnostics_summary.csv"));
            z.write(summaryCsv(fs).getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
        } catch (Exception e) {
            Toast.makeText(this, "ZIP 실패: " + e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        lastZip = out;
        new androidx.appcompat.app.AlertDialog.Builder(this).setTitle("진단 결과 ZIP")
                .setMessage(out.getAbsolutePath() + "\n\nadb pull " + out.getAbsolutePath())
                .setPositiveButton(R.string.save_to, (d, w) -> createDoc.launch(out.getName()))
                .setNeutralButton(R.string.share, (d, w) -> {
                    Uri u = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", out);
                    startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("application/zip")
                            .putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), getString(R.string.share)));
                })
                .setNegativeButton(R.string.cancel, null).show();
    }

    private void copyTo(Uri uri) {
        if (uri == null) return;
        if (lastZip == null || !lastZip.isFile()) {
            Toast.makeText(this, "저장 실패: 복사할 ZIP 을 찾을 수 없습니다. 다시 내보내세요.", Toast.LENGTH_LONG).show();
            return;
        }
        try (InputStream in = new FileInputStream(lastZip); OutputStream o = getContentResolver().openOutputStream(uri)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
            Toast.makeText(this, "저장됨", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "저장 실패: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    static String summaryCsv(File[] fs) {
        StringBuilder sb = new StringBuilder("file,kind,latency_us,wake_lock,sensors_on,elapsed_sec,screen_off_sec,sensor,n,effective_hz,interval_median_ms,interval_p95_ms,max_gap_ms,gaps_over_500ms,latency_median_ms,latency_p95_ms,latency_max_ms,coverage_pct,head_gap_ms,tail_gap_ms,max_gap_incl_edges_ms,gaps_over_500ms_incl_edges,no_samples,battery_start,battery_end,battery_delta_pp\n");
        for (File f : fs) {
            try {
                JSONObject o = new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
                if (!o.has("battery_start_pct")) continue; // info 스냅샷은 제외
                String head = f.getName() + "," + o.optString("kind") + "," + o.optLong("max_report_latency_us") + ","
                        + o.optBoolean("wake_lock") + "," + o.optBoolean("sensors_on") + "," + o.optDouble("elapsed_sec") + ","
                        + o.optDouble("screen_off_total_sec") + ",";
                String batt = "," + o.optInt("battery_start_pct") + "," + o.optInt("battery_end_pct") + "," + o.optInt("battery_delta_pp") + "\n";
                JSONArray st = o.optJSONArray("streams");
                if (st == null || st.length() == 0) {
                    // 센서 OFF 기준선(대기 배터리) / Wi-Fi 런: 런 단위 행 하나 (센서 열은 비움)
                    // head 뒤 센서 관련 16개 열(sensor…no_samples)을 비우고 배터리 열만 채운다
                    sb.append(head).append(",,,,,,,,,,,,,,,").append(batt);
                    continue;
                }
                for (int i = 0; i < st.length(); i++) {
                    JSONObject s = st.getJSONObject(i);
                    sb.append(head).append(s.optString("sensor")).append(',').append(s.optLong("n")).append(',').append(s.optDouble("effective_hz")).append(',')
                            .append(s.optDouble("interval_median_ms")).append(',').append(s.optDouble("interval_p95_ms")).append(',')
                            .append(s.optDouble("max_gap_ms")).append(',').append(s.optLong("gaps_over_500ms")).append(',')
                            .append(s.optDouble("latency_median_ms")).append(',').append(s.optDouble("latency_p95_ms")).append(',')
                            .append(s.optDouble("latency_max_ms")).append(',').append(s.optDouble("coverage_pct")).append(',')
                            .append(s.optDouble("head_gap_ms")).append(',').append(s.optDouble("tail_gap_ms")).append(',')
                            .append(s.optDouble("max_gap_incl_edges_ms")).append(',').append(s.optLong("gaps_over_500ms_incl_edges")).append(',')
                            .append(s.optBoolean("no_samples")).append(batt);
                }
            } catch (Exception ignored) { }
        }
        return sb.toString();
    }
}
