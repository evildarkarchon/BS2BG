package com.asdasfa.jbs2bg.project;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedWriter;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.asdasfa.jbs2bg.data.Settings;
import com.asdasfa.jbs2bg.data.Settings.DefaultSliderValue;
import com.asdasfa.jbs2bg.data.SettingsTestSupport;

/**
 * Locks Project semantics behind the package-owned Jackson persistence adapter.
 */
final class ProjectJacksonCompatibilityTest {

    private static final Path FIXTURE_ROOT = Path.of("test-resources", "json-oracles", "project");
    @TempDir
    Path temporaryDirectory;
    // One isolated store per test, seeded by the @BeforeEach fixture.
    private Settings settings;

    /**
     * Seeds profile-distinct defaults so an order-dependent parser cannot pass accidentally.
     */
    @BeforeEach
    void seedSliderDefaults() {
        Map<String, DefaultSliderValue> standard = new LinkedHashMap<>();
        standard.put("Waist", new DefaultSliderValue(0.2f, 1f));
        Map<String, DefaultSliderValue> uunp = new LinkedHashMap<>();
        uunp.put("Arms", new DefaultSliderValue(1f, 1f));
        settings = SettingsTestSupport.installDefaults(temporaryDirectory.resolve("settings"), standard, uunp);
    }

    /**
     * Supplies malformed and schema fixtures with their permanent diagnostic contract.
     */
    private static Stream<InvalidFixture> invalidProjectFixtures() {
        return Stream.of(
                new InvalidFixture("malformed-syntax.jbs2bg", ProjectDiagnosticCodes.PROJECT_JSON_MALFORMED,
                        "/SliderPresets"),
                new InvalidFixture("trailing-data.jbs2bg", ProjectDiagnosticCodes.PROJECT_JSON_TRAILING_DATA, "/"),
                new InvalidFixture("unknown-root-field.jbs2bg", ProjectDiagnosticCodes.PROJECT_FIELD_UNSUPPORTED,
                        "/Future~1~0Field"),
                new InvalidFixture("duplicate-root-field.jbs2bg", ProjectDiagnosticCodes.PROJECT_MEMBER_DUPLICATE,
                        "/SliderPresets"),
                new InvalidFixture("duplicate-fixed-field.jbs2bg", ProjectDiagnosticCodes.PROJECT_MEMBER_DUPLICATE,
                        "/SliderPresets/Alpha/isUUNP"),
                new InvalidFixture("duplicate-preset-identity.jbs2bg",
                        ProjectDiagnosticCodes.SLIDER_PRESET_NAME_DUPLICATE, "/SliderPresets/alpha"),
                new InvalidFixture("duplicate-npc-identity.jbs2bg",
                        ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_DUPLICATE, "/MorphedNPCs/Second"),
                new InvalidFixture("missing-nullable-member.jbs2bg",
                        ProjectDiagnosticCodes.PROJECT_STRUCTURE_INVALID,
                        "/SliderPresets/Alpha/SetSliders/0/valueSmall"),
                new InvalidFixture("unicode-duplicate-identity.jbs2bg",
                        ProjectDiagnosticCodes.SLIDER_PRESET_NAME_DUPLICATE, "/SliderPresets/ςhape"));
    }

    /**
     * Supplies every incompatible signed-integer spelling as a permanent file fixture.
     */
    private static Stream<InvalidFixture> invalidIntegerFixtures() {
        return Stream.of(
                new InvalidFixture("integer-decimal-invalid.jbs2bg", "", ""),
                new InvalidFixture("integer-exponent-invalid.jbs2bg", "", ""),
                new InvalidFixture("integer-overflow-invalid.jbs2bg", "", ""),
                new InvalidFixture("integer-underflow-invalid.jbs2bg", "", ""),
                new InvalidFixture("integer-string-invalid.jbs2bg", "", ""));
    }

    /**
     * Asserts one ordered recovery warning at its permanent Project path.
     */
    private static void assertDiagnostic(ProjectDiagnostic diagnostic, String path, String missingName) {
        assertEquals(ProjectDiagnosticCodes.SLIDER_PRESET_ASSIGNMENT_MISSING, diagnostic.getCode());
        assertEquals(path, diagnostic.getSourceLocation().getElement().orElseThrow());
        assertTrue(diagnostic.getSourceLocation().getLine().isPresent());
        assertTrue(diagnostic.getSourceLocation().getColumn().isPresent());
        assertTrue(diagnostic.getMessage().contains(missingName));
    }

    /**
     * Counts non-overlapping literal occurrences in canonical JSON text.
     */
    private static int countOccurrences(String text, String expected) {
        int count = 0;
        int offset = 0;
        while ((offset = text.indexOf(expected, offset)) >= 0) {
            count++;
            offset += expected.length();
        }
        return count;
    }

