package com.asdasfa.jbs2bg.workbench;

import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;

import com.asdasfa.jbs2bg.project.DiagnosticSeverity;
import com.asdasfa.jbs2bg.workbench.jobs.JobCoordinator;

/**
 * Coordinates Workbench job-to-feedback projection, terminal-attempt deduplication, Activity selection tracking,
 * single-source retry eligibility and refusal reporting, failure-dialog dispatch, and synchronous Project outcome and
 * cancellation feedback behind a narrow {@link Host} port.
 * <p>
 * Completely JavaFX-free and free of Area-package references; every method executes on the serialized
 * presentation/publication lane and is not thread-safe across lanes.
 */
public final class WorkbenchFeedbackCoordinator {

    private static final String IDLE_CANCEL_HELP = "No cancellable operation is currently active.";
    private static final String CANCELLING_HELP = "Cancellation was accepted; waiting for a safe point.";
    private static final String FINISHING_CANCEL_HELP =
            "The operation is finishing an atomic commit and can no longer be cancelled.";
    private static final String DISABLED_RETRY_HELP =
            "Select a retryable failed Activity record while no operation is active.";
    private static final String DEFAULT_RETRY_REFUSAL = "Retry is not available";

    private final JobCoordinator jobs;
    private final WorkbenchFeedback feedback;
    private final Host host;
    private long renderedTerminalAttemptId;
    private WorkbenchFeedback.ActivityRecord selectedActivity;

    /**
     * Creates one window-scoped feedback coordinator.
     *
     * @param jobs     application-wide job coordinator owning admission, cancellation, retry retention, and shutdown
     * @param feedback durable Workbench feedback model owning InfoBar, Activity, and status projections
     * @param host     narrow shell port for job-surface controls, Retry updates, feedback rendering, and failure modals
     * @throws NullPointerException when an argument is null
     */
    public WorkbenchFeedbackCoordinator(JobCoordinator jobs, WorkbenchFeedback feedback, Host host) {
        this.jobs = Objects.requireNonNull(jobs, "jobs");
        this.feedback = Objects.requireNonNull(feedback, "feedback");
        this.host = Objects.requireNonNull(host, "host");
    }

    /**
     * Initializes shell job, Cancel, and Retry controls from the coordinator's current frame without reconciling
     * Project state or publishing terminal feedback.
     */
    public void initializeControls() {
        JobCoordinator.Frame frame = jobs.frame();
        host.renderJobSurface(frame, projectJobSurface(frame, false));
    }

    /**
     * Projects one committed {@link JobCoordinator.Frame} onto the shell job surface before publishing any newly
     * settled terminal feedback or presenting a failure dialog. Repeated frames carrying an already-settled attempt
     * skip redundant Project reconciliation and suppress duplicate feedback and failure modals.
     *
     * @param frame committed coordinator frame
     * @throws NullPointerException when {@code frame} is null
     */
    public void onJobFrame(JobCoordinator.Frame frame) {
        Objects.requireNonNull(frame, "frame");
        Optional<JobCoordinator.Attempt> current = frame.attempt();
        boolean newTerminal = current.isPresent()
                && current.orElseThrow().lifecycle().terminal()
                && current.orElseThrow().id().value() > renderedTerminalAttemptId;
        host.renderJobSurface(frame, projectJobSurface(frame, newTerminal));
        if (newTerminal) {
            JobCoordinator.Attempt terminal = current.orElseThrow();
            renderedTerminalAttemptId = terminal.id().value();
            publishTerminalJob(terminal, frame);
        }
    }

    /**
     * Tracks the currently selected Activity record and pushes the refreshed {@link RetryControl} state to the host.
     *
     * @param selected newly selected Activity record, or {@code null} when selection is cleared
     */
    public void selectActivity(WorkbenchFeedback.ActivityRecord selected) {
        selectedActivity = selected;
        host.renderRetryControl(projectRetryControl(jobs.frame()));
    }

