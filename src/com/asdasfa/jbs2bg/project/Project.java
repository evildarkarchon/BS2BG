package com.asdasfa.jbs2bg.project;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Immutable Project content: the Slider Preset catalog, the Custom Morph Targets,
 * the NPC Morph Assignments, their canonical case-insensitive order, lookup by
 * name or identity, universal value invariants, and referential integrity between
 * Slider Presets and the values that reference them (ADR-0002).
 *
 * <p>Lifecycle state (file identity, dirty, recovered) and Settings-dependent
 * slider-choice projection are deliberately not owned here; the session supplies
 * lifecycle metadata for {@link ProjectSnapshot} creation and supplies narrow
 * choice-projection callbacks for Settings-dependent Slider Preset edits. There
 * is no lock, no Settings dependency, no JavaFX, and no file I/O.
 *
 * <p>Every operation that changes nothing returns {@code this}, so callers can
 * detect a no-op by instance identity. An operation that can violate a Project
 * rule or name an absent target returns a {@link Result}; one that cannot fail
 * returns the next aggregate directly.
 *
 * <p>Relationship operations (assign, unassign, clear) are written once over a
 * {@link ReferrerKey}, which names either referencing kind, so the two kinds
 * cannot drift apart.
 */
final class Project {

    /**
     * Canonical Slider Preset order: display name, without regard to case.
     */
    static final Comparator<SliderPresetSnapshot> SLIDER_PRESET_NAME_ORDER =
            new Comparator<SliderPresetSnapshot>() {
                @Override
                public int compare(SliderPresetSnapshot left, SliderPresetSnapshot right) {
                    return left.getName().compareToIgnoreCase(right.getName());
                }
            };
    /**
     * Canonical Custom Morph Target order: name, without regard to case.
     */
    static final Comparator<CustomMorphTargetSnapshot> CUSTOM_MORPH_TARGET_NAME_ORDER =
            new Comparator<CustomMorphTargetSnapshot>() {
                @Override
                public int compare(CustomMorphTargetSnapshot left, CustomMorphTargetSnapshot right) {
                    return left.getName().compareToIgnoreCase(right.getName());
                }
            };
    /**
     * Canonical NPC Morph Assignment order: plugin name, then editor ID, without regard to case.
     */
    static final Comparator<NpcMorphAssignmentSnapshot> NPC_MORPH_ASSIGNMENT_IDENTITY_ORDER =
            new Comparator<NpcMorphAssignmentSnapshot>() {
                @Override
                public int compare(NpcMorphAssignmentSnapshot left, NpcMorphAssignmentSnapshot right) {
                    int pluginOrder = left.getPluginName().compareToIgnoreCase(right.getPluginName());
                    return pluginOrder != 0 ? pluginOrder
                            : left.getEditorId().compareToIgnoreCase(right.getEditorId());
                }
            };
    /**
     * Canonical order of the Slider Preset names a Custom Morph Target or NPC
     * Morph Assignment carries.
     */
    static final Comparator<String> ASSIGNMENT_NAME_ORDER = String.CASE_INSENSITIVE_ORDER;

    /**
     * Stable edit-request location for missing Slider Preset replacement values.
     */
    private static final SourceLocation SLIDER_PRESET_LOCATION = new SourceLocation(Optional.<Path>empty(),
            Optional.of("slider-preset"), OptionalInt.empty(), OptionalInt.empty());
    /**
     * Stable edit-request location for Slider Preset name rule violations.
     */
    private static final SourceLocation SLIDER_PRESET_NAME_LOCATION = new SourceLocation(Optional.<Path>empty(),
            Optional.of("slider-preset.name"), OptionalInt.empty(), OptionalInt.empty());
    /**
     * Stable edit-request location for missing slider-choice values.
     */
    private static final SourceLocation SLIDER_CHOICE_LOCATION = new SourceLocation(Optional.<Path>empty(),
            Optional.of("slider-preset.slider-choice"), OptionalInt.empty(), OptionalInt.empty());
    /**
     * Stable edit-request location for slider-choice name rule violations.
     */
    private static final SourceLocation SLIDER_CHOICE_NAME_LOCATION = new SourceLocation(Optional.<Path>empty(),
            Optional.of("slider-preset.slider-choice.name"), OptionalInt.empty(), OptionalInt.empty());
    /**
     * Stable edit-request location for slider-choice percentage rule violations.
     */
    private static final SourceLocation SLIDER_CHOICE_PERCENTAGE_LOCATION = new SourceLocation(Optional.<Path>empty(),
            Optional.of("slider-preset.slider-choice.percentage"), OptionalInt.empty(), OptionalInt.empty());
    /**
     * Stable edit-request location for Custom Morph Target name rule violations.
     */
    private static final SourceLocation CUSTOM_MORPH_TARGET_NAME_LOCATION = new SourceLocation(
            Optional.<Path>empty(), Optional.of("custom-morph-target.name"), OptionalInt.empty(),
            OptionalInt.empty());
    /**
     * Stable edit-request location for omitted NPC source values.
     */
    private static final SourceLocation NPC_MORPH_ASSIGNMENT_LOCATION = new SourceLocation(
            Optional.<Path>empty(), Optional.of("npc-morph-assignment"), OptionalInt.empty(),
            OptionalInt.empty());
    /**
     * Stable edit-request location for NPC Morph Assignment identity and field rule violations.
     */
    private static final SourceLocation NPC_MORPH_ASSIGNMENT_IDENTITY_LOCATION = new SourceLocation(
            Optional.<Path>empty(), Optional.of("npc-morph-assignment.identity"), OptionalInt.empty(),
            OptionalInt.empty());

    private static final Referrer<CustomMorphTargetSnapshot> CUSTOM_MORPH_TARGET_REFERRER = new Referrer<>(
            CustomMorphTargetSnapshot::getSliderPresetNames,
            (target, names) -> new CustomMorphTargetSnapshot(target.getName(), names));
    private static final Referrer<NpcMorphAssignmentSnapshot> NPC_MORPH_ASSIGNMENT_REFERRER = new Referrer<>(
            NpcMorphAssignmentSnapshot::getSliderPresetNames,
            (npc, names) -> new NpcMorphAssignmentSnapshot(npc.getDisplayName(), npc.getPluginName(),
                    npc.getEditorId(), npc.getRace(), npc.getFormId(), names));

    /**
     * The one canonical empty aggregate. New Project publishes this instance, so
     * the session can tell a repeated New Project (same instance, Unchanged) from
     * a Project that edits merely emptied again (a different instance, dirty).
     */
    private static final Project EMPTY = new Project(Collections.<SliderPresetSnapshot>emptyList(),
            Collections.<CustomMorphTargetSnapshot>emptyList(), Collections.<NpcMorphAssignmentSnapshot>emptyList());

    private final List<SliderPresetSnapshot> sliderPresets;
    private final List<CustomMorphTargetSnapshot> customMorphTargets;
    private final List<NpcMorphAssignmentSnapshot> npcMorphAssignments;

    /**
     * Adopts already-canonical, already-unmodifiable collections. Only reached
     * from {@link #from(ProjectSnapshot)}, {@link #from(List, List, List)},
     * {@link #empty()}, and operations on a valid aggregate.
     */
    private Project(List<SliderPresetSnapshot> sliderPresets, List<CustomMorphTargetSnapshot> customMorphTargets,
                    List<NpcMorphAssignmentSnapshot> npcMorphAssignments) {
        this.sliderPresets = sliderPresets;
        this.customMorphTargets = customMorphTargets;
        this.npcMorphAssignments = npcMorphAssignments;
    }

    /**
     * Returns the canonical empty aggregate: no Slider Presets, Custom Morph
     * Targets, or NPC Morph Assignments. Always the same instance, so a caller
     * that publishes it can later recognise it by identity.
     *
     * @return the single empty aggregate
     */
    static Project empty() {
        return EMPTY;
    }

    /**
     * Builds an aggregate from a snapshot's content, re-sorting each collection
     * into canonical order and enforcing every universal Project value,
     * uniqueness, and referential-integrity invariant. Lifecycle metadata on the
     * snapshot is ignored.
     *
     * @param snapshot source content
     * @return an aggregate over the snapshot's content
     * @throws NullPointerException     when snapshot is null
     * @throws IllegalArgumentException when any value, uniqueness, or reference invariant is violated
     */
    static Project from(ProjectSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        return from(snapshot.getSliderPresets(), snapshot.getCustomMorphTargets(),
                snapshot.getNpcMorphAssignments());
    }

