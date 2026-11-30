package com.gilteuim.logger.detect.engine;

import java.util.Arrays;

/**
 * {@code analysis/preprocess.py} 의 1:1 순수 Java 이식:
 * 100 Hz 격자 리샘플링, 0.5 s 초과 공백 결측(보간 금지), GRV 쿼터니언 반구 정렬 nLERP + 중력 정렬 회전,
 * 인과적 기압 EMA + ZOH, 그리고 결정 시각 이전 샘플만 허용하는 {@code srcMaxNs} 추적.
 */
public final class CausalPreprocessor {
    private CausalPreprocessor() {}

    public static final double GRID_FS_HZ = 100.0;
    public static final long GRID_STEP_NS = 10_000_000L; // 10 ms
    public static final long MAX_GAP_NS = 500_000_000L;  // 0.5 s
    public static final double PRS_EMA_ALPHA = 0.25;
    public static final double GRAVITY_STD = 9.80665;

    /** 원시 센서 샘플 버퍼(단조 증가 timestamp). */
    public static final class RawStream {
        public final int nComp;
        private long[] tEvent;
        private long[] tRecv;
        private double[] vals; // flat [i * nComp + c]
        private int size;

        public RawStream(int nComp, int initialCapacity) {
            this.nComp = nComp;
            int cap = Math.max(16, initialCapacity);
            this.tEvent = new long[cap];
            this.tRecv = new long[cap];
            this.vals = new double[cap * nComp];
        }

        public int size() { return size; }
        public long tEvent(int i) { return tEvent[i]; }
        public long tRecv(int i) { return tRecv[i]; }
        public double val(int i, int c) { return vals[i * nComp + c]; }

        public void add(long tEventNs, long tRecvNs, double v0, double v1, double v2, double v3) {
            if (size == tEvent.length) {
                int next = tEvent.length * 2;
                tEvent = Arrays.copyOf(tEvent, next);
                tRecv = Arrays.copyOf(tRecv, next);
                vals = Arrays.copyOf(vals, next * nComp);
            }
            // 단조성 보장: 극히 드문 역전 샘플은 삽입 정렬로 위치 맞춤(loader.py mergesort 와 동일 효과)
            int pos = size;
            while (pos > 0 && tEvent[pos - 1] > tEventNs) {
                tEvent[pos] = tEvent[pos - 1];
                tRecv[pos] = tRecv[pos - 1];
                System.arraycopy(vals, (pos - 1) * nComp, vals, pos * nComp, nComp);
                pos--;
            }
            tEvent[pos] = tEventNs;
            tRecv[pos] = tRecvNs;
            int base = pos * nComp;
            if (nComp >= 1) vals[base] = v0;
            if (nComp >= 2) vals[base + 1] = v1;
            if (nComp >= 3) vals[base + 2] = v2;
            if (nComp >= 4) vals[base + 3] = v3;
            size++;
        }

        /** {@code keepFromNs} 이전의 오래된 샘플을 정리하되 직전 1개는 경계 보간용으로 보존한다. */
        public void pruneBefore(long keepFromNs) {
            if (size <= 2) return;
            int idx = lowerBound(tEvent, size, keepFromNs);
            int drop = Math.max(0, idx - 2);
            if (drop <= 0) return;
            int rem = size - drop;
            System.arraycopy(tEvent, drop, tEvent, 0, rem);
            System.arraycopy(tRecv, drop, tRecv, 0, rem);
            System.arraycopy(vals, drop * nComp, vals, 0, rem * nComp);
            size = rem;
        }
    }

    /** 인과적 기압 EMA 상태를 세션 시작부터 유지하는 스트림 버퍼. */
    public static final class PressureStream {
        private final long maxGapNs;
        private final double emaAlpha;
        private long[] tEvent = new long[128];
        private double[] raw = new double[128];
        private double[] ema = new double[128];
        private long[] emaAvail = new long[128];
        private int size;

