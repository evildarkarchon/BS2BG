package com.asdasfa.jbs2bg.project;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

import javax.xml.parsers.ParserConfigurationException;

import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import com.asdasfa.jbs2bg.data.Settings;

/**
 * Serializes Project operations and atomically publishes immutable snapshots.
 *
 * <p>Project content and universal value/referential invariants are owned by the
 * {@link Project} aggregate, which the session holds as its source of truth and
 * swaps under the operation lock; edit handlers delegate to the aggregate,
 * supplying Settings-dependent slider-choice projections where required, and
 * translate the result into an outcome. Lifecycle state (file identity, dirty,
 * recovered) stays here and on the published snapshot, which {@link #publish}
 * asks the aggregate to produce from its content plus that lifecycle. "Did
 * anything change" is answered by aggregate instance identity, never by a
 * per-handler comparison.
 */
final class DefaultProjectSession implements ProjectSession {

    private static final List<ProjectDiagnostic> NO_DIAGNOSTICS = Collections.emptyList();

    private final Object operationLock = new Object();
    /**
     * Read-only view of the current Settings pair. The session never holds the store, so it cannot persist or
     * reload Settings; each operation reads this view once and passes that pinned snapshot down.
     */
    private final Supplier<Settings.Snapshot> currentSettings;
    /**
     * Published view for lock-free readers; volatile so {@link #getSnapshot()} sees
     * a complete snapshot without taking the operation lock.
     */
    private volatile ProjectSnapshot snapshot;
    /**
     * Source of truth for Project content. Read and written only under the
     * operation lock, and always swapped together with {@link #snapshot} by
     * {@link #publish}, so the two never disagree about content.
     */
    private Project project = Project.empty();
    private ProjectContentVersion contentVersion;

    /**
     * Creates one independent content-version scope and its coherent pre-lifecycle snapshot.
     *
     * @param currentSettings read-only view of the current Settings pair, read once per session operation
     * @throws NullPointerException when the view is null
     */
    DefaultProjectSession(Supplier<Settings.Snapshot> currentSettings) {
        this.currentSettings = Objects.requireNonNull(currentSettings, "currentSettings");
        contentVersion = ProjectContentVersion.initial(new Object());
        snapshot = ProjectSnapshot.noProject(contentVersion);
    }

    /**
     * Reads the current Settings view once for one session operation. Callers keep the returned snapshot for the
     * whole operation so a concurrent Workbench publication cannot mix two Settings pairs inside it.
     *
     * @return the current immutable Settings pair
     * @throws NullPointerException when the view returns null
     */
    private Settings.Snapshot pinnedSettings() {
        return Objects.requireNonNull(currentSettings.get(), "current Settings");
    }

    /**
     * Retypes one source result against the final batch snapshot while preserving
     * its classification and diagnostics.
     *
     * @param outcome       source result captured during ordered processing
     * @param finalSnapshot latest snapshot after every selected source
     * @return equivalent typed outcome carrying the final snapshot
     */
    private static ProjectOutcome outcomeAtSnapshot(ProjectOutcome outcome, ProjectSnapshot finalSnapshot) {
        switch (importOutcomeKind(outcome)) {
            case CHANGED:
                return new ChangedOutcome(finalSnapshot, outcome.getDiagnostics());
            case REJECTED:
                return new RejectedOutcome(finalSnapshot, outcome.getDiagnostics());
            case FAILED:
                return new FailedOutcome(finalSnapshot, outcome.getDiagnostics());
            case CANCELLED:
                return new CancelledOutcome(finalSnapshot, outcome.getDiagnostics());
            case UNCHANGED:
                return new UnchangedOutcome(finalSnapshot, outcome.getDiagnostics());
            default:
                throw new IllegalStateException("Unsupported import outcome kind.");
        }
    }

    /**
     * Classifies the established typed Project outcomes once for import aggregation
     * and final-snapshot rebinding.
     *
     * @param outcome typed source outcome
     * @return corresponding import aggregation kind
     */
    private static ImportOutcomeKind importOutcomeKind(ProjectOutcome outcome) {
        if (outcome instanceof ChangedOutcome)
            return ImportOutcomeKind.CHANGED;
        if (outcome instanceof RejectedOutcome)
            return ImportOutcomeKind.REJECTED;
        if (outcome instanceof FailedOutcome)
            return ImportOutcomeKind.FAILED;
        if (outcome instanceof CancelledOutcome)
            return ImportOutcomeKind.CANCELLED;
        return ImportOutcomeKind.UNCHANGED;
    }

