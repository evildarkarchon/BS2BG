package com.asdasfa.jbs2bg.data;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.asdasfa.jbs2bg.json.JacksonJson;
import com.asdasfa.jbs2bg.presentation.ProjectGeneratedOutput;
import com.asdasfa.jbs2bg.presentation.ProjectOutputFormatter;
import com.asdasfa.jbs2bg.project.ChangedOutcome;
import com.asdasfa.jbs2bg.project.ProjectOutcome;
import com.asdasfa.jbs2bg.project.ProjectSession;
import com.asdasfa.jbs2bg.project.ProjectSessions;
import com.asdasfa.jbs2bg.storage.DirectoryTransactionLock;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Locks paired production Settings semantics and their generated-output consumption.
 */
final class SettingsJacksonAdapterTest {
    private static final Path FIXTURE_ROOT = Path.of("test-resources", "json-oracles", "settings");

    /**
     * Reads one invalid Standard fixture with the permanent valid UUNP partner.
     */
    private static SettingsJacksonAdapter.SettingsFormatException assertFixtureFailure(String fixtureName) {
        SettingsJacksonAdapter.SettingsFormatException exception = assertThrows(
                SettingsJacksonAdapter.SettingsFormatException.class,
                () -> SettingsJacksonAdapter.readPair(fixture(fixtureName), fixture("uunp.json")));
        assertEquals(fixture(fixtureName).toString(), exception.source());
        return exception;
    }

