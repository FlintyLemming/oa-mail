package moe.flinty.oamail.state

import androidx.room.withTransaction
import java.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.ReadStatus

data class ReadFacts(
    val sentAt: Instant?,
    val archivedAt: Instant?,
)

fun resolveReadStatus(
    facts: ReadFacts,
    baseline: Instant,
    overrideRead: Boolean?,
): ReadStatus {
    if (overrideRead != null) return if (overrideRead) ReadStatus.READ else ReadStatus.UNREAD
    if (facts.sentAt != null && !facts.sentAt.isAfter(baseline)) return ReadStatus.READ
    if (facts.archivedAt != null && !facts.archivedAt.isAfter(baseline)) return ReadStatus.READ
    return if (facts.sentAt != null && facts.archivedAt != null) ReadStatus.UNREAD
    else ReadStatus.UNKNOWN
}

fun resolveReadStatus(
    facts: ReadFacts,
    baseline: Instant,
    hasOverride: Boolean,
): ReadStatus = resolveReadStatus(
    facts = facts,
    baseline = baseline,
    overrideRead = if (hasOverride) true else null,
)

data class UndoReadToken(
    val key: MailKey,
    val appliedVersion: Long,
    val previous: ReadRecordEntity?,
    val targetStatus: ReadStatus = ReadStatus.READ,
)

data class BatchUndoReadToken(
    val entries: List<UndoReadToken>,
    val targetStatus: ReadStatus,
) {
    val count: Int
        get() = entries.size
}

interface ReadStateStore {
    suspend fun markSwipe(key: MailKey, facts: ReadFacts): UndoReadToken?
    suspend fun toggleSwipe(key: MailKey, facts: ReadFacts): UndoReadToken? = markSwipe(key, facts)
    suspend fun markOpened(key: MailKey)
    suspend fun undo(token: UndoReadToken): Boolean
    fun observe(key: MailKey, facts: ReadFacts): Flow<ReadStatus>

    suspend fun setReadBatch(
        items: List<Pair<MailKey, ReadFacts>>,
        read: Boolean,
    ): BatchUndoReadToken? = null

    suspend fun undoBatch(token: BatchUndoReadToken): Int = 0

    fun observeOverrides(): Flow<Map<String, Boolean>> = flowOf(emptyMap())

    fun resolveStatus(facts: ReadFacts, overrideRead: Boolean?): ReadStatus =
        if (overrideRead != null) {
            if (overrideRead) ReadStatus.READ else ReadStatus.UNREAD
        } else {
            ReadStatus.UNKNOWN
        }

    suspend fun deleteByMailIds(mailIds: Collection<String>) = Unit
}

