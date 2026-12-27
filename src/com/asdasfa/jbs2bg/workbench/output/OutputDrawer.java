package com.asdasfa.jbs2bg.workbench.output;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.asdasfa.jbs2bg.workbench.AreaLoader;
import com.asdasfa.jbs2bg.workbench.ShellPort;
import com.asdasfa.jbs2bg.workbench.UiaListHelper;
import com.asdasfa.jbs2bg.workbench.WorkbenchContext;
import com.asdasfa.jbs2bg.workbench.WorkbenchFeedback;
import com.asdasfa.jbs2bg.workbench.WorkbenchNavigation;
import com.asdasfa.jbs2bg.workbench.WorkbenchPlatform;

import javafx.fxml.FXML;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.Slider;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextArea;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

/**
 * The Output drawer: the generated Output tabs, Copy and the two exports, the drawer height, and the Generate button
 * the shell places in the Area header. It is not an Area, matching the {@code Area} enum: the shell shows it over
 * whichever Area is active. It dispatches its controls directly to {@link OutputFeature}, pulls committed immutable
 * frames on {@link #render(WorkbenchContext)} and direct dispatches, realizes synchronous clipboard and chooser
 * effects on the {@link WorkbenchPlatform}, and asks the shell, through the {@link ShellPort}, for feedback and the
 * automatic reveal whenever {@link OutputFeature.Frame#publishedGeneration()} advances.
 * <p>
 * The shell drives it through its small interface, {@link #render(WorkbenchContext)}, {@link #focusNode} and
 * {@link #reveal(boolean)}, plus the typed calls the shell makes (its Output shortcuts and content-height fit).
 * Loaded from {@code output-drawer.fxml} by {@link #load}; every method runs on the JavaFX Application Thread.
 */
public final class OutputDrawer {
    private final OutputFeature feature;
    private final WorkbenchPlatform platform;
    private final ShellPort shell;
    private final Stage owner;
    @FXML
    private OutputDrawerParts parts;
    @FXML
    private Button generateOutputButton;
    @FXML
    private VBox outputDrawer;
    @FXML
    private Slider outputDrawerHeight;
    @FXML
    private Label outputFocusTarget;
    @FXML
    private TabPane outputTabs;
    @FXML
    private Tab templatesOutputTab;
    @FXML
    private Tab morphsOutputTab;
    @FXML
    private Tab bosOutputTab;
    @FXML
    private TextArea templatesOutputText;
    @FXML
    private TextArea morphsOutputText;
    @FXML
    private ComboBox<String> bosArtifactChoice;
    @FXML
    private TextArea bosOutputText;
    @FXML
    private Button copyOutputButton;
    @FXML
    private Button exportOutputButton;
    @FXML
    private Button exportSelectedBosButton;
    // The latest context the shell rendered; direct-dispatch renders read cross-Area inputs only from here.
    private WorkbenchContext context;
    private long renderedRevision;
    private WorkbenchContext renderedContext;
    private long renderedPublishedGeneration;
    private boolean renderingOutput;

    /**
     * One loaded Output drawer.
     *
     * @param drawer    the drawer controller, with every {@code @FXML} field injected
     * @param namespace the drawer FXML's read-only {@code fx:id} namespace
     */
    public record Loaded(OutputDrawer drawer, Map<String, Object> namespace) {
        /** Requires both values. */
        public Loaded {
            Objects.requireNonNull(drawer, "drawer");
            Objects.requireNonNull(namespace, "namespace");
        }
    }

    /**
     * Creates the controller FXMLLoader injects; use {@link #load} rather than calling this directly.
     *
     * @param feature  the Output feature, built by the shell's composition root with its generation-settings supplier
     * @param platform the platform adapter for the clipboard and the export choosers
     * @param shell    the shell port for feedback and the automatic reveal
     * @param owner    the Workbench window that owns the export choosers
     * @throws NullPointerException when an argument is null
     */
    public OutputDrawer(OutputFeature feature, WorkbenchPlatform platform, ShellPort shell, Stage owner) {
        this.feature = Objects.requireNonNull(feature, "feature");
        this.platform = Objects.requireNonNull(platform, "platform");
        this.shell = Objects.requireNonNull(shell, "shell");
        this.owner = Objects.requireNonNull(owner, "owner");
        // Seed from the feature so mounting over already-published output never triggers a spurious revealOutput().
        this.renderedPublishedGeneration = this.feature.frame().publishedGeneration();
    }

    /**
     * Loads {@code output-drawer.fxml} with a controller constructor-injected with these collaborators. The drawer
     * renders nothing until the shell's first {@link #render(WorkbenchContext)}.
     *
     * @param feature  the Output feature
     * @param platform the platform adapter
     * @param shell    the shell port
     * @param owner    the Workbench window
     * @return the loaded drawer and its FXML namespace
     * @throws IllegalStateException when the FXML breaks the drawer's root contract
     */
    public static Loaded load(OutputFeature feature, WorkbenchPlatform platform, ShellPort shell, Stage owner) {
        AreaLoader.Graph<OutputDrawer, OutputDrawerParts> graph = AreaLoader.loadGraph(OutputDrawer.class,
                "output-drawer.fxml", () -> new OutputDrawer(feature, platform, shell, owner),
                OutputDrawerParts.class);
        if (graph.controller().parts() != graph.root())
            throw new IllegalStateException("OutputDrawer.parts() must return its FXML root");
        return new Loaded(graph.controller(), graph.namespace());
    }

