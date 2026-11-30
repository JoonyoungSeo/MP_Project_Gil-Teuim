package com.gilteuim.logger.data;

import androidx.room.Entity;
import androidx.room.Index;
import androidx.room.PrimaryKey;

/** 확인된 탑승에서 누적된 로비/시설 지문(승차 직전 신선한 Wi-Fi 상위 AP + 2초 자기장 크기 중앙값·IQR). */
@Entity(tableName = "lobby_fingerprint", indices = {@Index("buildingId"), @Index("facilityId")})
public class LobbyFingerprintEntity {
    @PrimaryKey(autoGenerate = true) public long id;
    public long buildingId;
    public long facilityId;
    public String floorLabel = "";
    public String lobbyName = "";
    public String apIdsCsv = ""; // 쉼표 구분 HMAC AP IDs
    public double magMedian = Double.NaN;
    public double magIqr = Double.NaN;
    public long createdWallMs = 0L;
}
