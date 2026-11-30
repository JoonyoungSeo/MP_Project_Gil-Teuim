package com.gilteuim.logger.data;

import androidx.room.Entity;
import androidx.room.Index;
import androidx.room.PrimaryKey;

@Entity(tableName = "floor", indices = {@Index("buildingId")})
public class FloorEntity {
    @PrimaryKey(autoGenerate = true) public long id;
    public long buildingId;
    public String label;
}
