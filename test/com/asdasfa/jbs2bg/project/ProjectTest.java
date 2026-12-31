package com.asdasfa.jbs2bg.project;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

/**
 * Covers only the aggregate contracts the session handlers rely on: same instance
 * on no-op, cascades to every referrer, canonical order after every operation,
 * and rejection of an inconsistent snapshot at construction.
 */
class ProjectTest {

    /**
     * Builds the shared fixture: Alpha and Beta, one target referencing both, one
     * target referencing Beta, one NPC referencing Alpha, one NPC referencing both.
     */
    private static Project project() {
        return Project.from(snapshot(Arrays.asList(preset("Alpha"), preset("Beta")),
                Arrays.asList(new CustomMorphTargetSnapshot("Both", Arrays.asList("Alpha", "Beta")),
                        new CustomMorphTargetSnapshot("OnlyBeta", Arrays.asList("Beta"))),
                Arrays.asList(npc("Lydia", "Skyrim.esm", "HousecarlWhiterun", Arrays.asList("Alpha")),
                        npc("Serana", "Dawnguard.esm", "Serana", Arrays.asList("Alpha", "Beta")))));
    }

    private static ProjectSnapshot snapshot(List<SliderPresetSnapshot> presets,
                                            List<CustomMorphTargetSnapshot> targets, List<NpcMorphAssignmentSnapshot> npcs) {
        return new ProjectSnapshot(presets, targets, npcs, Optional.empty(), true,
                ProjectLifecycleStatus.UNTITLED);
    }

    private static SliderPresetSnapshot preset(String name) {
        return new SliderPresetSnapshot(name, false, Arrays.asList(
                new SliderChoiceSnapshot("Waist", true, Integer.valueOf(20), Integer.valueOf(80), 20, 80, 0, 100,
                        false)));
    }

    /**
     * Copies a Slider Preset into a distinct instance with equal observable values.
     */
    private static SliderPresetSnapshot copy(SliderPresetSnapshot source) {
        return new SliderPresetSnapshot(source.getName(), source.isUunp(),
                new ArrayList<>(source.getSliderChoices()));
    }

    private static NpcMorphAssignmentSnapshot npc(String displayName, String pluginName, String editorId,
                                                  List<String> sliderPresetNames) {
        return new NpcMorphAssignmentSnapshot(displayName, pluginName, editorId, "NordRace", "000A2C94",
                sliderPresetNames);
    }

    private static List<String> names(List<SliderPresetSnapshot> presets) {
        List<String> names = new ArrayList<>();
        for (SliderPresetSnapshot preset : presets)
            names.add(preset.getName());
        return names;
    }

    private static List<String> targetNames(List<CustomMorphTargetSnapshot> targets) {
        List<String> names = new ArrayList<>();
        for (CustomMorphTargetSnapshot target : targets)
            names.add(target.getName());
        return names;
    }

    /**
     * Renders each NPC Morph Assignment's identity as {@code plugin/editorId} in collection order.
     */
    private static List<String> identities(List<NpcMorphAssignmentSnapshot> npcs) {
        List<String> identities = new ArrayList<>();
        for (NpcMorphAssignmentSnapshot npc : npcs)
            identities.add(npc.getPluginName() + "/" + npc.getEditorId());
        return identities;
    }

    /**
     * Resolves a Slider Preset by case-insensitive name directly from the aggregate collection.
     */
    private static SliderPresetSnapshot sliderPresetNamed(Project project, String name) {
        for (SliderPresetSnapshot preset : project.getSliderPresets()) {
            if (preset.getName().equalsIgnoreCase(name))
                return preset;
        }
        throw new AssertionError("Missing Slider Preset: " + name);
    }

    /**
     * Resolves an NPC Morph Assignment by case-insensitive identity directly from the aggregate collection.
     */
    private static NpcMorphAssignmentSnapshot npcMorphAssignment(Project project,
                                                                 NpcMorphAssignmentIdentity identity) {
        for (NpcMorphAssignmentSnapshot npc : project.getNpcMorphAssignments()) {
            if (identity.equals(new NpcMorphAssignmentIdentity(npc.getPluginName(), npc.getEditorId())))
                return npc;
        }
        throw new AssertionError("Missing NPC Morph Assignment: " + identity);
    }

