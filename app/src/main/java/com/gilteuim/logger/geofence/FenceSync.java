package com.gilteuim.logger.geofence;

import java.util.ArrayDeque;
import java.util.function.Consumer;

/** Main-thread queue. A later removal must not race an earlier registration callback. */
final class FenceSync {
    private final ArrayDeque<Consumer<Runnable>> jobs = new ArrayDeque<>();

    void enqueue(Consumer<Runnable> job) {
        jobs.add(job);
        if (jobs.size() == 1) startNext();
    }

    private void startNext() {
        Consumer<Runnable> job = jobs.peek();
        if (job == null) return;
        job.accept(() -> {
            if (jobs.peek() != job) return;
            jobs.remove();
            startNext();
        });
    }

    enum Result { REMOVE_FAILED, ADD_FAILED, SUCCESS }

    /** Only successful removal followed by failed replacement proves the registered set is empty. */
    static void replace(Consumer<Consumer<Boolean>> remove, Consumer<Consumer<Boolean>> add,
                        Consumer<Result> result) {
        runStep(remove, removed -> {
            if (!removed) result.accept(Result.REMOVE_FAILED);
            else runStep(add, added -> result.accept(added ? Result.SUCCESS : Result.ADD_FAILED));
        });
    }

    private static void runStep(Consumer<Consumer<Boolean>> step, Consumer<Boolean> next) {
        // Play services can throw synchronously (for example after permission revocation)
        // or deliver an unsuccessful/cancelled Task later. Complete each step only once.
        Consumer<Boolean> once = new Consumer<>() {
            private boolean finished;
            @Override public void accept(Boolean success) {
                if (finished) return;
                finished = true;
                next.accept(success);
            }
        };
        try {
            step.accept(once);
        } catch (RuntimeException failure) {
            once.accept(false);
        }
    }
}
