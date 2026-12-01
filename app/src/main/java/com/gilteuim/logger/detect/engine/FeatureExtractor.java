package com.gilteuim.logger.detect.engine;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * {@code analysis/features.py} 의 1:1 순수 Java 이식.
 * 모든 특징 순서·수식·결측(NaN) 처리를 Python 과 동일하게 유지한다.
 */
public final class FeatureExtractor {
    private FeatureExtractor() {}

    public static final double[] DEFAULT_GAIT_FREQS_HZ = {1.0, 1.5, 2.0, 2.5, 3.0};
    /** 100 Hz 격자 간격은 0.01 s; 이보다 큰 dt 는 결측 공백이므로 차분·적분에서 브릿지하지 않는다. */
    public static final double ADJACENT_GRID_MAX_DT_S = 0.015;

    public static List<String> featureNamesForConfig(boolean useGravity, boolean usePressure, boolean useContext8s) {
        List<String> names = new ArrayList<>(70);
        // Base 9-axis, 2 s window (21 features)
        names.add("acc_mag_mean");
        names.add("acc_mag_std");
        names.add("acc_mag_iqr");
        names.add("acc_mag_range");
        names.add("acc_mag_diff_abs_mean");
        names.add("acc_mag_diff_std");
        names.add("acc_mag_energy_1_3hz");
        names.add("acc_vec_diff_mean");
        names.add("gyr_mag_mean");
        names.add("gyr_mag_std");
        names.add("gyr_mag_iqr");
        names.add("gyr_mag_max");
        names.add("gyr_mag_diff_abs_mean");
        names.add("gyr_mag_diff_std");
        names.add("mag_mag_std");
        names.add("mag_mag_iqr");
        names.add("mag_mag_range");
        names.add("mag_mag_diff_abs_mean");
        names.add("mag_mag_diff_std");
        names.add("mag_mag_delta");
        names.add("mag_mag_abs_delta");

        if (useGravity) {
            names.add("az_dyn_mean");
            names.add("az_dyn_std");
            names.add("az_dyn_iqr");
            names.add("az_dyn_min");
            names.add("az_dyn_max");
            names.add("az_dyn_abs_max");
            names.add("az_dyn_integral");
            names.add("az_dyn_energy_1_3hz");
            names.add("ah_world_mean");
            names.add("ah_world_std");
            names.add("az_to_ah_ratio");
        }
        if (usePressure) {
            names.add("prs_slope_2s");
            names.add("prs_abs_slope_2s");
            names.add("prs_delta_2s");
            names.add("prs_abs_delta_2s");
            names.add("prs_range_2s");
            names.add("prs_slope_4s");
            names.add("prs_abs_slope_4s");
            names.add("prs_slope_8s");
            names.add("prs_abs_slope_8s");
            names.add("prs_abs_delta_8s");
            names.add("prs_slope_consistency_8s");
            names.add("prs_spike_ratio_8s");
        }
        if (useContext8s) {
            names.add("acc_mag_8s_mean");
            names.add("acc_mag_8s_std");
            names.add("acc_mag_8s_range");
            names.add("acc_mag_8s_energy_1_3hz");
            names.add("gyr_mag_8s_mean");
            names.add("gyr_mag_8s_std");
            names.add("mag_mag_8s_std");
            names.add("mag_mag_8s_range");
            names.add("acc_mag_sub_std_max");
            names.add("acc_mag_sub_std_min");
            names.add("acc_mag_sub_std_ratio");
            names.add("gyr_mag_sub_mean_max");
            names.add("gyr_mag_sub_mean_min");
            names.add("acc_mag_delta_now_vs_past6s");
            if (useGravity) {
                names.add("az_dyn_8s_std");
                names.add("az_dyn_8s_abs_max");
                names.add("az_dyn_8s_energy_1_3hz");
                names.add("ah_world_8s_mean");
                names.add("az_dyn_sub_mean_max");
                names.add("az_dyn_sub_mean_min");
                names.add("az_dyn_sub_mean_abs_max");
                names.add("az_dyn_sub_mean_span");
                names.add("az_dyn_past6s_abs_max");
                names.add("ah_world_sub_mean_min");
            }
            if (usePressure) {
                names.add("prs_sub_slope_min_abs");
                names.add("prs_sub_slope_same_sign_frac");
            }
        }
        return names;
    }

