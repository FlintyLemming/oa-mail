package moe.flinty.oamail.attachment

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import java.io.Closeable
import java.io.InputStream
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.flinty.oamail.cache.CacheFiles
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.CachePin
import moe.flinty.oamail.cache.IdentityStorageHandle
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.connection.IdentityLifecycle
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp

enum class ShareLeaseStatus {
    ACTIVE,
    EXPIRED,
    REVOKED,
}

data class ShareLeaseMetadata(
    val displayName: String,
    val mimeType: String,
    val plaintextBytes: Long,
)

class OpenedLeaseStream internal constructor(
    val stream: InputStream,
    val metadata: ShareLeaseMetadata,
    private val onCloseAction: () -> Unit,
) : Closeable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { stream.close() }
            onCloseAction()
        }
    }

    override fun toString(): String = "OpenedLeaseStream(redacted)"
}

interface ShareLeaseStore {
    suspend fun grant(
        key: MailKey,
        objectId: ObjectId,
        displayName: String = DEFAULT_ATTACHMENT_FILENAME,
        mimeType: String? = null,
        plaintextBytes: Long? = null,
    ): Uri

    suspend fun grant(key: MailKey, cached: CachedAttachment): Uri =
        grant(
            key = key,
            objectId = cached.objectId,
            displayName = cached.filename,
            mimeType = cached.mimeType,
            plaintextBytes = cached.plaintextBytes,
        )

    suspend fun revoke(uri: Uri)
    suspend fun revokeIdentity(identity: IdentityKey)
}

internal interface ShareLeaseBackend {
    suspend fun currentGeneration(stamp: SessionStamp): Long
    suspend fun verifyAttachment(
        stamp: SessionStamp,
        key: MailKey,
        objectId: ObjectId,
        requestedDisplayName: String,
        requestedMimeType: String?,
    ): ShareLeaseMetadata?
    suspend fun pin(key: MailKey): CachePin
    suspend fun openObject(identity: IdentityKey, objectId: ObjectId): InputStream
}

internal class RealShareLeaseBackend(
    private val storageHandleFor: suspend (IdentityKey) -> IdentityStorageHandle,
) : ShareLeaseBackend {
    override suspend fun currentGeneration(stamp: SessionStamp): Long {
        val handle = storageHandleFor(stamp.identity)
        return handle.cacheManager.ticket(stamp, FetchPriority.FOREGROUND).generation
    }

    override suspend fun verifyAttachment(
        stamp: SessionStamp,
        key: MailKey,
        objectId: ObjectId,
        requestedDisplayName: String,
        requestedMimeType: String?,
    ): ShareLeaseMetadata? {
        val handle = storageHandleFor(key.identity)
        val dbSnapshot = handle.cacheManager.readExistingCache(stamp) { db ->
            withContext(Dispatchers.IO) {
                val objRow = db.cacheObjectDao().findById(objectId.value) ?: return@withContext null
                val attRow = db.attachmentDao().findByMailId(key.id)
                    .firstOrNull { it.objectId == objectId.value }
                objRow to attRow
            }
        } ?: return null

        val (objRow, attRow) = dbSnapshot
        val expectedRelativeId = "${CacheFiles.OBJECTS_DIR_NAME}/${objectId.value}"
        if (!objRow.committed ||
            objRow.mailId != key.id ||
            objRow.kind != CacheObjectKind.ATTACHMENT ||
            objRow.relativeId != expectedRelativeId
        ) {
            return null
        }

        val verified = withContext(Dispatchers.IO) {
            try {
                handle.objectStore.verify(objectId, CacheObjectKind.ATTACHMENT)
            } catch (error: AppFailureException) {
                when (error.failure) {
                    AppFailure.KeyUnavailable, AppFailure.Storage -> throw error
                    else -> null
                }
            }
        } ?: return null

        if (verified.plaintextLength != objRow.plaintextLength) {
            return null
        }

        val effectiveName = if (requestedDisplayName != DEFAULT_ATTACHMENT_FILENAME) {
            requestedDisplayName
        } else {
            attRow?.filename ?: requestedDisplayName
        }
        val effectiveMime = requestedMimeType ?: attRow?.mimeType

        return ShareLeaseMetadata(
            displayName = safeDisplayFilename(effectiveName),
            mimeType = normalizedAttachmentMimeType(effectiveMime),
            plaintextBytes = verified.plaintextLength,
        )
    }

    override suspend fun pin(key: MailKey): CachePin =
        storageHandleFor(key.identity).cacheManager.pin(key)

    override suspend fun openObject(identity: IdentityKey, objectId: ObjectId): InputStream =
        storageHandleFor(identity).objectStore.open(objectId)
}

