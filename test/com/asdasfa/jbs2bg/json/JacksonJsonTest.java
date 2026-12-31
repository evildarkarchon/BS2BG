package com.asdasfa.jbs2bg.json;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import org.junit.jupiter.api.Test;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.ObjectWriteContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.exc.StreamConstraintsException;

/**
 * Verifies the repository-owned Jackson factory, constraint, escaping, and location-fallback contract.
 */
final class JacksonJsonTest {
    private static final Path PROJECT_RESOURCE_LIMITS =
            Path.of("test-resources", "json-oracles", "project", "resource-limits.properties");

    /**
     * Loads the repository-owned Project resource-limit oracle properties.
     */
    private static Properties loadProjectResourceLimits() throws IOException {
        Properties limits = new Properties();
        try (var reader = Files.newBufferedReader(PROJECT_RESOURCE_LIMITS, StandardCharsets.UTF_8)) {
            limits.load(reader);
        }
        return limits;
    }

    /**
     * Reads the owned maximum JSON nesting depth from the permanent Project resource-limit oracle.
     */
    private static int maximumNestingDepth() throws IOException {
        return Integer.parseInt(loadProjectResourceLimits().getProperty("maximumNestingDepth"));
    }

    /**
     * Builds a UTF-8 JSON payload consisting of {@code depth} nested empty arrays.
     */
    private static byte[] nestedArrayPayload(int depth) {
        return ("[".repeat(depth) + "]".repeat(depth)).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Drains every token from the supplied UTF-8 input using the Project reader factory.
     */
    private static void drainProjectInput(byte[] utf8) {
        try (JsonParser parser = JacksonJson.projectReaderFactory()
                .createParser(ObjectReadContext.empty(), utf8)) {
            while (parser.nextToken() != null) {
                // Drain tokens to exercise Jackson's streaming constraints.
            }
        }
    }

    /**
     * Both reader factories lock every owned {@link StreamReadConstraints} bound to {@link JsonProfile}
     * and the permanent Project resource-limit oracle.
     */
    @Test
    void readerFactoriesLockStreamReadConstraintsToOwnedProfilesAndOracle() throws IOException {
        Properties limits = loadProjectResourceLimits();
        long projectMaximumDocumentBytes = Long.parseLong(limits.getProperty("maximumDocumentBytes"));
        long projectMaximumTokens = Long.parseLong(limits.getProperty("maximumTokens"));
        int maximumNestingDepth = Integer.parseInt(limits.getProperty("maximumNestingDepth"));
        int maximumTextUtf8Bytes = Integer.parseInt(limits.getProperty("maximumTextUtf8Bytes"));
        int maximumNumberCharacters = Integer.parseInt(limits.getProperty("maximumNumberCharacters"));

        assertEquals(projectMaximumDocumentBytes, JsonProfile.PROJECT.maximumDocumentBytes());
        assertEquals(projectMaximumTokens, JsonProfile.PROJECT.maximumTokens());
        assertEquals(projectMaximumDocumentBytes, JacksonJson.projectMaximumDocumentBytes());

        StreamReadConstraints projectConstraints = JacksonJson.projectReaderFactory().streamReadConstraints();
        assertEquals(projectMaximumDocumentBytes, projectConstraints.getMaxDocumentLength());
        assertEquals(projectMaximumTokens, projectConstraints.getMaxTokenCount());
        assertEquals(maximumNestingDepth, projectConstraints.getMaxNestingDepth());
        assertEquals(maximumTextUtf8Bytes, projectConstraints.getMaxNameLength());
        assertEquals(maximumTextUtf8Bytes, projectConstraints.getMaxStringLength());
        assertEquals(maximumNumberCharacters, projectConstraints.getMaxNumberLength());

        assertEquals(8L * 1024L * 1024L, JsonProfile.SETTINGS.maximumDocumentBytes());
        assertEquals(500_000L, JsonProfile.SETTINGS.maximumTokens());
        assertEquals(JsonProfile.SETTINGS.maximumDocumentBytes(), JacksonJson.settingsMaximumDocumentBytes());

        StreamReadConstraints settingsConstraints = JacksonJson.settingsReaderFactory().streamReadConstraints();
        assertEquals(JsonProfile.SETTINGS.maximumDocumentBytes(), settingsConstraints.getMaxDocumentLength());
        assertEquals(JsonProfile.SETTINGS.maximumTokens(), settingsConstraints.getMaxTokenCount());
        assertEquals(maximumNestingDepth, settingsConstraints.getMaxNestingDepth());
        assertEquals(maximumTextUtf8Bytes, settingsConstraints.getMaxNameLength());
        assertEquals(maximumTextUtf8Bytes, settingsConstraints.getMaxStringLength());
        assertEquals(maximumNumberCharacters, settingsConstraints.getMaxNumberLength());
    }

    /**
     * The Project reader factory rejects nesting depth 65 at runtime, covering the one constraint
     * unreachable through the strict five-level Project schema.
     */
    @Test
    void projectReaderFactoryRejectsNestingBeyondOwnedDepthLimit() throws IOException {
        int maximumNestingDepth = maximumNestingDepth();

        assertDoesNotThrow(() -> drainProjectInput(nestedArrayPayload(maximumNestingDepth)));
        assertThrows(StreamConstraintsException.class,
                () -> drainProjectInput(nestedArrayPayload(maximumNestingDepth + 1)));
    }

    /**
     * The canonical writer emits supplementary Unicode as raw UTF-8 scalars and control escapes in lowercase hex.
     */
    @Test
    void canonicalWriterFactoryEmitsUtf8ScalarsAndLowercaseControlEscapes() {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (JsonGenerator generator = JacksonJson.canonicalWriterFactory()
                .createGenerator(ObjectWriteContext.empty(), output)) {
            generator.writeString("😀\u0001\u001f");
        }

        byte[] written = output.toByteArray();
        String expected = "\"😀\\u0001\\u001f\"";
        assertArrayEquals(expected.getBytes(StandardCharsets.UTF_8), written);
        assertEquals(expected, new String(written, StandardCharsets.UTF_8));
    }

    /**
     * The shared text guard enforces the exact one-MiB UTF-8 byte boundary for ASCII and four-byte scalars.
     */
    @Test
    void exceedsTextLimitEnforcesExactOneMibUtf8BoundaryForAsciiAndSupplementaryText() throws IOException {
        int maximumTextUtf8Bytes = Integer.parseInt(
                loadProjectResourceLimits().getProperty("maximumTextUtf8Bytes"));

        assertFalse(JacksonJson.exceedsTextLimit("a".repeat(maximumTextUtf8Bytes)));
        assertTrue(JacksonJson.exceedsTextLimit("a".repeat(maximumTextUtf8Bytes + 1)));

        String supplementaryAtLimit = "😀".repeat(maximumTextUtf8Bytes / 4);
        assertEquals(maximumTextUtf8Bytes, supplementaryAtLimit.getBytes(StandardCharsets.UTF_8).length);
        assertFalse(JacksonJson.exceedsTextLimit(supplementaryAtLimit));
        assertTrue(JacksonJson.exceedsTextLimit(supplementaryAtLimit + "a"));
        assertTrue(JacksonJson.exceedsTextLimit("😀".repeat((maximumTextUtf8Bytes / 4) + 1)));
    }

    /**
     * Diagnostic paths apply RFC 6901 escaping across root and nested owners without double-escaping tildes.
     */
    @Test
    void memberPathAppliesRfc6901EscapingForRootAndNestedOwners() {
        assertEquals("/SliderPresets", JacksonJson.memberPath("/", "SliderPresets"));
        assertEquals("/SliderPresets/Default", JacksonJson.memberPath("/SliderPresets", "Default"));
        assertEquals("/a~0b", JacksonJson.memberPath("/", "a~b"));
        assertEquals("/a~1b", JacksonJson.memberPath("/", "a/b"));
        assertEquals("/parent/a~1b~0c", JacksonJson.memberPath("/parent", "a/b~c"));
        assertEquals("/~01", JacksonJson.memberPath("/", "~1"));
        assertEquals("/parent/~0~1", JacksonJson.memberPath("/parent", "~/"));
    }

    /**
     * Constraint classification matches only real {@link StreamConstraintsException} failures and handles null safely.
     */
    @Test
    void isConstraintFailureDistinguishesStreamConstraintsFromSyntaxAndNull() throws IOException {
        byte[] deepInput = nestedArrayPayload(maximumNestingDepth() + 1);
        StreamConstraintsException constraintFailure = assertThrows(
                StreamConstraintsException.class, () -> drainProjectInput(deepInput));
        JacksonException syntaxFailure = assertThrows(
                JacksonException.class, () -> drainProjectInput("{bad".getBytes(StandardCharsets.UTF_8)));

        assertTrue(JacksonJson.isConstraintFailure(constraintFailure));
        assertFalse(JacksonJson.isConstraintFailure(syntaxFailure));
        assertFalse(JacksonJson.isConstraintFailure(null));
    }

    /**
     * Location fallback prefers non-null exception coordinates, falls back to an open parser on null-location
     * stream-constraint failures, and safely returns null when no parser is available.
     */
    @Test
    void bestLocationPrefersExceptionCoordinateFallsBackToOpenParserAndHandlesNullParser() throws IOException {
        JacksonException syntaxFailure = assertThrows(
                JacksonException.class, () -> drainProjectInput("\n  {bad".getBytes(StandardCharsets.UTF_8)));
        TokenStreamLocation exceptionLocation = syntaxFailure.getLocation();
        assertNotNull(exceptionLocation);
        assertEquals(2, exceptionLocation.getLineNr());

        try (JsonParser otherParser = JacksonJson.projectReaderFactory()
                .createParser(ObjectReadContext.empty(), "{}".getBytes(StandardCharsets.UTF_8))) {
            assertNotNull(otherParser.nextToken());
            assertSame(exceptionLocation, JacksonJson.bestLocation(syntaxFailure, otherParser));
        }

        byte[] deepInput = nestedArrayPayload(maximumNestingDepth() + 1);
        StreamConstraintsException constraintFailure = null;
        TokenStreamLocation fallbackLocation = null;
        try (JsonParser parser = JacksonJson.projectReaderFactory()
                .createParser(ObjectReadContext.empty(), deepInput)) {
            try {
                while (parser.nextToken() != null) {
                    // Drain until depth 65 triggers a null-location StreamConstraintsException.
                }
            } catch (StreamConstraintsException exception) {
                constraintFailure = exception;
                assertNull(exception.getLocation());
                fallbackLocation = JacksonJson.bestLocation(exception, parser);
            }
        }

        assertNotNull(constraintFailure);
        assertNotNull(fallbackLocation);
        assertEquals(1, fallbackLocation.getLineNr());
        assertTrue(fallbackLocation.getColumnNr() >= 1);
        assertNull(JacksonJson.bestLocation(constraintFailure, null));
    }
}
