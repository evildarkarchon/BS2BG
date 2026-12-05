package com.asdasfa.jbs2bg.workbench;

import java.util.Objects;

import com.asdasfa.jbs2bg.workbench.jobs.JobCoordinator;
import com.asdasfa.jbs2bg.workbench.settings.SettingsFeature;
import com.asdasfa.jbs2bg.workbench.settings.SettingsJobRunner;

/**
 * Coordinates Workbench window close, active-job shutdown waiting, dirty-Settings confirmation and retryable
 * close-save continuations, deferred Settings publication refreshes, post-terminal-render focus recovery, and
 * idempotent final window close behind a single narrow {@link Host} port.
 * <p>
 * Completely JavaFX-free; every method and {@link SettingsJobRunner.Observer} callback executes on the serialized
 * presentation/publication lane and is not thread-safe across lanes.
 */
public final class WorkbenchCloseCoordinator implements AutoCloseable {

    private final WorkbenchProjectFlow projectFlow;
    private final SettingsFeature settingsFeature;
    private final SettingsJobRunner settingsJobs;
    private final Host host;
    private final SettingsJobRunner.Subscription settingsJobSubscription;
    private boolean finalClose;
    private boolean closeAfterActiveJob;
    private boolean projectCloseDispatching;
    private CloseContinuation closeContinuation;
    private PendingFocusRecovery pendingFocusRecovery;
    private DeferredRefresh deferredRefresh = DeferredRefresh.NONE;

    /**
     * Creates one window-scoped close coordinator and subscribes to {@code settingsJobs}. Construct this coordinator
     * after {@code SettingsArea} has subscribed so Settings controls paint settled frames before any close
     * continuation opens Project-close dialogs.
     *
     * @param projectFlow     authoritative Workbench Project flow (whose {@link WorkbenchProjectFlow#jobs()} owns
     *                        admission and shutdown)
     * @param settingsFeature Settings draft state checked for dirty changes before closing
     * @param settingsJobs    shared Settings job runner observed for completions and retry recaptures
     * @param host            narrow shell port for focus, dialogs, Activity, surface refreshes, Project close, and
     *                        final window close
     * @throws NullPointerException when an argument is null
     */
    public WorkbenchCloseCoordinator(WorkbenchProjectFlow projectFlow, SettingsFeature settingsFeature,
                                     SettingsJobRunner settingsJobs, Host host) {
        this.projectFlow = Objects.requireNonNull(projectFlow, "projectFlow");
        this.settingsFeature = Objects.requireNonNull(settingsFeature, "settingsFeature");
        this.settingsJobs = Objects.requireNonNull(settingsJobs, "settingsJobs");
        this.host = Objects.requireNonNull(host, "host");
        this.settingsJobSubscription = settingsJobs.observe(new SettingsJobRunner.Observer() {
            @Override
            public void completed(SettingsJobRunner.Settlement settlement) {
                onSettingsCompleted(settlement);
            }

            @Override
            public void recaptured(SettingsFeature.Effect previous, SettingsFeature.Effect replacement) {
                onSettingsRecaptured(previous, replacement);
            }
        });
    }

    /**
     * Entry point for File Exit and {@code WINDOW_CLOSE_REQUEST}. Idempotent once {@link #isFinalClose()} is true.
     */
    public void requestClose() {
        if (finalClose)
            return;
        JobCoordinator jobs = projectFlow.jobs();
        if (jobs.frame().active()) {
            closeAfterActiveJob = true;
            jobs.requestShutdown();
            return;
        }
        if (settingsFeature.frame().dirty()) {
            confirmDirtySettingsClose();
            return;
        }
        closeContinuation = null;
        pendingFocusRecovery = null;
        runProjectClose();
    }

