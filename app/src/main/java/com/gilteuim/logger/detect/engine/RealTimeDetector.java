package com.gilteuim.logger.detect.engine;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 실시간 스트리밍 탑승 감지기:
 * 5개 센서(ACC/GYR/MAG/GRV/PRS) + Wi-Fi 관측을 인과적으로 받아 2초마다 추론을 수행하고,
 * 사건이 확정 종료되면 층·로비 추정 결과를 포함한 {@link RideCandidate} 를 방출한다.
 * 또한 15분 무이동(정지) 자동 종료 판정 상태도 추적한다.
 */
public final class RealTimeDetector {
    public static final int SENSOR_ACC = 0;
    public static final int SENSOR_GYR = 1;
    public static final int SENSOR_MAG = 2;
    public static final int SENSOR_GRV = 3;
    public static final int SENSOR_PRS = 4;

    public static final long DEFAULT_IDLE_TIMEOUT_NS = 15L * 60_000_000_000L; // 15분
    private static final double MOTION_ACC_THRESH = 0.35; // |acc_mag - g| > 0.35 m/s^2
    private static final double MOTION_GYR_THRESH = 0.15; // gyr_mag > 0.15 rad/s
    private static final long HISTORY_KEEP_NS = 25_000_000_000L; // 8 s 문맥 + 3 s 안정창 여유
    private static final long WIFI_KEEP_NS = 180_000_000_000L;   // 3분 Wi-Fi 버퍼

    public static final class RideCandidate {
        public final String kind; // "elevator" or "escalator"
        public final long tStartNs;
        public final long tEndNs;
        public final double confidence;
        public final int nWindows;
        public final String fromFloor;
        public final String toFloor;
        public final int deltaFloors;
        public final String direction; // "up", "down", ""
        public final String lobbyName; // null/empty if new lobby candidate
        public final boolean isNewLobby;
        public final long matchedFacilityId;
        public final List<String> freshTopAps;
        public final double magMedian;
        public final double magIqr;
        public final double deltaPressureHpa;

        public RideCandidate(String kind, long tStartNs, long tEndNs, double confidence, int nWindows,
                             String fromFloor, String toFloor, int deltaFloors, String direction,
                             String lobbyName, boolean isNewLobby, long matchedFacilityId,
                             List<String> freshTopAps, double magMedian, double magIqr,
                             double deltaPressureHpa) {
            this.kind = kind;
            this.tStartNs = tStartNs;
            this.tEndNs = tEndNs;
            this.confidence = confidence;
            this.nWindows = nWindows;
            this.fromFloor = fromFloor == null ? "" : fromFloor;
            this.toFloor = toFloor == null ? "" : toFloor;
            this.deltaFloors = deltaFloors;
            this.direction = direction == null ? "" : direction;
            this.lobbyName = lobbyName == null ? "" : lobbyName;
            this.isNewLobby = isNewLobby;
            this.matchedFacilityId = matchedFacilityId;
            this.freshTopAps = freshTopAps;
            this.magMedian = magMedian;
            this.magIqr = magIqr;
            this.deltaPressureHpa = deltaPressureHpa;
        }
    }

    public static final class WindowResult {
        public final long tStartNs;
        public final long tEndNs;
        public final double[] probs;
        public final double inferenceMs;
        public final RideCandidate finalizedCandidate; // null unless an event just finalized

        public WindowResult(long tStartNs, long tEndNs, double[] probs, double inferenceMs,
                            RideCandidate finalizedCandidate) {
            this.tStartNs = tStartNs;
            this.tEndNs = tEndNs;
            this.probs = probs;
            this.inferenceMs = inferenceMs;
            this.finalizedCandidate = finalizedCandidate;
        }
    }

    private final ModelSpec model;
    private final long stepNs;
    private final long maxGapNs;
    private final int winSamples;
    private final int horizonSamples;
    private final long windowNs;
    private final long strideNs;