    /**
     * Connects Generate, Output tabs, and BoS identity selection to the JavaFX-independent Output feature and maps
     * the height Slider to the drawer. FXMLLoader calls this once every control is injected.
     */
    @FXML
    private void initialize() {
        generateOutputButton.setOnAction(event -> dispatch(new OutputFeature.Generate()));
        copyOutputButton.setOnAction(event -> dispatch(new OutputFeature.Copy()));
        exportOutputButton.setOnAction(event -> dispatch(new OutputFeature.Export()));
        exportSelectedBosButton.setOnAction(event -> dispatch(new OutputFeature.ExportSelected()));
        outputTabs.getSelectionModel().selectedItemProperty().addListener((observable, previous, selected) -> {
            if (renderingOutput || selected == null)
                return;
            OutputFeature.Tab tab;
            if (selected == templatesOutputTab)
                tab = OutputFeature.Tab.TEMPLATES;
            else if (selected == morphsOutputTab)
                tab = OutputFeature.Tab.MORPHS;
            else if (selected == bosOutputTab)
                tab = OutputFeature.Tab.BOS_JSON;
            else
                return;
            dispatch(new OutputFeature.SelectTab(tab));
        });
        bosArtifactChoice.setOnAction(event -> {
            if (!renderingOutput && bosArtifactChoice.getValue() != null)
                dispatch(new OutputFeature.SelectBosArtifact(bosArtifactChoice.getValue()));
        });
        outputDrawerHeight.valueProperty().addListener((observable, oldValue, newValue) ->
                applyDrawerHeight(newValue.doubleValue()));
        applyDrawerHeight(outputDrawerHeight.getValue());
    }

    /** @return the holder FXMLLoader built from this drawer's FXML root */
    public OutputDrawerParts parts() {
        return parts;
    }

    /**
     * Keeps the shell's context and pulls the feature's current frame against it, painting only when the frame
     * revision or the Output-relevant context inputs ({@code anyJobActive}, {@code settingsLiveAvailable}) changed and
     * revealing once whenever {@code publishedGeneration} advances. The shell calls this on every Project frame, job
     * frame, and Settings refresh, as it does for the Areas.
     *
     * @param context the context the shell just built
     */
    public void render(WorkbenchContext context) {
        this.context = Objects.requireNonNull(context, "context");
        renderIfNeeded(feature.frame(), false);
    }

    /**
     * Resolves the Output landmark to the drawer's focus target.
     *
     * @param landmark the landmark to resolve
     * @return the Output focus target for {@code OUTPUT}, otherwise null
     */
    public Node focusNode(WorkbenchNavigation.Landmark landmark) {
        return switch (landmark) {
            case OUTPUT -> outputFocusTarget;
            case RAIL, PRIMARY_LAUNCHER, PRIMARY_CONTENT, NPC_DATABASE_LAUNCHER, EDITOR, INSPECTOR_LAUNCHER,
                 INSPECTOR, OUTPUT_LAUNCHER, ACTIVITY, STATUS -> null;
        };
    }

    /**
     * Shows or hides the drawer as the shell's navigation frame says; a shown drawer is raised above the Area surface
     * it overlays, and a hidden one leaves the content stack's layout.
     *
     * @param shown whether the navigation frame shows the drawer
     */
    public void reveal(boolean shown) {
        outputDrawer.setManaged(shown);
        outputDrawer.setVisible(shown);
        if (shown)
            outputDrawer.toFront();
    }

    /**
     * Dispatches one Output task directly to {@link OutputFeature}, renders any changed or rejected state, and
     * realizes any synchronous clipboard or chooser effect. The shell's Ctrl+G and Ctrl+E shortcuts call this too.
     *
     * @param intent the Output task
     */
    public void dispatch(OutputFeature.Intent intent) {
        OutputFeature.Update update = feature.dispatch(Objects.requireNonNull(intent, "intent"));
        renderIfNeeded(update.frame(), !update.accepted());
        update.effect().ifPresent(this::applyEffect);
    }

    /**
     * Keeps the drawer proportional at small client heights while retaining its accepted keyboard resize range. The
     * shell calls this whenever its content stack changes height.
     *
     * @param contentHeight the height of the Workbench content the drawer overlays; a non-positive one is ignored
     */
    public void fitContentHeight(double contentHeight) {
        if (contentHeight <= 0.0)
            return;
        double maximum = Math.max(outputDrawerHeight.getMin(), contentHeight * 0.65);
        outputDrawerHeight.setMax(maximum);
        if (outputDrawerHeight.getValue() > maximum)
            outputDrawerHeight.setValue(maximum);
    }

