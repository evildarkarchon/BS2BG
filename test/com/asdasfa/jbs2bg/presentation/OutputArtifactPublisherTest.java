package com.asdasfa.jbs2bg.presentation;

import static com.asdasfa.jbs2bg.data.SettingsTestSupport.emptySettings;
import static com.asdasfa.jbs2bg.data.SettingsTestSupport.emptySnapshot;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.asdasfa.jbs2bg.project.ProjectSession;
import com.asdasfa.jbs2bg.project.SliderPresetEdits;
import com.asdasfa.jbs2bg.storage.DirectoryTransactionLock;
import com.asdasfa.jbs2bg.storage.PublicationHooks;
import com.asdasfa.jbs2bg.storage.TransactionalDirectoryPublisher;

/**
 * Verifies Output adapter semantics over the shared transactional directory publication seam.
 */
public final class OutputArtifactPublisherTest {
    /** Creates the Output publisher adapter test suite. */
    public OutputArtifactPublisherTest() {
    }

    /** Resolves the exact Java executable running the Maven test process. */
    private static String javaExecutable() {
        String executable = System.getProperty("os.name", "").startsWith("Windows") ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", executable).toString();
    }

    /** Returns Surefire's complete test class path, falling back to the current JVM class path. */
    private static String testClassPath() {
        return System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    }

