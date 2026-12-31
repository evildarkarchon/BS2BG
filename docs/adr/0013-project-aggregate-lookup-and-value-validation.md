---
status: accepted
date: 2026-12-04
amended: 2026-12-31
supersedes: ADR-0002 only for keeping missing-target lookups and Settings-independent value validation outside Project and for ProjectFileLoader / double Project.from on Open
---

# Project aggregate lookup, value validation parity, and single-pass Open

> Amendment: `NpcMorphAssignmentEdits.addNpcs` and `Project.addNpcMorphAssignments` have now been retired in favor of
> `ProjectSession.promoteNpcs` ([ADR-0006](0006-partial-success-npc-database-promotion.md)), completing the
> edit-surface cleanup deferred in Considered options below. Every other decision in this ADR remains accepted.

[ADR-0002](0002-project-aggregate-internal-seam.md) extracted the package-private immutable `Project` aggregate behind
`ProjectSession` to own Project content, canonical ordering, and referential integrity, while leaving missing-target
lookups, value validation, and `.jbs2bg` loading outside `Project`. In practice, that split left four recurring gaps
across the `project` package:

- **~15 redundant missing-target pre-scans in `DefaultProjectSession`**: because `Project` threw
  `IllegalArgumentException` on absent edit targets, `DefaultProjectSession` pre-scanned `Project` before almost every
  edit to emit `*_NOT_FOUND` diagnostics, and then `Project` scanned again to perform the mutation.
- **Split value-validation rules and the `addNpcs` bypass**: Slider Preset names, Custom Morph Target names, slider
  choices, and NPC Morph Assignment fields were validated separately across `DefaultProjectSession`,
  `ProjectJacksonAdapter`, and `BodySlidePresetFileParser`. `NpcMorphAssignmentEdits.addNpcs` bypassed NPC field
  validation altogether, and `.jbs2bg` Open stayed permissive on NPC Morph Assignment fields and emitted a different
  code for blank slider-choice names.
- **Duplicate Form ID and display-name logic across `data` and `project`**: `project/NpcFormIds.java` duplicated
  load-order-independent Form ID normalization already implemented privately inside `com.asdasfa.jbs2bg.data.NPC`.
- **Pass-through loader wrapper and double `Project.from(ProjectSnapshot)` on Open**: `ProjectFileLoader` only emitted
  `"Inspecting Project"` before delegating to `ProjectJacksonAdapter.read`, which validated through `Project.from`,
  discarded the `Project` to return a `ProjectSnapshot`, and left `DefaultProjectSession.open` calling `Project.from`
  a second time.

## Decision

Move missing-target lookups and Settings-independent value validation into `Project`, centralize pure value rules in
`ProjectValueRules` and `com.asdasfa.jbs2bg.data.NPC`, enforce universal value parity across edits, `.jbs2bg` Open,
and `Project.from(ProjectSnapshot)`, and retire `ProjectFileLoader` for single-pass Open while keeping `Settings`
outside `Project`.

- **`Project` owns missing-target `*_NOT_FOUND` diagnostics and Settings-independent value validation.**
  - `Project` returns rejected `Project.Result` values carrying `SLIDER_PRESET_NOT_FOUND`,
    `CUSTOM_MORPH_TARGET_NOT_FOUND`, or `NPC_MORPH_ASSIGNMENT_NOT_FOUND` whenever an edit targets an absent or `null`
    Slider Preset name, Custom Morph Target name, or `NpcMorphAssignmentIdentity` (including nullable targets carried
    by `ReferrerKey`), instead of throwing `IllegalArgumentException`.
  - `Project` validates Settings-independent values for Slider Preset create/duplicate/rename/update, Custom Morph Target
    create, slider choices, and NPC Morph Assignment create/add/addNpcs/promoteNpcs, preserving existing diagnostic
    precedence (such as missing target before null replacement/choice, target-add duplicate before missing Slider
    Preset, and case-insensitive batch deduplication on `removeSliderPresets` / `removeCustomMorphTargets`).
  - `DefaultProjectSession` drops its ~15 missing-target pre-scans and duplicated validation helpers and delegates
    directly to `Project`.
  - `Project.from(ProjectSnapshot)` enforces all universal value invariants (throwing `IllegalArgumentException` on
    violation) alongside uniqueness and referential integrity so no caller can construct an invalid `Project`.
