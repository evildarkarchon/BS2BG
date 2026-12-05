package com.asdasfa.jbs2bg.storage;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Single source of truth for raw Windows filename leaf validation and classification.
 */
public final class WindowsFileNamePolicy {
    /** Maximum Windows filename component length in UTF-16 code units. */
    public static final int MAX_COMPONENT_UTF16_CODE_UNITS = 255;

    private static final Pattern RESERVED_BASENAME = Pattern.compile(
            "(?:CON|PRN|AUX|NUL|CLOCK\\$|COM[1-9¹²³]|LPT[1-9¹²³])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private WindowsFileNamePolicy() {
    }

    /**
     * Rejects names that Windows cannot represent as one ordinary single-component destination leaf.
     *
     * @param fileName    candidate filename leaf
     * @param description human-readable label used in error messages
     * @throws IOException when the candidate is not a safe Windows leaf
     */
    public static void requireSafeLeaf(String fileName, String description) throws IOException {
        Objects.requireNonNull(description, "description");
        String name = Objects.requireNonNull(fileName, description);
        Path leaf;
        try {
            leaf = Path.of(name);
        } catch (RuntimeException exception) {
            throw new IOException(description + " is not a safe leaf: " + name, exception);
        }
        if (name.isEmpty() || leaf.isAbsolute() || leaf.getNameCount() != 1 || !leaf.equals(leaf.getFileName())
                || name.length() > MAX_COMPONENT_UTF16_CODE_UNITS || name.endsWith(".") || name.endsWith(" ")
                || containsUnsafeCharacter(name) || containsUnpairedSurrogate(name)) {
            throw new IOException(description + " is not a safe Windows leaf: " + name);
        }
        if (isReservedBasename(name))
            throw new IOException(description + " uses a reserved Windows basename: " + name);
    }

    /**
     * Reports whether a Unicode code point is disallowed in a raw Windows filename.
     *
     * @param codePoint Unicode code point to inspect
     * @return true for ASCII control characters and reserved Windows path punctuation
     */
    public static boolean isUnsafeCharacter(int codePoint) {
        return codePoint < 0x20 || codePoint == '<' || codePoint == '>' || codePoint == ':'
                || codePoint == '"' || codePoint == '/' || codePoint == '\\' || codePoint == '|'
                || codePoint == '?' || codePoint == '*';
    }

    /**
     * Reports whether the portion of a filename before its first literal dot matches a Windows reserved device name.
     *
     * @param name candidate filename or basename
     * @return true when the leading basename matches a reserved Windows device name
     */
    public static boolean isReservedBasename(String name) {
        Objects.requireNonNull(name, "name");
        int dot = name.indexOf('.');
        String basename = dot >= 0 ? name.substring(0, dot) : name;
        return RESERVED_BASENAME.matcher(basename).matches();
    }

    /**
     * Reports whether a string contains an unpaired UTF-16 high or low surrogate.
     *
     * @param value string to inspect
     * @return true when any surrogate code unit is unpaired
     */
    public static boolean containsUnpairedSurrogate(String value) {
        Objects.requireNonNull(value, "value");
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (Character.isHighSurrogate(current)) {
                if (index + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(index + 1)))
                    return true;
                index++;
            } else if (Character.isLowSurrogate(current)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Rejects strings containing malformed UTF-16 surrogate pairs before encoding or filesystem operations.
     *
     * @param value       string to validate
     * @param description human-readable label used in error messages
     * @throws IllegalArgumentException when the value contains an unpaired high or low surrogate
     */
    public static void validateUnicodeScalars(String value, String description) {
        Objects.requireNonNull(value, "value");
        Objects.requireNonNull(description, "description");
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (Character.isHighSurrogate(current)) {
                if (index + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(index + 1)))
                    throw new IllegalArgumentException(description + " contains an unpaired high surrogate.");
                index++;
            } else if (Character.isLowSurrogate(current)) {
                throw new IllegalArgumentException(description + " contains an unpaired low surrogate.");
            }
        }
    }

    /** Detects control characters and reserved Windows filename punctuation across code points. */
    private static boolean containsUnsafeCharacter(String name) {
        for (int offset = 0; offset < name.length(); ) {
            int codePoint = name.codePointAt(offset);
            if (isUnsafeCharacter(codePoint))
                return true;
            offset += Character.charCount(codePoint);
        }
        return false;
    }
}
