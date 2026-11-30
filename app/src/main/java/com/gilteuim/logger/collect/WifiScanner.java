package com.gilteuim.logger.collect;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.gilteuim.logger.core.ApIdHasher;
import com.gilteuim.logger.core.Csv;
import com.gilteuim.logger.core.TokenBucket;

import java.io.IOException;
import java.io.Writer;
import java.util.List;

/**
 * 수동 SCAN_RESULTS_AVAILABLE 수신은 항상, 능동 startScan 은 토큰 버킷(120 s 내 ≤4)을 통과하고
 * 앱이 전경일 때만 요청한다(배경 능동 요청 0회). 실패·빈 결과·거절도 scans.csv 에 기록.
 */
public final class WifiScanner {
    public static final long PERIOD_MS = 35_000;
    public static final long STALE_MS = 30_000;
    private static final long REQUEST_TIMEOUT_MS = 20_000;

    private final Context ctx;
    private final WifiManager wm;
    private final Writer wifiOut, scansOut;
    private final ApIdHasher hasher;
    private final TokenBucket bucket;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean running;

    private long scanCounter = 0;
    private long pendingId = -1, pendingReqNs = 0;
    private String pendingSource = "active";
    private long lastResultRecvNs = 0;
    public volatile int scanRecords = 0;
    public volatile long wifiRows = 0;
    public volatile int activeRequests = 0;
    /** wifi.csv / scans.csv 쓰기 실패 여부(서비스가 세션을 aborted 로 표시). */
    public volatile boolean writeFailed = false;
    /** 첫 쓰기 실패 시 1회 호출(서비스가 수집을 중단하고 알린다). */
    public volatile Runnable errorHook;

    /** 실시간 감지 모드용 선택적 Wi-Fi 관측 콜백(기본 null: 수집 모드 동작 변경 없음). */
    public interface ObsListener {
        void onObservation(long tRecvNs, long tSeenUs, String apId, int rssiDbm);
    }
    public volatile ObsListener obsListener;

