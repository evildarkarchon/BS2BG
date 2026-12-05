package com.asdasfa.jbs2bg.filtering;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import com.asdasfa.jbs2bg.project.CustomMorphTargetSnapshot;
import com.asdasfa.jbs2bg.project.NpcMorphAssignmentIdentity;
import com.asdasfa.jbs2bg.project.NpcMorphAssignmentSnapshot;
import com.asdasfa.jbs2bg.project.SliderPresetSnapshot;

/**
 * Characterizes the logical visible-set behavior of the application-owned
 * filtering seam: AND-combined column criteria, presentation-only sorting,
 * identity-based membership and selection, frozen bulk scope, and retained
 * filter and sort state across row replacement.
 */
class FilteredViewTest {

    private static final FilterColumn<NpcMorphAssignmentSnapshot> NAME = FilterColumn.of("Name",
            NpcMorphAssignmentSnapshot::getDisplayName);
    private static final FilterColumn<NpcMorphAssignmentSnapshot> MASTER = FilterColumn.of("Master",
            NpcMorphAssignmentSnapshot::getPluginName);
    private static final FilterColumn<NpcMorphAssignmentSnapshot> RACE = FilterColumn.of("Race",
            NpcMorphAssignmentSnapshot::getRace);

    private static final NpcMorphAssignmentSnapshot ALPHA = npc("Alpha", "Skyrim.esm", "AlphaEditor", "NordRace");
    private static final NpcMorphAssignmentSnapshot BETA = npc("Beta", "Skyrim.esm", "BetaEditor", "BretonRace");
    private static final NpcMorphAssignmentSnapshot GAMMA = npc("Gamma", "Dawnguard.esm", "GammaEditor", "NordRace");
    private static final NpcMorphAssignmentSnapshot DELTA = npc("Delta", "Dawnguard.esm", "DeltaEditor",
            "BretonRace");

    private static void collectForeignTypes(String signature, List<String> offenders) {
        for (String forbidden : Arrays.asList("javafx.", "controlsfx", "com.sun."))
            if (signature.contains(forbidden))
                offenders.add(signature);
    }

    private static FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> npcView() {
        return new FilteredView<>(Arrays.asList(NAME, MASTER, RACE), ProjectIdentities::npcMorphAssignment);
    }

    private static NpcMorphAssignmentSnapshot npc(String displayName, String pluginName, String editorId,
                                                  String race) {
        return new NpcMorphAssignmentSnapshot(displayName, pluginName, editorId, race, "1A696",
                Collections.<String>emptyList());
    }

    private static NpcMorphAssignmentIdentity identityOf(NpcMorphAssignmentSnapshot npc) {
        return ProjectIdentities.npcMorphAssignment(npc);
    }

    private static List<NpcMorphAssignmentIdentity> identities(NpcMorphAssignmentSnapshot... npcs) {
        List<NpcMorphAssignmentIdentity> identities = new ArrayList<>();
        for (NpcMorphAssignmentSnapshot npc : npcs)
            identities.add(identityOf(npc));
        return identities;
    }

    /**
     * Every active column criterion must admit a row for it to be visible; a
     * criterion hides exactly the cell values it names and admits every other
     * value, including values it has never seen.
     */
    @Test
    void activeColumnCriteriaCombineWithAnd() {
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> view = npcView();
        view.setRows(Arrays.asList(ALPHA, BETA, GAMMA, DELTA));

        view.setCriterion(ColumnCriterion.hiding("Race", Arrays.asList("NordRace")));
        assertEquals(identities(BETA, DELTA), view.visibleSet().getIdentities());
        assertTrue(view.isFiltered());

        view.setCriterion(ColumnCriterion.hiding("Master", Arrays.asList("Dawnguard.esm")));
        assertEquals(identities(BETA), view.visibleSet().getIdentities());
        assertEquals(2, view.getCriteria().size());

        view.clearCriterion("Race");
        assertEquals(identities(ALPHA, BETA), view.visibleSet().getIdentities());

        // A criterion that hides nothing is inactive and removes the column's entry.
        view.setCriterion(ColumnCriterion.hiding("Master", Collections.<String>emptyList()));
        assertTrue(view.getCriteria().isEmpty());
        assertFalse(view.isFiltered());
        assertEquals(identities(ALPHA, BETA, GAMMA, DELTA), view.visibleSet().getIdentities());
    }

    /**
     * Cell values are matched exactly, the way the checklist filter matched them.
     */
    @Test
    void criteriaMatchCellValuesExactly() {
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> view = npcView();
        view.setRows(Arrays.asList(ALPHA, BETA, GAMMA, DELTA));

        view.setCriterion(ColumnCriterion.hiding("Race", Arrays.asList("nordrace")));

        assertEquals(identities(ALPHA, BETA, GAMMA, DELTA), view.visibleSet().getIdentities());
    }

