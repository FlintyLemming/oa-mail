package moe.flinty.oamail.connection

import android.content.Context
import android.content.ContextWrapper
import androidx.core.util.AtomicFile
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.IdentityKey
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConnectionRecoveryTest {
    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var vault: CredentialVault
    private lateinit var records: FaultRecords
    private lateinit var userFile: File
    private val fixtures = mutableListOf<Fixture>()
    private var purges = 0
    private var interruptPurge = false
    private val secure get() = File(root, "secure")

    @Before fun isolate() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val id = "recovery-${UUID.randomUUID()}"
        root = File(base.noBackupFilesDir, id)
        context = object : ContextWrapper(base) {
            override fun getNoBackupFilesDir(): File = root
            override fun getPackageName(): String = "${base.packageName}.$id"
        }
        vault = CredentialVault(context)
        records = FaultRecords(VaultRecords(vault))
        userFile = File(root, "fictitious-user-state")
    }

    @After fun cleanOnlyGeneratedTestData() = runBlocking {
        fixtures.forEach { it.close() }
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            .deleteEntry("${context.packageName}.credentials.v1")
        root.deleteRecursively()
        Unit
    }

    @Test fun encryptedConnectionRestoresOfflineWithImportedIdentity() = runBlocking<Unit> {
        val first = fixture()
        val draft = first.repository.createDraft(BASE, TOKEN)
        val password = "fixture-password".toCharArray()
        val p12 = TestCertificates.p12("client" to TestCertificates.leaf())
        first.repository.importPkcs12(draft.handle.id, p12.inputStream(), password, "client")
        assertTrue(password.all { it == '\u0000' })
        p12.fill(0)
        val saved = first.repository.commit(first.repository.test(draft.handle.id), false)
        assertNotNull(saved.certificateRecord)
        listOf(TOKEN, BASE, "fictitious-user-one").forEach { text ->
            assertFalse(secure.walkTopDown().filter { it.isFile }.any {
                it.readBytes().toString(Charsets.ISO_8859_1).contains(text)
            })
        }
        first.close()
        val restored = fixture(offline = true)
        assertEquals(saved, restored.repository.restore())
        val stamp = restored.runtime.current.value
        assertEquals(saved, restored.repository.restore())
        assertEquals(stamp, restored.runtime.current.value)
        assertEquals(TOKEN, vault.open(saved.credentialRecord).decodeToString())
        assertTrue(TlsIdentity.decode(vault.open(saved.certificateRecord!!)).keyManagers().isNotEmpty())
    }

    @Test fun committedStagingJournalRollsBackWithoutPurgingOldData() = runBlocking<Unit> {
        val first = fixture()
        val old = first.save(TOKEN)
        userFile.writeText("fictitious cache")
        records.arm("seal", CONNECTION_JOURNAL, occurrence = 1, after = true)
        expectFailure { first.replace("fictitious-user-two") }
        assertNull(first.runtime.current.value)
        first.close()
        records.disarm()
        val recovered = fixture(offline = true)
        assertEquals(old, recovered.repository.restore())
        assertTrue(userFile.exists())
        assertEquals(0, purges)
        assertFalse(vault.exists(CONNECTION_JOURNAL))
        assertEquals(setOf(old.credentialRecord), vault.inventory().filter { it.name.startsWith("conn_") }.map { it.name }.toSet())
    }

    @Test fun durablePurgeIntentRecoversForwardBeforeAnyPurgeRan() = runBlocking<Unit> {
        val first = fixture()
        first.save(TOKEN)
        userFile.writeText("fictitious cache")
        records.arm("seal", CONNECTION_JOURNAL, occurrence = 2, after = true)
        expectFailure { first.replace("fictitious-user-two") }
        assertEquals(0, purges)
        first.close()
        records.disarm()
        val recovered = fixture(offline = true)
        assertEquals("fictitious-user-two", recovered.repository.restore()!!.identity.userId)
        assertFalse(userFile.exists())
        assertEquals(1, purges)
        assertFalse(vault.exists(CONNECTION_JOURNAL))
    }

    @Test fun interruptedPurgeNeverRestoresPartiallyDeletedOldIdentity() = runBlocking<Unit> {
        val first = fixture()
        first.save(TOKEN)
        userFile.writeText("fictitious cache")
        interruptPurge = true
        expectFailure { first.replace("fictitious-user-two") }
        assertFalse(userFile.exists())
        assertNull(first.runtime.current.value)
        first.close()
        interruptPurge = false
        val recovered = fixture(offline = true)
        val saved = recovered.repository.restore()!!
        assertEquals("fictitious-user-two", saved.identity.userId)
        assertEquals(2, purges)
        assertEquals(saved, recovered.repository.restore())
        assertEquals(2, purges)
    }

    @Test fun committedPointerDoesNotRepeatAlreadyCompletedPurge() = runBlocking<Unit> {
        val first = fixture()
        first.save(TOKEN)
        userFile.writeText("fictitious cache")
        records.arm("seal", CONNECTION_POINTER, after = true)
        expectFailure { first.replace("fictitious-user-two") }
        assertEquals(1, purges)
        first.close()
        records.disarm()
        val recovered = fixture(offline = true)
        assertEquals("fictitious-user-two", recovered.repository.restore()!!.identity.userId)
        assertEquals(1, purges)
        assertFalse(vault.exists(CONNECTION_JOURNAL))
    }

    @Test fun removalTombstoneRecoversAfterOldCredentialWasDeleted() = runBlocking<Unit> {
        val first = fixture()
        val old = first.save(TOKEN)
        userFile.writeText("fictitious cache")
        records.arm("remove", old.credentialRecord, after = true)
        expectFailure { first.repository.remove(true) }
        assertFalse(vault.exists(old.credentialRecord))
        assertTrue(vault.exists(CONNECTION_JOURNAL))
        first.close()
        records.disarm()
        val recovered = fixture(offline = true)
        assertNull(recovered.repository.restore())
        assertNull(recovered.runtime.current.value)
        assertTrue(vault.exists(CONNECTION_POINTER))
        assertFalse(vault.exists(CONNECTION_JOURNAL))
        assertFalse(userFile.exists())
        assertEquals(1, purges)
    }

    @Test fun interruptedRotationKeepsBaselineAndUserData() = runBlocking<Unit> {
        val first = fixture()
        val old = first.save(TOKEN)
        userFile.writeText("fictitious cache")
        records.arm("seal", CONNECTION_POINTER, after = false)
        expectFailure { first.save("replacement-fictitious-token") }
        first.close()
        records.disarm()
        val recovered = fixture(offline = true)
        assertEquals(old, recovered.repository.restore())
        assertTrue(userFile.exists())
        assertEquals(0, purges)
    }

    @Test fun pendingJournalAndBackupPointerRestoreCompleteOldConnection() = runBlocking<Unit> {
        val first = fixture()
        val old = first.save(TOKEN)
        first.close()
        val pointer = File(secure, CONNECTION_POINTER)
        assertTrue(pointer.renameTo(File(secure, "$CONNECTION_POINTER.bak")))
        File(secure, "$CONNECTION_JOURNAL.new").writeBytes(byteArrayOf(1, 2))
        val orphan = "conn_credential_${UUID.randomUUID().toString().replace("-", "") }"
        File(secure, "$orphan.new").writeBytes(byteArrayOf(3))
        val inventory = vault.inventory().associateBy { it.name }
        assertTrue(inventory.getValue(CONNECTION_POINTER).committed)
        assertFalse(inventory.getValue(CONNECTION_JOURNAL).committed)
        assertTrue(inventory.getValue(CONNECTION_JOURNAL).pending)
        assertEquals(old, fixture(offline = true).repository.restore())
        assertTrue(pointer.isFile)
        assertFalse(vault.exists(CONNECTION_JOURNAL))
        assertFalse(vault.exists(orphan))
    }

    @Test fun interruptionInsideFirstJournalWriteRetainsCompleteOldConnection() = runBlocking<Unit> {
        val first = fixture()
        val old = first.save(TOKEN)
        first.close()
        interruptFirstWrite(CONNECTION_JOURNAL)
        assertEquals(old, fixture(offline = true).repository.restore())
        assertFalse(vault.exists(CONNECTION_JOURNAL))
    }

    @Test fun interruptionInsideFirstPointerWriteResumesDurableIntent() = runBlocking<Unit> {
        val first = fixture()
        records.arm("seal", CONNECTION_POINTER, after = false)
        expectFailure { first.save(TOKEN) }
        first.close()
        records.disarm()
        interruptFirstWrite(CONNECTION_POINTER)
        val recovered = fixture(offline = true).repository.restore()!!
        assertEquals(TOKEN, vault.open(recovered.credentialRecord).decodeToString())
        assertTrue(File(secure, CONNECTION_POINTER).isFile)
        assertFalse(File(secure, "$CONNECTION_POINTER.new").exists())
        assertFalse(vault.exists(CONNECTION_JOURNAL))
    }

    private fun interruptFirstWrite(name: String) {
        val base = File(secure, name)
        assertFalse(base.exists())
        val stream = AtomicFile(base).startWrite()
        stream.write(byteArrayOf(1, 12, 0))
        stream.flush()
        stream.fd.sync()
        stream.close()
        assertFalse(base.exists())
        val record = vault.inventory().single { it.name == name }
        assertFalse(record.committed)
        assertTrue(record.pending)
    }

    @Test fun keyDeletionLeavesRecoveryArtifactsIntact() = runBlocking<Unit> {
        val first = fixture()
        first.save(TOKEN)
        val orphan = "conn_credential_${UUID.randomUUID().toString().replace("-", "") }"
        vault.seal(orphan, "staged-fictitious-token".toByteArray())
        first.close()
        val before = secure.listFiles()!!.associate { it.name to it.readBytes().toList() }
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            .deleteEntry("${context.packageName}.credentials.v1")
        val recovered = fixture(offline = true)
        val failure = expectFailure { recovered.repository.restore() }
        assertEquals(AppFailure.KeyUnavailable, failure.failure)
        assertNull(recovered.runtime.current.value)
        assertEquals(before, secure.listFiles()!!.associate { it.name to it.readBytes().toList() })
    }

    @Test fun confirmedResetRecoversDeviceAfterKeyDeletion() = runBlocking<Unit> {
        val first = fixture()
        first.save(TOKEN)
        userFile.writeText("fictitious cache")
        first.close()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            .deleteEntry("${context.packageName}.credentials.v1")
        val recovered = fixture(offline = true)
        assertEquals(AppFailure.KeyUnavailable, expectFailure { recovered.repository.restore() }.failure)
        try {
            recovered.repository.resetAfterKeyUnavailable(false)
            fail("Unconfirmed reset must be rejected")
        } catch (_: ConfirmationRequiredException) {
            assertTrue(userFile.exists())
        }
        recovered.repository.resetAfterKeyUnavailable(true)
        assertFalse(userFile.exists())
        assertEquals(1, purges)
        assertNull(recovered.repository.restore())

        val fresh = fixture()
        val saved = fresh.save("fresh-fictitious-token")
        assertEquals("fresh-fictitious-token", vault.open(saved.credentialRecord).decodeToString())
        assertEquals(saved, fixture(offline = true).repository.restore())
    }

    private fun fixture(offline: Boolean = false): Fixture = Fixture(offline).also { fixtures += it }

    private inner class Fixture(private val offline: Boolean) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val runtime = SessionRuntime()
        var user = "fictitious-user-one"
        private val network = SessionNetwork(runtime, records, scope) { _, _, _ ->
            throw AssertionError("Offline restoration must not create an HTTP client")
        }
        private val data = object : IdentityLifecycle.Participant {
            override suspend fun stop(identity: IdentityKey) { assertNull(runtime.current.value) }
            override suspend fun stopAndPurge(identity: IdentityKey) {
                assertNull(runtime.current.value)
                purges++
                if (userFile.exists()) check(userFile.delete())
                if (interruptPurge) throw IOException("Injected interruption after partial cleanup")
            }
            override suspend fun stopAll() { assertNull(runtime.current.value) }
            override suspend fun stopAndPurgeAll() {
                assertNull(runtime.current.value)
                purges++
                if (userFile.exists()) check(userFile.delete())
                if (interruptPurge) throw IOException("Injected interruption after partial cleanup")
            }
        }
        val repository = DefaultConnectionRepository(records, runtime, IdentityLifecycle(listOf(network, data)),
            network, ConnectionCoordinator(scope)) { draft ->
            check(!offline) { "Offline restoration must not verify profile" }
            VerifiedConnection(draft.draftId, draft.revision, IdentityKey(draft.apiBase.toString(), user),
                ConnectionCapabilities(Capability.AVAILABLE, Capability.UNVERIFIED, Capability.DENIED),
                Instant.parse("2026-12-08T00:00:00Z"), false)
        }

        suspend fun save(token: String): SavedConnection {
            val draft = repository.createDraft(BASE, token)
            return repository.commit(repository.test(draft.handle.id), false)
        }

        suspend fun replace(nextUser: String): SavedConnection {
            user = nextUser
            val draft = repository.createDraft(BASE, "replacement-fictitious-token")
            return repository.commit(repository.test(draft.handle.id), true)
        }

        suspend fun close() {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            runtime.barrier { runtime.invalidateLocked() }
        }
    }

    private class FaultRecords(private val delegate: EncryptedRecords) : EncryptedRecords by delegate {
        private var operation: String? = null
        private var name: String? = null
        private var remaining = 0
        private var after = false

        fun arm(operation: String, name: String, occurrence: Int = 1, after: Boolean) {
            this.operation = operation
            this.name = name
            this.remaining = occurrence
            this.after = after
        }

        fun disarm() { operation = null }

        override fun seal(name: String, plaintext: ByteArray) = effect("seal", name) { delegate.seal(name, plaintext) }
        override fun remove(name: String) = effect("remove", name) { delegate.remove(name) }

        private fun effect(operation: String, name: String, block: () -> Unit) {
            val selected = this.operation == operation && this.name == name && --remaining == 0
            if (selected && !after) throw IOException("Injected interruption before durable effect")
            block()
            if (selected && after) throw IOException("Injected interruption after durable effect")
        }
    }

    private suspend fun expectFailure(block: suspend () -> Any?): AppFailureException {
        try { block() } catch (failure: AppFailureException) { return failure }
        throw AssertionError("Expected a recoverable connection failure")
    }

    private companion object {
        const val BASE = "https://archive.example/oa/api/v1/"
        const val TOKEN = "fictitious-device-recovery-token"
    }
}
