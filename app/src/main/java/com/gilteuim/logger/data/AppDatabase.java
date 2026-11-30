package com.gilteuim.logger.data;

import android.content.Context;

import androidx.room.Database;
import androidx.room.Room;
import androidx.room.RoomDatabase;

@Database(entities = {BuildingEntity.class, FloorEntity.class, LobbyEntity.class,
        SessionEntity.class, EventEntity.class}, version = 1, exportSchema = true)
public abstract class AppDatabase extends RoomDatabase {
    public abstract AppDao dao();

    private static volatile AppDatabase INSTANCE;

    public static AppDatabase get(Context c) {
        if (INSTANCE == null) {
            synchronized (AppDatabase.class) {
                if (INSTANCE == null) {
                    INSTANCE = Room.databaseBuilder(c.getApplicationContext(), AppDatabase.class, "gilteuim.db")
                            .allowMainThreadQueries() // 소량 메타데이터만 저장; 고속 원자료는 파일
                            .build();
                }
            }
        }
        return INSTANCE;
    }
}