    /**
     * Sorting reorders the visible rows and nothing else: membership, the
     * identity scope, and the selection are unchanged, and rows that compare
     * equal keep their source order.
     */
    @Test
    void sortingChangesPresentationOrderWithoutChangingMembershipOrScope() {
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> view = npcView();
        view.setRows(Arrays.asList(ALPHA, BETA, GAMMA, DELTA));
        view.setCriterion(ColumnCriterion.hiding("Race", Arrays.asList("NordRace")));
        assertTrue(view.select(identityOf(DELTA)));

        view.setSortOrder(Arrays.asList(SortKey.descending("Name")));
        VisibleSet<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> descending = view.visibleSet();
        assertEquals(identities(DELTA, BETA), descending.getIdentities());
        assertEquals(Arrays.asList(DELTA, BETA), descending.getRows());
        assertEquals(Optional.of(identityOf(DELTA)), view.getSelection());
        assertEquals(Arrays.asList(SortKey.descending("Name")), view.getSortOrder());

        view.clearAllCriteria();
        view.setSortOrder(Arrays.asList(SortKey.ascending("Master"), SortKey.descending("Race")));
        assertEquals(identities(GAMMA, DELTA, ALPHA, BETA), view.visibleSet().getIdentities());

        // Equal keys are stable: source order decides.
        view.setSortOrder(Arrays.asList(SortKey.ascending("Master")));
        assertEquals(identities(GAMMA, DELTA, ALPHA, BETA), view.visibleSet().getIdentities());

        view.setSortOrder(Collections.<SortKey>emptyList());
        assertEquals(identities(ALPHA, BETA, GAMMA, DELTA), view.visibleSet().getIdentities());
    }

    /**
     * Membership and selection are keyed by logical identity, so replacement
     * snapshot instances and differently cased identities resolve to the same
     * row, and neither indexes nor instance identity are part of the contract.
     */
    @Test
    void visibleIdentitiesAndSelectionUseLogicalIdentity() {
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> view = npcView();
        view.setRows(Arrays.asList(ALPHA, BETA));
        view.setSortOrder(Arrays.asList(SortKey.descending("Name")));

        assertTrue(view.select(new NpcMorphAssignmentIdentity("SKYRIM.ESM", "alphaeditor")));
        assertEquals(Optional.of(identityOf(ALPHA)), view.getSelection());
        assertTrue(view.visibleSet().contains(new NpcMorphAssignmentIdentity("skyrim.esm", "ALPHAEDITOR")));

        NpcMorphAssignmentSnapshot replacedAlpha = npc("Alpha Renamed", "Skyrim.esm", "AlphaEditor", "NordRace");
        NpcMorphAssignmentSnapshot inserted = npc("Aardvark", "Skyrim.esm", "AardvarkEditor", "NordRace");
        view.setRows(Arrays.asList(inserted, replacedAlpha, BETA));

        assertEquals(Optional.of(identityOf(ALPHA)), view.getSelection());
        VisibleSet<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> visible = view.visibleSet();
        assertSame(replacedAlpha, visible.getRows().get(1));
        assertEquals(identities(BETA, replacedAlpha, inserted), visible.getIdentities());
    }

    /**
     * A frozen visible set is the complete identity scope of one bulk command:
     * later filter, sort, or row changes cannot reach into it, and callers
     * cannot mutate it either.
     */
    @Test
    void frozenVisibleSetIsImmuneToLaterFilterAndRowChanges() {
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> view = npcView();
        view.setRows(Arrays.asList(ALPHA, BETA, GAMMA, DELTA));
        view.setCriterion(ColumnCriterion.hiding("Master", Arrays.asList("Dawnguard.esm")));

        VisibleSet<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> frozen = view.visibleSet();
        List<NpcMorphAssignmentIdentity> frozenIdentities = frozen.getIdentities();

        view.clearAllCriteria();
        view.setSortOrder(Arrays.asList(SortKey.descending("Name")));
        view.setRows(Collections.<NpcMorphAssignmentSnapshot>emptyList());

        assertEquals(identities(ALPHA, BETA), frozen.getIdentities());
        assertSame(frozenIdentities, frozen.getIdentities());
        assertEquals(Arrays.asList(ALPHA, BETA), frozen.getRows());
        assertEquals(2, frozen.size());
        assertFalse(frozen.isEmpty());
        assertTrue(frozen.contains(identityOf(ALPHA)));
        assertFalse(frozen.contains(identityOf(GAMMA)));
        assertThrows(UnsupportedOperationException.class, () -> frozen.getIdentities().add(identityOf(GAMMA)));
        assertThrows(UnsupportedOperationException.class, () -> frozen.getRows().add(GAMMA));
        assertNotSame(frozen, view.visibleSet());
        assertTrue(view.visibleSet().isEmpty());
    }

    /**
     * Row replacement models New, Open, and every rendered edit outcome: filter
     * and sort choices are retained verbatim, while a selection whose identity is
     * absent or hidden by an active criterion is dropped rather than restored.
     * (The production New and Open paths additionally clear the selection
     * outright; the retained-selection case below is the rendered-edit path.)
     */
    @Test
    void filterAndSortSurviveRowReplacementButHiddenSelectionIsNotRestored() {
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> view = npcView();
        view.setRows(Arrays.asList(ALPHA, BETA, GAMMA, DELTA));
        ColumnCriterion hideNords = ColumnCriterion.hiding("Race", Arrays.asList("NordRace"));
        List<SortKey> byNameDescending = Arrays.asList(SortKey.descending("Name"));
        view.setCriterion(hideNords);
        view.setSortOrder(byNameDescending);
        assertTrue(view.select(identityOf(BETA)));

        // New: no rows at all.
        view.setRows(Collections.<NpcMorphAssignmentSnapshot>emptyList());
        assertEquals(Arrays.asList(hideNords), view.getCriteria());
        assertEquals(byNameDescending, view.getSortOrder());
        assertTrue(view.isFiltered());
        assertEquals(Optional.empty(), view.getSelection());

        // Open: Beta is back but is now a Nord, so the retained criterion hides it.
        NpcMorphAssignmentSnapshot nordBeta = npc("Beta", "Skyrim.esm", "BetaEditor", "NordRace");
        view.setRows(Arrays.asList(ALPHA, nordBeta, DELTA));
        assertEquals(Arrays.asList(hideNords), view.getCriteria());
        assertEquals(byNameDescending, view.getSortOrder());
        assertEquals(identities(DELTA), view.visibleSet().getIdentities());
        assertFalse(view.select(identityOf(BETA)));
        assertEquals(Optional.empty(), view.getSelection());

        // A rendered edit outcome with the selected identity still visible keeps it.
        assertTrue(view.select(identityOf(DELTA)));
        view.setRows(Arrays.asList(DELTA, ALPHA));
        assertEquals(Optional.of(identityOf(DELTA)), view.getSelection());

        // A criterion set later that hides the selected row also drops the selection.
        view.setCriterion(ColumnCriterion.hiding("Master", Arrays.asList("Dawnguard.esm")));
        assertEquals(Optional.empty(), view.getSelection());
        view.clearSelection();
        assertEquals(Optional.empty(), view.getSelection());
    }

