package com.asdasfa.jbs2bg.data;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import com.asdasfa.jbs2bg.storage.DirectoryTransactionLock;

/**
 * Settings store bound to one Settings directory. It owns the current validated Standard/UUNP pair loaded from or
 * persisted to that directory's {@code settings.json} and {@code settings_UUNP.json}.
 *
 * <p>Readers take the immutable {@link Snapshot}; only the Workbench publishes, through {@link #persist(Snapshot)}
 * and {@link #reload()}. Writers on one store are serialized by the store; readers observe either the prior or the
 * replacement pair, never a mix.
 *
 * <p>Contract: create at most one store per Settings directory per process. This is documented rather than enforced
 * by a registry, because a second writer to the same directory already fails loudly on {@link DirectoryTransactionLock}
 * ("already held by this process").
 */
public final class Settings {
    private final Path directory;
    private final LockClose lockClose;
    private volatile Snapshot snapshot = Snapshot.empty();

    /**
     * Creates a store bound to one Settings directory. The store holds an empty pair until its first
     * {@link #reload()}; construction performs no I/O.
     *
     * @param directory directory containing {@code settings.json} and {@code settings_UUNP.json}
     * @throws NullPointerException when the directory is null
     */
    public Settings(Path directory) {
        this(directory, DirectoryTransactionLock::close);
    }

    /**
     * Creates a store whose directory-lock release is injected, so tests can fault the release after a commit with
     * real files instead of adding overloads to {@link #reload()} and {@link #persist(Snapshot)}.
     *
     * @param directory Settings pair directory
     * @param lockClose release action for every lock this store acquires
     */
    Settings(Path directory, LockClose lockClose) {
        this.directory = Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize();
        this.lockClose = Objects.requireNonNull(lockClose, "lockClose");
    }

    /**
     * @return normalized absolute directory this store reads and writes
     */
    public Path directory() {
        return directory;
    }

    /**
     * Recovers, loads, and validates the Standard and UUNP Settings documents before making either Settings Profile
     * current. Startup and the Workbench's Reload both use this operation.
     *
     * @return success with ordered warnings, or one stable failure without partial current-pair mutation
     */
    public synchronized Result reload() {
        return reload(() -> true);
    }

    /**
     * Reloads with a worker-owned commit callback. The callback runs after lock acquisition and normal existing-pair
     * reads, but before recovery, first-run publication, or current-pair publication can change state.
     *
     * @param commitAdmission callback invoked at most once to enter a non-cancellable commit phase
     * @return reloaded Settings and warnings, or a classified failure with the prior current pair retained
     * @throws CancellationException when commit admission rejects an accepted cancellation
     */
    public synchronized Result reload(BooleanSupplier commitAdmission) {
        Objects.requireNonNull(commitAdmission, "commitAdmission");
        Path standardSource = directory.resolve("settings.json");
        Path uunpSource = directory.resolve("settings_UUNP.json");
        AtomicBoolean commitStarted = new AtomicBoolean();
        BooleanSupplier beginCommitOnce = () -> {
            if (commitStarted.get())
                return true;
            if (!commitAdmission.getAsBoolean())
                throw new CancellationException("Settings initialization cancelled before publication.");
            commitStarted.set(true);
            return true;
        };
        boolean recovered = false;
        SettingsJacksonAdapter.ReadResult loaded = null;
        DirectoryTransactionLock directoryLock;
        try {
            directoryLock = SettingsPairPublisher.acquire(directory);
        } catch (IOException exception) {
            return Result.failure(Failure.fromIo("SETTINGS_LOCK_FAILED", directory, exception));
        }
        Failure loadFailure = null;
        IOException closeFailure = null;
        try {
            try {
                recovered = SettingsPairPublisher.recover(directoryLock, beginCommitOnce);
            } catch (IOException exception) {
                loadFailure = Failure.fromIo("SETTINGS_RECOVERY_FAILED", directory, exception);
            }
            if (loadFailure == null) {
                try {
                    loaded = loadPair(directoryLock, standardSource, uunpSource, beginCommitOnce);
                    beginCommitOnce.getAsBoolean();
                } catch (SettingsJacksonAdapter.SettingsFormatException exception) {
                    loadFailure = Failure.fromAdapter(exception);
                } catch (IOException exception) {
                    loadFailure = Failure.fromIo("SETTINGS_PUBLISH_FAILED", directory, exception);
                }
            }
        } finally {
            try {
                lockClose.close(directoryLock);
            } catch (IOException exception) {
                closeFailure = exception;
            }
        }
        if (loadFailure != null)
            return Result.failure(loadFailure);
        if (closeFailure != null && !commitStarted.get())
            return Result.failure(Failure.fromIo("SETTINGS_LOCK_FAILED", directory, closeFailure));

        // Once recovery or publication crossed the commit boundary, live Settings must follow the committed files.
        snapshot = loaded.snapshot();
        List<Diagnostic> diagnostics = new ArrayList<>();
        if (recovered)
            diagnostics.add(Diagnostic.recovered(directory));
        diagnostics.addAll(loaded.diagnostics());
        if (closeFailure != null)
            diagnostics.add(Diagnostic.lockReleaseFailed(directory));
        return Result.success(diagnostics);
    }

