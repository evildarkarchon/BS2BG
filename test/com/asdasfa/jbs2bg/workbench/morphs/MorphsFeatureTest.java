package com.asdasfa.jbs2bg.workbench.morphs;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.asdasfa.jbs2bg.filtering.NameIdentity;
import com.asdasfa.jbs2bg.project.CustomMorphTargetEdits;
import com.asdasfa.jbs2bg.project.CustomMorphTargetSnapshot;
import com.asdasfa.jbs2bg.project.NpcMorphAssignmentEdits;
import com.asdasfa.jbs2bg.project.NpcMorphAssignmentIdentity;
import com.asdasfa.jbs2bg.project.NpcMorphAssignmentSnapshot;
import com.asdasfa.jbs2bg.project.ProjectDiagnosticCodes;
import com.asdasfa.jbs2bg.project.ProjectSessions;
import com.asdasfa.jbs2bg.project.SliderPresetEdits;
import com.asdasfa.jbs2bg.project.SliderPresetSnapshot;
import com.asdasfa.jbs2bg.workbench.WorkbenchProjectFlow;

import static com.asdasfa.jbs2bg.data.SettingsTestSupport.emptySettings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MorphsFeatureTest {

    /** Fill Empty freezes visible empty identities and draws once per eligible NPC from only the chosen presets. */
    @Test
    void fillEmptyUsesCapturedVisibleEmptyNpcsAndIndependentChosenPresetDraws() {
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", ProjectSessions.create(emptySettings()));
        for (String name : List.of("Alpha", "Beta", "Gamma"))
            flow.apply(SliderPresetEdits.create(name));
        NpcMorphAssignmentIdentity first = new NpcMorphAssignmentIdentity("Visible.esp", "First");
        NpcMorphAssignmentIdentity second = new NpcMorphAssignmentIdentity("Visible.esp", "Second");
        NpcMorphAssignmentIdentity occupied = new NpcMorphAssignmentIdentity("Visible.esp", "Occupied");
        NpcMorphAssignmentIdentity hidden = new NpcMorphAssignmentIdentity("Hidden.esp", "Hidden");
        for (NpcMorphAssignmentIdentity identity : List.of(first, second, occupied, hidden))
            flow.apply(NpcMorphAssignmentEdits.create(identity.getEditorId(), identity.getPluginName(),
                    identity.getEditorId(), "NordRace", "000001"));
        flow.apply(NpcMorphAssignmentEdits.addSliderPreset(occupied, "Gamma"));
        AtomicInteger draws = new AtomicInteger();
        Random alternating = new Random() {
            @Override
            public int nextInt(int bound) {
                return draws.getAndIncrement() % bound;
            }
        };
        MorphsFeature feature = new MorphsFeature(flow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC), alternating);
        feature.dispatch(new MorphsFeature.ChangeNpcFilter("Visible.esp"));

        MorphsFeature.Update requested = feature.dispatch(new MorphsFeature.RequestFillEmpty());
        MorphsFeature.FillEmpty offer = assertInstanceOf(MorphsFeature.FillEmpty.class,
                requested.effect().orElseThrow());
        MorphsFeature.Update filled = feature.dispatch(new MorphsFeature.ApplyFillEmpty(offer.token(),
                List.of(NameIdentity.of("Alpha"), NameIdentity.of("Beta"))));

        assertEquals(List.of(first, second), offer.emptyIdentities());
        assertEquals(3, offer.eligiblePresets().size());
        assertEquals(MorphsFeature.OutcomeKind.CHANGED, filled.outcomeKind());
        assertEquals(2, draws.get());
        assertEquals(List.of("Alpha"), flow.frame().snapshot().getNpcMorphAssignments().stream()
                .filter(npc -> npc.getEditorId().equals("First")).findFirst().orElseThrow()
                .getSliderPresetNames());
        assertEquals(List.of("Beta"), flow.frame().snapshot().getNpcMorphAssignments().stream()
                .filter(npc -> npc.getEditorId().equals("Second")).findFirst().orElseThrow()
                .getSliderPresetNames());
        assertEquals(List.of("Gamma"), flow.frame().snapshot().getNpcMorphAssignments().stream()
                .filter(npc -> npc.getEditorId().equals("Occupied")).findFirst().orElseThrow()
                .getSliderPresetNames());
        assertTrue(flow.frame().snapshot().getNpcMorphAssignments().stream()
                .filter(npc -> npc.getEditorId().equals("Hidden")).findFirst().orElseThrow()
                .getSliderPresetNames().isEmpty());
    }

    /**
     * Applying a Fill Empty offer is an ordinary intent, so it runs through the gated dispatch pipeline like every
     * other Morphs edit and fills exactly what the captured offer allows.
     */
    @Test
    void applyFillEmptyIntentFillsTheCapturedOfferAndIsAMutation() {
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", ProjectSessions.create(emptySettings()));
        flow.apply(SliderPresetEdits.create("Alpha"));
        flow.apply(NpcMorphAssignmentEdits.create("Lydia", "Skyrim.esm", "HousecarlWhiterun",
                "NordRace", "000A2C94"));
        MorphsFeature feature = new MorphsFeature(flow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        MorphsFeature.FillEmpty offer = assertInstanceOf(MorphsFeature.FillEmpty.class,
                feature.dispatch(new MorphsFeature.RequestFillEmpty()).effect().orElseThrow());
        MorphsFeature.ApplyFillEmpty apply = new MorphsFeature.ApplyFillEmpty(offer.token(),
                List.of(NameIdentity.of("Alpha")));

        MorphsFeature.Update filled = feature.dispatch(apply);
        MorphsFeature.Update stale = feature.dispatch(apply);

        assertTrue(feature.isMutation(apply));
        assertEquals(MorphsFeature.OutcomeKind.CHANGED, filled.outcomeKind());
        assertEquals(List.of("Alpha"), flow.frame().snapshot().getNpcMorphAssignments().getFirst()
                .getSliderPresetNames());
        assertFalse(stale.accepted());
    }

    /**
     * The feature declares which intents edit the Project, so the dispatch pipeline can pause exactly those while a
     * job blocks Project mutations and leave browsing, filtering and selection available.
     */
    @Test
    void declaresProjectEditsAsMutationsAndBrowsingAsLocal() {
        MorphsFeature feature = new MorphsFeature(
                new WorkbenchProjectFlow("BS2BG Preview", ProjectSessions.create(emptySettings())),
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        NpcMorphAssignmentIdentity lydia = new NpcMorphAssignmentIdentity("Skyrim.esm", "HousecarlWhiterun");

        for (MorphsFeature.Intent mutation : List.of(
                new MorphsFeature.Create("Target"),
                new MorphsFeature.CreateNpc("Lydia", "Skyrim.esm", "HousecarlWhiterun", "NordRace", "000A2C94"),
                new MorphsFeature.AssignSliderPreset(NameIdentity.of("Alpha")),
                new MorphsFeature.AssignAllSliderPresets(),
                new MorphsFeature.RemoveAssignedSliderPreset(),
                new MorphsFeature.RequestClearAssignments(),
                new MorphsFeature.RequestRemove(),
                new MorphsFeature.RequestClearVisible(),
                new MorphsFeature.RequestRemoveNpc(),
                new MorphsFeature.RequestClearVisibleNpcs(),
                new MorphsFeature.RequestFillEmpty(),
                new MorphsFeature.ApplyFillEmpty(1, List.of(NameIdentity.of("Alpha")))))
            assertTrue(feature.isMutation(mutation), mutation.toString());
        for (MorphsFeature.Intent local : List.of(
                new MorphsFeature.Select(NameIdentity.of("Target")),
                new MorphsFeature.SelectNpc(lydia),
                new MorphsFeature.SelectAssignedSliderPreset(NameIdentity.of("Alpha")),
                new MorphsFeature.ClearAssignedSliderPresetSelection(),
                new MorphsFeature.ChangeFilter("Ta"),
                new MorphsFeature.ChangeNpcFilter("Ly"),
                new MorphsFeature.ChangeSort(MorphsFeature.SortOrder.NAME_DESCENDING),
                new MorphsFeature.ChangeNpcSort(MorphsFeature.NpcSortOrder.PLUGIN_ASCENDING),
                new MorphsFeature.TypeAhead('t'),
                new MorphsFeature.NpcTypeAhead('l'),
                new MorphsFeature.ClearSelection(),
                new MorphsFeature.DismissDiagnostics()))
            assertFalse(feature.isMutation(local), local.toString());
    }

    /** Cancel and an empty visible scope never mutate the Project. */
    @Test
    void fillEmptyCancellationAndEmptyScopeLeaveProjectUntouched() {
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", ProjectSessions.create(emptySettings()));
        flow.apply(SliderPresetEdits.create("Alpha"));
        flow.apply(NpcMorphAssignmentEdits.create("Lydia", "Skyrim.esm", "HousecarlWhiterun",
                "NordRace", "000A2C94"));
        MorphsFeature feature = new MorphsFeature(flow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        MorphsFeature.FillEmpty offer = assertInstanceOf(MorphsFeature.FillEmpty.class,
                feature.dispatch(new MorphsFeature.RequestFillEmpty()).effect().orElseThrow());
        feature.cancelFillEmpty(offer.token());
        feature.dispatch(new MorphsFeature.ChangeNpcFilter("Nothing matches"));

        MorphsFeature.Update empty = feature.dispatch(new MorphsFeature.RequestFillEmpty());

        assertTrue(empty.effect().isEmpty());
        assertEquals("No NPC in the table is empty!", empty.frame().diagnostics().getFirst().getMessage());
        assertTrue(flow.frame().snapshot().getNpcMorphAssignments().getFirst().getSliderPresetNames().isEmpty());
    }

    /** A missing Project preset catalog and a forged flyout choice fail inline without an edit. */
    @Test
    void fillEmptyRejectsNoPresetsAndChoicesOutsideTheCapturedOffer() {
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", ProjectSessions.create(emptySettings()));
        flow.apply(NpcMorphAssignmentEdits.create("Lydia", "Skyrim.esm", "HousecarlWhiterun",
                "NordRace", "000A2C94"));
        MorphsFeature feature = new MorphsFeature(flow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        MorphsFeature.Update withoutPresets = feature.dispatch(new MorphsFeature.RequestFillEmpty());
        flow.apply(SliderPresetEdits.create("Alpha"));
        feature.acceptProjectFrame(flow.frame(), false);
        MorphsFeature.FillEmpty offer = assertInstanceOf(MorphsFeature.FillEmpty.class,
                feature.dispatch(new MorphsFeature.RequestFillEmpty()).effect().orElseThrow());

        MorphsFeature.Update rejected = feature.dispatch(
                new MorphsFeature.ApplyFillEmpty(offer.token(), List.of(NameIdentity.of("Beta"))));

        // Empty selection and duplicate selection also reject inline and release the pending offer.
        MorphsFeature.FillEmpty emptyOffer = assertInstanceOf(MorphsFeature.FillEmpty.class,
                feature.dispatch(new MorphsFeature.RequestFillEmpty()).effect().orElseThrow());
        MorphsFeature.Update emptySelection = feature.dispatch(
                new MorphsFeature.ApplyFillEmpty(emptyOffer.token(), List.of()));
        MorphsFeature.FillEmpty dupOffer = assertInstanceOf(MorphsFeature.FillEmpty.class,
                feature.dispatch(new MorphsFeature.RequestFillEmpty()).effect().orElseThrow());
        MorphsFeature.Update duplicateSelection = feature.dispatch(new MorphsFeature.ApplyFillEmpty(
                dupOffer.token(), List.of(NameIdentity.of("Alpha"), NameIdentity.of("alpha"))));

        assertTrue(withoutPresets.effect().isEmpty());
        assertEquals(MorphsFeature.OutcomeKind.REJECTED, withoutPresets.outcomeKind());
        assertEquals("Create a Slider Preset before filling empty NPC Morph Assignments.",
                withoutPresets.frame().diagnostics().getFirst().getMessage());
        assertEquals(MorphsFeature.OutcomeKind.REJECTED, rejected.outcomeKind());
        assertEquals("The selected Slider Preset is no longer eligible for Fill Empty.",
                rejected.frame().diagnostics().getFirst().getMessage());
        assertEquals(MorphsFeature.OutcomeKind.REJECTED, emptySelection.outcomeKind());
        assertEquals("Select at least one Slider Preset to fill empty NPC Morph Assignments.",
                emptySelection.frame().diagnostics().getFirst().getMessage());
        assertEquals(MorphsFeature.OutcomeKind.REJECTED, duplicateSelection.outcomeKind());
        assertEquals("Select each Slider Preset only once.",
                duplicateSelection.frame().diagnostics().getFirst().getMessage());
        assertTrue(flow.frame().snapshot().getNpcMorphAssignments().getFirst().getSliderPresetNames().isEmpty());
    }

    /** NPC and Custom Morph Target selections have separate identities and exactly one active inspector. */
    @Test
    void createsNpcAndKeepsMorphSelectionsMutuallyExclusive() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings()));
        projectFlow.apply(CustomMorphTargetEdits.create("Lydia"));
        MorphsFeature feature = new MorphsFeature(projectFlow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new MorphsFeature.Select(NameIdentity.of("Lydia")));

        MorphsFeature.Update created = feature.dispatch(new MorphsFeature.CreateNpc(
                "Lydia", "Skyrim.esm", "HousecarlWhiterun", "NordRace", "000A2C94"));
        NpcMorphAssignmentIdentity identity = new NpcMorphAssignmentIdentity("SKYRIM.ESM", "housecarlwhiterun");
        MorphsFeature.Update targetSelected = feature.dispatch(new MorphsFeature.Select(NameIdentity.of("Lydia")));
        MorphsFeature.Update npcSelected = feature.dispatch(new MorphsFeature.SelectNpc(identity));

        assertEquals(MorphsFeature.OutcomeKind.CHANGED, created.outcomeKind());
        assertTrue(created.frame().selection().isEmpty());
        assertEquals(identity, created.frame().npcSelection().orElseThrow());
        MorphsFeature.SelectedOwner.NpcMorphAssignment createdOwner =
                assertInstanceOf(MorphsFeature.SelectedOwner.NpcMorphAssignment.class,
                        created.frame().editor().orElseThrow().owner());
        assertEquals("Lydia", createdOwner.npc().getDisplayName());
        assertEquals("A2C94", createdOwner.npc().getFormId());
        assertTrue(targetSelected.frame().npcSelection().isEmpty());
        assertEquals(NameIdentity.of("Lydia"), targetSelected.frame().selection().orElseThrow());
        assertInstanceOf(MorphsFeature.SelectedOwner.CustomMorphTarget.class,
                targetSelected.frame().editor().orElseThrow().owner());
        assertTrue(npcSelected.frame().selection().isEmpty());
        assertEquals(identity, npcSelected.frame().npcSelection().orElseThrow());
        assertInstanceOf(MorphsFeature.SelectedOwner.NpcMorphAssignment.class,
                npcSelected.frame().editor().orElseThrow().owner());
    }

    /** NPC filtering and ordering preserve a visible plugin/editor identity even when display names repeat. */
    @Test
    void filtersAndSortsNpcsWithoutRetargetingSelection() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings()));
        projectFlow.apply(NpcMorphAssignmentEdits.create("Lydia", "Skyrim.esm", "HousecarlWhiterun",
                "NordRace", "000A2C94"));
        projectFlow.apply(NpcMorphAssignmentEdits.create("Lydia", "Companion.esp", "SecondLydia",
                "BretonRace", "0000BEEF"));
        projectFlow.apply(NpcMorphAssignmentEdits.create("Aela", "Skyrim.esm", "AelaTheHuntress",
                "NordRace", "0000A123"));
        MorphsFeature feature = new MorphsFeature(projectFlow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        NpcMorphAssignmentIdentity selected = new NpcMorphAssignmentIdentity("Skyrim.esm", "HousecarlWhiterun");
        feature.dispatch(new MorphsFeature.SelectNpc(selected));

        MorphsFeature.Update sorted = feature.dispatch(new MorphsFeature.ChangeNpcSort(
                MorphsFeature.NpcSortOrder.PLUGIN_ASCENDING));
        MorphsFeature.Update hidden = feature.dispatch(new MorphsFeature.ChangeNpcFilter("BretonRace"));
        MorphsFeature.Update revealed = feature.dispatch(new MorphsFeature.ChangeNpcFilter(""));
        feature.dispatch(new MorphsFeature.SelectNpc(selected));
        projectFlow.apply(NpcMorphAssignmentEdits.removeNpc(new NpcMorphAssignmentIdentity(
                "Companion.esp", "SecondLydia")));
        MorphsFeature.Update refreshed = feature.acceptProjectFrame(projectFlow.frame(), false);

        assertEquals(List.of("Companion.esp/SecondLydia", "Skyrim.esm/AelaTheHuntress",
                        "Skyrim.esm/HousecarlWhiterun"), sorted.frame().visibleNpcs().stream()
                .map(npc -> npc.getPluginName() + "/" + npc.getEditorId()).toList());
        assertEquals(selected, sorted.frame().npcSelection().orElseThrow());
        assertEquals(List.of("Companion.esp/SecondLydia"), hidden.frame().visibleNpcs().stream()
                .map(npc -> npc.getPluginName() + "/" + npc.getEditorId()).toList());
        assertTrue(hidden.frame().npcSelection().isEmpty());
        assertTrue(revealed.frame().npcSelection().isEmpty());
        assertEquals(selected, refreshed.frame().npcSelection().orElseThrow());
    }

    /** NPC relationship edits stay on the selected identity and Project cascades survive rename and removal. */
    @Test
    void editsNpcRelationshipsThroughProjectAndDropsStalePresetSelection() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings()));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(SliderPresetEdits.create("Beta"));
        projectFlow.apply(NpcMorphAssignmentEdits.create("Lydia", "Skyrim.esm", "HousecarlWhiterun",
                "NordRace", "000A2C94"));
        MorphsFeature feature = new MorphsFeature(projectFlow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        NpcMorphAssignmentIdentity identity = new NpcMorphAssignmentIdentity("SKYRIM.ESM", "housecarlwhiterun");
        feature.dispatch(new MorphsFeature.SelectNpc(identity));

        MorphsFeature.Update assigned = feature.dispatch(new MorphsFeature.AssignSliderPreset(NameIdentity.of("alpha")));
        MorphsFeature.Update rejected = feature.dispatch(new MorphsFeature.AssignSliderPreset(NameIdentity.of("Missing")));
        feature.dispatch(new MorphsFeature.SelectAssignedSliderPreset(NameIdentity.of("Alpha")));
        projectFlow.apply(SliderPresetEdits.rename("Alpha", "Gamma"));
        MorphsFeature.Update renamed = feature.acceptProjectFrame(projectFlow.frame(), false);
        projectFlow.apply(SliderPresetEdits.delete("Gamma"));
        MorphsFeature.Update removed = feature.acceptProjectFrame(projectFlow.frame(), false);

        assertEquals(List.of("Alpha"), assigned.frame().editor().orElseThrow().assignedPresets().stream()
                .map(preset -> preset.getName()).toList());
        assertEquals(ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND,
                rejected.frame().diagnostics().getFirst().getCode());
        assertEquals(List.of("Alpha"), rejected.frame().editor().orElseThrow().assignedPresets().stream()
                .map(preset -> preset.getName()).toList());
        assertEquals(identity, renamed.frame().npcSelection().orElseThrow());
        assertEquals(List.of("Gamma"), renamed.frame().editor().orElseThrow().assignedPresets().stream()
                .map(preset -> preset.getName()).toList());
        assertTrue(renamed.frame().editor().orElseThrow().assignedSelection().isEmpty());
        assertTrue(removed.frame().editor().orElseThrow().assignedPresets().isEmpty());
    }

    /** A filtered clear captures plugin/editor identities and cannot remove a later matching NPC. */
    @Test
    void confirmedNpcClearRemovesOnlyCapturedVisibleIdentities() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings()));
        projectFlow.apply(NpcMorphAssignmentEdits.create("Lydia", "Skyrim.esm", "HousecarlWhiterun",
                "NordRace", "000A2C94"));
        projectFlow.apply(NpcMorphAssignmentEdits.create("Lydia", "Companion.esp", "SecondLydia",
                "BretonRace", "0000BEEF"));
        MorphsFeature feature = new MorphsFeature(projectFlow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new MorphsFeature.ChangeNpcFilter("Companion"));
        feature.dispatch(new MorphsFeature.SelectNpc(new NpcMorphAssignmentIdentity("Companion.esp", "SecondLydia")));

        MorphsFeature.Update requested = feature.dispatch(new MorphsFeature.RequestClearVisibleNpcs());
        projectFlow.apply(NpcMorphAssignmentEdits.create("Another", "Companion.esp", "ThirdNpc",
                "NordRace", "0000C001"));
        MorphsFeature.Update blocked = feature.dispatch(new MorphsFeature.ChangeNpcFilter(""));
        MorphsFeature.Update confirmed = feature.respond(requested.effect().orElseThrow().token(), true);

        MorphsFeature.ConfirmClearVisibleNpcs clearEffect = assertInstanceOf(
                MorphsFeature.ConfirmClearVisibleNpcs.class, requested.effect().orElseThrow());
        assertEquals(List.of(new NpcMorphAssignmentIdentity("Companion.esp", "SecondLydia")),
                clearEffect.npcs());
        assertTrue(!blocked.accepted());
        assertEquals(List.of("Companion.esp/ThirdNpc", "Skyrim.esm/HousecarlWhiterun"),
                projectFlow.frame().snapshot().getNpcMorphAssignments().stream()
                        .map(npc -> npc.getPluginName() + "/" + npc.getEditorId()).toList());
        assertTrue(confirmed.frame().npcSelection().isEmpty());
    }

    /** A confirmed relationship edit addresses its frozen NPC identity after external selection changes. */
    @Test
    void rejectedNpcRelationshipRemovalDoesNotRetargetAnotherNpc() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings()));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(NpcMorphAssignmentEdits.create("Lydia", "Skyrim.esm", "HousecarlWhiterun",
                "NordRace", "000A2C94"));
        projectFlow.apply(NpcMorphAssignmentEdits.create("Lydia", "Companion.esp", "SecondLydia",
                "BretonRace", "0000BEEF"));
        NpcMorphAssignmentIdentity first = new NpcMorphAssignmentIdentity("Skyrim.esm", "HousecarlWhiterun");
        NpcMorphAssignmentIdentity second = new NpcMorphAssignmentIdentity("Companion.esp", "SecondLydia");
        projectFlow.apply(NpcMorphAssignmentEdits.addSliderPreset(first, "Alpha"));
        projectFlow.apply(NpcMorphAssignmentEdits.addSliderPreset(second, "Alpha"));
        MorphsFeature feature = new MorphsFeature(projectFlow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new MorphsFeature.SelectNpc(first));
        feature.dispatch(new MorphsFeature.SelectAssignedSliderPreset(NameIdentity.of("Alpha")));
        MorphsFeature.Update requested = feature.dispatch(new MorphsFeature.RemoveAssignedSliderPreset());
        projectFlow.apply(NpcMorphAssignmentEdits.removeNpc(first));

        MorphsFeature.Update rejected = feature.respond(requested.effect().orElseThrow().token(), true);

        assertEquals(MorphsFeature.OutcomeKind.REJECTED, rejected.outcomeKind());
        assertEquals(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_NOT_FOUND,
                rejected.frame().diagnostics().getFirst().getCode());
        assertTrue(rejected.frame().npcSelection().isEmpty());
        assertEquals(List.of("Alpha"), projectFlow.frame().snapshot().getNpcMorphAssignments().getFirst()
                .getSliderPresetNames());
    }

    /**
     * A condition-bearing name remains intact while creation publishes and selects only the immutable value accepted
     * by the authoritative Project flow.
     */
    @Test
    void createsBodyGenConditionTargetThroughProjectFlowAndSelectsIt() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings()));
        MorphsFeature feature = new MorphsFeature(projectFlow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));

        MorphsFeature.Update update = feature.dispatch(new MorphsFeature.Create("  All|Female  "));

        assertTrue(update.accepted());
        assertEquals(MorphsFeature.OutcomeKind.CHANGED, update.outcomeKind());
        assertEquals(List.of("All|Female"), update.frame().visibleTargets().stream()
                .map(target -> target.getName()).toList());
        assertEquals(NameIdentity.of("All|Female"), update.frame().selection().orElseThrow());
        assertEquals(List.of("All|Female"), projectFlow.frame().snapshot().getCustomMorphTargets().stream()
                .map(target -> target.getName()).toList());
    }

    /**
     * Creation captures exactly one independently random relationship from the eligible Project catalog without
     * making a seed, sequence, or distribution part of compatibility.
     */
    @Test
    void creationAutomaticallyAssignsOneEligibleSliderPreset() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings()));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(SliderPresetEdits.create("Beta"));
        MorphsFeature feature = new MorphsFeature(projectFlow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC), new Random(107L));

        MorphsFeature.Update created = feature.dispatch(new MorphsFeature.Create("All|Female"));
        List<String> assignments = created.frame().editor().orElseThrow().owner().sliderPresetNames();

        assertEquals(1, assignments.size());
        assertTrue(Set.of("Alpha", "Beta").contains(assignments.getFirst()));
    }

    /**
     * Relationship intents resolve case-insensitive identities through ProjectSession and retain the accepted
     * assignment when a later request names a missing Slider Preset.
     */
    @Test
    void editsSliderPresetRelationshipsWithoutBypassingProjectIntegrity() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings()));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(SliderPresetEdits.create("Beta"));
        projectFlow.apply(CustomMorphTargetEdits.create("All|Female"));
        MorphsFeature feature = new MorphsFeature(projectFlow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new MorphsFeature.Select(NameIdentity.of("all|female")));

        MorphsFeature.Update assigned = feature.dispatch(
                new MorphsFeature.AssignSliderPreset(NameIdentity.of("ALPHA")));
        MorphsFeature.Update rejected = feature.dispatch(
                new MorphsFeature.AssignSliderPreset(NameIdentity.of("Missing")));

        assertEquals(MorphsFeature.OutcomeKind.CHANGED, assigned.outcomeKind());
        assertEquals(List.of("Alpha"), assigned.frame().editor().orElseThrow().assignedPresets().stream()
                .map(preset -> preset.getName()).toList());
        assertEquals(List.of("Beta"), assigned.frame().editor().orElseThrow().availablePresets().stream()
                .map(preset -> preset.getName()).toList());
        assertEquals(MorphsFeature.OutcomeKind.REJECTED, rejected.outcomeKind());
        assertEquals(ProjectDiagnosticCodes.SLIDER_PRESET_NOT_FOUND,
                rejected.frame().diagnostics().getFirst().getCode());
        assertEquals(List.of("Alpha"), rejected.frame().editor().orElseThrow().assignedPresets().stream()
                .map(preset -> preset.getName()).toList());
    }

    /**
     * Sorting and Project row replacement retain a visible logical identity, while filtering or deletion clears it
     * permanently instead of restoring or retargeting the selection.
     */
    @Test
    void reconcilesSelectionByIdentityAcrossFilteringSortingAndProjectRefresh() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings()));
        projectFlow.apply(CustomMorphTargetEdits.create("Alpha"));
        projectFlow.apply(CustomMorphTargetEdits.create("Beta"));
        projectFlow.apply(CustomMorphTargetEdits.create("Gamma"));
        MorphsFeature feature = new MorphsFeature(projectFlow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new MorphsFeature.Select(NameIdentity.of("Beta")));

        MorphsFeature.Update sorted = feature.dispatch(
                new MorphsFeature.ChangeSort(MorphsFeature.SortOrder.NAME_DESCENDING));
        MorphsFeature.Update hidden = feature.dispatch(new MorphsFeature.ChangeFilter("alp"));
        MorphsFeature.Update revealed = feature.dispatch(new MorphsFeature.ChangeFilter(""));
        feature.dispatch(new MorphsFeature.Select(NameIdentity.of("Beta")));
        projectFlow.apply(CustomMorphTargetEdits.create("Delta"));
        MorphsFeature.Update refreshed = feature.acceptProjectFrame(projectFlow.frame(), false);
        projectFlow.apply(CustomMorphTargetEdits.delete("beta"));
        MorphsFeature.Update removed = feature.acceptProjectFrame(projectFlow.frame(), false);

        assertEquals(List.of("Gamma", "Beta", "Alpha"), sorted.frame().visibleTargets().stream()
                .map(target -> target.getName()).toList());
        assertEquals(NameIdentity.of("Beta"), sorted.frame().selection().orElseThrow());
        assertEquals(List.of("Alpha"), hidden.frame().visibleTargets().stream()
                .map(target -> target.getName()).toList());
        assertTrue(hidden.frame().selection().isEmpty());
        assertTrue(revealed.frame().selection().isEmpty());
        assertEquals(NameIdentity.of("Beta"), refreshed.frame().selection().orElseThrow());
        assertTrue(removed.frame().selection().isEmpty());
    }

    /**
     * Clear-visible confirmation captures one immutable identity set and prevents later control gestures from
     * changing the operand while the destructive decision is pending.
     */
    @Test
    void confirmedClearDeletesOnlyTheCapturedVisibleTargets() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings()));
        projectFlow.apply(CustomMorphTargetEdits.create("Alpha"));
        projectFlow.apply(CustomMorphTargetEdits.create("Beta"));
        projectFlow.apply(CustomMorphTargetEdits.create("Gamma"));
        MorphsFeature feature = new MorphsFeature(projectFlow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new MorphsFeature.ChangeFilter("alp"));

        MorphsFeature.Update requested = feature.dispatch(new MorphsFeature.RequestClearVisible());
        MorphsFeature.ConfirmClearVisibleTargets effect = assertInstanceOf(
                MorphsFeature.ConfirmClearVisibleTargets.class, requested.effect().orElseThrow());
        MorphsFeature.Update blocked = feature.dispatch(new MorphsFeature.ChangeFilter(""));
        MorphsFeature.Update confirmed = feature.respond(effect.token(), true);

        assertEquals(List.of(NameIdentity.of("Alpha")), effect.targets());
        assertTrue(requested.accepted());
        assertTrue(!blocked.accepted());
        assertEquals(MorphsFeature.OutcomeKind.CHANGED, confirmed.outcomeKind());
        assertEquals(List.of("Beta", "Gamma"), projectFlow.frame().snapshot().getCustomMorphTargets().stream()
                .map(target -> target.getName()).toList());
    }

    /**
     * Relationship bulk-add, selection, rename reconciliation, removal, and confirmed clear all operate on stable
     * Slider Preset identities and always render the accepted Project snapshot.
     */
    @Test
    void managesAllRelationshipsWithoutSilentlyRetargetingAssignedSelection() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings()));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(SliderPresetEdits.create("Beta"));
        projectFlow.apply(SliderPresetEdits.create("Gamma"));
        projectFlow.apply(CustomMorphTargetEdits.create("All|Female", List.of("Alpha")));
        MorphsFeature feature = new MorphsFeature(projectFlow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new MorphsFeature.Select(NameIdentity.of("All|Female")));

        MorphsFeature.Update assignedAll = feature.dispatch(new MorphsFeature.AssignAllSliderPresets());
        feature.dispatch(new MorphsFeature.SelectAssignedSliderPreset(NameIdentity.of("Beta")));
        MorphsFeature.Update clearedSelection = feature.dispatch(
                new MorphsFeature.ClearAssignedSliderPresetSelection());
        feature.dispatch(new MorphsFeature.SelectAssignedSliderPreset(NameIdentity.of("Beta")));
        projectFlow.apply(SliderPresetEdits.rename("Beta", "Delta"));
        MorphsFeature.Update renamed = feature.acceptProjectFrame(projectFlow.frame(), false);
        feature.dispatch(new MorphsFeature.SelectAssignedSliderPreset(NameIdentity.of("Delta")));
        MorphsFeature.Update requestedRemoval = feature.dispatch(new MorphsFeature.RemoveAssignedSliderPreset());
        MorphsFeature.Update cancelledRemoval = feature.respond(
                requestedRemoval.effect().orElseThrow().token(), false);
        MorphsFeature.Update requestedAgain = feature.dispatch(new MorphsFeature.RemoveAssignedSliderPreset());
        MorphsFeature.Update removed = feature.respond(requestedAgain.effect().orElseThrow().token(), true);
        MorphsFeature.Update requested = feature.dispatch(new MorphsFeature.RequestClearAssignments());
        MorphsFeature.Update cleared = feature.respond(requested.effect().orElseThrow().token(), true);

        assertEquals(List.of("Alpha", "Beta", "Gamma"), assignedAll.frame().editor().orElseThrow()
                .assignedPresets().stream().map(preset -> preset.getName()).toList());
        assertTrue(clearedSelection.frame().editor().orElseThrow().assignedSelection().isEmpty());
        assertEquals(NameIdentity.of("All|Female"), renamed.frame().selection().orElseThrow());
        assertTrue(renamed.frame().editor().orElseThrow().assignedSelection().isEmpty());
        MorphsFeature.ConfirmRemoveAssignment removeEffect = assertInstanceOf(
                MorphsFeature.ConfirmRemoveAssignment.class, requestedRemoval.effect().orElseThrow());
        assertEquals(new MorphsFeature.SelectedOwner.Identity.CustomMorphTarget(NameIdentity.of("All|Female")),
                removeEffect.owner().identity());
        assertEquals(NameIdentity.of("Delta"), removeEffect.preset());
        assertEquals(List.of("Alpha", "Delta", "Gamma"), cancelledRemoval.frame().editor().orElseThrow()
                .assignedPresets().stream().map(preset -> preset.getName()).toList());
        assertEquals(NameIdentity.of("Delta"), cancelledRemoval.frame().editor().orElseThrow()
                .assignedSelection().orElseThrow());
        assertEquals(List.of("Alpha", "Gamma"), removed.frame().editor().orElseThrow().assignedPresets().stream()
                .map(preset -> preset.getName()).toList());
        MorphsFeature.ConfirmClearAssignments clearEffect = assertInstanceOf(
                MorphsFeature.ConfirmClearAssignments.class, requested.effect().orElseThrow());
        assertEquals(new MorphsFeature.SelectedOwner.Identity.CustomMorphTarget(NameIdentity.of("All|Female")),
                clearEffect.owner().identity());
        assertTrue(cleared.frame().editor().orElseThrow().assignedPresets().isEmpty());
    }

    /**
     * Target and NPC type-ahead keep the two catalogs mutually exclusive, drop assigned-preset selection on switch,
     * preserve diagnostics, and leave state untouched on misses or same-row re-matches.
     */
    @Test
    void typeAheadAndNpcTypeAheadRespectMutuallyExclusiveSelectionAndPreserveDiagnostics() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings()));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(CustomMorphTargetEdits.create("Alpha", List.of("Alpha")));
        projectFlow.apply(CustomMorphTargetEdits.create("Beta", List.of("Alpha")));
        projectFlow.apply(NpcMorphAssignmentEdits.create("Lydia", "Skyrim.esm", "HousecarlWhiterun",
                "NordRace", "000A2C94"));
        projectFlow.apply(NpcMorphAssignmentEdits.create("Lyra", "Skyrim.esm", "LyraEditor",
                "NordRace", "000A2C95"));
        MorphsFeature feature = new MorphsFeature(projectFlow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new MorphsFeature.Select(NameIdentity.of("Alpha")));
        feature.dispatch(new MorphsFeature.SelectAssignedSliderPreset(NameIdentity.of("Alpha")));

        // Seed a durable diagnostic; type-ahead misses and switches must preserve it.
        MorphsFeature.Update rejected = feature.dispatch(new MorphsFeature.Create("   "));
        assertFalse(rejected.frame().diagnostics().isEmpty());

        MorphsFeature.Update miss = feature.dispatch(new MorphsFeature.TypeAhead('z'));
        assertFalse(miss.accepted());
        assertSame(rejected.frame(), miss.frame());

        MorphsFeature.Update toBeta = feature.dispatch(new MorphsFeature.TypeAhead('b'));
        assertTrue(toBeta.accepted());
        assertEquals(NameIdentity.of("Beta"), toBeta.frame().selection().orElseThrow());
        assertTrue(toBeta.frame().editor().orElseThrow().assignedSelection().isEmpty());
        assertEquals(rejected.frame().diagnostics(), toBeta.frame().diagnostics());

        // Re-matching Beta when opposite catalog is empty keeps assignedSelection without publishing.
        feature.dispatch(new MorphsFeature.SelectAssignedSliderPreset(NameIdentity.of("Alpha")));
        MorphsFeature.Frame beforeSame = feature.frame();
        MorphsFeature.Update sameBeta = feature.dispatch(new MorphsFeature.TypeAhead('b'));
        assertTrue(sameBeta.accepted());
        assertSame(beforeSame, sameBeta.frame());
        assertEquals(NameIdentity.of("Alpha"),
                sameBeta.frame().editor().orElseThrow().assignedSelection().orElseThrow());

        // NPC type-ahead clears target selection and assignedSelection while preserving diagnostics.
        MorphsFeature.Update toLydia = feature.dispatch(new MorphsFeature.NpcTypeAhead('l'));
        assertTrue(toLydia.accepted());
        assertTrue(toLydia.frame().selection().isEmpty());
        assertEquals(new NpcMorphAssignmentIdentity("Skyrim.esm", "HousecarlWhiterun"),
                toLydia.frame().npcSelection().orElseThrow());
        assertTrue(toLydia.frame().editor().orElseThrow().assignedSelection().isEmpty());
        assertEquals(rejected.frame().diagnostics(), toLydia.frame().diagnostics());

        MorphsFeature.Update npcMiss = feature.dispatch(new MorphsFeature.NpcTypeAhead('z'));
        assertFalse(npcMiss.accepted());
        assertSame(toLydia.frame(), npcMiss.frame());

        // Target type-ahead switches back from NPC selection while preserving diagnostics.
        MorphsFeature.Update toAlpha = feature.dispatch(new MorphsFeature.TypeAhead('a'));
        assertTrue(toAlpha.accepted());
        assertEquals(NameIdentity.of("Alpha"), toAlpha.frame().selection().orElseThrow());
        assertTrue(toAlpha.frame().npcSelection().isEmpty());
        assertEquals(rejected.frame().diagnostics(), toAlpha.frame().diagnostics());
    }

    /** Creating a Custom Morph Target retains the NPC catalog's active sort order. */
    @Test
    void createCustomMorphTargetPreservesNpcSortOrder() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings()));
        projectFlow.apply(NpcMorphAssignmentEdits.create("Aela", "Skyrim.esm", "AelaEditor",
                "NordRace", "0000A123"));
        projectFlow.apply(NpcMorphAssignmentEdits.create("Lydia", "Companion.esp", "LydiaEditor",
                "BretonRace", "0000BEEF"));
        MorphsFeature feature = new MorphsFeature(projectFlow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new MorphsFeature.ChangeNpcSort(MorphsFeature.NpcSortOrder.PLUGIN_ASCENDING));

        MorphsFeature.Update created = feature.dispatch(new MorphsFeature.Create("All|Female"));

        assertTrue(created.accepted());
        assertEquals(List.of("Companion.esp/LydiaEditor", "Skyrim.esm/AelaEditor"),
                created.frame().visibleNpcs().stream()
                        .map(npc -> npc.getPluginName() + "/" + npc.getEditorId()).toList());
    }

    /**
     * Validation is durable feature state: a rejected create keeps its diagnostic in the committed frame until it is
     * dismissed.
     */
    @Test
    void publishesValidationFramesUntilDismissed() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings()));
        MorphsFeature feature = new MorphsFeature(projectFlow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));

        MorphsFeature.Update rejected = feature.dispatch(new MorphsFeature.Create("   "));
        assertEquals(rejected.frame(), feature.frame());
        MorphsFeature.Update dismissed = feature.dispatch(new MorphsFeature.DismissDiagnostics());

        assertEquals(MorphsFeature.OutcomeKind.REJECTED, rejected.outcomeKind());
        assertEquals(ProjectDiagnosticCodes.CUSTOM_MORPH_TARGET_NAME_REQUIRED,
                rejected.frame().diagnostics().getFirst().getCode());
        assertTrue(dismissed.frame().diagnostics().isEmpty());
        assertEquals(dismissed.frame(), feature.frame());
    }

    /**
     * Remove confirmation captures the selected target; cancelling preserves it, while confirming removes it and
     * leaves no selection instead of silently moving to a neighboring row.
     */
    @Test
    void removeConfirmationNeverRetargetsSelection() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings()));
        projectFlow.apply(CustomMorphTargetEdits.create("Alpha"));
        projectFlow.apply(CustomMorphTargetEdits.create("Beta"));
        MorphsFeature feature = new MorphsFeature(projectFlow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new MorphsFeature.Select(NameIdentity.of("Beta")));

        MorphsFeature.Update requested = feature.dispatch(new MorphsFeature.RequestRemove());
        MorphsFeature.Update cancelled = feature.respond(requested.effect().orElseThrow().token(), false);
        MorphsFeature.Update requestedAgain = feature.dispatch(new MorphsFeature.RequestRemove());
        MorphsFeature.Update removed = feature.respond(requestedAgain.effect().orElseThrow().token(), true);

        MorphsFeature.ConfirmRemoveTarget removeTarget = assertInstanceOf(
                MorphsFeature.ConfirmRemoveTarget.class, requested.effect().orElseThrow());
        assertEquals(NameIdentity.of("Beta"), removeTarget.target());
        assertEquals(NameIdentity.of("Beta"), cancelled.frame().selection().orElseThrow());
        assertEquals(List.of("Alpha"), removed.frame().visibleTargets().stream()
                .map(target -> target.getName()).toList());
        assertTrue(removed.frame().selection().isEmpty());
        assertTrue(feature.dispatch(new MorphsFeature.ClearSelection()).accepted());
    }

    /**
     * SelectedOwner centralizes logical identity, assigned preset inspection, and all four relationship ProjectEdit
     * builders across both owner kinds, while SelectedEditor enforces null-safety and defensive list ownership.
     */
    @Test
    void selectedOwnerAndSelectedEditorEnforceInvariantsAndBuildRelationshipEdits() {
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", ProjectSessions.create(emptySettings()));
        flow.apply(SliderPresetEdits.create("Alpha"));
        flow.apply(SliderPresetEdits.create("Beta"));
        flow.apply(CustomMorphTargetEdits.create("All|Female"));
        flow.apply(CustomMorphTargetEdits.create("OtherTarget"));
        flow.apply(NpcMorphAssignmentEdits.create("Lydia", "Skyrim.esm", "HousecarlWhiterun",
                "NordRace", "000A2C94"));
        flow.apply(NpcMorphAssignmentEdits.create("Aela", "Skyrim.esm", "AelaTheHuntress",
                "NordRace", "0000A123"));
        CustomMorphTargetSnapshot targetSnapshot = flow.frame().snapshot().getCustomMorphTargets().stream()
                .filter(target -> target.getName().equals("All|Female")).findFirst().orElseThrow();
        CustomMorphTargetSnapshot otherTargetSnapshot = flow.frame().snapshot().getCustomMorphTargets().stream()
                .filter(target -> target.getName().equals("OtherTarget")).findFirst().orElseThrow();
        NpcMorphAssignmentSnapshot npcSnapshot = flow.frame().snapshot().getNpcMorphAssignments().stream()
                .filter(npc -> npc.getEditorId().equals("HousecarlWhiterun")).findFirst().orElseThrow();
        NpcMorphAssignmentSnapshot otherNpcSnapshot = flow.frame().snapshot().getNpcMorphAssignments().stream()
                .filter(npc -> npc.getEditorId().equals("AelaTheHuntress")).findFirst().orElseThrow();
        SliderPresetSnapshot alpha = flow.frame().snapshot().getSliderPresets().getFirst();
        SliderPresetSnapshot beta = flow.frame().snapshot().getSliderPresets().get(1);

        assertThrows(NullPointerException.class, () -> new MorphsFeature.SelectedOwner.CustomMorphTarget(null));
        assertThrows(NullPointerException.class, () -> new MorphsFeature.SelectedOwner.NpcMorphAssignment(null));
        assertThrows(NullPointerException.class,
                () -> new MorphsFeature.SelectedOwner.Identity.CustomMorphTarget(null));
        assertThrows(NullPointerException.class,
                () -> new MorphsFeature.SelectedOwner.Identity.NpcMorphAssignment(null));

        MorphsFeature.SelectedOwner targetOwner = new MorphsFeature.SelectedOwner.CustomMorphTarget(targetSnapshot);
        MorphsFeature.SelectedOwner otherTargetOwner =
                new MorphsFeature.SelectedOwner.CustomMorphTarget(otherTargetSnapshot);
        MorphsFeature.SelectedOwner npcOwner = new MorphsFeature.SelectedOwner.NpcMorphAssignment(npcSnapshot);
        MorphsFeature.SelectedOwner otherNpcOwner =
                new MorphsFeature.SelectedOwner.NpcMorphAssignment(otherNpcSnapshot);

        MorphsFeature.SelectedOwner.Identity expectedTargetId =
                new MorphsFeature.SelectedOwner.Identity.CustomMorphTarget(NameIdentity.of("all|female"));
        MorphsFeature.SelectedOwner.Identity expectedNpcId =
                new MorphsFeature.SelectedOwner.Identity.NpcMorphAssignment(
                        new NpcMorphAssignmentIdentity("SKYRIM.ESM", "housecarlwhiterun"));
        assertEquals(expectedTargetId, targetOwner.identity());
        assertEquals(expectedTargetId.hashCode(), targetOwner.identity().hashCode());
        assertEquals(expectedNpcId, npcOwner.identity());
        assertEquals(expectedNpcId.hashCode(), npcOwner.identity().hashCode());
        assertNotEquals(targetOwner.identity(), npcOwner.identity());
        assertNotEquals(targetOwner.identity(), otherTargetOwner.identity());
        assertNotEquals(npcOwner.identity(), otherNpcOwner.identity());
        assertTrue(targetOwner.sliderPresetNames().isEmpty());
        assertTrue(npcOwner.sliderPresetNames().isEmpty());

        flow.apply(targetOwner.addSliderPreset("Alpha"));
        assertEquals(List.of("Alpha"), flow.frame().snapshot().getCustomMorphTargets().stream()
                .filter(target -> target.getName().equals("All|Female")).findFirst().orElseThrow()
                .getSliderPresetNames());
        flow.apply(targetOwner.addSliderPresets(List.of("Alpha", "Beta")));
        assertEquals(List.of("Alpha", "Beta"), flow.frame().snapshot().getCustomMorphTargets().stream()
                .filter(target -> target.getName().equals("All|Female")).findFirst().orElseThrow()
                .getSliderPresetNames());
        flow.apply(targetOwner.removeSliderPreset("Alpha"));
        assertEquals(List.of("Beta"), flow.frame().snapshot().getCustomMorphTargets().stream()
                .filter(target -> target.getName().equals("All|Female")).findFirst().orElseThrow()
                .getSliderPresetNames());
        flow.apply(targetOwner.clearSliderPresets());
        assertTrue(flow.frame().snapshot().getCustomMorphTargets().stream()
                .filter(target -> target.getName().equals("All|Female")).findFirst().orElseThrow()
                .getSliderPresetNames().isEmpty());

        flow.apply(npcOwner.addSliderPreset("Alpha"));
        assertEquals(List.of("Alpha"), flow.frame().snapshot().getNpcMorphAssignments().stream()
                .filter(npc -> npc.getEditorId().equals("HousecarlWhiterun")).findFirst().orElseThrow()
                .getSliderPresetNames());
        flow.apply(npcOwner.addSliderPresets(List.of("Alpha", "Beta")));
        assertEquals(List.of("Alpha", "Beta"), flow.frame().snapshot().getNpcMorphAssignments().stream()
                .filter(npc -> npc.getEditorId().equals("HousecarlWhiterun")).findFirst().orElseThrow()
                .getSliderPresetNames());
        flow.apply(npcOwner.removeSliderPreset("Alpha"));
        assertEquals(List.of("Beta"), flow.frame().snapshot().getNpcMorphAssignments().stream()
                .filter(npc -> npc.getEditorId().equals("HousecarlWhiterun")).findFirst().orElseThrow()
                .getSliderPresetNames());
        flow.apply(npcOwner.clearSliderPresets());
        assertTrue(flow.frame().snapshot().getNpcMorphAssignments().stream()
                .filter(npc -> npc.getEditorId().equals("HousecarlWhiterun")).findFirst().orElseThrow()
                .getSliderPresetNames().isEmpty());

        // Refresh owner snapshots to confirm identity remains equal across distinct snapshot instances.
        flow.apply(targetOwner.addSliderPreset("Alpha"));
        CustomMorphTargetSnapshot refreshedTargetSnapshot = flow.frame().snapshot().getCustomMorphTargets().stream()
                .filter(target -> target.getName().equals("All|Female")).findFirst().orElseThrow();
        MorphsFeature.SelectedOwner refreshedTarget =
                new MorphsFeature.SelectedOwner.CustomMorphTarget(refreshedTargetSnapshot);
        assertNotSame(targetSnapshot, refreshedTargetSnapshot);
        assertEquals(targetOwner.identity(), refreshedTarget.identity());
        assertEquals(targetOwner.identity().hashCode(), refreshedTarget.identity().hashCode());
        assertEquals(List.of("Alpha"), refreshedTarget.sliderPresetNames());

        flow.apply(npcOwner.addSliderPreset("Alpha"));
        NpcMorphAssignmentSnapshot refreshedNpcSnapshot = flow.frame().snapshot().getNpcMorphAssignments().stream()
                .filter(npc -> npc.getEditorId().equals("HousecarlWhiterun")).findFirst().orElseThrow();
        MorphsFeature.SelectedOwner refreshedNpc =
                new MorphsFeature.SelectedOwner.NpcMorphAssignment(refreshedNpcSnapshot);
        assertNotSame(npcSnapshot, refreshedNpcSnapshot);
        assertEquals(npcOwner.identity(), refreshedNpc.identity());
        assertEquals(npcOwner.identity().hashCode(), refreshedNpc.identity().hashCode());
        assertEquals(List.of("Alpha"), refreshedNpc.sliderPresetNames());

        List<SliderPresetSnapshot> mutableAssigned = new ArrayList<>(List.of(alpha));
        List<SliderPresetSnapshot> mutableAvailable = new ArrayList<>(List.of(beta));
        MorphsFeature.SelectedEditor editor = new MorphsFeature.SelectedEditor(
                refreshedTarget, mutableAssigned, mutableAvailable, Optional.of(NameIdentity.of("Alpha")));
        mutableAssigned.clear();
        mutableAvailable.clear();
        assertEquals(1, editor.assignedPresets().size());
        assertEquals(1, editor.availablePresets().size());
        assertThrows(UnsupportedOperationException.class, () -> editor.assignedPresets().add(beta));
        assertThrows(UnsupportedOperationException.class, () -> editor.availablePresets().add(alpha));
        assertThrows(NullPointerException.class,
                () -> new MorphsFeature.SelectedEditor(null, List.of(), List.of(), Optional.empty()));
        assertThrows(NullPointerException.class,
                () -> new MorphsFeature.SelectedEditor(refreshedTarget, null, List.of(), Optional.empty()));
        assertThrows(NullPointerException.class,
                () -> new MorphsFeature.SelectedEditor(refreshedTarget, List.of(), null, Optional.empty()));
        assertThrows(NullPointerException.class,
                () -> new MorphsFeature.SelectedEditor(refreshedTarget, List.of(), List.of(), null));
    }

    /**
     * Frame carries one canonical SelectedEditor and derives selection() and npcSelection() directly from it,
     * keeping both catalog selections structurally mutually exclusive across every transition.
     */
    @Test
    void frameDerivesSelectionsFromSingleCanonicalSelectedEditor() {
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", ProjectSessions.create(emptySettings()));
        flow.apply(SliderPresetEdits.create("Alpha"));
        flow.apply(CustomMorphTargetEdits.create("All|Female", List.of("Alpha")));
        flow.apply(NpcMorphAssignmentEdits.create("Lydia", "Skyrim.esm", "HousecarlWhiterun",
                "NordRace", "000A2C94"));
        CustomMorphTargetSnapshot targetSnapshot = flow.frame().snapshot().getCustomMorphTargets().getFirst();
        NpcMorphAssignmentSnapshot npcSnapshot = flow.frame().snapshot().getNpcMorphAssignments().getFirst();
        SliderPresetSnapshot alpha = flow.frame().snapshot().getSliderPresets().getFirst();
        NpcMorphAssignmentIdentity lydiaId = new NpcMorphAssignmentIdentity("Skyrim.esm", "HousecarlWhiterun");

        MorphsFeature.SelectedEditor targetEditor = new MorphsFeature.SelectedEditor(
                new MorphsFeature.SelectedOwner.CustomMorphTarget(targetSnapshot),
                List.of(alpha), List.of(), Optional.empty());
        MorphsFeature.SelectedEditor npcEditor = new MorphsFeature.SelectedEditor(
                new MorphsFeature.SelectedOwner.NpcMorphAssignment(npcSnapshot),
                List.of(), List.of(alpha), Optional.empty());

        MorphsFeature.Frame emptyFrame = new MorphsFeature.Frame(1L, 1L, List.of(targetSnapshot), "",
                MorphsFeature.SortOrder.NAME_ASCENDING, Optional.empty(), MorphsFeature.OutcomeKind.NONE, List.of(),
                List.of(npcSnapshot), "", MorphsFeature.NpcSortOrder.DISPLAY_NAME_ASCENDING);
        MorphsFeature.Frame targetFrame = new MorphsFeature.Frame(2L, 1L, List.of(targetSnapshot), "",
                MorphsFeature.SortOrder.NAME_ASCENDING, Optional.of(targetEditor), MorphsFeature.OutcomeKind.NONE,
                List.of(), List.of(npcSnapshot), "", MorphsFeature.NpcSortOrder.DISPLAY_NAME_ASCENDING);
        MorphsFeature.Frame npcFrame = new MorphsFeature.Frame(3L, 1L, List.of(targetSnapshot), "",
                MorphsFeature.SortOrder.NAME_ASCENDING, Optional.of(npcEditor), MorphsFeature.OutcomeKind.NONE,
                List.of(), List.of(npcSnapshot), "", MorphsFeature.NpcSortOrder.DISPLAY_NAME_ASCENDING);

        assertTrue(emptyFrame.editor().isEmpty());
        assertTrue(emptyFrame.selection().isEmpty());
        assertTrue(emptyFrame.npcSelection().isEmpty());

        assertEquals(Optional.of(NameIdentity.of("All|Female")), targetFrame.selection());
        assertTrue(targetFrame.npcSelection().isEmpty());

        assertTrue(npcFrame.selection().isEmpty());
        assertEquals(Optional.of(lydiaId), npcFrame.npcSelection());

        MorphsFeature feature = new MorphsFeature(flow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        MorphsFeature.Update selectedTarget = feature.dispatch(new MorphsFeature.Select(NameIdentity.of("All|Female")));
        assertEquals(Optional.of(NameIdentity.of("All|Female")), selectedTarget.frame().selection());
        assertTrue(selectedTarget.frame().npcSelection().isEmpty());
        assertEquals(new MorphsFeature.SelectedOwner.Identity.CustomMorphTarget(NameIdentity.of("All|Female")),
                selectedTarget.frame().editor().orElseThrow().owner().identity());

        feature.dispatch(new MorphsFeature.SelectAssignedSliderPreset(NameIdentity.of("Alpha")));
        MorphsFeature.Update sameTargetAgain = feature.dispatch(
                new MorphsFeature.Select(NameIdentity.of("all|female")));
        assertEquals(Optional.of(NameIdentity.of("Alpha")),
                sameTargetAgain.frame().editor().orElseThrow().assignedSelection());

        MorphsFeature.Update switchedToNpc = feature.dispatch(new MorphsFeature.SelectNpc(lydiaId));
        assertTrue(switchedToNpc.frame().selection().isEmpty());
        assertEquals(Optional.of(lydiaId), switchedToNpc.frame().npcSelection());
        assertEquals(new MorphsFeature.SelectedOwner.Identity.NpcMorphAssignment(lydiaId),
                switchedToNpc.frame().editor().orElseThrow().owner().identity());
        assertTrue(switchedToNpc.frame().editor().orElseThrow().assignedSelection().isEmpty());

        // Project replacement (resetSelection = true) clears owner and assigned selection together.
        WorkbenchProjectFlow replacementFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings()));
        replacementFlow.apply(NpcMorphAssignmentEdits.create("Lydia", "Skyrim.esm", "HousecarlWhiterun",
                "NordRace", "000A2C94"));
        replacementFlow.apply(SliderPresetEdits.create("Beta"));
        MorphsFeature.Update reset = feature.acceptProjectFrame(replacementFlow.frame(), true);
        assertTrue(reset.frame().editor().isEmpty());
        assertTrue(reset.frame().selection().isEmpty());
        assertTrue(reset.frame().npcSelection().isEmpty());
    }

    /**
     * NPC Morph Assignment owners share the same Slider Preset relationship lifecycle as Custom Morph Targets
     * through SelectedEditor: assign all, select/clear assigned selection, confirmed removal, and confirmed clear.
     */
    @Test
    void managesAllNpcRelationshipsThroughUnifiedSelectedOwnerFlow() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings()));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(SliderPresetEdits.create("Beta"));
        projectFlow.apply(SliderPresetEdits.create("Gamma"));
        projectFlow.apply(NpcMorphAssignmentEdits.create("Lydia", "Skyrim.esm", "HousecarlWhiterun",
                "NordRace", "000A2C94"));
        NpcMorphAssignmentIdentity lydia = new NpcMorphAssignmentIdentity("Skyrim.esm", "HousecarlWhiterun");
        MorphsFeature feature = new MorphsFeature(projectFlow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));

        // Without any selected owner, relationship intents are refused.
        assertFalse(feature.dispatch(new MorphsFeature.AssignSliderPreset(NameIdentity.of("Alpha"))).accepted());
        assertFalse(feature.dispatch(new MorphsFeature.AssignAllSliderPresets()).accepted());
        assertFalse(feature.dispatch(new MorphsFeature.SelectAssignedSliderPreset(NameIdentity.of("Alpha"))).accepted());
        assertFalse(feature.dispatch(new MorphsFeature.RemoveAssignedSliderPreset()).accepted());
        assertFalse(feature.dispatch(new MorphsFeature.RequestClearAssignments()).accepted());

        feature.dispatch(new MorphsFeature.SelectNpc(lydia));
        assertFalse(feature.dispatch(new MorphsFeature.RequestClearAssignments()).accepted());
        assertFalse(feature.dispatch(new MorphsFeature.RemoveAssignedSliderPreset()).accepted());

        MorphsFeature.Update assignedAll = feature.dispatch(new MorphsFeature.AssignAllSliderPresets());
        MorphsFeature.SelectedEditor afterAssignAll = assignedAll.frame().editor().orElseThrow();
        assertInstanceOf(MorphsFeature.SelectedOwner.NpcMorphAssignment.class, afterAssignAll.owner());
        assertEquals(List.of("Alpha", "Beta", "Gamma"),
                afterAssignAll.assignedPresets().stream().map(SliderPresetSnapshot::getName).toList());
        assertTrue(afterAssignAll.availablePresets().isEmpty());

        MorphsFeature.Update selectedAssigned = feature.dispatch(
                new MorphsFeature.SelectAssignedSliderPreset(NameIdentity.of("Beta")));
        assertEquals(Optional.of(NameIdentity.of("Beta")),
                selectedAssigned.frame().editor().orElseThrow().assignedSelection());

        MorphsFeature.Update clearedAssignedSelection = feature.dispatch(
                new MorphsFeature.ClearAssignedSliderPresetSelection());
        assertTrue(clearedAssignedSelection.accepted());
        assertTrue(clearedAssignedSelection.frame().editor().orElseThrow().assignedSelection().isEmpty());

        feature.dispatch(new MorphsFeature.SelectAssignedSliderPreset(NameIdentity.of("Beta")));
        MorphsFeature.Update removeRequest = feature.dispatch(new MorphsFeature.RemoveAssignedSliderPreset());
        MorphsFeature.ConfirmRemoveAssignment removeEffect = assertInstanceOf(
                MorphsFeature.ConfirmRemoveAssignment.class, removeRequest.effect().orElseThrow());
        assertEquals(new MorphsFeature.SelectedOwner.Identity.NpcMorphAssignment(lydia),
                removeEffect.owner().identity());
        assertEquals(NameIdentity.of("Beta"), removeEffect.preset());
        MorphsFeature.Update afterRemove = feature.respond(removeEffect.token(), true);
        assertEquals(List.of("Alpha", "Gamma"), afterRemove.frame().editor().orElseThrow().assignedPresets().stream()
                .map(SliderPresetSnapshot::getName).toList());
        assertEquals(List.of("Beta"), afterRemove.frame().editor().orElseThrow().availablePresets().stream()
                .map(SliderPresetSnapshot::getName).toList());
        assertTrue(afterRemove.frame().editor().orElseThrow().assignedSelection().isEmpty());

        MorphsFeature.Update clearRequest = feature.dispatch(new MorphsFeature.RequestClearAssignments());
        MorphsFeature.ConfirmClearAssignments clearEffect = assertInstanceOf(
                MorphsFeature.ConfirmClearAssignments.class, clearRequest.effect().orElseThrow());
        assertEquals(new MorphsFeature.SelectedOwner.Identity.NpcMorphAssignment(lydia),
                clearEffect.owner().identity());
        MorphsFeature.Update afterClear = feature.respond(clearEffect.token(), true);
        assertTrue(afterClear.frame().editor().orElseThrow().assignedPresets().isEmpty());
        assertEquals(List.of("Alpha", "Beta", "Gamma"), afterClear.frame().editor().orElseThrow().availablePresets()
                .stream().map(SliderPresetSnapshot::getName).toList());
    }

    /**
     * Every record in the two-level sealed Effect hierarchy validates positive tokens, non-null operands, defensive
     * immutable copies, and non-empty lists on bulk clears and Fill Empty.
     */
    @Test
    void sealedEffectRecordsEnforceTokenNullDefensiveCopyAndNonEmptyInvariants() {
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", ProjectSessions.create(emptySettings()));
        flow.apply(SliderPresetEdits.create("Alpha"));
        flow.apply(CustomMorphTargetEdits.create("All|Female"));
        flow.apply(NpcMorphAssignmentEdits.create("Lydia", "Skyrim.esm", "HousecarlWhiterun",
                "NordRace", "000A2C94"));
        CustomMorphTargetSnapshot targetSnapshot = flow.frame().snapshot().getCustomMorphTargets().getFirst();
        NpcMorphAssignmentSnapshot npcSnapshot = flow.frame().snapshot().getNpcMorphAssignments().getFirst();
        SliderPresetSnapshot presetSnapshot = flow.frame().snapshot().getSliderPresets().getFirst();
        NameIdentity targetId = NameIdentity.of("All|Female");
        NameIdentity presetId = NameIdentity.of("Alpha");
        NpcMorphAssignmentIdentity npcId = new NpcMorphAssignmentIdentity("Skyrim.esm", "HousecarlWhiterun");
        MorphsFeature.SelectedOwner targetOwner = new MorphsFeature.SelectedOwner.CustomMorphTarget(targetSnapshot);
        MorphsFeature.SelectedOwner npcOwner = new MorphsFeature.SelectedOwner.NpcMorphAssignment(npcSnapshot);

        // ConfirmRemoveTarget
        assertThrows(IllegalArgumentException.class, () -> new MorphsFeature.ConfirmRemoveTarget(0, targetId));
        assertThrows(IllegalArgumentException.class, () -> new MorphsFeature.ConfirmRemoveTarget(-3, targetId));
        assertThrows(NullPointerException.class, () -> new MorphsFeature.ConfirmRemoveTarget(1, null));
        MorphsFeature.ConfirmRemoveTarget removeTarget = new MorphsFeature.ConfirmRemoveTarget(1, targetId);
        assertInstanceOf(MorphsFeature.Confirm.class, removeTarget);
        assertEquals(1, removeTarget.token());
        assertEquals(targetId, removeTarget.target());

        // ConfirmRemoveNpc
        assertThrows(IllegalArgumentException.class, () -> new MorphsFeature.ConfirmRemoveNpc(0, npcSnapshot));
        assertThrows(NullPointerException.class, () -> new MorphsFeature.ConfirmRemoveNpc(1, null));
        MorphsFeature.ConfirmRemoveNpc removeNpc = new MorphsFeature.ConfirmRemoveNpc(2, npcSnapshot);
        assertInstanceOf(MorphsFeature.Confirm.class, removeNpc);
        assertSame(npcSnapshot, removeNpc.npc());

        // ConfirmClearVisibleTargets
        List<NameIdentity> mutableTargets = new ArrayList<>(List.of(targetId));
        List<NameIdentity> nullElementTargets = new ArrayList<>();
        nullElementTargets.add(null);
        assertThrows(IllegalArgumentException.class,
                () -> new MorphsFeature.ConfirmClearVisibleTargets(0, List.of(targetId)));
        assertThrows(NullPointerException.class, () -> new MorphsFeature.ConfirmClearVisibleTargets(1, null));
        assertThrows(IllegalArgumentException.class, () -> new MorphsFeature.ConfirmClearVisibleTargets(1, List.of()));
        assertThrows(NullPointerException.class,
                () -> new MorphsFeature.ConfirmClearVisibleTargets(1, nullElementTargets));
        MorphsFeature.ConfirmClearVisibleTargets clearTargets =
                new MorphsFeature.ConfirmClearVisibleTargets(3, mutableTargets);
        mutableTargets.clear();
        assertInstanceOf(MorphsFeature.Confirm.class, clearTargets);
        assertEquals(List.of(targetId), clearTargets.targets());
        assertThrows(UnsupportedOperationException.class, () -> clearTargets.targets().add(targetId));

        // ConfirmClearVisibleNpcs
        List<NpcMorphAssignmentIdentity> mutableNpcs = new ArrayList<>(List.of(npcId));
        List<NpcMorphAssignmentIdentity> nullElementNpcs = new ArrayList<>();
        nullElementNpcs.add(null);
        assertThrows(IllegalArgumentException.class,
                () -> new MorphsFeature.ConfirmClearVisibleNpcs(0, List.of(npcId)));
        assertThrows(NullPointerException.class, () -> new MorphsFeature.ConfirmClearVisibleNpcs(1, null));
        assertThrows(IllegalArgumentException.class, () -> new MorphsFeature.ConfirmClearVisibleNpcs(1, List.of()));
        assertThrows(NullPointerException.class,
                () -> new MorphsFeature.ConfirmClearVisibleNpcs(1, nullElementNpcs));
        MorphsFeature.ConfirmClearVisibleNpcs clearNpcs = new MorphsFeature.ConfirmClearVisibleNpcs(4, mutableNpcs);
        mutableNpcs.clear();
        assertInstanceOf(MorphsFeature.Confirm.class, clearNpcs);
        assertEquals(List.of(npcId), clearNpcs.npcs());
        assertThrows(UnsupportedOperationException.class, () -> clearNpcs.npcs().add(npcId));

        // ConfirmRemoveAssignment
        assertThrows(IllegalArgumentException.class,
                () -> new MorphsFeature.ConfirmRemoveAssignment(0, targetOwner, presetId));
        assertThrows(NullPointerException.class,
                () -> new MorphsFeature.ConfirmRemoveAssignment(1, null, presetId));
        assertThrows(NullPointerException.class,
                () -> new MorphsFeature.ConfirmRemoveAssignment(1, targetOwner, null));
        MorphsFeature.ConfirmRemoveAssignment removeAssignment =
                new MorphsFeature.ConfirmRemoveAssignment(5, npcOwner, presetId);
        assertInstanceOf(MorphsFeature.Confirm.class, removeAssignment);
        assertEquals(npcOwner, removeAssignment.owner());
        assertEquals(presetId, removeAssignment.preset());

        // ConfirmClearAssignments
        assertThrows(IllegalArgumentException.class, () -> new MorphsFeature.ConfirmClearAssignments(0, targetOwner));
        assertThrows(NullPointerException.class, () -> new MorphsFeature.ConfirmClearAssignments(1, null));
        MorphsFeature.ConfirmClearAssignments clearAssignments =
                new MorphsFeature.ConfirmClearAssignments(6, targetOwner);
        assertInstanceOf(MorphsFeature.Confirm.class, clearAssignments);
        assertEquals(targetOwner, clearAssignments.owner());

        // FillEmpty
        List<NpcMorphAssignmentIdentity> mutableFillNpcs = new ArrayList<>(List.of(npcId));
        List<SliderPresetSnapshot> mutablePresets = new ArrayList<>(List.of(presetSnapshot));
        List<SliderPresetSnapshot> nullElementPresets = new ArrayList<>();
        nullElementPresets.add(null);
        assertThrows(IllegalArgumentException.class,
                () -> new MorphsFeature.FillEmpty(0, List.of(npcId), List.of(presetSnapshot)));
        assertThrows(NullPointerException.class, () -> new MorphsFeature.FillEmpty(1, null, List.of(presetSnapshot)));
        assertThrows(IllegalArgumentException.class,
                () -> new MorphsFeature.FillEmpty(1, List.of(), List.of(presetSnapshot)));
        assertThrows(NullPointerException.class,
                () -> new MorphsFeature.FillEmpty(1, nullElementNpcs, List.of(presetSnapshot)));
        assertThrows(NullPointerException.class, () -> new MorphsFeature.FillEmpty(1, List.of(npcId), null));
        assertThrows(IllegalArgumentException.class, () -> new MorphsFeature.FillEmpty(1, List.of(npcId), List.of()));
        assertThrows(NullPointerException.class,
                () -> new MorphsFeature.FillEmpty(1, List.of(npcId), nullElementPresets));
        MorphsFeature.FillEmpty fillEmpty = new MorphsFeature.FillEmpty(7, mutableFillNpcs, mutablePresets);
        mutableFillNpcs.clear();
        mutablePresets.clear();
        MorphsFeature.Effect fillAsEffect = fillEmpty;
        assertFalse(fillAsEffect instanceof MorphsFeature.Confirm);
        assertEquals(7, fillEmpty.token());
        assertEquals(List.of(npcId), fillEmpty.emptyIdentities());
        assertEquals(List.of(presetSnapshot), fillEmpty.eligiblePresets());
        assertThrows(UnsupportedOperationException.class, () -> fillEmpty.emptyIdentities().add(npcId));
        assertThrows(UnsupportedOperationException.class, () -> fillEmpty.eligiblePresets().add(presetSnapshot));
    }

    /**
     * One pendingEffect slot enforces strict cross-kind token gating: Fill Empty operations reject and preserve a
     * pending Confirm, confirmation responses reject and preserve a pending Fill Empty, and unrelated intents stay
     * blocked until the matching effect resolves. Confirmation requests preserve diagnostics while RequestFillEmpty
     * clears prior diagnostics on offer.
     */
    @Test
    void crossKindTokenRejectionPreservesPendingEffectAndDiagnosticsFollowRequestRules() {
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", ProjectSessions.create(emptySettings()));
        flow.apply(SliderPresetEdits.create("Alpha"));
        flow.apply(CustomMorphTargetEdits.create("TargetOne"));
        flow.apply(NpcMorphAssignmentEdits.create("Lydia", "Skyrim.esm", "HousecarlWhiterun",
                "NordRace", "000A2C94"));
        MorphsFeature feature = new MorphsFeature(flow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        NpcMorphAssignmentIdentity lydia = new NpcMorphAssignmentIdentity("Skyrim.esm", "HousecarlWhiterun");

        // Seed a validation diagnostic; confirmation requests must retain it.
        MorphsFeature.Update rejectedCreate = feature.dispatch(new MorphsFeature.Create("   "));
        assertFalse(rejectedCreate.frame().diagnostics().isEmpty());

        feature.dispatch(new MorphsFeature.SelectNpc(lydia));
        MorphsFeature.Update removeNpcRequest = feature.dispatch(new MorphsFeature.RequestRemoveNpc());
        MorphsFeature.ConfirmRemoveNpc confirmNpc = assertInstanceOf(
                MorphsFeature.ConfirmRemoveNpc.class, removeNpcRequest.effect().orElseThrow());
        assertEquals("Lydia", confirmNpc.npc().getDisplayName());
        assertEquals(rejectedCreate.frame().diagnostics(), removeNpcRequest.frame().diagnostics());

        // Cross-kind Fill Empty calls and stale confirmation tokens must be rejected WITHOUT clearing pending Confirm.
        assertFalse(feature.cancelFillEmpty(confirmNpc.token()).accepted());
        assertFalse(feature.dispatch(new MorphsFeature.ApplyFillEmpty(
                confirmNpc.token(), List.of(NameIdentity.of("Alpha")))).accepted());
        assertFalse(feature.respond(confirmNpc.token() + 99, true).accepted());
        assertFalse(feature.dispatch(new MorphsFeature.Select(NameIdentity.of("TargetOne"))).accepted());
        assertFalse(feature.dispatch(new MorphsFeature.RequestFillEmpty()).accepted());

        // Original confirmation is still live and can be cancelled cleanly.
        assertTrue(feature.respond(confirmNpc.token(), false).accepted());
        assertFalse(feature.respond(confirmNpc.token(), true).accepted());

        // RequestFillEmpty clears prior diagnostics when emitting FillEmpty.
        MorphsFeature.Update fillRequest = feature.dispatch(new MorphsFeature.RequestFillEmpty());
        MorphsFeature.FillEmpty fillEmpty = assertInstanceOf(
                MorphsFeature.FillEmpty.class, fillRequest.effect().orElseThrow());
        assertTrue(fillRequest.frame().diagnostics().isEmpty());
        assertEquals(List.of(lydia), fillEmpty.emptyIdentities());

        // Cross-kind confirm responses and mismatched Fill Empty tokens must reject WITHOUT clearing pending FillEmpty.
        assertFalse(feature.respond(fillEmpty.token(), true).accepted());
        assertFalse(feature.respond(fillEmpty.token(), false).accepted());
        assertFalse(feature.cancelFillEmpty(fillEmpty.token() + 99).accepted());
        assertFalse(feature.dispatch(new MorphsFeature.ApplyFillEmpty(
                fillEmpty.token() + 99, List.of(NameIdentity.of("Alpha")))).accepted());
        assertFalse(feature.dispatch(new MorphsFeature.Select(NameIdentity.of("TargetOne"))).accepted());
        assertFalse(feature.dispatch(new MorphsFeature.RequestRemoveNpc()).accepted());

        // Original Fill Empty offer is still live and applies through gated ApplyFillEmpty dispatch.
        MorphsFeature.Update applied = feature.dispatch(new MorphsFeature.ApplyFillEmpty(
                fillEmpty.token(), List.of(NameIdentity.of("Alpha"))));
        assertTrue(applied.accepted());
        assertEquals(MorphsFeature.OutcomeKind.CHANGED, applied.outcomeKind());
        assertEquals(List.of("Alpha"), flow.frame().snapshot().getNpcMorphAssignments().getFirst()
                .getSliderPresetNames());
        assertFalse(feature.cancelFillEmpty(fillEmpty.token()).accepted());

        // Confirming ConfirmRemoveNpc deletes the captured NPC and clears selection without retargeting.
        feature.dispatch(new MorphsFeature.SelectNpc(lydia));
        MorphsFeature.ConfirmRemoveNpc removeNpc = assertInstanceOf(MorphsFeature.ConfirmRemoveNpc.class,
                feature.dispatch(new MorphsFeature.RequestRemoveNpc()).effect().orElseThrow());
        MorphsFeature.Update removedNpc = feature.respond(removeNpc.token(), true);
        assertTrue(removedNpc.accepted());
        assertEquals(MorphsFeature.OutcomeKind.CHANGED, removedNpc.outcomeKind());
        assertTrue(flow.frame().snapshot().getNpcMorphAssignments().isEmpty());
        assertTrue(removedNpc.frame().npcSelection().isEmpty());
    }

    /**
     * Project replacement (resetSelection = true) invalidates both a pending Confirm and a pending Fill Empty so
     * stale tokens cannot mutate the new Project, while a non-replacement external update (resetSelection = false)
     * preserves both pending effects against their frozen operands.
     */
    @Test
    void projectReplacementInvalidatesPendingEffectsWhileExternalUpdatesPreserveThem() {
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", ProjectSessions.create(emptySettings()));
        flow.apply(SliderPresetEdits.create("Alpha"));
        flow.apply(CustomMorphTargetEdits.create("TargetA"));
        flow.apply(NpcMorphAssignmentEdits.create("Lydia", "Skyrim.esm", "HousecarlWhiterun",
                "NordRace", "000A2C94"));
        MorphsFeature feature = new MorphsFeature(flow,
                Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new MorphsFeature.Select(NameIdentity.of("TargetA")));

        // 1. Non-replacement external update preserves a pending Confirm; confirming acts on frozen operand.
        MorphsFeature.ConfirmRemoveTarget firstConfirm = assertInstanceOf(
                MorphsFeature.ConfirmRemoveTarget.class,
                feature.dispatch(new MorphsFeature.RequestRemove()).effect().orElseThrow());
        flow.apply(CustomMorphTargetEdits.create("TargetB"));
        feature.acceptProjectFrame(flow.frame(), false);
        assertFalse(feature.dispatch(new MorphsFeature.Select(NameIdentity.of("TargetB"))).accepted());
        assertTrue(feature.respond(firstConfirm.token(), true).accepted());
        assertEquals(List.of("TargetB"), flow.frame().snapshot().getCustomMorphTargets().stream()
                .map(CustomMorphTargetSnapshot::getName).toList());

        // 2. Project replacement invalidates a pending Confirm even if the new Project recreates the same target.
        feature.dispatch(new MorphsFeature.Select(NameIdentity.of("TargetB")));
        MorphsFeature.ConfirmRemoveTarget replacedConfirm = assertInstanceOf(
                MorphsFeature.ConfirmRemoveTarget.class,
                feature.dispatch(new MorphsFeature.RequestRemove()).effect().orElseThrow());
        WorkbenchProjectFlow.Update firstNew = flow.request(WorkbenchProjectFlow.Intent.NEW);
        flow.respond(firstNew.effect().orElseThrow().token(), WorkbenchProjectFlow.Response.discard());
        flow.apply(SliderPresetEdits.create("Alpha"));
        flow.apply(CustomMorphTargetEdits.create("TargetB"));
        flow.apply(NpcMorphAssignmentEdits.create("Lydia", "Skyrim.esm", "HousecarlWhiterun",
                "NordRace", "000A2C94"));
        feature.acceptProjectFrame(flow.frame(), true);

        assertFalse(feature.respond(replacedConfirm.token(), true).accepted());
        assertEquals(List.of("TargetB"), flow.frame().snapshot().getCustomMorphTargets().stream()
                .map(CustomMorphTargetSnapshot::getName).toList());
        assertTrue(feature.dispatch(new MorphsFeature.Select(NameIdentity.of("TargetB"))).accepted());

        // 3. Non-replacement external update preserves a pending FillEmpty; ApplyFillEmpty fills only frozen NPCs.
        MorphsFeature.FillEmpty preservedFill = assertInstanceOf(
                MorphsFeature.FillEmpty.class,
                feature.dispatch(new MorphsFeature.RequestFillEmpty()).effect().orElseThrow());
        flow.apply(NpcMorphAssignmentEdits.create("Aela", "Skyrim.esm", "Aela01", "NordRace", "0000A123"));
        feature.acceptProjectFrame(flow.frame(), false);
        assertFalse(feature.dispatch(new MorphsFeature.Select(NameIdentity.of("TargetB"))).accepted());
        assertTrue(feature.dispatch(new MorphsFeature.ApplyFillEmpty(
                preservedFill.token(), List.of(NameIdentity.of("Alpha")))).accepted());
        assertEquals(List.of("Alpha"), flow.frame().snapshot().getNpcMorphAssignments().stream()
                .filter(npc -> npc.getEditorId().equals("HousecarlWhiterun")).findFirst().orElseThrow()
                .getSliderPresetNames());
        assertTrue(flow.frame().snapshot().getNpcMorphAssignments().stream()
                .filter(npc -> npc.getEditorId().equals("Aela01")).findFirst().orElseThrow()
                .getSliderPresetNames().isEmpty());

        // 4. Project replacement invalidates a pending FillEmpty so ApplyFillEmpty and cancelFillEmpty reject as stale.
        MorphsFeature.FillEmpty replacedFill = assertInstanceOf(
                MorphsFeature.FillEmpty.class,
                feature.dispatch(new MorphsFeature.RequestFillEmpty()).effect().orElseThrow());
        WorkbenchProjectFlow.Update secondNew = flow.request(WorkbenchProjectFlow.Intent.NEW);
        flow.respond(secondNew.effect().orElseThrow().token(), WorkbenchProjectFlow.Response.discard());
        flow.apply(SliderPresetEdits.create("Alpha"));
        flow.apply(NpcMorphAssignmentEdits.create("Aela", "Skyrim.esm", "Aela01", "NordRace", "0000A123"));
        feature.acceptProjectFrame(flow.frame(), true);

        assertFalse(feature.dispatch(new MorphsFeature.ApplyFillEmpty(
                replacedFill.token(), List.of(NameIdentity.of("Alpha")))).accepted());
        assertFalse(feature.cancelFillEmpty(replacedFill.token()).accepted());
        assertTrue(flow.frame().snapshot().getNpcMorphAssignments().getFirst().getSliderPresetNames().isEmpty());
        assertTrue(feature.dispatch(new MorphsFeature.SelectNpc(
                new NpcMorphAssignmentIdentity("Skyrim.esm", "Aela01"))).accepted());
    }
}
