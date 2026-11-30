package com.gilteuim.logger.diag;

import android.annotation.SuppressLint;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.hardware.SensorManager;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;

import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.AppState;
import com.gilteuim.logger.collect.DeviceInfo;
import com.gilteuim.logger.collect.Prefs;
import com.gilteuim.logger.collect.SensorRecorder;
import com.gilteuim.logger.collect.WifiScanner;
import com.gilteuim.logger.core.TokenBucket;
import com.gilteuim.logger.core.TimeConv;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;

/**
 * 진단 실행기. 모드:
 *  rate  — 60 s 실효 Hz/지연 (화면 켠 상태)
 *  screen — N분 화면 꺼짐 테스트 (latency × wakelock × sensors_on, 배터리 %p)
 *  wifi  — 전경 0·31·62·93·124 s 능동 스캔 요청 실측
 */
public class DiagnosticService extends Service {
    public static final String ACTION_START = "com.gilteuim.logger.DIAG_START";
    public static final String ACTION_CANCEL = "com.gilteuim.logger.DIAG_CANCEL";
    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_LATENCY_US = "latency_us";
    public static final String EXTRA_WAKELOCK = "wakelock";
    public static final String EXTRA_SENSORS_ON = "sensors_on";
    public static final String EXTRA_MINUTES = "minutes";
    private static final String CH = "diag";
    private static final int NID = 1002;
    private static final String ALARM_ACTION = "com.gilteuim.logger.DIAG_ALARM";
    private static final int[] WIFI_SCHEDULE_S = {0, 31, 62, 93, 124};

    private final Handler main = new Handler(Looper.getMainLooper());
    private String mode;
    private long latencyUs;
    private boolean wakelockOn, sensorsOn;
    private int minutes;
    private long startNs, endNs;
    private long startWallMs;
    private int battStart, battEnd;
    private boolean chargingStart;
    private SensorRecorder recorder;
    private PowerManager.WakeLock wl;
    private boolean fgs, finished;
    private PendingIntent alarmPi;
    private BroadcastReceiver alarmReceiver, screenReceiver, wifiReceiver;
    private long screenOffSinceNs = 0, screenOffTotalNs = 0;
    private int screenOffCount = 0;
    private final JSONArray wifiRequests = new JSONArray();
    private final JSONArray wifiBroadcasts = new JSONArray();
    private int pendingIdx = -1;       // startScan() 이 성공한 요청만 결과 매칭 대상
    private long pendingReqNs = 0;
    private int matchedCount = 0;
    private long prevMaxSeenUs = 0;
    private static final long MATCH_WINDOW_NS = 20_000_000_000L;
    private TokenBucket bucket;