    /**
     * Reads an existing pair while cancellation is still possible, or enters commit before creating a missing pair.
     * The caller owns the directory lock throughout this method.
     */
    private static SettingsJacksonAdapter.ReadResult loadPair(DirectoryTransactionLock directoryLock,
                                                              Path standardSource, Path uunpSource,
                                                              BooleanSupplier beginCommit)
            throws IOException {
        boolean standardExists = Files.exists(standardSource);
        boolean uunpExists = Files.exists(uunpSource);
        if (standardExists && uunpExists)
            return SettingsJacksonAdapter.readPair(standardSource, uunpSource);

        Snapshot defaults = defaultSnapshot();
        List<Diagnostic> diagnostics = new ArrayList<>();
        Profile standard = standardExists
                ? SettingsJacksonAdapter.read(standardSource, diagnostics) : defaults.standard();
        Profile uunp = uunpExists
                ? SettingsJacksonAdapter.read(uunpSource, diagnostics) : defaults.uunp();
        Snapshot replacement = new Snapshot(standard, uunp);
        SettingsJacksonAdapter.SettingsPairBytes encoded = SettingsJacksonAdapter.writePair(replacement);
        if (!beginCommit.getAsBoolean())
            throw new CancellationException("Settings initialization cancelled before first-run publication.");
        SettingsPairPublisher.publish(directoryLock, encoded);
        return new SettingsJacksonAdapter.ReadResult(replacement, diagnostics);
    }

    /**
     * Builds the exact legacy defaults as one detached pair for first-run paired publication.
     */
    private static Snapshot defaultSnapshot() {
        Map<String, DefaultSliderValue> standardDefaults = new LinkedHashMap<>();
        standardDefaults.put("Breasts", new DefaultSliderValue(0.2f, 1f));
        standardDefaults.put("BreastsSmall", new DefaultSliderValue(1f, 1f));
        standardDefaults.put("NippleDistance", new DefaultSliderValue(1f, 1f));
        standardDefaults.put("NippleSize", new DefaultSliderValue(1f, 1f));
        standardDefaults.put("ButtCrack", new DefaultSliderValue(1f, 1f));
        standardDefaults.put("Butt", new DefaultSliderValue(0f, 1f));
        standardDefaults.put("ButtSmall", new DefaultSliderValue(1f, 1f));
        standardDefaults.put("Waist", new DefaultSliderValue(0f, 1f));
        standardDefaults.put("Legs", new DefaultSliderValue(0f, 1f));
        standardDefaults.put("Ankles", new DefaultSliderValue(1f, 1f));
        standardDefaults.put("Arms", new DefaultSliderValue(0f, 1f));
        standardDefaults.put("ShoulderWidth", new DefaultSliderValue(1f, 1f));

        Map<String, DefaultSliderValue> uunpDefaults = new LinkedHashMap<>();
        for (String name : List.of("Breasts", "BreastsSmall", "NippleDistance", "NippleSize", "Arms",
                "ShoulderWidth", "ButtCrack", "Butt", "ButtSmall", "Legs")) {
            uunpDefaults.put(name, new DefaultSliderValue(1f, 1f));
        }

        Profile standard = new Profile(standardDefaults, Collections.emptyMap(), List.of("Breasts", "BreastsSmall",
                "NippleDistance", "NippleSize", "ButtCrack", "Butt", "ButtSmall", "Legs", "Ankles", "Arms",
                "ShoulderWidth"));
        Profile uunp = new Profile(uunpDefaults, Collections.emptyMap(), List.of("Breasts", "BreastsSmall",
                "NippleDistance", "NippleSize", "Arms", "ShoulderWidth", "ButtCrack", "Butt", "ButtSmall", "Legs"));
        return new Snapshot(standard, uunp);
    }

