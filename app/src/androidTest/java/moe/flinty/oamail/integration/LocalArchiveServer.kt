package moe.flinty.oamail.integration

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.squareup.moshi.JsonWriter
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.net.Socket
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.security.auth.x500.X500Principal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.flinty.oamail.attachment.AttachmentExporter
import moe.flinty.oamail.attachment.AttachmentRepository
import moe.flinty.oamail.attachment.DefaultAttachmentExporter
import moe.flinty.oamail.attachment.DefaultAttachmentRepository
import moe.flinty.oamail.attachment.DefaultShareLeaseStore
import moe.flinty.oamail.cache.DatabaseFactory
import moe.flinty.oamail.cache.IdentityStorageHandle
import moe.flinty.oamail.cache.IdentityStorageRuntime
import moe.flinty.oamail.connection.ApiClientFactory
import moe.flinty.oamail.connection.ConnectionCoordinator
import moe.flinty.oamail.connection.ConnectionRepository
import moe.flinty.oamail.connection.ConnectionVerifier
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.DefaultConnectionRepository
import moe.flinty.oamail.connection.IdentityLifecycle
import moe.flinty.oamail.connection.SavedConnection
import moe.flinty.oamail.connection.SessionNetwork
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.connection.TlsIdentity
import moe.flinty.oamail.connection.VaultRecords
import moe.flinty.oamail.core.ContainerIdentityServices
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SavedConnectionTracker
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.DefaultMailRepository
import moe.flinty.oamail.mail.DefaultOpenArchiverApi
import moe.flinty.oamail.mail.DefaultSearchRepository
import moe.flinty.oamail.mail.DownloadCoordinator
import moe.flinty.oamail.mail.MailRepository
import moe.flinty.oamail.mail.OpenArchiverApi
import moe.flinty.oamail.mail.RemoteContentSource
import moe.flinty.oamail.mail.ResourceAccessPolicy
import moe.flinty.oamail.mail.ResourceWithdrawalExecutor
import moe.flinty.oamail.mail.SearchRepository
import moe.flinty.oamail.prefetch.DeviceConditions
import moe.flinty.oamail.prefetch.DeviceConditionsProvider
import moe.flinty.oamail.prefetch.NetworkEligibilityProvider
import moe.flinty.oamail.prefetch.NetworkSnapshot
import moe.flinty.oamail.prefetch.PrefetchRunner
import moe.flinty.oamail.prefetch.PrefetchScheduler
import moe.flinty.oamail.prefetch.TriggerReason
import moe.flinty.oamail.reader.BodyRepository
import moe.flinty.oamail.reader.DefaultBodyRepository
import moe.flinty.oamail.reader.ExternalImageLoader
import moe.flinty.oamail.reader.ExternalImagePolicy
import moe.flinty.oamail.reader.HtmlSanitizer
import moe.flinty.oamail.reader.ReadingSession
import moe.flinty.oamail.state.DefaultImagePermissionStore
import moe.flinty.oamail.state.SettingsSnapshot
import moe.flinty.oamail.ui.AppDependencies
import moe.flinty.oamail.ui.IdentityServices
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

/**
 * In-memory fictional OpenArchiver fixture used by [LocalArchiveServer].
 * Contains only synthetic reserved-domain data; never reads real mailbox data or real credentials.
 */
data class FixtureSource(
    val id: String,
    val name: String,
    val type: String = "imap",
)

data class FixtureRecipient(
    val email: String?,
    val name: String? = null,
)

data class FixtureRemoteAttachment(
    val id: String,
    val filename: String,
    val mimeType: String?,
    val sizeBytes: Long?,
    val storagePath: String,
)

data class FixtureMail(
    val id: String,
    val ingestionSourceId: String,
    val subject: String?,
    val senderEmail: String?,
    val senderName: String?,
    val recipients: List<FixtureRecipient> = listOf(FixtureRecipient("reader@example.test", "Reader")),
    val sentAt: String?,
    val archivedAt: String?,
    val sizeBytes: Long? = null,
    val storagePath: String? = null,
    val hasAttachments: Boolean? = false,
    val rawMimeBytes: ByteArray = defaultFixtureMime(
        subject = subject ?: "Fictional Mail $id",
        from = senderEmail ?: "sender@example.test",
        body = "Fictional body for $id",
    ),
    val attachments: List<FixtureRemoteAttachment> = emptyList(),
    val includeReadAudit: Boolean = true,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FixtureMail) return false
        return id == other.id &&
            ingestionSourceId == other.ingestionSourceId &&
            subject == other.subject &&
            senderEmail == other.senderEmail &&
            senderName == other.senderName &&
            recipients == other.recipients &&
            sentAt == other.sentAt &&
            archivedAt == other.archivedAt &&
            sizeBytes == other.sizeBytes &&
            storagePath == other.storagePath &&
            hasAttachments == other.hasAttachments &&
            rawMimeBytes.contentEquals(other.rawMimeBytes) &&
            attachments == other.attachments &&
            includeReadAudit == other.includeReadAudit
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + ingestionSourceId.hashCode()
        result = 31 * result + (subject?.hashCode() ?: 0)
        result = 31 * result + (senderEmail?.hashCode() ?: 0)
        result = 31 * result + (senderName?.hashCode() ?: 0)
        result = 31 * result + recipients.hashCode()
        result = 31 * result + (sentAt?.hashCode() ?: 0)
        result = 31 * result + (archivedAt?.hashCode() ?: 0)
        result = 31 * result + (sizeBytes?.hashCode() ?: 0)
        result = 31 * result + (storagePath?.hashCode() ?: 0)
        result = 31 * result + (hasAttachments?.hashCode() ?: 0)
        result = 31 * result + rawMimeBytes.contentHashCode()
        result = 31 * result + attachments.hashCode()
        result = 31 * result + includeReadAudit.hashCode()
        return result
    }
}

data class FixtureSearchHit(
    val id: String,
    val ingestionSourceId: String,
    val userEmail: String? = "reader@example.test",
    val from: String? = "sender@example.test",
    val fromName: String? = "Alice Sender",
    val to: List<String> = listOf("reader@example.test"),
    val cc: List<String> = emptyList(),
    val bcc: List<String> = emptyList(),
    val subject: String? = "Search Hit $id",
    val timestampMillis: Long? = ArchiveScenario.FIXTURE_SEARCH_TIMESTAMP_MILLIS,
    val hasAttachments: Boolean? = null,
)

