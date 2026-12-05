package com.asdasfa.jbs2bg.project;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import com.asdasfa.jbs2bg.data.NPC;

/**
 * Pure, single-source validation and normalization rules shared by {@link Project},
 * {@link ProjectJacksonAdapter}, {@link BodySlidePresetFileParser}, and
 * {@link DefaultProjectSession}.
 *
 * <p>No Settings, I/O, or session state lives here. Callers supply their own
 * source-location mapping (JSON pointer, XML XPath, or logical edit element)
 * using the stable {@link Problem#field()} and {@link Problem#code()} values.
 */
final class ProjectValueRules {

    private static final Pattern RAW_FORM_ID_PATTERN = Pattern.compile("[0-9A-Fa-f]{1,8}");

    private ProjectValueRules() {
    }

    /**
     * Normalizes an imported Slider Preset name from BodySlide XML or legacy
     * Project JSON by replacing dots with spaces and trimming surrounding whitespace.
     *
     * @param rawName raw persisted or XML attribute name
     * @return normalized name, possibly empty when the input contained only dots or whitespace
     */
    static String normalizeImportedSliderPresetName(String rawName) {
        return rawName == null ? "" : rawName.replace('.', ' ').trim();
    }

    /**
     * Validates a Slider Preset name against the universal Project rules:
     * non-empty after trimming and free of dots.
     *
     * @param requestedName caller-supplied or normalized name
     * @return validation problem, or empty when valid
     */
    static Optional<Problem> validateSliderPresetName(String requestedName) {
        if (requestedName == null || requestedName.trim().isEmpty())
            return Optional.of(new Problem(ProjectDiagnosticCodes.SLIDER_PRESET_NAME_REQUIRED, "name",
                    "A Slider Preset name must not be empty."));
        if (requestedName.trim().indexOf('.') >= 0)
            return Optional.of(new Problem(ProjectDiagnosticCodes.SLIDER_PRESET_NAME_CONTAINS_DOT, "name",
                    "A Slider Preset name must not contain dots."));
        return Optional.empty();
    }

    /**
     * Returns the trimmed Slider Preset display name after validation has succeeded.
     *
     * @param requestedName validated Slider Preset name
     * @return trimmed display name
     */
    static String normalizeSliderPresetName(String requestedName) {
        return Objects.requireNonNull(requestedName, "requestedName").trim();
    }

    /**
     * Validates a Custom Morph Target name: non-empty after trimming while
     * preserving BodyGen condition syntax.
     *
     * @param requestedName caller-supplied or persisted name
     * @return validation problem, or empty when valid
     */
    static Optional<Problem> validateCustomMorphTargetName(String requestedName) {
        if (requestedName == null || requestedName.trim().isEmpty())
            return Optional.of(new Problem(ProjectDiagnosticCodes.CUSTOM_MORPH_TARGET_NAME_REQUIRED, "name",
                    "A Custom Morph Target name must not be empty."));
        return Optional.empty();
    }

    /**
     * Returns the trimmed Custom Morph Target display name after validation has succeeded.
     *
     * @param requestedName validated Custom Morph Target name
     * @return trimmed display name
     */
    static String normalizeCustomMorphTargetName(String requestedName) {
        return Objects.requireNonNull(requestedName, "requestedName").trim();
    }

    /**
     * Validates one slider-choice name: must not be empty or whitespace-only.
     *
     * @param name slider-choice name
     * @return validation problem at field {@code "name"}, or empty when valid
     */
    static Optional<Problem> validateSliderChoiceName(String name) {
        if (name == null || name.trim().isEmpty())
            return Optional.of(new Problem(ProjectDiagnosticCodes.SLIDER_CHOICE_NAME_REQUIRED, "name",
                    "A slider-choice name must not be empty."));
        return Optional.empty();
    }

