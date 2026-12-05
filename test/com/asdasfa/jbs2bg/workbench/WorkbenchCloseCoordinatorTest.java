package com.asdasfa.jbs2bg.workbench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.asdasfa.jbs2bg.data.Settings;
import com.asdasfa.jbs2bg.project.SliderPresetEdits;
import com.asdasfa.jbs2bg.testing.ManualExecutor;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeedback.DialogAction;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeedback.DialogSpec;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeedback.Disposition;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeedback.Notification;
import com.asdasfa.jbs2bg.workbench.WorkbenchNavigation.Area;
import com.asdasfa.jbs2bg.workbench.WorkbenchNavigation.FocusTarget;
import com.asdasfa.jbs2bg.workbench.WorkbenchNavigation.Landmark;
import com.asdasfa.jbs2bg.workbench.jobs.JobCoordinator;
import com.asdasfa.jbs2bg.workbench.settings.SettingsFeature;
import com.asdasfa.jbs2bg.workbench.settings.SettingsJobRunner;

/**
 * JavaFX-free verification of {@link WorkbenchCloseCoordinator} over real {@link WorkbenchProjectFlow},
 * {@link SettingsFeature}, {@link SettingsJobRunner}, {@link Settings}, and {@link JobCoordinator} collaborators
 * behind a scripted {@link WorkbenchCloseCoordinator.Host} adapter.
 */
final class WorkbenchCloseCoordinatorTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-09-01T20:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path temporaryDirectory;

    /** Creates a deterministic manual-lane coordinator. */
    private static JobCoordinator manualJobs(ManualExecutor worker, ManualExecutor publication) {
        return new JobCoordinator(worker, publication, CLOCK,
                (delay, action) -> () -> {
                    // Deterministic close tests settle before prolonged cancellation feedback is relevant.
                }, failure -> {
            throw new AssertionError("Unexpected callback failure", failure);
        });
    }

    /** Creates a deterministic inline worker + inline publication coordinator. */
    private static JobCoordinator inlineJobs() {
        return new JobCoordinator(new InlineExecutorService(), Runnable::run, CLOCK,
                (delay, action) -> () -> {
                    // Inline completion settles immediately without prolonged cancellation.
                }, failure -> {
            throw new AssertionError("Unexpected callback failure", failure);
        });
    }

    /** Runs every queued publication-lane task until the manual executor is empty. */
    private static void drain(ManualExecutor publication) {
        while (true) {
            try {
                publication.runNext();
            } catch (NoSuchElementException empty) {
                return;
            }
        }
    }

    /** Edits the standard Waist multiplier to make Settings dirty. */
    private static void editWaistMultiplier(SettingsFeature settingsFeature, String multiplier) {
        assertTrue(settingsFeature.dispatch(new SettingsFeature.EditEntry(
                "Waist", "Waist", Optional.of("0"), Optional.of("1"), Optional.of(multiplier), false)).accepted());
    }

    /** Removes the Settings directory so the next Settings Save fails deterministically. */
    private static void deleteSettingsDirectory(Path directory) throws Exception {
        Files.deleteIfExists(directory.resolve("settings.json"));
        Files.deleteIfExists(directory.resolve("settings_UUNP.json"));
        Files.deleteIfExists(directory.resolve(".bs2bg-settings.lock"));
        Files.delete(directory);
    }

    /** Cancel publishes Close Workbench cancelled Activity and restores focus; Discard closes immediately. */
    @Test
    void dirtySettingsCloseCanBeCancelledBeforeDiscardClosesTheWindow() {
        WorkbenchTestEnvironment fixture = WorkbenchTestEnvironment.initialized(temporaryDirectory);
        assertTrue(fixture.startup().isSuccessful());
        JobCoordinator jobs = inlineJobs();
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture.newSession(), jobs);
        SettingsFeature settingsFeature = new SettingsFeature(fixture.settings(), fixture.startup());
        SettingsJobRunner settingsJobs = new SettingsJobRunner(settingsFeature, fixture.settings(), jobs);
        ScriptedCloseHost host = new ScriptedCloseHost(flow);
        FocusTarget editorFocus = new FocusTarget(Area.SETTINGS, Landmark.EDITOR);
        host.focusIs(editorFocus);
        host.confirmDirtySettingsWith(DialogAction.CANCEL);
        host.confirmDirtySettingsWith(DialogAction.DISCARD);
        WorkbenchCloseCoordinator close = new WorkbenchCloseCoordinator(flow, settingsFeature, settingsJobs, host);
        jobs.observe(close::onJobFrame);

        editWaistMultiplier(settingsFeature, "2");
        close.requestClose();

        assertFalse(flow.frame().closed());
        assertFalse(close.isFinalClose());
        assertEquals(0, host.closeCount());
        assertEquals(1, host.activities().size());
        Notification cancelled = host.activities().getFirst();
        assertEquals("Close Workbench", cancelled.operation());
        assertEquals("Close Workbench cancelled.", cancelled.message());
        assertEquals(Disposition.CANCELLED, cancelled.disposition());
        assertEquals(List.of(editorFocus), host.focusRestores());
        assertTrue(settingsFeature.frame().dirty());

        close.requestClose();

        assertTrue(flow.frame().closed());
        assertTrue(close.isFinalClose());
        assertEquals(1, host.closeCount());
        assertEquals(1f, fixture.settings().snapshot().standard().multiplier("Waist"));
        close.close();
    }

    /** Dirty Settings Save settles, refreshes Project and host surfaces, then runs dirty Project close. */
    @Test
    void dirtySettingsSaveCompletesAndRefreshesBeforeDirtyProjectCloseConfirmation() throws Exception {
        WorkbenchTestEnvironment fixture = WorkbenchTestEnvironment.initialized(temporaryDirectory);
        assertTrue(fixture.startup().isSuccessful());
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor publication = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker, publication);
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture.newSession(), jobs);
        flow.apply(SliderPresetEdits.create("Dirty Project"));
        SettingsFeature settingsFeature = new SettingsFeature(fixture.settings(), fixture.startup());
        SettingsJobRunner settingsJobs = new SettingsJobRunner(settingsFeature, fixture.settings(), jobs);
        ScriptedCloseHost host = new ScriptedCloseHost(flow);
        FocusTarget editorFocus = new FocusTarget(Area.SETTINGS, Landmark.EDITOR);
        host.focusIs(editorFocus);
        host.confirmDirtySettingsWith(DialogAction.SAVE);
        host.respondProjectWith(WorkbenchProjectFlow.Response.discard());
        WorkbenchCloseCoordinator close = new WorkbenchCloseCoordinator(flow, settingsFeature, settingsJobs, host);
        jobs.observe(close::onJobFrame);
        drain(publication);
        long sequenceBeforeSave = flow.frame().sequence();

        editWaistMultiplier(settingsFeature, "2");
        close.requestClose();

        assertTrue(jobs.frame().active());
        assertEquals("Save Settings", jobs.frame().attempt().orElseThrow().operation().name());
        assertFalse(flow.frame().closed());
        assertEquals(0, host.closeCount());
        assertTrue(host.settingsRefreshes().isEmpty());

        worker.runNextAsync().join();
        drain(publication);

        assertEquals(2f, fixture.settings().snapshot().standard().multiplier("Waist"));
        assertTrue(flow.frame().sequence() > sequenceBeforeSave);
        assertEquals(List.of("pair=true"), host.settingsRefreshes());
        assertEquals(List.of(editorFocus), host.focusRestores());
        assertTrue(flow.frame().closed());
        assertTrue(close.isFinalClose());
        assertEquals(1, host.closeCount());
        close.close();
    }

    /** Inline worker and publication completion observes the armed close continuation and closes exactly once. */
    @Test
    void dirtySettingsCloseSaveSurvivesInlineWorkerAndPublicationCompletion() {
        WorkbenchTestEnvironment fixture = WorkbenchTestEnvironment.initialized(temporaryDirectory);
        assertTrue(fixture.startup().isSuccessful());
        JobCoordinator jobs = inlineJobs();
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture.newSession(), jobs);
        SettingsFeature settingsFeature = new SettingsFeature(fixture.settings(), fixture.startup());
        SettingsJobRunner settingsJobs = new SettingsJobRunner(settingsFeature, fixture.settings(), jobs);
        ScriptedCloseHost host = new ScriptedCloseHost(flow);
        host.confirmDirtySettingsWith(DialogAction.SAVE);
        WorkbenchCloseCoordinator close = new WorkbenchCloseCoordinator(flow, settingsFeature, settingsJobs, host);
        jobs.observe(close::onJobFrame);

        editWaistMultiplier(settingsFeature, "2");
        close.requestClose();

        assertEquals(2f, fixture.settings().snapshot().standard().multiplier("Waist"));
        assertEquals(List.of("pair=true"), host.settingsRefreshes());
        assertTrue(flow.frame().closed());
        assertTrue(close.isFinalClose());
        assertEquals(1, host.closeCount());
        close.close();
    }

    /** Failed dirty Settings close-save retains the dirty draft and window and restores focus on its AttemptId. */
    @Test
    void failedDirtySettingsCloseSaveKeepsDraftAndWindowOpenAndRestoresFocus() throws Exception {
        Path settingsDir = Files.createDirectories(temporaryDirectory.resolve("settings"));
        WorkbenchTestEnvironment fixture = WorkbenchTestEnvironment.initialized(settingsDir);
        assertTrue(fixture.startup().isSuccessful());
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor publication = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker, publication);
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture.newSession(), jobs);
        SettingsFeature settingsFeature = new SettingsFeature(fixture.settings(), fixture.startup());
        SettingsJobRunner settingsJobs = new SettingsJobRunner(settingsFeature, fixture.settings(), jobs);
        ScriptedCloseHost host = new ScriptedCloseHost(flow);
        FocusTarget editorFocus = new FocusTarget(Area.SETTINGS, Landmark.EDITOR);
        host.focusIs(editorFocus);
        host.confirmDirtySettingsWith(DialogAction.SAVE);
        WorkbenchCloseCoordinator close = new WorkbenchCloseCoordinator(flow, settingsFeature, settingsJobs, host);
        jobs.observe(close::onJobFrame);
        drain(publication);

        editWaistMultiplier(settingsFeature, "2");
        close.requestClose();
        deleteSettingsDirectory(settingsDir);

        worker.runNextAsync().join();
        drain(publication);

        assertFalse(flow.frame().closed());
        assertFalse(close.isFinalClose());
        assertEquals(0, host.closeCount());
        assertTrue(settingsFeature.frame().dirty());
        assertEquals(JobCoordinator.Lifecycle.FAILED, jobs.frame().attempt().orElseThrow().lifecycle());
        assertEquals(List.of(editorFocus), host.focusRestores());
        assertTrue(host.settingsRefreshes().isEmpty());
        close.close();
    }

    /** Rejected close-save admission disarms its continuation so a later ordinary Save cannot close the window. */
    @Test
    void rejectedSettingsAdmissionDoesNotLeaveAPhantomCloseContinuation() throws Exception {
        WorkbenchTestEnvironment fixture = WorkbenchTestEnvironment.initialized(temporaryDirectory);
        assertTrue(fixture.startup().isSuccessful());
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor publication = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker, publication);
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture.newSession(), jobs);
        SettingsFeature settingsFeature = new SettingsFeature(fixture.settings(), fixture.startup());
        SettingsJobRunner settingsJobs = new SettingsJobRunner(settingsFeature, fixture.settings(), jobs);
        ScriptedCloseHost host = new ScriptedCloseHost(flow);
        FocusTarget editorFocus = new FocusTarget(Area.SETTINGS, Landmark.EDITOR);
        host.focusIs(editorFocus);
        host.confirmDirtySettingsWith(DialogAction.SAVE);
        WorkbenchCloseCoordinator close = new WorkbenchCloseCoordinator(flow, settingsFeature, settingsJobs, host);
        jobs.observe(close::onJobFrame);
        drain(publication);

        editWaistMultiplier(settingsFeature, "2");
        assertEquals(JobCoordinator.ShutdownResponse.READY, jobs.requestShutdown());
        close.requestClose();

        assertFalse(jobs.frame().active());
        assertFalse(flow.frame().closed());
        assertEquals(0, host.closeCount());
        assertEquals(List.of(editorFocus), host.focusRestores());

        assertTrue(jobs.resumeAfterShutdown());
        drain(publication);

        SettingsFeature.SaveEffect ordinarySave = assertInstanceOf(SettingsFeature.SaveEffect.class,
                settingsFeature.dispatch(new SettingsFeature.Save()).effect().orElseThrow());
        assertTrue(settingsJobs.submit(ordinarySave));
        worker.runNextAsync().join();
        drain(publication);

        assertEquals(2f, fixture.settings().snapshot().standard().multiplier("Waist"));
        assertFalse(flow.frame().closed());
        assertFalse(close.isFinalClose());
        assertEquals(0, host.closeCount());
        assertEquals(List.of("pair=true"), host.settingsRefreshes());
        close.close();
    }

    /** Failed close-save Retry recaptures its token, restores focus once, and closes only after retry success. */
    @Test
    void failedDirtySettingsCloseSaveRetryRecapturesRestoresFocusAndClosesOnSuccess() throws Exception {
        Path settingsDir = Files.createDirectories(temporaryDirectory.resolve("settings"));
        WorkbenchTestEnvironment fixture = WorkbenchTestEnvironment.initialized(settingsDir);
        assertTrue(fixture.startup().isSuccessful());
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor publication = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker, publication);
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture.newSession(), jobs);
        SettingsFeature settingsFeature = new SettingsFeature(fixture.settings(), fixture.startup());
        SettingsJobRunner settingsJobs = new SettingsJobRunner(settingsFeature, fixture.settings(), jobs);
        ScriptedCloseHost host = new ScriptedCloseHost(flow);
        FocusTarget editorFocus = new FocusTarget(Area.SETTINGS, Landmark.EDITOR);
        host.focusIs(editorFocus);
        host.confirmDirtySettingsWith(DialogAction.SAVE);
        WorkbenchCloseCoordinator close = new WorkbenchCloseCoordinator(flow, settingsFeature, settingsJobs, host);
        AtomicInteger retryTriggered = new AtomicInteger();
        jobs.observe(frame -> {
            // Simulate a terminal failure dialog clicking Retry BEFORE close.onJobFrame runs.
            frame.attempt()
                    .filter(attempt -> attempt.lifecycle() == JobCoordinator.Lifecycle.FAILED
                            && retryTriggered.getAndIncrement() == 0)
                    .ifPresent(attempt -> {
                        try {
                            Files.createDirectories(settingsDir);
                        } catch (Exception failure) {
                            throw new AssertionError(failure);
                        }
                        assertTrue(jobs.retry(attempt.id()).admitted());
                    });
            close.onJobFrame(frame);
        });
        drain(publication);

        editWaistMultiplier(settingsFeature, "2");
        close.requestClose();
        deleteSettingsDirectory(settingsDir);

        worker.runNextAsync().join();
        drain(publication);

        assertEquals(1, retryTriggered.get());
        assertTrue(jobs.frame().active());
        assertEquals(0, host.closeCount());
        assertEquals(List.of(editorFocus), host.focusRestores());

        worker.runNextAsync().join();
        drain(publication);

        assertEquals(2f, fixture.settings().snapshot().standard().multiplier("Waist"));
        assertTrue(flow.frame().closed());
        assertTrue(close.isFinalClose());
        assertEquals(1, host.closeCount());
        assertEquals(List.of("pair=true"), host.settingsRefreshes());
        close.close();
    }

    /** Cancelling a queued Settings close-save retains the draft/window and restores focus on its AttemptId. */
    @Test
    void cancelledDirtySettingsCloseSaveRestoresFocusWithoutClosing() {
        WorkbenchTestEnvironment fixture = WorkbenchTestEnvironment.initialized(temporaryDirectory);
        assertTrue(fixture.startup().isSuccessful());
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor publication = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker, publication);
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture.newSession(), jobs);
        SettingsFeature settingsFeature = new SettingsFeature(fixture.settings(), fixture.startup());
        SettingsJobRunner settingsJobs = new SettingsJobRunner(settingsFeature, fixture.settings(), jobs);
        ScriptedCloseHost host = new ScriptedCloseHost(flow);
        FocusTarget editorFocus = new FocusTarget(Area.SETTINGS, Landmark.EDITOR);
        host.focusIs(editorFocus);
        host.confirmDirtySettingsWith(DialogAction.SAVE);
        WorkbenchCloseCoordinator close = new WorkbenchCloseCoordinator(flow, settingsFeature, settingsJobs, host);
        jobs.observe(close::onJobFrame);
        drain(publication);

        editWaistMultiplier(settingsFeature, "2");
        close.requestClose();
        assertEquals(JobCoordinator.CancelResponse.ACCEPTED, jobs.requestCancel());
        drain(publication);

        assertEquals(JobCoordinator.Lifecycle.CANCELLED, jobs.frame().attempt().orElseThrow().lifecycle());
        assertFalse(flow.frame().closed());
        assertFalse(close.isFinalClose());
        assertEquals(0, host.closeCount());
        assertTrue(settingsFeature.frame().dirty());
        assertEquals(List.of(editorFocus), host.focusRestores());
        assertTrue(host.settingsRefreshes().isEmpty());
        close.close();
    }

    /** Dirty Project Exit waits for async worker Save Project before committing final window close once. */
    @Test
    void dirtyProjectExitWaitsForAsyncWorkerSaveBeforeClosingWindow() throws Exception {
        WorkbenchTestEnvironment fixture = WorkbenchTestEnvironment.initialized(temporaryDirectory);
        assertTrue(fixture.startup().isSuccessful());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = new JobCoordinator(worker, Runnable::run, CLOCK,
                (delay, action) -> () -> {
                    // Deterministic save settles before prolonged cancellation.
                }, failure -> {
            throw new AssertionError("Unexpected callback failure", failure);
        });
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture.newSession(), jobs);
        Path target = temporaryDirectory.resolve("close-after-save.jbs2bg").toAbsolutePath().normalize();
        WorkbenchProjectFlow.Effect chooser = flow.request(WorkbenchProjectFlow.Intent.SAVE_AS)
                .effect().orElseThrow();
        flow.respond(chooser.token(), WorkbenchProjectFlow.Response.selected(target));
        worker.runNext();
        flow.apply(SliderPresetEdits.create("Unsaved at close"));
        SettingsFeature settingsFeature = new SettingsFeature(fixture.settings(), fixture.startup());
        SettingsJobRunner settingsJobs = new SettingsJobRunner(settingsFeature, fixture.settings(), jobs);
        ScriptedCloseHost host = new ScriptedCloseHost(flow);
        host.respondProjectWith(WorkbenchProjectFlow.Response.save());
        WorkbenchCloseCoordinator close = new WorkbenchCloseCoordinator(flow, settingsFeature, settingsJobs, host);
        jobs.observe(close::onJobFrame);

        close.requestClose();

        assertTrue(jobs.frame().active());
        assertTrue(flow.frame().snapshot().isDirty());
        assertFalse(flow.frame().closed());
        assertFalse(close.isFinalClose());
        assertEquals(0, host.closeCount());

        worker.runNext();

        assertFalse(flow.frame().snapshot().isDirty());
        assertTrue(flow.frame().closed());
        assertTrue(close.isFinalClose());
        assertEquals(1, host.closeCount());
        close.close();
    }

    /** Close during an active job waits for shutdownReady, resumes admission, and saves the dirty Project. */
    @Test
    void closeDuringActiveJobResumesShutdownAndSavesDirtyProject() throws Exception {
        WorkbenchTestEnvironment fixture = WorkbenchTestEnvironment.initialized(temporaryDirectory);
        assertTrue(fixture.startup().isSuccessful());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = new JobCoordinator(worker, Runnable::run, CLOCK,
                (delay, action) -> () -> {
                    // Both deterministic jobs settle before prolonged cancellation.
                }, failure -> {
            throw new AssertionError("Unexpected callback failure", failure);
        });
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture.newSession(), jobs);
        Path target = temporaryDirectory.resolve("active-job-close-save.jbs2bg").toAbsolutePath().normalize();
        WorkbenchProjectFlow.Effect chooser = flow.request(WorkbenchProjectFlow.Intent.SAVE_AS)
                .effect().orElseThrow();
        flow.respond(chooser.token(), WorkbenchProjectFlow.Response.selected(target));
        worker.runNext();
        flow.apply(SliderPresetEdits.create("Dirty during active job"));
        SettingsFeature settingsFeature = new SettingsFeature(fixture.settings(), fixture.startup());
        SettingsJobRunner settingsJobs = new SettingsJobRunner(settingsFeature, fixture.settings(), jobs);
        ScriptedCloseHost host = new ScriptedCloseHost(flow);
        host.respondProjectWith(WorkbenchProjectFlow.Response.save());
        WorkbenchCloseCoordinator close = new WorkbenchCloseCoordinator(flow, settingsFeature, settingsJobs, host);
        jobs.observe(close::onJobFrame);

        JobCoordinator.Submission<String> existingJob = new JobCoordinator.Submission<>(
                new JobCoordinator.Operation("Existing Job", List.of(), List.of(), Optional.empty()),
                context -> JobCoordinator.Result.completed("done", "Existing job completed.", List.of(), List.of()),
                (attempt, result) -> {
                    // Synthetic job with no domain publication.
                }, Optional.empty());
        assertTrue(jobs.submit(existingJob).admitted());

        close.requestClose();

        assertTrue(jobs.frame().active());
        assertEquals("Save Project", jobs.frame().attempt().orElseThrow().operation().name());
        assertFalse(jobs.frame().shutdownRequested());
        assertEquals(0, host.closeCount());

        // The cancelled queued Future sits ahead of the admitted Save in the deterministic executor.
        worker.runNext();
        assertTrue(jobs.frame().active());
        worker.runNext();

        assertFalse(flow.frame().snapshot().isDirty());
        assertTrue(flow.frame().closed());
        assertTrue(close.isFinalClose());
        assertEquals(1, host.closeCount());
        close.close();
    }

    /**
     * A Settings publication that settles while shutdown is requested defers its Project and host refresh until
     * shutdown resumes, then runs Project refresh and host refresh before re-entering Close.
     */
    @Test
    void settingsPublicationDuringShutdownDefersRefreshUntilShutdownResumes() throws Exception {
        WorkbenchTestEnvironment fixture = WorkbenchTestEnvironment.initialized(temporaryDirectory);
        assertTrue(fixture.startup().isSuccessful());
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor publication = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker, publication);
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture.newSession(), jobs);
        flow.apply(SliderPresetEdits.create("Keep Open"));
        SettingsFeature settingsFeature = new SettingsFeature(fixture.settings(), fixture.startup());
        SettingsJobRunner settingsJobs = new SettingsJobRunner(settingsFeature, fixture.settings(), jobs);
        ScriptedCloseHost host = new ScriptedCloseHost(flow);
        // Cancel dirty Project close so we can inspect the refreshed, still-open Workbench afterwards.
        host.respondProjectWith(WorkbenchProjectFlow.Response.cancelled());
        WorkbenchCloseCoordinator close = new WorkbenchCloseCoordinator(flow, settingsFeature, settingsJobs, host);
        jobs.observe(close::onJobFrame);
        drain(publication);

        editWaistMultiplier(settingsFeature, "2");
        SettingsFeature.SaveEffect save = assertInstanceOf(SettingsFeature.SaveEffect.class,
                settingsFeature.dispatch(new SettingsFeature.Save()).effect().orElseThrow());
        assertTrue(settingsJobs.submit(save));
        publication.runNext(); // RUNNING frame
        long sequenceBeforeSave = flow.frame().sequence();

        // Worker commits and queues terminal settlement; user requests Close before settlement publishes.
        worker.runNextAsync().join();
        publication.runNext(); // FINISHING frame
        close.requestClose();
        assertTrue(jobs.frame().shutdownRequested());
        assertTrue(host.settingsRefreshes().isEmpty());

        // Drain terminal settlement + shutdown-ready frame: refresh was deferred during shutdown, then flushed on resume.
        drain(publication);

        assertFalse(jobs.frame().shutdownRequested());
        assertFalse(flow.frame().closed());
        assertEquals(0, host.closeCount());
        assertTrue(flow.frame().sequence() > sequenceBeforeSave);
        assertEquals(List.of("pair=true"), host.settingsRefreshes());
        close.close();
    }

    /**
     * A generation-preference publication notifies the host with {@code pair=false} without advancing Project sequence,
     * whereas a Settings pair publication calls {@code projectFlow.refreshSettings()} and {@code pair=true}.
     */
    @Test
    void preferencePublicationNotifiesHostWithoutProjectRefreshWhilePairRefreshesProject() throws Exception {
        WorkbenchTestEnvironment fixture = WorkbenchTestEnvironment.initialized(temporaryDirectory);
        assertTrue(fixture.startup().isSuccessful());
        JobCoordinator jobs = inlineJobs();
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture.newSession(), jobs);
        SettingsFeature settingsFeature = new SettingsFeature(fixture.settings(), fixture.startup());
        SettingsJobRunner settingsJobs = new SettingsJobRunner(settingsFeature, fixture.settings(), jobs);
        ScriptedCloseHost host = new ScriptedCloseHost(flow);
        WorkbenchCloseCoordinator close = new WorkbenchCloseCoordinator(flow, settingsFeature, settingsJobs, host);
        jobs.observe(close::onJobFrame);

        long sequenceBeforePreference = flow.frame().sequence();
        SettingsFeature.PreferenceEffect preference = assertInstanceOf(SettingsFeature.PreferenceEffect.class,
                settingsFeature.dispatch(new SettingsFeature.ChangeOmitRedundantSliders(true))
                        .effect().orElseThrow());
        assertTrue(settingsJobs.submit(preference));

        assertEquals(sequenceBeforePreference, flow.frame().sequence());
        assertEquals(List.of("pair=false"), host.settingsRefreshes());

        editWaistMultiplier(settingsFeature, "2");
        SettingsFeature.SaveEffect save = assertInstanceOf(SettingsFeature.SaveEffect.class,
                settingsFeature.dispatch(new SettingsFeature.Save()).effect().orElseThrow());
        assertTrue(settingsJobs.submit(save));

        assertTrue(flow.frame().sequence() > sequenceBeforePreference);
        assertEquals(List.of("pair=false", "pair=true"), host.settingsRefreshes());
        close.close();
    }

    /** Aborted Project close while shutdown is held resumes shutdown and flushes any deferred Settings refresh. */
    @Test
    void abortedProjectCloseWhileShutdownHeldResumesShutdownAndFlushesDeferredRefresh() throws Exception {
        WorkbenchTestEnvironment fixture = WorkbenchTestEnvironment.initialized(temporaryDirectory);
        assertTrue(fixture.startup().isSuccessful());
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor publication = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker, publication);
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture.newSession(), jobs);
        flow.apply(SliderPresetEdits.create("Dirty Project"));
        SettingsFeature settingsFeature = new SettingsFeature(fixture.settings(), fixture.startup());
        SettingsJobRunner settingsJobs = new SettingsJobRunner(settingsFeature, fixture.settings(), jobs);
        ScriptedCloseHost host = new ScriptedCloseHost(flow);
        host.respondProjectWith(WorkbenchProjectFlow.Response.cancelled());
        WorkbenchCloseCoordinator close = new WorkbenchCloseCoordinator(flow, settingsFeature, settingsJobs, host);
        jobs.observe(close::onJobFrame);
        drain(publication);

        // Start a preference write, then request shutdown externally before it publishes so refresh is deferred.
        SettingsFeature.PreferenceEffect preference = assertInstanceOf(SettingsFeature.PreferenceEffect.class,
                settingsFeature.dispatch(new SettingsFeature.ChangeOmitRedundantSliders(true))
                        .effect().orElseThrow());
        assertTrue(settingsJobs.submit(preference));
        publication.runNext(); // RUNNING
        worker.runNextAsync().join();
        publication.runNext(); // FINISHING
        assertEquals(JobCoordinator.ShutdownResponse.WAITING_FOR_JOB, jobs.requestShutdown());
        drain(publication);

        assertTrue(jobs.frame().shutdownRequested());
        assertTrue(host.settingsRefreshes().isEmpty());

        // Close now runs Project close (Settings are clean); cancelling Project close resumes shutdown and flushes.
        close.requestClose();
        drain(publication);

        assertFalse(jobs.frame().shutdownRequested());
        assertFalse(flow.frame().closed());
        assertEquals(List.of("pair=false"), host.settingsRefreshes());
        close.close();
    }

    /** Dirty Settings with a validation error cannot save on Close; focus is restored and the window stays open. */
    @Test
    void dirtySettingsWithValidationErrorRestoresFocusAndStaysOpen() {
        WorkbenchTestEnvironment fixture = WorkbenchTestEnvironment.initialized(temporaryDirectory);
        assertTrue(fixture.startup().isSuccessful());
        JobCoordinator jobs = inlineJobs();
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture.newSession(), jobs);
        SettingsFeature settingsFeature = new SettingsFeature(fixture.settings(), fixture.startup());
        SettingsJobRunner settingsJobs = new SettingsJobRunner(settingsFeature, fixture.settings(), jobs);
        ScriptedCloseHost host = new ScriptedCloseHost(flow);
        FocusTarget editorFocus = new FocusTarget(Area.SETTINGS, Landmark.EDITOR);
        host.focusIs(editorFocus);
        host.confirmDirtySettingsWith(DialogAction.SAVE);
        WorkbenchCloseCoordinator close = new WorkbenchCloseCoordinator(flow, settingsFeature, settingsJobs, host);
        jobs.observe(close::onJobFrame);

        editWaistMultiplier(settingsFeature, "2");
        assertFalse(settingsFeature.dispatch(new SettingsFeature.EditEntry(
                "Waist", "Waist", Optional.of("not-a-float"), Optional.of("1"), Optional.of("2"), false)).accepted());
        assertTrue(settingsFeature.frame().dirty());
        assertFalse(settingsFeature.frame().validation().isEmpty());

        close.requestClose();

        assertFalse(flow.frame().closed());
        assertFalse(close.isFinalClose());
        assertEquals(0, host.closeCount());
        assertEquals(List.of(editorFocus), host.focusRestores());
        close.close();
    }

    /**
     * Final close is monotonic and idempotent; closing the coordinator detaches its observer cleanly and unsupported
     * confirmation answers fail fast.
     */
    @Test
    void finalCloseIsIdempotentAndCloseDetachesObserver() {
        WorkbenchTestEnvironment fixture = WorkbenchTestEnvironment.initialized(temporaryDirectory);
        assertTrue(fixture.startup().isSuccessful());
        JobCoordinator jobs = inlineJobs();
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture.newSession(), jobs);
        SettingsFeature settingsFeature = new SettingsFeature(fixture.settings(), fixture.startup());
        SettingsJobRunner settingsJobs = new SettingsJobRunner(settingsFeature, fixture.settings(), jobs);
        ScriptedCloseHost host = new ScriptedCloseHost(flow);
        WorkbenchCloseCoordinator close = new WorkbenchCloseCoordinator(flow, settingsFeature, settingsJobs, host);

        close.requestClose();
        assertTrue(close.isFinalClose());
        assertEquals(1, host.closeCount());

        // Subsequent close requests and job frames are no-ops.
        close.requestClose();
        close.onJobFrame(jobs.frame());
        assertTrue(close.isFinalClose());
        assertEquals(1, host.closeCount());

        // Closing detaches idempotently while keeping isFinalClose() monotonic.
        close.close();
        close.close();
        assertTrue(close.isFinalClose());

        // Unsupported confirmation actions fail fast on a fresh coordinator.
        WorkbenchProjectFlow secondFlow = new WorkbenchProjectFlow("BS2BG Preview", fixture.newSession(), jobs);
        SettingsFeature secondSettings = new SettingsFeature(fixture.settings(), fixture.startup());
        SettingsJobRunner secondRunner = new SettingsJobRunner(secondSettings, fixture.settings(), jobs);
        ScriptedCloseHost secondHost = new ScriptedCloseHost(secondFlow);
        secondHost.confirmDirtySettingsWith(DialogAction.RETRY);
        WorkbenchCloseCoordinator secondClose = new WorkbenchCloseCoordinator(
                secondFlow, secondSettings, secondRunner, secondHost);
        editWaistMultiplier(secondSettings, "3");

        assertThrows(IllegalArgumentException.class, secondClose::requestClose);
        secondClose.close();

        // After close(), SettingsJobRunner completions no longer notify the detached host.
        SettingsFeature.SaveEffect save = assertInstanceOf(SettingsFeature.SaveEffect.class,
                secondSettings.dispatch(new SettingsFeature.Save()).effect().orElseThrow());
        assertTrue(secondRunner.submit(save));
        assertTrue(secondHost.settingsRefreshes().isEmpty());
    }

    /**
     * Scripted JavaFX-free adapter for {@link WorkbenchCloseCoordinator.Host} that drives {@link WorkbenchProjectFlow}
     * through the same request/respond loop as {@link WorkbenchController}.
     */
    private static final class ScriptedCloseHost implements WorkbenchCloseCoordinator.Host {
        private final WorkbenchProjectFlow flow;
        private final Deque<DialogAction> dirtySettingsAnswers = new ArrayDeque<>();
        private final Deque<WorkbenchProjectFlow.Response> projectResponses = new ArrayDeque<>();
        private final List<FocusTarget> focusRestores = new ArrayList<>();
        private final List<Notification> activities = new ArrayList<>();
        private final List<String> settingsRefreshes = new ArrayList<>();
        private FocusTarget currentFocus = new FocusTarget(Area.TEMPLATES, Landmark.PRIMARY_CONTENT);
        private int closeCount;

        private ScriptedCloseHost(WorkbenchProjectFlow flow) {
            this.flow = Objects.requireNonNull(flow, "flow");
        }

        void focusIs(FocusTarget target) {
            currentFocus = Objects.requireNonNull(target, "target");
        }

        void confirmDirtySettingsWith(DialogAction action) {
            dirtySettingsAnswers.addLast(Objects.requireNonNull(action, "action"));
        }

        void respondProjectWith(WorkbenchProjectFlow.Response response) {
            projectResponses.addLast(Objects.requireNonNull(response, "response"));
        }

        int closeCount() {
            return closeCount;
        }

        List<FocusTarget> focusRestores() {
            return List.copyOf(focusRestores);
        }

        List<Notification> activities() {
            return List.copyOf(activities);
        }

        List<String> settingsRefreshes() {
            return List.copyOf(settingsRefreshes);
        }

        @Override
        public FocusTarget currentFocus() {
            return currentFocus;
        }

        @Override
        public void requestFocus(FocusTarget target) {
            focusRestores.add(Objects.requireNonNull(target, "target"));
        }

        @Override
        public DialogAction confirmDirtySettings(DialogSpec spec) {
            Objects.requireNonNull(spec, "spec");
            if (dirtySettingsAnswers.isEmpty())
                throw new AssertionError("Unexpected dirty Settings confirmation: " + spec.title());
            return dirtySettingsAnswers.removeFirst();
        }

        @Override
        public void publishActivity(Notification notification) {
            activities.add(Objects.requireNonNull(notification, "notification"));
        }

        @Override
        public void refreshSettings(boolean pair) {
            settingsRefreshes.add("pair=" + pair);
        }

        @Override
        public void dispatchProjectClose() {
            WorkbenchProjectFlow.Update current = flow.request(WorkbenchProjectFlow.Intent.CLOSE);
            while (current.effect().isPresent()) {
                WorkbenchProjectFlow.Effect effect = current.effect().orElseThrow();
                if (effect.kind() == WorkbenchProjectFlow.EffectKind.CLOSE_WINDOW)
                    return;
                if (projectResponses.isEmpty())
                    throw new AssertionError("Unexpected Project close effect: " + effect.kind());
                current = flow.respond(effect.token(), projectResponses.removeFirst());
            }
        }

        @Override
        public void closeWindow() {
            closeCount++;
        }
    }

    /** Minimal inline ExecutorService for deterministic reentrancy coverage. */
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