    private final CausalPreprocessor.RawStream acc = new CausalPreprocessor.RawStream(3, 2500);
    private final CausalPreprocessor.RawStream gyr = new CausalPreprocessor.RawStream(3, 2500);
    private final CausalPreprocessor.RawStream mag = new CausalPreprocessor.RawStream(3, 2500);
    private final CausalPreprocessor.RawStream grv = new CausalPreprocessor.RawStream(4, 2500);
    private final CausalPreprocessor.PressureStream prs;
    private final EventDecoder.StreamingDecoder decoder;

    // 승차 시작 시점의 스냅샷을 저장해 장시간 탑승(>25초) 후에도 출발 기압·자기장·Wi-Fi 를 잃지 않게 함
    private static final class PreRideSnapshot {
        long tStartNs;
        double pBefore;
        double magMed;
        double magIqr;
        List<String> topAps;
    }

    private PreRideSnapshot activeSnapshot;
    private final Deque<LobbyReIdEngine.WifiObs> wifiBuf = new ArrayDeque<>();
    private final List<LobbyReIdEngine.LobbyTemplate> templates = new ArrayList<>();
    private final Map<Integer, String> knownFloorLabels = new HashMap<>();

    private double hpaPerFloor = LobbyReIdEngine.DEFAULT_HPA_PER_FLOOR;
    private String refFloorLabel = "";
    private double refPressureHpa = Double.NaN;
    private long t0Ns = -1L;
    private long nextWindowEndNs = -1L;
    private long latestEventNs = -1L;
    private long lastMotionNs = -1L;

    // 성능 계측
    private int windowsEvaluated = 0;
    private double lastInferenceMs = 0.0;
    private double maxInferenceMs = 0.0;
    private double[] lastProbs = new double[]{1.0, 0.0, 0.0};

    public RealTimeDetector(ModelSpec model) {
        this.model = model;
        this.stepNs = Math.round(1e9 / model.gridFsHz);
        this.maxGapNs = Math.round(model.maxGapS * 1e9);
        this.winSamples = (int) Math.round(model.windowS * model.gridFsHz);
        this.horizonSamples = 4 * winSamples; // 8 s 문맥
        this.windowNs = Math.round(model.windowS * 1e9);
        this.strideNs = Math.round(model.strideS * 1e9);
        this.prs = new CausalPreprocessor.PressureStream(maxGapNs, model.prsEmaAlpha);
        this.decoder = new EventDecoder.StreamingDecoder(model.decoding);
    }

    public void setBuildingContext(double hpaPerFloor, String initialFloor,
                                   List<String> floorLabels,
                                   List<LobbyReIdEngine.LobbyTemplate> lobbyTemplates) {
        this.refFloorLabel = initialFloor == null ? "" : initialFloor.trim();
        updateBuildingTemplates(hpaPerFloor, floorLabels, lobbyTemplates);
    }

    /** 세션 중 기준층(refFloorLabel)·기준기압은 유지한 채 기압 보정값·층 라벨·로비 지문만 갱신한다. */
    public void updateBuildingTemplates(double hpaPerFloor,
                                        List<String> floorLabels,
                                        List<LobbyReIdEngine.LobbyTemplate> lobbyTemplates) {
        this.hpaPerFloor = (Double.isFinite(hpaPerFloor) && Math.abs(hpaPerFloor) >= 0.05)
                ? hpaPerFloor : LobbyReIdEngine.DEFAULT_HPA_PER_FLOOR;
        this.knownFloorLabels.clear();
        if (floorLabels != null) {
            for (String fl : floorLabels) {
                Integer idx = LobbyReIdEngine.parseFloorNumber(fl);
                if (idx != null) this.knownFloorLabels.putIfAbsent(idx, fl);
            }
        }
        this.templates.clear();
        if (lobbyTemplates != null) this.templates.addAll(lobbyTemplates);
    }

    public void addLobbyTemplate(LobbyReIdEngine.LobbyTemplate template) {
        if (template != null) this.templates.add(template);
    }

