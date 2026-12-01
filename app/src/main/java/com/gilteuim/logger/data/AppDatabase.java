package com.gilteuim.logger.data;

import android.content.Context;

import androidx.room.Database;
import androidx.room.Room;
import androidx.room.RoomDatabase;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;

@Database(entities = {BuildingEntity.class, FloorEntity.class, LobbyEntity.class,
        SessionEntity.class, EventEntity.class,
        FacilityEntity.class, LobbyFingerprintEntity.class, RideCandidateEntity.class},
        version = 4, exportSchema = true)
public abstract class AppDatabase extends RoomDatabase {
    public abstract AppDao dao();

    private static volatile AppDatabase INSTANCE;

    static final Migration MIGRATION_1_2 = new Migration(1, 2) {
        @Override public void migrate(SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE building ADD COLUMN code TEXT");
            db.execSQL("ALTER TABLE session ADD COLUMN buildingCode TEXT");
            db.execSQL("ALTER TABLE session ADD COLUMN splitRole TEXT");
        }
    };

    static final Migration MIGRATION_2_3 = new Migration(2, 3) {
        @Override public void migrate(SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE building ADD COLUMN latitude REAL");
            db.execSQL("ALTER TABLE building ADD COLUMN longitude REAL");
            db.execSQL("ALTER TABLE building ADD COLUMN geofenceRadiusM REAL NOT NULL DEFAULT 200.0");
            db.execSQL("ALTER TABLE building ADD COLUMN geofenceEnabled INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE building ADD COLUMN hpaPerFloor REAL NOT NULL DEFAULT -0.42");

            db.execSQL("CREATE TABLE IF NOT EXISTS `facility` ("
                    + "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, "
                    + "`buildingId` INTEGER NOT NULL, "
                    + "`kind` TEXT, "
                    + "`name` TEXT, "
                    + "`floorLabel` TEXT, "
                    + "`lobbyName` TEXT, "
                    + "`floorsServedCsv` TEXT, "
                    + "`confirmCount` INTEGER NOT NULL, "
                    + "`lastUsedWallMs` INTEGER NOT NULL, "
                    + "`createdWallMs` INTEGER NOT NULL)");
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_facility_buildingId` ON `facility` (`buildingId`)");

            db.execSQL("CREATE TABLE IF NOT EXISTS `lobby_fingerprint` ("
                    + "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, "
                    + "`buildingId` INTEGER NOT NULL, "
                    + "`facilityId` INTEGER NOT NULL, "
                    + "`floorLabel` TEXT, "
                    + "`lobbyName` TEXT, "
                    + "`apIdsCsv` TEXT, "
                    + "`magMedian` REAL NOT NULL, "
                    + "`magIqr` REAL NOT NULL, "
                    + "`createdWallMs` INTEGER NOT NULL)");
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_lobby_fingerprint_buildingId` ON `lobby_fingerprint` (`buildingId`)");
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_lobby_fingerprint_facilityId` ON `lobby_fingerprint` (`facilityId`)");

            db.execSQL("CREATE TABLE IF NOT EXISTS `ride_candidate` ("
                    + "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, "
                    + "`candidateUid` TEXT, "
                    + "`sessionId` TEXT, "
                    + "`buildingId` INTEGER NOT NULL, "
                    + "`buildingName` TEXT, "
                    + "`predictedKind` TEXT, "
                    + "`confirmedKind` TEXT, "
                    + "`status` TEXT, "
                    + "`tStartNs` INTEGER NOT NULL, "
                    + "`tEndNs` INTEGER NOT NULL, "
                    + "`detectedWallMs` INTEGER NOT NULL, "
                    + "`confidence` REAL NOT NULL, "
                    + "`fromFloor` TEXT, "
                    + "`toFloor` TEXT, "
                    + "`deltaFloors` INTEGER NOT NULL, "
                    + "`direction` TEXT, "
                    + "`lobbyName` TEXT, "
                    + "`isNewLobby` INTEGER NOT NULL, "
                    + "`matchedFacilityId` INTEGER NOT NULL, "
                    + "`apIdsCsv` TEXT, "
                    + "`magMedian` REAL NOT NULL, "
                    + "`magIqr` REAL NOT NULL, "
                    + "`deltaPressureHpa` REAL NOT NULL, "
                    + "`notificationId` INTEGER NOT NULL, "
                    + "`eventId` TEXT)");
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ride_candidate_buildingId` ON `ride_candidate` (`buildingId`)");
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ride_candidate_status` ON `ride_candidate` (`status`)");
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_ride_candidate_candidateUid` ON `ride_candidate` (`candidateUid`)");
        }
    };