    public static double[] extractWindowFeatures(
            CausalPreprocessor.GridSlice prep,
            int start2s, int endIdx, long tDecNs,
            ModelSpec spec) {
        return extractWindowFeatures(
                prep, start2s, endIdx, tDecNs,
                spec.useGravity, spec.usePressure, spec.useContext8s,
                spec.gravityStd, spec.gaitFreqsHz);
    }

    public static double[] extractWindowFeatures(
            CausalPreprocessor.GridSlice prep,
            int start2s, int endIdx, long tDecNs,
            boolean useGravity, boolean usePressure, boolean useContext8s,
            double gravityStd, double[] gaitFreqsHz) {

        int step2s = Math.max(1, endIdx - start2s);
        int start4s = Math.max(0, endIdx - 2 * step2s);
        int start8s = Math.max(0, endIdx - 4 * step2s);

        List<Double> feats = new ArrayList<>(70);

        // ---- Base 9-axis 2 s ----
        Slice3 acc2 = sliceCausal3(prep.tGridNs, prep.acc, prep.srcAcc, start2s, endIdx, tDecNs);
        double[] accMag = norms3(acc2.v);
        double[] accDiff = safeDiffStats(acc2.tSec, accMag);
        double accVecDiff = vecDiffMean3(acc2.tSec, acc2.v);

        Slice3 gyr2 = sliceCausal3(prep.tGridNs, prep.gyr, prep.srcGyr, start2s, endIdx, tDecNs);
        double[] gyrMag = norms3(gyr2.v);
        double[] gyrDiff = safeDiffStats(gyr2.tSec, gyrMag);

        Slice3 mag2 = sliceCausal3(prep.tGridNs, prep.mag, prep.srcMag, start2s, endIdx, tDecNs);
        double[] magMag = norms3(mag2.v);
        double[] magDiff = safeDiffStats(mag2.tSec, magMag);
        double magDelta = magMag.length >= 2 ? (magMag[magMag.length - 1] - magMag[0]) : Double.NaN;

        feats.add(safeMean(accMag));
        feats.add(safeStd(accMag));
        feats.add(safeIqr(accMag));
        feats.add(safeRange(accMag));
        feats.add(accDiff[0]);
        feats.add(accDiff[1]);
        feats.add(gaitBandEnergy(acc2.tSec, accMag, gaitFreqsHz));
        feats.add(accVecDiff);
        feats.add(safeMean(gyrMag));
        feats.add(safeStd(gyrMag));
        feats.add(safeIqr(gyrMag));
        feats.add(safeMax(gyrMag));
        feats.add(gyrDiff[0]);
        feats.add(gyrDiff[1]);
        feats.add(safeStd(magMag));
        feats.add(safeIqr(magMag));
        feats.add(safeRange(magMag));
        feats.add(magDiff[0]);
        feats.add(magDiff[1]);
        feats.add(magDelta);
        feats.add(Double.isFinite(magDelta) ? Math.abs(magDelta) : Double.NaN);

        // ---- Gravity-aligned 2 s ----
        if (useGravity) {
            Slice1 az2 = sliceCausal1(prep.tGridNs, prep.aZWorld, prep.srcWorld, start2s, endIdx, tDecNs);
            Slice1 ah2 = sliceCausal1(prep.tGridNs, prep.aHWorld, prep.srcWorld, start2s, endIdx, tDecNs);
            double[] azDyn = subtract(az2.v, gravityStd);
            double azMean = safeMean(azDyn);
            double azStd = safeStd(azDyn);
            double ahMean = safeMean(ah2.v);
            double azInt = safeTrapezoidalIntegral(az2.tSec, azDyn);
            double ratio = (Double.isFinite(azStd) && Double.isFinite(ahMean))
                    ? (azStd / (ahMean + 0.25)) : Double.NaN;

            feats.add(azMean);
            feats.add(azStd);
            feats.add(safeIqr(azDyn));
            feats.add(safeMin(azDyn));
            feats.add(safeMax(azDyn));
            feats.add(safeAbsMax(azDyn));
            feats.add(azInt);
            feats.add(gaitBandEnergy(az2.tSec, azDyn, gaitFreqsHz));
            feats.add(ahMean);
            feats.add(safeStd(ah2.v));
            feats.add(ratio);
        }

        // ---- Relative Pressure (2 s, 4 s, 8 s causal slopes & deltas) ----
        if (usePressure) {
            Slice1 p2 = sliceCausal1(prep.tGridNs, prep.prs, prep.srcPrs, start2s, endIdx, tDecNs);
            Slice1 p4 = sliceCausal1(prep.tGridNs, prep.prs, prep.srcPrs, start4s, endIdx, tDecNs);
            Slice1 p8 = sliceCausal1(prep.tGridNs, prep.prs, prep.srcPrs, start8s, endIdx, tDecNs);

            double[] o2 = olsSlopeAndResid(p2.tSec, p2.v);
            double[] o4 = olsSlopeAndResid(p4.tSec, p4.v);
            double[] o8 = olsSlopeAndResid(p8.tSec, p8.v);

            double s2 = o2[0], d2 = o2[2];
            double s4 = o4[0];
            double s8 = o8[0], r8 = o8[1], d8 = o8[2];
            double rng2 = safeRange(p2.v);

            double absS2 = Double.isFinite(s2) ? Math.abs(s2) : Double.NaN;
            double absD2 = Double.isFinite(d2) ? Math.abs(d2) : Double.NaN;
            double absS4 = Double.isFinite(s4) ? Math.abs(s4) : Double.NaN;
            double absS8 = Double.isFinite(s8) ? Math.abs(s8) : Double.NaN;
            double absD8 = Double.isFinite(d8) ? Math.abs(d8) : Double.NaN;
            double cons8 = (Double.isFinite(absS8) && Double.isFinite(r8)) ? (absS8 / (r8 + 0.02)) : Double.NaN;
            double spikeRatio = (Double.isFinite(rng2) && Double.isFinite(absD8)) ? (rng2 / (absD8 + 0.02)) : Double.NaN;

            feats.add(s2);
            feats.add(absS2);
            feats.add(d2);
            feats.add(absD2);
            feats.add(rng2);
            feats.add(s4);
            feats.add(absS4);
            feats.add(s8);
            feats.add(absS8);
            feats.add(absD8);
            feats.add(cons8);
            feats.add(spikeRatio);
        }

        // ---- 8 s Causal Past Context ----
        if (useContext8s) {
            Slice3 acc8 = sliceCausal3(prep.tGridNs, prep.acc, prep.srcAcc, start8s, endIdx, tDecNs);
            double[] acc8Mag = norms3(acc8.v);
            Slice3 gyr8 = sliceCausal3(prep.tGridNs, prep.gyr, prep.srcGyr, start8s, endIdx, tDecNs);
            double[] gyr8Mag = norms3(gyr8.v);
            Slice3 mag8 = sliceCausal3(prep.tGridNs, prep.mag, prep.srcMag, start8s, endIdx, tDecNs);
            double[] mag8Mag = norms3(mag8.v);

            List<Double> subAccStds = new ArrayList<>(4);
            List<Double> subGyrMeans = new ArrayList<>(4);
            for (int k = 0; k < 4; k++) {
                int sb = endIdx - (4 - k) * step2s;
                int se = endIdx - (3 - k) * step2s;
                if (se <= 0) continue;
                Slice3 sa = sliceCausal3(prep.tGridNs, prep.acc, prep.srcAcc, Math.max(0, sb), se, tDecNs);
                if (sa.v.length > 0) subAccStds.add(safeStd(norms3(sa.v)));
                Slice3 sg = sliceCausal3(prep.tGridNs, prep.gyr, prep.srcGyr, Math.max(0, sb), se, tDecNs);
                if (sg.v.length > 0) subGyrMeans.add(safeMean(norms3(sg.v)));
            }

            double subAccMax = listMax(subAccStds);
            double subAccMin = listMin(subAccStds);
            double subAccRatio = (Double.isFinite(subAccMax) && Double.isFinite(subAccMin))
                    ? (subAccMax / (subAccMin + 0.05)) : Double.NaN;
            double subGyrMax = listMax(subGyrMeans);
            double subGyrMin = listMin(subGyrMeans);

            Slice3 accPast6 = sliceCausal3(prep.tGridNs, prep.acc, prep.srcAcc, start8s, start2s, tDecNs);
            double past6Mean = accPast6.v.length > 0 ? safeMean(norms3(accPast6.v)) : Double.NaN;
            double nowMean = safeMean(accMag);
            double deltaNowPast = (Double.isFinite(nowMean) && Double.isFinite(past6Mean))
                    ? (nowMean - past6Mean) : 0.0;

            feats.add(safeMean(acc8Mag));
            feats.add(safeStd(acc8Mag));
            feats.add(safeRange(acc8Mag));
            feats.add(gaitBandEnergy(acc8.tSec, acc8Mag, gaitFreqsHz));
            feats.add(safeMean(gyr8Mag));
            feats.add(safeStd(gyr8Mag));
            feats.add(safeStd(mag8Mag));
            feats.add(safeRange(mag8Mag));
            feats.add(subAccMax);
            feats.add(subAccMin);
            feats.add(subAccRatio);
            feats.add(subGyrMax);
            feats.add(subGyrMin);
            feats.add(deltaNowPast);

            if (useGravity) {
                Slice1 az8 = sliceCausal1(prep.tGridNs, prep.aZWorld, prep.srcWorld, start8s, endIdx, tDecNs);
                Slice1 ah8 = sliceCausal1(prep.tGridNs, prep.aHWorld, prep.srcWorld, start8s, endIdx, tDecNs);
                double[] az8Dyn = subtract(az8.v, gravityStd);

                List<Double> subAzMeans = new ArrayList<>(4);
                List<Double> subAhMeans = new ArrayList<>(4);
                for (int k = 0; k < 4; k++) {
                    int sb = endIdx - (4 - k) * step2s;
                    int se = endIdx - (3 - k) * step2s;
                    if (se <= 0) continue;
                    Slice1 saz = sliceCausal1(prep.tGridNs, prep.aZWorld, prep.srcWorld, Math.max(0, sb), se, tDecNs);
                    if (saz.v.length > 0) subAzMeans.add(safeMean(subtract(saz.v, gravityStd)));
                    Slice1 sah = sliceCausal1(prep.tGridNs, prep.aHWorld, prep.srcWorld, Math.max(0, sb), se, tDecNs);
                    if (sah.v.length > 0) subAhMeans.add(safeMean(sah.v));
                }

                double subAzMax = listMax(subAzMeans);
                double subAzMin = listMin(subAzMeans);
                double subAzAbsMax = listAbsMax(subAzMeans, subAzMeans.size());
                double subAzSpan = subAzMeans.isEmpty() ? Double.NaN : (subAzMax - subAzMin);
                double past6AzAbs;
                if (subAzMeans.size() >= 2) {
                    past6AzAbs = listAbsMax(subAzMeans, subAzMeans.size() - 1);
                } else {
                    past6AzAbs = subAzMeans.isEmpty() ? Double.NaN : subAzAbsMax;
                }
                double subAhMin = listMin(subAhMeans);

                feats.add(safeStd(az8Dyn));
                feats.add(safeAbsMax(az8Dyn));
                feats.add(gaitBandEnergy(az8.tSec, az8Dyn, gaitFreqsHz));
                feats.add(safeMean(ah8.v));
                feats.add(subAzMax);
                feats.add(subAzMin);
                feats.add(subAzAbsMax);
                feats.add(subAzSpan);
                feats.add(past6AzAbs);
                feats.add(subAhMin);
            }

            if (usePressure) {
                List<Double> subSlopes = new ArrayList<>(4);
                for (int k = 0; k < 4; k++) {
                    int sb = endIdx - (4 - k) * step2s;
                    int se = endIdx - (3 - k) * step2s;
                    if (se <= 0) continue;
                    Slice1 sp = sliceCausal1(prep.tGridNs, prep.prs, prep.srcPrs, Math.max(0, sb), se, tDecNs);
                    double sl = olsSlopeAndResid(sp.tSec, sp.v)[0];
                    if (Double.isFinite(sl)) subSlopes.add(sl);
                }
                double minAbsSl = Double.NaN;
                double sameSignFrac = Double.NaN;
                if (!subSlopes.isEmpty()) {
                    double m = Double.POSITIVE_INFINITY;
                    int posCnt = 0, negCnt = 0;
                    for (double v : subSlopes) {
                        double a = Math.abs(v);
                        if (a < m) m = a;
                        if (v > 0.005) posCnt++;
                        if (v < -0.005) negCnt++;
                    }
                    minAbsSl = m;
                    sameSignFrac = (double) Math.max(posCnt, negCnt) / (double) subSlopes.size();
                }
                feats.add(minAbsSl);
                feats.add(sameSignFrac);
            }
        }

        double[] out = new double[feats.size()];
        for (int i = 0; i < out.length; i++) out[i] = feats.get(i);
        return out;
    }

