
package com.quizbattle.gateway;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

final class SerialExecutor implements Executor {

    private final Executor executor;
    private final Runnable rejectionHandler;
    private final Queue<Runnable> tasks = new ArrayDeque<>();

    private Runnable active;
    private boolean failed;

    SerialExecutor(
            Executor executor,
            Runnable rejectionHandler) {

        this.executor = Objects.requireNonNull(
                executor, "executor"
        );

        this.rejectionHandler = Objects.requireNonNull(
                rejectionHandler, "rejectionHandler"
        );
    }

    @Override
    public synchronized void execute(Runnable command) {
        Objects.requireNonNull(command, "command");

        if (failed) {
            return;
        }

        tasks.offer(() -> {
            try {
                command.run();
            } finally {
                scheduleNext();
            }
        });

        if (active == null) {
            scheduleNext();
        }
    }

    private synchronized void scheduleNext() {
        if (failed) {
            return;
        }

        active = tasks.poll();

        if (active == null) {
            return;
        }

        try {
            executor.execute(active);

        } catch (RejectedExecutionException exception) {
            failed = true;
            active = null;
            tasks.clear();

            // Never execute game callbacks on the selector thread.
            rejectionHandler.run();
        }
    }
}