    /**
     * Requests a coordinator-owned retry for the currently selected Activity record when it carries structured job
     * evidence, reporting any dynamic admission refusal through status and Retry accessible help.
     */
    public void retrySelectedActivity() {
        if (selectedActivity == null || selectedActivity.jobDetails().isEmpty())
            return;
        JobCoordinator.AttemptId attemptId = new JobCoordinator.AttemptId(
                selectedActivity.jobDetails().orElseThrow().attemptId());
        retryAttempt(attemptId, selectedActivity.operation());
    }

    /**
     * Publishes one synchronous Project outcome with validation/failure distinctions and a truthful terminal
     * disposition across InfoBar, durable Activity, and status.
     *
     * @param intent Project intent that produced {@code frame}, or {@code null} for an unspecified Project operation
     * @param frame  committed Project frame whose diagnostics determine severity, disposition, and message wording
     * @throws NullPointerException when {@code frame} is null
     */
    public void publishProjectOutcome(WorkbenchProjectFlow.Intent intent, WorkbenchProjectFlow.Frame frame) {
        Objects.requireNonNull(frame, "frame");
        OperationDescription operation = operationDescription(intent);
        long diagnosticCount = frame.diagnostics().size();
        boolean failed = frame.diagnostics().stream()
                .anyMatch(diagnostic -> diagnostic.getSeverity() == DiagnosticSeverity.ERROR);
        WorkbenchFeedback.Severity severity;
        WorkbenchFeedback.Disposition disposition;
        String message;
        if (failed) {
            severity = WorkbenchFeedback.Severity.FAILURE;
            disposition = WorkbenchFeedback.Disposition.FAILED;
            message = operation.name() + " failed with " + diagnosticSummary(diagnosticCount) + ".";
        } else if (diagnosticCount > 0) {
            severity = WorkbenchFeedback.Severity.WARNING;
            disposition = WorkbenchFeedback.Disposition.COMPLETED_WITH_ISSUES;
            message = operation.completedText() + " with " + diagnosticSummary(diagnosticCount) + ".";
        } else {
            severity = WorkbenchFeedback.Severity.SUCCESS;
            disposition = WorkbenchFeedback.Disposition.COMPLETED;
            message = operation.completedText() + ".";
        }
        host.renderFeedback(feedback.publish(new WorkbenchFeedback.Notification(
                operation.name(), severity, message, disposition)));
    }

    /**
     * Publishes an accepted chooser or confirmation cancellation to durable Activity and status without creating a
     * Workbench InfoBar or inventing a Project publication.
     *
     * @param intent cancelled Project intent, or {@code null} for an unspecified Project operation
     */
    public void publishProjectCancellation(WorkbenchProjectFlow.Intent intent) {
        OperationDescription operation = operationDescription(intent);
        host.renderFeedback(feedback.publishActivity(new WorkbenchFeedback.Notification(
                operation.name(), WorkbenchFeedback.Severity.INFORMATION,
                operation.name() + " cancelled.", WorkbenchFeedback.Disposition.CANCELLED)));
    }

    /** Publishes one newly settled terminal attempt and presents a failure modal only on FAILED. */
    private void publishTerminalJob(JobCoordinator.Attempt attempt, JobCoordinator.Frame frame) {
        TerminalOutcome outcome = switch (attempt.lifecycle()) {
            case COMPLETED -> new TerminalOutcome(
                    WorkbenchFeedback.Severity.SUCCESS, WorkbenchFeedback.Disposition.COMPLETED);
            case COMPLETED_WITH_ISSUES -> new TerminalOutcome(
                    WorkbenchFeedback.Severity.WARNING, WorkbenchFeedback.Disposition.COMPLETED_WITH_ISSUES);
            case CANCELLED -> new TerminalOutcome(
                    WorkbenchFeedback.Severity.INFORMATION, WorkbenchFeedback.Disposition.CANCELLED);
            case FAILED -> new TerminalOutcome(
                    WorkbenchFeedback.Severity.FAILURE, WorkbenchFeedback.Disposition.FAILED);
            case RUNNING, CANCELLING, FINISHING -> throw new IllegalArgumentException(
                    "Only terminal attempts can publish terminal feedback");
        };
        WorkbenchFeedback.JobDetails details = new WorkbenchFeedback.JobDetails(
                attempt.id().value(),
                attempt.retryOf().map(JobCoordinator.AttemptId::value),
                attempt.operation().sourceLabels(),
                attempt.operation().destinationLabels(),
                attempt.operation().capturedBasis(),
                attempt.effectsCommitted(),
                attempt.diagnostics().stream().map(JobCoordinator.Diagnostic::code).toList(),
                attempt.retryAvailable());
        WorkbenchFeedback.Notification notification = new WorkbenchFeedback.Notification(
                attempt.operation().name(), outcome.severity(), attempt.summary(), outcome.disposition());
        host.renderFeedback(feedback.publish(notification, Optional.of(details)));

        if (attempt.lifecycle() == JobCoordinator.Lifecycle.FAILED)
            showJobFailure(attempt, frame);
    }