    /** Waits for the child signal without depending on process output buffering. */
    private static boolean awaitFile(Path marker, Duration timeout) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            if (Files.isRegularFile(marker))
                return true;
            Thread.sleep(10);
        }
        return Files.isRegularFile(marker);
    }

    /** Reads completed child output for assertion diagnostics. */
    private static String readOutput(Process process) throws IOException {
        return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    /** Batch publication writes every accepted artifact byte and leaves unrelated files untouched. */
    @Test
    void publishesTheCompleteAcceptedArtifactSetWithoutDeletingUnrelatedFiles(@TempDir Path targetDirectory)
            throws Exception {
        ProjectGeneratedOutput output = generatedOutput("Alpha", "Zulu");
        Path unrelated = targetDirectory.resolve("stale.json");
        Files.writeString(unrelated, "preserved");

        byte[] exposed = output.getArtifacts().getFirst().getBytes();
        exposed[0] = 'x';
        OutputArtifactPublisher.publishAll(targetDirectory, output.getArtifacts());

        for (OutputArtifact artifact : output.getArtifacts())
            assertArrayEquals(artifact.getBytes(), Files.readAllBytes(targetDirectory.resolve(artifact.getFileName())));
        assertEquals("preserved", Files.readString(unrelated));
        assertNoTransactionDirectory(targetDirectory);
    }

    /** Rejects null artifact lists or elements and lets an empty batch succeed without staging or commit. */
    @Test
    void rejectsNullArtifactsAndSkipsStagingForAnEmptyBatch(@TempDir Path targetDirectory) throws Exception {
        List<OutputArtifact> withNullElement = new ArrayList<>();
        withNullElement.add(null);
        assertThrows(NullPointerException.class,
                () -> OutputArtifactPublisher.publishAll(targetDirectory, null));
        assertThrows(NullPointerException.class,
                () -> OutputArtifactPublisher.publishAll(targetDirectory, withNullElement));
        assertThrows(NullPointerException.class,
                () -> OutputArtifactPublisher.publishAll(targetDirectory, List.of(), null));

        AtomicInteger cancellationChecks = new AtomicInteger();
        OutputArtifactPublisher.publishAll(targetDirectory, List.of(),
                new PublicationHooks() {
                    @Override
                    public void checkCancellation() {
                        cancellationChecks.incrementAndGet();
                    }

                    @Override
                    public void beginStaging(long totalFiles) {
                        throw new AssertionError("empty batch reached staging");
                    }

                    @Override
                    public void reportStaged(long completedFiles, long totalFiles) {
                        throw new AssertionError("empty batch reported progress");
                    }

                    @Override
                    public boolean beginCommit() {
                        throw new AssertionError("empty batch reached commit");
                    }
                });

        assertTrue(cancellationChecks.get() > 0);
        assertNoTransactionDirectory(targetDirectory);
    }

    /** One conflicting destination rejects the complete batch lazily before reading artifact bytes or changing files. */
    @Test
    void preflightsEveryTargetConflictBeforeStagingBytes(@TempDir Path targetDirectory) throws Exception {
        Path prior = targetDirectory.resolve("templates.ini");
        Files.writeString(prior, "prior");
        Files.createDirectory(targetDirectory.resolve("Zulu.json"));
        AtomicInteger byteReads = new AtomicInteger();
        List<OutputArtifact> artifacts = List.of(
                new CountingArtifact("templates.ini", "replacement", byteReads),
                new CountingArtifact("Zulu.json", "blocked", byteReads));

        assertThrows(IOException.class, () -> OutputArtifactPublisher.publishAll(targetDirectory, artifacts));

        assertEquals(0, byteReads.get(), "artifact bytes must not be read when preflight fails");
        assertEquals("prior", Files.readString(prior));
        assertNoTransactionDirectory(targetDirectory);
    }

    /** Unsafe Windows leaves and case-insensitive collisions are rejected before staging begins. */
    @Test
    void rejectsUnsafeAndCaseInsensitiveCollidingArtifactNames(@TempDir Path targetDirectory) {
        OutputArtifact unsafe = new TestArtifact("NUL.txt", "unsafe");
        OutputArtifact alpha = new TestArtifact("Alpha.json", "one");
        OutputArtifact colliding = new TestArtifact("alpha.JSON", "two");

        assertThrows(IOException.class,
                () -> OutputArtifactPublisher.publishAll(targetDirectory, List.of(unsafe)));
        assertThrows(IOException.class,
                () -> OutputArtifactPublisher.publishAll(targetDirectory, List.of(alpha, colliding)));
    }

    /** Unicode names that Java compares case-insensitively share one Windows destination identity. */
    @Test
    void rejectsUnicodeCaseInsensitiveArtifactCollisions(@TempDir Path targetDirectory) {
        OutputArtifact ascii = new TestArtifact("s.json", "one");
        OutputArtifact longS = new TestArtifact("\u017f.json", "two");

        assertEquals(0, String.CASE_INSENSITIVE_ORDER.compare(ascii.getFileName(), longS.getFileName()));
        assertThrows(IOException.class,
                () -> OutputArtifactPublisher.publishAll(targetDirectory, List.of(ascii, longS)));
    }

    /** The inter-process lock identity is reserved case-insensitively before any staging begins. */
    @Test
    void rejectsOutputLockIdentityDuringPreflight(@TempDir Path targetDirectory) throws Exception {
        AtomicInteger byteReads = new AtomicInteger();
        OutputArtifact lockCollision = new CountingArtifact(".BS2BG-OUTPUT.LOCK", "replacement", byteReads);

        assertThrows(IOException.class,
                () -> OutputArtifactPublisher.publishAll(targetDirectory, List.of(lockCollision)));

        assertEquals(0, byteReads.get());
        assertNoTransactionDirectory(targetDirectory);
    }

    /** The transaction-directory namespace is reserved before an artifact can create recovery-shaped state. */
    @Test
    void rejectsOutputStagingPrefixDuringPreflight(@TempDir Path targetDirectory) throws Exception {
        AtomicInteger byteReads = new AtomicInteger();
        OutputArtifact stageCollision = new CountingArtifact(".bs2bg-output-stage-user.json", "replacement",
                byteReads);

        assertThrows(IOException.class,
                () -> OutputArtifactPublisher.publishAll(targetDirectory, List.of(stageCollision)));

        assertEquals(0, byteReads.get());
        assertNoTransactionDirectory(targetDirectory);
    }

    /** A similarly named user folder is not publisher-owned and must survive the next export. */
    @Test
    void preservesUnownedStagingPrefixDirectory(@TempDir Path targetDirectory) throws Exception {
        Path userDirectory = Files.createDirectory(targetDirectory.resolve(".bs2bg-output-stage-user-files"));
        Path userFile = userDirectory.resolve("notes.txt");
        Files.writeString(userFile, "keep this");

        OutputArtifactPublisher.publishAll(targetDirectory,
                List.of(new TestArtifact("templates.ini", "published")));

        assertEquals("keep this", Files.readString(userFile));
        assertEquals("published", Files.readString(targetDirectory.resolve("templates.ini")));
    }

    /** A lock-close error after commit does not turn a fully installed batch into a failed export. */
    @Test
    void postCommitLockCloseFailureRetainsSuccessfulPublication(@TempDir Path targetDirectory) throws Exception {
        OutputArtifactPublisher.publishAll(targetDirectory,
                List.of(new TestArtifact("templates.ini", "published")),
                PublicationHooks.nonCancellable(),
                lock -> {
                    lock.close();
                    throw new IOException("injected lock-close failure");
                });

        assertEquals("published", Files.readString(targetDirectory.resolve("templates.ini")));
        assertNoTransactionDirectory(targetDirectory);
    }

    /** Accepted cancellation before staging leaves prior destinations and any interrupted journal untouched. */
    @Test
    void cancellationBeforeStagingLeavesInterruptedPriorTransactionUntouched(@TempDir Path targetDirectory)
            throws Exception {
        Path templates = targetDirectory.resolve("templates.ini");
        Files.writeString(templates, "replacement-templates");
        Path transaction = Files.createTempDirectory(targetDirectory, ".bs2bg-output-stage-");
        Files.writeString(transaction.resolve("owner"),
                "BS2BG Output transaction: " + transaction.getFileName());
        Files.writeString(transaction.resolve("0.target"), "templates.ini");
        Files.writeString(transaction.resolve("0.existing"), "templates.ini");
        Files.writeString(transaction.resolve("0.backup"), "prior-templates");
        Files.write(transaction.resolve("prepared"), ByteBuffer.allocate(Integer.BYTES).putInt(1).array());
        AtomicInteger cancellationChecks = new AtomicInteger();
        AtomicInteger byteReads = new AtomicInteger();

        assertThrows(CancellationException.class, () -> OutputArtifactPublisher.publishAll(targetDirectory,
                List.of(new CountingArtifact("unrelated.txt", "must-not-stage", byteReads)),
                new PublicationHooks() {
                    @Override
                    public void checkCancellation() {
                        cancellationChecks.incrementAndGet();
                        throw new CancellationException("already cancelled");
                    }

                    @Override
                    public void beginStaging(long totalFiles) {
                        throw new AssertionError("cancelled publication reached staging");
                    }

                    @Override
                    public void reportStaged(long completedFiles, long totalFiles) {
                        throw new AssertionError("cancelled publication reported progress");
                    }

                    @Override
                    public boolean beginCommit() {
                        throw new AssertionError("cancelled publication reached commit");
                    }
                }));

        assertEquals(1, cancellationChecks.get());
        assertEquals(0, byteReads.get());
        assertEquals("replacement-templates", Files.readString(templates));
        assertTrue(Files.isDirectory(transaction));

        // A later non-cancelled publication recovers the prior batch and installs its own files.
        OutputArtifactPublisher.publishAll(targetDirectory,
                List.of(new TestArtifact("unrelated.txt", "next-publication")));
        assertEquals("prior-templates", Files.readString(templates));
        assertEquals("next-publication", Files.readString(targetDirectory.resolve("unrelated.txt")));
        assertNoTransactionDirectory(targetDirectory);
    }

    /** Accepted cancellation after complete staging preserves prior destinations and removes staged bytes. */
    @Test
    void cancellationBeforeCommitPreservesEveryDestination(@TempDir Path targetDirectory) throws Exception {
        ProjectGeneratedOutput output = generatedOutput("Alpha");
        Path prior = targetDirectory.resolve("templates.ini");
        Files.writeString(prior, "prior");
        AtomicInteger staged = new AtomicInteger();

        assertThrows(CancellationException.class, () -> OutputArtifactPublisher.publishAll(targetDirectory,
                output.getArtifacts(), new PublicationHooks() {
                    @Override
                    public void checkCancellation() {
                        // This test lets all cancellable preflight and staging work finish.
                    }

                    @Override
                    public void beginStaging(long totalFiles) {
                        assertEquals(output.getArtifacts().size(), totalFiles);
                    }

                    @Override
                    public void reportStaged(long completedFiles, long totalFiles) {
                        staged.set(Math.toIntExact(completedFiles));
                    }

                    @Override
                    public boolean beginCommit() {
                        return false;
                    }
                }));

        assertEquals(output.getArtifacts().size(), staged.get());
        assertEquals("prior", Files.readString(prior));
        assertNoTransactionDirectory(targetDirectory);
    }

    /** Committed cleanup residue retains the complete installed batch before the next real publication proceeds. */
    @Test
    void committedCleanupResidueRetainsNewBatchBeforeNextPublication(@TempDir Path targetDirectory)
            throws Exception {
        List<OutputArtifact> committedBatch = List.of(
                new TestArtifact("templates.ini", "committed-templates"),
                new TestArtifact("morphs.ini", "committed-morphs"));
        OutputArtifactPublisher.publishAll(targetDirectory, committedBatch);
        Path transaction = Files.createTempDirectory(targetDirectory, ".bs2bg-output-stage-");
        Files.writeString(transaction.resolve("owner"),
                "BS2BG Output transaction: " + transaction.getFileName());
        for (int index = 0; index < committedBatch.size(); index++) {
            String member = Integer.toString(index);
            String fileName = committedBatch.get(index).getFileName();
            Files.writeString(transaction.resolve(member + ".target"), fileName);
            Files.writeString(transaction.resolve(member + ".existing"), fileName);
            Files.writeString(transaction.resolve(member + ".backup"), "prior-" + fileName);
        }
        Files.write(transaction.resolve("prepared"),
                ByteBuffer.allocate(Integer.BYTES).putInt(committedBatch.size()).array());
        Files.write(transaction.resolve("committed"), new byte[]{1});

        OutputArtifactPublisher.publishAll(targetDirectory,
                List.of(new TestArtifact("unrelated.txt", "next-publication")));

        assertEquals("committed-templates", Files.readString(targetDirectory.resolve("templates.ini")));
        assertEquals("committed-morphs", Files.readString(targetDirectory.resolve("morphs.ini")));
        assertEquals("next-publication", Files.readString(targetDirectory.resolve("unrelated.txt")));
        assertNoTransactionDirectory(targetDirectory);
    }

    /** Cooperative cancellation aborts promptly while another OS process holds the Output directory lock. */
    @Test
    void cancelsPromptlyWhileWaitingForOutputDirectoryLock(@TempDir Path targetDirectory) throws Exception {
        Path prior = targetDirectory.resolve("templates.ini");
        Files.writeString(prior, "prior");
        Path ready = targetDirectory.resolve("holder.ready");
        Path release = targetDirectory.resolve("holder.release");
        Process holder = null;
        try {
            holder = new ProcessBuilder(javaExecutable(), "-cp", testClassPath(),
                    OutputLockHolder.class.getName(), targetDirectory.toString(),
                    ready.toString(), release.toString())
                    .redirectErrorStream(true)
                    .start();
            assertTrue(awaitFile(ready, Duration.ofSeconds(10)), "child did not acquire the Output lock");

            AtomicInteger polls = new AtomicInteger();
            AtomicInteger byteReads = new AtomicInteger();
            CancellationException cancelled = assertThrows(CancellationException.class,
                    () -> OutputArtifactPublisher.publishAll(targetDirectory,
                            List.of(new CountingArtifact("templates.ini", "replacement", byteReads)),
                            new PublicationHooks() {
                                @Override
                                public void checkCancellation() {
                                    if (polls.incrementAndGet() >= 3)
                                        throw new CancellationException("cancelled while waiting for Output lock");
                                }

                                @Override
                                public void beginStaging(long totalFiles) {
                                    throw new AssertionError("cancelled lock wait reached staging");
                                }

                                @Override
                                public void reportStaged(long completedFiles, long totalFiles) {
                                    throw new AssertionError("cancelled lock wait reported progress");
                                }

                                @Override
                                public boolean beginCommit() {
                                    throw new AssertionError("cancelled lock wait reached commit");
                                }
                            }));

            assertEquals("cancelled while waiting for Output lock", cancelled.getMessage());
            assertEquals(3, polls.get());
            assertEquals(0, byteReads.get());
            assertTrue(holder.isAlive(), "lock wait only cancelled after the holder exited");
            assertEquals("prior", Files.readString(prior));
            assertNoTransactionDirectory(targetDirectory);

            Files.writeString(release, "release");
            assertTrue(holder.waitFor(Duration.ofSeconds(10)), "holder did not release the Output lock");
            assertEquals(0, holder.exitValue(), readOutput(holder));

            // Subsequent publication succeeds cleanly, proving cancelled lock acquisition closed its channel.
            OutputArtifactPublisher.publishAll(targetDirectory,
                    List.of(new TestArtifact("templates.ini", "after-release")));
            assertEquals("after-release", Files.readString(prior));
            assertNoTransactionDirectory(targetDirectory);
        } finally {
            Files.writeString(release, "release");
            if (holder != null && !holder.waitFor(Duration.ofSeconds(10))) {
                holder.destroyForcibly();
                holder.waitFor(Duration.ofSeconds(10));
            }
        }
    }

    /** Generates one accepted output value with the requested canonical Slider Preset order. */
    private static ProjectGeneratedOutput generatedOutput(String... names) {
        ProjectSession session = ProjectSession.create(emptySettings());
        session.newProject();
        for (String name : names)
            session.apply(SliderPresetEdits.create(name));
        return ProjectOutputFormatter.generate(session.getSnapshot(), emptySnapshot(), false);
    }

    /** Requires every command-owned transaction directory to be cleaned after success, failure, or cancellation. */
    private static void assertNoTransactionDirectory(Path targetDirectory) throws IOException {
        try (var entries = Files.list(targetDirectory)) {
            assertEquals(0, entries.filter(path -> path.getFileName().toString()
                    .startsWith(".bs2bg-output-stage-")).count());
        }
    }

    /** Child-JVM entry point that holds the production Output directory lock until signaled to release. */
    public static final class OutputLockHolder {
        private OutputLockHolder() {
        }

        /**
         * Acquires {@code .bs2bg-output.lock}, creates the ready marker, and holds the lock until the release marker
         * appears.
         *
         * @param arguments target directory, ready-marker path, and release-marker path
         * @throws Exception when locking or file coordination fails
         */
        public static void main(String[] arguments) throws Exception {
            Path directory = Path.of(arguments[0]);
            Path ready = Path.of(arguments[1]);
            Path release = Path.of(arguments[2]);
            TransactionalDirectoryPublisher publisher = new TransactionalDirectoryPublisher(
                    ".bs2bg-output.lock",
                    ".bs2bg-output-stage-",
                    "BS2BG Output transaction: ",
                    "Output");
            try (DirectoryTransactionLock _ = publisher.acquire(directory)) {
                Files.writeString(ready, "locked");
                Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
                while (Instant.now().isBefore(deadline) && !Files.exists(release))
                    Thread.sleep(20);
                if (!Files.exists(release))
                    throw new IllegalStateException("Output lock holder timed out waiting for release");
            }
        }
    }

    /** Minimal immutable artifact used only to exercise publisher-owned filename preflight. */
    private record TestArtifact(String fileName, byte[] bytes) implements OutputArtifact {
        /** Creates a UTF-8 test artifact from independent literal text. */
        private TestArtifact(String fileName, String text) {
            this(fileName, text.getBytes(StandardCharsets.UTF_8));
        }

        /** Defensively owns test bytes just like production artifacts. */
        private TestArtifact {
            Objects.requireNonNull(fileName, "fileName");
            bytes = Objects.requireNonNull(bytes, "bytes").clone();
        }

        /** {@inheritDoc} */
        @Override
        public String getFileName() {
            return fileName;
        }

        /** {@inheritDoc} */
        @Override
        public String getDisplayLabel() {
            return fileName;
        }

        /** {@inheritDoc} */
        @Override
        public OutputArtifact withFileName(String fileName) {
            Objects.requireNonNull(fileName, "fileName");
            return fileName.equals(this.fileName) ? this : new TestArtifact(fileName, bytes);
        }

        /** {@inheritDoc} */
        @Override
        public byte[] getBytes() {
            return bytes.clone();
        }

        /** {@inheritDoc} */
        @Override
        public String getText() {
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    /** Artifact whose byte reads are counted to prove preflight and pre-staging cancellation stay lazy. */
    private record CountingArtifact(String fileName, String text, AtomicInteger byteReads) implements OutputArtifact {
        /** {@inheritDoc} */
        @Override
        public String getFileName() {
            return fileName;
        }

        /** {@inheritDoc} */
        @Override
        public String getDisplayLabel() {
            return fileName;
        }

        /** {@inheritDoc} */
        @Override
        public OutputArtifact withFileName(String fileName) {
            Objects.requireNonNull(fileName, "fileName");
            return fileName.equals(this.fileName) ? this : new CountingArtifact(fileName, text, byteReads);
        }

        /** {@inheritDoc} */
        @Override
        public byte[] getBytes() {
            byteReads.incrementAndGet();
            return text.getBytes(StandardCharsets.UTF_8);
        }

        /** {@inheritDoc} */
        @Override
        public String getText() {
            return text;
        }
    }
}
