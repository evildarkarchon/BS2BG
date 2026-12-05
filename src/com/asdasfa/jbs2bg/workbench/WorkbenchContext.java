package com.asdasfa.jbs2bg.workbench;

/**
 * The one immutable cross-Area input the Workbench shell fans out to every Area and the Output drawer on each Project
 * frame and each job frame. An Area renders its own feature frame plus this context and nothing else, so a control
 * that reflects another Area's or coordinator's state (BodySlide import needs live Settings, Generate needs live
 * Settings and an idle coordinator) has exactly one writer, and its state no longer depends on which render ran last.
 *
 * @param projectMutationsBlocked whether the rendered job frame blocks Project and Settings mutations; this is the
 *                                dispatch pipeline's {@link DispatchPipeline.Gate#PROJECT_MUTATIONS} gate
 * @param anyJobActive            whether any job is running or shutdown was requested, read from the coordinator when
 *                                the context was built; source imports, Save/Reload and exports wait on it
 * @param settingsLiveAvailable   whether Settings loaded or saved successfully, so Project work may consume them
 */
public record WorkbenchContext(boolean projectMutationsBlocked, boolean anyJobActive, boolean settingsLiveAvailable) {
}
