package moe.flinty.oamail.ui

import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import moe.flinty.oamail.attachment.AttachmentExporter
import moe.flinty.oamail.attachment.AttachmentRepository
import moe.flinty.oamail.attachment.CachedAttachment
import moe.flinty.oamail.attachment.SaveResult
import moe.flinty.oamail.attachment.ShareLeaseStore
import moe.flinty.oamail.cache.CacheMaintenance
import moe.flinty.oamail.cache.CachePin
import moe.flinty.oamail.cache.CacheUsage
import moe.flinty.oamail.cache.ClearAttachmentsResult
import moe.flinty.oamail.cache.LimitChangePreview
import moe.flinty.oamail.cache.LimitChangeResult
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.connection.Capability
import moe.flinty.oamail.connection.CertificateOption
import moe.flinty.oamail.connection.CertificateSummary
import moe.flinty.oamail.connection.ConfirmationRequiredException
import moe.flinty.oamail.connection.ConnectionCapabilities
import moe.flinty.oamail.connection.ConnectionRepository
import moe.flinty.oamail.connection.DraftHandle
import moe.flinty.oamail.connection.DraftSummary
import moe.flinty.oamail.connection.SavedConnection
import moe.flinty.oamail.connection.VerifiedConnection
import moe.flinty.oamail.connection.normalizeApiBase
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.BatchDeleteResult
import moe.flinty.oamail.mail.FetchedMime
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.MailDeleteFailureReason
import moe.flinty.oamail.mail.MailRepository
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.MailWindow
import moe.flinty.oamail.mail.MetadataCompleteness
import moe.flinty.oamail.mail.RemotePullProgress
import moe.flinty.oamail.mail.RemotePullResult
import moe.flinty.oamail.mail.RemotePullStatus
import moe.flinty.oamail.mail.SearchPage
import moe.flinty.oamail.mail.SearchQuery
import moe.flinty.oamail.mail.SearchRepository
import moe.flinty.oamail.mail.SearchResult
import moe.flinty.oamail.mail.SearchScope
import moe.flinty.oamail.mail.SourceSummary
import moe.flinty.oamail.prefetch.NetworkEligibilityProvider
import moe.flinty.oamail.prefetch.NetworkSnapshot
import moe.flinty.oamail.prefetch.PrefetchResult
import moe.flinty.oamail.prefetch.PauseReason
import moe.flinty.oamail.prefetch.PrefetchScheduler
import moe.flinty.oamail.prefetch.PrefetchStatusSnapshot
import moe.flinty.oamail.prefetch.TriggerReason
import moe.flinty.oamail.reader.AttachmentRef
import moe.flinty.oamail.reader.BodyHandle
import moe.flinty.oamail.reader.BodyRepository
import moe.flinty.oamail.reader.ExternalImagePolicy
import moe.flinty.oamail.reader.MailHeaders
import moe.flinty.oamail.reader.Mailbox
import moe.flinty.oamail.reader.ReadingCacheBackend
import moe.flinty.oamail.reader.ReadingSession
import moe.flinty.oamail.state.Appearance
import moe.flinty.oamail.state.BatchUndoReadToken
import moe.flinty.oamail.state.ImagePermissionStore
import moe.flinty.oamail.state.PrefetchPolicy
import moe.flinty.oamail.state.ReadFacts
import moe.flinty.oamail.state.ReadRecordEntity
import moe.flinty.oamail.state.ReadStateStore
import moe.flinty.oamail.state.SettingsRepository
import moe.flinty.oamail.state.SettingsSnapshot
import moe.flinty.oamail.state.UndoReadToken
import moe.flinty.oamail.state.normalizeSenderAddress
import moe.flinty.oamail.state.resolveReadStatus
import moe.flinty.oamail.state.validatePolicy
import okhttp3.HttpUrl.Companion.toHttpUrl

// Fictional data only: reserved example domains, no real tokens, certificates or mail.
val TEST_IDENTITY = IdentityKey("https://archive.example/api/v1/", "user-1")
val OTHER_IDENTITY = IdentityKey("https://other.example/api/v1/", "user-2")
val TEST_BASELINE: Instant = Instant.parse("2026-01-01T00:00:00Z")
private val AFTER_BASELINE: Instant = Instant.parse("2026-06-01T08:00:00Z")
private val BEFORE_BASELINE: Instant = Instant.parse("2025-06-01T08:00:00Z")
const val TEST_SOURCE_ID = "11111111-2222-3333-4444-555555555555"

