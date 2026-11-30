package com.gilteuim.logger.data;

import androidx.room.Entity;
import androidx.room.PrimaryKey;

@Entity(tableName = "building")
public class BuildingEntity {
    @PrimaryKey(autoGenerate = true) public long id;
    public String code; // session.json 의 building_id (프리셋: inha_60th 등, 사용자 추가: custom_<id>)
    public String name;
    public String note;
}