    /**
     * Asserts the complete independent meaning pinned by the representative semantic fixture.
     */
    private static void assertSemanticFixture(ProjectSnapshot snapshot) {
        assertEquals(2, snapshot.getSliderPresets().size());
        SliderPresetSnapshot cbbe = snapshot.getSliderPresets().getFirst();
        assertEquals("CBBE Curvy", cbbe.getName());
        assertFalse(cbbe.isUunp());
        assertEquals(2, cbbe.getSliderChoices().size());
        SliderChoiceSnapshot waist = cbbe.getSliderChoices().get(1);
        assertEquals("Waist", waist.getName());
        assertEquals(20, waist.getStoredSmallValue().getAsInt());
        assertEquals(80, waist.getStoredBigValue().getAsInt());
        assertEquals(10, waist.getPercentageMinimum());
        assertEquals(90, waist.getPercentageMaximum());

        SliderPresetSnapshot uunp = snapshot.getSliderPresets().get(1);
        assertEquals("UUNP Athletic", uunp.getName());
        assertTrue(uunp.isUunp());
        assertEquals("Arms", uunp.getSliderChoices().getFirst().getName());
        assertTrue(uunp.getSliderChoices().getFirst().isMissingDefault());

        assertEquals(1, snapshot.getCustomMorphTargets().size());
        assertEquals("All|Female", snapshot.getCustomMorphTargets().getFirst().getName());
        assertEquals(List.of("CBBE Curvy", "UUNP Athletic"),
                snapshot.getCustomMorphTargets().getFirst().getSliderPresetNames());

        assertEquals(1, snapshot.getNpcMorphAssignments().size());
        NpcMorphAssignmentSnapshot npc = snapshot.getNpcMorphAssignments().getFirst();
        assertEquals("Lydia", npc.getDisplayName());
        assertEquals("Skyrim.esm", npc.getPluginName());
        assertEquals("HousecarlWhiterun", npc.getEditorId());
        assertEquals("NordRace", npc.getRace());
        assertEquals("A2C94", npc.getFormId());
        assertEquals(List.of("UUNP Athletic"), npc.getSliderPresetNames());
    }

    /**
     * Compares the complete immutable Project content while excluding lifecycle metadata.
     */
    private static void assertProjectContentEquals(ProjectSnapshot expected, ProjectSnapshot actual) {
        assertEquals(expected.getSliderPresets().size(), actual.getSliderPresets().size());
        assertEquals(expected.getCustomMorphTargets().size(), actual.getCustomMorphTargets().size());
        assertEquals(expected.getNpcMorphAssignments().size(), actual.getNpcMorphAssignments().size());
        for (int index = 0; index < expected.getSliderPresets().size(); index++) {
            SliderPresetSnapshot expectedPreset = expected.getSliderPresets().get(index);
            SliderPresetSnapshot actualPreset = actual.getSliderPresets().get(index);
            assertEquals(expectedPreset.getName(), actualPreset.getName());
            assertEquals(expectedPreset.isUunp(), actualPreset.isUunp());
            assertEquals(expectedPreset.getSliderChoices().size(), actualPreset.getSliderChoices().size());
            for (int choiceIndex = 0; choiceIndex < expectedPreset.getSliderChoices().size(); choiceIndex++) {
                SliderChoiceSnapshot expectedChoice = expectedPreset.getSliderChoices().get(choiceIndex);
                SliderChoiceSnapshot actualChoice = actualPreset.getSliderChoices().get(choiceIndex);
                assertEquals(expectedChoice.getName(), actualChoice.getName());
                assertEquals(expectedChoice.isEnabled(), actualChoice.isEnabled());
                assertEquals(expectedChoice.getStoredSmallValue(), actualChoice.getStoredSmallValue());
                assertEquals(expectedChoice.getStoredBigValue(), actualChoice.getStoredBigValue());
                assertEquals(expectedChoice.getEffectiveSmallValue(), actualChoice.getEffectiveSmallValue());
                assertEquals(expectedChoice.getEffectiveBigValue(), actualChoice.getEffectiveBigValue());
                assertEquals(expectedChoice.getPercentageMinimum(), actualChoice.getPercentageMinimum());
                assertEquals(expectedChoice.getPercentageMaximum(), actualChoice.getPercentageMaximum());
                assertEquals(expectedChoice.isMissingDefault(), actualChoice.isMissingDefault());
            }
        }
        for (int index = 0; index < expected.getCustomMorphTargets().size(); index++) {
            CustomMorphTargetSnapshot expectedTarget = expected.getCustomMorphTargets().get(index);
            CustomMorphTargetSnapshot actualTarget = actual.getCustomMorphTargets().get(index);
            assertEquals(expectedTarget.getName(), actualTarget.getName());
            assertEquals(expectedTarget.getSliderPresetNames(), actualTarget.getSliderPresetNames());
        }
        for (int index = 0; index < expected.getNpcMorphAssignments().size(); index++) {
            NpcMorphAssignmentSnapshot expectedNpc = expected.getNpcMorphAssignments().get(index);
            NpcMorphAssignmentSnapshot actualNpc = actual.getNpcMorphAssignments().get(index);
            assertEquals(expectedNpc.getDisplayName(), actualNpc.getDisplayName());
            assertEquals(expectedNpc.getPluginName(), actualNpc.getPluginName());
            assertEquals(expectedNpc.getEditorId(), actualNpc.getEditorId());
            assertEquals(expectedNpc.getRace(), actualNpc.getRace());
            assertEquals(expectedNpc.getFormId(), actualNpc.getFormId());
            assertEquals(expectedNpc.getSliderPresetNames(), actualNpc.getSliderPresetNames());
        }
    }

