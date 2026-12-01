package com.gilteuim.logger.detect.engine;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code analysis/decoding.py} 의 1:1 순수 Java 이식(배치 및 실시간 스트리밍 동치).
 * - 창별 양성 클래스 선택 (p_c >= threshold_c, 동시 만족 시 높은 확률)
 * - 연속 창 묶기 (t_start <= prev_t_end + 1 ms)
 * - 같은 수단의 인접 구간 중 공백 <= max_merge_gap_s 병합
 * - 길이 < min_duration_s 구간 제거
 */
public final class EventDecoder {
    private EventDecoder() {}

    public static final int IDX_NEITHER = 0;
    public static final int IDX_ELEVATOR = 1;
    public static final int IDX_ESCALATOR = 2;

    public static final class DecodedEvent {
        public final String kind; // "elevator" or "escalator"
        public final long tStartNs;
        public final long tEndNs;
        public final double score;
        public final int nWindows;
        public final long tConfirmNs;

        public DecodedEvent(String kind, long tStartNs, long tEndNs, double score, int nWindows, long tConfirmNs) {
            this.kind = kind;
            this.tStartNs = tStartNs;
            this.tEndNs = tEndNs;
            this.score = score;
            this.nWindows = nWindows;
            this.tConfirmNs = tConfirmNs;
        }
    }

    private static final class Run {
        final String kind;
        final long tStartNs;
        long tEndNs;
        double scoreSum;
        int nWindows;
        long tConfirmNs = -1;

        Run(String kind, long tStartNs, long tEndNs, double score, long minDurNs) {
            this.kind = kind;
            this.tStartNs = tStartNs;
            this.tEndNs = tEndNs;
            this.scoreSum = score;
            this.nWindows = 1;
            if (tEndNs - tStartNs >= minDurNs) this.tConfirmNs = tEndNs;
        }

        void extend(long winEndNs, double score, long minDurNs) {
            this.tEndNs = winEndNs;
            this.scoreSum += score;
            this.nWindows++;
            if (this.tConfirmNs < 0 && (winEndNs - tStartNs) >= minDurNs) {
                this.tConfirmNs = winEndNs;
            }
        }

        DecodedEvent toEventIfValid(long minDurNs) {
            if (tEndNs - tStartNs < minDurNs) return null;
            long confirm = tConfirmNs >= 0 ? tConfirmNs : tEndNs;
            return new DecodedEvent(kind, tStartNs, tEndNs, scoreSum / nWindows, nWindows, confirm);
        }
    }

    private static String pickLabel(double[] probs, ModelSpec.DecodingParams params, double[] outScore) {
        double pEv = probs[IDX_ELEVATOR];
        double pEs = probs[IDX_ESCALATOR];
        boolean candEv = pEv >= params.probThresholdElevator;
        boolean candEs = pEs >= params.probThresholdEscalator;
        if (candEv && candEs) {
            if (pEv >= pEs) {
                outScore[0] = pEv;
                return "elevator";
            } else {
                outScore[0] = pEs;
                return "escalator";
            }
        } else if (candEv) {
            outScore[0] = pEv;
            return "elevator";
        } else if (candEs) {
            outScore[0] = pEs;
            return "escalator";
        } else {
            outScore[0] = 0.0;
            return "neither";
        }
    }

    /** 전체 세션 창 확률 배열을 한 번에 디코딩(analysis/decoding.py 와 완전 동치). */
    public static List<DecodedEvent> decodeBatch(long[] tStarts, long[] tEnds, double[][] probs,
                                                 ModelSpec.DecodingParams params) {
        StreamingDecoder dec = new StreamingDecoder(params);
        List<DecodedEvent> out = new ArrayList<>();
        for (int i = 0; i < tStarts.length; i++) {
            DecodedEvent ev = dec.onWindow(tStarts[i], tEnds[i], probs[i]);
            if (ev != null) out.add(ev);
        }
        DecodedEvent last = dec.flush();
        if (last != null) out.add(last);
        return out;
    }

    /**
     * 실시간 인과 디코더: {@code decoding.py} 의 배치 병합 규칙과 정확히 같은 사건을 출력한다.
     * 현재 열린 구간이 같은 수단과 병합 불가능해지는 시점(공백 > max_merge_gap_s 또는 반대 수단 시작)이나
     * {@link #flush()} 시점에 확정 사건을 방출한다.
     */
    public static final class StreamingDecoder {
        private final ModelSpec.DecodingParams params;
        private final long maxGapNs;
        private final long minDurNs;
        private final double[] scoreBuf = new double[1];
        private Run pending;

        public StreamingDecoder(ModelSpec.DecodingParams params) {
            this.params = params;
            this.maxGapNs = Math.round(params.maxMergeGapS * 1e9);
            this.minDurNs = Math.round(params.minDurationS * 1e9);
        }

        /** 창 1개를 처리하고, 방금 확정 종료된 사건이 있으면 반환(없으면 null). */
        public DecodedEvent onWindow(long tStartNs, long tEndNs, double[] probs) {
            String lbl = pickLabel(probs, params, scoreBuf);
            double sc = scoreBuf[0];
            DecodedEvent emitted = null;

            if ("elevator".equals(lbl) || "escalator".equals(lbl)) {
                if (pending != null) {
                    boolean sameKind = pending.kind.equals(lbl);
                    long gap = tStartNs - pending.tEndNs;
                    if (sameKind && gap <= maxGapNs) {
                        // 연속(gap <= 1ms)이거나 병합 허용 공백(gap <= maxGapNs) → 기존 구간 연장
                        pending.extend(tEndNs, sc, minDurNs);
                        return null;
                    } else {
                        // 다른 수단이거나 병합 허용 공백 초과 → 이전 구간 확정 방출 후 새 구간 시작
                        emitted = pending.toEventIfValid(minDurNs);
                        pending = new Run(lbl, tStartNs, tEndNs, sc, minDurNs);
                        return emitted;
                    }
                } else {
                    pending = new Run(lbl, tStartNs, tEndNs, sc, minDurNs);
                    return null;
                }
            } else {
                // neither 창: 이 창으로 인해 다음 창이 와도 공백이 maxGapNs 를 초과하게 되면 지금 즉시 방출
                // (다음 창 시작은 >= tEndNs 이므로, (tEndNs - pending.tEndNs) > maxGapNs 이면 병합 불가 확정)
                if (pending != null && (tEndNs - pending.tEndNs) > maxGapNs) {
                    emitted = pending.toEventIfValid(minDurNs);
                    pending = null;
                }
                return emitted;
            }
        }

        /** 현재 진행 중인 열린 탑승 구간의 시작 시각(없으면 -1). */
        public long pendingStartNs() { return pending == null ? -1L : pending.tStartNs; }

        /** 세션 종료 시 남은 미방출 구간을 정리한다. */
        public DecodedEvent flush() {
            if (pending == null) return null;
            DecodedEvent ev = pending.toEventIfValid(minDurNs);
            pending = null;
            return ev;
        }
    }
}
