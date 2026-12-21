package moe.flinty.oamail.integration

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.connection.Capability
import moe.flinty.oamail.connection.ConnectionCapabilities
import moe.flinty.oamail.connection.normalizeApiBase
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.LimitCause
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.mail.AccessEndpoint
import moe.flinty.oamail.mail.AccessEvidence
import moe.flinty.oamail.mail.BoundedBodyShape
import moe.flinty.oamail.mail.ContentLimits
import moe.flinty.oamail.mail.ControlProbeOutcome
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.MailDeleteFailureReason
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.MetadataCompleteness
import moe.flinty.oamail.mail.MetadataDecoder
import moe.flinty.oamail.mail.ParentDetailStatus
import moe.flinty.oamail.mail.ResourceAccessObservation
import moe.flinty.oamail.mail.SearchQuery
import moe.flinty.oamail.mail.SearchScope
import moe.flinty.oamail.mail.SearchSort
import moe.flinty.oamail.mail.detailResponseLimit
import moe.flinty.oamail.mail.hasRealCriteria
import moe.flinty.oamail.prefetch.PauseReason
import moe.flinty.oamail.reader.AttachmentRef
import moe.flinty.oamail.state.ReadFacts
import moe.flinty.oamail.ui.mail.MailSearchViewModel
import moe.flinty.oamail.ui.mail.SearchForm
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArchiveContractIntegrationTest {
    private val closeables = mutableListOf<AutoCloseable>()

    @After
    fun tearDown() {
        closeables.asReversed().forEach { runCatching { it.close() } }
        closeables.clear()
    }

    private fun <T : AutoCloseable> track(resource: T): T = resource.also { closeables += it }

    @Test
    fun subpathEndpointsAllUseApiKeyWithoutBearerAndPreserveFixedFixtures() = runBlocking<Unit> {
        val server = track(LocalArchiveServer()).apply { start(requireClientCertificate = false) }
        val deps = track(IntegrationAppDependencies(trustedCa = server.ca, tag = "subpath-all"))

        // Subpath normalization: /oa -> /oa/api/v1/, and /oa/api/v1 never duplicates /api/v1/api/v1/.
        assertEquals(
            "${server.rawAddress("/oa")}/api/v1/",
            normalizeApiBase(server.rawAddress("/oa")).toString(),
        )
        assertEquals(
            "${server.rawAddress("/oa")}/api/v1/",
            normalizeApiBase(server.rawAddress("/oa/api/v1")).toString(),
        )
        assertEquals(
            "${server.rawAddress("/oa")}/api/v1/",
            normalizeApiBase(server.rawAddress("/oa/api/v1/")).toString(),
        )

        val (saved, stamp) = deps.connectAndCommit(server.rawAddress("/oa/api/v1"))
        assertEquals(ArchiveScenario.FIXTURE_USER_ID, saved.identity.userId)
        assertEquals("${server.rawAddress("/oa")}/api/v1/", saved.identity.apiBase)

        // Exercise sources, merged source pages, detail Buffer JSON, search, facets, and storage.
        val sources = deps.openArchiverApi.sources(stamp)
        assertEquals(
            listOf(ArchiveScenario.FIXTURE_SOURCE_1_ID, ArchiveScenario.FIXTURE_SOURCE_2_ID),
            sources.map { it.id },
        )

        val mailWindowFlow = deps.mailRepository.list(ListQuery())
        deps.mailRepository.refresh()
        val window = mailWindowFlow.first()
        assertEquals(listOf("mail-0002", "mail-0001"), window.items.map { it.key.id })
        assertTrue(window.failedSources.isEmpty())
        assertTrue(window.endReached)

        val mail1Key = MailKey(saved.identity, "mail-0001")
        deps.bodyRepository.ensureBody(mail1Key, FetchPriority.FOREGROUND).use { handle ->
            assertTrue(handle.hasText)
            assertTrue(handle.readPlainText()!!.contains("Synthetic mail one body"))
            val remoteRef = handle.attachments.filterIsInstance<AttachmentRef.Remote>().single()
            assertEquals("att-0001", remoteRef.reference.id)
            deps.attachmentRepository.obtain(mail1Key, remoteRef).use { cachedAttachment ->
                val expectedBytes = ArchiveScenario.defaultStorage()
                    .getValue(ArchiveScenario.FIXTURE_ATTACHMENT_PATH)
                    .bytes
                val actualBytes = cachedAttachment.openStream().use { it.readBytes() }
                assertArrayEquals(expectedBytes, actualBytes)
            }
        }

        val searchResult = deps.searchRepository.search(
            SearchQuery(keywords = "Contract"),
            SearchScope.ONLINE,
        )
        assertEquals(SearchScope.ONLINE, searchResult.scope)
        assertEquals(1, searchResult.page.items.size)

        val facets = deps.searchRepository.facets("mailboxes", "example")
        assertEquals(listOf("reader@example.test", "alerts@example.test"), facets)

        val recorded = server.requests()
        val paths = recorded.mapNotNull { it.requestUrl?.encodedPath }
        assertTrue(paths.any { it == "/oa/api/v1/users/profile" })
        assertTrue(paths.any { it == "/oa/api/v1/ingestion-sources" })
        assertTrue(paths.any { it == "/oa/api/v1/archived-emails/ingestion-source/${ArchiveScenario.FIXTURE_SOURCE_1_ID}" })
        assertTrue(paths.any { it == "/oa/api/v1/archived-emails/mail-0001" })
        assertTrue(paths.any { it == "/oa/api/v1/search" })
        assertTrue(paths.any { it == "/oa/api/v1/search/facets" })
        assertTrue(paths.any { it == "/oa/api/v1/storage/download" })

        for (req in recorded) {
            assertTrue(
                "Every endpoint must preserve /oa/api/v1/ subpath: ${req.path}",
                req.requestUrl!!.encodedPath.startsWith("/oa/api/v1/"),
            )
            assertEquals("GET", req.method)
            assertEquals(listOf(ArchiveScenario.FIXTURE_TOKEN), req.headers.values("X-API-Key"))
            assertNull("Never send Authorization header", req.getHeader("Authorization"))
            assertNull("Never send Cookie header", req.getHeader("Cookie"))
        }

        // Verify shared androidTest assets from src/test/resources are packaged into test APK.
        val testAssets = InstrumentationRegistry.getInstrumentation().context.assets
        val bundledSearchPage = testAssets.open("api/search-page.json").use { input ->
            MetadataDecoder(saved.identity).search(input)
        }
        assertEquals(Instant.ofEpochMilli(1796688000000L), bundledSearchPage.items.single().sentAt)
        assertNull(bundledSearchPage.items.single().archivedAt)
    }

    @Test
    fun crossOriginRedirectNeverContactsTargetOriginOrLeaksToken() = runBlocking<Unit> {
        val primary = track(LocalArchiveServer()).apply { start(requireClientCertificate = false) }
        val redirectTarget = track(
            LocalArchiveServer(
                initialScenario = ArchiveScenario.default().copy(expectedApiKey = null),
            ),
        ).apply { start(requireClientCertificate = false) }
        val stolenUrl = redirectTarget.apiBaseUrl("/oa/api/v1/stolen-endpoint").toString()
        fun redirectResponse() = MockResponse()
            .setResponseCode(302)
            .setHeader("Location", stolenUrl)
            .setBody("redirect")

        val deps = track(IntegrationAppDependencies(trustedCa = primary.ca, tag = "redirect"))

        // 1. Redirect during connection verification (/users/profile).
        primary.enqueueScenario(
            ArchiveScenario.default().copy(profileOverride = { redirectResponse() }),
        )
        val draft = deps.connectionRepository.createDraft(primary.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)
        assertCrossOriginRedirectBlocked(redirectTarget, ArchiveScenario.FIXTURE_TOKEN) {
            deps.connectionRepository.test(draft.handle.id)
        }

        // 2. Establish normal session, then test redirects on sources, detail, and storage.
        primary.enqueueScenario(ArchiveScenario.default())
        val (saved, stamp) = deps.connectAndCommit(primary.rawAddress("/oa"))

        primary.enqueueScenario(ArchiveScenario.default().copy(sourcesOverride = { redirectResponse() }))
        assertCrossOriginRedirectBlocked(redirectTarget, ArchiveScenario.FIXTURE_TOKEN) {
            deps.openArchiverApi.sources(stamp)
        }

        primary.enqueueScenario(ArchiveScenario.default().copy(detailOverride = { _, _ -> redirectResponse() }))
        assertCrossOriginRedirectBlocked(redirectTarget, ArchiveScenario.FIXTURE_TOKEN) {
            deps.mailRepository.fetchMime(MailKey(saved.identity, "mail-0001"), FetchPriority.FOREGROUND)
        }

        primary.enqueueScenario(ArchiveScenario.default().copy(storageOverride = { _, _ -> redirectResponse() }))
        assertCrossOriginRedirectBlocked(redirectTarget, ArchiveScenario.FIXTURE_TOKEN) {
            deps.remoteContentSource.storage(stamp, ArchiveScenario.FIXTURE_ATTACHMENT_PATH, Buffer(), maxBytes = 64_000L)
        }

        assertEquals(0, redirectTarget.requests().size)
    }

    @Test
    fun errorContractMatrixDistinguishesHtml403Json403Auth401Server5xxAnd429RetryAfter() = runBlocking<Unit> {
        val fixedClock = Clock.fixed(ArchiveScenario.FIXTURE_DEVICE_CLOCK, ZoneOffset.UTC)
        val server = track(LocalArchiveServer()).apply { start(requireClientCertificate = false) }
        val deps = track(IntegrationAppDependencies(trustedCa = server.ca, clock = fixedClock, tag = "errors"))
        val (saved, stamp) = deps.connectAndCommit(server.rawAddress("/oa"))

        // HTML 403 -> Gateway (both API calls and verification).
        server.enqueueScenario(
            ArchiveScenario.default().copy(
                sourcesOverride = { LocalArchiveServer.htmlResponse("<html>Proxy Block</html>", 403) },
                detailOverride = { _, _ -> LocalArchiveServer.htmlResponse("<html>Proxy Block</html>", 403) },
                storageOverride = { _, _ -> LocalArchiveServer.htmlResponse("<html>Proxy Block</html>", 403) },
            ),
        )
        assertEquals(AppFailure.Gateway, expectAppFailure { deps.openArchiverApi.sources(stamp) }.failure)
        assertEquals(
            AppFailure.Gateway,
            expectAppFailure {
                deps.remoteContentSource.detail(stamp, "mail-0001", ContentLimits(1024 * 1024L, detailResponseLimit(1024 * 1024L)), Buffer())
            }.failure,
        )
        assertEquals(
            AppFailure.Gateway,
            expectAppFailure {
                deps.remoteContentSource.storage(stamp, ArchiveScenario.FIXTURE_ATTACHMENT_PATH, Buffer(), 64_000L)
            }.failure,
        )

        // JSON 403 -> CapabilityDenied (not Gateway, not empty success).
        server.enqueueScenario(
            ArchiveScenario.default().copy(
                sourcesOverride = { LocalArchiveServer.jsonResponse("""{"message":"Forbidden"}""", 403) },
                searchOverride = { LocalArchiveServer.jsonResponse("""{"message":"Forbidden"}""", 403) },
            ),
        )
        assertEquals(AppFailure.CapabilityDenied, expectAppFailure { deps.openArchiverApi.sources(stamp) }.failure)
        assertEquals(
            AppFailure.CapabilityDenied,
            expectAppFailure { deps.searchRepository.search(SearchQuery(keywords = "Contract"), SearchScope.ONLINE) }.failure,
        )

        // 401 -> Authentication.
        server.enqueueScenario(
            ArchiveScenario.default().copy(
                expectedApiKey = "rotated-elsewhere-token",
            ),
        )
        assertEquals(AppFailure.Authentication, expectAppFailure { deps.openArchiverApi.sources(stamp) }.failure)
        val badTokenDraft = deps.connectionRepository.createDraft(server.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)
        assertEquals(AppFailure.Authentication, expectAppFailure { deps.connectionRepository.test(badTokenDraft.handle.id) }.failure)

        // 5xx -> Server.
        server.enqueueScenario(
            ArchiveScenario.default().copy(
                sourcesOverride = { LocalArchiveServer.jsonResponse("""{"message":"Internal Error"}""", 500) },
                storageOverride = { _, _ -> MockResponse().setResponseCode(503).setBody("Service unavailable") },
            ),
        )
        assertEquals(AppFailure.Server, expectAppFailure { deps.openArchiverApi.sources(stamp) }.failure)
        assertEquals(
            AppFailure.Server,
            expectAppFailure {
                deps.remoteContentSource.storage(stamp, ArchiveScenario.FIXTURE_ATTACHMENT_PATH, Buffer(), 64_000L)
            }.failure,
        )

        // 429 + Retry-After (delta seconds AND RFC-1123 HTTP-date) -> RateLimited(expectedInstant).
        server.enqueueScenario(
            ArchiveScenario.default().copy(
                sourcesOverride = {
                    LocalArchiveServer.jsonResponse("""{"message":"Too many requests"}""", 429)
                        .setHeader("Retry-After", "120")
                },
            ),
        )
        val deltaRateLimit = expectAppFailure { deps.openArchiverApi.sources(stamp) }
        assertEquals(
            AppFailure.RateLimited(ArchiveScenario.FIXTURE_DEVICE_CLOCK.plusSeconds(120)),
            deltaRateLimit.failure,
        )

        server.enqueueScenario(
            ArchiveScenario.default().copy(
                sourcesOverride = {
                    LocalArchiveServer.jsonResponse("""{"message":"Too many requests"}""", 429)
                        .setHeader("Retry-After", "Tue, 8 Dec 2026 15:35:00 GMT")
                },
            ),
        )
        val dateRateLimit = expectAppFailure { deps.openArchiverApi.sources(stamp) }
        assertEquals(
            AppFailure.RateLimited(Instant.parse("2026-12-08T15:35:00Z")),
            dateRateLimit.failure,
        )

        // PrefetchRunner respects Retry-After (300s > initial 30s backoff) and suppresses immediate re-runs.
        server.enqueueScenario(
            ArchiveScenario.default().copy(
                sourcesOverride = {
                    LocalArchiveServer.jsonResponse("""{"message":"Rate limited"}""", 429)
                        .setHeader("Retry-After", "300")
                },
            ),
        )
        val handle = deps.storageRuntime.getOrOpen(saved.identity)
        handle.recovery.reconcile(saved.identity)
        val settingsRev = handle.settingsRepository.observe().first().revision
        val runner = deps.createPrefetchRunner(runnerClock = fixedClock)
        val prefetchOut = runner.run(stamp, settingsRev)
        assertEquals(PauseReason.NETWORK, prefetchOut.pauseReason)
        val storedStatus = handle.prefetchResultStore.read()
        assertEquals(ArchiveScenario.FIXTURE_DEVICE_CLOCK.plusSeconds(300), storedStatus.notBefore)

        server.clearRequests()
        val suppressedOut = runner.run(stamp, settingsRev)
        assertEquals(PauseReason.NETWORK, suppressedOut.pauseReason)
        assertTrue("Prefetch must not hit server before Retry-After notBefore", server.requests().isEmpty())
    }

    @Test
    fun emptyMailListAndProfileOkWithArchiveFailureProduceExactCapabilities() = runBlocking<Unit> {
        val server = track(LocalArchiveServer()).apply { start(requireClientCertificate = false) }
        val deps = track(IntegrationAppDependencies(trustedCa = server.ca, tag = "capabilities"))

        // Case A: Empty mail list -> sources AVAILABLE, archive UNVERIFIED, search AVAILABLE; commit & empty browse succeed.
        server.enqueueScenario(ArchiveScenario.default().copy(mails = emptyList()))
        val emptyDraft = deps.connectionRepository.createDraft(server.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)
        val emptyVerified = deps.connectionRepository.test(emptyDraft.handle.id)
        assertEquals(
            ConnectionCapabilities(Capability.AVAILABLE, Capability.UNVERIFIED, Capability.AVAILABLE),
            emptyVerified.capabilities,
        )
        deps.connectionRepository.commit(emptyVerified, confirmIdentityChange = false)
        val mailFlow = deps.mailRepository.list(ListQuery())
        deps.mailRepository.refresh()
        val emptyWindow = mailFlow.first()
        assertTrue(emptyWindow.items.isEmpty())
        assertTrue(emptyWindow.failedSources.isEmpty())
        assertTrue(emptyWindow.endReached)
        assertTrue(emptyWindow.orderingComplete)

        // Case B: Profile OK + source list JSON 403 -> archive DENIED and commit MUST fail with CapabilityDenied.
        server.enqueueScenario(
            ArchiveScenario.default().copy(
                sourcePageOverride = { _, _ -> LocalArchiveServer.jsonResponse("""{"message":"Forbidden"}""", 403) },
            ),
        )
        val listDeniedDraft = deps.connectionRepository.createDraft(server.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)
        val listDenied = deps.connectionRepository.test(listDeniedDraft.handle.id)
        assertEquals(
            ConnectionCapabilities(Capability.AVAILABLE, Capability.DENIED, Capability.AVAILABLE),
            listDenied.capabilities,
        )
        assertEquals(AppFailure.CapabilityDenied, listDenied.archiveFailure)
        assertEquals(
            AppFailure.CapabilityDenied,
            expectAppFailure { deps.connectionRepository.commit(listDenied, confirmIdentityChange = false) }.failure,
        )

        // Case C: Profile OK + sources OK + list OK + detail JSON 403 -> archive DENIED and commit MUST fail.
        server.enqueueScenario(
            ArchiveScenario.default().copy(
                detailOverride = { _, _ -> LocalArchiveServer.jsonResponse("""{"message":"Forbidden"}""", 403) },
            ),
        )
        val detailDeniedDraft = deps.connectionRepository.createDraft(server.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)
        val detailDenied = deps.connectionRepository.test(detailDeniedDraft.handle.id)
        assertEquals(Capability.AVAILABLE, detailDenied.capabilities.sources)
        assertEquals(Capability.DENIED, detailDenied.capabilities.archive)
        assertEquals(AppFailure.CapabilityDenied, detailDenied.archiveFailure)
        assertEquals(
            AppFailure.CapabilityDenied,
            expectAppFailure { deps.connectionRepository.commit(detailDenied, confirmIdentityChange = false) }.failure,
        )

        // Case D: Profile OK + sources JSON 403 -> sources DENIED, archive UNVERIFIED, commit MUST fail.
        server.enqueueScenario(
            ArchiveScenario.default().copy(
                sourcesOverride = { LocalArchiveServer.jsonResponse("""{"message":"Forbidden"}""", 403) },
            ),
        )
        val sourcesDeniedDraft = deps.connectionRepository.createDraft(server.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)
        val sourcesDenied = deps.connectionRepository.test(sourcesDeniedDraft.handle.id)
        assertEquals(Capability.DENIED, sourcesDenied.capabilities.sources)
        assertEquals(Capability.UNVERIFIED, sourcesDenied.capabilities.archive)
        assertEquals(AppFailure.CapabilityDenied, sourcesDenied.sourcesFailure)
        assertEquals(
            AppFailure.CapabilityDenied,
            expectAppFailure { deps.connectionRepository.commit(sourcesDenied, confirmIdentityChange = false) }.failure,
        )

        // Case E: Profile OK + sources OK + archive OK + search JSON 403 -> search DENIED, commit SUCCEEDS.
        server.enqueueScenario(
            ArchiveScenario.default().copy(
                searchOverride = { LocalArchiveServer.jsonResponse("""{"message":"Search denied"}""", 403) },
            ),
        )
        val searchDeniedDraft = deps.connectionRepository.createDraft(server.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)
        val searchDenied = deps.connectionRepository.test(searchDeniedDraft.handle.id)
        assertEquals(
            ConnectionCapabilities(Capability.AVAILABLE, Capability.AVAILABLE, Capability.DENIED),
            searchDenied.capabilities,
        )
        assertEquals(AppFailure.CapabilityDenied, searchDenied.searchFailure)
        val committed = deps.connectionRepository.commit(searchDenied, confirmIdentityChange = false)
        assertEquals(ArchiveScenario.FIXTURE_USER_ID, committed.identity.userId)
    }

    @Test
    fun profileDateAndDeviceClockAreIndependentlyControlledForBaselineAndFallback() = runBlocking<Unit> {
        val deviceClockInstant = Instant.parse("2026-12-08T17:45:00Z")
        // Non-UTC zone (+08:00 -> local date 2026-12-09) ensures verifier explicitly uses UTC (2026-12-08) for dateTo.
        val skewedDeviceClock = Clock.fixed(deviceClockInstant, ZoneOffset.ofHours(8))
        val profileDateInstant = Instant.parse("2026-12-08T09:00:00Z")

        val server = track(
            LocalArchiveServer(
                initialScenario = ArchiveScenario.default().copy(
                    profileDateHeader = "Tue, 8 Dec 2026 09:00:00 GMT",
                    otherEndpointsDateHeader = "Mon, 7 Dec 2026 01:00:00 GMT",
                ),
            ),
        ).apply { start(requireClientCertificate = false) }
        val deps = track(
            IntegrationAppDependencies(trustedCa = server.ca, clock = skewedDeviceClock, tag = "clocks"),
        )

        // Case A: Profile Date header present -> baseline uses Profile Date (NOT device clock, NOT other endpoints).
        val draftA = deps.connectionRepository.createDraft(server.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)
        val verifiedA = deps.connectionRepository.test(draftA.handle.id)
        assertEquals(profileDateInstant, verifiedA.baselineCandidate)
        assertFalse(verifiedA.deviceClockFallback)
        val searchProbe = server.requests().last { it.requestUrl!!.encodedPath == "/oa/api/v1/search" }
        assertEquals("2026-12-08", searchProbe.requestUrl!!.queryParameter("dateTo"))

        // Case B: Profile Date absent -> falls back to device clock even though sources/search still send Date headers.
        server.enqueueScenario(
            ArchiveScenario.default().copy(
                profileDateHeader = null,
                otherEndpointsDateHeader = "Mon, 7 Dec 2026 01:00:00 GMT",
            ),
        )
        val draftB = deps.connectionRepository.createDraft(server.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)
        val verifiedB = deps.connectionRepository.test(draftB.handle.id)
        assertEquals(deviceClockInstant, verifiedB.baselineCandidate)
        assertTrue(verifiedB.deviceClockFallback)
    }

    @Test
    fun storageDownloadWithoutContentLengthStreamsAndEnforcesActualByteCap() = runBlocking<Unit> {
        val chunkedPayload = ByteArray(96 * 1024) { i -> ((i * 17 + 3) and 0xFF).toByte() }
        val oversizedPayload = ByteArray(128 * 1024) { i -> ((i * 29 + 5) and 0xFF).toByte() }
        val chunkedPath = "2026/12/08/chunked-no-length.bin"
        val oversizedPath = "2026/12/08/chunked-oversized.bin"

        val baseMail = ArchiveScenario.defaultMails().first().copy(
            attachments = listOf(
                FixtureRemoteAttachment(
                    id = "att-chunked",
                    filename = "streamed.bin",
                    mimeType = "application/octet-stream",
                    sizeBytes = null, // Unknown size declared by API as well.
                    storagePath = chunkedPath,
                ),
            ),
        )
        val scenario = ArchiveScenario.default().copy(
            mails = listOf(baseMail),
            storageByPath = mapOf(
                chunkedPath to FixtureStorageObject(
                    bytes = chunkedPayload,
                    contentType = "application/octet-stream",
                    omitContentLength = true,
                    chunkSize = 4096,
                ),
                oversizedPath to FixtureStorageObject(
                    bytes = oversizedPayload,
                    contentType = "application/octet-stream",
                    omitContentLength = true,
                    chunkSize = 4096,
                ),
            ),
        )
        // HTTP/1.1 ensures MockWebServer emits genuine chunked transfer framing with no Content-Length header.
        val server = track(LocalArchiveServer(http1Only = true, initialScenario = scenario)).apply {
            start(requireClientCertificate = false)
        }
        val deps = track(IntegrationAppDependencies(trustedCa = server.ca, tag = "chunked-storage"))
        val (saved, stamp) = deps.connectAndCommit(server.rawAddress("/oa"))

        // Confirm raw wire response genuinely lacks Content-Length header.
        val rawCheckClient = IntegrationClientFactory.createWithTestCa(
            base = server.apiBaseUrl(),
            token = { ArchiveScenario.FIXTURE_TOKEN },
            tls = null,
            trustedCa = server.ca,
        )
        try {
            val url = server.apiBaseUrl("/oa/api/v1/storage/download")
                .newBuilder()
                .addQueryParameter("path", chunkedPath)
                .build()
            rawCheckClient.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertNull("Fixture storage response must omit Content-Length", resp.header("Content-Length"))
                assertEquals(-1L, resp.body!!.contentLength())
                assertEquals("chunked", resp.header("Transfer-Encoding"))
                assertArrayEquals(chunkedPayload, resp.body!!.bytes())
            }
        } finally {
            rawCheckClient.dispatcher.cancelAll()
            rawCheckClient.connectionPool.evictAll()
            rawCheckClient.dispatcher.executorService.shutdownNow()
        }

        // End-to-end AttachmentRepository streams chunked unknown-length attachment into encrypted cache.
        val mailKey = MailKey(saved.identity, baseMail.id)
        deps.bodyRepository.ensureBody(mailKey, FetchPriority.FOREGROUND).use { handle ->
            val remoteRef = handle.attachments.filterIsInstance<AttachmentRef.Remote>().single()
            assertNull(remoteRef.reference.sizeBytes)
            deps.attachmentRepository.obtain(mailKey, remoteRef).use { cached ->
                val actual = cached.openStream().use { it.readBytes() }
                assertArrayEquals(chunkedPayload, actual)
                assertEquals(chunkedPayload.size.toLong(), cached.plaintextBytes)
            }
        }

        // Unknown-size chunked stream exceeding maxBytes aborts with Limit(CONTENT_SIZE).
        val limitError = expectAppFailure {
            deps.remoteContentSource.storage(stamp, oversizedPath, Buffer(), maxBytes = 32 * 1024L)
        }
        assertEquals(AppFailure.Limit, limitError.failure)
        assertEquals(LimitCause.CONTENT_SIZE, limitError.limitCause)
    }

    @Test
    fun searchUsesMillisecondTimestampWithoutArchivedAtAndSortOnlyNeverCallsSearch() = runBlocking<Unit> {
        val server = track(LocalArchiveServer()).apply { start(requireClientCertificate = false) }
        val deps = track(IntegrationAppDependencies(trustedCa = server.ca, tag = "search-contract"))
        val (saved, _) = deps.connectAndCommit(server.rawAddress("/oa"))

        // 1. Millisecond timestamp without archivedAt; ReadStateStore keeps ReadStatus.UNKNOWN.
        val onlineResult = deps.searchRepository.search(
            SearchQuery(keywords = "Contract", sort = SearchSort.DATE_DESC),
            SearchScope.ONLINE,
        )
        assertEquals(SearchScope.ONLINE, onlineResult.scope)
        val hit = onlineResult.page.items.single()
        assertSearchTimestampContract(
            item = hit,
            expectedMillis = ArchiveScenario.FIXTURE_SEARCH_TIMESTAMP_MILLIS,
        )
        val services = deps.identityServices(saved.identity)
        val readStatus = services.readStateStore.observe(hit.key, ReadFacts(hit.sentAt, hit.archivedAt)).first()
        assertEquals(
            "Post-baseline search hit without archivedAt must stay UNKNOWN, never guessed UNREAD",
            ReadStatus.UNKNOWN,
            readStatus,
        )

        // 2. Empty keywords + sort-only must NOT invoke /search across SearchQuery, SearchRepository, and ViewModel.
        assertFalse(SearchQuery(keywords = "", sort = SearchSort.DATE_DESC).hasRealCriteria())
        assertFalse(SearchQuery(keywords = "   ", sort = SearchSort.DATE_ASC).hasRealCriteria())
        assertFalse(SearchQuery(keywords = "", sort = SearchSort.RELEVANCE).hasRealCriteria())

        val vm = withContext(Dispatchers.Main) {
            MailSearchViewModel(
                searchRepository = deps.searchRepository,
                readStateStore = services.readStateStore,
                loadSources = { emptyList() },
            )
        }
        assertSortOnlyNeverCallsSearch(server) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    deps.searchRepository.search(
                        SearchQuery(keywords = "   ", sort = SearchSort.DATE_ASC),
                        SearchScope.ONLINE,
                    )
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    deps.searchRepository.search(
                        SearchQuery(keywords = "", sort = SearchSort.RELEVANCE),
                        SearchScope.ONLINE,
                    )
                }
            }
            withContext(Dispatchers.Main) {
                vm.update(SearchForm(keywords = "   ", sort = SearchSort.DATE_ASC))
                vm.search()
                assertNotNull("Sort-only form must report local validation error", vm.state.value.formError)
                vm.update(SearchForm(keywords = "", sort = SearchSort.RELEVANCE))
                vm.search()
                assertNotNull("Empty relevance-only form must report local validation error", vm.state.value.formError)
            }
        }

        // 3. Empty keywords WITH a real filter (source UUID) DOES call /search and succeeds.
        server.clearRequests()
        val sourceFiltered = deps.searchRepository.search(
            SearchQuery(
                keywords = "",
                sources = setOf(ArchiveScenario.FIXTURE_SOURCE_1_ID),
                sort = SearchSort.DATE_ASC,
            ),
            SearchScope.ONLINE,
        )
        assertEquals(1, sourceFiltered.page.items.size)
        val searchReq = server.requests().single()
        assertEquals("/oa/api/v1/search", searchReq.requestUrl!!.encodedPath)
        assertNull(searchReq.requestUrl!!.queryParameter("keywords"))
        assertEquals(ArchiveScenario.FIXTURE_SOURCE_1_ID, searchReq.requestUrl!!.queryParameter("sources"))
        assertEquals("date_asc", searchReq.requestUrl!!.queryParameter("sort"))
    }

    @Test
    fun detailProbeAndPrefetchRecordExactGetAuditCountsWithoutWritesOrReadRecordMutation() = runBlocking<Unit> {
        val server = track(LocalArchiveServer()).apply { start(requireClientCertificate = false) }
        val deps = track(IntegrationAppDependencies(trustedCa = server.ca, tag = "audit-counts"))

        // Phase 1: Connection verification probes at most ONE detail endpoint with GET only, zero local read mutations.
        val (saved, stamp) = deps.connectAndCommit(server.rawAddress("/oa"))
        val handle = deps.storageRuntime.getOrOpen(saved.identity)
        assertAuditOnlyGetAndNoReadMutation(
            requests = server.requests(),
            expectedDetailGets = 1,
            expectedStorageGets = 0,
            readRecordExists = { id -> handle.userStateDatabase.readRecordDao().findByMailId(id) != null },
            mailIds = listOf("mail-0001", "mail-0002"),
        )

        // Phase 2: Automatic prefetch fetches BOTH candidate details (2 GETs), zero standalone storage GETs,
        // zero server writes, and ZERO local read_record mutations.
        server.clearRequests()
        handle.recovery.reconcile(saved.identity)
        val settingsRevision = handle.settingsRepository.observe().first().revision
        val runner = deps.createPrefetchRunner()
        val prefetchResult = runner.run(stamp, settingsRevision)
        assertEquals(2, prefetchResult.completed)
        assertEquals(0, prefetchResult.failed)
        assertEquals(PauseReason.NONE, prefetchResult.pauseReason)

        assertAuditOnlyGetAndNoReadMutation(
            requests = server.requests(),
            expectedDetailGets = 2,
            expectedStorageGets = 0,
            readRecordExists = { id -> handle.userStateDatabase.readRecordDao().findByMailId(id) != null },
            mailIds = listOf("mail-0001", "mail-0002"),
        )

        // Both bodies are READY in MailCacheDatabase, yet ReadStateStore still reports UNREAD (post-baseline).
        val cachedStates = handle.cacheManager.readExistingCache(stamp) { db ->
            listOf("mail-0001", "mail-0002").associateWith { id -> db.mailDao().findById(id)?.bodyState }
        }!!
        assertEquals(CacheBodyState.READY, cachedStates["mail-0001"])
        assertEquals(CacheBodyState.READY, cachedStates["mail-0002"])

        val services = deps.identityServices(saved.identity)
        val mail1Key = MailKey(saved.identity, "mail-0001")
        val mail2Key = MailKey(saved.identity, "mail-0002")
        val mail1Facts = ReadFacts(
            sentAt = Instant.parse("2026-12-08T11:15:00Z"),
            archivedAt = Instant.parse("2026-12-08T11:16:00Z"),
        )
        val mail2Facts = ReadFacts(
            sentAt = Instant.parse("2026-12-08T12:00:00Z"),
            archivedAt = Instant.parse("2026-12-08T12:01:00Z"),
        )
        assertEquals(ReadStatus.UNREAD, services.readStateStore.observe(mail1Key, mail1Facts).first())
        assertEquals(ReadStatus.UNREAD, services.readStateStore.observe(mail2Key, mail2Facts).first())

        // Re-running prefetch skips already READY mails with 0 additional detail GETs.
        server.clearRequests()
        val secondRun = runner.run(stamp, settingsRevision)
        assertEquals(0, secondRun.completed)
        assertEquals(2, secondRun.skipped)
        assertEquals(0, countDetailGets(server.requests()))

        // Phase 3: Foreground presentation marks ONLY the opened mail locally read, with 0 network/write requests.
        server.clearRequests()
        deps.openReadingSession(mail1Key).use { session ->
            session.presented(session.id)
        }
        assertTrue("Reading already-prefetched mail should require 0 network requests", server.requests().isEmpty())
        assertEquals(ReadStatus.READ, services.readStateStore.observe(mail1Key, mail1Facts).first())
        assertEquals(ReadStatus.UNREAD, services.readStateStore.observe(mail2Key, mail2Facts).first())
        assertNotNull(handle.userStateDatabase.readRecordDao().findByMailId("mail-0001"))
        assertNull(handle.userStateDatabase.readRecordDao().findByMailId("mail-0002"))
    }

    @Test
    fun resourceDenialEvidenceRulesProtectCacheOnAmbiguityAndWithdrawOnlyConfirmedUnavailable() = runBlocking<Unit> {
        val att2Path = "2026/12/08/att-0002.bin"
        val att2Bytes = ByteArray(4096) { i -> ((i * 13 + 1) and 0xFF).toByte() }
        val baseMails = ArchiveScenario.defaultMails().let { defaults ->
            listOf(
                defaults[0],
                defaults[1].copy(
                    hasAttachments = true,
                    attachments = listOf(
                        FixtureRemoteAttachment(
                            id = "att-0002",
                            filename = "ops-notes.bin",
                            mimeType = "application/octet-stream",
                            sizeBytes = att2Bytes.size.toLong(),
                            storagePath = att2Path,
                        ),
                    ),
                ),
            )
        }
        val baseStorage = ArchiveScenario.defaultStorage() + (att2Path to FixtureStorageObject(att2Bytes))
        val baseScenario = ArchiveScenario.default().copy(mails = baseMails, storageByPath = baseStorage)

        val server = track(LocalArchiveServer(initialScenario = baseScenario)).apply {
            start(requireClientCertificate = false)
        }
        val deps = track(IntegrationAppDependencies(trustedCa = server.ca, tag = "withdrawal"))
        val (saved, stamp) = deps.connectAndCommit(server.rawAddress("/oa"))
        val handle = deps.storageRuntime.getOrOpen(saved.identity)
        val services = deps.identityServices(saved.identity)

        val mail1Key = MailKey(saved.identity, "mail-0001")
        val mail2Key = MailKey(saved.identity, "mail-0002")

        // Cache both mail bodies and both remote attachments, plus a local read record for mail-0001.
        deps.bodyRepository.ensureBody(mail1Key, FetchPriority.FOREGROUND).use { body1 ->
            val att1 = body1.attachments.filterIsInstance<AttachmentRef.Remote>().single()
            deps.attachmentRepository.obtain(mail1Key, att1).close()
        }
        deps.bodyRepository.ensureBody(mail2Key, FetchPriority.FOREGROUND).use { body2 ->
            val att2 = body2.attachments.filterIsInstance<AttachmentRef.Remote>().single()
            deps.attachmentRepository.obtain(mail2Key, att2).close()
        }
        services.readStateStore.markOpened(mail1Key)

        val executor = deps.resourceWithdrawalExecutorFor(saved.identity)
        val limits = ContentLimits(1024 * 1024L, detailResponseLimit(1024 * 1024L))

        // 1. Isolated JSON 404 on mail-0001 -> AMBIGUOUS_REJECTION, MUST NOT auto-wipe cache!
        server.enqueueScenario(
            baseScenario.copy(
                detailOverride = { id, _ ->
                    if (id == "mail-0001") LocalArchiveServer.jsonResponse("""{"message":"Not found"}""", 404) else null
                },
            ),
        )
        assertEquals(
            AppFailure.ResourceUnconfirmed,
            expectAppFailure { deps.remoteContentSource.detail(stamp, "mail-0001", limits, Buffer()) }.failure,
        )
        val isolated404Obs = listOf(
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.JSON_OBJECT,
                endpointContractMatched = true,
                explicitRetry = false,
            ),
        )
        val isolatedEvidence = executor.applyPolicy(mail1Key, isolated404Obs)
        assertEvidencePreservesCacheOnAmbiguousRejection(
            evidence = isolatedEvidence,
            expectedEvidence = AccessEvidence.AMBIGUOUS_REJECTION,
            mailStillCachedReady = isMailCachedReady(handle, stamp, "mail-0001"),
        )

        // 2. Gateway HTML 403 -> NETWORK_OR_GATEWAY, cache untouched.
        server.enqueueScenario(
            baseScenario.copy(
                detailOverride = { id, _ ->
                    if (id == "mail-0001") LocalArchiveServer.htmlResponse("<html>WAF Denied</html>", 403) else null
                },
            ),
        )
        assertEquals(
            AppFailure.Gateway,
            expectAppFailure { deps.remoteContentSource.detail(stamp, "mail-0001", limits, Buffer()) }.failure,
        )
        val htmlGatewayObs = listOf(
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                transportFailure = AppFailure.Gateway,
                httpStatus = 403,
                bodyShape = BoundedBodyShape.HTML_DOCUMENT,
                explicitRetry = true,
            ),
        )
        val htmlEvidence = executor.applyPolicy(mail1Key, htmlGatewayObs)
        assertEvidencePreservesCacheOnAmbiguousRejection(
            evidence = htmlEvidence,
            expectedEvidence = AccessEvidence.NETWORK_OR_GATEWAY,
            mailStillCachedReady = isMailCachedReady(handle, stamp, "mail-0001"),
        )

        // 3. Gateway generic JSON 403 (profile control ALSO returns 403) -> AMBIGUOUS_REJECTION, cache untouched.
        server.enqueueScenario(
            baseScenario.copy(
                profileOverride = { LocalArchiveServer.jsonResponse("""{"error":"proxy"}""", 403) },
                detailOverride = { _, _ -> LocalArchiveServer.jsonResponse("""{"error":"proxy"}""", 403) },
            ),
        )
        assertEquals(
            AppFailure.CapabilityDenied,
            expectAppFailure { deps.remoteContentSource.detail(stamp, "mail-0001", limits, Buffer()) }.failure,
        )
        val gatewayProfileStatus = deps.sessionNetwork.client(stamp).newCall(
            Request.Builder().url(server.apiBaseUrl("/oa/api/v1/users/profile")).get().build(),
        ).execute().use { it.code }
        assertEquals(403, gatewayProfileStatus)
        val gatewayJsonObs = listOf(
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                httpStatus = 403,
                bodyShape = BoundedBodyShape.JSON_OBJECT,
                endpointContractMatched = true,
                profileControl = ControlProbeOutcome.FAILED,
                readableResourceControl = ControlProbeOutcome.NOT_RUN,
                explicitRetry = false,
            ),
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                httpStatus = 403,
                bodyShape = BoundedBodyShape.JSON_OBJECT,
                endpointContractMatched = true,
                profileControl = ControlProbeOutcome.FAILED,
                readableResourceControl = ControlProbeOutcome.NOT_RUN,
                explicitRetry = true,
            ),
        )
        val gatewayJsonEvidence = executor.applyPolicy(mail1Key, gatewayJsonObs)
        assertEvidencePreservesCacheOnAmbiguousRejection(
            evidence = gatewayJsonEvidence,
            expectedEvidence = AccessEvidence.AMBIGUOUS_REJECTION,
            mailStillCachedReady = isMailCachedReady(handle, stamp, "mail-0001"),
        )

        // 4. Confirmed target unavailable: initial 404 + profile 200 control + mail-0002 200 control + explicit retry 404.
        server.enqueueScenario(
            baseScenario.copy(
                detailOverride = { id, _ ->
                    if (id == "mail-0001") LocalArchiveServer.jsonResponse("""{"message":"Not found"}""", 404) else null
                },
            ),
        )
        val initialErr = expectAppFailure { deps.remoteContentSource.detail(stamp, "mail-0001", limits, Buffer()) }
        assertEquals(AppFailure.ResourceUnconfirmed, initialErr.failure)

        // Real control probes against LocalArchiveServer: /users/profile 200 OK AND readable mail-0002 200 OK.
        val controlProfileStatus = deps.sessionNetwork.client(stamp).newCall(
            Request.Builder().url(server.apiBaseUrl("/oa/api/v1/users/profile")).get().build(),
        ).execute().use { it.code }
        assertEquals(200, controlProfileStatus)
        val readableControl = deps.remoteContentSource.detail(stamp, "mail-0002", limits, Buffer())
        assertEquals("mail-0002", readableControl.summary.key.id)

        // Explicit retry on mail-0001 still returns JSON 404.
        val retryErr = expectAppFailure { deps.remoteContentSource.detail(stamp, "mail-0001", limits, Buffer()) }
        assertEquals(AppFailure.ResourceUnconfirmed, retryErr.failure)

        val confirmedDetailObs = listOf(
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.JSON_OBJECT,
                endpointContractMatched = true,
                explicitRetry = false,
            ),
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.JSON_OBJECT,
                endpointContractMatched = true,
                profileControl = ControlProbeOutcome.SUCCEEDED,
                readableResourceControl = ControlProbeOutcome.SUCCEEDED,
                explicitRetry = true,
            ),
        )
        val confirmedEvidence = executor.applyPolicy(mail1Key, confirmedDetailObs)
        assertEquals(AccessEvidence.CONFIRMED_RESOURCE_UNAVAILABLE, confirmedEvidence)

        // Confirmed withdrawal removes mail-0001 from MailCacheDatabase and stops showing it in cached list,
        // while keeping mail-0002 cached and preserving non-sensitive local read_record for mail-0001.
        val afterMail1Withdraw = handle.cacheManager.readExistingCache(stamp) { db ->
            Triple(
                db.mailDao().findById("mail-0001"),
                db.bodyManifestDao().findByMailId("mail-0001"),
                db.attachmentDao().findByMailId("mail-0001"),
            )
        }!!
        assertNull("Withdrawn mail row must be removed", afterMail1Withdraw.first)
        assertNull("Withdrawn mail manifest must be removed", afterMail1Withdraw.second)
        assertTrue("Withdrawn mail attachments must be removed", afterMail1Withdraw.third.isEmpty())
        assertTrue("Unrelated mail-0002 must stay READY", isMailCachedReady(handle, stamp, "mail-0002"))
        assertNotNull(
            "Non-sensitive local read_record must remain intact after cache withdrawal",
            handle.userStateDatabase.readRecordDao().findByMailId("mail-0001"),
        )

        val cachedListFlow = deps.mailRepository.list(ListQuery(cachedOnly = true))
        deps.mailRepository.refresh()
        assertEquals(listOf("mail-0002"), cachedListFlow.first().items.map { it.key.id })

        // 5. Confirmed single-attachment unavailable: storage plain-text 404 + readable parent detail missing att-0002.
        val scenarioWithoutAtt2 = baseScenario.copy(
            mails = baseMails.map { m ->
                if (m.id == "mail-0002") m.copy(attachments = emptyList(), hasAttachments = false) else m
            },
            storageByPath = ArchiveScenario.defaultStorage(), // att2Path removed -> plain-text 404
        )
        server.enqueueScenario(scenarioWithoutAtt2)
        assertEquals(
            AppFailure.ResourceUnconfirmed,
            expectAppFailure { deps.remoteContentSource.storage(stamp, att2Path, Buffer(), 64_000L) }.failure,
        )
        val parentDetail = deps.remoteContentSource.detail(stamp, "mail-0002", limits, Buffer())
        assertTrue("Parent detail confirms att-0002 is absent", parentDetail.attachments.none { it.id == "att-0002" })
        assertEquals(
            AppFailure.ResourceUnconfirmed,
            expectAppFailure { deps.remoteContentSource.storage(stamp, att2Path, Buffer(), 64_000L) }.failure,
        )

        val confirmedAttachmentObs = listOf(
            ResourceAccessObservation(
                endpoint = AccessEndpoint.STORAGE,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.PLAIN_TEXT,
                endpointContractMatched = true,
                explicitRetry = false,
            ),
            ResourceAccessObservation(
                endpoint = AccessEndpoint.STORAGE,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.PLAIN_TEXT,
                endpointContractMatched = true,
                profileControl = ControlProbeOutcome.SUCCEEDED,
                readableResourceControl = ControlProbeOutcome.SUCCEEDED,
                explicitRetry = true,
                parentDetailStatus = ParentDetailStatus.READABLE_ATTACHMENT_MISSING,
            ),
        )
        val attWithdrawEvidence = executor.applyPolicy(mail2Key, confirmedAttachmentObs, attachmentId = "att-0002")
        assertEquals(AccessEvidence.CONFIRMED_RESOURCE_UNAVAILABLE, attWithdrawEvidence)

        val remainingAttsForMail2 = handle.cacheManager.readExistingCache(stamp) { db ->
            db.attachmentDao().findByMailId("mail-0002")
        }!!
        assertTrue("Withdrawn attachment att-0002 must be removed", remainingAttsForMail2.none { it.remoteAttachmentId == "att-0002" })
        assertTrue("Parent mail-0002 body must remain READY after single-attachment withdrawal", isMailCachedReady(handle, stamp, "mail-0002"))
    }

    @Test
    fun redProofContractAssertionsCatchBrokenApiAndWithdrawalImplementations() = runBlocking<Unit> {
        // RED-proof 1: A broken client that follows cross-origin 302 hits redirectTarget -> assertion MUST fail.
        val primary = track(LocalArchiveServer()).apply { start(requireClientCertificate = false) }
        val target = track(
            LocalArchiveServer(initialScenario = ArchiveScenario.default().copy(expectedApiKey = null)),
        ).apply { start(requireClientCertificate = false) }
        primary.enqueueScenario(
            ArchiveScenario.default().copy(
                sourcesOverride = {
                    MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", target.apiBaseUrl("/oa/api/v1/users/profile").toString())
                },
            ),
        )
        // Broken client bypasses origin/redirect protections to prove redirectTarget records the hit.
        val trust = okhttp3.tls.HandshakeCertificates.Builder()
            .addTrustedCertificate(primary.ca.certificate)
            .addTrustedCertificate(target.ca.certificate)
            .build()
        val rawBroken = okhttp3.OkHttpClient.Builder()
            .dns(IntegrationClientFactory.loopbackOnlyDns)
            .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        try {
            assertThrows(AssertionError::class.java) {
                runBlocking {
                    assertCrossOriginRedirectBlocked(target, ArchiveScenario.FIXTURE_TOKEN) {
                        rawBroken.newCall(
                            Request.Builder()
                                .url(primary.apiBaseUrl("/oa/api/v1/ingestion-sources"))
                                .header("X-API-Key", ArchiveScenario.FIXTURE_TOKEN)
                                .get()
                                .build(),
                        ).execute().close()
                    }
                }
            }
            assertEquals("Broken redirect client must actually hit target", 1, target.requests().size)
        } finally {
            rawBroken.dispatcher.cancelAll()
            rawBroken.connectionPool.evictAll()
            rawBroken.dispatcher.executorService.shutdownNow()
        }

        // RED-proof 2: A broken caller that sends /search for sort-only empty query MUST fail assertSortOnlyNeverCallsSearch.
        primary.enqueueScenario(ArchiveScenario.default())
        primary.clearRequests()
        val rawSearchClient = IntegrationClientFactory.createWithTestCa(
            base = primary.apiBaseUrl(),
            token = { ArchiveScenario.FIXTURE_TOKEN },
            tls = null,
            trustedCa = primary.ca,
        )
        try {
            assertThrows(AssertionError::class.java) {
                runBlocking {
                    assertSortOnlyNeverCallsSearch(primary) {
                        val url = primary.apiBaseUrl("/oa/api/v1/search")
                            .newBuilder()
                            .addQueryParameter("sort", "date_asc")
                            .addQueryParameter("page", "1")
                            .addQueryParameter("limit", "50")
                            .build()
                        rawSearchClient.newCall(Request.Builder().url(url).get().build()).execute().close()
                    }
                }
            }
        } finally {
            rawSearchClient.dispatcher.cancelAll()
            rawSearchClient.connectionPool.evictAll()
            rawSearchClient.dispatcher.executorService.shutdownNow()
        }

        // RED-proof 3: A broken prefetch that mutates read_record OR issues a POST write MUST fail assertion.
        primary.clearRequests()
        val detailClient = IntegrationClientFactory.createWithTestCa(
            base = primary.apiBaseUrl(),
            token = { ArchiveScenario.FIXTURE_TOKEN },
            tls = null,
            trustedCa = primary.ca,
        )
        try {
            detailClient.newCall(
                Request.Builder().url(primary.apiBaseUrl("/oa/api/v1/archived-emails/mail-0001")).get().build(),
            ).execute().close()
            assertThrows(AssertionError::class.java) {
                runBlocking {
                    assertAuditOnlyGetAndNoReadMutation(
                        requests = primary.requests(),
                        expectedDetailGets = 1,
                        expectedStorageGets = 0,
                        readRecordExists = { id -> id == "mail-0001" }, // broken: mutated read record during prefetch
                        mailIds = listOf("mail-0001"),
                    )
                }
            }
            detailClient.newCall(
                Request.Builder()
                    .url(primary.apiBaseUrl("/oa/api/v1/archived-emails/mail-0001"))
                    .post(ByteArray(0).toRequestBody(null))
                    .build(),
            ).execute().close()
            assertThrows(AssertionError::class.java) {
                runBlocking {
                    assertAuditOnlyGetAndNoReadMutation(
                        requests = primary.requests(),
                        expectedDetailGets = 2,
                        expectedStorageGets = 0,
                        readRecordExists = { false },
                        mailIds = listOf("mail-0001"),
                    )
                }
            }
        } finally {
            detailClient.dispatcher.cancelAll()
            detailClient.connectionPool.evictAll()
            detailClient.dispatcher.executorService.shutdownNow()
        }

        // RED-proof 4: A broken aggressive policy that wipes cache on ambiguous rejection MUST fail assertion.
        assertThrows(AssertionError::class.java) {
            assertEvidencePreservesCacheOnAmbiguousRejection(
                evidence = AccessEvidence.AMBIGUOUS_REJECTION,
                expectedEvidence = AccessEvidence.AMBIGUOUS_REJECTION,
                mailStillCachedReady = false, // broken: cache wiped on isolated 404
            )
        }

        // RED-proof 5: A broken search DTO decoder that treats timestamp as seconds or fabricates archivedAt MUST fail.
        val id = moe.flinty.oamail.core.IdentityKey("https://archive.example/oa/api/v1/", ArchiveScenario.FIXTURE_USER_ID)
        val brokenSecondsSummary = MailSummary(
            key = MailKey(id, "m-bad"),
            sourceId = ArchiveScenario.FIXTURE_SOURCE_1_ID,
            subject = "Bad",
            senderAddress = "alice@example.test",
            senderName = "Alice",
            recipients = emptyList(),
            sentAt = Instant.ofEpochSecond(ArchiveScenario.FIXTURE_SEARCH_TIMESTAMP_MILLIS), // broken: seconds not ms
            archivedAt = null,
            sizeBytes = null,
            storagePath = null,
            attachments = AttachmentPresence.UNKNOWN,
            completeness = MetadataCompleteness.SEARCH,
        )
        assertThrows(AssertionError::class.java) {
            assertSearchTimestampContract(brokenSecondsSummary, ArchiveScenario.FIXTURE_SEARCH_TIMESTAMP_MILLIS)
        }
        val brokenArchivedAtSummary = brokenSecondsSummary.copy(
            sentAt = Instant.ofEpochMilli(ArchiveScenario.FIXTURE_SEARCH_TIMESTAMP_MILLIS),
            archivedAt = Instant.ofEpochMilli(ArchiveScenario.FIXTURE_SEARCH_TIMESTAMP_MILLIS), // broken: fabricated
        )
        assertThrows(AssertionError::class.java) {
            assertSearchTimestampContract(brokenArchivedAtSummary, ArchiveScenario.FIXTURE_SEARCH_TIMESTAMP_MILLIS)
        }
    }

    @Test
    fun deleteMailsRemovesRemoteReclaimsLocalCacheObjectsReadRecordsAndPreservesOn400() = runBlocking<Unit> {
        val server = track(LocalArchiveServer()).apply { start(requireClientCertificate = false) }
        val deps = track(IntegrationAppDependencies(trustedCa = server.ca, tag = "delete-mails"))
        val (saved, stamp) = deps.connectAndCommit(server.rawAddress("/oa/api/v1"))
        val handle = deps.storageRuntime.getOrOpen(saved.identity)
        val services = deps.identityServices(saved.identity)

        val windowFlow = deps.mailRepository.list(ListQuery())
        deps.mailRepository.refresh()
        assertEquals(listOf("mail-0002", "mail-0001"), windowFlow.first().items.map { it.key.id })

        // Cache full body + remote attachment + local read override for mail-0001.
        val mail1Key = MailKey(saved.identity, "mail-0001")
        deps.bodyRepository.ensureBody(mail1Key, FetchPriority.FOREGROUND).use { body ->
            val remoteRef = body.attachments.filterIsInstance<AttachmentRef.Remote>().single()
            deps.attachmentRepository.obtain(mail1Key, remoteRef).use { /* cached on disk */ }
        }
        services.readStateStore.markOpened(mail1Key)

        val cachedObjectFilesBefore = handle.cacheManager.readExistingCache(stamp) { db ->
            withContext(Dispatchers.IO) {
                db.cacheObjectDao().findByMailId("mail-0001").map { obj ->
                    handle.objectStore.objectFile(moe.flinty.oamail.cache.ObjectId(obj.objectId))
                }
            }
        }.orEmpty()
        assertTrue("Expected cached encrypted object files for mail-0001", cachedObjectFilesBefore.isNotEmpty())
        assertTrue(cachedObjectFilesBefore.all { it.exists() })
        assertNotNull(handle.userStateDatabase.readRecordDao().findByMailId("mail-0001"))

        server.clearRequests()
        val result = deps.mailRepository.deleteMails(listOf("mail-0001"))
        assertTrue(result.allSucceeded)
        assertEquals(setOf("mail-0001"), result.deletedIds)
        assertTrue(result.failedById.isEmpty())

        val deleteReq = server.requests().single()
        assertEquals("DELETE", deleteReq.method)
        assertEquals("/oa/api/v1/archived-emails/mail-0001", deleteReq.requestUrl!!.encodedPath)
        assertEquals(ArchiveScenario.FIXTURE_TOKEN, deleteReq.getHeader("X-API-Key"))
        assertNull(deleteReq.getHeader("Authorization"))

        // Active window, all 5 mail_cache.db tables, encrypted files, and read_record must be cleaned up.
        assertEquals(listOf("mail-0002"), windowFlow.first().items.map { it.key.id })
        handle.cacheManager.readExistingCache(stamp) { db ->
            withContext(Dispatchers.IO) {
                assertNull(db.mailDao().findById("mail-0001"))
                assertTrue(db.mailSourceDao().findSourcesForMail("mail-0001").isEmpty())
                assertTrue(db.cacheObjectDao().findByMailId("mail-0001").isEmpty())
                assertNull(db.bodyManifestDao().findByMailId("mail-0001"))
                assertTrue(db.attachmentDao().findByMailId("mail-0001").isEmpty())
                assertNotNull("Untouched mail-0002 must remain cached", db.mailDao().findById("mail-0002"))
            }
        }
        assertTrue("Deleted mail's encrypted objects must be removed from disk", cachedObjectFilesBefore.none { it.exists() })
        assertNull("Deleted mail's read_record must be removed", handle.userStateDatabase.readRecordDao().findByMailId("mail-0001"))

        // When server has deletion disabled (400), deleteMails reports DELETION_DISABLED_OR_BLOCKED and preserves local state.
        server.enqueueScenario(ArchiveScenario.default().copy(deletionEnabled = false))
        val disabledResult = deps.mailRepository.deleteMails(listOf("mail-0002"))
        assertFalse(disabledResult.allSucceeded)
        assertTrue(disabledResult.deletedIds.isEmpty())
        assertEquals(
            mapOf("mail-0002" to MailDeleteFailureReason.DELETION_DISABLED_OR_BLOCKED),
            disabledResult.failedById,
        )
        assertEquals(listOf("mail-0002"), windowFlow.first().items.map { it.key.id })
        assertNotNull(
            handle.cacheManager.readExistingCache(stamp) { db ->
                withContext(Dispatchers.IO) { db.mailDao().findById("mail-0002") }
            },
        )
    }

    private suspend fun assertCrossOriginRedirectBlocked(
        redirectTarget: LocalArchiveServer,
        tokenSecret: String,
        action: suspend () -> Any?,
    ) {
        val targetBefore = redirectTarget.requests().size
        val error = expectAppFailure(action)
        assertEquals(AppFailure.Redirect, error.failure)
        assertNull(error.cause)
        assertTrue(error.suppressed.isEmpty())
        assertFalse(error.stackTraceToString().contains(tokenSecret))
        assertEquals(
            "Cross-origin redirect target hit count must remain 0",
            targetBefore,
            redirectTarget.requests().size,
        )
    }

    private suspend fun assertSortOnlyNeverCallsSearch(
        server: LocalArchiveServer,
        action: suspend () -> Unit,
    ) {
        val beforeSearch = server.requests().count { it.requestUrl?.encodedPath == "/oa/api/v1/search" }
        action()
        val afterSearch = server.requests().count { it.requestUrl?.encodedPath == "/oa/api/v1/search" }
        assertEquals("Empty keywords + sort-only must not call /search", beforeSearch, afterSearch)
    }

    private suspend fun assertAuditOnlyGetAndNoReadMutation(
        requests: List<RecordedRequest>,
        expectedDetailGets: Int,
        expectedStorageGets: Int,
        readRecordExists: suspend (String) -> Boolean,
        mailIds: List<String>,
    ) {
        val nonGet = requests.filter { it.method != "GET" }
        assertTrue("Client must never send write requests, found: ${nonGet.map { it.method }}", nonGet.isEmpty())
        assertEquals(expectedDetailGets, countDetailGets(requests))
        assertEquals(
            expectedStorageGets,
            requests.count { it.requestUrl?.encodedPath == "/oa/api/v1/storage/download" },
        )
        for (mailId in mailIds) {
            assertFalse(
                "Detail probe / automatic prefetch must not mutate local read_record for $mailId",
                readRecordExists(mailId),
            )
        }
    }

    private fun assertEvidencePreservesCacheOnAmbiguousRejection(
        evidence: AccessEvidence,
        expectedEvidence: AccessEvidence,
        mailStillCachedReady: Boolean,
    ) {
        assertEquals(expectedEvidence, evidence)
        assertTrue("Ambiguous or gateway rejection must never auto-wipe cache", mailStillCachedReady)
    }

    private fun assertSearchTimestampContract(
        item: MailSummary,
        expectedMillis: Long,
    ) {
        assertEquals(Instant.ofEpochMilli(expectedMillis), item.sentAt)
        assertNull("Search hit must not fabricate archivedAt", item.archivedAt)
        assertNull("Search hit must not fabricate sizeBytes", item.sizeBytes)
        assertNull("Search hit must not fabricate storagePath", item.storagePath)
        assertEquals(AttachmentPresence.UNKNOWN, item.attachments)
        assertEquals(MetadataCompleteness.SEARCH, item.completeness)
    }

    private fun countDetailGets(requests: List<RecordedRequest>): Int = requests.count { req ->
        val segs = req.requestUrl?.pathSegments?.dropLastWhile { it.isEmpty() }.orEmpty()
        segs.size == 5 &&
            segs[0] == "oa" &&
            segs[1] == "api" &&
            segs[2] == "v1" &&
            segs[3] == "archived-emails" &&
            segs[4] != "ingestion-source"
    }

    private suspend fun isMailCachedReady(
        handle: moe.flinty.oamail.cache.IdentityStorageHandle,
        stamp: moe.flinty.oamail.core.SessionStamp,
        mailId: String,
    ): Boolean = handle.cacheManager.readExistingCache(stamp) { db ->
        db.mailDao().findById(mailId)?.bodyState == CacheBodyState.READY
    } ?: false

    private suspend fun expectAppFailure(block: suspend () -> Any?): AppFailureException {
        try {
            block()
        } catch (error: AppFailureException) {
            return error
        }
        fail("Expected AppFailureException")
        throw AssertionError("Unreachable")
    }
}
