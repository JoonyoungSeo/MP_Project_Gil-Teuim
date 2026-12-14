package com.gilteuim.logger.visit;

import com.gilteuim.logger.detect.engine.ModelSpec;
import com.gilteuim.logger.detect.engine.RealTimeDetector;

import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.gilteuim.logger.detect.engine.RealTimeDetector.*;
import static org.junit.Assert.*;

/** Exercise the two candidate paths used by DetectionService with synthetic 100 Hz samples. */
public class VisitPressureReplayTest {
    private static final long SECOND = 1_000_000_000L;

    @Test public void pressureRejectionDoesNotDropTheNextRideAtExit() throws Exception {
        Path dir = Path.of("src/debug/assets");
        if (!Files.isDirectory(dir)) dir = Path.of("app").resolve(dir);
        ModelSpec model = ModelSpec.fromJson(Files.readString(dir.resolve("model_export.json")),
                Files.readString(dir.resolve("decoder_config.json")));
        replay(model, 0.01, List.of());
        replay(model, 0.03, List.of("escalator"));
    }

    private static void replay(ModelSpec model, double initialSlope, List<String> expectedBeforeExit) {
        RealTimeDetector detector = new RealTimeDetector(model);
        long start = 100 * SECOND;
        detector.markSessionStart(start);
        List<String> completed = new ArrayList<>();
        int escalatorVotes = 0;
        for (int i = 0; i <= 4800; i++) {
            long t = start + i * 10_000_000L;
            double s = i / 100.0;
            float a = (float) (0.01 * Math.sin(s * 17));
            // Same motion throughout. After 24 s the steeper pressure ramp suggests an elevator.
            float hPa = (float) (1010 + initialSlope * Math.min(s, 24) + 0.3 * Math.max(0, s - 24));
            WindowResult window = detector.onSensorSample(SENSOR_ACC, t, t, a, a * 0.6f, 9.80665f + a, 0);
            detector.onSensorSample(SENSOR_GYR, t, t, a * 0.07f, a * 0.1f, 0, 0);
            detector.onSensorSample(SENSOR_MAG, t, t, 24 + a, 8 + a, 35, 0);
            detector.onSensorSample(SENSOR_GRV, t, t, 0, 0, 0, 1);
            detector.onSensorSample(SENSOR_PRS, t, t, hPa, 0, 0, 0);
            if (window == null) continue;
            if (s <= 24 && window.probs[2] >= 0.7) escalatorVotes++;
            if (window.finalizedCandidate != null) completed.add(window.finalizedCandidate.kind);
        }
        assertEquals(12, escalatorVotes);
        assertEquals(expectedBeforeExit, completed);
        long exit = start + 48 * SECOND;
        RideCandidate tail = detector.flush(exit);
        assertNotNull(tail);
        assertEquals("elevator", tail.kind);
        assertEquals(exit, tail.tEndNs);
        assertNull(detector.flush(exit));
    }
}
