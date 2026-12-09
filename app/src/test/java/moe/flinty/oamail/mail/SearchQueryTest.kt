package moe.flinty.oamail.mail

import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.test.runTest
import moe.flinty.oamail.connection.normalizeApiBase
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SearchQueryTest {
    private val base = normalizeApiBase("https://archive.example/oa")
    private val identity = IdentityKey(base.toString(), "u1")
    private val stamp = SessionStamp(identity, 1L)
    private val uuid1 = "11111111-1111-4111-8111-111111111111"
    private val uuid2 = "22222222-2222-4222-8222-222222222222"

    @Test
    fun sortIsNotAnEmptySearchEscapeHatch() {
        assertFalse(SearchQuery(sort = SearchSort.DATE_DESC).hasRealCriteria())
        assertFalse(SearchQuery(keywords = "   ", sort = SearchSort.RELEVANCE).hasRealCriteria())
        assertTrue(SearchQuery(dateTo = LocalDate.of(2026, 12, 8)).hasRealCriteria())
        val url = SearchQuery(mailboxes = setOf("a+b@example.test"))
            .toUrl(normalizeApiBase("https://archive.example/oa"))
        assertEquals("a+b@example.test", url.queryParameter("mailboxes"))
        assertEquals("/oa/api/v1/search", url.encodedPath)
        assertTrue(url.encodedQuery!!.contains("mailboxes=a%2Bb%40example.test"))
    }

    @Test
    fun toUrlSerializesAllCriteriaCsvAndUtcDatesIndependentOfTimezone() {
        val originalTz = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            val url = SearchQuery(
                keywords = "季度 报告",
                sources = linkedSetOf(uuid1, uuid2),
                mailboxes = linkedSetOf("Reader@Example.TEST", "team+ops@EXAMPLE.test"),
                from = linkedSetOf("Boss@Example.TEST"),
                dateFrom = LocalDate.of(2026, 12, 1),
                dateTo = LocalDate.of(2026, 12, 8),
                hasAttachments = true,
                sort = SearchSort.RELEVANCE,
                page = 2,
                limit = 100,
            ).toUrl(base)

            assertEquals("/oa/api/v1/search", url.encodedPath)
            assertEquals("季度 报告", url.queryParameter("keywords"))
            assertEquals("$uuid1,$uuid2", url.queryParameter("sources"))
            assertEquals("Reader@example.test,team+ops@example.test", url.queryParameter("mailboxes"))
            assertEquals("Boss@example.test", url.queryParameter("from"))
            assertEquals("2026-12-01", url.queryParameter("dateFrom"))
            assertEquals("2026-12-08", url.queryParameter("dateTo"))
            assertEquals("true", url.queryParameter("hasAttachments"))
            assertEquals("relevance", url.queryParameter("sort"))
            assertEquals("2", url.queryParameter("page"))
            assertEquals("100", url.queryParameter("limit"))
        } finally {
            TimeZone.setDefault(originalTz)
        }
    }

    @Test
    fun toUrlRejectsEmptyCriteriaInvalidUuidsAddressesDatesPageLimitAndBase() {
        val invalidQueries = listOf(
            SearchQuery(),
            SearchQuery(keywords = "   ", sort = SearchSort.DATE_ASC),
            SearchQuery(sources = setOf("not-a-uuid")),
            SearchQuery(mailboxes = setOf("not-an-email")),
            SearchQuery(from = setOf("user@localhost")),
            SearchQuery(from = setOf("bad space@example.test")),
            SearchQuery(dateFrom = LocalDate.of(2026, 12, 9), dateTo = LocalDate.of(2026, 12, 8)),
            SearchQuery(keywords = "ok", page = 0),
            SearchQuery(keywords = "ok", page = -1),
            SearchQuery(keywords = "ok", limit = 0),
            SearchQuery(keywords = "ok", limit = 101),
        )
        for (query in invalidQueries) {
            assertThrows("Expected rejection for $query", IllegalArgumentException::class.java) {
                query.toUrl(base)
            }
        }

        // Unnormalized or plaintext base URLs are rejected.
        assertThrows(IllegalArgumentException::class.java) {
            SearchQuery(keywords = "ok").toUrl("http://archive.example/api/v1/".toHttpUrl())
        }
        assertThrows(IllegalArgumentException::class.java) {
            SearchQuery(keywords = "ok").toUrl("https://archive.example/oa/".toHttpUrl())
        }
    }

    @Test
    fun foldSearchTextUsesLocaleRoot() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals("istanbul", foldSearchText("ISTANBUL"))
            assertEquals("hello world", foldSearchText("Hello WORLD"))
            assertEquals("季度财务报告", foldSearchText("季度财务报告"))
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun searchRepositoryNeverMislabelsLocalFallbackAsOnlineAndRejectsEmptyBeforeNetwork() = runTest {
        var networkCalls = 0
        var onlineError: AppFailureException? = null
        val cachedListSummary = MailSummary(
            key = MailKey(identity, "m1"),
            sourceId = uuid1,
            subject = "Old Subject",
            senderAddress = "sender@example.test",
            senderName = "Sender",
            recipients = listOf("reader@example.test"),
            sentAt = Instant.parse("2026-12-08T10:00:00Z"),
            archivedAt = Instant.parse("2026-12-08T10:01:00Z"),
            sizeBytes = 4096L,
            storagePath = "2026/m1.eml",
            attachments = AttachmentPresence.YES,
            completeness = MetadataCompleteness.LIST,
        )
        val searchHit = MailSummary(
            key = MailKey(identity, "m1"),
            sourceId = uuid1,
            subject = "Updated Search Subject",
            senderAddress = "sender@example.test",
            senderName = "Sender",
            recipients = emptyList(),
            sentAt = Instant.parse("2026-12-08T10:00:00Z"),
            archivedAt = null,
            sizeBytes = null,
            storagePath = null,
            attachments = AttachmentPresence.UNKNOWN,
            completeness = MetadataCompleteness.SEARCH,
        )
        val fakeApi = object : OpenArchiverApi {
            override suspend fun sources(stamp: SessionStamp): List<SourceSummary> = emptyList()
            override suspend fun page(stamp: SessionStamp, sourceId: String, page: Int, limit: Int): ArchivePage =
                ArchivePage(emptyList(), 0, page, limit)

            override suspend fun search(stamp: SessionStamp, query: SearchQuery): SearchPage {
                networkCalls++
                onlineError?.let { throw it }
                return SearchPage(listOf(searchHit), 1, query.page, query.limit)
            }

            override suspend fun facets(stamp: SessionStamp, field: String, query: String): List<String> =
                listOf("reader@example.test")
        }

        val repo = DefaultSearchRepository(
            api = fakeApi,
            currentStamp = { stamp },
            enrichFromCache = { _, hits ->
                hits.map { hit ->
                    if (hit.key == cachedListSummary.key) mergeMetadata(cachedListSummary, hit) else hit
                }
            },
            persistHits = { _, _ -> },
            searchLocal = { _, query ->
                SearchPage(listOf(cachedListSummary), 1, query.page, query.limit)
            },
        )

        // Empty criteria rejected BEFORE any network call.
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking { repo.search(SearchQuery(sort = SearchSort.DATE_DESC), SearchScope.ONLINE) }
        }
        assertEquals(0, networkCalls)

        // Successful online search returns ONLINE scope and preserves cached LIST fields via mergeMetadata.
        val online = repo.search(SearchQuery(keywords = "invoice"), SearchScope.ONLINE)
        assertEquals(SearchScope.ONLINE, online.scope)
        assertEquals(1, networkCalls)
        val enriched = online.page.items.single()
        assertEquals(MetadataCompleteness.LIST, enriched.completeness)
        assertEquals("Updated Search Subject", enriched.subject)
        assertEquals("2026/m1.eml", enriched.storagePath)
        assertEquals(AttachmentPresence.YES, enriched.attachments)

        // Network failure must throw rather than silently returning LOCAL_CACHE labeled as ONLINE.
        onlineError = AppFailureException(AppFailure.Network)
        try {
            repo.search(SearchQuery(keywords = "invoice"), SearchScope.ONLINE)
            fail("Expected online failure to propagate")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.Network, error.failure)
        }

        // Permission denied also propagates explicitly.
        onlineError = AppFailureException(AppFailure.CapabilityDenied)
        try {
            repo.search(SearchQuery(keywords = "invoice"), SearchScope.ONLINE)
            fail("Expected CapabilityDenied to propagate")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.CapabilityDenied, error.failure)
        }

        // Explicit LOCAL_CACHE scope searches locally with zero additional network calls.
        val callsBeforeLocal = networkCalls
        val local = repo.search(SearchQuery(keywords = "invoice"), SearchScope.LOCAL_CACHE)
        assertEquals(SearchScope.LOCAL_CACHE, local.scope)
        assertEquals(callsBeforeLocal, networkCalls)
        assertEquals(listOf("m1"), local.page.items.map { it.key.id })

        // Facets delegates cleanly.
        assertEquals(listOf("reader@example.test"), repo.facets("mailboxes", "read"))
    }
}
