package moe.flinty.oamail.connection

import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.SessionStamp
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

class IdentityLifecycle(participants: List<Participant>) {
    private val participants = participants.toList()

    interface Participant {
        suspend fun stop(identity: IdentityKey)
        suspend fun stopAndPurge(identity: IdentityKey)
        suspend fun stopAll()
        suspend fun stopAndPurgeAll()
    }

    suspend fun stop(identity: IdentityKey) = supervisorScope {
        participants.map { participant -> async { runCatching { participant.stop(identity) } } }
            .awaitAll().forEach { it.getOrThrow() }
    }

    suspend fun stopAndPurge(identity: IdentityKey) {
        stop(identity)
        participants.forEach { it.stopAndPurge(identity) }
    }

    suspend fun stopAll() = supervisorScope {
        participants.map { participant -> async { runCatching { participant.stopAll() } } }
            .awaitAll().forEach { it.getOrThrow() }
    }

    suspend fun stopAndPurgeAll() {
        stopAll()
        participants.forEach { it.stopAndPurgeAll() }
    }
}

class SessionNetwork internal constructor(
    private val runtime: SessionRuntime,
    private val records: EncryptedRecords,
    private val applicationScope: CoroutineScope,
    private val createClient: suspend (HttpUrl, () -> String, TlsIdentity?) -> OkHttpClient = { base, token, tls ->
        ApiClientFactory.create(base, token, tls, callTimeoutSeconds = null)
    },
) : IdentityLifecycle.Participant {
    private class Binding(val saved: SavedConnection, val stamp: SessionStamp, val scope: CoroutineScope) {
        var client: OkHttpClient? = null
    }

    private val bindings = mutableListOf<Binding>()

    internal fun installLocked(saved: SavedConnection, stamp: SessionStamp) {
        val job = SupervisorJob(applicationScope.coroutineContext[Job])
        bindings += Binding(saved, stamp, CoroutineScope(applicationScope.coroutineContext + job))
    }

    suspend fun scope(stamp: SessionStamp): CoroutineScope = runtime.barrier(stamp) { binding(stamp).scope }

    suspend fun persistentSessionEpoch(stamp: SessionStamp): Long = runtime.barrier(stamp) {
        val saved = binding(stamp).saved
        derivePersistentSessionEpoch(saved.credentialRecord, saved.certificateRecord)
    }

    suspend fun client(stamp: SessionStamp): OkHttpClient = try {
        withContext(Dispatchers.IO) {
            val binding = runtime.barrier(stamp) { binding(stamp) }
            runtime.barrier(stamp) { binding.client }?.let { return@withContext it }
            val tls = binding.saved.certificateRecord?.let { name ->
                val bytes = records.open(name)
                try { TlsIdentity.decode(bytes) } finally { bytes.fill(0) }
            }
            val created = createClient(normalizeApiBase(binding.saved.identity.apiBase), {
                runtime.requireCurrent(stamp)
                val bytes = records.open(binding.saved.credentialRecord)
                try {
                    runtime.requireCurrent(stamp)
                    bytes.decodeToString(throwOnInvalidSequence = true)
                } finally { bytes.fill(0) }
            }, tls)
            var registered = false
            try {
                currentCoroutineContext().ensureActive()
                runtime.barrier(stamp) {
                    binding.client ?: created.also { binding.client = it; registered = true }
                }
            } finally {
                if (!registered) close(created)
            }
        }
    } catch (_: StaleSessionException) {
        throw StaleSessionException()
    }

    override suspend fun stop(identity: IdentityKey) {
        val stopped = runtime.barrier { bindings.filter { it.saved.identity == identity } }
        stopped.forEach { binding ->
            binding.client?.let(::close)
            binding.scope.cancel()
        }
        stopped.forEach { it.scope.coroutineContext[Job]!!.join() }
        runtime.barrier { bindings.removeAll(stopped.toSet()) }
    }

    override suspend fun stopAndPurge(identity: IdentityKey) = stop(identity)

    override suspend fun stopAll() {
        val stopped = runtime.barrier { bindings.toList() }
        stopped.forEach { binding ->
            binding.client?.let(::close)
            binding.scope.cancel()
        }
        stopped.forEach { it.scope.coroutineContext[Job]!!.join() }
        runtime.barrier { bindings.removeAll(stopped.toSet()) }
    }

    override suspend fun stopAndPurgeAll() = stopAll()

    private fun binding(stamp: SessionStamp): Binding = bindings.singleOrNull { it.stamp == stamp }
        ?: throw StaleSessionException()

    private fun close(client: OkHttpClient) {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}

internal fun derivePersistentSessionEpoch(credentialRecord: String, certificateRecord: String?): Long {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest("$credentialRecord|${certificateRecord.orEmpty()}".toByteArray(Charsets.UTF_8))
    var value = 0L
    for (i in 0 until 8) {
        value = (value shl 8) or (digest[i].toLong() and 0xFFL)
    }
    val positive = value and Long.MAX_VALUE
    return if (positive == 0L) 1L else positive
}
