package com.asdasfa.jbs2bg.workbench.npcdatabase;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

import org.junit.jupiter.api.Test;

import com.asdasfa.jbs2bg.data.NPC;
import com.asdasfa.jbs2bg.fx.FxTestToolkit;
import com.asdasfa.jbs2bg.project.DiagnosticSeverity;
import com.asdasfa.jbs2bg.project.NpcMorphAssignmentEdits;
import com.asdasfa.jbs2bg.project.ProjectDiagnostic;
import com.asdasfa.jbs2bg.project.ProjectSession;
import com.asdasfa.jbs2bg.project.SourceLocation;
import com.asdasfa.jbs2bg.testing.ManualExecutor;
import com.asdasfa.jbs2bg.workbench.AreaLoader;
import com.asdasfa.jbs2bg.workbench.AreaPanes;
import com.asdasfa.jbs2bg.workbench.AreaTest;
import com.asdasfa.jbs2bg.workbench.ModuleTest;
import com.asdasfa.jbs2bg.workbench.NpcPortraitViewer;
import com.asdasfa.jbs2bg.workbench.WorkbenchContext;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeature;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeedback;
import com.asdasfa.jbs2bg.workbench.WorkbenchNavigation;
import com.asdasfa.jbs2bg.workbench.WorkbenchNavigation.Landmark;
import com.asdasfa.jbs2bg.workbench.WorkbenchProjectFlow;
import com.asdasfa.jbs2bg.workbench.WorkbenchSatellites;
import com.asdasfa.jbs2bg.workbench.jobs.JobCoordinator;

import javafx.scene.AccessibleAttribute;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Control;
import javafx.scene.control.Label;
import javafx.scene.control.Labeled;
import javafx.scene.control.ListView;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import javafx.scene.control.ToggleButton;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.HBox;
import javafx.stage.Popup;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The NPC Database Area loaded alone through its own FXML, over a real {@link NpcDatabaseFeature} and importer on the
 * hosted coordinator, the shared portrait viewer, and a recording shell port. The NPC Database to Morphs journey,
 * the shell's diagnostics arbitration and Activity rendering stay in {@code WorkbenchControllerTest}.
 */
class NpcDatabaseAreaTest extends AreaTest<NpcDatabaseArea> {
    // Every satellite root the Area registered with the stand-in for the shell's appearance, oldest first.
    private final List<Parent> satelliteRoots = new ArrayList<>();
    // The registrations still open; the shell would re-theme and dismiss exactly these.
    private final List<Runnable> openSatellites = new ArrayList<>();

    /** Builds the feature and the shared portrait viewer the shell would, and loads the Area through its loader. */
    @Override
    protected AreaLoader.Loaded<NpcDatabaseArea> load(Collaborators collaborators) {
        NpcDatabaseFeature feature = new NpcDatabaseFeature(collaborators.flow(), collaborators.clock());
        WorkbenchSatellites satellites = (root, dismiss) -> {
            satelliteRoots.add(root);
            openSatellites.add(dismiss);
            return () -> openSatellites.remove(dismiss);
        };
        NpcPortraitViewer portraits = new NpcPortraitViewer(collaborators.environment().portraitDirectory(),
                collaborators.stage(), satellites, launcher -> {
            // The shell restores focus through its focus policy; no test here closes the portrait viewer.
        });
        return NpcDatabaseArea.load(feature, collaborators.flow().jobs(), collaborators.pipeline(),
                collaborators.platform(), collaborators.shell(), portraits, satellites, collaborators.stage());
    }

    /**
     * The Area's FXML loads on its own: its non-Node root holds the three landmark panes, and the first context
     * render fills the empty catalog's summary.
     */
    @Test
    void npcDatabaseAreaLoadsAloneIntoItsThreeLandmarkPanes() throws Exception {
        FxTestToolkit.runOnFxThread(() -> {
            AreaPanes panes = host().module().panes();

            assertSame(hosted().node("npcDatabasePrimaryScroll"), panes.getPrimary());
            assertSame(hosted().node("npcDatabaseEditorContent"), panes.getEditor());
            assertSame(hosted().node("npcDatabaseInspectorScroll"), panes.getInspector());
            assertTrue(hosted().<TableView<NPC>>node("npcCatalogTable").getItems().isEmpty());
            assertTrue(hosted().<ListView<?>>node("npcSourceList").getItems().isEmpty());
            assertFalse(hosted().<Button>node("importNpcSourcesButton").isDisabled());
            assertTrue(hosted().<Button>node("addNpcToProjectButton").isDisabled());
            assertTrue(shell.requests().isEmpty());
        });
    }