    /** 사용자가 층을 확인했을 때 기준층과 기준 기압을 갱신한다. */
    public void updateFloorReference(String floorLabel, double pressureHpa) {
        if (floorLabel != null && !floorLabel.isEmpty()) {
            this.refFloorLabel = floorLabel;
            if (Double.isFinite(pressureHpa)) this.refPressureHpa = pressureHpa;
        }
    }

    public void onWifiObservation(long tRecvNs, long tSeenUs, String apId, int rssiDbm) {
        wifiBuf.addLast(new LobbyReIdEngine.WifiObs(tRecvNs, tSeenUs, apId, rssiDbm));
        while (!wifiBuf.isEmpty() && (tRecvNs - wifiBuf.peekFirst().tRecvNs) > WIFI_KEEP_NS) {
            wifiBuf.removeFirst();
        }
    }

    // 수집 앱 Csv.sensorRow의 Float.toString을 거친 Python 입력과 같은 정밀도로 맞춘다.
    // 특히 기압의 작은 차분을 계산할 때 float를 double로 바로 승격하면 값이 달라진다.
    private static double loggedValue(float value) {
        return value == 0f ? value : Double.parseDouble(Float.toString(value));
    }

    public WindowResult onSensorSample(int sensorIdx, long tEventNs, long tRecvNs,
                                       float v0, float v1, float v2, float v3) {
        if (model.decoding.requirePair) {
            return onSensorSample(sensorIdx, tEventNs, tRecvNs,
                    loggedValue(v0), loggedValue(v1), loggedValue(v2), loggedValue(v3));
        }
        return onSensorSample(sensorIdx, tEventNs, tRecvNs, (double) v0, v1, v2, v3);
    }

    /**
     * 센서 샘플 1개를 입력한다. 2초 출력 주기가 도래하면 즉시 추론을 실행하고 {@link WindowResult} 를 반환한다.
     * (아직 다음 2초 창 경계 전이면 null 반환.)
     */
    public WindowResult onSensorSample(int sensorIdx, long tEventNs, long tRecvNs,
                                       double v0, double v1, double v2, double v3) {
        if (t0Ns < 0) {
            t0Ns = tEventNs;
            nextWindowEndNs = t0Ns + windowNs;
            lastMotionNs = tEventNs;
        }
        // 서로 다른 센서의 첫 샘플은 발생 순서와 수신 순서가 다를 수 있다.
        if (model.decoding.requirePair && windowsEvaluated == 0 && tEventNs < t0Ns) {
            t0Ns = tEventNs;
            nextWindowEndNs = t0Ns + windowNs;
        }
        if (tEventNs > latestEventNs) latestEventNs = tEventNs;

        switch (sensorIdx) {
            case SENSOR_ACC:
                acc.add(tEventNs, tRecvNs, v0, v1, v2, 0.0);
                double am = Math.sqrt(v0 * v0 + v1 * v1 + v2 * v2);
                if (Math.abs(am - model.gravityStd) > MOTION_ACC_THRESH) lastMotionNs = Math.max(lastMotionNs, tEventNs);
                break;
            case SENSOR_GYR:
                gyr.add(tEventNs, tRecvNs, v0, v1, v2, 0.0);
                double gm = Math.sqrt(v0 * v0 + v1 * v1 + v2 * v2);
                if (gm > MOTION_GYR_THRESH) lastMotionNs = Math.max(lastMotionNs, tEventNs);
                break;
            case SENSOR_MAG:
                mag.add(tEventNs, tRecvNs, v0, v1, v2, 0.0);
                break;
            case SENSOR_GRV:
                grv.add(tEventNs, tRecvNs, v0, v1, v2, v3);
                break;
            case SENSOR_PRS:
                prs.add(tEventNs, tRecvNs, v0);
                break;
            default:
                return null;
        }

        // 세션 시작 첫 3초 기준 기압 초기화
        if (!Double.isFinite(refPressureHpa) && prs.size() > 0 && (tEventNs - t0Ns) >= LobbyReIdEngine.PRS_STABLE_NS) {
            refPressureHpa = slicePressureMedian(t0Ns, t0Ns + LobbyReIdEngine.PRS_STABLE_NS, tEventNs);
        }

        if (tEventNs < nextWindowEndNs) return null;

        // 2초 창 평가(최대 1회씩 진행해 지연 폭주 방지)
        long winEndNs = nextWindowEndNs;
        long winStartNs = winEndNs - windowNs;
        nextWindowEndNs += strideNs;
        // 아주 긴 센서 공백이 있었으면 건너뜀
        if (tEventNs - nextWindowEndNs > 60_000_000_000L) {
            long skips = (tEventNs - nextWindowEndNs) / strideNs;
            nextWindowEndNs += skips * strideNs;
        }
        return evaluateWindow(winStartNs, winEndNs);
    }

