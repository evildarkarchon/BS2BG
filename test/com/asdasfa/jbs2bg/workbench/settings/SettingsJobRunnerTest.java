package com.asdasfa.jbs2bg.workbench.settings;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.asdasfa.jbs2bg.data.Settings;
import com.asdasfa.jbs2bg.data.SettingsLockHolderProbe;
import com.asdasfa.jbs2bg.storage.TransactionalDirectoryPublisher;
import com.asdasfa.jbs2bg.testing.ManualExecutor;
import com.asdasfa.jbs2bg.workbench.WorkbenchTestEnvironment;
import com.asdasfa.jbs2bg.workbench.jobs.JobCoordinator;

/**
 * Verifies the windowless Settings job runner through its submission seam: it admits Settings effects to the shared
 * coordinator, runs their I/O against one explicit Settings store, and settles the feature on completion.
 */
class SettingsJobRunnerTest {

    @TempDir
    Path temporaryDirectory;

    /** Creates a deterministic coordinator whose callbacks publish inline in worker order. */
    private static JobCoordinator coordinator(ManualExecutor worker) {
        return new JobCoordinator(worker, Runnable::run,
                Clock.fixed(Instant.parse("2026-09-01T20:00:00Z"), ZoneOffset.UTC),
                (delay, action) -> () -> {
                    // The test observes prompt cancellation before prolonged feedback is relevant.
                }, failure -> {
            throw new AssertionError("Unexpected callback failure", failure);
        });
    }

    /** Reload cancellation while another process owns the lock keeps the Settings draft and feedback unchanged. */
    @Test
    void settingsReloadCanBeCancelledWhileWaitingForTheDirectoryLock() throws Exception {
        WorkbenchTestEnvironment fixture = WorkbenchTestEnvironment.initialized(temporaryDirectory);
        assertTrue(fixture.startup().isSuccessful());
        byte[] standardBefore = Files.readAllBytes(temporaryDirectory.resolve("settings.json"));
        byte[] uunpBefore = Files.readAllBytes(temporaryDirectory.resolve("settings_UUNP.json"));
        Path ready = temporaryDirectory.resolve("holder.ready");
        Path release = temporaryDirectory.resolve("holder.release");
        String javaName = System.getProperty("os.name", "").startsWith("Windows") ? "java.exe" : "java";
        String javaExecutable = Path.of(System.getProperty("java.home"), "bin", javaName).toString();
        String testClassPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Process holder = new ProcessBuilder(javaExecutable, "-cp", testClassPath,
                SettingsLockHolderProbe.class.getName(), temporaryDirectory.toString(),
                ready.toString(), release.toString()).redirectErrorStream(true).start();
        Thread reloadWorker = null;
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!Files.exists(ready) && System.nanoTime() < deadline)
                Thread.sleep(10);
            assertTrue(Files.exists(ready), "child process did not acquire the Settings lock");
            ManualExecutor worker = new ManualExecutor();
            JobCoordinator jobs = coordinator(worker);
            SettingsFeature feature = new SettingsFeature(fixture.settings(), fixture.startup());
            assertTrue(feature.dispatch(new SettingsFeature.EditEntry(
                    "Waist", "Waist", Optional.of("0"), Optional.of("1"), Optional.of("2"), false)).accepted());
            SettingsFeature.ReloadConfirmationEffect confirmation = assertInstanceOf(
                    SettingsFeature.ReloadConfirmationEffect.class,
                    feature.dispatch(new SettingsFeature.Reload()).effect().orElseThrow());
            SettingsFeature.ReloadEffect effect = assertInstanceOf(SettingsFeature.ReloadEffect.class,
                    feature.respondReload(confirmation.token(), SettingsFeature.ReloadDecision.DISCARD)
                            .effect().orElseThrow());
            AtomicReference<SettingsFeature.Frame> settledFrame = new AtomicReference<>();
            SettingsJobRunner runner = new SettingsJobRunner(feature, fixture.settings(), jobs);
            runner.observe(settlement -> settledFrame.set(settlement.update().frame()));
            assertTrue(runner.submit(effect));
            reloadWorker = worker.runNextAsync();
            long workerDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            boolean waitingForLock = false;
            while (!waitingForLock && reloadWorker.isAlive() && System.nanoTime() < workerDeadline) {
                for (StackTraceElement frame : reloadWorker.getStackTrace()) {
                    if (frame.getClassName().equals(TransactionalDirectoryPublisher.class.getName())
                            && frame.getMethodName().equals("acquire")) {
                        waitingForLock = true;
                        break;
                    }
                }
                if (!waitingForLock)
                    Thread.sleep(10);
            }
            assertTrue(waitingForLock, "Reload worker did not reach the blocking directory lock");