        private double state = Double.NaN;
        private long stateAvail = Long.MAX_VALUE;
        private long prevT = -1;

        public PressureStream(long maxGapNs, double emaAlpha) {
            this.maxGapNs = maxGapNs;
            this.emaAlpha = emaAlpha;
        }

        public int size() { return size; }
        public long tEvent(int i) { return tEvent[i]; }
        public double raw(int i) { return raw[i]; }
        public double ema(int i) { return ema[i]; }
        public long emaAvail(int i) { return emaAvail[i]; }

        public void add(long tEventNs, long tRecvNs, double pHpa) {
            long avail = Math.max(tEventNs, tRecvNs);
            if (!Double.isFinite(pHpa)) {
                state = Double.NaN;
                stateAvail = Long.MAX_VALUE;
            } else if (!Double.isFinite(state) || (prevT >= 0 && (tEventNs - prevT) > maxGapNs)) {
                state = pHpa;
                stateAvail = avail;
            } else {
                state = emaAlpha * pHpa + (1.0 - emaAlpha) * state;
                stateAvail = Math.max(stateAvail, avail);
            }
            if (Double.isFinite(pHpa)) prevT = tEventNs;

            if (size == tEvent.length) {
                int next = tEvent.length * 2;
                tEvent = Arrays.copyOf(tEvent, next);
                raw = Arrays.copyOf(raw, next);
                ema = Arrays.copyOf(ema, next);
                emaAvail = Arrays.copyOf(emaAvail, next);
            }
            tEvent[size] = tEventNs;
            raw[size] = pHpa;
            ema[size] = state;
            emaAvail[size] = stateAvail;
            size++;
        }

        public void pruneBefore(long keepFromNs) {
            if (size <= 2) return;
            int idx = lowerBound(tEvent, size, keepFromNs);
            int drop = Math.max(0, idx - 2);
            if (drop <= 0) return;
            int rem = size - drop;
            System.arraycopy(tEvent, drop, tEvent, 0, rem);
            System.arraycopy(raw, drop, raw, 0, rem);
            System.arraycopy(ema, drop, ema, 0, rem);
            System.arraycopy(emaAvail, drop, emaAvail, 0, rem);
            size = rem;
        }
    }

    /** 100 Hz 격자로 정렬된 전처리 결과 슬라이스. */
    public static final class GridSlice {
        public final long[] tGridNs;
        public final double[][] acc;
        public final double[][] gyr;
        public final double[][] mag;
        public final double[][] grv;
        public final double[] prs;
        public final double[] prsRaw;
        public final double[] aZWorld;
        public final double[] aHWorld;
        public final long[] srcAcc;
        public final long[] srcGyr;
        public final long[] srcMag;
        public final long[] srcGrv;
        public final long[] srcPrs;
        public final long[] srcWorld;

        public GridSlice(long[] tGridNs,
                         double[][] acc, double[][] gyr, double[][] mag, double[][] grv,
                         double[] prs, double[] prsRaw, double[] aZWorld, double[] aHWorld,
                         long[] srcAcc, long[] srcGyr, long[] srcMag, long[] srcGrv,
                         long[] srcPrs, long[] srcWorld) {
            this.tGridNs = tGridNs;
            this.acc = acc;
            this.gyr = gyr;
            this.mag = mag;
            this.grv = grv;
            this.prs = prs;
            this.prsRaw = prsRaw;
            this.aZWorld = aZWorld;
            this.aHWorld = aHWorld;
            this.srcAcc = srcAcc;
            this.srcGyr = srcGyr;
            this.srcMag = srcMag;
            this.srcGrv = srcGrv;
            this.srcPrs = srcPrs;
            this.srcWorld = srcWorld;
        }
    }

