package com.gilteuim.logger;

import com.gilteuim.logger.detect.engine.EventDecoder;
import com.gilteuim.logger.detect.engine.ModelSpec;
import com.gilteuim.logger.detect.engine.RealTimeDetector;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Locale;

import static org.junit.Assert.*;

public class AdaptiveRideTest {
    private static final long S = 1_000_000_000L;
    private static final long SHIFT = 725_201_447L;
    private static final double[] EV = {0.30, 0.70, 0};
    private static final double[] ES = {0.10, 0, 0.90};
    private static final double[] OFF = {0.31, 0.69, 0};

    private static String asset(String source, String file) throws Exception {
        File f = new File("src/" + source + "/assets/" + file + ".json");
        if (!f.isFile()) f = new File("app", f.getPath());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static String sha(String text) throws Exception {
        StringBuilder hex = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))) {
            hex.append(String.format(Locale.ROOT, "%02x", b & 255));
        }
        return hex.toString();
    }

    private static ModelSpec model() throws Exception {
        return ModelSpec.fromJson(asset("debug", "model_export"), asset("debug", "decoder_config"));
    }

    private static EventDecoder.DecodedEvent put(EventDecoder.StreamingDecoder d, int i, double[] p) {
        return d.onWindow(2*S*i, 2*S*(i+1), p);
    }

    @Test public void pairedAssetsAndLegacyModel() throws Exception {
        String json = asset("debug", "model_export");
        String cfg = asset("debug", "decoder_config");
        assertEquals("cc9fafffa5f2032a329ce9097e08c4e7d2fd63895f5120aff363a47bad478909", sha(json));
        assertEquals("883fd90fed5d239a10886c06858cb25b73ee794e32dd9f245b3c99545b1d2b09", sha(cfg));
        ModelSpec m = model();
        assertEquals(70, m.featureNames.length);
        assertEquals(2, m.schemaVersion);
        assertFalse(m.isDummyModel);
        assertTrue(m.decoding.requirePair);
        assertEquals(0.70, m.decoding.probThresholdElevator, 0);
        assertEquals(0.70, m.decoding.probThresholdEscalator, 0);
        assertEquals(12, m.decoding.minDurationS, 0);
        assertEquals(6, m.decoding.maxMergeGapS, 0);
        assertEquals(-4*S, m.decoding.startShiftNs);
        assertEquals(SHIFT, m.decoding.endShiftNs);
        String field = asset("main", "model_export");
        assertFalse(ModelSpec.fromJson(field).decoding.requirePair);
        assertThrows(JSONException.class, () -> ModelSpec.fromJson(json));
        assertThrows(JSONException.class, () -> ModelSpec.fromJson(field, cfg));
        assertThrows(JSONException.class, () -> ModelSpec.fromJson(json,
                new JSONObject(cfg).put("threshold", 0.5).toString()));
    }

    @Test public void bridgeSixSecondsAndIgnoreSingleOppositeVote() throws Exception {
        EventDecoder.StreamingDecoder d = new EventDecoder.StreamingDecoder(model().decoding);
        d.markSessionStart(0);
        double[][] stream = {OFF,OFF,OFF,EV,EV,OFF,ES,OFF,EV,EV};
        for (int i=0; i<stream.length; i++) {
            assertNull(put(d,i,stream[i]));
            if (i==3) assertEquals(-1L, d.pendingStartNs());
            if (i>=4) assertEquals(2*S, d.pendingStartNs());
        }
        EventDecoder.DecodedEvent e=d.flush(21*S);
        assertEquals("elevator",e.kind);
        assertEquals(2*S,e.tStartNs);
        assertEquals(20*S+SHIFT,e.tEndNs);
        assertEquals(4,e.nWindows);
        assertEquals(0.7,e.score,1e-12);
        assertNull(d.flush(21*S));
    }

    @Test public void shortRunFailsBeforeShiftAndLongGapBreaksRun() throws Exception {
        EventDecoder.StreamingDecoder d = new EventDecoder.StreamingDecoder(model().decoding);
        for(int i=0;i<5;i++) assertNull(put(d,i,ES));
        for(int i=5;i<9;i++) assertNull(put(d,i,OFF));
        for(int i=9;i<14;i++) assertNull(put(d,i,ES));
        assertNull(d.flush(30*S));
    }

    @Test public void oppositePairFinalizesOnceAndFlushClipsBothBounds() throws Exception {
        EventDecoder.StreamingDecoder d = new EventDecoder.StreamingDecoder(model().decoding);
        d.markSessionStart(S);
        for(int i=1;i<=6;i++) assertNull(put(d,i,EV));
        assertNull(put(d,7,ES));
        EventDecoder.DecodedEvent e=put(d,8,ES);
        assertEquals(S,e.tStartNs);
        assertEquals(14*S+SHIFT,e.tEndNs);
        assertEquals(6,e.nWindows);
        for(int i=9;i<=12;i++) assertNull(put(d,i,ES));
        EventDecoder.DecodedEvent tail=d.flush(26*S+17);
        assertEquals("escalator",tail.kind);
        assertEquals(10*S,tail.tStartNs);
        assertEquals(26*S+17,tail.tEndNs);
        assertNull(d.flush());
    }

    @Test public void detectorFlushUsesActualElapsedEnd() throws Exception {
        JSONObject json=new JSONObject(asset("debug","model_export"));
        for(int i=0;i<3;i++){
            json.getJSONArray("intercept").put(i,i==1 ? 20.0 : 0.0);
            for(int j=0;j<70;j++) json.getJSONArray("coef").getJSONArray(i).put(j,0.0);
        }
        RealTimeDetector det=new RealTimeDetector(ModelSpec.fromJson(json.toString(),asset("debug","decoder_config")));
        det.markSessionStart(S);
        for(int i=0;i<=1200;i++){
            long t=2*S+i*10_000_000L;
            det.onSensorSample(RealTimeDetector.SENSOR_ACC,t,t,0,0,9.8,0);
        }
        RealTimeDetector.RideCandidate ride=det.flush(14*S+500);
        assertNotNull(ride);
        assertEquals(S,ride.tStartNs);
        assertEquals(14*S+500,ride.tEndNs);
        assertEquals(6,ride.nWindows);
        assertNull(det.flush(15*S));
    }

    @Test public void phoneFloatsFollowTrainingCsvPrecision() throws Exception {
        RealTimeDetector phone = new RealTimeDetector(model());
        RealTimeDetector csv = new RealTimeDetector(model());
        for (int i = 0; i <= 800; i++) {
            long t = S + i * 10_000_000L;
            float pressure = 1012.3312f - i * 0.000573f;
            float acc = 9.87612f + (i % 7) * 0.133f;
            if (i % 10 == 0) {
                phone.onSensorSample(4, t, t, pressure, 0f, 0f, 0f);
                csv.onSensorSample(4, t, t, Double.parseDouble(Float.toString(pressure)), 0, 0, 0);
            }
            phone.onSensorSample(0, t, t, 0f, 0f, acc, 0f);
            csv.onSensorSample(0, t, t, 0, 0, Double.parseDouble(Float.toString(acc)), 0);
        }
        assertEquals(4, phone.windowsEvaluated());
        assertArrayEquals(csv.lastProbs(), phone.lastProbs(), 1e-12);
    }
}
