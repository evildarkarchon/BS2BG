package com.asdasfa.jbs2bg.storage;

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
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies the unified transactional directory publication, fault-recovery, journaling, and cleanup protocol.
 */
final class TransactionalDirectoryPublisherTest {
    private static final String LOCK_FILE = StorageLockProbe.LOCK_FILE;
    private static final String STAGING_PREFIX = StorageLockProbe.STAGING_PREFIX;
    private static final String OWNER_PREFIX = StorageLockProbe.OWNER_PREFIX;

    private static TransactionalDirectoryPublisher newPublisher() {
        return new TransactionalDirectoryPublisher(LOCK_FILE, STAGING_PREFIX, OWNER_PREFIX, "StorageTest");
    }

    private static StagedFile utf8File(String name, String text) {
        return new StagedFile(name, () -> text.getBytes(StandardCharsets.UTF_8));
    }

    private static void atomicMove(Path source, Path target) throws IOException {
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void assertNoTransactionDirectories(Path directory) throws IOException {
        try (var entries = Files.list(directory)) {
            assertEquals(0, entries.filter(path -> path.getFileName().toString()
                    .regionMatches(true, 0, STAGING_PREFIX, 0, STAGING_PREFIX.length())).count());
        }
    }

    private static Path singleTransactionDirectory(Path directory) throws IOException {
        try (var entries = Files.list(directory)) {
            List<Path> matches = entries.filter(path -> path.getFileName().toString()
                    .regionMatches(true, 0, STAGING_PREFIX, 0, STAGING_PREFIX.length())).toList();
            assertEquals(1, matches.size());
            return matches.getFirst();
        }
    }

    private static String javaExecutable() {
        String executable = System.getProperty("os.name", "").startsWith("Windows") ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", executable).toString();
    }

    private static String testClassPath() {
        return System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    }

    private static String readOutput(Process process) throws IOException {
        return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    /** Constructor rejects null or blank configuration inputs, and reserved filename checks are case-insensitive. */
    @Test
    void constructorValidationAndReservedFileNameMatching() {
        assertThrows(NullPointerException.class,
                () -> new TransactionalDirectoryPublisher(null, STAGING_PREFIX, OWNER_PREFIX, "Domain"));
        assertThrows(IllegalArgumentException.class,
                () -> new TransactionalDirectoryPublisher("   ", STAGING_PREFIX, OWNER_PREFIX, "Domain"));
        assertThrows(NullPointerException.class,
                () -> new TransactionalDirectoryPublisher(LOCK_FILE, null, OWNER_PREFIX, "Domain"));
        assertThrows(IllegalArgumentException.class,
                () -> new TransactionalDirectoryPublisher(LOCK_FILE, "", OWNER_PREFIX, "Domain"));
        assertThrows(NullPointerException.class,
                () -> new TransactionalDirectoryPublisher(LOCK_FILE, STAGING_PREFIX, null, "Domain"));
        assertThrows(IllegalArgumentException.class,
                () -> new TransactionalDirectoryPublisher(LOCK_FILE, STAGING_PREFIX, " \t ", "Domain"));
        assertThrows(NullPointerException.class,
                () -> new TransactionalDirectoryPublisher(LOCK_FILE, STAGING_PREFIX, OWNER_PREFIX, null));
        assertThrows(IllegalArgumentException.class,
                () -> new TransactionalDirectoryPublisher(LOCK_FILE, STAGING_PREFIX, OWNER_PREFIX, ""));

        assertThrows(NullPointerException.class, () -> new StagedFile(null, () -> new byte[0]));
        assertThrows(NullPointerException.class, () -> new StagedFile("a.txt", null));

        TransactionalDirectoryPublisher publisher = newPublisher();
        assertTrue(publisher.ownsReservedFileName(LOCK_FILE));
        assertTrue(publisher.ownsReservedFileName(LOCK_FILE.toUpperCase()));
        assertTrue(publisher.ownsReservedFileName(STAGING_PREFIX + "abc"));
        assertTrue(publisher.ownsReservedFileName(STAGING_PREFIX.toUpperCase() + "xyz.json"));
        assertFalse(publisher.ownsReservedFileName("normal.json"));
        assertThrows(NullPointerException.class, () -> publisher.ownsReservedFileName(null));
    }

    /** Publishes replacement and new files atomically while preserving unrelated files and cleaning staging. */
    @Test
    void publishesCompleteBatchAndPreservesUnrelatedFiles(@TempDir Path directory) throws IOException {
        Path prior = Files.writeString(directory.resolve("first.txt"), "prior-first");
        Path unrelated = Files.writeString(directory.resolve("keep.txt"), "preserved");
        TransactionalDirectoryPublisher publisher = newPublisher();

        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            assertFalse(lock.recover());
            lock.publish(List.of(
                    utf8File("first.txt", "new-first"),
                    utf8File("second.txt", "new-second")));
        }

        assertEquals("new-first", Files.readString(prior));
        assertEquals("new-second", Files.readString(directory.resolve("second.txt")));
        assertEquals("preserved", Files.readString(unrelated));
        assertNoTransactionDirectories(directory);
    }

    /** Empty batch checks cancellation without creating a staging directory or entering commit. */
    @Test
    void emptyBatchSkipsStagingAndCommit(@TempDir Path directory) throws IOException {
        AtomicInteger checks = new AtomicInteger();
        TransactionalDirectoryPublisher publisher = newPublisher();

        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            lock.publish(List.of(), new PublicationHooks() {
                @Override
                public void checkCancellation() {
                    checks.incrementAndGet();
                }

                @Override
                public void beginStaging(long totalFiles) {
                    throw new AssertionError("empty batch should not begin staging");
                }

                @Override
                public void reportStaged(long completedFiles, long totalFiles) {
                    throw new AssertionError("empty batch should not report staging");
                }

                @Override
                public boolean beginCommit() {
                    throw new AssertionError("empty batch should not enter commit");
                }
            });
        }

        assertTrue(checks.get() > 0);
        assertNoTransactionDirectories(directory);
    }

