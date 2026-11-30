package com.gilteuim.logger.core;

import java.util.Arrays;

/** 센서 스트림 통계: 실효 Hz=(n−1)/경과초, 간격 중앙값/p95/최대, 0.5 s 초과 공백, 수신 지연. */
public final class StreamStats {
    private long[] intervalsNs = new long[1024];
    private long[] latenciesNs = new long[1024];
    private int nInt = 0, nLat = 0;
    private long n = 0;
    private long firstEvent = Long.MIN_VALUE, lastEvent = Long.MIN_VALUE;
    private long gapOverThresholdCount = 0, maxGapNs = 0, coveredNs = 0;
    private final long gapThresholdNs;
    private final boolean keepSamples;

    public StreamStats(long gapThresholdNs, boolean keepSamples) {
        this.gapThresholdNs = gapThresholdNs;
        this.keepSamples = keepSamples;
    }
    public StreamStats() { this(500_000_000L, true); }
    /** 수집 중 사용: 분포용 배열을 저장하지 않고 개수·최대 공백·공백 수만 유지. */
    public static StreamStats lite() { return new StreamStats(500_000_000L, false); }

    public synchronized void add(long tEventNs, long tRecvNs) {
        n++;
        if (firstEvent == Long.MIN_VALUE) firstEvent = tEventNs;
        else {
            long d = tEventNs - lastEvent;
            if (keepSamples) {
                if (nInt == intervalsNs.length) intervalsNs = Arrays.copyOf(intervalsNs, nInt * 2);
                intervalsNs[nInt++] = d;
            }
            if (d > maxGapNs) maxGapNs = d;
            if (d > gapThresholdNs) gapOverThresholdCount++; else coveredNs += d;
        }
        lastEvent = tEventNs;
        if (!keepSamples) return;
        if (nLat == latenciesNs.length) latenciesNs = Arrays.copyOf(latenciesNs, nLat * 2);
        latenciesNs[nLat++] = tRecvNs - tEventNs;
    }

    public synchronized long count() { return n; }
    /** 임계(0.5 s) 이하 간격만 '관측된 시간'으로 합산한 값. 중간에 센서가 잠든 구간은 포함되지 않는다. */
    public synchronized long coveredNs() { return coveredNs; }
    /** 첫/마지막 t_event (샘플이 없으면 Long.MIN_VALUE). */
    public synchronized long firstEventNs() { return firstEvent; }
    public synchronized long lastEventNs() { return lastEvent; }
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
