package com.gilteuim.logger.core;

/**
 * 진단 창(시작~끝) 대비 스트림 커버리지(coverage_pct = 0.5 s 이하 간격으로 관측된 시간 / 창 길이). 센서가 잠들어 마지막 샘플 이후 아무것도 오지 않아도
 * (StreamStats 는 샘플 사이 간격만 보므로) 꼬리 공백을 드러낸다. 샘플이 하나도 없으면 창 전체가 공백.
 */
public final class Coverage {
    public final boolean noSamples;
    public final double headGapMs, tailGapMs, coveragePct, maxGapInclEdgesMs;
    public final long gapsOver500InclEdges;

    private Coverage(boolean noSamples, double head, double tail, double pct, double maxGap, long gaps) {
        this.noSamples = noSamples; headGapMs = head; tailGapMs = tail; coveragePct = pct;
        maxGapInclEdgesMs = maxGap; gapsOver500InclEdges = gaps;
    }

    public static Coverage of(StreamStats s, long winStartNs, long winEndNs) {
        double winMs = Math.max(0, (winEndNs - winStartNs) / 1e6);
        if (s.count() == 0) return new Coverage(true, winMs, winMs, 0, winMs, winMs > 500 ? 1 : 0);
        double head = Math.max(0, (s.firstEventNs() - winStartNs) / 1e6);
        double tail = Math.max(0, (winEndNs - s.lastEventNs()) / 1e6);
        // 첫~끝 span 이 아니라, 0.5 s 이하 간격으로 실제 관측된 시간만 창 길이로 나눈다(중간 수면 구간 제외).
        double pct = winMs <= 0 ? 0 : Math.min(100.0, s.coveredNs() / 1e6 / winMs * 100.0);
        double maxGap = Math.max(s.maxGapMs(), Math.max(head, tail));
        long gaps = s.gapCount() + (head > 500 ? 1 : 0) + (tail > 500 ? 1 : 0);
        return new Coverage(false, head, tail, pct, maxGap, gaps);
    }
}