    /** Android SensorManager.getRotationMatrixFromVector(R, q) 기준 a_world = R(q) @ a_device. */
    public static void rotateAccToWorld(double ax, double ay, double az,
                                        double qx, double qy, double qz, double qw,
                                        double[] out4) {
        double norm = Math.sqrt(qx * qx + qy * qy + qz * qz + qw * qw);
        if (!Double.isFinite(norm) || norm <= 1e-9
                || !Double.isFinite(ax) || !Double.isFinite(ay) || !Double.isFinite(az)) {
            out4[0] = Double.NaN;
            out4[1] = Double.NaN;
            out4[2] = Double.NaN;
            out4[3] = Double.NaN;
            return;
        }
        double inv = 1.0 / norm;
        double x = qx * inv;
        double y = qy * inv;
        double z = qz * inv;
        double w = qw * inv;

        double r00 = 1.0 - 2.0 * (y * y + z * z);
        double r01 = 2.0 * (x * y - z * w);
        double r02 = 2.0 * (x * z + y * w);

        double r10 = 2.0 * (x * y + z * w);
        double r11 = 1.0 - 2.0 * (x * x + z * z);
        double r12 = 2.0 * (y * z - x * w);

        double r20 = 2.0 * (x * z - y * w);
        double r21 = 2.0 * (y * z + x * w);
        double r22 = 1.0 - 2.0 * (x * x + y * y);

        double wx = r00 * ax + r01 * ay + r02 * az;
        double wy = r10 * ax + r11 * ay + r12 * az;
        double wz = r20 * ax + r21 * ay + r22 * az;

        out4[0] = wx;
        out4[1] = wy;
        out4[2] = wz;
        out4[3] = Math.sqrt(wx * wx + wy * wy);
    }

    /** 주어진 100 Hz 격자 {@code tGridNs} 로 모든 센서를 인과적으로 리샘플링한다. */
    public static GridSlice resampleToGrid(
            RawStream accStream, RawStream gyrStream, RawStream magStream, RawStream grvStream,
            PressureStream prsStream, long[] tGridNs, long maxGapNs) {
        int n = tGridNs.length;
        double[][] acc = new double[n][3];
        double[][] gyr = new double[n][3];
        double[][] mag = new double[n][3];
        double[][] grv = new double[n][4];
        long[] srcAcc = new long[n];
        long[] srcGyr = new long[n];
        long[] srcMag = new long[n];
        long[] srcGrv = new long[n];

        resampleStream(accStream, tGridNs, 3, maxGapNs, false, acc, srcAcc);
        resampleStream(gyrStream, tGridNs, 3, maxGapNs, false, gyr, srcGyr);
        resampleStream(magStream, tGridNs, 3, maxGapNs, false, mag, srcMag);
        resampleStream(grvStream, tGridNs, 4, maxGapNs, true, grv, srcGrv);

        double[] prs = new double[n];
        double[] prsRaw = new double[n];
        long[] srcPrs = new long[n];
        resamplePressure(prsStream, tGridNs, maxGapNs, prs, prsRaw, srcPrs);

        double[] aZWorld = new double[n];
        double[] aHWorld = new double[n];
        long[] srcWorld = new long[n];
        double[] rot = new double[4];
        for (int i = 0; i < n; i++) {
            rotateAccToWorld(acc[i][0], acc[i][1], acc[i][2],
                    grv[i][0], grv[i][1], grv[i][2], grv[i][3], rot);
            aZWorld[i] = rot[2];
            aHWorld[i] = rot[3];
            srcWorld[i] = Math.max(srcAcc[i], srcGrv[i]);
        }

        return new GridSlice(tGridNs, acc, gyr, mag, grv, prs, prsRaw, aZWorld, aHWorld,
                srcAcc, srcGyr, srcMag, srcGrv, srcPrs, srcWorld);
    }