    /**
     * Builds an aggregate from detached catalog lists, re-sorting each collection
     * into canonical order and enforcing every universal Project value,
     * uniqueness, and referential-integrity invariant.
     *
     * @param sliderPresets       Slider Preset catalog
     * @param customMorphTargets  Custom Morph Target collection
     * @param npcMorphAssignments NPC Morph Assignment collection
     * @return a validated canonical aggregate
     * @throws NullPointerException     when any collection or element is null
     * @throws IllegalArgumentException when any value, uniqueness, or reference invariant is violated
     */
    static Project from(List<SliderPresetSnapshot> sliderPresets, List<CustomMorphTargetSnapshot> customMorphTargets,
                        List<NpcMorphAssignmentSnapshot> npcMorphAssignments) {
        Objects.requireNonNull(sliderPresets, "sliderPresets");
        Objects.requireNonNull(customMorphTargets, "customMorphTargets");
        Objects.requireNonNull(npcMorphAssignments, "npcMorphAssignments");
        List<SliderPresetSnapshot> presets = sorted(sliderPresets, SLIDER_PRESET_NAME_ORDER);
        List<CustomMorphTargetSnapshot> targets = sorted(customMorphTargets, CUSTOM_MORPH_TARGET_NAME_ORDER);
        List<NpcMorphAssignmentSnapshot> npcs = sorted(npcMorphAssignments, NPC_MORPH_ASSIGNMENT_IDENTITY_ORDER);

        Set<String> presetNames = new TreeSet<>(ASSIGNMENT_NAME_ORDER);
        for (SliderPresetSnapshot preset : presets) {
            ProjectValueRules.Problem nameProblem = ProjectValueRules.validateSliderPresetName(preset.getName())
                    .orElse(null);
            if (nameProblem != null)
                throw new IllegalArgumentException(nameProblem.message());
            if (!preset.getName().equals(preset.getName().trim()))
                throw new IllegalArgumentException("Slider Preset name must be trimmed: " + preset.getName());
            ProjectValueRules.Problem choiceProblem = ProjectValueRules.validateSliderChoices(preset.getSliderChoices())
                    .orElse(null);
            if (choiceProblem != null)
                throw new IllegalArgumentException(choiceProblem.message());
            if (!presetNames.add(preset.getName()))
                throw new IllegalArgumentException("Slider Preset names must be unique: " + preset.getName());
        }
        Set<String> targetNames = new TreeSet<>(ASSIGNMENT_NAME_ORDER);
        for (CustomMorphTargetSnapshot target : targets) {
            ProjectValueRules.Problem nameProblem = ProjectValueRules.validateCustomMorphTargetName(target.getName())
                    .orElse(null);
            if (nameProblem != null)
                throw new IllegalArgumentException(nameProblem.message());
            if (!target.getName().equals(target.getName().trim()))
                throw new IllegalArgumentException("Custom Morph Target name must be trimmed: " + target.getName());
            if (!targetNames.add(target.getName()))
                throw new IllegalArgumentException("Custom Morph Target names must be unique: " + target.getName());
            requireKnownPresets(presetNames, target.getSliderPresetNames(), "Custom Morph Target " + target.getName());
        }
        Set<NpcMorphAssignmentIdentity> identities = new HashSet<>();
        for (NpcMorphAssignmentSnapshot npc : npcs) {
            ProjectValueRules.NpcValidation validation = ProjectValueRules.validateNpc(
                    npc.getPluginName(), npc.getEditorId(), npc.getRace(), npc.getFormId());
            if (validation.problem() != null)
                throw new IllegalArgumentException(validation.problem().message());
            if (!npc.getPluginName().equals(npc.getPluginName().trim())
                    || !npc.getEditorId().equals(npc.getEditorId().trim())
                    || !npc.getRace().equals(npc.getRace().trim())
                    || !npc.getFormId().equals(npc.getFormId().trim()))
                throw new IllegalArgumentException("NPC Morph Assignment fields must be trimmed: "
                        + npc.getPluginName() + "/" + npc.getEditorId());
            if (!identities.add(identityOf(npc)))
                throw new IllegalArgumentException("NPC Morph Assignment identities must be unique: "
                        + npc.getPluginName() + "/" + npc.getEditorId());
            requireKnownPresets(presetNames, npc.getSliderPresetNames(),
                    "NPC Morph Assignment " + npc.getPluginName() + "/" + npc.getEditorId());
        }
        return new Project(presets, targets, npcs);
    }

    /**
     * Name-list rewrite for an assignment: a list already holding the name in any
     * casing is unchanged; otherwise the canonical name is added and the list is
     * re-sorted, because the new name may belong at any position.
     */
    private static Function<List<String>, List<String>> withName(String canonicalName) {
        return names -> {
            if (containsIgnoreCase(names, canonicalName))
                return names;
            List<String> rewritten = new ArrayList<>(names.size() + 1);
            rewritten.addAll(names);
            rewritten.add(canonicalName);
            return sorted(rewritten, ASSIGNMENT_NAME_ORDER);
        };
    }

    /**
     * Name-list rewrite for a rename: every case-insensitive match of the previous
     * name becomes the new name and the list is re-sorted, because the new name may
     * belong at a different position.
     */
    private static Function<List<String>, List<String>> renamedNames(String previousName, String changedName) {
        return names -> {
            if (!containsIgnoreCase(names, previousName))
                return names;
            List<String> rewritten = new ArrayList<>(names.size());
            for (String name : names)
                rewritten.add(name.equalsIgnoreCase(previousName) ? changedName : name);
            return sorted(rewritten, ASSIGNMENT_NAME_ORDER);
        };
    }

    /**
     * Name-list rewrite for a removal: every case-insensitive match is dropped, order preserved.
     */
    private static Function<List<String>, List<String>> withoutName(String removedName) {
        return names -> {
            if (!containsIgnoreCase(names, removedName))
                return names;
            List<String> rewritten = new ArrayList<>(names.size());
            for (String name : names) {
                if (!name.equalsIgnoreCase(removedName))
                    rewritten.add(name);
            }
            return Collections.unmodifiableList(rewritten);
        };
    }

    /**
     * Reports whether a name list holds the requested name without regard to case.
     */
    private static boolean containsIgnoreCase(List<String> names, String requestedName) {
        for (String name : names) {
            if (name.equalsIgnoreCase(requestedName))
                return true;
        }
        return false;
    }

    /**
     * Name-list rewrite for a catalog clear: a non-empty list becomes empty.
     */
    private static Function<List<String>, List<String>> clearedNames() {
        return names -> names.isEmpty() ? names : Collections.<String>emptyList();
    }

    /**
     * Extracts the case-insensitive plugin-name/editor-ID identity an NPC Morph Assignment carries.
     */
    private static NpcMorphAssignmentIdentity identityOf(NpcMorphAssignmentSnapshot npc) {
        return new NpcMorphAssignmentIdentity(npc.getPluginName(), npc.getEditorId());
    }

    /**
     * Builds a Slider Preset name diagnostic at the stable name location.
     */
    private static ProjectDiagnostic sliderPresetNameDiagnostic(String code, String message) {
        return new ProjectDiagnostic(code, DiagnosticSeverity.ERROR, SLIDER_PRESET_NAME_LOCATION, message);
    }

    /**
     * Translates a Slider Preset name rule problem into a Project diagnostic.
     */
    private static ProjectDiagnostic sliderPresetNameDiagnostic(ProjectValueRules.Problem problem) {
        return sliderPresetNameDiagnostic(problem.code(), problem.message());
    }

    /**
     * Translates a slider-choice rule problem into a Project diagnostic at its stable logical location.
     */
    private static ProjectDiagnostic sliderChoiceDiagnostic(ProjectValueRules.Problem problem) {
        SourceLocation location = ProjectDiagnosticCodes.SLIDER_CHOICE_PERCENTAGE_INVALID.equals(problem.code())
                ? SLIDER_CHOICE_PERCENTAGE_LOCATION
                : SLIDER_CHOICE_NAME_LOCATION;
        return new ProjectDiagnostic(problem.code(), DiagnosticSeverity.ERROR, location, problem.message());
    }

    /**
     * Builds the duplicate-name diagnostic shared by add, duplicate, and rename.
     */
    private static ProjectDiagnostic duplicateSliderPresetName() {
        return sliderPresetNameDiagnostic(ProjectDiagnosticCodes.SLIDER_PRESET_NAME_DUPLICATE,
                "A Slider Preset with this name already exists.");
    }

    /**
     * Builds the diagnostic for naming a Slider Preset the catalog lacks.
     */
    private static ProjectDiagnostic sliderPresetNotFound() {
        return sliderPresetNameDiagnostic(ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND,
                "The requested Slider Preset does not exist.");
    }

    /**
     * Builds a Custom Morph Target name diagnostic at the stable name location.
     */
    private static ProjectDiagnostic customMorphTargetNameDiagnostic(String code, String message) {
        return new ProjectDiagnostic(code, DiagnosticSeverity.ERROR, CUSTOM_MORPH_TARGET_NAME_LOCATION, message);
    }

    /**
     * Builds the duplicate-name diagnostic for adding a Custom Morph Target.
     */
    private static ProjectDiagnostic duplicateCustomMorphTargetName() {
        return customMorphTargetNameDiagnostic(ProjectDiagnosticCodes.CUSTOM_MORPH_TARGET_NAME_DUPLICATE,
                "A Custom Morph Target with this name already exists.");
    }

    /**
     * Builds the diagnostic for naming a Custom Morph Target the Project lacks.
     */
    private static ProjectDiagnostic customMorphTargetNotFound() {
        return customMorphTargetNameDiagnostic(ProjectDiagnosticCodes.CUSTOM_MORPH_TARGET_NOT_FOUND,
                "The requested Custom Morph Target does not exist.");
    }

