---
status: accepted
date: 2026-12-31
supersedes: ADR-0001 only for open ProjectEdit extensibility / EDIT_UNSUPPORTED
---

# Seal ProjectOutcome and ProjectEdit, modernize Project edits to Java 25 records, retire ProjectSessions, and localize save-omission

[ADR-0001](0001-deepen-project-state-behind-project-session.md) established the JavaFX-independent `ProjectSession`
seam on Java 8 with an open `ProjectOutcome` hierarchy, an open `ProjectEdit` marker interface, a separate
`ProjectSessions` factory class, and a `ProjectDiagnosticCodes.EDIT_UNSUPPORTED` fallback for unknown edit types. Even
after adopting Java 25 ([ADR-0003](0003-java-25-baseline-for-the-packaged-application.md)), extracting the package-private
`Project` aggregate ([ADR-0002](0002-project-aggregate-internal-seam.md)), and moving missing-target lookups and
Settings-independent value validation into `Project` ([ADR-0013](0013-project-aggregate-lookup-and-value-validation.md)),
four pre-Java-25 gaps remained across the `project` seam and its Workbench callers:

- **Unsealed `ProjectOutcome` with 12 unchecked `instanceof` sites**: `ProjectOutcome` was an unsealed `abstract class`
  with five `public final` subtypes (`ChangedOutcome`, `UnchangedOutcome`, `RejectedOutcome`, `FailedOutcome`,
  `CancelledOutcome`). Twelve `instanceof` checks spanned `DefaultProjectSession`, `WorkbenchProjectFlow`,
  `TemplatesFeature`, `MorphsFeature`, and `NpcDatabaseFeature` with inconsistent fallbacks — including a private
  `ImportOutcomeKind` mirror enum in `DefaultProjectSession` and `NpcDatabaseFeature.promotionEntry` silently collapsing
  `CancelledOutcome` into `PromotionStatus.UNCHANGED`.
- **Unsealed `ProjectEdit` and verbose Java 8 edit DTOs**: 24 live edit payload classes across `SliderPresetEdits`,
  `CustomMorphTargetEdits`, and `NpcMorphAssignmentEdits` still carried manual fields, constructors, and getters behind
  an open `ProjectEdit` interface, forcing a 3-way `NO_PROJECT` `instanceof` guard, an unverified 24-arm `if/instanceof`
  ladder in `DefaultProjectSession.apply`, and an `EDIT_UNSUPPORTED` fallback exercised only by a test-only anonymous
  `ProjectEdit`.
- **One-line `ProjectSessions` pass-through**: `ProjectSessions` exposed only `create(Supplier<Settings.Snapshot>)`
  forwarding directly to `new DefaultProjectSession(currentSettings)`.
- **Duplicated synthesized-default save-omission predicate**: the 4-part check
  `choice.isMissingDefault() && choice.isEnabled() && choice.getPercentageMinimum() == 100 && choice.getPercentageMaximum() == 100`
  was duplicated between `ProjectJacksonAdapter.isOmittedMissingDefault` (`project`) and `TemplatesFeature.choiceFrame`
  (`workbench.templates`).

## Decision

Modernize the `com.asdasfa.jbs2bg.project` seam for Java 25 with compiler-checked sealed hierarchies for both outcomes
and edits, record-backed edit payloads with per-family dispatch, `ProjectSession.create`, and a single save-omission
query on `SliderChoiceSnapshot`.

- **Seal `ProjectOutcome` and switch exhaustively across callers, surfacing `PromotionStatus.CANCELLED`.**
  - Declare `public sealed abstract class ProjectOutcome permits ChangedOutcome, UnchangedOutcome, RejectedOutcome, FailedOutcome, CancelledOutcome`, keeping all five `public final` subtypes, their public constructors, and the minimal
    `getSnapshot()` / `getDiagnostics()` surface with no convenience acceptance predicates.
  - Convert all 12 production `instanceof` sites across `DefaultProjectSession`, `WorkbenchProjectFlow`,
    `TemplatesFeature`, `MorphsFeature`, and `NpcDatabaseFeature` to exhaustive Java 25 `switch` expressions/statements
    and delete `DefaultProjectSession.ImportOutcomeKind` and `importOutcomeKind`.
  - Add `PromotionStatus.CANCELLED` and `PromotionReport.cancelledCount()` to `NpcDatabaseFeature` (keeping
    `rejectedCount()` strictly `REJECTED || FAILED`), and report cancelled promotions truthfully in `NpcDatabaseArea`
    with `Disposition.CANCELLED`, severity precedence `FAILURE` > `WARNING` > `INFORMATION` > `VALIDATION` > `SUCCESS`,
    single-row `"Adding <name> was cancelled."`, and bulk `"; N cancelled."` appended only when `cancelledCount() > 0`.
