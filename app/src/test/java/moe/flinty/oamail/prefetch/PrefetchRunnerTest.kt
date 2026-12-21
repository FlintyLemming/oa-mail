package moe.flinty.oamail.prefetch

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.cache.BodyManifestEntity
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.CacheManager
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.CachePin
import moe.flinty.oamail.cache.CacheTicket
import moe.flinty.oamail.cache.CacheUsage
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.cache.MailCacheDatabase
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.cache.Reservation
import moe.flinty.oamail.cache.StagedBody
import moe.flinty.oamail.connection.ApiClientFactory
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.connection.normalizeApiBase
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.LimitCause
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.ArchivePage
import moe.flinty.oamail.mail.ContentLimits
import moe.flinty.oamail.mail.DefaultMailRepository
import moe.flinty.oamail.mail.DownloadCoordinator
import moe.flinty.oamail.mail.DownloadKey
import moe.flinty.oamail.mail.FetchedMime
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.MetadataCompleteness
import moe.flinty.oamail.mail.OpenArchiverApi
import moe.flinty.oamail.mail.RemoteContentSource
import moe.flinty.oamail.mail.SearchPage
import moe.flinty.oamail.mail.SearchQuery
import moe.flinty.oamail.mail.SourceSummary
import moe.flinty.oamail.mail.detailResponseLimit
import moe.flinty.oamail.mail.streamToEncryptedMimeStore
import moe.flinty.oamail.reader.BodyHandle
import moe.flinty.oamail.reader.BodyRepository
import moe.flinty.oamail.reader.BodyStorageBackend
import moe.flinty.oamail.reader.DefaultBodyRepository
import moe.flinty.oamail.reader.HtmlSanitizer
import moe.flinty.oamail.reader.MailHeaders
import moe.flinty.oamail.reader.ReadyBodySnapshot
import moe.flinty.oamail.state.Appearance
import moe.flinty.oamail.state.BatchUndoReadToken
import moe.flinty.oamail.state.PrefetchPolicy
import moe.flinty.oamail.state.ReadFacts
import moe.flinty.oamail.state.ReadStateStore
import moe.flinty.oamail.state.SettingsRepository
import moe.flinty.oamail.state.SettingsSnapshot
import moe.flinty.oamail.state.UndoReadToken
import moe.flinty.oamail.state.maxMimeBytes
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PrefetchRunnerTest {
    private val identity = IdentityKey("https://archive.example/api/v1/", "u1")
    private val stamp = SessionStamp(identity, 1L)
    private val baseNow = Instant.parse("2026-12-08T12:00:00Z")

    @Test
    fun top100CandidatesSkipCachedOversizedAndDeniedWithoutProbing101OrTouchingReadState() = runBlocking {
        // 110 descending items; inside top 100: 10 cached, 10 declared oversized, 1 forbidden (403), 79 downloadable.
        val allItems = (1..110).map { i ->
            sampleMail(
                id = "m-$i",
                sentAt = baseNow.minusSeconds(i.toLong() * 60L),
                sizeBytes = if (i in 11..20) 6L * MIB else 1024L,
            )
        }
        val readyIds = (1..10).map { "m-$it" }.toSet()
        val forbiddenId = "m-21"

        val api = FakeOpenArchiverApi(
            sourceList = listOf(SourceSummary("s1", "Primary")),
            pagesBySource = mapOf("s1" to allItems),
        )
        val bodyRepo = RecordingBodyRepository { key, _ ->
            if (key.id == forbiddenId) {
                throw AppFailureException(AppFailure.CapabilityDenied)
            }
        }
        val readStateStore = FailingReadStateStore()
        val settingsRepo = FakeSettingsRepository(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L))
        val resultStore = FakePrefetchResultStore()
        val cacheManager = FakeCacheManager(limitBytes = 512L * MIB)
        val runner = createRunner(
            api = api,
            bodyRepository = bodyRepo,
            cacheManager = cacheManager,
            settingsRepository = settingsRepo,
            resultStore = resultStore,
            readyIds = readyIds,
            clock = MutableClock(baseNow),
        )

        val result = runner.run(stamp, settingsRevision = 1L)

        assertEquals(79, result.completed)
        assertEquals(20, result.skipped)
        assertEquals(1, result.failed)
        assertEquals(PauseReason.NONE, result.pauseReason)
        assertEquals(baseNow, result.lastSuccess)

        // Known unavailable entry is also skipped before calling ensureBody.
        val unavailableBodyRepo = RecordingBodyRepository()
        val unavailableRunner = createRunner(
            api = FakeOpenArchiverApi(
                sourceList = listOf(SourceSummary("s1", "Primary")),
                pagesBySource = mapOf(
                    "s1" to listOf(
                        sampleMail("m-known-gone", baseNow.minusSeconds(10)),
                        sampleMail("m-good", baseNow.minusSeconds(20)),
                    ),
                ),
            ),
            bodyRepository = unavailableBodyRepo,
            cacheManager = FakeCacheManager(),
            settingsRepository = settingsRepo,
            resultStore = FakePrefetchResultStore(),
            knownUnavailable = setOf("m-known-gone"),
            clock = MutableClock(baseNow),
        )
        val unavailableResult = unavailableRunner.run(stamp, 1L)
        assertEquals(1, unavailableResult.completed)
        assertEquals(1, unavailableResult.skipped)
        assertEquals(0, unavailableResult.failed)
        assertEquals(listOf("m-good"), unavailableBodyRepo.calls.map { it.key.id })

        // Never probed #101..#110, never fetched cached or oversized, never retried 403, never called search().
        assertEquals(0, api.searchCalls.get())
        assertEquals(80, bodyRepo.calls.size)
        assertTrue(bodyRepo.calls.all { it.priority == FetchPriority.PREFETCH })
        assertTrue(bodyRepo.calls.none { it.key.id in readyIds })
        assertTrue(bodyRepo.calls.none { it.key.id in (11..20).map { n -> "m-$n" } })
        assertTrue(bodyRepo.calls.none { it.key.id in (101..110).map { n -> "m-$n" } })
        assertEquals(1, bodyRepo.calls.count { it.key.id == forbiddenId })
        assertEquals("Every returned BodyHandle must be closed immediately", 0, bodyRepo.openPins.get())
        assertEquals(0, readStateStore.touches.get())
    }

    @Test
    fun overlappingRunsForSameIdentityAreMutuallyExclusive() = runBlocking {
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val concurrentRuns = AtomicInteger(0)
        val maxConcurrentRuns = AtomicInteger(0)
        val readyIds = ConcurrentHashMap.newKeySet<String>()

        val api = FakeOpenArchiverApi(
            sourceList = listOf(SourceSummary("s1", "Primary")),
            pagesBySource = mapOf("s1" to listOf(sampleMail("m-1", baseNow.minusSeconds(10)))),
            onSources = {
                val nowActive = concurrentRuns.incrementAndGet()
                maxConcurrentRuns.accumulateAndGet(nowActive, ::maxOf)
                if (firstEntered.complete(Unit)) {
                    releaseFirst.await()
                }
                concurrentRuns.decrementAndGet()
            },
        )
        val bodyRepo = RecordingBodyRepository { key, _ ->
            readyIds.add(key.id)
        }
        val settingsRepo = FakeSettingsRepository(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L))
        val resultStore = FakePrefetchResultStore()
        val runner = createRunner(
            api = api,
            bodyRepository = bodyRepo,
            cacheManager = FakeCacheManager(),
            settingsRepository = settingsRepo,
            resultStore = resultStore,
            readyIdsProvider = { readyIds.toSet() },
            clock = MutableClock(baseNow),
        )

        val run1 = async(Dispatchers.Default) { runner.run(stamp, 1L) }
        firstEntered.await()
        val run2 = async(Dispatchers.Default) { runner.run(stamp, 1L) }
        releaseFirst.complete(Unit)

        val r1 = run1.await()
        val r2 = run2.await()
        assertEquals(1, maxConcurrentRuns.get())
        assertEquals(1, r1.completed)
        assertEquals(0, r2.completed)
        assertEquals(1, r2.skipped)
        assertEquals(1, bodyRepo.calls.size)
    }

    @Test
    fun maxTwoConcurrentDownloadsAndForegroundPreemptsPrefetchCleanly() = runBlocking {
        val coordinator = DownloadCoordinator(maxDownloads = 2)
        val activeDownloads = AtomicInteger(0)
        val maxActiveDownloads = AtomicInteger(0)
        val twoPrefetchesRunning = CompletableDeferred<Unit>()
        val allowPrefetchFinish = CompletableDeferred<Unit>()
        val foregroundCompleted = AtomicBoolean(false)

        val items = (1..4).map { i -> sampleMail("p-$i", baseNow.minusSeconds(i.toLong() * 10L)) }
        val api = FakeOpenArchiverApi(
            sourceList = listOf(SourceSummary("s1", "Primary")),
            pagesBySource = mapOf("s1" to items),
        )
        val bodyRepo = object : BodyRepository {
            val openPins = AtomicInteger(0)
            override suspend fun ensureBody(key: MailKey, priority: FetchPriority): BodyHandle {
                return coordinator.run(DownloadKey(stamp, DownloadCoordinator.mimeResourceKey(key.id)), priority) {
                    val active = activeDownloads.incrementAndGet()
                    maxActiveDownloads.accumulateAndGet(active, ::maxOf)
                    try {
                        if (priority == FetchPriority.PREFETCH) {
                            if (active == 2) {
                                twoPrefetchesRunning.complete(Unit)
                            }
                            allowPrefetchFinish.await()
                        } else {
                            foregroundCompleted.set(true)
                        }
                        fakeBodyHandle(key, cacheGeneration = 1L, openPins = openPins)
                    } finally {
                        activeDownloads.decrementAndGet()
                    }
                }
            }
        }
        val settingsRepo = FakeSettingsRepository(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L))
        val runner = createRunner(
            api = api,
            bodyRepository = bodyRepo,
            cacheManager = FakeCacheManager(),
            settingsRepository = settingsRepo,
            resultStore = FakePrefetchResultStore(),
            clock = MutableClock(baseNow),
        )

        val prefetchJob = async(Dispatchers.Default) { runner.run(stamp, 1L) }
        twoPrefetchesRunning.await()

        // Foreground arrives while 2 prefetches occupy both slots -> must preempt 1 prefetch and finish immediately!
        val fgHandle = bodyRepo.ensureBody(MailKey(identity, "fg-urgent"), FetchPriority.FOREGROUND)
        fgHandle.close()
        assertTrue(foregroundCompleted.get())

        allowPrefetchFinish.complete(Unit)
        val result = prefetchJob.await()
        assertEquals(2, maxActiveDownloads.get())
        assertEquals(4, result.completed)
        assertEquals(0, result.failed)
        assertEquals(PauseReason.NONE, result.pauseReason)
        assertEquals(0, bodyRepo.openPins.get())
    }

    @Test
    fun cacheBudgetExhaustionAndCandidateBudgetExceededPauseWithBudget() = runBlocking {
        val items = (1..5).map { i -> sampleMail("m-$i", baseNow.minusSeconds(i.toLong() * 10L)) }
        val api = FakeOpenArchiverApi(
            sourceList = listOf(SourceSummary("s1", "Primary")),
            pagesBySource = mapOf("s1" to items),
        )
        val bodyRepo = RecordingBodyRepository { key, _ ->
            if (key.id == "m-2") {
                throw AppFailureException(AppFailure.Limit, LimitCause.CACHE_BUDGET)
            }
        }
        val settingsRepo = FakeSettingsRepository(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L))
        val resultStore = FakePrefetchResultStore()
        val runner = createRunner(
            api = api,
            bodyRepository = bodyRepo,
            cacheManager = FakeCacheManager(usedBytes = 410L * MIB, limitBytes = 512L * MIB),
            settingsRepository = settingsRepo,
            resultStore = resultStore,
            clock = MutableClock(baseNow),
            maxConcurrency = 1,
        )

        val budgetResult = runner.run(stamp, 1L)
        assertEquals(1, budgetResult.completed)
        assertEquals(0, budgetResult.skipped)
        assertEquals(PauseReason.BUDGET, budgetResult.pauseReason)
        assertNull("BUDGET pause must not advance lastSuccess", budgetResult.lastSuccess)
        assertEquals(listOf("m-1", "m-2"), bodyRepo.calls.map { it.key.id })

        // CandidateBudgetExceeded -> PauseReason.BUDGET without reporting complete success.
        val tinyBudgetRunner = createRunner(
            api = api,
            bodyRepository = RecordingBodyRepository(),
            cacheManager = FakeCacheManager(),
            settingsRepository = settingsRepo,
            resultStore = FakePrefetchResultStore(),
            clock = MutableClock(baseNow),
            candidateIdBudgetBytes = 200L, // fits 1 ID (~134 bytes), throws on 2nd
        )
        val idBudgetResult = tinyBudgetRunner.run(stamp, 1L)
        assertEquals(PauseReason.BUDGET, idBudgetResult.pauseReason)
        assertNull(idBudgetResult.lastSuccess)
    }

    @Test
    fun realPipelineHandlesUnknownContentLengthLyingSizeJsonInflationMimeLimitAndActiveMaxMimeSetting() = runBlocking {
        val ca = HeldCertificate.Builder().commonName("prefetch-ca").certificateAuthority(1).build()
        val leaf = HeldCertificate.Builder()
            .commonName("localhost")
            .addSubjectAlternativeName("localhost")
            .signedBy(ca)
            .build()
        val server = MockWebServer().apply {
            protocols = listOf(Protocol.HTTP_1_1)
            val certs = HandshakeCertificates.Builder()
                .heldCertificate(leaf, ca.certificate)
                .addTrustedCertificate(ca.certificate)
                .build()
            useHttps(certs.sslSocketFactory(), false)
            start(InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1)), 0)
        }
        val apiBase = normalizeApiBase(server.url("/oa").newBuilder().host("localhost").build().toString())
        val localIdentity = IdentityKey(apiBase.toString(), "u1")
        val localStamp = SessionStamp(localIdentity, 1L)
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(ca.certificate).build()
        val client: OkHttpClient = ApiClientFactory.create(apiBase, { "secret-token-never-persisted" }, null, callTimeoutSeconds = null)
            .newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .dns(object : okhttp3.Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
            })
            .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
            .build()

        try {
            // Configure active SettingsRepository with maxMimeMb = 1 (1 MiB, NOT hardcoded 5 MiB!).
            val activePolicy = PrefetchPolicy(maxMimeMb = 1)
            val settingsRepo = FakeSettingsRepository(SettingsSnapshot(activePolicy, Appearance(), 16L * MIB, 1L))
            val remoteContent = RemoteContentSource(clientFor = { client }, clock = MutableClock(baseNow))
            val backend = InMemoryBodyStorageBackend()
            val cacheManager = FakeCacheManager(limitBytes = 16L * MIB)
            val recordedLimits = CopyOnWriteArrayList<Long>()

            val mailRepo = DefaultMailRepository(
                api = FakeOpenArchiverApi(emptyList(), emptyMap()),
                currentStamp = { localStamp },
                persistSources = { _, _ -> },
                persistMetadata = { _, _, _ -> },
                readCachedWindow = { _, _, _, _ -> emptyList() },
                downloadCoordinator = DownloadCoordinator(maxDownloads = 2),
                findCachedMime = { _, _, _ -> null },
                downloadMime = { s, key, priority, mimeLimitBytes ->
                    recordedLimits += mimeLimitBytes
                    val ticket = cacheManager.ticket(s, priority)
                    val limits = ContentLimits(mimeLimitBytes, detailResponseLimit(mimeLimitBytes))
                    val (detail, objId) = streamToEncryptedMimeStore(
                        priority = priority,
                        writeEncryptedObject = { stream -> backend.writeObject(ticket, CacheObjectKind.MIME, stream) },
                        downloadDetail = { sink -> remoteContent.detail(s, key.id, limits, sink) },
                        deleteObject = { id -> backend.deleteObjectIfUncommitted(s, id) },
                        reconcile = { backend.reconcile() },
                    )
                    FetchedMime(ticket, detail.summary, detail.attachments, objId)
                },
                prefetchMaxMimeBytesFor = { settingsRepo.observe().valueOrFirst().prefetch.maxMimeBytes() },
            )
            val bodyRepo = DefaultBodyRepository(
                mailRepository = mailRepo,
                currentStamp = { localStamp },
                backendFor = { backend },
                htmlSanitizer = HtmlSanitizer(),
            )

            // 1. Valid chunked response with unknown Content-Length (within 1 MiB) -> completed!
            val validEml = "From: a@example.test\r\nTo: b@example.test\r\nSubject: OK\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\nHello world"
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setChunkedBody(detailJson("m-chunked-ok", validEml.toByteArray()), 32),
            )

            // 2. Lying sizeBytes=100 in list, actual MIME = 1 MiB + 16 bytes (> active maxMimeMb=1, < 5 MiB!) -> skipped!
            val overActiveLimitMime = ByteArray(1 * MIB.toInt() + 16) { 'A'.code.toByte() }
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setChunkedBody(detailJson("m-lying-size", overActiveLimitMime), 8192),
            )

            // 3. JSON inflation / gzip bomb exceeding detailResponseLimit(1 MiB) = 8 MiB -> skipped!
            val gzipBomb = Buffer()
            GzipSink(gzipBomb).buffer().use { out ->
                out.writeUtf8("""{"id":"m-json-bomb","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[""")
                val block = "0,".repeat(4096) // 8192 bytes per block
                repeat(1100) { out.writeUtf8(block) } // ~9 MiB > 8 MiB response budget for 1 MiB maxMime
                out.writeUtf8("""0]}}""")
            }
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setHeader("Content-Encoding", "gzip")
                    .setBody(gzipBomb),
            )

            // 4. HTML complexity parser over-limit (> MAX_RAW_TAG_OPENERS '<' tags) -> skipped!
            val htmlBomb = "From: a@example.test\r\nSubject: Bomb\r\nContent-Type: text/html; charset=UTF-8\r\n\r\n" +
                "<b>".repeat(HtmlSanitizer.MAX_RAW_TAG_OPENERS + 1)
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody(detailJson("m-html-limit", htmlBomb.toByteArray())),
            )

            val api = FakeOpenArchiverApi(
                sourceList = listOf(SourceSummary("s1", "Primary")),
                pagesBySource = mapOf(
                    "s1" to listOf(
                        sampleMail("m-chunked-ok", baseNow.minusSeconds(10), sizeBytes = null, idKey = localIdentity),
                        sampleMail("m-lying-size", baseNow.minusSeconds(20), sizeBytes = 100L, idKey = localIdentity),
                        sampleMail("m-json-bomb", baseNow.minusSeconds(30), sizeBytes = 500L, idKey = localIdentity),
                        sampleMail("m-html-limit", baseNow.minusSeconds(40), sizeBytes = 500L, idKey = localIdentity),
                    ),
                ),
            )
            val resultStore = FakePrefetchResultStore()
            val runner = createRunner(
                api = api,
                bodyRepository = bodyRepo,
                cacheManager = cacheManager,
                settingsRepository = settingsRepo,
                resultStore = resultStore,
                stampProvider = { localStamp },
                clock = MutableClock(baseNow),
                maxConcurrency = 1,
            )

            val result = runner.run(localStamp, 1L)
            assertEquals(1, result.completed)
            assertEquals(3, result.skipped)
            assertEquals(0, result.failed)
            assertEquals(PauseReason.NONE, result.pauseReason)
            assertEquals(listOf(1L * MIB, 1L * MIB, 1L * MIB, 1L * MIB), recordedLimits)
            assertEquals(setOf("m-chunked-ok"), backend.committedMailIds())
            assertEquals("All uncommitted staging objects must be reclaimed", 0, backend.uncommittedObjectCount())
            assertEquals("No leaked CachePins", 0, backend.openPins.get())
        } finally {
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
            server.shutdown()
        }
    }

    @Test
    fun networkSwitchMidRunBatteryLowStorageLowAndDisabledPauseCorrectly() = runBlocking {
        val networkFlow = MutableStateFlow(NetworkSnapshot(connected = true, validated = true, wifi = true, metered = false))
        val networkProvider = FakeNetworkProvider(networkFlow)
        val conditions = FakeDeviceConditionsProvider(DeviceConditions(batteryNotLow = true, storageNotLow = true))
        val settingsRepo = FakeSettingsRepository(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L))
        val resultStore = FakePrefetchResultStore(
            PrefetchStatusSnapshot(PrefetchResult(0, 0, 0, PauseReason.NONE, baseNow.minusSeconds(3600))),
        )
        val items = listOf(
            sampleMail("m-1", baseNow.minusSeconds(10)),
            sampleMail("m-2", baseNow.minusSeconds(20)),
        )
        val api = FakeOpenArchiverApi(listOf(SourceSummary("s1", "Primary")), mapOf("s1" to items))

        // 1. Metered Wi-Fi upfront -> NETWORK, 0 calls.
        networkFlow.value = NetworkSnapshot(connected = true, validated = true, wifi = true, metered = true)
        val meteredRunner = createRunner(api, RecordingBodyRepository(), FakeCacheManager(), settingsRepo, resultStore, networkProvider = networkProvider, deviceConditionsProvider = conditions, clock = MutableClock(baseNow))
        assertEquals(PauseReason.NETWORK, meteredRunner.run(stamp, 1L).pauseReason)
        assertEquals(0, api.sourcesCalls.get())

        // 2. Low battery upfront -> BATTERY, 0 calls.
        networkFlow.value = NetworkSnapshot(connected = true, validated = true, wifi = true, metered = false)
        conditions.current = DeviceConditions(batteryNotLow = false, storageNotLow = true)
        assertEquals(PauseReason.BATTERY, meteredRunner.run(stamp, 1L).pauseReason)
        assertEquals(0, api.sourcesCalls.get())

        // 3. Low storage upfront -> STORAGE, 0 calls.
        conditions.current = DeviceConditions(batteryNotLow = true, storageNotLow = false)
        assertEquals(PauseReason.STORAGE, meteredRunner.run(stamp, 1L).pauseReason)
        assertEquals(0, api.sourcesCalls.get())

        // 4. Disabled -> DISABLED, 0 calls.
        conditions.current = DeviceConditions(batteryNotLow = true, storageNotLow = true)
        settingsRepo.updatePrefetch(PrefetchPolicy(enabled = false))
        assertEquals(PauseReason.DISABLED, meteredRunner.run(stamp, 2L).pauseReason)
        assertEquals(0, api.sourcesCalls.get())

        // 5. Switch from Wi-Fi to cellular MID-RUN -> cancels active prefetch download immediately without affecting foreground!
        settingsRepo.updatePrefetch(PrefetchPolicy(enabled = true, wifiOnly = true))
        val downloadStarted = CompletableDeferred<Unit>()
        val downloadCancelled = AtomicBoolean(false)
        val coordinator = DownloadCoordinator(maxDownloads = 2)
        val fgGate = CompletableDeferred<Unit>()
        val fgTask = async(Dispatchers.Default) {
            coordinator.run(DownloadKey(stamp, "mime:fg-active"), FetchPriority.FOREGROUND) {
                fgGate.await()
                "fg-survived"
            }
        }
        val midRunBodyRepo = object : BodyRepository {
            override suspend fun ensureBody(key: MailKey, priority: FetchPriority): BodyHandle {
                return coordinator.run(DownloadKey(stamp, DownloadCoordinator.mimeResourceKey(key.id)), priority) {
                    downloadStarted.complete(Unit)
                    try {
                        CompletableDeferred<Unit>().await()
                        error("unreachable")
                    } catch (cancelled: CancellationException) {
                        downloadCancelled.set(true)
                        throw cancelled
                    }
                }
            }
        }
        val midRunRunner = createRunner(
            api = api,
            bodyRepository = midRunBodyRepo,
            cacheManager = FakeCacheManager(),
            settingsRepository = settingsRepo,
            resultStore = resultStore,
            networkProvider = networkProvider,
            deviceConditionsProvider = conditions,
            clock = MutableClock(baseNow),
            maxConcurrency = 1,
        )
        val runJob = async(Dispatchers.Default) { midRunRunner.run(stamp, 3L) }
        downloadStarted.await()
        // Switch network to cellular mid-run!
        networkFlow.value = NetworkSnapshot(connected = true, validated = true, wifi = false, metered = true)
        val midRunResult = runJob.await()
        assertTrue("In-flight prefetch download must be cancelled on cellular switch", downloadCancelled.get())
        assertEquals(PauseReason.NETWORK, midRunResult.pauseReason)
        assertEquals(0, midRunResult.completed)
        assertEquals(baseNow.minusSeconds(3600), midRunResult.lastSuccess)

        // Foreground download on same coordinator MUST survive untouched!
        fgGate.complete(Unit)
        assertEquals("fg-survived", fgTask.await())

        // 6. Low battery and low storage detected MID-RUN (after m-1 completes, before m-2 starts).
        networkFlow.value = NetworkSnapshot(connected = true, validated = true, wifi = true, metered = false)
        conditions.current = DeviceConditions(batteryNotLow = true, storageNotLow = true)
        val batteryMidBody = RecordingBodyRepository { key, _ ->
            if (key.id == "m-1") {
                conditions.current = DeviceConditions(batteryNotLow = false, storageNotLow = true)
            }
        }
        val batteryMidRunner = createRunner(api, batteryMidBody, FakeCacheManager(), settingsRepo, FakePrefetchResultStore(), networkProvider = networkProvider, deviceConditionsProvider = conditions, clock = MutableClock(baseNow), maxConcurrency = 1)
        val batteryMidResult = batteryMidRunner.run(stamp, 3L)
        assertEquals(1, batteryMidResult.completed)
        assertEquals(PauseReason.BATTERY, batteryMidResult.pauseReason)
        assertEquals(listOf("m-1"), batteryMidBody.calls.map { it.key.id })

        conditions.current = DeviceConditions(batteryNotLow = true, storageNotLow = true)
        val storageMidBody = RecordingBodyRepository { key, _ ->
            if (key.id == "m-1") {
                conditions.current = DeviceConditions(batteryNotLow = true, storageNotLow = false)
            }
        }
        val storageMidRunner = createRunner(api, storageMidBody, FakeCacheManager(), settingsRepo, FakePrefetchResultStore(), networkProvider = networkProvider, deviceConditionsProvider = conditions, clock = MutableClock(baseNow), maxConcurrency = 1)
        val storageMidResult = storageMidRunner.run(stamp, 3L)
        assertEquals(1, storageMidResult.completed)
        assertEquals(PauseReason.STORAGE, storageMidResult.pauseReason)
        assertEquals(listOf("m-1"), storageMidBody.calls.map { it.key.id })
    }

    @Test
    fun authentication401StopsWithoutRetryLoopUntilNewSessionEpoch() = runBlocking {
        val items = listOf(
            sampleMail("m-1", baseNow.minusSeconds(10)),
            sampleMail("m-2", baseNow.minusSeconds(20)),
        )
        val api = FakeOpenArchiverApi(listOf(SourceSummary("s1", "Primary")), mapOf("s1" to items))
        var activeStamp = stamp
        val failWith401 = AtomicBoolean(true)
        val bodyRepo = RecordingBodyRepository { _, _ ->
            if (failWith401.get()) {
                throw AppFailureException(AppFailure.Authentication)
            }
        }
        val settingsRepo = FakeSettingsRepository(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L))
        val resultStore = FakePrefetchResultStore()
        val runner = createRunner(
            api = api,
            bodyRepository = bodyRepo,
            cacheManager = FakeCacheManager(),
            settingsRepository = settingsRepo,
            resultStore = resultStore,
            stampProvider = { activeStamp },
            clock = MutableClock(baseNow),
            maxConcurrency = 1,
        )

        val first = runner.run(activeStamp, 1L)
        assertEquals(PauseReason.AUTHENTICATION, first.pauseReason)
        assertEquals(1, first.failed)
        assertEquals(1, bodyRepo.calls.size)
        assertEquals(1L, resultStore.current.authFailedEpoch)

        // Re-running under the SAME session epoch MUST make zero API/body calls!
        val apiCallsBefore = api.sourcesCalls.get()
        val second = runner.run(activeStamp, 1L)
        assertEquals(PauseReason.AUTHENTICATION, second.pauseReason)
        assertEquals(apiCallsBefore, api.sourcesCalls.get())
        assertEquals(1, bodyRepo.calls.size)

        // Publishing a NEW session epoch (after connection test succeeds) resumes prefetch cleanly!
        failWith401.set(false)
        activeStamp = stamp.copy(epoch = 2L)
        val resumed = runner.run(activeStamp, 1L)
        assertEquals(PauseReason.NONE, resumed.pauseReason)
        assertEquals(2, resumed.completed)
        assertEquals(baseNow, resumed.lastSuccess)
        assertNull(resultStore.current.authFailedEpoch)
    }

    @Test
    fun partialSourcesCertificateCorruptSettingsChangeAndCacheGenerationHandledCorrectly() = runBlocking {
        // 1. Partial sources: s1 succeeds, s2 fails -> s1 mails prefetched, PauseReason.PARTIAL_SOURCES, lastSuccess NOT updated.
        val partialApi = FakeOpenArchiverApi(
            sourceList = listOf(SourceSummary("s1", "Good"), SourceSummary("s2", "Broken")),
            pagesBySource = mapOf("s1" to listOf(sampleMail("m-ok", baseNow.minusSeconds(10), sourceId = "s1"))),
            failingSources = mapOf("s2" to AppFailureException(AppFailure.CapabilityDenied)),
        )
        val resultStore = FakePrefetchResultStore()
        val settingsRepo = FakeSettingsRepository(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L))
        val partialRunner = createRunner(partialApi, RecordingBodyRepository(), FakeCacheManager(), settingsRepo, resultStore, clock = MutableClock(baseNow))
        val partial = partialRunner.run(stamp, 1L)
        assertEquals(1, partial.completed)
        assertEquals(PauseReason.PARTIAL_SOURCES, partial.pauseReason)
        assertNull("Partial source failure must not be reported as complete success", partial.lastSuccess)

        // 2. Corrupt content is not retried and continues; certificate errors (ServerTls & ClientTlsUncertain) abort immediately with CERTIFICATE.
        val certItems = listOf(
            sampleMail("m-corrupt", baseNow.minusSeconds(10)),
            sampleMail("m-cert", baseNow.minusSeconds(20)),
            sampleMail("m-after-cert", baseNow.minusSeconds(30)),
        )
        val certBodyRepo = RecordingBodyRepository { key, _ ->
            when (key.id) {
                "m-corrupt" -> throw AppFailureException(AppFailure.CorruptContent)
                "m-cert" -> throw AppFailureException(AppFailure.ServerTls)
            }
        }
        val certRunner = createRunner(
            api = FakeOpenArchiverApi(listOf(SourceSummary("s1", "Primary")), mapOf("s1" to certItems)),
            bodyRepository = certBodyRepo,
            cacheManager = FakeCacheManager(),
            settingsRepository = settingsRepo,
            resultStore = FakePrefetchResultStore(),
            clock = MutableClock(baseNow),
            maxConcurrency = 1,
        )
        val certResult = certRunner.run(stamp, 1L)
        assertEquals(PauseReason.CERTIFICATE, certResult.pauseReason)
        assertEquals(2, certResult.failed)
        assertEquals(listOf("m-corrupt", "m-cert"), certBodyRepo.calls.map { it.key.id })

        val clientTlsRunner = createRunner(
            api = FakeOpenArchiverApi(listOf(SourceSummary("s1", "Primary")), mapOf("s1" to listOf(sampleMail("m-mtls", baseNow.minusSeconds(10))))),
            bodyRepository = RecordingBodyRepository { _, _ -> throw AppFailureException(AppFailure.ClientTlsUncertain) },
            cacheManager = FakeCacheManager(),
            settingsRepository = settingsRepo,
            resultStore = FakePrefetchResultStore(),
            clock = MutableClock(baseNow),
            maxConcurrency = 1,
        )
        assertEquals(PauseReason.CERTIFICATE, clientTlsRunner.run(stamp, 1L).pauseReason)

        // 401 on source page listing must also trigger AUTHENTICATION (not PARTIAL_SOURCES).
        val page401Store = FakePrefetchResultStore()
        val page401Runner = createRunner(
            api = FakeOpenArchiverApi(
                sourceList = listOf(SourceSummary("s1", "Primary")),
                pagesBySource = emptyMap(),
                failingSources = mapOf("s1" to AppFailureException(AppFailure.Authentication)),
            ),
            bodyRepository = RecordingBodyRepository(),
            cacheManager = FakeCacheManager(),
            settingsRepository = settingsRepo,
            resultStore = page401Store,
            clock = MutableClock(baseNow),
        )
        assertEquals(PauseReason.AUTHENTICATION, page401Runner.run(stamp, 1L).pauseReason)
        assertEquals(stamp.epoch, page401Store.current.authFailedEpoch)

        // 3. Settings revision change mid-run cancels active prefetch and pauses with SETTINGS_CHANGED.
        val started = CompletableDeferred<Unit>()
        val cancelled = AtomicBoolean(false)
        val blockingBodyRepo = object : BodyRepository {
            override suspend fun ensureBody(key: MailKey, priority: FetchPriority): BodyHandle {
                started.complete(Unit)
                try {
                    CompletableDeferred<Unit>().await()
                    error("unreachable")
                } catch (e: CancellationException) {
                    cancelled.set(true)
                    throw e
                }
            }
        }
        val settingsRunner = createRunner(
            api = FakeOpenArchiverApi(listOf(SourceSummary("s1", "Primary")), mapOf("s1" to listOf(sampleMail("m-1", baseNow.minusSeconds(10))))),
            bodyRepository = blockingBodyRepo,
            cacheManager = FakeCacheManager(),
            settingsRepository = settingsRepo,
            resultStore = FakePrefetchResultStore(),
            clock = MutableClock(baseNow),
            maxConcurrency = 1,
        )
        val job = async(Dispatchers.Default) { settingsRunner.run(stamp, 1L) }
        started.await()
        settingsRepo.updatePrefetch(PrefetchPolicy(days = 14))
        val settingsResult = job.await()
        assertTrue(cancelled.get())
        assertEquals(PauseReason.SETTINGS_CHANGED, settingsResult.pauseReason)

        // 4. Stale cacheGeneration detected mid-run stops remaining candidates and does not count stale handle.
        val cacheManager = FakeCacheManager()
        val genItems = listOf(
            sampleMail("m-g1", baseNow.minusSeconds(10)),
            sampleMail("m-g2", baseNow.minusSeconds(20)),
        )
        val genBodyRepo = object : BodyRepository {
            val called = CopyOnWriteArrayList<String>()
            override suspend fun ensureBody(key: MailKey, priority: FetchPriority): BodyHandle {
                called += key.id
                // Simulate clearMailCache bumping cacheGeneration from 1 -> 2 before commit returns.
                cacheManager.generation.set(2L)
                return fakeBodyHandle(key, cacheGeneration = 2L, openPins = AtomicInteger(0))
            }
        }
        val genRunner = createRunner(
            api = FakeOpenArchiverApi(listOf(SourceSummary("s1", "Primary")), mapOf("s1" to genItems)),
            bodyRepository = genBodyRepo,
            cacheManager = cacheManager,
            settingsRepository = settingsRepo,
            resultStore = FakePrefetchResultStore(),
            clock = MutableClock(baseNow),
            maxConcurrency = 1,
        )
        val genResult = genRunner.run(stamp, settingsRevision = 2L)
        assertEquals(0, genResult.completed)
        assertEquals(PauseReason.SETTINGS_CHANGED, genResult.pauseReason)
        assertEquals(listOf("m-g1"), genBodyRepo.called)
    }

    @Test
    fun transientRetriesRespectMaxThreeAttemptsExponentialBackoffAndLongRetryAfterNotBefore() = runBlocking {
        // Pure Retry-After parser & backoff verification.
        assertEquals(baseNow.plusSeconds(45), parseRetryAfter("45", baseNow))
        assertEquals(baseNow.plusSeconds(7200), parseRetryAfter("7200", baseNow))
        assertEquals(
            Instant.parse("2026-12-08T14:30:00Z"),
            parseRetryAfter("Tue, 08 Dec 2026 14:30:00 GMT", baseNow),
        )
        assertNull(parseRetryAfter("Tue, 08 Dec 2026 11:00:00 GMT", baseNow)) // in the past
        assertNull(parseRetryAfter("-10", baseNow))
        assertNull(parseRetryAfter("not-a-date", baseNow))

        assertEquals(Duration.ofSeconds(30), computeExponentialBackoff(1))
        assertEquals(Duration.ofSeconds(60), computeExponentialBackoff(2))
        assertEquals(Duration.ofSeconds(120), computeExponentialBackoff(3))
        assertEquals(Duration.ofMinutes(30), computeExponentialBackoff(10))

        // 1. 3 total attempts with exponential backoff (30s -> 60s -> exhausted), never blocking in delay().
        val clock = MutableClock(baseNow)
        val api = FakeOpenArchiverApi(
            sourceList = listOf(SourceSummary("s1", "Primary")),
            pagesBySource = mapOf("s1" to listOf(sampleMail("m-retry", baseNow.minusSeconds(10)))),
        )
        val bodyRepo = RecordingBodyRepository { _, _ -> throw AppFailureException(AppFailure.Server) }
        val settingsRepo = FakeSettingsRepository(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L))
        val resultStore = FakePrefetchResultStore()
        val runner = createRunner(api, bodyRepo, FakeCacheManager(), settingsRepo, resultStore, clock = clock, maxConcurrency = 1)

        // Attempt 1 -> backoff 30s.
        val a1 = runner.run(stamp, 1L)
        assertEquals(PauseReason.NETWORK, a1.pauseReason)
        assertEquals(1, resultStore.current.consecutiveTransientFailures)
        assertEquals(baseNow.plusSeconds(30), resultStore.current.notBefore)
        assertTrue(resultStore.current.shouldScheduleRetry)

        // Calling before notBefore makes ZERO network requests!
        clock.advanceSeconds(15)
        runner.run(stamp, 1L)
        assertEquals(1, bodyRepo.calls.size)

        // Attempt 2 at T+30s -> backoff 60s.
        clock.advanceSeconds(15)
        runner.run(stamp, 1L)
        assertEquals(2, bodyRepo.calls.size)
        assertEquals(2, resultStore.current.consecutiveTransientFailures)
        assertEquals(baseNow.plusSeconds(90), resultStore.current.notBefore)
        assertTrue(resultStore.current.shouldScheduleRetry)

        // Attempt 3 at T+90s -> max 3 total attempts reached, no further auto-retry!
        clock.advanceSeconds(60)
        runner.run(stamp, 1L)
        assertEquals(3, bodyRepo.calls.size)
        assertEquals(3, resultStore.current.consecutiveTransientFailures)
        assertNull(resultStore.current.notBefore)
        assertFalse(resultStore.current.shouldScheduleRetry)

        // 2. 429 Retry-After > 30 minutes (both delta-seconds and HTTP-date) records exact notBefore without truncating!
        val deltaClock = MutableClock(baseNow)
        val longRetryAt = parseRetryAfter("7200", baseNow)!! // 2 hours > 30 min
        val rateLimitedStore = FakePrefetchResultStore()
        val rateLimitedBodyRepo = RecordingBodyRepository { _, _ ->
            throw AppFailureException(AppFailure.RateLimited(longRetryAt))
        }
        val rateLimitedRunner = createRunner(api, rateLimitedBodyRepo, FakeCacheManager(), settingsRepo, rateLimitedStore, clock = deltaClock, maxConcurrency = 1)

        val r429 = rateLimitedRunner.run(stamp, 1L)
        assertEquals(PauseReason.NETWORK, r429.pauseReason)
        assertEquals(baseNow.plusSeconds(7200), rateLimitedStore.current.notBefore)
        assertEquals(1, rateLimitedBodyRepo.calls.size)

        // Advancing 30 minutes (local max cap) STILL respects server's 2-hour Retry-After!
        deltaClock.advanceSeconds(1800)
        rateLimitedRunner.run(stamp, 1L)
        assertEquals("Must not truncate server Retry-After to 30 min", 1, rateLimitedBodyRepo.calls.size)

        // HTTP-date > 30 minutes:
        val httpDateStore = FakePrefetchResultStore()
        val httpDateRetryAt = parseRetryAfter("Tue, 08 Dec 2026 14:30:00 GMT", baseNow)!!
        val httpDateBodyRepo = RecordingBodyRepository { _, _ ->
            throw AppFailureException(AppFailure.RateLimited(httpDateRetryAt))
        }
        val httpDateRunner = createRunner(api, httpDateBodyRepo, FakeCacheManager(), settingsRepo, httpDateStore, clock = MutableClock(baseNow), maxConcurrency = 1)
        httpDateRunner.run(stamp, 1L)
        assertEquals(Instant.parse("2026-12-08T14:30:00Z"), httpDateStore.current.notBefore)

        // Persisted result snapshot contains zero sensitive data (no subject, mail ID, URL, or token).
        val snapshotText = httpDateStore.current.toString()
        assertFalse(snapshotText.contains("m-retry"))
        assertFalse(snapshotText.contains("archive.example"))
        assertFalse(snapshotText.contains("Subject"))
    }

    @Test
    fun staleSessionThrowsStaleSessionWithoutMutatingResultStore() = runBlocking {
        val resultStore = FakePrefetchResultStore()
        val settingsRepo = FakeSettingsRepository(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L))
        val runner = createRunner(
            api = FakeOpenArchiverApi(emptyList(), emptyMap()),
            bodyRepository = RecordingBodyRepository(),
            cacheManager = FakeCacheManager(),
            settingsRepository = settingsRepo,
            resultStore = resultStore,
            stampProvider = { stamp.copy(epoch = 99L) },
            clock = MutableClock(baseNow),
        )
        assertThrows(StaleSessionException::class.java) {
            runBlocking { runner.run(stamp, 1L) }
        }
        assertEquals(0, resultStore.saveCalls.get())
    }

    @Test
    fun cancelIdentityAbortsActiveAndQueuedRunsWithoutRefetchOrPostCancelResultSave() = runBlocking {
        val listingStarted = CompletableDeferred<Unit>()
        val listingCancelled = AtomicBoolean(false)
        val listingCalls = AtomicInteger(0)
        val bodyRepo = RecordingBodyRepository()
        val api = FakeOpenArchiverApi(
            sourceList = listOf(SourceSummary("s1", "Primary")),
            pagesBySource = mapOf("s1" to listOf(sampleMail("m-after-clear", baseNow.minusSeconds(10)))),
            onSources = {
                val callNum = listingCalls.incrementAndGet()
                if (callNum == 1) {
                    listingStarted.complete(Unit)
                    try {
                        CompletableDeferred<Unit>().await()
                    } catch (e: CancellationException) {
                        listingCancelled.set(true)
                        throw e
                    }
                }
            },
        )
        val settingsRepo = FakeSettingsRepository(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L))
        val resultStore = FakePrefetchResultStore()
        val runner = createRunner(api, bodyRepo, FakeCacheManager(), settingsRepo, resultStore, clock = MutableClock(baseNow))

        // Start Run 1 (active inside api.sources) and enqueue Run 2 (queued behind Run 1 on per-identity mutex).
        val run1 = async(Dispatchers.Default) { runner.run(stamp, 1L) }
        listingStarted.await()
        val run2 = async(Dispatchers.Default) { runner.run(stamp, 1L) }
        // Give Run 2 a moment to register as a queued waiter on the identity mutex.
        kotlinx.coroutines.delay(50)

        // cancelIdentity must cancel BOTH Run 1 and queued Run 2 and wait until both fully unwind.
        runner.cancelIdentity(identity)

        var run1Cancelled = false
        try {
            run1.await()
        } catch (_: CancellationException) {
            run1Cancelled = true
        }
        var run2Cancelled = false
        try {
            run2.await()
        } catch (_: CancellationException) {
            run2Cancelled = true
        }

        assertTrue("Active run must be cancelled", run1Cancelled)
        assertTrue("Queued waiter must be cancelled without running post-clear", run2Cancelled)
        assertTrue(listingCancelled.get())
        assertEquals("Queued waiter must NEVER call api.sources after cancelIdentity", 1, listingCalls.get())
        assertEquals("Neither run may refetch into cleared cache", 0, bodyRepo.calls.size)
        assertEquals("Cancelled runs must NEVER write resultStore after cancelIdentity", 0, resultStore.saveCalls.get())
    }

    @Test
    fun nonTransientPausesClearExpiredNotBeforeAndPreventRetryLoop() = runBlocking {
        val clock = MutableClock(baseNow)
        val networkFlow = MutableStateFlow(NetworkSnapshot(connected = true, validated = true, wifi = true, metered = false))
        val conditions = FakeDeviceConditionsProvider(DeviceConditions(batteryNotLow = true, storageNotLow = true))
        val settingsRepo = FakeSettingsRepository(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L))
        val expiredAt = baseNow.minusSeconds(10)

        // 1. Pre-flight ineligible network after expired transient notBefore -> clears notBefore & shouldScheduleRetry.
        val netStore = FakePrefetchResultStore(
            PrefetchStatusSnapshot(
                result = PrefetchResult(0, 0, 1, PauseReason.NETWORK, null),
                notBefore = expiredAt,
                consecutiveTransientFailures = 1,
            ),
        )
        networkFlow.value = NetworkSnapshot(connected = true, validated = true, wifi = false, metered = true)
        val runner = createRunner(
            api = FakeOpenArchiverApi(listOf(SourceSummary("s1", "Primary")), emptyMap()),
            bodyRepository = RecordingBodyRepository(),
            cacheManager = FakeCacheManager(),
            settingsRepository = settingsRepo,
            resultStore = netStore,
            networkProvider = FakeNetworkProvider(networkFlow),
            deviceConditionsProvider = conditions,
            clock = clock,
        )
        assertEquals(PauseReason.NETWORK, runner.run(stamp, 1L).pauseReason)
        assertNull(netStore.current.notBefore)
        assertEquals(0, netStore.current.consecutiveTransientFailures)
        assertFalse(netStore.current.shouldScheduleRetry)

        // 2. Pre-flight low battery after expired transient notBefore -> clears notBefore & shouldScheduleRetry.
        networkFlow.value = NetworkSnapshot(connected = true, validated = true, wifi = true, metered = false)
        conditions.current = DeviceConditions(batteryNotLow = false, storageNotLow = true)
        val batStore = FakePrefetchResultStore(
            PrefetchStatusSnapshot(
                result = PrefetchResult(0, 0, 1, PauseReason.NETWORK, null),
                notBefore = expiredAt,
                consecutiveTransientFailures = 1,
            ),
        )
        val batRunner = createRunner(
            api = FakeOpenArchiverApi(listOf(SourceSummary("s1", "Primary")), emptyMap()),
            bodyRepository = RecordingBodyRepository(),
            cacheManager = FakeCacheManager(),
            settingsRepository = settingsRepo,
            resultStore = batStore,
            networkProvider = FakeNetworkProvider(networkFlow),
            deviceConditionsProvider = conditions,
            clock = clock,
        )
        assertEquals(PauseReason.BATTERY, batRunner.run(stamp, 1L).pauseReason)
        assertNull(batStore.current.notBefore)
        assertEquals(0, batStore.current.consecutiveTransientFailures)
        assertFalse(batStore.current.shouldScheduleRetry)

        // 3. Pre-flight low storage after expired transient notBefore -> clears notBefore & shouldScheduleRetry.
        conditions.current = DeviceConditions(batteryNotLow = true, storageNotLow = false)
        val storStore = FakePrefetchResultStore(
            PrefetchStatusSnapshot(
                result = PrefetchResult(0, 0, 1, PauseReason.NETWORK, null),
                notBefore = expiredAt,
                consecutiveTransientFailures = 1,
            ),
        )
        val storRunner = createRunner(
            api = FakeOpenArchiverApi(listOf(SourceSummary("s1", "Primary")), emptyMap()),
            bodyRepository = RecordingBodyRepository(),
            cacheManager = FakeCacheManager(),
            settingsRepository = settingsRepo,
            resultStore = storStore,
            networkProvider = FakeNetworkProvider(networkFlow),
            deviceConditionsProvider = conditions,
            clock = clock,
        )
        assertEquals(PauseReason.STORAGE, storRunner.run(stamp, 1L).pauseReason)
        assertNull(storStore.current.notBefore)
        assertEquals(0, storStore.current.consecutiveTransientFailures)
        assertFalse(storStore.current.shouldScheduleRetry)

        // 4. Mid-run PARTIAL_SOURCES (non-transient) after expired notBefore -> clears notBefore & shouldScheduleRetry.
        conditions.current = DeviceConditions(batteryNotLow = true, storageNotLow = true)
        val partialStore = FakePrefetchResultStore(
            PrefetchStatusSnapshot(
                result = PrefetchResult(0, 0, 1, PauseReason.NETWORK, null),
                notBefore = expiredAt,
                consecutiveTransientFailures = 1,
            ),
        )
        val partialRunner = createRunner(
            api = FakeOpenArchiverApi(
                sourceList = listOf(SourceSummary("s1", "Good"), SourceSummary("s2", "Denied")),
                pagesBySource = mapOf("s1" to listOf(sampleMail("m-ok", baseNow.minusSeconds(10), sourceId = "s1"))),
                failingSources = mapOf("s2" to AppFailureException(AppFailure.CapabilityDenied)),
            ),
            bodyRepository = RecordingBodyRepository(),
            cacheManager = FakeCacheManager(),
            settingsRepository = settingsRepo,
            resultStore = partialStore,
            networkProvider = FakeNetworkProvider(networkFlow),
            deviceConditionsProvider = conditions,
            clock = clock,
        )
        assertEquals(PauseReason.PARTIAL_SOURCES, partialRunner.run(stamp, 1L).pauseReason)
        assertNull(partialStore.current.notBefore)
        assertEquals(0, partialStore.current.consecutiveTransientFailures)
        assertFalse(partialStore.current.shouldScheduleRetry)
    }

    @Test
    fun partialSourceRateLimit429ImmediatelyAbortsAndHonorsRetryAfter() = runBlocking {
        val retryAt = baseNow.plusSeconds(7200)
        val api = FakeOpenArchiverApi(
            sourceList = listOf(SourceSummary("s1", "Good"), SourceSummary("s2", "RateLimited")),
            pagesBySource = mapOf("s1" to listOf(sampleMail("m-1", baseNow.minusSeconds(10), sourceId = "s1"))),
            failingSources = mapOf("s2" to AppFailureException(AppFailure.RateLimited(retryAt))),
        )
        val bodyRepo = RecordingBodyRepository()
        val settingsRepo = FakeSettingsRepository(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L))
        val resultStore = FakePrefetchResultStore()
        val runner = createRunner(api, bodyRepo, FakeCacheManager(), settingsRepo, resultStore, clock = MutableClock(baseNow))

        val result = runner.run(stamp, 1L)
        assertEquals(PauseReason.NETWORK, result.pauseReason)
        assertEquals(0, result.completed)
        assertEquals("Must not fire detail requests after partial-source 429", 0, bodyRepo.calls.size)
        assertEquals(retryAt, resultStore.current.notBefore)
        assertEquals(1, resultStore.current.consecutiveTransientFailures)
    }

    @Test
    fun repeatedForegroundPreemptionsDoNotSilentlyDropPrefetchCandidate() = runBlocking {
        // Simulate a candidate being preempted 4 times in a row (> 2) before succeeding.
        val preemptionsRemaining = AtomicInteger(4)
        val attempts = AtomicInteger(0)
        val openPins = AtomicInteger(0)
        val api = FakeOpenArchiverApi(
            sourceList = listOf(SourceSummary("s1", "Primary")),
            pagesBySource = mapOf("s1" to listOf(sampleMail("m-preempted", baseNow.minusSeconds(10)))),
        )
        val bodyRepo = object : BodyRepository {
            override suspend fun ensureBody(key: MailKey, priority: FetchPriority): BodyHandle {
                attempts.incrementAndGet()
                if (preemptionsRemaining.getAndDecrement() > 0) {
                    // Simulate DownloadCoordinator pure-prefetch preemption while caller coroutine remains active.
                    throw CancellationException("Preempted by foreground")
                }
                return fakeBodyHandle(key, cacheGeneration = 1L, openPins = openPins)
            }
        }
        val settingsRepo = FakeSettingsRepository(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L))
        val runner = createRunner(api, bodyRepo, FakeCacheManager(), settingsRepo, FakePrefetchResultStore(), clock = MutableClock(baseNow), maxConcurrency = 1)

        val result = runner.run(stamp, 1L)
        assertEquals(5, attempts.get())
        assertEquals(1, result.completed)
        assertEquals(0, result.skipped)
        assertEquals(0, result.failed)
        assertEquals(PauseReason.NONE, result.pauseReason)
        assertEquals(0, openPins.get())
    }

    // --- Test fixtures ---

    private fun createRunner(
        api: OpenArchiverApi,
        bodyRepository: BodyRepository,
        cacheManager: CacheManager,
        settingsRepository: SettingsRepository,
        resultStore: PrefetchResultStore,
        readyIds: Set<String> = emptySet(),
        readyIdsProvider: (() -> Set<String>)? = null,
        knownUnavailable: Set<String> = emptySet(),
        stampProvider: () -> SessionStamp? = { stamp },
        networkProvider: NetworkEligibilityProvider = FakeNetworkProvider(
            MutableStateFlow(NetworkSnapshot(connected = true, validated = true, wifi = true, metered = false)),
        ),
        deviceConditionsProvider: DeviceConditionsProvider = FakeDeviceConditionsProvider(
            DeviceConditions(batteryNotLow = true, storageNotLow = true),
        ),
        clock: Clock = MutableClock(baseNow),
        maxConcurrency: Int = 2,
        candidateIdBudgetBytes: Long = CANDIDATE_ID_WORKING_SET_BUDGET_BYTES,
        persistentEpochFor: suspend (SessionStamp) -> Long = { it.epoch },
    ): PrefetchRunner = PrefetchRunner(
        api = api,
        bodyRepository = bodyRepository,
        cacheManagerFor = { cacheManager },
        settingsRepositoryFor = { settingsRepository },
        resultStoreFor = { resultStore },
        currentStamp = stampProvider,
        networkProvider = networkProvider,
        deviceConditionsProvider = deviceConditionsProvider,
        readReadyMailIds = { _, ids ->
            val currentReady = readyIdsProvider?.invoke() ?: readyIds
            ids.filterTo(HashSet()) { it in currentReady }
        },
        isKnownUnavailable = { key -> key.id in knownUnavailable },
        clock = clock,
        maxConcurrency = maxConcurrency,
        candidateIdBudgetBytes = candidateIdBudgetBytes,
        persistentEpochFor = persistentEpochFor,
    )

    @Test
    fun persistentAuthEpochSurvivesRestartAndClearsOnRotationRegardlessOfHashOrder() = runBlocking {
        val mail = sampleMail("m_auth_restart", baseNow.minusSeconds(10))
        val failWith401 = AtomicBoolean(true)
        val api = FakeOpenArchiverApi(
            sourceList = listOf(SourceSummary("s1", "Primary")),
            pagesBySource = mapOf("s1" to listOf(mail)),
            onSources = {
                if (failWith401.get()) throw AppFailureException(AppFailure.Authentication)
            },
        )
        val bodyRepo = RecordingBodyRepository()
        val settingsRepo = FakeSettingsRepository(SettingsSnapshot(PrefetchPolicy(), Appearance(), 512L * MIB, 1L))
        val resultStore = FakePrefetchResultStore()
        val networkFlow = MutableStateFlow(NetworkSnapshot(connected = true, validated = true, wifi = true, metered = false))

        var activeStamp = SessionStamp(identity, 2L)
        var currentPersistentEpoch = 900_000_000_000L // credential record B (after earlier rotation in Process 1)

        val runner = createRunner(
            api = api,
            bodyRepository = bodyRepo,
            cacheManager = FakeCacheManager(),
            settingsRepository = settingsRepo,
            resultStore = resultStore,
            stampProvider = { activeStamp },
            networkProvider = FakeNetworkProvider(networkFlow),
            persistentEpochFor = { currentPersistentEpoch },
        )

        // 1. Process 1 (in-memory epoch=2, credential B) hits 401 -> persists authFailedEpoch = persistentEpoch(B).
        val r1 = runner.run(activeStamp, 1L)
        assertEquals(PauseReason.AUTHENTICATION, r1.pauseReason)
        assertEquals(1, api.sourcesCalls.get())
        assertEquals(currentPersistentEpoch, resultStore.read().authFailedEpoch)

        // 2. Simulated OS process restart: SessionRuntime resets in-memory epoch back to 1,
        //    still using revoked credential B -> MUST stay suppressed (0 network calls)!
        activeStamp = SessionStamp(identity, 1L)
        val r2 = runner.run(activeStamp, 1L)
        assertEquals(PauseReason.AUTHENTICATION, r2.pauseReason)
        assertEquals("Restart with same revoked credential must NOT hit server", 1, api.sourcesCalls.get())

        // 3. User rotates token to credential C whose 63-bit hash is SMALLER than B's hash,
        //    AND process restarts with in-memory epoch=1 -> first paused on NETWORK (clears stale authFailedEpoch),
        //    then resumes on Wi-Fi and succeeds!
        currentPersistentEpoch = 100_000_000_000L // smaller than 900_000_000_000L
        failWith401.set(false)
        networkFlow.value = NetworkSnapshot(connected = true, validated = true, wifi = false, metered = false)
        val r3 = runner.run(activeStamp, 1L)
        assertEquals(PauseReason.NETWORK, r3.pauseReason)
        assertEquals(
            "Rotating to credential C with smaller hash must clear old authFailedEpoch even on non-auth pause",
            null,
            resultStore.read().authFailedEpoch,
        )

        networkFlow.value = NetworkSnapshot(connected = true, validated = true, wifi = true, metered = false)
        val r4 = runner.run(activeStamp, 1L)
        assertEquals(PauseReason.NONE, r4.pauseReason)
        assertEquals(1, r4.completed)
        assertEquals(2, api.sourcesCalls.get())
        assertEquals(null, resultStore.read().authFailedEpoch)
    }

    private fun sampleMail(
        id: String,
        sentAt: Instant? = baseNow,
        sourceId: String = "s1",
        sizeBytes: Long? = 1024L,
        idKey: IdentityKey = identity,
    ) = MailSummary(
        key = MailKey(idKey, id),
        sourceId = sourceId,
        subject = "Subject $id",
        senderAddress = "sender@example.test",
        senderName = "Sender",
        recipients = listOf("reader@example.test"),
        sentAt = sentAt,
        archivedAt = sentAt?.plusSeconds(5),
        sizeBytes = sizeBytes,
        storagePath = "storage/$id",
        attachments = AttachmentPresence.NO,
        completeness = MetadataCompleteness.LIST,
    )

    private fun detailJson(id: String, rawBytes: ByteArray): String {
        val sb = StringBuilder(rawBytes.size * 4 + 128)
        sb.append("""{"id":"$id","ingestionSourceId":"s1","subject":"Subject $id","sentAt":"2026-12-08T11:59:00Z","archivedAt":"2026-12-08T11:59:05Z","raw":{"type":"Buffer","data":[""")
        for (i in rawBytes.indices) {
            if (i > 0) sb.append(',')
            sb.append(rawBytes[i].toInt() and 0xFF)
        }
        sb.append("]}}")
        return sb.toString()
    }

    private fun fakeBodyHandle(
        key: MailKey,
        cacheGeneration: Long,
        openPins: AtomicInteger,
    ): BodyHandle {
        openPins.incrementAndGet()
        val pin = object : CachePin {
            private val closed = AtomicBoolean(false)
            override val key: MailKey = key
            override fun close() {
                if (closed.compareAndSet(false, true)) {
                    openPins.decrementAndGet()
                }
            }
        }
        return BodyHandle(
            key = key,
            headers = MailHeaders(emptyList(), emptyList(), emptyList(), emptyList(), "Subject", baseNow),
            manifestId = "${key.id}:m:$cacheGeneration:1",
            attachments = emptyList(),
            hasHtml = false,
            hasText = true,
            externalImages = emptyMap(),
            cacheGeneration = cacheGeneration,
            openHtmlStream = null,
            openTextStream = { ByteArrayInputStream("ok".toByteArray()) },
            cidProviders = emptyMap(),
            pin = pin,
        )
    }

    private class FakeOpenArchiverApi(
        private val sourceList: List<SourceSummary>,
        private val pagesBySource: Map<String, List<MailSummary>>,
        private val failingSources: Map<String, Throwable> = emptyMap(),
        private val onSources: suspend () -> Unit = {},
    ) : OpenArchiverApi {
        val sourcesCalls = AtomicInteger(0)
        val searchCalls = AtomicInteger(0)

        override suspend fun sources(stamp: SessionStamp): List<SourceSummary> {
            sourcesCalls.incrementAndGet()
            onSources()
            return sourceList
        }

        override suspend fun page(stamp: SessionStamp, sourceId: String, page: Int, limit: Int): ArchivePage {
            failingSources[sourceId]?.let { throw it }
            val all = pagesBySource[sourceId].orEmpty()
            val from = ((page - 1) * limit).coerceAtMost(all.size)
            val to = (from + limit).coerceAtMost(all.size)
            return ArchivePage(items = all.subList(from, to), total = all.size.toLong(), page = page, limit = limit)
        }

        override suspend fun search(stamp: SessionStamp, query: SearchQuery): SearchPage {
            searchCalls.incrementAndGet()
            fail("PrefetchRunner must NEVER invoke api.search()")
            error("unreachable")
        }

        override suspend fun facets(stamp: SessionStamp, field: String, query: String): List<String> {
            fail("PrefetchRunner must NEVER invoke api.facets()")
            error("unreachable")
        }
    }

    private data class BodyCall(val key: MailKey, val priority: FetchPriority)

    private inner class RecordingBodyRepository(
        private val generation: AtomicLong = AtomicLong(1L),
        private val onEnsure: suspend (MailKey, FetchPriority) -> Unit = { _, _ -> },
    ) : BodyRepository {
        val calls = CopyOnWriteArrayList<BodyCall>()
        val openPins = AtomicInteger(0)

        override suspend fun ensureBody(key: MailKey, priority: FetchPriority): BodyHandle {
            calls += BodyCall(key, priority)
            onEnsure(key, priority)
            return fakeBodyHandle(key, generation.get(), openPins)
        }
    }

    private class FailingReadStateStore : ReadStateStore {
        val touches = AtomicInteger(0)
        override suspend fun markSwipe(key: MailKey, facts: ReadFacts): UndoReadToken? {
            touches.incrementAndGet()
            fail("Prefetch must NEVER call ReadStateStore.markSwipe")
            return null
        }
        override suspend fun markOpened(key: MailKey) {
            touches.incrementAndGet()
            fail("Prefetch must NEVER call ReadStateStore.markOpened")
        }
        override suspend fun undo(token: UndoReadToken): Boolean {
            touches.incrementAndGet()
            fail("Prefetch must NEVER call ReadStateStore.undo")
            return false
        }
        override fun observe(key: MailKey, facts: ReadFacts): Flow<ReadStatus> {
            touches.incrementAndGet()
            fail("Prefetch must NEVER call ReadStateStore.observe")
            return MutableStateFlow(ReadStatus.UNKNOWN)
        }
        override suspend fun setReadBatch(
            items: List<Pair<MailKey, ReadFacts>>,
            read: Boolean,
        ): BatchUndoReadToken? {
            touches.incrementAndGet()
            fail("Prefetch must NEVER call ReadStateStore.setReadBatch")
            return null
        }
        override suspend fun undoBatch(token: BatchUndoReadToken): Int {
            touches.incrementAndGet()
            fail("Prefetch must NEVER call ReadStateStore.undoBatch")
            return 0
        }
        override fun observeOverrides(): Flow<Map<String, Boolean>> {
            touches.incrementAndGet()
            fail("Prefetch must NEVER call ReadStateStore.observeOverrides")
            return MutableStateFlow(emptyMap())
        }
        override fun resolveStatus(facts: ReadFacts, overrideRead: Boolean?): ReadStatus {
            touches.incrementAndGet()
            fail("Prefetch must NEVER call ReadStateStore.resolveStatus")
            return ReadStatus.UNKNOWN
        }
        override suspend fun deleteByMailIds(mailIds: Collection<String>) {
            touches.incrementAndGet()
            fail("Prefetch must NEVER call ReadStateStore.deleteByMailIds")
        }
    }

    private class FakeSettingsRepository(initial: SettingsSnapshot) : SettingsRepository {
        private val flow = MutableStateFlow(initial)
        override fun observe(): Flow<SettingsSnapshot> = flow.asStateFlow()
        override suspend fun updatePrefetch(policy: PrefetchPolicy) {
            val prev = flow.value
            flow.value = prev.copy(prefetch = policy, revision = prev.revision + 1L)
        }
        override suspend fun updateAppearance(appearance: Appearance) {
            flow.value = flow.value.copy(appearance = appearance)
        }
    }

    private class FakePrefetchResultStore(
        initial: PrefetchStatusSnapshot = PrefetchStatusSnapshot(PrefetchResult(0, 0, 0, PauseReason.NONE, null)),
    ) : PrefetchResultStore {
        private val flow = MutableStateFlow(initial)
        val saveCalls = AtomicInteger(0)
        val current: PrefetchStatusSnapshot get() = flow.value
        override fun observe(): Flow<PrefetchStatusSnapshot> = flow.asStateFlow()
        override suspend fun read(): PrefetchStatusSnapshot = flow.value
        override suspend fun save(snapshot: PrefetchStatusSnapshot) {
            saveCalls.incrementAndGet()
            flow.value = snapshot
        }
    }

    private class FakeCacheManager(
        private val usedBytes: Long = 0L,
        private val limitBytes: Long = 512L * MIB,
    ) : CacheManager {
        val generation = AtomicLong(1L)
        override suspend fun ticket(stamp: SessionStamp, priority: FetchPriority): CacheTicket =
            CacheTicket(stamp, generation.get(), priority)
        override suspend fun reserve(ticket: CacheTicket, bytes: Long): Reservation = object : Reservation {
            override val ticket: CacheTicket = ticket
            override val reservedBytes: Long = bytes
            override val remainingBytes: Long = bytes
            override fun close() = Unit
        }
        override suspend fun <T> writeMetadata(ticket: CacheTicket, growthPages: Int, block: suspend (MailCacheDatabase) -> T): T {
            error("Not used in fake")
        }
        override suspend fun pin(key: MailKey): CachePin = object : CachePin {
            override val key: MailKey = key
            override fun close() = Unit
        }
        override suspend fun usage(): CacheUsage = CacheUsage(0L, usedBytes, 0L, 0L, limitBytes)
    }

    private class FakeNetworkProvider(
        private val state: MutableStateFlow<NetworkSnapshot>,
    ) : NetworkEligibilityProvider {
        override fun currentSnapshot(): NetworkSnapshot = state.value
        override fun observe(): Flow<NetworkSnapshot> = state.asStateFlow()
    }

    private class FakeDeviceConditionsProvider(
        @Volatile var current: DeviceConditions,
    ) : DeviceConditionsProvider {
        override fun currentConditions(): DeviceConditions = current
    }

    private class MutableClock(initial: Instant) : Clock() {
        @Volatile var now: Instant = initial
        fun advanceSeconds(seconds: Long) {
            now = now.plusSeconds(seconds)
        }
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = now
    }

    private class InMemoryBodyStorageBackend : BodyStorageBackend {
        val openPins = AtomicInteger(0)
        private val objects = ConcurrentHashMap<ObjectId, Pair<CacheObjectKind, ByteArray>>()
        private val committedObjects = ConcurrentHashMap.newKeySet<ObjectId>()
        private val readySnapshots = ConcurrentHashMap<String, ReadyBodySnapshot>()
        private val nextId = AtomicLong(1L)

        fun committedMailIds(): Set<String> = readySnapshots.keys.toSet()
        fun uncommittedObjectCount(): Int = objects.keys.count { it !in committedObjects }

        override suspend fun pin(key: MailKey): CachePin {
            openPins.incrementAndGet()
            return object : CachePin {
                private val closed = AtomicBoolean(false)
                override val key: MailKey = key
                override fun close() {
                    if (closed.compareAndSet(false, true)) openPins.decrementAndGet()
                }
            }
        }

        override suspend fun readReadySnapshot(stamp: SessionStamp, mailId: String): ReadyBodySnapshot? =
            readySnapshots[mailId]

        override suspend fun isObjectCommitted(stamp: SessionStamp, objectId: ObjectId): Boolean =
            objectId in committedObjects

        override suspend fun verifyObject(objectId: ObjectId, expectedKind: CacheObjectKind): Boolean =
            objects[objectId]?.first == expectedKind

        override suspend fun writeObject(ticket: CacheTicket, kind: CacheObjectKind, source: InputStream): ObjectId {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = source.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            val id = ObjectId.generate()
            objects[id] = kind to out.toByteArray()
            return id
        }

        override fun openObject(objectId: ObjectId): InputStream =
            ByteArrayInputStream(objects.getValue(objectId).second)

        override suspend fun deleteObjectIfUncommitted(stamp: SessionStamp, objectId: ObjectId) {
            if (objectId !in committedObjects) {
                objects.remove(objectId)
            }
        }

        override suspend fun commit(ticket: CacheTicket, stagedBody: StagedBody) {
            committedObjects += stagedBody.mime
            stagedBody.html?.let { committedObjects += it }
            stagedBody.text?.let { committedObjects += it }
            committedObjects.addAll(stagedBody.cid.values)
            committedObjects.addAll(stagedBody.attachmentObjects)
            val manifest = BodyManifestEntity(
                mailId = stagedBody.key.id,
                mimeObjectId = stagedBody.mime.value,
                htmlObjectId = stagedBody.html?.value,
                textObjectId = stagedBody.text?.value,
                cidMapJson = "{}",
                attachmentsJson = "[]",
                headersJson = stagedBody.headersJson ?: "{}",
                externalImagesJson = stagedBody.externalImagesJson ?: "{}",
                generation = ticket.generation,
                committedAtMillis = 1L,
            )
            readySnapshots[stagedBody.key.id] = ReadyBodySnapshot(CacheBodyState.READY, manifest)
        }

        override suspend fun reconcile() = Unit
    }

    private suspend fun <T> Flow<T>.valueOrFirst(): T =
        if (this is MutableStateFlow<T>) value else this.first()
}
