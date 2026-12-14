package com.gilteuim.logger.detect.engine;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;

/**
 * 분석 파이프라인({@code analysis/export_model.py}, schema_version=2)이 내보낸
 * 모델 JSON(로지스틱 회귀 및 선택적 GBM)을 읽어 그대로 추론하는 순수 Java 엔진.
 * 전용 디코더를 요구하는 모델은 별도 설정 없이 로드할 수 없다.
 */
public final class ModelSpec {
    public static final class DecodingParams {
        public final double probThresholdElevator;
        public final double probThresholdEscalator;
        public final double minDurationS;
        public final double maxMergeGapS;
        public final boolean requirePair;
        public final long startShiftNs;
        public final long endShiftNs;
        public final int pressureDeltaIndex; // -1 for decoders without a pressure gate
        public final double minHpa;
        public final double coherence;

        public DecodingParams(double probThresholdElevator, double probThresholdEscalator,
                              double minDurationS, double maxMergeGapS) {
            this(probThresholdElevator, probThresholdEscalator, minDurationS, maxMergeGapS, false, 0, 0, -1, 0, 0);
        }

        private DecodingParams(double probThresholdElevator, double probThresholdEscalator,
                               double minDurationS, double maxMergeGapS, boolean requirePair,
                               long startShiftNs, long endShiftNs, int pressureDeltaIndex,
                               double minHpa, double coherence) {
            this.pressureDeltaIndex = pressureDeltaIndex;
            this.minHpa = minHpa;
            this.coherence = coherence;
            this.requirePair = requirePair;
            this.startShiftNs = startShiftNs;
            this.endShiftNs = endShiftNs;
            this.probThresholdElevator = probThresholdElevator;
            this.probThresholdEscalator = probThresholdEscalator;
            this.minDurationS = minDurationS;
            this.maxMergeGapS = maxMergeGapS;
        }
    }

    public static final class TreeNode {
        public final boolean isLeaf;
        public final double value;
        public final int featureIdx;
        public final double numThreshold;
        public final int left;
        public final int right;
        public final boolean missingGoToLeft;

        public TreeNode(boolean isLeaf, double value, int featureIdx, double numThreshold,
                        int left, int right, boolean missingGoToLeft) {
            this.isLeaf = isLeaf;
            this.value = value;
            this.featureIdx = featureIdx;
            this.numThreshold = numThreshold;
            this.left = left;
            this.right = right;
            this.missingGoToLeft = missingGoToLeft;
        }
    }

    public final int schemaVersion;
    public final String freezeHash;
    public final String modelName;
    public final String classifierType; // "logreg" or "gbm"
    public final boolean isDummyModel;

    public final boolean useGravity;
    public final boolean usePressure;
    public final boolean useContext8s;

    public final double gridFsHz;
    public final double windowS;
    public final double strideS;
    public final double contextS;
    public final double maxGapS;
    public final double prsEmaAlpha;
    public final double gravityStd;
    public final double[] gaitFreqsHz;

    public final String[] classes;
    public final int[] fittedClasses;
    public final String probLink; // "softmax", "sigmoid", "constant"
    public final String[] featureNames;
    public final double[] imputeMedians;
    public final double[] scalerMean;
    public final double[] scalerStd;

    // logreg parameters (null when classifierType != "logreg")
    public final double[][] coef;
    public final double[] intercept;

    // gbm parameters (null when classifierType != "gbm")
    public final double[] gbmBaseline;
    public final TreeNode[][][] gbmTrees; // [iter][classSlot][nodeIdx]

    public final DecodingParams decoding;

    private ModelSpec(
            int schemaVersion, String freezeHash, String modelName, String classifierType, boolean isDummyModel,
            boolean useGravity, boolean usePressure, boolean useContext8s,
            double gridFsHz, double windowS, double strideS, double contextS, double maxGapS,
            double prsEmaAlpha, double gravityStd, double[] gaitFreqsHz,
            String[] classes, int[] fittedClasses, String probLink,
            String[] featureNames, double[] imputeMedians, double[] scalerMean, double[] scalerStd,
            double[][] coef, double[] intercept,
            double[] gbmBaseline, TreeNode[][][] gbmTrees,
            DecodingParams decoding) {
        this.schemaVersion = schemaVersion;
        this.freezeHash = freezeHash;
        this.modelName = modelName;
        this.classifierType = classifierType;
        this.isDummyModel = isDummyModel;
        this.useGravity = useGravity;
        this.usePressure = usePressure;
        this.useContext8s = useContext8s;
        this.gridFsHz = gridFsHz;
        this.windowS = windowS;
        this.strideS = strideS;
        this.contextS = contextS;
        this.maxGapS = maxGapS;
        this.prsEmaAlpha = prsEmaAlpha;
        this.gravityStd = gravityStd;
        this.gaitFreqsHz = gaitFreqsHz;
        this.classes = classes;
        this.fittedClasses = fittedClasses;
        this.probLink = probLink;
        this.featureNames = featureNames;
        this.imputeMedians = imputeMedians;
        this.scalerMean = scalerMean;
        this.scalerStd = scalerStd;
        this.coef = coef;
        this.intercept = intercept;
        this.gbmBaseline = gbmBaseline;
        this.gbmTrees = gbmTrees;
        this.decoding = decoding;
    }