    /**
     * Proves that every operation whose result equals the current content hands
     * back the identical instance, which is how the session tells Unchanged from
     * Changed without comparing values itself.
     */
    @Test
    void operationsThatChangeNothingReturnTheSameInstance() {
        Project project = project();
        SliderPresetSnapshot beta = sliderPresetNamed(project, "beta");

        assertSame(project, project.renameSliderPreset("Beta", "Beta").getProject());
        assertSame(project, project.replaceSliderPreset("beta", copy(beta)));
        assertSame(project, project.upsertSliderPreset(copy(beta)));
        assertSame(project, project.upsertSliderPreset(
                new SliderPresetSnapshot("BETA", beta.isUunp(), beta.getSliderChoices())));
        assertSame(project, project.removeSliderPresets(Collections.<String>emptyList()).getProject());

        // The canonical empty aggregate is one instance, so the session can tell a
        // repeated New Project from a Project that was merely emptied by edits.
        assertSame(Project.empty(), Project.empty());
        assertTrue(Project.empty().getSliderPresets().isEmpty());
        assertTrue(Project.empty().getCustomMorphTargets().isEmpty());
        assertTrue(Project.empty().getNpcMorphAssignments().isEmpty());

        // Relationship operations: an assignment that is already present (in any
        // casing), an absent unassignment, and clearing an already-empty referrer
        // are no-ops for both referrer kinds.
        Project.ReferrerKey both = Project.ReferrerKey.customMorphTarget("BOTH");
        Project.ReferrerKey serana = Project.ReferrerKey.npcMorphAssignment(
                new NpcMorphAssignmentIdentity("dawnguard.ESM", "SERANA"));
        assertSame(project, project.assignSliderPreset(both, "ALPHA").getProject());
        assertSame(project, project.assignSliderPresets(both, Arrays.asList("alpha", "BETA")).getProject());
        assertSame(project, project.assignSliderPreset(serana, " beta ").getProject());
        assertSame(project, project.assignSliderPresets(serana, Collections.<String>emptyList()).getProject());
        assertSame(project, project.unassignSliderPreset(both, "Gamma").getProject());
        assertSame(project, project.unassignSliderPreset(Project.ReferrerKey.customMorphTarget("OnlyBeta"), "Alpha")
                .getProject());
        Project cleared = project.clearSliderPresetAssignments(serana).getProject();
        assertNotSame(project, cleared);
        assertSame(cleared, cleared.clearSliderPresetAssignments(serana).getProject());
        assertSame(project, project.removeCustomMorphTargets(Collections.<String>emptyList()).getProject());

        // A relationship edit copies only the collection it touched.
        Project assigned = project.assignSliderPreset(Project.ReferrerKey.customMorphTarget("OnlyBeta"), "alpha")
                .getProject();
        assertSame(project.getSliderPresets(), assigned.getSliderPresets());
        assertSame(project.getNpcMorphAssignments(), assigned.getNpcMorphAssignments());
        assertSame(project.getCustomMorphTargets().getFirst(), assigned.getCustomMorphTargets().getFirst());
        assertSame(project.getCustomMorphTargets(), cleared.getCustomMorphTargets());

        // NPC Morph Assignment collection operations: an empty promotion, a bulk
        // removal that matches nothing, and a fill whose every NPC is occupied are
        // no-ops.
        assertSame(project, project.promoteNpcMorphAssignments(Collections.<NpcMorphAssignmentSnapshot>emptyList())
                .project());
        assertSame(project, project.removeNpcMorphAssignments(Arrays.asList(
                new NpcMorphAssignmentIdentity("Missing.esp", "Missing"))).getProject());
        assertSame(project, project.removeNpcMorphAssignments(Collections.<NpcMorphAssignmentIdentity>emptyList())
                .getProject());
        assertSame(project, project.fillEmptyNpcMorphAssignments(Arrays.asList(new NpcSliderPresetChoice(
                new NpcMorphAssignmentIdentity("dawnguard.esm", "serana"), "Beta"))).getProject());
        assertSame(project, project.fillEmptyNpcMorphAssignments(Collections.<NpcSliderPresetChoice>emptyList())
                .getProject());

        // An NPC collection edit copies only the NPC collection, and the promoted
        // value is a distinct copy of the source.
        NpcMorphAssignmentSnapshot source = npc("Aela", "Skyrim.esm", "Aela", Arrays.asList("beta"));
        Project promoted = project.addNpcMorphAssignment(source).getProject();
        assertSame(project.getSliderPresets(), promoted.getSliderPresets());
        assertSame(project.getCustomMorphTargets(), promoted.getCustomMorphTargets());
        assertNotSame(source, npcMorphAssignment(promoted, new NpcMorphAssignmentIdentity("skyrim.esm", "AELA")));
        assertSame(project.getNpcMorphAssignments().getFirst(), promoted.getNpcMorphAssignments().getFirst());
        Project removed = promoted.removeNpcMorphAssignment(new NpcMorphAssignmentIdentity("skyrim.esm", "AELA"))
                .getProject();
        assertSame(promoted.getSliderPresets(), removed.getSliderPresets());
        assertSame(promoted.getCustomMorphTargets(), removed.getCustomMorphTargets());
        assertEquals(project.getNpcMorphAssignments(), removed.getNpcMorphAssignments());
    }