    /**
     * The NPC Database controls keep the accessible names, visible texts and nesting they had in the single
     * Workbench FXML, because the packaged smoke run finds them by name, role and parent region. The expected outline
     * is transcribed from the pre-extraction {@code workbench.fxml}; texts the first render rewrites show that render.
     */
    @Test
    void npcDatabasePanesKeepTheirAccessibleOutline() throws Exception {
        FxTestToolkit.runOnFxThread(() -> {
            AreaPanes panes = host().module().panes();

            assertEquals(List.of(
                    "ScrollPane #npcDatabasePrimaryScroll name=NPC Database source management",
                    "  VBox",
                    "    Label text=Sources",
                    "    Label #npcSourceCountText text=0 sources loaded name=NPC Database source count",
                    "    ListView #npcSourceList name=NPC Database sources",
                    "    Button #importNpcSourcesButton text=_Import sources… name=Import NPC Database sources",
                    "    Button #removeNpcSourceButton text=_Remove source name=Remove selected NPC Database source",
                    "    Button #clearNpcDatabaseButton text=_Clear visible entries"
                            + " name=Clear visible NPC Database entries"),
                    outline(panes.getPrimary()));
            assertEquals(List.of(
                    "VBox #npcDatabaseEditorContent",
                    "  Button #backToMorphsButton text=← _Back to Morphs name=Back to Morphs",
                    "  HBox #npcPromotionInfoBar name=NPC Database promotion notification",
                    "    VBox",
                    "      Label #npcPromotionInfoBarCue text=Validation",
                    "      Label #npcPromotionInfoBarMessage text=Promotion message",
                    "    Button #dismissNpcPromotionInfoBarButton text=_Dismiss"
                            + " name=Dismiss NPC Database promotion notification",
                    "  Label text=NPC catalog",
                    "  Label #npcCatalogSummary text=0 of 0 NPC Database entries visible; 0 filtered columns."
                            + " name=NPC Database catalog summary",
                    "  HBox",
                    "    Label text=_Sort NPC catalog:",
                    "    ComboBox #npcSortChoice name=NPC Database sort",
                    "  HBox",
                    "    ToggleButton #npcNameFilterButton text=Name name=Filter Name column",
                    "    ToggleButton #npcMasterFilterButton text=Master name=Filter Master column",
                    "    ToggleButton #npcRaceFilterButton text=Race name=Filter Race column",
                    "    ToggleButton #npcEditorIdFilterButton text=EditorID name=Filter EditorID column",
                    "    ToggleButton #npcFormIdFilterButton text=FormID name=Filter FormID column",
                    "    Button #clearNpcFiltersButton text=Reset _filters name=Clear NPC Database filters",
                    "  TableView #npcCatalogTable name=NPC Database catalog",
                    "    TableColumn #npcNameColumn text=Name",
                    "    TableColumn #npcMasterColumn text=Master",
                    "    TableColumn #npcRaceColumn text=Race",
                    "    TableColumn #npcEditorIdColumn text=EditorID",
                    "    TableColumn #npcFormIdColumn text=FormID",
                    "  Button #addAllNpcsToProjectButton text=Add _all visible NPCs to Project"
                            + " name=Add all visible NPCs to Project",
                    "  TextArea #npcPromotionDetails name=NPC Database promotion details"),
                    outline(panes.getEditor()));
            assertEquals(List.of(
                    "ScrollPane #npcDatabaseInspectorScroll name=NPC Database inspector controls",
                    "  VBox",
                    "    Label text=NPC inspector",
                    "    Label #npcInspectorName text=No NPC selected name=Selected NPC Database entry",
                    "    Label #npcInspectorSource text=Source: none name=NPC Database source",
                    "    Label #npcInspectorMaster text=Plugin: none name=NPC plugin",
                    "    Label #npcInspectorEditorId text=Editor ID: none name=NPC editor ID",
                    "    Label #npcInspectorRace text=Race: none name=NPC race",
                    "    Label #npcInspectorFormId text=Form ID: none name=NPC Form ID",
                    "    VBox",
                    "      Label text=NPC portrait",
                    "      ImageView #npcDatabasePortraitImage",
                    "      Label #npcDatabasePortraitStatus text=No NPC portrait selected"
                            + " name=NPC Database portrait status",
                    "      Button #openNpcDatabasePortraitViewerButton text=_Open portrait viewer"
                            + " name=Open NPC Database portrait viewer",
                    "    Button #addNpcToProjectButton text=_Add to Project name=Add selected NPC to Project",
                    "    CheckBox #assignRandomNpcPresetCheck text=Assign _random Slider Preset"
                            + " name=Assign random Slider Preset to promoted NPCs",
                    "    Label #npcDatabaseDiagnostics text=No source diagnostics name=NPC Database diagnostics"),
                    outline(panes.getInspector()));
        });
    }

    /** Imported NPC sources populate the independent catalog and its selection-following inspector. */
    @Test
    void npcDatabaseImportsSourcesAndInspectsSelectedCatalogRow() throws Exception {
        Path source = temporaryDirectory.resolve("npcs.txt");
        Files.writeString(source, "Skyrim.esm | Alpha | Alpha01 | NordRace | 00012345\n"
                + "Skyrim.esm | Beta | Beta01 | BretonRace | 00012346\n");
        platform.respondNpcSourcesWith(Optional.of(List.of(source)));
        FxTestToolkit.runOnFxThread(() -> {
            host();
            hosted().<Button>node("importNpcSourcesButton").fire();

            TableView<NPC> catalog = hosted().node("npcCatalogTable");
            assertEquals(List.of("Alpha", "Beta"), catalog.getItems().stream().map(NPC::getName).toList());
            assertEquals(1, hosted().<ListView<?>>node("npcSourceList").getItems().size());
            catalog.getSelectionModel().selectFirst();
            assertTrue(hosted().<Label>node("npcInspectorName").getText().contains("Alpha"));
            assertTrue(hosted().<Label>node("npcDatabasePortraitStatus").getText()
                    .contains("No portrait found"));
        });
    }

