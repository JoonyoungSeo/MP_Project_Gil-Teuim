package com.gilteuim.logger.visit;

import android.content.Intent;
import android.os.SystemClock;
import android.provider.Settings;

import com.gilteuim.logger.App;
import com.gilteuim.logger.collect.AppState;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.detect.DetectionService;
import com.gilteuim.logger.detect.RideNotifier;
import com.gilteuim.logger.detect.VisitTracker;
import com.gilteuim.logger.diag.DiagState;
import com.gilteuim.logger.geofence.GeofenceManager;

import java.util.LinkedHashMap;
import java.util.Map;

/** Serializes transitions with service lifecycle callbacks, including EXIT with no running service. */
public final class DetectApp extends App implements VisitTracker {
    private static final String VISIT = "station_visit";
    private final Map<Long, Integer> waiting = new LinkedHashMap<>();
    private int running;
    private Runnable requestExit;
    private VisitStore store;

    @Override public void onCreate() {
        super.onCreate();
        store = new VisitStore(AppDatabase.get(this),
                Settings.Global.getInt(getContentResolver(), Settings.Global.BOOT_COUNT, -1));
        for (int id : store.interrupted()) {
            store.close(id);
            complete(id);
        }
    }

    @Override public void transition(long building, boolean entering, long elapsedNs) {
        BuildingEntity place = AppDatabase.get(this).dao().building(building);
        if (entering && (place == null || !place.geofenceEnabled)) return;
        int id = store.transition(building, entering, elapsedNs);
        if (id == 0) return;
        if (!entering) {
            waiting.remove(building);
            if (id == running) requestExit.run();
            else complete(id);
            return;
        }
        if (id == running || AppState.collecting || DiagState.running) return;
        if (running != 0) {
            waiting.put(building, id);
            return;
        }
        if (GeofenceManager.hasGeofencePermissions(this)) {
            try {
                startForegroundService(startIntent(building, id));
                return;
            } catch (RuntimeException refused) {
                // Background starts can be denied independently of the location permission.
            }
        }
        RideNotifier.showGeofenceStartPrompt(this, place);
    }

    private Intent startIntent(long building, int id) {
        return new Intent(this, DetectionService.class).setAction(DetectionService.ACTION_START)
                .putExtra(DetectionService.EXTRA_BUILDING_ID, building)
                .putExtra(DetectionService.EXTRA_TRIGGER, "geofence")
                .putExtra(VISIT, id);
    }

    @Override public boolean currentRequest(Intent start) {
        long building = start.getLongExtra(DetectionService.EXTRA_BUILDING_ID, -1);
        if ("geofence_prompt".equals(start.getStringExtra(DetectionService.EXTRA_TRIGGER))) {
            return store.openId(building) != 0;
        }
        if (!"geofence".equals(start.getStringExtra(DetectionService.EXTRA_TRIGGER))) return true;
        int id = start.getIntExtra(VISIT, 0);
        if (id == 0 || id != store.openId(building)) return false;
        if (running != 0 && running != id) waiting.put(building, id);
        return running == 0;
    }

    @Override public int begin(long building, Runnable exit) {
        running = store.start(building, SystemClock.elapsedRealtimeNanos());
        requestExit = exit;
        waiting.remove(building);
        return running;
    }

    @Override public Intent sessionFinished(int id) {
        if (id != running) return null;
        running = 0;
        requestExit = null;
        // Idle timeout / user stop ends recording, not the automatic visit.
        if (!store.automatic(id)) store.close(id);
        if (store.closing(id)) complete(id);
        if (AppState.collecting || DiagState.running) return null;
        var it = waiting.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Long, Integer> next = it.next();
            it.remove();
            long building = next.getKey();
            BuildingEntity place = AppDatabase.get(this).dao().building(building);
            if (place != null && place.geofenceEnabled && store.openId(building) == next.getValue())
                return startIntent(building, next.getValue());
        }
        return null;
    }

    private void complete(int id) {
        if (!store.closing(id)) return;
        VisitNotice.post(this, id);
        store.done(id);
    }
}
