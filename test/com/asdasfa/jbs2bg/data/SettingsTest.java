package com.asdasfa.jbs2bg.data;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Locks the instance-store contract and value semantics for {@link Settings}, {@link Settings.Snapshot},
 * {@link Settings.Profile}, and {@link Settings.DefaultSliderValue}.
 */
final class SettingsTest {

    /** The store keeps no process-wide state: no static field and no static accessor can hold or read a pair. */
    @Test
    void storeDeclaresNoStaticStateOrStaticAccessors() {
        for (Field field : Settings.class.getDeclaredFields())
            assertFalse(Modifier.isStatic(field.getModifiers()), "static Settings field: " + field.getName());
        for (Method method : Settings.class.getDeclaredMethods()) {
            if (Modifier.isStatic(method.getModifiers()))
                assertTrue(Modifier.isPrivate(method.getModifiers()),
                        "non-private static Settings method: " + method.getName());
        }
    }

    /** A store holds no pair until its first reload, so nothing is read from another store or directory. */
    @Test
    void unreloadedStoreHasAnEmptyPairBoundToItsDirectory(@TempDir Path directory) {
        Settings store = new Settings(directory);

        assertEquals(directory.toAbsolutePath().normalize(), store.directory());
        assertEquals(Settings.Snapshot.empty(), store.snapshot());
        assertTrue(store.snapshot().standard().defaults().isEmpty());
        assertTrue(store.snapshot().uunp().defaults().isEmpty());
        assertTrue(store.snapshot().standard().multipliers().isEmpty());
    }

    /** Reloading or persisting one store never changes the pair another store in another directory holds. */
    @Test
    void storesInDifferentDirectoriesKeepIndependentPairs(@TempDir Path root) throws IOException {
        Path first = Files.createDirectory(root.resolve("first"));
        Path second = Files.createDirectory(root.resolve("second"));
        Settings firstStore = new Settings(first);
        Settings secondStore = new Settings(second);
        assertTrue(firstStore.reload().isSuccessful());
        assertTrue(secondStore.reload().isSuccessful());

        Settings.Snapshot replacement = new Settings.Snapshot(
                new Settings.Profile(Map.of(), Map.of("Waist", Float.valueOf(4f)), List.of()),
                new Settings.Profile(Map.of(), Map.of(), List.of("Arms")));
        assertTrue(firstStore.persist(replacement).isSuccessful());

        assertEquals(replacement, firstStore.snapshot());
        assertEquals(4f, firstStore.snapshot().standard().multiplier("Waist"));
        assertTrue(firstStore.snapshot().uunp().isInverted("Arms"));
        assertEquals(1f, secondStore.snapshot().standard().multiplier("Waist"));
        assertEquals(20, secondStore.snapshot().standard().defaultSmallPercentage("Breasts"));
        assertEquals(12, secondStore.snapshot().standard().defaults().size());
    }

    /** Empty Snapshot and empty Profile reuse shared constants and expose empty immutable collections. */
    @Test
    void emptySnapshotAndProfileReturnSharedEmptyConstants() {
        Settings.Profile emptyProfile = Settings.Profile.empty();
        Settings.Snapshot emptySnapshot = Settings.Snapshot.empty();

        assertSame(emptyProfile, Settings.Profile.empty());
        assertSame(emptySnapshot, Settings.Snapshot.empty());
        assertSame(emptyProfile, emptySnapshot.standard());
        assertSame(emptyProfile, emptySnapshot.uunp());
        assertTrue(emptyProfile.defaults().isEmpty());
        assertTrue(emptyProfile.multipliers().isEmpty());
        assertTrue(emptyProfile.inverted().isEmpty());
    }

    /** Snapshot.profile(boolean) selects the Standard Settings Profile for false and UUNP for true. */
    @Test
    void snapshotProfileSelectsStandardOrUunp() {
        Settings.Profile standard = new Settings.Profile(Map.of(), Map.of("Waist", Float.valueOf(2f)), List.of());
        Settings.Profile uunp = new Settings.Profile(Map.of(), Map.of("Arms", Float.valueOf(3f)), List.of());
        Settings.Snapshot snapshot = new Settings.Snapshot(standard, uunp);

        assertSame(standard, snapshot.profile(false));
        assertSame(uunp, snapshot.profile(true));
    }