    /**
     * The NPC Database gate refuses mutations while any job runs, not only a Project-exclusive one: Enter-to-add is
     * refused during an NPC Database import, whose job leaves Templates and Morphs editable, until it settles.
     */
    @Test
    void npcDatabasePromotionIsRefusedWhileAnyJobRuns() throws Exception {
        Path npcSource = temporaryDirectory.resolve("first-import.txt");
        Files.writeString(npcSource, "Skyrim.esm | Amber | Amber01 | NordRace | 00012345\n");
        Path laterSource = temporaryDirectory.resolve("later-import.txt");
        Files.writeString(laterSource, "Skyrim.esm | Beta | Beta01 | NordRace | 00012346\n");
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = new JobCoordinator(worker, Runnable::run,
                Clock.fixed(Instant.parse("2026-10-13T12:00:00Z"), ZoneOffset.UTC),
                (delay, action) -> () -> {
                    // Each job is settled by the test before prolonged feedback is relevant.
                }, failure -> {
            throw new AssertionError("Unexpected coordinator callback failure", failure);
        });
        ProjectSession session = fixture().newSession();
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", session, jobs);
        platform.respondNpcSourcesWith(Optional.of(List.of(npcSource)));
        platform.respondNpcSourcesWith(Optional.of(List.of(laterSource)));
        FxTestToolkit.runOnFxThread(() -> {
            host(flow);
            Button importSources = hosted().node("importNpcSourcesButton");
            importSources.fire();
            worker.runNext();
            TableView<NPC> catalog = hosted().node("npcCatalogTable");
            catalog.getSelectionModel().selectFirst();
            importSources.fire();
            assertTrue(jobs.frame().active());
            assertFalse(jobs.frame().projectMutationsBlocked());

            catalog.requestFocus();
            sendKey(catalog, KeyCode.ENTER);

            assertTrue(session.getSnapshot().getNpcMorphAssignments().isEmpty());
            assertFalse(hosted().<Label>node("npcPromotionInfoBarMessage").getText().contains("Amber"));
            worker.runNext();
            assertFalse(jobs.frame().active());
            assertEquals("Amber", catalog.getSelectionModel().getSelectedItem().getName());

            sendKey(catalog, KeyCode.ENTER);

            assertEquals(1, session.getSnapshot().getNpcMorphAssignments().size());
        });
    }

    /** Column filters clear hidden selection, sorting changes order, and Clear freezes only visible identities. */
    @Test
    void npcDatabaseClearUsesFilteredVisibleScope() throws Exception {
        Path source = temporaryDirectory.resolve("filter-npcs.txt");
        Files.writeString(source, "Skyrim.esm | Alpha | Alpha01 | NordRace | 00012345\n"
                + "Skyrim.esm | Beta | Beta01 | BretonRace | 00012346\n");
        platform.respondNpcSourcesWith(Optional.of(List.of(source)));
        platform.respondConfirmationWith(WorkbenchFeedback.DialogAction.CLEAR);
        FxTestToolkit.runOnFxThread(() -> {
            host();
            // The column-filter popup needs a showing owner window.
            hosted().show();
            hosted().<Button>node("importNpcSourcesButton").fire();
            TableView<NPC> catalog = hosted().node("npcCatalogTable");
            catalog.getSelectionModel().selectFirst();

            ToggleButton raceFilter = hosted().node("npcRaceFilterButton");
            raceFilter.fire();
            Popup cancelledFilter = FxTestToolkit.showingPopup(hosted().stage(), "#npcColumnFilterChoices");
            sendKey(cancelledFilter.getScene().getRoot(), KeyCode.ESCAPE);
            assertFalse(cancelledFilter.isShowing());
            assertEquals(2, catalog.getItems().size());
            hideNpcColumnValue("Race", "NordRace");
            assertEquals(List.of("Beta"), catalog.getItems().stream().map(NPC::getName).toList());
            assertNull(catalog.getSelectionModel().getSelectedItem());
            assertTrue(hosted().<ToggleButton>node("npcRaceFilterButton")
                    .getAccessibleHelp().contains("active, collapsed"));

            hosted().<Button>node("clearNpcFiltersButton").fire();
            ComboBox<String> sort = hosted().node("npcSortChoice");
            sort.getSelectionModel().select("Name descending");
            assertEquals(List.of("Beta", "Alpha"), catalog.getItems().stream().map(NPC::getName).toList());

            hideNpcColumnValue("Name", "Beta");
            assertEquals(List.of("Alpha"), catalog.getItems().stream().map(NPC::getName).toList());
            hosted().<Button>node("clearNpcDatabaseButton").fire();
            assertTrue(catalog.getItems().isEmpty());
            hosted().<Button>node("clearNpcFiltersButton").fire();
            assertEquals(List.of("Beta"), catalog.getItems().stream().map(NPC::getName).toList());
        });
    }

    /** A malformed file publishes no rows from that file while earlier and later sources remain inspectable. */
    @Test
    void npcDatabaseMixedImportKeepsValidSourcesAndReportsRejectedLine() throws Exception {
        Path first = temporaryDirectory.resolve("first-npcs.txt");
        Path malformed = temporaryDirectory.resolve("malformed-npcs.txt");
        Path last = temporaryDirectory.resolve("last-npcs.txt");
        Files.writeString(first, "Skyrim.esm | Alpha | Alpha01 | NordRace | 00012345\n");
        Files.writeString(malformed, "Skyrim.esm | Ghost | Ghost01 | NordRace | 00012346\n"
                + "not an NPC row\n");
        Files.writeString(last, "Skyrim.esm | Gamma | Gamma01 | BretonRace | 00012347\n");
        platform.respondNpcSourcesWith(Optional.of(List.of(first, malformed, last)));
        platform.respondNpcSourcesWith(Optional.of(List.of(malformed)));
        FxTestToolkit.runOnFxThread(() -> {
            host();
            Button importButton = hosted().node("importNpcSourcesButton");
            importButton.fire();
            TableView<NPC> catalog = hosted().node("npcCatalogTable");
            assertEquals(List.of("Alpha", "Gamma"), catalog.getItems().stream().map(NPC::getName).toList());
            assertEquals(2, hosted().<ListView<?>>node("npcSourceList").getItems().size());
            String diagnostics = hosted().<Label>node("npcDatabaseDiagnostics").getText();
            assertTrue(diagnostics.contains("NPC_DATABASE_SOURCE_MALFORMED"));
            assertTrue(diagnostics.contains("malformed-npcs.txt:2"));
            assertTrue(hosted().flow().frame().snapshot().getNpcMorphAssignments().isEmpty());

            Files.writeString(malformed, "Skyrim.esm | Ghost | Ghost01 | NordRace | 00012346\n");
            importButton.fire();
            assertEquals(List.of("Alpha", "Gamma", "Ghost"),
                    catalog.getItems().stream().map(NPC::getName).toList());
            assertEquals("No source diagnostics", hosted().<Label>node("npcDatabaseDiagnostics").getText());
        });
    }

