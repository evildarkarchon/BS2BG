package com.asdasfa.jbs2bg.workbench.npcdatabase;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import com.asdasfa.jbs2bg.project.CancelledOutcome;
import com.asdasfa.jbs2bg.project.ChangedOutcome;
import com.asdasfa.jbs2bg.project.FailedOutcome;
import com.asdasfa.jbs2bg.project.NpcMorphAssignmentSnapshot;
import com.asdasfa.jbs2bg.project.NpcPromotionOutcome;
import com.asdasfa.jbs2bg.project.ProjectDiagnostic;
import com.asdasfa.jbs2bg.project.ProjectEdit;
import com.asdasfa.jbs2bg.project.ProjectOperationContext;
import com.asdasfa.jbs2bg.project.ProjectOutcome;
import com.asdasfa.jbs2bg.project.ProjectSession;
import com.asdasfa.jbs2bg.project.ProjectSnapshot;
import com.asdasfa.jbs2bg.project.RejectedOutcome;
import com.asdasfa.jbs2bg.project.SliderPresetImportOutcome;
import com.asdasfa.jbs2bg.project.UnchangedOutcome;

/**
 * Delegating {@link ProjectSession} for NPC Database promotion tests. Normal lifecycle and non-scripted rows run
 * through the real delegate session, while explicitly scripted single or per-row outcomes exercise cancellation
 * and failure paths through the public {@link ProjectSession} seam.
 */
final class ScriptedPromotionSession implements ProjectSession {

    private final ProjectSession delegate;
    private Function<ProjectSnapshot, ProjectOutcome> singleApplyOverride;
    private final Map<String, Function<ProjectSnapshot, ProjectOutcome>> bulkRowOverrides = new HashMap<>();

    /** Wraps a real session so fixture setup and non-scripted rows keep production semantics. */
    ScriptedPromotionSession(ProjectSession delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    /** Scripts subsequent single-row {@link #apply(ProjectEdit)} calls to return a cancelled outcome. */
    void cancelApplies() {
        cancelApplies(List.of());
    }

    /** Scripts subsequent single-row {@link #apply(ProjectEdit)} calls to return a cancelled outcome with diagnostics. */
    void cancelApplies(List<ProjectDiagnostic> diagnostics) {
        List<ProjectDiagnostic> copy = List.copyOf(diagnostics);
        singleApplyOverride = snapshot -> new CancelledOutcome(snapshot, copy);
    }

    /** Scripts a bulk-promotion row with the matching editor ID to return a cancelled outcome. */
    void cancelBulkRow(String editorId) {
        cancelBulkRow(editorId, List.of());
    }

    /** Scripts a bulk-promotion row with the matching editor ID to return a cancelled outcome with diagnostics. */
    void cancelBulkRow(String editorId, List<ProjectDiagnostic> diagnostics) {
        List<ProjectDiagnostic> copy = List.copyOf(diagnostics);
        bulkRowOverrides.put(Objects.requireNonNull(editorId, "editorId"),
                snapshot -> new CancelledOutcome(snapshot, copy));
    }

    /** Scripts a bulk-promotion row with the matching editor ID to return a failed outcome. */
    void failBulkRow(String editorId, ProjectDiagnostic diagnostic) {
        List<ProjectDiagnostic> diagnostics = List.of(Objects.requireNonNull(diagnostic, "diagnostic"));
        bulkRowOverrides.put(Objects.requireNonNull(editorId, "editorId"),
                snapshot -> new FailedOutcome(snapshot, diagnostics));
    }

    /** {@inheritDoc} */
    @Override
    public ProjectSnapshot getSnapshot() {
        return delegate.getSnapshot();
    }

    /** {@inheritDoc} */
    @Override
    public ProjectOutcome newProject() {
        return delegate.newProject();
    }

    /** {@inheritDoc} */
    @Override
    public ProjectOutcome open(Path source, ProjectOperationContext context) {
        return delegate.open(source, context);
    }

    /** {@inheritDoc} */
    @Override
    public ProjectOutcome save(ProjectOperationContext context) {
        return delegate.save(context);
    }

    /** {@inheritDoc} */
    @Override
    public ProjectOutcome saveAs(Path target, ProjectOperationContext context) {
        return delegate.saveAs(target, context);
    }

    /** {@inheritDoc} */
    @Override
    public SliderPresetImportOutcome importSliderPresets(List<Path> sources, ProjectOperationContext context) {
        return delegate.importSliderPresets(sources, context);
    }

    /** {@inheritDoc} */
    @Override
    public ProjectOutcome refreshSettings() {
        return delegate.refreshSettings();
    }

    /** {@inheritDoc} */
    @Override
    public ProjectOutcome apply(ProjectEdit edit) {
        if (singleApplyOverride != null)
            return singleApplyOverride.apply(delegate.getSnapshot());
        return delegate.apply(edit);
    }

    /** {@inheritDoc} */
    @Override
    public NpcPromotionOutcome promoteNpcs(List<NpcMorphAssignmentSnapshot> sources) {
        if (bulkRowOverrides.isEmpty())
            return delegate.promoteNpcs(sources);
        List<ProjectOutcome> rowOutcomes = new ArrayList<>(sources.size());
        List<ProjectDiagnostic> diagnostics = new ArrayList<>();
        boolean changed = false;
        boolean rejected = false;
        boolean failed = false;
        boolean cancelled = false;
        for (NpcMorphAssignmentSnapshot source : sources) {
            Function<ProjectSnapshot, ProjectOutcome> override = bulkRowOverrides.get(source.getEditorId());
            ProjectOutcome rowOutcome = override != null
                    ? override.apply(delegate.getSnapshot())
                    : delegate.promoteNpcs(List.of(source)).getRowOutcomes().getFirst();
            rowOutcomes.add(rowOutcome);
            diagnostics.addAll(rowOutcome.getDiagnostics());
            switch (rowOutcome) {
                case ChangedOutcome _ -> changed = true;
                case UnchangedOutcome _ -> {
                }
                case RejectedOutcome _ -> rejected = true;
                case FailedOutcome _ -> failed = true;
                case CancelledOutcome _ -> cancelled = true;
            }
        }
        ProjectSnapshot latest = delegate.getSnapshot();
        ProjectOutcome aggregate;
        if (cancelled)
            aggregate = new CancelledOutcome(latest, diagnostics);
        else if (changed)
            aggregate = new ChangedOutcome(latest, diagnostics);
        else if (rejected)
            aggregate = new RejectedOutcome(latest, diagnostics);
        else if (failed)
            aggregate = new FailedOutcome(latest, diagnostics);
        else
            aggregate = new UnchangedOutcome(latest, diagnostics);
        return new NpcPromotionOutcome(aggregate, rowOutcomes);
    }
}
