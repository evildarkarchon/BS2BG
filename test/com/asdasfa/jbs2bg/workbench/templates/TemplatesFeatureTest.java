package com.asdasfa.jbs2bg.workbench.templates;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.asdasfa.jbs2bg.data.Settings;
import com.asdasfa.jbs2bg.data.Settings.DefaultSliderValue;
import com.asdasfa.jbs2bg.data.SettingsTestSupport;
import com.asdasfa.jbs2bg.filtering.NameIdentity;
import com.asdasfa.jbs2bg.project.CustomMorphTargetEdits;
import com.asdasfa.jbs2bg.project.DiagnosticSeverity;
import com.asdasfa.jbs2bg.project.FailedOutcome;
import com.asdasfa.jbs2bg.project.NpcMorphAssignmentEdits;
import com.asdasfa.jbs2bg.project.NpcMorphAssignmentSnapshot;
import com.asdasfa.jbs2bg.project.NpcPromotionOutcome;
import com.asdasfa.jbs2bg.project.ProjectDiagnostic;
import com.asdasfa.jbs2bg.project.ProjectDiagnosticCodes;
import com.asdasfa.jbs2bg.project.ProjectEdit;
import com.asdasfa.jbs2bg.project.ProjectOperationContext;
import com.asdasfa.jbs2bg.project.ProjectOutcome;
import com.asdasfa.jbs2bg.project.ProjectSession;
import com.asdasfa.jbs2bg.project.ProjectSessions;
import com.asdasfa.jbs2bg.project.SliderChoiceSnapshot;
import com.asdasfa.jbs2bg.project.SliderPresetEdits;
import com.asdasfa.jbs2bg.project.SliderPresetImportOutcome;
import com.asdasfa.jbs2bg.project.SliderPresetSnapshot;
import com.asdasfa.jbs2bg.project.SourceLocation;
import com.asdasfa.jbs2bg.presentation.ProjectOutputFormatter;
import com.asdasfa.jbs2bg.workbench.WorkbenchProjectFlow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TemplatesFeatureTest {

    @TempDir
    Path temporaryDirectory;
    // One isolated store per test, seeded by the @BeforeEach fixture.
    private Settings settings;

    /**
     * Publishes distinct profile defaults so profile switches and preview text are independently observable.
     */
    @BeforeEach
    void initializeSliderSettings() {
        Map<String, DefaultSliderValue> standard = new LinkedHashMap<>();
        standard.put("Waist", new DefaultSliderValue(0.2f, 0.8f));
        Map<String, DefaultSliderValue> uunp = new LinkedHashMap<>();
        uunp.put("Arms", new DefaultSliderValue(0.1f, 0.5f));
        settings = SettingsTestSupport.installDefaults(temporaryDirectory, standard, uunp);
    }

    /**
     * The feature declares which intents edit the Project, so the dispatch pipeline can pause exactly those while a
     * job blocks Project mutations and leave browsing, filtering and dismissals available.
     */
    @Test
    void declaresProjectEditsAsMutationsAndBrowsingAsLocal() {
        TemplatesFeature feature = new TemplatesFeature(new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(settings::snapshot)), settings::snapshot, Clock.systemUTC());

        for (TemplatesFeature.Intent mutation : List.of(
                new TemplatesFeature.Create("Alpha"),
                new TemplatesFeature.Duplicate("Alpha copy"),
                new TemplatesFeature.BeginRename(),
                new TemplatesFeature.ChangeRename("Beta"),
                new TemplatesFeature.CommitRename(),
                new TemplatesFeature.RequestRemove(),
                new TemplatesFeature.RequestClearVisible(),
                new TemplatesFeature.ChangeProfile(TemplatesFeature.Profile.UUNP),
                new TemplatesFeature.SetChoiceEnabled("Waist", true),
                new TemplatesFeature.SetChoiceRange("Waist", 0, 100),
                new TemplatesFeature.ApplyBulkValue(TemplatesFeature.GangMode.ALL, 50),
                new TemplatesFeature.ToggleGang(TemplatesFeature.GangMode.MINIMUM, true)))
            assertTrue(feature.isMutation(mutation), mutation.toString());
        for (TemplatesFeature.Intent local : List.of(
                new TemplatesFeature.Select(NameIdentity.of("Alpha")),
                new TemplatesFeature.ChangeFilter("Al"),
                new TemplatesFeature.ChangeSort(TemplatesFeature.SortOrder.NAME_DESCENDING),
                new TemplatesFeature.TypeAhead('a'),
                new TemplatesFeature.CancelRename(),
                new TemplatesFeature.ClearSelection(),
                new TemplatesFeature.DismissDiagnostics()))
            assertFalse(feature.isMutation(local), local.toString());
    }

    /**
     * Selecting a Slider Preset exposes every synthesized profile choice with exact BodyGen preview text; changing
     * profile writes through the authoritative Project flow while preserving the selected logical identity.
     */
    @Test
    void profileSwitchRebuildsSynthesizedChoicesAndPublishesExactPreview() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(settings::snapshot));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        TemplatesFeature feature = new TemplatesFeature(projectFlow, settings::snapshot,
                Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new TemplatesFeature.Select(NameIdentity.of("Alpha")));

        TemplatesFeature.EditorFrame standard = feature.frame().editor().orElseThrow();

        assertEquals(TemplatesFeature.Profile.STANDARD, standard.profile());
        assertEquals(List.of("Waist"), standard.choices().stream()
                .map(TemplatesFeature.ChoiceFrame::name).toList());
        assertEquals("Waist@0.8", standard.choices().getFirst().previewText());
        assertTrue(standard.choices().getFirst().synthesizedDefault());
        assertTrue(standard.choices().getFirst().omittedFromProjectFile());

        TemplatesFeature.Update switched = feature.dispatch(
                new TemplatesFeature.ChangeProfile(TemplatesFeature.Profile.UUNP));
        TemplatesFeature.EditorFrame uunp = switched.frame().editor().orElseThrow();

        assertTrue(switched.accepted());
        assertEquals(NameIdentity.of("Alpha"), switched.frame().selection().orElseThrow());
        assertEquals(TemplatesFeature.Profile.UUNP, uunp.profile());
        assertEquals(List.of("Arms"), uunp.choices().stream()
                .map(TemplatesFeature.ChoiceFrame::name).toList());
        assertEquals("Arms@0.5", uunp.choices().getFirst().previewText());
        assertTrue(uunp.choices().getFirst().synthesizedDefault());
    }

    /**
     * One row intent publishes the session's exact Changed/Unchanged distinction, keeps the stable preset selected,
     * and renders from the immutable value returned by ProjectSession rather than a control-local draft.
     */
    @Test
    void rowEnableEditDistinguishesChangedFromUnchangedAndPreservesSelection() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(settings::snapshot));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        TemplatesFeature feature = new TemplatesFeature(projectFlow, settings::snapshot,
                Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new TemplatesFeature.Select(NameIdentity.of("Alpha")));

        TemplatesFeature.Update changed = feature.dispatch(
                new TemplatesFeature.SetChoiceEnabled("Waist", false));
        TemplatesFeature.Update unchanged = feature.dispatch(
                new TemplatesFeature.SetChoiceEnabled("Waist", false));

        assertEquals(TemplatesFeature.OutcomeKind.CHANGED, changed.outcomeKind());
        assertFalse(changed.frame().editor().orElseThrow().choices().getFirst().enabled());
        assertEquals(NameIdentity.of("Alpha"), changed.frame().selection().orElseThrow());
        assertEquals(TemplatesFeature.OutcomeKind.UNCHANGED, unchanged.outcomeKind());
        assertEquals(NameIdentity.of("Alpha"), unchanged.frame().selection().orElseThrow());
    }

    /**
     * Row range edits publish exact live-preview text, while a reversed range is rejected by ProjectSession and the
     * editor retains the last accepted values, selection, and inline diagnostic.
     */
    @Test
    void rowRangeEditPublishesPreviewAndRetainsAcceptedStateAfterValidationRejection() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(settings::snapshot));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        TemplatesFeature feature = new TemplatesFeature(projectFlow, settings::snapshot,
                Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new TemplatesFeature.Select(NameIdentity.of("Alpha")));

        TemplatesFeature.Update changed = feature.dispatch(
                new TemplatesFeature.SetChoiceRange("Waist", 25, 75));
        TemplatesFeature.Update rejected = feature.dispatch(
                new TemplatesFeature.SetChoiceRange("Waist", 90, 10));
        TemplatesFeature.ChoiceFrame retained = rejected.frame().editor().orElseThrow().choices().getFirst();

        assertEquals(TemplatesFeature.OutcomeKind.CHANGED, changed.outcomeKind());
        assertEquals("Waist@0.35:0.65", changed.frame().editor().orElseThrow().choices().getFirst().previewText());
        assertFalse(changed.frame().editor().orElseThrow().choices().getFirst().omittedFromProjectFile());
        assertEquals(TemplatesFeature.OutcomeKind.REJECTED, rejected.outcomeKind());
        assertEquals(25, retained.minimum());
        assertEquals(75, retained.maximum());
        assertFalse(rejected.frame().diagnostics().isEmpty());
        assertEquals(NameIdentity.of("Alpha"), rejected.frame().selection().orElseThrow());
    }

    /** A disabled choice with an overflowing finite multiplier still renders a typed preview diagnostic. */
    @Test
    void disabledChoiceWithOverflowingMultiplierDoesNotBreakTemplatesRender() {
        SettingsTestSupport.replaceStandardOutput(settings, Map.of("Overflow", Float.valueOf(Float.MAX_VALUE)),
                List.of());
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(settings::snapshot));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(SliderPresetEdits.setSliderChoice("Alpha", new SliderChoiceSnapshot(
                "Overflow", false, Integer.valueOf(10), Integer.valueOf(200),
                10, 200, 100, 100, false)));
        TemplatesFeature feature = new TemplatesFeature(projectFlow, settings::snapshot,
                Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC));

        TemplatesFeature.Update selected = feature.dispatch(new TemplatesFeature.Select(NameIdentity.of("Alpha")));

        assertTrue(selected.accepted());
        assertEquals("Preview unavailable", choiceNamed(selected.frame(), "Overflow").previewText());
        assertEquals("TEMPLATE_PREVIEW_NON_FINITE", selected.frame().diagnostics().getFirst().getCode());
        assertEquals("Alpha=", ProjectOutputFormatter.generate(projectFlow.frame().snapshot(), settings.snapshot(),
                false)
                .getTemplatesText());

        SettingsTestSupport.replaceStandardOutput(settings, Map.of(), List.of());
        TemplatesFeature.Update refreshed = feature.refreshSettings();
        assertEquals("Overflow@2.0", choiceNamed(refreshed.frame(), "Overflow").previewText());
        assertTrue(refreshed.frame().diagnostics().isEmpty());
    }

    /**
     * All-Min edits every enabled row in one Project publication, leaves omitted rows untouched, and mutually
     * exclusive gang modes lock the rows without allowing the legacy All-Min/All-Max overlap.
     */
    @Test
    void gangOperationsAreAtomicEnabledOnlyAndMutuallyExclusive() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(settings::snapshot));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(SliderPresetEdits.setSliderChoice("Alpha",
                new SliderChoiceSnapshot("Arms", true, Integer.valueOf(10), Integer.valueOf(90), 10, 90,
                        10, 90, false)));
        projectFlow.apply(SliderPresetEdits.setSliderChoice("Alpha",
                projectFlow.frame().snapshot().getSliderPresets().getFirst().getSliderChoices().stream()
                        .filter(choice -> choice.getName().equals("Waist")).findFirst().orElseThrow()
                        .withEnabled(false)));
        TemplatesFeature feature = new TemplatesFeature(projectFlow, settings::snapshot,
                Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new TemplatesFeature.Select(NameIdentity.of("Alpha")));
        long beforeSequence = feature.frame().projectSequence();

        TemplatesFeature.Update allMinimum = feature.dispatch(
                new TemplatesFeature.ApplyBulkValue(TemplatesFeature.GangMode.MINIMUM, 50));

        assertEquals(TemplatesFeature.OutcomeKind.CHANGED, allMinimum.outcomeKind());
        assertEquals(beforeSequence + 1, allMinimum.frame().projectSequence());
        assertEquals(50, choiceNamed(allMinimum.frame(), "Arms").minimum());
        assertEquals(90, choiceNamed(allMinimum.frame(), "Arms").maximum());
        assertEquals(100, choiceNamed(allMinimum.frame(), "Waist").minimum());
        assertFalse(choiceNamed(allMinimum.frame(), "Waist").enabled());

        TemplatesFeature.Update minimumGang = feature.dispatch(
                new TemplatesFeature.ToggleGang(TemplatesFeature.GangMode.MINIMUM, true));
        TemplatesFeature.Update maximumGang = feature.dispatch(
                new TemplatesFeature.ToggleGang(TemplatesFeature.GangMode.MAXIMUM, true));

        assertEquals(TemplatesFeature.GangMode.MINIMUM,
                minimumGang.frame().editor().orElseThrow().gang().activeMode().orElseThrow());
        assertEquals(TemplatesFeature.GangMode.MAXIMUM,
                maximumGang.frame().editor().orElseThrow().gang().activeMode().orElseThrow());
        assertTrue(maximumGang.frame().editor().orElseThrow().gang().rowsLocked());
        assertEquals(NameIdentity.of("Alpha"), maximumGang.frame().selection().orElseThrow());
    }

    /**
     * An environmental ProjectSession failure remains distinct from validation rejection and preserves the selected
     * identity and last committed row values for controller feedback and focus restoration.
     */
    @Test
    void failedRowEditPreservesSelectionAndLastCommittedEditorFrame() {
        FailingApplySession session = new FailingApplySession(ProjectSessions.create(settings::snapshot));
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview", session);
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        session.failEdits();
        TemplatesFeature feature = new TemplatesFeature(projectFlow, settings::snapshot,
                Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new TemplatesFeature.Select(NameIdentity.of("Alpha")));

        TemplatesFeature.Update failed = feature.dispatch(
                new TemplatesFeature.SetChoiceRange("Waist", 25, 75));
        TemplatesFeature.Update failedGang = feature.dispatch(
                new TemplatesFeature.ToggleGang(TemplatesFeature.GangMode.MINIMUM, true));

        assertEquals(TemplatesFeature.OutcomeKind.FAILED, failed.outcomeKind());
        assertEquals(NameIdentity.of("Alpha"), failed.frame().selection().orElseThrow());
        assertEquals(100, choiceNamed(failed.frame(), "Waist").minimum());
        assertEquals(100, choiceNamed(failed.frame(), "Waist").maximum());
        assertEquals("TEST_SLIDER_EDIT_FAILURE", failed.frame().diagnostics().getFirst().getCode());
        assertEquals(TemplatesFeature.OutcomeKind.FAILED, failedGang.outcomeKind());
        assertTrue(failedGang.frame().editor().orElseThrow().gang().activeMode().isEmpty());
        assertFalse(failedGang.frame().editor().orElseThrow().gang().rowsLocked());
    }

    /**
     * A typed Create intent writes through the authoritative Project flow, then selects the returned logical identity
     * in the immutable Templates frame.
     */
    @Test
    void createPublishesAndSelectsTheReturnedSliderPresetIdentity() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(settings::snapshot));
        projectFlow.apply(SliderPresetEdits.create("Gamma"));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        TemplatesFeature feature = new TemplatesFeature(projectFlow, settings::snapshot,
                Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC));
        assertEquals(List.of("Alpha", "Gamma"), names(feature.frame().visiblePresets()));
        assertTrue(feature.dispatch(new TemplatesFeature.Select(NameIdentity.of("gamma"))).accepted());

        TemplatesFeature.Update created = feature.dispatch(new TemplatesFeature.Create(" Beta "));

        assertTrue(created.accepted());
        assertEquals(List.of("Alpha", "Beta", "Gamma"), names(created.frame().visiblePresets()));
        assertEquals(NameIdentity.of("Beta"), created.frame().selection().orElseThrow());
        assertEquals(projectFlow.frame().sequence(), created.frame().projectSequence());
    }

    /** Creating and selecting a preset releases state owned by the previous preset. */
    @Test
    void createSelectionClearsThePreviousPresetGangAndRename() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(settings::snapshot));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        TemplatesFeature feature = new TemplatesFeature(projectFlow, settings::snapshot,
                Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new TemplatesFeature.Select(NameIdentity.of("Alpha")));
        feature.dispatch(new TemplatesFeature.ToggleGang(TemplatesFeature.GangMode.ALL, true));
        feature.dispatch(new TemplatesFeature.BeginRename());

        TemplatesFeature.Update created = feature.dispatch(new TemplatesFeature.Create("Beta"));

        assertEquals(NameIdentity.of("Beta"), created.frame().selection().orElseThrow());
        assertTrue(created.frame().rename().isEmpty());
        assertTrue(created.frame().editor().orElseThrow().gang().activeMode().isEmpty());
    }

    /**
     * Filtering a selected identity out clears it permanently instead of retaining a hidden selection or restoring it
     * when the filter is removed.
     */
    @Test
    void filteringOutTheSelectionNeverSilentlyRestoresOrRetargetsIt() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(settings::snapshot));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(SliderPresetEdits.create("Beta"));
        TemplatesFeature feature = new TemplatesFeature(projectFlow, settings::snapshot,
                Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new TemplatesFeature.Select(NameIdentity.of("Beta")));

        TemplatesFeature.Update filtered = feature.dispatch(new TemplatesFeature.ChangeFilter("alp"));

        assertTrue(filtered.accepted());
        assertEquals(List.of("Alpha"), names(filtered.frame().visiblePresets()));
        assertTrue(filtered.frame().selection().isEmpty());

        TemplatesFeature.Update restored = feature.dispatch(new TemplatesFeature.ChangeFilter(""));

        assertEquals(List.of("Alpha", "Beta"), names(restored.frame().visiblePresets()));
        assertTrue(restored.frame().selection().isEmpty());
    }

    /**
     * Sorting retains the selected identity while type-ahead follows the visible sorted order, preserves diagnostics,
     * and rejects misses or whitespace without publishing a new revision.
     */
    @Test
    void typeAheadUsesVisibleSortedOrderPreservesDiagnosticsAndRejectsMisses() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(settings::snapshot));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(SliderPresetEdits.create("Beta"));
        projectFlow.apply(SliderPresetEdits.create("Bravo"));
        TemplatesFeature feature = new TemplatesFeature(projectFlow, settings::snapshot,
                Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new TemplatesFeature.Select(NameIdentity.of("Alpha")));

        TemplatesFeature.Update sorted = feature.dispatch(
                new TemplatesFeature.ChangeSort(TemplatesFeature.SortOrder.NAME_DESCENDING));
        assertEquals(List.of("Bravo", "Beta", "Alpha"), names(sorted.frame().visiblePresets()));
        assertEquals(NameIdentity.of("Alpha"), sorted.frame().selection().orElseThrow());

        // Trigger a durable diagnostic and verify type-ahead misses and matches both preserve it.
        TemplatesFeature.Update rejected = feature.dispatch(new TemplatesFeature.SetChoiceRange("Waist", 90, 10));
        assertFalse(rejected.frame().diagnostics().isEmpty());

        TemplatesFeature.Update miss = feature.dispatch(new TemplatesFeature.TypeAhead('z'));
        assertFalse(miss.accepted());
        assertSame(rejected.frame(), miss.frame());
        TemplatesFeature.Update space = feature.dispatch(new TemplatesFeature.TypeAhead(' '));
        assertFalse(space.accepted());
        assertSame(rejected.frame(), space.frame());

        TemplatesFeature.Update firstB = feature.dispatch(new TemplatesFeature.TypeAhead('b'));
        assertTrue(firstB.accepted());
        assertEquals(NameIdentity.of("Bravo"), firstB.frame().selection().orElseThrow());
        assertEquals(rejected.frame().diagnostics(), firstB.frame().diagnostics());

        TemplatesFeature.Update secondB = feature.dispatch(new TemplatesFeature.TypeAhead('b'));
        assertTrue(secondB.accepted());
        assertEquals(NameIdentity.of("Beta"), secondB.frame().selection().orElseThrow());
        assertEquals(rejected.frame().diagnostics(), secondB.frame().diagnostics());
    }

    /**
     * Moving selection by type-ahead releases the previous preset's gang lock and rename draft, whereas re-matching
     * the already-selected preset keeps them intact without publishing a redundant revision.
     */
    @Test
    void typeAheadSelectionClearsThePreviousPresetGangAndRenameOnlyWhenSelectionChanges() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(settings::snapshot));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(SliderPresetEdits.create("Beta"));
        TemplatesFeature feature = new TemplatesFeature(projectFlow, settings::snapshot,
                Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new TemplatesFeature.Select(NameIdentity.of("Alpha")));
        feature.dispatch(new TemplatesFeature.ToggleGang(TemplatesFeature.GangMode.ALL, true));
        feature.dispatch(new TemplatesFeature.BeginRename());
        TemplatesFeature.Frame beforeSame = feature.frame();

        TemplatesFeature.Update same = feature.dispatch(new TemplatesFeature.TypeAhead('a'));
        assertTrue(same.accepted());
        assertSame(beforeSame, same.frame());
        assertTrue(same.frame().rename().isPresent());
        assertTrue(same.frame().editor().orElseThrow().gang().rowsLocked());

        TemplatesFeature.Update selected = feature.dispatch(new TemplatesFeature.TypeAhead('b'));
        assertTrue(selected.accepted());
        assertEquals(NameIdentity.of("Beta"), selected.frame().selection().orElseThrow());
        assertTrue(selected.frame().rename().isEmpty());
        assertTrue(selected.frame().editor().orElseThrow().gang().activeMode().isEmpty());
        assertFalse(selected.frame().editor().orElseThrow().gang().rowsLocked());
    }

    /**
     * Duplicate targets the selected logical identity, copies its immutable value through ProjectSession, and selects
     * the returned canonical copy.
     */
    @Test
    void duplicateCopiesTheSelectedSliderPresetAndSelectsTheCopy() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(settings::snapshot));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(SliderPresetEdits.setUunp("Alpha", true));
        TemplatesFeature feature = new TemplatesFeature(projectFlow, settings::snapshot,
                Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new TemplatesFeature.Select(NameIdentity.of("alpha")));

        TemplatesFeature.Update duplicated = feature.dispatch(new TemplatesFeature.Duplicate(" Beta "));

        assertTrue(duplicated.accepted());
        assertEquals(List.of("Alpha", "Beta"), names(duplicated.frame().visiblePresets()));
        assertEquals(NameIdentity.of("Beta"), duplicated.frame().selection().orElseThrow());
        assertTrue(duplicated.frame().visiblePresets().get(1).isUunp());
    }

    /** Duplicating and selecting a copy releases state owned by the source preset. */
    @Test
    void duplicateSelectionClearsTheSourcePresetGangAndRename() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(settings::snapshot));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        TemplatesFeature feature = new TemplatesFeature(projectFlow, settings::snapshot,
                Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new TemplatesFeature.Select(NameIdentity.of("Alpha")));
        feature.dispatch(new TemplatesFeature.ToggleGang(TemplatesFeature.GangMode.ALL, true));
        feature.dispatch(new TemplatesFeature.BeginRename());

        TemplatesFeature.Update duplicated = feature.dispatch(new TemplatesFeature.Duplicate("Beta"));

        assertEquals(NameIdentity.of("Beta"), duplicated.frame().selection().orElseThrow());
        assertTrue(duplicated.frame().rename().isEmpty());
        assertTrue(duplicated.frame().editor().orElseThrow().gang().activeMode().isEmpty());
    }

    /**
     * Inline rename retains its draft and structured validation after rejection, then a valid retry closes the editor
     * and publishes the complete relationship cascade under the returned identity.
     */
    @Test
    void inlineRenameRetainsRejectedDraftThenPublishesReferentialCascade() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(settings::snapshot));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(SliderPresetEdits.create("Beta"));
        projectFlow.apply(CustomMorphTargetEdits.create("All|Female", List.of("Alpha")));
        projectFlow.apply(NpcMorphAssignmentEdits.addNpc(new NpcMorphAssignmentSnapshot(
                "Aela", "Skyrim.esm", "Aela", "NordRace", "1A696", List.of("Alpha"))));
        TemplatesFeature feature = new TemplatesFeature(projectFlow, settings::snapshot,
                Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new TemplatesFeature.Select(NameIdentity.of("Alpha")));
        feature.dispatch(new TemplatesFeature.BeginRename());
        feature.dispatch(new TemplatesFeature.ChangeRename("Beta"));

        TemplatesFeature.Update rejected = feature.dispatch(new TemplatesFeature.CommitRename());

        assertFalse(rejected.accepted());
        assertEquals("Beta", rejected.frame().rename().orElseThrow().draft());
        assertEquals(ProjectDiagnosticCodes.SLIDER_PRESET_NAME_DUPLICATE,
                rejected.frame().rename().orElseThrow().diagnostics().getFirst().getCode());
        assertEquals(NameIdentity.of("Alpha"), rejected.frame().selection().orElseThrow());

        feature.dispatch(new TemplatesFeature.ChangeRename("Gamma"));
        TemplatesFeature.Update renamed = feature.dispatch(new TemplatesFeature.CommitRename());

        assertTrue(renamed.accepted());
        assertTrue(renamed.frame().rename().isEmpty());
        assertEquals(NameIdentity.of("Gamma"), renamed.frame().selection().orElseThrow());
        assertEquals(List.of("Gamma"), projectFlow.frame().snapshot().getCustomMorphTargets().getFirst()
                .getSliderPresetNames());
        assertEquals(List.of("Gamma"), projectFlow.frame().snapshot().getNpcMorphAssignments().getFirst()
                .getSliderPresetNames());
    }

    /** Selecting another preset abandons a rename draft owned by the previous selection. */
    @Test
    void selectingAnotherPresetCancelsThePreviousInlineRename() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(settings::snapshot));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(SliderPresetEdits.create("Beta"));
        TemplatesFeature feature = new TemplatesFeature(projectFlow, settings::snapshot,
                Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new TemplatesFeature.Select(NameIdentity.of("Alpha")));
        feature.dispatch(new TemplatesFeature.BeginRename());
        feature.dispatch(new TemplatesFeature.ChangeRename("Gamma"));

        TemplatesFeature.Update selected = feature.dispatch(new TemplatesFeature.Select(NameIdentity.of("Beta")));

        assertEquals(NameIdentity.of("Beta"), selected.frame().selection().orElseThrow());
        assertTrue(selected.frame().rename().isEmpty());
        assertFalse(feature.dispatch(new TemplatesFeature.CommitRename()).accepted());
        assertEquals(List.of("Alpha", "Beta"), names(feature.frame().visiblePresets()));
    }

    /**
     * Remove freezes the selected identity into a confirmation and, once confirmed, clears selection rather than
     * retargeting the remaining row while ProjectSession removes every relationship atomically.
     */
    @Test
    void confirmedRemoveDeletesTheCapturedIdentityWithoutRetargetingSelection() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(settings::snapshot));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(SliderPresetEdits.create("Beta"));
        projectFlow.apply(CustomMorphTargetEdits.create("All|Female", List.of("Alpha", "Beta")));
        TemplatesFeature feature = new TemplatesFeature(projectFlow, settings::snapshot,
                Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new TemplatesFeature.Select(NameIdentity.of("Alpha")));

        TemplatesFeature.Update requested = feature.dispatch(new TemplatesFeature.RequestRemove());

        TemplatesFeature.Effect confirmation = requested.effect().orElseThrow();
        assertEquals(TemplatesFeature.EffectKind.CONFIRM_REMOVE, confirmation.kind());
        assertEquals(List.of(NameIdentity.of("Alpha")), confirmation.identities());
        assertEquals(List.of("Alpha", "Beta"), names(requested.frame().visiblePresets()));

        TemplatesFeature.Update removed = feature.respond(confirmation.token(), true);

        assertTrue(removed.accepted());
        assertEquals(List.of("Beta"), names(removed.frame().visiblePresets()));
        assertTrue(removed.frame().selection().isEmpty());
        assertEquals(List.of("Beta"), projectFlow.frame().snapshot().getCustomMorphTargets().getFirst()
                .getSliderPresetNames());
    }

    /**
     * Clear Visible captures the filtered identity set and removes only those Slider Presets and their references in
     * one authoritative edit, preserving every hidden preset.
     */
    @Test
    void confirmedClearVisiblePreservesHiddenSliderPresetsAndRelationships() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(settings::snapshot));
        projectFlow.apply(SliderPresetEdits.create("Alpha"));
        projectFlow.apply(SliderPresetEdits.create("Beta"));
        projectFlow.apply(SliderPresetEdits.create("Gamma"));
        projectFlow.apply(CustomMorphTargetEdits.create("All|Female", List.of("Alpha", "Beta", "Gamma")));
        TemplatesFeature feature = new TemplatesFeature(projectFlow, settings::snapshot,
                Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC));
        feature.dispatch(new TemplatesFeature.ChangeFilter("bet"));

        TemplatesFeature.Update requested = feature.dispatch(new TemplatesFeature.RequestClearVisible());

        TemplatesFeature.Effect confirmation = requested.effect().orElseThrow();
        assertEquals(TemplatesFeature.EffectKind.CONFIRM_CLEAR_VISIBLE, confirmation.kind());
        assertEquals(List.of(NameIdentity.of("Beta")), confirmation.identities());

        TemplatesFeature.Update cleared = feature.respond(confirmation.token(), true);

        assertTrue(cleared.accepted());
        assertTrue(cleared.frame().visiblePresets().isEmpty());
        assertEquals(List.of("Alpha", "Gamma"), projectFlow.frame().snapshot().getSliderPresets().stream()
                .map(SliderPresetSnapshot::getName).toList());
        assertEquals(List.of("Alpha", "Gamma"), projectFlow.frame().snapshot().getCustomMorphTargets().getFirst()
                .getSliderPresetNames());
    }

    /**
     * Each dispatch commits its frame before returning it, so the returned update is the feature's current state and
     * the next dispatch publishes a later revision.
     */
    @Test
    void dispatchReturnsTheCommittedFrame() {
        WorkbenchProjectFlow projectFlow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(settings::snapshot));
        TemplatesFeature feature = new TemplatesFeature(projectFlow, settings::snapshot,
                Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC));

        TemplatesFeature.Update filtered = feature.dispatch(new TemplatesFeature.ChangeFilter("alp"));

        assertSame(filtered.frame(), feature.frame());
        assertEquals("alp", feature.frame().filterText());
        TemplatesFeature.Update sorted = feature.dispatch(
                new TemplatesFeature.ChangeSort(TemplatesFeature.SortOrder.NAME_DESCENDING));
        assertSame(sorted.frame(), feature.frame());
        assertTrue(sorted.frame().revision() > filtered.frame().revision());
    }

    /**
     * @return display names in presentation order
     */
    private static List<String> names(List<SliderPresetSnapshot> presets) {
        return presets.stream().map(SliderPresetSnapshot::getName).toList();
    }

    /**
     * Finds one rendered Slider choice by stable case-insensitive name.
     */
    private static TemplatesFeature.ChoiceFrame choiceNamed(TemplatesFeature.Frame frame, String name) {
        return frame.editor().orElseThrow().choices().stream()
                .filter(choice -> choice.name().equalsIgnoreCase(name)).findFirst().orElseThrow();
    }

    /**
     * ProjectSession boundary adapter that preserves every read/lifecycle operation but returns a deterministic
     * environmental failure for Project edits.
     */
    private static final class FailingApplySession implements ProjectSession {
        private final ProjectSession delegate;
        private boolean failEdits;

        /** Creates the adapter around one already-seeded session. */
        private FailingApplySession(ProjectSession delegate) {
            this.delegate = delegate;
        }

        /** Arms deterministic failures after fixture setup has completed through the same public seam. */
        private void failEdits() {
            failEdits = true;
        }

        /** {@inheritDoc} */
        @Override
        public com.asdasfa.jbs2bg.project.ProjectSnapshot getSnapshot() {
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
            if (!failEdits)
                return delegate.apply(edit);
            return armedFailure();
        }

        /** Applies the same deterministic failure to bulk NPC edits when armed. */
        @Override
        public NpcPromotionOutcome promoteNpcs(List<NpcMorphAssignmentSnapshot> sources) {
            if (!failEdits)
                return delegate.promoteNpcs(sources);
            ProjectOutcome failure = armedFailure();
            return new NpcPromotionOutcome(failure, Collections.nCopies(sources.size(), failure));
        }

        /** Builds the armed environmental failure outcome against the current delegate snapshot. */
        private ProjectOutcome armedFailure() {
            ProjectDiagnostic diagnostic = new ProjectDiagnostic("TEST_SLIDER_EDIT_FAILURE",
                    DiagnosticSeverity.ERROR, new SourceLocation(Optional.empty(),
                    Optional.of("slider-preset.slider-choice"), OptionalInt.empty(), OptionalInt.empty()),
                    "The test Slider choice could not be edited.");
            return new FailedOutcome(delegate.getSnapshot(), List.of(diagnostic));
        }
    }
}
