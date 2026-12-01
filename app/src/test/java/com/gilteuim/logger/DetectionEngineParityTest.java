package com.gilteuim.logger;

import static org.junit.Assert.*;

import com.gilteuim.logger.data.LobbyFingerprintEntity;
import com.gilteuim.logger.data.RideCandidateEntity;
import com.gilteuim.logger.detect.FacilityManager;
import com.gilteuim.logger.detect.RideNotifier;
import com.gilteuim.logger.detect.engine.CausalPreprocessor;
import com.gilteuim.logger.detect.engine.EventDecoder;
import com.gilteuim.logger.detect.engine.FeatureExtractor;
import com.gilteuim.logger.detect.engine.LobbyReIdEngine;
import com.gilteuim.logger.detect.engine.ModelSpec;
import com.gilteuim.logger.detect.engine.RealTimeDetector;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 분석 파이프라인(analysis/export_model.py, features.py, preprocess.py, decoding.py, reid.py)의
 * 참조 테스트 벡터와 Java 엔진 출력이 허용 오차 안에서 정확히 일치함을 검증한다.
 */
public class DetectionEngineParityTest {
    private static final double FEAT_ATOL = 1e-6;
    private static final double FEAT_RTOL = 1e-5;
    private static final double PROB_ATOL = 1e-5;

