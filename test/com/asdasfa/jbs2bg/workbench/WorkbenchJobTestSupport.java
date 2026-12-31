package com.asdasfa.jbs2bg.workbench;

import java.time.Clock;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;

import com.asdasfa.jbs2bg.testing.ManualExecutor;
import com.asdasfa.jbs2bg.workbench.jobs.JobCoordinator;

/**
 * Deterministic {@link JobCoordinator} and {@link ManualExecutor} helpers shared by coordinator tests in
 * {@code com.asdasfa.jbs2bg.workbench}.
 */
final class WorkbenchJobTestSupport {

    private WorkbenchJobTestSupport() {
    }

    /**
     * Creates a deterministic coordinator with no-op prolonged-cancellation scheduling and fail-fast callback failure
     * reporting.
     *
     * @param worker      worker executor (manual or inline)
     * @param publication serialized publication executor
     * @param clock       clock supplying deterministic attempt timestamps
     * @return configured coordinator
     */
    static JobCoordinator deterministicJobs(ExecutorService worker, Executor publication, Clock clock) {
        return new JobCoordinator(
                Objects.requireNonNull(worker, "worker"),
                Objects.requireNonNull(publication, "publication"),
                Objects.requireNonNull(clock, "clock"),
                (delay, action) -> () -> {
                    // Deterministic coordinator tests settle before prolonged-cancellation timers fire.
                },
                failure -> {
                    throw new AssertionError("Unexpected callback failure", failure);
                });
    }

    /**
     * Creates a deterministic coordinator with inline worker execution and inline serialized publication.
     *
     * @param clock clock supplying deterministic attempt timestamps
     * @return configured inline coordinator
     */
    static JobCoordinator inlineJobs(Clock clock) {
        return deterministicJobs(new InlineExecutorService(), Runnable::run, clock);
    }

    /**
     * Runs every currently queued action on {@code executor} until its FIFO queue is empty.
     *
     * @param executor manual executor to drain
     */
    static void drain(ManualExecutor executor) {
        Objects.requireNonNull(executor, "executor");
        while (true) {
            try {
                executor.runNext();
            } catch (NoSuchElementException empty) {
                return;
            }
        }
    }
}
