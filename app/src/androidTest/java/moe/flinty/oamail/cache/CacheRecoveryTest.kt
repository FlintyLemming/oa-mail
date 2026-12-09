package moe.flinty.oamail.cache

import android.content.Context
import android.content.ContextWrapper
import android.system.Os
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.state.CachePolicyEntity
import moe.flinty.oamail.state.ReadRecordEntity
import moe.flinty.oamail.state.UserStateDatabase
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CacheRecoveryTest {
    private lateinit var baseContext: Context
    private lateinit var context: Context
    private lateinit var vault: CredentialVault
    private lateinit var factory: DatabaseFactory
    private lateinit var sessionRuntime: SessionRuntime
    private val keyAliases = mutableListOf<String>()
    private val tempRoots = mutableListOf<File>()
    private val openUserDbs = mutableListOf<UserStateDatabase>()
    private val openManagers = mutableListOf<DefaultCacheManager>()

    private val identity = IdentityKey("https://archive.example/api/v1/", "recovery-user")

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        val isolated = createIsolatedContext("crecov")
        context = isolated.first
        vault = CredentialVault(context)
        factory = DatabaseFactory(context, vault)
        sessionRuntime = SessionRuntime()
    }

    @After
    fun tearDown() {
        runBlocking {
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
    fun commitPublishesReadyBodyAndRestartRecoveryPreservesValidReadyMailAndCancelsOldGeneration() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 8L * MIB)
        userDb.readRecordDao().upsert(ReadRecordEntity(mailId = "mail-ok", version = 4L))

        val manager1 = createManager(identity, userDb)
        val store1 = EncryptedObjectStore(identity, vault, manager1)
        val committer1 = CacheCommitter(identity, manager1, store1)
        val oldTicket = manager1.ticket(stamp, FetchPriority.FOREGROUND)

        manager1.writeMetadata(oldTicket, growthPages = 4) { db ->
            db.mailDao().upsert(sampleMail("mail-ok"))
        }

        val mimeBytes = "From: a@example.test\r\n\r\nhello-body-secret".toByteArray()
        val htmlBytes = "<p>hello-html-secret</p>".toByteArray()
        val textBytes = "hello-text-secret".toByteArray()
        val cidBytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)

        val mimeId = store1.write(oldTicket, CacheObjectKind.MIME, ByteArrayInputStream(mimeBytes))
        val htmlId = store1.write(oldTicket, CacheObjectKind.HTML, ByteArrayInputStream(htmlBytes))
        val textId = store1.write(oldTicket, CacheObjectKind.TEXT, ByteArrayInputStream(textBytes))
        val cidId = store1.write(oldTicket, CacheObjectKind.CID, ByteArrayInputStream(cidBytes))

        val body = StagedBody(
            key = MailKey(identity, "mail-ok"),
            mime = mimeId,
            html = htmlId,
            text = textId,
            cid = mapOf("cid:logo@example.test" to cidId),
            attachmentObjects = emptyList(),
        )
        committer1.commit(oldTicket, body)

        // Close first instance to simulate app process restart.
        manager1.close()

        val manager2 = createManager(identity, userDb)
        val store2 = EncryptedObjectStore(identity, vault, manager2)
        val recovery = CacheRecovery(identity, userDb, manager2, store2)
        assertFalse("Cache READY state must not be published before recovery completes", recovery.isReady.value)

        recovery.reconcile(identity)
        assertTrue(recovery.isReady.value)

        // Old ticket from before recovery must be rejected because recovery bumps process cacheGeneration.
        var staleRejected = false
        try {
            manager2.reserve(oldTicket, 4096L).close()
        } catch (_: StaleCacheGenerationException) {
            staleRejected = true
        }
        assertTrue("Pre-recovery ticket must be invalidated by recovery generation bump", staleRejected)

        // Fresh ticket after recovery works, and committed READY mail + objects + read state remain intact.
        val freshTicket = manager2.ticket(stamp, FetchPriority.FOREGROUND)
        manager2.writeMetadata(freshTicket, growthPages = 0) { db ->
            val mail = db.mailDao().findById("mail-ok")
            assertNotNull(mail)
            assertEquals(CacheBodyState.READY, mail!!.bodyState)
            assertNotNull(db.bodyManifestDao().findByMailId("mail-ok"))
            assertEquals(4, db.cacheObjectDao().findByMailId("mail-ok").count { it.committed })
        }
        assertArrayEquals(mimeBytes, store2.open(mimeId).use { it.readBytes() })
        assertArrayEquals(htmlBytes, store2.open(htmlId).use { it.readBytes() })
        assertArrayEquals(textBytes, store2.open(textId).use { it.readBytes() })
        assertArrayEquals(cidBytes, store2.open(cidId).use { it.readBytes() })
        assertEquals(4L, userDb.readRecordDao().findByMailId("mail-ok")?.version)
        assertEquals(0L, manager2.usage().reserved)
    }

    @Test
    fun recoveryCleansMidStagingPreRenameAndPostRenameOrphansAndDowngradesStagingMail() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 8L * MIB)
        val manager1 = createManager(identity, userDb)
        val store1 = EncryptedObjectStore(identity, vault, manager1)
        val ticket = manager1.ticket(stamp, FetchPriority.FOREGROUND)

        // Simulate a mail left in STAGING state with uncommitted cache_object rows + post-rename unreferenced object.
        val orphanCommittedFileId = store1.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream("orphan".toByteArray()))
        val stagingObjId = store1.write(ticket, CacheObjectKind.HTML, ByteArrayInputStream("uncommitted".toByteArray()))
        manager1.writeMetadata(ticket, growthPages = 4) { db ->
            db.mailDao().upsert(sampleMail("mail-staging", bodyState = CacheBodyState.STAGING))
            db.cacheObjectDao().upsert(
                CacheObjectEntity(
                    objectId = stagingObjId.value,
                    mailId = "mail-staging",
                    kind = CacheObjectKind.HTML,
                    relativeId = "objects/${stagingObjId.value}",
                    plaintextLength = 11L,
                    physicalBytes = 4096L,
                    committed = false,
                    generation = ticket.generation,
                ),
            )
        }

        // Simulate leftover staging, temp, and share files from crashed downloads.
        manager1.cacheFiles.stagingDir.mkdirs()
        manager1.cacheFiles.tempDir.mkdirs()
        manager1.cacheFiles.shareDir.mkdirs()
        val strayStaging = File(manager1.cacheFiles.stagingDir, "stg-crashed").apply { writeBytes(ByteArray(128)) }
        val strayTemp = File(manager1.cacheFiles.tempDir, "tmp-crashed").apply { writeBytes(ByteArray(128)) }
        val strayShare = File(manager1.cacheFiles.shareDir, "share-crashed").apply { writeBytes(ByteArray(128)) }
        manager1.close()

        val manager2 = createManager(identity, userDb)
        val store2 = EncryptedObjectStore(identity, vault, manager2)
        val recovery = CacheRecovery(identity, userDb, manager2, store2)
        recovery.reconcile(identity)

        assertFalse(strayStaging.exists())
        assertFalse(strayTemp.exists())
        assertFalse(strayShare.exists())
        assertFalse(store2.objectFile(orphanCommittedFileId).exists())
        assertFalse(store2.objectFile(stagingObjId).exists())

        val freshTicket = manager2.ticket(stamp, FetchPriority.FOREGROUND)
        manager2.writeMetadata(freshTicket, growthPages = 0) { db ->
            val mail = db.mailDao().findById("mail-staging")
            assertNotNull(mail)
            assertEquals(CacheBodyState.METADATA_ONLY, mail!!.bodyState)
            assertTrue(db.cacheObjectDao().findAll().isEmpty())
            assertTrue(db.bodyManifestDao().findAll().isEmpty())
        }
        assertEquals(0L, manager2.usage().reserved)
    }

    @Test
    fun failedOverwritePreservesExistingReadyVersionAndCleansNewlyStagedObjects() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 8L * MIB)
        val manager = createManager(identity, userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val committer = CacheCommitter(identity, manager, store)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        manager.writeMetadata(ticket, growthPages = 4) { db ->
            db.mailDao().upsert(sampleMail("mail-v1"))
        }

        // Commit v1 cleanly -> READY.
        val v1Mime = store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream("v1-mime".toByteArray()))
        val v1Html = store.write(ticket, CacheObjectKind.HTML, ByteArrayInputStream("<p>v1</p>".toByteArray()))
        val v1Cid = store.write(ticket, CacheObjectKind.CID, ByteArrayInputStream("v1-img".toByteArray()))
        committer.commit(
            ticket,
            StagedBody(
                key = MailKey(identity, "mail-v1"),
                mime = v1Mime,
                html = v1Html,
                text = null,
                cid = mapOf("cid:a" to v1Cid),
                attachmentObjects = emptyList(),
            ),
        )

        // Stage v2, then corrupt v2's CID before commit -> commit must fail and preserve v1 intact.
        val v2Mime = store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream("v2-mime".toByteArray()))
        val v2Html = store.write(ticket, CacheObjectKind.HTML, ByteArrayInputStream("<p>v2</p>".toByteArray()))
        val v2Cid = store.write(ticket, CacheObjectKind.CID, ByteArrayInputStream("v2-img".toByteArray()))
        flipByteInObject(store.objectFile(v2Cid))

        val corruptAttempt = expectAppFailure {
            committer.commit(
                ticket,
                StagedBody(
                    key = MailKey(identity, "mail-v1"),
                    mime = v2Mime,
                    html = v2Html,
                    text = null,
                    cid = mapOf("cid:a" to v2Cid),
                    attachmentObjects = emptyList(),
                ),
            )
        }
        assertEquals(AppFailure.CorruptContent, corruptAttempt.failure)

        // All v2 files must be cleaned up, while v1 remains READY and readable.
        assertFalse(store.objectFile(v2Mime).exists())
        assertFalse(store.objectFile(v2Html).exists())
        assertFalse(store.objectFile(v2Cid).exists())
        assertArrayEquals("v1-mime".toByteArray(), store.open(v1Mime).use { it.readBytes() })
        assertArrayEquals("<p>v1</p>".toByteArray(), store.open(v1Html).use { it.readBytes() })
        assertArrayEquals("v1-img".toByteArray(), store.open(v1Cid).use { it.readBytes() })

        // Now stage v3 cleanly, shrink limit so DB commit transaction fails with AppFailure.Limit -> v1 still preserved!
        val v3Mime = store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream("v3-mime".toByteArray()))
        val v3Html = store.write(ticket, CacheObjectKind.HTML, ByteArrayInputStream("<p>v3</p>".toByteArray()))
        val tightLimit = manager.usage().usedBytes + 16L * KIB
        userDb.cachePolicyDao().upsert(CachePolicyEntity(id = 1, limitBytes = tightLimit, cacheGeneration = ticket.generation))

        val budgetAttempt = expectAppFailure {
            committer.commit(
                ticket,
                StagedBody(
                    key = MailKey(identity, "mail-v1"),
                    mime = v3Mime,
                    html = v3Html,
                    text = null,
                    cid = emptyMap(),
                    attachmentObjects = emptyList(),
                ),
            )
        }
        assertEquals(AppFailure.Limit, budgetAttempt.failure)
        assertFalse(store.objectFile(v3Mime).exists())
        assertFalse(store.objectFile(v3Html).exists())

        // Raise limit back and verify DB still holds v1 READY cleanly.
        userDb.cachePolicyDao().upsert(CachePolicyEntity(id = 1, limitBytes = 8L * MIB, cacheGeneration = ticket.generation))
        manager.writeMetadata(ticket, growthPages = 0) { db ->
            assertEquals(CacheBodyState.READY, db.mailDao().findById("mail-v1")?.bodyState)
            assertEquals(v1Mime.value, db.bodyManifestDao().findByMailId("mail-v1")?.mimeObjectId)
        }
        assertArrayEquals("v1-mime".toByteArray(), store.open(v1Mime).use { it.readBytes() })
        assertFalse(manager.isPinned(MailKey(identity, "mail-v1")))
    }

    @Test
    fun missingOrCorruptedCidAfterRestartDowngradesMailToMetadataOnlyWithoutTouchingReadState() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 8L * MIB)
        userDb.readRecordDao().upsert(ReadRecordEntity(mailId = "mail-missing-cid", version = 10L))
        userDb.readRecordDao().upsert(ReadRecordEntity(mailId = "mail-corrupt-cid", version = 11L))

        val manager1 = createManager(identity, userDb)
        val store1 = EncryptedObjectStore(identity, vault, manager1)
        val committer1 = CacheCommitter(identity, manager1, store1)
        val ticket = manager1.ticket(stamp, FetchPriority.FOREGROUND)

        manager1.writeMetadata(ticket, growthPages = 4) { db ->
            db.mailDao().upsertAll(listOf(sampleMail("mail-missing-cid"), sampleMail("mail-corrupt-cid")))
        }

        // Mail 1: missing CID on disk after restart.
        val m1Mime = store1.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream("m1-mime".toByteArray()))
        val m1Html = store1.write(ticket, CacheObjectKind.HTML, ByteArrayInputStream("<img src='cid:1'/>".toByteArray()))
        val m1Cid = store1.write(ticket, CacheObjectKind.CID, ByteArrayInputStream("png-1".toByteArray()))
        committer1.commit(
            ticket,
            StagedBody(MailKey(identity, "mail-missing-cid"), m1Mime, m1Html, null, mapOf("1" to m1Cid), emptyList()),
        )

        // Mail 2: tampered CID on disk after restart.
        val m2Mime = store1.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream("m2-mime".toByteArray()))
        val m2Html = store1.write(ticket, CacheObjectKind.HTML, ByteArrayInputStream("<img src='cid:2'/>".toByteArray()))
        val m2Cid = store1.write(ticket, CacheObjectKind.CID, ByteArrayInputStream("png-2".toByteArray()))
        committer1.commit(
            ticket,
            StagedBody(MailKey(identity, "mail-corrupt-cid"), m2Mime, m2Html, null, mapOf("2" to m2Cid), emptyList()),
        )

        // Inject missing CID for mail 1 and corrupted CID for mail 2.
        assertTrue(store1.objectFile(m1Cid).delete())
        flipByteInObject(store1.objectFile(m2Cid))
        manager1.close()

        val manager2 = createManager(identity, userDb)
        val store2 = EncryptedObjectStore(identity, vault, manager2)
        val recovery = CacheRecovery(identity, userDb, manager2, store2)
        recovery.reconcile(identity)

        val freshTicket = manager2.ticket(stamp, FetchPriority.FOREGROUND)
        manager2.writeMetadata(freshTicket, growthPages = 0) { db ->
            // Neither mail can remain READY; both downgraded to METADATA_ONLY with manifests & objects purged.
            assertTrue(db.mailDao().findByBodyState(CacheBodyState.READY).isEmpty())
            assertEquals(CacheBodyState.METADATA_ONLY, db.mailDao().findById("mail-missing-cid")?.bodyState)
            assertEquals(CacheBodyState.METADATA_ONLY, db.mailDao().findById("mail-corrupt-cid")?.bodyState)
            assertNull(db.bodyManifestDao().findByMailId("mail-missing-cid"))
            assertNull(db.bodyManifestDao().findByMailId("mail-corrupt-cid"))
            assertTrue(db.cacheObjectDao().findAll().isEmpty())
        }

        // All incomplete objects removed from disk.
        listOf(m1Mime, m1Html, m1Cid, m2Mime, m2Html, m2Cid).forEach { id ->
            assertFalse("Incomplete object ${id.value} should be deleted", store2.objectFile(id).exists())
        }

        // UserStateDatabase read records MUST remain completely intact.
        assertEquals(10L, userDb.readRecordDao().findByMailId("mail-missing-cid")?.version)
        assertEquals(11L, userDb.readRecordDao().findByMailId("mail-corrupt-cid")?.version)
        assertEquals(0L, manager2.usage().reserved)
    }

    @Test
    fun crossIdentityCommitRejectedAndMissingStandaloneAttachmentDoesNotDowngradeReadyBody() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 8L * MIB)
        val manager1 = createManager(identity, userDb)
        val store1 = EncryptedObjectStore(identity, vault, manager1)
        val committer1 = CacheCommitter(identity, manager1, store1)
        val ticket = manager1.ticket(stamp, FetchPriority.FOREGROUND)

        manager1.writeMetadata(ticket, growthPages = 4) { db ->
            db.mailDao().upsert(sampleMail("mail-att"))
        }

        val mimeId = store1.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream("mime-att".toByteArray()))
        val textId = store1.write(ticket, CacheObjectKind.TEXT, ByteArrayInputStream("plain-body".toByteArray()))
        val attId = store1.write(ticket, CacheObjectKind.ATTACHMENT, ByteArrayInputStream("pdf-bytes".toByteArray()))

        // Cross-identity commit MUST be rejected.
        val otherIdentity = IdentityKey("https://archive.example/api/v1/", "other-user")
        var crossIdentityRejected = false
        try {
            committer1.commit(
                ticket,
                StagedBody(MailKey(otherIdentity, "mail-att"), mimeId, null, textId, emptyMap(), emptyList()),
            )
        } catch (_: StaleSessionException) {
            crossIdentityRejected = true
        }
        assertTrue(crossIdentityRejected)

        // Commit valid body + standalone attachment row.
        committer1.commit(
            ticket,
            StagedBody(MailKey(identity, "mail-att"), mimeId, null, textId, emptyMap(), listOf(attId)),
        )
        manager1.writeMetadata(ticket, growthPages = 2) { db ->
            db.attachmentDao().upsertAll(
                listOf(
                    AttachmentEntity(
                        id = "att-row-1",
                        mailId = "mail-att",
                        remoteAttachmentId = "rem-1",
                        partId = null,
                        filename = "report.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = 9L,
                        storagePath = "storage/att-1",
                        objectId = attId.value,
                        embedded = false,
                        sha256 = null,
                    ),
                ),
            )
        }

        // Delete standalone attachment file on disk -> recovery clears attachment.objectId but keeps body READY!
        assertTrue(store1.objectFile(attId).delete())
        manager1.close()

        val manager2 = createManager(identity, userDb)
        val store2 = EncryptedObjectStore(identity, vault, manager2)
        val recovery = CacheRecovery(identity, userDb, manager2, store2)
        recovery.reconcile(identity)

        val freshTicket = manager2.ticket(stamp, FetchPriority.FOREGROUND)
        manager2.writeMetadata(freshTicket, growthPages = 0) { db ->
            assertEquals(CacheBodyState.READY, db.mailDao().findById("mail-att")?.bodyState)
            val att = db.attachmentDao().findByMailId("mail-att").single()
            assertNull("Missing standalone attachment must clear objectId", att.objectId)
            assertNull(db.cacheObjectDao().findById(attId.value))
        }
        assertArrayEquals("plain-body".toByteArray(), store2.open(textId).use { it.readBytes() })
    }

    @Test
    fun recoveryUnlinksSymlinkedStagingAndNestedSymlinkWithoutTouchingExternalTarget() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 8L * MIB)
        val manager = createManager(identity, userDb)
        val store = EncryptedObjectStore(identity, vault, manager)
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)

        // Ensure cache root exists.
        manager.writeMetadata(ticket, growthPages = 2) { db ->
            db.sourceDao().upsertAll(listOf(SourceEntity("s1", "Inbox", 1L)))
        }
        manager.close()

        // Create external target directories outside mail-cache/<sha256> with sentinel files.
        val externalRoot = File(context.noBackupFilesDir, "external-target-${UUID.randomUUID()}").apply { mkdirs() }
        val externalFileA = File(externalRoot, "preserve-a.txt").apply { writeText("must-survive-a") }
        val externalSub = File(externalRoot, "sub").apply { mkdirs() }
        val externalFileB = File(externalSub, "preserve-b.txt").apply { writeText("must-survive-b") }

        val files = manager.cacheFiles
        files.stagingDir.deleteRecursively()
        Os.symlink(externalRoot.absolutePath, files.stagingDir.absolutePath)

        files.tempDir.mkdirs()
        val nestedSymlink = File(files.tempDir, "escape-link")
        Os.symlink(externalSub.absolutePath, nestedSymlink.absolutePath)

        val manager2 = createManager(identity, userDb)
        val store2 = EncryptedObjectStore(identity, vault, manager2)
        val recovery = CacheRecovery(identity, userDb, manager2, store2)
        recovery.reconcile(identity)

        // Symlinks must be unlinked, and every file inside the external target MUST remain intact.
        assertFalse("staging symlink must be unlinked", files.exists(files.stagingDir))
        assertFalse("nested symlink must be unlinked", files.exists(nestedSymlink))
        assertTrue(externalFileA.isFile)
        assertEquals("must-survive-a", externalFileA.readText())
        assertTrue(externalFileB.isFile)
        assertEquals("must-survive-b", externalFileB.readText())
    }

    @Test
    fun staleCommitFailureDoesNotForceOpenClosedDatabase() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 8L * MIB)

        // Populate mail_cache.db and stage objects, then close the DB.
        val manager1 = createManager(identity, userDb)
        val store1 = EncryptedObjectStore(identity, vault, manager1)
        val staleTicket = manager1.ticket(stamp, FetchPriority.FOREGROUND)
        manager1.writeMetadata(staleTicket, growthPages = 4) { db ->
            db.mailDao().upsert(sampleMail("mail-closed-db"))
        }
        val mimeId = store1.write(staleTicket, CacheObjectKind.MIME, ByteArrayInputStream("mime-bytes".toByteArray()))
        manager1.close()

        // Bump cacheGeneration so staleTicket is invalid.
        userDb.cachePolicyDao().upsert(CachePolicyEntity(id = 1, limitBytes = 8L * MIB, cacheGeneration = 2L))

        // Fresh manager with DB NOT opened yet; track whether openMailCacheDatabase is ever invoked.
        var dbOpenCalls = 0
        val countingManager = DefaultCacheManager(
            identity = identity,
            sessionRuntime = sessionRuntime,
            userStateDatabase = userDb,
            cacheFiles = CacheFiles(factory.mailCacheDir(identity)),
            openMailCacheDatabase = { admission ->
                dbOpenCalls++
                factory.openMailCache(identity, admission)
            },
        ).also { openManagers += it }
        val store2 = EncryptedObjectStore(identity, vault, countingManager)
        val committer2 = CacheCommitter(identity, countingManager, store2)

        var staleRejected = false
        try {
            committer2.commit(
                staleTicket,
                StagedBody(MailKey(identity, "mail-closed-db"), mimeId, null, null, emptyMap(), emptyList()),
            )
        } catch (_: StaleCacheGenerationException) {
            staleRejected = true
        }
        assertTrue(staleRejected)
        assertEquals("Stale commit failure cleanup must not force-open closed DB", 0, dbOpenCalls)
    }

    @Test
    fun reconcileFastSucceedsWithMetadataOnlyAndFailsClosedWhenKekMissingForReadyObjects() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 8L * MIB)
        val kekName = EncryptedObjectStore.objectKekSecretName(identity)

        // 1. Metadata-only cache (no encrypted objects ever written, no obj_kek in vault) must succeed reconcileFast.
        val manager1 = createManager(identity, userDb)
        val ticket1 = manager1.ticket(stamp, FetchPriority.FOREGROUND)
        manager1.writeMetadata(ticket1, growthPages = 4) { db ->
            db.mailDao().upsert(sampleMail("mail-meta-only", bodyState = CacheBodyState.METADATA_ONLY))
        }
        assertFalse("obj_kek must not exist for metadata-only cache", vault.exists(kekName))
        manager1.close()

        val manager2 = createManager(identity, userDb)
        val store2 = EncryptedObjectStore(identity, vault, manager2)
        val recovery2 = CacheRecovery(identity, userDb, manager2, store2)
        recovery2.reconcileFast(identity)
        assertTrue("reconcileFast must succeed for metadata-only DB without KEK", recovery2.isReady.value)

        // 2. Commit a READY mail (creating obj_kek), delete obj_kek from vault, and restart -> must fail closed!
        val ticket2 = manager2.ticket(stamp, FetchPriority.FOREGROUND)
        val committer2 = CacheCommitter(identity, manager2, store2)
        manager2.writeMetadata(ticket2, growthPages = 4) { db ->
            db.mailDao().upsert(sampleMail("mail-ready"))
        }
        val mimeId = store2.write(ticket2, CacheObjectKind.MIME, ByteArrayInputStream("ready-mime".toByteArray()))
        val htmlId = store2.write(ticket2, CacheObjectKind.HTML, ByteArrayInputStream("<p>ready</p>".toByteArray()))
        committer2.commit(
            ticket2,
            StagedBody(MailKey(identity, "mail-ready"), mimeId, htmlId, null, emptyMap(), emptyList()),
        )
        assertTrue(vault.exists(kekName))
        manager2.close()

        vault.remove(kekName)
        assertFalse(vault.exists(kekName))

        val manager3 = createManager(identity, userDb)
        val store3 = EncryptedObjectStore(identity, vault, manager3)
        val recovery3 = CacheRecovery(identity, userDb, manager3, store3)
        val failure = expectAppFailure { recovery3.reconcileFast(identity) }
        assertEquals(AppFailure.KeyUnavailable, failure.failure)
        assertFalse("Recovery must remain not-ready when KEK is missing for READY objects", recovery3.isReady.value)
    }

    @Test
    fun reconcileFastSkipsGcmByteScanAndBackgroundDeepVerifyDowngradesTamperedObject() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 8L * MIB)
        val manager1 = createManager(identity, userDb)
        val store1 = EncryptedObjectStore(identity, vault, manager1)
        val committer1 = CacheCommitter(identity, manager1, store1)
        val ticket1 = manager1.ticket(stamp, FetchPriority.FOREGROUND)

        manager1.writeMetadata(ticket1, growthPages = 4) { db ->
            db.mailDao().upsertAll(listOf(sampleMail("m-ok"), sampleMail("m-corrupt")))
        }

        val okMime = store1.write(ticket1, CacheObjectKind.MIME, ByteArrayInputStream("ok-mime".toByteArray()))
        val okHtml = store1.write(ticket1, CacheObjectKind.HTML, ByteArrayInputStream("<p>ok</p>".toByteArray()))
        committer1.commit(
            ticket1,
            StagedBody(MailKey(identity, "m-ok"), okMime, okHtml, null, emptyMap(), emptyList()),
        )

        val badMime = store1.write(ticket1, CacheObjectKind.MIME, ByteArrayInputStream("bad-mime".toByteArray()))
        val badHtml = store1.write(ticket1, CacheObjectKind.HTML, ByteArrayInputStream("<p>tampered</p>".toByteArray()))
        committer1.commit(
            ticket1,
            StagedBody(MailKey(identity, "m-corrupt"), badMime, badHtml, null, emptyMap(), emptyList()),
        )

        // Tamper m-corrupt HTML ciphertext without changing file length; also leave an orphan object & stray staging file.
        flipByteInObject(store1.objectFile(badHtml))
        val orphanId = store1.write(ticket1, CacheObjectKind.TEXT, ByteArrayInputStream("orphan-obj".toByteArray()))
        manager1.cacheFiles.stagingDir.mkdirs()
        val strayStaging = File(manager1.cacheFiles.stagingDir, "stg-leftover").apply { writeBytes(ByteArray(64)) }
        manager1.close()

        val manager2 = createManager(identity, userDb)
        val store2 = EncryptedObjectStore(identity, vault, manager2)
        val recovery2 = CacheRecovery(identity, userDb, manager2, store2)
        recovery2.reconcileFast(identity)

        assertTrue(recovery2.isReady.value)
        assertFalse("reconcileFast must delete stray staging files", strayStaging.exists())
        assertFalse("reconcileFast must delete unreferenced orphan object files", store2.objectFile(orphanId).exists())

        val freshTicket = manager2.ticket(stamp, FetchPriority.FOREGROUND)
        manager2.writeMetadata(freshTicket, growthPages = 0) { db ->
            // Both m-ok and m-corrupt stay READY after fast startup pass because file size/existence is intact.
            assertEquals(CacheBodyState.READY, db.mailDao().findById("m-ok")?.bodyState)
            assertEquals(CacheBodyState.READY, db.mailDao().findById("m-corrupt")?.bodyState)
        }

        // Background deep verify detects tampered GCM frame and downgrades only m-corrupt.
        recovery2.verifyCommittedObjectsBackground(identity, batchSize = 1, interBatchDelayMillis = 0L)

        manager2.writeMetadata(freshTicket, growthPages = 0) { db ->
            assertEquals(CacheBodyState.READY, db.mailDao().findById("m-ok")?.bodyState)
            assertEquals(CacheBodyState.METADATA_ONLY, db.mailDao().findById("m-corrupt")?.bodyState)
            assertNotNull(db.bodyManifestDao().findByMailId("m-ok"))
            assertNull(db.bodyManifestDao().findByMailId("m-corrupt"))
            assertTrue(db.cacheObjectDao().findByMailId("m-corrupt").isEmpty())
        }
        assertFalse(store2.objectFile(badMime).exists())
        assertFalse(store2.objectFile(badHtml).exists())
        assertArrayEquals("<p>ok</p>".toByteArray(), store2.open(okHtml).use { it.readBytes() })
        assertEquals(0L, manager2.usage().reserved)
    }

    @Test
    fun backgroundDeepVerifySkipsPinnedMailsAndNeverDeletesUncommittedInFlightObjects() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val userDb = openUserState(identity, limitBytes = 8L * MIB)
        val manager1 = createManager(identity, userDb)
        val store1 = EncryptedObjectStore(identity, vault, manager1)
        val committer1 = CacheCommitter(identity, manager1, store1)
        val ticket1 = manager1.ticket(stamp, FetchPriority.FOREGROUND)

        manager1.writeMetadata(ticket1, growthPages = 4) { db ->
            db.mailDao().upsert(sampleMail("m-pinned-corrupt"))
        }
        val pinnedMime = store1.write(ticket1, CacheObjectKind.MIME, ByteArrayInputStream("pinned-mime".toByteArray()))
        val pinnedHtml = store1.write(ticket1, CacheObjectKind.HTML, ByteArrayInputStream("<p>pinned</p>".toByteArray()))
        committer1.commit(
            ticket1,
            StagedBody(MailKey(identity, "m-pinned-corrupt"), pinnedMime, pinnedHtml, null, emptyMap(), emptyList()),
        )
        flipByteInObject(store1.objectFile(pinnedHtml))
        manager1.close()

        val manager2 = createManager(identity, userDb)
        val store2 = EncryptedObjectStore(identity, vault, manager2)
        val recovery2 = CacheRecovery(identity, userDb, manager2, store2)
        recovery2.reconcileFast(identity)

        val generationBefore = userDb.cachePolicyDao().get()!!.cacheGeneration
        val activeTicket = manager2.ticket(stamp, FetchPriority.FOREGROUND)
        // Pin m-pinned-corrupt (simulating active ReadingSession) AND stage an uncommitted object in objects/.
        val pin = manager2.pin(MailKey(identity, "m-pinned-corrupt"))
        val inFlightPayload = "in-flight-uncommitted-mime".toByteArray()
        val inFlightId = store2.write(activeTicket, CacheObjectKind.MIME, ByteArrayInputStream(inFlightPayload))
        try {
            recovery2.verifyCommittedObjectsBackground(identity, batchSize = 1, interBatchDelayMillis = 0L)

            // Pinned mail must NOT be downgraded, uncommitted in-flight object must NOT be deleted,
            // and cacheGeneration must NOT be bumped.
            assertEquals(generationBefore, userDb.cachePolicyDao().get()!!.cacheGeneration)
            manager2.validateTicket(activeTicket)
            assertTrue("Uncommitted in-flight object in objects/ must survive background deep verify", store2.objectFile(inFlightId).exists())
            assertArrayEquals(inFlightPayload, store2.open(inFlightId).use { it.readBytes() })
            manager2.writeMetadata(activeTicket, growthPages = 0) { db ->
                assertEquals(CacheBodyState.READY, db.mailDao().findById("m-pinned-corrupt")?.bodyState)
                assertNotNull(db.bodyManifestDao().findByMailId("m-pinned-corrupt"))
            }
            assertTrue(store2.objectFile(pinnedHtml).exists())
        } finally {
            pin.close()
        }

        // Once unpinned, a subsequent background pass downgrades m-pinned-corrupt while still preserving inFlightId!
        recovery2.verifyCommittedObjectsBackground(identity, batchSize = 1, interBatchDelayMillis = 0L)
        assertTrue("Uncommitted in-flight object must STILL survive after unpinned downgrade", store2.objectFile(inFlightId).exists())
        manager2.writeMetadata(activeTicket, growthPages = 0) { db ->
            assertEquals(CacheBodyState.METADATA_ONLY, db.mailDao().findById("m-pinned-corrupt")?.bodyState)
            assertNull(db.bodyManifestDao().findByMailId("m-pinned-corrupt"))
        }
        assertFalse(store2.objectFile(pinnedMime).exists())
        assertFalse(store2.objectFile(pinnedHtml).exists())
    }

    private suspend fun openUserState(identity: IdentityKey, limitBytes: Long): UserStateDatabase {
        val db = factory.openUserState(identity)
        openUserDbs += db
        db.cachePolicyDao().upsert(CachePolicyEntity(id = 1, limitBytes = limitBytes, cacheGeneration = 1L))
        return db
    }

    private fun createManager(identity: IdentityKey, userDb: UserStateDatabase): DefaultCacheManager =
        DefaultCacheManager(
            identity = identity,
            sessionRuntime = sessionRuntime,
            userStateDatabase = userDb,
            databaseFactory = factory,
        ).also { openManagers += it }

    private suspend fun expectAppFailure(block: suspend () -> Unit): AppFailureException {
        try {
            block()
        } catch (failure: AppFailureException) {
            return failure
        }
        throw AssertionError("Expected AppFailureException to be thrown")
    }

    private fun flipByteInObject(file: File) {
        RandomAccessFile(file, "rw").use { raf ->
            val pos = maxOf(0L, raf.length() - 10L)
            raf.seek(pos)
            val b = raf.read()
            raf.seek(pos)
            raf.write(b xor 0x55)
            raf.fd.sync()
        }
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
        bodyState: CacheBodyState = CacheBodyState.METADATA_ONLY,
    ) = MailEntity(
        id = id,
        sourceId = "s1",
        sentAtMillis = 1_700_000_000_000L,
        archivedAtMillis = 1_700_000_001_000L,
        subject = "Subject $id",
        senderAddress = "sender@example.test",
        senderName = "Sender",
        recipientsJson = "[\"reader@example.test\"]",
        attachmentPresence = AttachmentPresence.UNKNOWN,
        sizeBytes = 1024L,
        storagePath = "storage/$id",
        completeness = "LIST",
        bodyState = bodyState,
        searchText = "Subject $id",
        searchFolded = "subject $id",
        lastAccessMillis = 1_700_000_002_000L,
        openedByUser = false,
        prefetchedAtMillis = null,
    )
}
