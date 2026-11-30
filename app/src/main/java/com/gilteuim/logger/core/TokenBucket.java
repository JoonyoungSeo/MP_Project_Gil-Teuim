package com.gilteuim.logger.core;

import java.util.ArrayDeque;

/**
 * 토큰 버킷(용량 = maxInWindow). 소비한 토큰은 정확히 windowMs 뒤에 개별 반환되므로
 * 임의의 windowMs 구간에서 허용 횟수가 maxInWindow 를 넘지 않음이 엄밀히 보장된다.
 * 시각은 호출자가 주입(단조 ms)하므로 단위 테스트 가능.
 */
public final class TokenBucket {
    private final int maxInWindow;
    private final long windowMs;
    private final ArrayDeque<Long> grants = new ArrayDeque<>();

    public TokenBucket(int maxInWindow, long windowMs) {
        this.maxInWindow = maxInWindow;
        this.windowMs = windowMs;
    }

    private void purge(long nowMs) {
        while (!grants.isEmpty()) {
            long g = grants.peekFirst();
            // g > now: 재부팅 등으로 시계가 되돌아간 기록은 버린다.
            if (nowMs - g >= windowMs || g > nowMs) grants.pollFirst(); else break;
        }
    }

    public synchronized boolean tryAcquire(long nowMs) {
        purge(nowMs);
        if (grants.size() >= maxInWindow) return false;
        grants.addLast(nowMs);
        return true;
    }

    public synchronized boolean canAcquire(long nowMs) {
        purge(nowMs);
        return grants.size() < maxInWindow;
    }

    /** 다음 토큰이 반환되기까지 남은 ms (이미 가능하면 0). */
    public synchronized long msUntilAvailable(long nowMs) {
        purge(nowMs);
        if (grants.size() < maxInWindow) return 0;
        return Math.max(0, grants.peekFirst() + windowMs - nowMs);
    }

    public synchronized long[] snapshot() {
        long[] a = new long[grants.size()];
        int i = 0;
        for (Long g : grants) a[i++] = g;
        return a;
    }

    public synchronized void restore(long[] values) {
        grants.clear();
        for (long v : values) grants.addLast(v);
    }
}
