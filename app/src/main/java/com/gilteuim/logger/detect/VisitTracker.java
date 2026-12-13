package com.gilteuim.logger.detect;

import android.content.Intent;

/** Optional application-level owner of station visits. All callbacks run on the main thread. */
public interface VisitTracker {
    void transition(long building, boolean entering, long elapsedNs);
    boolean currentRequest(Intent start);
    int begin(long building, Runnable requestExit);
    Intent sessionFinished(int visitId, boolean explicitStop);
    void reconcileMonitoring();
    void monitoringLost();
}
