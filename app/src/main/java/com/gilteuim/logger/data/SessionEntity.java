package com.gilteuim.logger.data;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.PrimaryKey;

/** 고속 원자료는 파일에 두고 여기에는 경로·행 수·결측 통계만 저장한다. */
@Entity(tableName = "session")
public class SessionEntity {
    @PrimaryKey @NonNull public String sessionId = "";
    public long buildingId;
    public String buildingName;
    public String buildingCode;
    public String splitRole;
    public String startFloor;
    public String startLobby;
    public String carry;
    public long startWallMs;
    public long startElapsedNs;
    public long endElapsedNs;          // 0 = 미종료
    public long lastFlushElapsedNs;    // 비정상 종료 시 종료 시각 추정용
    public String status;              // recording / completed / aborted
    public String folderPath;
    public long accRows, gyrRows, magRows, grvRows, prsRows, wifiRows, scanRows;
    public long gapOver500msCount;     // 센서 합산 0.5 s 초과 공백 수
    public long maxGapMs;
    public long syncStartNs;           // 시작 동기음 elapsed ns (0 = 없음)
    public long syncEndNs;
    public boolean reducedMode;        // 위치 권한 거절 → Wi-Fi 없음
}
