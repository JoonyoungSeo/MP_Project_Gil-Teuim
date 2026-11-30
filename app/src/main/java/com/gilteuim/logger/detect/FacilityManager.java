package com.gilteuim.logger.detect;

import android.content.Context;

import com.gilteuim.logger.collect.SessionFiles;
import com.gilteuim.logger.data.AppDao;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.data.EventEntity;
import com.gilteuim.logger.data.FacilityEntity;
import com.gilteuim.logger.data.FloorEntity;
import com.gilteuim.logger.data.LobbyEntity;
import com.gilteuim.logger.data.LobbyFingerprintEntity;
import com.gilteuim.logger.data.RideCandidateEntity;
import com.gilteuim.logger.data.SessionEntity;
import com.gilteuim.logger.detect.engine.LobbyReIdEngine;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 확인된 탑승을 건물별 엘리베이터·에스컬레이터 시설 기록으로 누적하고,
 * 로비 지문 학습·시설 병합/이름변경/삭제·감지 세션 events.csv(source=notification) 동기화를 담당한다.
 */
public final class FacilityManager {
    private FacilityManager() {}

    public static synchronized FacilityEntity confirmCandidate(
            Context ctx, long candidateId, String finalKind,
            String fromFloor, String toFloor, String lobbyName, String customFacilityName) {
        AppDao dao = AppDatabase.get(ctx).dao();
        RideCandidateEntity cand = dao.candidate(candidateId);
        if (cand == null) return null;
        if (!"elevator".equals(finalKind) && !"escalator".equals(finalKind)) return null;

        String floor = clean(fromFloor != null ? fromFloor : cand.fromFloor);
        String toFl = clean(toFloor != null ? toFloor : cand.toFloor);
        String lobby = clean(lobbyName != null ? lobbyName : cand.lobbyName);
        if (lobby.isEmpty()) {
            lobby = floor.isEmpty() ? "미지정 승강장" : (floor + "층 승강장");
        }

        boolean wasAlreadyConfirmed = "confirmed".equals(cand.status);
        long now = System.currentTimeMillis();

        // 기존 시설 매칭: matchedFacilityId(같은 건물·수단) → 동일 (건물, 수단, 로비, 층) 순
        FacilityEntity fac = null;
        if (cand.matchedFacilityId > 0) {
            FacilityEntity f = dao.facility(cand.matchedFacilityId);
            if (f != null && f.buildingId == cand.buildingId && finalKind.equals(f.kind)) {
                fac = f;
            }
        }
        if (fac == null) {
            for (FacilityEntity f : dao.facilitiesForBuilding(cand.buildingId)) {
                if (finalKind.equals(f.kind) && eqIgnoreCase(f.lobbyName, lobby)
                        && (floor.isEmpty() || f.floorLabel.isEmpty() || eqIgnoreCase(f.floorLabel, floor))) {
                    fac = f;
                    break;
                }
            }
        }

        if (fac == null) {
            fac = new FacilityEntity();
            fac.buildingId = cand.buildingId;
            fac.kind = finalKind;
            fac.floorLabel = floor;
            fac.lobbyName = lobby;
            fac.name = !clean(customFacilityName).isEmpty()
                    ? clean(customFacilityName)
                    : defaultFacilityName(lobby, floor, finalKind);
            fac.floorsServedCsv = mergeFloorsCsv("", floor, toFl);
            fac.confirmCount = 1;
            fac.createdWallMs = now;
            fac.lastUsedWallMs = Math.max(cand.detectedWallMs, now);
            fac.id = dao.insertFacility(fac);
        } else {
            if (!wasAlreadyConfirmed) fac.confirmCount++;
            if (!clean(customFacilityName).isEmpty()) fac.name = clean(customFacilityName);
            if (fac.floorLabel.isEmpty() && !floor.isEmpty()) fac.floorLabel = floor;
            if (fac.lobbyName.isEmpty() && !lobby.isEmpty()) fac.lobbyName = lobby;
            fac.floorsServedCsv = mergeFloorsCsv(fac.floorsServedCsv, floor, toFl);
            fac.lastUsedWallMs = Math.max(fac.lastUsedWallMs, Math.max(cand.detectedWallMs, now));
            dao.updateFacility(fac);
        }

        // 건물 사전에 새 층/로비가 있으면 보강
        ensureFloorAndLobby(dao, cand.buildingId, floor, toFl, lobby);

        // 건물별 기압/층 기울기 보정(명확히 다른 두 층 + 유효 ΔP 인 경우)
        Integer fFromIdx = LobbyReIdEngine.parseFloorNumber(floor);
        Integer fToIdx = LobbyReIdEngine.parseFloorNumber(toFl);
        Double deltaP = finiteOrNull(cand.deltaPressureHpa);
        if (fFromIdx != null && fToIdx != null && !fFromIdx.equals(fToIdx) && deltaP != null) {
            double obsRate = deltaP / (double) (fToIdx - fFromIdx);
            if (obsRate <= -0.15 && obsRate >= -0.90) {
                BuildingEntity b = dao.building(cand.buildingId);
                if (b != null) {
                    b.hpaPerFloor = 0.75 * b.hpaPerFloor + 0.25 * obsRate;
                    dao.updateBuilding(b);
                }
            }
        }

        // 로비 지문 저장(신규 확인 시; 결측 측정값은 NULL 로 명시 저장)
        Double magMed = finiteOrNull(cand.magMedian);
        Double magIqr = finiteOrNull(cand.magIqr);
        boolean hasMag = magMed != null && magIqr != null;
        if (!wasAlreadyConfirmed && (!clean(cand.apIdsCsv).isEmpty() || hasMag)) {
            LobbyFingerprintEntity fp = new LobbyFingerprintEntity();
            fp.buildingId = cand.buildingId;
            fp.facilityId = fac.id;
            fp.floorLabel = floor;
            fp.lobbyName = lobby;
            fp.apIdsCsv = clean(cand.apIdsCsv);
            fp.magMedian = hasMag ? magMed : null;
            fp.magIqr = hasMag ? magIqr : null;
            fp.createdWallMs = now;
            dao.insertFingerprint(fp);
        }

        cand.status = "confirmed";
        cand.confirmedKind = finalKind;
        cand.fromFloor = floor;
        cand.toFloor = toFl;
        cand.lobbyName = lobby;
        cand.isNewLobby = false;
        cand.matchedFacilityId = fac.id;
        if (fFromIdx != null && fToIdx != null) {
            cand.deltaFloors = fToIdx - fFromIdx;
            cand.direction = cand.deltaFloors > 0 ? "up" : (cand.deltaFloors < 0 ? "down" : "");
        }

        // 감지 모드 원자료 보존이 켜져 있으면 events.csv 에 source=notification 으로 기록
        syncNotificationEvent(dao, cand, finalKind);
        dao.updateCandidate(cand);
        return fac;
    }

