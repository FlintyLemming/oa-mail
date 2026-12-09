package moe.flinty.oamail.connection

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.UTFDataFormatException
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.IdentityKey

interface ConnectionRepository {
    suspend fun createDraft(apiBase: String, token: String): DraftSummary
    suspend fun createDraftFromSaved(
        apiBase: String? = null,
        token: String? = null,
        keepCertificate: Boolean = true,
    ): DraftSummary
    suspend fun updateDraft(draftId: String, apiBase: String, token: String): DraftSummary
    suspend fun draft(draftId: String): DraftSummary
    suspend fun savedCertificateSummary(): CertificateSummary?
    suspend fun discardDraft(draftId: String)
    suspend fun inspectPkcs12(draftId: String, input: InputStream, password: CharArray): List<CertificateOption>
    suspend fun importPkcs12(draftId: String, input: InputStream, password: CharArray, alias: String): DraftSummary
    suspend fun clearCertificate(draftId: String): DraftSummary
    suspend fun test(draftId: String): VerifiedConnection
    suspend fun commit(verified: VerifiedConnection, confirmIdentityChange: Boolean): SavedConnection
    suspend fun remove(confirm: Boolean)
    suspend fun resetAfterKeyUnavailable(confirm: Boolean)
    suspend fun restore(): SavedConnection?
}

class ConnectionBusyException : IllegalStateException("Connection transition is in progress")
class StaleVerificationException : IllegalStateException("Test this draft again before saving")
class ConfirmationRequiredException : IllegalStateException("Identity change requires confirmation")

internal class ConnectionCoordinator(
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    val mutex = Mutex()
    var reserved = false
}