    /**
     * Builds an NPC Morph Assignment diagnostic at the stable identity location.
     */
    private static ProjectDiagnostic npcDiagnostic(String code, String message) {
        return new ProjectDiagnostic(code, DiagnosticSeverity.ERROR, NPC_MORPH_ASSIGNMENT_IDENTITY_LOCATION, message);
    }

    /**
     * Builds a duplicate-identity diagnostic at the NPC identity location.
     */
    private static ProjectDiagnostic duplicateNpcMorphAssignmentIdentity(String message) {
        return npcDiagnostic(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_DUPLICATE, message);
    }

    /**
     * Builds the diagnostic for naming an NPC Morph Assignment the Project lacks.
     */
    private static ProjectDiagnostic npcMorphAssignmentNotFound() {
        return npcDiagnostic(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_NOT_FOUND,
                "The requested NPC Morph Assignment does not exist.");
    }

    /**
     * Rejects a referrer naming a Slider Preset the catalog lacks.
     *
     * @throws IllegalArgumentException on the first unknown name
     */
    private static void requireKnownPresets(Set<String> presetNames, List<String> referencedNames, String owner) {
        for (String referencedName : referencedNames) {
            if (!presetNames.contains(referencedName))
                throw new IllegalArgumentException(owner + " references a Slider Preset the Project does not contain: "
                        + referencedName);
        }
    }

    /**
     * Copies and sorts into an unmodifiable list; the input is never mutated.
     */
    private static <T> List<T> sorted(List<T> values, Comparator<? super T> order) {
        List<T> copy = new ArrayList<>(values);
        Collections.sort(copy, order);
        return Collections.unmodifiableList(copy);
    }

    /**
     * Compares complete Slider Preset values so only a real content change makes a
     * new aggregate (and, downstream, dirties the Project). Choice order matters:
     * callers canonicalize choices before replacing.
     */
    private static boolean sameSliderPreset(SliderPresetSnapshot left, SliderPresetSnapshot right) {
        if (!left.getName().equals(right.getName()) || left.isUunp() != right.isUunp()
                || left.getSliderChoices().size() != right.getSliderChoices().size())
            return false;
        for (int index = 0; index < left.getSliderChoices().size(); index++) {
            if (!sameSliderChoice(left.getSliderChoices().get(index), right.getSliderChoices().get(index)))
                return false;
        }
        return true;
    }

    /**
     * Compares every observable slider-choice value, including synthesized-default identity.
     */
    private static boolean sameSliderChoice(SliderChoiceSnapshot left, SliderChoiceSnapshot right) {
        return left.getName().equals(right.getName()) && left.isEnabled() == right.isEnabled()
                && left.getStoredSmallValue().equals(right.getStoredSmallValue())
                && left.getStoredBigValue().equals(right.getStoredBigValue())
                && left.getEffectiveSmallValue() == right.getEffectiveSmallValue()
                && left.getEffectiveBigValue() == right.getEffectiveBigValue()
                && left.getPercentageMinimum() == right.getPercentageMinimum()
                && left.getPercentageMaximum() == right.getPercentageMaximum()
                && left.isMissingDefault() == right.isMissingDefault();
    }

    /**
     * Produces the session-facing snapshot from this content plus the lifecycle
     * state only the session knows.
     *
     * @param fileIdentity    adopted Project path, or empty for an untitled Project
     * @param dirty           whether content has unsaved changes
     * @param lifecycleStatus stable lifecycle classification
     * @return a snapshot over this content
     * @throws IllegalArgumentException when the lifecycle arguments contradict
     *                                  each other or this content (see {@link ProjectSnapshot})
     */
    ProjectSnapshot toSnapshot(Optional<Path> fileIdentity, boolean dirty, ProjectLifecycleStatus lifecycleStatus) {
        return toSnapshot(fileIdentity, dirty, lifecycleStatus, ProjectContentVersion.detached());
    }

    /**
     * Produces a session-owned snapshot carrying the supplied opaque content version.
     */
    ProjectSnapshot toSnapshot(Optional<Path> fileIdentity, boolean dirty, ProjectLifecycleStatus lifecycleStatus,
                               ProjectContentVersion contentVersion) {
        return new ProjectSnapshot(sliderPresets, customMorphTargets, npcMorphAssignments, fileIdentity, dirty,
                lifecycleStatus, contentVersion);
    }

    /**
     * @return Slider Presets in canonical order, as an unmodifiable list
     */
    List<SliderPresetSnapshot> getSliderPresets() {
        return sliderPresets;
    }

    /**
     * @return Custom Morph Targets in canonical order, as an unmodifiable list
     */
    List<CustomMorphTargetSnapshot> getCustomMorphTargets() {
        return customMorphTargets;
    }

    /**
     * @return NPC Morph Assignments in canonical order, as an unmodifiable list
     */
    List<NpcMorphAssignmentSnapshot> getNpcMorphAssignments() {
        return npcMorphAssignments;
    }

    /**
     * Finds a Slider Preset by its case-insensitive logical name.
     *
     * @param name requested name, optionally surrounded by whitespace; null matches nothing
     * @return the catalog value, or empty when no logical Slider Preset matches
     */
    Optional<SliderPresetSnapshot> findSliderPreset(String name) {
        int index = indexOfSliderPreset(name);
        return index < 0 ? Optional.<SliderPresetSnapshot>empty() : Optional.of(sliderPresets.get(index));
    }

    /**
     * Finds a Custom Morph Target by its case-insensitive logical name.
     *
     * @param name requested name, optionally surrounded by whitespace; null matches nothing
     * @return the value, or empty when no logical Custom Morph Target matches
     */
    Optional<CustomMorphTargetSnapshot> findCustomMorphTarget(String name) {
        int index = indexOfCustomMorphTarget(name);
        return index < 0 ? Optional.<CustomMorphTargetSnapshot>empty() : Optional.of(customMorphTargets.get(index));
    }

    /**
     * Finds an NPC Morph Assignment by its complete case-insensitive identity.
     *
     * @param identity requested plugin-name/editor-ID identity; null matches nothing
     * @return the value, or empty when no assignment has that identity
     */
    Optional<NpcMorphAssignmentSnapshot> findNpcMorphAssignment(NpcMorphAssignmentIdentity identity) {
        int index = indexOfNpcMorphAssignment(identity);
        return index < 0 ? Optional.<NpcMorphAssignmentSnapshot>empty() : Optional.of(npcMorphAssignments.get(index));
    }

    /**
     * Validates a requested Slider Preset name, ensures it is unique, obtains
     * its initial choices from the caller-supplied Settings projection, and adds
     * the new non-UUNP Slider Preset in canonical order.
     *
     * @param requestedName  caller-supplied name before trimming
     * @param initialChoices supplies the initial synthesized defaults once the name is accepted
     * @return the next aggregate or the first validation diagnostic
     */
    Result createSliderPreset(String requestedName, Supplier<List<SliderChoiceSnapshot>> initialChoices) {
        Objects.requireNonNull(initialChoices, "initialChoices");
        ProjectValueRules.Problem nameProblem = ProjectValueRules.validateSliderPresetName(requestedName).orElse(null);
        if (nameProblem != null)
            return Result.rejected(sliderPresetNameDiagnostic(nameProblem));
        String normalizedName = ProjectValueRules.normalizeSliderPresetName(requestedName);
        if (indexOfSliderPreset(normalizedName) >= 0)
            return Result.rejected(duplicateSliderPresetName());
        List<SliderChoiceSnapshot> choices = Objects.requireNonNull(initialChoices.get(), "initialChoices");
        ProjectValueRules.Problem choiceProblem = ProjectValueRules.validateSliderChoices(choices).orElse(null);
        if (choiceProblem != null)
            return Result.rejected(sliderChoiceDiagnostic(choiceProblem));
        List<SliderPresetSnapshot> presets = new ArrayList<>(sliderPresets);
        presets.add(new SliderPresetSnapshot(normalizedName, false, choices));
        return Result.of(new Project(sorted(presets, SLIDER_PRESET_NAME_ORDER), customMorphTargets,
                npcMorphAssignments));
    }

    /**
     * Validates and adds a complete Slider Preset value to the catalog. The name
     * is trimmed and checked for non-empty / dot-free / unique rules, and every
     * slider choice is checked for name, percentage, and uniqueness rules.
     *
     * @param preset complete value to add
     * @return the next aggregate, or a diagnostic when a Slider Preset rule is violated
     */
    Result addSliderPreset(SliderPresetSnapshot preset) {
        Objects.requireNonNull(preset, "preset");
        ProjectValueRules.Problem nameProblem = ProjectValueRules.validateSliderPresetName(preset.getName())
                .orElse(null);
        if (nameProblem != null)
            return Result.rejected(sliderPresetNameDiagnostic(nameProblem));
        String normalizedName = ProjectValueRules.normalizeSliderPresetName(preset.getName());
        if (indexOfSliderPreset(normalizedName) >= 0)
            return Result.rejected(duplicateSliderPresetName());
        ProjectValueRules.Problem choiceProblem = ProjectValueRules.validateSliderChoices(preset.getSliderChoices())
                .orElse(null);
        if (choiceProblem != null)
            return Result.rejected(sliderChoiceDiagnostic(choiceProblem));
        SliderPresetSnapshot normalized = normalizedName.equals(preset.getName())
                ? preset
                : new SliderPresetSnapshot(normalizedName, preset.isUunp(), preset.getSliderChoices());
        List<SliderPresetSnapshot> presets = new ArrayList<>(sliderPresets);
        presets.add(normalized);
        return Result.of(new Project(sorted(presets, SLIDER_PRESET_NAME_ORDER), customMorphTargets,
                npcMorphAssignments));
    }