fun testMail(
    id: String,
    sender: String = "Alice",
    subject: String = "Subject $id",
    unread: Boolean = true,
    attachments: AttachmentPresence = AttachmentPresence.NO,
    archivedAt: Instant? = if (unread) AFTER_BASELINE else BEFORE_BASELINE,
    identity: IdentityKey = TEST_IDENTITY,
) = MailSummary(
    key = MailKey(identity, id),
    sourceId = TEST_SOURCE_ID,
    subject = subject,
    senderAddress = "${sender.lowercase()}@mail.example",
    senderName = sender,
    recipients = listOf("me@mail.example"),
    sentAt = if (unread) AFTER_BASELINE else BEFORE_BASELINE,
    archivedAt = archivedAt,
    sizeBytes = 1_024,
    storagePath = null,
    attachments = attachments,
    completeness = MetadataCompleteness.LIST,
)

fun savedConnection(identity: IdentityKey = TEST_IDENTITY) = SavedConnection(
    identity = identity,
    baseline = TEST_BASELINE,
    deviceClockFallback = false,
    credentialRecord = "conn_credential_00000000000000000000000000000000",
    certificateRecord = null,
)

class FakeConnectionRepository(var saved: SavedConnection?) : ConnectionRepository {
    var nextIdentity: IdentityKey = TEST_IDENTITY
    var capabilities = ConnectionCapabilities(Capability.AVAILABLE, Capability.AVAILABLE, Capability.AVAILABLE)
    var testFailure: AppFailure? = null
    var restoreFailure: AppFailure? = null
    val committedWithConfirmation = mutableListOf<Boolean>()
    var removeCalls = 0
    var resetCalls = 0
    var testCalls = 0
    val draftBases = mutableListOf<String>()
    private var revision = 0L
    private val drafts = mutableMapOf<String, DraftSummary>()
    private var lastVerified: VerifiedConnection? = null

    private fun summary(id: String, base: String, hasToken: Boolean) =
        DraftSummary(DraftHandle(id), revision++, normalizeApiBase(base).toString(), hasToken, null).also {
            drafts[id] = it
            draftBases += it.apiBase
        }

    override suspend fun createDraft(apiBase: String, token: String) = summary("d${drafts.size}", apiBase, token.isNotEmpty())
    override suspend fun createDraftFromSaved(apiBase: String?, token: String?, keepCertificate: Boolean) =
        summary("d${drafts.size}", apiBase ?: saved!!.identity.apiBase, true)
    override suspend fun updateDraft(draftId: String, apiBase: String, token: String) = summary(draftId, apiBase, true)
    override suspend fun draft(draftId: String) = drafts.getValue(draftId)
    override suspend fun savedCertificateSummary(): CertificateSummary? = null
    override suspend fun discardDraft(draftId: String) {
        drafts.remove(draftId)
    }
    override suspend fun inspectPkcs12(draftId: String, input: InputStream, password: CharArray): List<CertificateOption> =
        error("not used")
    override suspend fun importPkcs12(draftId: String, input: InputStream, password: CharArray, alias: String): DraftSummary =
        error("not used")
    override suspend fun clearCertificate(draftId: String) = drafts.getValue(draftId)

    override suspend fun test(draftId: String): VerifiedConnection {
        testCalls++
        testFailure?.let { throw AppFailureException(it) }
        val draft = drafts.getValue(draftId)
        return VerifiedConnection(
            draftId = draftId,
            revision = draft.revision,
            identity = nextIdentity,
            capabilities = capabilities,
            baselineCandidate = TEST_BASELINE,
            deviceClockFallback = false,
            searchFailure = if (capabilities.search == Capability.DENIED) AppFailure.CapabilityDenied else null,
        ).also { lastVerified = it }
    }

    override suspend fun commit(verified: VerifiedConnection, confirmIdentityChange: Boolean): SavedConnection {
        val old = saved
        if (old != null && old.identity != verified.identity && !confirmIdentityChange) throw ConfirmationRequiredException()
        committedWithConfirmation += confirmIdentityChange
        return savedConnection(verified.identity).also { saved = it }
    }

