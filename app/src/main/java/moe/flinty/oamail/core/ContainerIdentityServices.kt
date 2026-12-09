package moe.flinty.oamail.core

import java.io.InputStream
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.CacheMaintenance
import moe.flinty.oamail.cache.CacheUsage
import moe.flinty.oamail.cache.IdentityStorageHandle
import moe.flinty.oamail.connection.CertificateOption
import moe.flinty.oamail.connection.CertificateSummary
import moe.flinty.oamail.connection.ConnectionRepository
import moe.flinty.oamail.connection.DraftSummary
import moe.flinty.oamail.connection.SavedConnection
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.connection.VerifiedConnection
import moe.flinty.oamail.mail.OpenArchiverApi
import moe.flinty.oamail.mail.SourceSummary
import moe.flinty.oamail.mail.cachedBodyPreview
import moe.flinty.oamail.prefetch.PrefetchStatusSnapshot
import moe.flinty.oamail.state.DefaultImagePermissionStore
import moe.flinty.oamail.state.DefaultReadStateStore
import moe.flinty.oamail.state.ImagePermissionStore
import moe.flinty.oamail.state.ReadStateStore
import moe.flinty.oamail.state.SettingsRepository
import moe.flinty.oamail.ui.IdentityServices

/**
 * Records the last restored / committed connection so the UI can bind the read-state baseline
 * of the active identity. Holds no secrets: [SavedConnection] only names sealed records.
 */
internal class SavedConnectionTracker(
    private val delegate: ConnectionRepository,
) : ConnectionRepository {
    private val savedState = MutableStateFlow<SavedConnection?>(null)
    val saved: StateFlow<SavedConnection?> = savedState.asStateFlow()

    override suspend fun createDraft(apiBase: String, token: String): DraftSummary =
        delegate.createDraft(apiBase, token)

    override suspend fun createDraftFromSaved(
        apiBase: String?,
        token: String?,
        keepCertificate: Boolean,
    ): DraftSummary = delegate.createDraftFromSaved(apiBase, token, keepCertificate)

    override suspend fun updateDraft(draftId: String, apiBase: String, token: String): DraftSummary =
        delegate.updateDraft(draftId, apiBase, token)

    override suspend fun draft(draftId: String): DraftSummary = delegate.draft(draftId)

    override suspend fun savedCertificateSummary(): CertificateSummary? = delegate.savedCertificateSummary()

    override suspend fun discardDraft(draftId: String) = delegate.discardDraft(draftId)

    override suspend fun inspectPkcs12(
        draftId: String,
        input: InputStream,
        password: CharArray,
    ): List<CertificateOption> = delegate.inspectPkcs12(draftId, input, password)

    override suspend fun importPkcs12(
        draftId: String,
        input: InputStream,
        password: CharArray,
        alias: String,
    ): DraftSummary = delegate.importPkcs12(draftId, input, password, alias)

    override suspend fun clearCertificate(draftId: String): DraftSummary = delegate.clearCertificate(draftId)

    override suspend fun test(draftId: String): VerifiedConnection = delegate.test(draftId)

    override suspend fun commit(verified: VerifiedConnection, confirmIdentityChange: Boolean): SavedConnection =
        delegate.commit(verified, confirmIdentityChange).also { savedState.value = it }

    override suspend fun remove(confirm: Boolean) {
        delegate.remove(confirm)
        savedState.value = null
    }

    override suspend fun resetAfterKeyUnavailable(confirm: Boolean) {
        delegate.resetAfterKeyUnavailable(confirm)
        savedState.value = null
    }

    override suspend fun restore(): SavedConnection? = delegate.restore().also { savedState.value = it }

    override fun toString(): String = "SavedConnectionTracker(redacted)"
}

internal class ContainerIdentityServices(
    override val identity: IdentityKey,
    val baseline: Instant,
    private val handle: IdentityStorageHandle,
    private val api: OpenArchiverApi,
    private val currentStamp: () -> SessionStamp?,
) : IdentityServices {
    init {
        require(handle.identity == identity) { "Storage handle belongs to a different identity" }
    }

    override val settingsRepository: SettingsRepository = handle.settingsRepository
    override val readStateStore: ReadStateStore =
        DefaultReadStateStore(identity, baseline, handle.userStateDatabase)
    override val imagePermissionStore: ImagePermissionStore =
        DefaultImagePermissionStore(identity, handle.userStateDatabase)
    override val cacheMaintenance: CacheMaintenance = handle.maintenance
    override val prefetchStatus: Flow<PrefetchStatusSnapshot> = handle.prefetchResultStore.observe()

    override suspend fun cacheUsage(): CacheUsage = handle.cacheManager.usage()

    override suspend fun sources(): List<SourceSummary> {
        val stamp = activeStamp()
        return try {
            api.sources(stamp)
        } catch (failure: AppFailureException) {
            val transient = failure.failure == AppFailure.Network ||
                failure.failure == AppFailure.Server ||
                failure.failure is AppFailure.RateLimited
            if (!transient) throw failure
            cachedSources(stamp).ifEmpty { throw failure }
        }
    }

    override suspend fun previews(ids: List<String>): Map<String, String> {
        if (ids.isEmpty()) return emptyMap()
        val stamp = activeStamp()
        return handle.cacheManager.readExistingCache(stamp) { db ->
            withContext(Dispatchers.IO) {
                val result = HashMap<String, String>()
                for (chunk in ids.distinct().chunked(PREVIEW_CHUNK)) {
                    db.mailDao().findByIds(chunk).forEach { entity ->
                        if (entity.bodyState == CacheBodyState.READY) {
                            cachedBodyPreview(entity.searchText)?.let { result[entity.id] = it }
                        }
                    }
                }
                result
            }
        }.orEmpty()
    }

    private suspend fun cachedSources(stamp: SessionStamp): List<SourceSummary> =
        handle.cacheManager.readExistingCache(stamp) { db ->
            withContext(Dispatchers.IO) {
                db.sourceDao().getAll().map { SourceSummary(it.id, it.name) }
            }
        }.orEmpty()

    private fun activeStamp(): SessionStamp =
        currentStamp()?.takeIf { it.identity == identity } ?: throw StaleSessionException()

    override fun toString(): String = "ContainerIdentityServices(redacted)"

    private companion object {
        const val PREVIEW_CHUNK = 50
    }
}
