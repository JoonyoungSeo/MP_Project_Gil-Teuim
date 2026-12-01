package com.gilteuim.logger.detect.engine;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code analysis/reid.py} 의 1:1 순수 Java 이식:
 * 1. 상대 기압 기반 층 변화 판정 (3 s 안정 중앙값 ΔP / hPa_per_floor)
 * 2. 승차 직전 신선한 Wi-Fi AP 집합 Jaccard 유사도 (t_recv <= t_board, t_seen >= t_board - 15 s, 상위 5개)
 * 3. 승차 직전 2 s 자기장 크기 중앙값·IQR 표준화 거리
 * 기존 로비와 매칭되지 않으면 "새 승강장" 후보로 표시한다.
 */
public final class LobbyReIdEngine {
    private LobbyReIdEngine() {}

    public static final double DEFAULT_WIFI_MAX_AGE_S = 15.0;
    public static final int TOP_K_APS = 5;
    public static final long MAG_WINDOW_NS = 2_000_000_000L;
    public static final long PRS_STABLE_NS = 3_000_000_000L;
    public static final double DEFAULT_HPA_PER_FLOOR = -0.42;
    public static final double MIN_SCORE = 0.25;
    public static final double MIN_MARGIN = 0.06;

    private static final Pattern B_FLOOR = Pattern.compile("B(\\d+)");
    private static final Pattern NUM_FLOOR = Pattern.compile("-?(\\d+)");

    public static final class WifiObs {
        public final long tRecvNs;
        public final long tSeenUs;
        public final String apId;
        public final int rssiDbm;

        public WifiObs(long tRecvNs, long tSeenUs, String apId, int rssiDbm) {
            this.tRecvNs = tRecvNs;
            this.tSeenUs = tSeenUs;
            this.apId = apId;
            this.rssiDbm = rssiDbm;
        }

        public long tSeenNs() { return tSeenUs * 1000L; }
    }

    public static final class LobbyTemplate {
        public final long facilityId; // 0 if dictionary-only lobby
        public final String floorLabel;
        public final String lobbyName;
        public final List<Set<String>> apSets = new ArrayList<>();
        public final List<Double> magMeds = new ArrayList<>();
        public final List<Double> magIqrs = new ArrayList<>();

        public LobbyTemplate(long facilityId, String floorLabel, String lobbyName) {
            this.facilityId = facilityId;
            this.floorLabel = floorLabel == null ? "" : floorLabel;
            this.lobbyName = lobbyName == null ? "" : lobbyName;
        }
    }

    public static final class MatchResult {
        public final String lobbyName;       // null if abstained / new lobby candidate
        public final long matchedFacilityId; // 0 if none
        public final double bestScore;
        public final double margin;
        public final boolean autoMatched;
        public final boolean isNewLobbyCandidate;

        public MatchResult(String lobbyName, long matchedFacilityId, double bestScore, double margin,
                           boolean autoMatched, boolean isNewLobbyCandidate) {
            this.lobbyName = lobbyName;
            this.matchedFacilityId = matchedFacilityId;
            this.bestScore = bestScore;
            this.margin = margin;
            this.autoMatched = autoMatched;
            this.isNewLobbyCandidate = isNewLobbyCandidate;
        }
    }

    /** 층 문자열('B2', 'B1', '1', '2F', '3층')을 연속 층 인덱스로 변환(B2=-1, B1=0, 1=1, 2=2). */
    public static Integer parseFloorNumber(String floorStr) {
        if (floorStr == null || floorStr.trim().isEmpty()) return null;
        String s = floorStr.trim().toUpperCase(Locale.ROOT).replace("층", "").replace("F", "");
        Matcher m = B_FLOOR.matcher(s);
        if (m.matches()) {
            return 1 - Integer.parseInt(m.group(1));
        }
        Matcher m2 = NUM_FLOOR.matcher(s);
        if (m2.matches()) {
            int val = Integer.parseInt(s);
            return val >= 1 ? val : val + 1;
        }
        return null;
    }

    /** 층 표기 정규화 키('3', '3F', '3층' → "idx:3") — analysis/reid.py canonical_floor_key 와 동일. */
    public static String canonicalFloorKey(String floorStr) {
        if (floorStr == null || floorStr.trim().isEmpty()) return null;
        Integer idx = parseFloorNumber(floorStr);
        if (idx != null) return "idx:" + idx;
        return floorStr.trim().toUpperCase(Locale.ROOT);
    }

    /** 연속 층 인덱스를 등록된 층 라벨 또는 기본 표기('B1', '1', '2')로 변환. */
    public static String formatFloorNumber(int idx, Map<Integer, String> knownLabels) {
        if (knownLabels != null && knownLabels.containsKey(idx)) return knownLabels.get(idx);
        return idx >= 1 ? String.valueOf(idx) : ("B" + (1 - idx));
    }

