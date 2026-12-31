---
status: accepted
date: 2026-12-31
supersedes: ADR-0009 only for shell job-to-feedback, Activity retry, failure-dialog dispatch, and synchronous Project feedback coordination
---

# WorkbenchFeedbackCoordinator, single-render job frames, unified retry, and retiring publishDetailed

[ADR-0009](0009-workbench-areas-as-per-area-fxml-modules.md) extracted the four Workbench Areas and the Output drawer
into per-Area FXML modules, [ADR-0010](0010-workbench-close-coordinator-and-settings-job-runner-seam.md) extracted
window-close and shutdown coordination into `WorkbenchCloseCoordinator`, and
[ADR-0012](0012-project-replacement-generation-and-declarative-diagnostics-scope.md) moved Project-replacement identity
and declarative diagnostics scope out of `WorkbenchController`. Even after those extractions, `WorkbenchController`
still embedded ~230 lines of stateful shell job-to-feedback, Activity retry, failure-dialog, and synchronous Project
feedback coordination directly inside the JavaFX adapter:

- **Terminal-attempt deduplication and double Area rendering inside `WorkbenchController`**: `WorkbenchController`
  tracked `renderedTerminalAttemptId` directly to suppress duplicate Activity records and failure dialogs when
  shutdown/resume frames re-emitted an already-settled attempt. At the same time, `renderJobFrame` unconditionally ran
  `context = buildContext(); renderAreas();` and then called `render(projectFlow.frame())` on every terminal job frame,
  rebuilding `WorkbenchContext` and rendering every Area twice on every terminal job—and running redundant Project
  chrome reconciliation on repeated shutdown/resume frames carrying an already-settled attempt.
- **Duplicated retry-eligibility rules and inconsistent refusal behavior**: Eligibility for retrying a terminal job was
  computed separately for the Activity **Retry** button (`updateActivityRetry`) and the failure modal
  (`showJobFailure`). When a dynamically refused retry occurred (such as a clean Settings draft reporting an
  unavailability reason), Activity Retry published an `INFORMATION / CANCELLED` status notification and surfaced the
  reason as accessible help, whereas clicking **Retry** in a failure modal silently dropped the rejected
  `JobCoordinator.Admission`.
- **Active-job, terminal-job, and synchronous Project feedback projections coupled to JavaFX**: Determinate/indeterminate
  progress formatting, three-way Cancel accessible help (`cancellable`, accepted `CANCELLING`, non-cancellable atomic
  commit `FINISHING`), terminal `JobCoordinator.Lifecycle` to `WorkbenchFeedback.Severity` / `Disposition` mapping,
  `JobDetails` projection, failure-dialog detail formatting, and synchronous Project outcome/cancellation wording lived
  as private `WorkbenchController` methods wired directly to JavaFX controls (`ProgressBar`, `Button`, `Label`,
  `ListView`).
- **Heavy full-Workbench JavaFX tests for plain state rules**: Pure coordinator rules—such as withholding `RETRY` from
  a failure dialog during pending shutdown or disabling Activity Retry after `JobCoordinator` evicts a retry factory
  from its bounded history—had to boot all six FXML graphs and headless JavaFX inside `WorkbenchControllerTest`.
- **Dead `WorkbenchFeedback.publishDetailed` overload**: `WorkbenchFeedback.publishDetailed(Notification, String)` had
  zero production callers (superseded by `publishActivityDetailed` for pane-owned bulk NPC Database reports) and was
  referenced only by a single unit test.

## Decision

Extract a deep, JavaFX-free shell coordinator—**`WorkbenchFeedbackCoordinator`**—beside `WorkbenchCloseCoordinator`,
collapse `renderJobFrame`'s duplicate Area render, unify retry eligibility and refusal reporting, move synchronous
Project feedback into the coordinator, and retire `WorkbenchFeedback.publishDetailed`.