    /**
     * The owned adapter and its canonical bytes retain the permanent semantic fixture meaning.
     */
    @Test
    void semanticFixtureMatchesExpectedProjectAndRoundTripsCanonicalBytes() throws Exception {
        Path fixture = FIXTURE_ROOT.resolve("semantic-equivalence.jbs2bg");

        ProjectJacksonAdapter.Candidate candidate = ProjectJacksonAdapter.read(fixture, settings.snapshot());

        assertSemanticFixture(candidate.snapshot());
        assertTrue(candidate.diagnostics().isEmpty());

        Path canonical = temporaryDirectory.resolve("semantic-canonical.jbs2bg");
        Files.write(canonical, ProjectJacksonAdapter.write(candidate.snapshot()));
        ProjectJacksonAdapter.Candidate reopened = ProjectJacksonAdapter.read(canonical, settings.snapshot());
        assertProjectContentEquals(candidate.snapshot(), reopened.snapshot());
        assertTrue(reopened.diagnostics().isEmpty());
    }

    /**
     * Reader and writer both expose deterministic domain and fixed-field ordering.
     */
    @Test
    void canonicalWriterUsesDomainOrderIndependentOfEncounterOrder() {
        ProjectJacksonAdapter.Candidate candidate = ProjectJacksonAdapter.read(
                FIXTURE_ROOT.resolve("canonical-ordering.jbs2bg"), settings.snapshot());

        String canonical = new String(ProjectJacksonAdapter.write(candidate.snapshot()), StandardCharsets.UTF_8);

        assertEquals(List.of("Alpha", "Zulu"), candidate.snapshot().getSliderPresets().stream()
                .map(SliderPresetSnapshot::getName).toList());
        assertEquals(List.of("Alpha Target", "Zulu Target"), candidate.snapshot().getCustomMorphTargets().stream()
                .map(CustomMorphTargetSnapshot::getName).toList());
        assertEquals(List.of("Early", "Late"), candidate.snapshot().getNpcMorphAssignments().stream()
                .map(NpcMorphAssignmentSnapshot::getDisplayName).toList());
        assertTrue(canonical.indexOf("\"SliderPresets\"") < canonical.indexOf("\"CustomMorphTargets\""));
        assertTrue(canonical.indexOf("\"CustomMorphTargets\"") < canonical.indexOf("\"MorphedNPCs\""));
        assertTrue(canonical.indexOf("\"isUUNP\"") < canonical.indexOf("\"SetSliders\""));
    }

    /**
     * Fixed-schema member order cannot change UUNP effective-value reconstruction.
     */
    @Test
    void fixedSchemaMemberOrderDoesNotChangeProjectMeaning() {
        Path fixture = FIXTURE_ROOT.resolve("member-order-uunp.jbs2bg");

        ProjectSnapshot snapshot = ProjectJacksonAdapter.read(fixture, settings.snapshot()).snapshot();
        SliderPresetSnapshot preset = snapshot.getSliderPresets().getFirst();
        SliderChoiceSnapshot choice = preset.getSliderChoices().getFirst();

        assertEquals("UUNP Ordered", preset.getName());
        assertTrue(preset.isUunp());
        assertEquals("Arms", choice.getName());
        assertTrue(choice.getStoredSmallValue().isEmpty());
        assertTrue(choice.getStoredBigValue().isEmpty());
        assertEquals(100, choice.getEffectiveSmallValue());
        assertEquals(100, choice.getEffectiveBigValue());
        assertFalse(choice.isMissingDefault());
    }

    /**
     * Missing references recover in encounter order and preserve every valid relationship.
     */
    @Test
    void recoveryFixtureRetainsExpectedProjectAndOrderedDiagnostics() {
        Path fixture = FIXTURE_ROOT.resolve("recovery-ordered-diagnostics.jbs2bg");

        ProjectJacksonAdapter.Candidate candidate = ProjectJacksonAdapter.read(fixture, settings.snapshot());

        assertEquals(List.of("Alpha", "Beta"), candidate.snapshot().getSliderPresets().stream()
                .map(SliderPresetSnapshot::getName).toList());
        assertEquals(List.of("Alpha", "Beta"),
                candidate.snapshot().getCustomMorphTargets().getFirst().getSliderPresetNames());
        assertEquals(List.of("Beta"), candidate.snapshot().getNpcMorphAssignments().getFirst().getSliderPresetNames());
        assertEquals(ProjectLifecycleStatus.RECOVERED, candidate.snapshot().getLifecycleStatus());
        assertTrue(candidate.snapshot().isDirty());
        assertEquals(2, candidate.diagnostics().size());
        assertDiagnostic(candidate.diagnostics().getFirst(), "/CustomMorphTargets/Target/SliderPresets/1",
                "Missing Target");
        assertDiagnostic(candidate.diagnostics().get(1), "/MorphedNPCs/NPC/SliderPresets/1", "Missing NPC");
    }

