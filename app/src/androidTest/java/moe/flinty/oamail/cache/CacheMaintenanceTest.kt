package moe.flinty.oamail.cache

import android.content.Context
import android.content.ContextWrapper
import android.system.Os
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.state.CachePolicyEntity
import moe.flinty.oamail.state.ImagePermissionEntity
import moe.flinty.oamail.state.OperationCounterEntity
import moe.flinty.oamail.state.PreferencesEntity
import moe.flinty.oamail.state.ReadRecordEntity
import moe.flinty.oamail.state.UserStateDatabase
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CacheMaintenanceTest {
    private lateinit var baseContext: Context
    private lateinit var context: Context
    private lateinit var vault: CredentialVault
    private lateinit var factory: DatabaseFactory
    private lateinit var sessionRuntime: SessionRuntime
    private val keyAliases = mutableListOf<String>()
    private val tempRoots = mutableListOf<File>()
    private val openUserDbs = mutableListOf<UserStateDatabase>()
    private val openManagers = mutableListOf<DefaultCacheManager>()
    private val openRuntimes = mutableListOf<IdentityStorageRuntime>()

    private val identity = IdentityKey("https://archive.example/api/v1/", "maint-user")

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        val isolated = createIsolatedContext("maint")
        context = isolated.first
        vault = CredentialVault(context)
        factory = DatabaseFactory(context, vault)
        sessionRuntime = SessionRuntime()
    }

    @After
    fun tearDown() {
        runBlocking {
            openRuntimes.forEach { runCatching { it.stopAll() } }
            openRuntimes.clear()
            openManagers.forEach { runCatching { it.close() } }
            openManagers.clear()
        }
        openUserDbs.forEach { runCatching { it.close() } }
        openUserDbs.clear()
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keyAliases.forEach { alias ->
            runCatching {
                if (store.containsAlias(alias)) store.deleteEntry(alias)
            }
        }
        tempRoots.forEach { dir -> dir.deleteRecursively() }
    }

    @Test
    fun clearMailCacheRejectsLateCommitAndPreservesUserStateWithoutTriggeringPrefetch() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val customLimit = 12L * MIB
        val userDb = openUserState(identity, limitBytes = customLimit)
        userDb.readRecordDao().upsert(ReadRecordEntity("mail-clear", 9L))
        userDb.operationCounterDao().upsert(OperationCounterEntity(id = 1, value = 9L))
        userDb.imagePermissionDao().insert(ImagePermissionEntity("trusted@example.test"))

        val cancelCalls = AtomicInteger(0)
        val manager = createManager(identity, userDb) { cancelCalls.incrementAndGet() }
        val store = EncryptedObjectStore(identity, vault, manager)
        val committer = CacheCommitter(identity, manager, store)
        val maintenance = DefaultCacheMaintenance(identity, userDb, manager, store)

        val oldTicket = manager.ticket(stamp, FetchPriority.FOREGROUND)
        manager.writeMetadata(oldTicket, growthPages = 4) { db ->
            db.mailDao().upsert(sampleMail("mail-clear"))
        }
        val oldMime = store.write(oldTicket, CacheObjectKind.MIME, ByteArrayInputStream(ByteArray(64 * 1024) { 0x21 }))
        committer.commit(
            oldTicket,
            StagedBody(MailKey(identity, "mail-clear"), oldMime, null, null, emptyMap(), emptyList()),
        )

        // Simulate an in-flight HTTP response that already staged objects using oldTicket before clearMailCache.
        val lateMime = store.write(oldTicket, CacheObjectKind.MIME, ByteArrayInputStream("late-body".toByteArray()))

        maintenance.clearMailCache()

        assertEquals(1, cancelCalls.get())
        assertFalse(factory.mailCacheFile(identity).exists())
        assertFalse(store.objectFile(oldMime).exists())
        assertFalse(store.objectFile(lateMime).exists())
        assertEquals(0L, manager.usage().reserved)

        // Late commit from old generation MUST fail cleanly and must not revive deleted cache content.
        var lateRejected = false
        try {
            committer.commit(
                oldTicket,
                StagedBody(MailKey(identity, "mail-clear"), lateMime, null, null, emptyMap(), emptyList()),
            )
        } catch (_: StaleCacheGenerationException) {
            lateRejected = true
        }
        assertTrue("Late commit after clearMailCache must fail with StaleCacheGenerationException", lateRejected)
        assertFalse(factory.mailCacheFile(identity).exists())

        // Persistent user state and configured limitBytes MUST survive clearMailCache intact.
        assertEquals(9L, userDb.readRecordDao().findByMailId("mail-clear")?.version)
        assertEquals(9L, userDb.operationCounterDao().getCurrent())
        assertEquals(listOf("trusted@example.test"), userDb.imagePermissionDao().getAll())
        val policyAfter = userDb.cachePolicyDao().get()!!
        assertEquals(customLimit, policyAfter.limitBytes)
        assertEquals(2L, policyAfter.cacheGeneration)
    }

    @Test
    fun identityStopPreservesDataWhileStopAndPurgeDeletesBothDatabasesAndVaultSecrets() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val storageRuntime = IdentityStorageRuntime(
            noBackupFilesDir = context.noBackupFilesDir,
            databaseFactory = factory,
            vault = vault,
            sessionRuntime = sessionRuntime,
        ).also { openRuntimes += it }

        val handle = storageRuntime.getOrOpen(identity)
        handle.userStateDatabase.readRecordDao().upsert(ReadRecordEntity("m-purge", 3L))
        val ticket = handle.cacheManager.ticket(stamp, FetchPriority.FOREGROUND)
        handle.cacheManager.writeMetadata(ticket, growthPages = 4) { db ->
            db.mailDao().upsert(sampleMail("m-purge"))
        }
        val mimeId = handle.objectStore.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream("secret".toByteArray()))
        handle.committer.commit(
            ticket,
            StagedBody(MailKey(identity, "m-purge"), mimeId, null, null, emptyMap(), emptyList()),
        )

        // stop(identity) (credential rotation) must keep both DBs and all 3 secrets intact.
        storageRuntime.stop(identity)
        assertTrue(factory.userStateFile(identity).isFile)
        assertTrue(factory.mailCacheFile(identity).isFile)
        assertEquals(32, vault.open(DatabaseFactory.userStateSecretName(identity)).size)
        assertEquals(32, vault.open(DatabaseFactory.mailCacheSecretName(identity)).size)
        assertEquals(32, vault.open(EncryptedObjectStore.objectKekSecretName(identity)).size)

        // stopAndPurge(identity) (identity change / remove connection) must wipe both DB dirs AND all 3 vault secrets.
        storageRuntime.getOrOpen(identity)
        storageRuntime.stopAndPurge(identity)
        assertFalse(factory.mailCacheDir(identity).exists())
        assertFalse(factory.userStateDir(identity).exists())
        assertEquals(
            AppFailure.KeyUnavailable,
            assertThrows(AppFailureException::class.java) {
                vault.open(DatabaseFactory.userStateSecretName(identity))
            }.failure,
        )
        assertEquals(
            AppFailure.KeyUnavailable,
            assertThrows(AppFailureException::class.java) {
                vault.open(DatabaseFactory.mailCacheSecretName(identity))
            }.failure,
        )
        assertEquals(
            AppFailure.KeyUnavailable,
            assertThrows(AppFailureException::class.java) {
                vault.open(EncryptedObjectStore.objectKekSecretName(identity))
            }.failure,
        )
    }

    @Test
    fun applyLimitHandlesPinnedReadersStalePreviewUnconfirmedInsufficientSpaceAndSuccess() = runBlocking {
        val initialLimit = 5L * MIB
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = initialLimit, maxMimeMb = 1)
        val manager = createManager(identity, userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val committer = CacheCommitter(identity, manager, store)
        val maintenance = DefaultCacheMaintenance(identity, userDb, manager, store)

        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)
        manager.writeMetadata(ticket, growthPages = 6) { db ->
            db.mailDao().upsertAll(
                listOf(
                    sampleMail("m-pinned", openedByUser = true, lastAccessMillis = 1_000L),
                    sampleMail("m-evictable", openedByUser = false, prefetchedAtMillis = 500L, lastAccessMillis = 500L),
                ),
            )
        }
        val pinnedMime = store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream(ByteArray(2_200 * 1024) { 0x11 }))
        committer.commit(
            ticket,
            StagedBody(MailKey(identity, "m-pinned"), pinnedMime, null, null, emptyMap(), emptyList()),
        )
        val evictMime = store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream(ByteArray(1_500 * 1024) { 0x22 }))
        committer.commit(
            ticket,
            StagedBody(MailKey(identity, "m-evictable"), evictMime, null, null, emptyMap(), emptyList()),
        )

        // 1. Unconfirmed applyLimit must be a no-op and retain old limit.
        val targetBytes = 2L * MIB
        val preview1 = maintenance.previewLimit(targetBytes)
        assertTrue(preview1.reclaimBytes > 0L)
        val unconfirmedResult = maintenance.applyLimit(preview1, confirmed = false)
        assertFalse(unconfirmedResult == LimitChangeResult.APPLIED)
        assertEquals(initialLimit, userDb.cachePolicyDao().get()!!.limitBytes)
        assertTrue(store.objectFile(evictMime).exists())

        // 2. Active pin blocking reduction to 2 MiB -> NEEDS_CLOSE_READERS, retains old limit, keeps pinned mail intact.
        val pin = manager.pin(MailKey(identity, "m-pinned"))
        try {
            val blockedResult = maintenance.applyLimit(preview1, confirmed = true)
            assertEquals(LimitChangeResult.NEEDS_CLOSE_READERS, blockedResult)
            assertEquals(initialLimit, userDb.cachePolicyDao().get()!!.limitBytes)
            assertTrue("Pinned mail object must stay readable", store.objectFile(pinnedMime).exists())
            assertEquals(2_200 * 1024, store.open(pinnedMime).use { it.readBytes().size })

            // 3. Reusing preview1 after generation advanced must return STALE_PREVIEW and keep old limit.
            val staleResult = maintenance.applyLimit(preview1, confirmed = true)
            assertEquals(LimitChangeResult.STALE_PREVIEW, staleResult)
            assertEquals(initialLimit, userDb.cachePolicyDao().get()!!.limitBytes)
        } finally {
            pin.close()
        }

        // 4. Impossibly small limit (1 byte < minimum footprint) with no pins -> INSUFFICIENT_SPACE, retains old limit.
        val tinyPreview = maintenance.previewLimit(1L)
        assertEquals(LimitChangeResult.INSUFFICIENT_SPACE, maintenance.applyLimit(tinyPreview, confirmed = true))
        assertEquals(initialLimit, userDb.cachePolicyDao().get()!!.limitBytes)

        // 5. After closing the reader pin, reducing limit to 2 MiB succeeds and persists ONLY when disk <= 2 MiB.
        val preview2 = maintenance.previewLimit(targetBytes)
        assertEquals(LimitChangeResult.APPLIED, maintenance.applyLimit(preview2, confirmed = true))
        assertEquals(targetBytes, userDb.cachePolicyDao().get()!!.limitBytes)
        assertTrue(manager.usage().usedBytes <= targetBytes)
        assertTrue(measureRealPhysicalTreeBytes(factory.mailCacheDir(identity)) <= targetBytes)
    }

    @Test
    fun clearAttachmentsDeletesOnlyStandaloneUnpinnedObjectsAndReportsEmbeddedBytes() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 4L * MIB)
        val manager = createManager(identity, userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val committer = CacheCommitter(identity, manager, store)
        val maintenance = DefaultCacheMaintenance(identity, userDb, manager, store)

        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)
        manager.writeMetadata(ticket, growthPages = 6) { db ->
            db.mailDao().upsertAll(listOf(sampleMail("m-att-1"), sampleMail("m-att-pinned")))
        }

        val mime1 = store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream(ByteArray(80 * 1024) { 0x31 }))
        val standalone1 = store.write(ticket, CacheObjectKind.ATTACHMENT, ByteArrayInputStream(ByteArray(96 * 1024) { 0x32 }))
        committer.commit(
            ticket,
            StagedBody(MailKey(identity, "m-att-1"), mime1, null, null, emptyMap(), listOf(standalone1)),
        )

        val mimePinned = store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream(ByteArray(32 * 1024) { 0x33 }))
        val standalonePinned = store.write(ticket, CacheObjectKind.ATTACHMENT, ByteArrayInputStream(ByteArray(64 * 1024) { 0x34 }))
        committer.commit(
            ticket,
            StagedBody(MailKey(identity, "m-att-pinned"), mimePinned, null, null, emptyMap(), listOf(standalonePinned)),
        )

        manager.writeMetadata(ticket, growthPages = 4) { db ->
            db.attachmentDao().upsertAll(
                listOf(
                    AttachmentEntity(
                        id = "att-standalone",
                        mailId = "m-att-1",
                        remoteAttachmentId = "r1",
                        partId = null,
                        filename = "invoice.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = 96L * KIB,
                        storagePath = "storage/invoice",
                        objectId = standalone1.value,
                        embedded = false,
                        sha256 = null,
                    ),
                    AttachmentEntity(
                        id = "att-embedded",
                        mailId = "m-att-1",
                        remoteAttachmentId = null,
                        partId = "1.2",
                        filename = "inline.png",
                        mimeType = "image/png",
                        sizeBytes = 50_000L,
                        storagePath = null,
                        objectId = null,
                        embedded = true,
                        sha256 = null,
                    ),
                    AttachmentEntity(
                        id = "att-pinned",
                        mailId = "m-att-pinned",
                        remoteAttachmentId = "r2",
                        partId = null,
                        filename = "open.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = 64L * KIB,
                        storagePath = "storage/open",
                        objectId = standalonePinned.value,
                        embedded = false,
                        sha256 = null,
                    ),
                ),
            )
        }

        val pin = manager.pin(MailKey(identity, "m-att-pinned"))
        val result = try {
            maintenance.clearAttachments()
        } finally {
            pin.close()
        }

        assertTrue("Expected reclaimedBytes (${result.reclaimedBytes}) >= 96 KiB", result.reclaimedBytes >= 96L * KIB)
        assertEquals(50_000L, result.embeddedBytesNotReclaimable)
        assertFalse("Unpinned standalone attachment must be deleted", store.objectFile(standalone1).exists())
        assertTrue("MIME object containing embedded attachment must stay intact", store.objectFile(mime1).exists())
        assertTrue("Pinned mail's standalone attachment must be preserved", store.objectFile(standalonePinned).exists())

        val freshTicket = manager.ticket(stamp, FetchPriority.FOREGROUND)
        manager.writeMetadata(freshTicket, growthPages = 0) { db ->
            assertEquals(CacheBodyState.READY, db.mailDao().findById("m-att-1")?.bodyState)
            val rows = db.attachmentDao().findByMailId("m-att-1").associateBy { it.id }
            assertNull(rows.getValue("att-standalone").objectId)
            assertNull(db.cacheObjectDao().findById(standalone1.value))
            assertNotNull(db.cacheObjectDao().findById(standalonePinned.value))
        }
    }

    @Test
    fun quotaTriggeredEvictionInCacheManagerRespectsPriorityOpenedAndPins() = runBlocking {
        // 1.5 MiB limit -> 80% prefetch ceiling is 1,258,291 bytes (~1,228 KiB).
        val limit = 1_536L * KIB
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = limit)
        val manager = createManager(identity, userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val committer = CacheCommitter(identity, manager, store)

        val fgTicket = manager.ticket(stamp, FetchPriority.FOREGROUND)
        val pfTicket = manager.ticket(stamp, FetchPriority.PREFETCH)

        manager.writeMetadata(fgTicket, growthPages = 6) { db ->
            db.mailDao().upsertAll(
                listOf(
                    sampleMail("m-opened", openedByUser = true, prefetchedAtMillis = null, sentAtMillis = 1_000L, lastAccessMillis = 1_000L),
                    sampleMail("m-old-pf", openedByUser = false, prefetchedAtMillis = 2_000L, sentAtMillis = 2_000L, lastAccessMillis = 2_000L),
                    sampleMail("m-pinned-pf", openedByUser = false, prefetchedAtMillis = 1_500L, sentAtMillis = 1_500L, lastAccessMillis = 1_500L),
                ),
            )
        }

        // Fill ~900 KiB across 3 committed mails + ~120 KiB DB -> ~1,020 KiB (< 1,228 KiB prefetch ceiling).
        val openedMime = store.write(fgTicket, CacheObjectKind.MIME, ByteArrayInputStream(ByteArray(320 * 1024) { 0x41 }))
        committer.commit(fgTicket, StagedBody(MailKey(identity, "m-opened"), openedMime, null, null, emptyMap(), emptyList()))

        val oldPfMime = store.write(pfTicket, CacheObjectKind.MIME, ByteArrayInputStream(ByteArray(320 * 1024) { 0x42 }))
        committer.commit(pfTicket, StagedBody(MailKey(identity, "m-old-pf"), oldPfMime, null, null, emptyMap(), emptyList()))

        val pinnedPfMime = store.write(pfTicket, CacheObjectKind.MIME, ByteArrayInputStream(ByteArray(256 * 1024) { 0x43 }))
        committer.commit(pfTicket, StagedBody(MailKey(identity, "m-pinned-pf"), pinnedPfMime, null, null, emptyMap(), emptyList()))

        // Pin m-pinned-pf, then request a 320 KiB prefetch write (1020 + 320 > 1228 KiB ceiling):
        // Must evict ONLY m-old-pf (unopened prefetch), keeping m-opened and m-pinned-pf intact!
        val pin = manager.pin(MailKey(identity, "m-pinned-pf"))
        try {
            val newPfMime = store.write(pfTicket, CacheObjectKind.MIME, ByteArrayInputStream(ByteArray(320 * 1024) { 0x44 }))
            assertTrue(store.objectFile(newPfMime).exists())
            assertFalse("Unpinned unopened prefetch mail must be evicted for new prefetch", store.objectFile(oldPfMime).exists())
            assertTrue("Opened mail must NOT be evicted by prefetch", store.objectFile(openedMime).exists())
            assertTrue("Pinned mail must NOT be evicted by prefetch", store.objectFile(pinnedPfMime).exists())
            assertTrue(measureRealPhysicalTreeBytes(factory.mailCacheDir(identity)) <= prefetchCeiling(limit))

            // Now with NO unpinned unopened prefetch entries left in DB, a 400 KiB prefetch write MUST be rejected
            // because prefetch cannot evict opened or pinned mails.
            val pfDenied = expectAppFailure {
                store.write(pfTicket, CacheObjectKind.MIME, ByteArrayInputStream(ByteArray(400 * 1024) { 0x45 }))
            }
            assertEquals(AppFailure.Limit, pfDenied.failure)
            assertTrue("Opened mail still intact after prefetch rejection", store.objectFile(openedMime).exists())
            assertTrue("Pinned mail still intact after prefetch rejection", store.objectFile(pinnedPfMime).exists())

            // Foreground write needing more space than remaining headroom (600 KiB > ~520 KiB free)
            // MAY evict unpinned opened mail (LRU) while still keeping pinned mail intact!
            val newFgMime = store.write(fgTicket, CacheObjectKind.MIME, ByteArrayInputStream(ByteArray(600 * 1024) { 0x46 }))
            assertTrue(store.objectFile(newFgMime).exists())
            assertFalse("Foreground may evict unpinned opened LRU mail", store.objectFile(openedMime).exists())
            assertTrue("Pinned mail must still be protected from foreground eviction", store.objectFile(pinnedPfMime).exists())
            assertTrue(measureRealPhysicalTreeBytes(factory.mailCacheDir(identity)) <= limit)
        } finally {
            pin.close()
        }
        assertEquals(0L, manager.usage().reserved)
    }

    @Test
    fun quotaEvictionReclaimsAbandonedStagingFilesBeforeEvictingCommittedMail() = runBlocking {
        val limit = 1L * MIB
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = limit)
        val manager = createManager(identity, userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val committer = CacheCommitter(identity, manager, store)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        manager.writeMetadata(ticket, growthPages = 4) { db ->
            db.mailDao().upsert(sampleMail("m-keep-when-temp-reclaimable", openedByUser = false, prefetchedAtMillis = 100L))
        }
        val keepMime = store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream(ByteArray(256 * 1024) { 0x51 }))
        committer.commit(ticket, StagedBody(MailKey(identity, "m-keep-when-temp-reclaimable"), keepMime, null, null, emptyMap(), emptyList()))

        // Place a 400 KiB abandoned staging file on disk (usage now ~776 KiB of 1,024 KiB).
        manager.cacheFiles.stagingDir.mkdirs()
        val abandoned = File(manager.cacheFiles.stagingDir, "abandoned-download.tmp")
        abandoned.outputStream().use { out ->
            out.write(ByteArray(400 * 1024) { 0x52 })
            out.fd.sync()
        }
        manager.reconcile()

        // Requesting 320 KiB must reclaim the abandoned staging file FIRST without evicting the committed mail!
        val nextMime = store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream(ByteArray(320 * 1024) { 0x53 }))
        assertTrue(store.objectFile(nextMime).exists())
        assertFalse("Abandoned staging file must be reclaimed first", abandoned.exists())
        assertTrue("Committed mail must remain intact when reclaiming staging satisfied quota", store.objectFile(keepMime).exists())
        assertTrue(measureRealPhysicalTreeBytes(factory.mailCacheDir(identity)) <= limit)
    }

    @Test
    fun deletionFailureRetainsOldLimitAndThrowsStorageOnClearMailCache() = runBlocking {
        val initialLimit = 4L * MIB
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = initialLimit, maxMimeMb = 1)
        val manager = createManager(identity, userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val committer = CacheCommitter(identity, manager, store)
        val maintenance = DefaultCacheMaintenance(identity, userDb, manager, store)

        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)
        manager.writeMetadata(ticket, growthPages = 4) { db ->
            db.mailDao().upsert(sampleMail("m-locked-dir", openedByUser = false, prefetchedAtMillis = 100L))
        }
        val mimeId = store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream(ByteArray(2_200 * 1024) { 0x61 }))
        committer.commit(
            ticket,
            StagedBody(MailKey(identity, "m-locked-dir"), mimeId, null, null, emptyMap(), emptyList()),
        )

        val objectsDir = manager.cacheFiles.objectsDir
        val readExecOnly = OsConstants.S_IRUSR or OsConstants.S_IXUSR
        Os.chmod(objectsDir.absolutePath, readExecOnly)
        try {
            // 1. applyLimit cannot delete object inside 0500 objectsDir -> INSUFFICIENT_SPACE, retains old limit.
            val preview = maintenance.previewLimit(2L * MIB)
            val result = maintenance.applyLimit(preview, confirmed = true)
            assertEquals(LimitChangeResult.INSUFFICIENT_SPACE, result)
            assertEquals(initialLimit, userDb.cachePolicyDao().get()!!.limitBytes)
            assertTrue("Locked object file should still exist on disk", store.objectFile(mimeId).exists())

            // 2. clearMailCache cannot delete object inside 0500 objectsDir -> throws AppFailure.Storage.
            val clearFailure = expectAppFailure {
                maintenance.clearMailCache()
            }
            assertEquals(AppFailure.Storage, clearFailure.failure)
            assertEquals(initialLimit, userDb.cachePolicyDao().get()!!.limitBytes)
        } finally {
            Os.chmod(objectsDir.absolutePath, OsConstants.S_IRWXU)
        }
    }

    private suspend fun openUserState(
        identity: IdentityKey,
        limitBytes: Long,
        maxMimeMb: Int = 5,
    ): UserStateDatabase {
        val db = factory.openUserState(identity)
        openUserDbs += db
        db.cachePolicyDao().upsert(CachePolicyEntity(id = 1, limitBytes = limitBytes, cacheGeneration = 1L))
        db.preferencesDao().upsert(PreferencesEntity(id = 1, prefetchMaxMimeMb = maxMimeMb))
        return db
    }

    private fun createManager(
        identity: IdentityKey,
        userDb: UserStateDatabase,
        onCancelWork: suspend () -> Unit = {},
    ): DefaultCacheManager = DefaultCacheManager(
        identity = identity,
        sessionRuntime = sessionRuntime,
        userStateDatabase = userDb,
        databaseFactory = factory,
        onCancelWork = onCancelWork,
    ).also { openManagers += it }

    private suspend fun expectAppFailure(block: suspend () -> Unit): AppFailureException {
        try {
            block()
        } catch (failure: AppFailureException) {
            return failure
        }
        throw AssertionError("Expected AppFailureException to be thrown")
    }

    private fun createIsolatedContext(prefix: String): Pair<Context, File> {
        val id = "$prefix-${UUID.randomUUID()}"
        val dir = File(baseContext.noBackupFilesDir, id)
        tempRoots += dir
        val wrapped = object : ContextWrapper(baseContext) {
            override fun getNoBackupFilesDir(): File = dir
            override fun getPackageName(): String = "${baseContext.packageName}.$id"
        }
        keyAliases += "${wrapped.packageName}.credentials.v1"
        return wrapped to dir
    }

    private fun sampleMail(
        id: String,
        openedByUser: Boolean = false,
        prefetchedAtMillis: Long? = null,
        sentAtMillis: Long = 1_700_000_000_000L,
        lastAccessMillis: Long = 1_700_000_002_000L,
    ) = MailEntity(
        id = id,
        sourceId = "s1",
        sentAtMillis = sentAtMillis,
        archivedAtMillis = sentAtMillis + 1_000L,
        subject = "Subject $id",
        senderAddress = "sender@example.test",
        senderName = "Sender",
        recipientsJson = "[\"reader@example.test\"]",
        attachmentPresence = AttachmentPresence.UNKNOWN,
        sizeBytes = 1024L,
        storagePath = "storage/$id",
        completeness = "LIST",
        bodyState = CacheBodyState.METADATA_ONLY,
        searchText = "Subject $id",
        searchFolded = "subject $id",
        lastAccessMillis = lastAccessMillis,
        openedByUser = openedByUser,
        prefetchedAtMillis = prefetchedAtMillis,
    )

    private fun measureRealPhysicalTreeBytes(rootDir: File): Long {
        if (!rootDir.exists()) return 0L
        var total = 0L
        fun visit(path: File) {
            val stat = try {
                Os.lstat(path.absolutePath)
            } catch (_: Exception) {
                return
            }
            total += stat.st_blocks * 512L
            if (OsConstants.S_ISDIR(stat.st_mode)) {
                path.listFiles()?.forEach { child -> visit(child) }
            }
        }
        visit(rootDir)
        return total
    }
}
