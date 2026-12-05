---
status: accepted
date: 2026-12-04
supersedes: ADR-0009 only for WorkbenchContext's Project/reset/operation slots, type-sniffed diagnostics arbitration, and ShellPort.projectChanged(update, ownsDiagnostics)
---

# Project replacement generation and declarative diagnostics scope

[ADR-0009](0009-workbench-areas-as-per-area-fxml-modules.md) extracted the four Workbench Areas and the Output drawer
into per-Area FXML modules while keeping Project-replacement tracking and diagnostics arbitration inside
`WorkbenchController` and `ShellPort`. In practice, three seams stayed fragile and leaky:

- **Shell-side reset latches and `"Open Project"` string checks**: `WorkbenchController` kept mutable
  `resetTemplatesOnNextProjectFrame`, `resetMorphsOnNextProjectFrame`, and `activeOperation` fields and matched
  terminal job names against `"Open Project"` in `renderJobFrame` to infer whether a Project frame replaced the
  current Project. Because that string check could not distinguish a committed Open from a stale Open, a stale Open
  cleared NPC Database selections and its return target.
- **Oversized `WorkbenchContext`**: `WorkbenchContext` carried `project` (`WorkbenchProjectFlow.Frame`),
  `resetTemplates`, `resetMorphs`, `resetOutput()`, and `activeOperation`, even though Areas and `OutputDrawer` only
  read the three availability booleans (`projectMutationsBlocked`, `anyJobActive`, `settingsLiveAvailable`).
- **Type-sniffed diagnostics arbitration and an out-of-band `ShellPort` hook**: `DispatchPipeline.ProjectChrome.render`
  handed the raw `WorkbenchFeature.Update<?>` to `WorkbenchController`, which sniffed concrete update classes with
  `instanceof` into a private `DiagnosticsOwner` enum. Meanwhile, `NpcDatabaseArea` bypassed
  `DispatchPipeline.ProjectChrome` through `ShellPort.projectChanged(update, ownsDiagnostics)` because
  `NpcDatabaseFeature.Update` did not report its promoted Project sequence.

## Decision

Move Project-replacement identity onto `WorkbenchProjectFlow.Frame`, narrow `WorkbenchContext` to the three booleans
Areas actually consume, and replace `instanceof` diagnostics arbitration and `ShellPort.projectChanged` with
declarative `WorkbenchFeature.DiagnosticsScope` routed uniformly through `DispatchPipeline.ProjectChrome`.

- **Monotonic `replacementGeneration` on `WorkbenchProjectFlow.Frame`, tracked once in the shell.**
  - Add `long replacementGeneration` to `WorkbenchProjectFlow.Frame`
    (`Frame(long sequence, long replacementGeneration, ProjectSnapshot snapshot, List<ProjectDiagnostic> diagnostics, String title, boolean closed)`),
    enforcing `1 <= replacementGeneration <= sequence`.
  - Initialize `replacementGeneration` to `1` on the initial `newProject()` and advance it *only* on synchronous `NEW`
    (clean `request(NEW)` and confirmed `CONFIRM_NEW` discard in `respond`) and on non-stale, non-cancelled,
    non-failed, non-rejected `OPEN` in `openSubmission`. Keep `replacementGeneration` unchanged on `apply`,
    `promoteNpcs`, `refreshSettings`, `saveSubmission`, `importSubmission`, failed/rejected/cancelled/stale `OPEN`,
    and `markClosed()`.
  - `WorkbenchController` tracks `renderedReplacementGeneration` once (alongside `renderedProjectSequence`), computes
    `replaced = frame.replacementGeneration() != renderedReplacementGeneration` in `render(WorkbenchProjectFlow.Frame)`,
    and passes `replaced` to `TemplatesFeature`, `MorphsFeature`, and `OutputFeature` while keeping all three
    `acceptProjectFrame` signatures unchanged. When `replaced` holds, the shell also clears the NPC Database return
    target (`navigation.clearNpcDatabaseReturn()`), renders `npcDatabaseArea`, and dispatches
    `NpcDatabaseFeature.ClearAllSelections`.
  - Delete `resetTemplatesOnNextProjectFrame`, `resetMorphsOnNextProjectFrame`, the `"Open Project"` string checks in
    `renderJobFrame`, and the mutable `activeOperation` field (keeping `intent` local to `dispatchProject` and
    `apply`).
- **Narrow `WorkbenchContext` to three availability booleans.**
  - Shrink `WorkbenchContext` to
    `public record WorkbenchContext(boolean projectMutationsBlocked, boolean anyJobActive, boolean settingsLiveAvailable)`,
    removing `project`, `resetTemplates`, `resetMorphs`, `resetOutput()`, and `activeOperation`.
  - Preserve existing sourcing in `WorkbenchController.buildContext` and `ModuleTest.Hosted.renderContext`
    (`pipeline.mutationsBlocked()`, `jobs.active() || jobs.shutdownRequested()`, and live Settings availability).
