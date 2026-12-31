package com.asdasfa.jbs2bg.project;

import java.util.List;

/**
 * Creates explicit immutable edit requests for the Project's NPC Morph
 * Assignments. Validation and source copying are performed atomically by
 * {@link ProjectSession#apply(ProjectEdit)}.
 */
public final class NpcMorphAssignmentEdits {
    private NpcMorphAssignmentEdits() {
    }

    /**
     * Requests manual NPC Morph Assignment authoring from Workbench field values.
     * ProjectSession validates the fields and normalizes the persisted Form ID.
     *
     * @param displayName optional display name; blank uses the editor ID fallback
     * @param pluginName  source plugin or mod name
     * @param editorId    NPC editor ID
     * @param race        NPC race
     * @param formId      hexadecimal Form ID, with an optional load-order prefix
     * @return an immutable authoring request
     */
    public static ProjectEdit create(String displayName, String pluginName, String editorId, String race,
                                     String formId) {
        return new Create(displayName, pluginName, editorId, race, formId);
    }

    /**
     * Requests promotion of copied NPC source values into the active Project.
     * Any supplied Slider Preset names are explicit caller-owned choices that the
     * session resolves and validates.
     *
     * @param source immutable source values to copy into an NPC Morph Assignment
     * @return an immutable NPC-add request
     */
    public static ProjectEdit addNpc(NpcMorphAssignmentSnapshot source) {
        return new AddNpc(source);
    }

    /**
     * Requests assignment of one existing Slider Preset to an NPC Morph Assignment.
     *
     * @param identity         existing NPC Morph Assignment identity
     * @param sliderPresetName existing Slider Preset name
     * @return an immutable assignment-add request
     */
    public static ProjectEdit addSliderPreset(NpcMorphAssignmentIdentity identity, String sliderPresetName) {
        return new AddSliderPreset(identity, sliderPresetName);
    }

    /**
     * Requests atomic assignment of several existing Slider Presets to one NPC
     * Morph Assignment. Duplicate requested or existing relationships are no-ops.
     *
     * @param identity          existing NPC Morph Assignment identity
     * @param sliderPresetNames caller-selected Slider Preset names
     * @return an immutable assignment-batch request
     */
    public static ProjectEdit addSliderPresets(NpcMorphAssignmentIdentity identity, List<String> sliderPresetNames) {
        return new AddSliderPresets(identity, sliderPresetNames);
    }

    /**
     * Requests removal of one Slider Preset relationship from an NPC Morph Assignment.
     *
     * @param identity         existing NPC Morph Assignment identity
     * @param sliderPresetName assigned Slider Preset name
     * @return an immutable assignment-remove request
     */
    public static ProjectEdit removeSliderPreset(NpcMorphAssignmentIdentity identity, String sliderPresetName) {
        return new RemoveSliderPreset(identity, sliderPresetName);
    }

    /**
     * Requests removal of every Slider Preset relationship from one NPC Morph Assignment.
     *
     * @param identity existing NPC Morph Assignment identity
     * @return an immutable assignment-clear request
     */
    public static ProjectEdit clearSliderPresets(NpcMorphAssignmentIdentity identity) {
        return new ClearSliderPresets(identity);
    }

    /**
     * Requests removal of one NPC Morph Assignment by logical identity.
     *
     * @param identity existing NPC Morph Assignment identity
     * @return an immutable NPC-remove request
     */
    public static ProjectEdit removeNpc(NpcMorphAssignmentIdentity identity) {
        return new RemoveNpc(identity);
    }

    /**
     * Requests one atomic filtered removal of the supplied NPC identities.
     *
     * @param identities caller-selected identities to remove
     * @return an immutable filtered NPC-remove request
     */
    public static ProjectEdit removeNpcs(List<NpcMorphAssignmentIdentity> identities) {
        return new RemoveNpcs(identities);
    }

    /**
     * Requests one atomic fill of currently empty NPC Morph Assignments using
     * explicit choices already made by the caller.
     *
     * @param choices caller-owned identity/preset decisions
     * @return an immutable fill-empty request
     */
    public static ProjectEdit fillEmpty(List<NpcSliderPresetChoice> choices) {
        return new FillEmpty(choices);
    }