    /**
     * Validates slider-choice randomization percentages against inclusive 0..100
     * bounds and {@code min <= max}, preserving the per-field distinction
     * ({@code "pctMin"} vs {@code "pctMax"}) for JSON-pointer diagnostics.
     *
     * @param percentageMinimum lower randomization percentage
     * @param percentageMaximum upper randomization percentage
     * @return validation problem, or empty when valid
     */
    static Optional<Problem> validateSliderChoicePercentages(int percentageMinimum, int percentageMaximum) {
        if (percentageMinimum < 0 || percentageMinimum > 100)
            return Optional.of(new Problem(ProjectDiagnosticCodes.SLIDER_CHOICE_PERCENTAGE_INVALID, "pctMin",
                    "Slider-choice minimum percentage must be between 0 and 100."));
        if (percentageMaximum < 0 || percentageMaximum > 100)
            return Optional.of(new Problem(ProjectDiagnosticCodes.SLIDER_CHOICE_PERCENTAGE_INVALID, "pctMax",
                    "Slider-choice maximum percentage must be between 0 and 100."));
        if (percentageMinimum > percentageMaximum)
            return Optional.of(new Problem(ProjectDiagnosticCodes.SLIDER_CHOICE_PERCENTAGE_INVALID, "pctMin",
                    "Slider-choice minimum percentage must not exceed its maximum."));
        return Optional.empty();
    }

    /**
     * Validates one slider choice independently of its siblings: non-blank name
     * and well-formed randomization percentages.
     *
     * @param choice slider choice to check
     * @return validation problem, or empty when valid
     */
    static Optional<Problem> validateSliderChoice(SliderChoiceSnapshot choice) {
        Objects.requireNonNull(choice, "choice");
        Optional<Problem> nameProblem = validateSliderChoiceName(choice.getName());
        if (nameProblem.isPresent())
            return nameProblem;
        return validateSliderChoicePercentages(choice.getPercentageMinimum(), choice.getPercentageMaximum());
    }

    /**
     * Records a slider-choice name in a caller-owned case-insensitive set and
     * reports a duplicate when already present.
     *
     * @param representedNames case-insensitive set of names seen so far
     * @param choiceName       candidate slider-choice name
     * @return duplicate problem at field {@code "name"}, or empty when unique
     */
    static Optional<Problem> validateUniqueSliderChoiceName(Set<String> representedNames, String choiceName) {
        if (!representedNames.add(choiceName))
            return Optional.of(new Problem(ProjectDiagnosticCodes.SLIDER_CHOICE_NAME_DUPLICATE, "name",
                    "A Slider Preset cannot contain duplicate slider-choice names: " + choiceName));
        return Optional.empty();
    }

    /**
     * Validates a complete slider-choice collection: every choice must be valid
     * on its own and choice names must be unique without regard to case.
     *
     * @param choices complete slider-choice collection
     * @return first validation problem in list order, or empty when valid
     */
    static Optional<Problem> validateSliderChoices(List<SliderChoiceSnapshot> choices) {
        Objects.requireNonNull(choices, "choices");
        Set<String> seenNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (SliderChoiceSnapshot choice : choices) {
            Optional<Problem> problem = validateSliderChoice(choice);
            if (problem.isPresent())
                return problem;
            Optional<Problem> duplicate = validateUniqueSliderChoiceName(seenNames, choice.getName());
            if (duplicate.isPresent())
                return duplicate;
        }
        return Optional.empty();
    }

    /**
     * Validates and normalizes the four universal NPC Morph Assignment fields
     * ({@code Mod}, {@code EditorId}, {@code Race}, {@code FormId}) without
     * altering the display name. Raw Form ID syntax is checked before load-order
     * prefix removal so malformed prefixes are always rejected.
     *
     * @param pluginName source plugin or mod name
     * @param editorId   NPC editor ID
     * @param race       NPC race
     * @param rawFormId  raw Form ID before normalization
     * @return either normalized fields or the first per-field problem
     */
    static NpcValidation validateNpc(String pluginName, String editorId, String race, String rawFormId) {
        if (isBlank(pluginName))
            return NpcValidation.rejected(new Problem(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED, "Mod",
                    "Plugin name, editor ID, race, and Form ID are required for an NPC Morph Assignment."));
        if (isBlank(editorId))
            return NpcValidation.rejected(new Problem(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED, "EditorId",
                    "Plugin name, editor ID, race, and Form ID are required for an NPC Morph Assignment."));
        if (isBlank(race))
            return NpcValidation.rejected(new Problem(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED, "Race",
                    "Plugin name, editor ID, race, and Form ID are required for an NPC Morph Assignment."));
        if (isBlank(rawFormId))
            return NpcValidation.rejected(new Problem(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_REQUIRED, "FormId",
                    "Plugin name, editor ID, race, and Form ID are required for an NPC Morph Assignment."));

        String normalizedPlugin = pluginName.trim();
        // Morphs output uses plugin|FormId=relationships, so these characters would create a different target.
        if (normalizedPlugin.codePoints().anyMatch(character -> character == '|' || character == '='
                || Character.isISOControl(character)))
            return NpcValidation.rejected(new Problem(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_PLUGIN_INVALID,
                    "Mod", "Plugin name cannot contain Morphs target delimiters or control characters."));

        String trimmedRawFormId = rawFormId.trim();
        if (!RAW_FORM_ID_PATTERN.matcher(trimmedRawFormId).matches())
            return NpcValidation.rejected(new Problem(ProjectDiagnosticCodes.NPC_MORPH_ASSIGNMENT_FORM_ID_INVALID,
                    "FormId", "Form ID must contain one to eight hexadecimal digits."));

        String normalizedEditorId = editorId.trim();
        String normalizedRace = race.trim();
        String normalizedFormId = NPC.normalizeFormId(trimmedRawFormId);
        return NpcValidation.valid(new NormalizedNpc(normalizedPlugin, normalizedEditorId, normalizedRace,
                normalizedFormId));
    }

