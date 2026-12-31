package com.asdasfa.jbs2bg.workbench.morphs;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.random.RandomGenerator;

import com.asdasfa.jbs2bg.filtering.FilterColumn;
import com.asdasfa.jbs2bg.filtering.FilteredView;
import com.asdasfa.jbs2bg.filtering.NameIdentity;
import com.asdasfa.jbs2bg.filtering.ProjectIdentities;
import com.asdasfa.jbs2bg.filtering.SortKey;
import com.asdasfa.jbs2bg.filtering.VisibleSet;
import com.asdasfa.jbs2bg.project.CancelledOutcome;
import com.asdasfa.jbs2bg.project.ChangedOutcome;
import com.asdasfa.jbs2bg.project.CustomMorphTargetEdits;
import com.asdasfa.jbs2bg.project.CustomMorphTargetSnapshot;
import com.asdasfa.jbs2bg.project.DiagnosticSeverity;
import com.asdasfa.jbs2bg.project.FailedOutcome;
import com.asdasfa.jbs2bg.project.NpcMorphAssignmentEdits;
import com.asdasfa.jbs2bg.project.NpcMorphAssignmentIdentity;
import com.asdasfa.jbs2bg.project.NpcMorphAssignmentSnapshot;
import com.asdasfa.jbs2bg.project.NpcSliderPresetChoice;
import com.asdasfa.jbs2bg.project.ProjectDiagnostic;
import com.asdasfa.jbs2bg.project.ProjectDiagnosticCodes;
import com.asdasfa.jbs2bg.project.ProjectEdit;
import com.asdasfa.jbs2bg.project.ProjectOutcome;
import com.asdasfa.jbs2bg.project.ProjectSnapshot;
import com.asdasfa.jbs2bg.project.RejectedOutcome;
import com.asdasfa.jbs2bg.project.SliderPresetSnapshot;
import com.asdasfa.jbs2bg.project.SourceLocation;
import com.asdasfa.jbs2bg.project.UnchangedOutcome;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeature;
import com.asdasfa.jbs2bg.workbench.WorkbenchProjectFlow;

/**
 * JavaFX-independent Morphs Area state machine. It renders immutable Custom Morph Target and NPC Morph Assignment
 * frames and submits task-oriented intents only through the authoritative Workbench Project flow.
 */
