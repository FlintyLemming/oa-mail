package moe.flinty.oamail.reader

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.charset.Charset
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.test.runTest
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.CacheTicket
import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.RemoteAttachment
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MimeParserTest {
    private val identity = IdentityKey("https://archive.example/api/v1/", "reader-user")
    private val ticket = CacheTicket(SessionStamp(identity, 1L), generation = 1L, priority = FetchPriority.FOREGROUND)

    private class FakeObjectSink {
        private var counter = 0
        val objects = LinkedHashMap<ObjectId, Pair<CacheObjectKind, ByteArray>>()
        val deletedIds = mutableListOf<ObjectId>()

        fun write(kind: CacheObjectKind, source: InputStream): ObjectId {
            val id = ObjectId(String.format("%032x", ++counter))
            val bytes = source.readBytes()
            objects[id] = kind to bytes
            return id
        }

        fun delete(id: ObjectId) {
            deletedIds += id
            objects.remove(id)
        }

        fun readUtf8(id: ObjectId): String = objects.getValue(id).second.toString(Charsets.UTF_8)
        fun readBytes(id: ObjectId): ByteArray = objects.getValue(id).second
        fun kindOf(id: ObjectId): CacheObjectKind = objects.getValue(id).first
    }

    private fun parserFor(
        sink: FakeObjectSink,
        budgetsFactory: () -> MimeBudgets = { MimeBudgets() },
    ): MimeParser = MimeParser(
        budgetsFactory = budgetsFactory,
        writeObject = { _, kind, stream -> sink.write(kind, stream) },
        deleteObject = { id -> sink.delete(id) },
    )

    private fun openFixture(name: String): InputStream =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("mime/$name")) {
            "Missing fixture mime/$name"
        }

    @Test
    fun decodedOutputIsBoundedIndependentlyFromMimeInput() {
        val budget = MimeBudgets(maxDecodedBytes = 8, maxParts = 2, maxDepth = 1)
        budget.consumeDecoded(8)
        assertThrows(MimeLimitException::class.java) { budget.consumeDecoded(1) }
        budget.enterPart(depth = 1)
        budget.enterPart(depth = 1)
        assertThrows(MimeLimitException::class.java) { budget.enterPart(depth = 1) }
    }

    @Test
    fun plainFixtureDecodesSubjectBodyAndStrictMimeHeaders() = runTest {
        val sink = FakeObjectSink()
        val parsed = openFixture("plain.eml").use { input ->
            parserFor(sink).parse(input, ticket, emptyList())
        }

        assertEquals("测试", parsed.headers.subject)
        assertEquals(listOf(Mailbox("sender@example.test", "Sender")), parsed.headers.from)
        assertEquals(listOf(Mailbox("one@example.test", null)), parsed.headers.to)
        assertEquals(listOf(Mailbox("two@example.test", null)), parsed.headers.cc)
        assertEquals(listOf(Mailbox("hidden@example.test", null)), parsed.headers.bcc)
        assertNull(parsed.html)
        val textId = parsed.text
        assertNotNull(textId)
        assertEquals(CacheObjectKind.TEXT, sink.kindOf(textId!!))
        assertEquals("中文正文", sink.readUtf8(textId))
        assertEquals("中文正文", parsed.plainSearchText)
        assertTrue(parsed.cid.isEmpty())
        assertTrue(parsed.attachments.isEmpty())
    }

    @Test
    fun htmlCidFixtureExtractsNormalizedCidWithoutDuplicatingAsAttachment() = runTest {
        val sink = FakeObjectSink()
        val parsed = openFixture("html-cid.eml").use { input ->
            parserFor(sink).parse(input, ticket, emptyList())
        }

        assertEquals("Inline CID Image", parsed.headers.subject)
        assertEquals(Instant.parse("2026-12-08T10:15:30Z"), parsed.headers.sentAt)
        assertNotNull(parsed.html)
        assertNull(parsed.text)
        assertTrue(sink.readUtf8(parsed.html!!).contains("cid:logo@example.test"))
        assertTrue(parsed.plainSearchText.contains("Logo below:"))

        val cidId = parsed.cid["logo@example.test"]
        assertNotNull("Expected normalized CID key without angle brackets", cidId)
        assertEquals(CacheObjectKind.CID, sink.kindOf(cidId!!))
        assertEquals("image/png", parsed.cidMimeTypes["logo@example.test"])
        assertTrue(sink.readBytes(cidId).size > 20)
        assertTrue("Inline CID must not be duplicated as downloadable attachment", parsed.attachments.isEmpty())
    }

    @Test
    fun multipartAlternativePrefersHtmlAndKeepsPlainTextForSearch() = runTest {
        val sink = FakeObjectSink()
        val parsed = openFixture("multipart-alternative.eml").use { input ->
            parserFor(sink).parse(input, ticket, emptyList())
        }

        assertEquals("多格式来信", parsed.headers.subject)
        assertEquals(listOf(Mailbox("team@example.test", null)), parsed.headers.cc)
        assertNotNull(parsed.html)
        assertNotNull(parsed.text)
        assertTrue(sink.readUtf8(parsed.html!!).contains("Preferred display body."))
        assertTrue(parsed.plainSearchText.contains("中文关键字"))

        // Blank HTML alternative degrades to plain text (html == null).
        val blankHtmlMime = (
            "From: a@example.test\r\n" +
                "To: b@example.test\r\n" +
                "MIME-Version: 1.0\r\n" +
                "Content-Type: multipart/alternative; boundary=\"b1\"\r\n\r\n" +
                "--b1\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\nFallback plain body\r\n" +
                "--b1\r\nContent-Type: text/html; charset=UTF-8\r\n\r\n   \r\n\t \r\n" +
                "--b1--\r\n"
            ).toByteArray(Charsets.UTF_8)
        val blankSink = FakeObjectSink()
        val fallbackParsed = parserFor(blankSink).parse(ByteArrayInputStream(blankHtmlMime), ticket, emptyList())
        assertNull("Unusable blank HTML must not be selected", fallbackParsed.html)
        assertNotNull(fallbackParsed.text)
        assertEquals("Fallback plain body", fallbackParsed.plainSearchText.trim())
    }

    @Test
    fun attachmentsCoverNormalSplitPreserveOriginalFailedStripAndAmbiguousDuplicates() = runTest {
        // 1. Normal split + CID (split-attachment.eml + server remote references).
        val splitSink = FakeObjectSink()
        val remoteA = RemoteAttachment(
            id = "rem-1",
            filename = "invoice.pdf",
            mimeType = "application/pdf",
            sizeBytes = 4096L,
            storagePath = "storage/invoice.pdf",
        )
        val splitParsed = openFixture("split-attachment.eml").use { input ->
            parserFor(splitSink).parse(input, ticket, listOf(remoteA))
        }
        assertEquals(setOf("badge@example.test"), splitParsed.cid.keys)
        assertEquals(listOf(AttachmentRef.Remote(remoteA)), splitParsed.attachments)

        // 2. Preserve original (retained-attachment.eml + empty remote array).
        val retainedSink = FakeObjectSink()
        val retainedParsed = openFixture("retained-attachment.eml").use { input ->
            parserFor(retainedSink).parse(input, ticket, emptyList())
        }
        assertEquals(2, retainedParsed.attachments.size)
        val embPdf = retainedParsed.attachments[0] as AttachmentRef.Embedded
        val embCsv = retainedParsed.attachments[1] as AttachmentRef.Embedded
        assertEquals("report.pdf", embPdf.filename)
        assertEquals("application/pdf", embPdf.mimeType)
        assertEquals(18L, embPdf.sizeBytes)
        assertEquals("%PDF-1.4\n%FAKE-PDF", retainedSink.readUtf8(embPdf.objectId))
        assertEquals("extra.csv", embCsv.filename)
        assertEquals("text/csv", embCsv.mimeType)
        assertEquals(10L, embCsv.sizeBytes)
        assertFalse(embPdf.partId == embCsv.partId)

        // 3. Failed-strip original MIME + remote attachments: candidate grouping via Alternatives + unmatched kept.
        val failedStripSink = FakeObjectSink()
        val remoteMatchingPdf = RemoteAttachment(
            id = "rem-pdf",
            filename = "REPORT.PDF", // case/normalization match
            mimeType = "application/pdf",
            sizeBytes = 18L,
            storagePath = "storage/report.pdf",
        )
        val remoteUnmatched = RemoteAttachment(
            id = "rem-other",
            filename = "notes.txt",
            mimeType = "text/plain",
            sizeBytes = 50L,
            storagePath = "storage/notes.txt",
        )
        val failedStripParsed = openFixture("retained-attachment.eml").use { input ->
            parserFor(failedStripSink).parse(input, ticket, listOf(remoteMatchingPdf, remoteUnmatched))
        }
        assertEquals(3, failedStripParsed.attachments.size)
        val group = failedStripParsed.attachments[0] as AttachmentRef.Alternatives
        assertEquals("REPORT.PDF", group.label)
        assertEquals(2, group.entries.size)
        assertTrue(group.entries[0] is AttachmentRef.Remote)
        assertTrue(group.entries[1] is AttachmentRef.Embedded)
        assertEquals(AttachmentRef.Remote(remoteUnmatched), failedStripParsed.attachments[1])
        val unmatchedCsv = failedStripParsed.attachments[2] as AttachmentRef.Embedded
        assertEquals("extra.csv", unmatchedCsv.filename)

        // 4. Ambiguous duplicates (2 remotes + 2 embedded with identical name/type/size) keep ALL entries.
        val dupMime = (
            "From: a@example.test\r\n" +
                "To: b@example.test\r\n" +
                "MIME-Version: 1.0\r\n" +
                "Content-Type: multipart/mixed; boundary=\"dup\"\r\n\r\n" +
                "--dup\r\nContent-Type: text/plain\r\n\r\nBody\r\n" +
                "--dup\r\nContent-Type: application/pdf\r\nContent-Disposition: attachment; filename=\"same.pdf\"\r\n\r\nAAAA\r\n" +
                "--dup\r\nContent-Type: application/pdf\r\nContent-Disposition: attachment; filename=\"same.pdf\"\r\n\r\nBBBB\r\n" +
                "--dup--\r\n"
            ).toByteArray(Charsets.UTF_8)
        val r1 = RemoteAttachment("r1", "same.pdf", "application/pdf", 4L, "storage/r1")
        val r2 = RemoteAttachment("r2", "same.pdf", "application/pdf", 4L, "storage/r2")
        val dupSink = FakeObjectSink()
        val dupParsed = parserFor(dupSink).parse(ByteArrayInputStream(dupMime), ticket, listOf(r1, r2))
        assertEquals(1, dupParsed.attachments.size)
        val dupGroup = dupParsed.attachments.single() as AttachmentRef.Alternatives
        assertEquals(4, dupGroup.entries.size)
        assertEquals(2, dupGroup.entries.count { it is AttachmentRef.Remote })
        assertEquals(2, dupGroup.entries.count { it is AttachmentRef.Embedded })

        // Non-recursive invariant on Alternatives.
        assertThrows(IllegalArgumentException::class.java) {
            AttachmentRef.Alternatives("nested", listOf(dupGroup))
        }
    }

    @Test
    fun charsetsSupportGbkIso88591MissingCharsetAndRejectUnknownOrPostDecodeOverflow() = runTest {
        // GBK
        val gbkText = "中文GBK测试"
        val gbkBase64 = Base64.getEncoder().encodeToString(gbkText.toByteArray(Charset.forName("GBK")))
        val gbkMime = (
            "From: a@example.test\r\n" +
                "MIME-Version: 1.0\r\n" +
                "Content-Type: text/plain; charset=GBK\r\n" +
                "Content-Transfer-Encoding: base64\r\n\r\n$gbkBase64\r\n"
            ).toByteArray(Charsets.US_ASCII)
        val gbkSink = FakeObjectSink()
        val gbkParsed = parserFor(gbkSink).parse(ByteArrayInputStream(gbkMime), ticket, emptyList())
        assertEquals(gbkText, gbkParsed.plainSearchText)

        // ISO-8859-1 + quoted-printable
        val latinMime = (
            "From: a@example.test\r\n" +
                "MIME-Version: 1.0\r\n" +
                "Content-Type: text/plain; charset=ISO-8859-1\r\n" +
                "Content-Transfer-Encoding: quoted-printable\r\n\r\nCaf=E9 =A9\r\n"
            ).toByteArray(Charsets.US_ASCII)
        val latinSink = FakeObjectSink()
        val latinParsed = parserFor(latinSink).parse(ByteArrayInputStream(latinMime), ticket, emptyList())
        assertEquals("Café ©", latinParsed.plainSearchText.trim())

        // Missing charset degrades safely for raw ISO-8859-1 AND raw UTF-8.
        val missingLatinBytes = "From: a@example.test\r\nContent-Type: text/plain\r\n\r\nCaf".toByteArray(Charsets.US_ASCII) +
            byteArrayOf(0xE9.toByte())
        val missingLatinParsed = parserFor(FakeObjectSink()).parse(ByteArrayInputStream(missingLatinBytes), ticket, emptyList())
        assertEquals("Café", missingLatinParsed.plainSearchText)

        val missingUtf8Bytes = "From: a@example.test\r\nContent-Type: text/plain\r\n\r\n中文无声明".toByteArray(Charsets.UTF_8)
        val missingUtf8Parsed = parserFor(FakeObjectSink()).parse(ByteArrayInputStream(missingUtf8Bytes), ticket, emptyList())
        assertEquals("中文无声明", missingUtf8Parsed.plainSearchText)

        // Unknown charset throws clear typed error without echoing payload and cleans staged objects.
        val unknownCharsetMime = (
            "From: a@example.test\r\n" +
                "MIME-Version: 1.0\r\n" +
                "Content-Type: multipart/mixed; boundary=\"u1\"\r\n\r\n" +
                "--u1\r\nContent-Type: application/octet-stream\r\nContent-Disposition: attachment; filename=\"a.bin\"\r\n\r\n1234\r\n" +
                "--u1\r\nContent-Type: text/plain; charset=\"x-secret-unknown-999\"\r\n\r\nSECRET_BODY_PAYLOAD\r\n" +
                "--u1--\r\n"
            ).toByteArray(Charsets.US_ASCII)
        val unknownSink = FakeObjectSink()
        try {
            parserFor(unknownSink).parse(ByteArrayInputStream(unknownCharsetMime), ticket, emptyList())
            fail("Expected UnsupportedMimeCharsetException")
        } catch (error: UnsupportedMimeCharsetException) {
            assertFalse(error.message.orEmpty().contains("SECRET_BODY_PAYLOAD"))
            assertFalse(error.message.orEmpty().contains("x-secret-unknown-999"))
        }
        assertTrue("Staged objects must be cleaned on charset error", unknownSink.objects.isEmpty())

        // Post-charset decoding expansion bound: 60 bytes of ISO-8859-1 0xE9 expand to 120 UTF-8 bytes (> 100 limit).
        val expandedRaw = ByteArray(60) { 0xE9.toByte() }
        val expandedBase64 = Base64.getEncoder().encodeToString(expandedRaw)
        val expandedMime = (
            "From: a@example.test\r\n" +
                "MIME-Version: 1.0\r\n" +
                "Content-Type: text/plain; charset=ISO-8859-1\r\n" +
                "Content-Transfer-Encoding: base64\r\n\r\n$expandedBase64\r\n"
            ).toByteArray(Charsets.US_ASCII)
        val expSink = FakeObjectSink()
        try {
            parserFor(
                expSink,
                budgetsFactory = { MimeBudgets(maxDecodedBytes = 100L, maxBodyTextBytes = 100L) },
            ).parse(ByteArrayInputStream(expandedMime), ticket, emptyList())
            fail("Expected MimeLimitException on post-charset UTF-8 expansion")
        } catch (_: MimeLimitException) {
            // expected
        }
        assertTrue(expSink.objects.isEmpty())
    }

    @Test
    fun damagedOrMissingBoundaryFailsCleanlyAndCleansStagedObjects() = runTest {
        val damagedMime = (
            "From: a@example.test\r\n" +
                "MIME-Version: 1.0\r\n" +
                "Content-Type: multipart/mixed; boundary=\"broken\"\r\n\r\n" +
                "--broken\r\nContent-Type: text/plain\r\n\r\nTruncated part without closing boundary"
            ).toByteArray(Charsets.UTF_8)
        val damagedSink = FakeObjectSink()
        try {
            parserFor(damagedSink).parse(ByteArrayInputStream(damagedMime), ticket, emptyList())
            fail("Expected corrupt content on damaged boundary")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.CorruptContent, error.failure)
        }
        assertTrue(damagedSink.objects.isEmpty())

        val missingBoundaryMime = (
            "From: a@example.test\r\n" +
                "MIME-Version: 1.0\r\n" +
                "Content-Type: multipart/mixed\r\n\r\nNo boundary at all\r\n"
            ).toByteArray(Charsets.UTF_8)
        try {
            parserFor(FakeObjectSink()).parse(ByteArrayInputStream(missingBoundaryMime), ticket, emptyList())
            fail("Expected corrupt content on missing boundary parameter")
        } catch (error: AppFailureException) {
            assertEquals(AppFailure.CorruptContent, error.failure)
        }
    }

    @Test
    fun excessiveNestingFailsWithMimeLimitException() = runTest {
        val sb = StringBuilder("From: a@example.test\r\nMIME-Version: 1.0\r\n")
        val depth = 17
        for (i in 1..depth) {
            sb.append("Content-Type: multipart/mixed; boundary=\"b_${i}_end\"\r\n\r\n--b_${i}_end\r\n")
        }
        sb.append("Content-Type: text/plain\r\n\r\nToo deep\r\n")
        for (i in depth downTo 1) {
            sb.append("--b_${i}_end--\r\n")
        }
        val deepSink = FakeObjectSink()
        try {
            parserFor(deepSink).parse(ByteArrayInputStream(sb.toString().toByteArray(Charsets.US_ASCII)), ticket, emptyList())
            fail("Expected MimeLimitException on depth > 16")
        } catch (_: MimeLimitException) {
            // expected
        }
        assertTrue(deepSink.objects.isEmpty())
    }

    @Test
    fun singleHeaderOver16KibFailsWithMimeLimitException() = runTest {
        val hugeSingleHeader = ("From: a@example.test\r\nX-Big: " + "A".repeat((17 * KIB).toInt()) + "\r\n\r\nhi\r\n")
            .toByteArray(Charsets.US_ASCII)
        try {
            parserFor(FakeObjectSink()).parse(ByteArrayInputStream(hugeSingleHeader), ticket, emptyList())
            fail("Expected MimeLimitException on single header > 16 KiB")
        } catch (_: MimeLimitException) {
            // expected
        }
    }

    @Test
    fun totalHeadersOver256KibFailsWithMimeLimitException() = runTest {
        val manyHeaders = buildString {
            append("From: a@example.test\r\n")
            val lineVal = "B".repeat(4000)
            repeat(70) { i -> append("X-H-$i: $lineVal\r\n") } // ~280 KiB > 256 KiB
            append("\r\nhi\r\n")
        }.toByteArray(Charsets.US_ASCII)
        try {
            parserFor(FakeObjectSink()).parse(ByteArrayInputStream(manyHeaders), ticket, emptyList())
            fail("Expected MimeLimitException on total headers > 256 KiB")
        } catch (_: MimeLimitException) {
            // expected
        }
    }

    @Test
    fun multipleFromAndEmbeddedRfc822PreserveOuterHeadersAndBody() = runTest {
        val multiFromAndRfc822 = (
            "From: \"Alice\" <alice@example.test>, \"Bob\" <bob@example.test>\r\n" +
                "To: reader@example.test\r\n" +
                "Subject: Outer Subject\r\n" +
                "MIME-Version: 1.0\r\n" +
                "Content-Type: multipart/mixed; boundary=\"outer\"\r\n\r\n" +
                "--outer\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\nOuter body text\r\n" +
                "--outer\r\nContent-Type: message/rfc822; name=\"forwarded.eml\"\r\n" +
                "Content-Disposition: attachment; filename=\"forwarded.eml\"\r\n\r\n" +
                "From: spoofed@evil.test\r\nSubject: Inner Spoofed Subject\r\n\r\nInner secret body\r\n" +
                "--outer--\r\n"
            ).toByteArray(Charsets.UTF_8)
        val rfcSink = FakeObjectSink()
        val rfcParsed = parserFor(rfcSink).parse(ByteArrayInputStream(multiFromAndRfc822), ticket, emptyList())
        assertEquals(
            listOf(Mailbox("alice@example.test", "Alice"), Mailbox("bob@example.test", "Bob")),
            rfcParsed.headers.from,
        )
        assertEquals("Outer Subject", rfcParsed.headers.subject)
        assertEquals("Outer body text", rfcParsed.plainSearchText.trim())
        assertEquals(1, rfcParsed.attachments.size)
        val rfcEmb = rfcParsed.attachments.single() as AttachmentRef.Embedded
        assertEquals("forwarded.eml", rfcEmb.filename)
        assertEquals("message/rfc822", rfcEmb.mimeType)
        assertTrue(rfcSink.readUtf8(rfcEmb.objectId).contains("Inner Spoofed Subject"))
    }

    @Test
    fun oversizedBase64ValidEmptyBodyAndConflictingOrMissingCid() = runTest {
        val bigRaw = ByteArray(2048) { 0x41 }
        val bigBase64 = Base64.getEncoder().encodeToString(bigRaw)
        val oversizedMime = (
            "From: a@example.test\r\nMIME-Version: 1.0\r\n" +
                "Content-Type: multipart/mixed; boundary=\"big\"\r\n\r\n" +
                "--big\r\nContent-Type: text/plain\r\n\r\nSmall text\r\n" +
                "--big\r\nContent-Type: application/octet-stream\r\n" +
                "Content-Disposition: attachment; filename=\"big.bin\"\r\n" +
                "Content-Transfer-Encoding: base64\r\n\r\n$bigBase64\r\n" +
                "--big--\r\n"
            ).toByteArray(Charsets.US_ASCII)
        val bigSink = FakeObjectSink()
        try {
            parserFor(bigSink, budgetsFactory = { MimeBudgets(maxDecodedBytes = 1024L) })
                .parse(ByteArrayInputStream(oversizedMime), ticket, emptyList())
            fail("Expected MimeLimitException on oversized base64")
        } catch (_: MimeLimitException) {
            // expected
        }
        assertTrue("Earlier staged text object must also be cleaned up", bigSink.objects.isEmpty())

        val emptyBodyMime = "From: a@example.test\r\nTo: b@example.test\r\nSubject: Empty\r\n\r\n".toByteArray(Charsets.US_ASCII)
        val emptyParsed = parserFor(FakeObjectSink()).parse(ByteArrayInputStream(emptyBodyMime), ticket, emptyList())
        assertEquals("Empty", emptyParsed.headers.subject)
        assertNull(emptyParsed.html)
        assertNull(emptyParsed.text)
        assertEquals("", emptyParsed.plainSearchText)
        assertTrue(emptyParsed.attachments.isEmpty())

        val conflictingCidMime = (
            "From: a@example.test\r\nMIME-Version: 1.0\r\n" +
                "Content-Type: multipart/related; boundary=\"cidb\"\r\n\r\n" +
                "--cidb\r\nContent-Type: text/html\r\n\r\n<img src=\"cid:dup@test\"><img src=\"cid:ok@test\"><img src=\"cid:missing@test\">\r\n" +
                "--cidb\r\nContent-Type: image/png\r\nContent-ID: <dup@test>\r\nContent-Disposition: inline\r\n\r\nBYTES-ONE\r\n" +
                "--cidb\r\nContent-Type: image/png\r\nContent-ID: <dup@test>\r\nContent-Disposition: inline\r\n\r\nBYTES-TWO\r\n" +
                "--cidb\r\nContent-Type: image/png\r\nContent-ID: <ok@test>\r\nContent-Disposition: inline\r\n\r\nSAME-PNG\r\n" +
                "--cidb\r\nContent-Type: image/png\r\nContent-ID: <ok@test>\r\nContent-Disposition: inline\r\n\r\nSAME-PNG\r\n" +
                "--cidb--\r\n"
            ).toByteArray(Charsets.US_ASCII)
        val cidSink = FakeObjectSink()
        val cidParsed = parserFor(cidSink).parse(ByteArrayInputStream(conflictingCidMime), ticket, emptyList())
        assertFalse("Conflicting duplicate CID must be invalidated", "dup@test" in cidParsed.cid)
        assertFalse("Missing CID must not be fabricated", "missing@test" in cidParsed.cid)
        assertTrue("Identical duplicate CID remains valid", "ok@test" in cidParsed.cid)
        assertArrayEquals("SAME-PNG".toByteArray(), cidSink.readBytes(cidParsed.cid.getValue("ok@test")))
        assertEquals(2, cidSink.objects.size)
    }

    @Test
    fun multipartDigestImplicitRfc822DoesNotOverwriteOuterBody() = runTest {
        val digestMime = (
            "From: digest@example.test\r\n" +
                "To: reader@example.test\r\n" +
                "Subject: Outer Digest\r\n" +
                "MIME-Version: 1.0\r\n" +
                "Content-Type: multipart/mixed; boundary=\"outer-mix\"\r\n\r\n" +
                "--outer-mix\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\nOuter summary\r\n" +
                "--outer-mix\r\nContent-Type: multipart/digest; boundary=\"dig-1\"\r\n\r\n" +
                "--dig-1\r\n\r\n" +
                "From: inner-spoof@evil.test\r\n" +
                "Subject: Inner Hijack\r\n" +
                "Content-Type: text/html; charset=UTF-8\r\n\r\n" +
                "<p>Inner HTML must not become outer body</p>\r\n" +
                "--dig-1--\r\n" +
                "--outer-mix--\r\n"
            ).toByteArray(Charsets.UTF_8)

        val sink = FakeObjectSink()
        val parsed = parserFor(sink).parse(ByteArrayInputStream(digestMime), ticket, emptyList())
        assertEquals(listOf(Mailbox("digest@example.test", null)), parsed.headers.from)
        assertEquals("Outer Digest", parsed.headers.subject)
        assertNull("Implicit message/rfc822 in multipart/digest must not overwrite outer HTML", parsed.html)
        assertEquals("Outer summary", parsed.plainSearchText.trim())
        assertEquals(1, parsed.attachments.size)
        val emb = parsed.attachments.single() as AttachmentRef.Embedded
        assertEquals("message/rfc822", emb.mimeType)
        assertTrue(sink.readUtf8(emb.objectId).contains("Inner Hijack"))
    }

    @Test
    fun quotedSemicolonsInContentTypeParametersParseCorrectly() = runTest {
        val quotedParamsMime = (
            "From: a@example.test\r\n" +
                "To: b@example.test\r\n" +
                "MIME-Version: 1.0\r\n" +
                "Content-Type: multipart/mixed; boundary=\"a;b\"\r\n\r\n" +
                "--a;b\r\n" +
                "Content-Type: text/plain; name=\"x;charset=bad\"; charset=\"UTF-8\"\r\n\r\n" +
                "Quoted semicolon body 中文\r\n" +
                "--a;b\r\n" +
                "Content-Type: text/plain; charset=\"UTF-8\"; name=\"a;b.txt\"\r\n" +
                "Content-Disposition: attachment; filename=\"a;b.txt\"\r\n\r\n" +
                "att-data\r\n" +
                "--a;b--\r\n"
            ).toByteArray(Charsets.UTF_8)

        val sink = FakeObjectSink()
        val parsed = parserFor(sink).parse(ByteArrayInputStream(quotedParamsMime), ticket, emptyList())
        // First part has name="x;charset=bad", so it is a named text attachment (not hijacking body)
        // AND its charset must parse as UTF-8, NOT "bad"!
        assertEquals(2, parsed.attachments.size)
        val firstAtt = parsed.attachments[0] as AttachmentRef.Embedded
        assertEquals("x;charset=bad", firstAtt.filename)
        val secondAtt = parsed.attachments[1] as AttachmentRef.Embedded
        assertEquals("a;b.txt", secondAtt.filename)

        // Also test unnamed text/plain with a quoted parameter containing ";charset=bad" BEFORE real charset="UTF-8".
        val quotedBodyMime = (
            "From: a@example.test\r\n" +
                "MIME-Version: 1.0\r\n" +
                "Content-Type: text/plain; x-note=\"foo;charset=unknown-999\"; charset=\"UTF-8\"\r\n\r\n" +
                "中文正常解码\r\n"
            ).toByteArray(Charsets.UTF_8)
        val bodyParsed = parserFor(FakeObjectSink()).parse(ByteArrayInputStream(quotedBodyMime), ticket, emptyList())
        assertEquals("中文正常解码", bodyParsed.plainSearchText.trim())
    }

    @Test
    fun inlineNonImageWithContentIdAndNamedHtmlRemainEmbeddedAttachments() = runTest {
        val mixedMime = (
            "From: a@example.test\r\n" +
                "To: b@example.test\r\n" +
                "MIME-Version: 1.0\r\n" +
                "Content-Type: multipart/mixed; boundary=\"mix-cid\"\r\n\r\n" +
                "--mix-cid\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\nSee attached inline PDF and HTML report.\r\n" +
                "--mix-cid\r\nContent-Type: application/pdf; name=\"doc.pdf\"\r\n" +
                "Content-Disposition: inline; filename=\"doc.pdf\"\r\n" +
                "Content-ID: <f1@example.test>\r\n\r\n" +
                "%PDF-INLINE\r\n" +
                "--mix-cid\r\nContent-Type: text/html; name=\"report.html\"\r\n" +
                "Content-Disposition: inline; filename=\"report.html\"\r\n\r\n" +
                "<p>Attached HTML file</p>\r\n" +
                "--mix-cid--\r\n"
            ).toByteArray(Charsets.UTF_8)

        val sink = FakeObjectSink()
        val parsed = parserFor(sink).parse(ByteArrayInputStream(mixedMime), ticket, emptyList())
        assertNull("Named HTML attachment must not hijack primary HTML body", parsed.html)
        assertEquals("See attached inline PDF and HTML report.", parsed.plainSearchText.trim())
        assertTrue("Non-image inline PDF must not be routed to cid map", parsed.cid.isEmpty())
        assertEquals(2, parsed.attachments.size)
        val pdfAtt = parsed.attachments[0] as AttachmentRef.Embedded
        assertEquals("doc.pdf", pdfAtt.filename)
        assertEquals("application/pdf", pdfAtt.mimeType)
        assertEquals("%PDF-INLINE", sink.readUtf8(pdfAtt.objectId).trim())
        val htmlAtt = parsed.attachments[1] as AttachmentRef.Embedded
        assertEquals("report.html", htmlAtt.filename)
        assertEquals("text/html", htmlAtt.mimeType)
    }

    @Test
    fun htmlOnlyEmailAbove20kTagsStillExtractsPlainSearchTextUpToSanitizerCap() = runTest {
        val htmlBody = "<table><tbody>" +
            "<tr><td><span>Item</span></td></tr>".repeat(4_500) + // 27,000+ raw '<', within 100,000 cap
            "<tr><td><span>CMB_STATEMENT_SEARCH_MARKER</span></td></tr>" +
            "</tbody></table>"
        assertTrue(htmlBody.count { it == '<' } > 25_000)
        val mime = (
            "From: bank@example.test\r\n" +
                "Subject: Statement\r\n" +
                "MIME-Version: 1.0\r\n" +
                "Content-Type: text/html; charset=UTF-8\r\n\r\n" +
                htmlBody
            ).toByteArray(Charsets.UTF_8)
        val parsed = parserFor(FakeObjectSink()).parse(ByteArrayInputStream(mime), ticket, emptyList())
        assertNotNull(parsed.html)
        assertTrue(
            "plainSearchText should still be extracted for valid complex HTML emails",
            parsed.plainSearchText.contains("CMB_STATEMENT_SEARCH_MARKER"),
        )
    }
}