    override suspend fun remove(confirm: Boolean) {
        if (!confirm) throw ConfirmationRequiredException()
        removeCalls++
        saved = null
    }

    override suspend fun resetAfterKeyUnavailable(confirm: Boolean) {
        if (!confirm) throw ConfirmationRequiredException()
        resetCalls++
        restoreFailure = null
        saved = null
    }

    override suspend fun restore(): SavedConnection? {
        restoreFailure?.let { throw AppFailureException(it) }
        return saved
    }
}

class FakeMailRepository(
    var items: List<MailSummary> = emptyList(),
    var cachedItems: List<MailSummary> = emptyList(),
) : MailRepository {
    var allCachedItems: List<MailSummary>? = null
    var lastSyncedAtMillisValue: Long? = null
    var refreshFailure: AppFailure? = null
    var refreshGate: CompletableDeferred<Unit>? = null
    var deleteGate: CompletableDeferred<Unit>? = null
    var pullNewEmailsGate: CompletableDeferred<Unit>? = null
    var pullNewEmailsHandler: (suspend (ListQuery, suspend (RemotePullProgress) -> Unit) -> RemotePullResult)? = null
    var defaultDeleteFailure: MailDeleteFailureReason? = null
    var deleteFailuresById: Map<String, MailDeleteFailureReason> = emptyMap()
    val deleteCalls = mutableListOf<List<String>>()
    var failedSources: Set<String> = emptySet()
    val refreshCalls = AtomicInteger()
    val retryFailedCalls = AtomicInteger()
    val pullNewEmailsCalls = AtomicInteger()
    val loadNextCalls = AtomicInteger()
    val readAllCachedCalls = AtomicInteger()
    val queries = mutableListOf<ListQuery>()
    private val sessions = mutableMapOf<ListQuery, MutableStateFlow<MailWindow>>()
    private var active = ListQuery()

    override fun list(query: ListQuery): Flow<MailWindow> {
        active = query
        queries += query
        return sessions.getOrPut(query) { MutableStateFlow(MailWindow(emptyList(), emptySet(), false, true)) }
    }

    override suspend fun loadNext() {
        loadNextCalls.incrementAndGet()
    }

    override suspend fun refresh() {
        refreshCalls.incrementAndGet()
        refreshGate?.await()
        val query = active
        if (!query.cachedOnly) refreshFailure?.let { throw AppFailureException(it) }
        val source = if (query.cachedOnly) cachedItems else items
        sessions.getValue(query).value = MailWindow(source, if (query.cachedOnly) emptySet() else failedSources, true, true)
    }

    override suspend fun retryFailed() {
        retryFailedCalls.incrementAndGet()
        val query = active
        if (!query.cachedOnly) refreshFailure?.let { throw AppFailureException(it) }
        val source = if (query.cachedOnly) cachedItems else items
        sessions.getOrPut(query) { MutableStateFlow(MailWindow(emptyList(), emptySet(), false, true)) }.value =
            MailWindow(source, if (query.cachedOnly) emptySet() else failedSources, true, true)
    }

    override suspend fun readAllCachedPage(query: ListQuery, limit: Int, offset: Int): MailWindow {
        readAllCachedCalls.incrementAndGet()
        val filtered = (allCachedItems ?: cachedItems).filter { mail ->
            (query.sourceIds.isEmpty() || mail.sourceId in query.sourceIds) &&
                (query.mailbox.isNullOrBlank() ||
                    mail.recipients.any { it.equals(query.mailbox, ignoreCase = true) } ||
                    mail.senderAddress.equals(query.mailbox, ignoreCase = true))
        }
        val slice = filtered.drop(offset).take(limit)
        return MailWindow(
            items = slice,
            failedSources = emptySet(),
            endReached = offset + slice.size >= filtered.size,
            orderingComplete = true,
        )
    }

    override suspend fun lastSyncedAtMillis(): Long? = lastSyncedAtMillisValue

    override suspend fun deleteMails(mailIds: List<String>): BatchDeleteResult {
        val unique = mailIds.distinct()
        deleteCalls += unique
        deleteGate?.await()
        val deleted = LinkedHashSet<String>()
        val failed = LinkedHashMap<String, MailDeleteFailureReason>()
        for (id in unique) {
            val reason = deleteFailuresById[id] ?: defaultDeleteFailure
            if (reason != null) {
                failed[id] = reason
            } else {
                deleted += id
            }
        }
        if (deleted.isNotEmpty()) {
            items = items.filterNot { it.key.id in deleted }
            cachedItems = cachedItems.filterNot { it.key.id in deleted }
            allCachedItems = allCachedItems?.filterNot { it.key.id in deleted }
            sessions.forEach { (query, flow) ->
                val current = flow.value
                flow.value = current.copy(items = current.items.filterNot { it.key.id in deleted })
            }
        }
        return BatchDeleteResult(deletedIds = deleted, failedById = failed)
    }

    override suspend fun pullNewEmails(
        query: ListQuery,
        onProgress: suspend (RemotePullProgress) -> Unit,
    ): RemotePullResult {
        pullNewEmailsCalls.incrementAndGet()
        val handler = pullNewEmailsHandler
        if (handler != null) {
            return handler(query, onProgress)
        }
        pullNewEmailsGate?.await()
        sessions.getOrPut(query) { MutableStateFlow(MailWindow(emptyList(), emptySet(), false, true)) }.value =
            MailWindow(items, failedSources, true, true)
        return RemotePullResult(
            status = RemotePullStatus.COMPLETED,
            triggeredCount = 1,
            completedCount = 1,
            localRefreshSucceeded = true,
            localPartialSources = failedSources.size,
        )
    }

    override suspend fun fetchMime(key: MailKey, priority: FetchPriority): FetchedMime = throw AppFailureException(AppFailure.Network)
}

