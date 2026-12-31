package com.asdasfa.jbs2bg.project;

import java.util.List;

/**
 * Creates explicit immutable edit requests for the Project's Slider Preset
 * catalog. Validation is performed atomically by {@link ProjectSession#apply(ProjectEdit)}.
 */
public final class SliderPresetEdits {
    private SliderPresetEdits() {
    }

    /**
     * Requests creation of a non-UUNP Slider Preset seeded with the standard mode's
     * synthesized default choices, matching what a save/reopen cycle would produce.
     *
     * @param name requested Slider Preset name; the session trims and validates it
     * @return an immutable creation request
     */
    public static ProjectEdit create(String name) {
        return new Create(name);
    }

    /**
     * Requests duplication of one Slider Preset under a new logical name.
     *
     * @param sourceName    existing Slider Preset name, compared without regard to case
     * @param duplicateName requested name for the independent copy
     * @return an immutable duplication request
     */
    public static ProjectEdit duplicate(String sourceName, String duplicateName) {
        return new Duplicate(sourceName, duplicateName);
    }

    /**
     * Requests replacement of one Slider Preset's complete observable value. The
     * session rejects replacements containing a blank slider-choice name, names that
     * repeat without regard to case, or percentages outside 0–100 or reversed. When the
     * replacement changes the UUNP flag, its synthesized defaults are rebuilt for
     * the requested mode exactly as {@link #setUunp(String, boolean)} would.
     *
     * @param currentName existing logical Slider Preset name
     * @param replacement requested immutable replacement value
     * @return an immutable full-update request
     */
    public static ProjectEdit update(String currentName, SliderPresetSnapshot replacement) {
        return new Update(currentName, replacement);
    }

    /**
     * Requests a display-name change while retaining the logical Slider Preset.
     *
     * @param currentName existing logical Slider Preset name
     * @param newName     requested display name, including case-only changes
     * @return an immutable rename request
     */
    public static ProjectEdit rename(String currentName, String newName) {
        return new Rename(currentName, newName);
    }

    /**
     * Requests deletion of one Slider Preset by case-insensitive logical name.
     *
     * @param name existing Slider Preset name
     * @return an immutable deletion request
     */
    public static ProjectEdit delete(String name) {
        return new Delete(name);
    }

    /**
     * Requests one atomic removal of a caller-frozen Slider Preset identity set.
     *
     * @param names existing Slider Preset names in the captured visible order
     * @return an immutable bulk-deletion request
     */
    public static ProjectEdit deleteAll(List<String> names) {
        return new DeleteAll(names);
    }

    /**
     * Requests a change to whether a Slider Preset uses UUNP defaults. Like the
     * legacy toggle, the session discards every synthesized default choice and
     * rebuilds the requested mode's missing defaults; explicit choices are retained
     * with effective values re-resolved for absent stored endpoints.
     *
     * @param name existing Slider Preset name, compared without regard to case
     * @param uunp requested UUNP flag
     * @return an immutable UUNP request
     */
    public static ProjectEdit setUunp(String name, boolean uunp) {
        return new SetUunp(name, uunp);
    }

    /**
     * Requests replacement or addition of one immutable slider choice. The session
     * rejects choices whose name is blank, whose percentages are outside 0–100, or
     * whose minimum exceeds the maximum.
     *
     * @param presetName existing Slider Preset name, compared without regard to case
     * @param choice     complete observable slider-choice value
     * @return an immutable slider-choice request
     */
    public static ProjectEdit setSliderChoice(String presetName, SliderChoiceSnapshot choice) {
        return new SetSliderChoice(presetName, choice);
    }

    /**
     * Identifies the closed family of Slider Preset requests handled by the module.
     */
    sealed interface SliderPresetEdit extends ProjectEdit
            permits Create, Duplicate, Update, Rename, Delete, DeleteAll, SetUunp, SetSliderChoice {
    }

    /**
     * Immutable creation request interpreted only by the ProjectSession module.
     *
     * @param name raw caller-supplied Slider Preset name; validation remains inside ProjectSession
     */
    record Create(String name) implements SliderPresetEdit {
    }

    /**
     * Immutable duplication request interpreted only by the ProjectSession module.
     *
     * @param sourceName    existing Slider Preset name
     * @param duplicateName raw caller-supplied duplicate name
     */
    record Duplicate(String sourceName, String duplicateName) implements SliderPresetEdit {
    }

    /**
     * Immutable full-update request interpreted only by the ProjectSession module.
     *
     * @param currentName existing Slider Preset name
     * @param replacement requested replacement, or null for session validation
     */
    record Update(String currentName, SliderPresetSnapshot replacement) implements SliderPresetEdit {
    }

    /**
     * Immutable rename request interpreted only by the ProjectSession module.
     *
     * @param currentName existing Slider Preset name
     * @param newName     raw caller-supplied replacement name
     */
    record Rename(String currentName, String newName) implements SliderPresetEdit {
    }

    /**
     * Immutable deletion request interpreted only by the ProjectSession module.
     *
     * @param name existing Slider Preset name
     */
    record Delete(String name) implements SliderPresetEdit {
    }

    /**
     * Immutable filtered bulk deletion interpreted only by the ProjectSession module.
     *
     * @param names immutable selected names, or null for session validation
     */
    record DeleteAll(List<String> names) implements SliderPresetEdit {
        /** Defensively copies the caller-owned visible identity selection before apply time. */
        DeleteAll {
            names = names == null ? null : ImmutableValues.copyOf(names, "names");
        }
    }

    /**
     * Immutable UUNP request interpreted only by the ProjectSession module.
     *
     * @param name existing Slider Preset name
     * @param uunp requested UUNP flag
     */
    record SetUunp(String name, boolean uunp) implements SliderPresetEdit {
    }

    /**
     * Immutable slider-choice request interpreted only by the ProjectSession module.
     *
     * @param presetName existing Slider Preset name
     * @param choice     requested choice, or null for session validation
     */
    record SetSliderChoice(String presetName, SliderChoiceSnapshot choice) implements SliderPresetEdit {
    }
}
