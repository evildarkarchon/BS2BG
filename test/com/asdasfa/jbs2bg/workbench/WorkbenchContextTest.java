package com.asdasfa.jbs2bg.workbench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.asdasfa.jbs2bg.testing.JavaFxFreeTypeGraph;

/**
 * Verifies the immutable cross-Area input the shell fans out to every Area and the Output drawer on each Project frame
 * and each job frame, without a JavaFX platform.
 */
class WorkbenchContextTest {

    /** The narrowed context retains strictly the three cross-Area availability booleans. */
    @Test
    void contextRetainsItsThreeCrossAreaFlags() {
        WorkbenchContext blocked = new WorkbenchContext(true, true, false);
        assertTrue(blocked.projectMutationsBlocked());
        assertTrue(blocked.anyJobActive());
        assertFalse(blocked.settingsLiveAvailable());

        WorkbenchContext ready = new WorkbenchContext(false, false, true);
        assertFalse(ready.projectMutationsBlocked());
        assertFalse(ready.anyJobActive());
        assertTrue(ready.settingsLiveAvailable());
        assertEquals(new WorkbenchContext(false, false, true), ready);
    }

    /** The Area-facing context is pure data with no JavaFX type behind it. */
    @Test
    void contextReachesNoJavaFxType() {
        JavaFxFreeTypeGraph.assertJavaFxFree(WorkbenchContext.class);
    }
}