class FakeNetworkEligibilityProvider(
    initial: NetworkSnapshot = NetworkSnapshot(
        connected = true,
        validated = true,
        wifi = true,
        metered = false,
    ),
) : NetworkEligibilityProvider {
    val state = MutableStateFlow(initial)
    override fun currentSnapshot(): NetworkSnapshot = state.value
    override fun observe(): Flow<NetworkSnapshot> = state
}

/** Records every search request; never talks to a server. */
class SearchRecorder : SearchRepository {
    var searchCalls = 0
    var facetCalls = 0
    val queries = mutableListOf<Pair<SearchQuery, SearchScope>>()
    var onlineItems: List<MailSummary> = emptyList()
    var localItems: List<MailSummary> = emptyList()
    var onlineFailure: AppFailure? = null

    override suspend fun search(query: SearchQuery, scope: SearchScope): SearchResult {
        searchCalls++
        queries += query to scope
        if (scope == SearchScope.ONLINE) onlineFailure?.let { throw AppFailureException(it) }
        val items = if (scope == SearchScope.ONLINE) onlineItems else localItems
        return SearchResult(SearchPage(items, items.size.toLong(), query.page, query.limit), scope)
    }

    override suspend fun facets(field: String, query: String): List<String> {
        facetCalls++
        return emptyList()
    }
}

class FakeReadStateStore(private val baseline: Instant = TEST_BASELINE) : ReadStateStore {
    private val records = MutableStateFlow<Map<String, ReadRecordEntity>>(emptyMap())
    private var counter = 0L
    var markOpenedCalls = 0
    var markSwipeCalls = 0
    var toggleSwipeCalls = 0

    override suspend fun markSwipe(key: MailKey, facts: ReadFacts): UndoReadToken? {
        markSwipeCalls++
        val existing = records.value[key.id]
        if (resolveReadStatus(facts, baseline, existing?.read) != ReadStatus.UNREAD) return null
        val version = ++counter
        records.update { it + (key.id to ReadRecordEntity(key.id, version, read = true)) }
        return UndoReadToken(key, version, existing, ReadStatus.READ)
    }

    override suspend fun toggleSwipe(key: MailKey, facts: ReadFacts): UndoReadToken? {
        toggleSwipeCalls++
        val existing = records.value[key.id]
        val current = resolveReadStatus(facts, baseline, existing?.read)
        val targetRead = current == ReadStatus.UNREAD
        val targetStatus = if (targetRead) ReadStatus.READ else ReadStatus.UNREAD
        val version = ++counter
        records.update { it + (key.id to ReadRecordEntity(key.id, version, read = targetRead)) }
        return UndoReadToken(key, version, existing, targetStatus)
    }

