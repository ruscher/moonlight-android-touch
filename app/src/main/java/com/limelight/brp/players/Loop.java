package com.limelight.brp.players;

import com.limelight.LimeLog;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * The one thread that owns the players' session. Connections report to it, timers
 * run on it, and whatever the session keeps in memory is only touched by it.
 */
final class Loop implements Schedule {
    private final ScheduledThreadPoolExecutor executor;
    private volatile Thread thread;

    Loop() {
        executor = new ScheduledThreadPoolExecutor(1, work -> {
            thread = new Thread(work, "Players");
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        // Something may still arrive from a connection that is closing.
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.DiscardPolicy());
    }

    void post(Runnable work) {
        executor.execute(guarded(work));
    }

    @Override
    public Timer later(double seconds, Runnable work) {
        ScheduledFuture<?> timer = executor.schedule(guarded(work), (long) (seconds * 1000), TimeUnit.MILLISECONDS);
        return () -> timer.cancel(false);
    }

    /** One failed piece of work must not end the session, but it must not go unnoticed either. */
    private static Runnable guarded(Runnable work) {
        return () -> {
            try {
                work.run();
            } catch (RuntimeException e) {
                LimeLog.severe("Players: " + e);
                e.printStackTrace();
            }
        };
    }

    void close() {
        executor.shutdown();
    }

    boolean isHere() {
        return Thread.currentThread() == thread;
    }
}