    public static synchronized void rejectCandidate(Context ctx, long candidateId) {
        AppDao dao = AppDatabase.get(ctx).dao();
        RideCandidateEntity cand = dao.candidate(candidateId);
        if (cand == null) return;
        cand.status = "rejected";
        cand.confirmedKind = "rejected";
        syncNotificationEvent(dao, cand, "ordinary");
        dao.updateCandidate(cand);
    }

    /** 시설 이름·층·로비 변경. */
    public static synchronized void renameFacility(AppDao dao, long facilityId,
                                                   String newName, String newFloor, String newLobby) {
        FacilityEntity f = dao.facility(facilityId);
        if (f == null) return;
        String n = clean(newName);
        if (!n.isEmpty()) f.name = n;
        f.floorLabel = clean(newFloor);
        f.lobbyName = clean(newLobby);
        f.floorsServedCsv = mergeFloorsCsv(f.floorsServedCsv, f.floorLabel, "");
        dao.updateFacility(f);
        dao.updateFingerprintLabels(facilityId, f.floorLabel, f.lobbyName);
    }

    /** 두 시설 병합(source → target): 확인 횟수 합산, 층·지문·후보 이관 후 source 삭제. */
    public static synchronized boolean mergeFacilities(AppDao dao, long targetId, long sourceId) {
        if (targetId == sourceId) return false;
        FacilityEntity target = dao.facility(targetId);
        FacilityEntity source = dao.facility(sourceId);
        if (target == null || source == null || target.buildingId != source.buildingId) return false;

        target.confirmCount += source.confirmCount;
        target.lastUsedWallMs = Math.max(target.lastUsedWallMs, source.lastUsedWallMs);
        target.floorsServedCsv = mergeFloorsCsv(target.floorsServedCsv, source.floorsServedCsv, source.floorLabel);
        dao.updateFacility(target);
        dao.reassignFingerprints(sourceId, targetId, target.floorLabel, target.lobbyName);
        dao.reassignCandidateFacility(sourceId, targetId);
        dao.deleteFacility(sourceId);
        return true;
    }