    /**
     * Repeated display-name members remain visible because NPC identity is plugin plus editor ID.
     */
    @Test
    void repeatedNpcDisplayNamesRemainVisibleAndRoundTrip() throws Exception {
        Path fixture = FIXTURE_ROOT.resolve("legal-repeated-npc-display-name.jbs2bg");

        ProjectJacksonAdapter.Candidate candidate = ProjectJacksonAdapter.read(fixture, settings.snapshot());
        byte[] canonical = ProjectJacksonAdapter.write(candidate.snapshot());
        Path written = temporaryDirectory.resolve("repeated-npcs.jbs2bg");
        Files.write(written, canonical);

        assertEquals(2, candidate.snapshot().getNpcMorphAssignments().size());
        assertEquals(2, countOccurrences(new String(canonical, StandardCharsets.UTF_8), "\"Guard\""));
        assertEquals(2, ProjectJacksonAdapter.read(written,
                settings.snapshot()).snapshot().getNpcMorphAssignments().size());
    }

    /**
     * Explicit null endpoints serialize, while unchanged synthesized defaults remain omitted.
     */
    @Test
    void explicitNullAndOmittedDefaultsRemainDistinct() {
        ProjectJacksonAdapter.Candidate candidate = ProjectJacksonAdapter.read(
                FIXTURE_ROOT.resolve("semantic-equivalence.jbs2bg"), settings.snapshot());

        String canonical = new String(ProjectJacksonAdapter.write(candidate.snapshot()), StandardCharsets.UTF_8);

        assertTrue(canonical.contains("\"valueSmall\":null"));
        assertTrue(canonical.contains("\"valueBig\":null"));
        assertFalse(canonical.contains("\"name\":\"Arms\""));
    }

    /**
     * Preserves the historical Standard-mode, enabled, and percentage defaults
     * when an older Project omits those optional members.
     */
    @Test
    void omittedLegacySliderFieldsUseHistoricalDefaults() {
        ProjectJacksonAdapter.Candidate candidate = ProjectJacksonAdapter.read(
                FIXTURE_ROOT.resolve("legacy-omitted-slider-defaults.jbs2bg"), settings.snapshot());

        SliderPresetSnapshot preset = candidate.snapshot().getSliderPresets().getFirst();
        SliderChoiceSnapshot choice = preset.getSliderChoices().getFirst();

        assertFalse(preset.isUunp());
        assertTrue(choice.isEnabled());
        assertEquals(0, choice.getPercentageMinimum());
        assertEquals(100, choice.getPercentageMaximum());
        assertTrue(candidate.diagnostics().isEmpty());
    }

    /**
     * Canonical writing re-enters the package-private Project integrity authority before bytes exist.
     */
    @Test
    void canonicalWriterRejectsAProjectWithDanglingRelationships() {
        ProjectSnapshot invalid = new ProjectSnapshot(
                List.of(new SliderPresetSnapshot("Alpha", false, List.of())),
                List.of(new CustomMorphTargetSnapshot("Target", List.of("Missing"))),
                List.of(), Optional.empty(), true, ProjectLifecycleStatus.UNTITLED);

        ProjectJacksonAdapter.ProjectFormatException exception = assertThrows(
                ProjectJacksonAdapter.ProjectFormatException.class,
                () -> ProjectJacksonAdapter.write(invalid));

        assertEquals(ProjectDiagnosticCodes.PROJECT_STRUCTURE_INVALID, exception.code());
        assertEquals("/", exception.path());
    }

    /**
     * Canonical writing rejects a string whose UTF-8 representation exceeds the reader's text limit.
     */
    @Test
    void canonicalWriterRejectsStringBeyondOwnedUtf8Limit() {
        String oversizedName = "😀".repeat((1024 * 1024) / 4 + 1);
        SliderChoiceSnapshot choice = new SliderChoiceSnapshot(
                oversizedName, true, 0, 1, 0, 1, 0, 100, false);

        ProjectJacksonAdapter.ProjectFormatException exception = assertThrows(
                ProjectJacksonAdapter.ProjectFormatException.class,
                () -> ProjectJacksonAdapter.write(snapshotWithChoices(List.of(choice))));

        assertEquals(ProjectDiagnosticCodes.PROJECT_JSON_RESOURCE_LIMIT, exception.code());
        assertEquals("<memory>", exception.source());
        assertEquals("/SliderPresets/Wide/SetSliders/0/name", exception.path());
    }

    /**
     * Canonical writing rejects a dynamic member name beyond the reader's UTF-8 limit without echoing it.
     */
    @Test
    void canonicalWriterRejectsMemberNameBeyondOwnedUtf8Limit() {
        String oversizedName = "😀".repeat((1024 * 1024) / 4 + 1);
        ProjectSnapshot snapshot = new ProjectSnapshot(
                List.of(new SliderPresetSnapshot(oversizedName, false, List.of())),
                List.of(), List.of(), Optional.empty(), true, ProjectLifecycleStatus.UNTITLED);

        ProjectJacksonAdapter.ProjectFormatException exception = assertThrows(
                ProjectJacksonAdapter.ProjectFormatException.class,
                () -> ProjectJacksonAdapter.write(snapshot));

        assertEquals(ProjectDiagnosticCodes.PROJECT_JSON_RESOURCE_LIMIT, exception.code());
        assertEquals("<memory>", exception.source());
        assertEquals("/SliderPresets", exception.path());
    }