data class FixtureStorageObject(
    val bytes: ByteArray,
    val contentType: String = "application/octet-stream",
    val omitContentLength: Boolean = false,
    val chunkSize: Int = 1024,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FixtureStorageObject) return false
        return bytes.contentEquals(other.bytes) &&
            contentType == other.contentType &&
            omitContentLength == other.omitContentLength &&
            chunkSize == other.chunkSize
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + contentType.hashCode()
        result = 31 * result + omitContentLength.hashCode()
        result = 31 * result + chunkSize
        return result
    }
}

data class ArchiveScenario(
    val subpathPrefix: String = DEFAULT_SUBPATH_PREFIX,
    val expectedApiKey: String? = FIXTURE_TOKEN,
    val profileUserId: String = FIXTURE_USER_ID,
    val profileDateHeader: String? = FIXTURE_PROFILE_DATE_HEADER,
    val otherEndpointsDateHeader: String? = FIXTURE_OTHER_DATE_HEADER,
    val sources: List<FixtureSource> = defaultSources(),
    val mails: List<FixtureMail> = defaultMails(),
    val searchHits: List<FixtureSearchHit> = defaultSearchHits(),
    val facetsByField: Map<String, List<String>> = defaultFacets(),
    val storageByPath: Map<String, FixtureStorageObject> = defaultStorage(),
    val deletionEnabled: Boolean = true,
    val customOverride: ((RecordedRequest) -> MockResponse?)? = null,
    val profileOverride: ((RecordedRequest) -> MockResponse?)? = null,
    val sourcesOverride: ((RecordedRequest) -> MockResponse?)? = null,
    val sourcePageOverride: ((sourceId: String, RecordedRequest) -> MockResponse?)? = null,
    val detailOverride: ((mailId: String, RecordedRequest) -> MockResponse?)? = null,
    val deleteOverride: ((mailId: String, RecordedRequest) -> MockResponse?)? = null,
    val searchOverride: ((RecordedRequest) -> MockResponse?)? = null,
    val facetsOverride: ((RecordedRequest) -> MockResponse?)? = null,
    val storageOverride: ((storagePath: String, RecordedRequest) -> MockResponse?)? = null,
) {
    companion object {
        const val DEFAULT_SUBPATH_PREFIX = "/oa/api/v1"
        const val FIXTURE_USER_ID = "00000000-0000-4000-8000-000000000001"
        const val FIXTURE_SOURCE_1_ID = "11111111-1111-4111-8111-111111111111"
        const val FIXTURE_SOURCE_2_ID = "22222222-2222-4222-8222-222222222222"
        const val FIXTURE_TOKEN = "integration-fixture-api-key-v1"
        const val FIXTURE_P12_PASSWORD = "fixture-p12-password"
        const val FIXTURE_PROFILE_DATE_HEADER = "Tue, 8 Dec 2026 10:00:00 GMT"
        const val FIXTURE_OTHER_DATE_HEADER = "Mon, 7 Dec 2026 01:00:00 GMT"
        val FIXTURE_PROFILE_DATE: Instant = Instant.parse("2026-12-08T10:00:00Z")
        val FIXTURE_DEVICE_CLOCK: Instant = Instant.parse("2026-12-08T15:30:00Z")
        const val FIXTURE_SEARCH_TIMESTAMP_MILLIS = 1796727600000L // 2026-12-08T11:00:00Z
        const val FIXTURE_ATTACHMENT_PATH = "2026/12/08/att-report.bin"

        fun default(): ArchiveScenario = ArchiveScenario()

        fun defaultSources(): List<FixtureSource> = listOf(
            FixtureSource(id = FIXTURE_SOURCE_1_ID, name = "Primary Inbox", type = "imap"),
            FixtureSource(id = FIXTURE_SOURCE_2_ID, name = "Archive Vault", type = "google_workspace"),
        )

        fun defaultMails(): List<FixtureMail> {
            val att1Payload = defaultStorage().getValue(FIXTURE_ATTACHMENT_PATH).bytes
            val m1Mime = defaultFixtureMime(
                subject = "Quarterly Contract Summary",
                from = "alice@example.test",
                body = "Synthetic mail one body after baseline.",
            )
            val m2Mime = defaultFixtureMime(
                subject = "Operations Digest",
                from = "bob@example.test",
                body = "Synthetic mail two body after baseline.",
            )
            return listOf(
                FixtureMail(
                    id = "mail-0001",
                    ingestionSourceId = FIXTURE_SOURCE_1_ID,
                    subject = "Quarterly Contract Summary",
                    senderEmail = "alice@example.test",
                    senderName = "Alice Fixture",
                    recipients = listOf(
                        FixtureRecipient("reader@example.test", "Reader"),
                        FixtureRecipient("team@example.test", "Team"),
                    ),
                    sentAt = "2026-12-08T11:15:00.000Z",
                    archivedAt = "2026-12-08T11:16:00.000Z",
                    sizeBytes = m1Mime.size.toLong(),
                    storagePath = "2026/12/08/mail-0001.eml",
                    hasAttachments = true,
                    rawMimeBytes = m1Mime,
                    attachments = listOf(
                        FixtureRemoteAttachment(
                            id = "att-0001",
                            filename = "contract-report.bin",
                            mimeType = "application/octet-stream",
                            sizeBytes = att1Payload.size.toLong(),
                            storagePath = FIXTURE_ATTACHMENT_PATH,
                        ),
                    ),
                ),
                FixtureMail(
                    id = "mail-0002",
                    ingestionSourceId = FIXTURE_SOURCE_2_ID,
                    subject = "Operations Digest",
                    senderEmail = "bob@example.test",
                    senderName = "Bob Fixture",
                    recipients = listOf(FixtureRecipient("reader@example.test", "Reader")),
                    sentAt = "2026-12-08T12:00:00.000Z",
                    archivedAt = "2026-12-08T12:01:00.000Z",
                    sizeBytes = m2Mime.size.toLong(),
                    storagePath = "2026/12/08/mail-0002.eml",
                    hasAttachments = false,
                    rawMimeBytes = m2Mime,
                    attachments = emptyList(),
                ),
            )
        }

        fun defaultSearchHits(): List<FixtureSearchHit> = listOf(
            FixtureSearchHit(
                id = "mail-search-0001",
                ingestionSourceId = FIXTURE_SOURCE_1_ID,
                from = "alice@example.test",
                fromName = "Alice Fixture",
                to = listOf("reader@example.test"),
                subject = "Quarterly Contract Search Hit",
                timestampMillis = FIXTURE_SEARCH_TIMESTAMP_MILLIS,
                hasAttachments = null,
            ),
        )

        fun defaultFacets(): Map<String, List<String>> = mapOf(
            "mailboxes" to listOf("reader@example.test", "alerts@example.test"),
            "from" to listOf("alice@example.test", "bob@example.test"),
        )

        fun defaultStorage(): Map<String, FixtureStorageObject> = mapOf(
            FIXTURE_ATTACHMENT_PATH to FixtureStorageObject(
                bytes = ByteArray(12 * 1024) { index -> ((index * 31 + 7) and 0xFF).toByte() },
                contentType = "application/octet-stream",
                omitContentLength = false,
            ),
        )
    }
}