    /**
     * Validates and normalizes an authored or promoted NPC Morph Assignment,
     * applying the {@code Unnamed (<editorId>)} display-name fallback when the
     * display name is absent or blank.
     *
     * @param displayName       optional display name
     * @param pluginName        source plugin or mod name
     * @param editorId          NPC editor ID
     * @param race              NPC race
     * @param rawFormId         raw Form ID before normalization
     * @param sliderPresetNames requested Slider Preset assignments
     * @return either a normalized snapshot or the first validation problem
     */
    static AuthoredNpcValidation normalizeAuthoredNpc(String displayName, String pluginName, String editorId,
                                                      String race, String rawFormId, List<String> sliderPresetNames) {
        NpcValidation validation = validateNpc(pluginName, editorId, race, rawFormId);
        if (validation.problem() != null)
            return new AuthoredNpcValidation(null, validation.problem());
        NormalizedNpc value = validation.value();
        String normalizedDisplayName = NPC.fallbackDisplayName(displayName, value.editorId());
        NpcMorphAssignmentSnapshot snapshot = new NpcMorphAssignmentSnapshot(normalizedDisplayName,
                value.pluginName(), value.editorId(), value.race(), value.formId(), sliderPresetNames);
        return new AuthoredNpcValidation(snapshot, null);
    }

    /**
     * Reports whether a string is null or contains only whitespace.
     */
    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * Immutable validation problem with stable diagnostic code, field name, and message.
     *
     * @param code    machine-readable code from {@link ProjectDiagnosticCodes}
     * @param field   stable field identifier (e.g. {@code "name"}, {@code "pctMin"}, {@code "Mod"}, {@code "FormId"})
     * @param message human-readable diagnostic message
     */
    record Problem(String code, String field, String message) {
        Problem {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(message, "message");
        }
    }

    /**
     * Validated and normalized universal NPC Morph Assignment fields (excluding display name).
     *
     * @param pluginName trimmed source plugin or mod name
     * @param editorId   trimmed NPC editor ID
     * @param race       trimmed NPC race
     * @param formId     normalized load-order-independent Form ID
     */
    record NormalizedNpc(String pluginName, String editorId, String race, String formId) {
    }

    /**
     * Result of validating the universal NPC fields: exactly one of {@code value}
     * or {@code problem} is non-null.
     *
     * @param value   normalized fields when valid
     * @param problem per-field rejection when invalid
     */
    record NpcValidation(NormalizedNpc value, Problem problem) {
        private static NpcValidation valid(NormalizedNpc value) {
            return new NpcValidation(Objects.requireNonNull(value, "value"), null);
        }

        private static NpcValidation rejected(Problem problem) {
            return new NpcValidation(null, Objects.requireNonNull(problem, "problem"));
        }
    }

    /**
     * Result of validating and normalizing an authored or promoted NPC Morph
     * Assignment: exactly one of {@code snapshot} or {@code problem} is non-null.
     *
     * @param snapshot normalized snapshot when valid
     * @param problem  validation problem when invalid
     */
    record AuthoredNpcValidation(NpcMorphAssignmentSnapshot snapshot, Problem problem) {
    }
}