    /**
     * Canonical writing rejects total output beyond 64 MiB even when every individual token remains legal.
     */
    @Test
    void canonicalWriterRejectsDocumentBeyondOwnedByteLimit() {
        String maximumNamePrefix = "x".repeat((1024 * 1024) - 2);
        List<SliderChoiceSnapshot> choices = java.util.stream.IntStream.range(0, 64)
                .mapToObj(index -> new SliderChoiceSnapshot(
                        maximumNamePrefix + (index < 10 ? "0" : "") + index,
                        true, 0, 1, 0, 1, 0, 100, false))
                .toList();

        ProjectJacksonAdapter.ProjectFormatException exception = assertThrows(
                ProjectJacksonAdapter.ProjectFormatException.class,
                () -> ProjectJacksonAdapter.write(snapshotWithChoices(choices)));

        assertEquals(ProjectDiagnosticCodes.PROJECT_JSON_RESOURCE_LIMIT, exception.code());
        assertEquals("<memory>", exception.source());
        assertEquals("/", exception.path());
    }

    /**
     * Builds a valid writable Project around the requested explicit Slider Choices.
     *
     * @param choices explicit choices to persist
     * @return valid detached Project snapshot
     */
    private static ProjectSnapshot snapshotWithChoices(List<SliderChoiceSnapshot> choices) {
        return new ProjectSnapshot(List.of(new SliderPresetSnapshot("Wide", false, choices)),
                List.of(), List.of(), Optional.empty(), true, ProjectLifecycleStatus.UNTITLED);
    }

    /**
     * Ordinary Unicode and escaped path characters retain display casing through canonical writing.
     */
    @Test
    void unicodeContentRoundTripsWithoutIdentityOrPathDrift() throws Exception {
        Path fixture = FIXTURE_ROOT.resolve("unicode-content.jbs2bg");
        ProjectJacksonAdapter.Candidate candidate = ProjectJacksonAdapter.read(fixture, settings.snapshot());
        Path written = temporaryDirectory.resolve("unicode-written.jbs2bg");
        Files.write(written, ProjectJacksonAdapter.write(candidate.snapshot()));

        ProjectJacksonAdapter.Candidate reopened = ProjectJacksonAdapter.read(written, settings.snapshot());

        assertProjectContentEquals(candidate.snapshot(), reopened.snapshot());
        assertEquals("İstanbul/˜😀", reopened.snapshot().getSliderPresets().getFirst().getName());
    }

    /**
     * Fixed-schema, dynamic-identity, malformed, and trailing failures keep stable codec-free diagnostics.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidProjectFixtures")
    void invalidFixturesReportStableCodePathAndCoordinates(InvalidFixture fixture) {
        Path source = FIXTURE_ROOT.resolve(fixture.fileName());

        ProjectJacksonAdapter.ProjectFormatException exception = assertThrows(
                ProjectJacksonAdapter.ProjectFormatException.class, () -> ProjectJacksonAdapter.read(source,
                        settings.snapshot()));

        assertEquals(fixture.code(), exception.code());
        assertEquals(fixture.path(), exception.path());
        assertEquals(source.toAbsolutePath().normalize().toString(), exception.source());
        assertTrue(exception.line() > 0);
        assertTrue(exception.column() > 0);
        assertNull(exception.getCause());
    }

    /** Persisted slider ranges must obey the same bounds enforced for Project edits. */
    @Test
    void rejectsPersistedSliderPercentagesOutsideBoundsOrReversed() throws Exception {
        String valid = Files.readString(FIXTURE_ROOT.resolve("semantic-equivalence.jbs2bg"));
        List<String[]> invalid = List.of(
                new String[]{"\"pctMin\": 10", "\"pctMin\": -1", "/pctMin"},
                new String[]{"\"pctMax\": 90", "\"pctMax\": 101", "/pctMax"},
                new String[]{"\"pctMin\": 10", "\"pctMin\": 91", "/pctMin"});
        for (int index = 0; index < invalid.size(); index++) {
            String[] sample = invalid.get(index);
            Path source = temporaryDirectory.resolve("invalid-percentage-" + index + ".jbs2bg");
            Files.writeString(source, valid.replace(sample[0], sample[1]));

            ProjectJacksonAdapter.ProjectFormatException failure = assertThrows(
                    ProjectJacksonAdapter.ProjectFormatException.class, () -> ProjectJacksonAdapter.read(source,
                            settings.snapshot()));

            assertEquals(ProjectDiagnosticCodes.SLIDER_CHOICE_PERCENTAGE_INVALID, failure.code());
            assertEquals("/SliderPresets/CBBE.Curvy/SetSliders/0" + sample[2], failure.path());
        }
    }

    /**
     * Persisted blank slider-choice names report SLIDER_CHOICE_NAME_REQUIRED at the
     * exact choice name pointer, matching session edit diagnostics.
     */
    @Test
    void rejectsPersistedBlankSliderChoiceNameWithChoiceNameRequiredCode() throws Exception {
        Path source = temporaryDirectory.resolve("blank-choice-name.jbs2bg");
        Files.writeString(source,
                "{\"SliderPresets\":{\"Alpha\":{\"isUUNP\":false,\"SetSliders\":[{"
                        + "\"name\":\"   \",\"enabled\":true,\"valueSmall\":0,\"valueBig\":1,"
                        + "\"pctMin\":0,\"pctMax\":100}]}},"
                        + "\"CustomMorphTargets\":{},\"MorphedNPCs\":{}}");

        ProjectJacksonAdapter.ProjectFormatException failure = assertThrows(
                ProjectJacksonAdapter.ProjectFormatException.class,
                () -> ProjectJacksonAdapter.read(source, settings.snapshot()));

        assertEquals(ProjectDiagnosticCodes.SLIDER_CHOICE_NAME_REQUIRED, failure.code());
        assertEquals("/SliderPresets/Alpha/SetSliders/0/name", failure.path());
    }

