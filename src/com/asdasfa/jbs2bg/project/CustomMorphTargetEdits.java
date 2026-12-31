package com.asdasfa.jbs2bg.project;

import java.util.Collections;
import java.util.List;

/**
 * Creates explicit immutable edit requests for the Project's Custom Morph
 * Targets and their Slider Preset relationships. Validation is performed
 * atomically by {@link ProjectSession#apply(ProjectEdit)}.
 */
public final class CustomMorphTargetEdits {
    private CustomMorphTargetEdits() {
    }

    /**
     * Requests creation of a Custom Morph Target without assignments.
     *
     * @param name requested Custom Morph Target name; the session trims and validates it
     * @return an immutable creation request
     */
    public static ProjectEdit create(String name) {
        return create(name, Collections.<String>emptyList());
    }

    /**
     * Requests creation of a Custom Morph Target with explicit Slider Preset
     * relationships chosen by the caller before submission.
     *
     * @param name              requested Custom Morph Target name; the session trims and validates it
     * @param sliderPresetNames initial Slider Preset relationships
     * @return an immutable atomic creation request
     */
    public static ProjectEdit create(String name, List<String> sliderPresetNames) {
        return new Create(name, sliderPresetNames);
    }

    /**
     * Requests assignment of one existing Slider Preset to a Custom Morph Target.
     *
     * @param targetName       existing Custom Morph Target name, compared without regard to case
     * @param sliderPresetName existing Slider Preset name, compared without regard to case
     * @return an immutable assignment-add request
     */
    public static ProjectEdit addSliderPreset(String targetName, String sliderPresetName) {
        return new AddSliderPreset(targetName, sliderPresetName);
    }

    /**
     * Requests atomic assignment of several existing Slider Presets to one Custom
     * Morph Target. Duplicate requested or existing relationships are no-ops.
     *
     * @param targetName        existing Custom Morph Target name, compared without regard to case
     * @param sliderPresetNames caller-selected Slider Preset names
     * @return an immutable assignment-batch request
     */
    public static ProjectEdit addSliderPresets(String targetName, List<String> sliderPresetNames) {
        return new AddSliderPresets(targetName, sliderPresetNames);
    }

    /**
     * Requests removal of one Slider Preset assignment from a Custom Morph Target.
     *
     * @param targetName       existing Custom Morph Target name, compared without regard to case
     * @param sliderPresetName assigned Slider Preset name, compared without regard to case
     * @return an immutable assignment-remove request
     */
    public static ProjectEdit removeSliderPreset(String targetName, String sliderPresetName) {
        return new RemoveSliderPreset(targetName, sliderPresetName);
    }

    /**
     * Requests removal of every Slider Preset assignment from one Custom Morph Target.
     *
     * @param targetName existing Custom Morph Target name, compared without regard to case
     * @return an immutable assignment-clear request
     */
    public static ProjectEdit clearSliderPresets(String targetName) {
        return new ClearSliderPresets(targetName);
    }

    /**
     * Requests deletion of one Custom Morph Target by case-insensitive name.
     *
     * @param name existing Custom Morph Target name
     * @return an immutable deletion request
     */
    public static ProjectEdit delete(String name) {
        return new Delete(name);
    }

    /**
     * Requests one atomic removal of a caller-frozen Custom Morph Target identity set.
     *
     * @param names existing Custom Morph Target names in the captured visible order
     * @return an immutable bulk-deletion request
     */
    public static ProjectEdit deleteAll(List<String> names) {
        return new DeleteAll(names);
    }

    /**
     * Identifies the closed family of Custom Morph Target requests handled by the module.
     */
    sealed interface CustomMorphTargetEdit extends ProjectEdit
            permits Create, AddSliderPreset, AddSliderPresets, RemoveSliderPreset, ClearSliderPresets, Delete,
            DeleteAll {
    }

    /**
     * Immutable creation request interpreted only by the ProjectSession module.
     *
     * @param name              raw caller-supplied Custom Morph Target name; validation remains inside ProjectSession
     * @param sliderPresetNames immutable initial Slider Preset names, or null for session validation
     */
    record Create(String name, List<String> sliderPresetNames) implements CustomMorphTargetEdit {
        /** Defensively copies caller-selected initial relationships before apply time. */
        Create {
            sliderPresetNames = sliderPresetNames == null ? null
                    : ImmutableValues.copyOf(sliderPresetNames, "sliderPresetNames");
        }
    }

    /**
     * Immutable assignment-add request interpreted only by the ProjectSession module.
     *
     * @param targetName       existing Custom Morph Target name
     * @param sliderPresetName existing Slider Preset name
     */
    record AddSliderPreset(String targetName, String sliderPresetName) implements CustomMorphTargetEdit {
    }

    /**
     * Immutable assignment-batch request interpreted only by ProjectSession.
     *
     * @param targetName        existing Custom Morph Target name
     * @param sliderPresetNames immutable selected Slider Preset names, or null for session validation
     */
    record AddSliderPresets(String targetName, List<String> sliderPresetNames) implements CustomMorphTargetEdit {
        /** Defensively copies the caller-selected relationship set before apply time. */
        AddSliderPresets {
            sliderPresetNames = sliderPresetNames == null ? null
                    : ImmutableValues.copyOf(sliderPresetNames, "sliderPresetNames");
        }
    }

    /**
     * Immutable assignment-remove request interpreted only by the ProjectSession module.
     *
     * @param targetName       existing Custom Morph Target name
     * @param sliderPresetName assigned Slider Preset name
     */
    record RemoveSliderPreset(String targetName, String sliderPresetName) implements CustomMorphTargetEdit {
    }

    /**
     * Immutable assignment-clear request interpreted only by the ProjectSession module.
     *
     * @param targetName existing Custom Morph Target name
     */
    record ClearSliderPresets(String targetName) implements CustomMorphTargetEdit {
    }

    /**
     * Immutable deletion request interpreted only by the ProjectSession module.
     *
     * @param name existing Custom Morph Target name
     */
    record Delete(String name) implements CustomMorphTargetEdit {
    }

    /**
     * Immutable filtered bulk deletion interpreted only by the ProjectSession module.
     *
     * @param names immutable selected names, or null for session validation
     */
    record DeleteAll(List<String> names) implements CustomMorphTargetEdit {
        /** Defensively copies the caller-owned visible identity selection before apply time. */
        DeleteAll {
            names = names == null ? null : ImmutableValues.copyOf(names, "names");
        }
    }
}