    /**
     * Proves that rename, remove, and bulk remove each rewrite every Custom Morph
     * Target and NPC Morph Assignment reference in one step, without touching
     * values that did not reference the affected Slider Preset.
     */
    @Test
    void renameAndRemoveCascadeToEveryReferrer() {
        Project project = project();

        Project renamed = project.renameSliderPreset("alpha", "Zulu").getProject();
        assertEquals(Arrays.asList("Beta", "Zulu"), names(renamed.getSliderPresets()));
        assertEquals(Arrays.asList("Beta", "Zulu"), renamed.getCustomMorphTargets().getFirst().getSliderPresetNames());
        assertEquals(Arrays.asList("Beta"), renamed.getCustomMorphTargets().get(1).getSliderPresetNames());
        // NPCs order by plugin name: Dawnguard.esm (Serana) precedes Skyrim.esm (Lydia).
        assertEquals(Arrays.asList("Beta", "Zulu"), renamed.getNpcMorphAssignments().getFirst().getSliderPresetNames());
        assertEquals(Arrays.asList("Zulu"), renamed.getNpcMorphAssignments().get(1).getSliderPresetNames());
        assertSame(project.getCustomMorphTargets().get(1), renamed.getCustomMorphTargets().get(1),
                "an unaffected referrer must be carried over rather than copied");

        Project removed = project.removeSliderPreset("ALPHA").getProject();
        assertEquals(Arrays.asList("Beta"), names(removed.getSliderPresets()));
        assertEquals(Arrays.asList("Beta"), removed.getCustomMorphTargets().getFirst().getSliderPresetNames());
        assertEquals(Arrays.asList("Beta"), removed.getCustomMorphTargets().get(1).getSliderPresetNames());
        assertEquals(Arrays.asList("Beta"), removed.getNpcMorphAssignments().getFirst().getSliderPresetNames());
        assertTrue(removed.getNpcMorphAssignments().get(1).getSliderPresetNames().isEmpty());
        assertEquals("Lydia", removed.getNpcMorphAssignments().get(1).getDisplayName());

        Project bulkRemoved = project.removeSliderPresets(Arrays.asList("Alpha", "Beta")).getProject();
        assertTrue(bulkRemoved.getSliderPresets().isEmpty());
        assertEquals(2, bulkRemoved.getCustomMorphTargets().size());
        assertEquals(2, bulkRemoved.getNpcMorphAssignments().size());
        for (CustomMorphTargetSnapshot target : bulkRemoved.getCustomMorphTargets())
            assertTrue(target.getSliderPresetNames().isEmpty());
        for (NpcMorphAssignmentSnapshot npc : bulkRemoved.getNpcMorphAssignments())
            assertTrue(npc.getSliderPresetNames().isEmpty());

        assertEquals(Arrays.asList("Alpha", "Beta"), names(project.getSliderPresets()),
                "the source aggregate must remain unchanged");
    }