class DefaultConnectionRepository internal constructor(
    private val records: EncryptedRecords,
    private val runtime: SessionRuntime,
    private val lifecycle: IdentityLifecycle,
    private val network: SessionNetwork,
    private val coordinator: ConnectionCoordinator,
    private val verify: suspend (ConnectionDraft) -> VerifiedConnection,
) : ConnectionRepository {
    private class Draft(var snapshot: ConnectionDraft, var certificate: CertificateOption? = null) {
        var attempt = 0L
        var ticket: VerifiedConnection? = null
        var sourceCommit: String? = null
        fun summary() = DraftSummary(DraftHandle(snapshot.draftId), snapshot.revision, snapshot.apiBase.toString(),
            snapshot.token.isNotEmpty(), certificate)
        fun changed(next: ConnectionDraft) { snapshot = next; ticket = null }
    }

    private val drafts = mutableMapOf<String, Draft>()
    private val verifications = mutableMapOf<Deferred<VerifiedConnection>, String>()
    private var loaded = false
    private var pointer: ConnectionPointer? = null
    private val importer = Pkcs12Importer()

    override suspend fun createDraft(apiBase: String, token: String): DraftSummary {
        ready()
        val base = normalizeApiBase(apiBase)
        validToken(token)
        return locked {
            val id = randomId()
            Draft(ConnectionDraft(id, 0, base, token, null)).also { drafts[id] = it }.summary()
        }
    }

    override suspend fun createDraftFromSaved(
        apiBase: String?,
        token: String?,
        keepCertificate: Boolean,
    ): DraftSummary {
        ready()
        val source = locked {
            val current = pointer ?: throw StaleVerificationException()
            val saved = current.saved ?: throw StaleVerificationException()
            current.commitId to saved
        }
        val base = apiBase?.let(::normalizeApiBase) ?: normalizeApiBase(source.second.identity.apiBase)
        if (token != null) validToken(token)
        val (resolvedToken, tls) = try {
            withContext(Dispatchers.IO) {
                val seededToken = token ?: read(source.second.credentialRecord) { bytes ->
                    val decoded = try {
                        bytes.decodeToString(throwOnInvalidSequence = true)
                    } catch (_: CharacterCodingException) {
                        corrupt()
                    }
                    decoded.also(::validToken)
                }
                val certificateRecord = source.second.certificateRecord
                val seededTls = if (keepCertificate && certificateRecord != null) {
                    val bytes = records.open(certificateRecord)
                    try { TlsIdentity.decode(bytes) } finally { bytes.fill(0) }
                } else null
                seededToken to seededTls
            }
        } catch (failure: AppFailureException) {
            locked { if (pointer?.commitId != source.first) throw StaleVerificationException() }
            throw AppFailureException(failure.failure)
        }
        val certificate = tls?.certificateChain?.first()?.let { leaf ->
            CertificateOption("", leaf.subjectX500Principal.name, leaf.issuerX500Principal.name,
                leaf.notBefore.toInstant(), leaf.notAfter.toInstant())
        }
        return locked {
            if (pointer?.commitId != source.first) throw StaleVerificationException()
            val id = randomId()
            Draft(ConnectionDraft(id, 0, base, resolvedToken, tls), certificate)
                .also { drafts[id] = it }.summary()
        }
    }

    override suspend fun updateDraft(draftId: String, apiBase: String, token: String): DraftSummary {
        val base = normalizeApiBase(apiBase)
        validToken(token)
        return locked {
            val draft = getDraft(draftId)
            val old = draft.snapshot
            draft.changed(ConnectionDraft(draftId, Math.incrementExact(old.revision), base, token, old.tls))
            draft.summary()
        }
    }

    override suspend fun draft(draftId: String): DraftSummary = locked { getDraft(draftId).summary() }

    override suspend fun savedCertificateSummary(): CertificateSummary? {
        ready()
        val (sourceCommit, recordName) = locked {
            pointer?.saved?.certificateRecord?.let { pointer?.commitId to it }
        } ?: return null
        return try {
            withContext(Dispatchers.IO) {
                read(recordName, TlsIdentity::decodeCertificateSummary)
            }
        } catch (failure: AppFailureException) {
            locked { if (pointer?.commitId != sourceCommit) throw StaleVerificationException() }
            throw AppFailureException(failure.failure)
        }
    }

    override suspend fun discardDraft(draftId: String) {
        val cancelled = locked {
            drafts.remove(draftId)
            verifications.entries.filter { it.value == draftId }.map { it.key }
        }
        cancelled.forEach { it.cancel() }
    }

    override suspend fun inspectPkcs12(draftId: String, input: InputStream, password: CharArray): List<CertificateOption> =
        withPkcs12Input(input, password) {
            val revision = locked { getDraft(draftId).snapshot.revision }
            val options = importer.inspect(it, password)
            locked { checkRevision(draftId, revision) }
            options
        }

    override suspend fun importPkcs12(draftId: String, input: InputStream, password: CharArray, alias: String): DraftSummary =
        withPkcs12Input(input, password) {
            val revision = locked { getDraft(draftId).snapshot.revision }
            val tls = importer.importSelected(it, password, alias)
            val leaf = tls.certificateChain.first()
            locked {
                val draft = checkRevision(draftId, revision)
                val old = draft.snapshot
                draft.changed(ConnectionDraft(draftId, Math.incrementExact(revision), old.apiBase, old.token, tls))
                draft.certificate = CertificateOption(alias, leaf.subjectX500Principal.name,
                    leaf.issuerX500Principal.name, leaf.notBefore.toInstant(), leaf.notAfter.toInstant())
                draft.summary()
            }
        }

    private suspend fun <T> withPkcs12Input(input: InputStream, password: CharArray, block: suspend (InputStream) -> T): T {
        var completed = false
        var closed = false
        val borrowed = object : FilterInputStream(input) {
            override fun close() {
                if (!closed) {
                    closed = true
                    input.close()
                }
            }
        }
        try {
            return withContext(Dispatchers.IO) {
                try {
                    block(borrowed).also { completed = true }
                } finally {
                    password.fill('\u0000')
                    if (!closed) {
                        closed = true
                        // A failing provider close must not attach private diagnostics to cancellation or stale-draft errors.
                        try { input.close() } catch (_: Exception) {
                            if (completed) throw Pkcs12ImportException(Pkcs12Failure.ReadFailed)
                        }
                    }
                }
            }
        } catch (_: CancellationException) {
            password.fill('\u0000')
            if (!closed) {
                closed = true
                try {
                    withContext(NonCancellable + Dispatchers.IO) {
                        try { input.close() } catch (_: Exception) { }
                    }
                } catch (_: CancellationException) {
                }
            }
            throw CancellationException("PKCS12 operation cancelled")
        } catch (failure: Pkcs12ImportException) {
            throw Pkcs12ImportException(failure.failure)
        } catch (failure: AppFailureException) {
            throw AppFailureException(failure.failure)
        } catch (_: StaleVerificationException) {
            throw StaleVerificationException()
        } catch (_: ConnectionBusyException) {
            throw ConnectionBusyException()
        } catch (_: StaleSessionException) {
            throw StaleSessionException()
        } catch (_: IOException) {
            throw Pkcs12ImportException(Pkcs12Failure.ReadFailed)
        } finally {
            password.fill('\u0000')
            if (!closed) {
                closed = true
                withContext(NonCancellable + Dispatchers.IO) {
                    try { input.close() } catch (_: Exception) { }
                }
            }
        }
    }

    override suspend fun clearCertificate(draftId: String): DraftSummary = locked {
        val draft = getDraft(draftId)
        val old = draft.snapshot
        draft.changed(ConnectionDraft(draftId, Math.incrementExact(old.revision), old.apiBase, old.token, null))
        draft.certificate = null
        draft.summary()
    }

    override suspend fun test(draftId: String): VerifiedConnection {
        ready()
        val (binding, verification) = locked {
            val draft = getDraft(draftId)
            draft.ticket = null
            draft.attempt = Math.incrementExact(draft.attempt)
            draft.sourceCommit = pointer?.commitId
            val nextBinding = TestBinding(draft.snapshot, draft.attempt, draft.sourceCommit)
            val deferred = coordinator.scope.async(start = CoroutineStart.LAZY) { verify(nextBinding.snapshot) }
            verifications[deferred] = draftId
            nextBinding to deferred
        }
        val result = try {
            verification.await()
        } catch (_: StaleSessionException) {
            throw StaleSessionException()
        } catch (cancelled: CancellationException) {
            verification.cancel()
            withContext(NonCancellable) { kotlinx.coroutines.withTimeoutOrNull(5_000) { verification.join() } }
            throw cancelled
        } finally {
            withContext(NonCancellable) {
                coordinator.mutex.withLock { verifications.remove(verification) }
            }
        }
        currentCoroutineContext().ensureActive()
        return locked {
            val draft = checkRevision(draftId, binding.snapshot.revision)
            if (draft.attempt != binding.attempt || pointer?.commitId != binding.sourceCommit ||
                result.draftId != draftId || result.revision != binding.snapshot.revision ||
                result.identity.apiBase != binding.snapshot.apiBase.toString()) throw StaleVerificationException()
            draft.ticket = result
            result
        }
    }

    override suspend fun commit(verified: VerifiedConnection, confirmIdentityChange: Boolean): SavedConnection {
        ready()
        val transaction = coordinator.mutex.withLock {
            available()
            val draft = checkRevision(verified.draftId, verified.revision)
            if (draft.ticket !== verified || draft.sourceCommit != pointer?.commitId) throw StaleVerificationException()
            if (verified.capabilities.sources == Capability.DENIED || verified.capabilities.archive == Capability.DENIED) {
                throw AppFailureException(AppFailure.CapabilityDenied)
            }
            val old = pointer?.saved
            val same = old?.identity == verified.identity
            if (old != null && !same && !confirmIdentityChange) throw ConfirmationRequiredException()
            val id = randomId()
            val saved = SavedConnection(verified.identity, if (same) old.baseline else verified.baselineCandidate,
                if (same) old.deviceClockFallback else verified.deviceClockFallback, "conn_credential_$id",
                draft.snapshot.tls?.let { "conn_certificate_$id" })
            val journal = ConnectionJournal(id, if (same) Operation.ROTATE else Operation.REPLACE,
                pointer, ConnectionPointer(id, saved), Phase.STAGED)
            reserve()
            journal to draft.snapshot
        }
        return executeReserved {
            val (journal, snapshot) = transaction
            validateSource(journal)
            val saved = journal.target.saved!!
            val token = snapshot.token.toByteArray(Charsets.UTF_8)
            try { records.seal(saved.credentialRecord, token) } finally { token.fill(0) }
            snapshot.tls?.let { tls ->
                val bytes = tls.encode()
                try { records.seal(saved.certificateRecord!!, bytes) } finally { bytes.fill(0) }
            }
            writeJournal(journal)
            complete(journal)
            saved
        }
    }

    override suspend fun remove(confirm: Boolean) {
        ready()
        val journal = coordinator.mutex.withLock {
            available()
            if (!confirm) throw ConfirmationRequiredException()
            if (pointer?.saved == null) return
            val id = randomId()
            ConnectionJournal(id, Operation.REMOVE, pointer, ConnectionPointer(id, null), Phase.STAGED).also { reserve() }
        }
        executeReserved {
            validateSource(journal)
            writeJournal(journal)
            complete(journal)
        }
    }

    override suspend fun resetAfterKeyUnavailable(confirm: Boolean) {
        coordinator.mutex.withLock {
            available()
            if (!confirm) throw ConfirmationRequiredException()
            reserve()
        }
        executeReserved {
            lifecycle.stopAndPurgeAll()
            records.reset()
            publish(null)
        }
    }

    override suspend fun restore(): SavedConnection? {
        coordinator.mutex.withLock {
            available()
            coordinator.reserved = true
        }
        return executeReserved {
            val inventory = records.inventory()
            val disk = readPointer(inventory)
            val journal = if (inventory.any { it.name == CONNECTION_JOURNAL && it.committed }) readJournal() else null
            if (journal == null && inventory.any { it.name == CONNECTION_POINTER && !it.committed }) corrupt()
            if (journal != null) {
                invalidate()
                when (disk) {
                    journal.target -> {
                        authenticate(journal.target.saved)
                        journal.source?.saved?.let { lifecycle.stop(it.identity) }
                        finish(journal)
                    }
                    journal.source -> {
                        if (journal.phase == Phase.STAGED) {
                            authenticate(disk?.saved)
                            journal.source?.saved?.let { lifecycle.stop(it.identity) }
                            deleteSecrets(journal.target.saved)
                            records.remove(CONNECTION_JOURNAL)
                            collect(disk)
                            publish(disk)
                        } else complete(journal)
                    }
                    else -> corrupt()
                }
            } else {
                authenticate(disk?.saved)
                val unchanged = loaded && pointer == disk && runtime.current.value?.identity == disk?.saved?.identity
                if (!unchanged) {
                    invalidate()
                    pointer?.saved?.let { lifecycle.stop(it.identity) }
                    disk?.saved?.let { lifecycle.stop(it.identity) }
                }
                collect(disk, initialInventory = inventory)
                if (!unchanged) publish(disk)
            }
            diskValue()
        }
    }

    private fun validateSource(journal: ConnectionJournal) {
        val inventory = records.inventory()
        if (inventory.any { it.name == CONNECTION_JOURNAL } || readPointer(inventory) != journal.source) corrupt()
        authenticate(journal.source?.saved)
    }

    private suspend fun complete(staged: ConnectionJournal) {
        val authenticated = readJournal()
        if (authenticated != staged) corrupt()
        authenticate(staged.target.saved)
        staged.source?.saved?.let { authenticate(it) }
        var journal = staged
        if (journal.operation != Operation.ROTATE && journal.phase != Phase.PURGING) {
            journal = journal.copy(phase = Phase.PURGING)
            writeJournal(journal)
            if (readJournal() != journal) corrupt()
        }
        journal.source?.saved?.let {
            if (journal.operation == Operation.ROTATE) lifecycle.stop(it.identity)
            else lifecycle.stopAndPurge(it.identity)
        }
        currentCoroutineContext().ensureActive()
        seal(CONNECTION_POINTER, ConnectionCodec.encode(journal.target))
        finish(journal)
    }

    private suspend fun finish(journal: ConnectionJournal) {
        deleteSecrets(journal.source?.saved)
        records.remove(CONNECTION_JOURNAL)
        collect(journal.target)
        publish(journal.target)
    }

    private fun authenticate(saved: SavedConnection?) {
        if (saved == null) return
        val token = records.open(saved.credentialRecord)
        try { validToken(token.decodeToString(throwOnInvalidSequence = true)) } finally { token.fill(0) }
        saved.certificateRecord?.let { name -> records.open(name).fill(0) }
    }

    private fun collect(active: ConnectionPointer?, initialInventory: List<VaultRecord>? = null) {
        val inventory = initialInventory ?: records.inventory()
        if (inventory.any { it.name == CONNECTION_JOURNAL && it.committed }) corrupt()
        val keep = active?.saved?.let { setOfNotNull(it.credentialRecord, it.certificateRecord) }.orEmpty()
        val orphans = inventory.filter { OWNED_RECORD.matches(it.name) && it.name !in keep }
        val hasJournal = inventory.any { it.name == CONNECTION_JOURNAL }
        if (!hasJournal && orphans.isEmpty()) return
        orphans.filter { it.committed }.forEach { records.open(it.name).fill(0) }
        if (hasJournal) records.remove(CONNECTION_JOURNAL)
        orphans.forEach { records.remove(it.name) }
    }

    private fun deleteSecrets(saved: SavedConnection?) {
        if (saved == null) return
        records.remove(saved.credentialRecord)
        saved.certificateRecord?.let { records.remove(it) }
    }

    private suspend fun reserve() {
        runtime.barrier { runtime.invalidateLocked() }
        coordinator.reserved = true
    }

    private suspend fun invalidate() = coordinator.mutex.withLock {
        runtime.barrier { runtime.invalidateLocked() }
    }

    private suspend fun publish(next: ConnectionPointer?) = coordinator.mutex.withLock {
        runtime.barrier {
            next?.saved?.let { network.installLocked(it, runtime.activateLocked(it.identity)) }
            if (next?.saved == null || (pointer?.saved != null && pointer?.saved?.identity != next.saved.identity)) {
                drafts.clear()
            }
            pointer = next
            loaded = true
            drafts.values.forEach { it.ticket = null }
        }
    }

    private suspend fun <T> executeReserved(block: suspend () -> T): T {
        val task = coordinator.scope.async(start = CoroutineStart.UNDISPATCHED) {
            try {
                val active = coordinator.mutex.withLock { verifications.keys.toList() }
                active.forEach { it.cancel() }
                active.joinAll()
                withContext(Dispatchers.IO) { block() }
            } catch (failure: Throwable) {
                withContext(NonCancellable) {
                    coordinator.mutex.withLock {
                        loaded = false
                        runtime.barrier { runtime.invalidateLocked() }
                    }
                }
                when (failure) {
                    is AppFailureException -> throw AppFailureException(failure.failure)
                    is StaleSessionException -> throw StaleSessionException()
                    is IOException -> throw AppFailureException(AppFailure.Storage)
                    else -> throw failure
                }
            } finally {
                withContext(NonCancellable) { coordinator.mutex.withLock { coordinator.reserved = false } }
            }
        }
        try {
            return task.await()
        } catch (_: StaleSessionException) {
            throw StaleSessionException()
        } catch (cancelled: CancellationException) {
            task.cancel()
            withContext(NonCancellable) { kotlinx.coroutines.withTimeoutOrNull(5_000) { task.join() } }
            throw cancelled
        }
    }

    private suspend fun ready() {
        if (coordinator.mutex.withLock { available(); !loaded }) restore()
    }

    private suspend fun <T> locked(block: () -> T): T = coordinator.mutex.withLock { available(); block() }
    private fun available() { if (coordinator.reserved) throw ConnectionBusyException() }
    private fun getDraft(id: String): Draft = drafts[id] ?: throw StaleVerificationException()
    private fun checkRevision(id: String, revision: Long): Draft = getDraft(id).also {
        if (it.snapshot.revision != revision) throw StaleVerificationException()
    }
    private fun diskValue(): SavedConnection? = pointer?.saved
    private fun readPointer(inventory: List<VaultRecord>): ConnectionPointer? =
        if (inventory.any { it.name == CONNECTION_POINTER && it.committed }) read(CONNECTION_POINTER, ConnectionCodec::pointer) else null
    private fun readJournal(): ConnectionJournal = read(CONNECTION_JOURNAL, ConnectionCodec::journal)
    private fun <T> read(name: String, decode: (ByteArray) -> T): T {
        val bytes = records.open(name)
        try { return decode(bytes) } finally { bytes.fill(0) }
    }
    private fun writeJournal(journal: ConnectionJournal) = seal(CONNECTION_JOURNAL, ConnectionCodec.encode(journal))
    private fun seal(name: String, bytes: ByteArray) { try { records.seal(name, bytes) } finally { bytes.fill(0) } }
    private data class TestBinding(val snapshot: ConnectionDraft, val attempt: Long, val sourceCommit: String?)
}

