package com.asdasfa.jbs2bg.data;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.asdasfa.jbs2bg.json.JacksonJson;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.ObjectWriteContext;
import tools.jackson.core.TokenStreamLocation;

/**
 * Owns the production JSON format boundary for paired Standard and UUNP Settings documents.
 */
final class SettingsJacksonAdapter {
    private SettingsJacksonAdapter() {
    }

    /**
     * Parses both Settings sources completely before returning one publishable pair.
     * No live Settings collection is mutated when either source fails.
     *
     * @param standardSource Standard Settings JSON
     * @param uunpSource     UUNP Settings JSON
     * @return detached pair and ordered non-blocking diagnostics
     * @throws SettingsFormatException when either document is invalid
     */
    static ReadResult readPair(Path standardSource, Path uunpSource) {
        Objects.requireNonNull(standardSource, "standardSource");
        Objects.requireNonNull(uunpSource, "uunpSource");
        List<Settings.Diagnostic> diagnostics = new ArrayList<>();
        Settings.Profile standard = read(standardSource, diagnostics);
        Settings.Profile uunp = read(uunpSource, diagnostics);
        return new ReadResult(new Settings.Snapshot(standard, uunp), diagnostics);
    }

    /**
     * Canonically serializes both Settings Profiles before returning one defensively owned byte pair.
     * The method has no filesystem side effects, leaving atomic publication to the owning Settings workflow.
     *
     * @param snapshot detached validated Settings pair
     * @return canonical Standard and UUNP UTF-8 documents
     * @throws NullPointerException    when the snapshot is null
     * @throws SettingsFormatException when an in-memory value cannot be represented as Settings JSON
     */
    static SettingsPairBytes writePair(Settings.Snapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        return new SettingsPairBytes(writeProfile(snapshot.standard()), writeProfile(snapshot.uunp()));
    }

    /**
     * Reports whether decoded text exceeds the shared Settings one-MiB UTF-8 token limit.
     *
     * @param value decoded text to check
     * @return true when the UTF-8 encoding exceeds the limit
     */
    static boolean exceedsTextLimit(String value) {
        return JacksonJson.exceedsTextLimit(Objects.requireNonNull(value, "value"));
    }

