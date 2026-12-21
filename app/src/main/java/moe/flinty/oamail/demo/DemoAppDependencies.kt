package moe.flinty.oamail.demo

import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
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
import moe.flinty.oamail.mail.MailRepository
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.MailWindow
import moe.flinty.oamail.mail.MetadataCompleteness
import moe.flinty.oamail.mail.RemoteAttachment
import moe.flinty.oamail.mail.SearchPage
import moe.flinty.oamail.mail.SearchQuery
import moe.flinty.oamail.mail.SearchRepository
import moe.flinty.oamail.mail.SearchResult
import moe.flinty.oamail.mail.SearchScope
import moe.flinty.oamail.mail.SearchSort
import moe.flinty.oamail.mail.SourceSummary
import moe.flinty.oamail.prefetch.NetworkEligibilityProvider
import moe.flinty.oamail.prefetch.NetworkSnapshot
import moe.flinty.oamail.prefetch.PauseReason
import moe.flinty.oamail.prefetch.PrefetchResult
import moe.flinty.oamail.prefetch.PrefetchScheduler
import moe.flinty.oamail.prefetch.PrefetchStatusSnapshot
import moe.flinty.oamail.prefetch.TriggerReason
import moe.flinty.oamail.reader.AttachmentRef
import moe.flinty.oamail.reader.BodyHandle
import moe.flinty.oamail.reader.BodyRepository
import moe.flinty.oamail.reader.ExternalImagePolicy
import moe.flinty.oamail.reader.ExternalImageRequestHandler
import moe.flinty.oamail.reader.MailHeaders
import moe.flinty.oamail.reader.Mailbox
import moe.flinty.oamail.reader.ReadingCacheBackend
import moe.flinty.oamail.reader.ReadingSession
import moe.flinty.oamail.reader.ResolvedBodyResource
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
import moe.flinty.oamail.ui.AppDependencies
import moe.flinty.oamail.ui.IdentityServices
import okhttp3.HttpUrl.Companion.toHttpUrl

enum class DemoLocale {
    EN,
    ZH,
    ;

    companion object {
        fun fromLocale(locale: Locale = Locale.getDefault()): DemoLocale =
            if (locale.language.equals("zh", ignoreCase = true)) ZH else EN
    }
}

/** In-app offline sample attachment preview payload shown in Demo Mode. */
data class DemoAttachmentPreview(
    val filename: String,
    val mimeType: String,
    val sizeBytes: Long,
    val content: String,
)

/**
 * Strictly offline, in-memory, read-only [AppDependencies] backing Release Demo Mode.
 *
 * Isolation invariants:
 * - Never writes to `CredentialVault`, Room/SQLCipher databases, SharedPreferences, or disk.
 * - Never opens sockets, performs DNS lookups, schedules WorkManager jobs, or touches `AttachmentProvider`.
 * - All state (read flags, theme/density, image permissions, simulated storage usage) lives only in
 *   memory for the active Demo session and is discarded on [close].
 */