    /** Preflight rejects destination directory conflicts, unsafe leaves, collisions, and reserved names lazily. */
    @Test
    void preflightRejectsConflictsCollisionsAndReservedNamesWithoutFetchingContent(@TempDir Path directory)
            throws IOException {
        Path prior = Files.writeString(directory.resolve("prior.txt"), "prior");
        Files.createDirectory(directory.resolve("blocked.txt"));
        AtomicInteger contentFetches = new AtomicInteger();
        StagedFile lazyValid = new StagedFile("prior.txt", () -> {
            contentFetches.incrementAndGet();
            return "replacement".getBytes(StandardCharsets.UTF_8);
        });
        StagedFile lazyBlocked = new StagedFile("blocked.txt", () -> {
            contentFetches.incrementAndGet();
            return "blocked".getBytes(StandardCharsets.UTF_8);
        });
        TransactionalDirectoryPublisher publisher = newPublisher();

        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            assertThrows(IOException.class, () -> lock.publish(List.of(lazyValid, lazyBlocked)));
            assertThrows(IOException.class, () -> lock.publish(List.of(
                    lazyValid, new StagedFile("NUL.txt", () -> {
                        contentFetches.incrementAndGet();
                        return new byte[0];
                    }))));
            assertThrows(IOException.class, () -> lock.publish(List.of(
                    new StagedFile("Alpha.json", () -> {
                        contentFetches.incrementAndGet();
                        return new byte[0];
                    }),
                    new StagedFile("alpha.JSON", () -> {
                        contentFetches.incrementAndGet();
                        return new byte[0];
                    }))));
            assertThrows(IOException.class, () -> lock.publish(List.of(
                    new StagedFile("s.json", () -> {
                        contentFetches.incrementAndGet();
                        return new byte[0];
                    }),
                    new StagedFile("\u017f.json", () -> {
                        contentFetches.incrementAndGet();
                        return new byte[0];
                    }))));
            assertThrows(IOException.class, () -> lock.publish(List.of(
                    new StagedFile(LOCK_FILE.toUpperCase(), () -> {
                        contentFetches.incrementAndGet();
                        return new byte[0];
                    }))));
            assertThrows(IOException.class, () -> lock.publish(List.of(
                    new StagedFile(STAGING_PREFIX.toUpperCase() + "user.json", () -> {
                        contentFetches.incrementAndGet();
                        return new byte[0];
                    }))));
        }