    // ---- Causal slicing helpers ----

    private static final class Slice1 {
        final double[] tSec;
        final double[] v;
        Slice1(double[] tSec, double[] v) { this.tSec = tSec; this.v = v; }
    }

    private static final class Slice3 {
        final double[] tSec;
        final double[][] v;
        Slice3(double[] tSec, double[][] v) { this.tSec = tSec; this.v = v; }
    }

    private static Slice1 sliceCausal1(long[] tGridNs, double[] arr, long[] srcMax,
                                       int startIdx, int endIdx, long tDecNs) {
        int s = Math.max(0, startIdx);
        int e = Math.min(tGridNs.length, endIdx);
        if (e <= s) return new Slice1(new double[0], new double[0]);
        int count = 0;
        for (int i = s; i < e; i++) {
            if (srcMax[i] <= tDecNs && Double.isFinite(arr[i])) count++;
        }
        if (count == 0) return new Slice1(new double[0], new double[0]);
        double[] tSec = new double[count];
        double[] v = new double[count];
        long t0 = tGridNs[s];
        int k = 0;
        for (int i = s; i < e; i++) {
            if (srcMax[i] <= tDecNs && Double.isFinite(arr[i])) {
                tSec[k] = (tGridNs[i] - t0) * 1e-9;
                v[k] = arr[i];
                k++;
            }
        }
        return new Slice1(tSec, v);
    }

