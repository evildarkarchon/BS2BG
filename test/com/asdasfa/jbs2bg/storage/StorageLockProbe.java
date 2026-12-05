package com.asdasfa.jbs2bg.storage;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Child-JVM entry point that waits for the directory lock and publishes a two-file batch once acquired.
 */
public final class StorageLockProbe {
    static final String LOCK_FILE = ".bs2bg-storage-test.lock";
    static final String STAGING_PREFIX = ".bs2bg-storage-stage-";
    static final String OWNER_PREFIX = "BS2BG Storage test transaction: ";

    private StorageLockProbe() {
    }

    /**
     * Signals readiness, then acquires the lock and publishes two replacement files.
     *
     * @param arguments target directory followed by the ready-marker path
     * @throws Exception when signaling, locking, or publication fails
     */
    public static void main(String[] arguments) throws Exception {
        Path directory = Path.of(arguments[0]);
        Files.writeString(Path.of(arguments[1]), "ready");
        TransactionalDirectoryPublisher publisher = new TransactionalDirectoryPublisher(
                LOCK_FILE, STAGING_PREFIX, OWNER_PREFIX, "StorageTest");
        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            lock.recover();
            lock.publish(List.of(
                    new StagedFile("first.txt", () -> "child-first".getBytes(StandardCharsets.UTF_8)),
                    new StagedFile("second.txt", () -> "child-second".getBytes(StandardCharsets.UTF_8))));
        }
    }
}