    /**
     * Reads canonical fixture text as repository LF bytes so Git's Windows checkout policy cannot
     * turn a Settings whitespace choice into a platform-dependent test result.
     *
     * @throws IOException when the permanent fixture cannot be read
     */
    private static byte[] canonicalFixtureBytes(String name) throws IOException {
        return Files.readString(fixture(name))
                .replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Resolves one permanent Settings oracle from the repository fixture root.
     */
    private static Path fixture(String name) {
        return FIXTURE_ROOT.resolve(name);
    }

    /**
     * Assembles a unified prepared Settings journal holding both prior files as backups.
     */
    private static Path createInterruptedPairJournal(Path directory, String transactionName,
                                                     Path standard, Path uunp) throws IOException {
        Path transaction = Files.createDirectory(directory.resolve(transactionName));
        Files.writeString(transaction.resolve("owner"), "BS2BG Settings transaction: " + transactionName,
                StandardCharsets.UTF_8);
        Files.writeString(transaction.resolve("0.target"), "settings.json", StandardCharsets.UTF_8);
        Files.writeString(transaction.resolve("0.existing"), "settings.json", StandardCharsets.UTF_8);
        Files.move(standard, transaction.resolve("0.backup"));
        Files.writeString(transaction.resolve("1.target"), "settings_UUNP.json", StandardCharsets.UTF_8);
        Files.writeString(transaction.resolve("1.existing"), "settings_UUNP.json", StandardCharsets.UTF_8);
        Files.move(uunp, transaction.resolve("1.backup"));
        Files.write(transaction.resolve("prepared"), ByteBuffer.allocate(Integer.BYTES).putInt(2).array());
        return transaction;
    }

    /**
     * Publishes the validated pair through the production Settings seam and proves a later rejected pair cannot
     * replace either live profile.
     *
     * @param directory isolated working directory containing the two production filenames
     * @throws IOException when a permanent fixture cannot be copied into the isolated directory
     */
    @Test
    void productionLoadPublishesBothProfilesTogetherAndPreservesThemOnFailure(@TempDir Path directory)
            throws IOException {
        Settings store = new Settings(directory);
        Path standard = directory.resolve("settings.json");
        Path uunp = directory.resolve("settings_UUNP.json");
        Files.copy(fixture("standard.json"), standard);
        Files.copy(fixture("uunp.json"), uunp);

        Settings.Result loaded = store.reload();

        assertTrue(loaded.isSuccessful());
        assertEquals(List.of("/Defaults/Waist/FutureDefault", "/Future"),
                loaded.getDiagnostics().stream().map(Settings.Diagnostic::getPath).toList());
        assertEquals(2f, store.snapshot().standard().multiplier("Exponent"));
        assertEquals(2f, store.snapshot().uunp().multiplier("Arms"));
        assertTrue(store.snapshot().standard().isInverted("Waist"));

        Files.copy(fixture("duplicate-uunp.json"), uunp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Settings.Result rejected = store.reload();

        assertFalse(rejected.isSuccessful());
        Settings.Failure failure = rejected.getFailure().orElseThrow();
        assertEquals("SETTINGS_MEMBER_DUPLICATE", failure.getCode());
        assertEquals(uunp.toString(), failure.getSource());
        assertEquals("/Defaults/Arms/valueSmall", failure.getPath());
        assertEquals(2f, store.snapshot().standard().multiplier("Exponent"));
        assertEquals(2f, store.snapshot().uunp().multiplier("Arms"));
        assertTrue(store.snapshot().standard().isInverted("Waist"));
    }

    /**
     * Rejects every remaining required invalid-input family through the production seam while retaining both
     * previously published live profiles and their stable member paths.
     *
     * @param directory isolated production Settings directory
     * @throws IOException when permanent fixtures cannot be copied
     */
    @Test
    void productionLoadPreservesTheLivePairAcrossMalformedNonFiniteAndLimitedInputs(@TempDir Path directory)
            throws IOException {
        Settings store = new Settings(directory);
        Path standard = directory.resolve("settings.json");
        Files.copy(fixture("standard.json"), standard);
        Files.copy(fixture("uunp.json"), directory.resolve("settings_UUNP.json"));
        assertTrue(store.reload().isSuccessful());

        List<InvalidProductionFixture> invalidFixtures = List.of(
                new InvalidProductionFixture("non-finite.json", "SETTINGS_NUMBER_NON_FINITE",
                        "/Multipliers/Overflow"),
                new InvalidProductionFixture("malformed.json", "SETTINGS_JSON_MALFORMED", "/Multipliers"),
                new InvalidProductionFixture("resource-limit.json", "SETTINGS_RESOURCE_LIMIT", "/Future"));
        for (InvalidProductionFixture invalid : invalidFixtures) {
            Files.copy(fixture(invalid.name()), standard, java.nio.file.StandardCopyOption.REPLACE_EXISTING);

            Settings.Result rejected = store.reload();

            assertFalse(rejected.isSuccessful(), invalid.name());
            Settings.Failure failure = rejected.getFailure().orElseThrow();
            assertEquals(invalid.code(), failure.getCode(), invalid.name());
            assertEquals(invalid.path(), failure.getPath(), invalid.name());
            assertEquals(2f, store.snapshot().standard().multiplier("Exponent"), invalid.name());
            assertEquals(2f, store.snapshot().uunp().multiplier("Arms"), invalid.name());
            assertTrue(store.snapshot().standard().isInverted("Waist"), invalid.name());
        }
    }

    /**
     * A nonexistent working directory is classified structurally as lock acquisition, not by message text.
     */
    @Test
    void missingWorkingDirectoryProducesTheOwnedLockFailure(@TempDir Path directory) {
        Path missing = directory.resolve("missing");

        Settings.Result rejected = new Settings(missing).reload();

        assertFalse(rejected.isSuccessful());
        Settings.Failure failure = rejected.getFailure().orElseThrow();
        assertEquals("SETTINGS_LOCK_FAILED", failure.getCode());
        assertEquals(missing.toString(), failure.getSource());
        assertEquals("/", failure.getPath());
    }

    /**
     * Creates the accepted built-in profiles only when the working directory has no Settings sources, then
     * verifies that both production filenames contain the adapter's canonical bytes.
     *
     * @param directory isolated empty working directory
     * @throws IOException when the published pair cannot be inspected
     */
    @Test
    void missingSettingsAreCreatedAsOneCanonicalPair(@TempDir Path directory) throws IOException {
        Settings store = new Settings(directory);
        Settings.Result result = store.reload();

        assertTrue(result.isSuccessful());
        Path standard = directory.resolve("settings.json");
        Path uunp = directory.resolve("settings_UUNP.json");
        SettingsJacksonAdapter.ReadResult read = SettingsJacksonAdapter.readPair(standard, uunp);
        SettingsJacksonAdapter.SettingsPairBytes canonical = SettingsJacksonAdapter.writePair(read.snapshot());
        assertArrayEquals(canonical.standardUtf8(), Files.readAllBytes(standard));
        assertArrayEquals(canonical.uunpUtf8(), Files.readAllBytes(uunp));
        assertEquals(20, store.snapshot().standard().defaultSmallPercentage("Breasts"));
        assertEquals(100, store.snapshot().uunp().defaultSmallPercentage("Breasts"));
        try (var entries = Files.list(directory)) {
            assertTrue(entries.noneMatch(path -> path.getFileName().toString().startsWith(".bs2bg-settings-")));
        }
    }

    /**
     * Simulates a process stop after the Standard replacement was installed and requires startup to restore the
     * complete prior pair before parsing or publishing live values.
     *
     * @param directory isolated working directory containing the interrupted transaction
     * @throws IOException when the interrupted state cannot be assembled or inspected
     */
    @Test
    void interruptedPublicationRecoversThePriorPairBeforeLoading(@TempDir Path directory) throws IOException {
        Settings store = new Settings(directory);
        Path standard = directory.resolve("settings.json");
        Path uunp = directory.resolve("settings_UUNP.json");
        Files.copy(fixture("standard.json"), standard);
        Files.copy(fixture("uunp.json"), uunp);
        byte[] priorStandard = Files.readAllBytes(standard);
        byte[] priorUunp = Files.readAllBytes(uunp);
        Path transaction = createInterruptedPairJournal(directory, ".bs2bg-settings-stage-interrupted",
                standard, uunp);
        Files.copy(fixture("standard.canonical.json"), standard);

        Settings.Result result = store.reload();

        assertTrue(result.isSuccessful());
        assertEquals("SETTINGS_PUBLICATION_RECOVERED", result.getDiagnostics().getFirst().getCode());
        assertArrayEquals(priorStandard, Files.readAllBytes(standard));
        assertArrayEquals(priorUunp, Files.readAllBytes(uunp));
        assertFalse(Files.exists(transaction));
        assertEquals(2f, store.snapshot().uunp().multiplier("Arms"));
    }

    /**
     * Retains a valid legacy Standard document, supplies the accepted built-in UUNP profile, and republishes
     * both canonical documents when only one production source exists.
     *
     * @param directory isolated working directory with only the Standard source
     * @throws IOException when the legacy source cannot be copied or the published pair cannot be inspected
     */
    @Test
    void oneMissingProfileUsesItsBuiltInDefaultAndRepublishesTheCompletePair(@TempDir Path directory)
            throws IOException {
        Settings store = new Settings(directory);
        Path standard = directory.resolve("settings.json");
        Path uunp = directory.resolve("settings_UUNP.json");
        Files.copy(fixture("standard.json"), standard);

        Settings.Result result = store.reload();

        assertTrue(result.isSuccessful());
        assertTrue(Files.isRegularFile(uunp));
        assertEquals(2f, store.snapshot().standard().multiplier("Exponent"));
        assertEquals(1f, store.snapshot().uunp().multiplier("Arms"));
        assertEquals(100, store.snapshot().uunp().defaultSmallPercentage("Arms"));
        SettingsJacksonAdapter.ReadResult published = SettingsJacksonAdapter.readPair(standard, uunp);
        SettingsJacksonAdapter.SettingsPairBytes canonical = SettingsJacksonAdapter.writePair(published.snapshot());
        assertArrayEquals(canonical.standardUtf8(), Files.readAllBytes(standard));
        assertArrayEquals(canonical.uunpUtf8(), Files.readAllBytes(uunp));
    }

    /**
     * Prevents callers from mutating either defaults collection outside the validated paired publication seam.
     *
     * @param directory isolated valid Settings pair
     * @throws IOException when permanent fixtures cannot be copied
     */
    @Test
    void publishedDefaultsCannotBeMutatedOutsideThePairedSettingsSeam(@TempDir Path directory)
            throws IOException {
        Settings store = new Settings(directory);
        Files.copy(fixture("standard.json"), directory.resolve("settings.json"));
        Files.copy(fixture("uunp.json"), directory.resolve("settings_UUNP.json"));
        assertTrue(store.reload().isSuccessful());

        assertThrows(UnsupportedOperationException.class, () -> store.snapshot().standard().defaults().clear());
        assertThrows(UnsupportedOperationException.class, () -> store.snapshot().uunp().defaults().clear());
        assertEquals(0, store.snapshot().standard().defaultSmallPercentage("Waist"));
        assertEquals(100, store.snapshot().uunp().defaultSmallPercentage("Arms"));
    }

    /**
     * Loads legacy Settings through the production seam and proves their defaults, multipliers, and inversion
     * choices reach the generated Templates output consumed by the application.
     *
     * @param directory isolated working directory containing the two legacy Settings fixtures
     * @throws IOException when the fixtures cannot be copied
     */
    @Test
    void productionSettingsDriveLegacyProjectOutput(@TempDir Path directory) throws IOException {
        Settings store = new Settings(directory);
        Files.copy(fixture("standard.json"), directory.resolve("settings.json"));
        Files.copy(fixture("uunp.json"), directory.resolve("settings_UUNP.json"));
        assertTrue(store.reload().isSuccessful());
        ProjectSession session = ProjectSessions.create(store::snapshot);

        ProjectOutcome opened = session.open(Path.of("test-resources", "projects",
                "legacy-project-semantics.jbs2bg"));
        ProjectGeneratedOutput output = ProjectOutputFormatter.generate(opened.getSnapshot(), store.snapshot(), false);

        assertInstanceOf(ChangedOutcome.class, opened);
        assertEquals("CBBE Curvy=Waist@0.74:0.26, Ångström/形@0.0",
                output.getTemplateLinesByPresetName().get("CBBE Curvy"));
        assertEquals("UUNP Athletic=Arms@0.25:0.75",
                output.getTemplateLinesByPresetName().get("UUNP Athletic"));
    }

    /**
     * Workbench-authored Settings replace the pair atomically, become the live immutable snapshot, and immediately
     * affect generated output through the same public Settings seam used after restart.
     *
     * @param directory isolated production Settings directory
     * @throws IOException when permanent fixtures cannot be copied
     */
    @Test
    void workbenchSettingsPersistAsOnePairAndImmediatelyAffectOutput(@TempDir Path directory) throws IOException {
        Settings store = new Settings(directory);
        Files.copy(fixture("standard.json"), directory.resolve("settings.json"));
        Files.copy(fixture("uunp.json"), directory.resolve("settings_UUNP.json"));
        assertTrue(store.reload().isSuccessful());
        Settings.Snapshot loaded = store.snapshot();
        LinkedHashMap<String, Float> standardMultipliers =
                new LinkedHashMap<>(loaded.standard().multipliers());
        standardMultipliers.put("Waist", 2f);
        Settings.Profile editedStandard = new Settings.Profile(loaded.standard().defaults(),
                standardMultipliers, loaded.standard().inverted());

        Settings.Result persisted = store.persist(new Settings.Snapshot(editedStandard, loaded.uunp()));

        assertTrue(persisted.isSuccessful());
        assertTrue(persisted.getDiagnostics().isEmpty());
        assertEquals(2f, store.snapshot().standard().multiplier("Waist"));
        ProjectSession session = ProjectSessions.create(store::snapshot);
        ProjectOutcome opened = session.open(Path.of("test-resources", "projects",
                "legacy-project-semantics.jbs2bg"));
        assertEquals("CBBE Curvy=Waist@1.48:0.52, Ångström/形@0.0",
                ProjectOutputFormatter.generate(opened.getSnapshot(), store.snapshot(), false)
                        .getTemplateLinesByPresetName().get("CBBE Curvy"));

        assertTrue(store.reload().isSuccessful());
        assertEquals(2f, store.snapshot().standard().multipliers().get("Waist"));
        assertEquals("CBBE Curvy=Waist@1.48:0.52, Ångström/形@0.0",
                ProjectOutputFormatter.generate(opened.getSnapshot(), store.snapshot(), false)
                        .getTemplateLinesByPresetName().get("CBBE Curvy"));
    }

    /** A failed lock release after disk commit still makes the replacement pair live and reports cleanup trouble. */
    @Test
    void postCommitLockReleaseFailureKeepsCommittedSettingsLive(@TempDir Path directory) throws IOException {
        Files.copy(fixture("standard.json"), directory.resolve("settings.json"));
        Files.copy(fixture("uunp.json"), directory.resolve("settings_UUNP.json"));
        AtomicBoolean failRelease = new AtomicBoolean();
        Settings store = new Settings(directory, lock -> {
            lock.close();
            if (failRelease.get())
                throw new IOException("injected post-commit lock release failure");
        });
        assertTrue(store.reload().isSuccessful());
        Settings.Snapshot loaded = store.snapshot();
        LinkedHashMap<String, Float> multipliers = new LinkedHashMap<>(loaded.standard().multipliers());
        multipliers.put("Waist", 7f);
        Settings.Snapshot replacement = new Settings.Snapshot(new Settings.Profile(
                loaded.standard().defaults(), multipliers, loaded.standard().inverted()), loaded.uunp());
        failRelease.set(true);

        Settings.Result result = store.persist(replacement);

        assertTrue(result.isSuccessful());
        assertEquals("SETTINGS_LOCK_RELEASE_FAILED", result.getDiagnostics().getLast().getCode());
        assertEquals(7f, store.snapshot().standard().multiplier("Waist"));
        assertEquals(7f, SettingsJacksonAdapter.readPair(directory.resolve("settings.json"),
                directory.resolve("settings_UUNP.json")).snapshot().standard().multipliers().get("Waist"));
    }

    /** Cancellation of a clean paired read reaches the commit callback once without changing live or disk state. */
    @Test
    void cancelledExistingPairInitializationLeavesPriorSettingsLive(@TempDir Path directory) throws IOException {
        Settings store = new Settings(directory);
        Files.copy(fixture("standard.json"), directory.resolve("settings.json"));
        Files.copy(fixture("uunp.json"), directory.resolve("settings_UUNP.json"));
        assertTrue(store.reload().isSuccessful());
        Settings.Snapshot before = store.snapshot();
        byte[] standardBefore = Files.readAllBytes(directory.resolve("settings.json"));
        byte[] uunpBefore = Files.readAllBytes(directory.resolve("settings_UUNP.json"));
        AtomicInteger admissions = new AtomicInteger();

        assertThrows(CancellationException.class, () -> store.reload(() -> {
            admissions.incrementAndGet();
            return false;
        }));

        assertEquals(1, admissions.get());
        assertEquals(before, store.snapshot());
        assertArrayEquals(standardBefore, Files.readAllBytes(directory.resolve("settings.json")));
        assertArrayEquals(uunpBefore, Files.readAllBytes(directory.resolve("settings_UUNP.json")));
    }

    /** Cancellation before first-run pair creation leaves both production Settings files absent. */
    @Test
    void cancelledFirstRunInitializationDoesNotCreateSettingsPair(@TempDir Path directory) {
        Settings store = new Settings(directory);
        Settings.Snapshot before = store.snapshot();
        AtomicInteger admissions = new AtomicInteger();

        assertThrows(CancellationException.class, () -> store.reload(() -> {
            admissions.incrementAndGet();
            return false;
        }));

        assertEquals(1, admissions.get());
        assertEquals(before, store.snapshot());
        assertFalse(Files.exists(directory.resolve("settings.json")));
        assertFalse(Files.exists(directory.resolve("settings_UUNP.json")));
    }

    /** Cancellation before owned recovery leaves its interrupted journal and partial files untouched. */
    @Test
    void cancelledRecoveryDoesNotRollbackOrDeleteTheJournal(@TempDir Path directory) throws IOException {
        Settings store = new Settings(directory);
        Path standard = directory.resolve("settings.json");
        Path uunp = directory.resolve("settings_UUNP.json");
        Files.copy(fixture("standard.json"), standard);
        Files.copy(fixture("uunp.json"), uunp);
        assertTrue(store.reload().isSuccessful());
        Settings.Snapshot before = store.snapshot();
        Path transaction = createInterruptedPairJournal(directory, ".bs2bg-settings-stage-interrupted",
                standard, uunp);
        Files.copy(fixture("standard.canonical.json"), standard);
        byte[] partialStandard = Files.readAllBytes(standard);
        AtomicInteger admissions = new AtomicInteger();

        assertThrows(CancellationException.class, () -> store.reload(() -> {
            admissions.incrementAndGet();
            return false;
        }));

        assertEquals(1, admissions.get());
        assertEquals(before, store.snapshot());
        assertArrayEquals(partialStandard, Files.readAllBytes(standard));
        assertFalse(Files.exists(uunp));
        assertTrue(Files.isRegularFile(transaction.resolve("0.backup")));
        assertTrue(Files.isRegularFile(transaction.resolve("1.backup")));
    }

    /** First-run disk commit remains successful and live when releasing its lock reports a later failure. */
    @Test
    void firstRunInitializationPublishesAfterPostCommitLockReleaseFailure(@TempDir Path directory) {
        Settings store = new Settings(directory, lock -> {
            lock.close();
            throw new IOException("injected post-commit lock release failure");
        });

        Settings.Result result = store.reload();

        assertTrue(result.isSuccessful());
        assertEquals("SETTINGS_LOCK_RELEASE_FAILED", result.getDiagnostics().getLast().getCode());
        assertTrue(Files.isRegularFile(directory.resolve("settings.json")));
        assertTrue(Files.isRegularFile(directory.resolve("settings_UUNP.json")));
        assertEquals(20, store.snapshot().standard().defaultSmallPercentage("Breasts"));
    }

    /** A failed pair read followed by lock-close trouble cannot replace the prior live Settings value. */
    @Test
    void preCommitInitializationFailureRetainsPriorLiveSettings(@TempDir Path directory) throws IOException {
        Files.writeString(directory.resolve("settings.json"), "{");
        Files.copy(fixture("uunp.json"), directory.resolve("settings_UUNP.json"));
        Settings store = new Settings(directory, lock -> {
            lock.close();
            throw new IOException("injected pre-commit lock release failure");
        });
        Settings.Snapshot before = store.snapshot();

        Settings.Result result = store.reload();

        assertFalse(result.isSuccessful());
        assertEquals(before, store.snapshot());
        assertEquals("{", Files.readString(directory.resolve("settings.json")));
    }

    /** A Workbench save fails immediately when another writer owns the pair lock and retains the live snapshot. */
    @Test
    void workbenchSettingsPersistenceDoesNotBlockBehindAnotherWriter(@TempDir Path directory) throws IOException {
        Settings store = new Settings(directory);
        assertTrue(store.reload().isSuccessful());
        Settings.Snapshot before = store.snapshot();

        Settings.Result result;
        try (DirectoryTransactionLock lock = SettingsPairPublisher.acquire(directory)) {
            assertNotNull(lock);
            result = store.persist(before);
        }

        assertFalse(result.isSuccessful());
        assertEquals("SETTINGS_LOCK_FAILED", result.getFailure().orElseThrow().getCode());
        assertEquals(before, store.snapshot());
    }

    /**
     * Verifies paired semantics, forward-compatible warnings, float conversion, and first-entry deduplication.
     */
    @Test
    void pairedFixtureProducesOneDetachedReadResultWithDefaultsWarningsAndDeduplication() {
        SettingsJacksonAdapter.ReadResult read = SettingsJacksonAdapter.readPair(
                fixture("standard.json"), fixture("uunp.json"));
        Settings.Snapshot snapshot = read.snapshot();

        assertEquals(0f, snapshot.standard().defaults().get("Waist").valueSmall());
        assertEquals(1f, snapshot.standard().defaults().get("Waist").valueBig());
        assertEquals(Float.intBitsToFloat(0x80000000),
                snapshot.standard().multipliers().get("SignedZero"));
        assertEquals(2f, snapshot.standard().multipliers().get("Exponent"));
        assertEquals(0f, snapshot.standard().multipliers().get("Underflow"));
        assertEquals(0.5f, snapshot.standard().defaults().get("Ångström/形").valueSmall());
        assertEquals(List.of("Waist", "Ångström/形"), snapshot.standard().inverted());
        assertEquals(List.of("/Defaults/Waist/FutureDefault", "/Future"),
                read.diagnostics().stream().map(Settings.Diagnostic::getPath).toList());
        assertEquals(List.of("SETTINGS_MEMBER_UNKNOWN", "SETTINGS_MEMBER_UNKNOWN"),
                read.diagnostics().stream().map(Settings.Diagnostic::getCode).toList());
        assertEquals(2f, snapshot.uunp().multipliers().get("Arms"));
    }

    /**
     * Freezes the Settings writer's canonical UTF-8 bytes for both Settings Profiles and verifies that
     * callers cannot mutate the pair after construction.
     *
     * @throws IOException when a permanent fixture cannot be read
     */
    @Test
    void canonicalPairWritingMatchesPermanentGoldensAndDefensivelyOwnsBytes() throws IOException {
        SettingsJacksonAdapter.ReadResult read = SettingsJacksonAdapter.readPair(
                fixture("standard.json"), fixture("uunp.json"));

        SettingsJacksonAdapter.SettingsPairBytes encoded = SettingsJacksonAdapter.writePair(read.snapshot());

        byte[] expectedStandard = canonicalFixtureBytes("standard.canonical.json");
        byte[] expectedUunp = canonicalFixtureBytes("uunp.canonical.json");
        assertArrayEquals(expectedStandard, encoded.standardUtf8());
        assertArrayEquals(expectedUunp, encoded.uunpUtf8());
        byte[] exposed = encoded.standardUtf8();
        exposed[0] = '[';
        assertArrayEquals(expectedStandard, encoded.standardUtf8());
    }

    /**
     * Rejects duplicate fixed fields and dynamic slider keys at their stable member paths.
     */
    @Test
    void duplicateFixedAndDynamicMembersAreRejected() {
        SettingsJacksonAdapter.SettingsFormatException fixed = assertThrows(
                SettingsJacksonAdapter.SettingsFormatException.class,
                () -> SettingsJacksonAdapter.readPair(fixture("standard.json"), fixture("duplicate-uunp.json")));
        assertEquals("SETTINGS_MEMBER_DUPLICATE", fixed.code());
        assertEquals("/Defaults/Arms/valueSmall", fixed.path());

        SettingsJacksonAdapter.SettingsFormatException dynamic = assertThrows(
                SettingsJacksonAdapter.SettingsFormatException.class,
                () -> SettingsJacksonAdapter.readPair(fixture("duplicate-dynamic.json"), fixture("uunp.json")));
        assertEquals("SETTINGS_MEMBER_DUPLICATE", dynamic.code());
        assertEquals("/Defaults/Arms", dynamic.path());
    }

    /**
     * Rejects finite-conversion overflow while retaining an actionable source, path, and coordinates.
     */
    @Test
    void nonFiniteFloatConversionIsRejected() {
        SettingsJacksonAdapter.SettingsFormatException exception = assertFixtureFailure("non-finite.json");

        assertEquals("SETTINGS_NUMBER_NON_FINITE", exception.code());
        assertEquals("/Multipliers/Overflow", exception.path());
        assertTrue(exception.line() > 0);
        assertTrue(exception.column() > 0);
    }

    /**
     * Translates malformed syntax and owned stream-limit failures without exposing Jackson exceptions.
     */
    @Test
    void malformedAndResourceLimitFixturesProduceStableDiagnostics() {
        SettingsJacksonAdapter.SettingsFormatException malformed = assertFixtureFailure("malformed.json");
        assertEquals("SETTINGS_JSON_MALFORMED", malformed.code());
        assertEquals("/Multipliers", malformed.path());
        assertTrue(malformed.line() > 0);
        assertTrue(malformed.column() > 0);
        assertTrue(malformed.getCause() == null
                || !malformed.getCause().getClass().getName().startsWith("tools.jackson"));

        SettingsJacksonAdapter.SettingsFormatException limited = assertFixtureFailure("resource-limit.json");
        assertEquals("SETTINGS_RESOURCE_LIMIT", limited.code());
        assertEquals("/Future", limited.path());
        assertTrue(limited.line() > 0);
        assertTrue(limited.column() > 0);
    }

    /**
     * Rejects a numeric lexeme past the owned 128-character limit at its exact multiplier member path
     * without leaking Jackson exceptions.
     *
     * @param directory isolated directory for the overlong-number Settings source
     * @throws IOException when the temporary Settings source cannot be written
     */
    @Test
    void numericLexemeBeyondOwnedLimitIsRejectedThroughPairedReader(@TempDir Path directory) throws IOException {
        Path source = directory.resolve("long-number-settings.json");
        Files.writeString(source,
                "{\"Defaults\":{},\"Multipliers\":{\"Long\":" + "1".repeat(129) + "},\"Inverted\":[]}",
                StandardCharsets.UTF_8);

        SettingsJacksonAdapter.SettingsFormatException exception = assertThrows(
                SettingsJacksonAdapter.SettingsFormatException.class,
                () -> SettingsJacksonAdapter.readPair(source, fixture("uunp.json")));

        assertEquals("SETTINGS_RESOURCE_LIMIT", exception.code());
        assertEquals(source.toString(), exception.source());
        assertEquals("/Multipliers/Long", exception.path());
        assertTrue(exception.line() > 0);
        assertTrue(exception.column() > 0);
        assertNull(exception.getCause());
    }

    /**
     * Rejects an oversized source from metadata before whole-file allocation can
     * surface an {@link OutOfMemoryError} outside the Settings diagnostic seam.
     *
     * @param directory isolated directory for the sparse oversized source
     * @throws IOException when the sparse source cannot be created
     */
    @Test
    void oversizedSettingsSourceIsRejectedBeforeWholeFileAllocation(@TempDir Path directory) throws IOException {
        Path source = directory.resolve("oversized-settings.json");
        try (FileChannel channel = FileChannel.open(source, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            channel.position((long) Integer.MAX_VALUE);
            channel.write(ByteBuffer.wrap(new byte[]{0}));
        }

        Throwable failure = assertThrows(Throwable.class,
                () -> SettingsJacksonAdapter.read(source, new java.util.ArrayList<>()));
        SettingsJacksonAdapter.SettingsFormatException exception = assertInstanceOf(
                SettingsJacksonAdapter.SettingsFormatException.class, failure);

        assertEquals("SETTINGS_RESOURCE_LIMIT", exception.code());
        assertEquals("/", exception.path());
        assertEquals(1, exception.line());
        assertEquals(1, exception.column());
    }

    /**
     * Rejects a sparse Settings Profile exactly one byte past the owned eight-MiB document limit through
     * the paired reader seam without leaking Jackson exceptions.
     *
     * @param directory isolated directory for the exact-boundary sparse Settings source
     * @throws IOException when the sparse source cannot be created
     */
    @Test
    void documentOneByteBeyondSettingsLimitIsRejectedThroughPairedReader(@TempDir Path directory) throws IOException {
        Path source = directory.resolve("exact-oversized-settings.json");
        try (FileChannel channel = FileChannel.open(source, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            channel.position(JacksonJson.settingsMaximumDocumentBytes());
            channel.write(ByteBuffer.wrap(new byte[]{0}));
        }
        assertEquals(JacksonJson.settingsMaximumDocumentBytes() + 1L, Files.size(source));

        SettingsJacksonAdapter.SettingsFormatException exception = assertThrows(
                SettingsJacksonAdapter.SettingsFormatException.class,
                () -> SettingsJacksonAdapter.readPair(source, fixture("uunp.json")));

        assertEquals("SETTINGS_RESOURCE_LIMIT", exception.code());
        assertEquals(source.toString(), exception.source());
        assertEquals("/", exception.path());
        assertEquals(1, exception.line());
        assertEquals(1, exception.column());
        assertNull(exception.getCause());
    }

    /**
     * Rejects a Settings Profile exceeding the owned 500,000-token limit while skipping an unknown root
     * member, resolving one-based coordinates through {@code JacksonJson.bestLocation} without leaking Jackson.
     *
     * @param directory isolated directory for the over-token Settings source
     * @throws IOException when the temporary Settings source cannot be written
     */
    @Test
    void tokenCountBeyondSettingsLimitIsRejectedThroughPairedReader(@TempDir Path directory) throws IOException {
        Path source = directory.resolve("too-many-tokens-settings.json");
        Files.writeString(source,
                "{\"Defaults\":{},\"Multipliers\":{},\"Inverted\":[],\"Future\":[" + "0,".repeat(500_000) + "0]}",
                StandardCharsets.UTF_8);

        SettingsJacksonAdapter.SettingsFormatException exception = assertThrows(
                SettingsJacksonAdapter.SettingsFormatException.class,
                () -> SettingsJacksonAdapter.readPair(source, fixture("uunp.json")));

        assertEquals("SETTINGS_RESOURCE_LIMIT", exception.code());
        assertEquals(source.toString(), exception.source());
        assertEquals("/Future", exception.path());
        assertTrue(exception.line() > 0);
        assertTrue(exception.column() > 0);
        assertNull(exception.getCause());
    }

    /**
     * Rejects 4-byte supplementary UTF-8 text past the one-MiB byte limit even when its UTF-16 code-unit
     * length stays within Jackson's decoded length bound, for both member names and inverted string values.
     *
     * @param directory isolated directory for the supplementary UTF-8 Settings sources
     * @throws IOException when the temporary Settings sources cannot be written
     */
    @Test
    void supplementaryUtf8TextBeyondOwnedLimitIsRejectedThroughPairedReader(@TempDir Path directory)
            throws IOException {
        String oversizedUtf8 = "😀".repeat(262_145);
        assertTrue(oversizedUtf8.length() <= 1024 * 1024);
        assertTrue(oversizedUtf8.getBytes(StandardCharsets.UTF_8).length > 1024 * 1024);

        Path multiplierNameSource = directory.resolve("wide-multiplier-name-settings.json");
        Files.writeString(multiplierNameSource,
                "{\"Defaults\":{},\"Multipliers\":{\"" + oversizedUtf8 + "\":1},\"Inverted\":[]}",
                StandardCharsets.UTF_8);

        SettingsJacksonAdapter.SettingsFormatException memberFailure = assertThrows(
                SettingsJacksonAdapter.SettingsFormatException.class,
                () -> SettingsJacksonAdapter.readPair(multiplierNameSource, fixture("uunp.json")));

        assertEquals("SETTINGS_RESOURCE_LIMIT", memberFailure.code());
        assertEquals(multiplierNameSource.toString(), memberFailure.source());
        assertEquals("/Multipliers", memberFailure.path());
        assertTrue(memberFailure.line() > 0);
        assertTrue(memberFailure.column() > 0);
        assertNull(memberFailure.getCause());

        Path invertedValueSource = directory.resolve("wide-inverted-value-settings.json");
        Files.writeString(invertedValueSource,
                "{\"Defaults\":{},\"Multipliers\":{},\"Inverted\":[\"" + oversizedUtf8 + "\"]}",
                StandardCharsets.UTF_8);

        SettingsJacksonAdapter.SettingsFormatException stringFailure = assertThrows(
                SettingsJacksonAdapter.SettingsFormatException.class,
                () -> SettingsJacksonAdapter.readPair(invertedValueSource, fixture("uunp.json")));

        assertEquals("SETTINGS_RESOURCE_LIMIT", stringFailure.code());
        assertEquals(invertedValueSource.toString(), stringFailure.source());
        assertEquals("/Inverted/0", stringFailure.path());
        assertTrue(stringFailure.line() > 0);
        assertTrue(stringFailure.column() > 0);
        assertNull(stringFailure.getCause());
    }

    /**
     * Rejects trailing JSON tokens after one complete Settings Profile document at the root path without
     * leaking Jackson exceptions.
     *
     * @param directory isolated directory for the trailing-data Settings source
     * @throws IOException when the temporary Settings source cannot be written
     */
    @Test
    void trailingDataAfterCompleteSettingsProfileIsRejectedThroughPairedReader(@TempDir Path directory)
            throws IOException {
        Path source = directory.resolve("trailing-data-settings.json");
        Files.writeString(source, "{\"Defaults\":{},\"Multipliers\":{},\"Inverted\":[]} {}",
                StandardCharsets.UTF_8);

        SettingsJacksonAdapter.SettingsFormatException exception = assertThrows(
                SettingsJacksonAdapter.SettingsFormatException.class,
                () -> SettingsJacksonAdapter.readPair(source, fixture("uunp.json")));

        assertEquals("SETTINGS_TRAILING_DATA", exception.code());
        assertEquals(source.toString(), exception.source());
        assertEquals("/", exception.path());
        assertTrue(exception.line() > 0);
        assertTrue(exception.column() > 0);
        assertNull(exception.getCause());
    }

    /**
     * A source that grows after metadata inspection is consumed only through the first byte past the document limit.
     */
    @Test
    void growingSettingsStreamIsRejectedAtTheBound() {
        int maximum = Math.toIntExact(JacksonJson.settingsMaximumDocumentBytes());
        long[] consumed = {0};
        InputStream growingSource = new InputStream() {
            private long remaining = maximum + 8192L;

            @Override
            public int read() {
                if (remaining == 0)
                    return -1;
                remaining--;
                consumed[0]++;
                return ' ';
            }

            @Override
            public int read(byte[] target, int offset, int length) {
                if (remaining == 0)
                    return -1;
                int count = (int) Math.min(remaining, length);
                Arrays.fill(target, offset, offset + count, (byte) ' ');
                remaining -= count;
                consumed[0] += count;
                return count;
            }
        };

        SettingsJacksonAdapter.SettingsFormatException exception = assertThrows(
                SettingsJacksonAdapter.SettingsFormatException.class,
                () -> SettingsJacksonAdapter.readBounded(Path.of("growing-settings.json"), growingSource));

        assertEquals("SETTINGS_RESOURCE_LIMIT", exception.code());
        assertEquals(maximum + 1L, consumed[0]);
    }

    /**
     * Rejects every persisted slider-name position that the Settings reader would
     * reject at its shared one-MiB UTF-8 text boundary.
     */
    @Test
    void writerRejectsOversizedSliderNamesThatCannotBeReopened() {
        String oversizedName = "x".repeat(1024 * 1024 + 1);
        Settings.Profile empty = Settings.Profile.empty();
        Settings.Profile oversizedDefault = new Settings.Profile(
                Map.of(oversizedName, new Settings.DefaultSliderValue(0f, 1f)), Map.of(), List.of());
        Settings.Profile oversizedMultiplier = new Settings.Profile(
                Map.of(), Map.of(oversizedName, Float.valueOf(1f)), List.of());
        Settings.Profile oversizedInverted = new Settings.Profile(
                Map.of(), Map.of(), List.of(oversizedName));

        SettingsJacksonAdapter.SettingsFormatException defaultFailure = assertThrows(
                SettingsJacksonAdapter.SettingsFormatException.class,
                () -> SettingsJacksonAdapter.writePair(new Settings.Snapshot(oversizedDefault, empty)));
        SettingsJacksonAdapter.SettingsFormatException multiplierFailure = assertThrows(
                SettingsJacksonAdapter.SettingsFormatException.class,
                () -> SettingsJacksonAdapter.writePair(new Settings.Snapshot(oversizedMultiplier, empty)));
        SettingsJacksonAdapter.SettingsFormatException invertedFailure = assertThrows(
                SettingsJacksonAdapter.SettingsFormatException.class,
                () -> SettingsJacksonAdapter.writePair(new Settings.Snapshot(oversizedInverted, empty)));

        assertEquals("SETTINGS_RESOURCE_LIMIT", defaultFailure.code());
        assertEquals("SETTINGS_RESOURCE_LIMIT", multiplierFailure.code());
        assertEquals("SETTINGS_RESOURCE_LIMIT", invertedFailure.code());
        assertEquals("/Inverted/0", invertedFailure.path());
    }

    /**
     * Rejects 4-byte supplementary UTF-8 slider names past the one-MiB UTF-8 byte limit on write across
     * Defaults, Multipliers, and Inverted even while UTF-16 length remains within one MiB.
     */
    @Test
    void writerRejectsSupplementaryUtf8SliderNamesBeyondOwnedByteLimit() {
        String oversizedUtf8 = "😀".repeat(262_145);
        assertTrue(oversizedUtf8.length() <= 1024 * 1024);
        assertTrue(oversizedUtf8.getBytes(StandardCharsets.UTF_8).length > 1024 * 1024);
        Settings.Profile empty = Settings.Profile.empty();
        Settings.Profile oversizedDefault = new Settings.Profile(
                Map.of(oversizedUtf8, new Settings.DefaultSliderValue(0f, 1f)), Map.of(), List.of());
        Settings.Profile oversizedMultiplier = new Settings.Profile(
                Map.of(), Map.of(oversizedUtf8, Float.valueOf(1f)), List.of());
        Settings.Profile oversizedInverted = new Settings.Profile(
                Map.of(), Map.of(), List.of(oversizedUtf8));

        SettingsJacksonAdapter.SettingsFormatException defaultFailure = assertThrows(
                SettingsJacksonAdapter.SettingsFormatException.class,
                () -> SettingsJacksonAdapter.writePair(new Settings.Snapshot(oversizedDefault, empty)));
        SettingsJacksonAdapter.SettingsFormatException multiplierFailure = assertThrows(
                SettingsJacksonAdapter.SettingsFormatException.class,
                () -> SettingsJacksonAdapter.writePair(new Settings.Snapshot(oversizedMultiplier, empty)));
        SettingsJacksonAdapter.SettingsFormatException invertedFailure = assertThrows(
                SettingsJacksonAdapter.SettingsFormatException.class,
                () -> SettingsJacksonAdapter.writePair(new Settings.Snapshot(oversizedInverted, empty)));

        assertEquals("SETTINGS_RESOURCE_LIMIT", defaultFailure.code());
        assertEquals("/Defaults/" + oversizedUtf8, defaultFailure.path());
        assertNull(defaultFailure.getCause());
        assertEquals("SETTINGS_RESOURCE_LIMIT", multiplierFailure.code());
        assertEquals("/Multipliers/" + oversizedUtf8, multiplierFailure.path());
        assertNull(multiplierFailure.getCause());
        assertEquals("SETTINGS_RESOURCE_LIMIT", invertedFailure.code());
        assertEquals("/Inverted/0", invertedFailure.path());
        assertNull(invertedFailure.getCause());
    }

    /**
     * Rejects a canonical Settings Profile whose individually valid names collectively
     * exceed the Settings reader's eight-MiB document boundary.
     */
    @Test
    void writerRejectsDocumentLargerThanReaderLimit() {
        Map<String, Settings.DefaultSliderValue> defaults = new LinkedHashMap<>();
        String nameSuffix = "x".repeat(1024 * 1024 - 2);
        for (int index = 0; index < 9; index++)
            defaults.put(index + nameSuffix, new Settings.DefaultSliderValue(0f, 1f));
        Settings.Profile oversized = new Settings.Profile(defaults, Map.of(), List.of());
        Settings.Profile empty = Settings.Profile.empty();

        SettingsJacksonAdapter.SettingsFormatException exception = assertThrows(
                SettingsJacksonAdapter.SettingsFormatException.class,
                () -> SettingsJacksonAdapter.writePair(new Settings.Snapshot(oversized, empty)));

        assertEquals("SETTINGS_RESOURCE_LIMIT", exception.code());
        assertEquals("/", exception.path());
    }

    /**
     * Treats the pair as the atomic publication value: a later failed construction cannot alter the
     * previously returned read result, and none of its nested collections are mutable.
     */
    @Test
    void readResultIsImmutableAndFailedSecondDocumentCannotChangePublishedPair() {
        SettingsJacksonAdapter.ReadResult published = SettingsJacksonAdapter.readPair(
                fixture("standard.json"), fixture("uunp.json"));

        SettingsJacksonAdapter.SettingsFormatException exception = assertThrows(
                SettingsJacksonAdapter.SettingsFormatException.class,
                () -> SettingsJacksonAdapter.readPair(fixture("standard.json"), fixture("duplicate-uunp.json")));

        assertEquals("SETTINGS_MEMBER_DUPLICATE", exception.code());
        assertEquals("/Defaults/Arms/valueSmall", exception.path());
        assertEquals(2f, published.snapshot().uunp().multipliers().get("Arms"));
        assertThrows(UnsupportedOperationException.class, () -> published.snapshot().standard().defaults().clear());
        assertThrows(UnsupportedOperationException.class, () -> published.snapshot().standard().multipliers().clear());
        assertThrows(UnsupportedOperationException.class, () -> published.snapshot().standard().inverted().clear());
        assertThrows(UnsupportedOperationException.class, () -> published.diagnostics().clear());
    }

    /**
     * One required invalid production fixture and its stable owned diagnostic identity.
     */
    private record InvalidProductionFixture(String name, String code, String path) {
    }
}