fun defaultFixtureMime(
    subject: String,
    from: String,
    body: String,
): ByteArray = buildString {
    append("From: <").append(from).append(">\r\n")
    append("To: <reader@example.test>\r\n")
    append("Date: Tue, 08 Dec 2026 11:15:00 +0000\r\n")
    append("Subject: ").append(subject).append("\r\n")
    append("MIME-Version: 1.0\r\n")
    append("Content-Type: text/plain; charset=UTF-8\r\n")
    append("\r\n")
    append(body)
    append("\r\n")
}.toByteArray(StandardCharsets.UTF_8)

/**
 * Repeatable local HTTPS / mTLS OpenArchiver test server backed by OkHttp [MockWebServer]
 * and [HandshakeCertificates]. Never reads real mailbox data or opens external connections.
 */
class LocalArchiveServer(
    val ca: HeldCertificate = defaultCa(),
    val serverCertificate: HeldCertificate = defaultServerCertificate(ca),
    val clientTrustCa: HeldCertificate = ca,
    private val http1Only: Boolean = false,
    initialScenario: ArchiveScenario = ArchiveScenario.default(),
) : Closeable {
    private val server = MockWebServer()
    private val activeScenario = AtomicReference(initialScenario)
    private val deletedMailIds = ConcurrentHashMap.newKeySet<String>()
    private val recorded = CopyOnWriteArrayList<RecordedRequest>()
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    fun start(requireClientCertificate: Boolean) {
        check(started.compareAndSet(false, true)) { "LocalArchiveServer already started" }
        val serverTls = HandshakeCertificates.Builder()
            .heldCertificate(serverCertificate, ca.certificate)
            .addTrustedCertificate(clientTrustCa.certificate)
            .build()
        if (http1Only) {
            server.protocols = listOf(Protocol.HTTP_1_1)
        }
        val socketFactory = if (requireClientCertificate) {
            // Enforce TLS 1.2 for mTLS so client-cert rejection occurs synchronously during handshake
            // and delivers an SSLException alert instead of a post-handshake TLS 1.3 TCP close race.
            Tls12ServerSocketFactory(serverTls.sslSocketFactory())
        } else {
            serverTls.sslSocketFactory()
        }
        server.useHttps(socketFactory, false)
        if (requireClientCertificate) {
            server.requireClientAuth()
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                recorded += request
                return route(request, activeScenario.get())
            }
        }
        server.start(InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1)), 0)
    }

    fun enqueueScenario(scenario: ArchiveScenario) {
        deletedMailIds.clear()
        activeScenario.set(scenario)
    }

    fun requests(): List<RecordedRequest> = recorded.toList()

    fun clearRequests() {
        recorded.clear()
    }

    val port: Int
        get() = server.port

    fun apiBaseUrl(subpath: String = ArchiveScenario.DEFAULT_SUBPATH_PREFIX + "/"): HttpUrl =
        server.url(subpath).newBuilder().host("localhost").build()

    fun rawAddress(subpath: String = "/oa"): String = "https://localhost:${server.port}$subpath"

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (started.get()) {
            runCatching { server.shutdown() }
        }
    }

    private fun route(request: RecordedRequest, scenario: ArchiveScenario): MockResponse {
        scenario.customOverride?.invoke(request)?.let { return it }

        val method = request.method
        if (method != "GET" && method != "DELETE") {
            return jsonResponse("""{"message":"Method not allowed"}""", 405)
        }

        val expectedKey = scenario.expectedApiKey
        if (expectedKey != null) {
            val suppliedKey = request.getHeader("X-API-Key")
            if (suppliedKey != expectedKey || request.getHeader("Authorization") != null) {
                return jsonResponse("""{"message":"Unauthorized"}""", 401)
            }
        }

        val url = request.requestUrl ?: return jsonResponse("""{"message":"Bad request"}""", 400)
        val prefixSegments = scenario.subpathPrefix
            .split('/')
            .filter { it.isNotEmpty() }
        val pathSegments = url.pathSegments.dropLastWhile { it.isEmpty() }
        if (pathSegments.size <= prefixSegments.size ||
            pathSegments.subList(0, prefixSegments.size) != prefixSegments
        ) {
            return jsonResponse("""{"message":"Not found"}""", 404)
        }
        val rel = pathSegments.subList(prefixSegments.size, pathSegments.size)

        if (method == "DELETE") {
            return if (rel.size == 2 && rel[0] == "archived-emails") {
                val mailId = rel[1]
                scenario.deleteOverride?.invoke(mailId, request)
                    ?: buildDeleteResponse(scenario, mailId)
            } else {
                jsonResponse("""{"message":"Method not allowed"}""", 405)
            }
        }

        return when {
            rel == listOf("users", "profile") -> {
                scenario.profileOverride?.invoke(request) ?: buildProfileResponse(scenario)
            }
            rel == listOf("ingestion-sources") -> {
                scenario.sourcesOverride?.invoke(request) ?: buildSourcesResponse(scenario)
            }
            rel.size == 3 && rel[0] == "archived-emails" && rel[1] == "ingestion-source" -> {
                val sourceId = rel[2]
                scenario.sourcePageOverride?.invoke(sourceId, request)
                    ?: buildSourcePageResponse(scenario, sourceId, url)
            }
            rel.size == 2 && rel[0] == "archived-emails" -> {
                val mailId = rel[1]
                scenario.detailOverride?.invoke(mailId, request)
                    ?: buildDetailResponse(scenario, mailId)
            }
            rel == listOf("search") -> {
                scenario.searchOverride?.invoke(request) ?: buildSearchResponse(scenario, url)
            }
            rel == listOf("search", "facets") -> {
                scenario.facetsOverride?.invoke(request) ?: buildFacetsResponse(scenario, url)
            }
            rel == listOf("storage", "download") -> {
                val storagePath = url.queryParameter("path").orEmpty()
                scenario.storageOverride?.invoke(storagePath, request)
                    ?: buildStorageResponse(scenario, storagePath)
            }
            else -> jsonResponse("""{"message":"Not found"}""", 404)
        }
    }

    private fun buildProfileResponse(scenario: ArchiveScenario): MockResponse {
        val body = writeJson {
            beginObject()
            name("id").value(scenario.profileUserId)
            endObject()
        }
        return jsonResponse(body).apply {
            scenario.profileDateHeader?.let { setHeader("Date", it) }
        }
    }

    private fun buildSourcesResponse(scenario: ArchiveScenario): MockResponse {
        val body = writeJson {
            beginArray()
            for (source in scenario.sources) {
                beginObject()
                name("id").value(source.id)
                name("name").value(source.name)
                name("type").value(source.type)
                endObject()
            }
            endArray()
        }
        return jsonResponse(body).apply {
            scenario.otherEndpointsDateHeader?.let { setHeader("Date", it) }
        }
    }

    private fun buildSourcePageResponse(
        scenario: ArchiveScenario,
        sourceId: String,
        url: HttpUrl,
    ): MockResponse {
        val page = url.queryParameter("page")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val limit = url.queryParameter("limit")?.toIntOrNull()?.coerceIn(1, 100) ?: 50
        val allForSource = scenario.mails.filter {
            it.ingestionSourceId == sourceId && it.id !in deletedMailIds
        }
        val fromIndex = ((page - 1) * limit).coerceAtMost(allForSource.size)
        val toIndex = (fromIndex + limit).coerceAtMost(allForSource.size)
        val slice = allForSource.subList(fromIndex, toIndex)

        val body = writeJson {
            beginObject()
            name("items")
            beginArray()
            for (mail in slice) {
                beginObject()
                name("id").value(mail.id)
                name("ingestionSourceId").value(mail.ingestionSourceId)
                mail.subject?.let { name("subject").value(it) }
                mail.senderEmail?.let { name("senderEmail").value(it) }
                mail.senderName?.let { name("senderName").value(it) }
                name("recipients")
                beginArray()
                for (recipient in mail.recipients) {
                    beginObject()
                    recipient.email?.let { name("email").value(it) }
                    recipient.name?.let { name("name").value(it) }
                    endObject()
                }
                endArray()
                mail.sentAt?.let { name("sentAt").value(it) }
                mail.archivedAt?.let { name("archivedAt").value(it) }
                mail.sizeBytes?.let { name("sizeBytes").value(it) }
                mail.storagePath?.let { name("storagePath").value(it) }
                mail.hasAttachments?.let { name("hasAttachments").value(it) }
                endObject()
            }
            endArray()
            name("total").value(allForSource.size)
            name("page").value(page)
            name("limit").value(limit)
            endObject()
        }
        return jsonResponse(body)
    }

    private fun buildDetailResponse(scenario: ArchiveScenario, mailId: String): MockResponse {
        val mail = scenario.mails.firstOrNull { it.id == mailId && it.id !in deletedMailIds }
            ?: return jsonResponse("""{"message":"Email not found"}""", 404)
        val body = writeJson {
            beginObject()
            name("id").value(mail.id)
            name("ingestionSourceId").value(mail.ingestionSourceId)
            mail.subject?.let { name("subject").value(it) }
            mail.senderEmail?.let { name("senderEmail").value(it) }
            mail.senderName?.let { name("senderName").value(it) }
            name("recipients")
            beginArray()
            for (recipient in mail.recipients) {
                beginObject()
                recipient.email?.let { name("email").value(it) }
                recipient.name?.let { name("name").value(it) }
                endObject()
            }
            endArray()
            mail.sentAt?.let { name("sentAt").value(it) }
            mail.archivedAt?.let { name("archivedAt").value(it) }
            mail.sizeBytes?.let { name("sizeBytes").value(it) }
            mail.storagePath?.let { name("storagePath").value(it) }
            mail.hasAttachments?.let { name("hasAttachments").value(it) }
            name("attachments")
            beginArray()
            for (attachment in mail.attachments) {
                beginObject()
                name("id").value(attachment.id)
                name("filename").value(attachment.filename)
                attachment.mimeType?.let { name("mimeType").value(it) }
                attachment.sizeBytes?.let { name("sizeBytes").value(it) }
                name("storagePath").value(attachment.storagePath)
                endObject()
            }
            endArray()
            name("raw")
            beginObject()
            name("type").value("Buffer")
            name("data")
            beginArray()
            for (b in mail.rawMimeBytes) {
                value(b.toInt() and 0xFF)
            }
            endArray()
            endObject()
            if (mail.includeReadAudit) {
                name("audit")
                beginObject()
                name("event").value("READ")
                endObject()
            }
            endObject()
        }
        return jsonResponse(body)
    }

    private fun buildDeleteResponse(scenario: ArchiveScenario, mailId: String): MockResponse {
        if (!scenario.deletionEnabled) {
            return jsonResponse("""{"message":"Deletion is disabled on this server"}""", 400)
        }
        val exists = scenario.mails.any { it.id == mailId } && mailId !in deletedMailIds
        if (!exists) {
            return jsonResponse("""{"message":"Email not found"}""", 404)
        }
        deletedMailIds += mailId
        return MockResponse().setResponseCode(204)
    }

    private fun buildSearchResponse(scenario: ArchiveScenario, url: HttpUrl): MockResponse {
        val page = url.queryParameter("page")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val limit = url.queryParameter("limit")?.toIntOrNull()?.coerceIn(1, 100) ?: 50
        val keywords = url.queryParameter("keywords")?.trim().orEmpty()
        val sourceFilter = url.queryParameter("sources")
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        val matching = scenario.searchHits.filter { hit ->
            val keywordOk = keywords.isEmpty() ||
                (hit.subject?.contains(keywords, ignoreCase = true) == true) ||
                (hit.from?.contains(keywords, ignoreCase = true) == true)
            val sourceOk = sourceFilter.isEmpty() || hit.ingestionSourceId in sourceFilter
            keywordOk && sourceOk
        }
        val fromIndex = ((page - 1) * limit).coerceAtMost(matching.size)
        val toIndex = (fromIndex + limit).coerceAtMost(matching.size)
        val slice = matching.subList(fromIndex, toIndex)
        val totalPages = if (matching.isEmpty()) 0 else ((matching.size + limit - 1) / limit)

        val body = writeJson {
            beginObject()
            name("hits")
            beginArray()
            for (hit in slice) {
                beginObject()
                name("id").value(hit.id)
                name("ingestionSourceId").value(hit.ingestionSourceId)
                hit.userEmail?.let { name("userEmail").value(it) }
                hit.from?.let { name("from").value(it) }
                hit.fromName?.let { name("fromName").value(it) }
                name("to")
                beginArray()
                hit.to.forEach { value(it) }
                endArray()
                name("cc")
                beginArray()
                hit.cc.forEach { value(it) }
                endArray()
                name("bcc")
                beginArray()
                hit.bcc.forEach { value(it) }
                endArray()
                hit.subject?.let { name("subject").value(it) }
                hit.timestampMillis?.let { name("timestamp").value(it) }
                hit.hasAttachments?.let { name("hasAttachments").value(it) }
                endObject()
            }
            endArray()
            name("total").value(matching.size)
            name("page").value(page)
            name("limit").value(limit)
            name("totalPages").value(totalPages)
            name("processingTimeMs").value(2)
            endObject()
        }
        return jsonResponse(body).apply {
            scenario.otherEndpointsDateHeader?.let { setHeader("Date", it) }
        }
    }

    private fun buildFacetsResponse(scenario: ArchiveScenario, url: HttpUrl): MockResponse {
        val field = url.queryParameter("field").orEmpty()
        val query = url.queryParameter("query").orEmpty()
        val values = scenario.facetsByField[field]
            .orEmpty()
            .filter { query.isEmpty() || it.contains(query, ignoreCase = true) }
        val body = writeJson {
            beginObject()
            name("values")
            beginArray()
            values.forEach { value(it) }
            endArray()
            endObject()
        }
        return jsonResponse(body)
    }

    private fun buildStorageResponse(scenario: ArchiveScenario, storagePath: String): MockResponse {
        val obj = scenario.storageByPath[storagePath]
            ?: return MockResponse()
                .setResponseCode(404)
                .setHeader("Content-Type", "text/plain; charset=utf-8")
                .setBody("Storage object not found")
        val response = MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", obj.contentType)
        if (obj.omitContentLength) {
            response.setChunkedBody(Buffer().write(obj.bytes), obj.chunkSize)
        } else {
            response.setBody(Buffer().write(obj.bytes))
        }
        return response
    }

    companion object {
        fun defaultCa(commonName: String = "oa-integration-test-ca"): HeldCertificate =
            HeldCertificate.Builder()
                .commonName(commonName)
                .certificateAuthority(1)
                .build()

        fun defaultServerCertificate(
            ca: HeldCertificate,
            commonName: String = "localhost",
            sans: List<String> = listOf("localhost", "127.0.0.1"),
            notBeforeMillis: Long? = null,
            notAfterMillis: Long? = null,
        ): HeldCertificate = HeldCertificate.Builder()
            .commonName(commonName)
            .apply {
                sans.forEach { addSubjectAlternativeName(it) }
                if (notBeforeMillis != null && notAfterMillis != null) {
                    validityInterval(notBeforeMillis, notAfterMillis)
                }
            }
            .signedBy(ca)
            .build()

        fun jsonResponse(body: String, code: Int = 200): MockResponse =
            MockResponse()
                .setResponseCode(code)
                .setHeader("Content-Type", "application/json; charset=utf-8")
                .setBody(body)

        fun htmlResponse(body: String, code: Int = 403): MockResponse =
            MockResponse()
                .setResponseCode(code)
                .setHeader("Content-Type", "text/html; charset=utf-8")
                .setBody(body)

        private fun writeJson(block: JsonWriter.() -> Unit): String {
            val buffer = Buffer()
            JsonWriter.of(buffer).use { writer ->
                writer.block()
            }
            return buffer.readUtf8()
        }
    }
}