    /** Formats failure details, applies the single retry-eligibility predicate, and dispatches Retry if chosen. */
    private void showJobFailure(JobCoordinator.Attempt attempt, JobCoordinator.Frame frame) {
        String details = attempt.diagnostics().isEmpty()
                ? attempt.summary()
                : String.join(System.lineSeparator(), attempt.diagnostics().stream()
                .map(diagnostic -> diagnostic.code() + ": " + diagnostic.message()
                        + diagnostic.details().map(value -> System.lineSeparator() + value).orElse(""))
                .toList());
        boolean retryable = isRetryEligible(attempt.id(), frame);
        WorkbenchFeedback.DialogSpec spec = WorkbenchFeedback.DialogSpec.failure(
                attempt.operation().name() + " failed", attempt.summary(), details, retryable);
        WorkbenchFeedback.DialogAction action = Objects.requireNonNull(
                host.showFailureDialog(spec), "showFailureDialog");
        if (action == WorkbenchFeedback.DialogAction.RETRY && retryable)
            retryAttempt(attempt.id(), attempt.operation().name());
    }

    /**
     * Dispatches one retry request and reports any refused admission consistently through status and, when the refused
     * attempt is currently selected in Activity, through {@link Host#renderRetryControl(RetryControl)}.
     */
    private void retryAttempt(JobCoordinator.AttemptId attemptId, String operationName) {
        JobCoordinator.Admission admission = jobs.retry(attemptId);
        if (!admission.admitted()) {
            String reason = admission.activeOperation().orElse(DEFAULT_RETRY_REFUSAL);
            host.renderFeedback(feedback.publishStatus(new WorkbenchFeedback.Notification(
                    "Retry " + operationName, WorkbenchFeedback.Severity.INFORMATION,
                    reason, WorkbenchFeedback.Disposition.CANCELLED)));
            if (selectedAttemptId().filter(attemptId::equals).isPresent())
                host.renderRetryControl(new RetryControl(!isRetryEligible(attemptId, jobs.frame()), reason));
        }
    }

    /** Returns the attempt identity of the currently tracked Activity selection, if any. */
    private Optional<JobCoordinator.AttemptId> selectedAttemptId() {
        if (selectedActivity == null)
            return Optional.empty();
        return selectedActivity.jobDetails().map(details -> new JobCoordinator.AttemptId(details.attemptId()));
    }

    /**
     * Single source of truth for retry eligibility across Activity Retry and failure dialogs.
     */
    private boolean isRetryEligible(JobCoordinator.AttemptId attemptId, JobCoordinator.Frame frame) {
        return !frame.active() && !frame.shutdownRequested() && jobs.isRetryAvailable(attemptId);
    }

    /** Builds the immutable job-surface projection for one coordinator frame. */
    private JobSurfaceProjection projectJobSurface(JobCoordinator.Frame frame, boolean reconcileProject) {
        boolean blocked = frame.active() || frame.shutdownRequested();
        Optional<ActiveJobProjection> activeJob = frame.active() && frame.attempt().isPresent()
                ? Optional.of(projectActiveJob(frame.attempt().orElseThrow()))
                : Optional.empty();
        return new JobSurfaceProjection(blocked, reconcileProject, activeJob, projectCancelControl(frame),
                projectRetryControl(frame));
    }

