package com.gilteuim.logger.data;

import android.content.Context;

import androidx.room.Database;
import androidx.room.Room;
import androidx.room.RoomDatabase;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;

@Database(entities = {BuildingEntity.class, FloorEntity.class, LobbyEntity.class,
        SessionEntity.class, EventEntity.class}, version = 2, exportSchema = true)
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

    public static AppDatabase get(Context c) {
        if (INSTANCE == null) {
            synchronized (AppDatabase.class) {
                if (INSTANCE == null) {
                    INSTANCE = Room.databaseBuilder(c.getApplicationContext(), AppDatabase.class, "gilteuim.db")
                            .addMigrations(MIGRATION_1_2)
                            .allowMainThreadQueries() // 소량 메타데이터만 저장; 고속 원자료는 파일
                            .build();
                }
            }
        }
        return INSTANCE;
    }
}