    /**
     * Identifies the closed family of NPC Morph Assignment requests.
     */
    sealed interface NpcMorphAssignmentEdit extends ProjectEdit
            permits Create, AddNpc, AddSliderPreset, AddSliderPresets, RemoveSliderPreset, ClearSliderPresets,
            RemoveNpc, RemoveNpcs, FillEmpty {
    }

    /**
     * Immutable raw Workbench values interpreted only by ProjectSession.
     *
     * @param displayName raw display name, or null when omitted
     * @param pluginName  raw plugin name, or null when omitted
     * @param editorId    raw editor ID, or null when omitted
     * @param race        raw race, or null when omitted
     * @param formId      raw Form ID, or null when omitted
     */
    record Create(String displayName, String pluginName, String editorId, String race,
                  String formId) implements NpcMorphAssignmentEdit {
    }

    /**
     * Immutable NPC-add request interpreted only by the ProjectSession module.
     *
     * @param source immutable source values, or null for session validation
     */
    record AddNpc(NpcMorphAssignmentSnapshot source) implements NpcMorphAssignmentEdit {
    }

    /**
     * Immutable assignment-add request interpreted only by ProjectSession.
     *
     * @param identity         requested NPC identity, or null when omitted
     * @param sliderPresetName requested Slider Preset name
     */
    record AddSliderPreset(NpcMorphAssignmentIdentity identity,
                           String sliderPresetName) implements NpcMorphAssignmentEdit {
    }

    /**
     * Immutable assignment-batch request interpreted only by ProjectSession.
     *
     * @param identity          requested NPC identity, or null when omitted
     * @param sliderPresetNames immutable selected Slider Preset names, or null for session validation
     */
    record AddSliderPresets(NpcMorphAssignmentIdentity identity,
                            List<String> sliderPresetNames) implements NpcMorphAssignmentEdit {
        /** Defensively copies the selected relationship set before apply time. */
        AddSliderPresets {
            sliderPresetNames = sliderPresetNames == null ? null
                    : ImmutableValues.copyOf(sliderPresetNames, "sliderPresetNames");
        }
    }

    /**
     * Immutable assignment-remove request interpreted only by ProjectSession.
     *
     * @param identity         requested NPC identity, or null when omitted
     * @param sliderPresetName assigned Slider Preset name
     */
    record RemoveSliderPreset(NpcMorphAssignmentIdentity identity,
                              String sliderPresetName) implements NpcMorphAssignmentEdit {
    }

    /**
     * Immutable assignment-clear request interpreted only by ProjectSession.
     *
     * @param identity requested NPC identity, or null when omitted
     */
    record ClearSliderPresets(NpcMorphAssignmentIdentity identity) implements NpcMorphAssignmentEdit {
    }

    /**
     * Immutable single-NPC removal request interpreted only by ProjectSession.
     *
     * @param identity requested NPC identity, or null when omitted
     */
    record RemoveNpc(NpcMorphAssignmentIdentity identity) implements NpcMorphAssignmentEdit {
    }

    /**
     * Immutable filtered NPC removal request interpreted only by ProjectSession.
     *
     * @param identities immutable selected identities, or null for session validation
     */
    record RemoveNpcs(List<NpcMorphAssignmentIdentity> identities) implements NpcMorphAssignmentEdit {
        /** Defensively copies the caller-owned filtered identity selection before apply time. */
        RemoveNpcs {
            identities = identities == null ? null : ImmutableValues.copyOf(identities, "identities");
        }
    }

    /**
     * Immutable fill-empty request interpreted only by ProjectSession.
     *
     * @param choices immutable explicit decisions, or null for session validation
     */
    record FillEmpty(List<NpcSliderPresetChoice> choices) implements NpcMorphAssignmentEdit {
        /** Defensively copies explicit caller decisions before apply time. */
        FillEmpty {
            choices = choices == null ? null : ImmutableValues.copyOf(choices, "choices");
        }
    }
}
