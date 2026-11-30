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
    private long lastResultRecvNs = 0;
    public volatile int scanRecords = 0;
    public volatile long wifiRows = 0;
    public volatile int activeRequests = 0;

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
            writeScan(pendingId, pendingReqNs, -1, "active", false, "aborted_at_stop");
            pendingId = -1;
        }
    }

    /** [시작] 마킹 시: 마지막 관측이 30 s 이상 지났으면 1회 요청. */
    public void requestIfStale() {
        long now = SystemClock.elapsedRealtimeNanos();
        if (lastResultRecvNs == 0 || (now - lastResultRecvNs) / 1_000_000L >= STALE_MS) requestScan("mark");
    }

    @SuppressLint({"MissingPermission", "deprecation"})
    private void requestScan(String why) {
        if (wm == null || pendingId >= 0) return;
        if (!AppState.isForeground()) return;
        long nowNs = SystemClock.elapsedRealtimeNanos();
        long nowMs = SystemClock.elapsedRealtime();
        long id = ++scanCounter;
        if (!bucket.tryAcquire(nowMs)) {
            writeScan(id, nowNs, -1, "active", false, "bucket_denied");
            return;
        }
        Prefs.saveBucket(ctx);
        activeRequests++;
        boolean ok;
        try {
            ok = wm.startScan();
        } catch (SecurityException e) {
            writeScan(id, nowNs, -1, "active", false, "no_permission");
            return;
        }
        if (!ok) {
            writeScan(id, nowNs, -1, "active", false, "startscan_false");
            return;
        }
        pendingId = id;
        pendingReqNs = nowNs;
    }

    private void checkTimeout() {
        if (pendingId >= 0 && (SystemClock.elapsedRealtimeNanos() - pendingReqNs) / 1_000_000L > REQUEST_TIMEOUT_MS) {
            writeScan(pendingId, pendingReqNs, -1, "active", false, "timeout");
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
            id = pendingId; source = "active"; reqNs = pendingReqNs; pendingId = -1;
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
            StringBuilder sb = new StringBuilder();
            for (ScanResult r : list) {
                String bssid = r.BSSID;
                if (bssid == null) continue;
                boolean mc = Boolean.TRUE.equals(is80211mc(r));
                sb.append(Csv.wifiRow(id, recv, r.timestamp, hasher.hash(bssid), r.level, r.frequency, mc));
                wifiRows++;
            }
            synchronized (wifiOut) {
                try { wifiOut.write(sb.toString()); wifiOut.flush(); } catch (IOException ignored) { }
            }
        }
    }

    public static Boolean is80211mc(ScanResult r) {
        try { return r.is80211mcResponder(); } catch (Throwable t) { return false; }
    }

    private void writeScan(long id, long reqNs, long recvNs, String source, boolean updated, String status) {
        scanRecords++;
        synchronized (scansOut) {
            try { scansOut.write(Csv.scanRow(id, reqNs, recvNs, source, updated, status)); scansOut.flush(); }
            catch (IOException ignored) { }
        }
    }
}