- **Publicly seal `ProjectEdit`, convert edit payloads to Java 25 records, split `apply` by family, and retire `EDIT_UNSUPPORTED`.**
  - Declare `public sealed interface ProjectEdit permits SliderPresetEdits.SliderPresetEdit, CustomMorphTargetEdits.CustomMorphTargetEdit, NpcMorphAssignmentEdits.NpcMorphAssignmentEdit`.
    In BS2BG's non-modular classpath compilation under `javac --release 25 -Xlint:all -Werror`
    ([ADR-0003](0003-java-25-baseline-for-the-packaged-application.md)), permitting same-package package-private sealed
    family sub-interfaces compiles cleanly with zero warnings while keeping edit implementations internal.
  - Keep all 25 public static `*Edits` factory methods unchanged, seal each package-private family interface
    (`SliderPresetEdit`, `CustomMorphTargetEdit`, `NpcMorphAssignmentEdit`), and rewrite all 24 live edit classes as
    package-private Java 25 `record`s.
  - Preserve compact-constructor defensive-copy semantics on all 7 list-bearing records (`SliderPresetEdits.DeleteAll`,
    `CustomMorphTargetEdits.Create`, `CustomMorphTargetEdits.AddSliderPresets`, `CustomMorphTargetEdits.DeleteAll`,
    `NpcMorphAssignmentEdits.AddSliderPresets`, `NpcMorphAssignmentEdits.RemoveNpcs`, and
    `NpcMorphAssignmentEdits.FillEmpty`): preserve `null` lists for structured session-side rejection, defensively copy
    non-null lists via `ImmutableValues.copyOf`, and reject `null` elements with `NullPointerException`. Scalar fields
    remain unvalidated on construction so `ProjectSession` and `Project` stay the sole validation authority.
  - Replace `DefaultProjectSession.apply`'s 3-way `NO_PROJECT` guard, 24-arm `if/instanceof` ladder, and
    `EDIT_UNSUPPORTED` fallback with one `NO_PROJECT` check and a two-level exhaustive switch dispatching to
    `applySliderPreset`, `applyCustomMorphTarget`, and `applyNpcMorphAssignment` (completing the per-family dispatch
    deferred in [ADR-0002](0002-project-aggregate-internal-seam.md)).
  - Delete `ProjectDiagnosticCodes.EDIT_UNSUPPORTED` and update `ProjectSession.apply(ProjectEdit)` Javadoc to describe
    the closed sealed `ProjectEdit` hierarchy.
- **Retire `ProjectSessions` onto `ProjectSession.create`.**
  - Add `static ProjectSession create(Supplier<Settings.Snapshot> currentSettings)` directly to `ProjectSession`,
    returning `new DefaultProjectSession(currentSettings)` while preserving `ProjectSessions.create`'s read-only
    Settings view contract.
  - Delete `ProjectSessions` and migrate `Main` and all test callers to `ProjectSession.create`.
  - Update `ProjectSessionTest.projectSessionContractIsExactAndJavaFxFree` to pin `ProjectSession.create(Supplier)` while
    continuing to exclude JavaFX and mutable `com.asdasfa.jbs2bg.data` types (permitting only `Settings.Snapshot`).