    /**
     * Proves that every collection and every assignment name list is in canonical
     * case-insensitive order after each catalog operation, including when a rename
     * moves a name to a different position.
     */
    @Test
    void everyCollectionStaysInCanonicalOrderAfterEveryOperation() {
        Project project = Project.from(ProjectSnapshot.empty());
        project = project.addSliderPreset(preset("delta")).getProject();
        project = project.addSliderPreset(preset("Bravo")).getProject();
        project = project.addSliderPreset(preset("charlie")).getProject();
        assertEquals(Arrays.asList("Bravo", "charlie", "delta"), names(project.getSliderPresets()));

        project = project.upsertSliderPreset(preset("alpha"));
        assertEquals(Arrays.asList("alpha", "Bravo", "charlie", "delta"), names(project.getSliderPresets()));

        project = project.renameSliderPreset("charlie", "Echo").getProject();
        assertEquals(Arrays.asList("alpha", "Bravo", "delta", "Echo"), names(project.getSliderPresets()));

        Project seeded = Project.from(new ProjectSnapshot(project.getSliderPresets(),
                Arrays.asList(new CustomMorphTargetSnapshot("Target", Arrays.asList("Bravo", "delta", "Echo"))),
                Arrays.asList(new NpcMorphAssignmentSnapshot("Name", "Plugin.esp", "Editor", "Race", "000001",
                        Arrays.asList("alpha", "Bravo", "delta"))),
                Optional.empty(), true, ProjectLifecycleStatus.UNTITLED));
        Project renamed = seeded.renameSliderPreset("Bravo", "Zulu").getProject();
        assertEquals(Arrays.asList("alpha", "delta", "Echo", "Zulu"), names(renamed.getSliderPresets()));
        assertEquals(Arrays.asList("delta", "Echo", "Zulu"), renamed.getCustomMorphTargets().getFirst().getSliderPresetNames());
        assertEquals(Arrays.asList("alpha", "delta", "Zulu"), renamed.getNpcMorphAssignments().getFirst().getSliderPresetNames());

        Project unsorted = Project.from(new ProjectSnapshot(
                Arrays.asList(preset("zulu"), preset("Alpha")),
                Arrays.asList(new CustomMorphTargetSnapshot("b", Collections.<String>emptyList()),
                        new CustomMorphTargetSnapshot("A", Collections.<String>emptyList())),
                Arrays.asList(new NpcMorphAssignmentSnapshot("Two", "b.esp", "a", "Race", "000002",
                                Collections.<String>emptyList()),
                        new NpcMorphAssignmentSnapshot("One", "A.esp", "z", "Race", "000001",
                                Collections.<String>emptyList())),
                Optional.empty(), true, ProjectLifecycleStatus.UNTITLED));
        assertEquals(Arrays.asList("Alpha", "zulu"), names(unsorted.getSliderPresets()));
        assertEquals("A", unsorted.getCustomMorphTargets().getFirst().getName());
        assertEquals("One", unsorted.getNpcMorphAssignments().getFirst().getDisplayName());

        // Custom Morph Target and relationship operations: the target list stays
        // canonical, and every assigned name is stored in the catalog's casing and
        // in canonical order however it was requested.
        Project targets = renamed;
        targets = targets.addCustomMorphTarget(new CustomMorphTargetSnapshot("beta", Collections.<String>emptyList()))
                .getProject();
        targets = targets.addCustomMorphTarget(new CustomMorphTargetSnapshot("Alpha", Collections.<String>emptyList()))
                .getProject();
        assertEquals(Arrays.asList("Alpha", "beta", "Target"), targetNames(targets.getCustomMorphTargets()));

        Project.ReferrerKey beta = Project.ReferrerKey.customMorphTarget("BETA");
        targets = targets.assignSliderPreset(beta, "ZULU").getProject();
        assertEquals(Arrays.asList("Zulu"), targets.getCustomMorphTargets().get(1).getSliderPresetNames());
        targets = targets.assignSliderPresets(beta, Arrays.asList("echo", " ALPHA ", "zulu", "Echo")).getProject();
        assertEquals(Arrays.asList("alpha", "Echo", "Zulu"), targets.getCustomMorphTargets().get(1).getSliderPresetNames());

        Project.ReferrerKey editor = Project.ReferrerKey.npcMorphAssignment(
                new NpcMorphAssignmentIdentity("PLUGIN.ESP", "editor"));
        targets = targets.assignSliderPreset(editor, "ECHO").getProject();
        assertEquals(Arrays.asList("alpha", "delta", "Echo", "Zulu"),
                targets.getNpcMorphAssignments().getFirst().getSliderPresetNames());

        targets = targets.unassignSliderPreset(beta, " echo ").getProject();
        assertEquals(Arrays.asList("alpha", "Zulu"), targets.getCustomMorphTargets().get(1).getSliderPresetNames());
        targets = targets.unassignSliderPreset(editor, "DELTA").getProject();
        assertEquals(Arrays.asList("alpha", "Echo", "Zulu"), targets.getNpcMorphAssignments().getFirst().getSliderPresetNames());
        targets = targets.clearSliderPresetAssignments(beta).getProject();
        assertTrue(targets.getCustomMorphTargets().get(1).getSliderPresetNames().isEmpty());

        targets = targets.removeCustomMorphTarget("target").getProject();
        assertEquals(Arrays.asList("Alpha", "beta"), targetNames(targets.getCustomMorphTargets()));

        // NPC Morph Assignment collection operations: the collection stays in
        // plugin-then-editor-ID order however NPCs are promoted, each promoted
        // NPC's names are stored in the catalog's casing and canonical order, a
        // fill stores the catalog's casing, and removals keep the remaining order.
        Project npcs = targets.addNpcMorphAssignment(npc("Zulu", "Skyrim.esm", "ZuluEditor",
                Arrays.asList("ECHO", "alpha", "echo"))).getProject();
        npcs = npcs.promoteNpcMorphAssignments(Arrays.asList(
                npc("Dawnguard", "Dawnguard.esm", "ZuluEditor", Collections.<String>emptyList()),
                npc("Alpha", "skyrim.ESM", "AlphaEditor", Arrays.asList("zulu")))).project();
        assertEquals(Arrays.asList("Dawnguard.esm/ZuluEditor", "Plugin.esp/Editor", "skyrim.ESM/AlphaEditor",
                "Skyrim.esm/ZuluEditor"), identities(npcs.getNpcMorphAssignments()));
        assertEquals(Arrays.asList("alpha", "Echo"), npcs.getNpcMorphAssignments().get(3).getSliderPresetNames());
        assertEquals(Arrays.asList("Zulu"), npcs.getNpcMorphAssignments().get(2).getSliderPresetNames());

        npcs = npcs.fillEmptyNpcMorphAssignments(Arrays.asList(
                        new NpcSliderPresetChoice(new NpcMorphAssignmentIdentity("DAWNGUARD.ESM", "zuluEditor"), "ECHO"),
                        new NpcSliderPresetChoice(new NpcMorphAssignmentIdentity("skyrim.esm", "alphaeditor"), "alpha")))
                .getProject();
        assertEquals(Arrays.asList("Echo"), npcs.getNpcMorphAssignments().getFirst().getSliderPresetNames());
        assertEquals(Arrays.asList("Zulu"), npcs.getNpcMorphAssignments().get(2).getSliderPresetNames(),
                "an occupied NPC must keep its assignments");

        npcs = npcs.clearSliderPresetAssignments(
                Project.ReferrerKey.npcMorphAssignment(new NpcMorphAssignmentIdentity("skyrim.esm", "ALPHAEDITOR")))
                .getProject();
        npcs = npcs.clearSliderPresetAssignments(
                Project.ReferrerKey.npcMorphAssignment(new NpcMorphAssignmentIdentity("Plugin.esp", "Editor")))
                .getProject();
        assertTrue(npcs.getNpcMorphAssignments().get(1).getSliderPresetNames().isEmpty());
        assertTrue(npcs.getNpcMorphAssignments().get(2).getSliderPresetNames().isEmpty());
        assertEquals(Arrays.asList("Echo"), npcs.getNpcMorphAssignments().getFirst().getSliderPresetNames());

        npcs = npcs.removeNpcMorphAssignment(new NpcMorphAssignmentIdentity("plugin.ESP", "EDITOR")).getProject();
        assertEquals(Arrays.asList("Dawnguard.esm/ZuluEditor", "skyrim.ESM/AlphaEditor", "Skyrim.esm/ZuluEditor"),
                identities(npcs.getNpcMorphAssignments()));
        npcs = npcs.removeNpcMorphAssignments(Arrays.asList(
                new NpcMorphAssignmentIdentity("SKYRIM.ESM", "zulueditor"),
                new NpcMorphAssignmentIdentity("Missing.esm", "Missing"))).getProject();
        assertEquals(Arrays.asList("Dawnguard.esm/ZuluEditor", "skyrim.ESM/AlphaEditor"),
                identities(npcs.getNpcMorphAssignments()));
    }