    /**
     * Advances close, shutdown-wait, deferred-refresh, and post-terminal focus recovery after the host has rendered
     * one {@link JobCoordinator.Frame}, re-enabled Area controls, and completed any terminal failure dialog.
     *
     * @param frame latest committed job frame rendered by the host
     * @throws NullPointerException  when {@code frame} is null
     * @throws IllegalStateException when a shutdown-ready coordinator cannot resume before re-entering close
     */
    public void onJobFrame(JobCoordinator.Frame frame) {
        Objects.requireNonNull(frame, "frame");
        if (finalClose)
            return;
        if (pendingFocusRecovery != null && frame.attempt().isPresent()) {
            JobCoordinator.Attempt attempt = frame.attempt().orElseThrow();
            if (attempt.lifecycle().terminal() && attempt.id().equals(pendingFocusRecovery.attemptId())) {
                WorkbenchNavigation.FocusTarget target = pendingFocusRecovery.target();
                pendingFocusRecovery = null;
                host.requestFocus(target);
            }
        }
        if (projectFlow.frame().closed() && !projectCloseDispatching) {
            completeFinalClose();
            return;
        }
        if (closeAfterActiveJob && frame.shutdownReady()) {
            closeAfterActiveJob = false;
            // The settled job no longer needs the shutdown gate; a confirmed Save must be able to claim admission.
            if (!projectFlow.jobs().resumeAfterShutdown())
                throw new IllegalStateException("Shutdown-ready coordinator could not resume before Close");
            flushDeferredRefresh();
            requestClose();
            return;
        }
        if (!frame.shutdownRequested())
            flushDeferredRefresh();
    }

    /**
     * @return true once final window close has been committed; the host window's close-request filter stops consuming
     * events once true
     */
    public boolean isFinalClose() {
        return finalClose;
    }

    /**
     * Idempotently detaches the {@link SettingsJobRunner} observer and clears transient close state when the host
     * window hides. Does not clear {@link #isFinalClose()}.
     */
    @Override
    public void close() {
        settingsJobSubscription.close();
        closeAfterActiveJob = false;
        closeContinuation = null;
        pendingFocusRecovery = null;
        deferredRefresh = DeferredRefresh.NONE;
    }

    /** Offers Save, Discard, and Cancel for dirty Settings before entering the ordinary Project close flow. */
    private void confirmDirtySettingsClose() {
        WorkbenchNavigation.FocusTarget returnTarget = Objects.requireNonNull(host.currentFocus(), "currentFocus");
        WorkbenchFeedback.DialogSpec spec = WorkbenchFeedback.DialogSpec.unsavedClose(
                "Save Settings before closing?", "Closing now would discard unsaved Settings changes.");
        WorkbenchFeedback.DialogAction action = Objects.requireNonNull(
                host.confirmDirtySettings(spec), "confirmDirtySettings");
        switch (action) {
            case CANCEL -> {
                closeContinuation = null;
                pendingFocusRecovery = null;
                host.publishActivity(new WorkbenchFeedback.Notification(
                        "Close Workbench", WorkbenchFeedback.Severity.INFORMATION, "Close Workbench cancelled.",
                        WorkbenchFeedback.Disposition.CANCELLED));
                host.requestFocus(returnTarget);
            }
            case DISCARD -> {
                closeContinuation = null;
                pendingFocusRecovery = null;
                runProjectClose();
            }
            case SAVE -> {
                closeContinuation = null;
                pendingFocusRecovery = null;
                SettingsFeature.Update save = settingsFeature.dispatch(new SettingsFeature.Save());
                if (!save.accepted() || save.effect().isEmpty()) {
                    host.requestFocus(returnTarget);
                    return;
                }
                SettingsFeature.Effect effect = save.effect().orElseThrow();
                // Arm the continuation before submission so even an inline worker + publication completion sees it.
                closeContinuation = new CloseContinuation(effect.token(), returnTarget);
                if (!settingsJobs.submit(effect)) {
                    if (closeContinuation != null && closeContinuation.effectToken() == effect.token())
                        closeContinuation = null;
                    host.requestFocus(returnTarget);
                }
            }
            case COPY_DETAILS, RETRY, REMOVE, CLEAR, CLOSE -> throw new IllegalArgumentException(
                    "Dirty Settings close returned an unsupported dialog action: " + action);
        }
    }

