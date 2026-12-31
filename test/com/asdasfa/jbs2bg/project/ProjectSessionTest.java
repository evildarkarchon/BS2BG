package com.asdasfa.jbs2bg.project;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import com.asdasfa.jbs2bg.data.Settings;

import static com.asdasfa.jbs2bg.data.SettingsTestSupport.emptySettings;
import static org.junit.jupiter.api.Assertions.*;

class ProjectSessionTest {

    private static void assertOutcomeMethod(String name, Class<?>... parameterTypes) throws Exception {
        assertEquals(ProjectOutcome.class, ProjectSession.class.getMethod(name, parameterTypes).getReturnType());
    }

    /**
     * Verifies one ProjectSnapshot collection getter's immutable generic element contract.
     *
     * @param getterName        public ProjectSnapshot collection getter
     * @param snapshotType      required immutable element type
     * @param expectedAccessors complete public API allowed on the immutable value
     * @throws Exception when the getter is absent or its reflective signature cannot be inspected
     */
    private static void assertImmutableSnapshotGetter(String getterName, Class<?> snapshotType,
                                                      String... expectedAccessors) throws Exception {
        Method getter = ProjectSnapshot.class.getMethod(getterName);
        assertEquals(List.class, getter.getReturnType());
        ParameterizedType returnType = (ParameterizedType) getter.getGenericReturnType();
        assertEquals(snapshotType, returnType.getActualTypeArguments()[0]);

        List<String> publicApi = new ArrayList<>();
        for (Method method : snapshotType.getDeclaredMethods()) {
            if (Modifier.isPublic(method.getModifiers()))
                publicApi.add(method.getName());
        }
        Collections.sort(publicApi);
        assertEquals(Arrays.asList(expectedAccessors), publicApi);
    }

    /**
     * Recursively rejects forbidden raw, array, and generic contract types.
     */
    private static void assertExternalType(Type type) {
        if (type instanceof Class<?> rawType) {
            if (rawType.isArray()) {
                assertExternalType(rawType.getComponentType());
                return;
            }
            assertFalse(rawType.getName().startsWith("javafx."),
                    "JavaFX leaked through ProjectSession: " + rawType);
            // The immutable Settings.Snapshot is the session's one permitted data type: it reads Settings only
            // through a read-only snapshot view, so the Settings store itself must still never appear.
            if (rawType == Settings.Snapshot.class)
                return;
            assertFalse(rawType.getName().startsWith("com.asdasfa.jbs2bg.data."),
                    "Legacy mutable Project type leaked through ProjectSession: " + rawType);
            return;
        }
        if (type instanceof ParameterizedType parameterized) {
            assertExternalType(parameterized.getRawType());
            for (Type argument : parameterized.getActualTypeArguments())
                assertExternalType(argument);
            return;
        }
        if (type instanceof GenericArrayType arrayType) {
            assertExternalType(arrayType.getGenericComponentType());
            return;
        }
        if (type instanceof WildcardType wildcard) {
            for (Type bound : wildcard.getLowerBounds())
                assertExternalType(bound);
            for (Type bound : wildcard.getUpperBounds())
                assertExternalType(bound);
            return;
        }
        if (type instanceof TypeVariable<?> variable) {
            for (Type bound : variable.getBounds()) {
                if (bound != variable)
                    assertExternalType(bound);
            }
        }
    }

