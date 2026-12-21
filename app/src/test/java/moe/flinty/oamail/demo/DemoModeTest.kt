package moe.flinty.oamail.demo

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import moe.flinty.oamail.attachment.AttachmentExporter
import moe.flinty.oamail.attachment.AttachmentRepository
import moe.flinty.oamail.attachment.ShareLeaseStore
import moe.flinty.oamail.cache.LimitChangeResult
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.connection.ConnectionRepository
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.MailRepository
import moe.flinty.oamail.mail.SearchQuery
import moe.flinty.oamail.mail.SearchRepository
import moe.flinty.oamail.mail.SearchScope
import moe.flinty.oamail.mail.SearchSort
import moe.flinty.oamail.prefetch.NetworkEligibilityProvider
import moe.flinty.oamail.prefetch.PrefetchScheduler
import moe.flinty.oamail.reader.BodyRepository
import moe.flinty.oamail.reader.ExternalImagePolicy
import moe.flinty.oamail.reader.ReadingSession
import moe.flinty.oamail.state.Appearance
import moe.flinty.oamail.state.ReadFacts
import moe.flinty.oamail.state.ReadingDensity
import moe.flinty.oamail.state.ThemeMode
import moe.flinty.oamail.ui.AppDependencies
import moe.flinty.oamail.ui.AppState
import moe.flinty.oamail.ui.AppViewModel
import moe.flinty.oamail.ui.ColdStartPreload
import moe.flinty.oamail.ui.IdentityServices
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DemoModeTest {
    private val testDispatcher = StandardTestDispatcher()
    private val fixedNow = Instant.parse("2026-12-17T10:00:00Z")

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun demoLocaleResolvesChineseAndEnglishLocales() {
        assertEquals(DemoLocale.EN, DemoLocale.fromLocale(Locale.US))
        assertEquals(DemoLocale.EN, DemoLocale.fromLocale(Locale.UK))
        assertEquals(DemoLocale.EN, DemoLocale.fromLocale(Locale.FRENCH))
        assertEquals(DemoLocale.ZH, DemoLocale.fromLocale(Locale.SIMPLIFIED_CHINESE))
        assertEquals(DemoLocale.ZH, DemoLocale.fromLocale(Locale.forLanguageTag("zh-Hans-CN")))
        assertEquals(DemoLocale.ZH, DemoLocale.fromLocale(Locale.forLanguageTag("zh")))
    }

    @Test
    fun demoDependenciesExposeLocalizedMailsSearchAttachmentsAndOfflineImages() = runTest(testDispatcher) {
        val enDemo = DemoAppDependencies(locale = DemoLocale.EN, now = fixedNow)
        val zhDemo = DemoAppDependencies(locale = DemoLocale.ZH, now = fixedNow)
        try {
            assertTrue(enDemo.isDemoMode)
            assertTrue(zhDemo.isDemoMode)

            val enStamp = enDemo.startSession(triggerAppStart = false)
            assertEquals(DemoAppDependencies.DEMO_IDENTITY, enStamp.identity)
            assertEquals(enStamp, enDemo.currentSession.value)

            val enServices = enDemo.identityServices(enStamp.identity)
            val zhServices = zhDemo.identityServices(zhDemo.startSession(triggerAppStart = false).identity)
            assertEquals(listOf("Work Mail", "Personal Archive"), enServices.sources().map { it.name })
            assertEquals(listOf("工作邮箱", "个人归档"), zhServices.sources().map { it.name })

            // Mail list & filtering
            val allEn = enDemo.mailRepository.list(ListQuery()).first()
            assertEquals(20, allEn.items.size)
            assertTrue(allEn.endReached)
            assertTrue(allEn.failedSources.isEmpty())
            assertFalse(allEn.items.first().subject.orEmpty().contains("OA Mail Preview"))

            val workOnly = enDemo.mailRepository.list(ListQuery(sourceIds = setOf(enServices.sources().first().id))).first()
            assertTrue(workOnly.items.isNotEmpty())
            assertTrue(workOnly.items.all { it.sourceId == enServices.sources().first().id })

            // Search: keywords, attachments (true & false), UTC dates, sort, pagination
            val invoiceSearch = enDemo.searchRepository.search(
                SearchQuery(keywords = "invoice", hasAttachments = true),
                SearchScope.ONLINE,
            )
            assertEquals(1, invoiceSearch.page.items.size)
            assertEquals("demo-3", invoiceSearch.page.items.single().key.id)

            val noAttachmentSearch = enDemo.searchRepository.search(
                SearchQuery(hasAttachments = false),
                SearchScope.LOCAL_CACHE,
            )
            assertTrue(noAttachmentSearch.page.items.isNotEmpty())
            assertTrue(noAttachmentSearch.page.items.all { it.attachments == AttachmentPresence.NO })

            val recentDate = fixedNow.atZone(ZoneOffset.UTC).toLocalDate()
            val dateSearch = enDemo.searchRepository.search(
                SearchQuery(dateFrom = recentDate, dateTo = recentDate, sort = SearchSort.DATE_ASC),
                SearchScope.ONLINE,
            )
            assertTrue(dateSearch.page.items.isNotEmpty())
            assertTrue(
                dateSearch.page.items.zipWithNext().all { (a, b) ->
                    !(a.sentAt ?: Instant.EPOCH).isAfter(b.sentAt ?: Instant.EPOCH)
                },
            )

            // Body, sample attachment preview, and strictly offline external image consent
            val firstMail = allEn.items.first()
            enDemo.openReadingSession(firstMail.key).use { session ->
                assertTrue(session.bodyHandle.hasHtml)
                assertTrue(session.bodyHandle.attachments.isNotEmpty())
                val firstAttachment = session.bodyHandle.attachments.first()
                val preview = enDemo.demoAttachmentPreview(firstMail.key, firstAttachment)
                assertNotNull(preview)
                assertEquals("design-handoff-v2.pdf", preview!!.filename)
                assertTrue(preview.content.contains("Palette"))

                val bodySession = session.bodySession!!
                val imgUrl = "${bodySession.baseUrl}${DemoAppDependencies.SAMPLE_PALETTE_IMAGE_PATH}"
                // Blocked prior to explicit consent
                val blocked = bodySession.resources.resolveUrl(imgUrl)
                assertEquals(403, blocked.statusCode)
                blocked.stream.close()

                // Allowed after one-time consent -> returns valid in-memory PNG with zero network
                enDemo.externalImagePolicy.allowOnce(bodySession.id)
                val allowed = bodySession.resources.resolveUrl(imgUrl)
                assertEquals(200, allowed.statusCode)
                assertEquals("image/png", allowed.mimeType)
                val pngBytes = allowed.stream.use { it.readBytes() }
                assertTrue("Expected valid PNG header", pngBytes.size > 32)
                assertEquals(0x89.toByte(), pngBytes[0])
                assertEquals('P'.code.toByte(), pngBytes[1])
                assertEquals('N'.code.toByte(), pngBytes[2])
                assertEquals('G'.code.toByte(), pngBytes[3])

                // First presentation marks opened in memory
                session.presented(session.id)
            }
            val readStatusAfterOpen = enServices.readStateStore
                .observe(firstMail.key, ReadFacts(firstMail.sentAt, firstMail.archivedAt))
                .first()
            assertEquals(ReadStatus.READ, readStatusAfterOpen)

            // Swipe toggle & undo work cleanly in memory
            val secondMail = allEn.items[1]
            val undoToken = enServices.readStateStore.toggleSwipe(secondMail.key, ReadFacts(secondMail.sentAt, secondMail.archivedAt))
            assertNotNull(undoToken)
            assertTrue(enServices.readStateStore.undo(undoToken!!))

            // In-memory storage & appearance mutations work smoothly
            val previewLimit = enServices.cacheMaintenance.previewLimit(256 * MIB)
            assertEquals(LimitChangeResult.APPLIED, enServices.cacheMaintenance.applyLimit(previewLimit, confirmed = true))
            assertEquals(256 * MIB, enServices.settingsRepository.observe().first().cacheLimitBytes)

            val zhFirst = zhDemo.mailRepository.list(ListQuery()).first().items.first()
            val zhBody = zhDemo.bodyRepository.ensureBody(zhFirst.key, moe.flinty.oamail.core.FetchPriority.FOREGROUND)
            zhBody.use { handle ->
                val zhPreview = zhDemo.demoAttachmentPreview(zhFirst.key, handle.attachments.first())
                assertNotNull(zhPreview)
                assertEquals("设计交付说明-v2.pdf", zhPreview!!.filename)
                assertTrue(zhPreview.content.contains("配色"))
            }
        } finally {
            enDemo.close()
            zhDemo.close()
        }
    }

    @Test
    fun appViewModelEnterAndExitDemoModeIsStrictlyIsolatedFromRealDependencies() = runTest(testDispatcher) {
        val realDeps = StrictDisconnectedAppDependencies()
        var createdDemo: DemoAppDependencies? = null
        val appVm = AppViewModel(
            dependencies = realDeps,
            demoDependenciesFactory = { locale ->
                DemoAppDependencies(DemoLocale.fromLocale(locale), now = fixedNow).also { createdDemo = it }
            },
        )
        runCurrent()

        assertEquals(AppState.NeedsConnection, appVm.state.value)
        assertEquals(1, realDeps.startSessionCalls.get())

        // Enter Demo Mode from NeedsConnection: never touches real ConnectionRepository / Vault / DB.
        appVm.enterDemoMode(Locale.US)
        runCurrent()

        val connected = appVm.state.value as? AppState.Connected
        assertNotNull("Expected Connected state in Demo Mode", connected)
        assertTrue(connected!!.isDemo)
        assertEquals(DemoAppDependencies.DEMO_IDENTITY, connected.stamp.identity)
        assertTrue(connected.activeDependencies!!.isDemoMode)
        assertEquals(1, realDeps.startSessionCalls.get())
        assertEquals(0, realDeps.connectionRepoAccesses.get())

        // Theme & density changes inside Demo Mode propagate live to AppViewModel.appearance.
        val darkComfortable = Appearance(
            theme = ThemeMode.DARK,
            dynamicColor = false,
            density = ReadingDensity.COMFORTABLE,
        )
        connected.scope.services.settingsRepository.updateAppearance(darkComfortable)
        runCurrent()
        assertEquals(darkComfortable, appVm.appearance.value)

        // Exit Demo Mode: clears demo session and returns cleanly to NeedsConnection without touching real Vault/DB.
        appVm.exitDemoMode()
        runCurrent()

        assertEquals(AppState.NeedsConnection, appVm.state.value)
        assertNull(createdDemo!!.currentSession.value)
        assertEquals(Appearance(), appVm.appearance.value)
        assertEquals(1, realDeps.startSessionCalls.get())
        assertEquals(0, realDeps.connectionRepoAccesses.get())
    }

    @Test
    fun demoModeSupportsInMemoryBatchReadUnreadUndoAndDelete() = runTest(testDispatcher) {
        val demo = DemoAppDependencies(locale = DemoLocale.EN, now = fixedNow)
        try {
            val stamp = demo.startSession(triggerAppStart = false)
            val services = demo.identityServices(stamp.identity)
            val store = services.readStateStore

            val initial = demo.mailRepository.list(ListQuery()).first().items
            assertEquals(20, initial.size)
            val m1 = initial[0] // unread (18 min ago, after 2-day baseline)
            val m2 = initial[1] // unread (2 hr ago)
            val m5 = initial[4] // read (3 days ago, before 2-day baseline)

            // Batch mark read skips already-read m5 and writes overrides for m1 & m2.
            val readToken = store.setReadBatch(
                items = listOf(m1, m2, m5).map { it.key to ReadFacts(it.sentAt, it.archivedAt) },
                read = true,
            )
            assertNotNull(readToken)
            assertEquals(2, readToken!!.count)
            assertEquals(ReadStatus.READ, readToken.targetStatus)

            val overrides = store.observeOverrides().first()
            assertEquals(true, overrides[m1.key.id])
            assertEquals(true, overrides[m2.key.id])
            assertEquals(ReadStatus.READ, store.resolveStatus(ReadFacts(m1.sentAt, m1.archivedAt), overrides[m1.key.id]))

            // Opening m1 bumps its version; partial batch undo restores only m2.
            store.markOpened(m1.key)
            assertEquals(1, store.undoBatch(readToken))
            assertEquals(ReadStatus.READ, store.observe(m1.key, ReadFacts(m1.sentAt, m1.archivedAt)).first())
            assertEquals(ReadStatus.UNREAD, store.observe(m2.key, ReadFacts(m2.sentAt, m2.archivedAt)).first())

            // Batch mark unread overrides m5 to UNREAD, then full undo restores m5 to READ.
            val unreadToken = store.setReadBatch(
                items = listOf(m5.key to ReadFacts(m5.sentAt, m5.archivedAt)),
                read = false,
            )
            assertNotNull(unreadToken)
            assertEquals(ReadStatus.UNREAD, store.observe(m5.key, ReadFacts(m5.sentAt, m5.archivedAt)).first())
            assertEquals(1, store.undoBatch(unreadToken!!))
            assertEquals(ReadStatus.READ, store.observe(m5.key, ReadFacts(m5.sentAt, m5.archivedAt)).first())

            // In-memory batch delete removes mails from list, cached page, search, previews, and read overrides.
            val deleteResult = demo.mailRepository.deleteMails(listOf(m1.key.id, "demo-3"))
            assertTrue(deleteResult.allSucceeded)
            assertEquals(setOf(m1.key.id, "demo-3"), deleteResult.deletedIds)

            val afterDelete = demo.mailRepository.list(ListQuery()).first().items
            assertEquals(18, afterDelete.size)
            assertTrue(afterDelete.none { it.key.id == m1.key.id || it.key.id == "demo-3" })

            val cachedAfterDelete = demo.mailRepository.readAllCachedPage(ListQuery(), limit = 50, offset = 0).items
            assertEquals(18, cachedAfterDelete.size)

            val invoiceSearch = demo.searchRepository.search(
                SearchQuery(keywords = "invoice", hasAttachments = true),
                SearchScope.ONLINE,
            )
            assertTrue("Deleted demo-3 must not appear in Demo Mode search", invoiceSearch.page.items.isEmpty())
            assertTrue(services.previews(listOf(m1.key.id, "demo-3")).isEmpty())
            assertFalse(m1.key.id in store.observeOverrides().first())
        } finally {
            demo.close()
        }
    }

    /**
     * Disconnected [AppDependencies] whose real services all throw if accessed, verifying that
     * Demo Mode never writes credentials, opens real databases, or touches real network clients.
     */
    private class StrictDisconnectedAppDependencies : AppDependencies {
        private val sessionFlow = MutableStateFlow<SessionStamp?>(null)
        val startSessionCalls = AtomicInteger(0)
        val connectionRepoAccesses = AtomicInteger(0)

        override val connectionRepository: ConnectionRepository
            get() {
                connectionRepoAccesses.incrementAndGet()
                throw AssertionError("Demo Mode must never touch real ConnectionRepository / CredentialVault")
            }
        override val currentSession: StateFlow<SessionStamp?> = sessionFlow
        override val mailRepository: MailRepository
            get() = throw AssertionError("Demo Mode must never touch real MailRepository")
        override val searchRepository: SearchRepository
            get() = throw AssertionError("Demo Mode must never touch real SearchRepository")
        override val bodyRepository: BodyRepository
            get() = throw AssertionError("Demo Mode must never touch real BodyRepository")
        override val attachmentRepository: AttachmentRepository
            get() = throw AssertionError("Demo Mode must never touch real AttachmentRepository")
        override val attachmentExporter: AttachmentExporter
            get() = throw AssertionError("Demo Mode must never touch real AttachmentExporter")
        override val shareLeaseStore: ShareLeaseStore
            get() = throw AssertionError("Demo Mode must never touch real ShareLeaseStore")
        override val prefetchScheduler: PrefetchScheduler
            get() = throw AssertionError("Demo Mode must never touch real PrefetchScheduler")
        override val networkEligibilityProvider: NetworkEligibilityProvider
            get() = throw AssertionError("Demo Mode must never touch real NetworkEligibilityProvider")
        override val externalImagePolicy: ExternalImagePolicy
            get() = throw AssertionError("Demo Mode must never touch real ExternalImagePolicy")

        override fun peekColdStartPreload(): ColdStartPreload = ColdStartPreload(stamp = null)

        override suspend fun startSession(triggerAppStart: Boolean): SessionStamp? {
            startSessionCalls.incrementAndGet()
            return null
        }

        override suspend fun identityServices(identity: IdentityKey): IdentityServices =
            throw AssertionError("Demo Mode must never touch real IdentityServices")

        override suspend fun openReadingSession(key: MailKey): ReadingSession =
            throw AssertionError("Demo Mode must never touch real ReadingSession")
    }
}
