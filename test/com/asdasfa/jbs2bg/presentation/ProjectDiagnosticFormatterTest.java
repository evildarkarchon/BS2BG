package com.asdasfa.jbs2bg.presentation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

import org.junit.jupiter.api.Test;

import com.asdasfa.jbs2bg.project.DiagnosticSeverity;
import com.asdasfa.jbs2bg.project.ProjectDiagnostic;
import com.asdasfa.jbs2bg.project.SourceLocation;

/**
 * Verifies JavaFX-free formatting of structured Project diagnostics and source coordinates.
 */
class ProjectDiagnosticFormatterTest {

    /**
     * Rejects both a null diagnostic list and any list containing a null element.
     */
    @Test
    void nullListAndNullElementThrowNullPointerException() {
        ProjectDiagnostic valid = new ProjectDiagnostic("PROJECT_READY", DiagnosticSeverity.INFO,
                new SourceLocation(Optional.empty(), Optional.empty(), OptionalInt.empty(), OptionalInt.empty()),
                "Project loaded.");

        assertThrows(NullPointerException.class, () -> ProjectDiagnosticFormatter.format(null));
        assertThrows(NullPointerException.class,
                () -> ProjectDiagnosticFormatter.format(Collections.singletonList(null)));
        assertThrows(NullPointerException.class,
                () -> ProjectDiagnosticFormatter.format(Arrays.asList(valid, null)));
    }

    /**
     * Formats an empty diagnostic list as an empty string.
     */
    @Test
    void emptyListFormatsAsEmptyString() {
        assertEquals("", ProjectDiagnosticFormatter.format(List.of()));
    }

    /**
     * Preserves source order across INFO, WARNING, and ERROR diagnostics separated by platform newlines.
     */
    @Test
    void multipleDiagnosticsPreserveSourceOrderAndSeverities() {
        ProjectDiagnostic info = new ProjectDiagnostic("SLIDER_PRESET_IMPORTED", DiagnosticSeverity.INFO,
                new SourceLocation(Optional.of(Path.of("imports", "presets.xml")), Optional.of("Preset"),
                        OptionalInt.empty(), OptionalInt.empty()),
                "Imported Slider Preset.");
        ProjectDiagnostic warning = new ProjectDiagnostic("SLIDER_DEFAULT_MISSING", DiagnosticSeverity.WARNING,
                new SourceLocation(Optional.empty(), Optional.of("slider-preset.sliders"),
                        OptionalInt.empty(), OptionalInt.empty()),
                "Slider default is missing from Settings.");
        ProjectDiagnostic error = new ProjectDiagnostic("PROJECT_FILE_READ_FAILED", DiagnosticSeverity.ERROR,
                new SourceLocation(Optional.of(Path.of("projects", "broken.jbs2bg")), Optional.of("/"),
                        OptionalInt.empty(), OptionalInt.empty()),
                "The source could not be read.");

        String formatted = ProjectDiagnosticFormatter.format(List.of(info, warning, error));

        assertEquals("INFO [SLIDER_PRESET_IMPORTED] presets.xml / Preset: Imported Slider Preset."
                        + System.lineSeparator()
                        + "WARNING [SLIDER_DEFAULT_MISSING] slider-preset.sliders: Slider default is missing from Settings."
                        + System.lineSeparator()
                        + "ERROR [PROJECT_FILE_READ_FAILED] broken.jbs2bg: The source could not be read.",
                formatted);
    }

    /**
     * Renders only the filename for file-backed paths and falls back to the full path string when getFileName is null.
     */
    @Test
    void fileBackedPathsRenderFileNameOnlyAndRootPathsFallBackToFullPath() {
        ProjectDiagnostic nested = new ProjectDiagnostic("XML_PARSE_FAILED", DiagnosticSeverity.ERROR,
                new SourceLocation(Optional.of(Path.of("nested", "imports", "broken.xml")), Optional.empty(),
                        OptionalInt.empty(), OptionalInt.empty()),
                "Could not parse source.");
        Path root = Path.of("").toAbsolutePath().getRoot();
        assertNotNull(root, "current working directory must resolve a filesystem root");
        assertNull(root.getFileName(), "filesystem root must have no filename component");
        ProjectDiagnostic rootDiagnostic = new ProjectDiagnostic("PROJECT_FILE_READ_FAILED", DiagnosticSeverity.ERROR,
                new SourceLocation(Optional.of(root), Optional.empty(), OptionalInt.empty(), OptionalInt.empty()),
                "The source could not be read.");

        assertEquals("ERROR [XML_PARSE_FAILED] broken.xml: Could not parse source.",
                ProjectDiagnosticFormatter.format(List.of(nested)));
        assertEquals("ERROR [PROJECT_FILE_READ_FAILED] " + root + ": The source could not be read.",
                ProjectDiagnosticFormatter.format(List.of(rootDiagnostic)));
    }

