package com.gilteuim.logger.collect;

import com.gilteuim.logger.core.Csv;
import com.gilteuim.logger.core.EventRevisions;
import com.gilteuim.logger.data.EventEntity;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** 세션 폴더의 CSV 파일 쓰기 (Android 비의존 → JUnit 가능). */
public final class SessionFiles {
    public final File dir;
    public final BufferedWriter sensors, wifi, scans;

    public SessionFiles(File dir) throws IOException {
        this.dir = dir;
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("mkdir failed: " + dir);
        sensors = open(new File(dir, "sensors.csv"), Csv.SENSORS_HEADER);
        wifi = open(new File(dir, "wifi.csv"), Csv.WIFI_HEADER);
        scans = open(new File(dir, "scans.csv"), Csv.SCANS_HEADER);
    }

    private static BufferedWriter open(File f, String header) throws IOException {
        BufferedWriter w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8), 1 << 16);
        w.write(header);
        w.write('\n');
        w.flush();
        return w;
    }

    public void flushAll() {
        try { sensors.flush(); wifi.flush(); scans.flush(); } catch (IOException ignored) { }
    }

    public void closeAll() {
        for (BufferedWriter w : new BufferedWriter[]{sensors, wifi, scans}) {
            try { w.flush(); w.close(); } catch (IOException ignored) { }
        }
    }

    /** 모든 events.csv 쓰기 경로(수집·복구·편집기·감지 종료·알림 확인)가 공유하는 직렬화 잠금. */
    public static final Object EVENTS_LOCK = new Object();

    /** 공유 잠금 안에서 최신 Room 이벤트 목록을 읽어 events.csv 를 원자적으로 교체한다. */
    public static void writeEventsLocked(File dir, java.util.function.Supplier<List<EventEntity>> reader) throws IOException {
        synchronized (EVENTS_LOCK) {
            writeEvents(dir, reader.get());
        }
    }

    /** events.csv 는 Room 의 전체 revision 이력으로 재생성한다(원본 행 보존). */
    public static void writeEvents(File dir, List<EventEntity> allRevisions) throws IOException {
        File tmp = new File(dir, "events.csv.tmp");
        try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8))) {
            w.write(Csv.EVENTS_HEADER);
            w.write('\n');
            for (EventEntity e : allRevisions) {
                w.write(Csv.eventRow(e.eventId, e.tStartNs, e.tEndNs, e.kind, e.fromFloor, e.toFloor,
                        e.fromLobby, e.toLobby, e.carry, e.direction, e.source, e.uncertaintyMs, e.revision));
            }
        }
        // 원자적 교체: 실패하면 이전 events.csv 가 그대로 남는다
        java.nio.file.Files.move(tmp.toPath(), new File(dir, "events.csv").toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    public static List<EventEntity> latest(List<EventEntity> all) { return EventRevisions.latest(all); }
}
