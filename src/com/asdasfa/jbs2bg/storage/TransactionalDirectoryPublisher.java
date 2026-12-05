package com.asdasfa.jbs2bg.storage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.FileLockInterruptionException;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Configures and coordinates crash-safe transactional directory publication and cross-process locking.
 *
 * <p>Callers acquire an exclusive {@link DirectoryTransactionLock} via {@link #acquire(Path)},
 * {@link #acquire(Path, Runnable)}, or {@link #tryAcquire(Path)}, and perform all recovery and publication
 * through that lock handle so unlocked mutation is unrepresentable.
 */
public final class TransactionalDirectoryPublisher {
    private static final String OWNER_MARKER = "owner";
    private static final String PREPARED_MARKER = "prepared";
    private static final String PREPARED_STAGED_MARKER = "prepared.staged";
    private static final String COMMITTED_MARKER = "committed";
    private static final String COMMITTED_STAGED_MARKER = "committed.staged";
    private static final int MAX_MARKER_UTF8_BYTES = WindowsFileNamePolicy.MAX_COMPONENT_UTF16_CODE_UNITS * 3;
    private static final long LOCK_POLL_INTERVAL_MILLIS = 50L;

    private final String lockFileName;
    private final String stagingPrefix;
    private final String ownerPrefix;
    private final String domainLabel;

    /**
     * Creates a configured transactional publisher for one domain's lock and staging namespace.
     *
     * @param lockFileName  leaf filename of the directory lock file (for example, {@code .bs2bg-output.lock})
     * @param stagingPrefix prefix of owned transaction staging directories
     * @param ownerPrefix   UTF-8 prefix written to the {@code owner} marker before the staging directory leaf name
     * @param domainLabel   human-readable domain name used in exception messages
     * @throws NullPointerException     when any argument is null
     * @throws IllegalArgumentException when any argument is blank
     */
    public TransactionalDirectoryPublisher(String lockFileName, String stagingPrefix,
                                           String ownerPrefix, String domainLabel) {
        this.lockFileName = requireNonBlank(lockFileName, "lockFileName");
        this.stagingPrefix = requireNonBlank(stagingPrefix, "stagingPrefix");
        this.ownerPrefix = requireNonBlank(ownerPrefix, "ownerPrefix");
        this.domainLabel = requireNonBlank(domainLabel, "domainLabel");
    }

    /**
     * Acquires the exclusive cross-process lock for one existing directory, polling interruptibly until available.
     *
     * @param directory existing non-symlink directory to lock
     * @return an acquired lock handle that owns recovery and publication for the directory
     * @throws IOException when the directory or lock file is invalid, held by this process, or interrupted
     */
    public DirectoryTransactionLock acquire(Path directory) throws IOException {
        return acquireLock(directory, false, null);
    }

    /**
     * Acquires the exclusive cross-process lock for one existing directory with cooperative cancellation checks.
     *
     * @param directory         existing non-symlink directory to lock
     * @param cancellationCheck optional callback run on each poll iteration; may throw {@link CancellationException}
     * @return an acquired lock handle that owns recovery and publication for the directory
     * @throws IOException           when the directory or lock file is invalid, held by this process, or interrupted
     * @throws CancellationException when {@code cancellationCheck} rejects acquisition
     */
    public DirectoryTransactionLock acquire(Path directory, Runnable cancellationCheck) throws IOException {
        return acquireLock(directory, false, cancellationCheck);
    }

    /**
     * Attempts to acquire the exclusive cross-process lock immediately without waiting.
     *
     * @param directory existing non-symlink directory to lock
     * @return an immediately acquired lock handle
     * @throws IOException when the directory or lock file is invalid or another writer already holds the lock
     */
    public DirectoryTransactionLock tryAcquire(Path directory) throws IOException {
        return acquireLock(directory, true, null);
    }

    /**
     * Reports whether a leaf filename collides case-insensitively with this publisher's lock file or staging prefix.
     *
     * @param fileName candidate filename leaf
     * @return true when the name is reserved by this publisher
     */
    public boolean ownsReservedFileName(String fileName) {
        String name = Objects.requireNonNull(fileName, "fileName");
        return lockFileName.equalsIgnoreCase(name) || startsWithStagingPrefix(name);
    }

    /** Returns the human-readable domain label for diagnostic and state errors. */
    String domainLabel() {
        return domainLabel;
    }

    /** Opens and locks the validated directory lock path in polling or immediate mode. */
    private DirectoryTransactionLock acquireLock(Path directory, boolean immediate,
                                                 Runnable cancellationCheck) throws IOException {
        Path owner = Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize();
        if (!Files.isDirectory(owner, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(owner))
            throw new IOException(domainLabel + " directory is not an existing directory: " + owner);
        Path lockPath = owner.resolve(lockFileName).normalize();
        if (!owner.equals(lockPath.getParent()))
            throw new IOException(domainLabel + " lock path escapes directory: " + lockFileName);
        if (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)
                && (!Files.isRegularFile(lockPath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(lockPath))) {
            throw new IOException(domainLabel + " lock path is not a regular file: " + lockPath);
        }

        FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
        try {
            FileLock acquired = immediate ? channel.tryLock() : waitForLock(channel, cancellationCheck);
            if (acquired == null)
                throw new IOException(domainLabel + " lock is already held by another process.");
            return new DirectoryTransactionLock(this, owner, channel, acquired);
        } catch (IOException | RuntimeException | Error exception) {
            try {
                channel.close();
            } catch (IOException closeFailure) {
                exception.addSuppressed(closeFailure);
            }
            if (exception instanceof OverlappingFileLockException)
                throw new IOException(domainLabel + " lock is already held by this process.", exception);
            throw exception;
        }
    }

    /**
     * Polls {@link FileChannel#tryLock()} instead of blocking on {@code FileChannel.lock()}, because interrupting a
     * blocking OS lock call on Windows can stall until the holding process releases the lock.
     */
    private static FileLock waitForLock(FileChannel channel, Runnable cancellationCheck) throws IOException {
        while (true) {
            if (cancellationCheck != null)
                cancellationCheck.run();
            if (Thread.currentThread().isInterrupted())
                throw new FileLockInterruptionException();
            FileLock acquired = channel.tryLock();
            if (acquired != null)
                return acquired;
            try {
                Thread.sleep(LOCK_POLL_INTERVAL_MILLIS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new FileLockInterruptionException();
            }
        }
    }

    /**
     * Recovers one interrupted transaction while the caller holds the directory lock.
     *
     * @param directory   normalized locked directory
     * @param beginCommit commit-admission callback invoked only when an owned transaction exists
     * @param atomicMove  same-filesystem atomic move implementation
     * @param cleanup     staging-directory cleanup implementation
     * @return true only when a prepared uncommitted transaction required prior-state rollback
     * @throws IOException           when recovery state is ambiguous, malformed, or cannot restore prior files
     * @throws CancellationException when {@code beginCommit} returns false before any disk modification
     */
    boolean recover(Path directory, BooleanSupplier beginCommit, AtomicMove atomicMove,
                    TransactionCleanup cleanup) throws IOException {
        Objects.requireNonNull(beginCommit, "beginCommit");
        Objects.requireNonNull(atomicMove, "atomicMove");
        Objects.requireNonNull(cleanup, "cleanup");
        List<Path> candidates;
        try (Stream<Path> entries = Files.list(directory)) {
            candidates = entries.filter(path -> startsWithStagingPrefix(path.getFileName().toString()))
                    .toList();
        }
        List<Path> transactions = new ArrayList<>();
        for (Path candidate : candidates) {
            if (!Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(candidate))
                throw new IOException(domainLabel + " recovery state is not a transaction directory: " + candidate);
            if (hasOwnerMarker(candidate))
                transactions.add(candidate);
        }
        if (transactions.isEmpty())
            return false;
        if (transactions.size() != 1)
            throw new IOException(domainLabel + " recovery found more than one interrupted transaction.");

        Path transaction = transactions.getFirst();
        if (!beginCommit.getAsBoolean())
            throw new CancellationException(domainLabel + " recovery was cancelled before commit.");

        OptionalInt preparedCount = readPreparedCount(transaction);
        if (preparedCount.isEmpty()) {
            // No live destination is modified before the prepared marker becomes visible, and cleanup removes it first.
            cleanup.delete(transaction);
            return false;
        }

        List<Publication> publications = readRecoveryPublications(directory, transaction, preparedCount.getAsInt());
        if (hasCommittedMarker(transaction)) {
            for (Publication publication : publications)
                requireRestored(publication.target, true);
            cleanup.delete(transaction);
            return false;
        }

        IOException recoveryFailure = restorePrior(publications, atomicMove, true);
        if (recoveryFailure != null)
            throw new IOException(domainLabel + " recovery could not restore the complete prior batch.",
                    recoveryFailure);
        cleanup.delete(transaction);
        return true;
    }

    /**
     * Preflights, stages, journals, atomically installs, and cleans one complete batch under an acquired lock.
     */
    void publish(Path directory, List<StagedFile> files, PublicationHooks hooks,
                 AtomicMove atomicMove, TransactionCleanup cleanup) throws IOException {
        Objects.requireNonNull(files, "files");
        Objects.requireNonNull(hooks, "hooks");
        Objects.requireNonNull(atomicMove, "atomicMove");
        Objects.requireNonNull(cleanup, "cleanup");
        List<Publication> publications = preflight(directory, files, hooks);
        if (publications.isEmpty())
            return;

        Path stagingDirectory = Files.createTempDirectory(directory, stagingPrefix);
        boolean preserveRecoveryDirectory = false;
        Throwable publicationFailure = null;
        try {
            // Recovery must recognize ownership before any journal or live destination can be written.
            writeAndFlush(stagingDirectory.resolve(OWNER_MARKER), ownerMarkerBytes(stagingDirectory));
            hooks.beginStaging(publications.size());
            stageFiles(stagingDirectory, publications, hooks);
            hooks.checkCancellation();
            if (!hooks.beginCommit())
                throw new CancellationException(domainLabel + " publication was cancelled before commit.");
            prepareRecoveryJournal(stagingDirectory, publications, atomicMove);
            installFiles(publications, atomicMove);
            commit(stagingDirectory, atomicMove);
        } catch (IOException | RuntimeException | Error failure) {
            publicationFailure = failure;
            try {
                if (hasCommittedMarker(stagingDirectory)) {
                    // An atomic commit move may report failure after becoming visible; the new batch is coherent.
                    publicationFailure = null;
                    return;
                }
            } catch (IOException markerFailure) {
                failure.addSuppressed(markerFailure);
                preserveRecoveryDirectory = true;
                throw failure;
            }
            IOException rollbackFailure = restorePrior(publications, atomicMove, false);
            if (rollbackFailure != null) {
                failure.addSuppressed(rollbackFailure);
                preserveRecoveryDirectory = true;
            }
            throw failure;
        } finally {
            if (!preserveRecoveryDirectory) {
                try {
                    cleanup.delete(stagingDirectory);
                } catch (IOException cleanupFailure) {
                    if (publicationFailure != null)
                        publicationFailure.addSuppressed(cleanupFailure);
                    // When committed, leave the committed journal for deferred recovery rather than deleteOnExit().
                }
            }
        }
    }

    /** Validates every destination name, reserved collision, and target file state before staging or reading bytes. */
    private List<Publication> preflight(Path directory, List<StagedFile> files,
                                        PublicationHooks hooks) throws IOException {
        List<StagedFile> accepted = List.copyOf(files);
        Map<String, List<Path>> existingByName = existingEntries(directory);
        Map<String, StagedFile> filesByName = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        List<Publication> publications = new ArrayList<>(accepted.size());
        for (int index = 0; index < accepted.size(); index++) {
            hooks.checkCancellation();
            StagedFile file = accepted.get(index);
            String fileName = file.fileName();
            WindowsFileNamePolicy.requireSafeLeaf(fileName, domainLabel + " filename");
            if (ownsReservedFileName(fileName))
                throw new IOException(domainLabel + " filename is reserved for transactional publication: " + fileName);
            if (filesByName.put(fileName, file) != null)
                throw new IOException(domainLabel + " filenames collide without regard to case: " + fileName);

            Path target = directory.resolve(fileName).normalize();
            if (!directory.equals(target.getParent()))
                throw new IOException(domainLabel + " escapes the target directory: " + fileName);
            List<Path> matches = existingByName.getOrDefault(fileName, List.of());
            if (matches.size() > 1)
                throw new IOException(domainLabel + " destination is ambiguous without regard to case: " + fileName);
            Path existing = matches.isEmpty() ? null : matches.getFirst();
            if (existing != null && (!Files.isRegularFile(existing, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(existing))) {
                throw new IOException(domainLabel + " destination is not a replaceable regular file: " + existing);
            }
            publications.add(new Publication(file, target, existing, index));
        }
        hooks.checkCancellation();
        return publications;
    }

    /** Lazily fetches and flushes each staged file while honoring cooperative cancellation safe points. */
    private static void stageFiles(Path stagingDirectory, List<Publication> publications,
                                   PublicationHooks hooks) throws IOException {
        for (Publication publication : publications) {
            hooks.checkCancellation();
            byte[] bytes = Objects.requireNonNull(publication.file.content().get(), "staged file content");
            Path staged = stagingDirectory.resolve(publication.index + ".staged");
            try (FileChannel channel = FileChannel.open(staged, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                ByteBuffer content = ByteBuffer.wrap(bytes);
                while (content.hasRemaining()) {
                    hooks.checkCancellation();
                    channel.write(content);
                }
                channel.force(true);
            }
            publication.staged = staged;
            hooks.reportStaged(publication.index + 1L, publications.size());
        }
    }

    /**
     * Forces every target identity and prior-state backup/absence record before atomically exposing {@code prepared}.
     * No live destination is modified until this method completes.
     */
    private static void prepareRecoveryJournal(Path stagingDirectory, List<Publication> publications,
                                               AtomicMove atomicMove) throws IOException {
        for (Publication publication : publications) {
            publication.assignJournalPaths(stagingDirectory);
            writeAndFlush(publication.targetMarker,
                    publication.target.getFileName().toString().getBytes(StandardCharsets.UTF_8));
            if (publication.existing == null) {
                writeAndFlush(publication.absentMarker, new byte[0]);
                continue;
            }
            writeAndFlush(publication.existingMarker,
                    publication.existing.getFileName().toString().getBytes(StandardCharsets.UTF_8));
            Path stagedBackup = publication.backup.resolveSibling(publication.backup.getFileName() + ".staged");
            Files.copy(publication.existing, stagedBackup);
            forceExisting(stagedBackup);
            atomicMove.move(stagedBackup, publication.backup);
        }
        Path stagedMarker = stagingDirectory.resolve(PREPARED_STAGED_MARKER);
        writeAndFlush(stagedMarker, ByteBuffer.allocate(Integer.BYTES).putInt(publications.size()).array());
        atomicMove.move(stagedMarker, stagingDirectory.resolve(PREPARED_MARKER));
    }

    /** Atomically replaces live destinations in batch order after the recovery journal is prepared. */
    private static void installFiles(List<Publication> publications, AtomicMove atomicMove) throws IOException {
        for (Publication publication : publications) {
            try {
                atomicMove.move(publication.staged, publication.target);
                publication.installed = true;
            } catch (IOException | RuntimeException | Error failure) {
                // A provider can complete the side effect and then report failure; rollback must still restore it.
                publication.installed = Files.exists(publication.target, LinkOption.NOFOLLOW_LINKS)
                        && !Files.exists(publication.staged, LinkOption.NOFOLLOW_LINKS);
                throw failure;
            }
        }
    }

    /** Stages and atomically exposes the sole 1-byte commit marker after every live replacement completes. */
    private static void commit(Path stagingDirectory, AtomicMove atomicMove) throws IOException {
        Path stagedMarker = stagingDirectory.resolve(COMMITTED_STAGED_MARKER);
        writeAndFlush(stagedMarker, new byte[]{1});
        atomicMove.move(stagedMarker, stagingDirectory.resolve(COMMITTED_MARKER));
    }

    /**
     * Restores durable prior-state records in reverse order without consuming {@code N.backup} files.
     * Recovery restores every member because process-local install flags were lost; in-process rollback restores
     * members whose atomic move completed or may have completed.
     */
    private IOException restorePrior(List<Publication> publications, AtomicMove atomicMove,
                                     boolean recoverEveryMember) {
        IOException rollbackFailure = null;
        for (int index = publications.size() - 1; index >= 0; index--) {
            Publication publication = publications.get(index);
            try {
                if (!recoverEveryMember && !publication.installed)
                    continue;
                if (publication.existing == null) {
                    Files.deleteIfExists(publication.target);
                    requireRestored(publication.target, false);
                } else {
                    if (!Files.isRegularFile(publication.backup, LinkOption.NOFOLLOW_LINKS)
                            || Files.isSymbolicLink(publication.backup)) {
                        throw new IOException(domainLabel + " prior-state backup is unavailable: "
                                + publication.backup);
                    }
                    Path stagedRestore = publication.backup.resolveSibling(
                            publication.backup.getFileName() + ".restore-staged");
                    Files.copy(publication.backup, stagedRestore, StandardCopyOption.REPLACE_EXISTING);
                    forceExisting(stagedRestore);
                    try {
                        atomicMove.move(stagedRestore, publication.existing);
                    } catch (IOException failure) {
                        if (Files.exists(stagedRestore, LinkOption.NOFOLLOW_LINKS)
                                || !Files.isRegularFile(publication.existing, LinkOption.NOFOLLOW_LINKS)
                                || Files.isSymbolicLink(publication.existing)) {
                            throw failure;
                        }
                    }
                    if (!publication.target.equals(publication.existing))
                        Files.deleteIfExists(publication.target);
                    requireRestored(publication.existing, true);
                }
            } catch (IOException failure) {
                if (rollbackFailure == null)
                    rollbackFailure = new IOException(domainLabel + " rollback could not restore every destination.");
                rollbackFailure.addSuppressed(failure);
            }
        }
        return rollbackFailure;
    }

    /**
     * Checks the directory-bound {@code owner} marker with a bounded read. An absent marker marks an unowned plain
     * directory to ignore; any malformed marker throws loudly rather than silently skipping a corrupted journal.
     */
    private boolean hasOwnerMarker(Path transaction) throws IOException {
        Path marker = transaction.resolve(OWNER_MARKER);
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS))
            return false;
        byte[] expected = ownerMarkerBytes(transaction);
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(marker)
                || Files.size(marker) != expected.length) {
            throw new IOException(domainLabel + " recovery owner marker is malformed: " + marker);
        }
        byte[] actual;
        try (InputStream input = Files.newInputStream(marker, LinkOption.NOFOLLOW_LINKS)) {
            actual = input.readNBytes(expected.length + 1);
        }
        if (!Arrays.equals(actual, expected))
            throw new IOException(domainLabel + " recovery owner marker is malformed: " + marker);
        return true;
    }

    /** Binds the owner marker bytes to the exact staging directory leaf name. */
    private byte[] ownerMarkerBytes(Path transaction) {
        return (ownerPrefix + transaction.getFileName()).getBytes(StandardCharsets.UTF_8);
    }

    /** Reads the bounded 4-byte big-endian {@code prepared} file count, or empty when no live change began. */
    private OptionalInt readPreparedCount(Path transaction) throws IOException {
        Path marker = transaction.resolve(PREPARED_MARKER);
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS))
            return OptionalInt.empty();
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(marker)
                || Files.size(marker) != Integer.BYTES) {
            throw new IOException(domainLabel + " publication prepared marker is malformed: " + marker);
        }
        byte[] bytes;
        try (InputStream input = Files.newInputStream(marker, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(Integer.BYTES + 1);
        }
        if (bytes.length != Integer.BYTES)
            throw new IOException(domainLabel + " publication prepared marker is malformed: " + marker);
        int count = ByteBuffer.wrap(bytes).getInt();
        long entryCount;
        try (Stream<Path> entries = Files.list(transaction)) {
            entryCount = entries.count();
        }
        if (count <= 0 || count > entryCount)
            throw new IOException(domainLabel + " publication prepared marker has an invalid file count: " + count);
        return OptionalInt.of(count);
    }

    /** Reconstructs every bounded target and prior-state record from one prepared journal. */
    private List<Publication> readRecoveryPublications(Path directory, Path transaction, int count)
            throws IOException {
        Map<String, Path> targets = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        List<Publication> publications = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            String member = Integer.toString(index);
            String targetName = readLeafMarker(transaction.resolve(member + ".target"));
            if (ownsReservedFileName(targetName))
                throw new IOException(domainLabel + " recovery target uses a reserved filename: " + targetName);
            Path target = directory.resolve(targetName).normalize();
            if (!directory.equals(target.getParent()) || targets.put(targetName, target) != null)
                throw new IOException(domainLabel + " recovery contains an ambiguous target: " + targetName);

            Path backup = transaction.resolve(member + ".backup");
            Path existingMarker = transaction.resolve(member + ".existing");
            Path absentMarker = transaction.resolve(member + ".absent");
            boolean hasBackup = Files.exists(backup, LinkOption.NOFOLLOW_LINKS);
            boolean hasExisting = Files.exists(existingMarker, LinkOption.NOFOLLOW_LINKS);
            boolean wasAbsent = Files.exists(absentMarker, LinkOption.NOFOLLOW_LINKS);
            if (wasAbsent == (hasBackup || hasExisting) || hasBackup != hasExisting) {
                throw new IOException(domainLabel + " recovery member has incomplete or conflicting prior state: "
                        + member);
            }

            Path existing = null;
            if (hasBackup) {
                if (!Files.isRegularFile(backup, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(backup))
                    throw new IOException(domainLabel + " recovery backup is not a regular file: " + backup);
                String existingName = readLeafMarker(existingMarker);
                if (String.CASE_INSENSITIVE_ORDER.compare(targetName, existingName) != 0)
                    throw new IOException(domainLabel + " recovery prior destination does not match its target: "
                            + member);
                existing = directory.resolve(existingName).normalize();
                if (!directory.equals(existing.getParent()))
                    throw new IOException(domainLabel + " recovery prior destination escapes its directory: "
                            + existingName);
            } else if (!Files.isRegularFile(absentMarker, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(absentMarker) || Files.size(absentMarker) != 0L) {
                throw new IOException(domainLabel + " recovery absence marker is malformed: " + absentMarker);
            }

            Publication publication = new Publication(target, existing, index);
            publication.assignJournalPaths(transaction);
            publications.add(publication);
        }
        return publications;
    }

    /** Reads one bounded UTF-8 filename marker strictly and validates it as a safe Windows leaf. */
    private String readLeafMarker(Path marker) throws IOException {
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(marker))
            throw new IOException(domainLabel + " recovery filename marker is not a regular file: " + marker);
        long size = Files.size(marker);
        if (size <= 0L || size > MAX_MARKER_UTF8_BYTES)
            throw new IOException(domainLabel + " recovery filename marker has an invalid size: " + marker);
        byte[] bytes;
        try (InputStream input = Files.newInputStream(marker, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MAX_MARKER_UTF8_BYTES + 1);
        }
        if (bytes.length == 0 || bytes.length > MAX_MARKER_UTF8_BYTES)
            throw new IOException(domainLabel + " recovery filename marker has an invalid size: " + marker);
        String name;
        try {
            name = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException exception) {
            throw new IOException(domainLabel + " recovery filename marker is not valid UTF-8: " + marker, exception);
        }
        WindowsFileNamePolicy.requireSafeLeaf(name, domainLabel + " recovery filename");
        return name;
    }

    /** Checks the exact 1-byte {@code {1}} commit marker with a bounded read. */
    private boolean hasCommittedMarker(Path transaction) throws IOException {
        Path marker = transaction.resolve(COMMITTED_MARKER);
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS))
            return false;
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(marker)
                || Files.size(marker) != 1L) {
            throw new IOException(domainLabel + " publication commit marker is malformed: " + marker);
        }
        byte[] bytes;
        try (InputStream input = Files.newInputStream(marker, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(2);
        }
        if (bytes.length != 1 || bytes[0] != 1)
            throw new IOException(domainLabel + " publication commit marker is malformed: " + marker);
        return true;
    }

    /** Verifies rollback or committed recovery leaves the expected regular file or absence. */
    private void requireRestored(Path target, boolean shouldExist) throws IOException {
        boolean regular = Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(target);
        if (shouldExist && !regular)
            throw new IOException(domainLabel + " destination is not a regular file: " + target);
        if (!shouldExist && Files.exists(target, LinkOption.NOFOLLOW_LINKS))
            throw new IOException(domainLabel + " prior absence was not restored: " + target);
    }

    /** Reports whether a leaf name starts with this publisher's staging prefix, ignoring case. */
    private boolean startsWithStagingPrefix(String fileName) {
        return fileName.regionMatches(true, 0, stagingPrefix, 0, stagingPrefix.length());
    }

    /** Indexes existing directory entries by case-insensitive Windows destination identity. */
    private static Map<String, List<Path>> existingEntries(Path directory) throws IOException {
        Map<String, List<Path>> existingByName = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        try (Stream<Path> entries = Files.list(directory)) {
            entries.forEach(path -> existingByName.computeIfAbsent(
                    path.getFileName().toString(), ignored -> new ArrayList<>()).add(path));
        }
        return existingByName;
    }

    /** Forces a copied file's data and metadata to disk before exposing it via atomic rename. */
    private static void forceExisting(Path target) throws IOException {
        try (FileChannel channel = FileChannel.open(target, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    /** Writes every byte to a newly created marker file and forces it to storage. */
    private static void writeAndFlush(Path target, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(target, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            ByteBuffer content = ByteBuffer.wrap(bytes);
            while (content.hasRemaining())
                channel.write(content);
            channel.force(true);
        }
    }

    /** Performs a required same-filesystem atomic move for journal, install, commit, and rollback transitions. */
    static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            throw new IOException("The target filesystem does not support atomic file replacement.", exception);
        }
    }

    /**
     * Deletes one owned transaction directory in crash-safe order: {@code prepared} first, then all remaining
     * children deepest-first except {@code owner}, then {@code owner}, then the staging directory itself.
     * Deleting {@code prepared} before {@code committed} guarantees an interrupted post-commit cleanup can never
     * leave an owned, prepared, uncommitted journal that would roll back a committed batch.
     */
    static void deleteTree(Path directory) throws IOException {
        deleteTree(directory, Files::deleteIfExists);
    }

    /** Package-private deletion seam allowing deterministic verification of crash-safe cleanup order. */
    static void deleteTree(Path directory, PathDeleter deleter) throws IOException {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS))
            return;
        deleter.deleteIfExists(directory.resolve(PREPARED_MARKER));
        Path ownerMarker = directory.resolve(OWNER_MARKER);
        try (Stream<Path> paths = Files.walk(directory)) {
            List<Path> children = paths
                    .filter(path -> !path.equals(directory) && !path.equals(ownerMarker))
                    .sorted(Comparator.reverseOrder())
                    .toList();
            for (Path path : children)
                deleter.deleteIfExists(path);
        }
        deleter.deleteIfExists(ownerMarker);
        deleter.deleteIfExists(directory);
    }

    /** Rejects null or blank configuration strings. */
    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank())
            throw new IllegalArgumentException(name + " must not be blank.");
        return value;
    }

    /** Same-filesystem atomic move seam kept package-private for deterministic transaction fault tests. */
    @FunctionalInterface
    interface AtomicMove {
        /**
         * Moves one staged, backup, marker, or restore file as a single atomic filesystem operation.
         *
         * @param source existing source path
         * @param target sibling destination path to replace atomically
         * @throws IOException when the atomic move fails
         */
        void move(Path source, Path target) throws IOException;
    }

    /** Transaction cleanup seam kept package-private for deterministic post-commit and rollback cleanup tests. */
    @FunctionalInterface
    interface TransactionCleanup {
        /**
         * Deletes one owned staging directory after commit, cancellation, or complete rollback.
         *
         * @param transaction owned staging directory
         * @throws IOException when cleanup fails
         */
        void delete(Path transaction) throws IOException;
    }

    /** Single-path deletion seam kept package-private for verifying crash-safe cleanup ordering. */
    @FunctionalInterface
    interface PathDeleter {
        /**
         * Deletes one path if it exists.
         *
         * @param path path to delete
         * @throws IOException when deletion fails
         */
        void deleteIfExists(Path path) throws IOException;
    }

    /** Command-local state for one member of a transactional directory publication or recovery pass. */
    private static final class Publication {
        private final StagedFile file;
        private final Path target;
        private final Path existing;
        private final int index;
        private Path staged;
        private Path backup;
        private Path targetMarker;
        private Path existingMarker;
        private Path absentMarker;
        private boolean installed;

        /** Captures one preflighted destination prior to staging. */
        private Publication(StagedFile file, Path target, Path existing, int index) {
            this.file = file;
            this.target = target;
            this.existing = existing;
            this.index = index;
        }

        /** Reconstructs one journal member during crash recovery. */
        private Publication(Path target, Path existing, int index) {
            this.file = null;
            this.target = target;
            this.existing = existing;
            this.index = index;
        }

        /** Binds this member's indexed journal marker paths inside the transaction directory. */
        private void assignJournalPaths(Path stagingDirectory) {
            String member = Integer.toString(index);
            backup = stagingDirectory.resolve(member + ".backup");
            targetMarker = stagingDirectory.resolve(member + ".target");
            existingMarker = stagingDirectory.resolve(member + ".existing");
            absentMarker = stagingDirectory.resolve(member + ".absent");
        }
    }
}
