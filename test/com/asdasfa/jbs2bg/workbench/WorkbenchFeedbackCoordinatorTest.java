package com.asdasfa.jbs2bg.workbench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import com.asdasfa.jbs2bg.project.DiagnosticSeverity;
import com.asdasfa.jbs2bg.project.ProjectDiagnostic;
import com.asdasfa.jbs2bg.project.ProjectLifecycleStatus;
import com.asdasfa.jbs2bg.project.ProjectSnapshot;
import com.asdasfa.jbs2bg.project.SourceLocation;
import com.asdasfa.jbs2bg.testing.JavaFxFreeTypeGraph;
import com.asdasfa.jbs2bg.testing.ManualExecutor;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeedback.ActivityRecord;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeedback.DialogAction;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeedback.DialogSpec;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeedback.Disposition;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeedback.JobDetails;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeedback.Notification;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeedback.Severity;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeedbackCoordinator.ActiveJobProjection;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeedbackCoordinator.CancelControl;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeedbackCoordinator.JobSurfaceProjection;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeedbackCoordinator.RetryControl;
import com.asdasfa.jbs2bg.workbench.jobs.JobCoordinator;

/**
 * JavaFX-free verification of {@link WorkbenchFeedbackCoordinator} over real {@link JobCoordinator} and
 * {@link WorkbenchFeedback} collaborators behind a scripted {@link WorkbenchFeedbackCoordinator.Host} adapter.
 */
final class WorkbenchFeedbackCoordinatorTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-09-01T20:00:00Z"), ZoneOffset.UTC);

    /** Creates a deterministic manual-lane coordinator. */
    private static JobCoordinator manualJobs(ManualExecutor worker, ManualExecutor publication) {
        return new JobCoordinator(worker, publication, CLOCK,
                (delay, action) -> () -> {
                    // Deterministic coordinator tests settle before prolonged cancellation timers fire.
                }, failure -> {
            throw new AssertionError("Unexpected callback failure", failure);
        });
    }

    /** Creates a deterministic inline worker + inline publication coordinator. */
    private static JobCoordinator inlineJobs() {
        return new JobCoordinator(new InlineExecutorService(), Runnable::run, CLOCK,
                (delay, action) -> () -> {
                    // Inline completion settles immediately without prolonged cancellation timers.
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

    /** Bytecode closure of WorkbenchFeedbackCoordinator must remain completely free of JavaFX and Area types. */
    @Test
    void coordinatorTypeGraphRemainsJavaFxFree() {
        var visited = JavaFxFreeTypeGraph.assertJavaFxFree(WorkbenchFeedbackCoordinator.class);
        assertTrue(visited.stream().noneMatch(type -> type.startsWith("com/asdasfa/jbs2bg/workbench/templates/")
                || type.startsWith("com/asdasfa/jbs2bg/workbench/morphs/")
                || type.startsWith("com/asdasfa/jbs2bg/workbench/npcdatabase/")
                || type.startsWith("com/asdasfa/jbs2bg/workbench/settings/")
                || type.startsWith("com/asdasfa/jbs2bg/workbench/output/")));
    }

    /** Initial control projection supplies the single source of truth for idle Cancel and Retry controls. */
    @Test
    void initializeControlsProjectsIdleSurfaceDefaults() {
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor publication = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker, publication);
        WorkbenchFeedback feedback = new WorkbenchFeedback(CLOCK);
        ScriptedFeedbackHost host = new ScriptedFeedbackHost();

        assertThrows(NullPointerException.class, () -> new WorkbenchFeedbackCoordinator(null, feedback, host));
        assertThrows(NullPointerException.class, () -> new WorkbenchFeedbackCoordinator(jobs, null, host));
        assertThrows(NullPointerException.class, () -> new WorkbenchFeedbackCoordinator(jobs, feedback, null));

        WorkbenchFeedbackCoordinator coordinator = new WorkbenchFeedbackCoordinator(jobs, feedback, host);
        assertThrows(NullPointerException.class, () -> coordinator.onJobFrame(null));
        coordinator.initializeControls();

        assertEquals(1, host.jobSurfaces().size());
        JobSurfaceProjection projection = host.lastJobSurface().projection();
        assertFalse(projection.globalActionsBlocked());
        assertFalse(projection.reconcileProject());
        assertTrue(projection.activeJob().isEmpty());
        assertEquals(new CancelControl(true, "No cancellable operation is currently active."),
                projection.cancelControl());
        assertEquals(new RetryControl(true,
                "Select a retryable failed Activity record while no operation is active."),
                projection.retryControl());
        assertTrue(host.feedbackFrames().isEmpty());
        assertTrue(host.failureDialogs().isEmpty());
    }

    /**
     * Active frames project indeterminate progress, determinate ratio/percentage, all three Cancel states
     * (cancellable, accepted CANCELLING, non-cancellable atomic commit FINISHING), and idle control restoration.
     */
    @Test
    void activeJobFramesProjectDeterminateIndeterminateCancelStatesAndIdleRestoration() throws Exception {
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor publication = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker, publication);
        WorkbenchFeedback feedback = new WorkbenchFeedback(CLOCK);
        ScriptedFeedbackHost host = new ScriptedFeedbackHost();
        WorkbenchFeedbackCoordinator coordinator = new WorkbenchFeedbackCoordinator(jobs, feedback, host);
        jobs.observe(coordinator::onJobFrame);
        drain(publication);

        // 1. Indeterminate -> determinate -> CANCELLING -> CANCELLED (idle restoration)
        CountDownLatch progressed = new CountDownLatch(1);
        CountDownLatch allowExit = new CountDownLatch(1);
        JobCoordinator.Submission<String> cancellable = new JobCoordinator.Submission<>(
                new JobCoordinator.Operation("Import Presets", List.of("a.xml"), List.of(), Optional.empty()),
                context -> {
                    context.report(JobCoordinator.Progress.determinate("Parsing presets", 3, 8));
                    progressed.countDown();
                    try {
                        allowExit.await();
                    } catch (InterruptedException interrupted) {
                        return JobCoordinator.Result.cancelled("Cancellation completed.", List.of(), List.of());
                    }
                    return JobCoordinator.Result.cancelled("Cancellation completed.", List.of(), List.of());
                },
                (attempt, result) -> {
                    // No domain publication required.
                },
                Optional.empty());

        assertTrue(jobs.submit(cancellable).admitted());
        publication.runNext(); // Initial RUNNING indeterminate frame
        JobSurfaceProjection initialActive = host.lastJobSurface().projection();
        assertTrue(initialActive.globalActionsBlocked());
        assertFalse(initialActive.reconcileProject());
        assertEquals(Optional.of(new ActiveJobProjection(
                OptionalDouble.empty(),
                "Import Presets, Starting Import Presets, indeterminate.",
                "Import Presets — Starting Import Presets",
                "Import Presets, Starting Import Presets, indeterminate.")), initialActive.activeJob());
        assertEquals(new CancelControl(false, "Cancel Import Presets at its next safe point."),
                initialActive.cancelControl());

        Thread workerThread = worker.runNextAsync();
        assertTrue(progressed.await(5, TimeUnit.SECONDS));
        publication.runNext(); // Determinate RUNNING frame (3/8 -> 37% floor)
        JobSurfaceProjection determinate = host.lastJobSurface().projection();
        assertTrue(determinate.globalActionsBlocked());
        assertFalse(determinate.reconcileProject());
        assertEquals(Optional.of(new ActiveJobProjection(
                OptionalDouble.of(3.0 / 8.0),
                "Import Presets, Parsing presets, 37%.",
                "Import Presets — Parsing presets — 37%",
                "Import Presets, Parsing presets, 37%.")), determinate.activeJob());
        assertEquals(new CancelControl(false, "Cancel Import Presets at its next safe point."),
                determinate.cancelControl());

        assertEquals(JobCoordinator.CancelResponse.ACCEPTED, jobs.requestCancel());
        allowExit.countDown();
        workerThread.join(5000);
        publication.runNext(); // CANCELLING frame
        JobSurfaceProjection cancelling = host.lastJobSurface().projection();
        assertTrue(cancelling.globalActionsBlocked());
        assertFalse(cancelling.reconcileProject());
        assertEquals(Optional.of(new ActiveJobProjection(
                OptionalDouble.empty(),
                "Import Presets, Cancelling Parsing presets, indeterminate.",
                "Import Presets — Cancelling Parsing presets",
                "Import Presets, Cancelling Parsing presets, indeterminate.")), cancelling.activeJob());
        assertEquals(new CancelControl(true, "Cancellation was accepted; waiting for a safe point."),
                cancelling.cancelControl());

        drain(publication); // CANCELLED terminal frame restores idle controls
        JobSurfaceProjection idleAfterCancel = host.lastJobSurface().projection();
        assertFalse(idleAfterCancel.globalActionsBlocked());
        assertTrue(idleAfterCancel.activeJob().isEmpty());
        assertEquals(new CancelControl(true, "No cancellable operation is currently active."),
                idleAfterCancel.cancelControl());

        // 2. Atomic commit (FINISHING) -> COMPLETED (idle restoration)
        JobCoordinator.Submission<String> atomicCommit = new JobCoordinator.Submission<>(
                new JobCoordinator.Operation("Save Project", List.of(), List.of("project.jbs2bg"), Optional.empty()),
                context -> {
                    assertTrue(context.beginCommit("Writing project"));
                    return JobCoordinator.Result.completed("ok", "Project saved.", List.of("Project saved"), List.of());
                },
                (attempt, result) -> {
                    // No domain publication required.
                },
                Optional.empty());
        assertTrue(jobs.submit(atomicCommit).admitted());
        publication.runNext(); // RUNNING
        worker.runNextAsync().join();
        publication.runNext(); // FINISHING
        JobSurfaceProjection finishing = host.lastJobSurface().projection();
        assertTrue(finishing.globalActionsBlocked());
        assertFalse(finishing.reconcileProject());
        assertEquals(Optional.of(new ActiveJobProjection(
                OptionalDouble.empty(),
                "Save Project, Writing project, indeterminate.",
                "Save Project — Writing project",
                "Save Project, Writing project, indeterminate.")), finishing.activeJob());
        assertEquals(new CancelControl(true,
                "The operation is finishing an atomic commit and can no longer be cancelled."),
                finishing.cancelControl());

        drain(publication); // COMPLETED restores idle controls
        JobSurfaceProjection idleAfterFinish = host.lastJobSurface().projection();
        assertFalse(idleAfterFinish.globalActionsBlocked());
        assertTrue(idleAfterFinish.activeJob().isEmpty());
        assertEquals(new CancelControl(true, "No cancellable operation is currently active."),
                idleAfterFinish.cancelControl());
    }

    /**
     * All four terminal lifecycles map to exact Severity, Disposition, InfoBar, status, and structured JobDetails
     * (including retryOf linkage), with renderJobSurface running before renderFeedback.
     */
    @Test
    void terminalLifecyclesPublishExactSeverityDispositionAndJobDetails() throws Exception {
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor publication = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker, publication);
        WorkbenchFeedback feedback = new WorkbenchFeedback(CLOCK);
        ScriptedFeedbackHost host = new ScriptedFeedbackHost();
        WorkbenchFeedbackCoordinator coordinator = new WorkbenchFeedbackCoordinator(jobs, feedback, host);
        jobs.observe(coordinator::onJobFrame);
        drain(publication);

        // 1. COMPLETED
        assertTrue(jobs.submit(new JobCoordinator.Submission<>(
                new JobCoordinator.Operation("Open Project", List.of("a.jbs2bg"), List.of("Project"),
                        Optional.of("Project content version 1")),
                context -> JobCoordinator.Result.completed("ok", "Project opened.",
                        List.of("Project published"), List.of()),
                (attempt, result) -> {
                }, Optional.empty())).admitted());
        worker.runNextAsync().join();
        drain(publication);

        ActivityRecord completed = feedback.frame().activities().getLast();
        assertEquals(Severity.SUCCESS, completed.severity());
        assertEquals(Disposition.COMPLETED, completed.disposition());
        assertEquals("Open Project", completed.operation());
        assertEquals("Project opened.", completed.message());
        assertEquals(new JobDetails(1L, Optional.empty(), List.of("a.jbs2bg"), List.of("Project"),
                Optional.of("Project content version 1"), List.of("Project published"), List.of(), false),
                completed.jobDetails().orElseThrow());
        assertTrue(feedback.frame().infoBar().isPresent());
        assertEquals("Project opened.", feedback.frame().status().message());
        assertTrue(host.lastJobSurface().projection().reconcileProject());
        // Verify renderJobSurface ran strictly before renderFeedback for the terminal frame.
        List<String> events = host.events();
        int feedbackIdx = events.size() - 1;
        assertTrue(events.get(feedbackIdx).startsWith("feedback:"));
        assertTrue(events.get(feedbackIdx - 1).endsWith(",reconcile=true"));

        // 2. COMPLETED_WITH_ISSUES (with retryFactory retained)
        JobCoordinator.Submission<String> issuesSubmission = new JobCoordinator.Submission<>(
                new JobCoordinator.Operation("Import Presets", List.of("p1.xml", "p2.xml"), List.of("Project"),
                        Optional.of("Basis 2")),
                context -> JobCoordinator.Result.completedWithIssues("ok", "Imported with 2 warnings.",
                        List.of("Imported 4 presets"), List.of(
                                new JobCoordinator.Diagnostic("WARN_A", "First warning", Optional.empty()),
                                new JobCoordinator.Diagnostic("WARN_B", "Second warning", Optional.of("line 9")))),
                (attempt, result) -> {
                }, Optional.of(() -> new JobCoordinator.Submission<>(
                        new JobCoordinator.Operation("Import Presets", List.of("p1.xml"), List.of("Project"),
                                Optional.of("Basis 3")),
                        context -> JobCoordinator.Result.completed("ok", "Clean import.", List.of(), List.of()),
                        (attempt, result) -> {
                        }, Optional.empty())));
        assertTrue(jobs.submit(issuesSubmission).admitted());
        worker.runNextAsync().join();
        drain(publication);

        ActivityRecord withIssues = feedback.frame().activities().getLast();
        assertEquals(Severity.WARNING, withIssues.severity());
        assertEquals(Disposition.COMPLETED_WITH_ISSUES, withIssues.disposition());
        assertEquals(new JobDetails(2L, Optional.empty(), List.of("p1.xml", "p2.xml"), List.of("Project"),
                Optional.of("Basis 2"), List.of("Imported 4 presets"), List.of("WARN_A", "WARN_B"), true),
                withIssues.jobDetails().orElseThrow());

        // 3. CANCELLED (pre-start)
        assertTrue(jobs.submit(new JobCoordinator.Submission<>(
                new JobCoordinator.Operation("Generate Output", List.of(), List.of("output"), Optional.empty()),
                context -> JobCoordinator.Result.completed("ok", "Done.", List.of(), List.of()),
                (attempt, result) -> {
                }, Optional.empty())).admitted());
        assertEquals(JobCoordinator.CancelResponse.ACCEPTED, jobs.requestCancel());
        drain(publication);
        worker.runNext(); // discard cancelled queued task

        ActivityRecord cancelled = feedback.frame().activities().getLast();
        assertEquals(Severity.INFORMATION, cancelled.severity());
        assertEquals(Disposition.CANCELLED, cancelled.disposition());
        assertEquals("Cancellation completed.", cancelled.message());
        assertEquals(new JobDetails(3L, Optional.empty(), List.of(), List.of("output"),
                Optional.empty(), List.of(), List.of(), false), cancelled.jobDetails().orElseThrow());

        // 4. FAILED followed by linked retry COMPLETED so retryOf linkage is verified in JobDetails.
        JobCoordinator.Submission<String> failThenSucceed = new JobCoordinator.Submission<>(
                new JobCoordinator.Operation("Save Settings", List.of(), List.of("settings.json"), Optional.empty()),
                context -> JobCoordinator.Result.failed("Could not write settings.", List.of(
                        new JobCoordinator.Diagnostic("IO_WRITE", "Disk full", Optional.of("C:\\settings.json")))),
                (attempt, result) -> {
                }, Optional.of(() -> new JobCoordinator.Submission<>(
                        new JobCoordinator.Operation("Save Settings", List.of(), List.of("settings.json"),
                                Optional.empty()),
                        context -> JobCoordinator.Result.completed("ok", "Settings saved.",
                                List.of("Settings published"), List.of()),
                        (attempt, result) -> {
                        }, Optional.empty())));
        assertTrue(jobs.submit(failThenSucceed).admitted());
        worker.runNextAsync().join();
        drain(publication);

        ActivityRecord failed = feedback.frame().activities().getLast();
        assertEquals(Severity.FAILURE, failed.severity());
        assertEquals(Disposition.FAILED, failed.disposition());
        assertEquals(new JobDetails(4L, Optional.empty(), List.of(), List.of("settings.json"),
                Optional.empty(), List.of(), List.of("IO_WRITE"), true), failed.jobDetails().orElseThrow());

        assertTrue(jobs.retry(new JobCoordinator.AttemptId(4L)).admitted());
        worker.runNextAsync().join();
        drain(publication);

        ActivityRecord retried = feedback.frame().activities().getLast();
        assertEquals(Severity.SUCCESS, retried.severity());
        assertEquals(Disposition.COMPLETED, retried.disposition());
        assertEquals(Optional.of(4L), retried.jobDetails().orElseThrow().retryOf());
        assertEquals(5L, retried.jobDetails().orElseThrow().attemptId());
    }

    /**
     * Newly settled terminal attempts request one Project reconciliation and publish feedback once; repeated terminal
     * frames from shutdown and resume suppress duplicate feedback and skip redundant Project reconciliation.
     */
    @Test
    void repeatedTerminalFramesSuppressDuplicateFeedbackAndSkipProjectReconciliation() throws Exception {
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor publication = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker, publication);
        WorkbenchFeedback feedback = new WorkbenchFeedback(CLOCK);
        ScriptedFeedbackHost host = new ScriptedFeedbackHost();
        WorkbenchFeedbackCoordinator coordinator = new WorkbenchFeedbackCoordinator(jobs, feedback, host);
        jobs.observe(coordinator::onJobFrame);
        drain(publication);

        assertTrue(jobs.submit(new JobCoordinator.Submission<>(
                new JobCoordinator.Operation("Open Project", List.of("bad.jbs2bg"), List.of(), Optional.empty()),
                context -> JobCoordinator.Result.failed("Open failed.", List.of()),
                (attempt, result) -> {
                }, Optional.empty())).admitted());
        publication.runNext(); // RUNNING
        int surfacesBeforeTerminal = host.jobSurfaces().size();
        worker.runNextAsync().join();
        drain(publication); // Terminal FAILED frame

        assertEquals(surfacesBeforeTerminal + 1, host.jobSurfaces().size());
        assertTrue(host.lastJobSurface().projection().reconcileProject());
        assertFalse(host.lastJobSurface().projection().globalActionsBlocked());
        assertEquals(1, host.feedbackFrames().size());
        assertEquals(1, feedback.frame().activities().size());
        assertEquals(1, host.failureDialogs().size());

        // Request shutdown while idle: re-emits the same terminal attempt with shutdownRequested = true.
        assertEquals(JobCoordinator.ShutdownResponse.READY, jobs.requestShutdown());
        drain(publication);

        assertEquals(surfacesBeforeTerminal + 2, host.jobSurfaces().size());
        assertFalse(host.lastJobSurface().projection().reconcileProject());
        assertTrue(host.lastJobSurface().projection().globalActionsBlocked());
        assertEquals(1, host.feedbackFrames().size());
        assertEquals(1, feedback.frame().activities().size());
        assertEquals(1, host.failureDialogs().size());

        // Resume after shutdown: re-emits the same terminal attempt with shutdownRequested = false.
        assertTrue(jobs.resumeAfterShutdown());
        drain(publication);

        assertEquals(surfacesBeforeTerminal + 3, host.jobSurfaces().size());
        assertFalse(host.lastJobSurface().projection().reconcileProject());
        assertFalse(host.lastJobSurface().projection().globalActionsBlocked());
        assertEquals(1, host.feedbackFrames().size());
        assertEquals(1, feedback.frame().activities().size());
        assertEquals(1, host.failureDialogs().size());
    }

    /**
     * Failure dialogs format structured diagnostics or fall back to summary when none exist, include RETRY only when
     * eligible (factory retained, idle, and shutdown not requested), and dispatch a linked retry only on RETRY.
     */
    @Test
    void failureDialogFormatsDiagnosticsOrFallsBackToSummaryAndRespectsRetryEligibility() throws Exception {
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor publication = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker, publication);
        WorkbenchFeedback feedback = new WorkbenchFeedback(CLOCK);
        ScriptedFeedbackHost host = new ScriptedFeedbackHost();
        WorkbenchFeedbackCoordinator coordinator = new WorkbenchFeedbackCoordinator(jobs, feedback, host);
        jobs.observe(coordinator::onJobFrame);
        drain(publication);

        // 1. Multiple diagnostics (with and without details) + non-retryable -> RETRY omitted; summary/title exact.
        assertTrue(jobs.submit(new JobCoordinator.Submission<>(
                new JobCoordinator.Operation("Open Project", List.of("a.jbs2bg"), List.of(), Optional.empty()),
                context -> JobCoordinator.Result.failed("Project could not be opened.", List.of(
                        new JobCoordinator.Diagnostic("CODE_1", "First message", Optional.of("detail line")),
                        new JobCoordinator.Diagnostic("CODE_2", "Second message", Optional.empty()))),
                (attempt, result) -> {
                }, Optional.empty())).admitted());
        worker.runNextAsync().join();
        drain(publication);

        assertEquals(1, host.failureDialogs().size());
        DialogSpec withDiagnostics = host.failureDialogs().getLast();
        assertEquals("Open Project failed", withDiagnostics.title());
        assertEquals("Project could not be opened.", withDiagnostics.message());
        assertEquals(Optional.of("CODE_1: First message" + System.lineSeparator() + "detail line"
                + System.lineSeparator() + "CODE_2: Second message"), withDiagnostics.details());
        assertFalse(withDiagnostics.actions().contains(DialogAction.RETRY));

        // 2. Empty diagnostics -> falls back to summary; retryable + CLOSE does NOT start a retry.
        AtomicReference<JobCoordinator.Submission<String>> retryableRef = new AtomicReference<>();
        JobCoordinator.Submission<String> retryableFailure = new JobCoordinator.Submission<>(
                new JobCoordinator.Operation("Export Output", List.of(), List.of("out"), Optional.empty()),
                context -> JobCoordinator.Result.failed("Export failed cleanly.", List.of()),
                (attempt, result) -> {
                }, Optional.of(retryableRef::get));
        retryableRef.set(retryableFailure);
        host.answerFailureWith(DialogAction.CLOSE);
        assertTrue(jobs.submit(retryableFailure).admitted());
        worker.runNextAsync().join();
        drain(publication);

        DialogSpec summaryFallback = host.failureDialogs().getLast();
        assertEquals("Export Output failed", summaryFallback.title());
        assertEquals(Optional.of("Export failed cleanly."), summaryFallback.details());
        assertTrue(summaryFallback.actions().contains(DialogAction.RETRY));
        assertFalse(jobs.frame().active());

        // 3. Retryable failure answered with RETRY dispatches a linked attempt.
        JobCoordinator.Submission<String> failThenSucceed = new JobCoordinator.Submission<>(
                new JobCoordinator.Operation("Save Settings", List.of(), List.of("settings.json"), Optional.empty()),
                context -> JobCoordinator.Result.failed("Temporary write error.", List.of()),
                (attempt, result) -> {
                }, Optional.of(() -> new JobCoordinator.Submission<>(
                        new JobCoordinator.Operation("Save Settings", List.of(), List.of("settings.json"),
                                Optional.empty()),
                        context -> JobCoordinator.Result.completed("ok", "Saved.", List.of("Saved"), List.of()),
                        (attempt, result) -> {
                        }, Optional.empty())));
        host.answerFailureWith(DialogAction.RETRY);
        assertTrue(jobs.submit(failThenSucceed).admitted());
        long failedAttemptId = jobs.frame().attempt().orElseThrow().id().value();
        worker.runNextAsync().join();
        drain(publication);

        assertTrue(jobs.frame().active());
        assertEquals(Optional.of(new JobCoordinator.AttemptId(failedAttemptId)),
                jobs.frame().attempt().orElseThrow().retryOf());
        worker.runNextAsync().join();
        drain(publication);
        assertFalse(jobs.frame().active());

        // 4. Retryable failure settling during pending shutdown omits RETRY and ignores a host returning RETRY.
        AtomicReference<JobCoordinator.Submission<String>> shutdownRetryable = new AtomicReference<>();
        JobCoordinator.Submission<String> failDuringShutdown = new JobCoordinator.Submission<>(
                new JobCoordinator.Operation("Synthetic export", List.of(), List.of(), Optional.empty()),
                context -> {
                    assertTrue(context.beginCommit("Installing export"));
                    assertEquals(JobCoordinator.ShutdownResponse.WAITING_FOR_JOB, jobs.requestShutdown());
                    return JobCoordinator.Result.failed("Export failed.", List.of());
                },
                (attempt, result) -> {
                }, Optional.of(shutdownRetryable::get));
        shutdownRetryable.set(failDuringShutdown);
        host.answerFailureWith(DialogAction.RETRY);
        assertTrue(jobs.submit(failDuringShutdown).admitted());
        worker.runNextAsync().join();
        drain(publication);

        DialogSpec shutdownSpec = host.failureDialogs().getLast();
        assertFalse(shutdownSpec.actions().contains(DialogAction.RETRY));
        assertFalse(jobs.frame().active());
        assertTrue(jobs.frame().shutdownRequested());
    }

    /**
     * Activity selection tracks retry eligibility across null/non-job records, active jobs, shutdown/resume, bounded
     * history eviction (> 16 failures), and explicit Activity Retry dispatch.
     */
    @Test
    void activitySelectionTracksRetryEligibilityAcrossActiveJobsShutdownNonJobRecordsAndEviction() throws Exception {
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor publication = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker, publication);
        WorkbenchFeedback feedback = new WorkbenchFeedback(CLOCK);
        ScriptedFeedbackHost host = new ScriptedFeedbackHost();
        WorkbenchFeedbackCoordinator coordinator = new WorkbenchFeedbackCoordinator(jobs, feedback, host);
        jobs.observe(coordinator::onJobFrame);
        drain(publication);

        // 1. Selecting null or a non-job Activity record disables Retry and makes retrySelectedActivity a no-op.
        coordinator.selectActivity(null);
        assertEquals(new RetryControl(true,
                "Select a retryable failed Activity record while no operation is active."),
                host.retryControls().getLast());
        coordinator.retrySelectedActivity();
        assertFalse(jobs.frame().active());
        assertTrue(host.feedbackFrames().isEmpty());

        ActivityRecord nonJobRecord = feedback.publish(new Notification(
                "New Project", Severity.SUCCESS, "New Project created.", Disposition.COMPLETED))
                .activities().getLast();
        coordinator.selectActivity(nonJobRecord);
        assertEquals(new RetryControl(true,
                "Select a retryable failed Activity record while no operation is active."),
                host.retryControls().getLast());
        coordinator.retrySelectedActivity();
        assertFalse(jobs.frame().active());

        // 2. Selecting a retryable failed Activity enables Retry with exact linked-attempt help.
        AtomicReference<JobCoordinator.Submission<String>> probeRef = new AtomicReference<>();
        JobCoordinator.Submission<String> failingProbe = new JobCoordinator.Submission<>(
                new JobCoordinator.Operation("Retry history probe", List.of(), List.of(), Optional.empty()),
                context -> JobCoordinator.Result.failed("Probe failed.", List.of()),
                (attempt, result) -> {
                }, Optional.of(probeRef::get));
        probeRef.set(failingProbe);

        assertTrue(jobs.submit(failingProbe).admitted());
        worker.runNextAsync().join();
        drain(publication);

        ActivityRecord oldestActivity = feedback.frame().activities().getLast();
        long oldestId = oldestActivity.jobDetails().orElseThrow().attemptId();
        assertTrue(oldestActivity.jobDetails().orElseThrow().retryAvailable());
        coordinator.selectActivity(oldestActivity);
        assertEquals(new RetryControl(false,
                "Starts a new attempt linked to attempt " + oldestId + " with freshly captured inputs."),
                host.retryControls().getLast());

        // 3. Shutdown disables Retry in onJobFrame; resume re-enables it for the tracked selection.
        assertEquals(JobCoordinator.ShutdownResponse.READY, jobs.requestShutdown());
        drain(publication);
        assertEquals(new RetryControl(true,
                "Select a retryable failed Activity record while no operation is active."),
                host.lastJobSurface().projection().retryControl());

        assertTrue(jobs.resumeAfterShutdown());
        drain(publication);
        assertEquals(new RetryControl(false,
                "Starts a new attempt linked to attempt " + oldestId + " with freshly captured inputs."),
                host.lastJobSurface().projection().retryControl());

        // 4. An active job disables Retry in onJobFrame; settling re-enables it while still retained.
        assertTrue(jobs.submit(failingProbe).admitted());
        publication.runNext(); // RUNNING
        assertTrue(host.lastJobSurface().projection().retryControl().disabled());
        worker.runNextAsync().join();
        drain(publication);
        assertFalse(host.lastJobSurface().projection().retryControl().disabled());

        // 5. Clicking retrySelectedActivity launches a linked attempt for the currently selected Activity.
        coordinator.retrySelectedActivity();
        publication.runNext(); // RUNNING retry attempt
        assertTrue(jobs.frame().active());
        assertEquals(Optional.of(new JobCoordinator.AttemptId(oldestId)),
                jobs.frame().attempt().orElseThrow().retryOf());
        worker.runNextAsync().join();
        drain(publication);

        // 6. Evicting the oldest retry factory (> 16 failures) disables Retry even though historical retryAvailable is true.
        JobCoordinator.AttemptId oldestAttempt = new JobCoordinator.AttemptId(oldestId);
        int iterations = 0;
        while (jobs.isRetryAvailable(oldestAttempt)) {
            assertTrue(jobs.submit(failingProbe).admitted());
            worker.runNextAsync().join();
            drain(publication);
            iterations++;
            assertTrue(iterations <= 64, "retry history did not evict oldest factory");
        }
        assertTrue(oldestActivity.jobDetails().orElseThrow().retryAvailable());
        assertFalse(jobs.isRetryAvailable(oldestAttempt));
        assertTrue(host.lastJobSurface().projection().retryControl().disabled());
        coordinator.selectActivity(oldestActivity);
        assertEquals(new RetryControl(true,
                "Select a retryable failed Activity record while no operation is active."),
                host.retryControls().getLast());
        // Even if retrySelectedActivity is invoked programmatically after eviction, it refuses cleanly.
        coordinator.retrySelectedActivity();
        assertEquals(new WorkbenchFeedback.StatusProjection(
                Severity.INFORMATION, "Retry is not available", "Cancelled"), feedback.frame().status());
        assertEquals(new RetryControl(true, "Retry is not available"), host.retryControls().getLast());
    }

    /**
     * Dynamically refused retries from both Activity Retry and failure-dialog RETRY publish INFORMATION/CANCELLED
     * status notifications with the refusal reason and update RetryControl help only when the refused attempt is
     * currently selected.
     */
    @Test
    void refusedRetryPublishesStatusAndUpdatesRetryHelpOnlyWhenRefusedAttemptIsSelected() throws Exception {
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor publication = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker, publication);
        WorkbenchFeedback feedback = new WorkbenchFeedback(CLOCK);
        ScriptedFeedbackHost host = new ScriptedFeedbackHost();
        WorkbenchFeedbackCoordinator coordinator = new WorkbenchFeedbackCoordinator(jobs, feedback, host);
        jobs.observe(coordinator::onJobFrame);
        drain(publication);

        // 1. Dynamically refused Activity Retry keeps button enabled while surfacing refusal reason in status & help.
        AtomicReference<Optional<String>> unavailable = new AtomicReference<>(Optional.empty());
        JobCoordinator.RetryFactory<String> dynamicFactory = new JobCoordinator.RetryFactory<>() {
            @Override
            public JobCoordinator.Submission<String> recapture() {
                return new JobCoordinator.Submission<>(
                        new JobCoordinator.Operation("Save Settings", List.of(), List.of("settings.json"),
                                Optional.empty()),
                        context -> JobCoordinator.Result.completed("ok", "Saved.", List.of("Saved"), List.of()),
                        (attempt, result) -> {
                        }, Optional.empty());
            }

            @Override
            public Optional<String> unavailableReason() {
                return unavailable.get();
            }
        };
        assertTrue(jobs.submit(new JobCoordinator.Submission<>(
                new JobCoordinator.Operation("Save Settings", List.of(), List.of("settings.json"), Optional.empty()),
                context -> JobCoordinator.Result.failed("Could not save settings.", List.of()),
                (attempt, result) -> {
                }, Optional.of(dynamicFactory))).admitted());
        worker.runNextAsync().join();
        drain(publication);

        ActivityRecord firstFailed = feedback.frame().activities().getLast();
        int activitiesBeforeRefusal = feedback.frame().activities().size();
        Optional<WorkbenchFeedback.InfoBar> infoBarBeforeRefusal = feedback.frame().infoBar();
        coordinator.selectActivity(firstFailed);
        assertFalse(host.retryControls().getLast().disabled());

        String cleanReason = "Settings have no unsaved changes to save.";
        unavailable.set(Optional.of(cleanReason));
        coordinator.retrySelectedActivity();

        assertEquals(activitiesBeforeRefusal, feedback.frame().activities().size());
        assertEquals(infoBarBeforeRefusal, feedback.frame().infoBar());
        assertEquals(new WorkbenchFeedback.StatusProjection(Severity.INFORMATION, cleanReason, "Cancelled"),
                feedback.frame().status());
        assertEquals(feedback.frame(), host.feedbackFrames().getLast());
        assertEquals(new RetryControl(false, cleanReason), host.retryControls().getLast());

        // 2. Dynamically refused failure-dialog RETRY when a DIFFERENT Activity is selected publishes status without
        // overwriting the other selection's RetryControl.
        String secondReason = "Draft was reverted before retry.";
        JobCoordinator.RetryFactory<String> alwaysRefused = new JobCoordinator.RetryFactory<>() {
            @Override
            public JobCoordinator.Submission<String> recapture() {
                throw new AssertionError("recapture must not run when unavailableReason is present");
            }

            @Override
            public Optional<String> unavailableReason() {
                return Optional.of(secondReason);
            }
        };
        host.answerFailureWith(DialogAction.RETRY);
        int retryControlsBeforeDialog = host.retryControls().size();
        assertTrue(jobs.submit(new JobCoordinator.Submission<>(
                new JobCoordinator.Operation("Save Settings", List.of(), List.of("settings.json"), Optional.empty()),
                context -> JobCoordinator.Result.failed("Write failed.", List.of()),
                (attempt, result) -> {
                }, Optional.of(alwaysRefused))).admitted());
        worker.runNextAsync().join();
        drain(publication);

        assertEquals(new WorkbenchFeedback.StatusProjection(Severity.INFORMATION, secondReason, "Cancelled"),
                feedback.frame().status());
        // firstFailed remained selected, NOT this second attempt, so renderRetryControl must not have been overwritten.
        assertEquals(retryControlsBeforeDialog, host.retryControls().size());

        // 3. Dynamically refused failure-dialog RETRY when the refused attempt IS selected updates RetryControl too.
        String thirdReason = "No pending edits remain.";
        JobCoordinator.RetryFactory<String> thirdRefused = new JobCoordinator.RetryFactory<>() {
            @Override
            public JobCoordinator.Submission<String> recapture() {
                throw new AssertionError("recapture must not run when unavailableReason is present");
            }

            @Override
            public Optional<String> unavailableReason() {
                return Optional.of(thirdReason);
            }
        };
        host.onNextFeedback(frame -> coordinator.selectActivity(frame.activities().getLast()));
        host.answerFailureWith(DialogAction.RETRY);
        assertTrue(jobs.submit(new JobCoordinator.Submission<>(
                new JobCoordinator.Operation("Save Settings", List.of(), List.of("settings.json"), Optional.empty()),
                context -> JobCoordinator.Result.failed("Write failed again.", List.of()),
                (attempt, result) -> {
                }, Optional.of(thirdRefused))).admitted());
        worker.runNextAsync().join();
        drain(publication);

        assertEquals(new WorkbenchFeedback.StatusProjection(Severity.INFORMATION, thirdReason, "Cancelled"),
                feedback.frame().status());
        assertEquals(new RetryControl(false, thirdReason), host.retryControls().getLast());

        // 4. Refused Activity Retry after shutdown sets RetryControl disabled=true alongside the refusal reason.
        assertEquals(JobCoordinator.ShutdownResponse.READY, jobs.requestShutdown());
        drain(publication);
        coordinator.retrySelectedActivity();

        assertEquals(new WorkbenchFeedback.StatusProjection(Severity.INFORMATION, "Application shutdown", "Cancelled"),
                feedback.frame().status());
        assertEquals(new RetryControl(true, "Application shutdown"), host.retryControls().getLast());
    }

    /**
     * Clicking RETRY in a failure dialog under inline publication or inline worker execution keeps the inner retry
     * attempt's active or terminal surface authoritative and never overwrites it with the outer failed frame.
     */
    @Test
    void inlineFailureDialogRetryNeverOverwritesInnerAttemptWithOuterStaleProjection() {
        // 1. Inline worker + inline publication: inner retry succeeds inline; final surface & feedback are attempt 2.
        JobCoordinator inline = inlineJobs();
        WorkbenchFeedback inlineFeedback = new WorkbenchFeedback(CLOCK);
        ScriptedFeedbackHost inlineHost = new ScriptedFeedbackHost();
        WorkbenchFeedbackCoordinator inlineCoordinator =
                new WorkbenchFeedbackCoordinator(inline, inlineFeedback, inlineHost);
        inline.observe(inlineCoordinator::onJobFrame);

        AtomicBoolean retried = new AtomicBoolean();
        JobCoordinator.Submission<String> failThenPass = new JobCoordinator.Submission<>(
                new JobCoordinator.Operation("Save Project", List.of(), List.of("p.jbs2bg"), Optional.empty()),
                context -> JobCoordinator.Result.failed("First write failed.", List.of()),
                (attempt, result) -> {
                }, Optional.of(() -> {
                    retried.set(true);
                    return new JobCoordinator.Submission<>(
                            new JobCoordinator.Operation("Save Project", List.of(), List.of("p.jbs2bg"),
                                    Optional.empty()),
                            context -> JobCoordinator.Result.completed("ok", "Retry write succeeded.",
                                    List.of("Project saved"), List.of()),
                            (attempt, result) -> {
                            }, Optional.empty());
                }));
        inlineHost.answerFailureWith(DialogAction.RETRY);
        assertTrue(inline.submit(failThenPass).admitted());

        assertTrue(retried.get());
        assertEquals(1, inlineHost.failureDialogs().size());
        assertEquals(2L, inlineHost.lastJobSurface().frame().attempt().orElseThrow().id().value());
        assertEquals(JobCoordinator.Lifecycle.COMPLETED,
                inlineHost.lastJobSurface().frame().attempt().orElseThrow().lifecycle());
        assertTrue(inlineHost.lastJobSurface().projection().reconcileProject());
        assertEquals(2, inlineFeedback.frame().activities().size());
        assertEquals("Retry write succeeded.", inlineFeedback.frame().status().message());
        assertEquals(Optional.of(1L),
                inlineFeedback.frame().activities().getLast().jobDetails().orElseThrow().retryOf());

        // 2. Manual worker + inline publication: inner retry stays active after dialog returns; active controls win.
        ManualExecutor manualWorker = new ManualExecutor();
        JobCoordinator inlinePublication = new JobCoordinator(manualWorker, Runnable::run, CLOCK,
                (delay, action) -> () -> {
                }, failure -> {
            throw new AssertionError("Unexpected callback failure", failure);
        });
        WorkbenchFeedback activeFeedback = new WorkbenchFeedback(CLOCK);
        ScriptedFeedbackHost activeHost = new ScriptedFeedbackHost();
        WorkbenchFeedbackCoordinator activeCoordinator =
                new WorkbenchFeedbackCoordinator(inlinePublication, activeFeedback, activeHost);
        inlinePublication.observe(activeCoordinator::onJobFrame);

        activeHost.answerFailureWith(DialogAction.RETRY);
        assertTrue(inlinePublication.submit(failThenPass).admitted());
        manualWorker.runNext(); // Attempt 1 fails -> dialog clicks RETRY -> Attempt 2 admitted & stays active

        assertTrue(inlinePublication.frame().active());
        assertEquals(2L, activeHost.lastJobSurface().frame().attempt().orElseThrow().id().value());
        assertTrue(activeHost.lastJobSurface().projection().globalActionsBlocked());
        assertFalse(activeHost.lastJobSurface().projection().reconcileProject());
        assertTrue(activeHost.lastJobSurface().projection().activeJob().isPresent());
        assertEquals("Save Project — Starting Save Project",
                activeHost.lastJobSurface().projection().activeJob().orElseThrow().statusText());
        assertFalse(activeHost.lastJobSurface().projection().cancelControl().disabled());
    }

    /**
     * Synchronous Project outcomes map every Intent (including null) and clean, non-error, and ERROR diagnostic
     * frames (singular and plural) to exact InfoBar, Activity, and status projections.
     */
    @Test
    void publishProjectOutcomeProjectsAllIntentsDiagnosticSeveritiesAndPluralization() {
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor publication = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker, publication);
        WorkbenchFeedback feedback = new WorkbenchFeedback(CLOCK);
        ScriptedFeedbackHost host = new ScriptedFeedbackHost();
        WorkbenchFeedbackCoordinator coordinator = new WorkbenchFeedbackCoordinator(jobs, feedback, host);

        assertThrows(NullPointerException.class,
                () -> coordinator.publishProjectOutcome(WorkbenchProjectFlow.Intent.NEW, null));

        // 1. Clean frames across every Intent value plus null.
        record ExpectedIntent(WorkbenchProjectFlow.Intent intent, String operation, String completedText) {
        }
        List<ExpectedIntent> intents = List.of(
                new ExpectedIntent(WorkbenchProjectFlow.Intent.NEW, "New Project", "New Project created"),
                new ExpectedIntent(WorkbenchProjectFlow.Intent.OPEN, "Open Project", "Project opened"),
                new ExpectedIntent(WorkbenchProjectFlow.Intent.SAVE, "Save Project", "Project saved"),
                new ExpectedIntent(WorkbenchProjectFlow.Intent.SAVE_AS, "Save Project", "Project saved"),
                new ExpectedIntent(WorkbenchProjectFlow.Intent.IMPORT_BODYSLIDE,
                        "Import BodySlide Presets", "BodySlide presets imported"),
                new ExpectedIntent(WorkbenchProjectFlow.Intent.CLOSE, "Close Project", "Project closed"),
                new ExpectedIntent(null, "Project operation", "Project operation completed"));

        long sequence = 1L;
        for (ExpectedIntent expected : intents) {
            int feedbackCountBefore = host.feedbackFrames().size();
            coordinator.publishProjectOutcome(expected.intent(), projectFrame(sequence++, List.of()));

            assertEquals(feedbackCountBefore + 1, host.feedbackFrames().size());
            WorkbenchFeedback.Frame frame = host.feedbackFrames().getLast();
            assertEquals(feedback.frame(), frame);
            String expectedMessage = expected.completedText() + ".";
            WorkbenchFeedback.InfoBar infoBar = frame.infoBar().orElseThrow();
            assertEquals(Severity.SUCCESS, infoBar.severity());
            assertEquals(expectedMessage, infoBar.message());
            ActivityRecord activity = frame.activities().getLast();
            assertEquals(expected.operation(), activity.operation());
            assertEquals(Severity.SUCCESS, activity.severity());
            assertEquals(Disposition.COMPLETED, activity.disposition());
            assertEquals(expectedMessage, activity.message());
            assertTrue(activity.jobDetails().isEmpty());
            assertEquals(new WorkbenchFeedback.StatusProjection(Severity.SUCCESS, expectedMessage, "Completed"),
                    frame.status());
        }

        // 2. Non-error diagnostics: singular (1 diagnostic) and plural (2 diagnostics), including INFO-only.
        SourceLocation location = new SourceLocation(
                Optional.empty(), Optional.empty(), OptionalInt.empty(), OptionalInt.empty());
        ProjectDiagnostic warning1 = new ProjectDiagnostic(
                "WARN_1", DiagnosticSeverity.WARNING, location, "First warning");
        ProjectDiagnostic info1 = new ProjectDiagnostic(
                "INFO_1", DiagnosticSeverity.INFO, location, "Informational note");
        ProjectDiagnostic error1 = new ProjectDiagnostic(
                "ERR_1", DiagnosticSeverity.ERROR, location, "First error");

        coordinator.publishProjectOutcome(WorkbenchProjectFlow.Intent.OPEN,
                projectFrame(sequence++, List.of(warning1)));
        WorkbenchFeedback.Frame singleWarning = host.feedbackFrames().getLast();
        assertEquals("Project opened with 1 diagnostic.", singleWarning.infoBar().orElseThrow().message());
        assertEquals(Severity.WARNING, singleWarning.infoBar().orElseThrow().severity());
        assertEquals("Open Project", singleWarning.activities().getLast().operation());
        assertEquals(Disposition.COMPLETED_WITH_ISSUES, singleWarning.activities().getLast().disposition());
        assertEquals(new WorkbenchFeedback.StatusProjection(
                Severity.WARNING, "Project opened with 1 diagnostic.", "Completed with issues"),
                singleWarning.status());

        coordinator.publishProjectOutcome(WorkbenchProjectFlow.Intent.IMPORT_BODYSLIDE,
                projectFrame(sequence++, List.of(warning1, info1)));
        WorkbenchFeedback.Frame pluralWarnings = host.feedbackFrames().getLast();
        assertEquals("BodySlide presets imported with 2 diagnostics.",
                pluralWarnings.infoBar().orElseThrow().message());
        assertEquals(Severity.WARNING, pluralWarnings.infoBar().orElseThrow().severity());
        assertEquals("Import BodySlide Presets", pluralWarnings.activities().getLast().operation());
        assertEquals(Disposition.COMPLETED_WITH_ISSUES, pluralWarnings.activities().getLast().disposition());

        // 3. ERROR diagnostics: singular (1 diagnostic) and plural mixed (2 diagnostics), plus null intent.
        coordinator.publishProjectOutcome(WorkbenchProjectFlow.Intent.SAVE_AS,
                projectFrame(sequence++, List.of(error1)));
        WorkbenchFeedback.Frame singleError = host.feedbackFrames().getLast();
        assertEquals("Save Project failed with 1 diagnostic.", singleError.infoBar().orElseThrow().message());
        assertEquals(Severity.FAILURE, singleError.infoBar().orElseThrow().severity());
        assertEquals("Save Project", singleError.activities().getLast().operation());
        assertEquals(Disposition.FAILED, singleError.activities().getLast().disposition());
        assertEquals(new WorkbenchFeedback.StatusProjection(
                Severity.FAILURE, "Save Project failed with 1 diagnostic.", "Failed"),
                singleError.status());

        coordinator.publishProjectOutcome(null, projectFrame(sequence++, List.of(warning1, error1)));
        WorkbenchFeedback.Frame mixedError = host.feedbackFrames().getLast();
        assertEquals("Project operation failed with 2 diagnostics.", mixedError.infoBar().orElseThrow().message());
        assertEquals(Severity.FAILURE, mixedError.infoBar().orElseThrow().severity());
        assertEquals("Project operation", mixedError.activities().getLast().operation());
        assertEquals(Disposition.FAILED, mixedError.activities().getLast().disposition());
    }

    /**
     * Synchronous Project cancellations publish INFORMATION/CANCELLED Activity and status without an InfoBar across
     * every Intent value plus null.
     */
    @Test
    void publishProjectCancellationPublishesActivityWithoutInfoBarForAllIntentsAndNull() {
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor publication = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker, publication);
        WorkbenchFeedback feedback = new WorkbenchFeedback(CLOCK);
        ScriptedFeedbackHost host = new ScriptedFeedbackHost();
        WorkbenchFeedbackCoordinator coordinator = new WorkbenchFeedbackCoordinator(jobs, feedback, host);

        record ExpectedCancellation(WorkbenchProjectFlow.Intent intent, String operation) {
        }
        List<ExpectedCancellation> intents = List.of(
                new ExpectedCancellation(WorkbenchProjectFlow.Intent.NEW, "New Project"),
                new ExpectedCancellation(WorkbenchProjectFlow.Intent.OPEN, "Open Project"),
                new ExpectedCancellation(WorkbenchProjectFlow.Intent.SAVE, "Save Project"),
                new ExpectedCancellation(WorkbenchProjectFlow.Intent.SAVE_AS, "Save Project"),
                new ExpectedCancellation(WorkbenchProjectFlow.Intent.IMPORT_BODYSLIDE, "Import BodySlide Presets"),
                new ExpectedCancellation(WorkbenchProjectFlow.Intent.CLOSE, "Close Project"),
                new ExpectedCancellation(null, "Project operation"));

        for (ExpectedCancellation expected : intents) {
            // Seed an InfoBar first to verify publishActivity clears/omits the Workbench InfoBar on cancellation.
            feedback.publish(new Notification("Seed", Severity.SUCCESS, "Seeded.", Disposition.COMPLETED));
            int feedbackCountBefore = host.feedbackFrames().size();

            coordinator.publishProjectCancellation(expected.intent());

            assertEquals(feedbackCountBefore + 1, host.feedbackFrames().size());
            WorkbenchFeedback.Frame frame = host.feedbackFrames().getLast();
            assertEquals(feedback.frame(), frame);
            assertTrue(frame.infoBar().isEmpty());
            String expectedMessage = expected.operation() + " cancelled.";
            ActivityRecord activity = frame.activities().getLast();
            assertEquals(expected.operation(), activity.operation());
            assertEquals(Severity.INFORMATION, activity.severity());
            assertEquals(Disposition.CANCELLED, activity.disposition());
            assertEquals(expectedMessage, activity.message());
            assertTrue(activity.jobDetails().isEmpty());
            assertEquals(new WorkbenchFeedback.StatusProjection(
                    Severity.INFORMATION, expectedMessage, "Cancelled"), frame.status());
        }
    }

    /** Builds a minimal real Project frame carrying the supplied diagnostics. */
    private static WorkbenchProjectFlow.Frame projectFrame(long sequence, List<ProjectDiagnostic> diagnostics) {
        ProjectSnapshot snapshot = new ProjectSnapshot(
                List.of(), List.of(), List.of(), Optional.empty(), false, ProjectLifecycleStatus.UNTITLED);
        return new WorkbenchProjectFlow.Frame(sequence, 1L, snapshot, diagnostics, "BS2BG Preview", false);
    }

    /** One recorded renderJobSurface invocation paired with the committed JobCoordinator frame. */
    private record RecordedSurface(JobCoordinator.Frame frame, JobSurfaceProjection projection) {
    }

    /** Scripted JavaFX-free adapter for {@link WorkbenchFeedbackCoordinator.Host}. */
    private static final class ScriptedFeedbackHost implements WorkbenchFeedbackCoordinator.Host {
        private final List<RecordedSurface> jobSurfaces = new ArrayList<>();
        private final List<RetryControl> retryControls = new ArrayList<>();
        private final List<WorkbenchFeedback.Frame> feedbackFrames = new ArrayList<>();
        private final List<DialogSpec> failureDialogs = new ArrayList<>();
        private final List<String> events = new ArrayList<>();
        private final Deque<DialogAction> failureAnswers = new ArrayDeque<>();
        private Consumer<WorkbenchFeedback.Frame> nextFeedbackHook;

        void answerFailureWith(DialogAction action) {
            failureAnswers.addLast(Objects.requireNonNull(action, "action"));
        }

        void onNextFeedback(Consumer<WorkbenchFeedback.Frame> hook) {
            nextFeedbackHook = Objects.requireNonNull(hook, "hook");
        }

        List<RecordedSurface> jobSurfaces() {
            return List.copyOf(jobSurfaces);
        }

        RecordedSurface lastJobSurface() {
            return jobSurfaces.getLast();
        }

        List<RetryControl> retryControls() {
            return List.copyOf(retryControls);
        }

        List<WorkbenchFeedback.Frame> feedbackFrames() {
            return List.copyOf(feedbackFrames);
        }

        List<DialogSpec> failureDialogs() {
            return List.copyOf(failureDialogs);
        }

        List<String> events() {
            return List.copyOf(events);
        }

        @Override
        public void renderJobSurface(JobCoordinator.Frame frame, JobSurfaceProjection projection) {
            Objects.requireNonNull(frame, "frame");
            Objects.requireNonNull(projection, "projection");
            jobSurfaces.add(new RecordedSurface(frame, projection));
            events.add("surface:seq=" + frame.sequence() + ",reconcile=" + projection.reconcileProject());
        }

        @Override
        public void renderRetryControl(RetryControl control) {
            Objects.requireNonNull(control, "control");
            retryControls.add(control);
            events.add("retryControl:disabled=" + control.disabled());
        }

        @Override
        public void renderFeedback(WorkbenchFeedback.Frame frame) {
            Objects.requireNonNull(frame, "frame");
            feedbackFrames.add(frame);
            events.add("feedback:rev=" + frame.revision());
            if (nextFeedbackHook != null) {
                Consumer<WorkbenchFeedback.Frame> hook = nextFeedbackHook;
                nextFeedbackHook = null;
                hook.accept(frame);
            }
        }

        @Override
        public DialogAction showFailureDialog(DialogSpec spec) {
            Objects.requireNonNull(spec, "spec");
            failureDialogs.add(spec);
            events.add("failureDialog:" + spec.title());
            return failureAnswers.isEmpty() ? DialogAction.CLOSE : failureAnswers.removeFirst();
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
            Objects.requireNonNull(unit, "unit");
            return shutdown;
        }

        @Override
        public void execute(Runnable command) {
            Objects.requireNonNull(command, "command").run();
        }
    }
}