    /**
     * Duplicates an existing Slider Preset under a validated, normalized name.
     * Missing source is diagnosed before duplicate-name validation.
     *
     * @param sourceName    existing logical Slider Preset name
     * @param duplicateName requested name for the copy
     * @return the next aggregate or the first diagnostic
     */
    Result duplicateSliderPreset(String sourceName, String duplicateName) {
        int index = indexOfSliderPreset(sourceName);
        if (index < 0)
            return Result.rejected(sliderPresetNotFound());
        ProjectValueRules.Problem nameProblem = ProjectValueRules.validateSliderPresetName(duplicateName).orElse(null);
        if (nameProblem != null)
            return Result.rejected(sliderPresetNameDiagnostic(nameProblem));
        String normalizedName = ProjectValueRules.normalizeSliderPresetName(duplicateName);
        if (indexOfSliderPreset(normalizedName) >= 0)
            return Result.rejected(duplicateSliderPresetName());
        SliderPresetSnapshot source = sliderPresets.get(index);
        List<SliderPresetSnapshot> presets = new ArrayList<>(sliderPresets);
        presets.add(new SliderPresetSnapshot(normalizedName, source.isUunp(), source.getSliderChoices()));
        return Result.of(new Project(sorted(presets, SLIDER_PRESET_NAME_ORDER), customMorphTargets,
                npcMorphAssignments));
    }

    /**
     * Replaces one Slider Preset's complete value after checking existence,
     * replacement presence, display-name rules, duplicate-name clash, and
     * slider-choice validity, then invoking the caller's Settings-aware choice
     * projection.
     *
     * @param currentName    existing logical Slider Preset name
     * @param replacement    requested replacement value
     * @param projectChoices callback receiving {@code (current, replacement)} to derive canonical effective choices
     * @return the next aggregate, {@code this} on no-op, or the first diagnostic
     */
    Result updateSliderPreset(String currentName, SliderPresetSnapshot replacement,
                              BiFunction<SliderPresetSnapshot, SliderPresetSnapshot,
                                      List<SliderChoiceSnapshot>> projectChoices) {
        Objects.requireNonNull(projectChoices, "projectChoices");
        int index = indexOfSliderPreset(currentName);
        if (index < 0)
            return Result.rejected(sliderPresetNotFound());
        if (replacement == null)
            return Result.rejected(new ProjectDiagnostic(ProjectDiagnosticCodes.SLIDER_PRESET_VALUE_REQUIRED,
                    DiagnosticSeverity.ERROR, SLIDER_PRESET_LOCATION,
                    "A Slider Preset update requires a replacement value."));
        ProjectValueRules.Problem nameProblem = ProjectValueRules.validateSliderPresetName(replacement.getName())
                .orElse(null);
        if (nameProblem != null)
            return Result.rejected(sliderPresetNameDiagnostic(nameProblem));
        SliderPresetSnapshot current = sliderPresets.get(index);
        String normalizedName = ProjectValueRules.normalizeSliderPresetName(replacement.getName());
        // Apply rename first so duplicate-name clashes report before slider-choice errors.
        Result renamed = renameSliderPreset(current.getName(), normalizedName);
        if (renamed.isRejected())
            return renamed;
        ProjectValueRules.Problem choiceProblem = ProjectValueRules.validateSliderChoices(
                replacement.getSliderChoices()).orElse(null);
        if (choiceProblem != null)
            return Result.rejected(sliderChoiceDiagnostic(choiceProblem));
        List<SliderChoiceSnapshot> projectedChoices = Objects.requireNonNull(
                projectChoices.apply(current, replacement), "projectedChoices");
        SliderPresetSnapshot projected = new SliderPresetSnapshot(normalizedName, replacement.isUunp(),
                projectedChoices);
        return Result.of(renamed.getProject().replaceSliderPreset(normalizedName, projected));
    }

    /**
     * Changes a Slider Preset's UUNP flag using the caller-supplied default
     * rebuild projection. Same-mode requests are no-ops without invoking the
     * callback.
     *
     * @param name           existing logical Slider Preset name
     * @param uunp           target UUNP flag
     * @param rebuildChoices callback receiving the current preset to rebuild choices for the target mode
     * @return the next aggregate, {@code this} on same-mode no-op, or a not-found diagnostic
     */
    Result setSliderPresetUunp(String name, boolean uunp,
                               Function<SliderPresetSnapshot, List<SliderChoiceSnapshot>> rebuildChoices) {
        Objects.requireNonNull(rebuildChoices, "rebuildChoices");
        int index = indexOfSliderPreset(name);
        if (index < 0)
            return Result.rejected(sliderPresetNotFound());
        SliderPresetSnapshot current = sliderPresets.get(index);
        if (current.isUunp() == uunp)
            return Result.of(this);
        List<SliderChoiceSnapshot> rebuilt = Objects.requireNonNull(rebuildChoices.apply(current), "rebuiltChoices");
        return Result.of(replaceSliderPreset(current.getName(),
                new SliderPresetSnapshot(current.getName(), uunp, rebuilt)));
    }

    /**
     * Validates and upserts one slider choice on an existing Slider Preset using
     * the caller's Settings-aware effective-endpoint projection.
     *
     * @param presetName  existing logical Slider Preset name
     * @param choice      requested slider choice
     * @param applyChoice callback receiving {@code (current, choice)} to resolve and insert the choice
     * @return the next aggregate, {@code this} on no-op, or the first diagnostic
     */
    Result setSliderChoice(String presetName, SliderChoiceSnapshot choice,
                           BiFunction<SliderPresetSnapshot, SliderChoiceSnapshot,
                                   List<SliderChoiceSnapshot>> applyChoice) {
        Objects.requireNonNull(applyChoice, "applyChoice");
        int index = indexOfSliderPreset(presetName);
        if (index < 0)
            return Result.rejected(sliderPresetNotFound());
        if (choice == null)
            return Result.rejected(new ProjectDiagnostic(ProjectDiagnosticCodes.SLIDER_CHOICE_REQUIRED,
                    DiagnosticSeverity.ERROR, SLIDER_CHOICE_LOCATION,
                    "A slider-choice edit requires a value."));
        ProjectValueRules.Problem choiceProblem = ProjectValueRules.validateSliderChoice(choice).orElse(null);
        if (choiceProblem != null)
            return Result.rejected(sliderChoiceDiagnostic(choiceProblem));
        SliderPresetSnapshot current = sliderPresets.get(index);
        List<SliderChoiceSnapshot> nextChoices = Objects.requireNonNull(
                applyChoice.apply(current, choice), "nextChoices");
        return Result.of(replaceSliderPreset(current.getName(),
                new SliderPresetSnapshot(current.getName(), current.isUunp(), nextChoices)));
    }

    /**
     * Replaces one Slider Preset's complete value under its current display name.
     * Retained for Settings refreshes and XML upserts where the preset identity
     * and choice payload are already established.
     *
     * @param name        existing logical Slider Preset name
     * @param replacement value carrying exactly the current display name
     * @return the next aggregate, or {@code this} when every observable value is equal
     * @throws IllegalArgumentException when no Slider Preset has that name or the
     *                                  replacement carries a different display name
     */
    Project replaceSliderPreset(String name, SliderPresetSnapshot replacement) {
        Objects.requireNonNull(replacement, "replacement");
        int index = requireSliderPreset(name);
        SliderPresetSnapshot current = sliderPresets.get(index);
        if (!current.getName().equals(replacement.getName()))
            throw new IllegalArgumentException("Replacing a Slider Preset must keep its display name; rename instead: "
                    + current.getName() + " -> " + replacement.getName());
        if (sameSliderPreset(current, replacement))
            return this;
        List<SliderPresetSnapshot> presets = new ArrayList<>(sliderPresets);
        presets.set(index, replacement);
        // Same display name means the same sort position, so no re-sort is needed.
        return new Project(Collections.unmodifiableList(presets), customMorphTargets, npcMorphAssignments);
    }

    /**
     * Adds a Slider Preset, or replaces the UUNP flag and slider choices of the one
     * that already has its name. On replace the existing display name's casing is
     * kept, which is what BodySlide XML import relies on; referrers therefore never
     * need rewriting.
     *
     * @param candidate imported value
     * @return the next aggregate, or {@code this} when nothing observable changed
     */
    Project upsertSliderPreset(SliderPresetSnapshot candidate) {
        Objects.requireNonNull(candidate, "candidate");
        int index = indexOfSliderPreset(candidate.getName());
        if (index < 0)
            return addSliderPreset(candidate).getProject();
        SliderPresetSnapshot current = sliderPresets.get(index);
        return replaceSliderPreset(current.getName(),
                new SliderPresetSnapshot(current.getName(), candidate.isUunp(), candidate.getSliderChoices()));
    }