    /**
     * Only a visible identity can be selected; unknown or hidden identities are rejected.
     */
    @Test
    void selectingAnAbsentOrHiddenIdentityIsRejected() {
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> view = npcView();
        view.setRows(Arrays.asList(ALPHA, BETA));
        view.setCriterion(ColumnCriterion.hiding("Name", Arrays.asList("Beta")));

        assertFalse(view.select(identityOf(GAMMA)));
        assertFalse(view.select(identityOf(BETA)));
        assertEquals(Optional.empty(), view.getSelection());
        assertTrue(view.select(identityOf(ALPHA)));
        assertThrows(NullPointerException.class, () -> view.select(null));
    }

    /**
     * Source rows must be identity-unique and criteria must name a known column.
     */
    @Test
    void invalidRowsAndCriteriaAreRejected() {
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> view = npcView();
        NpcMorphAssignmentSnapshot duplicateAlpha = npc("Other", "SKYRIM.ESM", "alphaeditor", "NordRace");

        assertThrows(IllegalArgumentException.class, () -> view.setRows(Arrays.asList(ALPHA, duplicateAlpha)));
        assertThrows(IllegalArgumentException.class,
                () -> view.setCriterion(ColumnCriterion.hiding("FormID", Arrays.asList("1"))));
        assertThrows(IllegalArgumentException.class,
                () -> view.setSortOrder(Arrays.asList(SortKey.ascending("FormID"))));
        assertThrows(IllegalArgumentException.class,
                () -> new FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity>(
                        Arrays.asList(NAME, FilterColumn.of("Name", NpcMorphAssignmentSnapshot::getRace)),
                        ProjectIdentities::npcMorphAssignment));
        assertThrows(NullPointerException.class, () -> view.setRows(Arrays.asList(ALPHA, null)));
        assertTrue(view.visibleSet().isEmpty());
    }

    /**
     * A null cell value filters and sorts as the empty string.
     */
    @Test
    void nullCellValuesAreTreatedAsEmptyStrings() {
        FilterColumn<String> column = FilterColumn.of("Value", value -> value.isEmpty() ? null : value);
        FilteredView<String, NameIdentity> view = new FilteredView<>(Arrays.asList(column), NameIdentity::of);
        view.setRows(Arrays.asList("b", "", "a"));

        assertEquals("", column.cellValueOf(""));
        view.setSortOrder(Arrays.asList(SortKey.ascending("Value")));
        assertEquals(Arrays.asList("", "a", "b"), view.visibleSet().getRows());
        view.setCriterion(ColumnCriterion.hiding("Value", Arrays.asList("")));
        assertEquals(Arrays.asList("a", "b"), view.visibleSet().getRows());
    }

    /**
     * Slider Presets and Custom Morph Targets are identified by case-insensitive
     * name; NPC Morph Assignments and NPC Database entries by plugin plus editor ID.
     */
    @Test
    void projectIdentitiesFollowTheGlossary() {
        SliderPresetSnapshot preset = new SliderPresetSnapshot("CBBE Curvy", false,
                Collections.emptyList());
        CustomMorphTargetSnapshot target = new CustomMorphTargetSnapshot("All|Female", Collections.emptyList());

        assertEquals(NameIdentity.of("cbbe curvy"), ProjectIdentities.sliderPreset(preset));
        assertEquals(NameIdentity.of("cbbe curvy").hashCode(), ProjectIdentities.sliderPreset(preset).hashCode());
        assertEquals(NameIdentity.of("ALL|FEMALE"), ProjectIdentities.customMorphTarget(target));
        assertFalse(NameIdentity.of("CBBE Curvy").equals(NameIdentity.of("CBBE Slim")));
        assertEquals("CBBE Curvy", NameIdentity.of("CBBE Curvy").getName());
        assertEquals(new NpcMorphAssignmentIdentity("skyrim.esm", "ALPHAEDITOR"),
                ProjectIdentities.npcMorphAssignment(ALPHA));
        assertThrows(NullPointerException.class, () -> NameIdentity.of(null));

        FilteredView<SliderPresetSnapshot, NameIdentity> presets = new FilteredView<>(
                Arrays.asList(FilterColumn.of("Name", SliderPresetSnapshot::getName)),
                ProjectIdentities::sliderPreset);
        presets.setRows(Arrays.asList(preset));
        assertTrue(presets.select(NameIdentity.of("CBBE CURVY")));
    }

