---
status: accepted
date: 2026-12-04
supersedes: ADR-0009 only for keeping window-close and shutdown coordination in the shell and for SettingsShellPort
---

# Workbench close coordination and the multi-observer SettingsJobRunner seam

[ADR-0009](0009-workbench-areas-as-per-area-fxml-modules.md) extracted the four Workbench Areas and the Output drawer
into per-Area FXML modules while leaving window-close and shutdown coordination in `WorkbenchController` and adding
`SettingsShellPort` for Settings job submission. In practice, that left significant shallow plumbing and cross-module
re-entrancy in the shell:

- **Six mutable close-and-shutdown fields in `WorkbenchController`** (`finalClose`, `closeAfterActiveJob`,
  `settingsCloseContinuation`, `pendingCloseSaveTarget`, `settingsRefreshDeferred`, and `activeOperation` inspected for
  `CLOSE`) coupled active-job shutdown gating, dirty-Settings confirmation, deferred Settings refresh, focus recovery,
  and `finalClose` idempotence directly to the JavaFX controller.
- **A five-module re-entrant loop on dirty-Settings Save-on-Close** (`WorkbenchController` -> `SettingsArea` ->
  `SettingsFeature` -> `SettingsShellPort` -> `WorkbenchController` -> `SettingsJobRunner` -> `SettingsArea` ->
  `WorkbenchController`), bridged by the `pendingCloseSaveTarget` side-channel so an inline or asynchronous Settings
  Save could correlate back to the waiting close.
- **Fragile string matching on `"Save Settings"`** (`SettingsJobRunner.SAVE_OPERATION`) in `WorkbenchController` to
  detect a failed or cancelled close-save and restore semantic focus after terminal job rendering.
- **Two single-adapter seams** that added indirection without variation: `SettingsShellPort` (implemented only by
  `WorkbenchController.AreaShell`) and `SettingsJobRunner.Listener` (a single-listener constructor callback wired only
  to `WorkbenchController`).
- **`workbench.settings` leakage into shared test scaffolding**: `RecordingShellPort` had to implement
  `SettingsShellPort` and `ShellPort.settingsPublished(boolean)`, pulling `workbench.settings` types into the shared
  Area test adapter.
- **Heavy JavaFX test coupling**: roughly 600 lines of `WorkbenchControllerTest` had to boot JavaFX to verify close,
  shutdown, retry recapture, inline-completion, and focus-recovery state transitions because no JavaFX-free seam
  existed for close coordination.

## Decision

Deepen window-close, shutdown, and Settings persistence coordination behind two JavaFX-free modules:
`WorkbenchCloseCoordinator` and a multi-observer `SettingsJobRunner`.

- **`WorkbenchCloseCoordinator` beside `WorkbenchProjectFlow`.** Add a JavaFX-free `WorkbenchCloseCoordinator`
  (`com.asdasfa.jbs2bg.workbench`, implementing `AutoCloseable`) behind a four-method interface (`requestClose()`,
  `onJobFrame(JobCoordinator.Frame)`, `isFinalClose()`, `close()`) and one narrow `WorkbenchCloseCoordinator.Host`
  port at the JavaFX/shell seam (`currentFocus`, `requestFocus`, `confirmDirtySettings`, `publishActivity`,
  `refreshSettings`, `dispatchProjectClose`, `closeWindow`). Two real adapters satisfy `Host`:
  `WorkbenchController.CloseHost` in production and a scripted test host in `WorkbenchCloseCoordinatorTest`.
