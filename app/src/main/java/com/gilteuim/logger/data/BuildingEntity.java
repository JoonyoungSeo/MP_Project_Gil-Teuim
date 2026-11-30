package com.gilteuim.logger.data;

import androidx.room.ColumnInfo;
import androidx.room.Entity;
import androidx.room.PrimaryKey;

@Entity(tableName = "building")
public class BuildingEntity {
    @PrimaryKey(autoGenerate = true) public long id;
    public String code; // session.json 의 building_id (프리셋: inha_60th 등, 사용자 추가: custom_<id>)
    public String name;
    public String note;

    // v3: 지오펜스 및 건물별 기압 보정값
    public Double latitude;
    public Double longitude;
    @ColumnInfo(defaultValue = "200.0")
    public float geofenceRadiusM = 200f;
    @ColumnInfo(defaultValue = "0")
    public boolean geofenceEnabled = false;
    @ColumnInfo(defaultValue = "-0.42")
    public double hpaPerFloor = -0.42;
}
