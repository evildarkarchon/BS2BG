package com.asdasfa.jbs2bg.workbench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.asdasfa.jbs2bg.testing.JavaFxFreeTypeGraph;

/**
 * Verifies the pure mapping the shell's Project effect loop uses to open its confirmation dialogs and translate their
 * chosen dialog actions into Project-flow responses, without a JavaFX platform.
 */
class ProjectEffectDialogsTest {

    /** Each Project confirmation has its own dialog wording; choosers and the final close open no dialog. */
    @Test
    void confirmationEffectsOpenTheirDialogAndChoosersOpenNone() {
        WorkbenchFeedback.DialogSpec newProject = ProjectEffectDialogs.spec(
                WorkbenchProjectFlow.EffectKind.CONFIRM_NEW).orElseThrow();
        WorkbenchFeedback.DialogSpec openProject = ProjectEffectDialogs.spec(
                WorkbenchProjectFlow.EffectKind.CONFIRM_OPEN).orElseThrow();
        WorkbenchFeedback.DialogSpec closeProject = ProjectEffectDialogs.spec(
                WorkbenchProjectFlow.EffectKind.CONFIRM_CLOSE).orElseThrow();

        assertEquals("Create a new Project?", newProject.title());
        assertEquals(List.of(WorkbenchFeedback.DialogAction.DISCARD, WorkbenchFeedback.DialogAction.CANCEL),
                newProject.actions());
        assertEquals("Open another Project?", openProject.title());
        assertEquals("The current Project has unsaved changes.", openProject.message());
        assertEquals("Save changes before closing?", closeProject.title());
        assertEquals(List.of(WorkbenchFeedback.DialogAction.SAVE, WorkbenchFeedback.DialogAction.DISCARD,
                WorkbenchFeedback.DialogAction.CANCEL), closeProject.actions());
        for (WorkbenchProjectFlow.EffectKind kind : List.of(WorkbenchProjectFlow.EffectKind.CHOOSE_BODYSLIDE_SOURCES,
                WorkbenchProjectFlow.EffectKind.CHOOSE_OPEN_PATH, WorkbenchProjectFlow.EffectKind.CHOOSE_SAVE_PATH,
                WorkbenchProjectFlow.EffectKind.CLOSE_WINDOW))
            assertTrue(ProjectEffectDialogs.spec(kind).isEmpty(), kind.name());
    }

    /** New and Open confirmations accept only Discard and Cancel, rejecting Save and every non-confirmation action. */
    @Test
    void newAndOpenConfirmationsTranslateOnlyDiscardAndCancel() {
        for (WorkbenchProjectFlow.EffectKind kind : List.of(
                WorkbenchProjectFlow.EffectKind.CONFIRM_NEW, WorkbenchProjectFlow.EffectKind.CONFIRM_OPEN)) {
            assertEquals(WorkbenchProjectFlow.Response.discard(),
                    ProjectEffectDialogs.response(kind, WorkbenchFeedback.DialogAction.DISCARD));
            assertEquals(WorkbenchProjectFlow.Response.cancelled(),
                    ProjectEffectDialogs.response(kind, WorkbenchFeedback.DialogAction.CANCEL));
            for (WorkbenchFeedback.DialogAction rejected : List.of(
                    WorkbenchFeedback.DialogAction.SAVE,
                    WorkbenchFeedback.DialogAction.CLOSE,
                    WorkbenchFeedback.DialogAction.COPY_DETAILS,
                    WorkbenchFeedback.DialogAction.RETRY,
                    WorkbenchFeedback.DialogAction.REMOVE,
                    WorkbenchFeedback.DialogAction.CLEAR))
                assertThrows(IllegalArgumentException.class,
                        () -> ProjectEffectDialogs.response(kind, rejected),
                        kind + " should reject " + rejected);
        }
    }

    /** Close confirmation accepts Save, Discard, and Cancel, rejecting every non-close dialog action. */
    @Test
    void closeConfirmationTranslatesOnlySaveDiscardAndCancel() {
        WorkbenchProjectFlow.EffectKind close = WorkbenchProjectFlow.EffectKind.CONFIRM_CLOSE;
        assertEquals(WorkbenchProjectFlow.Response.save(),
                ProjectEffectDialogs.response(close, WorkbenchFeedback.DialogAction.SAVE));
        assertEquals(WorkbenchProjectFlow.Response.discard(),
                ProjectEffectDialogs.response(close, WorkbenchFeedback.DialogAction.DISCARD));
        assertEquals(WorkbenchProjectFlow.Response.cancelled(),
                ProjectEffectDialogs.response(close, WorkbenchFeedback.DialogAction.CANCEL));
        for (WorkbenchFeedback.DialogAction rejected : List.of(
                WorkbenchFeedback.DialogAction.CLOSE,
                WorkbenchFeedback.DialogAction.COPY_DETAILS,
                WorkbenchFeedback.DialogAction.RETRY,
                WorkbenchFeedback.DialogAction.REMOVE,
                WorkbenchFeedback.DialogAction.CLEAR))
            assertThrows(IllegalArgumentException.class,
                    () -> ProjectEffectDialogs.response(close, rejected),
                    "CONFIRM_CLOSE should reject " + rejected);
    }

    /** Chooser and close-window effects have no confirmation dialog and reject every dialog action; nulls throw NPE. */
    @Test
    void nonConfirmationEffectsAndNullArgumentsAreRejected() {
        for (WorkbenchProjectFlow.EffectKind kind : List.of(
                WorkbenchProjectFlow.EffectKind.CHOOSE_OPEN_PATH,
                WorkbenchProjectFlow.EffectKind.CHOOSE_SAVE_PATH,
                WorkbenchProjectFlow.EffectKind.CHOOSE_BODYSLIDE_SOURCES,
                WorkbenchProjectFlow.EffectKind.CLOSE_WINDOW)) {
            for (WorkbenchFeedback.DialogAction action : WorkbenchFeedback.DialogAction.values())
                assertThrows(IllegalArgumentException.class,
                        () -> ProjectEffectDialogs.response(kind, action),
                        kind + " should reject " + action);
        }
        assertThrows(NullPointerException.class,
                () -> ProjectEffectDialogs.response(null, WorkbenchFeedback.DialogAction.CANCEL));
        assertThrows(NullPointerException.class,
                () -> ProjectEffectDialogs.response(WorkbenchProjectFlow.EffectKind.CONFIRM_NEW, null));
        assertThrows(NullPointerException.class,
                () -> ProjectEffectDialogs.response(WorkbenchProjectFlow.EffectKind.CHOOSE_OPEN_PATH, null));
    }

    /** The Project effect loop's dialog mapping is pure code with no JavaFX type behind it. */
    @Test
    void dialogMappingReachesNoJavaFxType() {
        JavaFxFreeTypeGraph.assertJavaFxFree(ProjectEffectDialogs.class);
    }
}
