package com.asdasfa.jbs2bg.project;

/**
 * Closed sealed hierarchy of immutable, explicit Project mutation requests.
 * Callers construct requests through the public {@code *Edits} factories;
 * {@link ProjectSession#apply(ProjectEdit)} interprets the closed request
 * families exhaustively and requests never execute caller-supplied mutation
 * behavior.
 */
public sealed interface ProjectEdit permits SliderPresetEdits.SliderPresetEdit,
        CustomMorphTargetEdits.CustomMorphTargetEdit,
        NpcMorphAssignmentEdits.NpcMorphAssignmentEdit {
}
