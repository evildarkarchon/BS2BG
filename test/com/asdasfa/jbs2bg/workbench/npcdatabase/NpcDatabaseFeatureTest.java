package com.asdasfa.jbs2bg.workbench.npcdatabase;

import static com.asdasfa.jbs2bg.data.SettingsTestSupport.emptySettings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.asdasfa.jbs2bg.data.NPC;
import com.asdasfa.jbs2bg.filtering.ColumnCriterion;
import com.asdasfa.jbs2bg.filtering.FilterColumn;
import com.asdasfa.jbs2bg.filtering.ProjectIdentities;
import com.asdasfa.jbs2bg.filtering.SortKey;
import com.asdasfa.jbs2bg.project.NpcMorphAssignmentIdentity;
import com.asdasfa.jbs2bg.project.NpcMorphAssignmentSnapshot;
import com.asdasfa.jbs2bg.project.ProjectSessions;
import com.asdasfa.jbs2bg.testing.JavaFxFreeTypeGraph;
import com.asdasfa.jbs2bg.workbench.MonotonicClock;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeature;
import com.asdasfa.jbs2bg.workbench.WorkbenchProjectFlow;

/** Verifies the window-scoped source catalog through its intents and immutable feature frames. */
class NpcDatabaseFeatureTest {

    private static final Instant START = Instant.parse("2026-10-13T12:00:00Z");

    @TempDir
    Path temporaryDirectory;

    /** Creates a catalog over an empty Project whose type-ahead clock never moves. */
    private static NpcDatabaseFeature feature() {
        return feature(Clock.fixed(START, ZoneOffset.UTC));
    }