    /**
     * Scans compiled implementation references so a JavaFX local/helper dependency
     * cannot evade signature-only reflection checks.
     */
    private static void assertClassDoesNotReferenceJavaFx(Class<?> implementation) throws IOException {
        String resourceName = implementation.getSimpleName() + ".class";
        try (InputStream input = implementation.getResourceAsStream(resourceName)) {
            assertNotNull(input, "Missing implementation bytecode resource: " + resourceName);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = input.read(buffer)) >= 0)
                bytes.write(buffer, 0, read);
            String constantPool = new String(bytes.toByteArray(), StandardCharsets.ISO_8859_1);
            assertFalse(constantPool.contains("javafx/"),
                    "JavaFX leaked into ProjectSession implementation bytecode");
        }
    }

    private static void assertCompleteNewProject(ProjectSnapshot snapshot) {
        assertTrue(snapshot.getSliderPresets().isEmpty());
        assertTrue(snapshot.getCustomMorphTargets().isEmpty());
        assertTrue(snapshot.getNpcMorphAssignments().isEmpty());
        assertFalse(snapshot.getFileIdentity().isPresent());
        assertFalse(snapshot.isDirty());
        assertEquals(ProjectLifecycleStatus.UNTITLED, snapshot.getLifecycleStatus());
    }

    /**
     * Asserts that both relationship collections agree with the one published preset name.
     */
    private static void assertWholeRelationshipCascade(ProjectSnapshot snapshot) {
        assertEquals(1, snapshot.getSliderPresets().size());
        assertEquals(1, snapshot.getCustomMorphTargets().size());
        assertEquals(1, snapshot.getNpcMorphAssignments().size());
        String presetName = snapshot.getSliderPresets().getFirst().getName();
        assertTrue(presetName.equals("Alpha") || presetName.equals("Beta"));
        assertEquals(Collections.singletonList(presetName),
                snapshot.getCustomMorphTargets().getFirst().getSliderPresetNames());
        assertEquals(Collections.singletonList(presetName),
                snapshot.getNpcMorphAssignments().getFirst().getSliderPresetNames());
    }

    /**
     * Extracts the ordered Slider Preset names exposed by a session snapshot.
     *
     * @param snapshot immutable Project state to inspect
     * @return names in snapshot order
     */
    private static List<String> sliderPresetNames(ProjectSnapshot snapshot) {
        List<String> names = new ArrayList<>();
        for (SliderPresetSnapshot preset : snapshot.getSliderPresets())
            names.add(preset.getName());
        return names;
    }

    /**
     * Extracts the ordered slider-choice names exposed by a Slider Preset.
     *
     * @param preset immutable Slider Preset value to inspect
     * @return choice names in snapshot order
     */
    private static List<String> sliderChoiceNames(SliderPresetSnapshot preset) {
        List<String> names = new ArrayList<>();
        for (SliderChoiceSnapshot choice : preset.getSliderChoices())
            names.add(choice.getName());
        return names;
    }

    /**
     * Extracts the ordered Custom Morph Target names exposed by a session snapshot.
     *
     * @param snapshot immutable Project state to inspect
     * @return names in snapshot order
     */
    private static List<String> customMorphTargetNames(ProjectSnapshot snapshot) {
        List<String> names = new ArrayList<>();
        for (CustomMorphTargetSnapshot target : snapshot.getCustomMorphTargets())
            names.add(target.getName());
        return names;
    }

    /**
     * Creates copied NPC source values without assigned Slider Presets for concise
     * ProjectSession behavior tests.
     *
     * @param displayName NPC display name
     * @param pluginName  source plugin name
     * @param editorId    NPC editor ID
     * @return immutable source values ready for an NPC-add edit
     */
    private static NpcMorphAssignmentSnapshot npc(String displayName, String pluginName, String editorId) {
        return new NpcMorphAssignmentSnapshot(displayName, pluginName, editorId, "NordRace", "123456",
                Collections.<String>emptyList());
    }

    /**
     * Extracts ordered NPC plugin/editor identities from a Project snapshot.
     *
     * @param snapshot immutable Project state to inspect
     * @return identities in snapshot order
     */
    private static List<String> npcIdentities(ProjectSnapshot snapshot) {
        List<String> identities = new ArrayList<>();
        for (NpcMorphAssignmentSnapshot assignment : snapshot.getNpcMorphAssignments())
            identities.add(assignment.getPluginName() + "/" + assignment.getEditorId());
        return identities;
    }

    /**
     * Returns one NPC's immutable assigned Slider Preset names by editor ID.
     *
     * @param snapshot immutable Project state to inspect
     * @param editorId editor ID to resolve without regard to case
     * @return immutable assigned Slider Preset names
     * @throws AssertionError when no NPC has the requested editor ID
     */
    private static List<String> npcAssignments(ProjectSnapshot snapshot, String editorId) {
        for (NpcMorphAssignmentSnapshot assignment : snapshot.getNpcMorphAssignments()) {
            if (assignment.getEditorId().equalsIgnoreCase(editorId))
                return assignment.getSliderPresetNames();
        }
        throw new AssertionError("Missing NPC Morph Assignment: " + editorId);
    }

    /**
     * Asserts the common structured naming rejection contract.
     *
     * @param outcome  rejected session operation
     * @param code     expected stable diagnostic code
     * @param snapshot exact prior snapshot that must be preserved
     */
    private static void assertRejectedWithCode(ProjectOutcome outcome, String code, ProjectSnapshot snapshot) {
        assertInstanceOf(RejectedOutcome.class, outcome);
        assertSame(snapshot, outcome.getSnapshot());
        assertEquals(code, outcome.getDiagnostics().getFirst().getCode());
        assertEquals(DiagnosticSeverity.ERROR, outcome.getDiagnostics().getFirst().getSeverity());
        assertEquals("slider-preset.name",
                outcome.getDiagnostics().getFirst().getSourceLocation().getElement().get());
    }

    /**
     * Asserts the structured Custom Morph Target naming rejection contract.
     *
     * @param outcome  rejected session operation
     * @param code     expected stable diagnostic code
     * @param snapshot exact prior snapshot that must be preserved
     */
    private static void assertCustomMorphTargetRejected(ProjectOutcome outcome, String code,
                                                        ProjectSnapshot snapshot) {
        assertInstanceOf(RejectedOutcome.class, outcome);
        assertSame(snapshot, outcome.getSnapshot());
        assertEquals(code, outcome.getDiagnostics().getFirst().getCode());
        assertEquals(DiagnosticSeverity.ERROR, outcome.getDiagnostics().getFirst().getSeverity());
        assertEquals("custom-morph-target.name",
                outcome.getDiagnostics().getFirst().getSourceLocation().getElement().get());
    }

    /**
     * Asserts the common structured NPC identity rejection contract.
     *
     * @param outcome  rejected session operation
     * @param code     expected stable diagnostic code
     * @param snapshot exact prior snapshot that must be preserved
     */
    private static void assertNpcRejected(ProjectOutcome outcome, String code, ProjectSnapshot snapshot) {
        assertInstanceOf(RejectedOutcome.class, outcome);
        assertSame(snapshot, outcome.getSnapshot());
        assertEquals(code, outcome.getDiagnostics().getFirst().getCode());
        assertEquals(DiagnosticSeverity.ERROR, outcome.getDiagnostics().getFirst().getSeverity());
        assertEquals("npc-morph-assignment.identity",
                outcome.getDiagnostics().getFirst().getSourceLocation().getElement().get());
    }

    /**
     * Verifies that New Project establishes the lifecycle's canonical empty state
     * through the same interface used by presentation callers.
     */
    @Test
    void newProjectProducesAnEmptyCleanUntitledSnapshot() {
        ProjectSession session = ProjectSession.create(emptySettings());
        ProjectSnapshot before = session.getSnapshot();

        ProjectOutcome outcome = session.newProject();
        ProjectSnapshot snapshot = outcome.getSnapshot();

        assertEquals(ProjectLifecycleStatus.NO_PROJECT, before.getLifecycleStatus());
        assertInstanceOf(ChangedOutcome.class, outcome);
        assertNotSame(before, snapshot);
        assertSame(snapshot, session.getSnapshot());
        assertTrue(snapshot.getSliderPresets().isEmpty());
        assertTrue(snapshot.getCustomMorphTargets().isEmpty());
        assertTrue(snapshot.getNpcMorphAssignments().isEmpty());
        assertFalse(snapshot.getFileIdentity().isPresent());
        assertFalse(snapshot.isDirty());
        assertEquals(ProjectLifecycleStatus.UNTITLED, snapshot.getLifecycleStatus());
    }

    /**
     * Guards the identity rule behind New Project: a repeated New Project on a
     * pristine untitled Project is Unchanged, while a New Project after an edit
     * that merely emptied the Project again is Changed, because that Project is
     * dirty and must be replaced by a clean one.
     */
    @Test
    void repeatedNewProjectIsUnchangedUntilTheProjectIsEdited() {
        ProjectSession session = ProjectSession.create(emptySettings());
        ProjectSnapshot first = session.newProject().getSnapshot();

        ProjectOutcome repeated = session.newProject();
        assertInstanceOf(UnchangedOutcome.class, repeated);
        assertSame(first, repeated.getSnapshot());
        assertSame(first, session.getSnapshot());

        session.apply(SliderPresetEdits.create("Alpha"));
        session.apply(SliderPresetEdits.delete("Alpha"));
        assertTrue(session.getSnapshot().isDirty());
        assertTrue(session.getSnapshot().getSliderPresets().isEmpty());

        ProjectOutcome replaced = session.newProject();
        assertInstanceOf(ChangedOutcome.class, replaced);
        assertNotSame(first, replaced.getSnapshot());
        assertFalse(replaced.getSnapshot().isDirty());
        assertSame(replaced.getSnapshot(), session.getSnapshot());
    }

    /**
     * Project content versions advance only when the session publishes changed Project content.
     */
    @Test
    void contentVersionAdvancesForNewAndContentMutationButNotForUnchangedOrRejectedWork() {
        ProjectSession session = ProjectSession.create(emptySettings());
        ProjectContentVersion before = session.getSnapshot().getContentVersion();

        ProjectOutcome created = session.newProject();
        ProjectContentVersion newProjectVersion = created.getSnapshot().getContentVersion();
        ProjectOutcome repeatedNew = session.newProject();
        ProjectOutcome edited = session.apply(SliderPresetEdits.create("Athletic"));
        ProjectContentVersion editedVersion = edited.getSnapshot().getContentVersion();
        ProjectOutcome duplicate = session.apply(SliderPresetEdits.create("athletic"));

        assertFalse(before.equals(newProjectVersion));
        assertEquals(newProjectVersion, repeatedNew.getSnapshot().getContentVersion());
        assertFalse(newProjectVersion.equals(editedVersion));
        assertEquals(editedVersion, duplicate.getSnapshot().getContentVersion());
    }

    /**
     * Content-version equality remains scoped to one ProjectSession even at matching transition counts.
     */
    @Test
    void contentVersionsFromDifferentSessionsNeverCompareEqual() {
        ProjectSession first = ProjectSession.create(emptySettings());
        ProjectSession second = ProjectSession.create(emptySettings());

        ProjectContentVersion firstVersion = first.newProject().getSnapshot().getContentVersion();
        ProjectContentVersion secondVersion = second.newProject().getSnapshot().getContentVersion();

        assertFalse(firstVersion.equals(secondVersion));
    }

    /**
     * Proves that snapshots copy their complete value graph and expose no mutable
     * collection or legacy domain object to callers.
     */
    @Test
    void snapshotValuesAreDeeplyImmutableAndDefensivelyCopied() {
        List<SliderChoiceSnapshot> choices = new ArrayList<>();
        choices.add(new SliderChoiceSnapshot("Waist", true, Integer.valueOf(20), Integer.valueOf(80), 20, 80,
                10, 90, false));
        SliderPresetSnapshot preset = new SliderPresetSnapshot("CBBE Curvy", false, choices);

        List<String> targetAssignments = new ArrayList<>(Arrays.asList("CBBE Curvy"));
        CustomMorphTargetSnapshot target = new CustomMorphTargetSnapshot("All|Female", targetAssignments);

        List<String> npcAssignments = new ArrayList<>(Arrays.asList("CBBE Curvy"));
        NpcMorphAssignmentSnapshot npc = new NpcMorphAssignmentSnapshot("Lydia", "Skyrim.esm",
                "HousecarlWhiterun", "NordRace", "A2C94", npcAssignments);

        List<SliderPresetSnapshot> presets = new ArrayList<>(Arrays.asList(preset));
        List<CustomMorphTargetSnapshot> targets = new ArrayList<>(Arrays.asList(target));
        List<NpcMorphAssignmentSnapshot> npcs = new ArrayList<>(Arrays.asList(npc));
        ProjectSnapshot snapshot = new ProjectSnapshot(presets, targets, npcs,
                Optional.of(Path.of("project.jbs2bg")), true, ProjectLifecycleStatus.FILE_BACKED);

        choices.clear();
        targetAssignments.clear();
        npcAssignments.clear();
        presets.clear();
        targets.clear();
        npcs.clear();

        assertEquals("CBBE Curvy", snapshot.getSliderPresets().getFirst().getName());
        assertEquals(1, snapshot.getSliderPresets().getFirst().getSliderChoices().size());
        assertEquals(20, snapshot.getSliderPresets().getFirst().getSliderChoices().getFirst().getEffectiveSmallValue());
        assertEquals(Arrays.asList("CBBE Curvy"),
                snapshot.getCustomMorphTargets().getFirst().getSliderPresetNames());
        assertEquals("Skyrim.esm", snapshot.getNpcMorphAssignments().getFirst().getPluginName());
        assertEquals(Arrays.asList("CBBE Curvy"),
                snapshot.getNpcMorphAssignments().getFirst().getSliderPresetNames());
        assertTrue(snapshot.getFileIdentity().get().isAbsolute());

        assertThrows(UnsupportedOperationException.class,
                () -> snapshot.getSliderPresets().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> snapshot.getSliderPresets().getFirst().getSliderChoices().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> snapshot.getCustomMorphTargets().getFirst().getSliderPresetNames().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> snapshot.getNpcMorphAssignments().getFirst().getSliderPresetNames().clear());
    }

    /**
     * Verifies that ProjectOutcome is publicly sealed to its exact five public final
     * concrete subtypes and keeps its minimal snapshot/diagnostics public contract.
     */
    @Test
    void projectOutcomeIsSealedToItsFiveConcreteSubtypes() {
        assertTrue(ProjectOutcome.class.isSealed());
        assertTrue(Modifier.isPublic(ProjectOutcome.class.getModifiers()));
        assertTrue(Modifier.isAbstract(ProjectOutcome.class.getModifiers()));

        Class<?>[] permitted = ProjectOutcome.class.getPermittedSubclasses();
        assertNotNull(permitted);
        Set<Class<?>> expectedSubtypes = Set.of(ChangedOutcome.class, UnchangedOutcome.class,
                RejectedOutcome.class, FailedOutcome.class, CancelledOutcome.class);
        assertEquals(expectedSubtypes, Set.of(permitted));
        assertEquals(expectedSubtypes.size(), permitted.length);
        for (Class<?> subtype : permitted) {
            assertTrue(Modifier.isPublic(subtype.getModifiers()), subtype.getSimpleName() + " must be public");
            assertTrue(Modifier.isFinal(subtype.getModifiers()), subtype.getSimpleName() + " must be final");
        }

        Set<String> publicMethods = new HashSet<>();
        for (Method method : ProjectOutcome.class.getDeclaredMethods()) {
            if (Modifier.isPublic(method.getModifiers()))
                publicMethods.add(method.getName());
        }
        assertEquals(Set.of("getSnapshot", "getDiagnostics"), publicMethods);
    }

    /**
     * Verifies that callers can distinguish all operation outcomes while consuming
     * one immutable snapshot and structured diagnostic contract.
     */
    @Test
    void outcomesAreDistinctAndCarryImmutableDiagnosticsWithTheirSnapshot() {
        ProjectSnapshot snapshot = ProjectSession.create(emptySettings()).getSnapshot();
        SourceLocation location = new SourceLocation(Optional.of(Path.of("broken.jbs2bg")),
                Optional.of("/SliderPresets/CBBE Curvy"), OptionalInt.of(4), OptionalInt.of(12));
        ProjectDiagnostic diagnostic = new ProjectDiagnostic("PROJECT_INVALID", DiagnosticSeverity.ERROR,
                location, "The Project contains an invalid Slider Preset.");
        List<ProjectDiagnostic> diagnostics = new ArrayList<>(Arrays.asList(diagnostic));

        List<ProjectOutcome> outcomes = Arrays.asList(new ChangedOutcome(snapshot, diagnostics),
                new UnchangedOutcome(snapshot, diagnostics), new RejectedOutcome(snapshot, diagnostics),
                new FailedOutcome(snapshot, diagnostics), new CancelledOutcome(snapshot, diagnostics));
        diagnostics.clear();

        assertEquals(ChangedOutcome.class, outcomes.getFirst().getClass());
        assertEquals(UnchangedOutcome.class, outcomes.get(1).getClass());
        assertEquals(RejectedOutcome.class, outcomes.get(2).getClass());
        assertEquals(FailedOutcome.class, outcomes.get(3).getClass());
        assertEquals(CancelledOutcome.class, outcomes.get(4).getClass());
        for (ProjectOutcome outcome : outcomes) {
            assertSame(snapshot, outcome.getSnapshot());
            assertEquals(1, outcome.getDiagnostics().size());
            assertThrows(UnsupportedOperationException.class, () -> outcome.getDiagnostics().clear());
        }

        ProjectDiagnostic exposed = outcomes.getFirst().getDiagnostics().getFirst();
        assertEquals("PROJECT_INVALID", exposed.getCode());
        assertEquals(DiagnosticSeverity.ERROR, exposed.getSeverity());
        assertTrue(exposed.getSourceLocation().getPath().get().isAbsolute());
        assertEquals("/SliderPresets/CBBE Curvy", exposed.getSourceLocation().getElement().get());
        assertEquals(4, exposed.getSourceLocation().getLine().getAsInt());
        assertEquals(12, exposed.getSourceLocation().getColumn().getAsInt());
        assertEquals("The Project contains an invalid Slider Preset.", exposed.getMessage());
    }

    /**
     * Verifies that one sealed edit family interface is package-private and permits
     * exactly the expected set of package-private Java records.
     */
    private static void assertSealedRecordFamily(Class<?> family, Set<Class<?>> expectedRecords) {
        assertTrue(family.isInterface(), family.getSimpleName() + " must be an interface");
        assertFalse(Modifier.isPublic(family.getModifiers()), family.getSimpleName() + " must stay package-private");
        assertTrue(family.isSealed(), family.getSimpleName() + " must be sealed");
        assertEquals(expectedRecords, Set.of(family.getPermittedSubclasses()));
        for (Class<?> payload : expectedRecords) {
            assertTrue(payload.isRecord(), payload.getSimpleName() + " must be a record");
            assertFalse(Modifier.isPublic(payload.getModifiers()),
                    payload.getSimpleName() + " must stay package-private");
        }
    }

    /**
     * Verifies that ProjectEdit is publicly sealed over its three package-private
     * sealed edit families so unknown edit types are unrepresentable at compile time.
     */
    @Test
    void projectEditIsSealedOverItsThreeEditFamilies() {
        assertTrue(ProjectEdit.class.isSealed());
        Set<Class<?>> expectedFamilies = Set.of(
                SliderPresetEdits.SliderPresetEdit.class,
                CustomMorphTargetEdits.CustomMorphTargetEdit.class,
                NpcMorphAssignmentEdits.NpcMorphAssignmentEdit.class);
        assertEquals(expectedFamilies, Set.of(ProjectEdit.class.getPermittedSubclasses()));
        assertSealedRecordFamily(SliderPresetEdits.SliderPresetEdit.class, Set.of(
                SliderPresetEdits.Create.class,
                SliderPresetEdits.Duplicate.class,
                SliderPresetEdits.Update.class,
                SliderPresetEdits.Rename.class,
                SliderPresetEdits.Delete.class,
                SliderPresetEdits.DeleteAll.class,
                SliderPresetEdits.SetUunp.class,
                SliderPresetEdits.SetSliderChoice.class));
        assertSealedRecordFamily(CustomMorphTargetEdits.CustomMorphTargetEdit.class, Set.of(
                CustomMorphTargetEdits.Create.class,
                CustomMorphTargetEdits.AddSliderPreset.class,
                CustomMorphTargetEdits.AddSliderPresets.class,
                CustomMorphTargetEdits.RemoveSliderPreset.class,
                CustomMorphTargetEdits.ClearSliderPresets.class,
                CustomMorphTargetEdits.Delete.class,
                CustomMorphTargetEdits.DeleteAll.class));
        assertSealedRecordFamily(NpcMorphAssignmentEdits.NpcMorphAssignmentEdit.class, Set.of(
                NpcMorphAssignmentEdits.Create.class,
                NpcMorphAssignmentEdits.AddNpc.class,
                NpcMorphAssignmentEdits.AddSliderPreset.class,
                NpcMorphAssignmentEdits.AddSliderPresets.class,
                NpcMorphAssignmentEdits.RemoveSliderPreset.class,
                NpcMorphAssignmentEdits.ClearSliderPresets.class,
                NpcMorphAssignmentEdits.RemoveNpc.class,
                NpcMorphAssignmentEdits.RemoveNpcs.class,
                NpcMorphAssignmentEdits.FillEmpty.class));
    }

    /**
     * Verifies that list-bearing edit records defensively copy caller-owned lists,
     * reject null list elements at factory time, and defer null lists to session validation.
     */
    @Test
    void listBearingEditRecordsDefensivelyCopyAndPreserveNullListValidation() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Alpha"));
        session.apply(SliderPresetEdits.create("Beta"));

        // CustomMorphTargetEdits.create(name, sliderPresetNames)
        ProjectSnapshot beforeTargetCreate = session.getSnapshot();
        List<String> createTargetPresets = new ArrayList<>(List.of("Alpha"));
        ProjectEdit createTarget = CustomMorphTargetEdits.create("All|Female", createTargetPresets);
        createTargetPresets.add("Beta");
        assertThrows(NullPointerException.class,
                () -> CustomMorphTargetEdits.create("All|Other", Arrays.asList("Alpha", null)));
        assertRejectedWithCode(session.apply(CustomMorphTargetEdits.create("All|NullList", null)),
                ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND, beforeTargetCreate);
        ProjectOutcome createdTarget = session.apply(createTarget);
        assertInstanceOf(ChangedOutcome.class, createdTarget);
        assertEquals(List.of("Alpha"),
                createdTarget.getSnapshot().getCustomMorphTargets().getFirst().getSliderPresetNames());

        // CustomMorphTargetEdits.addSliderPresets(targetName, sliderPresetNames)
        ProjectSnapshot beforeTargetAdd = session.apply(CustomMorphTargetEdits.create("All|Male")).getSnapshot();
        List<String> addTargetPresets = new ArrayList<>(List.of("Beta"));
        ProjectEdit addToTarget = CustomMorphTargetEdits.addSliderPresets("All|Male", addTargetPresets);
        addTargetPresets.add("Alpha");
        assertThrows(NullPointerException.class,
                () -> CustomMorphTargetEdits.addSliderPresets("All|Male", Arrays.asList("Beta", null)));
        assertRejectedWithCode(session.apply(CustomMorphTargetEdits.addSliderPresets("All|Male", null)),
                ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND, beforeTargetAdd);
        ProjectOutcome addedToTarget = session.apply(addToTarget);
        assertInstanceOf(ChangedOutcome.class, addedToTarget);
        assertEquals(List.of("Beta"),
                addedToTarget.getSnapshot().getCustomMorphTargets().get(1).getSliderPresetNames());

        // CustomMorphTargetEdits.deleteAll(names)
        ProjectSnapshot beforeTargetDeleteAll = session.getSnapshot();
        List<String> targetsToDelete = new ArrayList<>(List.of("All|Male"));
        ProjectEdit deleteTargets = CustomMorphTargetEdits.deleteAll(targetsToDelete);
        targetsToDelete.add("All|Female");
        assertThrows(NullPointerException.class,
                () -> CustomMorphTargetEdits.deleteAll(Arrays.asList("All|Male", null)));
        assertCustomMorphTargetRejected(session.apply(CustomMorphTargetEdits.deleteAll(null)),
                ProjectDiagnosticCodes.CUSTOM_MORPH_TARGET_NAME_REQUIRED, beforeTargetDeleteAll);
        ProjectOutcome deletedTargets = session.apply(deleteTargets);
        assertInstanceOf(ChangedOutcome.class, deletedTargets);
        assertEquals(List.of("All|Female"), customMorphTargetNames(deletedTargets.getSnapshot()));

        // NpcMorphAssignmentEdits.addSliderPresets(identity, sliderPresetNames)
        NpcMorphAssignmentIdentity aela = new NpcMorphAssignmentIdentity("Skyrim.esm", "Aela");
        NpcMorphAssignmentIdentity lydia = new NpcMorphAssignmentIdentity("Skyrim.esm", "Lydia");
        NpcMorphAssignmentIdentity mjoll = new NpcMorphAssignmentIdentity("Skyrim.esm", "Mjoll");
        session.apply(NpcMorphAssignmentEdits.addNpc(npc("Aela", "Skyrim.esm", "Aela")));
        session.apply(NpcMorphAssignmentEdits.addNpc(npc("Lydia", "Skyrim.esm", "Lydia")));
        ProjectSnapshot beforeNpcAdd = session.apply(
                NpcMorphAssignmentEdits.addNpc(npc("Mjoll", "Skyrim.esm", "Mjoll"))).getSnapshot();
        List<String> addNpcPresets = new ArrayList<>(List.of("Alpha"));
        ProjectEdit addToNpc = NpcMorphAssignmentEdits.addSliderPresets(aela, addNpcPresets);
        addNpcPresets.add("Beta");
        assertThrows(NullPointerException.class,
                () -> NpcMorphAssignmentEdits.addSliderPresets(aela, Arrays.asList("Alpha", null)));
        assertRejectedWithCode(session.apply(NpcMorphAssignmentEdits.addSliderPresets(aela, null)),
                ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND, beforeNpcAdd);
        ProjectOutcome addedToNpc = session.apply(addToNpc);
        assertInstanceOf(ChangedOutcome.class, addedToNpc);
        assertEquals(List.of("Alpha"), npcAssignments(addedToNpc.getSnapshot(), "Aela"));

        // NpcMorphAssignmentEdits.fillEmpty(choices)
        ProjectSnapshot beforeFillEmpty = session.getSnapshot();
        List<NpcSliderPresetChoice> fillChoices = new ArrayList<>(List.of(new NpcSliderPresetChoice(lydia, "Beta")));
        ProjectEdit fillEmpty = NpcMorphAssignmentEdits.fillEmpty(fillChoices);
        fillChoices.add(new NpcSliderPresetChoice(mjoll, "Alpha"));
        assertThrows(NullPointerException.class,
                () -> NpcMorphAssignmentEdits.fillEmpty(Arrays.asList(new NpcSliderPresetChoice(lydia, "Beta"), null)));
        assertNpcRejected(session.apply(NpcMorphAssignmentEdits.fillEmpty(null)),
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED, beforeFillEmpty);
        ProjectOutcome filledEmpty = session.apply(fillEmpty);
        assertInstanceOf(ChangedOutcome.class, filledEmpty);
        assertEquals(List.of("Beta"), npcAssignments(filledEmpty.getSnapshot(), "Lydia"));
        assertTrue(npcAssignments(filledEmpty.getSnapshot(), "Mjoll").isEmpty());

        // NpcMorphAssignmentEdits.removeNpcs(identities)
        ProjectSnapshot beforeRemoveNpcs = session.getSnapshot();
        List<NpcMorphAssignmentIdentity> npcsToRemove = new ArrayList<>(List.of(mjoll));
        ProjectEdit removeNpcs = NpcMorphAssignmentEdits.removeNpcs(npcsToRemove);
        npcsToRemove.add(lydia);
        assertThrows(NullPointerException.class,
                () -> NpcMorphAssignmentEdits.removeNpcs(Arrays.asList(mjoll, null)));
        assertNpcRejected(session.apply(NpcMorphAssignmentEdits.removeNpcs(null)),
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED, beforeRemoveNpcs);
        ProjectOutcome removedNpcs = session.apply(removeNpcs);
        assertInstanceOf(ChangedOutcome.class, removedNpcs);
        assertEquals(List.of("Skyrim.esm/Aela", "Skyrim.esm/Lydia"), npcIdentities(removedNpcs.getSnapshot()));

        // SliderPresetEdits.deleteAll(names)
        ProjectSnapshot beforePresetDeleteAll = session.getSnapshot();
        List<String> presetNamesToDelete = new ArrayList<>(List.of("Alpha"));
        ProjectEdit deletePresets = SliderPresetEdits.deleteAll(presetNamesToDelete);
        presetNamesToDelete.add("Beta");
        assertThrows(NullPointerException.class,
                () -> SliderPresetEdits.deleteAll(Arrays.asList("Alpha", null)));
        assertRejectedWithCode(session.apply(SliderPresetEdits.deleteAll(null)),
                ProjectDiagnosticCodes.SLIDER_PRESET_NAME_REQUIRED, beforePresetDeleteAll);
        ProjectOutcome deletedPresets = session.apply(deletePresets);
        assertInstanceOf(ChangedOutcome.class, deletedPresets);
        assertEquals(List.of("Beta"), sliderPresetNames(deletedPresets.getSnapshot()));
    }

    /**
     * Verifies that edits from all three sealed families require an active Project
     * before New Project or Open and never mutate the pre-lifecycle snapshot.
     */
    @Test
    void editsFromAllFamiliesBeforeActiveProjectReturnStructuredRejection() {
        ProjectSession session = ProjectSession.create(emptySettings());
        ProjectSnapshot before = session.getSnapshot();
        List<ProjectEdit> edits = List.of(
                SliderPresetEdits.create("Alpha"),
                CustomMorphTargetEdits.create("All|Female"),
                NpcMorphAssignmentEdits.create("Aela", "Skyrim.esm", "Aela", "NordRace", "0001A696"));

        assertThrows(NullPointerException.class, () -> session.apply(null));
        for (ProjectEdit edit : edits) {
            ProjectOutcome outcome = session.apply(edit);

            assertInstanceOf(RejectedOutcome.class, outcome);
            assertSame(before, outcome.getSnapshot());
            assertSame(before, session.getSnapshot());
            assertFalse(before.isDirty());
            assertEquals(ProjectDiagnosticCodes.ACTIVE_PROJECT_REQUIRED,
                    outcome.getDiagnostics().getFirst().getCode());
            assertEquals("project", outcome.getDiagnostics().getFirst().getSourceLocation().getElement().get());
        }
    }

    /**
     * Verifies that creating Slider Presets normalizes their names, publishes them
     * in canonical order, and dirties the Project only through the session seam.
     */
    @Test
    void creatingSliderPresetsTrimsNamesOrdersSnapshotsAndMarksDirty() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();

        ProjectOutcome first = session.apply(SliderPresetEdits.create(" beta "));
        ProjectOutcome second = session.apply(SliderPresetEdits.create("Alpha"));

        assertInstanceOf(ChangedOutcome.class, first);
        assertInstanceOf(ChangedOutcome.class, second);
        assertEquals(Arrays.asList("Alpha", "beta"), sliderPresetNames(second.getSnapshot()));
        assertFalse(second.getSnapshot().getSliderPresets().getFirst().isUunp());
        assertTrue(second.getSnapshot().getSliderPresets().getFirst().getSliderChoices().isEmpty());
        assertTrue(second.getSnapshot().isDirty());
        assertSame(second.getSnapshot(), session.getSnapshot());
    }

    /**
     * Verifies that invalid or duplicate Slider Preset names return structured
     * diagnostics without changing the snapshot or its prior dirty state.
     */
    @Test
    void invalidAndDuplicateSliderPresetCreationPreservesSnapshotAndDirtyState() {
        ProjectSession session = ProjectSession.create(emptySettings());
        ProjectSnapshot clean = session.newProject().getSnapshot();

        ProjectOutcome blank = session.apply(SliderPresetEdits.create("   "));
        ProjectOutcome dotted = session.apply(SliderPresetEdits.create("Invalid.Name"));

        assertRejectedWithCode(blank, ProjectDiagnosticCodes.SLIDER_PRESET_NAME_REQUIRED, clean);
        assertRejectedWithCode(dotted, ProjectDiagnosticCodes.SLIDER_PRESET_NAME_CONTAINS_DOT, clean);
        assertFalse(clean.isDirty());

        ProjectSnapshot dirty = session.apply(SliderPresetEdits.create("Alpha")).getSnapshot();
        ProjectOutcome duplicate = session.apply(SliderPresetEdits.create(" alpha "));

        assertRejectedWithCode(duplicate, ProjectDiagnosticCodes.SLIDER_PRESET_NAME_DUPLICATE, dirty);
        assertTrue(dirty.isDirty());
        assertEquals(Arrays.asList("Alpha"), sliderPresetNames(dirty));
    }

    /**
     * Verifies that creating Custom Morph Targets accepts BodyGen condition syntax,
     * normalizes names, orders snapshots, and dirties the Project.
     */
    @Test
    void creatingCustomMorphTargetsTrimsNamesOrdersSnapshotsAndMarksDirty() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();

        ProjectOutcome first = session.apply(CustomMorphTargetEdits.create(" zeta|Female "));
        ProjectOutcome second = session.apply(CustomMorphTargetEdits.create("Alpha"));

        assertInstanceOf(ChangedOutcome.class, first);
        assertInstanceOf(ChangedOutcome.class, second);
        assertEquals(Arrays.asList("Alpha", "zeta|Female"), customMorphTargetNames(second.getSnapshot()));
        assertTrue(second.getSnapshot().getCustomMorphTargets().getFirst().getSliderPresetNames().isEmpty());
        assertTrue(second.getSnapshot().isDirty());
        assertSame(second.getSnapshot(), session.getSnapshot());
    }

    /**
     * Creates a Custom Morph Target and its caller-selected Slider Preset
     * relationships in one atomic edit, rejecting the whole request when any
     * relationship endpoint is invalid.
     */
    @Test
    void creatingCustomMorphTargetWithAssignmentsIsAtomic() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Zulu"));
        session.apply(SliderPresetEdits.create("alpha"));
        ProjectSnapshot beforeCreate = session.getSnapshot();

        ProjectOutcome created = session.apply(
                CustomMorphTargetEdits.create(" All|Female ", Arrays.asList("zulu", "ALPHA")));

        assertInstanceOf(ChangedOutcome.class, created);
        assertEquals(Arrays.asList("alpha", "Zulu"),
                created.getSnapshot().getCustomMorphTargets().getFirst().getSliderPresetNames());

        ProjectOutcome rejected = session.apply(
                CustomMorphTargetEdits.create("All|Male", Arrays.asList("Alpha", "missing")));

        assertRejectedWithCode(rejected, ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND,
                created.getSnapshot());
        assertEquals(Arrays.asList("All|Female"), customMorphTargetNames(session.getSnapshot()));
        assertNotSame(beforeCreate, created.getSnapshot());
    }

    /**
     * Verifies that empty and duplicate Custom Morph Target names are rejected
     * without changing the snapshot or its truthful dirty state.
     */
    @Test
    void invalidAndDuplicateCustomMorphTargetCreationPreservesSnapshotAndDirtyState() {
        ProjectSession session = ProjectSession.create(emptySettings());
        ProjectSnapshot clean = session.newProject().getSnapshot();

        ProjectOutcome omitted = session.apply(CustomMorphTargetEdits.create(null));
        ProjectOutcome blank = session.apply(CustomMorphTargetEdits.create("   "));

        assertCustomMorphTargetRejected(omitted, ProjectDiagnosticCodes.CUSTOM_MORPH_TARGET_NAME_REQUIRED, clean);
        assertCustomMorphTargetRejected(blank, ProjectDiagnosticCodes.CUSTOM_MORPH_TARGET_NAME_REQUIRED, clean);
        assertFalse(clean.isDirty());

        ProjectSnapshot dirty = session.apply(CustomMorphTargetEdits.create("All|Female")).getSnapshot();
        ProjectOutcome duplicate = session.apply(CustomMorphTargetEdits.create(" all|FEMALE "));

        assertCustomMorphTargetRejected(duplicate,
                ProjectDiagnosticCodes.CUSTOM_MORPH_TARGET_NAME_DUPLICATE, dirty);
        assertTrue(dirty.isDirty());
        assertEquals(Arrays.asList("All|Female"), customMorphTargetNames(dirty));
    }

    /**
     * Verifies that Slider Preset assignments resolve case-insensitively, retain
     * canonical display names and order, and reject duplicate work as a no-op.
     */
    @Test
    void addingCustomMorphTargetAssignmentsOrdersNamesAndTreatsDuplicatesAsUnchanged() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Zulu"));
        session.apply(SliderPresetEdits.create("alpha"));
        session.apply(CustomMorphTargetEdits.create("All|Female"));

        ProjectOutcome first = session.apply(CustomMorphTargetEdits.addSliderPreset("all|FEMALE", "zulu"));
        ProjectOutcome second = session.apply(CustomMorphTargetEdits.addSliderPreset("All|Female", "ALPHA"));
        ProjectSnapshot assigned = second.getSnapshot();

        assertInstanceOf(ChangedOutcome.class, first);
        assertInstanceOf(ChangedOutcome.class, second);
        assertEquals(Arrays.asList("alpha", "Zulu"),
                assigned.getCustomMorphTargets().getFirst().getSliderPresetNames());
        assertTrue(assigned.isDirty());

        ProjectOutcome duplicate = session.apply(
                CustomMorphTargetEdits.addSliderPreset("ALL|female", "Alpha"));

        assertInstanceOf(UnchangedOutcome.class, duplicate);
        assertSame(assigned, duplicate.getSnapshot());
        assertSame(assigned, session.getSnapshot());
    }

    /**
     * Adds a caller-selected Slider Preset batch to one Custom Morph Target with
     * one atomic publication and no partial change when any endpoint is invalid.
     */
    @Test
    void addingMultipleCustomMorphTargetAssignmentsIsAtomic() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Zulu"));
        session.apply(SliderPresetEdits.create("alpha"));
        session.apply(CustomMorphTargetEdits.create("All|Female"));

        ProjectOutcome added = session.apply(CustomMorphTargetEdits.addSliderPresets("all|FEMALE",
                Arrays.asList("zulu", "ALPHA", "alpha")));

        assertInstanceOf(ChangedOutcome.class, added);
        assertEquals(Arrays.asList("alpha", "Zulu"),
                added.getSnapshot().getCustomMorphTargets().getFirst().getSliderPresetNames());

        ProjectOutcome rejected = session.apply(CustomMorphTargetEdits.addSliderPresets("All|Female",
                Arrays.asList("Alpha", "missing")));

        assertRejectedWithCode(rejected, ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND, added.getSnapshot());
        assertSame(added.getSnapshot(), session.getSnapshot());
    }

    /**
     * Verifies that assignment removal and clearing change only existing
     * relationships and preserve the exact snapshot for idempotent no-ops.
     */
    @Test
    void removingAndClearingCustomMorphTargetAssignmentsReportsTruthfulOutcomes() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Alpha"));
        session.apply(SliderPresetEdits.create("beta"));
        session.apply(CustomMorphTargetEdits.create("All|Female"));
        session.apply(CustomMorphTargetEdits.addSliderPreset("All|Female", "Alpha"));
        session.apply(CustomMorphTargetEdits.addSliderPreset("All|Female", "beta"));

        ProjectOutcome removed = session.apply(
                CustomMorphTargetEdits.removeSliderPreset("all|female", "ALPHA"));
        assertInstanceOf(ChangedOutcome.class, removed);
        assertEquals(Arrays.asList("beta"),
                removed.getSnapshot().getCustomMorphTargets().getFirst().getSliderPresetNames());

        ProjectOutcome missing = session.apply(
                CustomMorphTargetEdits.removeSliderPreset("All|Female", "Alpha"));
        assertInstanceOf(UnchangedOutcome.class, missing);
        assertSame(removed.getSnapshot(), missing.getSnapshot());

        ProjectOutcome cleared = session.apply(CustomMorphTargetEdits.clearSliderPresets("ALL|FEMALE"));
        assertInstanceOf(ChangedOutcome.class, cleared);
        assertTrue(cleared.getSnapshot().getCustomMorphTargets().getFirst().getSliderPresetNames().isEmpty());

        ProjectOutcome alreadyEmpty = session.apply(CustomMorphTargetEdits.clearSliderPresets("All|Female"));
        assertInstanceOf(UnchangedOutcome.class, alreadyEmpty);
        assertSame(cleared.getSnapshot(), alreadyEmpty.getSnapshot());
        assertTrue(alreadyEmpty.getSnapshot().isDirty());
    }

    /**
     * Verifies that Custom Morph Target deletion updates only existing targets
     * and preserves truthful rejected outcomes.
     */
    @Test
    void deletingCustomMorphTargetsReportsTruthfulOutcomes() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(CustomMorphTargetEdits.create("Alpha"));
        session.apply(CustomMorphTargetEdits.create("beta|Female"));

        ProjectOutcome deleted = session.apply(CustomMorphTargetEdits.delete("ALPHA"));
        assertInstanceOf(ChangedOutcome.class, deleted);
        assertEquals(Arrays.asList("beta|Female"), customMorphTargetNames(deleted.getSnapshot()));
        assertTrue(deleted.getSnapshot().isDirty());

        ProjectOutcome missing = session.apply(CustomMorphTargetEdits.delete("missing"));
        assertCustomMorphTargetRejected(missing, ProjectDiagnosticCodes.CUSTOM_MORPH_TARGET_NOT_FOUND,
                deleted.getSnapshot());
    }

    /**
     * A visible-set delete is one atomic Project edit, deduplicates case-insensitive identities, and preserves every
     * target outside the captured operand.
     */
    @Test
    void bulkCustomMorphTargetDeletionUsesTheCapturedLogicalIdentitySet() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(CustomMorphTargetEdits.create("Alpha"));
        session.apply(CustomMorphTargetEdits.create("Beta"));
        session.apply(CustomMorphTargetEdits.create("Gamma"));
        ProjectSnapshot before = session.getSnapshot();

        ProjectOutcome rejected = session.apply(CustomMorphTargetEdits.deleteAll(
                Arrays.asList("alpha", "missing")));
        ProjectOutcome deleted = session.apply(CustomMorphTargetEdits.deleteAll(
                Arrays.asList("alpha", "ALPHA", "gamma")));

        assertCustomMorphTargetRejected(rejected, ProjectDiagnosticCodes.CUSTOM_MORPH_TARGET_NOT_FOUND, before);
        assertEquals(Arrays.asList("Alpha", "Beta", "Gamma"), customMorphTargetNames(rejected.getSnapshot()));
        assertInstanceOf(ChangedOutcome.class, deleted);
        assertEquals(Arrays.asList("Beta"), customMorphTargetNames(deleted.getSnapshot()));
        assertSame(deleted.getSnapshot(), session.getSnapshot());
    }

    /**
     * Verifies that promotion from the NPC Database copies source values and uses
     * only plugin name plus editor ID, without regard to case, as Project identity.
     */
    @Test
    void addingNpcCopiesSourceAndTreatsPluginAndEditorIdAsIdentity() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Alpha"));
        List<String> callerAssignments = new ArrayList<>(Arrays.asList("alpha"));
        NpcMorphAssignmentSnapshot source = new NpcMorphAssignmentSnapshot("Lydia", "Skyrim.esm",
                "HousecarlWhiterun", "NordRace", "A2C94", callerAssignments);

        ProjectOutcome added = session.apply(NpcMorphAssignmentEdits.addNpc(source));
        callerAssignments.clear();

        assertInstanceOf(ChangedOutcome.class, added);
        NpcMorphAssignmentSnapshot assignment = added.getSnapshot().getNpcMorphAssignments().getFirst();
        assertNotSame(source, assignment);
        assertEquals("Lydia", assignment.getDisplayName());
        assertEquals("Skyrim.esm", assignment.getPluginName());
        assertEquals("HousecarlWhiterun", assignment.getEditorId());
        assertEquals("NordRace", assignment.getRace());
        assertEquals("A2C94", assignment.getFormId());
        assertEquals(Arrays.asList("Alpha"), assignment.getSliderPresetNames());

        NpcMorphAssignmentSnapshot sameIdentity = new NpcMorphAssignmentSnapshot("Different Display",
                "SKYRIM.ESM", "housecarlwhiterun", "BretonRace", "FFFFFF",
                new ArrayList<String>());
        ProjectOutcome duplicate = session.apply(NpcMorphAssignmentEdits.addNpc(sameIdentity));

        assertInstanceOf(RejectedOutcome.class, duplicate);
        assertSame(added.getSnapshot(), duplicate.getSnapshot());
        assertSame(duplicate.getSnapshot(), session.getSnapshot());
        assertEquals(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_DUPLICATE,
                duplicate.getDiagnostics().getFirst().getCode());
        assertEquals("Lydia", duplicate.getSnapshot().getNpcMorphAssignments().getFirst().getDisplayName());
        assertEquals("A2C94", duplicate.getSnapshot().getNpcMorphAssignments().getFirst().getFormId());
    }

    /** Invalid promoted source fields obey manual authoring rules without changing the Project. */
    @Test
    void addingNpcRejectsInvalidSourceFieldsWithoutPublishing() {
        ProjectSession session = ProjectSession.create(emptySettings());
        ProjectSnapshot clean = session.newProject().getSnapshot();
        List<NpcMorphAssignmentSnapshot> invalid = List.of(
                new NpcMorphAssignmentSnapshot("Lydia", " ", "HousecarlWhiterun", "NordRace", "000A2C94", List.of()),
                new NpcMorphAssignmentSnapshot("Lydia", "Skyrim.esm", " ", "NordRace", "000A2C94", List.of()),
                new NpcMorphAssignmentSnapshot("Lydia", "Skyrim.esm", "HousecarlWhiterun", " ", "000A2C94", List.of()),
                new NpcMorphAssignmentSnapshot("Lydia", "Skyrim.esm", "HousecarlWhiterun", "NordRace", " ", List.of()),
                new NpcMorphAssignmentSnapshot("Lydia", "A|B.esp", "HousecarlWhiterun", "NordRace", "000A2C94", List.of()),
                new NpcMorphAssignmentSnapshot("Lydia", "A=B.esp", "HousecarlWhiterun", "NordRace", "000A2C94", List.of()),
                new NpcMorphAssignmentSnapshot("Lydia", "A\nB.esp", "HousecarlWhiterun", "NordRace", "000A2C94", List.of()),
                new NpcMorphAssignmentSnapshot("Lydia", "Skyrim.esm", "HousecarlWhiterun", "NordRace", "not-hex", List.of()),
                new NpcMorphAssignmentSnapshot("Lydia", "Skyrim.esm", "HousecarlWhiterun", "NordRace", "00000A2C94", List.of()));
        List<String> codes = List.of(
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_PLUGIN_INVALID,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_PLUGIN_INVALID,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_PLUGIN_INVALID,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_FORM_ID_INVALID,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_FORM_ID_INVALID);

        for (int index = 0; index < invalid.size(); index++) {
            ProjectOutcome rejected = session.apply(NpcMorphAssignmentEdits.addNpc(invalid.get(index)));
            assertInstanceOf(RejectedOutcome.class, rejected);
            assertSame(clean, rejected.getSnapshot());
            assertEquals(codes.get(index), rejected.getDiagnostics().getFirst().getCode());
            assertEquals("npc-morph-assignment.identity",
                    rejected.getDiagnostics().getFirst().getSourceLocation().getElement().orElseThrow());
            assertSame(clean, session.getSnapshot());
        }
        assertTrue(clean.getNpcMorphAssignments().isEmpty());
    }

    /** Promotion normalizes copied source fields and retains resolved Slider Preset relationships. */
    @Test
    void addingNpcNormalizesSourceFieldsAndRetainsPresetRelationships() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Alpha"));
        NpcMorphAssignmentSnapshot source = new NpcMorphAssignmentSnapshot(" Lydia ", " Skyrim.esm ",
                " HousecarlWhiterun ", " NordRace ", "000A2C94", List.of("alpha"));

        ProjectOutcome added = session.apply(NpcMorphAssignmentEdits.addNpc(source));

        assertInstanceOf(ChangedOutcome.class, added);
        NpcMorphAssignmentSnapshot promoted = added.getSnapshot().getNpcMorphAssignments().getFirst();
        assertNotSame(source, promoted);
        assertEquals("Lydia", promoted.getDisplayName());
        assertEquals("Skyrim.esm", promoted.getPluginName());
        assertEquals("HousecarlWhiterun", promoted.getEditorId());
        assertEquals("NordRace", promoted.getRace());
        assertEquals("A2C94", promoted.getFormId());
        assertEquals(List.of("Alpha"), promoted.getSliderPresetNames());
    }

    /**
     * Verifies that case-insensitive NPC identity equality remains safe for caller
     * hash collections even for Unicode characters with asymmetric lowercase forms.
     */
    @Test
    void npcIdentityHashCodeMatchesCaseInsensitiveEquality() {
        NpcMorphAssignmentIdentity latinCapitalI = new NpcMorphAssignmentIdentity("I.esm", "EDITOR");
        NpcMorphAssignmentIdentity dotlessLowerI = new NpcMorphAssignmentIdentity("\u0131.esm", "editor");

        assertEquals(latinCapitalI, dotlessLowerI);
        assertEquals(latinCapitalI.hashCode(), dotlessLowerI.hashCode());
    }

    /**
     * Verifies that NPC assignment edits resolve identity and Slider Presets
     * case-insensitively while preserving unique canonical relationship order.
     */
    @Test
    void npcSliderPresetAssignmentEditsAreUniqueCanonicalAndTruthful() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Zulu"));
        session.apply(SliderPresetEdits.create("alpha"));
        session.apply(NpcMorphAssignmentEdits.addNpc(npc("Lydia", "Skyrim.esm", "HousecarlWhiterun")));
        NpcMorphAssignmentIdentity lydia = new NpcMorphAssignmentIdentity("SKYRIM.ESM", "housecarlwhiterun");

        ProjectOutcome first = session.apply(NpcMorphAssignmentEdits.addSliderPreset(lydia, "zulu"));
        ProjectOutcome second = session.apply(NpcMorphAssignmentEdits.addSliderPreset(lydia, "ALPHA"));
        ProjectOutcome duplicate = session.apply(NpcMorphAssignmentEdits.addSliderPreset(lydia, "alpha"));

        assertInstanceOf(ChangedOutcome.class, first);
        assertInstanceOf(ChangedOutcome.class, second);
        assertEquals(Arrays.asList("alpha", "Zulu"),
                second.getSnapshot().getNpcMorphAssignments().getFirst().getSliderPresetNames());
        assertInstanceOf(UnchangedOutcome.class, duplicate);
        assertSame(second.getSnapshot(), duplicate.getSnapshot());

        ProjectOutcome removed = session.apply(NpcMorphAssignmentEdits.removeSliderPreset(lydia, "ALPHA"));
        ProjectOutcome alreadyRemoved = session.apply(NpcMorphAssignmentEdits.removeSliderPreset(lydia, "alpha"));
        ProjectOutcome cleared = session.apply(NpcMorphAssignmentEdits.clearSliderPresets(lydia));
        ProjectOutcome alreadyEmpty = session.apply(NpcMorphAssignmentEdits.clearSliderPresets(lydia));

        assertInstanceOf(ChangedOutcome.class, removed);
        assertEquals(Arrays.asList("Zulu"),
                removed.getSnapshot().getNpcMorphAssignments().getFirst().getSliderPresetNames());
        assertInstanceOf(UnchangedOutcome.class, alreadyRemoved);
        assertSame(removed.getSnapshot(), alreadyRemoved.getSnapshot());
        assertInstanceOf(ChangedOutcome.class, cleared);
        assertTrue(cleared.getSnapshot().getNpcMorphAssignments().getFirst().getSliderPresetNames().isEmpty());
        assertInstanceOf(UnchangedOutcome.class, alreadyEmpty);
        assertSame(cleared.getSnapshot(), alreadyEmpty.getSnapshot());
    }

    /**
     * Adds several Slider Preset relationships to one NPC Morph Assignment with
     * one atomic publication and no partial state when validation fails.
     */
    @Test
    void addingMultipleNpcSliderPresetAssignmentsIsAtomic() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Zulu"));
        session.apply(SliderPresetEdits.create("alpha"));
        session.apply(NpcMorphAssignmentEdits.addNpc(npc("Lydia", "Skyrim.esm", "HousecarlWhiterun")));
        NpcMorphAssignmentIdentity lydia = new NpcMorphAssignmentIdentity("SKYRIM.ESM", "housecarlwhiterun");

        ProjectOutcome added = session.apply(NpcMorphAssignmentEdits.addSliderPresets(lydia,
                Arrays.asList("zulu", "ALPHA", "alpha")));

        assertInstanceOf(ChangedOutcome.class, added);
        assertEquals(Arrays.asList("alpha", "Zulu"),
                added.getSnapshot().getNpcMorphAssignments().getFirst().getSliderPresetNames());

        ProjectOutcome rejected = session.apply(NpcMorphAssignmentEdits.addSliderPresets(lydia,
                Arrays.asList("Alpha", "missing")));

        assertRejectedWithCode(rejected, ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND, added.getSnapshot());
        assertSame(added.getSnapshot(), session.getSnapshot());
    }

    /**
     * Verifies canonical plugin/editor ordering and truthful single and
     * filtered-batch NPC Morph Assignment removal behavior.
     */
    @Test
    void npcRemovalEditsPreserveCanonicalOrderingAndNoOps() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(NpcMorphAssignmentEdits.addNpc(npc("Zulu", "Skyrim.esm", "ZuluEditor")));
        session.apply(NpcMorphAssignmentEdits.addNpc(npc("Dawnguard", "Dawnguard.esm", "ZuluEditor")));
        session.apply(NpcMorphAssignmentEdits.addNpc(npc("Alpha", "skyrim.ESM", "AlphaEditor")));

        assertEquals(Arrays.asList("Dawnguard.esm/ZuluEditor", "skyrim.ESM/AlphaEditor",
                "Skyrim.esm/ZuluEditor"), npcIdentities(session.getSnapshot()));

        ProjectOutcome removed = session.apply(NpcMorphAssignmentEdits.removeNpc(
                new NpcMorphAssignmentIdentity("SKYRIM.ESM", "zulueditor")));
        ProjectOutcome missing = session.apply(NpcMorphAssignmentEdits.removeNpc(
                new NpcMorphAssignmentIdentity("Skyrim.esm", "Missing")));
        ProjectOutcome filtered = session.apply(NpcMorphAssignmentEdits.removeNpcs(Arrays.asList(
                new NpcMorphAssignmentIdentity("DAWNGUARD.ESM", "zulueditor"))));
        ProjectOutcome noMatches = session.apply(NpcMorphAssignmentEdits.removeNpcs(Arrays.asList(
                new NpcMorphAssignmentIdentity("Missing.esm", "Missing"))));

        assertInstanceOf(ChangedOutcome.class, removed);
        assertEquals(Arrays.asList("Dawnguard.esm/ZuluEditor", "skyrim.ESM/AlphaEditor"),
                npcIdentities(removed.getSnapshot()));
        assertNpcRejected(missing, ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_NOT_FOUND, removed.getSnapshot());
        assertInstanceOf(ChangedOutcome.class, filtered);
        assertEquals(Arrays.asList("skyrim.ESM/AlphaEditor"), npcIdentities(filtered.getSnapshot()));
        assertInstanceOf(UnchangedOutcome.class, noMatches);
        assertSame(filtered.getSnapshot(), noMatches.getSnapshot());
    }

    /**
     * Verifies that {@link ProjectSession#promoteNpcs(List)} rejects work before an
     * active Project exists (in both aggregate and per-row outcomes), returns an
     * unchanged clean snapshot for an empty selection, and rejects null inputs.
     */
    @Test
    void promoteNpcsRequiresActiveProjectAndEmptySelectionRemainsClean() {
        ProjectSession session = ProjectSession.create(emptySettings());
        ProjectSnapshot noProject = session.getSnapshot();

        NpcPromotionOutcome beforeActive = session.promoteNpcs(List.of(
                npc("Lydia", "Skyrim.esm", "HousecarlWhiterun"),
                npc("Serana", "Dawnguard.esm", "Serana")));
        assertInstanceOf(RejectedOutcome.class, beforeActive.getProjectOutcome());
        assertSame(noProject, beforeActive.getSnapshot());
        assertSame(noProject, session.getSnapshot());
        assertEquals(ProjectDiagnosticCodes.ACTIVE_PROJECT_REQUIRED,
                beforeActive.getProjectOutcome().getDiagnostics().getFirst().getCode());
        assertEquals("project",
                beforeActive.getProjectOutcome().getDiagnostics().getFirst().getSourceLocation().getElement()
                        .orElseThrow());
        assertEquals(2, beforeActive.getRowOutcomes().size());
        for (ProjectOutcome row : beforeActive.getRowOutcomes()) {
            assertInstanceOf(RejectedOutcome.class, row);
            assertSame(noProject, row.getSnapshot());
            assertEquals(ProjectDiagnosticCodes.ACTIVE_PROJECT_REQUIRED,
                    row.getDiagnostics().getFirst().getCode());
            assertEquals("project",
                    row.getDiagnostics().getFirst().getSourceLocation().getElement().orElseThrow());
        }

        NpcPromotionOutcome emptyBeforeActive = session.promoteNpcs(List.of());
        assertInstanceOf(RejectedOutcome.class, emptyBeforeActive.getProjectOutcome());
        assertSame(noProject, emptyBeforeActive.getSnapshot());
        assertTrue(emptyBeforeActive.getRowOutcomes().isEmpty());

        ProjectSnapshot clean = session.newProject().getSnapshot();
        NpcPromotionOutcome emptyOnClean = session.promoteNpcs(List.of());
        assertInstanceOf(UnchangedOutcome.class, emptyOnClean.getProjectOutcome());
        assertSame(clean, emptyOnClean.getSnapshot());
        assertSame(clean, session.getSnapshot());
        assertFalse(emptyOnClean.getSnapshot().isDirty());
        assertEquals(clean.getContentVersion(), emptyOnClean.getSnapshot().getContentVersion());
        assertTrue(emptyOnClean.getRowOutcomes().isEmpty());

        assertThrows(NullPointerException.class, () -> session.promoteNpcs(null));
        assertThrows(NullPointerException.class, () -> session.promoteNpcs(Arrays.asList(
                npc("Lydia", "Skyrim.esm", "HousecarlWhiterun"), null)));
    }

    /**
     * Verifies that {@link ProjectSession#promoteNpcs(List)} defensively copies the
     * caller's source list, publishes partial-success batches with ordered row
     * outcomes bound to the single final snapshot and one content-version bump, and
     * returns a rejected aggregate when zero rows are accepted.
     */
    @Test
    void promoteNpcsCommitsPartialSuccessOnceAndRejectsWhenZeroRowsAreAccepted() {
        ProjectSession session = ProjectSession.create(emptySettings());
        ProjectSnapshot clean = session.newProject().getSnapshot();

        // Zero accepted on a clean Project leaves it clean with an unchanged content version.
        NpcPromotionOutcome rejectedOnClean = session.promoteNpcs(List.of(
                new NpcMorphAssignmentSnapshot("Bad", "Skyrim.esm", "BadEditor", "NordRace", "000001",
                        List.of("Missing Preset"))));
        assertInstanceOf(RejectedOutcome.class, rejectedOnClean.getProjectOutcome());
        assertSame(clean, rejectedOnClean.getSnapshot());
        assertSame(clean, session.getSnapshot());
        assertFalse(rejectedOnClean.getSnapshot().isDirty());
        assertEquals(clean.getContentVersion(), rejectedOnClean.getSnapshot().getContentVersion());
        assertEquals(1, rejectedOnClean.getRowOutcomes().size());
        assertRejectedWithCode(rejectedOnClean.getRowOutcomes().getFirst(),
                ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND, clean);

        session.apply(SliderPresetEdits.create("Alpha"));
        session.apply(NpcMorphAssignmentEdits.addNpc(new NpcMorphAssignmentSnapshot(
                "Lydia", "Skyrim.esm", "HousecarlWhiterun", "NordRace", "000A2C94", List.of())));
        ProjectSnapshot beforeBatch = session.getSnapshot();
        ProjectContentVersion beforeVersion = beforeBatch.getContentVersion();

        List<NpcMorphAssignmentSnapshot> mutableBatch = new ArrayList<>(List.of(
                new NpcMorphAssignmentSnapshot("Beta", "Skyrim.esm", "BetaEditor", "NordRace", "00100001",
                        List.of("alpha")),
                npc("DuplicateExisting", "SKYRIM.ESM", "housecarlwhiterun"),
                new NpcMorphAssignmentSnapshot("UnknownPreset", "Skyrim.esm", "UnknownEditor", "NordRace", "00100002",
                        List.of("Missing Preset")),
                npc("DuplicateInBatch", "skyrim.ESM", "betaeditor"),
                new NpcMorphAssignmentSnapshot("Gamma", "Dawnguard.esm", "GammaEditor", "NordRace", "00100003",
                        List.of())));
        NpcPromotionOutcome promoted = session.promoteNpcs(mutableBatch);
        assertEquals(5, mutableBatch.size());
        mutableBatch.clear();

        ProjectSnapshot finalSnapshot = promoted.getSnapshot();
        assertInstanceOf(ChangedOutcome.class, promoted.getProjectOutcome());
        assertSame(finalSnapshot, session.getSnapshot());
        assertTrue(finalSnapshot.isDirty());
        assertEquals(beforeVersion.next(), finalSnapshot.getContentVersion());
        assertEquals(List.of("Dawnguard.esm/GammaEditor", "Skyrim.esm/BetaEditor", "Skyrim.esm/HousecarlWhiterun"),
                npcIdentities(finalSnapshot));
        assertEquals(List.of("Alpha"), npcAssignments(finalSnapshot, "BetaEditor"));
        assertEquals(List.of("100001"), finalSnapshot.getNpcMorphAssignments().stream()
                .filter(item -> item.getEditorId().equals("BetaEditor"))
                .map(NpcMorphAssignmentSnapshot::getFormId).toList());

        List<ProjectDiagnostic> aggregateDiagnostics = promoted.getProjectOutcome().getDiagnostics();
        assertEquals(List.of(
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_DUPLICATE,
                ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_DUPLICATE),
                aggregateDiagnostics.stream().map(ProjectDiagnostic::getCode).toList());

        List<ProjectOutcome> rows = promoted.getRowOutcomes();
        assertEquals(5, rows.size());
        assertThrows(UnsupportedOperationException.class, rows::clear);
        for (ProjectOutcome row : rows)
            assertSame(finalSnapshot, row.getSnapshot());
        assertInstanceOf(ChangedOutcome.class, rows.get(0));
        assertTrue(rows.get(0).getDiagnostics().isEmpty());
        assertNpcRejected(rows.get(1), ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_DUPLICATE, finalSnapshot);
        assertRejectedWithCode(rows.get(2), ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND, finalSnapshot);
        assertNpcRejected(rows.get(3), ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_DUPLICATE, finalSnapshot);
        assertInstanceOf(ChangedOutcome.class, rows.get(4));
        assertTrue(rows.get(4).getDiagnostics().isEmpty());

        // A batch where every row fails duplication, unknown Slider Preset, or field validation rejects as a whole.
        NpcPromotionOutcome allRejected = session.promoteNpcs(List.of(
                npc("AlreadyPresent", "SKYRIM.ESM", "betaeditor"),
                new NpcMorphAssignmentSnapshot("NoPreset", "Skyrim.esm", "NoPreset", "NordRace", "00100004",
                        List.of("Missing Preset")),
                new NpcMorphAssignmentSnapshot("BadForm", "Skyrim.esm", "BadForm", "NordRace", "ZZ000001",
                        List.of())));
        assertInstanceOf(RejectedOutcome.class, allRejected.getProjectOutcome());
        assertSame(finalSnapshot, allRejected.getSnapshot());
        assertSame(finalSnapshot, session.getSnapshot());
        assertEquals(finalSnapshot.getContentVersion(), allRejected.getSnapshot().getContentVersion());
        assertEquals(List.of(
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_DUPLICATE,
                ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_FORM_ID_INVALID),
                allRejected.getProjectOutcome().getDiagnostics().stream().map(ProjectDiagnostic::getCode).toList());
        assertEquals(3, allRejected.getRowOutcomes().size());
        assertNpcRejected(allRejected.getRowOutcomes().get(0),
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_DUPLICATE, finalSnapshot);
        assertRejectedWithCode(allRejected.getRowOutcomes().get(1),
                ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND, finalSnapshot);
        assertNpcRejected(allRejected.getRowOutcomes().get(2),
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_FORM_ID_INVALID, finalSnapshot);
    }

    /**
     * Verifies that {@link ProjectSession#promoteNpcs(List)} enforces NPC field
     * validation before normalization, trims values with display-name fallback,
     * and ensures rejected rows do not reserve an identity for later valid rows.
     */
    @Test
    void promoteNpcsValidatesFieldsNormalizesValuesAndDoesNotReserveRejectedIdentities() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Alpha"));
        session.apply(NpcMorphAssignmentEdits.addNpc(new NpcMorphAssignmentSnapshot(
                "Lydia", "Skyrim.esm", "HousecarlWhiterun", "NordRace", "000A2C94", List.of())));
        ProjectSnapshot before = session.getSnapshot();

        List<NpcMorphAssignmentSnapshot> invalidFields = List.of(
                new NpcMorphAssignmentSnapshot("A", " ", "Ed1", "NordRace", "000001", List.of()),
                new NpcMorphAssignmentSnapshot("A", "Skyrim.esm", " ", "NordRace", "000001", List.of()),
                new NpcMorphAssignmentSnapshot("A", "Skyrim.esm", "Ed3", " ", "000001", List.of()),
                new NpcMorphAssignmentSnapshot("A", "Skyrim.esm", "Ed4", "NordRace", " ", List.of()),
                new NpcMorphAssignmentSnapshot("A", "A|B.esp", "Ed5", "NordRace", "000001", List.of()),
                new NpcMorphAssignmentSnapshot("A", "A=B.esp", "Ed6", "NordRace", "000001", List.of()),
                new NpcMorphAssignmentSnapshot("A", "A\nB.esp", "Ed7", "NordRace", "000001", List.of()),
                new NpcMorphAssignmentSnapshot("A", "Skyrim.esm", "Ed8", "NordRace", "ZZ000001", List.of()),
                new NpcMorphAssignmentSnapshot("A", "Skyrim.esm", "Ed9", "NordRace", "not-hex", List.of()),
                new NpcMorphAssignmentSnapshot("A", "Skyrim.esm", "Ed10", "NordRace", "00000A2C94", List.of()));
        List<String> expectedCodes = List.of(
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_PLUGIN_INVALID,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_PLUGIN_INVALID,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_PLUGIN_INVALID,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_FORM_ID_INVALID,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_FORM_ID_INVALID,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_FORM_ID_INVALID);

        NpcPromotionOutcome fieldRejected = session.promoteNpcs(invalidFields);
        assertInstanceOf(RejectedOutcome.class, fieldRejected.getProjectOutcome());
        assertSame(before, fieldRejected.getSnapshot());
        assertSame(before, session.getSnapshot());
        assertEquals(expectedCodes, fieldRejected.getProjectOutcome().getDiagnostics().stream()
                .map(ProjectDiagnostic::getCode).toList());
        for (int index = 0; index < expectedCodes.size(); index++)
            assertNpcRejected(fieldRejected.getRowOutcomes().get(index), expectedCodes.get(index), before);

        // Rejected rows (field invalid or unknown Slider Preset) must not block a later valid row for the same NPC.
        NpcPromotionOutcome normalized = session.promoteNpcs(List.of(
                new NpcMorphAssignmentSnapshot("  ", " Skyrim.esm ", " HousecarlWhiterun ",
                        " NordRace ", "000A2C94", List.of()),
                new NpcMorphAssignmentSnapshot("Aela Bad Form", "Skyrim.esm", "Aela",
                        "NordRace", "ZZ01A696", List.of("alpha")),
                new NpcMorphAssignmentSnapshot("Aela Bad Preset", "Skyrim.esm", "Aela",
                        "NordRace", "0001A696", List.of("Missing")),
                new NpcMorphAssignmentSnapshot("  ", " Skyrim.esm ", " Aela ",
                        " NordRace ", "0001A696", List.of("alpha")),
                new NpcMorphAssignmentSnapshot("Aela Duplicate", "SKYRIM.ESM", "aela",
                        "NordRace", "0001A696", List.of())));

        ProjectSnapshot after = normalized.getSnapshot();
        assertInstanceOf(ChangedOutcome.class, normalized.getProjectOutcome());
        assertSame(after, session.getSnapshot());
        assertEquals(5, normalized.getRowOutcomes().size());
        assertNpcRejected(normalized.getRowOutcomes().get(0),
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_DUPLICATE, after);
        assertNpcRejected(normalized.getRowOutcomes().get(1),
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_FORM_ID_INVALID, after);
        assertRejectedWithCode(normalized.getRowOutcomes().get(2),
                ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND, after);
        assertInstanceOf(ChangedOutcome.class, normalized.getRowOutcomes().get(3));
        assertSame(after, normalized.getRowOutcomes().get(3).getSnapshot());
        assertTrue(normalized.getRowOutcomes().get(3).getDiagnostics().isEmpty());
        assertNpcRejected(normalized.getRowOutcomes().get(4),
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_DUPLICATE, after);

        NpcMorphAssignmentSnapshot aela = after.getNpcMorphAssignments().getFirst();
        assertEquals("Unnamed (Aela)", aela.getDisplayName());
        assertEquals("Skyrim.esm", aela.getPluginName());
        assertEquals("Aela", aela.getEditorId());
        assertEquals("NordRace", aela.getRace());
        assertEquals("1A696", aela.getFormId());
        assertEquals(List.of("Alpha"), aela.getSliderPresetNames());
    }

    /**
     * Verifies that fill-empty consumes explicit caller-owned choices, preserves
     * non-empty NPCs, and rejects a mixed-validity choice set without partial fill.
     */
    @Test
    void fillEmptyUsesExplicitChoicesAndPublishesAtomically() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Alpha"));
        session.apply(SliderPresetEdits.create("beta"));
        session.apply(NpcMorphAssignmentEdits.addNpc(npc("First", "Skyrim.esm", "FirstEditor")));
        session.apply(NpcMorphAssignmentEdits.addNpc(npc("Second", "Skyrim.esm", "SecondEditor")));
        session.apply(NpcMorphAssignmentEdits.addNpc(new NpcMorphAssignmentSnapshot("Occupied", "Skyrim.esm",
                "OccupiedEditor", "NordRace", "100003", Arrays.asList("Alpha"))));
        List<NpcSliderPresetChoice> callerChoices = new ArrayList<>(Arrays.asList(
                new NpcSliderPresetChoice(new NpcMorphAssignmentIdentity("SKYRIM.ESM", "firsteditor"), "BETA"),
                new NpcSliderPresetChoice(new NpcMorphAssignmentIdentity("Skyrim.esm", "occupiededitor"), "beta"),
                new NpcSliderPresetChoice(new NpcMorphAssignmentIdentity("Skyrim.esm", "secondeditor"), "alpha")));
        ProjectEdit fillRequest = NpcMorphAssignmentEdits.fillEmpty(callerChoices);
        callerChoices.clear();

        ProjectOutcome filled = session.apply(fillRequest);

        assertInstanceOf(ChangedOutcome.class, filled);
        assertEquals(Arrays.asList("beta"), npcAssignments(filled.getSnapshot(), "FirstEditor"));
        assertEquals(Arrays.asList("Alpha"), npcAssignments(filled.getSnapshot(), "OccupiedEditor"));
        assertEquals(Arrays.asList("Alpha"), npcAssignments(filled.getSnapshot(), "SecondEditor"));

        ProjectOutcome noEligible = session.apply(NpcMorphAssignmentEdits.fillEmpty(Arrays.asList(
                new NpcSliderPresetChoice(new NpcMorphAssignmentIdentity("Skyrim.esm", "firsteditor"), "Alpha"))));
        assertInstanceOf(UnchangedOutcome.class, noEligible);
        assertSame(filled.getSnapshot(), noEligible.getSnapshot());

        session.apply(NpcMorphAssignmentEdits.addNpc(npc("Third", "Skyrim.esm", "ThirdEditor")));
        session.apply(NpcMorphAssignmentEdits.addNpc(npc("Fourth", "Skyrim.esm", "FourthEditor")));
        ProjectSnapshot beforeRejectedFill = session.getSnapshot();
        ProjectOutcome rejected = session.apply(NpcMorphAssignmentEdits.fillEmpty(Arrays.asList(
                new NpcSliderPresetChoice(new NpcMorphAssignmentIdentity("Skyrim.esm", "thirdeditor"), "Alpha"),
                new NpcSliderPresetChoice(new NpcMorphAssignmentIdentity("Skyrim.esm", "fourtheditor"),
                        "Missing Preset"))));

        assertInstanceOf(RejectedOutcome.class, rejected);
        assertSame(beforeRejectedFill, rejected.getSnapshot());
        assertSame(beforeRejectedFill, session.getSnapshot());
        assertTrue(npcAssignments(rejected.getSnapshot(), "ThirdEditor").isEmpty());
        assertTrue(npcAssignments(rejected.getSnapshot(), "FourthEditor").isEmpty());
    }

    /**
     * Verifies that Slider Preset rename, delete, and bulk delete cascades repair
     * NPC Morph Assignment relationships while retaining NPC metadata and leaving
     * the independent source value unchanged.
     */
    @Test
    void sliderPresetRenameDeleteAndDeleteAllCascadeToNpcAssignmentsOnly() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Alpha"));
        session.apply(SliderPresetEdits.create("beta"));
        NpcMorphAssignmentSnapshot source = new NpcMorphAssignmentSnapshot("Lydia", "Skyrim.esm",
                "HousecarlWhiterun", "NordRace", "A2C94", Arrays.asList("Alpha", "beta"));
        session.apply(NpcMorphAssignmentEdits.addNpc(source));

        ProjectOutcome renamed = session.apply(SliderPresetEdits.rename("ALPHA", " Gamma "));

        assertInstanceOf(ChangedOutcome.class, renamed);
        assertEquals(Arrays.asList("beta", "Gamma"), npcAssignments(renamed.getSnapshot(), "HousecarlWhiterun"));
        NpcMorphAssignmentSnapshot retained = renamed.getSnapshot().getNpcMorphAssignments().getFirst();
        assertEquals("Lydia", retained.getDisplayName());
        assertEquals("NordRace", retained.getRace());
        assertEquals("A2C94", retained.getFormId());
        assertEquals(Arrays.asList("Alpha", "beta"), source.getSliderPresetNames());

        ProjectOutcome deleted = session.apply(SliderPresetEdits.delete("gamma"));
        assertInstanceOf(ChangedOutcome.class, deleted);
        assertEquals(Arrays.asList("beta"), npcAssignments(deleted.getSnapshot(), "HousecarlWhiterun"));
        assertEquals(Arrays.asList("Alpha", "beta"), source.getSliderPresetNames());

        ProjectOutcome bulkDeleted = session.apply(SliderPresetEdits.deleteAll(List.of("beta")));
        assertInstanceOf(ChangedOutcome.class, bulkDeleted);
        assertEquals(1, bulkDeleted.getSnapshot().getNpcMorphAssignments().size());
        assertTrue(npcAssignments(bulkDeleted.getSnapshot(), "HousecarlWhiterun").isEmpty());
        assertEquals(Arrays.asList("Alpha", "beta"), source.getSliderPresetNames());
    }

    /**
     * Verifies that known NPC edits require an active Project and that empty bulk
     * actions preserve the canonical clean New Project snapshot.
     */
    @Test
    void npcEditsRequireActiveProjectAndEmptyBulkActionsRemainClean() {
        ProjectSession session = ProjectSession.create(emptySettings());
        ProjectSnapshot noProject = session.getSnapshot();

        ProjectOutcome beforeActiveProject = session.apply(
                NpcMorphAssignmentEdits.removeNpcs(Collections.<NpcMorphAssignmentIdentity>emptyList()));

        assertInstanceOf(RejectedOutcome.class, beforeActiveProject);
        assertSame(noProject, beforeActiveProject.getSnapshot());
        assertEquals(ProjectDiagnosticCodes.ACTIVE_PROJECT_REQUIRED,
                beforeActiveProject.getDiagnostics().getFirst().getCode());

        ProjectSnapshot clean = session.newProject().getSnapshot();
        List<ProjectOutcome> noOps = Arrays.asList(
                session.apply(NpcMorphAssignmentEdits.removeNpcs(Collections.<NpcMorphAssignmentIdentity>emptyList())),
                session.apply(NpcMorphAssignmentEdits.fillEmpty(Collections.<NpcSliderPresetChoice>emptyList())));

        for (ProjectOutcome outcome : noOps) {
            assertInstanceOf(UnchangedOutcome.class, outcome);
            assertSame(clean, outcome.getSnapshot());
            assertFalse(outcome.getSnapshot().isDirty());
        }
        assertSame(clean, session.getSnapshot());
    }

    /**
     * Verifies structured rejection and exact snapshot preservation for unresolved
     * NPC and Slider Preset endpoints supplied to explicit NPC edits.
     */
    @Test
    void invalidNpcEditEndpointsRejectWithoutChangingProjectState() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Alpha"));
        session.apply(NpcMorphAssignmentEdits.addNpc(npc("Lydia", "Skyrim.esm", "HousecarlWhiterun")));
        ProjectSnapshot before = session.getSnapshot();

        ProjectOutcome missingNpc = session.apply(NpcMorphAssignmentEdits.addSliderPreset(
                new NpcMorphAssignmentIdentity("Missing.esm", "MissingEditor"), "Alpha"));
        ProjectOutcome missingPreset = session.apply(NpcMorphAssignmentEdits.addSliderPreset(
                new NpcMorphAssignmentIdentity("Skyrim.esm", "HousecarlWhiterun"), "Missing Preset"));
        ProjectOutcome invalidSourceAssignments = session.apply(NpcMorphAssignmentEdits.addNpc(
                new NpcMorphAssignmentSnapshot("Bad", "Skyrim.esm", "BadEditor", "NordRace", "100006",
                        Arrays.asList("Missing Preset"))));

        assertNpcRejected(missingNpc, ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_NOT_FOUND, before);
        assertInstanceOf(RejectedOutcome.class, missingPreset);
        assertSame(before, missingPreset.getSnapshot());
        assertEquals(ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND,
                missingPreset.getDiagnostics().getFirst().getCode());
        assertInstanceOf(RejectedOutcome.class, invalidSourceAssignments);
        assertSame(before, invalidSourceAssignments.getSnapshot());
        assertEquals(ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND,
                invalidSourceAssignments.getDiagnostics().getFirst().getCode());
        assertSame(before, session.getSnapshot());
    }

    /**
     * Verifies that Slider Preset rename publishes the catalog and all Custom Morph
     * Target relationships together with canonical display names and ordering.
     */
    @Test
    void renamingSliderPresetCascadesToEveryCustomMorphTargetRelationship() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Alpha"));
        session.apply(SliderPresetEdits.create("beta"));
        session.apply(CustomMorphTargetEdits.create("Zeta|Female"));
        session.apply(CustomMorphTargetEdits.create("All|Male"));
        session.apply(CustomMorphTargetEdits.addSliderPreset("Zeta|Female", "Alpha"));
        session.apply(CustomMorphTargetEdits.addSliderPreset("All|Male", "Alpha"));
        session.apply(CustomMorphTargetEdits.addSliderPreset("All|Male", "beta"));

        ProjectOutcome renamed = session.apply(SliderPresetEdits.rename("ALPHA", " Gamma "));
        ProjectSnapshot snapshot = renamed.getSnapshot();

        assertInstanceOf(ChangedOutcome.class, renamed);
        assertEquals(Arrays.asList("beta", "Gamma"), sliderPresetNames(snapshot));
        assertEquals(Arrays.asList("All|Male", "Zeta|Female"), customMorphTargetNames(snapshot));
        assertEquals(Arrays.asList("beta", "Gamma"),
                snapshot.getCustomMorphTargets().getFirst().getSliderPresetNames());
        assertEquals(Arrays.asList("Gamma"),
                snapshot.getCustomMorphTargets().get(1).getSliderPresetNames());
        assertSame(snapshot, session.getSnapshot());
        assertTrue(snapshot.isDirty());
    }

    /**
     * Verifies that Slider Preset single and bulk delete operations remove every
     * affected Custom Morph Target relationship in the same published snapshot.
     */
    @Test
    void deletingAndBulkDeletingSliderPresetsCascadeToEveryCustomMorphTargetRelationship() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Alpha"));
        session.apply(SliderPresetEdits.create("beta"));
        session.apply(CustomMorphTargetEdits.create("All|Female"));
        session.apply(CustomMorphTargetEdits.create("All|Male"));
        session.apply(CustomMorphTargetEdits.addSliderPreset("All|Female", "Alpha"));
        session.apply(CustomMorphTargetEdits.addSliderPreset("All|Female", "beta"));
        session.apply(CustomMorphTargetEdits.addSliderPreset("All|Male", "Alpha"));

        ProjectOutcome deleted = session.apply(SliderPresetEdits.delete("ALPHA"));
        ProjectSnapshot afterDelete = deleted.getSnapshot();

        assertInstanceOf(ChangedOutcome.class, deleted);
        assertEquals(Arrays.asList("beta"), sliderPresetNames(afterDelete));
        assertEquals(Arrays.asList("beta"),
                afterDelete.getCustomMorphTargets().getFirst().getSliderPresetNames());
        assertTrue(afterDelete.getCustomMorphTargets().get(1).getSliderPresetNames().isEmpty());

        ProjectOutcome bulkDeleted = session.apply(SliderPresetEdits.deleteAll(List.of("beta")));
        ProjectSnapshot afterBulkDelete = bulkDeleted.getSnapshot();

        assertInstanceOf(ChangedOutcome.class, bulkDeleted);
        assertTrue(afterBulkDelete.getSliderPresets().isEmpty());
        assertTrue(afterBulkDelete.getCustomMorphTargets().getFirst().getSliderPresetNames().isEmpty());
        assertTrue(afterBulkDelete.getCustomMorphTargets().get(1).getSliderPresetNames().isEmpty());
        assertSame(afterBulkDelete, session.getSnapshot());
    }

    /**
     * Verifies that UUNP and slider-choice edits preserve every stored value,
     * order choices canonically, and report repeated values as no-ops. Effective
     * values are the one exception: they always derive from the stored endpoints
     * and the Slider Preset's mode, so a caller-supplied divergent pair is replaced
     * by the mode's Slider settings rather than published.
     */
    @Test
    void uunpAndSliderChoiceEditsPreserveImmutableValueSemantics() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Alpha"));
        // The 30/70 effective pair deliberately disagrees with the absent stored endpoints.
        SliderChoiceSnapshot waist = new SliderChoiceSnapshot("Waist", true, null, null, 30, 70, 25, 75, true);
        SliderChoiceSnapshot arms = new SliderChoiceSnapshot("Arms", false, Integer.valueOf(10),
                Integer.valueOf(90), 10, 90, 0, 100, false);

        ProjectOutcome uunp = session.apply(SliderPresetEdits.setUunp("Alpha", true));
        ProjectOutcome firstChoice = session.apply(SliderPresetEdits.setSliderChoice("Alpha", waist));
        ProjectOutcome secondChoice = session.apply(SliderPresetEdits.setSliderChoice("Alpha", arms));
        ProjectSnapshot changed = secondChoice.getSnapshot();

        assertInstanceOf(ChangedOutcome.class, uunp);
        assertInstanceOf(ChangedOutcome.class, firstChoice);
        assertInstanceOf(ChangedOutcome.class, secondChoice);
        SliderPresetSnapshot preset = changed.getSliderPresets().getFirst();
        assertTrue(preset.isUunp());
        assertEquals(Arrays.asList("Arms", "Waist"), sliderChoiceNames(preset));
        SliderChoiceSnapshot exposedWaist = preset.getSliderChoices().get(1);
        assertFalse(exposedWaist.getStoredSmallValue().isPresent());
        assertFalse(exposedWaist.getStoredBigValue().isPresent());
        // With empty Settings an unconfigured UUNP default resolves to zero on both endpoints.
        assertEquals(0, exposedWaist.getEffectiveSmallValue());
        assertEquals(0, exposedWaist.getEffectiveBigValue());
        assertEquals(25, exposedWaist.getPercentageMinimum());
        assertEquals(75, exposedWaist.getPercentageMaximum());
        assertTrue(exposedWaist.isMissingDefault());

        ProjectOutcome unchangedUunp = session.apply(SliderPresetEdits.setUunp("Alpha", true));
        ProjectOutcome unchangedChoice = session.apply(SliderPresetEdits.setSliderChoice("Alpha", waist));

        assertInstanceOf(UnchangedOutcome.class, unchangedUunp);
        assertSame(changed, unchangedUunp.getSnapshot());
        assertInstanceOf(UnchangedOutcome.class, unchangedChoice);
        assertSame(changed, unchangedChoice.getSnapshot());
        assertTrue(changed.isDirty());
    }

    /**
     * Verifies that duplication copies the complete Slider Preset value under a new
     * logical name and that later source edits cannot alter the duplicate.
     */
    @Test
    void duplicatingSliderPresetCopiesValuesWithoutSharingLaterEdits() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Alpha"));
        session.apply(SliderPresetEdits.setUunp("Alpha", true));
        SliderChoiceSnapshot waist = new SliderChoiceSnapshot("Waist", true, null, null, 30, 70, 25, 75, true);
        session.apply(SliderPresetEdits.setSliderChoice("Alpha", waist));

        ProjectOutcome duplicated = session.apply(SliderPresetEdits.duplicate("alpha", " beta "));
        ProjectSnapshot duplicatedSnapshot = duplicated.getSnapshot();

        assertInstanceOf(ChangedOutcome.class, duplicated);
        assertEquals(Arrays.asList("Alpha", "beta"), sliderPresetNames(duplicatedSnapshot));
        SliderPresetSnapshot source = duplicatedSnapshot.getSliderPresets().getFirst();
        SliderPresetSnapshot copy = duplicatedSnapshot.getSliderPresets().get(1);
        assertNotSame(source, copy);
        assertTrue(copy.isUunp());
        assertEquals(Arrays.asList("Waist"), sliderChoiceNames(copy));
        assertTrue(copy.getSliderChoices().getFirst().isMissingDefault());

        ProjectSnapshot afterSourceEdit = session.apply(SliderPresetEdits.setUunp("Alpha", false)).getSnapshot();

        assertFalse(afterSourceEdit.getSliderPresets().getFirst().isUunp());
        assertTrue(afterSourceEdit.getSliderPresets().get(1).isUunp());
    }

    /**
     * Verifies that rename retains the logical Slider Preset payload and that full
     * updates normalize names, reorder the catalog, and detect semantic no-ops.
     */
    @Test
    void renamingAndUpdatingSliderPresetsRetainsIdentityAndCanonicalOrder() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("bravo"));
        session.apply(SliderPresetEdits.create("delta"));
        session.apply(SliderPresetEdits.setUunp("bravo", true));
        SliderChoiceSnapshot waist = new SliderChoiceSnapshot("Waist", true, Integer.valueOf(20),
                Integer.valueOf(80), 20, 80, 10, 90, false);
        session.apply(SliderPresetEdits.setSliderChoice("bravo", waist));

        ProjectOutcome caseOnly = session.apply(SliderPresetEdits.rename("BRAVO", "BRAVO"));
        ProjectOutcome reordered = session.apply(SliderPresetEdits.rename("delta", " Alpha "));

        assertInstanceOf(ChangedOutcome.class, caseOnly);
        assertEquals("BRAVO", caseOnly.getSnapshot().getSliderPresets().getFirst().getName());
        assertTrue(caseOnly.getSnapshot().getSliderPresets().getFirst().isUunp());
        assertEquals(Arrays.asList("Waist"),
                sliderChoiceNames(caseOnly.getSnapshot().getSliderPresets().getFirst()));
        assertInstanceOf(ChangedOutcome.class, reordered);
        assertEquals(Arrays.asList("Alpha", "BRAVO"), sliderPresetNames(reordered.getSnapshot()));

        ProjectOutcome unchangedRename = session.apply(SliderPresetEdits.rename("alpha", " Alpha "));
        assertInstanceOf(UnchangedOutcome.class, unchangedRename);
        assertSame(reordered.getSnapshot(), unchangedRename.getSnapshot());

        SliderChoiceSnapshot arms = new SliderChoiceSnapshot("Arms", false, Integer.valueOf(5),
                Integer.valueOf(95), 5, 95, 0, 100, false);
        SliderPresetSnapshot replacement = new SliderPresetSnapshot(" charlie ", false,
                Arrays.asList(waist, arms));
        ProjectOutcome updated = session.apply(SliderPresetEdits.update("bravo", replacement));

        assertInstanceOf(ChangedOutcome.class, updated);
        assertEquals(Arrays.asList("Alpha", "charlie"), sliderPresetNames(updated.getSnapshot()));
        SliderPresetSnapshot updatedPreset = updated.getSnapshot().getSliderPresets().get(1);
        assertFalse(updatedPreset.isUunp());
        assertEquals(Arrays.asList("Arms", "Waist"), sliderChoiceNames(updatedPreset));

        SliderPresetSnapshot sameReplacement = new SliderPresetSnapshot("charlie", false,
                Arrays.asList(arms, waist));
        ProjectOutcome unchangedUpdate = session.apply(SliderPresetEdits.update("CHARLIE", sameReplacement));
        assertInstanceOf(UnchangedOutcome.class, unchangedUpdate);
        assertSame(updated.getSnapshot(), unchangedUpdate.getSnapshot());
    }

    /**
     * Verifies that Slider Preset deletion updates only an existing catalog and
     * preserves the exact prior snapshot for absent targets.
     */
    @Test
    void deletingSliderPresetsReportsTruthfulOutcomes() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Alpha"));
        session.apply(SliderPresetEdits.create("beta"));

        ProjectOutcome deleted = session.apply(SliderPresetEdits.delete("ALPHA"));
        assertInstanceOf(ChangedOutcome.class, deleted);
        assertEquals(Arrays.asList("beta"), sliderPresetNames(deleted.getSnapshot()));
        assertTrue(deleted.getSnapshot().isDirty());

        ProjectOutcome missing = session.apply(SliderPresetEdits.delete("missing"));
        assertRejectedWithCode(missing, ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND,
                deleted.getSnapshot());
    }

    /**
     * Bulk deletion resolves and removes repeated case-insensitive identities once while cascading relationships.
     */
    @Test
    void bulkSliderPresetDeletionDeduplicatesCanonicalIdentities() {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Alpha"));
        session.apply(SliderPresetEdits.create("Beta"));
        session.apply(CustomMorphTargetEdits.create("All|Female", Arrays.asList("Alpha", "Beta")));

        ProjectOutcome deleted = assertDoesNotThrow(
                () -> session.apply(SliderPresetEdits.deleteAll(Arrays.asList("Alpha", "alpha"))));

        assertInstanceOf(ChangedOutcome.class, deleted);
        assertEquals(Arrays.asList("Beta"), sliderPresetNames(deleted.getSnapshot()));
        assertEquals(Arrays.asList("Beta"),
                deleted.getSnapshot().getCustomMorphTargets().getFirst().getSliderPresetNames());
        assertSame(deleted.getSnapshot(), session.getSnapshot());
    }

    /**
     * Verifies that a recognized catalog edit cannot manufacture active state before
     * New Project or Open and reports the lifecycle problem without throwing.
     */
    @Test
    void sliderPresetEditBeforeActiveProjectReturnsStructuredRejection() {
        ProjectSession session = ProjectSession.create(emptySettings());
        ProjectSnapshot before = session.getSnapshot();

        ProjectOutcome outcome = session.apply(SliderPresetEdits.create("Alpha"));

        assertInstanceOf(RejectedOutcome.class, outcome);
        assertSame(before, outcome.getSnapshot());
        assertSame(before, session.getSnapshot());
        assertFalse(before.isDirty());
        assertEquals(ProjectDiagnosticCodes.ACTIVE_PROJECT_REQUIRED,
                outcome.getDiagnostics().getFirst().getCode());
        assertEquals("project", outcome.getDiagnostics().getFirst().getSourceLocation().getElement().get());
    }

    /**
     * Locks the exact external seam and implementation dependencies so no parallel
     * storage interface, legacy mutable Project type, or JavaFX type can reappear.
     *
     * @throws Exception when the contract or implementation bytecode cannot be inspected
     */
    @Test
    void projectSessionContractIsExactAndJavaFxFree() throws Exception {
        Method create = ProjectSession.class.getMethod("create", Supplier.class);
        assertTrue(Modifier.isStatic(create.getModifiers()),
                "ProjectSession.create must be a static factory on ProjectSession");
        assertEquals(ProjectSession.class, create.getReturnType());
        assertEquals(ProjectSnapshot.class, ProjectSession.class.getMethod("getSnapshot").getReturnType());
        assertOutcomeMethod("newProject");
        assertOutcomeMethod("open", Path.class);
        assertOutcomeMethod("save");
        assertOutcomeMethod("saveAs", Path.class);
        assertOutcomeMethod("apply", ProjectEdit.class);
        assertEquals(NpcPromotionOutcome.class,
                ProjectSession.class.getMethod("promoteNpcs", List.class).getReturnType());
        assertEquals(SliderPresetImportOutcome.class,
                ProjectSession.class.getMethod("importSliderPresets", List.class).getReturnType());
        assertEquals(ProjectOutcome.class, Arrays.stream(ProjectSession.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("refreshSettings"))
                .map(Method::getReturnType)
                .findFirst().orElse(null));

        Set<String> methodNames = new HashSet<>();
        for (Method method : ProjectSession.class.getDeclaredMethods()) {
            methodNames.add(method.getName());
            assertExternalType(method.getGenericReturnType());
            for (Type parameterType : method.getGenericParameterTypes())
                assertExternalType(parameterType);
        }
        assertEquals(new HashSet<>(Arrays.asList("create", "getSnapshot", "newProject", "open", "save", "saveAs",
                "importSliderPresets", "refreshSettings", "apply", "promoteNpcs")), methodNames);

        Class<?> implementation = ProjectSession.create(emptySettings()).getClass();
        assertFalse(Modifier.isPublic(implementation.getModifiers()),
                "ProjectSession implementation must remain hidden behind the external seam");
        for (Field field : implementation.getDeclaredFields())
            assertExternalType(field.getGenericType());
        for (Constructor<?> constructor : implementation.getDeclaredConstructors()) {
            for (Type parameterType : constructor.getGenericParameterTypes())
                assertExternalType(parameterType);
        }
        for (Method method : implementation.getDeclaredMethods()) {
            assertExternalType(method.getGenericReturnType());
            for (Type parameterType : method.getGenericParameterTypes())
                assertExternalType(parameterType);
        }
        assertClassDoesNotReferenceJavaFx(implementation);
    }

    /**
     * Locks ProjectSnapshot collections to read-only element types with no public mutation routes.
     *
     * @throws Exception when a required collection getter is absent
     */
    @Test
    void projectSnapshotCollectionsExposeOnlyImmutableSnapshotValues() throws Exception {
        assertImmutableSnapshotGetter("getSliderPresets", SliderPresetSnapshot.class,
                "getName", "getSliderChoices", "isUunp");
        assertImmutableSnapshotGetter("getCustomMorphTargets", CustomMorphTargetSnapshot.class,
                "getName", "getSliderPresetNames");
        assertImmutableSnapshotGetter("getNpcMorphAssignments", NpcMorphAssignmentSnapshot.class,
                "getDisplayName", "getEditorId", "getFormId", "getPluginName", "getRace",
                "getSliderPresetNames");
    }

    /**
     * Proves that worker-thread operations and readers observe only a complete,
     * atomically published New Project snapshot.
     *
     * @throws Exception when a worker cannot complete within the test deadline
     */
    @Test
    void workerThreadsObserveOnlyAtomicProjectSnapshots() throws Exception {
        ProjectSession session = ProjectSession.create(emptySettings());
        ProjectSnapshot before = session.getSnapshot();
        int workerCount = 8;
        int iterations = 250;
        ExecutorService executor = Executors.newFixedThreadPool(workerCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<List<ProjectSnapshot>>> futures = new ArrayList<>();

        try {
            for (int worker = 0; worker < workerCount; worker++) {
                final boolean invokeOperation = worker % 2 == 0;
                Callable<List<ProjectSnapshot>> task = () -> {
                    start.await();
                    List<ProjectSnapshot> observed = new ArrayList<>();
                    for (int iteration = 0; iteration < iterations; iteration++) {
                        ProjectSnapshot snapshot = invokeOperation ? session.newProject().getSnapshot()
                                : session.getSnapshot();
                        observed.add(snapshot);
                    }
                    return observed;
                };
                futures.add(executor.submit(task));
            }

            start.countDown();
            for (Future<List<ProjectSnapshot>> future : futures) {
                for (ProjectSnapshot snapshot : future.get(10, TimeUnit.SECONDS)) {
                    ProjectSnapshot after = session.getSnapshot();
                    assertTrue(snapshot == before || snapshot == after,
                            "Observed a snapshot outside the complete pre/post-operation states");
                }
            }
            ProjectSnapshot after = session.getSnapshot();
            assertNotSame(before, after);
            assertEquals(ProjectLifecycleStatus.NO_PROJECT, before.getLifecycleStatus());
            assertCompleteNewProject(after);
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    /**
     * Races readers against repeated public rename edits and proves every observed
     * snapshot contains one whole referential cascade across both relationship kinds.
     *
     * @throws Exception when a worker cannot complete within the test deadline
     */
    @Test
    void readersObserveWholeRelationshipCascadeSnapshots() throws Exception {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        session.apply(SliderPresetEdits.create("Alpha"));
        session.apply(CustomMorphTargetEdits.create("All|Female", Collections.singletonList("Alpha")));
        session.apply(NpcMorphAssignmentEdits.addNpc(new NpcMorphAssignmentSnapshot("Aela", "Skyrim.esm",
                "FemaleNord", "NordRace", "1A696", Collections.singletonList("Alpha"))));

        int readerCount = 6;
        int renameCount = 200;
        int readsPerWorker = 1000;
        ExecutorService executor = Executors.newFixedThreadPool(readerCount + 1);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<List<ProjectSnapshot>>> readers = new ArrayList<>();

        try {
            Future<Void> writer = executor.submit(() -> {
                start.await();
                String currentName = "Alpha";
                for (int iteration = 0; iteration < renameCount; iteration++) {
                    String nextName = currentName.equals("Alpha") ? "Beta" : "Alpha";
                    ProjectOutcome outcome = session.apply(SliderPresetEdits.rename(currentName, nextName));
                    assertInstanceOf(ChangedOutcome.class, outcome);
                    currentName = nextName;
                }
                return null;
            });
            for (int reader = 0; reader < readerCount; reader++) {
                readers.add(executor.submit(() -> {
                    start.await();
                    List<ProjectSnapshot> observed = new ArrayList<>();
                    for (int iteration = 0; iteration < readsPerWorker; iteration++)
                        observed.add(session.getSnapshot());
                    return observed;
                }));
            }

            start.countDown();
            writer.get(10, TimeUnit.SECONDS);
            for (Future<List<ProjectSnapshot>> reader : readers) {
                for (ProjectSnapshot observed : reader.get(10, TimeUnit.SECONDS))
                    assertWholeRelationshipCascade(observed);
            }
            assertWholeRelationshipCascade(session.getSnapshot());
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }
}
