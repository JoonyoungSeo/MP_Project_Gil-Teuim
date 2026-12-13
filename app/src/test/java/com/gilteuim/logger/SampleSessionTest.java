package com.gilteuim.logger;

import static org.junit.Assert.*;

import com.gilteuim.logger.collect.SessionFiles;
import com.gilteuim.logger.collect.ZipExporter;
import com.gilteuim.logger.core.ApIdHasher;
import com.gilteuim.logger.core.Csv;
import com.gilteuim.logger.data.EventEntity;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.zip.ZipFile;

/**
 * 실제 writer(SessionFiles/Csv/ZipExporter)로 합성 세션을 만들어 build/sample/ 에 ZIP 으로 저장한다.
 * tools/validate_session.py 가 이 ZIP 을 통과해야 한다 (README 참고).
 */
public class SampleSessionTest {
    static File outDir() {
        File d = new File(System.getProperty("user.dir"), "build/sample");
        d.mkdirs();
        return d;
    }

    @Test public void generateSessionZip() throws Exception {
        String sid = "11111111-2222-3333-4444-555555555555";
        File base = new File(outDir(), "sessions");
        File dir = new File(base, sid);
        SessionFiles f = new SessionFiles(dir);
        long start = 5_000_000_000_000L; // 부팅 후 elapsed ns
        long dur = 60_000_000_000L;
        Random rnd = new Random(1);
        StringBuilder sb = new StringBuilder();
        for (long t = 0; t < dur; t += 10_000_000L) {
            long te = start + t + rnd.nextInt(200_000) - 100_000;
            long tr = te + 2_000_000L + rnd.nextInt(3_000_000);
            Csv.sensorRow(sb, "ACC", te, tr, new float[]{0.1f, 0.2f, 9.8f}, 3, 3);
            Csv.sensorRow(sb, "GYR", te, tr, new float[]{0f, 0f, 0.01f}, 3, 3);
            Csv.sensorRow(sb, "MAG", te, tr, new float[]{20f, -5f, -40f}, 3, 3);
            Csv.sensorRow(sb, "GRV", te, tr, new float[]{0f, 0f, 0.1f, 0.99f}, 4, 3);
            if ((t / 10_000_000L) % 10 == 0) Csv.sensorRow(sb, "PRS", te, tr, new float[]{1013.2f}, 1, 3);
        }
        f.sensors.write(sb.toString());
        ApIdHasher h = new ApIdHasher(new byte[]{7, 7, 7});
        long id = 0;
        for (int s = 0; s < 2; s++) {
            id++;
            long req = start + 10_000_000_000L + s * 35_000_000_000L;
            long rcv = req + 2_500_000_000L;
            f.scans.write(Csv.scanRow(id, req, rcv, "active", true, "ok"));
            for (int a = 0; a < 5; a++) {
                f.wifi.write(Csv.wifiRow(id, rcv, (rcv - 800_000_000L) / 1000L, h.hash("aa:bb:cc:dd:ee:0" + a), -50 - a * 5, 5180, a == 0));
            }
        }
        f.scans.write(Csv.scanRow(5, start + 52_000_000_000L, start + 58_000_000_000L, "lobby_mark", true, "ok"));
        f.scans.write(Csv.scanRow(4, start + 50_000_000_000L, -1, "active", false, "startscan_false"));
        f.closeAll();

        List<EventEntity> evs = new ArrayList<>();
        EventEntity e = new EventEntity();
        e.eventId = "evt-1"; e.sessionId = sid; e.revision = 1; e.kind = "elevator";
        e.tStartNs = start + 20_000_000_000L; e.tEndNs = start + 35_000_000_000L; e.carry = "pocket"; e.source = "button";
        evs.add(e);
        EventEntity e2 = e.copy();
        e2.revision = 2; e2.tStartNs += 300_000_000L; e2.fromFloor = "1"; e2.toFloor = "3"; e2.direction = "up";
        e2.source = "sync_audio_edit"; e2.uncertaintyMs = 300;
        evs.add(e2);
        EventEntity w = new EventEntity();
        w.eventId = "evt-2"; w.sessionId = sid; w.revision = 1; w.kind = "wait";
        w.tStartNs = start + 40_000_000_000L; w.tEndNs = start + 48_000_000_000L; w.carry = "pocket";
        evs.add(w);
        EventEntity mw = w.copy();
        mw.eventId = "evt-3"; mw.kind = "moving_walk"; mw.tStartNs = start + 50_000_000_000L; mw.tEndNs = start + 55_000_000_000L;
        evs.add(mw);
        // 되돌리기: 끝난 이벤트를 취소(원본 rev1 보존 + rev2 deleted), 열려 있던 이벤트를 취소(rev1 t_end 없음 → rev2 deleted 가 끝을 채움)
        EventEntity u1 = w.copy();
        u1.eventId = "evt-4"; u1.kind = "elevator"; u1.tStartNs = start + 56_000_000_000L; u1.tEndNs = start + 57_000_000_000L;
        evs.add(u1);
        evs.add(u1.tombstone(start + 58_000_000_000L));
        EventEntity u2 = w.copy();
        u2.eventId = "evt-5"; u2.kind = "stairs"; u2.tStartNs = start + 58_500_000_000L; u2.tEndNs = -1;
        evs.add(u2);
        evs.add(u2.tombstone(start + 59_000_000_000L));
        SessionFiles.writeEvents(dir, evs);

        JSONObject m = new JSONObject();
        m.put("schema_version", 1).put("session_id", sid).put("building_id", "inha_60th").put("split_role", "train").put("building_name", "A")
                .put("start_floor", "1").put("start_lobby", "동문").put("carry", "pocket")
                .put("start_kst", "2026-12-03T10:00:00.000+09:00").put("start_wall_ms", 1780000000000L)
                .put("start_elapsed_ns", start).put("end_elapsed_ns", start + dur).put("end_status", "completed")
                .put("device", new JSONObject().put("model", "SM-S938N").put("one_ui", "8.5"))
                .put("sensors", new JSONArray()).put("wake_lock_used", true).put("permissions", new JSONObject())
                .put("sync_beeps", new JSONArray().put(new JSONObject().put("kind", "start").put("t_elapsed_ns", start + 2_500_000_000L)));
        try (OutputStreamWriter ow = new OutputStreamWriter(new FileOutputStream(new File(dir, "session.json")), StandardCharsets.UTF_8)) {
            ow.write(m.toString(2));
        }
        File zip = new File(outDir(), "sample_session.zip");
        ZipExporter.zip(new File[]{dir}, zip);
        try (ZipFile z = new ZipFile(zip)) {
            assertNotNull(z.getEntry(sid + "/sensors.csv"));
            assertNotNull(z.getEntry(sid + "/events.csv"));
            assertEquals(5, z.size());
        }
    }
}
