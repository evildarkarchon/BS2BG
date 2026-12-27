package com.asdasfa.jbs2bg.workbench;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

import com.asdasfa.jbs2bg.project.NpcMorphAssignmentIdentity;

import javafx.scene.Node;

/**
 * Test double for the {@link ShellPort}: it records every request an Area makes, in order, as a readable line, and
 * applies feedback publications to its own feedback model so tests can assert the Area's wording.
 */
public final class RecordingShellPort implements ShellPort {
    private final WorkbenchFeedback feedback =
            new WorkbenchFeedback(Clock.fixed(Instant.parse("2026-09-01T20:00:00Z"), ZoneOffset.UTC));
    private final List<String> requests = new ArrayList<>();
    private WorkbenchFeedback.Frame feedbackFrame = feedback.frame();
    private WorkbenchNavigation.FocusTarget focusTarget =
            new WorkbenchNavigation.FocusTarget(WorkbenchNavigation.Area.NPC_DATABASE,
                    WorkbenchNavigation.Landmark.PRIMARY_CONTENT);
    private Runnable onRevealOutput;

    /** @return the feedback model publications are applied to; the fixture's pipeline shares it */
    public WorkbenchFeedback feedback() {
        return feedback;
    }

    /** @return the frame returned by the latest feedback publication, or the initial frame */
    public WorkbenchFeedback.Frame feedbackFrame() {
        return feedbackFrame;
    }

    /** @return every request so far, oldest first, one readable line each */
    public List<String> requests() {
        return List.copyOf(requests);
    }

    /** Records the publication and keeps the frame it produced. */
    @Override
    public void publishFeedback(Function<WorkbenchFeedback, WorkbenchFeedback.Frame> publication) {
        feedbackFrame = publication.apply(feedback);
        requests.add("publishFeedback(" + feedbackFrame.status().message() + ")");
    }

    /** Records the request. */
    @Override
    public void generationSettingsChanged() {
        requests.add("generationSettingsChanged()");
    }

    /** Records the request and runs any registered reveal hook. */
    @Override
    public void revealOutput() {
        requests.add("revealOutput()");
        if (onRevealOutput != null)
            onRevealOutput.run();
    }

    /** Records the request with the assignment's editor ID, or {@code none}. */
    @Override
    public void returnToMorphs(Optional<NpcMorphAssignmentIdentity> assignment) {
        requests.add("returnToMorphs(" + assignment.map(NpcMorphAssignmentIdentity::getEditorId).orElse("none") + ")");
    }

    /** Records the request with its return target. */
    @Override
    public void openNpcDatabase(WorkbenchNavigation.FocusTarget returnTarget) {
        requests.add("openNpcDatabase(" + returnTarget.area() + ", " + returnTarget.landmark() + ")");
    }

    /** Records the request. */
    @Override
    public void revealPrimaryContent() {
        requests.add("revealPrimaryContent()");
    }

    /** Records the request. */
    @Override
    public void importBodySlidePresets() {
        requests.add("importBodySlidePresets()");
    }

    /**
     * Records the request and answers the target set by {@link #focusTargetIs}; the NPC Database primary content
     * until a test sets another, since there is no real focus policy behind this port.
     */
    @Override
    public WorkbenchNavigation.FocusTarget currentFocus() {
        requests.add("currentFocus()");
        return focusTarget;
    }

    /** Records the requested target. */
    @Override
    public void requestFocus(WorkbenchNavigation.FocusTarget target) {
        requests.add("requestFocus(" + target.area() + ", " + target.landmark() + ")");
    }

    /** Records the launcher's id and the fallback landmark. */
    @Override
    public void restoreFocusAfterSatellite(Node launcher, WorkbenchNavigation.Landmark fallback) {
        requests.add("restoreFocusAfterSatellite(" + launcher.getId() + ", " + fallback + ")");
    }

    /**
     * Sets the semantic target {@link #currentFocus()} answers.
     *
     * @param target the target the stand-in focus policy reports
     */
    public void focusTargetIs(WorkbenchNavigation.FocusTarget target) {
        focusTarget = Objects.requireNonNull(target, "target");
    }

    /**
     * Registers a hook invoked immediately after {@link #revealOutput()} records the request, so a test can observe
     * drawer state at the instant reveal runs.
     *
     * @param hook callback to run on reveal, or {@code null} to clear it
     */
    public void onRevealOutput(Runnable hook) {
        onRevealOutput = hook;
    }
}