    public static synchronized void deleteFacility(AppDao dao, long facilityId) {
        dao.deleteFingerprintsForFacility(facilityId);
        dao.deleteFacility(facilityId);
    }

    /** 건물에 누적된 로비 지문과 시설을 ReID 템플릿 목록으로 변환한다. */
    public static List<LobbyReIdEngine.LobbyTemplate> loadTemplates(AppDao dao, long buildingId) {
        List<LobbyFingerprintEntity> fps = dao.fingerprintsForBuilding(buildingId);
        Map<String, LobbyReIdEngine.LobbyTemplate> byKey = new LinkedHashMap<>();
        for (LobbyFingerprintEntity fp : fps) {
            String key = fp.facilityId + "|" + clean(fp.floorLabel) + "|" + clean(fp.lobbyName);
            LobbyReIdEngine.LobbyTemplate tmpl = byKey.get(key);
            if (tmpl == null) {
                tmpl = new LobbyReIdEngine.LobbyTemplate(fp.facilityId, clean(fp.floorLabel), clean(fp.lobbyName));
                byKey.put(key, tmpl);
            }
            Set<String> aps = splitCsvSet(fp.apIdsCsv);
            if (!aps.isEmpty()) tmpl.apSets.add(aps);
            Double med = finiteOrNull(fp.magMedian);
            Double iqr = finiteOrNull(fp.magIqr);
            if (med != null && iqr != null) {
                tmpl.magMeds.add(med);
                tmpl.magIqrs.add(iqr);
            }
        }
        return new ArrayList<>(byKey.values());
    }

    /** 알림 응답을 감지 세션의 Room EventEntity + events.csv 에 source="notification" 으로 기록한다. */
    private static void syncNotificationEvent(AppDao dao, RideCandidateEntity cand, String eventKind) {
        if (cand.sessionId == null || cand.sessionId.isEmpty()) return;
        SessionEntity s = dao.session(cand.sessionId);
        if (s == null) return;

        int nextRev = 1;
        if (cand.eventId != null && !cand.eventId.isEmpty()) {
            EventEntity prev = dao.latestEventById(cand.eventId);
            if (prev != null) nextRev = prev.revision + 1;
        } else {
            cand.eventId = UUID.randomUUID().toString();
        }

        EventEntity ev = new EventEntity();
        ev.eventId = cand.eventId;
        ev.sessionId = cand.sessionId;
        ev.revision = nextRev;
        ev.kind = eventKind;
        // 이벤트 시각이 세션 범위 안에 들도록 클램프(validate_session.py 호환)
        long tStart = Math.max(cand.tStartNs, s.startElapsedNs);
        long tEnd = Math.max(cand.tEndNs, tStart);
        if (s.endElapsedNs > 0) {
            tEnd = Math.min(tEnd, s.endElapsedNs);
            tStart = Math.min(tStart, tEnd);
        }
        ev.tStartNs = tStart;
        ev.tEndNs = tEnd;
        ev.fromFloor = clean(cand.fromFloor);
        ev.toFloor = clean(cand.toFloor);
        ev.fromLobby = clean(cand.lobbyName);
        ev.toLobby = "";
        ev.carry = s.carry == null ? "" : s.carry;
        ev.direction = clean(cand.direction);
        ev.source = "notification";
        ev.uncertaintyMs = 2000;
        dao.insertEvent(ev);

        if (s.folderPath != null && !s.folderPath.isEmpty()) {
            File dir = new File(s.folderPath);
            if (dir.isDirectory()) {
                try {
                    SessionFiles.writeEvents(dir, dao.events(cand.sessionId));
                } catch (IOException ignored) { }
            }
        }
    }