    /**
     * Changes a Slider Preset's display name, including case-only changes, and
     * rewrites every Custom Morph Target and NPC Morph Assignment reference to it.
     *
     * @param currentName existing logical Slider Preset name
     * @param newName     requested display name
     * @return the next aggregate, {@code this} when the trimmed display name is
     * already identical, or a diagnostic when the source is missing, the new name
     * is invalid, or a different Slider Preset already has that name
     */
    Result renameSliderPreset(String currentName, String newName) {
        int index = indexOfSliderPreset(currentName);
        if (index < 0)
            return Result.rejected(sliderPresetNotFound());
        ProjectValueRules.Problem nameProblem = ProjectValueRules.validateSliderPresetName(newName).orElse(null);
        if (nameProblem != null)
            return Result.rejected(sliderPresetNameDiagnostic(nameProblem));
        String normalizedNewName = ProjectValueRules.normalizeSliderPresetName(newName);
        SliderPresetSnapshot current = sliderPresets.get(index);
        if (current.getName().equals(normalizedNewName))
            return Result.of(this);
        int clash = indexOfSliderPreset(normalizedNewName);
        if (clash >= 0 && clash != index)
            return Result.rejected(duplicateSliderPresetName());
        List<SliderPresetSnapshot> presets = new ArrayList<>(sliderPresets);
        presets.set(index, new SliderPresetSnapshot(normalizedNewName, current.isUunp(), current.getSliderChoices()));
        return Result.of(cascade(sorted(presets, SLIDER_PRESET_NAME_ORDER),
                renamedNames(current.getName(), normalizedNewName)));
    }

    /**
     * Removes a Slider Preset and every reference to it from Custom Morph Targets
     * and NPC Morph Assignments, without reporting the removed references.
     *
     * @param name existing logical Slider Preset name
     * @return the next aggregate, or a not-found diagnostic when no Slider Preset has that name
     */
    Result removeSliderPreset(String name) {
        int index = indexOfSliderPreset(name);
        if (index < 0)
            return Result.rejected(sliderPresetNotFound());
        String removedName = sliderPresets.get(index).getName();
        List<SliderPresetSnapshot> presets = new ArrayList<>(sliderPresets);
        presets.remove(index);
        // Removing an element keeps the remaining order, so no re-sort is needed.
        return Result.of(cascade(Collections.unmodifiableList(presets), withoutName(removedName)));
    }

    /**
     * Resolves and deduplicates case-insensitive Slider Preset names against this
     * aggregate before removing all matched presets in one immutable fold.
     *
     * @param names requested logical Slider Preset names
     * @return the next aggregate, {@code this} when empty, or a diagnostic on null list or missing preset
     */
    Result removeSliderPresets(List<String> names) {
        if (names == null)
            return Result.rejected(sliderPresetNameDiagnostic(ProjectDiagnosticCodes.SLIDER_PRESET_NAME_REQUIRED,
                    "Filtered Slider Preset clearing requires an identity selection."));
        Set<String> canonicalNames = new LinkedHashSet<>(names.size());
        for (String name : names) {
            int index = indexOfSliderPreset(name);
            if (index < 0)
                return Result.rejected(sliderPresetNotFound());
            canonicalNames.add(sliderPresets.get(index).getName());
        }
        Project next = this;
        for (String canonical : canonicalNames)
            next = next.removeSliderPreset(canonical).getProject();
        return Result.of(next);
    }

    /**
     * Removes every Slider Preset and clears every Custom Morph Target and NPC
     * Morph Assignment reference.
     *
     * @return the next aggregate, or {@code this} when the catalog is already empty
     */
    Project clearSliderPresets() {
        if (sliderPresets.isEmpty())
            return this;
        return cascade(Collections.<SliderPresetSnapshot>emptyList(), clearedNames());
    }

    /**
     * Creates a Custom Morph Target and resolves its initial Slider Preset
     * relationships as one atomic operation. Target-name validation and duplicate
     * checking run before Slider Preset resolution.
     *
     * @param name              requested Custom Morph Target name
     * @param sliderPresetNames initial Slider Preset assignments
     * @return the next aggregate or the first diagnostic
     */
    Result createCustomMorphTarget(String name, List<String> sliderPresetNames) {
        ProjectValueRules.Problem nameProblem = ProjectValueRules.validateCustomMorphTargetName(name).orElse(null);
        if (nameProblem != null)
            return Result.rejected(customMorphTargetNameDiagnostic(nameProblem.code(), nameProblem.message()));
        String normalizedName = ProjectValueRules.normalizeCustomMorphTargetName(name);
        Result added = addCustomMorphTarget(new CustomMorphTargetSnapshot(normalizedName, Collections.<String>emptyList()));
        if (added.isRejected())
            return added;
        return added.getProject().assignSliderPresets(ReferrerKey.customMorphTarget(normalizedName), sliderPresetNames);
    }

    /**
     * Validates and adds a Custom Morph Target. The name is trimmed and checked
     * for non-empty and unique rules. The value's Slider Preset names are adopted
     * as given, so a caller that wants them resolved to catalog casing uses
     * {@link #createCustomMorphTarget(String, List)}.
     *
     * @param target complete value to add
     * @return the next aggregate, or a diagnostic when the name is invalid or duplicate
     * @throws IllegalArgumentException when the value names a Slider Preset the catalog lacks
     */
    Result addCustomMorphTarget(CustomMorphTargetSnapshot target) {
        Objects.requireNonNull(target, "target");
        ProjectValueRules.Problem nameProblem = ProjectValueRules.validateCustomMorphTargetName(target.getName())
                .orElse(null);
        if (nameProblem != null)
            return Result.rejected(customMorphTargetNameDiagnostic(nameProblem.code(), nameProblem.message()));
        String normalizedName = ProjectValueRules.normalizeCustomMorphTargetName(target.getName());
        if (indexOfCustomMorphTarget(normalizedName) >= 0)
            return Result.rejected(duplicateCustomMorphTargetName());
        Set<String> presetNames = new TreeSet<>(ASSIGNMENT_NAME_ORDER);
        for (SliderPresetSnapshot preset : sliderPresets)
            presetNames.add(preset.getName());
        requireKnownPresets(presetNames, target.getSliderPresetNames(), "Custom Morph Target " + normalizedName);
        CustomMorphTargetSnapshot normalized = normalizedName.equals(target.getName())
                ? target
                : new CustomMorphTargetSnapshot(normalizedName, target.getSliderPresetNames());
        List<CustomMorphTargetSnapshot> targets = new ArrayList<>(customMorphTargets);
        targets.add(normalized);
        return Result.of(new Project(sliderPresets, sorted(targets, CUSTOM_MORPH_TARGET_NAME_ORDER),
                npcMorphAssignments));
    }

    /**
     * Removes a Custom Morph Target. Nothing references a Custom Morph Target, so
     * there is no cascade.
     *
     * @param name existing logical Custom Morph Target name
     * @return the next aggregate, or a not-found diagnostic when no target has that name
     */
    Result removeCustomMorphTarget(String name) {
        int index = indexOfCustomMorphTarget(name);
        if (index < 0)
            return Result.rejected(customMorphTargetNotFound());
        List<CustomMorphTargetSnapshot> targets = new ArrayList<>(customMorphTargets);
        targets.remove(index);
        // Removing an element keeps the remaining order, so no re-sort is needed.
        return Result.of(new Project(sliderPresets, Collections.unmodifiableList(targets), npcMorphAssignments));
    }

    /**
     * Resolves and deduplicates case-insensitive Custom Morph Target names against
     * this aggregate before removing all matched targets in one immutable fold.
     *
     * @param names requested logical Custom Morph Target names
     * @return the next aggregate, {@code this} when empty, or a diagnostic on null list or missing target
     */
    Result removeCustomMorphTargets(List<String> names) {
        if (names == null)
            return Result.rejected(customMorphTargetNameDiagnostic(
                    ProjectDiagnosticCodes.CUSTOM_MORPH_TARGET_NAME_REQUIRED,
                    "Filtered Custom Morph Target clearing requires an identity selection."));
        Set<String> canonicalNames = new LinkedHashSet<>(names.size());
        for (String name : names) {
            int index = indexOfCustomMorphTarget(name);
            if (index < 0)
                return Result.rejected(customMorphTargetNotFound());
            canonicalNames.add(customMorphTargets.get(index).getName());
        }
        Project next = this;
        for (String canonical : canonicalNames)
            next = next.removeCustomMorphTarget(canonical).getProject();
        return Result.of(next);
    }

    /**
     * Removes every Custom Morph Target.
     *
     * @return the next aggregate, or {@code this} when there are none
     */
    Project clearCustomMorphTargets() {
        if (customMorphTargets.isEmpty())
            return this;
        return new Project(sliderPresets, Collections.<CustomMorphTargetSnapshot>emptyList(), npcMorphAssignments);
    }