    /**
     * Each landmark resolves to the Area's own node, its last-resort default is the catalog rather than the source
     * list its primary content starts with, Ctrl+K reaches the first column filter, and Escape clears only a
     * selection that exists.
     */
    @Test
    void focusNodesSearchAndEscapeFollowTheCatalog() throws Exception {
        Path source = temporaryDirectory.resolve("focus-npcs.txt");
        Files.writeString(source, "Skyrim.esm | Alpha | Alpha01 | NordRace | 00012345\n");
        platform.respondNpcSourcesWith(Optional.of(List.of(source)));
        FxTestToolkit.runOnFxThread(() -> {
            NpcDatabaseArea area = host().module();
            hosted().show();

            assertSame(hosted().node("npcSourceList"), area.focusNode(Landmark.PRIMARY_CONTENT));
            assertSame(hosted().node("npcCatalogTable"), area.focusNode(Landmark.EDITOR));
            assertSame(hosted().node("npcInspectorName"), area.focusNode(Landmark.INSPECTOR));
            assertSame(hosted().node("npcCatalogTable"), area.defaultFocusNode());
            assertNull(area.focusNode(Landmark.NPC_DATABASE_LAUNCHER));
            assertFalse(area.escape(), "Escape without a selected row is left to the shell");

            area.focusSearch();
            assertSame(hosted().node("npcNameFilterButton"), hosted().stage().getScene().getFocusOwner());

            hosted().<Button>node("importNpcSourcesButton").fire();
            TableView<NPC> catalog = hosted().node("npcCatalogTable");
            catalog.getSelectionModel().selectFirst();
            assertTrue(area.escape());
            assertNull(catalog.getSelectionModel().getSelectedItem());
        });
    }

    /**
     * Add and Add All drive the shared pipeline's Project chrome with their declarative diagnostics scopes (OWNER_AREA
     * for single promotion, OWNER_EXCLUSIVE for bulk promotion), and Back to Morphs hands the promoted assignment to
     * the shell; the Area reaches no other Area and calls no shell Project-changed escape hatch.
     */
    @Test
    void promotionAndReturnGoThroughTheShellPort() throws Exception {
        Path source = temporaryDirectory.resolve("promote-npcs.txt");
        Files.writeString(source, "Skyrim.esm | Amber | Amber01 | NordRace | 00012345\n"
                + "Skyrim.esm | Beta | Beta01 | NordRace | 00012346\n");
        platform.respondNpcSourcesWith(Optional.of(List.of(source)));
        FxTestToolkit.runOnFxThread(() -> {
            host();
            hosted().<Button>node("importNpcSourcesButton").fire();
            hosted().<TableView<NPC>>node("npcCatalogTable").getSelectionModel().selectFirst();
            assertTrue(hosted().chromeRenders().isEmpty());
            int before = shell.requests().size();

            hosted().<Button>node("addNpcToProjectButton").fire();

            long afterSingle = hosted().flow().frame().sequence();
            assertEquals(List.of(new ModuleTest.ChromeRender(afterSingle, WorkbenchFeature.DiagnosticsScope.OWNER_AREA)),
                    hosted().chromeRenders());
            assertEquals(List.of("publishFeedback(Added Amber to the Project.)"),
                    shell.requests().subList(before, shell.requests().size()));
            int bulk = shell.requests().size();

            hosted().<Button>node("addAllNpcsToProjectButton").fire();

            long afterBulk = hosted().flow().frame().sequence();
            assertEquals(List.of(
                    new ModuleTest.ChromeRender(afterSingle, WorkbenchFeature.DiagnosticsScope.OWNER_AREA),
                    new ModuleTest.ChromeRender(afterBulk, WorkbenchFeature.DiagnosticsScope.OWNER_EXCLUSIVE)),
                    hosted().chromeRenders());
            assertEquals(2, hosted().flow().frame().snapshot().getNpcMorphAssignments().size());
            assertTrue(shell.requests().get(bulk).startsWith("publishFeedback("));
            int back = shell.requests().size();

            hosted().<Button>node("backToMorphsButton").fire();

            assertEquals(List.of("returnToMorphs(Beta01)"), shell.requests().subList(back, shell.requests().size()));
        });
    }

    /**
     * A cancelled single Add reports INFORMATION severity, CANCELLED disposition, truthful wording, and retains
     * the cancelled entry in the inline promotion details.
     */
    @Test
    void singleAddCancellationPublishesCancelledInformationStatusAndInlineDetails() throws Exception {
        Path source = temporaryDirectory.resolve("cancel-single-area.txt");
        Files.writeString(source, "Skyrim.esm | Amber | Amber01 | NordRace | 00012345\n");
        platform.respondNpcSourcesWith(Optional.of(List.of(source)));
        ScriptedPromotionSession session = new ScriptedPromotionSession(fixture().newSession());
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", session);
        FxTestToolkit.runOnFxThread(() -> {
            host(flow);
            hosted().<Button>node("importNpcSourcesButton").fire();
            hosted().<TableView<NPC>>node("npcCatalogTable").getSelectionModel().selectFirst();
            session.cancelApplies();

            hosted().<Button>node("addNpcToProjectButton").fire();

            assertEquals(new WorkbenchFeedback.StatusProjection(WorkbenchFeedback.Severity.INFORMATION,
                    "Adding Amber was cancelled.", WorkbenchFeedback.Disposition.CANCELLED.displayText()),
                    shell.feedbackFrame().status());
            assertTrue(hosted().<HBox>node("npcPromotionInfoBar").isVisible());
            assertEquals("Information", hosted().<Label>node("npcPromotionInfoBarCue").getText());
            assertEquals("Adding Amber was cancelled.", hosted().<Label>node("npcPromotionInfoBarMessage").getText());
            TextArea details = hosted().node("npcPromotionDetails");
            assertTrue(details.isVisible());
            assertEquals("Skyrim.esm / Amber01 — CANCELLED", details.getText());
            assertTrue(session.getSnapshot().getNpcMorphAssignments().isEmpty());
        });
    }

