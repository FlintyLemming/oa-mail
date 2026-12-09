# OA Mail Search Bar Redesign & Instant Cold-Start Cache-First Sync Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Eliminate OA Mail's two cold-start waiting screens by accelerating encrypted storage startup and rendering all locally cached list rows (`READY` + `METADATA_ONLY`) on frame 1 behind a Google Photos-style top-right sync status icon/sheet with network-recovery auto-retry, while upgrading the home search bar into an inline editable quick-search field paired with a single `52dp` Advanced Search button and clickable filter title.

**Architecture:** Preserve every existing security, physical-budget, and recovery acceptance contract (`CacheRecovery.reconcile()`, `PrefetchStartupBootstrap.bootstrap()`, `ListQuery(cachedOnly = true)`, and per-write `wal_checkpoint(TRUNCATE)` / `MAX_METADATA_BATCH_ROWS = 50`) by introducing additive fast-path APIs (`reconcileFast()` + `verifyCommittedObjectsBackground()`, `bootstrapFast()` + `completePostBootstrap()`, `LocalSearch.listAllCached()`, and read-only `MailRepository.readAllCachedPage()` + `lastSyncedAtMillis()`). On top of those primitives, `MailListViewModel` runs a dual-mode cache-first + online state machine driven by `MailSyncStatus` and `NetworkEligibilityProvider` (`connected` rising-edge auto-retry), plus an in-memory inline quick-search state that never persists queries to `SavedState` and hands off prefill/403 state to `MailSearchScreen` via `SessionScope`.

**Tech Stack:** Kotlin, Jetpack Compose, Material 3 Expressive (`androidx.compose.material3`), Coroutines & StateFlow, Room + SQLCipher, Android Keystore, WorkManager, OkHttp, JUnit4, `kotlinx-coroutines-test`, Compose UI Testing (`createComposeRule` / `createAndroidComposeRule`).

**Spec:** `docs/superpowers/specs/2026-12-09-search-and-instant-cold-start-design.md`

---

## Global Constraints

- **Toolchain & lockfile**: Preserve `minSdk = 24`, `targetSdk = 36`, and `app/gradle.lockfile`; add zero new dependencies (no `material-icons-extended`; use custom 24dp vector drawables in `app/src/main/res/drawable/`).
- **Zero Room schema migrations**: Do not bump `UserStateDatabase` (v3) or `MailCacheDatabase` (v1) schema versions; derive persisted `lastSyncedAtMillis` from `MAX(source.updatedAtMillis)` in `mail_cache.db` (resets automatically on `clearMailCache()`).
- **Security & privacy boundaries**:
  - Never send search-as-you-type requests to OpenArchiver (strictly require explicit IME/button submit; audit log constraint per master spec §6.4).
  - Never silently present `SearchScope.LOCAL_CACHE` results as online results; always display the explicit local-cache scope bar (`仅搜索本机缓存`).
  - Never persist quick-search keywords, quick-search results, or advanced-search prefill into `AppNavigationState.saver`, `rememberSaveable`, `Bundle`, or disk; hold them strictly in `SessionScope` / ViewModel memory.
  - Never bypass per-frame AES-GCM authentication on read or weaken `AppState.KeyUnavailable` fail-closed behavior during `Restoring`.
  - Never wipe already displayed cached `items` on any sync failure (`Network`, `Server`, `Gateway`, `ServerTls`, `ClientTlsUncertain`, `RateLimited`, `Authentication`, `CapabilityDenied`).
- **Existing invariant preservation**:
  - Keep `CacheRecovery.reconcile()` synchronous full-verify behavior intact (`CacheRecoveryTest`, `ProcessRecoveryTest`).
  - Keep `PrefetchStartupBootstrap.bootstrap()` synchronous 5-step behavior intact (`PrefetchSchedulerUnitTest`, `PrefetchSchedulerTest`).
  - Keep `ListQuery(cachedOnly = true)` / `LocalSearch.listCached()` `READY`-only behavior intact (`LocalSearchTest`, `ProcessRecoveryTest`, `ArchiveContractIntegrationTest`).
  - Keep `BudgetedDatabaseWriter` per-write `PRAGMA wal_checkpoint(TRUNCATE)`, `MAX_METADATA_BATCH_ROWS = 50`, and `openAdmission` uncheckpointed-WAL budget reservation intact (`PhysicalBudgetTest`).
- **UI, Motion & Accessibility**:
  - Remove the three list-top banners (`mail_offline_hint`, `mail_partial_sources`, `state.error` `InlineNotice`) per Scheme A; keep pagination load-more error retry at the bottom of the list.
  - All interactive controls (`mail-sync-status-button`, `mail-list-title`, `mail-search-bar`, `mail-search-clear`, `mail-advanced-search-button`) must maintain `>= 48dp` touch targets and stay non-overlapping with `mail-search-bar` width `>= 120dp` at `2.0x` font scale.
  - Derive light/dark surface tokens from `ColorScheme.surface.luminance() < 0.5f` (via `isDarkSettingsScheme` / `SettingCategory.iconColors`), use `MaterialTheme.motionScheme` for transitions, and keep root `MailList` `BackHandler` disabled when idle so system predictive-back exit is never swallowed.

---

## Review Focus

1. **Offline cold start with cached `METADATA_ONLY` + `READY` rows (and metadata-only cache without an `obj_kek` yet)**:
   - Risk: Calling `vault.open(kekSecretName)` unconditionally when only `METADATA_ONLY` rows exist (no encrypted objects ever written) falsely triggers `AppFailure.KeyUnavailable`; conversely, skipping KEK verification when `READY` objects exist breaks fail-closed `Restoring -> KeyUnavailable`. Also `loadNext()` while offline must paginate local rows instead of hitting the network.
   - Pinned tests:
     - Task 1: `CacheRecoveryTest.reconcileFastSucceedsWithMetadataOnlyAndFailsClosedWhenKekMissingForReadyObjects`
     - Task 2: `LocalSearchTest.listAllCachedIncludesMetadataOnlyWhileCachedOnlyRemainsReadyOnly`
     - Task 3: `MailListViewModelTest.offlineColdStartShowsAllCachedRowsAndPaginatesWithoutClearing`
     - Task 4: `MailListTest.offlineColdStartShowsCachedListAndSyncStatusSheet`
2. **Rapid filter change or Back/clear press during an in-flight online quick search**:
   - Risk: Cancelling quick search via `✕` or system Back while a slow `searchRepository.search()` is in flight could let a late response overwrite the inbox; changing filters while in `LOCAL_CACHE` quick search could accidentally escalate to `ONLINE` and emit unwanted `SEARCH` audit events; leaving `BackHandler` enabled when idle breaks `PredictiveBackTest`.
   - Pinned tests:
     - Task 3: `MailListViewModelTest.clearOrExitCancelsInFlightQuickSearchWithoutResurrectingResults`
     - Task 3: `MailListViewModelTest.filterChangeDuringQuickSearchRequeriesInCurrentScopeWithoutEscalatingLocalToOnline`
     - Task 4: `PredictiveBackTest.inlineQuickSearchBackExitsSearchAndRestoresIdleRootBackPassthrough`
3. **`AuthRequired` (401) must never loop on network recovery, and must auto-recover after same-identity token rotation**:
   - Risk: Network callbacks (`connected` rising edge) retrying 401 spams rejected auth requests; meanwhile, rotating the API key for the same identity reuses the existing `SessionScope` and `MailListViewModel` (`AppViewModel.resolve()`), so failing to observe `SessionStamp.epoch` would leave the UI stuck in `AuthRequired`.
   - Pinned tests:
     - Task 3: `MailListViewModelTest.authRequiredNeverAutoRetriesOnNetworkRecoveryButRecoversOnSessionEpochRotation`
     - Task 3: `MailListViewModelTest.networkRecoveryUsesConnectedNotValidatedAndDebounces`