    /**
     * Validates and adds one manually authored NPC Morph Assignment with no
     * initial Slider Preset relationships.
     *
     * @param displayName optional display name; blank falls back to {@code Unnamed (<editorId>)}
     * @param pluginName  source plugin or mod name
     * @param editorId    NPC editor ID
     * @param race        NPC race
     * @param rawFormId   raw hexadecimal Form ID before normalization
     * @return the next aggregate or the first diagnostic
     */
    Result createNpcMorphAssignment(String displayName, String pluginName, String editorId, String race,
                                    String rawFormId) {
        ProjectValueRules.AuthoredNpcValidation validation = ProjectValueRules.normalizeAuthoredNpc(
                displayName, pluginName, editorId, race, rawFormId, Collections.<String>emptyList());
        if (validation.problem() != null)
            return Result.rejected(npcDiagnostic(validation.problem().code(), validation.problem().message()));
        return addValidatedNpcMorphAssignment(validation.snapshot());
    }

    /**
     * Validates, normalizes, and promotes one NPC Morph Assignment from copied
     * source values. Field rules run before duplicate-identity checks, which run
     * before Slider Preset resolution.
     *
     * @param source complete source value to copy
     * @return the next aggregate or the first diagnostic
     */
    Result addNpcMorphAssignment(NpcMorphAssignmentSnapshot source) {
        if (source == null)
            return Result.rejected(new ProjectDiagnostic(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED,
                    DiagnosticSeverity.ERROR, NPC_MORPH_ASSIGNMENT_LOCATION,
                    "Adding an NPC requires copied source values."));
        ProjectValueRules.AuthoredNpcValidation validation = ProjectValueRules.normalizeAuthoredNpc(
                source.getDisplayName(), source.getPluginName(), source.getEditorId(),
                source.getRace(), source.getFormId(), source.getSliderPresetNames());
        if (validation.problem() != null)
            return Result.rejected(npcDiagnostic(validation.problem().code(), validation.problem().message()));
        return addValidatedNpcMorphAssignment(validation.snapshot());
    }

    /**
     * Inserts an already field-validated and normalized NPC Morph Assignment after
     * checking identity uniqueness and resolving its Slider Preset names.
     */
    private Result addValidatedNpcMorphAssignment(NpcMorphAssignmentSnapshot normalized) {
        NpcMorphAssignmentIdentity identity = identityOf(normalized);
        if (indexOfNpcMorphAssignment(identity) >= 0)
            return Result.rejected(duplicateNpcMorphAssignmentIdentity(
                    "An NPC Morph Assignment with this plugin name and editor ID already exists."));
        List<NpcMorphAssignmentSnapshot> npcs = new ArrayList<>(npcMorphAssignments);
        npcs.add(NPC_MORPH_ASSIGNMENT_REFERRER.copyWithNames(normalized, Collections.<String>emptyList()));
        Project added = new Project(sliderPresets, customMorphTargets,
                sorted(npcs, NPC_MORPH_ASSIGNMENT_IDENTITY_ORDER));
        return added.assignSliderPresets(ReferrerKey.npcMorphAssignment(identity), normalized.getSliderPresetNames());
    }

    /**
     * Validates and normalizes every source row's NPC fields first, then skips
     * identities already present in this aggregate, rejects identities repeated
     * within the batch, and resolves Slider Presets on newly added rows as one
     * atomic fold.
     *
     * @param sources caller-filtered source values, in any order
     * @return the next aggregate, {@code this} when every member was already
     * present, or the first diagnostic
     */
    Result addNpcMorphAssignments(List<NpcMorphAssignmentSnapshot> sources) {
        if (sources == null)
            return Result.rejected(npcDiagnostic(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED,
                    "Filtered NPC promotion requires copied source values."));
        List<NpcMorphAssignmentSnapshot> normalizedSources = new ArrayList<>(sources.size());
        for (NpcMorphAssignmentSnapshot source : sources) {
            if (source == null)
                return Result.rejected(npcDiagnostic(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED,
                        "Filtered NPC promotion requires copied source values."));
            ProjectValueRules.AuthoredNpcValidation validation = ProjectValueRules.normalizeAuthoredNpc(
                    source.getDisplayName(), source.getPluginName(), source.getEditorId(),
                    source.getRace(), source.getFormId(), source.getSliderPresetNames());
            if (validation.problem() != null)
                return Result.rejected(npcDiagnostic(validation.problem().code(), validation.problem().message()));
            normalizedSources.add(validation.snapshot());
        }
        Project next = this;
        for (NpcMorphAssignmentSnapshot source : normalizedSources) {
            NpcMorphAssignmentIdentity identity = identityOf(source);
            if (indexOfNpcMorphAssignment(identity) >= 0)
                continue;
            // Absent from this aggregate but present in the fold so far means the
            // batch itself repeats the identity, which has its own message.
            if (next.indexOfNpcMorphAssignment(identity) >= 0)
                return Result.rejected(duplicateNpcMorphAssignmentIdentity(
                        "A filtered NPC batch contains duplicate plugin-name/editor-ID identity."));
            Result step = next.addValidatedNpcMorphAssignment(source);
            if (step.isRejected())
                return step;
            next = step.getProject();
        }
        return Result.of(next);
    }

    /**
     * Validates, normalizes, and classifies each NPC source row against the
     * current identities and Slider Preset catalog, then builds one sorted
     * immutable aggregate from every accepted row. Rejected rows do not reserve an
     * identity, so a later valid row can use it.
     *
     * @param sources caller-selected NPC source rows in request order
     * @return one result per source and the aggregate after accepted rows
     */
    NpcPromotion promoteNpcMorphAssignments(List<NpcMorphAssignmentSnapshot> sources) {
        Objects.requireNonNull(sources, "sources");
        Set<NpcMorphAssignmentIdentity> identities = new HashSet<>();
        for (NpcMorphAssignmentSnapshot existing : npcMorphAssignments)
            identities.add(identityOf(existing));
        Map<String, String> canonicalPresets = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (SliderPresetSnapshot preset : sliderPresets)
            canonicalPresets.put(preset.getName(), preset.getName());

        List<NpcMorphAssignmentSnapshot> accepted = new ArrayList<>();
        List<Optional<ProjectDiagnostic>> diagnostics = new ArrayList<>(sources.size());
        for (NpcMorphAssignmentSnapshot raw : sources) {
            ProjectValueRules.AuthoredNpcValidation validation = ProjectValueRules.normalizeAuthoredNpc(
                    raw.getDisplayName(), raw.getPluginName(), raw.getEditorId(),
                    raw.getRace(), raw.getFormId(), raw.getSliderPresetNames());
            if (validation.problem() != null) {
                diagnostics.add(Optional.of(npcDiagnostic(
                        validation.problem().code(), validation.problem().message())));
                continue;
            }
            NpcMorphAssignmentSnapshot source = validation.snapshot();
            NpcMorphAssignmentIdentity identity = identityOf(source);
            if (identities.contains(identity)) {
                diagnostics.add(Optional.of(duplicateNpcMorphAssignmentIdentity(
                        "An NPC Morph Assignment with this plugin name and editor ID already exists.")));
                continue;
            }
            Set<String> assigned = new TreeSet<>(ASSIGNMENT_NAME_ORDER);
            ProjectDiagnostic rejection = null;
            for (String requested : source.getSliderPresetNames()) {
                String canonical = canonicalPresets.get(requested.trim());
                if (canonical == null) {
                    rejection = sliderPresetNotFound();
                    break;
                }
                assigned.add(canonical);
            }
            if (rejection != null) {
                diagnostics.add(Optional.of(rejection));
                continue;
            }
            // Copy only accepted values; no intermediate Project or sorted NPC list escapes this batch.
            accepted.add(NPC_MORPH_ASSIGNMENT_REFERRER.copyWithNames(source, List.copyOf(assigned)));
            identities.add(identity);
            diagnostics.add(Optional.empty());
        }
        if (accepted.isEmpty())
            return new NpcPromotion(this, diagnostics);
        List<NpcMorphAssignmentSnapshot> combined = new ArrayList<>(npcMorphAssignments.size() + accepted.size());
        combined.addAll(npcMorphAssignments);
        combined.addAll(accepted);
        return new NpcPromotion(new Project(sliderPresets, customMorphTargets,
                sorted(combined, NPC_MORPH_ASSIGNMENT_IDENTITY_ORDER)), diagnostics);
    }

    /** Immutable aggregate and per-row rejection details of one NPC promotion. */
    record NpcPromotion(Project project, List<Optional<ProjectDiagnostic>> diagnostics) {
        /** Defensively owns diagnostics while the aggregate remains immutable. */
        NpcPromotion {
            Objects.requireNonNull(project, "project");
            diagnostics = List.copyOf(diagnostics);
        }
    }

    /**
     * Removes one NPC Morph Assignment. Nothing references an NPC Morph Assignment,
     * so there is no cascade.
     *
     * @param identity existing identity
     * @return the next aggregate, or a not-found diagnostic when no assignment has that identity
     */
    Result removeNpcMorphAssignment(NpcMorphAssignmentIdentity identity) {
        int index = indexOfNpcMorphAssignment(identity);
        if (index < 0)
            return Result.rejected(npcMorphAssignmentNotFound());
        List<NpcMorphAssignmentSnapshot> npcs = new ArrayList<>(npcMorphAssignments);
        npcs.remove(index);
        // Removing an element keeps the remaining order, so no re-sort is needed.
        return Result.of(new Project(sliderPresets, customMorphTargets, Collections.unmodifiableList(npcs)));
    }