    /** Bulk Add All without cancelled rows keeps its established wording, VALIDATION severity, and disposition. */
    @Test
    void bulkPromotionKeepsZeroCancelledSummaryVerbatim() throws Exception {
        Path source = temporaryDirectory.resolve("bulk-zero-cancelled.txt");
        Files.writeString(source, "Skyrim.esm | Existing | Existing01 | NordRace | 00012345\n"
                + "Skyrim.esm | Amber | Amber01 | NordRace | 00012346\n");
        platform.respondNpcSourcesWith(Optional.of(List.of(source)));
        ScriptedPromotionSession session = new ScriptedPromotionSession(fixture().newSession());
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", session);
        flow.apply(NpcMorphAssignmentEdits.create("Existing", "Skyrim.esm", "Existing01", "NordRace", "12345"));
        FxTestToolkit.runOnFxThread(() -> {
            host(flow);
            hosted().<Button>node("importNpcSourcesButton").fire();

            hosted().<Button>node("addAllNpcsToProjectButton").fire();

            WorkbenchFeedback.ActivityRecord activity = shell.feedbackFrame().activities().getLast();
            assertEquals("Added 1 NPC Morph Assignments; 1 already in the Project; 0 rejected.", activity.message());
            assertEquals(WorkbenchFeedback.Severity.VALIDATION, activity.severity());
            assertEquals(WorkbenchFeedback.Disposition.COMPLETED_WITH_ISSUES, activity.disposition());
        });
    }

    /**
     * Bulk Add All with mixed DUPLICATE and CANCELLED rows reports INFORMATION severity (above VALIDATION),
     * CANCELLED disposition, appends the cancelled count, and retains cancelled rows in inline details.
     */
    @Test
    void bulkPromotionWithDuplicateAndCancelledReportsInformationAndCancelledDisposition() throws Exception {
        Path source = temporaryDirectory.resolve("bulk-dup-cancelled.txt");
        Files.writeString(source, "Skyrim.esm | Existing | Existing01 | NordRace | 00012345\n"
                + "Skyrim.esm | Amber | Amber01 | NordRace | 00012346\n"
                + "Skyrim.esm | Stopped | Stopped01 | NordRace | 00012347\n");
        platform.respondNpcSourcesWith(Optional.of(List.of(source)));
        ScriptedPromotionSession session = new ScriptedPromotionSession(fixture().newSession());
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", session);
        flow.apply(NpcMorphAssignmentEdits.create("Existing", "Skyrim.esm", "Existing01", "NordRace", "12345"));
        session.cancelBulkRow("Stopped01");
        FxTestToolkit.runOnFxThread(() -> {
            host(flow);
            hosted().<Button>node("importNpcSourcesButton").fire();

            hosted().<Button>node("addAllNpcsToProjectButton").fire();

            String expectedSummary = "Added 1 NPC Morph Assignments; 1 already in the Project; 0 rejected; 1 cancelled.";
            WorkbenchFeedback.ActivityRecord activity = shell.feedbackFrame().activities().getLast();
            assertEquals(expectedSummary, activity.message());
            assertEquals(WorkbenchFeedback.Severity.INFORMATION, activity.severity());
            assertEquals(WorkbenchFeedback.Disposition.CANCELLED, activity.disposition());
            assertEquals("Information", hosted().<Label>node("npcPromotionInfoBarCue").getText());
            assertEquals(expectedSummary, hosted().<Label>node("npcPromotionInfoBarMessage").getText());
            TextArea details = hosted().node("npcPromotionDetails");
            assertTrue(details.isVisible());
            assertTrue(details.getText().contains("Skyrim.esm / Existing01"));
            assertTrue(details.getText().contains("Skyrim.esm / Stopped01 — CANCELLED"));
            assertFalse(details.getText().contains("Amber01"));
            assertEquals(details.getText().lines().toList(), activity.details().orElseThrow().lines().toList());
        });
    }

    /**
     * Bulk Add All with mixed REJECTED and CANCELLED rows reports WARNING severity (above INFORMATION),
     * CANCELLED disposition, appends the cancelled count, and retains both entries in inline details.
     */
    @Test
    void bulkPromotionWithRejectedAndCancelledReportsWarningAndCancelledDisposition() throws Exception {
        Path source = temporaryDirectory.resolve("bulk-rejected-cancelled.txt");
        Files.writeString(source, "Skyrim.esm | Bad | Bad01 | NordRace | XYZ\n"
                + "Skyrim.esm | Stopped | Stopped01 | NordRace | 00012347\n");
        platform.respondNpcSourcesWith(Optional.of(List.of(source)));
        ScriptedPromotionSession session = new ScriptedPromotionSession(fixture().newSession());
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", session);
        session.cancelBulkRow("Stopped01");
        FxTestToolkit.runOnFxThread(() -> {
            host(flow);
            hosted().<Button>node("importNpcSourcesButton").fire();

            hosted().<Button>node("addAllNpcsToProjectButton").fire();

            String expectedSummary = "Added 0 NPC Morph Assignments; 0 already in the Project; 1 rejected; 1 cancelled.";
            WorkbenchFeedback.ActivityRecord activity = shell.feedbackFrame().activities().getLast();
            assertEquals(expectedSummary, activity.message());
            assertEquals(WorkbenchFeedback.Severity.WARNING, activity.severity());
            assertEquals(WorkbenchFeedback.Disposition.CANCELLED, activity.disposition());
            assertEquals("Warning", hosted().<Label>node("npcPromotionInfoBarCue").getText());
            assertEquals(expectedSummary, hosted().<Label>node("npcPromotionInfoBarMessage").getText());
            TextArea details = hosted().node("npcPromotionDetails");
            assertTrue(details.isVisible());
            assertTrue(details.getText().contains("Skyrim.esm / Bad01"));
            assertTrue(details.getText().contains("Skyrim.esm / Stopped01 — CANCELLED"));
        });
    }

