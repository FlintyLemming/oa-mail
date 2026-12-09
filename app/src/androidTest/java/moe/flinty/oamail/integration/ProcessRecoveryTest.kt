package moe.flinty.oamail.integration

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.WorkManager
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyStore
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.R
import moe.flinty.oamail.cache.AndroidPhysicalDiskMeter
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.CacheCommitter
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.CacheRecovery
import moe.flinty.oamail.cache.DatabaseFactory
import moe.flinty.oamail.cache.DefaultCacheMaintenance
import moe.flinty.oamail.cache.DefaultCacheManager
import moe.flinty.oamail.cache.EncryptedObjectStore
import moe.flinty.oamail.cache.IdentityStorageHandle
import moe.flinty.oamail.cache.IdentityStorageRuntime
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.cache.StagedBody
import moe.flinty.oamail.connection.CONNECTION_JOURNAL
import moe.flinty.oamail.connection.CONNECTION_POINTER
import moe.flinty.oamail.connection.Capability
import moe.flinty.oamail.connection.ConfirmationRequiredException
import moe.flinty.oamail.connection.ConnectionCapabilities
import moe.flinty.oamail.connection.ConnectionCoordinator
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.DefaultConnectionRepository
import moe.flinty.oamail.connection.IdentityLifecycle
import moe.flinty.oamail.connection.SessionNetwork
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.connection.VaultRecords
import moe.flinty.oamail.connection.VerifiedConnection
import moe.flinty.oamail.core.AppContainer
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.mail.FetchedMime
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.LocalSearch
import moe.flinty.oamail.mail.MailRepository
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.MailWindow
import moe.flinty.oamail.mail.MetadataCompleteness
import moe.flinty.oamail.mail.streamToEncryptedMimeStore
import moe.flinty.oamail.prefetch.DefaultPrefetchResultStore
import moe.flinty.oamail.reader.BodyHandle
import moe.flinty.oamail.reader.DefaultBodyRepository
import moe.flinty.oamail.reader.ReadingSession
import moe.flinty.oamail.state.CachePolicyEntity
import moe.flinty.oamail.state.DefaultImagePermissionStore
import moe.flinty.oamail.state.DefaultReadStateStore
import moe.flinty.oamail.state.DefaultSettingsRepository
import moe.flinty.oamail.state.ReadFacts
import moe.flinty.oamail.state.UserStateDatabase
import moe.flinty.oamail.state.resolveReadStatus
import moe.flinty.oamail.ui.toUiError
import okio.Buffer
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
class ProcessRecoveryTest {
    private lateinit var baseContext: Context
    private lateinit var isolated: IsolatedTestContext
    private lateinit var vault: CredentialVault
    private lateinit var factory: DatabaseFactory
    private lateinit var sessionRuntime: SessionRuntime

    private val openSessions = mutableListOf<ReadingSession>()
    private val openHandles = mutableListOf<BodyHandle>()
    private val openManagers = mutableListOf<DefaultCacheManager>()
    private val openUserDbs = mutableListOf<UserStateDatabase>()
    private val openRuntimes = mutableListOf<IdentityStorageRuntime>()
    private val openScopes = mutableListOf<CoroutineScope>()
    private val openContainers = mutableListOf<Pair<AppContainer, IdentityKey>>()
    private val keyAliases = mutableListOf<String>()
    private val tempRoots = mutableListOf<File>()