/**
 * Generates synthetic clientAuth X.509 leaves and PKCS#12 bundles signed by a test CA.
 * Only exists in androidTest; production code never uses custom CAs or generated fixtures.
 */
object IntegrationCertificates {
    private val provider = BouncyCastleProvider()

    data class ClientEntry(
        val keyPair: KeyPair,
        val chain: List<X509Certificate>,
    ) {
        val leaf: X509Certificate get() = chain.first()
    }

    fun clientAuthLeaf(
        issuer: HeldCertificate,
        commonName: String = "fixture-client",
        notBeforeMillis: Long = System.currentTimeMillis() - 60_000L,
        notAfterMillis: Long = System.currentTimeMillis() + 3_600_000L,
        rsa: Boolean = false,
        ekuOid: String? = "1.3.6.1.5.5.7.3.2",
        includeIssuerInChain: Boolean = true,
    ): ClientEntry {
        val pair = KeyPairGenerator.getInstance(if (rsa) "RSA" else "EC").apply {
            initialize(if (rsa) 2048 else 256)
        }.generateKeyPair()
        val builder = JcaX509v3CertificateBuilder(
            issuer.certificate.subjectX500Principal,
            BigInteger(128, SecureRandom()),
            Date(notBeforeMillis),
            Date(notAfterMillis),
            X500Principal("CN=$commonName"),
            pair.public,
        )
            .addExtension(Extension.basicConstraints, true, BasicConstraints(false))
            .addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature))
            .addExtension(
                Extension.authorityKeyIdentifier,
                false,
                JcaX509ExtensionUtils().createAuthorityKeyIdentifier(issuer.keyPair.public),
            )
        if (ekuOid != null) {
            builder.addExtension(
                Extension.extendedKeyUsage,
                false,
                ExtendedKeyUsage(KeyPurposeId.getInstance(ASN1ObjectIdentifier(ekuOid))),
            )
        }
        val signAlg = if (issuer.keyPair.private.algorithm == "RSA") "SHA256withRSA" else "SHA256withECDSA"
        val signer = JcaContentSignerBuilder(signAlg).setProvider(provider).build(issuer.keyPair.private)
        val leafCert = JcaX509CertificateConverter().setProvider(provider).getCertificate(builder.build(signer))
        val chain = if (includeIssuerInChain) listOf(leafCert, issuer.certificate) else listOf(leafCert)
        return ClientEntry(pair, chain)
    }

    fun pkcs12(
        vararg entries: Pair<String, ClientEntry>,
        password: String = ArchiveScenario.FIXTURE_P12_PASSWORD,
        certificateOnly: X509Certificate? = null,
    ): ByteArray {
        val chars = password.toCharArray()
        try {
            val store = KeyStore.getInstance("PKCS12", provider).apply { load(null, chars) }
            entries.forEach { (alias, entry) ->
                store.setKeyEntry(alias, entry.keyPair.private, chars, entry.chain.toTypedArray())
            }
            if (certificateOnly != null) {
                store.setCertificateEntry("cert-only", certificateOnly)
            }
            return ByteArrayOutputStream().use { out ->
                store.store(out, chars)
                out.toByteArray()
            }
        } finally {
            chars.fill('\u0000')
        }
    }
}