public final class MorphsFeature
        implements WorkbenchFeature<MorphsFeature.Intent, MorphsFeature.Update, MorphsFeature.Effect> {
    private static final String NAME_COLUMN = "name";
    private static final String NPC_DISPLAY_NAME_COLUMN = "displayName";
    private static final String NPC_PLUGIN_COLUMN = "plugin";

    private final WorkbenchProjectFlow projectFlow;
    private final RandomGenerator random;
    private final FilteredView<CustomMorphTargetSnapshot, NameIdentity> view;
    private final FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> npcView;
    private SortOrder sortOrder = SortOrder.NAME_ASCENDING;
    private NpcSortOrder npcSortOrder = NpcSortOrder.DISPLAY_NAME_ASCENDING;
    private Optional<NameIdentity> assignedSelection = Optional.empty();
    private long revision;
    private long nextEffectToken = 1;
    private Frame frame;
    private Effect pendingEffect;

    /**
     * Creates the window-scoped Morphs feature from the latest coherent Project publication.
     *
     * @param projectFlow sole authoritative Project command path
     * @param clock       deterministic source for type-ahead timing
     */
    public MorphsFeature(WorkbenchProjectFlow projectFlow, Clock clock) {
        this(projectFlow, clock, RandomGenerator.getDefault());
    }

    /**
     * Creates the feature with an explicit random source for deterministic eligibility tests.
     *
     * @param projectFlow sole authoritative Project command path
     * @param clock       deterministic source for type-ahead timing
     * @param random      source used to capture the legacy automatic initial relationship
     */
    MorphsFeature(WorkbenchProjectFlow projectFlow, Clock clock, RandomGenerator random) {
        this.projectFlow = Objects.requireNonNull(projectFlow, "projectFlow");
        Clock requiredClock = Objects.requireNonNull(clock, "clock");
        this.random = Objects.requireNonNull(random, "random");
        this.view = FilteredView.<CustomMorphTargetSnapshot, NameIdentity>builder(
                List.of(FilterColumn.of(NAME_COLUMN, target -> target.getName().toLowerCase(Locale.ROOT))),
                ProjectIdentities::customMorphTarget)
                .searchText(CustomMorphTargetSnapshot::getName)
                .initialSortOrder(List.of(SortKey.ascending(NAME_COLUMN)))
                .typeAhead(requiredClock, CustomMorphTargetSnapshot::getName)
                .build();
        this.npcView = FilteredView.<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity>builder(
                List.of(
                        FilterColumn.of(NPC_DISPLAY_NAME_COLUMN,
                                npc -> npc.getDisplayName().toLowerCase(Locale.ROOT)),
                        FilterColumn.of(NPC_PLUGIN_COLUMN,
                                npc -> npc.getPluginName().toLowerCase(Locale.ROOT))),
                ProjectIdentities::npcMorphAssignment)
                .searchText(MorphsFeature::npcSearchText)
                .initialSortOrder(List.of(SortKey.ascending(NPC_DISPLAY_NAME_COLUMN)))
                .typeAhead(requiredClock, NpcMorphAssignmentSnapshot::getDisplayName)
                .build();
        reconcile(projectFlow.frame(), OutcomeKind.NONE, List.of());
    }

    /**
     * @return the latest completely reconciled immutable Morphs frame
     */
    public Frame frame() {
        return frame;
    }

    /**
     * Applies one feature-specific task intent on the serialized presentation lane.
     *
     * @param intent immutable user task
     * @return whether the task was accepted and the resulting immutable frame
     * @throws NullPointerException when intent is null
     */
    @Override
    public Update dispatch(Intent intent) {
        Objects.requireNonNull(intent, "intent");
        // Applying the open Fill Empty offer is the one intent the pending offer admits; it answers that offer.
        if (pendingEffect != null && !(pendingEffect instanceof FillEmpty && intent instanceof ApplyFillEmpty))
            return new Update(false, frame, OutcomeKind.NONE);
        return switch (intent) {
            case Create create -> create(create.name());
            case CreateNpc createNpc -> createNpc(createNpc);
            case Select select -> select(select.identity());
            case SelectNpc selectNpc -> selectNpc(selectNpc.identity());
            case AssignSliderPreset assign -> assignSliderPreset(assign.identity());
            case AssignAllSliderPresets ignored -> assignAllSliderPresets();
            case SelectAssignedSliderPreset selectAssigned -> selectAssignedSliderPreset(selectAssigned.identity());
            case ClearAssignedSliderPresetSelection ignored -> clearAssignedSliderPresetSelection();
            case RemoveAssignedSliderPreset ignored -> requestRemoveAssignedSliderPreset();
            case RequestClearAssignments ignored -> requestClearAssignments();
            case ChangeFilter changeFilter -> changeFilter(changeFilter.text());
            case ChangeNpcFilter changeNpcFilter -> changeNpcFilter(changeNpcFilter.text());
            case ChangeSort changeSort -> changeSort(changeSort.order());
            case ChangeNpcSort changeNpcSort -> changeNpcSort(changeNpcSort.order());
            case TypeAhead typeAhead -> typeAhead(typeAhead.character());
            case NpcTypeAhead npcTypeAhead -> npcTypeAhead(npcTypeAhead.character());
            case RequestRemove ignored -> requestRemove();
            case RequestRemoveNpc ignored -> requestRemoveNpc();
            case RequestClearVisible ignored -> requestClearVisible();
            case RequestClearVisibleNpcs ignored -> requestClearVisibleNpcs();
            case RequestFillEmpty ignored -> requestFillEmpty();
            case ApplyFillEmpty apply -> applyFillEmpty(apply.token(), apply.selectedPresets());
            case ClearSelection ignored -> clearSelection();
            case DismissDiagnostics ignored -> dismissDiagnostics();
        };
    }

    /**
     * Distinguishes Project mutations from local Morphs browsing so an active job blocks writes without freezing the
     * surface.
     *
     * @param intent intent about to be dispatched
     * @return true for intents that create, assign, remove, clear or fill Morphs entries
     */
    @Override
    public boolean isMutation(Intent intent) {
        return switch (Objects.requireNonNull(intent, "intent")) {
            case Create ignored -> true;
            case CreateNpc ignored -> true;
            case AssignSliderPreset ignored -> true;
            case AssignAllSliderPresets ignored -> true;
            case RemoveAssignedSliderPreset ignored -> true;
            case RequestClearAssignments ignored -> true;
            case RequestRemove ignored -> true;
            case RequestClearVisible ignored -> true;
            case RequestRemoveNpc ignored -> true;
            case RequestClearVisibleNpcs ignored -> true;
            case RequestFillEmpty ignored -> true;
            case ApplyFillEmpty ignored -> true;
            case Select ignored -> false;
            case SelectNpc ignored -> false;
            case SelectAssignedSliderPreset ignored -> false;
            case ClearAssignedSliderPresetSelection ignored -> false;
            case ChangeFilter ignored -> false;
            case ChangeNpcFilter ignored -> false;
            case ChangeSort ignored -> false;
            case ChangeNpcSort ignored -> false;
            case TypeAhead ignored -> false;
            case NpcTypeAhead ignored -> false;
            case ClearSelection ignored -> false;
            case DismissDiagnostics ignored -> false;
        };
    }

    /**
     * Completes a matching destructive confirmation against the operands captured when the confirmation was requested.
     *
     * @param token     pending confirmation token
     * @param confirmed whether the user accepted the destructive action
     * @return accepted response, or the unchanged frame for a stale or non-confirmation token
     */
    public Update respond(long token, boolean confirmed) {
        if (!(pendingEffect instanceof Confirm confirm) || confirm.token() != token)
            return new Update(false, frame, OutcomeKind.NONE);
        pendingEffect = null;
        if (!confirmed)
            return new Update(true, frame, OutcomeKind.NONE);
        return switch (confirm) {
            case ConfirmRemoveTarget removeTarget -> remove(removeTarget.target());
            case ConfirmRemoveNpc removeNpc -> removeNpc(ProjectIdentities.npcMorphAssignment(removeNpc.npc()));
            case ConfirmClearVisibleTargets clearTargets -> clearVisible(clearTargets.targets());
            case ConfirmClearVisibleNpcs clearNpcs -> clearVisibleNpcs(clearNpcs.npcs());
            case ConfirmRemoveAssignment removeAssignment ->
                    reconcileOutcome(projectFlow.apply(removeAssignment.owner()
                            .removeSliderPreset(removeAssignment.preset().getName())));
            case ConfirmClearAssignments clearAssignments ->
                    reconcileOutcome(projectFlow.apply(clearAssignments.owner().clearSliderPresets()));
        };
    }

    /**
     * Reconciles a later Project publication while retaining explicit filter and sort choices.
     *
     * @param projectFrame   latest coherent Project frame
     * @param resetSelection whether lifecycle navigation clears both Morphs catalogs and relationship selection
     * @return accepted immutable update, or the current frame when the sequence was already reconciled
     */
    public Update acceptProjectFrame(WorkbenchProjectFlow.Frame projectFrame, boolean resetSelection) {
        return acceptProjectFrame(projectFrame, resetSelection,
                Objects.requireNonNull(projectFrame, "projectFrame").diagnostics());
    }

    /**
     * Reconciles Project content while preserving kernel-selected ownership of operation diagnostics.
     *
     * @param projectFrame   latest coherent Project frame
     * @param resetSelection whether lifecycle navigation clears both Morphs catalogs and relationship selection
     * @param diagnostics    structured diagnostics owned by Morphs for this publication
     * @return accepted immutable update, or the current frame when the sequence was already reconciled
     */
    public Update acceptProjectFrame(WorkbenchProjectFlow.Frame projectFrame, boolean resetSelection,
                                     List<ProjectDiagnostic> diagnostics) {
        Objects.requireNonNull(projectFrame, "projectFrame");
        Objects.requireNonNull(diagnostics, "diagnostics");
        if (projectFrame.sequence() == frame.projectSequence())
            return new Update(true, frame, OutcomeKind.NONE);
        if (resetSelection) {
            clearOwnerSelection();
            // A new or opened Project invalidates any pending confirmation or Fill Empty offer.
            pendingEffect = null;
        }
        reconcile(projectFrame, OutcomeKind.NONE, diagnostics);
        return new Update(true, frame, OutcomeKind.NONE);
    }

    /** Selects only a Custom Morph Target present in the latest immutable Project frame. */
    private Update select(NameIdentity identity) {
        return selectInView(view, npcView, identity);
    }

    /**
     * Applies one accepted flyout choice to the frozen visible empty NPC identities. Every empty NPC draws
     * independently from the chosen eligible Slider Presets; ProjectSession validates and publishes the resulting
     * edit atomically.
     */
    private Update applyFillEmpty(long token, List<NameIdentity> selectedPresets) {
        Objects.requireNonNull(selectedPresets, "selectedPresets");
        if (!(pendingEffect instanceof FillEmpty offer) || offer.token() != token)
            return new Update(false, frame, OutcomeKind.NONE);
        pendingEffect = null;
        if (selectedPresets.isEmpty())
            return fillValidation(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED,
                    "Select at least one Slider Preset to fill empty NPC Morph Assignments.");
        List<String> canonicalNames = new ArrayList<>();
        Set<NameIdentity> decided = new HashSet<>();
        for (NameIdentity selected : selectedPresets) {
            if (!decided.add(Objects.requireNonNull(selected, "selected preset")))
                return fillValidation(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED,
                        "Select each Slider Preset only once.");
            SliderPresetSnapshot eligible = offer.eligiblePresets().stream()
                    .filter(preset -> NameIdentity.of(preset.getName()).equals(selected))
                    .findFirst().orElse(null);
            if (eligible == null)
                return fillValidation(ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND,
                        "The selected Slider Preset is no longer eligible for Fill Empty.");
            canonicalNames.add(eligible.getName());
        }
        List<NpcSliderPresetChoice> choices = new ArrayList<>(offer.emptyIdentities().size());
        for (NpcMorphAssignmentIdentity identity : offer.emptyIdentities()) {
            choices.add(new NpcSliderPresetChoice(identity,
                    canonicalNames.get(random.nextInt(canonicalNames.size()))));
        }
        return reconcileOutcome(projectFlow.apply(NpcMorphAssignmentEdits.fillEmpty(choices)));
    }

    /**
     * Dismisses a matching Fill Empty offer without publishing a Project edit. Stays direct and non-gated so hiding
     * the flyout releases the offer token cleanly even while a background job blocks Project mutations.
     *
     * @param token offer token returned by {@link RequestFillEmpty}
     * @return accepted unchanged response, or a rejected response for a stale or non-Fill-Empty token
     */
    public Update cancelFillEmpty(long token) {
        if (!(pendingEffect instanceof FillEmpty offer) || offer.token() != token)
            return new Update(false, frame, OutcomeKind.NONE);
        pendingEffect = null;
        return new Update(true, frame, OutcomeKind.NONE);
    }

    /** Selects one visible NPC by plugin/editor identity and clears the Custom Morph Target selection. */
    private Update selectNpc(NpcMorphAssignmentIdentity identity) {
        return selectInView(npcView, view, identity);
    }

    /** Applies case-insensitive contains filtering and permanently drops a hidden selection. */
    private Update changeFilter(String text) {
        view.setTextFilter(Objects.requireNonNull(text, "text"));
        publish(frame.projectSequence(), OutcomeKind.NONE, List.of());
        return new Update(true, frame, OutcomeKind.NONE);
    }

    /** Filters NPCs across the five visible identity and metadata fields, dropping hidden selection. */
    private Update changeNpcFilter(String text) {
        npcView.setTextFilter(Objects.requireNonNull(text, "text"));
        publish(frame.projectSequence(), OutcomeKind.NONE, List.of());
        return new Update(true, frame, OutcomeKind.NONE);
    }

    /** Changes presentation order without changing membership or logical selection. */
    private Update changeSort(SortOrder order) {
        sortOrder = Objects.requireNonNull(order, "order");
        applySort();
        publish(frame.projectSequence(), OutcomeKind.NONE, List.of());
        return new Update(true, frame, OutcomeKind.NONE);
    }

    /** Changes NPC presentation order while retaining membership and logical selection. */
    private Update changeNpcSort(NpcSortOrder order) {
        npcSortOrder = Objects.requireNonNull(order, "order");
        applyNpcSort();
        publish(frame.projectSequence(), OutcomeKind.NONE, List.of());
        return new Update(true, frame, OutcomeKind.NONE);
    }

    /** Selects by a timed visible-order prefix; repeated identical characters cycle matching rows. */
    private Update typeAhead(char character) {
        return typeAheadInView(view, npcView, character);
    }

    /** Selects an NPC by timed visible-order display-name prefix, cycling repeated characters. */
    private Update npcTypeAhead(char character) {
        return typeAheadInView(npcView, view, character);
    }

    /** Selects one visible row in {@code activeView}, clearing the opposing catalog and stale preset selection. */
    private <K> Update selectInView(FilteredView<?, K> activeView, FilteredView<?, ?> opposingView, K identity) {
        Optional<K> previous = activeView.getSelection();
        if (!activeView.select(Objects.requireNonNull(identity, "identity")))
            return new Update(false, frame, OutcomeKind.NONE);
        boolean switched = opposingView.getSelection().isPresent();
        opposingView.clearSelection();
        if (switched || !previous.equals(activeView.getSelection()))
            assignedSelection = Optional.empty();
        publish(frame.projectSequence(), OutcomeKind.NONE, frame.diagnostics());
        return new Update(true, frame, OutcomeKind.NONE);
    }

    /** Advances type-ahead in {@code activeView}, switching the single owner only when the matched row changes. */
    private <K> Update typeAheadInView(FilteredView<?, K> activeView, FilteredView<?, ?> opposingView,
                                       char character) {
        Optional<K> previous = activeView.getSelection();
        if (!activeView.typeAhead(character))
            return new Update(false, frame, OutcomeKind.NONE);
        boolean switched = opposingView.getSelection().isPresent();
        if (switched || !previous.equals(activeView.getSelection())) {
            opposingView.clearSelection();
            assignedSelection = Optional.empty();
            publish(frame.projectSequence(), OutcomeKind.NONE, frame.diagnostics());
        }
        return new Update(true, frame, OutcomeKind.NONE);
    }

    /** Reconciles rows after a creation and switches selection exclusively to the accepted owner identity. */
    private <K> void selectCreatedOwner(ProjectSnapshot snapshot, FilteredView<?, K> activeView,
                                        FilteredView<?, ?> opposingView, K requested) {
        view.setRows(snapshot.getCustomMorphTargets());
        npcView.setRows(snapshot.getNpcMorphAssignments());
        opposingView.clearSelection();
        activeView.select(requested);
        assignedSelection = Optional.empty();
    }

    /** Clears both Morphs catalog selections and any assigned Slider Preset selection together. */
    private void clearOwnerSelection() {
        view.clearSelection();
        npcView.clearSelection();
        assignedSelection = Optional.empty();
    }

    /** Captures the exact accepted visible identity set before requesting destructive confirmation. */
    private Update requestClearVisible() {
        List<NameIdentity> identities = view.visibleSet().getIdentities();
        if (identities.isEmpty())
            return new Update(false, frame, OutcomeKind.NONE);
        pendingEffect = new ConfirmClearVisibleTargets(nextEffectToken++, identities);
        publish(frame.projectSequence(), OutcomeKind.NONE, frame.diagnostics());
        return new Update(true, frame, Optional.of(pendingEffect), OutcomeKind.NONE);
    }

    /** Captures the selected logical target before requesting destructive removal confirmation. */
    private Update requestRemove() {
        CustomMorphTargetSnapshot target = view.selectedRow().orElse(null);
        if (target == null)
            return new Update(false, frame, OutcomeKind.NONE);
        pendingEffect = new ConfirmRemoveTarget(nextEffectToken++, NameIdentity.of(target.getName()));
        publish(frame.projectSequence(), OutcomeKind.NONE, frame.diagnostics());
        return new Update(true, frame, Optional.of(pendingEffect), OutcomeKind.NONE);
    }

    /** Removes the target identity captured before confirmation and never chooses a replacement selection. */
    private Update remove(NameIdentity identity) {
        ProjectOutcome outcome = projectFlow.apply(CustomMorphTargetEdits.delete(identity.getName()));
        return reconcileOutcome(outcome);
    }

    /** Freezes the visible NPC identity set before requesting destructive confirmation. */
    private Update requestClearVisibleNpcs() {
        List<NpcMorphAssignmentIdentity> identities = npcView.visibleSet().getIdentities();
        if (identities.isEmpty())
            return new Update(false, frame, OutcomeKind.NONE);
        pendingEffect = new ConfirmClearVisibleNpcs(nextEffectToken++, identities);
        publish(frame.projectSequence(), OutcomeKind.NONE, frame.diagnostics());
        return new Update(true, frame, Optional.of(pendingEffect), OutcomeKind.NONE);
    }

    /** Captures the visible empty NPC identities and eligible Project presets before the flyout opens. */
    private Update requestFillEmpty() {
        VisibleSet<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> scope = npcView.visibleSet();
        List<NpcMorphAssignmentIdentity> emptyIdentities = new ArrayList<>();
        for (int index = 0; index < scope.size(); index++) {
            if (scope.getRows().get(index).getSliderPresetNames().isEmpty())
                emptyIdentities.add(scope.getIdentities().get(index));
        }
        if (emptyIdentities.isEmpty())
            return fillValidation("MORPHS_NO_EMPTY_VISIBLE", "No NPC in the table is empty!");
        List<SliderPresetSnapshot> eligible = projectFlow.frame().snapshot().getSliderPresets();
        if (eligible.isEmpty())
            return fillValidation(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED,
                    "Create a Slider Preset before filling empty NPC Morph Assignments.");
        pendingEffect = new FillEmpty(nextEffectToken++, emptyIdentities, eligible);
        publish(frame.projectSequence(), OutcomeKind.NONE, List.of());
        return new Update(true, frame, Optional.of(pendingEffect), OutcomeKind.NONE);
    }

    /** Reports a flyout precondition beside the Morphs controls without issuing a Project edit. */
    private Update fillValidation(String code, String message) {
        ProjectDiagnostic diagnostic = new ProjectDiagnostic(code, DiagnosticSeverity.ERROR,
                new SourceLocation(Optional.empty(), Optional.of("npc-morph-assignment.fill-empty"),
                        OptionalInt.empty(), OptionalInt.empty()), message);
        publish(frame.projectSequence(), OutcomeKind.REJECTED, List.of(diagnostic));
        return new Update(false, frame, OutcomeKind.REJECTED);
    }

    /** Freezes the selected NPC snapshot before removal confirmation. */
    private Update requestRemoveNpc() {
        NpcMorphAssignmentSnapshot npc = npcView.selectedRow().orElse(null);
        if (npc == null)
            return new Update(false, frame, OutcomeKind.NONE);
        pendingEffect = new ConfirmRemoveNpc(nextEffectToken++, npc);
        publish(frame.projectSequence(), OutcomeKind.NONE, frame.diagnostics());
        return new Update(true, frame, Optional.of(pendingEffect), OutcomeKind.NONE);
    }

    /** Deletes the exact confirmed NPC identity without selecting another row. */
    private Update removeNpc(NpcMorphAssignmentIdentity identity) {
        return reconcileOutcome(projectFlow.apply(NpcMorphAssignmentEdits.removeNpc(identity)));
    }

    /** Clears both Morphs catalog selections and the assigned-preset selection without writing Project state. */
    private Update clearSelection() {
        clearOwnerSelection();
        publish(frame.projectSequence(), OutcomeKind.NONE, frame.diagnostics());
        return new Update(true, frame, OutcomeKind.NONE);
    }

    /** Clears pane-local validation without changing Project or selection state. */
    private Update dismissDiagnostics() {
        publish(frame.projectSequence(), OutcomeKind.NONE, List.of());
        return new Update(true, frame, OutcomeKind.NONE);
    }

    /** Removes one frozen visible identity set through one authoritative atomic Project edit. */
    private Update clearVisible(List<NameIdentity> identities) {
        ProjectOutcome outcome = projectFlow.apply(CustomMorphTargetEdits.deleteAll(
                identities.stream().map(NameIdentity::getName).toList()));
        return reconcileOutcome(outcome);
    }

    /** Removes one frozen visible NPC identity set in a single atomic Project edit. */
    private Update clearVisibleNpcs(List<NpcMorphAssignmentIdentity> identities) {
        return reconcileOutcome(projectFlow.apply(NpcMorphAssignmentEdits.removeNpcs(identities)));
    }

    /** Submits one raw condition-bearing name through ProjectSession validation. */
    private Update create(String name) {
        List<SliderPresetSnapshot> presets = projectFlow.frame().snapshot().getSliderPresets();
        // Capture the random relationship before apply so retrying or rendering cannot change the edit's meaning.
        List<String> initialAssignments = presets.isEmpty() ? List.of()
                : List.of(presets.get(random.nextInt(presets.size())).getName());
        ProjectOutcome outcome = projectFlow.apply(CustomMorphTargetEdits.create(name, initialAssignments));
        OutcomeKind kind = outcomeKind(outcome);
        if (kind == OutcomeKind.CHANGED || kind == OutcomeKind.UNCHANGED) {
            NameIdentity requested = NameIdentity.of(Objects.requireNonNull(name, "name").trim());
            selectCreatedOwner(outcome.getSnapshot(), view, npcView, requested);
        }
        publish(projectFlow.frame().sequence(), kind, outcome.getDiagnostics());
        return new Update(kind == OutcomeKind.CHANGED || kind == OutcomeKind.UNCHANGED, frame, kind);
    }

    /** Submits raw NPC authoring fields to ProjectSession and selects only its accepted logical identity. */
    private Update createNpc(CreateNpc create) {
        ProjectOutcome outcome = projectFlow.apply(NpcMorphAssignmentEdits.create(create.displayName(),
                create.pluginName(), create.editorId(), create.race(), create.formId()));
        OutcomeKind kind = outcomeKind(outcome);
        if (kind == OutcomeKind.CHANGED || kind == OutcomeKind.UNCHANGED) {
            NpcMorphAssignmentIdentity requested = new NpcMorphAssignmentIdentity(create.pluginName().trim(),
                    create.editorId().trim());
            selectCreatedOwner(outcome.getSnapshot(), npcView, view, requested);
        }
        publish(projectFlow.frame().sequence(), kind, outcome.getDiagnostics());
        return new Update(kind == OutcomeKind.CHANGED || kind == OutcomeKind.UNCHANGED, frame, kind);
    }

    /** Adds one relationship to the selected Custom Morph Target or NPC Morph Assignment. */
    private Update assignSliderPreset(NameIdentity presetIdentity) {
        String presetName = Objects.requireNonNull(presetIdentity, "presetIdentity").getName();
        SelectedOwner owner = selectedOwner().orElse(null);
        if (owner == null)
            return new Update(false, frame, OutcomeKind.NONE);
        return reconcileOutcome(projectFlow.apply(owner.addSliderPreset(presetName)));
    }

    /** Assigns every Project Slider Preset to the selected Custom Morph Target or NPC Morph Assignment atomically. */
    private Update assignAllSliderPresets() {
        SelectedOwner owner = selectedOwner().orElse(null);
        if (owner == null)
            return new Update(false, frame, OutcomeKind.NONE);
        List<String> presetNames = projectFlow.frame().snapshot().getSliderPresets().stream()
                .map(SliderPresetSnapshot::getName)
                .toList();
        return reconcileOutcome(projectFlow.apply(owner.addSliderPresets(presetNames)));
    }

    /** Selects one relationship only when it remains assigned in the latest immutable frame. */
    private Update selectAssignedSliderPreset(NameIdentity identity) {
        NameIdentity requested = Objects.requireNonNull(identity, "identity");
        List<String> assignedNames = selectedOwner().map(SelectedOwner::sliderPresetNames).orElse(List.of());
        if (assignedNames.stream()
                .map(NameIdentity::of)
                .noneMatch(requested::equals))
            return new Update(false, frame, OutcomeKind.NONE);
        assignedSelection = Optional.of(requested);
        publish(frame.projectSequence(), OutcomeKind.NONE, frame.diagnostics());
        return new Update(true, frame, OutcomeKind.NONE);
    }

    /** Clears only preset selection without changing the selected Custom Morph Target, NPC Morph Assignment, or Project. */
    private Update clearAssignedSliderPresetSelection() {
        if (assignedSelection.isEmpty())
            return new Update(false, frame, OutcomeKind.NONE);
        assignedSelection = Optional.empty();
        publish(frame.projectSequence(), OutcomeKind.NONE, frame.diagnostics());
        return new Update(true, frame, OutcomeKind.NONE);
    }

    /** Captures both relationship endpoints before requesting destructive removal confirmation. */
    private Update requestRemoveAssignedSliderPreset() {
        SelectedOwner owner = selectedOwner().orElse(null);
        if (owner == null || assignedSelection.isEmpty())
            return new Update(false, frame, OutcomeKind.NONE);
        pendingEffect = new ConfirmRemoveAssignment(nextEffectToken++, owner, assignedSelection.orElseThrow());
        publish(frame.projectSequence(), OutcomeKind.NONE, frame.diagnostics());
        return new Update(true, frame, Optional.of(pendingEffect), OutcomeKind.NONE);
    }

    /** Captures the selected Custom Morph Target or NPC Morph Assignment before confirmation. */
    private Update requestClearAssignments() {
        SelectedOwner owner = selectedOwner().orElse(null);
        if (owner == null || owner.sliderPresetNames().isEmpty())
            return new Update(false, frame, OutcomeKind.NONE);
        pendingEffect = new ConfirmClearAssignments(nextEffectToken++, owner);
        publish(frame.projectSequence(), OutcomeKind.NONE, frame.diagnostics());
        return new Update(true, frame, Optional.of(pendingEffect), OutcomeKind.NONE);
    }

    /** Reconciles one Project outcome through the common immutable feature-publication path. */
    private Update reconcileOutcome(ProjectOutcome outcome) {
        Objects.requireNonNull(outcome, "outcome");
        view.setRows(outcome.getSnapshot().getCustomMorphTargets());
        npcView.setRows(outcome.getSnapshot().getNpcMorphAssignments());
        OutcomeKind kind = outcomeKind(outcome);
        publish(projectFlow.frame().sequence(), kind, outcome.getDiagnostics());
        return new Update(kind == OutcomeKind.CHANGED || kind == OutcomeKind.UNCHANGED, frame, kind);
    }

    /** Resolves the single selected Custom Morph Target or NPC Morph Assignment, if any. */
    private Optional<SelectedOwner> selectedOwner() {
        Optional<CustomMorphTargetSnapshot> target = view.selectedRow();
        if (target.isPresent())
            return Optional.of(new SelectedOwner.CustomMorphTarget(target.orElseThrow()));
        return npcView.selectedRow().map(SelectedOwner.NpcMorphAssignment::new);
    }

    /** Builds the shared editor and Slider Preset relationship view from the latest coherent Project snapshot. */
    private Optional<SelectedEditor> selectedEditor() {
        return selectedOwner().map(owner -> {
            RelationshipPresets presets = relationshipPresets(owner.sliderPresetNames());
            return new SelectedEditor(owner, presets.assigned(), presets.available(), assignedSelection);
        });
    }

    /**
     * Partitions one owner's assignment names against the current Project catalog.
     * The shared partition keeps Target and NPC editors consistent after a preset rename or removal.
     */
    private RelationshipPresets relationshipPresets(List<String> assignedNames) {
        List<SliderPresetSnapshot> presets = projectFlow.frame().snapshot().getSliderPresets();
        List<SliderPresetSnapshot> assigned = presets.stream()
                .filter(preset -> assignedNames.stream()
                        .anyMatch(name -> name.equalsIgnoreCase(preset.getName())))
                .toList();
        List<SliderPresetSnapshot> available = presets.stream()
                .filter(preset -> assignedNames.stream()
                        .noneMatch(name -> name.equalsIgnoreCase(preset.getName())))
                .toList();
        return new RelationshipPresets(assigned, available);
    }

    /** Assigned and available Slider Presets from one coherent Project catalog. */
    private record RelationshipPresets(List<SliderPresetSnapshot> assigned,
                                       List<SliderPresetSnapshot> available) {
    }

    /** Replaces rows from one coherent Project publication before exposing the next feature frame. */
    private void reconcile(WorkbenchProjectFlow.Frame projectFrame, OutcomeKind outcomeKind,
                           List<ProjectDiagnostic> diagnostics) {
        Objects.requireNonNull(projectFrame, "projectFrame");
        view.setRows(projectFrame.snapshot().getCustomMorphTargets());
        npcView.setRows(projectFrame.snapshot().getNpcMorphAssignments());
        publish(projectFrame.sequence(), outcomeKind, diagnostics);
    }

    /** @return searchable values for one NPC without relying on its display name for identity */
    private static String npcSearchText(NpcMorphAssignmentSnapshot npc) {
        return String.join(" ", npc.getDisplayName(), npc.getPluginName(), npc.getEditorId(), npc.getRace(),
                npc.getFormId());
    }

    /** Applies the retained single-column order to the logical view. */
    private void applySort() {
        view.setSortOrder(List.of(sortOrder == SortOrder.NAME_ASCENDING
                ? SortKey.ascending(NAME_COLUMN)
                : SortKey.descending(NAME_COLUMN)));
    }

    /** Applies the retained NPC display-name or plugin order to the logical view. */
    private void applyNpcSort() {
        npcView.setSortOrder(List.of(switch (npcSortOrder) {
            case DISPLAY_NAME_ASCENDING -> SortKey.ascending(NPC_DISPLAY_NAME_COLUMN);
            case DISPLAY_NAME_DESCENDING -> SortKey.descending(NPC_DISPLAY_NAME_COLUMN);
            case PLUGIN_ASCENDING -> SortKey.ascending(NPC_PLUGIN_COLUMN);
            case PLUGIN_DESCENDING -> SortKey.descending(NPC_PLUGIN_COLUMN);
        }));
    }

    /** Commits one defensively owned immutable feature frame. */
    private void publish(long projectSequence, OutcomeKind outcomeKind, List<ProjectDiagnostic> diagnostics) {
        reconcileAssignedSelection();
        frame = new Frame(++revision, projectSequence, view.visibleSet().getRows(),
                view.getTextFilter(), sortOrder, selectedEditor(), outcomeKind, diagnostics,
                npcView.visibleSet().getRows(), npcView.getTextFilter(), npcSortOrder);
    }

    /** Permanently drops an assigned-preset selection when its owner or relationship is no longer visible. */
    private void reconcileAssignedSelection() {
        if (assignedSelection.isEmpty())
            return;
        NameIdentity selected = assignedSelection.orElseThrow();
        List<String> names = selectedOwner().map(SelectedOwner::sliderPresetNames).orElse(List.of());
        if (names.stream()
                .map(NameIdentity::of)
                .noneMatch(selected::equals))
            assignedSelection = Optional.empty();
    }

    /** Validates that an effect token is strictly positive. */
    private static void requirePositiveToken(long token) {
        if (token <= 0)
            throw new IllegalArgumentException("token must be positive");
    }

    /** Defensively copies a required non-empty operand list. */
    private static <T> List<T> requireNonEmptyList(List<T> values, String name) {
        List<T> copy = List.copyOf(Objects.requireNonNull(values, name));
        if (copy.isEmpty())
            throw new IllegalArgumentException(name + " must not be empty");
        return copy;
    }

    /** Maps the closed Project outcome family into presentation state. */
    private static OutcomeKind outcomeKind(ProjectOutcome outcome) {
        return switch (outcome) {
            case ChangedOutcome _ -> OutcomeKind.CHANGED;
            case UnchangedOutcome _ -> OutcomeKind.UNCHANGED;
            case RejectedOutcome _ -> OutcomeKind.REJECTED;
            case FailedOutcome _ -> OutcomeKind.FAILED;
            case CancelledOutcome _ -> OutcomeKind.CANCELLED;
        };
    }

    /** Closed family of task-oriented Morphs intents. */
    public sealed interface Intent permits Create, CreateNpc, Select, SelectNpc,
            AssignSliderPreset, AssignAllSliderPresets,
            SelectAssignedSliderPreset, ClearAssignedSliderPresetSelection, RemoveAssignedSliderPreset,
            RequestClearAssignments, ChangeFilter, ChangeNpcFilter,
            ChangeSort, ChangeNpcSort, TypeAhead, NpcTypeAhead, RequestRemove, RequestRemoveNpc,
            RequestClearVisible, RequestClearVisibleNpcs, RequestFillEmpty, ApplyFillEmpty, ClearSelection,
            DismissDiagnostics {
    }

    /** Requests one validated Custom Morph Target creation. */
    public record Create(String name) implements Intent {
        /** Captures the raw name so ProjectSession remains the validation authority. */
        public Create {
        }
    }

    /** Requests validated manual NPC Morph Assignment creation. */
    public record CreateNpc(String displayName, String pluginName, String editorId, String race,
                            String formId) implements Intent {
    }

    /** Selects one visible Custom Morph Target by stable logical identity. */
    public record Select(NameIdentity identity) implements Intent {
        /** Validates the immutable selection request. */
        public Select {
            Objects.requireNonNull(identity, "identity");
        }
    }

    /** Selects one visible NPC by its complete plugin/editor identity. */
    public record SelectNpc(NpcMorphAssignmentIdentity identity) implements Intent {
        /** Validates the immutable selection request. */
        public SelectNpc {
            Objects.requireNonNull(identity, "identity");
        }
    }

    /** Assigns one existing Slider Preset to the selected Custom Morph Target or NPC Morph Assignment. */
    public record AssignSliderPreset(NameIdentity identity) implements Intent {
        /** Validates the immutable relationship endpoint. */
        public AssignSliderPreset {
            Objects.requireNonNull(identity, "identity");
        }
    }

    /** Assigns every available Slider Preset to the selected Custom Morph Target or NPC Morph Assignment atomically. */
    public record AssignAllSliderPresets() implements Intent {
    }

    /** Selects one assigned Slider Preset by stable logical identity. */
    public record SelectAssignedSliderPreset(NameIdentity identity) implements Intent {
        /** Validates the immutable relationship-selection request. */
        public SelectAssignedSliderPreset {
            Objects.requireNonNull(identity, "identity");
        }
    }

    /** Clears assigned Slider Preset selection while preserving the selected Custom Morph Target or NPC Morph Assignment. */
    public record ClearAssignedSliderPresetSelection() implements Intent {
    }

    /** Requests confirmation before removing the selected Slider Preset relationship. */
    public record RemoveAssignedSliderPreset() implements Intent {
    }

    /** Requests confirmation before clearing relationships from the selected Custom Morph Target or NPC Morph Assignment. */
    public record RequestClearAssignments() implements Intent {
    }

    /** Changes the case-insensitive Custom Morph Target contains filter. */
    public record ChangeFilter(String text) implements Intent {
        /** Validates the immutable filter text. */
        public ChangeFilter {
            Objects.requireNonNull(text, "text");
        }
    }

    /** Changes the case-insensitive NPC contains filter across identity and metadata. */
    public record ChangeNpcFilter(String text) implements Intent {
        /** Validates the immutable filter request. */
        public ChangeNpcFilter {
            Objects.requireNonNull(text, "text");
        }
    }

    /** Changes the Custom Morph Target presentation order. */
    public record ChangeSort(SortOrder order) implements Intent {
        /** Validates the immutable sort request. */
        public ChangeSort {
            Objects.requireNonNull(order, "order");
        }
    }

    /** Changes the NPC catalog presentation order. */
    public record ChangeNpcSort(NpcSortOrder order) implements Intent {
        /** Validates the immutable sort request. */
        public ChangeNpcSort {
            Objects.requireNonNull(order, "order");
        }
    }

    /** Selects a Custom Morph Target by one type-ahead character. */
    public record TypeAhead(char character) implements Intent {
    }

    /** Selects an NPC by one visible-order display-name type-ahead character. */
    public record NpcTypeAhead(char character) implements Intent {
    }

    /** Requests confirmation before deleting the exact currently visible target set. */
    public record RequestClearVisible() implements Intent {
    }

    /** Requests confirmation before deleting the frozen visible NPC set. */
    public record RequestClearVisibleNpcs() implements Intent {
    }

    /** Captures the visible empty NPC set and eligible presets for one light-dismiss flyout. */
    public record RequestFillEmpty() implements Intent {
    }

    /**
     * Applies the chosen Slider Presets to the open Fill Empty offer through the gated dispatch pipeline.
     *
     * @param token           offer token returned by {@link RequestFillEmpty}
     * @param selectedPresets selected Slider Preset identities from that offer
     */
    public record ApplyFillEmpty(long token, List<NameIdentity> selectedPresets) implements Intent {
        /** Owns an immutable copy of the selection. */
        public ApplyFillEmpty {
            selectedPresets = List.copyOf(Objects.requireNonNull(selectedPresets, "selectedPresets"));
        }
    }

    /** Requests confirmation before deleting the selected Custom Morph Target. */
    public record RequestRemove() implements Intent {
    }

    /** Requests confirmation before deleting the selected NPC Morph Assignment. */
    public record RequestRemoveNpc() implements Intent {
    }

    /** Clears both Morphs catalog selections and their relationship selection. */
    public record ClearSelection() implements Intent {
    }

    /** Dismisses current inline Morphs diagnostics without changing Project state. */
    public record DismissDiagnostics() implements Intent {
    }

    /** Supported Custom Morph Target name presentation orders. */
    public enum SortOrder {
        NAME_ASCENDING("Name (A–Z)"),
        NAME_DESCENDING("Name (Z–A)");

        private final String displayName;

        SortOrder(String displayName) {
            this.displayName = displayName;
        }

        /** @return localized-ready label used by the JavaFX adapter */
        @Override
        public String toString() {
            return displayName;
        }
    }

    /** Supported NPC catalog orders; ties retain canonical Project identity order. */
    public enum NpcSortOrder {
        DISPLAY_NAME_ASCENDING("Display name (A–Z)"),
        DISPLAY_NAME_DESCENDING("Display name (Z–A)"),
        PLUGIN_ASCENDING("Plugin (A–Z)"),
        PLUGIN_DESCENDING("Plugin (Z–A)");

        private final String displayName;

        NpcSortOrder(String displayName) {
            this.displayName = displayName;
        }

        /** @return localized-ready label used by the JavaFX adapter */
        @Override
        public String toString() {
            return displayName;
        }
    }

    /** Observable classification of the most recent Project operation. */
    public enum OutcomeKind {
        NONE,
        CHANGED,
        UNCHANGED,
        REJECTED,
        FAILED,
        CANCELLED
    }

    /**
     * Closed family of tokenized Morphs platform effects realized through {@link com.asdasfa.jbs2bg.workbench.DispatchPipeline}:
     * destructive {@link Confirm} dialogs and the {@link FillEmpty} flyout offer.
     */
    public sealed interface Effect permits Confirm, FillEmpty {
        /** @return positive monotonic token matching the pending effect */
        long token();
    }

    /**
     * Closed family of tokenized destructive confirmations carrying frozen domain operands; the Area owns dialog
     * wording and Activity phrasing.
     */
    public sealed interface Confirm extends Effect permits ConfirmRemoveTarget, ConfirmRemoveNpc,
            ConfirmClearVisibleTargets, ConfirmClearVisibleNpcs, ConfirmRemoveAssignment, ConfirmClearAssignments {
    }

    /**
     * Destructive confirmation for removing one frozen Custom Morph Target.
     *
     * @param token  positive pending effect token
     * @param target frozen Custom Morph Target identity to remove
     */
    public record ConfirmRemoveTarget(long token, NameIdentity target) implements Confirm {
        /** Requires a positive token and non-null target identity. */
        public ConfirmRemoveTarget {
            requirePositiveToken(token);
            Objects.requireNonNull(target, "target");
        }
    }

    /**
     * Destructive confirmation for removing one frozen NPC Morph Assignment.
     *
     * @param token positive pending effect token
     * @param npc   frozen NPC Morph Assignment snapshot to remove
     */
    public record ConfirmRemoveNpc(long token, NpcMorphAssignmentSnapshot npc) implements Confirm {
        /** Requires a positive token and non-null NPC snapshot. */
        public ConfirmRemoveNpc {
            requirePositiveToken(token);
            Objects.requireNonNull(npc, "npc");
        }
    }

    /**
     * Destructive confirmation for clearing one frozen visible Custom Morph Target set.
     *
     * @param token   positive pending effect token
     * @param targets non-empty frozen visible Custom Morph Target identities
     */
    public record ConfirmClearVisibleTargets(long token, List<NameIdentity> targets) implements Confirm {
        /** Requires a positive token and defensively owns a non-empty target identity list. */
        public ConfirmClearVisibleTargets {
            requirePositiveToken(token);
            targets = requireNonEmptyList(targets, "targets");
        }
    }

    /**
     * Destructive confirmation for clearing one frozen visible NPC Morph Assignment set.
     *
     * @param token positive pending effect token
     * @param npcs  non-empty frozen visible NPC Morph Assignment identities
     */
    public record ConfirmClearVisibleNpcs(long token, List<NpcMorphAssignmentIdentity> npcs) implements Confirm {
        /** Requires a positive token and defensively owns a non-empty NPC identity list. */
        public ConfirmClearVisibleNpcs {
            requirePositiveToken(token);
            npcs = requireNonEmptyList(npcs, "npcs");
        }
    }

    /**
     * Destructive confirmation for removing one frozen Slider Preset relationship from a selected owner.
     *
     * @param token  positive pending effect token
     * @param owner  frozen Custom Morph Target or NPC Morph Assignment owner
     * @param preset frozen Slider Preset identity to remove
     */
    public record ConfirmRemoveAssignment(long token, SelectedOwner owner, NameIdentity preset) implements Confirm {
        /** Requires a positive token and non-null relationship endpoints. */
        public ConfirmRemoveAssignment {
            requirePositiveToken(token);
            Objects.requireNonNull(owner, "owner");
            Objects.requireNonNull(preset, "preset");
        }
    }

    /**
     * Destructive confirmation for clearing every Slider Preset relationship from one frozen owner.
     *
     * @param token positive pending effect token
     * @param owner frozen Custom Morph Target or NPC Morph Assignment owner
     */
    public record ConfirmClearAssignments(long token, SelectedOwner owner) implements Confirm {
        /** Requires a positive token and non-null owner. */
        public ConfirmClearAssignments {
            requirePositiveToken(token);
            Objects.requireNonNull(owner, "owner");
        }
    }

    /**
     * Immutable Fill Empty offer binding the light-dismiss flyout to frozen visible empty NPC identities and
     * eligible Project Slider Presets.
     *
     * @param token           positive pending effect token
     * @param emptyIdentities non-empty frozen visible empty NPC Morph Assignment identities
     * @param eligiblePresets non-empty eligible Project Slider Presets captured when the offer opened
     */
    public record FillEmpty(long token, List<NpcMorphAssignmentIdentity> emptyIdentities,
                            List<SliderPresetSnapshot> eligiblePresets) implements Effect {
        /** Requires a positive token and defensively owns non-empty identity and preset lists. */
        public FillEmpty {
            requirePositiveToken(token);
            emptyIdentities = requireNonEmptyList(emptyIdentities, "emptyIdentities");
            eligiblePresets = requireNonEmptyList(eligiblePresets, "eligiblePresets");
        }
    }

    /**
     * Closed union of the two mutually exclusive Morphs owners that can hold Slider Preset relationships.
     * Snapshot instances do not override {@code equals}, so logical identity comparisons use {@link #identity()}.
     */
    public sealed interface SelectedOwner permits SelectedOwner.CustomMorphTarget, SelectedOwner.NpcMorphAssignment {
        /** @return stable case-insensitive logical identity of this owner */
        Identity identity();

        /** @return immutable Slider Preset names currently assigned to this owner */
        List<String> sliderPresetNames();

        /**
         * Builds the authoritative Project edit that assigns one Slider Preset to this owner.
         *
         * @param sliderPresetName Slider Preset name to assign
         * @return immutable relationship-add edit
         */
        ProjectEdit addSliderPreset(String sliderPresetName);

        /**
         * Builds the authoritative Project edit that assigns every supplied Slider Preset to this owner atomically.
         *
         * @param sliderPresetNames Slider Preset names to assign
         * @return immutable relationship-batch edit
         */
        ProjectEdit addSliderPresets(List<String> sliderPresetNames);

        /**
         * Builds the authoritative Project edit that removes one Slider Preset assignment from this owner.
         *
         * @param sliderPresetName Slider Preset name to remove
         * @return immutable relationship-remove edit
         */
        ProjectEdit removeSliderPreset(String sliderPresetName);

        /** @return immutable Project edit that clears every Slider Preset assignment from this owner */
        ProjectEdit clearSliderPresets();

        /**
         * Closed, value-equal logical identity union for {@link SelectedOwner} so owner identity comparisons remain
         * type-safe across snapshot refreshes.
         */
        sealed interface Identity permits Identity.CustomMorphTarget, Identity.NpcMorphAssignment {
            /**
             * Logical identity of a selected Custom Morph Target.
             *
             * @param id case-insensitive Custom Morph Target identity
             */
            record CustomMorphTarget(NameIdentity id) implements Identity {
                /** Rejects a null Custom Morph Target identity. */
                public CustomMorphTarget {
                    Objects.requireNonNull(id, "id");
                }
            }

            /**
             * Logical identity of a selected NPC Morph Assignment.
             *
             * @param id case-insensitive plugin and editor ID identity
             */
            record NpcMorphAssignment(NpcMorphAssignmentIdentity id) implements Identity {
                /** Rejects a null NPC Morph Assignment identity. */
                public NpcMorphAssignment {
                    Objects.requireNonNull(id, "id");
                }
            }
        }

        /** Selected Custom Morph Target owner. */
        record CustomMorphTarget(CustomMorphTargetSnapshot target) implements SelectedOwner {
            /** Rejects a null Custom Morph Target snapshot. */
            public CustomMorphTarget {
                Objects.requireNonNull(target, "target");
            }

            /** {@inheritDoc} */
            @Override
            public Identity.CustomMorphTarget identity() {
                return new Identity.CustomMorphTarget(ProjectIdentities.customMorphTarget(target));
            }

            /** {@inheritDoc} */
            @Override
            public List<String> sliderPresetNames() {
                return target.getSliderPresetNames();
            }

            /** {@inheritDoc} */
            @Override
            public ProjectEdit addSliderPreset(String sliderPresetName) {
                return CustomMorphTargetEdits.addSliderPreset(target.getName(),
                        Objects.requireNonNull(sliderPresetName, "sliderPresetName"));
            }

            /** {@inheritDoc} */
            @Override
            public ProjectEdit addSliderPresets(List<String> sliderPresetNames) {
                return CustomMorphTargetEdits.addSliderPresets(target.getName(),
                        Objects.requireNonNull(sliderPresetNames, "sliderPresetNames"));
            }

            /** {@inheritDoc} */
            @Override
            public ProjectEdit removeSliderPreset(String sliderPresetName) {
                return CustomMorphTargetEdits.removeSliderPreset(target.getName(),
                        Objects.requireNonNull(sliderPresetName, "sliderPresetName"));
            }

            /** {@inheritDoc} */
            @Override
            public ProjectEdit clearSliderPresets() {
                return CustomMorphTargetEdits.clearSliderPresets(target.getName());
            }
        }

        /** Selected NPC Morph Assignment owner. */
        record NpcMorphAssignment(NpcMorphAssignmentSnapshot npc) implements SelectedOwner {
            /** Rejects a null NPC Morph Assignment snapshot. */
            public NpcMorphAssignment {
                Objects.requireNonNull(npc, "npc");
            }

            /** {@inheritDoc} */
            @Override
            public Identity.NpcMorphAssignment identity() {
                return new Identity.NpcMorphAssignment(ProjectIdentities.npcMorphAssignment(npc));
            }

            /** {@inheritDoc} */
            @Override
            public List<String> sliderPresetNames() {
                return npc.getSliderPresetNames();
            }

            /** {@inheritDoc} */
            @Override
            public ProjectEdit addSliderPreset(String sliderPresetName) {
                return NpcMorphAssignmentEdits.addSliderPreset(identity().id(),
                        Objects.requireNonNull(sliderPresetName, "sliderPresetName"));
            }

            /** {@inheritDoc} */
            @Override
            public ProjectEdit addSliderPresets(List<String> sliderPresetNames) {
                return NpcMorphAssignmentEdits.addSliderPresets(identity().id(),
                        Objects.requireNonNull(sliderPresetNames, "sliderPresetNames"));
            }

            /** {@inheritDoc} */
            @Override
            public ProjectEdit removeSliderPreset(String sliderPresetName) {
                return NpcMorphAssignmentEdits.removeSliderPreset(identity().id(),
                        Objects.requireNonNull(sliderPresetName, "sliderPresetName"));
            }

            /** {@inheritDoc} */
            @Override
            public ProjectEdit clearSliderPresets() {
                return NpcMorphAssignmentEdits.clearSliderPresets(identity().id());
            }
        }
    }

    /** Immutable editor and Slider Preset relationship render input for the single selected Morphs owner. */
    public record SelectedEditor(SelectedOwner owner, List<SliderPresetSnapshot> assignedPresets,
                                 List<SliderPresetSnapshot> availablePresets,
                                 Optional<NameIdentity> assignedSelection) {
        /** Defensively owns every relationship list crossing the feature boundary. */
        public SelectedEditor {
            Objects.requireNonNull(owner, "owner");
            assignedPresets = List.copyOf(Objects.requireNonNull(assignedPresets, "assignedPresets"));
            availablePresets = List.copyOf(Objects.requireNonNull(availablePresets, "availablePresets"));
            Objects.requireNonNull(assignedSelection, "assignedSelection");
        }
    }

    /** Immutable render input for the Morphs Area. */
    public record Frame(long revision, long projectSequence, List<CustomMorphTargetSnapshot> visibleTargets,
                        String filterText, SortOrder sortOrder, Optional<SelectedEditor> editor,
                        OutcomeKind outcomeKind, List<ProjectDiagnostic> diagnostics,
                        List<NpcMorphAssignmentSnapshot> visibleNpcs, String npcFilterText,
                        NpcSortOrder npcSortOrder) {
        /** Defensively owns all collections and optional values crossing the feature boundary. */
        public Frame {
            visibleTargets = List.copyOf(Objects.requireNonNull(visibleTargets, "visibleTargets"));
            filterText = Objects.requireNonNull(filterText, "filterText");
            sortOrder = Objects.requireNonNull(sortOrder, "sortOrder");
            editor = Objects.requireNonNull(editor, "editor");
            outcomeKind = Objects.requireNonNull(outcomeKind, "outcomeKind");
            diagnostics = List.copyOf(Objects.requireNonNull(diagnostics, "diagnostics"));
            visibleNpcs = List.copyOf(Objects.requireNonNull(visibleNpcs, "visibleNpcs"));
            npcFilterText = Objects.requireNonNull(npcFilterText, "npcFilterText");
            npcSortOrder = Objects.requireNonNull(npcSortOrder, "npcSortOrder");
        }

        /** @return selected Custom Morph Target identity derived from {@link #editor()} */
        public Optional<NameIdentity> selection() {
            return editor.map(SelectedEditor::owner)
                    .flatMap(owner -> owner instanceof SelectedOwner.CustomMorphTarget target
                            ? Optional.of(target.identity().id())
                            : Optional.empty());
        }

        /** @return selected NPC Morph Assignment identity derived from {@link #editor()} */
        public Optional<NpcMorphAssignmentIdentity> npcSelection() {
            return editor.map(SelectedEditor::owner)
                    .flatMap(owner -> owner instanceof SelectedOwner.NpcMorphAssignment npc
                            ? Optional.of(npc.identity().id())
                            : Optional.empty());
        }
    }

    /** Result of one serialized feature intent. */
    public record Update(boolean accepted, Frame frame, Optional<Effect> effect, OutcomeKind outcomeKind)
            implements WorkbenchFeature.Update<Effect> {
        /** @return the Project sequence the frame was reconciled against, so the pipeline can refresh chrome */
        @Override
        public OptionalLong projectSequence() {
            return OptionalLong.of(frame.projectSequence());
        }

        /** @return OWNER_AREA so reconciling Areas stay clear of diagnostics already presented by Morphs */
        @Override
        public WorkbenchFeature.DiagnosticsScope diagnosticsScope() {
            return WorkbenchFeature.DiagnosticsScope.OWNER_AREA;
        }

        /** Creates an update without a platform effect. */
        public Update(boolean accepted, Frame frame, OutcomeKind outcomeKind) {
            this(accepted, frame, Optional.empty(), outcomeKind);
        }

        /** Validates the immutable result payload. */
        public Update {
            Objects.requireNonNull(frame, "frame");
            effect = Objects.requireNonNull(effect, "effect");
            Objects.requireNonNull(outcomeKind, "outcomeKind");
        }
    }
}
