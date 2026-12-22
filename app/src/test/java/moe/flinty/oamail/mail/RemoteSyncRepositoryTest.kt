package moe.flinty.oamail.mail

import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteSyncRepositoryTest {
    private val identity = IdentityKey("https://archive.example/api/v1/", "u1")
    private val stamp = SessionStamp(identity, 1L)

    @Test
    fun filtersOutPausedFileImportsJournalingAndUnauthenticatedSources() = runBlocking {
        val initialSources = listOf(
            source("live-active", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:00:00Z"),
            source("live-error", provider = "GOOGLE_WORKSPACE", status = "ERROR", finishedAt = "2026-12-21T10:00:00Z"),
            source("live-legacy", provider = null, status = null, finishedAt = null),
            source("skip-paused", provider = "generic_imap", status = "paused"),
            source("skip-pst", provider = "pst_import", status = "active"),
            source("skip-eml", provider = "eml_import", status = "imported"),
            source("skip-mbox", provider = "mbox_import", status = "error"),
            source("skip-smtp", provider = "smtp_journaling", status = "active"),
            source("skip-pending", provider = "microsoft_365", status = "pending_auth"),
            source("skip-auth-success", provider = "oauth_mailbox", status = "auth_success"),
            source("skip-partial", provider = "jmap", status = "partially_active"),
            source("skip-imported", provider = "generic_imap", status = "imported"),
        )
        val completedSources = initialSources.map { s ->
            when (s.id) {
                "live-active", "live-error", "live-legacy" -> s.copy(
                    status = "active",
                    lastSyncFinishedAt = "2026-12-21T10:01:00Z",
                )
                else -> s
            }
        }

        val triggeredIds = CopyOnWriteArrayList<String>()
        var sourcesCall = 0
        val newMail = sampleMail("m-otp", "live-active", Instant.parse("2026-12-21T10:00:55Z"))
        val progressEvents = mutableListOf<RemotePullProgress>()

        val repo = createRepository(
            onSources = {
                sourcesCall++
                if (sourcesCall == 1) initialSources else completedSources
            },
            onTrigger = { id ->
                triggeredIds += id
                TriggerSourceSyncOutcome.Accepted
            },
            onPage = { sourceId, page, limit ->
                if (sourceId == "live-active" && page == 1) {
                    ArchivePage(listOf(newMail), total = 1L, page = 1, limit = limit)
                } else {
                    ArchivePage(emptyList(), total = 0L, page = page, limit = limit)
                }
            },
        )

        val listFlow = repo.list(ListQuery())
        val result = repo.pullNewEmails(ListQuery()) { progressEvents += it }

        assertEquals(setOf("live-active", "live-error", "live-legacy"), triggeredIds.toSet())
        assertEquals(3, triggeredIds.size)
        assertEquals(RemotePullStatus.COMPLETED, result.status)
        assertEquals(3, result.triggeredCount)
        assertEquals(0, result.alreadySyncingCount)
        assertEquals(3, result.completedCount)
        assertEquals(0, result.failedTriggerCount)
        assertEquals(9, result.skippedCount)
        assertTrue(result.localRefreshSucceeded)
        assertEquals(0, result.localPartialSources)
        assertNull(result.failure)
        assertEquals(listOf("m-otp"), listFlow.first().items.map { it.key.id })
        assertEquals(
            listOf(
                RemotePullPhase.LOADING_SOURCES,
                RemotePullPhase.TRIGGERING_SOURCES,
                RemotePullPhase.WAITING_REMOTE_SYNC,
                RemotePullPhase.WAITING_REMOTE_SYNC,
                RemotePullPhase.REFRESHING_MAILS,
            ),
            progressEvents.map { it.phase },
        )
    }

    @Test
    fun alreadySyncingSourceIsNotRetriggeredButWatchedUntilCompletionAndRefreshed() = runBlocking {
        val pollSnapshots = ArrayDeque(
            listOf(
                // Step 1 initial load: both syncing / importing
                listOf(
                    source("s-syncing", provider = "generic_imap", status = "syncing", finishedAt = "2026-12-21T10:00:00Z"),
                    source("s-importing", provider = "jmap", status = "importing", finishedAt = null),
                ),
                // Poll 1: s-syncing still syncing, s-importing finished
                listOf(
                    source("s-syncing", provider = "generic_imap", status = "syncing", finishedAt = "2026-12-21T10:00:00Z"),
                    source("s-importing", provider = "jmap", status = "active", finishedAt = null),
                ),
                // Poll 2: s-syncing transitioned back to active
                listOf(
                    source("s-syncing", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:00:00Z"),
                    source("s-importing", provider = "jmap", status = "active", finishedAt = null),
                ),
            ),
        )
        val triggeredIds = CopyOnWriteArrayList<String>()
        val freshMail = sampleMail("m-arrived", "s-syncing", Instant.parse("2026-12-21T10:02:00Z"))

        val repo = createRepository(
            onSources = {
                pollSnapshots.removeFirstOrNull() ?: listOf(
                    source("s-syncing", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:00:00Z"),
                    source("s-importing", provider = "jmap", status = "active", finishedAt = null),
                )
            },
            onTrigger = { id ->
                triggeredIds += id
                TriggerSourceSyncOutcome.Accepted
            },
            onPage = { sourceId, page, limit ->
                if (sourceId == "s-syncing" && page == 1) {
                    ArchivePage(listOf(freshMail), total = 1L, page = 1, limit = limit)
                } else {
                    ArchivePage(emptyList(), total = 0L, page = page, limit = limit)
                }
            },
        )

        val listFlow = repo.list(ListQuery())
        val result = repo.pullNewEmails(ListQuery())

        assertTrue("Already syncing/importing sources must never be triggered", triggeredIds.isEmpty())
        assertEquals(RemotePullStatus.COMPLETED, result.status)
        assertEquals(0, result.triggeredCount)
        assertEquals(2, result.alreadySyncingCount)
        assertEquals(2, result.completedCount)
        assertEquals(0, result.failedTriggerCount)
        assertTrue(result.localRefreshSucceeded)
        assertEquals(listOf("m-arrived"), listFlow.first().items.map { it.key.id })
    }

    @Test
    fun mergeGroupRootCascadeSuppressesDuplicateChildTriggerAndNonTriggeredRootsAllowDirectChildTrigger() = runBlocking {
        val initialSources = listOf(
            // Group 1: active root -> cascades to active & error children, ignores paused & pst_import children
            source("root-ok", provider = "google_workspace", status = "active", finishedAt = "2026-12-21T10:00:00Z"),
            source("child-cascade-active", provider = "generic_imap", status = "active", mergedIntoId = "root-ok", finishedAt = "2026-12-21T10:00:00Z"),
            source("child-cascade-error", provider = "jmap", status = "error", mergedIntoId = "root-ok", finishedAt = "2026-12-21T10:00:00Z"),
            source("child-cascade-paused", provider = "generic_imap", status = "paused", mergedIntoId = "root-ok"),
            source("child-cascade-pst", provider = "pst_import", status = "active", mergedIntoId = "root-ok"),

            // Group 2: paused root -> live child must be triggered directly
            source("root-paused", provider = "google_workspace", status = "paused"),
            source("child-of-paused", provider = "generic_imap", status = "active", mergedIntoId = "root-paused", finishedAt = "2026-12-21T10:00:00Z"),

            // Group 3: pst_import root -> live child must be triggered directly
            source("root-pst", provider = "pst_import", status = "imported"),
            source("child-of-pst", provider = "oauth_mailbox", status = "error", mergedIntoId = "root-pst", finishedAt = "2026-12-21T10:00:00Z"),

            // Group 4: active root returns 403 -> live child must still be triggered directly
            source("root-forbidden", provider = "microsoft_365", status = "active", finishedAt = "2026-12-21T10:00:00Z"),
            source("child-of-forbidden", provider = "generic_imap", status = "active", mergedIntoId = "root-forbidden", finishedAt = "2026-12-21T10:00:00Z"),
        )

        val poll1 = initialSources.map { s ->
            when (s.id) {
                "root-ok", "child-cascade-active", "child-of-paused", "child-of-pst", "child-of-forbidden" ->
                    s.copy(status = "active", lastSyncFinishedAt = "2026-12-21T10:02:00Z")
                // child-cascade-error still syncing on poll 1 to confirm cascaded children are watched!
                "child-cascade-error" -> s.copy(status = "syncing")
                else -> s
            }
        }
        val poll2 = poll1.map { s ->
            if (s.id == "child-cascade-error") {
                s.copy(status = "active", lastSyncFinishedAt = "2026-12-21T10:02:05Z")
            } else {
                s
            }
        }

        val snapshots = ArrayDeque(listOf(initialSources, poll1, poll2))
        val triggeredIds = CopyOnWriteArrayList<String>()

        val repo = createRepository(
            onSources = { snapshots.removeFirstOrNull() ?: poll2 },
            onTrigger = { id ->
                triggeredIds += id
                if (id == "root-forbidden") {
                    TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.PERMISSION_DENIED)
                } else {
                    TriggerSourceSyncOutcome.Accepted
                }
            },
        )

        val result = repo.pullNewEmails(ListQuery())

        assertEquals(
            setOf("root-ok", "root-forbidden", "child-of-paused", "child-of-pst", "child-of-forbidden"),
            triggeredIds.toSet(),
        )
        assertFalse("Cascaded active child must not be triggered directly", "child-cascade-active" in triggeredIds)
        assertFalse("Cascaded error child must not be triggered directly", "child-cascade-error" in triggeredIds)
        assertFalse("Paused child must not be triggered", "child-cascade-paused" in triggeredIds)
        assertFalse("PST child must not be triggered", "child-cascade-pst" in triggeredIds)
        assertEquals(RemotePullStatus.COMPLETED_PARTIAL, result.status)
        // Watched & completed: root-ok, child-cascade-active, child-cascade-error, child-of-paused, child-of-pst, child-of-forbidden
        assertEquals(6, result.triggeredCount)
        assertEquals(6, result.completedCount)
        assertEquals(1, result.failedTriggerCount) // root-forbidden
        assertEquals(4, result.skippedCount) // child-cascade-paused, child-cascade-pst, root-paused, root-pst
        assertTrue(result.localRefreshSucceeded)
    }

    @Test
    fun fastCompletionDetectedViaLastSyncFinishedAtEvenWithoutObservingSyncingStatus() = runBlocking {
        val snapshots = ArrayDeque(
            listOf(
                // Step 1 baseline
                listOf(
                    source("s1", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:00:00Z"),
                ),
                // Poll 1: still active with equivalent instant formatted with .000Z -> must NOT complete yet!
                listOf(
                    source("s1", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:00:00.000Z"),
                ),
                // Poll 2: active -> syncing -> active happened between ticks; lastSyncFinishedAt advanced!
                listOf(
                    source("s1", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:00:02Z"),
                ),
            ),
        )
        val pollCalls = AtomicInteger(0)
        val repo = createRepository(
            onSources = {
                pollCalls.incrementAndGet()
                snapshots.removeFirstOrNull() ?: listOf(
                    source("s1", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:00:02Z"),
                )
            },
            onTrigger = { TriggerSourceSyncOutcome.Accepted },
        )

        val result = repo.pullNewEmails(ListQuery())

        assertEquals(RemotePullStatus.COMPLETED, result.status)
        assertEquals(1, result.triggeredCount)
        assertEquals(1, result.completedCount)
        // 1 initial load + 2 polls + 1 final refresh sources call = 4
        assertEquals(4, pollCalls.get())
    }

    @Test
    fun progressiveIntermediateRefreshUpdatesListWhileSlowSourceContinuesSyncing() = runBlocking {
        val snapshots = ArrayDeque(
            listOf(
                // Step 1 initial
                listOf(
                    source("fast", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:00:00Z"),
                    source("slow", provider = "google_workspace", status = "active", finishedAt = "2026-12-21T10:00:00Z"),
                ),
                // Poll 1 (t=1200): fast finished, slow still syncing (< 3500ms -> no intermediate refresh yet)
                listOf(
                    source("fast", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:00:01Z"),
                    source("slow", provider = "google_workspace", status = "syncing", finishedAt = "2026-12-21T10:00:00Z"),
                ),
                // Poll 2 (t=2700): slow still syncing (< 3500ms)
                listOf(
                    source("fast", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:00:01Z"),
                    source("slow", provider = "google_workspace", status = "syncing", finishedAt = "2026-12-21T10:00:00Z"),
                ),
                // Poll 3 (t=4200): slow still syncing (>= 3500ms -> intermediate refresh fires!)
                listOf(
                    source("fast", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:00:01Z"),
                    source("slow", provider = "google_workspace", status = "syncing", finishedAt = "2026-12-21T10:00:00Z"),
                ),
                // Intermediate refresh's internal api.sources() call
                listOf(
                    source("fast", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:00:01Z"),
                    source("slow", provider = "google_workspace", status = "syncing", finishedAt = "2026-12-21T10:00:00Z"),
                ),
                // Poll 4 (t=5700): slow finished!
                listOf(
                    source("fast", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:00:01Z"),
                    source("slow", provider = "google_workspace", status = "active", finishedAt = "2026-12-21T10:00:05Z"),
                ),
            ),
        )
        val fastMail = sampleMail("m-fast-code", "fast", Instant.parse("2026-12-21T10:00:01Z"))
        val slowMail = sampleMail("m-slow-news", "slow", Instant.parse("2026-12-21T10:00:05Z"))
        val fastPageCalls = AtomicInteger(0)
        var slowFinished = false

        val repo = createRepository(
            onSources = {
                val next = snapshots.removeFirstOrNull()
                if (next == null) {
                    slowFinished = true
                    listOf(
                        source("fast", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:00:01Z"),
                        source("slow", provider = "google_workspace", status = "active", finishedAt = "2026-12-21T10:00:05Z"),
                    )
                } else {
                    if (next.first { it.id == "slow" }.status == "active" &&
                        next.first { it.id == "slow" }.lastSyncFinishedAt == "2026-12-21T10:00:05Z"
                    ) {
                        slowFinished = true
                    }
                    next
                }
            },
            onTrigger = { TriggerSourceSyncOutcome.Accepted },
            onPage = { sourceId, page, limit ->
                if (page != 1) {
                    ArchivePage(emptyList(), total = 0L, page = page, limit = limit)
                } else if (sourceId == "fast") {
                    fastPageCalls.incrementAndGet()
                    ArchivePage(listOf(fastMail), total = 1L, page = 1, limit = limit)
                } else {
                    val items = if (slowFinished) listOf(slowMail) else emptyList()
                    ArchivePage(items, total = items.size.toLong(), page = 1, limit = limit)
                }
            },
        )

        val listFlow = repo.list(ListQuery())
        val result = repo.pullNewEmails(ListQuery())

        assertEquals(RemotePullStatus.COMPLETED, result.status)
        assertEquals(2, result.completedCount)
        assertTrue(result.localRefreshSucceeded)
        // Intermediate refresh + final refresh = 2 refreshes of page 1 for "fast"
        assertEquals(2, fastPageCalls.get())
        assertEquals(listOf("m-slow-news", "m-fast-code"), listFlow.first().items.map { it.key.id })
    }

    @Test
    fun mixedPermission403DoesNotShortCircuitAndCompletesOwnSourcesPartially() = runBlocking {
        val sources = listOf(
            source("other-user-source", provider = "google_workspace", status = "active", finishedAt = "2026-12-21T10:00:00Z"),
            source("my-source", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:00:00Z"),
        )
        val afterPoll = listOf(
            source("other-user-source", provider = "google_workspace", status = "active", finishedAt = "2026-12-21T10:00:00Z"),
            source("my-source", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:01:00Z"),
        )
        val triggeredIds = CopyOnWriteArrayList<String>()
        var sourcesCalls = 0
        val repo = createRepository(
            onSources = {
                sourcesCalls++
                if (sourcesCalls == 1) sources else afterPoll
            },
            onTrigger = { id ->
                triggeredIds += id
                if (id == "other-user-source") {
                    TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.PERMISSION_DENIED)
                } else {
                    TriggerSourceSyncOutcome.Accepted
                }
            },
        )

        val result = repo.pullNewEmails(ListQuery())

        assertEquals(listOf("other-user-source", "my-source"), triggeredIds)
        assertEquals(RemotePullStatus.COMPLETED_PARTIAL, result.status)
        assertEquals(1, result.triggeredCount)
        assertEquals(1, result.completedCount)
        assertEquals(1, result.failedTriggerCount)
        assertTrue(result.localRefreshSucceeded)
    }

    @Test
    fun allPermissionDeniedReturnsPermissionDeniedWithoutPollingOrLocalRefresh() = runBlocking {
        val sources = listOf(
            source("s1", provider = "generic_imap", status = "active"),
            source("s2", provider = "google_workspace", status = "active"),
        )
        val sourcesCalls = AtomicInteger(0)
        val pageCalls = AtomicInteger(0)
        val triggeredIds = CopyOnWriteArrayList<String>()
        val repo = createRepository(
            onSources = {
                sourcesCalls.incrementAndGet()
                sources
            },
            onTrigger = { id ->
                triggeredIds += id
                TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.PERMISSION_DENIED)
            },
            onPage = { _, page, limit ->
                pageCalls.incrementAndGet()
                ArchivePage(emptyList(), 0L, page, limit)
            },
        )

        val result = repo.pullNewEmails(ListQuery())

        assertEquals(setOf("s1", "s2"), triggeredIds.toSet())
        assertEquals(RemotePullStatus.PERMISSION_DENIED, result.status)
        assertEquals(0, result.triggeredCount)
        assertEquals(2, result.failedTriggerCount)
        assertFalse(result.localRefreshSucceeded)
        assertEquals(AppFailure.CapabilityDenied, result.failure)
        assertEquals("Should not poll after all triggers denied", 1, sourcesCalls.get())
        assertEquals("Should not run local refresh when all triggers denied", 0, pageCalls.get())
    }

    @Test
    fun authRateLimitedAndOfflineShortCircuitOnProbeWithoutSpammingServer() = runBlocking {
        val sources = listOf(
            source("root-1", provider = "generic_imap", status = "active"),
            source("root-2", provider = "generic_imap", status = "active"),
            source("root-3", provider = "generic_imap", status = "active"),
            source("child-1", provider = "generic_imap", status = "active", mergedIntoId = "root-2"),
        )
        val cases = listOf(
            Triple(
                TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.AUTH_REQUIRED),
                RemotePullStatus.AUTH_REQUIRED,
                AppFailure.Authentication,
            ),
            Triple(
                TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.RATE_LIMITED, retryAfterSeconds = 30L),
                RemotePullStatus.RATE_LIMITED,
                null, // checked as RateLimited instance below
            ),
            Triple(
                TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.OFFLINE),
                RemotePullStatus.OFFLINE,
                AppFailure.Network,
            ),
        )

        for ((probeOutcome, expectedStatus, expectedFailure) in cases) {
            val triggeredIds = CopyOnWriteArrayList<String>()
            val repo = createRepository(
                onSources = { sources },
                onTrigger = { id ->
                    triggeredIds += id
                    probeOutcome
                },
            )

            val result = repo.pullNewEmails(ListQuery())

            assertEquals("Only probe root must be called for $probeOutcome", listOf("root-1"), triggeredIds)
            assertEquals(expectedStatus, result.status)
            assertEquals(0, result.triggeredCount)
            assertEquals(4, result.failedTriggerCount)
            assertFalse(result.localRefreshSucceeded)
            if (expectedStatus == RemotePullStatus.RATE_LIMITED) {
                assertTrue(result.failure is AppFailure.RateLimited)
                assertEquals(Instant.ofEpochMilli(1_700_000_030_000L), (result.failure as AppFailure.RateLimited).retryAt)
            } else {
                assertEquals(expectedFailure, result.failure)
            }
        }
    }

    @Test
    fun triggerConcurrencyStaysBoundedAtThree() = runBlocking {
        val sources = (1..7).map { idx ->
            source("s-$idx", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:00:00Z")
        }
        val completed = sources.map { it.copy(lastSyncFinishedAt = "2026-12-21T10:01:00Z") }
        val inFlight = AtomicInteger(0)
        val peakInFlight = AtomicInteger(0)
        var sourcesCalls = 0

        val repo = createRepository(
            onSources = {
                sourcesCalls++
                if (sourcesCalls == 1) sources else completed
            },
            onTrigger = {
                val active = inFlight.incrementAndGet()
                peakInFlight.accumulateAndGet(active, ::maxOf)
                try {
                    delay(15)
                    TriggerSourceSyncOutcome.Accepted
                } finally {
                    inFlight.decrementAndGet()
                }
            },
        )

        val result = repo.pullNewEmails(ListQuery())

        assertEquals(RemotePullStatus.COMPLETED, result.status)
        assertEquals(7, result.triggeredCount)
        assertTrue("Trigger concurrency must stay <= 3, was ${peakInFlight.get()}", peakInFlight.get() <= 3)
    }

    @Test
    fun timeoutStillRunsFinalLocalRefreshAndReturnsTimedOutRefreshed() = runBlocking {
        val initialSources = listOf(
            source("fast", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:00:00Z"),
            source("stuck", provider = "google_workspace", status = "active", finishedAt = "2026-12-21T10:00:00Z"),
        )
        val pollingSources = listOf(
            source("fast", provider = "generic_imap", status = "active", finishedAt = "2026-12-21T10:01:00Z"),
            source("stuck", provider = "google_workspace", status = "syncing", finishedAt = "2026-12-21T10:00:00Z"),
        )
        var sourcesCalls = 0
        val pageCalls = AtomicInteger(0)
        val fastMail = sampleMail("m-partial", "fast", Instant.parse("2026-12-21T10:01:00Z"))

        val repo = createRepository(
            onSources = {
                sourcesCalls++
                if (sourcesCalls == 1) initialSources else pollingSources
            },
            onTrigger = { TriggerSourceSyncOutcome.Accepted },
            onPage = { sourceId, page, limit ->
                pageCalls.incrementAndGet()
                if (sourceId == "fast" && page == 1) {
                    ArchivePage(listOf(fastMail), total = 1L, page = 1, limit = limit)
                } else {
                    ArchivePage(emptyList(), total = 0L, page = page, limit = limit)
                }
            },
            maxPollWindowMillis = 5_000L,
        )

        val listFlow = repo.list(ListQuery())
        val result = repo.pullNewEmails(ListQuery())

        assertEquals(RemotePullStatus.TIMED_OUT_REFRESHED, result.status)
        assertEquals(2, result.triggeredCount)
        assertEquals(1, result.completedCount)
        assertEquals(0, result.failedTriggerCount)
        assertTrue(result.localRefreshSucceeded)
        assertTrue("Final local refresh must run after timeout", pageCalls.get() >= 2)
        assertEquals(listOf("m-partial"), listFlow.first().items.map { it.key.id })
    }

    @Test
    fun noEligibleSourcesStillRunsBestEffortLocalRefresh() = runBlocking {
        val sources = listOf(
            source("s-smtp", provider = "smtp_journaling", status = "active"),
            source("s-paused", provider = "generic_imap", status = "paused"),
            source("s-pst", provider = "pst_import", status = "imported"),
        )
        val triggeredIds = CopyOnWriteArrayList<String>()
        val pushedMail = sampleMail("m-smtp-push", "s-smtp", Instant.parse("2026-12-21T10:05:00Z"))
        val repo = createRepository(
            onSources = { sources },
            onTrigger = { id ->
                triggeredIds += id
                TriggerSourceSyncOutcome.Accepted
            },
            onPage = { sourceId, page, limit ->
                if (sourceId == "s-smtp" && page == 1) {
                    ArchivePage(listOf(pushedMail), total = 1L, page = 1, limit = limit)
                } else {
                    ArchivePage(emptyList(), total = 0L, page = page, limit = limit)
                }
            },
        )

        val listFlow = repo.list(ListQuery())
        val result = repo.pullNewEmails(ListQuery())

        assertTrue(triggeredIds.isEmpty())
        assertEquals(RemotePullStatus.NO_ELIGIBLE_SOURCES, result.status)
        assertEquals(0, result.triggeredCount)
        assertEquals(3, result.skippedCount)
        assertTrue(result.localRefreshSucceeded)
        assertEquals(listOf("m-smtp-push"), listFlow.first().items.map { it.key.id })
    }

    @Test
    fun loadingAndPollingAuthFailuresMapToAuthRequiredAndCancellationAndStaleSessionPropagate(): Unit = runBlocking {
        // Step 1 401 -> AUTH_REQUIRED
        val authRepo = createRepository(
            onSources = { throw AppFailureException(AppFailure.Authentication) },
            onTrigger = { TriggerSourceSyncOutcome.Accepted },
        )
        val authResult = authRepo.pullNewEmails(ListQuery())
        assertEquals(RemotePullStatus.AUTH_REQUIRED, authResult.status)
        assertEquals(AppFailure.Authentication, authResult.failure)

        // Step 4 poll 401 -> AUTH_REQUIRED without running final refresh
        var call = 0
        val pageCalls = AtomicInteger(0)
        val pollAuthRepo = createRepository(
            onSources = {
                call++
                if (call == 1) {
                    listOf(source("s1", provider = "generic_imap", status = "active"))
                } else {
                    throw AppFailureException(AppFailure.Authentication)
                }
            },
            onTrigger = { TriggerSourceSyncOutcome.Accepted },
            onPage = { _, page, limit ->
                pageCalls.incrementAndGet()
                ArchivePage(emptyList(), 0L, page, limit)
            },
        )
        val pollAuthResult = pollAuthRepo.pullNewEmails(ListQuery())
        assertEquals(RemotePullStatus.AUTH_REQUIRED, pollAuthResult.status)
        assertEquals(0, pageCalls.get())

        // StaleSessionException propagates
        val staleRepo = createRepository(
            onSources = { throw StaleSessionException() },
            onTrigger = { TriggerSourceSyncOutcome.Accepted },
        )
        assertThrows(StaleSessionException::class.java) {
            runBlocking { staleRepo.pullNewEmails(ListQuery()) }
        }

        // CancellationException propagates
        val cancelRepo = createRepository(
            onSources = { throw CancellationException("cancelled") },
            onTrigger = { TriggerSourceSyncOutcome.Accepted },
        )
        assertThrows(CancellationException::class.java) {
            runBlocking { cancelRepo.pullNewEmails(ListQuery()) }
        }
    }

    @Test
    fun oversizedRetryAfterSecondsDoesNotThrowAndReturnsRateLimitedWithNullRetryAt(): Unit = runBlocking {
        val sources = listOf(source("s1", provider = "generic_imap", status = "active"))
        for (hugeSeconds in listOf(999_999_999_999_999_999L, Long.MAX_VALUE)) {
            val repo = createRepository(
                onSources = { sources },
                onTrigger = {
                    TriggerSourceSyncOutcome.Failed(
                        reason = RemoteSyncTriggerFailureReason.RATE_LIMITED,
                        retryAfterSeconds = hugeSeconds,
                    )
                },
            )
            val result = repo.pullNewEmails(ListQuery())
            assertEquals(RemotePullStatus.RATE_LIMITED, result.status)
            assertEquals(AppFailure.RateLimited(null), result.failure)
            assertFalse(result.localRefreshSucceeded)
        }
    }

    @Test
    fun tlsFailuresStayFailedWithExactTlsFailureAcrossLoadTriggerAndPoll(): Unit = runBlocking {
        val sources = listOf(
            source("s1", provider = "generic_imap", status = "active"),
            source("s2", provider = "google_workspace", status = "active"),
        )
        for (tlsFailure in listOf(AppFailure.ServerTls, AppFailure.ClientTlsUncertain)) {
            // Step 1 load failure: FAILED with exact TLS failure (not OFFLINE)
            val loadTlsRepo = createRepository(
                onSources = { throw AppFailureException(tlsFailure) },
                onTrigger = { TriggerSourceSyncOutcome.Accepted },
            )
            val loadResult = loadTlsRepo.pullNewEmails(ListQuery())
            assertEquals(RemotePullStatus.FAILED, loadResult.status)
            assertEquals(tlsFailure, loadResult.failure)

            // Step 3 trigger failure: short-circuits probe and preserves exact TLS failure (not OFFLINE)
            val triggeredIds = CopyOnWriteArrayList<String>()
            val triggerTlsRepo = createRepository(
                onSources = { sources },
                onTrigger = { id ->
                    triggeredIds += id
                    TriggerSourceSyncOutcome.Failed(
                        reason = RemoteSyncTriggerFailureReason.UNKNOWN,
                        failure = tlsFailure,
                    )
                },
            )
            val triggerResult = triggerTlsRepo.pullNewEmails(ListQuery())
            assertEquals("TLS failure on probe must short-circuit remaining triggers", listOf("s1"), triggeredIds)
            assertEquals(RemotePullStatus.FAILED, triggerResult.status)
            assertEquals(tlsFailure, triggerResult.failure)
            assertFalse(triggerResult.localRefreshSucceeded)

            // Step 4 poll failure: breaks immediately on first poll tick without spinning 20s or running final refresh
            val pollCalls = AtomicInteger(0)
            val pageCalls = AtomicInteger(0)
            val pollTlsRepo = createRepository(
                onSources = {
                    val count = pollCalls.incrementAndGet()
                    if (count == 1) listOf(sources.first()) else throw AppFailureException(tlsFailure)
                },
                onTrigger = { TriggerSourceSyncOutcome.Accepted },
                onPage = { _, page, limit ->
                    pageCalls.incrementAndGet()
                    ArchivePage(emptyList(), 0L, page, limit)
                },
            )
            val pollResult = pollTlsRepo.pullNewEmails(ListQuery())
            assertEquals("Should break immediately on first poll TLS failure", 2, pollCalls.get())
            assertEquals("Should not run final refresh after terminal TLS failure", 0, pageCalls.get())
            assertEquals(RemotePullStatus.FAILED, pollResult.status)
            assertEquals(tlsFailure, pollResult.failure)
            assertFalse(pollResult.localRefreshSucceeded)
        }
    }

    @Test
    fun concurrentAuthRequiredSupersedesEarlierRateLimitOrOfflineStopWithoutPolling(): Unit = runBlocking {
        val sources = listOf(
            source("probe-ok", provider = "generic_imap", status = "active"),
            source("worker-rate-limited", provider = "generic_imap", status = "active"),
            source("worker-auth-failed", provider = "google_workspace", status = "active"),
            source("worker-never-called", provider = "jmap", status = "active"),
        )
        val sourcesCalls = AtomicInteger(0)
        val pageCalls = AtomicInteger(0)
        val authWorkerEntered = CompletableDeferred<Unit>()
        val rateLimitedReturned = CompletableDeferred<Unit>()
        val repo = createRepository(
            onSources = {
                sourcesCalls.incrementAndGet()
                sources
            },
            onTrigger = { id ->
                when (id) {
                    "probe-ok" -> TriggerSourceSyncOutcome.Accepted
                    "worker-rate-limited" -> {
                        // Wait until sibling worker-auth-failed is also in-flight, then finish first with 429.
                        authWorkerEntered.await()
                        rateLimitedReturned.complete(Unit)
                        TriggerSourceSyncOutcome.Failed(
                            reason = RemoteSyncTriggerFailureReason.RATE_LIMITED,
                            retryAfterSeconds = 60L,
                        )
                    }
                    "worker-auth-failed" -> {
                        authWorkerEntered.complete(Unit)
                        rateLimitedReturned.await()
                        // Yield once so worker-rate-limited records RATE_LIMITED in globalStop first.
                        delay(10)
                        TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.AUTH_REQUIRED)
                    }
                    else -> TriggerSourceSyncOutcome.Accepted
                }
            },
            onPage = { _, page, limit ->
                pageCalls.incrementAndGet()
                ArchivePage(emptyList(), 0L, page, limit)
            },
        )

        val result = repo.pullNewEmails(ListQuery())

        assertEquals(RemotePullStatus.AUTH_REQUIRED, result.status)
        assertEquals(AppFailure.Authentication, result.failure)
        assertEquals("Must not poll after concurrent 401 AUTH_REQUIRED", 1, sourcesCalls.get())
        assertEquals("Must not refresh after concurrent 401 AUTH_REQUIRED", 0, pageCalls.get())
    }

    @Test
    fun globalStopWithZeroTriggeredDoesNotPollOrRefreshEvenWhenAnotherSourceWasAlreadySyncing(): Unit = runBlocking {
        val sources = listOf(
            source("already-syncing", provider = "generic_imap", status = "syncing"),
            source("eligible-1", provider = "google_workspace", status = "active"),
            source("eligible-2", provider = "jmap", status = "active"),
        )
        val cases = listOf(
            Triple(
                TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.RATE_LIMITED, retryAfterSeconds = 25L),
                RemotePullStatus.RATE_LIMITED,
                AppFailure.RateLimited(Instant.ofEpochMilli(1_700_000_025_000L)),
            ),
            Triple(
                TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.OFFLINE, failure = AppFailure.Network),
                RemotePullStatus.OFFLINE,
                AppFailure.Network,
            ),
            Triple(
                TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.UNKNOWN, failure = AppFailure.ServerTls),
                RemotePullStatus.FAILED,
                AppFailure.ServerTls,
            ),
        )

        for ((stopOutcome, expectedStatus, expectedFailure) in cases) {
            val sourcesCalls = AtomicInteger(0)
            val pageCalls = AtomicInteger(0)
            val triggeredIds = CopyOnWriteArrayList<String>()
            val repo = createRepository(
                onSources = {
                    sourcesCalls.incrementAndGet()
                    sources
                },
                onTrigger = { id ->
                    triggeredIds += id
                    stopOutcome
                },
                onPage = { _, page, limit ->
                    pageCalls.incrementAndGet()
                    ArchivePage(emptyList(), 0L, page, limit)
                },
            )

            val result = repo.pullNewEmails(ListQuery())

            assertEquals("Only probe eligible source should be called for $stopOutcome", listOf("eligible-1"), triggeredIds)
            assertEquals(expectedStatus, result.status)
            assertEquals(expectedFailure, result.failure)
            assertEquals(0, result.triggeredCount)
            assertEquals(1, result.alreadySyncingCount)
            assertEquals(2, result.failedTriggerCount)
            assertFalse(result.localRefreshSucceeded)
            assertEquals("Must not poll after global stop with zero triggered sources", 1, sourcesCalls.get())
            assertEquals("Must not refresh after global stop with zero triggered sources", 0, pageCalls.get())
        }
    }

    private fun createRepository(
        onSources: suspend () -> List<SourceSummary>,
        onTrigger: suspend (String) -> TriggerSourceSyncOutcome,
        onPage: suspend (String, Int, Int) -> ArchivePage = { _, page, limit ->
            ArchivePage(emptyList(), total = 0L, page = page, limit = limit)
        },
        initialPollDelayMillis: Long = DefaultMailRepository.DEFAULT_INITIAL_POLL_DELAY_MILLIS,
        pollIntervalMillis: Long = DefaultMailRepository.DEFAULT_POLL_INTERVAL_MILLIS,
        maxPollWindowMillis: Long = DefaultMailRepository.DEFAULT_MAX_POLL_WINDOW_MILLIS,
        intermediateRefreshIntervalMillis: Long = DefaultMailRepository.DEFAULT_INTERMEDIATE_REFRESH_INTERVAL_MILLIS,
    ): DefaultMailRepository {
        var fakeNowMillis = 1_700_000_000_000L
        val api = object : OpenArchiverApi {
            override suspend fun sources(stamp: SessionStamp): List<SourceSummary> = onSources()
            override suspend fun page(
                stamp: SessionStamp,
                sourceId: String,
                page: Int,
                limit: Int,
            ): ArchivePage = onPage(sourceId, page, limit)

            override suspend fun search(stamp: SessionStamp, query: SearchQuery): SearchPage =
                SearchPage(emptyList(), 0L, query.page, query.limit)

            override suspend fun facets(stamp: SessionStamp, field: String, query: String): List<String> = emptyList()

            override suspend fun triggerSourceSync(
                stamp: SessionStamp,
                sourceId: String,
            ): TriggerSourceSyncOutcome = onTrigger(sourceId)
        }
        return DefaultMailRepository(
            api = api,
            currentStamp = { stamp },
            persistSources = { _, _ -> },
            persistMetadata = { _, _, _ -> },
            readCachedWindow = { _, _, _, _ -> emptyList() },
            initialPollDelayMillis = initialPollDelayMillis,
            pollIntervalMillis = pollIntervalMillis,
            maxPollWindowMillis = maxPollWindowMillis,
            intermediateRefreshIntervalMillis = intermediateRefreshIntervalMillis,
            remoteSyncClockMillis = { fakeNowMillis },
            remoteSyncDelay = { millis -> fakeNowMillis += millis },
        )
    }

    private fun source(
        id: String,
        name: String = "Source $id",
        provider: String? = "generic_imap",
        status: String? = "active",
        mergedIntoId: String? = null,
        startedAt: String? = null,
        finishedAt: String? = null,
    ): SourceSummary = SourceSummary(
        id = id,
        name = name,
        provider = provider,
        status = status,
        mergedIntoId = mergedIntoId,
        lastSyncStartedAt = startedAt,
        lastSyncFinishedAt = finishedAt,
    )

    private fun sampleMail(id: String, sourceId: String, sentAt: Instant): MailSummary = MailSummary(
        key = MailKey(identity, id),
        sourceId = sourceId,
        subject = "Subject $id",
        senderAddress = "noreply@example.test",
        senderName = "Auth Service",
        recipients = listOf("reader@example.test"),
        sentAt = sentAt,
        archivedAt = sentAt.plusSeconds(1),
        sizeBytes = 512L,
        storagePath = null,
        attachments = AttachmentPresence.NO,
        completeness = MetadataCompleteness.LIST,
    )
}
