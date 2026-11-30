package com.gilteuim.logger.data;

import androidx.room.Entity;
import androidx.room.Index;
import androidx.room.PrimaryKey;

@Entity(tableName = "lobby", indices = {@Index("buildingId")})
public class LobbyEntity {
    @PrimaryKey(autoGenerate = true) public long id;
    public long buildingId;
    public String floorLabel; // 비어 있으면 층 무관
    public String name;
}