    private static void resampleStream(RawStream stream, long[] tGridNs, int nComp,
                                       long maxGapNs, boolean isQuaternion,
                                       double[][] out, long[] srcMax) {
        int nGrid = tGridNs.length;
        for (int i = 0; i < nGrid; i++) {
            Arrays.fill(out[i], Double.NaN);
            srcMax[i] = Long.MAX_VALUE;
        }
        if (stream == null || stream.size() == 0 || nGrid == 0) return;

        int nRaw = stream.size();
        for (int g = 0; g < nGrid; g++) {
            long tg = tGridNs[g];
            int ir = lowerBound(stream.tEvent, nRaw, tg);
            if (ir < nRaw && stream.tEvent[ir] == tg) {
                for (int c = 0; c < nComp; c++) out[g][c] = stream.val(ir, c);
                if (isQuaternion) normalizeQuatInPlace(out[g]);
                srcMax[g] = Math.max(stream.tEvent[ir], stream.tRecv[ir]);
            } else if (ir > 0 && ir < nRaw) {
                int il = ir - 1;
                long tl = stream.tEvent[il];
                long tr = stream.tEvent[ir];
                long gap = tr - tl;
                if (gap <= maxGapNs && gap > 0) {
                    double alpha = (double) (tg - tl) / (double) gap;
                    double signR = 1.0;
                    if (isQuaternion) {
                        double dot = 0.0;
                        for (int c = 0; c < nComp; c++) {
                            dot += stream.val(il, c) * stream.val(ir, c);
                        }
                        if (dot < 0.0) signR = -1.0;
                    }
                    for (int c = 0; c < nComp; c++) {
                        double vl = stream.val(il, c);
                        double vr = signR * stream.val(ir, c);
                        out[g][c] = (1.0 - alpha) * vl + alpha * vr;
                    }
                    if (isQuaternion) normalizeQuatInPlace(out[g]);
                    long availL = Math.max(stream.tEvent[il], stream.tRecv[il]);
                    long availR = Math.max(stream.tEvent[ir], stream.tRecv[ir]);
                    srcMax[g] = Math.max(availL, availR);
                }
            }
        }
    }

    private static void normalizeQuatInPlace(double[] q) {
        double norm = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        if (Double.isFinite(norm) && norm > 1e-9) {
            q[0] /= norm;
            q[1] /= norm;
            q[2] /= norm;
            q[3] /= norm;
        } else {
            Arrays.fill(q, Double.NaN);
        }
    }

    private static void resamplePressure(PressureStream stream, long[] tGridNs, long maxGapNs,
                                         double[] smoothed, double[] rawOut, long[] srcMax) {
        int nGrid = tGridNs.length;
        Arrays.fill(smoothed, Double.NaN);
        Arrays.fill(rawOut, Double.NaN);
        Arrays.fill(srcMax, Long.MAX_VALUE);
        if (stream == null || stream.size() == 0 || nGrid == 0) return;

        int nRaw = stream.size();
        for (int g = 0; g < nGrid; g++) {
            long tg = tGridNs[g];
            int il = upperBound(stream.tEvent, nRaw, tg) - 1;
            if (il >= 0) {
                long age = tg - stream.tEvent[il];
                if (age <= maxGapNs) {
                    smoothed[g] = stream.ema[il];
                    rawOut[g] = stream.raw[il];
                    srcMax[g] = stream.emaAvail[il];
                }
            }
        }
    }

    /** np.searchsorted(a[:n], key, side="left") */
    static int lowerBound(long[] a, int n, long key) {
        int lo = 0, hi = n;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (a[mid] < key) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    /** np.searchsorted(a[:n], key, side="right") */
    static int upperBound(long[] a, int n, long key) {
        int lo = 0, hi = n;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (a[mid] <= key) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    /** 기기 3성분 GRV 에서 4번째 성분(qw)이 누락된 경우 단위 쿼터니언으로 복원. */
    public static double reconstructQw(double qx, double qy, double qz) {
        double rem = 1.0 - (qx * qx + qy * qy + qz * qz);
        return rem > 0.0 ? Math.sqrt(rem) : 0.0;
    }
}