- **`Settings.Snapshot` and `SliderChoiceDefaults` stay outside `Project`.**
  - Preserving ADR-0002's separation between Project integrity and slider configuration, `Project` holds no `Settings`
    dependency.
  - For the three Settings-dependent Slider Preset edits (`update`, `setUunp`, and `setSliderChoice`), `Project`
    locates and validates the target once and invokes a narrow choice-projection callback supplied by
    `DefaultProjectSession`, which applies `SliderChoiceDefaults` with the pinned `Settings.Snapshot`.
    `replaceSliderPreset` stays available for `refreshSettings()` and `upsertSliderPreset()`.
- **Single-source `ProjectValueRules` and `NPC` static helpers.**
  - Pure value validation and normalization live in one package-private `ProjectValueRules` helper in
    `com.asdasfa.jbs2bg.project`, shared by `Project`, `ProjectJacksonAdapter`, and `BodySlidePresetFileParser`. Each
    boundary keeps its native diagnostic locations (edit-request locations in `Project`, JSON pointers in
    `ProjectJacksonAdapter`, and XPath locations/XML codes in `BodySlidePresetFileParser`).
  - Load-order-independent Form ID normalization (`normalizeFormId`) and blank display-name fallback
    (`"Unnamed (" + editorId + ")"`) live as public static helpers on `com.asdasfa.jbs2bg.data.NPC` (reused by
    `NPC(String)`). `com.asdasfa.jbs2bg.project.NpcFormIds` is retired, preserving the one-way `project -> data`
    dependency with zero `project` imports in `com.asdasfa.jbs2bg.data`.
- **Universal value parity across edits, `.jbs2bg` Open, and `Project.from(ProjectSnapshot)`.**
  - **Slider Preset names**: trimmed, non-empty (`SLIDER_PRESET_NAME_REQUIRED`), and dot-free
    (`SLIDER_PRESET_NAME_CONTAINS_DOT`); imported names normalize dots to spaces before trimming.
  - **Custom Morph Target names**: trimmed and non-empty (`CUSTOM_MORPH_TARGET_NAME_REQUIRED`).
  - **Slider choices**: non-blank name (`SLIDER_CHOICE_NAME_REQUIRED`, now aligned on `.jbs2bg` Open), percentages in
    `0..100` with `pctMin <= pctMax` (`SLIDER_CHOICE_PERCENTAGE_INVALID`, preserving `/pctMin` vs `/pctMax` pointers
    on Open), and case-insensitive uniqueness (`SLIDER_CHOICE_NAME_DUPLICATE`).
  - **NPC Morph Assignment fields**: required non-blank `Mod`/`pluginName`, `EditorId`/`editorId`, `Race`/`race`, and
    raw `FormId` (`NPC_MORPH_ASSIGNMENT_REQUIRED`); `Mod`/`pluginName` forbids `|`, `=`, and ISO control characters
    (`NPC_MORPH_ASSIGNMENT_PLUGIN_INVALID`); raw trimmed `FormId` must match `[0-9A-Fa-f]{1,8}` *before* load-order
    prefix normalization (`NPC_MORPH_ASSIGNMENT_FORM_ID_INVALID`); `Mod`, `EditorId`, and `Race` are trimmed. Authoring
    and edits apply the blank display-name fallback, while `.jbs2bg` Open preserves persisted `displayName` verbatim
    and reports field violations at `/MorphedNPCs/<name>/Mod`, `/EditorId`, `/Race`, or `/FormId`.
  - **Closing the `addNpcs` validation bypass**: `Project.addNpcMorphAssignments` validates and normalizes every source
    row's NPC fields first (rejecting malformed rows and ensuring trimmed identity comparison) before skipping
    already-existing identities and resolving Slider Presets on newly added rows.
