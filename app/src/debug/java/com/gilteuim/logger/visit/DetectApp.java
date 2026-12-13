package com.gilteuim.logger.visit;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.location.LocationManager;
import android.os.SystemClock;
import android.provider.Settings;

import androidx.core.content.ContextCompat;

import com.gilteuim.logger.App;
import com.gilteuim.logger.collect.AppState;
import com.gilteuim.logger.collect.Prefs;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.detect.DetectionService;
import com.gilteuim.logger.detect.RideNotifier;
import com.gilteuim.logger.detect.VisitTracker;
import com.gilteuim.logger.diag.DiagState;
import com.gilteuim.logger.geofence.GeofenceManager;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;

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
        if (GeofenceManager.canMonitor(this)) reconcileMonitoring();
        else GeofenceManager.monitoringLost(this);
        ContextCompat.registerReceiver(this, new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (GeofenceManager.canMonitor(DetectApp.this)) {
                    GeofenceManager.syncIfChanged(DetectApp.this, null);
                } else {
                    GeofenceManager.monitoringLost(DetectApp.this);
                }
            }
        }, new IntentFilter(LocationManager.MODE_CHANGED_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    @Override public void reconcileMonitoring() {
        // Read the latest configuration here, not a possibly stale snapshot from an I/O thread.
        Set<Long> monitored = new HashSet<>();
        if (GeofenceManager.canMonitor(this)) {
            String registered = Prefs.sp(this).getString(Prefs.K_GEOFENCE_SIG, "");
            for (BuildingEntity place : AppDatabase.get(this).dao().geofencedBuildings()) {
                // A replacement can trigger ENTER for the new circle, but never EXIT for the old one.
                if (GeofenceManager.isValidCoordinates(place.latitude, place.longitude)
                        && !GeofenceManager.regionReplaced(registered, place)) monitored.add(place.id);
            }
        }
        retireUnmonitored(monitored);
    }

    @Override public void monitoringLost() {
        // Configured stations are still enabled for retry, but none can deliver EXIT.
        retireUnmonitored(Set.of());
    }

    private void retireUnmonitored(Set<Long> monitored) {
        for (VisitStore.OpenVisit visit : store.retireUnmonitored(monitored, SystemClock.elapsedRealtimeNanos())) {
            endVisit(visit.building(), visit.id());
        }
    }

    private void endVisit(long building, int id) {
        waiting.remove(building);
        if (id == running) requestExit.run();
        else complete(id);
    }

    @Override public void transition(long building, boolean entering, long elapsedNs) {
        if (!GeofenceManager.canMonitor(this)) {
            GeofenceManager.monitoringLost(this);
            return;
        }
        BuildingEntity place = AppDatabase.get(this).dao().building(building);
        if (entering && (place == null || !place.geofenceEnabled)) return;
        int id = store.transition(building, entering, elapsedNs);
        if (id == 0) return;
        if (!entering) {
            endVisit(building, id);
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

    @Override public Intent sessionFinished(int id, boolean explicitStop) {
        if (id != running) return null;
        running = 0;
        requestExit = null;
        // Idle timeout / user stop ends recording, not the automatic visit.
        if (!store.automatic(id)) store.close(id);
        if (store.closing(id)) complete(id);
        Map.Entry<Long, Integer> next = nextWaiting(waiting, explicitStop,
                AppState.collecting || DiagState.running, (building, queuedVisit) -> {
                    BuildingEntity place = AppDatabase.get(this).dao().building(building);
                    return place != null && place.geofenceEnabled && store.openId(building) == queuedVisit;
                });
        return next == null ? null : startIntent(next.getKey(), next.getValue());
    }

    static Map.Entry<Long, Integer> nextWaiting(Map<Long, Integer> queue, boolean explicitStop,
            boolean busy, BiPredicate<Long, Integer> eligible) {
        if (explicitStop) queue.clear();
        if (busy || queue.isEmpty()) return null;
        var it = queue.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Long, Integer> next = it.next();
            long building = next.getKey();
            int id = next.getValue();
            it.remove();
            if (eligible.test(building, id)) return Map.entry(building, id);
        }
        return null;
    }

    private void complete(int id) {
        if (!store.closing(id)) return;
        VisitNotice.post(this, id);
        store.done(id);
    }
}
