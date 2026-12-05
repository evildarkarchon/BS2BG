package com.asdasfa.jbs2bg.storage;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Child-JVM entry point that halts abruptly after installing two of three files so parent recovery can be verified.
 */
public final class StorageCrashHaltProbe {
    static final int HALT_EXIT_CODE = 86;

    private StorageCrashHaltProbe() {
    }

    /**
     * Starts a three-file publication (two replacements and one newly created file) and halts before the third
     * live replacement completes.
     *
     * @param arguments one existing target directory containing {@code alpha.txt} and {@code gamma.txt}
     * @throws Exception when locking, staging, or journal preparation fails prior to halt
     */
    public static void main(String[] arguments) throws Exception {
        Path directory = Path.of(arguments[0]);
        TransactionalDirectoryPublisher publisher = new TransactionalDirectoryPublisher(
                StorageLockProbe.LOCK_FILE, StorageLockProbe.STAGING_PREFIX,
                StorageLockProbe.OWNER_PREFIX, "StorageTest");
        AtomicInteger liveInstalls = new AtomicInteger();
        try (DirectoryTransactionLock lock = publisher.acquire(directory)) {
            lock.publish(List.of(
                    new StagedFile("alpha.txt", () -> "replacement-alpha".getBytes(StandardCharsets.UTF_8)),
                    new StagedFile("beta.txt", () -> "replacement-beta".getBytes(StandardCharsets.UTF_8)),
                    new StagedFile("gamma.txt", () -> "replacement-gamma".getBytes(StandardCharsets.UTF_8))),
                    PublicationHooks.nonCancellable(),
                    (source, target) -> {
                        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING);
                        if (directory.equals(target.getParent()) && liveInstalls.incrementAndGet() == 2)
                            Runtime.getRuntime().halt(HALT_EXIT_CODE);
                    });
        }
    }
}
