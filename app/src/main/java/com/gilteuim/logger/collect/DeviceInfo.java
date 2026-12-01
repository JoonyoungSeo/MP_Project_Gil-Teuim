package com.gilteuim.logger.collect;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.location.LocationManager;
import android.os.Build;
import android.os.PowerManager;

import com.gilteuim.logger.BuildConfig;
import com.gilteuim.logger.core.OneUiVersion;

import org.json.JSONException;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** 기기·권한·센서 속성 JSON (session.json 과 진단 화면 공용). */
public final class DeviceInfo {
    private DeviceInfo() {}

    public static final String[] PERMISSIONS = {
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_WIFI_STATE, Manifest.permission.CHANGE_WIFI_STATE,
            Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.FOREGROUND_SERVICE,
            "android.permission.FOREGROUND_SERVICE_LOCATION"};

    /** 시스템 속성 조회(숨김 API 리플렉션; 막히면 null). */
    public static String sysProp(String key) {
        try {
            Class<?> c = Class.forName("android.os.SystemProperties");
            Method m = c.getMethod("get", String.class);
            String v = (String) m.invoke(null, key);
            return (v == null || v.isEmpty()) ? null : v;
        } catch (Throwable t) {
            return null;
        }
    }

    public static int semPlatformInt() {
        try {
            Field f = Build.VERSION.class.getField("SEM_PLATFORM_INT");
            return f.getInt(null);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 자동 판별 One UI 버전. 실패 시 null (사용자 입력 사용). */
    public static String oneUiAuto() {
        String v = OneUiVersion.fromProp(sysProp("ro.build.version.oneui"));
        if (v == null) v = OneUiVersion.fromSemPlatformInt(semPlatformInt());
        return v;
    }

    public static String oneUi(Context c) {
        String a = oneUiAuto();
        if (a != null) return a;
        String m = Prefs.sp(c).getString(Prefs.K_ONEUI, "");
        return m.isEmpty() ? null : m;
    }

    public static boolean has(Context c, String perm) {
        return c.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean hasLocationPermission(Context c) {
        return has(c, Manifest.permission.ACCESS_FINE_LOCATION);
    }

    public static boolean hasBackgroundLocationPermission(Context c) {
        return has(c, Manifest.permission.ACCESS_BACKGROUND_LOCATION);
    }

    public static boolean locationEnabled(Context c) {
        LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        return lm != null && lm.isLocationEnabled();
    }

    public static JSONObject permissions(Context c) throws JSONException {
        JSONObject o = new JSONObject();
        for (String p : PERMISSIONS) {
            o.put(p.substring(p.lastIndexOf('.') + 1), has(c, p));
        }
        o.put("LOCATION_SETTING_ON", locationEnabled(c));
        return o;
    }

    public static boolean ignoringBatteryOptimizations(Context c) {
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(c.getPackageName());
    }

    public static JSONObject device(Context c) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("manufacturer", Build.MANUFACTURER);
        o.put("model", Build.MODEL);
        o.put("device", Build.DEVICE);
        o.put("fingerprint", Build.FINGERPRINT);
        o.put("sdk_int", Build.VERSION.SDK_INT);
        o.put("android_release", Build.VERSION.RELEASE);
        o.put("security_patch", Build.VERSION.SECURITY_PATCH);
        o.put("one_ui", oneUi(c) == null ? JSONObject.NULL : oneUi(c));
        o.put("one_ui_auto", oneUiAuto() == null ? JSONObject.NULL : oneUiAuto());
        o.put("one_ui_prop_raw", sysProp("ro.build.version.oneui") == null ? JSONObject.NULL : sysProp("ro.build.version.oneui"));
        o.put("sem_platform_int", semPlatformInt());
        o.put("app_version", BuildConfig.VERSION_NAME);
        o.put("app_version_code", BuildConfig.VERSION_CODE);
        o.put("target_sdk", c.getApplicationInfo().targetSdkVersion);
        o.put("battery_optimization_ignored", ignoringBatteryOptimizations(c));
        return o;
    }

    /** 센서 속성(+wake-up 변형 존재). */
    public static JSONObject sensorProps(SensorManager sm, int type, String name) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("name_key", name);
        Sensor s = sm.getDefaultSensor(type);
        o.put("present", s != null);
        if (s != null) {
            o.put("vendor", s.getVendor());
            o.put("name", s.getName());
            o.put("version", s.getVersion());
            o.put("min_delay_us", s.getMinDelay());
            o.put("max_delay_us", s.getMaxDelay());
            o.put("fifo_max_event_count", s.getFifoMaxEventCount());
            o.put("fifo_reserved_event_count", s.getFifoReservedEventCount());
            o.put("is_wake_up", s.isWakeUpSensor());
            o.put("resolution", s.getResolution());
            o.put("max_range", s.getMaximumRange());
            o.put("reporting_mode", s.getReportingMode());
        }
        Sensor w = sm.getDefaultSensor(type, true);
        o.put("wakeup_variant_present", w != null && w.isWakeUpSensor());
        if (w != null && w.isWakeUpSensor()) o.put("wakeup_variant_name", w.getName());
        return o;
    }
}