4. **Background deep-verify racing with live `CacheCommitter` writes or pinned readers**:
   - Risk: `EncryptedObjectStore.write()` renames into `objects/` before `CacheCommitter.commit()` writes `cache_object` rows. If `verifyCommittedObjectsBackground()` runs a global `objects/` orphan sweep, or downgrades a mail that was just overwritten or pinned by `ReadingSession`, it will corrupt live downloads or active reading sessions.
   - Pinned tests:
     - Task 1: `CacheRecoveryTest.backgroundDeepVerifySkipsPinnedMailsAndNeverDeletesUncommittedInFlightObjects`
     - Task 1: `BodyPipelineTest.corruptReadyObjectTriggersReadTimeQuarantineBeforeRefetch`
5. **`2.0x` `fontScale` narrow-screen layout with inline search + clear button + `52dp` advanced search button + clickable title + top-right sync icon**:
   - Risk: Adding the top-right sync icon next to `全部邮件 ▾` and an inline `OutlinedTextField` + trailing `✕` next to `52dp` `ic_tune` can crush search input width below `120dp`, clip labels, or cause overlap at `fontScale = 2.0f`.
   - Pinned tests:
     - Task 4: `AccessibilityTest.mailHeaderSearchAndSyncControlsStayNonOverlappingAtDoubleFontScale`

---

## File Ownership & Parallel Execution Waves

Every file below has **strictly one owner** across all four tasks (zero cross-task file conflicts):

```text
Wave 1 (Parallel)
├── Task 1 (Wave 1A): Startup & Storage Fast Path
└── Task 2 (Wave 1B): Cache-First Mail Repository & Concurrent Refresh
        │
        ▼  (merge Wave 1A + Wave 1B)
Wave 2 (Sequential / Disjoint Ownership)
├── Task 3 (Wave 2A): MailSyncStatus, MailListViewModel, MailSearchViewModel, AppContainer & Fakes
        │
        ▼  (merge Wave 2A)
└── Task 4 (Wave 2B): Vector Drawables, Strings, MailSyncStatusSheet, MailListScreen, MailSearchScreen, OAMailApp & UI Tests
```

| Wave / Task | Owned Production Files | Owned Test / Debug Files |
|---|---|---|
| **Wave 1A · Task 1** | `CredentialVault.kt`, `EncryptedObjectStore.kt`, `CacheMaintenance.kt`, `BudgetedDatabaseWriter.kt`, `CacheRecovery.kt`, `BodyRepository.kt`, `PrefetchScheduler.kt` | `PrefetchSchedulerUnitTest.kt`, `CacheRecoveryTest.kt`, `BodyPipelineTest.kt` |
| **Wave 1B · Task 2** | `MailCacheDatabase.kt`, `LocalSearch.kt`, `MergedSourcePager.kt`, `MailRepository.kt` | `MergedSourcePagerTest.kt`, `LocalSearchTest.kt` |
| **Wave 2A · Task 3** | `MailSyncStatus.kt` (new), `AppDependencies.kt`, `AppContainer.kt`, `MailListViewModel.kt`, `MailSearchViewModel.kt` | `MailListViewModelTest.kt` (new), `TestAppDependencies.kt`, `LocalArchiveServer.kt`, `DebugMockDependencies.kt` |
| **Wave 2B · Task 4** | `res/drawable/ic_cloud_{sync,done,off,alert}.xml` (new), `ic_{close,tune,arrow_drop_down}.xml` (new), `res/values/strings.xml`, `MailSyncStatusSheet.kt` (new), `OAMailApp.kt`, `MailListScreen.kt`, `MailSearchScreen.kt` | `UiLogicTest.kt`, `MailListTest.kt`, `AccessibilityTest.kt`, `MailSearchTest.kt`, `PredictiveBackTest.kt` |

---

### Task 1 (Wave 1A): Startup & Storage Fast Path

**Files:**
- Modify: `app/src/main/java/moe/flinty/oamail/connection/CredentialVault.kt` (lines 44-201)
- Modify: `app/src/main/java/moe/flinty/oamail/cache/EncryptedObjectStore.kt` (lines 85-365)
- Modify: `app/src/main/java/moe/flinty/oamail/cache/CacheMaintenance.kt` (lines 343-351)
- Modify: `app/src/main/java/moe/flinty/oamail/cache/BudgetedDatabaseWriter.kt` (lines 65-101)
- Modify: `app/src/main/java/moe/flinty/oamail/cache/CacheRecovery.kt` (lines 21-330)
- Modify: `app/src/main/java/moe/flinty/oamail/reader/BodyRepository.kt` (lines 116-127, 472-482, 633-707)
- Modify: `app/src/main/java/moe/flinty/oamail/prefetch/PrefetchScheduler.kt` (lines 120-160, 419-458)
- Test: `app/src/test/java/moe/flinty/oamail/prefetch/PrefetchSchedulerUnitTest.kt`
- Test: `app/src/test/java/moe/flinty/oamail/reader/BodyPipelineTest.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/cache/CacheRecoveryTest.kt`