    /**
     * Writes one Settings Profile in deterministic schema and encounter order.
     * A single LF terminates the repository-owned canonical form; Settings readers do not depend on whitespace.
     *
     * @param profile immutable Settings Profile to encode
     * @return canonical UTF-8 bytes
     * @throws SettingsFormatException when a value is non-finite, text or output exceeds resource limits,
     *                                 or Jackson cannot encode the Settings Profile
     */
    private static byte[] writeProfile(Settings.Profile profile) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (JsonGenerator generator = JacksonJson.canonicalWriterFactory()
                .createGenerator(ObjectWriteContext.empty(), output)) {
            generator.writeStartObject();
            generator.writeName("Defaults");
            generator.writeStartObject();
            for (Map.Entry<String, Settings.DefaultSliderValue> entry : profile.defaults().entrySet()) {
                String name = entry.getKey();
                requireWritableText(name, child("/Defaults", name), "member name");
                generator.writeName(name);
                generator.writeStartObject();
                writeFiniteNumber(generator, "valueSmall", entry.getValue().valueSmall(),
                        child(child("/Defaults", name), "valueSmall"));
                writeFiniteNumber(generator, "valueBig", entry.getValue().valueBig(),
                        child(child("/Defaults", name), "valueBig"));
                generator.writeEndObject();
            }
            generator.writeEndObject();
            generator.writeName("Multipliers");
            generator.writeStartObject();
            for (Map.Entry<String, Float> entry : profile.multipliers().entrySet()) {
                String name = entry.getKey();
                String path = child("/Multipliers", name);
                requireWritableText(name, path, "member name");
                writeFiniteNumber(generator, name, entry.getValue(), path);
            }
            generator.writeEndObject();
            generator.writeName("Inverted");
            generator.writeStartArray();
            int invertedIndex = 0;
            for (String sliderName : profile.inverted()) {
                requireWritableText(sliderName, "/Inverted/" + invertedIndex++, "string");
                generator.writeString(sliderName);
            }
            generator.writeEndArray();
            generator.writeEndObject();
            generator.writeRaw('\n');
        } catch (SettingsFormatException exception) {
            throw exception;
        } catch (JacksonException exception) {
            // ByteArrayOutputStream cannot fail; this translation keeps Jackson out of the Settings seam.
            throw new SettingsFormatException("SETTINGS_WRITE_FAILED", "<detached-settings>", "/", 0, 0,
                    "Settings JSON could not be represented.");
        }
        byte[] bytes = output.toByteArray();
        // Every serialized Settings Profile must remain acceptable to the same reader that
        // will consume it on Reload or the next application startup.
        if (bytes.length > JacksonJson.settingsMaximumDocumentBytes()) {
            throw new SettingsFormatException("SETTINGS_RESOURCE_LIMIT", "<detached-settings>", "/", 0, 0,
                    "Settings output exceeds the 8 MiB document limit.");
        }
        return bytes;
    }

    /**
     * Writes one finite float property while retaining Java float spelling, including signed zero.
     */
    private static void writeFiniteNumber(JsonGenerator generator, String name, float value, String path) {
        if (!Float.isFinite(value))
            throw new SettingsFormatException("SETTINGS_NUMBER_NON_FINITE", "<detached-settings>", path, 0, 0,
                    "Settings number must be finite before writing.");
        generator.writeNumberProperty(name, value);
    }

    /**
     * Applies the reader's UTF-8 text boundary before canonical bytes can become
     * durable and make the next Settings reload fail.
     *
     * @param value slider name about to be serialized
     * @param path  stable Settings location for a rejected value
     * @param kind  human-readable JSON token kind
     * @throws SettingsFormatException when the encoded text exceeds one MiB
     */
    private static void requireWritableText(String value, String path, String kind) {
        if (JacksonJson.exceedsTextLimit(value)) {
            throw new SettingsFormatException("SETTINGS_RESOURCE_LIMIT", "<detached-settings>", path, 0, 0,
                    "Settings " + kind + " exceeds the 1 MiB UTF-8 limit.");
        }
    }

    /**
     * Reads one Settings source into detached collections, translating I/O and streaming failures before
     * the caller can combine it with the other Settings Profile.
     */
    static Settings.Profile read(Path source, List<Settings.Diagnostic> diagnostics) {
        long sourceSize;
        try {
            sourceSize = Files.size(source);
        } catch (IOException exception) {
            throw failure("SETTINGS_IO_FAILED", source, "/", 0, 0, exception.getMessage());
        }
        // Refuse oversized metadata before opening the source; the bounded stream
        // read below still closes a concurrent replacement or file-growth race.
        if (sourceSize > JacksonJson.settingsMaximumDocumentBytes()) {
            throw failure("SETTINGS_RESOURCE_LIMIT", source, "/", 1, 1,
                    "Settings input exceeds the 8 MiB limit.");
        }
        byte[] bytes;
        try (InputStream input = Files.newInputStream(source)) {
            bytes = readBounded(source, input);
        } catch (IOException exception) {
            throw failure("SETTINGS_IO_FAILED", source, "/", 0, 0, exception.getMessage());
        }
        try (JsonParser parser = JacksonJson.settingsReaderFactory()
                .createParser(ObjectReadContext.empty(), bytes, 0, bytes.length)) {
            return readProfile(parser, source, diagnostics);
        } catch (SettingsFormatException exception) {
            throw exception;
        } catch (JacksonException exception) {
            throw jacksonFailure(exception, source, "/", null);
        }
    }

    /**
     * Reads one already-open Settings stream and rejects content beyond the document boundary.
     * The caller owns the stream lifetime.
     *
     * @param source diagnostic identity for the Settings document
     * @param input  open Settings byte stream
     * @return complete accepted document bytes
     * @throws IOException             when the stream cannot be read
     * @throws SettingsFormatException when the document exceeds eight MiB
     */
    static byte[] readBounded(Path source, InputStream input) throws IOException {
        int maximum = Math.toIntExact(JacksonJson.settingsMaximumDocumentBytes());
        // One extra byte distinguishes an exact-limit document from a growing source without reading its tail.
        byte[] bytes = input.readNBytes(maximum + 1);
        if (bytes.length > maximum) {
            throw failure("SETTINGS_RESOURCE_LIMIT", source, "/", 1, 1,
                    "Settings input exceeds the 8 MiB limit.");
        }
        return bytes;
    }

    /**
     * Parses one complete Settings token stream while the parser remains available for location fallback.
     * Some Jackson constraint exceptions omit their own location, so translating inside this lifetime preserves
     * the last trustworthy parser coordinate.
     */
    private static Settings.Profile readProfile(JsonParser parser, Path source,
                                                List<Settings.Diagnostic> diagnostics) {
        try {
            require(parser.nextToken(), JsonToken.START_OBJECT, source, "/", parser);
            Map<String, Settings.DefaultSliderValue> defaults = new LinkedHashMap<>();
            Map<String, Float> multipliers = new LinkedHashMap<>();
            List<String> inverted = new ArrayList<>();
            Set<String> rootNames = new LinkedHashSet<>();
            JsonToken token;
            while ((token = parser.nextToken()) != JsonToken.END_OBJECT) {
                require(token, JsonToken.PROPERTY_NAME, source, "/", parser);
                String name = requireName(parser, source, "/");
                String path = child("/", name);
                if (!rootNames.add(name))
                    throw duplicate(source, path, parser);
                JsonToken valueToken = parser.nextToken();
                try {
                    switch (name) {
                        case "Defaults" -> readDefaults(parser, valueToken, source, path, defaults, diagnostics);
                        case "Multipliers" -> readMultipliers(parser, valueToken, source, path, multipliers);
                        case "Inverted" -> readInverted(parser, valueToken, source, path, inverted);
                        default -> {
                            diagnostics.add(new Settings.Diagnostic("SETTINGS_MEMBER_UNKNOWN", source.toString(), path,
                                    "Unknown Settings member '" + name + "' was ignored."));
                            parser.skipChildren();
                        }
                    }
                } catch (JacksonException exception) {
                    throw jacksonFailure(exception, source, path, parser);
                }
            }
            for (String required : List.of("Defaults", "Multipliers", "Inverted")) {
                if (!rootNames.contains(required))
                    throw failure("SETTINGS_MEMBER_MISSING", source, child("/", required),
                            parser.currentLocation(), "Settings member '" + required + "' is required.");
            }
            if (parser.nextToken() != null)
                throw failure("SETTINGS_TRAILING_DATA", source, "/", parser.currentTokenLocation(),
                        "Settings input contains trailing data.");
            return new Settings.Profile(defaults, multipliers, inverted);
        } catch (SettingsFormatException exception) {
            throw exception;
        } catch (JacksonException exception) {
            throw jacksonFailure(exception, source, "/", parser);
        }
    }

    /**
     * Translates a Jackson syntax or constraint failure to the stable Settings diagnostic vocabulary,
     * resolving missing exception coordinates from the open parser when available.
     *
     * @param exception Jackson syntax or stream-constraint failure
     * @param source    Settings source path
     * @param path      escaped diagnostic path for the failure
     * @param parser    open parser for missing-location fallback, or {@code null} outside its lifetime
     */
    private static SettingsFormatException jacksonFailure(JacksonException exception, Path source, String path,
                                                          JsonParser parser) {
        String code = JacksonJson.isConstraintFailure(exception)
                ? "SETTINGS_RESOURCE_LIMIT" : "SETTINGS_JSON_MALFORMED";
        return failure(code, source, path, JacksonJson.bestLocation(exception, parser),
                exception.getOriginalMessage());
    }

    /**
     * Reads dynamic slider defaults while applying the legacy endpoint defaults and retaining
     * forward-compatible warnings for unknown fields inside each fixed-schema slider object.
     */
    private static void readDefaults(JsonParser parser, JsonToken token, Path source, String path,
                                     Map<String, Settings.DefaultSliderValue> destination,
                                     List<Settings.Diagnostic> diagnostics) {
        require(token, JsonToken.START_OBJECT, source, path, parser);
        Set<String> names = new LinkedHashSet<>();
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String name = requireName(parser, source, path);
            String memberPath = child(path, name);
            if (!names.add(name))
                throw duplicate(source, memberPath, parser);
            require(parser.nextToken(), JsonToken.START_OBJECT, source, memberPath, parser);
            float small = 0f;
            float big = 1f;
            Set<String> fields = new LinkedHashSet<>();
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                String field = requireName(parser, source, memberPath);
                String fieldPath = child(memberPath, field);
                if (!fields.add(field))
                    throw duplicate(source, fieldPath, parser);
                JsonToken valueToken = parser.nextToken();
                if ("valueSmall".equals(field))
                    small = finiteFloat(parser, valueToken, source, fieldPath);
                else if ("valueBig".equals(field))
                    big = finiteFloat(parser, valueToken, source, fieldPath);
                else {
                    diagnostics.add(new Settings.Diagnostic("SETTINGS_MEMBER_UNKNOWN", source.toString(), fieldPath,
                            "Unknown Settings member '" + field + "' was ignored."));
                    parser.skipChildren();
                }
            }
            destination.put(name, new Settings.DefaultSliderValue(small, big));
        }
    }

    /**
     * Reads dynamic finite multiplier values while rejecting exact duplicate Slider keys.
     */
    private static void readMultipliers(JsonParser parser, JsonToken token, Path source, String path,
                                        Map<String, Float> destination) {
        require(token, JsonToken.START_OBJECT, source, path, parser);
        Set<String> names = new LinkedHashSet<>();
        while (nextObjectToken(parser, source, path) != JsonToken.END_OBJECT) {
            String name = requireName(parser, source, path);
            String memberPath = child(path, name);
            if (!names.add(name))
                throw duplicate(source, memberPath, parser);
            try {
                destination.put(name, finiteFloat(parser, parser.nextToken(), source, memberPath));
            } catch (JacksonException exception) {
                if (JacksonJson.isConstraintFailure(exception))
                    throw jacksonFailure(exception, source, memberPath, parser);
                throw exception;
            }
        }
    }

    /**
     * Reads string identities, enforcing the UTF-8 token limit on every parsed JSON string before
     * {@link Settings.Profile} canonically deduplicates them by first case-insensitive encounter.
     */
    private static void readInverted(JsonParser parser, JsonToken token, Path source, String path,
                                     List<String> destination) {
        require(token, JsonToken.START_ARRAY, source, path, parser);
        int index = 0;
        while ((token = parser.nextToken()) != JsonToken.END_ARRAY) {
            String itemPath = path + "/" + index++;
            require(token, JsonToken.VALUE_STRING, source, itemPath, parser);
            String value = parser.getString();
            requireTextLimit(source, itemPath, value, "string", parser);
            destination.add(value);
        }
    }

    /**
     * Converts an ordinary JSON number through the accepted finite Java-float compatibility path.
     */
    private static float finiteFloat(JsonParser parser, JsonToken token, Path source, String path) {
        if (token != JsonToken.VALUE_NUMBER_INT && token != JsonToken.VALUE_NUMBER_FLOAT)
            throw failure("SETTINGS_VALUE_TYPE_INVALID", source, path, parser.currentTokenLocation(),
                    "Settings value must be a JSON number.");
        float value = Float.parseFloat(parser.getString());
        if (!Float.isFinite(value))
            throw failure("SETTINGS_NUMBER_NON_FINITE", source, path, parser.currentTokenLocation(),
                    "Settings number must convert to a finite Java float.");
        return value;
    }

    /**
     * Advances to the next member or closing brace of an object, attributing lookahead stream-constraint
     * failures (such as overlong numeric lexemes scanned during {@link JsonParser#nextToken()}) to that
     * member while letting malformed-syntax failures propagate to the enclosing section catch.
     */
    private static JsonToken nextObjectToken(JsonParser parser, Path source, String ownerPath) {
        try {
            return parser.nextToken();
        } catch (JacksonException exception) {
            if (JacksonJson.isConstraintFailure(exception))
                throw jacksonFailure(exception, source, memberFailurePath(ownerPath, parser), parser);
            throw exception;
        }
    }

    /**
     * Resolves the member path when Jackson already updated the current token to {@link JsonToken#PROPERTY_NAME}
     * before hitting a stream constraint while scanning the member's lookahead value.
     */
    private static String memberFailurePath(String ownerPath, JsonParser parser) {
        if (parser.currentToken() == JsonToken.PROPERTY_NAME) {
            String name = parser.currentName();
            if (name != null)
                return child(ownerPath, name);
        }
        return ownerPath;
    }

    /**
     * Returns one property name after token-kind and UTF-8 resource-limit validation.
     */
    private static String requireName(JsonParser parser, Path source, String ownerPath) {
        require(parser.currentToken(), JsonToken.PROPERTY_NAME, source, ownerPath, parser);
        String name = parser.currentName();
        requireTextLimit(source, child(ownerPath, name), name, "member name", parser);
        return name;
    }

    /**
     * Requires one exact streaming token kind without enabling Jackson coercion.
     */
    private static void require(JsonToken actual, JsonToken expected, Path source, String path,
                                JsonParser parser) {
        if (actual != expected)
            throw failure("SETTINGS_VALUE_TYPE_INVALID", source, path, parser.currentTokenLocation(),
                    "Expected " + expected + " but found " + actual + ".");
    }

    /**
     * Creates the stable duplicate-member rejection at the member token's coordinate.
     */
    private static SettingsFormatException duplicate(Path source, String path, JsonParser parser) {
        return failure("SETTINGS_MEMBER_DUPLICATE", source, path, parser.currentTokenLocation(),
                "Settings member occurs more than once.");
    }

    /**
     * Rejects a member name or string value that crosses the shared one-MiB UTF-8 limit.
     */
    private static void requireTextLimit(Path source, String path, String value, String kind, JsonParser parser) {
        if (JacksonJson.exceedsTextLimit(value)) {
            throw failure("SETTINGS_RESOURCE_LIMIT", source, path, parser.currentTokenLocation(),
                    "Settings " + kind + " exceeds the 1 MiB UTF-8 limit.");
        }
    }

    /**
     * Appends one RFC 6901-style escaped member segment to a Settings diagnostic path.
     */
    private static String child(String owner, String name) {
        return JacksonJson.memberPath(owner, name);
    }

    /**
     * Translates an optional Jackson coordinate into a stable Settings failure.
     */
    private static SettingsFormatException failure(String code, Path source, String path,
                                                   TokenStreamLocation location, String message) {
        return failure(code, source, path, location == null ? 0 : Math.max(1, location.getLineNr()),
                location == null ? 0 : Math.max(1, location.getColumnNr()), message);
    }

    /**
     * Creates the codec-free Settings exception at already normalized coordinates.
     */
    private static SettingsFormatException failure(String code, Path source, String path,
                                                   int line, int column, String message) {
        return new SettingsFormatException(code, source.toString(), path, line, column, message);
    }

    /**
     * Pairwise read result containing both validated Settings Profiles and their ordered warnings.
     */
    record ReadResult(Settings.Snapshot snapshot, List<Settings.Diagnostic> diagnostics) {
        ReadResult {
            Objects.requireNonNull(snapshot, "snapshot");
            diagnostics = List.copyOf(diagnostics);
        }
    }

    /**
     * Immutable, defensively owned canonical bytes for pairwise Settings publication.
     */
    static final class SettingsPairBytes {
        private final byte[] standardUtf8;
        private final byte[] uunpUtf8;

        /**
         * Takes defensive ownership so neither the writer nor a caller can alter published bytes.
         */
        private SettingsPairBytes(byte[] standardUtf8, byte[] uunpUtf8) {
            this.standardUtf8 = standardUtf8.clone();
            this.uunpUtf8 = uunpUtf8.clone();
        }

        /**
         * Returns an independent copy of the canonical Standard Settings document.
         */
        byte[] standardUtf8() {
            return standardUtf8.clone();
        }

        /**
         * Returns an independent copy of the canonical UUNP Settings document.
         */
        byte[] uunpUtf8() {
            return uunpUtf8.clone();
        }
    }

    /**
     * Stable Settings failure translated at the format-adapter boundary.
     */
    static final class SettingsFormatException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final String code;
        private final String source;
        private final String path;
        private final int line;
        private final int column;

        /**
         * Creates one codec-free Settings failure at a stable source path and coordinate.
         */
        SettingsFormatException(String code, String source, String path, int line, int column, String message) {
            super(message);
            this.code = code;
            this.source = source;
            this.path = path;
            this.line = line;
            this.column = column;
        }

        String code() {
            return code;
        }

        String source() {
            return source;
        }

        String path() {
            return path;
        }

        int line() {
            return line;
        }

        int column() {
            return column;
        }
    }
}
