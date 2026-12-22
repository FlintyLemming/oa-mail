package moe.flinty.oamail.mail

import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.connection.ApiClientFactory
import moe.flinty.oamail.connection.normalizeApiBase
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.ForwardingSource
import okio.GzipSink
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ApiContractTest {
    private var server: MockWebServer? = null
    private val clients = CopyOnWriteArrayList<OkHttpClient>()
    private val calls = CopyOnWriteArrayList<Call>()
    private val closedBodies = CopyOnWriteArrayList<AtomicBoolean>()
    private val canceledBeforeClose = CopyOnWriteArrayList<AtomicBoolean>()
    private var bodyReadLatch: CountDownLatch? = null

    @After
    fun teardown() {
        clients.forEach { client ->
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
        }
        clients.clear()
        calls.clear()
        closedBodies.clear()
        canceledBeforeClose.clear()
        server?.shutdown()
        server = null
    }

    @Test
    fun searchTimestampIsMillisecondsAndMissingFieldsStayUnknown() {
        val identity = IdentityKey("https://archive.example/api/v1/", "u1")
        val input = javaClass.getResourceAsStream("/api/search-page.json")!!
        val page = input.use { MetadataDecoder(identity).search(it) }
        val mail = page.items.single()
        assertEquals(Instant.ofEpochMilli(1796688000000), mail.sentAt)
        assertNull(mail.archivedAt)
        assertNull(mail.sizeBytes)
        assertNull(mail.storagePath)
        assertEquals(AttachmentPresence.UNKNOWN, mail.attachments)
        assertEquals(MetadataCompleteness.SEARCH, mail.completeness)
        assertEquals(1L, page.estimatedTotal)
        assertEquals(1, page.page)
        assertEquals(20, page.limit)
        assertEquals("测试", mail.subject)
        assertEquals("sender@example.test", mail.senderAddress)
        assertEquals("Sender", mail.senderName)
        assertEquals(emptyList<String>(), mail.recipients)
    }

    @Test
    fun profileSourcesArchivePageAndFacetsDecodeRealFixtureShapes() {
        val identity = IdentityKey("https://archive.example/api/v1/", "u1")
        val decoder = MetadataDecoder(identity)

        val profile = javaClass.getResourceAsStream("/api/profile.json")!!.use { decoder.profile(it) }
        assertEquals(ProfileDto("u1"), profile)

        val sources = javaClass.getResourceAsStream("/api/sources.json")!!.use { decoder.sources(it) }
        assertEquals(
            listOf(
                SourceSummary("11111111-1111-4111-8111-111111111111", "Primary Inbox"),
                SourceSummary("22222222-2222-4222-8222-222222222222", "Archive Vault"),
            ),
            sources,
        )

        val archivePage = javaClass.getResourceAsStream("/api/archive-page.json")!!.use { decoder.page(it) }
        assertEquals(1L, archivePage.total)
        assertEquals(1, archivePage.page)
        assertEquals(50, archivePage.limit)
        val item = archivePage.items.single()
        assertEquals(MailKey(identity, "m-list-1"), item.key)
        assertEquals("11111111-1111-4111-8111-111111111111", item.sourceId)
        assertEquals("Quarterly Report", item.subject)
        assertEquals("sender@example.test", item.senderAddress)
        assertEquals("Alice Sender", item.senderName)
        assertEquals(listOf("reader@example.test", "team@example.test"), item.recipients)
        assertEquals(Instant.parse("2026-12-08T10:15:30Z"), item.sentAt)
        assertEquals(Instant.parse("2026-12-08T10:16:00Z"), item.archivedAt)
        assertEquals(4096L, item.sizeBytes)
        assertEquals("2026/12/08/m-list-1.eml", item.storagePath)
        assertEquals(AttachmentPresence.YES, item.attachments)
        assertEquals(MetadataCompleteness.LIST, item.completeness)

        val facets = javaClass.getResourceAsStream("/api/facets.json")!!.use { decoder.facets(it) }
        assertEquals(listOf("reader@example.test", "alerts@example.test"), facets)
    }

    @Test
    fun parseServerInstantHandlesIsoOffsetsAndRejectsInvalidDates() {
        assertEquals(Instant.parse("2026-12-08T10:15:30Z"), parseServerInstant("2026-12-08T10:15:30Z"))
        assertEquals(Instant.parse("2026-12-08T10:15:30.250Z"), parseServerInstant("2026-12-08T10:15:30.250Z"))
        assertEquals(Instant.parse("2026-12-08T02:15:30Z"), parseServerInstant("2026-12-08T10:15:30+08:00"))
        assertNull(parseServerInstant(null))
        assertNull(parseServerInstant(""))
        assertNull(parseServerInstant("2026-12-08"))
        assertNull(parseServerInstant("2026-02-30T10:15:30Z"))
        assertNull(parseServerInstant("not-a-timestamp"))
    }

    @Test
    fun searchDoesNotInferNoAttachmentsOrTurnExtractedAttachmentContentIntoUrls() {
        val identity = IdentityKey("https://archive.example/api/v1/", "u1")
        val decoder = MetadataDecoder(identity)
        val body = """
            {
              "processingTimeMs": 1.5,
              "totalPages": 1,
              "limit": 50,
              "page": 1,
              "total": 2,
              "hits": [
                {
                  "timestamp": 1796688000000,
                  "attachments": [{"filename": "invoice.pdf", "content": "extracted text not a url"}],
                  "bcc": ["c@example.test"],
                  "cc": ["b@example.test"],
                  "to": ["a@example.test"],
                  "subject": "Extracted Only",
                  "fromName": "Sender",
                  "from": "sender@example.test",
                  "ingestionSourceId": "s1",
                  "id": "m-extracted"
                },
                {
                  "id": "m-explicit-false",
                  "ingestionSourceId": "s1",
                  "hasAttachments": false,
                  "timestamp": null
                }
              ]
            }
        """.trimIndent()
        val result = decoder.search(utf8Stream(body))
        assertEquals(2, result.items.size)

        val first = result.items[0]
        assertEquals(AttachmentPresence.UNKNOWN, first.attachments)
        assertNull(first.storagePath)
        assertNull(first.sizeBytes)
        assertNull(first.archivedAt)
        assertEquals(listOf("a@example.test", "b@example.test", "c@example.test"), first.recipients)

        val second = result.items[1]
        assertEquals(AttachmentPresence.NO, second.attachments)
        assertNull(second.sentAt)
        assertNull(second.subject)
    }

    @Test
    fun handlesOutOfOrderFieldsUnknownFieldsEmptySourcesInvalidDatesAndDuplicateMailIds() {
        val identity = IdentityKey("https://archive.example/api/v1/", "u1")
        val decoder = MetadataDecoder(identity)

        assertEquals(emptyList<SourceSummary>(), decoder.sources(utf8Stream("[]")))

        val shuffledList = """
            {
              "limit": 50,
              "extraRoot": {"nested": [1, true, null, "skip-me"]},
              "page": 1,
              "total": 2,
              "items": [
                {
                  "storagePath": "",
                  "sentAt": "invalid-date",
                  "archivedAt": "2026-02-30T00:00:00Z",
                  "unknownItemField": {"a": [{"b": "c"}]},
                  "ingestionSourceId": "s1",
                  "id": "dup-id"
                },
                {
                  "id": "dup-id",
                  "ingestionSourceId": "s2",
                  "hasAttachments": false,
                  "recipients": []
                }
              ]
            }
        """.trimIndent()
        val page = decoder.page(utf8Stream(shuffledList))
        assertEquals(2, page.items.size)
        assertEquals("dup-id", page.items[0].key.id)
        assertEquals("dup-id", page.items[1].key.id)
        assertNull(page.items[0].sentAt)
        assertNull(page.items[0].archivedAt)
        assertNull(page.items[0].storagePath)
        assertEquals(AttachmentPresence.UNKNOWN, page.items[0].attachments)
        assertEquals(AttachmentPresence.NO, page.items[1].attachments)

        val manyFacets = """{"values":["v1","v2","v3","v4","v5","v6","v7","v8","v9","v10","v11","v12"]}"""
        val capped = decoder.facets(utf8Stream(manyFacets))
        assertEquals(10, capped.size)
        assertEquals("v1", capped.first())
        assertEquals("v10", capped.last())
    }

    @Test
    fun missingOrBlankIdsAreContractErrorsAndNeverFabricated() {
        val identity = IdentityKey("https://archive.example/api/v1/", "u1")
        val decoder = MetadataDecoder(identity)

        for (badProfile in listOf("{}", """{"id":""}""", """{"id":"   "}""", """{"data":{"id":"u1"}}""", """{"id":"u1","id":"u2"}""")) {
            val error = assertThrows(AppFailureException::class.java) { decoder.profile(utf8Stream(badProfile)) }
            assertEquals(AppFailure.CorruptContent, error.failure)
        }
        for (badSources in listOf("{}", """[{"name":"NoId"}]""", """[{"id":" ","name":"Blank"}]""", """[{"id":"s1"}]""")) {
            val error = assertThrows(AppFailureException::class.java) { decoder.sources(utf8Stream(badSources)) }
            assertEquals(AppFailure.CorruptContent, error.failure)
        }
        for (badList in listOf(
            """{"items":[{"ingestionSourceId":"s1"}],"total":1,"page":1,"limit":50}""",
            """{"items":[{"id":"   ","ingestionSourceId":"s1"}],"total":1,"page":1,"limit":50}""",
            """{"items":[{"id":"m1"}],"total":1,"page":1,"limit":50}""",
            """{"items":[{"id":"m1","ingestionSourceId":""}],"total":1,"page":1,"limit":50}""",
            """{"items":[],"total":-1,"page":1,"limit":50}""",
            """{"items":[],"total":0,"page":0,"limit":50}""",
            """{"items":[],"total":0,"page":1,"limit":0}""",
            """{"items":[],"total":0,"page":1,"limit":50}{}""",
        )) {
            val error = assertThrows(AppFailureException::class.java) { decoder.page(utf8Stream(badList)) }
            assertEquals(AppFailure.CorruptContent, error.failure)
        }
        for (badSearch in listOf(
            """{"hits":[{"ingestionSourceId":"s1"}],"total":1,"page":1,"limit":50,"totalPages":1,"processingTimeMs":1}""",
            """{"hits":[{"id":"m1","ingestionSourceId":" "}],"total":1,"page":1,"limit":50,"totalPages":1,"processingTimeMs":1}""",
            """{"hits":[],"total":0,"page":1,"limit":50,"totalPages":0}""",
        )) {
            val error = assertThrows(AppFailureException::class.java) { decoder.search(utf8Stream(badSearch)) }
            assertEquals(AppFailure.CorruptContent, error.failure)
        }
    }

    @Test
    fun mergeMetadataPreservesArchiveFieldsWhenSearchArrivesLaterAndNeverFabricatesHigherTimestamps() {
        val identity = IdentityKey("https://archive.example/api/v1/", "u1")
        val key = MailKey(identity, "m1")
        val listSummary = MailSummary(
            key = key,
            sourceId = "s1",
            subject = "Cached Subject",
            senderAddress = "sender@example.test",
            senderName = "Sender",
            recipients = listOf("reader@example.test"),
            sentAt = Instant.parse("2026-12-08T10:00:00Z"),
            archivedAt = Instant.parse("2026-12-08T10:05:00Z"),
            sizeBytes = 2048L,
            storagePath = "2026/m1.eml",
            attachments = AttachmentPresence.YES,
            completeness = MetadataCompleteness.LIST,
        )
        val searchSummary = MailSummary(
            key = key,
            sourceId = "s1",
            subject = "Search Updated Subject",
            senderAddress = null,
            senderName = null,
            recipients = emptyList(),
            sentAt = Instant.parse("2026-12-08T11:00:00Z"),
            archivedAt = null,
            sizeBytes = null,
            storagePath = null,
            attachments = AttachmentPresence.UNKNOWN,
            completeness = MetadataCompleteness.SEARCH,
        )

        val mergedWithSearch = mergeMetadata(listSummary, searchSummary)
        assertEquals(MetadataCompleteness.LIST, mergedWithSearch.completeness)
        assertEquals("Search Updated Subject", mergedWithSearch.subject)
        assertEquals("sender@example.test", mergedWithSearch.senderAddress)
        assertEquals("Sender", mergedWithSearch.senderName)
        assertEquals(listOf("reader@example.test"), mergedWithSearch.recipients)
        assertEquals(Instant.parse("2026-12-08T10:00:00Z"), mergedWithSearch.sentAt)
        assertEquals(Instant.parse("2026-12-08T10:05:00Z"), mergedWithSearch.archivedAt)
        assertEquals(2048L, mergedWithSearch.sizeBytes)
        assertEquals("2026/m1.eml", mergedWithSearch.storagePath)
        assertEquals(AttachmentPresence.YES, mergedWithSearch.attachments)

        val listWithInvalidSentAt = listSummary.copy(sentAt = null, archivedAt = null)
        val upgraded = mergeMetadata(searchSummary, listWithInvalidSentAt)
        assertEquals(MetadataCompleteness.LIST, upgraded.completeness)
        assertNull(upgraded.sentAt)
        assertNull(upgraded.archivedAt)
        assertEquals("2026/m1.eml", upgraded.storagePath)

        val otherKey = MailKey(identity, "m2")
        assertThrows(IllegalArgumentException::class.java) {
            mergeMetadata(listSummary, searchSummary.copy(key = otherKey))
        }
    }

    @Test
    fun enforces64KiBStringLimit32NestingDepthAnd8MiBResponseBudget() {
        val identity = IdentityKey("https://archive.example/api/v1/", "u1")
        val decoder = MetadataDecoder(identity)

        // Exact 64 KiB string (including escaped form) is accepted.
        val exactString = "a".repeat(64 * KIB.toInt())
        val exactProfile = decoder.profile(utf8Stream("""{"id":"u1","unknown":"$exactString"}"""))
        assertEquals("u1", exactProfile.id)

        val exactEscaped = "\\u0061".repeat(64 * KIB.toInt())
        assertEquals("u1", decoder.profile(utf8Stream("""{"id":"u1","unknown":"$exactEscaped"}""")).id)

        // 64 KiB + 1 byte in value, escaped value, multibyte UTF-8, or field name fails with Limit.
        val oversizedCases = listOf(
            """{"id":"u1","unknown":"${"a".repeat(64 * KIB.toInt() + 1)}"}""",
            """{"id":"u1","unknown":"${"\\u0061".repeat(64 * KIB.toInt() + 1)}"}""",
            """{"id":"u1","unknown":"${"雪".repeat(21_846)}"}""",
            """{"id":"u1","${"k".repeat(64 * KIB.toInt() + 1)}":1}""",
        )
        for (payload in oversizedCases) {
            val error = assertThrows(AppFailureException::class.java) { decoder.profile(utf8Stream(payload)) }
            assertEquals(AppFailure.Limit, error.failure)
        }

        // Exact nesting depth 32 is accepted; depth 33 fails with Limit.
        val depth32 = """{"id":"u1","u":${"[".repeat(31)}0${"]".repeat(31)}}"""
        assertEquals("u1", decoder.profile(utf8Stream(depth32)).id)

        val depth33 = """{"id":"u1","u":${"[".repeat(32)}0${"]".repeat(32)}}"""
        val depthError = assertThrows(AppFailureException::class.java) { decoder.profile(utf8Stream(depth33)) }
        assertEquals(AppFailure.Limit, depthError.failure)

        // Exact 8 MiB response is accepted; 8 MiB + 1 fails with Limit.
        val base = """{"id":"u1"}"""
        val exact8MiB = base + " ".repeat((8L * MIB - base.length).toInt())
        assertEquals("u1", decoder.profile(utf8Stream(exact8MiB)).id)

        val over8MiB = exact8MiB + " "
        val sizeError = assertThrows(AppFailureException::class.java) { decoder.profile(utf8Stream(over8MiB)) }
        assertEquals(AppFailure.Limit, sizeError.failure)
    }

    @Test
    fun openArchiverApiEncodesOpaqueIdsPreservesSubpathAndHandlesLimitsAndCancellation() = runBlocking {
        val (api, stamp, mockServer) = startApiServer()

        mockServer.enqueue(jsonResponse(javaClass.getResourceAsStream("/api/sources.json")!!.bufferedReader().readText()))
        mockServer.enqueue(jsonResponse(javaClass.getResourceAsStream("/api/archive-page.json")!!.bufferedReader().readText()))
        mockServer.enqueue(jsonResponse(javaClass.getResourceAsStream("/api/search-page.json")!!.bufferedReader().readText()))
        mockServer.enqueue(jsonResponse(javaClass.getResourceAsStream("/api/facets.json")!!.bufferedReader().readText()))

        val sources = api.sources(stamp)
        assertEquals(2, sources.size)

        val opaqueSourceId = "src/1 ?%雪"
        val archivePage = api.page(stamp, opaqueSourceId, page = 2, limit = 50)
        assertEquals(1, archivePage.items.size)

        val searchPage = api.search(
            stamp,
            SearchQuery(
                keywords = "invoice",
                sources = setOf("11111111-1111-4111-8111-111111111111"),
                mailboxes = setOf("a+b@example.test"),
                dateFrom = LocalDate.of(2026, 12, 1),
                dateTo = LocalDate.of(2026, 12, 8),
                hasAttachments = true,
                sort = SearchSort.DATE_ASC,
                page = 1,
                limit = 20,
            ),
        )
        assertEquals(1, searchPage.items.size)

        val facets = api.facets(stamp, "mailboxes", "a+b")
        assertEquals(listOf("reader@example.test", "alerts@example.test"), facets)

        val reqSources = mockServer.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/proxy/oa/api/v1/ingestion-sources", reqSources.path)
        assertEquals(TOKEN, reqSources.getHeader("X-API-Key"))

        val reqPage = mockServer.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals(
            "/proxy/oa/api/v1/archived-emails/ingestion-source/src%2F1%20%3F%25%E9%9B%AA?page=2&limit=50",
            reqPage.path,
        )

        val reqSearch = mockServer.takeRequest(1, TimeUnit.SECONDS)!!
        val searchUrl = reqSearch.requestUrl!!
        assertEquals("/proxy/oa/api/v1/search", searchUrl.encodedPath)
        assertEquals("invoice", searchUrl.queryParameter("keywords"))
        assertEquals("11111111-1111-4111-8111-111111111111", searchUrl.queryParameter("sources"))
        assertEquals("a+b@example.test", searchUrl.queryParameter("mailboxes"))
        assertEquals("2026-12-01", searchUrl.queryParameter("dateFrom"))
        assertEquals("2026-12-08", searchUrl.queryParameter("dateTo"))
        assertEquals("true", searchUrl.queryParameter("hasAttachments"))
        assertEquals("date_asc", searchUrl.queryParameter("sort"))
        assertEquals("1", searchUrl.queryParameter("page"))
        assertEquals("20", searchUrl.queryParameter("limit"))

        val reqFacets = mockServer.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/proxy/oa/api/v1/search/facets", reqFacets.requestUrl!!.encodedPath)
        assertEquals("mailboxes", reqFacets.requestUrl!!.queryParameter("field"))
        assertEquals("a+b", reqFacets.requestUrl!!.queryParameter("query"))

        // Dot segments are rejected before any request is sent.
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { api.page(stamp, "..", 1, 50) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { api.page(stamp, ".", 1, 50) }
        }

        // Gzip bomb exceeding 8 MiB decompressed limit fails with Limit and cancels Call BEFORE response.close().
        mockServer.enqueue(gzipResponse("""[{"id":"s1","name":"Inbox"}]""" + " ".repeat(8 * MIB.toInt())))
        try {
            api.sources(stamp)
            fail("Expected decompressed limit failure")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.Limit, error.failure)
            assertNull(error.cause)
            assertFalse(error.stackTraceToString().contains(TOKEN))
        }
        assertTrue("Call must be canceled before response.close() on limit error", canceledBeforeClose.last().get())

        // Decode error also cancels Call BEFORE response.close().
        mockServer.enqueue(jsonResponse("""[{"id":""}]"""))
        try {
            api.sources(stamp)
            fail("Expected decode failure")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.CorruptContent, error.failure)
        }
        assertTrue("Call must be canceled before response.close() on decode error", canceledBeforeClose.last().get())

        // Coroutine cancellation during blocked response cancels OkHttp Call.
        bodyReadLatch = CountDownLatch(1)
        mockServer.enqueue(
            jsonResponse("""[{"id":"s1","name":"Inbox"}]""").setBodyDelay(2, TimeUnit.SECONDS),
        )
        val running = async { api.sources(stamp) }
        withContext(Dispatchers.IO) { assertTrue(bodyReadLatch!!.await(5, TimeUnit.SECONDS)) }
        withTimeout(1_000) { running.cancelAndJoin() }
        assertTrue(running.isCancelled)
        assertTrue(calls.last().isCanceled())

        // HTTP failure classifications (401, 403 JSON, 403 HTML gateway, 404, 429, 302, 503) stay sanitized.
        val expectedFailures = listOf(
            jsonResponse("""{"message":"Unauthorized"}""", 401) to AppFailure.Authentication,
            jsonResponse("""{"message":"Forbidden"}""", 403) to AppFailure.CapabilityDenied,
            MockResponse().setResponseCode(403).setHeader("Content-Type", "text/html").setBody("<html>proxy</html>") to AppFailure.Gateway,
            jsonResponse("""{"message":"Not found"}""", 404) to AppFailure.ResourceUnconfirmed,
            jsonResponse("""{"message":"Too many requests"}""", 429).setHeader("Retry-After", "60") to
                AppFailure.RateLimited(Instant.parse("2026-12-08T12:01:00Z")),
            MockResponse().setResponseCode(302).setHeader("Location", "https://evil.example/") to AppFailure.Redirect,
            jsonResponse("""{"message":"Unavailable"}""", 503) to AppFailure.Server,
        )
        for ((response, expectedFailure) in expectedFailures) {
            mockServer.enqueue(response)
            try {
                api.sources(stamp)
                fail("Expected $expectedFailure")
            } catch (error: AppFailureException) {
                assertEquals(expectedFailure, error.failure)
                assertNull(error.cause)
                assertFalse(error.stackTraceToString().contains(TOKEN))
            }
        }

        // Cancel while waiting for headers (kept last because NO_RESPONSE holds MockWebServer's H2 connection).
        mockServer.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val headerWaiting = async { api.sources(stamp) }
        withContext(Dispatchers.IO) { assertNotNull(mockServer.takeRequest(5, TimeUnit.SECONDS)) }
        withTimeout(1_000) { headerWaiting.cancelAndJoin() }
        assertTrue(headerWaiting.isCancelled)
        assertTrue(calls.last().isCanceled())

        assertTrue("Every opened response body must be closed", closedBodies.all { it.get() })
    }

    @Test
    fun deleteEmailSendsDeleteWithApiKeyPreservesSubpathAndClassifiesResponses() = runBlocking {
        val (api, stamp, mockServer) = startApiServer()

        // 204 No Content with reserved characters in opaque email ID.
        mockServer.enqueue(MockResponse().setResponseCode(204))
        assertEquals(DeleteEmailOutcome.Deleted, api.deleteEmail(stamp, "mail/a ?%雪"))
        val req = mockServer.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("DELETE", req.method)
        assertEquals("/proxy/oa/api/v1/archived-emails/mail%2Fa%20%3F%25%E9%9B%AA", req.path)
        assertEquals(TOKEN, req.getHeader("X-API-Key"))
        assertNull(req.getHeader("Authorization"))
        assertNull(req.getHeader("Cookie"))

        // 200 OK JSON -> Deleted; 202 Accepted -> Deleted; 200 HTML gateway -> SERVER_ERROR.
        mockServer.enqueue(jsonResponse("""{"deleted":true}""", 200))
        assertEquals(DeleteEmailOutcome.Deleted, api.deleteEmail(stamp, "m-200"))

        mockServer.enqueue(MockResponse().setResponseCode(202))
        assertEquals(DeleteEmailOutcome.Deleted, api.deleteEmail(stamp, "m-202"))

        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/html")
                .setBody("<html>captive portal</html>"),
        )
        assertEquals(
            DeleteEmailOutcome.Failed(MailDeleteFailureReason.SERVER_ERROR),
            api.deleteEmail(stamp, "m-200-html"),
        )

        // 404 JSON or empty -> AlreadyDeleted; 404 plain text / HTML proxy -> SERVER_ERROR.
        mockServer.enqueue(jsonResponse("""{"message":"Not found"}""", 404))
        assertEquals(DeleteEmailOutcome.AlreadyDeleted, api.deleteEmail(stamp, "m-404-json"))

        mockServer.enqueue(MockResponse().setResponseCode(404))
        assertEquals(DeleteEmailOutcome.AlreadyDeleted, api.deleteEmail(stamp, "m-404-empty"))

        mockServer.enqueue(
            MockResponse()
                .setResponseCode(404)
                .setHeader("Content-Type", "text/plain")
                .setBody("404 page not found"),
        )
        assertEquals(
            DeleteEmailOutcome.Failed(MailDeleteFailureReason.SERVER_ERROR),
            api.deleteEmail(stamp, "m-404-proxy"),
        )

        // 400 deletion disabled (global) vs per-item retention protection.
        mockServer.enqueue(jsonResponse("""{"message":"Deletion is disabled"}""", 400))
        assertEquals(
            DeleteEmailOutcome.Failed(
                reason = MailDeleteFailureReason.DELETION_DISABLED_OR_BLOCKED,
                isLikelyPerItem = false,
            ),
            api.deleteEmail(stamp, "m-400-disabled"),
        )

        mockServer.enqueue(jsonResponse("""{"message":"Blocked by retention policy"}""", 400))
        assertEquals(
            DeleteEmailOutcome.Failed(
                reason = MailDeleteFailureReason.DELETION_DISABLED_OR_BLOCKED,
                isLikelyPerItem = true,
            ),
            api.deleteEmail(stamp, "m-400-retention"),
        )

        // 403 permission denied (global) vs Legal Hold (per-item) vs HTML gateway.
        mockServer.enqueue(jsonResponse("""{"message":"Forbidden"}""", 403))
        assertEquals(
            DeleteEmailOutcome.Failed(
                reason = MailDeleteFailureReason.PERMISSION_DENIED_OR_LEGAL_HOLD,
                isLikelyPerItem = false,
            ),
            api.deleteEmail(stamp, "m-403-perm"),
        )

        mockServer.enqueue(jsonResponse("""{"message":"Email is under legal hold"}""", 403))
        assertEquals(
            DeleteEmailOutcome.Failed(
                reason = MailDeleteFailureReason.PERMISSION_DENIED_OR_LEGAL_HOLD,
                isLikelyPerItem = true,
            ),
            api.deleteEmail(stamp, "m-403-hold"),
        )

        mockServer.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setHeader("Content-Type", "text/html")
                .setBody("<html>waf</html>"),
        )
        assertEquals(
            DeleteEmailOutcome.Failed(MailDeleteFailureReason.SERVER_ERROR),
            api.deleteEmail(stamp, "m-403-html"),
        )

        // 401, 429, 503, 302.
        mockServer.enqueue(jsonResponse("""{"message":"Unauthorized"}""", 401))
        assertEquals(
            DeleteEmailOutcome.Failed(MailDeleteFailureReason.AUTH_FAILED),
            api.deleteEmail(stamp, "m-401"),
        )

        mockServer.enqueue(jsonResponse("""{"message":"Too many requests"}""", 429))
        assertEquals(
            DeleteEmailOutcome.Failed(MailDeleteFailureReason.RATE_LIMITED),
            api.deleteEmail(stamp, "m-429"),
        )

        mockServer.enqueue(jsonResponse("""{"message":"Unavailable"}""", 503))
        assertEquals(
            DeleteEmailOutcome.Failed(MailDeleteFailureReason.SERVER_ERROR),
            api.deleteEmail(stamp, "m-503"),
        )

        mockServer.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://evil.example/"))
        assertEquals(
            DeleteEmailOutcome.Failed(MailDeleteFailureReason.OTHER),
            api.deleteEmail(stamp, "m-302"),
        )

        // Reject invalid path segments before hitting network.
        for (badId in listOf("", "   ", ".", "..")) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { api.deleteEmail(stamp, badId) }
            }
        }
    }

    @Test
    fun sourcesDecoderParsesOptionalSyncMetadataHandlesNullsAndSkipsUnknownFields() {
        val identity = IdentityKey("https://archive.example/api/v1/", "u1")
        val decoder = MetadataDecoder(identity)
        val payload = """
            [
              {
                "id": "src-root",
                "name": "Primary Gmail",
                "provider": "google_workspace",
                "status": "active",
                "mergedIntoId": null,
                "lastSyncStartedAt": "2026-12-08T11:58:00.000Z",
                "lastSyncFinishedAt": "2026-12-08T11:59:10.000Z",
                "lastSyncStatusMessage": "Synced 3 messages",
                "syncState": {"historyId": "9988"},
                "unknownFutureField": {"nested": [1, 2, true]}
              },
              {
                "id": "src-child",
                "name": "Merged IMAP",
                "provider": "generic_imap",
                "status": "syncing",
                "mergedIntoId": "src-root",
                "lastSyncStartedAt": "2026-12-08T12:00:00Z",
                "lastSyncFinishedAt": null
              },
              {
                "id": "src-legacy",
                "name": "Legacy Minimal",
                "provider": "",
                "status": "   ",
                "mergedIntoId": "",
                "lastSyncStartedAt": null,
                "lastSyncFinishedAt": ""
              },
              {
                "id": "src-v04",
                "name": "Older Server"
              }
            ]
        """.trimIndent()

        val decoded = decoder.sources(utf8Stream(payload))
        assertEquals(4, decoded.size)

        assertEquals(
            SourceSummary(
                id = "src-root",
                name = "Primary Gmail",
                provider = "google_workspace",
                status = "active",
                mergedIntoId = null,
                lastSyncStartedAt = "2026-12-08T11:58:00.000Z",
                lastSyncFinishedAt = "2026-12-08T11:59:10.000Z",
            ),
            decoded[0],
        )
        assertEquals(
            SourceSummary(
                id = "src-child",
                name = "Merged IMAP",
                provider = "generic_imap",
                status = "syncing",
                mergedIntoId = "src-root",
                lastSyncStartedAt = "2026-12-08T12:00:00Z",
                lastSyncFinishedAt = null,
            ),
            decoded[1],
        )
        assertEquals(
            SourceSummary(
                id = "src-legacy",
                name = "Legacy Minimal",
                provider = null,
                status = null,
                mergedIntoId = null,
                lastSyncStartedAt = null,
                lastSyncFinishedAt = null,
            ),
            decoded[2],
        )
        assertEquals(
            SourceSummary(
                id = "src-v04",
                name = "Older Server",
            ),
            decoded[3],
        )

        // Duplicate metadata fields are rejected as corrupt JSON.
        val dupStatusError = assertThrows(AppFailureException::class.java) {
            decoder.sources(utf8Stream("""[{"id":"s1","name":"Inbox","status":"active","status":"paused"}]"""))
        }
        assertEquals(AppFailure.CorruptContent, dupStatusError.failure)
    }

    @Test
    fun triggerSourceSyncSendsPostWithApiKeyPreservesSubpathAndClassifiesResponses() = runBlocking {
        val (api, stamp, mockServer) = startApiServer()

        // 202 Accepted with reserved characters in opaque source ID and empty POST body.
        mockServer.enqueue(jsonResponse("""{"message":"Force sync triggered successfully."}""", 202))
        assertEquals(TriggerSourceSyncOutcome.Accepted, api.triggerSourceSync(stamp, "src/a ?%雪"))
        val req = mockServer.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", req.method)
        assertEquals("/proxy/oa/api/v1/ingestion-sources/src%2Fa%20%3F%25%E9%9B%AA/sync", req.path)
        assertEquals(0L, req.bodySize)
        assertEquals(TOKEN, req.getHeader("X-API-Key"))
        assertNull(req.getHeader("Authorization"))
        assertNull(req.getHeader("Cookie"))

        // 200 JSON and 204 No Content -> Accepted; 200 HTML gateway -> SERVER_ERROR.
        mockServer.enqueue(jsonResponse("""{"ok":true}""", 200))
        assertEquals(TriggerSourceSyncOutcome.Accepted, api.triggerSourceSync(stamp, "s-200"))

        mockServer.enqueue(MockResponse().setResponseCode(204))
        assertEquals(TriggerSourceSyncOutcome.Accepted, api.triggerSourceSync(stamp, "s-204"))

        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/html")
                .setBody("<html>captive portal</html>"),
        )
        assertEquals(
            TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.SERVER_ERROR),
            api.triggerSourceSync(stamp, "s-200-html"),
        )

        mockServer.enqueue(
            MockResponse()
                .setResponseCode(202)
                .setHeader("Content-Type", "text/plain")
                .setBody("  <html>proxy intercept</html>"),
        )
        assertEquals(
            TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.SERVER_ERROR),
            api.triggerSourceSync(stamp, "s-202-html-body"),
        )

        // 400 -> UNSUPPORTED_SOURCE, 401 -> AUTH_REQUIRED, 403 -> PERMISSION_DENIED, 404 -> NOT_FOUND.
        mockServer.enqueue(jsonResponse("""{"message":"Manual sync is not supported for SMTP journaling"}""", 400))
        assertEquals(
            TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.UNSUPPORTED_SOURCE),
            api.triggerSourceSync(stamp, "s-400"),
        )

        mockServer.enqueue(jsonResponse("""{"message":"Unauthorized"}""", 401))
        assertEquals(
            TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.AUTH_REQUIRED),
            api.triggerSourceSync(stamp, "s-401"),
        )

        mockServer.enqueue(jsonResponse("""{"message":"Forbidden"}""", 403))
        assertEquals(
            TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.PERMISSION_DENIED),
            api.triggerSourceSync(stamp, "s-403"),
        )

        mockServer.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setHeader("Content-Type", "text/html")
                .setBody("<html>waf</html>"),
        )
        assertEquals(
            TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.SERVER_ERROR),
            api.triggerSourceSync(stamp, "s-403-html"),
        )

        mockServer.enqueue(jsonResponse("""{"message":"Ingestion source not found"}""", 404))
        assertEquals(
            TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.NOT_FOUND),
            api.triggerSourceSync(stamp, "s-404"),
        )

        // 429 with numeric Retry-After, HTTP-date Retry-After, delta RateLimit-Reset, epoch RateLimit-Reset, malformed.
        mockServer.enqueue(
            jsonResponse("""{"status":429,"message":"Too many requests"}""", 429)
                .setHeader("Retry-After", "45"),
        )
        assertEquals(
            TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.RATE_LIMITED, retryAfterSeconds = 45L),
            api.triggerSourceSync(stamp, "s-429-retry-after-num"),
        )

        mockServer.enqueue(
            jsonResponse("""{"status":429}""", 429)
                .setHeader("Retry-After", "Tue, 08 Dec 2026 12:01:30 GMT"),
        )
        assertEquals(
            TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.RATE_LIMITED, retryAfterSeconds = 90L),
            api.triggerSourceSync(stamp, "s-429-retry-after-date"),
        )

        mockServer.enqueue(
            jsonResponse("""{"status":429}""", 429)
                .setHeader("RateLimit-Reset", "30"),
        )
        assertEquals(
            TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.RATE_LIMITED, retryAfterSeconds = 30L),
            api.triggerSourceSync(stamp, "s-429-rl-delta"),
        )

        // Fixed clock in startApiServer() is 2026-12-08T12:00:00Z (epochSecond = 1796731200).
        val epochPlus50 = Instant.parse("2026-12-08T12:00:50Z").epochSecond
        mockServer.enqueue(
            jsonResponse("""{"status":429}""", 429)
                .setHeader("RateLimit-Reset", epochPlus50.toString()),
        )
        assertEquals(
            TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.RATE_LIMITED, retryAfterSeconds = 50L),
            api.triggerSourceSync(stamp, "s-429-rl-epoch"),
        )

        mockServer.enqueue(
            jsonResponse("""{"status":429}""", 429)
                .setHeader("Retry-After", "not-a-number"),
        )
        assertEquals(
            TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.RATE_LIMITED, retryAfterSeconds = null),
            api.triggerSourceSync(stamp, "s-429-bad-header"),
        )

        mockServer.enqueue(
            jsonResponse("""{"status":429}""", 429)
                .setHeader("Retry-After", "999999999999999999"),
        )
        assertEquals(
            TriggerSourceSyncOutcome.Failed(
                RemoteSyncTriggerFailureReason.RATE_LIMITED,
                retryAfterSeconds = 999_999_999_999_999_999L,
            ),
            api.triggerSourceSync(stamp, "s-429-huge-num"),
        )

        mockServer.enqueue(
            jsonResponse("""{"status":429}""", 429)
                .setHeader("Retry-After", "99999999999999999999999999"),
        )
        assertEquals(
            TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.RATE_LIMITED, retryAfterSeconds = null),
            api.triggerSourceSync(stamp, "s-429-overflow-num"),
        )

        // 5xx -> SERVER_ERROR, other 4xx JSON -> CLIENT_ERROR, 3xx -> UNKNOWN, 408 -> OFFLINE.
        mockServer.enqueue(jsonResponse("""{"message":"Internal server error"}""", 500))
        assertEquals(
            TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.SERVER_ERROR),
            api.triggerSourceSync(stamp, "s-500"),
        )

        mockServer.enqueue(jsonResponse("""{"message":"Unprocessable"}""", 422))
        assertEquals(
            TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.CLIENT_ERROR),
            api.triggerSourceSync(stamp, "s-422"),
        )

        mockServer.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://evil.example/"))
        assertEquals(
            TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.UNKNOWN),
            api.triggerSourceSync(stamp, "s-302"),
        )

        mockServer.enqueue(MockResponse().setResponseCode(408))
        assertEquals(
            TriggerSourceSyncOutcome.Failed(RemoteSyncTriggerFailureReason.OFFLINE),
            api.triggerSourceSync(stamp, "s-408"),
        )

        // Reject invalid path segments before hitting network.
        for (badId in listOf("", "   ", ".", "..")) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { api.triggerSourceSync(stamp, badId) }
            }
        }

        // Coroutine cancellation while waiting for headers cancels OkHttp Call.
        mockServer.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val inFlight = async { api.triggerSourceSync(stamp, "s-cancel") }
        withContext(Dispatchers.IO) { assertNotNull(mockServer.takeRequest(5, TimeUnit.SECONDS)) }
        withTimeout(1_000) { inFlight.cancelAndJoin() }
        assertTrue(inFlight.isCancelled)
        assertTrue(calls.last().isCanceled())

        // TLS transport failures (both from clientFor and from OkHttp interceptor/transport) preserve exact
        // ServerTls / ClientTlsUncertain without collapsing into OFFLINE.
        val tlsApi = DefaultOpenArchiverApi(
            clientFor = { throw AppFailureException(AppFailure.ServerTls) },
            clock = Clock.fixed(Instant.parse("2026-12-08T12:00:00Z"), ZoneOffset.UTC),
        )
        assertEquals(
            TriggerSourceSyncOutcome.Failed(
                reason = RemoteSyncTriggerFailureReason.UNKNOWN,
                failure = AppFailure.ServerTls,
            ),
            tlsApi.triggerSourceSync(stamp, "s-server-tls"),
        )

        val interceptorTlsClient = OkHttpClient.Builder()
            .addInterceptor { throw AppFailureException(AppFailure.ClientTlsUncertain) }
            .build()
            .also { clients += it }
        val clientTlsApi = DefaultOpenArchiverApi(
            clientFor = { interceptorTlsClient },
            clock = Clock.fixed(Instant.parse("2026-12-08T12:00:00Z"), ZoneOffset.UTC),
        )
        assertEquals(
            TriggerSourceSyncOutcome.Failed(
                reason = RemoteSyncTriggerFailureReason.UNKNOWN,
                failure = AppFailure.ClientTlsUncertain,
            ),
            clientTlsApi.triggerSourceSync(stamp, "s-client-tls"),
        )

        val interceptorNetworkClient = OkHttpClient.Builder()
            .addInterceptor { throw AppFailureException(AppFailure.Network) }
            .build()
            .also { clients += it }
        val networkApi = DefaultOpenArchiverApi(
            clientFor = { interceptorNetworkClient },
            clock = Clock.fixed(Instant.parse("2026-12-08T12:00:00Z"), ZoneOffset.UTC),
        )
        assertEquals(
            TriggerSourceSyncOutcome.Failed(
                reason = RemoteSyncTriggerFailureReason.OFFLINE,
                failure = AppFailure.Network,
            ),
            networkApi.triggerSourceSync(stamp, "s-network"),
        )
    }

    private fun startApiServer(): Triple<DefaultOpenArchiverApi, SessionStamp, MockWebServer> {
        val mockServer = MockWebServer().apply {
            val certs = HandshakeCertificates.Builder()
                .heldCertificate(leaf, ca.certificate)
                .addTrustedCertificate(ca.certificate)
                .build()
            useHttps(certs.sslSocketFactory(), false)
            start(InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1)), 0)
        }
        server = mockServer
        val apiBase = normalizeApiBase(
            mockServer.url("/proxy/oa").newBuilder().host("localhost").build().toString(),
        )
        val stamp = SessionStamp(IdentityKey(apiBase.toString(), "u1"), 1L)
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(ca.certificate).build()
        val client = ApiClientFactory.create(apiBase, { TOKEN }, null, callTimeoutSeconds = null)
            .newBuilder()
            .dns(object : okhttp3.Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
            })
            .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
            .eventListener(object : EventListener() {
                override fun callStart(call: Call) {
                    calls += call
                }
            })
            .addInterceptor { chain ->
                val call = chain.call()
                val response = chain.proceed(chain.request())
                val original = response.body!!
                val closed = AtomicBoolean(false)
                val wasCanceledBeforeClose = AtomicBoolean(false)
                closedBodies += closed
                canceledBeforeClose += wasCanceledBeforeClose
                val trackedSource = object : ForwardingSource(original.source()) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        bodyReadLatch?.countDown()
                        return super.read(sink, byteCount)
                    }

                    override fun close() {
                        if (closed.compareAndSet(false, true)) {
                            wasCanceledBeforeClose.set(call.isCanceled())
                        }
                        super.close()
                    }
                }.buffer()
                response.newBuilder().body(object : ResponseBody() {
                    override fun contentType() = original.contentType()
                    override fun contentLength() = original.contentLength()
                    override fun source() = trackedSource
                }).build()
            }
            .build()
            .also { clients += it }
        val api = DefaultOpenArchiverApi(
            clientFor = { client },
            clock = Clock.fixed(Instant.parse("2026-12-08T12:00:00Z"), ZoneOffset.UTC),
        )
        return Triple(api, stamp, mockServer)
    }

    private fun utf8Stream(text: String): ByteArrayInputStream =
        ByteArrayInputStream(text.toByteArray(StandardCharsets.UTF_8))

    private fun jsonResponse(body: String, status: Int = 200): MockResponse =
        MockResponse()
            .setResponseCode(status)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    private fun gzipResponse(body: String): MockResponse {
        val compressed = Buffer()
        GzipSink(compressed).buffer().use { it.writeUtf8(body) }
        return MockResponse()
            .setHeader("Content-Type", "application/json")
            .setHeader("Content-Encoding", "gzip")
            .setBody(compressed)
    }

    private companion object {
        const val TOKEN = "contract-fixture-token"
        val ca = HeldCertificate.Builder()
            .commonName("contract-fixture-ca")
            .certificateAuthority(1)
            .build()
        val leaf = HeldCertificate.Builder()
            .commonName("localhost")
            .addSubjectAlternativeName("localhost")
            .signedBy(ca)
            .build()
    }
}