/**
 * In-memory, short-lived (10-minute TTL) lease store for sharing encrypted cached attachments
 * through [AttachmentProvider].
 *
 * Security invariants:
 * - Strictly process-memory only (NEVER persisted across restarts).
 * - High-entropy 256-bit random hex tokens; URI never exposes `ObjectId`, file paths, API keys,
 *   mail IDs, or `IdentityKey`.
 * - Expired leases block all new opens/queries; already-open pipes retain their [CachePin] until
 *   closed unless explicitly revoked or identity-stopped.
 * - Explicit revocation, mail withdrawal, or [IdentityLifecycle] stop/purge immediately cancels
 *   every active pipe writer and releases pins.
 */
class DefaultShareLeaseStore internal constructor(
    val authority: String,
    private val currentStamp: () -> SessionStamp,
    private val backend: ShareLeaseBackend,
    private val clock: Clock = Clock.systemUTC(),
    private val ttl: Duration = DEFAULT_LEASE_TTL,
    private val random: SecureRandom = SecureRandom(),
    private val revokeAndroidUriPermission: ((Uri) -> Unit)? = null,
) : ShareLeaseStore, IdentityLifecycle.Participant {

    constructor(
        context: Context,
        currentStamp: () -> SessionStamp,
        storageHandleFor: suspend (IdentityKey) -> IdentityStorageHandle,
        clock: Clock = Clock.systemUTC(),
        ttl: Duration = DEFAULT_LEASE_TTL,
    ) : this(
        authority = "${context.applicationContext.packageName}$AUTHORITY_SUFFIX",
        currentStamp = currentStamp,
        backend = RealShareLeaseBackend(storageHandleFor),
        clock = clock,
        ttl = ttl,
        random = SecureRandom(),
        revokeAndroidUriPermission = { uri ->
            runCatching {
                context.applicationContext.revokeUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        },
    )

    init {
        require(authority.isNotBlank()) { "ShareLeaseStore authority must not be blank" }
        require(!ttl.isZero && !ttl.isNegative) { "Share lease TTL must be positive" }
    }

    private class ActivePipeHandle(
        val onCancel: () -> Unit,
    )

    private class LeaseRecord(
        val token: String,
        val uriString: String,
        val key: MailKey,
        val objectId: ObjectId,
        val sessionEpoch: Long,
        val cacheGeneration: Long,
        val metadata: ShareLeaseMetadata,
        val expiresAt: Instant,
    ) {
        val lock = Any()
        @Volatile var revoked: Boolean = false
        val activePipes: MutableSet<ActivePipeHandle> =
            Collections.newSetFromMap(ConcurrentHashMap<ActivePipeHandle, Boolean>())
    }

    private val leases = ConcurrentHashMap<String, LeaseRecord>()

    override suspend fun grant(
        key: MailKey,
        objectId: ObjectId,
        displayName: String,
        mimeType: String?,
        plaintextBytes: Long?,
    ): Uri = grantUriString(
        key = key,
        objectId = objectId,
        displayName = displayName,
        mimeType = mimeType,
    ).toUri()

    internal suspend fun grantUriString(
        key: MailKey,
        objectId: ObjectId,
        displayName: String = DEFAULT_ATTACHMENT_FILENAME,
        mimeType: String? = null,
    ): String {
        require(key.id.isNotBlank()) { "MailKey id must not be blank" }
        val stamp = requireMatchingStamp(key.identity)
        val generation = backend.currentGeneration(stamp)
        val verifiedMetadata = backend.verifyAttachment(
            stamp = stamp,
            key = key,
            objectId = objectId,
            requestedDisplayName = displayName,
            requestedMimeType = mimeType,
        ) ?: throw AppFailureException(AppFailure.CorruptContent)

        purgeExpiredIdleLeases()

        val token = generateRandomToken()
        val uriString = "content://$authority/$LEASE_SEGMENT/$token"
        val record = LeaseRecord(
            token = token,
            uriString = uriString,
            key = key,
            objectId = objectId,
            sessionEpoch = stamp.epoch,
            cacheGeneration = generation,
            metadata = verifiedMetadata,
            expiresAt = clock.instant().plus(ttl),
        )
        leases[token] = record
        return uriString
    }

    override suspend fun revoke(uri: Uri) {
        val token = parseToken(uri) ?: return
        revokeByToken(token, androidUri = uri)
    }

    internal fun revokeUriString(uriString: String) {
        val token = parseTokenFromUriString(uriString) ?: return
        revokeByToken(token, androidUri = null)
    }

    suspend fun revokeMail(key: MailKey) {
        val matching = leases.values.filter { it.key == key }
        for (record in matching) {
            revokeRecord(record, androidUri = null)
        }
    }

    override suspend fun revokeIdentity(identity: IdentityKey) {
        val matching = leases.values.filter { it.key.identity == identity }
        for (record in matching) {
            revokeRecord(record, androidUri = null)
        }
    }

    suspend fun revokeAll() {
        val snapshot = leases.values.toList()
        for (record in snapshot) {
            revokeRecord(record, androidUri = null)
        }
    }

    override suspend fun stop(identity: IdentityKey) = revokeIdentity(identity)

    override suspend fun stopAndPurge(identity: IdentityKey) = revokeIdentity(identity)

    override suspend fun stopAll() = revokeAll()

    override suspend fun stopAndPurgeAll() = revokeAll()

    fun parseToken(uri: Uri): String? = parseStrictLeaseUriComponents(
        scheme = uri.scheme,
        encodedAuthority = uri.encodedAuthority,
        encodedUserInfo = uri.encodedUserInfo,
        encodedQuery = uri.encodedQuery,
        encodedFragment = uri.encodedFragment,
        encodedPath = uri.encodedPath,
        expectedAuthority = authority,
    )

    internal fun parseTokenFromUriString(rawUri: String): String? {
        if (!rawUri.startsWith("content://")) return null
        val afterScheme = rawUri.substring("content://".length)
        val firstSlash = afterScheme.indexOf('/')
        if (firstSlash <= 0) return null
        val rawAuthority = afterScheme.substring(0, firstSlash)
        val pathAndRest = afterScheme.substring(firstSlash)
        val queryIdx = pathAndRest.indexOf('?')
        val fragIdx = pathAndRest.indexOf('#')
        val pathEnd = listOf(queryIdx, fragIdx).filter { it >= 0 }.minOrNull() ?: pathAndRest.length
        val encodedPath = pathAndRest.substring(0, pathEnd)
        val encodedQuery = if (queryIdx >= 0) {
            val end = if (fragIdx > queryIdx) fragIdx else pathAndRest.length
            pathAndRest.substring(queryIdx + 1, end)
        } else {
            null
        }
        val encodedFragment = if (fragIdx >= 0) pathAndRest.substring(fragIdx + 1) else null
        val encodedUserInfo = if ('@' in rawAuthority) rawAuthority.substringBefore('@') else null
        return parseStrictLeaseUriComponents(
            scheme = "content",
            encodedAuthority = rawAuthority,
            encodedUserInfo = encodedUserInfo,
            encodedQuery = encodedQuery,
            encodedFragment = encodedFragment,
            encodedPath = encodedPath,
            expectedAuthority = authority,
        )
    }

    internal suspend fun queryActiveLease(token: String): ShareLeaseMetadata? {
        val record = leases[token] ?: return null
        val stamp = currentActiveStampOrNull() ?: return null
        if (!isRecordActiveForStamp(record, stamp)) return null
        return record.metadata
    }

    internal suspend fun openActiveLease(
        token: String,
        onCancelPipe: () -> Unit,
    ): OpenedLeaseStream? {
        val record = leases[token] ?: return null
        val stamp = currentActiveStampOrNull() ?: return null
        if (!isRecordActiveForStamp(record, stamp)) return null

        val pin = backend.pin(record.key)
        val pipeHandle = ActivePipeHandle(onCancel = onCancelPipe)
        var registered = false
        return try {
            // Re-verify attachment exists & matches committed cache state under active pin.
            val verified = backend.verifyAttachment(
                stamp = stamp,
                key = record.key,
                objectId = record.objectId,
                requestedDisplayName = record.metadata.displayName,
                requestedMimeType = record.metadata.mimeType,
            ) ?: run {
                pin.close()
                return null
            }

            registered = synchronized(record.lock) {
                if (record.revoked || !clock.instant().isBefore(record.expiresAt)) {
                    false
                } else {
                    record.activePipes.add(pipeHandle)
                    true
                }
            }
            if (!registered) {
                pin.close()
                return null
            }

            val stream = backend.openObject(record.key.identity, record.objectId)
            val stillOpen = synchronized(record.lock) { !record.revoked }
            if (!stillOpen) {
                runCatching { stream.close() }
                synchronized(record.lock) { record.activePipes.remove(pipeHandle) }
                pin.close()
                return null
            }

            OpenedLeaseStream(
                stream = stream,
                metadata = verified,
                onCloseAction = {
                    val shouldEvict = synchronized(record.lock) {
                        record.activePipes.remove(pipeHandle)
                        record.activePipes.isEmpty() && (record.revoked || !clock.instant().isBefore(record.expiresAt))
                    }
                    if (shouldEvict) {
                        leases.remove(record.token, record)
                    }
                    pin.close()
                },
            )
        } catch (error: Throwable) {
            if (registered) {
                synchronized(record.lock) { record.activePipes.remove(pipeHandle) }
            }
            pin.close()
            throw error
        }
    }

    private suspend fun isRecordActiveForStamp(record: LeaseRecord, stamp: SessionStamp): Boolean {
        if (record.revoked) return false
        if (!clock.instant().isBefore(record.expiresAt)) {
            if (record.activePipes.isEmpty()) {
                leases.remove(record.token, record)
            }
            return false
        }
        if (stamp.identity != record.key.identity || stamp.epoch != record.sessionEpoch) {
            return false
        }
        val currentGen = runCatching { backend.currentGeneration(stamp) }.getOrNull() ?: return false
        return currentGen == record.cacheGeneration
    }

    private fun revokeByToken(token: String, androidUri: Uri?) {
        val record = leases.remove(token) ?: return
        revokeRecord(record, androidUri)
    }

    private fun revokeRecord(record: LeaseRecord, androidUri: Uri?) {
        leases.remove(record.token, record)
        val pipesToCancel: List<ActivePipeHandle>
        synchronized(record.lock) {
            record.revoked = true
            pipesToCancel = record.activePipes.toList()
        }
        pipesToCancel.forEach { pipe -> runCatching { pipe.onCancel() } }
        revokeAndroidUriPermission?.let { revoker ->
            val targetUri = androidUri ?: runCatching { record.uriString.toUri() }.getOrNull()
            if (targetUri != null) {
                runCatching { revoker(targetUri) }
            }
        }
    }

    private fun purgeExpiredIdleLeases() {
        val now = clock.instant()
        for ((token, record) in leases.entries) {
            if (!now.isBefore(record.expiresAt) && record.activePipes.isEmpty()) {
                leases.remove(token, record)
            }
        }
    }

    private fun currentActiveStampOrNull(): SessionStamp? =
        runCatching { currentStamp() }.getOrNull()

    private fun requireMatchingStamp(expectedIdentity: IdentityKey): SessionStamp {
        val stamp = currentStamp()
        if (stamp.identity != expectedIdentity) {
            throw StaleSessionException()
        }
        return stamp
    }

    private fun generateRandomToken(): String {
        val bytes = ByteArray(TOKEN_RANDOM_BYTES)
        random.nextBytes(bytes)
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val unsigned = bytes[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[unsigned ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[unsigned and 0x0F]
        }
        return String(chars)
    }

    override fun toString(): String = "DefaultShareLeaseStore(redacted)"

    companion object {
        const val AUTHORITY_SUFFIX: String = ".attachments"
        const val LEASE_SEGMENT: String = "lease"
        val DEFAULT_LEASE_TTL: Duration = Duration.ofMinutes(10)

        private const val TOKEN_RANDOM_BYTES = 32
        private val TOKEN_REGEX = Regex("^[0-9a-f]{64}$")
        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
        )

        internal fun parseStrictLeaseUriComponents(
            scheme: String?,
            encodedAuthority: String?,
            encodedUserInfo: String?,
            encodedQuery: String?,
            encodedFragment: String?,
            encodedPath: String?,
            expectedAuthority: String,
        ): String? {
            if (scheme != "content") return null
            if (encodedAuthority != expectedAuthority) return null
            if (encodedUserInfo != null || encodedQuery != null || encodedFragment != null) return null
            val path = encodedPath ?: return null
            val expectedPrefix = "/$LEASE_SEGMENT/"
            if (!path.startsWith(expectedPrefix)) return null
            val token = path.substring(expectedPrefix.length)
            return if (TOKEN_REGEX.matches(token)) token else null
        }
    }
}
