package com.asdasfa.jbs2bg.storage;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * Verifies raw Windows filename validation, reserved device detection, and UTF-16 scalar checks.
 */
final class WindowsFileNamePolicyTest {
    /** Verifies the exposed Windows component code-unit limit matches the NTFS 255-code-unit contract. */
    @Test
    void exposesStandardWindowsComponentLengthLimit() {
        assertEquals(255, WindowsFileNamePolicy.MAX_COMPONENT_UTF16_CODE_UNITS);
    }

    /** Accepts ordinary safe leaves including percent signs, leading dots, valid surrogates, and max length. */
    @Test
    void requireSafeLeafAcceptsValidWindowsLeaves() {
        String exactLimit = "a".repeat(WindowsFileNamePolicy.MAX_COMPONENT_UTF16_CODE_UNITS);
        String withSurrogatePair = "preset-\uD83D\uDE00-100%.json";
        String maxWithSurrogatePair = "a".repeat(253) + "\uD83D\uDE00";

        assertDoesNotThrow(() -> WindowsFileNamePolicy.requireSafeLeaf("templates.ini", "test file"));
        assertDoesNotThrow(() -> WindowsFileNamePolicy.requireSafeLeaf("100% safe.json", "test file"));
        assertDoesNotThrow(() -> WindowsFileNamePolicy.requireSafeLeaf(".bs2bg-settings.lock", "test file"));
        assertDoesNotThrow(() -> WindowsFileNamePolicy.requireSafeLeaf(".CON", "test file"));
        assertDoesNotThrow(() -> WindowsFileNamePolicy.requireSafeLeaf("CONSOLE.txt", "test file"));
        assertDoesNotThrow(() -> WindowsFileNamePolicy.requireSafeLeaf("COM0.txt", "test file"));
        assertDoesNotThrow(() -> WindowsFileNamePolicy.requireSafeLeaf("LPT0.txt", "test file"));
        assertDoesNotThrow(() -> WindowsFileNamePolicy.requireSafeLeaf(exactLimit, "test file"));
        assertDoesNotThrow(() -> WindowsFileNamePolicy.requireSafeLeaf(withSurrogatePair, "test file"));
        assertDoesNotThrow(() -> WindowsFileNamePolicy.requireSafeLeaf(maxWithSurrogatePair, "test file"));
    }

    /** Rejects empty, overlong, path-escaping, trailing-dot/space, unsafe-char, surrogate, and reserved leaves. */
    @Test
    void requireSafeLeafRejectsUnsafeAndReservedNames() {
        List<String> invalidLeaves = List.of(
                "",
                ".",
                "..",
                "a".repeat(WindowsFileNamePolicy.MAX_COMPONENT_UTF16_CODE_UNITS + 1),
                "a".repeat(254) + "\uD83D\uDE00",
                "trailing-dot.",
                "trailing-space ",
                "sub/file.txt",
                "sub\\file.txt",
                "C:\\file.txt",
                "bad<name>.txt",
                "bad:name.txt",
                "bad\"name.txt",
                "bad|name.txt",
                "bad?name.txt",
                "bad*name.txt",
                "ctrl\u0000name.txt",
                "ctrl\u001Fname.txt",
                "line\nbreak.txt",
                "unpaired-high-\uD83D.txt",
                "unpaired-low-\uDE00.txt",
                "CON",
                "con.json",
                "PRN.txt",
                "aux.tar.gz",
                "NUL",
                "CLOCK$",
                "clock$.ini",
                "CLOC\u212A$.ini",
                "COM1.txt",
                "com9",
                "COM\u00B9.json",
                "com\u00B2.json",
                "COM\u00B3",
                "LPT1.txt",
                "lpt9.json",
                "LPT\u00B9.json",
                "lpt\u00B2",
                "LPT\u00B3.txt");

        for (String candidate : invalidLeaves) {
            assertThrows(IOException.class,
                    () -> WindowsFileNamePolicy.requireSafeLeaf(candidate, "test file"),
                    () -> "Expected requireSafeLeaf to reject: " + candidate);
        }
        assertThrows(NullPointerException.class, () -> WindowsFileNamePolicy.requireSafeLeaf(null, "test file"));
        assertThrows(NullPointerException.class, () -> WindowsFileNamePolicy.requireSafeLeaf("ok.txt", null));
    }

