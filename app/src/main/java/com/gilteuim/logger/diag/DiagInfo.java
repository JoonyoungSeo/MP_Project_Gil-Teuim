package com.gilteuim.logger.diag;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.SensorManager;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiManager;
import android.net.wifi.rtt.WifiRttManager;
import android.os.BatteryManager;
import android.os.SystemClock;

import com.gilteuim.logger.collect.DeviceInfo;
import com.gilteuim.logger.collect.SensorRecorder;
import com.gilteuim.logger.collect.WifiScanner;
import com.gilteuim.logger.core.StreamStats;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** 진단 공용: 기기 스냅샷, 통계 JSON, 배터리, 결과 파일 쓰기. */
public final class DiagInfo {
    private DiagInfo() {}

    public static File dir(Context c) {
        File d = c.getExternalFilesDir("diagnostics");
        if (d == null) d = new File(c.getFilesDir(), "diagnostics");
        d.mkdirs();
        return d;
    }

    public static String stamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }

    public static int batteryPercent(Context c) {
        BatteryManager bm = (BatteryManager) c.getSystemService(Context.BATTERY_SERVICE);
        return bm == null ? -1 : bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
    }

    public static boolean charging(Context c) {
        Intent i = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        return i != null && i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
    }

    public static JSONObject statsJson(String name, StreamStats s) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("sensor", name);
        o.put("n", s.count());
        o.put("effective_hz", round(s.effectiveHz(), 3));
        o.put("interval_median_ms", round(s.intervalMedianMs(), 3));
        o.put("interval_p95_ms", round(s.intervalP95Ms(), 3));
        o.put("max_gap_ms", round(s.maxGapMs(), 1));
        o.put("gaps_over_500ms", s.gapCount());
        o.put("latency_median_ms", round(s.latencyMedianMs(), 3));
        o.put("latency_p95_ms", round(s.latencyP95Ms(), 3));
        o.put("latency_max_ms", round(s.latencyMaxMs(), 3));
        return o;
    }

    /** 창(시작~끝) 대비 커버리지까지 포함: 센서가 잠들어 꼬리가 비는 경우, 샘플이 하나도 없는 경우도 공백으로 드러낸다. */
    public static JSONObject statsJson(String name, StreamStats s, long winStartNs, long winEndNs) throws JSONException {
        JSONObject o = statsJson(name, s);
        com.gilteuim.logger.core.Coverage c = com.gilteuim.logger.core.Coverage.of(s, winStartNs, winEndNs);
        o.put("no_samples", c.noSamples);
        o.put("head_gap_ms", round(c.headGapMs, 1));
        o.put("tail_gap_ms", round(c.tailGapMs, 1));
        o.put("coverage_pct", round(c.coveragePct, 2));
        o.put("max_gap_incl_edges_ms", round(c.maxGapInclEdgesMs, 1));
        o.put("gaps_over_500ms_incl_edges", c.gapsOver500InclEdges);
        return o;
    }

    private static double round(double v, int d) {
        double m = Math.pow(10, d);
        return Math.round(v * m) / m;
    }

    @SuppressLint("MissingPermission")
    public static JSONObject wifiInfo(Context c) throws JSONException {
        JSONObject o = new JSONObject();
        PackageManager pm = c.getPackageManager();
        boolean rttFeature = pm.hasSystemFeature(PackageManager.FEATURE_WIFI_RTT);
        o.put("feature_wifi_rtt", rttFeature);
        WifiRttManager rtt = (WifiRttManager) c.getSystemService(Context.WIFI_RTT_RANGING_SERVICE);
        o.put("rtt_manager_present", rtt != null);
        o.put("rtt_is_available", rtt != null && rtt.isAvailable());
        WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        o.put("wifi_enabled", wm != null && wm.isWifiEnabled());
        o.put("location_enabled", DeviceInfo.locationEnabled(c));
        try {
            List<ScanResult> l = wm.getScanResults();
            int mc = 0;
            for (ScanResult r : l) if (Boolean.TRUE.equals(WifiScanner.is80211mc(r))) mc++;
            o.put("cached_scan_result_count", l.size());
            o.put("cached_80211mc_responders", mc);
        } catch (SecurityException e) {
            o.put("cached_scan_result_count", JSONObject.NULL);
            o.put("scan_error", "no_permission");
        }
        return o;
    }

    /** 1) 정적 스냅샷(기기·권한·센서·Wi-Fi). */
    public static JSONObject snapshot(Context c) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("kind", "info");
        o.put("generated_kst", com.gilteuim.logger.core.TimeConv.kst(System.currentTimeMillis()));
        o.put("device", DeviceInfo.device(c));
        o.put("permissions", DeviceInfo.permissions(c));
        o.put("battery_percent", batteryPercent(c));
        o.put("charging", charging(c));
        SensorManager sm = (SensorManager) c.getSystemService(Context.SENSOR_SERVICE);
        JSONArray arr = new JSONArray();
        for (int i = 0; i < SensorRecorder.TYPES.length; i++) {
            JSONObject so = DeviceInfo.sensorProps(sm, SensorRecorder.TYPES[i], SensorRecorder.NAMES[i]);
            so.put("requested_period_us", SensorRecorder.PERIOD_US[i]);
            arr.put(so);
        }
        o.put("sensors", arr);
        o.put("wifi", wifiInfo(c));
        return o;
    }

    public static File write(Context c, String mode, JSONObject o) throws IOException {
        File f = new File(dir(c), "diag_" + stamp() + "_" + mode + ".json");
        try (OutputStreamWriter w = new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8)) {
            w.write(o.toString(2));
        } catch (JSONException e) {
            throw new IOException(e);
        }
        return f;
    }

    public static long nowNs() { return SystemClock.elapsedRealtimeNanos(); }
}