    /**
     * Persisted NPC Morph Assignments enforce the shared field rules before Form ID
     * normalization and report failures at their exact child JSON pointer.
     */
    @Test
    void rejectsInvalidPersistedNpcFieldsAtExactMemberPointer() throws Exception {
        List<String[]> samples = List.of(
                new String[]{"\"Mod\":\"   \"", ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED, "/Mod"},
                new String[]{"\"EditorId\":\"   \"", ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED, "/EditorId"},
                new String[]{"\"Race\":\"   \"", ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED, "/Race"},
                new String[]{"\"FormId\":\"   \"", ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED, "/FormId"},
                new String[]{"\"Mod\":\"Skyrim|Bad.esm\"", ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_PLUGIN_INVALID, "/Mod"},
                new String[]{"\"Mod\":\"Skyrim=Bad.esm\"", ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_PLUGIN_INVALID, "/Mod"},
                new String[]{"\"Mod\":\"Skyrim\\u0007.esm\"", ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_PLUGIN_INVALID, "/Mod"},
                new String[]{"\"FormId\":\"ZZ000001\"", ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_FORM_ID_INVALID, "/FormId"},
                new String[]{"\"FormId\":\"not-hex\"", ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_FORM_ID_INVALID, "/FormId"},
                new String[]{"\"FormId\":\"00000A2C94\"", ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_FORM_ID_INVALID, "/FormId"});
        String template = "{\"SliderPresets\":{},\"CustomMorphTargets\":{},\"MorphedNPCs\":{"
                + "\"Lydia\":{\"Mod\":\"Skyrim.esm\",\"EditorId\":\"HousecarlWhiterun\","
                + "\"Race\":\"NordRace\",\"FormId\":\"000A2C94\",\"SliderPresets\":[]}}}";

        for (int index = 0; index < samples.size(); index++) {
            String[] sample = samples.get(index);
            String fieldName = sample[0].substring(0, sample[0].indexOf(':'));
            String originalField = switch (fieldName) {
                case "\"Mod\"" -> "\"Mod\":\"Skyrim.esm\"";
                case "\"EditorId\"" -> "\"EditorId\":\"HousecarlWhiterun\"";
                case "\"Race\"" -> "\"Race\":\"NordRace\"";
                case "\"FormId\"" -> "\"FormId\":\"000A2C94\"";
                default -> throw new AssertionError(fieldName);
            };
            Path source = temporaryDirectory.resolve("invalid-npc-" + index + ".jbs2bg");
            Files.writeString(source, template.replace(originalField, sample[0]));

            ProjectJacksonAdapter.ProjectFormatException failure = assertThrows(
                    ProjectJacksonAdapter.ProjectFormatException.class,
                    () -> ProjectJacksonAdapter.read(source, settings.snapshot()));

            assertEquals(sample[1], failure.code());
            assertEquals("/MorphedNPCs/Lydia" + sample[2], failure.path());
        }
    }

    /**
     * Reading trims Mod, EditorId, and Race, normalizes FormId, preserves persisted
     * displayName verbatim, and exposes the already-validated Project directly.
     */
    @Test
    void readTrimsNpcIdentityFieldsPreservesDisplayNameVerbatimAndReturnsValidatedProject() throws Exception {
        Path source = temporaryDirectory.resolve("trimmed-npc-open.jbs2bg");
        Files.writeString(source,
                "{\"SliderPresets\":{},\"CustomMorphTargets\":{},\"MorphedNPCs\":{"
                        + "\"  Lydia  \":{\"Mod\":\" Skyrim.esm \",\"EditorId\":\" HousecarlWhiterun \","
                        + "\"Race\":\" NordRace \",\"FormId\":\" 000A2C94 \",\"SliderPresets\":[]}}}");

        ProjectJacksonAdapter.Candidate candidate = ProjectJacksonAdapter.read(source, settings.snapshot());

        assertEquals(1, candidate.project().getNpcMorphAssignments().size());
        NpcMorphAssignmentSnapshot npc = candidate.project().getNpcMorphAssignments().getFirst();
        assertEquals("  Lydia  ", npc.getDisplayName());
        assertEquals("Skyrim.esm", npc.getPluginName());
        assertEquals("HousecarlWhiterun", npc.getEditorId());
        assertEquals("NordRace", npc.getRace());
        assertEquals("A2C94", npc.getFormId());
        assertEquals(candidate.project().getNpcMorphAssignments(), candidate.snapshot().getNpcMorphAssignments());
    }

    /**
     * Project integer tokens retain exact Integer.parseInt syntax and signed bounds.
     */
    @Test
    void integerBoundsAndNegativeZeroMatchThePermanentExpectedValues() {
        Path fixture = FIXTURE_ROOT.resolve("integer-bounds-valid.jbs2bg");

        ProjectJacksonAdapter.Candidate candidate = ProjectJacksonAdapter.read(fixture, settings.snapshot());

        SliderChoiceSnapshot choice = candidate.snapshot().getSliderPresets().getFirst().getSliderChoices().getFirst();
        assertEquals(Integer.MIN_VALUE, choice.getStoredSmallValue().getAsInt());
        assertEquals(Integer.MAX_VALUE, choice.getStoredBigValue().getAsInt());
        assertEquals(0, choice.getPercentageMinimum());
    }

