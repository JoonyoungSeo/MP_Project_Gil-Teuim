package com.gilteuim.logger.data;

import androidx.room.Entity;
import androidx.room.Index;
import androidx.room.PrimaryKey;

/** 확인된 건물 내 승강 시설(엘리베이터·에스컬레이터) 누적 기록. 미확정 후보는 여기에 포함되지 않는다. */
@Entity(tableName = "facility", indices = {@Index("buildingId")})
public class FacilityEntity {
    @PrimaryKey(autoGenerate = true) public long id;
    public long buildingId;
    public String kind = "elevator"; // "elevator" or "escalator"
    public String name = "";
    public String floorLabel = "";
    public String lobbyName = "";
    public String floorsServedCsv = "";
    public int confirmCount = 0;
    public long lastUsedWallMs = 0L;
    public long createdWallMs = 0L;
}