/**
 * Test-only OkHttpClient builder that wraps production [ApiClientFactory.create] verbatim
 * and injects ONLY the local test CA TrustManager + loopback DNS so production TrustManager
 * code remains completely untouched.
 */
object IntegrationClientFactory {
    val loopbackOnlyDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = when (hostname.lowercase()) {
            "localhost", "127.0.0.1" -> listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
            else -> throw UnknownHostException("Blocked non-local host in integration test: $hostname")
        }
    }

    fun createWithTestCa(
        base: HttpUrl,
        token: () -> String,
        tls: TlsIdentity?,
        trustedCa: HeldCertificate,
        callTimeoutSeconds: Long? = 60L,
    ): OkHttpClient {
        val productionClient = ApiClientFactory.create(base, token, tls, callTimeoutSeconds)
        val trust = HandshakeCertificates.Builder()
            .addTrustedCertificate(trustedCa.certificate)
            .build()
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(tls?.keyManagers(), arrayOf(trust.trustManager), null)
        }
        return productionClient.newBuilder()
            .sslSocketFactory(sslContext.socketFactory, trust.trustManager)
            .dns(loopbackOnlyDns)
            .build()
    }

    fun createWithProductionTrust(
        base: HttpUrl,
        token: () -> String,
        tls: TlsIdentity?,
        callTimeoutSeconds: Long? = 60L,
    ): OkHttpClient = ApiClientFactory.create(base, token, tls, callTimeoutSeconds)
        .newBuilder()
        .dns(loopbackOnlyDns)
        .build()
}

