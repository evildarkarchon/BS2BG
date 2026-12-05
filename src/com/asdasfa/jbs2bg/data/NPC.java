package com.asdasfa.jbs2bg.data;

import java.util.Objects;

/**
 * Immutable NPC Database source row. Project promotion copies these values into
 * an independent NPC Morph Assignment through ProjectSession.
 */
public final class NPC {

    private final String mod;
    private final String name;
    private final String editorId;
    private final String race;
    private final String sourceFormId;
    private final String formId;

    /**
     * Parses one legacy NPC text row for the session-scoped NPC Database.
     *
     * @param line pipe-delimited plugin, name, editor ID, race, and form ID values
     * @throws NullPointerException     when line is null
     * @throws IllegalArgumentException when the row does not contain every required value
     */
    public NPC(String line) {
        String[] values = Objects.requireNonNull(line, "line").split("\\|");
        if (values.length < 5)
            throw new IllegalArgumentException("NPC row must contain plugin, name, editor ID, race, and form ID");
        for (int index = 0; index < values.length; index++)
            values[index] = values[index].trim();

        mod = values[0];
        editorId = values[2];
        name = fallbackDisplayName(values[1], editorId);
        String[] raceParts = values[3].split("\"");
        // String.split drops a trailing empty value, so a lone quote otherwise has no race part to inspect.
        if (raceParts.length == 0)
            throw new IllegalArgumentException("NPC race contains no value before the quote");
        race = raceParts[0].trim();
        sourceFormId = values[4];
        formId = normalizeFormId(sourceFormId);
    }

    /**
     * Keeps the final six digits and strips leading zeroes, preserving one zero.
     * Callers validate source syntax where their input boundary requires it.
     *
     * @param value raw Form ID
     * @return the load-order-independent Form ID representation
     * @throws NullPointerException when value is null
     */
    public static String normalizeFormId(String value) {
        String normalized = Objects.requireNonNull(value, "value").trim();
        if (normalized.length() > 6)
            normalized = normalized.substring(normalized.length() - 6);
        return normalized.replaceFirst("^0+(?!$)", "");
    }

    /**
     * Returns the trimmed display name, or the legacy fallback label when the
     * display name is absent or blank.
     *
     * @param displayName optional display name
     * @param editorId    NPC editor ID embedded in the fallback label
     * @return non-blank display name
     * @throws NullPointerException when editorId is null
     */
    public static String fallbackDisplayName(String displayName, String editorId) {
        String normalizedEditorId = Objects.requireNonNull(editorId, "editorId").trim();
        if (displayName == null || displayName.isBlank())
            return "Unnamed (" + normalizedEditorId + ")";
        return displayName.trim();
    }

    /**
     * @return source plugin or mod name
     */
    public String getMod() {
        return mod;
    }

    /**
     * @return NPC display name
     */
    public String getName() {
        return name;
    }

    /**
     * @return NPC editor ID
     */
    public String getEditorId() {
        return editorId;
    }

    /**
     * @return NPC race
     */
    public String getRace() {
        return race;
    }

    /**
     * @return normalized six-digit-or-shorter form ID
     */
    public String getFormId() {
        return formId;
    }

    /**
     * Returns the unnormalized source field so Project promotion can validate every original character.
     * The catalog still displays the legacy shortened Form ID from {@link #getFormId()}.
     *
     * @return trimmed source Form ID before load-order prefix removal
     */
    public String getSourceFormId() {
        return sourceFormId;
    }
}