    private static Slice3 sliceCausal3(long[] tGridNs, double[][] arr, long[] srcMax,
                                       int startIdx, int endIdx, long tDecNs) {
        int s = Math.max(0, startIdx);
        int e = Math.min(tGridNs.length, endIdx);
        if (e <= s) return new Slice3(new double[0], new double[0][]);
        int count = 0;
        for (int i = s; i < e; i++) {
            if (srcMax[i] <= tDecNs && isFinite3(arr[i])) count++;
        }
        if (count == 0) return new Slice3(new double[0], new double[0][]);
        double[] tSec = new double[count];
        double[][] v = new double[count][3];
        long t0 = tGridNs[s];
        int k = 0;
        for (int i = s; i < e; i++) {
            if (srcMax[i] <= tDecNs && isFinite3(arr[i])) {
                tSec[k] = (tGridNs[i] - t0) * 1e-9;
                v[k][0] = arr[i][0];
                v[k][1] = arr[i][1];
                v[k][2] = arr[i][2];
                k++;
            }
        }
        return new Slice3(tSec, v);
    }

    private static boolean isFinite3(double[] a) {
        return Double.isFinite(a[0]) && Double.isFinite(a[1]) && Double.isFinite(a[2]);
    }

    // ---- Scalar / DFT / OLS math helpers (matching NumPy 1:1) ----

