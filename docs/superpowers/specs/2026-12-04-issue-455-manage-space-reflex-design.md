# Issue #455 Design: Android Manage Space for Installed Ghosts + Reflex-Lite Architecture

- **Issue**: [xCatG/Nanidroid#455](https://github.com/xCatG/Nanidroid/issues/455) — Add Android Manage space for installed ghosts
- **Date**: 2026-12-04
- **Branch**: `codex/issue-455-manage-space`
- **Status**: Approved for implementation (post 3-model adversarial review: Claude Opus 5.5 High, Gemini 4 Carbon High, Codex `gpt-6.2-astra` High)

---

## 1. Goals & Requirements

1. Expose an app-provided storage management screen through `AndroidManifest.xml` (`android:manageSpaceActivity="com.cattailsw.nanidroid.ManageSpaceActivity"`) launched from Android Settings.
2. List installed ghosts and their logical regular-file storage usage, plus an option to install a ghost from a `.nar` archive via the system document picker.
3. Let users remove an imported ghost (or unreadable/corrupt non-dot ghost directory) after confirming what will be deleted, including any associated saves. Always preserve the bundled `nanidroid` ghost, other installed ghosts, and the source `.nar` file.
4. If the user removes the selected ghost, return Nanidroid to the bundled `nanidroid` ghost (both live in `GhostRuntime` and persisted in `LastGhostStore`), refresh the list after install or removal, and surface any errors clearly.
5. Structure the Manage Space feature using a **Reflex-Lite** architecture inspired by [Shopify Engineering's Reflex](https://shopify.engineering/reflex):
   - **Headless pure-JVM core** (`ManageSpaceStore`, zero `android.*` / `androidx.compose.*` imports).
   - **Strict unidirectional contract** (single typed `ManageSpaceAction` entry point -> immutable `ManageSpaceState` `StateFlow`).
   - **Zero-dependency `IntrospectionKit`** (`IntrospectionValue` + RFC 8259 JSON encoder, preserving the audited `releaseRuntimeClasspath` in [notice-inventory.md](../../testing/notice-inventory.md)) and companion `ManageSpaceIntrospectionNode` exposing `{ name, state, actions, child }`.
   - **Headless JVM `ReflexTestDriver`** exercising full user journeys against real `GhostStorageManager`, `GhostImporter`, and `GhostRuntime` in milliseconds.
6. Verify the Android Settings entry point and focused instrumentation flows on a disposable emulator using [test-device-suite.ps1](../../../tools/test-device-suite.ps1) and [device-suites.json](../../testing/device-suites.json).

---

## 2. Architecture & Component Contracts

### 2.1 Application Wiring & Cache Eviction

- **`NanidroidApplication`**:
  - Hoist `bundledGhostRepository`, `installedGhostRepository`, `surfaceImageLoader` (`CachedSurfaceImageLoader`), `ghostStorageManager`, and `ghostSpaceCoordinator` onto `NanidroidApplication`.
  - Ensure the bundled ghost once per process via a shared deferred/guard rather than re-hashing `nanidroid.zip` on every scan.
  - On `onCreate()`, run best-effort startup recovery (`AGENTS.md`: catch, log, continue) sweeping both abandoned `import-staging/attempt-*` and interrupted `delete-staging/tx-*` transactions.
- **`CachedSurfaceImageLoader`** (`ghost/SurfaceImageLoader.kt`):
  - Add `evictDirectory(directory: File)`: increments an internal generation counter and removes cached keys under `directory.canonicalPath + File.separator`.
  - Capture generation before decoding in `load()` and skip caching if an eviction occurred during decode, preventing same-ID re-imports from displaying deleted artwork.

### 2.2 Storage Scanning & Crash-Consistent Removal (`space/GhostStorageManager.kt`)

- **Shared Private Staging Safety**: Generalize `NOFOLLOW_LINKS` private-root validation and link checks from `install/ImportStaging.kt` so import staging and delete staging share one source of truth.
- **Lock-Free `scan(): GhostStorageSnapshot`**:
  - Does not block on `GhostImporter`'s SAF copy lock.
  - Ensures bundled `nanidroid` once (best-effort on failure so other rows remain usable).
  - Iterates direct children of `filesDir/ghost` (`NOFOLLOW_LINKS`), skipping dot-prefixed internal directories (e.g., `.nanidroid-staging`).
  - Validates each child via `InstalledGhostRepository.validate(id)`:
    - Valid ghosts produce `InstalledGhostSpace(isBundled = id.equals("nanidroid", ignoreCase = true), isCorrupted = false)`.
    - Non-dot, non-`nanidroid` directories failing `validate()` produce removable `isCorrupted = true` rows (`displayName = directoryId`) so users are never stranded with unrecoverable space or permanent `GhostImporter.collision()` blocks once `manageSpaceActivity` replaces Android Settings' *Clear storage* button.
  - Walks each ghost tree with `Files.walkFileTree` (`NOFOLLOW_LINKS`), summing regular-file `BasicFileAttributes.size()`, skipping symlinks, tolerating transient `NoSuchFileException` in `visitFileFailed`, applying zero size limits to user saves, and flagging `partialMeasurement = true` if any entry is unreadable.
  - Tracks an `incarnation: Long` per directory (bumped on commit/import) so confirmations bind to a specific installation.
- **Crash-Consistent Delete Transaction (`filesDir/delete-staging/tx-<uuid>/`)**:
  - Rejects `"nanidroid"` (case-insensitive) and dot-prefixed IDs.
  - Creates `filesDir/delete-staging/tx-<uuid>/` with `meta.txt` (`directoryId` + `incarnation`), **without** pre-creating `payload` (avoiding Windows NTFS `Files.move` target collisions).
  - Under a short namespace `Mutex` shared with `GhostImporter`'s collision-check + publication move, executes `Files.move(ghost/<id>, tx-<uuid>/payload, ATOMIC_MOVE)` (falling back to same-filesystem `Files.move` only on `AtomicMoveNotSupportedException`; **never** copy-and-delete).
  - Once `tx-<uuid>/payload` exists, removal is **committed**:
    1. Reconcile `LastGhostStore` (write `"nanidroid"` iff current value equals `directoryId`) and `BootStateStore.clearActivation(directoryId)` (keeping `onboarding_seen` untouched).
    2. Evict `filesDir/ghost/<id>` from `CachedSurfaceImageLoader`.
    3. Postorder-delete `tx-<uuid>/payload` with `NOFOLLOW_LINKS`, unlinking symlinks/junctions as leaves without traversing targets and isolating per-entry errors.
    4. Delete `meta.txt` and `tx-<uuid>/`.
  - **Startup Recovery**: If `tx-<uuid>/payload` exists, reconcile `LastGhostStore` + `BootStateStore.clearActivation(id)` from `meta.txt` before sweeping `tx-<uuid>`; if `payload` does not exist, delete the uncommitted `tx-<uuid>` without modifying preferences.

### 2.3 `GhostRuntime` 9-State Deactivation & Unresolved Native Guard

- **Single Resolved Selection Flow**: Expose `selectedGhostId: StateFlow<String>` reflecting the active/switching session when live, else `lastGhostStore?.read()` validated on startup/scan, defaulting to `"nanidroid"`.
- **Unresolved Native Tracking (`unresolvedNativeDirectoryIds`)**:
  - Add `directoryId` before `nativeHost.load(...)`; remove only on `NativeLoadResult.Failed(0)` or positive release (`NativeShutdownResult.Completed` or `NativeShutdownResult.Failed` with `availability == Available`).
  - If a native operation becomes `Unresolved` or `Quarantined` (including after `recoverQuarantinedRequest` returns the stage to `nanidroid`), `directoryId` remains in `unresolvedNativeDirectoryIds` for the life of the process and removal returns `RemovalOutcome.BlockedQuarantined` without touching disk.
- **Reservation (`reservedRemovals`) & Full 9-State Matrix** in `reserveAndDeactivate(directoryId)`:
  - Track `activeActivationDrain: CompletableDeferred<Unit>?` inside `activate()` completed only in its outermost `finally` *after* `cleanupCandidate(lease)`.
  - While `id in reservedRemovals`, `start()`, `selectGhost()`, `offerImportedGhost()`, `confirmSwitch()`, and `activate()` refuse or divert `id` to bundled `nanidroid`.
  - State transitions:
    - **`Idle` / `Finished`**: Keep engine cold; verify `id !in unresolvedNativeDirectoryIds`; commit reconciles `LastGhostStore` if it matched `id`.
    - **`Loading` / `Switching(Phase.Loading)`**: With `id` reserved, await `activeActivationDrain`, then re-evaluate settled state.
    - **`Active(session)`**: Clear any `switchPrompt` for `id`; if `session.ghost.directoryId == id`, `clearDialogue`, `shutdownSafely(lease, notifyDestroy = false)` (aborting on `Unresolved`), and activate bundled `nanidroid`; otherwise leave `session` untouched.
    - **`Switching(Phase.Dialogue)`**: If `to.directoryId == id && from.ghost.directoryId != id`, cancel switch (`clearDialogue(from)` -> `Active(from)`) preserving `from` and its saves; if `from.ghost.directoryId == id`, supersede switch, shut down `from.lease` (`notifyDestroy = false`), and activate bundled `nanidroid`.
    - **`Switching(Phase.Unloading)`**: Join `from`'s in-flight `NativeShioriHost.shutdown`; with `id` reserved, if `to == id` the continuation activates bundled `nanidroid` while preserving `from`'s `notifyDestroy = true` save.
    - **`Closing` / `ClosingSwitch`**: Never wait passively for a paused farewell ticker (`resumed == false`). Fast-finish via `clearDialogue` + `finishClose` (passing `notifyDestroy = false` iff the closing ghost is `id`), await cleanup, verify release, and keep `SessionState.Finished`.

### 2.4 Multi-Activity `ImportOrigin` Isolation & `ImportPickerController`

- Add `enum class ImportOrigin { STAGE, MANAGE_SPACE }` to `ImportState.Picking`, `ImportState.Running`, and `ImportState.Completed`.
- `ImportCoordinator`:
  - `beginPicking(origin: ImportOrigin)` and `restorePicking(attemptId: String, origin: ImportOrigin)` bind and validate origin.
  - `MANAGE_SPACE` attempts skip `runtime.beginImportEvents()` (no `OnInstall*` JNI events to a paused ghost), set `pendingPrompt = false`, skip `StageState.Finished` auto-clear, and refresh `runtime.refreshInstalledChoices()` when live.
  - `cancelBeforePublication(attemptId, origin)` and `acknowledge(attemptId, origin)` require matching `(attemptId, origin)`.
  - `invalidateDeferredPrompt(directoryId)` clears `acknowledgedPrompt` if it matches a removed ghost.
- `ImportAttemptStore`: Store a bounded set (e.g., last 32) of consumed attempt IDs so concurrent/sequential tasks never un-consume an earlier attempt.
- `ImportPickerController`: Extracted from `StageViewModel` and shared by both `StageViewModel` (`ImportOrigin.STAGE`) and `ManageSpaceViewModel` (`ImportOrigin.MANAGE_SPACE`), exposing foreign-origin activity only as read-only busy state.

### 2.5 Reflex-Lite Layer (`introspection` + `space`)

- **`IntrospectionKit`** (`com.cattailsw.nanidroid.introspection`):
  - `IntrospectionValue` (`Obj`, `Arr`, `Str`, `Num(Long)`, `Bool`, `Null`) with RFC 8259 `.toJson()` escaping `U+0000..U+001F`, quotes, and backslashes, preserving 64-bit `Long` precision and insertion order.
  - `IntrospectionActionSpec(name, parameters)` and immutable snapshot `IntrospectionNode(name, state, actions, child, snapshotVersion, dispatch)`.
- **`ManageSpaceStore`** (`com.cattailsw.nanidroid.space`):
  - Pure JVM (zero `android.*` / `androidx.compose.*` imports).
  - Unified `ManageSpaceAction`: `Refresh`, `StartImport`, `CancelImport`, `DismissMessage`, `RequestRemove(directoryId)`, `ConfirmRemove`, `CancelRemove`.
  - Pure-JVM `ImportPickerPort` (`fun interface ImportPickerPort { fun launchPicker() }`) so both Compose and headless tests trigger imports through `ManageSpaceAction.StartImport`.
  - Resource-neutral `SpaceMessage` sealed hierarchy mapped to localized `stringResource(...)` in Compose and structured codes in `IntrospectionNode`.
  - Consumes `confirmingRemoval` before launching `GhostSpaceCoordinator.removeGhost(directoryId, expectedIncarnation)` on `applicationScope`.
- **`ManageSpaceIntrospectionNode`**:
  - Root `"manage_space"` -> focused child `"confirm_remove_ghost"` (when `confirmingRemoval != null`).
  - Rejects stale snapshot dispatches, out-of-focus root actions while confirmation modal owns focus, and unavailable actions (`nanidroid` never removable; mutating actions hidden while `isLoading` or `operation != Idle`).
- **`ReflexTestDriver`** (`app/src/test/.../introspection/ReflexTestDriver.kt`):
  - Always targets the deepest focused leaf node and settles via `runCurrent()` + bounded `withTimeout` state predicates (never `advanceUntilIdle()` against a resumed `GhostRuntime` ticker).

### 2.6 Android Manifest, Theme, Localization & Compose UI

- **`AndroidManifest.xml`**:
  - `<application ... android:manageSpaceActivity="com.cattailsw.nanidroid.ManageSpaceActivity">`
  - `<activity android:name="com.cattailsw.nanidroid.ManageSpaceActivity" android:exported="false" android:launchMode="standard" android:taskAffinity="" android:theme="@style/Theme.Nanidroid.ManageSpace" android:label="@string/manage_space_title" />`
- **`themes.xml`**: Add opaque, non-wallpaper `Theme.Nanidroid.ManageSpace`.
- **Multi-Locale `strings.xml`**: Provide complete translations in `values`, `values-ja`, `values-zh-rTW`, and `values-b+zh+Hant` so AGP `MissingTranslation` passes cleanly in `lintDebug` and `assembleRelease`.
- **`ManageSpaceActivity` & `ManageSpaceScreen`**:
  - Ignores all incoming `Intent` extras/data.
  - `OpenDocument` enforces `content://` URI scheme, cancels only `MANAGE_SPACE` running imports on non-configuration-change `onStop`, and sets `view.keepScreenOn = state.operation is SpaceOperation.Importing`.
  - Stateless Compose `ManageSpaceScreen` formats byte sizes via `Formatter.formatShortFileSize`, shows `Bundled`/`Selected`/`Unreadable` badges, exposes `Remove` only on removable rows, and presents the confirmation `AlertDialog` detailing saves deletion, bundled fallback (when selected), and source `.nar` preservation.

### 2.7 Clear All App Data

Manage Space offers **Clear all app data** while idle, restoring the full reset
available from Android's storage settings. The `clear_all_data` action opens the
focused Reflex child `confirm_clear_all_data`. The `confirm_clear_all_data`
action calls the pure-JVM `ClearAllDataPort` once. The `cancel_clear_all_data`
action closes the modal without calling the port.

The Android adapter delegates to `ActivityManager.clearApplicationUserData()`.
The system clears app-private data, including imported ghosts, saves, and
preferences, and revokes URI grants. The app stays installed, and source `.nar`
files in shared storage remain available. The dialog explains these effects
before confirmation. See [Android's `clearApplicationUserData()` documentation](https://developer.android.com/reference/android/app/ActivityManager#clearApplicationUserData()).

---

## 3. Verification Strategy

1. **Offline Gradle Gate**:
   `.\gradlew.bat ktlintCheck :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease --offline --console=plain`
2. **JVM Unit & Reflex Suites**:
   - `ManageSpaceReflexTest` (all 9 `SessionState`s, quarantine after recovery, cancel, non-selected & selected removal, NAR import refresh without stage prompt, modal focus gating, corrupt directory cleanup, `OnFirstBoot` after re-import).
   - `GhostStorageManagerTest`, `ImportOriginIsolationTest`, `CachedSurfaceImageLoaderEvictionTest`, `IntrospectionJsonTest`.
3. **Device Suite Registration & Explicit-Serial Emulator Run**:
   - Register all new `androidTest` methods in `docs/testing/device-suites.json` (`suite: "self-contained"`).
   - Run `tools/test-device-suite.ps1 -ListOnly -Suite self-contained`, `-SelfCheck`, `tools/tests/test-device-suite.ps1`, and explicit `-Serial emulator-<port>` execution on a disposable emulator.
4. **Real Android Settings Entry Point**:
   - Launch Android Settings -> App info -> Storage & cache -> **Manage space** (both cold and with `MainActivity` open in Recents) and verify opaque UI, Back/Up return to Settings, removal, cancellation, and selected-ghost fallback.
