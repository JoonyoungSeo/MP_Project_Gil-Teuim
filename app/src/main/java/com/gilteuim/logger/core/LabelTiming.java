package com.gilteuim.logger.core;

/** 한 번의 버튼 입력에 고정된 설정. 센서와 같은 elapsedRealtimeNanos 기준이다. */
public final class LabelTiming {
    public static final int MAX_SECONDS = 10;
    public static final long SECOND = 1_000_000_000L;
    public static final long GUARD_NS = 800_000_000L;

    public final long pressedNs;
    public final int delay, trim;
    public final long startNs;

    public LabelTiming(long pressedNs, int delay, int trim) {
        if (delay < 0 || delay > MAX_SECONDS || trim < 0 || trim > MAX_SECONDS) {
            throw new IllegalArgumentException("Invalid label timing");
        }
        this.pressedNs = pressedNs;
        this.delay = delay;
        this.trim = trim;
        startNs = pressedNs + delay * SECOND;
    }

    public boolean adjusted() { return delay != 0 || trim != 0; }

    public long durationNs(long now) {
        return now - startNs - trim * SECOND;
    }

    public boolean canEnd(long now) { return durationNs(now) >= GUARD_NS; }

    public long endNs(long now) {
        if (!canEnd(now)) throw new IllegalStateException("Label too short");
        return now - trim * SECOND;
    }

    public int secondsLeft(long now) {
        long remaining = now < startNs ? startNs - now : GUARD_NS - durationNs(now);
        return (int) ((Math.max(0, remaining) + SECOND - 1) / SECOND);
    }
}
