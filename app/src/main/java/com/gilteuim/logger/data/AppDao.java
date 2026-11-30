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
    @Query("DELETE FROM event WHERE sessionId=:s") void deleteEvents(String s);
}