- **`WorkbenchFeedbackCoordinator` behind a narrow four-method `Host` port.**
  - Add `public final class WorkbenchFeedbackCoordinator` in `com.asdasfa.jbs2bg.workbench`, constructed with
    `(JobCoordinator jobs, WorkbenchFeedback feedback, Host host)`. It is completely JavaFX-free and free of
    Area-package references, and runs strictly on the serialized presentation/publication lane (matching
    `WorkbenchCloseCoordinator` and `DispatchPipeline`).
  - Keep `DispatchPipeline` on the shell side behind `Host` (mirroring `WorkbenchCloseCoordinator.Host`). `Host`
    exposes four methods: `renderJobSurface(JobCoordinator.Frame, JobSurfaceProjection)`,
    `renderRetryControl(RetryControl)`, `renderFeedback(WorkbenchFeedback.Frame)`, and
    `showFailureDialog(WorkbenchFeedback.DialogSpec)`.
  - Define immutable, JavaFX-free nested projection records—`JobSurfaceProjection`, `ActiveJobProjection` (carrying
    `OptionalDouble` progress translated to `ProgressBar.INDETERMINATE_PROGRESS` only inside `WorkbenchController`),
    `CancelControl`, and `RetryControl`—and expose `initializeControls()` so `WorkbenchController` configures initial
    idle Cancel and Retry help text from the coordinator's single source of truth.
- **Single-render terminal `JobCoordinator.Frame` contract and strict single-observer ordering.**
  - `WorkbenchController` keeps the single `JobCoordinator.observe` subscription and dispatches every committed frame
    to `feedbackCoordinator.onJobFrame(frame)` strictly before `closeCoordinator.onJobFrame(frame)`, preserving
    [ADR-0010](0010-workbench-close-coordinator-and-settings-job-runner-seam.md)'s temporal invariant (Areas re-render
    and terminal feedback/failure dialogs settle before close continuation and post-failure focus recovery execute).
  - Inside `onJobFrame(JobCoordinator.Frame)`, `newTerminal` holds only when the frame carries a terminal attempt whose
    `AttemptId` exceeds `renderedTerminalAttemptId`. `JobSurfaceProjection.reconcileProject()` is set to `newTerminal`,
    so `WorkbenchController.FeedbackHost.renderJobSurface` reconciles Project chrome (`render(projectFlow.frame())`)
    and renders Areas **once** on a newly settled terminal attempt, while active, idle, and repeated terminal frames
    (such as `requestShutdown()` / `resumeAfterShutdown()`) only rebuild `WorkbenchContext` and render Areas **once**
    without redundant Project chrome reconciliation.
  - `host.renderJobSurface(frame, projection)` executes **before** advancing `renderedTerminalAttemptId`, publishing
    terminal Activity/InfoBar/status feedback, or presenting any failure modal. When clicking **Retry** in a failure
    modal launches a synchronous or inline retry attempt, the inner attempt's surface projection remains authoritative
    and is never overwritten when the outer failure dialog returns.
- **Single-source retry eligibility, selection tracking, and unified refusal reporting.**
  - One predicate—`!frame.active() && !frame.shutdownRequested() && jobs.isRetryAvailable(attemptId)`—governs both
    Activity Retry (`selectActivity`, `retrySelectedActivity`) and failure-dialog `DialogSpec.failure(..., retryable)`
    / `DialogAction.RETRY`.
  - Both `retrySelectedActivity()` and failure-dialog `DialogAction.RETRY` route through one `retryAttempt` helper. On
    a refused `JobCoordinator.Admission`, it publishes an `INFORMATION / CANCELLED` status notification with the
    refusal reason via `host.renderFeedback(...)` and, when the refused attempt is currently selected in Activity,
    updates `host.renderRetryControl(...)` with the refusal reason while preserving live enabled/disabled eligibility.
- **Synchronous Project feedback ownership and preserved shell boundaries.**
  - Move `publishProjectOutcome(WorkbenchProjectFlow.Intent, WorkbenchProjectFlow.Frame)` and
    `publishProjectCancellation(WorkbenchProjectFlow.Intent)` (owning `OperationDescription` across `NEW`, `OPEN`,
    `SAVE`, `SAVE_AS`, `IMPORT_BODYSLIDE`, `CLOSE`, and `null`, plus singular/plural diagnostic counts) into
    `WorkbenchFeedbackCoordinator`.
  - Delegate `WorkbenchController.apply` to `feedbackCoordinator.publishProjectOutcome(...)` and
    `feedbackCoordinator.publishProjectCancellation(...)`, and delete `renderedTerminalAttemptId`,
    `updateActivityRetry`, `retrySelectedActivity`, `renderActiveJob`, `renderTerminalJob`, `showJobFailure`,
    `publishProjectFeedback`, `publishProjectCancellation`, `operationDescription`, `OperationDescription`, and
    `diagnosticSummary` from `WorkbenchController`.
  - Keep `activityText` / `activityHelp` inside `WorkbenchController.ActivityCell` (leaving
    `WorkbenchFeedback.ActivityRecord` as pure semantic data) and `projectStatus` on the Project renderer. Preserve all
    visible wording, accessible names, and UIA HelpText strings verbatim.