    private static double[] norms3(double[][] v) {
        double[] out = new double[v.length];
        for (int i = 0; i < v.length; i++) {
            double x = v[i][0], y = v[i][1], z = v[i][2];
            out[i] = Math.sqrt(x * x + y * y + z * z);
        }
        return out;
    }

    private static double vecDiffMean3(double[] tSec, double[][] v) {
        if (v.length < 2) return Double.NaN;
        double sum = 0.0;
        int count = 0;
        for (int i = 1; i < v.length; i++) {
            if ((tSec[i] - tSec[i - 1]) > ADJACENT_GRID_MAX_DT_S) continue;
            double dx = v[i][0] - v[i - 1][0];
            double dy = v[i][1] - v[i - 1][1];
            double dz = v[i][2] - v[i - 1][2];
            sum += Math.sqrt(dx * dx + dy * dy + dz * dz);
            count++;
        }
        return count > 0 ? (sum / count) : Double.NaN;
    }

    static double safeTrapezoidalIntegral(double[] tSec, double[] x) {
        if (x.length < 2) return Double.NaN;
        double sum = 0.0;
        int count = 0;
        for (int i = 1; i < x.length; i++) {
            double dt = tSec[i] - tSec[i - 1];
            if (dt > ADJACENT_GRID_MAX_DT_S) continue;
            sum += 0.5 * (x[i - 1] + x[i]) * dt;
            count++;
        }
        return count > 0 ? sum : Double.NaN;
    }

