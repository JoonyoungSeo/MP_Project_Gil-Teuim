package com.gilteuim.logger.collect;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener2;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import com.gilteuim.logger.core.Csv;
import com.gilteuim.logger.core.StreamStats;

import java.io.IOException;

/**
 * 전용 HandlerThread 에서 센서 수신 → 값 복사 → StringBuilder 버퍼 → 1.5 s 마다 BufferedWriter flush.
 * 측정 시각 = SensorEvent.timestamp, 수신 시각 = elapsedRealtimeNanos().
 */
public final class SensorRecorder implements SensorEventListener2 {
    public static final int[] TYPES = {Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE,
            Sensor.TYPE_MAGNETIC_FIELD, Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_PRESSURE};
    public static final String[] NAMES = {"ACC", "GYR", "MAG", "GRV", "PRS"};
    public static final int[] PERIOD_US = {10_000, 10_000, 10_000, 10_000, 100_000};
    private static final int[] NCOMP = {3, 3, 3, 4, 1};
    private static final long FLUSH_MS = 1500;

    public final SensorManager sm;
    private final java.io.Writer out; // null 이면 통계만(진단)
    private final long maxReportLatencyUs;
    private final boolean keepSamples;
    private final HandlerThread thread = new HandlerThread("sensor-rec");
    private Handler handler;
    private final StringBuilder buf = new StringBuilder(1 << 16);
    public final StreamStats[] stats = new StreamStats[5];
    public final long[] rows = new long[5];
    public final boolean[] available = new boolean[5];
    private final Sensor[] sensors = new Sensor[5];
    private volatile boolean running;
    private final Runnable flusher = new Runnable() {
        @Override public void run() {
            flushNow();
            if (running && handler != null) handler.postDelayed(this, FLUSH_MS);
        }
    };
    public volatile long lastRecvNs = 0;
    public volatile IOException writeError;
    /** 첫 쓰기 실패 시 센서(핸들러) 스레드에서 1회 호출. 서비스가 수집을 중단하고 사용자에게 알린다. */
    public volatile Runnable errorHook;
    private volatile java.util.concurrent.CountDownLatch flushLatch;
    /** 이벤트마다 호출되는 가벼운 훅(진단 종료 판정용). 센서 스레드에서 실행. */
    public volatile Runnable eventHook;

    /** 실시간 감지 모드용 선택적 샘플 콜백(기본 null: 수집 모드 동작 변경 없음). 센서 스레드에서 실행. */
    public interface SampleListener {
        void onSample(int sensorIdx, long tEventNs, long tRecvNs, float v0, float v1, float v2, float v3);
    }
    public volatile SampleListener sampleListener;

    public SensorRecorder(SensorManager sm, java.io.Writer out, long maxReportLatencyUs) {
        this(sm, out, maxReportLatencyUs, true);
    }

    public SensorRecorder(SensorManager sm, java.io.Writer out, long maxReportLatencyUs, boolean keepSamples) {
        this.sm = sm;
        this.keepSamples = keepSamples;
        this.out = out;
        this.maxReportLatencyUs = maxReportLatencyUs;
        for (int i = 0; i < 5; i++) stats[i] = keepSamples ? new StreamStats() : StreamStats.lite();
    }

    public void start() {
        thread.start();
        handler = new Handler(thread.getLooper());
        running = true;
        for (int i = 0; i < 5; i++) {
            Sensor s = sm.getDefaultSensor(TYPES[i]);
            sensors[i] = s;
            if (s == null) continue;
            available[i] = sm.registerListener(this, s, PERIOD_US[i], (int) maxReportLatencyUs, handler);
        }
        handler.postDelayed(flusher, FLUSH_MS);
    }

    /**
     * 등록된 상태에서 하드웨어 FIFO 를 flush 하고(배칭 지연 1 s 에서 남은 샘플 회수) 완료를 기다린 뒤
     * 리스너를 해제하고 버퍼를 마지막으로 쓴 다음 스레드를 종료한다.
     */
    public void stop() {
        int expected = 0;
        for (boolean b : available) if (b) expected++;
        if (expected > 0) {
            flushLatch = new java.util.concurrent.CountDownLatch(expected);
            try {
                if (sm.flush(this)) flushLatch.await(2500, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (Throwable ignored) { }
        }
        running = false;
        sm.unregisterListener(this);
        if (handler != null) {
            final Object lock = new Object();
            final boolean[] done = {false};
            handler.post(() -> {
                flushNow();
                synchronized (lock) { done[0] = true; lock.notifyAll(); }
            });
            synchronized (lock) {
                long end = SystemClock.uptimeMillis() + 3000;
                while (!done[0] && SystemClock.uptimeMillis() < end) {
                    try { lock.wait(200); } catch (InterruptedException e) { break; }
                }
            }
        }
        thread.quitSafely();
    }

    @Override public void onFlushCompleted(Sensor sensor) {
        java.util.concurrent.CountDownLatch l = flushLatch;
        if (l != null) l.countDown();
    }

    private void flushNow() {
        if (out == null || buf.length() == 0 || writeError != null) { buf.setLength(0); return; }
        try {
            out.write(buf.toString());
            out.flush();
        } catch (IOException e) {
            writeError = e;
            Runnable h = errorHook;
            if (h != null) h.run();
        }
        buf.setLength(0);
    }

    @Override public void onSensorChanged(SensorEvent e) {
        long recv = SystemClock.elapsedRealtimeNanos();
        int idx = -1;
        int t = e.sensor.getType();
        for (int i = 0; i < 5; i++) if (TYPES[i] == t) { idx = i; break; }
        if (idx < 0) return;
        rows[idx]++;
        lastRecvNs = recv;
        stats[idx].add(e.timestamp, recv);
        Runnable hook = eventHook;
        if (hook != null) hook.run();
        if (out != null) Csv.sensorRow(buf, NAMES[idx], e.timestamp, recv, e.values, NCOMP[idx], e.accuracy);
        SampleListener sl = sampleListener;
        if (sl != null) {
            float v0 = e.values.length > 0 ? e.values[0] : 0f;
            float v1 = e.values.length > 1 ? e.values[1] : 0f;
            float v2 = e.values.length > 2 ? e.values[2] : 0f;
            float v3 = e.values.length > 3 ? e.values[3]
                    : (idx == 3 ? (float) com.gilteuim.logger.detect.engine.CausalPreprocessor.reconstructQw(v0, v1, v2) : 0f);
            sl.onSample(idx, e.timestamp, recv, v0, v1, v2, v3);
        }
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    public long totalRows() { long s = 0; for (long r : rows) s += r; return s; }
    public long totalGaps() { long s = 0; for (StreamStats st : stats) s += st.gapCount(); return s; }
    public double maxGapMs() { double m = 0; for (StreamStats st : stats) m = Math.max(m, st.maxGapMs()); return m; }
    public Sensor sensor(int i) { return sensors[i]; }
}