    private WindowResult evaluateWindow(long winStartNs, long winEndNs) {
        long tWall0 = System.nanoTime();

        // 현재 창 [winStartNs, winEndNs) 및 과거 8초 문맥 격자 생성
        long horizonStartNs = Math.max(t0Ns, winEndNs - (long) horizonSamples * stepNs);
        int nGrid = (int) ((winEndNs - horizonStartNs) / stepNs);
        if (nGrid < winSamples) nGrid = winSamples;
        long[] tGrid = new long[nGrid];
        long gridBase = winEndNs - (long) nGrid * stepNs;
        for (int i = 0; i < nGrid; i++) tGrid[i] = gridBase + (long) i * stepNs;

        CausalPreprocessor.GridSlice slice = CausalPreprocessor.resampleToGrid(
                acc, gyr, mag, grv, prs, tGrid, maxGapNs);

        int start2s = nGrid - winSamples;
        double[] rawFeats = FeatureExtractor.extractWindowFeatures(slice, start2s, nGrid, winEndNs, model);
        // 결측 대치·표준화 전 2초 기압차를 병합 판정까지 보존한다.
        int index = model.decoding.pressureDeltaIndex;
        double deltaHpa = index < 0 ? Double.NaN : rawFeats[index];
        double[] probs = model.predictProba(rawFeats);
        lastProbs = probs;

        if (model.decoding.requirePair) decoder.markSessionStart(t0Ns);
        long prevPendingStart = decoder.pendingStartNs();
        EventDecoder.DecodedEvent finalized = decoder.onWindow(winStartNs, winEndNs, probs, deltaHpa);
        long curPendingStart = decoder.pendingStartNs();

        RideCandidate cand = null;
        if (finalized != null) {
            cand = buildCandidate(finalized, activeSnapshot, winEndNs);
        }
        if (curPendingStart < 0) activeSnapshot = null;

        // 새 양성 구간이 열리면 승차 직전 스냅샷을 캡처해 둔다 (이전 후보 마감 이후에 갱신)
        if (curPendingStart >= 0 && curPendingStart != prevPendingStart) {
            activeSnapshot = capturePreRideSnapshot(curPendingStart);
        }

        double inferMs = (System.nanoTime() - tWall0) / 1e6;
        windowsEvaluated++;
        lastInferenceMs = inferMs;
        if (inferMs > maxInferenceMs) maxInferenceMs = inferMs;

        // 오래된 원시 샘플 정리
        long keepFrom = winEndNs - HISTORY_KEEP_NS;
        acc.pruneBefore(keepFrom);
        gyr.pruneBefore(keepFrom);
        mag.pruneBefore(keepFrom);
        grv.pruneBefore(keepFrom);
        prs.pruneBefore(keepFrom);

        return new WindowResult(winStartNs, winEndNs, probs, inferMs, cand);
    }

    /** 세션 종료 시 진행 중인 탑승 후보가 있으면 마감 방출한다. */
    public RideCandidate flush() {
        return flush(latestEventNs);
    }