    /**
     * Bulk Add All with mixed FAILED and CANCELLED rows keeps FAILURE severity highest while preserving
     * CANCELLED disposition, cancelled count wording, and inline details.
     */
    @Test
    void bulkPromotionWithFailedAndCancelledReportsFailureAndCancelledDisposition() throws Exception {
        Path source = temporaryDirectory.resolve("bulk-failed-cancelled.txt");
        Files.writeString(source, "Skyrim.esm | Broken | Broken01 | NordRace | 00012346\n"
                + "Skyrim.esm | Stopped | Stopped01 | NordRace | 00012347\n");
        platform.respondNpcSourcesWith(Optional.of(List.of(source)));
        ScriptedPromotionSession session = new ScriptedPromotionSession(fixture().newSession());
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", session);
        session.failBulkRow("Broken01", new ProjectDiagnostic("TEST_PROMOTION_FAILED", DiagnosticSeverity.ERROR,
                new SourceLocation(Optional.empty(), Optional.of("npc-promotion"), OptionalInt.empty(),
                        OptionalInt.empty()),
                "Promotion failed unexpectedly."));
        session.cancelBulkRow("Stopped01");
        FxTestToolkit.runOnFxThread(() -> {
            host(flow);
            hosted().<Button>node("importNpcSourcesButton").fire();

            hosted().<Button>node("addAllNpcsToProjectButton").fire();

            String expectedSummary = "Added 0 NPC Morph Assignments; 0 already in the Project; 1 rejected; 1 cancelled.";
            WorkbenchFeedback.ActivityRecord activity = shell.feedbackFrame().activities().getLast();
            assertEquals(expectedSummary, activity.message());
            assertEquals(WorkbenchFeedback.Severity.FAILURE, activity.severity());
            assertEquals(WorkbenchFeedback.Disposition.CANCELLED, activity.disposition());
            assertEquals("Failure", hosted().<Label>node("npcPromotionInfoBarCue").getText());
            assertEquals(expectedSummary, hosted().<Label>node("npcPromotionInfoBarMessage").getText());
            TextArea details = hosted().node("npcPromotionDetails");
            assertTrue(details.isVisible());
            assertTrue(details.getText().contains("Skyrim.esm / Broken01"));
            assertTrue(details.getText().contains("Skyrim.esm / Stopped01 — CANCELLED"));
        });
    }

    /**
     * Empty Add and Add All dispatches skip the Project chrome while still publishing Area feedback, and
     * {@code renderContext()} keeps the narrowed context and controls in parity with live job state.
     */
    @Test
    void emptyPromotionsSkipProjectChromeAndRenderContextTracksLiveJobState() throws Exception {
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = new JobCoordinator(worker, Runnable::run,
                Clock.fixed(Instant.parse("2026-09-01T20:00:00Z"), ZoneOffset.UTC),
                (delay, action) -> () -> {
                    // This test settles the queued job immediately after verifying busy context parity.
                }, failure -> {
            throw new AssertionError("Unexpected coordinator callback failure", failure);
        });
        Path source = temporaryDirectory.resolve("parity-npcs.txt");
        Files.writeString(source, "Skyrim.esm | Amber | Amber01 | NordRace | 00012345\n");
        platform.respondNpcSourcesWith(Optional.of(List.of(source)));
        FxTestToolkit.runOnFxThread(() -> {
            NpcDatabaseArea area = host(jobs).module();
            assertEquals(new WorkbenchContext(false, false, true), hosted().context());

            area.dispatch(new NpcDatabaseFeature.AddSelected());
            area.dispatch(new NpcDatabaseFeature.AddAllVisible());

            assertTrue(hosted().chromeRenders().isEmpty());
            assertEquals(List.of(
                    "publishFeedback(Select an NPC Database entry to add.)",
                    "publishFeedback(No visible NPC Database entries to add.)"), shell.requests());

            Button importButton = hosted().node("importNpcSourcesButton");
            importButton.fire();
            hosted().renderContext();
            assertEquals(new WorkbenchContext(false, true, true), hosted().context());
            assertTrue(importButton.isDisabled());

            worker.runNext();
            hosted().renderContext();
            assertEquals(new WorkbenchContext(false, false, true), hosted().context());
            assertFalse(importButton.isDisabled());
        });
    }

    /**
     * A source-removal confirmation captures the focus target before its dialog and asks the shell to restore it once
     * the dialog answers, whether the user declined or confirmed, before the feature acts on the answer.
     */
    @Test
    void sourceRemovalConfirmationRestoresTheFocusItCapturedBeforeTheDialog() throws Exception {
        Path first = temporaryDirectory.resolve("first-npcs.txt");
        Path second = temporaryDirectory.resolve("second-npcs.txt");
        Files.writeString(first, "Skyrim.esm | Amber | Amber01 | NordRace | 00012345\n");
        Files.writeString(second, "Skyrim.esm | Beta | Beta01 | NordRace | 00012346\n");
        platform.respondNpcSourcesWith(Optional.of(List.of(first, second)));
        platform.respondConfirmationWith(WorkbenchFeedback.DialogAction.CANCEL);
        platform.respondConfirmationWith(WorkbenchFeedback.DialogAction.REMOVE);
        FxTestToolkit.runOnFxThread(() -> {
            host();
            hosted().<Button>node("importNpcSourcesButton").fire();
            ListView<?> sources = hosted().node("npcSourceList");
            sources.getSelectionModel().selectFirst();
            shell.focusTargetIs(new WorkbenchNavigation.FocusTarget(WorkbenchNavigation.Area.NPC_DATABASE,
                    Landmark.PRIMARY_CONTENT));
            Button remove = hosted().node("removeNpcSourceButton");

            int declined = shell.requests().size();
            remove.fire();

            assertEquals(List.of("currentFocus()", "requestFocus(NPC_DATABASE, PRIMARY_CONTENT)"),
                    shell.requests().subList(declined, shell.requests().size()));
            assertEquals(2, sources.getItems().size());

            int confirmed = shell.requests().size();
            remove.fire();

            List<String> requests = shell.requests().subList(confirmed, shell.requests().size());
            assertEquals(List.of("currentFocus()", "requestFocus(NPC_DATABASE, PRIMARY_CONTENT)"),
                    requests.subList(0, 2), "focus is restored before the removal is reported");
            assertEquals(1, sources.getItems().size());
        });
    }