    private static String readAssetModel() throws Exception {
        File f = new File("src/main/assets/model_export.json");
        if (!f.isFile()) f = new File("app/src/main/assets/model_export.json");
        assertTrue("assets/model_export.json must exist", f.isFile());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static String readTestResource(String name) throws Exception {
        try (InputStream is = DetectionEngineParityTest.class.getClassLoader().getResourceAsStream(name)) {
            assertNotNull("Test resource missing: " + name, is);
            byte[] buf = is.readAllBytes();
            return new String(buf, StandardCharsets.UTF_8);
        }
    }

    private static void assertClose(String label, double expected, double actual, double atol, double rtol) {
        if (Double.isNaN(expected)) {
            assertTrue(label + " expected NaN, got " + actual, Double.isNaN(actual));
            return;
        }
        double tol = atol + rtol * Math.abs(expected);
        double err = Math.abs(expected - actual);
        assertTrue(label + " mismatch: expected=" + expected + " actual=" + actual + " err=" + err + " tol=" + tol,
                err <= tol);
    }

    /** 1. assets/model_export.json (logreg full 70 features) + java_reference_vectors.json 1:1 일치 검증. */
    @Test public void logregFeaturesAndProbabilitiesMatchPythonReferenceVectors() throws Exception {
        ModelSpec model = ModelSpec.fromJson(readAssetModel());
        assertEquals("logreg", model.classifierType);
        assertEquals(70, model.featureNames.length);
        assertTrue(model.useGravity && model.usePressure && model.useContext8s);

        verifyReferenceVectors(model, new JSONObject(readTestResource("java_reference_vectors.json")));
    }

    /** 2. GBM 모델 export + 참조 벡터 1:1 일치 검증(향후 최종 모델이 GBM 으로 확정되어도 즉시 교체 가능). */
    @Test public void gbmProbabilitiesMatchPythonReferenceVectors() throws Exception {
        ModelSpec gbm = ModelSpec.fromJson(readTestResource("gbm_model_export.json"));
        assertEquals("gbm", gbm.classifierType);
        verifyReferenceVectors(gbm, new JSONObject(readTestResource("gbm_reference_vectors.json")));
    }

    private void verifyReferenceVectors(ModelSpec model, JSONObject vdoc) throws Exception {
        JSONArray vectors = vdoc.getJSONArray("vectors");
        assertTrue("Reference vectors must be non-empty", vectors.length() > 0);

        double maxFeatErr = 0.0;
        double maxProbErr = 0.0;

        for (int vi = 0; vi < vectors.length(); vi++) {
            JSONObject vec = vectors.getJSONObject(vi);
            String vid = vec.getString("vector_id");
            int n = vec.getInt("n_samples");
            int curOffset = vec.getInt("current_window_offset");
            JSONObject inp = vec.getJSONObject("inputs_100hz");

            JSONArray tRel = inp.getJSONArray("t_rel_s");
            JSONArray accArr = inp.getJSONArray("acc");
            JSONArray gyrArr = inp.getJSONArray("gyr");
            JSONArray magArr = inp.getJSONArray("mag");
            JSONArray grvArr = inp.getJSONArray("grv");
            JSONArray prsArr = inp.getJSONArray("prs_smoothed");

            long[] tGrid = new long[n];
            double[][] acc = new double[n][3];
            double[][] gyr = new double[n][3];
            double[][] mag = new double[n][3];
            double[][] grv = new double[n][4];
            double[] prs = new double[n];
            double[] aZ = new double[n];
            double[] aH = new double[n];
            long[] zeros = new long[n];
            double[] rot = new double[4];

            for (int i = 0; i < n; i++) {
                tGrid[i] = Math.round(tRel.getDouble(i) * 1e9);
                readVec(accArr.getJSONArray(i), acc[i]);
                readVec(gyrArr.getJSONArray(i), gyr[i]);
                readVec(magArr.getJSONArray(i), mag[i]);
                readVec(grvArr.getJSONArray(i), grv[i]);
                prs[i] = prsArr.isNull(i) ? Double.NaN : prsArr.getDouble(i);
                CausalPreprocessor.rotateAccToWorld(
                        acc[i][0], acc[i][1], acc[i][2],
                        grv[i][0], grv[i][1], grv[i][2], grv[i][3], rot);
                aZ[i] = rot[2];
                aH[i] = rot[3];
            }

            CausalPreprocessor.GridSlice slice = new CausalPreprocessor.GridSlice(
                    tGrid, acc, gyr, mag, grv, prs, prs, aZ, aH,
                    zeros, zeros, zeros, zeros, zeros, zeros);

            long tDecNs = tGrid[n - 1] + 10_000_000L;
            double[] actualFeats = FeatureExtractor.extractWindowFeatures(slice, curOffset, n, tDecNs, model);
            double[] actualStd = model.standardize(actualFeats);
            double[] actualProbs = model.predictProbaFromStandardized(actualStd);

            JSONObject exp = vec.getJSONObject("expected");
            JSONArray expFeats = exp.getJSONArray("features");
            JSONArray expStd = exp.getJSONArray("standardized_features");
            JSONArray expProbs = exp.getJSONArray("probabilities");

            assertEquals(expFeats.length(), actualFeats.length);
            for (int j = 0; j < actualFeats.length; j++) {
                double ef = expFeats.isNull(j) ? Double.NaN : expFeats.getDouble(j);
                assertClose(vid + " feat[" + j + ":" + model.featureNames[j] + "]", ef, actualFeats[j], FEAT_ATOL, FEAT_RTOL);
                if (Double.isFinite(ef)) maxFeatErr = Math.max(maxFeatErr, Math.abs(ef - actualFeats[j]));
                assertClose(vid + " std[" + j + "]", expStd.getDouble(j), actualStd[j], 1e-4, 1e-4);
            }
            for (int c = 0; c < actualProbs.length; c++) {
                double ep = expProbs.getDouble(c);
                assertClose(vid + " prob[" + c + "]", ep, actualProbs[c], PROB_ATOL, 0.0);
                maxProbErr = Math.max(maxProbErr, Math.abs(ep - actualProbs[c]));
            }
            assertEquals(vid + " predicted_class", exp.getString("predicted_class"), model.predictedClass(actualProbs));
        }
        System.out.printf("Parity [%s]: vectors=%d maxFeatErr=%.3e maxProbErr=%.3e%n",
                model.classifierType, vectors.length(), maxFeatErr, maxProbErr);
    }

    /** 3. 원시 불규칙 센서 스트림 → 인과 100Hz 리샘플링(>0.5s 공백 결측 포함) → 특징 → 확률 전체 경로 Python 일치 검증. */
    @Test public void rawSensorStreamPreprocessAndInferenceMatchesPython() throws Exception {
        ModelSpec model = ModelSpec.fromJson(readAssetModel());
        JSONObject rawDoc = new JSONObject(readTestResource("raw_stream_reference.json"));
        long t0 = rawDoc.getLong("t0_ns");
        JSONObject sensors = rawDoc.getJSONObject("raw_sensors");

        CausalPreprocessor.RawStream acc = loadRaw(sensors.getJSONArray("ACC"), 3);
        CausalPreprocessor.RawStream gyr = loadRaw(sensors.getJSONArray("GYR"), 3);
        CausalPreprocessor.RawStream mag = loadRaw(sensors.getJSONArray("MAG"), 3);
        CausalPreprocessor.RawStream grv = loadRaw(sensors.getJSONArray("GRV"), 4);
        CausalPreprocessor.PressureStream prs = new CausalPreprocessor.PressureStream(
                CausalPreprocessor.MAX_GAP_NS, CausalPreprocessor.PRS_EMA_ALPHA);
        JSONArray prsArr = sensors.getJSONArray("PRS");
        for (int i = 0; i < prsArr.length(); i++) {
            JSONArray r = prsArr.getJSONArray(i);
            prs.add(r.getLong(0), r.getLong(1), r.getDouble(2));
        }

        JSONArray wins = rawDoc.getJSONArray("windows");
        assertTrue(wins.length() >= 8);
        int totalSteps = wins.length() * 200;
        long[] tGrid = new long[totalSteps];
        for (int i = 0; i < totalSteps; i++) tGrid[i] = t0 + (long) i * CausalPreprocessor.GRID_STEP_NS;

        long tBench0 = System.nanoTime();
        CausalPreprocessor.GridSlice slice = CausalPreprocessor.resampleToGrid(
                acc, gyr, mag, grv, prs, tGrid, CausalPreprocessor.MAX_GAP_NS);

        for (int wi = 0; wi < wins.length(); wi++) {
            JSONObject w = wins.getJSONObject(wi);
            int start2s = wi * 200;
            int endIdx = start2s + 200;
            long tDec = w.getLong("t_end_ns");
            double[] feats = FeatureExtractor.extractWindowFeatures(slice, start2s, endIdx, tDec, model);
            double[] probs = model.predictProba(feats);

            JSONArray expF = w.getJSONArray("expected_features");
            JSONArray expP = w.getJSONArray("expected_probs");
            for (int j = 0; j < feats.length; j++) {
                double ef = expF.isNull(j) ? Double.NaN : expF.getDouble(j);
                assertClose("raw_win[" + wi + "] feat[" + model.featureNames[j] + "]", ef, feats[j], 1e-5, 1e-4);
            }
            for (int c = 0; c < probs.length; c++) {
                assertClose("raw_win[" + wi + "] prob[" + c + "]", expP.getDouble(c), probs[c], 1e-4, 0.0);
            }
        }
        double totalMs = (System.nanoTime() - tBench0) / 1e6;
        double avgMs = totalMs / wins.length();
        System.out.printf("Raw stream parity: %d windows in %.2f ms (avg %.2f ms/window, budget 2000 ms)%n",
                wins.length(), totalMs, avgMs);
        assertTrue("Inference must finish well within 2000 ms budget, got " + avgMs, avgMs < 200.0);
    }

    /** 4. >0.5 s 센서 공백은 보간하지 않고 결측(NaN)으로 처리함을 검증. */
    @Test public void gapOver500msIsMaskedNotInterpolated() {
        CausalPreprocessor.RawStream acc = new CausalPreprocessor.RawStream(3, 16);
        long t0 = 1_000_000_000L;
        acc.add(t0, t0, 0, 0, 9.8, 0);
        acc.add(t0 + 600_000_000L, t0 + 600_000_000L, 0, 0, 10.8, 0); // 600 ms gap > 500 ms
        acc.add(t0 + 610_000_000L, t0 + 610_000_000L, 0, 0, 10.8, 0); // 10 ms gap <= 500 ms

        long[] grid = {t0, t0 + 300_000_000L, t0 + 605_000_000L};
        CausalPreprocessor.GridSlice sl = CausalPreprocessor.resampleToGrid(
                acc, null, null, null, null, grid, CausalPreprocessor.MAX_GAP_NS);
        assertEquals(9.8, sl.acc[0][2], 1e-9);
        assertTrue("Interior of 600ms gap must be NaN", Double.isNaN(sl.acc[1][2]));
        assertEquals(10.8, sl.acc[2][2], 1e-9);
    }

    /** 5. 사건 디코더(배치 + 온라인 스트리밍)가 Python decoding.py 결과와 100% 일치함을 검증. */
    @Test public void eventDecoderMatchesPythonReference() throws Exception {
        JSONObject doc = new JSONObject(readTestResource("decoding_reference.json"));
        JSONObject dp = doc.getJSONObject("decoding");
        ModelSpec.DecodingParams params = new ModelSpec.DecodingParams(
                dp.getDouble("prob_threshold_elevator"),
                dp.getDouble("prob_threshold_escalator"),
                dp.getDouble("min_duration_s"),
                dp.getDouble("max_merge_gap_s"));

        JSONArray wins = doc.getJSONArray("windows");
        long[] tStarts = new long[wins.length()];
        long[] tEnds = new long[wins.length()];
        double[][] probs = new double[wins.length()][3];
        for (int i = 0; i < wins.length(); i++) {
            JSONObject w = wins.getJSONObject(i);
            tStarts[i] = w.getLong("t_start_ns");
            tEnds[i] = w.getLong("t_end_ns");
            JSONArray p = w.getJSONArray("probs");
            for (int c = 0; c < 3; c++) probs[i][c] = p.getDouble(c);
        }

        List<EventDecoder.DecodedEvent> actual = EventDecoder.decodeBatch(tStarts, tEnds, probs, params);
        JSONArray expected = doc.getJSONArray("expected_events");
        assertEquals(expected.length(), actual.size());
        for (int i = 0; i < expected.length(); i++) {
            JSONObject e = expected.getJSONObject(i);
            EventDecoder.DecodedEvent a = actual.get(i);
            assertEquals(e.getString("kind"), a.kind);
            assertEquals(e.getLong("t_start_ns"), a.tStartNs);
            assertEquals(e.getLong("t_end_ns"), a.tEndNs);
            assertEquals(e.getInt("n_windows"), a.nWindows);
            assertEquals(e.getLong("t_confirm_ns"), a.tConfirmNs);
            assertEquals(e.getDouble("score"), a.score, 1e-9);
        }
    }

    /** 6. 층·로비 재식별 규칙(analysis/reid.py) 검증: 승차 전 Wi-Fi 인과성, 15초 컷, 기압 Δ층, 자기장+Jaccard 매칭 및 새 로비 후보. */
    @Test public void lobbyReIdFollowsAnalysisRules() {
        assertEquals(Integer.valueOf(-1), LobbyReIdEngine.parseFloorNumber("B2"));
        assertEquals(Integer.valueOf(0), LobbyReIdEngine.parseFloorNumber("B1"));
        assertEquals(Integer.valueOf(1), LobbyReIdEngine.parseFloorNumber("1F"));
        assertEquals(Integer.valueOf(3), LobbyReIdEngine.parseFloorNumber("3층"));

        Map<Integer, String> floors = new HashMap<>();
        floors.put(0, "B1"); floors.put(1, "1"); floors.put(2, "2"); floors.put(3, "3");
        // -0.42 hPa/floor -> 2 floors up = -0.84 hPa
        assertEquals("3", LobbyReIdEngine.predictFloorFromDeltaP("1", 1013.0, 1012.16, -0.42, floors));
        assertEquals("B1", LobbyReIdEngine.predictFloorFromDeltaP("1", 1013.0, 1013.42, -0.42, floors));

        // Wi-Fi causality: post-boarding scan (t_recv > t_board) and stale (>15s) excluded
        long tBoard = 100_000_000_000L;
        List<LobbyReIdEngine.WifiObs> obs = Arrays.asList(
                new LobbyReIdEngine.WifiObs(tBoard - 1_000_000_000L, (tBoard - 5_000_000_000L) / 1000L, "ap_fresh_1", -55),
                new LobbyReIdEngine.WifiObs(tBoard - 1_000_000_000L, (tBoard - 14_000_000_000L) / 1000L, "ap_fresh_2", -62),
                new LobbyReIdEngine.WifiObs(tBoard - 1_000_000_000L, (tBoard - 16_000_000_000L) / 1000L, "ap_stale", -40),
                new LobbyReIdEngine.WifiObs(tBoard + 500_000_000L, (tBoard - 2_000_000_000L) / 1000L, "ap_future_recv", -30)
        );
        List<String> top = LobbyReIdEngine.extractFreshWifiTopAps(obs, tBoard, 15.0, 5);
        assertEquals(Arrays.asList("ap_fresh_1", "ap_fresh_2"), top);

        // Lobby matching: existing lobby matched; unseen AP + distant mag -> new lobby candidate
        LobbyReIdEngine.LobbyTemplate east = new LobbyReIdEngine.LobbyTemplate(10L, "1", "동문");
        east.apSets.add(new HashSet<>(Arrays.asList("ap_fresh_1", "ap_fresh_2", "ap_east_3")));
        east.magMeds.add(45.0); east.magIqrs.add(2.0);
        LobbyReIdEngine.LobbyTemplate west = new LobbyReIdEngine.LobbyTemplate(20L, "1", "서문");
        west.apSets.add(new HashSet<>(Arrays.asList("ap_west_1", "ap_west_2", "ap_west_3")));
        west.magMeds.add(62.0); west.magIqrs.add(5.0);

        LobbyReIdEngine.MatchResult mEast = LobbyReIdEngine.matchLobby(
                "1", new HashSet<>(top), 45.2, 2.1, Arrays.asList(east, west), true);
        assertTrue(mEast.autoMatched);
        assertFalse(mEast.isNewLobbyCandidate);
        assertEquals("동문", mEast.lobbyName);
        assertEquals(10L, mEast.matchedFacilityId);

        LobbyReIdEngine.MatchResult mNew = LobbyReIdEngine.matchLobby(
                "1", new HashSet<>(Arrays.asList("ap_unknown_1", "ap_unknown_2")), 95.0, 12.0,
                Arrays.asList(east, west), true);
        assertFalse(mNew.autoMatched);
        assertTrue(mNew.isNewLobbyCandidate);
        assertNull(mNew.lobbyName);
    }

    /** 7. RealTimeDetector 실시간 스트리밍 추론 시간(2초 주기 내) + 15분 무이동 타임아웃 검증. */
    @Test public void realTimeDetectorRunsWithinLatencyBudgetAndDetectsIdle() throws Exception {
        ModelSpec model = ModelSpec.fromJson(readAssetModel());
        RealTimeDetector det = new RealTimeDetector(model);
        det.setBuildingContext(-0.42, "1", Arrays.asList("B1", "1", "2", "3"), Collections.emptyList());

        long t0 = 10_000_000_000L;
        int winCount = 0;
        for (int i = 0; i <= 1000; i++) { // 10 seconds at 100 Hz
            long t = t0 + i * 10_000_000L;
            RealTimeDetector.WindowResult r = det.onSensorSample(RealTimeDetector.SENSOR_ACC, t, t + 1_000_000L, 0.0, 0.0, 9.80665, 0.0);
            det.onSensorSample(RealTimeDetector.SENSOR_GYR, t, t + 1_000_000L, 0.0, 0.0, 0.0, 0.0);
            det.onSensorSample(RealTimeDetector.SENSOR_MAG, t, t + 1_000_000L, 20.0, -5.0, -40.0, 0.0);
            det.onSensorSample(RealTimeDetector.SENSOR_GRV, t, t + 1_000_000L, 0.0, 0.0, 0.0, 1.0);
            if (i % 10 == 0) det.onSensorSample(RealTimeDetector.SENSOR_PRS, t, t + 1_000_000L, 1013.0, 0, 0, 0);
            if (r != null) {
                winCount++;
                assertTrue("Window inference must finish well within 2000 ms", r.inferenceMs < 500.0);
            }
        }
        assertEquals(5, winCount);
        assertFalse(det.isIdleTimedOut(t0 + 10_000_000_000L, RealTimeDetector.DEFAULT_IDLE_TIMEOUT_NS));
        assertTrue(det.isIdleTimedOut(t0 + RealTimeDetector.DEFAULT_IDLE_TIMEOUT_NS + 1_000_000_000L,
                RealTimeDetector.DEFAULT_IDLE_TIMEOUT_NS));
    }

    /** 8. 합성 엘리베이터 탑승 스트림 종단 간 감지: 사건 방출 + 층 변화(+2층, up) + 로비 매칭 검증. */
    @Test public void realTimeDetectorDetectsSyntheticElevatorRideEndToEnd() throws Exception {
        ModelSpec model = ModelSpec.fromJson(readAssetModel());
        RealTimeDetector det = new RealTimeDetector(model);
        LobbyReIdEngine.LobbyTemplate east = new LobbyReIdEngine.LobbyTemplate(101L, "1", "동문");
        east.apSets.add(new HashSet<>(Arrays.asList("ap_e1", "ap_e2", "ap_e3")));
        east.magMeds.add(45.0); east.magIqrs.add(1.0);
        det.setBuildingContext(-0.42, "1", Arrays.asList("B1", "1", "2", "3", "4"), Collections.singletonList(east));

        long t0 = 50_000_000_000L;
        List<RealTimeDetector.RideCandidate> found = new ArrayList<>();
        // 0..10s 보행 접근(1층, 1013.0 hPa), 10..20s 엘리베이터 상승(4층 = -1.68 hPa + 가감속 펄스), 20..30s 보행 이탈(5층)
        for (int i = 0; i <= 3000; i++) {
            double tSec = i * 0.01;
            long t = t0 + i * 10_000_000L;
            if (i == 800) { // 승차 2초 전 신선한 Wi-Fi 스캔 도착
                det.onWifiObservation(t, (t - 1_000_000_000L) / 1000L, "ap_e1", -52);
                det.onWifiObservation(t, (t - 1_000_000_000L) / 1000L, "ap_e2", -58);
                det.onWifiObservation(t, (t - 1_000_000_000L) / 1000L, "ap_e3", -64);
            }
            double ax = 0.0, ay = 0.0, az = 9.80665;
            double gx = 0.0, gy = 0.0, gz = 0.0;
            double prs = 1013.0;
            double magX = 45.0;
            if (tSec >= 10.0 && tSec < 20.0) {
                double u = tSec - 10.0;
                if (u < 2.0) az += 1.25 * Math.sin(Math.PI * u / 2.0);
                else if (u > 8.0) az -= 1.25 * Math.sin(Math.PI * (u - 8.0) / 2.0);
                prs = 1013.0 - 1.68 * (u / 10.0);
                magX = 45.0 + 12.0 * Math.sin(0.5 * u);
            } else {
                // 2 Hz 보행 파형(비탑승 구간)
                ax = 0.9 * Math.sin(2.0 * Math.PI * 2.0 * tSec);
                ay = 0.6 * Math.cos(2.0 * Math.PI * 1.0 * tSec);
                az = 9.80665 + 1.8 * Math.sin(2.0 * Math.PI * 2.0 * tSec);
                gx = 0.5 * Math.sin(2.0 * Math.PI * 2.0 * tSec);
                gz = 0.4 * Math.cos(2.0 * Math.PI * 1.0 * tSec);
                prs = tSec < 10.0 ? 1013.0 : 1011.32;
            }
            RealTimeDetector.WindowResult r = det.onSensorSample(RealTimeDetector.SENSOR_ACC, t, t + 1_000_000L, ax, ay, az, 0.0);
            det.onSensorSample(RealTimeDetector.SENSOR_GYR, t, t + 1_000_000L, gx, gy, gz, 0.0);
            det.onSensorSample(RealTimeDetector.SENSOR_MAG, t, t + 1_000_000L, magX, 0.0, 0.0, 0.0);
            det.onSensorSample(RealTimeDetector.SENSOR_GRV, t, t + 1_000_000L, 0.0, 0.0, 0.0, 1.0);
            if (i % 10 == 0) det.onSensorSample(RealTimeDetector.SENSOR_PRS, t, t + 1_000_000L, prs, 0, 0, 0);
            if (r != null && r.finalizedCandidate != null) found.add(r.finalizedCandidate);
        }
        RealTimeDetector.RideCandidate tail = det.flush();
        if (tail != null) found.add(tail);

        assertFalse("Synthetic elevator ride should emit at least one RideCandidate", found.isEmpty());
        RealTimeDetector.RideCandidate rc = found.get(0);
        assertEquals("elevator", rc.kind);
        assertTrue("Expected upward deltaFloors >= 1, got " + rc.deltaFloors, rc.deltaFloors >= 1);
        assertEquals("up", rc.direction);
        assertEquals("1", rc.fromFloor);
        assertEquals("동문", rc.lobbyName);
        assertEquals(101L, rc.matchedFacilityId);
        assertFalse(rc.isNewLobby);
    }

    /** 9. 지오펜스 ID 파싱 및 시설 기록 헬퍼 검증. */
    @Test public void geofenceAndFacilityHelpersWork() {
        assertEquals("bldg_42", com.gilteuim.logger.geofence.GeofenceManager.requestIdFor(42L));
        assertEquals(42L, com.gilteuim.logger.geofence.GeofenceManager.parseBuildingId("bldg_42"));
        assertEquals(-1L, com.gilteuim.logger.geofence.GeofenceManager.parseBuildingId("bad"));

        assertEquals("B1,1,3", com.gilteuim.logger.detect.FacilityManager.mergeFloorsCsv("B1,1", "1", "3"));
        assertEquals("동문 엘리베이터", com.gilteuim.logger.detect.FacilityManager.defaultFacilityName("동문", "1", "elevator"));
        assertEquals("2층 에스컬레이터", com.gilteuim.logger.detect.FacilityManager.defaultFacilityName("", "2", "escalator"));

        // SQLite NOT NULL 위반 방지: NaN/Infinity 측정값은 명시적으로 null 로 변환되어야 함
        assertNull(com.gilteuim.logger.detect.FacilityManager.finiteOrNull(Double.NaN));
        assertNull(com.gilteuim.logger.detect.FacilityManager.finiteOrNull(Double.POSITIVE_INFINITY));
        assertNull(com.gilteuim.logger.detect.FacilityManager.finiteOrNull((Double) null));
        assertEquals(Double.valueOf(-0.84), com.gilteuim.logger.detect.FacilityManager.finiteOrNull(-0.84));

        // 지오펜스 좌표 범위 검증
        assertTrue(com.gilteuim.logger.geofence.GeofenceManager.isValidCoordinates(37.4500, 126.6535));
        assertFalse(com.gilteuim.logger.geofence.GeofenceManager.isValidCoordinates(91.0, 126.6535));
        assertFalse(com.gilteuim.logger.geofence.GeofenceManager.isValidCoordinates(37.45, 181.0));
        assertFalse(com.gilteuim.logger.geofence.GeofenceManager.isValidCoordinates(Double.NaN, 126.65));
        assertFalse(com.gilteuim.logger.geofence.GeofenceManager.isValidCoordinates(null, 126.65));

        // 수정된 로비/층이 기존 예측 시설과 다르면 다른 시설로 분리되어야 함
        com.gilteuim.logger.data.FacilityEntity east = new com.gilteuim.logger.data.FacilityEntity();
        east.buildingId = 1L; east.kind = "elevator"; east.floorLabel = "1"; east.lobbyName = "동문";
        assertTrue(com.gilteuim.logger.detect.FacilityManager.isCompatibleFacility(east, 1L, "elevator", "1", "동문"));
        assertFalse(com.gilteuim.logger.detect.FacilityManager.isCompatibleFacility(east, 1L, "elevator", "1", "서문"));
        assertFalse(com.gilteuim.logger.detect.FacilityManager.isCompatibleFacility(east, 1L, "elevator", "2", "동문"));
        assertFalse(com.gilteuim.logger.detect.FacilityManager.isCompatibleFacility(east, 1L, "escalator", "1", "동문"));
    }

    /** 10. 템플릿 갱신(updateBuildingTemplates) 시 기존 기준층(refFloorLabel)이 초기화되지 않음을 검증. */
    @Test public void updateBuildingTemplatesPreservesFloorReference() throws Exception {
        ModelSpec model = ModelSpec.fromJson(readAssetModel());
        RealTimeDetector det = new RealTimeDetector(model);
        det.setBuildingContext(-0.42, "1", Arrays.asList("B1", "1", "2", "3", "4", "5"), Collections.emptyList());

        // 첫 탑승 확인 후 새 로비 지문을 반영해 템플릿만 갱신
        LobbyReIdEngine.LobbyTemplate west = new LobbyReIdEngine.LobbyTemplate(202L, "1", "서문");
        west.apSets.add(new HashSet<>(Arrays.asList("ap_w1", "ap_w2")));
        west.magMeds.add(45.0); west.magIqrs.add(1.0);
        det.updateBuildingTemplates(-0.42, Arrays.asList("B1", "1", "2", "3", "4", "5"), Collections.singletonList(west));

        long t0 = 80_000_000_000L;
        List<RealTimeDetector.RideCandidate> found = new ArrayList<>();
        for (int i = 0; i <= 3000; i++) {
            double tSec = i * 0.01;
            long t = t0 + i * 10_000_000L;
            if (i == 800) {
                det.onWifiObservation(t, (t - 1_000_000_000L) / 1000L, "ap_w1", -50);
                det.onWifiObservation(t, (t - 1_000_000_000L) / 1000L, "ap_w2", -55);
            }
            double ax = 0, ay = 0, az = 9.80665, gx = 0, gz = 0, prs = 1013.0, magX = 45.0;
            if (tSec >= 10.0 && tSec < 20.0) {
                double u = tSec - 10.0;
                if (u < 2.0) az += 1.25 * Math.sin(Math.PI * u / 2.0);
                else if (u > 8.0) az -= 1.25 * Math.sin(Math.PI * (u - 8.0) / 2.0);
                prs = 1013.0 - 1.68 * (u / 10.0);
                magX = 45.0 + 12.0 * Math.sin(0.5 * u);
            } else {
                ax = 0.9 * Math.sin(2.0 * Math.PI * 2.0 * tSec);
                ay = 0.6 * Math.cos(2.0 * Math.PI * 1.0 * tSec);
                az = 9.80665 + 1.8 * Math.sin(2.0 * Math.PI * 2.0 * tSec);
                gx = 0.5 * Math.sin(2.0 * Math.PI * 2.0 * tSec);
                gz = 0.4 * Math.cos(2.0 * Math.PI * 1.0 * tSec);
                prs = tSec < 10.0 ? 1013.0 : 1011.32;
            }
            RealTimeDetector.WindowResult r = det.onSensorSample(RealTimeDetector.SENSOR_ACC, t, t + 1_000_000L, ax, ay, az, 0.0);
            det.onSensorSample(RealTimeDetector.SENSOR_GYR, t, t + 1_000_000L, gx, 0.0, gz, 0.0);
            det.onSensorSample(RealTimeDetector.SENSOR_MAG, t, t + 1_000_000L, magX, 0.0, 0.0, 0.0);
            det.onSensorSample(RealTimeDetector.SENSOR_GRV, t, t + 1_000_000L, 0.0, 0.0, 0.0, 1.0);
            if (i % 10 == 0) det.onSensorSample(RealTimeDetector.SENSOR_PRS, t, t + 1_000_000L, prs, 0, 0, 0);
            if (r != null && r.finalizedCandidate != null) found.add(r.finalizedCandidate);
        }
        RealTimeDetector.RideCandidate tail = det.flush();
        if (tail != null) found.add(tail);

        assertFalse(found.isEmpty());
        RealTimeDetector.RideCandidate rc = found.get(0);
        assertEquals("1", rc.fromFloor);
        assertEquals("서문", rc.lobbyName);
        assertEquals(202L, rc.matchedFacilityId);
    }

    /** 11. 기압계 미탑재(기압 샘플 없음) 시 도착층(toFloor)을 1->1 로 임의 생성하지 않고 비워 둠을 검증. */
    @Test public void missingBarometerLeavesDestinationFloorEmpty() throws Exception {
        // 9축+중력 모델이 없어도 기본 모델로 기압 없는 엘리베이터 후보를 강제 확인하기 위해
        // 기압 없는 스트림을 주입하고(확률은 더미 모델 임계에 따라 다를 수 있으므로 기압 없는 경우만 검증)
        ModelSpec baseModel = ModelSpec.fromJson(readAssetModel());
        // 기압 0개 + 나머지 정상 스트림으로 후보가 나올 때 toFloor 가 비어 있어야 함:
        // 임계치를 낮춘 디코딩 파라미터로 모델 JSON 을 생성해 기압계 부재 경로를 직접 검증한다.
        JSONObject mObj = new JSONObject(readAssetModel());
        mObj.getJSONObject("decoding").put("prob_threshold_elevator", 0.0);
        mObj.getJSONObject("decoding").put("prob_threshold_escalator", 1.1);
        ModelSpec alwaysEv = ModelSpec.fromJson(mObj.toString());

        RealTimeDetector det = new RealTimeDetector(alwaysEv);
        det.setBuildingContext(-0.42, "1", Arrays.asList("B1", "1", "2", "3"), Collections.emptyList());

        long t0 = 90_000_000_000L;
        for (int i = 0; i <= 1000; i++) {
            long t = t0 + i * 10_000_000L;
            det.onSensorSample(RealTimeDetector.SENSOR_ACC, t, t + 1_000_000L, 0.0, 0.0, 9.80665, 0.0);
            det.onSensorSample(RealTimeDetector.SENSOR_GYR, t, t + 1_000_000L, 0.0, 0.0, 0.0, 0.0);
            det.onSensorSample(RealTimeDetector.SENSOR_MAG, t, t + 1_000_000L, 45.0, 0.0, 0.0, 0.0);
            det.onSensorSample(RealTimeDetector.SENSOR_GRV, t, t + 1_000_000L, 0.0, 0.0, 0.0, 1.0);
            // PRS 샘플을 전혀 넣지 않음(기압계 없는 기기 시뮬레이션)
        }
        RealTimeDetector.RideCandidate rc = det.flush();
        assertNotNull(rc);
        assertEquals("1", rc.fromFloor);
        assertEquals("Destination floor must stay empty when barometer delta is unavailable", "", rc.toFloor);
        assertTrue("deltaPressureHpa must be NaN when barometer is absent", Double.isNaN(rc.deltaPressureHpa));

        // 센서 샘플이 하나도 없어도 세션 시작 시각 기준으로 15분 무이동 자동 종료가 동작해야 함
        RealTimeDetector noSensorDet = new RealTimeDetector(baseModel);
        noSensorDet.markSessionStart(t0);
        assertFalse(noSensorDet.isIdleTimedOut(t0 + RealTimeDetector.DEFAULT_IDLE_TIMEOUT_NS - 1_000_000_000L,
                RealTimeDetector.DEFAULT_IDLE_TIMEOUT_NS));
        assertTrue(noSensorDet.isIdleTimedOut(t0 + RealTimeDetector.DEFAULT_IDLE_TIMEOUT_NS,
                RealTimeDetector.DEFAULT_IDLE_TIMEOUT_NS));
    }

    /** 12. 공백(>0.5s) 내부를 브릿지하지 않는 인접 차분·사다리꼴 적분 및 층 표기 정규화('3'/'3F'/'3층') 검증. */
    @Test public void gapAwareDiffsIntegralAndCanonicalFloorKeyMatchMain() throws Exception {
        // 2 s 격자(200 샘플) 중 중간 [50, 150) 1초 구간을 NaN 공백으로 마스킹하고 양쪽을 서로 다른 상수값으로 채움
        int n = 200;
        long[] tGrid = new long[n];
        double[][] acc = new double[n][3];
        double[][] gyr = new double[n][3];
        double[][] mag = new double[n][3];
        double[][] grv = new double[n][4];
        double[] prs = new double[n];
        double[] aZ = new double[n];
        double[] aH = new double[n];
        long[] zeros = new long[n];
        for (int i = 0; i < n; i++) {
            tGrid[i] = i * 10_000_000L;
            if (i >= 50 && i < 150) {
                Arrays.fill(acc[i], Double.NaN);
                Arrays.fill(gyr[i], Double.NaN);
                Arrays.fill(mag[i], Double.NaN);
                Arrays.fill(grv[i], Double.NaN);
                prs[i] = Double.NaN;
                aZ[i] = Double.NaN;
                aH[i] = Double.NaN;
            } else {
                // 공백 앞은 +1.0 m/s^2, 공백 뒤는 +3.0 m/s^2 → 공백을 건너뛰는 차분(2.0)이 포함되면 안 됨!
                double azDyn = i < 50 ? 1.0 : 3.0;
                acc[i][2] = CausalPreprocessor.GRAVITY_STD + azDyn;
                grv[i][3] = 1.0;
                prs[i] = 1013.0;
                aZ[i] = acc[i][2];
                aH[i] = 0.0;
            }
        }
        CausalPreprocessor.GridSlice slice = new CausalPreprocessor.GridSlice(
                tGrid, acc, gyr, mag, grv, prs, prs, aZ, aH,
                zeros, zeros, zeros, zeros, zeros, zeros);
        double[] f = FeatureExtractor.extractWindowFeatures(
                slice, 0, n, tGrid[n - 1] + 10_000_000L,
                true, false, false,
                CausalPreprocessor.GRAVITY_STD, FeatureExtractor.DEFAULT_GAIT_FREQS_HZ);
        // acc_mag_diff_abs_mean (index 4) & acc_vec_diff_mean (index 7): 각 구간 내부가 상수이므로 공백을 브릿지하지 않으면 정확히 0.0
        assertEquals(0.0, f[4], 1e-12);
        assertEquals(0.0, f[7], 1e-12);
        // az_dyn_integral (index 21 + 6 = 27): 앞 49구간 * 0.01 * 1.0 + 뒤 49구간 * 0.01 * 3.0 = 0.49 + 1.47 = 1.96
        assertEquals(1.96, f[27], 1e-12);

        // canonicalFloorKey: '3', '3F', '3층' 동일 매칭 및 지문 그룹핑 병합(동점 margin=0 방지)
        assertEquals("idx:3", LobbyReIdEngine.canonicalFloorKey("3"));
        assertEquals("idx:3", LobbyReIdEngine.canonicalFloorKey("3F"));
        assertEquals("idx:3", LobbyReIdEngine.canonicalFloorKey("3층"));

        LobbyFingerprintEntity fp1 = new LobbyFingerprintEntity();
        fp1.facilityId = 33L; fp1.floorLabel = "3"; fp1.lobbyName = "중앙";
        fp1.apIdsCsv = "ap_c1,ap_c2"; fp1.magMedian = 45.0; fp1.magIqr = 1.5;
        LobbyFingerprintEntity fp2 = new LobbyFingerprintEntity();
        fp2.facilityId = 33L; fp2.floorLabel = "3F"; fp2.lobbyName = "중앙";
        fp2.apIdsCsv = "ap_c1,ap_c2"; fp2.magMedian = 45.2; fp2.magIqr = 1.4;
        List<LobbyReIdEngine.LobbyTemplate> grouped = FacilityManager.buildTemplates(Arrays.asList(fp1, fp2));
        assertEquals("동일 시설·로비의 층 표기 별칭('3', '3F')은 하나의 템플릿으로 합쳐져야 함", 1, grouped.size());
        assertEquals(2, grouped.get(0).apSets.size());
        assertEquals(2, grouped.get(0).magMeds.size());

        LobbyReIdEngine.MatchResult m3 = LobbyReIdEngine.matchLobby(
                "3층", new HashSet<>(Arrays.asList("ap_c1", "ap_c2")), 45.1, 1.45,
                grouped, true);
        assertTrue(m3.autoMatched);
        assertFalse(m3.isNewLobbyCandidate);
        assertEquals(33L, m3.matchedFacilityId);
        assertEquals("중앙", m3.lobbyName);
        assertTrue(m3.margin >= LobbyReIdEngine.MIN_MARGIN);

        // matchLobby 에 별칭 템플릿이 분리된 채 직접 전달되어도 자체 병합으로 동점(margin=0)이 나지 않아야 함
        LobbyReIdEngine.LobbyTemplate aliasA = new LobbyReIdEngine.LobbyTemplate(33L, "3", "중앙");
        aliasA.apSets.add(new HashSet<>(Arrays.asList("ap_c1", "ap_c2")));
        aliasA.magMeds.add(45.0); aliasA.magIqrs.add(1.5);
        LobbyReIdEngine.LobbyTemplate aliasB = new LobbyReIdEngine.LobbyTemplate(33L, "3F", "중앙");
        aliasB.apSets.add(new HashSet<>(Arrays.asList("ap_c1", "ap_c2")));
        aliasB.magMeds.add(45.0); aliasB.magIqrs.add(1.5);
        LobbyReIdEngine.MatchResult mDirect = LobbyReIdEngine.matchLobby(
                "3F", new HashSet<>(Arrays.asList("ap_c1", "ap_c2")), 45.0, 1.5,
                Arrays.asList(aliasA, aliasB), true);
        assertTrue(mDirect.autoMatched);
        assertFalse(mDirect.isNewLobbyCandidate);
        assertTrue(mDirect.margin >= LobbyReIdEngine.MIN_MARGIN);
    }

    /** 13. 탑승 전 기압 공백 시 도착층 독립 추정 + 타 층 로비 매칭 보류 + 도착층 단독 요약 포맷 검증. */
    @Test public void missingBoardingPressureAbstainsLobbyMatchAndFormatsArrivalOnly() throws Exception {
        ModelSpec spec = ModelSpec.fromJson(readAssetModel());
        RealTimeDetector det = new RealTimeDetector(spec);
        // 3층에 동일 Wi-Fi AP 를 가진 로비 템플릿 등록 (출발층 미추정 시 이 타 층 템플릿이 오매칭되면 안 됨)
        LobbyReIdEngine.LobbyTemplate otherFloorTmpl = new LobbyReIdEngine.LobbyTemplate(99L, "3", "3층 북쪽");
        otherFloorTmpl.apSets.add(new HashSet<>(Arrays.asList("ap_shared_1", "ap_shared_2", "ap_shared_3")));
        otherFloorTmpl.magMeds.add(45.0);
        otherFloorTmpl.magIqrs.add(1.2);
        det.setBuildingContext(-0.42, "1", Arrays.asList("B1", "1", "2", "3", "4", "5"),
                Collections.singletonList(otherFloorTmpl));

        // 0..4s: 세션 기준 기압(1013.0 hPa, 1층) 확립
        // 4..19.5s: 기압 공백(미수신) 상태에서 10..20s 엘리베이터 상승 → pBefore 결측
        // 19.5..30s: 기압 복구 → 하차 후 5층(1011.32 hPa = 1013.0 - 4*0.42) 안정
        long t0 = 50_000_000_000L;
        List<RealTimeDetector.RideCandidate> found = new ArrayList<>();
        for (int i = 0; i <= 3000; i++) {
            double tSec = i * 0.01;
            long t = t0 + i * 10_000_000L;
            if (i == 800) {
                det.onWifiObservation(t, (t - 1_000_000_000L) / 1000L, "ap_shared_1", -52);
                det.onWifiObservation(t, (t - 1_000_000_000L) / 1000L, "ap_shared_2", -58);
                det.onWifiObservation(t, (t - 1_000_000_000L) / 1000L, "ap_shared_3", -64);
            }
            double ax = 0.0, ay = 0.0, az = 9.80665;
            double gx = 0.0, gy = 0.0, gz = 0.0;
            double prs = 1013.0;
            double magX = 45.0;
            if (tSec >= 10.0 && tSec < 20.0) {
                double u = tSec - 10.0;
                if (u < 2.0) az += 1.25 * Math.sin(Math.PI * u / 2.0);
                else if (u > 8.0) az -= 1.25 * Math.sin(Math.PI * (u - 8.0) / 2.0);
                prs = 1013.0 - 1.68 * (u / 10.0);
                magX = 45.0 + 12.0 * Math.sin(0.5 * u);
            } else {
                ax = 0.9 * Math.sin(2.0 * Math.PI * 2.0 * tSec);
                ay = 0.6 * Math.cos(2.0 * Math.PI * 1.0 * tSec);
                az = 9.80665 + 1.8 * Math.sin(2.0 * Math.PI * 2.0 * tSec);
                gx = 0.5 * Math.sin(2.0 * Math.PI * 2.0 * tSec);
                gz = 0.4 * Math.cos(2.0 * Math.PI * 2.0 * tSec);
                prs = tSec < 10.0 ? 1013.0 : 1011.32;
            }
            RealTimeDetector.WindowResult r = det.onSensorSample(RealTimeDetector.SENSOR_ACC, t, t + 1_000_000L, ax, ay, az, 0.0);
            det.onSensorSample(RealTimeDetector.SENSOR_GYR, t, t + 1_000_000L, gx, gy, gz, 0.0);
            det.onSensorSample(RealTimeDetector.SENSOR_MAG, t, t + 1_000_000L, magX, 0.0, 0.0, 0.0);
            det.onSensorSample(RealTimeDetector.SENSOR_GRV, t, t + 1_000_000L, 0.0, 0.0, 0.0, 1.0);
            if (i % 10 == 0 && (tSec <= 4.0 || tSec >= 19.5)) {
                det.onSensorSample(RealTimeDetector.SENSOR_PRS, t, t + 1_000_000L, prs, 0, 0, 0);
            }
            if (r != null && r.finalizedCandidate != null) found.add(r.finalizedCandidate);
        }
        RealTimeDetector.RideCandidate tail = det.flush();
        if (tail != null) found.add(tail);

        assertFalse("기압 공백에도 승차 후보가 감지되어야 함", found.isEmpty());
        RealTimeDetector.RideCandidate rc = found.get(0);
        assertEquals("", rc.fromFloor);
        assertEquals("5", rc.toFloor);
        assertEquals("", rc.lobbyName);
        assertEquals(0L, rc.matchedFacilityId);
        assertFalse(rc.isNewLobby);

        // RideNotifier.formatFloorMove: 도착층 단독 표시 검증
        RideCandidateEntity arrivalOnly = new RideCandidateEntity();
        arrivalOnly.fromFloor = rc.fromFloor;
        arrivalOnly.toFloor = rc.toFloor;
        arrivalOnly.deltaFloors = rc.deltaFloors;
        assertEquals("5층 도착", RideNotifier.formatFloorMove(arrivalOnly));

        RideCandidateEntity arrivalSuffixed = new RideCandidateEntity();
        arrivalSuffixed.fromFloor = "";
        arrivalSuffixed.toFloor = "3F";
        arrivalSuffixed.deltaFloors = 0;
        assertEquals("3F 도착", RideNotifier.formatFloorMove(arrivalSuffixed));
    }

    private static void readVec(JSONArray arr, double[] out) throws Exception {
        for (int c = 0; c < out.length; c++) {
            out[c] = arr.isNull(c) ? Double.NaN : arr.getDouble(c);
        }
    }

    private static CausalPreprocessor.RawStream loadRaw(JSONArray arr, int nComp) throws Exception {
        CausalPreprocessor.RawStream s = new CausalPreprocessor.RawStream(nComp, arr.length());
        for (int i = 0; i < arr.length(); i++) {
            JSONArray r = arr.getJSONArray(i);
            double v0 = nComp >= 1 ? r.getDouble(2) : 0;
            double v1 = nComp >= 2 ? r.getDouble(3) : 0;
            double v2 = nComp >= 3 ? r.getDouble(4) : 0;
            double v3 = nComp >= 4 ? r.getDouble(5) : 0;
            s.add(r.getLong(0), r.getLong(1), v0, v1, v2, v3);
        }
        return s;
    }
}