    /** 센서 수신 중단 후 같은 elapsedRealtimeNanos 시간축의 종료 시각으로 한 번 마감한다. */
    public RideCandidate flush(long sessionEndNs) {
        EventDecoder.DecodedEvent finalized = decoder.flush(sessionEndNs);
        if (finalized == null) {
            activeSnapshot = null;
            return null;
        }
        long decNs = Math.max(latestEventNs, finalized.tEndNs);
        RideCandidate cand = buildCandidate(finalized, activeSnapshot, decNs);
        activeSnapshot = null;
        return cand;
    }

    private PreRideSnapshot capturePreRideSnapshot(long tStartNs) {
        PreRideSnapshot snap = new PreRideSnapshot();
        snap.tStartNs = tStartNs;
        snap.pBefore = slicePressureMedian(tStartNs - LobbyReIdEngine.PRS_STABLE_NS, tStartNs, tStartNs);
        double[] magFeat = extractPreRideMag(tStartNs);
        snap.magMed = magFeat != null ? magFeat[0] : Double.NaN;
        snap.magIqr = magFeat != null ? magFeat[1] : Double.NaN;
        snap.topAps = LobbyReIdEngine.extractFreshWifiTopAps(
                new ArrayList<>(wifiBuf), tStartNs, LobbyReIdEngine.DEFAULT_WIFI_MAX_AGE_S, LobbyReIdEngine.TOP_K_APS);
        return snap;
    }

    private RideCandidate buildCandidate(EventDecoder.DecodedEvent ev, PreRideSnapshot snap, long tNowNs) {
        double pBefore = (snap != null && Double.isFinite(snap.pBefore))
                ? snap.pBefore
                : slicePressureMedian(ev.tStartNs - LobbyReIdEngine.PRS_STABLE_NS, ev.tStartNs, tNowNs);
        double pAfter = slicePressureMedian(ev.tEndNs, ev.tEndNs + LobbyReIdEngine.PRS_STABLE_NS, tNowNs);
        if (!Double.isFinite(pAfter)) {
            // 직후 3초가 아직 부족하면 종료 직전~현재 구간으로 폴백
            pAfter = slicePressureMedian(ev.tEndNs - 1_000_000_000L, tNowNs, tNowNs);
        }

        double deltaP = (Double.isFinite(pBefore) && Double.isFinite(pAfter)) ? (pAfter - pBefore) : Double.NaN;
        int deltaFloors = LobbyReIdEngine.estimateDeltaFloors(pBefore, pAfter, hpaPerFloor);
        String direction = deltaFloors > 0 ? "up" : (deltaFloors < 0 ? "down" : "");

        String fromFloor = "";
        String toFloor = "";
        boolean missingDepartureWithPressureRef = false;
        if (!refFloorLabel.isEmpty() && Double.isFinite(refPressureHpa)) {
            if (Double.isFinite(pBefore)) {
                String pf = LobbyReIdEngine.predictFloorFromDeltaP(refFloorLabel, refPressureHpa, pBefore, hpaPerFloor, knownFloorLabels);
                if (pf != null) fromFloor = pf;
            }
            if (fromFloor.isEmpty()) {
                missingDepartureWithPressureRef = true;
            }
            if (Double.isFinite(pAfter)) {
                // 출발·도착층을 세션 기준 기압(refPressureHpa)에서 독립 추정해 사전 공백 및 이중 반올림 오차를 방지한다(reid.py 동일).
                String pt = LobbyReIdEngine.predictFloorFromDeltaP(refFloorLabel, refPressureHpa, pAfter, hpaPerFloor, knownFloorLabels);
                if (pt != null) toFloor = pt;
            }
        } else if (!refFloorLabel.isEmpty()) {
            fromFloor = refFloorLabel;
            // 기압계 미탑재 등으로 Δ기압이 결측(NaN)이면 도착층을 임의로 발명하지 않고 비워 둔다.
            if (Double.isFinite(deltaP)) {
                Integer fi = LobbyReIdEngine.parseFloorNumber(fromFloor);
                if (fi != null) toFloor = LobbyReIdEngine.formatFloorNumber(fi + deltaFloors, knownFloorLabels);
            }
        }

        List<String> topAps = snap != null ? snap.topAps
                : LobbyReIdEngine.extractFreshWifiTopAps(new ArrayList<>(wifiBuf), ev.tStartNs,
                LobbyReIdEngine.DEFAULT_WIFI_MAX_AGE_S, LobbyReIdEngine.TOP_K_APS);
        double magMed = snap != null ? snap.magMed : Double.NaN;
        double magIqr = snap != null ? snap.magIqr : Double.NaN;

        LobbyReIdEngine.MatchResult match;
        if (missingDepartureWithPressureRef) {
            // 탑승 전 기압 공백 등으로 출발층이 비어 있는 경우 타 층 로비로 오매칭되지 않도록 로비 매칭을 보류한다(reid.py 동일).
            match = new LobbyReIdEngine.MatchResult(null, 0L, 0.0, 0.0, false, false);
        } else {
            Set<String> apSet = new HashSet<>(topAps);
            match = LobbyReIdEngine.matchLobby(
                    fromFloor, apSet, magMed, magIqr, templates, true);
        }

        return new RideCandidate(
                ev.kind, ev.tStartNs, ev.tEndNs, ev.score, ev.nWindows,
                fromFloor, toFloor, deltaFloors, direction,
                match.lobbyName, match.isNewLobbyCandidate, match.matchedFacilityId,
                topAps, magMed, magIqr, deltaP);
    }

