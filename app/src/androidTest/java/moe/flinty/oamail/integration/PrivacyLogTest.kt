package moe.flinty.oamail.integration

import android.content.Context
import android.content.ContextWrapper
import android.util.Base64
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.attachment.AttachmentExceedsCacheLimitException
import moe.flinty.oamail.attachment.AttachmentProvider
import moe.flinty.oamail.attachment.DefaultAttachmentExporter
import moe.flinty.oamail.attachment.DefaultAttachmentRepository
import moe.flinty.oamail.attachment.DefaultShareLeaseStore
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.DatabaseFactory
import moe.flinty.oamail.cache.IdentityStorageRuntime
import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.cache.MailEntity
import moe.flinty.oamail.connection.ApiClientFactory
import moe.flinty.oamail.connection.CONNECTION_POINTER
import moe.flinty.oamail.connection.Capability
import moe.flinty.oamail.connection.ConnectionCapabilities
import moe.flinty.oamail.connection.ConnectionCoordinator
import moe.flinty.oamail.connection.ConnectionVerifier
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.DefaultConnectionRepository
import moe.flinty.oamail.connection.IdentityLifecycle
import moe.flinty.oamail.connection.Pkcs12ImportException
import moe.flinty.oamail.connection.Pkcs12Importer
import moe.flinty.oamail.connection.SessionNetwork
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.connection.TestCertificates
import moe.flinty.oamail.connection.VaultRecords
import moe.flinty.oamail.connection.VerifiedConnection
import moe.flinty.oamail.connection.normalizeApiBase
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.mail.ContentLimits
import moe.flinty.oamail.mail.DefaultOpenArchiverApi
import moe.flinty.oamail.mail.DetailStreamDecoder
import moe.flinty.oamail.mail.DownloadCoordinator
import moe.flinty.oamail.mail.FetchedMime
import moe.flinty.oamail.mail.InvalidBufferException
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.MailRepository
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.MailWindow
import moe.flinty.oamail.mail.MetadataCompleteness
import moe.flinty.oamail.mail.MetadataDecoder
import moe.flinty.oamail.mail.RemoteAttachment
import moe.flinty.oamail.mail.RemoteContentSource
import moe.flinty.oamail.mail.SearchQuery
import moe.flinty.oamail.mail.toUrl
import moe.flinty.oamail.reader.AttachmentRef
import moe.flinty.oamail.reader.BodyResourceRouter
import moe.flinty.oamail.reader.BodySession
import moe.flinty.oamail.reader.DefaultBodyRepository
import moe.flinty.oamail.reader.ExternalImageLoader
import moe.flinty.oamail.reader.ExternalImagePolicy
import moe.flinty.oamail.reader.HtmlComplexityLimitException
import moe.flinty.oamail.reader.HtmlSanitizer
import moe.flinty.oamail.reader.ImageBlockReason
import moe.flinty.oamail.reader.ImageResult
import moe.flinty.oamail.reader.MimeLimitException
import moe.flinty.oamail.reader.MimeParser
import moe.flinty.oamail.reader.UnsupportedMimeCharsetException
import moe.flinty.oamail.state.CachePolicyEntity
import moe.flinty.oamail.state.DefaultImagePermissionStore
import moe.flinty.oamail.state.DefaultReadStateStore
import moe.flinty.oamail.ui.toUiError
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PrivacyLogTest {
    private lateinit var baseContext: Context
    private lateinit var isolatedContext: Context
    private lateinit var tempRoot: File
    private lateinit var vault: CredentialVault
    private lateinit var databaseFactory: DatabaseFactory
    private lateinit var sessionRuntime: SessionRuntime
    private lateinit var storageRuntime: IdentityStorageRuntime
    private val keyAliases = mutableListOf<String>()
    private val servers = mutableListOf<MockWebServer>()

    private data class DiagnosticRecord(
        val stage: String,
        val category: String,
        val httpStatus: Int?,
        val exceptionType: String,
        val exceptionMessage: String,
        val causeChainText: String,
        val uiText: String,
    ) {
        fun fullText(): String = listOfNotNull(
            stage,
            category,
            httpStatus?.toString(),
            exceptionType,
            exceptionMessage,
            causeChainText,
            uiText,
        ).joinToString("\n")
    }

    private class TestDiagnosticSink(
        private val context: Context,
    ) {
        val records = CopyOnWriteArrayList<DiagnosticRecord>()
        val objectRepresentations = CopyOnWriteArrayList<String>()

        fun recordFailure(stage: String, error: Throwable, httpStatus: Int? = null) {
            val category = when (error) {
                is AppFailureException -> error.failure::class.simpleName ?: error.failure.toString()
                is Pkcs12ImportException -> "Pkcs12:${error.failure.name}"
                is MimeLimitException -> "MimeLimit"
                is UnsupportedMimeCharsetException -> "UnsupportedCharset"
                is HtmlComplexityLimitException -> "HtmlLimit"
                is InvalidBufferException -> "InvalidBuffer"
                is AttachmentExceedsCacheLimitException -> "AttachmentCacheLimit"
                else -> error::class.simpleName ?: "Unknown"
            }
            val uiText = runCatching { context.getString(error.toUiError().messageRes) }.getOrDefault("")
            val causeText = buildString {
                var current = error.cause
                var depth = 0
                while (current != null && depth < 16) {
                    append(current::class.java.name).append(':').append(current.message.orEmpty()).append('\n')
                    current = current.cause
                    depth++
                }
            }
            records += DiagnosticRecord(
                stage = stage,
                category = category,
                httpStatus = httpStatus,
                exceptionType = error::class.java.name,
                exceptionMessage = error.message.orEmpty(),
                causeChainText = causeText,
                uiText = uiText,
            )
        }

        fun recordStatus(stage: String, category: String, httpStatus: Int? = null) {
            records += DiagnosticRecord(
                stage = stage,
                category = category,
                httpStatus = httpStatus,
                exceptionType = "",
                exceptionMessage = "",
                causeChainText = "",
                uiText = "",
            )
        }

        fun recordObjectToString(label: String, obj: Any?) {
            objectRepresentations += "$label=${obj.toString()}"
        }
    }

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        val id = "privlog-${UUID.randomUUID()}"
        tempRoot = File(baseContext.noBackupFilesDir, id).apply { mkdirs() }
        isolatedContext = object : ContextWrapper(baseContext) {
            override fun getNoBackupFilesDir(): File = tempRoot
            override fun getPackageName(): String = "${baseContext.packageName}.$id"
        }
        keyAliases += "${isolatedContext.packageName}.credentials.v1"
        vault = CredentialVault(isolatedContext)
        databaseFactory = DatabaseFactory(isolatedContext, vault)
        sessionRuntime = SessionRuntime()
        storageRuntime = IdentityStorageRuntime(
            noBackupFilesDir = tempRoot,
            databaseFactory = databaseFactory,
            vault = vault,
            sessionRuntime = sessionRuntime,
        )
    }

    @After
    fun tearDown() {
        AttachmentProvider.setTestStoreOverride(null)
        servers.forEach { server -> runCatching { server.shutdown() } }
        servers.clear()
        runBlocking { runCatching { storageRuntime.stopAll() } }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keyAliases.forEach { alias ->
            runCatching { if (store.containsAlias(alias)) store.deleteEntry(alias) }
        }
        keyAliases.clear()
        tempRoot.deleteRecursively()
    }

    @Test
    fun uniqueSentinelsNeverLeakAcrossAnyErrorPathLoggerSinkOrAppManagedDirectories(): Unit = runBlocking {
        val sink = TestDiagnosticSink(baseContext)
        val clientEntry = TestCertificates.leaf()
        val rawPrivateKeyBytes = clientEntry.keyPair.private.encoded
        val rawKeySlice = rawPrivateKeyBytes.copyOfRange(
            minOf(16, rawPrivateKeyBytes.size / 2),
            minOf(40, rawPrivateKeyBytes.size),
        )
        val keyB64Slice = Base64.encodeToString(rawPrivateKeyBytes, Base64.NO_WRAP).substring(8, 40)

        val encodedQuerySentinel = URLEncoder.encode(QUERY_PARAM_SENTINEL, "UTF-8")
        val textSentinels = listOf(
            TOKEN_SENTINEL,
            P12_PASSWORD_SENTINEL,
            PRIVATE_KEY_PEM_SENTINEL,
            PRIVATE_KEY_INNER_SENTINEL,
            KEY_ALIAS_SENTINEL,
            keyB64Slice,
            MAIL_BODY_SENTINEL,
            QUERY_URL_SENTINEL,
            QUERY_PARAM_SENTINEL,
            encodedQuerySentinel,
        )

        val host = "privacy.example.test"
        val (serverCerts, clientCerts) = createTlsPair(host)
        val server = newServer().apply {
            useHttps(serverCerts.sslSocketFactory(), false)
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.startsWith("/oa/api/v1/users/profile") -> MockResponse()
                            .setResponseCode(401)
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"error":"Unauthorized $TOKEN_SENTINEL $MAIL_BODY_SENTINEL $QUERY_URL_SENTINEL"}""")
                        path.startsWith("/oa/api/v1/ingestion-sources") -> MockResponse()
                            .setResponseCode(403)
                            .setHeader("Content-Type", "text/html")
                            .setBody("<html><body>Gateway denied $QUERY_URL_SENTINEL $TOKEN_SENTINEL</body></html>")
                        path.startsWith("/oa/api/v1/search") -> MockResponse()
                            .setResponseCode(500)
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"error":"Search crashed for $QUERY_URL_SENTINEL $MAIL_BODY_SENTINEL"}""")
                        path.startsWith("/oa/api/v1/archived-emails/m-bad-buf") -> MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"id":"m-bad-buf","ingestionSourceId":"s1","subject":"$MAIL_BODY_SENTINEL","raw":{"type":"Buffer","data":[256]}}""")
                        path.startsWith("/oa/api/v1/archived-emails/m-over-limit") -> MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"id":"m-over-limit","ingestionSourceId":"s1","subject":"$MAIL_BODY_SENTINEL","raw":{"type":"Buffer","data":[65,66,67,68,69]}}""")
                        path.startsWith("/oa/api/v1/storage/download") && path.contains("valid-att") -> MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "text/plain")
                            .setBody("Attachment confidential payload: $MAIL_BODY_SENTINEL $TOKEN_SENTINEL")
                        path.startsWith("/oa/api/v1/storage/download") -> MockResponse()
                            .setResponseCode(404)
                            .setHeader("Content-Type", "text/plain")
                            .setBody("Missing object $QUERY_URL_SENTINEL $MAIL_BODY_SENTINEL")
                        path.startsWith("/img-404") -> MockResponse()
                            .setResponseCode(404)
                            .setHeader("Content-Type", "text/plain")
                            .setBody("Image missing $TOKEN_SENTINEL $MAIL_BODY_SENTINEL")
                        path.startsWith("/img-html") -> MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "image/png")
                            .setBody("<html>$MAIL_BODY_SENTINEL $QUERY_URL_SENTINEL</html>")
                        else -> MockResponse()
                            .setResponseCode(429)
                            .setHeader("Retry-After", "60")
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"error":"Rate limit $TOKEN_SENTINEL $QUERY_URL_SENTINEL"}""")
                    }
                }
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }

        val apiBase = normalizeApiBase("https://$host:${server.port}/oa")
        val identity = IdentityKey(apiBase.toString(), "privacy-user")
        val stamp = sessionRuntime.activate(identity)

        // --- 1. URL normalization error path with QUERY_URL_SENTINEL & TOKEN_SENTINEL ---
        captureError(sink, "url_normalize") {
            normalizeApiBase("http://user:$TOKEN_SENTINEL@evil.example/$QUERY_PARAM_SENTINEL?q=$QUERY_PARAM_SENTINEL")
        }
        captureError(sink, "url_normalize_query") {
            normalizeApiBase(QUERY_URL_SENTINEL)
        }

        // --- 2. ApiClientFactory invalid token header, cross-origin redirect, HTTP 401/403/500/429 ---
        val badTokenClient = ApiClientFactory.create(apiBase, { "$TOKEN_SENTINEL\r\nInjected: 1" }, null)
            .newBuilder()
            .dns(loopbackDns())
            .sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager)
            .build()
        val okClient = ApiClientFactory.create(apiBase, { TOKEN_SENTINEL }, null)
            .newBuilder()
            .dns(loopbackDns())
            .sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager)
            .build()
        try {
            captureError(sink, "api_bad_token") {
                badTokenClient.newCall(
                    Request.Builder().url(apiBase.newBuilder().addPathSegments("users/profile").build()).get().build(),
                ).execute().close()
            }
            captureError(sink, "api_cross_origin_redirect") {
                okClient.newCall(
                    Request.Builder().url("https://other-host.example/leak?q=$QUERY_PARAM_SENTINEL").get().build(),
                ).execute().close()
            }

            // --- 3. ConnectionVerifier error paths (401 with sentinels in JSON body) ---
            val verifier = ConnectionVerifier(
                clock = Clock.fixed(Instant.parse("2026-12-08T12:00:00Z"), ZoneOffset.UTC),
                createClient = { base, tokenProvider, tls ->
                    ApiClientFactory.create(base, tokenProvider, tls)
                        .newBuilder()
                        .dns(loopbackDns())
                        .sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager)
                        .build()
                },
            )
            val connScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val records = VaultRecords(vault)
            val lifecycle = IdentityLifecycle(emptyList())
            val sessionNetwork = SessionNetwork(sessionRuntime, records, connScope)
            val connRepo = DefaultConnectionRepository(
                records = records,
                runtime = sessionRuntime,
                lifecycle = lifecycle,
                network = sessionNetwork,
                coordinator = ConnectionCoordinator(connScope),
                verify = verifier::verify,
            )
            try {
                val failDraft = connRepo.createDraft(apiBase.toString(), TOKEN_SENTINEL)
                captureError(sink, "connection_verify_401", httpStatus = 401) {
                    connRepo.test(failDraft.handle.id)
                }
                connRepo.discardDraft(failDraft.handle.id)
            } finally {
                connScope.cancel()
            }

            // --- 4. Pkcs12Importer error paths + real P12 import with P12_PASSWORD_SENTINEL ---
            val importer = Pkcs12Importer()
            sink.recordObjectToString("Pkcs12Importer", importer)
            val p12Bytes = buildP12WithPassword(P12_PASSWORD_SENTINEL.toCharArray(), KEY_ALIAS_SENTINEL, clientEntry)

            val wrongPw = "WRONG_$P12_PASSWORD_SENTINEL".toCharArray()
            captureError(sink, "p12_wrong_password") {
                importer.inspect(ByteArrayInputStream(p12Bytes), wrongPw)
            }
            assertTrue("Wrong password CharArray must be zeroed", wrongPw.all { it == '\u0000' })

            val corruptPw = P12_PASSWORD_SENTINEL.toCharArray()
            captureError(sink, "p12_corrupt_pem") {
                importer.inspect(ByteArrayInputStream(PRIVATE_KEY_PEM_SENTINEL.toByteArray()), corruptPw)
            }
            assertTrue("Corrupt P12 password CharArray must be zeroed", corruptPw.all { it == '\u0000' })

            val badAliasPw = P12_PASSWORD_SENTINEL.toCharArray()
            captureError(sink, "p12_missing_alias") {
                importer.importSelected(ByteArrayInputStream(p12Bytes), badAliasPw, PRIVATE_KEY_PEM_SENTINEL)
            }
            assertTrue("Missing alias password CharArray must be zeroed", badAliasPw.all { it == '\u0000' })

            val readFailPw = P12_PASSWORD_SENTINEL.toCharArray()
            captureError(sink, "p12_read_io_error") {
                importer.inspect(
                    object : InputStream() {
                        override fun read(): Int = throw IOException("Provider leak $P12_PASSWORD_SENTINEL $QUERY_URL_SENTINEL")
                    },
                    readFailPw,
                )
            }
            assertTrue("Read-failed password CharArray must be zeroed", readFailPw.all { it == '\u0000' })

            val expiredP12 = buildP12WithPassword(
                P12_PASSWORD_SENTINEL.toCharArray(),
                KEY_ALIAS_SENTINEL,
                TestCertificates.leaf(
                    start = System.currentTimeMillis() - 120_000L,
                    end = System.currentTimeMillis() - 60_000L,
                ),
            )
            val expiredPw = P12_PASSWORD_SENTINEL.toCharArray()
            captureError(sink, "p12_expired") {
                importer.inspect(ByteArrayInputStream(expiredP12), expiredPw)
            }
            assertTrue(expiredPw.all { it == '\u0000' })

            // Valid import & seal into CredentialVault + DefaultConnectionRepository -> encrypts secrets on disk!
            val inspectPw = P12_PASSWORD_SENTINEL.toCharArray()
            val options = importer.inspect(ByteArrayInputStream(p12Bytes), inspectPw)
            assertTrue(inspectPw.all { it == '\u0000' })
            options.forEach { sink.recordObjectToString("CertificateOption", it) }

            val importPw = P12_PASSWORD_SENTINEL.toCharArray()
            val tlsIdentity = importer.importSelected(ByteArrayInputStream(p12Bytes), importPw, KEY_ALIAS_SENTINEL)
            assertTrue(importPw.all { it == '\u0000' })
            sink.recordObjectToString("TlsIdentity", tlsIdentity)

            val saveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val saveRecords = VaultRecords(vault)
            val saveNetwork = SessionNetwork(sessionRuntime, saveRecords, saveScope)
            val saveRepo = DefaultConnectionRepository(
                records = saveRecords,
                runtime = sessionRuntime,
                lifecycle = IdentityLifecycle(listOf(saveNetwork)),
                network = saveNetwork,
                coordinator = ConnectionCoordinator(saveScope),
                verify = { draft ->
                    VerifiedConnection(
                        draftId = draft.draftId,
                        revision = draft.revision,
                        identity = identity,
                        capabilities = ConnectionCapabilities(Capability.AVAILABLE, Capability.AVAILABLE, Capability.AVAILABLE),
                        baselineCandidate = Instant.parse("2026-12-08T10:00:00Z"),
                        deviceClockFallback = false,
                    )
                },
            )
            try {
                val saveDraft = saveRepo.createDraft(apiBase.toString(), TOKEN_SENTINEL)
                val repoPw = P12_PASSWORD_SENTINEL.toCharArray()
                saveRepo.importPkcs12(saveDraft.handle.id, ByteArrayInputStream(p12Bytes), repoPw, KEY_ALIAS_SENTINEL)
                assertTrue(repoPw.all { it == '\u0000' })
                val verified = saveRepo.test(saveDraft.handle.id)
                saveRepo.commit(verified, confirmIdentityChange = true)
                sink.recordObjectToString("CertificateSummary", saveRepo.savedCertificateSummary())
            } finally {
                saveScope.cancel()
            }
            p12Bytes.fill(0)
            sink.recordObjectToString("CredentialVault", vault)

            // Vault corrupted/missing record error path.
            captureError(sink, "vault_missing_record") {
                vault.open("nonexistent_record")
            }

            // --- 5. OpenArchiverApi, SearchQuery, MetadataDecoder error paths ---
            val api = DefaultOpenArchiverApi(
                clientFor = { okClient },
                clock = Clock.fixed(Instant.parse("2026-12-08T12:00:00Z"), ZoneOffset.UTC),
            )
            captureError(sink, "api_sources_html_403", httpStatus = 403) {
                api.sources(stamp)
            }
            captureError(sink, "api_search_500", httpStatus = 500) {
                api.search(stamp, SearchQuery(keywords = QUERY_PARAM_SENTINEL))
            }
            captureError(sink, "api_facets_429", httpStatus = 429) {
                api.facets(stamp, "from", QUERY_PARAM_SENTINEL)
            }
            captureError(sink, "search_query_invalid_source") {
                SearchQuery(sources = setOf(QUERY_PARAM_SENTINEL)).toUrl(apiBase)
            }
            captureError(sink, "metadata_corrupt_json") {
                MetadataDecoder(identity).search(
                    Buffer().writeUtf8("""{"hits":[{"id":"$MAIL_BODY_SENTINEL","broken":true"""),
                )
            }
            captureError(sink, "metadata_oversized_string") {
                MetadataDecoder(identity).profile(
                    Buffer().writeUtf8("""{"id":"$MAIL_BODY_SENTINEL${"x".repeat(70_000)}"}"""),
                )
            }

            // --- 6. DetailStreamDecoder, RemoteContentSource, MimeParser, HtmlSanitizer, DefaultBodyRepository ---
            val remoteSource = RemoteContentSource(
                clientFor = { okClient },
                clock = Clock.fixed(Instant.parse("2026-12-08T12:00:00Z"), ZoneOffset.UTC),
            )
            captureError(sink, "detail_invalid_buffer") {
                remoteSource.detail(stamp, "m-bad-buf", ContentLimits(1024L, 8192L), Buffer())
            }
            captureError(sink, "detail_limit_exceeded") {
                remoteSource.detail(stamp, "m-over-limit", ContentLimits(3L, 8192L), Buffer())
            }
            captureError(sink, "detail_decoder_direct") {
                DetailStreamDecoder(identity).decode(
                    Buffer().writeUtf8("""{"id":"m1","ingestionSourceId":"s1","subject":"$MAIL_BODY_SENTINEL","raw":{"type":"Buffer","data":[-1]}}"""),
                    Buffer(),
                    ContentLimits(1024L, 8192L),
                )
            }

            val handle = storageRuntime.getOrOpen(identity)
            val activeStamp = sessionRuntime.current.value ?: sessionRuntime.activate(identity)
            val ticket = handle.cacheManager.ticket(activeStamp, FetchPriority.FOREGROUND)

            // Seed real encrypted DB + encrypted body + encrypted attachment containing MAIL_BODY_SENTINEL
            // to prove on-disk storage under app-managed directories never leaks plaintext!
            val validMimeBytes = (
                "From: sender@example.test\r\n" +
                    "To: reader@example.test\r\n" +
                    "Subject: Confidential $MAIL_BODY_SENTINEL\r\n" +
                    "MIME-Version: 1.0\r\n" +
                    "Content-Type: text/html; charset=UTF-8\r\n\r\n" +
                    "<html><body><p>$MAIL_BODY_SENTINEL</p><p>$QUERY_URL_SENTINEL</p></body></html>"
                ).toByteArray(StandardCharsets.UTF_8)
            val malformedMimeBytes = (
                "From: sender@example.test\r\n" +
                    "Subject: $MAIL_BODY_SENTINEL\r\n" +
                    "Content-Type: multipart/mixed\r\n\r\n" +
                    "Body containing $MAIL_BODY_SENTINEL and $TOKEN_SENTINEL"
                ).toByteArray(StandardCharsets.UTF_8)

            handle.cacheManager.writeMetadata(ticket, growthPages = 10) { db ->
                for (mailId in listOf("m-valid-enc", "m-bad-enc")) {
                    db.mailDao().upsert(
                        MailEntity(
                            id = mailId,
                            sourceId = "s1",
                            sentAtMillis = 1_765_000_000_000L,
                            archivedAtMillis = 1_765_000_000_100L,
                            subject = "Subject $MAIL_BODY_SENTINEL",
                            senderAddress = "sender@example.test",
                            senderName = "Sender",
                            recipientsJson = "[]",
                            attachmentPresence = AttachmentPresence.YES,
                            sizeBytes = 2048L,
                            storagePath = "bucket/$QUERY_PARAM_SENTINEL",
                            completeness = "DETAIL",
                            bodyState = CacheBodyState.METADATA_ONLY,
                            searchText = "Header $MAIL_BODY_SENTINEL",
                            searchFolded = "header ${MAIL_BODY_SENTINEL.lowercase()}",
                            lastAccessMillis = 1_765_000_000_100L,
                            openedByUser = false,
                            prefetchedAtMillis = null,
                        ),
                    )
                }
            }

            val fakeMailRepo = object : MailRepository {
                override fun list(query: ListQuery): Flow<MailWindow> = emptyFlow()
                override suspend fun loadNext() = Unit
                override suspend fun refresh() = Unit
                override suspend fun retryFailed() = Unit
                override suspend fun fetchMime(key: MailKey, priority: FetchPriority): FetchedMime {
                    val t = handle.cacheManager.ticket(activeStamp, priority)
                    val raw = if (key.id == "m-valid-enc") validMimeBytes else malformedMimeBytes
                    val objId = handle.objectStore.write(t, CacheObjectKind.MIME, ByteArrayInputStream(raw))
                    return FetchedMime(
                        ticket = t,
                        metadata = MailSummary(
                            key = key,
                            sourceId = "s1",
                            subject = "Subject $MAIL_BODY_SENTINEL",
                            senderAddress = "sender@example.test",
                            senderName = "Sender",
                            recipients = emptyList(),
                            sentAt = Instant.parse("2026-12-08T11:00:00Z"),
                            archivedAt = Instant.parse("2026-12-08T11:01:00Z"),
                            sizeBytes = raw.size.toLong(),
                            storagePath = null,
                            attachments = AttachmentPresence.YES,
                            completeness = MetadataCompleteness.DETAIL,
                        ),
                        attachments = emptyList(),
                        objectId = objId,
                    )
                }
            }
            val bodyRepo = DefaultBodyRepository(
                mailRepository = fakeMailRepo,
                currentStamp = { activeStamp },
                storageHandleFor = storageRuntime::getOrOpen,
            )
            sink.recordObjectToString("DefaultBodyRepository", bodyRepo)

            // Commit valid encrypted body (puts encrypted MIME + HTML into objects/ and mail_cache.db)
            bodyRepo.ensureBody(MailKey(identity, "m-valid-enc"), FetchPriority.FOREGROUND).close()

            // Fail malformed MIME through DefaultBodyRepository
            captureError(sink, "body_repo_malformed_mime") {
                bodyRepo.ensureBody(MailKey(identity, "m-bad-enc"), FetchPriority.FOREGROUND)
            }

            // MimeParser unsupported charset + header budget + body budget containing sentinels
            val parser = MimeParser(handle.objectStore)
            captureError(sink, "mime_unsupported_charset") {
                val badCharsetMime = (
                    "From: a@example.test\r\n" +
                        "Content-Type: text/plain; charset=\"$MAIL_BODY_SENTINEL\"\r\n\r\n" +
                        "$MAIL_BODY_SENTINEL"
                    ).toByteArray(StandardCharsets.UTF_8)
                parser.parse(ByteArrayInputStream(badCharsetMime), ticket, emptyList())
            }
            captureError(sink, "mime_header_overflow") {
                val bigHeaderMime = (
                    "From: a@example.test\r\n" +
                        "X-Leak: $MAIL_BODY_SENTINEL" + "A".repeat(20 * 1024) + "\r\n\r\nbody"
                    ).toByteArray(StandardCharsets.UTF_8)
                parser.parse(ByteArrayInputStream(bigHeaderMime), ticket, emptyList())
            }
            captureError(sink, "html_sanitizer_tag_limit") {
                HtmlSanitizer().sanitize("<b>$MAIL_BODY_SENTINEL</b>" + "<b>".repeat(HtmlSanitizer.MAX_RAW_TAG_OPENERS), emptySet())
            }

            // --- 7. ExternalImageLoader, RemoteContentSource.storage, AttachmentRepository, AttachmentProvider ---
            val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val permStore = DefaultImagePermissionStore(identity, handle.userStateDatabase)
            val readStore = DefaultReadStateStore(identity, Instant.parse("2026-12-08T10:00:00Z"), handle.userStateDatabase)
            val policy = ExternalImagePolicy(MutableStateFlow(setOf("sender@example.test")), policyScope)
            val loader = ExternalImageLoader(
                policy = policy,
                downloadCoordinator = DownloadCoordinator(maxDownloads = 2),
                stampProvider = { activeStamp },
                dns = loopbackDns(),
                sslSocketFactory = clientCerts.sslSocketFactory(),
                trustManager = clientCerts.trustManager,
            )
            try {
                val sid = BodyResourceRouter.generateSessionId()
                val router = BodyResourceRouter(sid, { ByteArrayInputStream("<html></html>".toByteArray()) })
                val session = BodySession(sid, MailKey(identity, "m-valid-enc"), router)
                loader.attachSession(session, uniqueSender = "sender@example.test", visible = true)
                policy.allowOnce(session.id)

                val blocked404 = loader.load(session, "image/404", "https://$host:${server.port}/img-404?q=$QUERY_PARAM_SENTINEL".toHttpUrl())
                assertEquals(ImageBlockReason.HTTP_ERROR, (blocked404 as ImageResult.Blocked).reason)
                sink.recordStatus("external_image_404", blocked404.reason.name, httpStatus = 404)

                val blockedHtml = loader.load(session, "image/html", "https://$host:${server.port}/img-html?q=$QUERY_PARAM_SENTINEL".toHttpUrl())
                assertEquals(ImageBlockReason.UNSUPPORTED_FORMAT, (blockedHtml as ImageResult.Blocked).reason)
                sink.recordStatus("external_image_polyglot", blockedHtml.reason.name, httpStatus = 200)

                val blockedHttp = loader.load(session, "image/http", "http://$host:${server.port}/img?q=$QUERY_PARAM_SENTINEL".toHttpUrl())
                assertEquals(ImageBlockReason.INSECURE_SCHEME, (blockedHttp as ImageResult.Blocked).reason)
                sink.recordStatus("external_image_http", blockedHttp.reason.name)

                sink.recordObjectToString("BodyResourceRouter", router)
                sink.recordObjectToString("ExternalImagePolicy", policy)
                sink.recordObjectToString("ExternalImageLoader", loader)
                sink.recordObjectToString("DefaultImagePermissionStore", permStore)
                sink.recordObjectToString("DefaultReadStateStore", readStore)

                loader.closeSession(session)
                session.close()
            } finally {
                loader.close()
                policy.close()
                policyScope.cancel()
            }

            // Storage 404 with query sentinel in storagePath & body sentinel in server response
            captureError(sink, "storage_404", httpStatus = 404) {
                remoteSource.storage(activeStamp, "bucket/$QUERY_PARAM_SENTINEL", Buffer(), maxBytes = 1024L)
            }

            // AttachmentRepository: save valid encrypted attachment containing MAIL_BODY_SENTINEL + reject oversized attachment
            val coordinator = DownloadCoordinator(maxDownloads = 2)
            val attRepo = DefaultAttachmentRepository(
                remoteContentSource = remoteSource,
                downloadCoordinator = coordinator,
                currentStamp = { activeStamp },
                storageHandleFor = storageRuntime::getOrOpen,
            )
            val validAtt = attRepo.obtain(
                MailKey(identity, "m-valid-enc"),
                AttachmentRef.Remote(
                    RemoteAttachment(
                        id = "att-priv-ok",
                        filename = "note.txt",
                        mimeType = "text/plain",
                        sizeBytes = 128L,
                        storagePath = "valid-att",
                    ),
                ),
            )
            sink.recordObjectToString("CachedAttachment", validAtt)
            validAtt.close()

            handle.userStateDatabase.cachePolicyDao().upsert(CachePolicyEntity(limitBytes = 64L * KIB))
            captureError(sink, "attachment_oversize") {
                attRepo.obtain(
                    MailKey(identity, "m-valid-enc"),
                    AttachmentRef.Remote(
                        RemoteAttachment(
                            id = "att-priv-big",
                            filename = "$QUERY_PARAM_SENTINEL.bin",
                            mimeType = "application/octet-stream",
                            sizeBytes = 512L * KIB,
                            storagePath = "missing/$QUERY_PARAM_SENTINEL",
                        ),
                    ),
                )
            }

            // AttachmentProvider forged URI containing TOKEN_SENTINEL & QUERY_PARAM_SENTINEL
            val leaseStore = DefaultShareLeaseStore(
                context = baseContext,
                currentStamp = { sessionRuntime.current.value ?: throw StaleSessionException() },
                storageHandleFor = storageRuntime::getOrOpen,
            )
            AttachmentProvider.setTestStoreOverride(leaseStore)
            val forgedUri = "content://${baseContext.packageName}.attachments/lease/$TOKEN_SENTINEL?q=$QUERY_PARAM_SENTINEL".toUri()
            captureError(sink, "provider_forged_open") {
                baseContext.contentResolver.openFileDescriptor(forgedUri, "r")?.close()
            }
            captureError(sink, "provider_forged_query") {
                baseContext.contentResolver.query(forgedUri, null, null, null, null)?.close()
            }

            val exporter = DefaultAttachmentExporter(
                contentResolver = baseContext.contentResolver,
                remoteContentSource = remoteSource,
                downloadCoordinator = coordinator,
                currentStamp = { activeStamp },
                storageHandleFor = storageRuntime::getOrOpen,
            )

            // Capture object representations across storage/attachment components
            sink.recordObjectToString("DefaultAttachmentRepository", attRepo)
            sink.recordObjectToString("DefaultAttachmentExporter", exporter)
            sink.recordObjectToString("DefaultShareLeaseStore", leaseStore)
            sink.recordObjectToString("DatabaseFactory", databaseFactory)
            sink.recordObjectToString("DefaultCacheManager", handle.cacheManager)
            sink.recordObjectToString("EncryptedObjectStore", handle.objectStore)
            sink.recordObjectToString("CacheCommitter", handle.committer)
            sink.recordObjectToString("CacheRecovery", handle.recovery)
            sink.recordObjectToString("DefaultCacheMaintenance", handle.maintenance)
            sink.recordObjectToString("SettingsRepository", handle.settingsRepository)
            sink.recordObjectToString("IdentityStorageRuntime", storageRuntime)

            // --- 8. Scan test logger sink: must have captured real redacted records AND contain ZERO sentinels! ---
            assertTrue("Expected at least 18 captured error/status records, got ${sink.records.size}", sink.records.size >= 18)
            assertTrue("All records must have non-blank stage & category", sink.records.all { it.stage.isNotBlank() && it.category.isNotBlank() })
            assertTrue("Expected object representations captured", sink.objectRepresentations.size >= 15)

            scanSinkForSentinels(sink, textSentinels)

            // --- 9. Scan ONLY app-managed directories under tempRoot (NEVER scan whole device!) ---
            val scannedFiles = scanManagedDirectoryForSentinels(
                managedRoot = tempRoot,
                textSentinels = textSentinels,
                binarySentinels = listOf(rawKeySlice),
            )
            assertTrue("Expected encrypted vault, DB, and cache object files under tempRoot, found $scannedFiles", scannedFiles >= 4)
            assertTrue("Expected CredentialVault secure/ files to exist", File(tempRoot, "secure").listFiles()?.isNotEmpty() == true)
            assertTrue("Expected encrypted objects/ files to exist", handle.cacheManager.cacheFiles.objectsDir.listFiles()?.isNotEmpty() == true)

            // --- 10. Keystore deletion error path does not leak sentinels either ---
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("${isolatedContext.packageName}.credentials.v1")
            captureError(sink, "vault_key_deleted") {
                vault.open(CONNECTION_POINTER)
            }
            scanSinkForSentinels(sink, textSentinels)
        } finally {
            shutdownClient(badTokenClient)
            shutdownClient(okClient)
        }
    }

    @Test
    fun redProofSentinelScannersCatchLeakedLoggerEntryAndPlaintextManagedFile() {
        val sentinels = listOf(TOKEN_SENTINEL, P12_PASSWORD_SENTINEL, PRIVATE_KEY_PEM_SENTINEL, MAIL_BODY_SENTINEL, QUERY_URL_SENTINEL)

        // 1. RED-proof: leaky logger sink containing TOKEN_SENTINEL MUST fail scanSinkForSentinels!
        val leakySink = TestDiagnosticSink(baseContext)
        leakySink.recordFailure("red_proof_leak", IOException("Leaky transport error header X-API-Key=$TOKEN_SENTINEL"))
        val sinkLeakDetected = runCatching { scanSinkForSentinels(leakySink, sentinels) }.isFailure
        assertTrue("RED-proof: sink scanner must fail when a sentinel leaks into log/exception text", sinkLeakDetected)

        // 2. RED-proof: plaintext file inside managed scratch dir containing MAIL_BODY_SENTINEL MUST fail directory scanner!
        val redDir = File(tempRoot, "red-proof-only").apply { mkdirs() }
        try {
            File(redDir, "leaked.txt").writeText("Unencrypted body leak: $MAIL_BODY_SENTINEL")
            val diskLeakDetected = runCatching {
                scanManagedDirectoryForSentinels(redDir, sentinels, emptyList())
            }.isFailure
            assertTrue("RED-proof: managed directory scanner must fail when a sentinel exists in plaintext on disk", diskLeakDetected)
        } finally {
            redDir.deleteRecursively()
        }
    }

    private suspend fun captureError(
        sink: TestDiagnosticSink,
        stage: String,
        httpStatus: Int? = null,
        block: suspend () -> Unit,
    ) {
        val caught = try {
            block()
            throw AssertionError("Expected failure at stage '$stage'")
        } catch (error: Throwable) {
            if (error is AssertionError) throw error
            error
        }
        sink.recordFailure(stage, caught, httpStatus)
    }

    private fun scanSinkForSentinels(sink: TestDiagnosticSink, sentinels: List<String>) {
        for (record in sink.records) {
            val text = record.fullText()
            for (sentinel in sentinels) {
                assertFalse(
                    "Sentinel leaked into diagnostic sink at stage '${record.stage}'",
                    text.contains(sentinel, ignoreCase = true),
                )
            }
        }
        for (repr in sink.objectRepresentations) {
            for (sentinel in sentinels) {
                assertFalse(
                    "Sentinel leaked into object toString()",
                    repr.contains(sentinel, ignoreCase = true),
                )
            }
        }
    }

    private fun scanManagedDirectoryForSentinels(
        managedRoot: File,
        textSentinels: List<String>,
        binarySentinels: List<ByteArray>,
    ): Int {
        require(managedRoot.canonicalPath.startsWith(tempRoot.canonicalPath)) {
            "Scanner must ONLY inspect isolated app-managed test directory"
        }
        val files = managedRoot.walkTopDown().filter { it.isFile }.toList()
        for (file in files) {
            val raw = file.readBytes()
            val utf8 = String(raw, StandardCharsets.UTF_8)
            val latin1 = String(raw, StandardCharsets.ISO_8859_1)
            for (sentinel in textSentinels) {
                assertFalse(
                    "Text sentinel leaked in UTF-8 inside managed file ${file.name}",
                    utf8.contains(sentinel, ignoreCase = true),
                )
                assertFalse(
                    "Text sentinel leaked in ISO-8859-1 inside managed file ${file.name}",
                    latin1.contains(sentinel, ignoreCase = true),
                )
                assertFalse(
                    "Raw sentinel bytes leaked inside managed file ${file.name}",
                    containsBytes(raw, sentinel.toByteArray(StandardCharsets.UTF_8)),
                )
            }
            for (secretBytes in binarySentinels) {
                assertFalse(
                    "Raw binary private key bytes leaked inside managed file ${file.name}",
                    containsBytes(raw, secretBytes),
                )
            }
        }
        return files.size
    }

    private fun buildP12WithPassword(
        password: CharArray,
        alias: String,
        entry: TestCertificates.Entry,
    ): ByteArray {
        try {
            val store = KeyStore.getInstance("PKCS12", TestCertificates.provider).apply { load(null, password) }
            store.setKeyEntry(alias, entry.keyPair.private, password, entry.chain.toTypedArray())
            return ByteArrayOutputStream().use { out ->
                store.store(out, password)
                out.toByteArray()
            }
        } finally {
            password.fill('\u0000')
        }
    }

    private fun newServer(): MockWebServer = MockWebServer().also { servers += it }

    private fun createTlsPair(host: String): Pair<HandshakeCertificates, HandshakeCertificates> {
        val rootCa = HeldCertificate.Builder()
            .certificateAuthority(0)
            .commonName("OA Mail PrivacyLog Test CA")
            .build()
        val serverCert = HeldCertificate.Builder()
            .commonName(host)
            .addSubjectAlternativeName(host)
            .signedBy(rootCa)
            .build()
        val serverCerts = HandshakeCertificates.Builder()
            .heldCertificate(serverCert)
            .build()
        val clientCerts = HandshakeCertificates.Builder()
            .addTrustedCertificate(rootCa.certificate)
            .build()
        return serverCerts to clientCerts
    }

    private fun loopbackDns(): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            listOf(InetAddress.getByName("127.0.0.1"))
    }

    private fun shutdownClient(client: OkHttpClient) {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdownNow()
    }

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    private companion object {
        const val TOKEN_SENTINEL = "OAMAIL_SENTINEL_API_TOKEN_9f3c7e1a"
        const val P12_PASSWORD_SENTINEL = "OAMAIL_SENTINEL_P12_PASS_8b2d4f6a"
        const val PRIVATE_KEY_INNER_SENTINEL = "OAMAIL_SENTINEL_PEM_7c1e9a3b"
        const val PRIVATE_KEY_PEM_SENTINEL =
            "-----BEGIN PRIVATE KEY-----$PRIVATE_KEY_INNER_SENTINEL-----END PRIVATE KEY-----"
        const val KEY_ALIAS_SENTINEL = "OAMAIL_SENTINEL_KEY_ALIAS_5d8e2c4f"
        const val MAIL_BODY_SENTINEL = "OAMAIL_SENTINEL_BODY_SNIPPET_4a6c8e2d"
        const val QUERY_PARAM_SENTINEL = "OAMAIL_SENTINEL_QUERY_3e7b1d9f"
        const val QUERY_URL_SENTINEL =
            "https://privacy.example.test/oa/api/v1/search?keywords=$QUERY_PARAM_SENTINEL&mailboxes=ceo@example.test"
    }
}