**Interfaces:**
- Consumes: `CredentialVault`, `DefaultCacheManager` (`isPinned`, `pin`, `openExistingDatabaseForRecovery`, `openedDatabaseOrNull`, `writeRecoveryMetadata`, `reconcile`), `IdentityLifecycle.Participant`, `WorkManager`.
- Produces:
  - `CredentialVault`: instance-scoped cached `SecretKey` handle (cleared on `reset()` and invalidated + re-checked once on crypto failure; preserves fail-closed `AppFailure.KeyUnavailable` when alias is missing/deleted and records exist).
  - `EncryptedObjectStore`:
    - `fun verifyAndCacheKek(requireExisting: Boolean)` (unwraps & caches 32-byte `obj_kek_<hash>` in memory; throws `AppFailureException(AppFailure.KeyUnavailable)` if `requireExisting` and missing/invalid; no-op if `!requireExisting && !vault.exists(kekSecretName)`).
    - `fun clearCachedKek()` (zero-fills and drops cached KEK; called from `IdentityStorageRuntime.stop(identity)`).
  - `BudgetedDatabaseWriter`: `createOpenAdmission` skips redundant `walCheckpointTruncate(sqlDb)` ONLY when `currentWalBytes == 0L`, keeping `estimateOpenReservationBytes`, `enforceCacheSpillOff`, and every write-transaction `walCheckpointTruncate` untouched.
  - `CacheRecovery`:
    - Existing `suspend fun reconcile(identity: IdentityKey)` preserved with full AES-GCM verification (deduplicating attachment object checks so each `attachment.objectId` is verified once).
    - `suspend fun reconcileFast(identity: IdentityKey)` (bumps generation, cancels old work, clears `temp/`/`staging/`/`share/` + root strays, verifies & caches KEK via `objectStore.verifyAndCacheKek(requireExisting = allObjects.isNotEmpty() || readyMails.isNotEmpty())`, performs single-pass `objects/` existence + `length() >= EncryptedObjectStore.HEADER_BYTES` check, removes unreferenced/stray files, downgrades missing/STAGING rows, reconciles budget once, sets `isReady = true`).
    - `suspend fun verifyCommittedObjectsBackground(identity: IdentityKey, batchSize: Int = DEFAULT_DEEP_VERIFY_BATCH_SIZE, interBatchDelayMillis: Long = DEFAULT_DEEP_VERIFY_DELAY_MILLIS)` (cancellable low-priority `Dispatchers.IO` pass over unpinned committed `READY` manifests & standalone attachments; downgrades corrupt entries per-mail while verifying manifest generation hasn't changed; **never** sweeps `objects/` globally and **never** bumps `cacheGeneration`).
    - `suspend fun quarantineCorruptBody(mailId: String)` (downgrades single corrupt `READY` mail to `METADATA_ONLY`, deletes its `body_manifest`, `cache_object` rows, and those specific files).
  - `BodyStorageBackend`: default `suspend fun quarantineCorruptBody(stamp: SessionStamp, mailId: String) = Unit`, implemented by `RealBodyStorageBackend` via `handle.recovery.quarantineCorruptBody(mailId)` and invoked by `DefaultBodyRepository.tryLoadVerifiedReadyHandle` when `verifyObject` returns `false`.
  - `RealWorkManagerGateway`: executes all 4 methods inside `withContext(Dispatchers.IO)`.
  - `PrefetchStartupBootstrap`:
    - Optional constructor parameters with defaults: `reconcileCacheRecoveryFast: suspend (IdentityKey) -> Unit = reconcileCacheRecovery`, `verifyCommittedObjectsBackground: suspend (IdentityKey) -> Unit = {}`.
    - Existing `suspend fun bootstrap(triggerAppStart: Boolean): SessionStamp?` preserved synchronously.
    - `suspend fun bootstrapFast(): SessionStamp?` (runs `restoreSession` -> `reconcileCacheRecoveryFast` under `mutex`, returns immediately).
    - `suspend fun completePostBootstrap(stamp: SessionStamp, triggerAppStart: Boolean)` (under `mutex`: checks `currentStamp() == stamp`, runs `readSettings` -> `reconcileScheduler` -> optional `triggerAppStart`; outside `mutex`: if still current stamp, runs `verifyCommittedObjectsBackground(stamp.identity)`).

- [ ] **Step 1: Add failing JVM tests for `PrefetchStartupBootstrap` fast/post-bootstrap split and `BodyRepository` read-time quarantine**
  - In `app/src/test/java/moe/flinty/oamail/prefetch/PrefetchSchedulerUnitTest.kt`, add `bootstrapFastReturnsBeforeSchedulerAndCompletePostBootstrapSerializesWithWorker`:
    - Assert `bootstrapFast()` executes only `["restore", "cache_recovery_fast"]` and returns `stamp1` without running `read_settings` / `reconcile_scheduler` / `trigger_app_start`.
    - Assert `completePostBootstrap(stamp1, triggerAppStart = true)` runs `["read_settings", "reconcile_scheduler", "trigger_app_start", "deep_verify"]`, skips work when `currentStamp()` changed before execution, and serializes scheduler reconciliation with `ensureReadyForWorker()`.
  - In `app/src/test/java/moe/flinty/oamail/reader/BodyPipelineTest.kt`, add `corruptReadyObjectTriggersReadTimeQuarantineBeforeRefetch`:
    - Seed a `READY` snapshot whose `verifyObject()` returns `false` on HTML; assert `ensureBody()` invokes `quarantineCorruptBody(stamp, mailId)` once before falling back to `mailRepository.fetchMime()`.

- [ ] **Step 2: Run targeted JVM tests to verify RED**
  - Run: `.\gradlew.bat :app:testDebugUnitTest --tests "moe.flinty.oamail.prefetch.PrefetchSchedulerUnitTest" --tests "moe.flinty.oamail.reader.BodyPipelineTest"`
  - Expected: FAIL with unresolved references (`bootstrapFast`, `completePostBootstrap`, `quarantineCorruptBody`).

- [ ] **Step 3: Add failing Android tests in `CacheRecoveryTest.kt` for `reconcileFast` & `verifyCommittedObjectsBackground`**
  - In `app/src/androidTest/java/moe/flinty/oamail/cache/CacheRecoveryTest.kt`, add:
    1. `reconcileFastSucceedsWithMetadataOnlyAndFailsClosedWhenKekMissingForReadyObjects`:
       - Verify metadata-only DB (no KEK record in vault) passes `reconcileFast(identity)` and sets `isReady == true`.
       - Commit a `READY` mail, remove `obj_kek_<hash>` from `vault`, restart manager/recovery, assert `reconcileFast(identity)` throws `AppFailureException(AppFailure.KeyUnavailable)` and leaves `isReady == false`.
    2. `reconcileFastSkipsGcmByteScanAndBackgroundDeepVerifyDowngradesTamperedObject`:
       - Commit valid `m-ok` and bit-flipped `m-corrupt` plus an orphan file and stray staging file; assert `reconcileFast` deletes staging + orphan, leaves `m-ok` & `m-corrupt` `READY` (size intact), sets `isReady == true`; then `verifyCommittedObjectsBackground(identity)` downgrades `m-corrupt` to `METADATA_ONLY`, deletes its tampered file, and leaves `m-ok` `READY`.
    3. `backgroundDeepVerifySkipsPinnedMailsAndNeverDeletesUncommittedInFlightObjects`:
       - Pin `m-pinned-corrupt`, also stage an uncommitted file via `objectStore.write(...)` (present in `objects/`, not yet in DB), run `verifyCommittedObjectsBackground(identity)`, assert `m-pinned-corrupt` was not downgraded while pinned and the uncommitted `objects/` file still exists untouched!

- [ ] **Step 4: Implement `CredentialVault` key caching, `EncryptedObjectStore` KEK caching + wipe on `IdentityStorageRuntime.stop`, and `BudgetedDatabaseWriter` zero-WAL open skip**
  - `CredentialVault.kt`: add `@Volatile private var cachedKey: SecretKey? = null` (or guarded inside `locked()`), return cached key on `key(create)`, clear `cachedKey = null` in `reset()`, and on `Cipher.init`/crypto error in `sealLocked`/`openLocked`, clear `cachedKey = null`, re-fetch from `KeyStore` once (throwing `KeyUnavailable` if still absent/invalid).
  - `EncryptedObjectStore.kt`: add `kekLock`, `cachedKek: ByteArray?`, `verifyAndCacheKek(requireExisting: Boolean)`, `clearCachedKek()`, and route `wrapDek`/`unwrapDek` through cached KEK (`SecretKeySpec` created without zeroing the cached copy; zero the cached copy in `clearCachedKek()`).
  - `CacheMaintenance.kt`: call `removed.objectStore.clearCachedKek()` inside `IdentityStorageRuntime.stop(identity)` after `cacheManager.stopForLifecycle(...)`.
  - `BudgetedDatabaseWriter.kt`: inside `createOpenAdmission.withOpenBudget()` (lines 95-99), run `walCheckpointTruncate(sqlDb)` only when `currentWalBytes > 0L` (always still run `enforceCacheSpillOff(sqlDb)` and `updatePostCommitMaxPageCount`).

- [ ] **Step 5: Implement `CacheRecovery` fast/deep split, `BodyRepository` read-time quarantine, and `PrefetchScheduler` async IO/split bootstrap**
  - `CacheRecovery.kt`: refactor shared snapshot/manifest-parsing helpers, fix double attachment check in `reconcile()`, implement `reconcileFast()`, `verifyCommittedObjectsBackground()`, and `quarantineCorruptBody(mailId)`. In `reconcileFast()`, avoid extra `cacheManager.reconcile()` calls when `deleteTemporaryAndStrayFiles()` deleted nothing (scan disk once after cleanup).
  - `BodyRepository.kt`: add default `quarantineCorruptBody` on `BodyStorageBackend`, call it in `tryLoadVerifiedReadyHandle` when `verifyObject` returns `false`, and implement in `RealBodyStorageBackend`.
  - `PrefetchScheduler.kt`: wrap `RealWorkManagerGateway` calls in `withContext(Dispatchers.IO)` and add `bootstrapFast()` + `completePostBootstrap()` on `PrefetchStartupBootstrap` while keeping `bootstrap()` untouched.

- [ ] **Step 6: Verify Task 1 builds and passes tests**
  - Run: `.\gradlew.bat :app:testDebugUnitTest --tests "moe.flinty.oamail.prefetch.PrefetchSchedulerUnitTest" --tests "moe.flinty.oamail.reader.BodyPipelineTest"`
  - Run: `.\gradlew.bat :app:compileDebugAndroidTestKotlin`
  - Expected: PASS (0 failures, `compileDebugAndroidTestKotlin` BUILD SUCCESSFUL).

- [ ] **Step 7: Commit Task 1**
  ```bash
  git add app/src/main/java/moe/flinty/oamail/connection/CredentialVault.kt app/src/main/java/moe/flinty/oamail/cache/EncryptedObjectStore.kt app/src/main/java/moe/flinty/oamail/cache/CacheMaintenance.kt app/src/main/java/moe/flinty/oamail/cache/BudgetedDatabaseWriter.kt app/src/main/java/moe/flinty/oamail/cache/CacheRecovery.kt app/src/main/java/moe/flinty/oamail/reader/BodyRepository.kt app/src/main/java/moe/flinty/oamail/prefetch/PrefetchScheduler.kt app/src/test/java/moe/flinty/oamail/prefetch/PrefetchSchedulerUnitTest.kt app/src/test/java/moe/flinty/oamail/reader/BodyPipelineTest.kt app/src/androidTest/java/moe/flinty/oamail/cache/CacheRecoveryTest.kt
  git commit -m "perf(startup): add fast cache recovery, KEK caching, and IO-offloaded prefetch bootstrap"
  ```

---

### Task 2 (Wave 1B): Cache-First Mail Repository & Bounded-Concurrent Source Refresh

**Files:**
- Modify: `app/src/main/java/moe/flinty/oamail/cache/MailCacheDatabase.kt` (`SourceDao`, lines 80-89)
- Modify: `app/src/main/java/moe/flinty/oamail/mail/LocalSearch.kt` (lines 133-178)
- Modify: `app/src/main/java/moe/flinty/oamail/mail/MergedSourcePager.kt` (lines 26-148, 429-434)
- Modify: `app/src/main/java/moe/flinty/oamail/mail/MailRepository.kt` (lines 73-182, 328-359, 771-830)
- Test: `app/src/test/java/moe/flinty/oamail/mail/MergedSourcePagerTest.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/mail/LocalSearchTest.kt`

**Interfaces:**
- Consumes: `MailCacheDatabase`, `DefaultCacheManager.readExistingCache`, `BudgetedDatabaseWriter.MAX_METADATA_BATCH_ROWS` (`50`), `ListQuery`, `MailWindow`, `MailSummary`.
- Produces:
  - `SourceDao.maxUpdatedAtMillis(): Long?` (`@Query("SELECT MAX(updatedAtMillis) FROM source")`; zero Room schema change).
  - `LocalSearch`:
    - Existing `suspend fun listCached(database, query, limit, offset): List<MailSummary>` preserved strictly as `READY`-only.
    - `suspend fun listAllCached(database: MailCacheDatabase, query: ListQuery, limit: Int, offset: Int): List<MailSummary>` (returns `READY` + `METADATA_ONLY` matching `sourceIds` and `mailbox`, sorted `sentAtMillis DESC NULLS LAST, id ASC`).
    - `suspend fun lastSyncedAtMillis(database: MailCacheDatabase): Long?` (delegates to `database.sourceDao().maxUpdatedAtMillis()`).
  - `MergedSourcePager`:
    - Optional constructor parameter `private val maxConcurrentRefresh: Int = DEFAULT_REFRESH_CONCURRENCY` (`DEFAULT_REFRESH_CONCURRENCY = 4`).
    - `refresh()` loads page 1 across all sources concurrently with `Semaphore(maxConcurrentRefresh)` while preserving atomic swap on partial/full success, deterministic first failure in `sourceOrder` when all sources fail, and `CancellationException` / `StaleSessionException` propagation.
  - `MailRepository`:
    - Default methods (zero break to anonymous test stubs):
      - `suspend fun readAllCachedPage(query: ListQuery, limit: Int = MergedSourcePager.DEFAULT_PAGE_SIZE, offset: Int = 0): MailWindow = MailWindow(emptyList(), emptySet(), endReached = true, orderingComplete = true)`
      - `suspend fun lastSyncedAtMillis(): Long? = null`
    - `DefaultMailRepository`:
      - Implements `readAllCachedPage` via `readAllCachedWindow` (`LocalSearch.listAllCached` with `limit + 1` to compute `endReached`) without acquiring `QuerySession.mutex` so cache reads never stall behind in-flight network refreshes.
      - Implements `lastSyncedAtMillis` via `readLastSyncedAtMillis` (`LocalSearch.lastSyncedAtMillis`).
      - In `refreshMergedSources`: collects page-1 items from all concurrently fetched sources during `freshPager.refresh()` and flushes them in a single batched `persistMultiSourceSummariesBestEffort` call (preserving per-source `MailSourceEntity` links and chunked strictly at `<= 50` rows per `writeMetadata()` transaction); subsequent `next()` / `retryFailed()` pages persist normally.

- [ ] **Step 1: Write failing JVM tests in `MergedSourcePagerTest.kt`**
  - Add `refreshFetchesMultipleSourcesConcurrentlyUpToBoundAndBatchesMetadataPersistence`:
    - Configure 6 sources with a `CompletableDeferred` barrier/atomic in-flight counter; assert peak concurrent `loadPage` calls reaches `maxConcurrentRefresh` (`4`) rather than `1` (serial), never exceeds `4`, merges deterministically, and preserves atomic rollback when all sources fail.
  - Add `mailRepositoryReadAllCachedPageAndLastSyncedAtMillisWorkIndependentlyOfCachedOnly`:
    - Verify `DefaultMailRepository.readAllCachedPage(ListQuery(), limit = 2, offset = 0)` returns `endReached = false` when 3 rows exist and paginates at `offset = 2` with `endReached = true`, `lastSyncedAtMillis()` returns the injected timestamp, and `refreshMergedSources` across 3 sources invokes batched persistence once (not 3 separate calls) while `ListQuery(cachedOnly = true)` still uses `readCachedWindow`.

- [ ] **Step 2: Run `MergedSourcePagerTest` to verify RED**
  - Run: `.\gradlew.bat :app:testDebugUnitTest --tests "moe.flinty.oamail.mail.MergedSourcePagerTest"`
  - Expected: FAIL with unresolved references (`maxConcurrentRefresh`, `readAllCachedPage`, `lastSyncedAtMillis`).

- [ ] **Step 3: Add failing Android test in `LocalSearchTest.kt`**
  - Add `listAllCachedIncludesMetadataOnlyWhileCachedOnlyRemainsReadyOnly`:
    - Seed `READY` and `METADATA_ONLY` mails across `sourceA` and `sourceB`, plus `SourceEntity` rows with `updatedAtMillis = 1_700_000_005_000L`.
    - Assert `LocalSearch.listAllCached` returns both `READY` and `METADATA_ONLY` ordered newest-first and honors `sourceIds` and `mailbox` filters.
    - Assert `LocalSearch.listCached` and `MailRepository.list(ListQuery(cachedOnly = true))` still return strictly `READY` rows.
    - Assert `LocalSearch.lastSyncedAtMillis(db)` equals `1_700_000_005_000L` (and returns `null` when `source` table is empty).

- [ ] **Step 4: Implement `MailCacheDatabase.kt`, `LocalSearch.kt`, `MergedSourcePager.kt`, and `MailRepository.kt`**
  - `MailCacheDatabase.kt`: add `@Query("SELECT MAX(updatedAtMillis) FROM source") suspend fun maxUpdatedAtMillis(): Long?` to `SourceDao`.
  - `LocalSearch.kt`: extract shared `listCachedInternal(database, query, limit, offset, readyOnly: Boolean)` so `listCached` passes `readyOnly = true` and `listAllCached` passes `readyOnly = false`; add `lastSyncedAtMillis(database)`.
  - `MergedSourcePager.kt`: parallelize `refresh()` page-1 loads with `coroutineScope` + `Semaphore(maxConcurrentRefresh)` + `async`/`awaitAll`; preserve `StaleSessionException`/`CancellationException` propagation and deterministic `firstFailure` selection by `sourceOrder`.
  - `MailRepository.kt`: add default `readAllCachedPage` and `lastSyncedAtMillis` on `MailRepository`; wire `DefaultMailRepository` constructors (keeping existing constructors source-compatible via defaults), read-only `readAllCachedPage`, `lastSyncedAtMillis`, and batched multi-source page-1 persistence (`persistMultiSourceSummariesBestEffort` chunked at `BudgetedDatabaseWriter.MAX_METADATA_BATCH_ROWS = 50`).

- [ ] **Step 5: Verify Task 2 builds and passes tests**
  - Run: `.\gradlew.bat :app:testDebugUnitTest --tests "moe.flinty.oamail.mail.MergedSourcePagerTest"`
  - Run: `.\gradlew.bat :app:compileDebugAndroidTestKotlin`
  - Expected: PASS (0 failures, `compileDebugAndroidTestKotlin` BUILD SUCCESSFUL).

- [ ] **Step 6: Commit Task 2**
  ```bash
  git add app/src/main/java/moe/flinty/oamail/cache/MailCacheDatabase.kt app/src/main/java/moe/flinty/oamail/mail/LocalSearch.kt app/src/main/java/moe/flinty/oamail/mail/MergedSourcePager.kt app/src/main/java/moe/flinty/oamail/mail/MailRepository.kt app/src/test/java/moe/flinty/oamail/mail/MergedSourcePagerTest.kt app/src/androidTest/java/moe/flinty/oamail/mail/LocalSearchTest.kt
  git commit -m "feat(mail): add all-cached list pagination, sync timestamp query, and bounded concurrent refresh"
  ```

---

### Task 3 (Wave 2A): `MailSyncStatus`, `MailListViewModel`, `MailSearchViewModel`, `AppContainer` & Test/Debug Fakes

**Files:**
- Create: `app/src/main/java/moe/flinty/oamail/ui/mail/MailSyncStatus.kt`
- Create: `app/src/test/java/moe/flinty/oamail/ui/MailListViewModelTest.kt`
- Modify: `app/src/main/java/moe/flinty/oamail/ui/AppDependencies.kt` (lines 32-55)
- Modify: `app/src/main/java/moe/flinty/oamail/core/AppContainer.kt` (lines 238, 291-314, 352-357)
- Modify: `app/src/main/java/moe/flinty/oamail/ui/mail/MailListViewModel.kt` (lines 33-245)
- Modify: `app/src/main/java/moe/flinty/oamail/ui/mail/MailSearchViewModel.kt` (lines 67-182)
- Modify: `app/src/androidTest/java/moe/flinty/oamail/ui/TestAppDependencies.kt` (lines 202-235, 482-533)
- Modify: `app/src/androidTest/java/moe/flinty/oamail/integration/LocalArchiveServer.kt` (lines 1118-1135)
- Modify: `app/src/debug/java/moe/flinty/oamail/debug/DebugMockDependencies.kt` (lines 694-805)

**Interfaces:**
- Consumes:
  - From Task 1: `CacheRecovery.reconcileFast`, `CacheRecovery.verifyCommittedObjectsBackground`, `PrefetchStartupBootstrap.bootstrapFast`, `PrefetchStartupBootstrap.completePostBootstrap`.
  - From Task 2: `MailRepository.readAllCachedPage`, `MailRepository.lastSyncedAtMillis`.
  - Existing: `NetworkEligibilityProvider` (`NetworkSnapshot.connected`), `SearchRepository`, `ReadStateStore`, `PrefetchScheduler`, `UiError` / `toUiError()`.
- Produces:
  - `MailSyncStatus.kt`:
    - `enum class SyncTriggerSource { AUTO, MANUAL, NETWORK_RECOVERY }`
    - `sealed interface MailSyncStatus`:
      - `val lastSyncedAtMillis: Long?`
      - `data class Syncing(val source: SyncTriggerSource, override val lastSyncedAtMillis: Long?) : MailSyncStatus`
      - `data class Synced(val syncedAtMillis: Long, val recent: Boolean) : MailSyncStatus` (`override val lastSyncedAtMillis get() = syncedAtMillis`)
      - `data class PartialFailure(val failedCount: Int, override val lastSyncedAtMillis: Long?) : MailSyncStatus`
      - `data class Offline(override val lastSyncedAtMillis: Long?) : MailSyncStatus`
      - `data class AuthRequired(override val lastSyncedAtMillis: Long?) : MailSyncStatus`
      - `data class Error(val error: UiError, override val lastSyncedAtMillis: Long?) : MailSyncStatus`
    - `enum class QuickSearchFallbackReason { OFFLINE, ONLINE_DENIED, USER_SELECTED }`
    - `data class QuickSearchState(val inputText: String = "", val submittedKeywords: String = "", val active: Boolean = false, val scope: SearchScope = SearchScope.ONLINE, val fallbackReason: QuickSearchFallbackReason? = null, val results: List<MailSummary> = emptyList(), val estimatedTotal: Long = 0L, val loading: Boolean = false, val loadingMore: Boolean = false, val endReached: Boolean = true, val error: UiError? = null, val onlineDenied: Boolean = false)`
    - Pure helper `internal fun MailSyncStatus.isEligibleForNetworkAutoRetry(): Boolean` (`true` for `Offline`, `PartialFailure`, and `Error` whose `error.failure` is transient: `Network`, `Server`, `Gateway`, or `RateLimited` — strictly `false` for `AuthRequired`, `ServerTls`, `ClientTlsUncertain`, `CapabilityDenied`, `Redirect`, `KeyUnavailable`, `Syncing`, `Synced`).
  - `AppDependencies`:
    - adds `val networkEligibilityProvider: NetworkEligibilityProvider`.
    - adds `suspend fun startSession(triggerAppStart: Boolean = true): SessionStamp? = bootstrap(triggerAppStart)` (default implementation keeps existing test/debug fakes source-compatible).
  - `AppContainer`:
    - `override val networkEligibilityProvider: NetworkEligibilityProvider`
    - `startupBootstrap` passes `reconcileCacheRecoveryFast = { storageRuntime.getOrOpen(it).recovery.reconcileFast(it) }` and `verifyCommittedObjectsBackground = { storageRuntime.getOrOpen(it).recovery.verifyCommittedObjectsBackground(it) }`.
    - `override suspend fun startSession(triggerAppStart: Boolean): SessionStamp?`: executes `startupBootstrap.bootstrapFast()` and, when non-null `stamp` is returned, launches `applicationScope.launch { runCatching { startupBootstrap.completePostBootstrap(stamp, triggerAppStart) } }` (returning `stamp` immediately to unblock `Connected`). Keep `bootstrap(triggerAppStart: Boolean)` calling `startupBootstrap.bootstrap(triggerAppStart)` for callers/tests expecting full synchronous bootstrap.
  - `MailListUiState`: retains existing fields (`items`, `previews`, `loading`, `loadingMore`, `initialized`, `partialSources`, `orderingComplete`, `endReached`, `error`, `offline`, `query`) so `MailListScreen.kt` compiles cleanly before Task 4, and adds:
    - `val syncStatus: MailSyncStatus = MailSyncStatus.Syncing(SyncTriggerSource.AUTO, lastSyncedAtMillis = null)`
    - `val loadMoreError: UiError? = null`
    - `val quickSearch: QuickSearchState = QuickSearchState()`
  - `MailListViewModel`:
    - Constructor keeps existing 5 params first and adds defaulted params:
      `searchRepository: SearchRepository? = null`,
      `networkEligibilityProvider: NetworkEligibilityProvider? = null`,
      `sessionFlow: StateFlow<SessionStamp?>? = null`,
      `sharedOnlineDenied: MutableStateFlow<Boolean> = MutableStateFlow(false)`,
      `clockMillis: () -> Long = System::currentTimeMillis`,
      `recentSyncDurationMillis: Long = 2_500L`,
      `networkRetryDebounceMillis: Long = 800L`.
    - Public actions: `refresh()`, `retryFailedSources()`, `setQuery(query: ListQuery)`, `loadNext()`, `dismissLoadMoreError()`, `updateQuickSearchInput(text: String)`, `submitQuickSearch()`, `switchQuickSearchScope(scope: SearchScope)`, `retryQuickSearch()`, `refreshQuickSearch()`, `loadMoreQuickSearch()`, `exitQuickSearch()`.
    - State rules:
      1. Cold start & `setQuery`: read `mailRepository.lastSyncedAtMillis()` (once on init) and `mailRepository.readAllCachedPage(query, 50, 0)`. If non-empty, publish immediately with `initialized = true` and `usingCachedPaging = true`; if empty, keep `initialized = false` until sync settles. Never clear non-empty `items` on any sync failure (`Network`, `Server`, `Gateway`, `ServerTls`, `ClientTlsUncertain`, `RateLimited`, `Authentication`, `CapabilityDenied`).
      2. After full sync succeeds: transition to `Synced(now, recent = true)`, launch 2.5s timer decaying to `Synced(now, recent = false)`. If `window.failedSources.isNotEmpty()`, transition to `PartialFailure(window.failedSources.size, lastSyncedAtMillis)`.
      3. Network recovery observer: track `wasConnected: Boolean?`; ONLY on `false -> true` edge of `snapshot.connected` (ignoring `validated`), debounce `networkRetryDebounceMillis`, re-check `syncStatus.isEligibleForNetworkAutoRetry()`, and run `retryFailedSources()` if `PartialFailure` else silent `reload(..., source = NETWORK_RECOVERY)` (never triggers `PrefetchScheduler`).
      4. `sessionFlow` observer: when same `identity` emits higher `epoch`, reset `sharedOnlineDenied.value = false`, and if `syncStatus is AuthRequired || syncStatus is Error`, trigger silent `reload(..., source = AUTO)`.
      5. Inline quick search: `updateQuickSearchInput` updates text only (zero network calls); `submitQuickSearch` trims input (if blank: if active, exit search; else no-op); if `syncStatus is Offline` or `onlineDenied`, runs `SearchScope.LOCAL_CACHE` with explicit `QuickSearchFallbackReason`; if `ONLINE` throws `Network` or `CapabilityDenied`, auto-falls back to `SearchScope.LOCAL_CACHE` with explicit `QuickSearchFallbackReason` (setting `sharedOnlineDenied.value = true` on 403); if `ONLINE` throws 5xx/401/TLS/429, keeps `error` + explicit Retry/Local actions without silent fallback. `exitQuickSearch()` cancels in-flight `quickSearchJob`, clears quick-search state, and if `query` changed while searching, refreshes browse list for the updated `query`. `setQuery()` while `quickSearch.active` updates `query`, marks browse list dirty, and re-runs quick search in its current `scope` (never escalating `LOCAL_CACHE` to `ONLINE`). `refreshQuickSearch()` re-runs quick search without calling `PrefetchScheduler`.
  - `MailSearchViewModel`:
    - Constructor keeps existing 3 params first and adds defaulted params:
      `initialForm: SearchForm = SearchForm()`,
      `sharedOnlineDenied: MutableStateFlow<Boolean>? = null`.
    - Initializes `SearchUiState(query = initialForm, onlineDenied = sharedOnlineDenied?.value == true)` and syncs `onlineDenied` bidirectionally with `sharedOnlineDenied`.
  - Fakes (`TestAppDependencies`, `LocalArchiveServer`, `DebugMockDependencies`): implement `networkEligibilityProvider`, `readAllCachedPage`, and `lastSyncedAtMillis` (with controllable `FakeNetworkEligibilityProvider` in `TestAppDependencies`).

- [ ] **Step 1: Write failing JVM unit tests in `app/src/test/java/moe/flinty/oamail/ui/MailListViewModelTest.kt`**
  - Cover all critical behaviors with `StandardTestDispatcher` + fake `MailRepository`, `SearchRepository`, `ReadStateStore`, `PrefetchScheduler`, `NetworkEligibilityProvider`:
    1. `coldStartRendersAllCachedRowsImmediatelyBeforeSlowRemoteSyncAndDecaysRecentBadgeAfter2500ms` (verifies `initialized == true` on cached rows while remote refresh is suspended, `Syncing -> Synced(recent = true)` on completion, and `Synced(recent = false)` after `advanceTimeBy(2_500)`).
    2. `emptyCacheFirstConnectStaysUninitializedUntilSyncCompletesOrFails`.
    3. `offlineColdStartShowsAllCachedRowsAndPaginatesWithoutClearing` (verifies `lastSyncedAtMillis` seeded from cache, `Offline` status on `AppFailure.Network`, `items` preserved, and `loadNext()` paginates `readAllCachedPage` at `offset = 50` without invoking online `loadNext()`).
    4. `allNonNetworkErrorsPreserveCachedListAndMapToExpectedSyncStatus` (`Server`, `Gateway`, `ServerTls`, `ClientTlsUncertain`, `RateLimited`, `Authentication` -> `AuthRequired`, `CapabilityDenied` -> `Error`, none clear `items`).
    5. `partialFailureRetryUsesRetryFailedNotFullRefreshAndAutoRecoversOnConnectedEdge`.
    6. `authRequiredNeverAutoRetriesOnNetworkRecoveryButRecoversOnSessionEpochRotation`.
    7. `networkRecoveryUsesConnectedNotValidatedAndDebounces` (`connected = true, validated = false` triggers after 800ms; rapid disconnect within 800ms cancels retry; initial `connected = true` emission does NOT trigger duplicate sync).
    8. `inlineQuickSearchNeverSearchesWhileTypingAndExplicitlyLabelsLocalFallback` (verifies typing fires 0 calls, blank submit fires 0 calls, offline & 403 auto-fallback sets `scope = LOCAL_CACHE` + `fallbackReason`, 5xx/401 sets `error` without silent local fallback).
    9. `clearOrExitCancelsInFlightQuickSearchWithoutResurrectingResults`.
    10. `filterChangeDuringQuickSearchRequeriesInCurrentScopeWithoutEscalatingLocalToOnline` and `refreshQuickSearchDoesNotTriggerPrefetchScheduler`.
    11. `mailSearchViewModelConsumesInitialFormAndSharesOnlineDeniedState`.

- [ ] **Step 2: Run `MailListViewModelTest` to verify RED**
  - Run: `.\gradlew.bat :app:testDebugUnitTest --tests "moe.flinty.oamail.ui.MailListViewModelTest"`
  - Expected: FAIL with unresolved references (`MailSyncStatus`, `QuickSearchState`, new `MailListViewModel` methods).

- [ ] **Step 3: Create `MailSyncStatus.kt` and update `AppDependencies.kt` & `AppContainer.kt`**
  - Implement `MailSyncStatus`, `SyncTriggerSource`, `QuickSearchState`, `QuickSearchFallbackReason`, and `isEligibleForNetworkAutoRetry()` in `MailSyncStatus.kt`.
  - Add `val networkEligibilityProvider: NetworkEligibilityProvider` to `AppDependencies.kt`.
  - Update `AppContainer.kt` (`override val networkEligibilityProvider`, `startupBootstrap` fast/background lambdas, `startSession` using `bootstrapFast()` + `applicationScope` `completePostBootstrap()`).

- [ ] **Step 4: Implement `MailListViewModel.kt`, `MailSearchViewModel.kt`, and update test/debug fakes**
  - Refactor `MailListViewModel.kt` to implement the full cache-first, `MailSyncStatus`, auto-retry, epoch-recovery, and inline quick-search state machine while keeping existing constructor/state compatibility for `MailListScreen.kt`.
  - Update `MailSearchViewModel.kt` with `initialForm` and `sharedOnlineDenied`.
  - Update `TestAppDependencies.kt`, `LocalArchiveServer.kt`, and `DebugMockDependencies.kt` to satisfy `AppDependencies` and `FakeMailRepository.readAllCachedPage` / `lastSyncedAtMillis`.

- [ ] **Step 5: Verify Task 3 builds and passes all JVM unit tests + androidTest compilation**
  - Run: `.\gradlew.bat :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin`
  - Expected: PASS (0 failures, BUILD SUCCESSFUL).

- [ ] **Step 6: Commit Task 3**
  ```bash
  git add app/src/main/java/moe/flinty/oamail/ui/mail/MailSyncStatus.kt app/src/main/java/moe/flinty/oamail/ui/AppDependencies.kt app/src/main/java/moe/flinty/oamail/core/AppContainer.kt app/src/main/java/moe/flinty/oamail/ui/mail/MailListViewModel.kt app/src/main/java/moe/flinty/oamail/ui/mail/MailSearchViewModel.kt app/src/test/java/moe/flinty/oamail/ui/MailListViewModelTest.kt app/src/androidTest/java/moe/flinty/oamail/ui/TestAppDependencies.kt app/src/androidTest/java/moe/flinty/oamail/integration/LocalArchiveServer.kt app/src/debug/java/moe/flinty/oamail/debug/DebugMockDependencies.kt
  git commit -m "feat(mail): add cache-first MailListViewModel, MailSyncStatus auto-retry, and quick search state"
  ```

---

### Task 4 (Wave 2B): Vector Drawables, `MailSyncStatusSheet`, Inline Search Bar, Advanced Search Button, `OAMailApp` Handoff & UI Tests

**Files:**
- Create: `app/src/main/res/drawable/ic_cloud_sync.xml`
- Create: `app/src/main/res/drawable/ic_cloud_done.xml`
- Create: `app/src/main/res/drawable/ic_cloud_off.xml`
- Create: `app/src/main/res/drawable/ic_cloud_alert.xml`
- Create: `app/src/main/res/drawable/ic_close.xml`
- Create: `app/src/main/res/drawable/ic_tune.xml`
- Create: `app/src/main/res/drawable/ic_arrow_drop_down.xml`
- Create: `app/src/main/java/moe/flinty/oamail/ui/mail/MailSyncStatusSheet.kt`
- Modify: `app/src/main/res/values/strings.xml`
- Modify: `app/src/main/java/moe/flinty/oamail/ui/OAMailApp.kt` (lines 108-210)
- Modify: `app/src/main/java/moe/flinty/oamail/ui/mail/MailListScreen.kt` (lines 107-665)
- Modify: `app/src/main/java/moe/flinty/oamail/ui/mail/MailSearchScreen.kt` (lines 84-225)
- Test: `app/src/test/java/moe/flinty/oamail/ui/UiLogicTest.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/ui/MailListTest.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/ui/AccessibilityTest.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/ui/MailSearchTest.kt`
- Test: `app/src/androidTest/java/moe/flinty/oamail/ui/PredictiveBackTest.kt`

**Interfaces:**
- Consumes: `MailSyncStatus`, `QuickSearchState`, `QuickSearchFallbackReason`, `MailListViewModel`, `MailSearchViewModel`, `SearchForm` from Task 3; `SettingCategory.iconColors(darkTheme)` and `isDarkSettingsScheme(scheme)` from `SettingsColors.kt`; `MailListHeaderScrollState`, `MailFilterSheet`, `MailRow`, `mailSearchBarContainerColor()`.
- Produces:
  - 7 Material-style 24dp `@android:color/white` tinted Vector Drawables (`ic_cloud_sync`, `ic_cloud_done`, `ic_cloud_off`, `ic_cloud_alert`, `ic_close`, `ic_tune`, `ic_arrow_drop_down`).
  - `SessionScope` (`OAMailApp.kt`):
    - `val onlineSearchDenied: MutableStateFlow<Boolean> = MutableStateFlow(false)`
    - `fun stageSearchPrefill(form: SearchForm)` / `fun consumeSearchPrefill(): SearchForm?` (strictly in-memory; cleared in `SessionScope.clear()`, never written to `AppNavigationState.saver`).
  - `MailSyncStatusSheet.kt`:
    - `internal data class SyncBadgeColors(val container: Color, val content: Color)`
    - `internal fun syncStatusBadgeColors(status: MailSyncStatus, scheme: ColorScheme): SyncBadgeColors` (pure JVM-testable helper reusing `SettingCategory.PREFETCH.iconColors` for `Synced(recent=true)` and `SettingCategory.STORAGE.iconColors` for `PartialFailure` / `Offline`).
    - `internal fun formatRelativeSyncTime(resources: Resources, syncedAtMillis: Long?, nowMillis: Long = System.currentTimeMillis()): String` (formats「刚刚」「N 分钟前」「N 小时前」/ full date /「尚未完成同步」).
    - `@Composable internal fun MailSyncStatusButton(status: MailSyncStatus, onClick: () -> Unit, modifier: Modifier = Modifier)`: `48dp` touch target (`testTag("mail-sync-status-button")`, `Role.Button`, descriptive `contentDescription`/`stateDescription`), `38dp` circular tonal container, lightweight `CircularProgressIndicator` ring during `Syncing`, smooth M3E `AnimatedContent` transition across states.
    - `@Composable internal fun MailSyncStatusSheet(status: MailSyncStatus, onSyncNow: () -> Unit, onRetryFailedSources: () -> Unit, onOpenConnectionSettings: () -> Unit, onDismiss: () -> Unit)`: compact `ModalBottomSheet` (`testTag("mail-sync-status-sheet")`) showing icon + status title + relative last-sync time + redacted detail copy + state-specific buttons (`PartialFailure`: primary「重试失败来源」+ secondary「全部重新同步」; `AuthRequired`: primary「前往连接设置」+ secondary「重试」; others: primary「立即同步」disabled while `Syncing`).
  - `MailListScreen.kt`:
    - Header top `Row`: left `OA Mail` + clickable `全部邮件 ▾` / `所选来源 ▾` / `按邮箱筛选 ▾` (`testTag("mail-list-title")`, `heightIn(min = 48.dp)`, `Role.Button` + `heading()`, opens `MailFilterSheet`), right `MailSyncStatusButton` (`testTag("mail-sync-status-button")`).
    - Header search `Row(spacedBy(10.dp))`: editable pill `OutlinedTextField` (`testTag("mail-search-bar")`, `RoundedCornerShape(50)`, `heightIn(min = 56.dp)`, `leadingIcon = ic_search`, conditional `48dp` `trailingIcon` `ic_close` with `testTag("mail-search-clear")`, `ImeAction.Search`) + `52dp` `MailAdvancedSearchButton` (`ic_tune`, `contentDescription = "高级搜索"`, `testTag("mail-advanced-search-button")`).
    - Header collapse locked (`canCollapse = false` + `resetExpanded()`) while search is focused or `state.quickSearch.active`.
    - `BackHandler(enabled = searchFocused || state.quickSearch.active)` clears focus, hides keyboard, and exits quick search; disabled when idle.
    - Top banners removed per Scheme A; bottom `LazyColumn` pagination-error retry row shown when `state.loadMoreError != null`.
    - In-place quick-search view (`testTag("mail-search-scope-bar")`, `MailRow(..., markReadEnabled = false)`, `PullToRefreshBox` bound to `refreshQuickSearch` in search mode and `refresh` in browse mode).
    - Empty/error fallback view with explicit 「重试」 (and 「前往连接设置」 on `AuthRequired`) when `state.initialized && state.items.isEmpty()`.
  - `MailSearchScreen.kt`:
    - Consumes `scope.consumeSearchPrefill()` and binds `scope.onlineSearchDenied` in `MailSearchRoute`.
    - `KeyboardActions(onSearch = { submit(state.onlineDenied) })`, mailbox `AddressField` always `enabled = true`, and keyword field trailing `48dp` clear button (`ic_close`, `testTag("search-keywords-clear")`) when `form.keywords.isNotEmpty()`.

- [ ] **Step 1: Add failing JVM tests in `UiLogicTest.kt`**
  - Add `syncStatusBadgeColorsHaveAccessibleContrastInLightAndDark`: assert `syncStatusBadgeColors` returns distinct semantic colors matching `PREFETCH` green (`Synced(recent = true)`), `STORAGE` amber (`PartialFailure`), `errorContainer` (`AuthRequired` / `Error`) with WCAG contrast `>= 4.5:1` for high-emphasis badges in both light and dark `ColorScheme`.
  - Add `sessionScopeSearchPrefillIsOneShotAndNeverSavedInNavigationSaver`: verify `stageSearchPrefill` -> `consumeSearchPrefill()` returns the staged `SearchForm` once then `null`, and `AppNavigationState.saver` contains zero search keyword strings.

- [ ] **Step 2: Run `UiLogicTest` to verify RED**
  - Run: `.\gradlew.bat :app:testDebugUnitTest --tests "moe.flinty.oamail.ui.UiLogicTest"`
  - Expected: FAIL with unresolved references (`syncStatusBadgeColors`, `stageSearchPrefill`).

- [ ] **Step 3: Create the 7 custom vector drawables and add Chinese UI strings in `strings.xml`**
  - Create `ic_cloud_sync.xml`, `ic_cloud_done.xml`, `ic_cloud_off.xml`, `ic_cloud_alert.xml`, `ic_close.xml`, `ic_tune.xml`, `ic_arrow_drop_down.xml` in `app/src/main/res/drawable/` (24dp viewport, `@android:color/white` fill matching `ic_filter.xml`).
  - Add strings in `app/src/main/res/values/strings.xml` for sync icon descriptions, sync sheet titles/messages/relative timestamps/buttons, quick search placeholder/clear/advanced search/scope bar/fallback reasons, and pagination retry footer.

- [ ] **Step 4: Implement `MailSyncStatusSheet.kt`, update `OAMailApp.kt`, `MailListScreen.kt`, and `MailSearchScreen.kt`**
  - Create `MailSyncStatusSheet.kt` (`SyncBadgeColors`, `syncStatusBadgeColors`, `formatRelativeSyncTime`, `MailSyncStatusButton`, `MailSyncStatusSheet`).
  - Update `SessionScope` in `OAMailApp.kt` with `onlineSearchDenied`, `stageSearchPrefill`, `consumeSearchPrefill`, and clear them in `SessionScope.clear()`, AND update `AppViewModel.init` (`OAMailApp.kt:162-207`) to call `dependencies.startSession(triggerAppStart = true)` instead of blocking on `dependencies.bootstrap(...)`.
  - Update `MailListScreen.kt` with the new header (`mail-list-title` clickable dropdown + `mail-sync-status-button`, inline `OutlinedTextField` `mail-search-bar` + `mail-search-clear`, `mail-advanced-search-button`), `BackHandler`, Scheme A banner removal, bottom load-more error retry, in-place quick-search list + `mail-search-scope-bar`, and `MailSyncStatusSheet` wiring (`AuthRequired` -> `navigation.push(AppRoute.ConnectionEditor)`).
  - Update `MailSearchScreen.kt` for prefill consumption, shared `onlineDenied`, IME Search fix, unlocked mailbox field, and keyword clear button.

- [ ] **Step 5: Update and expand Compose instrumentation tests (`MailListTest`, `AccessibilityTest`, `MailSearchTest`, `PredictiveBackTest`)**
  - `MailListTest.kt`:
    - Migrate filter-opening interactions from `mail-filter-button` to `mail-list-title`; replace `filterIconButtonSitsBesideSearchBarOpensSheetAndReflectsActiveState` with tests verifying `mail-advanced-search-button` beside `mail-search-bar` AND clickable `mail-list-title` opening `MailFilterSheet` + active chips + clear.
    - Replace old top-banner assertions in `offlineStartupShowsCachedMailWithOneLightHint`, `failedRefreshKeepsShownList`, `partialSourcesAreAnnouncedNotHidden` with assertions verifying NO top banner is inserted, cached list stays displayed, and clicking `mail-sync-status-button` opens `mail-sync-status-sheet` showing the redacted status/reason and action button (`重试失败来源` for `PartialFailure`, `立即同步` for `Offline`/`Error`, `前往连接设置` for `AuthRequired`).
    - Add `offlineColdStartShowsCachedListAndSyncStatusSheet` and `inlineQuickSearchExplicitSubmitShowsScopeBarAndLocalFallbackLabel` (verifying typing does not fire search, IME submit fires once, local fallback explicitly displays `仅搜索本机缓存`, and `mail-search-clear` returns to browse list).
  - `AccessibilityTest.kt`:
    - Replace `mail-filter-button` checks with `mail-advanced-search-button` and add `mailHeaderSearchAndSyncControlsStayNonOverlappingAtDoubleFontScale` asserting `>= 48dp` touch targets for `mail-list-title`, `mail-sync-status-button`, `mail-search-bar`, `mail-search-clear` (when text present), and `mail-advanced-search-button`, non-overlapping bounds, and `mail-search-bar` width `>= 120dp` at `fontScale = 2.0f`.
  - `MailSearchTest.kt`:
    - Update `searchThenDetailThenBackKeepsResults` to click `mail-advanced-search-button`.
    - Add `homeKeywordAndFiltersPrefillAdvancedSearchWithoutAutoSubmitting` and `onlineDeniedKeepsMailboxEditableAndRoutesImeSearchToLocal`.
  - `PredictiveBackTest.kt`:
    - Update existing tests that opened `MailSearch` via `onNodeWithText("搜索邮件")` to use `onNodeWithTag("mail-advanced-search-button")`.
    - Add `inlineQuickSearchBackExitsSearchAndRestoresIdleRootBackPassthrough` verifying Back exits active quick search back to inbox and returns `hasEnabledBackCallbacks() == false` on idle Mail root.

- [ ] **Step 6: Verify Task 4 builds and passes all unit tests + instrumentation compilation + debug APK**
  - Run: `.\gradlew.bat :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin :app:assembleDebug`
  - Expected: PASS (0 failures, BUILD SUCCESSFUL).

- [ ] **Step 7: Commit Task 4**
  ```bash
  git add app/src/main/res/drawable/ic_cloud_sync.xml app/src/main/res/drawable/ic_cloud_done.xml app/src/main/res/drawable/ic_cloud_off.xml app/src/main/res/drawable/ic_cloud_alert.xml app/src/main/res/drawable/ic_close.xml app/src/main/res/drawable/ic_tune.xml app/src/main/res/drawable/ic_arrow_drop_down.xml app/src/main/res/values/strings.xml app/src/main/java/moe/flinty/oamail/ui/mail/MailSyncStatusSheet.kt app/src/main/java/moe/flinty/oamail/ui/OAMailApp.kt app/src/main/java/moe/flinty/oamail/ui/mail/MailListScreen.kt app/src/main/java/moe/flinty/oamail/ui/mail/MailSearchScreen.kt app/src/test/java/moe/flinty/oamail/ui/UiLogicTest.kt app/src/androidTest/java/moe/flinty/oamail/ui/MailListTest.kt app/src/androidTest/java/moe/flinty/oamail/ui/AccessibilityTest.kt app/src/androidTest/java/moe/flinty/oamail/ui/MailSearchTest.kt app/src/androidTest/java/moe/flinty/oamail/ui/PredictiveBackTest.kt
  git commit -m "feat(ui): add inline quick search, advanced search button, and Google Photos-style sync status"
  ```

---

## Final Integration Verification

After Wave 2B merges:
- [ ] Run full JVM unit test suite: `.\gradlew.bat :app:testDebugUnitTest`
- [ ] Compile instrumentation tests and debug APK: `.\gradlew.bat :app:compileDebugAndroidTestKotlin :app:assembleDebug`
- [ ] If an Android emulator/device is attached, run the affected instrumentation suites:
  - `.\gradlew.bat :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=moe.flinty.oamail.cache.CacheRecoveryTest,moe.flinty.oamail.cache.PhysicalBudgetTest,moe.flinty.oamail.mail.LocalSearchTest,moe.flinty.oamail.prefetch.PrefetchSchedulerTest,moe.flinty.oamail.integration.ProcessRecoveryTest,moe.flinty.oamail.ui.MailListTest,moe.flinty.oamail.ui.AccessibilityTest,moe.flinty.oamail.ui.MailSearchTest,moe.flinty.oamail.ui.PredictiveBackTest`
- [ ] Confirm `git status` is clean, no Room schema JSON files were altered, and `app/gradle.lockfile` is untouched.
