package com.asdasfa.jbs2bg.workbench;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Minimal {@link java.util.concurrent.ExecutorService} that runs submitted work inline on the calling thread for
 * deterministic reentrancy tests in {@code com.asdasfa.jbs2bg.workbench}.
 */
final class InlineExecutorService extends AbstractExecutorService {
    private boolean shutdown;

    /** Marks the inline executor unavailable for later submissions. */
    @Override
    public void shutdown() {
        shutdown = true;
    }

    /** Marks shutdown and reports that no queued tasks exist. */
    @Override
    public List<Runnable> shutdownNow() {
        shutdown = true;
        return List.of();
    }

    /** @return whether shutdown was requested */
    @Override
    public boolean isShutdown() {
        return shutdown;
    }

    /** @return whether the inline executor has terminated */
    @Override
    public boolean isTerminated() {
        return shutdown;
    }

    /** Inline execution never needs to wait for termination. */
    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) {
        Objects.requireNonNull(unit, "unit");
        return shutdown;
    }

    /** Executes one accepted task before returning to its submitter. */
    @Override
    public void execute(Runnable command) {
        if (shutdown)
            throw new RejectedExecutionException("inline executor is shut down");
        Objects.requireNonNull(command, "command").run();
    }
}