- **All six close-and-shutdown state machines move behind the seam.** `WorkbenchCloseCoordinator` drives
  `WorkbenchProjectFlow`, `projectFlow.jobs()`, `SettingsFeature`, and `SettingsJobRunner` directly and owns:
  1. **Active-job shutdown wait and resume**: arms `closeAfterActiveJob`, calls `jobs.requestShutdown()`, and on
     `shutdownReady()` calls `jobs.resumeAfterShutdown()`, flushes any deferred Settings refresh, and re-enters close.
  2. **Dirty-Settings gate, token-keyed continuation, and retry recapture**: captures semantic focus before prompting,
     dispatches `SettingsFeature.Save` directly, arms `CloseContinuation` *before* submitting to `SettingsJobRunner`
     (handling inline executors cleanly without `pendingCloseSaveTarget`), migrates the token on retry recapture, and
     disarms the continuation immediately if job admission is refused.
  3. **Deferred Settings refresh during shutdown**: classifies pair vs. preference-only publications and records
     `DeferredRefresh` (`NONE`, `PREFERENCE`, `PAIR`, where `PAIR` dominates) while `shutdownRequested()` holds,
     flushing it once shutdown resumes.
  4. **Settings-derived Project refresh before host refresh**: when a Standard and UUNP Settings pair publishes,
     `WorkbenchCloseCoordinator` calls `projectFlow.refreshSettings()` ([ADR-0005](0005-project-settings-derived-refresh.md))
     immediately before `host.refreshSettings(true)`, so Project choice re-derivation runs identically in production
     and JavaFX-free tests and `WorkbenchController` does not refresh the Project twice.
  5. **Post-terminal focus recovery keyed by `AttemptId`**: records `(AttemptId, FocusTarget)` from a failed or
     cancelled close-save `Settlement` and restores focus once in `onJobFrame` when that exact `AttemptId` settles,
     eliminating `"Save Settings"` string matching (`SettingsJobRunner.SAVE_OPERATION` narrows to package-private).
  6. **Synchronous and asynchronous `finalClose` idempotence and abort recovery**: calls `host.closeWindow()` at most
     once across synchronous close, inline Save completion, and asynchronous Project Save completion, and resumes
     shutdown plus deferred Settings refresh if Project close aborts without closing.
- **Multi-observer `SettingsJobRunner` underneath both `SettingsArea` and `WorkbenchCloseCoordinator`.** Replace the
  single `Listener` constructor parameter with `Subscription observe(Observer)`, where `Observer` receives
  `completed(Settlement)` and `default recaptured(SettingsFeature.Effect previous, SettingsFeature.Effect replacement)`,
  and `Settlement(JobCoordinator.AttemptId, JobCoordinator.Lifecycle, SettingsFeature.Effect, SettingsFeature.Update)`
  carries the immutable terminal outcome. `SettingsJobRunner` settles `SettingsFeature`, notifies observers in
  registration order, and *then* chains any follow-up Reload effect internally (`update.effect().ifPresent(this::submit)`),
  preserving chronological event order even under inline executors.
- **Delete `SettingsShellPort` and `ShellPort.settingsPublished(boolean)`.** `SettingsArea` injects plain `ShellPort`
  and the shared `SettingsJobRunner`, subscribes on initialization to render settled Settings frames, submits worker
  effects directly, and detaches its subscription on `WINDOW_HIDDEN`. In parallel, `SettingsFeature.dismissNotice()`
  resets `outcome` to `OutcomeKind.NONE` before publishing so `SettingsArea.publishOutcome()` handles only synchronous
  status notifications and drops unreachable worker-outcome branches.
- **Interface ordering constraints.** All calls execute on the serialized presentation/publication lane.
  `SettingsArea` must subscribe to `SettingsJobRunner` *before* `WorkbenchCloseCoordinator` is constructed so the Area
  paints settled Settings frames before close continuations open Project-close modals. `WorkbenchController` must call
  `closeCoordinator.onJobFrame(frame)` *after* `renderAreas()` and `renderTerminalJob(terminal)` so failure dialogs
  during pending shutdown still observe `shutdownRequested() == true` and post-failure focus recovery targets freshly
  re-enabled controls.
- **ADR-0009's core decision remains accepted and strengthened.** Per-Area FXML modules with `AreaPanes` and
  `AreaLoader`, single-writer controls, `WorkbenchContext` fan-out, and `WorkbenchContractDependencyTest` keeping the
  contract types in `workbench` free of Area packages stay unchanged. `WorkbenchCloseCoordinator` sits beside
  `WorkbenchProjectFlow` (outside the Area contract types) while `ShellPort` becomes smaller and free of
  `workbench.settings` extensions.

## Considered options