    /** 상대 기압 변화로 층 이동량 계산. 유효 기압이 없으면 0 반환. */
    public static int estimateDeltaFloors(double pBefore, double pAfter, double hpaPerFloor) {
        if (!Double.isFinite(pBefore) || !Double.isFinite(pAfter)) return 0;
        double rate = (Double.isFinite(hpaPerFloor) && Math.abs(hpaPerFloor) >= 0.05)
                ? hpaPerFloor : DEFAULT_HPA_PER_FLOOR;
        return (int) Math.round((pAfter - pBefore) / rate);
    }

    /** 기준층·기준기압으로부터 대상 시각의 층을 추정(reid.py _predict_floor_from_delta_p 동일). */
    public static String predictFloorFromDeltaP(String refFloorLabel, double pRef, double pTarget,
                                                double hpaPerFloor, Map<Integer, String> knownFloorLabels) {
        Integer refIdx = parseFloorNumber(refFloorLabel);
        if (refIdx == null || !Double.isFinite(pRef) || !Double.isFinite(pTarget)) return null;
        int delta = estimateDeltaFloors(pRef, pTarget, hpaPerFloor);
        int predIdx = refIdx + delta;
        if (knownFloorLabels != null && !knownFloorLabels.isEmpty()) {
            if (knownFloorLabels.containsKey(predIdx)) return knownFloorLabels.get(predIdx);
            int nearest = predIdx;
            int bestDist = Integer.MAX_VALUE;
            for (int k : knownFloorLabels.keySet()) {
                int d = Math.abs(k - predIdx);
                if (d < bestDist || (d == bestDist && k < nearest)) {
                    bestDist = d;
                    nearest = k;
                }
            }
            return knownFloorLabels.get(nearest);
        }
        return formatFloorNumber(predIdx, null);
    }

