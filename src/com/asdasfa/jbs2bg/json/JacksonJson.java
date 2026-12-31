package com.asdasfa.jbs2bg.json;

import java.nio.charset.StandardCharsets;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonWriteFeature;

/**
 * Repository-owned Jackson factory, stream-constraint, UTF-8 text-limit, location-fallback,
 * and RFC 6901 diagnostic-path module shared by the format adapters.
 *
 * <p>The class is public only because Java has no friend-package visibility for the
 * three package-owned format adapters. Repository policy tests enforce that no other
 * production source references this internal module or imports Jackson.
 */
public final class JacksonJson {
    private static final int MAXIMUM_NESTING_DEPTH = 64;
    private static final int MAXIMUM_TEXT_BYTES = 1024 * 1024;
    private static final int MAXIMUM_NUMBER_CHARACTERS = 128;
    private static final JsonFactory PROJECT_READER_FACTORY = readerFactory(JsonProfile.PROJECT);
    private static final JsonFactory SETTINGS_READER_FACTORY = readerFactory(JsonProfile.SETTINGS);
    // Preserve Unicode scalar UTF-8 and lowercase legacy control escapes across every canonical writer profile.
    private static final JsonFactory CANONICAL_WRITER_FACTORY = JsonFactory.builder()
            .enable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
            .disable(JsonWriteFeature.WRITE_HEX_UPPER_CASE)
            .build();

    private JacksonJson() {
    }

    /**
     * @return the shared Project parser factory carrying the repository's named constraints
     */
    public static JsonFactory projectReaderFactory() {
        return PROJECT_READER_FACTORY;
    }

    /**
     * @return the shared Settings parser factory carrying the repository's named constraints
     */
    public static JsonFactory settingsReaderFactory() {
        return SETTINGS_READER_FACTORY;
    }

    /**
     * @return the repository's deterministic Core-only writer factory for semantic JSON formats
     */
    public static JsonFactory canonicalWriterFactory() {
        return CANONICAL_WRITER_FACTORY;
    }

    /**
     * @return maximum accepted Project source bytes
     */
    public static long projectMaximumDocumentBytes() {
        return JsonProfile.PROJECT.maximumDocumentBytes();
    }

    /**
     * @return maximum accepted bytes for each Settings Profile source
     */
    public static long settingsMaximumDocumentBytes() {
        return JsonProfile.SETTINGS.maximumDocumentBytes();
    }

    /**
     * Reports whether decoded text exceeds the shared one-MiB UTF-8 token limit.
     */
    public static boolean exceedsTextLimit(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length > MAXIMUM_TEXT_BYTES;
    }

    /**
     * Reports whether Jackson identified one of the repository-configured stream constraints.
     */
    public static boolean isConstraintFailure(JacksonException exception) {
        return exception instanceof StreamConstraintsException;
    }

    /**
     * Uses parser state when a Jackson failure does not carry its own source coordinate.
     */
    public static TokenStreamLocation bestLocation(JacksonException exception, JsonParser parser) {
        TokenStreamLocation location = exception.getLocation();
        if (location != null)
            return location;
        return parser == null ? null : parser.currentLocation();
    }

    /**
     * Appends one RFC 6901-style escaped member segment to an owned diagnostic path.
     *
     * @param owner escaped path of the containing object
     * @param name  unescaped JSON member name
     * @return escaped path of the member
     */
    public static String memberPath(String owner, String name) {
        String escaped = name.replace("~", "~0").replace("/", "~1");
        return "/".equals(owner) ? owner + escaped : owner + "/" + escaped;
    }

    /**
     * Builds the immutable Jackson limit set for one repository profile.
     */
    private static StreamReadConstraints constraints(JsonProfile profile) {
        return StreamReadConstraints.builder()
                .maxNestingDepth(MAXIMUM_NESTING_DEPTH)
                .maxDocumentLength(profile.maximumDocumentBytes())
                .maxTokenCount(profile.maximumTokens())
                // Jackson counts decoded UTF-16 units; exceedsTextLimit supplies the required UTF-8-byte check.
                .maxNameLength(MAXIMUM_TEXT_BYTES)
                .maxStringLength(MAXIMUM_TEXT_BYTES)
                .maxNumberLength(MAXIMUM_NUMBER_CHARACTERS)
                .build();
    }

    /**
     * Builds one named strict-reader factory; adapters share the completed configuration.
     */
    private static JsonFactory readerFactory(JsonProfile profile) {
        return JsonFactory.builder().streamReadConstraints(constraints(profile)).build();
    }
}