    /**
     * The builder defaults match the legacy 2-arg constructor, validates arguments
     * fail-fast, and defensively copies caller lists.
     */
    @Test
    void builderDefaultsAndValidation() {
        List<FilterColumn<NpcMorphAssignmentSnapshot>> mutableColumns = new ArrayList<>(
                Arrays.asList(NAME, MASTER, RACE));
        List<SortKey> mutableSort = new ArrayList<>(Arrays.asList(SortKey.descending("Name")));
        MutableClock clock = new MutableClock(Instant.EPOCH);

        FilteredView.Builder<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> builder = FilteredView
                .builder(mutableColumns, ProjectIdentities::npcMorphAssignment)
                .initialSortOrder(mutableSort);
        mutableColumns.clear();
        mutableSort.clear();

        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> view = builder.build();
        assertEquals(Collections.emptyList(), view.getRows());
        assertEquals(Collections.emptyList(), view.getCriteria());
        assertEquals("", view.getTextFilter());
        assertFalse(view.isFiltered());
        assertEquals(Optional.empty(), view.getSelection());
        assertEquals(Optional.empty(), view.selectedRow());
        assertEquals(Arrays.asList(SortKey.descending("Name")), view.getSortOrder());

        // Minimal builder without optional features behaves like the 2-arg constructor.
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> bare = FilteredView
                .builder(Arrays.asList(NAME), ProjectIdentities::npcMorphAssignment)
                .build();
        assertEquals(Collections.emptyList(), bare.getSortOrder());
        assertEquals("", bare.getTextFilter());

        assertThrows(NullPointerException.class,
                () -> FilteredView.<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity>builder(
                        null, ProjectIdentities::npcMorphAssignment));
        assertThrows(NullPointerException.class,
                () -> FilteredView.<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity>builder(
                        Arrays.asList(NAME), null));
        assertThrows(NullPointerException.class,
                () -> FilteredView.<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity>builder(
                        Arrays.asList(NAME, null), ProjectIdentities::npcMorphAssignment));
        assertThrows(IllegalArgumentException.class,
                () -> FilteredView.<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity>builder(
                        Arrays.asList(NAME, FilterColumn.of("Name", NpcMorphAssignmentSnapshot::getRace)),
                        ProjectIdentities::npcMorphAssignment));

        FilteredView.Builder<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> configured = FilteredView
                .builder(Arrays.asList(NAME, MASTER), ProjectIdentities::npcMorphAssignment);
        assertThrows(NullPointerException.class, () -> configured.searchText(null));
        assertThrows(NullPointerException.class, () -> configured.initialSortOrder(null));
        assertThrows(NullPointerException.class, () -> configured.initialSortOrder(Arrays.asList((SortKey) null)));
        assertThrows(IllegalArgumentException.class,
                () -> configured.initialSortOrder(Arrays.asList(SortKey.ascending("Unknown"))));
        assertThrows(NullPointerException.class,
                () -> configured.typeAhead(null, NpcMorphAssignmentSnapshot::getDisplayName));
        assertThrows(NullPointerException.class, () -> configured.typeAhead(clock, null));
    }

    /**
     * Initial sort order applies as soon as source rows arrive and can be
     * overridden later without affecting source order.
     */
    @Test
    void initialSortOrderAppliesImmediatelyOnSetRows() {
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> view = FilteredView
                .builder(Arrays.asList(NAME, MASTER, RACE), ProjectIdentities::npcMorphAssignment)
                .initialSortOrder(Arrays.asList(SortKey.ascending("Master"), SortKey.descending("Name")))
                .build();

        assertEquals(Arrays.asList(SortKey.ascending("Master"), SortKey.descending("Name")), view.getSortOrder());
        view.setRows(Arrays.asList(ALPHA, BETA, GAMMA, DELTA));
        assertEquals(identities(GAMMA, DELTA, BETA, ALPHA), view.visibleSet().getIdentities());
        assertEquals(Arrays.asList(ALPHA, BETA, GAMMA, DELTA), view.getRows());

        view.setSortOrder(Collections.<SortKey>emptyList());
        assertEquals(identities(ALPHA, BETA, GAMMA, DELTA), view.visibleSet().getIdentities());
    }

    /**
     * Source rows are returned in canonical source order as an immutable
     * snapshot, and selectedRow resolves the latest selected snapshot instance.
     */
    @Test
    void getRowsAndSelectedRowReflectCanonicalSourceAndCurrentSelection() {
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> view = FilteredView
                .builder(Arrays.asList(NAME, MASTER, RACE), ProjectIdentities::npcMorphAssignment)
                .searchText(NpcMorphAssignmentSnapshot::getDisplayName)
                .initialSortOrder(Arrays.asList(SortKey.descending("Name")))
                .build();
        List<NpcMorphAssignmentSnapshot> input = new ArrayList<>(Arrays.asList(ALPHA, BETA, GAMMA));
        view.setRows(input);
        input.add(DELTA);

        List<NpcMorphAssignmentSnapshot> capturedRows = view.getRows();
        assertEquals(Arrays.asList(ALPHA, BETA, GAMMA), capturedRows);
        assertThrows(UnsupportedOperationException.class, () -> capturedRows.add(DELTA));

        // Filtering and sorting do not alter canonical source rows.
        view.setTextFilter("a");
        view.setCriterion(ColumnCriterion.hiding("Master", Arrays.asList("Dawnguard.esm")));
        assertEquals(Arrays.asList(ALPHA, BETA, GAMMA), view.getRows());
        assertEquals(identities(BETA, ALPHA), view.visibleSet().getIdentities());

        assertEquals(Optional.empty(), view.selectedRow());
        assertTrue(view.select(new NpcMorphAssignmentIdentity("SKYRIM.ESM", "alphaeditor")));
        assertSame(ALPHA, view.selectedRow().orElseThrow());

        // Replacing rows updates selectedRow to the replacement snapshot and keeps old getRows immutable.
        NpcMorphAssignmentSnapshot replacedAlpha = npc("Alpha Updated", "Skyrim.esm", "AlphaEditor", "NordRace");
        view.setRows(Arrays.asList(BETA, replacedAlpha));
        assertEquals(Arrays.asList(ALPHA, BETA, GAMMA), capturedRows);
        assertEquals(Arrays.asList(BETA, replacedAlpha), view.getRows());
        assertSame(replacedAlpha, view.selectedRow().orElseThrow());

        // Hiding or clearing selection empties selectedRow.
        view.setTextFilter("Beta");
        assertEquals(Optional.empty(), view.selectedRow());
        assertTrue(view.select(identityOf(BETA)));
        assertSame(BETA, view.selectedRow().orElseThrow());
        view.clearSelection();
        assertEquals(Optional.empty(), view.selectedRow());
    }