    /**
     * Enforces every element separator and root-pointer rule with and without a file path.
     */
    @Test
    void elementSeparatorsFollowPathAndJsonPointerRules() {
        ProjectDiagnostic pathWithRootElement = new ProjectDiagnostic("PROJECT_FILE_READ_FAILED",
                DiagnosticSeverity.ERROR,
                new SourceLocation(Optional.of(Path.of("imports", "missing.xml")), Optional.of("/"),
                        OptionalInt.empty(), OptionalInt.empty()),
                "The source could not be read.");
        ProjectDiagnostic noPathWithRootElement = new ProjectDiagnostic("PROJECT_ROOT_INVALID",
                DiagnosticSeverity.ERROR,
                new SourceLocation(Optional.empty(), Optional.of("/"), OptionalInt.empty(), OptionalInt.empty()),
                "Root document is invalid.");
        ProjectDiagnostic pathWithJsonPointer = new ProjectDiagnostic("PROJECT_SCHEMA_INVALID",
                DiagnosticSeverity.ERROR,
                new SourceLocation(Optional.of(Path.of("projects", "file.jbs2bg")),
                        Optional.of("/MorphedNPCs/0/Mod"), OptionalInt.empty(), OptionalInt.empty()),
                "Missing plugin name.");
        ProjectDiagnostic pathWithNonSlashElement = new ProjectDiagnostic("XML_PARSE_FAILED",
                DiagnosticSeverity.ERROR,
                new SourceLocation(Optional.of(Path.of("imports", "broken.xml")), Optional.of("Preset"),
                        OptionalInt.empty(), OptionalInt.empty()),
                "Could not parse source.");
        ProjectDiagnostic noPathWithElement = new ProjectDiagnostic("SLIDER_PRESET_NAME_INVALID",
                DiagnosticSeverity.ERROR,
                new SourceLocation(Optional.empty(), Optional.of("slider-preset.name"),
                        OptionalInt.empty(), OptionalInt.empty()),
                "Slider Preset name must not be empty.");

        assertEquals("ERROR [PROJECT_FILE_READ_FAILED] missing.xml: The source could not be read.",
                ProjectDiagnosticFormatter.format(List.of(pathWithRootElement)));
        assertEquals("ERROR [PROJECT_ROOT_INVALID] /: Root document is invalid.",
                ProjectDiagnosticFormatter.format(List.of(noPathWithRootElement)));
        assertEquals("ERROR [PROJECT_SCHEMA_INVALID] file.jbs2bg /MorphedNPCs/0/Mod: Missing plugin name.",
                ProjectDiagnosticFormatter.format(List.of(pathWithJsonPointer)));
        assertEquals("ERROR [XML_PARSE_FAILED] broken.xml / Preset: Could not parse source.",
                ProjectDiagnosticFormatter.format(List.of(pathWithNonSlashElement)));
        assertEquals("ERROR [SLIDER_PRESET_NAME_INVALID] slider-preset.name: Slider Preset name must not be empty.",
                ProjectDiagnosticFormatter.format(List.of(noPathWithElement)));
    }