    /** Handles Settings publication refreshes and token-matched close continuations on the publication lane. */
    private void onSettingsCompleted(SettingsJobRunner.Settlement settlement) {
        Objects.requireNonNull(settlement, "settlement");
        if (finalClose)
            return;
        boolean settledSuccess = settlement.lifecycle() == JobCoordinator.Lifecycle.COMPLETED
                || settlement.lifecycle() == JobCoordinator.Lifecycle.COMPLETED_WITH_ISSUES;
        SettingsFeature.Update update = settlement.update();
        SettingsFeature.OutcomeKind outcome = update.frame().outcome();
        boolean pairPublished = settledSuccess && update.accepted()
                && (outcome == SettingsFeature.OutcomeKind.SAVED
                || outcome == SettingsFeature.OutcomeKind.RELOADED
                || outcome == SettingsFeature.OutcomeKind.RECOVERED);
        boolean preferencePublished = settledSuccess
                && settlement.effect() instanceof SettingsFeature.PreferenceEffect
                && update.accepted()
                && outcome == SettingsFeature.OutcomeKind.CHANGED;
        if (pairPublished || preferencePublished)
            handleSettingsPublished(pairPublished);

        if (closeContinuation != null && closeContinuation.effectToken() == settlement.effect().token()) {
            if (settledSuccess && update.accepted() && outcome == SettingsFeature.OutcomeKind.SAVED) {
                WorkbenchNavigation.FocusTarget target = closeContinuation.returnTarget();
                closeContinuation = null;
                pendingFocusRecovery = null;
                host.requestFocus(target);
                runProjectClose();
            } else if (settlement.lifecycle() == JobCoordinator.Lifecycle.FAILED
                    || settlement.lifecycle() == JobCoordinator.Lifecycle.CANCELLED) {
                pendingFocusRecovery = new PendingFocusRecovery(
                        settlement.attemptId(), closeContinuation.returnTarget());
            }
        }
    }

    /** Moves a pending close continuation onto the fresh effect token recaptured by an explicit Settings retry. */
    private void onSettingsRecaptured(SettingsFeature.Effect previous, SettingsFeature.Effect replacement) {
        if (closeContinuation != null && closeContinuation.effectToken() == previous.token())
            closeContinuation = closeContinuation.forEffect(replacement.token());
    }

    /** Refreshes Settings-dependent state immediately or defers the refresh while shutdown holds job admission. */
    private void handleSettingsPublished(boolean pair) {
        if (projectFlow.jobs().frame().shutdownRequested()) {
            deferredRefresh = deferredRefresh.merge(pair ? DeferredRefresh.PAIR : DeferredRefresh.PREFERENCE);
            return;
        }
        if (finalClose || projectFlow.frame().closed())
            return;
        publishSettingsRefresh(pair);
    }

    /** Flushes any deferred Settings refresh once shutdown has ended and the Workbench is still open. */
    private void flushDeferredRefresh() {
        if (deferredRefresh == DeferredRefresh.NONE || finalClose || projectFlow.frame().closed()) {
            deferredRefresh = DeferredRefresh.NONE;
            return;
        }
        if (projectFlow.jobs().frame().projectMutationsBlocked())
            return;
        boolean pair = deferredRefresh == DeferredRefresh.PAIR;
        deferredRefresh = DeferredRefresh.NONE;
        publishSettingsRefresh(pair);
    }

    /** Refreshes Project derived choices before notifying host surfaces for a full Settings pair publication. */
    private void publishSettingsRefresh(boolean pair) {
        if (pair)
            projectFlow.refreshSettings();
        host.refreshSettings(pair);
    }

    /**
     * Runs the host's Project close loop, committing final window close once the Project flow closes or resuming a
     * held shutdown gate if Project close aborted without closing.
     */
    private void runProjectClose() {
        projectCloseDispatching = true;
        try {
            host.dispatchProjectClose();
        } finally {
            projectCloseDispatching = false;
        }
        if (projectFlow.frame().closed()) {
            completeFinalClose();
        } else if (projectFlow.jobs().frame().shutdownRequested()) {
            closeAfterActiveJob = false;
            projectFlow.jobs().resumeAfterShutdown();
            flushDeferredRefresh();
        }
    }

