package com.asdasfa.jbs2bg.workbench;

import java.util.Objects;
import java.util.Optional;

/**
 * Pure mapping between Project confirmation effects and the typed confirmation dialogs that complete them. The shell's
 * Project effect loop uses {@link #spec(WorkbenchProjectFlow.EffectKind)} to route confirmations through
 * {@link DispatchPipeline#confirm(WorkbenchFeedback.DialogSpec)} and
 * {@link #response(WorkbenchProjectFlow.EffectKind, WorkbenchFeedback.DialogAction)} to translate the chosen dialog
 * action once into a {@link WorkbenchProjectFlow.Response}.
 */
final class ProjectEffectDialogs {

    private ProjectEffectDialogs() {
    }

    /**
     * Returns the typed dialog contract for one Project confirmation effect.
     *
     * @param kind Project platform-effect kind
     * @return typed destructive confirmation request, or empty for chooser/final-window effects
     * @throws NullPointerException when kind is null
     */
    static Optional<WorkbenchFeedback.DialogSpec> spec(WorkbenchProjectFlow.EffectKind kind) {
        return switch (Objects.requireNonNull(kind, "kind")) {
            case CONFIRM_NEW -> Optional.of(WorkbenchFeedback.DialogSpec.destructiveConfirmation(
                    "Create a new Project?", "The current Project has unsaved changes."));
            case CONFIRM_OPEN -> Optional.of(WorkbenchFeedback.DialogSpec.destructiveConfirmation(
                    "Open another Project?", "The current Project has unsaved changes."));
            case CONFIRM_CLOSE -> Optional.of(WorkbenchFeedback.DialogSpec.unsavedClose(
                    "Save changes before closing?", "Closing now would discard unsaved Project changes."));
            case CHOOSE_BODYSLIDE_SOURCES, CHOOSE_OPEN_PATH, CHOOSE_SAVE_PATH, CLOSE_WINDOW -> Optional.empty();
        };
    }

    /**
     * Translates one chosen confirmation dialog action into the corresponding Project-flow response, enforcing the
     * exact action contract of {@link #spec(WorkbenchProjectFlow.EffectKind)}.
     *
     * @param kind   Project confirmation effect kind
     * @param action dialog action returned by the confirmation modal
     * @return ordinary Project-flow confirmation response
     * @throws NullPointerException     when {@code kind} or {@code action} is null
     * @throws IllegalArgumentException when {@code kind} is not a confirmation effect or {@code action} is not
     *                                  offered by {@code kind}
     */
    static WorkbenchProjectFlow.Response response(WorkbenchProjectFlow.EffectKind kind,
                                                  WorkbenchFeedback.DialogAction action) {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(action, "action");
        return switch (kind) {
            case CONFIRM_NEW, CONFIRM_OPEN -> switch (action) {
                case DISCARD -> WorkbenchProjectFlow.Response.discard();
                case CANCEL -> WorkbenchProjectFlow.Response.cancelled();
                case SAVE, CLOSE, COPY_DETAILS, RETRY, REMOVE, CLEAR -> throw new IllegalArgumentException(
                        action + " is not a valid confirmation action for " + kind);
            };
            case CONFIRM_CLOSE -> switch (action) {
                case SAVE -> WorkbenchProjectFlow.Response.save();
                case DISCARD -> WorkbenchProjectFlow.Response.discard();
                case CANCEL -> WorkbenchProjectFlow.Response.cancelled();
                case CLOSE, COPY_DETAILS, RETRY, REMOVE, CLEAR -> throw new IllegalArgumentException(
                        action + " is not a valid confirmation action for " + kind);
            };
            case CHOOSE_OPEN_PATH, CHOOSE_SAVE_PATH, CHOOSE_BODYSLIDE_SOURCES, CLOSE_WINDOW ->
                    throw new IllegalArgumentException(kind + " is not a Project confirmation effect");
        };
    }
}