        assertEquals(0, contentFetches.get(), "Content suppliers must not be invoked during failed preflight");
        assertEquals("prior", Files.readString(prior));
        assertNoTransactionDirectories(directory);
    }

    /** Cancellation before staging, during staging, and before commit preserves destinations and cleans staging. */
    @Test
    void cancellationBeforeAndDuringStagingAndBeforeCommitPreservesPriorFiles(@TempDir Path directory)
            throws IOException {
        Path first = Files.writeString(directory.resolve("first.txt"), "prior-first");
        Path second = Files.writeString(directory.resolve("second.txt"), "prior-second");
        TransactionalDirectoryPublisher publisher = newPublisher();

        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            // 1. Cancelled during preflight
            AtomicInteger fetchedDuringPreflightCancel = new AtomicInteger();
            assertThrows(CancellationException.class, () -> lock.publish(
                    List.of(new StagedFile("first.txt", () -> {
                        fetchedDuringPreflightCancel.incrementAndGet();
                        return "new".getBytes(StandardCharsets.UTF_8);
                    })),
                    new PublicationHooks() {
                        @Override
                        public void checkCancellation() {
                            throw new CancellationException("cancelled in preflight");
                        }

                        @Override
                        public void beginStaging(long totalFiles) {
                            throw new AssertionError("reached staging");
                        }

                        @Override
                        public void reportStaged(long completedFiles, long totalFiles) {
                            throw new AssertionError("reported progress");
                        }

                        @Override
                        public boolean beginCommit() {
                            throw new AssertionError("reached commit");
                        }
                    }));
            assertEquals(0, fetchedDuringPreflightCancel.get());
            assertNoTransactionDirectories(directory);

            // 2. Cancelled mid-staging after first file staged
            AtomicInteger stagedCount = new AtomicInteger();
            assertThrows(CancellationException.class, () -> lock.publish(
                    List.of(utf8File("first.txt", "new-first"), utf8File("second.txt", "new-second")),
                    new PublicationHooks() {
                        @Override
                        public void checkCancellation() {
                            if (stagedCount.get() >= 1)
                                throw new CancellationException("cancelled during staging");
                        }

                        @Override
                        public void beginStaging(long totalFiles) {
                            assertEquals(2L, totalFiles);
                        }

                        @Override
                        public void reportStaged(long completedFiles, long totalFiles) {
                            stagedCount.set(Math.toIntExact(completedFiles));
                        }

                        @Override
                        public boolean beginCommit() {
                            throw new AssertionError("reached commit");
                        }
                    }));
            assertEquals(1, stagedCount.get());
            assertNoTransactionDirectories(directory);

            // 3. Cancelled at beginCommit after all files staged
            List<Long> reported = new ArrayList<>();
            assertThrows(CancellationException.class, () -> lock.publish(
                    List.of(utf8File("first.txt", "new-first"), utf8File("second.txt", "new-second")),
                    new PublicationHooks() {
                        @Override
                        public void checkCancellation() {
                            // Allowed until beginCommit
                        }

                        @Override
                        public void beginStaging(long totalFiles) {
                            assertEquals(2L, totalFiles);
                        }

                        @Override
                        public void reportStaged(long completedFiles, long totalFiles) {
                            assertEquals(2L, totalFiles);
                            reported.add(completedFiles);
                        }

                        @Override
                        public boolean beginCommit() {
                            return false;
                        }
                    }));
            assertEquals(List.of(1L, 2L), reported);
            assertNoTransactionDirectories(directory);
        }

        assertEquals("prior-first", Files.readString(first));
        assertEquals("prior-second", Files.readString(second));
    }

    /** Clean directories never invoke beginCommit during recovery; interrupted ones reject disk edits if false. */
    @Test
    void recoveryCommitCallbackBehaviorForCleanAndInterruptedDirectories(@TempDir Path directory) throws IOException {
        TransactionalDirectoryPublisher publisher = newPublisher();
        Path unmarked = Files.createDirectory(directory.resolve(STAGING_PREFIX + "unmarked"));
        Files.writeString(unmarked.resolve("keep.txt"), "user");

        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            assertFalse(lock.recover(() -> {
                throw new AssertionError("beginCommit must not be called for clean directories");
            }));
        }

        Path owned = Files.createDirectory(directory.resolve(STAGING_PREFIX + "owned"));
        Files.writeString(owned.resolve("owner"), OWNER_PREFIX + owned.getFileName());
        AtomicBoolean commitAsked = new AtomicBoolean();
        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            assertThrows(CancellationException.class, () -> lock.recover(() -> {
                commitAsked.set(true);
                return false;
            }));
            assertTrue(commitAsked.get());
            assertTrue(Files.isDirectory(owned), "cancelled recovery must leave owned journal untouched");

            // Allowing commit cleans up the unprepared owned journal and preserves the unmarked user folder.
            assertFalse(lock.recover(() -> true));
        }

        assertFalse(Files.exists(owned));
        assertEquals("user", Files.readString(unmarked.resolve("keep.txt")));
    }

    /** Live destinations remain present throughout backup and journal preparation until atomic install runs. */
    @Test
    void liveDestinationsAreNotVacatedBeforeInstall(@TempDir Path directory) throws IOException {
        Path first = Files.writeString(directory.resolve("first.txt"), "prior-first");
        Path second = Files.writeString(directory.resolve("second.txt"), "prior-second");
        TransactionalDirectoryPublisher publisher = newPublisher();
        AtomicInteger installMoves = new AtomicInteger();

        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            IOException failure = assertThrows(IOException.class, () -> lock.publish(
                    List.of(utf8File("first.txt", "new-first"), utf8File("second.txt", "new-second")),
                    PublicationHooks.nonCancellable(),
                    (source, target) -> {
                        assertTrue(Files.isRegularFile(first), "first live file was vacated");
                        assertTrue(Files.isRegularFile(second), "second live file was vacated");
                        if (directory.equals(target.getParent()) && installMoves.incrementAndGet() == 2)
                            throw new IOException("injected second install failure");
                        atomicMove(source, target);
                    }));
            assertEquals("injected second install failure", failure.getMessage());
        }

        assertEquals("prior-first", Files.readString(first));
        assertEquals("prior-second", Files.readString(second));
        assertNoTransactionDirectories(directory);
    }

    /** Mid-install failure rolls back replaced and newly created files in reverse order. */
    @Test
    void midInstallFailureRollsBackReplacedAndNewFiles(@TempDir Path directory) throws IOException {
        Path first = Files.writeString(directory.resolve("first.txt"), "prior-first");
        Path second = directory.resolve("second.txt");
        Path third = Files.writeString(directory.resolve("third.txt"), "prior-third");
        TransactionalDirectoryPublisher publisher = newPublisher();
        AtomicInteger installMoves = new AtomicInteger();

        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            IOException failure = assertThrows(IOException.class, () -> lock.publish(
                    List.of(utf8File("first.txt", "new-first"),
                            utf8File("second.txt", "new-second"),
                            utf8File("third.txt", "new-third")),
                    PublicationHooks.nonCancellable(),
                    (source, target) -> {
                        if (directory.equals(target.getParent()) && installMoves.incrementAndGet() == 3)
                            throw new IOException("injected third install failure");
                        atomicMove(source, target);
                    }));
            assertEquals("injected third install failure", failure.getMessage());
        }

        assertEquals("prior-first", Files.readString(first));
        assertFalse(Files.exists(second));
        assertEquals("prior-third", Files.readString(third));
        assertNoTransactionDirectories(directory);
    }

    /** Post-side-effect backup and prepared move failures leave prior destinations untouched and clean staging. */
    @Test
    void postSideEffectBackupAndPreparedMoveFailuresLeavePriorFilesIntact(@TempDir Path directory)
            throws IOException {
        Path first = Files.writeString(directory.resolve("first.txt"), "prior-first");
        Path second = Files.writeString(directory.resolve("second.txt"), "prior-second");
        TransactionalDirectoryPublisher publisher = newPublisher();

        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            IOException backupFailure = assertThrows(IOException.class, () -> lock.publish(
                    List.of(utf8File("first.txt", "new-first"), utf8File("second.txt", "new-second")),
                    PublicationHooks.nonCancellable(),
                    (source, target) -> {
                        atomicMove(source, target);
                        if (target.getFileName().toString().equals("0.backup"))
                            throw new IOException("post-side-effect backup move failure");
                    }));
            assertEquals("post-side-effect backup move failure", backupFailure.getMessage());
            assertEquals("prior-first", Files.readString(first));
            assertEquals("prior-second", Files.readString(second));
            assertNoTransactionDirectories(directory);

            IOException preparedFailure = assertThrows(IOException.class, () -> lock.publish(
                    List.of(utf8File("first.txt", "new-first"), utf8File("second.txt", "new-second")),
                    PublicationHooks.nonCancellable(),
                    (source, target) -> {
                        atomicMove(source, target);
                        if (target.getFileName().toString().equals("prepared"))
                            throw new IOException("post-side-effect prepared move failure");
                    }));
            assertEquals("post-side-effect prepared move failure", preparedFailure.getMessage());
            assertEquals("prior-first", Files.readString(first));
            assertEquals("prior-second", Files.readString(second));
            assertNoTransactionDirectories(directory);
        }
    }

    /** Post-side-effect install move failure still rolls back the installed file and earlier replacements. */
    @Test
    void postSideEffectInstallMoveFailureStillRestoresPriorFiles(@TempDir Path directory) throws IOException {
        Path first = Files.writeString(directory.resolve("first.txt"), "prior-first");
        Path second = directory.resolve("second.txt");
        TransactionalDirectoryPublisher publisher = newPublisher();
        AtomicInteger installMoves = new AtomicInteger();

        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            IOException failure = assertThrows(IOException.class, () -> lock.publish(
                    List.of(utf8File("first.txt", "new-first"), utf8File("second.txt", "new-second")),
                    PublicationHooks.nonCancellable(),
                    (source, target) -> {
                        atomicMove(source, target);
                        if (directory.equals(target.getParent()) && installMoves.incrementAndGet() == 2)
                            throw new IOException("post-side-effect install move failure");
                    }));
            assertEquals("post-side-effect install move failure", failure.getMessage());
        }

        assertEquals("prior-first", Files.readString(first));
        assertFalse(Files.exists(second));
        assertNoTransactionDirectories(directory);
    }

    /** Post-side-effect commit move failure is treated as a committed publication instead of rolling back. */
    @Test
    void postSideEffectCommitMoveFailureRetainsCommittedBatch(@TempDir Path directory) throws IOException {
        Path first = Files.writeString(directory.resolve("first.txt"), "prior-first");
        Path second = Files.writeString(directory.resolve("second.txt"), "prior-second");
        TransactionalDirectoryPublisher publisher = newPublisher();

        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            lock.publish(
                    List.of(utf8File("first.txt", "new-first"), utf8File("second.txt", "new-second")),
                    PublicationHooks.nonCancellable(),
                    (source, target) -> {
                        atomicMove(source, target);
                        if (target.getFileName().toString().equals("committed"))
                            throw new IOException("post-side-effect commit move failure");
                    });
        }

        assertEquals("new-first", Files.readString(first));
        assertEquals("new-second", Files.readString(second));
        assertNoTransactionDirectories(directory);
    }

    /** Post-side-effect restore move failure during rollback still recognizes the restored file and cleans up. */
    @Test
    void postSideEffectRestoreMoveFailureCompletesRollbackCleanly(@TempDir Path directory) throws IOException {
        Path first = Files.writeString(directory.resolve("first.txt"), "prior-first");
        Path second = Files.writeString(directory.resolve("second.txt"), "prior-second");
        TransactionalDirectoryPublisher publisher = newPublisher();
        AtomicInteger installMoves = new AtomicInteger();

        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            IOException failure = assertThrows(IOException.class, () -> lock.publish(
                    List.of(utf8File("first.txt", "new-first"), utf8File("second.txt", "new-second")),
                    PublicationHooks.nonCancellable(),
                    (source, target) -> {
                        if (directory.equals(target.getParent())
                                && !source.getFileName().toString().endsWith(".restore-staged")
                                && installMoves.incrementAndGet() == 2) {
                            throw new IOException("injected install failure");
                        }
                        atomicMove(source, target);
                        if (source.getFileName().toString().endsWith(".restore-staged"))
                            throw new IOException("post-side-effect restore move failure");
                    }));
            assertEquals("injected install failure", failure.getMessage());
            assertEquals(0, failure.getSuppressed().length,
                    "Post-side-effect restore move should verify restored destination without rollback failure");
        }

        assertEquals("prior-first", Files.readString(first));
        assertEquals("prior-second", Files.readString(second));
        assertNoTransactionDirectories(directory);
    }

    /** Rollback failure preserves the restart journal with backups intact for the next recovery pass. */
    @Test
    void rollbackFailurePreservesRestartJournalForRecovery(@TempDir Path directory) throws IOException {
        Path first = Files.writeString(directory.resolve("first.txt"), "prior-first");
        Path second = Files.writeString(directory.resolve("second.txt"), "prior-second");
        TransactionalDirectoryPublisher publisher = newPublisher();

        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            IOException failure = assertThrows(IOException.class, () -> lock.publish(
                    List.of(utf8File("first.txt", "new-first"), utf8File("second.txt", "new-second")),
                    PublicationHooks.nonCancellable(),
                    (source, target) -> {
                        if (target.getFileName().toString().equals("committed"))
                            throw new IOException("injected pre-commit move failure");
                        if (source.getFileName().toString().endsWith(".restore-staged"))
                            throw new IOException("injected rollback restore failure");
                        atomicMove(source, target);
                    }));
            assertEquals("injected pre-commit move failure", failure.getMessage());
            assertTrue(failure.getSuppressed().length > 0);
        }

        Path journal = singleTransactionDirectory(directory);
        assertTrue(Files.isRegularFile(journal.resolve("0.backup")));
        assertTrue(Files.isRegularFile(journal.resolve("1.backup")));
        assertFalse(Files.exists(journal.resolve("committed")));

        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            assertTrue(lock.recover());
        }

        assertEquals("prior-first", Files.readString(first));
        assertEquals("prior-second", Files.readString(second));
        assertNoTransactionDirectories(directory);
    }

    /** Post-commit cleanup failure leaves a committed journal that deferred recovery cleans without rollback. */
    @Test
    void postCommitCleanupFailureDefersCleanupToNextRecovery(@TempDir Path directory) throws IOException {
        Path first = Files.writeString(directory.resolve("first.txt"), "prior-first");
        Path second = Files.writeString(directory.resolve("second.txt"), "prior-second");
        TransactionalDirectoryPublisher publisher = newPublisher();
        AtomicInteger cleanupCalls = new AtomicInteger();

        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            lock.publish(
                    List.of(utf8File("first.txt", "new-first"), utf8File("second.txt", "new-second")),
                    PublicationHooks.nonCancellable(),
                    TransactionalDirectoryPublisherTest::atomicMove,
                    transaction -> {
                        cleanupCalls.incrementAndGet();
                        throw new IOException("injected post-commit cleanup failure");
                    });
        }

        assertEquals(1, cleanupCalls.get());
        Path journal = singleTransactionDirectory(directory);
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(journal.resolve("committed")));
        assertEquals("new-first", Files.readString(first));
        assertEquals("new-second", Files.readString(second));

        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            assertFalse(lock.recover());
        }

        assertEquals("new-first", Files.readString(first));
        assertEquals("new-second", Files.readString(second));
        assertNoTransactionDirectories(directory);
    }

    /** Empty residue left when final staging directory removal fails is treated as unowned without rollback. */
    @Test
    void emptyPostCommitCleanupResidueDoesNotTriggerRollback(@TempDir Path directory) throws IOException {
        Path first = Files.writeString(directory.resolve("first.txt"), "prior-first");
        TransactionalDirectoryPublisher publisher = newPublisher();

        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            lock.publish(
                    List.of(utf8File("first.txt", "new-first")),
                    PublicationHooks.nonCancellable(),
                    TransactionalDirectoryPublisherTest::atomicMove,
                    transaction -> {
                        try (var entries = Files.list(transaction)) {
                            for (Path child : entries.toList())
                                Files.delete(child);
                        }
                        throw new IOException("injected final rmdir failure");
                    });
        }

        Path residue = singleTransactionDirectory(directory);
        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            assertFalse(lock.recover());
        }

        assertEquals("new-first", Files.readString(first));
        assertTrue(Files.isDirectory(residue));
    }

    /** Unmarked staging-prefix directories are ignored, while non-dir, malformed owner, or duplicates fail loudly. */
    @Test
    void recoveryIgnoresUnmarkedDirectoryAndRejectsMalformedOrDuplicateJournals(@TempDir Path directory)
            throws IOException {
        TransactionalDirectoryPublisher publisher = newPublisher();
        Path unmarked = Files.createDirectory(directory.resolve(STAGING_PREFIX + "user-folder"));
        Path userFile = Files.writeString(unmarked.resolve("notes.txt"), "keep");

        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            assertFalse(lock.recover());
        }
        assertEquals("keep", Files.readString(userFile));

        // Non-directory entry matching stagingPrefix -> rejected
        Path strayFile = Files.writeString(directory.resolve(STAGING_PREFIX + "stray-file"), "data");
        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            assertThrows(IOException.class, lock::recover);
        }
        Files.delete(strayFile);

        // Malformed owner marker -> rejected
        Path malformedOwner = Files.createDirectory(directory.resolve(STAGING_PREFIX + "bad-owner"));
        Files.writeString(malformedOwner.resolve("owner"), "wrong owner content");
        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            assertThrows(IOException.class, lock::recover);
        }
        TransactionalDirectoryPublisher.deleteTree(malformedOwner);

        // Two owned transaction directories -> rejected
        Path firstOwned = Files.createDirectory(directory.resolve(STAGING_PREFIX + "owned-1"));
        Files.writeString(firstOwned.resolve("owner"), OWNER_PREFIX + firstOwned.getFileName());
        Path secondOwned = Files.createDirectory(directory.resolve(STAGING_PREFIX + "owned-2"));
        Files.writeString(secondOwned.resolve("owner"), OWNER_PREFIX + secondOwned.getFileName());
        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            assertThrows(IOException.class, lock::recover);
        }
        TransactionalDirectoryPublisher.deleteTree(firstOwned);
        TransactionalDirectoryPublisher.deleteTree(secondOwned);
    }

    /** Recovery rejects malformed prepared, committed, leaf-name, and conflicting prior-state markers. */
    @Test
    void recoveryRejectsMalformedJournalMarkers(@TempDir Path directory) throws IOException {
        TransactionalDirectoryPublisher publisher = newPublisher();

        // Malformed prepared marker (wrong byte length)
        Path tx = Files.createDirectory(directory.resolve(STAGING_PREFIX + "bad-prepared"));
        Files.writeString(tx.resolve("owner"), OWNER_PREFIX + tx.getFileName());
        Files.write(tx.resolve("prepared"), new byte[]{1, 2});
        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            assertThrows(IOException.class, lock::recover);
        }
        TransactionalDirectoryPublisher.deleteTree(tx);

        // Malformed committed marker (wrong byte value {0} instead of {1})
        Path target = Files.writeString(directory.resolve("a.txt"), "committed-a");
        tx = Files.createDirectory(directory.resolve(STAGING_PREFIX + "bad-commit"));
        Files.writeString(tx.resolve("owner"), OWNER_PREFIX + tx.getFileName());
        Files.writeString(tx.resolve("0.target"), "a.txt");
        Files.write(tx.resolve("0.absent"), new byte[0]);
        Files.write(tx.resolve("prepared"), ByteBuffer.allocate(Integer.BYTES).putInt(1).array());
        Files.write(tx.resolve("committed"), new byte[]{0});
        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            assertThrows(IOException.class, lock::recover);
        }
        TransactionalDirectoryPublisher.deleteTree(tx);
        Files.delete(target);

        // Oversized leaf marker (> 255 * 3 bytes)
        tx = Files.createDirectory(directory.resolve(STAGING_PREFIX + "oversized-leaf"));
        Files.writeString(tx.resolve("owner"), OWNER_PREFIX + tx.getFileName());
        Files.writeString(tx.resolve("0.target"), "a".repeat(WindowsFileNamePolicy.MAX_COMPONENT_UTF16_CODE_UNITS * 3 + 5));
        Files.write(tx.resolve("0.absent"), new byte[0]);
        Files.write(tx.resolve("prepared"), ByteBuffer.allocate(Integer.BYTES).putInt(1).array());
        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            assertThrows(IOException.class, lock::recover);
        }
        TransactionalDirectoryPublisher.deleteTree(tx);

        // Invalid UTF-8 leaf marker
        tx = Files.createDirectory(directory.resolve(STAGING_PREFIX + "bad-utf8"));
        Files.writeString(tx.resolve("owner"), OWNER_PREFIX + tx.getFileName());
        Files.write(tx.resolve("0.target"), new byte[]{(byte) 0xFF, (byte) 0xFE});
        Files.write(tx.resolve("0.absent"), new byte[0]);
        Files.write(tx.resolve("prepared"), ByteBuffer.allocate(Integer.BYTES).putInt(1).array());
        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            assertThrows(IOException.class, lock::recover);
        }
        TransactionalDirectoryPublisher.deleteTree(tx);

        // Conflicting backup + absent markers
        tx = Files.createDirectory(directory.resolve(STAGING_PREFIX + "conflict-state"));
        Files.writeString(tx.resolve("owner"), OWNER_PREFIX + tx.getFileName());
        Files.writeString(tx.resolve("0.target"), "a.txt");
        Files.writeString(tx.resolve("0.existing"), "a.txt");
        Files.writeString(tx.resolve("0.backup"), "old");
        Files.write(tx.resolve("0.absent"), new byte[0]);
        Files.write(tx.resolve("prepared"), ByteBuffer.allocate(Integer.BYTES).putInt(1).array());
        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            assertThrows(IOException.class, lock::recover);
        }
        TransactionalDirectoryPublisher.deleteTree(tx);
    }

    /**
     * Verifies crash-safe cleanup deletes {@code prepared} before {@code committed} and {@code owner}, so a crash
     * mid-cleanup can never expose an owned, prepared, uncommitted journal that would roll back a committed batch.
     */
    @Test
    void cleanupDeletesPreparedFirstSoInterruptedPostCommitCleanupNeverRollsBack(@TempDir Path directory)
            throws IOException {
        Path live = Files.writeString(directory.resolve("live.txt"), "committed-content");
        Path tx = Files.createDirectory(directory.resolve(STAGING_PREFIX + "cleanup-order"));
        Files.writeString(tx.resolve("owner"), OWNER_PREFIX + tx.getFileName());
        Files.writeString(tx.resolve("0.target"), "live.txt");
        Files.writeString(tx.resolve("0.existing"), "live.txt");
        Files.writeString(tx.resolve("0.backup"), "stale-prior-content");
        Files.write(tx.resolve("prepared"), ByteBuffer.allocate(Integer.BYTES).putInt(1).array());
        Path committed = Files.write(tx.resolve("committed"), new byte[]{1});

        // 1. Verify exact deletion order on a full committed journal: prepared first, children next, owner, dir last.
        List<Path> deletedOrder = new ArrayList<>();
        Path fullTx = Files.createDirectory(directory.resolve(STAGING_PREFIX + "cleanup-full-order"));
        Files.writeString(fullTx.resolve("owner"), OWNER_PREFIX + fullTx.getFileName());
        Files.writeString(fullTx.resolve("0.target"), "live.txt");
        Files.writeString(fullTx.resolve("0.existing"), "live.txt");
        Files.writeString(fullTx.resolve("0.backup"), "stale-prior-content");
        Files.write(fullTx.resolve("prepared"), ByteBuffer.allocate(Integer.BYTES).putInt(1).array());
        Files.write(fullTx.resolve("committed"), new byte[]{1});

        TransactionalDirectoryPublisher.deleteTree(fullTx, path -> {
            deletedOrder.add(path);
            Files.deleteIfExists(path);
        });
        assertEquals(fullTx.resolve("prepared"), deletedOrder.getFirst(),
                "prepared must be deleted first");
        int committedIdx = deletedOrder.indexOf(fullTx.resolve("committed"));
        int ownerIdx = deletedOrder.indexOf(fullTx.resolve("owner"));
        assertTrue(committedIdx > 0 && committedIdx < ownerIdx,
                "committed must be deleted after prepared and before owner");
        assertEquals(deletedOrder.size() - 2, ownerIdx,
                "owner must be deleted only after all other children");
        assertEquals(fullTx, deletedOrder.getLast(),
                "staging directory must be deleted last");

        // 2. Abort cleanup right when deleting committed; prepared is already gone so recovery never rolls back.
        assertThrows(IOException.class, () -> TransactionalDirectoryPublisher.deleteTree(tx, path -> {
            if (path.equals(committed))
                throw new IOException("simulated crash while deleting committed");
            Files.deleteIfExists(path);
        }));
        assertFalse(Files.exists(tx.resolve("prepared")),
                "prepared must already be deleted before attempting to delete committed");
        assertTrue(Files.exists(tx.resolve("owner")),
                "owner must remain until all other children are deleted");

        // Even if committed also vanished before restart while owner + 0.backup remain, recovery is cleanup-only.
        Files.deleteIfExists(committed);
        TransactionalDirectoryPublisher publisher = newPublisher();
        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            assertFalse(lock.recover(), "missing prepared marker must trigger cleanup-only, never rollback");
        }

        assertEquals("committed-content", Files.readString(live));
        assertNoTransactionDirectories(directory);
    }

    /** Recovers the exact prior batch after a child JVM halts abruptly mid-install. */
    @Test
    void childJvmCrashHaltMidInstallIsRecoveredOnNextLockAcquisition(@TempDir Path directory) throws Exception {
        Path alpha = Files.writeString(directory.resolve("alpha.txt"), "prior-alpha");
        Path beta = directory.resolve("beta.txt");
        Path gamma = Files.writeString(directory.resolve("gamma.txt"), "prior-gamma");
        Process child = null;
        try {
            child = new ProcessBuilder(javaExecutable(), "-cp", testClassPath(),
                    StorageCrashHaltProbe.class.getName(), directory.toString())
                    .redirectErrorStream(true)
                    .start();
            assertTrue(child.waitFor(Duration.ofSeconds(10)), "crash-halt probe did not exit");
            assertEquals(StorageCrashHaltProbe.HALT_EXIT_CODE, child.exitValue(), readOutput(child));

            // Confirm the child genuinely stopped mid-install with a mixed directory state.
            assertEquals("replacement-alpha", Files.readString(alpha));
            assertEquals("replacement-beta", Files.readString(beta));
            assertEquals("prior-gamma", Files.readString(gamma));

            TransactionalDirectoryPublisher publisher = newPublisher();
            try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
                assertTrue(lock.recover());
            }

            assertEquals("prior-alpha", Files.readString(alpha));
            assertFalse(Files.exists(beta));
            assertEquals("prior-gamma", Files.readString(gamma));
            assertNoTransactionDirectories(directory);
        } finally {
            if (child != null && child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(Duration.ofSeconds(10));
            }
        }
    }

    /** Invoking recover or publish on a closed DirectoryTransactionLock throws IllegalStateException. */
    @Test
    void useAfterCloseThrowsIllegalStateException(@TempDir Path directory) throws IOException {
        TransactionalDirectoryPublisher publisher = newPublisher();
        DirectoryTransactionLock lock = publisher.acquire(directory);
        lock.close();
        // Second close is idempotent.
        lock.close();

        assertThrows(IllegalStateException.class, lock::recover);
        assertThrows(IllegalStateException.class, () -> lock.recover(() -> true));
        assertThrows(IllegalStateException.class, () -> lock.publish(List.of()));
        assertThrows(IllegalStateException.class, () -> lock.publish(List.of(), PublicationHooks.nonCancellable()));
    }
}