- **Retire dead `WorkbenchFeedback.publishDetailed`.**
  - Delete `WorkbenchFeedback.publishDetailed(Notification, String)` and its sole test
    (`WorkbenchFeedbackTest.detailedActivityKeepsFullEvidenceWithoutExpandingTheInfoBar`), leaving `publish`,
    `publishActivity`, `publishActivityDetailed`, and `publishStatus` unchanged.
- **ADR-0009's core decision remains accepted.** Per-Area FXML modules with `AreaPanes` and `AreaLoader`,
  single-writer controls, `WorkbenchContext` fan-out, and `WorkbenchContractDependencyTest` keeping contract types
  free of Area packages remain unchanged.

## Considered options

- **Keeping synchronous Project feedback in `WorkbenchController` or splitting it into a separate helper**: Rejected.
  Both asynchronous job outcomes and synchronous Project commands publish into the same `WorkbenchFeedback` model
  through `Host.renderFeedback`. Grouping them inside `WorkbenchFeedbackCoordinator` keeps shell feedback wording and
  pluralization in one JavaFX-free module without introducing a shallow pass-through class.
- **Subscribing `WorkbenchFeedbackCoordinator` to `JobCoordinator.observe` separately from `WorkbenchCloseCoordinator`**:
  Rejected. Two independent observers risk frame interleaving when a failure dialog's `RETRY` triggers inline or
  synchronous job frames, and would weaken [ADR-0010](0010-workbench-close-coordinator-and-settings-job-runner-seam.md)'s
  single-observer ordering guarantee between terminal rendering/failure dialogs and close continuation.
- **Injecting `DispatchPipeline` directly into `WorkbenchFeedbackCoordinator`**: Rejected. Keeping `DispatchPipeline`
  behind `Host` (matching `WorkbenchCloseCoordinator.Host`) isolates `WorkbenchFeedbackCoordinator` from `DialogPort`,
  `ProjectChrome`, and modal realization while letting production `FeedbackHost.showFailureDialog` reuse
  `pipeline.fail(spec)`'s tokenized pending-dialog round-trip verbatim.
- **Moving `activityText` / `activityHelp` onto `WorkbenchFeedback.ActivityRecord` or retaining `publishDetailed`**:
  Rejected. Cell text and accessibility concatenation belong to the JavaFX `ActivityCell` adapter rather than durable
  semantic records, and `publishDetailed` had zero production callers once pane-owned bulk NPC Database reports adopted
  `publishActivityDetailed`.

## Consequences

- **Fast JavaFX-free verification replaces heavy full-Workbench rule tests.** `WorkbenchFeedbackCoordinatorTest`
  exercises real `JobCoordinator`, real `WorkbenchFeedback`, and real `WorkbenchProjectFlow.Frame` values across the
  `WorkbenchFeedbackCoordinator` + `Host` seam (including `JavaFxFreeTypeGraph.assertJavaFxFree` and Area-package
  isolation checks). `WorkbenchControllerTest` drops `pendingShutdownFailureDialogDoesNotOfferUnadmittableRetry` and
  the multi-attempt retry-eviction loop, retaining a concise JavaFX wiring check for `ActivityCell`'s
  `"Retry offered at completion: true"` accessible help and `retryActivityButton` state alongside end-to-end FX smoke
  journeys and `WorkbenchAccessibilityContractTest`.
- **Single-render terminal frames and consistent retry refusal.** Newly settled terminal job frames reconcile Project
  chrome and render Areas once; repeated shutdown/resume frames skip redundant Project reconciliation; and dynamically
  refused retries from either Activity Retry or failure dialogs report their reason uniformly without silent drops.
- **Smaller shell and cleaner `WorkbenchFeedback` surface.** `WorkbenchController` retains only thin `FeedbackHost`
  binding and `ActivityCell` / `projectStatus` rendering, while `WorkbenchFeedback` exposes only live publication
  modes.
- **Explicit initialization/observer order and gate enforcement.** `WorkbenchController.attach` constructs
  `WorkbenchFeedbackCoordinator` after `pipeline` and Area loading and before `configureFeedback()` and
  `projectFlow.jobs().observe(...)`, routes each job frame to `feedbackCoordinator.onJobFrame(frame)` before
  `closeCoordinator.onJobFrame(frame)`, and `tools/java25/verify-java25.ps1` requires
  `WorkbenchFeedbackCoordinatorTest` in the canonical Java 25 verification gate.