    /**
     * Decimal, exponent, overflow, underflow, and wrong-kind Project integers are never coerced.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidIntegerFixtures")
    void invalidIntegerLexemesAreRejectedAtTheirMember(InvalidFixture fixture) {
        Path source = FIXTURE_ROOT.resolve(fixture.fileName());

        ProjectJacksonAdapter.ProjectFormatException exception = assertThrows(
                ProjectJacksonAdapter.ProjectFormatException.class, () -> ProjectJacksonAdapter.read(source,
                        settings.snapshot()));

        assertEquals(ProjectDiagnosticCodes.PROJECT_VALUE_TYPE_INVALID, exception.code());
        assertEquals("/SliderPresets/Bounds/SetSliders/0/valueSmall", exception.path());
    }

    /**
     * Loads the permanent Project resource-limit oracle descriptor.
     */
    private static Properties loadResourceLimits() throws Exception {
        Properties limits = new Properties();
        try (java.io.Reader descriptor = Files.newBufferedReader(FIXTURE_ROOT.resolve("resource-limits.properties"))) {
            limits.load(descriptor);
        }
        return limits;
    }

    /**
     * The practical numeric-lexeme fixture proves the owned 128-character stream constraint.
     */
    @Test
    void numericLexemeBeyondOwnedLimitReportsResourceFailure() {
        Path source = FIXTURE_ROOT.resolve("resource-number-too-long.jbs2bg");

        ProjectJacksonAdapter.ProjectFormatException exception = assertThrows(
                ProjectJacksonAdapter.ProjectFormatException.class, () -> ProjectJacksonAdapter.read(source,
                        settings.snapshot()));

        assertEquals(ProjectDiagnosticCodes.PROJECT_JSON_RESOURCE_LIMIT, exception.code());
        assertEquals("/SliderPresets/Bounds/SetSliders/0/valueSmall", exception.path());
        assertTrue(exception.line() > 0);
        assertTrue(exception.column() > 0);
    }

    /**
     * A null-location stream-constraint failure resolves coordinates from the still-open parser
     * on the failing token's line rather than a prior token or post-close buffer end.
     */
    @Test
    void streamConstraintFailureOnNewLineReportsOpenParserCoordinates() throws Exception {
        int maximumTextBytes = Integer.parseInt(loadResourceLimits().getProperty("maximumTextUtf8Bytes"));
        String oversizedName = "a".repeat(maximumTextBytes + 1);
        String failingLine = "    \"" + oversizedName + "\": {\"isUUNP\":false,\"SetSliders\":[]}";
        String document = "{\n"
                + "  \"SliderPresets\": {\n"
                + failingLine + "\n"
                + "  },\n"
                + "  \"CustomMorphTargets\": {},\n"
                + "  \"MorphedNPCs\": {}\n"
                + "}\n";
        Path source = temporaryDirectory.resolve("resource-name-stream-constraint.jbs2bg");
        Files.writeString(source, document);

        ProjectJacksonAdapter.ProjectFormatException exception = assertThrows(
                ProjectJacksonAdapter.ProjectFormatException.class, () -> ProjectJacksonAdapter.read(source,
                        settings.snapshot()));

        assertEquals(ProjectDiagnosticCodes.PROJECT_JSON_RESOURCE_LIMIT, exception.code());
        assertEquals("/SliderPresets", exception.path());
        assertEquals(source.toAbsolutePath().normalize().toString(), exception.source());
        assertEquals(3, exception.line());
        assertTrue(exception.column() > 0 && exception.column() <= failingLine.length(),
                () -> "Expected open-parser column within failing line, got " + exception.column());
        assertNull(exception.getCause());
    }