    /**
     * Removes every NPC Morph Assignment whose identity is in a caller-filtered
     * selection. The selection is a set to subtract rather than a lookup, so an
     * identity that names nothing, or is repeated, is harmless.
     *
     * @param identities caller-selected identities
     * @return the next aggregate, {@code this} when no identity matched, or a diagnostic when null
     */
    Result removeNpcMorphAssignments(List<NpcMorphAssignmentIdentity> identities) {
        if (identities == null)
            return Result.rejected(npcDiagnostic(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED,
                    "Filtered NPC removal requires an identity selection."));
        Set<NpcMorphAssignmentIdentity> selected = new HashSet<>(identities);
        List<NpcMorphAssignmentSnapshot> remaining = new ArrayList<>(npcMorphAssignments.size());
        for (NpcMorphAssignmentSnapshot npc : npcMorphAssignments) {
            if (!selected.contains(identityOf(npc)))
                remaining.add(npc);
        }
        if (remaining.size() == npcMorphAssignments.size())
            return Result.of(this);
        // Filtering keeps the remaining order, so no re-sort is needed.
        return Result.of(new Project(sliderPresets, customMorphTargets, Collections.unmodifiableList(remaining)));
    }

    /**
     * Removes every NPC Morph Assignment.
     *
     * @return the next aggregate, or {@code this} when there are none
     */
    Project clearNpcMorphAssignments() {
        if (npcMorphAssignments.isEmpty())
            return this;
        return new Project(sliderPresets, customMorphTargets, Collections.<NpcMorphAssignmentSnapshot>emptyList());
    }

    /**
     * Clears every Slider Preset assignment from the selected NPC Morph
     * Assignments as one atomic edit; any missing identity rejects the whole
     * selection before anything changes.
     *
     * @param identities caller-selected NPC identities
     * @return the next aggregate, {@code this} when none had assignments, or the first diagnostic
     */
    Result clearNpcSliderPresetAssignments(List<NpcMorphAssignmentIdentity> identities) {
        if (identities == null)
            return Result.rejected(npcDiagnostic(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED,
                    "Filtered assignment clearing requires an NPC identity selection."));
        List<ReferrerKey> keys = new ArrayList<>(identities.size());
        for (NpcMorphAssignmentIdentity identity : identities)
            keys.add(ReferrerKey.npcMorphAssignment(identity));
        return clearSliderPresetAssignments(keys);
    }

    /**
     * Assigns one Slider Preset to each NPC Morph Assignment that has none, from
     * explicit caller decisions, as one fold over {@link #assignSliderPreset}. Every
     * choice is checked in order (repeated identity, then unknown NPC, then unknown
     * Slider Preset) and the first problem rejects the whole batch with that one
     * diagnostic; the Slider Preset of a choice for an occupied NPC is still
     * validated even though the NPC keeps its assignments.
     *
     * @param choices caller-owned identity/Slider Preset decisions
     * @return the next aggregate, {@code this} when every chosen NPC was occupied,
     * or the first diagnostic
     */
    Result fillEmptyNpcMorphAssignments(List<NpcSliderPresetChoice> choices) {
        if (choices == null)
            return Result.rejected(npcDiagnostic(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED,
                    "Fill-empty requires explicit NPC and Slider Preset choices."));
        Set<NpcMorphAssignmentIdentity> decided = new HashSet<>();
        Project next = this;
        for (NpcSliderPresetChoice choice : choices) {
            if (!decided.add(choice.getIdentity()))
                return Result.rejected(duplicateNpcMorphAssignmentIdentity(
                        "Fill-empty contains more than one choice for the same NPC identity."));
            int index = indexOfNpcMorphAssignment(choice.getIdentity());
            if (index < 0)
                return Result.rejected(npcMorphAssignmentNotFound());
            // Occupancy is read from this aggregate: a fill never empties an NPC,
            // and the duplicate rule above means no NPC is decided twice.
            if (!npcMorphAssignments.get(index).getSliderPresetNames().isEmpty()) {
                if (indexOfSliderPreset(choice.getSliderPresetName()) < 0)
                    return Result.rejected(sliderPresetNotFound());
                continue;
            }
            Result step = next.assignSliderPreset(ReferrerKey.npcMorphAssignment(choice.getIdentity()),
                    choice.getSliderPresetName());
            if (step.isRejected())
                return step;
            next = step.getProject();
        }
        return Result.of(next);
    }

    /**
     * Assigns one Slider Preset to a referrer. The requested name is resolved to
     * the catalog's display casing before it is stored, so a referrer never holds
     * a casing the catalog does not, and a name already assigned in any casing is
     * a no-op. A missing referrer is diagnosed before an unknown Slider Preset.
     *
     * @param key              referrer to update
     * @param sliderPresetName requested Slider Preset name, optionally surrounded
     *                         by whitespace; null resolves to nothing
     * @return the next aggregate, {@code this} when the name was already assigned,
     * or a not-found diagnostic when the referrer or Slider Preset is absent
     */
    Result assignSliderPreset(ReferrerKey key, String sliderPresetName) {
        Result checked = checkReferrer(key);
        if (checked.isRejected())
            return checked;
        int index = indexOfSliderPreset(sliderPresetName);
        if (index < 0)
            return Result.rejected(sliderPresetNotFound());
        return rewriteReferrer(key, withName(sliderPresets.get(index).getName()));
    }

    /**
     * Assigns several Slider Presets to a referrer as one fold over {@link
     * #assignSliderPreset}: a missing referrer rejects first, a null list or
     * unknown name rejects the whole batch with {@code SLIDER_PRESET_NOT_FOUND},
     * and the batch is a no-op exactly when every member was already assigned.
     *
     * @param key               referrer to update
     * @param sliderPresetNames requested Slider Preset names; duplicates within the
     *                          batch are harmless
     * @return the next aggregate, {@code this} when nothing new was assigned, or
     * the first not-found diagnostic
     */
    Result assignSliderPresets(ReferrerKey key, List<String> sliderPresetNames) {
        Result checked = checkReferrer(key);
        if (checked.isRejected())
            return checked;
        if (sliderPresetNames == null)
            return Result.rejected(sliderPresetNotFound());
        Project next = this;
        for (String sliderPresetName : sliderPresetNames) {
            Result step = next.assignSliderPreset(key, sliderPresetName);
            if (step.isRejected())
                return step;
            next = step.getProject();
        }
        return Result.of(next);
    }

    /**
     * Removes one Slider Preset assignment from a referrer without regard to case.
     * An unknown or absent preset name is a no-op; a missing referrer is diagnosed.
     *
     * @param key              referrer to update
     * @param sliderPresetName assigned name, optionally surrounded by whitespace;
     *                         null matches nothing
     * @return the next aggregate, {@code this} when the name was not assigned, or a not-found diagnostic
     */
    Result unassignSliderPreset(ReferrerKey key, String sliderPresetName) {
        String normalizedName = sliderPresetName == null ? "" : sliderPresetName.trim();
        return rewriteReferrer(key, withoutName(normalizedName));
    }

    /**
     * Removes every Slider Preset assignment from a referrer.
     *
     * @param key referrer to update
     * @return the next aggregate, {@code this} when it had no assignments, or a not-found diagnostic
     */
    Result clearSliderPresetAssignments(ReferrerKey key) {
        return rewriteReferrer(key, clearedNames());
    }

    /**
     * Removes every Slider Preset assignment from several referrers as one fold
     * over {@link #clearSliderPresetAssignments(ReferrerKey)}. A repeated key is
     * harmless; any key naming no referrer rejects the whole batch.
     *
     * @param keys referrers to clear
     * @return the next aggregate, {@code this} when none had assignments, or the first not-found diagnostic
     */
    Result clearSliderPresetAssignments(List<ReferrerKey> keys) {
        Objects.requireNonNull(keys, "keys");
        Project next = this;
        for (ReferrerKey key : keys) {
            Result step = next.clearSliderPresetAssignments(key);
            if (step.isRejected())
                return step;
            next = step.getProject();
        }
        return Result.of(next);
    }

    /**
     * Builds the next aggregate by applying one name-list rewrite to the single
     * referrer a key identifies. This is the only place that branches on the
     * referrer kind, so assign, unassign, and clear behave identically for both.
     * Only the keyed collection is copied, and only when the value changed; its
     * order is by name or identity, which a rewrite never touches.
     */
    private Result rewriteReferrer(ReferrerKey key, Function<List<String>, List<String>> rewriteNames) {
        Objects.requireNonNull(key, "key");
        if (key.kind == ReferrerKey.Kind.CUSTOM_MORPH_TARGET) {
            int index = indexOfCustomMorphTarget(key.customMorphTargetName);
            if (index < 0)
                return Result.rejected(customMorphTargetNotFound());
            List<CustomMorphTargetSnapshot> targets = CUSTOM_MORPH_TARGET_REFERRER.rewriteAt(customMorphTargets,
                    index, rewriteNames);
            return Result.of(targets == customMorphTargets ? this : new Project(sliderPresets, targets,
                    npcMorphAssignments));
        }
        int index = indexOfNpcMorphAssignment(key.npcMorphAssignmentIdentity);
        if (index < 0)
            return Result.rejected(npcMorphAssignmentNotFound());
        List<NpcMorphAssignmentSnapshot> npcs = NPC_MORPH_ASSIGNMENT_REFERRER.rewriteAt(npcMorphAssignments, index,
                rewriteNames);
        return Result.of(npcs == npcMorphAssignments ? this : new Project(sliderPresets, customMorphTargets, npcs));
    }

