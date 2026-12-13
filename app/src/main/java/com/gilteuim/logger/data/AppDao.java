package com.gilteuim.logger.data;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.Query;
import androidx.room.Update;

import java.util.List;

@Dao
public interface AppDao {
    @Insert long insertBuilding(BuildingEntity b);
    @Update void updateBuilding(BuildingEntity b);
    @Query("SELECT * FROM building ORDER BY name") List<BuildingEntity> buildings();
    @Query("SELECT * FROM building WHERE code=:c LIMIT 1") BuildingEntity buildingByCode(String c);
    @Query("SELECT * FROM building WHERE id=:id") BuildingEntity building(long id);
    @Query("SELECT * FROM building WHERE geofenceEnabled=1 AND latitude IS NOT NULL AND longitude IS NOT NULL")
    List<BuildingEntity> geofencedBuildings();
    @Query("DELETE FROM building WHERE id=:id") void deleteBuilding(long id);

    @Insert void insertFloor(FloorEntity f);
    @Query("SELECT * FROM floor WHERE buildingId=:b ORDER BY id") List<FloorEntity> floors(long b);
    @Query("DELETE FROM floor WHERE buildingId=:b") void deleteFloors(long b);

    @Insert void insertLobby(LobbyEntity l);
    @Query("SELECT * FROM lobby WHERE buildingId=:b ORDER BY id") List<LobbyEntity> lobbies(long b);
    @Query("DELETE FROM lobby WHERE buildingId=:b") void deleteLobbies(long b);

    @Insert void insertSession(SessionEntity s);
    @Update void updateSession(SessionEntity s);
    @Query("SELECT * FROM session ORDER BY startWallMs DESC") List<SessionEntity> sessions();
    @Query("SELECT * FROM session WHERE sessionId=:id") SessionEntity session(String id);
    @Query("SELECT * FROM session WHERE status='recording'") List<SessionEntity> recordingSessions();
    @Query("DELETE FROM session WHERE sessionId=:id") void deleteSession(String id);
    @Query("UPDATE session SET lastFlushElapsedNs=:ns WHERE sessionId=:id") void touch(String id, long ns);

    @Insert long insertEvent(EventEntity e);
    @Update void updateEvent(EventEntity e);
    @Query("SELECT * FROM event WHERE sessionId=:s ORDER BY tStartNs, eventId, revision") List<EventEntity> events(String s);
    @Query("SELECT * FROM event WHERE eventId=:eid ORDER BY revision DESC LIMIT 1") EventEntity latestEventById(String eid);
    @Query("DELETE FROM event WHERE sessionId=:s") void deleteEvents(String s);

    // v3: 확인된 시설(엘리베이터·에스컬레이터)
    @Insert long insertFacility(FacilityEntity f);
    @Update void updateFacility(FacilityEntity f);
    @Query("SELECT * FROM facility WHERE id=:id") FacilityEntity facility(long id);
    @Query("SELECT * FROM facility WHERE buildingId=:b ORDER BY floorLabel, lobbyName, kind, name")
    List<FacilityEntity> facilitiesForBuilding(long b);
    @Query("SELECT COUNT(*) FROM facility WHERE buildingId=:b AND kind=:kind")
    int countFacilities(long b, String kind);
    @Query("DELETE FROM facility WHERE id=:id") void deleteFacility(long id);

    // v3: 로비 지문
    @Insert long insertFingerprint(LobbyFingerprintEntity fp);
    @Query("SELECT * FROM lobby_fingerprint WHERE buildingId=:b ORDER BY id DESC")
    List<LobbyFingerprintEntity> fingerprintsForBuilding(long b);
    @Query("UPDATE lobby_fingerprint SET facilityId=:targetId, floorLabel=:floor, lobbyName=:lobby WHERE facilityId=:sourceId")
    void reassignFingerprints(long sourceId, long targetId, String floor, String lobby);
    @Query("UPDATE lobby_fingerprint SET floorLabel=:floor, lobbyName=:lobby WHERE facilityId=:fid")
    void updateFingerprintLabels(long fid, String floor, String lobby);
    @Query("DELETE FROM lobby_fingerprint WHERE facilityId=:fid")
    void deleteFingerprintsForFacility(long fid);

    // v3: 감지된 탑승 후보
    @Insert long insertCandidate(RideCandidateEntity c);
    @Update void updateCandidate(RideCandidateEntity c);
    @Query("SELECT * FROM ride_candidate WHERE notificationId=:visit AND status='pending' ORDER BY id")
    List<RideCandidateEntity> pendingVisit(int visit);
    @Query("SELECT * FROM ride_candidate WHERE id=:id") RideCandidateEntity candidate(long id);
    @Query("SELECT * FROM ride_candidate WHERE status='pending' ORDER BY detectedWallMs DESC")
    List<RideCandidateEntity> allPendingCandidates();
    @Query("SELECT COUNT(*) FROM ride_candidate WHERE status='pending'")
    int countAllPendingCandidates();
    @Query("SELECT * FROM ride_candidate WHERE buildingId=:b AND status='pending' ORDER BY detectedWallMs DESC")
    List<RideCandidateEntity> pendingCandidatesForBuilding(long b);
    @Query("SELECT COUNT(*) FROM ride_candidate WHERE buildingId=:b AND status='pending'")
    int countPendingForBuilding(long b);
    @Query("SELECT * FROM ride_candidate WHERE buildingId=:b ORDER BY detectedWallMs DESC LIMIT 50")
    List<RideCandidateEntity> recentCandidatesForBuilding(long b);
    @Query("SELECT * FROM ride_candidate WHERE buildingId=:b AND status IN ('pending','confirmed') "
            + "ORDER BY detectedWallMs DESC, id DESC LIMIT 3")
    List<RideCandidateEntity> recentMapRides(long b);
    @Query("UPDATE ride_candidate SET matchedFacilityId=:targetId WHERE matchedFacilityId=:sourceId")
    void reassignCandidateFacility(long sourceId, long targetId);
}
