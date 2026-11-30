package com.gilteuim.logger.data;

import androidx.room.Entity;
import androidx.room.Index;
import androidx.room.PrimaryKey;

/** 실시간 감지기가 포착한 탑승 후보(미확정 / 확인 / 거절). 알림 응답 또는 앱 내 목록에서 확정된다. */
@Entity(tableName = "ride_candidate",
        indices = {@Index("buildingId"), @Index("status"), @Index(value = {"candidateUid"}, unique = true)})
public class RideCandidateEntity {
    @PrimaryKey(autoGenerate = true) public long id;
    public String candidateUid = "";
    public String sessionId = "";
    public long buildingId;
    public String buildingName = "";
    public String predictedKind = "elevator"; // "elevator" or "escalator"
    public String confirmedKind = "";         // "elevator" / "escalator" / "rejected" / ""
    public String status = "pending";         // "pending" / "confirmed" / "rejected"
    public long tStartNs;
    public long tEndNs;
    public long detectedWallMs;
    public double confidence;
    public String fromFloor = "";
    public String toFloor = "";
    public int deltaFloors;
    public String direction = "";             // "up" / "down" / ""
    public String lobbyName = "";
    public boolean isNewLobby;
    public long matchedFacilityId;
    public String apIdsCsv = "";
    public double magMedian = Double.NaN;
    public double magIqr = Double.NaN;
    public double deltaPressureHpa = Double.NaN;
    public int notificationId;
    public String eventId = "";
}
