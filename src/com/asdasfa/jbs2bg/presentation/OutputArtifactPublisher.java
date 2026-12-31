package com.asdasfa.jbs2bg.presentation;

import java.io.Closeable;
import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileLockInterruptionException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;

import com.asdasfa.jbs2bg.storage.DirectoryTransactionLock;
import com.asdasfa.jbs2bg.storage.PublicationHooks;
import com.asdasfa.jbs2bg.storage.StagedFile;
import com.asdasfa.jbs2bg.storage.TransactionalDirectoryPublisher;

/**
 * Preflights, stages, and transactionally publishes complete accepted Output artifact sets.
 */
public final class OutputArtifactPublisher {
    private static final TransactionalDirectoryPublisher PUBLISHER = new TransactionalDirectoryPublisher(
            ".bs2bg-output.lock",
            ".bs2bg-output-stage-",
            "BS2BG Output transaction: ",
            "Output");

    private OutputArtifactPublisher() {
    }

    /**
     * Publishes a complete artifact set through the non-cancellable publication hooks.
     *
     * @param targetDirectory existing destination directory
     * @param artifacts       complete accepted artifact set
     * @throws IOException when preflight, staging, replacement, or rollback fails
     */
    public static void publishAll(Path targetDirectory, List<? extends OutputArtifact> artifacts)
            throws IOException {
        publishAll(targetDirectory, artifacts, PublicationHooks.nonCancellable());
    }

    /**
     * Publishes a complete artifact set with cooperative pre-commit cancellation and staging progress.
     *
     * @param targetDirectory existing destination directory
     * @param artifacts       complete accepted artifact set
     * @param hooks           cancellation, progress, and commit-linearization receiver
     * @throws IOException           when preflight, staging, replacement, or rollback fails
     * @throws CancellationException when cancellation wins before transactional replacement
     */
    public static void publishAll(Path targetDirectory, List<? extends OutputArtifact> artifacts,
                                  PublicationHooks hooks) throws IOException {
        publishAll(targetDirectory, artifacts, hooks, DirectoryTransactionLock::close);
    }

    /**
     * Publishes with an injectable lock close so a post-commit close failure can be verified without relying on
     * provider-specific filesystem faults. The closer must release the acquired lock even when it reports failure.
     *
     * @param targetDirectory existing destination directory
     * @param artifacts       complete accepted artifact set
     * @param hooks           cancellation, progress, and commit-linearization receiver
     * @param lockCloser      releases the acquired destination lock
     * @throws IOException           when publication fails before its complete batch has committed
     * @throws CancellationException when cancellation wins before transactional replacement
     */
    static void publishAll(Path targetDirectory, List<? extends OutputArtifact> artifacts,
                           PublicationHooks hooks, LockCloser lockCloser) throws IOException {
        Objects.requireNonNull(hooks, "hooks");
        Objects.requireNonNull(lockCloser, "lockCloser");
        DirectoryTransactionLock directoryLock;
        try {
            directoryLock = PUBLISHER.acquire(targetDirectory, hooks::checkCancellation);
        } catch (FileLockInterruptionException | ClosedByInterruptException interrupted) {
            // A job cancellation interrupts the worker while polling for the lock; prefer cooperative CancellationException.
            hooks.checkCancellation();
            throw interrupted;
        }
        Closeable ownedLock = () -> lockCloser.close(directoryLock);
        boolean published = false;
        try (ownedLock) {
            hooks.checkCancellation();
            // Once admitted, prior-transaction housekeeping must finish without leaving another mixed batch.
            directoryLock.recover();
            List<StagedFile> stagedFiles = toStagedFiles(artifacts);
            directoryLock.publish(stagedFiles, hooks);
            published = true;
        } catch (IOException failure) {
            if (!published)
                throw failure;
            // The batch is already committed; lock cleanup cannot turn installed bytes into a failed export.
        }
    }

    /** Converts accepted Output artifacts into lazily read storage entries while rejecting null inputs. */
    private static List<StagedFile> toStagedFiles(List<? extends OutputArtifact> artifacts) {
        List<? extends OutputArtifact> accepted = List.copyOf(Objects.requireNonNull(artifacts, "artifacts"));
        List<StagedFile> stagedFiles = new ArrayList<>(accepted.size());
        for (OutputArtifact artifact : accepted)
            stagedFiles.add(new StagedFile(artifact.getFileName(), artifact::getBytes));
        return stagedFiles;
    }

    /** Destination lock close injected only for deterministic post-commit fault tests. */
    @FunctionalInterface
    interface LockCloser {
        /**
         * Releases the lock, then reports any close failure.
         *
         * @param lock acquired lock owned by this publication
         * @throws IOException when releasing the lock fails
         */
        void close(DirectoryTransactionLock lock) throws IOException;
    }
}