    /**
     * Opening the narrow inspector overlay scrolls the inspector to the top at once, and again after the overlay's
     * layout, which can restore the old position.
     */
    @Test
    void inspectorScrollResetsNowAndAgainAfterTheOverlayLaysOut() throws Exception {
        FxTestToolkit.runOnFxThread(() -> {
            NpcDatabaseArea area = host().module();
            ScrollPane inspector = hosted().node("npcDatabaseInspectorScroll");
            inspector.setVvalue(1.0);

            area.resetInspectorScroll();

            assertEquals(0.0, inspector.getVvalue(), "reset before the overlay lays out");
            // Stands in for the overlay's layout restoring the old position after the call.
            inspector.setVvalue(1.0);
        });
        FxTestToolkit.runOnFxThread(() -> assertEquals(0.0,
                hosted().<ScrollPane>node("npcDatabaseInspectorScroll").getVvalue(), "reset again after layout"));
    }

    /**
     * The column-filter popup registers with the shell's appearance while it shows; leaving the Area hides it, which
     * closes the registration and asks the shell to restore focus to its launcher, and ends the visit's promotion
     * report.
     */
    @Test
    void leavingHidesTheColumnFilterPopupAndEndsTheVisit() throws Exception {
        Path source = temporaryDirectory.resolve("leave-npcs.txt");
        Files.writeString(source, "Skyrim.esm | Amber | Amber01 | NordRace | 00012345\n");
        platform.respondNpcSourcesWith(Optional.of(List.of(source)));
        FxTestToolkit.runOnFxThread(() -> {
            NpcDatabaseArea area = host().module();
            hosted().show();
            hosted().<Button>node("importNpcSourcesButton").fire();
            hosted().<TableView<NPC>>node("npcCatalogTable").getSelectionModel().selectFirst();
            Button add = hosted().node("addNpcToProjectButton");
            add.fire();
            add.fire();
            assertTrue(hosted().<HBox>node("npcPromotionInfoBar").isVisible());
            ToggleButton nameFilter = hosted().node("npcNameFilterButton");
            nameFilter.fire();
            Popup popup = FxTestToolkit.showingPopup(hosted().stage(), "#npcColumnFilterChoices");
            assertEquals(1, satelliteRoots.size());
            assertSame(popup.getContent().getFirst(), satelliteRoots.getFirst());
            assertEquals(1, openSatellites.size());
            int before = shell.requests().size();

            area.leave();

            assertFalse(popup.isShowing());
            assertTrue(openSatellites.isEmpty(), "the hidden popup closed its registration");
            assertTrue(nameFilter.getAccessibleHelp().contains("collapsed"));
            assertEquals(List.of("restoreFocusAfterSatellite(npcNameFilterButton, EDITOR)"),
                    shell.requests().subList(before, shell.requests().size()));
            assertFalse(hosted().<HBox>node("npcPromotionInfoBar").isVisible());
        });
    }

    /** An NPC column filter focuses its checklist as it opens and returns focus to its launcher on Escape. */
    @Test
    void npcColumnFilterTakesFocusOnOpenAndReturnsItToTheLauncherOnClose() throws Exception {
        Path source = temporaryDirectory.resolve("npcs.txt");
        Files.writeString(source, "Skyrim.esm | Alpha | Alpha01 | NordRace | 00012345\n");
        platform.respondNpcSourcesWith(Optional.of(List.of(source)));
        FxTestToolkit.runOnFxThread(() -> {
            host();
            try {
                hosted().show();
                hosted().<Button>node("importNpcSourcesButton").fire();
                ToggleButton launcher = hosted().node("npcNameFilterButton");
                hosted().<Node>node("npcCatalogTable").requestFocus();

                launcher.fire();

                Popup popup = FxTestToolkit.showingPopup(hosted().stage(), "#npcColumnFilterChoices");
                assertSame(popup.getScene().getRoot().lookup("#npcColumnFilterChoices"),
                        popup.getScene().getFocusOwner());
                int before = shell.requests().size();

                sendKey(popup.getScene().getRoot(), KeyCode.ESCAPE);

                assertFalse(popup.isShowing());
                // The Area hands its launcher to the shell, whose focus policy focuses it while it can take focus
                // (WorkbenchFocusPolicyTest.satelliteCloseRestoresFocusToItsLauncher).
                assertEquals(List.of("restoreFocusAfterSatellite(npcNameFilterButton, EDITOR)"),
                        shell.requests().subList(before, shell.requests().size()));
            } finally {
                hosted().stage().close();
            }
        });
    }

