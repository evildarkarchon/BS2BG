package com.asdasfa.jbs2bg.data;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CancellationException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.asdasfa.jbs2bg.storage.DirectoryTransactionLock;

/**
 * Verifies the Settings-domain adapter semantics over {@code com.asdasfa.jbs2bg.storage} for the paired
 * {@code settings.json} and {@code settings_UUNP.json} files.
 */
final class SettingsPairPublisherTest {
    private static final Path FIXTURE_ROOT = Path.of("test-resources", "json-oracles", "settings");
    private static final String OWNER_PREFIX = "BS2BG Settings transaction: ";

    /** Creates canonical replacement bytes from the permanent paired Settings fixtures. */
    private static SettingsJacksonAdapter.SettingsPairBytes replacementPair() {
        return SettingsJacksonAdapter.writePair(SettingsJacksonAdapter.readPair(
                FIXTURE_ROOT.resolve("standard.json"), FIXTURE_ROOT.resolve("uunp.json")).snapshot());
    }

    /** Requires the Settings staging namespace to contain no remaining transaction directories. */
    private static void assertNoTransactions(Path directory) throws IOException {
        try (var entries = Files.list(directory)) {
            assertTrue(entries.noneMatch(path -> path.getFileName().toString()
                    .startsWith(".bs2bg-settings-stage-")));
        }
    }

    /** Builds a valid unified prepared journal recording prior Standard and UUNP backup bytes. */
    private static Path createPreparedPairJournal(Path directory, String transactionName,
                                                  byte[] priorStandard, byte[] priorUunp) throws IOException {
        Path transaction = Files.createDirectory(directory.resolve(transactionName));
        Files.writeString(transaction.resolve("owner"), OWNER_PREFIX + transactionName, StandardCharsets.UTF_8);
        Files.writeString(transaction.resolve("0.target"), "settings.json", StandardCharsets.UTF_8);
        Files.writeString(transaction.resolve("0.existing"), "settings.json", StandardCharsets.UTF_8);
        Files.write(transaction.resolve("0.backup"), priorStandard);
        Files.writeString(transaction.resolve("1.target"), "settings_UUNP.json", StandardCharsets.UTF_8);
        Files.writeString(transaction.resolve("1.existing"), "settings_UUNP.json", StandardCharsets.UTF_8);
        Files.write(transaction.resolve("1.backup"), priorUunp);
        Files.write(transaction.resolve("prepared"), ByteBuffer.allocate(Integer.BYTES).putInt(2).array());
        return transaction;
    }

    /** Publishes both canonical Settings files under the directory lock and cleans its staging directory. */
    @Test
    void publishesCanonicalSettingsPairAndReplacesExistingFiles(@TempDir Path directory) throws IOException {
        Path standard = Files.writeString(directory.resolve("settings.json"), "prior-standard");
        Path uunp = Files.writeString(directory.resolve("settings_UUNP.json"), "prior-uunp");
        SettingsJacksonAdapter.SettingsPairBytes replacement = replacementPair();

        try (DirectoryTransactionLock lock = SettingsPairPublisher.acquire(directory)) {
            assertFalse(SettingsPairPublisher.recover(lock));
            SettingsPairPublisher.publish(lock, replacement);
        }

        assertTrue(Files.isRegularFile(directory.resolve(".bs2bg-settings.lock")));
        assertArrayEquals(replacement.standardUtf8(), Files.readAllBytes(standard));
        assertArrayEquals(replacement.uunpUtf8(), Files.readAllBytes(uunp));
        assertNoTransactions(directory);
    }

    /** Recovery restores both prior Settings files from a prepared uncommitted journal and reports true. */
    @Test
    void recoveryRestoresPreparedUncommittedPairAndReportsTrue(@TempDir Path directory) throws IOException {
        byte[] priorStandard = "prior-standard".getBytes(StandardCharsets.UTF_8);
        byte[] priorUunp = "prior-uunp".getBytes(StandardCharsets.UTF_8);
        SettingsJacksonAdapter.SettingsPairBytes replacement = replacementPair();
        Path standard = Files.write(directory.resolve("settings.json"), replacement.standardUtf8());
        Path uunp = directory.resolve("settings_UUNP.json");
        createPreparedPairJournal(directory, ".bs2bg-settings-stage-interrupted", priorStandard, priorUunp);

        try (DirectoryTransactionLock lock = SettingsPairPublisher.acquire(directory)) {
            assertTrue(SettingsPairPublisher.recover(lock));
        }

        assertArrayEquals(priorStandard, Files.readAllBytes(standard));
        assertArrayEquals(priorUunp, Files.readAllBytes(uunp));
        assertNoTransactions(directory);
    }

