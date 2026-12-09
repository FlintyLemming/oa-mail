package moe.flinty.oamail.mail

import java.io.IOException
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import moe.flinty.oamail.cache.CacheTicket
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.cache.StaleCacheGenerationException
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadCoordinatorTest {
    private val identity1 = IdentityKey("https://archive.example/api/v1/", "u1")
    private val identity2 = IdentityKey("https://archive.example/api/v1/", "u2")
    private val stamp1 = SessionStamp(identity1, 1L)
    private val stamp2 = SessionStamp(identity2, 1L)

    @Test
    fun sameResourceUsesOneDownload() = runTest {
        val coordinator = DownloadCoordinator(maxDownloads = 2)
        val key = DownloadKey(stamp1, "mime:m1")
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val one = async { coordinator.run(key, FetchPriority.PREFETCH) { calls++; gate.await(); 7 } }
        runCurrent()
        val two = async { coordinator.run(key, FetchPriority.FOREGROUND) { calls++; 8 } }
        runCurrent()
        gate.complete(Unit)
        assertEquals(7, one.await())
        assertEquals(7, two.await())
        assertEquals(1, calls)
    }

    @Test
    fun maxActiveNeverExceedsTwoAndQueuedForegroundBeatsQueuedPrefetch() = runTest {
        val coordinator = DownloadCoordinator(maxDownloads = 2)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val startOrder = mutableListOf<String>()
        val fg1Gate = CompletableDeferred<Unit>()
        val fg2Gate = CompletableDeferred<Unit>()

        suspend fun track(name: String, gate: CompletableDeferred<Unit>? = null): String {
            val now = active.incrementAndGet()
            maxActive.accumulateAndGet(now, ::maxOf)
            startOrder += name
            try {
                gate?.await()
                return name
            } finally {
                active.decrementAndGet()
            }
        }

        val fg1 = async { coordinator.run(DownloadKey(stamp1, "mime:fg1"), FetchPriority.FOREGROUND) { track("fg1", fg1Gate) } }
        val fg2 = async { coordinator.run(DownloadKey(stamp1, "mime:fg2"), FetchPriority.FOREGROUND) { track("fg2", fg2Gate) } }
        runCurrent()
        assertEquals(2, active.get())

        val queuedPrefetch = async { coordinator.run(DownloadKey(stamp1, "mime:pre3"), FetchPriority.PREFETCH) { track("pre3") } }
        runCurrent()
        val queuedForeground = async { coordinator.run(DownloadKey(stamp1, "mime:fg4"), FetchPriority.FOREGROUND) { track("fg4") } }
        runCurrent()

        assertEquals(listOf("fg1", "fg2"), startOrder)

        // Releasing fg1 must start fg4 BEFORE pre3.
        fg1Gate.complete(Unit)
        runCurrent()
        assertEquals("fg4", queuedForeground.await())
        assertEquals(listOf("fg1", "fg2", "fg4", "pre3"), startOrder)

        fg2Gate.complete(Unit)
        assertEquals("fg1", fg1.await())
        assertEquals("fg2", fg2.await())
        assertEquals("pre3", queuedPrefetch.await())
        assertEquals(2, maxActive.get())
        assertEquals(0, active.get())
    }

    @Test
    fun foregroundPreemptsPurePrefetchAndWaitsForCleanupBeforeEntering() = runTest {
        val coordinator = DownloadCoordinator(maxDownloads = 2)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val p1Gate = CompletableDeferred<Unit>()
        val p2Gate = CompletableDeferred<Unit>()
        val p2CleanedUp = AtomicBoolean(false)
        val fgSawP2CleanedUp = AtomicBoolean(false)

        val p1 = async {
            coordinator.run(DownloadKey(stamp1, "mime:p1"), FetchPriority.PREFETCH) {
                val now = active.incrementAndGet()
                maxActive.accumulateAndGet(now, ::maxOf)
                try {
                    p1Gate.await()
                    "p1-ok"
                } finally {
                    active.decrementAndGet()
                }
            }
        }
        val p2 = async {
            coordinator.run(DownloadKey(stamp1, "mime:p2"), FetchPriority.PREFETCH) {
                val now = active.incrementAndGet()
                maxActive.accumulateAndGet(now, ::maxOf)
                try {
                    p2Gate.await()
                    "p2-ok"
                } finally {
                    active.decrementAndGet()
                    p2CleanedUp.set(true)
                }
            }
        }
        runCurrent()
        assertEquals(2, active.get())

        val fg = async {
            coordinator.run(DownloadKey(stamp1, "mime:fg"), FetchPriority.FOREGROUND) {
                val now = active.incrementAndGet()
                maxActive.accumulateAndGet(now, ::maxOf)
                fgSawP2CleanedUp.set(p2CleanedUp.get())
                try {
                    "fg-ok"
                } finally {
                    active.decrementAndGet()
                }
            }
        }
        runCurrent()

        assertEquals("fg-ok", fg.await())
        assertTrue("Preempted prefetch must release resources before foreground enters", fgSawP2CleanedUp.get())
        assertEquals(2, maxActive.get())

        try {
            p2.await()
            fail("Expected preempted prefetch p2 to fail with CancellationException")
        } catch (_: CancellationException) {
            // expected
        }

        // p1 was NOT preempted and finishes normally.
        p1Gate.complete(Unit)
        assertEquals("p1-ok", p1.await())
        assertEquals(0, active.get())
    }

    @Test
    fun duplicateForegroundJoinsOnQueuedPrefetchOnlyPreemptOneSlot() = runTest {
        val coordinator = DownloadCoordinator(maxDownloads = 2)
        val p1Gate = CompletableDeferred<Unit>()
        val p2Gate = CompletableDeferred<Unit>()
        val p2CleanupGate = CompletableDeferred<Unit>()
        val p1Cancelled = AtomicBoolean(false)
        val p2Cancelled = AtomicBoolean(false)

        val p1 = async {
            coordinator.run(DownloadKey(stamp1, "mime:p1"), FetchPriority.PREFETCH) {
                try {
                    p1Gate.await()
                    "p1"
                } catch (cancelled: CancellationException) {
                    p1Cancelled.set(true)
                    throw cancelled
                }
            }
        }
        val p2 = async {
            coordinator.run(DownloadKey(stamp1, "mime:p2"), FetchPriority.PREFETCH) {
                try {
                    p2Gate.await()
                    "p2"
                } catch (cancelled: CancellationException) {
                    p2Cancelled.set(true)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        p2CleanupGate.await()
                    }
                    throw cancelled
                }
            }
        }
        runCurrent()

        val p3 = async { coordinator.run(DownloadKey(stamp1, "mime:p3"), FetchPriority.PREFETCH) { "p3" } }
        runCurrent()

        // Two foreground callers join the SAME queued p3 while p2 is still finishing cleanup.
        val fgA = async { coordinator.run(DownloadKey(stamp1, "mime:p3"), FetchPriority.FOREGROUND) { "unused" } }
        runCurrent()
        val fgB = async { coordinator.run(DownloadKey(stamp1, "mime:p3"), FetchPriority.FOREGROUND) { "unused" } }
        runCurrent()

        assertTrue("Expected p2 to be preempted for queued p3", p2Cancelled.get())
        assertFalse("Duplicate foreground join on same key must not preempt p1", p1Cancelled.get())

        p2CleanupGate.complete(Unit)
        runCurrent()
        assertEquals("p3", p3.await())
        assertEquals("p3", fgA.await())
        assertEquals("p3", fgB.await())

        p1Gate.complete(Unit)
        assertEquals("p1", p1.await())
        try {
            p2.await()
            fail("Expected p2 cancellation")
        } catch (_: CancellationException) {
            // expected
        }
    }

    @Test
    fun foregroundPromotedPrefetchIsProtectedFromPreemption() = runTest {
        val coordinator = DownloadCoordinator(maxDownloads = 2)
        val p1Gate = CompletableDeferred<Unit>()
        val p2Gate = CompletableDeferred<Unit>()
        val p1Cancelled = AtomicBoolean(false)
        val p2Cancelled = AtomicBoolean(false)

        val p1 = async {
            coordinator.run(DownloadKey(stamp1, "mime:p1"), FetchPriority.PREFETCH) {
                try {
                    p1Gate.await()
                    "p1"
                } catch (cancelled: CancellationException) {
                    p1Cancelled.set(true)
                    throw cancelled
                }
            }
        }
        val p2Pre = async {
            coordinator.run(DownloadKey(stamp1, "mime:p2"), FetchPriority.PREFETCH) {
                try {
                    p2Gate.await()
                    "p2"
                } catch (cancelled: CancellationException) {
                    p2Cancelled.set(true)
                    throw cancelled
                }
            }
        }
        runCurrent()

        // Promote p2 to FOREGROUND by joining with a foreground subscriber.
        val p2Fg = async {
            coordinator.run(DownloadKey(stamp1, "mime:p2"), FetchPriority.FOREGROUND) { "unused" }
        }
        runCurrent()

        // Different foreground request must preempt p1 (pure prefetch), NEVER promoted p2!
        val fg3 = async {
            coordinator.run(DownloadKey(stamp1, "mime:fg3"), FetchPriority.FOREGROUND) { "fg3" }
        }
        runCurrent()

        assertEquals("fg3", fg3.await())
        assertTrue("Pure prefetch p1 should be preempted", p1Cancelled.get())
        assertFalse("Foreground-promoted p2 must NEVER be preempted", p2Cancelled.get())

        p2Gate.complete(Unit)
        assertEquals("p2", p2Pre.await())
        assertEquals("p2", p2Fg.await())
        try {
            p1.await()
            fail("Expected p1 cancellation")
        } catch (_: CancellationException) {
            // expected
        }
    }

    @Test
    fun singleSubscriberCancelKeepsWorkAliveAndLastSubscriberCancelAbortsWork() = runTest {
        val coordinator = DownloadCoordinator(maxDownloads = 2)
        val gate1 = CompletableDeferred<Unit>()
        val work1Cancelled = AtomicBoolean(false)
        val key1 = DownloadKey(stamp1, "mime:shared")

        val sub1 = async {
            coordinator.run(key1, FetchPriority.PREFETCH) {
                try {
                    gate1.await()
                    "shared-result"
                } catch (cancelled: CancellationException) {
                    work1Cancelled.set(true)
                    throw cancelled
                }
            }
        }
        runCurrent()
        val sub2 = async { coordinator.run(key1, FetchPriority.FOREGROUND) { "unused" } }
        runCurrent()

        // Cancelling only sub1 must NOT cancel the shared task.
        sub1.cancelAndJoin()
        runCurrent()
        assertFalse(work1Cancelled.get())
        gate1.complete(Unit)
        assertEquals("shared-result", sub2.await())

        // Cancelling ALL subscribers MUST cancel the shared task.
        val gate2 = CompletableDeferred<Unit>()
        val work2Cancelled = AtomicBoolean(false)
        val key2 = DownloadKey(stamp1, "mime:all-cancel")
        val a = async {
            coordinator.run(key2, FetchPriority.FOREGROUND) {
                try {
                    gate2.await()
                    "never"
                } catch (cancelled: CancellationException) {
                    work2Cancelled.set(true)
                    throw cancelled
                }
            }
        }
        runCurrent()
        val b = async { coordinator.run(key2, FetchPriority.FOREGROUND) { "unused" } }
        runCurrent()
        a.cancelAndJoin()
        runCurrent()
        assertFalse(work2Cancelled.get())
        b.cancelAndJoin()
        runCurrent()
        assertTrue("Shared task must cancel when last subscriber exits", work2Cancelled.get())
    }

    @Test
    fun cancelIdentityAndCancelPrefetchRespectIdentityAndForegroundPromotion() = runTest {
        val coordinator = DownloadCoordinator(maxDownloads = 3)
        val gateId1 = CompletableDeferred<Unit>()
        val gateId2 = CompletableDeferred<Unit>()
        val gatePromoted = CompletableDeferred<Unit>()

        val id1Job = async {
            coordinator.run(DownloadKey(stamp1, "mime:m1"), FetchPriority.FOREGROUND) {
                gateId1.await()
                "id1"
            }
        }
        val id2Job = async {
            coordinator.run(DownloadKey(stamp2, "mime:m2"), FetchPriority.PREFETCH) {
                gateId2.await()
                "id2"
            }
        }
        runCurrent()

        coordinator.cancelIdentity(identity1)
        try {
            id1Job.await()
            fail("Expected id1 cancellation")
        } catch (_: CancellationException) {
            // expected
        }
        assertFalse(id2Job.isCancelled)

        // Start a promoted prefetch on identity2 alongside pure prefetch id2Job.
        val promotedPre = async {
            coordinator.run(DownloadKey(stamp2, "mime:promoted"), FetchPriority.PREFETCH) {
                gatePromoted.await()
                "promoted"
            }
        }
        runCurrent()
        val promotedFg = async {
            coordinator.run(DownloadKey(stamp2, "mime:promoted"), FetchPriority.FOREGROUND) { "unused" }
        }
        runCurrent()

        // cancelPrefetch cancels pure prefetch id2Job, NOT foreground-promoted task!
        coordinator.cancelPrefetch()
        try {
            id2Job.await()
            fail("Expected pure prefetch cancellation")
        } catch (_: CancellationException) {
            // expected
        }
        gatePromoted.complete(Unit)
        assertEquals("promoted", promotedPre.await())
        assertEquals("promoted", promotedFg.await())
    }

    @Test
    fun fetchMimeReusesCachedObjectRetriesForegroundOnPrefetchLimitAndRejectsStaleSessionOrGeneration() = runTest {
        val coordinator = DownloadCoordinator(maxDownloads = 2)
        val mailKey = MailKey(identity1, "m1")
        val cachedObjectId = ObjectId("0123456789abcdef0123456789abcdef")
        val freshObjectId = ObjectId("fedcba9876543210fedcba9876543210")
        val summary = MailSummary(
            key = mailKey,
            sourceId = "11111111-1111-4111-8111-111111111111",
            subject = "Large Mail",
            senderAddress = "sender@example.test",
            senderName = "Sender",
            recipients = listOf("reader@example.test"),
            sentAt = Instant.parse("2026-12-08T10:00:00Z"),
            archivedAt = Instant.parse("2026-12-08T10:01:00Z"),
            sizeBytes = 8L * MIB,
            storagePath = "2026/m1.eml",
            attachments = AttachmentPresence.NO,
            completeness = MetadataCompleteness.DETAIL,
        )

        var activeStamp = stamp1
        var cachedHit: FetchedMime? = FetchedMime(
            ticket = CacheTicket(stamp1, 1L, FetchPriority.FOREGROUND),
            metadata = summary,
            attachments = emptyList(),
            objectId = cachedObjectId,
        )
        val observedLimits = mutableListOf<Long>()
        val prefetchGate = CompletableDeferred<Unit>()
        var staleGenerationOnCommit = false
        val cleanedObjects = mutableListOf<ObjectId>()

        val fakeApi = object : OpenArchiverApi {
            override suspend fun sources(stamp: SessionStamp) = emptyList<SourceSummary>()
            override suspend fun page(stamp: SessionStamp, sourceId: String, page: Int, limit: Int) =
                ArchivePage(emptyList(), 0, page, limit)
            override suspend fun search(stamp: SessionStamp, query: SearchQuery) =
                SearchPage(emptyList(), 0, query.page, query.limit)
            override suspend fun facets(stamp: SessionStamp, field: String, query: String) = emptyList<String>()
        }

        val repo = DefaultMailRepository(
            api = fakeApi,
            currentStamp = { activeStamp },
            persistSources = { _, _ -> },
            persistMetadata = { _, _, _ -> },
            readCachedWindow = { _, _, _, _ -> emptyList() },
            downloadCoordinator = coordinator,
            findCachedMime = { _, _, priority ->
                cachedHit?.let { it.copy(ticket = it.ticket.copy(priority = priority)) }
            },
            downloadMime = { stamp, key, priority, mimeLimitBytes ->
                observedLimits += mimeLimitBytes
                if (priority == FetchPriority.PREFETCH) {
                    prefetchGate.await()
                    // Simulate 8 MiB email exceeding 5 MiB prefetch limit.
                    throw PrefetchMimeLimitException()
                }
                if (staleGenerationOnCommit) {
                    cleanedObjects += freshObjectId
                    throw StaleCacheGenerationException()
                }
                FetchedMime(
                    ticket = CacheTicket(stamp, 1L, priority),
                    metadata = summary.copy(key = key),
                    attachments = emptyList(),
                    objectId = freshObjectId,
                )
            },
            availableForegroundMimeBudget = { _, _ -> 64L * MIB },
            prefetchMaxMimeBytes = { 5L * MIB },
        )

        // 1. Existing verified cached MIME is reused without downloading.
        val reused = repo.fetchMime(mailKey, FetchPriority.FOREGROUND)
        assertEquals(cachedObjectId, reused.objectId)
        assertTrue(observedLimits.isEmpty())

        // 2. Coalesced FOREGROUND retries ONCE with foreground budget (64 MiB) after shared PREFETCH hits 5 MiB limit.
        cachedHit = null
        val preCall = async { runCatching { repo.fetchMime(mailKey, FetchPriority.PREFETCH) } }
        runCurrent()
        val fgCall = async { repo.fetchMime(mailKey, FetchPriority.FOREGROUND) }
        runCurrent()

        prefetchGate.complete(Unit)
        runCurrent()

        val preOutcome = preCall.await()
        assertTrue("Prefetch must fail with Limit, never elevated to foreground limit", preOutcome.isFailure)
        val preError = preOutcome.exceptionOrNull() as? AppFailureException
        assertEquals(AppFailure.Limit, preError?.failure)
        val fgResult = fgCall.await()
        assertEquals(freshObjectId, fgResult.objectId)
        assertEquals(FetchPriority.FOREGROUND, fgResult.ticket.priority)
        assertEquals(listOf(5L * MIB, 64L * MIB), observedLimits)

        // 2b. Coalesced FOREGROUND onto a SUCCEEDING prefetch receives a FOREGROUND ticket without re-downloading.
        val sharedMailKey = MailKey(identity1, "m-shared-ok")
        val sharedGate = CompletableDeferred<Unit>()
        var sharedCalls = 0
        val sharedRepo = DefaultMailRepository(
            api = fakeApi,
            currentStamp = { activeStamp },
            persistSources = { _, _ -> },
            persistMetadata = { _, _, _ -> },
            readCachedWindow = { _, _, _, _ -> emptyList() },
            downloadCoordinator = coordinator,
            findCachedMime = { _, _, _ -> null },
            downloadMime = { stamp, key, priority, _ ->
                sharedCalls++
                sharedGate.await()
                FetchedMime(
                    ticket = CacheTicket(stamp, 7L, priority),
                    metadata = summary.copy(key = key),
                    attachments = emptyList(),
                    objectId = freshObjectId,
                )
            },
        )
        val sharedPre = async { sharedRepo.fetchMime(sharedMailKey, FetchPriority.PREFETCH) }
        runCurrent()
        val sharedFg = async { sharedRepo.fetchMime(sharedMailKey, FetchPriority.FOREGROUND) }
        runCurrent()
        sharedGate.complete(Unit)
        val sharedPreRes = sharedPre.await()
        val sharedFgRes = sharedFg.await()
        assertEquals(1, sharedCalls)
        assertEquals(FetchPriority.PREFETCH, sharedPreRes.ticket.priority)
        assertEquals(FetchPriority.FOREGROUND, sharedFgRes.ticket.priority)
        assertEquals(7L, sharedFgRes.ticket.generation)

        // 3. Stale cache generation prevents late commit and cleans up object.
        staleGenerationOnCommit = true
        try {
            repo.fetchMime(mailKey, FetchPriority.FOREGROUND)
            fail("Expected StaleCacheGenerationException")
        } catch (_: StaleCacheGenerationException) {
            // expected
        }
        assertEquals(listOf(freshObjectId), cleanedObjects)

        // 4. Identity mismatch rejects immediately with StaleSessionException.
        staleGenerationOnCommit = false
        activeStamp = stamp2
        try {
            repo.fetchMime(mailKey, FetchPriority.FOREGROUND)
            fail("Expected StaleSessionException on identity mismatch")
        } catch (_: StaleSessionException) {
            // expected
        }
    }

    @Test
    fun pipeStreamExternalCancelUnblocksWaitingSidePropagatesCancellationAndCleansWrittenObject() = runBlocking {
        // Case 1: writer blocks inside okio.Pipe wait while reader is still queued behind a busy executor.
        // External cancellation must immediately unblock Pipe via UNDISPATCHED watcher (even before
        // readerExecutor frees up) and propagate CancellationException even if writer maps
        // IOException("canceled") to AppFailure.Storage.
        val writerExecutor = Executors.newSingleThreadExecutor()
        val readerExecutor = Executors.newSingleThreadExecutor()
        val writerDispatcher = writerExecutor.asCoroutineDispatcher()
        val readerDispatcher = readerExecutor.asCoroutineDispatcher()
        val readerExecutorBusy = CountDownLatch(1)
        val releaseReaderExecutor = CountDownLatch(1)
        try {
            readerExecutor.execute {
                readerExecutorBusy.countDown()
                releaseReaderExecutor.await(5, TimeUnit.SECONDS)
            }
            assertTrue("Reader blocker did not start", readerExecutorBusy.await(2, TimeUnit.SECONDS))

            val writerBlockedInPipe = CountDownLatch(1)
            val writerExitedAfterCancel = CountDownLatch(1)
            val readerEntered = AtomicBoolean(false)
            val caughtError = CompletableDeferred<Throwable>()

            withTimeout(5_000L) {
                val job = launch(Dispatchers.Default) {
                    try {
                        streamToEncryptedMimeStore(
                            priority = FetchPriority.FOREGROUND,
                            writerDispatcher = writerDispatcher,
                            readerDispatcher = readerDispatcher,
                            writeEncryptedObject = { stream ->
                                writerBlockedInPipe.countDown()
                                try {
                                    stream.read()
                                } catch (_: IOException) {
                                    // Simulate EncryptedObjectStore mapping canceled pipe IO to Storage.
                                    throw AppFailureException(AppFailure.Storage)
                                } finally {
                                    writerExitedAfterCancel.countDown()
                                }
                                ObjectId("0123456789abcdef0123456789abcdef")
                            },
                            downloadDetail = {
                                readerEntered.set(true)
                                "unused"
                            },
                            deleteObject = {},
                            reconcile = {},
                        )
                    } catch (error: Throwable) {
                        caughtError.complete(error)
                        throw error
                    }
                }
                assertTrue("Writer did not reach Pipe read", writerBlockedInPipe.await(2, TimeUnit.SECONDS))
                // Cancel while readerExecutor is STILL blocked (readerJob has never entered its body).
                job.cancel()
                assertTrue(
                    "Writer blocked in okio.Pipe must unblock immediately on external cancel",
                    writerExitedAfterCancel.await(2, TimeUnit.SECONDS),
                )
                // Release readerExecutor so readerJob's cancelled continuation completes without running body.
                releaseReaderExecutor.countDown()
                job.join()
            }

            val thrown = caughtError.await()
            assertTrue("Expected CancellationException, got $thrown", thrown is CancellationException)
            assertFalse("Queued reader should never have started after cancel", readerEntered.get())
        } finally {
            releaseReaderExecutor.countDown()
            writerDispatcher.close()
            readerDispatcher.close()
            writerExecutor.shutdownNow()
            readerExecutor.shutdownNow()
        }

        // Case 2: If writer already returned an ObjectId before reader fails, object is deleted and reconciled.
        val writtenId = ObjectId("abcdef0123456789abcdef0123456789")
        val deletedIds = mutableListOf<ObjectId>()
        val reconcileCount = AtomicInteger(0)
        val writerFinished = CompletableDeferred<Unit>()
        try {
            streamToEncryptedMimeStore(
                priority = FetchPriority.FOREGROUND,
                writeEncryptedObject = { stream ->
                    // Read the first chunk and return an ObjectId early (before reader completes).
                    val buf = ByteArray(4)
                    stream.read(buf)
                    writerFinished.complete(Unit)
                    writtenId
                },
                downloadDetail = { sink ->
                    sink.write(Buffer().writeUtf8("MIME"), 4L)
                    sink.flush()
                    writerFinished.await()
                    throw AppFailureException(AppFailure.CorruptContent)
                },
                deleteObject = { id -> deletedIds += id },
                reconcile = { reconcileCount.incrementAndGet() },
            )
            fail("Expected CorruptContent failure")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.CorruptContent, error.failure)
        }
        assertEquals(listOf(writtenId), deletedIds)
        assertEquals(1, reconcileCount.get())
    }
}