    /**
     * Returns this store's complete immutable Standard/UUNP Settings value. Callers pin one snapshot per operation
     * so a concurrent publication cannot mix two pairs inside it.
     *
     * @return detached immutable Settings snapshot in canonical encounter order
     */
    public Snapshot snapshot() {
        return snapshot;
    }

    /**
     * Atomically persists and publishes one complete Workbench-authored Settings pair. Readers observe either the
     * prior current pair or the fully installed replacement, and a failed write never partially changes it.
     *
     * @param replacement complete immutable replacement pair
     * @return success with non-blocking diagnostics, or a failure before the replacement pair was committed
     */
    public synchronized Result persist(Snapshot replacement) {
        Objects.requireNonNull(replacement, "replacement");
        SettingsJacksonAdapter.SettingsPairBytes encoded;
        try {
            encoded = SettingsJacksonAdapter.writePair(replacement);
        } catch (SettingsJacksonAdapter.SettingsFormatException exception) {
            return Result.failure(Failure.fromAdapter(exception));
        }

        DirectoryTransactionLock directoryLock;
        try {
            directoryLock = SettingsPairPublisher.tryAcquire(directory);
        } catch (IOException exception) {
            return Result.failure(Failure.fromIo("SETTINGS_LOCK_FAILED", directory, exception));
        }
        boolean recovered = false;
        Failure publicationFailure = null;
        IOException closeFailure = null;
        try {
            try {
                recovered = SettingsPairPublisher.recover(directoryLock);
            } catch (IOException exception) {
                publicationFailure = Failure.fromIo("SETTINGS_RECOVERY_FAILED", directory, exception);
            }
            if (publicationFailure == null) {
                try {
                    SettingsPairPublisher.publish(directoryLock, encoded);
                } catch (IOException exception) {
                    publicationFailure = Failure.fromIo("SETTINGS_PUBLISH_FAILED", directory, exception);
                }
            }
        } finally {
            try {
                lockClose.close(directoryLock);
            } catch (IOException exception) {
                closeFailure = exception;
            }
        }
        if (publicationFailure != null)
            return Result.failure(publicationFailure);

        // A committed disk pair must become live even if releasing its lock reports a later cleanup failure.
        snapshot = replacement;
        List<Diagnostic> diagnostics = new ArrayList<>();
        if (recovered)
            diagnostics.add(Diagnostic.recovered(directory));
        if (closeFailure != null)
            diagnostics.add(Diagnostic.lockReleaseFailed(directory));
        return Result.success(diagnostics);
    }

    /** Narrow lock-release fault seam for deterministic committed-write tests. */
    @FunctionalInterface
    interface LockClose {
        /** Releases one already-acquired Settings directory lock. */
        void close(DirectoryTransactionLock lock) throws IOException;
    }

    /**
     * Ordered non-blocking warning emitted while reading or recovering Settings.
     */
    public static final class Diagnostic {
        private final String code;
        private final String source;
        private final String path;
        private final String message;