    /**
     * Converts positive SAX coordinates to the optional source-location form.
     *
     * @param value parser coordinate, or a non-positive unknown marker
     * @return present one-based coordinate when known
     */
    private static OptionalInt optionalPositive(int value) {
        return value > 0 ? OptionalInt.of(value) : OptionalInt.empty();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public ProjectSnapshot getSnapshot() {
        return snapshot;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public ProjectOutcome newProject() {
        synchronized (operationLock) {
            // The canonical empty aggregate is one instance, so a repeated New
            // Project on a pristine untitled Project is Unchanged by identity, while
            // a Project that edits emptied again is a different (dirty) instance.
            return publish(Project.empty(), Optional.<Path>empty(), false, ProjectLifecycleStatus.UNTITLED,
                    true, NO_DIAGNOSTICS);
        }
    }

    /**
     * Re-derives every preset from the current Settings view while retaining Project lifecycle metadata exactly.
     * Settings draft and persistence ownership remains outside this session.
     *
     * @return changed or unchanged outcome preserving the current lifecycle metadata
     */
    @Override
    public ProjectOutcome refreshSettings() {
        synchronized (operationLock) {
            // One pinned generation prevents a concurrent Settings publication from
            // mixing Standard/UUNP membership or endpoints across Project presets.
            Settings.Snapshot settings = pinnedSettings();
            Project refreshed = project;
            for (SliderPresetSnapshot preset : project.getSliderPresets()) {
                SliderPresetSnapshot rebuilt = new SliderPresetSnapshot(preset.getName(), preset.isUunp(),
                        SliderChoiceDefaults.rebuildForMode(preset.getSliderChoices(), preset.isUunp(), settings));
                refreshed = refreshed.replaceSliderPreset(preset.getName(), rebuilt);
            }
            boolean changed = refreshed != project;
            return publish(refreshed, snapshot.getFileIdentity(), snapshot.isDirty(), snapshot.getLifecycleStatus(),
                    changed, NO_DIAGNOSTICS);
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public ProjectOutcome open(Path source, ProjectOperationContext context) {
        Objects.requireNonNull(source, "source");
        ProjectOperationContext operation = Objects.requireNonNull(context, "context");
        // Capture from the volatile snapshot before detached parsing so context-free
        // callers cannot publish over content committed while document I/O was running.
        ProjectContentVersion capturedBasis = snapshot.getContentVersion();
        ProjectJacksonAdapter.Candidate candidate;
        try {
            candidate = ProjectJacksonAdapter.read(source, pinnedSettings(), operation);
            operation.checkCancellation();
        } catch (CancellationException exception) {
            return new CancelledOutcome(snapshot);
        } catch (ProjectJacksonAdapter.ProjectFormatException exception) {
            return projectFormatFailure(source, exception);
        } catch (RuntimeException exception) {
            // Known document failures are handled above; this boundary keeps an
            // unexpected adapter failure from escaping after callers entrusted state to Open.
            return failedOpen(ProjectDiagnosticCodes.PROJECT_OPEN_FAILED, source,
                    "The Project could not be opened: " + exception.getMessage());
        }

        synchronized (operationLock) {
            try {
                operation.checkCancellation();
                if (!operation.beginCommit("Publishing Project"))
                    return new CancelledOutcome(snapshot);
                // The caller context runs first so Workbench contexts retain their
                // more specific stale/source classification before this session-owned fallback.
                if (!capturedBasis.equals(contentVersion))
                    return new CancelledOutcome(snapshot);
                return publish(candidate.project(), Optional.of(candidate.source()), candidate.isRecovered(),
                        candidate.lifecycleStatus(), true, candidate.diagnostics());
            } catch (CancellationException exception) {
                return new CancelledOutcome(snapshot);
            }
        }
    }

    /**
     * Translates an owned adapter failure while preserving the currently published session snapshot.
     *
     * @param source    requested Project source or destination
     * @param exception codec-free failure with stable source diagnostics
     * @return adapter I/O failure or format rejection carrying the unchanged snapshot
     */
    private ProjectOutcome projectFormatFailure(Path source,
                                                ProjectJacksonAdapter.ProjectFormatException exception) {
        OptionalInt line = exception.line() > 0 ? OptionalInt.of(exception.line()) : OptionalInt.empty();
        OptionalInt column = exception.column() > 0 ? OptionalInt.of(exception.column()) : OptionalInt.empty();
        SourceLocation location = new SourceLocation(Optional.of(source.toAbsolutePath().normalize()),
                Optional.of(exception.path()), line, column);
        ProjectDiagnostic diagnostic = new ProjectDiagnostic(exception.code(), DiagnosticSeverity.ERROR,
                location, exception.getMessage());
        List<ProjectDiagnostic> diagnostics = Collections.singletonList(diagnostic);
        return ProjectDiagnosticCodes.PROJECT_FILE_READ_FAILED.equals(exception.code())
                ? new FailedOutcome(snapshot, diagnostics)
                : new RejectedOutcome(snapshot, diagnostics);
    }

    /**
     * Builds a failed open outcome without replacing the currently published
     * Project snapshot.
     *
     * @param code    stable diagnostic code
     * @param source  requested source file
     * @param message human-readable failure message
     * @return failure carrying the unchanged snapshot
     */
    private FailedOutcome failedOpen(String code, Path source, String message) {
        return failedOperation(code, Optional.of(source), "/", message);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public ProjectOutcome save(ProjectOperationContext context) {
        ProjectOperationContext operation = Objects.requireNonNull(context, "context");
        synchronized (operationLock) {
            if (snapshot.getLifecycleStatus() == ProjectLifecycleStatus.NO_PROJECT)
                return rejectedActiveProjectRequired();
            if (snapshot.getFileIdentity().isPresent())
                return persist(snapshot.getFileIdentity().get(), operation);
            SourceLocation location = new SourceLocation(Optional.empty(), Optional.of("project-file"),
                    OptionalInt.empty(), OptionalInt.empty());
            return rejected(ProjectDiagnosticCodes.FILE_IDENTITY_REQUIRED, location,
                    "The Project has no file identity; choose a target before saving.");
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public ProjectOutcome saveAs(Path target, ProjectOperationContext context) {
        Objects.requireNonNull(target, "target");
        ProjectOperationContext operation = Objects.requireNonNull(context, "context");
        synchronized (operationLock) {
            if (snapshot.getLifecycleStatus() == ProjectLifecycleStatus.NO_PROJECT)
                return rejectedActiveProjectRequired();
            return persist(target, operation);
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public SliderPresetImportOutcome importSliderPresets(List<Path> sources, ProjectOperationContext context) {
        List<Path> selectedSources = ImmutableValues.copyOf(sources, "sources");
        ProjectOperationContext operation = Objects.requireNonNull(context, "context");
        synchronized (operationLock) {
            if (snapshot.getLifecycleStatus() == ProjectLifecycleStatus.NO_PROJECT) {
                List<ProjectOutcome> rejectedSources = new ArrayList<>();
                for (int index = 0; index < selectedSources.size(); index++)
                    rejectedSources.add(rejectedActiveProjectRequired());
                return new SliderPresetImportOutcome(rejectedActiveProjectRequired(), rejectedSources);
            }

            Project before = project;
            // One pinned generation keeps every selected source's synthesized defaults consistent.
            Settings.Snapshot settings = pinnedSettings();
            List<ProjectOutcome> sourceOutcomes = new ArrayList<>();
            List<ProjectDiagnostic> diagnostics = new ArrayList<>();
            boolean rejected = false;
            boolean failed = false;
            boolean cancelled = false;
            for (int index = 0; index < selectedSources.size(); index++) {
                Path source = selectedSources.get(index);
                try {
                    operation.checkCancellation();
                    operation.report(ProjectOperationProgress.determinate("Importing Slider Preset sources",
                            index, selectedSources.size()));
                    operation.checkCancellation();
                } catch (CancellationException exception) {
                    cancelled = true;
                    while (sourceOutcomes.size() < selectedSources.size())
                        sourceOutcomes.add(new CancelledOutcome(snapshot));
                    break;
                }
                ProjectOutcome sourceOutcome = importSliderPresetSource(source, settings, operation);
                sourceOutcomes.add(sourceOutcome);
                diagnostics.addAll(sourceOutcome.getDiagnostics());
                ImportOutcomeKind outcomeKind = importOutcomeKind(sourceOutcome);
                rejected |= outcomeKind == ImportOutcomeKind.REJECTED;
                failed |= outcomeKind == ImportOutcomeKind.FAILED;
                if (outcomeKind == ImportOutcomeKind.CANCELLED) {
                    cancelled = true;
                    while (sourceOutcomes.size() < selectedSources.size())
                        sourceOutcomes.add(new CancelledOutcome(snapshot));
                    break;
                }
            }

            List<ProjectOutcome> finalSourceOutcomes = new ArrayList<>();
            for (ProjectOutcome sourceOutcome : sourceOutcomes)
                finalSourceOutcomes.add(outcomeAtSnapshot(sourceOutcome, snapshot));

            ProjectOutcome projectOutcome;
            // A published source must make the batch Changed so dirty handling stays
            // truthful; each source publishes through the aggregate, so the batch
            // changed exactly when the aggregate is no longer the instance it started
            // from. Without a change, rejection distinguishes invalid content from a
            // batch made solely of environmental failures; exact kinds remain per file.
            if (cancelled)
                projectOutcome = new CancelledOutcome(snapshot, diagnostics);
            else if (project != before)
                projectOutcome = new ChangedOutcome(snapshot, diagnostics);
            else if (rejected)
                projectOutcome = new RejectedOutcome(snapshot, diagnostics);
            else if (failed)
                projectOutcome = new FailedOutcome(snapshot, diagnostics);
            else
                projectOutcome = new UnchangedOutcome(snapshot, diagnostics);
            return new SliderPresetImportOutcome(projectOutcome, finalSourceOutcomes);
        }
    }

    /**
     * Parses and commits one source without allowing its failure to escape or
     * discard state committed by another selected file.
     *
     * @param source selected BodySlide XML source
     * @return one typed source outcome at the latest coherent snapshot
     */
    private ProjectOutcome importSliderPresetSource(Path source, Settings.Snapshot settings,
                                                    ProjectOperationContext context) {
        Path normalizedSource;
        try {
            normalizedSource = source.toAbsolutePath().normalize();
        } catch (RuntimeException exception) {
            // An unresolvable path cannot safely be sent to the filesystem parser.
            return failedOperation(ProjectDiagnosticCodes.SLIDER_PRESET_XML_IMPORT_FAILED,
                    Optional.of(source), "/",
                    "The BodySlide XML source could not be resolved: " + exception.getMessage());
        }
        try {
            context.checkCancellation();
            List<BodySlidePresetFileParser.ParsedPreset> imported = BodySlidePresetFileParser.parse(
                    normalizedSource, settings, context);
            context.checkCancellation();
            return upsertImportedSliderPresets(imported, normalizedSource);
        } catch (CancellationException exception) {
            return new CancelledOutcome(snapshot);
        } catch (SAXParseException exception) {
            return rejectedMalformedXml(normalizedSource, exception,
                    optionalPositive(exception.getLineNumber()), optionalPositive(exception.getColumnNumber()));
        } catch (SAXException exception) {
            return rejectedMalformedXml(normalizedSource, exception, OptionalInt.empty(), OptionalInt.empty());
        } catch (BodySlidePresetFileParser.InvalidBodySlidePresetException exception) {
            SourceLocation location = new SourceLocation(Optional.of(normalizedSource),
                    Optional.of(exception.getElement()), OptionalInt.empty(), OptionalInt.empty());
            return rejected(exception.getCode(), location, exception.getMessage());
        } catch (IOException exception) {
            return failedOperation(ProjectDiagnosticCodes.SLIDER_PRESET_XML_READ_FAILED,
                    Optional.of(normalizedSource), "/",
                    "The BodySlide XML source could not be read: " + exception.getMessage());
        } catch (ParserConfigurationException exception) {
            return failedOperation(ProjectDiagnosticCodes.SLIDER_PRESET_XML_IMPORT_FAILED,
                    Optional.of(normalizedSource), "/",
                    "Secure BodySlide XML parsing is unavailable: " + exception.getMessage());
        } catch (RuntimeException exception) {
            // Keep an unexpected parser/provider failure scoped to this source so the
            // batch can report it without losing earlier independent commits.
            return failedOperation(ProjectDiagnosticCodes.SLIDER_PRESET_XML_IMPORT_FAILED,
                    Optional.of(normalizedSource), "/",
                    "The BodySlide XML source could not be imported: " + exception.getMessage());
        }
    }

    /**
     * Builds one malformed-XML rejection with optional parser coordinates.
     *
     * @param source    normalized XML source
     * @param exception parser failure
     * @param line      optional one-based line
     * @param column    optional one-based column
     * @return structured rejection carrying the current coherent snapshot
     */
    private RejectedOutcome rejectedMalformedXml(Path source, SAXException exception, OptionalInt line,
                                                 OptionalInt column) {
        SourceLocation location = new SourceLocation(Optional.of(source), Optional.of("/"), line, column);
        return rejected(ProjectDiagnosticCodes.SLIDER_PRESET_XML_MALFORMED, location,
                "The BodySlide source contains malformed XML: " + exception.getMessage());
    }

    /**
     * Upserts every detached preset from one valid source and publishes at most
     * one dirty snapshot. Existing display identity and relationships are retained
     * by the aggregate's upsert; a name rule violation rejects the whole source at
     * its XML location before anything is published.
     *
     * @param imported complete detached source payload with XML name locations
     * @param source   normalized XML source for validation diagnostics
     * @return changed, unchanged, or rejected source outcome
     */
    private ProjectOutcome upsertImportedSliderPresets(List<BodySlidePresetFileParser.ParsedPreset> imported,
                                                       Path source) {
        Project upserted = project;
        for (BodySlidePresetFileParser.ParsedPreset parsedPreset : imported) {
            SliderPresetSnapshot candidate = parsedPreset.getPreset();
            ProjectValueRules.Problem nameProblem = ProjectValueRules.validateSliderPresetName(candidate.getName())
                    .orElse(null);
            if (nameProblem != null) {
                SourceLocation location = new SourceLocation(Optional.of(source),
                        Optional.of(parsedPreset.getNameElement()), OptionalInt.empty(), OptionalInt.empty());
                return rejected(nameProblem.code(), location, nameProblem.message());
            }
            upserted = upserted.upsertSliderPreset(candidate);
        }
        return outcome(upserted);
    }

    /**
     * Persists the pinned Project snapshot and publishes its clean file identity
     * only after the completed replacement succeeds. Content is untouched, so the
     * save is Unchanged exactly when the Project was already clean at that identity.
     *
     * @param target  requested Project destination
     * @param context operation context retained through serialization and replacement
     * @return changed, unchanged, rejected, cancelled, or failed outcome at the operation boundary
     */
    private ProjectOutcome persist(Path target, ProjectOperationContext context) {
        Path normalizedTarget;
        try {
            normalizedTarget = target.toAbsolutePath().normalize();
        } catch (RuntimeException exception) {
            // A path that cannot be normalized also cannot safely identify a filesystem source.
            return failedOperation(ProjectDiagnosticCodes.PROJECT_SAVE_FAILED, Optional.<Path>empty(),
                    "project-file", "The Project target could not be resolved: " + exception.getMessage());
        }
        try {
            ProjectFileWriter.write(snapshot, normalizedTarget, context);
        } catch (CancellationException exception) {
            return new CancelledOutcome(snapshot);
        } catch (ProjectJacksonAdapter.ProjectFormatException exception) {
            return saveFormatFailure(normalizedTarget, exception);
        } catch (IOException exception) {
            return failedOperation(ProjectDiagnosticCodes.PROJECT_FILE_WRITE_FAILED, Optional.of(normalizedTarget),
                    "/", "The Project file could not be written: " + exception.getMessage());
        } catch (RuntimeException exception) {
            // Filesystem providers may surface environmental failures as unchecked exceptions.
            return failedOperation(ProjectDiagnosticCodes.PROJECT_SAVE_FAILED, Optional.of(normalizedTarget), "/",
                    "The Project could not be saved: " + exception.getMessage());
        }

        return publish(project, Optional.of(normalizedTarget), false, ProjectLifecycleStatus.FILE_BACKED,
                false, NO_DIAGNOSTICS);
    }

    /**
     * Translates writer-side adapter failures without widening unexpected serialization failures into rejections.
     * Only the user-correctable resource limit retains its owned code and Project path.
     *
     * @param normalizedTarget normalized requested Project destination
     * @param exception        codec-free writer failure
     * @return resource-limit rejection or generic failed-Save outcome carrying the unchanged snapshot
     */
    private ProjectOutcome saveFormatFailure(Path normalizedTarget,
                                             ProjectJacksonAdapter.ProjectFormatException exception) {
        if (ProjectDiagnosticCodes.PROJECT_JSON_RESOURCE_LIMIT.equals(exception.code()))
            return projectFormatFailure(normalizedTarget, exception);
        return failedOperation(ProjectDiagnosticCodes.PROJECT_SAVE_FAILED, Optional.of(normalizedTarget), "/",
                "The Project could not be saved: " + exception.getMessage());
    }

    /**
     * Reports an operation failure without replacing or partially updating the
     * currently published Project snapshot.
     *
     * @param code    stable diagnostic code
     * @param path    requested filesystem source, or empty when no identity is available
     * @param element stable logical location within the operation
     * @param message human-readable failure message
     * @return failed outcome carrying the unchanged snapshot
     * @throws NullPointerException when an argument is null
     */
    private FailedOutcome failedOperation(String code, Optional<Path> path, String element, String message) {
        SourceLocation location = new SourceLocation(path, Optional.of(element), OptionalInt.empty(),
                OptionalInt.empty());
        ProjectDiagnostic diagnostic = new ProjectDiagnostic(code, DiagnosticSeverity.ERROR, location, message);
        return new FailedOutcome(snapshot, Collections.singletonList(diagnostic));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public ProjectOutcome apply(ProjectEdit edit) {
        Objects.requireNonNull(edit, "edit");
        synchronized (operationLock) {
            if ((edit instanceof SliderPresetEdits.SliderPresetEdit
                    || edit instanceof CustomMorphTargetEdits.CustomMorphTargetEdit
                    || edit instanceof NpcMorphAssignmentEdits.NpcMorphAssignmentEdit)
                    && snapshot.getLifecycleStatus() == ProjectLifecycleStatus.NO_PROJECT)
                return rejectedActiveProjectRequired();
            if (edit instanceof NpcMorphAssignmentEdits.Create authoredNpc)
                return outcome(project.createNpcMorphAssignment(authoredNpc.getDisplayName(),
                        authoredNpc.getPluginName(), authoredNpc.getEditorId(), authoredNpc.getRace(),
                        authoredNpc.getFormId()));
            if (edit instanceof NpcMorphAssignmentEdits.AddNpc npc)
                return outcome(project.addNpcMorphAssignment(npc.getSource()));
            if (edit instanceof NpcMorphAssignmentEdits.AddNpcs npcs)
                return outcome(project.addNpcMorphAssignments(npcs.getSources()));
            if (edit instanceof NpcMorphAssignmentEdits.AddSliderPreset preset)
                return outcome(project.assignSliderPreset(
                        Project.ReferrerKey.npcMorphAssignment(preset.getIdentity()), preset.getSliderPresetName()));
            if (edit instanceof NpcMorphAssignmentEdits.AddSliderPresets presets)
                return outcome(project.assignSliderPresets(
                        Project.ReferrerKey.npcMorphAssignment(presets.getIdentity()),
                        presets.getSliderPresetNames()));
            if (edit instanceof NpcMorphAssignmentEdits.RemoveSliderPreset preset)
                return outcome(project.unassignSliderPreset(
                        Project.ReferrerKey.npcMorphAssignment(preset.getIdentity()), preset.getSliderPresetName()));
            if (edit instanceof NpcMorphAssignmentEdits.ClearSliderPresets presets)
                return outcome(project.clearSliderPresetAssignments(
                        Project.ReferrerKey.npcMorphAssignment(presets.getIdentity())));
            if (edit instanceof NpcMorphAssignmentEdits.ClearSliderPresetsForNpcs npcs)
                return outcome(project.clearNpcSliderPresetAssignments(npcs.getIdentities()));
            if (edit instanceof NpcMorphAssignmentEdits.RemoveNpc npc)
                return outcome(project.removeNpcMorphAssignment(npc.getIdentity()));
            if (edit instanceof NpcMorphAssignmentEdits.RemoveNpcs npcs)
                return outcome(project.removeNpcMorphAssignments(npcs.getIdentities()));
            if (edit instanceof NpcMorphAssignmentEdits.ClearNpcs)
                return outcome(project.clearNpcMorphAssignments());
            if (edit instanceof NpcMorphAssignmentEdits.FillEmpty empty)
                return outcome(project.fillEmptyNpcMorphAssignments(empty.getChoices()));
            if (edit instanceof CustomMorphTargetEdits.Create create)
                return outcome(project.createCustomMorphTarget(create.getName(), create.getSliderPresetNames()));
            if (edit instanceof CustomMorphTargetEdits.AddSliderPreset preset)
                return outcome(project.assignSliderPreset(
                        Project.ReferrerKey.customMorphTarget(preset.getTargetName()), preset.getSliderPresetName()));
            if (edit instanceof CustomMorphTargetEdits.AddSliderPresets presets)
                return outcome(project.assignSliderPresets(
                        Project.ReferrerKey.customMorphTarget(presets.getTargetName()),
                        presets.getSliderPresetNames()));
            if (edit instanceof CustomMorphTargetEdits.RemoveSliderPreset preset)
                return outcome(project.unassignSliderPreset(
                        Project.ReferrerKey.customMorphTarget(preset.getTargetName()), preset.getSliderPresetName()));
            if (edit instanceof CustomMorphTargetEdits.ClearSliderPresets presets)
                return outcome(project.clearSliderPresetAssignments(
                        Project.ReferrerKey.customMorphTarget(presets.getTargetName())));
            if (edit instanceof CustomMorphTargetEdits.Delete delete)
                return outcome(project.removeCustomMorphTarget(delete.getName()));
            if (edit instanceof CustomMorphTargetEdits.DeleteAll all)
                return outcome(project.removeCustomMorphTargets(all.getNames()));
            if (edit instanceof CustomMorphTargetEdits.Clear)
                return outcome(project.clearCustomMorphTargets());
            if (edit instanceof SliderPresetEdits.Create create)
                return createSliderPreset(create);
            if (edit instanceof SliderPresetEdits.Duplicate duplicate)
                return outcome(project.duplicateSliderPreset(duplicate.getSourceName(), duplicate.getDuplicateName()));
            if (edit instanceof SliderPresetEdits.Update update)
                return updateSliderPreset(update);
            if (edit instanceof SliderPresetEdits.Rename rename)
                return outcome(project.renameSliderPreset(rename.getCurrentName(), rename.getNewName()));
            if (edit instanceof SliderPresetEdits.Delete delete)
                return outcome(project.removeSliderPreset(delete.getName()));
            if (edit instanceof SliderPresetEdits.DeleteAll all)
                return outcome(project.removeSliderPresets(all.getNames()));
            if (edit instanceof SliderPresetEdits.Clear)
                return outcome(project.clearSliderPresets());
            if (edit instanceof SliderPresetEdits.SetUunp uunp)
                return setSliderPresetUunp(uunp);
            if (edit instanceof SliderPresetEdits.SetSliderChoice choice)
                return setSliderChoice(choice);
            SourceLocation location = new SourceLocation(Optional.empty(), Optional.of("project-edit"),
                    OptionalInt.empty(), OptionalInt.empty());
            return rejected(ProjectDiagnosticCodes.EDIT_UNSUPPORTED, location,
                    "The Project edit request type is not supported.");
        }
    }

    /** {@inheritDoc} */
    @Override
    public NpcPromotionOutcome promoteNpcs(List<NpcMorphAssignmentSnapshot> sources) {
        List<NpcMorphAssignmentSnapshot> selected = ImmutableValues.copyOf(sources, "sources");
        synchronized (operationLock) {
            if (snapshot.getLifecycleStatus() == ProjectLifecycleStatus.NO_PROJECT) {
                RejectedOutcome rejection = rejectedActiveProjectRequired();
                return new NpcPromotionOutcome(rejection, Collections.nCopies(selected.size(), rejection));
            }

            Project.NpcPromotion promotion = project.promoteNpcMorphAssignments(selected);
            List<ProjectDiagnostic> diagnostics = new ArrayList<>();
            for (Optional<ProjectDiagnostic> diagnostic : promotion.diagnostics())
                diagnostic.ifPresent(diagnostics::add);

            boolean changed = promotion.project() != project;
            ProjectOutcome aggregate = publish(promotion.project(), snapshot.getFileIdentity(),
                    snapshot.isDirty() || changed, snapshot.getLifecycleStatus(), changed, diagnostics);
            if (!changed && !diagnostics.isEmpty())
                aggregate = new RejectedOutcome(snapshot, diagnostics);
            List<ProjectOutcome> rowOutcomes = new ArrayList<>(selected.size());
            for (Optional<ProjectDiagnostic> diagnostic : promotion.diagnostics()) {
                rowOutcomes.add(diagnostic.isEmpty() ? new ChangedOutcome(snapshot)
                        : new RejectedOutcome(snapshot, Collections.singletonList(diagnostic.orElseThrow())));
            }
            return new NpcPromotionOutcome(aggregate, rowOutcomes);
        }
    }

    /**
     * Rejects a known edit until a lifecycle operation establishes active state.
     *
     * @return a structured rejection carrying the pre-lifecycle snapshot
     */
    private RejectedOutcome rejectedActiveProjectRequired() {
        SourceLocation location = new SourceLocation(Optional.empty(), Optional.of("project"), OptionalInt.empty(),
                OptionalInt.empty());
        return rejected(ProjectDiagnosticCodes.ACTIVE_PROJECT_REQUIRED, location,
                "Create or open a Project before applying edits.");
    }

    /**
     * Creates a non-UUNP Slider Preset seeded with the standard mode's synthesized
     * defaults so generated output matches a save/reopen cycle.
     */
    private ProjectOutcome createSliderPreset(SliderPresetEdits.Create edit) {
        return outcome(project.createSliderPreset(edit.getName(),
                () -> SliderChoiceDefaults.rebuildForMode(Collections.<SliderChoiceSnapshot>emptyList(), false,
                        pinnedSettings())));
    }

    /**
     * Delegates full-update validation to {@link Project} while supplying the
     * Settings-dependent choice projection (rebuilding defaults on UUNP flips or
     * re-deriving effective endpoints on same-mode replacements).
     */
    private ProjectOutcome updateSliderPreset(SliderPresetEdits.Update edit) {
        return outcome(project.updateSliderPreset(edit.getCurrentName(), edit.getReplacement(),
                (current, replacement) -> {
                    List<SliderChoiceSnapshot> canonicalChoices = SliderChoiceDefaults.sortedByName(
                            replacement.getSliderChoices());
                    Settings.Snapshot settings = pinnedSettings();
                    if (current.isUunp() != replacement.isUunp())
                        return SliderChoiceDefaults.rebuildForMode(canonicalChoices, replacement.isUunp(), settings);
                    return SliderChoiceDefaults.resolveEffective(canonicalChoices, replacement.isUunp(), settings);
                }));
    }

    /**
     * Delegates UUNP mode changes to {@link Project} while supplying the
     * Settings-dependent default rebuild projection.
     */
    private ProjectOutcome setSliderPresetUunp(SliderPresetEdits.SetUunp edit) {
        return outcome(project.setSliderPresetUunp(edit.getName(), edit.isUunp(),
                current -> SliderChoiceDefaults.rebuildForMode(current.getSliderChoices(), edit.isUunp(),
                        pinnedSettings())));
    }

    /**
     * Delegates single-choice validation to {@link Project} while supplying the
     * Settings-dependent effective-endpoint resolution and upsert projection.
     */
    private ProjectOutcome setSliderChoice(SliderPresetEdits.SetSliderChoice edit) {
        return outcome(project.setSliderChoice(edit.getPresetName(), edit.getChoice(),
                (current, choice) -> {
                    SliderChoiceSnapshot resolved = SliderChoiceDefaults.resolveEffective(choice, current.isUunp(),
                            pinnedSettings());
                    return SliderChoiceDefaults.withChoice(current.getSliderChoices(), resolved);
                }));
    }

    /**
     * Translates a rule-checked aggregate result into the session outcome.
     *
     * @param result next aggregate or its single rejection diagnostic
     * @return rejected, unchanged, or changed outcome at the pinned snapshot
     */
    private ProjectOutcome outcome(Project.Result result) {
        return result.isRejected() ? rejected(result) : outcome(result.getProject());
    }

    /**
     * Translates an edit's aggregate transition into the session outcome. Content
     * is an edit's only observable, so the file identity and lifecycle status are
     * kept and the Project is marked dirty only when the aggregate actually moved;
     * handing back the current instance therefore never dirties a clean Project.
     *
     * @param next aggregate the handler ended with
     * @return unchanged or changed outcome
     */
    private ProjectOutcome outcome(Project next) {
        boolean dirty = snapshot.isDirty() || next != project;
        return publish(next, snapshot.getFileIdentity(), dirty, snapshot.getLifecycleStatus(), next != project,
                NO_DIAGNOSTICS);
    }

    /**
     * The single publish step: the only place a Project transition becomes
     * visible. It is Unchanged when the next aggregate is the current instance and
     * the requested lifecycle is the one already published, so no caller compares
     * content itself; otherwise the aggregate produces the snapshot from its
     * content plus the requested lifecycle, and the aggregate and snapshot are
     * swapped together. Must be called under the operation lock.
     *
     * @param next            aggregate to publish, possibly the current instance
     * @param fileIdentity    adopted Project path, or empty for an untitled Project
     * @param dirty           whether the published Project has unsaved changes
     * @param lifecycleStatus stable lifecycle classification to publish
     * @param diagnostics     diagnostics the outcome carries either way
     * @return unchanged or changed outcome at the published snapshot
     * @throws IllegalArgumentException when the lifecycle contradicts itself or the
     *                                  content (see {@link ProjectSnapshot}); nothing is swapped when it does
     */
    private ProjectOutcome publish(Project next, Optional<Path> fileIdentity, boolean dirty,
                                   ProjectLifecycleStatus lifecycleStatus, boolean changesContent,
                                   List<ProjectDiagnostic> diagnostics) {
        boolean sameContent = next == project;
        boolean sameLifecycle = fileIdentity.equals(snapshot.getFileIdentity()) && dirty == snapshot.isDirty()
                && lifecycleStatus == snapshot.getLifecycleStatus();
        if (sameContent && sameLifecycle)
            return new UnchangedOutcome(snapshot, diagnostics);
        ProjectContentVersion publishedVersion = changesContent ? contentVersion.next() : contentVersion;
        ProjectSnapshot published = next.toSnapshot(fileIdentity, dirty, lifecycleStatus, publishedVersion);
        project = next;
        contentVersion = publishedVersion;
        snapshot = published;
        return new ChangedOutcome(published, diagnostics);
    }

    /**
     * Wraps an aggregate rejection while the operation lock pins the snapshot.
     *
     * @param result rejected aggregate result
     * @return a rejection carrying the pinned snapshot and the aggregate's diagnostic
     */
    private RejectedOutcome rejected(Project.Result result) {
        return new RejectedOutcome(snapshot, Collections.singletonList(result.getDiagnostic()));
    }

    /**
     * Builds a validation rejection while the operation lock pins the snapshot used
     * by both the outcome and concurrent callers.
     *
     * @param code     stable diagnostic code
     * @param location structured source location
     * @param message  human-readable diagnostic message
     * @return a rejection carrying the pinned snapshot
     */
    private RejectedOutcome rejected(String code, SourceLocation location, String message) {
        ProjectDiagnostic diagnostic = new ProjectDiagnostic(code, DiagnosticSeverity.ERROR, location, message);
        return new RejectedOutcome(snapshot, Collections.singletonList(diagnostic));
    }

    /**
     * Internal classification for the four public typed Project outcomes.
     */
    private enum ImportOutcomeKind {
        CHANGED,
        UNCHANGED,
        REJECTED,
        FAILED,
        CANCELLED
    }
}