Four designs were compared on depth, locality, inline-completion re-entrancy, and `ShellPort` shrinkage:

- **Pure value-returning `step(Event) -> Decision` state machine** (minimal single-method interface, zero callback
  ports): Rejected. Collapsing five distinct inputs (`CloseRequested`, `DirtySettingsAnswered`,
  `ProjectEffectAnswered`, `JobFrameRendered`, `SettingsPublished`) into one union shifts a ~30-line `Decision`
  interpreter loop back into `WorkbenchController`, mixes orthogonal Settings refresh into the close `Decision`, and
  makes inline-completion re-entrancy harder to trace than direct `Host` calls.
- **Tokenized `Consumer<Effect>` stream** (mirroring `WorkbenchProjectFlow`'s tokenized effect loop): Rejected. Close
  coordination drives shell-level imperative actions rather than Area-level feature intents; emitting tokenized
  `ConfirmDirtySettings` and `DispatchProjectClose` effects forces extra round-trip completion methods (`respond`,
  `completeProjectClose`) in `WorkbenchController` and leaves a `settingsPublished` bridge in place, giving less
  leverage at the shell seam than a narrow `Host` port.
- **Keeping `SettingsJobRunner` private inside `SettingsArea`**: Rejected. `WorkbenchCloseCoordinator` needs to
  observe Settings Save settlements, retry recaptures, and Settings publications without routing through JavaFX
  `SettingsArea` or retaining `SettingsShellPort` and `ShellPort.settingsPublished`. Placing multi-observer
  `SettingsJobRunner` underneath both modules breaks the five-module re-entrant loop and lets JavaFX-free tests drive
  real Settings persistence directly.
- **Merging dirty-Settings close coordination into `WorkbenchProjectFlow`**: Rejected. `WorkbenchProjectFlow` is
  purely Project-focused and has no `workbench.settings` dependency. Folding `SettingsFeature` and `SettingsJobRunner`
  into it would blur Project lifecycle ownership and widen `WorkbenchProjectFlow`'s interface for non-Close Project
  intents (`NEW`, `OPEN`, `SAVE`, `SAVE_AS`, `IMPORT_BODYSLIDE`).

`WorkbenchCloseCoordinator` + `Host` port won because it maximizes depth and locality at `WorkbenchController` (four
coordinator calls plus a trivial one-line-per-method `CloseHost` adapter), handles inline worker/publication completion
directly without token round-trips, shrinks `ShellPort`, and exposes the exact same seam to production and
JavaFX-free tests.

## Consequences

- **Fast JavaFX-free close verification replaces JavaFX state-machine tests.** `WorkbenchCloseCoordinatorTest` crosses
  the real `WorkbenchCloseCoordinator` + `Host` seam with real `WorkbenchProjectFlow`, `SettingsFeature`,
  `SettingsJobRunner`, `Settings`, and `JobCoordinator` (manual and inline executors). Exhaustive close, shutdown,
  retry, deferred-refresh, and focus-recovery edge cases move there out of `WorkbenchControllerTest`, which retains
  thin end-to-end JavaFX smoke journeys for real shell wiring and dialog behavior.
- **`SettingsArea` becomes purely self-rendering over plain `ShellPort`.** Deleting `SettingsShellPort`,
  `ShellPort.settingsPublished(boolean)`, and `SettingsArea.completeJob(...)` eliminates pass-through hops and leaves
  `SettingsArea` responsible only for rendering its controls and submitting its own worker effects to
  `SettingsJobRunner`.
- **`RecordingShellPort` is scrubbed of `workbench.settings`.** Shared Area test scaffolding depends only on plain
  `ShellPort` and Workbench contract types.
- **Caller discipline remains explicit for two temporal rules.** `WorkbenchController` must still subscribe
  `SettingsArea` before constructing `WorkbenchCloseCoordinator` and invoke `onJobFrame(frame)` after terminal job
  rendering; both constraints are documented on `WorkbenchCloseCoordinator`'s interface.
- **Gate coverage updates.** `WorkbenchCloseCoordinatorTest` is added to the required suites verified by
  `tools/java25/verify-java25.ps1`.