    private double slicePressureMedian(long tStartNs, long tEndNs, long tDecNs) {
        int n = prs.size();
        if (n == 0) return Double.NaN;
        double[] buf = new double[n];
        int c = 0;
        for (int i = 0; i < n; i++) {
            long t = prs.tEvent(i);
            if (t >= tStartNs && t <= tEndNs && prs.emaAvail(i) <= tDecNs && Double.isFinite(prs.ema(i))) {
                buf[c++] = prs.ema(i);
            }
        }
        return LobbyReIdEngine.median(buf, c);
    }

    private double[] extractPreRideMag(long tRefNs) {
        int n = mag.size();
        if (n < 5) return null;
        long lo = tRefNs - LobbyReIdEngine.MAG_WINDOW_NS;
        double[] tmp = new double[n];
        int c = 0;
        for (int i = 0; i < n; i++) {
            long t = mag.tEvent(i);
            long avail = Math.max(t, mag.tRecv(i));
            if (t >= lo && t <= tRefNs && avail <= tRefNs) {
                double x = mag.val(i, 0), y = mag.val(i, 1), z = mag.val(i, 2);
                if (Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z)) {
                    tmp[c++] = Math.sqrt(x * x + y * y + z * z);
                }
            }
        }
        if (c < 5) return null;
        double[] exact = new double[c];
        System.arraycopy(tmp, 0, exact, 0, c);
        return LobbyReIdEngine.extractMagMedianIqr(exact);
    }

    /** 센서 샘플이 아직 하나도 도착하지 않아도 세션 시작 시각 기준으로 15분 무이동 타이머를 개시한다. */
    public void markSessionStart(long startElapsedNs) {
        if (model.decoding.requirePair) decoder.markSessionStart(startElapsedNs);
        if (startElapsedNs > 0 && lastMotionNs < 0) {
            lastMotionNs = startElapsedNs;
        }
    }

    public boolean isIdleTimedOut(long nowNs, long idleLimitNs) {
        return lastMotionNs > 0 && (nowNs - lastMotionNs) >= idleLimitNs;
    }

    public long lastMotionNs() { return lastMotionNs; }
    public int windowsEvaluated() { return windowsEvaluated; }
    public double lastInferenceMs() { return lastInferenceMs; }
    public double maxInferenceMs() { return maxInferenceMs; }
    public double[] lastProbs() { return lastProbs; }
}