    /**
     * NPC Database labels keep a stable accessible name for UIA lookup and publish their changing value as HelpText;
     * the portrait status does the same, with its own guidance before any entry is selected.
     */
    @Test
    void npcDatabaseLabelsAndPortraitStatusPublishTheirValueAsHelpText() throws Exception {
        Path source = temporaryDirectory.resolve("npcs.txt");
        Files.writeString(source, "Skyrim.esm | Zq Portraitless | ZqNone01 | NordRace | 00012345\n"
                + "Skyrim.esm | Zq Second | ZqNone02 | BretonRace | 00012346\n");
        platform.respondNpcSourcesWith(Optional.of(List.of(source)));

        FxTestToolkit.runOnFxThread(() -> {
            host();

            Map<String, String> empty = new LinkedHashMap<>();
            empty.put("NPC Database source count", "0 sources loaded");
            empty.put("NPC Database catalog summary", "0 of 0 NPC Database entries visible; 0 filtered columns.");
            empty.put("Selected NPC Database entry", "No NPC selected");
            empty.put("NPC Database source", "Source: none");
            empty.put("NPC plugin", "Plugin: none");
            empty.put("NPC editor ID", "Editor ID: none");
            empty.put("NPC race", "Race: none");
            empty.put("NPC Form ID", "Form ID: none");
            empty.put("NPC Database diagnostics", "No source diagnostics");
            empty.put("NPC Database portrait status", "Select an NPC Database entry to inspect its portrait.");
            assertEquals(empty, npcDatabaseHelpText());

            hosted().<Button>node("importNpcSourcesButton").fire();
            TableView<NPC> catalog = hosted().node("npcCatalogTable");
            catalog.getSelectionModel().select(catalog.getItems().stream()
                    .filter(npc -> npc.getName().equals("Zq Portraitless")).findFirst().orElseThrow());

            Map<String, String> selected = new LinkedHashMap<>();
            selected.put("NPC Database source count", "1 source loaded");
            selected.put("NPC Database catalog summary", "2 of 2 NPC Database entries visible; 0 filtered columns.");
            selected.put("Selected NPC Database entry", "Zq Portraitless");
            selected.put("NPC Database source", "Source: " + source);
            selected.put("NPC plugin", "Plugin: Skyrim.esm");
            selected.put("NPC editor ID", "Editor ID: ZqNone01");
            selected.put("NPC race", "Race: NordRace");
            selected.put("NPC Form ID", "Form ID: 12345");
            selected.put("NPC Database diagnostics", "No source diagnostics");
            selected.put("NPC Database portrait status", "No portrait found. Expected images/Zq Portraitless "
                    + "(ZqNone01).jpg (or .jpeg, .png, .bmp), then a display-name-only image.");
            assertEquals(selected, npcDatabaseHelpText());
        });
    }

    /**
     * Reads each NPC Database label the way UIA does: its stable accessible name (TEXT) mapped to its HelpText
     * (HELP). Fails if a label's displayed text and HelpText disagree, except for the portrait guidance.
     */
    private Map<String, String> npcDatabaseHelpText() {
        Map<String, String> values = new LinkedHashMap<>();
        for (String id : List.of("npcSourceCountText", "npcCatalogSummary", "npcInspectorName",
                "npcInspectorSource", "npcInspectorMaster", "npcInspectorEditorId", "npcInspectorRace",
                "npcInspectorFormId", "npcDatabaseDiagnostics", "npcDatabasePortraitStatus")) {
            Label label = hosted().node(id);
            String help = (String) label.queryAccessibleAttribute(AccessibleAttribute.HELP);
            if (!id.equals("npcDatabasePortraitStatus") || !label.getText().equals("No NPC portrait selected"))
                assertEquals(label.getText(), help, id + " HelpText must mirror its displayed value");
            values.put((String) label.queryAccessibleAttribute(AccessibleAttribute.TEXT), help);
        }
        return values;
    }

    /** Delivers one unmodified key press to a node through the same key-event seam as JavaFX. */
    private static void sendKey(Node target, KeyCode code) {
        target.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", code, false, false, false, false));
    }

    /** Opens a named NPC column checklist, toggles one exact value with Space, and applies it with Enter. */
    private void hideNpcColumnValue(String column, String value) {
        String buttonId = switch (column) {
            case "Name" -> "npcNameFilterButton";
            case "Race" -> "npcRaceFilterButton";
            default -> throw new IllegalArgumentException("Unsupported test column: " + column);
        };
        ToggleButton launcher = hosted().node(buttonId);
        launcher.fire();
        Popup popup = FxTestToolkit.showingPopup(launcher.getScene().getWindow(), "#npcColumnFilterChoices");
        assertTrue(launcher.getAccessibleHelp().contains("expanded"));
        ListView<?> choices = (ListView<?>) popup.getScene().getRoot().lookup("#npcColumnFilterChoices");
        int index = java.util.stream.IntStream.range(0, choices.getItems().size())
                .filter(candidate -> choices.getItems().get(candidate).toString().equals(value))
                .findFirst().orElseThrow();
        choices.getSelectionModel().select(index);
        sendKey(choices, KeyCode.SPACE);
        sendKey(choices, KeyCode.ENTER);
        assertFalse(popup.isShowing());
    }

    /** Lists a pane's nodes depth-first as type, id, Labeled text and accessible name, one line each. */
    private static List<String> outline(Node pane) {
        List<String> lines = new ArrayList<>();
        outline(pane, 0, lines);
        return lines;
    }

    /** Appends one node's line and its children's at the next depth; a TableView lists its columns. */
    private static void outline(Node node, int depth, List<String> lines) {
        StringBuilder line = new StringBuilder("  ".repeat(depth)).append(node.getClass().getSimpleName());
        if (node.getId() != null)
            line.append(" #").append(node.getId());
        if (node instanceof Labeled labeled && labeled.getText() != null)
            line.append(" text=").append(labeled.getText());
        if (node.getAccessibleText() != null)
            line.append(" name=").append(node.getAccessibleText());
        lines.add(line.toString());
        if (node instanceof ScrollPane scroll && scroll.getContent() != null)
            outline(scroll.getContent(), depth + 1, lines);
        else if (node instanceof TableView<?> table)
            for (TableColumn<?, ?> column : table.getColumns())
                lines.add("  ".repeat(depth + 1) + "TableColumn #" + column.getId() + " text=" + column.getText());
        else if (node instanceof Parent parent && !(node instanceof Control))
            parent.getChildrenUnmodifiable().forEach(child -> outline(child, depth + 1, lines));
    }
}