    public static ModelSpec fromJson(String json) throws JSONException {
        return fromJson(json, null);
    }

    public static ModelSpec fromJson(String json, String decoderJson) throws JSONException {
        JSONObject o = new JSONObject(json);
        boolean gated = "cap120_strong_fixed".equals(o.optString("training_policy"));
        if ((gated && decoderJson == null)
                || o.optBoolean("requires_custom_decoder", false) != (decoderJson != null)) {
            throw new JSONException("Model and decoder assets must be paired");
        }
        int schemaVersion = o.optInt("schema_version", 2);
        String freezeHash = o.optString("freeze_hash", "");
        String modelName = o.optString("model_name", "full");
        String classifierType = o.getString("classifier_type");
        boolean isDummy = o.optBoolean("is_dummy_model", false);

        JSONObject fc = o.getJSONObject("feature_config");
        boolean useGravity = fc.getBoolean("use_gravity");
        boolean usePressure = fc.getBoolean("use_pressure");
        boolean useContext8s = fc.getBoolean("use_context_8s");

        JSONObject pp = o.getJSONObject("preprocessing");
        double gridFsHz = pp.optDouble("grid_fs_hz", CausalPreprocessor.GRID_FS_HZ);
        double windowS = pp.optDouble("window_s", 2.0);
        double strideS = pp.optDouble("stride_s", 2.0);
        double contextS = pp.optDouble("context_s", useContext8s ? 8.0 : 2.0);
        double maxGapS = pp.optDouble("max_gap_s", CausalPreprocessor.MAX_GAP_NS / 1e9);
        double prsEmaAlpha = pp.optDouble("prs_ema_alpha", CausalPreprocessor.PRS_EMA_ALPHA);
        double gravityStd = pp.optDouble("gravity_std", CausalPreprocessor.GRAVITY_STD);
        double[] gaitFreqs = pp.has("gait_freqs_hz")
                ? toDoubleArray(pp.getJSONArray("gait_freqs_hz"))
                : FeatureExtractor.DEFAULT_GAIT_FREQS_HZ;

        String[] classes = toStringArray(o.getJSONArray("classes"));
        int[] fittedClasses;
        if (o.has("fitted_classes")) {
            fittedClasses = toIntArray(o.getJSONArray("fitted_classes"));
        } else {
            fittedClasses = new int[classes.length];
            for (int i = 0; i < classes.length; i++) fittedClasses[i] = i;
        }
        String probLink = o.optString("prob_link", "softmax");
        String[] featureNames = toStringArray(o.getJSONArray("feature_names"));
        double[] medians = toDoubleArray(o.getJSONArray("impute_medians"));
        double[] mean = toDoubleArray(o.getJSONArray("scaler_mean"));
        double[] std = toDoubleArray(o.getJSONArray("scaler_std"));

        // Verify feature names match FeatureExtractor order exactly
        List<String> expectedNames = FeatureExtractor.featureNamesForConfig(useGravity, usePressure, useContext8s);
        if (expectedNames.size() != featureNames.length) {
            throw new JSONException("Feature count mismatch: json=" + featureNames.length + " expected=" + expectedNames.size());
        }
        for (int i = 0; i < featureNames.length; i++) {
            if (!expectedNames.get(i).equals(featureNames[i])) {
                throw new JSONException("Feature mismatch at " + i + ": json=" + featureNames[i] + " expected=" + expectedNames.get(i));
            }
        }

        double[][] coef = null;
        double[] intercept = null;
        double[] gbmBaseline = null;
        TreeNode[][][] gbmTrees = null;

        if ("logreg".equals(classifierType)) {
            JSONArray coefArr = o.getJSONArray("coef");
            coef = new double[coefArr.length()][];
            for (int r = 0; r < coefArr.length(); r++) {
                coef[r] = toDoubleArray(coefArr.getJSONArray(r));
            }
            intercept = toDoubleArray(o.getJSONArray("intercept"));
        } else if ("gbm".equals(classifierType)) {
            JSONObject gs = o.getJSONObject("gbm_state");
            gbmBaseline = toDoubleArray(gs.getJSONArray("baseline_prediction"));
            JSONArray iters = gs.getJSONArray("trees");
            gbmTrees = new TreeNode[iters.length()][][];
            for (int it = 0; it < iters.length(); it++) {
                JSONArray clsTrees = iters.getJSONArray(it);
                gbmTrees[it] = new TreeNode[clsTrees.length()][];
                for (int k = 0; k < clsTrees.length(); k++) {
                    JSONArray nodes = clsTrees.getJSONArray(k);
                    gbmTrees[it][k] = new TreeNode[nodes.length()];
                    for (int n = 0; n < nodes.length(); n++) {
                        JSONObject nd = nodes.getJSONObject(n);
                        gbmTrees[it][k][n] = new TreeNode(
                                nd.getBoolean("is_leaf"),
                                nd.optDouble("value", 0.0),
                                nd.optInt("feature_idx", -1),
                                nd.optDouble("num_threshold", 0.0),
                                nd.optInt("left", -1),
                                nd.optInt("right", -1),
                                nd.optBoolean("missing_go_to_left", true));
                    }
                }
            }
        } else {
            throw new JSONException("Unsupported classifier_type: " + classifierType);
        }

        JSONObject dec = o.getJSONObject("decoding");
        DecodingParams decoding = new DecodingParams(
                dec.optDouble("prob_threshold_elevator", 0.50),
                dec.optDouble("prob_threshold_escalator", 0.50),
                dec.optDouble("min_duration_s", 4.0),
                dec.optDouble("max_merge_gap_s", 2.0));

        if (decoderJson != null) {
            JSONObject c = new JSONObject(decoderJson);
            double threshold = c.getDouble("threshold");
            long endShift = c.getLong("end_shift_ns");
            // 두 창을 기다리는 동안 이전 탑승의 양의 종료 보정 시간도 관측된다.
            if (o.getInt("schema_version") != 2 || isDummy || !"logreg".equals(classifierType)
                    || !"softmax".equals(probLink) || gridFsHz != 100 || windowS != 2 || strideS != 2
                    || !java.util.Arrays.equals(classes, new String[]{"neither", "elevator", "escalator"})
                    || !java.util.Arrays.equals(fittedClasses, new int[]{0, 1, 2})
                    || !"custom".equals(c.getString("mode")) || c.getBoolean("smooth")
                    || !c.getBoolean("suppress") || !c.getBoolean("adjust")
                    || threshold != c.getDouble("release") || !(threshold > 0 && threshold <= 1)
                    || threshold != dec.getDouble("prob_threshold_elevator")
                    || threshold != dec.getDouble("prob_threshold_escalator")
                    || c.getDouble("min_s") != dec.getDouble("min_duration_s")
                    || c.getDouble("gap_s") != dec.getDouble("max_merge_gap_s")
                    || decoding.minDurationS < 4 || decoding.maxMergeGapS < 0
                    || c.getLong("start_shift_ns") > 0 || endShift < 0 || endShift > 2_000_000_000L) {
                throw new JSONException("Unsupported or inconsistent ride decoder configuration");
            }
            int deltaIndex = -1;
            double minHpa = 0, coherence = 0;
            if (gated) {
                deltaIndex = expectedNames.indexOf("prs_delta_2s");
                minHpa = c.getDouble("min_hpa");
                coherence = c.getDouble("coherence");
                if (!"strong".equals(c.getString("gate")) || !usePressure || deltaIndex < 0
                        || !useGravity || !useContext8s || contextS != 8 || threshold != 0.70
                        || decoding.minDurationS != 12 || decoding.maxMergeGapS != 6
                        || minHpa != 0.28 || coherence != 0.60
                        || c.getDouble("start_shift_ns") != -4_000_000_000L
                        || c.getDouble("end_shift_ns") != 221_402_667L) {
                    throw new JSONException("Inconsistent cap120_strong_fixed decoder");
                }
            } else if (c.has("gate") || c.has("min_hpa") || c.has("coherence")) {
                throw new JSONException("Unexpected pressure gate for legacy model");
            }
            decoding = new DecodingParams(threshold, threshold, decoding.minDurationS,
                    decoding.maxMergeGapS, true, c.getLong("start_shift_ns"), endShift,
                    deltaIndex, minHpa, coherence);
        }

        return new ModelSpec(
                schemaVersion, freezeHash, modelName, classifierType, isDummy,
                useGravity, usePressure, useContext8s,
                gridFsHz, windowS, strideS, contextS, maxGapS, prsEmaAlpha, gravityStd, gaitFreqs,
                classes, fittedClasses, probLink,
                featureNames, medians, mean, std,
                coef, intercept, gbmBaseline, gbmTrees, decoding);
    }

