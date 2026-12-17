package moe.flinty.oamail.ui

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import moe.flinty.oamail.attachment.AttachmentExporter
import moe.flinty.oamail.attachment.AttachmentRepository
import moe.flinty.oamail.attachment.ShareLeaseStore
import moe.flinty.oamail.cache.CacheMaintenance
import moe.flinty.oamail.cache.CacheUsage
import moe.flinty.oamail.connection.ConnectionRepository
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.demo.DemoAttachmentPreview
import moe.flinty.oamail.mail.MailRepository
import moe.flinty.oamail.mail.MailWindow
import moe.flinty.oamail.mail.SearchRepository
import moe.flinty.oamail.mail.SourceSummary
import moe.flinty.oamail.prefetch.NetworkEligibilityProvider
import moe.flinty.oamail.prefetch.PrefetchScheduler
import moe.flinty.oamail.prefetch.PrefetchStatusSnapshot
import moe.flinty.oamail.reader.AttachmentRef
import moe.flinty.oamail.reader.BodyRepository
import moe.flinty.oamail.reader.ExternalImagePolicy
import moe.flinty.oamail.reader.ReadingSession
import moe.flinty.oamail.state.Appearance
import moe.flinty.oamail.state.ImagePermissionStore
import moe.flinty.oamail.state.ReadStateStore
import moe.flinty.oamail.state.SettingsRepository

/**
 * Non-sensitive startup snapshot preloaded on `Dispatchers.IO` during cold start so the UI can
 * render the connected shell, saved appearance, and initial cached rows on Frame 1 without
 * flashing a blocking restore screen.
 */
data class ColdStartPreload(
    val stamp: SessionStamp?,
    val appearance: Appearance? = null,
    val initialCachedPage: MailWindow? = null,
    val lastSyncedAtMillis: Long? = null,
    val failure: AppFailure? = null,
    val identityServices: IdentityServices? = null,
)

/**
 * Everything the Compose layer may touch. Pages only receive domain interfaces and redacted
 * display state; tokens, passwords and private keys never cross this boundary.
 *
 * Production: [moe.flinty.oamail.core.AppContainer]. Tests: in-memory fakes with real signatures.
 */
interface AppDependencies {
    val connectionRepository: ConnectionRepository
    val currentSession: StateFlow<SessionStamp?>
    val mailRepository: MailRepository
    val searchRepository: SearchRepository
    val bodyRepository: BodyRepository
    val attachmentRepository: AttachmentRepository
    val attachmentExporter: AttachmentExporter
    val shareLeaseStore: ShareLeaseStore
    val prefetchScheduler: PrefetchScheduler
    val networkEligibilityProvider: NetworkEligibilityProvider
    val externalImagePolicy: ExternalImagePolicy

    /**
     * Restores the sealed connection and runs startup cache recovery before unblocking the UI.
     * Post-bootstrap scheduler reconciliation and background integrity verification may continue asynchronously.
     * Returns `null` when no connection is saved. Never contacts the server.
     */
    suspend fun startSession(triggerAppStart: Boolean = true): SessionStamp?

    /** Per-identity user state and cache services. Throws when [identity] is not the active one. */
    suspend fun identityServices(identity: IdentityKey): IdentityServices

    /** Opens a FOREGROUND reading session; the caller owns and must close the result. */
    suspend fun openReadingSession(key: MailKey): ReadingSession

    /** True while cold-start prewarm is still running before the first frame should be drawn. */
    fun isColdStartInProgress(): Boolean = false

    /** Returns the completed cold-start preload snapshot for the current session, or `null`. */
    fun peekColdStartPreload(): ColdStartPreload? = null

    /** True when this dependencies graph is backed strictly by offline in-memory demo fixtures. */
    val isDemoMode: Boolean get() = false

    /** Returns an offline sample attachment preview in Demo Mode, or `null` in live mode. */
    fun demoAttachmentPreview(key: MailKey, ref: AttachmentRef): DemoAttachmentPreview? = null
}

interface IdentityServices {
    val identity: IdentityKey
    val settingsRepository: SettingsRepository
    val readStateStore: ReadStateStore
    val imagePermissionStore: ImagePermissionStore
    val cacheMaintenance: CacheMaintenance
    val prefetchStatus: Flow<PrefetchStatusSnapshot>

    suspend fun cacheUsage(): CacheUsage

    /** Online source list with fallback to the cached list; never fabricates an empty archive. */
    suspend fun sources(): List<SourceSummary>

    /** Bounded plain-text body previews for cached mails (comfortable density only). */
    suspend fun previews(ids: List<String>): Map<String, String>
}
