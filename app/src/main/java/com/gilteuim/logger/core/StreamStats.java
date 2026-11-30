package com.gilteuim.logger.core;

import java.util.Arrays;

/** 센서 스트림 통계: 실효 Hz=(n−1)/경과초, 간격 중앙값/p95/최대, 0.5 s 초과 공백, 수신 지연. */
public final class StreamStats {
    private long[] intervalsNs = new long[1024];
    private long[] latenciesNs = new long[1024];
    private int nInt = 0, nLat = 0;
    private long n = 0;
    private long firstEvent = Long.MIN_VALUE, lastEvent = Long.MIN_VALUE;
    private long gapOverThresholdCount = 0, maxGapNs = 0;
    private final long gapThresholdNs;

    public StreamStats(long gapThresholdNs) { this.gapThresholdNs = gapThresholdNs; }
    public StreamStats() { this(500_000_000L); }

    public synchronized void add(long tEventNs, long tRecvNs) {
        n++;
        if (firstEvent == Long.MIN_VALUE) firstEvent = tEventNs;
        else {
            long d = tEventNs - lastEvent;
            if (nInt == intervalsNs.length) intervalsNs = Arrays.copyOf(intervalsNs, nInt * 2);
            intervalsNs[nInt++] = d;
            if (d > maxGapNs) maxGapNs = d;
            if (d > gapThresholdNs) gapOverThresholdCount++;
        }
        lastEvent = tEventNs;
        if (nLat == latenciesNs.length) latenciesNs = Arrays.copyOf(latenciesNs, nLat * 2);
        latenciesNs[nLat++] = tRecvNs - tEventNs;
    }

    public synchronized long count() { return n; }
    public synchronized long gapCount() { return gapOverThresholdCount; }
    public synchronized double maxGapMs() { return maxGapNs / 1e6; }

    public synchronized double effectiveHz() {
        if (n < 2) return 0;
        double sec = (lastEvent - firstEvent) / 1e9;
        return sec <= 0 ? 0 : (n - 1) / sec;
    }

    public synchronized double intervalMedianMs() { return pct(intervalsNs, nInt, 0.5) / 1e6; }
    public synchronized double intervalP95Ms() { return pct(intervalsNs, nInt, 0.95) / 1e6; }
    public synchronized double latencyMedianMs() { return pct(latenciesNs, nLat, 0.5) / 1e6; }
    public synchronized double latencyP95Ms() { return pct(latenciesNs, nLat, 0.95) / 1e6; }
    public synchronized double latencyMaxMs() { return pct(latenciesNs, nLat, 1.0) / 1e6; }

    /** nearest-rank 백분위. */
    public static double pct(long[] a, int len, double p) {
        if (len == 0) return 0;
        long[] c = Arrays.copyOf(a, len);
        Arrays.sort(c);
        int idx = (int) Math.ceil(p * len) - 1;
        if (idx < 0) idx = 0;
        if (idx >= len) idx = len - 1;
        return c[idx];
    }
}