    private static double[] subtract(double[] x, double c) {
        double[] out = new double[x.length];
        for (int i = 0; i < x.length; i++) out[i] = x[i] - c;
        return out;
    }

    static double safeMean(double[] x) {
        if (x.length == 0) return Double.NaN;
        double s = 0.0;
        for (double v : x) s += v;
        return s / x.length;
    }

    static double safeStd(double[] x) {
        if (x.length == 0) return Double.NaN;
        double m = safeMean(x);
        double s = 0.0;
        for (double v : x) {
            double d = v - m;
            s += d * d;
        }
        return Math.sqrt(s / x.length);
    }

    static double percentileLinear(double[] sorted, double p) {
        int n = sorted.length;
        if (n == 0) return Double.NaN;
        if (n == 1) return sorted[0];
        double pos = (p / 100.0) * (n - 1);
        int lo = (int) Math.floor(pos);
        int hi = (int) Math.ceil(pos);
        double frac = pos - lo;
        return sorted[lo] + frac * (sorted[hi] - sorted[lo]);
    }

    static double safeIqr(double[] x) {
        if (x.length == 0) return Double.NaN;
        double[] s = Arrays.copyOf(x, x.length);
        Arrays.sort(s);
        return percentileLinear(s, 75.0) - percentileLinear(s, 25.0);
    }

    static double safeMin(double[] x) {
        if (x.length == 0) return Double.NaN;
        double m = x[0];
        for (int i = 1; i < x.length; i++) if (x[i] < m) m = x[i];
        return m;
    }

    static double safeMax(double[] x) {
        if (x.length == 0) return Double.NaN;
        double m = x[0];
        for (int i = 1; i < x.length; i++) if (x[i] > m) m = x[i];
        return m;
    }