    /** Classifies ASCII control characters and reserved Windows punctuation as unsafe while allowing percent. */
    @Test
    void isUnsafeCharacterMatchesRawWindowsRules() {
        for (int cp = 0; cp < 0x20; cp++)
            assertTrue(WindowsFileNamePolicy.isUnsafeCharacter(cp), "Control char should be unsafe: " + cp);
        for (char reserved : new char[]{'<', '>', ':', '"', '/', '\\', '|', '?', '*'})
            assertTrue(WindowsFileNamePolicy.isUnsafeCharacter(reserved), "Reserved char should be unsafe: " + reserved);

        assertFalse(WindowsFileNamePolicy.isUnsafeCharacter(' '));
        assertFalse(WindowsFileNamePolicy.isUnsafeCharacter('%'));
        assertFalse(WindowsFileNamePolicy.isUnsafeCharacter('.'));
        assertFalse(WindowsFileNamePolicy.isUnsafeCharacter('A'));
        assertFalse(WindowsFileNamePolicy.isUnsafeCharacter(0x1F600));
    }

    /** Matches reserved Windows device basenames before the first literal dot across ASCII and Unicode case. */
    @Test
    void isReservedBasenameMatchesBeforeFirstDot() {
        assertTrue(WindowsFileNamePolicy.isReservedBasename("CON"));
        assertTrue(WindowsFileNamePolicy.isReservedBasename("con.json"));
        assertTrue(WindowsFileNamePolicy.isReservedBasename("NUL.tar.gz"));
        assertTrue(WindowsFileNamePolicy.isReservedBasename("prn"));
        assertTrue(WindowsFileNamePolicy.isReservedBasename("AuX.txt"));
        assertTrue(WindowsFileNamePolicy.isReservedBasename("CLOCK$"));
        assertTrue(WindowsFileNamePolicy.isReservedBasename("clock$.txt"));
        assertTrue(WindowsFileNamePolicy.isReservedBasename("CLOC\u212A$.txt"));
        assertTrue(WindowsFileNamePolicy.isReservedBasename("COM1"));
        assertTrue(WindowsFileNamePolicy.isReservedBasename("com\u00B9.txt"));
        assertTrue(WindowsFileNamePolicy.isReservedBasename("LPT\u00B2.json"));
        assertTrue(WindowsFileNamePolicy.isReservedBasename("lpt\u00B3"));

        assertFalse(WindowsFileNamePolicy.isReservedBasename(""));
        assertFalse(WindowsFileNamePolicy.isReservedBasename(".CON"));
        assertFalse(WindowsFileNamePolicy.isReservedBasename("COM0"));
        assertFalse(WindowsFileNamePolicy.isReservedBasename("LPT0.txt"));
        assertFalse(WindowsFileNamePolicy.isReservedBasename("COM10.txt"));
        assertFalse(WindowsFileNamePolicy.isReservedBasename("CONSOLE.txt"));
        assertFalse(WindowsFileNamePolicy.isReservedBasename("myCON.txt"));
        assertThrows(NullPointerException.class, () -> WindowsFileNamePolicy.isReservedBasename(null));
    }

    /** Detects and rejects unpaired high or low surrogates while accepting valid supplementary pairs. */
    @Test
    void surrogateHelpersValidateUtf16Scalars() {
        assertFalse(WindowsFileNamePolicy.containsUnpairedSurrogate("plain ASCII"));
        assertFalse(WindowsFileNamePolicy.containsUnpairedSurrogate("valid-\uD83D\uDE00-pair"));
        assertDoesNotThrow(() -> WindowsFileNamePolicy.validateUnicodeScalars("valid-\uD83D\uDE00-pair", "Name"));

        assertTrue(WindowsFileNamePolicy.containsUnpairedSurrogate("\uD83D"));
        assertTrue(WindowsFileNamePolicy.containsUnpairedSurrogate("\uD83Dx"));
        assertTrue(WindowsFileNamePolicy.containsUnpairedSurrogate("x\uDE00"));
        assertTrue(WindowsFileNamePolicy.containsUnpairedSurrogate("\uDE00\uD83D"));

        IllegalArgumentException highError = assertThrows(IllegalArgumentException.class,
                () -> WindowsFileNamePolicy.validateUnicodeScalars("a\uD83Db", "Preset name"));
        assertTrue(highError.getMessage().contains("Preset name"));
        assertTrue(highError.getMessage().contains("high"));

        IllegalArgumentException lowError = assertThrows(IllegalArgumentException.class,
                () -> WindowsFileNamePolicy.validateUnicodeScalars("a\uDE00b", "Preset name"));
        assertTrue(lowError.getMessage().contains("Preset name"));
        assertTrue(lowError.getMessage().contains("low"));
    }
}