    /** Projects Activity Retry availability and accessible help from the single eligibility predicate. */
    private RetryControl projectRetryControl(JobCoordinator.Frame frame) {
        Optional<JobCoordinator.AttemptId> attemptId = selectedAttemptId();
        if (attemptId.isPresent() && isRetryEligible(attemptId.orElseThrow(), frame)) {
            return new RetryControl(false, "Starts a new attempt linked to attempt "
                    + attemptId.orElseThrow().value() + " with freshly captured inputs.");
        }
        return new RetryControl(true, DISABLED_RETRY_HELP);
    }

    /** Projects truthful active phase progress and status text without inventing percentages. */
    private static ActiveJobProjection projectActiveJob(JobCoordinator.Attempt attempt) {
        JobCoordinator.Progress progress = attempt.progress();
        OptionalDouble ratio;
        String progressText;
        if (progress.completedUnits().isPresent()) {
            long completed = progress.completedUnits().orElseThrow();
            long total = progress.totalUnits().orElseThrow();
            ratio = OptionalDouble.of((double) completed / (double) total);
            progressText = progress.percentage().orElseThrow() + "%";
        } else {
            ratio = OptionalDouble.empty();
            progressText = "indeterminate";
        }
        String accessibleHelp = attempt.operation().name() + ", " + progress.phase() + ", " + progressText + ".";
        String statusText = attempt.operation().name() + " — " + progress.phase()
                + (progress.percentage().isPresent() ? " — " + progress.percentage().orElseThrow() + "%" : "");
        return new ActiveJobProjection(ratio, accessibleHelp, statusText, accessibleHelp);
    }

    /** Projects Cancel availability and three-way active vs. idle accessible help. */
    private static CancelControl projectCancelControl(JobCoordinator.Frame frame) {
        if (!frame.active() || frame.attempt().isEmpty())
            return new CancelControl(true, IDLE_CANCEL_HELP);
        JobCoordinator.Attempt attempt = frame.attempt().orElseThrow();
        JobCoordinator.Progress progress = attempt.progress();
        String help = progress.cancellable()
                ? "Cancel " + attempt.operation().name() + " at its next safe point."
                : attempt.lifecycle() == JobCoordinator.Lifecycle.CANCELLING
                ? CANCELLING_HELP
                : FINISHING_CANCEL_HELP;
        return new CancelControl(!progress.cancellable(), help);
    }

    /**
     * Narrow shell port at the JavaFX/shell seam for job controls, feedback rendering, and failure modals. Every
     * method executes on the serialized presentation/publication lane.
     */
    public interface Host {

        /**
         * Updates dispatch gating, global command disablement, Project reconciliation or Area refresh, progress,
         * active status, Cancel, and Retry controls for one committed job frame.
         *
         * @param frame      committed coordinator frame
         * @param projection JavaFX-free projection of the job surface for {@code frame}
         */
        void renderJobSurface(JobCoordinator.Frame frame, JobSurfaceProjection projection);

        /**
         * Updates the Activity Retry button's disabled state and accessible help text.
         *
         * @param control projected Retry control state
         */
        void renderRetryControl(RetryControl control);

        /**
         * Renders one committed feedback frame into InfoBar, Activity, and status controls.
         *
         * @param frame committed feedback frame
         */
        void renderFeedback(WorkbenchFeedback.Frame frame);

        /**
         * Presents one typed failure modal and returns the user's chosen action.
         *
         * @param spec immutable failure-dialog specification
         * @return chosen dialog action
         */
        WorkbenchFeedback.DialogAction showFailureDialog(WorkbenchFeedback.DialogSpec spec);
    }

