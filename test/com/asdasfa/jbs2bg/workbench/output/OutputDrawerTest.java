package com.asdasfa.jbs2bg.workbench.output;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import com.asdasfa.jbs2bg.data.Settings;
import com.asdasfa.jbs2bg.fx.FxTestToolkit;
import com.asdasfa.jbs2bg.project.NpcMorphAssignmentIdentity;
import com.asdasfa.jbs2bg.project.SliderPresetEdits;
import com.asdasfa.jbs2bg.testing.ManualExecutor;
import com.asdasfa.jbs2bg.workbench.ModuleTest;
import com.asdasfa.jbs2bg.workbench.RecordingShellPort;
import com.asdasfa.jbs2bg.workbench.ShellPort;
import com.asdasfa.jbs2bg.workbench.WorkbenchContext;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeedback;
import com.asdasfa.jbs2bg.workbench.WorkbenchNavigation;
import com.asdasfa.jbs2bg.workbench.WorkbenchNavigation.Landmark;
import com.asdasfa.jbs2bg.workbench.WorkbenchProjectFlow;
import com.asdasfa.jbs2bg.workbench.jobs.JobCoordinator;

import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Control;
import javafx.scene.control.Labeled;
import javafx.scene.control.Slider;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextArea;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The Output drawer loaded alone through its own FXML, over a real {@link OutputFeature} on the hosted coordinator,
 * a recording platform and a recording shell port. The shell's Output shortcuts, navigation and the Settings to
 * Output journey stay in {@code WorkbenchControllerTest}.
 */
class OutputDrawerTest extends ModuleTest<OutputDrawer> {
    private static final String EMPTY_TEXT = "Generate Project output to inspect it here.";
    // The context's live-Settings flag; a test clears it to stand for rejected startup Settings.
    private boolean settingsLive = true;
    private boolean omitRedundantSliders;
    private OutputFeature feature;
    private Runnable onRevealOutput;

