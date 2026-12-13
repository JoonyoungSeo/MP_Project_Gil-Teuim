package com.gilteuim.logger;

import static com.gilteuim.logger.core.LabelTiming.SECOND;
import static org.junit.Assert.*;

import com.gilteuim.logger.collect.SessionFiles;
import com.gilteuim.logger.collect.ZipExporter;
import com.gilteuim.logger.core.EventRevisions;
import com.gilteuim.logger.core.LabelTiming;
import com.gilteuim.logger.data.EventEntity;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.zip.ZipFile;

public class LabelTimingTest {
    private static final long PRESS = 123_456_789_012L;
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void independentOffsetsAndDoubleTapGuard() {
        for (int delay = 0; delay <= 10; delay++) {
            for (int trim = 0; trim <= 10; trim++) {
                LabelTiming t = new LabelTiming(PRESS, delay, trim);
                assertEquals(delay != 0 || trim != 0, t.adjusted());
                assertEquals(PRESS + delay * SECOND, t.startNs);
                long first = PRESS + (delay + trim) * SECOND + 800_000_000L;
                assertFalse(t.canEnd(PRESS));
                assertFalse(t.canEnd(first - 1));
                assertThrows(IllegalStateException.class, () -> t.endNs(first - 1));
                assertTrue(t.canEnd(first));
                assertEquals(t.startNs + 800_000_000L, t.endNs(first));
                assertEquals(PRESS + (30 - trim) * SECOND, t.endNs(PRESS + 30 * SECOND));
            }
        }
    }

    @Test public void countdownRecomputedFromElapsedClockAfterBackground() {
        LabelTiming t = new LabelTiming(PRESS, 2, 4);
        assertEquals(2, t.secondsLeft(PRESS));
        assertEquals(1, t.secondsLeft(t.startNs - 1));
        assertEquals(5, t.secondsLeft(t.startNs));
        assertEquals(1, t.secondsLeft(PRESS + 6 * SECOND));
        assertEquals(0, t.secondsLeft(PRESS + 20 * SECOND));
        assertEquals(14 * SECOND, t.durationNs(PRESS + 20 * SECOND));
        assertThrows(IllegalArgumentException.class, () -> new LabelTiming(PRESS, -1, 0));
        assertThrows(IllegalArgumentException.class, () -> new LabelTiming(PRESS, 0, 11));
    }

    @Test public void editedAndDeletedRowsRetainOriginalAdjustedBoundsInZip() throws Exception {
        File dir = temp.newFolder("session");
        File zip = new File(temp.getRoot(), "out.zip");
        LabelTiming t = new LabelTiming(PRESS, 2, 4);
        EventEntity first = new EventEntity();
        first.eventId = "example";
        first.revision = 1;
        first.kind = "wait";
        first.tStartNs = t.startNs;
        first.tEndNs = t.endNs(PRESS + 20 * SECOND);
        EventEntity edit = first.copy();
        edit.revision++;
        edit.tStartNs = EventRevisions.shiftNs(edit.tStartNs, 1);
        List<EventEntity> history = List.of(first, edit, edit.tombstone(PRESS + 21 * SECOND));
        assertEquals("deleted", SessionFiles.latest(history).get(0).kind);
        SessionFiles.writeEvents(dir, history);
        for (String file : List.of("session.json", "sensors.csv", "wifi.csv", "scans.csv")) {
            Files.writeString(new File(dir, file).toPath(), "unchanged");
        }
        ZipExporter.zip(new File[]{dir}, zip);
        try (ZipFile z = new ZipFile(zip)) {
            assertEquals(5, z.size());
            String csv = new String(z.getInputStream(z.getEntry("session/events.csv")).readAllBytes());
            assertTrue(csv.contains("example,125456789012,139456789012,wait,"));
            assertTrue(csv.contains("example,125556789012,139456789012,wait,"));
            assertTrue(csv.contains("example,125556789012,139456789012,deleted,"));
            assertEquals("unchanged", new String(z.getInputStream(z.getEntry("session/sensors.csv")).readAllBytes()));
        }
    }
}