    /**
     * Proves that a snapshot violating name uniqueness or referential integrity
     * cannot become an aggregate, so a loader regression fails loudly, while a
     * duplicate add or rename is reported as a diagnostic instead of thrown.
     */
    @Test
    void duplicateNamesAndDanglingReferencesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                Arrays.asList(preset("Alpha"), preset("ALPHA")),
                Collections.<CustomMorphTargetSnapshot>emptyList(),
                Collections.<NpcMorphAssignmentSnapshot>emptyList())));
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                Arrays.asList(preset("Alpha")),
                Arrays.asList(new CustomMorphTargetSnapshot("Target", Arrays.asList("Alpha", "Missing"))),
                Collections.<NpcMorphAssignmentSnapshot>emptyList())));
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                Arrays.asList(preset("Alpha")),
                Collections.<CustomMorphTargetSnapshot>emptyList(),
                Arrays.asList(npc("Lydia", "Skyrim.esm", "Housecarl", Arrays.asList("Missing"))))));
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                Arrays.asList(preset("Alpha")),
                Arrays.asList(new CustomMorphTargetSnapshot("Target", Arrays.asList("Alpha")),
                        new CustomMorphTargetSnapshot("target", Arrays.asList("Alpha"))),
                Collections.<NpcMorphAssignmentSnapshot>emptyList())));
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                Arrays.asList(preset("Alpha")),
                Collections.<CustomMorphTargetSnapshot>emptyList(),
                Arrays.asList(npc("Lydia", "Skyrim.esm", "Housecarl", Arrays.asList("Alpha")),
                        npc("Other", "skyrim.ESM", "HOUSECARL", Arrays.asList("Alpha"))))));

        Project project = project();
        Project.Result added = project.addSliderPreset(preset("ALPHA"));
        assertTrue(added.isRejected());
        assertEquals(ProjectDiagnosticCodes.SLIDER_PRESET_NAME_DUPLICATE, added.getDiagnostic().getCode());
        assertEquals("slider-preset.name", added.getDiagnostic().getSourceLocation().getElement().get());
        Project.Result renamed = project.renameSliderPreset("Alpha", "beta");
        assertTrue(renamed.isRejected());
        assertEquals(ProjectDiagnosticCodes.SLIDER_PRESET_NAME_DUPLICATE, renamed.getDiagnostic().getCode());
        assertFalse(project.addSliderPreset(preset("Gamma")).isRejected());

        // A duplicate Custom Morph Target name is a diagnostic; an assignment to a
        // Slider Preset the catalog lacks is a diagnostic, and a batch containing
        // one is refused as a whole; a referrer the caller did not look up throws.
        Project.Result duplicateTarget = project.addCustomMorphTarget(
                new CustomMorphTargetSnapshot("BOTH", Collections.<String>emptyList()));
        assertTrue(duplicateTarget.isRejected());
        assertEquals(ProjectDiagnosticCodes.CUSTOM_MORPH_TARGET_NAME_DUPLICATE,
                duplicateTarget.getDiagnostic().getCode());
        assertEquals("custom-morph-target.name",
                duplicateTarget.getDiagnostic().getSourceLocation().getElement().get());

        Project.ReferrerKey onlyBeta = Project.ReferrerKey.customMorphTarget("OnlyBeta");
        Project.Result unknown = project.assignSliderPreset(onlyBeta, "Gamma");
        assertTrue(unknown.isRejected());
        assertEquals(ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND, unknown.getDiagnostic().getCode());
        assertEquals("slider-preset.name", unknown.getDiagnostic().getSourceLocation().getElement().get());
        Project.Result partial = project.assignSliderPresets(onlyBeta, Arrays.asList("Alpha", "Gamma"));
        assertTrue(partial.isRejected());
        assertEquals(ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND, partial.getDiagnostic().getCode());
        assertTrue(project.assignSliderPreset(onlyBeta, null).isRejected());
        assertEquals(Arrays.asList("Beta"), project.getCustomMorphTargets().get(1).getSliderPresetNames());

        Project.ReferrerKey missingTarget = Project.ReferrerKey.customMorphTarget("Missing");
        Project.ReferrerKey nullTarget = Project.ReferrerKey.customMorphTarget(null);
        Project.ReferrerKey missingNpc = Project.ReferrerKey.npcMorphAssignment(
                new NpcMorphAssignmentIdentity("Missing.esp", "Missing"));
        Project.ReferrerKey nullNpc = Project.ReferrerKey.npcMorphAssignment(null);
        assertEquals(ProjectDiagnosticCodes.CUSTOM_MORPH_TARGET_NOT_FOUND,
                project.assignSliderPreset(missingTarget, "Alpha").getDiagnostic().getCode());
        // Missing referrer wins over unknown Slider Preset and null keys diagnose the kind's not-found code.
        assertEquals(ProjectDiagnosticCodes.CUSTOM_MORPH_TARGET_NOT_FOUND,
                project.assignSliderPreset(missingTarget, "Gamma").getDiagnostic().getCode());
        assertEquals(ProjectDiagnosticCodes.CUSTOM_MORPH_TARGET_NOT_FOUND,
                project.assignSliderPreset(nullTarget, "Alpha").getDiagnostic().getCode());
        assertEquals(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_NOT_FOUND,
                project.assignSliderPresets(missingNpc, Collections.<String>emptyList()).getDiagnostic().getCode());
        assertEquals(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_NOT_FOUND,
                project.assignSliderPresets(nullNpc, null).getDiagnostic().getCode());
        assertEquals(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_NOT_FOUND,
                project.unassignSliderPreset(missingNpc, "Alpha").getDiagnostic().getCode());
        assertEquals(ProjectDiagnosticCodes.CUSTOM_MORPH_TARGET_NOT_FOUND,
                project.clearSliderPresetAssignments(missingTarget).getDiagnostic().getCode());
        assertEquals(ProjectDiagnosticCodes.CUSTOM_MORPH_TARGET_NOT_FOUND,
                project.removeCustomMorphTarget("Missing").getDiagnostic().getCode());
        assertEquals(ProjectDiagnosticCodes.CUSTOM_MORPH_TARGET_NOT_FOUND,
                project.removeCustomMorphTarget(null).getDiagnostic().getCode());
        assertEquals(ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND,
                project.removeSliderPreset("Missing").getDiagnostic().getCode());
        assertEquals(ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND,
                project.removeSliderPreset(null).getDiagnostic().getCode());
        assertEquals(ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND,
                project.renameSliderPreset("Missing", "Gamma").getDiagnostic().getCode());

        // A duplicate NPC identity or unknown Slider Preset on single-NPC add is a diagnostic.
        Project.Result duplicateNpc = project.addNpcMorphAssignment(
                npc("Other", "skyrim.ESM", "HOUSECARLWHITERUN", Collections.<String>emptyList()));
        assertTrue(duplicateNpc.isRejected());
        assertEquals(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_DUPLICATE, duplicateNpc.getDiagnostic().getCode());
        assertEquals("npc-morph-assignment.identity",
                duplicateNpc.getDiagnostic().getSourceLocation().getElement().get());
        Project.Result unknownPresetOnAdd = project.addNpcMorphAssignment(
                npc("Bad", "Skyrim.esm", "Bad", Arrays.asList("Gamma")));
        assertTrue(unknownPresetOnAdd.isRejected());
        assertEquals(ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND, unknownPresetOnAdd.getDiagnostic().getCode());

        // Fill-empty is a batch of caller decisions, so a repeated identity, an
        // unknown NPC, and an unknown Slider Preset are each diagnosed in choice
        // order, and an unknown Slider Preset is refused even for an occupied NPC.
        NpcMorphAssignmentIdentity lydia = new NpcMorphAssignmentIdentity("Skyrim.esm", "HousecarlWhiterun");
        Project.Result repeatedChoice = project.fillEmptyNpcMorphAssignments(Arrays.asList(
                new NpcSliderPresetChoice(lydia, "Alpha"),
                new NpcSliderPresetChoice(new NpcMorphAssignmentIdentity("SKYRIM.ESM", "housecarlwhiterun"), "Beta")));
        assertTrue(repeatedChoice.isRejected());
        assertEquals(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_DUPLICATE, repeatedChoice.getDiagnostic().getCode());
        Project.Result unknownNpc = project.fillEmptyNpcMorphAssignments(Arrays.asList(
                new NpcSliderPresetChoice(new NpcMorphAssignmentIdentity("Missing.esp", "Missing"), "Alpha")));
        assertTrue(unknownNpc.isRejected());
        assertEquals(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_NOT_FOUND, unknownNpc.getDiagnostic().getCode());
        assertEquals("npc-morph-assignment.identity",
                unknownNpc.getDiagnostic().getSourceLocation().getElement().get());
        Project.Result occupiedUnknownPreset = project.fillEmptyNpcMorphAssignments(Arrays.asList(
                new NpcSliderPresetChoice(lydia, "Gamma")));
        assertTrue(occupiedUnknownPreset.isRejected());
        assertEquals(ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND, occupiedUnknownPreset.getDiagnostic().getCode());

        // Missing NPCs on single remove return structured not-found diagnostics.
        assertEquals(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_NOT_FOUND,
                project.removeNpcMorphAssignment(new NpcMorphAssignmentIdentity("Missing.esp", "Missing"))
                        .getDiagnostic().getCode());
        assertEquals(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_NOT_FOUND,
                project.removeNpcMorphAssignment(null).getDiagnostic().getCode());
    }

    /**
     * Proves that {@link Project#from(ProjectSnapshot)} enforces universal value
     * invariants on Slider Presets, slider choices, Custom Morph Targets, and NPC
     * Morph Assignments so no caller can construct an invalid aggregate.
     */
    @Test
    void projectFromRejectsUniversalValueInvariantViolations() {
        SliderChoiceSnapshot validChoice = new SliderChoiceSnapshot("Waist", true, 20, 80, 20, 80, 0, 100, false);

        // Slider Preset names: blank, dotted, or untrimmed
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                List.of(preset("   ")), List.of(), List.of())));
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                List.of(preset("Bad.Name")), List.of(), List.of())));
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                List.of(preset(" Alpha ")), List.of(), List.of())));

        // Slider choices: blank name, percentage bounds, min > max, duplicate case-insensitive names
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                List.of(new SliderPresetSnapshot("Alpha", false, List.of(
                        new SliderChoiceSnapshot("  ", true, 0, 100, 0, 100, 0, 100, false)))),
                List.of(), List.of())));
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                List.of(new SliderPresetSnapshot("Alpha", false, List.of(
                        new SliderChoiceSnapshot("Waist", true, 0, 100, 0, 100, -1, 100, false)))),
                List.of(), List.of())));
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                List.of(new SliderPresetSnapshot("Alpha", false, List.of(
                        new SliderChoiceSnapshot("Waist", true, 0, 100, 0, 100, 0, 101, false)))),
                List.of(), List.of())));
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                List.of(new SliderPresetSnapshot("Alpha", false, List.of(
                        new SliderChoiceSnapshot("Waist", true, 0, 100, 0, 100, 60, 40, false)))),
                List.of(), List.of())));
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                List.of(new SliderPresetSnapshot("Alpha", false, List.of(
                        validChoice,
                        new SliderChoiceSnapshot("waist", true, 10, 90, 10, 90, 0, 100, false)))),
                List.of(), List.of())));

        // Custom Morph Target names: blank or untrimmed
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                List.of(), List.of(new CustomMorphTargetSnapshot("   ", List.of())), List.of())));
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                List.of(), List.of(new CustomMorphTargetSnapshot(" Target ", List.of())), List.of())));

        // NPC Morph Assignment fields: blank, plugin delimiter/control char, non-hex FormId, untrimmed
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                List.of(), List.of(),
                List.of(new NpcMorphAssignmentSnapshot("Lydia", " ", "Ed", "NordRace", "A2C94", List.of())))));
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                List.of(), List.of(),
                List.of(new NpcMorphAssignmentSnapshot("Lydia", "A|B.esp", "Ed", "NordRace", "A2C94", List.of())))));
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                List.of(), List.of(),
                List.of(new NpcMorphAssignmentSnapshot("Lydia", "A\nB.esp", "Ed", "NordRace", "A2C94", List.of())))));
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                List.of(), List.of(),
                List.of(new NpcMorphAssignmentSnapshot("Lydia", "Skyrim.esm", "Ed", "NordRace", "ZZ000001", List.of())))));
        assertThrows(IllegalArgumentException.class, () -> Project.from(snapshot(
                List.of(), List.of(),
                List.of(new NpcMorphAssignmentSnapshot("Lydia", " Skyrim.esm ", "Ed", "NordRace", "A2C94", List.of())))));
    }

    /**
     * Proves that {@link Project#promoteNpcMorphAssignments(List)} returns
     * {@code this} when empty or when all rows are rejected, sorts accepted rows
     * canonically with catalog Slider Preset casing, rejects case-insensitive
     * duplicates and unknown Slider Presets, and ensures rejected rows do not
     * reserve an identity for later valid rows in the same batch.
     */
    @Test
    void promoteNpcMorphAssignmentsNormalizesAcceptedRowsAndPreservesInstanceWhenNoneAccepted() {
        Project project = project();

        Project.NpcPromotion empty = project.promoteNpcMorphAssignments(List.of());
        assertSame(project, empty.project());
        assertTrue(empty.diagnostics().isEmpty());

        Project.NpcPromotion allRejected = project.promoteNpcMorphAssignments(List.of(
                new NpcMorphAssignmentSnapshot("BadForm", "Skyrim.esm", "HousecarlWhiterun", "NordRace",
                        "ZZ000001", List.of()),
                new NpcMorphAssignmentSnapshot("BadPlugin", "Bad|Mod.esp", "NewEd", "NordRace",
                        "000001", List.of()),
                new NpcMorphAssignmentSnapshot("BlankRace", "Skyrim.esm", "BlankRaceEd", " ",
                        "000001", List.of()),
                new NpcMorphAssignmentSnapshot("  ", " Skyrim.esm ", " housecarlwhiterun ", " NordRace ",
                        "000A2C94", List.of()),
                new NpcMorphAssignmentSnapshot("UnknownPreset", "Skyrim.esm", "UnknownPresetEd", "NordRace",
                        "000002", List.of("Gamma"))));
        assertSame(project, allRejected.project());
        assertEquals(List.of(
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_FORM_ID_INVALID,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_PLUGIN_INVALID,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED,
                ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_DUPLICATE,
                ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND),
                allRejected.diagnostics().stream().map(diag -> diag.orElseThrow().getCode()).toList());
        assertEquals("slider-preset.name",
                allRejected.diagnostics().get(4).orElseThrow().getSourceLocation().getElement().orElseThrow());

        NpcMorphAssignmentSnapshot validAela = new NpcMorphAssignmentSnapshot("  ", " Skyrim.esm ", " Aela ",
                " NordRace ", "0001A696", List.of("BETA", " alpha ", "beta"));
        NpcMorphAssignmentSnapshot validZeta = new NpcMorphAssignmentSnapshot("Zeta", "AaMod.esp", "Zeta",
                "NordRace", "000001", List.of("beta"));
        Project.NpcPromotion mixed = project.promoteNpcMorphAssignments(List.of(
                new NpcMorphAssignmentSnapshot("BadFormSameId", "Skyrim.esm", "Aela", "NordRace",
                        "ZZ01A696", List.of("alpha")),
                new NpcMorphAssignmentSnapshot("BadPresetSameId", "Skyrim.esm", "Aela", "NordRace",
                        "0001A696", List.of("Alpha", "Missing")),
                validAela,
                new NpcMorphAssignmentSnapshot("DuplicateInBatch", "SKYRIM.ESM", "aela", "NordRace",
                        "0001A696", List.of()),
                validZeta,
                new NpcMorphAssignmentSnapshot("DuplicateExisting", "dawnguard.ESM", "SERANA", "NordRace",
                        "000002", List.of())));

        assertNotSame(project, mixed.project());
        assertSame(project.getSliderPresets(), mixed.project().getSliderPresets());
        assertSame(project.getCustomMorphTargets(), mixed.project().getCustomMorphTargets());
        assertEquals(6, mixed.diagnostics().size());
        assertEquals(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_FORM_ID_INVALID,
                mixed.diagnostics().get(0).orElseThrow().getCode());
        assertEquals(ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND,
                mixed.diagnostics().get(1).orElseThrow().getCode());
        assertEquals("slider-preset.name",
                mixed.diagnostics().get(1).orElseThrow().getSourceLocation().getElement().orElseThrow());
        assertTrue(mixed.diagnostics().get(2).isEmpty());
        assertEquals(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_DUPLICATE,
                mixed.diagnostics().get(3).orElseThrow().getCode());
        assertTrue(mixed.diagnostics().get(4).isEmpty());
        assertEquals(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_DUPLICATE,
                mixed.diagnostics().get(5).orElseThrow().getCode());

        assertEquals(List.of("AaMod.esp/Zeta", "Dawnguard.esm/Serana", "Skyrim.esm/Aela",
                "Skyrim.esm/HousecarlWhiterun"), identities(mixed.project().getNpcMorphAssignments()));
        NpcMorphAssignmentSnapshot promotedAela = npcMorphAssignment(mixed.project(),
                new NpcMorphAssignmentIdentity("skyrim.esm", "aela"));
        assertNotSame(validAela, promotedAela);
        assertEquals("Unnamed (Aela)", promotedAela.getDisplayName());
        assertEquals("Skyrim.esm", promotedAela.getPluginName());
        assertEquals("Aela", promotedAela.getEditorId());
        assertEquals("NordRace", promotedAela.getRace());
        assertEquals("1A696", promotedAela.getFormId());
        assertEquals(List.of("Alpha", "Beta"), promotedAela.getSliderPresetNames());
        assertEquals(List.of("Beta"), npcMorphAssignment(mixed.project(),
                new NpcMorphAssignmentIdentity("aamod.esp", "zeta")).getSliderPresetNames());
    }

    /**
     * Proves that bulk Slider Preset and Custom Morph Target removals deduplicate
     * case-insensitive repeated names without false not-found rejections.
     */
    @Test
    void bulkRemovalsDeduplicateCaseInsensitiveIdentities() {
        Project project = project();

        Project.Result removedPresets = project.removeSliderPresets(List.of("Alpha", "alpha"));
        assertFalse(removedPresets.isRejected());
        assertEquals(List.of("Beta"), names(removedPresets.getProject().getSliderPresets()));

        Project.Result removedTargets = project.removeCustomMorphTargets(List.of("Both", "BOTH"));
        assertFalse(removedTargets.isRejected());
        assertEquals(List.of("OnlyBeta"), targetNames(removedTargets.getProject().getCustomMorphTargets()));
    }
}
