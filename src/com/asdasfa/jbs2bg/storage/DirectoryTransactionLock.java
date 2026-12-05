package com.asdasfa.jbs2bg.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/**
 * Acquired exclusive cross-process directory lock through which recovery and transactional publication execute.
 *
 * <p>Calling {@link #recover()}, {@link #recover(BooleanSupplier)}, {@link #publish(List)}, or
 * {@link #publish(List, PublicationHooks)} after {@link #close()} fails with {@link IllegalStateException}.
 */
public final class DirectoryTransactionLock implements AutoCloseable {
    private final TransactionalDirectoryPublisher publisher;
    private final Path directory;
    private final FileChannel channel;
    private final FileLock lock;
    private boolean closed;

    /** Captures the owning publisher, normalized directory, open lock channel, and exclusive OS lock. */
    DirectoryTransactionLock(TransactionalDirectoryPublisher publisher, Path directory,
                             FileChannel channel, FileLock lock) {
        this.publisher = publisher;
        this.directory = directory;
        this.channel = channel;
        this.lock = lock;
    }

    /**
     * Recovers any interrupted owned transaction in this locked directory without pre-commit cancellation.
     *
     * @return true only when a prepared uncommitted transaction required prior-state rollback
     * @throws IOException           when recovery state is ambiguous, malformed, or cannot restore prior files
     * @throws IllegalStateException when this lock has already been closed
     */
    public boolean recover() throws IOException {
        return recover(() -> true);
    }

    /**
     * Recovers any interrupted owned transaction after the caller accepts commit admission. Clean directories do
     * not invoke {@code beginCommit}.
     *
     * @param beginCommit callback invoked before any disk cleanup or rollback when an owned transaction exists
     * @return true only when a prepared uncommitted transaction required prior-state rollback
     * @throws IOException           when recovery state is ambiguous, malformed, or cannot restore prior files
     * @throws CancellationException when {@code beginCommit} returns false
     * @throws IllegalStateException when this lock has already been closed
     */
    public boolean recover(BooleanSupplier beginCommit) throws IOException {
        return recover(beginCommit, TransactionalDirectoryPublisher::moveAtomically,
                TransactionalDirectoryPublisher::deleteTree);
    }

    /** Package-private recovery seam with injectable atomic move and cleanup hooks for deterministic fault tests. */
    boolean recover(BooleanSupplier beginCommit, TransactionalDirectoryPublisher.AtomicMove atomicMove,
                    TransactionalDirectoryPublisher.TransactionCleanup cleanup) throws IOException {
        ensureOpen();
        return publisher.recover(directory, beginCommit, atomicMove, cleanup);
    }

    /**
     * Publishes a complete batch of files transactionally using non-cancellable hooks.
     *
     * @param files files to preflight, stage, and atomically install
     * @throws IOException           when preflight, staging, installation, or rollback fails
     * @throws IllegalStateException when this lock has already been closed
     */
    public void publish(List<StagedFile> files) throws IOException {
        publish(files, PublicationHooks.nonCancellable());
    }

    /**
     * Publishes a complete batch of files transactionally with cooperative cancellation and staging progress hooks.
     *
     * @param files files to preflight, stage, and atomically install
     * @param hooks cancellation, progress, and commit-linearization callbacks
     * @throws IOException           when preflight, staging, installation, or rollback fails
     * @throws CancellationException when cancellation wins before transactional replacement begins
     * @throws IllegalStateException when this lock has already been closed
     */
    public void publish(List<StagedFile> files, PublicationHooks hooks) throws IOException {
        publish(files, hooks, TransactionalDirectoryPublisher::moveAtomically,
                TransactionalDirectoryPublisher::deleteTree);
    }

    /** Package-private publication seam with injectable atomic move hook for deterministic fault tests. */
    void publish(List<StagedFile> files, PublicationHooks hooks,
                 TransactionalDirectoryPublisher.AtomicMove atomicMove) throws IOException {
        publish(files, hooks, atomicMove, TransactionalDirectoryPublisher::deleteTree);
    }

    /** Package-private publication seam with injectable atomic move and cleanup hooks for deterministic fault tests. */
    void publish(List<StagedFile> files, PublicationHooks hooks,
                 TransactionalDirectoryPublisher.AtomicMove atomicMove,
                 TransactionalDirectoryPublisher.TransactionCleanup cleanup) throws IOException {
        ensureOpen();
        publisher.publish(directory, files, hooks, atomicMove, cleanup);
    }

    /**
     * Releases the exclusive operating-system lock and closes its channel, retaining both failures via
     * {@link Throwable#addSuppressed(Throwable)} if both fail.
     *
     * @throws IOException when releasing the lock or closing the channel fails
     */
    @Override
    public void close() throws IOException {
        if (closed)
            return;
        closed = true;
        IOException failure = null;
        try {
            lock.release();
        } catch (IOException exception) {
            failure = exception;
        }
        try {
            channel.close();
        } catch (IOException exception) {
            if (failure == null)
                failure = exception;
            else
                failure.addSuppressed(exception);
        }
        if (failure != null)
            throw failure;
    }

    /** Rejects recovery or publication after the directory lock has been closed. */
    private void ensureOpen() {
        if (closed)
            throw new IllegalStateException(publisher.domainLabel() + " directory lock has already been closed.");
    }
}