    static double safeAbsMax(double[] x) {
        if (x.length == 0) return Double.NaN;
        double m = Math.abs(x[0]);
        for (int i = 1; i < x.length; i++) {
            double a = Math.abs(x[i]);
            if (a > m) m = a;
        }
        return m;
    }

    static double safeRange(double[] x) {
        if (x.length == 0) return Double.NaN;
        return safeMax(x) - safeMin(x);
    }

    private static double[] safeDiffStats(double[] tSec, double[] x) {
        if (x.length < 2) return new double[]{Double.NaN, Double.NaN};
        int maxM = x.length - 1;
        double[] d = new double[maxM];
        double absSum = 0.0;
        int count = 0;
        for (int i = 0; i < maxM; i++) {
            if ((tSec[i + 1] - tSec[i]) > ADJACENT_GRID_MAX_DT_S) continue;
            double diff = x[i + 1] - x[i];
            d[count++] = diff;
            absSum += Math.abs(diff);
        }
        if (count == 0) return new double[]{Double.NaN, Double.NaN};
        double[] adj = Arrays.copyOf(d, count);
        return new double[]{absSum / count, safeStd(adj)};
    }

    private static double gaitBandEnergy(double[] tSec, double[] x, double[] freqs) {
        int n = x.length;
        if (n < 10) return Double.NaN;
        double mean = safeMean(x);
        double t0 = tSec[0];
        double invN = 1.0 / n;
        double powerSum = 0.0;
        for (double f : freqs) {
            double re = 0.0, im = 0.0;
            double twoPiF = 2.0 * Math.PI * f;
            for (int i = 0; i < n; i++) {
                double xc = x[i] - mean;
                double ang = twoPiF * (tSec[i] - t0);
                re += xc * Math.cos(ang);
                im += xc * Math.sin(ang);
            }
            re *= invN;
            im *= invN;
            powerSum += re * re + im * im;
        }
        return powerSum / freqs.length;
    }

    private static double[] olsSlopeAndResid(double[] tSec, double[] y) {
        int n = y.length;
        if (n < 2) return new double[]{Double.NaN, Double.NaN, Double.NaN};
        double span = tSec[n - 1] - tSec[0];
        if (span < 0.2) return new double[]{Double.NaN, Double.NaN, Double.NaN};
        double tm = safeMean(tSec);
        double ym = safeMean(y);
        double denom = 0.0;
        double num = 0.0;
        for (int i = 0; i < n; i++) {
            double dt = tSec[i] - tm;
            double dy = y[i] - ym;
            denom += dt * dt;
            num += dt * dy;
        }
        double delta = y[n - 1] - y[0];
        if (denom <= 1e-12) {
            double[] dy = new double[n];
            for (int i = 0; i < n; i++) dy[i] = y[i] - ym;
            return new double[]{0.0, safeStd(dy), delta};
        }
        double slope = num / denom;
        double[] resid = new double[n];
        for (int i = 0; i < n; i++) {
            resid[i] = (y[i] - ym) - slope * (tSec[i] - tm);
        }
        return new double[]{slope, safeStd(resid), delta};
    }

    private static double listMax(List<Double> list) {
        if (list.isEmpty()) return Double.NaN;
        double m = list.get(0);
        for (int i = 1; i < list.size(); i++) if (list.get(i) > m) m = list.get(i);
        return m;
    }

    private static double listMin(List<Double> list) {
        if (list.isEmpty()) return Double.NaN;
        double m = list.get(0);
        for (int i = 1; i < list.size(); i++) if (list.get(i) < m) m = list.get(i);
        return m;
    }

    private static double listAbsMax(List<Double> list, int count) {
        if (count <= 0 || list.isEmpty()) return Double.NaN;
        int n = Math.min(count, list.size());
        double m = Math.abs(list.get(0));
        for (int i = 1; i < n; i++) {
            double a = Math.abs(list.get(i));
            if (a > m) m = a;
        }
        return m;
    }
}