        /**
         * Creates one immutable warning translated at the Settings package boundary.
         */
        Diagnostic(String code, String source, String path, String message) {
            this.code = code;
            this.source = source;
            this.path = path;
            this.message = message;
        }

        /**
         * Creates the ordered warning emitted after restoring an interrupted paired publication.
         */
        private static Diagnostic recovered(Path directory) {
            return new Diagnostic("SETTINGS_PUBLICATION_RECOVERED", directory.toString(), "/",
                    "An interrupted Settings publication was rolled back before loading.");
        }

        /** Warns that a committed replacement is live even though its lock could not be released cleanly. */
        private static Diagnostic lockReleaseFailed(Path directory) {
            return new Diagnostic("SETTINGS_LOCK_RELEASE_FAILED", directory.toString(), "/",
                    "The Settings pair was committed, but its directory lock could not be released cleanly.");
        }

        /**
         * @return stable machine-readable warning code
         */
        public String getCode() {
            return code;
        }

        /**
         * @return source Settings filename
         */
        public String getSource() {
            return source;
        }

        /**
         * @return escaped JSON-pointer-like member path
         */
        public String getPath() {
            return path;
        }

        /**
         * @return human-readable warning
         */
        public String getMessage() {
            return message;
        }
    }

    /**
     * Stable Settings rejection with an owned code, source, member path, and optional coordinate.
     */
    public static final class Failure {
        private final String code;
        private final String source;
        private final String path;
        private final int line;
        private final int column;
        private final String message;

        /**
         * Creates one immutable failure translated at the Settings package boundary.
         */
        private Failure(String code, String source, String path, int line, int column, String message) {
            this.code = code;
            this.source = source;
            this.path = path;
            this.line = line;
            this.column = column;
            this.message = message;
        }

        /**
         * Converts an internal adapter rejection without leaking its exception type.
         */
        private static Failure fromAdapter(SettingsJacksonAdapter.SettingsFormatException exception) {
            return new Failure(exception.code(), exception.source(), exception.path(), exception.line(),
                    exception.column(), exception.getMessage());
        }

        /**
         * Converts a structurally classified persistence I/O failure into the stable Settings failure surface.
         */
        private static Failure fromIo(String code, Path directory, IOException exception) {
            String message = exception.getMessage() == null ? "Settings files could not be published."
                    : exception.getMessage();
            return new Failure(code, directory.toString(), "/", 0, 0, message);
        }

        /**
         * @return stable machine-readable Settings code
         */
        public String getCode() {
            return code;
        }

        /**
         * @return source Settings filename
         */
        public String getSource() {
            return source;
        }

        /**
         * @return escaped JSON-pointer-like member path
         */
        public String getPath() {
            return path;
        }

        /**
         * @return one-based line, or zero when no source coordinate exists
         */
        public int getLine() {
            return line;
        }

        /**
         * @return one-based column, or zero when no source coordinate exists
         */
        public int getColumn() {
            return column;
        }

        /**
         * @return human-readable rejection detail
         */
        public String getMessage() {
            return message;
        }

        /**
         * @return one line suitable for the startup failure notification
         */
        public String formatForDisplay() {
            String coordinate = line > 0 && column > 0 ? " (line " + line + ", column " + column + ")" : "";
            return code + ": " + source + " " + path + coordinate + System.lineSeparator() + message;
        }
    }

    /**
     * Result of one paired Settings reload or persistence operation.
     */
    public static final class Result {
        private final List<Diagnostic> diagnostics;
        private final Failure failure;

        /**
         * Creates one immutable success or failure result.
         */
        private Result(List<Diagnostic> diagnostics, Failure failure) {
            this.diagnostics = List.copyOf(diagnostics);
            this.failure = failure;
        }

        /**
         * Returns one successful result carrying ordered non-blocking warnings.
         */
        private static Result success(List<Diagnostic> diagnostics) {
            return new Result(diagnostics, null);
        }

        /**
         * Returns one rejected result carrying the stable blocking diagnostic.
         */
        private static Result failure(Failure failure) {
            return new Result(Collections.emptyList(), Objects.requireNonNull(failure, "failure"));
        }