- **Localize synthesized-default save-omission on `SliderChoiceSnapshot`.**
  - Keep `SliderChoiceSnapshot` as a `public final class` with its existing JavaBean getters and `with*` methods, and add
    `public boolean isOmittedFromProjectFile()` returning
    `missingDefault && enabled && percentageMinimum == 100 && percentageMaximum == 100`.
  - Delegate `ProjectJacksonAdapter` (deleting its private `isOmittedMissingDefault` helper) and
    `TemplatesFeature.choiceFrame` to `choice.isOmittedFromProjectFile()`.
  - Keep `SliderChoiceDefaults.rebuildForMode` checking `choice.isMissingDefault()` unchanged, because switching a
    Slider Preset's Settings Profile intentionally discards every synthesized default even when edited.
- **Core ADR-0001, ADR-0002, and ADR-0013 decisions remain accepted.** This ADR supersedes
  [ADR-0001](0001-deepen-project-state-behind-project-session.md) only for open `ProjectEdit` extensibility and
  `EDIT_UNSUPPORTED`; immutable snapshots, `ProjectSession` lifecycle ownership, `.jbs2bg` semantic compatibility,
  partial-success NPC Database promotion ([ADR-0006](0006-partial-success-npc-database-promotion.md)), and the internal
  `Project` aggregate remain unchanged.

## Considered options

- **Adding convenience predicates (`isAccepted()` / `isCommitted()`) onto `ProjectOutcome`**: Rejected. Convenience
  booleans group distinct outcomes behind a single predicate so a new outcome subtype could slip past callers without a
  compile error. Keeping `ProjectOutcome` sealed with only `getSnapshot()` and `getDiagnostics()` forces an explicit
  decision at every switch site.
- **Exposing the 24 edit records as `public` types or retiring the `*Edits` factories**: Rejected. Keeping the sealed
  family sub-interfaces and 24 edit records package-private preserves the existing `public static ProjectEdit` factory
  seam, avoids churning callers outside `project/`, and keeps edit payload representation an internal choice.
- **Converting `ProjectOutcome` subtypes or `*Snapshot` value classes into Java records**: Rejected. Their public
  `get*()` / `is*()` accessors are used across serialization, presentation, and tests, and changing accessor conventions
  across snapshots and outcomes is unnecessary for exhaustive switching or localized save-omission.
- **Keeping `ProjectEdit` open and retaining `EDIT_UNSUPPORTED`**: Rejected. Because `DefaultProjectSession` and the
  `Project` aggregate are package-private, no caller outside `project/` could ever define a supported `ProjectEdit`;
  openness only defeated compiler exhaustiveness and preserved a dead runtime rejection code.

## Consequences

- **Compiler-enforced exhaustiveness for outcomes and edits.** Any future `ProjectOutcome` subtype or `ProjectEdit`
  family/record triggers a compile error at every incomplete switch under `javac --release 25 -Xlint:all -Werror`,
  preventing silent fallback regressions such as `CancelledOutcome` collapsing into `UNCHANGED`.
- **Truthful NPC Database cancellation reporting.** Single and bulk NPC Database promotions distinguish
  `PromotionStatus.CANCELLED` and publish `Disposition.CANCELLED` with deterministic severity precedence while keeping
  zero-cancelled bulk summaries verbatim.
- **Smaller `project` seam with preserved persistence and toolchain guards.** Retiring `ProjectSessions`,
  `EDIT_UNSUPPORTED`, `ImportOutcomeKind`, and manual edit DTO boilerplate leaves `ProjectSession.create` as the sole
  factory and `SliderChoiceSnapshot.isOmittedFromProjectFile()` as the single persistence-omission rule, with unchanged
  `.jbs2bg` bytes and `Java25ToolchainGuardTest` continuing to enforce that `WorkbenchProjectFlow` owns the only
  presentation write route to `ProjectSession`.
- **Structural and boundary regression coverage.** `ProjectSessionTest` verifies sealed hierarchies (`isSealed()` /
  `getPermittedSubclasses()`), `NO_PROJECT` rejections across all three edit families, list-bearing record defensive
  copying, and `ProjectSession.create(Supplier)`; `SliderChoiceSnapshotTest` covers all five
  `isOmittedFromProjectFile()` boundaries; and `NpcDatabasePromotionTest` / `NpcDatabaseAreaTest` cover cancelled
  promotion handling.