    /** Realizes one synchronous Output platform effect without reading preview-control state. */
    private void applyEffect(OutputFeature.Effect effect) {
        switch (Objects.requireNonNull(effect, "effect")) {
            case OutputFeature.CopyToClipboard copy -> publishCopyOutcome(copy,
                    platform.copyOutputText(copy.text()));
            case OutputFeature.ChooseExportDirectory chooser -> {
                OutputFeature.Update completed = feature.completeExport(chooser.token(),
                        platform.chooseOutputDirectory(owner));
                renderIfNeeded(completed.frame(), !completed.accepted());
            }
            case OutputFeature.ChooseExportFile chooser -> {
                OutputFeature.Update completed = feature.completeSelectedExport(chooser.token(),
                        platform.chooseOutputFile(chooser.suggestedFileName(), owner));
                renderIfNeeded(completed.frame(), !completed.accepted());
            }
        }
    }

    /** Publishes non-modal copy success or failure through the Workbench InfoBar and durable Activity path. */
    private void publishCopyOutcome(OutputFeature.CopyToClipboard copy, boolean copied) {
        WorkbenchFeedback.Notification notification = copied
                ? new WorkbenchFeedback.Notification("Copy Output", WorkbenchFeedback.Severity.SUCCESS,
                copy.artifactName() + " copied to the clipboard.", WorkbenchFeedback.Disposition.COMPLETED)
                : new WorkbenchFeedback.Notification("Copy Output", WorkbenchFeedback.Severity.FAILURE,
                copy.artifactName() + " could not be copied to the clipboard.",
                WorkbenchFeedback.Disposition.FAILED);
        shell.publishFeedback(feedback -> feedback.publish(notification));
    }

    /**
     * Paints controls once per distinct {@code (revision, anyJobActive, settingsLiveAvailable)} state (or on forced
     * resync after a rejected dispatch), then reveals the drawer outside {@link #renderingOutput} whenever
     * {@code publishedGeneration} advances.
     */
    private void renderIfNeeded(OutputFeature.Frame frame, boolean force) {
        if (force || frame.revision() != renderedRevision || !sameRenderedContext(context)) {
            paint(frame);
            renderedRevision = frame.revision();
            renderedContext = context;
        }
        if (frame.publishedGeneration() > renderedPublishedGeneration) {
            renderedPublishedGeneration = frame.publishedGeneration();
            shell.revealOutput();
        }
    }

    /** @return whether the last painted context matches every WorkbenchContext input OutputDrawer renders */
    private boolean sameRenderedContext(WorkbenchContext current) {
        return renderedContext != null
                && renderedContext.anyJobActive() == current.anyJobActive()
                && renderedContext.settingsLiveAvailable() == current.settingsLiveAvailable();
    }

    /**
     * Renders accepted generated bytes and feature-owned tab/BoS identity without listener command loops. This is the
     * only writer of Generate, whose job and live-Settings prerequisites come from the shell's context.
     */
    private void paint(OutputFeature.Frame frame) {
        renderingOutput = true;
        try {
            String emptyText = frame.displayedText();
            frame.generatedOutput().ifPresentOrElse(output -> {
                templatesOutputText.setText(output.getTemplatesText());
                morphsOutputText.setText(output.getMorphsText());
                UiaListHelper.setAllIfChanged(bosArtifactChoice.getItems(), frame.bosArtifactNames());
                bosArtifactChoice.setValue(frame.selectedBosArtifact().orElse(null));
                bosOutputText.setText(frame.selectedBosText());
            }, () -> {
                templatesOutputText.setText(emptyText);
                morphsOutputText.setText(emptyText);
                UiaListHelper.setAllIfChanged(bosArtifactChoice.getItems(), List.of());
                bosArtifactChoice.setValue(null);
                bosOutputText.setText(emptyText);
            });
            outputTabs.getSelectionModel().select(switch (frame.selectedTab()) {
                case TEMPLATES -> templatesOutputTab;
                case MORPHS -> morphsOutputTab;
                case BOS_JSON -> bosOutputTab;
            });
            bosArtifactChoice.setDisable(frame.bosArtifactNames().isEmpty());
            boolean accepted = frame.freshness() == OutputFeature.Freshness.FRESH;
            boolean jobBlocked = context.anyJobActive();
            generateOutputButton.setDisable(jobBlocked || !context.settingsLiveAvailable());
            copyOutputButton.setDisable(!accepted || frame.displayedArtifact().isEmpty());
            exportOutputButton.setDisable(!accepted || jobBlocked);
            exportSelectedBosButton.setDisable(!accepted || jobBlocked
                    || frame.selectedTab() != OutputFeature.Tab.BOS_JSON || frame.displayedArtifact().isEmpty());
            String freshness = switch (frame.freshness()) {
                case EMPTY -> "No generated Output is available.";
                case FRESH -> "Generated Output matches the current Project and Settings.";
                case INVALIDATED -> "Project changed—Generate again.";
            };
            outputTabs.setAccessibleHelp(freshness);
        } finally {
            renderingOutput = false;
        }
    }

    /** Pins the bottom-aligned resizable VBox to the user-selected drawer height. */
    private void applyDrawerHeight(double height) {
        outputDrawer.setPrefHeight(height);
        outputDrawer.setMaxHeight(height);
    }
}