    /**
     * Verifies that the referrer named by a key exists without changing anything,
     * reusing {@link #rewriteReferrer} so the kind branch is never duplicated.
     */
    private Result checkReferrer(ReferrerKey key) {
        return rewriteReferrer(key, names -> names);
    }

    /**
     * Builds the next aggregate from an already-canonical catalog and one
     * name-list rewrite applied to every referrer of both kinds. Referrer
     * collections are only copied when at least one of their values changes;
     * their order is by their own name or identity, which a rewrite never touches.
     */
    private Project cascade(List<SliderPresetSnapshot> presets, Function<List<String>, List<String>> rewriteNames) {
        return new Project(presets, CUSTOM_MORPH_TARGET_REFERRER.rewrite(customMorphTargets, rewriteNames),
                NPC_MORPH_ASSIGNMENT_REFERRER.rewrite(npcMorphAssignments, rewriteNames));
    }

    /**
     * Locates a Slider Preset by case-insensitive logical name after trimming.
     *
     * @return the catalog index, or -1 when absent or when name is null
     */
    private int indexOfSliderPreset(String name) {
        if (name == null)
            return -1;
        String normalizedName = name.trim();
        for (int index = 0; index < sliderPresets.size(); index++) {
            if (sliderPresets.get(index).getName().equalsIgnoreCase(normalizedName))
                return index;
        }
        return -1;
    }

    /**
     * Locates a Slider Preset for low-level replacement callers that already hold an existing preset identity.
     *
     * @throws IllegalArgumentException when no Slider Preset has that name
     */
    private int requireSliderPreset(String name) {
        int index = indexOfSliderPreset(name);
        if (index < 0)
            throw new IllegalArgumentException("No Slider Preset is named: " + name);
        return index;
    }

    /**
     * Locates a Custom Morph Target by case-insensitive logical name after trimming.
     *
     * @return the collection index, or -1 when absent or when name is null
     */
    private int indexOfCustomMorphTarget(String name) {
        if (name == null)
            return -1;
        String normalizedName = name.trim();
        for (int index = 0; index < customMorphTargets.size(); index++) {
            if (customMorphTargets.get(index).getName().equalsIgnoreCase(normalizedName))
                return index;
        }
        return -1;
    }

    /**
     * Locates an NPC Morph Assignment by its complete case-insensitive identity.
     *
     * @return the collection index, or -1 when absent or when identity is null
     */
    private int indexOfNpcMorphAssignment(NpcMorphAssignmentIdentity identity) {
        if (identity == null)
            return -1;
        for (int index = 0; index < npcMorphAssignments.size(); index++) {
            if (identity.equals(identityOf(npcMorphAssignments.get(index))))
                return index;
        }
        return -1;
    }

    /**
     * Two-state result of an operation that can violate a Project rule: either the
     * next aggregate (possibly the same instance) or exactly one diagnostic.
     */
    static final class Result {
        private final Project project;
        private final ProjectDiagnostic diagnostic;

        private Result(Project project, ProjectDiagnostic diagnostic) {
            this.project = project;
            this.diagnostic = diagnostic;
        }

        /**
         * Wraps the next aggregate, which may be the same instance on a no-op.
         */
        static Result of(Project project) {
            return new Result(Objects.requireNonNull(project, "project"), null);
        }

        /**
         * Wraps the single diagnostic explaining why the operation was refused.
         */
        static Result rejected(ProjectDiagnostic diagnostic) {
            return new Result(null, Objects.requireNonNull(diagnostic, "diagnostic"));
        }

        /**
         * @return true when the operation was refused and {@link #getDiagnostic()} applies
         */
        boolean isRejected() {
            return diagnostic != null;
        }

        /**
         * @return the next aggregate
         * @throws IllegalStateException when the operation was rejected
         */
        Project getProject() {
            if (project == null)
                throw new IllegalStateException("A rejected result carries no Project: " + diagnostic.getMessage());
            return project;
        }

        /**
         * @return the rejection diagnostic
         * @throws IllegalStateException when the operation succeeded
         */
        ProjectDiagnostic getDiagnostic() {
            if (diagnostic == null)
                throw new IllegalStateException("A successful result carries no diagnostic");
            return diagnostic;
        }
    }

    /**
     * Identifies one value that references Slider Presets by name: a Custom Morph
     * Target by its case-insensitive name, or an NPC Morph Assignment by its
     * identity. Relationship operations take a key rather than a value so they
     * are written once for both referencing kinds. Key values may be {@code null}
     * so absent or omitted targets produce the kind's {@code *_NOT_FOUND}
     * diagnostic directly from {@link Project}.
     */
    static final class ReferrerKey {
        private enum Kind {
            CUSTOM_MORPH_TARGET,
            NPC_MORPH_ASSIGNMENT
        }

        private final Kind kind;
        private final String customMorphTargetName;
        private final NpcMorphAssignmentIdentity npcMorphAssignmentIdentity;

        private ReferrerKey(Kind kind, String customMorphTargetName,
                            NpcMorphAssignmentIdentity npcMorphAssignmentIdentity) {
            this.kind = kind;
            this.customMorphTargetName = customMorphTargetName;
            this.npcMorphAssignmentIdentity = npcMorphAssignmentIdentity;
        }

        /**
         * Keys a Custom Morph Target by its logical name, compared without regard to
         * case or surrounding whitespace; {@code null} matches no target.
         *
         * @param name requested target name, or {@code null}
         * @return a Custom Morph Target referrer key
         */
        static ReferrerKey customMorphTarget(String name) {
            return new ReferrerKey(Kind.CUSTOM_MORPH_TARGET, name, null);
        }

        /**
         * Keys an NPC Morph Assignment by its complete case-insensitive identity;
         * {@code null} matches no assignment.
         *
         * @param identity requested NPC identity, or {@code null}
         * @return an NPC Morph Assignment referrer key
         */
        static ReferrerKey npcMorphAssignment(NpcMorphAssignmentIdentity identity) {
            return new ReferrerKey(Kind.NPC_MORPH_ASSIGNMENT, null, identity);
        }
    }

    /**
     * One kind of value that references Slider Presets by name, described by how
     * to read its names and how to rebuild it with new names. Rename, remove, and
     * clear cascades are written once over this and applied to both kinds, so the
     * public snapshot types need no shared interface.
     */
    private static final class Referrer<T> {
        private final Function<T, List<String>> names;
        private final BiFunction<T, List<String>, T> withNames;

        private Referrer(Function<T, List<String>> names, BiFunction<T, List<String>, T> withNames) {
            this.names = names;
            this.withNames = withNames;
        }

        /**
         * Rebuilds a value with a different name list. The result is always a new
         * instance, which is what makes a promoted NPC Morph Assignment independent
         * of the caller's source value.
         *
         * @param value value whose other fields are copied
         * @param names names the copy carries
         * @return a new value of the same kind
         */
        T copyWithNames(T value, List<String> names) {
            return withNames.apply(value, names);
        }

        /**
         * Applies a name-list rewrite to every value. A rewrite signals "unchanged"
         * by returning the very list it was given, and this method does the same
         * for the whole collection, so an unaffected collection is never copied.
         *
         * @param values       current canonical collection
         * @param rewriteNames pure rewrite of one value's names
         * @return the same list when no value changed, otherwise a new unmodifiable
         * list with unaffected values carried over by reference
         */
        List<T> rewrite(List<T> values, Function<List<String>, List<String>> rewriteNames) {
            List<T> rewritten = null;
            for (int index = 0; index < values.size(); index++) {
                T value = values.get(index);
                List<String> currentNames = names.apply(value);
                List<String> changedNames = rewriteNames.apply(currentNames);
                if (changedNames == currentNames) {
                    if (rewritten != null)
                        rewritten.add(value);
                    continue;
                }
                if (rewritten == null)
                    rewritten = new ArrayList<>(values.subList(0, index));
                rewritten.add(withNames.apply(value, changedNames));
            }
            return rewritten == null ? values : Collections.unmodifiableList(rewritten);
        }

        /**
         * Applies a name-list rewrite to the one value at an index, following the
         * same "unchanged means the same list" convention as {@link #rewrite}.
         *
         * @param values       current canonical collection
         * @param index        position of the value to rewrite
         * @param rewriteNames pure rewrite of that value's names
         * @return the same list when the value's names did not change, otherwise a
         * new unmodifiable list with every other value carried over by reference
         */
        List<T> rewriteAt(List<T> values, int index, Function<List<String>, List<String>> rewriteNames) {
            T value = values.get(index);
            List<String> currentNames = names.apply(value);
            List<String> changedNames = rewriteNames.apply(currentNames);
            if (changedNames == currentNames)
                return values;
            List<T> rewritten = new ArrayList<>(values);
            rewritten.set(index, withNames.apply(value, changedNames));
            return Collections.unmodifiableList(rewritten);
        }
    }
}