    override suspend fun markOpened(key: MailKey) {
        markOpenedCalls++
        val version = ++counter
        records.update { it + (key.id to ReadRecordEntity(key.id, version, read = true)) }
    }

    override suspend fun undo(token: UndoReadToken): Boolean {
        val current = records.value[token.key.id] ?: return false
        if (current.version != token.appliedVersion) return false
        records.update { map ->
            val previous = token.previous
            if (previous == null) map - token.key.id else map + (token.key.id to previous)
        }
        return true
    }

    override fun observe(key: MailKey, facts: ReadFacts): Flow<ReadStatus> =
        records.map { resolveReadStatus(facts, baseline, it[key.id]?.read) }

    override suspend fun setReadBatch(
        items: List<Pair<MailKey, ReadFacts>>,
        read: Boolean,
    ): BatchUndoReadToken? {
        val deduped = LinkedHashMap<String, Pair<MailKey, ReadFacts>>()
        items.forEach { (key, facts) -> deduped.putIfAbsent(key.id, key to facts) }
        val targetStatus = if (read) ReadStatus.READ else ReadStatus.UNREAD
        val current = records.value
        val pending = deduped.values.filter { (key, facts) ->
            resolveReadStatus(facts, baseline, current[key.id]?.read) != targetStatus
        }
        if (pending.isEmpty()) return null
        val version = ++counter
        val entries = ArrayList<UndoReadToken>(pending.size)
        val updates = HashMap<String, ReadRecordEntity>(pending.size)
        for ((key, _) in pending) {
            val previous = current[key.id]
            updates[key.id] = ReadRecordEntity(key.id, version, read = read)
            entries += UndoReadToken(key, version, previous, targetStatus)
        }
        records.update { it + updates }
        return BatchUndoReadToken(entries, targetStatus)
    }

    override suspend fun undoBatch(token: BatchUndoReadToken): Int {
        var restored = 0
        records.update { map ->
            val mutable = map.toMutableMap()
            for (entry in token.entries) {
                val existing = mutable[entry.key.id] ?: continue
                if (existing.version != entry.appliedVersion) continue
                val previous = entry.previous
                if (previous == null) mutable.remove(entry.key.id) else mutable[entry.key.id] = previous
                restored++
            }
            mutable
        }
        return restored
    }

    override fun observeOverrides(): Flow<Map<String, Boolean>> =
        records.map { map -> map.mapValues { it.value.read } }

    override fun resolveStatus(facts: ReadFacts, overrideRead: Boolean?): ReadStatus =
        resolveReadStatus(facts, baseline, overrideRead)

    override suspend fun deleteByMailIds(mailIds: Collection<String>) {
        if (mailIds.isEmpty()) return
        records.update { it - mailIds.toSet() }
    }

    fun isRecorded(id: String) = records.value[id]?.read == true

    fun recordFor(id: String): ReadRecordEntity? = records.value[id]
}

class FakeImagePermissionStore(initial: Set<String> = emptySet()) : ImagePermissionStore {
    private val state = MutableStateFlow(initial)
    override val allowed: StateFlow<Set<String>> = state

    override suspend fun allow(sender: String) {
        state.update { it + normalizeSenderAddress(sender) }
    }

    override suspend fun revoke(sender: String) {
        state.update { it - normalizeSenderAddress(sender) }
    }
}

class FakeSettingsRepository(
    initial: SettingsSnapshot = SettingsSnapshot(PrefetchPolicy(), Appearance(), 512 * MIB, 1),
) : SettingsRepository {
    val state = MutableStateFlow(initial)
    var prefetchUpdates = 0

    override fun observe(): Flow<SettingsSnapshot> = state

    override suspend fun updatePrefetch(policy: PrefetchPolicy) {
        validatePolicy(policy, state.value.cacheLimitBytes)
        prefetchUpdates++
        state.update { it.copy(prefetch = policy, revision = it.revision + 1) }
    }

    override suspend fun updateAppearance(appearance: Appearance) {
        state.update { it.copy(appearance = appearance) }
    }
}

