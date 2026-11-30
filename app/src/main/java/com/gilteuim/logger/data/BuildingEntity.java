package com.gilteuim.logger.data;

import androidx.room.Entity;
import androidx.room.PrimaryKey;

@Entity(tableName = "building")
public class BuildingEntity {
    @PrimaryKey(autoGenerate = true) public long id;
    public String name;
    public String note;
}
