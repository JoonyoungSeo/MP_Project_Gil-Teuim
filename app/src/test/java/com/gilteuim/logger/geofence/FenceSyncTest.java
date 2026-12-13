package com.gilteuim.logger.geofence;

import static com.gilteuim.logger.geofence.FenceSync.Result.*;
import static org.junit.Assert.*;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

public class FenceSyncTest {
    @Test public void failedOrCancelledAddAfterRemovalLeavesNoFences() {
        List<FenceSync.Result> results = new ArrayList<>();
        List<Consumer<Boolean>> callbacks = new ArrayList<>();
        FenceSync.replace(done -> done.accept(true), callbacks::add, results::add);
        assertTrue(results.isEmpty());
        callbacks.get(0).accept(false);
        assertEquals(List.of(ADD_FAILED), results);
    }

    @Test public void synchronousFailuresDistinguishRemovalFromReplacement() {
        List<FenceSync.Result> results = new ArrayList<>();
        FenceSync.replace(done -> { throw new SecurityException(); }, done -> fail(), results::add);
        FenceSync.replace(done -> done.accept(false), done -> fail(), results::add);
        FenceSync.replace(done -> done.accept(true), done -> { throw new SecurityException(); }, results::add);
        FenceSync.replace(done -> done.accept(true), done -> { throw new IllegalArgumentException(); }, results::add);
        assertEquals(List.of(REMOVE_FAILED, REMOVE_FAILED, ADD_FAILED, ADD_FAILED), results);
    }

    @Test public void retryWaitsForPriorAddAndIgnoresItsLateCompletion() {
        FenceSync queue = new FenceSync();
        List<FenceSync.Result> results = new ArrayList<>();
        List<Consumer<Boolean>> callbacks = new ArrayList<>();
        queue.enqueue(finished -> FenceSync.replace(done -> done.accept(true), callbacks::add, result -> {
            results.add(result);
            finished.run();
        }));
        queue.enqueue(finished -> FenceSync.replace(callbacks::add, done -> done.accept(true), result -> {
            results.add(result);
            finished.run();
        }));
        assertEquals(1, callbacks.size());
        callbacks.get(0).accept(false);
        assertEquals(List.of(ADD_FAILED), results);
        callbacks.get(1).accept(true);
        callbacks.get(0).accept(false);
        callbacks.get(1).accept(false);
        assertEquals(List.of(ADD_FAILED, SUCCESS), results);
    }
}