    /**
     * Immutable JavaFX-free projection of the Workbench job surface for one {@link JobCoordinator.Frame}.
     *
     * @param globalActionsBlocked whether New/Open/Save/Save As and Theme selection must be disabled
     * @param reconcileProject     true only on a newly settled terminal attempt when Project chrome must reconcile
     * @param activeJob            present while an admitted job is active; empty when idle or terminal
     * @param cancelControl        Cancel button disabled state and accessible help
     * @param retryControl         Activity Retry button disabled state and accessible help
     */
    public record JobSurfaceProjection(boolean globalActionsBlocked, boolean reconcileProject,
                                       Optional<ActiveJobProjection> activeJob, CancelControl cancelControl,
                                       RetryControl retryControl) {
        /** Rejects incomplete surface projections. */
        public JobSurfaceProjection {
            Objects.requireNonNull(activeJob, "activeJob");
            Objects.requireNonNull(cancelControl, "cancelControl");
            Objects.requireNonNull(retryControl, "retryControl");
        }
    }

    /**
     * Immutable JavaFX-free projection of active job progress and status text.
     *
     * @param progress               determinate ratio in {@code [0.0, 1.0]}, or empty for indeterminate progress
     * @param progressAccessibleHelp accessible help text for the progress indicator
     * @param statusText             visible status-bar text while the job is active
     * @param statusAccessibleHelp   accessible help text for the status-bar label while the job is active
     */
    public record ActiveJobProjection(OptionalDouble progress, String progressAccessibleHelp,
                                      String statusText, String statusAccessibleHelp) {
        /** Rejects incomplete or out-of-range active job projections. */
        public ActiveJobProjection {
            Objects.requireNonNull(progress, "progress");
            if (progress.isPresent()) {
                double ratio = progress.getAsDouble();
                if (Double.isNaN(ratio) || ratio < 0.0 || ratio > 1.0)
                    throw new IllegalArgumentException("progress must be within [0.0, 1.0]");
            }
            Objects.requireNonNull(progressAccessibleHelp, "progressAccessibleHelp");
            Objects.requireNonNull(statusText, "statusText");
            Objects.requireNonNull(statusAccessibleHelp, "statusAccessibleHelp");
        }
    }

    /**
     * Immutable JavaFX-free projection of the Cancel operation control.
     *
     * @param disabled       true when cancellation cannot currently be requested
     * @param accessibleHelp accessible help text explaining current cancel availability
     */
    public record CancelControl(boolean disabled, String accessibleHelp) {
        /** Rejects missing accessible help text. */
        public CancelControl {
            Objects.requireNonNull(accessibleHelp, "accessibleHelp");
        }
    }

    /**
     * Immutable JavaFX-free projection of the Activity Retry control.
     *
     * @param disabled       true when the selected Activity record cannot currently be retried
     * @param accessibleHelp accessible help text explaining current retry availability or refusal reason
     */
    public record RetryControl(boolean disabled, String accessibleHelp) {
        /** Rejects missing accessible help text. */
        public RetryControl {
            Objects.requireNonNull(accessibleHelp, "accessibleHelp");
        }
    }

    /** Returns the one stable Activity name and terminal sentence fragment for a Project command. */
    private static OperationDescription operationDescription(WorkbenchProjectFlow.Intent intent) {
        if (intent == null)
            return new OperationDescription("Project operation", "Project operation completed");
        return switch (intent) {
            case NEW -> new OperationDescription("New Project", "New Project created");
            case OPEN -> new OperationDescription("Open Project", "Project opened");
            case SAVE, SAVE_AS -> new OperationDescription("Save Project", "Project saved");
            case IMPORT_BODYSLIDE -> new OperationDescription("Import BodySlide Presets",
                    "BodySlide presets imported");
            case CLOSE -> new OperationDescription("Close Project", "Project closed");
        };
    }

    /** Pluralizes the stable diagnostic count used by InfoBar, Activity, and status projections. */
    private static String diagnosticSummary(long count) {
        return count + (count == 1 ? " diagnostic" : " diagnostics");
    }

    /** Terminal lifecycle mapping to durable feedback severity and disposition. */
    private record TerminalOutcome(WorkbenchFeedback.Severity severity, WorkbenchFeedback.Disposition disposition) {
    }

    /** Typed user-facing operation wording kept together so Activity and terminal summaries cannot drift. */
    private record OperationDescription(String name, String completedText) {
        /** Rejects incomplete wording values used by user-facing feedback projections. */
        private OperationDescription {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(completedText, "completedText");
        }
    }
}