    static final Migration MIGRATION_3_4 = new Migration(3, 4) {
        @Override public void migrate(SupportSQLiteDatabase db) {
            // 결측 센서 측정값(기압계/자기장 없음)을 명시적 NULL 로 저장할 수 있도록 두 테이블을 재생성(기존 행·인덱스 보존)
            db.execSQL("CREATE TABLE IF NOT EXISTS `lobby_fingerprint_new` ("
                    + "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, "
                    + "`buildingId` INTEGER NOT NULL, "
                    + "`facilityId` INTEGER NOT NULL, "
                    + "`floorLabel` TEXT, "
                    + "`lobbyName` TEXT, "
                    + "`apIdsCsv` TEXT, "
                    + "`magMedian` REAL, "
                    + "`magIqr` REAL, "
                    + "`createdWallMs` INTEGER NOT NULL)");
            db.execSQL("INSERT INTO `lobby_fingerprint_new` "
                    + "(`id`, `buildingId`, `facilityId`, `floorLabel`, `lobbyName`, `apIdsCsv`, `magMedian`, `magIqr`, `createdWallMs`) "
                    + "SELECT `id`, `buildingId`, `facilityId`, `floorLabel`, `lobbyName`, `apIdsCsv`, `magMedian`, `magIqr`, `createdWallMs` "
                    + "FROM `lobby_fingerprint`");
            db.execSQL("DROP TABLE `lobby_fingerprint`");
            db.execSQL("ALTER TABLE `lobby_fingerprint_new` RENAME TO `lobby_fingerprint`");
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_lobby_fingerprint_buildingId` ON `lobby_fingerprint` (`buildingId`)");
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_lobby_fingerprint_facilityId` ON `lobby_fingerprint` (`facilityId`)");

            db.execSQL("CREATE TABLE IF NOT EXISTS `ride_candidate_new` ("
                    + "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, "
                    + "`candidateUid` TEXT, "
                    + "`sessionId` TEXT, "
                    + "`buildingId` INTEGER NOT NULL, "
                    + "`buildingName` TEXT, "
                    + "`predictedKind` TEXT, "
                    + "`confirmedKind` TEXT, "
                    + "`status` TEXT, "
                    + "`tStartNs` INTEGER NOT NULL, "
                    + "`tEndNs` INTEGER NOT NULL, "
                    + "`detectedWallMs` INTEGER NOT NULL, "
                    + "`confidence` REAL NOT NULL, "
                    + "`fromFloor` TEXT, "
                    + "`toFloor` TEXT, "
                    + "`deltaFloors` INTEGER NOT NULL, "
                    + "`direction` TEXT, "
                    + "`lobbyName` TEXT, "
                    + "`isNewLobby` INTEGER NOT NULL, "
                    + "`matchedFacilityId` INTEGER NOT NULL, "
                    + "`apIdsCsv` TEXT, "
                    + "`magMedian` REAL, "
                    + "`magIqr` REAL, "
                    + "`deltaPressureHpa` REAL, "
                    + "`notificationId` INTEGER NOT NULL, "
                    + "`eventId` TEXT)");
            db.execSQL("INSERT INTO `ride_candidate_new` ("
                    + "`id`, `candidateUid`, `sessionId`, `buildingId`, `buildingName`, `predictedKind`, `confirmedKind`, `status`, "
                    + "`tStartNs`, `tEndNs`, `detectedWallMs`, `confidence`, `fromFloor`, `toFloor`, `deltaFloors`, `direction`, "
                    + "`lobbyName`, `isNewLobby`, `matchedFacilityId`, `apIdsCsv`, `magMedian`, `magIqr`, `deltaPressureHpa`, "
                    + "`notificationId`, `eventId`) "
                    + "SELECT `id`, `candidateUid`, `sessionId`, `buildingId`, `buildingName`, `predictedKind`, `confirmedKind`, `status`, "
                    + "`tStartNs`, `tEndNs`, `detectedWallMs`, `confidence`, `fromFloor`, `toFloor`, `deltaFloors`, `direction`, "
                    + "`lobbyName`, `isNewLobby`, `matchedFacilityId`, `apIdsCsv`, `magMedian`, `magIqr`, `deltaPressureHpa`, "
                    + "`notificationId`, `eventId` FROM `ride_candidate`");
            db.execSQL("DROP TABLE `ride_candidate`");
            db.execSQL("ALTER TABLE `ride_candidate_new` RENAME TO `ride_candidate`");
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ride_candidate_buildingId` ON `ride_candidate` (`buildingId`)");
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ride_candidate_status` ON `ride_candidate` (`status`)");
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_ride_candidate_candidateUid` ON `ride_candidate` (`candidateUid`)");
        }
    };

    public static AppDatabase get(Context c) {
        if (INSTANCE == null) {
            synchronized (AppDatabase.class) {
                if (INSTANCE == null) {
                    INSTANCE = Room.databaseBuilder(c.getApplicationContext(), AppDatabase.class, "gilteuim.db")
                            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                            .allowMainThreadQueries() // 소량 메타데이터만 저장; 고속 원자료는 파일
                            .build();
                }
            }
        }
        return INSTANCE;
    }
}