    /** Commits final window close idempotently, clearing transient close state and closing the host window once. */
    private void completeFinalClose() {
        if (finalClose)
            return;
        finalClose = true;
        closeAfterActiveJob = false;
        closeContinuation = null;
        pendingFocusRecovery = null;
        deferredRefresh = DeferredRefresh.NONE;
        host.closeWindow();
    }

    /**
     * Single narrow port at the JavaFX/shell seam for shell-owned close and Settings-refresh effects. Every method
     * runs on the serialized presentation/publication lane.
     */
    public interface Host {

        /**
         * Classifies current focus into a stable semantic target before a modal opens.
         *
         * @return current semantic focus target
         */
        WorkbenchNavigation.FocusTarget currentFocus();

        /**
         * Restores a previously captured semantic focus target through the shell's focus policy.
         *
         * @param target semantic focus target to request
         */
        void requestFocus(WorkbenchNavigation.FocusTarget target);

        /**
         * Presents the dirty-Settings confirmation modal and returns the user's choice.
         *
         * @param spec confirmation dialog specification
         * @return {@code SAVE}, {@code DISCARD}, or {@code CANCEL}
         */
        WorkbenchFeedback.DialogAction confirmDirtySettings(WorkbenchFeedback.DialogSpec spec);

        /**
         * Publishes one durable Activity notification (such as Close Workbench cancelled).
         *
         * @param notification durable notification to publish
         */
        void publishActivity(WorkbenchFeedback.Notification notification);

        /**
         * Refreshes Settings-dependent Workbench surfaces after a Settings publication. For {@code pair == true},
         * {@link WorkbenchProjectFlow#refreshSettings()} has already run before this method is called.
         *
         * @param pair true when the Standard and UUNP Settings pair published; false when only the generation
         *             preference published
         */
        void refreshSettings(boolean pair);

        /**
         * Runs the Project close lifecycle (dirty-Project confirmation, Save/Save As choosers, Project frame
         * rendering) until it closes synchronously, aborts, or admits an async Project Save. On {@code CLOSE_WINDOW},
         * the host simply returns; final window close is performed by this coordinator via {@link #closeWindow()}.
         */
        void dispatchProjectClose();

        /** Closes the host window once the Project flow has committed its closed state. Called at most once. */
        void closeWindow();
    }

    /** Token-keyed close intent retained across one failed or cancelled Settings Save and its explicit retries. */
    private record CloseContinuation(long effectToken, WorkbenchNavigation.FocusTarget returnTarget) {
        /** Requires a positive effect token and stable semantic return target. */
        private CloseContinuation {
            if (effectToken <= 0)
                throw new IllegalArgumentException("effectToken must be positive");
            Objects.requireNonNull(returnTarget, "returnTarget");
        }

        /** Transfers the same user close intent and focus target to a freshly recaptured retry effect. */
        private CloseContinuation forEffect(long token) {
            return new CloseContinuation(token, returnTarget);
        }
    }

    /** One-shot focus recovery keyed by the exact failed or cancelled close-Save attempt identity. */
    private record PendingFocusRecovery(JobCoordinator.AttemptId attemptId, WorkbenchNavigation.FocusTarget target) {
        /** Requires attempt identity and semantic focus target. */
        private PendingFocusRecovery {
            Objects.requireNonNull(attemptId, "attemptId");
            Objects.requireNonNull(target, "target");
        }
    }

    /** Coalesced Settings refresh held while shutdown blocks Project mutations, with full pair dominating preference. */
    private enum DeferredRefresh {
        NONE,
        PREFERENCE,
        PAIR;

        /** Combines a newly deferred refresh with any previously deferred one. */
        private DeferredRefresh merge(DeferredRefresh other) {
            if (this == PAIR || other == PAIR)
                return PAIR;
            return this == PREFERENCE || other == PREFERENCE ? PREFERENCE : NONE;
        }
    }
}