        /**
         * @return true only when both validated Settings Profiles became current
         */
        public boolean isSuccessful() {
            return failure == null;
        }

        /**
         * @return ordered forward-compatibility, recovery, and lock-release warnings
         */
        public List<Diagnostic> getDiagnostics() {
            return diagnostics;
        }

        /**
         * @return the blocking diagnostic when the operation was rejected and the prior pair was retained
         */
        public Optional<Failure> getFailure() {
            return Optional.ofNullable(failure);
        }
    }

    /**
     * Immutable application-facing Standard or UUNP Settings Profile.
     *
     * @param defaults    Slider endpoint defaults in canonical encounter order
     * @param multipliers output multipliers in canonical encounter order
     * @param inverted    case-insensitive inversion identities in canonical encounter order
     */
    public record Profile(Map<String, DefaultSliderValue> defaults, Map<String, Float> multipliers,
                          List<String> inverted) {
        private static final Profile EMPTY = new Profile(Map.of(), Map.of(), List.of());

        /**
         * Defensively owns every Settings Profile collection, rejects null or non-finite values, and canonically
         * deduplicates {@code inverted} by first case-insensitive encounter.
         */
        public Profile {
            defaults = immutableDefaults(defaults);
            multipliers = immutableMultipliers(multipliers);
            inverted = canonicalInverted(inverted);
        }

        /**
         * @return shared empty Settings Profile with no defaults, multipliers, or inverted entries
         */
        public static Profile empty() {
            return EMPTY;
        }

        /**
         * Reports whether a Slider entry name exceeds the Settings UTF-8 text token limit.
         *
         * <p>Exposed as a predicate for callers such as editor validation rather than rejected in {@link Profile}'s
         * constructor so {@code SettingsJacksonAdapter.writePair} remains the persistence boundary that enforces
         * per-name {@code SETTINGS_RESOURCE_LIMIT} failures with exact member paths.
         *
         * @param name Slider entry name to test
         * @return true when the name exceeds the Settings UTF-8 text token limit
         * @throws NullPointerException when {@code name} is null
         */
        public static boolean exceedsNameLimit(String name) {
            return SettingsJacksonAdapter.exceedsTextLimit(Objects.requireNonNull(name, "name"));
        }

        /**
         * Resolves a Slider multiplier in this Settings Profile.
         *
         * @param sliderName exact dynamic Slider key
         * @return configured multiplier, or {@code 1f} when absent
         * @throws NullPointerException when {@code sliderName} is null
         */
        public float multiplier(String sliderName) {
            Objects.requireNonNull(sliderName, "sliderName");
            Float value = multipliers.get(sliderName);
            return value == null ? 1f : value.floatValue();
        }

        /**
         * Tests inversion identity without changing its accepted case-insensitive meaning.
         *
         * @param sliderName Slider name to classify
         * @return true when this Settings Profile's inversion list contains the name ignoring case
         * @throws NullPointerException when {@code sliderName} is null
         */
        public boolean isInverted(String sliderName) {
            Objects.requireNonNull(sliderName, "sliderName");
            for (String value : inverted) {
                if (value.equalsIgnoreCase(sliderName))
                    return true;
            }
            return false;
        }

        /**
         * Resolves a small endpoint default as the legacy truncated integer percentage.
         *
         * @param sliderName exact dynamic Slider key
         * @return truncated percentage, or zero when absent
         * @throws NullPointerException when {@code sliderName} is null
         */
        public int defaultSmallPercentage(String sliderName) {
            Objects.requireNonNull(sliderName, "sliderName");
            DefaultSliderValue value = defaults.get(sliderName);
            return value == null ? 0 : value.smallPercentage();
        }

        /**
         * Resolves a big endpoint default as the legacy truncated integer percentage.
         *
         * @param sliderName exact dynamic Slider key
         * @return truncated percentage, or zero when absent
         * @throws NullPointerException when {@code sliderName} is null
         */
        public int defaultBigPercentage(String sliderName) {
            Objects.requireNonNull(sliderName, "sliderName");
            DefaultSliderValue value = defaults.get(sliderName);
            return value == null ? 0 : value.bigPercentage();
        }

        /** Copies endpoint values while preserving encounter order; finiteness is enforced by DefaultSliderValue. */
        private static Map<String, DefaultSliderValue> immutableDefaults(Map<String, DefaultSliderValue> source) {
            Objects.requireNonNull(source, "defaults");
            Map<String, DefaultSliderValue> copy = new LinkedHashMap<>();
            for (Map.Entry<String, DefaultSliderValue> entry : source.entrySet()) {
                String name = Objects.requireNonNull(entry.getKey(), "default name");
                DefaultSliderValue value = Objects.requireNonNull(entry.getValue(), "default value");
                copy.put(name, value);
            }
            return Collections.unmodifiableMap(copy);
        }

        /** Copies multiplier values while preserving encounter order and validating writer invariants. */
        private static Map<String, Float> immutableMultipliers(Map<String, Float> source) {
            Objects.requireNonNull(source, "multipliers");
            Map<String, Float> copy = new LinkedHashMap<>();
            for (Map.Entry<String, Float> entry : source.entrySet()) {
                String name = Objects.requireNonNull(entry.getKey(), "multiplier name");
                Float value = Objects.requireNonNull(entry.getValue(), "multiplier value");
                if (!Float.isFinite(value.floatValue()))
                    throw new IllegalArgumentException("Settings multipliers must be finite");
                copy.put(name, value);
            }
            return Collections.unmodifiableMap(copy);
        }

        /** Canonically deduplicates inverted Slider names by first case-insensitive encounter using Locale.ROOT. */
        private static List<String> canonicalInverted(List<String> source) {
            Objects.requireNonNull(source, "inverted");
            Set<String> identities = new LinkedHashSet<>();
            List<String> deduplicated = new ArrayList<>();
            for (String name : source) {
                Objects.requireNonNull(name, "inverted name");
                if (identities.add(name.toLowerCase(Locale.ROOT)))
                    deduplicated.add(name);
            }
            return List.copyOf(deduplicated);
        }
    }