/**
 * Real-backed [AppDependencies] container for instrumentation integration tests.
 * Uses real 01–06 implementations (Keystore vault, SQLCipher DBs, P12 importer, ConnectionVerifier,
 * SessionNetwork, OpenArchiverApi, MailRepository, SearchRepository, BodyRepository,
 * AttachmentRepository, PrefetchRunner, ReadStateStore, ResourceWithdrawalExecutor), injecting the
 * test CA ONLY through the test OkHttpClient factory.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class IntegrationAppDependencies(
    private val trustedCa: HeldCertificate?,
    val clock: Clock = Clock.fixed(ArchiveScenario.FIXTURE_DEVICE_CLOCK, ZoneOffset.UTC),
    private val customClientFactory: ((HttpUrl, () -> String, TlsIdentity?, Long?) -> OkHttpClient)? = null,
    tag: String = "integration",
) : AppDependencies, Closeable {
    private val baseContext: Context = ApplicationProvider.getApplicationContext()
    private val isolationId: String = "$tag-${UUID.randomUUID()}"
    val rootDir: File = File(baseContext.noBackupFilesDir, isolationId)
    val context: Context = object : ContextWrapper(baseContext) {
        override fun getNoBackupFilesDir(): File = rootDir
        override fun getPackageName(): String = "${baseContext.packageName}.$isolationId"
    }

    val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val sessionRuntime: SessionRuntime = SessionRuntime()
    val vault: CredentialVault = CredentialVault(context)
    private val records: VaultRecords = VaultRecords(vault)
    val databaseFactory: DatabaseFactory = DatabaseFactory(context, vault)
    val downloadCoordinator: DownloadCoordinator = DownloadCoordinator(DownloadCoordinator.DEFAULT_MAX_DOWNLOADS)
    private val trackedClients = CopyOnWriteArrayList<OkHttpClient>()
    private val closed = AtomicBoolean(false)

    private fun buildClient(
        base: HttpUrl,
        token: () -> String,
        tls: TlsIdentity?,
        callTimeoutSeconds: Long?,
    ): OkHttpClient {
        val client = when {
            customClientFactory != null -> customClientFactory.invoke(base, token, tls, callTimeoutSeconds)
            trustedCa != null -> IntegrationClientFactory.createWithTestCa(base, token, tls, trustedCa, callTimeoutSeconds)
            else -> IntegrationClientFactory.createWithProductionTrust(base, token, tls, callTimeoutSeconds)
        }
        trackedClients += client
        return client
    }

    val storageRuntime: IdentityStorageRuntime = IdentityStorageRuntime(
        noBackupFilesDir = context.noBackupFilesDir,
        databaseFactory = databaseFactory,
        vault = vault,
        sessionRuntime = sessionRuntime,
        onCancelWork = { identity ->
            shareLeaseStore.revokeIdentity(identity)
            externalImageLoader.closeIdentitySessions(identity)
            downloadCoordinator.cancelIdentity(identity)
        },
        onCancelRecoveryWork = { identity ->
            shareLeaseStore.revokeIdentity(identity)
            externalImageLoader.closeIdentitySessions(identity)
            downloadCoordinator.cancelIdentity(identity)
        },
    )

    override val shareLeaseStore: DefaultShareLeaseStore = DefaultShareLeaseStore(
        context = context,
        currentStamp = { sessionRuntime.current.value ?: throw StaleSessionException() },
        storageHandleFor = storageRuntime::getOrOpen,
    )

    private val suppressedImageEpochs = MutableStateFlow<Map<IdentityKey, Long>>(emptyMap())
    private val allowedExternalImageSenders: Flow<Set<String>> = combine(
        sessionRuntime.current,
        suppressedImageEpochs,
    ) { stamp, suppressed ->
        if (stamp == null || stamp.epoch <= (suppressed[stamp.identity] ?: 0L)) null else stamp
    }.distinctUntilChanged().flatMapLatest { stamp ->
        if (stamp == null) {
            flowOf(emptySet())
        } else {
            flow {
                val handle = runCatching { storageRuntime.getOrOpen(stamp.identity) }.getOrNull()
                if (handle == null || sessionRuntime.current.value != stamp) {
                    emit(emptySet())
                } else {
                    emitAll(
                        DefaultImagePermissionStore(stamp.identity, handle.userStateDatabase)
                            .allowed
                            .catch { emit(emptySet()) },
                    )
                }
            }
        }
    }

    override val externalImagePolicy: ExternalImagePolicy = ExternalImagePolicy(
        allowedSendersFlow = allowedExternalImageSenders,
        scope = applicationScope,
    )

    val externalImageLoader: ExternalImageLoader = ExternalImageLoader(
        policy = externalImagePolicy,
        downloadCoordinator = downloadCoordinator,
        stampProvider = { sessionRuntime.current.value ?: throw StaleSessionException() },
    )

    val sessionNetwork: SessionNetwork = SessionNetwork(
        runtime = sessionRuntime,
        records = records,
        applicationScope = applicationScope,
        createClient = { base, token, tls -> buildClient(base, token, tls, callTimeoutSeconds = null) },
    )

    val openArchiverApi: OpenArchiverApi = DefaultOpenArchiverApi(sessionNetwork, clock)
    val remoteContentSource: RemoteContentSource = RemoteContentSource(sessionNetwork, clock)
    val resourceAccessPolicy: ResourceAccessPolicy = ResourceAccessPolicy()

    override val mailRepository: MailRepository = DefaultMailRepository(
        api = openArchiverApi,
        remoteContentSource = remoteContentSource,
        downloadCoordinator = downloadCoordinator,
        currentStamp = { sessionRuntime.current.value ?: throw StaleSessionException() },
        storageHandleFor = storageRuntime::getOrOpen,
        clockMillis = { clock.millis() },
        onInvalidateDeletedMails = { identity, deletedIds ->
            for (mailId in deletedIds) {
                val key = MailKey(identity, mailId)
                shareLeaseStore.revokeMail(key)
                externalImageLoader.closeMailSessions(key)
            }
        },
    )

    override val searchRepository: SearchRepository = DefaultSearchRepository(
        api = openArchiverApi,
        currentStamp = { sessionRuntime.current.value ?: throw StaleSessionException() },
        cacheManagerFor = { identity -> storageRuntime.getOrOpen(identity).cacheManager },
        clockMillis = { clock.millis() },
    )

    override val bodyRepository: BodyRepository = DefaultBodyRepository(
        mailRepository = mailRepository,
        currentStamp = { sessionRuntime.current.value ?: throw StaleSessionException() },
        storageHandleFor = storageRuntime::getOrOpen,
        htmlSanitizer = HtmlSanitizer(),
    )

    override val attachmentRepository: AttachmentRepository = DefaultAttachmentRepository(
        remoteContentSource = remoteContentSource,
        downloadCoordinator = downloadCoordinator,
        currentStamp = { sessionRuntime.current.value ?: throw StaleSessionException() },
        storageHandleFor = storageRuntime::getOrOpen,
    )

    override val attachmentExporter: AttachmentExporter = DefaultAttachmentExporter(
        contentResolver = context.contentResolver,
        remoteContentSource = remoteContentSource,
        downloadCoordinator = downloadCoordinator,
        currentStamp = { sessionRuntime.current.value ?: throw StaleSessionException() },
        storageHandleFor = storageRuntime::getOrOpen,
    )

    val triggeredPrefetchReasons = CopyOnWriteArrayList<TriggerReason>()
    override val prefetchScheduler: PrefetchScheduler = object : PrefetchScheduler {
        override suspend fun reconcile(stamp: SessionStamp, settings: SettingsSnapshot) = Unit
        override suspend fun trigger(stamp: SessionStamp, reason: TriggerReason) {
            triggeredPrefetchReasons += reason
        }
        override suspend fun cancel(identity: IdentityKey) = Unit
    }

    private val externalImageLifecycle = object : IdentityLifecycle.Participant {
        override suspend fun stop(identity: IdentityKey) {
            val epoch = sessionRuntime.current.value?.takeIf { it.identity == identity }?.epoch
            if (epoch != null) {
                suppressedImageEpochs.update { map -> map + (identity to maxOf(map[identity] ?: 0L, epoch)) }
            }
            externalImageLoader.closeIdentitySessions(identity)
        }
        override suspend fun stopAndPurge(identity: IdentityKey) = stop(identity)
        override suspend fun stopAll() = externalImageLoader.closeAllSessions()
        override suspend fun stopAndPurgeAll() = stopAll()
    }

    private val identityLifecycle = IdentityLifecycle(
        listOf(
            shareLeaseStore,
            externalImageLifecycle,
            downloadCoordinator,
            sessionNetwork,
            storageRuntime,
        ),
    )

    val connectionVerifier: ConnectionVerifier = ConnectionVerifier(clock) { base, token, tls ->
        buildClient(base, token, tls, callTimeoutSeconds = 30L)
    }

    private val trackedConnections = SavedConnectionTracker(
        DefaultConnectionRepository(
            records = records,
            runtime = sessionRuntime,
            lifecycle = identityLifecycle,
            network = sessionNetwork,
            coordinator = ConnectionCoordinator(applicationScope),
            verify = connectionVerifier::verify,
        ),
    )

    override val connectionRepository: ConnectionRepository = trackedConnections
    override val currentSession: StateFlow<SessionStamp?> = sessionRuntime.current

    val networkState = MutableStateFlow(
        NetworkSnapshot(
            connected = true,
            validated = true,
            wifi = true,
            metered = false,
        ),
    )
    override val networkEligibilityProvider: NetworkEligibilityProvider = object : NetworkEligibilityProvider {
        override fun currentSnapshot(): NetworkSnapshot = networkState.value
        override fun observe(): Flow<NetworkSnapshot> = networkState
    }

    private val identityServicesMutex = Mutex()
    private var identityServicesCache: Pair<IdentityStorageHandle, ContainerIdentityServices>? = null

    override suspend fun startSession(triggerAppStart: Boolean): SessionStamp? {
        val saved = connectionRepository.restore() ?: return null
        val stamp = sessionRuntime.current.value?.takeIf { it.identity == saved.identity } ?: return null
        storageRuntime.getOrOpen(saved.identity).recovery.reconcile(saved.identity)
        if (triggerAppStart) {
            prefetchScheduler.trigger(stamp, TriggerReason.APP_START)
        }
        return stamp
    }

    override suspend fun identityServices(identity: IdentityKey): IdentityServices {
        return identityServicesMutex.withLock {
            val saved = trackedConnections.saved.value?.takeIf { it.identity == identity }
                ?: throw StaleSessionException()
            val handle = storageRuntime.getOrOpen(identity)
            identityServicesCache
                ?.takeIf { (cachedHandle, services) ->
                    cachedHandle === handle &&
                        services.identity == identity &&
                        services.baseline == saved.baseline
                }
                ?.second
                ?: ContainerIdentityServices(
                    identity = identity,
                    baseline = saved.baseline,
                    handle = handle,
                    api = openArchiverApi,
                    currentStamp = { sessionRuntime.current.value },
                ).also { identityServicesCache = handle to it }
        }
    }

    override suspend fun openReadingSession(key: MailKey): ReadingSession {
        val services = identityServices(key.identity)
        return ReadingSession.openForeground(
            key = key,
            bodyRepository = bodyRepository,
            readStateStore = services.readStateStore,
            storageHandleFor = storageRuntime::getOrOpen,
            currentStamp = { sessionRuntime.current.value ?: throw StaleSessionException() },
            externalImageLoader = externalImageLoader,
        )
    }

    fun createPrefetchRunner(
        networkSnapshot: NetworkSnapshot = NetworkSnapshot(
            connected = true,
            validated = true,
            wifi = true,
            metered = false,
        ),
        deviceConditions: DeviceConditions = DeviceConditions(
            batteryNotLow = true,
            storageNotLow = true,
        ),
        runnerClock: Clock = clock,
    ): PrefetchRunner = PrefetchRunner(
        api = openArchiverApi,
        bodyRepository = bodyRepository,
        storageHandleFor = storageRuntime::getOrOpen,
        currentStamp = { sessionRuntime.current.value },
        networkProvider = object : NetworkEligibilityProvider {
            override fun currentSnapshot(): NetworkSnapshot = networkSnapshot
            override fun observe(): Flow<NetworkSnapshot> = flowOf(networkSnapshot)
        },
        deviceConditionsProvider = object : DeviceConditionsProvider {
            override fun currentConditions(): DeviceConditions = deviceConditions
        },
        clock = runnerClock,
        persistentEpochFor = sessionNetwork::persistentSessionEpoch,
    )

    suspend fun resourceWithdrawalExecutorFor(identity: IdentityKey): ResourceWithdrawalExecutor {
        val handle = storageRuntime.getOrOpen(identity)
        return ResourceWithdrawalExecutor(
            cacheManager = handle.cacheManager,
            objectStore = handle.objectStore,
            downloadCoordinator = downloadCoordinator,
            policy = resourceAccessPolicy,
            onInvalidatePins = { key ->
                shareLeaseStore.revokeMail(key)
                externalImageLoader.closeMailSessions(key)
            },
            onInvalidateAttachment = { key, _ ->
                shareLeaseStore.revokeMail(key)
            },
        )
    }

    suspend fun connectAndCommit(
        rawBaseUrl: String,
        token: String = ArchiveScenario.FIXTURE_TOKEN,
        p12Bytes: ByteArray? = null,
        p12Password: String = ArchiveScenario.FIXTURE_P12_PASSWORD,
        alias: String? = null,
        confirmIdentityChange: Boolean = false,
    ): Pair<SavedConnection, SessionStamp> {
        val draft = connectionRepository.createDraft(rawBaseUrl, token)
        if (p12Bytes != null) {
            val chosenAlias = alias ?: connectionRepository
                .inspectPkcs12(draft.handle.id, p12Bytes.inputStream(), p12Password.toCharArray())
                .single()
                .alias
            connectionRepository.importPkcs12(
                draft.handle.id,
                p12Bytes.inputStream(),
                p12Password.toCharArray(),
                chosenAlias,
            )
        }
        val verified = connectionRepository.test(draft.handle.id)
        val saved = connectionRepository.commit(verified, confirmIdentityChange)
        val stamp = requireNotNull(currentSession.value) { "Session must be active after commit" }
        return saved to stamp
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runBlocking {
            runCatching { identityLifecycle.stopAll() }
            runCatching { applicationScope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { sessionRuntime.barrier { sessionRuntime.invalidateLocked() } }
        }
        trackedClients.forEach { client ->
            runCatching {
                client.dispatcher.cancelAll()
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdownNow()
            }
        }
        trackedClients.clear()
        runCatching {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val alias = "${context.packageName}.credentials.v1"
            if (store.containsAlias(alias)) {
                store.deleteEntry(alias)
            }
        }
        rootDir.deleteRecursively()
    }
}

private class Tls12ServerSocketFactory(
    private val delegate: SSLSocketFactory,
) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(): Socket = configure(delegate.createSocket())

    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
        configure(delegate.createSocket(s, host, port, autoClose))

    override fun createSocket(host: String, port: Int): Socket =
        configure(delegate.createSocket(host, port))

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        configure(delegate.createSocket(host, port, localHost, localPort))

    override fun createSocket(host: InetAddress, port: Int): Socket =
        configure(delegate.createSocket(host, port))

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int,
    ): Socket = configure(delegate.createSocket(address, port, localAddress, localPort))

    private fun configure(socket: Socket): Socket {
        if (socket is SSLSocket) {
            socket.enabledProtocols = arrayOf("TLSv1.2")
        }
        return socket
    }
}