class DefaultReadStateStore(
    private val identity: IdentityKey,
    private val baseline: Instant,
    private val database: UserStateDatabase,
) : ReadStateStore {
    private val readRecordDao = database.readRecordDao()
    private val operationCounterDao = database.operationCounterDao()

    override suspend fun markSwipe(key: MailKey, facts: ReadFacts): UndoReadToken? {
        requireScoped(key)
        return database.withTransaction {
            val existing = readRecordDao.findByMailId(key.id)
            val status = resolveReadStatus(facts, baseline, overrideRead = existing?.read)
            if (status != ReadStatus.UNREAD) {
                return@withTransaction null
            }
            val nextVersion = nextVersionLocked()
            readRecordDao.upsert(ReadRecordEntity(mailId = key.id, version = nextVersion, read = true))
            UndoReadToken(
                key = key,
                appliedVersion = nextVersion,
                previous = existing,
                targetStatus = ReadStatus.READ,
            )
        }
    }

    override suspend fun toggleSwipe(key: MailKey, facts: ReadFacts): UndoReadToken? {
        requireScoped(key)
        return database.withTransaction {
            val existing = readRecordDao.findByMailId(key.id)
            val status = resolveReadStatus(facts, baseline, overrideRead = existing?.read)
            val targetRead = status == ReadStatus.UNREAD
            val targetStatus = if (targetRead) ReadStatus.READ else ReadStatus.UNREAD
            val nextVersion = nextVersionLocked()
            readRecordDao.upsert(ReadRecordEntity(mailId = key.id, version = nextVersion, read = targetRead))
            UndoReadToken(
                key = key,
                appliedVersion = nextVersion,
                previous = existing,
                targetStatus = targetStatus,
            )
        }
    }

    override suspend fun markOpened(key: MailKey) {
        requireScoped(key)
        database.withTransaction {
            val nextVersion = nextVersionLocked()
            readRecordDao.upsert(ReadRecordEntity(mailId = key.id, version = nextVersion, read = true))
        }
    }

    override suspend fun undo(token: UndoReadToken): Boolean {
        requireScoped(token.key)
        val previous = token.previous
        if (previous != null) {
            require(previous.mailId == token.key.id) { "UndoReadToken previous record mismatch" }
        }
        return database.withTransaction {
            val current = readRecordDao.findByMailId(token.key.id) ?: return@withTransaction false
            if (current.version != token.appliedVersion) {
                return@withTransaction false
            }
            if (previous == null) {
                readRecordDao.deleteIfVersion(token.key.id, token.appliedVersion) == 1
            } else {
                readRecordDao.updateIfVersion(
                    mailId = token.key.id,
                    expectedVersion = token.appliedVersion,
                    restoredVersion = previous.version,
                    restoredRead = previous.read,
                ) == 1
            }
        }
    }

    override fun observe(key: MailKey, facts: ReadFacts): Flow<ReadStatus> {
        requireScoped(key)
        return readRecordDao.observeByMailId(key.id)
            .map { record -> resolveReadStatus(facts, baseline, overrideRead = record?.read) }
            .distinctUntilChanged()
    }

    override suspend fun setReadBatch(
        items: List<Pair<MailKey, ReadFacts>>,
        read: Boolean,
    ): BatchUndoReadToken? {
        items.forEach { (key, _) -> requireScoped(key) }
        if (items.isEmpty()) return null
        val deduped = LinkedHashMap<String, Pair<MailKey, ReadFacts>>(items.size)
        for (entry in items) {
            deduped.putIfAbsent(entry.first.id, entry)
        }
        val targetStatus = if (read) ReadStatus.READ else ReadStatus.UNREAD
        return database.withTransaction {
            val existingById = HashMap<String, ReadRecordEntity>(deduped.size)
            for (chunk in deduped.keys.chunked(SQLITE_BIND_CHUNK_SIZE)) {
                readRecordDao.findByMailIds(chunk).forEach { entity ->
                    existingById[entity.mailId] = entity
                }
            }
            val toUpdate = ArrayList<Pair<MailKey, ReadRecordEntity?>>()
            for ((mailId, entry) in deduped) {
                val (key, facts) = entry
                val existing = existingById[mailId]
                val currentStatus = resolveReadStatus(facts, baseline, overrideRead = existing?.read)
                if (currentStatus != targetStatus) {
                    toUpdate += key to existing
                }
            }
            if (toUpdate.isEmpty()) {
                return@withTransaction null
            }
            val appliedVersion = nextVersionLocked()
            val updatedEntities = toUpdate.map { (key, _) ->
                ReadRecordEntity(mailId = key.id, version = appliedVersion, read = read)
            }
            for (chunk in updatedEntities.chunked(SQLITE_BIND_CHUNK_SIZE)) {
                readRecordDao.upsertAll(chunk)
            }
            BatchUndoReadToken(
                entries = toUpdate.map { (key, previous) ->
                    UndoReadToken(
                        key = key,
                        appliedVersion = appliedVersion,
                        previous = previous,
                        targetStatus = targetStatus,
                    )
                },
                targetStatus = targetStatus,
            )
        }
    }

    override suspend fun undoBatch(token: BatchUndoReadToken): Int {
        for (entry in token.entries) {
            requireScoped(entry.key)
            val previous = entry.previous
            if (previous != null) {
                require(previous.mailId == entry.key.id) { "UndoReadToken previous record mismatch" }
            }
        }
        if (token.entries.isEmpty()) return 0
        return database.withTransaction {
            var restored = 0
            for (entry in token.entries) {
                val previous = entry.previous
                val changed = if (previous == null) {
                    readRecordDao.deleteIfVersion(entry.key.id, entry.appliedVersion)
                } else {
                    readRecordDao.updateIfVersion(
                        mailId = entry.key.id,
                        expectedVersion = entry.appliedVersion,
                        restoredVersion = previous.version,
                        restoredRead = previous.read,
                    )
                }
                if (changed == 1) {
                    restored++
                }
            }
            restored
        }
    }

    override fun observeOverrides(): Flow<Map<String, Boolean>> =
        readRecordDao.observeAll()
            .map { rows -> rows.associate { it.mailId to it.read } }
            .distinctUntilChanged()

    override fun resolveStatus(facts: ReadFacts, overrideRead: Boolean?): ReadStatus =
        resolveReadStatus(facts, baseline, overrideRead)

    override suspend fun deleteByMailIds(mailIds: Collection<String>) {
        val distinct = mailIds.asSequence().filter { it.isNotEmpty() }.distinct().toList()
        if (distinct.isEmpty()) return
        database.withTransaction {
            for (chunk in distinct.chunked(SQLITE_BIND_CHUNK_SIZE)) {
                readRecordDao.deleteByMailIds(chunk)
            }
        }
    }

    private suspend fun nextVersionLocked(): Long {
        val current = operationCounterDao.getCurrent() ?: 0L
        val next = Math.incrementExact(current)
        operationCounterDao.upsert(OperationCounterEntity(id = 1, value = next))
        return next
    }

    private fun requireScoped(key: MailKey) {
        require(key.identity == identity) { "MailKey belongs to a different identity" }
        require(key.id.isNotEmpty()) { "MailKey id must not be empty" }
    }

    override fun toString(): String = "DefaultReadStateStore(redacted)"

    private companion object {
        const val SQLITE_BIND_CHUNK_SIZE = 500
    }
}