    /** Profile query methods resolve configured values, apply fallback defaults, and reject null names. */
    @Test
    void profileQueriesResolveValuesFallbacksAndRejectNull() {
        Settings.Profile profile = new Settings.Profile(
                Map.of("Breasts", new Settings.DefaultSliderValue(0.259f, -0.509f)),
                Map.of("Waist", Float.valueOf(2.5f)),
                List.of("Legs"));

        assertEquals(2.5f, profile.multiplier("Waist"));
        assertEquals(1f, profile.multiplier("Missing"));
        assertTrue(profile.isInverted("Legs"));
        assertTrue(profile.isInverted("LEGS"));
        assertFalse(profile.isInverted("Waist"));
        assertEquals(25, profile.defaultSmallPercentage("Breasts"));
        assertEquals(-50, profile.defaultBigPercentage("Breasts"));
        assertEquals(0, profile.defaultSmallPercentage("Missing"));
        assertEquals(0, profile.defaultBigPercentage("Missing"));

        assertThrows(NullPointerException.class, () -> profile.multiplier(null));
        assertThrows(NullPointerException.class, () -> profile.isInverted(null));
        assertThrows(NullPointerException.class, () -> profile.defaultSmallPercentage(null));
        assertThrows(NullPointerException.class, () -> profile.defaultBigPercentage(null));
        assertThrows(NullPointerException.class, () -> Settings.Profile.empty().multiplier(null));
        assertThrows(NullPointerException.class, () -> Settings.Profile.empty().isInverted(null));
        assertThrows(NullPointerException.class, () -> Settings.Profile.empty().defaultSmallPercentage(null));
        assertThrows(NullPointerException.class, () -> Settings.Profile.empty().defaultBigPercentage(null));
        assertThrows(NullPointerException.class, () -> Settings.Profile.exceedsNameLimit(null));
    }

    /** Profile.exceedsNameLimit reflects the exact one-MiB UTF-8 text boundary without leaking codec types. */
    @Test
    void profileExceedsNameLimitMatchesUtf8Boundary() {
        int limit = 1024 * 1024;
        assertFalse(Settings.Profile.exceedsNameLimit(""));
        assertFalse(Settings.Profile.exceedsNameLimit("Waist"));
        assertFalse(Settings.Profile.exceedsNameLimit("a".repeat(limit)));
        assertTrue(Settings.Profile.exceedsNameLimit("a".repeat(limit + 1)));
        // Two-byte UTF-8 character crosses one MiB with fewer than 1 MiB UTF-16 code units.
        assertFalse(Settings.Profile.exceedsNameLimit("\u00e9".repeat(limit / 2)));
        assertTrue(Settings.Profile.exceedsNameLimit("\u00e9".repeat(limit / 2) + "a"));
    }

    /** Profile canonically deduplicates inverted entries by first case-insensitive encounter and copies defensively. */
    @Test
    void profileCanonicalizesInvertedAndDefensivelyOwnsCollections() {
        Map<String, Settings.DefaultSliderValue> defaults = new LinkedHashMap<>();
        defaults.put("Waist", new Settings.DefaultSliderValue(0.2f, 1f));
        Map<String, Float> multipliers = new LinkedHashMap<>();
        multipliers.put("Waist", Float.valueOf(2f));
        List<String> inverted = new ArrayList<>(List.of("Waist", "waist", "Arms", "WAIST", "arms", "Legs"));

        Settings.Profile profile = new Settings.Profile(defaults, multipliers, inverted);
        defaults.clear();
        multipliers.clear();
        inverted.clear();

        assertEquals(List.of("Waist", "Arms", "Legs"), profile.inverted());
        assertEquals(1, profile.defaults().size());
        assertEquals(1, profile.multipliers().size());
        assertThrows(UnsupportedOperationException.class, () -> profile.defaults().clear());
        assertThrows(UnsupportedOperationException.class, () -> profile.multipliers().clear());
        assertThrows(UnsupportedOperationException.class, () -> profile.inverted().clear());

        List<String> withNull = new ArrayList<>();
        withNull.add("Waist");
        withNull.add(null);
        assertThrows(NullPointerException.class, () -> new Settings.Profile(Map.of(), Map.of(), withNull));
        assertThrows(NullPointerException.class, () -> new Settings.Profile(null, Map.of(), List.of()));
        assertThrows(NullPointerException.class, () -> new Settings.Profile(Map.of(), null, List.of()));
        assertThrows(NullPointerException.class, () -> new Settings.Profile(Map.of(), Map.of(), null));
        assertThrows(IllegalArgumentException.class,
                () -> new Settings.Profile(Map.of(), Map.of("Waist", Float.NaN), List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new Settings.Profile(Map.of(), Map.of("Waist", Float.POSITIVE_INFINITY), List.of()));
    }

    /** DefaultSliderValue rejects non-finite endpoints and truncates finite fractions to legacy percentages. */
    @Test
    void defaultSliderValueValidatesFinitenessAndComputesPercentages() {
        Settings.DefaultSliderValue value = new Settings.DefaultSliderValue(0.2f, 1.0f);
        assertEquals(0.2f, value.valueSmall());
        assertEquals(1.0f, value.valueBig());
        assertEquals(20, value.smallPercentage());
        assertEquals(100, value.bigPercentage());

        Settings.DefaultSliderValue fractional = new Settings.DefaultSliderValue(-0.379f, 0.999f);
        assertEquals(-37, fractional.smallPercentage());
        assertEquals(99, fractional.bigPercentage());

        for (float nonFinite : new float[]{Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
            IllegalArgumentException smallFailure = assertThrows(IllegalArgumentException.class,
                    () -> new Settings.DefaultSliderValue(nonFinite, 1f));
            assertEquals("Settings default values must be finite", smallFailure.getMessage());

            IllegalArgumentException bigFailure = assertThrows(IllegalArgumentException.class,
                    () -> new Settings.DefaultSliderValue(0f, nonFinite));
            assertEquals("Settings default values must be finite", bigFailure.getMessage());
        }
    }
}