class DemoAppDependencies(
    val locale: DemoLocale = DemoLocale.fromLocale(),
    private val now: Instant = Instant.now(),
) : AppDependencies, Closeable {
    private val demoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val baseline: Instant = now.minus(2, ChronoUnit.DAYS)

    val demoIdentity: IdentityKey = DEMO_IDENTITY

    private val workSourceId = "11111111-2222-3333-4444-555555555551"
    private val personalSourceId = "11111111-2222-3333-4444-555555555552"

    private val demoSources: List<SourceSummary> = when (locale) {
        DemoLocale.EN -> listOf(
            SourceSummary(workSourceId, "Work Mail"),
            SourceSummary(personalSourceId, "Personal Archive"),
        )
        DemoLocale.ZH -> listOf(
            SourceSummary(workSourceId, "工作邮箱"),
            SourceSummary(personalSourceId, "个人归档"),
        )
    }

    private val demoCertificate = CertificateSummary(
        subject = "CN=oa-mail-demo-client, O=Sample Archive",
        issuer = "CN=Sample Internal CA",
        notBefore = Instant.parse("2026-01-01T00:00:00Z"),
        notAfter = Instant.parse("2028-01-01T00:00:00Z"),
    )

    private val fixtures: List<DemoMailFixture> = when (locale) {
        DemoLocale.EN -> englishDemoMails()
        DemoLocale.ZH -> chineseDemoMails()
    }

    private val fixtureById: Map<String, DemoMailFixture> = fixtures.associateBy { it.summary.key.id }

    private val settingsState = MutableStateFlow(
        SettingsSnapshot(
            prefetch = PrefetchPolicy(),
            appearance = Appearance(),
            cacheLimitBytes = 512 * MIB,
            revision = 1,
        ),
    )

    private val readRecords = MutableStateFlow<Map<String, ReadRecordEntity>>(emptyMap())
    private var readCounter = 0L
    private val deletedDemoIds = MutableStateFlow<Set<String>>(emptySet())

    private val allowedImages = MutableStateFlow(
        setOf("newsletter@design.example", "updates@studio.example"),
    )

    private var usedBytes = 186 * MIB
    private var cacheGeneration = 1L

    private val savedDemoConnection = SavedConnection(
        identity = demoIdentity,
        baseline = baseline,
        deviceClockFallback = false,
        credentialRecord = "demo_ephemeral_memory_only",
        certificateRecord = "demo_ephemeral_cert_only",
    )

    private val session = MutableStateFlow<SessionStamp?>(null)
    private var epoch = 0L

    override val isDemoMode: Boolean = true
    override val currentSession: StateFlow<SessionStamp?> = session

    override val connectionRepository: ConnectionRepository = object : ConnectionRepository {
        private var rev = 0L
        private val drafts = mutableMapOf<String, DraftSummary>()

        private fun createSummary(id: String, base: String, hasToken: Boolean): DraftSummary {
            val normalized = normalizeApiBase(base).toString()
            return DraftSummary(DraftHandle(id), ++rev, normalized, hasToken, null).also { drafts[id] = it }
        }

        override suspend fun createDraft(apiBase: String, token: String) =
            createSummary("demo-${drafts.size}", apiBase, token.isNotEmpty())

        override suspend fun createDraftFromSaved(apiBase: String?, token: String?, keepCertificate: Boolean) =
            createSummary("demo-${drafts.size}", apiBase ?: demoIdentity.apiBase, true)

        override suspend fun updateDraft(draftId: String, apiBase: String, token: String) =
            createSummary(draftId, apiBase, token.isNotEmpty() || drafts[draftId]?.hasToken == true)

        override suspend fun draft(draftId: String) = drafts.getValue(draftId)
        override suspend fun savedCertificateSummary(): CertificateSummary = demoCertificate
        override suspend fun discardDraft(draftId: String) {
            drafts.remove(draftId)
        }

        override suspend fun inspectPkcs12(draftId: String, input: InputStream, password: CharArray): List<CertificateOption> =
            throw AppFailureException(AppFailure.CapabilityDenied)

        override suspend fun importPkcs12(draftId: String, input: InputStream, password: CharArray, alias: String): DraftSummary =
            throw AppFailureException(AppFailure.CapabilityDenied)

        override suspend fun clearCertificate(draftId: String) = drafts.getValue(draftId)

        override suspend fun test(draftId: String): VerifiedConnection {
            val d = drafts.getValue(draftId)
            return VerifiedConnection(
                draftId = draftId,
                revision = d.revision,
                identity = IdentityKey(d.apiBase, demoIdentity.userId),
                capabilities = ConnectionCapabilities(Capability.AVAILABLE, Capability.AVAILABLE, Capability.AVAILABLE),
                baselineCandidate = baseline,
                deviceClockFallback = false,
            )
        }

        override suspend fun commit(verified: VerifiedConnection, confirmIdentityChange: Boolean): SavedConnection =
            throw AppFailureException(AppFailure.CapabilityDenied)

        override suspend fun remove(confirm: Boolean) {
            if (!confirm) throw ConfirmationRequiredException()
        }

        override suspend fun resetAfterKeyUnavailable(confirm: Boolean) {
            if (!confirm) throw ConfirmationRequiredException()
        }

        override suspend fun restore(): SavedConnection = savedDemoConnection
    }

    override val mailRepository: MailRepository = object : MailRepository {
        private val flows = mutableMapOf<ListQuery, MutableStateFlow<MailWindow>>()
        private var activeQuery = ListQuery()

        private fun filter(query: ListQuery): List<MailSummary> {
            val deleted = deletedDemoIds.value
            return fixtures
                .map { it.summary }
                .filter { mail ->
                    if (mail.key.id in deleted) return@filter false
                    val matchesSource = query.sourceIds.isEmpty() || mail.sourceId in query.sourceIds
                    val matchesMailbox = query.mailbox.isNullOrBlank() ||
                        mail.recipients.any { it.contains(query.mailbox, ignoreCase = true) } ||
                        mail.senderAddress?.contains(query.mailbox, ignoreCase = true) == true
                    matchesSource && matchesMailbox
                }
        }

        override fun list(query: ListQuery): Flow<MailWindow> {
            activeQuery = query
            return flows.getOrPut(query) {
                MutableStateFlow(MailWindow(filter(query), emptySet(), endReached = true, orderingComplete = true))
            }
        }

        override suspend fun loadNext() = Unit

        override suspend fun refresh() {
            val query = activeQuery
            flows.getOrPut(query) {
                MutableStateFlow(MailWindow(emptyList(), emptySet(), endReached = false, orderingComplete = true))
            }.value = MailWindow(filter(query), emptySet(), endReached = true, orderingComplete = true)
        }

        override suspend fun retryFailed() = Unit

        override suspend fun readAllCachedPage(query: ListQuery, limit: Int, offset: Int): MailWindow {
            val filtered = filter(query)
            val slice = filtered.drop(offset).take(limit)
            return MailWindow(
                items = slice,
                failedSources = emptySet(),
                endReached = offset + slice.size >= filtered.size,
                orderingComplete = true,
            )
        }

        override suspend fun lastSyncedAtMillis(): Long = now.minus(2, ChronoUnit.MINUTES).toEpochMilli()

        override suspend fun deleteMails(mailIds: List<String>): BatchDeleteResult {
            val unique = mailIds.filter { it.isNotBlank() }.toSet()
            if (unique.isEmpty()) return BatchDeleteResult(emptySet(), emptyMap())
            deletedDemoIds.update { it + unique }
            demoReadStateStore.deleteByMailIds(unique)
            flows.forEach { (query, flow) ->
                flow.value = MailWindow(filter(query), emptySet(), endReached = true, orderingComplete = true)
            }
            return BatchDeleteResult(deletedIds = unique, failedById = emptyMap())
        }

        override suspend fun fetchMime(key: MailKey, priority: FetchPriority): FetchedMime =
            throw AppFailureException(AppFailure.CapabilityDenied)
    }

    override val searchRepository: SearchRepository = object : SearchRepository {
        override suspend fun search(query: SearchQuery, scope: SearchScope): SearchResult {
            val needle = query.keywords.trim()
            val deleted = deletedDemoIds.value
            val matchedFixtures = fixtures.filter { fixture ->
                val s = fixture.summary
                if (s.key.id in deleted) return@filter false
                val matchKeyword = needle.isEmpty() ||
                    (s.subject?.contains(needle, ignoreCase = true) == true) ||
                    (s.senderName?.contains(needle, ignoreCase = true) == true) ||
                    (s.senderAddress?.contains(needle, ignoreCase = true) == true) ||
                    fixture.preview.contains(needle, ignoreCase = true) ||
                    fixture.plainSearchBody.contains(needle, ignoreCase = true)
                val matchSource = query.sources.isEmpty() || s.sourceId in query.sources
                val matchAttachment = when (query.hasAttachments) {
                    true -> s.attachments == AttachmentPresence.YES
                    false -> s.attachments == AttachmentPresence.NO
                    null -> true
                }
                val matchFrom = query.from.isEmpty() ||
                    query.from.any { f -> s.senderAddress?.contains(f, ignoreCase = true) == true }
                val matchMailbox = query.mailboxes.isEmpty() ||
                    query.mailboxes.any { mb ->
                        s.recipients.any { it.contains(mb, ignoreCase = true) } ||
                            s.senderAddress?.contains(mb, ignoreCase = true) == true
                    }
                val sentDateUtc = s.sentAt?.atZone(ZoneOffset.UTC)?.toLocalDate()
                val matchDateFrom = query.dateFrom == null ||
                    (sentDateUtc != null && !sentDateUtc.isBefore(query.dateFrom))
                val matchDateTo = query.dateTo == null ||
                    (sentDateUtc != null && !sentDateUtc.isAfter(query.dateTo))
                matchKeyword && matchSource && matchAttachment && matchFrom && matchMailbox && matchDateFrom && matchDateTo
            }

            val sorted = when (query.sort) {
                SearchSort.DATE_DESC -> matchedFixtures.sortedByDescending { it.summary.sentAt ?: Instant.EPOCH }
                SearchSort.DATE_ASC -> matchedFixtures.sortedBy { it.summary.sentAt ?: Instant.EPOCH }
                SearchSort.RELEVANCE -> if (needle.isEmpty()) {
                    matchedFixtures.sortedByDescending { it.summary.sentAt ?: Instant.EPOCH }
                } else {
                    matchedFixtures.sortedWith(
                        compareByDescending<DemoMailFixture> { relevanceScore(it, needle) }
                            .thenByDescending { it.summary.sentAt ?: Instant.EPOCH },
                    )
                }
            }

            val pageIndex = (query.page - 1).coerceAtLeast(0)
            val pageSize = query.limit.coerceAtLeast(1)
            val pageItems = sorted.drop(pageIndex * pageSize).take(pageSize).map { it.summary }
            return SearchResult(
                page = SearchPage(
                    items = pageItems,
                    estimatedTotal = sorted.size.toLong(),
                    page = query.page,
                    limit = pageSize,
                ),
                scope = scope,
            )
        }

        override suspend fun facets(field: String, query: String): List<String> {
            val deleted = deletedDemoIds.value
            val candidates = if (field == "mailboxes") {
                listOf("me@work.example", "me@personal.example", "ui@studio.example")
            } else {
                fixtures.filterNot { it.summary.key.id in deleted }.mapNotNull { it.summary.senderAddress }.distinct()
            }
            return candidates.filter { query.isBlank() || it.contains(query, ignoreCase = true) }
        }
    }

    override val bodyRepository: BodyRepository = object : BodyRepository {
        override suspend fun ensureBody(key: MailKey, priority: FetchPriority): BodyHandle {
            val fixture = fixtureById[key.id] ?: fixtures.first()
            val summary = fixture.summary
            val htmlBytes = fixture.html.toByteArray(StandardCharsets.UTF_8)
            return BodyHandle(
                key = key,
                headers = MailHeaders(
                    from = listOf(Mailbox(summary.senderAddress ?: "demo@mail.example", summary.senderName)),
                    to = summary.recipients.map { Mailbox(it, null) },
                    cc = emptyList(),
                    bcc = emptyList(),
                    subject = summary.subject,
                    sentAt = summary.sentAt,
                ),
                manifestId = "demo-manifest-${key.id}",
                attachments = fixture.attachments.map { it.ref },
                hasHtml = true,
                hasText = false,
                externalImages = fixture.externalImages.mapValues { it.value.toHttpUrl() },
                cacheGeneration = cacheGeneration,
                openHtmlStream = { ByteArrayInputStream(htmlBytes) },
                openTextStream = null,
                cidProviders = emptyMap(),
                pin = object : CachePin {
                    override val key: MailKey = key
                    override fun close() = Unit
                },
            )
        }
    }

    override val attachmentRepository: AttachmentRepository = object : AttachmentRepository {
        override suspend fun obtain(key: MailKey, ref: AttachmentRef): CachedAttachment =
            throw AppFailureException(AppFailure.CapabilityDenied)
    }

    override val attachmentExporter: AttachmentExporter = object : AttachmentExporter {
        override suspend fun save(key: MailKey, ref: AttachmentRef, target: Uri): SaveResult = SaveResult.CANCELLED
        override suspend fun saveEml(key: MailKey, target: Uri): SaveResult = SaveResult.CANCELLED
    }

    override val shareLeaseStore: ShareLeaseStore = object : ShareLeaseStore {
        override suspend fun grant(
            key: MailKey,
            objectId: ObjectId,
            displayName: String,
            mimeType: String?,
            plaintextBytes: Long?,
        ): Uri = throw AppFailureException(AppFailure.CapabilityDenied)

        override suspend fun revoke(uri: Uri) = Unit
        override suspend fun revokeIdentity(identity: IdentityKey) = Unit
    }

    override val prefetchScheduler: PrefetchScheduler = object : PrefetchScheduler {
        override suspend fun reconcile(stamp: SessionStamp, settings: SettingsSnapshot) = Unit
        override suspend fun trigger(stamp: SessionStamp, reason: TriggerReason) = Unit
        override suspend fun cancel(identity: IdentityKey) = Unit
    }

    private val offlineDemoNetworkSnapshot = NetworkSnapshot(
        connected = true,
        validated = true,
        wifi = true,
        metered = false,
    )
    override val networkEligibilityProvider: NetworkEligibilityProvider = object : NetworkEligibilityProvider {
        override fun currentSnapshot(): NetworkSnapshot = offlineDemoNetworkSnapshot
        override fun observe(): Flow<NetworkSnapshot> = flowOf(offlineDemoNetworkSnapshot)
    }

    private val demoReadStateStore = object : ReadStateStore {
        override suspend fun markSwipe(key: MailKey, facts: ReadFacts): UndoReadToken? {
            val existing = readRecords.value[key.id]
            if (resolveReadStatus(facts, baseline, existing?.read) != ReadStatus.UNREAD) return null
            val version = ++readCounter
            readRecords.update { it + (key.id to ReadRecordEntity(key.id, version, read = true)) }
            return UndoReadToken(key, version, existing, ReadStatus.READ)
        }

        override suspend fun toggleSwipe(key: MailKey, facts: ReadFacts): UndoReadToken? {
            val existing = readRecords.value[key.id]
            val current = resolveReadStatus(facts, baseline, existing?.read)
            val targetRead = current == ReadStatus.UNREAD
            val targetStatus = if (targetRead) ReadStatus.READ else ReadStatus.UNREAD
            val version = ++readCounter
            readRecords.update { it + (key.id to ReadRecordEntity(key.id, version, read = targetRead)) }
            return UndoReadToken(key, version, existing, targetStatus)
        }

        override suspend fun markOpened(key: MailKey) {
            val version = ++readCounter
            readRecords.update { it + (key.id to ReadRecordEntity(key.id, version, read = true)) }
        }

        override suspend fun undo(token: UndoReadToken): Boolean {
            val current = readRecords.value[token.key.id] ?: return false
            if (current.version != token.appliedVersion) return false
            readRecords.update { map ->
                val previous = token.previous
                if (previous == null) map - token.key.id else map + (token.key.id to previous)
            }
            return true
        }

        override fun observe(key: MailKey, facts: ReadFacts): Flow<ReadStatus> =
            readRecords.map { resolveReadStatus(facts, baseline, it[key.id]?.read) }

        override suspend fun setReadBatch(
            items: List<Pair<MailKey, ReadFacts>>,
            read: Boolean,
        ): BatchUndoReadToken? {
            val deduped = LinkedHashMap<String, Pair<MailKey, ReadFacts>>()
            items.forEach { (key, facts) -> deduped.putIfAbsent(key.id, key to facts) }
            val targetStatus = if (read) ReadStatus.READ else ReadStatus.UNREAD
            val current = readRecords.value
            val pending = deduped.values.filter { (key, facts) ->
                resolveReadStatus(facts, baseline, current[key.id]?.read) != targetStatus
            }
            if (pending.isEmpty()) return null
            val version = ++readCounter
            val entries = ArrayList<UndoReadToken>(pending.size)
            val updates = HashMap<String, ReadRecordEntity>(pending.size)
            for ((key, _) in pending) {
                val previous = current[key.id]
                updates[key.id] = ReadRecordEntity(key.id, version, read = read)
                entries += UndoReadToken(key, version, previous, targetStatus)
            }
            readRecords.update { it + updates }
            return BatchUndoReadToken(entries, targetStatus)
        }

        override suspend fun undoBatch(token: BatchUndoReadToken): Int {
            var restored = 0
            readRecords.update { map ->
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
            readRecords.map { map -> map.mapValues { it.value.read } }

        override fun resolveStatus(facts: ReadFacts, overrideRead: Boolean?): ReadStatus =
            resolveReadStatus(facts, baseline, overrideRead)

        override suspend fun deleteByMailIds(mailIds: Collection<String>) {
            if (mailIds.isEmpty()) return
            readRecords.update { it - mailIds.toSet() }
        }
    }

    private val demoImagePermissionStore = object : ImagePermissionStore {
        override val allowed: StateFlow<Set<String>> = allowedImages
        override suspend fun allow(sender: String) {
            allowedImages.update { it + normalizeSenderAddress(sender) }
        }

        override suspend fun revoke(sender: String) {
            allowedImages.update { it - normalizeSenderAddress(sender) }
        }
    }

    private val demoSettingsRepository = object : SettingsRepository {
        override fun observe(): Flow<SettingsSnapshot> = settingsState

        override suspend fun updatePrefetch(policy: PrefetchPolicy) {
            validatePolicy(policy, settingsState.value.cacheLimitBytes)
            settingsState.update { it.copy(prefetch = policy, revision = it.revision + 1) }
        }

        override suspend fun updateAppearance(appearance: Appearance) {
            settingsState.update { it.copy(appearance = appearance) }
        }
    }

    private val demoCacheMaintenance = object : CacheMaintenance {
        override suspend fun previewLimit(bytes: Long) = LimitChangePreview(
            requestedBytes = bytes,
            reclaimBytes = (usedBytes - bytes).coerceAtLeast(0),
            generation = cacheGeneration,
        )

        override suspend fun applyLimit(preview: LimitChangePreview, confirmed: Boolean): LimitChangeResult {
            check(confirmed)
            usedBytes = usedBytes.coerceAtMost(preview.requestedBytes)
            cacheGeneration++
            settingsState.update { it.copy(cacheLimitBytes = preview.requestedBytes) }
            return LimitChangeResult.APPLIED
        }

        override suspend fun clearAttachments(): ClearAttachmentsResult {
            val reclaimed = (usedBytes - 48 * MIB).coerceAtLeast(0)
            usedBytes -= reclaimed
            return ClearAttachmentsResult(reclaimedBytes = reclaimed, embeddedBytesNotReclaimable = 6 * MIB)
        }

        override suspend fun clearMailCache() {
            usedBytes = 12 * MIB
        }
    }

    override val externalImagePolicy: ExternalImagePolicy = ExternalImagePolicy(
        allowedSendersFlow = demoImagePermissionStore.allowed,
        scope = demoScope,
    )

    private val services = object : IdentityServices {
        override val identity: IdentityKey = demoIdentity
        override val settingsRepository: SettingsRepository = demoSettingsRepository
        override val readStateStore: ReadStateStore = demoReadStateStore
        override val imagePermissionStore: ImagePermissionStore = demoImagePermissionStore
        override val cacheMaintenance: CacheMaintenance = demoCacheMaintenance
        override val prefetchStatus: Flow<PrefetchStatusSnapshot> = MutableStateFlow(
            PrefetchStatusSnapshot(
                PrefetchResult(
                    completed = 20,
                    skipped = 0,
                    failed = 0,
                    pauseReason = PauseReason.NONE,
                    lastSuccess = now.minus(12, ChronoUnit.MINUTES),
                ),
            ),
        )

        override suspend fun cacheUsage(): CacheUsage {
            val db = 18 * MIB
            val temp = 4 * MIB
            val content = (usedBytes - db - temp).coerceAtLeast(0)
            return CacheUsage(
                database = db,
                content = content,
                temporary = temp,
                reserved = 0,
                limit = settingsState.value.cacheLimitBytes,
            )
        }

        override suspend fun sources(): List<SourceSummary> = demoSources
        override suspend fun previews(ids: List<String>): Map<String, String> {
            val deleted = deletedDemoIds.value
            return ids.filterNot { it in deleted }
                .mapNotNull { id -> fixtureById[id]?.preview?.let { id to it } }
                .toMap()
        }
    }

    override suspend fun startSession(triggerAppStart: Boolean): SessionStamp {
        return SessionStamp(demoIdentity, ++epoch).also { session.value = it }
    }

    override suspend fun identityServices(identity: IdentityKey): IdentityServices = services

    override suspend fun openReadingSession(key: MailKey): ReadingSession {
        val handle = bodyRepository.ensureBody(key, FetchPriority.FOREGROUND)
        val uniqueSender = ExternalImagePolicy.extractUniqueSender(handle.headers)
        val readingSession = ReadingSession(
            bodyHandle = handle,
            readStateStore = demoReadStateStore,
            cacheBackend = object : ReadingCacheBackend {
                override suspend fun isReadyForGeneration(
                    stamp: SessionStamp,
                    mailId: String,
                    expectedGeneration: Long,
                ): Boolean = true

                override suspend fun markCacheOpened(
                    stamp: SessionStamp,
                    mailId: String,
                    expectedGeneration: Long,
                    lastAccessMillis: Long,
                ) = Unit
            },
            currentStamp = { session.value ?: SessionStamp(demoIdentity, 1L) },
            onCloseExternalImageSession = { bodySession ->
                externalImagePolicy.close(bodySession.id)
            },
        )
        // Strictly offline sample image handler: serves an in-memory PNG swatch once the user consents,
        // demonstrating external-image privacy controls with zero network access.
        readingSession.bodySession?.resources?.setExternalImageHandler(
            ExternalImageRequestHandler { sessionId, imageId, _ ->
                if (!externalImagePolicy.isAllowed(sessionId, uniqueSender)) return@ExternalImageRequestHandler null
                if (imageId != SAMPLE_PALETTE_IMAGE_PATH) return@ExternalImageRequestHandler null
                ResolvedBodyResource(
                    mimeType = "image/png",
                    encoding = null,
                    stream = ByteArrayInputStream(DemoPalettePng.bytes),
                )
            },
        )
        return readingSession
    }

    override fun demoAttachmentPreview(key: MailKey, ref: AttachmentRef): DemoAttachmentPreview? {
        val fixture = fixtureById[key.id] ?: return null
        val targetId = when (ref) {
            is AttachmentRef.Remote -> ref.reference.id
            is AttachmentRef.Embedded -> ref.partId
            is AttachmentRef.Alternatives -> return null
        }
        val matched = fixture.attachments.firstOrNull { entry ->
            when (val candidate = entry.ref) {
                is AttachmentRef.Remote -> candidate.reference.id == targetId
                is AttachmentRef.Embedded -> candidate.partId == targetId
                is AttachmentRef.Alternatives -> false
            }
        } ?: return null
        val remote = (matched.ref as? AttachmentRef.Remote)?.reference ?: return null
        return DemoAttachmentPreview(
            filename = remote.filename,
            mimeType = remote.mimeType ?: "application/octet-stream",
            sizeBytes = remote.sizeBytes ?: matched.previewContent.toByteArray(StandardCharsets.UTF_8).size.toLong(),
            content = matched.previewContent,
        )
    }

    override fun close() {
        session.value = null
        externalImagePolicy.close()
        demoScope.cancel()
    }

    private fun relevanceScore(fixture: DemoMailFixture, needle: String): Int {
        var score = 0
        if (fixture.summary.subject?.contains(needle, ignoreCase = true) == true) score += 4
        if (fixture.summary.senderName?.contains(needle, ignoreCase = true) == true) score += 3
        if (fixture.summary.senderAddress?.contains(needle, ignoreCase = true) == true) score += 2
        if (fixture.preview.contains(needle, ignoreCase = true)) score += 2
        if (fixture.plainSearchBody.contains(needle, ignoreCase = true)) score += 1
        return score
    }

    private fun englishDemoMails(): List<DemoMailFixture> = listOf(
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-1"),
                sourceId = workSourceId,
                subject = "Design Handoff & Weekly UI Palette Review",
                senderAddress = "design@studio.example",
                senderName = "Studio Design Team",
                recipients = listOf("me@work.example", "ui@studio.example"),
                sentAt = now.minus(18, ChronoUnit.MINUTES),
                archivedAt = now.minus(17, ChronoUnit.MINUTES),
                sizeBytes = 1_840_000,
                storagePath = "demo/1.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Completed light and dark palette alignment for Expressive settings and mail list cards. Full spec attached.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;padding:4px 0;">
                <h3>Design Handoff &amp; Weekly UI Palette Review</h3>
                <p>Hi there,</p>
                <p>We finished aligning the light and dark palettes across Settings, sub-pages, and mail list cards using high-contrast semantic category badges and clear surface elevation.</p>
                <p><img src="$SAMPLE_PALETTE_IMAGE_PATH" alt="Color palette preview swatch" /></p>
                <p>The complete specification and redlines are attached below for offline review.</p>
                <p>— Studio Design Team</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                DemoAttachmentFixture(
                    ref = AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-1",
                            filename = "design-handoff-v2.pdf",
                            mimeType = "application/pdf",
                            sizeBytes = 1_842_112,
                            storagePath = "demo/att-1.pdf",
                        ),
                    ),
                    previewContent = """
                        UI Palette & Surface Handoff (v2.0)
                        ===================================

                        1. Surface Layering
                           - Light canvas: surfaceContainer
                           - Light cards & search bar: surfaceContainerLowest
                           - Dark canvas: surfaceContainerLowest
                           - Dark cards: surfaceContainer

                        2. Semantic Settings Icon Badges (WCAG >= 4.5:1)
                           - Connection:  #64D5F5 / #004C65 (Light) | #004E66 / #B8EAFF (Dark)
                           - Certificate: #A0C9FF / #064799 (Light) | #0F448F / #D3E3FD (Dark)
                           - Storage:     #F9C900 / #594500 (Light) | #5C4300 / #FFE082 (Dark)
                           - Prefetch:    #88D889 / #145426 (Light) | #145328 / #B9F0BA (Dark)
                           - Appearance:  #FFBD8C / #783E17 (Light) | #6F3814 / #FFDCC2 (Dark)

                        3. Accessibility
                           - All interactive controls meet or exceed 48dp touch targets.
                           - Tested cleanly up to 200% system font scale.
                    """.trimIndent(),
                ),
            ),
            externalImages = mapOf(SAMPLE_PALETTE_IMAGE_PATH to "https://cdn.example.invalid/assets/palette-preview.png"),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-2"),
                sourceId = workSourceId,
                subject = "OpenArchiver Monthly Archive Status Summary",
                senderAddress = "ops@archive.example",
                senderName = "Archive Ops Alerts",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(2, ChronoUnit.HOURS),
                archivedAt = now.minus(2, ChronoUnit.HOURS),
                sizeBytes = 245_760,
                storagePath = "demo/2.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Archived 1,428 emails this month. mTLS client certificate is healthy and object storage headroom is nominal.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <h3>Monthly Archive Status: Healthy</h3>
                <ul>
                  <li>Newly archived messages: 1,428</li>
                  <li>Index integrity: 100%</li>
                  <li>mTLS gateway certificate expires: 2028-01-01</li>
                </ul>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-3"),
                sourceId = personalSourceId,
                subject = "Q4 2026 Cloud Infrastructure Invoice & Statement",
                senderAddress = "billing@cloud.example",
                senderName = "Cloud Billing",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(6, ChronoUnit.HOURS),
                archivedAt = now.minus(6, ChronoUnit.HOURS),
                sizeBytes = 612_000,
                storagePath = "demo/3.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Your Q4 2026 cloud statement has been settled automatically. PDF invoice and usage CSV are attached.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Hello,</p>
                <p>Your Q4 2026 cloud infrastructure invoice has been settled automatically. The PDF invoice and CSV breakdown are attached for your records.</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                DemoAttachmentFixture(
                    ref = AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-2",
                            filename = "invoice-2026-q4.pdf",
                            mimeType = "application/pdf",
                            sizeBytes = 418_304,
                            storagePath = "demo/att-2.pdf",
                        ),
                    ),
                    previewContent = """
                        CLOUD BILLING STATEMENT — Q4 2026
                        Invoice #: INV-2026-Q4-0194
                        Status: Paid (Auto-Settled)

                        Line Items:
                        - Object Storage (Archive Tier, 240 GB):   $12.00
                        - Compute Instance (2 vCPU / 4 GB RAM):    $24.00
                        - Outbound Transfer (180 GB):               $1.80
                        -------------------------------------------------
                        Total Settled:                             $37.80
                    """.trimIndent(),
                ),
                DemoAttachmentFixture(
                    ref = AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-3",
                            filename = "usage-breakdown.csv",
                            mimeType = "text/csv",
                            sizeBytes = 42_910,
                            storagePath = "demo/att-3.csv",
                        ),
                    ),
                    previewContent = """
                        month,service,quantity,unit,amount_usd
                        2026-10,archive_storage,228,GB,3.80
                        2026-10,compute_vm,744,hours,8.00
                        2026-11,archive_storage,234,GB,3.90
                        2026-11,compute_vm,720,hours,8.00
                        2026-12,archive_storage,240,GB,4.30
                        2026-12,compute_vm,744,hours,8.00
                        2026-Q4,egress_transfer,180,GB,1.80
                    """.trimIndent(),
                ),
            ),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-4"),
                sourceId = workSourceId,
                subject = "Material 3 Expressive Motion & Gesture Sign-off",
                senderAddress = "mobile@studio.example",
                senderName = "Clara Lin",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(1, ChronoUnit.DAYS),
                archivedAt = now.minus(1, ChronoUnit.DAYS),
                sizeBytes = 94_200,
                storagePath = "demo/4.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Predictive back transitions, floating bottom bar expansion, and swipe-to-read thresholds all passed QA.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Predictive back transitions, floating bottom navigation, and swipe-to-read gestures have all been verified across compact and expanded layouts.</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-5"),
                sourceId = personalSourceId,
                subject = "Weekend Read: Offline Cache Architecture on Mobile",
                senderAddress = "newsletter@design.example",
                senderName = "Weekly Digest",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(3, ChronoUnit.DAYS),
                archivedAt = now.minus(3, ChronoUnit.DAYS),
                sizeBytes = 158_400,
                storagePath = "demo/5.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "A deep dive into encrypted SQLite budgets, LRU eviction priority, and foreground-first prefetch coordination.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <h3>Offline Cache Architecture on Mobile</h3>
                <p>Reserving disk budgets before writing and prioritizing foreground reading over background prefetch keep offline apps predictable and responsive.</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-6"),
                sourceId = workSourceId,
                subject = "Re: mTLS Reverse Proxy Gateway Checklist",
                senderAddress = "sec@infra.example",
                senderName = "Security Engineering",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(5, ChronoUnit.DAYS),
                archivedAt = now.minus(5, ChronoUnit.DAYS),
                sizeBytes = 51_200,
                storagePath = "demo/6.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Client certificate enforcement is now enabled at the reverse proxy while preserving the public CA server chain.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Confirmed that mandatory mTLS verification is active on the gateway and all API routes remain mounted under <code>/api/v1</code>.</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                DemoAttachmentFixture(
                    ref = AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-4",
                            filename = "nginx-mtls-checklist.txt",
                            mimeType = "text/plain",
                            sizeBytes = 8_192,
                            storagePath = "demo/att-4.txt",
                        ),
                    ),
                    previewContent = """
                        mTLS Reverse Proxy Checklist
                        ----------------------------
                        [x] Public CA leaf + intermediate chain verified
                        [x] TLS 1.3 & TLS 1.2 enabled (cleartext HTTP disabled)
                        [x] ssl_verify_client on; client CA bundle pinned
                        [x] /api/v1 subpath preserved without 301/302 redirects
                        [x] X-API-Key header forwarded untouched to OpenArchiver
                    """.trimIndent(),
                ),
            ),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-7"),
                sourceId = personalSourceId,
                subject = "Your Rail E-Ticket Itinerary (Train G1234)",
                senderAddress = "tickets@rail.example",
                senderName = "Rail Travel Service",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(9, ChronoUnit.DAYS),
                archivedAt = now.minus(9, ChronoUnit.DAYS),
                sizeBytes = 36_400,
                storagePath = "demo/7.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Train G1234 boarding closes 15 minutes prior to departure. Please arrive at the concourse early.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Itinerary reminder for Train G1234. Boarding closes 15 minutes before departure. Have a pleasant journey.</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-8"),
                sourceId = workSourceId,
                subject = "Q3 Security Audit Closure Report",
                senderAddress = "audit@company.example",
                senderName = "Internal Audit Committee",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(16, ChronoUnit.DAYS),
                archivedAt = now.minus(16, ChronoUnit.DAYS),
                sizeBytes = 980_000,
                storagePath = "demo/8.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "External image isolation, encrypted credential storage, and log redaction items all passed verification.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>All Q3 security audit remediation items have been verified and closed in the archive.</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                DemoAttachmentFixture(
                    ref = AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-5",
                            filename = "q3-security-audit.pdf",
                            mimeType = "application/pdf",
                            sizeBytes = 940_032,
                            storagePath = "demo/att-5.pdf",
                        ),
                    ),
                    previewContent = """
                        Q3 Security Audit Closure Summary
                        =================================
                        Finding 01: Encrypted Local Storage     -> PASSED (SQLCipher + AES-GCM)
                        Finding 02: External Image Isolation    -> PASSED (Blocked by default, HTTPS-only)
                        Finding 03: Credential Vault Handling   -> PASSED (Android Keystore AES-256-GCM)
                        Finding 04: Diagnostic Log Redaction    -> PASSED (Zero tokens or PII logged)
                    """.trimIndent(),
                ),
            ),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-9"),
                sourceId = personalSourceId,
                subject = "GitHub Actions Weekly CI Summary (oa-mail)",
                senderAddress = "ci@github.example",
                senderName = "Build Bot",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(19, ChronoUnit.DAYS),
                archivedAt = now.minus(19, ChronoUnit.DAYS),
                sizeBytes = 48_100,
                storagePath = "demo/9.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "42 builds and unit test runs passed this week with an average duration of 2m 18s.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>CI pipelines ran cleanly this week with 100% pass rate across unit and UI regression tests.</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-10"),
                sourceId = workSourceId,
                subject = "November Product Sync Notes & Next Milestones",
                senderAddress = "pm@studio.example",
                senderName = "David Zhou",
                recipients = listOf("me@work.example", "ui@studio.example"),
                sentAt = now.minus(21, ChronoUnit.DAYS),
                archivedAt = now.minus(21, ChronoUnit.DAYS),
                sizeBytes = 132_600,
                storagePath = "demo/10.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Prioritizing inline quick search, instant cache-first startup, and refined filter controls. Notes attached.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Hi everyone, the November sync notes and milestone breakdown are attached for your review.</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                DemoAttachmentFixture(
                    ref = AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-6",
                            filename = "roadmap-nov.pdf",
                            mimeType = "application/pdf",
                            sizeBytes = 128_512,
                            storagePath = "demo/att-6.pdf",
                        ),
                    ),
                    previewContent = """
                        November Roadmap & Milestone Notes
                        ----------------------------------
                        - M1: Cache-first cold startup & instant list render
                        - M2: Inline quick search + local cache fallback
                        - M3: Bilingual EN/ZH localization & offline Demo Mode
                        - M4: Accessibility & large-font polish across all screens
                    """.trimIndent(),
                ),
            ),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-11"),
                sourceId = personalSourceId,
                subject = "Domain Renewal Confirmed: flinty.example (1 Year)",
                senderAddress = "registrar@dns.example",
                senderName = "Domain Registrar",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(24, ChronoUnit.DAYS),
                archivedAt = now.minus(24, ChronoUnit.DAYS),
                sizeBytes = 29_400,
                storagePath = "demo/11.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Your domain has been auto-renewed through November 2027 with DNSSEC active.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Domain renewal completed successfully. No further action is required.</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-12"),
                sourceId = workSourceId,
                subject = "PostgreSQL 17 Online Reindex Maintenance Window",
                senderAddress = "dba@infra.example",
                senderName = "Database Ops",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(27, ChronoUnit.DAYS),
                archivedAt = now.minus(27, ChronoUnit.DAYS),
                sizeBytes = 64_200,
                storagePath = "demo/12.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Concurrent REINDEX scheduled Sunday 02:00 UTC (~3 min read-only window); offline mobile readers unaffected.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Concurrent index maintenance will run without interrupting cached offline reading on mobile clients.</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-13"),
                sourceId = personalSourceId,
                subject = "E-Book Order Receipt: Kotlin Coroutines in Practice",
                senderAddress = "orders@books.example",
                senderName = "Cloud Books",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(31, ChronoUnit.DAYS),
                archivedAt = now.minus(31, ChronoUnit.DAYS),
                sizeBytes = 81_920,
                storagePath = "demo/13.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Thank you for your purchase. Your EPUB checksum and digital receipt are attached.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Your e-book order is complete. Please find your PDF receipt attached.</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                DemoAttachmentFixture(
                    ref = AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-7",
                            filename = "receipt-202611.pdf",
                            mimeType = "application/pdf",
                            sizeBytes = 74_240,
                            storagePath = "demo/att-7.pdf",
                        ),
                    ),
                    previewContent = """
                        Cloud Books Digital Receipt
                        Order #: CB-202611-4092
                        Title: Kotlin Coroutines in Practice (Digital Edition)
                        Format: DRM-Free EPUB + PDF
                        Amount Paid: $39.00
                    """.trimIndent(),
                ),
            ),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-14"),
                sourceId = workSourceId,
                subject = "Accessibility & TalkBack Focus Audit Results",
                senderAddress = "qa@studio.example",
                senderName = "QA Team",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(35, ChronoUnit.DAYS),
                archivedAt = now.minus(35, ChronoUnit.DAYS),
                sizeBytes = 110_500,
                storagePath = "demo/14.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "At 200% font scale, mail rows, filter touch targets, and settings lists all meet 48dp accessibility targets.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Accessibility verification passed; every interactive target meets or exceeds 48dp.</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-15"),
                sourceId = personalSourceId,
                subject = "Camera Sensor Cleaning Appointment Confirmed",
                senderAddress = "service@camera.example",
                senderName = "Optics Service Center",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(40, ChronoUnit.DAYS),
                archivedAt = now.minus(40, ChronoUnit.DAYS),
                sizeBytes = 42_000,
                storagePath = "demo/15.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Your sensor cleaning and lens calibration appointment (#CM-8821) is confirmed.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Booking #CM-8821 is confirmed. Please contact us 24 hours in advance to reschedule.</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-16"),
                sourceId = workSourceId,
                subject = "Re: Plaintext EML & Attachment Export Notice Copy",
                senderAddress = "legal@company.example",
                senderName = "Compliance & Legal",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(44, ChronoUnit.DAYS),
                archivedAt = now.minus(44, ChronoUnit.DAYS),
                sizeBytes = 58_900,
                storagePath = "demo/16.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Approved the confirmation warning copy for exporting plaintext attachments and archived EML files.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>The export warning copy is approved and clearly states that exported plaintext copies leave encrypted storage.</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-17"),
                sourceId = personalSourceId,
                subject = "Monthly Digest: SQLite WAL & SQLCipher Tuning",
                senderAddress = "digest@systems.example",
                senderName = "Systems Monthly",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(49, ChronoUnit.DAYS),
                archivedAt = now.minus(49, ChronoUnit.DAYS),
                sizeBytes = 175_300,
                storagePath = "demo/17.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Exploring SQLCipher page sizing, FTS5 indexing, and WAL checkpoint tuning for fast cold starts.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Thoughtful WAL checkpoint scheduling noticeably reduces mobile cold-start read latency.</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-18"),
                sourceId = workSourceId,
                subject = "Client Certificate Rotation Drill (2026 H2)",
                senderAddress = "pki@infra.example",
                senderName = "PKI Administration",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(54, ChronoUnit.DAYS),
                archivedAt = now.minus(54, ChronoUnit.DAYS),
                sizeBytes = 89_600,
                storagePath = "demo/18.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Rotating PKCS#12 certificates for the same user identity preserved all read records and encrypted cache.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Certificate rotation completed with zero data loss and full cache retention.</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                DemoAttachmentFixture(
                    ref = AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-8",
                            filename = "mtls-rotation-report.txt",
                            mimeType = "text/plain",
                            sizeBytes = 12_288,
                            storagePath = "demo/att-8.txt",
                        ),
                    ),
                    previewContent = """
                        mTLS Certificate Rotation Drill — 2026 H2
                        Result: SUCCESS
                        Same Identity Preserved: Yes
                        Local Read State Retained: 100%
                        Encrypted Mail Cache Retained: 100%
                    """.trimIndent(),
                ),
            ),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-19"),
                sourceId = personalSourceId,
                subject = "Online Check-In Now Open (Flight MU5101)",
                senderAddress = "checkin@airline.example",
                senderName = "Airline Travel Desk",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(60, ChronoUnit.DAYS),
                archivedAt = now.minus(60, ChronoUnit.DAYS),
                sizeBytes = 53_100,
                storagePath = "demo/19.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Online check-in is open for flight MU5101. Select your seat and view gate updates anytime.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Have a great flight! Your mobile boarding pass is ready before departure.</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-20"),
                sourceId = workSourceId,
                subject = "Annual Archive Capacity Plan & Retention Policy",
                senderAddress = "storage@archive.example",
                senderName = "Archive Storage Team",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(66, ChronoUnit.DAYS),
                archivedAt = now.minus(66, ChronoUnit.DAYS),
                sizeBytes = 312_000,
                storagePath = "demo/20.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "Projected 180 GB growth next year with 1.6x deduplication across cold/hot storage tiers.",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Attached are the annual archive capacity forecast and recommended mobile prefetch defaults.</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                DemoAttachmentFixture(
                    ref = AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-9",
                            filename = "capacity-plan-2027.pdf",
                            mimeType = "application/pdf",
                            sizeBytes = 298_496,
                            storagePath = "demo/att-9.pdf",
                        ),
                    ),
                    previewContent = """
                        2027 Archive Capacity Plan
                        ==========================
                        - Projected annual ingest: 180 GB raw MIME
                        - Deduplication factor:    1.62x
                        - Recommended mobile defaults:
                          * Cache limit:   512 MB
                          * Lookback:      7 days / 100 messages
                          * Per-email cap: 5 MB (Wi-Fi only)
                    """.trimIndent(),
                ),
            ),
        ),
    )

    private fun chineseDemoMails(): List<DemoMailFixture> = listOf(
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-1"),
                sourceId = workSourceId,
                subject = "设计交付与本周 UI 配色走查记录",
                senderAddress = "design@studio.example",
                senderName = "青禾设计团队",
                recipients = listOf("me@work.example", "ui@studio.example"),
                sentAt = now.minus(18, ChronoUnit.MINUTES),
                archivedAt = now.minus(17, ChronoUnit.MINUTES),
                sizeBytes = 1_840_000,
                storagePath = "demo/1.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "本周完成了设置页与邮件列表的分层配色走查，详细说明见附件。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;padding:4px 0;">
                <h3>设计交付与本周 UI 配色走查</h3>
                <p>你好，</p>
                <p>本周已完成设置首页、二级设置页和邮件列表卡片的浅/深色配色对齐，采用高对比语义分类徽章与清晰卡片层次。</p>
                <p><img src="$SAMPLE_PALETTE_IMAGE_PATH" alt="色盘预览图" /></p>
                <p>完整规范与标注已附在邮件中，欢迎直接查看。</p>
                <p>—— 青禾设计团队</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                DemoAttachmentFixture(
                    ref = AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-1",
                            filename = "设计交付说明-v2.pdf",
                            mimeType = "application/pdf",
                            sizeBytes = 1_842_112,
                            storagePath = "demo/att-1.pdf",
                        ),
                    ),
                    previewContent = """
                        UI 配色与界面层级交付说明 (v2.0)
                        ================================

                        1. 表面层级规范
                           - 浅色画布：surfaceContainer
                           - 浅色卡片与搜索栏：surfaceContainerLowest
                           - 深色画布：surfaceContainerLowest
                           - 深色卡片：surfaceContainer

                        2. 设置分类徽章对比度（均满足 WCAG >= 4.5:1）
                           - 服务器连接、客户端证书、存储空间、自动预取、外观与阅读
                             均配置独立的浅/深色语义配色对。

                        3. 无障碍适配
                           - 所有交互控件触控区域不小于 48dp。
                           - 在 200% 系统字体缩放下均通过布局走查。
                    """.trimIndent(),
                ),
            ),
            externalImages = mapOf(SAMPLE_PALETTE_IMAGE_PATH to "https://cdn.example.invalid/assets/palette-preview.png"),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-2"),
                sourceId = workSourceId,
                subject = "OpenArchiver 归档任务月度状态汇总",
                senderAddress = "ops@archive.example",
                senderName = "归档运维通知",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(2, ChronoUnit.HOURS),
                archivedAt = now.minus(2, ChronoUnit.HOURS),
                sizeBytes = 245_760,
                storagePath = "demo/2.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "本月共归档 1,428 封邮件，mTLS 客户端证书状态正常，存储空间余量充足。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <h3>月度归档状态正常</h3>
                <ul>
                  <li>归档新增：1,428 封</li>
                  <li>索引完整性：100%</li>
                  <li>mTLS 网关证书到期：2028-01-01</li>
                </ul>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-3"),
                sourceId = personalSourceId,
                subject = "2026 Q4 云服务器账单与发票归档",
                senderAddress = "billing@cloud.example",
                senderName = "Cloud Billing",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(6, ChronoUnit.HOURS),
                archivedAt = now.minus(6, ChronoUnit.HOURS),
                sizeBytes = 612_000,
                storagePath = "demo/3.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "本期账单已自动扣款并开具电子发票，请查收 PDF 与明细 CSV。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>您好，您的 2026 Q4 云服务账单已结算，电子发票与明细表已附在本封邮件中。</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                DemoAttachmentFixture(
                    ref = AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-2",
                            filename = "invoice-2026-q4.pdf",
                            mimeType = "application/pdf",
                            sizeBytes = 418_304,
                            storagePath = "demo/att-2.pdf",
                        ),
                    ),
                    previewContent = """
                        云服务账单与电子发票 — 2026 Q4
                        账单编号：INV-2026-Q4-0194
                        状态：已自动结算

                        费用明细：
                        - 归档对象存储（240 GB）：   $12.00
                        - 云主机实例（2C / 4G）：    $24.00
                        - 外网流量（180 GB）：        $1.80
                        ----------------------------------
                        合计金额：                   $37.80
                    """.trimIndent(),
                ),
                DemoAttachmentFixture(
                    ref = AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-3",
                            filename = "usage-breakdown.csv",
                            mimeType = "text/csv",
                            sizeBytes = 42_910,
                            storagePath = "demo/att-3.csv",
                        ),
                    ),
                    previewContent = """
                        month,service,quantity,unit,amount_usd
                        2026-10,archive_storage,228,GB,3.80
                        2026-10,compute_vm,744,hours,8.00
                        2026-11,archive_storage,234,GB,3.90
                        2026-11,compute_vm,720,hours,8.00
                        2026-12,archive_storage,240,GB,4.30
                        2026-12,compute_vm,744,hours,8.00
                        2026-Q4,egress_transfer,180,GB,1.80
                    """.trimIndent(),
                ),
            ),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-4"),
                sourceId = workSourceId,
                subject = "Material 3 Expressive 动效与手势验收清单",
                senderAddress = "mobile@studio.example",
                senderName = "林知夏",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(1, ChronoUnit.DAYS),
                archivedAt = now.minus(1, ChronoUnit.DAYS),
                sizeBytes = 94_200,
                storagePath = "demo/4.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "预测性返回手势、底栏胶囊展开动效以及右滑标记已读的阈值已经全部核对完成。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>预测性返回、悬浮底栏与右滑标记已读均已在多尺寸设备上复测通过。</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-5"),
                sourceId = personalSourceId,
                subject = "周末阅读精选：移动客户端离线缓存架构实践",
                senderAddress = "newsletter@design.example",
                senderName = "Weekly Digest",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(3, ChronoUnit.DAYS),
                archivedAt = now.minus(3, ChronoUnit.DAYS),
                sizeBytes = 158_400,
                storagePath = "demo/5.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "本期聚焦本地加密 SQLite 预算管理、LRU 淘汰优先级和前后台任务并发控制。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <h3>移动客户端离线缓存架构实践</h3>
                <p>先预留预算再落盘、区分用户主动阅读与后台预取优先级，是保证离线客户端长期稳定的关键。</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-6"),
                sourceId = workSourceId,
                subject = "Re: mTLS 双向认证反向代理配置核对",
                senderAddress = "sec@infra.example",
                senderName = "安全工程组",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(5, ChronoUnit.DAYS),
                archivedAt = now.minus(5, ChronoUnit.DAYS),
                sizeBytes = 51_200,
                storagePath = "demo/6.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "反向代理已启用强制客户端证书校验，并保持公开 CA 服务端证书链。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>确认网关层已经按约开启 mTLS 校验，API 路径统一挂载在 <code>/api/v1</code> 下。</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                DemoAttachmentFixture(
                    ref = AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-4",
                            filename = "nginx-mtls-checklist.txt",
                            mimeType = "text/plain",
                            sizeBytes = 8_192,
                            storagePath = "demo/att-4.txt",
                        ),
                    ),
                    previewContent = """
                        mTLS 反向代理核对清单
                        --------------------
                        [x] 服务端证书链由系统公开 CA 签发
                        [x] 启用 TLS 1.3 / 1.2，关闭明文 HTTP
                        [x] 已启用强制客户端证书校验 (ssl_verify_client on)
                        [x] 保留 /api/v1 子路径且无多余重定向
                        [x] 透传 X-API-Key 请求头至 OpenArchiver
                    """.trimIndent(),
                ),
            ),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-7"),
                sourceId = personalSourceId,
                subject = "你的火车票电子行程单（G1234）",
                senderAddress = "tickets@rail.example",
                senderName = "铁路出行服务",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(9, ChronoUnit.DAYS),
                archivedAt = now.minus(9, ChronoUnit.DAYS),
                sizeBytes = 36_400,
                storagePath = "demo/7.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "车次 G1234，发车前 15 分钟停止检票，请提前到达候车厅。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>行程提醒：G1234 次列车，发车前 15 分钟停止检票，祝旅途顺利。</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-8"),
                sourceId = workSourceId,
                subject = "Q3 季度安全审计闭环报告",
                senderAddress = "audit@company.example",
                senderName = "内部审计委员会",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(16, ChronoUnit.DAYS),
                archivedAt = now.minus(16, ChronoUnit.DAYS),
                sizeBytes = 980_000,
                storagePath = "demo/8.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "所有外部图片隔离、凭据加密存储与日志脱敏整改项均已复检通过。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>Q3 全部安全整改项已完成复检并闭环归档。</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                DemoAttachmentFixture(
                    ref = AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-5",
                            filename = "q3-security-audit.pdf",
                            mimeType = "application/pdf",
                            sizeBytes = 940_032,
                            storagePath = "demo/att-5.pdf",
                        ),
                    ),
                    previewContent = """
                        Q3 季度安全审计闭环摘要
                        =======================
                        项目 01：本地加密存储   -> 通过（SQLCipher + AES-GCM）
                        项目 02：外部图片隔离   -> 通过（默认阻止，仅允许 HTTPS）
                        项目 03：凭据加密保管   -> 通过（Android Keystore AES-256-GCM）
                        项目 04：日志脱敏检查   -> 通过（无 Token 与个人隐私信息）
                    """.trimIndent(),
                ),
            ),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-9"),
                sourceId = personalSourceId,
                subject = "GitHub Actions 工作流构建周报（oa-mail）",
                senderAddress = "ci@github.example",
                senderName = "Build Bot",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(19, ChronoUnit.DAYS),
                archivedAt = now.minus(19, ChronoUnit.DAYS),
                sizeBytes = 48_100,
                storagePath = "demo/9.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "本周共运行 42 次构建与单元测试，全部通过，平均耗时 2 分 18 秒。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>本周 CI 流水线运行稳定，所有单元测试与 UI 回归测试均已通过。</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-10"),
                sourceId = workSourceId,
                subject = "11 月产品例会纪要与下阶段排期",
                senderAddress = "pm@studio.example",
                senderName = "周明远",
                recipients = listOf("me@work.example", "ui@studio.example"),
                sentAt = now.minus(21, ChronoUnit.DAYS),
                archivedAt = now.minus(21, ChronoUnit.DAYS),
                sizeBytes = 132_600,
                storagePath = "demo/10.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "重点推进移动端搜索筛选体验优化与双语离线演示模式，排期见附件。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>各位好，附件为 11 月例会纪要和里程碑拆解，请核对各自负责项。</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                DemoAttachmentFixture(
                    ref = AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-6",
                            filename = "roadmap-nov.pdf",
                            mimeType = "application/pdf",
                            sizeBytes = 128_512,
                            storagePath = "demo/att-6.pdf",
                        ),
                    ),
                    previewContent = """
                        11 月产品里程碑纪要
                        ------------------
                        - M1：缓存优先冷启动与秒开邮件列表
                        - M2：列表内嵌快速搜索与离线缓存兜底
                        - M3：中英文完整本地化与离线演示模式
                        - M4：无障碍和大字体全面复查
                    """.trimIndent(),
                ),
            ),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-11"),
                sourceId = personalSourceId,
                subject = "域名续费确认：flinty.example（自动续期 1 年）",
                senderAddress = "registrar@dns.example",
                senderName = "Domain Registrar",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(24, ChronoUnit.DAYS),
                archivedAt = now.minus(24, ChronoUnit.DAYS),
                sizeBytes = 29_400,
                storagePath = "demo/11.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "您的域名已完成续期，新的到期时间为 2027 年 11 月，DNSSEC 记录保持启用。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>域名续期成功，无需进一步操作。</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-12"),
                sourceId = workSourceId,
                subject = "PostgreSQL 17 索引维护窗口通知",
                senderAddress = "dba@infra.example",
                senderName = "数据库运维",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(27, ChronoUnit.DAYS),
                archivedAt = now.minus(27, ChronoUnit.DAYS),
                sizeBytes = 64_200,
                storagePath = "demo/12.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "将于本周日凌晨 02:00 进行归档库在线 REINDEX，预计只读窗口约 3 分钟。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>归档库索引维护采用并发重建方式，客户端离线缓存阅读不受影响。</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-13"),
                sourceId = personalSourceId,
                subject = "电子书订单收据：Kotlin 协程与响应式架构",
                senderAddress = "orders@books.example",
                senderName = "云端书店",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(31, ChronoUnit.DAYS),
                archivedAt = now.minus(31, ChronoUnit.DAYS),
                sizeBytes = 81_920,
                storagePath = "demo/13.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "感谢购买，EPUB 校验摘要与电子收据已归档。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>您的电子书订单已完成结算，电子收据附后。</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                DemoAttachmentFixture(
                    ref = AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-7",
                            filename = "receipt-202611.pdf",
                            mimeType = "application/pdf",
                            sizeBytes = 74_240,
                            storagePath = "demo/att-7.pdf",
                        ),
                    ),
                    previewContent = """
                        云端书店电子收据
                        订单号：CB-202611-4092
                        书名：Kotlin 协程与响应式架构（电子版）
                        格式：无 DRM EPUB + PDF
                        实付金额：$39.00
                    """.trimIndent(),
                ),
            ),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-14"),
                sourceId = workSourceId,
                subject = "无障碍大字体与 TalkBack 焦点顺序复查记录",
                senderAddress = "qa@studio.example",
                senderName = "质量保障组",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(35, ChronoUnit.DAYS),
                archivedAt = now.minus(35, ChronoUnit.DAYS),
                sizeBytes = 110_500,
                storagePath = "demo/14.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "在 200% 字体缩放下，邮件行高、筛选按钮触控区与设置列表均通过检测。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>无障碍走查通过，所有可交互控件均满足 48dp 以上触控面积。</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-15"),
                sourceId = personalSourceId,
                subject = "摄影器材保养预约提醒",
                senderAddress = "service@camera.example",
                senderName = "光学服务中心",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(40, ChronoUnit.DAYS),
                archivedAt = now.minus(40, ChronoUnit.DAYS),
                sizeBytes = 42_000,
                storagePath = "demo/15.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "您预约的传感器清洁与镜头光轴校准服务已确认，请携带机身到店。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>预约编号 #CM-8821 已生效，如需改期请提前 24 小时联系。</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-16"),
                sourceId = workSourceId,
                subject = "Re: 归档 EML 导出与明文风险提示文案确认",
                senderAddress = "legal@company.example",
                senderName = "合规与法务部",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(44, ChronoUnit.DAYS),
                archivedAt = now.minus(44, ChronoUnit.DAYS),
                sizeBytes = 58_900,
                storagePath = "demo/16.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "审阅通过当前 EML 与附件导出二次确认弹窗的告知文案。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>文案表述清晰准确，已明确提示明文副本不受应用加密与自动清理保护。</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-17"),
                sourceId = personalSourceId,
                subject = "每月精选：SQLite WAL 与加密存储性能调优",
                senderAddress = "digest@systems.example",
                senderName = "Systems Monthly",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(49, ChronoUnit.DAYS),
                archivedAt = now.minus(49, ChronoUnit.DAYS),
                sizeBytes = 175_300,
                storagePath = "demo/17.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "深入拆解 SQLCipher 页大小配置、FTS5 全文索引分片与后台 checkpoint 策略。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>合理的 WAL checkpoint 策略可以显著降低移动端冷启动读取延迟。</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-18"),
                sourceId = workSourceId,
                subject = "客户端证书轮换演练记录（2026 下半年）",
                senderAddress = "pki@infra.example",
                senderName = "PKI 证书管理",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(54, ChronoUnit.DAYS),
                archivedAt = now.minus(54, ChronoUnit.DAYS),
                sizeBytes = 89_600,
                storagePath = "demo/18.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "更换同身份 PKCS#12 客户端证书后，本地已读状态与邮件缓存均完整保留。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>演练结果符合预期，同身份证书轮换过程零数据丢失。</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                DemoAttachmentFixture(
                    ref = AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-8",
                            filename = "mtls-rotation-report.txt",
                            mimeType = "text/plain",
                            sizeBytes = 12_288,
                            storagePath = "demo/att-8.txt",
                        ),
                    ),
                    previewContent = """
                        mTLS 客户端证书轮换演练报告 — 2026 下半年
                        演练结果：成功
                        同一用户身份保持：是
                        本地已读状态保留：100%
                        本地加密邮件缓存保留：100%
                    """.trimIndent(),
                ),
            ),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-19"),
                sourceId = personalSourceId,
                subject = "航班值机开放通知（MU5101）",
                senderAddress = "checkin@airline.example",
                senderName = "航空出行助手",
                recipients = listOf("me@personal.example"),
                sentAt = now.minus(60, ChronoUnit.DAYS),
                archivedAt = now.minus(60, ChronoUnit.DAYS),
                sizeBytes = 53_100,
                storagePath = "demo/19.eml",
                attachments = AttachmentPresence.NO,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "MU5101 航班已开放线上值机，建议提前选座并留意登机口变更信息。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>祝您旅途愉快，电子登机牌可在出发前随时查看。</p>
                </body></html>
            """.trimIndent(),
        ),
        DemoMailFixture(
            summary = MailSummary(
                key = MailKey(demoIdentity, "demo-20"),
                sourceId = workSourceId,
                subject = "年度归档存储容量评估与留存策略说明",
                senderAddress = "storage@archive.example",
                senderName = "归档存储团队",
                recipients = listOf("me@work.example"),
                sentAt = now.minus(66, ChronoUnit.DAYS),
                archivedAt = now.minus(66, ChronoUnit.DAYS),
                sizeBytes = 312_000,
                storagePath = "demo/20.eml",
                attachments = AttachmentPresence.YES,
                completeness = MetadataCompleteness.LIST,
            ),
            preview = "预计明年归档增量约 180 GB，对象存储冷热分层与去重比例保持在 1.6x 以上。",
            html = """
                <html><body style="font-family:sans-serif;line-height:1.7;">
                <p>附件包含年度归档容量趋势与客户端预取策略建议。</p>
                </body></html>
            """.trimIndent(),
            attachments = listOf(
                DemoAttachmentFixture(
                    ref = AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-9",
                            filename = "capacity-plan-2027.pdf",
                            mimeType = "application/pdf",
                            sizeBytes = 298_496,
                            storagePath = "demo/att-9.pdf",
                        ),
                    ),
                    previewContent = """
                        2027 年度归档容量规划
                        ====================
                        - 预计年增原始归档：180 GB
                        - 对象存储去重比：  1.62x
                        - 客户端推荐默认配置：
                          * 缓存上限：512 MB
                          * 预取范围：最近 7 天 / 100 封
                          * 单封上限：5 MB（仅 Wi-Fi）
                    """.trimIndent(),
                ),
            ),
        ),
    )

    companion object {
        val DEMO_IDENTITY: IdentityKey = IdentityKey(
            apiBase = "https://demo.openarchiver.invalid/api/v1/",
            userId = "demo-user",
        )
        internal const val SAMPLE_PALETTE_IMAGE_PATH: String = "ext/palette-preview"
    }
}

private data class DemoAttachmentFixture(
    val ref: AttachmentRef,
    val previewContent: String,
)

private data class DemoMailFixture(
    val summary: MailSummary,
    val preview: String,
    val html: String,
    val attachments: List<DemoAttachmentFixture> = emptyList(),
    val externalImages: Map<String, String> = emptyMap(),
) {
    val plainSearchBody: String = html.replace(HTML_TAG_REGEX, " ")

    private companion object {
        val HTML_TAG_REGEX = Regex("<[^>]+>")
    }
}

/**
 * Generates a small, valid RGB PNG color-palette swatch purely in memory (zero Android Bitmap or
 * network dependencies) for demonstrating external-image consent offline in Demo Mode.
 */
internal object DemoPalettePng {
    private const val WIDTH = 300
    private const val HEIGHT = 56
    private val SWATCHES = intArrayOf(
        0x64D5F5,
        0xA0C9FF,
        0xF9C900,
        0x88D889,
        0xFFBD8C,
    )

    val bytes: ByteArray by lazy { generatePalettePng() }

    private fun generatePalettePng(): ByteArray {
        val raw = ByteArray((WIDTH * 3 + 1) * HEIGHT)
        val bandWidth = WIDTH / SWATCHES.size
        var offset = 0
        for (y in 0 until HEIGHT) {
            raw[offset++] = 0 // PNG filter type 0 (None)
            val isBorder = y < 2 || y >= HEIGHT - 2
            for (x in 0 until WIDTH) {
                val color = if (isBorder || x < 2 || x >= WIDTH - 2) {
                    0xE6EAF0
                } else {
                    SWATCHES[(x / bandWidth).coerceAtMost(SWATCHES.lastIndex)]
                }
                raw[offset++] = ((color shr 16) and 0xFF).toByte()
                raw[offset++] = ((color shr 8) and 0xFF).toByte()
                raw[offset++] = (color and 0xFF).toByte()
            }
        }
        val compressed = deflate(raw)
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { dos ->
            dos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            val ihdr = ByteArrayOutputStream().apply {
                DataOutputStream(this).use { h ->
                    h.writeInt(WIDTH)
                    h.writeInt(HEIGHT)
                    h.writeByte(8) // bit depth
                    h.writeByte(2) // color type: truecolor RGB
                    h.writeByte(0) // compression
                    h.writeByte(0) // filter
                    h.writeByte(0) // interlace
                }
            }.toByteArray()
            writeChunk(dos, "IHDR", ihdr)
            writeChunk(dos, "IDAT", compressed)
            writeChunk(dos, "IEND", ByteArray(0))
        }
        return out.toByteArray()
    }

    private fun deflate(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        deflater.setInput(input)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            val count = deflater.deflate(buf)
            if (count > 0) out.write(buf, 0, count)
        }
        deflater.end()
        return out.toByteArray()
    }

    private fun writeChunk(dos: DataOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(StandardCharsets.US_ASCII)
        dos.writeInt(data.size)
        dos.write(typeBytes)
        dos.write(data)
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }
        dos.writeInt(crc.value.toInt())
    }
}