    /** Builds the Output feature the shell would, and loads the drawer through its production loader. */
    @Override
    protected Mount<OutputDrawer> mount(Collaborators collaborators) {
        Settings settings = collaborators.environment().settings();
        feature = new OutputFeature(collaborators.flow(), () -> settingsLive
                ? Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), omitRedundantSliders))
                : Optional.empty());
        ShellPort shellPort = observeReveal(collaborators.shell());
        OutputDrawer.Loaded loaded = OutputDrawer.load(feature, collaborators.platform(), shellPort,
                collaborators.stage());
        OutputDrawer drawer = loaded.drawer();
        // The shell reveals the drawer only through navigation; the hosted drawer is always the revealed one.
        drawer.reveal(true);
        OutputDrawerParts parts = drawer.parts();
        return new Mount<>(drawer, loaded.namespace(), new VBox(parts.getGenerateButton(), parts.getDrawer()),
                drawer::render);
    }

    /** Wraps the recording shell port so a test can observe drawer state at the instant revealOutput runs. */
    private ShellPort observeReveal(ShellPort delegate) {
        return new ShellPort() {
            @Override
            public void publishFeedback(Function<WorkbenchFeedback, WorkbenchFeedback.Frame> publication) {
                delegate.publishFeedback(publication);
            }

            @Override
            public void generationSettingsChanged() {
                delegate.generationSettingsChanged();
            }

            @Override
            public void revealOutput() {
                delegate.revealOutput();
                if (onRevealOutput != null)
                    onRevealOutput.run();
            }

            @Override
            public void returnToMorphs(Optional<NpcMorphAssignmentIdentity> assignment) {
                delegate.returnToMorphs(assignment);
            }

            @Override
            public void openNpcDatabase(WorkbenchNavigation.FocusTarget returnTarget) {
                delegate.openNpcDatabase(returnTarget);
            }

            @Override
            public void revealPrimaryContent() {
                delegate.revealPrimaryContent();
            }

            @Override
            public void importBodySlidePresets() {
                delegate.importBodySlidePresets();
            }

            @Override
            public WorkbenchNavigation.FocusTarget currentFocus() {
                return delegate.currentFocus();
            }

            @Override
            public void requestFocus(WorkbenchNavigation.FocusTarget target) {
                delegate.requestFocus(target);
            }

            @Override
            public void restoreFocusAfterSatellite(Node launcher, Landmark fallback) {
                delegate.restoreFocusAfterSatellite(launcher, fallback);
            }
        };
    }

    /** @return the test's live-Settings flag */
    @Override
    protected boolean settingsLiveAvailable() {
        return settingsLive;
    }

    /** A coordinator whose worker lane the test advances by hand, publishing inline. */
    private static JobCoordinator manualJobs(ManualExecutor worker) {
        return new JobCoordinator(worker, Runnable::run,
                Clock.fixed(Instant.parse("2026-08-31T20:00:00Z"), ZoneOffset.UTC),
                (delay, action) -> () -> {
                    // These small generated Projects settle before prolonged cancellation feedback is relevant.
                }, failure -> {
            throw new AssertionError("Unexpected coordinator callback failure", failure);
        });
    }

    /**
     * The drawer's FXML loads on its own: its non-Node root holds the drawer and the Generate button the shell places
     * in the Area header, and the first context render fills the empty Output state.
     */
    @Test
    void outputDrawerLoadsAloneWithItsGenerateButton() throws Exception {
        FxTestToolkit.runOnFxThread(() -> {
            OutputDrawerParts parts = host().module().parts();

            assertSame(hosted().node("outputDrawer"), parts.getDrawer());
            assertSame(hosted().node("generateOutputButton"), parts.getGenerateButton());
            assertEquals(EMPTY_TEXT, hosted().<TextArea>node("templatesOutputText").getText());
            assertFalse(hosted().<Button>node("generateOutputButton").isDisabled());
            assertTrue(hosted().<Button>node("copyOutputButton").isDisabled());
            assertTrue(hosted().<Button>node("exportOutputButton").isDisabled());
            assertEquals("No generated Output is available.",
                    hosted().<TabPane>node("outputTabs").getAccessibleHelp());
            assertTrue(shell.requests().isEmpty());
        });
    }

    /**
     * The drawer controls keep the accessible names, visible texts and nesting they had in the single Workbench FXML,
     * because the packaged smoke run finds them by name, role and parent region. The expected outline is transcribed
     * from the pre-extraction {@code workbench.fxml}.
     */
    @Test
    void outputDrawerKeepsItsAccessibleOutline() throws Exception {
        FxTestToolkit.runOnFxThread(() -> {
            OutputDrawerParts parts = host().module().parts();

            assertEquals(List.of("Button #generateOutputButton text=_Generate name=Generate Project output"),
                    outline(parts.getGenerateButton()));
            assertEquals(List.of(
                    "VBox #outputDrawer name=Output",
                    "  HBox",
                    "    Label #outputFocusTarget text=Output name=Output generated text",
                    "    Region",
                    "    Button #copyOutputButton text=_Copy name=Copy selected Output artifact",
                    "    Button #exportOutputButton text=_Export All… name=Export all Output artifacts",
                    "    Label text=Drawer height",
                    "    Slider #outputDrawerHeight name=Output drawer height",
                    "  TabPane #outputTabs name=Generated Output tabs",
                    "    Tab #templatesOutputTab text=Templates",
                    "      TextArea #templatesOutputText name=Generated Templates output",
                    "    Tab #morphsOutputTab text=Morphs",
                    "      TextArea #morphsOutputText name=Generated Morphs output",
                    "    Tab #bosOutputTab text=BoS JSON",
                    "      VBox",
                    "        Label text=BoS Slider _Preset:",
                    "        ComboBox #bosArtifactChoice name=Generated BoS Slider Preset",
                    "        TextArea #bosOutputText name=Generated BoS JSON output",
                    "        Button #exportSelectedBosButton text=Export _Selected… name=Export selected BoS JSON artifact"),
                    outline(parts.getDrawer()));
        });
    }

    /**
     * The drawer answers the Output landmark with its focus target and nothing else, and shows or hides itself as the
     * shell's navigation reveals or dismisses it.
     */
    @Test
    void focusNodeAndRevealFollowTheShellsNavigation() throws Exception {
        FxTestToolkit.runOnFxThread(() -> {
            OutputDrawer drawer = host().module();
            VBox outputDrawer = hosted().node("outputDrawer");

            assertSame(hosted().node("outputFocusTarget"), drawer.focusNode(Landmark.OUTPUT));
            assertNull(drawer.focusNode(Landmark.OUTPUT_LAUNCHER));
            assertNull(drawer.focusNode(Landmark.EDITOR));

            drawer.reveal(false);
            assertFalse(outputDrawer.isVisible());
            assertFalse(outputDrawer.isManaged());
            drawer.reveal(true);
            assertTrue(outputDrawer.isVisible());
            assertTrue(outputDrawer.isManaged());
        });
    }

    /**
     * The height Slider sizes the drawer, and a short Workbench content area lowers the Slider's maximum to keep the
     * drawer proportional, clamping a taller choice.
     */
    @Test
    void drawerHeightFollowsItsSliderWithinTheContentHeight() throws Exception {
        FxTestToolkit.runOnFxThread(() -> {
            OutputDrawer drawer = host().module();
            VBox outputDrawer = hosted().node("outputDrawer");
            Slider height = hosted().node("outputDrawerHeight");

            assertEquals(220.0, outputDrawer.getPrefHeight());
            height.setValue(260.0);
            assertEquals(260.0, outputDrawer.getPrefHeight());
            assertEquals(260.0, outputDrawer.getMaxHeight());

            drawer.fitContentHeight(300.0);
            assertEquals(195.0, height.getMax());
            assertEquals(195.0, outputDrawer.getPrefHeight());
            drawer.fitContentHeight(1000.0);
            assertEquals(650.0, height.getMax());
            assertEquals(195.0, height.getValue());
        });
    }

    /**
     * Without live Settings, Generate is disabled and its keyboard dispatch is refused by OutputFeature before any job
     * starts, since the shortcut bypasses the disabled button; restoring live Settings re-enables both.
     */
    @Test
    void generateNeedsLiveSettingsEvenFromTheKeyboard() throws Exception {
        settingsLive = false;
        FxTestToolkit.runOnFxThread(() -> {
            OutputDrawer drawer = host().module();
            Button generate = hosted().node("generateOutputButton");

            assertTrue(generate.isDisabled());
            drawer.dispatch(new OutputFeature.Generate());
            assertFalse(hosted().flow().jobs().frame().active());
            assertTrue(hosted().flow().jobs().frame().attempt().isEmpty());

            settingsLive = true;
            hosted().renderContext();
            assertFalse(generate.isDisabled());
            drawer.dispatch(new OutputFeature.Generate());
            assertEquals(OutputFeature.Freshness.FRESH, feature.frame().freshness());
            assertEquals(List.of("revealOutput()"), shell.requests());
        });
    }

    /** Ctrl+G publishes all captured Output tabs through the central job without moving editor focus. */
    @Test
    void generateRendersReadOnlyOutputTabsWithoutStealingFocus() throws Exception {
        Settings.Result initialized = fixture().startup();
        assertTrue(initialized.isSuccessful());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker);
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow(
                "BS2BG Preview", fixture().newSession(), jobs);
        flow.apply(SliderPresetEdits.create("Generated UI"));

        FxTestToolkit.runOnFxThread(() -> {
            host(flow).show();
            Scene scene = hosted().stage().getScene();
            TextArea templates = hosted().node("templatesOutputText");
            // The focus witness is a drawer control the Generate render rewrites; the drawer must not move focus.
            templates.requestFocus();
            // The shell's Ctrl+G calls the drawer's dispatch with Generate.
            hosted().module().dispatch(new OutputFeature.Generate());

            Button generate = hosted().node("generateOutputButton");
            assertTrue(jobs.frame().active());
            assertTrue(generate.isDisabled());
            worker.runNext();

            assertEquals(List.of("revealOutput()"), shell.requests());
            TabPane tabs = hosted().node("outputTabs");
            TextArea morphs = hosted().node("morphsOutputText");
            TextArea bos = hosted().node("bosOutputText");
            assertEquals(3, tabs.getTabs().size());
            assertTrue(templates.getText().startsWith("Generated UI="));
            assertEquals("", morphs.getText());
            assertFalse(bos.getText().isEmpty());
            for (TextArea output : List.of(templates, morphs, bos)) {
                assertFalse(output.isEditable());
                assertTrue(output.isFocusTraversable());
            }
            assertSame(templates, scene.getFocusOwner());
            hosted().stage().close();
        });
    }

    /** Output controls realize accepted copy and complete/selected export effects without reading editable UI state. */
    @Test
    void copyAndExportOutputUseThePlatformAdapterAndCentralJobPath() throws Exception {
        Settings.Result initialized = fixture().startup();
        assertTrue(initialized.isSuccessful());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker);
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow(
                "BS2BG Preview", fixture().newSession(), jobs);
        flow.apply(SliderPresetEdits.create("Platform Output"));
        Path completeDirectory = Files.createDirectory(temporaryDirectory.resolve("complete-output"));
        Path selectedFile = temporaryDirectory.resolve("selected.JSON");
        platform.respondOutputDirectoryWith(Optional.of(completeDirectory));
        platform.respondOutputFileWith(Optional.of(selectedFile));

        FxTestToolkit.runOnFxThread(() -> {
            host(flow).show();
            Scene scene = hosted().stage().getScene();
            TextArea templates = hosted().node("templatesOutputText");
            // The focus witness is a drawer control; copy and both exports must leave focus where it was.
            templates.requestFocus();
            hosted().<Button>node("generateOutputButton").fire();
            worker.runNext();

            Button copy = hosted().node("copyOutputButton");
            Button exportAll = hosted().node("exportOutputButton");
            assertFalse(copy.isDisabled());
            assertFalse(exportAll.isDisabled());
            copy.fire();
            assertEquals(List.of(templates.getText()), platform.clipboardTexts());
            assertEquals("templates.ini copied to the clipboard.",
                    shell.feedbackFrame().infoBar().map(WorkbenchFeedback.InfoBar::message).orElseThrow());
            assertSame(templates, scene.getFocusOwner());

            // The shell's Ctrl+E calls the drawer's dispatch with Export.
            hosted().module().dispatch(new OutputFeature.Export());
            assertTrue(jobs.frame().active());
            assertTrue(exportAll.isDisabled());
            worker.runNext();
            assertArrayEquals(templates.getText().getBytes(StandardCharsets.UTF_8),
                    Files.readAllBytes(completeDirectory.resolve("templates.ini")));
            assertSame(templates, scene.getFocusOwner());

            TabPane tabs = hosted().node("outputTabs");
            tabs.getSelectionModel().select(hosted().<Tab>node("bosOutputTab"));
            Button selectedExport = hosted().node("exportSelectedBosButton");
            assertFalse(selectedExport.isDisabled());
            String bos = hosted().<TextArea>node("bosOutputText").getText();
            selectedExport.fire();
            worker.runNext();
            assertArrayEquals(bos.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(selectedFile));
            hosted().stage().close();
        });
    }

    /**
     * Pure-pull reconciliation: accepting a changed Project frame updates OutputFeature without pushing a paint into
     * OutputDrawer before the shell delivers the fresh WorkbenchContext.
     */
    @Test
    void acceptProjectFrameDoesNotPaintBeforeRenderContext() throws Exception {
        Settings.Result initialized = fixture().startup();
        assertTrue(initialized.isSuccessful());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker);
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture().newSession(), jobs);
        flow.apply(SliderPresetEdits.create("Before Edit"));

        FxTestToolkit.runOnFxThread(() -> {
            host(flow);
            hosted().module().dispatch(new OutputFeature.Generate());
            worker.runNext();

            TextArea templates = hosted().node("templatesOutputText");
            Button copy = hosted().node("copyOutputButton");
            assertTrue(templates.getText().startsWith("Before Edit="));
            assertFalse(copy.isDisabled());
            assertEquals(List.of("revealOutput()"), shell.requests());

            flow.apply(SliderPresetEdits.create("Edited"));
            feature.acceptProjectFrame(flow.frame());

            assertTrue(templates.getText().startsWith("Before Edit="));
            assertFalse(copy.isDisabled());

            hosted().renderContext();

            assertEquals("Project changed—Generate again.", templates.getText());
            assertTrue(copy.isDisabled());
            assertEquals(List.of("revealOutput()"), shell.requests());
        });
    }

    /**
     * Generate completion paints controls and invokes revealOutput once against the fresh terminal WorkbenchContext
     * (all actions enabled, never stale anyJobActive), and re-entrant or repeated renders do not reveal again.
     */
    @Test
    void generateCompletionPaintsAndRevealsOnceAgainstFreshWorkbenchContext() throws Exception {
        Settings.Result initialized = fixture().startup();
        assertTrue(initialized.isSuccessful());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker);
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture().newSession(), jobs);
        flow.apply(SliderPresetEdits.create("Fresh Context"));

        FxTestToolkit.runOnFxThread(() -> {
            host(flow);
            Button generate = hosted().node("generateOutputButton");
            Button copy = hosted().node("copyOutputButton");
            Button exportAll = hosted().node("exportOutputButton");
            TextArea templates = hosted().node("templatesOutputText");

            AtomicBoolean revealed = new AtomicBoolean();
            AtomicBoolean generateDisabledAtReveal = new AtomicBoolean(true);
            AtomicBoolean copyDisabledAtReveal = new AtomicBoolean(true);
            AtomicBoolean exportDisabledAtReveal = new AtomicBoolean(true);
            AtomicReference<String> textAtReveal = new AtomicReference<>();
            onRevealOutput = () -> {
                revealed.set(true);
                generateDisabledAtReveal.set(generate.isDisabled());
                copyDisabledAtReveal.set(copy.isDisabled());
                exportDisabledAtReveal.set(exportAll.isDisabled());
                textAtReveal.set(templates.getText());
                hosted().renderContext();
            };

            hosted().module().dispatch(new OutputFeature.Generate());
            assertTrue(generate.isDisabled());
            assertTrue(exportAll.isDisabled());

            worker.runNext();

            assertTrue(revealed.get());
            assertFalse(generateDisabledAtReveal.get());
            assertFalse(copyDisabledAtReveal.get());
            assertFalse(exportDisabledAtReveal.get());
            assertTrue(textAtReveal.get().startsWith("Fresh Context="));
            assertEquals(List.of("revealOutput()"), shell.requests());

            hosted().renderContext();
            assertEquals(List.of("revealOutput()"), shell.requests());
        });
    }

    /**
     * Reveal tracks monotonic publishedGeneration: secondary transitions never re-reveal, rejected BoS selections
     * resync the choice control, and a second fresh Generate reveals once more.
     */
    @Test
    void revealsOncePerPublishedGenerationAndNeverOnSecondaryTransitions() throws Exception {
        Settings.Result initialized = fixture().startup();
        assertTrue(initialized.isSuccessful());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker);
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture().newSession(), jobs);
        flow.apply(SliderPresetEdits.create("Alpha"));
        flow.apply(SliderPresetEdits.create("Beta"));

        FxTestToolkit.runOnFxThread(() -> {
            host(flow);
            hosted().module().dispatch(new OutputFeature.Generate());
            worker.runNext();
            assertEquals(List.of("revealOutput()"), shell.requests());

            TabPane tabs = hosted().node("outputTabs");
            ComboBox<String> bosChoice = hosted().node("bosArtifactChoice");
            tabs.getSelectionModel().select(hosted().<Tab>node("morphsOutputTab"));
            tabs.getSelectionModel().select(hosted().<Tab>node("bosOutputTab"));
            hosted().module().dispatch(new OutputFeature.SelectBosArtifact("Beta"));
            assertEquals("Beta", bosChoice.getValue());

            // An out-of-band ComboBox drift is untouched by an idempotent context re-render, then resynced by a
            // rejected dispatch even though neither frame revision nor WorkbenchContext changed.
            bosChoice.setValue("Missing");
            assertEquals("Missing", bosChoice.getValue());
            hosted().renderContext();
            assertEquals("Missing", bosChoice.getValue());
            hosted().module().dispatch(new OutputFeature.SelectBosArtifact("Missing"));
            assertEquals("Beta", bosChoice.getValue());

            hosted().renderContext();
            omitRedundantSliders = true;
            feature.refreshGenerationSettings();
            hosted().renderContext();

            flow.apply(SliderPresetEdits.create("Gamma"));
            feature.acceptProjectFrame(flow.frame());
            hosted().renderContext();

            WorkbenchProjectFlow.Update reset = flow.request(WorkbenchProjectFlow.Intent.NEW);
            feature.acceptProjectFrame(reset.frame(), true);
            hosted().renderContext();
            assertEquals(EMPTY_TEXT, hosted().<TextArea>node("templatesOutputText").getText());
            assertEquals(List.of("revealOutput()"), shell.requests());

            hosted().module().dispatch(new OutputFeature.Generate());
            worker.runNext();
            assertEquals(List.of("revealOutput()", "revealOutput()"), shell.requests());

            hosted().renderContext();
            assertEquals(List.of("revealOutput()", "revealOutput()"), shell.requests());
        });
    }

    /**
     * Mounting an OutputDrawer over an already-populated OutputFeature seeds renderedPublishedGeneration from the
     * feature so initial render paints the output without spuriously revealing, while a later Generate reveals once.
     */
    @Test
    void mountingOverAlreadyPublishedOutputDoesNotSpuriouslyReveal() throws Exception {
        Settings.Result initialized = fixture().startup();
        assertTrue(initialized.isSuccessful());
        ManualExecutor worker = new ManualExecutor();
        JobCoordinator jobs = manualJobs(worker);
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture().newSession(), jobs);
        flow.apply(SliderPresetEdits.create("Preexisting"));
        Settings settings = fixture().environment().settings();
        OutputFeature prePopulated = new OutputFeature(flow,
                () -> Optional.of(new OutputFeature.GenerationSettings(settings.snapshot(), false)));
        prePopulated.dispatch(new OutputFeature.Generate());
        worker.runNext();
        assertEquals(1L, prePopulated.frame().publishedGeneration());

        FxTestToolkit.runOnFxThread(() -> {
            RecordingShellPort localShell = new RecordingShellPort();
            OutputDrawer.Loaded loaded = OutputDrawer.load(prePopulated, platform, localShell, new Stage());
            OutputDrawer drawer = loaded.drawer();
            WorkbenchContext idle = new WorkbenchContext(false, false, true);

            drawer.render(idle);

            TextArea templates = (TextArea) loaded.namespace().get("templatesOutputText");
            assertTrue(templates.getText().startsWith("Preexisting="));
            assertTrue(localShell.requests().isEmpty());

            drawer.dispatch(new OutputFeature.Generate());
            drawer.render(new WorkbenchContext(false, true, true));
            worker.runNext();
            drawer.render(idle);

            assertEquals(2L, prePopulated.frame().publishedGeneration());
            assertEquals(List.of("revealOutput()"), localShell.requests());
        });
    }

    /**
     * Inline Generate completion on a direct executor reveals once and invokes revealOutput outside the
     * renderingOutput guard so UI reactions triggered during reveal are not suppressed.
     */
    @Test
    void inlineGenerateRevealsOnceOutsideRenderingGuard() throws Exception {
        Settings.Result initialized = fixture().startup();
        assertTrue(initialized.isSuccessful());
        WorkbenchProjectFlow flow = new WorkbenchProjectFlow("BS2BG Preview", fixture().newSession());
        flow.apply(SliderPresetEdits.create("Inline"));

        FxTestToolkit.runOnFxThread(() -> {
            host(flow);
            TabPane tabs = hosted().node("outputTabs");
            Tab morphsTab = hosted().node("morphsOutputTab");
            onRevealOutput = () -> tabs.getSelectionModel().select(morphsTab);

            hosted().module().dispatch(new OutputFeature.Generate());

            assertEquals(List.of("revealOutput()"), shell.requests());
            assertEquals(OutputFeature.Tab.MORPHS, feature.frame().selectedTab());
            assertFalse(hosted().<Button>node("generateOutputButton").isDisabled());
            assertFalse(hosted().<Button>node("copyOutputButton").isDisabled());
            assertFalse(hosted().<Button>node("exportOutputButton").isDisabled());
        });
    }

    /**
     * Lists one node and its descendants, one indented line each: type, {@code fx:id}, Labeled text and accessible
     * name. A TabPane lists each Tab and the Tab's content.
     */
    private static List<String> outline(Node node) {
        List<String> lines = new ArrayList<>();
        outline(node, 0, lines);
        return lines;
    }

    /** Appends one node's line and its children's at the next depth. */
    private static void outline(Node node, int depth, List<String> lines) {
        StringBuilder line = new StringBuilder("  ".repeat(depth)).append(node.getClass().getSimpleName());
        if (node.getId() != null)
            line.append(" #").append(node.getId());
        if (node instanceof Labeled labeled && labeled.getText() != null)
            line.append(" text=").append(labeled.getText());
        if (node.getAccessibleText() != null)
            line.append(" name=").append(node.getAccessibleText());
        lines.add(line.toString());
        if (node instanceof TabPane tabPane) {
            for (Tab tab : tabPane.getTabs()) {
                lines.add("  ".repeat(depth + 1) + "Tab #" + tab.getId() + " text=" + tab.getText());
                outline(tab.getContent(), depth + 2, lines);
            }
        } else if (node instanceof Parent parent && !(node instanceof Control)) {
            parent.getChildrenUnmodifiable().forEach(child -> outline(child, depth + 1, lines));
        }
    }
}
