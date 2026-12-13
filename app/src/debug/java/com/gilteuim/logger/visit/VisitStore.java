package com.gilteuim.logger.visit;

import android.database.Cursor;

import androidx.sqlite.db.SupportSQLiteDatabase;

import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.detect.RideNotifier;

import java.util.ArrayList;
import java.util.List;

/**
 * Debug-only metadata in the same SQLite file as the candidates. A visit is not a raw
 * session. Its immutable notification id joins all its candidates, even with raw saving off.
 * The transition watermark remains after closing an empty visit.
 */
final class VisitStore {
    private final AppDatabase room;
    private final SupportSQLiteDatabase sql;
    private final int boot;

    VisitStore(AppDatabase room, int boot) {
        this.room = room;
        this.boot = boot;
        sql = room.getOpenHelper().getWritableDatabase();
        sql.execSQL("CREATE TABLE IF NOT EXISTS station_visit (id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "building INTEGER NOT NULL, automatic INTEGER NOT NULL, state TEXT NOT NULL)");
        sql.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS one_open_visit ON station_visit(building) WHERE state='open'");
        sql.execSQL("CREATE TABLE IF NOT EXISTS station_transition (building INTEGER PRIMARY KEY,"
                + "boot INTEGER NOT NULL, elapsed INTEGER NOT NULL, entering INTEGER NOT NULL)");
    }

    private long value(String query, Object... args) {
        try (Cursor c = sql.query(query, args)) {
            return c.moveToFirst() ? c.getLong(0) : 0;
        }
    }

    int openId(long building) {
        return (int) value("SELECT id+? FROM station_visit WHERE building=? AND state='open'",
                RideNotifier.FIRST_VISIT_ID, building);
    }

    private int open(long building, boolean automatic) {
        sql.execSQL("INSERT OR IGNORE INTO station_visit(building,automatic,state) VALUES(?,?,'open')",
                new Object[]{building, automatic ? 1 : 0});
        if (automatic) sql.execSQL("UPDATE station_visit SET automatic=1 WHERE building=? AND state='open'",
                new Object[]{building});
        return openId(building);
    }

    int start(long building, long now) {
        return room.runInTransaction(() -> {
            if (openId(building) == 0) {
                // A late EXIT from the preceding visit must not stop a new manual recording.
                stamp(building, now, true);
            }
            return open(building, false);
        });
    }

    private void stamp(long building, long time, boolean entering) {
        sql.execSQL("INSERT OR REPLACE INTO station_transition VALUES(?,?,?,?)",
                new Object[]{building, boot, time, entering ? 1 : 0});
    }

    // Elapsed time resets at boot. At equal timestamps EXIT wins in either delivery order.
    static boolean accept(int previousBoot, long previous, boolean wasEntering,
                          int boot, long time, boolean entering) {
        return boot != previousBoot || time > previous || (time == previous && wasEntering && !entering);
    }

    int transition(long building, boolean entering, long time) {
        return room.runInTransaction(() -> {
            try (Cursor last = sql.query("SELECT boot,elapsed,entering FROM station_transition WHERE building=?",
                    new Object[]{building})) {
                if (last.moveToFirst() && !accept(last.getInt(0), last.getLong(1), last.getInt(2) != 0,
                        boot, time, entering)) return 0;
            }
            stamp(building, time, entering);
            if (entering) return open(building, true);
            int id = openId(building);
            if (id != 0) close(id);
            return id;
        });
    }

    void close(int id) {
        sql.execSQL("UPDATE station_visit SET state='closing' WHERE id=? AND state='open'",
                new Object[]{id - RideNotifier.FIRST_VISIT_ID});
    }

    boolean automatic(int id) {
        return value("SELECT automatic FROM station_visit WHERE id=?", id - RideNotifier.FIRST_VISIT_ID) == 1;
    }

    boolean closing(int id) {
        return value("SELECT 1 FROM station_visit WHERE id=? AND state='closing'",
                id - RideNotifier.FIRST_VISIT_ID) != 0;
    }

    void done(int id) {
        sql.execSQL("UPDATE station_visit SET state='done' WHERE id=? AND state='closing'",
                new Object[]{id - RideNotifier.FIRST_VISIT_ID});
    }

    List<Integer> interrupted() {
        List<Integer> ids = new ArrayList<>();
        try (Cursor c = sql.query("SELECT id FROM station_visit WHERE state='closing'"
                + " OR (automatic=0 AND state='open')")) {
            while (c.moveToNext()) ids.add(c.getInt(0) + RideNotifier.FIRST_VISIT_ID);
        }
        return ids;
    }
}