    /**
     * Native text filtering performs untrimmed Locale.ROOT case-insensitive
     * contains matching, combines with exact column criteria via AND, survives
     * clearAllCriteria and setRows, and drops hidden selections permanently.
     */
    @Test
    void textFilterCombinesWithCriteriaPreservesSpacesAndDropsHiddenSelection() {
        NpcMorphAssignmentSnapshot spaced = npc("Alpha Guard", "Skyrim.esm", "AlphaGuard", "NordRace");
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> view = FilteredView
                .builder(Arrays.asList(NAME, MASTER, RACE), ProjectIdentities::npcMorphAssignment)
                .searchText(row -> row.getDisplayName() + "|" + row.getPluginName())
                .build();
        view.setRows(Arrays.asList(ALPHA, BETA, GAMMA, DELTA, spaced));

        assertEquals("", view.getTextFilter());
        assertFalse(view.isFiltered());

        // Case-insensitive substring matching preserves original query casing.
        view.setTextFilter("DAWNGUARD");
        assertEquals("DAWNGUARD", view.getTextFilter());
        assertTrue(view.isFiltered());
        assertEquals(identities(GAMMA, DELTA), view.visibleSet().getIdentities());

        // Untrimmed space matches only rows containing a space.
        view.setTextFilter(" ");
        assertEquals(" ", view.getTextFilter());
        assertTrue(view.isFiltered());
        assertEquals(identities(spaced), view.visibleSet().getIdentities());

        // AND-combined with exact ColumnCriterion; clearAllCriteria clears only column criteria.
        view.setTextFilter("a");
        view.setCriterion(ColumnCriterion.hiding("Race", Arrays.asList("NordRace")));
        assertEquals(identities(BETA, DELTA), view.visibleSet().getIdentities());
        assertTrue(view.select(identityOf(BETA)));

        view.clearAllCriteria();
        assertTrue(view.getCriteria().isEmpty());
        assertEquals("a", view.getTextFilter());
        assertTrue(view.isFiltered());
        assertEquals(identities(ALPHA, BETA, GAMMA, DELTA, spaced), view.visibleSet().getIdentities());
        assertEquals(Optional.of(identityOf(BETA)), view.getSelection());

        // Text filter hiding the selected row drops it and clearing text does not restore it.
        view.setTextFilter("guard");
        assertEquals(identities(GAMMA, DELTA, spaced), view.visibleSet().getIdentities());
        assertEquals(Optional.empty(), view.getSelection());
        assertEquals(Optional.empty(), view.selectedRow());

        view.setTextFilter("");
        assertFalse(view.isFiltered());
        assertEquals(Optional.empty(), view.getSelection());

        // Text filter survives setRows and filters incoming rows automatically.
        view.setTextFilter("alpha");
        assertTrue(view.select(identityOf(ALPHA)));
        NpcMorphAssignmentSnapshot newAlpha = npc("Alpha Two", "Skyrim.esm", "AlphaTwo", "NordRace");
        view.setRows(Arrays.asList(BETA, newAlpha, ALPHA));
        assertEquals("alpha", view.getTextFilter());
        assertTrue(view.isFiltered());
        assertEquals(identities(newAlpha, ALPHA), view.visibleSet().getIdentities());
        assertEquals(Optional.of(identityOf(ALPHA)), view.getSelection());
    }

    /**
     * Text filtering fails fast when no searchText extractor was configured,
     * rejects null queries, and normalizes null extracted search strings to "".
     */
    @Test
    void textFilterValidatesConfigurationNullsAndNullExtractedText() {
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> legacy = npcView();
        legacy.setRows(Arrays.asList(ALPHA, BETA));
        assertThrows(NullPointerException.class, () -> legacy.setTextFilter(null));
        assertThrows(IllegalStateException.class, () -> legacy.setTextFilter("a"));
        assertEquals("", legacy.getTextFilter());
        assertFalse(legacy.isFiltered());
        // Empty string is inactive and permitted without searchText.
        legacy.setTextFilter("");
        assertEquals("", legacy.getTextFilter());

        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> builtWithoutSearch = FilteredView
                .builder(Arrays.asList(NAME), ProjectIdentities::npcMorphAssignment)
                .build();
        assertThrows(IllegalStateException.class, () -> builtWithoutSearch.setTextFilter("Alpha"));

        FilteredView<String, NameIdentity> nullableSearch = FilteredView.<String, NameIdentity>builder(
                Arrays.asList(FilterColumn.<String>of("Value", value -> value)), NameIdentity::of)
                .searchText(value -> value.equals("hidden") ? null : value)
                .build();
        nullableSearch.setRows(Arrays.asList("hidden", "visible"));
        assertEquals(Arrays.asList("hidden", "visible"), nullableSearch.visibleSet().getRows());
        nullableSearch.setTextFilter("vis");
        assertEquals(Arrays.asList("visible"), nullableSearch.visibleSet().getRows());
        nullableSearch.setTextFilter("");
        assertEquals(Arrays.asList("hidden", "visible"), nullableSearch.visibleSet().getRows());
    }

