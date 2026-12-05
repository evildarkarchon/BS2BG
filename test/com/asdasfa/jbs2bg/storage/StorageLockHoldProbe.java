package com.asdasfa.jbs2bg.storage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

/**
 * Child-JVM entry point that acquires and holds a directory lock until signaled to release.
 */
public final class StorageLockHoldProbe {
    private StorageLockHoldProbe() {
    }

    /**
     * Acquires the directory lock, writes the ready marker, and holds the lock until the release marker appears.
     *
     * @param arguments target directory, ready-marker path, and release-marker path
     * @throws Exception when locking or file coordination fails
     */
    public static void main(String[] arguments) throws Exception {
        Path directory = Path.of(arguments[0]);
        Path ready = Path.of(arguments[1]);
        Path release = Path.of(arguments[2]);
        TransactionalDirectoryPublisher publisher = new TransactionalDirectoryPublisher(
                StorageLockProbe.LOCK_FILE, StorageLockProbe.STAGING_PREFIX,
                StorageLockProbe.OWNER_PREFIX, "StorageTest");
        try (DirectoryTransactionLock _ = publisher.acquire(directory)) {
            Files.writeString(ready, "locked");
            Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
            while (Instant.now().isBefore(deadline) && !Files.exists(release))
                Thread.sleep(20);
        }
    }
}
