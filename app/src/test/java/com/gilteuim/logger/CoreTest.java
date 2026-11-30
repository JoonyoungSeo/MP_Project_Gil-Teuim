package com.gilteuim.logger;

import static org.junit.Assert.*;

import com.gilteuim.logger.core.*;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class CoreTest {
    @Test public void tokenBucketNeverExceedsFourPer120s() {
        TokenBucket b = new TokenBucket(4, 120_000);
        List<Long> granted = new ArrayList<>();
        // 1초 간격으로 10분간 계속 요청
        for (long t = 0; t < 600_000; t += 1000) if (b.tryAcquire(t)) granted.add(t);
        for (long start : granted) {
            int c = 0;
            for (long g : granted) if (g >= start && g < start + 120_000) c++;
            assertTrue("window at " + start + " had " + c, c <= 4);
        }
        assertTrue(granted.size() >= 20); // 평균 30초당 1회 처리량 유지
    }

    @Test public void tokenBucketRefillsExactlyAfterWindow() {
        TokenBucket b = new TokenBucket(4, 120_000);
        for (int i = 0; i < 4; i++) assertTrue(b.tryAcquire(i * 10_000L));
        assertFalse(b.tryAcquire(119_999));
        assertEquals(1000, b.msUntilAvailable(119_000));
        assertTrue(b.tryAcquire(120_000));
        assertFalse(b.canAcquire(120_001));
    }

    @Test public void tokenBucketDiagnosticSchedulePasses() {
        TokenBucket b = new TokenBucket(4, 120_000);
        for (int s : new int[]{0, 31, 62, 93, 124}) assertTrue("t=" + s, b.tryAcquire(s * 1000L));
    }

    @Test public void tokenBucketDropsFutureStamps() {
        TokenBucket b = new TokenBucket(2, 1000);
        b.restore(new long[]{9_999_999L, 9_999_999L});
        assertTrue(b.tryAcquire(100));
    }

    @Test public void csvSensorRow() {
        StringBuilder sb = new StringBuilder();
        Csv.sensorRow(sb, "PRS", 100L, 150L, new float[]{1013.25f}, 1, 3);
        Csv.sensorRow(sb, "GRV", 1L, 2L, new float[]{0.1f, 0.2f, 0.3f, 0.9f}, 4, 3);
        Csv.sensorRow(sb, "ACC", 1L, 2L, new float[]{0f, -9.8f, 1e-5f}, 3, 3);
        String[] l = sb.toString().split("\n");
        assertEquals("PRS,100,150,1013.25,,,,3", l[0]);
        assertEquals("GRV,1,2,0.1,0.2,0.3,0.9,3", l[1]);
        assertEquals(8, l[2].split(",", -1).length);
        assertTrue(l[2].startsWith("ACC,1,2,0.0,-9.8,"));
    }

    @Test public void csvEscapeAndRows() {
        assertEquals("\"a,b\"", Csv.escape("a,b"));
        assertEquals("\"he said \"\"x\"\"\"", Csv.escape("he said \"x\""));
        assertEquals("", Csv.escape(null));
        assertEquals("3,,,active,false,startscan_false\n", Csv.scanRow(3, -1, -1, "active", false, "startscan_false").replace("3,,", "3,,"));
        assertEquals("1,10,20,AB,-55,5180,1\n", Csv.wifiRow(1, 10, 20, "AB", -55, 5180, true));
        String e = Csv.eventRow("id", 5, -1, "elevator", "1", "3", "", "N", "pocket", "up", "button", 0, 1);
        assertEquals("id,5,,elevator,1,3,,N,pocket,up,button,0,1\n", e);
        assertEquals(Csv.EVENTS_HEADER.split(",").length, e.trim().split(",", -1).length);
    }

    @Test public void timeConversions() {
        assertEquals(1_000_500L, TimeConv.elapsedNsToWallMs(2_500_000_000L, 1_000_000L, 2_000_000_000L));
        assertEquals(999_500L, TimeConv.elapsedNsToWallMs(1_500_000_000L, 1_000_000L, 2_000_000_000L));
        assertEquals(5_000_000L, TimeConv.seenUsToNs(5000));
        assertEquals(2000.0, TimeConv.observationAgeMs(10_000_000_000L, 8_000_000L), 1e-9);
        assertTrue(TimeConv.kst(0).startsWith("1970-01-01T09:00:00"));
    }

    @Test public void audioSyncMapping() {
        // 오프셋만
        long ns = TimeConv.audioToElapsedNs(12.0, 2.0, -1, 100_000_000_000L, 0);
        assertEquals(110_000_000_000L, ns);
        // 드리프트: 녹음 100초가 실제 100.1초
        long s = 50_000_000_000L, e = s + 100_100_000_000L;
        long mid = TimeConv.audioToElapsedNs(52.0, 2.0, 102.0, s, e);
        assertEquals(s + 50_050_000_000L, mid);
        assertEquals(e, TimeConv.audioToElapsedNs(102.0, 2.0, 102.0, s, e));
    }

    @Test public void parseSeconds() {
        assertEquals(83.4, TimeConv.parseSeconds("83.4"), 1e-9);
        assertEquals(83.4, TimeConv.parseSeconds("1:23.4"), 1e-9);
        assertEquals(3723.5, TimeConv.parseSeconds("1:02:03.5"), 1e-9);
        assertTrue(Double.isNaN(TimeConv.parseSeconds("abc")));
        assertEquals("1:23.4", TimeConv.formatSeconds(83.4));
    }

    @Test public void splitRoleDefaults() {
        assertEquals("train", com.gilteuim.logger.core.SplitRole.defaultFor("inha_60th"));
        assertEquals("train", com.gilteuim.logger.core.SplitRole.defaultFor("inha_univ_stn"));
        assertEquals("test_external", com.gilteuim.logger.core.SplitRole.defaultFor("ganseok_stn"));
        assertEquals("train", com.gilteuim.logger.core.SplitRole.defaultFor("custom_7"));
        assertEquals("dev", com.gilteuim.logger.core.SplitRole.defaultFor("dev_home"));
        assertTrue(com.gilteuim.logger.core.SplitRole.isValid("val"));
        assertFalse(com.gilteuim.logger.core.SplitRole.isValid("x"));
        assertEquals("custom_7", com.gilteuim.logger.core.SplitRole.customCode(7));
    }

    @Test public void coverageReportsUnobservedTail() {
        StreamStats s = new StreamStats();
        long t = 1_000_000_000L;
        for (int i = 0; i < 101; i++) { s.add(t, t); t += 10_000_000L; } // 1s 동안 100Hz 후 침묵
        long winStart = 1_000_000_000L, winEnd = winStart + 900_000_000_000L; // 15분 창
        Coverage c = Coverage.of(s, winStart, winEnd);
        assertEquals(0, s.gapCount()); // StreamStats 만 보면 공백 0
        assertFalse(c.noSamples);
        assertTrue(c.tailGapMs > 898_000);
        assertEquals(1, c.gapsOver500InclEdges);
        assertTrue(c.coveragePct < 1.0);
        assertTrue(c.maxGapInclEdgesMs > 898_000);
    }

    @Test public void coverageNoSamplesIsFullGap() {
        Coverage c = Coverage.of(new StreamStats(), 0, 60_000_000_000L);
        assertTrue(c.noSamples);
        assertEquals(0.0, c.coveragePct, 1e-9);
        assertEquals(60_000.0, c.maxGapInclEdgesMs, 1e-6);
        assertEquals(1, c.gapsOver500InclEdges);
    }

    @Test public void coverageFullStreamIsClean() {
        StreamStats s = new StreamStats();
        long t = 0;
        for (int i = 0; i <= 600; i++) { s.add(t, t); t += 100_000_000L; }
        Coverage c = Coverage.of(s, 0, 60_000_000_000L);
        assertEquals(100.0, c.coveragePct, 1e-6);
        assertEquals(0, c.gapsOver500InclEdges);
    }

    @Test public void coverageExcludesInteriorSleep() {
        StreamStats s = new StreamStats();
        long t = 0;
        for (int i = 0; i <= 100; i++) { s.add(t, t); t += 10_000_000L; }       // 처음 1 s
        t = 899_000_000_000L;
        for (int i = 0; i <= 100; i++) { s.add(t, t); t += 10_000_000L; }       // 끝 1 s, 중간 14분 수면
        Coverage c = Coverage.of(s, 0, 900_000_000_000L);
        assertTrue("coverage=" + c.coveragePct, c.coveragePct < 1.0);            // 첫~끝 span 이면 ~100% 로 오판
        assertTrue(c.gapsOver500InclEdges >= 1);
        assertTrue(c.maxGapInclEdgesMs > 800_000);
    }

    @Test public void zipFailsAndDiscardsWhenRequiredFileMissing() throws Exception {
        java.io.File root = java.nio.file.Files.createTempDirectory("zipt").toFile();
        java.io.File a = new java.io.File(root, "s1"), b = new java.io.File(root, "s2");
        for (java.io.File d : new java.io.File[]{a, b}) {
            d.mkdirs();
            for (String n : new String[]{"session.json", "sensors.csv", "wifi.csv", "scans.csv", "events.csv"})
                java.nio.file.Files.write(new java.io.File(d, n).toPath(), "x\n".getBytes());
        }
        java.io.File out = new java.io.File(root, "out.zip");
        com.gilteuim.logger.collect.ZipExporter.zip(new java.io.File[]{a, b}, out);
        assertTrue(out.isFile());
        assertFalse(new java.io.File(root, "out.zip.part").exists());
        out.delete();
        assertTrue(new java.io.File(b, "events.csv").delete()); // 내보내기 중 세션이 지워진 상황
        try {
            com.gilteuim.logger.collect.ZipExporter.zip(new java.io.File[]{a, b}, out);
            fail("missing required file must fail");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("events.csv"));
        }
        assertFalse(out.exists());
        assertFalse(new java.io.File(root, "out.zip.part").exists());
    }

    @Test public void csvStatsFindsLatestScanTimeEvenWithTruncatedTail() throws Exception {
        java.io.File d = java.nio.file.Files.createTempDirectory("csvs").toFile();
        java.io.File scans = new java.io.File(d, "scans.csv");
        java.nio.file.Files.write(scans.toPath(), (Csv.SCANS_HEADER + "\n"
                + Csv.scanRow(1, 100, 600, "active", true, "ok")
                + Csv.scanRow(2, 900, -1, "active", false, "startscan_false")   // t_recv 빈 칸
                + "3,1200,13").getBytes());                                      // 잘린 마지막 행(t_recv 열 일부)
        long[] st = CsvStats.scan(scans, 1, 2);
        assertEquals(3, st[0]);
        assertEquals(1200, st[1]); // 가장 늦게 남은 요청 시각 (센서 마지막 flush 보다 늦을 수 있음)
        assertEquals(0, CsvStats.scan(new java.io.File(d, "missing.csv"), 1)[0]);
        assertEquals(1000, RecoverUtil.endNs(10, 500, 800, 1000)); // 스캔 시각이 최댓값이면 그 값이 종료 경계
    }

    @Test public void writeEventsReplacesAtomicallyAndKeepsHistory() throws Exception {
        java.io.File d = java.nio.file.Files.createTempDirectory("ev").toFile();
        com.gilteuim.logger.data.EventEntity e1 = new com.gilteuim.logger.data.EventEntity();
        e1.eventId = "a"; e1.sessionId = "s"; e1.revision = 1; e1.kind = "wait"; e1.tStartNs = 5; e1.tEndNs = 9;
        java.util.List<com.gilteuim.logger.data.EventEntity> l = new java.util.ArrayList<>();
        l.add(e1);
        com.gilteuim.logger.collect.SessionFiles.writeEvents(d, l);
        com.gilteuim.logger.data.EventEntity e2 = e1.copy();
        e2.revision = 2; e2.tStartNs = 6;
        l.add(e2);
        com.gilteuim.logger.collect.SessionFiles.writeEvents(d, l);   // 기존 파일 교체
        java.util.List<String> lines = java.nio.file.Files.readAllLines(new java.io.File(d, "events.csv").toPath());
        assertEquals(3, lines.size());                                  // 헤더 + revision 1,2 (원본 보존)
        assertFalse(new java.io.File(d, "events.csv.tmp").exists());
    }

    @Test public void eventBoundsNamesOffendingBoundary() {
        long s0 = 1_000_000_000_000L, e0 = s0 + 60_000_000_000L;
        assertNull(EventBounds.validate(s0 + 1_000_000_000L, s0 + 10_000_000_000L, s0, e0));
        assertTrue(EventBounds.validate(s0 - 1_000_000_000L, s0 + 5_000_000_000L, s0, e0).startsWith("시작 경계가 세션 시작"));
        assertTrue(EventBounds.validate(s0 + 5_000_000_000L, e0 + 2_000_000_000L, s0, e0).startsWith("끝 경계가 세션 종료"));
        assertTrue(EventBounds.validate(s0 + 20_000_000_000L, s0 + 10_000_000_000L, s0, e0).contains("앞"));
        assertNull(EventBounds.validate(s0, e0, s0, e0)); // 경계 포함
    }

    @Test public void recoverEndUsesLatestPersistedData() {
        long start = 100;
        assertEquals(100, RecoverUtil.endNs(start, 0, 0, 0));
        // 하트비트는 10 s 주기 → 8 s 지점에서 죽으면 하트비트=시작. 센서·이벤트가 더 늦다.
        assertEquals(8_000, RecoverUtil.endNs(start, start, 7_900, 8_000));
        assertEquals(9_000, RecoverUtil.endNs(start, 5_000, 7_900, 9_000));
    }

    @Test public void recoveredMetaHasAllRequiredKeysAndFlagsUnavailable() throws Exception {
        com.gilteuim.logger.data.SessionEntity s = new com.gilteuim.logger.data.SessionEntity();
        s.sessionId = "sid"; s.buildingId = 3; s.buildingCode = "inha_60th"; s.splitRole = "val";
        s.startWallMs = 1_780_000_000_000L; s.startElapsedNs = 1000; s.syncStartNs = 2000;
        org.json.JSONObject o = com.gilteuim.logger.collect.RecoveredMeta.build(s, 9_000);
        for (String k : new String[]{"schema_version", "session_id", "building_id", "start_floor", "start_lobby", "carry",
                "start_kst", "start_wall_ms", "start_elapsed_ns", "end_elapsed_ns", "device", "sensors",
                "wake_lock_used", "permissions", "end_status", "split_role"})
            assertTrue("missing " + k, o.has(k)); // tools/validate_session.py 의 SESSION_KEYS 와 동일
        assertEquals("inha_60th", o.getString("building_id"));
        assertEquals("val", o.getString("split_role"));
        assertEquals("aborted", o.getString("end_status"));
        assertEquals(9_000, o.getLong("end_elapsed_ns"));
        assertTrue(o.getBoolean("metadata_reconstructed"));
        assertTrue(o.getJSONArray("unavailable_fields").length() >= 4);
        assertTrue(o.isNull("wake_lock_used")); // 알 수 없는 값은 거짓으로 위장하지 않고 null
        // 사용자 지정 건물(코드 없음) 은 custom_<id>
        s.buildingCode = null; s.splitRole = null;
        org.json.JSONObject o2 = com.gilteuim.logger.collect.RecoveredMeta.build(s, 9_000);
        assertEquals("custom_3", o2.getString("building_id"));
        assertEquals("train", o2.getString("split_role"));
    }

    @Test public void oneUi() {
        assertEquals("5.1", OneUiVersion.fromSemPlatformInt(130100));
        assertEquals("8.5", OneUiVersion.fromSemPlatformInt(160500));
        assertNull(OneUiVersion.fromSemPlatformInt(0));
        assertEquals("6.1.1", OneUiVersion.fromProp("60101"));
        assertEquals("8.5", OneUiVersion.fromProp("80500"));
        assertNull(OneUiVersion.fromProp("x"));
    }

    @Test public void streamStats() {
        StreamStats s = new StreamStats();
        long t = 0;
        for (int i = 0; i < 1001; i++) { s.add(t, t + 2_000_000L); t += 10_000_000L; } // 100Hz, 10s
        assertEquals(100.0, s.effectiveHz(), 1e-6);
        assertEquals(10.0, s.intervalMedianMs(), 1e-9);
        assertEquals(2.0, s.latencyMedianMs(), 1e-9);
        assertEquals(0, s.gapCount());
        s.add(t + 800_000_000L, t + 800_000_000L); // 0.8s 공백
        assertEquals(1, s.gapCount());
        assertEquals(810.0, s.maxGapMs(), 1e-6);
    }

    @Test public void apIdStableAndCaseInsensitive() {
        ApIdHasher h = new ApIdHasher(new byte[]{1, 2, 3, 4});
        String a = h.hash("AA:BB:CC:DD:EE:FF");
        assertEquals(24, a.length());
        assertEquals(a, h.hash("aa:bb:cc:dd:ee:ff"));
        assertNotEquals(a, new ApIdHasher(new byte[]{9}).hash("aa:bb:cc:dd:ee:ff"));
        assertFalse(a.contains("aabb"));
    }

    static final class R implements EventRevisions.Rev {
        final String id; final int rev;
        R(String id, int rev) { this.id = id; this.rev = rev; }
        public String eventId() { return id; }
        public int revision() { return rev; }
    }

    @Test public void eventRevisions() {
        List<R> all = new ArrayList<>();
        all.add(new R("a", 1)); all.add(new R("b", 1)); all.add(new R("a", 2)); all.add(new R("a", 3));
        List<R> l = EventRevisions.latest(all);
        assertEquals(2, l.size());
        assertEquals(3, l.get(0).rev);
        assertEquals(4, EventRevisions.nextRevision(all, "a"));
        assertEquals(2, EventRevisions.nextRevision(all, "b"));
        assertEquals(1, EventRevisions.nextRevision(all, "zzz"));
        assertEquals(1_100_000_000L, EventRevisions.shiftNs(1_000_000_000L, 1));
        assertEquals(900_000_000L, EventRevisions.shiftNs(1_000_000_000L, -1));
    }
}