    private void fail() {
        if (!writeFailed) {
            writeFailed = true;
            Runnable h = errorHook;
            if (h != null) h.run();
        }
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            onResults(i.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false));
        }
    };

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!running) return;
            checkTimeout();
            if (AppState.isForeground()) requestScan("periodic");
            handler.postDelayed(this, PERIOD_MS);
        }
    };

    public WifiScanner(Context ctx, Writer wifiOut, Writer scansOut) {
        this.ctx = ctx.getApplicationContext();
        this.wm = (WifiManager) this.ctx.getSystemService(Context.WIFI_SERVICE);
        this.wifiOut = wifiOut;
        this.scansOut = scansOut;
        this.hasher = Prefs.hasher(ctx);
        this.bucket = Prefs.scanBucket(ctx);
        // 시작 시점 한 번 요청해 첫 관측을 확보(버킷 허용 시)
    }

    public void start() {
        running = true;
        ctx.registerReceiver(receiver, new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION),
                Context.RECEIVER_NOT_EXPORTED);
        handler.postDelayed(tick, 1000);
    }

    public void stop() {
        running = false;
        handler.removeCallbacksAndMessages(null);
        try { ctx.unregisterReceiver(receiver); } catch (IllegalArgumentException ignored) { }
        checkTimeout();
        if (pendingId >= 0) {
            writeScan(pendingId, pendingReqNs, -1, pendingSource, false, "aborted_at_stop");
            pendingId = -1;
        }
    }

    /** [시작] 마킹 시: 마지막 관측이 30 s 이상 지났으면 1회 요청. */
    public void requestIfStale() {
        long now = SystemClock.elapsedRealtimeNanos();
        if (lastResultRecvNs == 0 || (now - lastResultRecvNs) / 1_000_000L >= STALE_MS) requestScan("mark");
    }

    /** "로비 도착" 버튼: 신선한 스캔 확보용. 토큰 버킷 준수, scans.csv source=lobby_mark. 결과 문자열은 UI 표시용. */
    public String requestLobbyMark() {
        return requestScan("lobby_mark");
    }

    @SuppressLint({"MissingPermission", "deprecation"})
    private String requestScan(String why) {
        final String src = "lobby_mark".equals(why) ? "lobby_mark" : "active";
        if (wm == null) return "wifi_unavailable";
        if (!AppState.isForeground()) return "background_no_active_scan";
        if (pendingId >= 0) {
            // 이미 진행 중인 요청의 결과가 곧 도착 → 그 결과를 lobby_mark 로 표시
            if ("lobby_mark".equals(src)) pendingSource = src;
            return "pending";
        }
        long nowNs = SystemClock.elapsedRealtimeNanos();
        long nowMs = SystemClock.elapsedRealtime();
        long id = ++scanCounter;
        if (!bucket.tryAcquire(nowMs)) {
            writeScan(id, nowNs, -1, src, false, "bucket_denied");
            return "bucket_denied:" + (bucket.msUntilAvailable(nowMs) / 1000 + 1) + "s";
        }
        Prefs.saveBucket(ctx);
        activeRequests++;
        boolean ok;
        try {
            ok = wm.startScan();
        } catch (SecurityException e) {
            writeScan(id, nowNs, -1, src, false, "no_permission");
            return "no_permission";
        }
        if (!ok) {
            writeScan(id, nowNs, -1, src, false, "startscan_false");
            return "startscan_false";
        }
        pendingId = id;
        pendingReqNs = nowNs;
        pendingSource = src;
        return "requested";
    }

    private void checkTimeout() {
        if (pendingId >= 0 && (SystemClock.elapsedRealtimeNanos() - pendingReqNs) / 1_000_000L > REQUEST_TIMEOUT_MS) {
            writeScan(pendingId, pendingReqNs, -1, pendingSource, false, "timeout");
            pendingId = -1;
        }
    }

    @SuppressLint("MissingPermission")
    private void onResults(boolean updated) {
        long recv = SystemClock.elapsedRealtimeNanos();
        long id;
        String source;
        long reqNs;
        if (pendingId >= 0) {
            id = pendingId; source = pendingSource; reqNs = pendingReqNs; pendingId = -1;
        } else {
            id = ++scanCounter; source = "passive"; reqNs = -1;
        }
        List<ScanResult> list = null;
        String status = "ok";
        try {
            list = wm.getScanResults();
        } catch (SecurityException e) {
            status = "no_permission";
        }
        if (list != null && list.isEmpty()) status = DeviceInfo.locationEnabled(ctx) ? "empty" : "empty_location_off";
        lastResultRecvNs = recv;
        writeScan(id, reqNs, recv, source, updated, status);
        if (list != null) {
            StringBuilder sb = wifiOut != null ? new StringBuilder() : null;
            ObsListener ol = obsListener;
            for (ScanResult r : list) {
                String bssid = r.BSSID;
                if (bssid == null) continue;
                String apId = hasher.hash(bssid);
                if (ol != null) ol.onObservation(recv, r.timestamp, apId, r.level);
                if (sb != null) {
                    boolean mc = Boolean.TRUE.equals(is80211mc(r));
                    sb.append(Csv.wifiRow(id, recv, r.timestamp, apId, r.level, r.frequency, mc));
                }
                wifiRows++;
            }
            if (wifiOut != null && sb != null) {
                synchronized (wifiOut) {
                    try { wifiOut.write(sb.toString()); wifiOut.flush(); } catch (IOException e) { fail(); }
                }
            }
        }
    }

    public static Boolean is80211mc(ScanResult r) {
        try { return r.is80211mcResponder(); } catch (Throwable t) { return false; }
    }

    private void writeScan(long id, long reqNs, long recvNs, String source, boolean updated, String status) {
        scanRecords++;
        if (scansOut == null) return;
        synchronized (scansOut) {
            try { scansOut.write(Csv.scanRow(id, reqNs, recvNs, source, updated, status)); scansOut.flush(); }
            catch (IOException e) { fail(); }
        }
    }
}
