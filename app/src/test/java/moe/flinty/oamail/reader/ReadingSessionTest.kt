package moe.flinty.oamail.reader

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import moe.flinty.oamail.attachment.DefaultShareLeaseStore
import moe.flinty.oamail.attachment.ShareLeaseBackend
import moe.flinty.oamail.attachment.ShareLeaseMetadata
import moe.flinty.oamail.attachment.ShareLeaseStatus
import moe.flinty.oamail.attachment.validateAttachmentOpenMode
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.CachePin
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.DownloadCoordinator
import moe.flinty.oamail.state.ReadFacts
import moe.flinty.oamail.state.ReadRecordEntity
import moe.flinty.oamail.state.ReadStateStore
import moe.flinty.oamail.state.UndoReadToken
import moe.flinty.oamail.state.resolveReadStatus
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReadingSessionTest {
    private val identityA = IdentityKey("https://archive-a.example/api/v1/", "reader-a")
    private val identityB = IdentityKey("https://archive-b.example/api/v1/", "reader-b")
    private val mailKeyA = MailKey(identityA, "mail-read-1")

    private class MutableClock(var current: Instant) : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId) = this
        override fun instant(): Instant = current
        fun advance(duration: Duration) {
            current = current.plus(duration)
        }
    }

    private class InMemoryReadStateStore(
        private val identity: IdentityKey,
        private val baseline: Instant,
    ) : ReadStateStore {
        private val versionCounter = AtomicLong(0L)
        private val records = MutableStateFlow<Map<String, ReadRecordEntity>>(emptyMap())
        val markOpenedCalls = AtomicInteger(0)

        override suspend fun markSwipe(key: MailKey, facts: ReadFacts): UndoReadToken? {
            require(key.identity == identity)
            val existing = records.value[key.id]
            if (resolveReadStatus(facts, baseline, hasOverride = existing != null) != ReadStatus.UNREAD) {
                return null
            }
            val next = versionCounter.incrementAndGet()
            records.value = records.value + (key.id to ReadRecordEntity(key.id, next))
            return UndoReadToken(key, next, existing)
        }

        override suspend fun markOpened(key: MailKey) {
            require(key.identity == identity)
            markOpenedCalls.incrementAndGet()
            val next = versionCounter.incrementAndGet()
            records.value = records.value + (key.id to ReadRecordEntity(key.id, next))
        }

        override suspend fun undo(token: UndoReadToken): Boolean {
            require(token.key.identity == identity)
            val current = records.value[token.key.id] ?: return false
            if (current.version != token.appliedVersion) return false
            val previous = token.previous
            records.value = if (previous == null) {
                records.value - token.key.id
            } else {
                records.value + (token.key.id to previous)
            }
            return true
        }

        override fun observe(key: MailKey, facts: ReadFacts): Flow<ReadStatus> =
            records.map { map -> resolveReadStatus(facts, baseline, hasOverride = map.containsKey(key.id)) }
    }

    private class FakeReadingBackend(
        var bodyState: CacheBodyState = CacheBodyState.READY,
        var currentGeneration: Long = 1L,
        var failCacheMarkOpened: Boolean = false,
    ) : ReadingCacheBackend {
        val markCacheOpenedCalls = AtomicInteger(0)
        var lastOpenedMailId: String? = null
        var lastAccessMillis: Long? = null

        override suspend fun isReadyForGeneration(
            stamp: SessionStamp,
            mailId: String,
            expectedGeneration: Long,
        ): Boolean = bodyState == CacheBodyState.READY && currentGeneration == expectedGeneration

        override suspend fun markCacheOpened(
            stamp: SessionStamp,
            mailId: String,
            expectedGeneration: Long,
            lastAccessMillis: Long,
        ) {
            if (failCacheMarkOpened) {
                throw AppFailureException(AppFailure.Storage)
            }
            markCacheOpenedCalls.incrementAndGet()
            lastOpenedMailId = mailId
            this.lastAccessMillis = lastAccessMillis
        }
    }

    private fun testBodyHandle(
        key: MailKey = mailKeyA,
        generation: Long = 1L,
        pinClosedFlag: AtomicBoolean = AtomicBoolean(false),
    ): BodyHandle {
        val pin = object : CachePin {
            override val key: MailKey = key
            override fun close() {
                pinClosedFlag.set(true)
            }
        }
        return BodyHandle(
            key = key,
            headers = MailHeaders(
                from = listOf(Mailbox("alice@example.test", "Alice")),
                to = listOf(Mailbox("me@example.test", "Me")),
                cc = emptyList(),
                bcc = emptyList(),
                subject = "Test",
                sentAt = Instant.parse("2026-12-08T12:00:00Z"),
            ),
            manifestId = "${key.id}:manifest:$generation",
            attachments = emptyList(),
            hasHtml = true,
            hasText = true,
            externalImages = emptyMap(),
            cacheGeneration = generation,
            openHtmlStream = { ByteArrayInputStream("<html><body>Hello</body></html>".toByteArray()) },
            openTextStream = { ByteArrayInputStream("Hello".toByteArray()) },
            cidProviders = emptyMap(),
            pin = pin,
        )
    }

    @Test
    fun stalePresentationCannotMarkMailRead() = runTest {
        var reads = 0
        val gate = PresentationGate("current") { reads++ }
        gate.presented("old")
        assertEquals(0, reads)
        gate.presented("current")
        gate.presented("current")
        assertEquals(1, reads)
    }

    @Test
    fun readingSessionMarksReadOnceSurvivesRotationBlocksLateAndHiddenAndBeatsStaleSwipeUndo() = runTest {
        val baseline = Instant.parse("2026-12-08T00:00:00Z")
        val facts = ReadFacts(
            sentAt = Instant.parse("2026-12-08T12:00:00Z"),
            archivedAt = Instant.parse("2026-12-08T12:01:00Z"),
        )
        val readStore = InMemoryReadStateStore(identityA, baseline)
        val backend = FakeReadingBackend(currentGeneration = 7L)
        val stamp = SessionStamp(identityA, 1L)
        val pinClosed = AtomicBoolean(false)
        val handle = testBodyHandle(mailKeyA, generation = 7L, pinClosedFlag = pinClosed)

        val visibilityEvents = mutableListOf<Boolean>()
        val closedImageSessions = mutableListOf<String>()
        val session = ReadingSession(
            bodyHandle = handle,
            readStateStore = readStore,
            cacheBackend = backend,
            currentStamp = { stamp },
            onSetExternalImageVisible = { _, visible -> visibilityEvents += visible },
            onCloseExternalImageSession = { bodySession -> closedImageSessions += bodySession.id },
            clockMillis = { 1_765_200_000_000L },
        )

        // Prior swipe mark creates an UndoReadToken before user opens the mail.
        val swipeUndo = readStore.markSwipe(mailKeyA, facts)
        assertNotNull(swipeUndo)

        // 1. Stale sessionId does nothing.
        session.presented("stale-session-id")
        assertEquals(0, readStore.markOpenedCalls.get())
        assertEquals(0, backend.markCacheOpenedCalls.get())

        // 2. Hidden session pauses external images AND does not mark read!
        session.setVisible(false)
        assertEquals(listOf(false), visibilityEvents)
        session.presented(session.id)
        assertEquals(0, readStore.markOpenedCalls.get())

        // 3. Visible session commits first presentation ONCE.
        val rendererDetached = AtomicInteger(0)
        session.attachRenderer { rendererDetached.incrementAndGet() }
        session.setVisible(true)
        assertEquals(listOf(false, true), visibilityEvents)

        session.presented(session.id)
        assertEquals(1, readStore.markOpenedCalls.get())
        assertEquals(1, backend.markCacheOpenedCalls.get())
        assertEquals(mailKeyA.id, backend.lastOpenedMailId)
        assertEquals(1_765_200_000_000L, backend.lastAccessMillis)

        // Old swipe undo token MUST NOT revert markOpened!
        assertFalse("Old swipe UndoReadToken must fail after markOpened", readStore.undo(swipeUndo!!))
        assertEquals(ReadStatus.READ, readStore.observe(mailKeyA, facts).first())

        // 4. Screen rotation: detachRenderer() frees old renderer WITHOUT closing BodyHandle or repeating markOpened!
        session.detachRenderer()
        assertEquals(1, rendererDetached.get())
        assertFalse("detachRenderer must NOT close ViewModel-owned BodyHandle", handle.isClosed)
        assertFalse("detachRenderer must NOT release CachePin", pinClosed.get())
        assertTrue("detachRenderer must NOT revoke external image session / once consent", closedImageSessions.isEmpty())

        // New renderer re-attaches after rotation and fires presented(session.id) again -> still 1 markOpened!
        session.attachRenderer { rendererDetached.incrementAndGet() }
        session.presented(session.id)
        assertEquals(1, readStore.markOpenedCalls.get())
        assertEquals(1, backend.markCacheOpenedCalls.get())

        // 5. Close releases renderer, BodyHandle, CachePin, and external image session!
        session.close()
        session.close() // idempotent
        assertEquals(2, rendererDetached.get())
        assertTrue(handle.isClosed)
        assertTrue(pinClosed.get())
        assertEquals(listOf(session.id), closedImageSessions)
    }

    @Test
    fun closeAndStaleGenerationBlockLatePresentationAndCacheErrorPreservesReadState() = runTest {
        val baseline = Instant.parse("2026-12-08T00:00:00Z")
        val facts = ReadFacts(
            sentAt = Instant.parse("2026-12-08T12:00:00Z"),
            archivedAt = Instant.parse("2026-12-08T12:01:00Z"),
        )
        val stamp = SessionStamp(identityA, 1L)

        // A. Late presented() after close() MUST NOT mark mail read.
        val readStoreA = InMemoryReadStateStore(identityA, baseline)
        val closedSession = ReadingSession(
            bodyHandle = testBodyHandle(mailKeyA, generation = 1L),
            readStateStore = readStoreA,
            cacheBackend = FakeReadingBackend(currentGeneration = 1L),
            currentStamp = { stamp },
        )
        closedSession.close()
        closedSession.presented(closedSession.id)
        assertEquals(0, readStoreA.markOpenedCalls.get())

        // B. Stale cacheGeneration or non-READY body state MUST NOT mark mail read.
        val readStoreB = InMemoryReadStateStore(identityA, baseline)
        val staleGenSession = ReadingSession(
            bodyHandle = testBodyHandle(mailKeyA, generation = 1L),
            readStateStore = readStoreB,
            cacheBackend = FakeReadingBackend(currentGeneration = 2L),
            currentStamp = { stamp },
        )
        staleGenSession.presented(staleGenSession.id)
        assertEquals(0, readStoreB.markOpenedCalls.get())
        staleGenSession.close()

        // C. Cache metadata update failure MUST keep ReadStateStore.markOpened AND surface storage error!
        val readStoreC = InMemoryReadStateStore(identityA, baseline)
        val reportedErrors = mutableListOf<AppFailure>()
        val failCacheSession = ReadingSession(
            bodyHandle = testBodyHandle(mailKeyA, generation = 3L),
            readStateStore = readStoreC,
            cacheBackend = FakeReadingBackend(currentGeneration = 3L, failCacheMarkOpened = true),
            currentStamp = { stamp },
            onCacheMetadataError = { reportedErrors += it },
        )
        try {
            failCacheSession.presented(failCacheSession.id)
            fail("Expected storage error to surface when cache openedByUser update fails")
        } catch (ex: AppFailureException) {
            assertEquals(AppFailure.Storage, ex.failure)
        }
        assertEquals(1, readStoreC.markOpenedCalls.get())
        assertEquals(ReadStatus.READ, readStoreC.observe(mailKeyA, facts).first())
        assertEquals(listOf(AppFailure.Storage), reportedErrors)
        // Repeat presentation after failure must NOT double-call markOpened!
        failCacheSession.presented(failCacheSession.id)
        assertEquals(1, readStoreC.markOpenedCalls.get())
        failCacheSession.close()

        // D. Prefetch or failed body load MUST NEVER create a ReadingSession or call markOpened!
        val readStoreD = InMemoryReadStateStore(identityA, baseline)
        val fakeBodyRepo = object : BodyRepository {
            override suspend fun ensureBody(key: MailKey, priority: FetchPriority): BodyHandle {
                throw AppFailureException(AppFailure.CorruptContent)
            }
        }
        try {
            ReadingSession.open(
                key = mailKeyA,
                priority = FetchPriority.PREFETCH,
                bodyRepository = fakeBodyRepo,
                readStateStore = readStoreD,
                cacheBackend = FakeReadingBackend(),
                currentStamp = { stamp },
            )
            fail("Prefetch must never create a ReadingSession")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        try {
            ReadingSession.open(
                key = mailKeyA,
                priority = FetchPriority.FOREGROUND,
                bodyRepository = fakeBodyRepo,
                readStateStore = readStoreD,
                cacheBackend = FakeReadingBackend(),
                currentStamp = { stamp },
            )
            fail("Failed body parse must not create a ReadingSession")
        } catch (ex: AppFailureException) {
            assertEquals(AppFailure.CorruptContent, ex.failure)
        }
        assertEquals(0, readStoreD.markOpenedCalls.get())
    }

    @Test
    fun shareLeaseStoreEnforcesHighEntropyNoSecretsInUriTenMinTtlRevokeAndPipeCancelAndReadOnlyMode() = runTest {
        val clock = MutableClock(Instant.parse("2026-12-08T12:00:00Z"))
        var activeStamp = SessionStamp(identityA, 1L)
        var currentGen = 5L
        val secretObjId = ObjectId.generate()
        val payload = "sensitive-pdf-bytes".toByteArray()
        val activePins = ConcurrentHashMap<MailKey, AtomicInteger>()

        val leaseBackend = object : ShareLeaseBackend {
            override suspend fun currentGeneration(stamp: SessionStamp): Long = currentGen

            override suspend fun verifyAttachment(
                stamp: SessionStamp,
                key: MailKey,
                objectId: ObjectId,
                requestedDisplayName: String,
                requestedMimeType: String?,
            ): ShareLeaseMetadata? {
                if (objectId != secretObjId || key.identity != identityA) return null
                return ShareLeaseMetadata(
                    displayName = moe.flinty.oamail.attachment.safeDisplayFilename(requestedDisplayName),
                    mimeType = moe.flinty.oamail.attachment.normalizedAttachmentMimeType(requestedMimeType),
                    plaintextBytes = payload.size.toLong(),
                )
            }

            override suspend fun pin(key: MailKey): CachePin {
                activePins.computeIfAbsent(key) { AtomicInteger(0) }.incrementAndGet()
                val closed = AtomicBoolean(false)
                return object : CachePin {
                    override val key: MailKey = key
                    override fun close() {
                        if (closed.compareAndSet(false, true)) {
                            activePins[key]?.decrementAndGet()
                        }
                    }
                }
            }

            override suspend fun openObject(identity: IdentityKey, objectId: ObjectId): InputStream {
                require(identity == identityA && objectId == secretObjId)
                return ByteArrayInputStream(payload)
            }
        }

        val authority = "moe.flinty.oamail.debug.attachments"
        val store = DefaultShareLeaseStore(
            authority = authority,
            currentStamp = { activeStamp },
            backend = leaseBackend,
            clock = clock,
        )

        // 1. Grant returns high-entropy random token URI exposing ZERO ObjectId / path / identity!
        val uriStr1 = store.grantUriString(
            key = mailKeyA,
            objectId = secretObjId,
            displayName = "../../evil\u202Efdp.pdf",
            mimeType = "APPLICATION/PDF; charset=utf-8",
        )
        val uriStr2 = store.grantUriString(mailKeyA, secretObjId)
        assertNotEquals("Each lease token must be uniquely random", uriStr1, uriStr2)
        assertTrue(uriStr1.startsWith("content://$authority/lease/"))
        assertFalse("URI must never contain ObjectId", uriStr1.contains(secretObjId.value))
        assertFalse("URI must never contain identity", uriStr1.contains("reader-a"))
        assertFalse("URI must never contain mailId", uriStr1.contains(mailKeyA.id))
        val token1 = store.parseTokenFromUriString(uriStr1)
        assertNotNull(token1)
        assertEquals(64, token1!!.length)

        // 2. Metadata query returns sanitized displayName & exact size; open returns exact bytes holding CachePin!
        val queryMeta = store.queryActiveLease(token1)
        assertNotNull(queryMeta)
        assertEquals("evilfdp.pdf", queryMeta!!.displayName)
        assertEquals("application/pdf", queryMeta.mimeType)
        assertEquals(payload.size.toLong(), queryMeta.plaintextBytes)

        val pipeCancelled = AtomicBoolean(false)
        val openSession = store.openActiveLease(token1) { pipeCancelled.set(true) }
        assertNotNull(openSession)
        assertEquals(1, activePins[mailKeyA]?.get())
        assertArrayEquals(payload, openSession!!.stream.use { it.readBytes() })

        // 3. After 10-minute TTL expires: NEW open/query is rejected, while ALREADY-OPEN pipe keeps its pin until closed!
        clock.advance(Duration.ofMinutes(10))
        assertNull("Expired lease must fail query", store.queryActiveLease(token1))
        assertNull("Expired lease must fail new open", store.openActiveLease(token1) {})
        assertEquals("Already-open pipe must keep its CachePin across TTL expiry", 1, activePins[mailKeyA]?.get())
        assertFalse(pipeCancelled.get())
        openSession.close()
        assertEquals(0, activePins[mailKeyA]?.get())

        // 4. Cross-identity switch rejects existing lease immediately!
        val uriStr3 = store.grantUriString(mailKeyA, secretObjId)
        val token3 = store.parseTokenFromUriString(uriStr3)!!
        activeStamp = SessionStamp(identityB, 2L)
        assertNull("Cross-identity query must fail", store.queryActiveLease(token3))
        assertNull("Cross-identity open must fail", store.openActiveLease(token3) {})
        activeStamp = SessionStamp(identityA, 1L)
        assertNotNull(store.queryActiveLease(token3))

        // 5. revokeIdentity immediately cancels active pipes AND invalidates future opens!
        val pipe2Cancelled = AtomicBoolean(false)
        val openSession2 = store.openActiveLease(token3) { pipe2Cancelled.set(true) }
        assertNotNull(openSession2)
        assertEquals(1, activePins[mailKeyA]?.get())

        store.revokeIdentity(identityA)
        assertTrue("revokeIdentity must cancel active pipes immediately", pipe2Cancelled.get())
        assertNull(store.queryActiveLease(token3))
        assertNull(store.openActiveLease(token3) {})
        openSession2!!.close()
        assertEquals(0, activePins[mailKeyA]?.get())

        // 6. Generation bump invalidates existing lease immediately; forged/traversal/query URIs rejected!
        val uriStr4 = store.grantUriString(mailKeyA, secretObjId)
        val token4 = store.parseTokenFromUriString(uriStr4)!!
        assertNotNull(store.queryActiveLease(token4))
        currentGen++
        assertNull("Cache generation bump must invalidate lease query", store.queryActiveLease(token4))
        assertNull("Cache generation bump must invalidate lease open", store.openActiveLease(token4) {})
        assertNull(store.parseTokenFromUriString("content://$authority/lease/$token4?extra=1"))
        assertNull(store.parseTokenFromUriString("content://$authority/lease/$token4?"))
        assertNull(store.parseTokenFromUriString("content://$authority/lease/$token4#frag"))
        assertNull(store.parseTokenFromUriString("content://$authority/lease/$token4#"))
        assertNull(store.parseTokenFromUriString("content://$authority/lease/$token4/"))
        assertNull(store.parseTokenFromUriString("content://$authority//lease//$token4"))
        assertNull(store.parseTokenFromUriString("content://$authority/%6cease/$token4"))
        assertNull(store.parseTokenFromUriString("content://$authority/lease/%61${token4.drop(1)}"))
        assertNull(store.parseTokenFromUriString("content://user@$authority/lease/$token4"))
        assertNull(store.parseTokenFromUriString("content://$authority/lease/../$token4"))
        assertNull(store.parseTokenFromUriString("content://other.authority/lease/$token4"))
        assertNull(store.parseTokenFromUriString("content://$authority/lease/not-hex-token"))

        // 7. Strict mode validation accepts ONLY exact "r" and throws SecurityException for any write mode!
        validateAttachmentOpenMode("r")
        for (badMode in listOf("w", "rw", "rwt", "wa", "wt", "", "r ", "R")) {
            try {
                validateAttachmentOpenMode(badMode)
                fail("Mode '$badMode' must throw SecurityException")
            } catch (_: SecurityException) {
                // expected
            }
        }
        assertEquals(ShareLeaseStatus.ACTIVE, ShareLeaseStatus.ACTIVE)
    }

    @Test
    fun readingSessionWithExternalImageLoaderPreservesAllowOnceAcrossRotationRevokesOnCloseAndDoesNotWaitOnImages() = runTest {
        val baseline = Instant.parse("2026-12-08T00:00:00Z")
        val stamp = SessionStamp(identityA, 1L)
        val readStore = InMemoryReadStateStore(identityA, baseline)
        val backend = FakeReadingBackend(currentGeneration = 4L)
        val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val policy = ExternalImagePolicy(MutableStateFlow(emptySet()), policyScope)
        val loader = ExternalImageLoader(
            policy = policy,
            downloadCoordinator = DownloadCoordinator(2),
            stampProvider = { stamp },
        )

        val handle = testBodyHandle(mailKeyA, generation = 4L)
        val readingSession = ReadingSession(
            bodyHandle = handle,
            readStateStore = readStore,
            cacheBackend = backend,
            currentStamp = { stamp },
            onSetExternalImageVisible = { sid, visible -> loader.setSessionVisible(sid, visible) },
            onCloseExternalImageSession = { bodySession -> loader.closeSession(bodySession) },
        )
        val bodySession = readingSession.bodySession!!
        loader.attachSession(bodySession, ExternalImagePolicy.extractUniqueSender(handle.headers), visible = true)

        try {
            // Presentation marks read immediately even though external images are denied/blocked!
            val blockedImg = loader.load(bodySession, "image/1", "https://cdn.example.test/x.png".toHttpUrl())
            assertEquals(ImageBlockReason.NOT_CONSENTED, (blockedImg as ImageResult.Blocked).reason)
            readingSession.presented(readingSession.id)
            assertEquals(1, readStore.markOpenedCalls.get())

            // Grant allowOnce -> detachRenderer() (rotation) preserves allowOnce; close() revokes it!
            policy.allowOnce(readingSession.id)
            assertTrue(policy.isAllowed(readingSession.id, "alice@example.test"))

            readingSession.detachRenderer()
            assertTrue("Rotation detachRenderer must keep allowOnce intact", policy.isAllowed(readingSession.id, "alice@example.test"))
            assertFalse(bodySession.isClosed)

            readingSession.close()
            assertFalse("ReadingSession.close() must revoke allowOnce", policy.isAllowed(readingSession.id, "alice@example.test"))
            assertTrue("ReadingSession.close() must close BodySession", bodySession.isClosed)
            assertTrue("ReadingSession.close() must close BodyHandle", handle.isClosed)
        } finally {
            readingSession.close()
            loader.close()
            policy.close()
            policyScope.cancel()
        }
    }

    @Test
    fun deferredPreconditionsDoNotConsumeGateAndConcurrentPresentedDoesNotClobberCacheErrorAndGrowthPagesScale() = runTest {
        // 1. Growth-page estimation scales for up to 4 MiB + 4 MiB READY mail rows without hitting SQLITE_FULL.
        assertEquals(4, estimateMarkOpenedGrowthPages(0L))
        assertEquals(4 + 50, estimateMarkOpenedGrowthPages(100L * 1024L))
        assertEquals(4 + 4096, estimateMarkOpenedGrowthPages(8L * MIB))

        val baseline = Instant.parse("2026-12-08T00:00:00Z")
        val stamp = SessionStamp(identityA, 1L)

        // 2. Mid-flight precondition failure (body transitions to READY later) must NOT permanently consume PresentationGate!
        val readStoreDefer = InMemoryReadStateStore(identityA, baseline)
        val backendDefer = FakeReadingBackend(bodyState = CacheBodyState.STAGING, currentGeneration = 1L)
        val deferSession = ReadingSession(
            bodyHandle = testBodyHandle(mailKeyA, generation = 1L),
            readStateStore = readStoreDefer,
            cacheBackend = backendDefer,
            currentStamp = { stamp },
        )
        deferSession.presented(deferSession.id)
        assertEquals("Precondition deferral must not mark read", 0, readStoreDefer.markOpenedCalls.get())

        // Now READY -> subsequent presented(id) MUST succeed once!
        backendDefer.bodyState = CacheBodyState.READY
        deferSession.presented(deferSession.id)
        assertEquals("Subsequent visible+READY presented must mark read once", 1, readStoreDefer.markOpenedCalls.get())
        assertEquals(1, backendDefer.markCacheOpenedCalls.get())
        deferSession.presented(deferSession.id)
        assertEquals(1, readStoreDefer.markOpenedCalls.get())
        deferSession.close()

        // 3. Concurrent presented(id) calls must NOT clobber or steal a cache-update storage error!
        val readStoreRace = InMemoryReadStateStore(identityA, baseline)
        val enteredCacheUpdate = CompletableDeferred<Unit>()
        val releaseCacheFailure = CompletableDeferred<Unit>()
        val racingBackend = object : ReadingCacheBackend {
            override suspend fun isReadyForGeneration(
                stamp: SessionStamp,
                mailId: String,
                expectedGeneration: Long,
            ): Boolean = true

            override suspend fun markCacheOpened(
                stamp: SessionStamp,
                mailId: String,
                expectedGeneration: Long,
                lastAccessMillis: Long,
            ) {
                enteredCacheUpdate.complete(Unit)
                releaseCacheFailure.await()
                throw AppFailureException(AppFailure.Storage)
            }
        }
        val raceSession = ReadingSession(
            bodyHandle = testBodyHandle(mailKeyA, generation = 2L),
            readStateStore = readStoreRace,
            cacheBackend = racingBackend,
            currentStamp = { stamp },
        )

        val firstCall = async(Dispatchers.IO) {
            runCatching { raceSession.presented(raceSession.id) }
        }
        enteredCacheUpdate.await()
        // Launch a concurrent second presented(id) while call #1 is inside markCacheOpened!
        val secondCall = async(Dispatchers.IO) {
            runCatching { raceSession.presented(raceSession.id) }
        }
        Thread.sleep(40L)
        releaseCacheFailure.complete(Unit)

        val firstOutcome = firstCall.await()
        val secondOutcome = secondCall.await()
        assertTrue("First call must surface AppFailureException(Storage)", firstOutcome.exceptionOrNull() is AppFailureException)
        assertEquals(AppFailure.Storage, (firstOutcome.exceptionOrNull() as AppFailureException).failure)
        assertTrue("Second call must observe already-consumed gate cleanly", secondOutcome.isSuccess)
        assertEquals(1, readStoreRace.markOpenedCalls.get())
        raceSession.close()
    }
}