    /**
     * Exact document-byte limits reject an oversized Project source before reading its payload.
     */
    @Test
    void documentBeyondOwnedByteLimitReportsResourceFailure() throws Exception {
        long maximumDocumentBytes = Long.parseLong(loadResourceLimits().getProperty("maximumDocumentBytes"));
        Path source = temporaryDirectory.resolve("resource-document-too-large.jbs2bg");
        try (FileChannel channel = FileChannel.open(source, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            channel.position(maximumDocumentBytes);
            channel.write(ByteBuffer.wrap(new byte[]{0}));
        }
        assertEquals(maximumDocumentBytes + 1L, Files.size(source));

        ProjectJacksonAdapter.ProjectFormatException exception = assertThrows(
                ProjectJacksonAdapter.ProjectFormatException.class, () -> ProjectJacksonAdapter.read(source,
                        settings.snapshot()));

        assertEquals(ProjectDiagnosticCodes.PROJECT_JSON_RESOURCE_LIMIT, exception.code());
        assertEquals("/", exception.path());
        assertEquals(source.toAbsolutePath().normalize().toString(), exception.source());
        assertEquals(1, exception.line());
        assertEquals(1, exception.column());
        assertNull(exception.getCause());
    }

    /**
     * Token-count limits reject a valid-prefix Project under 64 MiB and resolve live parser coordinates.
     */
    @Test
    void tokenCountBeyondOwnedLimitReportsResourceFailure() throws Exception {
        Properties limits = loadResourceLimits();
        long maximumDocumentBytes = Long.parseLong(limits.getProperty("maximumDocumentBytes"));
        int maximumTokens = Integer.parseInt(limits.getProperty("maximumTokens"));
        int tokensPerNpc = 14;
        int npcEntries = (maximumTokens / tokensPerNpc) + 1;
        Path source = temporaryDirectory.resolve("resource-tokens-too-many.jbs2bg");
        try (BufferedWriter writer = Files.newBufferedWriter(source, StandardCharsets.UTF_8)) {
            writer.write("{\"SliderPresets\":{},\"CustomMorphTargets\":{},\"MorphedNPCs\":{\n");
            for (int index = 0; index < npcEntries; index++) {
                if (index > 0)
                    writer.write(",\n");
                writer.write("\"n\":{\"Mod\":\"m\",\"EditorId\":\"");
                writer.write(Integer.toString(index, 36));
                writer.write("\",\"Race\":\"r\",\"FormId\":\"1\",\"SliderPresets\":[]}");
            }
            writer.write("\n}}");
        }
        assertTrue(Files.size(source) < maximumDocumentBytes);

        ProjectJacksonAdapter.ProjectFormatException exception = assertThrows(
                ProjectJacksonAdapter.ProjectFormatException.class, () -> ProjectJacksonAdapter.read(source,
                        settings.snapshot()));

        assertEquals(ProjectDiagnosticCodes.PROJECT_JSON_RESOURCE_LIMIT, exception.code());
        assertTrue(exception.path().startsWith("/MorphedNPCs"), () -> "Unexpected path: " + exception.path());
        assertEquals(source.toAbsolutePath().normalize().toString(), exception.source());
        assertTrue(exception.line() > 1, () -> "Expected multi-line NPC coordinate, got line " + exception.line());
        assertTrue(exception.column() > 0 && exception.column() <= 100,
                () -> "Expected open-parser column within compact NPC line, got " + exception.column());
        assertNull(exception.getCause());
    }

    /**
     * UTF-8 byte limits reject supplementary text before a candidate can publish.
     */
    @Test
    void supplementaryStringBeyondOwnedUtf8LimitReportsResourceFailure() throws Exception {
        int maximumBytes = Integer.parseInt(loadResourceLimits().getProperty("maximumTextUtf8Bytes"));
        String oversizedName = "😀".repeat(maximumBytes / 4 + 1);
        Path source = temporaryDirectory.resolve("resource-string-too-long.jbs2bg");
        Files.writeString(source,
                "{\"SliderPresets\":{\"Wide\":{\"isUUNP\":false,\"SetSliders\":[{"
                        + "\"name\":\"" + oversizedName + "\",\"enabled\":true,\"valueSmall\":0,"
                        + "\"valueBig\":1,\"pctMin\":0,\"pctMax\":100}]}},"
                        + "\"CustomMorphTargets\":{},\"MorphedNPCs\":{}}");

        ProjectJacksonAdapter.ProjectFormatException exception = assertThrows(
                ProjectJacksonAdapter.ProjectFormatException.class, () -> ProjectJacksonAdapter.read(source,
                        settings.snapshot()));

        assertEquals(ProjectDiagnosticCodes.PROJECT_JSON_RESOURCE_LIMIT, exception.code());
        assertEquals("/SliderPresets/Wide/SetSliders/0/name", exception.path());
    }

    /**
     * UTF-8 byte limits reject supplementary Slider Preset member names even when UTF-16 length fits Jackson's cap.
     */
    @Test
    void supplementaryMemberNameBeyondOwnedUtf8LimitReportsResourceFailure() throws Exception {
        int maximumBytes = Integer.parseInt(loadResourceLimits().getProperty("maximumTextUtf8Bytes"));
        String oversizedName = "😀".repeat(maximumBytes / 4 + 1);
        assertTrue(oversizedName.length() <= maximumBytes);
        assertTrue(oversizedName.getBytes(StandardCharsets.UTF_8).length > maximumBytes);
        Path source = temporaryDirectory.resolve("resource-member-name-too-long.jbs2bg");
        Files.writeString(source,
                "{\"SliderPresets\":{\"" + oversizedName
                        + "\":{\"isUUNP\":false,\"SetSliders\":[]}},"
                        + "\"CustomMorphTargets\":{},\"MorphedNPCs\":{}}");

        ProjectJacksonAdapter.ProjectFormatException exception = assertThrows(
                ProjectJacksonAdapter.ProjectFormatException.class, () -> ProjectJacksonAdapter.read(source,
                        settings.snapshot()));

        assertEquals(ProjectDiagnosticCodes.PROJECT_JSON_RESOURCE_LIMIT, exception.code());
        assertTrue(exception.path().startsWith("/SliderPresets/"));
        assertEquals(source.toAbsolutePath().normalize().toString(), exception.source());
        assertTrue(exception.line() > 0);
        assertTrue(exception.column() > 0);
        assertNull(exception.getCause());
    }

    /**
     * Permanent invalid-fixture descriptor.
     */
    private record InvalidFixture(String fileName, String code, String path) {
        @Override
        public String toString () {
            return fileName;
        }
    }
}
