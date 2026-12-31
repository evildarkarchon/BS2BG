---
status: accepted
date: 2026-12-04
amended: 2026-12-31
---

# Unify transactional directory publication and cross-process locking

> Amendment: `OutputArtifactPublisher` has retired its verbatim `PublicationContext` mirror and pass-through adapter
> in favor of accepting `com.asdasfa.jbs2bg.storage.PublicationHooks` directly on `publishAll(...)`, while retaining
> its lock acquisition, recovery, `StagedFile` adaptation, and post-commit lock-close error policy.
> `Java25ToolchainGuardTest` pins the narrowed boundary via compiled constant-pool inspection so production classes
> under `com.asdasfa.jbs2bg.workbench` may reference only `PublicationHooks` from `com.asdasfa.jbs2bg.storage`
> (keeping `TransactionalDirectoryPublisher`, `DirectoryTransactionLock`, `StagedFile`, and `WindowsFileNamePolicy`
> confined to `data` and `presentation`). Every other decision in this ADR remains accepted.

`Settings` persistence (`SettingsPairPublisher`, `SettingsDirectoryLock`) and Output export (`OutputArtifactPublisher`,
`OutputDirectoryLock`) independently implemented the same crash-safe staging, journaling, rollback, and directory-lock
protocol across sibling packages, and drifted in three live ways: `OutputDirectoryLock` blocked on `FileChannel.lock()`
(hanging Windows cancellation), `OutputArtifactPublisher` read journal markers with unbounded `Files.readAllBytes`, and
`SettingsPairPublisher` lacked a `prepared` marker and moved `.backup` directly onto live files instead of copying to
`.restore-staged` first. Windows leaf-name validation was also duplicated between `OutputArtifactPublisher` and
`BosFileNamePolicy`.

## Decision

Extract one shared, domain-free transactional directory publication and locking seam in a new leaf package
`com.asdasfa.jbs2bg.storage`, consumed by thin domain adapters in `data` (`SettingsPairPublisher`) and `presentation`
(`OutputArtifactPublisher`, `BosFileNamePolicy`).

- **Lock-scoped handle enforces cross-process locking at compile time.** `TransactionalDirectoryPublisher` (configured
  with lock filename, staging prefix, owner prefix, and domain label) exposes `acquire(Path)`,
  `acquire(Path, Runnable cancellationCheck)`, `tryAcquire(Path)`, and `ownsReservedFileName(String)`. `recover(...)`
  and `publish(...)` live on the returned `AutoCloseable` `DirectoryTransactionLock`, making unlocked recovery or
  publication unrepresentable while preserving `Settings.reload()`'s multi-step lock lifetime across recovery, read,
  and optional default publication.
- **Interruptible cross-process locking with optional cooperative cancellation.** `acquire` polls `FileChannel.tryLock()`
  every 50 ms rather than calling blocking `FileChannel.lock()`, because interrupting `FileChannel.lock()` on Windows
  can block until the holding process releases the lock. Thread interruption preserves interrupt status and throws
  `FileLockInterruptionException`; an optional `cancellationCheck` runs on each poll iteration and throws
  `CancellationException`. `tryAcquire` remains immediate and non-blocking for `Settings.persist(...)`.
- **One unified crash-safe journal protocol with bounded marker reads.** Both `Settings` and Output adopt the stricter
  journal layout: a directory-bound `owner` marker, indexed `N.target`/`N.existing`/`N.backup`/`N.absent` records, a
  durable `prepared` marker exposed atomically before any live file changes, `.restore-staged` copy-before-move rollback
  (so an interrupted rollback never consumes the backup), and an atomic 1-byte `committed` marker. Every marker read is
  bounded with `readNBytes(expectedMax + 1)` to prevent TOCTOU growth or OOM.
- **Explicit crash-safe cleanup order and deferred recovery.** Staging cleanup deletes `prepared` first, then remaining
  children except `owner`, then `owner`, then the staging directory — removing any dependence on alphabetical traversal
  order so an interrupted post-commit cleanup can never drop `committed` while `owner` and `prepared` remain. Post-commit
  cleanup failures leave the committed journal for deferred recovery on the next run instead of calling
  `File.deleteOnExit()`.
- **Strict recovery policy on reserved staging prefixes.** Recovery ignores an unmarked plain directory matching the
  staging prefix, but fails loudly on non-directory/symlink prefix collisions or malformed `owner` markers so a
  corrupted journal cannot be silently skipped over half-written live files.
- **Clean cut for `Settings` journals; `PreviewProfile` stays out of scope.** `SettingsPairPublisher` writes and recovers
  only the unified format (no legacy v1 rollback shim). `PreviewProfile` remains untouched because it performs a
  one-time migration from pre-profile Preview directories with read-only `AccessDeniedException` probing and legacy v1
  cleanup checks.
- **Single source of truth for Windows leaf-name rules.** `WindowsFileNamePolicy` in `com.asdasfa.jbs2bg.storage` owns
  raw Windows filename validation and classification (255 UTF-16 code units, reserved device basenames, unsafe characters,
  trailing dot/space, unpaired surrogates). Both the publisher and `BosFileNamePolicy` delegate to it; `BosFileNamePolicy`
  retains only BoS-specific `%` escaping, `.json` suffixing, and `~hash` truncation.
- **Clean public API; centralized fault-injection and child-JVM verification.** Deterministic `AtomicMove` (covering
  backup, prepared, install, commit, and rollback moves) and `TransactionCleanup` hooks stay package-private inside
  `com.asdasfa.jbs2bg.storage`. `OutputArtifactPublisher` and `Settings` keep their existing public APIs unchanged and
  retain only narrow package-private lock-close hooks to verify their distinct adapter policies
  (`SETTINGS_LOCK_RELEASE_FAILED` diagnostic vs. silent post-commit swallow).

## Considered options

- **Placing the shared publisher in `com.asdasfa.jbs2bg.data`**: Rejected. `data` owns `Settings` and `NPC` domain
  models; a leaf `storage` package keeps filesystem transaction mechanics independent of domain types.
- **Retaining a legacy v1 Settings journal rollback shim**: Rejected. Recovering a crash that occurred mid-save
  immediately before an in-place Preview upgrade does not justify maintaining a second on-disk recovery parser.
- **Lenient recovery ignoring malformed `owner` markers**: Rejected. Silently skipping a corrupted `owner` marker on a
  prepared transaction would leave partially replaced live files unrecovered; ignoring only unmarked directories still
  protects unrelated user folders.
- **Separate lock and publisher primitives**: Rejected. Exposing `recover` and `publish` only on an acquired
  `DirectoryTransactionLock` enforces locking at compile time without restricting `Settings.reload()`'s multi-step
  locked flow.

## Consequences

- `SettingsDirectoryLock` and `OutputDirectoryLock` are removed; `SettingsPairPublisher` and `OutputArtifactPublisher`
  shrink to thin adapters.
- Hand-crafted `.bs2bg-settings-stage-*` journal fixtures in `SettingsJacksonAdapterTest` and `SettingsFeatureTest`,
  along with `SettingsJobRunnerTest`'s lock stack-frame check, update to the unified format and `storage` lock class.
- Protocol fault-injection and child-JVM lock/crash-halt tests consolidate under `test/com/asdasfa/jbs2bg/storage/`
  (added to `$requiredSuites` in `tools/java25/verify-java25.ps1`), alongside a new Output Export lock-wait cancellation
  regression test.
