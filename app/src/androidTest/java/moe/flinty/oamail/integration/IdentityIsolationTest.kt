package moe.flinty.oamail.integration

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyStore
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.cache.AttachmentEntity
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.DatabaseFactory
import moe.flinty.oamail.cache.EncryptedObjectStore
import moe.flinty.oamail.cache.IdentityStorageRuntime
import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.cache.StagedBody
import moe.flinty.oamail.cache.StaleCacheGenerationException
import moe.flinty.oamail.connection.CONNECTION_JOURNAL
import moe.flinty.oamail.connection.Capability
import moe.flinty.oamail.connection.ConfirmationRequiredException
import moe.flinty.oamail.connection.ConnectionCapabilities
import moe.flinty.oamail.connection.ConnectionCoordinator
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.DefaultConnectionRepository
import moe.flinty.oamail.connection.IdentityLifecycle
import moe.flinty.oamail.connection.SavedConnection
import moe.flinty.oamail.connection.SessionNetwork
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.connection.TestCertificates
import moe.flinty.oamail.connection.VaultRecords
import moe.flinty.oamail.connection.VerifiedConnection
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.mail.DownloadCoordinator
import moe.flinty.oamail.mail.FetchedMime
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.LocalSearch
import moe.flinty.oamail.mail.MailRepository
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.MailWindow
import moe.flinty.oamail.mail.MetadataCompleteness
import moe.flinty.oamail.prefetch.DefaultPrefetchScheduler
import moe.flinty.oamail.prefetch.TriggerReason
import moe.flinty.oamail.prefetch.oneTimeWorkName
import moe.flinty.oamail.prefetch.periodicWorkName
import moe.flinty.oamail.prefetch.retryWorkName
import moe.flinty.oamail.reader.DefaultBodyRepository
import moe.flinty.oamail.state.Appearance
import moe.flinty.oamail.state.CachePolicyEntity
import moe.flinty.oamail.state.DefaultImagePermissionStore
import moe.flinty.oamail.state.DefaultReadStateStore
import moe.flinty.oamail.state.PrefetchPolicy
import moe.flinty.oamail.state.ReadFacts
import moe.flinty.oamail.state.ReadingDensity
import moe.flinty.oamail.state.ThemeMode
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IdentityIsolationTest {
    private lateinit var baseContext: Context
    private lateinit var isolated: IsolatedTestContext
    private lateinit var vault: CredentialVault
    private lateinit var factory: DatabaseFactory
    private lateinit var gateway: RecordingWorkManagerGateway

    private val stacks = mutableListOf<IdentityTestStack>()
    private val keyAliases = mutableListOf<String>()
    private val tempRoots = mutableListOf<File>()

    private val baseUrlA = "https://archive.example/oa/api/v1/"
    private val baseUrlB = "https://archive.example/team-b/api/v1/"
    private val identityAlpha = IdentityKey(baseUrlA, "user-alpha")
    private val identityBeta = IdentityKey(baseUrlA, "user-beta")
    private val identitySubpathB = IdentityKey(baseUrlB, "user-alpha")
    private val initialBaseline = Instant.parse("2026-12-08T10:00:00Z")

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        isolated = createIsolatedTestContext(baseContext, "idiso")
        keyAliases += isolated.keyAlias
        tempRoots += isolated.rootDir
        vault = CredentialVault(isolated.context)
        factory = DatabaseFactory(isolated.context, vault)
        gateway = RecordingWorkManagerGateway()
    }

    @After
    fun tearDown() {
        runBlocking {
            stacks.forEach { runCatching { it.close() } }
            stacks.clear()
        }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keyAliases.forEach { alias ->
            runCatching {
                if (store.containsAlias(alias)) store.deleteEntry(alias)
            }
        }
        tempRoots.forEach { dir -> dir.deleteRecursively() }
    }

    @Test
    fun sameIdentityTokenAndCertificateRotationPreservesBaselineUserStateAndCacheAndRejectsStaleEpochCommit() = runBlocking<Unit> {
        val stack = createStack()
        stack.verifiedUserId = identityAlpha.userId
        stack.verifiedBaselineCandidate = initialBaseline

        // 1. Initial connection with token-v1 + imported client cert v1.
        val draft1 = stack.connectionRepository.createDraft(baseUrlA, "fictitious-token-v1")
        val p12V1 = TestCertificates.p12("client-v1" to TestCertificates.leaf())
        val pw1 = "fixture-password".toCharArray()
        stack.connectionRepository.importPkcs12(draft1.handle.id, p12V1.inputStream(), pw1, "client-v1")
        p12V1.fill(0)
        val saved1 = stack.connectionRepository.commit(
            stack.connectionRepository.test(draft1.handle.id),
            confirmIdentityChange = false,
        )
        assertEquals(identityAlpha, saved1.identity)
        assertEquals(initialBaseline, saved1.baseline)
        assertNotNull(saved1.certificateRecord)
        val stamp1 = requireNotNull(stack.sessionRuntime.current.value)

        // 2. Populate user state (read records, image permissions, custom settings, custom cache limit)
        //    and committed READY cache mail.
        val handle1 = stack.storageRuntime.getOrOpen(identityAlpha)
        val customLimit = 16L * MIB
        handle1.userStateDatabase.cachePolicyDao().upsert(
            CachePolicyEntity(id = 1, limitBytes = customLimit, cacheGeneration = 1L),
        )
        handle1.settingsRepository.updateAppearance(
            Appearance(theme = ThemeMode.DARK, dynamicColor = false, density = ReadingDensity.COMFORTABLE),
        )
        handle1.settingsRepository.updatePrefetch(
            PrefetchPolicy(enabled = true, days = 14, count = 50, maxMimeMb = 2, wifiOnly = true, intervalMinutes = 30L),
        )
        val unreadFacts = ReadFacts(
            sentAt = initialBaseline.plusSeconds(120),
            archivedAt = initialBaseline.plusSeconds(180),
        )
        val readStore1 = DefaultReadStateStore(identityAlpha, saved1.baseline, handle1.userStateDatabase)
        val permStore1 = DefaultImagePermissionStore(identityAlpha, handle1.userStateDatabase)
        readStore1.markOpened(MailKey(identityAlpha, "m-read"))
        permStore1.allow("trusted-sender@example.test")

        val epoch1Ticket = handle1.cacheManager.ticket(stamp1, FetchPriority.FOREGROUND)
        handle1.cacheManager.writeMetadata(epoch1Ticket, growthPages = 6) { db ->
            db.mailDao().upsertAll(
                listOf(
                    syntheticMailEntity("m-cached", openedByUser = true),
                    syntheticMailEntity("m-stale-inflight", openedByUser = false),
                ),
            )
        }
        val cachedMimeBytes = "Cached-MIME-Survives-Rotation".toByteArray()
        val cachedHtmlBytes = "<p>Cached HTML survives rotation</p>".toByteArray()
        val cachedMimeId = handle1.objectStore.write(epoch1Ticket, CacheObjectKind.MIME, ByteArrayInputStream(cachedMimeBytes))
        val cachedHtmlId = handle1.objectStore.write(epoch1Ticket, CacheObjectKind.HTML, ByteArrayInputStream(cachedHtmlBytes))
        handle1.committer.commit(
            epoch1Ticket,
            StagedBody(
                key = MailKey(identityAlpha, "m-cached"),
                mime = cachedMimeId,
                html = cachedHtmlId,
                text = null,
                cid = emptyMap(),
                attachmentObjects = emptyList(),
            ),
        )

        // Stage an in-flight epoch-1 object BEFORE credential/certificate rotation.
        val staleEpochObject = handle1.objectStore.write(
            epoch1Ticket,
            CacheObjectKind.MIME,
            ByteArrayInputStream("stale-epoch-payload".toByteArray()),
        )

        // 3. Rotate BOTH token and client certificate for the SAME identity.
        //    Supply a newer baselineCandidate to prove rotation preserves original T0.
        stack.verifiedBaselineCandidate = initialBaseline.plusSeconds(86_400L)
        val draft2 = stack.connectionRepository.createDraft(baseUrlA, "fictitious-token-v2")
        val p12V2 = TestCertificates.p12("client-v2" to TestCertificates.leaf())
        val pw2 = "fixture-password".toCharArray()
        stack.connectionRepository.importPkcs12(draft2.handle.id, p12V2.inputStream(), pw2, "client-v2")
        p12V2.fill(0)
        val saved2 = stack.connectionRepository.commit(
            stack.connectionRepository.test(draft2.handle.id),
            confirmIdentityChange = false,
        )
        val stamp2 = requireNotNull(stack.sessionRuntime.current.value)

        // Baseline, identity, rotated secrets, and bumped session epoch assertions.
        assertEquals(identityAlpha, saved2.identity)
        assertEquals("Same-identity rotation MUST keep original baseline", initialBaseline, saved2.baseline)
        assertTrue("Epoch must advance on rotation (${stamp2.epoch} > ${stamp1.epoch})", stamp2.epoch > stamp1.epoch)
        assertNotEquals(saved1.credentialRecord, saved2.credentialRecord)
        assertNotEquals(saved1.certificateRecord, saved2.certificateRecord)
        assertEquals("fictitious-token-v2", vault.open(saved2.credentialRecord).decodeToString())
        assertNotNull(stack.connectionRepository.savedCertificateSummary())

        // 4. Verify persistent user state AND mail cache survived rotation intact.
        val handle2 = stack.storageRuntime.getOrOpen(identityAlpha)
        val readStore2 = DefaultReadStateStore(identityAlpha, saved2.baseline, handle2.userStateDatabase)
        val permStore2 = DefaultImagePermissionStore(identityAlpha, handle2.userStateDatabase)
        assertEquals(ReadStatus.READ, readStore2.observe(MailKey(identityAlpha, "m-read"), unreadFacts).first())
        assertEquals(ReadStatus.UNREAD, readStore2.observe(MailKey(identityAlpha, "m-unread"), unreadFacts).first())
        assertEquals(setOf("trusted-sender@example.test"), permStore2.allowed.first())
        val settings2 = handle2.settingsRepository.observe().first()
        assertEquals(customLimit, settings2.cacheLimitBytes)
        assertEquals(ThemeMode.DARK, settings2.appearance.theme)
        assertEquals(ReadingDensity.COMFORTABLE, settings2.appearance.density)
        assertEquals(14, settings2.prefetch.days)

        handle2.cacheManager.readExistingCache(stamp2) { db ->
            assertEquals(CacheBodyState.READY, db.mailDao().findById("m-cached")?.bodyState)
        }
        assertArrayEquals(cachedMimeBytes, handle2.objectStore.open(cachedMimeId).use { it.readBytes() })
        assertArrayEquals(cachedHtmlBytes, handle2.objectStore.open(cachedHtmlId).use { it.readBytes() })

        // 5. Stale epoch-1 in-flight request MUST be rejected from committing, writing metadata,
        //    writing new objects, or obtaining a network client.
        expectThrowable(StaleSessionException::class.java) {
            handle2.committer.commit(
                epoch1Ticket,
                StagedBody(
                    key = MailKey(identityAlpha, "m-stale-inflight"),
                    mime = staleEpochObject,
                    html = null,
                    text = null,
                    cid = emptyMap(),
                    attachmentObjects = emptyList(),
                ),
            )
        }
        expectThrowable(StaleSessionException::class.java) {
            handle2.cacheManager.writeMetadata(epoch1Ticket, growthPages = 2) { db ->
                db.mailDao().upsert(syntheticMailEntity("should-not-write-stale-epoch"))
            }
        }
        expectThrowable(StaleSessionException::class.java) {
            handle2.objectStore.write(
                epoch1Ticket,
                CacheObjectKind.TEXT,
                ByteArrayInputStream("stale".toByteArray()),
            )
        }
        expectThrowable(StaleSessionException::class.java) {
            stack.sessionNetwork.client(stamp1)
        }

        handle2.cacheManager.readExistingCache(stamp2) { db ->
            assertEquals(CacheBodyState.METADATA_ONLY, db.mailDao().findById("m-stale-inflight")?.bodyState)
            assertNull(db.mailDao().findById("should-not-write-stale-epoch"))
            assertEquals(CacheBodyState.READY, db.mailDao().findById("m-cached")?.bodyState)
        }

        // 6. Token-only rotation via createDraftFromSaved(keepCertificate = true) also preserves baseline & cert.
        val draft3 = stack.connectionRepository.createDraftFromSaved(
            token = "fictitious-token-v3",
            keepCertificate = true,
        )
        val saved3 = stack.connectionRepository.commit(
            stack.connectionRepository.test(draft3.handle.id),
            confirmIdentityChange = false,
        )
        assertEquals(initialBaseline, saved3.baseline)
        assertNotNull(saved3.certificateRecord)
        assertEquals("fictitious-token-v3", vault.open(saved3.credentialRecord).decodeToString())
        assertTrue(stack.sessionRuntime.current.value!!.epoch > stamp2.epoch)
    }

    @Test
    fun changingUserInterruptedMidPurgeResumesJournalOnRestartAndNeverShowsOldIdentityMails() = runBlocking<Unit> {
        verifyInterruptedIdentitySwitchPurgeAndRestart(
            oldIdentity = identityAlpha,
            newIdentity = identityBeta,
            newApiBase = baseUrlA,
        )
    }

    @Test
    fun changingInstanceSubpathInterruptedMidPurgeResumesJournalAndIsolatesIdentities() = runBlocking<Unit> {
        verifyInterruptedIdentitySwitchPurgeAndRestart(
            oldIdentity = identityAlpha,
            newIdentity = identitySubpathB,
            newApiBase = baseUrlB,
        )
    }

    @Test
    fun clearAttachmentsAndClearAllCacheRejectLateInFlightCommitsViaGenerationWithoutTriggeringPrefetch() = runBlocking<Unit> {
        val stack = createStack()
        stack.verifiedUserId = identityAlpha.userId
        stack.verifiedBaselineCandidate = initialBaseline
        val saved = stack.connect(baseUrlA, "fictitious-clear-token")
        val stamp = requireNotNull(stack.sessionRuntime.current.value)

        val handle = stack.storageRuntime.getOrOpen(identityAlpha)
        val customLimit = 16L * MIB
        handle.userStateDatabase.cachePolicyDao().upsert(
            CachePolicyEntity(id = 1, limitBytes = customLimit, cacheGeneration = 1L),
        )
        val readStore = DefaultReadStateStore(identityAlpha, saved.baseline, handle.userStateDatabase)
        val permStore = DefaultImagePermissionStore(identityAlpha, handle.userStateDatabase)
        val unreadFacts = ReadFacts(
            sentAt = initialBaseline.plusSeconds(300),
            archivedAt = initialBaseline.plusSeconds(360),
        )
        readStore.markOpened(MailKey(identityAlpha, "m-att"))
        permStore.allow("keep-me@example.test")

        // Schedule periodic + immediate prefetch work beforehand so we can verify cancel behavior.
        val initialSettings = handle.settingsRepository.observe().first()
        stack.prefetchScheduler.reconcile(stamp, initialSettings)
        stack.prefetchScheduler.trigger(stamp, TriggerReason.MANUAL_REFRESH)

        // Populate m-att with READY body + standalone attachment + embedded attachment metadata.
        val gen1Ticket = handle.cacheManager.ticket(stamp, FetchPriority.FOREGROUND)
        assertEquals(1L, gen1Ticket.generation)
        handle.cacheManager.writeMetadata(gen1Ticket, growthPages = 6) { db ->
            db.mailDao().upsertAll(
                listOf(
                    syntheticMailEntity("m-att", openedByUser = true),
                    syntheticMailEntity("m-late-body", openedByUser = false),
                ),
            )
        }
        val bodyMime = handle.objectStore.write(
            gen1Ticket,
            CacheObjectKind.MIME,
            ByteArrayInputStream(ByteArray(32 * 1_024) { 0x11 }),
        )
        val standaloneAtt = handle.objectStore.write(
            gen1Ticket,
            CacheObjectKind.ATTACHMENT,
            ByteArrayInputStream(ByteArray(96 * 1_024) { 0x22 }),
        )
        handle.committer.commit(
            gen1Ticket,
            StagedBody(
                key = MailKey(identityAlpha, "m-att"),
                mime = bodyMime,
                html = null,
                text = null,
                cid = emptyMap(),
                attachmentObjects = listOf(standaloneAtt),
                attachmentRows = listOf(
                    AttachmentEntity(
                        id = "att-standalone-1",
                        mailId = "m-att",
                        remoteAttachmentId = "rem-1",
                        partId = null,
                        filename = "statement.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = 96L * KIB,
                        storagePath = "storage/statement",
                        objectId = standaloneAtt.value,
                        embedded = false,
                        sha256 = null,
                    ),
                    AttachmentEntity(
                        id = "att-embedded-1",
                        mailId = "m-att",
                        remoteAttachmentId = null,
                        partId = "1.2",
                        filename = "embedded.png",
                        mimeType = "image/png",
                        sizeBytes = 40_000L,
                        storagePath = null,
                        objectId = null,
                        embedded = true,
                        sha256 = null,
                    ),
                ),
            ),
        )

        // --- Part A: clearAttachments() while an older in-flight attachment result returns ---
        val lateStandaloneObj = handle.objectStore.write(
            gen1Ticket,
            CacheObjectKind.ATTACHMENT,
            ByteArrayInputStream(ByteArray(48 * 1_024) { 0x33 }),
        )
        gateway.clearRecordings()

        val clearAttResult = handle.maintenance.clearAttachments()
        assertTrue("Expected reclaimed standalone bytes >= 96 KiB", clearAttResult.reclaimedBytes >= 96L * KIB)
        assertEquals(40_000L, clearAttResult.embeddedBytesNotReclaimable)
        val genAfterClearAtt = handle.userStateDatabase.cachePolicyDao().get()!!.cacheGeneration
        assertTrue("clearAttachments must bump cacheGeneration", genAfterClearAtt > gen1Ticket.generation)
        assertTrue(
            "clearAttachments must NOT immediately trigger one-time/retry prefetch",
            gateway.oneTimeEnqueued.isEmpty(),
        )
        assertTrue(
            "clearAttachments must cancel pending transient one-time work",
            oneTimeWorkName(identityAlpha) in gateway.cancelledUniqueNames,
        )
        assertTrue(
            "clearAttachments must cancel pending retry work",
            retryWorkName(identityAlpha) in gateway.cancelledUniqueNames,
        )
        assertFalse(
            "clearAttachments must preserve periodic schedule",
            periodicWorkName(identityAlpha) in gateway.cancelledUniqueNames,
        )

        // Older in-flight gen1Ticket MUST be rejected from committing the late attachment!
        expectThrowable(StaleCacheGenerationException::class.java) {
            handle.cacheManager.writeMetadata(gen1Ticket, growthPages = 4) { db ->
                db.attachmentDao().updateObjectId("att-standalone-1", lateStandaloneObj.value)
            }
        }
        handle.cacheManager.readExistingCache(stamp) { db ->
            assertEquals(CacheBodyState.READY, db.mailDao().findById("m-att")?.bodyState)
            val rows = db.attachmentDao().findByMailId("m-att").associateBy { it.id }
            assertNull("Stale gen1 attachment must not resurrect objectId", rows.getValue("att-standalone-1").objectId)
        }

        // --- Part B: clearMailCache() while an older in-flight body download returns ---
        val gen2Ticket = handle.cacheManager.ticket(stamp, FetchPriority.FOREGROUND)
        assertEquals(genAfterClearAtt, gen2Ticket.generation)
        val lateMimeObj = handle.objectStore.write(
            gen2Ticket,
            CacheObjectKind.MIME,
            ByteArrayInputStream(
                syntheticMultipartMime(
                    subject = "Late In-Flight Body",
                    plainBody = "Must be rejected after clearMailCache",
                    htmlBody = "<p>Late body</p>",
                    cidContentId = null,
                ),
            ),
        )

        val fetchEntered = CompletableDeferred<Unit>()
        val allowFetchReturn = CompletableDeferred<Unit>()
        val delayedMailRepo = object : MailRepository {
            override fun list(query: ListQuery): Flow<MailWindow> = emptyFlow()
            override suspend fun loadNext() = Unit
            override suspend fun refresh() = Unit
            override suspend fun retryFailed() = Unit
            override suspend fun fetchMime(key: MailKey, priority: FetchPriority): FetchedMime {
                fetchEntered.complete(Unit)
                allowFetchReturn.await()
                return FetchedMime(
                    ticket = gen2Ticket,
                    metadata = MailSummary(
                        key = key,
                        sourceId = "src-1",
                        subject = "Late In-Flight Body",
                        senderAddress = "sender@example.test",
                        senderName = "Sender",
                        recipients = listOf("reader@example.test"),
                        sentAt = initialBaseline.plusSeconds(500),
                        archivedAt = initialBaseline.plusSeconds(510),
                        sizeBytes = 512L,
                        storagePath = "storage/late",
                        attachments = AttachmentPresence.NO,
                        completeness = MetadataCompleteness.DETAIL,
                    ),
                    attachments = emptyList(),
                    objectId = lateMimeObj,
                )
            }
        }
        val bodyRepo = DefaultBodyRepository(
            mailRepository = delayedMailRepo,
            currentStamp = { stack.sessionRuntime.current.value ?: throw StaleSessionException() },
            storageHandleFor = { stack.storageRuntime.getOrOpen(it) },
        )

        val inFlightBodyJob = async(Dispatchers.IO) {
            runCatching {
                bodyRepo.ensureBody(MailKey(identityAlpha, "m-late-body"), FetchPriority.FOREGROUND).close()
            }
        }
        fetchEntered.await()

        gateway.clearRecordings()
        handle.maintenance.clearMailCache()

        val genAfterClearAll = handle.userStateDatabase.cachePolicyDao().get()!!.cacheGeneration
        assertTrue("clearMailCache must bump cacheGeneration", genAfterClearAll > gen2Ticket.generation)
        assertFalse("mail_cache.db must be deleted by clearMailCache", factory.mailCacheFile(identityAlpha).exists())
        assertTrue(
            "clearMailCache must NOT immediately trigger prefetch",
            gateway.oneTimeEnqueued.isEmpty(),
        )
        assertTrue(
            "clearMailCache must cancel pending transient one-time work",
            oneTimeWorkName(identityAlpha) in gateway.cancelledUniqueNames,
        )
        assertTrue(
            "clearMailCache must cancel pending retry work",
            retryWorkName(identityAlpha) in gateway.cancelledUniqueNames,
        )
        assertFalse(
            "clearMailCache must keep periodic schedule intact",
            periodicWorkName(identityAlpha) in gateway.cancelledUniqueNames,
        )

        // Release the older in-flight result -> MUST fail with StaleCacheGenerationException (or CorruptContent
        // if lateMimeObj was already deleted by clearMailCache) and NEVER recreate mail_cache.db!
        allowFetchReturn.complete(Unit)
        val lateCommitResult = inFlightBodyJob.await()
        assertTrue("Older in-flight body download must fail after clearMailCache", lateCommitResult.isFailure)
        val lateError = lateCommitResult.exceptionOrNull()
        assertTrue(
            "Expected StaleCacheGenerationException or CorruptContent (deleted staged object), got $lateError",
            lateError is StaleCacheGenerationException ||
                (lateError is AppFailureException && lateError.failure == AppFailure.CorruptContent),
        )

        // Direct committer check with gen2Ticket MUST explicitly reject with StaleCacheGenerationException.
        expectThrowable(StaleCacheGenerationException::class.java) {
            handle.committer.commit(
                gen2Ticket,
                StagedBody(
                    key = MailKey(identityAlpha, "m-late-body"),
                    mime = lateMimeObj,
                    html = null,
                    text = null,
                    cid = emptyMap(),
                    attachmentObjects = emptyList(),
                ),
            )
        }

        assertFalse("Cleared mail_cache.db must NOT be resurrected by late commit", factory.mailCacheFile(identityAlpha).exists())
        assertEquals(0L, handle.cacheManager.usage().reserved)

        // Persistent user state and configured cache limit MUST survive clearMailCache intact.
        assertEquals(ReadStatus.READ, readStore.observe(MailKey(identityAlpha, "m-att"), unreadFacts).first())
        assertEquals(setOf("keep-me@example.test"), permStore.allowed.first())
        assertEquals(customLimit, handle.userStateDatabase.cachePolicyDao().get()!!.limitBytes)
    }

    @Test
    fun redProofIdentityAndGenerationAssertionsCatchStaleWriteAndMissingPurge() = runBlocking<Unit> {
        // RED-proof 1: A broken CacheManager fake that skips SessionStamp.epoch & cacheGeneration
        // validation accepts stale writes; our expectThrowable(StaleSessionException / StaleCacheGenerationException)
        // assertions MUST catch it!
        val staleTicket = moe.flinty.oamail.cache.CacheTicket(
            stamp = moe.flinty.oamail.core.SessionStamp(identityAlpha, 1L),
            generation = 1L,
            priority = FetchPriority.FOREGROUND,
        )
        val brokenManager = object : moe.flinty.oamail.cache.CacheManager {
            override suspend fun ticket(stamp: moe.flinty.oamail.core.SessionStamp, priority: FetchPriority) = staleTicket
            override suspend fun reserve(ticket: moe.flinty.oamail.cache.CacheTicket, bytes: Long) =
                object : moe.flinty.oamail.cache.Reservation {
                    override val ticket = ticket
                    override val reservedBytes = bytes
                    override val remainingBytes = bytes
                    override fun close() = Unit
                }
            override suspend fun <T> writeMetadata(
                ticket: moe.flinty.oamail.cache.CacheTicket,
                growthPages: Int,
                block: suspend (moe.flinty.oamail.cache.MailCacheDatabase) -> T,
            ): T {
                // Bug: accepts stale epoch & generation without throwing!
                @Suppress("UNCHECKED_CAST")
                return Unit as T
            }
            override suspend fun pin(key: MailKey) = object : moe.flinty.oamail.cache.CachePin {
                override val key = key
                override fun close() = Unit
            }
            override suspend fun usage() = moe.flinty.oamail.cache.CacheUsage(0L, 0L, 0L, 0L, 16L * MIB)
        }
        expectThrowable(AssertionError::class.java) {
            expectThrowable(StaleSessionException::class.java) {
                brokenManager.writeMetadata(staleTicket, growthPages = 1) { Unit }
            }
        }
        expectThrowable(AssertionError::class.java) {
            expectThrowable(StaleCacheGenerationException::class.java) {
                brokenManager.writeMetadata(staleTicket, growthPages = 1) { Unit }
            }
        }

        // RED-proof 2: A broken cache clear hook that immediately triggers one-time prefetch on the
        // real RecordingWorkManagerGateway MUST be caught by our gateway.oneTimeEnqueued.isEmpty() check.
        val probeGateway = RecordingWorkManagerGateway()
        probeGateway.enqueueUniqueWork(
            moe.flinty.oamail.prefetch.ScheduledOneTimeWork(
                uniqueWorkName = oneTimeWorkName(identityAlpha),
                existingPolicy = androidx.work.ExistingWorkPolicy.KEEP,
                initialDelayMillis = 0L,
                constraints = androidx.work.Constraints.NONE,
                inputData = androidx.work.Data.EMPTY,
                tags = emptySet(),
            ),
        )
        expectThrowable(AssertionError::class.java) {
            assertTrue("clearMailCache must not immediately trigger prefetch", probeGateway.oneTimeEnqueued.isEmpty())
        }

        // RED-proof 3: A broken IdentityLifecycle.Participant that forgets to delete old identity's
        // mail-cache directory during stopAndPurge MUST be caught by our directory purge assertion.
        val leakedDir = File(isolated.rootDir, "leaked-old-identity").apply { mkdirs() }
        val brokenParticipant = object : IdentityLifecycle.Participant {
            override suspend fun stop(identity: IdentityKey) = Unit
            override suspend fun stopAndPurge(identity: IdentityKey) = Unit // Bug: fails to delete leakedDir!
            override suspend fun stopAll() = Unit
            override suspend fun stopAndPurgeAll() = Unit
        }
        brokenParticipant.stopAndPurge(identityAlpha)
        expectThrowable(AssertionError::class.java) {
            assertFalse("Old identity cache dir must be purged", leakedDir.exists())
        }
        leakedDir.deleteRecursively()
        Unit
    }

    private suspend fun verifyInterruptedIdentitySwitchPurgeAndRestart(
        oldIdentity: IdentityKey,
        newIdentity: IdentityKey,
        newApiBase: String,
    ) {
        val faults = FaultInjector()
        val partialPurgeMarkerDeleted = java.util.concurrent.atomic.AtomicBoolean(false)
        val stack1 = createStack(
            faults = faults,
            onPartialPurgeBeforeFault = { targetIdentity ->
                // Simulate a partial purge (deleting one file inside old mail-cache) right before crash.
                val partialMarker = File(factory.mailCacheDir(targetIdentity), "partial-purge-marker")
                if (partialMarker.exists()) {
                    partialPurgeMarkerDeleted.set(partialMarker.delete())
                }
            },
        )
        stack1.verifiedUserId = oldIdentity.userId
        stack1.verifiedBaselineCandidate = initialBaseline
        val savedOld = stack1.connect(oldIdentity.apiBase, "fictitious-old-token")
        val oldStamp = requireNotNull(stack1.sessionRuntime.current.value)

        // Populate oldIdentity with user state, cached READY mail, and periodic prefetch work.
        val oldHandle = stack1.storageRuntime.getOrOpen(oldIdentity)
        val oldReadStore = DefaultReadStateStore(oldIdentity, savedOld.baseline, oldHandle.userStateDatabase)
        val oldPermStore = DefaultImagePermissionStore(oldIdentity, oldHandle.userStateDatabase)
        oldReadStore.markOpened(MailKey(oldIdentity, "old-secret-mail-1"))
        oldPermStore.allow("old-trusted@example.test")

        val oldTicket = oldHandle.cacheManager.ticket(oldStamp, FetchPriority.FOREGROUND)
        oldHandle.cacheManager.writeMetadata(oldTicket, growthPages = 6) { db ->
            db.mailDao().upsert(
                syntheticMailEntity(
                    id = "old-secret-mail-1",
                    subject = "Confidential Old Identity Subject",
                    openedByUser = true,
                ),
            )
        }
        val oldMime = oldHandle.objectStore.write(
            oldTicket,
            CacheObjectKind.MIME,
            ByteArrayInputStream("old-identity-secret-body".toByteArray()),
        )
        oldHandle.committer.commit(
            oldTicket,
            StagedBody(
                key = MailKey(oldIdentity, "old-secret-mail-1"),
                mime = oldMime,
                html = null,
                text = null,
                cid = emptyMap(),
                attachmentObjects = emptyList(),
            ),
        )
        File(factory.mailCacheDir(oldIdentity), "partial-purge-marker").writeText("partial")
        stack1.prefetchScheduler.reconcile(oldStamp, oldHandle.settingsRepository.observe().first())

        // Unconfirmed identity switch MUST fail with ConfirmationRequiredException and keep oldIdentity intact.
        stack1.verifiedUserId = newIdentity.userId
        stack1.verifiedBaselineCandidate = initialBaseline.plusSeconds(7_200L)
        val switchDraft = stack1.connectionRepository.createDraft(newApiBase, "fictitious-new-token")
        val verifiedSwitch = stack1.connectionRepository.test(switchDraft.handle.id)
        assertEquals(newIdentity, verifiedSwitch.identity)
        expectThrowable(ConfirmationRequiredException::class.java) {
            stack1.connectionRepository.commit(verifiedSwitch, confirmIdentityChange = false)
        }
        assertEquals(oldIdentity, stack1.sessionRuntime.current.value?.identity)
        assertTrue(factory.mailCacheFile(oldIdentity).isFile)

        // Arm WriteFaultPoint.DURING_PURGE and commit confirmed identity change -> crashes mid-purge!
        faults.armThrow(WriteFaultPoint.DURING_PURGE) {
            SimulatedCrashException(WriteFaultPoint.DURING_PURGE, "Simulated crash mid-purge")
        }
        val midPurgeFailure = expectThrowable(AppFailureException::class.java) {
            stack1.connectionRepository.commit(verifiedSwitch, confirmIdentityChange = true)
        }
        assertEquals(AppFailure.Storage, midPurgeFailure.failure)
        assertEquals(1, faults.hitCount(WriteFaultPoint.DURING_PURGE))
        assertTrue("Partial purge step should have executed before crash", partialPurgeMarkerDeleted.get())
        assertNull("Old identity session must be invalidated immediately on interrupted purge", stack1.sessionRuntime.current.value)
        assertTrue("Durable CONNECTION_JOURNAL must exist on disk for restart recovery", vault.exists(CONNECTION_JOURNAL))

        // Close stack 1 to simulate full process death; disarm fault and start stack 2 offline.
        stack1.close()
        faults.disarm()
        gateway.clearRecordings()

        val stack2 = createStack(offline = true)
        val restored = stack2.connectionRepository.restore()
        assertNotNull("Restart recovery must resume journal and activate new identity", restored)
        assertEquals(newIdentity, restored!!.identity)
        assertEquals(initialBaseline.plusSeconds(7_200L), restored.baseline)
        assertEquals(newIdentity, stack2.sessionRuntime.current.value?.identity)
        assertFalse("Journal must be cleared once recovery finishes purge", vault.exists(CONNECTION_JOURNAL))

        // Old identity files, DBs, and vault secrets MUST be completely purged!
        assertFalse("Old identity mail-cache dir must be purged", factory.mailCacheDir(oldIdentity).exists())
        assertFalse("Old identity user-state dir must be purged", factory.userStateDir(oldIdentity).exists())
        assertEquals(
            AppFailure.KeyUnavailable,
            assertThrows(AppFailureException::class.java) {
                vault.open(DatabaseFactory.userStateSecretName(oldIdentity))
            }.failure,
        )
        assertEquals(
            AppFailure.KeyUnavailable,
            assertThrows(AppFailureException::class.java) {
                vault.open(DatabaseFactory.mailCacheSecretName(oldIdentity))
            }.failure,
        )
        assertEquals(
            AppFailure.KeyUnavailable,
            assertThrows(AppFailureException::class.java) {
                vault.open(EncryptedObjectStore.objectKekSecretName(oldIdentity))
            }.failure,
        )
        assertTrue(
            "Old identity periodic prefetch must be cancelled on purge",
            periodicWorkName(oldIdentity) in gateway.cancelledUniqueNames,
        )

        // New identity MUST NEVER show old identity mails, read records, or image permissions!
        val newStamp = requireNotNull(stack2.sessionRuntime.current.value)
        val newHandle = stack2.storageRuntime.getOrOpen(newIdentity)
        val cachedUnderNew = newHandle.cacheManager.readExistingCache(newStamp) { db ->
            LocalSearch(newIdentity).listCached(db, ListQuery(cachedOnly = true), 50, 0)
        }.orEmpty()
        assertTrue("Old identity mails must never appear under new identity", cachedUnderNew.isEmpty())
        assertNull(newHandle.userStateDatabase.readRecordDao().findByMailId("old-secret-mail-1"))
        assertTrue(DefaultImagePermissionStore(newIdentity, newHandle.userStateDatabase).allowed.first().isEmpty())

        // Second restore() is idempotent.
        val restoredAgain = stack2.connectionRepository.restore()
        assertEquals(restored, restoredAgain)
    }

    private fun createStack(
        offline: Boolean = false,
        faults: FaultInjector = FaultInjector(),
        onPartialPurgeBeforeFault: suspend (IdentityKey) -> Unit = {},
    ): IdentityTestStack = IdentityTestStack(
        offline = offline,
        faults = faults,
        onPartialPurgeBeforeFault = onPartialPurgeBeforeFault,
    ).also { stacks += it }

    private inner class IdentityTestStack(
        private val offline: Boolean,
        faults: FaultInjector,
        onPartialPurgeBeforeFault: suspend (IdentityKey) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sessionRuntime = SessionRuntime()
        val records = VaultRecords(vault)
        val downloadCoordinator = DownloadCoordinator()
        var verifiedUserId: String = identityAlpha.userId
        var verifiedBaselineCandidate: Instant = initialBaseline

        lateinit var prefetchScheduler: DefaultPrefetchScheduler
            private set

        val storageRuntime: IdentityStorageRuntime = IdentityStorageRuntime(
            noBackupFilesDir = isolated.context.noBackupFilesDir,
            databaseFactory = factory,
            vault = vault,
            sessionRuntime = sessionRuntime,
            onCancelWork = { id ->
                prefetchScheduler.cancelTransientWork(id)
                downloadCoordinator.cancelIdentity(id)
            },
            onCancelRecoveryWork = { id ->
                prefetchScheduler.stop(id)
                downloadCoordinator.cancelIdentity(id)
            },
        )

        init {
            prefetchScheduler = DefaultPrefetchScheduler(
                gateway = gateway,
                currentStamp = { sessionRuntime.current.value },
                settingsRepositoryFor = { id -> storageRuntime.getOrOpen(id).settingsRepository },
                resultStoreFor = { id -> storageRuntime.getOrOpen(id).prefetchResultStore },
                readCacheGeneration = { id ->
                    storageRuntime.getOrOpen(id).userStateDatabase.cachePolicyDao().get()?.cacheGeneration ?: 1L
                },
                cancelRunnerIdentity = {},
                cancelRunnerAll = {},
            )
        }

        val sessionNetwork = SessionNetwork(sessionRuntime, records, scope) { _, _, _ ->
            throw AssertionError("Test stack does not perform live network calls")
        }

        val faultStorageParticipant = FaultInjectingLifecycleParticipant(
            delegate = storageRuntime,
            faults = faults,
            onPartialPurgeBeforeFault = onPartialPurgeBeforeFault,
        )

        val lifecycle = IdentityLifecycle(
            listOf(
                prefetchScheduler,
                downloadCoordinator,
                sessionNetwork,
                faultStorageParticipant,
            ),
        )

        val connectionRepository = DefaultConnectionRepository(
            records = records,
            runtime = sessionRuntime,
            lifecycle = lifecycle,
            network = sessionNetwork,
            coordinator = ConnectionCoordinator(scope),
        ) { draft ->
            check(!offline) { "Offline restoration must not invoke verifier" }
            VerifiedConnection(
                draftId = draft.draftId,
                revision = draft.revision,
                identity = IdentityKey(draft.apiBase.toString(), verifiedUserId),
                capabilities = ConnectionCapabilities(Capability.AVAILABLE, Capability.AVAILABLE, Capability.AVAILABLE),
                baselineCandidate = verifiedBaselineCandidate,
                deviceClockFallback = false,
            )
        }

        suspend fun connect(apiBase: String, token: String): SavedConnection {
            val draft = connectionRepository.createDraft(apiBase, token)
            return connectionRepository.commit(connectionRepository.test(draft.handle.id), confirmIdentityChange = false)
        }

        suspend fun close() {
            runCatching { storageRuntime.stopAll() }
            runCatching { downloadCoordinator.cancelAll() }
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { sessionRuntime.barrier { sessionRuntime.invalidateLocked() } }
        }
    }
}