    private static void ensureFloorAndLobby(AppDao dao, long buildingId, String f1, String f2, String lobby) {
        List<FloorEntity> floors = dao.floors(buildingId);
        Set<String> fSet = new LinkedHashSet<>();
        for (FloorEntity fe : floors) fSet.add(clean(fe.label));
        for (String fl : new String[]{f1, f2}) {
            if (!fl.isEmpty() && !fSet.contains(fl)) {
                FloorEntity fe = new FloorEntity();
                fe.buildingId = buildingId;
                fe.label = fl;
                dao.insertFloor(fe);
                fSet.add(fl);
            }
        }
        if (!lobby.isEmpty() && !"미지정 승강장".equals(lobby)) {
            boolean found = false;
            for (LobbyEntity le : dao.lobbies(buildingId)) {
                if (eqIgnoreCase(le.name, lobby)) { found = true; break; }
            }
            if (!found) {
                LobbyEntity le = new LobbyEntity();
                le.buildingId = buildingId;
                le.floorLabel = f1;
                le.name = lobby;
                dao.insertLobby(le);
            }
        }
    }

    public static String defaultFacilityName(String lobby, String floor, String kind) {
        String kindKr = "escalator".equals(kind) ? "에스컬레이터" : "엘리베이터";
        if (!clean(lobby).isEmpty()) return clean(lobby) + " " + kindKr;
        if (!clean(floor).isEmpty()) return clean(floor) + "층 " + kindKr;
        return kindKr;
    }

    public static String mergeFloorsCsv(String existing, String a, String b) {
        Set<String> set = new LinkedHashSet<>();
        for (String src : new String[]{existing, a, b}) {
            if (src == null) continue;
            for (String p : src.split(",")) {
                String t = p.trim();
                if (!t.isEmpty()) set.add(t);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String s : set) {
            if (sb.length() > 0) sb.append(',');
            sb.append(s);
        }
        return sb.toString();
    }

    public static Set<String> splitCsvSet(String csv) {
        Set<String> set = new LinkedHashSet<>();
        if (csv == null || csv.trim().isEmpty()) return set;
        for (String s : csv.split(",")) {
            String t = s.trim();
            if (!t.isEmpty()) set.add(t);
        }
        return set;
    }

    public static String joinCsv(List<String> items) {
        if (items == null || items.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String s : items) {
            if (s == null || s.trim().isEmpty()) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(s.trim());
        }
        return sb.toString();
    }

    public static Double finiteOrNull(double v) {
        return Double.isFinite(v) ? v : null;
    }

    public static Double finiteOrNull(Double v) {
        return (v != null && Double.isFinite(v)) ? v : null;
    }

    private static String clean(String s) { return s == null ? "" : s.trim(); }
    private static boolean eqIgnoreCase(String a, String b) { return clean(a).equalsIgnoreCase(clean(b)); }
}
