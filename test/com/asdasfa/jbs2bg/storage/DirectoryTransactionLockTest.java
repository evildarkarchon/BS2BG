package com.asdasfa.jbs2bg.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.channels.FileLockInterruptionException;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies cross-process OS locking, immediate tryAcquire, interruptible polling, and cooperative cancellation.
 */
final class DirectoryTransactionLockTest {
    private static TransactionalDirectoryPublisher newPublisher() {
        return new TransactionalDirectoryPublisher(
                StorageLockProbe.LOCK_FILE, StorageLockProbe.STAGING_PREFIX,
                StorageLockProbe.OWNER_PREFIX, "StorageTest");
    }

    private static String javaExecutable() {
        String executable = System.getProperty("os.name", "").startsWith("Windows") ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", executable).toString();
    }

    private static String testClassPath() {
        return System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    }

    private static boolean awaitFile(Path marker, Duration timeout) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            if (Files.isRegularFile(marker))
                return true;
            Thread.sleep(10);
        }
        return Files.isRegularFile(marker);
    }

    private static String readOutput(Process process) throws IOException {
        return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    /** Child JVM waits while parent holds the lock, then acquires and publishes immediately upon release. */
    @Test
    void childProcessWaitsUntilDirectoryLockIsReleased(@TempDir Path directory) throws Exception {
        Path first = Files.writeString(directory.resolve("first.txt"), "prior-first");
        Path second = Files.writeString(directory.resolve("second.txt"), "prior-second");
        Path ready = directory.resolve("probe.ready");
        TransactionalDirectoryPublisher publisher = newPublisher();
        Process child = null;
        try {
            try (DirectoryTransactionLock _ = publisher.acquire(directory)) {
                child = new ProcessBuilder(javaExecutable(), "-cp", testClassPath(),
                        StorageLockProbe.class.getName(), directory.toString(), ready.toString())
                        .redirectErrorStream(true)
                        .start();
                assertTrue(awaitFile(ready, Duration.ofSeconds(10)), "child did not reach lock acquisition");
                Thread.sleep(250);
                assertTrue(child.isAlive(), "child published while parent held the directory lock");
                assertEquals("prior-first", Files.readString(first));
                assertEquals("prior-second", Files.readString(second));
            }

            assertTrue(child.waitFor(Duration.ofSeconds(10)), "child did not complete after parent released lock");
            assertEquals(0, child.exitValue(), readOutput(child));
            assertEquals("child-first", Files.readString(first));
            assertEquals("child-second", Files.readString(second));
        } finally {
            if (child != null && child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(Duration.ofSeconds(10));
            }
        }
    }

    /** tryAcquire fails immediately when another OS process holds the lock, and wraps same-JVM overlap. */
    @Test
    void tryAcquireFailsImmediatelyWhenHeldByChildOrCurrentProcess(@TempDir Path directory) throws Exception {
        Path ready = directory.resolve("hold.ready");
        Path release = directory.resolve("hold.release");
        TransactionalDirectoryPublisher publisher = newPublisher();
        Process child = null;
        try {
            child = new ProcessBuilder(javaExecutable(), "-cp", testClassPath(),
                    StorageLockHoldProbe.class.getName(), directory.toString(),
                    ready.toString(), release.toString())
                    .redirectErrorStream(true)
                    .start();
            assertTrue(awaitFile(ready, Duration.ofSeconds(10)), "child did not acquire lock");

            Instant start = Instant.now();
            IOException crossProcessFailure = assertThrows(IOException.class, () -> publisher.tryAcquire(directory));
            assertTrue(Duration.between(start, Instant.now()).compareTo(Duration.ofSeconds(2)) < 0,
                    "tryAcquire must not block");
            assertTrue(crossProcessFailure.getMessage().contains("another process"));

            Files.writeString(release, "release");
            assertTrue(child.waitFor(Duration.ofSeconds(10)), "child did not release lock");
            assertEquals(0, child.exitValue(), readOutput(child));

            // Same-JVM overlapping lock wraps OverlappingFileLockException in IOException.
            try (DirectoryTransactionLock _ = publisher.tryAcquire(directory)) {
                IOException overlap = assertThrows(IOException.class, () -> publisher.tryAcquire(directory));
                assertInstanceOf(OverlappingFileLockException.class, overlap.getCause());
            }
        } finally {
            if (child != null && child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(Duration.ofSeconds(10));
            }
        }
    }

    /** Interrupting a thread polling acquire while a child holds the lock throws FileLockInterruptionException. */
    @Test
    void acquireIsInterruptibleWhileChildProcessHoldsLock(@TempDir Path directory) throws Exception {
        Path ready = directory.resolve("hold.ready");
        Path release = directory.resolve("hold.release");
        TransactionalDirectoryPublisher publisher = newPublisher();
        Process child = null;
        try {
            child = new ProcessBuilder(javaExecutable(), "-cp", testClassPath(),
                    StorageLockHoldProbe.class.getName(), directory.toString(),
                    ready.toString(), release.toString())
                    .redirectErrorStream(true)
                    .start();
            assertTrue(awaitFile(ready, Duration.ofSeconds(10)), "child did not acquire lock");

            CountDownLatch started = new CountDownLatch(1);
            AtomicReference<Throwable> thrown = new AtomicReference<>();
            AtomicBoolean interruptPreserved = new AtomicBoolean();
            Thread waiter = new Thread(() -> {
                started.countDown();
                try (DirectoryTransactionLock _ = publisher.acquire(directory)) {
                    thrown.set(new AssertionError("acquired lock while child still held it"));
                } catch (Throwable failure) {
                    interruptPreserved.set(Thread.currentThread().isInterrupted());
                    thrown.set(failure);
                }
            }, "storage-lock-interrupt-waiter");
            waiter.start();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            Thread.sleep(150);
            assertTrue(waiter.isAlive(), "waiter exited before interruption");

            waiter.interrupt();
            waiter.join(5000);
            assertFalse(waiter.isAlive(), "waiter hung after interruption");
            assertInstanceOf(FileLockInterruptionException.class, thrown.get());
            assertTrue(interruptPreserved.get(), "interrupt status must be preserved");

            // Pre-interrupted thread fails immediately with interrupt flag preserved.
            Thread.currentThread().interrupt();
            try {
                assertThrows(FileLockInterruptionException.class, () -> publisher.acquire(directory));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }

            Files.writeString(release, "release");
            assertTrue(child.waitFor(Duration.ofSeconds(10)), "child did not release lock");
            assertEquals(0, child.exitValue(), readOutput(child));
        } finally {
            if (child != null && child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(Duration.ofSeconds(10));
            }
        }
    }

    /** Cooperative cancellationCheck aborts acquire promptly while a child process holds the lock. */
    @Test
    void acquireHonorsCooperativeCancellationCheckDuringLockWait(@TempDir Path directory) throws Exception {
        Path ready = directory.resolve("hold.ready");
        Path release = directory.resolve("hold.release");
        TransactionalDirectoryPublisher publisher = newPublisher();
        Process child = null;
        try {
            child = new ProcessBuilder(javaExecutable(), "-cp", testClassPath(),
                    StorageLockHoldProbe.class.getName(), directory.toString(),
                    ready.toString(), release.toString())
                    .redirectErrorStream(true)
                    .start();
            assertTrue(awaitFile(ready, Duration.ofSeconds(10)), "child did not acquire lock");

            AtomicInteger polls = new AtomicInteger();
            CancellationException cancelled = assertThrows(CancellationException.class,
                    () -> publisher.acquire(directory, () -> {
                        if (polls.incrementAndGet() >= 3)
                            throw new CancellationException("cancelled while waiting for lock");
                    }));
            assertEquals("cancelled while waiting for lock", cancelled.getMessage());
            assertEquals(3, polls.get());

            Files.writeString(release, "release");
            assertTrue(child.waitFor(Duration.ofSeconds(10)), "child did not release lock");
            assertEquals(0, child.exitValue(), readOutput(child));

            // Subsequent acquisition succeeds cleanly, proving cancelled acquire closed its channel.
            try (DirectoryTransactionLock lock = publisher.tryAcquire(directory)) {
                assertFalse(lock.recover());
            }
        } finally {
            if (child != null && child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(Duration.ofSeconds(10));
            }
        }
    }

    /** Rejects non-existent directories, non-directory targets, and non-regular lock paths. */
    @Test
    void rejectsInvalidDirectoryAndLockPaths(@TempDir Path directory) throws IOException {
        TransactionalDirectoryPublisher publisher = newPublisher();
        Path missing = directory.resolve("does-not-exist");
        Path regularFile = Files.writeString(directory.resolve("file.txt"), "data");

        assertThrows(IOException.class, () -> publisher.acquire(missing));
        assertThrows(IOException.class, () -> publisher.tryAcquire(regularFile));

        Path lockAsDir = Files.createDirectory(directory.resolve(StorageLockProbe.LOCK_FILE));
        assertThrows(IOException.class, () -> publisher.acquire(directory));
        assertThrows(IOException.class, () -> publisher.tryAcquire(directory));
        Files.delete(lockAsDir);
    }
}