internal const val CONNECTION_POINTER = "connection_pointer_v1"
internal const val CONNECTION_JOURNAL = "connection_journal_v1"
private val COMMIT_ID = Regex("[0-9a-f]{32}")
private val OWNED_RECORD = Regex("conn_(credential|certificate)_[0-9a-f]{32}")
private fun randomId(): String = UUID.randomUUID().toString().replace("-", "")
private fun corrupt(): Nothing = throw AppFailureException(AppFailure.KeyUnavailable)
private fun validToken(token: String) {
    if (token.isEmpty() || token.length > 64 * 1024 || token.any { it !in '!'..'~' }) {
        throw AppFailureException(AppFailure.Authentication)
    }
}

internal data class ConnectionPointer(val commitId: String, val saved: SavedConnection?)
internal enum class Operation { ROTATE, REPLACE, REMOVE }
internal enum class Phase { STAGED, PURGING }
internal data class ConnectionJournal(
    val transactionId: String,
    val operation: Operation,
    val source: ConnectionPointer?,
    val target: ConnectionPointer,
    val phase: Phase,
)

internal object ConnectionCodec {
    fun encode(pointer: ConnectionPointer): ByteArray = encode { writeInt(1); writePointer(pointer) }
    fun encode(journal: ConnectionJournal): ByteArray = encode {
        writeInt(1)
        writeUTF(journal.transactionId)
        writeUTF(journal.operation.name)
        writeBoolean(journal.source != null)
        journal.source?.let { writePointer(it) }
        writePointer(journal.target)
        writeUTF(journal.phase.name)
    }
    fun pointer(bytes: ByteArray): ConnectionPointer = decode(bytes) { readPointer() }
    fun journal(bytes: ByteArray): ConnectionJournal = decode(bytes) {
        val id = readUTF()
        val operation = Operation.valueOf(readUTF())
        val source = if (readBoolean()) readPointer() else null
        val target = readPointer()
        val phase = Phase.valueOf(readUTF())
        require(id == target.commitId && id != source?.commitId)
        when (operation) {
            Operation.ROTATE -> require(source?.saved != null && target.saved != null &&
                source.saved.identity == target.saved.identity && phase == Phase.STAGED &&
                source.saved.baseline == target.saved.baseline && source.saved.deviceClockFallback == target.saved.deviceClockFallback)
            Operation.REPLACE -> require(target.saved != null && source?.saved?.identity != target.saved.identity)
            Operation.REMOVE -> require(source?.saved != null && target.saved == null)
        }
        ConnectionJournal(id, operation, source, target, phase)
    }
    private fun DataOutputStream.writePointer(pointer: ConnectionPointer) {
        writeUTF(pointer.commitId)
        writeBoolean(pointer.saved != null)
        pointer.saved?.let {
            writeUTF(it.identity.apiBase)
            writeUTF(it.identity.userId)
            writeUTF(it.baseline.toString())
            writeBoolean(it.deviceClockFallback)
            writeUTF(it.credentialRecord)
            writeBoolean(it.certificateRecord != null)
            it.certificateRecord?.let(::writeUTF)
        }
    }
    private fun DataInputStream.readPointer(): ConnectionPointer {
        val id = readUTF()
        require(COMMIT_ID.matches(id))
        val saved = if (readBoolean()) {
            val base = readUTF()
            require(normalizeApiBase(base).toString() == base)
            val user = readUTF()
            require(user.isNotBlank())
            val baseline = Instant.parse(readUTF())
            val fallback = readBoolean()
            val credential = readUTF()
            val certificate = if (readBoolean()) readUTF() else null
            require(credential == "conn_credential_$id" && (certificate == null || certificate == "conn_certificate_$id"))
            SavedConnection(IdentityKey(base, user), baseline, fallback, credential, certificate)
        } else null
        return ConnectionPointer(id, saved)
    }
    private fun encode(block: DataOutputStream.() -> Unit): ByteArray = try {
        WipingBuffer().use { buffer ->
            DataOutputStream(buffer).use {
                it.block()
                if (buffer.size() > 64 * 1024) throw AppFailureException(AppFailure.Limit)
                buffer.toByteArray()
            }
        }
    } catch (_: UTFDataFormatException) {
        throw AppFailureException(AppFailure.Limit)
    }
    private fun <T> decode(bytes: ByteArray, block: DataInputStream.() -> T): T = try {
        require(bytes.size <= 64 * 1024)
        DataInputStream(bytes.inputStream()).use {
            require(it.readInt() == 1)
            val result = it.block()
            require(it.read() == -1)
            result
        }
    } catch (_: Exception) { corrupt() }
}
