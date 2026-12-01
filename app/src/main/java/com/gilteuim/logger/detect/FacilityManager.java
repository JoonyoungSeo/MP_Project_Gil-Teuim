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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 확인된 탑승을 건물별 엘리베이터·에스컬레이터 시설 기록으로 누적하고,
 * 로비 지문 학습·시설 병합/이름변경/삭제·감지 세션 events.csv(source=notification) 동기화를 담당한다.
 */
public final class FacilityManager {
    private FacilityManager() {}

    /**
     * 아직 미확정(pending)인 탑승 후보만 단일 Room 트랜잭션으로 원자적으로 확정한다.
     * 이미 알림이나 다른 화면에서 처리된 후보라면 null 을 반환하고 기존 기록을 덮어쓰지 않는다.
     */
    public static synchronized FacilityEntity confirmCandidate(
            Context ctx, long candidateId, String finalKind,
            String fromFloor, String toFloor, String lobbyName, String customFacilityName) {
        if (!"elevator".equals(finalKind) && !"escalator".equals(finalKind)) return null;
        AppDatabase db = AppDatabase.get(ctx);
        AppDao dao = db.dao();
        final String[] sessionToRewrite = new String[1];

        FacilityEntity result = db.runInTransaction(() -> {
            RideCandidateEntity cand = dao.candidate(candidateId);
            if (cand == null || !"pending".equals(cand.status)) return null;

            String floor = clean(fromFloor != null ? fromFloor : cand.fromFloor);
            String toFl = clean(toFloor != null ? toFloor : cand.toFloor);
            String lobby = clean(lobbyName != null ? lobbyName : cand.lobbyName);
            if (lobby.isEmpty()) {
                lobby = floor.isEmpty() ? "미지정 승강장" : (floor + "층 승강장");
            }

            long now = System.currentTimeMillis();
            long rideWallMs = cand.detectedWallMs > 0 ? cand.detectedWallMs : now;

            // 기존 시설 매칭: 예측 시설은 수정된 수단·로비·층과 호환될 때만 재사용하고,
            // 사용자가 다른 로비/층으로 수정했으면 수정된 위치에 맞는 시설을 찾거나 새로 만든다.
            FacilityEntity fac = null;
            if (cand.matchedFacilityId > 0) {
                FacilityEntity f = dao.facility(cand.matchedFacilityId);
                if (isCompatibleFacility(f, cand.buildingId, finalKind, floor, lobby)) {
                    fac = f;
                }
            }
            if (fac == null) {
                for (FacilityEntity f : dao.facilitiesForBuilding(cand.buildingId)) {
                    if (isCompatibleFacility(f, cand.buildingId, finalKind, floor, lobby)) {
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
                fac.lastUsedWallMs = rideWallMs;
                fac.id = dao.insertFacility(fac);
            } else {
                boolean wasFloorEmpty = fac.floorLabel.isEmpty();
                boolean wasLobbyEmpty = fac.lobbyName.isEmpty();
                fac.confirmCount++;
                if (!clean(customFacilityName).isEmpty()) fac.name = clean(customFacilityName);
                if (wasFloorEmpty && !floor.isEmpty()) fac.floorLabel = floor;
                if (wasLobbyEmpty && !lobby.isEmpty()) fac.lobbyName = lobby;
                fac.floorsServedCsv = mergeFloorsCsv(fac.floorsServedCsv, floor, toFl);
                fac.lastUsedWallMs = Math.max(fac.lastUsedWallMs, rideWallMs);
                dao.updateFacility(fac);
                if ((wasFloorEmpty && !fac.floorLabel.isEmpty()) || (wasLobbyEmpty && !fac.lobbyName.isEmpty())) {
                    dao.updateFingerprintLabels(fac.id, fac.floorLabel, fac.lobbyName);
                }
            }

            ensureFloorAndLobby(dao, cand.buildingId, floor, toFl, lobby);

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

            Double magMed = finiteOrNull(cand.magMedian);
            Double magIqr = finiteOrNull(cand.magIqr);
            boolean hasMag = magMed != null && magIqr != null;
            if (!clean(cand.apIdsCsv).isEmpty() || hasMag) {
                LobbyFingerprintEntity fp = new LobbyFingerprintEntity();
                fp.buildingId = cand.buildingId;
                fp.facilityId = fac.id;
                fp.floorLabel = !fac.floorLabel.isEmpty() ? fac.floorLabel : floor;
                fp.lobbyName = !fac.lobbyName.isEmpty() ? fac.lobbyName : lobby;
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

            sessionToRewrite[0] = recordNotificationEventInTx(dao, cand, finalKind);
            dao.updateCandidate(cand);
            return fac;
        });

        if (sessionToRewrite[0] != null) {
            writeSessionEventsLocked(ctx, sessionToRewrite[0]);
        }
        return result;
    }

    /** 아직 미확정(pending)인 후보만 단일 Room 트랜잭션으로 거절 처리한다. 이미 처리됐으면 false 반환. */
    public static synchronized boolean rejectCandidate(Context ctx, long candidateId) {
        AppDatabase db = AppDatabase.get(ctx);
        AppDao dao = db.dao();
        final String[] sessionToRewrite = new String[1];

        boolean changed = db.runInTransaction(() -> {
            RideCandidateEntity cand = dao.candidate(candidateId);
            if (cand == null || !"pending".equals(cand.status)) return false;
            cand.status = "rejected";
            cand.confirmedKind = "rejected";
            sessionToRewrite[0] = recordNotificationEventInTx(dao, cand, "ordinary");
            dao.updateCandidate(cand);
            return true;
        });

        if (changed && sessionToRewrite[0] != null) {
            writeSessionEventsLocked(ctx, sessionToRewrite[0]);
        }
        return changed;
    }

    /** 기존 시설이 확정된 (건물, 수단, 층, 로비)와 호환되는지 확인한다. */
    public static boolean isCompatibleFacility(FacilityEntity f, long buildingId, String kind,
                                               String floor, String lobby) {
        if (f == null || f.buildingId != buildingId || !eqIgnoreCase(f.kind, kind)) return false;
        if (!eqIgnoreCase(f.lobbyName, lobby)) return false;
        String cfKey = LobbyReIdEngine.canonicalFloorKey(floor);
        String ffKey = LobbyReIdEngine.canonicalFloorKey(f.floorLabel);
        return cfKey == null || ffKey == null || cfKey.equals(ffKey);
    }

    /** 시설 이름·층·로비 변경(단일 Room 트랜잭션). */
    public static synchronized void renameFacility(AppDatabase db, long facilityId,
                                                   String newName, String newFloor, String newLobby) {
        AppDao dao = db.dao();
        db.runInTransaction(() -> {
            FacilityEntity f = dao.facility(facilityId);
            if (f == null) return;
            String n = clean(newName);
            if (!n.isEmpty()) f.name = n;
            f.floorLabel = clean(newFloor);
            f.lobbyName = clean(newLobby);
            f.floorsServedCsv = mergeFloorsCsv(f.floorsServedCsv, f.floorLabel, "");
            dao.updateFacility(f);
            dao.updateFingerprintLabels(facilityId, f.floorLabel, f.lobbyName);
        });
    }

    /** 두 시설 병합(source → target)을 단일 Room 트랜잭션으로 원자적 처리한다. */
    public static synchronized boolean mergeFacilities(AppDatabase db, long targetId, long sourceId) {
        if (targetId == sourceId) return false;
        AppDao dao = db.dao();
        return db.runInTransaction(() -> {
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
        });
    }

    /** 시설 및 연결 지문 삭제(단일 Room 트랜잭션). */
    public static synchronized void deleteFacility(AppDatabase db, long facilityId) {
        AppDao dao = db.dao();
        db.runInTransaction(() -> {
            dao.deleteFingerprintsForFacility(facilityId);
            dao.deleteFacility(facilityId);
        });
    }

    /** 건물에 누적된 로비 지문과 시설을 ReID 템플릿 목록으로 변환한다. */
    public static List<LobbyReIdEngine.LobbyTemplate> loadTemplates(AppDao dao, long buildingId) {
        return buildTemplates(dao.fingerprintsForBuilding(buildingId));
    }

    /**
     * 로비 지문 엔티티 목록을 ReID 템플릿으로 그룹핑한다.
     * 동일 시설·로비에 대해 '3'/'3F'/'3층'처럼 층 표기만 다른 지문은 canonicalFloorKey 로
     * 하나의 템플릿에 합쳐 점수 동점(margin=0)으로 신규 로비 오판되는 문제를 방지한다.
     */
    public static List<LobbyReIdEngine.LobbyTemplate> buildTemplates(List<LobbyFingerprintEntity> fps) {
        Map<String, LobbyReIdEngine.LobbyTemplate> byKey = new LinkedHashMap<>();
        if (fps == null) return new ArrayList<>();
        for (LobbyFingerprintEntity fp : fps) {
            if (fp == null) continue;
            String floor = clean(fp.floorLabel);
            String lobby = clean(fp.lobbyName);
            String floorKey = LobbyReIdEngine.canonicalFloorKey(floor);
            String key = fp.facilityId + "|" + (floorKey != null ? floorKey : "")
                    + "|" + lobby.toLowerCase(Locale.ROOT);
            LobbyReIdEngine.LobbyTemplate tmpl = byKey.get(key);
            if (tmpl == null) {
                tmpl = new LobbyReIdEngine.LobbyTemplate(fp.facilityId, floor, lobby);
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

    /** 알림 응답을 감지 세션의 Room EventEntity(source="notification")로 트랜잭션 안에서 기록한다. */
    private static String recordNotificationEventInTx(AppDao dao, RideCandidateEntity cand, String eventKind) {
        if (cand.sessionId == null || cand.sessionId.isEmpty()) return null;
        SessionEntity s = dao.session(cand.sessionId);
        if (s == null) return null;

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
        return cand.sessionId;
    }

    /**
     * 세션의 최신 Room 이벤트를 {@code SessionFiles.EVENTS_LOCK} 안에서 직렬화해 {@code events.csv} 로 원자적 교체한다.
     * 쓰기에 실패하면 해당 세션 ID를 dirty 목록에 기록해 앱 재시작·내보내기 전 자동 재시도한다.
     */
    public static boolean writeSessionEventsLocked(Context ctx, String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return true;
        synchronized (SessionFiles.EVENTS_LOCK) {
            AppDao dao = AppDatabase.get(ctx).dao();
            SessionEntity s = dao.session(sessionId);
            if (s == null || s.folderPath == null || s.folderPath.isEmpty()) {
                markSessionEventsDirty(ctx, sessionId, false);
                return true;
            }
            File dir = new File(s.folderPath);
            if (!dir.isDirectory()) {
                markSessionEventsDirty(ctx, sessionId, false);
                return false;
            }
            try {
                SessionFiles.writeEvents(dir, dao.events(sessionId));
                markSessionEventsDirty(ctx, sessionId, false);
                return true;
            } catch (IOException e) {
                markSessionEventsDirty(ctx, sessionId, true);
                return false;
            }
        }
    }

    /** 이전 쓰기 실패로 events.csv 동기화가 밀린 세션인지 확인한다. */
    public static boolean isSessionEventsDirty(Context ctx, String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        Set<String> dirty = com.gilteuim.logger.collect.Prefs.sp(ctx)
                .getStringSet(com.gilteuim.logger.collect.Prefs.K_DIRTY_EVENT_SESSIONS, null);
        return dirty != null && dirty.contains(sessionId);
    }

    /** 이전 쓰기 실패로 events.csv 동기화가 밀린 세션들을 재시도한다(앱 시작 복구 및 ZIP 내보내기 직전 호출). */
    public static void flushDirtySessionEvents(Context ctx) {
        Set<String> dirty = com.gilteuim.logger.collect.Prefs.sp(ctx)
                .getStringSet(com.gilteuim.logger.collect.Prefs.K_DIRTY_EVENT_SESSIONS, null);
        if (dirty == null || dirty.isEmpty()) return;
        for (String sid : new ArrayList<>(dirty)) {
            writeSessionEventsLocked(ctx, sid);
        }
    }

    private static void markSessionEventsDirty(Context ctx, String sessionId, boolean dirty) {
        android.content.SharedPreferences sp = com.gilteuim.logger.collect.Prefs.sp(ctx);
        Set<String> prev = sp.getStringSet(com.gilteuim.logger.collect.Prefs.K_DIRTY_EVENT_SESSIONS, null);
        Set<String> next = prev == null ? new LinkedHashSet<>() : new LinkedHashSet<>(prev);
        boolean changed = dirty ? next.add(sessionId) : next.remove(sessionId);
        if (changed) {
            sp.edit().putStringSet(com.gilteuim.logger.collect.Prefs.K_DIRTY_EVENT_SESSIONS, next).apply();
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
