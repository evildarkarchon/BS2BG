package com.asdasfa.jbs2bg.data;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

import com.asdasfa.jbs2bg.storage.DirectoryTransactionLock;
import com.asdasfa.jbs2bg.storage.StagedFile;
import com.asdasfa.jbs2bg.storage.TransactionalDirectoryPublisher;

/**
 * Thin Settings-domain adapter over {@link TransactionalDirectoryPublisher} for the paired
 * {@code settings.json} and {@code settings_UUNP.json} files.
 */
final class SettingsPairPublisher {
    private static final String STANDARD_FILE_NAME = "settings.json";
    private static final String UUNP_FILE_NAME = "settings_UUNP.json";
    private static final TransactionalDirectoryPublisher PUBLISHER = new TransactionalDirectoryPublisher(
            ".bs2bg-settings.lock", ".bs2bg-settings-stage-", "BS2BG Settings transaction: ", "Settings");

    private SettingsPairPublisher() {
    }

    /**
     * Acquires the exclusive Settings cross-process lock for one existing working directory, polling interruptibly
     * until available.
     *
     * @param directory working directory that owns the Settings pair
     * @return an acquired lock handle whose close releases the operating-system lock
     * @throws IOException when the directory or lock file is invalid, held by this process, or interrupted
     */
    static DirectoryTransactionLock acquire(Path directory) throws IOException {
        return PUBLISHER.acquire(directory);
    }

    /**
     * Attempts to acquire the exclusive Settings cross-process lock immediately without blocking.
     *
     * @param directory working directory that owns the Settings pair
     * @return an immediately acquired lock handle
     * @throws IOException when the directory or lock file is invalid or another writer already holds the lock
     */
    static DirectoryTransactionLock tryAcquire(Path directory) throws IOException {
        return PUBLISHER.tryAcquire(directory);
    }

    /**
     * Restores an owned interrupted Settings transaction under an already-held lock before either source is parsed.
     *
     * @param lock exclusive directory lock held for the Settings working directory
     * @return true only when a prepared uncommitted transaction required prior-state rollback
     * @throws IOException when recovery state is ambiguous, malformed, or cannot restore a coherent pair
     */
    static boolean recover(DirectoryTransactionLock lock) throws IOException {
        return Objects.requireNonNull(lock, "lock").recover();
    }

    /**
     * Recovers an owned Settings journal after the caller wins its non-cancellable commit boundary. Clean directories
     * do not invoke {@code beginCommit}.
     *
     * @param lock        exclusive directory lock held for the Settings working directory
     * @param beginCommit callback invoked before any journal cleanup or rollback when an owned transaction exists
     * @return true only when a prepared uncommitted transaction required prior-state rollback
     * @throws IOException           when owned recovery cannot complete safely
     * @throws CancellationException when cancellation wins before recovery begins
     */
    static boolean recover(DirectoryTransactionLock lock, BooleanSupplier beginCommit) throws IOException {
        return Objects.requireNonNull(lock, "lock").recover(beginCommit);
    }

    /**
     * Stages and atomically publishes both canonical Settings documents under an already-held directory lock.
     *
     * @param lock exclusive directory lock held for the Settings working directory
     * @param pair defensively owned canonical Settings bytes
     * @throws IOException when preflight, staging, installation, or rollback fails
     */
    static void publish(DirectoryTransactionLock lock,
                        SettingsJacksonAdapter.SettingsPairBytes pair) throws IOException {
        Objects.requireNonNull(lock, "lock");
        Objects.requireNonNull(pair, "pair");
        lock.publish(List.of(
                new StagedFile(STANDARD_FILE_NAME, pair::standardUtf8),
                new StagedFile(UUNP_FILE_NAME, pair::uunpUtf8)));
    }
}