class FakeCacheMaintenance(private val settings: FakeSettingsRepository) : CacheMaintenance {
    var usedBytes: Long = 300 * MIB
    var generation = 1L
    val applyResults = ArrayDeque<LimitChangeResult>()
    val applied = mutableListOf<LimitChangePreview>()
    var clearAttachmentCalls = 0
    var clearMailCalls = 0

    override suspend fun previewLimit(bytes: Long) = LimitChangePreview(
        requestedBytes = bytes,
        reclaimBytes = (usedBytes - bytes).coerceAtLeast(0),
        generation = generation,
    )

    override suspend fun applyLimit(preview: LimitChangePreview, confirmed: Boolean): LimitChangeResult {
        check(confirmed)
        applied += preview
        val result = applyResults.removeFirstOrNull() ?: LimitChangeResult.APPLIED
        if (result == LimitChangeResult.APPLIED) settings.state.update { it.copy(cacheLimitBytes = preview.requestedBytes) }
        return result
    }

    override suspend fun clearAttachments(): ClearAttachmentsResult {
        clearAttachmentCalls++
        return ClearAttachmentsResult(reclaimedBytes = 2 * MIB, embeddedBytesNotReclaimable = MIB)
    }

    override suspend fun clearMailCache() {
        clearMailCalls++
    }
}

class FakePrefetchScheduler : PrefetchScheduler {
    val triggers = mutableListOf<TriggerReason>()
    override suspend fun reconcile(stamp: SessionStamp, settings: SettingsSnapshot) = Unit
    override suspend fun trigger(stamp: SessionStamp, reason: TriggerReason) {
        triggers += reason
    }
    override suspend fun cancel(identity: IdentityKey) = Unit
}

class FakeCachePin(override val key: MailKey) : CachePin {
    override fun close() = Unit
}

/** Configurable body source for the detail screen. */
class FakeBodyRepository : BodyRepository {
    var failure: AppFailure? = AppFailure.Network
    var html: String? = null
    var text: String? = null
    var from: List<Mailbox> = listOf(Mailbox("alice@mail.example", "Alice"))
    var externalImages: Map<String, String> = emptyMap()
    var attachments: List<AttachmentRef> = emptyList()
    var ensureCalls = 0

    override suspend fun ensureBody(key: MailKey, priority: FetchPriority): BodyHandle {
        ensureCalls++
        failure?.let { throw AppFailureException(it) }
        val htmlBytes = html?.toByteArray()
        val textBytes = text?.toByteArray()
        return BodyHandle(
            key = key,
            headers = MailHeaders(
                from = from,
                to = listOf(Mailbox("me@mail.example", null)),
                cc = emptyList(),
                bcc = emptyList(),
                subject = "Quarterly report",
                sentAt = AFTER_BASELINE,
            ),
            manifestId = "manifest-1",
            attachments = attachments,
            hasHtml = htmlBytes != null,
            hasText = textBytes != null,
            externalImages = externalImages.mapValues { it.value.toHttpUrl() },
            cacheGeneration = 1,
            openHtmlStream = htmlBytes?.let { bytes -> { ByteArrayInputStream(bytes) } },
            openTextStream = textBytes?.let { bytes -> { ByteArrayInputStream(bytes) } },
            cidProviders = emptyMap(),
            pin = FakeCachePin(key),
        )
    }
}

class FakeAttachmentRepository : AttachmentRepository {
    var failure: Throwable? = null
    var obtainCalls = 0
    override suspend fun obtain(key: MailKey, ref: AttachmentRef): CachedAttachment {
        obtainCalls++
        throw failure ?: AppFailureException(AppFailure.Network)
    }
}

class FakeAttachmentExporter : AttachmentExporter {
    val saved = mutableListOf<Uri>()
    override suspend fun save(key: MailKey, ref: AttachmentRef, target: Uri): SaveResult {
        saved += target
        return SaveResult.SAVED
    }
    override suspend fun saveEml(key: MailKey, target: Uri): SaveResult {
        saved += target
        return SaveResult.SAVED
    }
}

class FakeShareLeaseStore : ShareLeaseStore {
    override suspend fun grant(key: MailKey, objectId: ObjectId, displayName: String, mimeType: String?, plaintextBytes: Long?): Uri =
        Uri.parse("content://moe.flinty.oamail.test/lease")
    override suspend fun revoke(uri: Uri) = Unit
    override suspend fun revokeIdentity(identity: IdentityKey) = Unit
}