    /**
     * 엄격한 인과 규칙에 따른 승차 직전 상위 K개 AP 추출(reid.py extract_fresh_wifi_top_aps 동일):
     * 1. {@code tRecvNs <= tBoardNs} (결과 수신이 승차 전 완료)
     * 2. {@code tBoardNs - maxAgeNs <= tSeenNs <= tBoardNs} (기본 15 s 이내 관측)
     */
    public static List<String> extractFreshWifiTopAps(List<WifiObs> wifiObs, long tBoardNs,
                                                      double maxAgeS, int topK) {
        if (wifiObs == null || wifiObs.isEmpty()) return Collections.emptyList();
        long maxAgeNs = Math.round(maxAgeS * 1e9);
        long minSeenNs = tBoardNs - maxAgeNs;
        Map<String, Integer> bestRssi = new HashMap<>();
        for (WifiObs w : wifiObs) {
            if (w.tRecvNs > tBoardNs) continue;
            long tSeen = w.tSeenNs();
            if (tSeen >= minSeenNs && tSeen <= tBoardNs) {
                Integer prev = bestRssi.get(w.apId);
                if (prev == null || w.rssiDbm > prev) {
                    bestRssi.put(w.apId, w.rssiDbm);
                }
            }
        }
        if (bestRssi.isEmpty()) return Collections.emptyList();
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(bestRssi.entrySet());
        entries.sort((a, b) -> {
            int c = Integer.compare(b.getValue(), a.getValue());
            return c != 0 ? c : a.getKey().compareTo(b.getKey());
        });
        int limit = Math.min(topK, entries.size());
        List<String> out = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) out.add(entries.get(i).getKey());
        return out;
    }

    public static double jaccardSimilarity(Set<String> a, Set<String> b) {
        if ((a == null || a.isEmpty()) && (b == null || b.isEmpty())) return 0.0;
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return 0.0;
        int inter = 0;
        for (String s : a) if (b.contains(s)) inter++;
        int union = a.size() + b.size() - inter;
        return union > 0 ? ((double) inter / (double) union) : 0.0;
    }

    /** 등록된 로비 지문들과 비교해 가장 일치하는 로비를 찾는다(reid.py _score_lobby_candidates 동일). */
    public static MatchResult matchLobby(String floorLabel,
                                         Set<String> freshAps,
                                         double magMed, double magIqr,
                                         List<LobbyTemplate> templates,
                                         boolean useWifi) {
        if (templates == null || templates.isEmpty()) {
            return new MatchResult(null, 0L, 0.0, 0.0, false, true);
        }

        // 층이 알려졌으면 해당 층 후보 우선(canonicalFloorKey 로 '3'/'3F'/'3층' 동일 취급), 층 정보가 비어 있는 템플릿이나 층 미추정 시 전체 후보 비교
        // 동일 시설·정규화 층·로비명의 별칭 템플릿이 나뉘어 들어온 경우에도 하나로 병합해 동점(margin=0) 신규 로비 오판을 방지한다.
        Map<String, LobbyTemplate> mergedCands = new LinkedHashMap<>();
        String targetFKey = canonicalFloorKey(floorLabel);
        for (LobbyTemplate t : templates) {
            if (t == null) continue;
            String tFKey = canonicalFloorKey(t.floorLabel);
            if (targetFKey != null && tFKey != null && !targetFKey.equals(tFKey)) continue;
            String effFKey = tFKey != null ? tFKey : (t.facilityId > 0 && targetFKey != null ? targetFKey : "");
            String groupKey = t.facilityId + "|" + effFKey
                    + "|" + t.lobbyName.trim().toLowerCase(Locale.ROOT);
            LobbyTemplate acc = mergedCands.get(groupKey);
            if (acc == null) {
                acc = new LobbyTemplate(t.facilityId, t.floorLabel, t.lobbyName);
                mergedCands.put(groupKey, acc);
            }
            acc.apSets.addAll(t.apSets);
            acc.magMeds.addAll(t.magMeds);
            acc.magIqrs.addAll(t.magIqrs);
        }
        List<LobbyTemplate> cands = new ArrayList<>(mergedCands.values());
        if (cands.isEmpty()) {
            return new MatchResult(null, 0L, 0.0, 0.0, false, true);
        }

        // 건물 전체 템플릿의 자기장 분포 표준편차 산출(reid.py fit_lobby_reid_model 동일)
        List<Double> allMeds = new ArrayList<>();
        List<Double> allIqrs = new ArrayList<>();
        for (LobbyTemplate t : templates) {
            allMeds.addAll(t.magMeds);
            allIqrs.addAll(t.magIqrs);
        }
        double medStd = Math.max(listStd(allMeds, 5.0), 1.0);
        double iqrStd = Math.max(listStd(allIqrs, 1.0), 0.5);

        boolean hasMag = Double.isFinite(magMed) && Double.isFinite(magIqr);
        boolean hasWifi = useWifi && freshAps != null && !freshAps.isEmpty();

        LobbyTemplate bestT = null;
        double bestScore = -1.0;
        double secondScore = 0.0;

        for (LobbyTemplate tmpl : cands) {
            double simMag;
            if (hasMag && !tmpl.magMeds.isEmpty()) {
                double tMed = listMedian(tmpl.magMeds);
                double tIqr = listMedian(tmpl.magIqrs);
                double dzMed = (magMed - tMed) / medStd;
                double dzIqr = (magIqr - tIqr) / iqrStd;
                double dMag = Math.sqrt(dzMed * dzMed + 0.5 * dzIqr * dzIqr);
                simMag = Math.exp(-0.5 * dMag);
            } else {
                simMag = 0.2;
            }

            double score;
            if (hasWifi && !tmpl.apSets.isEmpty()) {
                double jSum = 0.0;
                for (Set<String> ref : tmpl.apSets) jSum += jaccardSimilarity(freshAps, ref);
                double jacc = jSum / tmpl.apSets.size();
                score = 0.65 * jacc + 0.35 * simMag;
            } else {
                score = simMag;
            }

            if (score > bestScore) {
                secondScore = bestScore < 0 ? 0.0 : bestScore;
                bestScore = score;
                bestT = tmpl;
            } else if (score > secondScore) {
                secondScore = score;
            }
        }

        if (bestT == null) {
            return new MatchResult(null, 0L, 0.0, 0.0, false, true);
        }
        double margin = bestScore - secondScore;
        boolean autoOk = bestScore >= MIN_SCORE && margin >= MIN_MARGIN;
        return new MatchResult(
                autoOk ? bestT.lobbyName : null,
                autoOk ? bestT.facilityId : 0L,
                bestScore, margin, autoOk, !autoOk);
    }

    /** 2초 구간 자기장 크기 (중앙값, IQR) 추출 (5개 미만이면 null). */
    public static double[] extractMagMedianIqr(double[] mags) {
        if (mags == null || mags.length < 5) return null;
        double[] s = Arrays.copyOf(mags, mags.length);
        Arrays.sort(s);
        double med = FeatureExtractor.percentileLinear(s, 50.0);
        double iqr = FeatureExtractor.percentileLinear(s, 75.0) - FeatureExtractor.percentileLinear(s, 25.0);
        return new double[]{med, iqr};
    }

    public static double median(double[] vals, int count) {
        if (count <= 0) return Double.NaN;
        double[] s = Arrays.copyOf(vals, count);
        Arrays.sort(s);
        return FeatureExtractor.percentileLinear(s, 50.0);
    }

    private static double listMedian(List<Double> xs) {
        double[] a = new double[xs.size()];
        for (int i = 0; i < a.length; i++) a[i] = xs.get(i);
        Arrays.sort(a);
        return FeatureExtractor.percentileLinear(a, 50.0);
    }

    private static double listStd(List<Double> xs, double fallback) {
        if (xs.size() < 2) return fallback;
        double[] a = new double[xs.size()];
        for (int i = 0; i < a.length; i++) a[i] = xs.get(i);
        return FeatureExtractor.safeStd(a);
    }
}