    /** 결측치(NaN/Inf)를 학습 중앙값으로 대치하고 z-score 표준화한다. */
    public double[] standardize(double[] rawFeatures) {
        int n = featureNames.length;
        double[] z = new double[n];
        for (int j = 0; j < n; j++) {
            double v = (j < rawFeatures.length && Double.isFinite(rawFeatures[j]))
                    ? rawFeatures[j]
                    : imputeMedians[j];
            z[j] = (v - scalerMean[j]) / scalerStd[j];
        }
        return z;
    }

    /** 원시 특징 벡터로부터 클래스별 확률 [neither, elevator, escalator] 를 계산한다. */
    public double[] predictProba(double[] rawFeatures) {
        return predictProbaFromStandardized(standardize(rawFeatures));
    }

    public double[] predictProbaFromStandardized(double[] z) {
        double[] rawScores;
        if ("logreg".equals(classifierType)) {
            rawScores = new double[intercept.length];
            for (int r = 0; r < intercept.length; r++) {
                double acc = intercept[r];
                double[] w = coef[r];
                for (int j = 0; j < z.length; j++) {
                    acc += w[j] * z[j];
                }
                rawScores[r] = acc;
            }
        } else if ("gbm".equals(classifierType)) {
            rawScores = new double[gbmBaseline.length];
            System.arraycopy(gbmBaseline, 0, rawScores, 0, gbmBaseline.length);
            for (TreeNode[][] iterTrees : gbmTrees) {
                for (int k = 0; k < iterTrees.length; k++) {
                    rawScores[k] += evalTree(iterTrees[k], z);
                }
            }
        } else {
            throw new IllegalStateException("Unsupported classifier: " + classifierType);
        }
        return mapRawScoresToProbs(rawScores);
    }