    /**
     * Formats line-only and line-plus-column coordinates both standalone and after a path or element.
     */
    @Test
    void lineAndColumnCoordinatesFormatWithAndWithoutLocationPrefix() {
        ProjectDiagnostic lineOnly = new ProjectDiagnostic("PARSE_WARNING", DiagnosticSeverity.WARNING,
                new SourceLocation(Optional.empty(), Optional.empty(), OptionalInt.of(3), OptionalInt.empty()),
                "Unexpected trailing whitespace.");
        ProjectDiagnostic lineAndColumn = new ProjectDiagnostic("PARSE_ERROR", DiagnosticSeverity.ERROR,
                new SourceLocation(Optional.empty(), Optional.empty(), OptionalInt.of(3), OptionalInt.of(7)),
                "Unexpected token.");
        ProjectDiagnostic pathWithLine = new ProjectDiagnostic("XML_WARNING", DiagnosticSeverity.WARNING,
                new SourceLocation(Optional.of(Path.of("imports", "broken.xml")), Optional.empty(),
                        OptionalInt.of(3), OptionalInt.empty()),
                "Deprecated attribute.");
        ProjectDiagnostic pathAndElementWithLineAndColumn = new ProjectDiagnostic("XML_PARSE_FAILED",
                DiagnosticSeverity.ERROR,
                new SourceLocation(Optional.of(Path.of("imports", "broken.xml")), Optional.of("Preset"),
                        OptionalInt.of(3), OptionalInt.of(7)),
                "Could not parse source.");
        ProjectDiagnostic elementWithLine = new ProjectDiagnostic("SLIDER_PRESET_NOTICE", DiagnosticSeverity.INFO,
                new SourceLocation(Optional.empty(), Optional.of("slider-preset.name"),
                        OptionalInt.of(3), OptionalInt.empty()),
                "Slider Preset name normalized.");
        ProjectDiagnostic pathAndJsonPointerWithLineAndColumn = new ProjectDiagnostic("PROJECT_SCHEMA_INVALID",
                DiagnosticSeverity.ERROR,
                new SourceLocation(Optional.of(Path.of("projects", "file.jbs2bg")),
                        Optional.of("/MorphedNPCs/0/Mod"), OptionalInt.of(3), OptionalInt.of(7)),
                "Invalid value.");
        ProjectDiagnostic pathWithSuppressedRootAndLine = new ProjectDiagnostic("PROJECT_PARSE_FAILED",
                DiagnosticSeverity.ERROR,
                new SourceLocation(Optional.of(Path.of("imports", "missing.xml")), Optional.of("/"),
                        OptionalInt.of(3), OptionalInt.empty()),
                "Unexpected end of file.");
        ProjectDiagnostic bareRootWithLineAndColumn = new ProjectDiagnostic("PROJECT_PARSE_FAILED",
                DiagnosticSeverity.ERROR,
                new SourceLocation(Optional.empty(), Optional.of("/"), OptionalInt.of(3), OptionalInt.of(7)),
                "Unexpected root token.");

        assertEquals("WARNING [PARSE_WARNING] (line 3): Unexpected trailing whitespace.",
                ProjectDiagnosticFormatter.format(List.of(lineOnly)));
        assertEquals("ERROR [PARSE_ERROR] (line 3, column 7): Unexpected token.",
                ProjectDiagnosticFormatter.format(List.of(lineAndColumn)));
        assertEquals("WARNING [XML_WARNING] broken.xml (line 3): Deprecated attribute.",
                ProjectDiagnosticFormatter.format(List.of(pathWithLine)));
        assertEquals("ERROR [XML_PARSE_FAILED] broken.xml / Preset (line 3, column 7): Could not parse source.",
                ProjectDiagnosticFormatter.format(List.of(pathAndElementWithLineAndColumn)));
        assertEquals("INFO [SLIDER_PRESET_NOTICE] slider-preset.name (line 3): Slider Preset name normalized.",
                ProjectDiagnosticFormatter.format(List.of(elementWithLine)));
        assertEquals("ERROR [PROJECT_SCHEMA_INVALID] file.jbs2bg /MorphedNPCs/0/Mod (line 3, column 7): Invalid value.",
                ProjectDiagnosticFormatter.format(List.of(pathAndJsonPointerWithLineAndColumn)));
        assertEquals("ERROR [PROJECT_PARSE_FAILED] missing.xml (line 3): Unexpected end of file.",
                ProjectDiagnosticFormatter.format(List.of(pathWithSuppressedRootAndLine)));
        assertEquals("ERROR [PROJECT_PARSE_FAILED] / (line 3, column 7): Unexpected root token.",
                ProjectDiagnosticFormatter.format(List.of(bareRootWithLineAndColumn)));
    }

    /**
     * Falls back to "Project" when path, element, and line are all absent.
     */
    @Test
    void emptySourceLocationFallsBackToProject() {
        ProjectDiagnostic diagnostic = new ProjectDiagnostic("PROJECT_READY", DiagnosticSeverity.INFO,
                new SourceLocation(Optional.empty(), Optional.empty(), OptionalInt.empty(), OptionalInt.empty()),
                "Project loaded.");

        assertEquals("INFO [PROJECT_READY] Project: Project loaded.",
                ProjectDiagnosticFormatter.format(List.of(diagnostic)));
    }
}