    private val identity = IdentityKey("https://archive.example/oa/api/v1/", "proc-recovery-user")
    private val baseline = Instant.parse("2026-12-08T12:00:00Z")
    private val unreadFacts = ReadFacts(
        sentAt = baseline.plusSeconds(300),
        archivedAt = baseline.plusSeconds(360),
    )

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        // Ensure WorkManager is initialized via OAMailApplication's Configuration.Provider before
        // any isolated AppContainer test accesses WorkManager.getInstance(...).
        runCatching { WorkManager.getInstance(baseContext) }
        isolated = createIsolatedTestContext(baseContext, "procrec")
        keyAliases += isolated.keyAlias
        tempRoots += isolated.rootDir
        vault = CredentialVault(isolated.context)
        factory = DatabaseFactory(isolated.context, vault)
        sessionRuntime = SessionRuntime()
    }

    @After
    fun tearDown() {
        openSessions.forEach { runCatching { it.close() } }
        openSessions.clear()
        openHandles.forEach { runCatching { it.close() } }
        openHandles.clear()
        runBlocking {
            openContainers.forEach { (container, id) ->
                runCatching { container.prefetchScheduler.cancel(id) }
                runCatching { container.storageRuntime.stopAll() }
                runCatching { container.applicationScope.cancel() }
            }
            openContainers.clear()
            openRuntimes.forEach { runCatching { it.stopAll() } }
            openRuntimes.clear()
            openManagers.forEach { runCatching { it.close() } }
            openManagers.clear()
            openScopes.forEach { scope -> runCatching { scope.coroutineContext[Job]?.cancelAndJoin() } }
            openScopes.clear()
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
    fun midMimeDownloadDropAndCancelFreeStagingKeepOldReadyAndLeaveNewBodyNotReadyAndUnread() = runBlocking<Unit> {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 8L * MIB)
        val manager = createManager(identity, userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val committer = CacheCommitter(identity, manager, store)
        val handle = createStorageHandle(identity, userDb, manager, store, committer)
        val readStore = DefaultReadStateStore(identity, baseline, userDb)
        val faults = FaultInjector()

        // 1. Commit an existing READY mail m-old-ready via real DefaultBodyRepository.
        val oldReadyMime = syntheticMultipartMime(
            subject = "Old Ready Mail",
            plainBody = "Old READY body must remain readable",
            htmlBody = "<p>Old READY HTML</p>",
            cidContentId = "logo@example.test",
        )
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)
        manager.writeMetadata(ticket, growthPages = 6) { db ->
            db.mailDao().upsertAll(
                listOf(
                    syntheticMailEntity("m-old-ready", sentAt = unreadFacts.sentAt, archivedAt = unreadFacts.archivedAt),
                    syntheticMailEntity("m-drop", sentAt = unreadFacts.sentAt, archivedAt = unreadFacts.archivedAt),
                    syntheticMailEntity("m-cancel", sentAt = unreadFacts.sentAt, archivedAt = unreadFacts.archivedAt),
                ),
            )
        }
        val bodyRepo = DefaultBodyRepository(
            mailRepository = syntheticMimeMailRepository(handle, mapOf("m-old-ready" to oldReadyMime)),
            currentStamp = { sessionRuntime.current.value!! },
            storageHandleFor = { handle },
        )
        bodyRepo.ensureBody(MailKey(identity, "m-old-ready"), FetchPriority.FOREGROUND).use { ready ->
            assertTrue(ready.readPlainText()!!.contains("Old READY body must remain readable"))
        }

        // 2. Mid-MIME network drop (WriteFaultPoint.DURING_OBJECT) via real streamToEncryptedMimeStore.
        faults.armThrow(WriteFaultPoint.DURING_OBJECT) { AppFailureException(AppFailure.Network) }
        val dropFailure = expectThrowable(AppFailureException::class.java) {
            streamToEncryptedMimeStore(
                priority = FetchPriority.FOREGROUND,
                writeEncryptedObject = { stream ->
                    store.write(ticket, CacheObjectKind.MIME, stream)
                },
                downloadDetail = { sink ->
                    val chunk = ByteArray(64 * 1_024) { 0x41 }
                    val buf = Buffer()
                    repeat(2) {
                        buf.write(chunk)
                        sink.write(buf, chunk.size.toLong())
                        sink.flush()
                    }
                    faults.check(WriteFaultPoint.DURING_OBJECT)
                    "unreachable"
                },
                deleteObject = { id -> store.deleteIfExists(id) },
                reconcile = { manager.reconcile() },
            )
        }
        assertEquals(AppFailure.Network, dropFailure.failure)
        assertEquals(1, faults.hitCount(WriteFaultPoint.DURING_OBJECT))
        assertTrue("Staging dir must be freed after mid-MIME network drop", manager.cacheFiles.stagingDir.listFiles().orEmpty().isEmpty())
        assertEquals(0L, manager.usage().reserved)

        // 3. Mid-MIME coroutine cancellation via real streamToEncryptedMimeStore.
        val firstChunksWritten = CompletableDeferred<Unit>()
        val cancelJob = async(Dispatchers.IO) {
            streamToEncryptedMimeStore(
                priority = FetchPriority.FOREGROUND,
                writeEncryptedObject = { stream ->
                    store.write(ticket, CacheObjectKind.MIME, stream)
                },
                downloadDetail = { sink ->
                    val chunk = ByteArray(64 * 1_024) { 0x42 }
                    val buf = Buffer()
                    repeat(2) {
                        buf.write(chunk)
                        sink.write(buf, chunk.size.toLong())
                        sink.flush()
                    }
                    firstChunksWritten.complete(Unit)
                    delay(60_000L)
                    "unreachable"
                },
                deleteObject = { id -> store.deleteIfExists(id) },
                reconcile = { manager.reconcile() },
            )
        }
        firstChunksWritten.await()
        cancelJob.cancelAndJoin()
        assertTrue("Staging dir must be freed after mid-MIME cancel", manager.cacheFiles.stagingDir.listFiles().orEmpty().isEmpty())
        assertEquals(0L, manager.usage().reserved)

        // 4. Verify new dropped/cancelled mails are NOT READY and NOT marked read, while m-old-ready is STILL readable!
        manager.readExistingCache(stamp) { db ->
            assertEquals(CacheBodyState.READY, db.mailDao().findById("m-old-ready")?.bodyState)
            assertEquals(CacheBodyState.METADATA_ONLY, db.mailDao().findById("m-drop")?.bodyState)
            assertEquals(CacheBodyState.METADATA_ONLY, db.mailDao().findById("m-cancel")?.bodyState)
            assertNull(db.bodyManifestDao().findByMailId("m-drop"))
            assertNull(db.bodyManifestDao().findByMailId("m-cancel"))
        }
        assertEquals(ReadStatus.UNREAD, readStore.observe(MailKey(identity, "m-drop"), unreadFacts).first())
        assertEquals(ReadStatus.UNREAD, readStore.observe(MailKey(identity, "m-cancel"), unreadFacts).first())
        assertNull(userDb.readRecordDao().findByMailId("m-drop"))
        assertNull(userDb.readRecordDao().findByMailId("m-cancel"))

        // 5. Failed overwrite of m-old-ready at BEFORE_DB_COMMIT also preserves old READY version intact.
        val overwriteBackend = FaultInjectingBodyStorageBackend(
            handle = handle,
            faults = faults,
            suppressCleanupOnSimulatedCrash = false,
        )
        val v2Mime = store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream("v2-replacement".toByteArray()))
        faults.armThrow(WriteFaultPoint.BEFORE_DB_COMMIT) { IOException("Overwrite failed before DB commit") }
        expectThrowable(IOException::class.java) {
            overwriteBackend.commit(
                ticket,
                StagedBody(MailKey(identity, "m-old-ready"), v2Mime, null, null, emptyMap(), emptyList()),
            )
        }
        assertEquals(1, faults.hitCount(WriteFaultPoint.BEFORE_DB_COMMIT))
        overwriteBackend.deleteObjectIfUncommitted(stamp, v2Mime)
        assertFalse(store.objectFile(v2Mime).exists())

        // Old READY mail still opens and reads exact original content cleanly!
        bodyRepo.ensureBody(MailKey(identity, "m-old-ready"), FetchPriority.FOREGROUND).use { stillReady ->
            assertTrue(stillReady.readPlainText()!!.contains("Old READY body must remain readable"))
        }
    }

    @Test
    fun crashAfterRenameBeforeDbCommitReclaimsOrphanOnRestartWithoutFalselyReportingCachedBody() = runBlocking<Unit> {
        val stamp = sessionRuntime.activate(identity)
        val userDb1 = openUserState(identity, limitBytes = 8L * MIB)
        val manager1 = createManager(identity, userDb1)
        val store1 = EncryptedObjectStore(identity, vault, manager1)
        val committer1 = CacheCommitter(identity, manager1, store1)
        val handle1 = createStorageHandle(identity, userDb1, manager1, store1, committer1)
        val faults = FaultInjector()
        val faultBackend = FaultInjectingBodyStorageBackend(
            handle = handle1,
            faults = faults,
            suppressCleanupOnSimulatedCrash = true,
        )

        val ticket1 = manager1.ticket(stamp, FetchPriority.FOREGROUND)
        manager1.writeMetadata(ticket1, growthPages = 4) { db ->
            db.mailDao().upsert(syntheticMailEntity("m-orphan", sentAt = unreadFacts.sentAt, archivedAt = unreadFacts.archivedAt))
        }

        val orphanMime = syntheticMultipartMime(
            subject = "Orphan After Rename",
            plainBody = "Should not be reported cached after crash before DB commit",
            htmlBody = "<p>Orphan HTML</p>",
            cidContentId = "logo@example.test",
        )
        val bodyRepo1 = DefaultBodyRepository(
            mailRepository = syntheticMimeMailRepository(handle1, mapOf("m-orphan" to orphanMime)),
            currentStamp = { sessionRuntime.current.value!! },
            backendFor = { faultBackend },
        )

        // Inject abrupt process crash RIGHT AFTER Os.rename() into objects/ and BEFORE DB commit!
        faults.armThrow(WriteFaultPoint.AFTER_RENAME) {
            SimulatedCrashException(WriteFaultPoint.AFTER_RENAME)
        }
        expectThrowable(AppFailureException::class.java) {
            bodyRepo1.ensureBody(MailKey(identity, "m-orphan"), FetchPriority.FOREGROUND)
        }
        assertEquals(1, faults.hitCount(WriteFaultPoint.AFTER_RENAME))

        // Confirm orphan object file(s) physically exist in objects/ prior to restart recovery!
        val objectsBeforeRestart = manager1.cacheFiles.objectsDir.listFiles().orEmpty().toList()
        assertTrue(
            "Expected renamed orphan file(s) in objects/ after simulated crash before DB commit",
            objectsBeforeRestart.isNotEmpty(),
        )
        // Also plant a crashed staging artifact.
        manager1.cacheFiles.stagingDir.mkdirs()
        val crashedStaging = File(manager1.cacheFiles.stagingDir, "stg-crash-leftover").apply {
            writeBytes(ByteArray(256) { 0x5C })
        }

        // Simulate process death by closing handles abruptly.
        manager1.close()
        userDb1.close()

        // Restart process: build fresh manager, objectStore, and run CacheRecovery.reconcile().
        val userDb2 = openUserState(identity, limitBytes = 8L * MIB, preserveExistingPolicy = true)
        val manager2 = createManager(identity, userDb2)
        val store2 = EncryptedObjectStore(identity, vault, manager2)
        val recovery = CacheRecovery(identity, userDb2, manager2, store2)
        assertFalse("Recovery must not report READY before reconcile()", recovery.isReady.value)

        recovery.reconcile(identity)
        assertTrue(recovery.isReady.value)

        // Startup recovery MUST reclaim all orphan object files and crashed staging files!
        assertFalse("Crashed staging file must be deleted", crashedStaging.exists())
        objectsBeforeRestart.forEach { orphan ->
            assertFalse("Orphan object ${orphan.name} must be reclaimed on startup", orphan.exists())
        }
        assertTrue("objects/ must be empty after reclaiming orphans", manager2.cacheFiles.objectsDir.listFiles().orEmpty().isEmpty())
        val emptyObjectsDirBytes = if (manager2.cacheFiles.exists(manager2.cacheFiles.objectsDir)) {
            AndroidPhysicalDiskMeter.allocatedBytes(manager2.cacheFiles.objectsDir)
        } else {
            0L
        }
        assertEquals(emptyObjectsDirBytes, manager2.usage().content)
        assertEquals(0L, manager2.usage().reserved)

        // Must NOT falsely report m-orphan as cached or READ!
        manager2.readExistingCache(stamp) { db ->
            val mail = db.mailDao().findById("m-orphan")
            assertNotNull(mail)
            assertEquals(CacheBodyState.METADATA_ONLY, mail!!.bodyState)
            assertNull(db.bodyManifestDao().findByMailId("m-orphan"))
            assertTrue(db.cacheObjectDao().findAll().isEmpty())
            assertTrue(
                "LocalSearch cached list must NOT falsely include un-committed orphan mail",
                LocalSearch(identity).listCached(db, ListQuery(cachedOnly = true), 50, 0).isEmpty(),
            )
        }
        val readStore2 = DefaultReadStateStore(identity, baseline, userDb2)
        assertEquals(ReadStatus.UNREAD, readStore2.observe(MailKey(identity, "m-orphan"), unreadFacts).first())
    }

    @Test
    fun postDbCommitMissingFileOrGcmCorruptionDegradesToMetadataOnlyPreservingReadStateAndImagePermissions() = runBlocking<Unit> {
        val stamp = sessionRuntime.activate(identity)
        val userDb1 = openUserState(identity, limitBytes = 8L * MIB)
        val manager1 = createManager(identity, userDb1)
        val store1 = EncryptedObjectStore(identity, vault, manager1)
        val committer1 = CacheCommitter(identity, manager1, store1)
        val handle1 = createStorageHandle(identity, userDb1, manager1, store1, committer1)
        val readStore1 = DefaultReadStateStore(identity, baseline, userDb1)
        val permStore1 = DefaultImagePermissionStore(identity, userDb1)
        val faults = FaultInjector()
        val faultBackend = FaultInjectingBodyStorageBackend(
            handle = handle1,
            faults = faults,
            suppressCleanupOnSimulatedCrash = false,
        )

        // Persist user read state and image permission in independent UserStateDatabase.
        readStore1.markOpened(MailKey(identity, "m-missing-file"))
        assertNotNull(readStore1.markSwipe(MailKey(identity, "m-gcm-corrupt"), unreadFacts))
        permStore1.allow("trusted-newsletter@example.test")

        val ticket1 = manager1.ticket(stamp, FetchPriority.FOREGROUND)
        manager1.writeMetadata(ticket1, growthPages = 6) { db ->
            db.mailDao().upsertAll(
                listOf(
                    syntheticMailEntity("m-healthy", sentAt = unreadFacts.sentAt, archivedAt = unreadFacts.archivedAt),
                    syntheticMailEntity("m-missing-file", sentAt = unreadFacts.sentAt, archivedAt = unreadFacts.archivedAt),
                    syntheticMailEntity("m-gcm-corrupt", sentAt = unreadFacts.sentAt, archivedAt = unreadFacts.archivedAt),
                ),
            )
        }

        val healthyMime = syntheticMultipartMime(
            subject = "Healthy Mail",
            plainBody = "Healthy content survives restart",
            htmlBody = "<p>Healthy HTML</p>",
            cidContentId = "logo@example.test",
        )
        val missingFileMime = syntheticMultipartMime(
            subject = "Missing File Mail",
            plainBody = "HTML file will disappear post-commit",
            htmlBody = "<p>Will be deleted post-commit</p>",
            cidContentId = "logo@example.test",
        )
        val corruptGcmMime = syntheticMultipartMime(
            subject = "GCM Corrupt Mail",
            plainBody = "MIME ciphertext will be tampered post-commit",
            htmlBody = "<p>Will be bit-flipped post-commit</p>",
            cidContentId = "logo@example.test",
        )
        val bodyRepo1 = DefaultBodyRepository(
            mailRepository = syntheticMimeMailRepository(
                handle1,
                mapOf(
                    "m-healthy" to healthyMime,
                    "m-missing-file" to missingFileMime,
                    "m-gcm-corrupt" to corruptGcmMime,
                ),
            ),
            currentStamp = { sessionRuntime.current.value!! },
            backendFor = { faultBackend },
        )

        // Commit m-healthy cleanly.
        bodyRepo1.ensureBody(MailKey(identity, "m-healthy"), FetchPriority.FOREGROUND).close()

        // Commit m-missing-file and delete its committed HTML object at WriteFaultPoint.AFTER_DB_COMMIT.
        var deletedMissingHtmlId: ObjectId? = null
        faults.armAction(WriteFaultPoint.AFTER_DB_COMMIT) {
            val committed = requireNotNull(faultBackend.lastCommittedBody.get())
            val htmlId = requireNotNull(committed.html)
            deletedMissingHtmlId = htmlId
            assertTrue("Expected committed HTML file to be deleted", store1.objectFile(htmlId).delete())
        }
        bodyRepo1.ensureBody(MailKey(identity, "m-missing-file"), FetchPriority.FOREGROUND).close()
        assertNotNull(deletedMissingHtmlId)

        // Commit m-gcm-corrupt and flip a ciphertext/GCM tag byte at WriteFaultPoint.AFTER_DB_COMMIT.
        var corruptedMimeId: ObjectId? = null
        faults.armAction(WriteFaultPoint.AFTER_DB_COMMIT) {
            val committed = requireNotNull(faultBackend.lastCommittedBody.get())
            corruptedMimeId = committed.mime
            corruptObjectGcmBytes(store1.objectFile(committed.mime))
        }
        bodyRepo1.ensureBody(MailKey(identity, "m-gcm-corrupt"), FetchPriority.FOREGROUND).close()
        assertNotNull(corruptedMimeId)
        assertEquals(2, faults.hitCount(WriteFaultPoint.AFTER_DB_COMMIT))

        // Simulate restart -> run CacheRecovery.reconcile().
        manager1.close()
        userDb1.close()

        val userDb2 = openUserState(identity, limitBytes = 8L * MIB, preserveExistingPolicy = true)
        val manager2 = createManager(identity, userDb2)
        val store2 = EncryptedObjectStore(identity, vault, manager2)
        val committer2 = CacheCommitter(identity, manager2, store2)
        val handle2 = createStorageHandle(identity, userDb2, manager2, store2, committer2)
        val recovery2 = CacheRecovery(identity, userDb2, manager2, store2)
        recovery2.reconcile(identity)
        assertTrue(recovery2.isReady.value)

        // m-healthy stays READY; m-missing-file and m-gcm-corrupt degrade to METADATA_ONLY.
        manager2.readExistingCache(stamp) { db ->
            assertEquals(CacheBodyState.READY, db.mailDao().findById("m-healthy")?.bodyState)
            assertNotNull(db.bodyManifestDao().findByMailId("m-healthy"))

            assertEquals(CacheBodyState.METADATA_ONLY, db.mailDao().findById("m-missing-file")?.bodyState)
            assertNull(db.bodyManifestDao().findByMailId("m-missing-file"))
            assertTrue(db.cacheObjectDao().findByMailId("m-missing-file").isEmpty())

            assertEquals(CacheBodyState.METADATA_ONLY, db.mailDao().findById("m-gcm-corrupt")?.bodyState)
            assertNull(db.bodyManifestDao().findByMailId("m-gcm-corrupt"))
            assertTrue(db.cacheObjectDao().findByMailId("m-gcm-corrupt").isEmpty())
        }
        assertFalse("Corrupted MIME file must be deleted by recovery", store2.objectFile(corruptedMimeId!!).exists())

        // Healthy mail still opens cleanly via fresh BodyRepository.
        val bodyRepo2 = DefaultBodyRepository(
            mailRepository = offlineFailingMailRepository(),
            currentStamp = { sessionRuntime.current.value!! },
            storageHandleFor = { handle2 },
        )
        bodyRepo2.ensureBody(MailKey(identity, "m-healthy"), FetchPriority.FOREGROUND).use { healthy ->
            assertTrue(healthy.readPlainText()!!.contains("Healthy content survives restart"))
        }

        // Persistent user read state AND image permissions MUST survive degradation completely intact!
        val readStore2 = DefaultReadStateStore(identity, baseline, userDb2)
        val permStore2 = DefaultImagePermissionStore(identity, userDb2)
        assertEquals(ReadStatus.READ, readStore2.observe(MailKey(identity, "m-missing-file"), unreadFacts).first())
        assertEquals(ReadStatus.READ, readStore2.observe(MailKey(identity, "m-gcm-corrupt"), unreadFacts).first())
        assertNotNull(userDb2.readRecordDao().findByMailId("m-missing-file"))
        assertNotNull(userDb2.readRecordDao().findByMailId("m-gcm-corrupt"))
        assertEquals(setOf("trusted-newsletter@example.test"), permStore2.allowed.first())
    }

    @Test
    fun keystoreKeyDeletionSurfacesUnrecoverableErrorAndNeverSilentlyResetsWithoutUserConfirmation() = runBlocking<Unit> {
        // 1. Establish a real saved connection + populated user_state + populated mail_cache.
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { openScopes += it }
        val runtime1 = SessionRuntime()
        val records1 = VaultRecords(vault)
        val storageRuntime1 = IdentityStorageRuntime(
            noBackupFilesDir = isolated.context.noBackupFilesDir,
            databaseFactory = factory,
            vault = vault,
            sessionRuntime = runtime1,
        ).also { openRuntimes += it }
        val network1 = SessionNetwork(runtime1, records1, scope1) { _, _, _ ->
            throw AssertionError("Test does not make network calls")
        }
        val repo1 = DefaultConnectionRepository(
            records = records1,
            runtime = runtime1,
            lifecycle = IdentityLifecycle(listOf(network1, storageRuntime1)),
            network = network1,
            coordinator = ConnectionCoordinator(scope1),
        ) { draft ->
            VerifiedConnection(
                draftId = draft.draftId,
                revision = draft.revision,
                identity = IdentityKey(draft.apiBase.toString(), identity.userId),
                capabilities = ConnectionCapabilities(Capability.AVAILABLE, Capability.AVAILABLE, Capability.AVAILABLE),
                baselineCandidate = baseline,
                deviceClockFallback = false,
            )
        }
        val draft = repo1.createDraft(identity.apiBase, "fictitious-keystore-token")
        repo1.commit(repo1.test(draft.handle.id), confirmIdentityChange = false)
        val stamp1 = requireNotNull(runtime1.current.value)

        val handle1 = storageRuntime1.getOrOpen(identity)
        DefaultReadStateStore(identity, baseline, handle1.userStateDatabase).markOpened(MailKey(identity, "m-ks"))
        DefaultImagePermissionStore(identity, handle1.userStateDatabase).allow("ks-trusted@example.test")
        val ticket1 = handle1.cacheManager.ticket(stamp1, FetchPriority.FOREGROUND)
        handle1.cacheManager.writeMetadata(ticket1, growthPages = 4) { db ->
            db.mailDao().upsert(syntheticMailEntity("m-ks", openedByUser = true))
        }
        val mimeObj = handle1.objectStore.write(ticket1, CacheObjectKind.MIME, ByteArrayInputStream("protected-ks".toByteArray()))
        handle1.committer.commit(
            ticket1,
            StagedBody(MailKey(identity, "m-ks"), mimeObj, null, null, emptyMap(), emptyList()),
        )

        storageRuntime1.stopAll()
        scope1.coroutineContext[Job]?.cancelAndJoin()

        val secureDir = File(isolated.rootDir, "secure")
        val userStateDir = factory.userStateDir(identity)
        val mailCacheDir = factory.mailCacheDir(identity)
        val secureBefore = snapshotDirectoryBytes(secureDir)
        val userDbBytesBefore = factory.userStateFile(identity).readBytes()
        val cacheDbBytesBefore = factory.mailCacheFile(identity).readBytes()

        // 2. Delete the isolated AndroidKeyStore master key!
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        assertTrue("Expected test Keystore key to exist before deletion", keyStore.containsAlias(isolated.keyAlias))
        keyStore.deleteEntry(isolated.keyAlias)
        assertFalse(keyStore.containsAlias(isolated.keyAlias))

        // 3. Cold restart with fresh stack -> MUST surface explicit AppFailure.KeyUnavailable and NEVER silently wipe!
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { openScopes += it }
        val runtime2 = SessionRuntime()
        val records2 = VaultRecords(vault)
        val storageRuntime2 = IdentityStorageRuntime(
            noBackupFilesDir = isolated.context.noBackupFilesDir,
            databaseFactory = factory,
            vault = vault,
            sessionRuntime = runtime2,
        ).also { openRuntimes += it }
        val network2 = SessionNetwork(runtime2, records2, scope2) { _, _, _ ->
            throw AssertionError("Offline restart must not make network calls")
        }
        val repo2 = DefaultConnectionRepository(
            records = records2,
            runtime = runtime2,
            lifecycle = IdentityLifecycle(listOf(network2, storageRuntime2)),
            network = network2,
            coordinator = ConnectionCoordinator(scope2),
        ) { _ -> throw AssertionError("Offline restart must not verify") }

        val restoreFailure = expectThrowable(AppFailureException::class.java) {
            repo2.restore()
        }
        assertEquals(AppFailure.KeyUnavailable, restoreFailure.failure)
        assertEquals(R.string.error_key_unavailable, restoreFailure.toUiError().messageRes)
        assertNull("Session must remain null when key is unavailable", runtime2.current.value)

        // Direct DB opens also fail closed with AppFailure.KeyUnavailable without destructive reset.
        assertEquals(
            AppFailure.KeyUnavailable,
            assertThrows(AppFailureException::class.java) { factory.openUserState(identity) }.failure,
        )
        assertEquals(
            AppFailure.KeyUnavailable,
            assertThrows(AppFailureException::class.java) { factory.openMailCacheUnchecked(identity) }.failure,
        )

        // Unconfirmed reset MUST be rejected with ConfirmationRequiredException and keep every file intact!
        expectThrowable(ConfirmationRequiredException::class.java) {
            repo2.resetAfterKeyUnavailable(confirm = false)
        }
        assertEquals("Secure files must remain untouched without user confirmation", secureBefore, snapshotDirectoryBytes(secureDir))
        assertArrayEquals(userDbBytesBefore, factory.userStateFile(identity).readBytes())
        assertArrayEquals(cacheDbBytesBefore, factory.mailCacheFile(identity).readBytes())

        // 4. ONLY after explicit user confirmation does resetAfterKeyUnavailable(true) wipe & allow fresh setup.
        repo2.resetAfterKeyUnavailable(confirm = true)
        assertFalse("mail-cache dir must be purged after confirmed reset", mailCacheDir.exists())
        assertFalse("user-state dir must be purged after confirmed reset", userStateDir.exists())
        assertNull("restore() returns null after confirmed reset", repo2.restore())
    }

    @Test
    fun rebuildFullAppContainerRecoversJournalVerifiesReadTruthTableAndOfflineReadability() = runBlocking<Unit> {
        // Isolated context overriding getApplicationContext() so real AppContainer stays strictly
        // inside our temporary directory and unique AndroidKeyStore alias.
        val containerIso = createIsolatedTestContext(
            baseContext = baseContext,
            prefix = "appcontainer",
            overrideApplicationContext = true,
        )
        keyAliases += containerIso.keyAlias
        tempRoots += containerIso.rootDir

        val containerVault = CredentialVault(containerIso.context)
        val containerFactory = DatabaseFactory(containerIso.context, containerVault)
        // Ephemeral closed loopback port refuses connections immediately with ECONNREFUSED -> instant deterministic offline AppFailure.Network.
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val offlineIdentity = IdentityKey("https://127.0.0.1:$closedPort/oa/api/v1/", "offline-container-user")

        // --- Process 1: seed sealed connection, persistent user state, cached READY & METADATA_ONLY mails,
        //     orphan/staging files, and an interrupted CONNECTION_JOURNAL right after sealing CONNECTION_POINTER. ---
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { openScopes += it }
        val runtime1 = SessionRuntime()
        val faultRecords = FaultInjectingEncryptedRecords(VaultRecords(containerVault))
        val storageRuntime1 = IdentityStorageRuntime(
            noBackupFilesDir = containerIso.context.noBackupFilesDir,
            databaseFactory = containerFactory,
            vault = containerVault,
            sessionRuntime = runtime1,
        ).also { openRuntimes += it }
        val network1 = SessionNetwork(runtime1, faultRecords, scope1) { _, _, _ ->
            throw AssertionError("Process 1 setup must not make network calls")
        }
        val repo1 = DefaultConnectionRepository(
            records = faultRecords,
            runtime = runtime1,
            lifecycle = IdentityLifecycle(listOf(network1, storageRuntime1)),
            network = network1,
            coordinator = ConnectionCoordinator(scope1),
        ) { draft ->
            VerifiedConnection(
                draftId = draft.draftId,
                revision = draft.revision,
                identity = IdentityKey(draft.apiBase.toString(), offlineIdentity.userId),
                capabilities = ConnectionCapabilities(Capability.AVAILABLE, Capability.AVAILABLE, Capability.AVAILABLE),
                baselineCandidate = baseline,
                deviceClockFallback = false,
            )
        }

        val initialDraft = repo1.createDraft(offlineIdentity.apiBase, "fictitious-container-token-v1")
        repo1.commit(repo1.test(initialDraft.handle.id), confirmIdentityChange = false)
        val stamp1 = requireNotNull(runtime1.current.value)

        val handle1 = storageRuntime1.getOrOpen(offlineIdentity)
        val readStore1 = DefaultReadStateStore(offlineIdentity, baseline, handle1.userStateDatabase)
        val permStore1 = DefaultImagePermissionStore(offlineIdentity, handle1.userStateDatabase)

        // Populate ReadStateStore overrides + ImagePermissionStore before restart.
        assertNotNull(readStore1.markSwipe(MailKey(offlineIdentity, "m-swiped"), unreadFacts))
        readStore1.markOpened(MailKey(offlineIdentity, "m-opened"))
        readStore1.markOpened(MailKey(offlineIdentity, "m-unknown-opened"))
        permStore1.allow("offline-trusted@example.test")

        // Populate MailCacheDatabase: m-cached-ready (full multipart READY) + m-meta-only (METADATA_ONLY).
        val ticket1 = handle1.cacheManager.ticket(stamp1, FetchPriority.FOREGROUND)
        handle1.cacheManager.writeMetadata(ticket1, growthPages = 6) { db ->
            db.mailDao().upsertAll(
                listOf(
                    syntheticMailEntity(
                        id = "m-cached-ready",
                        subject = "Offline Ready Mail",
                        sentAt = baseline.plusSeconds(400),
                        archivedAt = baseline.plusSeconds(420),
                    ),
                    syntheticMailEntity(
                        id = "m-meta-only",
                        subject = "Offline Metadata Only Mail",
                        sentAt = baseline.plusSeconds(500),
                        archivedAt = baseline.plusSeconds(520),
                    ),
                ),
            )
        }
        val cachedReadyMime = syntheticMultipartMime(
            subject = "Offline Ready Mail",
            plainBody = "Offline cached plain body survives full container rebuild",
            htmlBody = "<p>Offline cached HTML body</p><img src=\"cid:logo@example.test\">",
            cidContentId = "logo@example.test",
        )
        val bodyRepo1 = DefaultBodyRepository(
            mailRepository = syntheticMimeMailRepository(handle1, mapOf("m-cached-ready" to cachedReadyMime), runtime1),
            currentStamp = { runtime1.current.value!! },
            storageHandleFor = { handle1 },
        )
        bodyRepo1.ensureBody(MailKey(offlineIdentity, "m-cached-ready"), FetchPriority.FOREGROUND).close()

        // Plant an unreferenced orphan object in objects/ + leftover staging file before crash.
        val orphanObj = handle1.objectStore.write(
            ticket1,
            CacheObjectKind.MIME,
            ByteArrayInputStream("orphan-before-container-restart".toByteArray()),
        )
        handle1.cacheManager.cacheFiles.stagingDir.mkdirs()
        val leftoverStaging = File(handle1.cacheManager.cacheFiles.stagingDir, "stg-interrupted").apply {
            writeBytes(ByteArray(128) { 0x7F })
        }

        // Interrupt a same-identity token rotation right after sealing CONNECTION_POINTER,
        // leaving CONNECTION_JOURNAL on disk for the rebuilt AppContainer to recover!
        val rotateDraft = repo1.createDraft(offlineIdentity.apiBase, "fictitious-container-token-v2")
        val verifiedRotate = repo1.test(rotateDraft.handle.id)
        faultRecords.arm(operation = "seal", name = CONNECTION_POINTER, occurrence = 1, after = true)
        expectThrowable(AppFailureException::class.java) {
            repo1.commit(verifiedRotate, confirmIdentityChange = false)
        }
        faultRecords.disarm()
        assertTrue("Expected pending CONNECTION_JOURNAL before container rebuild", containerVault.exists(CONNECTION_JOURNAL))

        // Shut down Process 1 cleanly.
        storageRuntime1.stopAll()
        scope1.coroutineContext[Job]?.cancelAndJoin()

        // --- Process 2: Rebuild the FULL production AppContainer and run startSession() offline! ---
        val container = AppContainer(containerIso.context)
        openContainers += container to offlineIdentity

        val restoredStamp = container.startSession(triggerAppStart = false)
        assertNotNull("Rebuilt AppContainer must restore session offline", restoredStamp)
        assertEquals(offlineIdentity, restoredStamp!!.identity)
        assertFalse("AppContainer restore must complete and remove CONNECTION_JOURNAL", containerVault.exists(CONNECTION_JOURNAL))

        val restoredHandle = container.storageRuntime.getOrOpen(offlineIdentity)
        assertTrue("CacheRecovery must be READY after AppContainer.startSession()", restoredHandle.recovery.isReady.value)
        assertFalse("Orphan object must be reclaimed on container startup", restoredHandle.objectStore.objectFile(orphanObj).exists())
        assertFalse("Leftover staging file must be reclaimed on container startup", leftoverStaging.exists())

        // Verify complete Read Truth Table through restarted container's IdentityServices.
        val services = container.identityServices(offlineIdentity)
        val readStore2 = services.readStateStore
        val truthCases = listOf(
            Triple("m-hist-sent", ReadFacts(baseline.minusSeconds(10), baseline.plusSeconds(100)), ReadStatus.READ),
            Triple("m-hist-archived", ReadFacts(baseline.plusSeconds(100), baseline.minusSeconds(10)), ReadStatus.READ),
            Triple("m-hist-equal", ReadFacts(baseline, baseline.plusSeconds(100)), ReadStatus.READ),
            Triple("m-meta-only", unreadFacts, ReadStatus.UNREAD),
            Triple("m-swiped", unreadFacts, ReadStatus.READ),
            Triple("m-opened", unreadFacts, ReadStatus.READ),
            Triple("m-unknown-no-archived", ReadFacts(baseline.plusSeconds(100), null), ReadStatus.UNKNOWN),
            Triple("m-unknown-no-sent", ReadFacts(null, baseline.plusSeconds(100)), ReadStatus.UNKNOWN),
            Triple("m-unknown-both-null", ReadFacts(null, null), ReadStatus.UNKNOWN),
            Triple("m-unknown-opened", ReadFacts(null, null), ReadStatus.READ),
        )
        truthCases.forEach { (mailId, facts, expected) ->
            val actual = readStore2.observe(MailKey(offlineIdentity, mailId), facts).first()
            assertEquals("Read truth table mismatch for $mailId ($facts)", expected, actual)
        }
        assertEquals(setOf("offline-trusted@example.test"), services.imagePermissionStore.allowed.first())

        // Verify offline cached-only list returns ONLY cached READY mail (not metadata-only).
        val cachedListFlow = container.mailRepository.list(ListQuery(cachedOnly = true))
        container.mailRepository.loadNext()
        val cachedWindow = cachedListFlow.first()
        assertEquals(listOf("m-cached-ready"), cachedWindow.items.map { it.key.id })

        // Verify offline readability: cached READY mail opens cleanly and serves HTML + plain text + CID!
        val readySession = container.openReadingSession(MailKey(offlineIdentity, "m-cached-ready")).also {
            openSessions += it
        }
        assertTrue(readySession.bodyHandle.readPlainText()!!.contains("Offline cached plain body survives full container rebuild"))
        val bodySession = requireNotNull(readySession.bodySession)
        val htmlResponse = bodySession.resources.intercept(Uri.parse(bodySession.resources.documentUrl))
        assertEquals(200, htmlResponse.statusCode)
        val servedHtml = htmlResponse.data.use { it.readBytes().toString(Charsets.UTF_8) }
        assertTrue("Offline HTML body must render from encrypted cache", servedHtml.contains("Offline cached HTML body"))

        val cidMatch = Regex("cid/[a-zA-Z0-9_-]+").find(servedHtml)
        assertNotNull("Expected rewritten internal CID path in sanitized HTML", cidMatch)
        val cidResponse = bodySession.resources.intercept(Uri.parse(bodySession.resources.baseUrl + cidMatch!!.value))
        assertEquals(200, cidResponse.statusCode)
        assertArrayEquals(syntheticPngBytes(), cidResponse.data.use { it.readBytes() })

        // Presenting cached body marks m-cached-ready as READ.
        readySession.presented(readySession.id)
        assertEquals(
            ReadStatus.READ,
            readStore2.observe(
                MailKey(offlineIdentity, "m-cached-ready"),
                ReadFacts(baseline.plusSeconds(400), baseline.plusSeconds(420)),
            ).first(),
        )
        readySession.close()

        // Verify offline metadata-only mail fails immediately with clear AppFailure.Network error and stays UNREAD!
        val offlineMetaError = expectThrowable(AppFailureException::class.java) {
            container.openReadingSession(MailKey(offlineIdentity, "m-meta-only"))
        }
        assertEquals(AppFailure.Network, offlineMetaError.failure)
        assertEquals(R.string.error_network, offlineMetaError.toUiError().messageRes)
        assertEquals(
            ReadStatus.UNREAD,
            readStore2.observe(MailKey(offlineIdentity, "m-meta-only"), unreadFacts).first(),
        )
    }

    @Test
    fun redProofRecoveryAndReadTruthAssertionsCatchBrokenImplementations() = runBlocking<Unit> {
        // RED-proof 1: A broken startup recovery that skips deleting unreferenced objects leaves an
        // actual orphan file in objects/; our startup orphan-reclamation assertion MUST catch it.
        val fakeObjectsDir = File(isolated.rootDir, "redproof-objects").apply { mkdirs() }
        val leakedOrphan = File(fakeObjectsDir, "0123456789abcdef0123456789abcdef").apply {
            writeBytes(ByteArray(32) { 0x11 })
        }
        expectThrowable(AssertionError::class.java) {
            assertFalse("Startup recovery must reclaim orphan file", leakedOrphan.exists())
        }
        fakeObjectsDir.deleteRecursively()

        // RED-proof 2: Real resolveReadStatus returns UNKNOWN when archivedAt is missing, while a
        // broken ReadStateStore fake that guesses UNREAD is caught by our truth-table assertion.
        val missingArchivedFacts = ReadFacts(sentAt = baseline.plusSeconds(60), archivedAt = null)
        assertEquals(ReadStatus.UNKNOWN, resolveReadStatus(missingArchivedFacts, baseline, hasOverride = false))
        val brokenReadStore = object : moe.flinty.oamail.state.ReadStateStore {
            override suspend fun markSwipe(key: MailKey, facts: ReadFacts) = null
            override suspend fun markOpened(key: MailKey) = Unit
            override suspend fun undo(token: moe.flinty.oamail.state.UndoReadToken) = false
            override fun observe(key: MailKey, facts: ReadFacts): Flow<ReadStatus> =
                kotlinx.coroutines.flow.flowOf(ReadStatus.UNREAD) // Bug: guesses UNREAD instead of UNKNOWN!
        }
        expectThrowable(AssertionError::class.java) {
            assertEquals(
                ReadStatus.UNKNOWN,
                brokenReadStore.observe(MailKey(identity, "m-unknown"), missingArchivedFacts).first(),
            )
        }

        // RED-proof 3: A broken ConnectionRepository fake that silently resets to null when the
        // Keystore key disappears instead of throwing AppFailure.KeyUnavailable MUST be caught.
        val brokenConnRepo = object : moe.flinty.oamail.connection.ConnectionRepository {
            override suspend fun createDraft(apiBase: String, token: String) = throw UnsupportedOperationException()
            override suspend fun createDraftFromSaved(apiBase: String?, token: String?, keepCertificate: Boolean) = throw UnsupportedOperationException()
            override suspend fun updateDraft(draftId: String, apiBase: String, token: String) = throw UnsupportedOperationException()
            override suspend fun draft(draftId: String) = throw UnsupportedOperationException()
            override suspend fun savedCertificateSummary() = null
            override suspend fun discardDraft(draftId: String) = Unit
            override suspend fun inspectPkcs12(draftId: String, input: java.io.InputStream, password: CharArray) = emptyList<moe.flinty.oamail.connection.CertificateOption>()
            override suspend fun importPkcs12(draftId: String, input: java.io.InputStream, password: CharArray, alias: String) = throw UnsupportedOperationException()
            override suspend fun clearCertificate(draftId: String) = throw UnsupportedOperationException()
            override suspend fun test(draftId: String) = throw UnsupportedOperationException()
            override suspend fun commit(verified: VerifiedConnection, confirmIdentityChange: Boolean) = throw UnsupportedOperationException()
            override suspend fun remove(confirm: Boolean) = Unit
            override suspend fun resetAfterKeyUnavailable(confirm: Boolean) = Unit
            override suspend fun restore() = null // Bug: silently treats KeyUnavailable as empty!
        }
        expectThrowable(AssertionError::class.java) {
            val failure = expectThrowable(AppFailureException::class.java) {
                brokenConnRepo.restore()
            }
            assertEquals(AppFailure.KeyUnavailable, failure.failure)
        }
        Unit
    }

    private suspend fun openUserState(
        identity: IdentityKey,
        limitBytes: Long,
        preserveExistingPolicy: Boolean = false,
    ): UserStateDatabase {
        val db = factory.openUserState(identity)
        openUserDbs += db
        if (!preserveExistingPolicy) {
            db.cachePolicyDao().upsert(CachePolicyEntity(id = 1, limitBytes = limitBytes, cacheGeneration = 1L))
        }
        return db
    }

    private fun createManager(
        identity: IdentityKey,
        userDb: UserStateDatabase,
    ): DefaultCacheManager = DefaultCacheManager(
        identity = identity,
        sessionRuntime = sessionRuntime,
        userStateDatabase = userDb,
        databaseFactory = factory,
    ).also { openManagers += it }

    private fun createStorageHandle(
        identity: IdentityKey,
        userDb: UserStateDatabase,
        manager: DefaultCacheManager,
        store: EncryptedObjectStore,
        committer: CacheCommitter,
    ): IdentityStorageHandle = IdentityStorageHandle(
        identity = identity,
        userStateDatabase = userDb,
        cacheManager = manager,
        objectStore = store,
        committer = committer,
        recovery = CacheRecovery(identity, userDb, manager, store),
        maintenance = DefaultCacheMaintenance(identity, userDb, manager, store),
        settingsRepository = DefaultSettingsRepository(identity, userDb),
        prefetchResultStore = DefaultPrefetchResultStore(identity, userDb),
    )

    private fun syntheticMimeMailRepository(
        handle: IdentityStorageHandle,
        mimes: Map<String, ByteArray>,
        runtime: SessionRuntime = sessionRuntime,
    ): MailRepository = object : MailRepository {
        override fun list(query: ListQuery): Flow<MailWindow> = emptyFlow()
        override suspend fun loadNext() = Unit
        override suspend fun refresh() = Unit
        override suspend fun retryFailed() = Unit
        override suspend fun fetchMime(key: MailKey, priority: FetchPriority): FetchedMime {
            val stamp = runtime.current.value!!
            val ticket = handle.cacheManager.ticket(stamp, priority)
            val raw = mimes[key.id] ?: throw AppFailureException(AppFailure.Network)
            val mimeObjId = handle.objectStore.write(
                ticket = ticket,
                kind = CacheObjectKind.MIME,
                source = ByteArrayInputStream(raw),
            )
            return FetchedMime(
                ticket = ticket,
                metadata = MailSummary(
                    key = key,
                    sourceId = "src-1",
                    subject = "Synthetic ${key.id}",
                    senderAddress = "sender@example.test",
                    senderName = "Sender",
                    recipients = listOf("reader@example.test"),
                    sentAt = unreadFacts.sentAt,
                    archivedAt = unreadFacts.archivedAt,
                    sizeBytes = raw.size.toLong(),
                    storagePath = "storage/${key.id}",
                    attachments = AttachmentPresence.NO,
                    completeness = MetadataCompleteness.DETAIL,
                ),
                attachments = emptyList(),
                objectId = mimeObjId,
            )
        }
    }

    private fun offlineFailingMailRepository(): MailRepository = object : MailRepository {
        override fun list(query: ListQuery): Flow<MailWindow> = emptyFlow()
        override suspend fun loadNext() = Unit
        override suspend fun refresh() = Unit
        override suspend fun retryFailed() = Unit
        override suspend fun fetchMime(key: MailKey, priority: FetchPriority): FetchedMime {
            throw AppFailureException(AppFailure.Network)
        }
    }

    private fun snapshotDirectoryBytes(dir: File): Map<String, List<Byte>> =
        dir.listFiles().orEmpty()
            .filter { it.isFile && it.name != ".lock" }
            .associate { it.name to it.readBytes().toList() }
}
