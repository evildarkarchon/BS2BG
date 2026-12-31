package com.asdasfa.jbs2bg.workbench;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JavaFxWorkbenchPlatformTest {

    @TempDir
    Path temporaryDirectory;

    /** Save chooser selections without the canonical extension gain it before entering the Project flow. */
    @Test
    void saveChooserAppendsProjectExtensionWhenAbsent() {
        Path selected = temporaryDirectory.resolve("project");

        Optional<Path> path = JavaFxWorkbenchPlatform.projectChooserPath(selected.toFile(), true);

        assertEquals(Optional.of(temporaryDirectory.resolve("project.jbs2bg")), path);
    }

    /** Save chooser selections retain an existing canonical extension regardless of its case. */
    @Test
    void saveChooserPreservesCaseInsensitiveProjectExtension() {
        Path selected = temporaryDirectory.resolve("project.JBS2BG");

        Optional<Path> path = JavaFxWorkbenchPlatform.projectChooserPath(selected.toFile(), true);

        assertEquals(Optional.of(selected), path);
    }

    /** Open chooser selections remain exact because extension completion belongs only to Save As. */
    @Test
    void openChooserDoesNotAppendProjectExtension() {
        Path selected = temporaryDirectory.resolve("extensionless-project");

        Optional<Path> path = JavaFxWorkbenchPlatform.projectChooserPath(selected.toFile(), false);

        assertEquals(Optional.of(selected), path);
    }

    /** A dismissed native chooser returns an empty path selection for both Save and Open modes. */
    @Test
    void cancelledChooserRemainsCancelled() {
        assertEquals(Optional.empty(), JavaFxWorkbenchPlatform.projectChooserPath(null, true));
        assertEquals(Optional.empty(), JavaFxWorkbenchPlatform.projectChooserPath(null, false));
    }
}
