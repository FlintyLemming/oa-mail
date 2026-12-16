package moe.flinty.oamail.reader

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import moe.flinty.oamail.cache.AttachmentEntity
import moe.flinty.oamail.cache.BodyManifestEntity
import moe.flinty.oamail.cache.BudgetedDatabaseWriter
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.CacheCommitter
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.CachePin
import moe.flinty.oamail.cache.CacheTicket
import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.cache.MailEntity
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.cache.StagedBody
import moe.flinty.oamail.cache.StaleCacheGenerationException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.FetchedMime
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.MailRepository
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.MailWindow
import moe.flinty.oamail.mail.MetadataCompleteness
import moe.flinty.oamail.mail.RemoteAttachment
import moe.flinty.oamail.mail.toMailEntity
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BodyPipelineTest {
    private val identity = IdentityKey("https://archive.example/api/v1/", "u-pipeline")
    private val stamp = SessionStamp(identity, 1L)

    private data class StoredMailRow(
        var bodyState: CacheBodyState = CacheBodyState.METADATA_ONLY,
        var attachmentPresence: AttachmentPresence = AttachmentPresence.UNKNOWN,
        var searchText: String = "Initial Subject\nsender@example.test",
        var searchFolded: String = "initial subject\nsender@example.test",
    )

    private class FakeBodyStorageBackend(
        private val identity: IdentityKey,
    ) : BodyStorageBackend {
        private var counter = 0
        var activePins = 0
        val objects = LinkedHashMap<ObjectId, Pair<CacheObjectKind, ByteArray>>()
        val committedObjectIds = LinkedHashSet<ObjectId>()
        val mails = LinkedHashMap<String, StoredMailRow>()
        val manifests = LinkedHashMap<String, BodyManifestEntity>()
        val attachmentRowsByMail = LinkedHashMap<String, List<AttachmentEntity>>()
        var failNextCommitWith: Throwable? = null
        var onAfterCommit: (() -> Unit)? = null
        var commitCount = 0
        val corruptObjectIds = LinkedHashSet<ObjectId>()
        val quarantinedMails = mutableListOf<Pair<SessionStamp, String>>()
        var onQuarantine: ((SessionStamp, String) -> Unit)? = null
        var onVerifyObject: (suspend (ObjectId, CacheObjectKind) -> Unit)? = null

        fun seedMail(id: String, presence: AttachmentPresence = AttachmentPresence.UNKNOWN) {
            mails[id] = StoredMailRow(attachmentPresence = presence)
        }

        fun storeMime(rawBytes: ByteArray): ObjectId {
            val id = ObjectId(String.format("%032x", ++counter))
            objects[id] = CacheObjectKind.MIME to rawBytes
            return id
        }

        override suspend fun pin(key: MailKey): CachePin {
            activePins++
            var closed = false
            return object : CachePin {
                override val key: MailKey = key
                override fun close() {
                    if (!closed) {
                        closed = true
                        activePins--
                    }
                }
            }
        }

        override suspend fun readReadySnapshot(stamp: SessionStamp, mailId: String): ReadyBodySnapshot? {
            val mail = mails[mailId] ?: return null
            return ReadyBodySnapshot(mail.bodyState, manifests[mailId])
        }

        override suspend fun isObjectCommitted(stamp: SessionStamp, objectId: ObjectId): Boolean =
            objectId in committedObjectIds

        override suspend fun verifyObject(objectId: ObjectId, expectedKind: CacheObjectKind): Boolean {
            onVerifyObject?.invoke(objectId, expectedKind)
            if (objectId in corruptObjectIds) return false
            val entry = objects[objectId] ?: return false
            return entry.first == expectedKind
        }

        override suspend fun quarantineCorruptBody(stamp: SessionStamp, mailId: String) {
            quarantinedMails += stamp to mailId
            onQuarantine?.invoke(stamp, mailId)
            val mail = mails[mailId] ?: return
            if (mail.bodyState != CacheBodyState.READY) return
            val oldManifest = manifests.remove(mailId)
            if (oldManifest != null) {
                val ids = LinkedHashSet<ObjectId>()
                runCatching { ObjectId(oldManifest.mimeObjectId) }.getOrNull()?.let { ids += it }
                oldManifest.htmlObjectId?.let { runCatching { ObjectId(it) }.getOrNull()?.let { id -> ids += id } }
                oldManifest.textObjectId?.let { runCatching { ObjectId(it) }.getOrNull()?.let { id -> ids += id } }
                ManifestMetadataCodec.decodeStringMap(oldManifest.cidMapJson)?.values?.forEach {
                    runCatching { ObjectId(it) }.getOrNull()?.let { id -> ids += id }
                }
                committedObjectIds.removeAll(ids)
                ids.forEach { objects.remove(it) }
            }
            mail.bodyState = CacheBodyState.METADATA_ONLY
        }

        override suspend fun writeObject(
            ticket: CacheTicket,
            kind: CacheObjectKind,
            source: InputStream,
        ): ObjectId {
            val id = ObjectId(String.format("%032x", ++counter))
            objects[id] = kind to source.readBytes()
            return id
        }

        override fun openObject(objectId: ObjectId): InputStream =
            ByteArrayInputStream(objects.getValue(objectId).second)

        override suspend fun deleteObjectIfUncommitted(stamp: SessionStamp, objectId: ObjectId) {
            if (objectId !in committedObjectIds) {
                objects.remove(objectId)
            }
        }

        override suspend fun commit(ticket: CacheTicket, stagedBody: StagedBody) {
            failNextCommitWith?.let { err ->
                failNextCommitWith = null
                throw err
            }
            val mail = mails[stagedBody.key.id] ?: throw AppFailureException(AppFailure.Storage)
            val newIds = LinkedHashSet<ObjectId>().apply {
                add(stagedBody.mime)
                stagedBody.html?.let(::add)
                stagedBody.text?.let(::add)
                addAll(stagedBody.cid.values)
                addAll(stagedBody.attachmentObjects)
            }
            // Verify every object exists before atomic commit.
            for (id in newIds) {
                if (id !in objects) throw AppFailureException(AppFailure.CorruptContent)
            }

            // Retire previous mail's objects not in newIds.
            val oldManifest = manifests[stagedBody.key.id]
            val oldIds = LinkedHashSet<ObjectId>()
            if (oldManifest != null) {
                oldIds += ObjectId(oldManifest.mimeObjectId)
                oldManifest.htmlObjectId?.let { oldIds += ObjectId(it) }
                oldManifest.textObjectId?.let { oldIds += ObjectId(it) }
                ManifestMetadataCodec.decodeStringMap(oldManifest.cidMapJson)?.values?.forEach {
                    oldIds += ObjectId(it)
                }
            }
            val toRetire = oldIds - newIds
            committedObjectIds.removeAll(toRetire)
            toRetire.forEach { objects.remove(it) }
            committedObjectIds.addAll(newIds)

            manifests[stagedBody.key.id] = BodyManifestEntity(
                mailId = stagedBody.key.id,
                mimeObjectId = stagedBody.mime.value,
                htmlObjectId = stagedBody.html?.value,
                textObjectId = stagedBody.text?.value,
                cidMapJson = CacheCommitter.encodeStringMap(stagedBody.cid.mapValues { it.value.value }),
                attachmentsJson = CacheCommitter.encodeStringList(stagedBody.attachmentObjects.map { it.value }),
                headersJson = stagedBody.headersJson ?: "{}",
                externalImagesJson = stagedBody.externalImagesJson ?: "{}",
                generation = ticket.generation,
                committedAtMillis = 1_700_000_000_000L + (++commitCount),
            )
            stagedBody.attachmentRows?.let { attachmentRowsByMail[stagedBody.key.id] = it }
            if (stagedBody.plainSearchText != null) {
                val combined = CacheCommitter.combineHeaderAndBodySearchText(mail.searchText, stagedBody.plainSearchText)
                mail.searchText = combined
                mail.searchFolded = combined.lowercase(Locale.ROOT)
            }
            if (stagedBody.attachmentPresence != null) {
                mail.attachmentPresence = stagedBody.attachmentPresence
            }
            mail.bodyState = CacheBodyState.READY
            onAfterCommit?.invoke()
        }

        override suspend fun reconcile() = Unit
    }

    private class FakeMailRepository(
        private val onFetch: suspend (MailKey, FetchPriority) -> FetchedMime,
    ) : MailRepository {
        var fetchCalls = 0
        override fun list(query: ListQuery): Flow<MailWindow> = emptyFlow()
        override suspend fun loadNext() = Unit
        override suspend fun refresh() = Unit
        override suspend fun retryFailed() = Unit
        override suspend fun fetchMime(key: MailKey, priority: FetchPriority): FetchedMime {
            fetchCalls++
            return onFetch(key, priority)
        }
    }

    private fun sampleSummary(key: MailKey): MailSummary = MailSummary(
        key = key,
        sourceId = "s1",
        subject = "Server Subject",
        senderAddress = "sender@example.test",
        senderName = "Sender",
        recipients = listOf("flat-recipient@example.test"),
        sentAt = Instant.parse("2026-12-08T10:00:00Z"),
        archivedAt = Instant.parse("2026-12-08T10:01:00Z"),
        sizeBytes = 1024L,
        storagePath = "2026/${key.id}.eml",
        attachments = AttachmentPresence.UNKNOWN,
        completeness = MetadataCompleteness.DETAIL,
    )

    @Test
    fun ensureBodyRunsFetchParseSanitizeCommitUpdatesFullSearchAndRefinesAttachmentPresence() = runTest {
        val backend = FakeBodyStorageBackend(identity)
        val key = MailKey(identity, "m-full")
        backend.seedMail(key.id, AttachmentPresence.UNKNOWN)

        // Include > 64 KiB plain text to prove plainSearchText is NOT truncated to 32 KiB metadata limit.
        val longPlainText = "中文全文检索锚点 " + "searchtoken ".repeat(7_000) + " TAIL_END_MARKER"
        assertTrue(longPlainText.toByteArray(StandardCharsets.UTF_8).size > 80 * KIB)

        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val pngB64 = Base64.getEncoder().encodeToString(pngBytes)
        val pdfB64 = Base64.getEncoder().encodeToString("%PDF-1.4\nbody".toByteArray())
        val rawMime = (
            "From: \"Alice\" <alice@example.test>\r\n" +
                "To: bob@example.test\r\n" +
                "Cc: carol@example.test\r\n" +
                "Bcc: secret@example.test\r\n" +
                "Subject: Pipeline Test\r\n" +
                "MIME-Version: 1.0\r\n" +
                "Content-Type: multipart/mixed; boundary=\"mix1\"\r\n\r\n" +
                "--mix1\r\nContent-Type: multipart/alternative; boundary=\"alt1\"\r\n\r\n" +
                "--alt1\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n$longPlainText\r\n" +
                "--alt1\r\nContent-Type: multipart/related; boundary=\"rel1\"\r\n\r\n" +
                "--rel1\r\nContent-Type: text/html; charset=UTF-8\r\n\r\n" +
                "<script>evil()</script><p>Hello</p><img src=\"cid:pic@test\"><img src=\"https://cdn.example/banner.png\">\r\n" +
                "--rel1\r\nContent-Type: image/png\r\nContent-ID: <pic@test>\r\nContent-Disposition: inline\r\nContent-Transfer-Encoding: base64\r\n\r\n$pngB64\r\n" +
                "--rel1--\r\n" +
                "--alt1--\r\n" +
                "--mix1\r\nContent-Type: application/pdf\r\nContent-Disposition: attachment; filename=\"doc.pdf\"\r\nContent-Transfer-Encoding: base64\r\n\r\n$pdfB64\r\n" +
                "--mix1--\r\n"
            ).toByteArray(StandardCharsets.UTF_8)

        val remoteMatchPdf = RemoteAttachment(
            id = "rem-doc",
            filename = "doc.pdf",
            mimeType = "application/pdf",
            sizeBytes = 13L,
            storagePath = "storage/doc.pdf",
        )
        val mailRepo = FakeMailRepository { k, prio ->
            val mimeId = backend.storeMime(rawMime)
            FetchedMime(
                ticket = CacheTicket(stamp, generation = 1L, priority = prio),
                metadata = sampleSummary(k),
                attachments = listOf(remoteMatchPdf),
                objectId = mimeId,
            )
        }
        val bodyRepo = DefaultBodyRepository(
            mailRepository = mailRepo,
            currentStamp = { stamp },
            backendFor = { backend },
        )

        val handle = bodyRepo.ensureBody(key, FetchPriority.FOREGROUND)
        try {
            assertEquals(1, backend.activePins)
            assertEquals(1, mailRepo.fetchCalls)
            assertTrue(handle.hasHtml)
            assertTrue(handle.hasText)
            assertEquals(listOf(Mailbox("bob@example.test", null)), handle.headers.to)
            assertEquals(listOf(Mailbox("carol@example.test", null)), handle.headers.cc)
            assertEquals(listOf(Mailbox("secret@example.test", null)), handle.headers.bcc)
            assertEquals(1, handle.attachments.size)
            val alt = handle.attachments.single() as AttachmentRef.Alternatives
            assertEquals(2, alt.entries.size)
            assertEquals(1, handle.externalImages.size)

            // Verify DB state updated atomically: READY, attachmentPresence refined UNKNOWN -> YES, full searchFolded!
            val mailRow = backend.mails.getValue(key.id)
            assertEquals(CacheBodyState.READY, mailRow.bodyState)
            assertEquals(AttachmentPresence.YES, mailRow.attachmentPresence)
            assertTrue(mailRow.searchFolded.contains("中文全文检索锚点"))
            assertTrue("Full >64 KiB plainSearchText must not be truncated", mailRow.searchFolded.contains("tail_end_marker"))

            // Verify committed HTML is sanitized and unsanitized raw HTML staging object was deleted!
            val manifest = backend.manifests.getValue(key.id)
            val committedHtml = backend.openObject(ObjectId(manifest.htmlObjectId!!)).use { it.readBytes().toString(StandardCharsets.UTF_8) }
            assertFalse(committedHtml.contains("<script>"))
            assertFalse(committedHtml.contains("cdn.example"))
            assertTrue(committedHtml.contains(HtmlSanitizer.EXPECTED_CSP))
            // Only committed objects remain (no leftover unsanitized raw HTML object!).
            assertEquals(backend.committedObjectIds, backend.objects.keys)

            // Verify BodySession serves sanitized HTML and CID with no-store, and blocks external image (403).
            val session = handle.openBodySession()
            try {
                val docResp = session.resources.resolveUrl(session.documentUrl)
                assertEquals(200, docResp.statusCode)
                assertEquals("text/html", docResp.mimeType)
                assertEquals("no-store", docResp.headers["Cache-Control"])
                val docHtml = docResp.stream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
                val imgs = Jsoup.parse(docHtml).select("img")
                val cidPath = imgs.first { it.attr("src").startsWith("cid/") }.attr("src")
                val imgPath = imgs.first { it.attr("src").startsWith("image/") }.attr("src")

                val cidResp = session.resources.resolveUrl("${session.baseUrl}$cidPath")
                assertEquals(200, cidResp.statusCode)
                assertEquals("image/png", cidResp.mimeType)
                assertEquals("no-store", cidResp.headers["Cache-Control"])
                assertArrayEquals(pngBytes, cidResp.stream.use { it.readBytes() })

                val extResp = session.resources.resolveUrl("${session.baseUrl}$imgPath")
                assertEquals(403, extResp.statusCode)
            } finally {
                session.close()
            }
        } finally {
            handle.close()
        }
        assertEquals(0, backend.activePins)

        // Second ensureBody reuses verified READY body offline with ZERO fetchMime calls!
        val cachedHandle = bodyRepo.ensureBody(key, FetchPriority.FOREGROUND)
        try {
            assertEquals(1, mailRepo.fetchCalls)
            assertEquals(handle.manifestId, cachedHandle.manifestId)
            assertEquals(listOf(Mailbox("secret@example.test", null)), cachedHandle.headers.bcc)
            assertEquals(1, cachedHandle.attachments.size)
            assertEquals(1, cachedHandle.externalImages.size)
        } finally {
            cachedHandle.close()
        }

        // Mail with zero attachments refines UNKNOWN -> NO!
        val noAttKey = MailKey(identity, "m-no-att")
        backend.seedMail(noAttKey.id, AttachmentPresence.UNKNOWN)
        val plainRepo = DefaultBodyRepository(
            mailRepository = FakeMailRepository { k, prio ->
                val mimeId = backend.storeMime("From: a@example.test\r\nSubject: Plain\r\n\r\nHello plain\r\n".toByteArray())
                FetchedMime(CacheTicket(stamp, 1L, prio), sampleSummary(k), emptyList(), mimeId)
            },
            currentStamp = { stamp },
            backendFor = { backend },
        )
        plainRepo.ensureBody(noAttKey, FetchPriority.FOREGROUND).use { h ->
            assertFalse(h.hasHtml)
            assertTrue(h.hasText)
            assertEquals("Hello plain\r\n", h.readPlainText())
        }
        assertEquals(AttachmentPresence.NO, backend.mails.getValue(noAttKey.id).attachmentPresence)
    }

    @Test
    fun sanitizerFailureBlocksReadyCommitCleansStagingAndPreservesPriorReadyVersion() = runTest {
        val backend = FakeBodyStorageBackend(identity)

        // Case 1: Fresh mail with HTML exceeding MAX_RAW_TAG_OPENERS complexity limit must NEVER become READY.
        val bombKey = MailKey(identity, "m-bomb")
        backend.seedMail(bombKey.id, AttachmentPresence.UNKNOWN)
        val bombHtml = "<b>".repeat(HtmlSanitizer.MAX_RAW_TAG_OPENERS + 1)
        val bombMime = ("From: a@example.test\r\nContent-Type: text/html; charset=UTF-8\r\n\r\n$bombHtml").toByteArray()

        val bombRepo = DefaultBodyRepository(
            mailRepository = FakeMailRepository { k, prio ->
                val mimeId = backend.storeMime(bombMime)
                FetchedMime(CacheTicket(stamp, 1L, prio), sampleSummary(k), emptyList(), mimeId)
            },
            currentStamp = { stamp },
            backendFor = { backend },
        )
        try {
            bombRepo.ensureBody(bombKey, FetchPriority.FOREGROUND)
            fail("Expected AppFailure.Limit when HtmlSanitizer rejects tag bomb")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.Limit, error.failure)
        }
        assertEquals(CacheBodyState.METADATA_ONLY, backend.mails.getValue(bombKey.id).bodyState)
        assertEquals(AttachmentPresence.UNKNOWN, backend.mails.getValue(bombKey.id).attachmentPresence)
        assertNull(backend.manifests[bombKey.id])
        assertTrue("All newly staged objects must be cleaned on sanitize failure", backend.objects.isEmpty())
        assertEquals(0, backend.activePins)

        // Case 2: Existing READY v1 is preserved when a re-parse/commit attempt fails!
        val keepKey = MailKey(identity, "m-keep-v1")
        backend.seedMail(keepKey.id, AttachmentPresence.UNKNOWN)
        val v1Mime = "From: a@example.test\r\nContent-Type: text/html; charset=UTF-8\r\n\r\n<p>Version 1</p>".toByteArray()
        var returnBombOnNextFetch = false
        val repo = DefaultBodyRepository(
            mailRepository = FakeMailRepository { k, prio ->
                val bytes = if (returnBombOnNextFetch) bombMime else v1Mime
                val mimeId = backend.storeMime(bytes)
                FetchedMime(CacheTicket(stamp, 1L, prio), sampleSummary(k), emptyList(), mimeId)
            },
            currentStamp = { stamp },
            backendFor = { backend },
        )
        val v1Handle = repo.ensureBody(keepKey, FetchPriority.FOREGROUND)
        val v1Manifest = backend.manifests.getValue(keepKey.id)
        val v1CommittedSnapshot = backend.committedObjectIds.toSet()
        v1Handle.close()

        // Simulate a manifest reload miss (e.g. headersJson wiped) forcing re-parse with a failing v2,
        // and verify v1's committed objects and READY state survive intact!
        val v1HeadersJson = v1Manifest.headersJson
        backend.manifests[keepKey.id] = v1Manifest.copy(headersJson = "{}")
        returnBombOnNextFetch = true
        try {
            repo.ensureBody(keepKey, FetchPriority.FOREGROUND)
            fail("Expected failure on v2 sanitize")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.Limit, error.failure)
        }
        // Restore headersJson to confirm v1 objects were NEVER deleted and bodyState stayed READY!
        assertEquals(CacheBodyState.READY, backend.mails.getValue(keepKey.id).bodyState)
        assertEquals(v1CommittedSnapshot, backend.committedObjectIds)
        assertEquals(v1CommittedSnapshot, backend.objects.keys)
        backend.manifests[keepKey.id] = v1Manifest.copy(headersJson = v1HeadersJson)
        val v1Html = backend.openObject(ObjectId(v1Manifest.htmlObjectId!!)).use { it.readBytes().toString(StandardCharsets.UTF_8) }
        assertTrue(v1Html.contains("Version 1"))
    }

    @Test
    fun bodyResourceRouterEnforcesStrictOriginSessionTraversalQueryMimeAndClose() {
        val sessionId = BodyResourceRouter.generateSessionId()
        val otherSessionId = BodyResourceRouter.generateSessionId()
        val pngBytes = byteArrayOf(1, 2, 3, 4)
        val extImageUrl = "https://cdn.example/img.png".toHttpUrl()

        val router = BodyResourceRouter(
            sessionId = sessionId,
            openDocument = { ByteArrayInputStream("<html>ok</html>".toByteArray()) },
            cidResources = mapOf(
                "cid/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" to CidResourceProvider("image/png") {
                    ByteArrayInputStream(pngBytes)
                },
                "cid/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" to CidResourceProvider("image/svg+xml") {
                    ByteArrayInputStream("<svg/>".toByteArray())
                },
            ),
            externalImages = mapOf(
                "image/cccccccccccccccccccccccccccccccc" to extImageUrl,
            ),
        )
        val session = BodySession(sessionId, MailKey(identity, "m1"), router)

        // Valid document and safe raster CID succeed with 200 + Cache-Control: no-store + HTTP CSP header.
        val doc = router.resolveUrl(session.documentUrl)
        assertEquals(200, doc.statusCode)
        assertEquals("no-store", doc.headers["Cache-Control"])
        assertEquals(HtmlSanitizer.EXPECTED_CSP, doc.headers["Content-Security-Policy"])
        assertEquals("<html>ok</html>", doc.stream.use { it.readBytes().toString(StandardCharsets.UTF_8) })

        val cid = router.resolveUrl("${session.baseUrl}cid/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        assertEquals(200, cid.statusCode)
        assertEquals("image/png", cid.mimeType)
        assertArrayEquals(pngBytes, cid.stream.use { it.readBytes() })

        // Dangerous SVG CID MIME type is rejected with 403!
        assertEquals(403, router.resolveUrl("${session.baseUrl}cid/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb").statusCode)

        // External image returns 403 by default (Task 04.2), then works when Task 04.3 hook is attached.
        assertEquals(403, router.resolveUrl("${session.baseUrl}image/cccccccccccccccccccccccccccccccc").statusCode)
        router.setExternalImageHandler { sid, imgId, url ->
            assertEquals(sessionId, sid)
            assertEquals("image/cccccccccccccccccccccccccccccccc", imgId)
            assertEquals(extImageUrl, url)
            ResolvedBodyResource("image/webp", null, ByteArrayInputStream(byteArrayOf(9, 8)))
        }
        val hooked = router.resolveUrl("${session.baseUrl}image/cccccccccccccccccccccccccccccccc")
        assertEquals(200, hooked.statusCode)
        assertEquals("image/webp", hooked.mimeType)
        assertArrayEquals(byteArrayOf(9, 8), hooked.stream.use { it.readBytes() })

        // All invalid origins, ports, userinfo, queries, fragments, traversals, wrong sessions -> 403!
        val forbiddenUrls = listOf(
            "http://body.oamail.invalid/$sessionId/index.html",
            "https://body.oamail.invalid:443/$sessionId/index.html",
            "https://body.oamail.invalid:/$sessionId/index.html",
            "https://user@body.oamail.invalid/$sessionId/index.html",
            "https://evil.example/$sessionId/index.html",
            "https://body.oamail.invalid.evil.example/$sessionId/index.html",
            "https://body.oamail.invalid/$otherSessionId/index.html",
            "https://body.oamail.invalid/$sessionId/index.html?x=1",
            "https://body.oamail.invalid/$sessionId/index.html?",
            "https://body.oamail.invalid/$sessionId/index.html#frag",
            "https://body.oamail.invalid/$sessionId/cid/../index.html",
            "https://body.oamail.invalid/$sessionId/%2e%2e/index.html",
            "https://body.oamail.invalid/$sessionId//index.html",
            "https://body.oamail.invalid/$sessionId/cid\\aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "https://body.oamail.invalid/$sessionId/cid/unknown",
            "file:///etc/passwd",
            "content://moe.flinty.oamail/secret",
            "data:text/html,<script>1</script>",
            "about:blank",
        )
        for (bad in forbiddenUrls) {
            val res = router.resolveUrl(bad)
            assertEquals("Expected 403 for $bad", 403, res.statusCode)
            assertEquals(0, res.stream.use { it.readBytes().size })
        }

        // Closing session immediately invalidates ALL previously valid internal URLs!
        session.close()
        assertTrue(session.isClosed)
        assertEquals(403, router.resolveUrl(session.documentUrl).statusCode)
        assertEquals(403, router.resolveUrl("${session.baseUrl}cid/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa").statusCode)
        assertEquals(403, router.resolveUrl("${session.baseUrl}image/cccccccccccccccccccccccccccccccc").statusCode)
    }

    @Test
    fun safeBodyWebViewExternalLinkDecisionAllowsOnlyMainFrameGestureHttpOrHttps() {
        assertTrue(
            SafeBodyWebView.shouldOpenExternalLink(
                isForMainFrame = true,
                hasGesture = true,
                isRedirect = false,
                rawUrl = "https://example.test/page",
                sessionClosed = false,
            ),
        )
        assertTrue(
            SafeBodyWebView.shouldOpenExternalLink(
                isForMainFrame = true,
                hasGesture = true,
                isRedirect = false,
                rawUrl = "http://example.test/page",
                sessionClosed = false,
            ),
        )
        // Must align with HtmlSanitizer's OkHttp HttpUrl parser (e.g., brackets in query).
        assertTrue(
            SafeBodyWebView.shouldOpenExternalLink(
                isForMainFrame = true,
                hasGesture = true,
                isRedirect = false,
                rawUrl = "https://example.test/q?a[]=1",
                sessionClosed = false,
            ),
        )
        // Reject automatic (no gesture), subframe, redirect, closed session, internal host, non-HTTP(S), userinfo.
        assertFalse(SafeBodyWebView.shouldOpenExternalLink(true, false, false, "https://example.test/", false))
        assertFalse(SafeBodyWebView.shouldOpenExternalLink(false, true, false, "https://example.test/", false))
        assertFalse(SafeBodyWebView.shouldOpenExternalLink(true, true, true, "https://example.test/", false))
        assertFalse(SafeBodyWebView.shouldOpenExternalLink(true, true, false, "https://example.test/", true))
        assertFalse(SafeBodyWebView.shouldOpenExternalLink(true, true, false, "https://body.oamail.invalid/x/index.html", false))
        assertFalse(SafeBodyWebView.shouldOpenExternalLink(true, true, false, "javascript:alert(1)", false))
        assertFalse(SafeBodyWebView.shouldOpenExternalLink(true, true, false, "file:///etc/passwd", false))
        assertFalse(SafeBodyWebView.shouldOpenExternalLink(true, true, false, "content://provider/x", false))
        assertFalse(SafeBodyWebView.shouldOpenExternalLink(true, true, false, "intent://evil/#Intent;end", false))
        assertFalse(SafeBodyWebView.shouldOpenExternalLink(true, true, false, "https://user:pass@example.test/", false))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun concurrentPrefetchAndForegroundReachFetchMimeConcurrentlyAndCancelPreservesSharedMime() = runTest {
        val backend = FakeBodyStorageBackend(identity)
        val key = MailKey(identity, "m-concurrent")
        backend.seedMail(key.id, AttachmentPresence.UNKNOWN)

        val sharedMimeId = backend.storeMime("From: a@example.test\r\nSubject: Shared\r\n\r\nShared Body\r\n".toByteArray())
        val prefetchEnteredFetch = CompletableDeferred<Unit>()
        val foregroundEnteredFetch = CompletableDeferred<Unit>()
        val releasePrefetchFetch = CompletableDeferred<Unit>()
        val releaseForegroundFetch = CompletableDeferred<Unit>()

        val mailRepo = FakeMailRepository { k, prio ->
            if (prio == FetchPriority.PREFETCH) {
                prefetchEnteredFetch.complete(Unit)
                releasePrefetchFetch.await()
            } else {
                foregroundEnteredFetch.complete(Unit)
                releaseForegroundFetch.await()
            }
            FetchedMime(
                ticket = CacheTicket(stamp, generation = 1L, priority = prio),
                metadata = sampleSummary(k),
                attachments = emptyList(),
                objectId = sharedMimeId,
            )
        }
        val bodyRepo = DefaultBodyRepository(
            mailRepository = mailRepo,
            currentStamp = { stamp },
            backendFor = { backend },
        )

        val prefetchJob = async { bodyRepo.ensureBody(key, FetchPriority.PREFETCH) }
        runCurrent()
        assertTrue("Prefetch must enter fetchMime", prefetchEnteredFetch.isCompleted)

        // Concurrent FOREGROUND must enter fetchMime immediately without blocking on withKeyLock!
        val foregroundJob = async { bodyRepo.ensureBody(key, FetchPriority.FOREGROUND) }
        runCurrent()
        assertTrue(
            "Foreground must reach fetchMime concurrently while Prefetch is in fetchMime",
            foregroundEnteredFetch.isCompleted,
        )

        // Prefetch finishes fetchMime first and gets cancelled while Foreground is still holding fetchMime;
        // Prefetch cleanup MUST NOT delete the shared uncommitted MIME object!
        releasePrefetchFetch.complete(Unit)
        prefetchJob.cancelAndJoin()
        runCurrent()
        assertTrue("Shared uncommitted MIME must not be deleted while foreground still holds it", sharedMimeId in backend.objects)

        // Foreground now finishes fetchMime, parses, commits READY cleanly!
        releaseForegroundFetch.complete(Unit)
        val handle = foregroundJob.await()
        try {
            assertEquals("Shared Body\r\n", handle.readPlainText())
            assertEquals(CacheBodyState.READY, backend.mails.getValue(key.id).bodyState)
        } finally {
            handle.close()
        }
        assertEquals(0, backend.activePins)
    }

    @Test
    fun postCommitCacheWipeThrowsStaleCacheGenerationAndReleasesPin() = runTest {
        val backend = FakeBodyStorageBackend(identity)
        val key = MailKey(identity, "m-wiped")
        backend.seedMail(key.id, AttachmentPresence.UNKNOWN)

        backend.onAfterCommit = {
            // Simulate concurrent cache clear / withdrawal removing row & manifest right after commit.
            backend.mails.remove(key.id)
            backend.manifests.remove(key.id)
            backend.objects.clear()
            backend.committedObjectIds.clear()
        }

        val mailRepo = FakeMailRepository { k, prio ->
            val mimeId = backend.storeMime("From: a@example.test\r\nSubject: Wiped\r\n\r\nBody\r\n".toByteArray())
            FetchedMime(CacheTicket(stamp, 1L, prio), sampleSummary(k), emptyList(), mimeId)
        }
        val bodyRepo = DefaultBodyRepository(
            mailRepository = mailRepo,
            currentStamp = { stamp },
            backendFor = { backend },
        )

        try {
            bodyRepo.ensureBody(key, FetchPriority.FOREGROUND)
            fail("Expected StaleCacheGenerationException when cache is wiped right after commit")
        } catch (_: StaleCacheGenerationException) {
            // expected
        }
        assertEquals("CachePin must be released on post-commit wipe failure", 0, backend.activePins)
    }

    @Test
    fun readyMailWithOver64KibSearchTextSurvivesMetadataRefreshWithoutTruncation() {
        val key = MailKey(identity, "m-long-ready")
        val longBody = "中文大正文 " + "token ".repeat(14_000) + "FINAL_TAIL_TOKEN"
        assertTrue(longBody.toByteArray(StandardCharsets.UTF_8).size > 80 * KIB)

        val initialSearchText = CacheCommitter.combineHeaderAndBodySearchText("Old Subject\nsender@example.test", longBody)
        val existingReady = MailEntity(
            id = key.id,
            sourceId = "s1",
            sentAtMillis = 1_700_000_000_000L,
            archivedAtMillis = 1_700_000_001_000L,
            subject = "Old Subject",
            senderAddress = "sender@example.test",
            senderName = "Sender",
            recipientsJson = "[\"reader@example.test\"]",
            attachmentPresence = AttachmentPresence.YES,
            sizeBytes = 100_000L,
            storagePath = "2026/m-long-ready.eml",
            completeness = MetadataCompleteness.DETAIL.name,
            bodyState = CacheBodyState.READY,
            searchText = initialSearchText,
            searchFolded = initialSearchText.lowercase(Locale.ROOT),
            lastAccessMillis = 1_700_000_002_000L,
            openedByUser = true,
            prefetchedAtMillis = null,
        )

        val refreshedSummary = sampleSummary(key).copy(
            subject = "Updated Subject",
            attachments = AttachmentPresence.UNKNOWN,
            completeness = MetadataCompleteness.LIST,
        )
        val bodyPortion = existingReady.searchText.substringAfter("\u001E")
        val updatedEntity = refreshedSummary.toMailEntity(
            existing = existingReady,
            preservedBodyText = bodyPortion,
            nowMillis = 1_700_000_009_000L,
        )

        BudgetedDatabaseWriter.validateReadyMailEntityBounds(updatedEntity)
        assertEquals(CacheBodyState.READY, updatedEntity.bodyState)
        assertEquals(AttachmentPresence.YES, updatedEntity.attachmentPresence)
        assertTrue(updatedEntity.searchText.contains("Updated Subject"))
        assertTrue(updatedEntity.searchText.contains("FINAL_TAIL_TOKEN"))
        assertTrue(updatedEntity.searchFolded.contains("final_tail_token"))
        assertTrue(updatedEntity.searchText.length > 80_000)
        assertTrue(updatedEntity.searchFolded.length > 80_000)
    }

    @Test
    fun corruptReadyObjectTriggersReadTimeQuarantineBeforeRefetch() = runTest {
        val backend = FakeBodyStorageBackend(identity)
        val key = MailKey(identity, "m-corrupt-html")
        backend.seedMail(key.id, AttachmentPresence.UNKNOWN)

        val events = mutableListOf<String>()
        backend.onQuarantine = { _, mailId -> events += "quarantine:$mailId" }

        val rawMime = (
            "From: a@example.test\r\n" +
                "Subject: Corrupt HTML\r\n" +
                "Content-Type: text/html; charset=UTF-8\r\n\r\n" +
                "<p>Fresh body</p>"
            ).toByteArray(StandardCharsets.UTF_8)

        val mailRepo = FakeMailRepository { k, prio ->
            events += "fetch:${k.id}"
            val mimeId = backend.storeMime(rawMime)
            FetchedMime(CacheTicket(stamp, 1L, prio), sampleSummary(k), emptyList(), mimeId)
        }
        val bodyRepo = DefaultBodyRepository(
            mailRepository = mailRepo,
            currentStamp = { stamp },
            backendFor = { backend },
        )

        // Seed a valid READY snapshot first.
        bodyRepo.ensureBody(key, FetchPriority.FOREGROUND).use { initial ->
            assertTrue(initial.hasHtml)
        }
        val seededManifest = backend.manifests.getValue(key.id)
        val corruptHtmlId = ObjectId(seededManifest.htmlObjectId!!)

        // Simulate a corrupted READY HTML object whose verifyObject() now returns false.
        events.clear()
        backend.corruptObjectIds += corruptHtmlId

        val refetched = bodyRepo.ensureBody(key, FetchPriority.FOREGROUND)
        try {
            assertEquals(listOf(stamp to key.id), backend.quarantinedMails)
            assertEquals(listOf("quarantine:${key.id}", "fetch:${key.id}"), events)
            assertEquals(2, mailRepo.fetchCalls)
            assertEquals(CacheBodyState.READY, backend.mails.getValue(key.id).bodyState)
            assertFalse(
                "Old corrupt HTML object must have been quarantined and replaced",
                backend.manifests.getValue(key.id).htmlObjectId == corruptHtmlId.value,
            )
            assertTrue(refetched.hasHtml)
        } finally {
            refetched.close()
        }
        assertEquals(0, backend.activePins)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun staleCorruptDetectionDoesNotQuarantineConcurrentlyCommittedValidBody() = runTest {
        val backend = FakeBodyStorageBackend(identity)
        val key = MailKey(identity, "m-race-corrupt")
        backend.seedMail(key.id, AttachmentPresence.UNKNOWN)

        var fetchIndex = 0
        val mailRepo = FakeMailRepository { k, prio ->
            fetchIndex++
            val html = if (fetchIndex == 1) "<p>Stale V1</p>" else "<p>Fresh Valid V2</p>"
            val rawMime = (
                "From: a@example.test\r\n" +
                    "Subject: Race Test #$fetchIndex\r\n" +
                    "Content-Type: text/html; charset=UTF-8\r\n\r\n" +
                    html
                ).toByteArray(StandardCharsets.UTF_8)
            val mimeId = backend.storeMime(rawMime)
            FetchedMime(CacheTicket(stamp, 1L, prio), sampleSummary(k), emptyList(), mimeId)
        }
        val bodyRepo = DefaultBodyRepository(
            mailRepository = mailRepo,
            currentStamp = { stamp },
            backendFor = { backend },
        )

        // Seed V1 READY, then corrupt V1's HTML object.
        bodyRepo.ensureBody(key, FetchPriority.FOREGROUND).close()
        val v1HtmlId = ObjectId(backend.manifests.getValue(key.id).htmlObjectId!!)
        backend.corruptObjectIds += v1HtmlId

        // Pause Coroutine A right when its unlocked fast path detects V1 corruption, while Coroutine B
        // concurrently quarantines V1, refetches, and commits fresh valid V2 (holding an active BodyHandle).
        val callerAPausedOnCorruptV1 = CompletableDeferred<Unit>()
        val releaseCallerA = CompletableDeferred<Unit>()
        var pausedOnce = false
        backend.onVerifyObject = { objId, _ ->
            if (objId == v1HtmlId && !pausedOnce) {
                pausedOnce = true
                callerAPausedOnCorruptV1.complete(Unit)
                releaseCallerA.await()
            }
        }

        val jobA = async { bodyRepo.ensureBody(key, FetchPriority.FOREGROUND) }
        runCurrent()
        assertTrue("Coroutine A should pause on unlocked V1 HTML check", callerAPausedOnCorruptV1.isCompleted)

        // Coroutine B runs end-to-end: quarantines V1, refetches & commits V2, and keeps V2's handle open.
        val handleB = bodyRepo.ensureBody(key, FetchPriority.FOREGROUND)
        try {
            assertEquals(1, backend.quarantinedMails.size)
            assertEquals(2, mailRepo.fetchCalls)
            val v2Manifest = backend.manifests.getValue(key.id)
            assertFalse(v2Manifest.htmlObjectId == v1HtmlId.value)

            // Resume Coroutine A with its stale V1 verifyObject==false result:
            // under withKeyLock it must re-check, observe valid V2, and reuse V2 without quarantining it!
            releaseCallerA.complete(Unit)
            val handleA = jobA.await()
            try {
                assertEquals("Stale corruption check must not quarantine V2", 1, backend.quarantinedMails.size)
                assertEquals("Coroutine A must reuse V2 without an extra refetch", 2, mailRepo.fetchCalls)
                assertEquals(handleB.manifestId, handleA.manifestId)
                assertEquals(CacheBodyState.READY, backend.mails.getValue(key.id).bodyState)
                assertEquals(v2Manifest, backend.manifests[key.id])

                // Verify V2's HTML object is still intact and readable through Coroutine B's open session!
                val sessionB = handleB.openBodySession()
                try {
                    val docResp = sessionB.resources.resolveUrl(sessionB.documentUrl)
                    assertEquals(200, docResp.statusCode)
                    val rendered = docResp.stream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
                    assertTrue("V2 HTML must survive intact", rendered.contains("Fresh Valid V2"))
                } finally {
                    sessionB.close()
                }
            } finally {
                handleA.close()
            }
        } finally {
            handleB.close()
        }
        assertEquals(0, backend.activePins)
    }
}
