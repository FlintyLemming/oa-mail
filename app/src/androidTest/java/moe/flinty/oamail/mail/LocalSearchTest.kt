package moe.flinty.oamail.mail

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.security.KeyStore
import java.time.Instant
import java.time.LocalDate
import java.util.TimeZone
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.DatabaseFactory
import moe.flinty.oamail.cache.DefaultCacheManager
import moe.flinty.oamail.cache.MailEntity
import moe.flinty.oamail.cache.MailSourceEntity
import moe.flinty.oamail.cache.SourceEntity
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.state.UserStateDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalSearchTest {
    private lateinit var baseContext: Context
    private lateinit var context: Context
    private lateinit var vault: CredentialVault
    private lateinit var databaseFactory: DatabaseFactory
    private lateinit var sessionRuntime: SessionRuntime
    private lateinit var userStateDb: UserStateDatabase
    private lateinit var cacheManager: DefaultCacheManager
    private lateinit var stamp: SessionStamp
    private val keyAliases = mutableListOf<String>()
    private val tempRoots = mutableListOf<File>()

    private val identity = IdentityKey("https://archive.example/api/v1/", "u1")
    private val sourceA = "11111111-1111-4111-8111-111111111111"
    private val sourceB = "22222222-2222-4222-8222-222222222222"

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        val id = "localsearch-${UUID.randomUUID()}"
        val dir = File(baseContext.noBackupFilesDir, id)
        tempRoots += dir
        context = object : ContextWrapper(baseContext) {
            override fun getNoBackupFilesDir(): File = dir
            override fun getPackageName(): String = "${baseContext.packageName}.$id"
        }
        keyAliases += "${context.packageName}.credentials.v1"
        vault = CredentialVault(context)
        databaseFactory = DatabaseFactory(context, vault)
        sessionRuntime = SessionRuntime()
        userStateDb = databaseFactory.openUserState(identity)
        cacheManager = DefaultCacheManager(
            identity = identity,
            sessionRuntime = sessionRuntime,
            userStateDatabase = userStateDb,
            databaseFactory = databaseFactory,
        )
        stamp = runBlocking { sessionRuntime.activate(identity) }
    }

    @After
    fun tearDown() {
        runBlocking {
            runCatching { cacheManager.close() }
        }
        runCatching { userStateDb.close() }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keyAliases.forEach { alias ->
            runCatching {
                if (store.containsAlias(alias)) store.deleteEntry(alias)
            }
        }
        tempRoots.forEach { it.deleteRecursively() }
    }

    @Test
    fun matchesChineseSubstringAndCaseFoldedLatinAndTreatsSpecialCharsLiterally() = runBlocking<Unit> {
        insertMails(
            entity(
                id = "m-cn",
                subject = "季度财务报告",
                sentAt = Instant.parse("2026-12-08T10:00:00Z"),
                bodyText = "本季度营收稳定增长",
            ),
            entity(
                id = "m-en",
                subject = "Hello WORLD",
                sentAt = Instant.parse("2026-12-08T09:00:00Z"),
                bodyText = "Plain English Body",
            ),
            entity(
                id = "m-special",
                subject = "Save 100% on _beta_ 'quoted' \"item\"",
                sentAt = Instant.parse("2026-12-08T08:00:00Z"),
            ),
            entity(
                id = "m-decoy",
                subject = "Save 1000 on XbetaX normal",
                sentAt = Instant.parse("2026-12-08T07:00:00Z"),
            ),
        )

        val localSearch = LocalSearch(identity)
        val ran = cacheManager.readExistingCache(stamp) { db ->
            val cnHit = localSearch.search(db, SearchQuery(keywords = "财务"))
            assertEquals(listOf("m-cn"), cnHit.items.map { it.key.id })
            assertEquals(1L, cnHit.estimatedTotal)

            val enHit = localSearch.search(db, SearchQuery(keywords = "world"))
            assertEquals(listOf("m-en"), enHit.items.map { it.key.id })

            val bodyHit = localSearch.search(db, SearchQuery(keywords = "营收"))
            assertEquals(listOf("m-cn"), bodyHit.items.map { it.key.id })

            // '%' and '_' and quotes must match literally (no LIKE wildcard injection).
            val percentHit = localSearch.search(db, SearchQuery(keywords = "100%"))
            assertEquals(listOf("m-special"), percentHit.items.map { it.key.id })

            val underscoreHit = localSearch.search(db, SearchQuery(keywords = "_beta_"))
            assertEquals(listOf("m-special"), underscoreHit.items.map { it.key.id })

            val quoteHit = localSearch.search(db, SearchQuery(keywords = "'quoted' \"item\""))
            assertEquals(listOf("m-special"), quoteHit.items.map { it.key.id })
        }
        assertNotNull("Expected cache database to exist for local search", ran)
    }

    @Test
    fun evictedMailIsNotRecalledAndFiltersRespectUtcUnknownAttachmentsSourcesAndCachedOnly() = runBlocking<Unit> {
        insertMails(
            entity(
                id = "m-dec8-start",
                sourceId = sourceA,
                extraSources = listOf(sourceB),
                subject = "Budget Item",
                senderAddress = "alice@example.test",
                recipients = listOf("reader@example.test"),
                sentAt = Instant.parse("2026-12-08T00:00:00Z"),
                attachments = AttachmentPresence.YES,
                bodyState = CacheBodyState.READY,
            ),
            entity(
                id = "m-dec8-end",
                sourceId = sourceB,
                subject = "Budget Item",
                senderAddress = "bob@example.test",
                recipients = listOf("notreader@example.test"),
                sentAt = Instant.parse("2026-12-08T23:59:59.999Z"),
                attachments = AttachmentPresence.NO,
                bodyState = CacheBodyState.METADATA_ONLY,
            ),
            entity(
                id = "m-dec7-late",
                sourceId = sourceA,
                subject = "Budget Item",
                senderAddress = "alice@example.test",
                recipients = listOf("reader@example.test"),
                sentAt = Instant.parse("2026-12-07T23:59:59.999Z"),
                attachments = AttachmentPresence.UNKNOWN,
                bodyState = CacheBodyState.READY,
            ),
            entity(
                id = "m-dec9-early",
                sourceId = sourceA,
                subject = "Budget Item",
                senderAddress = "alice@example.test",
                sentAt = Instant.parse("2026-12-09T00:00:00Z"),
                attachments = AttachmentPresence.UNKNOWN,
                bodyState = CacheBodyState.READY,
            ),
            entity(
                id = "m-null-date",
                sourceId = sourceA,
                subject = "Budget Item",
                sentAt = null,
                attachments = AttachmentPresence.UNKNOWN,
                bodyState = CacheBodyState.READY,
            ),
        )

        val localSearch = LocalSearch(identity)
        val originalTz = TimeZone.getDefault()
        try {
            // Force a non-UTC default timezone to confirm UTC date boundaries are strictly used.
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            cacheManager.readExistingCache(stamp) { db ->
                // Strict UTC date range [2026-12-08, 2026-12-08]: excludes Dec 7 23:59:59.999Z,
                // Dec 9 00:00:00Z, and null sentAt; local RELEVANCE sorts newest-first.
                val utcDay = localSearch.search(
                    db,
                    SearchQuery(
                        dateFrom = LocalDate.of(2026, 12, 8),
                        dateTo = LocalDate.of(2026, 12, 8),
                        sort = SearchSort.RELEVANCE,
                    ),
                )
                assertEquals(listOf("m-dec8-end", "m-dec8-start"), utcDay.items.map { it.key.id })

                // DATE_ASC orders oldest-first.
                val ascDay = localSearch.search(
                    db,
                    SearchQuery(
                        dateFrom = LocalDate.of(2026, 12, 8),
                        dateTo = LocalDate.of(2026, 12, 8),
                        sort = SearchSort.DATE_ASC,
                    ),
                )
                assertEquals(listOf("m-dec8-start", "m-dec8-end"), ascDay.items.map { it.key.id })

                // Attachment filter: UNKNOWN never matches either true or false!
                val withAtt = localSearch.search(db, SearchQuery(hasAttachments = true))
                assertEquals(listOf("m-dec8-start"), withAtt.items.map { it.key.id })

                val withoutAtt = localSearch.search(db, SearchQuery(hasAttachments = false))
                assertEquals(listOf("m-dec8-end"), withoutAtt.items.map { it.key.id })

                // Multi-source link via mail_source finds m-dec8-start when filtering by sourceB.
                val bySourceB = localSearch.search(db, SearchQuery(sources = setOf(sourceB)))
                assertEquals(listOf("m-dec8-end", "m-dec8-start"), bySourceB.items.map { it.key.id })

                // Mailbox match is exact (reader@example.test must NOT match notreader@example.test).
                val byMailbox = localSearch.search(db, SearchQuery(mailboxes = setOf("reader@example.test")))
                assertEquals(listOf("m-dec8-start", "m-dec7-late"), byMailbox.items.map { it.key.id })

                // cachedOnly requires bodyState == READY (excludes m-dec8-end METADATA_ONLY).
                val readyOnly = localSearch.search(db, SearchQuery(keywords = "budget"), cachedOnly = true)
                assertEquals(
                    listOf("m-dec9-early", "m-dec8-start", "m-dec7-late", "m-null-date"),
                    readyOnly.items.map { it.key.id },
                )

                // Pagination over local search.
                val page1 = localSearch.search(db, SearchQuery(keywords = "budget", page = 1, limit = 2))
                val page2 = localSearch.search(db, SearchQuery(keywords = "budget", page = 2, limit = 2))
                assertEquals(5L, page1.estimatedTotal)
                assertEquals(5L, page2.estimatedTotal)
                assertEquals(2, page1.items.size)
                assertEquals(2, page2.items.size)
                assertTrue(page1.items.map { it.key.id }.intersect(page2.items.map { it.key.id }.toSet()).isEmpty())
            }
        } finally {
            TimeZone.setDefault(originalTz)
        }

        // Evicting m-dec8-start removes it from local search recall.
        val ticket = cacheManager.ticket(stamp, FetchPriority.FOREGROUND)
        cacheManager.writeMetadata(ticket, growthPages = 0) { db ->
            db.mailSourceDao().deleteForMail("m-dec8-start")
            db.mailDao().deleteById("m-dec8-start")
        }

        val searchRepo = DefaultSearchRepository(
            api = object : OpenArchiverApi {
                override suspend fun sources(stamp: SessionStamp) = error("no network")
                override suspend fun page(stamp: SessionStamp, sourceId: String, page: Int, limit: Int) = error("no network")
                override suspend fun search(stamp: SessionStamp, query: SearchQuery) = error("no network")
                override suspend fun facets(stamp: SessionStamp, field: String, query: String) = error("no network")
            },
            currentStamp = { stamp },
            cacheManagerFor = { cacheManager },
        )
        val afterEvict = searchRepo.search(SearchQuery(hasAttachments = true), SearchScope.LOCAL_CACHE)
        assertEquals(SearchScope.LOCAL_CACHE, afterEvict.scope)
        assertTrue(afterEvict.page.items.isEmpty())
        assertEquals(0L, afterEvict.page.estimatedTotal)
    }

    @Test
    fun mailRepositoryPersistsMetadataPreservingReadyBodyAndServesCachedOnly() = runBlocking<Unit> {
        // Seed a READY mail with extracted body text.
        insertMails(
            entity(
                id = "m-ready",
                sourceId = sourceA,
                subject = "Initial Subject",
                sentAt = Instant.parse("2026-12-08T12:00:00Z"),
                archivedAt = Instant.parse("2026-12-08T12:05:00Z"),
                attachments = AttachmentPresence.YES,
                storagePath = "2026/m-ready.eml",
                sizeBytes = 4096L,
                bodyState = CacheBodyState.READY,
                bodyText = "Secret Extracted Chinese 正文内容",
            ),
        )

        val fakeApi = object : OpenArchiverApi {
            override suspend fun sources(stamp: SessionStamp): List<SourceSummary> =
                listOf(SourceSummary(sourceA, "Inbox"))

            override suspend fun page(stamp: SessionStamp, sourceId: String, page: Int, limit: Int): ArchivePage =
                if (page == 1) {
                    ArchivePage(
                        items = listOf(
                            MailSummary(
                                key = MailKey(identity, "m-meta-only"),
                                sourceId = sourceA,
                                subject = "Metadata Only",
                                senderAddress = "sender@example.test",
                                senderName = "Sender",
                                recipients = listOf("reader@example.test"),
                                sentAt = Instant.parse("2026-12-08T13:00:00Z"),
                                archivedAt = Instant.parse("2026-12-08T13:01:00Z"),
                                sizeBytes = 1024L,
                                storagePath = "2026/m-meta-only.eml",
                                attachments = AttachmentPresence.NO,
                                completeness = MetadataCompleteness.LIST,
                            ),
                        ),
                        total = 1,
                        page = 1,
                        limit = limit,
                    )
                } else {
                    ArchivePage(emptyList(), 1, page, limit)
                }

            override suspend fun search(stamp: SessionStamp, query: SearchQuery): SearchPage =
                SearchPage(
                    items = listOf(
                        MailSummary(
                            key = MailKey(identity, "m-ready"),
                            sourceId = sourceA,
                            subject = "Search Refreshed Subject",
                            senderAddress = "sender@example.test",
                            senderName = "Sender",
                            recipients = emptyList(),
                            sentAt = Instant.parse("2026-12-08T12:00:00Z"),
                            archivedAt = null,
                            sizeBytes = null,
                            storagePath = null,
                            attachments = AttachmentPresence.UNKNOWN,
                            completeness = MetadataCompleteness.SEARCH,
                        ),
                    ),
                    estimatedTotal = 1,
                    page = 1,
                    limit = query.limit,
                )

            override suspend fun facets(stamp: SessionStamp, field: String, query: String): List<String> = emptyList()
        }

        val mailRepo = DefaultMailRepository(
            api = fakeApi,
            currentStamp = { stamp },
            cacheManagerFor = { cacheManager },
        )
        val searchRepo = DefaultSearchRepository(
            api = fakeApi,
            currentStamp = { stamp },
            cacheManagerFor = { cacheManager },
        )

        // Load list -> persists m-meta-only as METADATA_ONLY.
        val onlineFlow = mailRepo.list(ListQuery())
        mailRepo.loadNext()
        assertEquals(listOf("m-meta-only"), onlineFlow.first().items.map { it.key.id })

        // Online search hit for m-ready must NOT wipe cached LIST fields, READY bodyState, or extracted body text!
        val searchRes = searchRepo.search(SearchQuery(keywords = "subject"), SearchScope.ONLINE)
        val hit = searchRes.page.items.single()
        assertEquals(MetadataCompleteness.LIST, hit.completeness)
        assertEquals("2026/m-ready.eml", hit.storagePath)
        assertEquals(AttachmentPresence.YES, hit.attachments)

        // Extracted body text is still searchable locally after search metadata merge!
        val bodySearch = searchRepo.search(SearchQuery(keywords = "正文内容"), SearchScope.LOCAL_CACHE)
        assertEquals(listOf("m-ready"), bodySearch.page.items.map { it.key.id })

        // cachedOnly list returns ONLY m-ready (bodyState == READY), NOT m-meta-only!
        val cachedFlow = mailRepo.list(ListQuery(cachedOnly = true))
        mailRepo.loadNext()
        assertEquals(listOf("m-ready"), cachedFlow.first().items.map { it.key.id })
    }

    @Test
    fun listAllCachedIncludesMetadataOnlyWhileCachedOnlyRemainsReadyOnly() = runBlocking<Unit> {
        val localSearch = LocalSearch(identity)
        val noNetworkApi = object : OpenArchiverApi {
            override suspend fun sources(stamp: SessionStamp) = error("no network")
            override suspend fun page(stamp: SessionStamp, sourceId: String, page: Int, limit: Int) = error("no network")
            override suspend fun search(stamp: SessionStamp, query: SearchQuery) = error("no network")
            override suspend fun facets(stamp: SessionStamp, field: String, query: String) = error("no network")
        }
        val mailRepo = DefaultMailRepository(
            api = noNetworkApi,
            currentStamp = { stamp },
            cacheManagerFor = { cacheManager },
        )

        // Before mail_cache.db even exists, readAllCachedPage returns empty and lastSyncedAtMillis is null.
        assertNull(mailRepo.lastSyncedAtMillis())
        val emptyPage = mailRepo.readAllCachedPage(ListQuery(), limit = 20, offset = 0)
        assertTrue(emptyPage.items.isEmpty())
        assertTrue(emptyPage.endReached)

        insertMails(
            entity(
                id = "m-meta-newest",
                sourceId = sourceB,
                subject = "Meta Newest",
                senderAddress = "bob@example.test",
                recipients = listOf("reader@example.test"),
                sentAt = Instant.parse("2026-12-08T14:00:00Z"),
                bodyState = CacheBodyState.METADATA_ONLY,
            ),
            entity(
                id = "m-ready-mid",
                sourceId = sourceA,
                extraSources = listOf(sourceB),
                subject = "Ready Mid",
                senderAddress = "alice@example.test",
                recipients = listOf("notreader@example.test"),
                sentAt = Instant.parse("2026-12-08T13:00:00Z"),
                bodyState = CacheBodyState.READY,
            ),
            entity(
                id = "m-meta-old",
                sourceId = sourceA,
                subject = "Meta Old",
                senderAddress = "reader@example.test",
                recipients = listOf("other@example.test"),
                sentAt = Instant.parse("2026-12-08T12:00:00Z"),
                bodyState = CacheBodyState.METADATA_ONLY,
            ),
            entity(
                id = "m-ready-null-date",
                sourceId = sourceA,
                subject = "Ready Null Date",
                senderAddress = "other@example.test",
                recipients = listOf("notreader@example.test"),
                sentAt = null,
                bodyState = CacheBodyState.READY,
            ),
        )

        // Empty source table yields null lastSyncedAtMillis.
        cacheManager.readExistingCache(stamp) { db ->
            assertNull(localSearch.lastSyncedAtMillis(db))
        }
        assertNull(mailRepo.lastSyncedAtMillis())

        // Insert sources with updatedAtMillis and verify MAX(updatedAtMillis).
        val ticket = cacheManager.ticket(stamp, FetchPriority.FOREGROUND)
        cacheManager.writeMetadata(ticket, growthPages = 4) { db ->
            db.sourceDao().upsertAll(
                listOf(
                    SourceEntity(id = sourceA, name = "Source A", updatedAtMillis = 1_700_000_001_000L),
                    SourceEntity(id = sourceB, name = "Source B", updatedAtMillis = 1_700_000_005_000L),
                ),
            )
        }

        cacheManager.readExistingCache(stamp) { db ->
            assertEquals(1_700_000_005_000L, localSearch.lastSyncedAtMillis(db))

            // listAllCached returns READY + METADATA_ONLY newest-first with NULLS LAST.
            val all = localSearch.listAllCached(db, ListQuery(), limit = 20, offset = 0)
            assertEquals(
                listOf("m-meta-newest", "m-ready-mid", "m-meta-old", "m-ready-null-date"),
                all.map { it.key.id },
            )

            // listAllCached honors sourceIds filter (including mail_source join).
            val bySourceB = localSearch.listAllCached(
                db,
                ListQuery(sourceIds = setOf(sourceB)),
                limit = 20,
                offset = 0,
            )
            assertEquals(listOf("m-meta-newest", "m-ready-mid"), bySourceB.map { it.key.id })

            // listAllCached honors exact mailbox filter across sender and recipients.
            val byMailbox = localSearch.listAllCached(
                db,
                ListQuery(mailbox = "reader@example.test"),
                limit = 20,
                offset = 0,
            )
            assertEquals(listOf("m-meta-newest", "m-meta-old"), byMailbox.map { it.key.id })

            // listCached remains strictly READY-only.
            val readyOnly = localSearch.listCached(db, ListQuery(), limit = 20, offset = 0)
            assertEquals(listOf("m-ready-mid", "m-ready-null-date"), readyOnly.map { it.key.id })
        }

        assertEquals(1_700_000_005_000L, mailRepo.lastSyncedAtMillis())

        // MailRepository.readAllCachedPage paginates READY + METADATA_ONLY.
        val page1 = mailRepo.readAllCachedPage(ListQuery(), limit = 2, offset = 0)
        assertEquals(listOf("m-meta-newest", "m-ready-mid"), page1.items.map { it.key.id })
        assertFalse(page1.endReached)
        val page2 = mailRepo.readAllCachedPage(ListQuery(), limit = 2, offset = 2)
        assertEquals(listOf("m-meta-old", "m-ready-null-date"), page2.items.map { it.key.id })
        assertTrue(page2.endReached)

        // MailRepository.list(ListQuery(cachedOnly = true)) remains strictly READY-only.
        val cachedOnlyFlow = mailRepo.list(ListQuery(cachedOnly = true))
        mailRepo.loadNext()
        assertEquals(listOf("m-ready-mid", "m-ready-null-date"), cachedOnlyFlow.first().items.map { it.key.id })

        // Batched multi-source refresh persists per-source MailSourceEntity links and updates lastSyncedAtMillis.
        val multiSourceApi = object : OpenArchiverApi {
            override suspend fun sources(stamp: SessionStamp): List<SourceSummary> = listOf(
                SourceSummary(sourceA, "Source A"),
                SourceSummary(sourceB, "Source B"),
            )

            override suspend fun page(stamp: SessionStamp, sourceId: String, page: Int, limit: Int): ArchivePage =
                if (page == 1) {
                    val shared = MailSummary(
                        key = MailKey(identity, "m-shared"),
                        sourceId = sourceA,
                        subject = "Shared Across Sources",
                        senderAddress = "shared@example.test",
                        senderName = "Shared",
                        recipients = listOf("reader@example.test"),
                        sentAt = Instant.parse("2026-12-08T15:00:00Z"),
                        archivedAt = Instant.parse("2026-12-08T15:01:00Z"),
                        sizeBytes = 512L,
                        storagePath = "2026/m-shared.eml",
                        attachments = AttachmentPresence.NO,
                        completeness = MetadataCompleteness.LIST,
                    )
                    ArchivePage(listOf(shared), total = 1L, page = 1, limit = limit)
                } else {
                    ArchivePage(emptyList(), total = 1L, page = page, limit = limit)
                }

            override suspend fun search(stamp: SessionStamp, query: SearchQuery) = error("unused")
            override suspend fun facets(stamp: SessionStamp, field: String, query: String) = emptyList<String>()
        }
        val syncRepo = DefaultMailRepository(
            api = multiSourceApi,
            currentStamp = { stamp },
            cacheManagerFor = { cacheManager },
            clockMillis = { 1_700_000_009_000L },
        )
        syncRepo.list(ListQuery())
        syncRepo.refresh()
        assertEquals(1_700_000_009_000L, syncRepo.lastSyncedAtMillis())
        cacheManager.readExistingCache(stamp) { db ->
            val linkedSources = db.mailSourceDao().findSourcesForMail("m-shared")
            assertEquals(listOf(sourceA, sourceB).sorted(), linkedSources)
        }
    }

    private suspend fun insertMails(vararg entries: Pair<MailEntity, List<MailSourceEntity>>) {
        val ticket = cacheManager.ticket(stamp, FetchPriority.FOREGROUND)
        cacheManager.writeMetadata(ticket, growthPages = maxOf(8, entries.size * 4)) { db ->
            db.mailDao().upsertAll(entries.map { it.first })
            db.mailSourceDao().upsertAll(entries.flatMap { it.second })
        }
    }

    private fun entity(
        id: String,
        sourceId: String = sourceA,
        extraSources: List<String> = emptyList(),
        subject: String? = null,
        senderAddress: String? = "sender@example.test",
        recipients: List<String> = emptyList(),
        sentAt: Instant? = Instant.parse("2026-12-08T10:00:00Z"),
        archivedAt: Instant? = Instant.parse("2026-12-08T10:01:00Z"),
        attachments: AttachmentPresence = AttachmentPresence.UNKNOWN,
        storagePath: String? = "2026/$id.eml",
        sizeBytes: Long? = 1024L,
        bodyState: CacheBodyState = CacheBodyState.METADATA_ONLY,
        bodyText: String? = null,
    ): Pair<MailEntity, List<MailSourceEntity>> {
        val summary = MailSummary(
            key = MailKey(identity, id),
            sourceId = sourceId,
            subject = subject,
            senderAddress = senderAddress,
            senderName = "Sender",
            recipients = recipients,
            sentAt = sentAt,
            archivedAt = archivedAt,
            sizeBytes = sizeBytes,
            storagePath = storagePath,
            attachments = attachments,
            completeness = MetadataCompleteness.LIST,
        )
        val mailEntity = summary.toMailEntity(
            existing = null,
            preservedBodyText = bodyText,
            nowMillis = 1_700_000_000_000L,
        ).copy(bodyState = bodyState)
        val links = (listOf(sourceId) + extraSources).distinct().map { MailSourceEntity(id, it) }
        return mailEntity to links
    }
}