- **Single-pass Open and retirement of `ProjectFileLoader`.**
  - Delete `ProjectFileLoader`. Move the initial `"Inspecting Project"` progress report and cancellation check to the
    entry of `ProjectJacksonAdapter.read` (before `Files.size`), preserving the exact four-phase Open sequence
    (`Inspecting Project`, `Reading Project`, `Parsing Project`, `Validating Project`).
  - `ProjectJacksonAdapter.read` returns the already-validated `Project` directly on `ProjectJacksonAdapter.Candidate`
    (retaining a `snapshot()` convenience accessor), so `DefaultProjectSession.open` calls `ProjectJacksonAdapter.read`
    directly and adopts `candidate.project()` without a second `Project.from` pass.
  - Save remains on `ProjectFileWriter` and `ProjectJacksonAdapter.write(ProjectSnapshot)`.
- **ADR-0002's core decision remains accepted.** The package-private immutable `Project` aggregate behind
  `ProjectSession`, canonical case-insensitive order, instance-identity no-op detection, referential integrity, and
  separation from lifecycle state and Settings stay unchanged.

## Considered options

- **Passing `Settings.Snapshot` directly into `Project`**: Rejected. Letting `Project` depend on `Settings.Snapshot`
  and `SliderChoiceDefaults` would couple Project integrity to Settings Profile defaults and endpoint resolution just
  for three Slider Preset edits, reversing ADR-0002's clean boundary. A narrow choice-projection callback supplied by
  `DefaultProjectSession` eliminates the pre-scans while keeping `Project` free of `Settings`.
- **Retiring `NpcMorphAssignmentEdits.addNpcs` now vs. fixing it ahead of Candidate 7**: Rejected retiring it now.
  `NpcMorphAssignmentEdits.addNpcs` remains part of the public `ProjectSession` edit API ahead of Candidate 7's
  edit-surface work; fixing its validation bypass inside `Project` immediately closes the invariant hole without
  bundling an unrelated public API removal into this change.
- **Keeping `.jbs2bg` Open permissive on NPC Morph Assignment fields**: Rejected. Permitting blank
  `Mod`/`EditorId`/`Race`/`FormId`, plugin delimiters or control characters, or non-hex Form ID prefixes (such as an
  8-character value whose invalid prefix would be stripped by normalization) on Open would let persisted files bypass
  universal Project invariants and force `Project.from(ProjectSnapshot)` to either weaken its guarantees or fail with
  an unlocated `IllegalArgumentException` instead of structured JSON pointer diagnostics.

## Consequences

- **One source of truth for value rules without reverse dependencies.** `ProjectValueRules` unifies validation across
  `Project`, `ProjectJacksonAdapter`, and `BodySlidePresetFileParser`, while `NPC.normalizeFormId` and the display-name
  fallback stay in `com.asdasfa.jbs2bg.data`, keeping `data` free of `project` imports.
- **Smaller session and single-pass Open.** Eliminating ~15 missing-target pre-scans, duplicated validation helpers,
  `ProjectFileLoader`, `NpcFormIds`, and the duplicate `Project.from` pass deepens `Project` and trims
  `DefaultProjectSession` while preserving Open's four-phase progress contract and `ProjectFileWriter`'s Save path.
- **Stricter `.jbs2bg` Open and `addNpcs` enforcement.** Malformed NPC fields in `.jbs2bg` files or `addNpcs` batches
  are now rejected with structured `NPC_MORPH_ASSIGNMENT_*` diagnostics, blank slider-choice names on Open emit
  `SLIDER_CHOICE_NAME_REQUIRED` consistently with edits, and valid persisted `displayName` values round-trip verbatim.
- **Aligned policy and aggregate tests.** `ProjectTest` covers `*_NOT_FOUND` `Project.Result` diagnostics,
  `Project.from` value invariants, and `addNpcs` validation, and `JacksonDependencyPolicyTest` verifies direct
  `ProjectJacksonAdapter.read` usage in `DefaultProjectSession` and the absence of `ProjectFileLoader`.