class FakeIdentityServices(
    override val identity: IdentityKey,
    override val settingsRepository: FakeSettingsRepository = FakeSettingsRepository(),
    override val readStateStore: FakeReadStateStore = FakeReadStateStore(),
    override val imagePermissionStore: FakeImagePermissionStore = FakeImagePermissionStore(),
) : IdentityServices {
    override val cacheMaintenance = FakeCacheMaintenance(settingsRepository)
    val prefetchState = MutableStateFlow(
        PrefetchStatusSnapshot(PrefetchResult(completed = 3, skipped = 1, failed = 0, pauseReason = PauseReason.NONE, lastSuccess = null)),
    )
    override val prefetchStatus: Flow<PrefetchStatusSnapshot> = prefetchState
    var sources = listOf(SourceSummary(TEST_SOURCE_ID, "Primary archive"))
    var previews: Map<String, String> = emptyMap()

    override suspend fun cacheUsage() = CacheUsage(
        database = 10 * MIB,
        content = cacheMaintenance.usedBytes - 10 * MIB,
        temporary = 0,
        reserved = 0,
        limit = settingsRepository.state.value.cacheLimitBytes,
    )

    override suspend fun sources(): List<SourceSummary> = sources
    override suspend fun previews(ids: List<String>): Map<String, String> = previews.filterKeys { it in ids }
}

/** In-memory [AppDependencies] for Compose tests; there is no "demo data" path in production. */
class TestAppDependencies(saved: SavedConnection?) : AppDependencies {
    override val connectionRepository = FakeConnectionRepository(saved)
    private val session = MutableStateFlow<SessionStamp?>(null)
    override val currentSession: StateFlow<SessionStamp?> = session
    override val mailRepository = FakeMailRepository()
    override val searchRepository = SearchRecorder()
    override val bodyRepository = FakeBodyRepository()
    override val attachmentRepository = FakeAttachmentRepository()
    override val attachmentExporter = FakeAttachmentExporter()
    override val shareLeaseStore = FakeShareLeaseStore()
    override val prefetchScheduler = FakePrefetchScheduler()
    override val networkEligibilityProvider = FakeNetworkEligibilityProvider()
    val services = mutableMapOf<IdentityKey, FakeIdentityServices>()
    val primary: FakeIdentityServices get() = servicesFor(TEST_IDENTITY)
    override val externalImagePolicy = ExternalImagePolicy(
        allowedSendersFlow = primary.imagePermissionStore.allowed,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )
    var startCalls = 0
    var appStartTriggers = 0
    private var epoch = 0L

    fun servicesFor(identity: IdentityKey) = services.getOrPut(identity) { FakeIdentityServices(identity) }

    override suspend fun startSession(triggerAppStart: Boolean): SessionStamp? {
        startCalls++
        val saved = connectionRepository.restore() ?: return null.also { session.value = null }
        if (triggerAppStart) appStartTriggers++
        return SessionStamp(saved.identity, ++epoch).also { session.value = it }
    }

    override suspend fun identityServices(identity: IdentityKey): IdentityServices = servicesFor(identity)

    override suspend fun openReadingSession(key: MailKey): ReadingSession {
        val handle = bodyRepository.ensureBody(key, FetchPriority.FOREGROUND)
        return ReadingSession(
            bodyHandle = handle,
            readStateStore = servicesFor(key.identity).readStateStore,
            cacheBackend = object : ReadingCacheBackend {
                override suspend fun isReadyForGeneration(stamp: SessionStamp, mailId: String, expectedGeneration: Long) = true
                override suspend fun markCacheOpened(stamp: SessionStamp, mailId: String, expectedGeneration: Long, lastAccessMillis: Long) =
                    Unit
            },
            currentStamp = { session.value ?: SessionStamp(key.identity, 0) },
        )
    }
}

fun connectedFakeDependencies(
    items: List<MailSummary> = listOf(testMail("m1", attachments = AttachmentPresence.YES), testMail("m2", unread = false)),
) = TestAppDependencies(savedConnection()).apply { mailRepository.items = items }

fun disconnectedFakeDependencies() = TestAppDependencies(saved = null)
