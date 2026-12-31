package com.asdasfa.jbs2bg.workbench;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import javafx.stage.FileChooser;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.stage.DirectoryChooser;
import javafx.stage.Stage;

/**
 * JavaFX implementation of Workbench file choosers, confirmations, and final window closure.
 */
final class JavaFxWorkbenchPlatform implements WorkbenchPlatform {

    /** Copies exact accepted Output text without consulting any preview control. */
    @Override
    public boolean copyOutputText(String text) {
        ClipboardContent content = new ClipboardContent();
        content.putString(Objects.requireNonNull(text, "text"));
        return Clipboard.getSystemClipboard().setContent(content);
    }

    /** Shows the complete-batch Output directory chooser. */
    @Override
    public Optional<Path> chooseOutputDirectory(Stage owner) {
        DirectoryChooser chooser = new DirectoryChooser();
        chooser.setTitle("Export Accepted Output");
        File selected = chooser.showDialog(Objects.requireNonNull(owner, "owner"));
        return selected == null ? Optional.empty() : Optional.of(selected.toPath());
    }

    /** Shows the selected-BoS save chooser with the accepted mapping as its initial filename. */
    @Override
    public Optional<Path> chooseOutputFile(String suggestedFileName, Stage owner) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle("Export Selected BoS JSON");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("JSON files (*.json)", "*.json"));
        chooser.setInitialFileName(Objects.requireNonNull(suggestedFileName, "suggestedFileName"));
        File selected = chooser.showSaveDialog(Objects.requireNonNull(owner, "owner"));
        return selected == null ? Optional.empty() : Optional.of(selected.toPath());
    }

    /** Shows the ordered multi-source NPC Database text chooser. */
    @Override
    public Optional<List<Path>> chooseNpcSources(Stage owner) {
        return chooseMultipleFiles(owner, "Import NPC Database Sources", "NPC Database text (*.txt)", "*.txt");
    }

    /** Shows the native Open Project chooser. */
    @Override
    public Optional<Path> chooseOpenProject(Stage owner) {
        return chooseProject(Objects.requireNonNull(owner, "owner"), false);
    }

    /** Shows the native Save Project chooser and completes the canonical extension when absent. */
    @Override
    public Optional<Path> chooseSaveProject(Stage owner) {
        return chooseProject(Objects.requireNonNull(owner, "owner"), true);
    }

    /** Shows the ordered multi-source BodySlide Slider Preset XML chooser. */
    @Override
    public Optional<List<Path>> chooseBodySlideSources(Stage owner) {
        return chooseMultipleFiles(owner, "Import BodySlide Presets", "BodySlide Presets (*.xml)", "*.xml");
    }

    /**
     * Translates a native Project chooser result while completing Save As filenames with the canonical extension.
     *
     * @param selected selected native file, or null when the chooser was dismissed
     * @param save     whether the result came from the Save As chooser
     * @return empty on dismissal, the exact Open path, or a normalized absolute Save As path with the canonical
     * extension
     */
    static Optional<Path> projectChooserPath(File selected, boolean save) {
        if (selected == null)
            return Optional.empty();
        Path selectedPath = selected.toPath();
        return Optional.of(save ? WorkbenchProjectFlow.projectPath(selectedPath) : selectedPath);
    }

    /**
     * Shows a multi-file chooser with one extension filter and maps a dismissed or empty selection to empty.
     */
    private static Optional<List<Path>> chooseMultipleFiles(Stage owner, String title, String filterDescription,
            String filterExtension) {
        Stage requiredOwner = Objects.requireNonNull(owner, "owner");
        FileChooser chooser = new FileChooser();
        chooser.setTitle(title);
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(filterDescription, filterExtension));
        List<File> selected = chooser.showOpenMultipleDialog(requiredOwner);
        return selected == null || selected.isEmpty() ? Optional.empty()
                : Optional.of(selected.stream().map(File::toPath).toList());
    }

    /**
     * Shows the native Open or Save Project chooser and translates its selected file according to the chooser mode.
     */
    private static Optional<Path> chooseProject(Stage owner, boolean save) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(save ? "Save BS2BG Project" : "Open BS2BG Project");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("BS2BG Project (*.jbs2bg)", "*.jbs2bg"));
        File selected = save ? chooser.showSaveDialog(owner) : chooser.showOpenDialog(owner);
        return projectChooserPath(selected, save);
    }

    /**
     * Shows a typed failure dialog only after durable feedback state has published it.
     */
    @Override
    public WorkbenchFeedback.DialogAction completeFailure(WorkbenchFeedback.DialogSpec spec, Stage owner) {
        if (Objects.requireNonNull(spec, "spec").kind() != WorkbenchFeedback.DialogKind.FAILURE)
            throw new IllegalArgumentException("Only failure dialogs use the failure platform seam");
        return JavaFxWorkbenchDialogs.show(spec, Objects.requireNonNull(owner, "owner"));
    }

    /**
     * Shows a destructive confirmation across Project, Settings, and Areas through the owned application-modal
     * renderer.
     */
    @Override
    public WorkbenchFeedback.DialogAction completeConfirmation(WorkbenchFeedback.DialogSpec spec, Stage owner) {
        if (Objects.requireNonNull(spec, "spec").kind()
                != WorkbenchFeedback.DialogKind.DESTRUCTIVE_CONFIRMATION)
            throw new IllegalArgumentException("Only destructive confirmations use this platform seam");
        return JavaFxWorkbenchDialogs.show(spec, Objects.requireNonNull(owner, "owner"));
    }

    /**
     * Closes the JavaFX Stage after the Project flow has already entered its terminal state.
     */
    @Override
    public void closeWindow(Stage owner) {
        Objects.requireNonNull(owner, "owner").close();
    }
}