- **Declarative `WorkbenchFeature.DiagnosticsScope` and uniform `ProjectChrome` propagation.**
  - Add `WorkbenchFeature.DiagnosticsScope` (`SHARED`, `OWNER_AREA`, `OWNER_EXCLUSIVE`) with
    `combine(DiagnosticsScope)` returning the stricter scope (`SHARED < OWNER_AREA < OWNER_EXCLUSIVE`), and add
    `default DiagnosticsScope diagnosticsScope()` returning `SHARED` on `WorkbenchFeature.Update<E>`. All contract
    types in `workbench` remain free of Area-package references (`WorkbenchContractDependencyTest` pins this).
  - `TemplatesFeature.Update` and `MorphsFeature.Update` override `diagnosticsScope()` to return `OWNER_AREA`.
  - `NpcDatabaseFeature.Update` carries `OptionalLong projectSequence`, populated *only* when a promotion actually
    published a Project frame (`promoteSelected()` calling `projectFlow.apply(...)` or `promoteVisible()` calling
    `projectFlow.promoteNpcs(...)`) and empty for local browsing intents, confirmations, and empty Add / Add All.
    `NpcDatabaseFeature.Update` overrides `projectSequence()` and declares `OWNER_AREA` for single Add with a
    `projectSequence`, `OWNER_EXCLUSIVE` for bulk Add All with a `projectSequence`, and `SHARED` otherwise.
  - Narrow `DispatchPipeline.ProjectChrome.render` to
    `(long sequence, WorkbenchFeature.DiagnosticsScope diagnosticsScope)` and pass `update.diagnosticsScope()` from
    `DispatchPipeline`.
  - Delete `ShellPort.projectChanged(WorkbenchFeature.Update<?>, boolean)` (from `ShellPort`,
    `WorkbenchController.AreaShell`, `RecordingShellPort`, and `NpcDatabaseArea`) and delete
    `WorkbenchController.DiagnosticsOwner` along with all `instanceof` sniffing.
  - `WorkbenchController` stacks `activeDiagnosticsScope` cleanly in `ProjectChrome.render`
    (`previous = activeDiagnosticsScope`, `activeDiagnosticsScope = previous.combine(diagnosticsScope)`), restoring
    `previous` in `finally`. During Project rendering, `OWNER_EXCLUSIVE` suppresses `diagnosticsText` in the shell
    chrome, and non-`SHARED` scopes pass `List.of()` rather than `frame.diagnostics()` to reconciling
    `TemplatesFeature` and `MorphsFeature`.
- **ADR-0009's core decision remains accepted.** Per-Area FXML modules with `AreaPanes` and `AreaLoader`,
  single-writer controls, `WorkbenchContext` fan-out, and `WorkbenchContractDependencyTest` keeping contract types
  free of Area packages stay unchanged.

## Considered options

- **Per-frame `boolean replaced` or an opaque replacement token instead of `long replacementGeneration`**: Rejected. An
  edge-triggered boolean is easy to drop if frames coalesce or multiple readers observe a frame; an opaque token adds
  allocation and lacks the monotonic `1 <= replacementGeneration <= sequence` invariant that makes `Frame`
  self-validating.
- **Per-feature replacement-generation tracking instead of single shell tracking**: Rejected. Tracking
  `renderedReplacementGeneration` inside `TemplatesFeature`, `MorphsFeature`, and `OutputFeature` would duplicate
  state across three features and widen their `acceptProjectFrame` signatures, whereas single tracking in
  `WorkbenchController` leaves all three signatures unchanged and also drives NPC Database selection and return-target
  cleanup from the same signal.
- **Area-keyed `Optional<WorkbenchNavigation.Area>` instead of `DiagnosticsScope`**: Rejected. An Area key cannot
  distinguish single NPC Database promotion (`OWNER_AREA`, which keeps the Workbench Project diagnostics surface) from
  bulk promotion (`OWNER_EXCLUSIVE`, which suppresses it), and ties feature updates to navigation Areas rather than
  diagnostics ownership semantics.
- **Retaining `WorkbenchProjectFlow.Frame` on `WorkbenchContext`**: Rejected. Features already receive reconciled
  Project state through the shell and `DispatchPipeline`, so keeping `project`, reset flags, and `activeOperation` on
  `WorkbenchContext` exposed unused slots and forced Area test fixtures to synthesize dummy Project frames.

## Consequences

- **JavaFX-free verification covers replacement and diagnostics rules directly.** `WorkbenchProjectFlowTest`,
  `DispatchPipelineTest`, `NpcDatabaseFeatureTest`, and `WorkbenchContextTest` verify `replacementGeneration`
  transitions and invariants, `DiagnosticsScope` propagation and `combine`, `NpcDatabaseFeature.Update`'s
  `projectSequence()`/`diagnosticsScope()` contract, and the 3-boolean `WorkbenchContext` without booting JavaFX.
- **Live `renderContext()` parity in `ModuleTest.Hosted` and `NpcDatabaseAreaTest`.** `ModuleTest.Hosted` records
  `ProjectChrome` renders (`ChromeRender(long sequence, WorkbenchFeature.DiagnosticsScope diagnosticsScope)` via
  `chromeRenders()`) alongside `renderContext()`, giving `NpcDatabaseAreaTest` live `renderContext()` parity on
  NPC Morph Assignment promotions through `DispatchPipeline` without `ShellPort.projectChanged`.
- **Stale Open no longer clears NPC Database selections.** Because `replacementGeneration` advances only on committed
  `NEW` and non-stale, non-cancelled, non-failed, non-rejected `OPEN`, a stale Open leaves NPC Database selections and
  its return target intact.
- **Smaller shell and contract surface.** `ShellPort.projectChanged`, `WorkbenchController.DiagnosticsOwner`,
  `activeOperation`, two reset-latch booleans, three `"Open Project"` string checks, and four unused
  `WorkbenchContext` fields (plus `resetOutput()`) are removed while keeping `WorkbenchContractDependencyTest` green.