            AtomicReference<JobCoordinator.CancelResponse> cancelResponse = new AtomicReference<>();
            Thread canceller = new Thread(() -> cancelResponse.set(jobs.requestCancel()),
                    "settings-reload-canceller");
            canceller.start();
            canceller.join(TimeUnit.SECONDS.toMillis(2));
            boolean promptCancellation = !canceller.isAlive();
            if (!promptCancellation) {
                // Release the child lock so an interrupted Windows file-lock call cannot strand the test process.
                Files.writeString(release, "release");
                canceller.join(TimeUnit.SECONDS.toMillis(5));
            }
            assertTrue(promptCancellation, "requestCancel blocked while another process held the Settings lock");
            assertEquals(JobCoordinator.CancelResponse.ACCEPTED, cancelResponse.get());
            reloadWorker.join(TimeUnit.SECONDS.toMillis(5));
            assertFalse(reloadWorker.isAlive(), "cancelled Reload remained blocked on the directory lock");
            assertTrue(holder.isAlive(), "Reload only cancelled after the other process released its lock");
            assertEquals(JobCoordinator.Lifecycle.CANCELLED,
                    jobs.frame().attempt().orElseThrow().lifecycle());
            SettingsFeature.Frame frame = settledFrame.get();
            assertNotNull(frame);
            assertTrue(frame.dirty());
            assertEquals("2.0", frame.editor().orElseThrow().multiplier());
            assertTrue(frame.notices().stream().noneMatch(notice ->
                    notice.code().equals("SETTINGS_LOCK_FAILED")));
            assertArrayEquals(standardBefore, Files.readAllBytes(temporaryDirectory.resolve("settings.json")));
            assertArrayEquals(uunpBefore, Files.readAllBytes(temporaryDirectory.resolve("settings_UUNP.json")));
        } finally {
            if (reloadWorker != null && reloadWorker.isAlive()) {
                reloadWorker.interrupt();
                reloadWorker.join(TimeUnit.SECONDS.toMillis(5));
            }
            Files.writeString(release, "release");
            if (!holder.waitFor(10, TimeUnit.SECONDS)) {
                holder.destroyForcibly();
                holder.waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    /**
     * An explicit retry of a failed Save recaptures the current draft under a fresh effect token, tells registered
     * observers which effect replaced which (the close coordinator moves a pending close onto it), and persists to
     * the runner's store.
     */
    @Test
    void retryOfAFailedSaveRecapturesTheDraftAndReportsTheReplacement() throws Exception {
        Path directory = Files.createDirectories(temporaryDirectory.resolve("settings"));
        WorkbenchTestEnvironment fixture = WorkbenchTestEnvironment.initialized(directory);
        assertTrue(fixture.startup().isSuccessful());
        Settings store = fixture.settings();
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        SettingsFeature feature = new SettingsFeature(store, fixture.startup());
        List<SettingsFeature.Effect> recaptured = new ArrayList<>();
        List<SettingsJobRunner.Settlement> completed = new ArrayList<>();
        SettingsJobRunner runner = new SettingsJobRunner(feature, store, jobs);
        runner.observe(new SettingsJobRunner.Observer() {
            @Override
            public void completed(SettingsJobRunner.Settlement settlement) {
                completed.add(settlement);
            }

            @Override
            public void recaptured(SettingsFeature.Effect previous, SettingsFeature.Effect replacement) {
                recaptured.add(previous);
                recaptured.add(replacement);
            }
        });
        assertTrue(feature.dispatch(new SettingsFeature.EditEntry(
                "Waist", "Waist", Optional.of("0"), Optional.of("1"), Optional.of("2"), false)).accepted());
        SettingsFeature.SaveEffect save = assertInstanceOf(SettingsFeature.SaveEffect.class,
                feature.dispatch(new SettingsFeature.Save()).effect().orElseThrow());
        assertTrue(runner.submit(save));
        Files.deleteIfExists(directory.resolve("settings.json"));
        Files.deleteIfExists(directory.resolve("settings_UUNP.json"));
        Files.deleteIfExists(directory.resolve(".bs2bg-settings.lock"));
        Files.delete(directory);

        worker.runNextAsync().join();
        JobCoordinator.Attempt failed = jobs.frame().attempt().orElseThrow();
        assertEquals(SettingsJobRunner.SAVE_OPERATION, failed.operation().name());
        assertEquals(JobCoordinator.Lifecycle.FAILED, failed.lifecycle());
        assertEquals(failed.id(), completed.getLast().attemptId());
        assertEquals(JobCoordinator.Lifecycle.FAILED, completed.getLast().lifecycle());
        assertTrue(jobs.isRetryAvailable(failed.id()));
        assertTrue(recaptured.isEmpty());

        Files.createDirectories(directory);
        assertTrue(jobs.retry(failed.id()).admitted());
        assertEquals(2, recaptured.size());
        assertEquals(save, recaptured.get(0));
        SettingsFeature.SaveEffect replacement = assertInstanceOf(SettingsFeature.SaveEffect.class,
                recaptured.get(1));
        assertNotEquals(save.token(), replacement.token());
        worker.runNextAsync().join();

        JobCoordinator.Attempt retried = jobs.frame().attempt().orElseThrow();
        assertEquals(JobCoordinator.Lifecycle.COMPLETED, retried.lifecycle());
        assertEquals(retried.id(), completed.getLast().attemptId());
        assertEquals(JobCoordinator.Lifecycle.COMPLETED, completed.getLast().lifecycle());
        assertEquals(SettingsFeature.OutcomeKind.SAVED, completed.getLast().update().frame().outcome());
        assertEquals(2f, store.snapshot().standard().multiplier("Waist"));
    }

    /** Observers run in registration order and detached subscriptions stop receiving events, even mid-dispatch. */
    @Test
    void observersRunInRegistrationOrderAndRespectDetachment() throws Exception {
        Path directory = Files.createDirectories(temporaryDirectory.resolve("observers"));
        WorkbenchTestEnvironment fixture = WorkbenchTestEnvironment.initialized(directory);
        assertTrue(fixture.startup().isSuccessful());
        Settings store = fixture.settings();
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = coordinator(worker);
        SettingsFeature feature = new SettingsFeature(store, fixture.startup());
        SettingsJobRunner runner = new SettingsJobRunner(feature, store, jobs);
        List<String> events = new ArrayList<>();
        AtomicReference<SettingsJobRunner.Subscription> secondSubscription = new AtomicReference<>();
        SettingsJobRunner.Subscription firstSubscription = runner.observe(settlement -> {
            events.add("first:" + settlement.update().frame().outcome());
            secondSubscription.get().close();
        });
        secondSubscription.set(runner.observe(settlement ->
                events.add("second:" + settlement.update().frame().outcome())));
        SettingsJobRunner.Subscription thirdSubscription = runner.observe(settlement ->
                events.add("third:" + settlement.update().frame().outcome()));

        assertTrue(feature.dispatch(new SettingsFeature.EditEntry(
                "Waist", "Waist", Optional.of("0"), Optional.of("1"), Optional.of("2"), false)).accepted());
        SettingsFeature.SaveEffect firstSave = assertInstanceOf(SettingsFeature.SaveEffect.class,
                feature.dispatch(new SettingsFeature.Save()).effect().orElseThrow());
        assertTrue(runner.submit(firstSave));
        worker.runNextAsync().join();

        assertEquals(List.of("first:SAVED", "third:SAVED"), events);

        // Closing again is idempotent, and detaching the first observer leaves only the third active.
        secondSubscription.get().close();
        firstSubscription.close();
        firstSubscription.close();
        events.clear();
        assertTrue(feature.dispatch(new SettingsFeature.EditEntry(
                "Waist", "Waist", Optional.of("0"), Optional.of("1"), Optional.of("3"), false)).accepted());
        SettingsFeature.SaveEffect secondSave = assertInstanceOf(SettingsFeature.SaveEffect.class,
                feature.dispatch(new SettingsFeature.Save()).effect().orElseThrow());
        assertTrue(runner.submit(secondSave));
        worker.runNextAsync().join();

        assertEquals(List.of("third:SAVED"), events);
        thirdSubscription.close();
    }

    /**
     * A dirty Reload answered Save chains its follow-up Reload internally AFTER notifying observers of the Save
     * settlement, preserving chronological order even under inline worker and publication execution.
     */
    @Test
    void dirtyReloadChainsFollowUpReloadInternallyAfterObserverNotification() throws Exception {
        Path directory = Files.createDirectories(temporaryDirectory.resolve("chained-reload"));
        WorkbenchTestEnvironment fixture = WorkbenchTestEnvironment.initialized(directory);
        assertTrue(fixture.startup().isSuccessful());
        Settings store = fixture.settings();
        JobCoordinator jobs = new JobCoordinator(new InlineExecutorService(), Runnable::run,
                Clock.fixed(Instant.parse("2026-09-01T20:00:00Z"), ZoneOffset.UTC),
                (delay, action) -> () -> {
                    // Inline completion settles immediately without prolonged cancellation.
                }, failure -> {
            throw new AssertionError("Unexpected callback failure", failure);
        });
        SettingsFeature feature = new SettingsFeature(store, fixture.startup());
        SettingsJobRunner runner = new SettingsJobRunner(feature, store, jobs);
        List<String> settlements = new ArrayList<>();
        runner.observe(settlement -> settlements.add(
                settlement.effect().getClass().getSimpleName() + ":" + settlement.update().frame().outcome()));

        assertTrue(feature.dispatch(new SettingsFeature.EditEntry(
                "Waist", "Waist", Optional.of("0"), Optional.of("1"), Optional.of("2"), false)).accepted());
        SettingsFeature.ReloadConfirmationEffect confirmation = assertInstanceOf(
                SettingsFeature.ReloadConfirmationEffect.class,
                feature.dispatch(new SettingsFeature.Reload()).effect().orElseThrow());
        SettingsFeature.SaveEffect save = assertInstanceOf(SettingsFeature.SaveEffect.class,
                feature.respondReload(confirmation.token(), SettingsFeature.ReloadDecision.SAVE)
                        .effect().orElseThrow());

        assertTrue(runner.submit(save));

        assertEquals(List.of("SaveEffect:SAVED", "ReloadEffect:RELOADED"), settlements);
        assertFalse(feature.frame().dirty());
        assertEquals(2f, store.snapshot().standard().multiplier("Waist"));
    }

    /** Minimal inline ExecutorService for deterministic chronological-ordering tests. */
    private static final class InlineExecutorService extends AbstractExecutorService {
        private boolean shutdown;

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return shutdown;
        }

        @Override
        public void execute(Runnable command) {
            command.run();
        }
    }
}