    /**
     * Type-ahead searches visible rows in presentation order, extends prefixes
     * up to the inclusive 750 ms boundary, expires at 750 ms + 1 ns or on
     * backward clock jumps, and tolerates monotonic nanosecond ticker wrap-around.
     */
    @Test
    void typeAheadRespectsPresentationOrderTimingBoundariesAndMonotonicWrapAround() {
        NpcMorphAssignmentSnapshot alps = npc("Alps", "Skyrim.esm", "AlpsEditor", "NordRace");
        NpcMorphAssignmentSnapshot arden = npc("Arden", "Skyrim.esm", "ArdenEditor", "NordRace");
        MutableClock clock = new MutableClock(Instant.EPOCH);
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> view = FilteredView
                .builder(Arrays.asList(NAME, MASTER, RACE), ProjectIdentities::npcMorphAssignment)
                .initialSortOrder(Arrays.asList(SortKey.descending("Name")))
                .typeAhead(clock, NpcMorphAssignmentSnapshot::getDisplayName)
                .build();
        view.setRows(Arrays.asList(ALPHA, alps, arden, BETA));
        view.setCriterion(ColumnCriterion.hiding("Name", Arrays.asList("Arden")));
        // Visible descending order: Beta, Alps, Alpha (Arden is hidden).

        assertTrue(view.typeAhead('A'));
        assertEquals(Optional.of(identityOf(alps)), view.getSelection());

        // Exactly 750 ms still extends "a" -> "al" -> "alp" -> "alph" -> Alpha.
        clock.advance(Duration.ofMillis(750));
        assertTrue(view.typeAhead('l'));
        assertEquals(Optional.of(identityOf(alps)), view.getSelection());
        clock.advance(Duration.ofMillis(750));
        assertTrue(view.typeAhead('p'));
        assertEquals(Optional.of(identityOf(alps)), view.getSelection());
        clock.advance(Duration.ofMillis(750));
        assertTrue(view.typeAhead('h'));
        assertEquals(Optional.of(identityOf(ALPHA)), view.getSelection());

        // 750 ms + 1 ns expires "alp", so 'h' starts a fresh prefix (unmatched) instead of extending to "alph".
        view.resetTypeAhead();
        assertTrue(view.typeAhead('a'));
        assertTrue(view.typeAhead('l'));
        assertTrue(view.typeAhead('p'));
        assertEquals(Optional.of(identityOf(alps)), view.getSelection());
        clock.advance(Duration.ofMillis(750).plusNanos(1));
        assertFalse(view.typeAhead('h'));
        assertEquals(Optional.of(identityOf(alps)), view.getSelection());

        // A backward clock jump also expires "alp" rather than extending to "alph".
        assertTrue(view.typeAhead('a'));
        assertTrue(view.typeAhead('l'));
        assertTrue(view.typeAhead('p'));
        assertEquals(Optional.of(identityOf(alps)), view.getSelection());
        clock.rewind(Duration.ofMillis(10));
        assertFalse(view.typeAhead('h'));
        assertEquals(Optional.of(identityOf(alps)), view.getSelection());

        // Monotonic nanosecond ticker wrapping past Long.MAX_VALUE preserves elapsed duration.
        AtomicLong ticker = new AtomicLong(Long.MAX_VALUE - 10L);
        long origin = ticker.get();
        Clock wrappingClock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return Instant.EPOCH.plusNanos(ticker.get() - origin);
            }
        };
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> wrapped = FilteredView
                .builder(Arrays.asList(NAME), ProjectIdentities::npcMorphAssignment)
                .typeAhead(wrappingClock, NpcMorphAssignmentSnapshot::getDisplayName)
                .build();
        wrapped.setRows(Arrays.asList(ALPHA, alps, BETA));
        assertTrue(wrapped.typeAhead('a'));
        assertEquals(Optional.of(identityOf(ALPHA)), wrapped.getSelection());
        // Wrap ticker across Long.MAX_VALUE by 750 ms: prefix still extends "a" -> "al" -> "alp" -> "alps".
        ticker.addAndGet(Duration.ofMillis(750).toNanos());
        assertTrue(wrapped.typeAhead('l'));
        ticker.addAndGet(Duration.ofMillis(100).toNanos());
        assertTrue(wrapped.typeAhead('p'));
        ticker.addAndGet(Duration.ofMillis(100).toNanos());
        assertTrue(wrapped.typeAhead('s'));
        assertEquals(Optional.of(identityOf(alps)), wrapped.getSelection());
        // Advancing 750 ms + 1 ns expires "alp" even after wrap-around, so 's' matches nothing.
        wrapped.resetTypeAhead();
        assertTrue(wrapped.typeAhead('a'));
        assertTrue(wrapped.typeAhead('l'));
        assertTrue(wrapped.typeAhead('p'));
        assertEquals(Optional.of(identityOf(ALPHA)), wrapped.getSelection());
        ticker.addAndGet(Duration.ofMillis(750).toNanos() + 1L);
        assertFalse(wrapped.typeAhead('s'));
        assertEquals(Optional.of(identityOf(ALPHA)), wrapped.getSelection());
    }

    /**
     * Repeated single characters cycle matching rows with wrap-around, and a
     * dead multi-character prefix falls back to the newly typed character alone
     * from index 0; unmatched input leaves selection untouched.
     */
    @Test
    void typeAheadCyclesRepeatedCharactersAndFallsBackOnDeadPrefix() {
        NpcMorphAssignmentSnapshot alps = npc("Alps", "Skyrim.esm", "AlpsEditor", "NordRace");
        NpcMorphAssignmentSnapshot arden = npc("Arden", "Skyrim.esm", "ArdenEditor", "NordRace");
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> view = FilteredView
                .builder(Arrays.asList(NAME), ProjectIdentities::npcMorphAssignment)
                .typeAhead(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC), NpcMorphAssignmentSnapshot::getDisplayName)
                .build();
        view.setRows(Arrays.asList(ALPHA, alps, arden, BETA, GAMMA));

        // Deterministic fixed clock cycles 'a' across Alpha -> Alps -> Arden -> Alpha.
        assertTrue(view.typeAhead('a'));
        assertEquals(Optional.of(identityOf(ALPHA)), view.getSelection());
        assertTrue(view.typeAhead('a'));
        assertEquals(Optional.of(identityOf(alps)), view.getSelection());
        assertTrue(view.typeAhead('a'));
        assertEquals(Optional.of(identityOf(arden)), view.getSelection());
        assertTrue(view.typeAhead('a'));
        assertEquals(Optional.of(identityOf(ALPHA)), view.getSelection());

        // Single matching row wraps back to itself on repeat.
        assertTrue(view.typeAhead('g'));
        assertEquals(Optional.of(identityOf(GAMMA)), view.getSelection());
        assertTrue(view.typeAhead('g'));
        assertEquals(Optional.of(identityOf(GAMMA)), view.getSelection());

        // Dead multi-character prefix "gb" falls back to "b" from index 0 -> Beta, resetting prefix to "b".
        assertTrue(view.typeAhead('b'));
        assertEquals(Optional.of(identityOf(BETA)), view.getSelection());
        // Extending the reset prefix "b" with 'e' matches "be" -> Beta.
        assertTrue(view.typeAhead('e'));
        assertEquals(Optional.of(identityOf(BETA)), view.getSelection());

        // Multi-character prefix "be" followed by dead char 'z' falls back to "z", finds nothing, keeps selection.
        assertFalse(view.typeAhead('z'));
        assertEquals(Optional.of(identityOf(BETA)), view.getSelection());

        // Repeated second character on multi-char prefix ("al" + 'l' -> "all") extends then falls back to "l".
        NpcMorphAssignmentSnapshot lyra = npc("Lyra", "Skyrim.esm", "LyraEditor", "NordRace");
        view.setRows(Arrays.asList(ALPHA, alps, lyra));
        assertTrue(view.typeAhead('a'));
        assertTrue(view.typeAhead('l'));
        assertEquals(Optional.of(identityOf(ALPHA)), view.getSelection());
        assertTrue(view.typeAhead('l'));
        assertEquals(Optional.of(identityOf(lyra)), view.getSelection());
    }

    /**
     * ISO-control and whitespace characters are ignored without mutating prefix,
     * timestamp, or selection; empty views, null labels, and missing config fail
     * or return false cleanly.
     */
    @Test
    void typeAheadIgnoresControlAndWhitespaceAndValidatesConfiguration() {
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> legacy = npcView();
        legacy.setRows(Arrays.asList(ALPHA, BETA));
        assertThrows(IllegalStateException.class, () -> legacy.typeAhead('a'));
        assertThrows(IllegalStateException.class, () -> legacy.typeAhead(' '));
        legacy.resetTypeAhead();

        MutableClock clock = new MutableClock(Instant.EPOCH);
        NpcMorphAssignmentSnapshot alps = npc("Alps", "Skyrim.esm", "AlpsEditor", "NordRace");
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> view = FilteredView
                .builder(Arrays.asList(NAME), ProjectIdentities::npcMorphAssignment)
                .typeAhead(clock, row -> row == BETA ? null : row.getDisplayName())
                .build();

        // Empty visible set returns false without selecting.
        assertFalse(view.typeAhead('a'));
        assertEquals(Optional.empty(), view.getSelection());

        view.setRows(Arrays.asList(ALPHA, alps, BETA));
        assertTrue(view.typeAhead('a'));
        assertEquals(Optional.of(identityOf(ALPHA)), view.getSelection());

        // Control and whitespace characters do not alter selection, prefix, or timestamp.
        clock.advance(Duration.ofMillis(400));
        assertFalse(view.typeAhead(' '));
        assertFalse(view.typeAhead('\t'));
        assertFalse(view.typeAhead('\n'));
        assertFalse(view.typeAhead('\r'));
        assertFalse(view.typeAhead('\0'));
        assertFalse(view.typeAhead('\u001B'));
        assertFalse(view.typeAhead('\u007F'));
        assertFalse(view.typeAhead('\u2003'));
        assertEquals(Optional.of(identityOf(ALPHA)), view.getSelection());

        // At 750 ms total from 'a' (350 ms after ignored keys), prefix "a" still extends to "al" -> "alp".
        clock.advance(Duration.ofMillis(350));
        assertTrue(view.typeAhead('l'));
        assertTrue(view.typeAhead('p'));
        assertEquals(Optional.of(identityOf(ALPHA)), view.getSelection());

        // Ignored whitespace at +400 ms does not refresh timestamp, so +400 ms later (800 ms since 'p') expires "alp".
        clock.advance(Duration.ofMillis(400));
        assertFalse(view.typeAhead(' '));
        clock.advance(Duration.ofMillis(400));
        assertFalse(view.typeAhead('s'));
        assertEquals(Optional.of(identityOf(ALPHA)), view.getSelection());

        // Explicit resetTypeAhead clears the prefix immediately so repeating 'a' does not cycle to Alps.
        assertTrue(view.typeAhead('a'));
        assertEquals(Optional.of(identityOf(ALPHA)), view.getSelection());
        view.resetTypeAhead();
        assertTrue(view.typeAhead('a'));
        assertEquals(Optional.of(identityOf(ALPHA)), view.getSelection());
    }

    /**
     * Type-ahead automatically resets on setRows, clearSelection, setTextFilter,
     * setCriterion, clearCriterion, and clearAllCriteria.
     */
    @Test
    void typeAheadResetsAutomaticallyOnViewMutations() {
        NpcMorphAssignmentSnapshot lyra = npc("Lyra", "Skyrim.esm", "LyraEditor", "NordRace");
        MutableClock clock = new MutableClock(Instant.EPOCH);
        FilteredView<NpcMorphAssignmentSnapshot, NpcMorphAssignmentIdentity> view = FilteredView
                .builder(Arrays.asList(NAME, MASTER), ProjectIdentities::npcMorphAssignment)
                .searchText(NpcMorphAssignmentSnapshot::getDisplayName)
                .typeAhead(clock, NpcMorphAssignmentSnapshot::getDisplayName)
                .build();
        List<NpcMorphAssignmentSnapshot> rows = Arrays.asList(ALPHA, lyra, GAMMA);
        view.setRows(rows);

        // setRows resets prefix ("a" + 'l' would stay on Alpha; fresh 'l' jumps to Lyra).
        assertTrue(view.typeAhead('a'));
        assertEquals(Optional.of(identityOf(ALPHA)), view.getSelection());
        view.setRows(rows);
        assertTrue(view.typeAhead('l'));
        assertEquals(Optional.of(identityOf(lyra)), view.getSelection());

        // clearSelection resets prefix.
        view.resetTypeAhead();
        assertTrue(view.typeAhead('a'));
        view.clearSelection();
        assertTrue(view.typeAhead('l'));
        assertEquals(Optional.of(identityOf(lyra)), view.getSelection());

        // setTextFilter resets prefix.
        view.resetTypeAhead();
        assertTrue(view.typeAhead('a'));
        view.setTextFilter("a");
        assertTrue(view.typeAhead('l'));
        assertEquals(Optional.of(identityOf(lyra)), view.getSelection());
        view.setTextFilter("");

        // setCriterion resets prefix.
        assertTrue(view.typeAhead('a'));
        view.setCriterion(ColumnCriterion.hiding("Master", Arrays.asList("Dawnguard.esm")));
        assertTrue(view.typeAhead('l'));
        assertEquals(Optional.of(identityOf(lyra)), view.getSelection());

        // clearCriterion resets prefix.
        view.resetTypeAhead();
        assertTrue(view.typeAhead('a'));
        view.clearCriterion("Master");
        assertTrue(view.typeAhead('l'));
        assertEquals(Optional.of(identityOf(lyra)), view.getSelection());

        // clearAllCriteria resets prefix.
        view.setCriterion(ColumnCriterion.hiding("Master", Arrays.asList("Dawnguard.esm")));
        assertTrue(view.typeAhead('a'));
        view.clearAllCriteria();
        assertTrue(view.typeAhead('l'));
        assertEquals(Optional.of(identityOf(lyra)), view.getSelection());
    }

    /**
     * The seam is JavaFX-independent: no public constructor, method, or field of
     * any seam type mentions a JavaFX, vendored ControlsFX, or JDK-internal type.
     */
    @Test
    void seamExposesNoJavaFxOrVendoredFilteringTypes() {
        List<Class<?>> seam = Arrays.asList(FilterColumn.class, ColumnCriterion.class, SortKey.class,
                SortDirection.class, VisibleSet.class, FilteredView.class, FilteredView.Builder.class,
                NameIdentity.class, ProjectIdentities.class, NpcTableColumns.class, VisibleScopeCommands.class);
        List<String> offenders = new ArrayList<>();
        for (Class<?> type : seam) {
            assertTrue(Modifier.isPublic(type.getModifiers()), type.getName());
            for (Constructor<?> constructor : type.getConstructors())
                collectForeignTypes(constructor.toGenericString(), offenders);
            for (Method method : type.getMethods()) {
                if (method.getDeclaringClass() == Object.class)
                    continue;
                collectForeignTypes(method.toGenericString(), offenders);
            }
            for (java.lang.reflect.Field field : type.getFields())
                collectForeignTypes(field.toGenericString(), offenders);
            for (Type parent : type.getGenericInterfaces())
                collectForeignTypes(parent.getTypeName(), offenders);
            collectForeignTypes(type.getGenericSuperclass() == null ? "" : type.getGenericSuperclass().getTypeName(),
                    offenders);
        }
        assertEquals(Collections.emptyList(), offenders);
    }

    private static final class MutableClock extends Clock {
        private Instant current;
        private final ZoneId zone;

        private MutableClock(Instant initial) {
            this(initial, ZoneOffset.UTC);
        }

        private MutableClock(Instant initial, ZoneId zone) {
            this.current = initial;
            this.zone = zone;
        }

        void advance(Duration delta) {
            current = current.plus(delta);
        }

        void rewind(Duration delta) {
            current = current.minus(delta);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(current, zone);
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
