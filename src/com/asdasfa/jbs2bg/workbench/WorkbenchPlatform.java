package com.asdasfa.jbs2bg.workbench;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import javafx.stage.Stage;

/**
 * Platform seam for native file choosers, clipboard export, modal confirmation and failure dialogs, and final window
 * closure. It is public because the shell constructor-injects it into modules in the feature subpackages.
 */
public interface WorkbenchPlatform {

    /**
     * Copies accepted Output text through the native clipboard boundary.
     *
     * @param text exact accepted artifact text
     * @return whether the platform accepted the clipboard content
     */
    default boolean copyOutputText(String text) {
        return false;
    }

    /**
     * Chooses one existing Project file to open.
     *
     * @param owner owning application window
     * @return selected Project file, or empty when dismissed
     */
    default Optional<Path> chooseOpenProject(Stage owner) {
        return Optional.empty();
    }

    /**
     * Chooses one destination file for Save or Save As of a Project.
     *
     * @param owner owning application window
     * @return selected Project destination with canonical extension completion, or empty when dismissed
     */
    default Optional<Path> chooseSaveProject(Stage owner) {
        return Optional.empty();
    }

    /**
     * Chooses ordered BodySlide Slider Preset XML files to import into the active Project.
     *
     * @param owner owning application window
     * @return selected files in chooser order, or empty when dismissed
     */
    default Optional<List<Path>> chooseBodySlideSources(Stage owner) {
        return Optional.empty();
    }

    /**
     * Chooses one existing directory for complete-batch Output export.
     *
     * @param owner owning application window
     * @return selected directory, or empty when cancelled
     */
    default Optional<Path> chooseOutputDirectory(Stage owner) {
        return Optional.empty();
    }

    /**
     * Chooses one file for selected-BoS export.
     *
     * @param suggestedFileName canonical accepted artifact filename
     * @param owner             owning application window
     * @return selected file, or empty when cancelled
     */
    default Optional<Path> chooseOutputFile(String suggestedFileName, Stage owner) {
        return Optional.empty();
    }

    /**
     * Chooses ordered text files to import into the session-scoped NPC Database.
     *
     * @param owner owning application window
     * @return selected files in chooser order, or empty when dismissed
     */
    default Optional<List<Path>> chooseNpcSources(Stage owner) {
        return Optional.empty();
    }

    /**
     * Completes one typed job-failure dialog that may offer Retry.
     *
     * @param spec  failure-only dialog specification
     * @param owner owning application window
     * @return selected failure action
     */
    default WorkbenchFeedback.DialogAction completeFailure(WorkbenchFeedback.DialogSpec spec, Stage owner) {
        return WorkbenchFeedback.DialogAction.CLOSE;
    }

    /**
     * Completes one typed destructive confirmation across Project, Settings, and Areas after durable pending-dialog
     * state is published.
     *
     * @param spec  destructive confirmation specification
     * @param owner owning application window
     * @return selected SAVE, DISCARD, REMOVE, CLEAR, or CANCEL action
     */
    default WorkbenchFeedback.DialogAction completeConfirmation(WorkbenchFeedback.DialogSpec spec, Stage owner) {
        return WorkbenchFeedback.DialogAction.CANCEL;
    }

    /**
     * Realizes the final at-most-once close-window effect.
     *
     * @param owner application window to close
     */
    void closeWindow(Stage owner);
}