    /** Creates a catalog over an empty Project with the given type-ahead clock. */
    private static NpcDatabaseFeature feature(Clock clock) {
        return new NpcDatabaseFeature(new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings())), clock);
    }

    /** Removing a source reveals a later duplicate without changing its import position. */
    @Test
    void removeSourceRevealsFirstRemainingDuplicate() throws Exception {
        Path first = temporaryDirectory.resolve("first.txt");
        Path second = temporaryDirectory.resolve("second.txt");
        Files.writeString(first, "Master.esm | Amber | Shared | NordRace | 00000A\n");
        Files.writeString(second, "master.esm | Shadow | shared | NordRace | 00000B\n"
                + "Update.esm | Zeta | Unique | NordRace | 00000C\n");
        NpcDatabaseFeature feature = feature();

        feature.commitSource(NpcDatabaseSourceReader.read(first));
        feature.commitSource(NpcDatabaseSourceReader.read(second));

        assertEquals(List.of("Amber", "Zeta"), feature.frame().rows().stream()
                .map(row -> row.getName()).toList());
        assertEquals(List.of(1, 2), feature.frame().sources().stream()
                .map(NpcDatabaseFeature.Source::rowCount).toList());

        assertTrue(feature.dispatch(new NpcDatabaseFeature.SelectSource(Optional.of(first))).accepted());
        NpcDatabaseFeature.ConfirmRemoveSource confirmation = assertInstanceOf(
                NpcDatabaseFeature.ConfirmRemoveSource.class,
                feature.dispatch(new NpcDatabaseFeature.RequestRemoveSource()).effect().orElseThrow());
        assertEquals(first.toAbsolutePath().normalize(), confirmation.source());
        feature.respond(confirmation.token(), true);

        assertEquals(List.of("Shadow", "Zeta"), feature.frame().rows().stream()
                .map(row -> row.getName()).toList());
        assertEquals(List.of(second.toAbsolutePath().normalize()), feature.frame().sources().stream()
                .map(NpcDatabaseFeature.Source::path).toList());
        assertTrue(feature.frame().selectedSource().isEmpty());
        assertTrue(feature.frame().diagnostics().isEmpty());
    }

    /** A declined or stale removal confirmation leaves every source in place. */
    @Test
    void declinedOrStaleRemovalKeepsTheSource() throws Exception {
        Path source = temporaryDirectory.resolve("catalog.txt");
        Files.writeString(source, "Master.esm | Amber | First | NordRace | 00000A\n");
        NpcDatabaseFeature feature = feature();
        feature.commitSource(NpcDatabaseSourceReader.read(source));

        assertTrue(feature.dispatch(new NpcDatabaseFeature.RequestRemoveSource()).effect().isEmpty());
        feature.dispatch(new NpcDatabaseFeature.SelectSource(Optional.of(source)));
        NpcDatabaseFeature.ConfirmRemoveSource declined = (NpcDatabaseFeature.ConfirmRemoveSource)
                feature.dispatch(new NpcDatabaseFeature.RequestRemoveSource()).effect().orElseThrow();
        feature.respond(declined.token(), false);
        assertFalse(feature.respond(declined.token(), true).accepted());

        assertEquals(1, feature.frame().sources().size());
    }

    /** Column filters and sorting keep selection by NPC identity until the row is hidden. */
    @Test
    void columnViewKeepsSelectionAcrossSortingAndDropsHiddenSelection() throws Exception {
        Path source = temporaryDirectory.resolve("catalog.txt");
        Files.writeString(source, "Master.esm | Amber | First | NordRace | 00000A\n"
                + "Update.esm | Zeta | Second | BretonRace | 00000B\n");
        NpcDatabaseFeature feature = feature();
        feature.commitSource(NpcDatabaseSourceReader.read(source));
        NpcMorphAssignmentIdentity selected = new NpcMorphAssignmentIdentity("update.esm", "second");

        assertTrue(feature.dispatch(new NpcDatabaseFeature.SelectRow(selected)).accepted());
        feature.dispatch(new NpcDatabaseFeature.ChangeSort(List.of(SortKey.descending("Name"))));

        assertEquals(List.of("Zeta", "Amber"), feature.frame().visibleRows().stream()
                .map(row -> row.getName()).toList());
        assertEquals("Zeta", feature.frame().selectedRow().orElseThrow().getName());
        assertEquals(source.toAbsolutePath().normalize(), feature.frame()
                .sourceOf(feature.frame().selectedRow().orElseThrow()).orElseThrow());

        feature.dispatch(new NpcDatabaseFeature.SetCriterion(ColumnCriterion.hiding("Race", List.of("BretonRace"))));

        assertEquals(List.of("Amber"), feature.frame().visibleRows().stream()
                .map(row -> row.getName()).toList());
        assertTrue(feature.frame().selectedRow().isEmpty());
    }

    /** A confirmed frozen scope removes duplicates from every source even after the visible view changes. */
    @Test
    void clearEntriesUsesFrozenIdentitiesAndCannotRevealShadowedDuplicates() throws Exception {
        Path first = temporaryDirectory.resolve("first.txt");
        Path second = temporaryDirectory.resolve("second.txt");
        Files.writeString(first, "Master.esm | Amber | Shared | NordRace | 00000A\n"
                + "Update.esm | Zeta | Keep | NordRace | 00000B\n");
        Files.writeString(second, "master.esm | Shadow | shared | NordRace | 00000C\n"
                + "Other.esm | Beta | Remove | NordRace | 00000D\n");
        NpcDatabaseFeature feature = feature();
        feature.commitSource(NpcDatabaseSourceReader.read(first));
        feature.commitSource(NpcDatabaseSourceReader.read(second));
        feature.dispatch(new NpcDatabaseFeature.SetCriterion(ColumnCriterion.hiding("Name", List.of("Zeta"))));
        NpcDatabaseFeature.ConfirmClearVisible frozen = (NpcDatabaseFeature.ConfirmClearVisible)
                feature.dispatch(new NpcDatabaseFeature.RequestClearVisible()).effect().orElseThrow();

        feature.dispatch(new NpcDatabaseFeature.ClearAllCriteria());
        feature.respond(frozen.token(), true);

        assertEquals(2, frozen.identities().size());
        assertEquals(List.of("Zeta"), feature.frame().rows().stream()
                .map(row -> row.getName()).toList());
        assertEquals(List.of(1, 0), feature.frame().sources().stream()
                .map(NpcDatabaseFeature.Source::rowCount).toList());
    }

    /** Rejected source evidence is visible without changing a previously imported catalog. */
    @Test
    void malformedSourceKeepsEarlierSourceAndPublishesDiagnostic() throws Exception {
        Path accepted = temporaryDirectory.resolve("accepted.txt");
        Path malformed = temporaryDirectory.resolve("malformed.txt");
        Files.writeString(accepted, "Master.esm | Amber | Keep | NordRace | 00000A\n");
        Files.writeString(malformed, "Other.esm | Staged | Lose | NordRace | 00000B\n"
                + "not an NPC row\n");
        NpcDatabaseFeature feature = feature();
        feature.commitSource(NpcDatabaseSourceReader.read(accepted));

        NpcDatabaseSourceReader.ReadResult rejected = NpcDatabaseSourceReader.read(malformed);
        NpcDatabaseFeature.Frame outcome = feature.commitSource(rejected);

        assertEquals(NpcDatabaseSourceReader.Status.MALFORMED, rejected.status());
        assertEquals(List.of("Amber"), outcome.rows().stream()
                .map(row -> row.getName()).toList());
        assertEquals(List.of(accepted.toAbsolutePath().normalize()), outcome.sources().stream()
                .map(NpcDatabaseFeature.Source::path).toList());
        assertEquals(malformed.toAbsolutePath().normalize(), outcome.diagnostics().getFirst().source());
        assertEquals(2, outcome.diagnostics().getFirst().line().orElseThrow());
    }

    /** New or Open can clear both source and row selection without discarding session sources. */
    @Test
    void clearAllSelectionsRetainsSourcesAndCatalogRows() throws Exception {
        Path source = temporaryDirectory.resolve("catalog.txt");
        Files.writeString(source, "Master.esm | Amber | First | NordRace | 00000A\n");
        NpcDatabaseFeature feature = feature();
        feature.commitSource(NpcDatabaseSourceReader.read(source));
        assertTrue(feature.dispatch(new NpcDatabaseFeature.SelectSource(Optional.of(source))).accepted());
        assertTrue(feature.dispatch(new NpcDatabaseFeature.SelectRow(
                new NpcMorphAssignmentIdentity("Master.esm", "First"))).accepted());

        feature.dispatch(new NpcDatabaseFeature.ClearAllSelections());

        assertTrue(feature.frame().selectedSource().isEmpty());
        assertTrue(feature.frame().selectedRow().isEmpty());
        assertEquals(List.of("Amber"), feature.frame().rows().stream()
                .map(row -> row.getName()).toList());
        assertEquals(1, feature.frame().sources().size());
    }

    /** Type-ahead follows the current filtered, sorted view and rejects misses or whitespace without publishing. */
    @Test
    void typeAheadSelectsVisibleSortedRowAndRejectsMissesAndWhitespace() throws Exception {
        Path source = temporaryDirectory.resolve("names.txt");
        Files.writeString(source, "Master.esm | Alina | First | NordRace | 000001\n"
                + "Master.esm | Amber | Second | NordRace | 000002\n"
                + "Master.esm | Ash | Third | NordRace | 000003\n"
                + "Master.esm | Beryl | Fourth | NordRace | 000004\n");
        NpcDatabaseFeature feature = feature();
        feature.commitSource(NpcDatabaseSourceReader.read(source));
        feature.dispatch(new NpcDatabaseFeature.SetCriterion(ColumnCriterion.hiding("Name", List.of("Amber"))));
        feature.dispatch(new NpcDatabaseFeature.ChangeSort(List.of(SortKey.descending("Name"))));

        assertEquals("Ash", typeAhead(feature, 'A'));
        assertEquals("Alina", typeAhead(feature, 'a'));

        NpcDatabaseFeature.Frame beforeMiss = feature.frame();
        NpcDatabaseFeature.Update miss = feature.dispatch(new NpcDatabaseFeature.TypeAhead('z'));
        assertFalse(miss.accepted());
        assertSame(beforeMiss, miss.frame());
        NpcDatabaseFeature.Update space = feature.dispatch(new NpcDatabaseFeature.TypeAhead(' '));
        assertFalse(space.accepted());
        assertSame(beforeMiss, space.frame());

        assertEquals("Beryl", typeAhead(feature, 'b'));
        NpcDatabaseFeature.Frame beforeSame = feature.frame();
        NpcDatabaseFeature.Update same = feature.dispatch(new NpcDatabaseFeature.TypeAhead('b'));
        assertTrue(same.accepted());
        assertSame(beforeSame, same.frame());
    }

    /**
     * The production clock is monotonic ticker time: the 750 ms boundary holds on the ticker, so a wall-clock
     * adjustment between keys can neither expire nor extend a prefix.
     */
    @Test
    void typeAheadExpiryHoldsOnTheMonotonicProductionClock() throws Exception {
        Path source = temporaryDirectory.resolve("names.txt");
        Files.writeString(source, "Master.esm | Alina | First | NordRace | 000001\n"
                + "Master.esm | Amber | Second | NordRace | 000002\n"
                + "Master.esm | Beryl | Third | NordRace | 000003\n");
        AtomicLong ticker = new AtomicLong(Long.MAX_VALUE - Duration.ofMillis(100).toNanos());
        NpcDatabaseFeature feature = feature(MonotonicClock.of(ticker::get));
        feature.commitSource(NpcDatabaseSourceReader.read(source));

        assertEquals("Alina", typeAhead(feature, 'a'));
        ticker.addAndGet(Duration.ofMillis(750).toNanos());
        assertEquals("Amber", typeAhead(feature, 'm'));
        ticker.addAndGet(Duration.ofMillis(750).plusNanos(1).toNanos());
        assertEquals("Alina", typeAhead(feature, 'a'));
        ticker.addAndGet(Duration.ofMillis(750).plusNanos(1).toNanos());
        assertFalse(feature.dispatch(new NpcDatabaseFeature.TypeAhead('m')).accepted());
        assertEquals("Alina", feature.frame().selectedRow().orElseThrow().getName());
    }

    /**
     * Project promotion and catalog removal wait for a blocking job; selection, filtering, sorting, type-ahead and
     * visit state stay local browsing.
     */
    @Test
    void declaresPromotionAndCatalogRemovalAsMutationsAndBrowsingAsLocal() {
        NpcDatabaseFeature feature = feature();
        NpcMorphAssignmentIdentity identity = new NpcMorphAssignmentIdentity("Master.esm", "First");
        for (NpcDatabaseFeature.Intent mutation : List.<NpcDatabaseFeature.Intent>of(
                new NpcDatabaseFeature.AddSelected(),
                new NpcDatabaseFeature.AddAllVisible(),
                new NpcDatabaseFeature.RequestRemoveSource(),
                new NpcDatabaseFeature.RequestClearVisible()))
            assertTrue(feature.isMutation(mutation), mutation.toString());
        for (NpcDatabaseFeature.Intent local : List.<NpcDatabaseFeature.Intent>of(
                new NpcDatabaseFeature.SelectSource(Optional.empty()),
                new NpcDatabaseFeature.SelectRow(identity),
                new NpcDatabaseFeature.ClearSelection(),
                new NpcDatabaseFeature.ClearAllSelections(),
                new NpcDatabaseFeature.TypeAhead('a'),
                new NpcDatabaseFeature.SetCriterion(ColumnCriterion.hiding("Name", List.of("Amber"))),
                new NpcDatabaseFeature.ClearAllCriteria(),
                new NpcDatabaseFeature.ChangeSort(List.of()),
                new NpcDatabaseFeature.SetAssignRandom(true),
                new NpcDatabaseFeature.DismissPromotionReport(),
                new NpcDatabaseFeature.LeaveArea(),
                new NpcDatabaseFeature.BackToMorphs()))
            assertFalse(feature.isMutation(local), local.toString());
    }

    /**
     * Single promotion reports its published Project sequence with OWNER_AREA scope, bulk promotion reports its
     * published Project sequence with OWNER_EXCLUSIVE scope, and empty promotions or non-promotion updates leave
     * projectSequence empty with SHARED scope.
     */
    @Test
    void promotionsDeclareProjectSequenceAndDiagnosticsScopeOnlyWhenProjectFlowRuns() throws Exception {
        Path source = temporaryDirectory.resolve("promotions.txt");
        Files.writeString(source, "Master.esm | Amber | First | NordRace | 00000A\n"
                + "Master.esm | Beta | Second | NordRace | 00000B\n");
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview",
                ProjectSessions.create(emptySettings()));
        NpcDatabaseFeature feature = new NpcDatabaseFeature(flow, Clock.fixed(START, ZoneOffset.UTC));

        NpcDatabaseFeature.Update emptySingle = feature.dispatch(new NpcDatabaseFeature.AddSelected());
        assertEquals(OptionalLong.empty(), emptySingle.projectSequence());
        assertEquals(WorkbenchFeature.DiagnosticsScope.SHARED, emptySingle.diagnosticsScope());

        NpcDatabaseFeature.Update emptyBulk = feature.dispatch(new NpcDatabaseFeature.AddAllVisible());
        assertEquals(OptionalLong.empty(), emptyBulk.projectSequence());
        assertEquals(WorkbenchFeature.DiagnosticsScope.SHARED, emptyBulk.diagnosticsScope());

        feature.commitSource(NpcDatabaseSourceReader.read(source));
        NpcDatabaseFeature.Update selected = feature.dispatch(new NpcDatabaseFeature.SelectRow(
                new NpcMorphAssignmentIdentity("Master.esm", "First")));
        assertEquals(OptionalLong.empty(), selected.projectSequence());
        assertEquals(WorkbenchFeature.DiagnosticsScope.SHARED, selected.diagnosticsScope());

        NpcDatabaseFeature.Update single = feature.dispatch(new NpcDatabaseFeature.AddSelected());
        assertEquals(OptionalLong.of(flow.frame().sequence()), single.projectSequence());
        assertEquals(WorkbenchFeature.DiagnosticsScope.OWNER_AREA, single.diagnosticsScope());

        NpcDatabaseFeature.Update bulk = feature.dispatch(new NpcDatabaseFeature.AddAllVisible());
        assertEquals(OptionalLong.of(flow.frame().sequence()), bulk.projectSequence());
        assertEquals(WorkbenchFeature.DiagnosticsScope.OWNER_EXCLUSIVE, bulk.diagnosticsScope());
    }

    /**
     * The canonical NPC Database columns expose the same headers and rendered cell text the table shows, including the
     * blank display-name fallback, and NPC Database entry identities match Project NPC Morph Assignment identities.
     */
    @Test
    void npcDatabaseColumnsMatchRenderedCellTextAndMorphAssignmentIdentity() {
        NPC entry = new NPC("Skyrim.esm | | AlphaEditor | NordRace \"Nord\" | 0001A696");
        List<String> columnIds = new ArrayList<>();
        List<String> cellValues = new ArrayList<>();
        for (FilterColumn<NPC> column : NpcDatabaseFeature.COLUMNS) {
            columnIds.add(column.getId());
            cellValues.add(column.cellValueOf(entry));
        }

        assertEquals(List.of("Name", "Master", "Race", "EditorID", "FormID"), columnIds);
        assertEquals(List.of("Unnamed (AlphaEditor)", "Skyrim.esm", "NordRace", "AlphaEditor", "1A696"), cellValues);

        NpcMorphAssignmentSnapshot assignment = new NpcMorphAssignmentSnapshot("Alpha", "Skyrim.esm", "AlphaEditor",
                "NordRace", "1A696", List.of("Alpha", "Beta"));
        assertSame(ProjectIdentities.npcDatabaseEntry(entry).getClass(),
                ProjectIdentities.npcMorphAssignment(assignment).getClass());
        assertEquals(ProjectIdentities.npcDatabaseEntry(entry), ProjectIdentities.npcMorphAssignment(assignment));
    }

    /**
     * The feature stays JavaFX-free through its intents, effects and the Project flow it promotes through, so an
     * Area can drive it and tests can run it without a toolkit.
     */
    @Test
    void featureReachesNoJavaFxType() {
        JavaFxFreeTypeGraph.assertJavaFxFree(NpcDatabaseFeature.class);
    }

    /** Types one character and returns the selected row's name. */
    private static String typeAhead(NpcDatabaseFeature feature, char typed) {
        return feature.dispatch(new NpcDatabaseFeature.TypeAhead(typed)).frame().selectedRow()
                .map(NPC::getName).orElseThrow();
    }
}