    private double[] mapRawScoresToProbs(double[] rawScores) {
        double[] probs = new double[classes.length];
        if ("constant".equals(probLink) && fittedClasses.length > 0) {
            probs[fittedClasses[0]] = 1.0;
        } else if ("sigmoid".equals(probLink) && fittedClasses.length == 2) {
            double p1 = sigmoid(rawScores[0]);
            probs[fittedClasses[0]] = 1.0 - p1;
            probs[fittedClasses[1]] = p1;
        } else {
            double[] sm = softmax(rawScores);
            for (int i = 0; i < fittedClasses.length; i++) {
                probs[fittedClasses[i]] = sm[i];
            }
        }
        return probs;
    }

    public String predictedClass(double[] probs) {
        int best = 0;
        for (int i = 1; i < probs.length; i++) {
            if (probs[i] > probs[best]) best = i;
        }
        return classes[best];
    }

    public int classIndex(String name) {
        for (int i = 0; i < classes.length; i++) {
            if (classes[i].equals(name)) return i;
        }
        return -1;
    }

    private static double evalTree(TreeNode[] nodes, double[] z) {
        int idx = 0;
        while (true) {
            TreeNode nd = nodes[idx];
            if (nd.isLeaf) return nd.value;
            double fval = z[nd.featureIdx];
            if (Double.isNaN(fval)) {
                idx = nd.missingGoToLeft ? nd.left : nd.right;
            } else if (fval <= nd.numThreshold) {
                idx = nd.left;
            } else {
                idx = nd.right;
            }
        }
    }

    private static double sigmoid(double x) {
        if (x >= 0.0) {
            double z = Math.exp(-x);
            return 1.0 / (1.0 + z);
        }
        double z = Math.exp(x);
        return z / (1.0 + z);
    }

    private static double[] softmax(double[] logits) {
        double m = logits[0];
        for (int i = 1; i < logits.length; i++) if (logits[i] > m) m = logits[i];
        double[] exps = new double[logits.length];
        double sum = 0.0;
        for (int i = 0; i < logits.length; i++) {
            exps[i] = Math.exp(logits[i] - m);
            sum += exps[i];
        }
        for (int i = 0; i < exps.length; i++) exps[i] /= sum;
        return exps;
    }

    private static String[] toStringArray(JSONArray arr) throws JSONException {
        String[] out = new String[arr.length()];
        for (int i = 0; i < arr.length(); i++) out[i] = arr.getString(i);
        return out;
    }

    private static int[] toIntArray(JSONArray arr) throws JSONException {
        int[] out = new int[arr.length()];
        for (int i = 0; i < arr.length(); i++) out[i] = arr.getInt(i);
        return out;
    }

    private static double[] toDoubleArray(JSONArray arr) throws JSONException {
        double[] out = new double[arr.length()];
        for (int i = 0; i < arr.length(); i++) out[i] = arr.getDouble(i);
        return out;
    }
}