    /** An unrelated unmarked prefix-matching folder is ignored with its contents intact. */
    @Test
    void recoveryIgnoresUnownedStagingDirectoryWithoutDeletingIt(@TempDir Path directory) throws IOException {
        Path unrelated = Files.createDirectory(directory.resolve(".bs2bg-settings-stage-not-a-transaction"));
        Path sentinel = Files.writeString(unrelated.resolve("keep.txt"), "unrelated content");

        try (DirectoryTransactionLock lock = SettingsPairPublisher.acquire(directory)) {
            assertFalse(SettingsPairPublisher.recover(lock));
        }

        assertEquals("unrelated content", Files.readString(sentinel));
        assertTrue(Files.isDirectory(unrelated));
    }

    /** A committed transaction cleans up beside an unrelated unmarked folder and reports false. */
    @Test
    void recoveryCleansUpCommittedTransactionBesideUnmarkedFolderAndReportsFalse(@TempDir Path directory)
            throws IOException {
        SettingsJacksonAdapter.SettingsPairBytes replacement = replacementPair();
        Path standard = Files.write(directory.resolve("settings.json"), replacement.standardUtf8());
        Path uunp = Files.write(directory.resolve("settings_UUNP.json"), replacement.uunpUtf8());
        Path unrelated = Files.createDirectory(directory.resolve(".bs2bg-settings-stage-other-app"));
        Path sentinel = Files.writeString(unrelated.resolve("keep.txt"), "unrelated content");
        Path committed = createPreparedPairJournal(directory, ".bs2bg-settings-stage-committed",
                "prior-standard".getBytes(StandardCharsets.UTF_8),
                "prior-uunp".getBytes(StandardCharsets.UTF_8));
        Files.write(committed.resolve("committed"), new byte[]{1});

        try (DirectoryTransactionLock lock = SettingsPairPublisher.acquire(directory)) {
            assertFalse(SettingsPairPublisher.recover(lock));
        }

        assertFalse(Files.exists(committed));
        assertArrayEquals(replacement.standardUtf8(), Files.readAllBytes(standard));
        assertArrayEquals(replacement.uunpUtf8(), Files.readAllBytes(uunp));
        assertEquals("unrelated content", Files.readString(sentinel));
        assertTrue(Files.isDirectory(unrelated));
    }

    /** Per ADR-0011, a malformed or legacy ownership marker fails loudly rather than being silently skipped. */
    @Test
    void recoveryRejectsMalformedOwnershipMarkerWithoutDeletingIt(@TempDir Path directory) throws IOException {
        Path corrupted = Files.createDirectory(directory.resolve(".bs2bg-settings-stage-other-app"));
        Path marker = Files.writeString(corrupted.resolve("owner"), "another application's marker",
                StandardCharsets.UTF_8);

        try (DirectoryTransactionLock lock = SettingsPairPublisher.acquire(directory)) {
            assertThrows(IOException.class, () -> SettingsPairPublisher.recover(lock));
        }

        assertEquals("another application's marker", Files.readString(marker));
        assertTrue(Files.isDirectory(corrupted));
    }

    /** Clean directories skip commit admission, while an owned journal rejects cancellation before mutation. */
    @Test
    void recoveryRespectsCommitAdmissionOnlyWhenAnOwnedJournalExists(@TempDir Path directory) throws IOException {
        try (DirectoryTransactionLock lock = SettingsPairPublisher.acquire(directory)) {
            assertFalse(SettingsPairPublisher.recover(lock, () -> false));
        }

        Path journal = createPreparedPairJournal(directory, ".bs2bg-settings-stage-cancelled",
                "prior-standard".getBytes(StandardCharsets.UTF_8),
                "prior-uunp".getBytes(StandardCharsets.UTF_8));

        try (DirectoryTransactionLock lock = SettingsPairPublisher.acquire(directory)) {
            assertThrows(CancellationException.class, () -> SettingsPairPublisher.recover(lock, () -> false));
        }

        assertTrue(Files.isRegularFile(journal.resolve("prepared")));
        assertTrue(Files.isRegularFile(journal.resolve("0.backup")));
        assertTrue(Files.isRegularFile(journal.resolve("1.backup")));
    }

    /** Immediate tryAcquire fails while the Settings lock is already held and succeeds after release. */
    @Test
    void tryAcquireFailsWhileSettingsLockIsHeldAndSucceedsAfterRelease(@TempDir Path directory) throws IOException {
        try (DirectoryTransactionLock _ = SettingsPairPublisher.acquire(directory)) {
            assertThrows(IOException.class, () -> SettingsPairPublisher.tryAcquire(directory));
        }

        try (DirectoryTransactionLock lock = SettingsPairPublisher.tryAcquire(directory)) {
            assertFalse(SettingsPairPublisher.recover(lock));
        }
    }
}