    @Nullable @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent in, int flags, int startId) {
        String a = in == null ? null : in.getAction();
        if (ACTION_CANCEL.equals(a)) { finish(true); return START_NOT_STICKY; }
        if (ACTION_START.equals(a) && !DiagState.running && !AppState.collecting && !AppState.detecting) {
            begin(in);
        } else if (!DiagState.running) {
            if (ACTION_START.equals(a) && AppState.detecting) {
                DiagState.message = "실시간 감지 중에는 진단을 실행할 수 없습니다.";
            }
            if (fgs) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    private void begin(Intent in) {
        Context c = getApplicationContext();
        mode = in.getStringExtra(EXTRA_MODE);
        latencyUs = in.getLongExtra(EXTRA_LATENCY_US, 0);
        wakelockOn = in.getBooleanExtra(EXTRA_WAKELOCK, false);
        sensorsOn = in.getBooleanExtra(EXTRA_SENSORS_ON, true);
        minutes = in.getIntExtra(EXTRA_MINUTES, 15);
        NotificationChannel ch = new NotificationChannel(CH, "진단", NotificationManager.IMPORTANCE_LOW);
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(ch);
        if (DeviceInfo.hasLocationPermission(c)) {
            try {
                ServiceCompat.startForeground(this, NID, notif("진단 실행 중: " + mode), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
                fgs = true;
            } catch (Exception ignored) { fgs = false; }
        }
        DiagState.running = true;
        DiagState.mode = mode;
        startNs = SystemClock.elapsedRealtimeNanos();
        startWallMs = System.currentTimeMillis();
        long durSec = "rate".equals(mode) ? 60 : "wifi".equals(mode) ? 124 + 20 : minutes * 60L;
        if ("screen".equals(mode) && !fgs) {
            DiagState.message = "위치 권한이 없어 화면 꺼짐 테스트를 실행할 수 없습니다.";
            DiagState.running = false;
            stopSelf();
            return;
        }
        endNs = startNs + durSec * 1_000_000_000L;
        DiagState.startElapsedNs = startNs;
        DiagState.plannedSec = durSec;
        DiagState.message = "실행 중";
        battStart = DiagInfo.batteryPercent(c);
        chargingStart = DiagInfo.charging(c);

        if (wakelockOn) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gilteuim:diag");
            wl.acquire((durSec + 120) * 1000L);
        }
        if (!"wifi".equals(mode) && sensorsOn) {
            recorder = new SensorRecorder((SensorManager) getSystemService(SENSOR_SERVICE), null, latencyUs, true);
            recorder.eventHook = () -> { if (SystemClock.elapsedRealtimeNanos() >= endNs) main.post(() -> finish(false)); };
            recorder.start();
        }
        // 화면 상태 추적
        screenReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent i) {
                long now = SystemClock.elapsedRealtimeNanos();
                if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) { screenOffSinceNs = now; screenOffCount++; }
                else if (screenOffSinceNs != 0) { screenOffTotalNs += now - screenOffSinceNs; screenOffSinceNs = 0; }
            }
        };
        IntentFilter sf = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        sf.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(screenReceiver, sf);
        PowerManager pm2 = (PowerManager) getSystemService(POWER_SERVICE);
        if (!pm2.isInteractive()) { screenOffSinceNs = startNs; screenOffCount++; }

        // 종료 알람 (CPU 가 잠든 상태에서도 끝나도록; 부정확 알람 허용)
        alarmReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent i) { main.post(() -> finish(false)); }
        };
        registerReceiver(alarmReceiver, new IntentFilter(ALARM_ACTION), Context.RECEIVER_NOT_EXPORTED);
        alarmPi = PendingIntent.getBroadcast(this, 0, new Intent(ALARM_ACTION).setPackage(getPackageName()), PendingIntent.FLAG_IMMUTABLE);
        ((AlarmManager) getSystemService(ALARM_SERVICE)).setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + durSec * 1000L, alarmPi);
        main.postDelayed(tick, 1000);
        if ("wifi".equals(mode)) startWifi();
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (finished) return;
            if (SystemClock.elapsedRealtimeNanos() >= endNs) { finish(false); return; }
            main.postDelayed(this, 1000);
        }
    };

    // ---- Wi-Fi 스케줄 ----
    private void startWifi() {
        bucket = Prefs.scanBucket(this);
        final WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        wifiReceiver = new BroadcastReceiver() {
            @SuppressLint("MissingPermission") @Override public void onReceive(Context ctx, Intent i) {
                long recv = SystemClock.elapsedRealtimeNanos();
                boolean upd = i.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false);
                JSONObject b = new JSONObject();
                try {
                    b.put("t_offset_s", (recv - startNs) / 1e9);
                    b.put("updated", upd);
                    long maxSeen = 0; int n = 0, mc = 0;
                    try {
                        for (ScanResult r : wm.getScanResults()) { n++; maxSeen = Math.max(maxSeen, r.timestamp); if (Boolean.TRUE.equals(WifiScanner.is80211mc(r))) mc++; }
                    } catch (SecurityException e) { b.put("error", "no_permission"); }
                    b.put("result_count", n);
                    b.put("count_80211mc", mc);
                    b.put("max_seen_us", maxSeen);
                    b.put("newest_age_ms", maxSeen == 0 ? JSONObject.NULL : (recv - maxSeen * 1000L) / 1e6);
                    b.put("timestamp_changed", maxSeen != prevMaxSeenUs);
                    boolean match = pendingIdx >= 0 && (recv - pendingReqNs) <= MATCH_WINDOW_NS;
                    b.put("after_request_idx", match ? pendingIdx : -1);
                    prevMaxSeenUs = maxSeen;
                    if (match) {
                        int mi = pendingIdx;
                        pendingIdx = -1;
                        matchedCount++;
                        JSONObject rq = wifiRequests.getJSONObject(mi);
                        rq.put("result_broadcast", true);
                        rq.put("latency_to_result_ms", (recv - rq.getLong("t_request_ns")) / 1e6);
                        rq.put("updated", upd);
                        rq.put("newest_age_ms", b.get("newest_age_ms"));
                        rq.put("timestamp_changed", b.getBoolean("timestamp_changed"));
                    }
                    wifiBroadcasts.put(b);
                } catch (JSONException ignored) { }
            }
        };
        registerReceiver(wifiReceiver, new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION), Context.RECEIVER_NOT_EXPORTED);
        for (int i = 0; i < WIFI_SCHEDULE_S.length; i++) {
            final int idx = i;
            main.postDelayed(() -> doWifiRequest(wm, idx), WIFI_SCHEDULE_S[i] * 1000L);
        }
    }

    @SuppressLint({"MissingPermission", "deprecation"})
    private void doWifiRequest(WifiManager wm, int idx) {
        if (finished) return;
        JSONObject rq = new JSONObject();
        try {
            long now = SystemClock.elapsedRealtimeNanos();
            rq.put("idx", idx);
            rq.put("planned_offset_s", WIFI_SCHEDULE_S[idx]);
            rq.put("t_offset_s", (now - startNs) / 1e9);
            rq.put("t_request_ns", now);
            boolean fg = AppState.isForeground();
            rq.put("foreground", fg);
            if (!fg) {
                // 전경 측정이 끝났으므로 토큰을 쓰지 않고 건너뛴 요청으로 기록
                rq.put("skipped", "background");
                rq.put("bucket_allowed", JSONObject.NULL);
                rq.put("start_scan_returned", false);
                rq.put("result_broadcast", false);
                wifiRequests.put(rq);
                return;
            }
            boolean allowed = bucket.tryAcquire(SystemClock.elapsedRealtime());
            rq.put("bucket_allowed", allowed);
            if (allowed) {
                Prefs.saveBucket(this);
                try { rq.put("start_scan_returned", wm.startScan()); }
                catch (SecurityException e) { rq.put("start_scan_returned", false); rq.put("error", "no_permission"); }
            } else {
                rq.put("start_scan_returned", false);
            }
            rq.put("result_broadcast", false);
            wifiRequests.put(rq);
            if (rq.optBoolean("start_scan_returned")) { // 수락된 요청만 결과 매칭 대상
                pendingIdx = idx;
                pendingReqNs = now;
            }
        } catch (JSONException ignored) { }
    }

    // ---- 종료/결과 ----
    private void finish(boolean cancelled) {
        if (finished) return;
        finished = true;
        Context c = getApplicationContext();
        main.removeCallbacksAndMessages(null);
        long end = SystemClock.elapsedRealtimeNanos();
        double elapsed = (end - startNs) / 1e9;
        if (screenOffSinceNs != 0) { screenOffTotalNs += end - screenOffSinceNs; screenOffSinceNs = 0; }
        battEnd = DiagInfo.batteryPercent(c);
        JSONObject o = new JSONObject();
        try {
            o.put("kind", mode);
            o.put("cancelled", cancelled);
            o.put("start_kst", TimeConv.kst(startWallMs));
            o.put("planned_sec", DiagState.plannedSec);
            o.put("elapsed_sec", elapsed);
            o.put("device_model", android.os.Build.MODEL);
            o.put("sdk_int", android.os.Build.VERSION.SDK_INT);
            o.put("max_report_latency_us", latencyUs);
            o.put("wake_lock", wakelockOn);
            o.put("sensors_on", recorder != null);
            o.put("battery_start_pct", battStart);
            o.put("battery_end_pct", battEnd);
            o.put("battery_delta_pp", battEnd - battStart);
            o.put("charging_at_start", chargingStart);
            o.put("charging_at_end", DiagInfo.charging(c));
            o.put("screen_off_total_sec", screenOffTotalNs / 1e9);
            o.put("screen_off_count", screenOffCount);
            o.put("battery_note", "배터리 %p 변화가 0 이면 해상도 미달(표시 1%p 단위)로 판단.");
            if (recorder != null) {
                recorder.stop();
                JSONArray st = new JSONArray();
                for (int i = 0; i < 5; i++) {
                    JSONObject s = DiagInfo.statsJson(SensorRecorder.NAMES[i], recorder.stats[i], startNs, end);
                    s.put("available", recorder.available[i]);
                    st.put(s);
                }
                o.put("streams", st);
            }
            if ("wifi".equals(mode)) {
                o.put("scan_requests", wifiRequests);
                o.put("scan_broadcasts", wifiBroadcasts);
                o.put("passive_broadcast_count", wifiBroadcasts.length() - matchedCount);
                o.put("wifi_info", DiagInfo.wifiInfo(c));
            }
            File f = DiagInfo.write(c, mode, o);
            DiagState.lastFile = f.getAbsolutePath();
            DiagState.message = cancelled ? "취소됨 (부분 결과 저장)" : "완료";
        } catch (JSONException | IOException e) {
            DiagState.message = "결과 저장 실패: " + e.getMessage();
        }
        cleanup();
    }

    private void cleanup() {
        for (BroadcastReceiver r : new BroadcastReceiver[]{alarmReceiver, screenReceiver, wifiReceiver}) {
            if (r != null) try { unregisterReceiver(r); } catch (IllegalArgumentException ignored) { }
        }
        if (alarmPi != null) ((AlarmManager) getSystemService(ALARM_SERVICE)).cancel(alarmPi);
        if (wl != null && wl.isHeld()) wl.release();
        DiagState.running = false;
        if (fgs) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override public void onDestroy() {
        if (!finished && DiagState.running) finish(true);
        super.onDestroy();
    }

    private Notification notif(String text) {
        Intent stop = new Intent(this, DiagnosticService.class).setAction(ACTION_CANCEL);
        return new NotificationCompat.Builder(this, CH).setSmallIcon(R.drawable.ic_stat_collect)
                .setContentTitle("길트임 진단").setContentText(text).setOngoing(true)
                .addAction(0, "취소", PendingIntent.getService(this, 2, stop, PendingIntent.FLAG_IMMUTABLE))
                .build();
    }
}