    /**
     * Complete immutable Settings persistence and output-consumption unit.
     *
     * @param standard Standard Settings Profile
     * @param uunp     UUNP Settings Profile
     */
    public record Snapshot(Profile standard, Profile uunp) {
        private static final Snapshot EMPTY = new Snapshot(Profile.empty(), Profile.empty());

        /** Requires both Settings Profile values. */
        public Snapshot {
            Objects.requireNonNull(standard, "standard");
            Objects.requireNonNull(uunp, "uunp");
        }

        /**
         * @return shared empty Settings pair containing empty Standard and UUNP Settings Profiles
         */
        public static Snapshot empty() {
            return EMPTY;
        }

        /**
         * Selects either the UUNP or Standard Settings Profile from this pair.
         *
         * @param uunp true to select the UUNP Settings Profile, false for Standard
         * @return the selected Settings Profile
         */
        public Profile profile(boolean uunp) {
            return uunp ? this.uunp : this.standard;
        }
    }

    /**
     * Immutable Slider endpoint defaults exposed to Project value construction.
     *
     * @param valueSmall finite small endpoint expressed as a float fraction
     * @param valueBig   finite big endpoint expressed as a float fraction
     */
    public record DefaultSliderValue(float valueSmall, float valueBig) {
        /** Rejects non-finite endpoint values. */
        public DefaultSliderValue {
            if (!Float.isFinite(valueSmall) || !Float.isFinite(valueBig))
                throw new IllegalArgumentException("Settings default values must be finite");
        }

        /**
         * @return small endpoint truncated to the legacy integer percentage
         */
        public int smallPercentage() {
            return (int) (valueSmall * 100);
        }

        /**
         * @return big endpoint truncated to the legacy integer percentage
         */
        public int bigPercentage() {
            return (int) (valueBig * 100);
        }
    }
}
